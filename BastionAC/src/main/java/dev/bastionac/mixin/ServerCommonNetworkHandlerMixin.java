package dev.bastionac.mixin;

import dev.bastionac.BastionAC;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.c2s.common.CommonPongC2SPacket;
import net.minecraft.server.network.ServerCommonNetworkHandler;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Watches outgoing velocity/explosion/respawn packets addressed to a player:
 * the knockback they encode becomes a measured movement allowance, so
 * legitimate knockback, TNT, wind charges and fishing-rod pulls never trip
 * Speed/Fly, and live respawn packets stay synchronized with PlayerData and
 * Telemetry.
 */
@Mixin(ServerCommonNetworkHandler.class)
public abstract class ServerCommonNetworkHandlerMixin {

    /** Observe only the actual send, including replacements from other hooks. */
    @WrapOperation(method = "send(Lnet/minecraft/network/packet/Packet;Lio/netty/channel/ChannelFutureListener;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/ClientConnection;send(Lnet/minecraft/network/packet/Packet;Lio/netty/channel/ChannelFutureListener;Z)V"))
    private void bastionac$send(ClientConnection connection, Packet<?> packet,
                                io.netty.channel.ChannelFutureListener listener, boolean flush, Operation<Void> original) {
        ServerPlayerEntity target = (Object) this instanceof ServerPlayNetworkHandler handler ? handler.player : null;
        var server = BastionAC.server();
        if (target == null || server == null || !BastionAC.enabled()) {
            original.call(connection, packet, listener, flush);
            return;
        }
        // Rewrites can query entities and chunks. Never read a world from an IO worker
        // or block that worker waiting for the server to complete a send.
        boolean main = server.isOnThread();
        Packet<?> wire = main ? dev.bastionac.core.Guard.call("info shield",
                () -> dev.bastionac.core.InfoShield.rewrite(target, packet), packet) : packet;
        original.call(connection, wire, listener, flush);
        if (main) {
            dev.bastionac.core.OutgoingPackets.sent(target, wire);
        } else if (!server.isStopping() && dev.bastionac.core.OutgoingPackets.observed(wire)) {
            server.execute(() -> {
                if (BastionAC.server() == server && !target.isRemoved() && target.networkHandler == (Object) this
                        && target.networkHandler.isConnectionOpen()
                        && server.getPlayerManager().getPlayer(target.getUuid()) == target)
                    dev.bastionac.core.OutgoingPackets.sent(target, wire);
            });
        }
    }

    /**
     * Brand and channel-registration payloads during configuration (and any
     * non-overriding common handler). {@code order = 900} runs before Fabric
     * Networking API's cancellable handler ({@code order = 1000}) consumes
     * {@code minecraft:register} / {@code minecraft:unregister} / {@code c:register}.
     */
    @Inject(method = "onCustomPayload", at = @At("HEAD"), order = 900)
    private void bastionac$onCustomPayload(net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket packet,
                                           CallbackInfo ci) {
        Object conn = ((CommonNetworkHandlerAccessor) this).bastionac$connection();
        if (packet.payload() instanceof net.minecraft.network.packet.BrandCustomPayload brand) {
            dev.bastionac.core.BrandLedger.note(conn, brand.brand());
        } else {
            dev.bastionac.core.ChannelLedger.notePayload(conn, packet.payload());
        }
    }

    @Inject(method = "onPong", at = @At("HEAD"))
    private void bastionac$onPong(CommonPongC2SPacket packet, CallbackInfo ci) {
        if (!((Object) this instanceof ServerPlayNetworkHandler handler)) return;
        if (handler.player == null || !BastionAC.enabled()) return;
        // Runs on the netty thread (vanilla ignores pongs): the round trip is
        // measured where it ends, untouched by how busy the server is.
        if (dev.bastionac.telemetry.Telemetry.isOurPing(handler.player, packet.getParameter())) {
            dev.bastionac.telemetry.Telemetry.pong(handler.player, packet.getParameter());
            return;
        }
        var server = BastionAC.server();
        var data = BastionAC.data(handler.player);
        if (server == null || data == null || !data.kbAwaitPong || packet.getParameter() != data.kbPingId) return;
        // Movement is applied by PacketApplyBatcher, not the general task queue.
        // Vanilla ignores pongs, so explicitly enqueue this one in the same FIFO.
        if (!server.isOnThread()) data.arrivals.stamp(packet, System.currentTimeMillis());
        net.minecraft.network.NetworkThreadUtils.forceMainThread(packet, handler, server.getPacketApplyBatcher());
        if (handler.player.networkHandler == handler && !handler.player.isRemoved())
            dev.bastionac.core.KnockbackVerifier.onPong(handler.player, data, packet.getParameter(),
                    data.arrivals.arrivalOf(packet, System.currentTimeMillis()));
    }

    /**
     * Keep-alive answered (netty thread). Vanilla folds each round trip into
     * a smoothed latency; the raw one goes to the telemetry, where it is
     * compared with our own pings — a client that answers pings at once but
     * holds keep-alives back is faking its latency.
     */
    @Inject(method = "onKeepAlive", at = @At("HEAD"))
    private void bastionac$onKeepAlive(net.minecraft.network.packet.c2s.common.KeepAliveC2SPacket packet, CallbackInfo ci) {
        if (!((Object) this instanceof ServerPlayNetworkHandler handler)) return;
        if (handler.player == null || !BastionAC.enabled()) return;
        CommonNetworkHandlerAccessor acc = (CommonNetworkHandlerAccessor) this;
        if (!acc.bastionac$waitingForKeepAlive() || packet.getId() != acc.bastionac$keepAliveId()) return;
        long rtt = net.minecraft.util.Util.getMeasuringTimeMs() - acc.bastionac$lastKeepAliveTime();
        dev.bastionac.telemetry.Telemetry.keepAlive(handler.player, (int) Math.max(0, Math.min(60_000, rtt)));
    }
}
