package dev.bastionac.argus;

import dev.bastionac.argus.features.CombatFeatures;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.core.AimTracker;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ViewAcquisitionTest {
    private static FeatureSet sample(boolean player, boolean follow, boolean corrections) {
        var s = new SessionData();
        for (int i=0; i<120; i++) {
            var a = new SessionData.Attack();
            a.flags = SessionWriter.Attack.F_LOOK_HITS | (player ? SessionWriter.Attack.F_PLAYER : 0);
            a.targetId = i/20 + 1;
            a.t = 6000L + 1000L*i;
            a.distance = 2.2f;
            a.halfWidth = .3f;
            a.height = 1.8f;
            a.eyeX = .02*Math.sin(.3*i);
            a.eyeY = a.cy = 65.62;
            a.cx = follow ? (i%2 == 0 ? .18 : -.18) : 0;
            a.cz = 2.5;
            a.yaw = follow ? (float)Math.toDegrees(Math.atan2(a.eyeX-a.cx,a.cz))
                    : corrections ? (i%2 == 0 ? .15f : -.15f) : 0;
            a.aimError = (float)AimTracker.angleTo(AimTracker.look(a.yaw,0),a.eyeX,a.eyeY,0,a.cx,a.cy,a.cz);
            s.attacks.add(a);
        }
        var fs = new FeatureSet();
        CombatFeatures.analyze(s,fs);
        return fs;
    }

    @Test void observerDriftAndMinorCorrectionsDoNotTrackAStationaryTarget() {
        for (boolean player : new boolean[]{false,true}) for (boolean corrections : new boolean[]{false,true}) {
            var fs = sample(player,false,corrections);
            assertEquals(120,fs.acc("cmb.aim_center").den);
            assertEquals(1,fs.acc("cmb.aim_center").num);
            var result = Scorer.score(fs,null,"test",new Calibration(),0);
            assertEquals(0,result.strong());
            assertTrue(result.score()<.60);
        }
    }

    @Test void followingAcrossTheConeStillProducesEvidence() {
        for (boolean player : new boolean[]{false,true}) {
            var fs = sample(player,true,false);
            assertEquals(120,fs.acc("cmb.aim_center").num);
            var result = Scorer.score(fs,null,"test",new Calibration(),0);
            assertTrue(result.evidenceByKey().containsKey("enc.aim_center"));
        }
    }
}
