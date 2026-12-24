package dev.bastionac.argus;

import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.MiningFeatures;
import dev.bastionac.argus.features.MovementFeatures;
import dev.bastionac.argus.features.WorldFeatures;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.Map;

import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class DecemberReplayTest {
    static final long START = 1_000_000L;
    static final int FLOOR = ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE;
    static final String BRIDGE = "world.place_bridge";

    static SessionWriter writer() {
        var w = new SessionWriter("test", "test", START, "test", 1L << 20);
        w.header("{\"uuid\":\"test\",\"name\":\"test\",\"start\":1000000,\"protocol\":774}");
        w.speed(START, .1f);
        return w;
    }

    static FeatureSet movement(SessionWriter w) throws IOException {
        var result = new FeatureSet();
        MovementFeatures.analyze(TelemetryReader.readRaw(w.drain()), result, raw -> .6f);
        return result;
    }

    static FeatureSet bridge(String variant, int spacing, int count, int direction) throws IOException {
        var w = writer();
        boolean east = direction == 5, west = direction == 4, south = direction == 3;
        int dx = east ? 1 : west ? -1 : 0, dz = south ? 1 : direction == 2 ? -1 : 0;
        w.env(START, FLOOR | switch (variant) {
            case "sneak" -> ENV_SNEAKING;
            case "flying" -> ENV_FLYING;
            case "vehicle" -> ENV_VEHICLE;
            default -> 0;
        });
        for (int i = 0; i < count * spacing; i++) {
            long t = START + i * 50L;
            if (i % 40 == 0 && !variant.equals("missing")) w.pong(t, variant.equals("lag") ? 420 : 50);
            if (variant.equals("correction") && i % spacing == 0) w.teleportSent(t, i, 0, 64, 0, 0);
            double advance = (double) i / spacing + (variant.equals("visible") ? .75 : .2);
            boolean fresh = !variant.equals("stale") && !variant.equals("late");
            double x = .5 + dx * advance, z = .5 + dz * advance;
            float yaw = east ? 90 : west ? -90 : south ? 180 : 0;
            w.move(t, fresh, x, 64, z, true, yaw, 80, true, false);
            if (i % spacing == 0) {
                int step = variant.equals("repeat") ? 0 : i / spacing;
                long block = MiningFeatures.pack(step * dx, variant.equals("high") ? 64 : 63, step * dz);
                w.place(t, 0, block, direction, .5f + dx * .5f, .75f, .5f + dz * .5f, false,
                        variant.equals("empty") ? 0 : 1, i);
                if (variant.equals("late")) w.move(t, true, x, 64, z, false, 0, 0, true, false);
            }
            w.tickEnd(t + 1);
        }
        return ArgusLab.measure(TelemetryReader.readRaw(w.drain()), null, false, false);
    }

    @ParameterizedTest @ValueSource(ints = {2, 3, 4, 5})
    void repeatedHiddenFacesCanBeDetectedWithoutEitherOlderSignal(int face) throws Exception {
        var features = bridge("hidden", 4, 10, face);
        assertEquals(7, features.acc(BRIDGE).momentTotal);
        assertEquals(0, features.acc("world.place_inside").num);
        assertEquals(0, features.acc("world.place_off_aim").num);
        assertTrue(Scorer.score(features, new Baselines(), "test", null, 0).evidenceByKey().containsKey(BRIDGE));
    }

    @ParameterizedTest @ValueSource(strings = {"visible", "sneak", "vehicle", "lag", "missing", "stale", "late",
            "repeat", "high", "empty", "flying", "correction"})
    void ordinaryOrUnverifiablePlacementsDoNotAddEvidence(String variant) throws Exception {
        assertEquals(0, bridge(variant, 5, 12, 5).acc(BRIDGE).momentTotal);
    }

    @Test void slowAndShortRunsCannotCreateBridgeEvidence() throws Exception {
        assertEquals(0, bridge("hidden", 12, 10, 5).acc(BRIDGE).momentTotal);
        var shortRun = bridge("hidden", 4, 4, 5);
        assertFalse(Scorer.score(shortRun, null, "test", null, 0).evidenceByKey().containsKey(BRIDGE));
    }

    static FeatureSet placements(String variant, int count, int spacing) throws IOException {
        var w = writer();
        w.env(START, FLOOR);
        for (int i = 0; i < count; i++) {
            long t = START + i * spacing;
            boolean inside = variant.equals("inside"), off = variant.equals("off");
            w.move(t, true, inside ? 3.3 : 5.5, 64, .5, true, off ? -90 : 90, 80, true, false);
            w.place(t, 0, MiningFeatures.pack(3, 63, 0), 5, 1, .5f, .5f, false, 1, i);
            // Later records in the burst would reverse both conclusions.
            w.tickEnd(t);
            w.move(t, true, inside ? 5.5 : 3.3, 64, .5, true, off ? 90 : -90, 80, true, false);
            w.tickEnd(t);
        }
        var features = new FeatureSet();
        WorldFeatures.analyze(TelemetryReader.readRaw(w.drain()), features);
        return features;
    }

    @ParameterizedTest @ValueSource(strings = {"visible", "off", "inside"})
    void laterPositionAndViewCannotChangeAnEarlierPlacement(String variant) throws Exception {
        var fs = placements(variant, 60, 250);
        assertEquals(variant.equals("inside") ? 60 : 0, fs.acc("world.place_inside").momentTotal);
        assertEquals(variant.equals("off") ? 60 : 0, fs.acc("world.place_off_aim").momentTotal);
        assertEquals(!variant.equals("visible"), Scorer.score(fs, null, "test", null, 0).evidence() > 0);
    }

    @ParameterizedTest @ValueSource(strings = {"absent", "changed", "pending", "expired", "confirmed", "heartbeat"})
    void recentViewAloneCannotRefreshOldPlacementCoordinates(String variant) throws Exception {
        var w = writer();
        w.env(START, FLOOR);
        w.move(START, true, 3.3, 64, .5, true, -90, 80, true, false);
        long t = START + (variant.equals("heartbeat") ? 750 : 15_000);
        if (!variant.equals("absent") && !variant.equals("heartbeat")) {
            var st = new SessionWriter.State();
            st.x = variant.equals("changed") ? 109.3 : 3.3;
            st.y = 64;
            st.z = .5;
            st.flags = variant.equals("pending") ? ST_TELEPORT_PENDING : ST_ON_GROUND;
            w.state(t - (variant.equals("expired") ? 2000 : 500), st);
        }
        for (int i = 0; i < 2; i++, t += 100) {
            w.move(t, false, 0, 0, 0, true, -90, 80, true, false);
            w.place(t, 0, MiningFeatures.pack(3, 63, 0), 5, 1, .5f, .5f, false, 1, i);
            w.tickEnd(t + 1);
        }
        var fs = new FeatureSet();
        WorldFeatures.analyze(TelemetryReader.readRaw(w.drain()), fs);
        int expected = variant.equals("confirmed") || variant.equals("heartbeat") ? 2 : 0;
        for (String key : new String[]{"world.place_inside", "world.place_off_aim"}) {
            assertEquals(expected, fs.acc(key).momentTotal);
            assertEquals(expected, fs.acc(key).den);
        }
    }

    @Test void offViewPersonalBonusNeedsEnoughIndependentObservations() {
        var norms = new Baselines();
        String key = "cmb.blind_hit";
        for (int i = 0; i < 30; i++) norms.addSession(i < 6 ? "test" : "p" + i, Map.of(key, 0.0));
        for (int mult : new int[]{1, 100}) {
            var fs = new FeatureSet();
            fs.rate(key, 4 * mult, 29 * mult);
            double usual = Scorer.score(fs, norms, "other", null, 0).evidence();
            double personal = Scorer.score(fs, norms, "test", null, 0).evidence();
            assertTrue(usual > 0);
            if (mult == 1) assertEquals(usual, personal);
            else assertTrue(personal > usual);
        }
    }

    @Test void twoIndependentResetsCarryHalfConfidence() {
        var pair = ArgusLab.shortAirJumpCorpus(901, 1, false).getFirst();
        assertEquals(2, pair.features().acc("move.air_jump").momentTotal);
        assertEquals(2.4, ArgusLab.score(pair, null, null).evidenceByKey().get("move.air_jump"), 1e-9);
    }

    @Test void sameArrivalTimeDoesNotMergeMultipleSecondsOfDigging() throws IOException {
        for (boolean spread : new boolean[]{true, false}) {
            var w = writer();
            for (int i = 0; i < 48; i++) {
                w.action(START, 0, MiningFeatures.pack(i, 63, 0), 1, i, 1, 2, 1, 1);
                if (spread || i % 4 == 0) w.tickEnd(START);
            }
            var features = new FeatureSet();
            WorldFeatures.analyze(TelemetryReader.readRaw(w.drain()), features);
            assertEquals(spread ? 0 : 26, features.acc("mine.nuker_window").momentTotal);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"switch", "same", "differentSlot", "differentItem", "differentState",
            "expired", "settled", "tooFast", "midAction", "afterStop"})
    void onlyMatchingSettledToolMeasurementsCanCorrectSwitchTiming(String variant) throws IOException {
        var w = writer();
        long block = MiningFeatures.pack(1, 63, 0);
        w.slot(START, variant.equals("differentSlot") ? 3 : 2);
        w.serverTick(START + 50);
        w.action(START + 60, 0, block, 1, 1, variant.equals("differentState") ? 4 : 1,
                variant.equals("tooFast") ? 5 : 1.5f, variant.equals("differentItem") ? 6 : 5, 1);
        w.action(START + 360, 2, block, 1, 2, 1, 0, 5, 1);
        long t = START + (variant.equals("expired") ? 31_000 : 1000);
        w.slot(t - 100, variant.equals("same") ? 2 : 1);
        w.serverTick(t - 50);
        w.slot(t, 2);
        if (variant.equals("settled") || variant.equals("afterStop")) w.serverTick(t);
        w.action(t, 0, block, 1, 3, 1, 7, 5, 1);
        for (int i = 0; i < 3; i++) w.tickEnd(t + i * 50);
        if (variant.equals("midAction")) w.slot(t + 150, 4);
        w.action(t + 150, 2, block, 1, 4, 1, 0, 5, 1);
        if (variant.equals("afterStop")) w.slot(t + 150, 4);
        var fs = new FeatureSet();
        WorldFeatures.analyze(TelemetryReader.readRaw(w.drain()), fs);
        assertEquals(variant.equals("switch") || variant.equals("midAction") ? 0 : 1,
                fs.acc("mine.break_early").momentTotal);
    }

    @ParameterizedTest @ValueSource(strings = {"landing", "missingFloor", "noDescent", "late", "stillEarly"})
    void miningProgressOnlyIncreasesAfterSupportedLanding(String variant) throws IOException {
        var w = writer();
        long block = MiningFeatures.pack(1, 63, 0);
        w.move(START, true, 0, 64.5, 0, false, 0, 0, false, false);
        w.action(START, 0, block, 1, 1, 1, variant.equals("stillEarly") ? 20 : 7, 5, 1);
        w.tickEnd(START);
        if (variant.equals("late")) w.action(START + 100, 2, block, 1, 2, 1, 0, 5, 1);
        if (!variant.equals("missingFloor")) w.env(START + 100, FLOOR);
        w.move(START + 100, true, 0, variant.equals("noDescent") ? 64.5 : 64, 0, false, 0, 0, true, false);
        w.tickEnd(START + 100);
        if (!variant.equals("late")) w.action(START + 150, 2, block, 1, 2, 1, 0, 5, 1);
        var fs = new FeatureSet();
        WorldFeatures.analyze(TelemetryReader.readRaw(w.drain()), fs);
        assertEquals(variant.equals("landing") ? 0 : 1, fs.acc("mine.break_early").momentTotal);
    }

    @Test void shortDelaySamplesDistinguishVariableFromConsistentTiming() {
        for (int n = 3; n <= 6; n++) {
            var variable = new FeatureSet();
            var consistent = new FeatureSet();
            for (int i = 0; i < n; i++) {
                variable.sample("pkt.ping_gap", i == 0 ? 20 : 400 + 200 * i);
                consistent.sample("pkt.ping_gap", 400);
            }
            assertEquals(0, Scorer.score(variable, null, "test", null, 0).evidence());
            assertEquals(3.5 * n / (n + 6), Scorer.score(consistent, null, "test", null, 0).evidence(), 1e-9);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void horizontalContactOnlyInterruptsFlatFloorJitter(boolean clock) throws IOException {
        for (double speed : new double[]{.002, .15}) {
            var w = writer();
            w.env(START, FLOOR);
            for (int i = 0; i < 100; i++) {
                long t = START + i * 50L;
                w.move(t, true, i * speed, 64, 0, false, 0, 0, false, i % 8 == 0);
                if (clock) w.tickEnd(t + 1);
            }
            assertEquals(speed > .1, movement(w).acc("move.ground_spoof").momentTotal > 0);
        }
    }

    @Test void forwardBrakingAndTurningHaveDifferentResiduals() throws IOException {
        for (boolean turn : new boolean[]{true, false}) {
            var w = writer();
            for (int i = 0; i < 50; i++) {
                long t = START + i * 50L;
                double x = i < 25 ? .3 * i : 7.2 + (turn ? 0 : .1 * (i - 24));
                double z = turn && i >= 25 ? .1 * (i - 24) : 0;
                w.move(t, true, x, 100 - i * .2, z, false, 0, 0, false, false);
                w.tickEnd(t + 1);
            }
            assertEquals(turn ? 1 : 0, movement(w).acc("move.air_turn").momentTotal);
        }
    }

    @Test void onlyAnAdjacentRecordedLaunchExplainsTheTakeoff() throws IOException {
        for (int delay : new int[]{0, 1, 2}) {
            var w = writer();
            for (int i = 0; i < 60; i++) {
                long t = START + i * 50L;
                w.env(t, i < 30 ? FLOOR : delay > 0 && i == 30 + delay ? ENV_RIPTIDE : 0);
                w.move(t, true, i < 30 ? 0 : 2.2, i < 30 ? 64 : 66.2, 0, false, 0, 0, i < 30, false);
                w.tickEnd(t + 1);
            }
            var result = movement(w);
            for (String key : new String[]{"move.teleport", "move.vert_teleport", "move.high_jump"})
                assertEquals(delay == 1 ? 0 : 1, result.acc(key).momentTotal, key);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void delayedArrivalRequiresAnExactDuplicateAfterTheConfirmation(boolean exact) throws IOException {
        var w = writer();
        w.teleportSent(START, 7, 0, 100, 0, 0);
        for (int i = 1; i <= 50; i++) {
            long t = START + 50L * i;
            w.move(t, true, 0, 64, 0, false, 0, 0, true, false);
            w.tickEnd(t);
        }
        w.teleportConfirm(START + 2500, 7, true);
        for (int i = 0; i < 2; i++) w.move(START + 3150, true, 0, exact ? 100 : 101, 0, true, 0, 0, false, false);
        assertEquals(exact ? 0 : 1, movement(w).acc("move.vert_teleport").momentTotal);
    }

    @Test void aSecondConfirmationCannotReuseADelayedArrival() throws IOException {
        var w = writer();
        w.teleportSent(START, 7, 0, 100, 0, 0);
        for (int i = 1; i <= 50; i++) {
            w.move(START + 50L * i, true, 0, 64, 0, false, 0, 0, true, false);
            w.tickEnd(START + 50L * i);
        }
        for (long t : new long[]{START + 2500, START + 4500}) {
            w.teleportConfirm(t, 7, true);
            for (int i = 0; i < 2; i++) w.move(t + 650, true, 0, 100, 0, true, 0, 0, false, false);
            w.tickEnd(t + 650);
            if (t == START + 2500) w.move(t + 750, true, 0, 64, 0, false, 0, 0, true, false);
        }
        assertEquals(2, movement(w).acc("move.vert_teleport").momentTotal);
    }
}
