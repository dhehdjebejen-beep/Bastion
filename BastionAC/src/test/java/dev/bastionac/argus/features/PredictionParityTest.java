package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static dev.bastionac.telemetry.TelemetryFormat.MV_POS;
import static org.junit.jupiter.api.Assertions.*;

class PredictionParityTest {
    @Test void horizontalProjectionPreservesBothMinimaAcrossInputModes() {
        var rng = new Random(796143);
        for (int i=0; i<4096; i++) {
            boolean ground=(i&1)!=0, using=(i&2)!=0, sneak=(i&4)!=0, spear=(i&8)!=0, keys=(i&16)!=0;
            float slip=(i&32)!=0?.98f:.6f, frost=(i&64)!=0?.7f:1, speed=(i&128)!=0?.1f:.16f;
            float yaw=rng.nextFloat()*720-360;
            int current=rng.nextInt(128), previous=rng.nextInt(128);
            double vx=rng.nextDouble()-.5, vz=rng.nextDouble()-.5;
            double dx=rng.nextDouble()-.5, dz=rng.nextDouble()-.5;
            var all=MovementPredictionEngine.residual(vx,.1,vz,dx,.42,dz,ground,yaw,speed,slip,.08f,.42f,
                    current,previous,keys,using,.2f,spear,sneak,frost,false);
            var reduced=MovementPredictionEngine.residual(vx,.1,vz,dx,.42,dz,ground,yaw,speed,slip,.08f,.42f,
                    current,previous,keys,using,.2f,spear,sneak,frost,true);
            assertTrue(Double.isFinite(all.spatial()));
            assertTrue(Double.isNaN(reduced.spatial()));
            assertEquals(all.physical(),reduced.physical());
            assertEquals(all.input(),reduced.input());
        }
    }

    @Test void outerHitMustNotEraseAMissInTheInnerWindow() {
        var s=new SessionData();
        for(int i=0;i<=20;i++) {
            long t=1000+i*50;
            s.moveT.add(t);s.moveFlags.add(MV_POS);s.moveX.add(0);s.moveY.add(0);s.moveZ.add(0);
            s.targetT.add(t);s.targetId.add(7);
            s.targetDX.add(i<=16?0:2);s.targetDY.add(0);s.targetDZ.add(3);
            s.targetHW.add(.3f);s.targetH.add(1.8f);
        }
        var a=new SessionData.Attack();a.t=2000;a.eyeY=a.cy=1.62;a.targetId=7;a.cx=2;a.cz=3;
        var r=CombatPredictionEngine.predict(s,a);
        assertEquals(0,r.miss());
        assertTrue(r.trailingOnly());
        assertFalse(r.backtrack());
        s.targetDX.a[19]=0;
        assertFalse(CombatPredictionEngine.predict(s,a).trailingOnly());
    }

    @Test void disjointBlocksDoNotShareHistogramCounts() {
        var clicks=new Prim.Longs();
        long t=4000;
        clicks.add(t);
        for(int block=0;block<12;block++)for(int j=0;j<50;j++) {
            t+=block%6<2?100:block%6<4?81:85+(j%2==1?10:0);
            clicks.add(t);
        }
        var fs=new FeatureSet();
        ClickDynamics.analyze(new SessionData(),clicks,new Prim.Longs(),fs);
        var series=fs.acc("cmb.oscillator");
        assertEquals(4,series.momentTotal);
        assertEquals(12,series.samples.n);
        for(int i=0;i<12;i++)assertEquals(i%6==3||i%6==5?1.:0.,series.samples.a[i]);
    }
}
