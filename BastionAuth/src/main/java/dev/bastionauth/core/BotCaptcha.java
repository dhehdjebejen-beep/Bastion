package dev.bastionauth.core;

import net.minecraft.server.network.ServerPlayerEntity;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates active anti-bot captcha challenges ({@link GuiCaptcha} and
 * {@link MapCaptcha}) per pending connection.
 */
public final class BotCaptcha {

    public static final class Session {
        public final AntiBotManager.CaptchaKind kind;
        public volatile GuiCaptcha.Challenge guiChallenge;
        public volatile String mapCode;
        public volatile int mapVariant;
        public volatile long openedAtMs;
        public volatile int wrongTries;

        public Session(AntiBotManager.CaptchaKind kind) {
            this.kind = kind;
            this.openedAtMs = System.currentTimeMillis();
        }
    }

    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();

    private BotCaptcha() {}

    public static boolean isPending(UUID id) {
        return id != null && SESSIONS.containsKey(id);
    }

    public static boolean hasActiveMapCaptcha(UUID id) {
        Session s = id == null ? null : SESSIONS.get(id);
        return s != null && s.kind == AntiBotManager.CaptchaKind.MAP;
    }

    public static boolean isCaptchaScreen(ServerPlayerEntity player) {
        return player != null && player.currentScreenHandler instanceof GuiCaptcha.CaptchaScreenHandler;
    }

    public static boolean clear(UUID id) {
        return id != null && SESSIONS.remove(id) != null;
    }

    public static void start(ServerPlayerEntity player, PlayerAuthState st, AntiBotManager.CaptchaKind kind, AuthManager am) {
        if (player == null || st == null || kind == AntiBotManager.CaptchaKind.NONE) return;
        boolean escalated = st.captchaKind == AntiBotManager.CaptchaKind.GUI && kind == AntiBotManager.CaptchaKind.MAP;
        st.captchaPending = true;
        st.captchaKind = kind;
        st.captchaShownAtMillis = System.currentTimeMillis();

        if (kind == AntiBotManager.CaptchaKind.GUI) {
            Session s = new Session(AntiBotManager.CaptchaKind.GUI);
            s.guiChallenge = GuiCaptcha.generate();
            SESSIONS.put(st.uuid, s);
            ChatGate.say(player, am.text("captcha.gui.prompt"), false);
            GuiCaptcha.open(player, s.guiChallenge, am);
        } else {
            Session s = new Session(AntiBotManager.CaptchaKind.MAP);
            s.mapCode = MapCaptcha.generateCode(4);
            s.mapVariant = 0;
            SESSIONS.put(st.uuid, s);
            ChatGate.say(player, am.text(escalated ? "captcha.gui.escalated" : "captcha.map.prompt"), false);
            MapCaptcha.sendVirtualMap(player, s.mapCode, s.mapVariant, "Код проверки");
        }
    }

    public static void refreshMapIfActive(ServerPlayerEntity player) {
        if (player == null) return;
        Session s = SESSIONS.get(player.getUuid());
        if (s != null && s.kind == AntiBotManager.CaptchaKind.MAP && s.mapCode != null) {
            MapCaptcha.sendVirtualMap(player, s.mapCode, s.mapVariant, "Код проверки");
        }
    }

    public static void reopenOrRefresh(ServerPlayerEntity player, AuthManager am) {
        if (player == null) return;
        Session s = SESSIONS.get(player.getUuid());
        if (s == null) {
            ChatGate.say(player, am.text("captcha.none"), false);
            return;
        }
        if (s.kind == AntiBotManager.CaptchaKind.GUI) {
            s.openedAtMs = System.currentTimeMillis();
            GuiCaptcha.open(player, s.guiChallenge, am);
        } else {
            s.mapVariant++;
            MapCaptcha.sendVirtualMap(player, s.mapCode, s.mapVariant, "Код проверки");
            ChatGate.say(player, am.text("captcha.map.refreshed"), false);
        }
    }

    public static void handleGuiClick(ServerPlayerEntity player, int slotIndex, AuthManager am) {
        if (player == null) return;
        Session s = SESSIONS.get(player.getUuid());
        if (s == null || s.kind != AntiBotManager.CaptchaKind.GUI || s.guiChallenge == null) return;
        long now = System.currentTimeMillis();
        // Ignore inhumanly fast packet clicks (<500ms after opening)
        if (now - s.openedAtMs < 500L) return;

        if (slotIndex == s.guiChallenge.targetSlot()) {
            SESSIONS.remove(player.getUuid());
            player.closeHandledScreen();
            am.onCaptchaPassed(player);
            return;
        }

        s.wrongTries++;
        if (s.wrongTries >= 2) {
            // Escalate from GUI to MapCaptcha instead of harsh kick
            player.closeHandledScreen();
            am.escalateGuiCaptcha(player);
        } else {
            s.guiChallenge = GuiCaptcha.generate();
            s.openedAtMs = now;
            ChatGate.say(player, am.text("captcha.gui.retry"), false);
            GuiCaptcha.open(player, s.guiChallenge, am);
        }
    }

    /** Returns true if the player had an active captcha and the input was consumed. */
    public static boolean handleAnswer(ServerPlayerEntity player, String rawInput, AuthManager am) {
        if (player == null) return false;
        Session s = SESSIONS.get(player.getUuid());
        if (s == null) return false;
        if (s.kind == AntiBotManager.CaptchaKind.GUI) {
            ChatGate.say(player, am.text("captcha.gui.prompt"), false);
            GuiCaptcha.open(player, s.guiChallenge, am);
            return true;
        }
        String clean = rawInput == null ? "" : rawInput.trim().toUpperCase(java.util.Locale.ROOT);
        if (clean.equals(s.mapCode)) {
            SESSIONS.remove(player.getUuid());
            am.onCaptchaPassed(player);
            return true;
        }
        s.wrongTries++;
        if (s.wrongTries >= 3) {
            SESSIONS.remove(player.getUuid());
            am.onCaptchaFailed(player, "wrong_map_code");
            return true;
        }
        s.mapCode = MapCaptcha.generateCode(4);
        s.mapVariant++;
        ChatGate.say(player, am.text("captcha.map.wrong", 3 - s.wrongTries), false);
        MapCaptcha.sendVirtualMap(player, s.mapCode, s.mapVariant, "Код проверки");
        return true;
    }

    public static void tickPlayer(ServerPlayerEntity player, PlayerAuthState st, AuthManager am) {
        Session s = SESSIONS.get(st.uuid);
        if (s == null) return;
        if (s.kind == AntiBotManager.CaptchaKind.GUI && !(player.currentScreenHandler instanceof GuiCaptcha.CaptchaScreenHandler)) {
            s.openedAtMs = System.currentTimeMillis();
            GuiCaptcha.open(player, s.guiChallenge, am);
        }
    }
}
