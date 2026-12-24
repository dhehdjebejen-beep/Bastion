package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;

import static dev.bastionac.argus.features.CombatFeatures.*;
import static dev.bastionac.argus.features.PacketFeatures.anyIn;
import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Horizontal pursuit response during sustained, single-target player combat. */
public final class AimKinematics {
    private AimKinematics() {}

    public static final String KEY = "cmb.pursuit_response";
    public static final int MIN_BLOCKS = 20;
    private static final int N = 40, MAX_PING = 160;
    private static final int EXCLUDE = ENV_VEHICLE | ENV_GLIDING | ENV_FLYING | ENV_RIPTIDE | ENV_LIQUID;
    private static final int BAD_STATE = ST_VEHICLE | ST_FLYING | ST_GLIDING | ST_SLEEPING | ST_SCREEN_OPEN
            | ST_STAFF_FROZEN | ST_AUTH_FROZEN | ST_TELEPORT_PENDING;

    private static boolean valid(SessionData.Attack a) {
        return a.has(SessionWriter.Attack.F_PLAYER) && !a.has(SessionWriter.Attack.F_CANCELLED)
                && a.ping > 0 && a.ping <= MAX_PING && a.distance >= 1.4 && a.distance <= 4
                && a.world >= 0 && a.world < 3;
    }

    public record Estimate(int blocks, double mean, double standardError) {}

    public static Estimate analyze(SessionData s, FeatureSet out) {
        return analyze(s, out, teleportTimes(s));
    }

    static Estimate analyze(SessionData s, FeatureSet out, Prim.Longs changes) {
        if (s.attacks.size() < 8 || s.targetT.n < N * 4 || s.moveT.n < N * 4
                || s.moveTick.n != s.moveT.n || s.targetHW.n != s.targetT.n) return new Estimate(0, 0, 0);
        var block = new Block();
        var bursts = new ResponseWindows(s.targetT.n / N);
        long end = Long.MIN_VALUE;
        int n = 0;
        double mean = 0, m2 = 0;
        for (int j = 1; j < s.attacks.size(); j++) {
            var a = s.attacks.get(j);
            if (!valid(a) || a.states < 1 || a.states > s.states.size()) continue;
            int hi = MovementFeatures.lowerBound(s.targetT.a, s.targetT.n, a.t + 1) - 1;
            int lo = hi - N + 1;
            if (lo < 0 || a.t - s.targetT.a[hi] > 80) continue;
            long start = s.targetT.a[lo];
            if (start <= end || a.t - start > 2200 || a.t - start < 1750) continue;
            var state = s.states.get(a.states - 1);
            if (state.gameMode != 0 || state.world != a.world || (state.flags & BAD_STATE) != 0
                    || !state.has(ST_CHUNK_LOADED) || state.ping <= 0 || state.ping > MAX_PING
                    || !(state.mspt > 0 && state.mspt <= 55) || Math.abs(state.ping - a.ping) > 35
                    || Math.abs(a.t - state.t) > 1500) continue;
            int p = j - 1;
            while (p >= 0 && j - p <= 50 && s.attacks.get(p).t >= start) {
                var hit = s.attacks.get(p);
                if (!valid(hit) || hit.targetId != a.targetId || hit.world != a.world
                        || Math.abs(hit.ping - a.ping) > 30) break;
                p--;
            }
            if ((p >= 0 && s.attacks.get(p).t >= start) || a.t - s.attacks.get(p + 1).t < 500) continue;
            if (anyIn(changes, start - 1200, a.t + 200) || anyIn(s.vehicleT, start - 500, a.t)
                    || anyIn(s.velT, start - 400, a.t)) continue;
            if (!block.read(s, a, lo, end)) continue;
            end = a.t;
            double response = block.response(a.ping);
            if (!Double.isFinite(response)) continue;
            bursts.push(a, start, response, changes);
            double residual = response - mean;
            mean += residual / ++n;
            m2 += residual * (response - mean);
        }
        // Discount uncertainty across disjoint blocks; individual ticks are not independent trials.
        double se = n > 1 ? Math.sqrt(m2 / (n - 1) / n) : 0;
        if (n >= MIN_BLOCKS) out.rate(KEY, n * Math.max(0, mean - 2.5 * se), n);
        if (bursts.supported) {
            out.sample("enc.pursuit", bursts.best);
            if (bursts.best > .04) out.moment("enc.pursuit", bursts.at);
        }
        return new Estimate(n, mean, se);
    }

    /** The longest interval fits at most 35 disjoint 1.75 s blocks. */
    private static final class ResponseWindows {
        private static final int[] SPANS = {10000,30000,60000};
        final double[] responses = new double[36];
        final long[] times = new long[36];
        final double z;
        long end, at;
        int blocks, target, world;
        double best;
        boolean supported;

        ResponseWindows(int possible) {
            z = Stats.inverseNormalUpper(.01 / (SPANS.length * (double)possible));
        }

        void push(SessionData.Attack a, long start, double response, Prim.Longs changes) {
            if (target != a.targetId || world != a.world || start-end > 2000 || anyIn(changes,end,start)) blocks = 0;
            end = a.t;
            world = a.world;
            target = a.targetId;
            int i = blocks++ % times.length;
            times[i] = start;
            responses[i] = response;
            for (int span : SPANS) {
                int n = 0;
                double sum = 0, sq = 0;
                for (int j=blocks-1; j>=Math.max(0,blocks-times.length); j--) {
                    int k = j % times.length;
                    if (end-times[k] > span) break;
                    double v = responses[k];
                    sum += v;
                    sq += v*v;
                    n++;
                }
                if (n < 4) continue;
                supported = true;
                // A variance floor keeps a few nearly equal samples from overclaiming precision.
                double variance = Math.max(.08*.08, (sq-sum*sum/n)/(n-1));
                double lower = sum/n - z*Math.sqrt(variance/n);
                if (lower > best) { best = lower; at = end; }
            }
        }
    }

    private static final class Block {
        final double[] x = new double[N], z = new double[N], yaw = new double[N];
        final double[] tx = new double[N], tz = new double[N];
        final double[] width = new double[N];

        boolean read(SessionData s, SessionData.Attack a, int lo, long end) {
            int prev = -1;
            double travel = 0, sweep = 0;
            for (int k = 0; k < N; k++) {
                int i = lo + k;
                long t = s.targetT.a[i];
                int m = MovementFeatures.lowerBound(s.moveT.a, s.moveT.n, t + 1) - 1;
                if (s.targetId.a[i] != a.targetId || m < 0 || m >= a.moves || s.moveT.a[m] <= end || t - s.moveT.a[m] > 60
                        || (s.moveFlags.a[m] & (MV_POS | MV_LOOK)) != (MV_POS | MV_LOOK)
                        || (s.moveEnv.a[m] & EXCLUDE) != 0 || !(Math.abs(s.movePitch.a[m]) <= 65)) return false;
                x[k] = s.moveX.a[m]; z[k] = s.moveZ.a[m]; yaw[k] = s.moveYaw.a[m];
                tx[k] = x[k] + s.targetDX.a[i]; tz[k] = z[k] + s.targetDZ.a[i];
                double distance = Math.hypot(s.targetDX.a[i], s.targetDZ.a[i]);
                width[k] = s.targetHW.a[i];
                if (!Double.isFinite(tx[k] + tz[k] + yaw[k]) || !(distance >= 1.4 && distance <= 5)
                        || !(width[k] >= .15 && width[k] <= .55) || Math.ulp(s.moveYaw.a[m]) > .1f) return false;
                if (k > 0) {
                    long dt = t - s.targetT.a[i - 1], dm = s.moveT.a[m] - s.moveT.a[prev];
                    double step = Math.hypot(tx[k] - tx[k-1], tz[k] - tz[k-1]);
                    if (dt < 20 || dt > 80 || dm < 20 || dm > 80 || m != prev + 1
                            || s.moveTick.a[m] - s.moveTick.a[prev] != 1 || step > .8
                            || Math.hypot(x[k] - x[k-1], z[k] - z[k-1]) > .8
                            || Math.abs(wrap(yaw[k] - yaw[k-1])) > 30) return false;
                    travel += step;
                    sweep += Math.abs(wrap(yaw[k] - yaw[k-1]));
                }
                prev = m;
            }
            return travel >= 2 && sweep >= 20;
        }

        private double bearing(int eye, int target) {
            return yawTo(x[eye], z[eye], tx[target], tz[target]);
        }

        // Turning precedes translation. Subtract the turn due to observer motion alone.
        private double turn(int k, int t) {
            return wrap(yaw[k] - yaw[k-1] - wrap(bearing(k-1, t-1) - bearing(k-2, t-1)));
        }

        double response(int ping) {
            int lag = (int) Math.round((ping + INTERP_MS) / 50);
            // Average the entire timing tolerance; never select the best-fitting delay.
            return (at(lag - 1) + at(lag) + at(lag + 1)) / 3;
        }

        private double at(int lag) {
            double sx = 0, sy = 0, xx = 0, xy = 0, yy = 0;
            // Common support for all delays: three older target positions and four observer positions.
            int first = Math.max(4, 4 + (int) Math.round((MAX_PING + INTERP_MS) / 50));
            int close = 0, count = N - first;
            for (int k = first; k < N; k++) {
                int t = k - lag;
                double b = bearing(k-1, t);
                double d = Math.hypot(tx[t] - x[k-1], tz[t] - z[k-1]);
                if (d < 1 || d > 6) return Double.NaN;
                if (Math.abs(wrap(yaw[k] - b)) <= Math.toDegrees(Math.atan2(width[t], d))) close++;
                // Two-tick changes in angular velocity. Project both target steps from the same eye.
                double u = wrap(b - bearing(k-1, t-1)) - wrap(bearing(k-1, t-2) - bearing(k-1, t-3));
                double v = turn(k, t) - turn(k-2, t-2);
                if (Math.abs(u) > 30 || Math.abs(v) > 45) return Double.NaN;
                sx += u; sy += v; xx += u*u; yy += v*v; xy += u*v;
            }
            xx -= sx*sx / count; yy -= sy*sy / count; xy -= sx*sy / count;
            if (xx < count * .5 * .5 || yy < count * .5 * .5) return Double.NaN;
            return (xy / Math.sqrt(xx*yy)) * close / count;
        }
    }
}
