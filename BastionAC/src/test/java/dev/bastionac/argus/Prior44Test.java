package dev.bastionac.argus;

import com.google.gson.JsonParser;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.config.ACConfig;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class Prior44Test {
    @Test void everyKeyIsExplicitAndWithinTheLoaderBounds() throws Exception {
        var expected = new TreeSet<>(Features.ALL.keySet());
        expected.add(Calibration.SIG);
        try (var stream = getClass().getResourceAsStream("/bastionac/argus-prior.json")) {
            assertNotNull(stream);
            var doc = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals("lab-4.4", doc.get("version").getAsString());
            var weights = doc.getAsJsonObject("weights");
            assertEquals(expected, weights.keySet());
            for (String key : expected) {
                var v = weights.getAsJsonPrimitive(key);
                assertTrue(v.isNumber() && v.getAsDouble() >= Calibration.MIN_WEIGHT
                        && v.getAsDouble() <= Calibration.MAX_WEIGHT, key);
                assertEquals(v.getAsDouble(), Calibration.Prior.get().weight(key), key);
            }
        }
    }

    @Test void missingPriorVersionRequiresMigration(@TempDir Path dir) throws Exception {
        var path = Files.writeString(dir.resolve("old.json"), "{\"weights\":{}}");
        assertFalse(Calibration.load(path).onCurrentPrior());
        Files.writeString(path, new Calibration().toJson());
        assertTrue(Calibration.load(path).onCurrentPrior());
    }

    @Test void cadenceIsNotCountedAgainAsAnIndependentSignal() {
        var c = new CaseFile();
        var id = java.util.UUID.randomUUID();
        c.addSignal(new Signal(1000, id, "p", Signal.Kind.ALERT, "cps: 20"));
        assertEquals(0, Argus.signalEvidence(c));
        for (int i=1; i<100; i++) c.addSignal(new Signal(1000+i, id, "p", Signal.Kind.ALERT, "CPS VL 12"));
        assertEquals(0, Argus.signalEvidence(c));
        c.addSignal(new Signal(2000, id, "p", Signal.Kind.ALERT, "speed VL 5.0"));
        assertEquals(.25, Argus.signalEvidence(c), 1e-10);
        assertEquals(0, Analysis.telemetryFlagEvidence(java.util.Map.of("CPS", 30, "speed", 5)));
    }

    @Test void cadenceCannotCompoundWithItselfOrPromoteAnotherFinding() {
        var cal = new Calibration();
        var fs = new FeatureSet();
        for (int i=0; i<100; i++) {
            fs.sample("cmb.click_rhythm", 80);
            fs.sample("cmb.oscillator", 1);
            fs.sample("cmb.farm_rate", 35);
        }
        for (String key : Features.ALL.keySet()) if (Scorer.reviewOnly(key)) cal.weights.put(key, Calibration.MAX_WEIGHT);
        var result = Scorer.score(fs, null, "user", cal, 2.5);
        assertEquals(CaseFile.Verdict.SUSPECT, Argus.verdictOf(result, new ACConfig.ArgusCfg()));
        assertTrue(result.score() < new ACConfig.ProactiveCfg().enforceScore);
        assertEquals(0, result.strong());
        assertFalse(result.hardHit());
        var independent = new FeatureSet();
        independent.perHour("move.vert_teleport", 20, 1);
        var before = Scorer.score(independent,null,"user",cal,0);
        independent.merge(fs);
        var after = Scorer.score(independent,null,"user",cal,0);
        assertTrue(before.hardHit());
        assertEquals(before.score(),after.score(),1e-12);
        assertEquals(before.strong(),after.strong());
    }
}
