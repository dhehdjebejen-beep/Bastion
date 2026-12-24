package dev.bastionac.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.bastionac.core.OreShield;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.network.packet.s2c.play.ChunkData;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;

/**
 * The chunk packet is written from a disguised copy of the sections (3.6,
 * {@link OreShield}). Size and bytes are both taken from that copy: the
 * buffer is allocated to the measured size and vanilla throws if they differ.
 * Block entities whose block goes out disguised are left out.
 */
@Mixin(ChunkData.class)
public abstract class ChunkDataShieldMixin {

    @WrapOperation(method = "getSectionsPacketSize", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/chunk/WorldChunk;getSectionArray()[Lnet/minecraft/world/chunk/ChunkSection;"))
    private static ChunkSection[] bastionac$sizeSections(WorldChunk chunk, Operation<ChunkSection[]> original) {
        return dev.bastionac.core.Guard.call("ore shield", () -> OreShield.sectionsForSize(chunk), original.call(chunk));
    }

    @WrapOperation(method = "writeSections", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/chunk/WorldChunk;getSectionArray()[Lnet/minecraft/world/chunk/ChunkSection;"))
    private static ChunkSection[] bastionac$writeSections(WorldChunk chunk, Operation<ChunkSection[]> original) {
        return dev.bastionac.core.Guard.call("ore shield", () -> OreShield.sectionsForWrite(chunk), original.call(chunk));
    }

    @WrapOperation(method = "<init>(Lnet/minecraft/world/chunk/WorldChunk;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/chunk/WorldChunk;getBlockEntities()Ljava/util/Map;"))
    private Map<BlockPos, BlockEntity> bastionac$blockEntities(WorldChunk chunk, Operation<Map<BlockPos, BlockEntity>> call) {
        Map<BlockPos, BlockEntity> original = call.call(chunk);
        return dev.bastionac.core.Guard.call("ore shield", () -> OreShield.blockEntities(chunk, original), original);
    }
}
