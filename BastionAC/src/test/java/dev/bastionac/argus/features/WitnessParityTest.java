package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class WitnessParityTest {
    @Test void recordedBranchIsAdmissibleForEveryKeyMask() {
        Random random = new Random(3954);
        for (int i=0; i<8192; i++) {
            int keys = i&127;
            float yaw = random.nextFloat()*720-360, speed = (i&128)!=0?.11f:.14f;
            float slip = (i&256)!=0?.98f:.6f;
            boolean ground = (i&512)!=0;
            double x=random.nextDouble()-.5, z=random.nextDouble()-.5;
            double dx=x+random.nextDouble()*.25, dz=z+random.nextDouble()*.25;
            var all = MovementPredictionEngine.residual(x,.2,z,dx,.3,dz,ground,yaw,speed,slip,.08f,.42f,
                    keys,keys,true,false,.2f,false);
            double single = MovementPredictionEngine.recordedError(x,z,dx,dz,ground,yaw,speed,slip,keys);
            assertTrue(all.input()<=single && all.physical()<=single);
        }
    }

    @Test void walkingNearEachThresholdStillUsesIndependentComparisons() {
        var s = new SessionData(); s.hasInput=true; s.protocol=768;
        var t = new MovementFeatures.Ticks(3); t.n=3;
        Arrays.fill(t.valid,true); Arrays.fill(t.ground,true); Arrays.fill(t.speed,.1f);
        t.t[1]=50; t.t[2]=100; t.input[1]=t.input[2]=IN_FORWARD;
        var forward = MovementPredictionEngine.step(0,0,0,true,0,.1f,.6f,.08f,.42f,
                new MovementPredictionEngine.Branch(1,0,0,false),.3f,1,false);
        t.z[2]=forward.z();
        for (double limit : new double[]{.0045,.01}) {
            for (double e : new double[]{Math.nextDown(limit),limit,Math.nextUp(limit)}) {
                t.x[2]=e;
                var fs=new FeatureSet();
                MovementPredictionEngine.analyze(s,t,fs,null);
                assertEquals(1,fs.acc("move.pred_offset").den);
                assertEquals(e>.0045?1:0,fs.acc("move.pred_offset").num);
                assertEquals(1,fs.acc("pred.input_offset").den);
                assertEquals(e>.01?1:0,fs.acc("pred.input_offset").num);
            }
        }
    }

    @Test void anUnobservedSprintJumpCannotClearTheInputResidual() {
        var s=new SessionData(); s.hasInput=true; s.protocol=768;
        var t=new MovementFeatures.Ticks(3); t.n=3;
        Arrays.fill(t.valid,true); Arrays.fill(t.ground,true); Arrays.fill(t.speed,.13f);
        t.input[1]=t.input[2]=IN_FORWARD|IN_SPRINT;
        t.z[2]=.2f+.98*.13;
        var fs=new FeatureSet();
        MovementPredictionEngine.analyze(s,t,fs,null);
        assertEquals(0,fs.acc("move.pred_offset").num);
        assertEquals(1,fs.acc("pred.input_offset").num);
    }

    @Test void skippedSpectraCannotJoinUnrelatedRegularBlocks() {
        var times=new Prim.Longs(); times.add(10000);
        int[] gaps=new int[50];
        var rng=new Random(4463);
        var expected=new double[600];
        ClickDynamics.Shape previous=null;
        for (int i=0; i<expected.length; i++) {
            for (int j=0; j<gaps.length; j++) {
                gaps[j]=switch (i%10) {
                    case 0,1,3 -> 81;
                    case 2 -> 100;
                    case 4,5 -> (j&1)==1?85:75;
                    case 6 -> (j&1)==1?120:40;
                    case 7 -> 201;
                    default -> 25+rng.nextInt(276);
                };
                times.add(times.last()+gaps[j]);
            }
            var full=ClickDynamics.shape(gaps);
            expected[i]=full.matches(previous)?1:0;
            previous=(i+1)%6==0?null:full;
        }
        var fs=new FeatureSet();
        ClickDynamics.analyze(new SessionData(),times,new Prim.Longs(),fs);
        assertTrue(Arrays.stream(expected).sum()>100);
        assertArrayEquals(expected,fs.acc("cmb.oscillator").samples.toArray());
    }

    @Test void aShrinkingHistoryAfterAnOutOfOrderTrackCannotReuseStaleFaces() {
        var s=new SessionData();
        for (int i=0; i<=100; i++) {
            int time=1000+10*i;
            s.moveT.add(time); s.moveFlags.add(MV_POS);
            s.moveX.add(0); s.moveY.add(0); s.moveZ.add(0);
            s.targetT.add(i==87?time-15:time); s.targetId.add(i>=90?2:1);
            s.targetDX.add(0); s.targetDY.add(0); s.targetDZ.add(i>=90?4:2);
            s.targetHW.add(.3f); s.targetH.add(1.8f);
        }
        for (int id : new int[]{1,2,3,1,2}) {
            var a=new SessionData.Attack(); a.t=2000; a.eyeY=a.cy=1.62; a.targetId=id;
            a.cz=id==1?2:4; a.flags=SessionWriter.Attack.F_PLAYER;
            s.attacks.add(a);
        }
        var fs=new FeatureSet();
        CombatPredictionEngine.analyze(s,fs);
        assertEquals(4,fs.acc("cmb.hitbox_miss").den);
        assertEquals(0,fs.acc("cmb.hitbox_miss").num);
        assertArrayEquals(new double[]{1.67,3.67,1.67,3.67},fs.acc("cmb.reach_lc").samples.toArray(),1e-6);
        var missing=CombatPredictionEngine.predict(s,s.attacks.get(2));
        assertFalse(missing.history());
        assertEquals(3.67,missing.distance(),1e-6);
    }
}
