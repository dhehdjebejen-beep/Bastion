package dev.bastionac.argus.features;

import dev.bastionac.core.MathUtil;
import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;

import static dev.bastionac.telemetry.TelemetryFormat.MV_LOOK;
import static dev.bastionac.telemetry.TelemetryFormat.MV_POS;

/**
 * Aim and clicking. A hand on a mouse is noisy in specific ways: its rotation
 * steps sit on the sensitivity grid, it rarely repeats a step exactly, it
 * misses the centre of a hitbox by a few degrees and its clicks have a
 * heavy tail. An aim module is smooth, exact, centred and evenly random.
 *
 * <p>Rotations are raw floats. Accumulated headings can be normalized by
 * the client or protocol; only outward discontinuities retain wrap evidence.
 */
public final class CombatFeatures {

    /** Hits above this ping (ms) do not count towards the reach statistic. */
    static final int REACH_MAX_PING = 150;

    private CombatFeatures() {}

    private static final float CENTER_ANGLE = 1.2f;
    private static final double CENTER_COS = Math.cos(Math.toRadians(CENTER_ANGLE));

    // A stationary view may repeatedly intersect newly arriving targets. Even a
    // new entity id is not evidence of a new aim adjustment. Keep every trial in
    // the denominator: removing stationary misses could raise a mixed score.
    private static boolean turned(SessionData.Attack previous, SessionData.Attack a) {
        return previous == null || previous.pitch != a.pitch || wrap(previous.yaw - a.yaw) != 0;
    }

    private static boolean acquired(SessionData s, SessionData.Attack previous, SessionData.Attack a) {
        if (!turned(previous, a)) return false;
        if (previous == null) return true;
        // Reproject the previous view from the current eye. Translation alone is
        // not a turn, and the entity type alone does not establish motion.
        double x = a.cx - a.eyeX, y = a.cy - a.eyeY, z = a.cz - a.eyeZ;
        double yaw = Math.toRadians(previous.yaw), pitch = Math.toRadians(previous.pitch);
        double dot = Math.cos(pitch) * (z * Math.cos(yaw) - x * Math.sin(yaw)) - y * Math.sin(pitch);
        if (dot < CENTER_COS * Math.sqrt(x*x + y*y + z*z)) return true;
        // The server's current centre is not a proxy for a moving player's
        // rendered centre. Leave that comparison to the historical track.
        return a.has(dev.bastionac.telemetry.SessionWriter.Attack.F_PLAYER) && movingTarget(s, a);
    }

    public static void analyze(SessionData s, FeatureSet out) {
        analyze(s, out, AttackSequences::continuousUse);
    }

    public static void analyze(SessionData s, FeatureSet out, java.util.function.IntPredicate continuousUse) {
        InteractionFeatures.combat(s, out);
        double hours = Math.max(1e-6, s.durationMs() / 3_600_000.0);
        Prim.Longs tpTimes = teleportTimes(s);
        Prim.Longs attackTimes = attackTimes(s);
        rotationShape(s, out, tpTimes, hours, attackTimes);
        if (s.attacks.isEmpty()) return;
        AttackSequences.analyze(s, out, continuousUse);

        long center = 0, centerJudged = 0, snaps = 0;
        SessionData.Attack previous = null;
        // Index by attack, not timestamp: a released queue can contain multiple targets.
        double[] opening = new double[s.attacks.size()];
        for (int i = 0; i < s.attacks.size(); i++) {
            SessionData.Attack a = s.attacks.get(i);
            if (a.distance > 1.5f) {
                centerJudged++;
                if (a.aimError < CENTER_ANGLE && acquired(s, previous, a)) center++;
                previous = a;
            }
            if (a.distance > 1.0f) out.sample("cmb.aim_error", a.aimError);
            // Reach is measured against the target's box as the server has it
            // now; at a high ping the player legitimately hit where it was a
            // few ticks ago. Those hits are set aside instead of excusing every
            // hit by a ping allowance (the realtime check does the lag
            // compensation with the hitbox history).
            boolean player = a.has(dev.bastionac.telemetry.SessionWriter.Attack.F_PLAYER);
            opening[i] = opened(s, a);
            if (player && a.ping <= REACH_MAX_PING) {
                double opened = opening[i];
                double range=CombatPredictionEngine.range(s,a.t);
                double distance = a.distance - (Double.isNaN(opened) ? 0 : Math.max(0, opened)) - (range - 3);
                out.sample("cmb.reach", distance);
                var state = a.states > 0 ? s.states.get(a.states - 1) : null;
                if (distance > REACH_LINE && (!Double.isFinite(opened) || a.world == 3
                        || state != null && state.gameMode != 0)) out.acc("cmb.reach").unverified++;
            }
            if (flickBefore(s, a.t) > 25.0) snaps++;
        }
        out.rate("cmb.aim_center", center, centerJudged);

        out.rate("cmb.snap", snaps, s.attacks.size());

        // Clicking rhythm: intervals inside streaks (a second's pause ends a
        // streak) and inside the rhythm itself. A pause of 0.8 s between two
        // flurries used to land in the sample too, and one such pause in thirty
        // clicks drowned the evenness of an autoclicker completely (3.3).
        Prim.Longs clicks = new Prim.Longs();
        for (int i = 0; i < s.swingT.n; i++) if (PacketFeatures.anyIn(attackTimes,s.swingT.a[i]-1000,s.swingT.a[i]+1000))
            clicks.add(s.swingT.a[i]);
        // Existing swing packets preserve attempted clicks when the crosshair
        // misses a target. Sparse old recordings fall back to landed attacks.
        if (clicks.n < 30) clicks = attackTimes;
        ClickDynamics.analyze(s, clicks, tpTimes, out);
        Prim.Doubles gaps = new Prim.Doubles();
        for (int i = 1; i < clicks.n; i++) {
            long dt = clicks.a[i] - clicks.a[i - 1];
            if (dt > 0 && dt < 1000) gaps.add(dt);
        }
        if (gaps.n >= 4) {
            double cut = RHYTHM_CUT * Stats.percentile(gaps.a, gaps.n, .5);
            long quantized=0,covered=0;
            for (int i=0;i<gaps.n;i++) if(gaps.a[i]<=cut) {
                covered++;
                if(Math.abs(gaps.a[i]/50-Math.rint(gaps.a[i]/50))<.04)quantized++;
            }
            // A rhythm resolved only to movement ticks cannot establish mouse
            // regularity: fast honest clicks can be drained by the same tick.
            boolean tickQuantized=covered>0&&quantized>=covered*.98;
            for (int i = 0; i < gaps.n; i++) {
                if (gaps.a[i] > cut || tickQuantized) continue;
                out.sample("cmb.click_rhythm", gaps.a[i]);
                out.sample("cmb.rhythm_kurt", gaps.a[i]);
            }
        }
        double[] errors = lagCompensatedAim(s, out);
        trackLag(s, out);
        AimKinematics.analyze(s, out, tpTimes);
        encounters(s, out, opening, errors);
        CombatPredictionEngine.analyze(s, out, tpTimes, attackTimes, opening, errors);
    }

    static Prim.Longs attackTimes(SessionData s) {
        Prim.Longs times = new Prim.Longs();
        for (var a : s.attacks) times.add(a.t);
        return times;
    }

    /** Hits on one target with no pause longer than this are one encounter. */
    static final long ENCOUNTER_GAP_MS = 5_000;
    /** Judged hits an encounter needs before it says anything. */
    static final int ENCOUNTER_MIN_HITS = 12;

    /**
     * The worst single fight (3.5 beta). Every other combat feature pools the
     * whole window, so a module switched on for ten seconds of a long session
     * — a "toggler" — drowned in the honest fights around it. Here the hits
     * are cut into encounters (one target, no pause over five seconds), each
     * encounter's share of hits dead on target is taken at the lower bound of
     * its 99 % interval (a short fight is never read better than it can
     * support), and the feature is the highest of those bounds: one fight
     * played by a module stands out however much honest play surrounds it.
     */
    private static void encounters(SessionData s, FeatureSet out, double[] opening, double[] errors) {
        java.util.List<SessionData.Attack> a = s.attacks;
        int i = 0;
        while (i < a.size()) {
            int target = a.get(i).targetId;
            int j = i + 1;
            while (j < a.size() && a.get(j).targetId == target && a.get(j).t - a.get(j - 1).t <= ENCOUNTER_GAP_MS) j++;
            if (j - i >= ENCOUNTER_MIN_HITS) encounter(s, i, j, out, opening, errors);
            i = j;
        }
    }

    private static void encounter(SessionData s, int start, int end, FeatureSet out, double[] opening, double[] errors) {
        int lcJudged = 0, lcCentre = 0, judged = 0, centre = 0, reachJudged = 0, over = 0;
        Prim.Doubles lcErrors = new Prim.Doubles();
        SessionData.Attack previous = null;
        for (int i = start; i < end; i++) {
            SessionData.Attack a = s.attacks.get(i);
            if (a.distance > 1.5f) {
                judged++;
                if (a.aimError < CENTER_ANGLE && acquired(s, previous, a)) centre++;
                double lc = errors[i];
                if (!Double.isNaN(lc)) {
                    lcJudged++;
                    lcErrors.add(lc);
                    if (lc < 1.0 && turned(previous, a)) lcCentre++;
                }
                previous = a;
            }
            if (a.has(dev.bastionac.telemetry.SessionWriter.Attack.F_PLAYER)) {
                double opened = opening[i];
                if (!Double.isNaN(opened)) {
                    reachJudged++;
                    if (a.distance > REACH_LINE + (CombatPredictionEngine.range(s,a.t)-3) + Math.max(0, opened) + Math.max(0, a.ping) * 0.0005) over++;
                }
            }
        }
        if (lcJudged >= ENCOUNTER_MIN_HITS) {
            out.sample("enc.aim_lc_center", Stats.wilsonLower(lcCentre, lcJudged));
            out.sample("enc.aim_lc_error", Stats.percentile(lcErrors.a, lcErrors.n, .5));
        }
        if (judged >= ENCOUNTER_MIN_HITS) out.sample("enc.aim_center", Stats.wilsonLower(centre, judged));
        if (reachJudged >= ENCOUNTER_MIN_HITS) out.sample("enc.reach_over", Stats.wilsonLower(over, reachJudged));
    }

    /**
     * How far the hit missed the target <em>as the player saw it</em>: the
     * server measures against where the target is now, but the player aimed
     * at where it was a round trip plus the interpolation earlier — and on a
     * 100 ms ping a moving target has gone several degrees by then. That
     * made a KillAura on an ordinary ping miss "like a human" by the plain
     * aim error (3.3, found in Argus Lab). Here the error is the smallest
     * against the target's track over the window the player could have seen
     * it in (a round trip plus the interpolation ago, give or take a tick): a
     * module that aims at the target it sees lands at ≈ 0°.
     */
    private static double[] lagCompensatedAim(SessionData s, FeatureSet out) {
        long centre = 0, judged = 0, blind = 0, blindJudged = 0;
        SessionData.Attack previous = null;
        double[] errors = new double[s.attacks.size()];
        for (int i = 0; i < s.attacks.size(); i++) {
            SessionData.Attack a = s.attacks.get(i);
            if (a.distance <= 1.5f) { errors[i] = Double.NaN; continue; }
            boolean fresh = turned(previous, a);
            previous = a;
            double lc = lagCompensatedError(s, a);
            errors[i] = lc;
            // "Behind the back" against where the player saw the target. On a
            // high ping a target can run past the player's shoulder before
            // the hit reaches the server: without its track only a low-ping
            // hit is judged (3.3, found in Argus Lab).
            if (!Double.isNaN(lc) || a.ping <= REACH_MAX_PING) {
                blindJudged++;
                if ((Double.isNaN(lc) ? a.aimError : lc) > 60) blind++;
            }
            if (Double.isNaN(lc)) continue;   // no track yet: the first hit of a fight
            judged++;
            if (fresh && lc < 1.0) centre++;
            out.sample("cmb.aim_lc_error", lc);
        }
        out.rate("cmb.aim_lc_center", centre, judged);
        out.rate("cmb.blind_hit", blind, blindJudged);
        return errors;
    }

    /** The smallest aim error against where the player could have seen the target, or NaN without a track. */
    static double lagCompensatedError(SessionData s, SessionData.Attack a) {
        // Holding a mouse on an immobile target is ordinary play. A track must
        // contain actual target motion before centering is evidence of tracking.
        // Reconstruct world X/Z: target deltas themselves include the player's movement.
        if (!movingTarget(s,a)) return Double.NaN;
        int now = lastPos(s, a.t);
        if (now < 0) return Double.NaN;
        // The eyes' offset from the reported position (standing or sneaking).
        double ex = a.eyeX - s.moveX.a[now], ey = a.eyeY - s.moveY.a[now], ez = a.eyeZ - s.moveZ.a[now];
        // A client turns before it moves in a tick: the aim may have been
        // taken from the position one move earlier (a step at 3 blocks is
        // several degrees of parallax).
        int before = lastPos(s, s.moveT.a[now] - 1);
        int ping = Math.max(0, a.ping);
        long seen = a.t - ping - (long) INTERP_MS;
        long from = seen - LC_SLACK_MS, to = Math.min(a.t, seen + LC_SLACK_MS);
        double yr = Math.toRadians(a.yaw), pr = Math.toRadians(a.pitch);
        double lx = -Math.sin(yr) * Math.cos(pr), ly = -Math.sin(pr), lz = Math.cos(yr) * Math.cos(pr);
        double best = Double.NaN;
        for (int i = MovementFeatures.lowerBound(s.targetT.a, s.targetT.n, from);
             i < s.targetT.n && s.targetT.a[i] <= to; i++) {
            if (s.targetId.a[i] != a.targetId) continue;
            int then = lastPos(s, s.targetT.a[i]);
            if (then < 0) continue;
            // Where the target was, in the world; looked at from where the eyes are.
            double wx = s.moveX.a[then] + ex + s.targetDX.a[i];
            double wy = s.moveY.a[then] + ey + s.targetDY.a[i];
            double wz = s.moveZ.a[then] + ez + s.targetDZ.a[i];
            for (int j = 0; j < (before < 0 ? 1 : 2); j++) {
                int e = j == 0 ? now : before;
                double dx = wx - (s.moveX.a[e] + ex), dy = wy - (s.moveY.a[e] + ey), dz = wz - (s.moveZ.a[e] + ez);
                double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (len < 1e-6) continue;
                double cos = (lx * dx + ly * dy + lz * dz) / len;
                double err = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, cos))));
                best = Double.isNaN(best) ? err : Math.min(best, err);
            }
        }
        return best;
    }

    static boolean movingTarget(SessionData s, SessionData.Attack a) {
        double firstX=Double.NaN,firstZ=0;
        for(int i=MovementFeatures.lowerBound(s.targetT.a,s.targetT.n,a.t-500);
            i<s.targetT.n&&s.targetT.a[i]<=a.t;i++) {
            if(s.targetId.a[i]!=a.targetId)continue;
            int then=lastPos(s,s.targetT.a[i]);
            if(then<0)continue;
            double x=s.moveX.a[then]+s.targetDX.a[i],z=s.moveZ.a[then]+s.targetDZ.a[i];
            if(Double.isNaN(firstX)) {firstX=x;firstZ=z;}
            else if(Math.hypot(x-firstX,z-firstZ)>.15)return true;
        }
        return false;
    }

    /** Give or take this much around "a round trip plus the interpolation ago". */
    static final long LC_SLACK_MS = 60;

    /** The stretch of play before a hit one reaction value is read from. */
    static final long LAG_WINDOW_MS = 2500;

    /**
     * Reaction time of the aim. In the 2.5 seconds before a hit, the
     * target's turning (from its track — its own moves only, see below) and
     * the player's turning are two series; their changes (a jink of the
     * target is a spike, and so is the answer to it) are correlated at every
     * lag, counted from "a round trip plus the interpolation" — the moment
     * the player could first have seen the jink. A hand needs 150–300 ms (3–6
     * ticks) for a jink it could not foresee; an aim module — a full aura, a
     * smooth one, an aim assist — answers the target it sees at once.
     *
     * <p>One window alone is too short (its correlations scatter by ±0.15), so
     * {@link #POOL} windows are pooled into one profile; each profile gives a
     * reaction lag (the best lag, {@code cmb.track_lag}) and the strength of
     * the answer with no reaction at all ({@code cmb.track_instant}) (3.3).
     */
    static void trackLag(SessionData s, FeatureSet out) {
        long next = Long.MIN_VALUE;
        Prim.Ints idx = new Prim.Ints();
        Profile prof = new Profile();
        for (SessionData.Attack a : s.attacks) {
            if (a.t < next) continue;
            idx.n = 0;
            for (int i = MovementFeatures.lowerBound(s.targetT.a, s.targetT.n, a.t - LAG_WINDOW_MS);
                 i < s.targetT.n && s.targetT.a[i] <= a.t; i++) {
                if (s.targetId.a[i] == a.targetId) idx.add(i);
            }
            int n = idx.n;
            if (n < 35) continue;
            long span = s.targetT.a[idx.a[n - 1]] - s.targetT.a[idx.a[0]];
            if (span > (n - 1) * 70L) continue;   // gaps in the track: not a tick-by-tick series
            // The bearing changes the target's own motion made, seen from where
            // the player stood at each tick. The player's own strafing turns the
            // bearing too, but a player knows where it is going and turns for
            // that without any reaction time — counted in, it would make every
            // strafing hand look like a module.
            double[] dt = new double[n - 1], own = new double[n];
            boolean ok = true;
            double prevX = 0, prevZ = 0;
            for (int k = 0; k < n; k++) {
                int i = idx.a[k];
                int m = lastLook(s, s.targetT.a[i]), p = lastPos(s, s.targetT.a[i]);
                if (m < 0 || p < 0) {
                    ok = false;
                    break;
                }
                own[k] = s.moveYaw.a[m];
                double px = s.moveX.a[p], pz = s.moveZ.a[p];
                double tx = px + s.targetDX.a[i], tz = pz + s.targetDZ.a[i];
                if (k > 0) dt[k - 1] = wrap(yawTo(px, pz, tx, tz) - yawTo(px, pz, prevX, prevZ));
                prevX = tx;
                prevZ = tz;
            }
            if (!ok) continue;
            unwrap(own);
            double expect = (Math.max(0, a.ping) + INTERP_MS) / 50.0;
            prof.add(diff(dt), diff(diff(own)), (int) Math.round(expect), expect);
            next = a.t + LAG_WINDOW_MS;
            if (prof.windows >= POOL) prof.emit(out);
        }
        if (prof.windows >= POOL / 2) prof.emit(out);
    }

    /** Windows pooled into one reaction profile. */
    static final int POOL = 6;
    /** Lags looked at, counted from the first moment the player could have seen the target's move. */
    static final int REL_MIN = -2, REL_MAX = 14;
    static final double LAG_CORRELATION_SIGMA = 3.5;
    static final double INSTANT_CORRELATION_SIGMA = 2.8;
    static final double MIN_TRACK_CORRELATION = 0.15;

    /** Correlation sums of the target's and the player's turning changes, per lag, over several windows. */
    static final class Profile {
        final double[] sxy = new double[REL_MAX - REL_MIN + 1];
        final double[] sxx = new double[sxy.length], syy = new double[sxy.length];
        final double[] information = new double[sxy.length];
        int windows;
        double offset;

        void add(double[] at, double[] aw, int l0, double expect) {
            for (int r = REL_MIN; r <= REL_MAX; r++) {
                int lag = l0 + r;
                if (lag < 0) continue;
                int n = Math.min(at.length, aw.length - lag);
                if (n < 25) continue;
                double ma = 0, mb = 0;
                for (int k = 0; k < n; k++) {
                    ma += at[k];
                    mb += aw[k + lag];
                }
                ma /= n;
                mb /= n;
                int j = r - REL_MIN;
                double xx=0, yy=0;
                for (int k = 0; k < n; k++) {
                    double x = at[k] - ma, y = aw[k + lag] - mb;
                    sxy[j] += x * y;
                    sxx[j] += x * x;
                    syy[j] += y * y;
                    xx+=x*x;yy+=y*y;
                }
                // Differencing reuses source ticks. Bartlett's variance estimate
                // discounts the two overlapping differences before pooling
                // independent encounter windows as Fisher information.
                double variance=1;
                if(xx>1e-12&&yy>1e-12)for(int distance=1;distance<=2;distance++) {
                    double ax=0,ay=0;
                    for(int k=0;k<n-distance;k++) {
                        ax+=(at[k]-ma)*(at[k+distance]-ma);
                        ay+=(aw[k+lag]-mb)*(aw[k+lag+distance]-mb);
                    }
                    variance+=2*(ax/xx)*(ay/yy);
                }
                information[j]+=Math.max(0,n/Math.max(1,variance)-3);
            }
            offset += l0 - expect;
            windows++;
        }

        void emit(FeatureSet out) {
            int best = -1;
            double bestCorr = -1, instant = 0;
            boolean instantAvailable = false;
            for (int j = 0; j < sxy.length; j++) {
                if (sxx[j] <= 1e-12 || syy[j] <= 1e-12) continue;
                double c = sxy[j] / Math.sqrt(sxx[j] * syy[j]);
                if (c > bestCorr) {
                    bestCorr = c;
                    best = j;
                }
                int r = j + REL_MIN;
                if (r >= -1 && r <= 1 && information[j] > 0) {
                    instantAvailable = true;
                    instant = Math.max(instant, correlationLower(c, information[j], INSTANT_CORRELATION_SIGMA));
                }
            }
            // Searching seventeen delays selects noise peaks too. A 3.5-sigma
            // Fisher margin controls that search at approximately 99% family
            // confidence; a weak peak cannot establish a reaction-time sample.
            boolean lagSupported = best >= 0
                    && correlationLower(bestCorr, information[best], LAG_CORRELATION_SIGMA) >= MIN_TRACK_CORRELATION;
            if (lagSupported) {
                out.sample("cmb.track_lag", best + REL_MIN + offset / windows);
            }
            // The instantaneous answer searches only three delays. Its one-sided
            // 2.8-sigma Fisher margin has a Bonferroni family error below 1%:
            // 3 * P(Z > 2.8) = 0.007665. Its positive measurement needs only its
            // own supported lower bound, regardless of the reaction-time search.
            // Keep measured lower bounds at or below 0.15 as population controls
            // when the stricter lag search establishes actual tracking. These
            // controls cannot yield positive evidence: their references are
            // nonnegative and the instantaneous scale is at least 0.05. Including
            // unrelated uncertain windows would instead change the profile median.
            if (instantAvailable && (instant >= MIN_TRACK_CORRELATION || lagSupported))
                out.sample("cmb.track_instant", instant);
            java.util.Arrays.fill(sxy, 0);
            java.util.Arrays.fill(sxx, 0);
            java.util.Arrays.fill(syy, 0);
            java.util.Arrays.fill(information, 0);
            windows = 0;
            offset = 0;
        }
    }

    static double correlationLower(double correlation, double information, double sigma) {
        if(information<=0||correlation<=0)return 0;
        double bounded=Math.min(1-1e-12,correlation);
        double fisher=.5*Math.log((1+bounded)/(1-bounded));
        return Math.max(0,Math.tanh(fisher-sigma/Math.sqrt(information)));
    }

    /** The last move with a position at or before {@code t}, or −1. */
    static int lastPos(SessionData s, long t) {
        int i = MovementFeatures.lowerBound(s.moveT.a, s.moveT.n, t + 1) - 1;
        for (int k = 0; k < 10 && i >= 0; k++, i--) {
            if ((s.moveFlags.a[i] & MV_POS) != 0) return i;
        }
        return -1;
    }

    /** The yaw that looks from (x, z) at (tx, tz), in degrees. */
    static double yawTo(double x, double z, double tx, double tz) {
        return Math.toDegrees(Math.atan2(-(tx - x), tz - z));
    }

    /** The last move with a rotation at or before {@code t}, or −1. */
    static int lastLook(SessionData s, long t) {
        int i = MovementFeatures.lowerBound(s.moveT.a, s.moveT.n, t + 1) - 1;
        for (int k = 0; k < 10 && i >= 0; k++, i--) {
            if ((s.moveFlags.a[i] & MV_LOOK) != 0) return i;
        }
        return -1;
    }

    static void unwrap(double[] v) {
        for (int i = 1; i < v.length; i++) v[i] = v[i - 1] + wrap(v[i] - v[i - 1]);
    }

    static double[] diff(double[] v) {
        double[] d = new double[Math.max(0, v.length - 1)];
        for (int i = 0; i < d.length; i++) d[i] = v[i + 1] - v[i];
        return d;
    }


    /** A click gap longer than this many median gaps is a pause, not the rhythm. */
    static final double RHYTHM_CUT = 2.5;
    /** Past this distance (plus how far the target could have backed off) a vanilla hand cannot have hit. */
    static final double REACH_LINE = 3.1;

    /**
     * Share of hits on players past {@link #REACH_LINE}. The 95th percentile
     * rests on its last few hits; this counts every one of them, so a steady
     * +0.4 blocks shows after thirty hits instead of three hundred (3.3).
     *
     * <p>Every ping counts. The distance is measured to where the target is on
     * the server; the player swung at where it was a whole round trip plus the
     * client's interpolation earlier (the target's state took half a trip to
     * reach the client, the swing half a trip to come back) — so the
     * allowance is how far the target moved <em>away</em> from the player in
     * that time (how much the gap opened, read from the target's track).
     * A target walking sideways or towards the player gives no allowance at
     * any ping; one sprinting away gives a lot. Setting every high-ping hit aside, as the percentile does,
     * let a lagging (or fake-lagging) client reach as far as it liked. The
     * first hit of a fight has no track yet and is left out.
     */
    static void reachOver(FeatureSet out, SessionData.Attack a, CombatPredictionEngine.Result ray, double opened) {
        boolean isPlayer = a.has(dev.bastionac.telemetry.SessionWriter.Attack.F_PLAYER);
        if (!isPlayer && !(ray.history() && Double.isFinite(ray.distance()) && a.ping <= REACH_MAX_PING)) return;
        // A runner can legitimately measure far past three blocks without a track.
        if (Double.isNaN(opened)) return;
        double mobSlack = isPlayer ? 0.0 : 0.15;
        boolean over = a.distance > REACH_LINE + mobSlack + (ray.range()-3) + Math.max(0, opened) + Math.max(0, a.ping) * 0.0005;
        out.rate("cmb.reach_over", over ? 1 : 0, 1);
        double reconstructed = ray.history() && Double.isFinite(ray.distance())
                ? ray.distance() : a.distance - Math.max(0, opened);
        out.sample("cmb.reach_lc", reconstructed - mobSlack - (ray.range()-3));
    }

    /**
     * How much farther the target was at the hit than when the player could
     * have seen it (a round trip plus the interpolation earlier, give or take
     * {@link #LC_SLACK_MS}; the most of it): what an honest swing may measure
     * past the 3 blocks it was made at. From the server's per-tick track of
     * every recently hit target — the target's own velocity is useless for
     * players, the server never simulates them. The track is relative to the
     * attacker's eyes, so the attacker backing off counts too, which only
     * widens the allowance. NaN when there is no track of this target.
     */
    static double opened(SessionData s, SessionData.Attack a) {
        int last = -1;
        for (int i = MovementFeatures.lowerBound(s.targetT.a, s.targetT.n, a.t + 1) - 1;
             i >= 0 && s.targetT.a[i] >= a.t - 200; i--) {
            if (s.targetId.a[i] == a.targetId) {
                last = i;
                break;
            }
        }
        if (last < 0) return Double.NaN;
        long seen = a.t - Math.max(0, a.ping) - (long) INTERP_MS;
        // Where the target was then, from where the attacker is now. Each track sample is relative to
        // where the attacker stood at its own time; read against the attacker's later position, a
        // player sprinting at its target was credited none of the ground it covered (prior incident: from both
        // players' own positions the "past reach" hits of a fight were 2,0-3,5 blocks).
        int now = MovementFeatures.lowerBound(s.moveT.a, s.moveT.n, a.t + 1) - 1;
        double nearest = Double.NaN;
        for (int i = MovementFeatures.lowerBound(s.targetT.a, s.targetT.n, seen - LC_SLACK_MS);
             i < s.targetT.n && s.targetT.a[i] <= seen + LC_SLACK_MS; i++) {
            if (s.targetId.a[i] != a.targetId) continue;
            double r = len(s, i);
            int then = MovementFeatures.lowerBound(s.moveT.a, s.moveT.n, s.targetT.a[i] + 1) - 1;
            if (now >= 0 && then >= 0) {
                double x = s.targetDX.a[i] + s.moveX.a[then] - s.moveX.a[now];
                double y = s.targetDY.a[i] + s.moveY.a[then] - s.moveY.a[now];
                double z = s.targetDZ.a[i] + s.moveZ.a[then] - s.moveZ.a[now];
                r = Math.sqrt(x * x + y * y + z * z);
            }
            nearest = Double.isNaN(nearest) ? r : Math.min(nearest, r);
        }
        return Double.isNaN(nearest) ? Double.NaN : len(s, last) - nearest;
    }

    private static double len(SessionData s, int i) {
        double x = s.targetDX.a[i], y = s.targetDY.a[i], z = s.targetDZ.a[i];
        return Math.sqrt(x * x + y * y + z * z);
    }

    /** What the client's entity interpolation adds to the age of the target it sees. */
    static final double INTERP_MS = 100;

    /** Largest single rotation step in the 160 ms before an attack (degrees). */
    static double flickBefore(SessionData s, long t) {
        int hi = MovementFeatures.lowerBound(s.moveT.a, s.moveT.n, t + 1);
        double best = 0;
        float prevYaw = Float.NaN, prevPitch = Float.NaN;
        int lo = MovementFeatures.lowerBound(s.moveT.a, s.moveT.n, t - 400);
        for (int i = lo; i < hi; i++) {
            if ((s.moveFlags.a[i] & MV_LOOK) == 0) continue;
            float y = s.moveYaw.a[i], p = s.movePitch.a[i];
            if (!Float.isNaN(prevYaw) && s.moveT.a[i] >= t - 160) {
                double d = Math.abs(wrap(y - prevYaw)) + Math.abs(p - prevPitch);
                best = Math.max(best, d);
            }
            prevYaw = y;
            prevPitch = p;
        }
        return best;
    }

    /**
     * Rotation stream as a whole: exact repeats of a step and off-grid steps
     * (inside combat windows), yaw wraps and exact 45° headings (anywhere).
     */
    /** Most combat steps the aim-grid fit reads (an even sample of the rest). */
    static final int GRID_SAMPLE = 2000;

    private static void rotationShape(SessionData s, FeatureSet out, Prim.Longs tpTimes, double hours, Prim.Longs combat) {
        float prevYaw = Float.NaN, prevPitch = Float.NaN;
        double prevDy = Double.NaN, prevDp = Double.NaN;
        long pairs = 0, equal = 0, wraps = 0, looks = 0, grid = 0;
        Prim.Doubles combatSteps = new Prim.Doubles();
        Prim.Doubles combatNoise = new Prim.Doubles();
        int mount = 0;
        long mountTime = Long.MIN_VALUE;
        for (int i = 0; i < s.moveT.n; i++) {
            if ((s.moveFlags.a[i] & MV_LOOK) == 0) continue;
            float y = s.moveYaw.a[i], p = s.movePitch.a[i];
            long t = s.moveT.a[i];
            while (mount < s.vehicleT.n && s.vehicleT.a[mount] <= t) mountTime = s.vehicleT.a[mount++];
            boolean nearTp = PacketFeatures.anyIn(tpTimes, t - 1500, t + 200);
            boolean mountTransition = mountTime != Long.MIN_VALUE && t - mountTime <= 200;
            if (!Float.isNaN(prevYaw) && !nearTp && !mountTransition) {
                double dy = y - prevYaw, dp = p - prevPitch;
                if (isYawWrap(prevYaw, y, prevDy, dy)) wraps++;
                if (Math.abs(dy) > 1e-4 || Math.abs(dp) > 1e-4) {
                    looks++;
                    double q = y / 45.0;
                    if (Math.abs(q - Math.rint(q)) < 1e-5 && Math.abs(dy) > 1e-3) grid++;
                }
                boolean inCombat = PacketFeatures.anyIn(combat, t - 1000, t + 3000);
                if (inCombat && Math.abs(dy) < 300) {
                    double mag = Math.abs(dy) + Math.abs(dp);
                    if (mag > 0.3 && !Double.isNaN(prevDy)) {
                        pairs++;
                        if (Math.abs(dy - prevDy) < 1e-3 && Math.abs(dp - prevDp) < 1e-3) equal++;
                    }
                    // Each step with the float precision it was measured at; a
                    // pitch pinned at ±90° moved less than the mouse (3.5 build 2).
                    if (Math.abs(dy) > 0.01 && Math.abs(dy) < 30) {
                        combatSteps.add(Math.abs(dy));
                        combatNoise.add(MathUtil.angleNoise(y, prevYaw));
                    }
                    boolean clamped = Math.abs(p) >= 89.999f || Math.abs(prevPitch) >= 89.999f;
                    if (!clamped && Math.abs(dp) > 0.01 && Math.abs(dp) < 30) {
                        combatSteps.add(Math.abs(dp));
                        combatNoise.add(MathUtil.angleNoise(p, prevPitch));
                    }
                }
                prevDy = dy;
                prevDp = dp;
            }
            prevYaw = y;
            prevPitch = p;
        }
        out.perHour("cmb.yaw_wrap", wraps, hours);
        out.rate("cmb.yaw_grid", grid, looks);
        out.rate("cmb.rot_const", equal, pairs);
        if (combatSteps.n >= 40) {
            // A long session holds tens of thousands of steps; an even sample
            // of 2000 reads the same grid at a fraction of the cost (3.5 beta).
            int count = Math.min(combatSteps.n, GRID_SAMPLE);
            double[] steps = new double[count], noise = new double[count];
            for (int k = 0; k < count; k++) {
                int j = (int) ((long) k * combatSteps.n / count);
                steps[k] = combatSteps.a[j];
                noise[k] = combatNoise.a[j];
            }
            // No common grid at all is the strongest form of the signal, not
            // a reason to skip it (bestGridFit, 3.1).
            double onGrid = MathUtil.bestGridFit(steps, noise, 0).ratio();
            if (!Double.isNaN(onGrid)) out.rate("cmb.gcd_off", (1 - onGrid) * steps.length, steps.length);
        }
    }

    static Prim.Longs teleportTimes(SessionData s) {
        Prim.Longs q = new Prim.Longs();
        for (int i = 0; i < s.tpSentT.n; i++) q.add(s.tpSentT.a[i]);
        for (int i = 0; i < s.lifeT.n; i++) q.add(s.lifeT.a[i]);
        for (int i = 0; i < s.corrT.n; i++) q.add(s.corrT.a[i]);
        java.util.Arrays.sort(q.a, 0, q.n);
        return q;
    }

    static boolean isYawWrap(float prevYaw, float y, double prevDy, double dy) {
        if (Math.abs(dy) <= 300) return false;
        // A return into the canonical representation preserves the physical
        // heading modulo 360, including crossing its inclusive endpoints.
        if (Math.abs(y) <= 180) return false;
        // An outward accumulated turn at high sensitivity need not wrap yaw.
        if (Math.abs(dy)<=720 && !Double.isNaN(prevDy) && dy * prevDy > 0
                && Math.abs(prevDy) > 90 && Math.abs(prevDy)<=720 && Math.abs(y) > Math.abs(prevYaw)) {
            return false;
        }
        return true;
    }

    static double wrap(double deg) {
        double d = deg % 360.0;
        if (d >= 180) d -= 360;
        if (d < -180) d += 360;
        return d;
    }
}
