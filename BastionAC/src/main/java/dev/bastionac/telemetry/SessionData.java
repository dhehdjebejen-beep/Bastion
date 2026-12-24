package dev.bastionac.telemetry;

import java.util.ArrayList;
import java.util.List;

/**
 * One decoded session (or the part of it inside a time window), as parallel
 * primitive arrays. Each movement sample also carries the input, environment,
 * friction block and speed attribute that were current when it arrived, so
 * the analyzers never have to re-walk the stream to know the context.
 */
public final class SessionData {

    public int formatVersion;
    public String headerJson = "";
    public String uuid = "";
    public String name = "";
    public long startMs;
    /** The file ended without its gzip trailer (still being written, or the server died). */
    public boolean truncated;
    public long records;

    // ---------------------------------------------------------------- movement
    public final Prim.Longs moveT = new Prim.Longs();
    public final Prim.Ints moveFlags = new Prim.Ints();
    /** Absolute position after the packet; the previous one repeated when the packet had none. */
    public final Prim.Doubles moveX = new Prim.Doubles(), moveY = new Prim.Doubles(), moveZ = new Prim.Doubles();
    /** NaN when the packet carried no rotation. */
    public final Prim.Floats moveYaw = new Prim.Floats(), movePitch = new Prim.Floats();
    public final Prim.Ints moveInput = new Prim.Ints();
    public final Prim.Ints moveEnv = new Prim.Ints();
    public final Prim.Ints moveGround = new Prim.Ints();
    public final Prim.Floats moveSpeed = new Prim.Floats();
    /** Index of the client tick (count of tick ends before this packet). */
    public final Prim.Ints moveTick = new Prim.Ints();
    /** Index of the server tick (count of server-tick markers before this packet). */
    public final Prim.Ints moveServerTick = new Prim.Ints();
    /** True once a PlayerInput packet was ever seen (1.21.2+ client speaking for itself). */
    public boolean hasInput;

    public final Prim.Longs tickEndT = new Prim.Longs();
    /** Derived read-time context, not a telemetry record: the file's complete
     * client clock from its valid header start through the requested upper bound.
     * Keeping the prefix prevents a cropped window from losing an earlier pause. */
    public boolean clockHistoryAvailable;
    public long clockTicks;
    public long clockToMs = Long.MIN_VALUE;
    public final Prim.Longs serverTickT = new Prim.Longs();
    public final Prim.Longs inputT = new Prim.Longs();
    public final Prim.Ints inputBits = new Prim.Ints();
    /** Environment changes can arrive between movement samples. */
    public final Prim.Longs envT = new Prim.Longs();
    public final Prim.Ints envBits = new Prim.Ints();

    // ---------------------------------------------------------------- server corrections
    public final Prim.Longs tpSentT = new Prim.Longs();
    public final Prim.Ints tpSentId = new Prim.Ints();
    public final Prim.Doubles tpX = new Prim.Doubles(), tpY = new Prim.Doubles(), tpZ = new Prim.Doubles();
    public final Prim.Longs tpConfT = new Prim.Longs();
    public final Prim.Ints tpConfId = new Prim.Ints();
    public final Prim.Ints tpConfValid = new Prim.Ints();
    /** Stream offsets disambiguate movement and confirmations in the same millisecond. */
    public final Prim.Ints tpConfMoves = new Prim.Ints();
    public final Prim.Longs corrT = new Prim.Longs();
    public final Prim.Ints corrReason = new Prim.Ints();
    public final Prim.Doubles corrCX = new Prim.Doubles(), corrCY = new Prim.Doubles(), corrCZ = new Prim.Doubles();
    public final Prim.Doubles corrSX = new Prim.Doubles(), corrSY = new Prim.Doubles(), corrSZ = new Prim.Doubles();
    public final Prim.Ints corrBlock = new Prim.Ints();
    public final Prim.Longs velT = new Prim.Longs();
    public final Prim.Floats velX = new Prim.Floats(), velY = new Prim.Floats(), velZ = new Prim.Floats();
    public final Prim.Ints velExplosion = new Prim.Ints();
    public record ImpulseWindow(int velocity, int endMove, int endEnv, long ping, long ack, int moves,
                                double minimum, double anchorX, double anchorZ) {}
    public final List<ImpulseWindow> impulseWindows = new ArrayList<>();

    // ---------------------------------------------------------------- state
    public final List<State> states = new ArrayList<>();
    /** Context for the first glide steps of a cropped replay, not an in-window sample. */
    public State priorState;

    public static final class State {
        public long t, serverTick;
        public float mspt, lastTickMs, timerBalance, timerWorst;
        public int ping;
        public double x, y, z;
        public float yaw, pitch, health, speedAttr, gravity, jumpStrength, stepHeight;
        public int food, gameMode, flags, world, blockAtFeet, vehicleType;
        public int[] effects = new int[0];

        public boolean has(int flag) {
            return (flags & flag) != 0;
        }
    }

    // ---------------------------------------------------------------- world
    public final Prim.Longs actionT = new Prim.Longs();
    public final Prim.Ints actionTick = new Prim.Ints();
    /** Stream offsets at the action, including records with the same arrival time. */
    public final Prim.Ints actionMoves = new Prim.Ints(), actionSlots = new Prim.Ints();
    public final Prim.Ints actionServerTick = new Prim.Ints();
    public final Prim.Ints actionKind = new Prim.Ints();
    public final Prim.Longs actionPos = new Prim.Longs();
    public final Prim.Ints actionFace = new Prim.Ints();
    public final Prim.Ints actionState = new Prim.Ints();
    public final Prim.Floats actionBreakTicks = new Prim.Floats();
    public final Prim.Ints actionTool = new Prim.Ints();
    public final Prim.Ints actionExposed = new Prim.Ints();

    public final Prim.Longs brokenT = new Prim.Longs();
    public final Prim.Longs brokenPos = new Prim.Longs();
    public final Prim.Ints brokenState = new Prim.Ints();
    public final Prim.Ints brokenExposed = new Prim.Ints();
    /** World index (TelemetryFormat.worldIndex) the block was broken in. */
    public final Prim.Ints brokenWorld = new Prim.Ints();
    /** Y of the position stream when each STATE / move was taken is in the arrays above. */
    public int lastWorld;

    public final List<OreContext> oreContexts = new ArrayList<>();
    public final Prim.Longs interactCtxT = new Prim.Longs();
    public final Prim.Ints interactCtxMask = new Prim.Ints();
    public final List<TerrainSnap> terrainSnaps = new ArrayList<>();
    /** File order resolves ties between different block record types in a single millisecond. */
    public final Prim.Longs terrainOrder = new Prim.Longs(), brokenOrder = new Prim.Longs(), placeOrder = new Prim.Longs();

    public record TerrainSnap(long t, long centerBlockPos, int world, int[] cells) {
        /** Recorded block state at offsets -4..4, or -1 for an unloaded cell. */
        public int at(int dx, int dy, int dz) {
            int r = TelemetryFormat.TERRAIN_RADIUS, n = TelemetryFormat.TERRAIN_SIDE;
            int x = java.util.Objects.checkIndex(dx + r, n), y = java.util.Objects.checkIndex(dy + r, n);
            return cells[(x * n + y) * n + java.util.Objects.checkIndex(dz + r, n)];
        }
    }

    public record OreContext(long t, long pos, byte[] cells) {
        /** Cell at offsets −2..2 on each axis. */
        public int at(int dx, int dy, int dz) {
            return cells[(dx + 2) * 25 + (dy + 2) * 5 + (dz + 2)];
        }
    }

    public final Prim.Longs placeT = new Prim.Longs();
    public final Prim.Ints placeMoves = new Prim.Ints();
    public final Prim.Ints placeTick = new Prim.Ints(), placeInside = new Prim.Ints(), placeHand = new Prim.Ints();
    public final Prim.Longs placePos = new Prim.Longs();
    public final Prim.Ints placeFace = new Prim.Ints();
    public final Prim.Floats placeHX = new Prim.Floats(), placeHY = new Prim.Floats(), placeHZ = new Prim.Floats();
    public final Prim.Ints placeItem = new Prim.Ints();
    public final Prim.Ints placeWorld = new Prim.Ints();

    public final Prim.Longs useT = new Prim.Longs();
    /** Existing version-one item payload retained during decoding. */
    public final Prim.Ints useItem = new Prim.Ints(), useHand = new Prim.Ints();
    public final Prim.Floats useYaw = new Prim.Floats(), usePitch = new Prim.Floats();
    /** Last item use before a cropped window; no additional wire record. */
    public int priorUseItem = -1;
    public long priorUseT = Long.MIN_VALUE;
    /** Optional local item contract for a standalone laboratory; never serialized. */
    public transient java.util.function.IntToDoubleFunction itemRange;
    public final Prim.Longs swingT = new Prim.Longs();
    public final Prim.Ints swingTick = new Prim.Ints();
    public final Prim.Ints swingHand = new Prim.Ints();
    public final Prim.Longs slotT = new Prim.Longs();
    public final Prim.Ints slotValue = new Prim.Ints();
    public final Prim.Ints slotServerTick = new Prim.Ints();
    public final Prim.Longs clickT = new Prim.Longs();
    public final Prim.Ints clickScreenOpen = new Prim.Ints();
    /** Retained from the v1 payload. Slot 45 is only the offhand in the player menu. */
    public final Prim.Ints clickSync = new Prim.Ints(), clickSlot = new Prim.Ints(),
            clickButton = new Prim.Ints(), clickAction = new Prim.Ints();
    public final Prim.Longs closeT = new Prim.Longs();

    // ---------------------------------------------------------------- combat
    public final List<Attack> attacks = new ArrayList<>();

    public static final class Attack {
        public long t;
        /** Read-time context in stream order, even in a batch with one arrival timestamp. */
        public int tick = -1, moves, states, actions, slots, uses, world;
        public int targetId, targetType, flags, ping;
        public double eyeX, eyeY, eyeZ, cx, cy, cz;
        public float halfWidth, height, yaw, pitch, distance, aimError, cooldown, tvx, tvy, tvz;

        public boolean has(int flag) {
            return (flags & flag) != 0;
        }
    }

    public final Prim.Longs targetT = new Prim.Longs();
    public final Prim.Ints targetId = new Prim.Ints();
    public final Prim.Floats targetDX = new Prim.Floats(), targetDY = new Prim.Floats(), targetDZ = new Prim.Floats();
    public final Prim.Floats targetHW = new Prim.Floats(), targetH = new Prim.Floats();

    public final Prim.Longs damageT = new Prim.Longs();
    public final Prim.Floats damageAmount = new Prim.Floats();
    public final List<String> damageType = new ArrayList<>();

    // ---------------------------------------------------------------- network
    public final Prim.Longs pongT = new Prim.Longs();
    public final Prim.Ints pongRtt = new Prim.Ints();
    public final Prim.Longs keepAliveT = new Prim.Longs();
    public final Prim.Ints keepAliveRtt = new Prim.Ints();

    /** Complete declarations inside the window. Do not pair a brand with another snapshot's channels. */
    public record ClientSnapshot(long time, String brand, List<String> channels) {}
    public final List<ClientSnapshot> clients = new ArrayList<>();
    public String brand;
    public int protocol = -1;
    public boolean recordsWaterSurface;
    public String locale;
    public int viewDistance = -1;
    public final List<String> channels = new ArrayList<>();

    // ---------------------------------------------------------------- anti-cheat
    public final Prim.Longs flagT = new Prim.Longs();
    public final List<String> flagCheck = new ArrayList<>();
    public final Prim.Floats flagVl = new Prim.Floats();
    public final List<String> flagDetails = new ArrayList<>();
    public final Prim.Longs actT = new Prim.Longs();
    public final Prim.Ints actKind = new Prim.Ints();
    public final List<String> actText = new ArrayList<>();
    public final Prim.Longs lifeT = new Prim.Longs();
    public final Prim.Ints lifeKind = new Prim.Ints();
    public final Prim.Ints lifeWorld = new Prim.Ints();
    public final Prim.Doubles lifeX = new Prim.Doubles(), lifeY = new Prim.Doubles(), lifeZ = new Prim.Doubles();
    public final Prim.Longs noteT = new Prim.Longs();
    public final List<String> notes = new ArrayList<>();
    public final Prim.Longs vehicleT = new Prim.Longs();
    public final Prim.Ints vehicleMounted = new Prim.Ints();
    public final Prim.Longs fireworkT = new Prim.Longs();
    public long priorFireworkT = Long.MIN_VALUE;
    public final Prim.Ints fireworkLife = new Prim.Ints();

    /** First and last timestamp seen in the window. */
    public long firstT = Long.MAX_VALUE, lastT = Long.MIN_VALUE;

    public long durationMs() {
        return lastT >= firstT ? lastT - firstT : 0;
    }
}
