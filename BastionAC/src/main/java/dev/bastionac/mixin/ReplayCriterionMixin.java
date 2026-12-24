package dev.bastionac.mixin;

import dev.bastionac.replay.ReplayManager;
import net.minecraft.advancement.criterion.AbstractCriterion;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Predicate;

/** Camera travel must not award exploration progress or announce it in chat. */
@Mixin(AbstractCriterion.class)
public abstract class ReplayCriterionMixin {
    @Inject(method = "trigger", at = @At("HEAD"), cancellable = true)
    private void bastionac$skipReplayCriteria(ServerPlayerEntity player, Predicate<?> condition, CallbackInfo ci) {
        if (ReplayManager.watching(player)) ci.cancel();
    }
}
