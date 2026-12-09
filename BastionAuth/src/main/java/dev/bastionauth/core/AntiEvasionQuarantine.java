package dev.bastionauth.core;

import dev.bastionauth.config.AuthConfig;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory short-term IP quarantine armed when an account is banned for
 * cheating or ban evasion. Stops immediate alt cycling and throwaway
 * registrations from the same address while avoiding collateral damage on
 * unrelated players behind a shared CGNAT IP.
 */
public final class AntiEvasionQuarantine {

    public record Entry(String ipHmac, String bannedUuid, String bannedName,
                        String reason, long createdAt, long expiresAt) {
        public long remainingMillis(long now) {
            return Math.max(0L, expiresAt - now);
        }
    }

    /** Resolved link metadata between the joining account and a quarantined ban owner. */
    public record LinkMatch(String verdict, int bestScore) {
        public static final LinkMatch NONE = new LinkMatch("NEW", 0);
    }

    private final Map<String, List<Entry>> byIpHmac = new ConcurrentHashMap<>();

    /** Arms or refreshes IP quarantine for {@code ipHmac} caused by {@code bannedUuid}. */
    public synchronized void recordBan(String ipHmac, String bannedUuid, String bannedName,
                                         String reason, long now, long durationMs) {
        if (ipHmac == null || ipHmac.isBlank() || bannedUuid == null || bannedUuid.isBlank()) return;
        if (durationMs <= 0L) return;
        long expiresAt = now + durationMs;
        List<Entry> list = byIpHmac.computeIfAbsent(ipHmac, k -> new ArrayList<>());
        pruneList(list, now);
        list.removeIf(e -> bannedUuid.equals(e.bannedUuid()));
        list.add(new Entry(ipHmac, bannedUuid, bannedName == null ? "?" : bannedName,
                reason == null ? "" : reason, now, expiresAt));
    }

    /** Lifts every quarantine entry originating from {@code bannedUuid}. */
    public synchronized void clearForAccount(String bannedUuid) {
        if (bannedUuid == null || bannedUuid.isBlank()) return;
        Iterator<Map.Entry<String, List<Entry>>> it = byIpHmac.entrySet().iterator();
        while (it.hasNext()) {
            List<Entry> list = it.next().getValue();
            list.removeIf(e -> bannedUuid.equals(e.bannedUuid()));
            if (list.isEmpty()) it.remove();
        }
    }

    /** Returns non-expired quarantine entries for {@code ipHmac}, pruning stale ones. */
    public synchronized List<Entry> activeForIp(String ipHmac, long now) {
        if (ipHmac == null || ipHmac.isBlank()) return List.of();
        List<Entry> list = byIpHmac.get(ipHmac);
        if (list == null || list.isEmpty()) return List.of();
        pruneList(list, now);
        if (list.isEmpty()) {
            byIpHmac.remove(ipHmac);
            return List.of();
        }
        return List.copyOf(list);
    }

    /** Drops expired entries across all quarantined addresses. */
    public synchronized void prune(long now) {
        Iterator<Map.Entry<String, List<Entry>>> it = byIpHmac.entrySet().iterator();
        while (it.hasNext()) {
            List<Entry> list = it.next().getValue();
            pruneList(list, now);
            if (list.isEmpty()) it.remove();
        }
    }

    private static void pruneList(List<Entry> list, long now) {
        list.removeIf(e -> e.expiresAt() <= now);
    }

    /** True if a vanilla /ban reason matches configured cheat or evasion keywords. */
    public static boolean isCheatOrEvasionReason(String reason, List<String> keywords) {
        if (reason == null || reason.isBlank() || keywords == null || keywords.isEmpty()) return false;
        String lower = reason.toLowerCase(Locale.ROOT);
        for (String kw : keywords) {
            if (kw == null || kw.isBlank()) continue;
            if (lower.contains(kw.trim().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /**
     * Pure admission decision when the connecting IP currently has an active
     * cheat-ban quarantine. Operators and TRUSTED pairs are never blocked;
     * new throwaway registrations and CONFIRMED/ALT links are refused.
     */
    public static boolean shouldQuarantineAccount(boolean registered, boolean isOperator,
                                                  LinkMatch linkToBanned,
                                                  AuthConfig.AntiEvasionSection cfg) {
        if (cfg == null || !cfg.enabled || isOperator) return false;
        if (!registered) return cfg.blockNewRegistrations;
        LinkMatch link = linkToBanned == null ? LinkMatch.NONE : linkToBanned;
        LinkVerdict verdict = LinkVerdict.of(link.verdict());
        if (verdict == LinkVerdict.TRUSTED) return false;
        if (!cfg.blockConfirmedLinks) return false;
        return verdict == LinkVerdict.ALT || link.bestScore() >= cfg.confirmedMinScore;
    }
}
