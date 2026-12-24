package dev.bastionac.replay;

import java.util.List;
import java.util.Locale;

/** Playback uses quarter milliseconds so a 50 ms tick at 0.25x loses no time. */
final class ReplayController implements AutoCloseable {
    enum Action { NONE, SEEK, CAMERA, FLAGS, EXIT, NO_FLAG }
    private final ReplaySequence timeline;
    private final Runnable removeScene, returnHome, restoreMode, restoreInventory;
    private long elapsedQuarters;
    private int rate = 4;
    private boolean paused, pov, closed;

    ReplayController(ReplaySequence timeline, long offsetMs, Runnable removeScene, Runnable returnHome,
                     Runnable restoreMode, Runnable restoreInventory) {
        this.timeline = timeline;
        this.removeScene = removeScene;
        this.returnHome = returnHome;
        this.restoreMode = restoreMode;
        this.restoreInventory = restoreInventory;
        jump(offsetMs);
    }

    long time() { return timeline.startMs() + elapsedQuarters / 4; }
    long duration() { return timeline.endMs() - timeline.startMs(); }
    boolean paused() { return paused; }
    boolean pov() { return pov; }
    double speed() { return rate / 4.0; }

    void tick() {
        if (closed || paused) return;
        elapsedQuarters = Math.min(duration() * 4, elapsedQuarters + rate * 50L);
        long recorded = timeline.recordedTime(time(), false);
        if (recorded != time()) elapsedQuarters = (recorded - timeline.startMs()) * 4;
        if (time() == timeline.endMs()) paused = true;
    }

    void jump(long offsetMs) {
        long target = timeline.startMs() + Math.clamp(offsetMs, 0, duration());
        elapsedQuarters = (timeline.recordedTime(target, target < time()) - timeline.startMs()) * 4;
        if (time() == timeline.endMs()) paused = true;
    }

    Action click(int slot) {
        if (closed) return Action.NONE;
        switch (slot) {
            case 0 -> { jump(elapsedQuarters / 4 - 5000); return Action.SEEK; }
            case 1 -> rate = rate == 1 ? 4 : rate / 2;
            case 2 -> {
                if (time() == timeline.endMs()) {
                    jump(0);
                    paused = false;
                    return Action.SEEK;
                }
                paused = !paused;
            }
            case 3 -> rate = rate == 16 ? 4 : rate * 2;
            case 4 -> {
                var next = timeline.nextFlagAfter(time());
                if (next.isEmpty()) return Action.NO_FLAG;
                jump(next.get().t() - timeline.startMs());
                return Action.SEEK;
            }
            case 5 -> { pov = !pov; return Action.CAMERA; }
            case 6 -> { return Action.FLAGS; }
            case 8 -> { return Action.EXIT; }
        }
        return Action.NONE;
    }

    static String clock(long ms) {
        return String.format(Locale.ROOT, "%02d:%02d.%d", ms / 60_000, ms / 1000 % 60, ms / 100 % 10);
    }

    /** A failed send on a closing connection must never strand the viewer in spectator. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        RuntimeException failure = null;
        for (Runnable step : List.of(removeScene, returnHome, restoreMode, restoreInventory)) {
            try {
                step.run();
            } catch (RuntimeException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }
}
