package dev.bastionac.argus.features;

import dev.bastionac.argus.Calibration;
import dev.bastionac.argus.Scorer;
import dev.bastionac.telemetry.Prim;
import dev.bastionac.telemetry.SessionData;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DistinctTicksTest {
    private static final String KEY = "cmb.farm_rate";

    private static SessionData stream(int n, IntUnaryOperator clock, IntUnaryOperator arrival) {
        var s = new SessionData();
        s.protocol = 774;
        for (int i=0; i<n; i++) {
            var a = new SessionData.Attack();
            a.t = 10000L + arrival.applyAsInt(i);
            a.tick = clock.applyAsInt(i);
            a.ping = 45;
            s.attacks.add(a);
            if (i==0 || a.tick>s.attacks.get(i-1).tick) s.tickEndT.add(a.t+49);
        }
        return s;
    }

    private static double rate(SessionData s) {
        var fs = new FeatureSet();
        ClickDynamics.analyze(s,new Prim.Longs(),new Prim.Longs(),fs);
        var r = Scorer.score(fs,null,"u",new Calibration(),0);
        var acc = fs.acc(KEY);
        double v = fs.value(Features.spec(KEY)).value();
        assertEquals((s.attacks.size()-1)/50, acc.samples.n);
        assertEquals(v>0, acc.momentTotal>0);
        assertEquals(v>0, r.score()>=.60);
        assertTrue(v<=20 && r.score()<.75 && !r.hardHit() && r.strong()==0);
        return v;
    }

    @Test void duplicatesWithinATickCannotIncreaseItsRateOrCompleteAShortSeries() {
        for (int k=1; k<=5; k++) {
            int copies = k;
            for (int spread : new int[]{0,1,5}) {
                IntUnaryOperator tick = i -> i/copies;
                IntUnaryOperator arrival = i -> 50*(i/copies)+spread*(i%copies);
                assertEquals(0, rate(stream(100*copies,tick,arrival)));
                assertEquals(20, rate(stream(100*copies+1,tick,arrival)));
            }
        }
    }

    @Test void neitherClockAloneNorASingleSlowInteriorIsEnough() {
        assertEquals(0,rate(stream(401,i -> i/2, i -> 50*i)));
        assertEquals(0,rate(stream(401,i -> i*2, i -> 50*i)));
        assertEquals(0,rate(stream(401,i -> i, i -> 50*(i-i%2))));
        assertEquals(0,rate(stream(401,i -> i, i -> 70*i)));
        assertEquals(0,rate(stream(101,i -> i+Math.clamp(i-30,0,13), i -> 50*i)));
        assertEquals(50000.0/3100,rate(stream(101,i -> i+Math.clamp(i-30,0,12), i -> 50*i)));
        assertEquals(50000.0/3000,rate(stream(101,i -> i, i -> 60*i)));
    }

    @Test void aClippedClockMustUseAbsoluteIndicesAndMayNotGoBackwards() {
        assertEquals(20,rate(stream(101,i -> i+500000, i -> 50*i)));
        assertEquals(0,rate(stream(101,i -> i==3 ? 1 : i, i -> 50*i)));
        assertEquals(0,rate(stream(101,i -> i-1, i -> 50*i)));
        var missing = stream(201, i -> 0, i -> 50*i);
        missing.tickEndT.n=0;
        assertEquals(0,rate(missing));
    }

    @Test void invalidPacketsInTheMiddleOfAnEchoResetBothClocks() {
        for (int pos : new int[]{0,1,49,50,51,100,251,299,300}) {
            var s=stream(301,i -> i/3, i -> 50*(i/3));
            s.attacks.get(pos).ping=251;
            assertEquals(0,rate(s));
            s.attacks.get(pos).ping=50;
            s.attacks.get(pos).pitch=3;
            assertEquals(0,rate(s));
        }
    }
}
