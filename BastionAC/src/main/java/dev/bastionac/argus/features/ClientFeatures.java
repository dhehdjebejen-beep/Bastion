package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;

import java.util.List;
import java.util.Locale;

/**
 * What the client says it is. The big Russian clients (Nursultan, Celestial,
 * Expensive and their forks) hide their channels and call themselves
 * vanilla, so this rarely fires on them — but the free and open ones, and
 * careless pastes, still announce themselves, and an announcement is a fact.
 */
public final class ClientFeatures {

    /**
     * Channel namespaces of known cheat clients and cheat-only mods. A legit
     * client never registers these. Matched on the namespace before the ':'.
     * Only unambiguous names: "celestial", "future", "impact" and the like
     * are also the names of honest mods (Celestial is a custom-sky mod).
     */
    static final List<String> CHEAT_NAMESPACES = List.of(
            "meteor-client", "meteorclient", "wurst", "liquidbounce", "thunderhack", "catlean", "boze",
            "rusherhack", "aristois", "bleachhack", "coffeeclient", "nursultan", "wexside", "akrien",
            "seedcracker");

    /** Known honest client brands (exact match or prefix). Unknown brands are noted for staff, never punished alone. */
    static final List<String> KNOWN_BRANDS = List.of(
            "vanilla", "minecraft", "fabric", "forge", "neoforge", "quilt", "optifine",
            "lunar", "lunarclient", "badlion", "feather", "labymod", "geyser",
            "horizon", "prism", "modrinth", "fml", "paper", "purpur");

    public static boolean isKnownBrand(String rawBrand) {
        if (rawBrand == null) return true;
        String b = rawBrand.trim().toLowerCase(Locale.ROOT);
        if (b.isEmpty() || b.equals("?") || b.equals("unknown")) return true;
        for (String ok : KNOWN_BRANDS) {
            if (b.equals(ok) || b.startsWith(ok + ":") || b.startsWith(ok + " ") || b.startsWith(ok + "-") || b.startsWith(ok + "/")) {
                return true;
            }
        }
        return false;
    }

    private ClientFeatures() {}

    public static void analyze(SessionData s, FeatureSet out) {
        analyze(List.of(s), out);
    }

    public record Finding(SessionData.ClientSnapshot snapshot, String cheatChannel, boolean spoof) {
        private int priority() {
            return (cheatChannel == null ? 0 : 2) + (spoof ? 1 : 0);
        }
    }

    /** Keep a witnessed declaration across reconnects, but never combine independent flags from
     * different snapshots. For equivalent evidence report the latest complete snapshot. */
    public static Finding analyze(List<SessionData> sessions, FeatureSet out) {
        Finding best = null;
        for (SessionData s : sessions) {
            var snapshots = s.clients.isEmpty() && s.brand != null
                    ? List.of(new SessionData.ClientSnapshot(s.startMs, s.brand, s.channels)) : s.clients;
            for (var snapshot : snapshots) {
                String brand = snapshot.brand().trim().toLowerCase(Locale.ROOT);
                boolean spoof = (brand.equals("vanilla") || brand.equals("minecraft"))
                        && snapshot.channels().stream().anyMatch(ch -> !ch.startsWith("minecraft:"));
                Finding f = new Finding(snapshot, cheatChannel(snapshot.channels()), spoof);
                if (best == null || f.priority() > best.priority()
                        || f.priority() == best.priority() && snapshot.time() >= best.snapshot().time()) best = f;
            }
        }
        if (best != null) {
            out.flag("cli.cheat_channel", best.cheatChannel() != null);
            out.flag("cli.brand_spoof", best.spoof());
        }
        return best;
    }

    private static String cheatChannel(List<String> channels) {
        for (String ch : channels) {
            String ns = ch.toLowerCase(Locale.ROOT);
            int colon = ns.indexOf(':');
            if (colon > 0) ns = ns.substring(0, colon);
            for (String bad : CHEAT_NAMESPACES) {
                if (ns.equals(bad) || ns.startsWith(bad + "-") || ns.startsWith(bad + "_")) return ch;
            }
        }
        return null;
    }
}
