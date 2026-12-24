package dev.bastionac.checks;

import dev.bastionac.BastionAC;
import dev.bastionac.core.Action;
import dev.bastionac.core.CheckType;
import dev.bastionac.core.Lang;
import dev.bastionac.core.PlayerData;
import net.minecraft.network.packet.c2s.play.ClickSlotC2SPacket;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.Set;

/**
 * Client-side facts the protocol gives away for free, judged without any
 * physics: what the client says it is, how it paces its own ticks, and
 * whether it touches the inventory while running.
 *
 * <h2>BrandSpoof</h2>
 * The server accepts vanilla clients, so a brand of {@code vanilla} is not
 * suspicious by itself — most players are exactly that. What is impossible is
 * the <em>combination</em>: a client that calls itself vanilla while also
 * declaring modded plugin channels it can receive. A real vanilla client
 * registers no channels at all (verified against the live server with a raw
 * protocol client), and a modded client cannot speak Fabric's channels
 * without a mod loader. Cheat clients with a "server spoof" module rewrite
 * the brand string and forget the channels, which is precisely this
 * contradiction. An honest modded client (Sodium, Lithium) reports its real
 * brand and is never touched by this rule.
 *
 * <p>A spoofer that also hides its channels gets through that rule, so the
 * brand is judged on facts it has a harder time keeping straight (3.1):
 * <ul>
 *   <li>the brand changed during the session — vanilla sends it once;</li>
 *   <li>a doctored string — "Vanilla", "vanilla ", colour codes, control
 *       characters, absurd length;</li>
 *   <li>no brand at all — vanilla always sends one (weak, half weight);</li>
 *   <li>a 1.21.2+ client that moves but never closes a tick with
 *       {@code ClientTickEnd}: not a vanilla packet stack, whatever it calls
 *       itself (judged on the move-packet path below).</li>
 * </ul>
 *
 * <h2>PacketOrder</h2>
 * Since 1.21.2 the client closes every one of its ticks with
 * {@code ClientTickEnd}. Between two of those, a vanilla client sends at most
 * one movement packet — it moves once per tick by construction. Two or more
 * inside a single client tick is what Blink flushes, forced Criticals
 * (micro-hop plus settle in one tick) and NoFall packet tricks all look like.
 * This is an exact protocol invariant, not a timing heuristic, so it survives
 * any amount of lag: a lagging client sends its ticks late, never twice as
 * many moves inside one.
 *
 * <h2>InvMove</h2>
 * Vanilla zeroes movement input while a screen is open — you cannot walk and
 * sort your chest. A stream of inventory clicks arriving while the player is
 * genuinely running is the InvMove module.
 */
public final class ClientChecks {

    /** Ticks after join before brand/channels have settled enough to judge. */
    private static final long BRAND_DELAY_TICKS = 140;
    /** Channel namespaces every Fabric client has; their presence alone is the tell. */
    private static final Set<String> VANILLA_BRANDS = Set.of("vanilla", "minecraft");

    // ------------------------------------------------------------------ brand

    /** Called once per player from the tick loop, a few seconds after they join. */
    public static void checkBrand(ServerPlayerEntity player, PlayerData d) {
        if (d.brandChecked) return;
        long tick = BastionAC.serverTick();
        if (d.brandCheckTick < 0) {
            d.brandCheckTick = tick + BRAND_DELAY_TICKS;
            return;
        }
        if (tick < d.brandCheckTick) return;
        d.brandChecked = true;
        if (!BastionAC.config().check(CheckType.BRANDSPOOF.key).enabled) return;

        java.util.List<String> seen = java.util.List.of();
        try {
            seen = dev.bastionac.core.BrandLedger.seen(
                    ((dev.bastionac.mixin.CommonNetworkHandlerAccessor) player.networkHandler).bastionac$connection());
        } catch (Throwable ignored) {
        }
        String brand = d.brand != null ? d.brand : seen.isEmpty() ? null : seen.get(seen.size() - 1);
        if (brand != null && !dev.bastionac.argus.features.ClientFeatures.isKnownBrand(brand)) {
            BastionAC.LOGGER.info("[BAC] Нестандартный бренд клиента у {}: «{}» (каналы: {})",
                    d.name, printable(brand), preview(sendableChannels(player)));
        }
        Set<String> channels = brand != null && VANILLA_BRANDS.contains(brand) ? sendableChannels(player) : Set.of();
        for (Finding f : brandFindings(seen, brand, channels)) {
            BastionAC.flag(player, d, CheckType.BRANDSPOOF, f.text(), f.weight());
        }
    }

    /** One BrandSpoof finding and how much it is worth. */
    record Finding(String text, double weight) {}

    /** Pure: what is wrong with what this client said about itself. */
    static java.util.List<Finding> brandFindings(java.util.List<String> seen, String brand, Set<String> modChannels) {
        java.util.List<Finding> out = new java.util.ArrayList<>();
        java.util.LinkedHashSet<String> distinct = new java.util.LinkedHashSet<>(seen);
        if (distinct.size() >= 2) {
            out.add(new Finding(Lang.t("бренд сменился за сессию: ") + String.join(" → ", quoted(distinct)), 1.0));
        }
        if (brand == null) {
            out.add(new Finding(Lang.t("клиент не прислал бренд (ванильный присылает всегда)"), 0.5));
            return out;
        }
        if (doctored(brand)) {
            out.add(new Finding(Lang.t("подделанная строка бренда «") + printable(brand) + "»", 1.0));
        }
        if (VANILLA_BRANDS.contains(brand) && !modChannels.isEmpty()) {
            out.add(new Finding(String.format(Lang.t("бренд «%s» при %d модовых каналах (%s)"),
                    brand, modChannels.size(), preview(modChannels)), 1.0));
        }
        return out;
    }

    /**
     * A brand no real launcher produces: "vanilla" in the wrong case or with
     * padding, colour codes, control characters, or a novel's length. Real
     * clients send a short plain word ("vanilla", "fabric", "forge", "lunarclient:…").
     */
    static boolean doctored(String b) {
        if (b.isEmpty() || b.length() > 64 || !b.equals(b.strip())) return true;
        if (b.equalsIgnoreCase("vanilla") && !b.equals("vanilla")) return true;
        for (int i = 0; i < b.length(); i++) {
            char c = b.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '§') return true;
        }
        return false;
    }

    private static java.util.List<String> quoted(java.util.Collection<String> l) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String s : l) out.add("«" + printable(s) + "»");
        return out;
    }

    private static String printable(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 40; i++) {
            char c = s.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? '?' : c == '§' ? '&' : c);
        }
        return sb.toString();
    }

    /**
     * A movement packet from a client that has never ended a tick. Every
     * 1.21.2+ client closes each tick with ClientTickEnd (and ViaVersion makes
     * them up for older ones), so a hundred moves without one is a hand-made
     * packet stack — a bot, a proxy-side cheat — whatever its brand says.
     */
    static boolean tickEndsMissing(int movesWithoutTickEnd, boolean viaPresent, int protocol) {
        if (movesWithoutTickEnd < 100) return false;
        return !viaPresent || protocol > 0;
    }

    /** Plugin channels the client declared it can receive, minus vanilla's own. */
    private static Set<String> sendableChannels(ServerPlayerEntity player) {
        Object conn = null;
        try {
            conn = ((dev.bastionac.mixin.CommonNetworkHandlerAccessor) player.networkHandler).bastionac$connection();
        } catch (Throwable ignored) {
        }
        java.util.Collection<net.minecraft.util.Identifier> ids = null;
        try {
            ids = net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.getSendable(player);
        } catch (Throwable ignored) {
        }
        return dev.bastionac.core.ChannelLedger.merged(conn, ids, true);
    }

    private static String preview(Set<String> channels) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String c : channels) {
            if (n++ >= 3) { sb.append(", …"); break; }
            if (n > 1) sb.append(", ");
            sb.append(c);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ packet order

    /** Called on every movement packet that carries a position or rotation. */
    public static void onMovePacket(ServerPlayerEntity player, PlayerData d) {
        if (d.tickEndKind == 2 && d.movesSinceTarget < 7) d.movesSinceTarget++;
        if (!d.sendsTickEnd) {
            d.movesWithoutTickEnd++;
            if (!d.tickEndAbsenceFlagged && tickEndsMissing(d.movesWithoutTickEnd,
                    dev.bastionac.core.ClientVersion.viaPresent(),
                    dev.bastionac.core.ClientVersion.protocolOf(player.getUuid()))) {
                d.tickEndAbsenceFlagged = true;
                BastionAC.flag(player, d, CheckType.BRANDSPOOF, d.movesWithoutTickEnd
                        + Lang.t(" пакетов движения без единого ClientTickEnd — не ванильный клиент (бренд «")
                        + (d.brand == null ? "?" : printable(d.brand)) + "»)");
            }
            return;   // no tick ends seen: no per-tick invariant to test
        }
        d.movesThisClientTick++;
    }

    /**
     * Called on every position-bearing move packet, before vanilla applies it:
     * where this client tick's packets went relative to where it started.
     */
    public static void onMovePosition(ServerPlayerEntity player, PlayerData d, double newX, double newY, double newZ) {
        if (Double.isNaN(d.tickBaseY)) d.tickBaseY = player.getY();
        if (d.tickDyCount < d.tickDys.length) d.tickDys[d.tickDyCount++] = newY - d.tickBaseY;
        if (newX == player.getX() && newY == player.getY() && newZ == player.getZ()) d.zeroMovesThisClientTick++;
    }

    /**
     * NCP step: the client climbs a full block in one tick and, to satisfy a
     * packet-by-packet checker, first reports the two heights a real jump
     * would pass through — +0.42 and +0.753 (times the step height). Wurst,
     * LiquidBounce and their forks all send exactly this pair. A vanilla
     * client sends one position a tick, so the pair itself is the signature.
     */
    static double stepHeight(double[] dys, int n) {
        if (n < 2) return 0;
        double a = dys[0], b = dys[1];
        if (a <= 0.3 || b <= a) return 0;
        double k = a / 0.42;
        double kr = Math.round(k * 2) / 2.0;   // whole or half blocks
        if (kr < 1 || Math.abs(k - kr) > 0.01) return 0;
        if (Math.abs(b - 0.753 * kr) > 0.01 * kr && Math.abs(b - 0.75 * kr) > 0.01 * kr) return 0;
        return kr;
    }

    /** Called on ClientTickEnd: closes the client's tick and judges what it contained. */
    public static void onClientTickEnd(ServerPlayerEntity player, PlayerData d) {
        long tick = BastionAC.serverTick();
        boolean first = !d.sendsTickEnd;
        d.sendsTickEnd = true;
        int moves = Math.max(0, d.movesThisClientTick - d.teleportConfirmsThisClientTick);
        int teleportConfirms = d.teleportConfirmsThisClientTick;
        d.movesThisClientTick = 0;
        d.teleportConfirmsThisClientTick = 0;
        int dyCount = d.tickDyCount;
        d.tickDyCount = 0;
        d.tickBaseY = Double.NaN;
        d.zeroMovesThisClientTick = 0;
        // Criticals: how this tick ended — standing on a floor by the client's
        // own account. A forced crit's fake hop always starts from there.
        d.groundedAtTickEnd = d.lastGroundedOnFace;
        if (first) return;
        if (player.isCreative() || player.isSpectator()) return;
        if (d.isFullyExempt(tick) || BastionAC.isServerLagging(tick) || BastionAC.isAuthFrozen(player)) return;
        if (d.isMovementExempt(tick)) return;

        // A client older than 1.21.2 has no tick ends of its own: Via cuts its
        // packets into 50 ms windows, and a jittery connection puts two honest
        // moves — a jump's +0.42 and +0.753 — into one. Counting moves per
        // tick would convict it of NCP-step and PacketOrder.
        if (d.tickEndKind == 0) {
            int proto = dev.bastionac.core.ClientVersion.protocolOf(player.getUuid());
            // Unknown while Via is still setting the connection up: ask again next tick.
            if (proto >= 0 || !dev.bastionac.core.ClientVersion.viaPresent()) {
                d.resolveProtocol(proto);
                if (d.tickEndKind == 0) d.tickEndKind = 1;
            }
        }
        if (d.tickEndKind == 2) return;

        double step = stepHeight(d.tickDys, dyCount);
        // A server teleport inside the tick (a correction onto a 15/16 path or farmland) restarts the
        // heights from the corrected Y, and the jump's own +0.42/+0.753 then read as a step
        // (3.7.0 b21: both "NCP-step" of prior incident came right after a teleport confirm).
        if (step > 0 && teleportConfirms == 0) {
            BastionAC.flag(player, d, CheckType.STEP, String.format(java.util.Locale.ROOT,
                    Lang.t("подъём на %.1f бл за тик через пакеты +%.3f/+%.3f (NCP-step)"), step, d.tickDys[0], d.tickDys[1]));
        }

        if (moves > 1) {
            // Two moves in one client tick is already impossible; a flush of ten
            // is a Blink burst. Weight the evidence by how far past one it went.
            d.packetOrderBuffer += moves >= 4 ? 2 : 1;
            if (d.packetOrderBuffer >= 4) {
                d.packetOrderBuffer = 1;
                BastionAC.flag(player, d, CheckType.PACKETORDER,
                        moves + Lang.t(" move-пакетов за один клиентский тик"));
            }
        } else {
            d.packetOrderBuffer = Math.max(0, d.packetOrderBuffer - 0.25);
        }
    }

    // ------------------------------------------------------------------ inventory move

    /** Called on every slot click. Returns CANCEL when the click must be refused. */
    public static Action onSlotClick(ServerPlayerEntity player, PlayerData d, ClickSlotC2SPacket packet) {
        long tick = BastionAC.serverTick();
        d.lastSlotClickTick = tick;
        if (player.isCreative() || player.isSpectator()) return Action.NONE;
        if (d.isFullyExempt(tick) || BastionAC.isServerLagging(tick) || BastionAC.isAuthFrozen(player)) return Action.NONE;
        if (d.isMovementExempt(tick) || player.hasVehicle()) return Action.NONE;
        if (!BastionAC.config().check(CheckType.INVMOVE.key).enabled) return Action.NONE;

        // Sprinting is the unambiguous half: vanilla cancels the sprint the
        // moment a screen opens, so a sprinting player with an open screen is
        // not a vanilla client. Plain walking is measured instead, and only
        // well above the speed a player keeps from released-key inertia.
        double moved = recentSpeed(d, tick);
        // Momentum that is not the player's own input: ice, a knockback, water.
        boolean carried = d.iceMemoryTicks > 0 || tick < d.velocityGraceUntil
                || player.isTouchingWater() || player.isInLava();
        boolean sprinting = player.isSprinting() && moved > 0.05 && !carried;
        if (!sprinting && (moved < 0.12 || carried)) {
            d.invMoveBuffer = Math.max(0, d.invMoveBuffer - 0.5);
            return Action.NONE;
        }

        d.invMoveBuffer += sprinting ? 1.5 : 1;
        if (d.invMoveBuffer >= 6) {
            d.invMoveBuffer = 2;
            if (BastionAC.flag(player, d, CheckType.INVMOVE, String.format(
                    Lang.t("клик в инвентаре на ходу (%.2f бл/тик%s)"), moved, sprinting ? Lang.t(", спринт") : ""))) {
                return Action.CANCEL;
            }
        }
        return Action.NONE;
    }

    // ------------------------------------------------------------------ rotation range

    /**
     * A vanilla client clamps its pitch to ±90° before it ever builds a
     * packet; the server only wraps it. Wurst's Tired sends pitch up to 99°,
     * hand-made packets anything at all. One flag a second at most.
     */
    public static void onRotation(ServerPlayerEntity player, PlayerData d, float pitch) {
        if (Math.abs(pitch) <= 90.0f + 1.0e-3f) return;
        long tick = BastionAC.serverTick();
        if (player.isCreative() || player.isSpectator() || d.isFullyExempt(tick)) return;
        if (tick - d.lastBadRotationFlagTick < 20) return;
        d.lastBadRotationFlagTick = tick;
        BastionAC.flag(player, d, CheckType.BADROTATION,
                String.format(java.util.Locale.ROOT, Lang.t("наклон головы %.1f° (клиент не может больше 90°)"), pitch));
    }

    // ------------------------------------------------------------------ auto totem

    /** Once per tick per player: notices a totem popping by the server's own use statistic. */
    public static void tickTotem(ServerPlayerEntity player, PlayerData d) {
        int used = player.getStatHandler().getStat(
                net.minecraft.stat.Stats.USED.getOrCreateStat(net.minecraft.item.Items.TOTEM_OF_UNDYING));
        if (d.totemsUsed >= 0 && used > d.totemsUsed) {
            d.totemPopMs = System.currentTimeMillis();
            if (BastionAC.config().general.debugChecks) BastionAC.LOGGER.info("[DEBUG autototem] {} totem popped ({} used)", d.name, used);
        }
        d.totemsUsed = used;
    }

    /** Before a slot click is applied: was the off hand already a totem? */
    public static void beforeSlotClick(ServerPlayerEntity player, PlayerData d) {
        d.offhandTotemBeforeClick = player.getOffHandStack().isOf(net.minecraft.item.Items.TOTEM_OF_UNDYING);
    }

    /**
     * After a slot click: a totem that just landed in the off hand, shortly
     * after one popped. A hand has to see the pop, open the inventory, find
     * a totem and click twice — hundreds of milliseconds on top of the ping.
     * AutoTotem does it in the same tick the pop arrives.
     */
    public static void afterSlotClick(ServerPlayerEntity player, PlayerData d) {
        if (BastionAC.config().general.debugChecks) {
            BastionAC.LOGGER.info("[DEBUG autototem] {} click: before={} after={} popMs={}", d.name,
                    d.offhandTotemBeforeClick, player.getOffHandStack().getItem(), d.totemPopMs);
        }
        if (d.offhandTotemBeforeClick || d.totemPopMs < 0) return;
        if (!player.getOffHandStack().isOf(net.minecraft.item.Items.TOTEM_OF_UNDYING)) return;
        long gap = System.currentTimeMillis() - d.totemPopMs;
        d.totemPopMs = -1;   // one verdict per pop
        if (player.isCreative() || player.isSpectator()) return;
        int ping = Math.max(0, player.networkHandler.getLatency());
        long reaction = gap - ping;
        if (gap > 3_000 || reaction >= 150) {
            d.autoTotemBuffer = Math.max(0, d.autoTotemBuffer - 0.5);
            return;
        }
        d.autoTotemBuffer += 1;
        if (d.autoTotemBuffer >= 2) {
            d.autoTotemBuffer = 0.5;
            BastionAC.flag(player, d, CheckType.AUTOTOTEM, String.format(java.util.Locale.ROOT,
                    Lang.t("тотем в левой руке через %d мс после срабатывания (пинг %d мс)"), gap, ping));
        }
    }

    /**
     * Horizontal speed of the latest accepted move, when it came in within the
     * last two ticks (0 otherwise). This used to be the distance from the
     * last accepted position to the player's position — the same point once
     * the move was accepted, so it was always 0 and walking with the
     * inventory open was never measured, only sprinting (3.5 beta, audit).
     */
    static double recentSpeed(PlayerData d, long tick) {
        return d.lastMoveHDistTick >= 0 && tick - d.lastMoveHDistTick <= 2 ? d.lastMoveHDist : 0.0;
    }

    private ClientChecks() {}
}
