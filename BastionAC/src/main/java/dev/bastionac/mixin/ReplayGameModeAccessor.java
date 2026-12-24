package dev.bastionac.mixin;

import net.minecraft.server.network.ServerPlayerInteractionManager;
import net.minecraft.world.GameMode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Set both saved modes and abilities without broadcasting a game mode change to other clients. */
@Mixin(ServerPlayerInteractionManager.class)
public interface ReplayGameModeAccessor {
    @Invoker("setGameMode")
    void bastionac$setReplayMode(GameMode mode, GameMode previous);
}
