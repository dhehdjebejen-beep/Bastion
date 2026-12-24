package dev.bastionac.argus.features;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class ImpulseReuseTest {
    @Test void graceAndGlideMasksCannotHideTheImpulseResponse() throws Exception {
        for(boolean queue:new boolean[]{false,true}) for(double accepted:new double[]{0,.5,1}) {
            var s=CausalPredictionTest.impulse(accepted,.6,false,queue);
            var masked=new boolean[s.moveT.n];
            Arrays.fill(masked,true);
            var streams=MovementFeatures.reconstruct(s,true,masked,masked);
            var expected=MovementPredictionEngine.impulses(s,null);
            assertEquals(1,expected.size());
            assertTrue(expected.getFirst().judged());
            assertEquals(accepted<1,expected.getFirst().ignored());
            assertEquals(expected,MovementPredictionEngine.impulses(s,null,streams.response()));
            assertFalse(streams.movement().valid[18]);
            assertFalse(streams.wall().valid[18]);
            var features=new FeatureSet();
            MovementFeatures.analyze(s,features,null);
            assertEquals(1,features.acc("pred.kb_ignore").den);
            assertEquals(accepted<1?1:0,features.acc("pred.kb_ignore").num);
        }
    }

    @Test void duplicatePositionsInvalidateTheResponseEvenAfterAGap() throws Exception {
        var s=CausalPredictionTest.impulse(0,.6,false,false);
        s.moveTick.a[18]=s.moveTick.a[19];
        var mask=new boolean[s.moveT.n];
        var streams=MovementFeatures.reconstruct(s,true,mask,mask);
        assertTrue(streams.response().valid[18]);
        assertFalse(streams.response().valid[19]);
        var observed=MovementPredictionEngine.impulses(s,null,streams.response());
        assertEquals(MovementPredictionEngine.impulses(s,null),observed);
        assertEquals("environment",observed.getFirst().reason());
        assertFalse(observed.getFirst().judged());
        s.velT.n=0;
        assertNull(MovementFeatures.reconstruct(s,true,mask,mask).response());
    }

    @Test void unknownItemAndSpearDoNotShareASlowdownContract() throws Exception {
        var s=CausalPredictionTest.impulse(1,.6,false,false);
        Arrays.fill(s.moveEnv.a,ENV_USING_ITEM);
        s.priorUseItem=2;
        var lookup=new MovementFeatures.BlockInfo() {
            public float slipperiness(int id) {return .6f;}
            public boolean spear(int id) {return id==1;}
        };
        var unknown=MovementPredictionEngine.impulses(s,lookup).getFirst();
        assertFalse(unknown.judged());
        assertEquals("unmodelled response",unknown.reason());
        s.useT.add(1900);s.useItem.add(1);
        var known=MovementPredictionEngine.impulses(s,lookup).getFirst();
        assertTrue(known.judged());
        assertFalse(known.ignored());
        assertEquals(1,known.fraction());
    }

    @Test void materialPropertiesBelongToOneReplay() throws Exception {
        var s=CausalPredictionTest.impulse(.5,.6,false,false);
        class Resolver implements MovementFeatures.BlockInfo {
            int blocks,items,spears;
            public float slipperiness(int id) {blocks++;return .6f;}
            public float useMultiplier(int id) {items++;return .2f;}
            public boolean spear(int id) {spears++;return false;}
        }
        Arrays.fill(s.moveEnv.a,ENV_USING_ITEM);
        s.priorUseItem=0;
        var lookup=new Resolver();
        for(int i=1;i<=2;i++) {
            var fit=MovementPredictionEngine.impulses(s,lookup).getFirst();
            assertTrue(fit.ignored());
            assertEquals(.5,fit.fraction());
            assertEquals(i,lookup.blocks);
            assertEquals(i,lookup.items);
            assertEquals(i,lookup.spears);
        }
    }
}
