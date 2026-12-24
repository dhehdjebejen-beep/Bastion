package dev.bastionac.argus;

import dev.bastionac.argus.features.CombatFeatures;
import dev.bastionac.argus.features.ElytraFeatures;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.argus.features.MovementFeatures;
import dev.bastionac.argus.features.PacketFeatures;
import dev.bastionac.argus.features.VehicleFeatures;
import dev.bastionac.config.ACConfig;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests covering sustained AntiHunger + vertical BigMove (Case #5C pattern),
 * multi-check signal aggregation, vertical teleport detection, ground-spoof
 * exemptions on honest terrain/vehicles/lag, custom world movement, and weak GCD.
 */
class Case5CAndEdgeCasesTest {

    private static final long START = 1_700_000_000_000L;
    private static final MovementFeatures.BlockInfo STONE_FLOOR = raw -> 0.6f;

    private static SessionWriter newWriter(String uuid, String name, int world) {
        SessionWriter w = new SessionWriter(uuid, name, START, "test", 1L << 40);
        w.header("{\"uuid\":\"" + uuid + "\",\"name\":\"" + name + "\",\"start\":" + START + "}");
        w.client(START, "fabric", 774, "ru_ru", 12, 1, 127, 0, List.of());
        w.life(START, LIFE_WORLD, world, 0, 64, 0);
        w.env(START, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
        w.ground(START, 1);
        w.speed(START, 0.1f);
        return w;
    }

    private static SessionWriter.State stateAt(double x, double y, double z, int ping, int mspt, int flags, int world) {
        SessionWriter.State st = new SessionWriter.State();
        st.msptAvg = mspt;
        st.lastTickMs = mspt;
        st.ping = ping;
        st.x = x;
        st.y = y;
        st.z = z;
        st.health = 20f;
        st.food = 20;
        st.speedAttr = 0.1f;
        st.gravity = 0.08f;
        st.jumpStrength = 0.42f;
        st.stepHeight = 0.6f;
        st.world = world;
        st.flags = flags | ST_CHUNK_LOADED;
        return st;
    }

    private static void emitPeriodicState(SessionWriter w, long t, long nextTickMs,
                                          double x, double y, double z, int ping, int mspt, int flags, int world) {
        SessionWriter.State st = stateAt(x, y, z, ping, mspt, flags, world);
        st.serverTick = nextTickMs / 50;
        w.state(t, st);
    }

    private static Path writeGzip(Path dir, String fileName, byte[] raw) throws Exception {
        Path p = dir.resolve(fileName);
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(p))) {
            out.write(raw);
        }
        return p;
    }

    private static Analysis.Output runAnalysis(Path file, String uuid, String name, CaseFile c) {
        Analysis.Input in = new Analysis.Input();
        in.uuid = uuid;
        in.name = name;
        in.file = file;
        in.signalEvidence = c == null ? 0 : Argus.signalEvidence(c);
        return Analysis.run(in, new Baselines(), new Calibration());
    }

    private static Scorer.Result scoreDirect(SessionData s, Calibration cal, double sig) {
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(s, fs, STONE_FLOOR);
        VehicleFeatures.analyze(s, fs, new VehicleFeatures.Context() {
            @Override
            public String vehicle(int storedType) {
                return storedType == 1 ? "oak_boat" : "";
            }

            @Override
            public VehicleFeatures.Surface surface(int rawState) {
                return new VehicleFeatures.Surface(VehicleFeatures.SurfaceKind.LIQUID, 0.98);
            }
        });
        ElytraFeatures.analyze(s, fs);
        PacketFeatures.analyze(s, fs);
        CombatFeatures.analyze(s, fs);
        return Scorer.score(fs, new Baselines(), s.uuid, cal, sig);
    }

    @Test
    void case5cAntiHungerAndVerticalBigmoveIsGuilty(@TempDir Path dir) throws Exception {
        String uuid = UUID.randomUUID().toString();
        SessionWriter w = newWriter(uuid, "Case5CPlayer", 0);
        long t = START;
        double x = 10.5, y = 64.0, z = 10.5;
        int ping = 15;

        // Phase 1: ~2.6 minutes of normal honest walking and pauses at low ping.
        for (int i = 0; i < 3120; i++) {
            t += 50;
            if (i < 1600) {
                w.input(t, IN_FORWARD);
                z += 0.21;
                w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
                w.move(t, true, x, y, z, false, 0f, 0f, true, false);
            } else if (i % 20 == 0) {
                w.input(t, 0);
                w.move(t, false, x, y, z, false, 0f, 0f, true, false);
            }
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, x, y, z, ping, 16, ST_ON_GROUND, 0);
            if (i % 40 == 0) w.pong(t, ping);
        }

        // Phase 2: 72 seconds of stationary heartbeat packets claiming onGround=false on solid ground (AntiHunger).
        w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
        w.input(t, 0);
        for (int sec = 0; sec < 72; sec++) {
            for (int tick = 0; tick < 20; tick++) {
                t += 50;
                if (tick == 0) {
                    w.move(t, true, x, y, z, false, 0f, 0f, false, false);
                    emitPeriodicState(w, t, t - START, x, y, z, ping, 16, 0, 0);
                }
                if (tick == 10 && sec % 2 == 0) w.pong(t, ping);
                w.tickEnd(t + 1);
            }
            if (sec == 29 || sec == 49 || sec == 69) {
                w.flag(t, "groundspoof", 0.5 + (sec == 29 ? 0 : sec == 49 ? 0.5 : 1.0),
                        "onGround=false on solid floor — AntiHunger");
            }
        }

        // Phase 3: 4 impossible vertical drops dy=-100.0 in consecutive ticks with g=1 (BigMove).
        for (int b = 1; b <= 4; b++) {
            t += 50;
            y -= 100.0;
            w.env(t, 0);
            w.move(t, true, x, y, z, false, 0f, 0f, true, false);
            w.tickEnd(t + 1);
            w.flag(t, "bigmove", 5.0 * b, "100.0 blocks in packet (vert -100.0)");
        }

        CaseFile c = new CaseFile();
        c.id = "5C";
        c.uuid = uuid;
        c.name = "Case5CPlayer";
        c.addSignal(new Signal(t, UUID.fromString(uuid), c.name, Signal.Kind.ALERT,
                "bigmove VL 5.0: 100.0 blocks/packet (vert -100.0)"));

        Path session = writeGzip(dir, uuid + "__Case5CPlayer__20261205-181654.btl.gz", w.drain());
        Analysis.Output out = runAnalysis(session, uuid, "Case5CPlayer", c);

        assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(out.result, new ACConfig.ArgusCfg()),
                "Case #5C pattern must convict: score=" + out.result.score());
        assertTrue(out.result.hardHit(), "vertical jump must be a hard hit");
        assertTrue(out.result.strong() >= 2, "both vertical teleport and ground spoof must contribute strongly");
        assertTrue(out.result.score() >= 0.99, "score=" + out.result.score());
        assertTrue(out.result.signalEvidence() > 1.0,
                "multi-check flags {groundspoof=3, bigmove=4} must not collapse to 0.25: " + out.result.signalEvidence());
        assertTrue(out.features.value(Features.spec("move.vert_teleport")).value() > 10.0);
        assertTrue(out.features.value(Features.spec("move.ground_spoof")).value() > 0.20);
        assertTrue(Argus.solidGround(out.result, c, new ACConfig.ArgusCfg()));
    }

    @Test
    void verticalTeleportUpAndDownDetectedWithoutTouchOnHorizontalTeleport() throws Exception {
        String uuid = UUID.randomUUID().toString();
        SessionWriter w = newWriter(uuid, "VertTp", 0);
        long t = START;
        double y = 64.0;
        for (int i = 0; i < 800; i++) {
            t += 50;
            w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
            w.move(t, true, 0, y, 0, false, 0f, 0f, true, false);
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, 0, y, 0, 20, 15, ST_ON_GROUND, 0);
        }
        // Upward vclip +12 blocks, then downward vclip -80 blocks.
        t += 50;
        y += 12.0;
        w.env(t, 0);
        w.move(t, true, 0, y, 0, false, 0f, 0f, false, false);
        w.tickEnd(t + 1);

        t += 50;
        y -= 80.0;
        w.move(t, true, 0, y, 0, false, 0f, 0f, false, false);
        w.tickEnd(t + 1);

        SessionData sd = TelemetryReader.readRaw(w.drain());
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(sd, fs, STONE_FLOOR);

        assertEquals(0, fs.acc("move.teleport").momentTotal, "purely vertical jumps do not pollute horizontal move.teleport");
        assertEquals(2, fs.acc("move.vert_teleport").momentTotal);
        Scorer.Result r = scoreDirect(sd, new Calibration(), 0);
        assertTrue(r.hardHit());
        assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(r, new ACConfig.ArgusCfg()));
    }

    @Test
    void airNoFallGroundSpoofCaughtAtLowPingAndExemptsLegitFall() throws Exception {
        String uuid = UUID.randomUUID().toString();
        SessionWriter cheat = newWriter(uuid, "NoFall", 0);
        SessionWriter honest = newWriter(uuid, "HonestFall", 0);
        long t = START;
        double cy = 120.0, hy = 120.0;

        // Run > 5s on solid floor so both streams leave the login/world-change grace window.
        for (int i = 0; i < 150; i++) {
            t += 50;
            cheat.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
            honest.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
            cheat.move(t, true, 0, cy, 0, false, 0f, 0f, true, false);
            honest.move(t, true, 0, hy, 0, false, 0f, 0f, true, false);
            cheat.tickEnd(t + 1);
            honest.tickEnd(t + 1);
            if (i % 20 == 0) {
                emitPeriodicState(cheat, t, t - START, 0, cy, 0, 18, 15, ST_ON_GROUND, 0);
                emitPeriodicState(honest, t, t - START, 0, hy, 0, 18, 15, ST_ON_GROUND, 0);
            }
        }
        double vy = 0;
        for (int i = 0; i < 40; i++) {
            t += 50;
            vy = (vy - 0.08) * 0.98;
            cy += vy;
            hy += vy;
            cheat.env(t, 0);
            honest.env(t, 0);
            // Cheater spoofs onGround=true mid-air; honest player sends onGround=false.
            cheat.move(t, true, 0, cy, 0, false, 0f, 0f, true, false);
            honest.move(t, true, 0, hy, 0, false, 0f, 0f, false, false);
            cheat.tickEnd(t + 1);
            honest.tickEnd(t + 1);
        }

        FeatureSet cfs = new FeatureSet();
        MovementFeatures.analyze(TelemetryReader.readRaw(cheat.drain()), cfs, STONE_FLOOR);
        FeatureSet hfs = new FeatureSet();
        MovementFeatures.analyze(TelemetryReader.readRaw(honest.drain()), hfs, STONE_FLOOR);

        assertTrue(cfs.value(Features.spec("move.ground_spoof")).value() > 0.25,
                "mid-air onGround=true while falling must trigger ground_spoof");
        assertEquals(0.0, hfs.value(Features.spec("move.ground_spoof")).value(), 1e-9);
    }

    @Test
    void multiCheckSignalAggregationSeparatesDistinctChecksAndFlagBursts() {
        CaseFile single = new CaseFile();
        single.uuid = UUID.randomUUID().toString();
        UUID u = UUID.fromString(single.uuid);
        single.addSignal(new Signal(1_000L, u, "p", Signal.Kind.ALERT, "bigmove VL 5.0: vert -100"));
        assertEquals(0.25, Argus.signalEvidence(single), 1e-6);

        CaseFile multiAlert = new CaseFile();
        multiAlert.uuid = single.uuid;
        multiAlert.addSignal(new Signal(1_000L, u, "p", Signal.Kind.ALERT, "bigmove VL 5.0: vert -100"));
        multiAlert.addSignal(new Signal(2_000L, u, "p", Signal.Kind.ALERT, "groundspoof VL 5.0: AntiHunger"));
        multiAlert.addSignal(new Signal(3_000L, u, "p", Signal.Kind.ALERT, "fly VL 6.0: rise"));

        CaseFile sameCheck = new CaseFile();
        sameCheck.uuid = single.uuid;
        sameCheck.addSignal(new Signal(1_000L, u, "p", Signal.Kind.ALERT, "speed VL 5.0: run"));
        sameCheck.addSignal(new Signal(2_000L, u, "p", Signal.Kind.ALERT, "speed VL 6.0: run"));
        sameCheck.addSignal(new Signal(3_000L, u, "p", Signal.Kind.ALERT, "speed VL 7.0: run"));

        double multiScore = Argus.signalEvidence(multiAlert);
        double sameScore = Argus.signalEvidence(sameCheck);
        assertTrue(multiScore > sameScore + 0.5,
                "3 distinct check alerts (" + multiScore + ") must exceed 3 repeats of one check (" + sameScore + ")");
        assertTrue(multiScore > 1.2);

        double burstFlags = Analysis.telemetryFlagEvidence(Map.of("groundspoof", 3, "bigmove", 4));
        assertTrue(burstFlags > 1.2, "repeated multi-check telemetry flags must contribute: " + burstFlags);
        assertEquals(0.0, Analysis.telemetryFlagEvidence(Map.of("speed", 11)), 1e-9,
                "single-check flags alone stay 0");
        assertEquals(0.0, Analysis.telemetryFlagEvidence(Map.of("speed", 1, "timer", 1)), 1e-9,
                "isolated one-off flags stay 0");
    }

    @Test
    void slabsAndStairsAreClean() throws Exception {
        String uuid = UUID.randomUUID().toString();
        SessionWriter w = newWriter(uuid, "StairRunner", 0);
        long t = START;
        double x = 0, y = 64.0, z = 0;

        for (int i = 0; i < 800; i++) {
            t += 50;
            w.input(t, IN_FORWARD);
            z += 0.21;
            int stepPhase = i % 20;
            boolean stepUp = stepPhase == 4 || stepPhase == 8;
            boolean stepDownOff = stepPhase == 13 || stepPhase == 14;
            if (stepUp) {
                y += 0.5;
                w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
                w.move(t, true, x, y, z, false, 0f, 0f, true, false);
            } else if (stepDownOff) {
                if (stepPhase == 13) {
                    y -= 0.0784;
                    w.env(t, 0);
                    w.move(t, true, x, y, z, false, 0f, 0f, false, false);
                } else {
                    y = Math.floor(y - 0.5);
                    w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
                    w.move(t, true, x, y, z, false, 0f, 0f, true, false);
                }
            } else {
                w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
                w.move(t, true, x, y, z, false, 0f, 0f, true, false);
            }
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, x, y, z, 25, 16, ST_ON_GROUND, 0);
        }

        SessionData sd = TelemetryReader.readRaw(w.drain());
        Scorer.Result r = scoreDirect(sd, new Calibration(), 0);
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(r, new ACConfig.ArgusCfg()));
        assertTrue(r.score() < 0.1, "slabs/stairs score=" + r.score());
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(sd, fs, STONE_FLOOR);
        assertEquals(0.0, fs.value(Features.spec("move.ground_spoof")).value(), 1e-9);
        assertEquals(0.0, fs.value(Features.spec("move.vert_teleport")).value(), 1e-9);
    }

    @Test
    void slimeBounceAndBoatsAndElytraAreClean() throws Exception {
        String uuid = UUID.randomUUID().toString();
        SessionWriter w = newWriter(uuid, "TerrainTraveller", 0);
        long t = START;
        double x = 0, y = 64.0, z = 0;

        // 1) Slime bounce with rapid upward launch (+2.4/tick -> trailer).
        for (int i = 0; i < 40; i++) {
            t += 50;
            w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
            w.move(t, true, x, y, z, false, 0f, 0f, true, false);
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, x, y, z, 20, 15, ST_ON_GROUND, 0);
        }
        w.env(t + 50, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_SLIME);
        double vy = 2.4;
        for (int i = 0; i < 30; i++) {
            t += 50;
            y += vy;
            vy = (vy - 0.08) * 0.98;
            if (i == 1) w.env(t, 0);
            w.move(t, true, x, y, z, false, 0f, 0f, false, false);
            w.tickEnd(t + 1);
        }

        // 2) Boat ride on water + mount/dismount transitions.
        w.vehicle(t + 25, true, 1, 77);
        y = 64.0;
        for (int i = 0; i < 100; i++) {
            t += 50;
            z += 0.4;
            w.env(t, ENV_VEHICLE | ENV_ENTITY_SUPPORT);
            w.move(t, true, x, y, z, false, 0f, 0f, i % 5 == 0, false);
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, x, y, z, 20, 15, ST_VEHICLE, 0);
        }
        w.vehicle(t + 25, false, 1, 77);

        // 3) Elytra flight with firework boost & post-glide hop landing.
        w.firework(t + 30, 20);
        for (int i = 0; i < 120; i++) {
            t += 50;
            z += 1.65;
            y += (i < 30 ? 0.8 : -0.15);
            w.env(t, i < 100 ? ENV_GLIDING : 0);
            w.move(t, true, x, y, z, false, 0f, 0f, false, false);
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, x, y, z, 20, 15, i < 100 ? ST_GLIDING : 0, 0);
        }

        // 4) Slow dimension transfer + respawn > 5 s later at distant Y.
        w.life(t + 500, LIFE_WORLD, 1, 500, 110, 500);
        t += 6500;
        x = 500;
        y = 110;
        z = 500;
        for (int i = 0; i < 800; i++) {
            t += 50;
            w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
            w.move(t, true, x, y, z, false, 0f, 0f, true, false);
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, x, y, z, 20, 15, ST_ON_GROUND, 1);
        }

        SessionData sd = TelemetryReader.readRaw(w.drain());
        Scorer.Result r = scoreDirect(sd, new Calibration(), 0);
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(r, new ACConfig.ArgusCfg()),
                "slime/boats/elytra/respawn verdict=" + Argus.verdictOf(r, new ACConfig.ArgusCfg()) + " rows=" + r.rows());
        assertTrue(r.score() < 0.15, "score=" + r.score());
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(sd, fs, STONE_FLOOR);
        assertEquals(0, fs.acc("move.vert_teleport").momentTotal);
        assertEquals(0, fs.acc("move.ground_spoof").momentTotal);
    }

    @Test
    void lagSpikesAndHighPingAreExemptedAndClean() throws Exception {
        String uuid = UUID.randomUUID().toString();
        SessionWriter w = newWriter(uuid, "LaggyHonest", 0);
        long t = START;
        double y = 64.0, z = 0, vz = 0;

        for (int i = 0; i < 900; i++) {
            boolean spike = i >= 200 && i < 240;
            boolean msptSpike = i >= 400 && i < 460;
            if (spike && i % 20 == 0) t += 700;
            else t += 50;
            int ping = (spike || msptSpike) ? 320 : 210;
            int mspt = msptSpike ? 85 : 18;
            if (spike || msptSpike) {
                vz = 0;
                w.input(t, 0);
                // High-ping / lag spike: client stationary heartbeat with noisy ground/pong under ping > 180 ms.
                w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
                if (i % 10 == 0) w.pong(t, 340);
                w.move(t, true, 0, y, z, false, 0f, 0f, false, false);
            } else {
                w.input(t, IN_FORWARD);
                w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
                if (Math.abs(vz) < 0.003) vz = 0;
                vz += 0.1 * (0.21600002 / (0.6 * 0.6 * 0.6)) * 0.98;
                z += vz;
                vz *= 0.6 * 0.91;
                w.move(t, true, 0, y, z, false, 0f, 0f, true, false);
            }
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, 0, y, z, ping, mspt, ST_ON_GROUND, 0);
        }

        SessionData sd = TelemetryReader.readRaw(w.drain());
        Scorer.Result r = scoreDirect(sd, new Calibration(), 0);
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(r, new ACConfig.ArgusCfg()),
                "lag/high-ping verdict=" + Argus.verdictOf(r, new ACConfig.ArgusCfg())
                        + " score=" + r.score() + " rows=" + r.rows());
        FeatureSet fs = new FeatureSet();
        MovementFeatures.analyze(sd, fs, STONE_FLOOR);
        assertEquals(0, fs.acc("move.ground_spoof").momentTotal);
        assertEquals(0, fs.acc("move.vert_teleport").momentTotal);
    }

    @Test
    void case20CustomArenaAndSingleCheckAlertsStayClean(@TempDir Path dir) throws Exception {
        String uuid = UUID.randomUUID().toString();
        SessionWriter w = newWriter(uuid, "ArenaPlayer", 3);
        long t = START;
        double x = 0, y = 64.0, z = 0;

        // Custom world=3 arena movement (no keys -> speed abilities) with 11 single-check speed flags.
        for (int i = 0; i < 6000; i++) {
            t += 50;
            w.input(t, 0);
            w.env(t, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE | ENV_SPRINTING);
            z += 0.27;
            w.move(t, true, x, y, z, false, 0f, 0f, true, false);
            w.tickEnd(t + 1);
            if (i % 20 == 0) emitPeriodicState(w, t, t - START, x, y, z, 22, 16, ST_ON_GROUND, 3);
            if (i < 550 && i % 50 == 0) w.flag(t, "speed", 6.3, "avg 0.27 b/t");
        }

        CaseFile c = new CaseFile();
        c.id = "20";
        c.uuid = uuid;
        c.name = "ArenaPlayer";
        c.addSignal(new Signal(t, UUID.fromString(uuid), c.name, Signal.Kind.ALERT, "speed VL 6.3: avg 0.27 b/t"));

        Path session = writeGzip(dir, uuid + "__ArenaPlayer__20261113-134639.btl.gz", w.drain());
        Analysis.Output out = runAnalysis(session, uuid, "ArenaPlayer", c);

        assertEquals(0.25, out.result.signalEvidence(), 1e-6, "single-check speed flags stay at 0.25");
        assertFalse(out.result.evidenceByKey().containsKey("move.ground_gain"));
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(out.result, new ACConfig.ArgusCfg()),
                "world=3 custom abilities stay clean, score=" + out.result.score());
        assertTrue(out.result.score() < 0.20);
    }

    @Test
    void weakGcdNoiseStaysCleanAndSoloGcdNeverConvictsGuilty() {
        Features.Spec gcd = Features.spec("cmb.gcd_off");
        FeatureSet weakFs = new FeatureSet();
        // ~35 % off-grid noise stays well inside normal cold variation (0.15 + 3*0.12 = 0.51).
        weakFs.rate("cmb.gcd_off", 105, 300);
        weakFs.rate("move.ground_gain", 1, 1000);
        Scorer.Result weakResult = Scorer.score(weakFs, new Baselines(), "u", new Calibration(), 0.25);
        assertEquals(0.0, weakResult.evidence(), 1e-9);
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(weakResult, new ACConfig.ArgusCfg()));

        // Even extreme solo cmb.gcd_off with {gcd=10, timer=2}-level signals never yields GUILTY or enforcement.
        Scorer.Row gcdRow = new Scorer.Row(gcd, 0.816, 849, 0.0, 0.08, 10.2, 2.33, "norm");
        double sig = Analysis.telemetryFlagEvidence(Map.of("gcd", 10, "timer", 2));
        Scorer.Result soloHighGcd = new Scorer.Result(
                List.of(gcdRow), Map.of(), 2.33, sig, 0.988, 1, false, true);
        assertNotEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(soloHighGcd, new ACConfig.ArgusCfg()));
        assertTrue(Argus.onlyWeakGcdSuspect(soloHighGcd));
    }

    @Test
    void legacyClientWithoutTickEndCatchesAntiHungerAndVerticalJump() throws Exception {
        String uuid = UUID.randomUUID().toString();
        SessionWriter w = new SessionWriter(uuid, "LegacyCheat", START, "test", 1L << 40);
        w.header("{\"uuid\":\"" + uuid + "\",\"name\":\"LegacyCheat\",\"start\":" + START + "}");
        w.client(START, "vanilla", 765, "ru_ru", 12, 1, 127, 0, List.of());
        w.life(START, LIFE_WORLD, 0, 0, 64, 0);
        w.env(START, ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE);
        w.speed(START, 0.1f);
        long t = START;
        for (int i = 0; i < 40; i++) {
            t += 1000;
            w.move(t, true, 0, 64, 0, false, 0f, 0f, false, false);
            emitPeriodicState(w, t, t - START, 0, 64, 0, 20, 16, 0, 0);
        }
        t += 50;
        w.env(t, 0);
        w.move(t, true, 0, -36, 0, false, 0f, 0f, true, false);
        t += 50;
        w.move(t, true, 0, -136, 0, false, 0f, 0f, true, false);

        SessionData sd = TelemetryReader.readRaw(w.drain());
        Scorer.Result r = scoreDirect(sd, new Calibration(),
                Analysis.telemetryFlagEvidence(Map.of("groundspoof", 3, "bigmove", 2)));
        assertTrue(r.hardHit());
        assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(r, new ACConfig.ArgusCfg()));
    }
}
