package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;
import org.junit.jupiter.api.Test;
import static dev.bastionac.argus.features.MovementPredictionEngine.*;
import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class DrivePhysicsTest {
    @Test void boostIsGroundedAndDoesNotScaleWithTheIceAttribute() {
        var sprint=new Branch(1,0,1,true);
        var walk=new Branch(1,0,0,true);
        for(float slip:new float[]{.6f,.98f,.989f}) {
            var jump=step(.0029,-.09,0,true,90,.13f,slip,.08f,.42f,sprint,.3f,1,false);
            var plain=step(0,-.09,0,true,90,.13f,slip,.08f,.42f,walk,.3f,1,false);
            assertEquals(-.2f,jump.x()-plain.x(),1e-12);
            assertEquals(.42f,jump.y());
            assertEquals(jump.x()*(slip*.91f),jump.nextX());
            var air=step(.0029,-.09,0,false,90,.13f,slip,.08f,.42f,sprint,.3f,1,false);
            assertEquals(-.98f*(double).026f,air.x(),1e-12);
            assertEquals(-.09,air.y());
            assertEquals(air.x()*.91f,air.nextX());
        }
    }

    @Test void itemUseDoesNotInheritTheUnconstrainedJumpBoost() {
        var pressed=IN_FORWARD|IN_SPRINT|IN_JUMP;
        var jump=step(0,0,0,true,0,.13f,.6f,.08f,.42f,new Branch(1,0,1,true),.3f,1,false);
        for(boolean spear:new boolean[]{false,true}) {
            var r=residual(0,0,0,0,.42f,jump.z(),true,0,.13f,.6f,.08f,.42f,
                    pressed,pressed,true,true,.2f,spear);
            if(spear)assertEquals(0,r.spatial());
            else assertTrue(r.physical()>.29 && r.input()>.29);
        }
    }

    @Test void aReleasedKeyCannotRepeatThePreviousSprintJump() {
        var s=new SessionData();s.protocol=774;s.hasInput=true;
        var t=new MovementFeatures.Ticks(8);t.n=8;
        for(int i=0;i<t.n;i++) {
            t.valid[i]=t.ground[i]=true;t.speed[i]=.13f;t.t[i]=50L*i;
            if(i<2)continue;
            boolean run=i%2==0;
            t.input[i]=run?IN_FORWARD|IN_SPRINT|IN_JUMP:0;
            double v=(t.z[i-1]-t.z[i-2])*(.6f*.91f);
            double input=run?.2f+(double).98f*.13f:0;
            t.z[i]=t.z[i-1]+v+input;
        }
        var fs=new FeatureSet();
        analyze(s,t,fs,null);
        for(String k:new String[]{"move.pred_offset","pred.input_offset"}) {
            assertEquals(6,fs.acc(k).den);
            assertEquals(0,fs.acc(k).num);
        }
    }
}
