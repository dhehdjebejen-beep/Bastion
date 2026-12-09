package dev.bastionac.checks;

import dev.bastionac.BastionAC;
import dev.bastionac.core.Action;
import dev.bastionac.core.CheckType;
import dev.bastionac.core.Lang;
import dev.bastionac.core.MathUtil;
import dev.bastionac.core.PlayerData;
import dev.bastionac.core.ShadowTelemetry;
import dev.bastionac.telemetry.Telemetry;
import net.minecraft.block.BlockState;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.World;

/**
 * Dedicated Elytra flight checks (BastionAC 4.1.0):
 * <ul>
 * <li><b>ElytraA (invalid state):</b> repeated {@code START_FALL_FLYING}
 * packets
 * while lacking a usable glider or inside liquid.</li>
 * <li><b>ElytraB (1:1 physics simulation):</b> compares each clean gliding tick
 * against vanilla {@code LivingEntity.calcGlidingVelocity} (and
 * {@code FireworkRocketEntity.tick} while a server-tracked rocket is active,
 * with the 12-tick client/server random {@code lifeTime} spread and RTT
 * budgeted explicitly).</li>
 * <li><b>ElytraC (energy / speed envelope):</b> catches sustained hovering or
 * rocket-less climbs without losing horizontal speed, and physically
 * impossible flight speeds.</li>
 * <li><b>ElytraD (Bounce / AutoElytra):</b> catches rapid repeated
 * ground-to-glide
 * re-open cycles used to sprint across flat terrain without fireworks.</li>
 * </ul>
 *
 * <p>
 * All math helpers are pure Java so unit tests and offline session replay
 * exercise the exact same code path as the live server.
 */
public final class ElytraChecks {

    private static final float[] SIN = new float[65536];
    static {
        for (int i = 0; i < SIN.length; i++) {
            SIN[i] = (float) Math.sin(i * Math.PI * 2.0 / 65536.0);
        }
    }

    /** Vanilla MathHelper lookup sine. */
    public static float sin(float rad) {
        return SIN[(int) (rad * 10430.378f) & 65535];
    }

    /** Vanilla MathHelper lookup cosine. */
    public static float cos(float rad) {
        return SIN[(int) (rad * 10430.378f + 16384f) & 65535];
    }

    /**
     * Exact vanilla {@code LivingEntity.calcGlidingVelocity(Vec3d)} (identical
     * across Minecraft 1.21.1 through 26.3).
     *
     * @param vx      previous tick horizontal X velocity
     * @param vy      previous tick vertical Y velocity
     * @param vz      previous tick horizontal Z velocity
     * @param yaw     client yaw in degrees
     * @param pitch   client pitch in degrees
     * @param gravity effective gravity (typically {@code 0.08})
     * @return predicted {@code {vx, vy, vz}} applied to {@code move(SELF, v)}
     */
    public static double[] calcGlidingVelocity(double vx, double vy, double vz,
            float yaw, float pitch, double gravity) {
        float pitchRad = pitch * 0.017453292f;
        float yawRad = -yaw * 0.017453292f;
        float cy = cos(yawRad);
        float sy = sin(yawRad);
        float cp = cos(pitchRad);
        float sp = sin(pitchRad);
        double lx = sy * cp;
        double lz = cy * cp;
        double lookH = Math.sqrt(lx * lx + lz * lz);
        double velH = Math.hypot(vx, vz);
        double cosSq = Math.cos(pitchRad) * Math.cos(pitchRad);

        vy += gravity * (-1.0 + cosSq * 0.75);
        if (vy < 0.0 && lookH > 0.0) {
            double k = vy * -0.1 * cosSq;
            vx += lx * k / lookH;
            vy += k;
            vz += lz * k / lookH;
        }
        if (pitchRad < 0.0f && lookH > 0.0) {
            double k = velH * (-sin(pitchRad)) * 0.04;
            vx += -lx * k / lookH;
            vy += k * 3.2;
            vz += -lz * k / lookH;
        }
        if (lookH > 0.0) {
            vx += (lx / lookH * velH - vx) * 0.1;
            vz += (lz / lookH * velH - vz) * 0.1;
        }
        return new double[] { vx * 0.99, vy * 0.98, vz * 0.99 };
    }

    /**
     * Exact vanilla {@code FireworkRocketEntity.tick()} boost vector update:
     * {@code v = v + look * 0.1 + (look * 1.5 - v) * 0.5}.
     */
    public static double[] applyFireworkBoost(double vx, double vy, double vz, float yaw, float pitch) {
        float pitchRad = pitch * 0.017453292f;
        float yawRad = -yaw * 0.017453292f;
        float cy = cos(yawRad);
        float sy = sin(yawRad);
        float cp = cos(pitchRad);
        float sp = sin(pitchRad);
        double lx = sy * cp;
        double ly = -sp;
        double lz = cy * cp;
        return new double[] {
                vx + lx * 0.1 + (lx * 1.5 - vx) * 0.5,
                vy + ly * 0.1 + (ly * 1.5 - vy) * 0.5,
                vz + lz * 0.1 + (lz * 1.5 - vz) * 0.5
        };
    }

    /**
     * 3D residual against vanilla gliding without a firework, testing current and
     * previous look angles.
     */
    public static double glideResidual(double vx0, double vy0, double vz0,
            double dx, double dy, double dz,
            float yaw, float pitch, float prevYaw, float prevPitch,
            double gravity) {
        double[] p1 = calcGlidingVelocity(vx0, vy0, vz0, yaw, pitch, gravity);
        double e1 = dist3(dx - p1[0], dy - p1[1], dz - p1[2]);
        if (yaw == prevYaw && pitch == prevPitch)
            return e1;
        double[] p2 = calcGlidingVelocity(vx0, vy0, vz0, prevYaw, prevPitch, gravity);
        double e2 = dist3(dx - p2[0], dy - p2[1], dz - p2[2]);
        return Math.min(e1, e2);
    }

    /**
     * 3D residual allowing an active firework rocket (boost applied either before
     * or after {@code calcGlidingVelocity} depending on entity tick order, or
     * already burnt out on the client).
     */
    public static double fireworkResidual(double vx0, double vy0, double vz0,
            double dx, double dy, double dz,
            float yaw, float pitch, float prevYaw, float prevPitch,
            double gravity) {
        double best = glideResidual(vx0, vy0, vz0, dx, dy, dz, yaw, pitch, prevYaw, prevPitch, gravity);
        best = Math.min(best, fireworkResidualSingle(vx0, vy0, vz0, dx, dy, dz, yaw, pitch, gravity));
        if (yaw != prevYaw || pitch != prevPitch) {
            best = Math.min(best, fireworkResidualSingle(vx0, vy0, vz0, dx, dy, dz, prevYaw, prevPitch, gravity));
        }
        return best;
    }

    private static double fireworkResidualSingle(double vx0, double vy0, double vz0,
            double dx, double dy, double dz,
            float yaw, float pitch, double gravity) {
        double[] boosted = applyFireworkBoost(vx0, vy0, vz0, yaw, pitch);
        double[] after = calcGlidingVelocity(boosted[0], boosted[1], boosted[2], yaw, pitch, gravity);
        double e1 = dist3(dx - after[0], dy - after[1], dz - after[2]);

        double[] glided = calcGlidingVelocity(vx0, vy0, vz0, yaw, pitch, gravity);
        double[] postBoost = applyFireworkBoost(glided[0], glided[1], glided[2], yaw, pitch);
        double e2 = dist3(dx - postBoost[0], dy - postBoost[1], dz - postBoost[2]);
        return Math.min(e1, e2);
    }

    /**
     * Energy-conservation anomaly for rocket-less flight: hovering flat with
     * horizontal speed or climbing continuously without bleeding horizontal speed.
     */
    public static boolean isEnergyAnomaly(double prevHDist, double hDist, double dy) {
        return isEnergyAnomaly(prevHDist, hDist, dy, dy);
    }

    /**
     * Energy-conservation anomaly aware of previous vertical velocity: vanilla upward
     * pitching decelerates under gravity ({@code prevDy - dy > 0.015}) while small
     * upward lift transfers happen around low horizontal speeds.
     */
    public static boolean isEnergyAnomaly(double prevHDist, double hDist, double prevDy, double dy) {
        boolean flatHover = Math.abs(dy) < 0.025 && hDist > 0.08 && hDist >= prevHDist * 0.995;
        boolean climbingWithoutGravityLoss = dy >= prevDy - 0.015;
        boolean impossibleClimb = dy > 0.05 && hDist >= prevHDist - 0.005
                && (climbingWithoutGravityLoss || hDist > prevHDist + 0.005);
        return flatHover || impossibleClimb;
    }

    private static double dist3(double x, double y, double z) {
        return Math.sqrt(x * x + y * y + z * z);
    }

    // ------------------------------------------------------------------ server
    // hooks

    /**
     * Called by FireworkRocketEntityMixin when a boosting firework spawns for a
     * player.
     */
    public static void onFireworkStart(ServerPlayerEntity player, int lifeTimeTicks) {
        if (player == null || !BastionAC.enabled())
            return;
        PlayerData d = BastionAC.data(player);
        if (d == null)
            return;
        long tick = BastionAC.serverTick();
        int safeLife = Math.max(10, Math.min(lifeTimeTicks, 80));
        int pingTicks = pingGraceTicks(player);
        // Client and server sample FireworkRocketEntity.lifeTime independently with
        // random.nextInt(6) + random.nextInt(7) = 0..12 ticks spread, plus network RTT.
        // Cap the grace tightly so fake high ping cannot stretch one rocket forever.
        long until = tick + safeLife + 14L + pingTicks;
        d.elytraFireworkUntilTick = Math.max(d.elytraFireworkUntilTick, until);
        d.elytraFireworkClientTicks = Math.max(d.elytraFireworkClientTicks, safeLife + 14 + pingTicks);
        d.elytraFireworkWallCapTick = Math.max(d.elytraFireworkWallCapTick, tick + safeLife + 60L + pingTicks);
        d.elytraLastFireworkTick = tick;
        ShadowTelemetry.recordElytraFirework();
        Telemetry.firework(player, safeLife);
    }

    /**
     * Called by FireworkRocketEntityMixin on every server tick while the rocket
     * boosts a gliding player.
     */
    public static void onFireworkTick(ServerPlayerEntity player, int remainingTicks) {
        if (player == null || !BastionAC.enabled())
            return;
        PlayerData d = BastionAC.data(player);
        if (d == null)
            return;
        long tick = BastionAC.serverTick();
        int rem = Math.max(0, Math.min(remainingTicks, 80));
        int pingTicks = pingGraceTicks(player);
        long until = tick + rem + 14L + pingTicks;
        d.elytraFireworkUntilTick = Math.max(d.elytraFireworkUntilTick, until);
        d.elytraFireworkClientTicks = Math.max(d.elytraFireworkClientTicks, rem + 14 + pingTicks);
        d.elytraFireworkWallCapTick = Math.max(d.elytraFireworkWallCapTick, tick + rem + 60L + pingTicks);
        d.elytraLastFireworkTick = tick;
    }

    private static int pingGraceTicks(ServerPlayerEntity player) {
        if (player.networkHandler == null)
            return 2;
        int pingMs = Math.max(0, player.networkHandler.getLatency());
        return Math.min(10, (pingMs + 49) / 50);
    }

    /**
     * Called on {@code ClientCommandC2SPacket.Mode.START_FALL_FLYING} (server
     * thread).
     * Detects ElytraA (impossible state spam) and ElytraD (Bounce / AutoElytra
     * re-open loop).
     */
    public static void onStartGlidePacket(ServerPlayerEntity player, PlayerData d) {
        if (player == null || d == null)
            return;
        long tick = BastionAC.serverTick();
        if (player.isCreative() || player.isSpectator() || d.isFullyExempt(tick)
                || BastionAC.isServerLagging(tick) || BastionAC.isAuthFrozen(player)) {
            return;
        }
        long now = System.currentTimeMillis();

        // ElytraA: spamming START_FALL_FLYING without any usable glider or while
        // submerged.
        boolean hasUsableGlider = hasUsableGlider(player);
        boolean impossibleStart = !hasUsableGlider || player.isTouchingWater() || player.isInLava();
        if (impossibleStart) {
            if (now - d.elytraBadStartWindowMs > 2500L) {
                d.elytraBadStartWindowMs = now;
                d.elytraBadStartCount = 1;
            } else {
                d.elytraBadStartCount++;
            }
            if (d.elytraBadStartCount >= 5) {
                d.elytraBadStartCount = 1;
                d.elytraBadStartWindowMs = now;
                String reason = !hasUsableGlider
                        ? Lang.t("пакет раскрытия элитр без рабочих элитр (ElytraA)")
                        : Lang.t("пакет раскрытия элитр в жидкости (ElytraA)");
                d.setShadowDetail("elytraA badStarts glider=" + hasUsableGlider + " water=" + player.isTouchingWater());
                BastionAC.flag(player, d, CheckType.ELYTRA, reason);
            }
            return;
        }
        d.lastValidGlideStartTick = tick;

        // ElytraD: Bounce / AutoElytra — rapid repeated glide starts while moving
        // faster than sprint.
        int startsIn4s = d.recordElytraStartAndCount(now, 4000L);
        if (startsIn4s >= 6 && d.lastMoveHDist > 0.34 && !d.isFireworkActive(tick)
                && tick >= d.velocityGraceUntil) {
            d.elytraBounceBuffer += 1.0;
            if (d.elytraBounceBuffer >= 2.0) {
                d.elytraBounceBuffer = 0.0;
                d.setShadowDetail(String.format(java.util.Locale.ROOT,
                        "elytraD starts4s=%d lastH=%.3f", startsIn4s, d.lastMoveHDist));
                BastionAC.flag(player, d, CheckType.ELYTRA,
                        String.format(Lang.t("частое переоткрытие элитр: %d раз за 4 с, h=%.2f (ElytraD/Bounce)"),
                                startsIn4s, d.lastMoveHDist));
            }
        } else {
            d.elytraBounceBuffer = Math.max(0, d.elytraBounceBuffer - 0.25);
        }
    }

    public static boolean hasUsableGlider(ServerPlayerEntity player) {
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            if (!slot.isArmorSlot())
                continue;
            ItemStack stack = player.getEquippedStack(slot);
            if (!stack.isEmpty() && stack.contains(DataComponentTypes.GLIDER)
                    && (!stack.isDamageable() || stack.getDamage() < stack.getMaxDamage() - 1)) {
                return true;
            }
        }
        return false;
    }

    static int stallCooldownForGap(long moveGap) {
        return (int) Math.min(25L, Math.max(3L, moveGap + 2L));
    }

    /**
     * Called from {@link MovementChecks#onMove} on every position packet while
     * {@code player.isGliding()} is true.
     *
     * <p>
     * When {@code checks.elytra.mitigateVl <= 0} (the 4.1.0 default), this
     * only flags/alerts and always returns {@link Action#NONE}.
     */
    public static Action onGlideMove(ServerPlayerEntity player, PlayerData d, World world,
            double newX, double newY, double newZ,
            double dx, double dy, double dz,
            float yaw, float pitch, boolean nearSupportOrSpecial,
            long moveGap, long tick) {
        d.elytraGlideTicks++;
        ShadowTelemetry.recordElytraMove();

        double hDist = MathUtil.horizontal(dx, dz);
        double spd3d = dist3(dx, dy, dz);
        boolean fireworkActive = d.isFireworkActive(tick);
        if (d.elytraFireworkClientTicks > 0) {
            d.elytraFireworkClientTicks--;
        }
        boolean sameServerTick = (d.lastGlideServerTick == tick);
        d.lastGlideServerTick = tick;

        // Transient server lag spikes pause physics integration without wiping
        // accumulated detection buffers/streaks (matches VehicleChecks).
        if (BastionAC.isServerLagging(tick)) {
            d.elytraVelValid = false;
            d.elytraSimValid = false;
            d.elytraCleanStepStreak = 0;
            d.elytraStallCooldownMoves = 3;
            d.elytraPrevYaw = yaw;
            d.elytraPrevPitch = pitch;
            d.elytraHadAngle = true;
            return Action.NONE;
        }

        boolean exempt = d.isFullyExempt(tick)
                || player.isCreative() || player.isSpectator()
                || player.hasVehicle() || player.isUsingRiptide()
                || tick < d.velocityGraceUntil
                || tick < d.bounceGraceUntil
                || tick < d.serverMoveGraceUntil
                || player.hasStatusEffect(StatusEffects.LEVITATION)
                || player.hasStatusEffect(StatusEffects.SLOW_FALLING)
                || nearSupportOrSpecial
                || blockCollisionNear(player, world, newX, newY, newZ);

        // First 5 ticks of glide start can diverge across ViaVersion / client-side
        // start netcode.
        // Client moves arrive once per client tick even when phase-jitter spans 2-3
        // server ticks;
        // only gaps > 3 server ticks represent a real pause/stall where physics resets.
        boolean gapPause = moveGap > 3;
        if (gapPause) {
            d.elytraStallCooldownMoves = stallCooldownForGap(moveGap);
        }
        if (exempt || gapPause || d.elytraGlideTicks < 6 || hDist > 5.0 || Math.abs(dy) > 5.0) {
            d.elytraVelValid = !exempt && !gapPause && hDist <= 5.0 && Math.abs(dy) <= 5.0;
            d.elytraSimValid = false;
            d.elytraCleanStepStreak = 0;
            if (d.elytraVelValid) {
                d.elytraLastVx = dx;
                d.elytraLastVy = dy;
                d.elytraLastVz = dz;
            }
            d.elytraPrevYaw = yaw;
            d.elytraPrevPitch = pitch;
            d.elytraHadAngle = true;
            if (exempt) {
                d.elytraHoverStreak = 0;
                d.elytraPhysicsBuffer = Math.max(0, d.elytraPhysicsBuffer - 0.5);
                d.elytraSpeedBuffer = Math.max(0, d.elytraSpeedBuffer - 0.5);
            }
            return Action.NONE;
        }

        // Scripted minigame worlds can apply custom impulses; never flag there.
        String worldNs = world.getRegistryKey().getValue().getNamespace();
        if (!worldNs.equals("minecraft")) {
            updateKinematics(d, newX, newY, newZ, dx, dy, dz, yaw, pitch, true);
            d.elytraSimValid = false;
            d.elytraCleanStepStreak = 0;
            return Action.NONE;
        }

        // TCP stall flush: packets arrive in a single server tick at 0ms spacing,
        // breaking angle/look pairing without indicating flight modification.
        long arrivedAt = d.currentArrivalMs > 0 ? d.currentArrivalMs : System.currentTimeMillis();
        if (d.netStalledNear(arrivedAt) && sameServerTick) {
            updateKinematics(d, newX, newY, newZ, dx, dy, dz, yaw, pitch, false);
            d.elytraSimValid = false;
            d.elytraCleanStepStreak = 0;
            return Action.NONE;
        }

        // Post-stall burst cooldown: absorb up to 3 buffered transition packets right
        // after a lag/freeze stall without resetting accumulated cheat buffers.
        if (d.elytraStallCooldownMoves > 0 && sameServerTick) {
            d.elytraStallCooldownMoves--;
            updateKinematics(d, newX, newY, newZ, dx, dy, dz, yaw, pitch, true);
            d.elytraSimValid = false;
            d.elytraCleanStepStreak = 0;
            return Action.NONE;
        }
        if (d.elytraStallCooldownMoves > 0) {
            d.elytraStallCooldownMoves--;
        }

        boolean wantSetback = false;
        boolean cleanTick = true;

        if (d.elytraVelValid) {
            float prevYaw = d.elytraHadAngle ? d.elytraPrevYaw : yaw;
            float prevPitch = d.elytraHadAngle ? d.elytraPrevPitch : pitch;
            double gravity = player.getAttributeValue(EntityAttributes.GRAVITY);
            if (!Double.isFinite(gravity) || gravity <= 0.0)
                gravity = 0.08;
            double prevH = MathUtil.horizontal(d.elytraLastVx, d.elytraLastVz);

            // ---------------- ElytraB: 1:1 vanilla physics simulation ----------------
            // Without fireworks, accumulate a shadow vanilla trajectory whenever the
            // step diverges (> 0.015): subtle hacks like Control/Hover alter velocity by
            // only ~0.02 per tick against a reset baseline, which compounds rapidly
            // against the un-reset vanilla trajectory while legit play stays < 0.002.
            double residual;
            double stepRes = 1.0;
            if (fireworkActive) {
                d.elytraSimValid = false;
                d.elytraCleanStepStreak = 0;
                residual = fireworkResidual(d.elytraLastVx, d.elytraLastVy, d.elytraLastVz,
                        dx, dy, dz, yaw, pitch, prevYaw, prevPitch, gravity);
            } else {
                stepRes = glideResidual(d.elytraLastVx, d.elytraLastVy, d.elytraLastVz,
                        dx, dy, dz, yaw, pitch, prevYaw, prevPitch, gravity);
                if (stepRes <= 0.004) {
                    d.elytraCleanStepStreak++;
                } else {
                    d.elytraCleanStepStreak = 0;
                }
                double baseVx = d.elytraSimValid ? d.elytraSimVx : d.elytraLastVx;
                double baseVy = d.elytraSimValid ? d.elytraSimVy : d.elytraLastVy;
                double baseVz = d.elytraSimValid ? d.elytraSimVz : d.elytraLastVz;
                residual = glideResidual(baseVx, baseVy, baseVz,
                        dx, dy, dz, yaw, pitch, prevYaw, prevPitch, gravity);
                if (residual <= 0.015 || d.elytraCleanStepStreak >= 3) {
                    d.elytraSimVx = dx;
                    d.elytraSimVy = dy;
                    d.elytraSimVz = dz;
                    d.elytraSimValid = true;
                } else {
                    double[] nextSim = calcGlidingVelocity(baseVx, baseVy, baseVz, yaw, pitch, gravity);
                    d.elytraSimVx = nextSim[0];
                    d.elytraSimVy = nextSim[1];
                    d.elytraSimVz = nextSim[2];
                    d.elytraSimValid = true;
                }
            }
            double threshold = fireworkActive ? 0.16 : 0.08;
            double trigger = fireworkActive ? 10.0 : 8.0;
            boolean stepDiverged = fireworkActive || stepRes > 0.004;

            if (residual > threshold && stepDiverged) {
                cleanTick = false;
                double bump = residual > threshold * 3.0 ? 1.5 : 1.0;
                d.elytraPhysicsBuffer += bump;
                if (d.elytraPhysicsBuffer >= trigger) {
                    d.elytraPhysicsBuffer = trigger * 0.4;
                    d.setShadowDetail(String.format(java.util.Locale.ROOT,
                            "elytraB err=%.4f thr=%.2f fw=%b h=%.3f dy=%.3f pitch=%.1f ticks=%d",
                            residual, threshold, fireworkActive, hDist, dy, pitch, d.elytraGlideTicks));
                    String msg = fireworkActive
                            ? String.format(
                                    Lang.t("физика элитр с ракетой: невязка %.2f бл/тик (h=%.2f, dy=%.2f) — ElytraB"),
                                    residual, hDist, dy)
                            : String.format(
                                    Lang.t("физика элитр без ракеты: невязка %.2f бл/тик (h=%.2f, dy=%.2f) — ElytraB"),
                                    residual, hDist, dy);
                    if (BastionAC.flag(player, d, CheckType.ELYTRA, msg))
                        wantSetback = true;
                }
            } else {
                d.elytraPhysicsBuffer = Math.max(0, d.elytraPhysicsBuffer - 0.5);
            }

            // ---------------- ElytraC: energy conservation & hard speed ceiling
            // ----------------
            if (!fireworkActive && isEnergyAnomaly(prevH, hDist, d.elytraLastVy, dy)) {
                cleanTick = false;
                d.elytraHoverStreak++;
                if (d.elytraHoverStreak >= 20) {
                    d.elytraHoverStreak = 10;
                    d.setShadowDetail(String.format(java.util.Locale.ROOT,
                            "elytraC energy streak=%d h=%.3f prevH=%.3f dy=%.3f pitch=%.1f",
                            d.elytraHoverStreak, hDist, prevH, dy, pitch));
                    if (BastionAC.flag(player, d, CheckType.ELYTRA,
                            String.format(
                                    Lang.t("полёт на элитрах без ракеты и потери энергии (h=%.2f, dy=%.2f) — ElytraC"),
                                    hDist, dy))) {
                        wantSetback = true;
                    }
                }
            } else {
                d.elytraHoverStreak = Math.max(0, d.elytraHoverStreak - 1);
            }

            // Sustained impossible speed: rocket top horizontal speed is ~1.70 bl/tick;
            // speeds above 2.6 while climbing (dy > 0) or > 4.2 sustained 3D cannot happen
            // in vanilla.
            boolean speedViolation = (dy > 0.0 && hDist > 2.6) || spd3d > 4.2;
            if (speedViolation) {
                cleanTick = false;
                d.elytraSpeedBuffer += 1.0;
                if (d.elytraSpeedBuffer >= 8.0) {
                    d.elytraSpeedBuffer = 3.0;
                    d.setShadowDetail(String.format(java.util.Locale.ROOT,
                            "elytraC speed3d=%.3f h=%.3f dy=%.3f fw=%b", spd3d, hDist, dy, fireworkActive));
                    if (BastionAC.flag(player, d, CheckType.ELYTRA,
                            String.format(Lang.t("скорость на элитрах %.2f бл/тик (h=%.2f, dy=%.2f) — ElytraC"),
                                    spd3d, hDist, dy))) {
                        wantSetback = true;
                    }
                }
            } else {
                d.elytraSpeedBuffer = Math.max(0, d.elytraSpeedBuffer - 0.5);
            }
        }

        updateKinematics(d, newX, newY, newZ, dx, dy, dz, yaw, pitch, cleanTick);

        // If mitigation is enabled in config (mitigateVl > 0), perform a safe mid-air
        // resync
        // to the last clean elytra anchor WITHOUT calling stopGliding() or ground
        // setback.
        if (wantSetback && d.elytraAnchorValid && BastionAC.config().general.setbackEnabled
                && tick - d.lastSetbackTick >= BastionAC.config().general.setbackMinIntervalTicks) {
            d.lastSetbackTick = tick;
            d.internalSetbackTeleport = true;
            try {
                player.networkHandler.requestTeleport(d.elytraAnchorX, d.elytraAnchorY, d.elytraAnchorZ, yaw, pitch);
            } finally {
                d.internalSetbackTeleport = false;
            }
            return Action.CANCEL;
        }
        return Action.NONE;
    }

    private static void updateKinematics(PlayerData d, double x, double y, double z,
            double dx, double dy, double dz,
            float yaw, float pitch, boolean clean) {
        d.elytraLastVx = dx;
        d.elytraLastVy = dy;
        d.elytraLastVz = dz;
        d.elytraVelValid = true;
        d.elytraPrevYaw = yaw;
        d.elytraPrevPitch = pitch;
        d.elytraHadAngle = true;
        if (clean) {
            d.elytraAnchorValid = true;
            d.elytraAnchorX = x;
            d.elytraAnchorY = y;
            d.elytraAnchorZ = z;
        }
    }

    /**
     * Any solid block collision touching the gliding hitbox expanded by 0.35 blocks
     * (walls/floor/ceiling).
     */
    private static boolean blockCollisionNear(ServerPlayerEntity player, World world, double x, double y, double z) {
        Box box = new Box(x - 0.65, y - 0.35, z - 0.65, x + 0.65, y + 1.05, z + 0.65);
        net.minecraft.block.ShapeContext ctx = net.minecraft.block.ShapeContext.of(player);
        for (BlockPos pos : BlockPos.iterate(
                MathHelper.floor(box.minX), MathHelper.floor(box.minY), MathHelper.floor(box.minZ),
                MathHelper.floor(box.maxX), MathHelper.floor(box.maxY), MathHelper.floor(box.maxZ))) {
            BlockState state = world.getBlockState(pos);
            if (state.isAir())
                continue;
            VoxelShape shape = state.getCollisionShape(world, pos, ctx);
            if (shape.isEmpty())
                continue;
            for (Box b : shape.getBoundingBoxes()) {
                if (b.offset(pos.getX(), pos.getY(), pos.getZ()).intersects(box))
                    return true;
            }
        }
        return false;
    }

    private ElytraChecks() {
    }
}
