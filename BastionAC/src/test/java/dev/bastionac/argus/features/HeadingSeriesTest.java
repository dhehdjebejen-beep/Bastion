package dev.bastionac.argus.features;

import dev.bastionac.argus.Calibration;
import dev.bastionac.argus.Scorer;
import dev.bastionac.telemetry.SessionData;
import org.junit.jupiter.api.Test;

import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class HeadingSeriesTest {
    private static void frame(SessionData s,int tick,long time,int flags,float yaw) {
        s.moveTick.add(tick);s.moveT.add(time);s.moveFlags.add(flags);
        s.moveYaw.add(yaw);s.movePitch.add(0);
        s.moveX.add(0);s.moveY.add(64);s.moveZ.add(0);
    }

    private static FeatureSet analyze(SessionData s) {
        for(long t=1000;t<=s.moveT.last();t+=900) {
            var a=new SessionData.Attack();a.t=t;s.attacks.add(a);
        }
        var out=new FeatureSet();CombatPredictionEngine.analyze(s,out);
        return out;
    }

    @Test void positionBetweenLooksCannotInventCameraReversals() {
        var s=new SessionData();s.protocol=774;
        for(int i=0;i<=640;i++) {
            long t=1000+i*50L;
            float yaw=(45*i+180)%360-180;
            if(i%3==2) {
                frame(s,i,t-2,MV_LOOK,yaw-90);
                frame(s,i,t-1,MV_POS,0);
            }
            frame(s,i,t,MV_LOOK,yaw);
            frame(s,i,t+1,MV_POS,0);
        }
        var fs=analyze(s);
        assertEquals(0,fs.acc("cmb.snap_back").num);
        assertEquals(640,fs.acc("cmb.snap_back").den);
        assertArrayEquals(new double[638],fs.acc("cmb.angular_jerk").samples.toArray());
        assertArrayEquals(new double[5],fs.acc("cmb.step_entropy").samples.toArray());
        assertTrue(Scorer.score(fs,null,"sample",new Calibration(),0).score()<.6);
    }

    @Test void tickAndArrivalGapsRequireFreshHistory() {
        for(int version:new int[]{767,768}) {
            var s=new SessionData();s.protocol=version;
            for(int i=0;i<120;i++) {
                int tick=i+3*(i/3);
                frame(s,tick,1000+tick*50L,MV_LOOK,i*44);
            }
            var fs=analyze(s);
            assertEquals(80,fs.acc("cmb.snap_back").den);
            assertNull(fs.value(Features.spec("cmb.angular_jerk")));
        }
    }

    @Test void queuedFinalAnglesPreserveRealReturnsAndTimes() {
        var s=new SessionData();s.protocol=774;
        for(int i=0;i<7;i++) {
            long time=1000+200L*(i/4);
            frame(s,i,time,MV_LOOK,0);
            frame(s,i,time,MV_POS,0);
            frame(s,i,time,MV_LOOK,(i%2)*45);
            frame(s,i,time+1,MV_POS,0);
        }
        var fs=analyze(s);
        var snap=fs.acc("cmb.snap_back");
        assertEquals(5,snap.num);
        assertArrayEquals(new long[]{1000,1000,1200,1200,1200},java.util.Arrays.copyOf(snap.moments.a,snap.moments.n));
        assertArrayEquals(new double[]{1440000,1440000,1440000,1440000},fs.acc("cmb.angular_jerk").samples.toArray());
    }

    @Test void blockedTurnsBreakTheDerivativeChain() {
        for(boolean mounted:new boolean[]{true,false}) {
            var s=new SessionData();s.protocol=774;
            if(mounted)s.vehicleT.add(1500);else s.tpSentT.add(1500);
            int resume=mounted?15:41;
            for(int i=0;i<resume+3;i++)frame(s,i,1000+50L*i,MV_LOOK,i*i);
            // Ticks 1..5 and three transitions immediately after the exclusion.
            assertArrayEquals(new double[4],analyze(s).acc("cmb.angular_jerk").samples.toArray());
        }
    }
}
