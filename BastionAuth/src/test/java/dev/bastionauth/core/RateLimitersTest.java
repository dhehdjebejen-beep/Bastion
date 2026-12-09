package dev.bastionauth.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimitersTest {

    @Test
    void slidingWindowBlocksOverLimitAndRecovers() {
        RateLimiters.SlidingWindow window = new RateLimiters.SlidingWindow(60_000, 3);
        long t = 1_000_000;
        assertTrue(window.tryAcquire("ip", t));
        assertTrue(window.tryAcquire("ip", t + 1));
        assertTrue(window.tryAcquire("ip", t + 2));
        assertFalse(window.tryAcquire("ip", t + 3));
        assertTrue(window.tryAcquire("other", t + 3)); // independent keys
        assertTrue(window.tryAcquire("ip", t + 61_000)); // window expired
    }

    @Test
    void recordAndCountCountsWithinWindow() {
        RateLimiters.SlidingWindow window = new RateLimiters.SlidingWindow(10_000, 5);
        long t = 5_000_000;
        assertEquals(1, window.recordAndCount("k", t));
        assertEquals(2, window.recordAndCount("k", t + 1000));
        assertEquals(3, window.recordAndCount("k", t + 2000));
        assertEquals(1, window.recordAndCount("k", t + 20_000));
    }

    @Test
    void tempBlocksExpire() {
        RateLimiters.TempBlocks blocks = new RateLimiters.TempBlocks();
        long t = 42_000_000;
        blocks.block("ip", t + 5000);
        assertTrue(blocks.isBlocked("ip", t));
        assertEquals(5000, blocks.remainingMillis("ip", t));
        assertFalse(blocks.isBlocked("ip", t + 5001));
        assertFalse(blocks.isBlocked("never-blocked", t));
    }

    @Test
    void tempBlocksKeepLongestExpiry() {
        RateLimiters.TempBlocks blocks = new RateLimiters.TempBlocks();
        blocks.block("ip", 10_000);
        blocks.block("ip", 5_000); // shorter block must not shrink the existing one
        assertEquals(10_000, blocks.remainingMillis("ip", 0));
    }

    @Test
    void cleanupDropsStaleEntries() {
        RateLimiters.SlidingWindow window = new RateLimiters.SlidingWindow(1_000, 2);
        long t = 77_000_000;
        window.recordAndCount("a", t);
        window.cleanup(t + 10_000);
        assertEquals(1, window.recordAndCount("a", t + 10_001));

        RateLimiters.TempBlocks blocks = new RateLimiters.TempBlocks();
        blocks.block("b", t + 100);
        blocks.cleanup(t + 200);
        assertFalse(blocks.isBlocked("b", t + 150)); // already cleaned
    }

    @Test
    void dualWindowBlocksSixRapidRegistrationsAndRespectsShortAndLongWindows() {
        long min = 60_000L;
        RateLimiters.DualWindowRegistrationLimiter limiter =
                new RateLimiters.DualWindowRegistrationLimiter(true, 2, 10 * min, 3, 60 * min);
        long t0 = 10_000_000L;

        // First 2 registrations in a minute succeed; 3rd..6th are blocked by short window (10 min).
        assertEquals(0L, limiter.tryAcquireWaitMillis("ip1", t0));
        assertEquals(0L, limiter.tryAcquireWaitMillis("ip1", t0 + 10_000L));
        for (int i = 2; i < 6; i++) {
            long wait = limiter.tryAcquireWaitMillis("ip1", t0 + i * 10_000L);
            assertTrue(wait > 0L, "registration #" + (i + 1) + " should be blocked");
        }
        // Independent IP is unaffected.
        assertEquals(0L, limiter.tryAcquireWaitMillis("ip2", t0 + 30_000L));

        // After 10 min from t0, 3rd registration is allowed.
        assertEquals(0L, limiter.tryAcquireWaitMillis("ip1", t0 + 10 * min));

        // 4th registration at t0 + 25 min is under short limit (1 in last 10m),
        // but blocked by long limit (3 in last 60m) with wait = (t0 + 60m) - (t0 + 25m) = 35m.
        assertEquals(35 * min, limiter.tryAcquireWaitMillis("ip1", t0 + 25 * min));

        // At t0 + 60 min, the first registration expires from the long window -> allowed.
        assertEquals(0L, limiter.tryAcquireWaitMillis("ip1", t0 + 60 * min));
    }

    @Test
    void dualWindowRollbackAndDisableAndCleanup() {
        long min = 60_000L;
        RateLimiters.DualWindowRegistrationLimiter limiter =
                new RateLimiters.DualWindowRegistrationLimiter(true, 2, 10 * min, 3, 60 * min);
        long t0 = 20_000_000L;

        assertEquals(0L, limiter.tryAcquireWaitMillis("ip1", t0));
        assertEquals(0L, limiter.tryAcquireWaitMillis("ip1", t0 + 1000L));
        // Rollback second slot (e.g. DB error) -> slot is freed.
        limiter.rollback("ip1", t0 + 1000L);
        assertEquals(0L, limiter.tryAcquireWaitMillis("ip1", t0 + 2000L));
        assertTrue(limiter.tryAcquireWaitMillis("ip1", t0 + 3000L) > 0L);

        // Disabled mode allows immediately.
        limiter.reconfigure(false, 2, 10 * min, 3, 60 * min);
        assertEquals(0L, limiter.tryAcquireWaitMillis("ip1", t0 + 4000L));

        // Cleanup drops expired keys.
        limiter.reconfigure(true, 2, 10 * min, 3, 60 * min);
        limiter.cleanup(t0 + 61 * min);
        assertEquals(0, limiter.trackedKeys());
    }
}
