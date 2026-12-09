package dev.bastionauth.core;

import dev.bastionauth.config.AuthConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AntiBotTest {

    @Test
    void legitimateNicksDoNotTriggerEntropyWhileBotNicksDo() {
        for (String ok : new String[]{"PlayerOne", "Builder42", "CraftUser", "AliceDev", "Stress_Abuser", "Steve_2012", "Player123"}) {
            assertFalse(AntiBotManager.isSuspiciousRandomNick(ok), "false positive on " + ok);
        }
        for (String bot : new String[]{"q0MS1CLZaWx", "Fo8DoztbES6N", "BVCouq8ZLc", "yMSx9cSwk85", "aFLMMGCLw"}) {
            assertTrue(AntiBotManager.isSuspiciousRandomNick(bot), "missed bot nick " + bot);
        }
    }

    @Test
    void adaptiveEscalationAndRegisteredBypassInRedLockdown() {
        AuthConfig.AntiBot cfg = new AuthConfig.AntiBot();
        cfg.yellowThresholdMin = 8;
        cfg.orangeThresholdMin = 12;
        cfg.redThresholdPer10s = 25;
        cfg.cooldownSeconds = 60;
        AntiBotManager ab = new AntiBotManager(cfg);

        long t = 1_000_000L;
        // 6 normal players with SLP ping join -> stays GREEN
        for (int i = 0; i < 6; i++) {
            String ip = "10.0." + i + ".5";
            ab.noteStatusPing(ip, t);
            var d = ab.checkPreLogin("Player" + i, ip, false, 20, i, false, t + i);
            assertEquals(AntiBotManager.PreLoginAction.ALLOW, d.action());
        }
        assertEquals(AntiBotManager.Level.GREEN, ab.level());

        // Surge of suspicious bot joins escalates to YELLOW -> ORANGE
        for (int i = 0; i < 14; i++) {
            String ip = "45.10." + i + ".2";
            ab.checkPreLogin("q0MS1CLZ" + i + "xA", ip, false, 20, 4, false, t + 100 + i * 10);
        }
        assertTrue(ab.level().ordinal() >= AntiBotManager.Level.ORANGE.ordinal());

        // Registered account ALWAYS bypasses even in ORANGE/RED
        ab.setMode(AntiBotManager.Mode.RED);
        var regDecision = ab.checkPreLogin("AdminUser", "95.10.20.30", true, 20, 8, false, t + 500);
        assertEquals(AntiBotManager.PreLoginAction.ALLOW, regDecision.action());
        assertEquals(AntiBotManager.CaptchaKind.NONE, ab.requiredCaptcha("AdminUser", "95.10.20.30", 80, true));

        // Newcomer in ORANGE/RED hits Reconnect Gate first, then passes after wait
        var first = ab.checkPreLogin("NewPlayer", "77.88.99.10", false, 20, 1, false, t + 600);
        assertEquals(AntiBotManager.PreLoginAction.RECONNECT_REQUIRED, first.action());
        ab.noteStatusPing("77.88.99.10", t + 600);
        var second = ab.checkPreLogin("NewPlayer", "77.88.99.10", false, 20, 1, false, t + 4000);
        assertEquals(AntiBotManager.PreLoginAction.ALLOW, second.action());
    }

    @Test
    void subnetAutoBlocksAfterRepeatedCaptchaFailures() {
        AuthConfig.AntiBot cfg = new AuthConfig.AntiBot();
        cfg.subnetFailLimit = 3;
        AntiBotManager ab = new AntiBotManager(cfg);
        ab.setMode(AntiBotManager.Mode.ORANGE);
        long t = 2_000_000L;

        ab.recordCaptchaFail("1.4.141.10", t);
        ab.recordCaptchaFail("1.4.141.22", t + 1000);
        ab.recordCaptchaFail("1.4.141.99", t + 2000);

        var d = ab.checkPreLogin("AnyBot", "1.4.141.40", false, 10, 0, false, t + 3000);
        assertEquals(AntiBotManager.PreLoginAction.SUBNET_BLOCKED, d.action());
    }

    @Test
    void profileHashAndPwFpClustersEscalateEvenOnSlowWaves() {
        AuthConfig.AntiBot cfg = new AuthConfig.AntiBot();
        AntiBotManager ab = new AntiBotManager(cfg);
        long t = 3_000_000L;

        String botProfile = "pMeykW424/SH8vUsa8TLgGKMlrRZJD5qKvuAXZRQ02M";
        assertFalse(ab.noteClientProfile(botProfile, "10.1.1.1", "u1", false, t));
        assertFalse(ab.noteClientProfile(botProfile, "10.2.1.1", "u2", false, t + 15_000));
        assertFalse(ab.noteClientProfile(botProfile, "10.3.1.1", "u3", false, t + 30_000));
        assertTrue(ab.noteClientProfile(botProfile, "10.4.1.1", "u4", false, t + 45_000));
        assertEquals(AntiBotManager.Level.ORANGE, ab.level());
        assertTrue(ab.riskScore("NormalName", "10.5.1.1", "play.example.com", 774, botProfile, null, t + 50_000) >= 55);

        // Shared pw_fp across 3 distinct IPs blocks registration
        String botPw = "AOy9+tm7fgAEb5+XZzOk3g";
        assertTrue(ab.checkAndNoteRegistrationPwFp(botPw, "20.1.1.1", t));
        assertTrue(ab.checkAndNoteRegistrationPwFp(botPw, "20.2.1.1", t + 5000));
        assertFalse(ab.checkAndNoteRegistrationPwFp(botPw, "20.3.1.1", t + 10000));
    }

    @Test
    void limboAbandonsEscalateToOrangeAndSignaturesPersistInDb() throws Exception {
        AuthConfig.AntiBot cfg = new AuthConfig.AntiBot();
        AntiBotManager ab = new AntiBotManager(cfg);
        long t = 4_000_000L;

        for (int i = 0; i < 3; i++) ab.recordCaptchaPass("1.1.1.1", t + i);
        for (int i = 0; i < 5; i++) ab.recordLimboAbandon("2.2.2." + i, t + 100 + i);
        assertEquals(AntiBotManager.Level.ORANGE, ab.level());

        java.nio.file.Path tmp = java.nio.file.Files.createTempFile("ab_sig_", ".db");
        try (var db = new dev.bastionauth.db.Database(tmp)) {
            db.addBotSignature("PROFILE_HASH", "sig123", "test", "admin", t);
            assertTrue(db.hasBotSignature("PROFILE_HASH", "sig123"));
            var loaded = db.loadBotSignatures();
            ab.loadSignatures(loaded);
            assertTrue(ab.isKnownBotProfile("sig123", t + 1000));
        } finally {
            java.nio.file.Files.deleteIfExists(tmp);
        }
    }
}
