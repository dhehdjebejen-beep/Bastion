package dev.bastionac.core;

import dev.bastionac.BastionAC;
import dev.bastionac.config.ACConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.List;
import java.util.UUID;

/**
 * Coordinates BastionAuth account-link intelligence with BastionAC enforcement:
 * when a player enters on a LIKELY/CONFIRMED link to a recently banned account,
 * they are immediately placed under {@link Proactive#markHighWatch} so checks
 * mitigate immediately and bans skip warm-up delays and step up faster.
 */
public final class AntiEvasion {

    private AntiEvasion() {}

    /**
     * Pure threshold decision for arming HighWatch from link signals: TRUSTED
     * links never escalate; ALT verdicts always escalate; otherwise the link
     * score must reach {@code minScore}.
     */
    public static boolean shouldArmHighWatch(String grade, int score, String verdict, int minScore) {
        if ("TRUSTED".equalsIgnoreCase(verdict)) return false;
        if ("ALT".equalsIgnoreCase(verdict)) return true;
        if ("CONFIRMED".equalsIgnoreCase(grade) && score <= 0) return true;
        return score >= minScore;
    }

    /** Evaluates existing BastionAuth links when a player joins the server. */
    public static void onJoin(ServerPlayerEntity player) {
        if (player == null) return;
        UUID playerUuid = player.getUuid();
        String playerName = player.getGameProfile().name();
        long now = System.currentTimeMillis();
        List<AuthLinks.Link> authLinks = AuthLinks.links(playerUuid.toString(), 50);
        if (!authLinks.isEmpty()) {
            for (AuthLinks.Link link : authLinks) {
                String pStr = playerUuid.toString();
                String otherUuid = pStr.equals(link.uuidA()) ? link.uuidB() : link.uuidA();
                String otherName = pStr.equals(link.uuidA()) ? link.nameB() : link.nameA();
                evaluateLinkedEvasion(playerUuid, playerName, otherUuid, otherName,
                        link.bestGrade(), link.bestScore(), link.verdict(), now);
            }
            return;
        }
        String pStr = playerUuid.toString();
        for (NetworkRegistry.LinkSighting l : NetworkRegistry.links()) {
            if (!"auth:".equals(l.subnet)) continue;
            if (!pStr.equals(l.uuidA) && !pStr.equals(l.uuidB)) continue;
            String otherUuid = pStr.equals(l.uuidA) ? l.uuidB : l.uuidA;
            String otherName = pStr.equals(l.uuidA) ? l.nameB : l.nameA;
            int sc = parseScore(l.score);
            evaluateLinkedEvasion(playerUuid, playerName, otherUuid, otherName,
                    l.grade, sc, "NEW", now);
        }
    }

    /** Evaluates a newly pushed link notification from BastionAuth in both directions. */
    public static void onLinkDetected(String nameA, String uuidA, String nameB, String uuidB,
                                      String grade, String scoreStr) {
        MinecraftServer srv = BastionAC.server();
        if (srv == null || uuidA == null || uuidB == null) return;
        int score = parseScore(scoreStr);
        long now = System.currentTimeMillis();
        try {
            UUID a = UUID.fromString(uuidA);
            UUID b = UUID.fromString(uuidB);
            if (srv.getPlayerManager().getPlayer(a) != null) {
                evaluateLinkedEvasion(a, nameA, uuidB, nameB, grade, score, "NEW", now);
            }
            if (srv.getPlayerManager().getPlayer(b) != null) {
                evaluateLinkedEvasion(b, nameB, uuidA, nameA, grade, score, "NEW", now);
            }
        } catch (IllegalArgumentException ignored) {
        }
    }

    private static void evaluateLinkedEvasion(UUID playerUuid, String playerName,
                                              String otherUuidStr, String otherName,
                                              String grade, int score, String verdict, long now) {
        ACConfig cfg = BastionAC.config();
        if (cfg == null || cfg.proactive == null) return;
        if (!shouldArmHighWatch(grade, score, verdict, cfg.proactive.evasionLinkMinScore)) return;
        UUID otherUuid;
        try {
            otherUuid = UUID.fromString(otherUuidStr);
        } catch (Exception e) {
            return;
        }
        long lookbackMs = Math.max(1, cfg.proactive.evasionBanLookbackHours) * 3_600_000L;
        if (!BanManager.hasRecentCheatBan(otherUuid, lookbackMs, now)
                && !NetworkRegistry.hasRecentBan(otherUuid, lookbackMs, now)) {
            return;
        }
        MinecraftServer srv = BastionAC.server();
        if (srv != null && BanManager.isExemptOperator(srv, playerUuid, playerName)) return;

        int inherited = Math.max(1, BanManager.recentBanCount(otherUuid, now));
        boolean fresh = Proactive.markHighWatch(playerUuid, otherName, inherited,
                cfg.proactive.evasionHighWatchMinutes, now);
        if (fresh) {
            String detail = Lang.t("связь с недавним баном ") + (otherName == null ? otherUuidStr : otherName)
                    + (score > 0 ? " (score " + score + ")" : "");
            AcJournal.write("evasion-watch", playerName, playerUuid.toString(), "auth-link", 0, detail, null);
            BastionAC.LOGGER.warn("[ANTI-EVASION] HighWatch armed for {} ({}m): {}",
                    playerName, cfg.proactive.evasionHighWatchMinutes, detail);
            Alerts.sendNetSignal(playerName, playerUuid, otherName == null ? otherUuidStr : otherName,
                    Lang.t("усиленный режим (связь с баном)"),
                    Lang.t("санкции и автобан ускорены на ") + cfg.proactive.evasionHighWatchMinutes + Lang.t(" мин"));
        }
    }

    private static int parseScore(String s) {
        if (s == null || s.isBlank()) return 0;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }
}
