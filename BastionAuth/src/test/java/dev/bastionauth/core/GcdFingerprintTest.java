package dev.bastionauth.core;

import dev.bastionauth.db.Database.Rotation;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class GcdFingerprintTest {
    private static double[] sample(double step, int n) {
        double[] data = new double[n];
        for (int i = 0; i < n; i++) data[i] = (float) (step * (1 + i * 7 % 29));
        return data;
    }

    @Test void recoversVanillaSliderIncludingNonIntegralSteps() {
        for (int percent : new int[]{0, 12, 29, 50, 76, 100, 135, 200}) {
            double step = 1.2 * Math.pow(0.003 * percent + 0.2, 3);
            Rotation result = GcdFingerprint.estimate(sample(step, 60));
            assertNotNull(result, "percent=" + percent);
            // Use exact slider arithmetic: 50% is 514.5 units, just below the tie in binary double.
            long slider = 3L * percent + 200;
            assertEquals((12 * slider * slider * slider + 500_000) / 1_000_000, result.step());
            assertEquals(10000, result.fitBp());
            assertEquals(60, result.samples());
        }
        assertFalse(GcdFingerprint.informative(1500));
        assertFalse(GcdFingerprint.informative(1447));
        assertFalse(GcdFingerprint.informative(1555));
    }

    @Test void rejectsUndersamplingConstantAndSmoothCamera() {
        assertNull(GcdFingerprint.estimate(sample(0.15, 29)));
        double[] data = new double[64];
        java.util.Arrays.fill(data, 0.45);
        assertNull(GcdFingerprint.estimate(data));
        Random random = new Random(743);
        for (int i = 0; i < data.length; i++) data[i] = 1.5 + Math.sin(i * 0.2) + random.nextDouble() * 0.02;
        assertNull(GcdFingerprint.estimate(data));
        assertNull(GcdFingerprint.estimate(new double[64]));
    }

    @Test void recoversFundamentalAgainstHarmonicsAndSparseOutliers() {
        double[] data = sample(0.15, 60);
        for (int i = 0; i < data.length; i++) if (i % 4 != 0) data[i] *= 2;
        data[1] = 0.037;
        data[16] = 0.616;
        data[50] = 0.102;
        assertEquals(new Rotation(1500, 9500, 60), GcdFingerprint.estimate(data));
    }

    @Test void dirtyTicksBurstsLagAndPitchClampsDoNotVote() {
        GcdFingerprint collector = new GcdFingerprint();
        long now = 5000;
        for (int i = 0; i < 120; i++) {
            collector.look(i, i % 4 == 0 ? 90 : 1, i % 4 == 1);
            if (i % 4 == 2) collector.look(i, 1, false);
            assertNull(collector.tick(now += i % 4 == 3 ? 210 : 50));
        }
        assertNull(collector.drain());
        float yaw = 179;
        for (int i = 0; i < 65; i++) {
            yaw += (1 + i % 12) * 0.15f;
            if (yaw > 180) yaw -= 360;
            collector.look(yaw, 0, false);
            var result = collector.tick(now += 50);
            if (i == 64) assertEquals(new Rotation(1500, 10000, 64), GcdFingerprint.estimate(result));
            else assertNull(result);
        }
        assertNull(collector.drain());
    }
}
