package dev.bastionauth.core;

import dev.bastionauth.config.AuthConfig;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adaptive 4-tier anti-bot shield ({@code GREEN -> YELLOW -> ORANGE -> RED}).
 *
 * <p>Registered accounts and explicit one-time allowlist entries always bypass
 * pre-login gating. Unregistered connections are scored passively on join
 * signals (SLP ping, nickname entropy, /24 clustering, handshake host) and
 * escalated dynamically without locking out legitimate player surges.
 */
public final class AntiBotManager {

    public enum Level { GREEN, YELLOW, ORANGE, RED }

    public enum Mode { AUTO, OFF, YELLOW, ORANGE, RED }

    public enum CaptchaKind { NONE, GUI, MAP }

    public enum PreLoginAction {
        ALLOW,
        RECONNECT_REQUIRED,
        QUEUE_FULL,
        SUBNET_BLOCKED,
        RED_GATE
    }

    public record PreLoginDecision(PreLoginAction action, int waitSeconds) {
        public static final PreLoginDecision ALLOWED = new PreLoginDecision(PreLoginAction.ALLOW, 0);
    }

    public record ReconnectTicket(long notBeforeMs, long expiresAtMs) {}

    private volatile AuthConfig.AntiBot cfg;
    private volatile Mode mode = Mode.AUTO;
    private volatile Level level = Level.GREEN;
    private volatile long lastEscalationMs = 0L;
    private volatile long attackStartedMs = 0L;

    /** Recent ServerListPing timestamps per raw IP. */
    private final Map<String, Long> statusPings = new ConcurrentHashMap<>();
    /** Recent new unregistered join timestamps per /24 subnet. */
    private final Map<String, Deque<Long>> subnetNewJoins = new ConcurrentHashMap<>();
    /** Sliding window of all new unregistered join attempts (for YELLOW/ORANGE/RED triggers). */
    private final Deque<Long> recentNewJoins = new ArrayDeque<>();
    /** Sliding window of suspicious (high risk) new joins. */
    private final Deque<Long> recentSuspiciousJoins = new ArrayDeque<>();
    /** Sliding window of captcha failures/timeouts. */
    private final Deque<Long> recentCaptchaFails = new ArrayDeque<>();
    /** Per-/24 captcha fail timestamps for auto-banning bot subnets. */
    private final Map<String, Deque<Long>> subnetFails = new ConcurrentHashMap<>();
    /** Temporary /24 subnet blocks. */
    private final RateLimiters.TempBlocks subnetBlocks = new RateLimiters.TempBlocks();
    /** Temporary quarantine for bot client profile_hash and pw_fp clusters (30 min). */
    private final RateLimiters.TempBlocks quarantinedProfiles = new RateLimiters.TempBlocks();
    private final RateLimiters.TempBlocks quarantinedPwFps = new RateLimiters.TempBlocks();
    /** Persistent bot signatures loaded from DB (kind -> values). */
    private final Set<String> botProfiles = ConcurrentHashMap.newKeySet();
    private final Set<String> botPwFps = ConcurrentHashMap.newKeySet();
    private final Set<String> botDevices = ConcurrentHashMap.newKeySet();
    /** Clustering windows: profile_hash / pw_fp -> recent (ip|uuid, ts) sightings. */
    private final Map<String, Map<String, Long>> profileCluster = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Long>> pwFpCluster = new ConcurrentHashMap<>();
    /** 120s slow-wave window and recent verification outcomes (true=pass, false=fail/abandon). */
    private final Deque<Long> recentNewJoins120s = new ArrayDeque<>();
    private final Deque<Boolean> recentOutcomes = new ArrayDeque<>();
    /** Reconnect gate tickets keyed by "ip|lowerNick". */
    private final Map<String, ReconnectTicket> reconnectTickets = new ConcurrentHashMap<>();
    /** One-time manual allowlist for legitimate newcomers during ORANGE/RED. */
    private final Set<String> allowOnce = ConcurrentHashMap.newKeySet();

    // Attack telemetry counters (reset when attack ends back to GREEN)
    private long blockedPreLogin;
    private long blockedReconnect;
    private long blockedQueue;
    private long blockedSubnet;
    private long captchaPassed;
    private long captchaFailed;
    private final Map<String, Integer> attackSubnets = new ConcurrentHashMap<>();

    public AntiBotManager(AuthConfig.AntiBot cfg) {
        this.cfg = cfg != null ? cfg : new AuthConfig.AntiBot();
    }

    public void updateConfig(AuthConfig.AntiBot cfg) {
        this.cfg = cfg != null ? cfg : new AuthConfig.AntiBot();
    }

    public Mode mode() {
        return mode;
    }

    public Level level() {
        if (!cfg.enabled || mode == Mode.OFF) return Level.GREEN;
        return level;
    }

    public synchronized void setMode(Mode newMode) {
        this.mode = newMode != null ? newMode : Mode.AUTO;
        if (this.mode == Mode.OFF) {
            this.level = Level.GREEN;
        } else if (this.mode != Mode.AUTO) {
            Level forced = switch (this.mode) {
                case YELLOW -> Level.YELLOW;
                case ORANGE -> Level.ORANGE;
                case RED -> Level.RED;
                default -> Level.GREEN;
            };
            this.level = forced;
            this.lastEscalationMs = System.currentTimeMillis();
            if (forced.ordinal() >= Level.ORANGE.ordinal() && attackStartedMs == 0L) {
                attackStartedMs = this.lastEscalationMs;
            }
        }
    }

    public void allowOnce(String nick) {
        if (nick != null && !nick.isBlank()) {
            allowOnce.add(nick.trim().toLowerCase(Locale.ROOT));
        }
    }

    public boolean consumeAllowOnce(String nick) {
        return nick != null && allowOnce.remove(nick.trim().toLowerCase(Locale.ROOT));
    }

    public boolean isAllowOnce(String nick) {
        return nick != null && allowOnce.contains(nick.trim().toLowerCase(Locale.ROOT));
    }

    public void clearBlocks() {
        subnetFails.clear();
        reconnectTickets.clear();
        // Reset temp blocks by recreating or clearing known subnets
        for (String sub : new ArrayList<>(attackSubnets.keySet())) {
            subnetBlocks.clear(sub);
        }
    }

    // ------------------------------------------------------------------ passive signals

    public void noteStatusPing(String ip, long now) {
        if (ip == null || ip.isBlank() || "unknown".equals(ip)) return;
        statusPings.put(ip, now);
    }

    public boolean hasRecentStatusPing(String ip, long now) {
        if (ip == null) return false;
        Long ts = statusPings.get(ip);
        return ts != null && (now - ts) <= 120_000L;
    }

    public static String subnet24(String ip) {
        if (ip == null) return "unknown";
        int p1 = ip.indexOf('.');
        if (p1 < 0) return ip;
        int p2 = ip.indexOf('.', p1 + 1);
        if (p2 < 0) return ip;
        int p3 = ip.indexOf('.', p2 + 1);
        if (p3 < 0) return ip;
        return ip.substring(0, p3) + ".0/24";
    }

    /**
     * Evaluates nickname randomness without penalising normal player names.
     * Bot-farm names (e.g. {@code q0MS1CLZaWx}, {@code Fo8DoztbES6N}, {@code BVCouq8ZLc})
     * mix case switches and mid-word digits aggressively.
     */
    public static boolean isSuspiciousRandomNick(String name) {
        if (name == null || name.length() < 8) return false;
        int caseSwitches = 0;
        int digitTransitions = 0;
        int vowels = 0;
        int letters = 0;
        int consonantRun = 0;
        int maxConsonantRun = 0;
        char prev = 0;
        boolean prevLetter = false;
        boolean prevDigit = false;
        boolean prevUpper = false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean isDigit = c >= '0' && c <= '9';
            boolean isUpper = c >= 'A' && c <= 'Z';
            boolean isLower = c >= 'a' && c <= 'z';
            boolean isLetter = isUpper || isLower;
            if (isLetter) {
                letters++;
                char lc = Character.toLowerCase(c);
                if (lc == 'a' || lc == 'e' || lc == 'i' || lc == 'o' || lc == 'u' || lc == 'y') {
                    vowels++;
                    consonantRun = 0;
                } else {
                    consonantRun++;
                    if (consonantRun > maxConsonantRun) maxConsonantRun = consonantRun;
                }
                if (prevLetter && i > 1 && prevUpper != isUpper) {
                    // Ignore CamelCase start at index 0->1 (e.g. "Player") or after '_'
                    if (prev != '_') caseSwitches++;
                }
                if (prevDigit) {
                    digitTransitions++;
                }
            } else {
                consonantRun = 0;
                if (isDigit && prevLetter) {
                    digitTransitions++;
                }
            }
            prev = c;
            prevLetter = isLetter;
            prevDigit = isDigit;
            prevUpper = isUpper;
        }
        if (caseSwitches >= 3) return true;
        if (digitTransitions >= 2 && (caseSwitches >= 1 || letters >= 5)) return true;
        if (letters >= 8 && (vowels == 0 || maxConsonantRun >= 6)) return true;
        if (caseSwitches >= 2 && maxConsonantRun >= 5) return true;
        return false;
    }

    public int riskScore(String name, String ip, String handshakeHost, int proto, long now) {
        return riskScore(name, ip, handshakeHost, proto, null, null, now);
    }

    public int riskScore(String name, String ip, String handshakeHost, int proto,
                         String profileHash, String deviceHash, long now) {
        int score = 0;
        if (isSuspiciousRandomNick(name)) score += 30;
        if (!hasRecentStatusPing(ip, now)) score += 25;
        String sub = subnet24(ip);
        Deque<Long> subHits = subnetNewJoins.get(sub);
        if (subHits != null) {
            synchronized (subHits) {
                prune(subHits, now, 60_000L);
                if (subHits.size() >= 2) score += 20;
            }
        }
        if (handshakeHost == null || handshakeHost.isBlank() || handshakeHost.length() > 128) {
            score += 15;
        }
        if (isKnownBotProfile(profileHash, now) || (deviceHash != null && botDevices.contains(deviceHash))) {
            score += 55;
        }
        return score;
    }

    public void loadSignatures(Map<String, Set<String>> sigs) {
        if (sigs == null) return;
        botProfiles.clear();
        botPwFps.clear();
        botDevices.clear();
        if (sigs.containsKey("PROFILE_HASH")) botProfiles.addAll(sigs.get("PROFILE_HASH"));
        if (sigs.containsKey("PW_FP")) botPwFps.addAll(sigs.get("PW_FP"));
        if (sigs.containsKey("DEVICE_HASH")) botDevices.addAll(sigs.get("DEVICE_HASH"));
    }

    public void addSignature(String kind, String sig) {
        if (kind == null || sig == null || sig.isBlank()) return;
        switch (kind) {
            case "PROFILE_HASH" -> botProfiles.add(sig);
            case "PW_FP" -> botPwFps.add(sig);
            case "DEVICE_HASH" -> botDevices.add(sig);
            default -> {}
        }
    }

    public boolean isKnownBotProfile(String profileHash, long now) {
        return profileHash != null && !profileHash.isBlank()
                && (botProfiles.contains(profileHash) || quarantinedProfiles.isBlocked(profileHash, now));
    }

    /**
     * Detects bot-farm client profile_hash clustering even during slow waves:
     * >= 4 unregistered accounts from >= 3 distinct IPs within 120s sharing the exact same profile_hash.
     */
    public synchronized boolean noteClientProfile(String profileHash, String ip, String uuid, boolean registered, long now) {
        if (registered || profileHash == null || profileHash.isBlank()) return false;
        if (isKnownBotProfile(profileHash, now)) return true;

        Map<String, Long> map = profileCluster.computeIfAbsent(profileHash, k -> new ConcurrentHashMap<>());
        map.entrySet().removeIf(e -> now - e.getValue() > 120_000L);
        map.put(ip + "|" + uuid, now);

        Set<String> distinctIps = new java.util.HashSet<>();
        Set<String> distinctUuids = new java.util.HashSet<>();
        for (String key : map.keySet()) {
            int sep = key.indexOf('|');
            if (sep > 0) {
                distinctIps.add(key.substring(0, sep));
                distinctUuids.add(key.substring(sep + 1));
            }
        }
        if (distinctUuids.size() >= 4 && distinctIps.size() >= 3) {
            quarantinedProfiles.block(profileHash, now + 30 * 60_000L);
            if (mode == Mode.AUTO) escalate(Level.ORANGE, now);
            return true;
        }
        return false;
    }

    /**
     * Blocks bot-farm shared password registration: if >= 3 distinct IPs try registering
     * with the same pw_fp within 180s (or it is in bot_signatures), quarantine and escalate to ORANGE.
     */
    public synchronized boolean checkAndNoteRegistrationPwFp(String pwFp, String ip, long now) {
        if (pwFp == null || pwFp.isBlank()) return true;
        if (botPwFps.contains(pwFp) || quarantinedPwFps.isBlocked(pwFp, now)) {
            if (mode == Mode.AUTO) escalate(Level.ORANGE, now);
            return false;
        }
        Map<String, Long> map = pwFpCluster.computeIfAbsent(pwFp, k -> new ConcurrentHashMap<>());
        map.entrySet().removeIf(e -> now - e.getValue() > 180_000L);
        map.put(ip, now);
        if (map.size() >= 3) {
            quarantinedPwFps.block(pwFp, now + 30 * 60_000L);
            if (mode == Mode.AUTO) escalate(Level.ORANGE, now);
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ pre-login & escalation

    public synchronized PreLoginDecision checkPreLogin(String name, String ip, boolean registered,
                                                       int onlineCount, int pendingUnauthCount,
                                                       boolean sameJoin, long now) {
        AuthConfig.AntiBot c = this.cfg;
        if (!c.enabled || mode == Mode.OFF) return PreLoginDecision.ALLOWED;
        if (registered || isAllowOnce(name)) return PreLoginDecision.ALLOWED;

        String sub = subnet24(ip);
        if (!sameJoin) {
            recordNewJoin(ip, sub, name, now, onlineCount);
        }

        Level cur = this.level;
        if (cur.ordinal() >= Level.ORANGE.ordinal()) {
            if (subnetBlocks.isBlocked(sub, now)) {
                blockedSubnet++;
                blockedPreLogin++;
                int waitSec = (int) Math.max(1, (subnetBlocks.remainingMillis(sub, now) + 999) / 1000);
                return new PreLoginDecision(PreLoginAction.SUBNET_BLOCKED, waitSec);
            }

            if (c.reconnectGateEnabled) {
                String ticketKey = ip + "|" + name.toLowerCase(Locale.ROOT);
                ReconnectTicket ticket = reconnectTickets.get(ticketKey);
                if (ticket == null || now > ticket.expiresAtMs()) {
                    reconnectTickets.put(ticketKey, new ReconnectTicket(
                            now + c.reconnectMinWaitMs,
                            now + c.reconnectWindowMs));
                    blockedReconnect++;
                    blockedPreLogin++;
                    return new PreLoginDecision(PreLoginAction.RECONNECT_REQUIRED,
                            Math.max(2, (c.reconnectMinWaitMs + 999) / 1000));
                }
                if (now < ticket.notBeforeMs()) {
                    blockedReconnect++;
                    blockedPreLogin++;
                    return new PreLoginDecision(PreLoginAction.RECONNECT_REQUIRED,
                            Math.max(1, (int) ((ticket.notBeforeMs() - now + 999) / 1000)));
                }
            }

            if (cur == Level.RED && !hasRecentStatusPing(ip, now)) {
                // In RED lockdown require either SLP ping or an already-aged reconnect ticket
                String ticketKey = ip + "|" + name.toLowerCase(Locale.ROOT);
                ReconnectTicket ticket = reconnectTickets.get(ticketKey);
                if (ticket == null || now < ticket.notBeforeMs()) {
                    blockedPreLogin++;
                    return new PreLoginDecision(PreLoginAction.RED_GATE, 5);
                }
            }

            int cap = cur == Level.RED ? c.maxPendingUnauthRed : c.maxPendingUnauthOrange;
            if (pendingUnauthCount >= cap) {
                blockedQueue++;
                blockedPreLogin++;
                return new PreLoginDecision(PreLoginAction.QUEUE_FULL, 10);
            }
        } else {
            if (pendingUnauthCount >= c.maxPendingUnauthNormal) {
                blockedQueue++;
                blockedPreLogin++;
                return new PreLoginDecision(PreLoginAction.QUEUE_FULL, 5);
            }
        }
        return PreLoginDecision.ALLOWED;
    }

    private void recordNewJoin(String ip, String sub, String name, long now, int onlineCount) {
        AuthConfig.AntiBot c = this.cfg;
        prune(recentNewJoins, now, 20_000L);
        recentNewJoins.addLast(now);
        prune(recentNewJoins120s, now, 120_000L);
        recentNewJoins120s.addLast(now);

        Deque<Long> subQ = subnetNewJoins.computeIfAbsent(sub, k -> new ArrayDeque<>());
        synchronized (subQ) {
            prune(subQ, now, 60_000L);
            subQ.addLast(now);
        }

        boolean suspicious = isSuspiciousRandomNick(name) || !hasRecentStatusPing(ip, now);
        if (suspicious) {
            prune(recentSuspiciousJoins, now, 30_000L);
            recentSuspiciousJoins.addLast(now);
        }

        if (mode != Mode.AUTO) return;

        int joins20s = recentNewJoins.size();
        int joins10s = countSince(recentNewJoins, now - 10_000L);
        int joins120s = recentNewJoins120s.size();
        int susp30s = countSince(recentSuspiciousJoins, now - 30_000L);
        int yellowLimit = Math.max(c.yellowThresholdMin, (int) Math.round(onlineCount * c.yellowOnlineRatio));
        int orangeLimit = Math.max(c.orangeThresholdMin, (int) Math.round(onlineCount * c.orangeOnlineRatio));
        int slowWaveLimit = Math.max(20, (int) Math.round(onlineCount * 0.6));

        if (joins10s >= c.redThresholdPer10s) {
            escalate(Level.RED, now);
        } else if ((joins20s >= orangeLimit && susp30s >= Math.max(4, joins20s / 2))
                || (joins120s >= slowWaveLimit && susp30s >= 4)) {
            escalate(Level.ORANGE, now);
        } else if (joins20s >= yellowLimit || susp30s >= 4) {
            escalate(Level.YELLOW, now);
        }
    }

    public CaptchaKind requiredCaptcha(String name, String ip, int riskScore, boolean registered) {
        AuthConfig.AntiBot c = this.cfg;
        if (!c.enabled || mode == Mode.OFF || registered) return CaptchaKind.NONE;
        if (consumeAllowOnce(name)) return CaptchaKind.NONE;
        Level cur = level();
        return switch (cur) {
            case GREEN -> riskScore >= c.riskCaptchaThreshold ? CaptchaKind.GUI : CaptchaKind.NONE;
            case YELLOW -> riskScore >= c.riskCaptchaThreshold ? CaptchaKind.MAP : CaptchaKind.GUI;
            case ORANGE, RED -> CaptchaKind.MAP;
        };
    }

    public synchronized void recordCaptchaPass(String ip, long now) {
        captchaPassed++;
        recordOutcome(true, now);
    }

    public synchronized void recordCaptchaFail(String ip, long now) {
        captchaFailed++;
        recordOutcome(false, now);
        AuthConfig.AntiBot c = this.cfg;
        prune(recentCaptchaFails, now, 20_000L);
        recentCaptchaFails.addLast(now);

        String sub = subnet24(ip);
        attackSubnets.merge(sub, 1, Integer::sum);
        Deque<Long> sf = subnetFails.computeIfAbsent(sub, k -> new ArrayDeque<>());
        synchronized (sf) {
            prune(sf, now, 120_000L);
            sf.addLast(now);
            if (sf.size() >= c.subnetFailLimit) {
                subnetBlocks.block(sub, now + c.subnetBlockMinutes * 60_000L);
            }
        }

        if (mode == Mode.AUTO && recentCaptchaFails.size() >= 6) {
            escalate(Level.ORANGE, now);
        }
    }

    public synchronized void recordLimboAbandon(String ip, long now) {
        recordOutcome(false, now);
    }

    private void recordOutcome(boolean pass, long now) {
        recentOutcomes.addLast(pass);
        while (recentOutcomes.size() > 8) recentOutcomes.pollFirst();
        if (mode == Mode.AUTO && recentOutcomes.size() >= 8) {
            int fails = 0;
            for (boolean b : recentOutcomes) if (!b) fails++;
            if (fails >= 5) escalate(Level.ORANGE, now);
        }
    }

    /**
     * Periodic tick (once per second). Escalates to RED on TPS collapse during
     * an active attack and steps down {@code RED -> ORANGE -> YELLOW -> GREEN}
     * after quiet cooldowns. Returns an attack summary if an ORANGE/RED wave
     * just returned to GREEN, otherwise null.
     */
    public synchronized String tick(int onlineCount, double approxTps, long now) {
        AuthConfig.AntiBot c = this.cfg;
        if (!c.enabled || mode == Mode.OFF) {
            level = Level.GREEN;
            return null;
        }
        prune(recentNewJoins, now, 20_000L);
        prune(recentSuspiciousJoins, now, 30_000L);
        prune(recentCaptchaFails, now, 20_000L);

        if (mode == Mode.AUTO) {
            if (level == Level.ORANGE && approxTps > 0 && approxTps < 15.0) {
                escalate(Level.RED, now);
            }
            long cooldownMs = c.cooldownSeconds * 1000L;
            if (level != Level.GREEN && (now - lastEscalationMs) >= cooldownMs
                    && recentCaptchaFails.isEmpty() && recentNewJoins.size() < Math.max(4, c.yellowThresholdMin / 2)) {
                Level prev = level;
                level = switch (level) {
                    case RED -> Level.ORANGE;
                    case ORANGE -> Level.YELLOW;
                    case YELLOW, GREEN -> Level.GREEN;
                };
                lastEscalationMs = now;
                if (level == Level.GREEN && prev.ordinal() >= Level.YELLOW.ordinal() && attackStartedMs > 0L) {
                    return finishAttackReport(now);
                }
            }
        }

        // Cleanup old maps periodically
        if (statusPings.size() > 2000) {
            statusPings.entrySet().removeIf(e -> now - e.getValue() > 180_000L);
        }
        if (reconnectTickets.size() > 4000) {
            reconnectTickets.entrySet().removeIf(e -> now > e.getValue().expiresAtMs());
        }
        subnetBlocks.cleanup(now);
        return null;
    }

    private void escalate(Level target, long now) {
        if (target.ordinal() > this.level.ordinal()) {
            this.level = target;
            if (target.ordinal() >= Level.ORANGE.ordinal() && this.attackStartedMs == 0L) {
                this.attackStartedMs = now;
            }
        }
        this.lastEscalationMs = now;
    }

    private String finishAttackReport(long now) {
        long durSec = Math.max(1L, (now - attackStartedMs) / 1000L);
        String topSubnets = topSubnetsText(3);
        String report = String.format(Locale.ROOT,
                "Атака отражена (%dс): отбито pre-login=%d (reconnect=%d, queue=%d, subnet=%d), капча pass=%d / fail=%d%s",
                durSec, blockedPreLogin, blockedReconnect, blockedQueue, blockedSubnet,
                captchaPassed, captchaFailed,
                topSubnets.isEmpty() ? "" : ", топ подсетей: " + topSubnets);
        attackStartedMs = 0L;
        blockedPreLogin = 0;
        blockedReconnect = 0;
        blockedQueue = 0;
        blockedSubnet = 0;
        captchaPassed = 0;
        captchaFailed = 0;
        attackSubnets.clear();
        return report;
    }

    public boolean isQuietModeActive() {
        return cfg.enabled && cfg.quietModeInAttack && level().ordinal() >= Level.ORANGE.ordinal();
    }

    public String statusSummary(int pendingUnauthCount) {
        return String.format(Locale.ROOT,
                "Уровень: %s (режим: %s) | новых за 20с: %d | провалов капчи за 20с: %d | в лимбе: %d | отбито: %d (reconnect=%d, queue=%d, subnet=%d)",
                level(), mode, recentNewJoins.size(), recentCaptchaFails.size(), pendingUnauthCount,
                blockedPreLogin, blockedReconnect, blockedQueue, blockedSubnet);
    }

    private String topSubnetsText(int limit) {
        if (attackSubnets.isEmpty()) return "";
        List<Map.Entry<String, Integer>> list = new ArrayList<>(attackSubnets.entrySet());
        list.sort(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed());
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, list.size()); i++) {
            parts.add(list.get(i).getKey() + "(" + list.get(i).getValue() + ")");
        }
        return String.join(", ", parts);
    }

    private static void prune(Deque<Long> q, long now, long windowMs) {
        while (!q.isEmpty() && now - q.peekFirst() > windowMs) {
            q.pollFirst();
        }
    }

    private static int countSince(Deque<Long> q, long cutoff) {
        int c = 0;
        for (Long ts : q) {
            if (ts >= cutoff) c++;
        }
        return c;
    }
}
