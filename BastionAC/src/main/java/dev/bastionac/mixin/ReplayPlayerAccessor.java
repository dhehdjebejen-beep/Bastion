package dev.bastionac.mixin;

import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Vanilla changes this travel origin even when a dimension change is only for the camera. */
@Mixin(ServerPlayerEntity.class)
public interface ReplayPlayerAccessor {
    @Accessor("enteredNetherPos") Vec3d bastionac$getNetherOrigin();
    @Accessor("enteredNetherPos") void bastionac$setNetherOrigin(Vec3d pos);
}
