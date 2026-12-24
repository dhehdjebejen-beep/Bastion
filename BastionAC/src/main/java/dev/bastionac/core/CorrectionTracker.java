package dev.bastionac.core;

import dev.bastionac.BastionAC;
import dev.bastionac.telemetry.Telemetry;
import dev.bastionac.telemetry.TelemetryFormat;
import net.minecraft.block.Block;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;

/**
 * Vanilla refusing a client's move — and what a loop of it means.
 *
 * <p>When a client claims a position the server will not accept (it moved
 * into a block the server has, or too far in one packet), vanilla teleports
 * it back. A live kick on 2026-10-08 was one such loop: standing still, the
 * client let him fall into the floor, the server put him back, his client
 * fell again — three ticks a cycle, for eleven seconds. Each put-back made
 * the client answer with an extra move packet, and PacketOrder (which then
 * still lost track of short teleports) read the pairs as cheating.
 *
 * <p>The loop itself has exactly two causes, and the server can tell them
 * apart by asking:
 * <ul>
 *   <li><b>a desynced block</b> — the client is missing a block the server
 *       has (a lost update, a mis-predicted break). Honest, and it ends the
 *       moment the client is told what is really there;</li>
 *   <li><b>NoClip / Phase / VClip</b> — the client knows the block and walks
 *       through it on purpose. Telling it again changes nothing.</li>
 * </ul>
 * So after three refusals at one spot the blocks around the player are sent
 * again; if the client keeps falling into them after that has had time to
 * arrive, it is not a desync. That moment goes to the analyzer (Argus) as a
 * suspicious episode — never a ban by itself, the owner's 50/50 call stands:
 * the analyzer looks at the whole session around it.
 */
public final class CorrectionTracker {

    /** Refusals at one spot before the blocks are re-sent. */
    static final int RESYNC_AFTER = 3;
    /** Refusals into a block after the re-send has arrived that make it an episode. */
    static final int EPISODE_AFTER_RESYNC = 6;
    /** One spot: refusals within this radius (blocks) and this gap (ms) form one loop. */
    static final double SPOT_RADIUS = 1.5;
    static final long LOOP_GAP_MS = 2_000;

    private CorrectionTracker() {}

    /** Server thread, at vanilla's own requestTeleport inside onPlayerMove. */
    public static void onVanillaCorrection(ServerPlayerEntity player, PlayerData d, PlayerMoveC2SPacket packet,
                                           double sx, double sy, double sz) {
        try {
            long now = System.currentTimeMillis();
            World world = player.getEntityWorld();
            double cx = packet.getX(player.getX()), cy = packet.getY(player.getY()), cz = packet.getZ(player.getZ());
            Box claimed = player.getDimensions(player.getPose()).getBoxAt(cx, cy, cz).contract(1.0E-5);
            // Blocks only. Entity collision (a boat in the water, a frozen Прятки prop the client never
            // saw as solid) also refuses the move, but a re-send of the blocks cannot fix that loop, and
            // prior incident it was reported as Phase "into Water" and "into a Moss Block".
            boolean collides = !world.isBlockSpaceEmpty(player, claimed);
            BlockPos feet = BlockPos.ofFloored(cx, cy - 0.01, cz);
            int feetState = Block.getRawIdFromState(world.getBlockState(feet));
            Telemetry.correction(player, collides ? TelemetryFormat.CORR_COLLIDE : TelemetryFormat.CORR_OTHER,
                    cx, cy, cz, sx, sy, sz, feetState);

            double ddx = sx - d.corrX, ddy = sy - d.corrY, ddz = sz - d.corrZ;
            boolean sameLoop = now - d.corrLastMs <= LOOP_GAP_MS
                    && ddx * ddx + ddy * ddy + ddz * ddz <= SPOT_RADIUS * SPOT_RADIUS;
            if (!sameLoop) {
                d.corrStreak = 0;
                d.corrCollideStreak = 0;
                d.corrResynced = false;
                d.corrAfterResync = 0;
                d.shortClipStreak = 0;
                d.corrX = sx;
                d.corrY = sy;
                d.corrZ = sz;
            }
            d.corrLastMs = now;
            d.corrStreak++;
            if (collides) d.corrCollideStreak++;

            if (collides && !d.corrResynced && d.corrCollideStreak >= RESYNC_AFTER && player.networkHandler != null) {
                resync(player, claimed, sx, sy, sz);
                d.corrResynced = true;
                int ping = Math.max(0, player.networkHandler.getLatency());
                d.corrResyncAtMs = now + ping + 200;
                Telemetry.acAction(player.getUuid(), TelemetryFormat.ACT_RESYNC,
                        Lang.t("блоки у ног отправлены заново после ") + d.corrCollideStreak + Lang.t(" откатов"));
            } else if (collides && d.corrResynced && now >= d.corrResyncAtMs) {
                d.corrAfterResync++;
                long tick = BastionAC.serverTick();
                boolean shortClip = !player.isCreative() && !player.isSpectator() && !player.hasVehicle()
                        && !player.isGliding() && !player.isSwimming() && !player.isCrawling() && !player.isUsingRiptide()
                        && !d.isFullyExempt(tick) && !d.isMovementExempt(tick) && !BastionAC.isServerLagging(tick)
                        && tick >= d.velocityGraceUntil && tick >= d.serverMoveGraceUntil && tick >= d.ghostSupportUntil
                        && d.currentArrivalMs >= d.corrResyncAtMs && d.currentArrivalMs <= now
                        && now - d.currentArrivalMs <= 150 && d.timelyProbe(d.currentArrivalMs)
                        && throughWall(world, player, sx, sy, sz, cx, cy, cz);
                d.shortClipStreak = shortClip ? d.shortClipStreak + 1 : 0;
                if ((d.corrAfterResync == EPISODE_AFTER_RESYNC || d.shortClipStreak == 3) && now - d.corrReportedMs > 60_000
                        && !isBenignPinchCollision(world, player, claimed, sx, sy, sz, cx, cy, cz)) {
                    d.corrReportedMs = now;
                    String block = world.getBlockState(feet).getBlock().getName().getString();
                    String detail = String.format(java.util.Locale.ROOT,
                            Lang.t("клиент %d раз подряд уходит в блок (%s) у %d %d %d, хотя блоки ему отправлены заново — Phase/NoClip или зависший клиент"),
                            d.corrCollideStreak, block, MathHelper.floor(sx), MathHelper.floor(sy), MathHelper.floor(sz));
                    AcJournal.write("episode", d.name, player.getUuidAsString(), "phase", 0, detail, null);
                    AttackChainDetector.probe(new ChainPlayerAdapter(player), "phase", detail);
                    dev.bastionac.argus.Argus.signal(player, dev.bastionac.argus.Signal.Kind.CORRECTION_LOOP, detail);
                }
            } else d.shortClipStreak = 0;
            // A long loop that is not about blocks at all (moved too quickly,
            // over and over): worth a look, not a verdict.
            if (!collides && d.corrStreak == 40 && now - d.corrReportedMs > 60_000) {
                d.corrReportedMs = now;
                String detail = Lang.t("сервер 40 раз подряд отклонил движение («слишком быстро/неверно»), не из-за блоков");
                AcJournal.write("episode", d.name, player.getUuidAsString(), "correction", 0, detail, null);
                dev.bastionac.argus.Argus.signal(player, dev.bastionac.argus.Signal.Kind.CORRECTION_LOOP, detail);
            }
        } catch (Throwable t) {
            BastionAC.LOGGER.debug("Ошибка обработки коррекции движения: {}", t.toString());
        }
    }

    /** Short horizontal entry into a full wall after a block resync. Require
     * the centre line to enter the interior, never just a grazing hitbox. */
    static boolean entersCube(double x, double z, double dx, double dz) {
        double distance = Math.hypot(dx, dz);
        if (!(distance >= .35 && distance < 1)) return false;
        // Coordinates are relative to the target cube. The start must fit
        // outside the wall and the end must be at least 8 cm inside it.
        if (x > -.295 && x < 1.295 && z > -.295 && z < 1.295) return false;
        return x + dx >= .08 && x + dx <= .92 && z + dz >= .08 && z + dz <= .92;
    }

    private static boolean throughWall(World world, ServerPlayerEntity player, double sx, double sy, double sz,
                                       double cx, double cy, double cz) {
        if (Math.abs(cy - sy) > .08 || player.getHeight() < 1.4) return false;
        BlockPos wall = BlockPos.ofFloored(cx, cy + 1.1, cz);
        if (!entersCube(sx - wall.getX(), sz - wall.getZ(), cx - sx, cz - sz)) return false;
        for (BlockPos pos : BlockPos.iterate(wall.add(-1, -1, -1), wall.add(1, 1, 1))) {
            if (!world.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return false;
            Block block = world.getBlockState(pos).getBlock();
            if (block instanceof net.minecraft.block.ShulkerBoxBlock || block instanceof net.minecraft.block.PistonBlock
                    || block instanceof net.minecraft.block.PistonExtensionBlock || block instanceof net.minecraft.block.PistonHeadBlock) return false;
        }
        var state = world.getBlockState(wall);
        return state.isOpaqueFullCube() && Block.isShapeFullCube(state.getCollisionShape(world, wall,
                net.minecraft.block.ShapeContext.of(player)))
                && world.isBlockSpaceEmpty(player, player.getDimensions(player.getPose()).getBoxAt(sx, sy, sz).contract(.01));
    }

    /** Sends the client the real state of every block around its feet and the box it claimed. */
    private static void resync(ServerPlayerEntity player, Box claimed, double sx, double sy, double sz) {
        if (player.networkHandler == null) return;
        World world = player.getEntityWorld();
        Box origin = player.getDimensions(player.getPose()).getBoxAt(sx, sy, sz);
        Box around = claimed.union(origin).expand(0.5, 1.0, 0.5);
        // A distant rejected destination must never turn a local resync into a world scan.
        if (around.getLengthX() > 6 || around.getLengthY() > 8 || around.getLengthZ() > 6)
            around = claimed.expand(0.5, 1.0, 0.5);
        int x0 = MathHelper.floor(around.minX), x1 = MathHelper.floor(around.maxX);
        int y0 = MathHelper.floor(around.minY), y1 = MathHelper.floor(around.maxY);
        int z0 = MathHelper.floor(around.minZ), z1 = MathHelper.floor(around.maxZ);
        int sent = 0;
        for (BlockPos pos : BlockPos.iterate(x0, y0, z0, x1, y1, z1)) {
            if (!world.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) continue;
            player.networkHandler.sendPacket(new BlockUpdateS2CPacket(pos.toImmutable(), world.getBlockState(pos)));
            if (++sent >= 64) break;
        }
    }

    /**
     * An opening Shulker Box expands its hitbox into a nearby player, and a slab/stair seam can
     * pinch a stationary player without any full-cube wall collision. Resync still runs to help
     * unstick the client, but neither is a Phase/NoClip episode.
     */
    private static boolean isBenignPinchCollision(World world, ServerPlayerEntity player, Box claimed,
                                                  double sx, double sy, double sz, double cx, double cy, double cz) {
        Box scan = claimed.expand(0.25);
        int x0 = MathHelper.floor(scan.minX), x1 = MathHelper.floor(scan.maxX);
        int y0 = MathHelper.floor(scan.minY), y1 = MathHelper.floor(scan.maxY);
        int z0 = MathHelper.floor(scan.minZ), z1 = MathHelper.floor(scan.maxZ);
        boolean sawDynamicOrPartial = false;
        boolean sawFullCubeCollision = false;
        net.minecraft.block.ShapeContext ctx = net.minecraft.block.ShapeContext.of(player);
        Box core = claimed.contract(0.04, 0.04, 0.04);
        for (BlockPos pos : BlockPos.iterate(x0, y0, z0, x1, y1, z1)) {
            net.minecraft.block.BlockState state = world.getBlockState(pos);
            if (state.isAir()) continue;
            Block b = state.getBlock();
            if (b instanceof net.minecraft.block.ShulkerBoxBlock
                    || b instanceof net.minecraft.block.PistonExtensionBlock) {
                return true;
            }
            net.minecraft.util.shape.VoxelShape shape = state.getCollisionShape(world, pos, ctx);
            if (shape.isEmpty()) continue;
            boolean hitsCore = false;
            for (Box bb : shape.getBoundingBoxes()) {
                if (bb.offset(pos.getX(), pos.getY(), pos.getZ()).intersects(core)) {
                    hitsCore = true;
                    break;
                }
            }
            if (!hitsCore) continue;
            if (Block.isShapeFullCube(shape)) {
                sawFullCubeCollision = true;
            } else {
                sawDynamicOrPartial = true;
            }
        }
        double hStepSq = (cx - sx) * (cx - sx) + (cz - sz) * (cz - sz);
        return !sawFullCubeCollision && (sawDynamicOrPartial || hStepSq <= 0.35 * 0.35);
    }
}
