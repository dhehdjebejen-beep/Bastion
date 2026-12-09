package dev.bastionac.argus;

import dev.bastionac.argus.features.Features;
import dev.bastionac.config.ACConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArgusFixes2611Test {

    private static Scorer.Result scoreResult(double score, boolean hardHit) {
        return new Scorer.Result(List.of(), Map.of(), 0.0, 0.0, score, hardHit ? 1 : 2, hardHit, true);
    }

    private static CaseFile sampleCase() {
        CaseFile c = new CaseFile();
        c.id = "T1";
        c.uuid = UUID.randomUUID().toString();
        c.name = "TestPlayer";
        c.dataMinutes = 1.2;
        return c;
    }

    @Test
    void multiAlertConvergenceCountsAsImmediateSolidGround() {
        ACConfig.ArgusCfg cfg = new ACConfig.ArgusCfg();
        CaseFile c = sampleCase();
        UUID u = UUID.fromString(c.uuid);
        c.addSignal(new Signal(1_000L, u, c.name, Signal.Kind.ALERT, "groundspoof VL 6.0: air"));
        c.addSignal(new Signal(2_000L, u, c.name, Signal.Kind.ALERT, "fly VL 6.0: rise"));

        assertFalse(Argus.multiAlertGround(scoreResult(0.995, false), c, cfg), "two alerts alone stay below threshold");

        c.addSignal(new Signal(3_000L, u, c.name, Signal.Kind.ALERT, "speed VL 6.3: sprint"));
        assertEquals(3, Argus.distinctAlertChecks(c));
        assertTrue(Argus.multiAlertGround(scoreResult(0.995, false), c, cfg));
        assertTrue(Argus.solidGround(scoreResult(0.995, false), c, cfg));
        assertFalse(Argus.multiAlertGround(scoreResult(0.96, false), c, cfg), "below extreme score still waits");
    }

    @Test
    void chainWatchWithExtremeScoreAlsoQualifiesAsMultiAlertGround() {
        ACConfig.ArgusCfg cfg = new ACConfig.ArgusCfg();
        CaseFile c = sampleCase();
        UUID u = UUID.fromString(c.uuid);
        c.addSignal(new Signal(1_000L, u, c.name, Signal.Kind.CHAIN_WATCH, "groundspoof+fly"));

        assertTrue(Argus.multiAlertGround(scoreResult(0.998, false), c, cfg));
    }

    @Test
    void confidentAndExtremeGuiltyScoresEscalateInitialBanTier() {
        ACConfig.ArgusCfg cfg = new ACConfig.ArgusCfg();
        ACConfig.Punishment p = new ACConfig.Punishment();

        CaseFile soft = sampleCase();
        soft.score = 0.96;
        assertFalse(Argus.isHeavyVerdict(soft, cfg));
        assertEquals(0, Argus.minBanStepIndex(soft, cfg));
        assertEquals(15, dev.bastionac.core.BanManager.banMinutes(Argus.minBanStepIndex(soft, cfg), p.banStepsMinutes));

        CaseFile confident = sampleCase();
        confident.score = 0.991;
        assertTrue(Argus.isHeavyVerdict(confident, cfg));
        assertEquals(0, Argus.minBanStepIndex(confident, cfg));
        assertEquals(60, dev.bastionac.core.BanManager.banMinutes(Argus.minBanStepIndex(confident, cfg), p.heavyBanStepsMinutes));

        CaseFile extreme = sampleCase();
        extreme.score = 0.995;
        assertTrue(Argus.isHeavyVerdict(extreme, cfg));
        assertEquals(1, Argus.minBanStepIndex(extreme, cfg));
        assertEquals(360, dev.bastionac.core.BanManager.banMinutes(Argus.minBanStepIndex(extreme, cfg), p.heavyBanStepsMinutes));
    }

    @Test
    void physicalHardHitStillCountsAsHeavyEvenBelowConfidentThreshold() {
        ACConfig.ArgusCfg cfg = new ACConfig.ArgusCfg();
        CaseFile hard = sampleCase();
        hard.score = 0.96;
        CaseFile.FeatureRow row = new CaseFile.FeatureRow();
        Features.Spec hardSpec = Features.ALL.values().stream().filter(Features.Spec::hard).findFirst().orElseThrow();
        row.key = hardSpec.key();
        row.evidence = 3.0;
        hard.features.add(row);

        assertTrue(Argus.isHeavyVerdict(hard, cfg));
    }

    @Test
    void weakGcdAloneDoesNotTriggerProactiveEnforcement() {
        Features.Spec gcd = Features.ALL.get("cmb.gcd_off");
        Features.Spec hitbox = Features.ALL.get("cmb.hitbox_miss");
        Scorer.Row gcdRow = new Scorer.Row(gcd, 0.816, 849, 0.0, 0.08, 10.2, 2.33, "norm");
        Scorer.Result onlyGcd = new Scorer.Result(List.of(gcdRow), Map.of(), 2.33, 1.4, 0.988, 1, false, true);
        assertTrue(Argus.onlyWeakGcdSuspect(onlyGcd));

        Scorer.Row combatRow = new Scorer.Row(hitbox, 0.15, 60, 0.02, 0.05, 5.0, 1.1, "norm");
        Scorer.Result withCombat = new Scorer.Result(List.of(gcdRow, combatRow), Map.of(), 3.43, 1.4, 0.995, 2, false, true);
        assertFalse(Argus.onlyWeakGcdSuspect(withCombat));
    }
}
