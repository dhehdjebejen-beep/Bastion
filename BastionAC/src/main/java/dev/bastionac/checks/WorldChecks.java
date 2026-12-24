package dev.bastionac.checks;

import dev.bastionac.BastionAC;
import dev.bastionac.core.Action;
import dev.bastionac.core.CheckType;
import dev.bastionac.core.Lang;
import dev.bastionac.core.PlayerData;
import dev.bastionac.core.ShadowTelemetry;
import dev.bastionac.core.RhythmTracker;
import dev.bastionac.core.XrayTracker;
import dev.bastionac.telemetry.Telemetry;
import dev.bastionac.telemetry.TelemetryFormat;
import net.minecraft.item.BlockItem;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

/**
 * World interaction checks.
 *
 * <p>FastBreak uses the vanilla mining formula
 * ({@code calcBlockBreakingDelta}) so legitimate insta-mining with maxed
 * tools/haste is never flagged: if the formula says the block needs N ticks,
 * finishing dramatically earlier is a violation.
 *
 * <p>PacketMine is deliberately limited to the two rules the protocol actually
 * makes impossible — a break armed or finished from outside interaction range.
 * The "a vanilla client cannot switch slots / attack while mining" heuristics
 * that used to live here were simply false (see {@link #invalidateMining}) and
 * auto-banned legitimate players.
 */
public final class WorldChecks {

    /** Flag margin on top of the interaction range. Arming uses +1; a violation
     *  needs +3 so latency and a fast turn can never manufacture one. */
    private static final double REACH_FLAG_MARGIN = 3.0;

    public static Action onAction(ServerPlayerEntity player, PlayerData d, PlayerActionC2SPacket packet) {
        long tick = BastionAC.serverTick();
        if (player.isCreative() || player.isSpectator()) return Action.NONE;
        if (d.isFullyExempt(tick) || BastionAC.isServerLagging(tick)) {
            d.clearMining();
            return Action.NONE;
        }

        PlayerActionC2SPacket.Action a = packet.getAction();
        World world = player.getEntityWorld();

        if (a == PlayerActionC2SPacket.Action.START_DESTROY_BLOCK) {
            BlockPos pos = packet.getPos();
            double reach = eyeDistanceTo(player, pos);
            // Anti "packet mine": a break may only be armed on a block that is
            // actually within reach. Otherwise a cheat sends START from far away
            // to pre-inflate the elapsed time and later STOP up close, dodging
            // FastBreak. An out-of-reach START is ignored, so the timer never
            // starts; well past the range it is also a violation in its own right
            // — a vanilla client raycasts within reach and cannot produce one.
            // Riding (a chair on a stair included), the server holds the player at the seat while a
            // client that never sat down walks on (prior incident: 54 blocks from the chair). No verdict.
            if (player.hasVehicle()) reach = 0;
            if (reach > player.getBlockInteractionRange() + 1.0) {
                d.clearMining();
                if (reach > player.getBlockInteractionRange() + REACH_FLAG_MARGIN) {
                    d.packetMineBuffer += 1;
                    if (d.packetMineBuffer >= 2) {
                        d.packetMineBuffer = 0;
                        if (BastionAC.flag(player, d, CheckType.PACKETMINE,
                                String.format(Lang.t("начало добычи с %.1f бл"), reach))) {
                            return Action.CANCEL;
                        }
                    }
                }
                return Action.NONE;
            }

            // InteractWalls: the face being broken must be in view (3.3.1).
            if (breakWalls(player, d, packet)) {
                d.clearMining();
                // The break never happens, so the X-ray statistics below never
                // saw it — and an ore with every face covered can only be broken
                // this way: refused here, that was the end of the hidden-ore
                // signal since 3.3.1. The attempt is the evidence (3.5).
                if (BastionAC.config().check(CheckType.XRAY.key).enabled) {
                    XrayTracker.noteRefusedBreak(player, d, world.getBlockState(pos), pos,
                            XrayTracker.hasAdjacentAir(world, pos));
                }
                return Action.CANCEL;
            }

            // Nuker runs BEFORE the insta-mine exit: grass, torches and crops are
            // insta-mined, carry no timing signal, and are exactly what a nuker
            // sweeps. Rate and aim are the only things left to measure on them.
            double delta = breakingDelta(player, world, pos);
            if (nuker(player, d, pos, delta >= 1.0)) return Action.CANCEL;
            d.noteTouchedBlock(pos.asLong(), System.currentTimeMillis());
            // Insta-mine: vanilla destroys the block inside this very packet
            // (ServerPlayerInteractionManager -> finishMining "insta mine") and the
            // client, having broken it locally, sends neither STOP nor ABORT. Arming
            // a timer here left a session that could never be closed, and every later
            // attack or hotbar scroll was then read as "mining in the background".
            // That stale session is what auto-banned a legitimate player.
            if (delta >= 1.0 || world.getBlockState(pos).isAir()) {
                // X-ray statistics must see every break, including insta-mined
                // ones: an Efficiency V pickaxe insta-mines stone, and a tracer
                // with a good tool produces a perfectly readable session shape
                // made entirely of insta-broken blocks. The state is still live
                // here (finishMining runs after the START hook), so the
                // hidden-ore geometry is still measurable.
                if (BastionAC.config().check(CheckType.XRAY.key).enabled) {
                    var state = world.getBlockState(pos);
                    XrayTracker.noteBreak(player, d, state, pos,
                            XrayTracker.hasAdjacentAir(world, pos));
                }
                d.clearMining();
                return Action.NONE;
            }

            d.miningPos = pos;
            d.miningStartTick = tick;
            d.miningStartClientTicks = d.tickEndKind == 1 ? d.currentArrivalTicks : -1;
            d.miningStartDelta = delta;
            d.miningSlot = player.getInventory().getSelectedSlot();
            d.miningSawGround = player.isOnGround();
            return Action.NONE;
        }

        if (a == PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK) {
            d.clearMining();
            return Action.NONE;
        }

        if (a == PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK) {
            BlockPos pos = packet.getPos();
            BlockPos armed = d.miningPos;
            boolean sawGround = d.miningSawGround;
            d.clearMining();
            if (armed == null || !armed.equals(pos)) return Action.NONE;

            // The finishing block must be reachable now — a pre-armed START is
            // worthless if the STOP has to happen in range.
            double reach = eyeDistanceTo(player, pos);
            if (reach > player.getBlockInteractionRange() + 1.0) {
                if (reach > player.getBlockInteractionRange() + REACH_FLAG_MARGIN) {
                    d.packetMineBuffer += 1;
                    if (d.packetMineBuffer >= 2) {
                        d.packetMineBuffer = 0;
                        if (BastionAC.flag(player, d, CheckType.PACKETMINE,
                                String.format(Lang.t("завершение добычи с %.1f бл"), reach))) {
                            return Action.CANCEL;
                        }
                    }
                }
                return Action.NONE;
            }

            // The block may have been destroyed by someone else meanwhile.
            if (world.getBlockState(pos).isAir()) return Action.NONE;
            d.noteTouchedBlock(pos.asLong(), System.currentTimeMillis());

            // X-ray statistics: judge the break's shape before FastBreak
            // consumes it — the state (and its neighbours) are still live
            // here, which is exactly what the hidden-ore probe needs.
            // Observe-only: feeds EDR probes, never acts on its own.
            if (BastionAC.config().check(CheckType.XRAY.key).enabled) {
                var state = world.getBlockState(pos);
                XrayTracker.noteBreak(player, d, state, pos, XrayTracker.hasAdjacentAir(world, pos));
            }

            double nowDelta = breakingDelta(player, world, pos);
            // Started in the air, finished on the feet: vanilla digs at ground speed from the tick
            // the client stands, and after a stalled connection the server's own ground flag can
            // still be the old one (3.7.0 b21, prior incident).
            if (sawGround && !player.isOnGround()
                    && !player.isSubmergedIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                nowDelta *= 5.0;
            }
            long elapsed = tick - d.miningStartTick;
            // How long the client itself dug: its tick ends between the START and this STOP, in the
            // order they came off the wire. The server's own clock reads a dig that arrived in the
            // burst after a stall as 0 ticks: all 37 FastBreak flags of prior incident (the client had
            // dug the full time in every one).
            if (d.miningStartClientTicks >= 0 && d.currentArrivalTicks >= d.miningStartClientTicks) {
                elapsed = Math.max(elapsed, d.currentArrivalTicks - d.miningStartClientTicks);
            }

            double delta = Math.max(d.miningStartDelta, nowDelta);
            if (delta > 0 && delta < 1.0) {
                double requiredTicks = 1.0 / delta;
                // Tolerance, and why it is where it is. Vanilla accepts a STOP once
                // delta*(elapsed+1) >= 0.7, i.e. it already tolerates ~1.4x — so a
                // check that only fires past 1.25x (the old 0.8 factor minus a whole
                // tick) leaves a cheat the entire 1.1x-1.25x band, which is exactly
                // the 20-25% a FastBreak module grants. 0.85 closes it to ~1.18x.
                // The whole-tick floor stays for short breaks: a two-tick block
                // cannot be judged at all once packet jitter is worth one tick.
                double minAllowed = Math.min(requiredTicks * 0.85, requiredTicks - 1.0);
                if (elapsed < minAllowed) {
                    d.fastBreakBuffer += 1;
                    if (d.fastBreakBuffer >= 2) {
                        d.fastBreakBuffer = 0;
                        if (BastionAC.flag(player, d, CheckType.FASTBREAK,
                                String.format(Lang.t("%d тиков вместо ~%.0f"), elapsed, requiredTicks))) {
                            return Action.CANCEL;
                        }
                    }
                } else {
                    d.fastBreakBuffer = Math.max(0, d.fastBreakBuffer - 0.5);
                }
            }
        }
        return Action.NONE;
    }

    /**
     * Nuker: the two things that stay measurable when the block breaks instantly.
     *
     * <p><b>Rate.</b> Only insta-broken blocks count: a vanilla survival client
     * arms no cooldown after one, so a sweep through grass breaks up to one block
     * a tick, 20 a second. Starts on harder blocks are aborted attacks, timed by
     * FastBreak: counting them flagged a player who ran across a meadow swiping
     * flowers off the grass ("16 блоков/сек", prior incident). A nuker breaks several
     * blocks inside one tick and runs far past 20.
     *
     * <p><b>Aim.</b> The client picks its target by raycasting from the crosshair,
     * so the block must be in front of the camera. A nuker breaks whatever is in
     * range including behind the player's back, which no raycast can return. The
     * block CENTRE is compared rather than the hit point (the action packet
     * carries no hit position), so the threshold sits well past 90 degrees —
     * at point-blank the centre alone can be tens of degrees off the crosshair.
     */
    private static boolean nuker(ServerPlayerEntity player, PlayerData d, BlockPos pos, boolean instant) {
        long nowMs = System.currentTimeMillis();
        int distinct = instant ? d.recordBreakAndCountDistinct(pos.asLong(), nowMs) : 0;
        // The burst after a stalled connection hands over a second of grass at once .
        if (distinct > 22 && !d.netStalledNear(nowMs)) {
            d.nukerBuffer += 1;
            if (d.nukerBuffer >= 2) {
                d.nukerBuffer = 0;
                if (BastionAC.flag(player, d, CheckType.NUKER, distinct + Lang.t(" блоков/сек"))) return true;
            }
        } else {
            d.nukerBuffer = Math.max(0, d.nukerBuffer - 0.5);
        }

        if (d.netStalledNear(d.currentArrivalMs > 0 ? d.currentArrivalMs : nowMs)) return false;
        // A block overlapping the player's own hitbox (standing in crops/grass/1x1 hole) has its
        // centre below eye level even when its top half is right in front of the camera.
        if (player.getBoundingBox().expand(0.35).intersects(new net.minecraft.util.math.Box(pos))) {
            return false;
        }
        Vec3d eye = player.getEyePos();
        Vec3d toBlock = Vec3d.ofCenter(pos).subtract(eye);
        if (toBlock.lengthSquared() > 0.36) {
            double cos = toBlock.normalize().dotProduct(player.getRotationVec(1.0F));
            if (cos < -0.15) {
                d.nukerAimBuffer += 1;
                if (d.nukerAimBuffer >= 3) {
                    d.nukerAimBuffer = 1;
                    if (BastionAC.flag(player, d, CheckType.NUKER,
                            String.format(Lang.t("добыча блока за спиной (cos=%.2f)"), cos))) {
                        return true;
                    }
                }
            } else {
                d.nukerAimBuffer = Math.max(0, d.nukerAimBuffer - 0.5);
            }
        }
        return false;
    }

    /**
     * Drops the armed mining session, silently.
     *
     * <p>Called on a hotbar switch and on an attack. Both used to raise a
     * PACKETMINE violation on the theory that a vanilla client cannot do either
     * while a break is running. Both are wrong:
     * <ul>
     *   <li>Nothing in the vanilla client aborts a break on a slot change —
     *       {@code cancelBlockBreaking()} has exactly one call site,
     *       {@code MinecraftClient.handleBlockBreaking}, reached only when the
     *       crosshair leaves the block or the button is released. Scrolling the
     *       hotbar mid-break is ordinary play.</li>
     *   <li>{@code doAttack()} sets {@code attackCooldown = 5}, and
     *       {@code handleBlockBreaking} returns early while that cooldown runs —
     *       so clicking a block and then an entity within five ticks sends the
     *       attack with no ABORT in front of it.</li>
     * </ul>
     * Invalidating the session still costs a cheat the pre-armed timer, which is
     * all this was ever able to prove.
     */
    public static void invalidateMining(PlayerData d) {
        d.clearMining();
    }

    /** Distance from the eye to the centre of the block. */
    private static double eyeDistanceTo(ServerPlayerEntity player, BlockPos pos) {
        return player.getEyePos().distanceTo(Vec3d.ofCenter(pos));
    }

    private static double breakingDelta(ServerPlayerEntity player, World world, BlockPos pos) {
        try {
            return world.getBlockState(pos).calcBlockBreakingDelta(player, world, pos);
        } catch (RuntimeException e) {
            return 0; // unloaded chunk edge — never flag on missing data
        }
    }

    public static Action onInteractBlock(ServerPlayerEntity player, PlayerData d, PlayerInteractBlockC2SPacket packet) {
        long tick = BastionAC.serverTick();
        if (player.isCreative() || player.isSpectator()) return Action.NONE;
        if (d.isFullyExempt(tick) || BastionAC.isServerLagging(tick)) {
            d.actionRhythm.reset();
            return Action.NONE;
        }
        // BOTH hands count. Filtering on MAIN_HAND used to be a complete bypass:
        // the server places blocks from the off hand just as happily, and a cheat
        // client that only ever sends OFF_HAND interactions was never counted at
        // all. Vanilla can emit two packets for one right-click (main hand result
        // not accepted, then off hand), so de-duplicate per tick instead — a
        // vanilla client can never produce two distinct right-clicks in one tick.
        // INTERACTWALLS: every right-click on a block — opening, flicking,
        // placing against. One ray, only on a click; ahead of the per-tick
        // de-duplication below, or a harmless first click in the tick would
        // wave a second one through the wall.
        if (interactWalls(player, d, packet)) return Action.CANCEL;
        if (tick == d.lastInteractTick) return Action.NONE;
        d.lastInteractTick = tick;

        // AUTOPLACE: where on the face the click landed. A vanilla client sends
        // the point its crosshair ray hit — an arbitrary float. Placement
        // modules compute it: Wurst's ScaffoldWalk, InstantBunker, CrystalAura
        // and AnchorAura, Meteor's BlockUtils.place, all click
        // Vec3d.ofCenter(neighbour) + side*0.5 — the exact centre of the face,
        // both in-plane coordinates 0.5 to the last bit. Every interaction
        // counts, not only blocks: an end crystal is placed the same way.
        if (autoPlace(player, d, packet)) return Action.CANCEL;

        // Only actual block placements are analysed. The rate and geometry rules
        // below describe building; opening a chest, flicking a lever or spamming a
        // door is none of their business and used to feed both of them.
        boolean placing = player.getStackInHand(packet.getHand()).getItem() instanceof BlockItem;
        if (!placing) return Action.NONE;
        if (BastionAC.config().general.shadowTelemetryEnabled) {
            ShadowTelemetry.recordPlacementAttempt();
        }

        Action action = Action.NONE;
        if (airPlace(player, d, packet)) action = Action.max(action, Action.CANCEL);
        if (scaffold(player, d, packet)) action = Action.max(action, Action.CANCEL);

        long now = System.currentTimeMillis();
        // Skip FastPlace rate and rhythm accounting when planting seeds/crops on farmland,
        // soul sand or existing stems while walking a row (interacts exceed 11/s normally).
        boolean cropPlanting = isCropPlanting(player.getEntityWorld(), packet.getBlockHitResult());
        if (!cropPlanting) {
            int perSecond = d.recordPlaceAndCountLastSecond(now);
            // Vanilla hold-to-place is ~5/s; fast manual clicking reaches ~8-10/s, so
            // 11 keeps legit players clear while catching 2x+ FastPlace scaffolding.
            // Violations are rate-limited: flagging on every packet added VL as fast as
            // the cheat sent packets, which turned a one-second burst into a kick.
            if (perSecond > 11) {
                if (now - d.lastFastPlaceFlagMs >= 250) {
                    d.lastFastPlaceFlagMs = now;
                    if (BastionAC.flag(player, d, CheckType.FASTPLACE, perSecond + Lang.t(" блоков/сек"))) {
                        action = Action.max(action, Action.CANCEL);
                    }
                }
                if (perSecond > 16) action = Action.max(action, Action.CANCEL);
            }
            rhythm(player, d, now);
        }
        return action;
    }

    /** True when the player is planting seeds/crops on farmland, soul sand or crop/stem blocks. */
    private static boolean isCropPlanting(World world, BlockHitResult hit) {
        if (hit == null) return false;
        try {
            net.minecraft.block.BlockState clicked = world.getBlockState(hit.getBlockPos());
            return clicked.isOf(net.minecraft.block.Blocks.FARMLAND)
                    || clicked.isOf(net.minecraft.block.Blocks.SOUL_SAND)
                    || clicked.getBlock() instanceof net.minecraft.block.CropBlock
                    || clicked.getBlock() instanceof net.minecraft.block.NetherWartBlock
                    || clicked.getBlock() instanceof net.minecraft.block.StemBlock
                    || clicked.getBlock() instanceof net.minecraft.block.AttachedStemBlock;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * InteractWalls: a block clicked through another one (3.3.1).
     *
     * <p>A vanilla client picks the block under its crosshair with a ray that
     * stops at the first block with an outline — it cannot click a chest,
     * lever or door behind a wall. So the server casts the same ray, from the
     * eyes to the point the packet says was clicked; if another block stands
     * in the way, the client did not look at what it clicked.
     *
     * <p>Light by design: it runs only on a right-click on a block (not every
     * tick), costs one ray, and casts more only when that one is blocked —
     * the interact packet arrives before the tick's move, so the eyes may be
     * a step behind or ahead (previous and next position, standing and
     * sneaking height). The click is refused every time (and the client's
     * view put back); a flag needs a streak, because a block changing in the
     * milliseconds between the client's ray and the server's is not the
     * sender's fault.
     */
    private static boolean interactWalls(ServerPlayerEntity player, PlayerData d, PlayerInteractBlockC2SPacket packet) {
        if (!BastionAC.config().check(CheckType.INTERACTWALLS.key).enabled) return false;
        if (d.netStalledNear(d.currentArrivalMs > 0 ? d.currentArrivalMs : System.currentTimeMillis())) return false;
        BlockHitResult hit = packet.getBlockHitResult();
        if (hit == null) return false;
        BlockPos target = hit.getBlockPos();
        Vec3d point = hit.getPos();
        World world = player.getEntityWorld();
        // Farther than any interaction: the server refuses it anyway, and reach is not this check's business.
        if (player.getEyePos().squaredDistanceTo(point) > 7.0 * 7.0) return false;
        Boolean seen = seenFromSomewhere(player, d, eye -> seesClick(world, player, d, eye, point, target));
        if (seen == null) return false;
        if (seen) {
            interactWallsClean(d);
            return false;
        }
        resync(player, packet);
        interactWallsViolation(player, d, target, !XrayTracker.hasAdjacentAir(world, target), String.format(
                Lang.t("клик сквозь блок по %s на %d %d %d"),
                world.getBlockState(target).getBlock().getName().getString(),
                target.getX(), target.getY(), target.getZ()));
        return true;
    }

    /**
     * Break-through-walls: a block whose breaking starts behind another one
     * (3.3.1). The client starts breaking the block its outline ray hits
     * first, so some point of the face it reports must be in plain view: the
     * centre or a point near one of its corners. Runs on a dig start only.
     */
    private static boolean breakWalls(ServerPlayerEntity player, PlayerData d, PlayerActionC2SPacket packet) {
        if (!BastionAC.config().check(CheckType.INTERACTWALLS.key).enabled) return false;
        // prior incident: only a dig that starts is a look at a block. Nothing is won by swiping grass through
        // a wall, and a dig in the burst after a stall was aimed from where the player stood seconds ago.
        if (packet.getAction() != PlayerActionC2SPacket.Action.START_DESTROY_BLOCK) return false;
        if (d.netStalledNear(d.currentArrivalMs > 0 ? d.currentArrivalMs : System.currentTimeMillis())) return false;
        if (player.getEntityWorld().getBlockState(packet.getPos()).getHardness(player.getEntityWorld(), packet.getPos()) == 0.0f) return false;
        BlockPos pos = packet.getPos();
        net.minecraft.util.math.Direction face = packet.getDirection();
        World world = player.getEntityWorld();
        Vec3d[] points = targetPoints(world, pos, face);
        Boolean seen = seenFromSomewhere(player, d, eye -> {
            for (Vec3d p : points) if (seesClick(world, player, d, eye, p, pos)) return true;
            return false;
        });
        if (seen == null) return false;
        if (seen) {
            interactWallsClean(d);
            return false;
        }
        player.networkHandler.sendPacket(new net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket(pos, world.getBlockState(pos)));
        player.networkHandler.sendPacket(new net.minecraft.network.packet.s2c.play.PlayerActionResponseS2CPacket(packet.getSequence()));
        interactWallsViolation(player, d, pos, !XrayTracker.hasAdjacentAir(world, pos), String.format(
                Lang.t("ломание сквозь блок: %s на %d %d %d"),
                world.getBlockState(pos).getBlock().getName().getString(), pos.getX(), pos.getY(), pos.getZ()));
        return true;
    }

    /**
     * Where the clicked face can be: on the cell's own face, and for a block that is not a full
     * cube also on each face of its shape that points the same way. The underside of an
     * upside-down stair lies half a block inside the cell, in the notch beside the step; judged on
     * the cell's bottom, it was "covered" by the stone under the stair and the break was refused
     * as through a wall (InteractWalls 2,0 on cobblestone stairs, prior incident).
     */
    static Vec3d[] targetPoints(World world, BlockPos pos, net.minecraft.util.math.Direction face) {
        Vec3d[] cell = facePoints(pos, face);
        net.minecraft.util.shape.VoxelShape shape = world.getBlockState(pos).getOutlineShape(world, pos);
        if (shape.isEmpty() || net.minecraft.block.Block.isShapeFullCube(shape)) return cell;
        java.util.List<Vec3d> out = new java.util.ArrayList<>(java.util.Arrays.asList(cell));
        int boxes = 0;
        for (net.minecraft.util.math.Box b : shape.getBoundingBoxes()) {
            if (++boxes > 6) break;
            out.addAll(java.util.Arrays.asList(shapeFacePoints(pos, b, face)));
        }
        return out.toArray(new Vec3d[0]);
    }

    /** The centre and four inset corners of one box's face, a hair outside it, in world space. */
    static Vec3d[] shapeFacePoints(BlockPos pos, net.minecraft.util.math.Box b, net.minecraft.util.math.Direction face) {
        double eps = 0.02;
        double x0 = pos.getX() + b.minX, x1 = pos.getX() + b.maxX;
        double y0 = pos.getY() + b.minY, y1 = pos.getY() + b.maxY;
        double z0 = pos.getZ() + b.minZ, z1 = pos.getZ() + b.maxZ;
        double cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, cz = (z0 + z1) / 2;
        double ix = (x1 - x0) * 0.45, iy = (y1 - y0) * 0.45, iz = (z1 - z0) * 0.45;
        boolean pos_ = face.getDirection() == net.minecraft.util.math.Direction.AxisDirection.POSITIVE;
        double[][] uv = {{0, 0}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        Vec3d[] out = new Vec3d[uv.length];
        for (int i = 0; i < uv.length; i++) {
            double a = uv[i][0], c = uv[i][1];
            out[i] = switch (face.getAxis()) {
                case X -> new Vec3d(pos_ ? x1 + eps : x0 - eps, cy + a * iy, cz + c * iz);
                case Y -> new Vec3d(cx + a * ix, pos_ ? y1 + eps : y0 - eps, cz + c * iz);
                case Z -> new Vec3d(cx + a * ix, cy + c * iy, pos_ ? z1 + eps : z0 - eps);
            };
        }
        return out;
    }

    /** The centre of a block face and four points near its corners, a hair outside the face. */
    static Vec3d[] facePoints(BlockPos pos, net.minecraft.util.math.Direction face) {
        Vec3d c = Vec3d.ofCenter(pos).add(face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5);
        double[][] uv = {{0, 0}, {0.45, 0.45}, {0.45, -0.45}, {-0.45, 0.45}, {-0.45, -0.45}};
        Vec3d[] out = new Vec3d[uv.length];
        for (int i = 0; i < uv.length; i++) {
            double a = uv[i][0], b = uv[i][1];
            out[i] = switch (face.getAxis()) {
                case X -> c.add(0, a, b);
                case Y -> c.add(a, 0, b);
                case Z -> c.add(a, b, 0);
            };
        }
        return out;
    }

    /**
     * Whether the target was in view from where the eyes are now — or, when
     * not, from where they were a move ago or will be after this tick's move,
     * standing or sneaking (the interact packet arrives before the tick's
     * move). Null when the world could not be read: never convict on missing
     * data. One test in the honest case; the rest only when it fails.
     */
    static Boolean seenFromSomewhere(ServerPlayerEntity player, PlayerData d, java.util.function.Predicate<Vec3d> sees) {
        try {
            if (sees.test(player.getEyePos())) return true;
            double eyeH = player.getEyeY() - player.getY();
            double px = player.getX(), py = player.getY(), pz = player.getZ();
            double dx = px - d.prevMoveX, dy = py - d.prevMoveY, dz = pz - d.prevMoveZ;
            double[][] feet = {
                    {d.prevMoveX, d.prevMoveY, d.prevMoveZ},
                    {px + dx, py + dy, pz + dz},
                    {d.prevMoveX - dx, d.prevMoveY - dy, d.prevMoveZ - dz},
            };
            for (double[] f : feet) {
                // Only a step away: before the first accepted move the previous position is not known.
                double sx = f[0] - px, sy = f[1] - py, sz = f[2] - pz;
                if (sx * sx + sy * sy + sz * sz > 6.25) continue;
                if (sees.test(new Vec3d(f[0], f[1] + eyeH, f[2]))) return true;
            }
            for (float h : new float[]{1.62f, 1.27f}) {
                if (Math.abs(h - eyeH) > 0.01 && sees.test(new Vec3d(px, py + h, pz))) return true;
            }
            return false;
        } catch (RuntimeException e) {
            return null;   // unloaded chunk or odd shape
        }
    }

    /** One interaction through a wall: refused by the caller; a streak raises the flag. */
    public static void interactWallsViolation(ServerPlayerEntity player, PlayerData d, String detail) {
        interactWallsViolation(player, d, null, false, detail);
    }

    public static void interactWallsViolation(ServerPlayerEntity player, PlayerData d, BlockPos pos, boolean enclosed, String detail) {
        long now = System.currentTimeMillis();
        long pingMs = player.networkHandler != null ? Math.max(0, player.networkHandler.getLatency()) : 0;
        long rttWindow = Math.min(600L, Math.max(180L, pingMs + 150L));
        if (!enclosed && pos != null) {
            // While the BlockUpdateS2CPacket from our previous refusal is still in flight to a
            // high-ping client (200-300 ms), holding the mouse button repeats START/INTERACT on
            // the same unacknowledged block or immediate neighbour inside the same RTT window.
            if (pos.asLong() == d.lastInteractWallsRefusePos && now - d.lastInteractWallsRefuseMs < rttWindow) {
                return;
            }
            if (now - d.lastInteractWallsRefuseMs < 120L) {
                return;
            }
        }
        d.lastInteractWallsRefuseMs = now;
        Telemetry.interactCtx(player, d.currentArrivalMs, TelemetryFormat.CTX_INTERACT_WALLS);
        if (pos != null) d.lastInteractWallsRefusePos = pos.asLong();
        d.interactWallsBuffer += enclosed ? 1.5 : 1.0;
        if (d.interactWallsBuffer >= 3) {
            d.interactWallsBuffer = 1;
            BastionAC.flag(player, d, CheckType.INTERACTWALLS, detail);
        }
    }

    /** A clean interaction: the streak cools down. */
    public static void interactWallsClean(PlayerData d) {
        d.interactWallsBuffer = Math.max(0, d.interactWallsBuffer - 0.5);
    }

    static boolean seesClick(World world, ServerPlayerEntity player, Vec3d eye, Vec3d point, BlockPos target) {
        return seesClick(world, player, null, eye, point, target);
    }

    /** Advances {@code pos} along {@code dirUnit} past the exit face of {@code voxel} so rays do not re-hit the same crop/plant. */
    static Vec3d advancePastVoxel(Vec3d pos, Vec3d dirUnit, BlockPos voxel) {
        double tExit = Double.POSITIVE_INFINITY;
        double[] p = {pos.x, pos.y, pos.z};
        double[] d = {dirUnit.x, dirUnit.y, dirUnit.z};
        int[] b = {voxel.getX(), voxel.getY(), voxel.getZ()};
        for (int axis = 0; axis < 3; axis++) {
            double da = d[axis];
            if (Math.abs(da) < 1.0e-9) continue;
            double bound = da > 0 ? b[axis] + 1.0 : b[axis];
            double t = (bound - p[axis]) / da;
            if (t >= 0 && t < tExit) tExit = t;
        }
        double step = Double.isFinite(tExit) ? Math.max(0.02, tExit + 0.005) : 0.05;
        return pos.add(dirUnit.multiply(step));
    }

    /**
     * Whether nothing stands between the eyes and the clicked point: the
     * client's own ray (block outlines, fluids ignored), run a hair past the
     * point into the clicked block.
     */
    static boolean seesClick(World world, ServerPlayerEntity player, PlayerData d, Vec3d eye, Vec3d point, BlockPos target) {
        Vec3d dir = point.subtract(eye);
        double len = dir.length();
        if (len < 1.0e-3) return true;
        Vec3d dirUnit = dir.multiply(1.0 / len);
        Vec3d end = point.add(dirUnit.multiply(0.02));
        Vec3d from = eye;
        long nowMs = System.currentTimeMillis();
        long recentWindowMs = player != null && player.networkHandler != null
                ? Math.min(800L, Math.max(350L, player.networkHandler.getLatency() + 250L)) : 350L;
        // Plants and blocks broken by this player inside the RTT window are not walls.
        for (int guard = 0; guard < 12; guard++) {
            BlockHitResult r = world.raycast(new net.minecraft.world.RaycastContext(from, end,
                    net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
                    net.minecraft.world.RaycastContext.FluidHandling.NONE, player));
            if (r.getType() == net.minecraft.util.hit.HitResult.Type.MISS) return true;
            if (r.getBlockPos().equals(target)) return true;
            // The eyes inside a block (crawling, a slab overhead): the client's ray starts there too.
            if (r.getPos().squaredDistanceTo(eye) < 1.0e-4) return true;
            // Grazing an edge the clicked block shares with its neighbour.
            if (r.getPos().squaredDistanceTo(point) < 0.08 * 0.08) return true;
            net.minecraft.block.BlockState hit = world.getBlockState(r.getBlockPos());
            boolean fullCube = true;
            try {
                fullCube = net.minecraft.block.Block.isShapeFullCube(hit.getOutlineShape(world, r.getBlockPos()));
            } catch (RuntimeException ignored) {
            }
            if (!fullCube && r.getPos().squaredDistanceTo(point) < 0.16 * 0.16) return true;
            boolean recentlyTouched = d != null && d.wasRecentlyTouched(r.getBlockPos().asLong(), nowMs, recentWindowMs);
            if (!recentlyTouched && (!hit.getCollisionShape(world, r.getBlockPos()).isEmpty()
                    || hit.getHardness(world, r.getBlockPos()) != 0.0f)) {
                return false;
            }
            from = advancePastVoxel(r.getPos(), dirUnit, r.getBlockPos());
            if (from.subtract(eye).dotProduct(dirUnit) >= len + 0.01) return true;
        }
        return false;
    }

    /** Puts back what the client predicted for a refused click: the two blocks, and the sequence it waits for. */
    private static void resync(ServerPlayerEntity player, PlayerInteractBlockC2SPacket packet) {
        BlockHitResult hit = packet.getBlockHitResult();
        World world = player.getEntityWorld();
        BlockPos pos = hit.getBlockPos();
        BlockPos side = pos.offset(hit.getSide());
        player.networkHandler.sendPacket(new net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket(pos, world.getBlockState(pos)));
        player.networkHandler.sendPacket(new net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket(side, world.getBlockState(side)));
        player.networkHandler.sendPacket(new net.minecraft.network.packet.s2c.play.PlayerActionResponseS2CPacket(packet.getSequence()));
    }

    /**
     * AirPlace: the clicked block has nothing to click.
     *
     * <p>A vanilla client picks its target by raycasting from the crosshair,
     * and that raycast can only return a block with an outline shape. Air has
     * none, and neither does a bare fluid — so an interact packet naming one
     * of those is a position the client never actually looked at. That is
     * exactly what AirPlace (and most "place anywhere" reach modules) send.
     *
     * <p>Buffered rather than instant, for one honest reason: a block can be
     * destroyed by somebody else in the milliseconds between the client's
     * raycast and the packet arriving here, and that leaves air behind
     * through no fault of the sender. A single occurrence is latency; a
     * stream of them is a module.
     */
    /**
     * True when the click is a computed face centre: the two in-plane
     * coordinates of the hit point, relative to the clicked block, are exactly
     * 0.5. The packet carries them as floats, so a raycast hitting that point
     * by chance is a one-in-2^48 event per click.
     */
    static boolean isFaceCentre(double fx, double fy, double fz, net.minecraft.util.math.Direction.Axis normal) {
        final double eps = 1.0e-6;
        boolean cx = Math.abs(fx - 0.5) < eps, cy = Math.abs(fy - 0.5) < eps, cz = Math.abs(fz - 0.5) < eps;
        return switch (normal) {
            case X -> cy && cz;
            case Y -> cx && cz;
            case Z -> cx && cy;
        };
    }

    private static boolean autoPlace(ServerPlayerEntity player, PlayerData d, PlayerInteractBlockC2SPacket packet) {
        BlockHitResult hit = packet.getBlockHitResult();
        BlockPos bp = hit.getBlockPos();
        Vec3d at = hit.getPos();
        if (!isFaceCentre(at.x - bp.getX(), at.y - bp.getY(), at.z - bp.getZ(), hit.getSide().getAxis())) {
            d.placeCenterStreak = 0;
            return false;
        }
        d.placeCenterStreak++;
        if (d.placeCenterStreak < 4) return false;
        int streak = d.placeCenterStreak;
        d.placeCenterStreak = 2;
        return BastionAC.flag(player, d, CheckType.AUTOPLACE,
                streak + Lang.t(" кликов подряд точно в центр грани блока (координаты вычислены, а не наведены)"));
    }

    private static boolean airPlace(ServerPlayerEntity player, PlayerData d, PlayerInteractBlockC2SPacket packet) {
        if (!BastionAC.config().check(CheckType.AIRPLACE.key).enabled) return false;
        if (d.netStalledNear(d.currentArrivalMs > 0 ? d.currentArrivalMs : System.currentTimeMillis())) return false;
        BlockHitResult hit = packet.getBlockHitResult();
        if (hit == null) return false;
        World world = player.getEntityWorld();
        BlockPos pos = hit.getBlockPos();
        net.minecraft.block.BlockState state;
        try {
            state = world.getBlockState(pos);
        } catch (RuntimeException e) {
            return false; // unloaded chunk — never convict on missing data
        }
        boolean nothingThere;
        try {
            nothingThere = state.isAir()
                    || (!state.getFluidState().isEmpty() && state.getOutlineShape(world, pos).isEmpty());
        } catch (RuntimeException e) {
            return false;
        }
        if (!nothingThere) {
            d.airPlaceBuffer = Math.max(0, d.airPlaceBuffer - 0.5);
            return false;
        }
        resync(player, packet);
        long nowMs = System.currentTimeMillis();
        long pingMs = player.networkHandler != null ? Math.max(0, player.networkHandler.getLatency()) : 0;
        long recentWindowMs = Math.min(1200L, Math.max(400L, pingMs + 350L));
        long tick = BastionAC.serverTick();
        boolean ghostCell = d.wasRecentlyTouched(pos.asLong(), nowMs, recentWindowMs)
                || (tick < d.ghostSupportUntil && pos.getX() == d.ghostX && pos.getZ() == d.ghostZ
                        && Math.abs((pos.getY() + 1) - d.ghostTopY) <= 1.0);
        if (ghostCell) {
            return false;
        }
        Telemetry.interactCtx(player, d.currentArrivalMs, TelemetryFormat.CTX_AIR_PLACE);
        d.airPlaceBuffer += 1;
        if (d.airPlaceBuffer >= 3) {
            d.airPlaceBuffer = 1;
            return BastionAC.flag(player, d, CheckType.AIRPLACE, String.format(
                    Lang.t("клик по пустоте на %d %d %d (%s)"),
                    pos.getX(), pos.getY(), pos.getZ(),
                    state.isAir() ? Lang.t("воздух") : Lang.t("жидкость без формы")));
        }
        return false;
    }

    /**
     * Scaffold geometry. Two independent rules, because the obvious one cannot
     * be trusted on its own:
     *
     * <p><b>(1) Eye side of the face — hard.</b> The click ray enters the block
     * through the face it reports, so the eye must lie on the OUTER side of that
     * face's surface plane. This is measured against the hit POSITION from the
     * packet (not the block's full-cube boundary, which would false-flag every
     * slab, stair and snow layer) and needs no rotation at all, so it cannot be
     * knocked over by packet ordering.
     *
     * <p><b>(2) Look vector vs face normal — soft.</b> Geometrically a legit
     * placement has {@code look · normal < 0}, but
     * {@code PlayerInteractBlockC2SPacket} carries no rotation in 1.21.11 and the
     * interact packet is sent BEFORE the move packet of the same client tick, so
     * the server's yaw/pitch here are one tick old. A single mouse flick can flip
     * the sign on a near-tangent placement, which is why this one only counts
     * through a streak: a hand produces one such placement, a Scaffold module
     * produces them continuously.
     */
    private static boolean scaffold(ServerPlayerEntity player, PlayerData d, PlayerInteractBlockC2SPacket packet) {
        BlockHitResult hit = packet.getBlockHitResult();
        if (hit == null || hit.getSide() == null || hit.isInsideBlock()) return false;
        var side = hit.getSide();
        double nx = side.getOffsetX();
        double ny = side.getOffsetY();
        double nz = side.getOffsetZ();

        Vec3d eye = player.getEyePos();
        Vec3d hitPos = hit.getPos();
        Vec3d look = player.getRotationVec(1.0F);
        // Signed distance of the eye from the clicked surface, along its normal.
        double outside = (eye.x - hitPos.x) * nx + (eye.y - hitPos.y) * ny + (eye.z - hitPos.z) * nz;
        double dot = look.x * nx + look.y * ny + look.z * nz;
        Vec3d toHit = hitPos.subtract(eye);
        double dist = toHit.length();
        double aim = dist > 1.0e-4 ? toHit.multiply(1.0 / dist).dotProduct(look) : 1.0;

        if (BastionAC.config().general.debugChecks) {
            BastionAC.LOGGER.info("[DEBUG place] {} side={} outside={} dot={} aim={} dist={} hit={} eye={} look={}",
                    d.name, side.name(), String.format("%.3f", outside), String.format("%.3f", dot),
                    String.format("%.3f", aim), String.format("%.2f", dist), hitPos, eye, look);
        }

        // The eye position is itself one tick old, so allow a full tick of travel
        // (a jump start is 0.42 blocks) before calling the geometry impossible.
        if (outside < -0.5) {
            if (BastionAC.flag(player, d, CheckType.SCAFFOLD,
                    String.format(Lang.t("клик по грани %s изнутри (%.2f бл)"), side.name(), outside))) {
                return true;
            }
            return false;
        }

        // AIM. The client picks the block face by raycasting from the crosshair, so
        // the hit position always lies ON the look ray. This is what a flat bridge
        // gives away: the module clicks the face of the block beside the player's
        // feet while the player walks forward looking level, putting the hit point
        // 70-120 degrees off the camera. The face-normal rule below cannot see that
        // (a horizontal look against a horizontal face normal reads as legitimate),
        // which is why holding W produced a hundred blocks of bridge in silence.
        //
        // The floor is generous on purpose. Both the eye position and the rotation
        // the server holds are one tick old, and at point-blank a tick of travel is
        // worth tens of degrees, so this only convicts a placement pointing away
        // from the camera, and only as a streak.
        if (dist > 0.6 && aim < 0.4) {
            d.scaffoldAimBuffer += 1;
            if (d.scaffoldAimBuffer >= 3) {
                d.scaffoldAimBuffer = 1;
                if (BastionAC.flag(player, d, CheckType.SCAFFOLD, String.format(
                        Lang.t("постановка мимо взгляда (%.0f° от прицела, %.1f бл)"),
                        Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, aim)))), dist))) {
                    return true;
                }
            }
        } else {
            d.scaffoldAimBuffer = Math.max(0, d.scaffoldAimBuffer - 0.5);
        }

        if (dot > 0.05) {
            d.scaffoldBuffer += 1;
            if (d.scaffoldBuffer >= 4) {
                d.scaffoldBuffer = 2;
                return BastionAC.flag(player, d, CheckType.SCAFFOLD,
                        String.format(Lang.t("взгляд изнутри грани %s (dot=%.2f) x4"), side.name(), dot));
            }
        } else {
            d.scaffoldBuffer = Math.max(0, d.scaffoldBuffer - 1);
        }
        return false;
    }

    /**
     * Vanilla's hold-to-use auto-repeat ({@code itemUseCooldown = 4} client
     * ticks). A player simply holding right-click to bridge or build a wall
     * places a block every 200 ms with machine precision, so this one cadence
     * must be waved through — it is the only perfectly even interaction series
     * a hand can produce. The window is wide because the gaps are measured on
     * ARRIVAL inside a server tick, so server-side jitter shifts the mean.
     */
    private static final double VANILLA_HOLD_MS = 200.0;
    /**
     * Tight on purpose. Vanilla's hold rate is a fixed four client ticks and does
     * NOT vary with what the player is doing, so a legitimate holder always sits
     * at 200 ms. A Scaffold, by contrast, is paced by movement — one block per
     * block travelled, about 178 ms at sprint — and a 45 ms window swallowed
     * exactly that, which is why a hundred-block bridge produced no rhythm flag.
     */
    private static final double VANILLA_HOLD_TOLERANCE_MS = 20.0;

    /**
     * AutoAction: the same rhythm heuristic the combat side uses, pointed at
     * world interaction. Catches what a rate check cannot — build macros and
     * AFK farm bots that stay under the per-second ceiling but hit their button
     * on a metronome.
     *
     * <p>Block BREAKING is deliberately not analysed: mining time is a fixed
     * function of block and tool, so holding the button produces a perfectly
     * even series for entirely legitimate reasons and an auto-miner looks
     * exactly the same. There is no signal there to read.
     */
    private static void rhythm(ServerPlayerEntity player, PlayerData d, long now) {
        RhythmTracker.Verdict verdict = d.actionRhythm.push(now);
        if (verdict == null) return;
        if (Math.abs(verdict.mean - VANILLA_HOLD_MS) <= VANILLA_HOLD_TOLERANCE_MS) {
            d.autoActionBuffer = Math.max(0, d.autoActionBuffer - 1);
            return;
        }
        if (verdict.suspicious()) {
            d.autoActionBuffer += verdict.signals() >= 2 ? 2 : 1;
            if (d.autoActionBuffer >= 3) {
                d.autoActionBuffer = 0;
                BastionAC.flag(player, d, CheckType.AUTOACTION, verdict.describe());
            }
        } else {
            d.autoActionBuffer = Math.max(0, d.autoActionBuffer - 1);
        }
    }

    private WorldChecks() {}
}
