package dev.bastionac.core;

import dev.bastionac.BastionAC;
import dev.bastionac.telemetry.Telemetry;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.BundleS2CPacket;
import net.minecraft.network.packet.s2c.play.EntitiesDestroyS2CPacket;
import net.minecraft.network.packet.s2c.play.EntitySpawnS2CPacket;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ExplosionS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerRespawnS2CPacket;
import net.minecraft.util.math.Vec3d;

/**
 * Walks outgoing S2C packets (unpacking {@link BundleS2CPacket} recursively)
 * so realtime anti-cheat state (velocity/explosion allowances, knockback
 * verification and live respawn packets) stays synchronized whether a packet
 * leaves directly via {@code send(packet, listener)}, {@code sendPacket} or
 * inside a bundle.
 */
public final class OutgoingPackets {

    public static final int MAX_BUNDLE_DEPTH = 8;

    public interface Sink {
        void onVelocity(Vec3d velocity);
        void onExplosionKnockback(Vec3d velocity);
        void onExplosion();
        void onRespawn(PlayerRespawnS2CPacket packet);
    }

    private OutgoingPackets() {}

    /** No world or player state here: workers only have to queue relevant play packets. */
    public static boolean observed(Packet<?> packet) {
        return packet instanceof BundleS2CPacket || packet instanceof EntityVelocityUpdateS2CPacket
                || packet instanceof ExplosionS2CPacket || packet instanceof PlayerRespawnS2CPacket
                || packet instanceof EntitySpawnS2CPacket || packet instanceof EntitiesDestroyS2CPacket
                || dev.bastionac.replay.ReplayManager.changesOverlay(packet);
    }

    /** Server thread, after the actual send. A bundled impulse needs a single trailing ping. */
    public static void sent(ServerPlayerEntity target, Packet<?> packet) {
        if (target == null || !observed(packet)) return;
        Guard.run("entity tracking", () -> EntityKnowledge.onSent(target.getUuid(), packet));
        Guard.run("replay update", () -> dev.bastionac.replay.ReplayManager.outgoing(target, packet));
        if (!(packet instanceof BundleS2CPacket || packet instanceof EntityVelocityUpdateS2CPacket
                || packet instanceof ExplosionS2CPacket || packet instanceof PlayerRespawnS2CPacket)) return;
        Guard.run("outgoing packet", () -> {
            visit(packet, target.getId(), new Sink() {
                public void onVelocity(Vec3d velocity) {
                    BastionAC.grantVelocity(target, velocity);
                    Telemetry.velocity(target, velocity, false);
                }
                public void onExplosionKnockback(Vec3d velocity) {
                    BastionAC.grantVelocity(target, velocity);
                    Telemetry.velocity(target, velocity, true);
                }
                public void onExplosion() { BastionAC.noteExplosion(target); }
                public void onRespawn(PlayerRespawnS2CPacket respawn) { BastionAC.onOutgoingRespawn(target, respawn); }
            });
            BastionAC.afterPacketSent(target);
        });
    }

    public static void visit(Packet<?> packet, int recipientId, Sink sink) {
        visit(packet, recipientId, sink, 0);
    }

    private static void visit(Packet<?> packet, int recipientId, Sink sink, int depth) {
        if (packet == null || depth > MAX_BUNDLE_DEPTH) return;
        if (packet instanceof BundleS2CPacket bundle) {
            for (Packet<?> child : bundle.getPackets()) {
                visit(child, recipientId, sink, depth + 1);
            }
        } else if (packet instanceof EntityVelocityUpdateS2CPacket velocity) {
            if (velocity.getEntityId() == recipientId) {
                sink.onVelocity(velocity.getVelocity());
            }
        } else if (packet instanceof ExplosionS2CPacket explosion) {
            explosion.playerKnockback().ifPresent(sink::onExplosionKnockback);
            sink.onExplosion();
        } else if (packet instanceof PlayerRespawnS2CPacket respawn) {
            sink.onRespawn(respawn);
        }
    }

    /** Whether this packet or any child inside a bundle delivers velocity/explosion to {@code recipientId}. */
    public static boolean containsVelocityOrExplosion(Packet<?> packet, int recipientId) {
        return containsVelocityOrExplosion(packet, recipientId, 0);
    }

    private static boolean containsVelocityOrExplosion(Packet<?> packet, int recipientId, int depth) {
        if (packet == null || depth > MAX_BUNDLE_DEPTH) return false;
        if (packet instanceof BundleS2CPacket bundle) {
            for (Packet<?> child : bundle.getPackets()) {
                if (containsVelocityOrExplosion(child, recipientId, depth + 1)) return true;
            }
            return false;
        }
        if (packet instanceof EntityVelocityUpdateS2CPacket velocity) {
            return velocity.getEntityId() == recipientId;
        }
        return packet instanceof ExplosionS2CPacket;
    }
}
