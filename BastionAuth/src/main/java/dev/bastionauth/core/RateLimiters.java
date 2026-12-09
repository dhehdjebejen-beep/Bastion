package dev.bastionauth.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory sliding-window counters and temporary blocks, keyed by string. */
public final class RateLimiters {

    /** Sliding window: at most {@code max} hits per {@code windowMillis} per key. */
    public static final class SlidingWindow {
        private final Map<String, Deque<Long>> hits = new ConcurrentHashMap<>();
        private final long windowMillis;
        private final int max;

        public SlidingWindow(long windowMillis, int max) {
            this.windowMillis = Math.max(1000, windowMillis);
            this.max = Math.max(1, max);
        }

        /** Records a hit unless the key is already at the limit. @return false when over the limit. */
        public boolean tryAcquire(String key, long now) {
            Deque<Long> d = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
            synchronized (d) {
                prune(d, now);
                if (d.size() >= max) return false;
                d.addLast(now);
                return true;
            }
        }

        /** Always records the hit. @return the number of hits currently inside the window. */
        public int recordAndCount(String key, long now) {
            Deque<Long> d = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
            synchronized (d) {
                prune(d, now);
                d.addLast(now);
                return d.size();
            }
        }

        public void reset(String key) {
            hits.remove(key);
        }

        public void cleanup(long now) {
            Iterator<Map.Entry<String, Deque<Long>>> it = hits.entrySet().iterator();
            while (it.hasNext()) {
                Deque<Long> d = it.next().getValue();
                synchronized (d) {
                    prune(d, now);
                    if (d.isEmpty()) it.remove();
                }
            }
        }

        private void prune(Deque<Long> d, long now) {
            while (!d.isEmpty() && now - d.peekFirst() > windowMillis) d.pollFirst();
        }
    }

    /** Temporary per-key blocks with an absolute expiry timestamp. */
    public static final class TempBlocks {
        private final Map<String, Long> until = new ConcurrentHashMap<>();

        public void block(String key, long untilMillis) {
            until.merge(key, untilMillis, Math::max);
        }

        public boolean isBlocked(String key, long now) {
            Long u = until.get(key);
            if (u == null) return false;
            if (u <= now) {
                until.remove(key, u);
                return false;
            }
            return true;
        }

        public long remainingMillis(String key, long now) {
            Long u = until.get(key);
            return u == null ? 0 : Math.max(0, u - now);
        }

        public void clear(String key) {
            until.remove(key);
        }

        public void cleanup(long now) {
            until.entrySet().removeIf(e -> e.getValue() <= now);
        }
    }

    /**
     * Two-tier sliding-window limiter for serial registrations per IP (e.g. max 2 in 10 min
     * and max 3 in 60 min). Supports atomic reserve + rollback on failed DB writes.
     */
    public static final class DualWindowRegistrationLimiter {
        private final Map<String, Deque<Long>> hits = new ConcurrentHashMap<>();
        private volatile boolean enabled;
        private volatile int shortMax;
        private volatile long shortWindowMillis;
        private volatile int longMax;
        private volatile long longWindowMillis;

        public DualWindowRegistrationLimiter(boolean enabled, int shortMax, long shortWindowMillis,
                                             int longMax, long longWindowMillis) {
            reconfigure(enabled, shortMax, shortWindowMillis, longMax, longWindowMillis);
        }

        public void reconfigure(boolean enabled, int shortMax, long shortWindowMillis,
                                int longMax, long longWindowMillis) {
            this.enabled = enabled;
            this.shortMax = Math.max(1, shortMax);
            this.shortWindowMillis = Math.max(1000L, shortWindowMillis);
            this.longMax = Math.max(this.shortMax, longMax);
            this.longWindowMillis = Math.max(this.shortWindowMillis, longWindowMillis);
        }

        /**
         * Attempts to reserve a registration slot for {@code key} at {@code now}.
         *
         * @return {@code 0} if allowed (and recorded), or positive milliseconds to wait until allowed.
         */
        public long tryAcquireWaitMillis(String key, long now) {
            if (!enabled || key == null || key.isEmpty()) return 0L;
            int sMax = this.shortMax;
            long sWin = this.shortWindowMillis;
            int lMax = this.longMax;
            long lWin = this.longWindowMillis;
            long maxWin = Math.max(sWin, lWin);

            Deque<Long> d = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
            synchronized (d) {
                while (!d.isEmpty() && now - d.peekFirst() >= maxWin) {
                    d.pollFirst();
                }
                int shortCount = 0;
                long oldestShort = Long.MAX_VALUE;
                int longCount = 0;
                long oldestLong = Long.MAX_VALUE;
                for (long ts : d) {
                    long age = now - ts;
                    if (age < sWin) {
                        shortCount++;
                        if (ts < oldestShort) oldestShort = ts;
                    }
                    if (age < lWin) {
                        longCount++;
                        if (ts < oldestLong) oldestLong = ts;
                    }
                }
                long shortWait = shortCount >= sMax ? Math.max(1L, (oldestShort + sWin) - now) : 0L;
                long longWait = longCount >= lMax ? Math.max(1L, (oldestLong + lWin) - now) : 0L;
                long wait = Math.max(shortWait, longWait);
                if (wait > 0L) return wait;
                d.addLast(now);
                return 0L;
            }
        }

        /** Removes a previously reserved timestamp if the registration did not commit. */
        public void rollback(String key, long timestamp) {
            if (key == null || key.isEmpty()) return;
            Deque<Long> d = hits.get(key);
            if (d == null) return;
            synchronized (d) {
                d.removeLastOccurrence(timestamp);
                if (d.isEmpty()) hits.remove(key, d);
            }
        }

        public void reset(String key) {
            if (key != null) hits.remove(key);
        }

        public void clearAll() {
            hits.clear();
        }

        public int trackedKeys() {
            return hits.size();
        }

        public void cleanup(long now) {
            long maxWin = Math.max(this.shortWindowMillis, this.longWindowMillis);
            Iterator<Map.Entry<String, Deque<Long>>> it = hits.entrySet().iterator();
            while (it.hasNext()) {
                Deque<Long> d = it.next().getValue();
                synchronized (d) {
                    while (!d.isEmpty() && now - d.peekFirst() >= maxWin) {
                        d.pollFirst();
                    }
                    if (d.isEmpty()) it.remove();
                }
            }
        }
    }

    private RateLimiters() {}
}
