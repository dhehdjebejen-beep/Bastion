package dev.bastionauth.core;

import dev.bastionauth.db.Database;
import dev.bastionauth.db.Database.ClientInfo;
import dev.bastionauth.db.Database.LinkRow;
import dev.bastionauth.db.Database.SightingRow;

import java.sql.SQLException;
import java.util.*;

/** One instance per database, confined to the serial fingerprint worker. */
public final class LinkScorerV2 {
    static final long CACHE_MS = 600_000L;
    private static final double INFO_CUT = 0.05, GCD_CUT = 0.015;
    private static final Set<String> CLIENT = Set.of("launcher-uuid", "mods", "mods-partial", "rare-password",
            "gcd", "client-info", "host", "name");

    public record Score(int client, int net, String signals, int entropy, boolean primary) {
        static final Score ZERO = new Score(0, 0, "", 0, false);
        public int total() { return client + net; }
        public AccountLinker.Grade grade() {
            if (total() >= 100) return AccountLinker.Grade.CONFIRMED;
            if (total() >= 80) return AccountLinker.Grade.LIKELY;
            return total() >= 45 ? AccountLinker.Grade.POSSIBLE : AccountLinker.Grade.NONE;
        }
        boolean recordable() { return total() >= 45 || client > 0; }
        boolean pathB() { return client >= 100 && primary && entropy >= 2; }
    }

    /** Only the current, coherent v2 observation may restrict an undecided pair. */
    static boolean gate(Database.LinkLedgerRow row, AccountLinker.Grade min, boolean benefits) {
        return gate(row, min, benefits, false);
    }

    static boolean gate(Database.LinkLedgerRow row, AccountLinker.Grade min, boolean benefits, boolean shadow) {
        if (row == null) return false;
        LinkVerdict v = LinkVerdict.of(row.verdict());
        if (v == LinkVerdict.ALT) return true;
        if (shadow || v == LinkVerdict.FAMILY || v == LinkVerdict.TRUSTED && !benefits) return false;
        if (row.scorerVersion() != 2 || row.lastSignals() == null || row.lastScore() != row.clientScore() + row.netScore())
            return false;
        if (min == AccountLinker.Grade.CONFIRMED && row.lastScore() < 100) return false;
        return soft(row.clientScore(), row.netScore(), row.lastSignals());
    }

    static boolean soft(int client, int net, String signals) {
        Set<String> parts = new HashSet<>(Arrays.asList(signals.split("\\+")));
        int independent = 0;
        for (String key : CLIENT) if (parts.contains(key)) independent++;
        if (parts.contains("mods-partial") && parts.contains("mods")) independent--;
        if (client >= 85 && independent >= 2) return true;
        return parts.contains("ip") && client + net >= 80 && (independent >= 1 || parts.contains("handover"));
    }

    /** The ratio of logarithms is base-independent. A small or missing population cannot prove rarity. */
    static int idf(int max, int n, int df, double cut) {
        double limit = n * cut;
        if (df < 2 || df >= limit || limit <= 2) return 0;
        return (int) Math.round(max * Math.clamp(Math.log(limit / df) / Math.log(limit / 2), 0, 1));
    }

    private enum Field {
        BRAND(12), LOCALE(15), VIEW(10), ARM(12), PROTOCOL(12), PARTS(18), PARTICLES(8), CHAT(6),
        UUID(70), MODS(65), CHANNEL(0), PASSWORD(50), HOST(15), IP(45), GCD(35);
        final int max;
        Field(int max) { this.max = max; }
    }

    /** Each owner counts once even after many sessions, subnets or different device hashes. */
    private static final class Frequency {
        final Map<Object, Set<String>> owners = new HashMap<>();
        final Map<String, Set<Object>> values = new HashMap<>();
        void add(String id, Object value) {
            if (value == null || value instanceof String s && (s.isBlank() || "?".equals(s) || "unknown".equals(s))) return;
            values.computeIfAbsent(id, k -> new HashSet<>()).add(value);
            owners.computeIfAbsent(value, k -> new HashSet<>()).add(id);
        }
        void remove(String id) {
            Set<Object> old = values.remove(id);
            if (old == null) return;
            for (Object key : old) {
                Set<String> ids = owners.get(key);
                ids.remove(id);
                if (ids.isEmpty()) owners.remove(key);
            }
        }
        int df(Object value) { return owners.getOrDefault(value, Set.of()).size(); }
        int including(Object value, String uuid) {
            Set<String> ids = owners.getOrDefault(value, Set.of());
            return ids.size() + (ids.contains(uuid) ? 0 : 1);
        }
        int n() { return values.size(); }
    }

    private record Device(String launcher, String host, String hash, Set<String> mods, String subnet,
                          Map<Field, Object> info) {
        static final Device NONE = new Device(null, null, null, Set.of(), null, Map.of());
        static Device from(SightingRow row) {
            ClientInfo i = row.info();
            Map<Field, Object> fields = new EnumMap<>(Field.class);
            if (i != null) {
                fields.put(Field.BRAND, i.brand());
                fields.put(Field.LOCALE, i.language());
                fields.put(Field.ARM, i.mainArm());
                if (i.viewDistance() != null && i.viewDistance() >= 2) fields.put(Field.VIEW, i.viewDistance());
                if (i.protocol() != null && i.protocol() > 0) fields.put(Field.PROTOCOL, i.protocol());
                if (i.modelParts() != null && i.modelParts() >= 0 && i.modelParts() <= 127) fields.put(Field.PARTS, i.modelParts());
                if (i.particles() != null && i.particles() >= 0 && i.particles() <= 2) fields.put(Field.PARTICLES, i.particles());
                if (i.chatMode() != null && i.chatMode() >= 0 && i.chatMode() <= 2) fields.put(Field.CHAT, i.chatMode());
                fields.values().removeIf(Objects::isNull);
            }
            String launcher = row.clientUuid();
            if (DeviceFingerprint.isPlaceholderUuid(launcher) || row.uuid().equalsIgnoreCase(launcher)) launcher = null;
            else {
                try {
                    String canonical = UUID.fromString(launcher).toString();
                    launcher = canonical.equalsIgnoreCase(launcher) ? canonical : null;
                } catch (IllegalArgumentException invalid) {
                    launcher = null;
                }
            }
            return new Device(launcher, row.hostUsed(), row.channelsHash(), channels(row.channels()), row.subnet(), fields);
        }
    }

    static Set<String> channels(String raw) {
        if (raw == null || raw.length() > 4000) return Set.of();
        Set<String> result = new TreeSet<>();
        String[] parts = raw.split(",", DeviceFingerprint.MAX_CHANNELS + 1);
        if (parts.length > DeviceFingerprint.MAX_CHANNELS) return Set.of();
        for (String ch : parts) {
            if (!ch.equals(DeviceFingerprint.normalizeChannel(ch))) return Set.of();
            if (!DeviceFingerprint.channelsAreBaseline(ch)) result.add(ch);
        }
        return result;
    }

    private final Map<String, LinkRow> users = new HashMap<>();
    private final Map<String, List<Device>> devices = new HashMap<>();
    private final Map<String, Integer> steps = new HashMap<>();
    private final Map<Field, Frequency> counts = new EnumMap<>(Field.class);
    private final Map<String, List<Database.Handover>> changes = new HashMap<>();
    private final Database db;
    private volatile long expiry;

    LinkScorerV2(Database db) { this.db = db; }

    // An account change can invalidate the deadline from outside the FIFO; only the FIFO mutates the maps.
    void invalidate() { expiry = 0; }
    boolean invalidated() { return expiry == 0; }

    /** Refresh changed accounts immediately; age out the entire index after ten minutes. */
    void refresh(String id, long now) throws SQLException {
        boolean full = id == null || now >= expiry || now < expiry - CACHE_MS || counts.isEmpty();
        if (full) expiry = now + CACHE_MS;
        Database.LinkData data;
        List<Database.Handover> events;
        try {
            data = db.linkData(full ? null : id);
            events = db.handovers(full ? null : id, now);
        } catch (SQLException e) {
            invalidate();
            throw e;
        }
        if (full) {
            users.clear();
            devices.clear();
            steps.clear();
            for (Field f : Field.values()) counts.put(f, new Frequency());
        } else {
            users.remove(id);
            devices.remove(id);
            steps.remove(id);
            for (Frequency c : counts.values()) c.remove(id);
        }
        for (LinkRow u : data.users()) {
            users.put(u.uuid(), u);
            counts.get(Field.PASSWORD).add(u.uuid(), u.pwFp());
            counts.get(Field.IP).add(u.uuid(), u.regIpHmac());
            counts.get(Field.IP).add(u.uuid(), u.lastIpHmac());
        }
        data.addresses().forEach((uuid, addresses) -> addresses.forEach(ip -> counts.get(Field.IP).add(uuid, ip)));
        for (SightingRow s : data.sightings()) {
            Device d = Device.from(s);
            devices.computeIfAbsent(s.uuid(), k -> new ArrayList<>()).add(d);
            d.info.forEach((f, value) -> counts.get(f).add(s.uuid(), value));
            counts.get(Field.UUID).add(s.uuid(), d.launcher);
            counts.get(Field.HOST).add(s.uuid(), d.host);
            indexMods(s.uuid(), d.mods);
            // Compatibility with databases that have clean per-device measurements but no aggregate yet.
            if (!data.profiles().containsKey(s.uuid()) && s.step() != null && s.step() >= 96 && s.step() <= 6144
                    && s.fitBp() != null && s.fitBp() >= GcdFingerprint.MIN_FIT && s.fitBp() <= 10000
                    && s.samples() >= GcdFingerprint.MIN_SAMPLES && steps.putIfAbsent(s.uuid(), s.step()) == null) {
                counts.get(Field.GCD).add(s.uuid(), s.step());
            }
        }
        data.profiles().forEach((uuid, p) -> {
            if (p.median() != null && p.median() >= 96 && p.median() <= 6144 && p.sessions() > 0) {
                steps.put(uuid, p.median());
                counts.get(Field.GCD).add(uuid, p.median());
            }
            Set<String> stable = channels(p.channels());
            if (!stable.isEmpty()) {
                indexMods(uuid, stable);
                // A historical mode must not inherit a launcher or settings from another session.
                devices.computeIfAbsent(uuid, k -> new ArrayList<>()).add(
                        new Device(null, null, p.channelsHash(), stable, null, Map.of()));
            }
        });
        if (full) {
            changes.clear();
        } else {
            // Replace both directions for this owner without losing other pairs between full scans.
            changes.values().removeIf(pair -> {
                var h = pair.getFirst();
                if (id.equals(h.left()) || id.equals(h.joined())) return true;
                pair.removeIf(e -> e.at() <= now - Database.HANDOVER_TTL || e.at() > now);
                return pair.isEmpty();
            });
        }
        for (Database.Handover h : events) {
            changes.computeIfAbsent(Database.pairKey(h.left(), h.joined()), k -> new ArrayList<>()).add(h);
        }
    }

    private void indexMods(String id, Set<String> mods) {
        if (mods.isEmpty()) return;
        counts.get(Field.MODS).add(id, mods);
        for (String ch : mods) counts.get(Field.CHANNEL).add(id, ch);
    }

    Collection<LinkRow> accounts() { return users.values(); }
    LinkRow account(String uuid) { return users.get(uuid); }

    private int gcdDf(int a, int b) {
        int df = 0;
        Frequency c = counts.get(Field.GCD);
        for (int i = (int) Math.floor(Math.min(a, b) * 0.99); i <= Math.ceil(Math.max(a, b) / 0.99); i++) {
            if (close(a, i) || close(b, i)) df += c.df(i);
        }
        return df;
    }

    private static boolean close(int a, int b) { return Math.abs(a - b) * 100 <= Math.max(a, b); }
    private static boolean same(String a, String b) { return a != null && !a.isBlank() && a.equals(b); }

    private static boolean standard(Field f, Object value) {
        return switch (f) {
            case BRAND -> "vanilla".equals(value) || "fabric".equals(value);
            case LOCALE -> "ru_ru".equals(value) || "en_us".equals(value);
            case VIEW -> value.equals(12);
            case ARM -> "RIGHT".equals(value);
            case PARTS -> value.equals(127);
            case PARTICLES, CHAT -> value.equals(0);
            default -> false;
        };
    }

    private int partial(Set<String> a, Set<String> b, String uuid) {
        if (a.size() < 3 || b.size() < 3 || a.equals(b)) return 0;
        int common = 0, rare = 0;
        for (String ch : a) if (b.contains(ch)) {
            common++;
            int df = counts.get(Field.CHANNEL).including(ch, uuid);
            if (df <= 3 && idf(35, users.size(), df, INFO_CUT) > 0) rare++;
        }
        double jaccard = (double) common / (a.size() + b.size() - common);
        return rare >= 2 && jaccard >= 0.8 ? (int) Math.round(35 * jaccard) : 0;
    }

    private record Context(String uuid, boolean sameIp, int ipDf, boolean similar, int passwordDf, int gcdDf,
                           int handovers, boolean cross, boolean registrationAfterBan, boolean postBanSwitch) {}

    private Score score(Device a, Device b, Context ctx) {
        List<String> signals = new ArrayList<>();
        int client = 0, net = 0, entropy = 0;
        boolean primary = false;
        if (same(a.launcher, b.launcher)) {
            int df = counts.get(Field.UUID).including(a.launcher, ctx.uuid);
            int weight = idf(Field.UUID.max, users.size(), df, INFO_CUT);
            if (weight > 0 && df < 6) {
                client += Math.min(weight, df <= 3 ? 70 : 35);
                signals.add("launcher-uuid");
                if (df <= 3) { primary = true; entropy++; }
            }
        }
        if (!a.mods.isEmpty() && !b.mods.isEmpty()) {
            if (same(a.hash, b.hash) && a.mods.equals(b.mods)) {
                int df = counts.get(Field.MODS).including(a.mods, ctx.uuid);
                int weight = idf(Field.MODS.max, users.size(), df, INFO_CUT);
                if (weight > 0 && df <= 5) {
                    client += Math.min(weight, df == 2 ? 65 : df == 3 ? 55 : 45);
                    signals.add("mods");
                    if (df <= 3) { primary = true; entropy++; }
                }
            } else {
                int partial = partial(a.mods, b.mods, ctx.uuid);
                if (partial > 0) { client += partial; signals.add("mods-partial"); }
            }
        }
        int password = idf(Field.PASSWORD.max, users.size(), ctx.passwordDf, INFO_CUT);
        if (password > 0 && ctx.passwordDf <= 3) {
            client += Math.min(password, ctx.passwordDf == 2 ? 50 : 35);
            signals.add("rare-password");
            if (ctx.passwordDf == 2) { primary = true; entropy++; }
        }
        int gcd = ctx.gcdDf > 4 ? 0 : idf(Field.GCD.max, counts.get(Field.GCD).n(), ctx.gcdDf, GCD_CUT);
        if (gcd > 0) {
            client += gcd;
            signals.add("gcd");
            if (ctx.gcdDf <= 3) entropy++;
        }
        int info = 0;
        boolean rareInfo = false;
        for (var field : a.info.entrySet()) {
            Field f = field.getKey();
            Object v = field.getValue();
            if (!v.equals(b.info.get(f)) || standard(f, v)) continue;
            Frequency freq = counts.get(f);
            int df = freq.including(v, ctx.uuid);
            int weight = idf(f.max, freq.n(), df, INFO_CUT);
            info += weight;
            rareInfo |= weight > 0 && df <= 3;
        }
        if (info > 0) {
            client += Math.min(40, info);
            signals.add("client-info");
            if (rareInfo) entropy++;
        }
        Frequency host = counts.get(Field.HOST);
        if (same(a.host, b.host)) {
            int df = host.including(a.host, ctx.uuid);
            int weight = idf(Field.HOST.max, host.n(), df, INFO_CUT);
            if (df <= 10 && weight > 0) { client += weight; signals.add("host"); }
        }
        if (ctx.similar) { client += 15; signals.add("name"); }
        if (ctx.sameIp && ctx.ipDf >= 2 && ctx.ipDf < 4) {
            net += 45;
            signals.add("ip");
            if (ctx.handovers > 0) {
                net += ctx.handovers >= 2 ? 40 : 25;
                signals.add("handover");
            }
            if (ctx.registrationAfterBan) { net += 20; signals.add("reg-after-ban"); }
        } else if (!ctx.sameIp) {
            if (client >= 15 && same(a.subnet, b.subnet)) { net += 10; signals.add("subnet"); }
            if (client >= 35 && ctx.cross) {
                net += 15;
                signals.add("cross-ip-handover");
                if (ctx.postBanSwitch) { entropy++; signals.add("post-ban-handover"); }
            }
        }
        return new Score(client, net, String.join("+", signals), entropy, primary);
    }

    private static String ip(LinkRow u) { return u.lastIpHmac() == null ? u.regIpHmac() : u.lastIpHmac(); }

    Score stored(LinkRow a, LinkRow b) {
        String address = ip(a);
        return pair(a, b, devices.getOrDefault(a.uuid(), List.of(Device.NONE)), steps.get(a.uuid()),
                same(address, ip(b)), counts.get(Field.IP).df(address), null);
    }

    record Match(LinkRow other, Score score) {}

    List<Match> live(SightingRow current, String name, String address, boolean authenticated,
                     Integer currentStep, Map<String, AntiEvasionQuarantine.Entry> bans) {
        return live(current, name, address, authenticated, currentStep, bans, Set.of());
    }

    List<Match> live(SightingRow current, String name, String address, boolean authenticated,
                     Integer currentStep, Map<String, AntiEvasionQuarantine.Entry> bans, Set<String> existing) {
        String id = current.uuid();
        LinkRow user = users.get(id);
        LinkRow a = new LinkRow(id, name, user == null ? 0 : user.createdAt(), null, address,
                !authenticated || user == null ? null : user.pwFp());
        Integer step = steps.get(id);
        if (currentStep == null || step == null || !close(currentStep, step)) step = null;
        List<Device> observation = List.of(Device.from(current));
        int ipDf = address == null ? Integer.MAX_VALUE : db.addressFrequency(address, id);
        List<Match> matches = new ArrayList<>();
        for (LinkRow other : users.values()) {
            if (other.uuid().equals(id)) continue;
            var ban = bans.get(other.uuid());
            if (!authenticated && !bans.isEmpty() && ban == null) continue;
            boolean sameIp = same(address, ban != null ? ban.ipHmac() : ip(other));
            int df = ban != null && sameIp ? db.addressFrequency(address, id, other.uuid()) : ipDf;
            Score result = pair(a, other, observation, step, sameIp, df, ban);
            if (result.recordable() || ban != null || existing.contains(other.uuid())) matches.add(new Match(other, result));
        }
        return matches;
    }

    private Score pair(LinkRow a, LinkRow b, List<Device> left, Integer step, boolean sameIp, int df,
                       AntiEvasionQuarantine.Entry ban) {
        int passwordDf = same(a.pwFp(), b.pwFp()) ? counts.get(Field.PASSWORD).df(a.pwFp()) : 0;
        Integer otherStep = steps.get(b.uuid());
        int gcdDf = GcdFingerprint.informative(step) && GcdFingerprint.informative(otherStep) && close(step, otherStep)
                ? gcdDf(step, otherStep) : 0;
        int switches = 0;
        boolean cross = false, postBanSwitch = false;
        boolean afterBan = ban != null && a.createdAt() > ban.createdAt();
        for (Database.Handover h : changes.getOrDefault(Database.pairKey(a.uuid(), b.uuid()), List.of())) {
            if (h.gap() < 10 || h.gap() > 180) continue;
            if (h.sameIp()) switches++; else cross = true;
            if (!h.sameIp() && h.afterBan() && ban != null && b.uuid().equals(h.left()) && a.uuid().equals(h.joined())
                    && h.at() - ban.createdAt() >= 10_000 && h.at() - ban.createdAt() <= 180_000 && a.createdAt() >= h.at()
                    && a.createdAt() > ban.createdAt()) postBanSwitch = true;
        }
        // A manual purge clears every footprint. Names alone must not immediately recreate the purged row.
        boolean similar = hasFootprint(a) && hasFootprint(b) && AccountLinker.similarNames(a.username(), b.username());
        Context ctx = new Context(a.uuid(), sameIp, df, similar,
                passwordDf, gcdDf, switches, cross, afterBan, postBanSwitch);
        Score best = Score.ZERO;
        for (Device l : left) for (Device r : devices.getOrDefault(b.uuid(), List.of(Device.NONE))) {
            Score score = score(l, r, ctx);
            if (score.total() > best.total() || score.total() == best.total() && score.entropy > best.entropy) best = score;
        }
        return best;
    }

    private boolean hasFootprint(LinkRow row) {
        return ip(row) != null || row.pwFp() != null || devices.containsKey(row.uuid());
    }
}
