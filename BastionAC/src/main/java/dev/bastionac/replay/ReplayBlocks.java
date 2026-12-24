package dev.bastionac.replay;

import dev.bastionac.telemetry.SessionData;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

import static dev.bastionac.argus.features.MiningFeatures.*;
import static dev.bastionac.telemetry.TelemetryFormat.TERRAIN_RADIUS;

/** Immutable history, with a separate, bounded set of painted chunks per viewer. */
public final class ReplayBlocks {
    public static final int RESTORE = -1;
    private static final int[][] FACES = {{0,-1,0}, {0,1,0}, {0,0,-1}, {0,0,1}, {-1,0,0}, {1,0,0}};

    public record Chunk(int world, int x, int z) {}
    @FunctionalInterface public interface Sink { void update(long pos, int state); }

    // A placement contains an item ID, never a block state ID. Resolve it only
    // in the viewer, where the registry exists. Non-block interactions fall through.
    private record Change(long t, long order, long pos, int state, int item, int brokenFrom) {}
    private static final class History {
        final List<Change> changes = new ArrayList<>();
        final Map<Long, List<Change>> cells = new HashMap<>();

        void index() {
            changes.sort(Comparator.comparingLong(Change::t).thenComparingLong(Change::order));
            for (Change c : changes) {
                List<Change> cell = cells.computeIfAbsent(c.pos, p -> new ArrayList<>());
                if (c.brokenFrom >= 0 && cell.isEmpty()) {
                    cell.add(new Change(Long.MIN_VALUE, -1, c.pos, c.brokenFrom, 0, -1));
                }
                cell.add(c);
            }
        }
    }

    private final Map<Chunk, History> chunks = new HashMap<>();

    ReplayBlocks(SessionData s, long end) {
        for (int i = 0; i < s.terrainSnaps.size(); i++) {
            var snap = s.terrainSnaps.get(i);
            if (snap.t() > end) continue;
            long center = snap.centerBlockPos();
            int r = TERRAIN_RADIUS, index = 0;
            for (int dx = -r; dx <= r; dx++) for (int dy = -r; dy <= r; dy++) for (int dz = -r; dz <= r; dz++) {
                int state = snap.cells()[index++];
                if (state < 0) continue; // Unloaded is not air.
                long pos = pack(unpackX(center) + dx, unpackY(center) + dy, unpackZ(center) + dz);
                add(snap.world(), new Change(snap.t(), s.terrainOrder.get(i), pos, state, 0, -1));
            }
        }
        for (int i = 0; i < s.placeT.n; i++) {
            int side = s.placeFace.get(i), item = s.placeItem.get(i);
            if (s.placeT.get(i) > end || side >= FACES.length || item <= 0) continue;
            int[] d = FACES[side];
            long p = s.placePos.get(i);
            long pos = pack(unpackX(p) + d[0], unpackY(p) + d[1], unpackZ(p) + d[2]);
            add(s.placeWorld.get(i), new Change(s.placeT.get(i), s.placeOrder.get(i), pos, -1, item, -1));
        }
        for (int i = 0; i < s.brokenT.n; i++) {
            if (s.brokenT.get(i) <= end) add(s.brokenWorld.get(i), new Change(s.brokenT.get(i),
                    s.brokenOrder.get(i), s.brokenPos.get(i), 0, 0, s.brokenState.get(i)));
        }
        chunks.values().forEach(History::index);
    }

    private void add(int world, Change c) {
        var chunk = new Chunk(world, unpackX(c.pos) >> 4, unpackZ(c.pos) >> 4);
        chunks.computeIfAbsent(chunk, k -> new History()).changes.add(c);
    }

    private static int upper(List<Change> list, long t) {
        int lo = 0, hi = list.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).t <= t) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    public Cursor cursor(IntUnaryOperator itemToState) { return new Cursor(itemToState); }

    private static final class Painted {
        int index = -1;
        boolean refresh;
        final Map<Long, Integer> states = new HashMap<>();
    }

    public final class Cursor {
        private final IntUnaryOperator itemToState;
        private final Map<Chunk, Painted> visible = new HashMap<>();

        private Cursor(IntUnaryOperator itemToState) { this.itemToState = itemToState; }

        /** Reapply a chunk after vanilla replaces it or sends a live block change. */
        public void invalidate(Chunk chunk) {
            Painted p = visible.get(chunk);
            if (p != null) p.refresh = true;
        }

        public void seek(long t, int world, int cx, int cz, Predicate<Chunk> ready, Sink sink) {
            if (chunks.isEmpty()) return;
            visible.entrySet().removeIf(entry -> {
                Chunk c = entry.getKey();
                if (c.world == world && Math.abs(c.x - cx) <= 2 && Math.abs(c.z - cz) <= 2 && ready.test(c)) return false;
                entry.getValue().states.keySet().forEach(pos -> sink.update(pos, RESTORE));
                return true;
            });
            for (int x = cx - 2; x <= cx + 2; x++) for (int z = cz - 2; z <= cz + 2; z++) {
                Chunk c = new Chunk(world, x, z);
                History history = chunks.get(c);
                if (history == null || !ready.test(c)) continue;
                Painted p = visible.computeIfAbsent(c, k -> new Painted());
                int index = upper(history.changes, t);
                if (p.index == index && !p.refresh) continue;
                // Most frames take the branch above. For a large seek, look up
                // each affected cell once instead of playing every intervening edit.
                for (var entry : history.cells.entrySet()) {
                    long pos = entry.getKey();
                    int state = stateAt(entry.getValue(), t);
                    int old = p.states.getOrDefault(pos, RESTORE);
                    if (state == old && (!p.refresh || state == RESTORE)) continue;
                    if (state == RESTORE) p.states.remove(pos);
                    else p.states.put(pos, state);
                    sink.update(pos, state);
                }
                p.index = index;
                p.refresh = false;
            }
        }

        private int stateAt(List<Change> cell, long t) {
            for (int i = upper(cell, t) - 1; i >= 0; i--) {
                Change c = cell.get(i);
                if (c.item == 0) return c.state;
                int state = itemToState.applyAsInt(c.item);
                if (state >= 0) return state;
            }
            return RESTORE;
        }

        public void clear(Sink sink) {
            for (Painted p : visible.values()) p.states.keySet().forEach(pos -> sink.update(pos, RESTORE));
            visible.clear();
        }
    }
}
