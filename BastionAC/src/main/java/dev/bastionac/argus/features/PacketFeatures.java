package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;

import static dev.bastionac.telemetry.TelemetryFormat.*;

/**
 * Timing and protocol shape: how fast the client ticks, whether it ever
 * packs two moves into one tick, whether it stops moving while its
 * connection is plainly alive (Blink), and whether its keep-alives are
 * slower than everything else it answers (a faked ping).
 */
public final class PacketFeatures {

    private PacketFeatures() {}

    public static void analyze(SessionData s, FeatureSet out) {
        if (s == null || out == null) return;
        boolean tickProtocol = s.protocol < 0 || s.protocol >= 768;
        boolean tickClock = s.tickEndT.n > 200 && tickProtocol;
        double hours = Math.max(1e-6, s.durationMs() / 3_600_000.0);
        Prim.Longs events = quietEvents(s);

        if (tickClock) tickRate(s, out);
        // One episode is one crossing of 350 ms, however long the balance stays down there. Every
        // second used to count: prior incident a stall left an honest client at -379 ms, and 97 "episodes"
        // in 104 seconds banned it. And the client must really have gained time around that moment
        // — a stall and the burst after it gain nothing, a timer keeps what it took.
        int episodes = 0;
        boolean below = false;
        for (SessionData.State st : s.states) {
            boolean now = st.timerWorst <= -350;
            // Short modern sessions retain their observed clock. Insufficient
            // duration for a rate estimate does not prove accumulated timer gain.
            if (now && !below && (!tickProtocol || gainedTime(s.tickEndT, st.t))) {
                episodes++;
                out.moment("pkt.timer_episodes", st.t);
            }
            below = now;
        }
        out.perHour("pkt.timer_episodes", episodes, hours);
        if (tickClock) extraMoves(s, out);
        if (tickProtocol && s.tickEndT.n >= 5) duplicateLooks(s, out);
        // Old clients go quiet whenever they stand still: only a real tick clock can show a held-back stream.
        if (tickClock) blindStalls(s, out, s.tickEndT, events, hours);
        pingGap(s, out);
        if (s.keepAliveT.n >= 12) {
            var net = Physical.net(s);
            if (net.qualified() >= 12) out.sample("pkt.overtakes", net.repeatedOvertake() ? net.overtakeEpochs() : 0);
        }
        phaseLoops(s, out, hours);
        pitchOutside(s, out);
        clickMotion(s, out);
        InteractionFeatures.offhand(s, out);
    }

    /** The nearest probe can be answered just after the queued packets arrive. */
    static boolean delayed(SessionData s, long t) {
        int lo = MovementFeatures.lowerBound(s.tickEndT.a, s.tickEndT.n, t - 100);
        if (lo + 11 < s.tickEndT.n && s.tickEndT.a[lo + 11] <= t + 100) return true;
        int pong = MovementFeatures.lowerBound(s.pongT.a, s.pongT.n, t);
        if (pong > 0 && (pong == s.pongT.n || t - s.pongT.a[pong - 1] < s.pongT.a[pong] - t)) pong--;
        return pong < s.pongT.n && Math.abs(s.pongT.a[pong] - t) <= 5000 && s.pongRtt.a[pong] > 300;
    }

    private static void pitchOutside(SessionData session, FeatureSet out) {
        int moves = Math.min(session.moveT.n, Math.min(session.moveFlags.n, session.movePitch.n));
        int looks = 0, outside = 0;
        for (int index = 0; index < moves; index++) {
            if ((session.moveFlags.a[index] & MV_LOOK) == 0) continue;
            float pitch = session.movePitch.a[index];
            if (!Float.isFinite(pitch)) continue;
            looks++;
            if (Math.abs(pitch) > 90) {
                outside++;
                out.moment("rot.pitch_outside", session.moveT.a[index]);
            }
        }
        if (looks > 0) out.rate("rot.pitch_outside", outside, looks);
    }

    private static void clickMotion(SessionData session, FeatureSet out) {
        int moves = Math.min(Math.min(session.moveT.n, session.moveFlags.n), Math.min(session.moveX.n, session.moveZ.n));
        if (session.clickT.n == 0 || moves < 2) return;
        int nextMove = 0, previous = -1, current = -1;
        int movingClicks = 0;
        for (int index = 0; index < session.clickT.n; index++) {
            long time = session.clickT.a[index];
            while (nextMove < moves && session.moveT.a[nextMove] <= time) {
                if ((session.moveFlags.a[nextMove] & MV_POS) != 0) {
                    previous = current;
                    current = nextMove;
                }
                nextMove++;
            }
            if (previous < 0) continue;
            int env = current < session.moveEnv.n ? session.moveEnv.a[current] : 0;
            if ((env & (MovementFeatures.EXCLUDE | ENV_ICE)) != 0 || anyIn(session.velT, time - 1500, time)
                    || anyIn(session.tpSentT, time - 700, time) || anyIn(session.corrT, time - 700, time)) continue;
            long gap = session.moveT.a[current] - session.moveT.a[previous];
            double distance = Math.hypot(session.moveX.a[current] - session.moveX.a[previous],
                    session.moveZ.a[current] - session.moveZ.a[previous]);
            if (!Double.isFinite(distance)) continue;
            boolean moving = time - session.moveT.a[current] <= 100 && gap >= 0 && gap <= 100
                    && (distance >= 0.12 || ((env & ENV_SPRINTING) != 0 && distance > 0.05));
            out.rate("inv.click_motion", moving ? 1 : 0, 1);
            if (moving) {
                out.moment("inv.click_motion", time);
                movingClicks++;
            }
        }
        if (movingClicks >= 12) {
            var motion = Physical.inventory(session,out);
            if (motion.pairs() > 0) out.sample("inv.drive_series", motion.sustained() ? motion.provenTicks() : 0);
        }
    }

    /** Half of the window an episode is checked in: wider than any stall and its burst. */
    private static final long GAIN_WINDOW_MS = 30_000;
    /** Ticks over real time that count as a gain: 300 ms, just under the 350 of an episode. */
    private static final int GAIN_TICKS = 6;

    /** Whether the client sent more ticks than real time allows in the minute around {@code t}. */
    static boolean gainedTime(dev.bastionac.telemetry.Prim.Longs ticks, long t) {
        int count = 0;
        long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
        long boundary = Long.MAX_VALUE;
        for (int i = 0; i < ticks.n; i++) if (ticks.a[i] >= t - GAIN_WINDOW_MS && ticks.a[i] <= t + GAIN_WINDOW_MS) {
            boundary = ticks.a[i] + 1000;
            break;
        }
        for (int i = 0; i < ticks.n; i++) {
            long at = ticks.a[i];
            // Establish an observed clock after the first second. Login queues
            // can be spread over several milliseconds rather than exactly zero.
            if (at < boundary || at > t + GAIN_WINDOW_MS) continue;
            count++;
            first = Math.min(first, at);
            last = Math.max(last, at);
        }
        // The first arrival has no observed preceding interval. All markers in
        // that same TCP cohort may have accumulated before the window or login.
        // Start the clock at its final marker; later bursts retain their wait.
        for (int i = 0; i < ticks.n; i++) if (ticks.a[i] == first) count--;
        count++;
        if (count < 2) return false;
        return count - 1 - (last - first) / 50.0 >= GAIN_TICKS;
    }

    /**
     * Rate over the complete available file history through this window's end.
     * Neither internal sampling boundaries nor the first arriving tick may
     * remove the waiting time that explains a later burst. The reader keeps
     * prefix counts even for a cropped window, bounded by that window's end.
     *
     * A support unit requires ten seconds and 200 recorded tick markers.
     * Repeated aggregate samples encode coverage, not independent estimates; across files MEDIAN
     * weights each file's rate by its available duration. Brief acceleration
     * can be diluted by earlier play, which is the conservative tradeoff.
     */
    static void tickRate(SessionData s, FeatureSet out) {
        if (!s.clockHistoryAvailable || s.clockTicks < 2 || s.clockToMs <= s.startMs) return;
        long span = s.clockToMs - s.startMs;
        if (span < 10_000) return;
        // Subtract the inclusive first endpoint. All later ticks, including
        // the complete initial burst, retain the header-to-arrival wait.
        double rate = (s.clockTicks - 1) * 1000.0 / span;
        // A large empty gap (or an implausibly old numeric header) cannot
        // manufacture support or allocate more samples than the observed data.
        long support = Math.min(span / 10_000, s.clockTicks / 200);
        for (long units = support; units > 0; units--) out.sample("pkt.tick_rate", rate);
    }

    /** Identical rotation-only packets in consecutive client ticks. Arrival time
     * alone cannot distinguish a repeated packet from a stalled connection. */
    private static void duplicateLooks(SessionData s, FeatureSet out) {
        if (s.moveTick.n != s.moveT.n || s.moveYaw.n != s.moveT.n || s.movePitch.n != s.moveT.n) return;
        int previous = -2, run = 0;
        for (int i = 0; i < s.moveT.n;) {
            int start = i, tick = s.moveTick.a[i], look = -1;
            boolean duplicate = false;
            while (i < s.moveT.n && s.moveTick.a[i] == tick) {
                int flags = s.moveFlags.a[i];
                if ((flags & (MV_LOOK | MV_POS)) == MV_LOOK && (s.moveEnv.a[i] & ENV_VEHICLE) == 0
                        && Float.isFinite(s.moveYaw.a[i]) && Float.isFinite(s.movePitch.a[i])) {
                    if (look >= 0 && flags == s.moveFlags.a[look] && s.moveYaw.a[i] == s.moveYaw.a[look]
                            && s.movePitch.a[i] == s.movePitch.a[look]) duplicate = true;
                    look = i;
                }
                i++;
            }
            if (look < 0) continue;
            long t = s.moveT.a[look];
            if (anyIn(s.tpSentT, s.moveT.a[start] - 1000, t + 50) || anyIn(s.tpConfT, t - 200, t + 100)
                    || anyIn(s.corrT, t - 500, t + 100)) continue;
            run = duplicate ? (tick == previous + 1 ? run + 1 : 1) : 0;
            previous = tick;
            out.rate("pkt.order_dups", run >= 3 ? 1 : 0, 1);
            if (run >= 3) out.moment("pkt.order_dups", t);
        }
    }

    /** Ticks with two or more positions and no teleport confirm to explain the extra one. */
    static void extraMoves(SessionData s, FeatureSet out) {
        int n = s.moveT.n;
        if (n == 0) return;
        long ticks = 0, extra = 0;
        int i = 0;
        while (i < n) {
            int tick = s.moveTick.a[i];
            int pos = 0;
            long t0 = s.moveT.a[i], t1 = t0;
            while (i < n && s.moveTick.a[i] == tick) {
                if ((s.moveFlags.a[i] & MV_POS) != 0) pos++;
                t1 = s.moveT.a[i];
                i++;
            }
            ticks++;
            if (pos >= 2 && !anyIn(s.tpConfT, t0 - 120, t1 + 120) && !anyIn(s.tpSentT, t0 - 2000, t1 + 50)) {
                extra++;
                out.moment("pkt.extra_moves", t0);
            }
        }
        out.rate("pkt.extra_moves", extra, ticks);
    }

    /**
     * The client stopped ticking for over 0.6 s while our pings kept being
     * answered — and a ping is answered on the client's main thread, the
     * same thread that ticks. A frozen game cannot answer; a dead network
     * cannot deliver. Only a client that holds its movement back can do both.
     */
    static void blindStalls(SessionData s, FeatureSet out, Prim.Longs clock, Prim.Longs quiet, double hours) {
        long[] t = clock.a;
        int count = 0;
        double usual = Double.NaN;
        for (int i = 1; i < clock.n; i++) {
            long a = t[i - 1], b = t[i];
            if (b - a < 600) continue;
            if (anyIn(quiet, a - 10_000, b + 500)) continue;   // respawn, teleport, world change: loading screens
            if (s.pongRtt.n == 0) break;
            if (Double.isNaN(usual)) usual = medianRtt(s);
            if (answeredPromptly(s, a + 100, b - 50, usual)) {
                count++;
                out.moment("pkt.blind_stall", a);
            }
        }
        out.perHour("pkt.blind_stall", count, hours);
    }

    /**
     * A ping answered in the gap at the client's usual speed: the connection was alive and only the
     * movement stopped. A client whose game froze (a lag spike) answers late, if at all — prior incident and
     * prior incident two players' stalls were "alive" by pings that took two seconds to come back.
     */
    static boolean answeredPromptly(SessionData s, long from, long to) {
        return s.pongRtt.n != 0 && answeredPromptly(s, from, to, medianRtt(s));
    }

    private static double medianRtt(SessionData s) {
        double[] all = new double[s.pongRtt.n];
        for (int i = 0; i < all.length; i++) all[i] = s.pongRtt.a[i];
        return Stats.median(all);
    }

    private static boolean answeredPromptly(SessionData s, long from, long to, double usual) {
        int alive=0;
        for (int i = MovementFeatures.lowerBound(s.pongT.a, s.pongT.n, from); i < s.pongT.n && s.pongT.a[i] <= to; i++) {
            // A response sent before this gap may spend its RTT queued together
            // with movement. It cannot establish an active main thread in the gap.
            long sent=s.pongT.a[i]-s.pongRtt.a[i];
            if (sent>=from && s.pongRtt.a[i] <= usual * 1.5 + 100 && ++alive>=2) return true;
        }
        return false;
    }

    /** Keep-alive round trip minus our own pings around it. */
    /**
     * How much later each keep-alive came back than the pings sent after it. A faked ping holds the
     * keep-alive alone, so pings sent after it overtake it; a stalled connection delivers them all in
     * one burst, the keep-alive no later than the pings behind it. Round trips alone said nothing: a
     * keep-alive goes out every 15 s, a ping every 2 s, and in the same stall the older packet simply
     * waited longer (prior incident: a ban for "954 ms of faked ping", and 350 ms on another jittery player).
     */
    static void pingGap(SessionData s, FeatureSet out) {
        double[] near = null;
        for (int i = 0; i < s.keepAliveT.n; i++) {
            long arrived = s.keepAliveT.a[i];
            long sent = arrived - s.keepAliveRtt.a[i];
            long overtaken = Long.MAX_VALUE;
            boolean sameBurst = false;
            int lo = MovementFeatures.lowerBound(s.pongT.a, s.pongT.n, sent);
            for (int j = lo; j < s.pongT.n && s.pongT.a[j] <= arrived + 50; j++) {
                long pongSent = s.pongT.a[j] - s.pongRtt.a[j];
                if (pongSent <= sent) continue;
                if (s.pongT.a[j] < arrived - 50) overtaken = Math.min(overtaken, s.pongT.a[j]);
                else sameBurst = true;
            }
            // A ping sent after it came back first: it was held back by that much.
            if (overtaken != Long.MAX_VALUE) {
                out.sample("pkt.ping_gap", arrived - overtaken);
                continue;
            }
            // It came in with a ping sent after it: the connection held them all.
            if (sameBurst) {
                out.sample("pkt.ping_gap", 0);
                continue;
            }
            // Nothing sent after it came back first: against the pings around it, as before.
            int a0 = MovementFeatures.lowerBound(s.pongT.a, s.pongT.n, arrived - 10_000);
            int cnt = 0;
            if (near == null) near = new double[128];
            for (int j = a0; j < s.pongT.n && s.pongT.a[j] <= arrived + 10_000 && cnt < near.length; j++) near[cnt++] = s.pongRtt.a[j];
            if (cnt < 2) continue;
            out.sample("pkt.ping_gap", s.keepAliveRtt.a[i] - Stats.percentile(near, cnt, .5));
        }
    }

    /** A block re-send followed by six more refusals into a block: the client walks through blocks it knows. */
    static void phaseLoops(SessionData s, FeatureSet out, double hours) {
        int episodes = 0;
        for (int i = 0; i < s.actT.n; i++) {
            if (s.actKind.a[i] != ACT_RESYNC) continue;
            long t = s.actT.a[i];
            int after = 0;
            for (int j = MovementFeatures.lowerBound(s.corrT.a, s.corrT.n, t + 300);
                 j < s.corrT.n && s.corrT.a[j] <= t + 6000; j++) {
                if (s.corrReason.a[j] == CORR_COLLIDE) after++;
            }
            if (after >= 6) {
                episodes++;
                out.moment("pkt.phase_loops", t);
            }
        }
        out.perHour("pkt.phase_loops", episodes, hours);
    }

    /** Times around which a pause is the game's own doing (loading screens). */
    static Prim.Longs quietEvents(SessionData s) {
        Prim.Longs q = new Prim.Longs();
        for (int i = 0; i < s.lifeT.n; i++) q.add(s.lifeT.a[i]);
        for (int i = 0; i < s.tpSentT.n; i++) q.add(s.tpSentT.a[i]);
        java.util.Arrays.sort(q.a, 0, q.n);
        return q;
    }

    static Prim.Longs positionTimes(SessionData s) {
        Prim.Longs p = new Prim.Longs();
        for (int i = 0; i < s.moveT.n; i++) p.add(s.moveT.a[i]);
        return p;
    }

    static boolean anyIn(Prim.Longs sorted, long from, long to) {
        int i = MovementFeatures.lowerBound(sorted.a, sorted.n, from);
        return i < sorted.n && sorted.a[i] <= to;
    }
}
