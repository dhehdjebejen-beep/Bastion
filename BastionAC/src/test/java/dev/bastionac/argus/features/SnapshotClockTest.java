package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import static dev.bastionac.argus.features.CombatPredictionEngine.*;
import static org.junit.jupiter.api.Assertions.*;

class SnapshotClockTest {
    private static SessionData replay(double gap, boolean crop, boolean queued) throws Exception {
        var w = new SessionWriter("u","p",1000,"f",64000);
        w.header("{\"start\":1000}");
        w.move(1000,true,0,64,-.125,true,0,0,true,false);
        for (int i=0;i<=20;i++) {
            long t = 1050+50L*i;
            double z = .125*i, observer = queued ? z-.125 : z;
            if (!queued) w.move(t,true,0,64,z,true,0,0,true,false);
            w.serverTick(t);
            if (i==16) {
                var state = new SessionWriter.State();
                state.y=64; state.z=observer; state.serverTick=50000+i;
                w.state(t,state);
            }
            w.target(t,3,0,-.72f,(float)(z+gap+.3+5*.125-observer),.3f,1.8f);
            if (queued) w.move(t,true,0,64,z,true,0,0,true,false);
        }
        var hit = new SessionWriter.Attack();
        hit.eyeZ=2.5; hit.eyeY=65.62; hit.ping=100; hit.targetId=3;
        hit.distance=(float)(gap+5*.125); hit.cz=hit.eyeZ+gap+.3+5*.125; hit.cy=64.9;
        w.attack(2050,hit);
        w.move(2050,true,0,64,9,true,0,0,true,false);
        return TelemetryReader.readRaw(w.drain(),crop?1400:1000,2050);
    }

    private static double delta(SessionData s) {
        var a=s.attacks.getFirst();
        return excess(s,a,new Result(true,3.1,0,0,false,3,2,false));
    }

    @Test void theEyeAtTheMarkerIsNotTheLastPacketWithItsTimestamp() throws Exception {
        for (boolean crop:new boolean[]{false,true}) for (boolean queued:new boolean[]{false,true}) {
            for (double gap:new double[]{2.98,3.14}) {
                var s=replay(gap,crop,queued);
                var hit=s.attacks.getFirst();
                assertEquals(s.moveT.n-1,hit.moves);
                assertEquals(crop?7:0,markerPrefix(s,hit));
                assertEquals(gap-3,delta(s),1e-6);
            }
        }
    }

    @Test void aCroppedPrefixCannotBeGuessedFromTheAgeOfTheFile() throws Exception {
        var s=replay(3.14,true,true);
        var sample=s.states.getFirst();
        sample.z=999;
        assertEquals(-1,markerPrefix(s,s.attacks.getFirst()));
        assertEquals(0,delta(s));
        sample.z=15*.125;
        assertTrue(delta(s)>.1);
        s.moveZ.a[s.attacks.getFirst().moves-1] += .01;
        assertEquals(0,delta(s));
    }

    @Test void aMissingOrAmbiguousMarkerCannotSupplyPositiveEvidence() throws Exception {
        for (int offset:new int[]{1,50}) {
            var s=replay(3.14,false,true);
            assertTrue(delta(s)>.1);
            s.serverTickT.a[17]+=offset;
            assertEquals(0,delta(s));
        }
    }
}
