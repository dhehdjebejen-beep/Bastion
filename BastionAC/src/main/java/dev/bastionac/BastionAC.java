package dev.bastionac;

import dev.bastionac.command.ACCommands;
import dev.bastionac.config.ACConfig;
import dev.bastionac.core.Alerts;
import dev.bastionac.core.BanManager;
import dev.bastionac.core.CheckType;
import dev.bastionac.core.HistoryManager;
import dev.bastionac.core.HitboxHistory;
import dev.bastionac.core.Lang;
import dev.bastionac.core.PlayerData;
import dev.bastionac.core.ShadowTelemetry;
import dev.bastionac.core.TextFmt;
import dev.bastionac.replay.ReplayManager;
import dev.bastionac.util.SafeFiles;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.Vec3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * BastionAC — server-side anti-cheat engine (the 2.x rewrite).
 *
 * <p>Core principles: process packets exactly once (server thread), confirm
 * violations through buffers + decaying violation levels instead of single
 * events, know every legitimate movement cause (teleports, knockback,
 * explosions, slime, bubble columns, vehicles, elytra, riptide), and prefer
 * mitigation (setback/cancel) plus staff alerts over any automatic punishment.
 */
public final class BastionAC implements DedicatedServerModInitializer {
    public static final String MOD_ID = "bastionac";
    public static final Logger LOGGER = LoggerFactory.getLogger("BastionAC");

    /**
     * Read from the mod metadata (which Gradle fills from gradle.properties) so
     * the number can never drift from the jar it ships in. It did: this used to
     * be typed by hand in two places and still said 2.0 at version 2.6.1.
     */
    public static final String VERSION = FabricLoader.getInstance()
            .getModContainer(MOD_ID)
            .map(c -> c.getMetadata().getVersion().getFriendlyString())
            .orElse("unknown");

    private static volatile MinecraftServer server;
    private static volatile ACConfig config = ACConfig.defaults();
    private static volatile Path configFile;
    private static volatile MethodHandle authIsBlocked;
    /** Reflective BastionAuth bridge for the client brand string: String clientBrand(ServerPlayerEntity). */
    private static volatile MethodHandle authClientBrand;
    private static volatile boolean authBridgeDegraded;
    private static volatile long lastAuthBridgeHealthLogMs;
    /** Reflective BastionAuth→AC bridge for confirmed account links: void reportLinkedAccount(String, String, String, String). */
    private static volatile MethodHandle authReportLink;

    private static final ConcurrentHashMap<UUID, PlayerData> DATA = new ConcurrentHashMap<>();

    private static volatile long tick;
    private static volatile long lagGraceUntil;
    private static long lastTickNanos;
    private static volatile long lastTickDurationNanos;

    // ------------------------------------------------------------------
    // Static engine API (used by checks and mixins)
    // ------------------------------------------------------------------

    public static boolean enabled() {
        return server != null;
    }

    /** The live server, for components that need it outside the check flow. */
    public static MinecraftServer server() {
        return server;
    }

    /** Server-execute hook for the Minecraft-free chain-detector layer. */
    public static dev.bastionac.core.AttackChainDetector.MinecraftServerLike serverLike() {
        MinecraftServer srv = server;
        if (srv == null) return null;
        return srv::execute;
    }

    public static long serverTick() {
        return tick;
    }

    /** Duration of the last server tick, ms (telemetry). */
    public static float lastTickMs() {
        return lastTickDurationNanos / 1_000_000f;
    }

    /** True shortly after a server-side lag spike — checks pause globally. */
    public static boolean isServerLagging(long atTick) {
        return atTick < lagGraceUntil;
    }

    public static ACConfig config() {
        return config;
    }

    public static PlayerData data(ServerPlayerEntity player) {
        return DATA.get(player.getUuid());
    }

    /**
     * A mod is about to move this player itself and says so — another mod's teleport
     * arena, on the way in and on the way out. For {@code ticks} a single-packet
     * jump is re-anchored on the server's position instead of being flagged.
     *
     * <p>Why BigMove needs it when an ordinary teleport does not: the arena
     * moves a player in the middle of other things happening to them — the
     * knockout blow that ends a round is still being processed, the kit is
     * being swapped — and the owner kept seeing «рывок-телепорт» on exactly
     * those two moments while every plain /home stayed silent. The grace is
     * short, only the caller can open it, and it re-anchors on where the
     * SERVER put the player, never on what the client claims.
     */
    public static void expectServerMove(ServerPlayerEntity player, int ticks) {
        if (player == null) return;
        PlayerData d = DATA.get(player.getUuid());
        if (d == null) return;
        d.serverMoveGraceUntil = Math.max(d.serverMoveGraceUntil, tick + Math.max(1, Math.min(ticks, 200)));
    }

    /** The client's brand string via BastionAuth, or null when unavailable. */
    public static String clientBrand(ServerPlayerEntity player) {
        MethodHandle handle = authClientBrand;
        if (handle == null) return null;
        try {
            return (String) handle.invokeExact(player);
        } catch (Throwable t) {
            return null;
        }
    }

    /** BastionAuth integration: players frozen before login are not analysed. */
    public static boolean isAuthFrozen(ServerPlayerEntity player) {
        MethodHandle handle = authIsBlocked;
        if (handle == null) return false;
        try {
            return (boolean) handle.invokeExact(player);
        } catch (Throwable t) {
            reportAuthBridgeFailure("invoke " + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * BastionAuth→AC bridge receiver: a graded account-link detection lands
     * in the AC network registry so the "Сеть" tab shows it next to the
     * subnet sightings. Full form: carries the signal breakdown, the grade
     * and the composite score — the UI displays exactly what the link was
     * built from. Called on the auth worker; everything downstream is
     * thread-safe.
     */
    public static void noteLinkedAccount(String name, String uuid, String withName, String withUuid,
                                         String signals, String grade, String score) {
        dev.bastionac.core.NetworkRegistry.noteLinkedAccount(
                name, uuid, withName, withUuid, signals, grade, score);
        dev.bastionac.core.AntiEvasion.onLinkDetected(name, uuid, withName, withUuid, grade, score);
    }

    /**
     * BastionAuth→AC bridge: a graded account-link detection (name, uuid,
     * candidate name/uuid) lands in the AC network registry so the "Сеть"
     * tab shows it next to the subnet sightings. Best-effort: an absent
     * bridge never breaks the caller.
     */
    public static void reportLinkedAccount(String name, String uuid, String withName, String withUuid) {
        MethodHandle handle = authReportLink;
        if (handle == null) return;
        try {
            handle.invokeExact(name, uuid, withName, withUuid);
        } catch (Throwable t) {
            reportAuthBridgeFailure("link-invoke " + t.getClass().getSimpleName());
        }
    }

    /** Called from the packet hook when the server sends knockback/explosions. */
    public static void grantVelocity(ServerPlayerEntity player, Vec3d velocity) {
        PlayerData d = DATA.get(player.getUuid());
        if (d == null) return;
        double horiz = Math.sqrt(velocity.x * velocity.x + velocity.z * velocity.z);
        double budget = horiz * 1.6 + Math.abs(velocity.y) * 0.6 + 0.1;
        if (budget > d.velocityBudget) d.velocityBudget = budget;
        // Scale the grace with the actual knockback instead of a flat 16 ticks:
        // a strong launch needs the full window to play out, a micro-nudge barely
        // any. Combined with the ground check now staying live (limit widened by
        // the budget), a trickle of micro-knockback can no longer buy a free
        // exemption window.
        int pingTicks = player.networkHandler != null
                ? Math.min(40, Math.max(0, (player.networkHandler.getLatency() + 49) / 50))
                : 0;
        double lift = Math.max(0.0, velocity.y);
        int graceTicks = 5 + Math.min(18, (int) Math.ceil((horiz + lift) * 6.0)) + pingTicks;
        d.velocityGraceUntil = Math.max(d.velocityGraceUntil, tick + graceTicks);
        if (velocity.y > 0.05) d.upwardImpulseTick = tick;

        // Anti-KB: arm a ping-pinned verification transaction (KnockbackVerifier).
        if (config.check(CheckType.VELOCITY.key).enabled) {
            dev.bastionac.core.KnockbackVerifier.onVelocitySent(player, d, velocity.x, velocity.y, velocity.z);
        }
    }

    /** An explosion (wind charge included) reached this player: its fall is billed differently. */
    public static void noteExplosion(ServerPlayerEntity player) {
        PlayerData d = DATA.get(player.getUuid());
        if (d != null) d.lastExplosionTick = tick;
    }

    /** After an outgoing packet is queued: the Anti-KB ping goes right behind its velocity packet. */
    public static void afterPacketSent(ServerPlayerEntity player) {
        PlayerData d = DATA.get(player.getUuid());
        if (d != null && d.kbNeedPing) dev.bastionac.core.KnockbackVerifier.flushPing(player, d);
    }

    /**
     * Outgoing {@link net.minecraft.network.packet.s2c.play.PlayerRespawnS2CPacket}
     * hook: catches live respawn packets sent directly by external mods (such as
     * skin refreshers) outside {@code PlayerManager.respawnPlayer} /
     * {@code ServerPlayerEvents.AFTER_RESPAWN}, without duplicating side effects
     * on normal death respawns or cross-dimension teleports.
     */
    public static void onOutgoingRespawn(ServerPlayerEntity player,
                                         net.minecraft.network.packet.s2c.play.PlayerRespawnS2CPacket packet) {
        if (player == null || packet == null) return;
        // Normal death / End exit respawn already removed oldPlayer and fires AFTER_RESPAWN
        // synchronously with newPlayer's real spawn coordinates and world.
        if (player.isRemoved()) return;
        // Vanilla cross-dimension teleportTo sets inTeleportationState and fires
        // AFTER_PLAYER_CHANGE_WORLD (LIFE_WORLD) synchronously.
        boolean sameDimension = packet.commonPlayerSpawnInfo() != null
                && player.getEntityWorld().getRegistryKey().equals(packet.commonPlayerSpawnInfo().dimension());
        if (player.isInTeleportationState() && !sameDimension) return;
        PlayerData d = DATA.get(player.getUuid());
        if (d == null) return;
        d.lastWorld = player.getEntityWorld();
        var srv = player.getEntityWorld().getServer();
        if (srv != null && srv.isOnThread()) {
            dev.bastionac.core.FreezeManager.clearSetbackFreeze(player, d);
        }
        boolean awaitsConfirm = player.networkHandler != null
                && ((dev.bastionac.mixin.PlayNetworkHandlerAccessor) player.networkHandler)
                        .bastionac$requestedTeleportPos() != null;
        boolean first = d.applyRespawnReset(tick, config.general.joinGraceTicks, awaitsConfirm,
                player.getX(), player.getY(), player.getZ());
        if (first) {
            dev.bastionac.telemetry.Telemetry.life(player, dev.bastionac.telemetry.TelemetryFormat.LIFE_RESPAWN);
        }
    }

    /**
     * Registers a confirmed violation: adds VL, logs, alerts staff over the
     * threshold. @return true when the configured mitigation threshold is
     * reached (caller should setback/cancel).
     */
    public static boolean flag(ServerPlayerEntity player, PlayerData d, CheckType type, String details) {
        return flag(player, d, type, details, 1.0);
    }

    /**
     * @param weightMultiplier scales the VL this violation is worth. Lets a
     *        check grade severity — a CPS of 25 is not the same evidence as a
     *        CPS of 15, and waiting the same number of flags for both would
     *        either be too slow for the blatant case or too harsh for the
     *        borderline one.
     */
    public static boolean flag(ServerPlayerEntity player, PlayerData d, CheckType type,
                               String details, double weightMultiplier) {
        ACConfig cfg = config;
        ACConfig.CheckCfg check = cfg.check(type.key);
        if (!check.enabled) return false;
        // Already scheduled for a kick — stop accumulating VL and re-scheduling.
        if (d.punished) return true;

        // ARMED chain: the player's correlated pattern demands stricter
        // thresholds. Applied to the alert threshold only (the staff-facing
        // signal), never to the ban ladder — the chain consequences are
        // handled by the chain layer itself.
        double alertVl = check.alertVl;
        if (dev.bastionac.core.AttackChainDetector.isWatched(player.getUuid())) {
            alertVl *= dev.bastionac.core.AttackChainDetector.severityMultiplier(player.getUuid());
        }
        // Staff and frozen (pre-login) connections are never analysed for
        // punishment; the alert/kick path below still logs the violation.
        boolean staff = BanManager.isExemptOperator(player);

        // Proactive mode: the flag is evidence for Argus; whether it may also
        // set back / cancel / kick is Argus's call (core.Proactive).
        boolean proactive = dev.bastionac.core.Proactive.enabled();
        boolean mayMitigate = dev.bastionac.core.Proactive.mayMitigate(player.getUuid(), type);
        d.lastFlagType = type;

        double vl = d.vl.add(type, check.weight * Math.max(0.0, weightMultiplier));
        if (cfg.general.logViolationsToConsole) {
            LOGGER.info("[VL] {} {} -> {} ({})", d.name, type.key, String.format("%.1f", vl), details);
        }
        MinecraftServer srv = server;
        boolean willAlert = srv != null && vl >= alertVl
                && d.vl.tryAlert(type, System.currentTimeMillis(), cfg.general.alertCooldownSeconds * 1000L);
        long flagNow = System.currentTimeMillis();
        boolean collectEvidence = willAlert || flagNow - d.lastFlagEvidenceMs >= 1000L;
        java.util.Map<String, String> evidence = collectEvidence ? ShadowTelemetry.evidence(player, d) : null;
        if (collectEvidence) d.lastFlagEvidenceMs = flagNow;
        dev.bastionac.core.AcJournal.write("flag", d.name, player.getUuidAsString(), type.key, vl, details, evidence);
        dev.bastionac.telemetry.Telemetry.flag(player, type.key, vl, details);
        // EDR chain feed: a borderline flag below the alert threshold is a
        // probe; reaching the alert threshold is an exploit event. Individually
        // either may be noise — the chain detector is what makes the pattern.
        if (vl >= alertVl) {
            dev.bastionac.core.AttackChainDetector.exploit(
                    new dev.bastionac.core.ChainPlayerAdapter(player), type.key, details);
        } else if (check.weight * Math.max(0.0, weightMultiplier) > 0) {
            dev.bastionac.core.AttackChainDetector.probe(
                    new dev.bastionac.core.ChainPlayerAdapter(player), type.key, details);
        }
        // Freeze the ring-buffer context on the first alert of this check, so
        // the retrospective review sees the packets that led up to it. Later
        // alerts of the same episode extend nothing — the dump is the moment.
        if (vl >= alertVl
                && d.vl.tryDump(type, System.currentTimeMillis(), 60_000L)) {
            java.nio.file.Path dump = dev.bastionac.core.PlayerContextBuffer.snapshot(player,
                    type.key + " " + String.format(java.util.Locale.ROOT, "%.1f", vl) + " — " + details);
            dev.bastionac.core.AcJournal.write("dump", d.name, player.getUuidAsString(), type.key, vl,
                    dump == null ? Lang.t("контекст пуст — дамп не записан") : dump.getFileName().toString(), null);
        }
        if (willAlert) {
            Alerts.send(srv, player, type, vl, details);
            HistoryManager.recordAlert(player, type, vl, details + dev.bastionac.core.ClientVersion.observation(
                    dev.bastionac.core.ClientVersion.legacy(d.clientProtocol)), evidence);
            // An alert opens (or feeds) an Argus case: the analyzer reads the whole session around it.
            dev.bastionac.argus.Argus.signal(player, dev.bastionac.argus.Signal.Kind.ALERT,
                    type.key + " VL " + String.format(java.util.Locale.ROOT, "%.1f", vl) + ": " + details);
            // Evasion watch: a staff alert landing arms the panic-pause pattern.
            dev.bastionac.core.EvasionTracker.onAlert(player);
            // An alert counts toward the progressive auto-tempban — not in
            // proactive mode, where the ban is Argus's verdict.
            if (!proactive && BanManager.onAlert(player, type)) {
                d.punished = true; // banned — stop piling on this tick
                return true;
            }
        } else if (check.weight * Math.max(0.0, weightMultiplier) > 0) {
            HistoryManager.recordFlag(player, type, vl, details, evidence);
        }

        if (mayMitigate && cfg.general.kickEnabled && check.kickVl > 0 && vl >= check.kickVl && srv != null) {
            d.punished = true; // one-shot: guarantees a single kick + announcement
            srv.execute(() -> punish(srv, player, type));
            return true;
        }
        if (staff && vl >= alertVl) {
            // Nothing else to escalate for staff; keep the mitigation answer honest.
            return mayMitigate && check.mitigateVl > 0 && vl >= check.mitigateVl;
        }

        return mayMitigate && check.mitigateVl > 0 && vl >= check.mitigateVl;
    }

    /**
     * The "instant setback" setting, for the flag just raised: in proactive
     * mode it bites only where that flag may mitigate.
     */
    public static boolean instantSetback(PlayerData d) {
        return config.general.instantMovementSetback
                && dev.bastionac.core.Proactive.mayMitigate(d.uuid, d.lastFlagType);
    }

    /** Runs on the server thread: announces the kick and disconnects the player.
     *  Called at most once per player thanks to the {@code punished} one-shot. */
    private static void punish(MinecraftServer srv, ServerPlayerEntity player, CheckType type) {
        if (player.networkHandler == null) return;
        ACConfig.Messages m = config.messages;
        String name = player.getGameProfile().name();
        PlayerData d = DATA.get(player.getUuid());
        if (d != null) d.kickedByAc = true;
        LOGGER.warn("[KICK] {} kicked by check {}", name, type.key);
        dev.bastionac.telemetry.Telemetry.acAction(player.getUuid(), dev.bastionac.telemetry.TelemetryFormat.ACT_KICK,
                Lang.t("кик по проверке ") + type.key);
        dev.bastionac.argus.Argus.signal(player.getUuid(), name,
                dev.bastionac.argus.Signal.Kind.AC_KICK, type.key);
        HistoryManager.recordPunishment(HistoryManager.Kind.KICK, player.getUuid(), name, type.key, 0, Lang.t("авто-кик по VL"));
        if (m.announceKickToEveryone) {
            srv.getPlayerManager().broadcast(
                    TextFmt.applied(Lang.t(m.kickBroadcast), Map.of("name", name, "check", type.key)), false);
        }
        String screen = m.revealCheckToPlayer ? Lang.t(m.kickScreen) + "\n&8(" + type.key + ")" : Lang.t(m.kickScreen);
        player.networkHandler.disconnect(TextFmt.applied(screen, Map.of("name", name)));
    }

    /** Pushes the punishment policy into the chain detector (config load / reload / GUI edit). */
    public static void applyChainPolicy() {
        ACConfig.Punishment p = config.punishment;
        dev.bastionac.core.AttackChainDetector.configure(p.chainWindowMinutes, p.chainWatchDistinctChecks,
                p.chainBanDistinctChecks, p.chainProbeBurstWindowSeconds, p.chainProbeBurstDistinctChecks,
                p.banExcludedChecks);
    }

    public static void reloadConfig(Consumer<String> feedback) {
        try {
            config = ACConfig.loadOrCreate(configFile, warning -> LOGGER.warn("{}", warning));
            applyLanguage();
            applyChainPolicy();
            feedback.accept(Lang.t("§a[BAC] Конфигурация перезагружена"));
        } catch (Exception e) {
            LOGGER.error("Config reload failed", e);
            feedback.accept(Lang.t("§c[BAC] Ошибка перезагрузки: ") + e.getMessage());
        }
    }

    /**
     * Persists the current in-memory config to disk. Because checks read
     * {@link #config()} live every tick, mutating a field already takes effect
     * instantly; this just makes the change survive a restart.
     */
    public static void saveConfig() {
        Path f = configFile;
        ACConfig cfg = config;
        if (f == null || cfg == null) return;
        try {
            cfg.saveTo(f);
            applyChainPolicy();
        } catch (Exception e) {
            LOGGER.error("Failed to save config", e);
        }
    }

    /** Switches to the configured language; a language that does not exist leaves the current one. */
    private static void applyLanguage() {
        if (!Lang.use(config.language, w -> LOGGER.warn("{}", w))) config.language = Lang.code();
    }

    /**
     * Switches the language live and writes it to config.json. Returns false
     * when there is no such language.
     */
    public static boolean setLanguage(String code) {
        if (!Lang.use(code, w -> LOGGER.warn("{}", w))) return false;
        config.language = Lang.code();
        saveConfig();
        return true;
    }

    /** Resets a player's accumulated violation levels (admin action). */
    public static boolean clearViolations(ServerPlayerEntity player) {
        PlayerData d = DATA.get(player.getUuid());
        if (d == null) return false;
        d.vl.clearAll();
        d.punished = false;
        return true;
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    public void onInitializeServer() {
        // The language comes first: command argument names are translated
        // when the commands are registered, before the server starts.
        Path langDir = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
        Lang.setDir(langDir);
        Lang.use(ACConfig.peekLanguage(langDir.resolve("config.json")), w -> LOGGER.warn("{}", w));

        ServerLifecycleEvents.SERVER_STARTING.register(srv -> {
            try {
                Path dir = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
                Files.createDirectories(dir);
                configFile = dir.resolve("config.json");
                config = ACConfig.loadOrCreate(configFile, warning -> LOGGER.warn("{}", warning));
                applyLanguage();
                dev.bastionac.core.FreezeManager.load(dir);
            } catch (Exception e) {
                LOGGER.error("Failed to load config, using defaults", e);
                config = ACConfig.defaults();
            }
            resolveAuthIntegration();
            applyChainPolicy();
            try {
                Path dir = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
                BanManager.init(srv, dir);
                HistoryManager.init(dir);
                dev.bastionac.core.PlayerContextBuffer.init(FabricLoader.getInstance().getGameDir());
                dev.bastionac.core.AcJournal.init(FabricLoader.getInstance().getGameDir());
            } catch (Exception e) {
                LOGGER.error("Failed to init BanManager/HistoryManager", e);
            }
            server = srv;
            try {
                dev.bastionac.telemetry.Telemetry.init(FabricLoader.getInstance().getGameDir());
                dev.bastionac.argus.Argus.init(FabricLoader.getInstance().getConfigDir().resolve(MOD_ID),
                        FabricLoader.getInstance().getGameDir());
            } catch (Exception e) {
                LOGGER.error("Failed to start telemetry/Argus; checks run without them", e);
            }
            LOGGER.info("BastionAC active: {} checks, alerts {}, setback {}, auto-tempban {}",
                    CheckType.values().length,
                    config.general.alertsToOps ? "on" : "off",
                    config.general.setbackEnabled ? "on" : "off",
                    config.punishment.autoTempbanEnabled ? "on" : "off");
        });

        ReplayManager.register();
        ServerLifecycleEvents.SERVER_STOPPING.register(srv -> {
            ReplayManager.shutdown();
            dev.bastionac.checks.PacketGuard.shutdown();
            dev.bastionac.argus.Argus.shutdown();
            dev.bastionac.telemetry.Telemetry.shutdown();
            server = null;
            dev.bastionac.core.EspShield.shutdown();
            dev.bastionac.core.EntityKnowledge.shutdown();
            dev.bastionac.core.ChannelLedger.shutdown();
            BanManager.shutdown();
            HistoryManager.saveNow(); // blocking on purpose — the process is going away
            dev.bastionac.core.AcJournal.flush();
            SafeFiles.flush();        // drain anything the I/O thread still holds
            HitboxHistory.clear();
            DATA.clear();
        });

        // Authoritative damage veto: guarantees a flagged combat hit deals no
        // damage even if the packet cancel is bypassed.
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> dev.bastionac.core.Guard.call("damage hook", () -> {
            // NoFall evidence: remember that vanilla actually tried to charge
            // this player for a fall. The check compares the descent it
            // measured itself against whether this ever fired — an outcome
            // test, so it does not care how the client faked its landing.
            if (entity instanceof ServerPlayerEntity hurt) {
                dev.bastionac.telemetry.Telemetry.damage(hurt, amount, source.getName(),
                        source.getAttacker() == null ? 0 : source.getAttacker().getId());
            }
            if (entity instanceof ServerPlayerEntity victim
                    && source.isIn(net.minecraft.registry.tag.DamageTypeTags.IS_FALL)) {
                PlayerData vd = DATA.get(victim.getUuid());
                if (vd != null) {
                    vd.lastFallDamageTick = tick;
                    vd.fallDamageRaw += amount;
                }
            }
            // A staff-frozen player can neither be hurt nor hurt anyone.
            if (entity instanceof ServerPlayerEntity fv && dev.bastionac.core.FreezeManager.isStaffFrozen(fv.getUuid())) {
                return false;
            }
            if (source.getAttacker() instanceof ServerPlayerEntity fa
                    && dev.bastionac.core.FreezeManager.isStaffFrozen(fa.getUuid())) {
                return false;
            }
            if (source.getAttacker() instanceof ServerPlayerEntity attacker) {
                PlayerData d = DATA.get(attacker.getUuid());
                // Same-tick match for melee (damage is applied synchronously in the
                // attack packet handler), with a 1-tick slack so a hit whose damage
                // resolves on the next tick is still vetoed rather than slipping.
                if (d != null) {
                    long since = tick - d.attackVetoTick;
                    if (since >= 0 && since <= 1) return false;
                }
            }
            return true;
        }, true));

        ServerPlayConnectionEvents.JOIN.register((handler, sender, srv) -> dev.bastionac.core.Guard.run("join", () -> {
            ServerPlayerEntity player = handler.player;
            PlayerData d = new PlayerData(player.getUuid(), player.getGameProfile().name());
            d.joinGraceUntil = tick + Math.max(200, config.general.joinGraceTicks);
            d.authFrozen = isAuthFrozen(player);
            if (d.authFrozen) d.timer.requestReset();
            d.lastWorld = player.getEntityWorld();
            d.resolveProtocol(dev.bastionac.core.ClientVersion.protocolOf(player.getUuid()));
            d.resetMovement(player.getX(), player.getY(), player.getZ());
            DATA.put(player.getUuid(), d);
            LOGGER.info("[BAC] Подключился {} ({}) — версия клиента: {}",
                    player.getGameProfile().name(), player.getUuid(), d.clientVersionLabel);
            dev.bastionac.core.FreezeManager.onJoin(player);
            dev.bastionac.core.PlayerContextBuffer.attach(player);
            dev.bastionac.core.ReconTracker.attach(player);
            dev.bastionac.core.EvasionTracker.attach(player);
            dev.bastionac.core.XrayTracker.attach(player, d);
            dev.bastionac.telemetry.Telemetry.attach(player);
            dev.bastionac.core.NetworkRegistry.noteName(player.getUuid(), player.getGameProfile().name());
            dev.bastionac.core.NetworkRegistry.noteJoin(player);
            // Staff signal (never an action): the joiner's subnet matches a
            // recent ban's subnet. Checked after the join completes.
            srv.execute(() -> {
                dev.bastionac.core.NetworkRegistry.checkJoinOnBannedIp(player);
                dev.bastionac.core.AntiEvasion.onJoin(player);
            });
        }));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, srv) -> srv.execute(() -> dev.bastionac.core.Guard.run("disconnect", () -> {
            dev.bastionac.core.ChannelLedger.forget(((dev.bastionac.mixin.CommonNetworkHandlerAccessor) handler).bastionac$connection());
            ServerPlayerEntity player = handler.player;
            if (player == null) return;
            // A delayed disconnect must not clear a replacement connection's UUID-scoped state.
            var current = srv.getPlayerManager().getPlayer(player.getUuid());
            if (current != null && current.networkHandler != handler) return;
            dev.bastionac.checks.PacketGuard.forget(player.getUuid());
            PlayerData leaving = DATA.get(player.getUuid());
            String sessionFile = dev.bastionac.telemetry.Telemetry.currentFile(player.getUuid());
            dev.bastionac.telemetry.Telemetry.detach(player.getUuid());
            dev.bastionac.core.EspShield.forget(player);
            dev.bastionac.core.OreShield.forget(player);
            dev.bastionac.core.Guard.run("argus disconnect", () -> dev.bastionac.argus.Argus.onDisconnect(
                    player.getUuid(), player.getGameProfile().name(), sessionFile));
            dev.bastionac.core.EntityKnowledge.forget(player.getUuid());
            dev.bastionac.core.Guard.run("freeze disconnect", () -> dev.bastionac.core.FreezeManager.onDisconnect(player));
            DATA.remove(player.getUuid());
            Alerts.forget(player.getUuid());
            HitboxHistory.remove(player.getId());
            dev.bastionac.core.PlayerContextBuffer.forget(player.getUuid());
            dev.bastionac.core.ReconTracker.forget(player.getUuid());
            dev.bastionac.core.EvasionTracker.forget(player.getUuid());
            dev.bastionac.core.AttackRate.forget(player.getUuid());
            // Context signal only (never a ban input): the player closed the
            // connection themselves in the same tick a kick was scheduled but
            // before it ran. Our own kick is not evasion — that mistake turned
            // every kick into a week-long ban.
            if (leaving != null && leaving.punished && !leaving.kickedByAc) {
                dev.bastionac.core.AttackChainDetector.evasion(
                        new dev.bastionac.core.ChainPlayerAdapter(player),
                        "left-before-kick", "closed the connection while a kick was scheduled");
            }
            // The chain itself deliberately survives the rejoin — see
            // AttackChainDetector's javadoc. It is pruned by time, not by
            // disconnect, so a relog cannot reset the score.
        })));

        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> dev.bastionac.core.Guard.run("respawn", () -> {
            PlayerData d = DATA.get(newPlayer.getUuid());
            if (d == null) return;
            d.lastWorld = newPlayer.getEntityWorld();
            dev.bastionac.core.FreezeManager.onRespawn(newPlayer, d);
            boolean awaitsConfirm = newPlayer.networkHandler != null && ((dev.bastionac.mixin.PlayNetworkHandlerAccessor)
                    newPlayer.networkHandler).bastionac$requestedTeleportPos() != null;
            boolean first = d.applyRespawnReset(tick, config.general.joinGraceTicks, awaitsConfirm,
                    newPlayer.getX(), newPlayer.getY(), newPlayer.getZ());
            if (first) {
                dev.bastionac.telemetry.Telemetry.life(newPlayer, dev.bastionac.telemetry.TelemetryFormat.LIFE_RESPAWN);
            }
        }));

        // Dimension travel (nether/End portals, End exit) repositions the
        // player without a requestTeleport, so movement checks would otherwise
        // see a huge single-packet jump. Reset and grant a solid grace here —
        // this is what killed the "BigMove on End exit" false positive.
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register((player, origin, destination) -> dev.bastionac.core.Guard.run("world change", () -> {
            // Anti-ESP starts from nothing in the new world, as viewer and as target. Answers cached
            // in a minigame arena (where the shield shows everyone) must not carry over and show a
            // player through walls for the few ticks until the next judgement.
            dev.bastionac.core.EspShield.forget(player);
            PlayerData d = DATA.get(player.getUuid());
            if (d == null) return;
            // A minigame arena holds its players frozen at the start (minigame arena) and moves them
            // about with its own teleports; the first half-minute there gave Timer alerts .
            d.respawnGraceUntil = Math.max(d.respawnGraceUntil, tick + 100);
            d.lastWorld = destination;
            dev.bastionac.core.FreezeManager.onRespawn(player, d);
            boolean awaitsConfirm = player.networkHandler != null
                    && ((dev.bastionac.mixin.PlayNetworkHandlerAccessor) player.networkHandler)
                            .bastionac$requestedTeleportPos() != null;
            d.afterWorldChange(awaitsConfirm, player.getX(), player.getY(), player.getZ(), tick);
            dev.bastionac.telemetry.Telemetry.life(player, dev.bastionac.telemetry.TelemetryFormat.LIFE_WORLD);
            d.clearMining();
            d.resetMovement(player.getX(), player.getY(), player.getZ());
            d.resetMovePackets();
        }));

        // Begin before C2S packet handlers execute in this tick. This only resets
        // counters for the shadow telemetry; the anti-cheat tick cadence remains
        // unchanged and all enforcement stays in its existing paths.
        ServerTickEvents.START_SERVER_TICK.register(srv -> dev.bastionac.core.Guard.run("tick start", () ->
                ShadowTelemetry.beginTick(tick + 1, lastTickDurationNanos)));

        ServerTickEvents.END_SERVER_TICK.register(srv -> dev.bastionac.core.Guard.run("tick", () -> {
            tick++;
            long nano = System.nanoTime();
            lastTickDurationNanos = lastTickNanos == 0 ? 0 : nano - lastTickNanos;
            if (lastTickDurationNanos > 300_000_000L) {
                // Severe server stall — pause timing-sensitive checks for 1.5s.
                lagGraceUntil = Math.max(lagGraceUntil, tick + 30);
            } else if (lastTickDurationNanos > 120_000_000L) {
                // Moderate spike — brief 0.75s guard so minor GC hiccups do not blind live checks.
                lagGraceUntil = Math.max(lagGraceUntil, tick + 15);
            }
            lastTickNanos = nano;

            dev.bastionac.core.Guard.run("hitbox history", () -> HitboxHistory.snapshot(srv));
            dev.bastionac.core.Guard.run("history", () -> HistoryManager.tick(tick));
            dev.bastionac.core.Guard.run("telemetry", () -> dev.bastionac.telemetry.Telemetry.tick(srv, tick));
            dev.bastionac.core.Guard.run("argus", () -> dev.bastionac.argus.Argus.tick(srv, tick));
            if (tick % 20 == 0) dev.bastionac.core.Guard.run("entity knowledge", dev.bastionac.core.EntityKnowledge::sweep);
            dev.bastionac.core.Guard.run("freeze", () -> dev.bastionac.core.FreezeManager.tick(srv, tick));
            dev.bastionac.core.Guard.run("esp shield", () -> dev.bastionac.core.EspShield.tick(srv, tick));
            dev.bastionac.core.Guard.run("ore shield", () -> dev.bastionac.core.OreShield.tick(srv, tick));

            // Staff-presence feed for the evasion tracker: every admin join
            // or approach arms the "collapse" watch on busy players. Cheap —
            // the nearby-variant only runs when admins are online at all.
            if (tick % 20 == 0) {
                List<ServerPlayerEntity> staff = new java.util.ArrayList<>();
                for (ServerPlayerEntity p : srv.getPlayerManager().getPlayerList()) {
                    if (dev.bastionac.core.Alerts.isAdmin(p) && !isAuthFrozen(p)) staff.add(p);
                }
                if (!staff.isEmpty()) {
                    for (ServerPlayerEntity p : srv.getPlayerManager().getPlayerList()) {
                        if (dev.bastionac.core.Alerts.isAdmin(p)) continue;
                        for (ServerPlayerEntity admin : staff) {
                            dev.bastionac.core.EvasionTracker.onStaffNearby(p, admin);
                        }
                        dev.bastionac.core.EvasionTracker.evaluate(p);
                    }
                }
            }

            // Totem pops, read off the server's own use statistic every tick:
            // AutoTotem is judged by how soon after one the off hand refills.
            for (ServerPlayerEntity p : srv.getPlayerManager().getPlayerList()) {
                PlayerData pd = DATA.get(p.getUuid());
                if (pd == null) continue;
                boolean frozen = isAuthFrozen(p);
                if (frozen) {
                    pd.authFrozen = true;
                    pd.timer.requestReset();
                } else if (pd.authFrozen) {
                    pd.authFrozen = false;
                    pd.joinGraceUntil = Math.max(pd.joinGraceUntil, tick + Math.max(200, config.general.joinGraceTicks));
                    pd.timer.requestReset();
                    pd.timerBuffer = 0;
                }
                dev.bastionac.checks.ClientChecks.tickTotem(p, pd);
            }

            // Brand/channel consistency: one verdict per session, a few
            // seconds in, once the client has declared what it can receive.
            if (tick % 20 == 0) {
                for (ServerPlayerEntity p : srv.getPlayerManager().getPlayerList()) {
                    PlayerData pd = DATA.get(p.getUuid());
                    if (pd == null) continue;
                    if (pd.brandChecked) {
                        if (pd.clientProtocol < 0 && dev.bastionac.core.ClientVersion.viaPresent())
                            pd.resolveProtocol(dev.bastionac.core.ClientVersion.protocolOf(p.getUuid()));
                        dev.bastionac.telemetry.Telemetry.clientInfo(p, pd.brand);
                        continue;
                    }
                    if (pd.brand == null) pd.brand = clientBrand(p);
                    pd.resolveProtocol(dev.bastionac.core.ClientVersion.protocolOf(p.getUuid()));
                    dev.bastionac.checks.ClientChecks.checkBrand(p, pd);
                    if (pd.brandChecked) {
                        dev.bastionac.telemetry.Telemetry.clientInfo(p, pd.brand);
                        int pingMs = dev.bastionac.telemetry.Telemetry.measuredPing(p);
                        if (pingMs == 0) dev.bastionac.telemetry.Telemetry.probePing(p);
                        LOGGER.info("[BAC] Клиент {}: версия {}, бренд «{}», пинг {} мс",
                                p.getGameProfile().name(), pd.clientVersionLabel,
                                pd.brand != null ? pd.brand : "?", pingMs);
                    }
                }
            }

            if (tick % 20 == 0) {
                ACConfig cfg = config;
                for (PlayerData d : DATA.values()) {
                    for (CheckType type : CheckType.values()) {
                        d.vl.decay(cfg.check(type.key).decayPerSecond, 1.0, type);
                    }
                }
            }

            // Alert windows of players who left (or simply went quiet) are pruned
            // by age, never on disconnect: the window has to survive a rejoin or
            // a cheater one alert short of the ban threshold just relogs.
            // Chain maps follow the same policy now (AttackChainDetector.sweep).
            if (tick % 1200 == 0) {
                BanManager.sweep(System.currentTimeMillis());
                dev.bastionac.core.AttackChainDetector.sweep();
            }

            ACConfig.General general = config.general;
            if (general.shadowTelemetryEnabled && general.shadowConsoleReports
                    && tick % general.shadowReportIntervalTicks == 0) {
                LOGGER.info("[SHADOW] {}", ShadowTelemetry.summary());
            }
        }));

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                ACCommands.register(dispatcher));

        // Telemetry: every block a player breaks, with how exposed it was while it still stood.
        net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, be) -> {
            if (player instanceof ServerPlayerEntity sp) dev.bastionac.core.Guard.run("break telemetry", () -> dev.bastionac.telemetry.Telemetry.beforeBreak(sp, pos));
            return true;
        });
        net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, be) -> {
            if (player instanceof ServerPlayerEntity sp) dev.bastionac.core.Guard.run("break telemetry", () -> dev.bastionac.telemetry.Telemetry.broken(sp, pos, state));
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayerEntity sp) {
                dev.bastionac.core.Guard.run("death telemetry", () -> dev.bastionac.telemetry.Telemetry.life(sp, dev.bastionac.telemetry.TelemetryFormat.LIFE_DEATH));
            }
        });

        LOGGER.info("BastionAC {} loaded", VERSION);
    }

    private static void resolveAuthIntegration() {
        if (!FabricLoader.getInstance().isModLoaded("bastionauth")) {
            authIsBlocked = null;
            authReportLink = null;
            authClientBrand = null;
            authBridgeDegraded = false;
            return;
        }
        try {
            Class<?> cls = Class.forName("dev.bastionauth.BastionAuth");
            authIsBlocked = null;
            authReportLink = null;
            authIsBlocked = MethodHandles.publicLookup().findStatic(cls, "isBlocked",
                    MethodType.methodType(boolean.class, ServerPlayerEntity.class));
            // Optional: the client brand, captured by BastionAuth during the
            // configuration phase (before a player object exists, which is why
            // the anti-cheat cannot read it itself). Absent on older builds.
            try {
                authClientBrand = MethodHandles.publicLookup().findStatic(cls, "clientBrand",
                        MethodType.methodType(String.class, ServerPlayerEntity.class));
            } catch (ReflectiveOperationException ignored) {
                authClientBrand = null;
            }
            // Optional bridge: BastionAuth exposes reportLinkedAccount so its
            // graded link detections reach the AC network registry (the
            // "Сеть" tab). Absent in older auth builds — degrade silently.
            try {
                authReportLink = MethodHandles.publicLookup().findStatic(cls, "reportLinkedAccount",
                        MethodType.methodType(void.class, String.class, String.class, String.class, String.class));
            } catch (ReflectiveOperationException ignored) {
                authReportLink = null;
            }
            authBridgeDegraded = false;
            LOGGER.info("BastionAuth integration active: frozen players are exempt from checks");
        } catch (ReflectiveOperationException e) {
            authIsBlocked = null;
            authReportLink = null;
            reportAuthBridgeFailure("resolve " + e.getClass().getSimpleName());
        }
    }

    /** Emits a bounded operational health signal; it never changes player policy. */
    private static void reportAuthBridgeFailure(String reason) {
        authBridgeDegraded = true;
        ShadowTelemetry.recordAuthBridgeFailure();
        long now = System.currentTimeMillis();
        if (now - lastAuthBridgeHealthLogMs >= 60_000L) {
            lastAuthBridgeHealthLogMs = now;
            LOGGER.warn("[HEALTH] BastionAuth bridge degraded: {}; pre-login exemption cannot be verified", reason);
        }
    }
}
