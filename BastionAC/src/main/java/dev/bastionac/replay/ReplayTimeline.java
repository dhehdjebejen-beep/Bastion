package dev.bastionac.replay;

import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.TelemetryReader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Random access in the recorder's absolute millisecond clock. No game objects or registry reads. */
public final class ReplayTimeline {
    public static final long FLAG_MS = 1500, CORRECTION_MS = 750;
    public interface Timed { long t(); }
    public record Flag(long t, String check, float vl, String details) implements Timed {}
    public record Correction(long t, int reason, double x, double y, double z) implements Timed {}
    public record Swing(long t, int hand) implements Timed {}
    public record Target(long t, int id, double x, double y, double z, float halfWidth, float height,
                         boolean attack) implements Timed {}
    public record Frame(long t, int world, double x, double y, double z, float yaw, float pitch,
                        int input, int slot, int ping, boolean ground, boolean vehicle, boolean gliding,
                        boolean crouching, boolean swimming, List<Flag> flags, List<Correction> corrections) {
        public double eyeY() { return y + (swimming || gliding ? .4 : crouching ? 1.27 : 1.62); }
        public Flag flag() { return flags.isEmpty() ? null : flags.getLast(); }
    }

    private record Point(long t, double x, double y, double z) implements Timed {}
    private record Look(long t, float yaw, float pitch) implements Timed {}
    private record Value(long t, int bits) implements Timed {}

    /** Stable ordering matters for bursts. Server and packet clocks may go backwards on disk. */
    static final class Track<T extends Timed> {
        final List<T> data = new ArrayList<>();
        void add(T sample) { data.add(sample); }
        void sort() { data.sort(Comparator.comparingLong(Timed::t)); }
        // A burst has one observable end position and rotation, also when approached from the left.
        void collapseTies() {
            int n = 0;
            for (T sample : data) {
                if (n > 0 && data.get(n - 1).t() == sample.t()) n--;
                data.set(n++, sample);
            }
            data.subList(n, data.size()).clear();
        }
        int bound(long t, boolean upper) {
            int lo = 0, hi = data.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                long at = data.get(mid).t();
                if (at < t || upper && at == t) lo = mid + 1;
                else hi = mid;
            }
            return lo;
        }
        T get(int i) { return i < 0 || i >= data.size() ? null : data.get(i); }
        T last(long t) { return get(bound(t, true) - 1); }
        List<T> in(long from, long to) {
            if (from > to || data.isEmpty()) return List.of();
            int a = bound(from, false), b = bound(to, true);
            return a == b ? List.of() : Collections.unmodifiableList(data.subList(a, b));
        }
    }

    private final Track<Point> positions = new Track<>();
    private final Track<Look> looks = new Track<>();
    private final Track<Value> worlds = new Track<>(), resets = new Track<>(), cuts = new Track<>(), ground = new Track<>(),
            inputs = new Track<>(), slots = new Track<>(), pings = new Track<>(), environments = new Track<>(),
            states = new Track<>(), mounts = new Track<>();
    private final Track<Flag> flags = new Track<>();
    private final Track<Correction> corrections = new Track<>();
    private final Track<Swing> swings = new Track<>();
    private final Track<Target> targets = new Track<>();
    private final ReplayBlocks blocks;
    private final long start, end;
    private final String name, uuid;
    private final int version;
    private final boolean truncated;

    public static ReplayTimeline load(Path file) throws IOException {
        return load(file, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    public static ReplayTimeline load(Path file, long windowStartMs, long windowEndMs) throws IOException {
        // A cropped TelemetryReader would lose the prior look, inputs, blocks and the
        // two movement samples straddling a boundary. Crop presentation after decoding.
        return new ReplayTimeline(TelemetryReader.read(file), windowStartMs, windowEndMs);
    }

    public ReplayTimeline(SessionData s, long windowStartMs, long windowEndMs) {
        start = Math.max(windowStartMs, s.clockHistoryAvailable ? Math.min(s.startMs, s.firstT) : s.firstT);
        end = Math.min(windowEndMs, s.lastT);
        if (start > end) throw new IllegalArgumentException("Empty replay window");
        name = s.name;
        uuid = s.uuid;
        version = s.formatVersion;
        truncated = s.truncated;

        for (int i = 0; i < s.lifeT.n; i++) {
            int kind = s.lifeKind.get(i);
            if (kind != LIFE_RESPAWN && kind != LIFE_WORLD) continue;
            long t = s.lifeT.get(i);
            Value world = new Value(t, s.lifeWorld.get(i));
            worlds.add(world);
            resets.add(world);
            cuts.add(world);
            point(t, s.lifeX.get(i), s.lifeY.get(i), s.lifeZ.get(i));
        }
        // Telemetry stores the resolved target even when the original packet used relative axes.
        for (int i = 0; i < s.tpSentT.n; i++) {
            long t = s.tpSentT.get(i);
            cuts.add(new Value(t, 0));
            point(t, s.tpX.get(i), s.tpY.get(i), s.tpZ.get(i));
        }
        for (var state : s.states) {
            states.add(new Value(state.t, state.flags));
            worlds.add(new Value(state.t, state.world));
            pings.add(new Value(state.t, state.ping));
            ground.add(new Value(state.t, state.has(ST_ON_GROUND) ? 1 : 0));
        }
        for (int i = 0; i < s.moveT.n; i++) {
            long t = s.moveT.get(i);
            int bits = s.moveFlags.get(i);
            if ((bits & MV_POS) != 0) point(t, s.moveX.get(i), s.moveY.get(i), s.moveZ.get(i));
            if ((bits & MV_LOOK) != 0) look(t, s.moveYaw.get(i), s.movePitch.get(i));
            ground.add(new Value(t, bits & MV_GROUND));
        }
        // Standing still, riding and capped sessions can have only server samples.
        positions.sort();
        looks.sort();
        long firstPos = positions.data.isEmpty() ? Long.MAX_VALUE : positions.data.getFirst().t;
        long lastPos = positions.data.isEmpty() ? Long.MIN_VALUE : positions.data.getLast().t;
        long firstLook = looks.data.isEmpty() ? Long.MAX_VALUE : looks.data.getFirst().t;
        long lastLook = looks.data.isEmpty() ? Long.MIN_VALUE : looks.data.getLast().t;
        for (var state : s.states) {
            if (state.t < firstPos || state.t > lastPos || state.has(ST_VEHICLE)) point(state.t, state.x, state.y, state.z);
            if (state.t < firstLook || state.t > lastLook) look(state.t, state.yaw, state.pitch);
        }
        boolean attackPositions = positions.data.isEmpty(), attackLooks = looks.data.isEmpty();
        for (var a : s.attacks) {
            targets.add(new Target(a.t, a.targetId, a.cx, a.cy, a.cz, a.halfWidth, a.height, true));
            pings.add(new Value(a.t, a.ping));
            if (attackPositions) point(a.t, a.eyeX, a.eyeY - 1.62, a.eyeZ);
            if (attackLooks) look(a.t, a.yaw, a.pitch);
        }
        if (positions.data.isEmpty()) throw new IllegalArgumentException("No valid player coordinates");
        for (int i = 0; i < s.envT.n; i++) environments.add(new Value(s.envT.get(i), s.envBits.get(i)));
        for (int i = 0; i < s.inputT.n; i++) inputs.add(new Value(s.inputT.get(i), s.inputBits.get(i)));
        for (int i = 0; i < s.slotT.n; i++) slots.add(new Value(s.slotT.get(i), s.slotValue.get(i)));
        for (int i = 0; i < s.vehicleT.n; i++) mounts.add(new Value(s.vehicleT.get(i), s.vehicleMounted.get(i)));
        for (int i = 0; i < s.pongT.n; i++) pings.add(new Value(s.pongT.get(i), s.pongRtt.get(i)));
        for (int i = 0; i < s.keepAliveT.n; i++) pings.add(new Value(s.keepAliveT.get(i), s.keepAliveRtt.get(i)));
        for (int i = 0; i < s.swingT.n; i++) swings.add(new Swing(s.swingT.get(i), s.swingHand.get(i)));
        for (int i = 0; i < s.flagT.n; i++) {
            long t = s.flagT.get(i);
            if (t >= start && t <= end) flags.add(new Flag(t, s.flagCheck.get(i), s.flagVl.get(i), s.flagDetails.get(i)));
        }
        for (int i = 0; i < s.corrT.n; i++) corrections.add(new Correction(s.corrT.get(i), s.corrReason.get(i),
                s.corrSX.get(i), s.corrSY.get(i), s.corrSZ.get(i)));
        for (var track : List.of(positions, looks, resets, cuts, worlds, ground, inputs, slots, pings,
                states, environments, mounts, swings, flags, corrections)) track.sort();
        positions.collapseTies();
        looks.collapseTies();
        for (int i = 0; i < s.targetT.n; i++) {
            long t = s.targetT.get(i);
            if (t < start - 350 || t > end) continue;
            Frame f = sample(t);
            targets.add(new Target(t, s.targetId.get(i), f.x + s.targetDX.get(i), f.eyeY() + s.targetDY.get(i),
                    f.z + s.targetDZ.get(i), s.targetHW.get(i), s.targetH.get(i), false));
        }
        targets.sort();
        blocks = new ReplayBlocks(s, end);
    }

    private void point(long t, double x, double y, double z) {
        if (Math.abs(x) <= 30_000_000 && Math.abs(z) <= 30_000_000 && Math.abs(y) < 20_000_000)
            positions.add(new Point(t, x, y, z));
    }

    private void look(long t, float yaw, float pitch) {
        if (Float.isFinite(yaw) && Float.isFinite(pitch)) looks.add(new Look(t, yaw, pitch));
    }

    public long startMs() { return start; }
    public long endMs() { return end; }
    public String name() { return name; }
    public String uuid() { return uuid; }
    public int formatVersion() { return version; }
    public boolean truncated() { return truncated; }
    public ReplayBlocks blocks() { return blocks; }
    public List<Flag> flags() { return Collections.unmodifiableList(flags.data); }
    public Optional<Flag> nextFlagAfter(long tMs) { return Optional.ofNullable(flags.get(flags.bound(tMs, true))); }
    public Optional<Flag> prevFlagBefore(long tMs) { return Optional.ofNullable(flags.get(flags.bound(tMs, false) - 1)); }
    public List<Swing> swings(long after, long through) { return swings.in(Math.max(start, after + 1), Math.min(through, end)); }

    public List<Target> targetsAt(long t) {
        Value reset = resets.last(t);
        var recent = targets.in(Math.max(t - 350, reset == null ? Long.MIN_VALUE : reset.t), t);
        if (recent.size() < 2) return recent;
        var latest = new LinkedHashMap<Integer, Target>();
        for (Target box : recent.reversed()) latest.putIfAbsent(box.id, box);
        return List.copyOf(latest.values());
    }

    private static int bits(Value value) { return value == null ? 0 : value.bits; }
    private static long time(Value value) { return value == null ? Long.MIN_VALUE : value.t; }
    private static float angle(float a, float b, double fraction) {
        double delta = ((double) b - a) % 360;
        if (delta > 180) delta -= 360;
        if (delta < -180) delta += 360;
        return (float) (a + delta * fraction);
    }

    public Frame seek(long tMs) { return sample(Math.clamp(tMs, start, end)); }

    private Frame sample(long t) {
        int i = positions.bound(t, true);
        Point a = positions.get(Math.max(0, i - 1)), b = positions.get(i);
        Value reset = resets.last(t), nextCut = cuts.get(cuts.bound(t, true));
        double x = a.x, y = a.y, z = a.z;
        if (b != null && a.t < t && (nextCut == null || b.t < nextCut.t)) {
            double u = (double) (t - a.t) / (b.t - a.t);
            x += (b.x - x) * u;
            y += (b.y - y) * u;
            z += (b.z - z) * u;
        }
        int j = looks.bound(t, true);
        Look l = looks.get(Math.max(0, j - 1)), r = looks.get(j);
        float yaw = l == null ? 0 : l.yaw, pitch = l == null ? 0 : l.pitch;
        if (r != null && l.t < t && time(cuts.last(t)) <= l.t && (nextCut == null || r.t < nextCut.t)) {
            double u = (double) (t - l.t) / (r.t - l.t);
            yaw = angle(yaw, r.yaw, u);
            pitch = angle(pitch, r.pitch, u);
        }
        Value env = environments.last(t), state = states.last(t), mount = mounts.last(t), input = inputs.last(t);
        if (time(state) < time(reset)) state = null;
        if (time(env) < time(reset)) env = null;
        if (time(input) < time(reset)) input = null;
        boolean useEnv = time(env) >= time(state);
        boolean glide = useEnv ? (bits(env) & ENV_GLIDING) != 0 : (bits(state) & ST_GLIDING) != 0;
        boolean riding = useEnv ? (bits(env) & ENV_VEHICLE) != 0 : (bits(state) & ST_VEHICLE) != 0;
        if (mount != null && mount.t >= Math.max(time(reset), Math.max(time(env), time(state)))) riding = mount.bits != 0;
        boolean swim = (bits(state) & ST_SWIMMING) != 0 && !glide;
        boolean sneak = useEnv ? (bits(env) & ENV_SNEAKING) != 0 : (bits(state) & ST_SNEAKING) != 0;
        if (input != null && input.t >= Math.max(time(state), time(env))) sneak = (input.bits & IN_SNEAK) != 0;
        long since = Math.max(start, time(reset));
        Value floor = ground.last(t);
        return new Frame(t, bits(worlds.last(t)), x, y, z, yaw, pitch, bits(input), bits(slots.last(t)),
                bits(pings.last(t)), time(floor) >= time(reset) && bits(floor) != 0, riding, glide, sneak && !swim && !glide, swim,
                flags.in(Math.max(since, t - FLAG_MS + 1), t), corrections.in(Math.max(since, t - CORRECTION_MS + 1), t));
    }
}
