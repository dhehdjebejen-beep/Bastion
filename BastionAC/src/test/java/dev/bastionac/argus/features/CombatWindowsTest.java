package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CombatWindowsTest {
    @Test void nyquistHasUnitPowerAndTickGridCannotProveRegularity() {
        int[] gaps = new int[50];
        for (int i=0; i<gaps.length; i++) gaps[i] = i%2 == 0 ? 75 : 85;
        var shape = ClickDynamics.shape(gaps);
        assertEquals(1,shape.entropy(),1e-9);
        assertEquals(1,shape.peak(),1e-9);
        assertEquals(.98,shape.correlation(),1e-9);
        assertTrue(shape.regular());
        java.util.Arrays.fill(gaps,100);
        assertFalse(ClickDynamics.shape(gaps).regular());
    }

    @Test void aResetOrDelayedConnectionSplitsAdjacentEstimates() {
        var clicks = new Prim.Longs();
        for (int i=0;i<=100;i++) clicks.add(5000 + 81L*i);
        var resets = new Prim.Longs();
        var fs = new FeatureSet();
        var s = new SessionData();
        ClickDynamics.analyze(s,clicks,resets,fs);
        assertEquals(1,fs.acc("cmb.oscillator").momentTotal);
        resets.add(clicks.a[50]);
        fs = new FeatureSet();
        ClickDynamics.analyze(s,clicks,resets,fs);
        assertEquals(0,fs.acc("cmb.oscillator").momentTotal);
        s.pongT.add(clicks.a[50]); s.pongRtt.add(400);
        fs = new FeatureSet();
        ClickDynamics.analyze(s,clicks,new Prim.Longs(),fs);
        assertEquals(0,fs.acc("cmb.oscillator").momentTotal);
    }

    @Test void stationaryHighRateRequiresTwoRealIntervalsNotOneDrainedQueue() {
        for (long dt : new long[]{0, 17, 50, 100}) {
            var s = new SessionData();
            for (int i=0;i<=100;i++) {
                var a = new SessionData.Attack(); a.t=5000+dt*i;
                s.attacks.add(a);
            }
            var fs = new FeatureSet();
            ClickDynamics.analyze(s,new Prim.Longs(),new Prim.Longs(),fs);
            assertEquals(dt==17 || dt==50 ? 1 : 0,fs.acc("cmb.farm_rate").momentTotal);
        }
    }

    @Test void longCleanPrefixCannotHideBurstAndTargetsCannotPool() {
        for (boolean alternate : new boolean[]{false,true}) {
            var fs = new FeatureSet();
            var b = new CombatBursts(1100, fs);
            for (int i=0;i<1100;i++) {
                var a = new SessionData.Attack(); a.t=5000+100L*i; a.targetId=alternate ? i%2 : 1;
                b.add(a,i>=1000 ? .12 : 0,Double.NaN);
            }
            b.finish();
            assertEquals(!alternate,fs.acc("enc.reach_series").momentTotal>0);
            assertEquals(0,fs.acc("enc.aim_lock").momentTotal);
        }
        assertTrue(CombatBursts.lower(12,24,5)<Stats.wilsonLower(12,24));
    }
}
