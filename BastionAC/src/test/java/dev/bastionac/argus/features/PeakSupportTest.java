package dev.bastionac.argus.features;

import dev.bastionac.argus.Calibration;
import dev.bastionac.argus.Scorer;
import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PeakSupportTest {
    private static Scorer.Result score(FeatureSet fs) {
        return Scorer.score(fs, null, "u", new Calibration(), 0);
    }

    @Test void unrelatedSessionsCannotPromoteOneEpisodeInEitherOrder() {
        for (String key : new String[]{"enc.pursuit", "enc.aim_lock", "enc.reach_series", "enc.reach_tail",
                "inv.drive_series", "mine.short_series", "pkt.overtakes"}) {
            var spec = Features.spec(key);
            var episode = new FeatureSet();
            double peak = spec.priorRef() + 8 * spec.priorScale();
            episode.sample(key, peak);
            var reference = score(episode);
            assertTrue(reference.evidenceByKey().containsKey(key));
            for (boolean first : new boolean[]{false,true}) {
                var joined = new FeatureSet();
                if (first) joined.merge(episode);
                for (int i=0; i<20; i++) joined.sample(key, i%2 == 0 ? 0 : spec.priorRef());
                if (!first) joined.merge(episode);
                assertEquals(reference, score(joined), key);
                assertEquals(21, joined.acc(key).samples.n);
            }
        }
    }

    @Test void twoAdjacentBlocksAreOneEstimateEvenWithAnUnrelatedSuffix() {
        var s = new SessionData();
        var clicks = new Prim.Longs();
        for (int i=0; i<=100; i++) {
            var a = new SessionData.Attack();
            a.t=5000L+50L*i;
            s.attacks.add(a);
            clicks.add(5000L+81L*i);
        }
        var fs = new FeatureSet();
        ClickDynamics.analyze(s, clicks, new Prim.Longs(), fs);
        var before = score(fs);
        for (String key : new String[]{"cmb.oscillator", "cmb.farm_rate"}) {
            assertTrue(before.evidenceByKey().containsKey(key));
            var unrelated = new FeatureSet();
            for (int i=0; i<60; i++) unrelated.sample(key, 0);
            fs.merge(unrelated);
            assertEquals(before, score(fs));
        }
    }

    @Test void singleBlocksFromDifferentFilesCannotFormAPair() {
        var fs = new FeatureSet();
        var clicks = new Prim.Longs();
        for (int i=0; i<=50; i++) clicks.add(5000L+81L*i);
        for (int i=0; i<10; i++) {
            var part = new FeatureSet();
            ClickDynamics.analyze(new SessionData(), clicks, new Prim.Longs(), part);
            fs.merge(part);
        }
        assertTrue(score(fs).evidenceByKey().isEmpty());
        assertEquals(0, fs.acc("cmb.oscillator").momentTotal);
    }
}
