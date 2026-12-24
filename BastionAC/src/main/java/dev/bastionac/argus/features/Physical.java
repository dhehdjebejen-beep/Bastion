package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import java.util.*;
import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Corroboration from disjoint clock intervals, used only during offline extraction. */
public final class Physical {
    private Physical() {}

    static int at(Prim.Longs a, long t) {
        return MovementFeatures.lowerBound(a.a, a.n, t);
    }

    static boolean ordered(Prim.Longs a) {
        for (int i = 1; i < a.n; i++) if (a.a[i] < a.a[i - 1]) return false;
        return true;
    }

    static boolean in(Prim.Longs v, long lo, long hi) {
        return PacketFeatures.anyIn(v, lo, hi);
    }

    static SessionData.State state(SessionData s, long time) {
        int l = 0, r = s.states.size();
        while (l < r) {
            int m = (l + r) >>> 1;
            if (s.states.get(m).t <= time) l = m + 1;
            else r = m;
        }
        if (l == 0) return null;
        var st = s.states.get(l - 1);
        if (time - st.t > 1500 || !(st.mspt > 0 && st.mspt <= 55 && st.lastTickMs > 0 && st.lastTickMs <= 120)
                || !st.has(ST_CHUNK_LOADED) || st.has(ST_TELEPORT_PENDING | ST_STAFF_FROZEN | ST_AUTH_FROZEN)) return null;
        return st;
    }

    // The phase range keeps both halves of a stall followed by a catch-up burst.
    // This is a budget for queue uncertainty, not a one-way latency measurement.
    static long phaseRange(Prim.Longs ticks, long from, long to) {
        int first = at(ticks, from) - 1, last = at(ticks, to);
        if (first < 0 || last >= ticks.n || last - first < 2) return Long.MAX_VALUE;
        long lo = 0, hi = 0;
        for (int i = first + 1; i <= last; i++) {
            long dt = ticks.a[i] - ticks.a[i-1];
            if (dt < 10 || dt > 95) return Long.MAX_VALUE;
            long phase = ticks.a[i] - ticks.a[first] - (i - first) * 50L;
            lo = Math.min(lo, phase);
            hi = Math.max(hi, phase);
        }
        return hi - lo;
    }

    public record Network(int total, int qualified, int wins, int epochs, int rawOvertakes,
                          int causal, int bursts, double medianResidual, double lower, boolean sustained,
                          int phaseRejected, int winsBeforeDrift, double medianDrift,
                          int overtakeEpochs, boolean repeatedOvertake) {}

    public static Network net(SessionData s) {
        int total = s.keepAliveT.n, qualified = 0, wins = 0, overtakes = 0, causal = 0, bursts = 0;
        long nextStart = Long.MIN_VALUE, epoch = Long.MIN_VALUE;
        int epochs = 0, phaseRejected = 0, winsBeforeDrift = 0, overtakeEpochs = 0;
        long nextOvertake = Long.MIN_VALUE;
        if (s.protocol < 768 || s.truncated || s.tickEndT.n < 200 || !ordered(s.tickEndT)
                || s.keepAliveRtt.n != total || s.pongT.n != s.pongRtt.n
                || !ordered(s.serverTickT) || !ordered(s.keepAliveT) || !ordered(s.pongT))
            return new Network(total, 0, 0, 0, 0, 0, 0, 0, 0, false, 0, 0, 0, 0, false);
        Prim.Doubles residuals = new Prim.Doubles(), budgets = new Prim.Doubles();
        for (int i = 0; i < total; i++) {
            long end = s.keepAliveT.a[i], rtt = s.keepAliveRtt.a[i], start = end - rtt;
            int before = 0, after = 0, max = 0;
            boolean overtaken = false, strong = false, burst = false, bad = false;
            // Only round trips entirely outside this keep-alive are local controls.
            for (int j = at(s.pongT, start - 6000); j < s.pongT.n && s.pongT.a[j] <= end + 6000; j++) {
                int p = s.pongRtt.a[j];
                long got = s.pongT.a[j], sent = got - p;
                if (sent > start && got < end - 50) overtaken = true;
                if (sent >= start + 50 && got < end - 50) strong = true;
                if (sent > start && Math.abs(end - got) <= 50) burst = true;
                if (p <= 0 || p > 220) bad = true;
                if (sent >= start - 6000 && got < start) before++;
                else if (sent > end && got <= end + 6000) after++;
                else continue;
                max = Math.max(max, p);
            }
            if (overtaken) overtakes++;
            if (burst) bursts++;
            if (bad || burst || before < 2 || after < 2 || rtt <= 0 || rtt > 1000 || start - 6000 <= nextStart
                    || in(s.lifeT, start - 10_000, end + 500) || in(s.tpSentT, start - 1500, end + 500)
                    || in(s.tpConfT, start - 1500, end + 500)
                    || in(s.corrT, start - 1500, end + 500) || state(s, start) == null || state(s, end) == null) continue;
            long drift = phaseRange(s.tickEndT, start - 500, end + 500);
            long server = s.serverTickT.n == 0 ? 0 : phaseRange(s.serverTickT, start - 500, end + 500);
            if (drift > 50 || server > 50) { phaseRejected++; continue; }
            drift += server;
            budgets.add(drift);
            nextStart = end + 6000;
            qualified++;
            if (rtt - max > 50) winsBeforeDrift++;
            long residual = rtt - max - drift;
            residuals.add(residual);
            if (residual > 50) {
                if (strong) {
                    causal++;
                    if (end >= nextOvertake) { overtakeEpochs++; nextOvertake = end + 60_000; }
                }
                wins++;
                if (end >= epoch) {
                    epochs++;
                    epoch = end + 60_000;
                }
            }
        }
        double lower = Stats.wilsonLower(wins, qualified);
        boolean sustained = qualified >= 12 && qualified * 3 >= total * 2 && epochs >= 3 && lower > .5;
        return new Network(total, qualified, wins, epochs, overtakes, causal, bursts,
                qualified == 0 ? 0 : Stats.percentile(residuals.a,residuals.n,.5), lower, sustained, phaseRejected,
                winsBeforeDrift, qualified == 0 ? 0 : Stats.percentile(budgets.a,budgets.n,.5), overtakeEpochs,
                sustained && overtakeEpochs >= 2);
    }

    private static final int FLOOR = ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE;
    private static final int EXCLUDED = MovementFeatures.EXCLUDE_VERTICAL | ENV_ICE | ENV_CUSHION | ENV_USING_ITEM;

    static boolean routine(SessionData s, long time) {
        var st = state(s, time);
        int p = at(s.pongT, time + 1) - 1;
        if (p >= 0 && time - s.pongT.a[p] <= 10_000 && s.pongRtt.a[p] > 220) return false;
        return st != null && st.ping >= 0 && st.ping <= 180 && !PacketFeatures.delayed(s,time)
                && st.world != 3 && !MovementFeatures.exemptMode(st)
                && !st.has(ST_WATER | ST_LAVA | ST_CLIMBING | ST_SWIMMING | ST_SLEEPING | ST_USING_ITEM);
    }

    static boolean flat(MovementFeatures.Ticks t, int i) {
        return t.valid[i] && t.hasPos[i] && t.ground[i] && !t.hcoll[i] && (t.env[i] & (FLOOR | EXCLUDED)) == FLOOR;
    }

    static double horizontal(MovementFeatures.Ticks t, int i) {
        return Math.hypot(t.x[i] - t.x[i - 1], t.z[i] - t.z[i - 1]);
    }

    // Require renewed propulsion, not just movement as a screen opens.
    static boolean driven(SessionData s, MovementFeatures.Ticks t, int i) {
        if (i < 2 || !flat(t,i) || !flat(t,i-1) || !flat(t,i-2) || !routine(s, t.t[i])) return false;
        long dt = t.t[i] - t.t[i-1];
        if (dt < 15 || dt > 90 || (t.input[i] & MovementFeatures.INPUT_MOVE) == 0
                || (t.input[i] & (IN_JUMP | IN_SNEAK)) != 0 || t.y[i] != t.y[i-1] || t.y[i-1] != t.y[i-2]) return false;
        double speed = horizontal(t,i);
        double[] dir = MovementFeatures.inputDirection(t.input[i],t.yaw[i]);
        if (dir == null || !Double.isFinite(t.yaw[i])
                || (t.x[i]-t.x[i-1])*dir[0] + (t.z[i]-t.z[i-1])*dir[1] < .8*speed) return false;
        // Even airborne drag preserves at most 91% without a fresh impulse.
        return speed >= .12 && speed <= .45 && speed - .91 * horizontal(t,i-1) > .012;
    }

    public record Inventory(int pairs, int drivenPairs, int epochs, int provenTicks, int longest, boolean sustained) {}

    private static boolean ordinaryClick(SessionData s, int i) {
        int action = s.clickAction.a[i];
        return s.clickSlot.a[i] >= 0 && s.clickButton.a[i] >= 0 && s.clickButton.a[i] <= 1 && (action == 0 || action == 1)
                && s.clickSync.a[i] == 0 && s.clickScreenOpen.a[i] == 0;
    }

    // A retained moment is an extra prerequisite, never a second vote. A missing or
    // capped moment and an ambiguous same-time pair cannot add corroboration.
    private static boolean original(FeatureSet fs, String key, Prim.Longs events, int i) {
        if (i > 0 && events.a[i-1] == events.a[i] || i+1 < events.n && events.a[i+1] == events.a[i]) return false;
        FeatureSet.Acc a = fs.raw().get(key);
        return a != null && in(a.moments, events.a[i], events.a[i]);
    }

    public static Inventory inventory(SessionData s, FeatureSet fs) {
        if (s.protocol < 768 || !s.hasInput || s.truncated || s.tickEndT.n < 200 || s.moveT.n < 3 || s.clickT.n < 12
                || s.moveTick.n != s.moveT.n || s.pongT.n != s.pongRtt.n
                || s.clickT.n != s.clickAction.n || s.clickT.n != s.clickSlot.n || s.clickT.n != s.clickScreenOpen.n
                || s.clickT.n != s.clickSync.n || s.clickT.n != s.clickButton.n || !ordered(s.pongT)
                || !ordered(s.clickT) || !ordered(s.closeT) || !ordered(s.tickEndT) || !ordered(s.moveT))
            return new Inventory(0,0,0,0,0,false);
        MovementFeatures.Ticks tk = null;
        int first = s.moveTick.a[0];
        int pairs = 0, driven = 0, epochs = 0, proven = 0, longest = 0, chain = 0, length = 0;
        long next = Long.MIN_VALUE;
        for (int c = 1; c < s.clickT.n; c++) {
            long a = s.clickT.a[c-1], b = s.clickT.a[c];
            int left = at(s.moveT, a + 1), right = at(s.moveT, b) - 1;
            boolean ok = b - a >= 100 && b - a <= 600 && right > left && !in(s.closeT, a, b)
                    && ordinaryClick(s,c-1) && ordinaryClick(s,c) && s.clickSync.a[c-1] == s.clickSync.a[c]
                    && s.clickScreenOpen.a[c-1] == s.clickScreenOpen.a[c] && phaseRange(s.tickEndT,a,b) <= 50;
            int ticks = 0;
            if (ok) {
                if (tk == null) tk = MovementFeatures.byClientTick(s, MovementFeatures.excluded(s));
                int lo = s.moveTick.a[left] - first, hi = s.moveTick.a[right] - first;
                ok = lo >= 0 && hi < tk.n && hi > lo && hi - lo < 12 && tk.t[lo] - a <= 90 && b - tk.t[hi] <= 90;
                if (ok) {
                    pairs++;
                    ok = original(fs,"inv.click_motion",s.clickT,c-1) && original(fs,"inv.click_motion",s.clickT,c);
                    for (int i = lo; ok && i <= hi; i++) {
                        if (!driven(s,tk,i) || tk.t[i] <= a || tk.t[i] >= b) { ok = false; break; }
                        ticks++;
                    }
                }
            }
            if (!ok) { chain = length = 0; continue; }
            driven++;
            if (a < next) continue;
            chain++;
            length += ticks;
            longest = Math.max(longest, length);
            if (chain >= 3 && length >= 9) {
                epochs++;
                proven += length;
                next = b + 3000;
                length = chain = 0;
            }
        }
        return new Inventory(pairs, driven, epochs, proven, longest, epochs >= 3 && proven >= 40);
    }

    public record Mining(int severe, int epochs, int distinct, boolean sustained) {}

    public static Mining mining(SessionData s, FeatureSet fs) {
        if (s.protocol < 768 || s.truncated || s.tickEndT.n < 200 || s.moveT.n < 3 || !ordered(s.actionT)
                || s.moveTick.n != s.moveT.n || s.pongT.n != s.pongRtt.n || s.actionT.n < 24
                || s.actionExposed.n != s.actionT.n || s.actionTool.n != s.actionT.n || s.actionState.n != s.actionT.n
                || s.actionTick.n != s.actionT.n || s.actionSlots.n != s.actionT.n || s.actionMoves.n != s.actionT.n
                || !ordered(s.pongT) || !ordered(s.tickEndT) || !ordered(s.moveT)) return new Mining(0,0,0,false);
        MovementFeatures.Ticks tk = null;
        int first = s.moveTick.a[0], hits = 0, epochs = 0;
        long next = Long.MIN_VALUE;
        Set<Long> targets = new HashSet<>();
        for (int i = 1; i < s.actionT.n; i++) {
            int j = i - 1;
            if (s.actionKind.a[i] != 2 || s.actionKind.a[j] != 0 || s.actionPos.a[i] != s.actionPos.a[j]
                    || s.actionState.a[i] != s.actionState.a[j] || s.actionTool.a[i] != s.actionTool.a[j]
                    || s.actionSlots.a[j] != s.actionSlots.a[i] || s.actionExposed.a[j] <= 0
                    || !original(fs,"mine.break_early",s.actionT,i)) continue;
            long a = s.actionT.a[j], b = s.actionT.a[i];
            float required = s.actionBreakTicks.a[j];
            if (!Float.isFinite(required) || required < 6 || b <= a || !routine(s,a) || !routine(s,b)
                    || state(s,a).effects.length != 0 || state(s,b).effects.length != 0
                    || in(s.slotT, a-500, b+100) || in(s.clickT, a-500, b+100) || phaseRange(s.tickEndT, a-100, b+100) > 50) continue;
            int ticks = Math.max(s.actionTick.a[i]-s.actionTick.a[j],at(s.tickEndT, b+1) - at(s.tickEndT, a));
            if (ticks <= 0 || Math.max(ticks, (b-a)/50.0) + 1 > .5 * required) continue;
            int m = Math.min(s.actionMoves.a[j]-1,at(s.moveT, a+1)-1), n = at(s.moveT, b);
            if (m < 0 || n >= s.moveT.n || a-s.moveT.a[m] > 100 || s.moveT.a[n]-b > 100) continue;
            if (tk == null) tk = MovementFeatures.byClientTick(s, MovementFeatures.excluded(s));
            int lo = s.moveTick.a[m]-first, hi = s.moveTick.a[n]-first;
            if (lo < 0 || hi >= tk.n || hi <= lo) continue;
            boolean ok = true;
            for (int k = lo; k <= hi; k++) if (!flat(tk,k) || tk.y[k] != tk.y[lo]) { ok = false; break; }
            if (!ok) continue;
            hits++;
            targets.add(s.actionPos.a[j]);
            if (b >= next) { epochs++; next = b+3000; }
        }
        return new Mining(hits, epochs, targets.size(), hits >= 12 && epochs >= 3 && targets.size() >= 3);
    }
}
