package dev.bastionac.argus;

import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.MovementFeatures;
import dev.bastionac.core.ClientVersion;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static dev.bastionac.argus.DecemberReplayTest.*;
import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class LegacyMovementReplayTest {
    private static SessionWriter session(int protocol, boolean current) {
        var w = new SessionWriter("test", "test", START, "test", 1L << 20);
        w.header("{\"start\":" + START + ",\"protocol\":" + protocol
                + (current ? ",\"signedProtocol\":true,\"waterSurface\":true" : "") + "}");
        w.speed(START, .1f);
        return w;
    }

    private static void state(SessionWriter w, long ts, int flags, float step) {
        var s = new SessionWriter.State();
        s.ping = 60;
        s.flags = flags | ST_CHUNK_LOADED;
        s.msptAvg = 23;
        s.lastTickMs = 50;
        s.stepHeight = step;
        w.state(ts, s);
    }

    private static void move(SessionWriter w, long t, double x, double y, boolean ground, int env) {
        w.move(t, true, x, y, 0, true, 0, 0, ground, false);
        w.env(t + 1, env);
    }

    private static FeatureSet water(int protocol, String mode) throws IOException {
        var w = session(protocol, !mode.equals("old"));
        if (!mode.equals("missing")) w.pong(START, mode.equals("lag") ? 400 : 45);
        long begin = START + (mode.equals("stale") ? 5100 : 10);
        if (mode.equals("unloaded")) {
            var st = new SessionWriter.State();
            st.flags = ST_WATER;
            w.state(begin, st);
        } else state(w, begin, ST_WATER | (mode.equals("swim") ? ST_SWIMMING : 0), .6f);
        for (int i = 0; i < 32; i++) {
            long t = begin + i * (mode.equals("flush") ? 2 : 50);
            if ((i == 9 && mode.equals("teleport")) || (i == 16 && mode.equals("lateTeleport")))
                w.teleportSent(t, 1, 4, 64, 0, 0);
            if (i == 15 && mode.equals("delayed")) w.pong(t, 700);
            int env = ENV_LIQUID | switch (mode) {
                case "old", "submerged" -> 0;
                case "bank" -> ENV_SUPPORT | ENV_WATER_SURFACE;
                case "boat" -> ENV_ENTITY_SUPPORT | ENV_WATER_SURFACE;
                default -> ENV_WATER_SURFACE;
            };
            move(w, t, i * .2, 64 + (mode.equals("bob") ? i % 2 * .04 : 0), !mode.equals("air"), env);
            if (mode.equals("proxy")) {
                if (i % 2 == 0) { w.tickEnd(t); w.tickEnd(t); }
            } else if (mode.equals("native")) w.tickEnd(t);
        }
        return movement(w);
    }

    @Test void waterUsesPositionsWithOrWithoutProxyMarkersAndReadsOldWetScans() throws IOException {
        double hits = water(767, "normal").acc("move.water_walk").num;
        assertTrue(hits > 10);
        assertEquals(hits, water(767, "proxy").acc("move.water_walk").num);
        assertEquals(hits, water(0, "old").acc("move.water_walk").num);
        assertEquals(0, water(-1, "normal").acc("move.water_walk").den);
        assertEquals(0, water(768, "normal").acc("move.water_walk").den);
        assertTrue(water(768, "native").acc("move.water_walk").num > 10);
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "stale", "flush", "lag", "delayed", "bank", "boat",
            "swim", "submerged", "bob", "air", "teleport", "unloaded"})
    void noUnsupportedWaterEvidence(String mode) throws IOException {
        assertEquals(0, water(767, mode).acc("move.water_walk").num);
    }

    @Test void laterTeleportDoesNotEraseAnAlreadyCompletedRun() throws IOException {
        var trace = water(767, "lateTeleport").acc("move.water_walk");
        assertTrue(trace.num > 0);
        assertTrue(trace.num < water(767, "normal").acc("move.water_walk").num);
    }

    private static FeatureSet stairs(String mode) throws IOException {
        var w = session(767, true);
        state(w, START, 0, mode.equals("attribute") ? 1 : .6f);
        if (!mode.equals("missing")) w.pong(START, 50);
        if (mode.equals("jump")) w.input(START, IN_JUMP);
        for (int i = 0; i < 32; i++) {
            long t = START + i * (mode.equals("flush") ? 3 : 50);
            if (mode.equals("correction") && i % 8 == 0) w.correction(t, CORR_COLLIDE, 0, 64, 0, 0, 64, 0, 1);
            boolean step = i % 8 == 0;
            int env = step && mode.equals("noLanding") ? 0 : FLOOR;
            move(w, t, .16 * i, 64 + (i / 8) * (mode.equals("slab") ? .5 : 1), !step || !mode.equals("air"), env);
            if (i % 3 == 0) { w.tickEnd(t); w.tickEnd(t); }
        }
        return movement(w);
    }

    @Test void stepRequiresRealTakeoffAndLandingScans() throws IOException {
        assertEquals(3, stairs("step").acc("move.step_up").num);
        for (String mode : List.of("attribute", "slab", "missing", "jump", "flush", "correction", "noLanding", "air"))
            assertEquals(0, stairs(mode).acc("move.step_up").num, mode);
    }

    private static byte[] impulse(String mode) {
        var w = session(767, true);
        state(w, START, 0, .6f);
        w.pong(START, 55);
        for (int i = 0; i < 8; i++) move(w, START + 50L * i, 0, 64, true, FLOOR);
        long sent = START + 360;
        if (!mode.equals("noDamage")) w.damage(sent, 3, "player", 7);
        w.velocity(sent, .6, .34, 0, mode.equals("explosion"));
        long t = 0;
        for (int i = 1; i <= 4; i++) {
            t = START + 350 + i * (mode.equals("burst") ? 4L : 50L);
            if (i == 2 && mode.equals("reset")) w.teleportSent(t, 2, 0, 64, 0, 0);
            if (i == 2 && mode.equals("replaced")) w.velocity(t, .7, .31, 0, false);
            w.move(t, i != 2 || !mode.equals("look"), mode.equals("normal") ? .25 * i : .01 * i,
                    64 + .2 * i, 0, true, 0, 0, false, i == 3 && mode.equals("wall"));
            w.env(t + 1, mode.equals("wet") || (i == 4 && mode.equals("wetLanding")) ? ENV_LIQUID : 0);
        }
        if (mode.equals("malformed")) w.note(t, "kb1:bad");
        else if (!mode.equals("ordinary")) w.impulseWindow(t, sent + 1,
                sent + (mode.equals("late") ? 290 : 30), 4, .62, mode.equals("wrongAnchor") ? 5 : 0, 0);
        return w.drain();
    }

    private static FeatureSet kb(byte[] bytes) throws IOException {
        var result = new FeatureSet();
        MovementFeatures.analyze(TelemetryReader.readRaw(bytes), result, id -> .6f);
        return result;
    }

    @Test void completedTransactionComparesDisplacementWithItsOwnBound() throws IOException {
        var suppressed = kb(impulse("suppressed")).acc("pred.kb_ignore");
        var normal = kb(impulse("normal")).acc("pred.kb_ignore");
        assertEquals(1, suppressed.den);
        assertEquals(1, suppressed.num);
        assertEquals(1, normal.den);
        assertEquals(0, normal.num);
        var bytes = impulse("suppressed");
        assertEquals(0, kb(Arrays.copyOf(bytes, bytes.length - 4)).acc("pred.kb_ignore").den);
        assertTrue(TelemetryReader.readRaw(bytes, START + 400, START + 600).impulseWindows.isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"ordinary", "noDamage", "burst", "reset", "replaced", "look",
            "explosion", "wall", "wet", "wetLanding", "malformed", "late", "wrongAnchor"})
    void ambiguousTransactionsDoNotEnterDenominator(String mode) throws IOException {
        assertEquals(0, kb(impulse(mode)).acc("pred.kb_ignore").den);
    }

    @Test void signedProtocolDistinguishesUnknownFromLegacyZero() throws IOException {
        for (int protocol : new int[]{-1, 0, 767, 768, 777}) {
            var w = session(-1, true);
            w.client(START, "vanilla", protocol, "ru_ru", 10, 0, 0, 0, List.of());
            assertEquals(protocol, TelemetryReader.readRaw(w.drain()).protocol);
        }
        var old = session(-1, false);
        old.client(START, "vanilla", 0, "ru_ru", 10, 0, 0, 0, List.of());
        assertEquals(-1, TelemetryReader.readRaw(old.drain()).protocol);
    }

    @Test void offlineDossierResolvesTheSameLateProtocolAsAnalysis(@TempDir Path dir) throws IOException {
        var w = session(-1, true);
        w.client(START, "vanilla", -1, "ru_ru", 10, 0, 0, 0, List.of());
        for (int i = 0; i < 160; i++) {
            move(w, START + 50L * i, .17 * i, 64, true, FLOOR);
            w.tickEnd(START + 50L * i);
        }
        w.client(START + 8000, "vanilla", 767, "ru_ru", 10, 0, 0, 0, List.of());
        Path file = dir.resolve("late.btl.gz");
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(file))) {
            gzip.write(w.drain());
        }
        assertEquals(767, TelemetryReader.readProtocol(file));
        assertEquals(TelemetryReader.read(file).protocol, TelemetryReader.readProtocol(file));
    }

    @Test void mixedExportIdentifiesOnlyTheAffectedFile() {
        var o = new Analysis.Output();
        o.files.addAll(List.of("early.btl.gz", "late.btl.gz"));
        o.reducedFiles.add(o.files.getFirst());
        o.protocol = 774;
        var cal = new Calibration();
        var base = new Baselines();
        String report = Report.full(new CaseFile(), o, Scorer.score(o.features, base, "test", cal, 0), cal, base);
        assertTrue(report.contains("early.btl.gz — " + ClientVersion.REDUCED));
        assertTrue(report.contains("late.btl.gz\n"));
    }

    private static FeatureSet motion(long interval, boolean air, boolean spoof) throws IOException {
        var w = session(767, true);
        w.pong(START, 50);
        w.env(START, FLOOR);
        for (int i = 0; i < 40; i++) {
            long t = START + i * interval;
            if (i % 4 == 0) state(w, t, 0, .6f);
            move(w, t, i * .8, 70 - (spoof ? i * .15 : 0), !air || spoof, air ? 0 : FLOOR);
        }
        return movement(w);
    }

    @Test void speedAndFlightKeepPacketContinuityThrough250ms() throws IOException {
        assertTrue(motion(250, false, false).acc("move.ground_gain").num > 25);
        assertTrue(motion(250, true, false).acc("move.rise").num > 25);
        assertTrue(motion(50, true, true).acc("move.ground_spoof").num > 25);
        assertEquals(0, motion(251, false, false).acc("move.ground_gain").den);
        assertEquals(0, motion(251, true, false).acc("move.rise").den);
    }

    private static FeatureSet frost(double acceleration, float scale, int protocol) throws IOException {
        var w = session(protocol, true);
        w.ground(START, 1);
        w.input(START, IN_FORWARD);
        w.env(START, FLOOR | frostBits(scale, .1));
        double vz = 0, z = 0;
        for (int i = 0; i < 42; i++) {
            long t = START + i * 50L;
            vz = vz * .546 + .98 * acceleration;
            z += vz;
            w.move(t, true, 0, 64, z, true, 0, 0, true, false);
            w.tickEnd(t);
        }
        return movement(w);
    }

    @ParameterizedTest @ValueSource(ints = {767, 768, 774, 775, 776, 777})
    void frozenGroundAcceptsBothPhysicalResponsesButStillDetectsAcceleration(int protocol) throws IOException {
        assertEquals(.5, frostFactor(frostBits(1, .1)), 1e-6);
        var control = frost(.05, 0, protocol);
        assertTrue(control.acc("move.pred_offset").num > 30);
        for (var fs : List.of(frost(.05, 1, protocol), frost(.075, .5f, protocol), frost(.1, 1, protocol))) {
            assertTrue(fs.acc("move.pred_offset").den > 30);
            assertEquals(0, fs.acc("move.pred_offset").num);
            assertEquals(0, fs.acc("pred.input_offset").num);
        }
        var fast = frost(.23, 1, protocol);
        assertTrue(fast.acc("move.ground_gain").num > 30);
        assertTrue(fast.acc("move.pred_offset").num > 30);
        if (protocol >= 768) assertTrue(fast.acc("pred.input_offset").num > 30);
        else assertEquals(0, fast.acc("pred.input_offset").den);
    }
}
