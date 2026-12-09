package dev.bastionclaims.mixin;

import dev.bastionclaims.core.ProtectionService;
import net.minecraft.entity.SpawnGroup;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.SpawnHelper;
import net.minecraft.world.biome.SpawnSettings;
import net.minecraft.world.gen.StructureAccessor;
import net.minecraft.world.gen.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Denies natural hostile mob spawns inside claims that have {@code denyHostileSpawns} enabled.
 */
@Mixin(SpawnHelper.class)
public abstract class HostileSpawnMixin {

    @Inject(method = "canSpawn", at = @At("HEAD"), cancellable = true)
    private static void bastionclaims$denyHostileSpawn(ServerWorld world, SpawnGroup group,
                                                       StructureAccessor structureAccessor,
                                                       ChunkGenerator chunkGenerator,
                                                       SpawnSettings.SpawnEntry spawnEntry,
                                                       BlockPos.Mutable pos, double squaredDistance,
                                                       CallbackInfoReturnable<Boolean> cir) {
        if (group == SpawnGroup.MONSTER && ProtectionService.hostileSpawnBlockedAt(world, pos)) {
            cir.setReturnValue(false);
        }
    }
}
