package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;

import java.util.LinkedHashMap;
import java.util.function.IntPredicate;

import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Interaction evidence is derived from packet history and sparse observations, never flag text. */
final class InteractionFeatures {
    private InteractionFeatures() {}

    static void combat(SessionData s, FeatureSet out) {
        context(s, out, CTX_WALLS, "cmb.walls");
        context(s, out, CTX_ENTITY_PREDICT, "cmb.entity_predict");
        context(s, out, CTX_CRIT_NO_FALL, "cmb.criticals_fake");
    }

    // Some interactions are vetoed before an attack or placement is recorded.
    // Count independent observations, without inventing a denominator for v1.
    private static void context(SessionData s, FeatureSet out, int bit, String key) {
        if (s.formatVersion < 2 || s.interactCtxT.n == 0) return;
        int run = 0, hits = 0;
        long last = 0, first = 0;
        for (int i = 0; i < s.interactCtxT.n; i++) {
            if ((s.interactCtxMask.a[i] & bit) == 0) continue;
            long t = s.interactCtxT.a[i];
            if (run > 0 && t - last < 45) continue;
            if (t - last > 5000 || PacketFeatures.anyIn(s.lifeT, last, t)) run = 0;
            if (++run == 1) first = t;
            if (run == 3) {
                hits += 2;
                out.moment(key, first);
                out.moment(key, last);
            }
            if (run >= 3) {
                hits++;
                out.moment(key, t);
            }
            last = t;
        }
        if (hits > 0) out.perHour(key, hits, Math.max(1, s.durationMs()) / 3_600_000.0);
    }

    /** Damage and offhand timing are observable in both versions. The replacement
     * item is unknown, so this is soft evidence and needs independent repetitions. */
    static void offhand(SessionData s, FeatureSet out) {
        if (s.damageT.n < 3 || s.clickAction.n != s.clickT.n) return;
        int click = 0, action = 0, reactions = 0, fast = 0;
        long last = Long.MIN_VALUE;
        for (int i = 0; i < s.damageT.n; i++) {
            long t = s.damageT.a[i];
            if (!(s.damageAmount.a[i] > 0) || last != Long.MIN_VALUE && t - last < 500) continue;
            while (action < s.actionT.n && (s.actionT.a[action] <= t || s.actionKind.a[action] != 6)) action++;
            while (click < s.clickT.n && (s.clickT.a[click] <= t || !offhandClick(s, click))) click++;
            long swap = Math.min(action < s.actionT.n ? s.actionT.a[action] : Long.MAX_VALUE,
                    click < s.clickT.n ? s.clickT.a[click] : Long.MAX_VALUE);
            if (swap > t + 1500 || i + 1 < s.damageT.n && s.damageT.a[i + 1] < swap
                    || PacketFeatures.anyIn(s.lifeT, t, swap) || PacketFeatures.delayed(s, swap)) continue;
            last = swap;
            reactions++;
            if (swap - t < 150) {
                fast++;
                out.moment("inv.auto_totem", swap);
            }
        }
        if (reactions > 0) out.rate("inv.auto_totem", fast >= 3 ? fast : 0, reactions);
    }

    private static boolean offhandClick(SessionData s, int i) {
        int action = s.clickAction.a[i], slot = s.clickSlot.a[i];
        if (action == 2 && s.clickButton.a[i] == 40 && slot >= 0) return true; // SWAP with offhand key
        return s.clickSync.a[i] == 0 && s.clickScreenOpen.a[i] == 0 && slot == 45 && (action == 0 || action == 2);
    }

    private record Placement(long time, int tick) {}

    static void world(SessionData s, FeatureSet out, IntPredicate blockItem) {
        context(s, out, CTX_INTERACT_WALLS, "world.interact_walls");
        context(s, out, CTX_AIR_PLACE, "world.air_place");
        if (s.placeT.n < 4 || s.placeT.n + s.actionT.n < 12 || s.placeTick.n != s.placeT.n) return;
        boolean ticks = s.tickEndT.n > 0 && (s.protocol < 0 || s.protocol >= 768);
        var recent = new LinkedHashMap<Long, Placement>();
        var rhythm = new Rhythm();
        int a = 0, p = 0, state = -1, previousTick = -1;
        while (a < s.actionT.n || p < s.placeT.n) {
            boolean placing = p < s.placeT.n && (a == s.actionT.n || s.placeT.a[p] <= s.actionT.a[a]);
            int i = placing ? p++ : a++;
            if (placing ? s.placeInside.a[i] != 0 || !blockItem.test(s.placeItem.a[i]) : s.actionKind.a[i] != 0) continue;
            long t = placing ? s.placeT.a[i] : s.actionT.a[i];
            long pos = placing ? s.placePos.a[i] : s.actionPos.a[i];
            while (state + 1 < s.states.size() && s.states.get(state + 1).t <= t) state++;
            var st = state < 0 ? null : s.states.get(state);
            if (st != null && (MovementFeatures.exemptMode(st) || st.has(ST_TELEPORT_PENDING) || st.ping > 300)
                    || PacketFeatures.delayed(s, t) || PacketFeatures.anyIn(s.tpSentT, t - 500, t)
                    || PacketFeatures.anyIn(s.corrT, t - 500, t)) {
                recent.clear();
                rhythm.reset();
                continue;
            }
            if (placing) {
                int tick = s.placeTick.a[i];
                if (ticks && tick == previousTick) continue;
                previousTick = tick;
                while (!recent.isEmpty()) {
                    var first = recent.firstEntry().getValue();
                    if (t - first.time < 1000 && (!ticks || tick - first.tick < 20)) break;
                    recent.pollFirstEntry();
                }
                if (recent.putIfAbsent(pos, new Placement(t, tick)) != null) continue;
                boolean fast = recent.size() > 11;
                out.rate("world.fast_place", fast ? 1 : 0, 1);
                if (fast) out.moment("world.fast_place", t);
            }
            rhythm.record(out, t, pos, placing);
        }
    }

    /** Disjoint windows prevent one short sequence from being counted repeatedly. */
    private static final class Rhythm {
        private static final int WINDOW = 20;
        private final double[] gaps = new double[WINDOW];
        private int count, placed;
        private long last, block;
        private boolean lastPlace, started;

        void reset() {
            started = false;
            count = placed = 0;
        }

        void record(FeatureSet out, long t, long pos, boolean placing) {
            long gap = t - last;
            if (started && (gap < 60 || gap > 1500 || pos == block && placing == lastPlace)) reset();
            if (started) {
                gaps[count++] = gap;
                if (placing) placed++;
                if (count == WINDOW) {
                    double mean = Stats.mean(gaps);
                    // Mining alone follows the tool and block hardness. Jitter around
                    // whole client ticks also occurs on a manually built bridge.
                    boolean mixed = placed >= 4 && placed <= WINDOW - 4;
                    boolean build = placed == WINDOW && Math.abs(mean - Math.round(mean / 50) * 50) > 10;
                    boolean automatic = Stats.std(gaps) <= Math.min(5, mean * .035)
                            && Math.abs(mean - 200) > 20 && (mixed || build);
                    out.rate("world.auto_action", automatic ? WINDOW : 0, WINDOW);
                    if (automatic) out.moment("world.auto_action", t);
                    reset();
                }
            }
            started = true;
            last = t;
            block = pos;
            lastPlace = placing;
        }
    }
}
