package dev.bastionac.argus;

import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.argus.features.MovementFeatures;
import dev.bastionac.config.ACConfig;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

/** Tests for Incident #5L fixes: fast wall_climb, burst window, high_jump, ACT_KICK, ping_gap FP guard. */
class IncidentFixes0812Test {

    private static final MovementFeatures.BlockInfo STONE = raw -> 0.6f;

    @Test
    void fastWallClimbAbove043IsDetected() throws Exception {
        SessionWriter w = new SessionWriter("u", "fastspider", 1_000_000, "f", 1L << 30);
        w.header("{\"uuid\":\"u\",\"name\":\"fastspider\",\"start\":1000000}");
        long t = 1_000_000;
        w.env(t, ENV_SUPPORT);
        w.speed(t, 0.1f);
        for (int i = 0; i < 40; i++) {
            t += 50;
            w.move(t, true, 0, 64, 0, true, 0, 0, true, false);
            w.tickEnd(t + 1);
        }
        // Fast spider: dy=0.75 per tick (4 ticks = +3.0 blocks, well above old 0.43 ceiling)
        w.move(t + 10, true, 0, 64, 0, true, 0, 0, false, true);
        w.tickEnd(t + 11);
        double y = 64.0;
        for (int i = 1; i <= 4; i++) {
            t += 50;
            y += 0.75;
            w.move(t, true, 0, y, 0, true, 0, 0, false, true);
            w.tickEnd(t + 1);
        }
        t += 50;
        w.move(t, true, 0, y, 0, true, 0, 0, true, false);
        w.tickEnd(t + 1);

        SessionData s = TelemetryReader.readRaw(w.drain());
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(s, fs, STONE);
        assertTrue(fs.raw().get("move.wall_climb").num >= 4, "fast spider dy=0.75 must be caught");
    }

    @Test
    void briefGroundSpoofBurstInLongHonestSessionIsNotDiluted() throws Exception {
        SessionWriter w = new SessionWriter("u", "burst", 1_000_000, "f", 1L << 30);
        w.header("{\"uuid\":\"u\",\"name\":\"burst\",\"start\":1000000}");
        long t = 1_000_000;
        w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
        w.speed(t, 0.1f);
        // 3000 honest ticks (~2.5 minutes)
        for (int i = 0; i < 3000; i++) {
            t += 50;
            w.move(t, true, (i % 10) * 0.1, 64, 0, true, 0, 0, true, false);
            w.tickEnd(t + 1);
        }
        // 28 ticks of AntiHunger (onGround=false while standing flat)
        for (int i = 0; i < 28; i++) {
            t += 50;
            w.move(t, true, 0, 64, 0, true, 0, 0, false, false);
            w.tickEnd(t + 1);
        }
        SessionData s = TelemetryReader.readRaw(w.drain());
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(s, fs, STONE);
        FeatureSet.Value v = fs.value(Features.ALL.get("move.ground_spoof"));
        assertNotNull(v);
        assertTrue(v.value() > 0.10, "burst window should prevent dilution below 10%, got " + v.value());
    }

    @Test
    void highJumpFromGroundIsDetectedWhileVanillaJumpIsNot() throws Exception {
        SessionWriter w = new SessionWriter("u", "highjump", 1_000_000, "f", 1L << 30);
        w.header("{\"uuid\":\"u\",\"name\":\"highjump\",\"start\":1000000}");
        long t = 1_000_000;
        w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
        w.speed(t, 0.1f);
        for (int i = 0; i < 20; i++) {
            t += 50;
            w.move(t, true, 0, 64, 0, true, 0, 0, true, false);
            w.tickEnd(t + 1);
        }
        // Vanilla jump (0.42)
        t += 50;
        w.move(t, true, 0, 64.42, 0, true, 0, 0, false, false);
        w.tickEnd(t + 1);
        t += 50;
        w.move(t, true, 0, 64.0, 0, true, 0, 0, true, false);
        w.tickEnd(t + 1);
        // HighJump (1.80)
        t += 50;
        w.move(t, true, 0, 65.80, 0, true, 0, 0, false, false);
        w.tickEnd(t + 1);

        SessionData s = TelemetryReader.readRaw(w.drain());
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(s, fs, STONE);
        assertEquals(1.0, fs.raw().get("move.high_jump").num, 1e-9);
    }

    @Test
    void actKickBoostsTelemetrySignalEvidence() {
        double withoutKick = Analysis.telemetryFlagEvidence(Map.of("spider", 3), 0);
        double withKick = Analysis.telemetryFlagEvidence(Map.of("spider", 3), 1);
        assertEquals(0.0, withoutKick, 1e-9);
        assertTrue(withKick >= 1.5, "ACT_KICK should contribute strong signal evidence, got " + withKick);
    }

    @Test
    void isolatedPingGapWithoutSignalsIsNotSuspect() {
        Scorer.Row pingRow = new Scorer.Row(Features.ALL.get("pkt.ping_gap"), 1700, 6, 0, 25, 68, 2.0, "test");
        Scorer.Result res = new Scorer.Result(List.of(pingRow), Map.of(), 2.0, 0.0, 0.881, 1, false, true);
        assertTrue(Argus.onlyWeakPingGapSuspect(res));
        ACConfig.ArgusCfg cfg = new ACConfig.ArgusCfg();
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(res, cfg));
    }
}
