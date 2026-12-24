package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.TelemetryFormat;

import java.util.LinkedHashMap;

/**
 * Block-placement geometry features extracted from {@code R_PLACE} telemetry
 * already stored in {@link SessionData}.
 *
 * <p>Mirrors the exact geometric invariants used by {@code WorldChecks.scaffold}:
 * <ul>
 *   <li>{@code world.place_inside} — fraction of placements where the player's
 *       eye is behind the clicked block face ({@code outside < -0.55}), which is
 *       physically impossible on a vanilla client.</li>
 *   <li>{@code world.place_off_aim} — fraction of placements inside a streak of
 *       at least two consecutive placements pointing away from the clicked face
 *       ({@code dist > 0.7 && aim < 0.35} or {@code dot > 0.10}).</li>
 *   <li>{@code world.place_bridge} — repeated underfoot extensions with multiple
 *       observations from behind the clicked face.</li>
 * </ul>
 */
public final class WorldFeatures {

    private static final double MAX_MOVE_GAP_MS = 200.0;
    // A stationary client normally refreshes its position once every twenty ticks.
    private static final long POSITION_HEARTBEAT_MS = 1250;
    private static final long STREAK_GAP_MS = 1500L;
    private static final double INSIDE_THRESHOLD = -0.55;
    private static final double OFF_AIM_MIN_DIST = 0.70;
    private static final double OFF_AIM_MAX_COS = 0.35;
    private static final double LOOK_INTO_FACE_DOT = 0.10;
    private static final int MAX_REASONABLE_PING_MS = 350;
    private static final int DIG_START = 0, DIG_ABORT = 1, DIG_STOP = 2;
    private static final double BLOCK_REACH = 4.5 + 1.0 / TelemetryFormat.Q;
    private static final long DIG_WINDOW_MS = 1000;
    private static final int MAX_DISTINCT_STARTS = 22;

    // Direction.getIndex() normals: 0=DOWN, 1=UP, 2=NORTH, 3=SOUTH, 4=WEST, 5=EAST.
    private static final double[] NX = {0, 0, 0, 0, -1, 1};
    private static final double[] NY = {-1, 1, 0, 0, 0, 0};
    private static final double[] NZ = {0, 0, -1, 1, 0, 0};

    private WorldFeatures() {}

    public static void analyze(SessionData s, FeatureSet out) {
        analyze(s, out, raw -> raw > 0);
    }

    public static void analyze(SessionData s, FeatureSet out, java.util.function.IntPredicate blockItem) {
        if (s == null || out == null) return;
        InteractionFeatures.world(s, out, blockItem);
        if (s.actionT.n > 0) {
            int before = out.has("mine.break_early") ? out.acc("mine.break_early").momentTotal : 0;
            digging(s, out);
            if (out.has("mine.break_early") && out.acc("mine.break_early").momentTotal - before >= 12) {
                var mining = Physical.mining(s,out);
                out.sample("mine.short_series", mining.sustained() ? mining.severe() : 0);
            }
        }
        if (s.placeT.n > 0) centerHits(s, out);
        if (s.placeT.n == 0 || s.moveT.n == 0) return;
        bridges(s, out);

        int m = -1, position = -1, state = -1;
        boolean indexed = s.placeMoves.n == s.placeT.n;
        float lastYaw = Float.NaN;
        float lastPitch = Float.NaN;
        int pingIdx = 0;
        int lastPing = -1;
        int tpIdx = 0;

        int streakLen = 0;
        long prevOffAimT = -1L;
        int prevOffAimEventIdx = -1;

        for (int i = 0; i < s.placeT.n; i++) {
            long pt = s.placeT.a[i];

            // A queued tick can carry many positions with the same timestamp. Never
            // look past the placement in stream order, even for the view direction.
            int limit = indexed ? s.placeMoves.a[i] : s.moveT.n;
            while (m + 1 < limit && s.moveT.a[m + 1] <= pt) {
                m++;
                if (!indexed || (s.moveFlags.a[m] & TelemetryFormat.MV_POS) != 0) position = m;
                if (Float.isFinite(s.moveYaw.a[m])) lastYaw = s.moveYaw.a[m];
                if (Float.isFinite(s.movePitch.a[m])) lastPitch = s.movePitch.a[m];
            }
            while (state + 1 < s.states.size() && s.states.get(state + 1).t < pt) state++;
            if (position < 0 || pt - s.moveT.a[m] > MAX_MOVE_GAP_MS
                    || (pt - s.moveT.a[position] > POSITION_HEARTBEAT_MS && !confirmedStationary(s, position, state, pt))) {
                streakLen = 0;
                continue;
            }
            if (!Float.isFinite(lastYaw) || !Float.isFinite(lastPitch)) continue;

            // Update latest ping sample and skip high-ping spikes.
            while (pingIdx < s.pongT.n && s.pongT.a[pingIdx] <= pt) {
                lastPing = s.pongRtt.a[pingIdx];
                pingIdx++;
            }
            if (lastPing > MAX_REASONABLE_PING_MS) {
                streakLen = 0;
                continue;
            }

            // Skip placements right around a server teleport.
            while (tpIdx < s.tpSentT.n && s.tpSentT.a[tpIdx] < pt - 500L) tpIdx++;
            boolean nearTp = tpIdx < s.tpSentT.n && Math.abs(s.tpSentT.a[tpIdx] - pt) <= 500L;
            if (nearTp) {
                streakLen = 0;
                continue;
            }

            // Skip flying, vehicle, or elytra contexts.
            int env = s.moveEnv.a[m];
            if ((env & (TelemetryFormat.ENV_FLYING | TelemetryFormat.ENV_VEHICLE | TelemetryFormat.ENV_GLIDING)) != 0) {
                streakLen = 0;
                continue;
            }

            int face = s.placeFace.a[i];
            if (face < 0 || face >= 6) continue;

            long packedPos = s.placePos.a[i];
            int bx = MiningFeatures.unpackX(packedPos);
            int by = MiningFeatures.unpackY(packedPos);
            int bz = MiningFeatures.unpackZ(packedPos);

            double hx = bx + s.placeHX.a[i];
            double hy = by + s.placeHY.a[i];
            double hz = bz + s.placeHZ.a[i];

            boolean sneaking = (env & TelemetryFormat.ENV_SNEAKING) != 0
                    || (s.moveInput.a[m] & TelemetryFormat.IN_SNEAK) != 0;
            double eyeX = s.moveX.a[position];
            double eyeY = s.moveY.a[position] + (sneaking ? 1.27 : 1.62);
            double eyeZ = s.moveZ.a[position];

            double nx = NX[face];
            double ny = NY[face];
            double nz = NZ[face];

            double outside = (eyeX - hx) * nx + (eyeY - hy) * ny + (eyeZ - hz) * nz;
            boolean insideHit = outside < INSIDE_THRESHOLD;
            out.rate("world.place_inside", insideHit ? 1.0 : 0.0, 1.0);
            if (insideHit) out.moment("world.place_inside", pt);

            // Look direction unit vector matching vanilla Entity.getRotationVec(1.0F).
            double yawRad = Math.toRadians(lastYaw);
            double pitchRad = Math.toRadians(lastPitch);
            double cosPitch = Math.cos(pitchRad);
            double lx = -Math.sin(yawRad) * cosPitch;
            double ly = -Math.sin(pitchRad);
            double lz = Math.cos(yawRad) * cosPitch;

            double dx = hx - eyeX;
            double dy = hy - eyeY;
            double dz = hz - eyeZ;
            double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double aim = dist > 1.0e-4 ? (dx * lx + dy * ly + dz * lz) / dist : 1.0;
            double dot = lx * nx + ly * ny + lz * nz;

            boolean rawOffAim = (dist > OFF_AIM_MIN_DIST && aim < OFF_AIM_MAX_COS) || dot > LOOK_INTO_FACE_DOT;
            if (rawOffAim) {
                if (prevOffAimT >= 0 && pt - prevOffAimT <= STREAK_GAP_MS) {
                    streakLen++;
                } else {
                    streakLen = 1;
                }
                prevOffAimT = pt;
                boolean streakHit = streakLen >= 2;
                out.rate("world.place_off_aim", streakHit ? 1.0 : 0.0, 1.0);
                if (streakHit) out.moment("world.place_off_aim", pt);
                if (streakLen == 2 && prevOffAimEventIdx >= 0) {
                    // Retroactively count the opening placement of the streak when it reaches 2.
                    out.rate("world.place_off_aim", 1.0, 0.0);
                    out.moment("world.place_off_aim", s.placeT.a[prevOffAimEventIdx]);
                }
                prevOffAimEventIdx = i;
            } else {
                streakLen = 0;
                prevOffAimEventIdx = -1;
                out.rate("world.place_off_aim", 0.0, 1.0);
            }
        }
    }

    /** Four different blocks in a row. A stationary crosshair, a second hand
     * or repeated use on a single container is not independent evidence. */
    private static void centerHits(SessionData s, FeatureSet out) {
        if (s.placeTick.n != s.placeT.n || s.tickEndT.n < 4 || s.protocol >= 0 && s.protocol < 768) return;
        int run = 0;
        for (int i = 0; i < s.placeT.n; i++) {
            long t = s.placeT.a[i];
            int face = s.placeFace.a[i];
            if (face > 5 || s.placeInside.a[i] != 0 || s.placeHand.a[i] != 0 || s.placeItem.a[i] <= 0
                    || PacketFeatures.anyIn(s.useT, t - 150, t + 150)
                    || PacketFeatures.anyIn(s.tpSentT, t - 500, t + 100)
                    || PacketFeatures.anyIn(s.corrT, t - 500, t + 100)) {
                run = 0;
                continue;
            }
            float x = s.placeHX.a[i], y = s.placeHY.a[i], z = s.placeHZ.a[i];
            boolean center = x == .5 + .5 * NX[face] && y == .5 + .5 * NY[face] && z == .5 + .5 * NZ[face];
            if (run > 0 && (s.placeTick.a[i] <= s.placeTick.a[i - 1] || t - s.placeT.a[i - 1] > 1500
                    || s.placeItem.a[i] != s.placeItem.a[i - 1])) run = 0;
            for (int j = 1; j <= Math.min(run, 3); j++) if (s.placePos.a[i] == s.placePos.a[i - j]) run = 0;
            run = center ? run + 1 : 0;
            out.rate("world.place_center_hit", run >= 4 ? 1 : 0, 1);
            if (run >= 4) out.moment("world.place_center_hit", t);
        }
    }

    /** Look updates alone cannot establish where the player is. A recent server
     * sample may independently confirm that the old position is still current. */
    private static boolean confirmedStationary(SessionData s, int position, int state, long time) {
        if (state < 0) return false;
        var st = s.states.get(state);
        return time - st.t <= POSITION_HEARTBEAT_MS && !MovementFeatures.exemptMode(st)
                && !st.has(TelemetryFormat.ST_TELEPORT_PENDING) && st.ping <= MAX_REASONABLE_PING_MS
                && Math.abs(st.x - s.moveX.a[position]) <= 1.0 / TelemetryFormat.Q
                && Math.abs(st.y - s.moveY.a[position]) <= 1.0 / TelemetryFormat.Q
                && Math.abs(st.z - s.moveZ.a[position]) <= 1.0 / TelemetryFormat.Q;
    }

    /** Only judge complete four-block windows. The support is the number of such windows,
     * not every interaction in the session. A fast but visible bridge is a negative sample. */
    private static void bridges(SessionData s, FeatureSet out) {
        if (s.placeMoves.n != s.placeT.n || s.tickEndT.n < 2 || s.pongT.n == 0) return;
        int move = 0, position = -1, pong = -1, state = -1;
        int last = -2, lastTick = -1, length = 0, behind = 0;
        double lastX = 0, lastZ = 0;
        long nextBlock = 0;
        for (int i = 0; i < s.placeT.n; i++) {
            long time = s.placeT.a[i];
            int face = s.placeFace.a[i];
            if (face < 2 || face > 5 || s.placeItem.a[i] <= 0) continue;
            // Use the stream offset, so a later move with the same timestamp cannot
            // provide a position retroactively. Look-only packets do not renew it.
            while (move < s.placeMoves.a[i]) {
                if ((s.moveFlags.a[move] & TelemetryFormat.MV_POS) != 0) position = move;
                move++;
            }
            if (position < 0 || time - s.moveT.a[position] > 150) continue;
            int current = move - 1;
            if (((s.moveEnv.a[position] | s.moveEnv.a[current]) & (MovementFeatures.EXCLUDE_VERTICAL
                    | TelemetryFormat.ENV_SNEAKING)) != 0 || (s.moveInput.a[current] & TelemetryFormat.IN_SNEAK) != 0) continue;
            while (pong + 1 < s.pongT.n && s.pongT.a[pong + 1] <= time) pong++;
            if (pong < 0 || time - s.pongT.a[pong] > 5000 || s.pongRtt.a[pong] > MAX_REASONABLE_PING_MS) continue;
            while (state + 1 < s.states.size() && s.states.get(state + 1).t <= time) state++;
            if (state >= 0) {
                var st = s.states.get(state);
                if (MovementFeatures.exemptMode(st) || st.has(TelemetryFormat.ST_TELEPORT_PENDING)
                        || st.ping > MAX_REASONABLE_PING_MS || st.mspt > 50 || st.lastTickMs > 150) continue;
            }
            if (PacketFeatures.anyIn(s.tpSentT, time - 500, time + 500)
                    || PacketFeatures.anyIn(s.corrT, time - 500, time + 500)) continue;
            long block = s.placePos.a[i];
            int bx = MiningFeatures.unpackX(block), by = MiningFeatures.unpackY(block), bz = MiningFeatures.unpackZ(block);
            int tx = bx + (int) NX[face], tz = bz + (int) NZ[face];
            double x = s.moveX.a[position], z = s.moveZ.a[position], height = s.moveY.a[position] - by - 1;
            if (height < -.15 || height > 1.35 || Math.hypot(x - tx - .5, z - tz - .5) > 1.35) continue;
            double plane = (x - bx - .5) * NX[face] + (z - bz - .5) * NZ[face] - .5;
            int tick = s.moveTick.a[position];
            long gap = last < 0 ? 0 : time - s.placeT.a[last];
            double advance = (x - lastX) * NX[face] + (z - lastZ) * NZ[face];
            boolean connected = last == i - 1 && block == nextBlock && face == s.placeFace.a[last]
                    && s.placeItem.a[i] == s.placeItem.a[last] && gap >= 70 && gap <= 425
                    && tick - lastTick >= 2 && tick - lastTick <= 9 && advance > .25 && advance < 1.85;
            length = connected ? length + 1 : 1;
            behind = ((connected ? behind << 1 : 0) & 15) | (plane < -.15 ? 1 : 0);
            if (length >= 4) {
                boolean hidden = Integer.bitCount(behind) >= 2;
                out.rate("world.place_bridge", hidden ? 1 : 0, 1);
                if (hidden) out.moment("world.place_bridge", time);
            }
            last = i;
            lastX = x;
            lastZ = z;
            lastTick = tick;
            nextBlock = MiningFeatures.pack(tx, by, tz);
        }
    }

    private record Start(long time, int tick) {}
    private record Tool(int state, int item, int slot) {}
    private record Timing(long time, float ticks) {}

    private static void digging(SessionData session, FeatureSet out) {
        int actions = Math.min(session.actionT.n, Math.min(session.actionKind.n, session.actionPos.n));
        int moves = Math.min(session.moveT.n, session.moveFlags.n);
        int nextMove = 0, position = -1, stateIndex = -1, start = -1;
        LinkedHashMap<Long, Start> recent = new LinkedHashMap<>();
        LinkedHashMap<Tool, Timing> timings = new LinkedHashMap<>();
        float required = 0;
        for (int index = 0; index < actions; index++) {
            int kind = session.actionKind.a[index];
            if (kind != DIG_START && kind != DIG_ABORT && kind != DIG_STOP) continue;
            long time = session.actionT.a[index];
            long block = session.actionPos.a[index];
            while (stateIndex + 1 < session.states.size() && session.states.get(stateIndex + 1).t <= time) stateIndex++;
            SessionData.State state = stateIndex < 0 ? null : session.states.get(stateIndex);
            if (state != null && (MovementFeatures.exemptMode(state) || state.has(TelemetryFormat.ST_TELEPORT_PENDING)
                    || state.ping > MAX_REASONABLE_PING_MS)) {
                start = -1;
                recent.clear();
                timings.clear();
                continue;
            }
            if (kind != DIG_START) {
                if (kind == DIG_STOP && start >= 0 && session.actionPos.a[start] == block) {
                    breakDuration(session, out, start, index, required);
                }
                start = -1;
                continue;
            }
            start = index;
            int limit = index < session.actionMoves.n ? Math.min(moves, session.actionMoves.a[index]) : moves;
            while (nextMove < limit && session.moveT.a[nextMove] <= time) {
                if ((session.moveFlags.a[nextMove] & TelemetryFormat.MV_POS) != 0) position = nextMove;
                nextMove++;
            }
            if (position >= 0 && time - session.moveT.a[position] <= MAX_MOVE_GAP_MS) {
                reach(session, out, position, block, time);
            }
            required = digTiming(session, index, timings);
            // Network stalls can deliver several seconds together. Require the same
            // distinct starts to fit both clocks, preserving order within a millisecond.
            int tick = index < session.actionTick.n ? session.actionTick.a[index] : 0;
            while (!recent.isEmpty()) {
                Start oldest = recent.firstEntry().getValue();
                if (time - oldest.time() < DIG_WINDOW_MS && tick - oldest.tick() < 20) break;
                recent.pollFirstEntry();
            }
            boolean distinct = recent.putLast(block, new Start(time, tick)) == null;
            boolean burst = distinct && recent.size() > MAX_DISTINCT_STARTS;
            out.rate("mine.nuker_window", burst ? 1 : 0, 1);
            if (burst) out.moment("mine.nuker_window", time);
        }
    }

    private static void reach(SessionData session, FeatureSet out, int position, long block, long time) {
        if (position >= session.moveX.n || position >= session.moveY.n || position >= session.moveZ.n) return;
        int env = position < session.moveEnv.n ? session.moveEnv.a[position] : 0;
        if ((env & (TelemetryFormat.ENV_VEHICLE | TelemetryFormat.ENV_FLYING | TelemetryFormat.ENV_GLIDING)) != 0
                || PacketFeatures.anyIn(session.tpSentT, time - 500, time + 500)) return;
        boolean sneaking = (env & TelemetryFormat.ENV_SNEAKING) != 0 || (position < session.moveInput.n
                && (session.moveInput.a[position] & TelemetryFormat.IN_SNEAK) != 0);
        double eyeHeight = sneaking ? 1.27 : 1.62;
        double dx = distanceToBlock(session.moveX.a[position], MiningFeatures.unpackX(block));
        double dy = distanceToBlock(session.moveY.a[position] + eyeHeight, MiningFeatures.unpackY(block));
        double dz = distanceToBlock(session.moveZ.a[position], MiningFeatures.unpackZ(block));
        double squared = dx * dx + dy * dy + dz * dz;
        if (!Double.isFinite(squared)) return;
        boolean distant = squared > BLOCK_REACH * BLOCK_REACH;
        out.rate("mine.range_attempt", distant ? 1 : 0, 1);
        if (distant) out.moment("mine.range_attempt", time);
    }

    private static double distanceToBlock(double eye, int coordinate) {
        return Math.max(0, Math.abs(eye - (coordinate + 0.5)) - 0.5);
    }

    /** The held item may already have changed while the previous equipment attributes
     * are still in effect. Use only a recent, settled measurement of this exact
     * state, item and slot, and only within the server tick of a real switch. */
    private static float digTiming(SessionData s, int i, LinkedHashMap<Tool, Timing> timings) {
        if (i >= s.actionBreakTicks.n) return 0;
        float ticks = s.actionBreakTicks.a[i];
        if (!(ticks > 0) || !Float.isFinite(ticks) || i >= s.actionSlots.n || i >= s.actionServerTick.n
                || i >= s.actionState.n || i >= s.actionTool.n || s.actionServerTick.a[i] == 0) return ticks;
        int slot = s.actionSlots.a[i] - 1;
        if (slot < 0 || slot >= s.slotServerTick.n || s.slotValue.a[slot] > 8) return ticks;
        long time = s.actionT.a[i];
        while (!timings.isEmpty() && time - timings.firstEntry().getValue().time() > 30_000) timings.pollFirstEntry();
        Tool key = new Tool(s.actionState.a[i], s.actionTool.a[i], s.slotValue.a[slot]);
        if (s.slotServerTick.a[slot] == s.actionServerTick.a[i]) {
            Timing settled = timings.get(key);
            if (settled != null && settled.time() < time && slot > 0 && s.slotValue.a[slot - 1] != key.slot())
                return Math.min(ticks, settled.ticks());
        } else {
            timings.putLast(key, new Timing(time, ticks));
        }
        return ticks;
    }

    private static void breakDuration(SessionData session, FeatureSet out, int start, int stop, float required) {
        if (!Float.isFinite(required) || required <= 2) return;
        if (stop < session.actionSlots.n && session.actionSlots.a[start] != session.actionSlots.a[stop]) return;
        if (stop < session.actionTool.n && session.actionTool.a[start] != session.actionTool.a[stop]) return;
        if (stop < session.actionState.n && session.actionState.a[start] != session.actionState.a[stop]) return;
        long from = session.actionT.a[start], to = session.actionT.a[stop];
        if (to < from) return;
        int ticks = stop < session.actionTick.n ? session.actionTick.a[stop] - session.actionTick.a[start]
                : MovementFeatures.lowerBound(session.tickEndT.a, session.tickEndT.n, to + 1)
                - MovementFeatures.lowerBound(session.tickEndT.a, session.tickEndT.n, from);
        double elapsed = Math.max(ticks, (to - from) / 50.0);
        double minimum = Math.min(required * 0.85, required - 1.0);
        boolean early = elapsed < minimum && elapsed + landingCredit(session, start, stop) < minimum;
        out.rate("mine.break_early", early ? 1 : 0, 1);
        if (early) out.moment("mine.break_early", to);
    }

    /** Grounded mining progresses five times as fast as airborne mining. Credit
     * only grounded ticks observed after a descent onto verified solid support. */
    private static int landingCredit(SessionData s, int start, int stop) {
        if (stop >= s.actionMoves.n || stop >= s.actionTick.n) return 0;
        int first = s.actionMoves.a[start] - 1, end = s.actionMoves.a[stop];
        if (first < 0 || s.actionT.a[start] - s.moveT.a[first] > MAX_MOVE_GAP_MS
                || (s.moveFlags.a[first] & TelemetryFormat.MV_POS) == 0
                || (s.moveEnv.a[first] & MovementFeatures.EXCLUDE_VERTICAL) != 0) return 0;
        int floor = TelemetryFormat.ENV_SUPPORT | TelemetryFormat.ENV_GROUND_BELOW | TelemetryFormat.ENV_FLOOR_FACE;
        // The action can precede the first falling move of the very same tick.
        if ((s.moveFlags.a[first] & TelemetryFormat.MV_GROUND) != 0) {
            if (++first >= end || s.moveTick.a[first] != s.actionTick.a[start]
                    || (s.moveFlags.a[first] & (TelemetryFormat.MV_POS | TelemetryFormat.MV_GROUND)) != TelemetryFormat.MV_POS
                    || (s.moveEnv.a[first] & MovementFeatures.EXCLUDE_VERTICAL) != 0) return 0;
        }
        int landed = -1;
        for (int i = first + 1; i < end; i++) {
            if ((s.moveEnv.a[i] & MovementFeatures.EXCLUDE_VERTICAL) != 0) return 0;
            // ENV is sampled before the move. At touchdown it can still describe
            // the previous airborne position. Confirm with the next grounded
            // sample at the same height, including one just after STOP.
            boolean supported = (s.moveEnv.a[i] & floor) == floor;
            if (!supported && i + 1 < s.moveT.n && (s.moveEnv.a[i] & TelemetryFormat.ENV_SUPPORT) != 0
                    && s.moveTick.a[i + 1] == s.moveTick.a[i] + 1 && s.moveT.a[i + 1] - s.moveT.a[i] <= 100
                    && (s.moveFlags.a[i + 1] & TelemetryFormat.MV_GROUND) != 0 && s.moveY.a[i + 1] == s.moveY.a[i]
                    && (s.moveEnv.a[i + 1] & (floor | MovementFeatures.EXCLUDE_VERTICAL)) == floor) supported = true;
            if ((s.moveFlags.a[i] & TelemetryFormat.MV_GROUND) == 0 || !supported) {
                landed = -1;
            } else if (landed < 0 && (s.moveFlags.a[i] & TelemetryFormat.MV_POS) != 0 && s.moveY.a[i] < s.moveY.a[first]) {
                landed = s.moveTick.a[i];
            }
        }
        return landed < 0 ? 0 : 4 * (s.actionTick.a[stop] - landed + 1);
    }
}
