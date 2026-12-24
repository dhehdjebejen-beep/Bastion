package dev.bastionclaims.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.bastionclaims.core.ProtectionService;
import net.minecraft.block.BlockState;
import net.minecraft.fluid.LavaFluid;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Lava lights the air next to flammable blocks a few blocks around it on its
 * random tick. A natural lava pool on spawn kept setting the grass around it
 * alight: nothing burnt, but fire appeared and slowly crept. Inside a claim
 * that does not allow fire the lava simply sets none; elsewhere it is vanilla.
 */
@Mixin(LavaFluid.class)
public abstract class LavaFireMixin {

    @WrapOperation(method = "onRandomTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/world/ServerWorld;setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;)Z"))
    private boolean bastionclaims$noLavaFireInClaims(ServerWorld world, BlockPos pos, BlockState state,
                                                     Operation<Boolean> original) {
        String dim = world.getRegistryKey().getValue().toString();
        if (ProtectionService.fireSpreadBlocked(dim, pos.getX(), pos.getY(), pos.getZ())) return false;
        return original.call(world, pos, state);
    }
}
