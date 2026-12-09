package dev.bastionac.checks;

import dev.bastionac.argus.features.ElytraFeatures;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.argus.features.MovementFeatures;
import dev.bastionac.config.ACConfig;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static dev.bastionac.telemetry.TelemetryFormat.ENV_FIREWORK;
import static dev.bastionac.telemetry.TelemetryFormat.ENV_GLIDING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ElytraChecksTest {

    @Test
    void legitGlidingMatches1To1VanillaSimulation() {
        double vx = 0.7, vy = 0.05, vz = 0.3;
        for (int t = 0; t < 100; t++) {
            float yaw = 30.0f + (float) Math.sin(t * 0.1) * 15.0f;
            float pitch = t < 30 ? 5.0f : (t < 65 ? 35.0f : -30.0f);
            double[] next = ElytraChecks.calcGlidingVelocity(vx, vy, vz, yaw, pitch, 0.08);
            double err = ElytraChecks.glideResidual(vx, vy, vz, next[0], next[1], next[2],
                    yaw, pitch, yaw, pitch, 0.08);
            assertTrue(err < 1e-6, "tick " + t + " residual must be ~0, was " + err);
            assertFalse(ElytraChecks.isEnergyAnomaly(Math.hypot(vx, vz), Math.hypot(next[0], next[2]), next[1]),
                    "legit glide/pitch40 must not trip energy anomaly at tick " + t);
            vx = next[0];
            vy = next[1];
            vz = next[2];
        }
    }

    @Test
    void legitFireworkFlightMatchesEitherTickOrder() {
        double vx = 0.5, vy = 0.0, vz = 0.0;
        for (int t = 0; t < 30; t++) {
            float yaw = -45.0f;
            float pitch = -15.0f;
            double[] next;
            if (t % 2 == 0) {
                double[] b = ElytraChecks.applyFireworkBoost(vx, vy, vz, yaw, pitch);
                next = ElytraChecks.calcGlidingVelocity(b[0], b[1], b[2], yaw, pitch, 0.08);
            } else {
                double[] g = ElytraChecks.calcGlidingVelocity(vx, vy, vz, yaw, pitch, 0.08);
                next = ElytraChecks.applyFireworkBoost(g[0], g[1], g[2], yaw, pitch);
            }
            double err = ElytraChecks.fireworkResidual(vx, vy, vz, next[0], next[1], next[2],
                    yaw, pitch, yaw, pitch, 0.08);
            assertTrue(err < 1e-6, "firework tick " + t + " residual must be ~0, was " + err);
            vx = next[0];
            vy = next[1];
            vz = next[2];
        }
    }

    @Test
    void controlHoverAndBoostCheatsExceedThresholds() {
        // Control/Hover holds (1.2, 0, 0) flat without fireworks: single tick differs
        // by ~0.02,
        // and compounding against shadow vanilla trajectory rapidly exceeds 0.08 within
        // ticks.
        double sx = 1.2, sy = 0.0, sz = 0.0;
        double errAtTick8 = 0.0;
        for (int t = 1; t <= 8; t++) {
            errAtTick8 = ElytraChecks.glideResidual(sx, sy, sz, 1.2, 0.0, 0.0,
                    -90.0f, 0.0f, -90.0f, 0.0f, 0.08);
            double[] next = ElytraChecks.calcGlidingVelocity(sx, sy, sz, -90.0f, 0.0f, 0.08);
            sx = next[0];
            sy = next[1];
            sz = next[2];
        }
        assertTrue(errAtTick8 > 0.08, "Control/Hover without firework must violate shadow ElytraB, got " + errAtTick8);
        assertTrue(ElytraChecks.isEnergyAnomaly(1.2, 1.2, 0.0), "Control/Hover must fail energy rule");

        double errBoost = ElytraChecks.fireworkResidual(1.6, 0.0, 0.0, 3.5, 0.2, 0.0,
                -90.0f, 0.0f, -90.0f, 0.0f, 0.08);
        assertTrue(errBoost > 0.16, "ElytraSpeed 3.5 b/t with rocket must fail ElytraB, got " + errBoost);
    }

    @Test
    void argusElytraFeaturesSeparateLegitFromCheat() throws Exception {
        // Legit session with firework boost + unboosted glide
        SessionWriter legit = new SessionWriter("u-legit", "LegitGlider", 10_000, "legit", 1L << 30);
        legit.header("{\"uuid\":\"u-legit\",\"name\":\"LegitGlider\",\"start\":10000}");
        double x = 0, y = 120, z = 0, vx = 0.5, vy = 0.0, vz = 0.0;
        long ts = 10_000;
        legit.env(ts, ENV_GLIDING);
        for (int t = 0; t < 70; t++) {
            ts += 50;
            if (t == 15) {
                legit.firework(ts, 25);
                legit.env(ts, ENV_GLIDING | ENV_FIREWORK);
            }
            if (t == 45) {
                legit.env(ts, ENV_GLIDING);
            }
            float yaw = -90.0f, pitch = t < 45 ? -10.0f : 15.0f;
            double[] step;
            if (t >= 15 && t < 40) {
                double[] b = ElytraChecks.applyFireworkBoost(vx, vy, vz, yaw, pitch);
                step = ElytraChecks.calcGlidingVelocity(b[0], b[1], b[2], yaw, pitch, 0.08);
            } else {
                step = ElytraChecks.calcGlidingVelocity(vx, vy, vz, yaw, pitch, 0.08);
            }
            vx = step[0];
            vy = step[1];
            vz = step[2];
            x += vx;
            y += vy;
            z += vz;
            legit.move(ts, true, x, y, z, t == 0 || t == 45, yaw, pitch, false, false);
        }
        SessionData legitData = TelemetryReader.readRaw(legit.drain());
        FeatureSet legitFs = new FeatureSet();
        ElytraFeatures.analyze(legitData, legitFs);
        assertEquals(0.0, legitFs.value(Features.ALL.get("elytra.pred_offset")).value(), 1e-9);
        assertEquals(0.0, legitFs.value(Features.ALL.get("elytra.energy_gain")).value(), 1e-9);

        // Cheat session: rocketless Control/Hover at constant 1.4 bl/t
        SessionWriter cheat = new SessionWriter("u-cheat", "CheatGlider", 20_000, "cheat", 1L << 30);
        cheat.header("{\"uuid\":\"u-cheat\",\"name\":\"CheatGlider\",\"start\":20000}");
        ts = 20_000;
        x = 0;
        y = 120;
        z = 0;
        cheat.env(ts, ENV_GLIDING);
        for (int t = 0; t < 70; t++) {
            ts += 50;
            x += 1.4;
            cheat.move(ts, true, x, y, z, t == 0, -90.0f, 0.0f, false, false);
        }
        SessionData cheatData = TelemetryReader.readRaw(cheat.drain());
        FeatureSet cheatFs = new FeatureSet();
        ElytraFeatures.analyze(cheatData, cheatFs);
        double cheatOffset = cheatFs.value(Features.ALL.get("elytra.pred_offset")).value();
        double cheatEnergy = cheatFs.value(Features.ALL.get("elytra.energy_gain")).value();
        assertTrue(cheatOffset > 0.8, "cheat pred_offset should be high, was " + cheatOffset);
        assertTrue(cheatEnergy > 0.7, "cheat energy_gain should be high, was " + cheatEnergy);
    }

    @Test
    void configV19AddsAlertOnlyElytraCheck(@TempDir Path dir) throws Exception {
        ACConfig defaults = ACConfig.defaults();
        ACConfig.CheckCfg e = defaults.check("elytra");
        assertTrue(e.enabled);
        assertEquals(4.0, e.alertVl, 1e-9);
        assertEquals(-1.0, e.mitigateVl, 1e-9);
        assertEquals(-1.0, e.kickVl, 1e-9);
        assertTrue(defaults.punishment.banExcludedChecks.contains("elytra"));
        assertFalse(defaults.proactive.alwaysMitigate.contains("elytra"));

        Path file = dir.resolve("config.json");
        Files.writeString(file, "{\"general\":{\"configVersion\":18}}", StandardCharsets.UTF_8);
        ACConfig migrated = ACConfig.loadOrCreate(file, w -> {
        });
        assertTrue(migrated.punishment.banExcludedChecks.contains("elytra"));
        assertEquals(-1.0, migrated.check("elytra").mitigateVl, 1e-9);
        assertEquals(-1.0, migrated.check("elytra").kickVl, 1e-9);
    }

    @Test
    void energyAnomalyAllowsVanillaUpwardDeceleration() {
        assertFalse(ElytraChecks.isEnergyAnomaly(0.20, 0.20, 0.85, 0.10),
                "vanilla upward deceleration under gravity must not flag ElytraC");
        assertFalse(ElytraChecks.isEnergyAnomaly(0.20, 0.197, 0.10, -0.01),
                "vanilla apex after decelerating upward must not flag ElytraC");
        assertTrue(ElytraChecks.isEnergyAnomaly(1.2, 1.2, 0.0, 0.0),
                "flat Control/Hover must still flag ElytraC");
        assertTrue(ElytraChecks.isEnergyAnomaly(0.5, 0.5, 0.30, 0.30),
                "constant climb without losing vertical velocity must still flag ElytraC");
    }

    @Test
    void desyncedVanillaElytraGlideIsExcludedByMovementFeatures() throws Exception {
        SessionWriter w = new SessionWriter("u-desync", "DesyncGlider", 30_000, "desync", 1L << 30);
        w.header("{\"uuid\":\"u-desync\",\"name\":\"DesyncGlider\",\"start\":30000}");
        long ts = 30_000;
        double x = 0.0, y = 64.0, z = 0.0;
        double vx = 0.0, vy = 0.0, vz = 0.52;
        float yaw = 0.0f, pitch = 5.0f;
        w.env(ts, ENV_GLIDING);
        w.move(ts, true, x, y, z, true, yaw, pitch, false, false);
        for (int t = 1; t <= 16; t++) {
            ts += 50;
            if (t == 2) {
                w.env(ts, 0); // server lost gliding state while client still runs vanilla elytra glide
            }
            if (t == 1) {
                vy = 0.39;
                vx = 0.0;
                vz = 0.52;
            } else {
                double[] next = ElytraChecks.calcGlidingVelocity(vx, vy, vz, yaw, pitch, 0.08);
                vx = next[0];
                vy = next[1];
                vz = next[2];
            }
            x += vx;
            y += vy;
            z += vz;
            w.move(ts, true, x, y, z, false, yaw, pitch, false, false);
        }
        SessionData data = TelemetryReader.readRaw(w.drain());
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(data, fs, raw -> 0.6f);
        FeatureSet.Value rise = fs.value(Features.ALL.get("move.rise"));
        FeatureSet.Value gain = fs.value(Features.ALL.get("move.air_gain"));
        assertTrue(rise == null || rise.value() == 0.0, "desynced vanilla elytra rise must stay 0, was " + rise);
        assertTrue(gain == null || gain.value() == 0.0, "desynced vanilla elytra air_gain must stay 0, was " + gain);
    }

    @Test
    void stallCooldownScalesWithPacketGap() {
        assertEquals(6, ElytraChecks.stallCooldownForGap(4));
        assertEquals(12, ElytraChecks.stallCooldownForGap(10));
        assertEquals(25, ElytraChecks.stallCooldownForGap(40));
    }
}
