package dev.bastionac.argus.features;

import dev.bastionac.argus.Calibration;
import dev.bastionac.argus.Scorer;
import dev.bastionac.telemetry.SessionData;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AimFamilyTest {
    private static Scorer.Result measure(Calibration cal, boolean existing, boolean burst) {
        FeatureSet fs=new FeatureSet();
        if (existing) {
            fs.rate("cmb.aim_lc_center",30,100);
            fs.sample("enc.aim_lc_center",.34);
        }
        if (burst) fs.sample("enc.aim_lock",.35);
        return Scorer.score(fs,null,"test",cal,0);
    }

    @Test void repeatedCentringUsesTheLargerContributionUnderDifferentCalibrations() {
        for (double weight : new double[]{.25,.85,1.25,2.5}) {
            Calibration cal=new Calibration();
            cal.weights.put("enc.aim_lock",weight);
            var centres=measure(cal,true,false);
            var burst=measure(cal,false,true);
            var both=measure(cal,true,true);
            assertEquals(Math.max(centres.score(),burst.score()),both.score(),1e-14);
            assertEquals(centres.strong(),both.strong());
            assertEquals(centres.hardHit(),both.hardHit());
            assertEquals(both.score(),cal.score(both.evidenceByKey(),0),1e-14);
            for (var e : centres.evidenceByKey().entrySet())
                assertEquals(e.getValue(),both.evidenceByKey().get(e.getKey()));
        }
    }

    @Test void aBurstCanStandAloneAndItsResidualCannotRaiseASupportedHighScore() {
        var cal=new Calibration();
        var fs=new FeatureSet();
        fs.sample("enc.aim_lock",.95);
        var only=Scorer.score(fs,null,"test",cal,0);
        assertTrue(only.score()>.05 && only.score()<.75);
        assertEquals(0,only.strong());
        fs.rate("cmb.aim_lc_center",80,100);
        fs.sample("enc.aim_lc_center",.85);
        var result=Scorer.score(fs,null,"test",cal,2.5);
        assertTrue(result.score()>.75);
        assertFalse(result.evidenceByKey().containsKey("enc.aim_lock"));
        fs.raw().remove("enc.aim_lock");
        assertEquals(result.score(),Scorer.score(fs,null,"test",cal,2.5).score());
    }

    @Test void repeatedIntersectionsOfAStationaryRayRetainTheDenominator() {
        for (int period : new int[]{1,2,4,1000}) {
            var fs=new FeatureSet();
            // Only the last endpoint has the full three seconds of history.
            var fight=new CombatBursts(31,fs);
            for (int i=0; i<31; i++) {
                var a=new SessionData.Attack();
                a.t=2000+i*100L; a.targetId=7;
                a.yaw=i/period+(i%2)*360;
                fight.add(a,.08,0);
            }
            fight.finish();
            double z=Stats.inverseNormalUpper(.01/(31*8));
            assertEquals(CombatBursts.lower(31,31,z),fs.acc("enc.reach_series").samples.a[0]);
            assertEquals(CombatBursts.lower((30/period)+1,31,z),fs.acc("enc.aim_lock").samples.a[0],1e-13);
        }
    }
}
