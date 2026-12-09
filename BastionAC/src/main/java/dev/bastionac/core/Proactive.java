package dev.bastionac.core;

import dev.bastionac.BastionAC;
import dev.bastionac.config.ACConfig;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Proactive mode (3.5 beta): the checks only observe, Argus decides.
 *
 * <p>With the mode on, a check's flag still adds VL, alerts staff and opens
 * an Argus case, but its setback, cancel and kick are held back — unless the
 * check is one whose harm cannot wait for an analysis (flying, speed, timer,
 * impossible packets: {@link ACConfig.ProactiveCfg#alwaysMitigate}), or Argus
 * has already scored this player above {@link ACConfig.ProactiveCfg#enforceScore}.
 * From that score on, every check bites for that player for
 * {@link ACConfig.ProactiveCfg#enforceMinutes}. A confident guilty verdict
 * bans (Argus.proactiveVerdict). The VL ladder's own temp-bans, kicks and the
 * EDR chain ban stay silent: their evidence goes to Argus instead.
 *
 * <p>Hard physical caps that refuse an impossible action outright (a hit from
 * past 4.2 blocks, clicks over the CPS ceiling, a block clicked through a
 * wall) are not sanctions and stay as they are.
 *
 * <p>Without a working Argus the mode is off: nobody would ever decide.
 */
public final class Proactive {

    /** Linked-evasion watch state for an alt tied to a recently banned account. */
    public record HighWatchEntry(long until, String linkedBannedName, int inheritedPriorBans) {}

    /** Player → until when (epoch ms) every check may mitigate for them. */
    private static final Map<UUID, Long> ENFORCED = new ConcurrentHashMap<>();
    /** Player → HighWatch metadata while connected as a confirmed/likely link to a recent ban. */
    private static final Map<UUID, HighWatchEntry> HIGH_WATCH = new ConcurrentHashMap<>();

    private Proactive() {}

    /** Mode switched on and Argus there to decide. */
    public static boolean enabled() {
        ACConfig cfg = BastionAC.config();
        return cfg != null && cfg.proactive != null && cfg.proactive.enabled && dev.bastionac.argus.Argus.enabled();
    }

    /** Whether a flag of this check may set back / cancel / kick this player now. */
    public static boolean mayMitigate(UUID player, CheckType type) {
        if (!enabled()) return true;
        if (type != null && BastionAC.config().proactive.alwaysMitigate.contains(type.key)) return true;
        return isEnforced(player, System.currentTimeMillis());
    }

    public static boolean isEnforced(UUID player, long now) {
        Long until = ENFORCED.get(player);
        if (until == null) return false;
        if (until <= now) {
            ENFORCED.remove(player, until);
            return false;
        }
        return true;
    }

    /** Sanctions on for this player; returns true when they were not on already. */
    public static boolean enforce(UUID player, int minutes, long now) {
        Long before = ENFORCED.put(player, now + Math.max(1, minutes) * 60_000L);
        return before == null || before <= now;
    }

    /**
     * Enables immediate check enforcement and fast/escalated banning for a player
     * linked to a recent cheat ban. Returns true if HighWatch was newly armed.
     */
    public static boolean markHighWatch(UUID player, String linkedBannedName,
                                        int inheritedPriorBans, int durationMinutes, long now) {
        if (player == null) return false;
        int mins = Math.max(1, durationMinutes);
        long until = now + mins * 60_000L;
        enforce(player, mins, now);
        HighWatchEntry prev = HIGH_WATCH.get(player);
        boolean fresh = prev == null || prev.until() <= now;
        int inherited = Math.max(1, Math.max(inheritedPriorBans, prev != null && prev.until() > now ? prev.inheritedPriorBans() : 0));
        long mergedUntil = prev != null && prev.until() > until ? prev.until() : until;
        HIGH_WATCH.put(player, new HighWatchEntry(mergedUntil, linkedBannedName == null ? "?" : linkedBannedName, inherited));
        return fresh;
    }

    /** True while the player is flagged under anti-evasion HighWatch. */
    public static boolean isHighWatch(UUID player, long now) {
        return highWatchInfo(player, now) != null;
    }

    /** Active HighWatch metadata, or null when absent / expired. */
    public static HighWatchEntry highWatchInfo(UUID player, long now) {
        if (player == null) return null;
        HighWatchEntry entry = HIGH_WATCH.get(player);
        if (entry == null) return null;
        if (entry.until() <= now) {
            HIGH_WATCH.remove(player, entry);
            return null;
        }
        return entry;
    }

    /** Minutes of enforcement left (0 = none). */
    public static long minutesLeft(UUID player, long now) {
        Long until = ENFORCED.get(player);
        return until == null || until <= now ? 0 : (until - now + 59_999L) / 60_000L;
    }

    /** Staff cleared the player: sanctions and HighWatch off at once. */
    public static void clear(UUID player) {
        ENFORCED.remove(player);
        if (player != null) HIGH_WATCH.remove(player);
    }

    public static int enforcedCount(long now) {
        ENFORCED.values().removeIf(u -> u <= now);
        return ENFORCED.size();
    }
}
