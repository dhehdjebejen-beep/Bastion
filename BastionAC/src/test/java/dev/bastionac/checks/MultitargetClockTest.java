package dev.bastionac.checks;

import dev.bastionac.core.PlayerData;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for MULTITARGET clock alignment (Fix 1):
 * recordTargetAndCountOffLook, recentTargetSpread and distinctRecentTargets
 * must all query the same targetClock (client ticks when ClientTickEnd is seen).
 */
class MultitargetClockTest {

    @Test
    void detectsMultitargetWhenServerTickFarExceedsClientArrivalTicks() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "aura");
        d.sendsTickEnd = true;
        long serverTick = 500_000L;

        d.currentArrivalTicks = 100L;
        assertNull(CombatChecks.checkMultitarget(d, 10, serverTick, false, 0f));

        d.currentArrivalTicks = 101L;
        assertNull(CombatChecks.checkMultitarget(d, 20, serverTick + 1, false, 90f));

        d.currentArrivalTicks = 102L;
        CombatChecks.MultitargetResult res = CombatChecks.checkMultitarget(d, 30, serverTick + 2, true, 180f);
        assertNotNull(res, "MULTITARGET must trigger when serverTick >> clientArrivalTicks");
        assertEquals(3, res.distinct());
        assertEquals(2, res.offLook());
        assertTrue(res.spread() >= 180.0 - 1e-6);
    }

    @Test
    void doesNotTriggerOnLagBurstSpanningManyClientTicks() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "laggy");
        d.sendsTickEnd = true;
        long serverTick = 500_000L;

        // Three hits delivered on the exact same server tick, but 10 client ticks apart.
        d.currentArrivalTicks = 100L;
        assertNull(CombatChecks.checkMultitarget(d, 10, serverTick, false, 0f));

        d.currentArrivalTicks = 110L;
        assertNull(CombatChecks.checkMultitarget(d, 20, serverTick, false, 90f));

        d.currentArrivalTicks = 120L;
        assertNull(CombatChecks.checkMultitarget(d, 30, serverTick, false, 180f));
    }

    @Test
    void fallsBackToServerTickWhenClientDoesNotSendTickEnd() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "legacy");
        d.sendsTickEnd = false;
        long serverTick = 12_345L;

        assertNull(CombatChecks.checkMultitarget(d, 1, serverTick, false, 0f));
        assertNull(CombatChecks.checkMultitarget(d, 2, serverTick + 1, false, 120f));
        CombatChecks.MultitargetResult res = CombatChecks.checkMultitarget(d, 3, serverTick + 2, false, -120f);
        assertNotNull(res);
        assertEquals(3, res.distinct());
        assertEquals(3, res.offLook());
    }

    @Test
    void clockSwitchFromServerToClientDoesNotRetainStaleFutureTimestamps() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "switcher");
        d.sendsTickEnd = false;
        // Recorded on serverTick = 500_000
        assertNull(CombatChecks.checkMultitarget(d, 1, 500_000L, false, 0f));
        assertNull(CombatChecks.checkMultitarget(d, 2, 500_001L, false, 120f));

        // Now ClientTickEnd arrives: targetClock drops to 5
        d.sendsTickEnd = true;
        d.currentArrivalTicks = 4L;
        assertNull(CombatChecks.checkMultitarget(d, 3, 500_002L, false, -120f),
                "stale server-tick entries ahead of targetClock must not count in the client-tick window");
    }
}
