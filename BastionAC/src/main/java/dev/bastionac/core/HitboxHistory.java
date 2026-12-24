package dev.bastionac.core;

import net.minecraft.entity.Entity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.Box;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Ring buffer of player bounding boxes for the last {@value #TICKS} server
 * ticks. Used by the reach/angle checks for lag compensation: a high-ping
 * player legitimately hits where the target was {@code ping} ago, so the
 * checks test the claim against every historical box in the ping window
 * instead of only the current position.
 */
public final class HitboxHistory {
    private static final int TICKS = 20;
    /** History depth in ticks — the deepest lag compensation a check may ask for. */
    public static final int DEPTH = TICKS;

    private static final class TrackedMob {
        final WeakReference<Entity> ref;
        volatile long lastHitTick;
        volatile int samples;

        TrackedMob(Entity entity, long lastHitTick, int samples) {
            this.ref = new WeakReference<>(entity);
            this.lastHitTick = lastHitTick;
            this.samples = samples;
        }
    }

    private static final int MOB_IDLE_TICKS = 100;

    private static final Map<Integer, Box[]> BOXES = new ConcurrentHashMap<>();
    private static final Map<Integer, TrackedMob> MOBS = new ConcurrentHashMap<>();
    private static int cursor;
    private static long tick;

    /**
     * Begins or refreshes lag-compensation tracking for a recently attacked
     * non-player entity (PvE reach). Only entities actually struck in the last
     * few seconds are snapshotted, so world-wide mob counts add zero cost.
     */
    public static void trackMob(Entity entity, long serverTick) {
        if (entity == null || entity instanceof ServerPlayerEntity || entity.isRemoved()) return;
        int id = entity.getId();
        TrackedMob existing = MOBS.get(id);
        if (existing != null && existing.ref.get() == entity) {
            existing.lastHitTick = tick;
            Box[] ring = BOXES.get(id);
            if (ring != null && ring[cursor] == null) {
                ring[cursor] = entity.getBoundingBox();
            }
            return;
        }
        Box[] ring = new Box[TICKS];
        ring[cursor] = entity.getBoundingBox();
        BOXES.put(id, ring);
        MOBS.put(id, new TrackedMob(entity, tick, 1));
    }

    /** Number of recorded tick snapshots currently held for a tracked mob. */
    public static int mobSamples(int entityId) {
        TrackedMob m = MOBS.get(entityId);
        return m == null ? 0 : m.samples;
    }

    /** Server thread, once per tick. */
    public static void snapshot(MinecraftServer server) {
        tick++;
        cursor = (int) (tick % TICKS);
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            Box[] ring = BOXES.computeIfAbsent(p.getId(), id -> new Box[TICKS]);
            ring[cursor] = p.getBoundingBox();
        }
        if (!MOBS.isEmpty()) {
            Iterator<Map.Entry<Integer, TrackedMob>> it = MOBS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Integer, TrackedMob> entry = it.next();
                TrackedMob m = entry.getValue();
                Entity e = m.ref.get();
                if (e == null || e.isRemoved() || tick - m.lastHitTick > MOB_IDLE_TICKS) {
                    it.remove();
                    BOXES.remove(entry.getKey());
                    continue;
                }
                Box[] ring = BOXES.computeIfAbsent(entry.getKey(), id -> new Box[TICKS]);
                ring[cursor] = e.getBoundingBox();
                m.samples = Math.min(TICKS, m.samples + 1);
            }
        }
        if (tick % 200 == 0) {
            // Drop entries of entities that no longer exist.
            List<Integer> keep = new ArrayList<>();
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) keep.add(p.getId());
            keep.addAll(MOBS.keySet());
            BOXES.keySet().retainAll(keep);
        }
    }

    /**
     * Boxes recorded within the last {@code ticksBack} ticks (most recent
     * first). Empty when the entity is not tracked (non-player targets).
     */
    public static List<Box> recent(int entityId, int ticksBack) {
        Box[] ring = BOXES.get(entityId);
        List<Box> out = new ArrayList<>();
        if (ring == null) return out;
        int n = Math.min(ticksBack, TICKS);
        for (int i = 0; i < n; i++) {
            Box b = ring[Math.floorMod(cursor - i, TICKS)];
            if (b != null) out.add(b);
        }
        return out;
    }

    /**
     * Boxes recorded between {@code fromTicksBack} and {@code toTicksBack}
     * ticks ago, inclusive (most recent first). 0 is the current tick.
     */
    public static List<Box> between(int entityId, int fromTicksBack, int toTicksBack) {
        Box[] ring = BOXES.get(entityId);
        List<Box> out = new ArrayList<>();
        if (ring == null) return out;
        int lo = Math.max(0, fromTicksBack);
        int hi = Math.min(toTicksBack, TICKS - 1);
        for (int i = lo; i <= hi; i++) {
            Box b = ring[Math.floorMod(cursor - i, TICKS)];
            if (b != null) out.add(b);
        }
        return out;
    }

    /**
     * The ticks-back band a hit may legitimately have been aimed at: where the
     * target was about one round trip ago (what the client saw when it
     * clicked), give or take {@code slack} ticks for jitter and the client's
     * entity interpolation. Taking every box from now back to the full ping
     * instead — the old window — let a player who delays all of his traffic
     * pick the nearest of up to twenty positions: Backtrack by real lag.
     *
     * @return {from, to} ticks back
     */
    public static int[] reachBand(int pingMs, int slack) {
        return reachBand(pingMs, pingMs, slack);
    }

    /** The widest band a jittery ping may open, in ticks (the old full window was twenty). */
    public static final int MAX_BAND_TICKS = 12;

    /**
     * As {@link #reachBand(int, int)} for a round trip that is not steady: from
     * the fastest recent one ({@code lowMs}) to the slowest ({@code highMs}),
     * ± {@code slack}. On mobile networks the round trip of one hit can be far
     * from the average; a band around a single figure then missed the box the
     * client really saw (3.1.2). Capped at {@link #MAX_BAND_TICKS} around the
     * middle, so jitter cannot reopen the old twenty-tick choice.
     *
     * @return {from, to} ticks back
     */
    public static int[] reachBand(int lowMs, int highMs, int slack) {
        int lo = Math.max(0, Math.min(lowMs, highMs)) / 50;
        int hi = Math.max(0, Math.max(lowMs, highMs)) / 50;
        int from = Math.max(0, lo - slack);
        int to = Math.max(2, hi + slack);
        if (to - from > MAX_BAND_TICKS) {
            int mid = (from + to) / 2;
            from = Math.max(0, mid - MAX_BAND_TICKS / 2);
            to = from + MAX_BAND_TICKS;
        }
        to = Math.min(DEPTH - 1, to);
        return new int[]{Math.min(from, to), to};
    }

    public static void remove(int entityId) {
        BOXES.remove(entityId);
        MOBS.remove(entityId);
    }

    public static void clear() {
        BOXES.clear();
        MOBS.clear();
        cursor = 0;
        tick = 0;
    }

    private HitboxHistory() {}
}
