package dev.bastionac.argus.features;

import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StationaryEpochTest {
    private static void append(SessionData s, int tick, int delay) {
        var a = new SessionData.Attack();
        a.t = 10000L+50L*tick+delay;
        a.tick = tick;
        a.ping = 55;
        s.attacks.add(a);
    }

    private static SessionData stream(int prefix, int gaps, int step) {
        var s = new SessionData();
        s.protocol = 774;
        for (int i=0; i<prefix; i++) append(s,i,0);
        for (int i=0; i<=gaps; i++) append(s,100+i*step,0);
        return s;
    }

    private static FeatureSet.Acc estimates(SessionData s) {
        var out = new FeatureSet();
        ClickDynamics.analyze(s,new Prim.Longs(),new Prim.Longs(),out);
        var acc = out.acc("cmb.farm_rate");
        assertEquals((s.attacks.size()-1)/50,acc.samples.n);
        return acc;
    }

    @Test void unrelatedPrefixCannotChooseThePhase() {
        for (int p=0; p<50; p++) {
            assertEquals(0,estimates(stream(p,99,1)).momentTotal);
            assertEquals(0,estimates(stream(p,200,2)).momentTotal);
            var a = estimates(stream(p,150,1));
            assertEquals(2,a.momentTotal);
            assertEquals(20000,a.moments.a[0]);
            assertEquals(22500,a.moments.a[1]);
        }
    }

    @Test void anEchoNeitherCompletesNorHidesAnIndependentPair() {
        for (int pos=0; pos<100; pos++) {
            for (int gaps : new int[]{99,100}) {
                var s = stream(1,gaps,1);
                append(s,100+pos,1);
                s.attacks.add(pos+2,s.attacks.removeLast());
                assertEquals(gaps==100 ? 1 : 0,estimates(s).momentTotal);
            }
        }
    }

    @Test void lastEchoAndSharedTickCanInvalidateACompletedBlock() {
        for (int pos : new int[]{50,100}) {
            var s = stream(0,150,1);
            append(s,100+pos,1);
            s.attacks.getLast().ping=251;
            s.attacks.add(pos+1,s.attacks.removeLast());
            assertEquals(0,estimates(s).momentTotal);
        }
        var s = stream(0,100,1);
        append(s,200,5);
        s.attacks.getLast().eyeZ=.3;
        assertEquals(0,estimates(s).momentTotal);
    }

    @Test void aFailedBlockDoesNotMoveTheNextMeasurement() {
        var s = stream(17,200,1);
        s.attacks.get(17+60).ping=251;
        var acc = estimates(s);
        assertEquals(1,acc.momentTotal);
        assertEquals(25000,acc.moments.a[0]);
        assertEquals(20,acc.samples.a[3]);
    }
}
