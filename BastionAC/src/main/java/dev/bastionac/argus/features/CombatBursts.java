package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import java.util.Arrays;

import static dev.bastionac.telemetry.SessionWriter.Attack.F_PLAYER;
import static dev.bastionac.telemetry.TelemetryFormat.*;

/** One pass over a fight, with a family-wise margin for selecting the worst interval. */
final class CombatBursts {
    private static final int[] SPANS = {10_000, 30_000, 60_000};
    private final Prim.Longs times = new Prim.Longs();
    private final Prim.Doubles deviations = new Prim.Doubles();
    private final Prim.Ints reach = new Prim.Ints(), aim = new Prim.Ints();
    private final int[] left = new int[SPANS.length];
    private final double z;
    private final FeatureSet out;
    private int target, start;
    private float yaw, pitch;
    private long at;
    private double excess, error;
    private boolean pending, cut, ambiguous, turned, eligible;
    private double far, locked;
    private long farAt, lockedAt;

    CombatBursts(int attacks, FeatureSet out) {
        this.out = out;
        // Four candidate windows per endpoint and two tests. No independence assumption
        // between overlapping windows; the within-window Wilson limit is approximate.
        z = Stats.inverseNormalUpper(.01 / (8.0 * Math.max(1, attacks)));
        reach.add(0);
        aim.add(0);
    }

    static boolean reliable(SessionData s, SessionData.Attack a, Prim.Longs resets) {
        if (!a.has(F_PLAYER) || a.has(dev.bastionac.telemetry.SessionWriter.Attack.F_CANCELLED)
                || a.ping < 0 || a.ping > 250 || a.world == 3 || a.states < 1
                || a.states > s.states.size() || PacketFeatures.delayed(s,a.t)
                || PacketFeatures.anyIn(resets,a.t-1800,a.t+250)
                || PacketFeatures.anyIn(s.tpConfT,a.t-1200,a.t+250)
                || PacketFeatures.anyIn(s.velT,a.t-850,a.t+100)) return false;
        var st = s.states.get(a.states-1);
        if (st.gameMode != 0 || !st.has(ST_CHUNK_LOADED) || st.world != a.world || st.lastTickMs > 100 || st.mspt > 65
                || Math.abs(st.t - a.t) > 2000 || st.ping > 250 || st.has(ST_TELEPORT_PENDING | ST_FLYING | ST_GLIDING
                | ST_VEHICLE | ST_SLEEPING | ST_STAFF_FROZEN | ST_AUTH_FROZEN)) return false;
        int p = MovementFeatures.lowerBound(s.pongT.a,s.pongT.n,a.t+1)-1;
        return p >= 0 && a.t-s.pongT.a[p] <= 5000 && Math.abs(s.pongRtt.a[p]-a.ping) <= 65;
    }

    void reset() {
        // An unavailable observation breaks a series, not the arrival clock.
        cut = true;
    }

    void add(SessionData.Attack a, double excess, double error) {
        // A released queue can contain several targets. Delay the observation
        // until its whole arrival group is known. Use the least incriminating
        // geometry, irrespective of packet order or changes of target.
        if (pending && a.t - at < 45) {
            this.excess = Math.min(this.excess, excess);
            this.error = Math.max(this.error, error);
            ambiguous |= cut || a.t < at || target != a.targetId || a.pitch != pitch
                    || CombatFeatures.wrap(a.yaw - yaw) != 0;
            return;
        }
        if (pending) emit();
        boolean restart = !pending || cut || ambiguous || target != a.targetId || a.t - at > 2000;
        if (restart) {
            start = times.n;
            Arrays.fill(left, start);
        }
        // A moving box can cross the same stationary ray more than once.
        turned = restart || a.pitch != pitch || CombatFeatures.wrap(a.yaw - yaw) != 0;
        yaw = a.yaw;
        pitch = a.pitch;
        target = a.targetId;
        at = a.t;
        this.excess = excess;
        this.error = error;
        pending = true;
        cut = ambiguous = false;
    }

    private void emit() {
        int n = times.n;
        times.add(at);
        deviations.add(Math.max(0, excess));
        reach.add(reach.a[n] + (excess > .035 ? 1 : 0));
        aim.add(aim.a[n] + (turned && error < 1.1 ? 1 : 0));
        // An ambiguous group belongs to the session tail but to neither fight.
        if (ambiguous || times.n-start < 24) return;
        evaluate(start);
        for (int j=0; j<SPANS.length; j++) {
            while (times.a[left[j]] < at-SPANS[j]) left[j]++;
            if (left[j] > start) evaluate(left[j]);
        }
    }

    private void evaluate(int first) {
        int end = times.n, n = end-first;
        if (n < 24 || times.a[end-1]-times.a[first] < 3000) return;
        eligible = true;
        int over = reach.a[end]-reach.a[first];
        double r = over >= 4 ? lower(over, n, z) : 0;
        double a = lower(aim.a[end]-aim.a[first], n, z);
        if (r > far) { far = r; farAt = times.a[end-1]; }
        if (a > locked) { locked = a; lockedAt = times.a[end-1]; }
    }

    static double lower(int hits, int n, double z) {
        if (hits <= 0 || n <= 0) return 0;
        double p = (double)hits/n, q = z*z/n;
        return (p + q/2 - Math.sqrt(q*(p*(1-p)+q/4))) / (1+q);
    }

    // Descending rank in exact units of 1/200. Computing p first can round an
    // integral rank towards the third largest sample instead of the fourth.
    private double tail() {
        int n = deviations.n;
        double[] sorted = Arrays.copyOf(deviations.a, n);
        Arrays.sort(sorted);
        int rank = Math.max(3 * 200, n - 1);
        int hi = n - 1 - rank / 200;
        return sorted[hi] - (sorted[hi] - sorted[hi-1]) * ((rank % 200) / 200.0);
    }

    void finish() {
        if (pending) emit();
        if (deviations.n >= 100) {
            double q = tail();
            out.sample("enc.reach_tail", q);
            if (q > .035) for (int i=0;i<times.n;i++) {
                if (deviations.a[i] >= q) out.moment("enc.reach_tail", times.a[i]);
            }
        }
        // MAX support is shared across files. No qualifying window is missing
        // data, not another measurement of an earlier file's maximum.
        if (!eligible) return;
        out.sample("enc.reach_series", far);
        out.sample("enc.aim_lock", locked);
        if (far > 0) out.moment("enc.reach_series",farAt);
        if (locked > .25) out.moment("enc.aim_lock",lockedAt);
    }
}
