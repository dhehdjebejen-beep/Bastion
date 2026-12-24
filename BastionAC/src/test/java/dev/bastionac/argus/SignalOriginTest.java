package dev.bastionac.argus;

import dev.bastionac.core.CheckType;
import dev.bastionac.telemetry.SessionWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.bastionac.argus.Signal.Kind.*;
import static dev.bastionac.telemetry.TelemetryFormat.ACT_KICK;
import static dev.bastionac.telemetry.TelemetryFormat.ACT_SIGNAL;
import static org.junit.jupiter.api.Assertions.*;

class SignalOriginTest {
    private static final UUID ID = new UUID(0, 19);

    private static void add(CaseFile c, Signal.Kind kind, String detail) {
        c.addSignal(new Signal(c.lastSignalAt + 1, ID, "sample", kind, detail));
    }

    @Test void onlyIndependentSignalDetailsContributeToTheLogit() {
        var c = new CaseFile();
        add(c, ALERT, "timer VL 4.0: late");
        add(c, ALERT, "speed VL 6.0: distance");
        double original = Argus.signalEvidence(c);
        assertEquals(.8, original, 1e-12);
        add(c, ALERT, "  CPS:20");
        add(c, ALERT, "AutoClick VL 4.0: repeat");
        add(c, AC_KICK, "cps");
        add(c, PROBE_BURST, "cps+autoclick");
        add(c, CHAIN_WATCH, "timer + CPS");
        add(c, CHAIN_BURNED, "speed+AutoClick+timer");
        assertEquals(original, Argus.signalEvidence(c));
        add(c, CHAIN_WATCH, "speed+timer");
        assertEquals(1.2, Argus.signalEvidence(c), 1e-12);
        assertEquals(2, c.count(CHAIN_WATCH));
        assertEquals(4, c.count(ALERT));
    }

    @Test void aLifetimeCountCannotResurrectAnEvictedKickOrChain() {
        var c = new CaseFile();
        add(c, CHAIN_WATCH, "cps");
        add(c, AC_KICK, "cps");
        assertEquals(0, Argus.signalEvidence(c));
        for (int i=0; i<6000; i++) add(c, ALERT, "autoclick VL 4.0: rate");
        assertEquals(0, Argus.signalEvidence(c));
        add(c, AC_KICK, "speed");
        assertEquals(1.6, Argus.signalEvidence(c));
        assertEquals(2, c.count(AC_KICK));
        assertEquals(60, c.signals.size());
    }

    @Test void checkNamesAreNotSubstringsOfFreeText() {
        for (CheckType k : CheckType.values()) {
            boolean independent = k != CheckType.CPS && k != CheckType.AUTOCLICK;
            assertEquals(independent, Analysis.independentKick("кик по проверке " + k.key));
            assertEquals(independent, Analysis.independentKick("kick by check " + k.key));
        }
        assertFalse(Analysis.independentKick(null));
        assertFalse(Analysis.independentKick("kick by check speed + cps"));
        assertFalse(Analysis.independentKick("text: kick by check speed"));
        var c = new CaseFile();
        add(c, ALERT, "autoaction VL 4.0: cps + autoclick");
        add(c, PROBE_BURST, "phase+timer");
        assertEquals(.45, Argus.signalEvidence(c));
    }

    private static double replay(Path path, String reason, String key) throws Exception {
        long start = 1_700_000_000_000L;
        var w = new SessionWriter(ID.toString(), "sample", start, "test", 1L << 20);
        w.header("{\"uuid\":\"" + ID + "\",\"name\":\"sample\",\"start\":" + start + ",\"protocol\":776}");
        for (int i=1; i<=3; i++) {
            w.tickEnd(start + 50*i);
            w.flag(start + 50*i, "speed", 3, "sample");
        }
        w.acAction(start + 175, ACT_SIGNAL, "kick by check fly");
        w.acAction(start + 200, ACT_KICK, reason);
        try (var stream = new GZIPOutputStream(Files.newOutputStream(path))) { stream.write(w.drain()); }
        var c = new CaseFile();
        add(c, AC_KICK, key);
        var in = new Analysis.Input();
        in.uuid = ID.toString(); in.name = "sample"; in.file = path;
        in.signalEvidence = Argus.signalEvidence(c);
        var out = Analysis.run(in, new Baselines(), new Calibration());
        assertNull(out.error);
        assertEquals(1, out.files.size());
        assertEquals(3, out.flags);
        return out.result.signalEvidence();
    }

    @Test void kickAttributionSurvivesTheCompleteTelemetryPath(@TempDir Path dir) throws Exception {
        Path p = dir.resolve("origin.btl.gz");
        assertEquals(0, replay(p, "кик по проверке cps", "cps"));
        assertEquals(0, replay(p, "kick by check autoclick", "autoclick"));
        assertEquals(1.6 + .25*(1+Math.log(3)), replay(p, "кик по проверке speed", "speed"), 1e-12);
    }
}
