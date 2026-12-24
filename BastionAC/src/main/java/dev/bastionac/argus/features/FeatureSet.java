package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The raw material of the features: counts and samples, accumulated over one
 * or more sessions, turned into values only at the end. Keeping counts (not
 * rates) is what lets two sessions of one evening be judged as one window.
 */
public final class FeatureSet {

    public static final class Acc {
        public double num, den;
        public final Prim.Doubles samples = new Prim.Doubles();
        /** When the feature's suspicious events happened (epoch ms; the first {@link #MOMENTS_KEPT}). */
        public final Prim.Longs moments = new Prim.Longs();
        /** How many there were in all. */
        public int momentTotal;
        /** Observations whose timing or target context could not be verified. */
        public int unverified;
    }

    /** Moments kept per feature: plenty for "when", bounded for a long session. */
    public static final int MOMENTS_KEPT = 4000;

    /** A suspicious event of this feature happened at {@code t} (3.4: the staff see when). */
    public void moment(String key, long t) {
        Acc a = acc(key);
        a.momentTotal++;
        if (a.moments.n < MOMENTS_KEPT) a.moments.add(t);
    }

    /**
     * A finished feature value and how much data stands behind it. For a
     * per-hour feature {@code events} is the count itself — a handful of
     * impossible episodes in ten minutes says more than the ten minutes do.
     */
    public record Value(double value, double support, double events) {
        public Value(double value, double support) {
            this(value, support, Double.NaN);
        }
    }

    /**
     * A per-hour rate is never computed over less than this many hours: one
     * honest hiccup in the first three minutes must not read as twenty an
     * hour (3.3).
     */
    public static final double PER_HOUR_FLOOR_H = 0.25;

    private final Map<String, Acc> accs = new LinkedHashMap<>();

    public Acc acc(String key) {
        return accs.computeIfAbsent(key, k -> new Acc());
    }

    public void rate(String key, double hits, double total) {
        Acc a = acc(key);
        a.num += hits;
        a.den += total;
    }

    public void sample(String key, double v) {
        if (Double.isFinite(v)) acc(key).samples.add(v);
    }

    public void perHour(String key, double count, double hours) {
        Acc a = acc(key);
        a.num += count;
        a.den += hours;
    }

    public void flag(String key, boolean on) {
        acc(key).samples.add(on ? 1 : 0);
    }

    /** Observed vs expected counts for a Poisson tail test (Agg.Z). */
    public void poisson(String key, double observed, double expected) {
        Acc a = acc(key);
        a.num += observed;
        a.den += expected;
    }

    public void merge(FeatureSet o) {
        o.accs.forEach((k, v) -> {
            Acc a = acc(k);
            a.num += v.num;
            a.den += v.den;
            for (int i = 0; i < v.samples.n; i++) a.samples.add(v.samples.a[i]);
            for (int i = 0; i < v.moments.n && a.moments.n < MOMENTS_KEPT; i++) a.moments.add(v.moments.a[i]);
            a.momentTotal += v.momentTotal;
            a.unverified += v.unverified;
        });
    }

    private static double extreme(Prim.Doubles samples, boolean maximum) {
        double value = samples.a[0];
        for (int i = 1; i < samples.n; i++) {
            value = maximum ? Math.max(value, samples.a[i]) : Math.min(value, samples.a[i]);
        }
        return value;
    }

    // A selected episode does not gain precision when other files are appended.
    // Cadence is estimated from two adjacent blocks. Each of the other series
    // already includes its own exposure check and contributes one estimate.
    private static int peakSupport(String key, int count) {
        return switch (key) {
            case "cmb.oscillator", "cmb.farm_rate" -> Math.min(count, 2);
            case "enc.pursuit", "enc.aim_lock", "enc.reach_series", "enc.reach_tail",
                 "inv.drive_series", "mine.short_series", "pkt.overtakes" -> 1;
            default -> count;
        };
    }

    public boolean has(String key) {
        return accs.containsKey(key);
    }

    public Map<String, Acc> raw() {
        return accs;
    }

    /** The feature's value per its spec, or null when there is nothing to say. */
    public Value value(Features.Spec spec) {
        Acc a = accs.get(spec.key());
        if (a == null) return null;
        Prim.Doubles s = a.samples;
        return switch (spec.agg()) {
            case RATE -> a.den > 0 ? new Value(a.num / a.den, a.den) : null;
            case PER_HOUR -> a.den > 0 ? new Value(a.num / Math.max(a.den, PER_HOUR_FLOOR_H), a.den, a.num) : null;
            case MEDIAN -> s.n == 0 ? null : new Value(Stats.percentile(s.a, s.n, 0.5), s.n);
            case P95 -> s.n == 0 ? null : new Value(Stats.percentile(s.a, s.n, 0.95), s.n);
            case CV -> s.n < 3 ? null : new Value(Stats.cv(s.toArray()), s.n);
            case LOG_CV -> s.n < 3 ? null : new Value(Math.log(Math.max(1e-3, Stats.cv(s.toArray()))), s.n);
            case KURTOSIS -> s.n < 4 ? null : new Value(Stats.excessKurtosis(s.toArray()), s.n);
            case MAX -> s.n == 0 ? null : new Value(extreme(s, true), peakSupport(spec.key(), s.n));
            case MIN -> s.n == 0 ? null : new Value(extreme(s, false), s.n);
            case FLAG -> s.n == 0 ? null : new Value(extreme(s, true), 1);
            case Z -> a.den <= 0 ? null : new Value(Stats.poissonUpperZ(a.num, a.den), a.den);
        };
    }
}
