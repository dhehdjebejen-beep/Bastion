package dev.bastionac.core;

import dev.bastionac.BastionAC;

import java.util.ArrayList;
import java.util.List;

/**
 * Reflection bridge to BastionAuth's link register.
 *
 * <p>The composite link analysis and its permanent ledger belong to
 * BastionAuth — it owns the device fingerprints, the IP HMACs and the password
 * fingerprints the correlation is built from, and it is the gate every other
 * mod asks "are these two one person". What lives here is only the admin's
 * view of it: staff already open the anti-cheat panel to look at a player, and
 * the link register is the same kind of question.
 *
 * <p>Resolved the same way every other cross-mod call in this codebase is:
 * by name, once, with every failure meaning "BastionAuth is absent or older".
 * An absent auth mod leaves the network tab showing its own subnet sightings
 * and nothing else — never an error, never a crash.
 */
public final class AuthLinks {

    /** Separator BastionAuth joins encoded row fields with. */
    private static final String SEP = "\u0001";
    /** Practical cap for the panel; the ledger itself is unbounded. */
    public static final int MAX_ROWS = 300;

    private static volatile boolean resolved;
    private static volatile java.lang.reflect.Method ledger;
    private static volatile java.lang.reflect.Method setVerdict;
    private static volatile java.lang.reflect.Method setAll;
    private static volatile java.lang.reflect.Method unreviewed;
    private static volatile java.lang.reflect.Method uuidOfName;

    private AuthLinks() {}

    /** One pair as the panel needs it. Everything is already a display string. */
    public record Link(String uuidA, String nameA, String uuidB, String nameB,
                       int bestScore, String bestGrade, String signals,
                       String verdict, String verdictBy, long verdictAt, String note,
                       long firstSeen, long lastSeen, int times) {

        /** True when no human has ruled on this pair yet. */
        public boolean unreviewed() {
            return verdict == null || verdict.isBlank() || "NEW".equals(verdict);
        }

        /** True when the pair exists only because staff declared it. */
        public boolean manual() {
            return "manual".equals(signals);
        }
    }

    private static synchronized void resolve() {
        if (resolved) return;
        resolved = true;
        try {
            Class<?> cls = Class.forName("dev.bastionauth.BastionAuth");
            ledger = cls.getMethod("linkLedger", String.class, int.class);
            setVerdict = cls.getMethod("setLinkVerdict", String.class, String.class,
                    String.class, String.class, String.class);
            setAll = cls.getMethod("setVerdictForAllLinksOf", String.class, String.class,
                    String.class, String.class);
            unreviewed = cls.getMethod("unreviewedLinks");
            uuidOfName = cls.getMethod("uuidOfName", String.class);
        } catch (Throwable t) {
            ledger = null;
            setVerdict = null;
            setAll = null;
            unreviewed = null;
            uuidOfName = null;
            // Absent is fine; installed-but-mismatched is a silent desync of
            // the two mods and must be visible.
            if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("bastionauth")) {
                dev.bastionac.BastionAC.LOGGER.error("BastionAuth is installed but the account-link bridge "
                        + "does not match it ({}); the link register is unavailable until both mods are updated "
                        + "together.", t.toString());
            }
        }
    }

    // 3.7.0 b21: the dossier and address bans of BastionAuth 1.15. Resolved apart from the link
    // register: an older BastionAuth has the register but not these, and the panel keeps working.
    private static volatile boolean dossierResolved;
    private static volatile java.lang.reflect.Method dossier;
    private static volatile java.lang.reflect.Method banAddresses;
    private static volatile java.lang.reflect.Method notifyCheatBan;
    private static volatile java.lang.reflect.Method clearCheatBan;
    private static volatile java.lang.reflect.Method deleteLink;
    private static volatile java.lang.reflect.Method deleteAllLinksOf;

    private static synchronized void resolveDossier() {
        if (dossierResolved) return;
        dossierResolved = true;
        try {
            Class<?> cls = Class.forName("dev.bastionauth.BastionAuth");
            dossier = cls.getMethod("dossier", String.class);
            banAddresses = cls.getMethod("banAddresses", String.class, long.class, String.class, String.class);
            try {
                notifyCheatBan = cls.getMethod("notifyCheatBan",
                        String.class, String.class, String.class, long.class, String.class);
                clearCheatBan = cls.getMethod("clearCheatBan", String.class);
            } catch (Throwable ignored) {
                notifyCheatBan = null;
                clearCheatBan = null;
            }
            try {
                deleteLink = cls.getMethod("deleteLink", String.class, String.class, String.class, String.class);
                deleteAllLinksOf = cls.getMethod("deleteAllLinksOf", String.class, String.class, String.class);
            } catch (Throwable ignored) {
                deleteLink = null;
                deleteAllLinksOf = null;
            }
        } catch (Throwable t) {
            dossier = null;
            banAddresses = null;
            notifyCheatBan = null;
            clearCheatBan = null;
            deleteLink = null;
            deleteAllLinksOf = null;
        }
    }

    /** Notifies BastionAuth about a cheat/evasion ban so short-term IP quarantine can arm. */
    public static void notifyCheatBan(java.util.UUID uuid, String name, String rawIp, long quarantineMinutes, String reason) {
        if (uuid == null || quarantineMinutes <= 0) return;
        resolveDossier();
        if (notifyCheatBan == null) return;
        try {
            notifyCheatBan.invoke(null, uuid.toString(), name, rawIp, quarantineMinutes, reason);
        } catch (Throwable ignored) {
        }
    }

    /** Clears IP quarantine in BastionAuth when an account is unbanned or forgiven. */
    public static void clearCheatBan(java.util.UUID uuid) {
        if (uuid == null) return;
        resolveDossier();
        if (clearCheatBan == null) return;
        try {
            clearCheatBan.invoke(null, uuid.toString());
        } catch (Throwable ignored) {
        }
    }

    /** The authentication's dossier lines for an account (legacy colour codes), or empty. */
    @SuppressWarnings("unchecked")
    public static java.util.List<String> dossier(String uuidOrName) {
        resolveDossier();
        if (dossier == null) return java.util.List.of();
        try {
            Object r = dossier.invoke(null, uuidOrName);
            return r instanceof java.util.List<?> l ? (java.util.List<String>) l : java.util.List.of();
        } catch (Throwable t) {
            return java.util.List.of();
        }
    }

    /** Bans every address of an account, offline too; minutes &lt; 0 = forever. Returns the report line. */
    public static String banAddresses(String uuidOrName, long minutes, String reason, String by) {
        resolveDossier();
        if (banAddresses == null) return "§cАвторизация без бана по IP (нужна BastionAuth 1.15).";
        try {
            return String.valueOf(banAddresses.invoke(null, uuidOrName, minutes, reason, by));
        } catch (Throwable t) {
            return "§cОшибка: " + t;
        }
    }

    /** The registered uuid behind a name, or null when there is no such account. */
    public static String uuidOfName(String name) {
        resolve();
        if (uuidOfName == null || name == null || name.isBlank()) return null;
        try {
            Object id = uuidOfName.invoke(null, name);
            String s = id == null ? "" : String.valueOf(id);
            return s.isEmpty() ? null : s;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Whether the register is reachable at all — the panel says so rather than showing an empty list. */
    public static boolean available() {
        resolve();
        return ledger != null;
    }

    /**
     * The register, unreviewed pairs first. Pass a uuid for one account's
     * pairs, or null for everything.
     */
    @SuppressWarnings("unchecked")
    public static List<Link> links(String uuidOrNull, int limit) {
        resolve();
        if (ledger == null) return List.of();
        List<Link> out = new ArrayList<>();
        try {
            Object raw = ledger.invoke(null, uuidOrNull, Math.min(Math.max(1, limit), MAX_ROWS));
            if (!(raw instanceof List<?> rows)) return List.of();
            for (Object row : (List<Object>) rows) {
                Link link = decode(String.valueOf(row));
                if (link != null) out.add(link);
            }
        } catch (Throwable t) {
            BastionAC.LOGGER.debug("Link register unavailable: {}", t.toString());
        }
        return out;
    }

    /** Fields, in the order BastionAuth encodes them. */
    static Link decode(String encoded) {
        String[] f = encoded.split(SEP, -1);
        if (f.length < 14) return null;
        try {
            return new Link(f[0], blankToQuestion(f[1]), f[2], blankToQuestion(f[3]),
                    Integer.parseInt(f[4]), f[5], f[6],
                    f[7].isEmpty() ? "NEW" : f[7], f[8], Long.parseLong(f[9]), f[10],
                    Long.parseLong(f[11]), Long.parseLong(f[12]), Integer.parseInt(f[13]));
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static String blankToQuestion(String s) {
        return s == null || s.isBlank() ? "?" : s;
    }

    /** Files a decision about one pair. False when the register is absent or refused it. */
    public static boolean setVerdict(String uuidA, String uuidB, String verdict, String by, String note) {
        resolve();
        if (setVerdict == null) return false;
        try {
            return Boolean.TRUE.equals(setVerdict.invoke(null, uuidA, uuidB, verdict, by, note));
        } catch (Throwable t) {
            return false;
        }
    }

    /** One decision for every pair an account is part of. Returns rows changed. */
    public static int setVerdictForAll(String uuid, String verdict, String by, String note) {
        resolve();
        if (setAll == null) return 0;
        try {
            Object n = setAll.invoke(null, uuid, verdict, by, note);
            return n instanceof Integer i ? i : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Whether the connected BastionAuth supports deleting links from the register. */
    public static boolean canDelete() {
        resolveDossier();
        return deleteLink != null;
    }

    /** Archives and removes one pair from the active ledger (may re-form if the same client rejoins). */
    public static boolean deleteLink(String uuidA, String uuidB, String by, String reason) {
        resolveDossier();
        if (deleteLink == null) return false;
        try {
            return Boolean.TRUE.equals(deleteLink.invoke(null, uuidA, uuidB, by, reason));
        } catch (Throwable t) {
            return false;
        }
    }

    /** Archives and removes all links involving {@code uuid}. Returns rows removed. */
    public static int deleteAllLinks(String uuid, String by, String reason) {
        resolveDossier();
        if (deleteAllLinksOf == null) return 0;
        try {
            Object n = deleteAllLinksOf.invoke(null, uuid, by, reason);
            return n instanceof Integer i ? i : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** How many strong pairs nobody has ruled on. */
    public static int unreviewedCount() {
        resolve();
        if (unreviewed == null) return 0;
        try {
            Object n = unreviewed.invoke(null);
            return n instanceof Integer i ? i : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ display

    /** Russian label for a verdict id. Kept here so the panel never imports BastionAuth. */
    public static String verdictLabel(String verdict) {
        return switch (verdict == null ? "NEW" : verdict) {
            case "TRUSTED" -> Lang.t("Доверенная");
            case "WATCH" -> Lang.t("Под наблюдением");
            case "ALT" -> Lang.t("Мультиаккаунт");
            default -> Lang.t("Не проверена");
        };
    }

    /** Legacy colour code the verdict is painted in. */
    public static String verdictColour(String verdict) {
        return switch (verdict == null ? "NEW" : verdict) {
            case "TRUSTED" -> "&a";
            case "WATCH" -> "&6";
            case "ALT" -> "&c";
            default -> "&e";
        };
    }

    /** What the verdict does to the gates, in one line. */
    public static String verdictEffect(String verdict) {
        return switch (verdict == null ? "NEW" : verdict) {
            case "TRUSTED" -> Lang.t("Без ограничений между ними; реферальный бонус — одно лицо");
            case "WATCH" -> Lang.t("Ограничения действуют, связь просмотрена");
            case "ALT" -> Lang.t("Ограничения действуют всегда, без оглядки на оценку");
            default -> Lang.t("Решает оценка связи");
        };
    }

    /** Russian label for one analysis signal token. */
    public static String signalName(String token) {
        return switch (token) {
            case "device" -> Lang.t("устройство");
            case "profile" -> Lang.t("отпечаток клиента");
            case "launcher-uuid" -> Lang.t("UUID лаунчера");
            case "mods" -> Lang.t("набор модов");
            case "ip" -> Lang.t("IP-адрес");
            case "host" -> Lang.t("адрес входа");
            case "name" -> Lang.t("похожий ник");
            case "timing" -> Lang.t("время регистрации");
            case "password" -> Lang.t("тот же пароль");
            case "manual" -> Lang.t("заведена вручную");
            default -> token;
        };
    }
}
