package dev.bastionac.argus;

import dev.bastionac.argus.features.CombatFeatures;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;

import static dev.bastionac.argus.DecemberReplayTest.*;
import static dev.bastionac.telemetry.TelemetryFormat.ENV_SPRINTING;
import static org.junit.jupiter.api.Assertions.*;

class ContextScoringTest {
    private static double maxContribution(FeatureSet fs, String key) {
        var cal = new Calibration();
        cal.weights.put(key, Calibration.MAX_WEIGHT);
        return Scorer.score(fs, null, "test", cal, 0).evidenceByKey().getOrDefault(key, 0.0) * cal.weight(key);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void unverifiedReachNeedsIndependentEvidence(boolean arena) throws IOException {
        var w = writer();
        var st = new SessionWriter.State();
        st.world = arena ? 3 : 0;
        st.gameMode = arena ? 2 : 0;
        w.state(START, st);
        for (int i = 1; i <= 48; i++) {
            var a = new SessionWriter.Attack();
            a.flags = SessionWriter.Attack.F_PLAYER;
            a.distance = 4.1f;
            a.aimError = 12;
            a.ping = 45;
            a.targetId = 1;
            long t = START + i * 300L;
            if (arena && i <= 10) {
                w.target(t - 150, 1, 0, 0, 4.4f, .3f, 1.8f);
                w.target(t, 1, 0, 0, 4.4f, .3f, 1.8f);
            }
            w.attack(t, a);
        }
        var fs = new FeatureSet();
        CombatFeatures.analyze(TelemetryReader.readRaw(w.drain()), fs);
        var merged = new FeatureSet();
        merged.merge(fs);
        double unverified = maxContribution(merged, "cmb.reach");
        assertTrue(unverified > 0 && unverified <= 3.4);
        merged.rate("cmb.reach_over", 30, 30);
        assertTrue(maxContribution(merged, "cmb.reach") > 3.4);
    }

    @ParameterizedTest @ValueSource(strings = {"rtt", "stall", "timely"})
    void onlyTimelyAirTurnClustersCanBeAmplified(String mode) throws IOException {
        var w = writer();
        double x = 0, z = 0;
        for (int i = 0; i < 205; i++) {
            long t = START + 50L * i;
            if (mode.equals("stall") && i >= 80 && i < 120) t = START + 5999;
            if (i == 80 && mode.equals("rtt")) w.pong(t, 1028);
            if (i >= 85 && i < 103 && i % 2 == 1) z += .15;
            else x += .15;
            w.move(t, true, x, 75, z, false, 0, 0, false, false);
            w.tickEnd(t);
        }
        var fs = movement(w);
        assertEquals(18, fs.acc("move.air_turn").momentTotal);
        double contribution = maxContribution(fs, "move.air_turn");
        assertTrue(contribution > 0);
        if (mode.equals("timely")) assertTrue(contribution > 1.2);
        else assertTrue(contribution <= 1.2);
    }

    @Test void visibleBridgeWithUnknownFrictionStaysCleanAndHiddenFacesStillRegister() throws IOException {
        for (int spacing = 3; spacing <= 8; spacing++) {
            var visible = bridge("visible", spacing, 40, 5);
            assertTrue(Scorer.score(visible, null, "bridge", null, 0).evidenceByKey().isEmpty());
            assertTrue(maxContribution(bridge("hidden", spacing, 40, 5), BRIDGE) > 3.4);
        }
    }

    @ParameterizedTest @ValueSource(floats = {.1f, .13f})
    void arenaSprintStillChecksThePhysicalLimit(float speed) throws IOException {
        for (boolean sprinting : new boolean[]{true, false}) {
            var w = writer();
            var state = new SessionWriter.State();
            state.world = 3;
            state.speedAttr = speed;
            w.state(START, state);
            w.env(START, FLOOR | (sprinting ? ENV_SPRINTING : 0));
            w.speed(START, speed);
            // 0.34 exceeds a normal sprint but fits a doubly applied bonus.
            double step = sprinting || speed > .1f ? .34 : .27;
            for (int i = 0; i < 600; i++) {
                long t = START + 50L * i;
                w.move(t, true, 0, 64, step * i, false, 0, 0, true, false);
                w.tickEnd(t + 1);
            }
            assertTrue(maxContribution(movement(w), "move.ground_gain") > 3.4);
        }
    }

    @ParameterizedTest @ValueSource(ints = {1, 3, 4, 7})
    void shortSessionNeedsRepeatedUnexplainedTeleports(int events) throws IOException {
        for (boolean acknowledged : new boolean[]{false, true}) {
            var w = writer();
            double x = 0;
            for (int i = 0; i <= 3200; i++) {
                long t = START + 50L * i;
                if (i > 0 && i % 400 == 0 && i / 400 <= events) {
                    x += 5;
                    if (acknowledged) {
                        w.teleportSent(t - 20, i, x, 64, 0, 0);
                        w.teleportConfirm(t - 1, i, true);
                    }
                }
                w.move(t, true, x, 64, 0, false, 0, 0, true, false);
                w.tickEnd(t + 1);
            }
            var fs = movement(w);
            assertEquals(acknowledged ? 0 : events, fs.acc("move.teleport").momentTotal);
            var result = Scorer.score(fs, null, "short", null, 0);
            assertEquals(!acknowledged && events >= 4, result.evidenceByKey().containsKey("move.teleport"));
        }
    }
}
