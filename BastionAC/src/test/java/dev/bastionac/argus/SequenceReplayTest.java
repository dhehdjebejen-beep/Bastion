package dev.bastionac.argus;

import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.MiningFeatures;
import dev.bastionac.argus.features.WorldFeatures;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static dev.bastionac.argus.DecemberReplayTest.*;
import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class SequenceReplayTest {
    static final List<String> KEYS = List.of("pkt.order_dups", "world.place_center_hit", "move.water_walk",
            "cmb.no_swing", "cmb.use_attack", "cmb.multi_target");

    /** Encoded controls and stimuli, with the same client clock on both sides. */
    static FeatureSet probe(String key, String variant, int count, int face) throws IOException {
        var w = writer();
        boolean active = variant.equals("positive");
        w.client(START, "vanilla", variant.equals("legacy") ? 767 : 774, "en_us", 8, 0, 0, 0, List.of());
        if (variant.equals("spear")) w.useItem(START, 0, 99999, 0, 0);
        for (int i = 0; i < count; i++) {
            long t = START + 300 + 50L * (variant.equals("batch") ? i / 6 * 6 : i);
            // Isolate face precision from FastPlace. Retain the original 20 Hz
            // trace as a separate speed stimulus with off-centre coordinates.
            if (key.equals("world.place_center_hit") && !variant.equals("fast")) {
                t += 150L * i;
                for (int j = 3; j > 0; j--) w.tickEnd(t - j * 50L);
            }
            if (i % 20 == 0) w.pong(t, variant.equals("lag") ? 450 : 40);
            switch (key) {
                case "pkt.order_dups" -> {
                    if (variant.equals("correction") && i % 10 == 0) w.teleportSent(t, i, 0, 64, 0, 0);
                    w.env(t, variant.equals("boat") ? ENV_VEHICLE : FLOOR);
                    w.move(t, false, 0, 0, 0, true, i, 21, true, false);
                    if (!variant.equals("control") && !variant.equals("batch"))
                        w.move(t, false, 0, 0, 0, true, i, variant.equals("changed") ? 22 : 21, true, false);
                }
                case "world.place_center_hit" -> {
                    float[] xyz = {.5f,.5f,.5f};
                    int normal = switch (face / 2) { case 0 -> 1; case 1 -> 2; default -> 0; };
                    xyz[normal] = face % 2;
                    if (variant.equals("control") || variant.equals("fast")) xyz[(normal + 1) % 3] = Math.nextUp(.5f);
                    if (variant.equals("interior")) xyz[normal] = .5f;
                    if (variant.equals("bucket")) w.useItem(t, 0, 42, 0, 0);
                    long block = MiningFeatures.pack(variant.equals("repeat") ? 1 : i, 63, 0);
                    w.place(t, variant.equals("offhand") ? 1 : 0, block, face, xyz[0], xyz[1], xyz[2], variant.equals("inside"), 1, i);
                }
                case "move.water_walk" -> {
                    int env = switch (variant) {
                        case "edge" -> i % 6 == 0 ? ENV_SUPPORT : 0;
                        case "boat" -> ENV_VEHICLE;
                        case "bubble" -> ENV_BUBBLE;
                        case "support" -> ENV_ENTITY_SUPPORT;
                        default -> 0;
                    };
                    if (variant.equals("bucket") && i % 12 == 0) w.useItem(t, 0, 100, 0, 0);
                    w.env(t, ENV_LIQUID | env);
                    w.move(t, true, i * .15, 64, 0, true, 0, 0, !variant.equals("control"), false);
                }
                case "move.high_jump" -> {
                    w.env(t, FLOOR);
                    boolean jump = i == 25;
                    w.move(t, true, 0, jump ? 64 + (active ? 1 + face * .1 : .42) : 64, 0,
                            false, 0, 0, !jump, false);
                }
                default -> {
                    if (key.equals("cmb.use_attack") && !variant.equals("spear") && !variant.equals("unknown")
                            && i % 20 == 0) w.useItem(t - 100, variant.equals("offhand") ? 1 : 0,
                                    variant.equals("shield") ? 99997 : 99998, 0, 0);
                    if (i % 4 == 1 && variant.equals("delay")) w.swing(t, 0);
                    if (i % 4 != 0) break;
                    boolean use = key.equals("cmb.use_attack") && !variant.equals("control");
                    boolean multi = key.equals("cmb.multi_target") && !variant.equals("control");
                    if (variant.equals("state") || variant.equals("spectator")) {
                        var st = new SessionWriter.State();
                        st.flags = ST_USING_ITEM;
                        if (variant.equals("spectator")) { st.gameMode = 3; st.flags |= ST_FLYING; }
                        w.state(t, st);
                    } else {
                        w.env(t, FLOOR | (use ? ENV_USING_ITEM : 0));
                        w.move(t, true, 0, 64, 0, false, 0, 0, true, false);
                    }
                    if (variant.equals("swap")) w.slot(t, (i / 4) % 2);
                    if (variant.equals("release")) w.action(t, 5, 0, 0, i, 0, 0, 1, 0);
                    var a = new SessionWriter.Attack();
                    a.ping = variant.equals("lag") ? 440 : 40;
                    a.targetId = 8;
                    a.distance = 2;
                    a.aimError = 10;
                    w.attack(t, a);
                    if (multi) {
                        if (variant.equals("batch")) w.tickEnd(t);
                        if (!variant.equals("same")) a.targetId++;
                        w.attack(t, a);
                    }
                    if (!key.equals("cmb.no_swing") || variant.equals("control")) w.swing(t, 0);
                }
            }
            w.tickEnd(t);
        }
        long interval = key.equals("world.place_center_hit") && !variant.equals("fast") ? 200 : 50;
        w.serverTick(START + 800 + count * interval);
        return ArgusLab.measure(TelemetryReader.readRaw(w.drain()), null, false, false);
    }

    @ParameterizedTest @ValueSource(strings = {"pkt.order_dups", "world.place_center_hit", "move.water_walk",
            "cmb.no_swing", "cmb.use_attack", "cmb.multi_target", "move.high_jump"})
    void isolatedSequencesProduceEvidenceOnlyOnStimulus(String key) throws IOException {
        for (String mode : List.of("positive", "control")) {
            var fs = probe(key, mode, 80, 1);
            var evidence = Scorer.score(fs, null, "probe", null, 0).evidenceByKey();
            assertEquals(mode.equals("positive"), evidence.containsKey(key), evidence.toString());
            for (String other : KEYS) if (!key.equals(other)) assertFalse(evidence.containsKey(other));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"legacy", "changed", "boat", "correction", "batch"})
    void lookPacketsNeedMatchingAnglesInOneClientTick(String mode) throws IOException {
        assertEquals(0, probe("pkt.order_dups", mode, 40, 0).acc("pkt.order_dups").num);
    }

    @ParameterizedTest @ValueSource(ints = {0,1,2,3,4,5})
    void orientedFaceCentersAndBoundaryControls(int face) throws IOException {
        for (String mode : List.of("positive","repeat","inside","interior","bucket","control","offhand")) {
            var a = probe("world.place_center_hit", mode, 16, face).acc("world.place_center_hit");
            assertEquals(mode.equals("positive") ? 13 : 0, a.num, mode);
        }
        for (String mode : List.of("positive", "control", "fast")) {
            var fs = probe("world.place_center_hit", mode, 120, face);
            var evidence = Scorer.score(fs, null, "pair", null, 0).evidenceByKey();
            assertEquals(mode.equals("fast"), evidence.containsKey("world.fast_place"));
            assertEquals(mode.equals("positive"), evidence.containsKey("world.place_center_hit"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"edge", "boat", "bubble", "bucket", "support"})
    void liquidNeedsContinuousUnsupportedClaims(String mode) throws IOException {
        assertEquals(0, probe("move.water_walk", mode, 60, 0).acc("move.water_walk").num);
    }

    @ParameterizedTest @ValueSource(strings = {"cmb.no_swing", "cmb.use_attack", "cmb.multi_target"})
    void attackSequencesRespectSwapsLatencyAndTickBoundaries(String key) throws IOException {
        for (String mode : List.of("legacy", "lag", "swap", "spear", "spectator"))
            assertEquals(0, probe(key, mode, 80, 0).acc(key).num, mode);
        switch (key) {
            case "cmb.no_swing" -> assertEquals(0, probe(key,"delay",80,0).acc(key).num);
            case "cmb.use_attack" -> {
                for (String mode : List.of("release", "shield", "unknown", "offhand"))
                    assertEquals(0, probe(key,mode,80,0).acc(key).num, mode);
                assertEquals(17, probe(key,"state",80,0).acc(key).num);
            }
            case "cmb.multi_target" -> {
                assertEquals(0, probe(key,"same",80,0).acc(key).num);
                assertEquals(0, probe(key,"batch",80,0).acc(key).num);
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"sleep", "noBed", "noClick", "otherBlock", "stale", "fullBlock", "depart"})
    void shortSleepNeedsMatchingBedAndInteraction(String mode) throws IOException {
        var w = writer();
        w.env(START, FLOOR);
        for (int tick = 0; tick < 40; tick++) {
            long t = START + tick * 50L;
            if (tick == (mode.equals("stale") ? 10 : 19) && !mode.equals("noClick")) {
                w.place(t, 0, MiningFeatures.pack(mode.equals("otherBlock") ? 1 : 3, 69, -4), 1,
                        .6f, mode.equals("fullBlock") ? 1 : .5625f, .3f, false, 0, 1);
            }
            if (tick == 22 && !mode.equals("noBed")) w.env(t, FLOOR | ENV_BED);
            double x = tick < 20 ? 1.69 : tick > 20 && mode.equals("depart") ? 4.90 : 4.51;
            w.move(t, true, x, tick < 20 ? 69 : tick == 20 ? 69.609 : 69.5625, -3.5, false, 0, 0, tick != 20, false);
            w.tickEnd(t);
        }
        assertEquals(mode.equals("sleep") ? 0 : 1, movement(w).acc("move.teleport").num);
    }

    @ParameterizedTest @ValueSource(strings = {"confirmed", "noFloor", "newHeight", "tooEarly"})
    void delayedFloorSampleConfirmsOnlyExistingContact(String mode) throws IOException {
        var w = writer();
        w.env(START, ENV_SUPPORT);
        w.move(START, true, 0, 64.2, 0, false, 0, 0, false, false);
        w.action(START, 0, 30, 1, 1, 1, mode.equals("tooEarly") ? 20 : 6.6f, 5, 1);
        w.tickEnd(START);
        w.move(START+50, true, 0, 64, 0, false, 0, 0, true, false);
        w.tickEnd(START+50);
        w.action(START+100, 2, 30, 1, 2, 1, 0, 5, 1);
        if (!mode.equals("noFloor")) w.env(START+100, FLOOR);
        w.move(START+100, true, 0, mode.equals("newHeight") ? 65 : 64, 0, false, 0, 0, true, false);
        var fs = new FeatureSet();
        WorldFeatures.analyze(TelemetryReader.readRaw(w.drain()),fs);
        assertEquals(mode.equals("confirmed") ? 0 : 1,fs.acc("mine.break_early").num);
    }
}
