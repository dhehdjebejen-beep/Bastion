package dev.bastionac.argus;

import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.MiningFeatures;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static dev.bastionac.argus.DecemberReplayTest.*;
import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class InteractionReplayTest {
    static final List<String> KEYS = List.of("world.fast_place", "world.auto_action", "move.step_up",
            "inv.auto_totem", "cmb.walls", "world.interact_walls", "world.air_place", "cmb.entity_predict",
            "cmb.criticals_fake");
    private static final Map<String, Integer> MASKS = Map.of("cmb.walls", CTX_WALLS,
            "world.interact_walls", CTX_INTERACT_WALLS, "world.air_place", CTX_AIR_PLACE,
            "cmb.entity_predict", CTX_ENTITY_PREDICT, "cmb.criticals_fake", CTX_CRIT_NO_FALL);

    private static Stream<String> keys() { return KEYS.stream(); }

    /** Both sides pass through the binary reader and the same extractor as a laboratory session. */
    static FeatureSet probe(String key, boolean positive, int count, int variant, int version) throws IOException {
        var w = writer();
        w.client(START, "vanilla", 774, "en_us", 10, 0, 127, 0, List.of());
        long time = START;
        switch (key) {
            case "world.fast_place", "world.auto_action" -> {
                boolean speed = key.equals("world.fast_place");
                for (int i = 0; i < count; i++) {
                    int ticks = speed ? positive ? 1 : 4 : positive ? 3 : 2 + (i * 7 + variant) % 5;
                    for (int j = 0; j < ticks; j++) w.tickEnd(time += 50);
                    long pos = MiningFeatures.pack(i, 70, variant);
                    if (!speed && i % 2 == 0) w.action(time, 0, pos, 1, i, 1, 5, 2, 1);
                    else w.place(time, 0, pos, 1, .2f, 1, .74f, false, 1, i);
                }
            }
            case "move.step_up" -> {
                w.env(START, FLOOR);
                double y = 64;
                for (int i = 0; i < count; i++) {
                    if (i % (5 + variant % 4) == 3) y += positive ? 1 : .5;
                    w.move(time, true, 0, y, .15 * i, false, 0, 0, true, false);
                    w.tickEnd(time += 50);
                }
            }
            case "inv.auto_totem" -> {
                for (int i = 0; i < count / 5; i++) {
                    w.damage(time, 6, "generic", 9);
                    long swap = time + (positive ? 40 : 250) + (i * 13 + variant) % 80;
                    switch (variant % 3) {
                        case 0 -> w.click(swap, 0, 45, 0, 0, false);
                        case 1 -> w.click(swap, 0, 12, 40, 2, false);
                        default -> w.action(swap, 6, 0, 0, i, 0, 0, 0, 0);
                    }
                    time += 2000;
                }
            }
            default -> {
                int bit = MASKS.get(key);
                for (int i = 0; i < count / 4; i++) {
                    if (version == 2) w.interactCtx(time, positive || i % 4 < 2 ? bit : 0);
                    w.tickEnd(time + 1);
                    time += !positive && i % 4 == 1 ? 6000 : 150 + variant * 9L;
                }
            }
        }
        w.serverTick(time + 50);
        byte[] raw = w.drain();
        raw[4] = (byte) version; // v1 has identical payloads for records 1..33.
        return ArgusLab.measure(TelemetryReader.readRaw(raw), null, false, false);
    }

    private static Map<String, Double> evidence(FeatureSet fs) {
        return Scorer.score(fs, null, "p", null, 0).evidenceByKey();
    }

    @ParameterizedTest @MethodSource("keys")
    void recognizesOnlyTheMeasuredStimulusOnSupportedFormats(String key) throws IOException {
        for (int version : List.of(1, 2)) for (boolean positive : List.of(false, true)) {
            var fs = probe(key, positive, 110, 1, version);
            var ev = evidence(fs);
            boolean available = version == 2 || !MASKS.containsKey(key);
            assertEquals(available && positive, ev.containsKey(key), ev.toString());
            for (String other : KEYS) if (!key.equals(other)) assertFalse(ev.containsKey(other), ev.toString());
            if (!available) assertFalse(fs.has(key));
            if (!positive) assertTrue(ev.isEmpty(), ev.toString());
        }
    }

    @Test void cancelledEventsDoNotNeedAnAttackRecordAndDuplicatesCountOnce() throws IOException {
        var w = writer();
        for (int i = 0; i < 30; i++) w.interactCtx(START, CTX_ENTITY_PREDICT | CTX_CRIT_NO_FALL);
        w.interactCtx(START + 100, CTX_CRIT_NO_FALL | CTX_WALLS);
        w.interactCtx(START + 300, CTX_CRIT_NO_FALL | CTX_WALLS);
        var fs = ArgusLab.measure(TelemetryReader.readRaw(w.drain()), null, false, false);
        assertEquals(3, fs.acc("cmb.criticals_fake").momentTotal);
        assertFalse(fs.has("cmb.entity_predict"));
        assertFalse(fs.has("cmb.walls"));
    }

    @ParameterizedTest @ValueSource(strings = {"container", "death", "lag", "single", "unrelated"})
    void unrelatedOffhandActivityCannotConvict(String mode) throws IOException {
        var w = writer();
        for (int i = 0; i < 12; i++) {
            long t = START + 2000L * i;
            w.damage(t, 10, "generic", 7);
            if (mode.equals("death")) w.life(t + 10, LIFE_DEATH, 0, 0, 64, 0);
            if (mode.equals("lag")) w.pong(t + 20, 550);
            boolean open = mode.equals("container");
            w.click(t + (mode.equals("single") && i > 0 ? 500 : 60), open ? 3 : 0,
                    mode.equals("unrelated") ? 13 : 45, 0, 0, open);
        }
        assertFalse(evidence(ArgusLab.measure(TelemetryReader.readRaw(w.drain()), null, false, false))
                .containsKey("inv.auto_totem"));
    }

    @ParameterizedTest @ValueSource(strings = {"held", "mining", "same", "batched", "nonblock"})
    void ordinaryWorldInteractionsDoNotCreateEvidence(String mode) throws IOException {
        var w = writer();
        for (int i = 0; i < 120; i++) {
            long t = START + (mode.equals("batched") ? 0 : mode.equals("held") ? 200L : 50L) * i;
            if (mode.equals("mining")) t = START + 300L * i + i % 3 * 3L;
            long pos = MiningFeatures.pack(mode.equals("same") ? 0 : i, 65, 3);
            if (mode.equals("mining")) w.action(t, 0, pos, 1, i, 5, 1, 3, 1);
            else w.place(t, 0, pos, 1, .26f, 1, .77f, false, mode.equals("nonblock") ? 0 : 1, i);
            w.tickEnd(t);
        }
        var ev = evidence(ArgusLab.measure(TelemetryReader.readRaw(w.drain()), null, false, false));
        assertFalse(ev.containsKey("world.fast_place"));
        assertFalse(ev.containsKey("world.auto_action"));
    }

    @ParameterizedTest @ValueSource(strings = {"jump", "boost", "teleport", "old", "liquid"})
    void stepHeightAndMovementExemptionsAreRespected(String mode) throws IOException {
        var w = writer();
        w.client(START, "vanilla", mode.equals("old") ? 767 : 774, "en_us", 10, 0, 0, 0, List.of());
        var st = new SessionWriter.State();
        st.stepHeight = mode.equals("boost") ? 1.2f : .6f;
        w.state(START, st);
        w.input(START, mode.equals("jump") ? IN_JUMP : 0);
        w.env(START, mode.equals("liquid") ? ENV_LIQUID : FLOOR);
        for (int i = 0; i < 120; i++) {
            long t = START + 50L * i;
            if (mode.equals("teleport") && i % 6 == 0) w.teleportSent(t, i, .1 * i, 64 + i / 6, 0, 0);
            w.move(t, true, .1 * i, 64 + i / 6, 0, false, 0, 0, true, false);
            w.tickEnd(t + 1);
        }
        assertEquals(0, movement(w).acc("move.step_up").momentTotal);
    }
}
