package dev.bastionclaims.core;

import dev.bastionclaims.BastionClaims;
import dev.bastionclaims.config.ClaimConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerExpansionsTest {

    @AfterEach
    void cleanup() {
        PlayerExpansions.detach();
    }

    @Test
    void grantPersistsAcrossReloadAndCreatesBackup(@TempDir(cleanup = CleanupMode.NEVER) Path dir) {
        PlayerExpansions.init(dir);
        UUID id = UUID.randomUUID();

        assertEquals(0L, PlayerExpansions.bonusBlocks(id));
        assertEquals(0, PlayerExpansions.packsOf(id));

        PlayerExpansions.grant(id, "PlayerOne", 100_000L, 1_200_000L);
        PlayerExpansions.grant(id, "PlayerOne", 100_000L, 1_200_000L);

        assertEquals(200_000L, PlayerExpansions.bonusBlocks(id));
        assertEquals(2, PlayerExpansions.packsOf(id));
        assertTrue(Files.isRegularFile(dir.resolve("expansions.json")));
        assertTrue(Files.isRegularFile(dir.resolve("expansions.json.bak")));

        PlayerExpansions.detach();
        PlayerExpansions.init(dir);
        assertEquals(200_000L, PlayerExpansions.bonusBlocks(id));
        assertEquals(2, PlayerExpansions.packsOf(id));
        assertFalse(PlayerExpansions.isReadFailed());
    }

    @Test
    void recoversFromBackupWhenPrimaryIsCorrupted(@TempDir(cleanup = CleanupMode.NEVER) Path dir) throws IOException {
        PlayerExpansions.init(dir);
        UUID id = UUID.randomUUID();
        PlayerExpansions.grant(id, "PlayerTwo", 100_000L, 1_200_000L);
        PlayerExpansions.detach();

        Files.writeString(dir.resolve("expansions.json"), "{broken json", StandardCharsets.UTF_8);
        PlayerExpansions.init(dir);

        assertFalse(PlayerExpansions.isReadFailed());
        assertEquals(100_000L, PlayerExpansions.bonusBlocks(id));
        assertEquals(1, PlayerExpansions.packsOf(id));
    }

    @Test
    void refusesWritesWhenBothPrimaryAndBackupAreCorrupted(@TempDir(cleanup = CleanupMode.NEVER) Path dir) throws IOException {
        Files.writeString(dir.resolve("expansions.json"), "{broken", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("expansions.json.bak"), "{also broken", StandardCharsets.UTF_8);

        PlayerExpansions.init(dir);
        assertTrue(PlayerExpansions.isReadFailed());

        UUID id = UUID.randomUUID();
        PlayerExpansions.grant(id, "Blocked", 100_000L, 1_200_000L);
        assertEquals(0L, PlayerExpansions.bonusBlocks(id));
        assertEquals("{also broken", Files.readString(dir.resolve("expansions.json.bak"), StandardCharsets.UTF_8));
    }

    @Test
    void maxBlocksCombinesTierAndPurchasedBonusSafely(@TempDir(cleanup = CleanupMode.NEVER) Path dir) throws Exception {
        ClaimConfig cfg = ClaimConfig.loadOrCreate(dir.resolve("config.json"), w -> {});
        var field = BastionClaims.class.getDeclaredField("config");
        field.setAccessible(true);
        Object previous = field.get(null);
        field.set(null, cfg);
        try {
            assertEquals(80_000L, ClaimService.maxBlocksFor(0, 0L));
            assertEquals(180_000L, ClaimService.maxBlocksFor(0, 100_000L));
            assertEquals(350_000L, ClaimService.maxBlocksFor(15, 100_000L));
            assertEquals(Long.MAX_VALUE, ClaimService.maxBlocksFor(15, Long.MAX_VALUE));

            assertNotNull(ClaimService.transferProblem(false, false, "Steve", 0, 0, 2, 150_000L,
                    ClaimService.maxBlocksFor(0, 0L)));
            assertNull(ClaimService.transferProblem(false, false, "Steve", 0, 0, 2, 150_000L,
                    ClaimService.maxBlocksFor(0, 100_000L)));
        } finally {
            field.set(null, previous);
        }
    }
}
