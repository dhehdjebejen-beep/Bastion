package dev.bastionauth.mixin;

import dev.bastionauth.BastionAuth;
import dev.bastionauth.core.AuthManager;
import dev.bastionauth.core.DeviceFingerprint;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.packet.c2s.handshake.ConnectionIntent;
import net.minecraft.network.packet.c2s.handshake.HandshakeC2SPacket;
import net.minecraft.server.network.ServerHandshakeNetworkHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures the exact server address string the client connected with
 * ({@code play.example.com} vs {@code 1.2.3.4:25565} vs a trailing dot),
 * its protocol version, and whether the client pinged the server list first.
 */
@Mixin(ServerHandshakeNetworkHandler.class)
public abstract class HandshakeCaptureMixin {
    @Shadow @Final private ClientConnection connection;

    @Inject(method = "onHandshake", at = @At("HEAD"))
    private void bastionauth$captureHandshake(HandshakeC2SPacket packet, CallbackInfo ci) {
        if (packet.intendedState() == ConnectionIntent.STATUS) {
            AuthManager m = BastionAuth.manager();
            if (m != null) m.noteStatusPing(this.connection.getAddress());
            return;
        }
        DeviceFingerprint.noteHandshake(this.connection, packet.address(), packet.port(), packet.protocolVersion());
    }
}
