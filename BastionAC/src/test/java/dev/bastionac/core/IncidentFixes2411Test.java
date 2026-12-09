package dev.bastionac.core;

import dev.bastionac.argus.Argus;
import dev.bastionac.argus.CaseFile;
import dev.bastionac.argus.Signal;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.MovementFeatures;
import dev.bastionac.checks.MovementChecks;
import dev.bastionac.config.ACConfig;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.TelemetryFormat;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class IncidentFixes2411Test {

    private record FakePlayer(UUID uuid, String name) implements AttackChainDetector.ServerPlayerEntityLike {}

    private static void addSig(CaseFile c, long at, Signal.Kind kind, String detail) {
        CaseFile.SignalEntry e = new CaseFile.SignalEntry();
        e.at = at;
        e.kind = kind.name();
        e.detail = detail;
        c.signals.add(e);
        c.signalCounts.merge(kind.name(), 1, Integer::sum);
        c.lastSignalAt = at;
    }

    @Test
    void argusAnalysisWindowPreservesFinalPassAndXrayProbe() throws Exception {
        ACConfig.ArgusCfg cfg = new ACConfig.ArgusCfg();
        cfg.windowMinutes = 60;

        CaseFile xrayCase = new CaseFile();
        xrayCase.openedAt = 1_000_000L;
        addSig(xrayCase, 1_000_000L, Signal.Kind.XRAY_PROBE, "drop");
        xrayCase.lastSignalAt = 1_500_000L;

        long nowAfterMining = 1_500_000L + 20 * 60_000L;
        Method m = Argus.class.getDeclaredMethod("analysisWindow",
                CaseFile.class, long.class, ACConfig.ArgusCfg.class, boolean.class, int.class);
        m.setAccessible(true);

        long[] xrayWin = (long[]) m.invoke(null, xrayCase, nowAfterMining, cfg, true, 10);
        assertTrue(xrayWin[0] <= 1_000_000L, "X-ray case must keep full window start, got " + xrayWin[0]);

        CaseFile alertCase = new CaseFile();
        alertCase.openedAt = 1_000_000L;
        addSig(alertCase, 1_200_000L, Signal.Kind.ALERT, "fly");

        long[] livePro = (long[]) m.invoke(null, alertCase, 2_500_000L, cfg, true, 10);
        assertTrue(livePro[0] <= alertCase.lastSignalAt - 60_000L,
                "Proactive live window must still cover lastSignalAt");

        alertCase.finalPass = true;
        long[] finalWin = (long[]) m.invoke(null, alertCase, 2_500_000L, cfg, true, 10);
        assertTrue(finalWin[0] <= 1_000_000L, "Final pass must use full window, not 10m tail");
    }

    @Test
    void toggleSprintSidewaysWalkDoesNotTriggerSprintNoForwardWhileOmniSprintDoes() {
        int n = 10;
        long t0 = 1_700_000_000_000L;
        SessionData s = new SessionData();
        s.hasInput = true;
        s.protocol = 774;
        for (int i = 0; i < n; i++) {
            s.moveT.add(t0 + i * 50L);
            s.moveFlags.add(TelemetryFormat.MV_POS | TelemetryFormat.MV_GROUND);
            s.moveX.add(i * 0.215);
            s.moveY.add(64.0);
            s.moveZ.add(0.0);
            s.moveYaw.add(0f);
            s.movePitch.add(0f);
            s.moveInput.add(TelemetryFormat.IN_LEFT | TelemetryFormat.IN_SPRINT);
            s.moveEnv.add(0); // NOT server-sprinting (Toggle Sprint walk)
            s.moveGround.add(-1);
            s.moveSpeed.add(0.10f);
            s.moveTick.add(i);
            s.moveServerTick.add(i);
        }
        s.firstT = t0;
        s.lastT = t0 + (n - 1) * 50L;

        FeatureSet fToggle = new FeatureSet();
        MovementFeatures.analyze(s, fToggle, null);
        var accToggle = fToggle.raw().get("move.sprint_noforward");
        double rateToggle = (accToggle == null || accToggle.den <= 0) ? 0.0 : accToggle.num / accToggle.den;
        assertEquals(0.0, rateToggle, 1e-6);

        SessionData sOmni = new SessionData();
        sOmni.hasInput = true;
        sOmni.protocol = 774;
        for (int i = 0; i < n; i++) {
            sOmni.moveT.add(t0 + i * 50L);
            sOmni.moveFlags.add(TelemetryFormat.MV_POS | TelemetryFormat.MV_GROUND);
            sOmni.moveX.add(i * 0.285);
            sOmni.moveY.add(64.0);
            sOmni.moveZ.add(0.0);
            sOmni.moveYaw.add(0f);
            sOmni.movePitch.add(0f);
            sOmni.moveInput.add(TelemetryFormat.IN_LEFT | TelemetryFormat.IN_SPRINT);
            sOmni.moveEnv.add(TelemetryFormat.ENV_SPRINTING);
            sOmni.moveGround.add(-1);
            sOmni.moveSpeed.add(0.13f);
            sOmni.moveTick.add(i);
            sOmni.moveServerTick.add(i);
        }
        sOmni.firstT = t0;
        sOmni.lastT = t0 + (n - 1) * 50L;

        FeatureSet fOmni = new FeatureSet();
        MovementFeatures.analyze(sOmni, fOmni, null);
        var accOmni = fOmni.raw().get("move.sprint_noforward");
        assertNotNull(accOmni);
        assertTrue(accOmni.den > 0 && accOmni.num / accOmni.den > 0.5,
                "OmniSprint with ENV_SPRINTING must still be detected");
    }

    @Test
    void weightedProbeRecordsSingleChainEventWithFullPoints() {
        AttackChainDetector.forgetAllForTests();
        UUID id = UUID.randomUUID();
        FakePlayer p = new FakePlayer(id, "MinerTest");
        AttackChainDetector.probe(p, "xray", "purity-drop", 5);

        AttackChainDetector.Chain ch = AttackChainDetector.chainOf(id);
        assertNotNull(ch);
        assertEquals(1, ch.events.size());
        assertEquals(5, ch.events.peekLast().points());
    }

    @Test
    void authFrozenSkipsTimerArrivalAccumulation() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "LimboUser");
        d.authFrozen = true;
        long base = 1_700_000_000_000L;
        for (int i = 0; i < 40; i++) {
            MovementChecks.timerArrival(null, d, base + i * 5L, true);
        }
        assertEquals(0.0, d.timer.balance(), 1e-9);
    }
}
