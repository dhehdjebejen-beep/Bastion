package dev.bastionac.telemetry;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.bastionac.telemetry.TelemetryFormat.*;
import static org.junit.jupiter.api.Assertions.*;

class TelemetryV2Test {
    private static SessionWriter writer(long limit) {
        var w = new SessionWriter("p", "p", 1000, "test", limit);
        w.header("{\"start\":1000,\"uuid\":\"p\"}");
        return w;
    }

    @Test void legacyPayloadKeepsTheSlotAndUsesTheSameClock() throws Exception {
        // Independent v1 bytes: empty header, click at 50, firework at 60, tick end at 65.
        byte[] legacy = {66, 84, 76, 50, 1, 2, 123, 125, 17, 100, 0, 90, 40, 2, 0, 33, 20, 21, 2, 10};
        var w = new SessionWriter("p", "p", 0, "test", 4096);
        w.header("{}");
        w.click(50, 0, 45, 40, 2, false);
        w.firework(60, 21);
        w.tickEnd(65);
        byte[] current = w.drain();
        assertEquals(2, current[4]);
        for (byte[] raw : List.of(legacy, current)) {
            var s = TelemetryReader.readRaw(raw);
            assertEquals(raw[4], s.formatVersion);
            assertEquals(3, s.records);
            assertEquals(45, s.clickSlot.a[0]);
            assertEquals(40, s.clickButton.a[0]);
            assertEquals(2, s.clickAction.a[0]);
            assertEquals(65, s.tickEndT.a[0]);
            assertTrue(s.terrainSnaps.isEmpty());
            assertEquals(0, s.interactCtxT.n);
        }
        current[4] = 1;
        assertArrayEquals(legacy, current);
        current[4] = 3;
        assertThrows(IOException.class, () -> TelemetryReader.readRaw(current));
    }

    @Test void sparseMasksHaveOnePayloadByteAndNoClockSideEffects() throws Exception {
        var w = writer(4096);
        int size = w.pending();
        w.interactCtx(9000, 0);
        assertEquals(size, w.pending());
        assertThrows(IllegalArgumentException.class, () -> w.interactCtx(9000, 256));
        w.interactCtx(1050, CTX_WALLS | CTX_CRIT_NO_FALL);
        assertEquals(3, w.pending() - size);
        w.interactCtx(1051, CTX_INTERACT_WALLS | CTX_AIR_PLACE | CTX_ENTITY_PREDICT);
        w.tickEnd(1100);
        var raw = w.drain();
        var s = TelemetryReader.readRaw(raw);
        assertEquals(2, s.interactCtxT.n);
        assertEquals(17, s.interactCtxMask.a[0]);
        assertEquals(14, s.interactCtxMask.a[1]);
        assertEquals(1050, s.interactCtxT.a[0]);
        assertEquals(1100, s.tickEndT.a[0]);
        assertTrue(s.terrainSnaps.isEmpty());
        raw[4] = 1;
        assertThrows(IOException.class, () -> TelemetryReader.readRaw(raw));
    }

    @Test void terrainIsLazyAndLimitedPerPlayerAcrossFlushes() throws Exception {
        var w = writer(16384);
        var calls = new AtomicInteger();
        int[] cells = new int[729];
        cells[0] = -1;
        cells[364] = 20000;
        cells[728] = 123;
        long center = -593528653132L;
        java.util.function.Supplier<int[]> read = () -> { calls.incrementAndGet(); return cells; };
        w.life(1000, LIFE_WORLD, 2, 0, 0, 0);
        w.flag(1200, "first", 1, "", center, read);
        byte[] prefix = w.drain();
        w.flag(11199, "second", 1, "", center, read);
        assertEquals(1, calls.get());
        w.flag(11200, "third", 1, "", center + 1, read);
        assertEquals(2, calls.get());
        var other = writer(16384);
        other.flag(1201, "other", 1, "", center, read);
        assertEquals(3, calls.get());
        w.tickEnd(11220);
        byte[] suffix = w.drain();
        byte[] raw = Arrays.copyOf(prefix, prefix.length + suffix.length);
        System.arraycopy(suffix, 0, raw, prefix.length, suffix.length);
        var s = TelemetryReader.readRaw(raw);
        assertEquals(List.of("first", "second", "third"), s.flagCheck);
        assertEquals(2, s.terrainSnaps.size());
        var snap = s.terrainSnaps.getFirst();
        assertEquals(1200, snap.t());
        assertEquals(2, snap.world());
        assertEquals(center, snap.centerBlockPos());
        assertArrayEquals(cells, snap.cells());
        assertEquals(-1, snap.at(-4, -4, -4));
        assertEquals(20000, snap.at(0, 0, 0));
        assertEquals(123, snap.at(4, 4, 4));
        var tail = TelemetryReader.readRaw(raw, 11200, 11220);
        assertEquals(1, tail.terrainSnaps.size());
        assertEquals(center + 1, tail.terrainSnaps.getFirst().centerBlockPos());
        assertEquals(11220, tail.tickEndT.a[0]);
    }

    @Test void truncatedOrOversizedRunCannotProduceAPartialCube() throws Exception {
        var w = writer(4096);
        w.flag(1000, "check", 1, "", 9, () -> new int[729]);
        var raw = w.drain();
        var cut = TelemetryReader.readRaw(Arrays.copyOf(raw, raw.length - 1));
        assertTrue(cut.truncated);
        assertTrue(cut.terrainSnaps.isEmpty());
        raw[raw.length - 3]++; // Increase the final 729-cell run by one.
        assertThrows(IOException.class, () -> TelemetryReader.readRaw(raw));
    }

    @Test void capDoesNotDiscardTheFlagHeaderOrReadTheWorld() throws Exception {
        var w = writer(1);
        w.flag(5100, "check", 1, "", 123, () -> fail("No sampling beyond the cap"));
        var s = TelemetryReader.readRaw(w.drain());
        assertEquals(List.of("check"), s.flagCheck);
        assertFalse(s.truncated);
        assertTrue(s.terrainSnaps.isEmpty());
    }

    @Test void ordinaryTicksStayByteIdenticalAndSparseHourStaysBelowBudget() throws Exception {
        var base = writer(4L << 20);
        var sparse = writer(4L << 20);
        var normal = writer(4L << 20);
        int[] floor = new int[729];
        for (int i = 0; i < floor.length; i++) floor[i] = i / 9 % 9 < 4 ? 532 : 0;
        for (int i = 0; i < 72_000; i++) {
            long t = 1000 + 50L * i;
            for (var w : List.of(base, normal, sparse)) {
                w.move(t, true, .18 * i, 64, 0, true, i % 360, 10, true, false);
                w.tickEnd(t + 1);
            }
            normal.interactCtx(t + 1, 0);
            sparse.interactCtx(t + 1, i % 4000 == 0 ? CTX_WALLS : 0);
            if (i % 12000 == 0) {
                base.flag(t + 1, "check", 1, "");
                normal.flag(t + 1, "check", 1, "");
                sparse.flag(t + 1, "check", 1, "", 123, () -> floor);
            }
        }
        assertArrayEquals(base.drain(), normal.drain());
        long extra = sparse.rawBytes() - base.rawBytes();
        assertTrue(extra > 0 && extra * 2000 < base.rawBytes());
        System.out.printf("BTL hour raw=%d extra=%d contexts=18 snapshots=6%n", base.rawBytes(), extra);
        assertEquals(6, TelemetryReader.readRaw(sparse.drain()).terrainSnaps.size());
    }
}
