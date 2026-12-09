package dev.bastionauth.core;

import dev.bastionauth.BastionAuth;
import dev.bastionauth.mixin.InteractionManagerInvoker;
import net.minecraft.command.permission.PermissionLevel;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.world.GameMode;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Spectator until the password (1.11).
 *
 * <h2>Why</h2>
 * {@link StateMask} drew a survival player on the login screen, but the tab
 * list still carried the account's real game mode — the client reads its own
 * mode from there too. Rather than chase every packet that names a mode, the
 * player simply <em>is</em> a spectator until proven: the join packet, the tab
 * list and the abilities all say so, the HUD has no hearts, armour or hotbar to
 * leak, nobody can hurt or see them, and the freeze holds as before.
 *
 * <h2>The real mode is never lost</h2>
 * It is switched before the join packet without a packet, kept here, written
 * back for every save of the player (the autosave and the one on disconnect),
 * and restored on login. A saved mode that is unknown comes back as survival;
 * saved spectator comes back as spectator only for operators with permission
 * level 2+ ({@link PermissionLevel#GAMEMASTERS}), otherwise survival so the
 * gate never lets a non-staff player keep spectator across logins.
 *
 * <h2>Not while the agreement is owed</h2>
 * The agreement volumes need a visible hotbar. Map captcha also needs the
 * first-person hand, so it temporarily replaces the waiting mode with adventure.
 */
public final class SpectatorGate {

    private record Modes(GameMode mode, GameMode previous, GameMode waiting) {}

    private static final Map<UUID, Modes> REAL = new ConcurrentHashMap<>();

    private SpectatorGate() {}

    private static boolean enabled() {
        AuthManager m = BastionAuth.manager();
        return m != null && m.config().protection.spectatorBeforeLogin;
    }

    /** Mode shown by the account-state mask while the connection is frozen. */
    public static GameMode maskedMode(ServerPlayerEntity p) {
        Modes real = REAL.get(p.getUuid());
        return real == null ? GameMode.SURVIVAL : real.waiting();
    }

    private static boolean agreementOnFile(ServerPlayerEntity p) {
        AuthManager m = BastionAuth.manager();
        return m != null && m.hasAcceptedAgreement(p);
    }

    /** What the player goes back to: their own mode (spectator only if OP level >= 2), or survival. */
    static GameMode restoreTarget(GameMode saved, boolean keepSpectator) {
        if (saved == null) return GameMode.SURVIVAL;
        if (saved == GameMode.SPECTATOR && !keepSpectator) return GameMode.SURVIVAL;
        return saved;
    }

    /** Reads the server's configured op level directly so PermissionFreezeMixin does not mask it. */
    private static boolean keepsSpectator(ServerPlayerEntity p) {
        if (p == null) return false;
        try {
            MinecraftServer server = p.getEntityWorld().getServer();
            if (server == null) return false;
            return server.getPermissionLevel(p.getPlayerConfigEntry())
                    .getLevel()
                    .isAtLeast(PermissionLevel.GAMEMASTERS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static GameMode restored(ServerPlayerEntity p, Modes real) {
        return restoreTarget(real.mode(), keepsSpectator(p));
    }

    private static void silently(ServerPlayerEntity p, GameMode mode, GameMode previous) {
        ((InteractionManagerInvoker) p.interactionManager).bastionauth$setGameMode(mode, previous);
    }

    /**
     * At the very start of {@code onPlayerConnect}: nothing has been sent yet,
     * so the switch needs no packet and the join packet already says spectator.
     */
    public static void atConnect(ServerPlayerEntity p) {
        if (!enabled() || p == null || REAL.containsKey(p.getUuid())) return;
        try {
            if (!agreementOnFile(p)) return;
            GameMode mode = p.interactionManager.getGameMode();
            REAL.put(p.getUuid(), new Modes(mode, p.interactionManager.getPreviousGameMode(), GameMode.SPECTATOR));
            silently(p, GameMode.SPECTATOR, mode);
        } catch (Throwable t) {
            REAL.remove(p.getUuid());
            BastionAuth.LOGGER.warn("Could not hold {} as a spectator: {}", p.getGameProfile().name(), t.toString());
        }
    }

    /** For a player already in the world: /logout, the agreement just accepted. */
    public static void enter(ServerPlayerEntity p) {
        if (!enabled() || p == null || REAL.containsKey(p.getUuid())) return;
        try {
            if (!agreementOnFile(p)) return;
            REAL.put(p.getUuid(), new Modes(p.interactionManager.getGameMode(),
                    p.interactionManager.getPreviousGameMode(), GameMode.SPECTATOR));
            p.changeGameMode(GameMode.SPECTATOR);
        } catch (Throwable t) {
            BastionAuth.LOGGER.warn("Could not hold {} as a spectator: {}", p.getGameProfile().name(), t.toString());
        }
    }

    /** The map must be visible in the first-person hand throughout the challenge. */
    static void showMapCaptcha(ServerPlayerEntity p) {
        Modes real = REAL.get(p.getUuid());
        if (real != null && real.waiting() == GameMode.ADVENTURE && p.getGameMode() == GameMode.ADVENTURE) return;
        if (real == null) {
            real = new Modes(p.getGameMode(), p.interactionManager.getPreviousGameMode(), GameMode.ADVENTURE);
        } else {
            real = new Modes(real.mode(), real.previous(), GameMode.ADVENTURE);
        }
        REAL.put(p.getUuid(), real);
        p.changeGameMode(GameMode.ADVENTURE);
        if (StateMask.masked(p)) StateMask.apply(p);
    }

    /** Resume the normal pre-login mode while keeping the authentication freeze in place. */
    static void finishMapCaptcha(ServerPlayerEntity p, boolean agreementDone) {
        Modes real = REAL.get(p.getUuid());
        if (real == null || real.waiting() != GameMode.ADVENTURE) return;
        if (enabled() && agreementDone) {
            REAL.put(p.getUuid(), new Modes(real.mode(), real.previous(), GameMode.SPECTATOR));
            p.changeGameMode(GameMode.SPECTATOR);
        } else {
            leave(p);
        }
        if (StateMask.masked(p)) StateMask.apply(p);
    }

    /** The account is proven: back to the real mode, announced to everybody as any change is. */
    public static void leave(ServerPlayerEntity p) {
        if (p == null) return;
        Modes real = REAL.remove(p.getUuid());
        if (real == null) return;
        GameMode target = restored(p, real);
        try {
            p.changeGameMode(target);
            // The previous mode is the server's business (F3+F4); put back silently.
            silently(p, target, real.previous());
        } catch (Throwable t) {
            BastionAuth.LOGGER.error("Could not give {} their game mode back: {}", p.getGameProfile().name(), t.toString());
        }
    }

    /** Before a save: the real mode, silently. */
    public static void beforeSave(ServerPlayerEntity p) {
        Modes real = p == null ? null : REAL.get(p.getUuid());
        if (real != null) silently(p, restored(p, real), real.previous());
    }

    /** After a save: restore the current pre-login mode silently. */
    public static void afterSave(ServerPlayerEntity p) {
        Modes real = p == null ? null : REAL.get(p.getUuid());
        if (real != null) silently(p, real.waiting(), restored(p, real));
    }

    /** Leaving without the password: the real mode goes back for good, before the final save. */
    public static void onRemove(ServerPlayerEntity p) {
        if (p == null) return;
        Modes real = REAL.remove(p.getUuid());
        if (real != null) silently(p, restored(p, real), real.previous());
    }
}
