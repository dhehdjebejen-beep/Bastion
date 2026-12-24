package dev.bastionac.argus;

import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.argus.features.MiningFeatures;
import dev.bastionac.argus.features.MovementFeatures;
import dev.bastionac.argus.features.PacketFeatures;
import dev.bastionac.argus.features.WorldFeatures;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class TelemetryPrecisionTest {
    private static final long START = 1_000_000L;
    private static final int FLOOR = ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE;
    private static final String GROUND = "move.ground_spoof";
    private static final List<String> NEW_KEYS = List.of("mine.range_attempt", "mine.break_early",
            "mine.nuker_window", "inv.click_motion", "rot.pitch_outside");

    private static SessionWriter writer() {
        SessionWriter writer = new SessionWriter("synthetic", "synthetic", START, "test", 1L << 20);
        writer.header("""
                {"start":1000000,"uuid":"synthetic","name":"synthetic"}
                """);
        writer.env(START, FLOOR);
        writer.speed(START, 0.1f);
        return writer;
    }

    private static FeatureSet movement(SessionWriter writer) throws IOException {
        FeatureSet features = new FeatureSet();
        MovementFeatures.analyze(TelemetryReader.readRaw(writer.drain()), features, raw -> 0.6f);
        return features;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lookOnlyAndSilentTicksCannotAddGroundEvidence(boolean tickClock) throws IOException {
        SessionWriter writer = writer();
        for (int index = 0; index < 320; index++) {
            long time = START + index * 50L;
            boolean fresh = index < 32;
            if (fresh || index % 3 != 0) {
                writer.move(time, fresh, 0, 64, 0, true, index, 0, fresh, false);
            }
            if (tickClock) writer.tickEnd(time + 1);
        }
        FeatureSet features = movement(writer);
        FeatureSet.Value value = features.value(Features.spec(GROUND));
        assertNotNull(value);
        assertEquals(31, value.support());
        assertEquals(0, value.value());
        assertEquals(0, features.acc(GROUND).momentTotal);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void positionUpdatesStillConfirmFalseGroundOnSolidFloor(boolean tickClock) throws IOException {
        SessionWriter writer = writer();
        for (int index = 0; index < 100; index++) {
            long time = START + index * 50L;
            writer.move(time, true, index * 0.15, 64, 0, false, 0, 0, false, false);
            writer.move(time + 1, false, 0, 0, 0, true, index, 0, false, false);
            if (tickClock) writer.tickEnd(time + 2);
        }
        FeatureSet features = movement(writer);
        FeatureSet.Value value = features.value(Features.spec(GROUND));
        assertNotNull(value);
        assertEquals(99, value.support());
        assertTrue(value.value() > 0.95);
        assertTrue(features.acc(GROUND).momentTotal > 0);
    }

    @Test
    void unsupportedFallingPositionsStillConfirmFalseGround() throws IOException {
        SessionWriter writer = writer();
        writer.move(START, true, 0, 100, 0, false, 0, 0, true, false);
        writer.tickEnd(START + 1);
        writer.env(START + 50, 0);
        for (int index = 1; index <= 40; index++) {
            long time = START + index * 50L;
            writer.move(time, true, 0, 100 - index * 0.25, 0, false, 0, 0, true, false);
            writer.tickEnd(time + 1);
        }
        assertEquals(1, movement(writer).value(Features.spec(GROUND)).value());
    }

    private static void action(SessionWriter writer, long time, int kind, long block, float ticks) {
        writer.action(time, kind, block, 1, 0, 1, ticks, 1, 1);
    }

    private static Analysis.Output analyze(SessionWriter writer, Path file) throws IOException {
        try (var stream = new GZIPOutputStream(Files.newOutputStream(file))) {
            stream.write(writer.drain());
        }
        Analysis.Input input = new Analysis.Input();
        input.file = file;
        input.uuid = writer.uuid;
        input.name = writer.name;
        Analysis.Output output = Analysis.run(input, new Baselines(), new Calibration());
        assertNull(output.error);
        return output;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newFeaturesScoreOnlyAnomalousSessions(boolean anomalous, @TempDir Path directory) throws IOException {
        SessionWriter writer = writer();
        writer.move(START, true, 0.5, 64, 0, false, 0, 0, true, false);
        for (int index = 0; index < 60; index++) {
            long time = START + 50 + index * (anomalous ? 25L : 500L);
            double horizontal = anomalous ? 0.5 + (index + 1) * 0.2 : 0.5;
            float pitch = (index % 2 == 0 ? 1 : -1) * (anomalous ? 91 : 90);
            writer.move(time, true, horizontal, 64, 0, true, index, pitch, true, false);
            writer.click(time + 1, 0, 4, 0, 0, false);
            long block = MiningFeatures.pack(anomalous ? 10 + index : 5, 65, 0);
            action(writer, time + 2, 0, block, 8);
            action(writer, time + (anomalous ? 12 : 402), 2, block, 0);
        }
        Analysis.Output output = analyze(writer, directory.resolve("events.btl.gz"));
        for (String key : NEW_KEYS) {
            Features.Spec spec = Features.spec(key);
            assertFalse(spec.hard(), key);
            FeatureSet.Value value = output.features.value(spec);
            assertNotNull(value, key);
            assertEquals(60, value.support(), key);
            int hits = anomalous ? (key.equals("mine.nuker_window") ? 38 : 60) : 0;
            assertEquals(hits / 60.0, value.value(), 1e-9, key);
            assertEquals(hits, output.features.acc(key).momentTotal, key);
            assertEquals(anomalous, output.result.evidenceByKey().containsKey(key), key);
        }
    }

    @Test
    void digWindowExpiresOldStartsAndCountsEachBlockOnce(@TempDir Path directory) throws IOException {
        SessionWriter writer = writer();
        for (int index = 0; index < 44; index++) {
            action(writer, START + index * 10L, 0, MiningFeatures.pack(index % 22, 64, 0), 1);
        }
        action(writer, START + 1220, 0, MiningFeatures.pack(22, 64, 0), 1);
        action(writer, START + 1221, 0, MiningFeatures.pack(23, 64, 0), 1);
        FeatureSet features = analyze(writer, directory.resolve("actions.btl.gz")).features;
        FeatureSet.Acc window = features.acc("mine.nuker_window");
        assertEquals(46, window.den);
        assertEquals(1, window.momentTotal);
        assertEquals(START + 1221, window.moments.a[0]);
        assertFalse(features.has("mine.range_attempt"));
    }

    @Test
    void onlyCompleteMatchingDigPairsWithKnownTimingAreJudged() throws IOException {
        SessionWriter writer = writer();
        long block = MiningFeatures.pack(1, 64, 2);
        action(writer, START, 2, block, 0);
        action(writer, START + 10, 0, block, 20);
        action(writer, START + 11, 1, block, 0);
        action(writer, START + 12, 2, block, 0);
        action(writer, START + 20, 0, block, 20);
        action(writer, START + 21, 2, block + 1, 0);
        action(writer, START + 30, 0, block, 1);
        action(writer, START + 31, 2, block, 0);
        action(writer, START + 40, 0, block, Float.NaN);
        action(writer, START + 41, 2, block, 0);
        action(writer, START + 50, 0, block, 10);
        for (int index = 0; index < 10; index++) writer.tickEnd(START + 51);
        action(writer, START + 52, 2, block, 0);
        FeatureSet features = new FeatureSet();
        WorldFeatures.analyze(TelemetryReader.readRaw(writer.drain()), features);
        assertEquals(new FeatureSet.Value(0, 1), features.value(Features.spec("mine.break_early")));
    }

    @Test
    void staleMovementAndMissingLookDataDoNotCountAsHits() throws IOException {
        SessionWriter writer = writer();
        writer.move(START, true, 0, 64, 0, false, 0, 120, true, false);
        writer.move(START + 50, true, 0.2, 64, 0, false, 0, 120, true, false);
        writer.move(START + 400, false, 0, 0, 0, true, 10, Float.NaN, true, false);
        writer.click(START + 401, 1, 7, 0, 0, true);
        action(writer, START + 402, 0, MiningFeatures.pack(100, 64, 0), 10);
        writer.move(START + 450, true, 0.2, 65, 0, true, 10, -90, false, false);
        writer.move(START + 500, true, 0.2, 66, 0, false, 0, 0, false, false);
        writer.click(START + 501, 1, 7, 0, 0, true);
        SessionData session = TelemetryReader.readRaw(writer.drain());
        FeatureSet features = new FeatureSet();
        PacketFeatures.analyze(session, features);
        WorldFeatures.analyze(session, features);
        assertFalse(features.has("mine.range_attempt"));
        assertEquals(new FeatureSet.Value(0, 2), features.value(Features.spec("inv.click_motion")));
        assertEquals(new FeatureSet.Value(0, 1), features.value(Features.spec("rot.pitch_outside")));
    }
}
