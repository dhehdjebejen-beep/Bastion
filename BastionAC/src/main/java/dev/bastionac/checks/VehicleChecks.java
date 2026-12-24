package dev.bastionac.checks;

import dev.bastionac.BastionAC;
import dev.bastionac.core.Action;
import dev.bastionac.core.CheckType;
import dev.bastionac.core.Lang;
import dev.bastionac.core.MathUtil;
import dev.bastionac.core.PlayerData;
import net.minecraft.entity.Entity;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.entity.vehicle.AbstractMinecartEntity;
import net.minecraft.network.packet.c2s.play.VehicleMoveC2SPacket;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

/**
 * Vehicle movement — the one packet path the engine never looked at.
 *
 * <p>While a player rides something, their own {@code PlayerMove} packets stop
 * carrying the real position: the vehicle is the moving object, and the client
 * is authoritative for it through {@code VehicleMoveC2SPacket}. Vanilla only
 * refuses a vehicle move of more than a hundred blocks, so everything under
 * that — BoatFly, VehicleSpeed, EntityControl, flying a minecart off the
 * rails — arrived completely unexamined.
 *
 * <p>Two rules, both measured against the vehicle's own physics rather than a
 * flat constant:
 * <ul>
 *   <li><b>Speed.</b> Horizontal distance per packet against a ceiling derived
 *       from the vehicle type, with ice, rails and the server's own knockback
 *       budget accounted for. A boat on blue ice is genuinely fast, so the ice
 *       allowance is generous; a boat in open air is not.</li>
 *   <li><b>Ascent.</b> Nothing rideable climbs under its own power. Rising for
 *       several consecutive packets with no support beneath the hull, no
 *       liquid, no climbable and no server-granted velocity is BoatFly — a
 *       vanilla boat has no thrust and simply falls.</li>
 * </ul>
 *
 * <p>Both are buffered and both bail out on anything ambiguous (dismount,
 * vehicle swap, teleport, server lag, a fresh mount), so ordinary riding —
 * including a horse jumping and a minecart cresting a slope — never flags.
 */
public final class VehicleChecks {

    /** Packets of ascent before the climb counts as powered flight. */
    private static final int ASCENT_PACKETS = 6;
    /** Packets without support after which a vehicle must be falling. */
    private static final int HOVER_PACKETS = 20;
    /** Ticks after mounting during which physics is still settling. */
    private static final long MOUNT_GRACE_TICKS = 20;

    public static Action onVehicleMove(ServerPlayerEntity player, PlayerData d, VehicleMoveC2SPacket packet) {
        long tick = BastionAC.serverTick();
        if (player.isCreative() || player.isSpectator()) return Action.NONE;
        if (d.isFullyExempt(tick) || BastionAC.isServerLagging(tick) || BastionAC.isAuthFrozen(player)) {
            d.vehicleInit = false;
            return Action.NONE;
        }

        Entity vehicle = player.getRootVehicle();
        if (vehicle == null || vehicle == player) {
            d.vehicleInit = false;
            return Action.NONE;
        }
        // Only the pilot's packets describe the vehicle; a passenger's are ignored
        // by vanilla anyway, and judging them would flag the wrong player.
        if (vehicle.getControllingPassenger() != player) {
            d.vehicleInit = false;
            return Action.NONE;
        }

        if (d.lastVehicleId != vehicle.getId()) {
            d.lastVehicleId = vehicle.getId();
            d.vehicleTimer.requestReset();
            d.vehicleInit = false;
            d.vehicleSinceTick = tick;
            d.vehicleAirTicks = 0;
            d.vehicleBuffer = 0;
            d.vehicleAirBuffer = 0;
            d.vehicleHoverBuffer = 0;
            d.lastVehHDist = 0;
        }

        Vec3d pos = packet.position();
        if (!d.vehicleInit) {
            anchor(d, pos);
            return Action.NONE;
        }

        double dx = pos.x - d.lastVehX;
        double dy = pos.y - d.lastVehY;
        double dz = pos.z - d.lastVehZ;
        double hDist = MathUtil.horizontal(dx, dz);

        // A server-side reposition (teleport, portal, dismount-fling) moves the
        // vehicle itself, so the authoritative position sits far from our last
        // sample. Re-anchor instead of flagging — a client-side jump cannot move
        // the server's copy of the vehicle.
        double sdx = vehicle.getX() - d.lastVehX;
        double sdz = vehicle.getZ() - d.lastVehZ;
        if (MathUtil.horizontal(sdx, sdz) > 8.0 || Math.abs(vehicle.getY() - d.lastVehY) > 8.0) {
            d.lastVehicleResyncMs = System.currentTimeMillis();
            anchor(d, pos);
            return Action.NONE;
        }

        boolean settling = tick - d.vehicleSinceTick < MOUNT_GRACE_TICKS;
        boolean velocityActive = tick < d.velocityGraceUntil;
        World world = player.getEntityWorld();
        Env env = scan(world, vehicle, pos);
        if (env.bubble) {
            d.vehicleGraceUntil = Math.max(d.vehicleGraceUntil, tick + 25);
            velocityActive = true;
        }

        boolean camelDash = false;
        if (vehicle instanceof net.minecraft.entity.passive.CamelEntity camel) {
            if (camel.isDashing()
                    || MathUtil.horizontal(vehicle.getVelocity().x, vehicle.getVelocity().z) > 0.42
                    || dy > 0.25) {
                d.camelDashGraceUntil = Math.max(d.camelDashGraceUntil, tick + 40);
            }
            camelDash = tick < d.camelDashGraceUntil;
        }

        Action action = Action.NONE;

        // ---------------- SPEED ----------------
        if (!settling) {
            double limit = baseSpeed(vehicle);
            if (camelDash) {
                limit = Math.max(limit, 2.45);
            } else if (vehicle instanceof net.minecraft.entity.passive.CamelEntity) {
                limit = Math.max(limit, d.lastVehHDist * 0.91 + 0.16);
            }
            if (env.ice) limit *= 5.0;       // blue ice boats genuinely fly along
            else if (env.rail) limit *= 2.2; // powered rails push a minecart hard
            if (env.liquid) {
                limit *= 1.25;
                if (vehicle instanceof AbstractBoatEntity) {
                    limit = Math.max(limit, d.lastVehHDist * 0.95 + 0.15);
                    if (hasDolphinBoost(world, player, vehicle)) {
                        limit = Math.max(limit * 1.85, 1.48);
                    }
                }
            }
            // A boat on plain ground barely moves: it pushes off with 0.04 a
            // tick and keeps only the block's slipperiness of its speed, so on
            // grass, stone or sand it tops out near 0.06 a tick. The flat 0.65
            // above is the water ceiling; on land it let BoatSpeed drive across
            // fields at ten blocks a second untouched (prior incident, controlled test).
            // Momentum from water or ice decays by that same slipperiness each
            // tick, so the previous packet's speed carries over, decayed.
            if (vehicle instanceof AbstractBoatEntity && env.support && !env.liquid && !env.ice
                    && !env.rail && !env.slowing) {
                double s = Math.min(0.9, Math.max(0.6, env.slip));
                double terminal = 0.04 * s / (1.0 - s);
                double land = Math.max(terminal * 1.5 + 0.10, d.lastVehHDist * s + 0.04 + 0.06);
                limit = Math.min(limit, land);
            }
            if (velocityActive) limit += Math.max(0, d.velocityBudget);
            limit *= Math.max(0.9, BastionAC.config().general.speedToleranceMultiplier);

            // A Happy Ghast is free to hover. Apply a separate powered-flight
            // ceiling to sustained ascent, never the boat gravity test.
            boolean excessRise = vehicle instanceof net.minecraft.entity.passive.HappyGhastEntity ghast
                    && !velocityActive && !env.bubble && tick >= d.vehicleGraceUntil
                    && dy > ghastRiseLimit(ghast.getAttributeValue(net.minecraft.entity.attribute.EntityAttributes.FLYING_SPEED));
            if (hDist > limit || excessRise) {
                d.vehicleBuffer += 1;
                if (d.vehicleBuffer > 4) {
                    d.vehicleBuffer = 2;
                    String detail = excessRise ? String.format("Счастливый гаст: подъём %.2f бл/пакет", dy)
                            : String.format(Lang.t("%s %.2f бл/пакет (лимит %.2f)"), nameOf(vehicle), hDist, limit);
                    if (BastionAC.flag(player, d, CheckType.VEHICLE, detail)) {
                        action = Action.max(action, Action.SETBACK);
                    }
                }
            } else {
                d.vehicleBuffer = Math.max(0, d.vehicleBuffer - 0.5);
            }
            d.lastVehHDist = Math.min(hDist, limit);
        }

        // ---------------- ASCENT (BoatFly) ----------------
        boolean supported = env.support || env.liquid || env.climbable || env.rail;
        if (supported || settling || velocityActive || camelDash) {
            d.vehicleAirTicks = 0;
        } else {
            d.vehicleAirTicks++;
        }
        // A rideable entity that can genuinely fly under its own power is exempt:
        // the happy ghast is a mount, not an exploit.
        boolean canFlyItself = canFly(nameOf(vehicle));
        boolean free = !canFlyItself && !supported && !env.slowing && !settling && !velocityActive && !camelDash;
        if (free && dy > 0.02) {
            if (d.vehicleAirTicks > ASCENT_PACKETS) {
                d.vehicleAirBuffer += 1;
                if (d.vehicleAirBuffer > 2) {
                    d.vehicleAirBuffer = 1;
                    if (BastionAC.flag(player, d, CheckType.VEHICLE, String.format(
                            Lang.t("%s поднимается без опоры: dy=%.3f, %d пакетов в воздухе"),
                            nameOf(vehicle), dy, d.vehicleAirTicks))) {
                        action = Action.max(action, Action.SETBACK);
                    }
                }
            }
        } else if (free && d.vehicleAirTicks > HOVER_PACKETS && dy > -0.03) {
            // Hovering. Every vehicle without support falls (a boat gains
            // 0.04 a tick downwards, a horse 0.08); a full horse jump is long
            // past its apex after twenty ticks. Flat flight and a slow climb
            // under the +0.02 line used to pass untouched, and so did a
            // staircase — two fast climbs, then level ticks that drained the
            // buffer (3.5 beta, audit). Level flight now drains nothing.
            d.vehicleHoverBuffer += 1;
            if (d.vehicleHoverBuffer > 4) {
                d.vehicleHoverBuffer = 2;
                if (BastionAC.flag(player, d, CheckType.VEHICLE, String.format(
                        Lang.t("%s не падает без опоры: dy=%.3f, %d пакетов в воздухе"),
                        nameOf(vehicle), dy, d.vehicleAirTicks))) {
                    action = Action.max(action, Action.SETBACK);
                }
            }
        } else if (supported || dy < -0.05) {
            // Only a real descent, or support, takes evidence away.
            d.vehicleAirBuffer = Math.max(0, d.vehicleAirBuffer - 0.5);
            d.vehicleHoverBuffer = Math.max(0, d.vehicleHoverBuffer - 0.5);
        }

        if (action == Action.SETBACK && BastionAC.config().general.setbackEnabled) {
            // Put the vehicle back where the server still believes it is: the
            // packet is refused, so the server copy never moved. This used to
            // anchor on the refused packet first and then teleport to the
            // anchor — the setback delivered the vehicle to exactly the spot
            // the cheat asked for (3.5 beta, audit).
            d.lastVehicleResyncMs = System.currentTimeMillis();
            vehicle.requestTeleport(vehicle.getX(), vehicle.getY(), vehicle.getZ());
            anchor(d, new Vec3d(vehicle.getX(), vehicle.getY(), vehicle.getZ()));
        } else {
            anchor(d, pos);
        }
        return action;
    }

    private static void anchor(PlayerData d, Vec3d pos) {
        d.vehicleInit = true;
        d.lastVehX = pos.x;
        d.lastVehY = pos.y;
        d.lastVehZ = pos.z;
    }

    /** Per-tick horizontal ceiling for a vehicle on flat ground, before terrain bonuses. */
    private static double baseSpeed(Entity vehicle) {
        if (vehicle instanceof AbstractBoatEntity) return 0.65; // rafts and chest boats too
        if (vehicle instanceof AbstractMinecartEntity) return 0.65;
        if (vehicle instanceof net.minecraft.entity.passive.CamelEntity) return 1.05;
        if (vehicle instanceof net.minecraft.entity.passive.AbstractHorseEntity) return 0.80;
        if (vehicle instanceof net.minecraft.entity.passive.PigEntity
                || vehicle instanceof net.minecraft.entity.passive.StriderEntity) return 0.45;
        return 1.0; // unknown rideable: be generous, this check is not its judge
    }

    private static boolean hasDolphinBoost(World world, ServerPlayerEntity player, Entity vehicle) {
        if (player.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.DOLPHINS_GRACE)) return true;
        if (vehicle instanceof net.minecraft.entity.LivingEntity lv
                && lv.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.DOLPHINS_GRACE)) {
            return true;
        }
        try {
            return !world.getEntitiesByClass(net.minecraft.entity.passive.DolphinEntity.class,
                    vehicle.getBoundingBox().expand(14.0), Entity::isAlive).isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Full normalized input, acceleration 5/3 of flying speed and air drag 0.91. */
    static double ghastRiseLimit(double flyingSpeed) {
        return Math.max(1.0, flyingSpeed * (5.0 / 3.0) / (1 - .91) + .15);
    }

    /** Entities that legitimately move under their own power in the air. */
    static boolean canFly(String id) {
        return id.contains("ghast") || id.contains("dragon") || id.contains("allay")
                || id.contains("bee") || id.contains("phantom") || id.contains("parrot");
    }

    private static String nameOf(Entity vehicle) {
        return net.minecraft.registry.Registries.ENTITY_TYPE.getId(vehicle.getType()).getPath();
    }

    private static final class Env {
        boolean support;
        boolean liquid;
        boolean bubble;
        boolean climbable;
        boolean ice;
        boolean rail;
        /** Cobweb, powder snow, scaffolding, honey: a fall there can be near zero. */
        boolean slowing;
        /** Highest slipperiness under the hull (0.6 for ordinary blocks). */
        double slip = 0.6;
    }

    /** Probes the cells the hull actually rests in — both current server box and claimed packet box. */
    private static Env scan(World world, Entity vehicle, Vec3d claimedPos) {
        Env env = new Env();
        Box serverBox = vehicle.getBoundingBox();
        Box packetBox = serverBox.offset(claimedPos.x - vehicle.getX(),
                claimedPos.y - vehicle.getY(),
                claimedPos.z - vehicle.getZ());
        Box box = serverBox.union(packetBox);
        try {
            // Anything solid in the thin slab just beneath the hull is support.
            Box below = new Box(box.minX, box.minY - 0.35, box.minZ, box.maxX, box.minY + 0.05, box.maxZ);
            if (!world.isSpaceEmpty(vehicle, below)) env.support = true;

            for (BlockPos pos : BlockPos.iterate(
                    net.minecraft.util.math.MathHelper.floor(box.minX), net.minecraft.util.math.MathHelper.floor(box.minY - 0.5),
                    net.minecraft.util.math.MathHelper.floor(box.minZ), net.minecraft.util.math.MathHelper.floor(box.maxX),
                    net.minecraft.util.math.MathHelper.floor(box.maxY), net.minecraft.util.math.MathHelper.floor(box.maxZ))) {
                var state = world.getBlockState(pos);
                if (state.isAir()) continue;
                if (pos.getY() < box.minY) env.slip = Math.max(env.slip, state.getBlock().getSlipperiness());
                if (!state.getFluidState().isEmpty()) env.liquid = true;
                if (state.isOf(net.minecraft.block.Blocks.BUBBLE_COLUMN)) {
                    env.liquid = true;
                    env.bubble = true;
                }
                if (state.isIn(BlockTags.CLIMBABLE)) env.climbable = true;
                if (state.isIn(BlockTags.ICE)) env.ice = true;
                if (state.isIn(BlockTags.RAILS)) { env.rail = true; env.support = true; }
                if (state.isOf(net.minecraft.block.Blocks.COBWEB) || state.isOf(net.minecraft.block.Blocks.POWDER_SNOW)
                        || state.isOf(net.minecraft.block.Blocks.SCAFFOLDING)
                        || state.isOf(net.minecraft.block.Blocks.HONEY_BLOCK)) env.slowing = true;
            }
        } catch (RuntimeException e) {
            // Unloaded chunk edge — treat as supported so nothing is convicted on missing data.
            env.support = true;
        }
        return env;
    }

    private VehicleChecks() {}
}
