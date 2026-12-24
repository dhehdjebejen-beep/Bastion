package dev.bastionauth.core;

import dev.bastionauth.db.Database.Rotation;

import java.util.Arrays;

/** Server-thread, one bounded observation window per authenticated connection. */
final class GcdFingerprint {
    static final int MIN_SAMPLES = 30;
    static final int MIN_FIT = 9000;
    private static final int WINDOW = 64;
    private final double[] deltas = new double[WINDOW];
    private int size, windows, packets;
    private float yaw, pitch, pendingYaw, pendingPitch;
    private boolean anchored, invalid;
    private long previousTick, lastChange;

    void look(float yaw, float pitch, boolean dirty) {
        if (windows >= 3) return;
        packets++;
        invalid |= dirty || !Float.isFinite(yaw) || !Float.isFinite(pitch)
                || Math.abs(pitch) >= 89.9 || Math.ulp(yaw) > 0.0005;
        pendingYaw = yaw;
        pendingPitch = pitch;
    }

    double[] tick(long millis) {
        if (windows >= 3) return null;
        long elapsed = millis - previousTick;
        previousTick = millis;
        if (invalid || packets > 1 || elapsed < 20 || elapsed > 100) {
            anchored = false;
        } else if (packets == 1) {
            if (anchored) {
                double dx = Math.abs(Math.IEEEremainder((double) pendingYaw - yaw, 360));
                double dy = Math.abs((double) pendingPitch - pitch);
                if (dx <= 35 && dy <= 25) {
                    add(dx, millis);
                    add(dy, millis);
                }
            }
            yaw = pendingYaw;
            pitch = pendingPitch;
            anchored = true;
        }
        packets = 0;
        invalid = false;
        if (size == WINDOW || size >= MIN_SAMPLES && millis - lastChange >= 1500) return drain();
        return null;
    }

    private void add(double delta, long now) {
        if (delta < 0.009 || size == WINDOW) return;
        deltas[size++] = delta;
        lastChange = now;
    }

    /** Transfer an independent window to the worker, never run a divisor search on a game tick. */
    double[] drain() {
        if (size < MIN_SAMPLES) return null;
        double[] result = Arrays.copyOf(deltas, size);
        size = 0;
        windows++;
        return result;
    }

    /** Largest supported common divisor, refined before rounding to 0.0001 degrees.
     * Smooth camera has no protocol flag: require a lattice across both halves, with varied counts.
     */
    static Rotation estimate(double[] input) {
        int n = input.length;
        if (n < MIN_SAMPLES || n > WINDOW) return null;
        double[] sorted = input.clone();
        Arrays.sort(sorted);
        if (!(sorted[0] >= 0.009 && sorted[n - 1] <= 35)) return null;
        double best = 0;
        int bestHits = 0;
        // Several lower quantiles avoid a single foreign delta and bound the divisor search.
        for (int q : new int[]{1, 2, 3, 4}) {
            double anchor = sorted[n * q / 10];
            for (int k = Math.max(1, (int) (anchor / 0.615)); k <= anchor / 0.00955; k++) {
                double step = anchor / k;
                if (step < best * 0.999) break;
                if (step > 0.615) continue;
                double sum = 0, squares = 0;
                int hits = 0;
                for (double d : input) {
                    long count = Math.round(d / step);
                    if (count > 0 && Math.abs(d - count * step) <= Math.min(step * 0.08, 0.001 + 0.0003 * d)) {
                        sum += count * d;
                        squares += count * count;
                        hits++;
                    }
                }
                if (hits < n * 0.8) continue;
                step = sum / squares;
                if (step < 0.00955 || step > 0.61445) continue;
                int first = 0, second = 0, distinct = 0;
                long last = -1;
                double tolerance = Math.min(step * 0.04, 0.00065);
                for (int j = 0; j < n; j++) {
                    double d = input[j];
                    long count = Math.round(d / step);
                    if (count > 0 && Math.abs(d - count * step) <= tolerance) {
                        if (j < n / 2) first++; else second++;
                    }
                    count = Math.round(sorted[j] / step);
                    if (count != last && Math.abs(sorted[j] - count * step) <= tolerance) {
                        distinct++;
                        last = count;
                    }
                }
                if (distinct < 4 || first < (n / 2) * 0.8 || second < (n - n / 2) * 0.8
                        || (first + second) * 10000 < MIN_FIT * n) continue;
                if (step > best * 1.001 || first + second > bestHits) {
                    best = step;
                    bestHits = first + second;
                }
            }
        }
        return best == 0 ? null : new Rotation((int) Math.round(best * 10000),
                (int) Math.round(bestHits * 10000.0 / n), n);
    }

    static boolean informative(Integer step) {
        // Vanilla sensitivity 98..102 percent, including rounding at the endpoints.
        return step != null && step >= 96 && step <= 6144 && (step < 1446 || step > 1555);
    }
}
