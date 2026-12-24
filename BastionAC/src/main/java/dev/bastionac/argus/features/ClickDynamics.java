package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;

/** Offline ICI analysis. Compare disjoint 50-gap estimates over at most 300 clicks. */
final class ClickDynamics {
    private static final int N = 50;
    private static final double[] FACTOR = new double[N / 2 + 1];
    private static final double[] ENTROPY = new double[N + 1];
    static {
        for (int k = 1; k <= N / 2; k++) FACTOR[k] = 2 * Math.cos(2 * Math.PI * k / N);
        for (int i = 1; i <= N; i++) {
            double p = i / (double) N;
            ENTROPY[i] = p * Math.log(p) / Math.log(2);
        }
    }

    record Shape(double mean, double variance, double entropy, double correlation, double peak, int ticks) {
        private static boolean eligible(double mean, int ticks, double entropy, double cv) {
            return ticks < .8 * N && mean >= 60 && mean <= 200 && entropy < 3.5 && cv < .22;
        }

        boolean regular() {
            double cv = Math.sqrt(variance) / mean;
            return eligible(mean, ticks, entropy, cv)
                    && (cv < .032 && entropy < 3.0 || correlation > .82 && peak > .48);
        }

        boolean matches(Shape other) {
            return other != null && regular() && other.regular() && Math.abs(mean - other.mean) < .035 * mean
                    && Math.max(variance, other.variance) <= 4 * Math.min(variance, other.variance) + 1;
        }
    }

    static Shape shape(int[] gaps) {
        return shape(gaps, new int[301], false);
    }

    /** Full diagnostics always retain the spectrum. For matching, discard a block
     * only if no possible spectral peak could make it regular. */
    private static Shape shape(int[] gaps, int[] counts, boolean matching) {
        double mean = 0, entropy = 0, energy = 0, correlation = 0, peak = 0;
        int ticks = 0;
        for (int x : gaps) {
            counts[x]++;
            mean += x;
            if (Math.abs(x - 50 * Math.round(x / 50.)) <= 3) ticks++;
        }
        mean /= N;
        for (int i = 0; i < counts.length; i++) if (counts[i] > 0) {
            entropy -= ENTROPY[counts[i]];
            counts[i] = 0;
        }
        for (int x : gaps) energy += (x - mean) * (x - mean);
        if (matching && !Shape.eligible(mean, ticks, entropy, Math.sqrt(energy / N) / mean)) return null;
        if (energy > 0) {
            for (int lag = 1; lag <= 4; lag++) {
                double c = 0;
                for (int i = lag; i < N; i++) c += (gaps[i] - mean) * (gaps[i-lag] - mean);
                correlation = Math.max(correlation, Math.abs(c) / energy);
            }
            // Goertzel power divided by total non-DC energy. Nyquist has no conjugate bin.
            for (int k = 1; k <= N / 2; k++) {
                double factor = FACTOR[k], a = 0, b = 0;
                for (int x : gaps) {
                    double next = x - mean + factor * a - b;
                    b = a;
                    a = next;
                }
                double power = a*a + b*b - factor*a*b;
                peak = Math.max(peak, (k == N/2 ? 1 : 2) * power / (N * energy));
            }
        }
        return new Shape(mean, energy / N, entropy, correlation, peak, ticks);
    }

    static void analyze(SessionData s, Prim.Longs clicks, Prim.Longs resets, FeatureSet out) {
        if (clicks.n <= N && s.attacks.size() <= N) return;
        int[] gaps = new int[N];
        int[] counts = clicks.n > N ? new int[301] : null;
        Shape previous = null;
        int n = 0, blocks = 0, pauses = 0;
        for (int i = 1; i < clicks.n; i++) {
            long t = clicks.a[i], gap = t - clicks.a[i-1];
            if (gap < 25 || gap > 1500 || PacketFeatures.delayed(s,t)
                    || PacketFeatures.anyIn(resets,t-1500,t+250)) {
                n = blocks = pauses = 0;
                previous = null;
                continue;
            }
            if (gap > 300) {
                if (++pauses > 6) {
                    n = blocks = pauses = 0;
                    previous = null;
                }
                continue;
            }
            gaps[n++] = (int)gap;
            if (n != N) continue;
            Shape current = shape(gaps, counts, true);
            boolean match = current != null && current.matches(previous);
            if (match) out.moment("cmb.oscillator", t);
            previous = ++blocks % 6 == 0 ? null : current;
            out.sample("cmb.oscillator", match ? 1 : 0);
            n = pauses = 0;
        }
        if (s.attacks.size() > N) stationary(s, resets, out);
    }

    private static final int HALF_TICK = 25, MIN_SPAN = 500;

    private static void stationary(SessionData s, Prim.Longs resets, FeatureSet out) {
        if (s.tickEndT.n > 0 || s.protocol >= 768) {
            clocked(s,resets,out);
            return;
        }
        // A release of several attacks is not several independent arrival times.
        // Anchor a group at its first arrival, never at its most recent echo.
        int[] groups = new int[2*N+1];
        int streak = 0, coarse = 0, fine = 0;
        long last = 0, resolved = 0;
        for (int i = N; i < s.attacks.size(); i += N) {
            var start = s.attacks.get(i-N);
            if (!stationaryBlock(s,resets,i-N,i,false)) {
                streak = 0;
                out.sample("cmb.farm_rate",0);
                continue;
            }
            if (streak == 0) {
                last = resolved = start.t;
                groups[(i-N)%groups.length] = coarse = fine = 0;
            }
            for (int j = i-N+1; j <= i; j++) {
                var a = s.attacks.get(j);
                if (a.t-last > HALF_TICK) { coarse++; last = a.t; }
                if (a.t-resolved >= MIN_SPAN/N) { fine++; resolved = a.t; }
                groups[j%groups.length] = coarse;
            }
            double rate = ++streak >= 2 && fine >= 2*N ? sustained(s, i, groups, coarse) : 0;
            out.sample("cmb.farm_rate", rate);
            if (rate > 0) out.moment("cmb.farm_rate", s.attacks.get(i).t);
        }
    }

    private static boolean stationaryBlock(SessionData s, Prim.Longs resets, int first, int end, boolean clocked) {
        var start = s.attacks.get(first);
        long until = s.attacks.get(end).t;
        if (until-start.t < MIN_SPAN || until-start.t > N*62.5 || clocked && start.tick < 0
                || PacketFeatures.anyIn(resets,start.t-1500,until+250)) return false;
        for (int i=first; i<=end; i++) {
            var a = s.attacks.get(i);
            if (i>first) {
                var prev = s.attacks.get(i-1);
                if (a.t < prev.t || a.t-prev.t > 200 || clocked && a.tick < prev.tick) return false;
                if ((i-first)%N == 0 && a.t-s.attacks.get(i-N).t < MIN_SPAN) return false;
            }
            if (!(a.ping >= 0 && a.ping <= 250 && !PacketFeatures.delayed(s,a.t) && a.world == start.world
                    && Math.hypot(a.eyeX-start.eyeX,a.eyeZ-start.eyeZ) < .3 && Math.abs(a.eyeY-start.eyeY) < .3
                    && Math.abs(CombatFeatures.wrap(a.yaw-start.yaw)) < 2 && Math.abs(a.pitch-start.pitch) < 2)) return false;
        }
        return true;
    }

    // Only a physical break restarts the grid. A failed estimate still consumes
    // its 50 transitions. Packet multiplicity cannot shift another block or give
    // a second chance to select a faster phase within the same run.
    private static void clocked(SessionData s, Prim.Longs resets, FeatureSet out) {
        int[] anchors = new int[2*N+1];
        int last = 0, count = 0, written = 0;
        boolean previous = false;
        for (int i=1; i<s.attacks.size(); i++) {
            var a = s.attacks.get(i);
            var prior = s.attacks.get(i-1);
            if (a.t-prior.t > 200 || a.world != prior.world || a.t < prior.t || a.tick < prior.tick) {
                anchors[0] = last = i;
                count = 0;
                previous = false;
                continue;
            }
            if (a.tick == prior.tick || a.t-s.attacks.get(last).t <= HALF_TICK) continue;
            anchors[++count % anchors.length] = last = i;
            if (count % N != 0) continue;
            int end = i;
            while (end+1 < s.attacks.size() && s.attacks.get(end+1).tick == a.tick) end++;
            boolean valid = stationaryBlock(s,resets,anchors[(count-N)%anchors.length],end,true);
            double rate = valid && previous ? tickRate(s,end,anchors,count) : 0;
            previous = valid;
            // Preserve one exposure slot per 50 raw intervals, including zeros.
            // Only an actual pair of blocks can supply a non-zero measurement.
            while (written < i/N-1) { out.sample("cmb.farm_rate",0); written++; }
            out.sample("cmb.farm_rate",rate);
            written++;
            if (rate > 0) out.moment("cmb.farm_rate",s.attacks.get(end).t);
        }
        while (written < (s.attacks.size()-1)/N) { out.sample("cmb.farm_rate",0); written++; }
    }

    // A client tick can supply at most one observation, even when a batch
    // contains many attacks. Require the slower of both clocks to support
    // every 50-transition span. Use the actual endpoint for a trailing echo:
    // it can extend the last span but cannot provide another transition.
    private static double tickRate(SessionData s, int end, int[] anchors, int count) {
        long longest = 0;
        for (int j=count-N; j<=count; j++) {
            var a = s.attacks.get(anchors[(j-N)%anchors.length]);
            var b = s.attacks.get(j == count ? end : anchors[j%anchors.length]);
            long span = Math.max(b.t - a.t, (b.tick - (long)a.tick) * 50);
            if (span > N * 62.5) return 0;
            longest = Math.max(longest, span);
        }
        return N * 1000.0 / longest;
    }

    // Keep the original fixed endpoints. Interior spans may only lower the
    // estimate, never supply another opportunity to select a faster phase.
    // Only a consistently sub-half-tick stream may use fine time resolution
    // to establish sample size. Its rate still uses the coarse group count.
    private static double sustained(SessionData s, int end, int[] groups, int coarse) {
        double rate = Double.POSITIVE_INFINITY;
        for (int j=end-N; j<=end; j++) {
            long span = s.attacks.get(j).t - s.attacks.get(j-N).t;
            int independent = groups[j%groups.length] - groups[(j-N)%groups.length];
            if (span < MIN_SPAN || span > independent * 62.5 || coarse < 2*N && span > N*HALF_TICK) return 0;
            rate = Math.min(rate, 1000.0 * independent / span);
        }
        return rate;
    }

    private ClickDynamics() {}
}
