package dev.bastionauth.mixin;

import dev.bastionauth.core.DeviceFingerprint;
import dev.bastionauth.BastionAuth;
import net.minecraft.network.DisconnectionInfo;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.network.packet.BrandCustomPayload;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket;
import net.minecraft.server.network.ServerCommonNetworkHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brand and plugin-channel capture for the device fingerprint. Vanilla 1.21.11
 * reads {@code minecraft:brand} and throws it away, and Fabric Networking API
 * consumes {@code minecraft:register}/{@code minecraft:unregister}/{@code c:register}
 * at default order (1000). Injecting at {@code order = 900} ensures we capture
 * configuration-phase payloads before cancellation and park them keyed by the
 * underlying {@code ClientConnection}, which survives the configuration-to-play
 * handler transition and isolates simultaneous joins.
 */
@Mixin(ServerCommonNetworkHandler.class)
public abstract class BrandCaptureMixin {

    @Inject(method = "disconnect(Lnet/minecraft/network/DisconnectionInfo;)V", at = @At("HEAD"))
    private void bastionauth$serverDisconnect(DisconnectionInfo info, CallbackInfo ci) {
        var manager = BastionAuth.manager();
        if (manager != null && (Object) this instanceof ServerPlayNetworkHandler play) {
            manager.noteServerDisconnect(play.player);
        }
    }

    @Inject(method = "onCustomPayload", at = @At("HEAD"), order = 900)
    private void bastionauth$captureBrand(CustomPayloadC2SPacket packet, CallbackInfo ci) {
        if (packet == null) return;
        CustomPayload payload = packet.payload();
        if (payload == null) return;
        Object conn = ((ServerCommonNetworkHandlerAccessor) this).bastionauth$connection();
        if (payload instanceof BrandCustomPayload brand) {
            DeviceFingerprint.noteBrandPayload(conn, brand.brand());
        } else {
            DeviceFingerprint.noteChannelPayload(conn, payload);
        }
    }
}
