package dev.bastionac.argus.features;

import dev.bastionac.argus.features.MovementFeatures.Ticks;
import dev.bastionac.argus.features.MovementPredictionEngine.Impulse;
import dev.bastionac.core.PacketCadence;
import dev.bastionac.telemetry.SessionData;

import java.util.ArrayList;
import java.util.List;

import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Position packets plus server observations. Proxy tick markers are never a clock here. */
final class LegacyMovement {
    private LegacyMovement() {}

    private static final int DRY_ONLY = MovementFeatures.EXCLUDE_VERTICAL | ENV_ICE | ENV_WATER_SURFACE;
    private static final int BANK = (MovementFeatures.EXCLUDE_VERTICAL & ~ENV_LIQUID)
            | ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE | ENV_ICE | ENV_CUSHION;

    private static boolean usable(SessionData.State state, long t) {
        return state != null && state.t <= t && t - state.t <= 2000 && state.world != 3
                && state.has(ST_CHUNK_LOADED) && state.ping <= 250 && state.lastTickMs <= 110 && state.mspt <= 80
                && !MovementFeatures.exemptMode(state) && !state.has(ST_TELEPORT_PENDING | ST_AUTH_FROZEN
                | ST_STAFF_FROZEN | ST_SLEEPING | ST_LAVA | ST_CLIMBING | ST_SWIMMING);
    }

    private static boolean probed(SessionData s, long t) {
        int i = MovementFeatures.lowerBound(s.pongT.a, s.pongT.n, t + 1) - 1;
        if (i < 0 || !PacketCadence.timely(t - s.pongT.a[i], s.pongRtt.a[i])) return false;
        // A delayed reply just after a flush also invalidates the leading edge.
        return i + 1 == s.pongT.n || s.pongT.a[i + 1] > t + 500 || s.pongRtt.a[i + 1] <= 200;
    }

    private static boolean reset(SessionData s, long from, long to) {
        return PacketFeatures.anyIn(s.tpSentT, from - 1000, to + 150)
                || PacketFeatures.anyIn(s.tpConfT, from - 500, to + 150)
                || PacketFeatures.anyIn(s.corrT, from - 1000, to + 150)
                || PacketFeatures.anyIn(s.lifeT, from - 5000, to + 150)
                || PacketFeatures.anyIn(s.vehicleT, from - 1500, to + 150);
    }

    static void analyze(SessionData s, Ticks dry, Ticks wet, FeatureSet out) {
        int state = -1, run = 0, steps = 0, k = -1;
        int water = s.recordsWaterSurface ? ENV_WATER_SURFACE : ENV_LIQUID | ENV_WATER_SURFACE;
        for (int m = 0; m < s.moveT.n; m++) {
            if ((s.moveFlags.a[m] & MV_POS) == 0) {
                run = 0;
                continue;
            }
            k++;
            if (k == 0 || k + 1 == wet.n) continue;
            long t = wet.t[k], dt = t - wet.t[k - 1];
            while (state + 1 < s.states.size() && s.states.get(state + 1).t <= t) state++;
            var st = state < 0 ? null : s.states.get(state);
            // R_ENV follows its move: the next packet carries the landing scan.
            if (!wet.valid[k - 1] || !wet.valid[k] || !wet.valid[k + 1] || !wet.ground[k - 1] || !wet.ground[k]
                    || (s.moveFlags.a[m - 1] & s.moveFlags.a[m + 1] & MV_POS) == 0
                    || !PacketCadence.regular(dt) || !PacketCadence.regular(wet.t[k + 1] - t)
                    || !usable(st, t) || !probed(s, t) || reset(s, t, t)
                    || PacketFeatures.anyIn(s.velT, t - 1500, t + 100)) {
                run = 0;
                continue;
            }
            double dy = wet.y[k] - wet.y[k - 1];
            double walk = Math.hypot(wet.x[k] - wet.x[k - 1], wet.z[k] - wet.z[k - 1]);
            int start = wet.env[k], end = wet.env[k + 1];
            if (((start | end) & (BANK | ENV_USING_ITEM)) == 0 && (start & water) != 0
                    && (end & water) != 0 && !wet.hcoll[k] && !st.has(ST_USING_ITEM)
                    && !PacketFeatures.anyIn(s.useT, t - 1000, t + 100)) {
                run = PacketCadence.surfaceStride(dt, walk, dy) ? run + 1 : 0;
                out.rate("move.water_walk", run >= 10 ? 1 : 0, 1);
                if (run >= 10) out.moment("move.water_walk", t);
            } else run = 0;

            if (!dry.valid[k - 1] || !dry.valid[k] || !dry.valid[k + 1] || !dry.ground[k + 1]
                    || ((start | end) & DRY_ONLY) != 0 || (start & end & ENV_SUPPORT) == 0
                    || ((dry.input[k - 1] | dry.input[k]) & IN_JUMP) != 0 || st.has(ST_WATER)
                    || !(dy >= .8 && dy <= 2 && dy > Math.max(.6, st.stepHeight) + .04)
                    || !(walk >= .03 && walk <= .7) || Math.abs(dry.y[k + 1] - dry.y[k]) > .02) continue;
            steps++;
            out.moment("move.step_up", t);
        }
        if (steps >= 3) out.perHour("move.step_up", steps, Math.max(1, s.durationMs()) / 3_600_000.0);
    }

    static List<Impulse> impulses(SessionData s) {
        List<Impulse> results = new ArrayList<>();
        if (s.impulseWindows.isEmpty()) return results;
        // Do not use the ordinary post-velocity exclusion on the response itself.
        Ticks tk = MovementFeatures.byPacket(s, new boolean[s.moveT.n]);
        int state = -1, previous = -1;
        for (var window : s.impulseWindows) {
            int v = window.velocity(), n = window.moves(), last = window.endMove();
            if (v <= previous || v >= s.velT.n || n < 3 || n > 10 || last < n || last >= s.moveT.n
                    || s.velExplosion.a[v] != 0 || (window.endEnv() & DRY_ONLY) != 0) continue;
            long sent = s.velT.a[v], end = s.moveT.a[last], ack = window.ack();
            while (state + 1 < s.states.size() && s.states.get(state + 1).t <= sent) state++;
            if (state < 0 || !usable(s.states.get(state), sent) || s.states.get(state).has(ST_WATER | ST_INVULNERABLE)
                    || window.ping() < sent || window.ping() - sent > 100 || ack < window.ping() || ack - window.ping() > 200
                    || end < ack || end - ack > 110L * n || reset(s, sent, end)
                    || !damageNear(s, sent)
                    || (v > 0 && s.velT.a[v - 1] >= sent - 300) || (v + 1 < s.velT.n && s.velT.a[v + 1] <= end)) continue;
            int k = MovementFeatures.lowerBound(tk.t, tk.n, end);
            if (k < n || k >= tk.n || tk.t[k] != end || tk.t[k - n] > ack
                    || tk.t[k - n + 1] < ack || tk.t[k - n + 1] - ack > 110) continue;
            boolean clean = true;
            for (int j = 0; j <= n; j++) {
                if ((s.moveFlags.a[last - j] & MV_POS) == 0 || s.moveT.a[last - j] != tk.t[k - j]
                        || !tk.valid[k - j] || tk.hcoll[k - j] || (tk.env[k - j] & DRY_ONLY) != 0
                        || (j < n && !PacketCadence.regular(tk.t[k - j] - tk.t[k - j - 1]))) clean = false;
            }
            double h = Math.hypot(s.velX.a[v], s.velZ.a[v]);
            double need = window.minimum();
            if (!clean || !(h >= .3 && h <= 3) || !(need >= .2 && need <= n * h)
                    || !(Math.hypot(window.anchorX() - tk.x[k - n], window.anchorZ() - tk.z[k - n]) < .03)) continue;
            double moved = ((tk.x[k] - window.anchorX()) * s.velX.a[v] + (tk.z[k] - window.anchorZ()) * s.velZ.a[v]) / h;
            if (!Double.isFinite(moved)) continue;
            previous = v;
            // The bound already grants maximum reverse input, jumps and trading hits.
            results.add(new Impulse(sent, end, true, moved + .04 < need * .65,
                    Math.clamp(moved / need, 0, 1), Math.max(0, need - moved), 0, "transaction"));
        }
        return results;
    }

    private static boolean damageNear(SessionData s, long sent) {
        for (int i = MovementFeatures.lowerBound(s.damageT.a, s.damageT.n, sent - 250);
             i < s.damageT.n && s.damageT.a[i] <= sent + 250; i++) {
            if (s.damageAmount.a[i] > 0) return true;
        }
        return false;
    }
}
