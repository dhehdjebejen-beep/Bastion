package dev.bastionac.core;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.UUID;

/**
 * Per-connection anti-cheat state. Mutated only on the server thread, except
 * the velocity-allowance fields which the network thread may touch (volatile,
 * benign races).
 */
public final class PlayerData {
    public static final int TIMER_WINDOW = 30;

    public final UUID uuid;
    public final String name;
    public final VlTracker vl = new VlTracker();

    /** The check of the latest flag (proactive mode: may its setback bite?). */
    public volatile CheckType lastFlagType;

    public PlayerData(UUID uuid, String name) {
        this.uuid = uuid;
        this.name = name;
    }

    // ------------------------------------------------------------------
    // Exemptions
    // ------------------------------------------------------------------
    public volatile long joinGraceUntil;
    public volatile long respawnGraceUntil;
    /**
     * Another mod announced it is moving this player on purpose (the duel
     * arena, in and out). BigMove re-anchors instead of flagging until then.
     */
    public long serverMoveGraceUntil;
    public long vehicleGraceUntil;
    public long elytraGraceUntil;
    public long riptideGraceUntil;
    public long bounceGraceUntil;

    public volatile long velocityGraceUntil;
    /** The tick the server last threw this player upward, until the landing after it; -1 when none. */
    public volatile long upwardImpulseTick = -1;
    public volatile double velocityBudget;

    public World lastWorld;

    /** Set once the player is being kicked, to stop piling on more checks. */
    public volatile boolean punished;
    /** Set right before the anti-cheat disconnects the player itself, so the disconnect hook can tell our kick from a dodge. */
    public volatile boolean kickedByAc;
    /** Server tick of the last game-mode change (PacketGuard grace for in-flight creative packets). */
    public volatile long gameModeChangedTick = -1_000_000L;

    // ---------------- NoFall by outcome ----------------
    /** Server tick at which vanilla last tried to apply fall damage to this player. */
    public volatile long lastFallDamageTick = -1_000_000L;
    /** Server tick of the last accepted movement packet (fall allowance scales with the gap). */
    public long lastMoveTick = -1_000_000L;
    /** True when the previous packet's position rested on real block support. */
    public boolean lastEnvSupport = true;
    /** Landing awaiting a damage verdict: the tick it happened, or -1. */
    public long pendingFallTick = -1;
    /** Height of the descent that landing ended. */
    public double pendingFallDescent;
    /**
     * Raw fall damage vanilla (or we) actually dealt since this fall began —
     * mid-air "landings" a fake onGround packet triggers included. Compared
     * at the landing against what the whole drop should have cost.
     */
    public double fallDamageRaw;
    /** Movement setback freeze: no movement until this tick (see FreezeManager). */
    public long setbackFreezeUntil = -1;
    /** World where the setback freeze was armed, so cross-world teleports clear it. */
    public World freezeWorld;
    /** True while BastionAC itself is issuing an internal setback/freeze resync teleport. */
    public boolean internalSetbackTeleport;
    /** Where a frozen player is held. */
    public double freezeX, freezeY, freezeZ;
    /** Last wall-clock ms a full ShadowTelemetry evidence snapshot was captured for a sub-alert flag. */
    public long lastFlagEvidenceMs;
    /** Last tick a frozen player was put back (rate limit). */
    public long lastFreezeResyncTick = -1_000_000L;
    /** Last explosion knockback (wind charges included) this player was sent. */
    public long lastExplosionTick = -1_000_000L;
    public double noFallBuffer;

    // ---------------- vehicle movement (BoatFly / VehicleSpeed) ----------------
    public boolean vehicleInit;
    public double lastVehX, lastVehY, lastVehZ;
    public int lastVehicleId = -1;
    public double vehicleBuffer;
    public double vehicleAirBuffer;
    public int vehicleAirTicks;
    /** Horizontal distance of the last accepted vehicle packet — a boat coasting off ice or water decays from it. */
    public double lastVehHDist;
    /** Tick the player mounted; physics needs a moment to settle after boarding. */
    public long vehicleSinceTick = -1_000_000L;
    /** Server tick until which a camel dash impulse / post-dash slide is active. */
    public long camelDashGraceUntil = -1_000_000L;
    /** Wall-clock ms of the last server-side vehicle teleport/setback resync. */
    public volatile long lastVehicleResyncMs = -1_000_000L;
    /** Buffer for vehicle timer overdraws so a single lag flush does not alert immediately. */
    public double vehicleTimerBuffer;
    /** Buffer for player timer overdraws so a single post-login burst does not alert immediately. */
    public double timerBuffer;
    /** Written on server thread, read on Netty thread so Limbo ticks do not drain timer balance. */
    public volatile boolean authFrozen;

    // ---------------- air place ----------------
    public double airPlaceBuffer;
    /** Clicks through a wall, decaying on every clean one (InteractWalls). */
    public double interactWallsBuffer;
    /** Last wall-clock ms and block pos of an InteractWalls refusal (RTT feedback loop guard). */
    public long lastInteractWallsRefuseMs = -1_000_000L;
    public long lastInteractWallsRefusePos = Long.MIN_VALUE;
    private final long[] recentTouchedPos = new long[12];
    private final long[] recentTouchedMs = new long[12];
    private int recentTouchedIdx;

    public void noteTouchedBlock(long posLong, long nowMs) {
        recentTouchedPos[recentTouchedIdx] = posLong;
        recentTouchedMs[recentTouchedIdx] = nowMs;
        recentTouchedIdx = (recentTouchedIdx + 1) % recentTouchedPos.length;
    }

    public boolean wasRecentlyTouched(long posLong, long nowMs, long windowMs) {
        for (int i = 0; i < recentTouchedPos.length; i++) {
            long t = recentTouchedMs[i];
            if (t > 0 && nowMs - t <= windowMs && recentTouchedPos[i] == posLong) return true;
        }
        return false;
    }
    /** A refused block placement under the player (3.4): the top the client may stand on for a moment. */
    public double ghostTopY = Double.NEGATIVE_INFINITY;
    public int ghostX, ghostZ;

    /** A refused block right under the feet, still standing on the client's side of the world. */
    public boolean ghostUnder(long tick, double x, double y, double z) {
        return tick < ghostSupportUntil && Math.abs(x - (ghostX + 0.5)) <= 1.3 && Math.abs(z - (ghostZ + 0.5)) <= 1.3
                && ghostTopY <= y + 0.01 && ghostTopY >= y - 2.6;
    }

    // prior incident: the connection itself stalled. A stall of the tick ends as long as the stall of the
    // moves is the network; a Blink module holds the moves back and lets the tick ends through.
    /** Shortest pause of the tick ends that counts as a stall of the connection. */
    public static final long NET_STALL_MS = 400;
    /** How long after a stall packets may still be arriving in its burst. */
    public static final long NET_STALL_BURST_MS = 3000;
    private volatile long lastTickEndArrivalMs = -1;
    /** Publish one whole episode so the server thread cannot combine two different stalls. */
    private record TickStall(long endMs, long durationMs, boolean fromGrace) {}
    private volatile TickStall lastTickStall;
    private boolean previousTickWasExempt;
    /** Independent native clock, never a source of flags by itself. */
    private final TimerBalance observedTimer = new TimerBalance();
    private boolean timerGraceSeen;
    private volatile long timerGraceExitMs = -1;
    private int lastVerifiedRtt = -1;
    private long lastVerifiedRttAtMs = -1;
    private record Probe(long at, int rtt) {}
    private volatile Probe lastProbe;

    public void noteProbe(long at, int rtt) {
        lastProbe = new Probe(at, rtt);
        noteNetworkRtt(at, rtt);
    }

    public boolean timelyProbe(long now) {
        Probe p = lastProbe;
        return p != null && PacketCadence.timely(now - p.at, p.rtt);
    }
    private volatile long rttSpikeAtMs = -1;

    /** Tick ends seen so far (netty thread only writes). */
    private volatile long clientTicks;
    /** The client tick count stamped on the packet being handled now (server thread). */
    public long currentArrivalTicks = -1;

    public long clientTicks() {
        return clientTicks;
    }

    /**
     * Records the selected arrival clock and returns whether it may be judged.
     * The existing timer still resets during grace. The independent native
     * clock retains the wait needed to verify a later network catch-up burst.
     * Authentication freezes and synthetic tick markers cannot supply that proof.
     */
    public boolean recordTimerArrival(long nowMs, boolean tickEnd, boolean fullyExempt, double bankMs) {
        if (tickEnd) noteTickEnd(nowMs, fullyExempt || authFrozen);
        boolean tickClock = tickEndKind != 2;
        if (authFrozen || !tickClock) {
            observedTimer.requestReset();
            timerGraceSeen = false;
            timerGraceExitMs = -1;
        } else {
            if (tickEnd) observedTimer.onTick(nowMs, bankMs);
            if (fullyExempt) timerGraceSeen = true;
        }
        if (authFrozen || fullyExempt) {
            timer.requestReset();
            timerBuffer = 0;
            return false;
        }
        if (tickEnd != tickClock) return false;
        if (tickClock && timerGraceSeen) {
            timerGraceSeen = false;
            timerGraceExitMs = nowMs;
        }
        timer.onTick(nowMs, bankMs);
        return true;
    }

    /** Only validated server-issued pong/keep-alive responses may call this (Netty thread). */
    public void noteNetworkRtt(long atMs, int rttMs) {
        if (rttMs < 0 || rttMs > 60_000) return;
        if (lastVerifiedRtt >= 0 && lastVerifiedRtt <= 220 && rttMs >= 600
                && atMs >= lastVerifiedRttAtMs && atMs - lastVerifiedRttAtMs <= 10_000) {
            rttSpikeAtMs = atMs;
        }
        lastVerifiedRtt = rttMs;
        lastVerifiedRttAtMs = atMs;
    }

    /**
     * A lost grace-window wait: fresh RTT jump, a stalled native tick stream,
     * a catch-up immediately after grace, and no gain in the independent clock.
     * High ping alone, selective pong delay and genuinely excess ticks fail this proof.
     */
    public boolean provenTimerLag(long atMs) {
        long grace = timerGraceExitMs, spike = rttSpikeAtMs;
        TickStall stall = lastTickStall;
        return tickEndKind != 2 && clientTicks >= 40
                && grace >= 0 && atMs >= grace && atMs - grace <= NET_STALL_BURST_MS
                && stall != null && stall.durationMs() >= 600
                && atMs >= stall.endMs() && atMs - stall.endMs() <= NET_STALL_BURST_MS
                && spike >= 0 && Math.abs(atMs - spike) <= NET_STALL_BURST_MS
                && observedTimer.balance() >= -100;
    }

    /** Netty thread only: repay the verified wait instead of changing the timer threshold. */
    public boolean recoverTimerLag(long atMs) {
        if (!provenTimerLag(atMs)) return false;
        timer.restoreFrom(observedTimer);
        timerBuffer = 0;
        return true;
    }

    public double observedTimerBalance() {
        return observedTimer.balance();
    }

    /** One tick end came off the wire (netty thread). */
    public void noteTickEnd(long nowMs) {
        noteTickEnd(nowMs, false);
    }

    private void noteTickEnd(long nowMs, boolean exempt) {
        clientTicks++;
        long last = lastTickEndArrivalMs;
        lastTickEndArrivalMs = nowMs;
        if (last > 0 && nowMs - last >= NET_STALL_MS) {
            lastTickStall = new TickStall(nowMs, nowMs - last, previousTickWasExempt || exempt);
        }
        previousTickWasExempt = exempt;
    }

    /** Whether a packet that arrived at {@code atMs} came in the burst after a stall of the whole connection. */
    public boolean netStalledNear(long atMs) {
        TickStall stall = lastTickStall;
        if (tickEndKind == 2 || stall == null) return false;
        long spike = rttSpikeAtMs;
        boolean proof = !stall.fromGrace() || (clientTicks >= 40 && spike >= 0
                && Math.abs(atMs - spike) <= NET_STALL_BURST_MS && observedTimer.balance() >= -100);
        return Math.abs(atMs - stall.endMs()) <= NET_STALL_BURST_MS && proof;
    }

    public long tickStallMs() {
        TickStall stall = lastTickStall;
        return stall == null ? 0 : stall.durationMs();
    }

    /** Last tick a water (or powder snow) bucket was used: the classic clutch that ends a fall. */
    public long lastWaterBucketTick = Long.MIN_VALUE / 2;
    public long ghostSupportUntil = -1;
    /**
     * The point of the last interact-at on an entity (3.3.2): a vanilla
     * right-click sends INTERACT_AT with the point and then a plain INTERACT
     * without one (a villager answers only the second). The second is judged
     * by the first one's point instead of the centre, head and nearest point.
     */
    public int lastInteractAtEntity = -1;
    public long lastInteractAtTick = -10;
    public net.minecraft.util.math.Vec3d lastInteractAtPos;

    // ---------------- inventory move ----------------
    /** Server tick of the last inventory click. */
    public long lastSlotClickTick = -1_000_000L;
    /** Consecutive ticks with both an inventory click and real movement. */
    public double invMoveBuffer;

    // ---------------- packet order (one move per client tick) ----------------
    public int movesThisClientTick;
    /** Teleport confirms inside this client tick: each one legitimately brings one extra move. */
    public int teleportConfirmsThisClientTick;
    public double packetOrderBuffer;
    /** True once the client has proven it sends ClientTickEnd at all (1.21.2+ vanilla does). */
    public boolean sendsTickEnd;
    /** Server Y before the first position packet of the current client tick (NaN until one arrives). */
    public double tickBaseY = Double.NaN;
    /** Y offsets of this client tick's position packets from {@link #tickBaseY}, in arrival order. */
    public final double[] tickDys = new double[8];
    public int tickDyCount;
    /** Position packets in this client tick that did not move at all (MaceDMG/ArrowDMG pad the tick with them). */
    public int zeroMovesThisClientTick;

    // ---------------- aim (hitbox-centre lock, snap-back) ----------------
    /** Last move samples, newest first: position claimed by the packet and the rotation after it. */
    public final double[] sampleX = new double[3], sampleY = new double[3], sampleZ = new double[3];
    public int samples;
    /** Last rotation-bearing samples, newest first. */
    public final float[] rotYaw = new float[3], rotPitch = new float[3];
    public int rotSamples;
    public double aimBuffer;
    public double snapBuffer;
    /** Recent attacks: true when the look went through the target's hitbox centre. */
    public final boolean[] aimRing = new boolean[8];
    public int aimRingPos, aimRingFill;
    /** A flick to the target's centre is waiting for the next rotation to see whether it snaps back. */
    public boolean snapPending;
    /** The previous judged attack: its look and the target's centre, to tell tracking from a parked crosshair. */
    public boolean hasLastAim;
    public float lastAimYaw, lastAimPitch;
    public double lastAimCx, lastAimCy, lastAimCz;
    public float snapPreYaw, snapPrePitch;
    public double snapAngle, snapErr;
    public long snapTick;

    // ---------------- placement point ----------------
    /** Consecutive block clicks exactly at the geometric centre of the clicked face. */
    public int placeCenterStreak;

    // ---------------- movement signatures (Wurst & co.) ----------------
    public double jesusBuffer;
    public int surfaceRun;
    public long lastSurfaceMoveMs;
    public int ladderFastStreak;
    public int webFastStreak;
    public int berryFastStreak;
    /** The previous position packet was inside a sweet berry bush too. */
    public boolean lastInBerryBush;
    /** Position packets in a row claiming air while standing still on a floor (AntiHunger). */
    public int falseAirStreak;
    /** The take-off height a HighJump was already reported for, so one jump flags once. */
    public double highJumpBase = Double.NaN;
    public long lastBadRotationFlagTick = -1_000_000L;

    // ---------------- auto totem ----------------
    /** Totems this player has used, as the server's statistic last read. */
    public int totemsUsed = -1;
    /** When the last totem popped (ms), or -1. */
    public long totemPopMs = -1;
    public boolean offhandTotemBeforeClick;
    public double autoTotemBuffer;

    // ---------------- client identity ----------------
    /** Brand string from the minecraft:brand payload, lower-case; null until it arrives. */
    public volatile String brand;
    /** Protocol number and human-readable client version resolved via ViaVersion (or native 1.21.11). */
    public volatile int clientProtocol = -1;
    public volatile String clientVersionLabel = "1.21.11";

    public void resolveProtocol(int protocol) {
        if (protocol < 0 && clientProtocol >= 0) return;
        boolean legacy = ClientVersion.legacy(protocol);
        if (legacy != ClientVersion.legacy(clientProtocol)) resetTargetClock();
        clientProtocol = protocol;
        clientVersionLabel = ClientVersion.versionLabel(protocol);
        if (legacy && tickEndKind != 2) {
            tickEndKind = 2;
            timer.requestReset();
        } else if (!legacy && tickEndKind == 2) {
            tickEndKind = sendsTickEnd ? 1 : 0;
            timer.requestReset();
        }
    }
    /** Tick at which the brand/channel consistency check should run (once, a few seconds after join). */
    public long brandCheckTick = -1;
    public boolean brandChecked;
    /** Movement packets handled while this client has not sent a single ClientTickEnd. */
    public int movesWithoutTickEnd;
    /** The "1.21.2+ client without tick ends" verdict was given (once per session). */
    public boolean tickEndAbsenceFlagged;

    // ------------------------------------------------------------------
    // 3.0: exact teleport handshake, timer by balance, telemetry context
    // ------------------------------------------------------------------
    /** Timer by balance, fed from the netty thread at packet arrival (see TimerBalance). */
    public final TimerBalance timer = new TimerBalance();
    /** The same balance over vehicle-steering packets (one per tick while piloting). */
    public final TimerBalance vehicleTimer = new TimerBalance();
    /** Evidence of a vehicle that stopped falling in mid-air (BoatFly hover). */
    public double vehicleHoverBuffer;
    /** Horizontal distance of the latest accepted move and the server tick it came in (InvMove). */
    public double lastMoveHDist;
    public long lastMoveHDistTick = -1;
    /** When each packet came off the wire (see ArrivalClock). */
    public final ArrivalClock arrivals = new ArrivalClock();
    /** Arrival time of the packet the server thread is handling right now. */
    public long currentArrivalMs;
    /** The client's own last rotation, unwrapped as it sends it (the context dump). */
    public float rawYaw, rawPitch;
    /** Key bits of the last PlayerInput (TelemetryFormat.IN_*), -1 before the first. */
    public int inputBits = -1;

    /**
     * Teleport ids vanilla sent that the client has not confirmed yet, oldest
     * first. A confirm is only worth an extra move packet (the Full move a
     * vanilla client sends right behind it) when it answers one of these —
     * a made-up confirm buys nothing.
     */
    private final int[] outstandingTeleports = new int[16];
    private int outstandingCount;

    public synchronized void noteTeleportSent(int id) {
        if (outstandingCount == outstandingTeleports.length) {
            System.arraycopy(outstandingTeleports, 1, outstandingTeleports, 0, outstandingCount - 1);
            outstandingCount--;
        }
        outstandingTeleports[outstandingCount++] = id;
    }

    /** True when {@code id} answers a teleport we saw go out (and drops it and any older one). */
    public synchronized boolean consumeTeleportConfirm(int id) {
        for (int i = 0; i < outstandingCount; i++) {
            if (outstandingTeleports[i] == id) {
                int keep = outstandingCount - i - 1;
                System.arraycopy(outstandingTeleports, i + 1, outstandingTeleports, 0, keep);
                outstandingCount = keep;
                return true;
            }
        }
        return false;
    }

    public synchronized int outstandingTeleports() {
        return outstandingCount;
    }

    // Correction loop (CorrectionTracker): vanilla keeps refusing the client's moves.
    public long corrLastMs;
    public int corrStreak;
    public double corrX, corrY, corrZ;
    public boolean corrResynced;
    public long corrResyncAtMs;
    public int corrAfterResync;
    public long corrReportedMs;
    public int corrCollideStreak;
    public int shortClipStreak;

    // Server-initiated teleport handshake: while pending, vanilla ignores the
    // client's movement, so checks pause without giving cheats a window.
    public volatile boolean teleportPending;
    public double tpX, tpY, tpZ;
    public long teleportPendingSince;

    /** Full exemption that pauses every check (join/respawn/teleport). */
    public boolean isFullyExempt(long tick) {
        return tick < joinGraceUntil || tick < respawnGraceUntil || teleportPending;
    }

    /** Movement-only exemption (vehicle, elytra, riptide and their tails). */
    public boolean isMovementExempt(long tick) {
        return tick < vehicleGraceUntil
                || tick < elytraGraceUntil
                || (elytraGraceMoves > 0 && tick < elytraGraceWallCapTick)
                || tick < riptideGraceUntil;
    }

    /**
     * Transition-only vehicle grace: armed once at the mount/dismount instant
     * (dismount-fling protection), never extended while the state persists.
     * Sustained riding is instead covered by the server-authoritative vehicle
     * physics: BigMove already accepts any jump the server itself made, and
     * speed while mounted is the vehicle's own movement, not the rider's.
     */
    private boolean wasOnVehicle;
    public void noteVehicleState(boolean onVehicle, long tick) {
        if (onVehicle != wasOnVehicle) {
            wasOnVehicle = onVehicle;
            vehicleGraceUntil = tick + 20;
            // Mounting/dismounting (including server seat entities on stairs) interrupts any pending fall audit.
            pendingFallTick = -1;
            pendingFallDescent = 0;
        }
    }

    /**
     * Elytra glide exemption: unlike vehicles (whose motion is judged by
     * {@code VehicleChecks} on {@code VehicleMove} packets), gliding moves the
     * player via ordinary {@code PlayerMove} packets at rocket speeds
     * (~1.5-3.5 bl/tick) and sustained climbs ({@code dy > 1.0}). Because
     * {@code player.isGliding()} is server-authoritative (requires an unbroken
     * elytra in the chest slot, airborne, not in liquid), keep
     * {@link #elytraGraceUntil} alive for the entire glide plus a 20-tick
     * landing/momentum tail after stopping (ping/burst bounded by moves).
     */
    private boolean wasGliding;
    public void noteGlideState(boolean gliding, long tick) {
        noteGlideState(gliding, tick, 0);
    }

    public void noteGlideState(boolean gliding, long tick, int pingMs) {
        int wallTail = 20 + (pingMs > 0 ? Math.min(60, pingMs / 20) : 0);
        if (gliding) {
            if (!wasGliding) {
                elytraCleanStepStreak = 0;
                elytraStallCooldownMoves = 0;
            }
            wasGliding = true;
            elytraGraceUntil = tick + 20;
            elytraGraceMoves = 20;
            elytraGraceWallCapTick = Math.max(elytraGraceWallCapTick, tick + wallTail);
            elytraSlowPostGlideMoves = 0;
        } else if (wasGliding) {
            wasGliding = false;
            elytraGraceUntil = Math.max(elytraGraceUntil, tick + 20);
            elytraGraceMoves = 20;
            elytraGraceWallCapTick = Math.max(elytraGraceWallCapTick, tick + wallTail);
            elytraSlowPostGlideMoves = 0;
            elytraGlideTicks = 0;
            elytraVelValid = false;
            elytraSimValid = false;
            elytraHoverStreak = 0;
            elytraCleanStepStreak = 0;
            elytraStallCooldownMoves = 0;
        }
    }

    // ---------------- elytra flight physics & rocket state ----------------
    public int elytraGlideTicks;
    public double elytraLastVx, elytraLastVy, elytraLastVz;
    public double elytraSimVx, elytraSimVy, elytraSimVz;
    public boolean elytraVelValid;
    public boolean elytraSimValid;
    public float elytraPrevYaw, elytraPrevPitch;
    public boolean elytraHadAngle;
    public long elytraFireworkUntilTick = -1_000_000L;
    public long elytraLastFireworkTick = -1_000_000L;
    public int elytraFireworkClientTicks;
    public long elytraFireworkWallCapTick = -1_000_000L;
    public int elytraGraceMoves;
    public long elytraGraceWallCapTick = -1_000_000L;
    public int elytraSlowPostGlideMoves;
    public int elytraCleanStepStreak;
    public int elytraStallCooldownMoves;
    public long lastGlideServerTick = -1_000_000L;
    public long lastValidGlideStartTick = -1_000_000L;
    public double lastMoveDx, lastMoveDz;
    public float lastMoveYaw, lastMovePitch;
    public boolean lastMoveDeltaValid;
    public int desyncGlideStreak;
    public double elytraPhysicsBuffer;
    public double elytraSpeedBuffer;
    public int elytraHoverStreak;
    public double elytraBounceBuffer;
    public long elytraBadStartWindowMs;
    public int elytraBadStartCount;
    public double elytraAnchorX, elytraAnchorY, elytraAnchorZ;
    public boolean elytraAnchorValid;

    private final long[] elytraStartTimes = new long[16];
    private int elytraStartIdx;
    private int elytraStartCount;

    public boolean isFireworkActive(long tick) {
        return tick <= elytraFireworkUntilTick
                || (elytraFireworkClientTicks > 0 && tick <= elytraFireworkWallCapTick);
    }

    public int recordElytraStartAndCount(long nowMs, long windowMs) {
        elytraStartTimes[elytraStartIdx] = nowMs;
        elytraStartIdx = (elytraStartIdx + 1) % elytraStartTimes.length;
        if (elytraStartCount < elytraStartTimes.length) elytraStartCount++;
        int n = 0;
        for (int i = 0; i < elytraStartCount; i++) {
            if (nowMs - elytraStartTimes[i] <= windowMs) n++;
        }
        return n;
    }

    public void resetElytraKinematics() {
        elytraGlideTicks = 0;
        elytraVelValid = false;
        elytraSimValid = false;
        elytraHadAngle = false;
        elytraHoverStreak = 0;
        elytraCleanStepStreak = 0;
        elytraStallCooldownMoves = 0;
        elytraPhysicsBuffer = 0;
        elytraSpeedBuffer = 0;
        elytraAnchorValid = false;
    }

    public void beginTeleport(double x, double y, double z, long tick) {
        teleportPending = true;
        // The tick clock does not care about teleports; the move clock (old
        // clients) gets the confirm's extra packet credited separately.
        if (tickEndKind != 1) timer.requestReset();
        tpX = x;
        tpY = y;
        tpZ = z;
        teleportPendingSince = tick;
        // Non-setback server teleports cancel any in-progress fall audit without weakening AC setbacks.
        if (!internalSetbackTeleport) {
            pendingFallTick = -1;
            pendingFallDescent = 0;
        }
        // A teleport repositions the player far outside any knockback window, so an
        // armed Anti-KB transaction would measure the teleport itself as "no
        // knockback movement" and convict. Drop it; the next knockback re-arms.
        clearKbVerify();
    }

    /**
     * After the player changed worlds. A teleport into another world sends its position packet
     * before the change is announced, and the client's last move from the old world can still
     * come in before the client confirms. Vanilla ignores moves until that confirm, so the
     * checks wait too while vanilla waits: clearing the wait here judged that stale packet
     * against the new world (bigmove 8018 bl, Overworld to the Nether, prior incident).
     */
    public void afterWorldChange(boolean vanillaAwaitsConfirm, double x, double y, double z, long tick) {
        resetWorldObservations();
        if (vanillaAwaitsConfirm) {
            beginTeleport(x, y, z, tick);
        } else {
            teleportPending = false;
        }
        // The tick clock runs on through a change of worlds: ticks sent before it still arrive after
        // it on a slow connection, and a reset read them as running ahead . Old clients only.
        if (tickEndKind == 2) timer.requestReset();
    }

    /** Server tick of the last respawn (raw packet or AFTER_RESPAWN) handled; prevents duplicate side effects. */
    public long lastRespawnHandledTick = -1L;

    /**
     * Applies respawn grace and movement reset. Returns {@code true} on the first
     * handling for {@code tick}, so callers emit {@code LIFE_RESPAWN} telemetry
     * and reset synthetic timers at most once when both the raw packet hook and
     * {@code AFTER_RESPAWN} run on the same tick.
     */
    public boolean applyRespawnReset(long tick, long graceTicks, boolean awaitsConfirm, double x, double y, double z) {
        boolean firstThisTick = lastRespawnHandledTick != tick;
        lastRespawnHandledTick = tick;
        respawnGraceUntil = Math.max(respawnGraceUntil, tick + graceTicks);
        if (!awaitsConfirm) teleportPending = false;
        if (firstThisTick && tickEndKind == 2) timer.requestReset();
        resetWorldObservations();
        clearMining();
        resetMovement(x, y, z);
        resetMovePackets();
        return firstThisTick;
    }

    private void resetWorldObservations() {
        corrLastMs = 0;
        shortClipStreak = 0;
        resetTargetClock();
        vehicleInit = false;
        lastVehicleId = -1;
        clearKbVerify();
        surfaceRun = 0;
        lastSurfaceMoveMs = 0;
    }

    /** Resets movement tracking to the given point (after teleport confirm). */
    public void resetMovement(double x, double y, double z) {
        moveInitialized = true;
        lastX = x;
        lastY = y;
        lastZ = z;
        lastDy = 0;
        fallPeakY = y;
        airTicks = 0;
        hoverStreak = 0;
        glideStreak = 0;
        speedBuffer = 0;
        groundSpeedBuffer = 0;
        flyBuffer = 0;
        groundBuffer = 0;
        jesusBuffer = 0;
        surfaceRun = 0;
        lastSurfaceMoveMs = 0;
        lastGroundBacked = lastPacketGround = false;
        lastEnvSupport = false;
        falseAirStreak = 0;
        spiderBuffer = 0;
        climbBaseY = y;
        highJumpBase = Double.NaN;
        lastOnFloorFace = false;
        lastGroundedOnFace = false;
        groundedAtTickEnd = false;
        noSlowLastHDist = -1;
        noSlowMinHDist = -1;
        fallTicks = 0;
        fastFallBuffer = 0;
        desyncGlideStreak = 0;
        lastMoveDeltaValid = false;
        resetElytraKinematics();
        resetSpeedSamples();
        lastSupport = true;
        // Seed a valid setback anchor at the reset point (join / respawn /
        // teleport-confirm / world-change / resync are all server-authoritative
        // positions). Ground ticks refine it to the last solid footing. Without
        // this the anchor stayed "invalid" for anyone who took off from air/water,
        // and a Fly setback then teleported them to their CURRENT (flying) spot —
        // a no-op that let the flight continue.
        anchorValid = true;
        anchorX = x;
        anchorY = y;
        anchorZ = z;
        // Movement was re-anchored (join/respawn/teleport/setback): any armed
        // Anti-KB transaction now measures from a stale anchor and must restart.
        clearKbVerify();
    }

    // ------------------------------------------------------------------
    // GCD (aim-grid) analysis
    // ------------------------------------------------------------------
    /** Previous absolute rotation (for delta computation in the check hook). */
    public float lastYawDelta2, lastPitchDelta2;
    public boolean hasLastRotation;
    /** Rolling GCD evidence window. */
    public double gcdOffGridRatio;
    /** Deltas pushed since the window was last judged (not the ring's fill). */
    public int gcdSamples;
    public int gcdOffGrid;
    public double gcdBuffer;
    /**
     * The sensitivity step this player's mouse was seen to sit on (0 = not yet),
     * learned from any rotation, not only the ones leading into hits: a window
     * of nothing but fast swings holds no small turn to read the step from.
     */
    public double gridStep;
    /** Deltas pushed since the step was last learned. */
    public int gridLearnSamples;

    // Ring of |yaw|+|pitch| rotation deltas, oldest discarded, for the GCD
    // window. Fixed 40 samples — enough grid evidence, bounded memory.
    private final float[] rotDeltaRing = new float[40];
    /** Float precision of each delta in {@link #rotDeltaRing} (MathUtil.angleNoise). */
    private final float[] rotNoiseRing = new float[40];
    private int rotDeltaIdx;
    private int rotDeltaCount;

    /** Absolute rotation of the previous packet (set by the move hook). */
    public float prevYaw, prevPitch;

    /**
     * Records one rotation delta pair into the GCD window, each with the float
     * precision it was measured at; NaN leaves that axis out (a pitch pinned at
     * ±90° moved less than the mouse did). The GCD treats yaw and pitch deltas
     * as one population (they share the sensitivity step), so both go into the
     * single ring.
     */
    public void pushRotationDelta(float dy, float dp, float noiseY, float noiseP) {
        if (!Float.isNaN(dy)) pushDelta(dy, noiseY);
        if (!Float.isNaN(dp)) pushDelta(dp, noiseP);
    }

    private void pushDelta(float delta, float noise) {
        rotDeltaRing[rotDeltaIdx] = Math.abs(delta);
        rotNoiseRing[rotDeltaIdx] = noise;
        rotDeltaIdx = (rotDeltaIdx + 1) % rotDeltaRing.length;
        if (rotDeltaCount < rotDeltaRing.length) rotDeltaCount++;
        // Fresh deltas since the last verdict. This used to be set to the
        // ring's fill, so once the ring was full every attack re-judged the
        // same forty deltas and one bad window became an alert per click.
        if (gcdSamples < rotDeltaRing.length) gcdSamples++;
        if (gridLearnSamples < rotDeltaRing.length) gridLearnSamples++;
    }

    /** Snapshot of the collected rotation deltas (degrees). */
    public double[] rotationDeltas() {
        double[] out = new double[rotDeltaCount];
        for (int i = 0; i < rotDeltaCount; i++) {
            out[i] = rotDeltaRing[i];
        }
        return out;
    }

    /** Float precision of each delta of {@link #rotationDeltas()}, same order. */
    public double[] rotationNoise() {
        double[] out = new double[rotDeltaCount];
        for (int i = 0; i < rotDeltaCount; i++) {
            out[i] = rotNoiseRing[i];
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Movement
    // ------------------------------------------------------------------
    public boolean moveInitialized;
    public double lastX, lastY, lastZ;
    /** The accepted position before {@link #lastX}: where the eyes were a move ago (InteractWalls). */
    public double prevMoveX, prevMoveY, prevMoveZ;
    public double lastDy;
    public boolean lastSupport = true;
    /** The client's own on-ground flag of the previous move, for the ground-speed check. */
    public boolean lastPacketGround = true;
    public int airTicks;
    public int hoverStreak;
    public int glideStreak;
    public int iceMemoryTicks;
    /** Highest Y reached during the current fall — for NoFall damage. */
    public double fallPeakY;

    public double speedBuffer;
    public double groundSpeedBuffer;
    public double flyBuffer;
    public double groundBuffer;
    public double spiderBuffer;
    /** Consecutive ticks the player has been falling (descending, airborne);
     *  0 while resting/rising. FastFall compares descent speed against the
     *  vanilla gravity curve for this many ticks. */
    public int fallTicks;
    /** Confirmed-violation buffer for FastFall so one jittery packet never convicts. */
    public double fastFallBuffer;
    /** Y at the last moment the player had legal support (ground/climbable/liquid);
     *  Spider compares current height against it — a jump can only gain ~1.25 blocks. */
    public double climbBaseY;
    public double lastSpeedLimit = -1.0;
    public long speedLimitDropGraceUntil = -1L;

    // Sliding window of horizontal speed for the sustained-average Speed check.
    private final double[] speedSamples = new double[20];
    private int speedSampleIdx;
    private int speedSampleCount;
    private double speedSampleSum;

    /** Records a horizontal-distance sample and returns the window average. */
    public double pushSpeedSampleAndAvg(double hDist) {
        if (speedSampleCount == speedSamples.length) {
            speedSampleSum -= speedSamples[speedSampleIdx];
        } else {
            speedSampleCount++;
        }
        speedSamples[speedSampleIdx] = hDist;
        speedSampleSum += hDist;
        speedSampleIdx = (speedSampleIdx + 1) % speedSamples.length;
        return speedSampleSum / speedSampleCount;
    }

    public void resetSpeedSamples() {
        speedSampleIdx = 0;
        speedSampleCount = 0;
        speedSampleSum = 0;
    }

    public boolean anchorValid;
    public double anchorX, anchorY, anchorZ;
    public float anchorYaw, anchorPitch;
    public long lastSetbackTick = -1000000L;

    /** Timestamps (ms) of recent movement packets, for the Timer check. */
    private final long[] moveTimes = new long[TIMER_WINDOW];
    private int moveIdx;
    private int moveCount;

    public void recordMovePacket(long nowMillis) {
        moveTimes[moveIdx] = nowMillis;
        moveIdx = (moveIdx + 1) % TIMER_WINDOW;
        if (moveCount < TIMER_WINDOW) moveCount++;
    }

    /** Milliseconds spanned by the last {@link #TIMER_WINDOW} packets, or -1. */
    public long movePacketSpan(long nowMillis) {
        if (moveCount < TIMER_WINDOW) return -1;
        long oldest = moveTimes[moveIdx];
        return nowMillis - oldest;
    }

    public void resetMovePackets() {
        moveCount = 0;
        moveIdx = 0;
    }

    // ------------------------------------------------------------------
    // Combat
    // ------------------------------------------------------------------
    private final long[] attackTimes = new long[64];
    private int attackIdx;
    private int attackCount;

    public int recordAttackAndCountLastSecond(long nowMillis) {
        attackTimes[attackIdx] = nowMillis;
        attackIdx = (attackIdx + 1) % attackTimes.length;
        if (attackCount < attackTimes.length) attackCount++;
        int n = 0;
        for (int i = 0; i < attackCount; i++) {
            if (nowMillis - attackTimes[i] <= 1000) n++;
        }
        return n;
    }

    /** Rate-limits CPS violations so a locked-out clicker cannot flag 20x/second. */
    public long lastCpsFlagMs;

    public long lastSwingTick = -1000000L;
    public double noSwingBuffer;
    public int useAttackStreak;
    public double reachBuffer;
    public double angleBuffer;
    public double wallsBuffer;

    // Swing packets, counted the same way attacks are: NoSwing compares the two
    // rates instead of asking "was there a swing recently", which a single
    // swing per second used to satisfy forever.
    private final long[] swingTimes = new long[64];
    private int swingIdx;
    private int swingCount;

    public void recordSwing(long nowMillis) {
        swingTimes[swingIdx] = nowMillis;
        swingIdx = (swingIdx + 1) % swingTimes.length;
        if (swingCount < swingTimes.length) swingCount++;
    }

    public int countSwingsLastSecond(long nowMillis) {
        int n = 0;
        for (int i = 0; i < swingCount; i++) {
            if (nowMillis - swingTimes[i] <= 1000) n++;
        }
        return n;
    }

    // ------------------------------------------------------------------
    // Rhythm heuristics (autoclicker / macro detection)
    // ------------------------------------------------------------------
    /**
     * Attack spacing. 16 gaps ≈ 1.3 s at 12 CPS. It used to take 24 gaps, and
     * with three windows needed per flag and three flags per alert that was
     * over 200 uninterrupted clicks at a steady rate before staff heard
     * anything — long enough that nobody ever saw this check fire.
     */
    public final RhythmTracker attackRhythm = new RhythmTracker(16, 1500);
    /** Tracks whether attackRhythm is currently fed client-tick timestamps (50ms steps). */
    public boolean rhythmUsingClientTicks;
    /** Block place/break spacing. Slower and burstier, so a wider pause window. */
    public final RhythmTracker actionRhythm = new RhythmTracker(16, 3000);
    public double autoClickBuffer;
    public double autoActionBuffer;

    /** Tick on which the last attack was ruled a violation — read by the damage veto. */
    public volatile long attackVetoTick = Long.MIN_VALUE;

    /**
     * One-shot contextual note for the next ordinary alert record. It is populated
     * by a shadow-only path such as BigMove and consumed when the alert is persisted.
     */
    private String shadowDetail;

    public void setShadowDetail(String value) {
        shadowDetail = value;
    }

    public String consumeShadowDetail() {
        String value = shadowDetail;
        shadowDetail = null;
        return value;
    }

    public void clearShadowDetail() {
        shadowDetail = null;
    }

    private final int[] recentTargetIds = new int[8];
    private final long[] recentTargetTicks = new long[8];
    /** Per slot: the look ray missed this target / yaw from the eye to it. */
    private final boolean[] recentTargetOffLook = new boolean[8];
    private final float[] recentTargetYaw = new float[8];
    private int targetIdx;
    private long legacyTargetClock;
    private long lastTargetTime;
    public int movesSinceTarget;

    private void resetTargetClock() {
        java.util.Arrays.fill(recentTargetTicks, 0);
        legacyTargetClock = lastTargetTime = 0;
        movesSinceTarget = 0;
    }

    /** Wall time closes idle windows. Queued movement still advances time inside a flush. */
    public long packetTargetClock(long serverTick) {
        long now = currentArrivalMs > 0 ? currentArrivalMs / 50 : serverTick;
        legacyTargetClock += Math.max(now - lastTargetTime, movesSinceTarget);
        lastTargetTime = now;
        movesSinceTarget = 0;
        return Math.max(1, legacyTargetClock);
    }

    /**
     * Records an attack for the multitarget window and returns how many of the
     * window's distinct targets were struck with the look ray missing them.
     */
    public int recordTargetAndCountOffLook(int entityId, long tick, int windowTicks, boolean lookHits, float dirYaw) {
        recentTargetOffLook[targetIdx] = !lookHits;
        recentTargetYaw[targetIdx] = dirYaw;
        recordTargetAndCountDistinct(entityId, tick, windowTicks);
        int off = 0;
        int[] seen = new int[recentTargetIds.length];
        int n = 0;
        for (int i = 0; i < recentTargetIds.length; i++) {
            long age = tick - recentTargetTicks[i];
            if (age < 0 || age > windowTicks || recentTargetTicks[i] == 0 || !recentTargetOffLook[i]) continue;
            int id = recentTargetIds[i];
            boolean dup = false;
            for (int j = 0; j < n; j++) if (seen[j] == id) dup = true;
            if (!dup) {
                seen[n++] = id;
                off++;
            }
        }
        return off;
    }

    /** Distinct targets struck within the window. */
    public int distinctRecentTargets(long tick, int windowTicks) {
        int distinct = 0;
        int[] seen = new int[recentTargetIds.length];
        for (int i = 0; i < recentTargetIds.length; i++) {
            long age = tick - recentTargetTicks[i];
            if (age < 0 || age > windowTicks || recentTargetTicks[i] == 0) continue;
            boolean dup = false;
            for (int j = 0; j < distinct; j++) if (seen[j] == recentTargetIds[i]) dup = true;
            if (!dup) seen[distinct++] = recentTargetIds[i];
        }
        return distinct;
    }

    /** Widest yaw angle between the directions of the window's targets, degrees. */
    public double recentTargetSpread(long tick, int windowTicks) {
        double widest = 0;
        for (int i = 0; i < recentTargetIds.length; i++) {
            long ageI = tick - recentTargetTicks[i];
            if (ageI < 0 || ageI > windowTicks || recentTargetTicks[i] == 0) continue;
            for (int j = i + 1; j < recentTargetIds.length; j++) {
                long ageJ = tick - recentTargetTicks[j];
                if (ageJ < 0 || ageJ > windowTicks || recentTargetTicks[j] == 0) continue;
                double a = Math.abs(((recentTargetYaw[i] - recentTargetYaw[j]) % 360 + 540) % 360 - 180);
                widest = Math.max(widest, a);
            }
        }
        return widest;
    }

    public int recordTargetAndCountDistinct(int entityId, long tick, int windowTicks) {
        recentTargetIds[targetIdx] = entityId;
        recentTargetTicks[targetIdx] = tick;
        targetIdx = (targetIdx + 1) % recentTargetIds.length;
        int distinct = 0;
        int[] seen = new int[recentTargetIds.length];
        for (int i = 0; i < recentTargetIds.length; i++) {
            long age = tick - recentTargetTicks[i];
            if (age < 0 || age > windowTicks || recentTargetTicks[i] == 0) continue;
            int id = recentTargetIds[i];
            boolean dup = false;
            for (int j = 0; j < distinct; j++) {
                if (seen[j] == id) {
                    dup = true;
                    break;
                }
            }
            if (!dup) seen[distinct++] = id;
        }
        return distinct;
    }

    // ------------------------------------------------------------------
    // Anti-KB (velocity verification)
    // ------------------------------------------------------------------
    /**
     * One outstanding knockback transaction. When the server sends a velocity
     * packet we anchor the player's position and integrate horizontal
     * displacement over {@code verifyTicks} ticks, then compare it against the
     * minimum the impulse must produce. A cheat that suppresses or scales
     * knockback falls short; genuine lag only delays the start, not the total.
     */
    public boolean kbPending;
    public double kbAnchorX, kbAnchorZ;
    /** Unit direction of the impulse — the travel is measured along it, and walls are looked for on it. */
    public double kbDirX, kbDirZ;
    /** Horizontal speed and vertical part of the knockback the client was sent. */
    public double kbSpeed, kbVy;
    /** Consecutive suppressed transactions — one lag spike must not convict. */
    public int kbFailStreak;
    /**
     * Set while the window is open if anything made the impulse physically
     * un-travelable: water/lava, a cobweb, a climbable, soul sand or honey.
     * The transaction is then dropped instead of counted as a failure.
     */
    public boolean kbBlocked;
    // Transaction state (see KnockbackVerifier).
    public boolean kbNeedPing, kbActive, kbGroundPrev;
    public volatile boolean kbAwaitPong;
    public double kbNextSpeed, kbNextDirX, kbNextDirZ, kbNextVy;
    public volatile int kbPingId;
    public int kbMovesSincePing, kbCount, kbUnanswered;
    public long kbPingMs, kbAckMs;
    public double kbU, kbMinDisp, kbLastX, kbLastY, kbLastZ;
    public boolean kbLift;
    public double kbSimH, kbSimVy, kbStartY;

    public void clearKbVerify() {
        kbNeedPing = false;
        kbAckMs = 0;
        kbPending = false;
        kbAwaitPong = false;
        kbActive = false;
        kbBlocked = false;
        kbCount = 0;
        kbMinDisp = 0;
    }

    // ------------------------------------------------------------------
    // Criticals (a claimed fall the server's own collision scan contradicts)
    // ------------------------------------------------------------------
    /** Vertical delta of the last position packet. */
    public double lastDy1;
    /** Confirmed-violation buffer so one lag-batched jump never convicts. */
    public double critBuffer;
    /** The last accepted position stood exactly on a block's top face. */
    public boolean lastOnFloorFace;
    /** ...and the client itself said it was on the ground there. */
    public boolean lastGroundedOnFace;
    /** {@link #lastGroundedOnFace} as it stood when the client closed its previous tick. */
    public boolean groundedAtTickEnd;
    /**
     * The client's tick ends are ViaBackwards' 50 ms timer (client older than
     * 1.21.2), not its own: checks that count moves per client tick stand down.
     * 0 = not asked yet, 1 = real, 2 = synthetic. Survives resetMovement.
     */
    public volatile int tickEndKind;
    /** The last position packet claimed the ground and the server's support scan agreed. */
    public boolean lastGroundBacked;

    // ------------------------------------------------------------------
    // Blink (token bucket + inter-arrival-time variance)
    // ------------------------------------------------------------------
    /** Token-bucket balance: +1 per 50ms of real time, -1 per move packet. */
    public double blinkTokens;
    /** Real time (ms) the bucket was last refilled. */
    public long blinkLastRefillMs;
    /** Confirmed Blink bursts in a row — one OS-level flush must not convict. */
    public int blinkStreak;
    /**
     * Arrival timestamps of the most recent move packets, for the IAT-variance
     * verdict. A RING: it always holds the newest {@code burstTimes.length}
     * arrivals. It used to be a fill-once array that stopped recording at 64 and
     * was only emptied when a verdict fired, so by the time a burst actually
     * arrived the variance was measured over the first three seconds of the
     * player's session instead of over the burst — the window the check reads
     * has to be the window the check is judging.
     */
    private final long[] burstTimes = new long[64];
    private int burstIdx;
    private int burstCount;

    /** Records a move-packet arrival into the rolling window. */
    public void recordBurstPacket(long nowMillis) {
        burstTimes[burstIdx] = nowMillis;
        burstIdx = (burstIdx + 1) % burstTimes.length;
        if (burstCount < burstTimes.length) burstCount++;
    }

    /** IAT standard deviation over every recorded arrival. */
    public double burstIatStd() {
        return burstIatStd(burstTimes.length);
    }

    /**
     * Standard deviation of the inter-arrival times of the last
     * {@code maxSamples} arrivals, in milliseconds. A synthetic client-side
     * flush arrives in one or two TCP frames, so its IAT variance collapses
     * toward zero; a genuine bufferbloat burst keeps measurable jitter from the
     * network stack.
     *
     * <p>Bounding the sample count matters: the verdict fires the moment the
     * token bucket is overdrawn, so only the packets that caused the overdraw
     * carry the signal. Averaging older, normally-paced arrivals into it would
     * hide exactly the collapse we are looking for.
     */
    public double burstIatStd(int maxSamples) {
        int n = Math.min(burstCount, Math.max(3, maxSamples));
        if (n < 3) return Double.MAX_VALUE; // too few to judge
        // Walk the ring backwards from the newest arrival.
        double sum = 0, sumSq = 0;
        int gaps = 0;
        for (int i = 1; i < n; i++) {
            long newer = burstTimes[Math.floorMod(burstIdx - i, burstTimes.length)];
            long older = burstTimes[Math.floorMod(burstIdx - i - 1, burstTimes.length)];
            double gap = newer - older;
            sum += gap;
            sumSq += gap * gap;
            gaps++;
        }
        double mean = sum / gaps;
        double var = sumSq / gaps - mean * mean;
        return var <= 0 ? 0 : Math.sqrt(var);
    }

    public void resetBurst() {
        burstCount = 0;
        burstIdx = 0;
    }

    // ------------------------------------------------------------------
    // NoSlow (full speed while using an item)
    // ------------------------------------------------------------------
    /** Tick the player last started using an item (-1 = not using). */
    public long usingItemSinceTick = -1;
    /** Confirmed-violation buffer so a single fast tick never convicts. */
    public double noSlowBuffer;
    /** Horizontal speed on the previous judged using-item tick, to tell a
     *  decaying sprint-carry (honest) from a flat-held excess (real NoSlow).
     *  -1 = no sample yet / the judged run was broken. */
    public double noSlowLastHDist = -1;
    /** Whether the last move packet ended on the ground (claimed and under the feet), for NoSlow's vanilla step. */
    public boolean noSlowLastGround;
    /** The same, one packet earlier: the friction of a tick comes from where the tick before began. */
    public boolean noSlowGroundBefore;
    /** Vanilla's predicted horizontal step of the last judged tick (-1 = none): NoSlow's running prediction. */
    public double noSlowShadow = -1;
    /** Slowest judged tick of the current item use (-1 = none yet): honest momentum only ever goes down. */
    public double noSlowMinHDist = -1;

    // ------------------------------------------------------------------
    // World
    // ------------------------------------------------------------------
    public BlockPos miningPos;
    public long miningStartTick;
    public double miningStartDelta;
    /** Hotbar slot the armed mining session started with. */
    public int miningSlot = -1;
    /** The client's tick count when the dig started (-1: unknown). */
    public long miningStartClientTicks = -1;
    /** Last tick this player attacked anything (knockback after a sprint hit is cut to 0.6). */
    public long lastAttackTick = Long.MIN_VALUE / 2;

    /**
     * Drops the armed mining session without judging it. Used everywhere the
     * session can only be stale: an insta-mined block (the client never sends
     * STOP or ABORT for those), a respawn, a world change, or any event that
     * makes the client's and the server's idea of "currently mining" diverge.
     */
    public void clearMining() {
        miningPos = null;
        miningSlot = -1;
        miningSawGround = false;
    }

    /**
     * The client reported standing on a floor during the dig (3.7.0 b21). A dig started in the air
     * is five times slower only until the landing: prior incident, a jump onto a vein read "4 ticks instead
     * of ~13" while the client had dug four ticks on its feet.
     */
    public boolean miningSawGround;
    /**
     * Last server tick the player levitated (3.7.0 b21). The climb goes on for a moment after the
     * effect runs out, with no floor anywhere: ten "HighJump 6-10 blocks" on prior incident were shulker
     * bullets in the End, flagged at the very tick the effect ended.
     */
    public long lastLevitationTick = Long.MIN_VALUE / 2;

    /** Confirmed-violation buffers for the world checks. */
    public double packetMineBuffer;
    public double fastBreakBuffer;
    public double scaffoldBuffer;
    public double scaffoldAimBuffer;
    public double nukerBuffer;
    public double nukerAimBuffer;

    // Distinct block positions a break was started on, for the Nuker rate rule.
    private final long[] breakPositions = new long[48];
    private final long[] breakTimes = new long[48];
    private int breakIdx;
    private int breakCount;

    /**
     * Records a START_DESTROY_BLOCK and returns how many DISTINCT blocks were
     * started in the last second. Vanilla holds one break at a time and puts a
     * 5-tick cooldown after each one, so even insta-mining tops out around four
     * blocks a second held down, or the player's click rate by hand.
     */
    public int recordBreakAndCountDistinct(long posLong, long nowMillis) {
        breakPositions[breakIdx] = posLong;
        breakTimes[breakIdx] = nowMillis;
        breakIdx = (breakIdx + 1) % breakPositions.length;
        if (breakCount < breakPositions.length) breakCount++;
        int distinct = 0;
        long[] seen = new long[breakPositions.length];
        for (int i = 0; i < breakCount; i++) {
            if (nowMillis - breakTimes[i] > 1000) continue;
            long p = breakPositions[i];
            boolean dup = false;
            for (int j = 0; j < distinct; j++) {
                if (seen[j] == p) {
                    dup = true;
                    break;
                }
            }
            if (!dup) seen[distinct++] = p;
        }
        return distinct;
    }
    /** Rate-limits FastPlace violations so one burst cannot spike VL per packet. */
    public long lastFastPlaceFlagMs;

    // ------------------------------------------------------------------
    // X-ray session statistics (XrayTracker — observe-only, EDR-fed)
    // ------------------------------------------------------------------
    /** Stone-like blocks mined this session (the honest miner's overhead). */
    public int xrayStoneLike;
    /** Valuable ores (all tracked families) broken this session. */
    public int xrayValuable;
    /** Of those, ores that had no adjacent air at break time — the hidden signal. */
    public int xrayHidden;
    /** Family of the most recent hidden ore, for detail lines. */
    public XrayTracker.OreFamily xrayHiddenOreFamily;
    /** True once 60+ stone-like were mined — freezes the honest prefix for the drop verdict. */
    public boolean xrayPrefixFrozen;
    /** Stone-like blocks inside the purity-drop window (since the freeze). */
    public int xrayWindowStone;
    /** Valuable ores inside the purity-drop window (since the freeze). */
    public int xrayWindowOres;
    /** Valuable ores of the session without coal and copper: what the high-ratio verdict weighs. */
    public int xrayRatioOres;
    /** When staff were last told about a hidden-ore break (throttle; verdicts are never throttled). */
    public long xrayLastHiddenAlertMs;
    /** Hidden-ore breaks since that alert, reported together in the next one. */
    public int xrayHiddenSinceAlert;

    /** Session summary for the player card UI. */
    public int xrayDiamonds() {
        return xrayValuable;
    }

    /** Last server tick that emitted a shadow packet-pressure note for this player. */
    public long lastShadowMoveWarnTick = Long.MIN_VALUE;

    /**
     * Server tick of the last counted block interaction. A single right-click
     * can produce two packets (main hand result not accepted, then off hand),
     * and both are real interactions the server acts on — counting per tick
     * folds the pair into one without letting an off-hand-only cheat client
     * slip past the rate check entirely.
     */
    public long lastInteractTick = Long.MIN_VALUE;

    private final long[] placeTimes = new long[40];
    private int placeIdx;
    private int placeCount;

    public int recordPlaceAndCountLastSecond(long nowMillis) {
        placeTimes[placeIdx] = nowMillis;
        placeIdx = (placeIdx + 1) % placeTimes.length;
        if (placeCount < placeTimes.length) placeCount++;
        int n = 0;
        for (int i = 0; i < placeCount; i++) {
            if (nowMillis - placeTimes[i] <= 1000) n++;
        }
        return n;
    }
}
