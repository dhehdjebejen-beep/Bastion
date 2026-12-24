package dev.bastionclaims.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.bastionclaims.core.ProtectionService;
import net.minecraft.block.BlockState;
import net.minecraft.enchantment.EnchantmentEffectContext;
import net.minecraft.enchantment.effect.entity.ReplaceDiskEnchantmentEffect;
import net.minecraft.entity.Entity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Frost Walker (a "replace disk" enchantment effect) freezes water into a
 * path; inside someone's claim it only does so for those who may build there
 * — a moat is part of a base.
 */
@Mixin(ReplaceDiskEnchantmentEffect.class)
public abstract class FrostWalkerMixin {

    @Unique
    private static final ThreadLocal<Entity> bastionclaims$user = new ThreadLocal<>();

    @WrapMethod(method = "apply")
    private void bastionclaims$withUser(ServerWorld world, int level, EnchantmentEffectContext context, Entity user,
                                        Vec3d pos, Operation<Void> original) {
        Entity previous = bastionclaims$user.get();
        try {
            bastionclaims$user.set(user);
            original.call(world, level, context, user, pos);
        } finally {
            bastionclaims$user.remove();
            if (previous != null) bastionclaims$user.set(previous);
        }
    }

    @WrapOperation(method = "apply", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/world/ServerWorld;setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;)Z"))
    private boolean bastionclaims$guard(ServerWorld world, BlockPos pos, BlockState state, Operation<Boolean> original) {
        if (ProtectionService.actorBlockedAt(world, pos, bastionclaims$user.get())) return false;
        return original.call(world, pos, state);
    }
}
