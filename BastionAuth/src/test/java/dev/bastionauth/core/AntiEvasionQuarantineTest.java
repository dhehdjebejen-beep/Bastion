package dev.bastionauth.core;

import dev.bastionauth.config.AuthConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AntiEvasionQuarantineTest {

    @Test
    void unregisteredAccountRefusedDuringQuarantineAndAllowedAfterExpiry() {
        AntiEvasionQuarantine q = new AntiEvasionQuarantine();
        AuthConfig.AntiEvasionSection cfg = new AuthConfig.AntiEvasionSection();
        long now = 1_000_000L;
        q.recordBan("ipHashA", "uuid-1", "PlayerA", "Argus cheat ban", now, 45 * 60_000L);

        assertEquals(1, q.activeForIp("ipHashA", now + 60_000L).size());
        assertTrue(AntiEvasionQuarantine.shouldQuarantineAccount(
                false, false, AntiEvasionQuarantine.LinkMatch.NONE, cfg));

        assertTrue(q.activeForIp("ipHashA", now + 45 * 60_000L + 1L).isEmpty());
    }

    @Test
    void confirmedAndAltLinksRefusedWhileInnocentNeighbourAndTrustedAllowed() {
        AuthConfig.AntiEvasionSection cfg = new AuthConfig.AntiEvasionSection();

        assertTrue(AntiEvasionQuarantine.shouldQuarantineAccount(
                true, false, new AntiEvasionQuarantine.LinkMatch("NEW", 105), cfg));
        assertTrue(AntiEvasionQuarantine.shouldQuarantineAccount(
                true, false, new AntiEvasionQuarantine.LinkMatch("ALT", 55), cfg));
        assertFalse(AntiEvasionQuarantine.shouldQuarantineAccount(
                true, false, new AntiEvasionQuarantine.LinkMatch("NEW", 55), cfg),
                "stranger behind same CGNAT IP without CONFIRMED link must not be locked out");
        assertFalse(AntiEvasionQuarantine.shouldQuarantineAccount(
                true, false, new AntiEvasionQuarantine.LinkMatch("TRUSTED", 145), cfg),
                "staff-trusted sibling stays exempt");
        assertFalse(AntiEvasionQuarantine.shouldQuarantineAccount(
                false, true, AntiEvasionQuarantine.LinkMatch.NONE, cfg),
                "operators are never locked out");
    }

    @Test
    void clearForAccountLiftsQuarantineAtOnce() {
        AntiEvasionQuarantine q = new AntiEvasionQuarantine();
        long now = 5_000_000L;
        q.recordBan("ip1", "banned-1", "Cheater1", "cheat", now, 45 * 60_000L);
        q.recordBan("ip1", "banned-2", "Cheater2", "cheat", now, 45 * 60_000L);

        q.clearForAccount("banned-1");
        List<AntiEvasionQuarantine.Entry> remaining = q.activeForIp("ip1", now + 1000L);
        assertEquals(1, remaining.size());
        assertEquals("banned-2", remaining.get(0).bannedUuid());
    }

    @Test
    void keywordDetectorMatchesCheatReasonsOnly() {
        List<String> keywords = AuthConfig.defaultCheatBanKeywords();
        assertTrue(AntiEvasionQuarantine.isCheatOrEvasionReason("Бан за читы (обход)", keywords));
        assertTrue(AntiEvasionQuarantine.isCheatOrEvasionReason("BastionAC: Fly + Speed", keywords));
        assertTrue(AntiEvasionQuarantine.isCheatOrEvasionReason("Аргус, дело #3J", keywords));
        assertFalse(AntiEvasionQuarantine.isCheatOrEvasionReason("Оскорбление игроков", keywords));
        assertFalse(AntiEvasionQuarantine.isCheatOrEvasionReason("Гриферство спавна", keywords));
        assertFalse(AntiEvasionQuarantine.isCheatOrEvasionReason("", keywords));
    }
}
