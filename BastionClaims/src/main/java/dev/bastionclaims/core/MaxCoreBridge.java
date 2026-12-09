package dev.bastionclaims.core;

import dev.bastionclaims.util.Lang;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.BlockState;
import net.minecraft.registry.Registries;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;

import java.lang.reflect.Method;

/**
 * Reflection bridge to MaxCore's build mode.
 *
 * <p>Builders are trusted citizens, not operators, so WorldEdit opens up for
 * them — under exactly the same block rules as their creative menu. Resolved
 * reflectively so this mod still runs on a server without MaxCore, where build
 * mode simply does not exist and WorldEdit stays operator-only.
 */
public final class MaxCoreBridge {

    private static volatile boolean resolved;
    private static volatile Method isActive;
    private static volatile Method allowedBlockId;
    private static volatile Method warmup;
    private static volatile Method treasuryCharge;
    private static volatile Method treasuryCannotAfford;
    private static volatile Method treasuryReachable;
    private static volatile Method moneyFormat;

    public record ChargeResult(boolean ok, String errorMessage) {}

    private static void resolve() {
        if (resolved) return;
        resolved = true;
        if (!FabricLoader.getInstance().isModLoaded("maxcore")) return;
        try {
            isActive = Class.forName("dev.maxcore.manager.BuildModeManager")
                    .getMethod("isActive", ServerPlayerEntity.class);
            allowedBlockId = Class.forName("dev.maxcore.manager.CreativeRules")
                    .getMethod("allowedBlockId", String.class);
        } catch (ReflectiveOperationException e) {
            isActive = null;
            allowedBlockId = null;
        }
        try {
            warmup = Class.forName("dev.maxcore.manager.TeleportWarmupService")
                    .getMethod("beginNamed", ServerPlayerEntity.class, String.class, java.util.function.Consumer.class);
        } catch (ReflectiveOperationException e) {
            warmup = null;
        }
        try {
            Class<?> treasury = Class.forName("dev.maxcore.economy.Treasury");
            treasuryCharge = treasury.getMethod("charge", ServerPlayerEntity.class, long.class, String.class, String.class);
            treasuryCannotAfford = treasury.getMethod("cannotAfford", ServerPlayerEntity.class, long.class);
            treasuryReachable = treasury.getMethod("reachable", ServerPlayerEntity.class);
            Class<?> money = Class.forName("dev.maxcore.economy.Money");
            moneyFormat = money.getMethod("format", long.class);
        } catch (ReflectiveOperationException e) {
            treasuryCharge = null;
            treasuryCannotAfford = null;
            treasuryReachable = null;
            moneyFormat = null;
        }
    }

    /**
     * One line about MaxCore's state for the access report. The claim mod can
     * say "allowed" perfectly correctly while build mode blocks the click a
     * moment later, and from the player's chair those look identical.
     */
    public static String stateLine(ServerPlayerEntity p) {
        resolve();
        if (isActive == null) return Lang.t("&8Режим стройки: мод MaxCore не отвечает");
        return isBuilding(p)
                ? Lang.t("&e⚠ Режим стройки: &cВКЛ&e — хранилища и сундуки закрывает ОН, не приват")
                : Lang.t("&7Режим стройки: &aВЫКЛ");
    }

    /**
     * Runs {@code then} after MaxCore's teleport warmup (three seconds standing still), the same
     * as /home and /spawn there. Without MaxCore it runs at once, as before.
     */
    public static void afterWarmup(ServerPlayerEntity p, java.util.function.Consumer<ServerPlayerEntity> then) {
        resolve();
        if (warmup == null) {
            then.accept(p);
            return;
        }
        try {
            warmup.invoke(null, p, "CLAIM", then);
        } catch (ReflectiveOperationException e) {
            then.accept(p);
        }
    }

    /** Whether this player is currently in MaxCore's build mode. */
    public static boolean isBuilding(ServerPlayerEntity p) {
        resolve();
        if (isActive == null || p == null) return false;
        try {
            return Boolean.TRUE.equals(isActive.invoke(null, p));
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /**
     * Whether a builder may use this block. Always true for anyone who is not
     * in build mode — operators keep unrestricted WorldEdit.
     */
    public static boolean mayUseBlock(ServerPlayerEntity p, BlockState state) {
        if (!isBuilding(p)) return true;
        if (allowedBlockId == null) return false;
        Identifier id = Registries.BLOCK.getId(state.getBlock());
        if (id == null) return false;
        try {
            return Boolean.TRUE.equals(allowedBlockId.invoke(null, id.toString()));
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /** Whether MaxCore's Treasury economy API is available for claim expansion purchases. */
    public static boolean hasEconomy() {
        resolve();
        return treasuryCharge != null && treasuryCannotAfford != null && treasuryReachable != null;
    }

    /** Formats an amount in kopecks using MaxCore's Money.format, with a plain rouble fallback. */
    public static String formatMoney(long kopecks) {
        resolve();
        if (moneyFormat != null) {
            try {
                Object r = moneyFormat.invoke(null, kopecks);
                if (r instanceof String s) return s;
            } catch (ReflectiveOperationException ignored) {
            }
        }
        long rub = kopecks / 100L;
        long kop = Math.abs(kopecks % 100L);
        String formattedRub = String.format(java.util.Locale.ROOT, "%,d", rub).replace(',', ' ');
        return kop == 0 ? formattedRub + " ₽" : formattedRub + "." + String.format(java.util.Locale.ROOT, "%02d", kop) + " ₽";
    }

    /** Total reachable balance (wallet + deposit) in kopecks, or {@code -1} when economy is unavailable. */
    public static long reachable(ServerPlayerEntity p) {
        if (p == null) return -1L;
        resolve();
        if (treasuryReachable == null) return -1L;
        try {
            Object r = treasuryReachable.invoke(null, p);
            return r instanceof Number n ? n.longValue() : -1L;
        } catch (ReflectiveOperationException e) {
            return -1L;
        }
    }

    /** Charges {@code kopecks} from wallet + deposit via MaxCore Treasury into StateFund. */
    public static ChargeResult charge(ServerPlayerEntity p, long kopecks, String reason, String detail) {
        if (p == null || !hasEconomy()) {
            return new ChargeResult(false, Lang.t("&cПокупка недоступна: экономика сервера не отвечает."));
        }
        try {
            Object res = treasuryCharge.invoke(null, p, kopecks, reason, detail);
            if (res == null) {
                return new ChargeResult(false, Lang.t("&cПокупка недоступна: экономика сервера не отвечает."));
            }
            boolean ok = Boolean.TRUE.equals(res.getClass().getMethod("ok").invoke(res));
            if (ok) return new ChargeResult(true, null);
            Object err = treasuryCannotAfford.invoke(null, p, kopecks);
            return new ChargeResult(false, err instanceof String s ? s : Lang.t("&cНедостаточно средств."));
        } catch (ReflectiveOperationException e) {
            return new ChargeResult(false, Lang.t("&cПокупка недоступна: экономика сервера не отвечает."));
        }
    }

    private MaxCoreBridge() {}
}
