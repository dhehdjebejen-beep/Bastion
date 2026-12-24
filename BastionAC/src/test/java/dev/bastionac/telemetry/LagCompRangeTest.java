package dev.bastionac.telemetry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The round-trip range the reach check may compensate for (3.1.2). */
class LagCompRangeTest {

    @Test
    void noTransactionsYetMeansVanillaLatency() {
        assertArrayEquals(new int[]{120, 120}, Telemetry.lagCompRange(120, new int[]{-1, -1, -1}));
    }

    @Test
    void heldBackKeepAlivesDoNotStretchIt() {
        // PingSpoof: keep-alives claim 900 ms, the game packets come back in 40.
        assertArrayEquals(new int[]{40, 90}, Telemetry.lagCompRange(900, new int[]{40, 40, 40}));
    }

    @Test
    void aRealSpikeIsNotCutOffBySmoothedKeepAlives() {
        // A mobile spike to 400 ms that the 15-second keep-alive average (80) has not caught up with.
        assertArrayEquals(new int[]{80, 400}, Telemetry.lagCompRange(80, new int[]{400, 90, 85}));
    }

    @Test
    void jitterGivesTheWholeRecentRange() {
        assertArrayEquals(new int[]{150, 380}, Telemetry.lagCompRange(380, new int[]{150, 350, 260}));
    }

    @Test
    void measuredPingUsesFreshTransactionBeforeKeepAliveArrives() {
        assertEquals(64, Telemetry.measuredPing(64, 10_000L, 0, 12_000L));
        assertEquals(85, Telemetry.measuredPing(-1, 0L, 85, 12_000L));
        assertEquals(90, Telemetry.measuredPing(64, 10_000L, 90, 90_000L));
    }

    @Test
    void overlappingInFlightPingsMatchTheirOwnRtt() {
        Telemetry.Track tr = new Telemetry.Track();
        tr.recordPingSent(101, 1_000L);
        tr.recordPingSent(102, 1_500L);
        assertTrue(tr.hasInflightPing(101));
        assertTrue(tr.hasInflightPing(102));
        assertEquals(620, tr.consumePong(101, 1_620L));
        assertEquals(650, tr.consumePong(102, 2_150L));
        assertEquals(-1, tr.consumePong(101, 2_200L));
        assertFalse(tr.hasInflightPing(101));
        assertFalse(tr.hasInflightPing(102));
    }

    @Test
    void inFlightRingEvictsOnlyOldestSlots() {
        Telemetry.Track tr = new Telemetry.Track();
        for (int i = 0; i < Telemetry.Track.IN_FLIGHT + 2; i++) {
            tr.recordPingSent(1000 + i, 1_000L + i * 100L);
        }
        assertFalse(tr.hasInflightPing(1000));
        assertFalse(tr.hasInflightPing(1001));
        assertEquals(-1, tr.consumePong(1000, 3_000L));
        for (int i = 2; i < Telemetry.Track.IN_FLIGHT + 2; i++) {
            assertTrue(tr.hasInflightPing(1000 + i));
            assertEquals(3_000L - (1_000L + i * 100L), tr.consumePong(1000 + i, 3_000L));
        }
    }

    @Test
    void adaptivePingIntervalHalvesDuringCombatOnly() {
        assertEquals(10, Telemetry.adaptivePingInterval(20, 500L, 450L));
        assertEquals(20, Telemetry.adaptivePingInterval(20, 500L, 300L));
        assertEquals(0, Telemetry.adaptivePingInterval(0, 500L, 450L));
    }
}
