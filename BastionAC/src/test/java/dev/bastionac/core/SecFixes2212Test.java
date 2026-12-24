package dev.bastionac.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.network.packet.s2c.play.BundleS2CPacket;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerRespawnS2CPacket;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests covering the BastionAC security & correctness fixes:
 * - Fix 2: ChannelLedger raw minecraft:register/unregister & c:register capture + DoS bounds + merge
 * - Fix 3: OutgoingPackets BundleS2CPacket unpacking for velocity/respawn
 * - Fix 4: PlayerData.applyRespawnReset deduplication on same-tick raw respawn + AFTER_RESPAWN
 * - Fix 5: ReconTracker same-world candidate guard
 * - Fix 7: OreShield.DeltaCopy + encodeDelta non-mutating copy-on-write over shared section state arrays
 */
class SecFixes2212Test {

    /** Simulates Fabric's RegistrationPayload / CommonRegisterPayload shape (record with channels()). */
    private record FakeChannelsPayload(CustomPayload.Id<FakeChannelsPayload> id, List<Identifier> channels)
            implements CustomPayload {
        @Override
        public Id<? extends CustomPayload> getId() {
            return id;
        }
    }

    // ------------------------------------------------------------------ Fix 2

    @Test
    void channelLedgerCapturesRegisterUnregisterAndMergesWithSendable() {
        Object conn = new Object();
        var regId = new CustomPayload.Id<FakeChannelsPayload>(Identifier.of("minecraft:register"));
        var unregId = new CustomPayload.Id<FakeChannelsPayload>(Identifier.of("minecraft:unregister"));
        var commonRegId = new CustomPayload.Id<FakeChannelsPayload>(Identifier.of("c:register"));

        // Configuration-phase register
        ChannelLedger.notePayload(conn, new FakeChannelsPayload(regId, List.of(
                Identifier.of("wurst:radar"),
                Identifier.of("minecraft:brand")
        )));
        // Common c:register
        ChannelLedger.notePayload(conn, new FakeChannelsPayload(commonRegId, List.of(
                Identifier.of("meteor:sync")
        )));
        // Client tries to hide wurst:radar via minecraft:unregister before tick 140
        ChannelLedger.notePayload(conn, new FakeChannelsPayload(unregId, List.of(
                Identifier.of("wurst:radar")
        )));

        assertFalse(ChannelLedger.active(conn).contains("wurst:radar"), "active set drops unregistered channel");
        assertTrue(ChannelLedger.declared(conn).contains("wurst:radar"), "declared set retains unregistered channel");
        assertTrue(ChannelLedger.declared(conn).contains("meteor:sync"));

        // Merge with Play getSendable() for ClientChecks (strip minecraft:) and Telemetry (keep all)
        List<Identifier> sendable = List.of(Identifier.of("fabric:registry/sync"), Identifier.of("minecraft:debug"));
        Set<String> forBrandCheck = ChannelLedger.merged(conn, sendable, true);
        assertEquals(Set.of("fabric:registry/sync", "meteor:sync", "wurst:radar"), forBrandCheck);

        Set<String> forTelemetry = ChannelLedger.merged(conn, sendable, false);
        assertTrue(forTelemetry.contains("minecraft:brand"));
        assertTrue(forTelemetry.contains("minecraft:debug"));
        assertTrue(forTelemetry.contains("wurst:radar"));
        assertTrue(forTelemetry.contains("fabric:registry/sync"));
    }

    @Test
    void channelLedgerParsesRawBytesAndEnforcesDosBounds() {
        byte[] raw = "journeymap:perm\0voicechat:secret\0INVALID CAPS!\0".getBytes(StandardCharsets.US_ASCII);
        List<String> parsed = ChannelLedger.parseRawChannels(raw);
        assertEquals(List.of("journeymap:perm", "voicechat:secret"), parsed);

        // Overlong channel (> MAX_CHANNEL_LEN) must be dropped
        String tooLong = "mod:" + "a".repeat(ChannelLedger.MAX_CHANNEL_LEN);
        assertNull(ChannelLedger.normalizeChannel(tooLong));

        // Per-connection cap (MAX_CHANNELS) and per-packet cap (MAX_PER_PACKET)
        Object conn = new Object();
        List<String> flood = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            flood.add("spam:ch_" + i);
        }
        ChannelLedger.noteRegister(conn, flood);
        assertEquals(ChannelLedger.MAX_PER_PACKET, ChannelLedger.declared(conn).size());

        // Second packet cannot push past MAX_CHANNELS
        List<String> flood2 = new ArrayList<>();
        for (int i = 600; i < 900; i++) {
            flood2.add("spam:ch_" + i);
        }
        ChannelLedger.noteRegister(conn, flood2);
        assertEquals(ChannelLedger.MAX_CHANNELS, ChannelLedger.declared(conn).size());

        // Oversized raw byte array (> MAX_RAW_BYTES) is bounded cleanly
        byte[] huge = new byte[ChannelLedger.MAX_RAW_BYTES * 2];
        Arrays.fill(huge, (byte) 'a');
        assertTrue(ChannelLedger.parseRawChannels(huge).isEmpty());
    }

    // ------------------------------------------------------------------ Fix 3

    @Test
    void outgoingPacketsUnpacksDirectAndBundledVelocityAndRespawn() {
        Vec3d ownVel = new Vec3d(0.4, 0.35, -0.2);
        var ownPacket = new EntityVelocityUpdateS2CPacket(42, ownVel);
        var otherPacket = new EntityVelocityUpdateS2CPacket(99, new Vec3d(2.0, 1.0, 0.0));
        var respawn = new PlayerRespawnS2CPacket(null, (byte) 3);

        var inner = new BundleS2CPacket(List.of(otherPacket, ownPacket));
        var outer = new BundleS2CPacket(List.of(inner, respawn));

        List<Vec3d> velocities = new ArrayList<>();
        List<PlayerRespawnS2CPacket> respawns = new ArrayList<>();
        OutgoingPackets.visit(outer, 42, new OutgoingPackets.Sink() {
            @Override public void onVelocity(Vec3d v) { velocities.add(v); }
            @Override public void onExplosionKnockback(Vec3d v) { velocities.add(v); }
            @Override public void onExplosion() {}
            @Override public void onRespawn(PlayerRespawnS2CPacket p) { respawns.add(p); }
        });

        assertEquals(List.of(ownVel), velocities);
        assertEquals(1, respawns.size());
        assertTrue(OutgoingPackets.containsVelocityOrExplosion(outer, 42));
        assertFalse(OutgoingPackets.containsVelocityOrExplosion(outer, 7));
        assertFalse(OutgoingPackets.containsVelocityOrExplosion(otherPacket, 42));
    }

    // ------------------------------------------------------------------ Fix 4

    @Test
    void applyRespawnResetDeduplicatesSameTickAndRespectsAwaitsConfirm() {
        PlayerData d = new PlayerData(UUID.randomUUID(), "steve");
        d.teleportPending = true;

        // First live respawn packet on tick 1000 while a teleport confirm is pending
        assertTrue(d.applyRespawnReset(1000L, 120L, true, 10.0, 64.0, 20.0));
        assertEquals(1120L, d.respawnGraceUntil);
        assertTrue(d.teleportPending, "must keep teleportPending when vanilla still awaits teleport confirm");
        assertTrue(d.isFullyExempt(1050L));

        // Second call on the exact same tick (e.g. AFTER_RESPAWN following a raw packet) must dedup
        assertFalse(d.applyRespawnReset(1000L, 120L, false, 15.0, 70.0, 25.0));
        assertFalse(d.teleportPending);
        assertEquals(15.0, d.lastX, 1e-9);
        assertEquals(70.0, d.lastY, 1e-9);
        assertEquals(25.0, d.lastZ, 1e-9);

        // Later respawn on tick 1200 fires fresh
        assertTrue(d.applyRespawnReset(1200L, 120L, false, 0.0, 64.0, 0.0));
        assertEquals(1320L, d.respawnGraceUntil);
    }

    // ------------------------------------------------------------------ Fix 5

    @Test
    void reconTrackerRejectsTargetsInDifferentWorlds() {
        Object viewer = new Object();
        Object other = new Object();
        Object overworld = new Object();
        Object nether = new Object();

        assertTrue(ReconTracker.isCandidateTarget(viewer, overworld, other, overworld, false));
        assertFalse(ReconTracker.isCandidateTarget(viewer, overworld, other, nether, false),
                "player in another dimension at the same coordinates must not be tracked");
        assertFalse(ReconTracker.isCandidateTarget(viewer, overworld, viewer, overworld, false));
        assertFalse(ReconTracker.isCandidateTarget(viewer, overworld, other, overworld, true));
        assertFalse(ReconTracker.isCandidateTarget(viewer, null, other, overworld, false));
        assertFalse(ReconTracker.isCandidateTarget(viewer, overworld, null, overworld, false));
    }

    // ------------------------------------------------------------------ Fix 7

    @Test
    void oreShieldDeltaCopyNeverMutatesSharedStatesArrayAndEncodesVanillaWireFormat() {
        ChunkSectionPos sp = ChunkSectionPos.from(2, -1, -3);
        BlockPos p0 = new BlockPos(33, -15, -47);
        BlockPos p1 = new BlockPos(34, -14, -46);
        BlockPos p2 = new BlockPos(35, -13, -45);
        short[] positions = new short[] {
                ChunkSectionPos.packLocal(p0),
                ChunkSectionPos.packLocal(p1),
                ChunkSectionPos.packLocal(p2)
        };
        String[] shared = new String[] { "diamond_ore", "chest", "stone" };
        String[] snapshot = shared.clone();

        // No-op rewriter allocates nothing
        assertNull(OreShield.DeltaCopy.rewrite(sp, positions, shared, (pos, st) -> st));
        assertArrayEquals(snapshot, shared);

        // Player A sees both buried ore and far chest disguised
        String[] forPlayerA = OreShield.DeltaCopy.rewrite(sp, positions, shared, (pos, st) ->
                "diamond_ore".equals(st) || "chest".equals(st) ? "stone" : st);
        assertNotNull(forPlayerA);
        assertNotSame(shared, forPlayerA);
        assertArrayEquals(new String[] { "stone", "stone", "stone" }, forPlayerA);
        assertArrayEquals(snapshot, shared, "shared states[] must remain unmutated");

        // Player B stands next to the chest, so only buried ore is disguised
        String[] forPlayerB = OreShield.DeltaCopy.rewrite(sp, positions, shared, (pos, st) ->
                "diamond_ore".equals(st) ? "stone" : st);
        assertNotNull(forPlayerB);
        assertNotSame(shared, forPlayerB);
        assertArrayEquals(new String[] { "stone", "chest", "stone" }, forPlayerB);
        assertArrayEquals(snapshot, shared, "shared states[] must remain unmutated across multiple recipients");

        // Verify vanilla ChunkDeltaUpdateS2CPacket wire encoding matches (rawId << 12) | localPos
        ByteBuf raw = Unpooled.buffer();
        try {
            PacketByteBuf buf = new PacketByteBuf(raw);
            OreShield.DeltaCopy.encodeDelta(buf, sp, positions, forPlayerB, s -> switch (s) {
                case "stone" -> 1;
                case "chest" -> 2714;
                default -> 999;
            });
            ChunkSectionPos decodedSp = ChunkSectionPos.PACKET_CODEC.decode(buf);
            assertEquals(sp, decodedSp);
            assertEquals(3, buf.readVarInt());

            long e0 = buf.readVarLong();
            assertEquals(1, (int) (e0 >>> 12));
            assertEquals(positions[0], (short) (e0 & 0xFFFL));
            assertEquals(p0, decodedSp.unpackBlockPos((short) (e0 & 0xFFFL)));

            long e1 = buf.readVarLong();
            assertEquals(2714, (int) (e1 >>> 12));
            assertEquals(positions[1], (short) (e1 & 0xFFFL));
            assertEquals(p1, decodedSp.unpackBlockPos((short) (e1 & 0xFFFL)));

            long e2 = buf.readVarLong();
            assertEquals(1, (int) (e2 >>> 12));
            assertEquals(positions[2], (short) (e2 & 0xFFFL));
            assertEquals(p2, decodedSp.unpackBlockPos((short) (e2 & 0xFFFL)));
        } finally {
            raw.release();
        }
    }
}
