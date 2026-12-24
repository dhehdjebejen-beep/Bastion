package dev.bastionclaims.core;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import dev.bastionclaims.command.ClaimCommands;
import dev.bastionclaims.config.ClaimConfig;
import dev.bastionclaims.model.Claim;
import net.minecraft.server.command.ServerCommandSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Phase2FeaturesTest {

    @AfterEach
    void cleanup() {
        ClaimManager.saveNow();
        ClaimManager.detach();
    }

    @Test
    void barePrivatExecutesAndAllRussianAndEnglishSubcommandsParse() {
        CommandDispatcher<ServerCommandSource> dispatcher = new CommandDispatcher<>();
        ClaimCommands.register(dispatcher, src -> true);

        var privatNode = dispatcher.getRoot().getChild("приват");
        assertNotNull(privatNode, "/приват root must be registered");
        assertNotNull(privatNode.getCommand(), "bare /приват must have an executable command (not redirect-only)");
        assertNotNull(privatNode.getRedirect(), "/приват must redirect subcommands to /claim");
        assertSame(dispatcher.getRoot().getChild("claim").getCommand(), privatNode.getCommand());

        List<String> validCommands = List.of(
                "claim", "приват",
                "wand",
                "топор", "приват точка1", "приват точка2", "приват переименовать Мой дом",
                "приват передать Steve", "приват передать подтвердить", "приват зоны", "приват убратьзону 2",
                "приват обход", "приват трассировка", "приват изменения", "claim changelog",
                "приват добавить Steve Мастер", "приват роль создать Мастер", "приват роль список",
                "приват роль право Мастер стройка вкл", "приват роль выдать Steve Мастер",
                "приват роль удалить Мастер", "приват флаг сундуки выкл", "приват флаг огонь вкл",
                "claim help", "приват помощь",
                "claim wand", "приват топор",
                "claim create Base", "приват создать База",
                "claim create2d Base2d", "приват создать2д База2д",
                "claim create3d Cube", "приват создать3д Куб",
                "claim resize", "приват изменить",
                "claim list", "приват список",
                "claim info", "приват инфо",
                "claim add Steve", "приват добавить Steve",
                "claim remove Steve", "приват убрать Steve",
                "claim delete", "приват удалить",
                "claim delete confirm", "приват удалить подтвердить",
                "claim borders", "приват границы",
                "claim expand", "приват расширить",
                "claim expand confirm", "приват расширить подтвердить",
                "claim flag mobspawn on", "приват flag mobspawn on"
        );

        for (String cmd : validCommands) {
            ParseResults<ServerCommandSource> parsed = dispatcher.parse(cmd, null);
            assertFalse(parsed.getReader().canRead(), "unparsed input for /" + cmd);
            assertTrue(parsed.getExceptions().isEmpty(), "parse failed for '/" + cmd + "': " + parsed.getExceptions());
            assertNotNull(parsed.getContext().getCommand(), "no executable command for '/" + cmd + "'");
        }

        var wandNode = dispatcher.getRoot().getChild("wand");
        assertNotNull(wandNode, "/wand root alias must be registered");
        assertNotNull(wandNode.getCommand(), "/wand must have an executable command");
        assertTrue(wandNode.getChildren().isEmpty(), "/wand should not declare unexpected subcommands");
    }

    @Test
    void operatorCommandsKeepTheirPermissionOnBothRoots() {
        var dispatcher = new CommandDispatcher<ServerCommandSource>();
        ClaimCommands.register(dispatcher, source -> false);
        for (String root : List.of("приват", "claim")) {
            for (String command : List.of("изменения", "changelog", "обход", "bypass")) {
                var parsed = dispatcher.parse(root + " " + command, null);
                assertTrue(parsed.getReader().canRead());
            }
        }
    }

    @Test
    void russianFlagsResolveToTheSameProtectionRules() {
        assertEquals("containers", ClaimCommands.canonicalFlag("Сундуки"));
        assertEquals("doors", ClaimCommands.canonicalFlag("двери"));
        assertEquals("mobdmg", ClaimCommands.canonicalFlag("уронмобов"));
        assertTrue(ClaimCommands.parseOnOff("вкл"));
        assertFalse(ClaimCommands.parseOnOff("выкл"));
    }

    @Test
    void endermanProtectionFollowsMobGriefFlags() {
        ClaimConfig.Protection prot = new ClaimConfig.Protection();
        Claim claim = Claim.of("c1", "Alice", "Home", "minecraft:overworld", 0, -64, 0, 10, 319, 10);

        // Protected by default (mobGriefProtection=true, allowMobGriefing=false)
        assertTrue(ProtectionService.endermanGriefBlocked(prot, claim));
        // Unclaimed land is not blocked
        assertFalse(ProtectionService.endermanGriefBlocked(prot, null));
        // Allowing mob griefing on the claim permits endermen
        claim.allowMobGriefing = true;
        assertFalse(ProtectionService.endermanGriefBlocked(prot, claim));
        // Global protection off permits endermen
        claim.allowMobGriefing = false;
        prot.mobGriefProtection = false;
        assertFalse(ProtectionService.endermanGriefBlocked(prot, claim));
    }

    @Test
    void hostileMobSpawnFlagDefaultsOffAndTogglesViaCommandHelper(@TempDir Path dir) throws IOException {
        ClaimManager.init(dir);
        Claim c = ClaimManager.create("Alice", "Base", "minecraft:overworld", true, 0, -64, 0, 15, 319, 15);

        assertFalse(c.denyHostileSpawns);
        assertFalse(ProtectionService.hostileSpawnBlocked(c));
        assertFalse(ProtectionService.hostileSpawnBlocked(null));

        assertEquals("mobspawn", ClaimCommands.canonicalFlag("mobspawn"));
        assertEquals("mobspawn", ClaimCommands.canonicalFlag("спавнмобов"));
        assertTrue(ClaimCommands.applyFlag(c, "mobspawn", true));
        assertTrue(c.denyHostileSpawns);
        assertTrue(ProtectionService.hostileSpawnBlocked(c));

        assertTrue(ClaimCommands.applyFlag(c, "спавнмобов", false));
        assertFalse(c.denyHostileSpawns);
        assertFalse(ProtectionService.hostileSpawnBlocked(c));
    }

    @Test
    void resizeZoneUpdatesIndexCostAndDetectsSelfConflicts(@TempDir Path dir) throws IOException {
        ClaimManager.init(dir);
        Claim c = ClaimManager.create("Alice", "Base", "minecraft:overworld", true, 0, -64, 0, 9, 319, 9);
        assertEquals(100L, c.cost());
        assertNotNull(ClaimManager.claimAt("minecraft:overworld", 5, 64, 5));
        assertNull(ClaimManager.claimAt("minecraft:overworld", 25, 64, 5));

        // Resize primary zone to [20..29, -64..319, 0..9] (10x10 = 100)
        Claim.Box moved = Claim.Box.of(20, -64, 0, 29, 319, 9);
        assertEquals(100L, ClaimService.resizeCostAfter(c, 0, moved));
        assertNull(ClaimService.resizeSelfConflict(c, 0, moved, 256));
        assertTrue(ClaimManager.resizeZone(c, 0, moved));

        // Old position no longer claimed; new position is claimed
        assertNull(ClaimManager.claimAt("minecraft:overworld", 5, 64, 5));
        assertSame(c, ClaimManager.claimAt("minecraft:overworld", 25, 64, 5));

        // Add a second zone and verify self-overlap and max-distance checks on resize
        ClaimManager.addZone(c, Claim.Box.of(40, -64, 0, 49, 319, 9));
        assertEquals(0, c.zoneIndexAt(25, 64, 5));
        assertEquals(1, c.zoneIndexAt(45, 64, 5));

        Claim.Box overlappingSecond = Claim.Box.of(20, -64, 0, 42, 319, 9);
        assertEquals("overlap", ClaimService.resizeSelfConflict(c, 0, overlappingSecond, 256));

        Claim.Box tooFar = Claim.Box.of(-500, -64, 0, -490, 319, 9);
        assertNotNull(ClaimService.resizeSelfConflict(c, 0, tooFar, 256));
    }
}
