package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;

import static dev.bastionac.telemetry.TelemetryFormat.*;

/**
 * Physics replay: every client tick held against vanilla's own movement
 * formulas (LivingEntity.travelMidAir, 1.21.11), using only what the
 * telemetry recorded — positions, ground flags, held keys, the friction
 * block and the speed attribute.
 *
 * <pre>
 *   Δ(t)   = V(t−1) + a(t)                      the move of tick t
 *   V(t−1) = Δ(t−1) · f                         f = slipperiness·0.91 on ground, 0.91 in air
 *   |a(t)| ≤ speed·0.216/slip³  (ground)         0.026 in air, +0.2 on a sprint-jump tick
 *   Δy(t)  = (Δy(t−1) − 0.08) · 0.98             in free air
 * </pre>
 *
 * Nothing here needs the world's collision shapes: collisions only ever take
 * speed away, so the checks are one-sided (a gain beyond the bound, a rise
 * above the gravity curve) and every tick where something legitimately adds
 * motion — knockback, liquids, ladders, slime, vehicles, elytra, teleports,
 * other entities pushing — is left out instead of modelled.
 *
 * <p>On 1.21.2+ clients the keys held are known (PlayerInput), which gives
 * the cleanest facts of all: a vanilla client does not jump without the jump
 * key (auto-jump presses it too) and does not gain speed with no key held.
 */
public final class MovementFeatures {

    /** Friction of the block a player stands on, by block-state raw id. */
    public interface BlockInfo {
        float slipperiness(int stateRawId);
        /** NaN means the recorded item cannot establish a use contract. */
        default float useMultiplier(int itemRawId) { return Float.NaN; }
        default boolean spear(int itemRawId) { return false; }
    }

    // Registry properties are functions of raw IDs. Keep only the last result of
    // each lookup for this replay: even absence of a usable multiplier is stable.
    static BlockInfo local(BlockInfo source) {
        return source == null || source instanceof Materials ? source : new Materials(source);
    }

    private static final class Materials implements BlockInfo {
        private final BlockInfo source;
        private int block, item, weapon;
        private boolean hasBlock, hasItem, hasWeapon, spear;
        private float slip, use;

        Materials(BlockInfo source) { this.source = source; }

        public float slipperiness(int raw) {
            if (!hasBlock || block != raw) {
                slip = source.slipperiness(raw);
                block = raw;
                hasBlock = true;
            }
            return slip;
        }

        public float useMultiplier(int raw) {
            if (!hasItem || item != raw) {
                use = source.useMultiplier(raw);
                item = raw;
                hasItem = true;
            }
            return use;
        }

        public boolean spear(int raw) {
            if (!hasWeapon || weapon != raw) {
                spear = source.spear(raw);
                weapon = raw;
                hasWeapon = true;
            }
            return spear;
        }
    }

    /** Environment bits that make a tick unjudgeable. */
    static final int EXCLUDE = ENV_LIQUID | ENV_CLIMBABLE | ENV_WEB | ENV_POWDER | ENV_BUBBLE | ENV_SLIME | ENV_BED
            | ENV_HONEY_OR_SOUL | ENV_SCAFFOLDING | ENV_BERRY | ENV_GLIDING | ENV_VEHICLE | ENV_RIPTIDE | ENV_FLYING
            | ENV_LEVITATION | ENV_PUSHABLE_NEAR | ENV_ENTITY_SUPPORT;
    /** Vertical checks additionally need normal gravity. */
    static final int EXCLUDE_VERTICAL = EXCLUDE | ENV_SLOW_FALLING;

    static final double AIR_ACCEL = 0.026;     // 0.02, ×1.3 sprinting
    static final double SPRINT_JUMP = 0.2;
    static final double ICE_SLIP = 0.989;       // blue ice, the slipperiest; ice and packed ice are 0.98
    static final double GRAVITY = 0.08;
    static final double TOL_GAIN = 0.0035;      // the 0.003 velocity zeroing plus float noise
    static final double TOL_TURN = 0.006;
    static final double TOL_VERT = 0.0105;
    static final int INPUT_MOVE = IN_FORWARD | IN_BACK | IN_LEFT | IN_RIGHT;

    /** Diagnostics: when set, every violation is described here (offline analysis, tests). */
    public static volatile java.util.function.Consumer<String> debug;

    private MovementFeatures() {}

    private static void dbg(Ticks tk, int c, String what, double v) {
        var d = debug;
        if (d != null) {
            d.accept(String.format(java.util.Locale.ROOT, "%d %s %.4f | y %.4f %.4f %.4f | g %b %b %b | env %x",
                    tk.t[c], what, v, tk.y[c - 2], tk.y[c - 1], tk.y[c], tk.ground[c - 2], tk.ground[c - 1], tk.ground[c], tk.env[c]));
        }
    }

    /** One reconstructed client tick. */
    static final class Ticks {
        int n;
        double[] x, y, z;
        boolean[] ground, hcoll, valid, hasPos;
        int[] env, input, groundBlock;
        float[] speed, yaw, pitch;
        long[] t;

        Ticks(int cap) {
            x = new double[cap];
            y = new double[cap];
            z = new double[cap];
            ground = new boolean[cap];
            hcoll = new boolean[cap];
            valid = new boolean[cap];
            hasPos = new boolean[cap];
            env = new int[cap];
            input = new int[cap];
            groundBlock = new int[cap];
            speed = new float[cap];
            yaw = new float[cap];
            pitch = new float[cap];
            t = new long[cap];
        }

        // Geometry is immutable after reconstruction. Only the ordinary stream
        // receives the glide mask; wall and legacy queries own a separate mask.
        private Ticks(Ticks source, boolean[] mask) {
            n = source.n;
            x = source.x; y = source.y; z = source.z; t = source.t;
            ground = source.ground; hcoll = source.hcoll; hasPos = source.hasPos;
            env = source.env; input = source.input; groundBlock = source.groundBlock;
            speed = source.speed; yaw = source.yaw; pitch = source.pitch;
            valid = mask;
        }
    }

    record Streams(Ticks movement, Ticks wall, Ticks response) {}

    static Streams reconstruct(SessionData s, boolean tickMode, boolean[] bad, boolean[] wallBad) {
        boolean[] wallValid = new boolean[tickMode ? clientTickCount(s) : s.moveT.n];
        // The response to velocity must see the very ticks the movement grace
        // masks out. Only duplicate positions invalidate this structural view.
        boolean[] response = tickMode && s.hasInput && s.velT.n > 0 ? new boolean[wallValid.length] : null;
        Ticks tk = tickMode ? byClientTick(s, bad, wallBad, wallValid, response) : byPacket(s, bad, wallBad, wallValid);
        return new Streams(tk, new Ticks(tk, wallValid), response == null ? null : new Ticks(tk, response));
    }

    public static void analyze(SessionData s, FeatureSet out, BlockInfo blocks) {
        int n = s.moveT.n;
        if (n < 10) return;
        boolean[] impulses = ServerImpulse.excluded(s);
        boolean[] bad = excluded(s, true, impulses.clone());
        // Water in a 1 Hz STATE must not mask the dry part of a wall ascent.
        // Per-packet liquid checks and the shorter pre-setback grace still apply.
        boolean[] wallBad = excluded(s, false, impulses.clone());
        boolean tickMode = s.tickEndT.n > 20 && (s.protocol < 0 || s.protocol >= 768);
        if (tickMode) waterWalk(s, out);
        Streams streams = reconstruct(s, tickMode, bad, wallBad);
        Ticks tk = streams.movement(), wallTicks = streams.wall();
        excludeElytraHopDesync(s, tk);
        if (tickMode) stepUps(s, tk, out);
        blocks = local(blocks);
        judge(s, tk, out, blocks);
        MovementPredictionEngine.analyze(s, tk, out, blocks, streams.response());
        wallClimbs(s, wallTicks, out);
        if (dev.bastionac.core.ClientVersion.legacy(s.protocol)) LegacyMovement.analyze(s, tk, wallTicks, out);
        teleports(s, out, impulses);
        groundSpoofs(s, tk, tickMode, bad, out);
    }

    /** A step arrives grounded in a single position update. A jump has intermediate
     * airborne samples, and multiple position updates invalidate a tick. */
    private static void stepUps(SessionData s, Ticks tk, FeatureSet out) {
        int state = -1, events = 0;
        for (int i = 1; i < tk.n; i++) {
            if (!tk.valid[i] || !tk.valid[i - 1] || !tk.hasPos[i] || !tk.hasPos[i - 1]
                    || !tk.ground[i] || !tk.ground[i - 1] || ((tk.env[i] | tk.env[i - 1]) & EXCLUDE_VERTICAL) != 0
                    || ((tk.input[i] | tk.input[i - 1]) & IN_JUMP) != 0) continue;
            double dy = tk.y[i] - tk.y[i - 1];
            if (dy < .75 || dy > 2 || tk.t[i] - tk.t[i - 1] > 150) continue;
            while (state + 1 < s.states.size() && s.states.get(state + 1).t <= tk.t[i]) state++;
            var st = state < 0 ? null : s.states.get(state);
            if (st != null && (st.world == 3 || st.ping > 250 || st.has(ST_TELEPORT_PENDING)
                    || dy <= st.stepHeight + .02)) continue;
            double walk = Math.hypot(tk.x[i] - tk.x[i - 1], tk.z[i] - tk.z[i - 1]);
            if (walk < .02 || walk > .8 || PacketFeatures.delayed(s, tk.t[i])) continue;
            events++;
            out.moment("move.step_up", tk.t[i]);
        }
        if (events >= 3) out.perHour("move.step_up", events, Math.max(1, s.durationMs()) / 3_600_000.0);
    }

    /** Use actual position packets and require uninterrupted forward progress.
     * A wet footprint on a bank is not evidence of unsupported movement. */
    private static void waterWalk(SessionData s, FeatureSet out) {
        int forbidden = (EXCLUDE_VERTICAL & ~ENV_LIQUID) | ENV_SUPPORT | ENV_GROUND_BELOW
                | ENV_FLOOR_FACE | ENV_ICE | ENV_CUSHION;
        int run = 0, state = -1;
        for (int i = 0; i < s.moveT.n; i++) {
            long t = s.moveT.a[i];
            int env = s.moveEnv.a[i];
            if ((env & (forbidden | ENV_LIQUID)) != ENV_LIQUID || (s.moveFlags.a[i] & MV_POS) == 0) {
                run = 0;
                continue;
            }
            while (state + 1 < s.states.size() && s.states.get(state + 1).t <= t) state++;
            var st = state < 0 ? null : s.states.get(state);
            if ((st != null && (exemptMode(st) || st.world == 3 || st.ping > 250
                    || st.has(ST_TELEPORT_PENDING | ST_SWIMMING | ST_CLIMBING)))
                    || PacketFeatures.anyIn(s.useT, t - 1000, t + 100)
                    || PacketFeatures.anyIn(s.vehicleT, t - 1500, t + 100)
                    || PacketFeatures.anyIn(s.tpSentT, t - 1000, t + 100)
                    || PacketFeatures.anyIn(s.corrT, t - 1000, t + 100)
                    || PacketFeatures.anyIn(s.velT, t - 1500, t)) {
                run = 0;
                continue;
            }
            boolean level = i > 0 && s.moveTick.a[i] == s.moveTick.a[i - 1] + 1 && t - s.moveT.a[i - 1] <= 150
                    && Math.abs(s.moveY.a[i] - s.moveY.a[i - 1]) <= .01
                    && Math.hypot(s.moveX.a[i] - s.moveX.a[i - 1], s.moveZ.a[i] - s.moveZ.a[i - 1]) > .05;
            run = level && (s.moveFlags.a[i] & (MV_GROUND | MV_HCOLL)) == MV_GROUND ? run + 1 : 0;
            out.rate("move.water_walk", run >= 8 ? 1 : 0, 1);
            if (run >= 8) out.moment("move.water_walk", t);
        }
    }

    /**
     * 1.21.2+/26.2 clients wearing an elytra can run exact vanilla elytra physics
     * while server-side {@code ENV_GLIDING}/{@code ST_GLIDING} flickers off after takeoff.
     * Excludes contiguous airborne runs ({@code len >= 2}) whose moves match 1:1
     * {@link dev.bastionac.checks.ElytraChecks#glideResidual} within {@code <= 0.004},
     * along with the single-tick takeoff jump impulse and glide-end repeat transitions.
     */
    static void excludeElytraHopDesync(SessionData s, Ticks tk) {
        boolean hasGlide = false;
        for (int i = 0; i < s.states.size(); i++) {
            if (s.states.get(i).has(ST_GLIDING)) {
                hasGlide = true;
                break;
            }
        }
        if (!hasGlide) {
            for (int i = 0; i < tk.n; i++) {
                if ((tk.env[i] & ENV_GLIDING) != 0) {
                    hasGlide = true;
                    break;
                }
            }
        }
        if (!hasGlide || tk.n < 4) return;

        boolean[] matched = new boolean[tk.n];
        for (int i = 2; i < tk.n; i++) {
            if (tk.ground[i] || !tk.valid[i]) continue;
            double dx = tk.x[i] - tk.x[i - 1], dy = tk.y[i] - tk.y[i - 1], dz = tk.z[i] - tk.z[i - 1];
            if (Math.hypot(dx, dz) <= 0.08) continue;
            double vx = tk.x[i - 1] - tk.x[i - 2], vy = tk.y[i - 1] - tk.y[i - 2], vz = tk.z[i - 1] - tk.z[i - 2];
            double res = dev.bastionac.checks.ElytraChecks.glideResidual(
                    vx, vy, vz, dx, dy, dz, tk.yaw[i], tk.pitch[i], tk.yaw[i - 1], tk.pitch[i - 1], GRAVITY);
            if (res <= 0.004) {
                matched[i] = true;
            }
        }

        int i = 2;
        while (i < tk.n) {
            if (!matched[i]) {
                i++;
                continue;
            }
            int start = i;
            while (i + 1 < tk.n && matched[i + 1]) i++;
            int end = i;
            if (end - start + 1 >= 2) {
                for (int k = start; k <= end; k++) {
                    tk.valid[k] = false;
                }
                if (start - 1 >= 1) {
                    double takeDy = tk.y[start - 1] - tk.y[start - 2];
                    if (takeDy >= 0.30 && takeDy <= 0.43) {
                        tk.valid[start - 1] = false;
                    }
                }
                if (end + 1 < tk.n) {
                    double endDy = tk.y[end] - tk.y[end - 1];
                    double nextDy = tk.y[end + 1] - tk.y[end];
                    if (Math.abs(nextDy - endDy) < 0.02) {
                        tk.valid[end + 1] = false;
                    }
                }
            }
            i++;
        }
    }

    /** One position packet carrying a player on foot farther sideways than this (× speed attribute / sprint) is a teleport. */
    static final double TELEPORT_H = 2.0;

    /**
     * Teleports on foot — ClickTP and friends (3.4): one position packet more
     * than {@link #TELEPORT_H} blocks sideways from the previous one, with
     * nothing around it that moves a player (velocity, an explosion, a vehicle,
     * elytra, riptide, flight, creative, a respawn). The server's own
     * teleports only excuse what comes after them: the physics replay sets
     * aside the moves just before a setback too, and that hid exactly the
     * jump that earned the setback.
     */
    /** Creative, spectator, flight or a vehicle: movement that walking rules do not describe. */
    static boolean exemptMode(SessionData.State st) {
        return st.gameMode == 1 || st.gameMode == 3 || st.has(ST_FLYING) || st.has(ST_VEHICLE) || st.has(ST_GLIDING);
    }

    static void teleports(SessionData s, FeatureSet out) {
        teleports(s, out, ServerImpulse.excluded(s));
    }

    private static void teleports(SessionData s, FeatureSet out, boolean[] skip) {
        int n = s.moveT.n;
        long[] t = s.moveT.a;
        markAround(skip, t, n, s.tpSentT, 0, 1500);
        markAround(skip, t, n, s.tpConfT, 0, 500);
        markAround(skip, t, n, s.lifeT, 200, 5000);
        markAround(skip, t, n, s.vehicleT, 200, 1500);
        acknowledgedTeleportArrivals(s, skip);
        int si = 0;
        for (int i = 0; i < n; i++) {
            if (!s.states.isEmpty()) {
                while (si + 1 < s.states.size() && s.states.get(si + 1).t <= t[i]) si++;
                SessionData.State st = s.states.get(si);
                if (st.gameMode == 1 || st.gameMode == 3 || st.has(ST_FLYING) || st.has(ST_VEHICLE)
                        || st.has(ST_GLIDING) || st.has(ST_SLEEPING)
                        || st.has(ST_AUTH_FROZEN) || st.has(ST_STAFF_FROZEN)) {
                    skip[i] = true;
                }
                // Lying down moves the player onto the bed in one packet, between two 1 Hz states:
                // the state after the move already says asleep (4,4 blocks in one move, prior incident).
                if (si + 1 < s.states.size() && s.states.get(si + 1).has(ST_SLEEPING)) skip[i] = true;
                if (si + 1 < s.states.size() && exemptMode(s.states.get(si + 1))) skip[i] = true;
            }
            int env = s.moveEnv.a[i];
            if ((env & (ENV_FLYING | ENV_VEHICLE)) != 0) skip[i] = true;
            // Elytra and riptide carry on for a while after the flag drops.
            if ((env & (ENV_GLIDING | ENV_RIPTIDE)) != 0) markRange(skip, t, n, t[i], t[i] + 1500);
        }
        // Vertical teleports additionally exempt slime/bed bounces, levitation, fluids, bubbles and slow falling.
        boolean[] vertSkip = skip.clone();
        for (int i = 0; i < n; i++) {
            if ((s.moveEnv.a[i] & (ENV_SLIME | ENV_BED | ENV_LEVITATION | ENV_LIQUID | ENV_BUBBLE | ENV_SLOW_FALLING)) != 0) {
                markRange(vertSkip, t, n, t[i], t[i] + 1500);
            }
        }
        int count = 0, vertCount = 0;
        boolean have = false;
        double px = 0, py = 0, pz = 0;
        long prevPosT = Long.MIN_VALUE;
        int li = 0, siState = 0;
        for (int i = 0; i < n; i++) {
            if ((s.moveFlags.a[i] & MV_POS) == 0) continue;
            // Reset position anchor after death/respawn/world changes even if a slow load screen exceeds 5 s.
            while (li < s.lifeT.n && s.lifeT.a[li] <= t[i]) {
                int kind = s.lifeKind.n > li ? s.lifeKind.a[li] : 0;
                if (have && s.lifeT.a[li] > prevPosT
                        && (kind == LIFE_DEATH || kind == LIFE_RESPAWN || kind == LIFE_WORLD || kind == 0)) {
                    have = false;
                }
                li++;
            }
            while (!s.states.isEmpty() && siState + 1 < s.states.size() && s.states.get(siState + 1).t <= t[i]) siState++;
            double x = s.moveX.a[i], y = s.moveY.a[i], z = s.moveZ.a[i];
            if (have) {
                // Environment is sampled before the server applies the launch. Require the
                // very next sample to confirm it and keep larger displacements visible.
                boolean launch = i + 1 < n && (s.moveEnv.a[i + 1] & ENV_RIPTIDE) != 0
                        && t[i + 1] - t[i] <= 100 && (s.moveTick.n <= i + 1 || s.moveTick.a[i + 1] - s.moveTick.a[i] <= 1)
                        && Math.hypot(Math.hypot(x - px, z - pz), y - py) <= 3.5;
                if (!skip[i] && !launch) {
                    double limit = TELEPORT_H * Math.max(1.0, s.moveSpeed.a[i] / 0.13);
                    if (Math.hypot(x - px, z - pz) > limit && !bedEntry(s, i, px, py, pz)) {
                        count++;
                        out.moment("move.teleport", t[i]);
                    }
                }
                if (!vertSkip[i] && !launch) {
                    double gravity = !s.states.isEmpty() && s.states.get(siState).gravity > 0
                            ? s.states.get(siState).gravity : GRAVITY;
                    double jumpStr = !s.states.isEmpty() && s.states.get(siState).jumpStrength > 0
                            ? s.states.get(siState).jumpStrength : 0.42;
                    double maxDown = Math.max(6.0, 49.0 * gravity * 1.5);
                    double maxUp = Math.max(2.0, jumpStr * 3.0 + 0.8);
                    double dy = y - py;
                    if (dy < -maxDown || dy > maxUp) {
                        vertCount++;
                        out.moment("move.vert_teleport", t[i]);
                    }
                }
            }
            px = x;
            py = y;
            pz = z;
            prevPosT = t[i];
            have = true;
        }
        double hours = Math.max(1e-6, s.durationMs() / 3_600_000.0);
        out.perHour("move.teleport", count, hours);
        if (vertCount > 0 || hours >= 0.01) {
            out.perHour("move.vert_teleport", vertCount, hours);
        }
    }

    /** A short sleep can start and end between STATE snapshots. Match the click on
     * the mattress to its head and confirm the bed under the arriving player. */
    private static boolean bedEntry(SessionData s, int i, double px, double py, double pz) {
        if (s.placeT.n == 0 || s.moveTick.n != s.moveT.n) return false;
        long t = s.moveT.a[i];
        int p = lowerBound(s.placeT.a, s.placeT.n, t + 1) - 1;
        while (p >= 0 && s.placeMoves.a[p] > i) p--;
        if (p < 0 || t - s.placeT.a[p] > 300 || s.placeFace.a[p] != 1
                || Math.abs(s.placeHY.a[p] - .5625) > .001) return false;
        long block = s.placePos.a[p];
        int bx = MiningFeatures.unpackX(block), by = MiningFeatures.unpackY(block), bz = MiningFeatures.unpackZ(block);
        double x = s.moveX.a[i], y = s.moveY.a[i], z = s.moveZ.a[i];
        if (Math.abs(px - bx - .5) > 3 || Math.abs(pz - bz - .5) > 3 || Math.abs(py - by) > 2
                || Math.abs(Math.floor(x) - bx) + Math.abs(Math.floor(z) - bz) > 1
                || Math.abs(x - Math.floor(x) - .5) > .1 || Math.abs(z - Math.floor(z) - .5) > .1
                || y < by + .55 || y > by + .70) return false;
        for (int j = i + 1; j < s.moveT.n && j <= i + 2 && s.moveT.a[j] - t <= 150
                && s.moveTick.a[j] - s.moveTick.a[i] <= 2; j++) {
            if (Math.hypot(s.moveX.a[j] - x, s.moveZ.a[j] - z) > .15 || Math.abs(s.moveY.a[j] - y) > .15) break;
            if ((s.moveEnv.a[j] & ENV_BED) != 0) return true;
        }
        return false;
    }

    /** A delayed handshake excuses its exact destination once, regardless of a server pause. */
    private static void acknowledgedTeleportArrivals(SessionData s, boolean[] skip) {
        int sentCount = Math.min(s.tpSentT.n, Math.min(s.tpSentId.n,
                Math.min(s.tpX.n, Math.min(s.tpY.n, s.tpZ.n))));
        int confirmedCount = Math.min(s.tpConfT.n, Math.min(s.tpConfId.n, s.tpConfValid.n));
        int sent = 0, confirmation = 0, pending = -1;
        boolean confirmed = false, arrived = false, seenConfirmation = false;
        for (int i = 0; i < s.moveT.n; i++) {
            if ((s.moveFlags.a[i] & MV_POS) == 0) continue;
            long time = s.moveT.a[i];
            // A replacement destination invalidates every earlier handshake.
            while (sent < sentCount && s.tpSentT.a[sent] <= time) {
                pending = sent++;
                confirmed = false;
                arrived = seenConfirmation = false;
            }
            while (confirmation < confirmedCount && s.tpConfT.a[confirmation] <= time
                    && (s.tpConfMoves.n <= confirmation || s.tpConfMoves.a[confirmation] <= i)) {
                // A stalled stream may contain old positions between the send and the
                // confirmation. Only the exact, duplicated arrival in the same client
                // tick immediately after the recorded confirmation identifies that case.
                if (sent > 0 && s.tpConfId.a[confirmation] == s.tpSentId.a[sent - 1]
                        && s.tpConfT.a[confirmation] >= s.tpSentT.a[sent - 1] && !seenConfirmation) {
                    seenConfirmation = true;
                    boolean valid = s.tpConfValid.a[confirmation] != 0;
                    if (pending >= 0) confirmed = valid;
                    else if (valid && !arrived && s.tpConfMoves.n > confirmation && s.tpConfMoves.a[confirmation] == i
                            && time - s.tpConfT.a[confirmation] <= 1000 && s.tickEndT.n > 20
                            && i + 1 < s.moveT.n && i + 1 < s.moveTick.n && s.moveTick.a[i] == s.moveTick.a[i + 1]
                            && s.moveT.a[i + 1] == time && (s.moveFlags.a[i + 1] & MV_POS) != 0
                            && atTarget(s, i, sent - 1) && atTarget(s, i + 1, sent - 1)) skip[i] = true;
                }
                confirmation++;
            }
            if (!seenConfirmation && !arrived && sent > 0) arrived = atTarget(s, i, sent - 1);
            if (pending >= 0) {
                // The writer records vanilla's resolved absolute target. Compare the
                // same 1/4096 grid as the position stream, including the vertical axis.
                if (confirmed && atTarget(s, i, pending)) skip[i] = true;
                // The first position consumes the handshake even before confirmation
                // or on a mismatch; a later jump cannot reuse an old destination.
                pending = -1;
                confirmed = false;
            }
        }
    }

    private static boolean atTarget(SessionData s, int move, int id) {
        return sameQuantizedPosition(s.moveX.a[move], s.tpX.a[id])
                && sameQuantizedPosition(s.moveY.a[move], s.tpY.a[id])
                && sameQuantizedPosition(s.moveZ.a[move], s.tpZ.a[id]);
    }

    private static boolean sameQuantizedPosition(double observed, double target) {
        return Double.isFinite(observed) && Double.isFinite(target)
                && Math.round(observed * Q) == Math.round(target * Q);
    }

    // ---------------------------------------------------------------- exclusions

    /** Moves too close to anything that legitimately moves a player. */
    static boolean[] excluded(SessionData s) {
        return excluded(s, true, ServerImpulse.excluded(s));
    }

    private static boolean[] excluded(SessionData s, boolean excludeWetState, boolean[] bad) {
        int n = s.moveT.n;
        long[] t = s.moveT.a;
        // A setback must not erase the wall ascent which caused it. Keep the
        // existing post-setback grace; only ordinary replay excludes earlier ticks.
        markAround(bad, t, n, s.tpSentT, excludeWetState ? 100 : 0, 700);
        markAround(bad, t, n, s.tpConfT, excludeWetState ? 100 : 0, 500);
        markAround(bad, t, n, s.corrT, excludeWetState ? 100 : 0, 700);
        markAround(bad, t, n, s.lifeT, 200, 5000);
        markAround(bad, t, n, s.vehicleT, 200, 1500);
        // Slime / bed bounces & levitation tails: the residual flight / lag-flushed tail after contact/effect ends.
        for (int i = 0; i < n; i++) {
            if ((s.moveEnv.a[i] & (ENV_SLIME | ENV_BED)) != 0) markRange(bad, t, n, t[i], t[i] + 1200);
            if ((s.moveEnv.a[i] & ENV_LEVITATION) != 0) markRange(bad, t, n, t[i], t[i] + 3000);
        }
        // Creative / spectator / flying / sleeping / riding per the 1 Hz state.
        int si = 0;
        for (int i = 0; i < n; i++) {
            while (si + 1 < s.states.size() && s.states.get(si + 1).t <= t[i]) si++;
            if (s.states.isEmpty()) break;
            SessionData.State st = s.states.get(si);
            if (st.gameMode == 1 || st.gameMode == 3 || st.has(ST_FLYING) || st.has(ST_SLEEPING)
                    || st.has(ST_VEHICLE) || st.has(ST_GLIDING) || st.has(ST_AUTH_FROZEN)
                    || st.has(ST_STAFF_FROZEN) || st.has(ST_LAVA) || (excludeWetState && st.has(ST_WATER))) {
                bad[i] = true;
            }
            // The state is sampled once a second: the moves of the second in which the game mode
            // switched to creative or spectator belong to the new mode (3.7.0 b21, prior incident: an
            // operator's spectator flight read as "rise against gravity 4.5%").
            if (si + 1 < s.states.size() && exemptMode(s.states.get(si + 1))) bad[i] = true;
        }
        return bad;
    }

    private static void markAround(boolean[] bad, long[] t, int n, dev.bastionac.telemetry.Prim.Longs ev, long before, long after) {
        for (int i = 0; i < ev.n; i++) markRange(bad, t, n, ev.a[i] - before, ev.a[i] + after);
    }

    private static void markRange(boolean[] bad, long[] t, int n, long from, long to) {
        int lo = lowerBound(t, n, from);
        for (int i = lo; i < n && t[i] <= to; i++) bad[i] = true;
    }

    static int lowerBound(long[] a, int n, long key) {
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < key) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    // ---------------------------------------------------------------- tick reconstruction

    /**
     * 1.21.2+: one sample per client tick. A tick with no packet is a tick in
     * which the client moved less than 2·10⁻⁴ (vanilla does not report less)
     * — the position carries over. A tick with two position packets is a
     * teleport answer or a cheat; either way it is not judged.
     */
    static Ticks byClientTick(SessionData s, boolean[] bad) {
        return byClientTick(s, bad, null, null, null);
    }

    private static int clientTickCount(SessionData s) {
        int last = s.moveTick.a[s.moveT.n - 1];
        return Math.max(1, Math.min(last - s.moveTick.a[0] + 1, 2_000_000));
    }

    private static Ticks byClientTick(SessionData s, boolean[] bad, boolean[] wallBad, boolean[] wallValid,
                                      boolean[] response) {
        int n = s.moveT.n;
        int first = s.moveTick.a[0], len = clientTickCount(s);
        Ticks tk = new Ticks(len);
        tk.n = len;
        double px = s.moveX.a[0], py = s.moveY.a[0], pz = s.moveZ.a[0];
        boolean g = (s.moveFlags.a[0] & MV_GROUND) != 0;
        int env = s.moveEnv.a[0], input = s.moveInput.a[0], gb = s.moveGround.a[0];
        float speed = s.moveSpeed.a[0];
        float yaw = firstYaw(s);
        float pitch = firstPitch(s);
        int mi = 0;
        boolean lastBad = false, lastWallBad = false;
        for (int k = 0; k < len; k++) {
            int tick = first + k;
            int posCount = 0;
            boolean hc = false, tickBad = false, wallTickBad = false;
            long tt = mi < n ? s.moveT.a[Math.min(mi, n - 1)] : s.moveT.a[n - 1];
            while (mi < n && s.moveTick.a[mi] == tick) {
                int f = s.moveFlags.a[mi];
                if ((f & MV_POS) != 0) {
                    posCount++;
                    px = s.moveX.a[mi];
                    py = s.moveY.a[mi];
                    pz = s.moveZ.a[mi];
                }
                g = (f & MV_GROUND) != 0;
                hc |= (f & MV_HCOLL) != 0;
                env = s.moveEnv.a[mi];
                input = s.moveInput.a[mi];
                gb = s.moveGround.a[mi];
                speed = s.moveSpeed.a[mi];
                if ((f & MV_LOOK) != 0) {
                    yaw = s.moveYaw.a[mi];
                    pitch = s.movePitch.a[mi];
                }
                tt = s.moveT.a[mi];
                lastBad = bad[mi];
                tickBad |= lastBad;
                if (wallValid != null) {
                    lastWallBad = wallBad[mi];
                    wallTickBad |= lastWallBad;
                }
                mi++;
            }
            // A tick without a packet is the last packet's state carried on:
            // hovering in creative flight sends nothing, and those silent ticks
            // were judged as a survival player defying gravity (3.4 — an
            // operator flying in creative read as 65% "rise").
            if (posCount == 0) {
                tickBad |= lastBad;
                wallTickBad |= lastWallBad;
            }
            tk.hasPos[k] = posCount > 0;
            tk.x[k] = px;
            tk.y[k] = py;
            tk.z[k] = pz;
            tk.ground[k] = g;
            tk.hcoll[k] = hc;
            tk.env[k] = env;
            tk.input[k] = input;
            tk.groundBlock[k] = gb;
            tk.speed[k] = speed;
            tk.yaw[k] = yaw;
            tk.pitch[k] = pitch;
            tk.t[k] = tt;
            tk.valid[k] = posCount <= 1 && !tickBad;
            if (wallValid != null) wallValid[k] = posCount <= 1 && !wallTickBad;
            if (response != null) response[k] = posCount <= 1;
        }
        return tk;
    }

    /**
     * Older clients (no tick ends of their own): every position packet is one
     * tick while the player keeps moving — vanilla reports a position every
     * tick it moves. A gap breaks the chain.
     */
    static Ticks byPacket(SessionData s, boolean[] bad) {
        return byPacket(s, bad, null, null);
    }

    private static Ticks byPacket(SessionData s, boolean[] bad, boolean[] wallBad, boolean[] wallValid) {
        int n = s.moveT.n;
        Ticks tk = new Ticks(n);
        int k = 0;
        long prevT = Long.MIN_VALUE;
        float yaw = firstYaw(s);
        float pitch = firstPitch(s);
        for (int i = 0; i < n; i++) {
            if ((s.moveFlags.a[i] & MV_LOOK) != 0) {
                yaw = s.moveYaw.a[i];
                pitch = s.movePitch.a[i];
            }
            if ((s.moveFlags.a[i] & MV_POS) == 0) continue;
            tk.hasPos[k] = true;
            tk.yaw[k] = yaw;
            tk.pitch[k] = pitch;
            tk.x[k] = s.moveX.a[i];
            tk.y[k] = s.moveY.a[i];
            tk.z[k] = s.moveZ.a[i];
            tk.ground[k] = (s.moveFlags.a[i] & MV_GROUND) != 0;
            tk.hcoll[k] = (s.moveFlags.a[i] & MV_HCOLL) != 0;
            tk.env[k] = s.moveEnv.a[i];
            tk.input[k] = s.moveInput.a[i];
            tk.groundBlock[k] = s.moveGround.a[i];
            tk.speed[k] = s.moveSpeed.a[i];
            tk.t[k] = s.moveT.a[i];
            boolean contiguous = prevT == Long.MIN_VALUE || (s.moveT.a[i] >= prevT && s.moveT.a[i] - prevT <= 250);
            tk.valid[k] = !bad[i] && contiguous;
            if (wallValid != null) wallValid[k] = !wallBad[i] && contiguous;
            prevT = s.moveT.a[i];
            k++;
        }
        tk.n = k;
        return tk;
    }

    // ---------------------------------------------------------------- the judgement

    private static void wallClimbs(SessionData s, Ticks tk, FeatureSet out) {
        long judged=0,hits=0;
        int run=0,start=0,si=0;
        double height=0;
        BurstWindow burst=new BurstWindow(30,4,10);
        int mask=EXCLUDE_VERTICAL | ENV_GROUND_BELOW | ENV_FLOOR_FACE;
        for(int c=1;c<=tk.n;c++) {
            boolean eligible=false;
            double dy=0;
            if(c<tk.n) {
                while(si+1<s.states.size()&&s.states.get(si+1).t<=tk.t[c])si++;
                boolean normalAttributes=s.states.isEmpty() ||
                        (s.states.get(si).jumpStrength<=0.421f && Math.abs(s.states.get(si).gravity-.08f)<.001f);
                eligible=tk.valid[c-1]&&tk.valid[c]&&!tk.ground[c-1]&&!tk.ground[c]
                        &&tk.hcoll[c-1]&&tk.hcoll[c]&&((tk.env[c-1]|tk.env[c])&mask)==0&&normalAttributes;
                dy=tk.y[c]-tk.y[c-1];
                if(eligible)judged++;
            }
            if(eligible&&dy>.16&&dy<1.5) {
                if(run==0)start=c;
                run++;height+=dy;
            } else {
                // A vanilla jump or a one-block shore/step cannot sustain this
                // ascent without support, whether slow (6+ ticks) or fast (3+ ticks > 1.8m).
                if((run>=6&&height>1.5)||(run>=3&&height>1.8)) {
                    hits+=run;
                    for(int k=start;k<start+run;k++) {
                        out.moment("move.wall_climb",tk.t[k]);
                        burst.record(true);
                    }
                } else {
                    for(int k=0;k<run;k++) burst.record(false);
                }
                if(eligible) burst.record(false);
                run=0;height=0;
            }
        }
        out.rate("move.wall_climb",burst.effectiveHits(hits,judged),judged);
    }

    /** How far ahead the first sprinting step may be from the server's word that it sprints. */
    private static final int SPRINT_LAG_TICKS = 6;

    /**
     * A run starts on the client before the server has read it. The first step is 0.027 faster
     * than a walk, on a good connection and a bad one alike: prior incident this alone read as "разгон по
     * земле" ten times the norm. A step taken just before the sprint shows up is that sprint.
     */
    private static boolean sprintFollows(Ticks tk, int c) {
        for (int i = c + 1; i <= c + SPRINT_LAG_TICKS && i < tk.n; i++) {
            if ((tk.env[i] & ENV_SPRINTING) != 0 || tk.speed[i] > tk.speed[c] * 1.2f) return true;
        }
        return false;
    }

    static void judge(SessionData s, Ticks tk, FeatureSet out, BlockInfo blocks) {
        // Keys only from a client that sends them itself (1.21.2+). For an older one ViaVersion
        // may make up an empty PlayerInput — every one of its jumps would look keyless.
        boolean keys = s.hasInput && (s.protocol < 0 || s.protocol >= 768);
        long airJudged = 0, airGain = 0, turnJudged = 0, airTurn = 0, groundJudged = 0, groundGain = 0;
        long vertJudged = 0, rise = 0, fallJudged = 0, fallFast = 0;
        long jumps = 0, jumpNoKey = 0, noKeyJudged = 0, noKeyGain = 0, sprintJudged = 0, sprintNoFwd = 0;
        long dirJudged = 0, dirOff = 0;
        java.util.List<Long> airJumps = new java.util.ArrayList<>();
        java.util.List<Long> highJumps = new java.util.ArrayList<>();
        BurstWindow airGainBurst = new BurstWindow(120, 10, 40);
        BurstWindow airTurnBurst = new BurstWindow(120, 10, 40);
        int delayedTurns = 0;
        long firstDelayed = Long.MAX_VALUE, lastDelayed = Long.MIN_VALUE;
        BurstWindow riseBurst = new BurstWindow(120, 24, 60);
        int stateIndex=0;

        for (int c = 2; c < tk.n; c++) {
            while(stateIndex+1<s.states.size()&&s.states.get(stateIndex+1).t<=tk.t[c])stateIndex++;
            // World index 3 groups mod-defined dimensions. The record cannot identify
            // their ability/input contract. Abstain from vanilla key assertions there;
            // packet timing, physical movement and the separate wall ascent stay active.
            boolean customWorld = !s.states.isEmpty() && s.states.get(stateIndex).world == 3;
            boolean vanillaKeys = keys && !customWorld;
            int b = c - 1, a = c - 2;
            if (!tk.valid[a] || !tk.valid[b] || !tk.valid[c]) continue;
            if (((tk.env[a] | tk.env[b] | tk.env[c]) & EXCLUDE) != 0) continue;
            if (tk.hcoll[b] || tk.hcoll[c]) continue;

            double d1x = tk.x[b] - tk.x[a], d1y = tk.y[b] - tk.y[a], d1z = tk.z[b] - tk.z[a];
            double d2x = tk.x[c] - tk.x[b], d2y = tk.y[c] - tk.y[b], d2z = tk.z[c] - tk.z[b];
            boolean ga = tk.ground[a], gb = tk.ground[b], gc = tk.ground[c];

            // A renewed jump impulse while already rising cannot be a landing-and-jump.
            // Requiring three airborne samples, no support under the footprint, and a genuine
            // positive previous dy also leaves steps, edges and falling onto a block alone.
            // Two such events are required before the short-window feature contributes.
            if (!ga && !gb && !gc && d1y > 0.002 && isJumpVelocity(d2y)
                    && d2y > d1y + 0.01
                    && ((tk.env[a] | tk.env[b] | tk.env[c])
                    & (EXCLUDE_VERTICAL | ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE)) == 0) {
                airJumps.add(tk.t[c]);
            }

            // Friction that turned the move of tick b into the velocity tick c starts with.
            double slipA = ga ? slip(blocks, tk.groundBlock[a]) : 1.0;
            // The recorded ground block is the one under the centre of the feet. On an edge or
            // a step vanilla takes the friction from the block actually holding the player, and
            // the recording reads air there (0.6): prior incident a slide down an ice mountain with the
            // keys released was read as 26 "разгонов без клавиш". The ICE bit says ice is under
            // the footprint; with it, ice friction is allowed — the one that keeps more speed.
            if (ga && (tk.env[a] & ENV_ICE) != 0) slipA = Math.max(slipA, ICE_SLIP);
            double f = slipA * 0.91;
            double vx = zero(d1x * f), vz = zero(d1z * f);
            double vh = Math.hypot(vx, vz);
            double d2h = Math.hypot(d2x, d2z);

            boolean jumpTick = gb && !gc && isJumpVelocity(d2y);
            boolean groundTakeoff = gb || ((tk.env[b] & (ENV_SUPPORT | ENV_GROUND_BELOW)) != 0 && Math.abs(d1y) < 1e-6);
            if (groundTakeoff && !gc && d1y <= 0.15
                    && ((tk.env[a] | tk.env[b] | tk.env[c]) & EXCLUDE_VERTICAL) == 0) {
                double jumpStr = !s.states.isEmpty() && s.states.get(stateIndex).jumpStrength > 0
                        ? s.states.get(stateIndex).jumpStrength : 0.42;
                boolean launch = c + 1 < tk.n && (tk.env[c + 1] & ENV_RIPTIDE) != 0
                        && tk.t[c + 1] - tk.t[c] <= 100 && Math.hypot(d2h, d2y) <= 3.5;
                if (!launch && d2y > Math.max(0.65, jumpStr * 1.55) && d2y <= 2.5) {
                    highJumps.add(tk.t[c]);
                    out.moment("move.high_jump", tk.t[c]);
                }
            }
            double slipB = gb ? slip(blocks, tk.groundBlock[b]) : 1.0;
            // The speed attribute is the server's idea of the player's sprint. When the client
            // holds the sprint key but its START_SPRINTING has not reached the server (Via, a
            // reordered packet, a test harness), the attribute lags by exactly the sprint bonus:
            // trust the key and allow it (×1.3) rather than read the client's sprint as a hack.
            double speed = Math.max(0.1, tk.speed[c]);
            if ((tk.env[c] & ENV_SPRINTING) == 0) {
                if ((tk.input[c] & IN_SPRINT) != 0 || sprintFollows(tk, c)) speed *= 1.3;
            } else if (customWorld && tk.speed[c] == .1f) {
                // A custom arena can report sprinting while still publishing the base
                // walk attribute. Allow one vanilla sprint bonus, never stack it.
                speed = .13;
            }
            double accel = gb ? speed * 0.21600002 / (slipB * slipB * slipB) : AIR_ACCEL;
            if (jumpTick) accel += SPRINT_JUMP;

            // ---- horizontal gain (one-sided: collisions only take speed away)
            double gain = d2h - (vh + accel);
            if (gb) {
                if (d2h > 0.01 || vh > 0.01) {
                    groundJudged++;
                    if (gain > TOL_GAIN) {
                        groundGain++;
                        out.moment("move.ground_gain", tk.t[c]);
                        dbg(tk, c, "ground_gain", gain);
                    }
                }
            } else if (!gc || !gb) {
                if (d2h > 0.01 || vh > 0.01) {
                    airJudged++;
                    boolean hit = gain > TOL_GAIN;
                    airGainBurst.record(hit);
                    if (hit) {
                        airGain++;
                        out.moment("move.air_gain", tk.t[c]);
                        dbg(tk, c, "air_gain", gain);
                    }
                }
                // Loss of forward velocity alone is braking. Measure the residual
                // against the forward segment, preserving lateral changes and reversals.
                if (!gb && !gc && d2h > 0.08) {
                    turnJudged++;
                    double along = vh > 0 ? Math.clamp((d2x * vx + d2z * vz) / (vh * vh), 0, 1) : 0;
                    double turn = Math.hypot(d2x - along * vx, d2z - along * vz) - accel;
                    boolean hit = turn > TOL_TURN;
                    // Delivery time can collapse a whole stall into one short burst.
                    // Retain each physical observation but only amplify timely turns.
                    boolean delayed = hit && (PacketFeatures.delayed(s, tk.t[c]) || afterStall(s, tk.t[c]) || !s.states.isEmpty()
                            && Math.abs(s.states.get(stateIndex).t - tk.t[c]) <= 1500 && s.states.get(stateIndex).ping > 300);
                    airTurnBurst.record(hit && !delayed);
                    if (delayed) {
                        delayedTurns++;
                        firstDelayed = Math.min(firstDelayed, tk.t[c]);
                        lastDelayed = Math.max(lastDelayed, tk.t[c]);
                    }
                    if (hit) {
                        airTurn++;
                        out.moment("move.air_turn", tk.t[c]);
                    }
                }
            }

            // ---- vertical: free fall between two airborne ticks
            // A collision with a floor/step can reset dy even when the client's ground
            // flag stays false. Those samples are not free fall (including stationary
            // packets carried across silent ticks). The horizontal replay stays active.
            int support = ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE;
            if (!gb && !gc && ((tk.env[a] | tk.env[b] | tk.env[c]) & EXCLUDE_VERTICAL) == 0
                    && ((tk.env[b] | tk.env[c]) & support) == 0) {
                boolean unloadedChunkFall = Math.abs(d2y + 0.098) < 0.0015 && Math.abs(d1y + 0.098) < 0.0015;
                if (!unloadedChunkFall) {
                    double pred = zero((d1y - GRAVITY) * 0.98);
                    double r = d2y - pred;
                    vertJudged++;
                    boolean hit = r > TOL_VERT;
                    riseBurst.record(hit);
                    if (hit) {
                        rise++;
                        out.moment("move.rise", tk.t[c]);
                        dbg(tk, c, "rise", r);
                    }
                    if (d1y <= 0) {
                        fallJudged++;
                        if (r < -TOL_VERT) {
                            fallFast++;
                            out.moment("move.fall_fast", tk.t[c]);
                        }
                    }
                }
            }

            // ---- the keys (1.21.2+ clients)
            if (vanillaKeys) {
                int in = tk.input[c] | tk.input[b];
                if (jumpTick) {
                    jumps++;
                    if ((in & IN_JUMP) == 0) {
                        jumpNoKey++;
                        out.moment("move.jump_nokey", tk.t[c]);
                    }
                }
                if (gb && gc && (in & INPUT_MOVE) == 0 && (d2h > 0.005 || vh > 0.005)) {
                    noKeyJudged++;
                    if (d2h > vh + 0.01) {
                        noKeyGain++;
                        out.moment("move.move_nokey", tk.t[c]);
                    }
                }
                if (gb && (tk.env[c] & ENV_SPRINTING) != 0) {
                    sprintJudged++;
                    double baseWalk = Math.max(0.1, tk.speed[c] / 1.3);
                    if ((in & IN_FORWARD) == 0 && d2h > Math.max(0.24, baseWalk * 2.25) && d2h > vh + TOL_GAIN) {
                        sprintNoFwd++;
                        out.moment("move.sprint_noforward", tk.t[c]);
                    }
                }
                // ---- the push of this tick must point where the keys point (Strafe / Bhop)
                if (gb && gc && !jumpTick && (in & INPUT_MOVE) != 0) {
                    double ax = d2x - vx, az = d2z - vz;
                    double am = Math.hypot(ax, az);
                    double[] want = inputDirection(in, tk.yaw[c]);
                    if (am > 0.03 && want != null) {
                        dirJudged++;
                        double cos = (ax * want[0] + az * want[1]) / am;
                        if (cos < 0.64) {   // more than ~50° off what the keys ask for
                            dirOff++;
                            out.moment("move.input_dir", tk.t[c]);
                        }
                    }
                }
            }
        }

        out.rate("move.air_gain", airGainBurst.effectiveHits(airGain, airJudged), airJudged);
        out.rate("move.air_turn", airTurnBurst.effectiveHits(airTurn, turnJudged), turnJudged);
        if (delayedTurns > 0 && (lastDelayed - firstDelayed <= 6000 || delayedTurns < 20))
            out.acc("move.air_turn").unverified += delayedTurns;
        out.rate("move.ground_gain", groundGain, groundJudged);
        out.rate("move.rise", riseBurst.effectiveHits(rise, vertJudged), vertJudged);
        out.rate("move.fall_fast", fallFast, fallJudged);
        double hours = Math.max(1e-6, s.durationMs() / 3_600_000.0);
        if (airJumps.size() >= 2) for (long t : airJumps) out.moment("move.air_jump", t);
        out.perHour("move.air_jump", airJumps.size() >= 2 ? airJumps.size() : 0, hours);
        if (!highJumps.isEmpty() || hours >= 0.01) {
            out.perHour("move.high_jump", highJumps.size(), hours);
        }
        if (keys) {
            out.rate("move.jump_nokey", jumpNoKey, jumps);
            out.rate("move.move_nokey", noKeyGain, noKeyJudged);
            out.rate("move.sprint_noforward", sprintNoFwd, sprintJudged);
            out.rate("move.input_dir", dirOff, dirJudged);
        }
    }

    /**
     * The unit direction vanilla pushes a player for these keys at this yaw
     * (Entity.movementInputToVelocity): forward is +z rotated by yaw, left is +x.
     * Null when the keys cancel out.
     */
    static double[] inputDirection(int in, float yawDeg) {
        double fwd = ((in & IN_FORWARD) != 0 ? 1 : 0) - ((in & IN_BACK) != 0 ? 1 : 0);
        double side = ((in & IN_LEFT) != 0 ? 1 : 0) - ((in & IN_RIGHT) != 0 ? 1 : 0);
        double len = Math.hypot(fwd, side);
        if (len < 1e-9) return null;
        fwd /= len;
        side /= len;
        double r = Math.toRadians(yawDeg);
        double sin = Math.sin(r), cos = Math.cos(r);
        return new double[]{side * cos - fwd * sin, fwd * cos + side * sin};
    }

    private static float firstYaw(SessionData s) {
        for (int i = 0; i < s.moveT.n; i++) {
            if ((s.moveFlags.a[i] & MV_LOOK) != 0) return s.moveYaw.a[i];
        }
        return 0f;
    }

    private static float firstPitch(SessionData s) {
        for (int i = 0; i < s.moveT.n; i++) {
            if ((s.moveFlags.a[i] & MV_LOOK) != 0) return s.movePitch.a[i];
        }
        return 0f;
    }

    /** A take-off of vanilla's jump velocity: 0.42, plus 0.1 per Jump Boost level. */
    static boolean isJumpVelocity(double dy) {
        for (int k = 0; k <= 5; k++) {
            if (Math.abs(dy - (0.42 + 0.1 * k)) < 0.004) return true;
        }
        return false;
    }

    /** Vanilla zeroes any velocity component below 0.003 at the start of the tick. */
    static double zero(double v) {
        return Math.abs(v) < 0.003 ? 0 : v;
    }

    private static boolean afterStall(SessionData s, long time) {
        int i = Math.max(1, lowerBound(s.tickEndT.a, s.tickEndT.n, time - 250));
        for (; i < s.tickEndT.n && s.tickEndT.a[i] <= time + 50; i++) {
            if (s.tickEndT.a[i] - s.tickEndT.a[i - 1] >= 350) return true;
        }
        return false;
    }

    private static double slip(BlockInfo blocks, int raw) {
        if (raw < 0 || blocks == null) return 0.6;
        float s = blocks.slipperiness(raw);
        return s <= 0 ? 0.6 : s;
    }

    private static final int GS_EXCLUDE = EXCLUDE_VERTICAL | ENV_ENTITY_SUPPORT | ENV_CUSHION;
    private static final int GS_FLOOR_BITS = ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE;
    private static final int GS_ANY_SUPPORT = ENV_SUPPORT | ENV_GROUND_BELOW | ENV_FLOOR_FACE | ENV_ENTITY_SUPPORT | ENV_CUSHION;

    /**
     * Sustained client {@code onGround} contradictions at low ping:
     * 1) AntiHunger: {@code onGround=false} while resting flat on a verified solid floor.
     * 2) Air GroundSpoof/NoFall: {@code onGround=true} while falling with zero support (only when env ground tracking exists).
     */
    static void groundSpoofs(SessionData s, Ticks tk, boolean tickMode, boolean[] bad, FeatureSet out) {
        int m = s.moveT.n;
        if (m < 10) return;
        boolean hasEnvTracking = false;
        for (int i = 0; i < m; i++) {
            if ((s.moveEnv.a[i] & GS_FLOOR_BITS) != 0) {
                hasEnvTracking = true;
                break;
            }
        }
        boolean hasChunkFlag = false;
        for (SessionData.State st : s.states) {
            if (st.has(ST_CHUNK_LOADED)) {
                hasChunkFlag = true;
                break;
            }
        }
        GroundSpoofAcc acc = new GroundSpoofAcc(out, hasEnvTracking);
        int si = 0, pi = 0, rawGlideIdx = 0;
        long glideUntil = Long.MIN_VALUE;

        if (tickMode) {
            if (tk.n < 2) return;
            for (int c = 1; c < tk.n; c++) {
                long t = tk.t[c];
                while (rawGlideIdx < m && s.moveT.a[rawGlideIdx] <= t) {
                    if ((s.moveEnv.a[rawGlideIdx] & (ENV_GLIDING | ENV_RIPTIDE)) != 0) {
                        glideUntil = Math.max(glideUntil, s.moveT.a[rawGlideIdx] + 1500);
                    }
                    rawGlideIdx++;
                }
                while (si + 1 < s.states.size() && s.states.get(si + 1).t <= t) si++;
                while (pi + 1 < s.pongT.n && s.pongT.a[pi + 1] <= t) pi++;

                double dx = tk.x[c] - tk.x[c - 1];
                double dy = tk.y[c] - tk.y[c - 1];
                double dz = tk.z[c] - tk.z[c - 1];
                long dt = tk.t[c] - tk.t[c - 1];
                boolean stationary = Math.abs(dx) < 1e-6 && Math.abs(dy) < 1e-6 && Math.abs(dz) < 1e-6;
                if (!stationary && dt > 180) acc.stallCooldown = 10;
                else if (acc.stallCooldown > 0) acc.stallCooldown--;

                boolean exempt = !tk.valid[c - 1] || !tk.valid[c] || !isHealthyLowPing(s, si, pi, t, hasChunkFlag)
                        || t <= glideUntil || ((tk.env[c] | tk.env[c - 1]) & GS_EXCLUDE) != 0;
                acc.step(t, exempt, tk.ground[c], tk.env[c], tk.env[c - 1], dy, tk.hasPos[c], 20,
                        tk.hcoll[c] && dx * dx + dz * dz <= .0001);
            }
        } else {
            double px = s.moveX.a[0], py = s.moveY.a[0], pz = s.moveZ.a[0];
            for (int i = 1; i < m; i++) {
                long t = s.moveT.a[i];
                if ((s.moveEnv.a[i] & (ENV_GLIDING | ENV_RIPTIDE)) != 0) {
                    glideUntil = Math.max(glideUntil, t + 1500);
                }
                while (si + 1 < s.states.size() && s.states.get(si + 1).t <= t) si++;
                while (pi + 1 < s.pongT.n && s.pongT.a[pi + 1] <= t) pi++;

                boolean hasPos = (s.moveFlags.a[i] & MV_POS) != 0;
                double x = hasPos ? s.moveX.a[i] : px;
                double y = hasPos ? s.moveY.a[i] : py;
                double z = hasPos ? s.moveZ.a[i] : pz;
                double dx = x - px, dy = y - py, dz = z - pz;
                px = x;
                py = y;
                pz = z;
                long dt = t - s.moveT.a[i - 1];
                boolean stationary = Math.abs(dx) < 1e-6 && Math.abs(dy) < 1e-6 && Math.abs(dz) < 1e-6;
                boolean contiguous = dt >= 0 && dt <= (stationary ? 1250 : 250);
                if (!contiguous) {
                    acc.stallCooldown = 8;
                    acc.resetStreaks();
                    continue;
                }
                if (acc.stallCooldown > 0) acc.stallCooldown--;

                boolean exempt = bad[i - 1] || bad[i] || !isHealthyLowPing(s, si, pi, t, hasChunkFlag)
                        || t <= glideUntil || ((s.moveEnv.a[i] | s.moveEnv.a[i - 1]) & GS_EXCLUDE) != 0;
                int need = stationary && dt >= 400 ? 10 : 20;
                acc.step(t, exempt, (s.moveFlags.a[i] & MV_GROUND) != 0, s.moveEnv.a[i], s.moveEnv.a[i - 1],
                        dy, hasPos, need, (s.moveFlags.a[i] & MV_HCOLL) != 0 && dx * dx + dz * dz <= .0001);
            }
        }
        if (acc.hits > 0 || acc.judged >= 25) {
            out.rate("move.ground_spoof", acc.burst.effectiveHits(acc.hits, acc.judged), acc.judged);
        }
    }

    private static final class GroundSpoofAcc {
        final FeatureSet out;
        final boolean hasEnvTracking;
        final BurstWindow burst = new BurstWindow(100, 20, 25);
        long judged, hits;
        int antiStreak, airStreak, stallCooldown;

        GroundSpoofAcc(FeatureSet out, boolean hasEnvTracking) {
            this.out = out;
            this.hasEnvTracking = hasEnvTracking;
        }

        void resetStreaks() {
            antiStreak = 0;
            airStreak = 0;
        }

        void step(long t, boolean exempt, boolean ground, int env, int prevEnv,
                  double dy, boolean hasPos, int antiThreshold, boolean pinned) {
            if (exempt) {
                resetStreaks();
                return;
            }
            if (!hasPos) return;
            judged++;
            long prevHits = hits;
            // Contact jitter at a wall interrupts only the flat-floor sequence.
            if (!pinned && !ground && Math.abs(dy) < 1e-6
                    && (env & GS_FLOOR_BITS) == GS_FLOOR_BITS
                    && (prevEnv & (ENV_SUPPORT | ENV_GROUND_BELOW)) != 0) {
                antiStreak++;
                if (antiStreak == antiThreshold) {
                    hits += antiThreshold;
                    out.moment("move.ground_spoof", t);
                } else if (antiStreak > antiThreshold) {
                    hits++;
                    out.moment("move.ground_spoof", t);
                }
            } else {
                antiStreak = 0;
            }
            if (hasEnvTracking && stallCooldown == 0 && ground
                    && (env & GS_ANY_SUPPORT) == 0 && dy < -0.08) {
                airStreak++;
                if (airStreak == 4) {
                    hits += 4;
                    out.moment("move.ground_spoof", t);
                } else if (airStreak > 4) {
                    hits++;
                    out.moment("move.ground_spoof", t);
                }
            } else {
                airStreak = 0;
            }
            burst.record((int) (hits - prevHits));
        }
    }

    /**
     * Tracks the densest burst of violations over a sliding window of judged ticks so a
     * brief cheat toggle inside a longer honest session is not diluted below detection.
     */
    private static final class BurstWindow {
        private final int[] ring;
        private final int minHits;
        private final int minDen;
        private int head, count, sum;
        private double bestRate;

        BurstWindow(int size, int minHits, int minDen) {
            this.ring = new int[size];
            this.minHits = minHits;
            this.minDen = minDen;
        }

        void record(boolean hit) {
            record(hit ? 1 : 0);
        }

        void record(int hitWeight) {
            if (count == ring.length) {
                sum -= ring[head];
            } else {
                count++;
            }
            ring[head] = hitWeight;
            sum += hitWeight;
            head = (head + 1) % ring.length;
            if (count >= minDen && sum >= minHits) {
                double rate = Math.min(1.0, (double) sum / count);
                if (rate > bestRate) bestRate = rate;
            }
        }

        double effectiveHits(long totalHits, long totalJudged) {
            return totalJudged > 0 ? Math.max(totalHits, bestRate * totalJudged) : totalHits;
        }
    }

    private static boolean isHealthyLowPing(SessionData s, int si, int pi, long t, boolean hasChunkFlag) {
        if (!s.states.isEmpty()) {
            SessionData.State st = s.states.get(si);
            if (st.ping > 180 || st.mspt > 55 || st.lastTickMs > 120 || st.has(ST_TELEPORT_PENDING)) {
                return false;
            }
            if (hasChunkFlag && !st.has(ST_CHUNK_LOADED)) return false;
            if (si + 1 < s.states.size() && exemptMode(s.states.get(si + 1))) return false;
        }
        if (s.pongT.n > 0 && s.pongT.a[pi] <= t && t - s.pongT.a[pi] <= 10_000 && s.pongRtt.a[pi] > 220) {
            return false;
        }
        return true;
    }
}
