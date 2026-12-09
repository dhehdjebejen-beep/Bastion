package dev.bastionauth.core;

import dev.bastionauth.config.AuthConfig;
import net.minecraft.util.Identifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LimboAndRegisterTest {

    @Test
    void nonVanillaMinigameDimensionsRedirectToOverworld() {
        assertFalse(Limbo.shouldRedirectToOverworld(null));
        assertFalse(Limbo.shouldRedirectToOverworldId(null));
        assertFalse(Limbo.shouldRedirectToOverworldId(Identifier.of("minecraft:overworld")));
        assertFalse(Limbo.shouldRedirectToOverworldId(Identifier.of("minecraft:the_nether")));
        assertFalse(Limbo.shouldRedirectToOverworldId(Identifier.of("minecraft:the_end")));

        for (String id : new String[]{
                "gulagescape:arena_1",
                "bedwars:arena_1",
                "siege:arena_1",
                "skywars:arena_2",
                "hideseek:map_1",
                "hungergames:arena_1",
                "tntgames:arena_1",
                "ksk:arena_1",
                "custom:lobby"
        }) {
            assertTrue(Limbo.shouldRedirectToOverworldId(Identifier.of(id)), "Expected redirect for " + id);
        }
    }

    @Test
    void registrationConfirmAllowsSingleArgAndChecksTwoArgs() {
        assertTrue(AuthManager.registrationConfirmMatches("Pass1234", null));
        assertTrue(AuthManager.registrationConfirmMatches("Pass1234", "Pass1234"));
        assertFalse(AuthManager.registrationConfirmMatches("Pass1234", "Other999"));
        assertFalse(AuthManager.registrationConfirmMatches(null, null));
    }

    @Test
    void configMigratesOldTwoArgRegisterPrompts(@TempDir Path tempDir) throws Exception {
        Path cfgFile = tempDir.resolve("config.json");
        Files.writeString(cfgFile, """
                {
                  "messages": {
                    "join.subtitle.register": "&7Придумайте пароль: &f/reg <пароль> <пароль>",
                    "reminder.register": "&e→ &7Регистрация: &f/reg <пароль> <пароль> &8(от 8 симв., буквы + цифры, дважды)",
                    "register.syntax": "&e→ &7Введите пароль &fдва раза&7: &f/reg <пароль> <пароль> &8(от 8 симв., буквы и цифры)",
                    "login.notRegistered": "&cВы не зарегистрированы. Используйте &f/register <пароль> <пароль>"
                  }
                }
                """, StandardCharsets.UTF_8);

        AuthConfig cfg = AuthConfig.loadOrCreate(cfgFile, w -> {});
        assertTrue(cfg.messages.get("join.subtitle.register").contains("/reg <пароль>"));
        assertFalse(cfg.messages.get("join.subtitle.register").contains("<пароль> <пароль>"));
        assertTrue(cfg.messages.get("reminder.register").contains("/reg <пароль>"));
        assertFalse(cfg.messages.get("reminder.register").contains("<пароль> <пароль>"));
        assertTrue(cfg.messages.get("register.syntax").contains("/reg <пароль>"));
        assertFalse(cfg.messages.get("register.syntax").contains("два раза"));
        assertTrue(cfg.messages.get("login.notRegistered").contains("/reg <пароль>"));
        assertFalse(cfg.messages.get("login.notRegistered").contains("<пароль> <пароль>"));
    }
}
