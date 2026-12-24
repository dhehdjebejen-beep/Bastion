package dev.bastionauth.core;

import com.mojang.authlib.GameProfile;
import dev.bastionauth.BastionAuth;
import dev.bastionauth.config.AuthConfig;
import dev.bastionauth.crypto.PasswordHasher;
import dev.bastionauth.crypto.Secrets;
import dev.bastionauth.db.Database;
import dev.bastionauth.db.UserRecord;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.s2c.play.ClearTitleS2CPacket;
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleS2CPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Heart of the mod: connection gating, the register/login state machine,
 * brute-force limits and IP-bound session resume.
 *
 * <p>
 * Threading model: game state is only touched on the server thread; all
 * Argon2 hashing and SQLite access happens on a small bounded worker pool so
 * expensive operations can never stall the tick loop. Results hop back to the
 * server thread via {@link MinecraftServer#execute}.
 */
public final class AuthManager {
    private static final Set<String> BUILTIN_COMMAND_WHITELIST = Set.of("register", "reg", "login", "l",
            "соглашение", "2fa", "капча", "captcha");
    /**
     * A lock this far in the future is the citizen's own panic lock, not a
     * brute-force timeout.
     */
    private static final long PANIC_LOCK_MS = 3650L * 24 * 60 * 60 * 1000;
    private static final String DEFAULT_NAME_REGEX = "^[A-Za-z0-9_]{3,16}$";
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
            .withZone(ZoneId.systemDefault());

    /**
     * A resumable session: the IP it was opened from and the
     * client profile (brand + client options) — see {@link #sessionMatches}.
     */
    public record Session(String ipHmac, long expiresAt, String profile) {
    }

    private record PendingIp(String ip, long atMillis) {
    }

    private final MinecraftServer server;
    private final Path configFile;
    private final Secrets secrets;
    private final Database db;
    private final PasswordHasher hasher;
    private final PasswordPolicy policy;
    private final ThreadPoolExecutor executor;
    private final ThreadPoolExecutor fingerprintWorker;
    private final AtomicInteger skippedFingerprints = new AtomicInteger();
    private final LinkScorerV2 scorer;
    private final SessionHandovers handovers = new SessionHandovers();
    private final TwoFactor twoFactor;
    private final Codeword codeword;

    private volatile AuthConfig cfg;
    private volatile Pattern namePattern;
    private volatile RateLimiters.SlidingWindow joinThrottle;
    private volatile RateLimiters.SlidingWindow ipFailWindow;
    private final RateLimiters.DualWindowRegistrationLimiter ipRegRateLimiter = new RateLimiters.DualWindowRegistrationLimiter(
            true, 2, 10 * 60_000L, 3, 60 * 60_000L);
    private final RateLimiters.TempBlocks ipBlocks = new RateLimiters.TempBlocks();
    private final AntiEvasionQuarantine evasionQuarantine = new AntiEvasionQuarantine();

    private final ConcurrentHashMap<UUID, PlayerAuthState> states = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();
    /**
     * Which accounts joined from which address lately. See
     * {@link AddressSightings}.
     */
    private final AddressSightings addressSightings = new AddressSightings();
    /**
     * Operators who chose to type the password every time (op_prefs.strict_login).
     */
    private final java.util.Set<UUID> strictOps = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, String> nameCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, PendingIp> pendingIps = new ConcurrentHashMap<>();
    /**
     * Players whose plugin-channel list is due to be captured (uuid -> server
     * tick).
     */
    private final ConcurrentHashMap<UUID, Long> channelCaptureDue = new ConcurrentHashMap<>();
    /**
     * Last "packet dropped" debug line per player, so the log is not flooded by a
     * spamming client.
     */
    private final ConcurrentHashMap<UUID, Long> lastDropLogNanos = new ConcurrentHashMap<>();

    private long tickCounter;
    private final AntiBotManager antiBot;

    public AuthManager(MinecraftServer server, Path configFile, AuthConfig cfg, Secrets secrets, Database db)
            throws SQLException {
        this.server = server;
        this.configFile = configFile;
        this.cfg = cfg;
        this.secrets = secrets;
        this.db = db;
        this.scorer = new LinkScorerV2(db);
        this.fingerprintWorker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(Math.max(64, cfg.hashing.maxQueuedOperations)), r -> {
                    Thread t = new Thread(r, "BastionAuth-Fingerprints");
                    t.setDaemon(true);
                    return t;
                });
        this.hasher = new PasswordHasher(secrets, cfg.hashing.usePepper,
                new PasswordHasher.Params(cfg.hashing.memoryKib, cfg.hashing.iterations, cfg.hashing.parallelism),
                cfg.hashing.legacyPepperFallback);
        this.policy = new PasswordPolicy(cfg.passwordRules, PasswordPolicy.loadBundledCommonPasswords());
        this.twoFactor = new TwoFactor(db, secrets, cfg.twoFactor.window, cfg.twoFactor.backupCodes);
        this.codeword = new Codeword(db, hasher, cfg.codeword.unlockMinutes);
        this.namePattern = compileNameRegex(cfg.general.usernameRegex);
        this.antiBot = new AntiBotManager(cfg.antiBot);
        this.antiBot.loadSignatures(db.loadBotSignatures());
        rebuildLimiters(cfg);
        this.nameCache.putAll(db.allNames());
        db.pruneAudit(System.currentTimeMillis() - 90L * 24 * 60 * 60 * 1000);

        // Restore resumable sessions saved at the previous shutdown, so players
        // stay logged in across a restart (still IP-bound and TTL-limited).
        long nowMs = System.currentTimeMillis();
        db.pruneSessions(nowMs);
        db.pruneHandovers(nowMs);
        for (String id : db.strictOpUuids()) {
            try {
                strictOps.add(UUID.fromString(id));
            } catch (IllegalArgumentException ignored) {
            }
        }
        for (Database.SessionRow row : db.loadSessions()) {
            try {
                sessions.put(UUID.fromString(row.uuid()), new Session(row.ipHmac(), row.expiresAt(), row.profile()));
            } catch (IllegalArgumentException ignored) {
            }
        }
        // Who logged in from where within a session's lifetime, so a restart
        // does not make a shared address look private again.
        for (Database.RecentLogin row : db.recentLogins(nowMs - 2 * cfg.session.ttlMinutes * 60_000L)) {
            try {
                addressSightings.note(row.ipHmac(), UUID.fromString(row.uuid()), row.at());
            } catch (IllegalArgumentException ignored) {
            }
        }

        AtomicInteger threadNo = new AtomicInteger();
        int threads = cfg.hashing.maxConcurrentHashes;
        this.executor = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(cfg.hashing.maxQueuedOperations),
                r -> {
                    Thread t = new Thread(r, "BastionAuth-Worker-" + threadNo.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
    }

    /**
     * Whether a stored session may log this connection in without a password.
     * The IP alone was the whole key — and behind a mobile carrier's NAT, or in
     * a dormitory, the IP belongs to dozens of strangers, any of whom could
     * type the name of someone who left in the last six hours and walk into
     * their account on an offline-mode server. The session now also has to
     * come from the same client install: the same brand, language and main
     * hand, and at most one everyday setting changed (render distance, skin
     * parts, particles, chat) — see {@link DeviceFingerprint#sessionProfile}.
     * A session saved by an older build has no such profile and asks for the
     * password once.
     */
    static boolean sessionMatches(Session session, String ipHmac, String profile, long now) {
        return sessionMatches(session, ipHmac, profile, now, DeviceFingerprint.SESSION_CHANGES_ALLOWED);
    }

    static boolean sessionMatches(Session session, String ipHmac, String profile, long now, int changesAllowed) {
        if (session == null || session.expiresAt() <= now)
            return false;
        if (!constantTimeEquals(session.ipHmac(), ipHmac))
            return false;
        return DeviceFingerprint.sessionProfileMatches(session.profile(), profile, changesAllowed);
    }

    /**
     * Whether the address of a waiting session is shared: another account was
     * seen there since the session was stored ({@code ttl} before it expires)
     * or in the same span before that, while its owner was still playing.
     * Pure over the sightings; unit-tested.
     */
    static boolean addressShared(AddressSightings seen, Session session, UUID self, long ttlMs) {
        return session != null && seen.sharedSince(session.ipHmac(), self, session.expiresAt() - 2 * ttlMs);
    }

    private static Pattern compileNameRegex(String regex) {
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            BastionAuth.LOGGER.warn("Invalid usernameRegex '{}', falling back to default", regex);
            return Pattern.compile(DEFAULT_NAME_REGEX);
        }
    }

    private void rebuildLimiters(AuthConfig cfg) {
        this.joinThrottle = new RateLimiters.SlidingWindow(60_000L, cfg.bruteForce.maxJoinsPerIpPerMinute);
        this.ipFailWindow = new RateLimiters.SlidingWindow(cfg.bruteForce.ipFailureWindowMinutes * 60_000L,
                cfg.bruteForce.ipMaxFailures);
        this.ipRegRateLimiter.reconfigure(
                cfg.bruteForce.ipRegisterRateLimitEnabled,
                cfg.bruteForce.maxRegistrationsPerIpShort,
                cfg.bruteForce.registrationShortWindowMinutes * 60_000L,
                cfg.bruteForce.maxRegistrationsPerIpLong,
                cfg.bruteForce.registrationLongWindowMinutes * 60_000L);
    }

    public void shutdown() {
        for (PlayerAuthState st : states.values()) {
            if (st.authenticated && !st.quarantined) finishObservation(server.getPlayerManager().getPlayer(st.uuid), st);
        }
        executor.shutdown();
        fingerprintWorker.shutdown();
        try {
            if (!fingerprintWorker.awaitTermination(10, TimeUnit.SECONDS)) {
                fingerprintWorker.shutdownNow();
                fingerprintWorker.awaitTermination(5, TimeUnit.SECONDS);
            }
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            fingerprintWorker.shutdownNow();
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        // Persist a clean snapshot of resumable sessions before closing: every
        // player still authenticated at shutdown, plus sessions of players who
        // left earlier. On next start they can resume from the same IP within TTL.
        AuthConfig cfg = this.cfg;
        if (cfg.session.enabled) {
            db.clearSessions();
            long expiry = System.currentTimeMillis() + cfg.session.ttlMinutes * 60_000L;
            for (PlayerAuthState st : states.values()) {
                if (st.authenticated && !st.quarantined)
                    db.saveSession(st.uuid.toString(), secrets.ipHmac(st.ip), expiry, st.deviceProfile);
            }
            sessions.forEach((uuid, s) -> db.saveSession(uuid.toString(), s.ipHmac(), s.expiresAt(), s.profile()));
        }
        states.keySet().forEach(DeviceFingerprint::forget);
        channelCaptureDue.clear();
        db.close();
    }

    // ------------------------------------------------------------------
    // Queries used by mixins and events
    // ------------------------------------------------------------------

    /**
     * True while the player must stay frozen (not yet authenticated). A
     * player without a state has not been through {@link #onJoin} yet —
     * vanilla is still inside {@code onPlayerConnect}, sending the command
     * tree and processing the first packets — and is frozen too. Answering
     * "not blocked" for that window handed an impostor under an operator's
     * name the operator's full command tree before any password.
     */
    public boolean isBlocked(ServerPlayerEntity player) {
        PlayerAuthState st = states.get(player.getUuid());
        return st == null || !st.authenticated || st.quarantined;
    }

    public boolean isBlockItemPickup() {
        return cfg.protection.blockItemPickup;
    }

    public boolean isCommandWhitelisted(String fullCommand) {
        String cmd = fullCommand.startsWith("/") ? fullCommand.substring(1) : fullCommand;
        int space = cmd.indexOf(' ');
        String root = (space >= 0 ? cmd.substring(0, space) : cmd).toLowerCase(Locale.ROOT);
        if (BUILTIN_COMMAND_WHITELIST.contains(root))
            return true;
        for (String extra : cfg.protection.extraCommandWhitelist) {
            if (root.equalsIgnoreCase(extra))
                return true;
        }
        return false;
    }

    public void warnCommandBlocked(ServerPlayerEntity player) {
        rateLimitedWarn(player, "command.blocked");
    }

    /**
     * Context-aware hint when an unauthenticated player types a blocked or
     * incomplete command. Prevents the /reg <-> /login loop where a newcomer
     * typing /reg with one password was told to use /login.
     */
    public void warnSyntaxOrBlocked(ServerPlayerEntity player, String root) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null)
            return;
        long now = System.nanoTime();
        if (now - st.lastWarnNanos < 1_000_000_000L && st.lastWarnNanos != 0)
            return;
        st.lastWarnNanos = now;
        boolean registered = nameCache.containsKey(st.name.toLowerCase(Locale.ROOT));
        if ("reg".equals(root) || "register".equals(root)) {
            ChatGate.say(player, text(registered ? "register.already" : "register.syntax"), false);
            return;
        }
        if ("login".equals(root) || "l".equals(root)) {
            ChatGate.say(player, text(registered ? "mustLogin" : "login.notRegistered"), false);
            return;
        }
        ChatGate.say(player, text(registered ? "command.blocked" : "register.syntax"), false);
    }

    public void warnChatBlocked(ServerPlayerEntity player) {
        rateLimitedWarn(player, "chat.blocked");
    }

    private void rateLimitedWarn(ServerPlayerEntity player, String key) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null)
            return;
        long now = System.nanoTime();
        if (now - st.lastWarnNanos < 1_000_000_000L && st.lastWarnNanos != 0)
            return;
        st.lastWarnNanos = now;
        ChatGate.say(player, text(key), false);
    }

    /**
     * Called from the movement-packet mixin (netty thread). Cancels client
     * drift by scheduling a single snap-back teleport on the server thread.
     */
    public void onMovePacket(ServerPlayerEntity player) {
        onMovePacket(player, null);
    }

    /**
     * As above, comparing what the client says it did. The server never applies
     * a frozen player's movement, so its own position never drifts — measuring
     * that against the anchor (all the old check did) could not see a client
     * that had walked away. A client reporting itself off the anchor is pulled
     * back; otherwise it is the walk the owner saw being snapped back after the
     * password, which BastionAC read as a 22-block jump.
     */
    public void onMovePacket(ServerPlayerEntity player,
            net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket packet) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || st.authenticated)
            return;
        if (packet != null && packet.changesPosition()) {
            double cx = packet.getX(st.x) - st.x, cy = packet.getY(st.y) - st.y, cz = packet.getZ(st.z) - st.z;
            if (cx * cx + cy * cy + cz * cz > 0.0225) {
                if (!st.snapPending.compareAndSet(false, true))
                    return;
                server.execute(() -> {
                    st.snapPending.set(false);
                    if (st.authenticated || states.get(st.uuid) != st)
                        return;
                    ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
                    if (p != null)
                        p.networkHandler.requestTeleport(st.x, st.y, st.z, st.yaw, st.pitch);
                });
                return;
            }
        }
        if (!st.snapPending.compareAndSet(false, true))
            return;
        server.execute(() -> {
            st.snapPending.set(false);
            if (st.authenticated || states.get(st.uuid) != st)
                return;
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
            if (p == null)
                return;
            double dx = p.getX() - st.x;
            double dy = p.getY() - st.y;
            double dz = p.getZ() - st.z;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > 256 * 256) {
                // The server itself moved the player (portal, /tp) — re-anchor there.
                st.anchor(p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch());
            } else if (distSq > 0.0225) {
                p.networkHandler.requestTeleport(st.x, st.y, st.z, st.yaw, st.pitch);
            }
        });
    }

    // ------------------------------------------------------------------
    // Connection gate (PlayerManager#checkCanJoin mixin, server thread)
    // ------------------------------------------------------------------

    public Text checkCanJoin(SocketAddress address, GameProfile profile) {
        AuthConfig cfg = this.cfg;
        String name = profile.name();
        String ip = ipOf(address);
        long now = System.currentTimeMillis();

        if (name == null || !namePattern.matcher(name).matches()) {
            return text("join.denied.badName");
        }
        if (isBlockedNickname(name, cfg)) {
            BastionAuth.LOGGER.info("Join of {} refused: blocked/reserved nickname ({})", name, Secrets.maskIp(ip));
            return text("join.denied.blockedName");
        }
        String registeredExact = nameCache.get(name.toLowerCase(Locale.ROOT));
        if (registeredExact != null && cfg.general.enforceExactNameCase && !registeredExact.equals(name)) {
            return text("join.denied.caseMismatch", registeredExact);
        }
        // The name is already online. From the SAME address this is the same
        // person whose link dropped: their old socket has not timed out yet
        // (vanilla notices after ~30 s of silence) and refusing them meant
        // "already on the server" on every retry, each retry also spending a
        // join-throttle token. Let vanilla replace the ghost instead (it kicks
        // the old connection and waits for it to go). From a DIFFERENT
        // address the refusal stays: that is the impostor trying to kick a
        // live player, authenticated or still typing their password.
        for (ServerPlayerEntity online : server.getPlayerManager().getPlayerList()) {
            if (!online.getGameProfile().name().equalsIgnoreCase(name))
                continue;
            PlayerAuthState st = states.get(online.getUuid());
            boolean sameAddress = st != null && st.ip.equals(ip);
            if (!sameAddress)
                return text("join.denied.online");
            BastionAuth.LOGGER.info("{} reconnected from {} while the old connection lingers — replacing it",
                    name, Secrets.maskIp(ip));
        }
        // Vanilla asks twice per join (login-phase verify, then again when the
        // configuration phase hands over). The second ask for the same
        // profile from the same address within a few seconds is the same
        // join and must not cost a second throttle token. The identity checks
        // above run first on purpose: a refusal costs nothing, so a player
        // hammering "connect" is not throttled on top of being refused.
        PendingIp prior = pendingIps.get(profile.id());
        boolean sameJoin = prior != null && prior.ip().equals(ip) && now - prior.atMillis() < 10_000L;
        if (!sameJoin && !joinThrottle.tryAcquire(ip, now)) {
            BastionAuth.LOGGER.info("Join throttled for {} from {}", name, Secrets.maskIp(ip));
            return text("join.denied.throttle");
        }
        boolean registered = nameCache.containsKey(name.toLowerCase(Locale.ROOT));
        int pendingUnauth = 0;
        for (PlayerAuthState ps : states.values()) {
            if (!ps.authenticated) pendingUnauth++;
        }
        AntiBotManager.PreLoginDecision ab = antiBot.checkPreLogin(
                name, ip, registered, server.getCurrentPlayerCount(), pendingUnauth, sameJoin, now);
        if (ab.action() != AntiBotManager.PreLoginAction.ALLOW) {
            return switch (ab.action()) {
                case RECONNECT_REQUIRED -> text("antibot.reconnect", ab.waitSeconds());
                case QUEUE_FULL -> text("antibot.queueFull", ab.waitSeconds());
                case SUBNET_BLOCKED -> text("antibot.subnetBlocked", ab.waitSeconds());
                case RED_GATE -> text("antibot.redGate", ab.waitSeconds());
                default -> text("antibot.reconnect", ab.waitSeconds());
            };
        }
        if (cfg.bruteForce.blockJoinsFromBlockedIp && ipBlocks.isBlocked(secrets.ipHmac(ip), now)) {
            return text("join.denied.ipBlocked");
        }
        if (isBindableIp(ip)) {
            String ipHmac = secrets.ipHmac(ip);
            Database.IpBanRow ban = ipBanOf(ipHmac, now);
            if (ban != null) {
                BastionAuth.LOGGER.info("Join of {} refused: address banned ({})", name, Secrets.maskIp(ip));
                return ipBanScreen(ban);
            }
            Text denied = checkAntiEvasionQuarantine(profile, ip, ipHmac, now, cfg);
            if (denied != null) {
                return denied;
            }
        }
        pendingIps.put(profile.id(), new PendingIp(ip, now));
        return null;
    }

    private Text checkAntiEvasionQuarantine(GameProfile profile,
                                            String ip, String ipHmac, long now, AuthConfig cfg) {
        if (cfg.antiEvasion == null || !cfg.antiEvasion.enabled || ipHmac == null) return null;
        syncRecentVanillaCheatBans(now, cfg.antiEvasion);
        List<AntiEvasionQuarantine.Entry> active = evasionQuarantine.activeForIp(ipHmac, now);
        if (active.isEmpty()) return null;

        String name = profile.name();
        boolean isOp = false;
        try {
            var entry = new net.minecraft.server.PlayerConfigEntry(profile.id(), name);
            isOp = server.getPlayerManager().isOperator(entry);
        } catch (Throwable ignored) {
        }
        if (isOp) return null;

        try {
            UserRecord user = db.getByNameLower(name.toLowerCase(Locale.ROOT));
            String id = user == null ? profile.id().toString() : user.uuid();
            return networkDenial(id, name, ip, ipHmac, user == null ? 0 : user.createdAt(), now, active);
        } catch (SQLException e) {
            BastionAuth.LOGGER.warn("Cannot read quarantine account", e);
            return null;
        }
    }

    private AntiEvasionQuarantine.LinkMatch linkMatch(String id, String banned) {
        try {
            var row = db.requireLinkRead(id, banned);
            return row == null ? AntiEvasionQuarantine.LinkMatch.NONE
                    : new AntiEvasionQuarantine.LinkMatch(row.verdict(), row.scorerVersion() == 2 ? row.bestScore() : 0);
        } catch (SQLException e) {
            BastionAuth.LOGGER.warn("Could not verify quarantine verdict", e);
            return null;
        }
    }

    private Text networkDenial(String id, String name, String ip, String address, long created, long now,
                               List<AntiEvasionQuarantine.Entry> active) {
        if (active.isEmpty() || cfg.linking.shadowV2) return null;
        for (var ban : active) {
            if (id.equals(ban.bannedUuid())) continue;
            int df = db.addressFrequency(address, id, ban.bannedUuid());
            var action = AntiEvasionQuarantine.decide(ban, now, address, df, created, false,
                    linkMatch(id, ban.bannedUuid()), LinkScorerV2.Score.ZERO, cfg.antiEvasion);
            if (action == AntiEvasionQuarantine.Action.A) return quarantineCase(id, name, ip, ban, action, now);
        }
        return null;
    }

    private Text quarantineCase(String id, String name, String ip, AntiEvasionQuarantine.Entry ban,
                                AntiEvasionQuarantine.Action path, long now) {
        String code = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        long mins = Math.max(1, (ban.remainingMillis(now) + 59_999) / 60_000);
        db.audit(now, "EVASION_QUARANTINE_DENY", id, name, Secrets.maskIp(ip),
                "case=" + code + " path=" + path + " banned=" + ban.bannedUuid() + " mins=" + mins);
        BastionAuth.LOGGER.warn("[ANTI-EVASION] {}: {} / {} ({}, {} min)", code, name, ban.bannedName(), path, mins);
        server.execute(() -> notifyStaff(text("admin.links.quarantine", name, ban.bannedName(), path, mins, code)));
        return text("join.denied.quarantineCase", mins, code);
    }

    private void notifyStaff(Text message) {
        for (var p : server.getPlayerManager().getPlayerList()) {
            if (!isBlocked(p) && isOperator(p)) ChatGate.say(p, message, false);
        }
    }

    /** Pulls recent vanilla /ban cheat/evasion entries into the in-memory quarantine. */
    private void syncRecentVanillaCheatBans(long now, AuthConfig.AntiEvasionSection ae) {
        if (server == null || ae == null) return;
        long windowMs = Math.max(1L, ae.quarantineMinutes) * 60_000L;
        List<AntiEvasionQuarantine.Entry> vanilla = new ArrayList<>();
        try {
            for (var entry : server.getPlayerManager().getUserBanList().values()) {
                var key = entry.getKey();
                if (key == null || key.id() == null) continue;
                var created = entry.getCreationDate();
                if (created == null) continue;
                long createdAt = created.getTime();
                if (now - createdAt > windowMs || createdAt > now + 60_000L) continue;
                var expiry = entry.getExpiryDate();
                if (expiry != null && expiry.getTime() <= now) continue;
                String reason = entry.getReason();
                if (!AntiEvasionQuarantine.isCheatOrEvasionReason(reason, ae.cheatBanKeywords)) continue;
                String bannedUuid = key.id().toString();
                for (Database.IpRow row : db.ipHistoryOf(bannedUuid)) {
                    if (row.ipHmac() != null && (row.lastSeen() <= 0 || now - row.lastSeen() <= 24L * 3_600_000L)) {
                        long duration = expiry == null ? windowMs : Math.min(windowMs, expiry.getTime() - createdAt);
                        vanilla.add(new AntiEvasionQuarantine.Entry(row.ipHmac(), bannedUuid, key.name(), reason,
                                createdAt, createdAt + duration));
                    }
                }
            }
        } catch (RuntimeException e) {
            vanilla.clear();
            BastionAuth.LOGGER.warn("Could not refresh vanilla quarantine", e);
        }
        evasionQuarantine.replaceVanilla(vanilla);
    }

    /**
     * Arms IP quarantine after a cheat or evasion ban issued by BastionAC.
     * Safe to invoke from the server thread; DB IP fallback covers offline bans.
     */
    public void notifyCheatBan(String uuid, String name, String rawIpOrNull, long quarantineMinutes, String reason) {
        AuthConfig cfg = this.cfg;
        if (cfg.antiEvasion == null || !cfg.antiEvasion.enabled || uuid == null || uuid.isBlank()) return;
        long mins = quarantineMinutes > 0 ? quarantineMinutes : cfg.antiEvasion.quarantineMinutes;
        if (mins <= 0) return;
        long now = System.currentTimeMillis();
        long durationMs = mins * 60_000L;
        java.util.Set<String> ipHmacs = new java.util.LinkedHashSet<>();
        if (isBindableIp(rawIpOrNull)) {
            ipHmacs.add(secrets.ipHmac(rawIpOrNull));
        }
        try {
            long recencyCut = now - 15L * 60_000L;
            List<Database.IpRow> rows = db.ipHistoryOf(uuid);
            for (Database.IpRow row : rows) {
                if (row.ipHmac() != null && row.lastSeen() >= recencyCut) {
                    ipHmacs.add(row.ipHmac());
                }
            }
            if (ipHmacs.isEmpty() && !rows.isEmpty() && rows.get(0).ipHmac() != null) {
                ipHmacs.add(rows.get(0).ipHmac());
            }
        } catch (Throwable ignored) {
        }
        for (String h : ipHmacs) {
            evasionQuarantine.recordBan(h, uuid, name, reason, now, durationMs);
        }
        if (!ipHmacs.isEmpty()) {
            BastionAuth.LOGGER.warn("[ANTI-EVASION] IP quarantine armed for {}m after cheat ban of {} ({} address(es))",
                    mins, name == null ? uuid : name, ipHmacs.size());
            db.audit(now, "EVASION_QUARANTINE_ARMED", uuid, name == null ? "?" : name, null,
                    "minutes=" + mins + " ips=" + ipHmacs.size() + (reason == null ? "" : " reason=" + reason));
        }
    }

    /** Lifts IP quarantine entries created for {@code uuid} (e.g. unban / forgiven false ban). */
    public void clearCheatBan(String uuid) {
        if (uuid == null || uuid.isBlank()) return;
        evasionQuarantine.clearForAccount(uuid);
    }

    static boolean isBlockedNickname(String name, AuthConfig cfg) {
        if (name == null || name.isBlank())
            return true;
        String lower = name.toLowerCase(Locale.ROOT);
        String stripped = lower.replace("_", "");
        String leet = normalizeLeet(lower);
        String leetStripped = leet.replace("_", "");
        List<String> exactList = cfg != null && cfg.general != null && cfg.general.blockedExactNames != null
                ? cfg.general.blockedExactNames
                : AuthConfig.defaultBlockedExactNames();
        for (String exact : exactList) {
            if (exact == null || exact.isBlank())
                continue;
            String t = exact.trim().toLowerCase(Locale.ROOT);
            String tStripped = t.replace("_", "");
            if (lower.equals(t) || stripped.equals(tStripped) || leet.equals(t) || leetStripped.equals(tStripped)) {
                return true;
            }
        }
        List<String> subList = cfg != null && cfg.general != null && cfg.general.blockedNameSubstrings != null
                ? cfg.general.blockedNameSubstrings
                : AuthConfig.defaultBlockedNameSubstrings();
        for (String sub : subList) {
            if (sub == null || sub.isBlank())
                continue;
            String t = sub.trim().toLowerCase(Locale.ROOT);
            String tStripped = t.replace("_", "");
            if (lower.contains(t) || stripped.contains(tStripped) || leet.contains(t)
                    || leetStripped.contains(tStripped)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeLeet(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(switch (c) {
                case '0' -> 'o';
                case '1', '!' -> 'i';
                case '3' -> 'e';
                case '4', '@' -> 'a';
                case '5', '$' -> 's';
                case '7' -> 't';
                default -> c;
            });
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 1.15: address bans and the full address history (owner prior incident)
    // ------------------------------------------------------------------

    private volatile java.util.List<Database.IpBanRow> ipBans = java.util.List.of();

    public void reloadIpBans() {
        ipBans = java.util.List.copyOf(db.activeIpBans(System.currentTimeMillis()));
    }

    /** The ban in force on this address, or null. */
    public Database.IpBanRow ipBanOf(String ipHmac, long now) {
        if (ipHmac == null)
            return null;
        for (Database.IpBanRow b : ipBans) {
            if ((b.expiresAt() == 0 || b.expiresAt() > now) && constantTimeEquals(b.ipHmac(), ipHmac))
                return b;
        }
        return null;
    }

    private static Text ipBanScreen(Database.IpBanRow ban) {
        String until = ban.expiresAt() == 0 ? "навсегда"
                : java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
                        .withZone(java.time.ZoneId.systemDefault())
                        .format(java.time.Instant.ofEpochMilli(ban.expiresAt()));
        String reason = ban.reason() == null || ban.reason().isBlank() ? "не указана" : ban.reason();
        return Text.literal("§c§lВаш IP-адрес заблокирован\n\n§7Срок: §f" + until + "\n§7Причина: §f" + reason);
    }

    /**
     * Bans every address an account was ever seen on, the account offline too.
     * {@code minutes}
     * below 0 is forever. Online players on those addresses are disconnected.
     * Returns a report.
     */
    public String banAddressesOf(String nameOrUuid, long minutes, String reason, String by) {
        try {
            UserRecord user = userOf(nameOrUuid);
            if (user == null)
                return "§cАккаунт §f" + nameOrUuid + " §cне найден.";
            long now = System.currentTimeMillis();
            long expires = minutes < 0 ? 0 : now + minutes * 60_000L;
            java.util.List<Database.IpRow> ips = db.ipHistoryOf(user.uuid());
            if (ips.isEmpty())
                return "§cУ §f" + user.username() + " §cнет ни одного известного адреса.";
            java.util.Set<String> banned = new java.util.HashSet<>();
            for (Database.IpBanRow b : ipBans)
                banned.add(b.ipHmac());
            int added = 0;
            for (Database.IpRow r : ips) {
                if (banned.contains(r.ipHmac()))
                    continue;
                db.addIpBan(r.ipHmac(), r.ip(), user.uuid(), user.username(), reason, by, now, expires);
                added++;
            }
            reloadIpBans();
            int kicked = 0;
            for (ServerPlayerEntity p : java.util.List.copyOf(server.getPlayerManager().getPlayerList())) {
                PlayerAuthState st = states.get(p.getUuid());
                if (st == null || !isBindableIp(st.ip))
                    continue;
                Database.IpBanRow b = ipBanOf(secrets.ipHmac(st.ip), now);
                if (b != null) {
                    p.networkHandler.disconnect(ipBanScreen(b));
                    kicked++;
                }
            }
            db.audit(now, "IP_BAN", user.uuid(), user.username(), null,
                    "by=" + by + " addresses=" + added + " minutes=" + minutes + " reason=" + reason);
            BastionAuth.LOGGER.info("[IPBAN] {} banned {} address(es) of {} ({} min): {}", by, added, user.username(),
                    minutes, reason);
            return "§aЗаблокировано адресов: §f" + added + " §7(аккаунт §f" + user.username() + "§7, всего известно "
                    + ips.size() + ")" + (kicked > 0 ? " §7Отключено игроков: §f" + kicked : "");
        } catch (Exception e) {
            BastionAuth.LOGGER.warn("Address ban failed for {}: {}", nameOrUuid, e.toString());
            return "§cНе удалось заблокировать: " + e.getMessage();
        }
    }

    public String liftAddressBansOf(String nameOrUuid, String by) {
        try {
            UserRecord user = userOf(nameOrUuid);
            if (user == null)
                return "§cАккаунт §f" + nameOrUuid + " §cне найден.";
            int n = db.liftIpBansOf(user.uuid(), System.currentTimeMillis());
            reloadIpBans();
            db.audit(System.currentTimeMillis(), "IP_UNBAN", user.uuid(), user.username(), null,
                    "by=" + by + " lifted=" + n);
            return n == 0 ? "§eУ §f" + user.username() + " §eнет действующих блокировок адресов."
                    : "§aСнято блокировок адресов: §f" + n + " §7(" + user.username() + ")";
        } catch (Exception e) {
            return "§cНе удалось снять: " + e.getMessage();
        }
    }

    /** A registered account by name (any case) or uuid; null when there is none. */
    public UserRecord userOf(String nameOrUuid) throws java.sql.SQLException {
        if (nameOrUuid == null || nameOrUuid.isBlank())
            return null;
        String s = nameOrUuid.trim();
        if (s.length() == 36 && s.charAt(8) == '-') {
            UserRecord byId = db.getByUuid(s);
            if (byId != null)
                return byId;
        }
        return db.getByNameLower(s.toLowerCase(Locale.ROOT));
    }

    /**
     * Staff dossier lines (legacy colour codes): the account, every address, bans
     * in force.
     */
    public java.util.List<String> dossierLines(String nameOrUuid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            UserRecord user = userOf(nameOrUuid);
            if (user == null) {
                out.add("§7Аккаунт не зарегистрирован в авторизации.");
                return out;
            }
            java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
                    .withZone(java.time.ZoneId.systemDefault());
            java.util.function.LongFunction<String> at = ms -> ms <= 0 ? "—"
                    : f.format(java.time.Instant.ofEpochMilli(ms));
            out.add("§7Регистрация: §f" + at.apply(user.createdAt()));
            out.add("§7Последний вход: §f" + at.apply(user.lastLoginAt()));
            out.add("§7Неудачных попыток пароля подряд: §f" + user.failedAttempts()
                    + (user.lockedUntil() > System.currentTimeMillis()
                            ? " §c(заблокирован до " + at.apply(user.lockedUntil()) + ")"
                            : ""));
            long now = System.currentTimeMillis();
            java.util.List<Database.IpRow> ips = db.ipHistoryOf(user.uuid());
            out.add("§7Адреса (" + ips.size() + "):");
            int shown = 0;
            for (Database.IpRow r : ips) {
                if (++shown > 12) {
                    out.add("§8  … и ещё " + (ips.size() - 12));
                    break;
                }
                String addr = r.ip() != null ? "§f" + r.ip()
                        : r.ipMasked() != null ? "§7" + r.ipMasked() + " §8(до 1.15 — только маска)"
                                : "§8скрыт (до 1.15 хранился только отпечаток)";
                String banned = ipBanOf(r.ipHmac(), now) != null ? " §c[бан IP]" : "";
                out.add("  " + addr + banned + " §8" + at.apply(r.firstSeen()) + " → " + at.apply(r.lastSeen())
                        + (r.logins() > 0 ? " §7входов: §f" + r.logins() : ""));
            }
            for (Database.IpBanRow b : ipBans) {
                if (user.uuid().equals(b.uuid())) {
                    out.add("§cБан адресов: §f" + (b.reason() == null ? "" : b.reason()) + " §7(" + b.bannedBy() + ", "
                            + (b.expiresAt() == 0 ? "навсегда" : "до " + at.apply(b.expiresAt())) + ")");
                    break;
                }
            }
        } catch (Exception e) {
            out.add("§cОшибка чтения авторизации: " + e.getMessage());
        }
        return out;
    }

    private static String ipOf(SocketAddress address) {
        if (address instanceof InetSocketAddress inet && inet.getAddress() != null) {
            return inet.getAddress().getHostAddress();
        }
        return "unknown";
    }

    // ------------------------------------------------------------------
    // Join / disconnect lifecycle (server thread)
    // ------------------------------------------------------------------

    public void onJoin(ServerPlayerEntity player) {
        UUID uuid = player.getUuid();
        PendingIp pending = pendingIps.remove(uuid);
        String ip = pending != null ? pending.ip() : "unknown";
        String name = player.getGameProfile().name();

        PlayerAuthState st = new PlayerAuthState(uuid, name, ip);
        // The connection, not the entity: a respawn replaces the entity while
        // the connection stays, and the disconnect handler must still
        // recognise its own state afterwards.
        st.owner = player.networkHandler;
        st.anchor(player.getX(), player.getY(), player.getZ(), player.getYaw(), player.getPitch());
        if (states.put(uuid, st) != null) {
            DeviceFingerprint.forget(uuid);
            channelCaptureDue.remove(uuid);
        }

        // What the handshake, login and configuration phases parked for this connection:
        // the typed server address, launcher-claimed UUID, client brand and declared channels.
        // Claim brand before sessionProfile/record so neither reads "unknown".
        try {
            Object conn = ((dev.bastionauth.mixin.ServerCommonNetworkHandlerAccessor) player.networkHandler)
                    .bastionauth$connection();
            DeviceFingerprint.claimPreLogin(conn, uuid);
            DeviceFingerprint.claimPendingBrand(conn, uuid);
            DeviceFingerprint.claimPendingChannels(conn, uuid);
        } catch (Throwable ignored) {
        }

        boolean registered = nameCache.containsKey(name.toLowerCase(Locale.ROOT));
        long now = System.currentTimeMillis();
        AuthConfig cfg = this.cfg;
        String ipHmac = isBindableIp(ip) ? secrets.ipHmac(ip) : null;

        st.handovers = handovers.join(uuid.toString(), ipHmac, DeviceFingerprint.subnetOf(ip),
                evasionQuarantine.active(ipHmac, now).keySet(), now);
        DeviceFingerprint.PreLogin pl = DeviceFingerprint.preLoginOf(uuid);
        st.protocol = DeviceFingerprint.clientProtocol(uuid, pl);
        String hsHost = pl == null ? "" : pl.host();
        int hsProto = st.protocol == null ? 0 : st.protocol;
        st.deviceProfile = DeviceFingerprint.sessionProfile(player, secrets);
        String devHash = DeviceFingerprint.record(player, secrets);
        st.initialDevice = devHash;
        antiBot.noteClientProfile(st.deviceProfile, ip, uuid.toString(), registered, now);
        int risk = registered ? 0 : antiBot.riskScore(name, ip, hsHost, hsProto, st.deviceProfile, devHash, now);
        st.riskScore = risk;
        AntiBotManager.CaptchaKind captchaKind = antiBot.requiredCaptcha(name, ip, risk, registered);

        if (captchaKind == AntiBotManager.CaptchaKind.NONE) {
            snapshot(player, st, null);
            addressSightings.note(ipHmac, uuid, now);
        } else {
            st.deferredFingerprint = true;
        }
        boolean opNoResume = isOperator(player) && opStrict(uuid);
        // An IP session is weaker than a password and far weaker than a
        // second factor: behind a carrier NAT the address is shared with
        // strangers. So an account that asked for 2FA never resumes by IP
        // (same rule as operators), and a resumed session may not skip a new
        // A new player must still register on join.
        boolean twoFaNoResume = twoFactor.isEnabled(uuid);
        if (!st.deferredFingerprint && cfg.session.enabled && registered && isBindableIp(ip) && !opNoResume && !twoFaNoResume
                ) {
            Session session = sessions.get(uuid);
            boolean shared = cfg.session.refuseSharedAddress
                    && addressShared(addressSightings, session, uuid, cfg.session.ttlMinutes * 60_000L);
            if (session != null && shared) {
                BastionAuth.LOGGER.info("{}: session not resumed, another account joined from {} meanwhile",
                        name, Secrets.maskIp(ip));
                submitAudit("SESSION_SHARED_ADDRESS", uuid, name, Secrets.maskIp(ip), null);
                sessions.remove(uuid);
                session = null;
            }
            if (session != null) {
                if (sessionMatches(session, ipHmac, st.deviceProfile, now, cfg.session.settingChangesAllowed)) {
                    sessions.remove(uuid);
                    st.authenticated = true;
                    // Every connection starts in limbo with its state masked;
                    // a resumed session goes straight back.
                    Limbo.leave(player);
                    SpectatorGate.leave(player);
                    StateMask.reveal(player);
                    ChatGate.say(player, text("session.restored"), false);
                    ChatGate.release(player, this::heldHeader);
                    releaseHeldPayloads(player, st);
                    if (isOperator(player))
                        showOpStrict(player, uuid);
                    deepen(player, st);
                    submitAudit("SESSION_RESUME", uuid, name, Secrets.maskIp(ip), null);
                    BastionAuth.LOGGER.info("{} resumed session from {}", name, Secrets.maskIp(ip));
                    return;
                }
                sessions.remove(uuid);
            }
        }

        st.captchaPending = captchaKind != AntiBotManager.CaptchaKind.NONE;
        beginAuthPhase(player, st, registered);
        if (st.captchaPending) {
            BotCaptcha.start(player, st, captchaKind, this);
            submitAudit("CAPTCHA_REQUIRED", uuid, name, Secrets.maskIp(ip), captchaKind.name());
            return;
        }
        submitAudit("JOIN_UNAUTH", uuid, name, Secrets.maskIp(ip), null);
    }

    @FunctionalInterface
    private interface FingerprintJob { void run() throws SQLException; }

    private boolean enqueueFingerprint(FingerprintJob job) {
        try {
            fingerprintWorker.execute(() -> {
                try {
                    job.run();
                } catch (Exception e) {
                    scorer.invalidate();
                    BastionAuth.LOGGER.warn("Fingerprint job failed", e);
                }
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            if (!fingerprintWorker.isShutdown()) skippedFingerprints.incrementAndGet();
            return false;
        }
    }

    /** Read game state only here, on the server thread. The FIFO owns DB writes and the IDF index. */
    private void snapshot(ServerPlayerEntity player, PlayerAuthState st, double[] window) {
        UUID uuid = st.uuid;
        if (player == null || st.owner != player.networkHandler || states.get(uuid) != st || st.quarantined) return;
        if (!st.authenticated && (cfg.linking.shadowV2 || evasionQuarantine.active(null, System.currentTimeMillis()).isEmpty())) return;
        try {
            Object conn = ((dev.bastionauth.mixin.ServerCommonNetworkHandlerAccessor) player.networkHandler)
                    .bastionauth$connection();
            DeviceFingerprint.claimPendingBrand(conn, uuid);
            var opts = player.getClientOptions();
            var info = new Database.ClientInfo(DeviceFingerprint.brandOf(player), opts.language().toLowerCase(Locale.ROOT),
                    opts.viewDistance(), opts.mainArm().name(), st.protocol, opts.playerModelParts(),
                    st.protocol != null && st.protocol < 768 ? null : opts.particleStatus().ordinal(), opts.chatVisibility().ordinal());
            String hash = DeviceFingerprint.record(player, secrets);
            if (hash == null) return;
            DeviceFingerprint.PreLogin pre = DeviceFingerprint.preLoginOf(uuid);
            String ipHmac = isBindableIp(st.ip) ? secrets.ipHmac(st.ip) : null;
            var channels = DeviceFingerprint.snapshotChannels(uuid);
            // A prefix seen during Configuration can still be extended in Play.
            String mods = st.channelsSettled ? channels.mods() : null;
            long now = System.currentTimeMillis();
            var sight = new Database.SightingRow(uuid.toString(), hash, DeviceFingerprint.computeProfile(player, secrets),
                    DeviceFingerprint.informativeClientUuid(uuid, pre), pre == null ? null : pre.host(),
                    mods == null ? null : secrets.deviceHmac("channels|" + mods), mods,
                    DeviceFingerprint.subnetOf(st.ip), now, now, DeviceFingerprint.commonProfile(player), info,
                    channels.rawCount(), null, null, 0);
            boolean verified = st.authenticated;
            boolean settled = st.channelsSettled;
            var session = st.observation;
            String name = st.name;
            String address = st.ip;
            String masked = Secrets.maskIp(st.ip);
            var changes = verified ? st.handovers : List.<Database.Handover>of();
            double[] samples = window == null ? st.pendingRotation : window;
            if (enqueueFingerprint(() -> {
                // Only an authenticated owner may contribute to a profile or the ledger. A join
                // can still be checked against a live ban using the transient observation.
                if (verified) {
                    if (!session.ipRecorded && ipHmac != null) {
                        db.recordIp(sight.uuid(), ipHmac, address, masked, now);
                        session.ipRecorded = true;
                    }
                    if (samples != null && session.cleanRotation == null) session.cleanRotation = GcdFingerprint.estimate(samples);
                    db.saveSighting(sight, session.id, settled, session.cleanRotation);
                    db.saveHandovers(changes);
                }
                analyseAndReport(uuid, name, masked, session, sight, ipHmac, verified);
            }) && verified) {
                st.handovers = List.of();
                st.lastChannels = channels;
                st.pendingRotation = null;
                st.retryObservationAt = 0;
            } else if (verified && !fingerprintWorker.isShutdown()) {
                // Backpressure must not shorten the settling delay or consume a clean rotation window.
                st.pendingRotation = samples;
                st.retryObservationAt = tickCounter + 20L;
            }
        } catch (Exception e) {
            BastionAuth.LOGGER.warn("Fingerprint snapshot failed for {}: {}", st.name, e.toString());
        }
    }

    private void analyseAndReport(UUID uuid, String name, String masked, PlayerAuthState.FingerprintSession session,
                                  Database.SightingRow sight, String ip, boolean verified) throws SQLException {
        long now = System.currentTimeMillis();
        var bans = evasionQuarantine.active(ip, now);
        if (!verified && (bans.isEmpty() || cfg.linking.shadowV2)) return;
        scorer.refresh(sight.uuid(), now);
        if (verified && scorer.account(sight.uuid()) == null) return;
        var rotation = session.cleanRotation;
        var linking = cfg.linking;
        Map<String, Database.LinkLedgerRow> ledger = new java.util.HashMap<>();
        if (verified) {
            for (var row : db.linksOf(sight.uuid())) ledger.put(row.otherUuid(sight.uuid()), row);
        }
        var matches = scorer.live(sight, name, ip, verified, rotation == null ? null : rotation.step(), bans, ledger.keySet());
        if (verified && (linking.shadowV2 || linking.auditV2)) {
            var legacy = new AccountLinker(AccountLinker.Weights.defaults(), linking.timingWindowHours * 3_600_000L);
            LinkRescan.compareLive(db, legacy, scorer.account(sight.uuid()), sight, ip, matches, now, linking.shadowV2);
        }
        if (linking.shadowV2) return;
        AccountLinker.Grade reportFrom;
        try {
            reportFrom = AccountLinker.Grade.valueOf(linking.reportGrade.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            reportFrom = AccountLinker.Grade.LIKELY;
        }
        for (var match : matches) {
            if (Thread.currentThread().isInterrupted() || scorer.invalidated() || cfg.linking.shadowV2) return;
            var other = match.other();
            var score = match.score();
            var prev = ledger.get(other.uuid());
            if (verified && (score.recordable() || prev != null)) {
                boolean changed = prev == null || prev.scorerVersion() != 2 || prev.clientScore() != score.client()
                        || prev.netScore() != score.net() || !score.signals().equals(prev.lastSignals());
                if (changed || score.recordable() && now - prev.lastSeen() > 60_000L) {
                    db.storeLinkV2(sight.uuid(), name, other.uuid(), other.username(), score.client(), score.net(),
                            score.grade().name(), score.signals(), now, false);
                }
                if (changed) db.audit(now, score.recordable() ? "LINKED_ACCOUNT" : "LINK_RESCORED", sight.uuid(), name, masked,
                        "other=" + other.uuid() + " client=" + score.client() + " net=" + score.net() + " signals=" + score.signals());
                if (changed && score.recordable() && score.grade().ordinal() >= reportFrom.ordinal()
                        && LinkScorerV2.gate(db.linkBetween(sight.uuid(), other.uuid()), reportFrom, false)) {
                    server.execute(() -> BastionAuth.reportLinkedAccount(name, sight.uuid(), other.username(), other.uuid(),
                            score.signals(), score.grade().name(), String.valueOf(score.total())));
                }
            }
            var ban = bans.get(other.uuid());
            if (ban != null && ip != null && (score.client() >= 85 || ip.equals(ban.ipHmac()) && score.total() >= 100)) {
                server.execute(() -> {
                    var state = states.get(uuid);
                    if (state == null || state.observation != session || verified && !state.authenticated
                            || scorer.invalidated() || cfg.linking != linking) return;
                    if (score.signals().contains("mods") && !java.util.Objects.equals(sight.channels(),
                            DeviceFingerprint.snapshotChannels(uuid).mods())) return;
                    reviewBan(state, ip, ban, score);
                });
            }
        }
    }

    /** Revalidate the socket, expiry, IP and staff decision at the point of action. */
    private void reviewBan(PlayerAuthState st, String ip, AntiEvasionQuarantine.Entry ban, LinkScorerV2.Score score) {
        if (states.get(st.uuid) != st || st.quarantined || cfg.linking.shadowV2) return;
        var player = server.getPlayerManager().getPlayer(st.uuid);
        long now = System.currentTimeMillis();
        syncRecentVanillaCheatBans(now, cfg.antiEvasion);
        if (player == null || st.owner != player.networkHandler
                || !ban.equals(evasionQuarantine.active(ip, now).get(ban.bannedUuid()))) return;
        String id = st.uuid.toString();
        var action = AntiEvasionQuarantine.decide(ban, now, ip, db.addressFrequency(ip, id, ban.bannedUuid()), -1, isOperator(player),
                linkMatch(id, ban.bannedUuid()), score, cfg.antiEvasion);
        if (action == AntiEvasionQuarantine.Action.FAMILY_SAME_CLIENT_HINT) {
            if (!st.familyHints.add(ban.bannedUuid() + ":" + ban.createdAt())) return;
            submitAudit(action.name(), st.uuid, st.name, Secrets.maskIp(st.ip),
                    "banned=" + ban.bannedUuid() + " client=" + score.client());
            notifyStaff(text("admin.links.familyHint", st.name, ban.bannedName(), score.client()));
        } else if (action != AntiEvasionQuarantine.Action.NONE) {
            st.quarantined = true;
            sessions.remove(st.uuid);
            disconnect(player, quarantineCase(id, st.name, st.ip, ban, action, now));
        }
    }

    void rescanLinks() {
        try {
            long now = System.currentTimeMillis();
            AccountLinker linker = new AccountLinker(AccountLinker.Weights.defaults(),
                    cfg.linking.timingWindowHours * 3_600_000L);
            var result = LinkRescan.runV2(db, scorer, linker, now, cfg.linking.shadowV2, cfg.linking.auditV2);
            BastionAuth.LOGGER.info("[LINKS] v2: {}", result);
        } catch (Exception e) {
            scorer.invalidate();
            BastionAuth.LOGGER.warn("Link re-check failed: {}", e.toString());
        }
    }

    /** Freeze visuals + prompts. Also used by /logout and admin unregister. */
    private void beginAuthPhase(ServerPlayerEntity player, PlayerAuthState st, boolean registered) {
        AuthConfig cfg = this.cfg;
        // Up into limbo (a join is already there; /logout and a respawn are
        // not), and the freeze holds the player there. See Limbo.
        Limbo.enter(player);
        // …as a spectator. See SpectatorGate.
        SpectatorGate.enter(player);
        double[] sky = Limbo.sky(st.uuid);
        if (sky != null)
            st.anchor(sky[0], sky[1], sky[2], (float) sky[3], (float) sky[4]);
        // Nothing about the account is shown before the password — including
        // what it is carrying. Pressing E used to display the real inventory to
        // anybody who typed the name. See InventoryMask.
        InventoryMask.apply(player);
        st.maskStep = 0;
        // Next tick, which is as soon as this can run again: vanilla's own
        // initial sync lands between the two, so this is the width of the
        // window in which the real inventory is on the client — one tick, with
        // no screen open to render it.
        st.maskDueTick = tickCounter + 1;
        // Only apply our own invisibility if the player isn't already invisible —
        // otherwise finishAuth would strip a legitimate potion effect on login.
        //
        // Status effects survive a disconnect, so a leftover of OUR OWN effect
        // from a previous session used to look like a legitimate potion: the
        // guard skipped it, invisApplied stayed false, finishAuth never removed
        // it, and the player walked around invisible until it timed out. Our own
        // effect is recognisable and gets reclaimed instead.
        if (cfg.protection.invisibleWhileUnauthenticated) {
            StatusEffectInstance existing = player.getStatusEffect(StatusEffects.INVISIBILITY);
            boolean leftoverOfOurs = existing != null && isOurInvisibility(existing);
            if (existing == null || leftoverOfOurs) {
                if (leftoverOfOurs)
                    player.removeStatusEffect(StatusEffects.INVISIBILITY);
                // Long enough to cover the login clock.
                int duration = (cfg.general.loginTimeoutSeconds
                        + 90) * 20;
                player.addStatusEffect(new StatusEffectInstance(
                        StatusEffects.INVISIBILITY, duration, 0, true, false, false));
                st.invisApplied = true;
            }
        }
        // The plain picture of the account, and the pin. See StateMask.
        if (cfg.protection.hideAccountState)
            StateMask.apply(player);
        if (!st.captchaPending)
            sendAuthPrompt(player, st, registered);
    }

    private void sendAuthPrompt(ServerPlayerEntity player, PlayerAuthState st, boolean registered) {
        player.networkHandler.sendPacket(new TitleFadeS2CPacket(10, 160, 10));
        ChatGate.packet(player, new TitleS2CPacket(text("join.title")));
        ChatGate.packet(player, new SubtitleS2CPacket(
                text(registered ? "join.subtitle.login" : "join.subtitle.register")));
        ChatGate.say(player, text(registered ? "reminder.login" : "reminder.register",
                cfg.general.loginTimeoutSeconds), false);
    }

    /**
     * The exact shape we apply: ambient, no particles, no icon. A potion of
     * invisibility always shows particles, so this never mistakes one for ours.
     */
    private static boolean isOurInvisibility(StatusEffectInstance effect) {
        return effect.getAmplifier() == 0
                && effect.isAmbient()
                && !effect.shouldShowParticles()
                && !effect.shouldShowIcon();
    }

    public void noteServerDisconnect(ServerPlayerEntity player) {
        if (!server.isOnThread() || player == null) return;
        var st = states.get(player.getUuid());
        if (st != null && st.owner == player.networkHandler) st.kicked = true;
    }

    private void finishObservation(ServerPlayerEntity player, PlayerAuthState st) {
        double[] window = st.observation.cleanRotation == null && st.pendingRotation == null ? st.rotation.drain() : null;
        if (!st.channelsSettled || window != null || st.retryObservationAt != 0 || !st.handovers.isEmpty()
                || !DeviceFingerprint.snapshotChannels(st.uuid).equals(st.lastChannels)) {
            st.channelsSettled = true;
            snapshot(player, st, window);
        }
    }

    public void onDisconnect(ServerPlayerEntity player) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null)
            return;
        // Identity check, not a blind remove: in offline mode two connections
        // can carry the same UUID (name collision after a kick, or a quick
        // reconnect whose old disconnect is delivered late). If the state in
        // the map belongs to a NEWER player object, removing by key would
        // destroy the live player's state —
        // so only the connection that created the state may remove it.
        if (st.owner != null && st.owner != player.networkHandler)
            return;
        if (st.authenticated && !st.quarantined) {
            long now = System.currentTimeMillis();
            String ip = isBindableIp(st.ip) ? secrets.ipHmac(st.ip) : null;
            handovers.leave(st.uuid.toString(), ip, DeviceFingerprint.subnetOf(st.ip),
                    st.kicked || evasionQuarantine.active(ip, now).containsKey(st.uuid.toString()), now);
            finishObservation(player, st);
        }
        if (!states.remove(player.getUuid(), st))
            return;
        ChatGate.forget(st.uuid);
        if (BotCaptcha.clear(st.uuid) && !st.authenticated) {
            antiBot.recordLimboAbandon(st.ip, System.currentTimeMillis());
        }
        DeviceFingerprint.forget(st.uuid);
        channelCaptureDue.remove(st.uuid);
        lastDropLogNanos.remove(st.uuid);
        codeword.forget(st.uuid);
        // The unconfirmed 2FA seed is kept (15-minute TTL): a player who
        // relogs to reach their phone should not have to start over.
        if (st.authenticated && !st.quarantined && cfg.session.enabled) {
            sessions.put(st.uuid, new Session(secrets.ipHmac(st.ip),
                    System.currentTimeMillis() + cfg.session.ttlMinutes * 60_000L, st.deviceProfile));
        }
    }

    /**
     * After a respawn the entity is new: the freeze anchor moves there and
     * the visuals (invisibility does not survive death) are applied again.
     * Server thread, from {@code ServerPlayerEvents.AFTER_RESPAWN}.
     */
    public void onRespawn(ServerPlayerEntity player) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || st.authenticated)
            return;
        // Died on the login screen: where they respawned is the real position now.
        Limbo.forget(player.getUuid());
        st.anchor(player.getX(), player.getY(), player.getZ(), player.getYaw(), player.getPitch());
        st.invisApplied = false;
        beginAuthPhase(player, st, nameCache.containsKey(st.name.toLowerCase(Locale.ROOT)));
    }

    // ------------------------------------------------------------------
    // Tick: login timeout, reminders, periodic cleanup (server thread)
    // ------------------------------------------------------------------

    public void observeLook(ServerPlayerEntity player) {
        if (!server.isOnThread()) return;
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || st.owner != player.networkHandler || !st.authenticated || st.quarantined
                || st.observation.cleanRotation != null || st.pendingRotation != null) return;
        st.rotation.look(player.getYaw(), player.getPitch(), player.isGliding() || player.hasVehicle()
                || player.isUsingSpyglass() || player.isInTeleportationState() || player.isSpectator());
    }

    public void tick() {
        tickCounter++;
        long monotonic = System.nanoTime() / 1_000_000;
        for (PlayerAuthState st : states.values()) {
            if (!st.authenticated || st.quarantined) continue;
            if (st.retryObservationAt != 0 && tickCounter >= st.retryObservationAt) {
                snapshot(server.getPlayerManager().getPlayer(st.uuid), st, null);
            }
            // A mod can announce itself well after login. Only rescore changes, at most once per interval.
            if (st.channelsSettled && tickCounter % 100 == 0 && !channelCaptureDue.containsKey(st.uuid)
                    && !DeviceFingerprint.snapshotChannels(st.uuid).equals(st.lastChannels)) {
                scheduleChannelCapture(st.uuid);
            }
            if (st.observation.cleanRotation != null || st.pendingRotation != null) continue;
            var window = st.rotation.tick(monotonic);
            if (window != null) snapshot(server.getPlayerManager().getPlayer(st.uuid), st, window);
        }
        // The ledger, re-checked: five minutes after the start, then once a day
        // .
        if (tickCounter == 20L * 60 * 5 || (tickCounter > 20L * 60 * 5 && tickCounter % (20L * 60 * 60 * 24) == 0)) {
            enqueueFingerprint(this::rescanLinks);
        }
        Limbo.tick(server);
        if (tickCounter % 20 == 0)
            ChatGate.releaseStragglers(server, this::heldHeader);
        if (!channelCaptureDue.isEmpty()) {
            for (java.util.Map.Entry<UUID, Long> e : channelCaptureDue.entrySet()) {
                if (tickCounter >= e.getValue()) {
                    channelCaptureDue.remove(e.getKey());
                    var st = states.get(e.getKey());
                    if (st != null && st.authenticated) {
                        st.channelsSettled = true;
                        snapshot(server.getPlayerManager().getPlayer(st.uuid), st, null);
                    }
                }
            }
        }
        // The inventory mask, on its short schedule. See PlayerAuthState for
        // why it is a schedule and not a one-shot or a periodic task.
        for (PlayerAuthState masked : states.values()) {
            if (masked.authenticated || masked.maskDueTick == 0 || tickCounter < masked.maskDueTick)
                continue;
            ServerPlayerEntity mp = server.getPlayerManager().getPlayer(masked.uuid);
            if (mp != null) {
                InventoryMask.apply(mp);
                // On a fresh connection the join event can run before the
                // client has created its player, which then ignores the plain
                // picture (and walks at full speed). Repeated on the same short
                // schedule, it lands.
                if (cfg.protection.hideAccountState)
                    StateMask.apply(mp);
            }
            masked.maskStep++;
            masked.maskDueTick = switch (masked.maskStep) {
                case 1 -> tickCounter + 8; // after vanilla's own sync
                case 2 -> tickCounter + 30;
                default -> 0; // settled; nothing else resyncs
            };
        }

        if (tickCounter % 20 != 0)
            return;
        AuthConfig cfg = this.cfg;
        long nowNanos = System.nanoTime();
        long nowMsTick = System.currentTimeMillis();
        String abReport = antiBot.tick(server.getCurrentPlayerCount(), 20.0, nowMsTick);
        if (abReport != null) {
            BastionAuth.LOGGER.info("[AntiBot] {}", abReport);
        }

        for (PlayerAuthState st : states.values()) {
            if (st.authenticated)
                continue;
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
            if (p == null)
                continue;
            if (st.captchaPending) {
                BotCaptcha.tickPlayer(p, st, this);
                long capElapsed = (nowMsTick - st.captchaShownAtMillis) / 1000L;
                int capLimit = cfg.antiBot.captchaTimeoutSeconds;
                if (capElapsed >= capLimit) {
                    BotCaptcha.clear(st.uuid);
                    antiBot.recordCaptchaFail(st.ip, nowMsTick);
                    disconnect(p, text("captcha.timeout"));
                    submitAudit("CAPTCHA_TIMEOUT", st.uuid, st.name, Secrets.maskIp(st.ip), null);
                    continue;
                }
                if (nowNanos - st.lastReminderNanos >= 10_000_000_000L) {
                    st.lastReminderNanos = nowNanos;
                    ChatGate.say(p, text("reminder.captcha", Math.max(1, capLimit - capElapsed)), true);
                }
                continue;
            }
            long elapsedSec = (nowNanos - st.joinNanos) / 1_000_000_000L;
            // Newcomers registering
            // get at least 180 seconds so they aren't kicked while choosing a password.
            boolean registered = nameCache.containsKey(st.name.toLowerCase(Locale.ROOT));
            int authLimit = registered ? cfg.general.loginTimeoutSeconds
                    : Math.max(cfg.general.loginTimeoutSeconds, 180);
            int limit = st.awaitingCode ? cfg.twoFactor.codeTimeoutSeconds
                    : authLimit;
            if (elapsedSec >= limit) {
                disconnect(p, text("timeout.kick"));
                submitAudit("LOGIN_TIMEOUT",
                        st.uuid, st.name, Secrets.maskIp(st.ip), null);
                continue;
            }
            if (nowNanos - st.lastReminderNanos >= 10_000_000_000L) {
                st.lastReminderNanos = nowNanos;
                long left = limit - elapsedSec;
                if (st.awaitingCode) {
                    ChatGate.say(p, text("reminder.code", left), true);
                } else {
                    ChatGate.say(p, text(registered ? "reminder.login" : "reminder.register", left), true);
                }
            }
        }

        if (tickCounter % 1200 == 0) {
            int skipped = skippedFingerprints.getAndSet(0);
            if (skipped > 0) BastionAuth.LOGGER.warn("Fingerprint queue full: {} submissions rejected in the last minute", skipped);
            long nowMs = System.currentTimeMillis();
            joinThrottle.cleanup(nowMs);
            ipFailWindow.cleanup(nowMs);
            ipRegRateLimiter.cleanup(nowMs);
            ipBlocks.cleanup(nowMs);
            evasionQuarantine.prune(nowMs);
            handovers.prune(nowMs);
            sessions.entrySet().removeIf(e -> e.getValue().expiresAt() <= nowMs);
            addressSightings.prune(nowMs - 2 * cfg.session.ttlMinutes * 60_000L);
            pendingIps.entrySet().removeIf(e -> nowMs - e.getValue().atMillis() > 120_000);
            // ToS §8.4 TTL: device fingerprints are anti-abuse material —
            // two-year retention horizon, pruned hourly in batches.
            boolean hourly = tickCounter % 72000 == 0;
            enqueueFingerprint(() -> {
                db.pruneHandovers(nowMs);
                if (hourly) {
                    db.pruneFingerprints(nowMs - 730L * 86_400_000L);
                    scorer.invalidate();
                }
            });
        }
    }

    // ------------------------------------------------------------------
    // Player commands (server thread entry, heavy work on executor)
    // ------------------------------------------------------------------

    public void tryRegister(ServerPlayerEntity player, String password) {
        tryRegister(player, password, null);
    }

    /**
     * Checks whether the optional confirmation argument matches the password.
     * A {@code null} confirmation (1-argument {@code /reg <password>}) is always accepted.
     */
    static boolean registrationConfirmMatches(String password, String confirm) {
        return password != null && (confirm == null || password.equals(confirm));
    }

    public void tryRegister(ServerPlayerEntity player, String password, String confirm) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || st.authenticated) {
            send(player, "login.already");
            return;
        }
        AuthConfig cfg = this.cfg;
        if (st.captchaPending) {
            BotCaptcha.reopenOrRefresh(player, this);
            return;
        }
        if (!cfg.general.allowRegistration) {
            send(player, "register.disabled");
            return;
        }
        String lower = st.name.toLowerCase(Locale.ROOT);
        if (nameCache.containsKey(lower)) {
            send(player, "register.already");
            return;
        }
        if (!registrationConfirmMatches(password, confirm)) {
            send(player, "register.mismatch");
            return;
        }
        PasswordPolicy.Violation violation = policy.validate(st.name, password);
        if (violation != null) {
            send(player, violation.messageKey(), violation.args());
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        String ipHmac = secrets.ipHmac(st.ip);
        String ipMasked = Secrets.maskIp(st.ip);
        if (!isOperator(player) && cfg.antiEvasion.enabled && isBindableIp(st.ip)) {
            long now = System.currentTimeMillis();
            syncRecentVanillaCheatBans(now, cfg.antiEvasion);
            Text denied = networkDenial(st.uuid.toString(), st.name, st.ip, ipHmac, 0, now,
                    evasionQuarantine.activeForIp(ipHmac, now));
            if (denied != null) {
                st.quarantined = true;
                st.busy.set(false);
                disconnect(player, denied);
                return;
            }
        }
        submit(player, st, () -> {
            long now = System.currentTimeMillis();
            try {
                if (st.quarantined || states.get(st.uuid) != st) return;
                if (db.getByNameLower(lower) != null || db.getByUuid(st.uuid.toString()) != null) {
                    sendLater(player, st, "register.already");
                    return;
                }
                AuthConfig.BruteForce bf = cfg.bruteForce;
                // Dormant accounts (nobody logged in for quotaIgnoresDormantDays)
                // do not count: the quota is shared by everyone behind the IP.
                long activeSince = RegistrationQuota.activeSince(now, bf.quotaIgnoresDormantDays);
                int onIp = db.countActiveByRegIp(ipHmac, activeSince);
                long allowedAt = RegistrationQuota.allowedAt(onIp,
                        onIp >= bf.maxAccountsPerIp ? db.lastRegistrationByRegIp(ipHmac, activeSince) : 0L,
                        bf.maxAccountsPerIp, bf.extraAccountsWithWait,
                        bf.extraAccountWaitDays * 86_400_000L, bf.maxAccountsPerIpHard);
                if (allowedAt == RegistrationQuota.NEVER) {
                    db.audit(now, "REGISTER_IP_LIMIT", st.uuid.toString(), st.name, ipMasked, null);
                    sendLater(player, st, "register.ipLimit");
                    return;
                }
                if (allowedAt > now) {
                    db.audit(now, "REGISTER_IP_WAIT", st.uuid.toString(), st.name, ipMasked,
                            "accounts=" + onIp + " until=" + allowedAt);
                    sendLater(player, st, "register.ipWait", onIp,
                            java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
                                    .format(java.time.Instant.ofEpochMilli(allowedAt)
                                            .atZone(java.time.ZoneId.systemDefault())),
                            humanWait(allowedAt - now));
                    return;
                }
                boolean reservedRegSlot = false;
                if (bf.ipRegisterRateLimitEnabled && isBindableIp(st.ip)) {
                    long rateWaitMs = ipRegRateLimiter.tryAcquireWaitMillis(ipHmac, now);
                    if (rateWaitMs > 0L) {
                        String waitText = humanWait(rateWaitMs);
                        BastionAuth.LOGGER.warn("Registration rate-limited for {} from {} (wait {})",
                                st.name, ipMasked, waitText);
                        db.audit(now, "REGISTER_IP_RATELIMIT", st.uuid.toString(), st.name, ipMasked,
                                "waitMs=" + rateWaitMs);
                        sendLater(player, st, "register.ipRateLimit", waitText);
                        return;
                    }
                    reservedRegSlot = true;
                }
                boolean committedReg = false;
                try {
                    String pwFp = hasher.fingerprint(password);
                    if (!antiBot.checkAndNoteRegistrationPwFp(pwFp, st.ip, now)) {
                        db.audit(now, "ANTIBOT_PWFP_BLOCK", st.uuid.toString(), st.name, ipMasked, null);
                        sendLater(player, st, "antibot.botPasswordBlocked");
                        return;
                    }
                    String phc = hasher.hash(password);
                    if (st.quarantined || states.get(st.uuid) != st) return;
                    db.insertUser(st.uuid.toString(), st.name, lower, phc, now, ipHmac);
                    committedReg = true;
                    db.updatePwFp(st.uuid.toString(), pwFp);
                    db.recordLoginSuccess(st.uuid.toString(), now, ipHmac, ipMasked);
                    db.audit(now, "REGISTER", st.uuid.toString(), st.name, ipMasked, null);
                    server.execute(() -> {
                        nameCache.put(lower, st.name);
                        finishAuth(player, st, text("register.success"), null);
                    });
                } finally {
                    if (reservedRegSlot && !committedReg) {
                        ipRegRateLimiter.rollback(ipHmac, now);
                    }
                }
            } catch (SQLException e) {
                if (isUniqueViolation(e)) {
                    sendLater(player, st, "register.nameTaken");
                } else {
                    BastionAuth.LOGGER.error("Registration failed for {}", st.name, e);
                    sendLater(player, st, "busy");
                }
            } finally {
                st.busy.set(false);
            }
        });
    }

    public void tryLogin(ServerPlayerEntity player, String password) {
        tryLogin(player, password, null);
    }

    /**
     * {@code code} is the second factor typed together with the password
     * ({@code /login pw 123456}); null means "ask for it afterwards" when the
     * account has one.
     */
    public void tryLogin(ServerPlayerEntity player, String password, String code) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || st.authenticated) {
            send(player, "login.already");
            return;
        }
        if (st.awaitingCode) {
            send(player, "twofa.needCode");
            return;
        }
        String lower = st.name.toLowerCase(Locale.ROOT);
        if (!nameCache.containsKey(lower)) {
            send(player, "login.notRegistered");
            return;
        }
        // A new revision has to be read by everyone, not only by new players.
        AuthConfig cfg = this.cfg;
        String ipHmac = secrets.ipHmac(st.ip);
        String ipMasked = Secrets.maskIp(st.ip);
        if (ipBlocks.isBlocked(ipHmac, System.currentTimeMillis())) {
            send(player, "login.ipBlocked");
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        submit(player, st, () -> {
            try {
                long now = System.currentTimeMillis();
                UserRecord user = db.getByUuid(st.uuid.toString());
                if (user == null)
                    user = db.getByNameLower(lower);
                if (user == null) {
                    sendLater(player, st, "login.notRegistered");
                    return;
                }
                if (user.lockedUntil() > now) {
                    long minutesLeft = Math.max(1, (user.lockedUntil() - now + 59_999) / 60_000);
                    db.audit(now, "LOGIN_LOCKED", user.uuid(), st.name, ipMasked, null);
                    if (user.lockedUntil() - now > PANIC_LOCK_MS / 2)
                        sendLater(player, st, "login.panicLocked");
                    else
                        sendLater(player, st, "login.locked", minutesLeft);
                    return;
                }
                PasswordHasher.VerifyResult result = hasher.verify(user.phc(), password);
                if (result == PasswordHasher.VerifyResult.NO_MATCH) {
                    handleWrongPassword(player, st, user, ipHmac, ipMasked, now);
                    return;
                }
                if (result == PasswordHasher.VerifyResult.MATCH_NEEDS_REHASH) {
                    try {
                        db.updatePhc(user.uuid(), hasher.hash(password));
                    } catch (SQLException e) {
                        BastionAuth.LOGGER.warn("Rehash failed for {}", st.name, e);
                    }
                }
                final UserRecord fUser = user;
                final String fPassword = password;
                // The rest of the login — bookkeeping, link analysis, unfreeze —
                // runs now, or once the second factor is right.
                Runnable complete = () -> completeLogin(player, st, fUser, fPassword, ipHmac, ipMasked);
                if (twoFactor.isEnabled(st.uuid)) {
                    if (code == null) {
                        db.audit(now, "LOGIN_PW_OK", user.uuid(), st.name, ipMasked, "awaiting code");
                        st.onCodeOk = complete;
                        st.awaitingCode = true;
                        st.joinNanos = System.nanoTime();
                        st.lastReminderNanos = st.joinNanos;
                        sendLater(player, st, "twofa.needCode");
                        return;
                    }
                    TwoFactor.Check check = twoFactor.check(st.uuid, code);
                    if (check == TwoFactor.Check.WRONG) {
                        handleWrongCode(player, st, user, ipMasked, now);
                        return;
                    }
                    if (check == TwoFactor.Check.BACKUP_USED) {
                        db.audit(now, "2FA_BACKUP_USED", user.uuid(), st.name, ipMasked, null);
                        sendLater(player, st, "twofa.backupUsed", twoFactor.backupCodesLeft(st.uuid));
                    }
                }
                complete.run();
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Login failed for {}", st.name, e);
                sendLater(player, st, "busy");
            } finally {
                st.busy.set(false);
            }
        });
    }

    /**
     * Worker thread: everything a verified login does once nothing more is owed.
     */
    private void completeLogin(ServerPlayerEntity player, PlayerAuthState st, UserRecord user, String password,
            String ipHmac, String ipMasked) {
        try {
            long now = System.currentTimeMillis();
            long prevLoginAt = user.lastLoginAt();
            String prevIpMasked = user.lastIpMasked();
            db.recordLoginSuccess(user.uuid(), now, ipHmac, ipMasked);
            // Deepening link pass: the password is now verified, so its
            // deterministic fingerprint can join the composite scoring.
            // Also refreshes a fingerprint written before this column
            // existed (pre-1.2 accounts get theirs on first login).
            String pwFp = hasher.fingerprint(password);
            db.updatePwFp(user.uuid(), pwFp);
            String device = st.initialDevice;
            boolean newDevice = device != null && !db.hashesOfUuid(user.uuid()).contains(device);
            db.audit(now, "LOGIN_OK", user.uuid(), st.name, ipMasked, newDevice ? "new device" : null);
            final boolean noteDevice = newDevice && prevLoginAt > 0;
            if (noteDevice)
                db.audit(now, "NEW_DEVICE", user.uuid(), st.name, ipMasked, null);
            st.initialDevice = null;
            server.execute(() -> {
                Text lastSeen = prevLoginAt > 0
                        ? text("login.lastSeen", TIME_FORMAT.format(Instant.ofEpochMilli(prevLoginAt)),
                                prevIpMasked == null ? "?" : prevIpMasked)
                        : null;
                finishAuth(player, st, text("login.success"), lastSeen);
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
                if (p == null || states.get(st.uuid) != st)
                    return;
                if (noteDevice)
                    ChatGate.say(p, text(twoFactor.isEnabled(st.uuid) ? "device.new" : "device.newNo2fa"), false);
                if (isOperator(p))
                    showOpStrict(p, st.uuid);
                if (cfg.twoFactor.remindOpsWithout2fa && isOperator(p) && !twoFactor.isEnabled(st.uuid)) {
                    ChatGate.say(p, text("twofa.opReminder"), false);
                }
            });
        } catch (SQLException e) {
            BastionAuth.LOGGER.error("Login completion failed for {}", st.name, e);
            sendLater(player, st, "busy");
        }
    }

    /**
     * {@code /2fa <код>} while the password has been accepted and the code is owed.
     */
    public void tryCode(ServerPlayerEntity player, String code) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || st.authenticated) {
            send(player, "login.already");
            return;
        }
        if (!st.awaitingCode || st.onCodeOk == null) {
            send(player, "twofa.notAwaiting");
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        String ipMasked = Secrets.maskIp(st.ip);
        submit(player, st, () -> {
            try {
                long now = System.currentTimeMillis();
                UserRecord user = db.getByUuid(st.uuid.toString());
                if (user == null) {
                    sendLater(player, st, "login.notRegistered");
                    return;
                }
                TwoFactor.Check check = twoFactor.check(st.uuid, code);
                if (check == TwoFactor.Check.WRONG) {
                    handleWrongCode(player, st, user, ipMasked, now);
                    return;
                }
                if (check == TwoFactor.Check.BACKUP_USED) {
                    db.audit(now, "2FA_BACKUP_USED", user.uuid(), st.name, ipMasked, null);
                    sendLater(player, st, "twofa.backupUsed", twoFactor.backupCodesLeft(st.uuid));
                }
                Runnable complete = st.onCodeOk;
                st.onCodeOk = null;
                st.awaitingCode = false;
                // NOT_ENABLED means the factor vanished meanwhile (admin reset): the password
                // was enough.
                if (complete != null)
                    complete.run();
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Code check failed for {}", st.name, e);
                sendLater(player, st, "busy");
            } finally {
                st.busy.set(false);
            }
        });
    }

    /** Worker thread: a wrong second factor counts like a wrong password. */
    private void handleWrongCode(ServerPlayerEntity player, PlayerAuthState st, UserRecord user,
            String ipMasked, long now) {
        AuthConfig cfg = this.cfg;
        boolean lockedNow = false;
        try {
            int fails = db.addFailure(user.uuid());
            if (fails >= cfg.bruteForce.maxFailedPerAccount) {
                db.lockAccount(user.uuid(), now + cfg.bruteForce.accountLockMinutes * 60_000L);
                lockedNow = true;
            }
            db.audit(now, "2FA_FAIL", user.uuid(), st.name, ipMasked, "fails=" + fails + (lockedNow ? ",locked" : ""));
        } catch (SQLException e) {
            BastionAuth.LOGGER.warn("Failure bookkeeping failed for {}", st.name, e);
        }
        boolean fLocked = lockedNow;
        server.execute(() -> {
            if (states.get(st.uuid) != st)
                return;
            st.wrongCodes++;
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
            if (p == null)
                return;
            if (fLocked) {
                disconnect(p, text("login.locked", cfg.bruteForce.accountLockMinutes));
            } else if (st.wrongCodes >= cfg.twoFactor.maxTries) {
                disconnect(p, text("twofa.tooMany"));
            } else {
                send(p, "twofa.wrong", cfg.twoFactor.maxTries - st.wrongCodes);
            }
        });
    }

    /** Worker-thread continuation of a failed password check. */
    private void handleWrongPassword(ServerPlayerEntity player, PlayerAuthState st, UserRecord user,
            String ipHmac, String ipMasked, long now) throws SQLException {
        AuthConfig cfg = this.cfg;
        int fails = db.addFailure(user.uuid());
        boolean lockedNow = false;
        if (fails >= cfg.bruteForce.maxFailedPerAccount) {
            db.lockAccount(user.uuid(), now + cfg.bruteForce.accountLockMinutes * 60_000L);
            lockedNow = true;
        }
        int windowCount = ipFailWindow.recordAndCount(ipHmac, now);
        boolean ipBlockedNow = false;
        if (windowCount >= cfg.bruteForce.ipMaxFailures) {
            ipBlocks.block(ipHmac, now + cfg.bruteForce.ipBlockMinutes * 60_000L);
            ipFailWindow.reset(ipHmac);
            ipBlockedNow = true;
        }
        db.audit(now, "LOGIN_FAIL", user.uuid(), st.name, ipMasked,
                "fails=" + fails + (lockedNow ? ",locked" : "") + (ipBlockedNow ? ",ipBlocked" : ""));
        boolean fLocked = lockedNow;
        boolean fIpBlocked = ipBlockedNow;
        server.execute(() -> {
            if (states.get(st.uuid) != st)
                return;
            st.wrongThisConnection++;
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
            if (p == null)
                return;
            if (fLocked) {
                disconnect(p, text("login.locked", cfg.bruteForce.accountLockMinutes));
            } else if (fIpBlocked) {
                disconnect(p, text("login.ipBlocked"));
            } else if (st.wrongThisConnection >= cfg.general.maxLoginTriesPerConnection) {
                disconnect(p, text("login.tooManyTries"));
            } else {
                send(p, "login.wrong", cfg.general.maxLoginTriesPerConnection - st.wrongThisConnection);
            }
        });
    }

    public void tryChangePassword(ServerPlayerEntity player, String oldPassword, String newPassword, String confirm) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || !st.authenticated) {
            send(player, "mustLogin");
            return;
        }
        if (!newPassword.equals(confirm)) {
            send(player, "register.mismatch");
            return;
        }
        PasswordPolicy.Violation violation = policy.validate(st.name, newPassword);
        if (violation != null) {
            send(player, violation.messageKey(), violation.args());
            return;
        }
        if (codeword.protects(st.uuid)) {
            send(player, "codeword.required");
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        String ipMasked = Secrets.maskIp(st.ip);
        submit(player, st, () -> {
            try {
                long now = System.currentTimeMillis();
                UserRecord user = db.getByUuid(st.uuid.toString());
                if (user == null) {
                    sendLater(player, st, "login.notRegistered");
                    return;
                }
                if (hasher.verify(user.phc(), oldPassword) == PasswordHasher.VerifyResult.NO_MATCH) {
                    db.audit(now, "CHANGEPW_FAIL", user.uuid(), st.name, ipMasked, null);
                    sendLater(player, st, "changepw.wrongOld");
                    return;
                }
                db.changePassword(user.uuid(), hasher.hash(newPassword), hasher.fingerprint(newPassword));
                scorer.invalidate();
                server.execute(() -> snapshot(server.getPlayerManager().getPlayer(st.uuid), st, null));
                db.audit(now, "CHANGEPW", user.uuid(), st.name, ipMasked, null);
                sendLater(player, st, "changepw.success");
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Password change failed for {}", st.name, e);
                sendLater(player, st, "busy");
            } finally {
                st.busy.set(false);
            }
        });
    }

    public void logout(ServerPlayerEntity player) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || !st.authenticated) {
            send(player, "mustLogin");
            return;
        }
        sessions.remove(st.uuid);
        st.authenticated = false;
        st.wrongThisConnection = 0;
        st.wrongCodes = 0;
        st.awaitingCode = false;
        st.onCodeOk = null;
        codeword.forget(st.uuid);
        st.joinNanos = System.nanoTime();
        st.lastReminderNanos = st.joinNanos;
        st.anchor(player.getX(), player.getY(), player.getZ(), player.getYaw(), player.getPitch());
        send(player, "logout.done");
        beginAuthPhase(player, st, true);
        submitAudit("LOGOUT", st.uuid, st.name, Secrets.maskIp(st.ip), null);
    }

    // ------------------------------------------------------------------
    // Admin commands
    // ------------------------------------------------------------------

    public void adminUnregister(ServerCommandSource source, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        submitAdmin(source, () -> {
            boolean removed;
            String uuid = null;
            try {
                UserRecord user = db.getByNameLower(lower);
                if (user != null)
                    uuid = user.uuid();
                removed = db.deleteByNameLower(lower);
                if (removed && uuid != null) {
                    // The offline UUID is the name, so a re-registration under
                    // the same name is the same UUID: everything keyed by it
                    // must go too, or the new account inherits the old second
                    // factor (with a seed nobody has any more), the old
                    // session. disable() also
                    // clears the in-memory "has 2FA" set, which a raw
                    // deleteTotp would leave stale.
                    try {
                        twoFactor.disable(UUID.fromString(uuid));
                    } catch (IllegalArgumentException ignored) {
                    }
                    db.deleteSession(uuid);
                                scorer.invalidate();
                }
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Unregister failed for {}", name, e);
                replyLater(source, "busy");
                return;
            }
            db.audit(System.currentTimeMillis(), "ADMIN_UNREGISTER", uuid, name, null, removed ? "ok" : "not_found");
            final String fUuid = uuid;
            server.execute(() -> {
                if (!removed) {
                    reply(source, "admin.notFound", name);
                    return;
                }
                nameCache.remove(lower);
                if (fUuid != null) {
                    try {
                        UUID id = UUID.fromString(fUuid);
                        sessions.remove(id);
                                        twoFactor.forgetPending(id);
                        codeword.forget(id);
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                ServerPlayerEntity online = findOnlineByLower(lower);
                if (online != null) {
                    sessions.remove(online.getUuid());
                    PlayerAuthState st = states.get(online.getUuid());
                    if (st != null) {
                        st.authenticated = false;
                        st.wrongThisConnection = 0;
                        st.busy.set(false);
                        st.joinNanos = System.nanoTime();
                        st.lastReminderNanos = st.joinNanos;
                        st.anchor(online.getX(), online.getY(), online.getZ(), online.getYaw(), online.getPitch());
                        beginAuthPhase(online, st, false);
                    }
                }
                reply(source, "admin.unregistered", name);
            });
        });
    }

    public void adminUnlock(ServerCommandSource source, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        submitAdmin(source, () -> {
            try {
                UserRecord user = db.getByNameLower(lower);
                if (user == null) {
                    replyLater(source, "admin.notFound", name);
                    return;
                }
                db.unlock(user.uuid());
                db.audit(System.currentTimeMillis(), "ADMIN_UNLOCK", user.uuid(), name, null, null);
                replyLater(source, "admin.unlocked", user.username());
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Unlock failed for {}", name, e);
                replyLater(source, "busy");
            }
        });
    }

    public void adminTwoFactorReset(ServerCommandSource source, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        submitAdmin(source, () -> {
            try {
                UserRecord user = db.getByNameLower(lower);
                if (user == null) {
                    replyLater(source, "admin.notFound", name);
                    return;
                }
                boolean had = twoFactor.disable(UUID.fromString(user.uuid()));
                db.audit(System.currentTimeMillis(), "ADMIN_2FA_RESET", user.uuid(), name, null,
                        had ? "removed" : "none");
                replyLater(source, had ? "admin.twofaReset" : "admin.twofaNone", user.username());
            } catch (Exception e) {
                BastionAuth.LOGGER.error("2FA reset failed for {}", name, e);
                replyLater(source, "busy");
            }
        });
    }

    public void adminStatus(ServerCommandSource source, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        submitAdmin(source, () -> {
            try {
                UserRecord user = db.getByNameLower(lower);
                if (user == null) {
                    replyLater(source, "admin.notFound", name);
                    return;
                }
                long now = System.currentTimeMillis();
                String created = TIME_FORMAT.format(Instant.ofEpochMilli(user.createdAt()));
                String lastLogin = user.lastLoginAt() > 0 ? TIME_FORMAT.format(Instant.ofEpochMilli(user.lastLoginAt()))
                        : "—";
                String lastIp = user.lastIpMasked() == null ? "?" : user.lastIpMasked();
                String locked = user.lockedUntil() > now
                        ? Lang.t("до ") + TIME_FORMAT.format(Instant.ofEpochMilli(user.lockedUntil()))
                        : Lang.t("нет");
                replyLater(source, "admin.status", user.username(), created, lastLogin, lastIp,
                        user.failedAttempts(), locked);
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Status failed for {}", name, e);
                replyLater(source, "busy");
            }
        });
    }

    /**
     * Whether the twin analysis considers these two accounts the same person
     * at {@code minGrade} or above. Read-only, off the permanent ledger, so
     * it answers even for accounts that are offline right now.
     *
     * <p>
     * Exposed for optional external economy checks: funnelling alt-farmed rewards into one
     * account is the oldest exploit in any server economy, and this is the
     * signal that already knows about it.
     */
    public boolean accountsLinked(UUID a, UUID b, String minGrade) {
        if (a == null || b == null || a.equals(b))
            return false;
        AccountLinker.Grade min;
        try {
            min = AccountLinker.Grade.valueOf(minGrade == null ? "LIKELY" : minGrade.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            min = AccountLinker.Grade.LIKELY;
        }
        Database.LinkLedgerRow row = db.linkBetween(a.toString(), b.toString());
        return LinkScorerV2.gate(row, min, false, cfg.linking.shadowV2);
    }

    /**
     * Linked for a state benefit: TRUSTED does not clear the pair here. See
     * AccountLinker.
     */
    public boolean accountsLinkedForStateBenefits(UUID a, UUID b, String minGrade) {
        if (a == null || b == null || a.equals(b))
            return false;
        AccountLinker.Grade min;
        try {
            min = AccountLinker.Grade.valueOf(minGrade == null ? "LIKELY" : minGrade.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            min = AccountLinker.Grade.LIKELY;
        }
        Database.LinkLedgerRow row = db.linkBetween(a.toString(), b.toString());
        return LinkScorerV2.gate(row, min, true, cfg.linking.shadowV2);
    }

    // ------------------------------------------------------------------
    // 1.8: the link register — staff decisions about account pairs
    // ------------------------------------------------------------------

    /**
     * The standing decision about a pair; {@link LinkVerdict#NEW} when there is
     * none.
     */
    public LinkVerdict linkVerdict(UUID a, UUID b) {
        if (a == null || b == null || a.equals(b))
            return LinkVerdict.NEW;
        Database.LinkLedgerRow row = db.linkBetween(a.toString(), b.toString());
        return row == null ? LinkVerdict.NEW : LinkVerdict.of(row.verdict());
    }

    /** Every pair this account is part of, strongest first. */
    public java.util.List<Database.LinkLedgerRow> linksOf(UUID uuid) {
        return uuid == null ? java.util.List.of() : db.linksOf(uuid.toString());
    }

    /** The whole ledger, unreviewed pairs first. */
    public java.util.List<Database.LinkLedgerRow> allLinks(int limit) {
        return db.allLinks(limit);
    }

    /** How many strong pairs nobody has ruled on yet. */
    public int unreviewedLinks() {
        return db.unreviewedLinkCount();
    }

    /** The registered uuid behind a name, or null. Case-insensitive. */
    public UUID uuidOfName(String name) {
        if (name == null || name.isBlank())
            return null;
        try {
            UserRecord user = db.getByNameLower(name.toLowerCase(Locale.ROOT));
            return user == null ? null : UUID.fromString(user.uuid());
        } catch (Exception e) {
            return null;
        }
    }

    /** The registered name behind a uuid, or null. */
    public String nameOfUuid(UUID uuid) {
        if (uuid == null)
            return null;
        for (Database.LinkRow row : db.linkRowsForUuids(java.util.List.of(uuid.toString()))) {
            return row.username();
        }
        return null;
    }

    /**
     * Files a verdict on a pair, creating the row when the analysis never made
     * one. Runs on the caller's thread: SQLite here is synchronized and a
     * staff click is not a hot path, and the caller wants the answer to render
     * the result.
     */
    public boolean setLinkVerdict(UUID a, UUID b, LinkVerdict verdict, String by, String note) {
        if (a == null || b == null || a.equals(b) || verdict == null)
            return false;
        long now = System.currentTimeMillis();
        String sa = a.toString(), sb = b.toString();
        boolean ok = db.setLinkVerdict(sa, sb, verdict.name(), by, note, now);
        if (!ok) {
            String na = nameOfUuid(a), nb = nameOfUuid(b);
            ok = db.declareLink(sa, na == null ? sa.substring(0, 8) : na,
                    sb, nb == null ? sb.substring(0, 8) : nb, verdict.name(), by, note, now);
        }
        if (ok) {
            db.audit(now, "LINK_VERDICT", sa, nameOfUuid(a), null,
                    "verdict=" + verdict.name() + " with=" + sb + " by=" + by
                            + (note == null || note.isBlank() ? "" : " note=" + note));
            BastionAuth.LOGGER.info("LinkVerdict {}: {} ↔ {} by {}", verdict.name(), sa, sb, by);
        }
        return ok;
    }

    /**
     * Applies one verdict to every pair an account is part of. Returns rows
     * changed.
     */
    public int setVerdictForAllLinksOf(UUID uuid, LinkVerdict verdict, String by, String note) {
        if (uuid == null || verdict == null)
            return 0;
        long now = System.currentTimeMillis();
        int n = db.setVerdictForAllLinksOf(uuid.toString(), verdict.name(), by, note, now);
        if (n > 0) {
            db.audit(now, "LINK_VERDICT", uuid.toString(), nameOfUuid(uuid), null,
                    "verdict=" + verdict.name() + " bulk=" + n + " by=" + by);
            BastionAuth.LOGGER.info("LinkVerdict {} applied to all {} link(s) of {} by {}",
                    verdict.name(), n, uuid, by);
        }
        return n;
    }

    /** Archives and removes one pair from the active link ledger. */
    public boolean deleteLink(UUID a, UUID b, String by, String reason) {
        if (a == null || b == null || a.equals(b))
            return false;
        long now = System.currentTimeMillis();
        String sa = a.toString(), sb = b.toString();
        String why = (reason == null || reason.isBlank()) ? "manual-delete" : reason;
        boolean ok = db.deleteLink(sa, sb, why, now);
        if (ok) {
            db.audit(now, "LINK_DELETE", sa, nameOfUuid(a), null,
                    "with=" + sb + " by=" + by + " reason=" + why);
            BastionAuth.LOGGER.info("LinkDeleted: {} ↔ {} by {} ({})", sa, sb, by, why);
        }
        return ok;
    }

    /** Archives and removes all links involving {@code uuid}. Returns rows removed. */
    public int deleteAllLinksOf(UUID uuid, String by, String reason) {
        if (uuid == null)
            return 0;
        long now = System.currentTimeMillis();
        String why = (reason == null || reason.isBlank()) ? "manual-delete-all" : reason;
        int n = db.deleteAllLinksOf(uuid.toString(), why, now);
        if (n > 0) {
            db.audit(now, "LINK_DELETE_ALL", uuid.toString(), nameOfUuid(uuid), null,
                    "removed=" + n + " by=" + by + " reason=" + why);
            BastionAuth.LOGGER.info("LinkDeletedAll: {} link(s) of {} by {}", n, uuid, by);
        }
        return n;
    }

    /** Archives all links of {@code uuid} and clears its stored correlation footprints. */
    public int purgeAccountLinks(UUID uuid, String by, String reason) {
        if (uuid == null)
            return 0;
        long now = System.currentTimeMillis();
        String why = (reason == null || reason.isBlank()) ? "manual-purge" : reason;
        int n = db.purgeAccountFootprints(uuid.toString(), why, now);
        scorer.invalidate();
        db.audit(now, "LINK_PURGE", uuid.toString(), nameOfUuid(uuid), null,
                "removed=" + n + " by=" + by + " reason=" + why);
        BastionAuth.LOGGER.info("LinkPurged: {} ({} link(s)) by {}", uuid, n, by);
        return n;
    }

    /**
     * Asks for the inventory mask to be re-sent shortly.
     *
     * <p>
     * Called from the packet firewall when a frozen client does something
     * that makes vanilla resynchronise the inventory. Thread-safe by being a
     * plain field write: the tick loop reads it next tick.
     */
    public void remaskSoon(UUID id) {
        PlayerAuthState st = states.get(id);
        if (st == null || st.authenticated)
            return;
        st.maskStep = 1; // one more assertion, then settle
        st.maskDueTick = tickCounter + 2;
    }

    private String ipOfPlayer(UUID id) {
        PlayerAuthState st = states.get(id);
        return st == null ? "unknown" : st.ip;
    }

    private String gradeLabel(Database.LinkLedgerRow row) {
        boolean restricted = LinkScorerV2.gate(row, AccountLinker.Grade.LIKELY, false, cfg.linking.shadowV2);
        String label = restricted ? Lang.t("Ограничения") : row.lastScore() > 0 ? Lang.t("Подсказка") : Lang.t("Без совпадений");
        if (row.scorerVersion() != 2) return label + " · v1";
        return label + Lang.t(" · клиент %s · сеть %s").formatted(row.clientScore(), row.netScore());
    }

    private static String signalLabels(String signals) {
        if (signals == null || signals.isBlank()) return "-";
        List<String> labels = new ArrayList<>();
        for (String signal : signals.split("\\+")) labels.add(switch (signal) {
            case "launcher-uuid" -> Lang.t("лаунчер");
            case "mods" -> Lang.t("каналы модов");
            case "mods-partial" -> Lang.t("похожие каналы");
            case "password", "rare-password" -> Lang.t("отпечаток пароля");
            case "client-info", "profile" -> Lang.t("настройки клиента");
            case "device" -> Lang.t("устройство");
            case "gcd" -> Lang.t("шаг мыши");
            case "host" -> Lang.t("адрес сервера");
            case "name" -> Lang.t("похожие имена");
            case "subnet" -> Lang.t("подсеть");
            case "ip" -> "IP";
            case "handover" -> Lang.t("пересменка");
            case "cross-ip-handover" -> Lang.t("пересменка со сменой IP");
            case "post-ban-handover" -> Lang.t("пересменка после бана");
            case "reg-after-ban" -> Lang.t("регистрация после бана");
            case "timing", "ip-timing" -> Lang.t("близкое время входа");
            case "manual" -> Lang.t("ручная отметка");
            default -> signal;
        });
        return String.join(", ", labels);
    }

    /** The pairs nobody has ruled on yet, strongest first. */
    public void adminLinkQueue(ServerCommandSource source) {
        submitAdmin(source, () -> {
            java.util.List<Database.LinkLedgerRow> all = db.allLinks(200);
            java.util.List<Database.LinkLedgerRow> open = new java.util.ArrayList<>();
            for (Database.LinkLedgerRow r : all) {
                if (LinkVerdict.of(r.verdict()) == LinkVerdict.NEW && r.lastScore() > 0)
                    open.add(r);
            }
            server.execute(() -> {
                if (open.isEmpty()) {
                    reply(source, "admin.links.queueEmpty");
                    return;
                }
                reply(source, "admin.links.queue", open.size());
                int shown = 0;
                for (Database.LinkLedgerRow r : open) {
                    if (shown++ >= 20)
                        break;
                    reply(source, "admin.links.queueLine",
                            r.nameA() == null ? "?" : r.nameA(), r.nameB() == null ? "?" : r.nameB(),
                            gradeLabel(r), r.lastScore(), signalLabels(r.lastSignals()));
                }
            });
        });
    }

    /**
     * Files a decision about one named pair. Both accounts must be registered:
     * the ledger is keyed by uuid, and inventing one for a name nobody has ever
     * used would create a row that can never match a real player.
     */
    public void adminSetLinkVerdict(ServerCommandSource source, String nameA, String nameB,
            LinkVerdict verdict, String note) {
        String by = source.getName();
        submitAdmin(source, () -> {
            try {
                UserRecord a = db.getByNameLower(nameA.toLowerCase(Locale.ROOT));
                if (a == null) {
                    replyLater(source, "admin.notFound", nameA);
                    return;
                }
                UserRecord b = db.getByNameLower(nameB.toLowerCase(Locale.ROOT));
                if (b == null) {
                    replyLater(source, "admin.notFound", nameB);
                    return;
                }
                if (a.uuid().equals(b.uuid())) {
                    replyLater(source, "admin.links.sameAccount");
                    return;
                }
                boolean ok = setLinkVerdict(UUID.fromString(a.uuid()), UUID.fromString(b.uuid()),
                        verdict, by, note);
                if (ok) {
                    replyLater(source, "admin.links.set", a.username(), b.username(),
                            verdict.colour() + verdict.label());
                    if (verdict == LinkVerdict.TRUSTED)
                        replyLater(source, "admin.links.trustedNote");
                    else if (verdict == LinkVerdict.FAMILY)
                        replyLater(source, "admin.links.familyNote");
                } else {
                    replyLater(source, "admin.links.setFailed");
                }
            } catch (SQLException e) {
                replyLater(source, "admin.dbError");
            }
        });
    }

    /**
     * One decision applied to every pair an account is part of — the "these are all
     * mine" shortcut.
     */
    public void adminSetAllLinkVerdicts(ServerCommandSource source, String name, LinkVerdict verdict, String note) {
        String by = source.getName();
        submitAdmin(source, () -> {
            try {
                UserRecord user = db.getByNameLower(name.toLowerCase(Locale.ROOT));
                if (user == null) {
                    replyLater(source, "admin.notFound", name);
                    return;
                }
                int n = setVerdictForAllLinksOf(UUID.fromString(user.uuid()), verdict, by, note);
                replyLater(source, "admin.links.setAll", verdict.colour() + verdict.label(), user.username(), n);
            } catch (SQLException e) {
                replyLater(source, "admin.dbError");
            }
        });
    }

    private String resolveUuidOrGhost(String name) throws SQLException {
        UserRecord u = db.getByNameLower(name.toLowerCase(Locale.ROOT));
        if (u != null) return u.uuid();
        return db.findUuidInLinksByName(name);
    }

    public void adminDeleteLink(ServerCommandSource source, String nameA, String nameB) {
        String by = source.getName();
        submitAdmin(source, () -> {
            try {
                String ua = resolveUuidOrGhost(nameA);
                if (ua == null) {
                    replyLater(source, "admin.notFound", nameA);
                    return;
                }
                String ub = resolveUuidOrGhost(nameB);
                if (ub == null) {
                    replyLater(source, "admin.notFound", nameB);
                    return;
                }
                if (ua.equals(ub)) {
                    replyLater(source, "admin.links.sameAccount");
                    return;
                }
                boolean ok = deleteLink(UUID.fromString(ua), UUID.fromString(ub), by, "команда /связи удалить");
                server.execute(() -> replyLine(source, ok
                        ? "§aСвязь §f" + nameA + " §a↔ §f" + nameB + " §aудалена в архив."
                        : "§cАктивная связь между §f" + nameA + " §cи §f" + nameB + " §cне найдена."));
            } catch (SQLException e) {
                replyLater(source, "admin.dbError");
            }
        });
    }

    public void adminDeleteAllLinks(ServerCommandSource source, String name) {
        String by = source.getName();
        submitAdmin(source, () -> {
            try {
                String uuid = resolveUuidOrGhost(name);
                if (uuid == null) {
                    replyLater(source, "admin.notFound", name);
                    return;
                }
                int n = deleteAllLinksOf(UUID.fromString(uuid), by, "команда /связи удалить-все");
                server.execute(() -> replyLine(source, "§aУдалено связей игрока §f" + name + "§a: §f" + n));
            } catch (SQLException e) {
                replyLater(source, "admin.dbError");
            }
        });
    }

    public void adminPurgeLinks(ServerCommandSource source, String name) {
        String by = source.getName();
        submitAdmin(source, () -> {
            try {
                String uuid = resolveUuidOrGhost(name);
                if (uuid == null) {
                    replyLater(source, "admin.notFound", name);
                    return;
                }
                int n = purgeAccountLinks(UUID.fromString(uuid), by, "команда /связи зачистить");
                server.execute(() -> replyLine(source, "§aЗачищены следы и связи §f" + name + " §a(удалено пар: §f" + n + "§a)."));
            } catch (SQLException e) {
                replyLater(source, "admin.dbError");
            }
        });
    }

    public void adminLinks(ServerCommandSource source, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        submitAdmin(source, () -> {
            try {
                UserRecord user = db.getByNameLower(lower);
                if (user == null) {
                    replyLater(source, "admin.notFound", name);
                    return;
                }
                java.util.List<Database.LinkLedgerRow> links = db.linksOf(user.uuid());
                java.util.List<Database.SightingRow> sightings = db.sightingsOfUuid(user.uuid());
                server.execute(() -> {
                    if (links.isEmpty()) {
                        reply(source, "admin.links.none", user.username());
                    } else {
                        reply(source, "admin.links.header", user.username(), links.size());
                        for (Database.LinkLedgerRow l : links) {
                            String other = user.uuid().equals(l.uuidA()) ? l.nameB() : l.nameA();
                            reply(source, "admin.links.line", other == null ? "?" : other, gradeLabel(l),
                                    l.lastScore(), signalLabels(l.lastSignals()), l.times(),
                                    TIME_FORMAT.format(Instant.ofEpochMilli(l.lastSeen())));
                            LinkVerdict v = LinkVerdict.of(l.verdict());
                            reply(source, "admin.links.verdict", v.colour() + v.label(),
                                    l.verdictBy() == null || l.verdictBy().isBlank() ? "—" : l.verdictBy(),
                                    l.verdictNote() == null || l.verdictNote().isBlank() ? "—" : l.verdictNote());
                        }
                    }
                    if (!sightings.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        int n = 0;
                        for (Database.SightingRow srow : sightings) {
                            if (n++ >= 5)
                                break;
                            if (sb.length() > 0)
                                sb.append("&8, &7");
                            sb.append(srow.subnet() == null ? "?" : srow.subnet());
                            if (srow.clientUuid() != null)
                                sb.append(" &8").append(Lang.t("лаунчер"));
                            if (srow.hostUsed() != null)
                                sb.append(" &8@").append(srow.hostUsed());
                            if (srow.channels() != null)
                                sb.append(" &8").append(Lang.t("каналы модов")).append(": ").append(srow.channels().split(",").length);
                            if (srow.info().protocol() != null)
                                sb.append(" &8").append(Lang.t("протокол")).append(": ").append(srow.info().protocol());
                            if (srow.step() != null && srow.fitBp() != null)
                                sb.append(" &8").append(Lang.t("шаг мыши")).append(String.format(Locale.ROOT,
                                        ": %.4f° (%.2f%%, n=%d)", srow.step() / 10000.0, srow.fitBp() / 100.0, srow.samples()));
                        }
                        reply(source, "admin.links.device", sb.toString());
                    }
                });
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Links failed for {}", name, e);
                replyLater(source, "busy");
            }
        });
    }

    public void adminSessionsClear(ServerCommandSource source) {
        int n = sessions.size();
        sessions.clear();
        submitAdmin(source, db::clearSessions);
        reply(source, "admin.sessionsCleared", n);
    }

    /**
     * {@code /auth lang [code]}: shows the server language, or switches it and
     * writes it to config.json.
     */
    public void adminLanguage(ServerCommandSource source, String code) {
        if (code == null) {
            replyLine(source, String.format(Lang.t("&7Язык BastionAuth: &f%s &8(доступны: %s)"),
                    Lang.code(), String.join(", ", Lang.available())));
            return;
        }
        if (!Lang.use(code, w -> BastionAuth.LOGGER.warn("{}", w))) {
            replyLine(source, String.format(Lang.t("&cЯзыка &f%s&c нет. Доступны: &f%s"),
                    Lang.normalize(code), String.join(", ", Lang.available())));
            return;
        }
        AuthConfig c = cfg;
        c.language = Lang.code();
        submitAdmin(source, () -> {
            try {
                c.save(configFile);
            } catch (Exception e) {
                BastionAuth.LOGGER.warn("Could not save the language to config.json", e);
            }
        });
        replyLine(source, String.format(Lang.t("&aЯзык BastionAuth: &f%s"), Lang.code()));
    }

    public void adminRegLimitStatus(ServerCommandSource source) {
        AuthConfig.BruteForce bf = this.cfg.bruteForce;
        ipRegRateLimiter.cleanup(System.currentTimeMillis());
        String state = bf.ipRegisterRateLimitEnabled ? "ON" : "OFF";
        replyLine(source, String.format(
                Lang.t("&7Лимит серийных регистраций по IP: &f%s &8(короткое окно: %s за %s мин, длинное: %s за %s мин, активных IP: %s)"),
                state,
                bf.maxRegistrationsPerIpShort, bf.registrationShortWindowMinutes,
                bf.maxRegistrationsPerIpLong, bf.registrationLongWindowMinutes,
                ipRegRateLimiter.trackedKeys()));
    }

    public void adminRegLimitClear(ServerCommandSource source) {
        ipRegRateLimiter.clearAll();
        BastionAuth.LOGGER.info("IP registration rate-limit counters cleared by {}", source.getName());
        replyLine(source, Lang.t("&aСчётчики серийных регистраций по IP очищены."));
    }

    public void adminReload(ServerCommandSource source) {
        submitAdmin(source, () -> {
            try {
                AuthConfig fresh = AuthConfig.loadOrCreate(configFile, w -> BastionAuth.LOGGER.warn("{}", w));
                server.execute(() -> {
                    boolean modeChanged = this.cfg.linking.shadowV2 != fresh.linking.shadowV2;
                    this.cfg = fresh;
                    if (modeChanged) {
                        scorer.invalidate();
                        enqueueFingerprint(this::rescanLinks);
                    }
                    if (!Lang.use(fresh.language, w -> BastionAuth.LOGGER.warn("{}", w)))
                        fresh.language = Lang.code();
                    hasher.reconfigure(fresh.hashing.usePepper, new PasswordHasher.Params(
                            fresh.hashing.memoryKib, fresh.hashing.iterations, fresh.hashing.parallelism),
                            fresh.hashing.legacyPepperFallback);
                    policy.reconfigure(fresh.passwordRules);
                    namePattern = compileNameRegex(fresh.general.usernameRegex);
                    antiBot.updateConfig(fresh.antiBot);
                    rebuildLimiters(fresh);
                    reply(source, "admin.reloaded");
                    BastionAuth.LOGGER.info("Configuration reloaded");
                });
            } catch (Exception e) {
                BastionAuth.LOGGER.error("Config reload failed", e);
                server.execute(() -> reply(source, "admin.reloadFailed", String.valueOf(e.getMessage())));
            }
        });
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    /** Marks the player authenticated and lifts the freeze. Server thread only. */
    private void finishAuth(ServerPlayerEntity player, PlayerAuthState st, Text message, Text extraLine) {
        if (states.get(st.uuid) != st || st.quarantined)
            return; // player reconnected meanwhile
        st.authenticated = true;
        sessions.remove(st.uuid);
        ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
        if (p == null)
            return;
        if (st.invisApplied) {
            p.removeStatusEffect(StatusEffects.INVISIBILITY);
            st.invisApplied = false;
        }
        p.networkHandler.sendPacket(new ClearTitleS2CPacket(true));
        // Down from limbo to where the account really is (BastionAC is told to
        // expect the jump), and the real state back on screen.
        Limbo.leave(p);
        SpectatorGate.leave(p);
        StateMask.reveal(p);
        // The inventory was blanked on the client while they were frozen; the
        // account is now proven, so the real one goes back on screen.
        InventoryMask.reveal(p);
        ChatGate.say(p, message, false);
        if (extraLine != null)
            ChatGate.say(p, extraLine, false);
        // What the server said to this player while they were on the login
        // screen — transfers, statements, replies, chat — now that it is theirs.
        ChatGate.release(p, this::heldHeader);
        // And what the client said to other mods meanwhile.
        releaseHeldPayloads(p, st);
        // Permissions were reported as NONE while frozen (PermissionFreezeMixin);
        // the command tree the client holds must be rebuilt with the real ones.
        try {
            server.getCommandManager().sendCommandTree(p);
        } catch (Exception ignored) {
        }
        // The plugin-channel list (client mods) arrives a few seconds into
        // the play phase; capture it once it has settled and deepen the link
        // analysis with it.
        deepen(p, st);
        BastionAuth.LOGGER.info("{} authenticated", st.name);
    }

    /** Schedules a settled plugin-channel capture for an authenticated or session-resumed player. */
    void scheduleChannelCapture(UUID uuid) {
        if (uuid == null) return;
        channelCaptureDue.put(uuid, channelCaptureDueTick(tickCounter, cfg.linking.channelsDelaySeconds));
    }

    /** Pure due-tick computation for {@link #scheduleChannelCapture(UUID)}. */
    static long channelCaptureDueTick(long currentTick, int delaySeconds) {
        return currentTick + Math.max(0, delaySeconds) * 20L;
    }

    private void deepen(ServerPlayerEntity player, PlayerAuthState st) {
        snapshot(player, st, null);
        scheduleChannelCapture(st.uuid);
    }

    /**
     * Netty-thread tap from the packet firewall: one debug line per player per 10
     * s.
     */
    /**
     * How many payloads of other mods one connection may park before the password.
     */
    static final int HELD_PAYLOADS_MAX = 32;

    /**
     * A custom payload of another mod from a client that has not logged in
     * (netty thread). It is kept, not lost: a mod that asks the server once on
     * join (a voice chat requesting its secret) would otherwise never work
     * after this login. A connection that leaves without the password takes
     * them with it.
     */
    public void holdPayload(UUID id, net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket packet) {
        PlayerAuthState st = id == null ? null : states.get(id);
        if (st == null || st.authenticated)
            return;
        synchronized (st.heldPayloads) {
            if (st.heldPayloads.size() < HELD_PAYLOADS_MAX)
                st.heldPayloads.add(packet);
        }
    }

    /**
     * After the login (server thread): the held payloads reach their handlers, in
     * order.
     */
    private void releaseHeldPayloads(ServerPlayerEntity p, PlayerAuthState st) {
        java.util.List<net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket> held;
        synchronized (st.heldPayloads) {
            if (st.heldPayloads.isEmpty())
                return;
            held = new java.util.ArrayList<>(st.heldPayloads);
            st.heldPayloads.clear();
        }
        for (var packet : held) {
            try {
                packet.apply(p.networkHandler);
            } catch (Exception e) {
                BastionAuth.LOGGER.debug("Held payload {} of {} failed: {}",
                        packet.payload().getId().id(), st.name, e.toString());
            }
        }
    }

    public void notePacketDropped(ServerPlayerEntity player, net.minecraft.network.packet.Packet<?> packet) {
        long now = System.nanoTime();
        Long last = lastDropLogNanos.get(player.getUuid());
        if (last != null && now - last < 10_000_000_000L)
            return;
        lastDropLogNanos.put(player.getUuid(), now);
        BastionAuth.LOGGER.debug("Dropped {} from unauthenticated {}",
                packet.getClass().getSimpleName(), player.getGameProfile().name());
    }

    public TwoFactor twoFactor() {
        return twoFactor;
    }

    public Codeword codeword() {
        return codeword;
    }

    public AuthConfig config() {
        return cfg;
    }

    public boolean isAuthenticated(UUID uuid) {
        PlayerAuthState st = states.get(uuid);
        return st != null && st.authenticated && !st.quarantined;
    }

    // ------------------------------------------------------------------
    // Second factor: setup, disable, backup codes (authenticated players)
    // ------------------------------------------------------------------

    private PlayerAuthState authenticatedState(ServerPlayerEntity player) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || !st.authenticated || st.quarantined) {
            send(player, "mustLogin");
            return null;
        }
        return st;
    }

    public void twoFaStatus(ServerPlayerEntity player) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (twoFactor.isEnabled(st.uuid)) {
            submit(player, st, () -> {
                int left = twoFactor.backupCodesLeft(st.uuid);
                long since = twoFactor.enabledAt(st.uuid);
                sendLater(player, st, "twofa.status.on",
                        since > 0 ? TIME_FORMAT.format(Instant.ofEpochMilli(since)) : "?", left);
            });
        } else {
            send(player, "twofa.status.off");
        }
    }

    /**
     * Step one: a seed, shown as text and as a QR map; nothing is stored until
     * confirmed.
     */
    public void twoFaBegin(ServerPlayerEntity player) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (!cfg.twoFactor.enabled) {
            send(player, "twofa.disabledByConfig");
            return;
        }
        if (twoFactor.isEnabled(st.uuid)) {
            send(player, "twofa.alreadyOn");
            return;
        }
        TwoFactor.Setup setup = twoFactor.begin(st.uuid);
        String uri = dev.bastionauth.crypto.Totp.otpauth(cfg.twoFactor.issuer, st.name, setup.base32());
        boolean map = QrMap.give(player, uri, cfg.message("twofa.mapTitle"));
        send(player, "twofa.setup.head");
        send(player, "twofa.setup.secret", dev.bastionauth.crypto.Totp.grouped(setup.base32()));
        send(player, map ? "twofa.setup.map" : "twofa.setup.noMap");
        send(player, "twofa.setup.confirm");
        submitAudit("2FA_SETUP_BEGIN", st.uuid, st.name, Secrets.maskIp(st.ip), null);
    }

    /**
     * Step two: the app has the seed — prove it with one code, receive the backup
     * codes.
     */
    public void twoFaConfirm(ServerPlayerEntity player, String code) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (twoFactor.pendingOf(st.uuid) == null) {
            send(player, "twofa.noPending");
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        submit(player, st, () -> {
            try {
                java.util.List<String> codes = twoFactor.confirm(st.uuid, code);
                if (codes == null) {
                    sendLater(player, st, "twofa.confirmWrong");
                    return;
                }
                db.audit(System.currentTimeMillis(), "2FA_ENABLED", st.uuid.toString(), st.name, Secrets.maskIp(st.ip),
                        null);
                final java.util.List<String> fCodes = codes;
                server.execute(() -> {
                    if (states.get(st.uuid) != st)
                        return;
                    ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
                    if (p == null)
                        return;
                    send(p, "twofa.enabled");
                    showBackupCodes(p, fCodes);
                });
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("2FA confirm failed for {}", st.name, e);
                sendLater(player, st, "busy");
            } finally {
                st.busy.set(false);
            }
        });
    }

    /** Backup codes in chat once, and in a book that can be put in a chest. */
    private void showBackupCodes(ServerPlayerEntity p, java.util.List<String> codes) {
        send(p, "twofa.backup.head");
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < codes.size(); i++) {
            line.append("&f").append(codes.get(i)).append(i % 2 == 1 ? "\n" : "   ");
        }
        for (String l : line.toString().split("\\n")) {
            if (!l.isBlank())
                ChatGate.say(p, Text.literal(AuthConfig.colorize("&7  " + l)), false);
        }
        send(p, "twofa.backup.tail");
        try {
            StringBuilder page = new StringBuilder(Lang.t("Резервные коды 2FA\n\n"));
            for (String c : codes)
                page.append(c).append("\n");
            page.append(Lang.t("\nКаждый работает один раз.\nНе показывайте никому."));
            ItemStack book = new ItemStack(net.minecraft.item.Items.WRITTEN_BOOK);
            book.set(net.minecraft.component.DataComponentTypes.WRITTEN_BOOK_CONTENT,
                    new net.minecraft.component.type.WrittenBookContentComponent(
                            net.minecraft.text.RawFilteredPair.of(Lang.t("Резервные коды")), "BastionAuth", 0,
                            java.util.List.of(net.minecraft.text.RawFilteredPair.of(Text.literal(page.toString()))),
                            true));
            if (!p.getInventory().insertStack(book))
                p.dropItem(book, false);
        } catch (Throwable t) {
            BastionAuth.LOGGER.warn("Backup-code book failed: {}", t.toString());
        }
    }

    /**
     * Switching the factor off needs a live code (or a backup code) — and the
     * codeword, when set.
     */
    public void twoFaDisable(ServerPlayerEntity player, String code) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (!twoFactor.isEnabled(st.uuid)) {
            send(player, "twofa.status.off");
            return;
        }
        if (codeword.protects(st.uuid)) {
            send(player, "codeword.required");
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        submit(player, st, () -> {
            try {
                TwoFactor.Check check = twoFactor.check(st.uuid, code);
                if (check == TwoFactor.Check.WRONG) {
                    db.audit(System.currentTimeMillis(), "2FA_DISABLE_FAIL", st.uuid.toString(), st.name,
                            Secrets.maskIp(st.ip), null);
                    sendLater(player, st, "twofa.confirmWrong");
                    return;
                }
                twoFactor.disable(st.uuid);
                db.audit(System.currentTimeMillis(), "2FA_DISABLED", st.uuid.toString(), st.name, Secrets.maskIp(st.ip),
                        null);
                sendLater(player, st, "twofa.disabled");
            } finally {
                st.busy.set(false);
            }
        });
    }

    /** New backup codes against a live code; the old set is void. */
    public void twoFaNewBackupCodes(ServerPlayerEntity player, String code) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (!twoFactor.isEnabled(st.uuid)) {
            send(player, "twofa.status.off");
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        submit(player, st, () -> {
            try {
                if (twoFactor.check(st.uuid, code) != TwoFactor.Check.OK) {
                    sendLater(player, st, "twofa.confirmWrong");
                    return;
                }
                java.util.List<String> codes = twoFactor.regenerateBackup(st.uuid);
                db.audit(System.currentTimeMillis(), "2FA_BACKUP_REGEN", st.uuid.toString(), st.name,
                        Secrets.maskIp(st.ip), null);
                server.execute(() -> {
                    if (states.get(st.uuid) != st)
                        return;
                    ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
                    if (p != null && codes != null)
                        showBackupCodes(p, codes);
                });
            } finally {
                st.busy.set(false);
            }
        });
    }

    // ------------------------------------------------------------------
    // Codeword
    // ------------------------------------------------------------------

    public void codewordStatus(ServerPlayerEntity player) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (!codeword.isSet(st.uuid)) {
            send(player, "codeword.status.off");
        } else if (codeword.isUnlocked(st.uuid)) {
            send(player, "codeword.status.open", codeword.unlockedSecondsLeft(st.uuid));
        } else {
            send(player, "codeword.status.locked", cfg.codeword.unlockMinutes);
        }
    }

    public void codewordSet(ServerPlayerEntity player, String word) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (!cfg.codeword.enabled) {
            send(player, "codeword.disabledByConfig");
            return;
        }
        if (codeword.protects(st.uuid)) {
            // Changing the word is one of the things the word protects.
            send(player, "codeword.required");
            return;
        }
        String problem = Codeword.shapeProblem(word, cfg.codeword.minLength, cfg.codeword.maxLength, st.name);
        if (problem != null) {
            send(player, problem, cfg.codeword.minLength, cfg.codeword.maxLength);
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        submit(player, st, () -> {
            try {
                codeword.set(st.uuid, word);
                db.audit(System.currentTimeMillis(), "CODEWORD_SET", st.uuid.toString(), st.name, Secrets.maskIp(st.ip),
                        null);
                sendLater(player, st, "codeword.set", cfg.codeword.unlockMinutes);
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Codeword set failed for {}", st.name, e);
                sendLater(player, st, "busy");
            } finally {
                st.busy.set(false);
            }
        });
    }

    /**
     * Speaking the word opens the window; {@code /слово снять} needs the word too.
     */
    public void codewordSpeak(ServerPlayerEntity player, String word, boolean remove) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (!codeword.isSet(st.uuid)) {
            send(player, "codeword.status.off");
            return;
        }
        if (!st.busy.compareAndSet(false, true)) {
            send(player, "inProgress");
            return;
        }
        submit(player, st, () -> {
            try {
                long now = System.currentTimeMillis();
                if (!codeword.verify(st.uuid, word)) {
                    db.audit(now, "CODEWORD_FAIL", st.uuid.toString(), st.name, Secrets.maskIp(st.ip), null);
                    sendLater(player, st, "codeword.wrong");
                    return;
                }
                if (remove) {
                    codeword.remove(st.uuid);
                    db.audit(now, "CODEWORD_REMOVED", st.uuid.toString(), st.name, Secrets.maskIp(st.ip), null);
                    sendLater(player, st, "codeword.removed");
                } else {
                    db.audit(now, "CODEWORD_OK", st.uuid.toString(), st.name, Secrets.maskIp(st.ip), null);
                    sendLater(player, st, "codeword.unlocked", cfg.codeword.unlockMinutes);
                }
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Codeword op failed for {}", st.name, e);
                sendLater(player, st, "busy");
            } finally {
                st.busy.set(false);
            }
        });
    }

    // ------------------------------------------------------------------
    // The account's own trail and the panic lock
    // ------------------------------------------------------------------

    public void showHistory(ServerPlayerEntity player) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        submit(player, st, () -> {
            java.util.List<Database.AuditRow> rows = db.auditOf(st.uuid.toString(), 40);
            java.util.List<String> lines = new java.util.ArrayList<>();
            for (Database.AuditRow r : rows) {
                String what = switch (r.event()) {
                    case "LOGIN_OK" -> Lang.t("вход по паролю")
                            + ("new device".equals(r.detail()) ? Lang.t(" (новое устройство)") : "");
                    case "SESSION_RESUME" -> Lang.t("вход по сессии");
                    case "LOGIN_FAIL" -> Lang.t("неверный пароль");
                    case "2FA_FAIL" -> Lang.t("неверный код 2FA");
                    case "2FA_ENABLED" -> Lang.t("2FA включена");
                    case "2FA_DISABLED" -> Lang.t("2FA выключена");
                    case "2FA_BACKUP_USED" -> Lang.t("использован резервный код");
                    case "CHANGEPW" -> Lang.t("смена пароля");
                    case "CHANGEPW_FAIL" -> Lang.t("смена пароля: неверный старый");
                    case "CODEWORD_SET" -> Lang.t("кодовое слово задано");
                    case "CODEWORD_REMOVED" -> Lang.t("кодовое слово снято");
                    case "CODEWORD_FAIL" -> Lang.t("неверное кодовое слово");
                    case "LOGOUT" -> Lang.t("выход");
                    case "PANIC_LOCK" -> Lang.t("аккаунт заблокирован вами");
                    case "ADMIN_UNLOCK" -> Lang.t("разблокирован администрацией");
                    case "REGISTER" -> Lang.t("регистрация");
                    default -> null;
                };
                if (what == null)
                    continue;
                lines.add("&8" + TIME_FORMAT.format(Instant.ofEpochMilli(r.at())) + " &7" + what
                        + (r.ipMasked() == null ? "" : " &8· " + r.ipMasked()));
                if (lines.size() >= 12)
                    break;
            }
            server.execute(() -> {
                if (states.get(st.uuid) != st)
                    return;
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
                if (p == null)
                    return;
                send(p, "history.head");
                for (String l : lines)
                    ChatGate.say(p, Text.literal(AuthConfig.colorize(l)), false);
                if (lines.isEmpty())
                    send(p, "history.empty");
            });
        });
    }

    /** The citizen locks their own door; only an operator opens it again. */
    public void panicLock(ServerPlayerEntity player) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        submit(player, st, () -> {
            try {
                db.lockAccount(st.uuid.toString(), System.currentTimeMillis() + PANIC_LOCK_MS);
                db.audit(System.currentTimeMillis(), "PANIC_LOCK", st.uuid.toString(), st.name, Secrets.maskIp(st.ip),
                        null);
                sessions.remove(st.uuid);
                db.deleteSession(st.uuid.toString());
                server.execute(() -> {
                    // Mark the state unauthenticated BEFORE the kick: the
                    // disconnect handler stores an IP session for every
                    // authenticated player, which used to re-open the door
                    // the lock had just closed.
                    if (states.get(st.uuid) == st)
                        st.authenticated = false;
                    ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
                    if (p != null)
                        disconnect(p, text("lock.done"));
                });
            } catch (SQLException e) {
                BastionAuth.LOGGER.error("Panic lock failed for {}", st.name, e);
                sendLater(player, st, "busy");
            }
        });
    }

    /**
     * Flat audit lines for another mod's moderation screen. See
     * {@link BastionAuth#authHistory}.
     */
    public java.util.List<String> historyLines(UUID uuid, int limit) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Database.AuditRow row : db.auditOf(uuid.toString(), Math.max(1, Math.min(limit, 100)))) {
            out.add(row.at() + "|" + row.event() + "|"
                    + (row.ipMasked() == null ? "" : row.ipMasked()) + "|"
                    + (row.detail() == null ? "" : row.detail()));
        }
        return out;
    }

    /**
     * Whether this operator never resumes by IP: their own choice, or the old
     * server-wide rule.
     */
    private boolean opStrict(UUID uuid) {
        return cfg.session.opStrictOptional ? strictOps.contains(uuid) : cfg.session.disableForOps;
    }

    /**
     * The reminder every operator gets at login: what the choice is now, and the
     * button to flip it.
     */
    private void showOpStrict(ServerPlayerEntity player, UUID uuid) {
        if (!cfg.session.opStrictOptional) {
            if (cfg.session.disableForOps)
                ChatGate.say(player, text("opstrict.forced"), false);
            return;
        }
        boolean on = strictOps.contains(uuid);
        Text line = text(on ? "opstrict.on" : "opstrict.off", cfg.session.ttlMinutes);
        Text button = text(on ? "opstrict.buttonOff" : "opstrict.buttonOn").copy().styled(s -> s
                .withClickEvent(
                        new net.minecraft.text.ClickEvent.RunCommand(on ? "/auth strict off" : "/auth strict on"))
                .withHoverEvent(new net.minecraft.text.HoverEvent.ShowText(
                        text(on ? "opstrict.hoverOff" : "opstrict.hoverOn"))));
        ChatGate.say(player, line.copy().append(Text.literal(" ")).append(button), false);
    }

    /** {@code /auth strict [on|off]}: an operator's own login policy. */
    public void setOpStrict(ServerPlayerEntity player, Boolean on) {
        PlayerAuthState st = authenticatedState(player);
        if (st == null)
            return;
        if (!isOperator(player)) {
            send(player, "opstrict.notOp");
            return;
        }
        if (on == null || !cfg.session.opStrictOptional) {
            showOpStrict(player, st.uuid);
            return;
        }
        // Lowering the bar is one of the things the codeword guards.
        if (!on && codeword.protects(st.uuid)) {
            send(player, "codeword.required");
            return;
        }
        try {
            db.setStrictOp(st.uuid.toString(), on, System.currentTimeMillis());
        } catch (SQLException e) {
            BastionAuth.LOGGER.error("op strict login update failed for {}", st.name, e);
            send(player, "busy");
            return;
        }
        if (on) {
            strictOps.add(st.uuid);
            sessions.remove(st.uuid);
            executor.execute(() -> db.deleteSession(st.uuid.toString()));
        } else {
            strictOps.remove(st.uuid);
        }
        submitAudit(on ? "OP_STRICT_ON" : "OP_STRICT_OFF", st.uuid, st.name, Secrets.maskIp(st.ip), null);
        send(player, on ? "opstrict.setOn" : "opstrict.setOff");
    }

    private boolean isOperator(ServerPlayerEntity player) {
        try {
            return server.getPlayerManager().isOperator(player.getPlayerConfigEntry());
        } catch (Exception e) {
            return false;
        }
    }

    private ServerPlayerEntity findOnlineByLower(String lower) {
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (p.getGameProfile().name().toLowerCase(Locale.ROOT).equals(lower))
                return p;
        }
        return null;
    }

    private void disconnect(ServerPlayerEntity player, Text reason) {
        player.networkHandler.disconnect(reason);
    }

    private void submit(ServerPlayerEntity player, PlayerAuthState st, Runnable job) {
        try {
            executor.execute(job);
        } catch (RejectedExecutionException e) {
            st.busy.set(false);
            send(player, "busy");
        }
    }

    private void submitAdmin(ServerCommandSource source, Runnable job) {
        try {
            executor.execute(job);
        } catch (RejectedExecutionException e) {
            reply(source, "busy");
        }
    }

    private void submitAudit(String event, UUID uuid, String name, String ipMasked, String detail) {
        try {
            executor.execute(() -> db.audit(System.currentTimeMillis(), event,
                    uuid == null ? null : uuid.toString(), name, ipMasked, detail));
        } catch (RejectedExecutionException ignored) {
            // Audit is best-effort under load.
        }
    }

    private void send(ServerPlayerEntity player, String key, Object... args) {
        ChatGate.say(player, text(key, args), false);
    }

    /**
     * Sends a message on the server thread if the same connection is still present.
     */
    /** "3 д 4 ч" / "5 ч 20 мин" / "12 мин". */
    static String humanWait(long ms) {
        long min = Math.max(1, (ms + 59_999) / 60_000);
        long d = min / 1440, h = (min % 1440) / 60, m = min % 60;
        if (d > 0)
            return d + Lang.t(" д") + (h > 0 ? " " + h + Lang.t(" ч") : "");
        if (h > 0)
            return h + Lang.t(" ч") + (m > 0 ? " " + m + Lang.t(" мин") : "");
        return m + Lang.t(" мин");
    }

    private void sendLater(ServerPlayerEntity player, PlayerAuthState st, String key, Object... args) {
        server.execute(() -> {
            if (states.get(st.uuid) != st)
                return;
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(st.uuid);
            if (p != null)
                send(p, key, args);
        });
    }

    private void reply(ServerCommandSource source, String key, Object... args) {
        ServerPlayerEntity p = source.getPlayer();
        if (p != null)
            ChatGate.speak(p, () -> source.sendFeedback(() -> text(key, args), false));
        else
            source.sendFeedback(() -> text(key, args), false);
    }

    private void replyLine(ServerCommandSource source, String line) {
        Text t = Text.literal(AuthConfig.colorize(line));
        ServerPlayerEntity p = source.getPlayer();
        if (p != null)
            ChatGate.speak(p, () -> source.sendFeedback(() -> t, false));
        else
            source.sendFeedback(() -> t, false);
    }

    /** The line above what a player missed while on the login screen. */
    private List<Text> heldHeader(int[] counts) {
        List<Text> lines = new ArrayList<>();
        lines.add(text("gate.held", counts[0]));
        if (counts[1] > 0)
            lines.add(text("gate.heldDropped", counts[1]));
        return lines;
    }

    private void replyLater(ServerCommandSource source, String key, Object... args) {
        server.execute(() -> reply(source, key, args));
    }

    public void noteStatusPing(SocketAddress address) {
        if (address != null) antiBot.noteStatusPing(ipOf(address), System.currentTimeMillis());
    }

    public boolean isAntiBotQuietMode() {
        return antiBot.isQuietModeActive();
    }

    public AntiBotManager antiBot() {
        return antiBot;
    }

    void escalateGuiCaptcha(ServerPlayerEntity player) {
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || st.authenticated || !st.captchaPending) return;
        BotCaptcha.start(player, st, AntiBotManager.CaptchaKind.MAP, this);
        submitAudit("CAPTCHA_REQUIRED", st.uuid, st.name, Secrets.maskIp(st.ip), st.captchaKind.name());
    }

    public void onCaptchaPassed(ServerPlayerEntity player) {
        if (player == null) return;
        PlayerAuthState st = states.get(player.getUuid());
        if (st == null || st.authenticated) return;
        long now = System.currentTimeMillis();
        st.captchaPending = false;
        var kind = st.captchaKind;
        st.captchaKind = AntiBotManager.CaptchaKind.NONE;
        if (kind == AntiBotManager.CaptchaKind.MAP) {
            SpectatorGate.finishMapCaptcha(player);
            player.networkHandler.sendPacket(new net.minecraft.network.packet.s2c.play.UpdateSelectedSlotS2CPacket(
                    player.getInventory().getSelectedSlot()));
        }
        st.joinNanos = System.nanoTime();
        st.lastReminderNanos = st.joinNanos;
        antiBot.recordCaptchaPass(st.ip, now);

        if (st.deferredFingerprint) {
            st.deferredFingerprint = false;
            snapshot(player, st, null);
            String ipHmac = isBindableIp(st.ip) ? secrets.ipHmac(st.ip) : null;
            addressSightings.note(ipHmac, st.uuid, now);
        }
        ChatGate.say(player, text("captcha.passed"), false);
        submitAudit("CAPTCHA_PASS", st.uuid, st.name, Secrets.maskIp(st.ip), kind.name());
        sendAuthPrompt(player, st, nameCache.containsKey(st.name.toLowerCase(Locale.ROOT)));
        InventoryMask.apply(player);
    }

    public void onCaptchaFailed(ServerPlayerEntity player, String reason) {
        if (player == null) return;
        PlayerAuthState st = states.get(player.getUuid());
        if (st != null) {
            antiBot.recordCaptchaFail(st.ip, System.currentTimeMillis());
            submitAudit("CAPTCHA_FAIL", st.uuid, st.name, Secrets.maskIp(st.ip), reason);
        }
        disconnect(player, text("captcha.failed"));
    }

    public void adminAntiBotStatus(ServerCommandSource source) {
        int pending = 0;
        for (PlayerAuthState st : states.values()) {
            if (!st.authenticated) pending++;
        }
        replyLine(source, "&6[AntiBot] &f" + antiBot.statusSummary(pending));
    }

    public void adminAntiBotMode(ServerCommandSource source, String rawMode) {
        try {
            AntiBotManager.Mode m = AntiBotManager.Mode.valueOf(rawMode.trim().toUpperCase(Locale.ROOT));
            antiBot.setMode(m);
            replyLine(source, "&a[AntiBot] &7Режим переключён на &f" + m + " &8(уровень: &f" + antiBot.level() + "&8)");
        } catch (IllegalArgumentException e) {
            replyLine(source, "&cИспользование: /auth antibot mode <auto|off|yellow|orange|red>");
        }
    }

    public void adminAntiBotAllow(ServerCommandSource source, String nick) {
        antiBot.allowOnce(nick);
        replyLine(source, "&a[AntiBot] &7Игрок &f" + nick + " &7добавлен в разовый пропуск.");
    }

    public void adminAntiBotClear(ServerCommandSource source) {
        antiBot.clearBlocks();
        replyLine(source, "&a[AntiBot] &7Временные блокировки подсетей и тикеты сброшены.");
    }

    public void adminAntiBotBanBot(ServerCommandSource source, String nick) {
        submitAdmin(source, () -> {
            try {
                dev.bastionauth.db.UserRecord u = db.getByNameLower(nick.toLowerCase(Locale.ROOT));
                String uuid = u != null ? u.uuid() : UUID.nameUUIDFromBytes(("OfflinePlayer:" + nick).getBytes(StandardCharsets.UTF_8)).toString();
                long now = System.currentTimeMillis();
                String by = source.getName();
                int saved = 0;
                for (String dh : db.deviceHashesOf(uuid)) {
                    db.addBotSignature("DEVICE_HASH", dh, "ban-bot:" + nick, by, now);
                    antiBot.addSignature("DEVICE_HASH", dh);
                    saved++;
                }
                String pwFp = db.pwFpOf(uuid);
                if (pwFp != null && !pwFp.isBlank()) {
                    db.addBotSignature("PW_FP", pwFp, "ban-bot:" + nick, by, now);
                    antiBot.addSignature("PW_FP", pwFp);
                    saved++;
                }
                int finalSaved = saved;
                server.execute(() -> {
                    ServerPlayerEntity target = server.getPlayerManager().getPlayer(nick);
                    if (target != null) {
                        disconnect(target, text("captcha.failed"));
                    }
                    replyLine(source, "&a[AntiBot] &7Сигнатуры аккаунта &f" + nick + " &7сохранены (" + finalSaved + " шт., отпечатки в базе оставлены).");
                });
            } catch (Exception e) {
                server.execute(() -> replyLine(source, "&cОшибка ban-bot: " + e.getMessage()));
            }
        });
    }

    public Text text(String key, Object... args) {
        return Text.literal(AuthConfig.colorize(cfg.message(key, args)));
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Loopback / unknown addresses carry no per-player identity: behind a proxy
     * without IP forwarding every player shows up as {@code 127.0.0.1}, which
     * would let anyone resume anyone else's session. Never auto-resume for those.
     */
    private static boolean isBindableIp(String ip) {
        return ip != null && !"unknown".equals(ip)
                && !"127.0.0.1".equals(ip) && !"::1".equals(ip)
                && !"0:0:0:0:0:0:0:1".equals(ip);
    }

    private static boolean isUniqueViolation(SQLException e) {
        String msg = e.getMessage();
        return msg != null && msg.contains("UNIQUE");
    }
}
