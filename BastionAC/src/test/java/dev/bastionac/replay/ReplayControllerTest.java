package dev.bastionac.replay;

import dev.bastionac.telemetry.SessionWriter;
import dev.bastionac.telemetry.TelemetryReader;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static dev.bastionac.replay.ReplayController.Action.*;
import static org.junit.jupiter.api.Assertions.*;

class ReplayControllerTest {
    private static final Runnable NOOP = () -> {};

    private ReplaySequence timeline() throws IOException {
        var w = new SessionWriter("p", "p", 1000, "test", 4096);
        w.header("{\"start\":1000}");
        w.move(1000, true, 0, 64, 0, true, 0, 0, true, false);
        w.flag(3400, "first", 1, "");
        w.flag(3400, "other", 2, "");
        w.flag(8511, "last", 3, "");
        w.tickEnd(12000);
        return new ReplaySequence(List.of(new ReplayTimeline(TelemetryReader.readRaw(w.drain()), 2000, 11000)));
    }

    @Test void quarterSpeedDoesNotDriftAndTheLastFrameStaysVisible() throws Exception {
        var playback = new ReplayController(timeline(), 0, NOOP, NOOP, NOOP, NOOP);
        playback.click(1);
        assertEquals(.5, playback.speed());
        playback.click(1);
        assertEquals(.25, playback.speed());
        for (int i = 0; i < 80; i++) playback.tick();
        assertEquals(3000, playback.time());
        playback.click(1);
        assertEquals(1, playback.speed());
        playback.click(3);
        assertEquals(2, playback.speed());
        playback.click(3);
        assertEquals(4, playback.speed());
        playback.tick();
        assertEquals(3200, playback.time());
        playback.click(3);
        assertEquals(1, playback.speed());
        playback.jump(8999);
        playback.tick();
        assertTrue(playback.paused());
        assertEquals(11000, playback.time());
        assertEquals(SEEK, playback.click(2));
        assertEquals(2000, playback.time());
        assertFalse(playback.paused());
    }

    @Test void seekControlsRespectTheWindowAndPauseAcrossCameraChanges() throws Exception {
        var playback = new ReplayController(timeline(), 500, NOOP, NOOP, NOOP, NOOP);
        assertEquals(2500, playback.time());
        playback.click(2);
        assertEquals(SEEK, playback.click(4));
        assertEquals(3400, playback.time());
        assertEquals(CAMERA, playback.click(5));
        assertTrue(playback.pov());
        assertEquals(FLAGS, playback.click(6));
        playback.tick();
        assertEquals(3400, playback.time());
        playback.click(4);
        assertEquals(8511, playback.time());
        assertEquals(NO_FLAG, playback.click(4));
        assertEquals(SEEK, playback.click(0));
        assertEquals(3511, playback.time());
        playback.click(0);
        assertEquals(2000, playback.time());
        assertTrue(playback.paused());
        assertEquals(EXIT, playback.click(8));
    }

    @Test void failedDespawnStillRestoresLocationModeAndEveryClientInventorySlotExactlyOnce() throws Exception {
        var real = new int[43][];
        var client = new int[real.length][];
        for (int i = 0; i < real.length; i++) real[i] = new int[]{i, i + 1};
        var saved = new ReplayInventory<>(real.length, 6, i -> real[i], int[]::clone);
        Arrays.fill(client, new int[]{-1, -1});
        real[5][1] = 99; // A legitimate grant while watching must not be undone.
        List<String> actions = new ArrayList<>();
        int[] selected = {8};
        var playback = new ReplayController(timeline(), 0,
                () -> { actions.add("scene"); throw new IllegalStateException("connection closed"); },
                () -> actions.add("home"), () -> actions.add("mode"), () -> {
                    actions.add("inventory");
                    saved.restore(i -> real[i], Arrays::equals, (i, stack) -> client[i] = stack);
                    selected[0] = saved.selected();
                });
        playback.click(5);
        playback.tick();
        assertThrows(IllegalStateException.class, playback::close);
        playback.close();
        playback.tick();
        assertEquals(2050, playback.time());
        assertEquals(NONE, playback.click(4));
        assertEquals(List.of("scene", "home", "mode", "inventory"), actions);
        assertEquals(6, selected[0]);
        for (int i = 0; i < real.length; i++) {
            assertArrayEquals(new int[]{i, i == 5 ? 99 : i + 1}, client[i]);
            assertNotSame(real[i], client[i]);
        }
    }
}
