package dev.bastionac.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.bastionac.BastionAC;
import dev.bastionac.util.SafeFiles;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Persistent, capped history of anti-cheat events — alerts and punishments —
 * so staff can review what a player tripped and what they were punished for.
 * Stored as {@code config/bastionac/history.json}; bounded by count and age so
 * the file never grows without limit.
 */
public final class HistoryManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final int MAX_ALERTS = 4000;
    private static final int MAX_PUNISH = 2000;
    private static final long RETENTION_MS = 30L * 24 * 3_600_000L; // 30 days

    public enum Kind { ALERT, KICK, TEMPBAN, MANUAL_BAN, UNBAN, VL_CLEAR, EDR_CHAIN_BAN, NET_LINK, ARGUS_BAN }

    /** One recorded event. Public fields for straightforward Gson (de)serialisation. */
    public static final class Event {
        public long time;
        public String kind;
        public String uuid;
        public String name;
        public String check;        // may be null
        public double vl;           // alerts only
        public int durationHours;   // bans only
        public int durationMinutes; // bans from 04.11 on; the ladder starts at 15 minutes
        public String details;      // free text: reason / admin / notes
        /** Optional server-side context captured at alert time for staff review. */
        public Map<String, String> evidence;
    }

    private static final Deque<Event> ALERTS = new ArrayDeque<>();
    private static final Deque<Event> PUNISH = new ArrayDeque<>();

    private static volatile Path file;
    private static volatile boolean dirty;

    private static final class Store {
        List<Event> alerts = new ArrayList<>();
        List<Event> punishments = new ArrayList<>();
    }

    public static synchronized void init(Path configDir) throws IOException {
        Files.createDirectories(configDir);
        file = configDir.resolve("history.json");
        load();
    }

    // ------------------------------------------------------------------ recording

    public static void recordAlert(ServerPlayerEntity player, CheckType type, double vl, String details) {
        recordAlert(player, type, vl, details, Map.of());
    }

    /** Records an alert together with a compact, server-authoritative evidence snapshot. */
    public static void recordAlert(ServerPlayerEntity player, CheckType type, double vl, String details,
                                   Map<String, String> evidence) {
        Event e = base(Kind.ALERT, player.getUuid(), player.getGameProfile().name());
        e.check = type.key;
        e.vl = vl;
        e.details = details;
        e.evidence = evidence == null || evidence.isEmpty() ? null : new LinkedHashMap<>(evidence);
        add(ALERTS, e, MAX_ALERTS);
        dirty = true; // flushed on tick / shutdown (alerts can be frequent)
        AcJournal.write("alert", e.name, e.uuid, e.check, vl, details, evidence);
    }

    /**
     * Records a sub-threshold [VL] violation into history.json so staff can review all console
     * [VL] flags in the GUI even when a single episode stayed below alertVl (e.g. fly VL 4.0 < 5.0).
     * Coalesces bursts of the same check for the same player within 1.5s.
     */
    public static synchronized void recordFlag(ServerPlayerEntity player, CheckType type, double vl, String details,
                                               Map<String, String> evidence) {
        long now = System.currentTimeMillis();
        String uid = player.getUuid().toString();
        for (var it = ALERTS.descendingIterator(); it.hasNext(); ) {
            Event prev = it.next();
            if (now - prev.time > 1500L) break;
            if (uid.equals(prev.uuid) && type.key.equals(prev.check)) {
                if (vl >= prev.vl) {
                    prev.vl = vl;
                    prev.details = details;
                    prev.time = now;
                    if (evidence != null && !evidence.isEmpty()) prev.evidence = new LinkedHashMap<>(evidence);
                    dirty = true;
                }
                return;
            }
        }
        Event e = base(Kind.ALERT, player.getUuid(), player.getGameProfile().name());
        e.check = type.key;
        e.vl = vl;
        e.details = details;
        e.evidence = evidence == null || evidence.isEmpty() ? null : new LinkedHashMap<>(evidence);
        add(ALERTS, e, MAX_ALERTS);
        dirty = true;
    }

    public static void recordPunishment(Kind kind, UUID uuid, String name, String check, int hours, String details) {
        record(kind, uuid, name, check, hours, 0, hours > 0 ? hours + Lang.t(" ч; ") : "", details);
    }

    /** A ban from the ladder, whose steps are in minutes. */
    public static void recordBan(Kind kind, UUID uuid, String name, String check, int minutes, String details) {
        record(kind, uuid, name, check, (minutes + 59) / 60, minutes, BanManager.formatMinutes(minutes) + "; ", details);
    }

    private static void record(Kind kind, UUID uuid, String name, String check, int hours, int minutes, String term, String details) {
        Event e = base(kind, uuid, name);
        e.check = check;
        e.durationHours = hours;
        e.durationMinutes = minutes;
        e.details = details;
        add(PUNISH, e, MAX_PUNISH);
        save(); // punishments are rare and important — persist immediately
        AcJournal.write(kind.name().toLowerCase(java.util.Locale.ROOT), name, e.uuid, check, 0,
                term + (details == null ? "" : details), null);
    }

    private static Event base(Kind kind, UUID uuid, String name) {
        Event e = new Event();
        e.time = System.currentTimeMillis();
        e.kind = kind.name();
        e.uuid = uuid.toString();
        e.name = name;
        return e;
    }

    private static synchronized void add(Deque<Event> deque, Event e, int max) {
        deque.addLast(e);
        while (deque.size() > max) deque.pollFirst();
    }

    // ------------------------------------------------------------------ queries

    public static synchronized List<Event> recentAlerts(int limit) {
        return newestFirst(ALERTS, limit);
    }

    public static synchronized List<Event> recentPunishments(int limit) {
        return newestFirst(PUNISH, limit);
    }

    public static synchronized List<Event> alertsFor(UUID uuid, int limit) {
        return filtered(ALERTS, uuid, limit);
    }

    public static synchronized List<Event> punishmentsFor(UUID uuid, int limit) {
        return filtered(PUNISH, uuid, limit);
    }

    /** Total alerts recorded for a player (across the retained window). */
    public static synchronized int alertCountFor(UUID uuid) {
        String id = uuid.toString();
        int n = 0;
        for (Event e : ALERTS) if (id.equals(e.uuid)) n++;
        return n;
    }

    /** Known account from alert/punishment history, ordered by most recent event. */
    public record KnownPlayer(UUID uuid, String name, long lastSeen) {}

    public static synchronized List<KnownPlayer> knownPlayers() {
        Map<UUID, KnownPlayer> map = new LinkedHashMap<>();
        for (Event e : ALERTS) {
            putKnown(map, e);
        }
        for (Event e : PUNISH) {
            putKnown(map, e);
        }
        List<KnownPlayer> out = new ArrayList<>(map.values());
        out.sort(java.util.Comparator.comparingLong(KnownPlayer::lastSeen).reversed());
        return out;
    }

    private static void putKnown(Map<UUID, KnownPlayer> map, Event e) {
        if (e == null || e.uuid == null || e.name == null || e.name.isBlank()) return;
        try {
            UUID id = UUID.fromString(e.uuid);
            KnownPlayer prev = map.get(id);
            if (prev == null || e.time >= prev.lastSeen()) {
                map.put(id, new KnownPlayer(id, e.name, e.time));
            }
        } catch (IllegalArgumentException ignored) {
        }
    }

    /** Latest known display name for a UUID in history, or null. */
    public static synchronized String latestNameFor(UUID uuid) {
        if (uuid == null) return null;
        String id = uuid.toString();
        String name = null;
        long best = Long.MIN_VALUE;
        for (Event e : ALERTS) {
            if (id.equals(e.uuid) && e.name != null && e.time >= best) {
                best = e.time;
                name = e.name;
            }
        }
        for (Event e : PUNISH) {
            if (id.equals(e.uuid) && e.name != null && e.time >= best) {
                best = e.time;
                name = e.name;
            }
        }
        return name;
    }

    private static List<Event> newestFirst(Deque<Event> deque, int limit) {
        List<Event> out = new ArrayList<>(deque);
        out.sort(java.util.Comparator.comparingLong((Event e) -> e.time).reversed());
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    private static List<Event> filtered(Deque<Event> deque, UUID uuid, int limit) {
        String id = uuid.toString();
        List<Event> out = new ArrayList<>();
        for (Event e : deque) {
            if (e != null && id.equals(e.uuid)) out.add(e);
        }
        out.sort(java.util.Comparator.comparingLong((Event e) -> e.time).reversed());
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    // ------------------------------------------------------------------ persistence

    /** Called from the server tick: flushes at most every ~10s when something changed. */
    public static void tick(long serverTick) {
        if (dirty && serverTick % 200 == 0) {
            save();
        }
    }

    private static synchronized void load() {
        ALERTS.clear();
        PUNISH.clear();
        long cutoff = System.currentTimeMillis() - RETENTION_MS;
        List<Event> alertList = new ArrayList<>();
        List<Event> punishList = new ArrayList<>();
        if (file != null && Files.exists(file)) {
            try {
                Store store = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Store.class);
                if (store != null) {
                    if (store.alerts != null) {
                        for (Event e : store.alerts) {
                            if (e != null && e.time >= cutoff) alertList.add(e);
                        }
                    }
                    if (store.punishments != null) {
                        for (Event e : store.punishments) {
                            if (e != null && e.time >= cutoff) punishList.add(e);
                        }
                    }
                }
            } catch (Exception e) {
                BastionAC.LOGGER.error("Failed to read history.json", e);
            }
        }
        int backfilled = backfillFromJournals(alertList, cutoff);
        alertList.sort(java.util.Comparator.comparingLong(e -> e.time));
        punishList.sort(java.util.Comparator.comparingLong(e -> e.time));
        for (Event e : alertList) add(ALERTS, e, MAX_ALERTS);
        for (Event e : punishList) add(PUNISH, e, MAX_PUNISH);
        if (backfilled > 0) dirty = true;
        BastionAC.LOGGER.info("BastionAC history: {} alert(s) ({} backfilled from journal), {} punishment(s)",
                ALERTS.size(), backfilled, PUNISH.size());
    }

    private static int backfillFromJournals(List<Event> alertList, long cutoff) {
        if (file == null) return 0;
        Path gameDir = file.toAbsolutePath().normalize().getParent();
        if (gameDir != null && gameDir.getParent() != null && gameDir.getParent().getParent() != null) {
            gameDir = gameDir.getParent().getParent();
        } else {
            gameDir = Path.of(".");
        }
        Path journalDir = gameDir.resolve("logs").resolve("bastionac");
        if (!Files.isDirectory(journalDir)) return 0;
        int added = 0;
        try (var stream = Files.list(journalDir)) {
            List<Path> files = stream
                    .filter(p -> p.getFileName().toString().startsWith("journal-") && p.getFileName().toString().endsWith(".jsonl"))
                    .sorted()
                    .toList();
            for (Path jf : files) {
                List<String> lines;
                try {
                    lines = Files.readAllLines(jf, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                    continue;
                }
                for (String line : lines) {
                    if (line == null || line.isBlank()) continue;
                    Event ev;
                    try {
                        ev = GSON.fromJson(line, Event.class);
                    } catch (Exception ignored) {
                        continue;
                    }
                    if (ev == null || ev.time < cutoff || ev.uuid == null || ev.check == null) continue;
                    if (!"flag".equalsIgnoreCase(ev.kind) && !"alert".equalsIgnoreCase(ev.kind)) continue;
                    ev.kind = Kind.ALERT.name();
                    boolean dup = false;
                    for (int i = alertList.size() - 1; i >= 0; i--) {
                        Event ex = alertList.get(i);
                        if (Math.abs(ex.time - ev.time) <= 2000L && ev.uuid.equals(ex.uuid) && ev.check.equals(ex.check)) {
                            if (ev.vl > ex.vl) {
                                ex.vl = ev.vl;
                                if (ev.details != null && !ev.details.isBlank()) ex.details = ev.details;
                            }
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) {
                        alertList.add(ev);
                        added++;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return added;
    }

    /**
     * Snapshot on the server thread, serialise + write on the I/O thread. With
     * up to 6000 retained events the inline Gson pass plus the disk write was
     * the single longest thing this mod did on a tick.
     *
     * <p>The snapshot holds the same {@link Event} objects as the live deques,
     * which is safe because an event is filled in once at creation and never
     * touched again.
     */
    public static synchronized void save() {
        Store store = snapshot();
        if (store == null) return;
        SafeFiles.writeAsync(file, () -> GSON.toJson(store), t -> {
            dirty = true; // failed — let the next tick try again
            BastionAC.LOGGER.error("Failed to write history.json", t);
        });
    }

    /** Blocking variant — used on shutdown, where the data must hit the disk now. */
    public static synchronized void saveNow() {
        Store store = snapshot();
        if (store == null) return;
        try {
            SafeFiles.write(file, GSON.toJson(store));
        } catch (IOException e) {
            BastionAC.LOGGER.error("Failed to write history.json", e);
        }
    }

    private static Store snapshot() {
        if (file == null) return null;
        Store store = new Store();
        store.alerts = new ArrayList<>(ALERTS);
        store.punishments = new ArrayList<>(PUNISH);
        dirty = false;
        return store;
    }

    private HistoryManager() {}
}
