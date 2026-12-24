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
    private List<Entry> vanilla = List.of();

    /** A full replacement also removes pardoned vanilla bans without dropping independent notifications. */
    synchronized void replaceVanilla(List<Entry> entries) {
        vanilla = new ArrayList<>(entries);
    }

    /** One decision per ban owner. A matching address always takes precedence over a different one. */
    public synchronized Map<String, Entry> active(String joiningIp, long now) {
        prune(now);
        Map<String, Entry> active = new java.util.HashMap<>();
        for (List<Entry> list : byIpHmac.values()) merge(active, list, joiningIp, now);
        merge(active, vanilla, joiningIp, now);
        return active;
    }

    private static void merge(Map<String, Entry> active, List<Entry> list, String joiningIp, long now) {
        for (Entry e : list) {
            if (e.createdAt() > now) continue;
            active.merge(e.bannedUuid(), e, (a, b) -> {
                if (a.ipHmac().equals(joiningIp)) return a;
                if (b.ipHmac().equals(joiningIp)) return b;
                return a.createdAt() >= b.createdAt() ? a : b;
            });
        }
    }

    enum Action { NONE, FAMILY_SAME_CLIENT_HINT, A, B }

    static Action decide(Entry ban, long now, String address, int ipDf, long createdAt, boolean operator,
                         LinkMatch link, LinkScorerV2.Score score, AuthConfig.AntiEvasionSection cfg) {
        if (ban == null || link == null || ban.createdAt() > now || ban.expiresAt() <= now || cfg == null || !cfg.enabled
                || address == null || address.isBlank()) return Action.NONE;
        LinkVerdict v = LinkVerdict.of(link.verdict());
        if (v == LinkVerdict.TRUSTED) return Action.NONE;
        if (v == LinkVerdict.FAMILY) return score.client() >= 85 ? Action.FAMILY_SAME_CLIENT_HINT : Action.NONE;
        if (operator) return Action.NONE;
        if (address.equals(ban.ipHmac())) {
            if (ipDf < 2 || ipDf >= 4) return Action.NONE;
            boolean fresh = createdAt == 0 || createdAt > ban.createdAt();
            if (cfg.blockNewRegistrations && fresh || cfg.blockConfirmedLinks
                    && link.bestScore() >= Math.max(100, cfg.confirmedMinScore)) return Action.A;
        } else if (cfg.blockConfirmedLinks && score.pathB()) return Action.B;
        return Action.NONE;
    }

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
        if (!vanilla.isEmpty()) vanilla.removeIf(e -> bannedUuid.equals(e.bannedUuid()));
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
        return active(ipHmac, now).values().stream().filter(e -> ipHmac.equals(e.ipHmac())).toList();
    }

    /** Drops expired entries across all quarantined addresses. */
    public synchronized void prune(long now) {
        if (!vanilla.isEmpty()) pruneList(vanilla, now);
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

    /** Legacy v1 policy retained for compatibility. Live gates use {@link #decide}. */
    public static boolean shouldQuarantineAccount(boolean registered, boolean isOperator,
                                                  LinkMatch linkToBanned,
                                                  AuthConfig.AntiEvasionSection cfg) {
        if (cfg == null || !cfg.enabled || isOperator) return false;
        LinkMatch link = linkToBanned == null ? LinkMatch.NONE : linkToBanned;
        LinkVerdict verdict = LinkVerdict.of(link.verdict());
        if (verdict == LinkVerdict.TRUSTED || verdict == LinkVerdict.FAMILY) return false;
        if (!registered) return cfg.blockNewRegistrations;
        if (!cfg.blockConfirmedLinks) return false;
        return verdict == LinkVerdict.ALT || link.bestScore() >= cfg.confirmedMinScore;
    }
}
