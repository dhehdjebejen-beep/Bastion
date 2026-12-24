package dev.bastionac.argus.features;

import dev.bastionac.argus.Calibration;
import dev.bastionac.argus.Scorer;
import dev.bastionac.telemetry.SessionData;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ImpactSupportTest {
    private static void hit(CombatBursts b, long time, int id, float yaw, double d) {
        var a = new SessionData.Attack();
        a.t = time;
        a.targetId = id;
        a.yaw = yaw;
        b.add(a, d, .2);
    }

    private static FeatureSet batch(String ids, int gap, boolean cut) {
        var fs = new FeatureSet();
        var b = new CombatBursts(104, fs);
        for (int i=0; i<100; i++) hit(b, 10000+200L*i, 1, 0, 0);
        for (int i=0; i<4; i++) {
            if (cut) b.reset();
            hit(b, 40000L+gap*i, ids.charAt(i), 0, .12);
        }
        b.finish();
        return fs;
    }

    @Test void changingTargetsOrResettingCannotDuplicateOneArrival() {
        for (String ids : new String[]{"ABAB", "AABB", "BABA", "AAAA"}) {
            for (boolean cut : new boolean[]{true,false}) {
                for (int gap : new int[]{0,1,44,45}) {
                    var fs = batch(ids, gap, cut);
                    var value = fs.value(Features.spec("enc.reach_tail"));
                    assertEquals(gap == 45 ? .12 : 0, value.value());
                    assertEquals(gap == 45 ? 4 : 0, fs.acc("enc.reach_tail").momentTotal);
                }
            }
        }
    }

    @Test void oneLegalIntersectionMakesTheArrivalInconclusiveInEitherOrder() {
        for (int legal : new int[]{0,1}) {
            var fs = new FeatureSet();
            var b = new CombatBursts(105, fs);
            for (int i=0; i<103; i++) hit(b, 10000+200L*i, 1, 0, i<3 ? .12 : 0);
            for (int i=0; i<2; i++) hit(b, 40000L, 2, 0, legal == i ? 0 : .12);
            b.finish();
            assertEquals(0, fs.value(Features.spec("enc.reach_tail")).value());
        }
    }

    @Test void aSessionWithoutAnEligibleWindowCannotReinforceAnEarlierMaximum() {
        var fs = new FeatureSet();
        var seed = new CombatBursts(24, fs);
        for (int i=0; i<24; i++) hit(seed, i*200L, 1, Math.min(i,17), 0);
        seed.finish();
        var cal = new Calibration();
        var before = Scorer.score(fs, null, "sample", cal, 0);
        assertTrue(before.evidenceByKey().containsKey("enc.aim_lock"));
        for (int mode=0; mode<4; mode++) {
            var empty = new CombatBursts(24, fs);
            for (int i=0; i<24; i++) {
                if (mode == 0 && i == 12) empty.reset();
                hit(empty, i*(mode == 1 ? 2001L : mode == 2 ? 100L : 200L), mode == 3 ? i%2 : 1, 0, 0);
            }
            empty.finish();
            assertEquals(1, fs.value(Features.spec("enc.reach_series")).support());
            assertEquals(1, fs.value(Features.spec("enc.aim_lock")).support());
            assertEquals(before.score(), Scorer.score(fs, null, "sample", cal, 0).score());
        }
    }

    @Test void theFourthImpactIsAnExactBoundEvenAtTheRoundingEdge() {
        for (int n : new int[]{100,513,514,515,601,602,800,801}) {
            var fs = new FeatureSet();
            var b = new CombatBursts(n, fs);
            for (int i=0; i<n; i++) hit(b, i*200L, 1, 0, i<3 ? .12 : i==3 ? .035 : 0);
            b.finish();
            double q = fs.value(Features.spec("enc.reach_tail")).value();
            if (n<=601) assertEquals(.035, q);
            else assertTrue(q < .035);
            assertEquals(0, fs.acc("enc.reach_tail").momentTotal);
        }
    }
}
