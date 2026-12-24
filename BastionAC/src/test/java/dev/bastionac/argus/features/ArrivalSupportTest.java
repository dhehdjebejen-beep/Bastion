package dev.bastionac.argus.features;

import dev.bastionac.argus.Calibration;
import dev.bastionac.argus.Scorer;
import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import java.util.function.IntToLongFunction;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ArrivalSupportTest {
    private static final String KEY = "cmb.farm_rate";

    private static SessionData run(int intervals, IntToLongFunction time) {
        var s = new SessionData();
        for (int i=0; i<=intervals; i++) {
            var a = new SessionData.Attack();
            a.t = 10000 + time.applyAsLong(i);
            a.ping = 40;
            s.attacks.add(a);
        }
        return s;
    }

    private static double rate(SessionData s) {
        var fs = new FeatureSet();
        ClickDynamics.analyze(s, new Prim.Longs(), new Prim.Longs(), fs);
        var r = Scorer.score(fs, null, "u", new Calibration(), 0);
        double value = fs.value(Features.spec(KEY)).value();
        assertEquals(value > 0, r.score() >= .6);
        assertEquals(0, r.strong());
        assertFalse(r.hardHit());
        assertTrue(r.score() < .75);
        return value;
    }

    @Test void anEchoCannotCompleteOneHundredIntervals() {
        for (int ms : new int[]{0,1,5,24,25}) {
            for (int at : new int[]{0,1,49,50,51,98,99}) {
                assertEquals(0, rate(run(100, i -> i<=at ? i*50L : (i-1)*50L + (i==at+1 ? ms : 0))));
            }
            assertEquals(0, rate(run(600, i -> (i/2)*100L + (i%2)*ms)));
        }
        assertEquals(0, rate(run(99, i -> i*50L)));
        assertEquals(20, rate(run(100, i -> i*50L)));
        assertEquals(20, rate(run(101, i -> i*50L)));
    }

    @Test void invalidFirstPacketOrChangeOfWorldBreaksSupport() {
        for (int index : new int[]{0,1,49,50,51,100}) {
            var s = run(100, i -> i*50L);
            s.attacks.get(index).ping=251;
            assertEquals(0,rate(s));
            s.attacks.get(index).ping=250;
            assertEquals(20,rate(s));
            s.attacks.get(index).world=1;
            assertEquals(0,rate(s));
        }
        var s = run(100, i -> i*50L);
        s.pongT.add(5000); s.pongRtt.add(301);
        assertEquals(0,rate(s));
    }

    @Test void releaseOfQueuedTicksIsNotSustainedDensity() {
        for (int batch : new int[]{2,3,4,8}) {
            assertEquals(0, rate(run(600, i -> (i/batch)*batch*50L)));
            assertEquals(0, rate(run(600, i -> (i/batch)*batch*50L + i%batch)));
        }
        assertTrue(rate(run(100, i -> 17L*i))>=16);
        assertTrue(rate(run(400, i -> 16L*i + (i%2)*12))>=16);
    }

    @Test void theSlowestInteriorIntervalCanVetoButCannotCreateAnEpisode() {
        assertEquals(0, rate(run(100, i -> i*50L + 50L*Math.clamp(i-38,0,24))));
        assertEquals(16, rate(run(100, i -> i*50L + 25L*(Math.min(i,50)/2))));
        assertEquals(16, rate(run(100, i -> i*50L + 25L*(Math.max(i-50,0)/2))));
        assertEquals(0, rate(run(100, i -> i*50L + (i>=50 ? 151 : 0))));
    }

    @Test void aRejectedBlockCannotDonateItsArrivalHistory() {
        var s = run(201, i -> i<=150 ? 50L*i : (i-1)*50L+(i==151 ? 1 : 0));
        s.attacks.get(70).ping=251;
        assertEquals(0,rate(s));
    }
}
