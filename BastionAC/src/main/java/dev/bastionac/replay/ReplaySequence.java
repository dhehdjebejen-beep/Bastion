package dev.bastionac.replay;

import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

/** A case can span reconnects. Each recording owns its motion, inputs and block history. */
final class ReplaySequence {
    private final NavigableMap<Long, ReplayTimeline> clips = new TreeMap<>();
    private final ReplayTimeline.Track<ReplayTimeline.Flag> flags = new ReplayTimeline.Track<>();
    private final boolean truncated;

    ReplaySequence(List<ReplayTimeline> recordings) {
        if (recordings.isEmpty()) throw new IllegalArgumentException("Empty replay");
        for (var clip : recordings) clips.merge(clip.startMs(), clip,
                (a, b) -> a.endMs() >= b.endMs() ? a : b);
        // Ignore archived duplicates contained entirely within an existing recording.
        long end = Long.MIN_VALUE;
        for (var it = clips.values().iterator(); it.hasNext();) {
            var clip = it.next();
            if (clip.endMs() <= end) it.remove();
            else end = clip.endMs();
        }
        truncated = clips.values().stream().anyMatch(ReplayTimeline::truncated);
        for (var clip : clips.values()) {
            for (var flag : clip.flags()) if (at(flag.t()) == clip) flags.add(flag);
        }
    }

    long startMs() { return clips.firstKey(); }
    long endMs() { return clips.lastEntry().getValue().endMs(); }
    boolean truncated() { return truncated; }
    List<ReplayTimeline.Flag> flags() { return Collections.unmodifiableList(flags.data); }
    Optional<ReplayTimeline.Flag> nextFlagAfter(long t) {
        return Optional.ofNullable(flags.get(flags.bound(t, true)));
    }

    ReplayTimeline at(long t) { return clips.floorEntry(Math.max(startMs(), t)).getValue(); }

    /** Keep wall-clock offsets for links. Never interpolate or wait through offline time. */
    long recordedTime(long t, boolean backwards) {
        t = Math.clamp(t, startMs(), endMs());
        long end = at(t).endMs();
        if (t <= end) return t;
        return backwards ? end : clips.higherKey(t);
    }
}
