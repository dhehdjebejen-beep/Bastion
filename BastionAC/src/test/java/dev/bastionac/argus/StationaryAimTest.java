package dev.bastionac.argus;

import dev.bastionac.argus.features.CombatFeatures;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.config.ACConfig;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StationaryAimTest {
    private static FeatureSet collect(int interval, boolean track, float sway) {
        var s=new SessionData();
        for(int i=0;i<201;i++) {
            var a=new SessionData.Attack();
            a.t=6000L+i*(long)interval;
            a.flags=SessionWriter.Attack.F_LOOK_HITS;
            a.eyeY=a.cy=65.62;
            a.distance=2.2f;a.halfWidth=.3f;a.height=1.8f;
            a.targetId=i/20;
            float bearing=(track?i:0)+.5f;
            a.yaw=(track?i:0)+(i%2==0?sway:-sway);
            double angle=Math.toRadians(bearing);
            a.cx=-2.5*Math.sin(angle);a.cz=2.5*Math.cos(angle);a.aimError=Math.abs(bearing-a.yaw);
            s.attacks.add(a);s.swingT.add(a.t);s.swingHand.add(0);
        }
        var fs=new FeatureSet();
        CombatFeatures.analyze(s,fs);
        return fs;
    }

    @Test void stationaryViewIsOneAcquisitionEvenAcrossTargets() {
        for(int interval:new int[]{50,1000}) {
            var fs=collect(interval,false,0);
            assertEquals(1,fs.acc("cmb.aim_center").num);
            assertEquals(201,fs.acc("cmb.aim_center").den);
            var r=Scorer.score(fs,null,"test",new Calibration(),0);
            assertFalse(r.evidenceByKey().containsKey("enc.aim_center"));
            assertFalse(r.evidenceByKey().containsKey("cmb.aim_center"));
            assertEquals(0,r.strong());
            assertTrue(r.score()<new ACConfig.ProactiveCfg().enforceScore);
            assertEquals(interval==50?CaseFile.Verdict.SUSPECT:CaseFile.Verdict.CLEAN,
                    Argus.verdictOf(r,new ACConfig.ArgusCfg()));
        }
    }

    @Test void smallCorrectionsInsideTheSameConeDoNotCreateAcquisitions() {
        for(int interval:new int[]{50,1000}) {
            var fs=collect(interval,false,.3f);
            assertEquals(1,fs.acc("cmb.aim_center").num);
            var r=Scorer.score(fs,null,"test",new Calibration(),0);
            assertEquals(0,r.strong());
            assertTrue(r.score()<new ACConfig.ProactiveCfg().enforceScore);
        }
    }

    @Test void aNewViewCanStillConfirmRepeatedTargetAcquisition() {
        var fs=collect(1000,true,0);
        assertEquals(201,fs.acc("cmb.aim_center").num);
        assertTrue(fs.value(Features.spec("enc.aim_center")).value()>.5);
    }

    @Test void rhythmAndRateDoNotReturnThroughTruncatedAlertHistory() {
        var c=new CaseFile();
        var u=new UUID(0,1);
        for(int i=0;i<120;i++) c.addSignal(new Signal(i,u,"test",Signal.Kind.ALERT,i<60?"CPS: 22":"AutoClick VL 3"));
        assertEquals(0,Argus.signalEvidence(c));
        assertEquals(0,Analysis.telemetryFlagEvidence(Map.of("CPS",50,"autoclick",50,"speed",3)));
        for(int i=0;i<60;i++) c.addSignal(new Signal(200+i,u,"test",Signal.Kind.ALERT,"speed VL 3"));
        assertEquals(.625,Argus.signalEvidence(c),1e-12);
        assertTrue(Analysis.telemetryFlagEvidence(Map.of("speed",3,"timer",2))>0);
    }
}
