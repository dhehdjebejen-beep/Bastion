package dev.bastionauth.core;

import dev.bastionauth.db.Database;
import java.sql.SQLException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Recompute v2 scores for all registered pairs without changing staff decisions. The legacy
 * calculation is kept for the comparison audit; its archival proposals are never applied by v2.
 *
 * <p>Two signals describe a moment that the stored data cannot show again: "registered right after
 * the other was last on this machine" ({@code timing}) and "… last at this address"
 * ({@code ip-timing}, from the audit log, which is pruned after 90 days). Those are carried over
 * from the ledger, but only while the thing they stand on — the same machine or launcher, the same
 * address — is still found now. A pair whose machine match turned out to be a shared default
 * profile or a nil launcher id loses its timing with it.
 */
public final class LinkRescan {

    public record Rescore(String uuidA, String uuidB, String nameA, String nameB,
                          int oldScore, int score, AccountLinker.Grade grade, String signals) {}

    public record Added(String uuid, String name, String otherUuid, String otherName,
                        int score, AccountLinker.Grade grade, String signals, String describe) {}

    /** A pair the model no longer links: it leaves the ledger for the archive. */
    public record Cleared(String uuidA, String uuidB, String nameA, String nameB, String verdict,
                          int oldScore, String oldSignals, int score, String signals) {}

    public record Result(int accounts, List<Rescore> rescores, List<Added> added, List<Cleared> cleared) {
        public Result(int accounts, List<Rescore> rescores, List<Added> added) {
            this(accounts, rescores, added, List.of());
        }
    }

    /** Below this a pair is not a link ("possible" starts here). */
    static final int KEEP_FROM = 50;

    public record Summary(int accounts, int updated, int added, int compared) {}

    /** Compare the same authenticated observation with v1, including pairs seen only by v1. */
    static void compareLive(Database db, AccountLinker legacy, Database.LinkRow me, Database.SightingRow s,
                            String ip, List<LinkScorerV2.Match> matches, long now, boolean shadow) {
        if (me == null) return;
        var material = new AccountLinker.Material(s.deviceHash(), s.profileHash(), s.clientUuid(), s.hostUsed(),
                s.channelsHash(), DeviceFingerprint.channelsAreBaseline(s.channels()), ip, me.pwFp(),
                Boolean.TRUE.equals(s.commonProfile()));
        Map<String, Integer> scores = new HashMap<>();
        for (var c : legacy.analyse(me.uuid(), me.username(), material, now, db, me.createdAt(), 0)) {
            scores.put(c.uuid, c.score());
        }
        for (var match : matches) {
            String other = match.other().uuid();
            compare(db, now, me, other, scores.getOrDefault(other, 0), match.score(), shadow, "live");
            scores.remove(other);
        }
        scores.forEach((id, score) -> {
            if (score >= KEEP_FROM) compare(db, now, me, id, score, LinkScorerV2.Score.ZERO, shadow, "live");
        });
    }

    private static void compare(Database db, long now, Database.LinkRow a, String other, int v1,
                                LinkScorerV2.Score score, boolean shadow, String phase) {
        db.audit(now, "LINK_V2_COMPARE", a.uuid(), a.username(), null, "other=" + other
                + " v1=" + v1 + " v2=" + score.total() + " client=" + score.client() + " net=" + score.net()
                + " shadow=" + shadow + " phase=" + phase + " signals=" + score.signals());
    }

    /** Recompute both sides from coherent sightings. Shadow only emits a comparison audit. */
    static Summary runV2(Database db, LinkScorerV2 scorer, AccountLinker legacy, long now,
                         boolean shadow, boolean audit) throws SQLException {
        Map<String, Integer> v1 = new HashMap<>();
        scorer.refresh(null, now);
        // An invalidation during the legacy pass must still cancel this run's writes.
        if (audit || shadow) compute(db, legacy, now, v1);
        List<Database.LinkRow> users = new ArrayList<>(scorer.accounts());
        Map<String, Database.LinkLedgerRow> ledger = new HashMap<>();
        for (var row : db.allLinks()) ledger.put(Database.pairKey(row.uuidA(), row.uuidB()), row);
        int updated = 0, added = 0, compared = 0;
        for (int i = 0; i < users.size(); i++) {
            var a = users.get(i);
            for (int j = i + 1; j < users.size(); j++) {
                if (Thread.currentThread().isInterrupted() || scorer.invalidated())
                    return new Summary(users.size(), updated, added, compared);
                var b = users.get(j);
                String key = Database.pairKey(a.uuid(), b.uuid());
                var old = ledger.get(key);
                var score = scorer.stored(a, b);
                if (old == null && !score.recordable() && v1.getOrDefault(key, 0) < KEEP_FROM) continue;
                if (audit || shadow) {
                    compare(db, now, a, b.uuid(), v1.getOrDefault(key, 0), score, shadow, "rescan");
                    compared++;
                }
                if (shadow || old == null && !score.recordable()) continue;
                if (old != null && old.scorerVersion() == 2 && old.bestScore() == score.total() && old.lastScore() == score.total()
                        && old.clientScore() == score.client() && old.netScore() == score.net()
                        && score.signals().equals(old.bestSignals()) && score.signals().equals(old.lastSignals())) continue;
                db.storeLinkV2(a.uuid(), a.username(), b.uuid(), b.username(), score.client(), score.net(),
                        score.grade().name(), score.signals(), now, true);
                db.audit(now, old == null ? "LINKED_ACCOUNT" : "LINK_RESCORED", a.uuid(), a.username(), null,
                        "other=" + b.uuid() + " v2=" + score.total() + " signals=" + score.signals());
                if (old == null) added++; else updated++;
            }
        }
        return new Summary(users.size(), updated, added, compared);
    }

    /** Legacy calculation retained for reproducible comparisons, never applied by the scheduled task. */
    public static Result compute(Database db, AccountLinker linker, long now) {
        return compute(db, linker, now, new HashMap<>());
    }

    private static Result compute(Database db, AccountLinker linker, long now, Map<String, Integer> v1) {
        Map<String, AccountLinker.Candidate> best = new HashMap<>();
        Map<String, String[]> sides = new HashMap<>();
        Set<String> registered = new HashSet<>();
        List<Database.LinkRow> all = db.allLinkRows();
        Set<String> commonProfiles = db.commonProfileHashes(AccountLinker.COMMON_PROFILE_SHARERS + 1);
        for (Database.LinkRow me : all) registered.add(me.uuid());
        for (Database.LinkRow me : all) {
            if (Thread.currentThread().isInterrupted()) break;
            // Every machine the account was seen on, not only the last one.
            List<Database.SightingRow> seen = new ArrayList<>(db.sightingsOfUuid(me.uuid()));
            if (seen.isEmpty()) seen.add(null);
            String name = me.username() == null ? "?" : me.username();
            for (Database.SightingRow sight : seen) {
                String channelsHash = sight == null ? null : sight.channelsHash();
                boolean channelsBaseline = sight == null || DeviceFingerprint.channelsAreBaseline(sight.channels());
                boolean commonProfile = sight != null && (sight.commonProfile() != null
                        ? sight.commonProfile()
                        : (sight.profileHash() != null && commonProfiles.contains(sight.profileHash())));
                for (String ip : new String[]{me.lastIpHmac(), me.regIpHmac()}) {
                    if (ip == null && sight == null && me.pwFp() == null) continue;
                    AccountLinker.Material m = new AccountLinker.Material(
                            sight == null ? null : sight.deviceHash(), sight == null ? null : sight.profileHash(),
                            sight == null ? null : sight.clientUuid(), sight == null ? null : sight.hostUsed(),
                            channelsHash, channelsBaseline, ip, me.pwFp(), commonProfile);
                    for (AccountLinker.Candidate c : linker.analyse(me.uuid(), name, m, now, db, me.createdAt(), 0)) {
                        String key = Database.pairKey(me.uuid(), c.uuid);
                        AccountLinker.Candidate prev = best.get(key);
                        if (prev == null || c.score() > prev.score()) {
                            best.put(key, c);
                            sides.put(key, new String[]{me.uuid(), name});
                        }
                    }
                }
            }
        }
        best.forEach((key, c) -> v1.put(key, c.score()));
        List<Rescore> rescores = new ArrayList<>();
        List<Cleared> cleared = new ArrayList<>();
        Set<String> inLedger = new HashSet<>();
        AccountLinker.Weights w = linker.weights();
        for (Database.LinkLedgerRow row : db.allLinks()) {
            String key = Database.pairKey(row.uuidA(), row.uuidB());
            inLedger.add(key);
            // Only between two registered accounts: a name that never registered has no address or
            // password on file, and its link from the join stays as it was.
            if (!registered.contains(row.uuidA()) || !registered.contains(row.uuidB())) continue;
            if (!open(row.verdict())) continue;
            AccountLinker.Candidate c = best.get(key);
            Set<String> was = parts(row.bestSignals());
            List<String> now2 = new ArrayList<>();
            int score = 0;
            if (c != null) {
                score = c.score();
                now2.addAll(parts(AccountLinker.describeSignals(c)));
                // The moments the stored data cannot show again, carried over while their ground holds.
                if (was.contains("timing") && !c.registeredSoonAfterBan && (c.sameDeviceHash || c.sameClientUuid)) {
                    score += w.timingAfterBan();
                    now2.add("timing");
                }
                if (was.contains("ip-timing") && !c.ipTiming && c.sameIpHmac) {
                    score = Math.max(score, AccountLinker.ADDRESS_FLOOR);
                    now2.add("ip-timing");
                }
            }
            String signals = String.join("+", order(now2));
            v1.put(key, score);
            if (score < KEEP_FROM) {
                cleared.add(new Cleared(row.uuidA(), row.uuidB(), row.nameA(), row.nameB(), row.verdict(),
                        row.bestScore(), row.bestSignals(), score, signals));
                continue;
            }
            if (score != row.bestScore() || !signals.equals(row.bestSignals() == null ? "" : row.bestSignals())) {
                rescores.add(new Rescore(row.uuidA(), row.uuidB(), row.nameA(), row.nameB(), row.bestScore(),
                        score, linker.grade(score), signals));
            }
        }
        List<Added> added = new ArrayList<>();
        for (Map.Entry<String, AccountLinker.Candidate> e : best.entrySet()) {
            AccountLinker.Candidate c = e.getValue();
            if (inLedger.contains(e.getKey()) || c.score() < 50) continue;
            String[] me = sides.get(e.getKey());
            AccountLinker.Grade g = linker.grade(c.score());
            added.add(new Added(me[0], me[1], c.uuid, c.username, c.score(), g,
                    AccountLinker.describeSignals(c), AccountLinker.describe(c, g)));
        }
        return new Result(all.size(), rescores, added, cleared);
    }

    /** Only undecided rows are eligible for legacy archival proposals. */
    static boolean open(String verdict) {
        return verdict == null || verdict.isBlank() || "NEW".equals(verdict);
    }

    private static Set<String> parts(String signals) {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (signals == null) return out;
        for (String p : signals.split("[+]")) if (!p.isBlank()) out.add(p);
        return out;
    }

    private static final List<String> ORDER = List.of("device", "profile", "launcher-uuid", "mods", "ip", "name",
            "timing", "ip-timing", "rare-password", "password");

    /** The signals in {@link AccountLinker#describeSignals}'s order, each once. */
    private static List<String> order(List<String> in) {
        List<String> out = new ArrayList<>();
        for (String k : ORDER) if (in.contains(k)) out.add(k);
        for (String k : in) if (!out.contains(k)) out.add(k);
        return out;
    }

    /** Whether a link's signals were nothing but the ones the prior incident review discredited. */
    static boolean onlyDiscredited(String signals) {
        if (signals == null || signals.isBlank()) return true;
        for (String part : signals.split("[+]")) {
            if (!part.equals("profile") && !part.equals("host") && !part.equals("timing")) return false;
        }
        return true;
    }

    private LinkRescan() {}
}
