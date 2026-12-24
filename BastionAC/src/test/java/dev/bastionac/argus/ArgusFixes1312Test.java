package dev.bastionac.argus;

import dev.bastionac.argus.features.ClientFeatures;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.argus.features.WorldFeatures;
import dev.bastionac.config.ACConfig;
import dev.bastionac.telemetry.SessionData;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArgusFixes1312Test {

    private static void addMove(SessionData s, long t, double x, double y, double z, float yaw, float pitch) {
        s.moveT.add(t);
        s.moveFlags.add(0);
        s.moveX.add(x);
        s.moveY.add(y);
        s.moveZ.add(z);
        s.moveYaw.add(yaw);
        s.movePitch.add(pitch);
        s.moveInput.add(0);
        s.moveEnv.add(0);
        s.moveGround.add(0);
        s.moveSpeed.add(0.1f);
        s.moveTick.add(0);
        s.moveServerTick.add(0);
    }

    private static void addPlace(SessionData s, long t, BlockPos pos, Direction face, float hx, float hy, float hz) {
        s.placeT.add(t);
        s.placePos.add(pos.asLong());
        s.placeFace.add(face.getIndex());
        s.placeHX.add(hx);
        s.placeHY.add(hy);
        s.placeHZ.add(hz);
        s.placeItem.add(1);
    }

    @Test
    void scaffoldInsideFaceTriggersHardHitAndGuilty() {
        SessionData s = new SessionData();
        // Player at x=3.3 looks WEST while clicking the EAST face (x=4.0, normal=+1,0,0) -> outside = -0.70.
        for (int i = 0; i < 12; i++) {
            long t = 1_000L + i * 250L;
            addMove(s, t, 3.3, 64.0, 10.5, 90.0f, 0.0f);
            addPlace(s, t + 10, new BlockPos(3, 64, 10), Direction.EAST, 1.0f, 0.5f, 0.5f);
        }
        FeatureSet fs = new FeatureSet();
        WorldFeatures.analyze(s, fs);

        FeatureSet.Value inside = fs.value(Features.spec("world.place_inside"));
        assertTrue(inside != null && inside.value() == 1.0, "expected 100% inside-face hits");
        Scorer.Result r = Scorer.score(fs, null, "u1", new Calibration(), 1.5);
        assertTrue(r.hardHit(), "world.place_inside should trigger hardHit on sustained impossible clicks");
        assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(r, new ACConfig.ArgusCfg()));
    }

    @Test
    void normalLegitPlacementProducesZeroScaffoldEvidence() {
        SessionData s = new SessionData();
        // Player stands at x=5.8, looks WEST (-X) at the EAST face of block (3,64,10) at x=4.0 -> outside = +1.8, aim = 1.0.
        for (int i = 0; i < 12; i++) {
            long t = 2_000L + i * 300L;
            addMove(s, t, 5.8, 64.0, 10.5, 90.0f, 20.0f);
            addPlace(s, t + 10, new BlockPos(3, 64, 10), Direction.EAST, 1.0f, 0.5f, 0.5f);
        }
        FeatureSet fs = new FeatureSet();
        WorldFeatures.analyze(s, fs);

        assertEquals(0.0, fs.value(Features.spec("world.place_inside")).value(), 1e-6);
        assertEquals(0.0, fs.value(Features.spec("world.place_off_aim")).value(), 1e-6);
    }

    @Test
    void multiAlertConvergencePromotesSingleStrongFeatureToGuilty() {
        ACConfig.ArgusCfg cfg = new ACConfig.ArgusCfg();
        CaseFile c = new CaseFile();
        c.signals.add(sig(1000L, Signal.Kind.ALERT, "fly VL 5.0"));
        c.signals.add(sig(2000L, Signal.Kind.ALERT, "speed VL 6.0"));
        c.signals.add(sig(3000L, Signal.Kind.ALERT, "spider VL 4.0"));

        Scorer.Row strongRow = new Scorer.Row(Features.spec("move.pred_offset"), 0.5, 300, 0.01, 0.05, 9.8, 3.0, "test");
        Scorer.Result r = new Scorer.Result(List.of(strongRow), Map.of(), 3.0, 2.5, 0.995, 1, false, true);

        assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(r, c, cfg));
        assertEquals(CaseFile.Verdict.SUSPECT, Argus.verdictOf(r, null, cfg));
    }

    @Test
    void isolatedGcdStaysCleanButCombinedWithCombatRemainsSuspect() {
        ACConfig.ArgusCfg cfg = new ACConfig.ArgusCfg();
        Scorer.Row gcd = new Scorer.Row(Features.spec("cmb.gcd_off"), 0.85, 600, 0.0, 0.08, 10.6, 2.3, "test");
        Scorer.Result gcdOnly = new Scorer.Result(List.of(gcd), Map.of(), 2.3, 0.4, 0.96, 1, false, true);
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(gcdOnly, cfg));

        Scorer.Row aim = new Scorer.Row(Features.spec("cmb.aim_center"), 0.5, 50, 0.0, 0.04, 12.5, 1.8, "test");
        Scorer.Result gcdPlusAim = new Scorer.Result(List.of(gcd, aim), Map.of(), 4.1, 0.4, 0.96, 2, false, true);
        assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(gcdPlusAim, cfg));
    }

    @Test
    void brandWhitelistAllowsHonestClientsAndFlagsCustomStrings() {
        assertTrue(ClientFeatures.isKnownBrand("vanilla"));
        assertTrue(ClientFeatures.isKnownBrand("fabric"));
        assertTrue(ClientFeatures.isKnownBrand("lunarclient:v2.18"));
        assertTrue(ClientFeatures.isKnownBrand("horizon"));
        assertTrue(ClientFeatures.isKnownBrand("unknown"));
        assertFalse(ClientFeatures.isKnownBrand("custom-loader-x"));
        assertFalse(ClientFeatures.isKnownBrand("хер тебе а не мой загрузчик"));
    }

    @Test
    void scaffoldIncludedInAlwaysMitigateDefault() {
        assertTrue(ACConfig.ALWAYS_MITIGATE_DEFAULT.contains("scaffold"));
    }

    private static CaseFile.SignalEntry sig(long at, Signal.Kind kind, String detail) {
        CaseFile.SignalEntry e = new CaseFile.SignalEntry();
        e.at = at;
        e.kind = kind.name();
        e.detail = detail;
        return e;
    }
}
