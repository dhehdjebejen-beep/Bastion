package dev.bastionac.argus;

import dev.bastionac.core.CheckType;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.bastionac.argus.Signal.Kind.*;

class AlertLedgerTest {
    private static void append(CaseFile c, Signal.Kind kind, String text) {
        c.addSignal(new Signal(c.lastSignalAt + 1, null, null, kind, text));
    }

    @Test void singletonKeysStayBelowSaturationThroughTheFifthAlert() {
        var c = new CaseFile();
        for (var check : CheckType.values()) {
            append(c, ALERT, check.key + " VL 1.0");
            int n = c.signals.size();
            if (n <= 5) assertEquals(n * .25 + (n - 1) * .30, Argus.signalEvidence(c));
            else assertEquals(2.5, Argus.signalEvidence(c));
        }
    }

    @Test void repeatedPrefixesAndLegacyHeadersKeepTheRightAttribution() {
        var c = new CaseFile();
        append(c, ALERT, "attack VL 1.0");
        append(c, ALERT, " attackmore: 1.0");
        append(c, ALERT, "ATTACK\tVL 1.0");
        append(c, ALERT, "  attackmore");
        append(c, ALERT, "cps: attack");
        assertEquals(.5 * (1 + Math.log(2)) + .30, Argus.signalEvidence(c));
        var old = new CaseFile();
        append(old, ALERT, null);
        append(old, ALERT, ":empty");
        append(old, ALERT, "a".repeat(65));
        assertEquals(.25 * (1 + Math.log(3)), Argus.signalEvidence(old));
        append(old, ALERT, "a".repeat(64));
        assertEquals(.25 + .25 * Math.log(4), Argus.signalEvidence(old));
    }

    @Test void everyArrivalMatchesAnUnboundedInsertionOrderedReference() {
        var random = new Random(11442);
        var vocabulary = List.of("fly", "fastplace", "fastbreak", "speed", "timer", "angle", "xray", "reach");
        for (int size = 1; size <= vocabulary.size(); size++) {
            for (boolean chain : new boolean[]{false, true}) {
                var c = new CaseFile();
                if (chain) append(c, CHAIN_WATCH, "speed+timer");
                var visible = new ArrayDeque<String>();
                for (int n = 1; n <= 130; n++) {
                    String key = random.nextInt(4) == 0 ? "cps" : vocabulary.get(random.nextInt(size));
                    visible.add(key);
                    if (visible.size() > 60) visible.remove();
                    String text = random.nextBoolean() ? key + " VL 1.0" : " " + key.toUpperCase(Locale.ROOT) + ":test";
                    append(c, ALERT, text);
                    Map<String, Integer> counts = new LinkedHashMap<>();
                    for (String k : visible) if (!k.equals("cps")) counts.merge(k, 1, Integer::sum);
                    boolean retained = chain && n < 60;
                    double expected = retained ? .7 : 0;
                    for (int v : counts.values()) expected += .25 * Math.min(2.5, 1 + Math.log(v));
                    expected += Math.min(1.2, .30 * Math.max(0, counts.size() - (retained ? 2 : 1)));
                    assertEquals(Math.min(2.5, expected), Argus.signalEvidence(c));
                }
            }
        }
    }
}
