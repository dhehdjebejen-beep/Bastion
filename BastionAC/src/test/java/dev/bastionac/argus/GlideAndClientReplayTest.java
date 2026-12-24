package dev.bastionac.argus;

import dev.bastionac.argus.features.ClientFeatures;
import dev.bastionac.argus.features.ElytraFeatures;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.checks.ElytraChecks;
import dev.bastionac.config.ACConfig;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static dev.bastionac.telemetry.TelemetryFormat.ENV_GLIDING;
import static org.junit.jupiter.api.Assertions.*;

class GlideAndClientReplayTest {
    private static final long START = 10000;
    private static final List<String> LISTED = List.of("meteor-client:main");

    private static SessionWriter writer() {
        var w = new SessionWriter("u", "test", START, "test", 1L << 24);
        w.header("{\"start\":10000,\"protocol\":-1,\"signedProtocol\":true}");
        return w;
    }

    private static FeatureSet glide(SessionData data) {
        assertFalse(data.truncated);
        var fs = new FeatureSet();
        ElytraFeatures.analyze(data, fs);
        return fs;
    }

    private static Scorer.Result score(FeatureSet fs) {
        return Scorer.score(fs, null, "u", new Calibration(), 0);
    }

    @Test
    void lookOnlyPacketsBreakBothVelocitiesButValidTriplesStillCount() throws Exception {
        var w = writer();
        w.env(START, ENV_GLIDING);
        double y = 240, z = 0;
        double[] v = {0,-.1,.52};
        for (int i = 0; i < 810; i++) {
            v = ElytraChecks.calcGlidingVelocity(0, v[1], v[2], 0, 0, .08);
            y += v[1];
            z += v[2];
            w.move(START+50L*i, i%4 != 0, 0, y, z, true, 0, 0, false, false);
        }
        var fs = glide(TelemetryReader.readRaw(w.drain()));
        for (String key : List.of("elytra.pred_offset", "elytra.energy_gain")) {
            var value = fs.value(Features.spec(key));
            assertEquals(200, value.support());
            assertEquals(0, value.value());
        }
        assertEquals(CaseFile.Verdict.CLEAN, Argus.verdictOf(score(fs), new ACConfig.ArgusCfg()));
    }

    @Test
    void deceleratingClimbIsNotAContinuousEnergyGain() throws Exception {
        var w = writer();
        w.env(START, ENV_GLIDING);
        double y = 60;
        for (int i = 0; i < 55; i++) {
            y += 1.3 - i*.02;
            w.move(START+50L*i, true, 0, y, .3*i, true, 0, 0, false, false);
        }
        var value = glide(TelemetryReader.readRaw(w.drain())).value(Features.spec("elytra.energy_gain"));
        assertEquals(47, value.support());
        assertEquals(0, value.value());
    }

    @Test
    void croppedGlideUsesPrefixGravityAndNeverBorrowsAFutureState() throws Exception {
        var w = writer();
        w.env(START, ENV_GLIDING);
        double y = 300, z = 0;
        double[] v = {0,-.1,.52};
        for (int i = 0; i < 360; i++) {
            long t = START+50L*i;
            double g = i >= 120 && i < 300 ? .16 : .08;
            if (i == 120 || i == 300) {
                var st = new SessionWriter.State();
                st.gravity = (float) g;
                w.state(t, st);
            }
            v = ElytraChecks.calcGlidingVelocity(0, v[1], v[2], 0, 0, g);
            y += v[1];
            z += v[2];
            w.move(t, true, 0, y, z, true, 0, 0, false, false);
        }
        byte[] bytes = w.drain();
        for (int first : new int[]{0,150}) {
            var fs = glide(TelemetryReader.readRaw(bytes, START+50L*first, Long.MAX_VALUE));
            var v1 = fs.value(Features.spec("elytra.pred_offset"));
            assertEquals(352-first, v1.support());
            assertEquals(0, v1.value());
        }
    }

    @Test
    void unrelatedUsesDoNotEraseRocketlessFlight() throws Exception {
        var w = writer();
        w.env(START, ENV_GLIDING);
        for (int i = 0; i < 810; i++) {
            long t = START+50L*i;
            if (i%70 == 0) w.useItem(t, 0, 1, 0, 0);
            w.move(t, true, 0, 160, .52*i, true, 0, 0, false, false);
        }
        var result = score(glide(TelemetryReader.readRaw(w.drain())));
        assertTrue(result.score() >= .95);
        assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(result, new ACConfig.ArgusCfg()));
    }

    @Test
    void declarationsAreWindowedButPrefixProtocolIsConnectionContext() throws Exception {
        var w = writer();
        w.client(START, "vanilla", 767, "ru_ru", 8, 0, 0, 0, LISTED);
        w.move(START+50, true, 0, 64, 0, true, 0, 0, true, false);
        w.client(START+100, "vanilla", 774, "ru_ru", 8, 0, 0, 0, LISTED);
        byte[] bytes = w.drain();
        var middle = TelemetryReader.readRaw(bytes, START+1, START+99);
        assertEquals(767, middle.protocol);
        assertNull(middle.brand);
        assertTrue(middle.channels.isEmpty());
        var fs = new FeatureSet();
        ClientFeatures.analyze(middle, fs);
        assertFalse(fs.has("cli.cheat_channel"));
        for (long t : new long[]{START, START+100}) {
            var edge = new FeatureSet();
            ClientFeatures.analyze(TelemetryReader.readRaw(bytes, t, t), edge);
            var result = score(edge);
            assertTrue(result.score() >= .95);
            assertEquals(CaseFile.Verdict.GUILTY, Argus.verdictOf(result, new ACConfig.ArgusCfg()));
        }
    }

    @Test
    void aTruncatedClientRecordCannotMixNewBrandWithPreviousChannels() throws Exception {
        var w = writer();
        w.client(START, "fabric", 774, "ru_ru", 8, 0, 0, 0, LISTED);
        w.client(START+10, "vanilla", 774, "ru_ru", 8, 0, 0, 0, List.of("minecraft:brand"));
        byte[] bytes = w.drain();
        var data = TelemetryReader.readRaw(Arrays.copyOf(bytes, bytes.length-2));
        assertTrue(data.truncated);
        assertEquals("fabric", data.brand);
        assertEquals(LISTED, data.channels);
        assertEquals(START, data.lastT);
    }

    @Test
    void reconnectDoesNotEraseADeclarationOrJoinUnrelatedClientFlags() throws Exception {
        var first = writer();
        first.client(START, "fabric", 774, "ru_ru", 8, 0, 0, 0, LISTED);
        first.client(START+1, "fabric", 774, "ru_ru", 8, 0, 0, 0, List.of());
        var second = writer();
        second.client(START+200, "vanilla", 774, "ru_ru", 8, 0, 0, 0, List.of("fabric:example"));
        var fs = new FeatureSet();
        var finding = ClientFeatures.analyze(List.of(TelemetryReader.readRaw(first.drain()),
                TelemetryReader.readRaw(second.drain())), fs);
        assertEquals("fabric", finding.snapshot().brand());
        assertEquals("meteor-client:main", finding.cheatChannel());
        var result = score(fs);
        assertFalse(result.evidenceByKey().containsKey("cli.brand_spoof"));
        assertTrue(result.score() >= .75);
        assertEquals(CaseFile.Verdict.SUSPECT, Argus.verdictOf(result, new ACConfig.ArgusCfg()));
    }
}
