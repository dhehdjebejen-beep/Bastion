package dev.bastionac.mixin;

import dev.bastionac.checks.ElytraChecks;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.projectile.FireworkRocketEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Server-authoritative firework boost tracker for {@link ElytraChecks} and
 * session telemetry. Uses {@code @Inject} only (never {@code @Redirect}).
 */
@Mixin(FireworkRocketEntity.class)
public abstract class FireworkRocketEntityMixin {

    @Shadow
    private LivingEntity shooter;

    @Shadow
    private int life;

    @Shadow
    private int lifeTime;

    @Inject(method = "<init>(Lnet/minecraft/world/World;Lnet/minecraft/item/ItemStack;Lnet/minecraft/entity/LivingEntity;)V",
            at = @At("TAIL"))
    private void bastionac$onBoostRocketInit(World world, ItemStack stack, LivingEntity shooter, CallbackInfo ci) {
        if (!world.isClient() && shooter instanceof ServerPlayerEntity sp) {
            ElytraChecks.onFireworkStart(sp, this.lifeTime);
        }
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void bastionac$onBoostRocketTick(CallbackInfo ci) {
        if (this.shooter instanceof ServerPlayerEntity sp && !sp.getEntityWorld().isClient() && sp.isGliding()) {
            ElytraChecks.onFireworkTick(sp, Math.max(0, this.lifeTime - this.life));
        }
    }
}
