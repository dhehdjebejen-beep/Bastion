package dev.bastionac.core;

import dev.bastionac.config.ACConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IncidentFixes2611Test {

    private static final class FakePlayer implements AttackChainDetector.ServerPlayerEntityLike {
        final UUID uuid = UUID.randomUUID();
        final String name;
        FakePlayer(String name) { this.name = name; }
        @Override public UUID uuid() { return uuid; }
        @Override public String name() { return name; }
    }

    @Test
    void distinctProbeBurstTriggersEarlyArmWithoutRaisingVerdict() {
        AttackChainDetector.forgetAllForTests();
        AttackChainDetector.configure(60, 2, 3, 60, 2, List.of());
        FakePlayer p = new FakePlayer("ProbeTester");

        AttackChainDetector.probe(p, "fly", "highjump 2.2");
        AttackChainDetector.Chain c = AttackChainDetector.chainOf(p.uuid());
        assertNotNull(c);
        assertEquals(0L, c.lastProbeBurstAt, "one probe kind must not open an early burst");

        AttackChainDetector.probe(p, "speed", "vl 5.2");
        assertTrue(c.lastProbeBurstAt > 0L, "two distinct probe kinds inside window arm PROBE_BURST");
        assertEquals(AttackChainDetector.Verdict.NONE, c.verdict(), "probes never create a chain verdict or ban");
    }

    @Test
    void v20MigrationTightensOldArgusDefaultsAndPreservesCustomTuning(@TempDir Path dir) throws Exception {
        Path defaultFile = dir.resolve("default-v19.json");
        Files.writeString(defaultFile, """
                {
                  "general": { "configVersion": 19 },
                  "argus": { "deadlineMinutes": 15 },
                  "proactive": { "banMinMinutes": 3, "reanalyzeSeconds": 30 }
                }
                """, StandardCharsets.UTF_8);
        ACConfig migrated = ACConfig.loadOrCreate(defaultFile, w -> {});
        assertEquals(ACConfig.CONFIG_VERSION, migrated.general.configVersion);
        assertEquals(7, migrated.argus.deadlineMinutes);
        assertEquals(1.5, migrated.proactive.banMinMinutes, 1e-6);
        assertEquals(15, migrated.proactive.reanalyzeSeconds);
        assertEquals(45, migrated.proactive.evasionQuarantineMinutes);
        assertEquals(1, migrated.argus.extremeGuiltyMinStepIndex);

        Path customFile = dir.resolve("custom-v19.json");
        Files.writeString(customFile, """
                {
                  "general": { "configVersion": 19 },
                  "argus": { "deadlineMinutes": 25 },
                  "proactive": { "banMinMinutes": 5, "reanalyzeSeconds": 45 }
                }
                """, StandardCharsets.UTF_8);
        ACConfig custom = ACConfig.loadOrCreate(customFile, w -> {});
        assertEquals(25, custom.argus.deadlineMinutes, "custom admin deadline stays intact");
        assertEquals(5.0, custom.proactive.banMinMinutes, 1e-6, "custom admin banMinMinutes stays intact");
        assertEquals(45, custom.proactive.reanalyzeSeconds, "custom admin reanalyzeSeconds stays intact");
    }

    @Test
    void highWatchArmsEnforcementExpiresAndEscalatesBanStep() {
        UUID alt = UUID.randomUUID();
        long now = 10_000_000L;
        Proactive.clear(alt);

        assertTrue(Proactive.markHighWatch(alt, "MainAccount", 1, 120, now));
        assertFalse(Proactive.markHighWatch(alt, "MainAccount", 1, 120, now + 5_000L), "refresh is not fresh");
        assertTrue(Proactive.isEnforced(alt, now + 10_000L));
        assertTrue(Proactive.isHighWatch(alt, now + 10_000L));

        int step = BanManager.effectiveStepIndex(alt, 0, 0, now + 10_000L);
        assertEquals(2, step, "inherits banned account count + 1");
        ACConfig cfg = ACConfig.defaults();
        assertEquals(1440, BanManager.banMinutes(step, cfg.punishment.heavyBanStepsMinutes));

        assertFalse(Proactive.isHighWatch(alt, now + 120 * 60_000L + 6_000L));
        Proactive.markHighWatch(alt, "MainAccount", 1, 60, now);
        Proactive.clear(alt);
        assertFalse(Proactive.isHighWatch(alt, now));
        assertFalse(Proactive.isEnforced(alt, now));
    }

    @Test
    void antiEvasionLinkThresholdRespectsTrustedAndAlt() {
        assertFalse(AntiEvasion.shouldArmHighWatch("CONFIRMED", 145, "TRUSTED", 80));
        assertTrue(AntiEvasion.shouldArmHighWatch("POSSIBLE", 55, "ALT", 80));
        assertTrue(AntiEvasion.shouldArmHighWatch("LIKELY", 85, "NEW", 80));
        assertFalse(AntiEvasion.shouldArmHighWatch("POSSIBLE", 55, "NEW", 80));
    }
}
