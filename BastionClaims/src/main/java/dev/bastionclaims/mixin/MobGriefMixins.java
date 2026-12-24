package dev.bastionclaims.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.bastionclaims.core.ProtectionService;
import net.minecraft.block.BlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Mobs that change blocks without exploding. Each of them consults the
 * global {@code mobGriefing} rule, which knows nothing about claims, so each
 * gets its own guard on the exact call that changes the world. All follow the
 * claim's mob-grief flag ({@code /claim flag mobs}).
 */
public final class MobGriefMixins {

    private MobGriefMixins() {}

    /** An enderman lifting a block out of a claim (blocks removal and prevents carried-block dupe). */
    @Mixin(targets = "net.minecraft.entity.mob.EndermanEntity$PickUpBlockGoal")
    public abstract static class EndermanPickUp {
        @Unique
        private boolean bastionclaims$pickupBlocked;

        @WrapOperation(method = "tick", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/world/World;removeBlock(Lnet/minecraft/util/math/BlockPos;Z)Z"))
        private boolean bastionclaims$guardRemove(World world, BlockPos pos, boolean move, Operation<Boolean> original) {
            if (ProtectionService.endermanGriefBlockedAt(world, pos)) {
                bastionclaims$pickupBlocked = true;
                return false;
            }
            bastionclaims$pickupBlocked = false;
            return original.call(world, pos, move);
        }

        @WrapOperation(method = "tick", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/entity/mob/EndermanEntity;setCarriedBlock(Lnet/minecraft/block/BlockState;)V"))
        private void bastionclaims$guardCarry(EndermanEntity enderman, BlockState state, Operation<Void> original) {
            if (bastionclaims$pickupBlocked) {
                bastionclaims$pickupBlocked = false;
                return;
            }
            original.call(enderman, state);
        }
    }

    /** An enderman dropping its block into a claim. */
    @Mixin(targets = "net.minecraft.entity.mob.EndermanEntity$PlaceBlockGoal")
    public abstract static class EndermanPlace {
        @Inject(method = "canPlaceOn", at = @At("HEAD"), cancellable = true)
        private void bastionclaims$guardPlace(World world, BlockPos posAbove, BlockState carriedState,
                                              BlockState stateAbove, BlockState state, BlockPos pos,
                                              CallbackInfoReturnable<Boolean> cir) {
            if (ProtectionService.endermanGriefBlockedAt(world, posAbove)) {
                cir.setReturnValue(false);
            }
        }
    }

    /** The wither tearing through blocks after it is hit (not its skulls — those are explosions). */
    @Mixin(net.minecraft.entity.boss.WitherEntity.class)
    public abstract static class Wither {
        @WrapOperation(method = "mobTick", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/server/world/ServerWorld;breakBlock(Lnet/minecraft/util/math/BlockPos;ZLnet/minecraft/entity/Entity;)Z"))
        private boolean bastionclaims$guard(ServerWorld world, BlockPos pos, boolean drop, Entity breaker, Operation<Boolean> original) {
            if (ProtectionService.mobGriefBlockedAt(world, pos)) return false;
            return original.call(world, pos, drop, breaker);
        }
    }

    /** A ravager trampling through leaves and crops. */
    @Mixin(net.minecraft.entity.mob.RavagerEntity.class)
    public abstract static class Ravager {
        @WrapOperation(method = "tickMovement", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/server/world/ServerWorld;breakBlock(Lnet/minecraft/util/math/BlockPos;ZLnet/minecraft/entity/Entity;)Z"))
        private boolean bastionclaims$guard(ServerWorld world, BlockPos pos, boolean drop, Entity breaker, Operation<Boolean> original) {
            if (ProtectionService.mobGriefBlockedAt(world, pos)) return false;
            return original.call(world, pos, drop, breaker);
        }
    }

    /** The ender dragon eating through whatever it flies into. */
    @Mixin(net.minecraft.entity.boss.dragon.EnderDragonEntity.class)
    public abstract static class Dragon {
        @WrapOperation(method = "destroyBlocks", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/server/world/ServerWorld;removeBlock(Lnet/minecraft/util/math/BlockPos;Z)Z"))
        private boolean bastionclaims$guard(ServerWorld world, BlockPos pos, boolean move, Operation<Boolean> original) {
            if (ProtectionService.mobGriefBlockedAt(world, pos)) return false;
            return original.call(world, pos, move);
        }
    }

    /** A zombie (or vindicator) breaking down a door. */
    @Mixin(net.minecraft.entity.ai.goal.BreakDoorGoal.class)
    public abstract static class BreakDoor {
        @WrapOperation(method = "tick", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/world/World;removeBlock(Lnet/minecraft/util/math/BlockPos;Z)Z"))
        private boolean bastionclaims$guard(World world, BlockPos pos, boolean move, Operation<Boolean> original) {
            if (ProtectionService.mobGriefBlockedAt(world, pos)) return false;
            return original.call(world, pos, move);
        }
    }

    /** A zombie stamping out turtle eggs. */
    @Mixin(net.minecraft.entity.ai.goal.StepAndDestroyBlockGoal.class)
    public abstract static class StepAndDestroy {
        @WrapOperation(method = "tick", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/world/World;removeBlock(Lnet/minecraft/util/math/BlockPos;Z)Z"))
        private boolean bastionclaims$guard(World world, BlockPos pos, boolean move, Operation<Boolean> original) {
            if (ProtectionService.mobGriefBlockedAt(world, pos)) return false;
            return original.call(world, pos, move);
        }
    }
}
