package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkerParityTest {
    private static void move(SessionData s, int tick, int flags) {
        s.moveTick.add(tick); s.moveT.add(tick * 50L); s.moveFlags.add(flags);
        s.moveX.add(0); s.moveY.add(0); s.moveZ.add(0);
        s.moveYaw.add(tick); s.movePitch.add(2); s.moveSpeed.add(.1f);
        s.moveInput.add(0); s.moveEnv.add(0); s.moveGround.add(0);
    }

    @Test void masksCarryTheLastPacketAndRejectDuplicatePositionsIndependently() {
        var s = new SessionData();
        int[] ticks = {5,5,6,9,9,10,12,13,14};
        for (int i=0; i<ticks.length; i++) move(s,ticks[i],i==1||i==5||i==7?MV_LOOK:MV_POS);
        boolean[] ordinary = new boolean[ticks.length], wall = new boolean[ticks.length];
        ordinary[0]=ordinary[2]=wall[5]=true;
        var pair = MovementFeatures.reconstruct(s,true,ordinary,wall);
        assertArrayEquals(new boolean[]{false,false,false,false,false,true,true,true,true,true},pair.movement().valid);
        assertArrayEquals(new boolean[]{true,true,true,true,false,false,false,true,true,true},pair.wall().valid);
        pair.movement().valid[7] = false;
        assertTrue(pair.wall().valid[7]);
        assertEquals(450,pair.wall().t[2]);
        assertEquals(10,pair.wall().yaw[6]);
    }

    @Test void packetProjectionKeepsItsOwnGapRule() {
        var s = new SessionData();
        move(s,2,MV_POS); move(s,5,MV_LOOK); move(s,7,MV_POS); move(s,13,MV_POS); move(s,14,MV_POS);
        var pair = MovementFeatures.reconstruct(s,false,new boolean[]{true,false,false,false,false},
                new boolean[]{false,false,true,false,false});
        assertEquals(4,pair.wall().n);
        assertArrayEquals(new boolean[]{false,true,false,true},Arrays.copyOf(pair.movement().valid,4));
        assertArrayEquals(new boolean[]{true,false,false,true},Arrays.copyOf(pair.wall().valid,4));
        assertEquals(5,pair.movement().yaw[1]);
    }

    @Test void aggregatesIgnoreUnusedCapacityAndKeepChronologicalSamples() {
        var fs = new FeatureSet();
        for (String key : new String[]{"cmb.reach","cmb.aim_error","enc.aim_lc_error","enc.aim_center"}) {
            for (double sample : new double[]{2,5,1,3}) fs.sample(key,sample);
            var samples = fs.acc(key).samples;
            Arrays.fill(samples.a,samples.n,samples.a.length,Double.NaN);
            var value = fs.value(Features.ALL.get(key));
            assertEquals(4,value.support());
            assertEquals(switch (key) {
                case "cmb.reach" -> 4.7;
                case "cmb.aim_error" -> 2.5;
                case "enc.aim_lc_error" -> 1.;
                default -> 5.;
            },value.value(),1e-14);
            assertArrayEquals(new double[]{2,5,1,3},samples.toArray());
        }
    }

    @Test void simultaneousHitsDoNotShareHistoryOrDirection() {
        var s = new SessionData();
        for (int t=1; t<=40; t++) {
            move(s,t,MV_POS);
            for (int target=1; target<=2; target++) {
                s.targetId.add(target); s.targetT.add(50L*t);
                s.targetDX.add(0); s.targetDY.add(0); s.targetDZ.add(target==1?3:-4);
                s.targetHW.add(.3f); s.targetH.add(1.8f);
            }
        }
        for (int target : new int[]{1,2,3,2,1,2}) {
            var a = new SessionData.Attack();
            a.t=2000; a.targetId=target; a.flags=SessionWriter.Attack.F_PLAYER;
            a.eyeY=a.cy=1.62; a.yaw=target==1?0:180; a.cz=target==1?3:-4; a.distance=3;
            s.attacks.add(a);
        }
        var standalone = new FeatureSet();
        CombatPredictionEngine.analyze(s,standalone);
        var full = new FeatureSet();
        CombatFeatures.analyze(s,full);
        var lc = full.acc("cmb.reach_lc").samples.toArray();
        assertEquals(5,lc.length);
        assertArrayEquals(standalone.acc("cmb.reach_lc").samples.toArray(),lc);
        assertArrayEquals(new double[]{2.67,3.67,3.67,2.67,3.67},lc,1e-6);
        assertEquals(5,full.acc("cmb.hitbox_miss").den);
        assertEquals(0,full.acc("cmb.hitbox_miss").num);
    }
}
