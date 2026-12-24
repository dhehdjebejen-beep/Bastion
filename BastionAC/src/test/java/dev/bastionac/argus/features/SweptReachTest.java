package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;
import org.junit.jupiter.api.Test;
import static dev.bastionac.argus.features.CombatPredictionEngine.*;
import static dev.bastionac.telemetry.TelemetryFormat.MV_POS;
import static org.junit.jupiter.api.Assertions.*;

class SweptReachTest {
    @Test void firstContactCanLieInsideTheSegmentButOutsideEitherEndpoint() {
        // The bounding rectangle enters at 2.25. The diagonal face enters at 2.5.
        assertEquals(2.5, projectedEntry(-.5,3.5,.5,2.5,.25,0,1));
        assertEquals(2.5, projectedEntry(.5,2.5,-.5,3.5,.25,0,1));
        assertEquals(2.5, projectedEntry(-3.5,.5,-2.5,-.5,.25,-1,0));
        assertEquals(0, projectedEntry(0,0,0,1,.25,0,-1));
        assertEquals(2.75, projectedEntry(.25,3,.25,3,.25,0,1));
        assertEquals(Double.POSITIVE_INFINITY, projectedEntry(-.5,3,-.5,4,.25,0,1));
        assertEquals(Double.POSITIVE_INFINITY, projectedEntry(0,-2,0,-3,.25,0,1));
    }

    @Test void currentSurfaceCorrectionMustNotAccuseAnEarlierLegalCornerHit() {
        double cos = Math.sqrt(3)/2, step = .098/(1-.6*.91);
        double vx = -cos*step, vz = .5*step;
        for (double contact : new double[]{2.99, 3.22}) {
            var s = new SessionData();
            double x = .3f + .5*contact, z = .3f + cos*contact;
            for (int i=-10;i<0;i++) {
                long time = 5000+50L*i;
                s.moveT.add(time+1); s.moveFlags.add(MV_POS);
                s.moveX.add(vx*(i+1)); s.moveY.add(64); s.moveZ.add(vz*(i+1));
                s.targetId.add(1); s.targetT.add(time+2);
                s.targetDX.add((float)(x+6*vx)); s.targetDY.add(-.72f); s.targetDZ.add((float)(z+6*vz));
                s.targetHW.add(.3f); s.targetH.add(1.8f);
            }
            var a = new SessionData.Attack();
            a.t=5000; a.moves=s.moveT.n; a.targetId=1; a.eyeY=65.62; a.yaw=-30; a.ping=200;
            a.cx=x+7*vx; a.cz=z+7*vz; a.cy=64.9; a.halfWidth=.3f; a.height=1.8f;
            a.distance=(float)Math.hypot(a.cx-.3f,a.cz-.3f);
            var hit = trace(new Vec(0,a.eyeY,0),look(a.yaw,0),new Box(x-.3f,64,z-.3f,x+.3f,65.8,z+.3f));
            assertEquals(contact,hit.distance(),1e-12);
            var broad = predict(s,a);
            assertTrue(broad.history() && Double.isFinite(broad.distance()));
            double delta = excess(s,a,broad);
            if (contact < 3) assertTrue(delta <= 0);
            else assertTrue(delta > .2 && delta <= contact-3 + 1e-6);
        }
    }

    @Test void broadOnlyIntersectionDoesNotMeasureNarrowReach() {
        var s=new SessionData();
        for (int i=0;i<=8;i++) {
            long t=1000+50L*i;
            s.moveT.add(t);s.moveFlags.add(MV_POS);s.moveX.add(0);s.moveY.add(0);s.moveZ.add(0);
            s.targetT.add(t);s.targetId.add(1);s.targetDX.add((float)Math.min(.6,i*.3));
            s.targetDY.add(0);s.targetDZ.add(3.6f);s.targetHW.add(.3f);s.targetH.add(1.8f);
        }
        var a=new SessionData.Attack();
        a.t=1400;a.moves=s.moveT.n;a.ping=150;a.targetId=1;a.eyeY=a.cy=1.62;
        a.cx=.6;a.cz=3.6;a.distance=(float)Math.hypot(.3,3.3);
        var r=predict(s,a);
        assertTrue(r.history() && Double.isFinite(r.distance()));
        assertEquals(0, excess(s,a,r));
    }
}
