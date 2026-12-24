package dev.bastionauth.core;

import dev.bastionauth.config.AuthConfig;
import net.fabricmc.fabric.impl.networking.RegistrationPayload;
import net.minecraft.util.Identifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class FingerprintPipelineTest {
    @Test void oldConfigStartsInShadowAndExplicitRolloutSurvivesReload(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.json");
        Files.writeString(file, "{\"linking\":{\"channelsDelaySeconds\":11},\"antiEvasion\":{\"confirmedMinScore\":55}}");
        var cfg = AuthConfig.loadOrCreate(file, message -> fail(message));
        assertEquals(2, cfg.version);
        assertTrue(cfg.linking.shadowV2);
        assertEquals(11, cfg.linking.channelsDelaySeconds);
        assertEquals(100, cfg.antiEvasion.confirmedMinScore);
        cfg.linking.shadowV2 = false;
        cfg.linking.auditV2 = true;
        cfg.save(file);
        var reload = AuthConfig.loadOrCreate(file, message -> fail(message));
        assertFalse(reload.linking.shadowV2);
        assertTrue(reload.linking.auditV2);
    }

    @Test void fabricPayloadsKeepOneDeclarationSetAndOverflowDisablesHash() {
        UUID id = UUID.randomUUID();
        Object socket = new Object();
        try {
            var list = List.of(Identifier.of("fabric", "sync"), Identifier.of("mod", "alpha"));
            DeviceFingerprint.noteChannelPayload(socket, new RegistrationPayload(RegistrationPayload.REGISTER, list));
            DeviceFingerprint.claimPendingChannels(socket, id);
            assertEquals(new DeviceFingerprint.ChannelSnapshot(2, "mod:alpha"), DeviceFingerprint.snapshotChannels(id));
            DeviceFingerprint.noteChannelPayload(socket, new RegistrationPayload(RegistrationPayload.UNREGISTER, list));
            assertTrue(DeviceFingerprint.activeChannelsOf(id).isEmpty());
            DeviceFingerprint.noteChannelPayload(socket, new RegistrationPayload(RegistrationPayload.REGISTER,
                    List.of(Identifier.of("mod", "beta"))));
            assertEquals("mod:alpha,mod:beta", DeviceFingerprint.snapshotChannels(id).mods());
            DeviceFingerprint.noteChannelPayload(socket, new RegistrationPayload(RegistrationPayload.REGISTER,
                    java.util.Collections.nCopies(DeviceFingerprint.MAX_PER_PACKET + 1, list.getFirst())));
            assertNull(DeviceFingerprint.snapshotChannels(id).mods());
            assertEquals(3, DeviceFingerprint.snapshotChannels(id).rawCount());
        } finally {
            DeviceFingerprint.forget(id);
            DeviceFingerprint.forgetConnection(socket);
        }
    }

    @Test void captureStaysWithSocketAndDoesNotReappearAfterDisconnect() {
        UUID uuid = UUID.randomUUID();
        Object old = new Object(), current = new Object();
        try {
            DeviceFingerprint.notePendingRegister(old, List.of("m:first"));
            DeviceFingerprint.claimPendingChannels(old, uuid);
            DeviceFingerprint.notePendingUnregister(old, List.of("m:first"));
            DeviceFingerprint.notePendingRegister(old, List.of("m:late"));
            assertEquals(Set.of("m:late"), DeviceFingerprint.activeChannelsOf(uuid));
            assertEquals(Set.of("m:first", "m:late"), DeviceFingerprint.declaredChannelsOf(uuid));
            DeviceFingerprint.forget(uuid);
            DeviceFingerprint.claimPendingChannels(current, uuid);
            DeviceFingerprint.notePendingRegister(old, List.of("m:stale"));
            assertTrue(DeviceFingerprint.declaredChannelsOf(uuid).isEmpty());
            DeviceFingerprint.noteBrandPayload(old, "fabric");
            DeviceFingerprint.noteHandshake(old, "test", 25565, 767);
            DeviceFingerprint.forgetConnection(old);
            assertNull(DeviceFingerprint.claimPendingBrand(old, uuid));
            assertNull(DeviceFingerprint.claimPreLogin(old, uuid));
            DeviceFingerprint.claimPendingChannels(old, uuid);
            assertTrue(DeviceFingerprint.declaredChannelsOf(uuid).isEmpty());
        } finally {
            DeviceFingerprint.forgetConnection(old);
            DeviceFingerprint.forgetConnection(current);
            DeviceFingerprint.forget(uuid);
        }
    }

    @Test void malformedTokensConsumeBudgetAndTruncationIsNotAnExactHash() {
        String invalid = "X!\0".repeat(DeviceFingerprint.MAX_PER_PACKET) + "mod:late";
        assertTrue(DeviceFingerprint.parseRawChannels(invalid.getBytes(StandardCharsets.US_ASCII)).isEmpty());
        String oversized = "a:valid\0" + "z".repeat(DeviceFingerprint.MAX_RAW_BYTES);
        assertTrue(DeviceFingerprint.parseRawChannels(oversized.getBytes(StandardCharsets.US_ASCII)).isEmpty());
        String boundary = "mod:ok\0".repeat(DeviceFingerprint.MAX_PER_PACKET);
        assertEquals(DeviceFingerprint.MAX_PER_PACKET,
                DeviceFingerprint.parseRawChannels(boundary.getBytes(StandardCharsets.US_ASCII)).size());
        assertTrue(DeviceFingerprint.parseRawChannels((boundary + "mod:tail").getBytes(StandardCharsets.US_ASCII)).isEmpty());
        assertNull(DeviceFingerprint.normalizeChannel("mod:"));
        var names = IntStream.range(0, 128).mapToObj(i -> "mod:" + "x".repeat(45) + i).toList();
        assertNull(DeviceFingerprint.formatChannelsStrings(names, null));
        assertEquals(Set.of("a:m"), LinkScorerV2.channels("minecraft:brand,fabric:sync,c:register,a:m"));
        UUID id = UUID.randomUUID();
        try {
            DeviceFingerprint.noteRawPlayerRegister(id, "mod:good".getBytes(StandardCharsets.US_ASCII));
            DeviceFingerprint.noteRawPlayerRegister(id, "bad token\0mod:second".getBytes(StandardCharsets.US_ASCII));
            assertNull(DeviceFingerprint.snapshotChannels(id).mods());
        } finally {
            DeviceFingerprint.forget(id);
        }
    }

    public record Protocol(int getVersion) {}
    public interface ModernApi { Protocol getPlayerProtocolVersion(UUID player); }
    public interface LegacyApi { int getPlayerVersion(UUID player); }

    @Test void bothViaApiShapesUseTheActualPlayerProtocol() throws Exception {
        UUID id = UUID.randomUUID();
        ModernApi current = uuid -> id.equals(uuid) ? new Protocol(780) : null;
        LegacyApi old = uuid -> id.equals(uuid) ? 767 : -1;
        assertEquals(780, DeviceFingerprint.viaProtocol(ModernApi.class, current, id));
        assertEquals(767, DeviceFingerprint.viaProtocol(LegacyApi.class, old, id));
        assertEquals(-1, DeviceFingerprint.viaProtocol(ModernApi.class, current, UUID.randomUUID()));
    }

    @Test void protocolFallbackPreservesOldAndFutureHandshakeNumbers() {
        UUID id = UUID.randomUUID();
        for (int protocol : new int[]{767, 769, 774, 776, 780}) {
            var handshake = new DeviceFingerprint.PreLogin("test", 25565, protocol, null, null, 0);
            assertEquals(protocol, DeviceFingerprint.clientProtocol(id, handshake));
        }
        assertNull(DeviceFingerprint.clientProtocol(id, null));
    }

    @Test void handoversUseJoinTimeNotLoginTimeAndExcludeReconnectedPlayers() {
        SessionHandovers h = new SessionHandovers();
        h.leave("a", "ia", "sa", false, 0);
        assertTrue(h.join("b", "ib", "sa", Set.of(), 9999).isEmpty());
        var swap = h.join("c", "ib", "sa", Set.of("a"), 10000).getFirst();
        assertTrue(swap.afterBan());
        assertFalse(swap.sameIp());
        assertTrue(swap.sameSubnet());
        assertTrue(h.join("a", "ia", "sa", Set.of(), 11000).isEmpty());
        assertTrue(h.join("d", "ia", "sa", Set.of(), 12000).isEmpty());
        h.leave("a", "ia", "sa", false, 20000);
        assertTrue(h.join("b", "ia", "sa", Set.of(), 200000).getFirst().sameIp());
        assertTrue(h.join("c", "ia", "sa", Set.of(), 200001).isEmpty());
    }
}
