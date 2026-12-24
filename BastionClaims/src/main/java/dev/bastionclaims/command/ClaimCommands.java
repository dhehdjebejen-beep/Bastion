package dev.bastionclaims.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.bastionclaims.BastionClaims;
import dev.bastionclaims.config.ClaimConfig;
import dev.bastionclaims.core.BlockNames;
import dev.bastionclaims.core.ClaimEvents;
import dev.bastionclaims.core.ClaimManager;
import dev.bastionclaims.core.ClaimPresence;
import dev.bastionclaims.core.ClaimService;
import dev.bastionclaims.core.ProtectionService;
import dev.bastionclaims.core.Selection;
import dev.bastionclaims.gui.ClaimMenu;
import dev.bastionclaims.model.Claim;
import dev.bastionclaims.util.Fmt;
import dev.bastionclaims.util.Lang;
import dev.bastionclaims.util.Worlds;
import dev.bastionclaims.wand.ClaimWand;
import net.minecraft.command.CommandSource;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.mojang.brigadier.arguments.IntegerArgumentType.getInteger;
import static com.mojang.brigadier.arguments.IntegerArgumentType.integer;
import static com.mojang.brigadier.arguments.StringArgumentType.getString;
import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;
import static com.mojang.brigadier.arguments.StringArgumentType.word;

/** The player-facing {@code /claim} command tree (with a Russian {@code /приват} alias). */
public final class ClaimCommands {

    private static final int MAX_NAME_LEN = 24;
    private static final long CONFIRM_TTL_MS = 60_000;

    private record Pending(String claimId, long askedAtMs) {}

    private record PendingTransfer(String claimId, String target, long askedAtMs) {}

    private static final Map<UUID, Pending> PENDING_DELETE = new ConcurrentHashMap<>();
    private static final Map<UUID, PendingTransfer> PENDING_TRANSFER = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> PENDING_EXPAND = new ConcurrentHashMap<>();

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<ServerCommandSource> literal(String name) {
        return com.mojang.brigadier.builder.LiteralArgumentBuilder.literal(name);
    }

    private static <T> com.mojang.brigadier.builder.RequiredArgumentBuilder<ServerCommandSource, T> argument(
            String name, com.mojang.brigadier.arguments.ArgumentType<T> type) {
        return com.mojang.brigadier.builder.RequiredArgumentBuilder.argument(name, type);
    }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        register(dispatcher, net.minecraft.server.command.CommandManager.requirePermissionLevel(
                net.minecraft.server.command.CommandManager.ADMINS_CHECK));
    }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher,
                                java.util.function.Predicate<ServerCommandSource> adminCheck) {
        LiteralCommandNode<ServerCommandSource> root = dispatcher.register(literal("claim")
                .executes(ClaimCommands::menu)
                .then(literal("help").executes(ClaimCommands::help))
                .then(literal("помощь").executes(ClaimCommands::help))
                .then(literal("wand").executes(ClaimCommands::wand))
                .then(literal("топор").executes(ClaimCommands::wand))
                .then(literal("изменения").requires(adminCheck).executes(ClaimCommands::changelog))
                .then(literal("changelog").requires(adminCheck).executes(ClaimCommands::changelog))
                .then(literal("pos1").executes(c -> posHere(c, 1)))
                .then(literal("pos2").executes(c -> posHere(c, 2)))
                // Plain "create" follows config.fullHeightByDefault (2D out of the
                // box): marking two corners and claiming the land is what people
                // mean, and a 3D box silently leaves their cellar and roof open.
                // The explicit forms stay for anyone who wants the other shape.
                .then(literal("create")
                        .then(argument(Lang.arg("название"), greedyString()).executes(c -> create(c, null))))
                .then(literal("создать")
                        .then(argument(Lang.arg("название"), greedyString()).executes(c -> create(c, null))))
                .then(literal("create2d")
                        .then(argument(Lang.arg("название"), greedyString()).executes(c -> create(c, true))))
                .then(literal("создать2д")
                        .then(argument(Lang.arg("название"), greedyString()).executes(c -> create(c, true))))
                .then(literal("create3d")
                        .then(argument(Lang.arg("название"), greedyString()).executes(c -> create(c, false))))
                .then(literal("создать3д")
                        .then(argument(Lang.arg("название"), greedyString()).executes(c -> create(c, false))))
                .then(literal("resize").executes(ClaimCommands::resize))
                .then(literal("изменить").executes(ClaimCommands::resize))
                .then(literal("list").executes(ClaimCommands::list))
                .then(literal("список").executes(ClaimCommands::list))
                .then(literal("info").executes(ClaimCommands::info))
                .then(literal("инфо").executes(ClaimCommands::info))
                .then(literal("rename")
                        .then(argument(Lang.arg("новое"), greedyString()).executes(ClaimCommands::rename)))
                // "add"/"remove" are the names people reach for; trust/untrust
                // stay as aliases so nobody's muscle memory breaks. Note it is
                // deliberately NOT "delete" — that already deletes the claim.
                .then(literal("add")
                        .then(argument(Lang.arg("игрок"), word()).suggests(onlinePlayers())
                                .executes(ClaimCommands::trust)
                                .then(argument(Lang.arg("роль"), greedyString()).suggests(roleNames())
                                        .executes(ClaimCommands::trust))))
                .then(literal("добавить")
                        .then(argument(Lang.arg("игрок"), word()).suggests(onlinePlayers())
                                .executes(ClaimCommands::trust)
                                .then(argument(Lang.arg("роль"), greedyString()).suggests(roleNames())
                                        .executes(ClaimCommands::trust))))
                .then(literal("remove")
                        .then(argument(Lang.arg("игрок"), word()).suggests(members())
                                .executes(ClaimCommands::untrust)))
                .then(literal("убрать")
                        .then(argument(Lang.arg("игрок"), word()).suggests(members())
                                .executes(ClaimCommands::untrust)))
                .then(literal("trust")
                        .then(argument(Lang.arg("игрок"), word()).suggests(onlinePlayers())
                                .executes(ClaimCommands::trust)
                                .then(argument(Lang.arg("роль"), greedyString()).suggests(roleNames())
                                        .executes(ClaimCommands::trust))))
                .then(roleTree("role"))
                .then(literal("untrust")
                        .then(argument(Lang.arg("игрок"), word()).suggests(members())
                                .executes(ClaimCommands::untrust)))
                .then(literal("borders").executes(ClaimCommands::borders))
                .then(literal("границы").executes(ClaimCommands::borders))
                .then(literal("why").executes(ClaimCommands::why))
                .then(literal("почему").executes(ClaimCommands::why))
                .then(literal("trace").executes(ClaimCommands::trace))
                .then(literal("flag")
                        .then(argument(Lang.arg("флаг значение"), greedyString()).suggests(words(flagNames(), onOff()))
                                .executes(ClaimCommands::flag)))
                .then(literal("addzone").executes(ClaimCommands::addZone))
                .then(literal("зона").executes(ClaimCommands::addZone))
                .then(literal("zones").executes(ClaimCommands::zones))
                .then(literal("delzone")
                        .then(argument(Lang.arg("номер"), integer(1, 64)).executes(ClaimCommands::delZone)))
                // Same toggle as /claims bypass. It lives here too because
                // "/claim bypass" is what everyone actually types, and the
                // missing "s" just answered "unknown command".
                .then(literal("bypass")
                        .requires(adminCheck)
                        .executes(ClaimCommands::bypass))
                .then(literal("transfer")
                        .then(literal("confirm").executes(ClaimCommands::transferConfirm))
                        .then(literal("подтвердить").executes(ClaimCommands::transferConfirm))
                        .then(argument(Lang.arg("игрок"), word()).suggests(onlinePlayers())
                                .executes(ClaimCommands::transferPrompt)))
                .then(literal("expand")
                        .executes(ClaimCommands::expandPrompt)
                        .then(literal("confirm").executes(ClaimCommands::expandConfirm))
                        .then(literal("подтвердить").executes(ClaimCommands::expandConfirm)))
                .then(literal("расширить")
                        .executes(ClaimCommands::expandPrompt)
                        .then(literal("confirm").executes(ClaimCommands::expandConfirm))
                        .then(literal("подтвердить").executes(ClaimCommands::expandConfirm)))
                .then(literal("delete")
                        .executes(ClaimCommands::deletePrompt)
                        .then(literal("confirm").executes(ClaimCommands::deleteConfirm))
                        .then(literal("подтвердить").executes(ClaimCommands::deleteConfirm)))
                .then(literal("удалить")
                        .executes(ClaimCommands::deletePrompt)
                        .then(literal("confirm").executes(ClaimCommands::deleteConfirm))
                        .then(literal("подтвердить").executes(ClaimCommands::deleteConfirm))));

        var roles = root.getChild("role");
        CommandAliases.add(roles, "list", "список");
        CommandAliases.add(roles, "create", "создать");
        CommandAliases.add(roles, "delete", "удалить");
        CommandAliases.add(roles, "perm", "право");
        CommandAliases.add(roles, "give", "выдать");
        CommandAliases.add(root, "role", "роль");
        CommandAliases.add(root, "pos1", "точка1");
        CommandAliases.add(root, "pos2", "точка2");
        CommandAliases.add(root, "rename", "переименовать");
        CommandAliases.add(root, "trace", "трассировка");
        CommandAliases.add(root, "flag", "флаг");
        CommandAliases.add(root, "zones", "зоны");
        CommandAliases.add(root, "delzone", "убратьзону");
        CommandAliases.add(root, "bypass", "обход");
        CommandAliases.add(root, "transfer", "передать");
        dispatcher.register(literal("приват").executes(root.getCommand()).redirect(root));
        dispatcher.register(literal("wand").executes(ClaimCommands::wand));
        dispatcher.register(literal("топор").executes(ClaimCommands::wand));
    }

    private static ClaimConfig cfg() {
        return BastionClaims.config();
    }

    // ------------------------------------------------------------------ menu / wand / pos

    private static int menu(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ClaimMenu.open(ctx.getSource().getPlayerOrThrow());
        return 1;
    }

    private static int changelog(CommandContext<ServerCommandSource> ctx) {
        for (String line : List.of(
                "&6Приваты • выпуск 6.1 • 13.12.2026",
                "&7Гости могут открывать активные торговые таблички.",
                "&7Обновлена защита от взрывов, огня, молний и падающих блоков.",
                "&7Добавлены русские команды, названия флагов и подсказки.",
                "&8Ранее добавлены защита спавна, настройка флагов и изменение границ.")) {
            ctx.getSource().sendFeedback(() -> Fmt.text(line), false);
        }
        return 1;
    }

    private static int help(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        p.sendMessage(Fmt.text(Lang.t("&6▎ Как заприватить территорию (пошагово)")), false);
        p.sendMessage(Fmt.text(Lang.t("&e1. &7Возьми топор: &f/топор &8(или /приват топор)")), false);
        p.sendMessage(Fmt.text(Lang.t("&e2. &7Отметь два противоположных угла: &fЛКМ &7и &fПКМ")), false);
        p.sendMessage(Fmt.text(Lang.t("&e3. &7Создай приват во всю высоту: &f/приват создать2д <название>")), false);
        p.sendMessage(Fmt.text(Lang.t("&8Дополнительно: &f/приват изменить &8(новый размер), &f/приват границы&8, &f/приват добавить <ник>&8, &f/приват список")), false);
        net.minecraft.text.MutableText btn = Fmt.text(Lang.t("&a&l[ 🛡 Открыть меню /приват ]")).copy();
        btn.setStyle(btn.getStyle()
                .withClickEvent(new net.minecraft.text.ClickEvent.RunCommand("/приват"))
                .withHoverEvent(new net.minecraft.text.HoverEvent.ShowText(
                        Fmt.text(Lang.t("&7Нажмите, чтобы открыть меню управления приватами")))));
        p.sendMessage(btn, false);
        return 1;
    }

    private static int resize(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        int zoneIdx = c.zoneIndexAt(p.getBlockX(), p.getBlockY(), p.getBlockZ());
        ClaimService.Result r = ClaimService.tryResize(p, c, zoneIdx);
        p.sendMessage(Fmt.text(r.message()), false);
        if (r.ok()) ClaimPresence.flash(p, 15_000);
        return r.ok() ? 1 : 0;
    }

    private static int wand(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        ClaimWand.Give result = ClaimWand.give(p, cfg());
        p.sendMessage(Fmt.text(result.given() ? cfg().message("wand.given") : result.message()), false);
        return result.given() ? 1 : 0;
    }

    private static int posHere(CommandContext<ServerCommandSource> ctx, int corner) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        String dim = ProtectionService.dimOf(p);
        int x = p.getBlockX(), y = p.getBlockY(), z = p.getBlockZ();
        Selection sel = Selection.of(p.getUuid());
        if (corner == 1) {
            sel.setPos1(dim, x, y, z);
            p.sendMessage(Fmt.text(cfg().message("wand.pos1", x, y, z)), false);
        } else {
            sel.setPos2(dim, x, y, z);
            p.sendMessage(Fmt.text(cfg().message("wand.pos2", x, y, z)), false);
        }
        if (sel.complete()) {
            p.sendMessage(Fmt.text(cfg().message("wand.selInfo",
                    sel.sizeX(), sel.sizeY(), sel.sizeZ(), sel.volume())), false);
            p.sendMessage(Fmt.text(ClaimService.selectionHint()), false);
        }
        return 1;
    }

    // ------------------------------------------------------------------ create

    /** @param fullHeight {@code null} means "whatever the config default is". */
    private static int create(CommandContext<ServerCommandSource> ctx, Boolean fullHeight) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        boolean twoD = fullHeight != null ? fullHeight : cfg().fullHeightByDefault;
        ClaimService.Result r = ClaimService.tryCreate(p, getString(ctx, Lang.arg("название")), twoD);
        p.sendMessage(Fmt.text(r.message()), false);
        if (r.ok()) ClaimPresence.flash(p, 15_000);   // show what was just claimed
        return r.ok() ? 1 : 0;
    }

    // ------------------------------------------------------------------ list / info

    private static int list(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        List<Claim> claims = ClaimManager.claimsOf(p.getUuid());
        if (claims.isEmpty()) {
            p.sendMessage(Fmt.text(cfg().message("list.empty")), false);
            return 0;
        }
        int maxClaims = ProtectionService.isOp(p) && cfg().opBypassLimits ? claims.size() : ClaimService.maxClaimsFor(p);
        p.sendMessage(Fmt.text(cfg().message("list.header", claims.size(), maxClaims)), false);
        for (Claim c : claims) {
            p.sendMessage(Fmt.text(cfg().message("list.entry", c.name, c.volume(), c.minX, c.minY, c.minZ)), false);
        }
        return 1;
    }

    private static int info(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = claimAtFeet(p);
        if (c == null) {
            p.sendMessage(Fmt.text(Lang.t("&7Здесь нет привата.")), false);
            return 0;
        }
        p.sendMessage(Fmt.text(cfg().message("info.header", c.name, c.owner)), false);
        p.sendMessage(Fmt.text(cfg().message("info.bounds",
                c.minX, c.minY, c.minZ, c.maxX, c.maxY, c.maxZ, Worlds.name(c.dim))), false);
        String costLine = c.fullHeight
                ? cfg().message("info.volume", c.area(), c.sizeX(), "∞", c.sizeZ()) + " &8(во всю высоту)"
                : cfg().message("info.volume", c.volume(), c.sizeX(), c.sizeY(), c.sizeZ());
        p.sendMessage(Fmt.text(costLine), false);
        String members = c.members.isEmpty() ? "&8—" : String.join("&7, &f", c.members);
        p.sendMessage(Fmt.text(cfg().message("info.members", members)), false);
        p.sendMessage(Fmt.text(cfg().message("info.flags",
                onOff(c.allowPvp), onOff(c.allowMobGriefing), onOff(c.allowMobDamage), onOff(c.allowExplosions))), false);
        p.sendMessage(Fmt.text(Lang.t("&7Запрет спавна враждебных мобов: ") + onOff(c.denyHostileSpawns)), false);
        p.sendMessage(Fmt.text(cfg().message("info.external",
                onOff(c.allowFluidFlow), onOff(c.allowPistons), onOff(c.allowHoppers))), false);
        p.sendMessage(Fmt.text(cfg().message("info.guest",
                onOff(c.guestContainers), onOff(c.guestDoors), onOff(c.guestEntities))), false);
        if (c.roles != null && !c.roles.isEmpty()) {
            p.sendMessage(Fmt.text(Lang.t("&7Роли: ") + roleList(c) + " &8(/приват роль)"), false);
        }
        return 1;
    }

    // ------------------------------------------------------------------ rename / trust / flag

    private static int rename(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String old = c.name;
        // Same anti-spoofing rule as creation — see Fmt.sanitize.
        String newName = Fmt.sanitize(getString(ctx, Lang.arg("новое")));
        if (newName.isEmpty()) return fail(p, "create.noName");
        if (newName.length() > MAX_NAME_LEN) newName = newName.substring(0, MAX_NAME_LEN).trim();
        if (newName.isEmpty()) return fail(p, "create.noName");
        // Names are unique per owner — check against the claim's owner, which is
        // not necessarily the player typing (an operator may be renaming).
        if (ClaimManager.nameTaken(c.owner, newName)) return fail(p, "create.nameTaken");
        ClaimManager.rename(c, newName);
        p.sendMessage(Fmt.text(cfg().message("rename.success", old, newName)), false);
        return 1;
    }

    private static int trust(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String target = getString(ctx, Lang.arg("игрок"));
        if (c.isOwner(target)) return fail(p, "trust.self");
        ServerPlayerEntity onlineTarget = ctx.getSource().getServer().getPlayerManager().getPlayer(target);
        // The UUID mirror is what protection checks go through; the name is
        // display-only. When the player is online their exact UUID is used.
        // Optional role: checked before anything changes, so a typo adds nobody.
        String role = optionalArg(ctx, Lang.arg("роль"));
        String roleName = null;
        if (role != null && !role.equalsIgnoreCase("none") && !role.equalsIgnoreCase("нет")) {
            roleName = c.findRole(role);
            if (roleName == null) {
                p.sendMessage(Fmt.text(Lang.t("&cВ привате нет роли &f") + role + Lang.t("&c. Роли: ") + roleList(c)), false);
                return 0;
            }
        }
        java.util.UUID targetUuid = onlineTarget != null ? onlineTarget.getUuid() : Claim.offlineUuid(target);
        ClaimManager.addMember(c, target, onlineTarget != null ? onlineTarget.getUuid() : null);
        ClaimManager.setMemberRole(c, targetUuid, roleName);
        p.sendMessage(Fmt.text(cfg().message("trust.added", target, c.name)
                + (roleName != null ? Lang.t(" &7— роль &f") + roleName : "")), false);

        ServerPlayerEntity online = onlineTarget;
        if (online != null) {
            // Being handed the keys to someone's base is worth a notification.
            online.sendMessage(Fmt.text("&a🛡 &f" + p.getGameProfile().name()
                    + Lang.t(" &aдал тебе доступ к привату &f") + c.name), false);
        } else {
            // Offline names cannot be verified, so at least say so out loud —
            // a typo used to add a player who does not exist, silently.
            p.sendMessage(Fmt.text(Lang.t("&7Игрок &f") + target + Lang.t("&7 не в сети — ник не проверить. "
                    + "&8Если ошибся: &f/приват убрать ") + target), false);
        }
        return 1;
    }

    private static int untrust(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String target = getString(ctx, Lang.arg("игрок"));
        if (ClaimManager.removeMember(c, target)) {
            p.sendMessage(Fmt.text(cfg().message("trust.removed", target, c.name)), false);
            return 1;
        }
        return fail(p, "trust.notMember", target);
    }

    private static int flag(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String[] parts = getString(ctx, Lang.arg("флаг значение")).trim().split("\\s+", 2);
        if (parts.length != 2 || !isOnOff(parts[1])) return failRaw(p, "&cФормат команды — /приват флаг <флаг> вкл|выкл");
        String flag = parts[0];
        boolean on = parseOnOff(parts[1]);
        if (canonicalFlag(flag) == null) return fail(p, "flag.unknown");
        if (!maySetFlag(p, flag)) {
            p.sendMessage(Fmt.text(Lang.t("&cЭтот флаг меняет только администрация. &7Вам доступны: &f")
                    + String.join(", ", cfg().playerFlags.stream().map(ClaimCommands::flagLabel).toList())), false);
            return 0;
        }
        applyFlag(c, flag, on);
        p.sendMessage(Fmt.text(cfg().message("flag.set", flagLabel(flag), c.name, onOff(on))), false);
        return 1;
    }

    private static final Map<String, String> FLAGS = Map.ofEntries(
            Map.entry("пвп", "pvp"), Map.entry("мобы", "mobgrief"), Map.entry("уронмобов", "mobdmg"),
            Map.entry("спавнмобов", "mobspawn"), Map.entry("взрывы", "explosions"), Map.entry("жидкости", "fluids"),
            Map.entry("поршни", "pistons"), Map.entry("воронки", "hoppers"), Map.entry("огонь", "fire"),
            Map.entry("сундуки", "containers"), Map.entry("двери", "doors"), Map.entry("существа", "entities"));

    static String flagLabel(String flag) {
        String key = canonicalFlag(flag);
        if (Lang.isRussian()) {
            for (var entry : FLAGS.entrySet()) if (entry.getValue().equals(key)) return entry.getKey();
        }
        return flag;
    }

    /** The flag's main command name for any of its aliases, or {@code null} when there is no such flag. */
    public static String canonicalFlag(String flag) {
        return switch (flag.toLowerCase(Locale.ROOT)) {
            case "pvp" -> "pvp";
            case "mobs", "mobgrief" -> "mobgrief";
            case "mobdmg", "mobdamage" -> "mobdmg";
            case "explosions", "tnt" -> "explosions";
            case "fluids", "liquids", "water" -> "fluids";
            case "pistons", "piston" -> "pistons";
            case "hoppers", "hopper" -> "hoppers";
            case "fire" -> "fire";
            case "containers", "chests" -> "containers";
            case "doors", "buttons" -> "doors";
            case "entities", "mobs2" -> "entities";
            case "mobspawn", "hostiles", "spawns" -> "mobspawn";
            default -> FLAGS.get(flag.toLowerCase(Locale.ROOT));
        };
    }

    /** Operators switch every flag; an owner only those listed in {@code playerFlags}. */
    public static boolean maySetFlag(ServerPlayerEntity p, String flag) {
        if (ProtectionService.isOp(p)) return true;
        String key = canonicalFlag(flag);
        if (key == null) return false;
        for (String allowed : cfg().playerFlags) {
            if (key.equals(canonicalFlag(allowed))) return true;
        }
        return false;
    }

    /** Sets one claim flag by its command name; {@code false} when the name is unknown. Shared with {@code /claims flag}. */
    public static boolean applyFlag(Claim c, String flag, boolean on) {
        String key = canonicalFlag(flag);
        if (key == null) return false;
        switch (key) {
            case "pvp" -> ClaimManager.setPvp(c, on);
            case "mobgrief" -> ClaimManager.setMobGriefing(c, on);
            case "mobdmg" -> ClaimManager.setMobDamage(c, on);
            case "explosions" -> ClaimManager.setExplosions(c, on);
            case "fluids" -> ClaimManager.setFluidFlow(c, on);
            case "pistons" -> ClaimManager.setPistons(c, on);
            case "hoppers" -> ClaimManager.setHoppers(c, on);
            case "fire" -> ClaimManager.setFireSpread(c, on);
            case "containers" -> ClaimManager.setGuestContainers(c, on);
            case "doors" -> ClaimManager.setGuestDoors(c, on);
            case "entities" -> ClaimManager.setGuestEntities(c, on);
            case "mobspawn" -> ClaimManager.setDenyHostileSpawns(c, on);
            default -> {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ roles

    /**
     * {@code /claim role …}: roles are named sets of permissions inside one
     * claim. A member given a role may do only what it grants; a member
     * without one is a full member, as before.
     */
    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<ServerCommandSource> roleTree(String word) {
        return literal(word)
                .executes(ClaimCommands::roleList)
                .then(literal("list").executes(ClaimCommands::roleList))
                .then(literal("create")
                        .then(argument(Lang.arg("роль"), greedyString()).executes(ClaimCommands::roleCreate)))
                .then(literal("delete")
                        .then(argument(Lang.arg("роль"), greedyString()).suggests(roleNames()).executes(ClaimCommands::roleDelete)))
                .then(literal("perm")
                        .then(argument(Lang.arg("роль право значение"), greedyString())
                                .suggests(words(roleNames(), permNames(), onOff())).executes(ClaimCommands::rolePerm)))
                .then(literal("give")
                        .then(argument(Lang.arg("игрок"), word()).suggests(members())
                                .then(argument(Lang.arg("роль"), greedyString()).suggests(roleNamesOrNone())
                                        .executes(ClaimCommands::roleGive))));
    }

    private static int roleList(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = claimAtFeet(p);
        if (c == null) {
            p.sendMessage(Fmt.text(Lang.t("&7Здесь нет привата.")), false);
            return 0;
        }
        p.sendMessage(Fmt.text(Lang.t("&6▎ Роли привата &f") + c.name), false);
        if (c.roles == null || c.roles.isEmpty()) {
            p.sendMessage(Fmt.text(Lang.t("&7Ролей нет — все пользователи полные. Создать: &f/приват роль создать <имя>")), false);
        } else {
            for (var e : c.roles.entrySet()) {
                p.sendMessage(Fmt.text("&f" + e.getKey() + " &7— " + permsText(e.getValue())), false);
            }
        }
        for (String uuid : c.memberUuids == null ? List.<String>of() : c.memberUuids) {
            String role = c.memberRoles == null ? null : c.memberRoles.get(uuid);
            if (role != null && c.roles != null && c.roles.containsKey(role)) {
                p.sendMessage(Fmt.text("&8  " + nameOfMember(c, uuid) + " → " + role), false);
            }
        }
        p.sendMessage(Fmt.text(Lang.t("&8Права: стройка, сундуки, двери, существа · /приват роль право <роль> <право> вкл|выкл")), false);
        return 1;
    }

    private static int roleCreate(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String name = cleanRoleName(getString(ctx, Lang.arg("роль")));
        if (name == null) {
            p.sendMessage(Fmt.text(Lang.t("&cИмя роли: 1–16 символов, буквы, цифры, _ и -.")), false);
            return 0;
        }
        if (!ClaimManager.createRole(c, name)) {
            p.sendMessage(Fmt.text(c.findRole(name) != null ? Lang.t("&cТакая роль уже есть.")
                    : Lang.t("&cНе больше ") + ClaimManager.MAX_ROLES + Lang.t(" ролей в привате.")), false);
            return 0;
        }
        p.sendMessage(Fmt.text(Lang.t("&aРоль &f") + name + Lang.t("&a создана — пока без прав. Добавь: &f/приват роль право ")
                + name + " <стройка|сундуки|двери|существа> вкл"), false);
        return 1;
    }

    private static int roleDelete(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String name = getString(ctx, Lang.arg("роль"));
        if (!ClaimManager.deleteRole(c, name)) {
            p.sendMessage(Fmt.text(Lang.t("&cНет роли &f") + name + "&c."), false);
            return 0;
        }
        p.sendMessage(Fmt.text(Lang.t("&aРоль &f") + name + Lang.t("&a удалена; её пользователи снова полные.")), false);
        return 1;
    }

    private static int rolePerm(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String[] parts = getString(ctx, Lang.arg("роль право значение")).trim().split("\\s+", 3);
        if (parts.length != 3 || !isOnOff(parts[2])) {
            return failRaw(p, "&cФормат команды — /приват роль право <роль> <право> вкл|выкл");
        }
        String role = c.findRole(parts[0]);
        Claim.Perm perm = Claim.Perm.parse(parts[1]);
        if (role == null) return failRaw(p, Lang.t("&cНет такой роли. Роли: ") + roleList(c));
        if (perm == null) return failRaw(p, Lang.t("&cПраво: стройка, сундуки, двери или существа."));
        boolean on = parseOnOff(parts[2]);
        ClaimManager.setRolePerm(c, role, perm, on);
        p.sendMessage(Fmt.text(Lang.t("&aРоль &f") + role + "&a: " + Lang.t(perm.label) + " " + onOff(on)), false);
        return 1;
    }

    private static int roleGive(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String target = getString(ctx, Lang.arg("игрок"));
        String role = getString(ctx, Lang.arg("роль"));
        ServerPlayerEntity online = ctx.getSource().getServer().getPlayerManager().getPlayer(target);
        java.util.UUID uuid = online != null ? online.getUuid() : Claim.offlineUuid(target);
        if (!c.isMember(uuid)) return failRaw(p, "&f" + target + Lang.t("&c не пользователь этого привата. Сначала &f/приват добавить ") + target);
        boolean none = role.equalsIgnoreCase("none") || role.equalsIgnoreCase("нет");
        if (!ClaimManager.setMemberRole(c, uuid, none ? null : role)) {
            return failRaw(p, Lang.t("&cНет роли &f") + role + Lang.t("&c. Роли: ") + roleList(c));
        }
        p.sendMessage(Fmt.text(none ? "&f" + target + Lang.t("&a теперь полный пользователь.")
                : "&f" + target + Lang.t("&a получил роль &f") + c.findRole(role)), false);
        return 1;
    }

    /** "сундуки и станки, двери…" or "без прав". */
    public static String permsText(List<String> perms) {
        if (perms == null || perms.isEmpty()) return Lang.t("&8без прав (как гость)");
        List<String> out = new java.util.ArrayList<>();
        for (Claim.Perm perm : Claim.Perm.values()) if (perms.contains(perm.key)) out.add(Lang.t(perm.label));
        return "&f" + String.join("&7, &f", out);
    }

    private static String roleList(Claim c) {
        return c.roles == null || c.roles.isEmpty() ? Lang.t("&8нет") : "&f" + String.join("&7, &f", c.roles.keySet());
    }

    /** Display name of a member by UUID: the name list mirror, else the UUID itself. */
    public static String nameOfMember(Claim c, String uuid) {
        for (String n : c.members) if (Claim.offlineUuid(n).toString().equals(uuid)) return n;
        return uuid.substring(0, 8);
    }

    /** For the GUI: the same rule as the command. */
    public static String cleanRoleNamePublic(String raw) {
        return cleanRoleName(raw);
    }

    /** A role name that is safe to store and show, or null. */
    static String cleanRoleName(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 16) return null;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!Character.isLetterOrDigit(ch) && ch != '_' && ch != '-') return null;
        }
        if (s.equalsIgnoreCase("none") || s.equalsIgnoreCase("нет")) return null;
        return s;
    }

    private static String optionalArg(CommandContext<ServerCommandSource> ctx, String name) {
        try {
            return getString(ctx, name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static int failRaw(ServerPlayerEntity p, String text) {
        p.sendMessage(Fmt.text(text), false);
        return 0;
    }

    // ------------------------------------------------------------------ zones

    private static int addZone(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        ClaimService.Result r = ClaimService.tryAddZone(p, c);
        p.sendMessage(Fmt.text(r.message()), false);
        if (r.ok()) ClaimPresence.flash(p, 15_000);
        return r.ok() ? 1 : 0;
    }

    private static int zones(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = claimAtFeet(p);
        if (c == null) {
            p.sendMessage(Fmt.text(Lang.t("&7Здесь нет привата.")), false);
            return 0;
        }
        p.sendMessage(Fmt.text(cfg().message("zone.header", c.name, c.zoneCount())), false);
        List<Claim.Box> boxes = c.zones();
        for (int i = 0; i < boxes.size(); i++) {
            Claim.Box b = boxes.get(i);
            p.sendMessage(Fmt.text(cfg().message("zone.entry", i + 1,
                    b.sizeX(), c.fullHeight ? "∞" : String.valueOf(b.sizeY()), b.sizeZ(),
                    b.minX, b.minY, b.minZ, c.fullHeight ? b.area() : b.volume())), false);
        }
        p.sendMessage(Fmt.text(Lang.t("&8Добавить: выдели топором и &f/приват зона")), false);
        return 1;
    }

    private static int delZone(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        int index = getInteger(ctx, Lang.arg("номер"));
        if (index == 1) return fail(p, "zone.primary");
        if (!ClaimManager.removeZone(c, index)) return fail(p, "zone.notFound", index);
        p.sendMessage(Fmt.text(cfg().message("zone.removed", index, c.name)), false);
        return 1;
    }

    /**
     * Explains, for the block being looked at, exactly why it can or cannot be
     * used: which claim owns it, what the player counts as there, which category
     * the block falls into, which flag governs it and what the verdict is.
     * Guessing at "the flags are on but it does not work" from a description is
     * hopeless; this turns it into one line of fact.
     */
    private static int why(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        HitResult hr = p.raycast(p.getBlockInteractionRange(), 1.0f, false);
        BlockPos pos = hr.getType() == HitResult.Type.BLOCK
                ? ((BlockHitResult) hr).getBlockPos() : p.getBlockPos();
        String dim = ProtectionService.dimOf(p);
        String blockId = BlockNames.name(p.getEntityWorld().getBlockState(pos).getBlock());

        p.sendMessage(Fmt.text(Lang.t("&6▎ Разбор доступа")), false);
        p.sendMessage(Fmt.text(Lang.t("&7Блок: &f") + blockId + " &8("
                + pos.getX() + " " + pos.getY() + " " + pos.getZ() + ")"), false);

        Claim c = ClaimManager.claimAt(dim, pos.getX(), pos.getY(), pos.getZ());
        if (c == null) {
            p.sendMessage(Fmt.text(Lang.t("&aЗдесь нет привата — ограничений нет.")), false);
            return 1;
        }
        p.sendMessage(Fmt.text(Lang.t("&7Приват: &f") + c.name + Lang.t(" &8(владелец ") + c.owner
                + Lang.t(", зон ") + c.zoneCount() + ")"), false);
        String myRole = c.roleOf(p.getUuid());
        p.sendMessage(Fmt.text(Lang.t("&7Ты здесь: ") + (c.isOwner(p.getUuid()) ? Lang.t("&aвладелец")
                : c.isMember(p.getUuid()) ? (myRole == null ? Lang.t("&aпользователь")
                        : Lang.t("&eпользователь с ролью &f") + myRole + " &7(" + permsText(c.roleGrants(myRole)) + "&7)")
                : Lang.t("&cгость"))), false);
        String bypassWhy = ProtectionService.bypassReason(p);
        if (bypassWhy != null) {
            p.sendMessage(Fmt.text(Lang.t("&e⚠ У тебя активен обход защиты — ты видишь НЕ то, "
                    + "что видит обычный игрок.")), false);
            p.sendMessage(Fmt.text(Lang.t("&e   Почему: &f") + bypassWhy), false);
        }

        ProtectionService.Interaction cat = ClaimEvents.classify(p.getEntityWorld(), pos);
        String catRu = switch (cat) {
            case CONTAINER -> Lang.t("сундук/станок");
            case DOOR -> Lang.t("дверь/кнопка");
            case ENTITY -> Lang.t("существо");
            case OTHER -> Lang.t("обычный блок");
        };
        String flagLine = switch (cat) {
            case CONTAINER -> flagLabel("containers") + " = " + onOff(c.guestContainers);
            case DOOR -> flagLabel("doors") + " = " + onOff(c.guestDoors);
            case ENTITY -> flagLabel("entities") + " = " + onOff(c.guestEntities);
            case OTHER -> Lang.t("&8флагом не открывается — только владелец и пользователи");
        };
        p.sendMessage(Fmt.text(Lang.t("&7Категория: &f") + catRu), false);
        p.sendMessage(Fmt.text(Lang.t("&7Решает флаг: &f") + flagLine), false);
        p.sendMessage(Fmt.text(Lang.t("&7Защита в конфиге: блоки ") + onOff(cfg().protection.blockProtection)
                + Lang.t("&7, взаимодействия ") + onOff(cfg().protection.interactProtection)), false);
        p.sendMessage(Fmt.text(Lang.t("&8Все флаги гостей: сундуки ") + onOff(c.guestContainers)
                + Lang.t("&8, двери ") + onOff(c.guestDoors) + Lang.t("&8, существа ") + onOff(c.guestEntities)), false);

        Claim blocked = ProtectionService.blockingInteract(p, dim, pos.getX(), pos.getY(), pos.getZ(), cat);
        Claim building = ProtectionService.blockingBuild(p, dim, pos.getX(), pos.getY(), pos.getZ());
        p.sendMessage(Fmt.text(blocked == null
                ? Lang.t("&a✔ Приваты, использовать: РАЗРЕШЕНО")
                : Lang.t("&c✖ Приваты, использовать: ЗАПРЕЩЕНО")), false);
        p.sendMessage(Fmt.text(building == null
                ? Lang.t("&a✔ Приваты, ломать и ставить: РАЗРЕШЕНО")
                : Lang.t("&c✖ Приваты, ломать и ставить: ЗАПРЕЩЕНО")), false);

        // Everything below is outside this mod's control but decides the same
        // click, so it belongs in the same report.
        String mode = switch (p.getGameMode()) {
            case SURVIVAL -> "выживание";
            case CREATIVE -> "творческий";
            case ADVENTURE -> "приключение";
            case SPECTATOR -> "наблюдение";
        };
        p.sendMessage(Fmt.text(Lang.t("&7Режим игры: &f") + mode
                + Lang.t("&7, оператор: ") + onOff(ProtectionService.isOp(p))), false);

        // Vanilla's own spawn protection: a radius around the world spawn where
        // non-operators cannot touch anything. It cancels the click in silence —
        // no message, just the arm swing — which is indistinguishable from a
        // broken claim flag and is exactly what it gets mistaken for.
        if (p.getEntityWorld().getServer().isSpawnProtected(
                (net.minecraft.server.world.ServerWorld) p.getEntityWorld(), pos, p)) {
            p.sendMessage(Fmt.text(Lang.t("&c✖ ВАНИЛЬНАЯ ЗАЩИТА СПАВНА блокирует этот блок!")), false);
            p.sendMessage(Fmt.text(Lang.t("&7Это не приват и не мод. Лечится в &fserver.properties&7: "
                    + "&fspawn-protection=0&7, затем перезапуск.")), false);
            return 1;
        }

        if (blocked == null) {
            p.sendMessage(Fmt.text(Lang.t("&8Приваты разрешают и защита спавна не мешает. "
                    + "Если клик всё равно не работает — &f/приват трассировка&8 и нажми ещё раз.")), false);
        }
        return 1;
    }

    private static int trace(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        boolean on = ClaimEvents.toggleTrace(p);
        p.sendMessage(Fmt.text(on
                ? Lang.t("&aТрассировка включена — каждый правый клик пишет своё решение.")
                : Lang.t("&7Трассировка выключена.")), false);
        return 1;
    }

    private static int borders(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        boolean on = ClaimPresence.toggleBorders(p);
        p.sendMessage(Fmt.text(cfg().message(on ? "borders.on" : "borders.off")), false);
        return 1;
    }

    private static int bypass(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        boolean on = ProtectionService.toggleBypass(p);
        p.sendMessage(Fmt.text(cfg().message(on ? "admin.bypassOn" : "admin.bypassOff")), false);
        return 1;
    }

    // ------------------------------------------------------------------ transfer

    private static int transferPrompt(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        String wanted = getString(ctx, Lang.arg("игрок"));

        // The new owner must be online: handing a base to a mistyped name would
        // put it beyond anyone's reach.
        ServerPlayerEntity target = ctx.getSource().getServer().getPlayerManager().getPlayer(wanted);
        if (target == null) return fail(p, "transfer.offline");
        if (target.getUuid().equals(p.getUuid())) return fail(p, "transfer.self");
        if (c.arrested) return fail(p, "transfer.arrested");
        // The codeword (BastionAuth 1.6): a second lock on giving land away.
        if (dev.bastionclaims.core.AuthBridge.codewordProtects(p.getUuid())) return fail(p, "codeword.required");

        String problem = ClaimService.transferProblem(p, target, c);
        if (problem != null) {
            p.sendMessage(Fmt.text(problem), false);
            return 0;
        }
        PENDING_TRANSFER.put(p.getUuid(),
                new PendingTransfer(c.id, target.getGameProfile().name(), System.currentTimeMillis()));
        p.sendMessage(Fmt.text(cfg().message("transfer.confirm", c.name, target.getGameProfile().name())), false);
        return 1;
    }

    private static int transferConfirm(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        PendingTransfer pending = PENDING_TRANSFER.remove(p.getUuid());
        if (pending == null) {
            p.sendMessage(Fmt.text(Lang.t("&7Нечего подтверждать. Встань в свой приват: &f/приват передать <ник>")), false);
            return 0;
        }
        if (System.currentTimeMillis() - pending.askedAtMs() > CONFIRM_TTL_MS) {
            p.sendMessage(Fmt.text(Lang.t("&7Подтверждение просрочено. Повтори &f/приват передать <ник>&7.")), false);
            return 0;
        }
        Claim c = ClaimManager.byId(pending.claimId());
        if (c == null) return fail(p, "delete.notFound", "?");
        if (!c.isOwner(p.getUuid()) && !ProtectionService.isOp(p)) {
            p.sendMessage(Fmt.text(Lang.t("&cВладение приватом изменилось — подтверждение отменено.")), false);
            return 0;
        }
        ServerPlayerEntity target = ctx.getSource().getServer().getPlayerManager().getPlayer(pending.target());
        if (target == null) return fail(p, "transfer.offline");

        // Limits are re-checked: the target may have claimed something in the
        // minute between the prompt and the confirmation.
        String problem = ClaimService.transferProblem(p, target, c);
        if (problem != null) {
            p.sendMessage(Fmt.text(problem), false);
            return 0;
        }
        return doTransfer(p, c, target);
    }

    /** Shared by the command and the GUI button. */
    public static int doTransfer(ServerPlayerEntity from, Claim c, ServerPlayerEntity target) {
        String oldName = c.name;
        String newOwner = target.getGameProfile().name();
        String finalName = ClaimManager.setOwner(c, newOwner, target.getUuid(), MAX_NAME_LEN);

        from.sendMessage(Fmt.text(cfg().message("transfer.done", oldName, newOwner)), false);
        if (!oldName.equals(finalName)) {
            from.sendMessage(Fmt.text(cfg().message("transfer.renamed", finalName)), false);
        }
        target.sendMessage(Fmt.text(cfg().message("transfer.received", finalName, from.getGameProfile().name())), false);
        return 1;
    }

    // ------------------------------------------------------------------ expand

    private static int expandPrompt(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        ClaimConfig.Expansion ex = cfg().expansion;
        if (ex == null || !ex.enabled) {
            p.sendMessage(Fmt.text(Lang.t("&cПокупка расширения приватов сейчас отключена.")), false);
            return 0;
        }
        if (ProtectionService.isOp(p) && cfg().opBypassLimits) {
            p.sendMessage(Fmt.text(Lang.t("&7У операторов и так нет лимита блоков — покупать расширение не нужно.")), false);
            return 0;
        }
        if (dev.bastionclaims.core.PlayerExpansions.isReadFailed()) {
            p.sendMessage(Fmt.text(Lang.t("&cНе удалось сохранить расширение: повреждён файл expansions.json. Обратитесь к администрации.")), false);
            return 0;
        }
        int packs = dev.bastionclaims.core.PlayerExpansions.packsOf(p.getUuid());
        if (ex.maxPacks > 0 && packs >= ex.maxPacks) {
            p.sendMessage(Fmt.text(String.format(Lang.t("&cДостигнут предел купленных расширений (%s)."), ex.maxPacks)), false);
            return 0;
        }
        long currentLimit = ClaimService.maxBlocksFor(p);
        long afterLimit = currentLimit > Long.MAX_VALUE - ex.blocksPerPack ? Long.MAX_VALUE : currentLimit + ex.blocksPerPack;
        String priceText = Fmt.num(ex.priceKopecks / 100L);

        PENDING_EXPAND.put(p.getUuid(), System.currentTimeMillis());
        p.sendMessage(Fmt.text(String.format(
                Lang.t("&eРасширить лимит блоков приватов на &f+%s&e за &f%s&e?"),
                Fmt.num(ex.blocksPerPack), priceText)), false);
        p.sendMessage(Fmt.text(String.format(
                Lang.t("&7Сейчас: &f%s &7→ после покупки: &a%s &7блоков"),
                Fmt.num(currentLimit), Fmt.num(afterLimit))), false);
        p.sendMessage(Fmt.text(Lang.t("&7Подтверди: &f/приват расширить подтвердить &8(60 секунд)")), false);
        return 1;
    }

    private static int expandConfirm(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Long askedAt = PENDING_EXPAND.remove(p.getUuid());
        if (askedAt == null) {
            p.sendMessage(Fmt.text(Lang.t("&7Нечего подтверждать. Напиши &f/приват расширить")), false);
            return 0;
        }
        if (System.currentTimeMillis() - askedAt > CONFIRM_TTL_MS) {
            p.sendMessage(Fmt.text(Lang.t("&7Подтверждение просрочено. Повтори &f/приват расширить&7.")), false);
            return 0;
        }
        ClaimService.Result r = ClaimService.tryExpandBlocks(p);
        p.sendMessage(Fmt.text(r.message()), false);
        return r.ok() ? 1 : 0;
    }

    // ------------------------------------------------------------------ delete

    private static int deletePrompt(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Claim c = ownClaimAtFeet(p);
        if (c == null) return 0;
        if (dev.bastionclaims.core.AuthBridge.codewordProtects(p.getUuid())) return fail(p, "codeword.required");
        PENDING_DELETE.put(p.getUuid(), new Pending(c.id, System.currentTimeMillis()));
        p.sendMessage(Fmt.text(cfg().message("delete.confirm", c.name)), false);
        return 1;
    }

    private static int deleteConfirm(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
        Pending pending = PENDING_DELETE.remove(p.getUuid());
        if (pending == null) {
            p.sendMessage(Fmt.text(Lang.t("&7Нечего подтверждать. Встань в свой приват и напиши &f/приват удалить")), false);
            return 0;
        }
        // A confirmation typed an hour later is almost certainly not the one the
        // player meant — make them ask again.
        if (System.currentTimeMillis() - pending.askedAtMs() > CONFIRM_TTL_MS) {
            p.sendMessage(Fmt.text(Lang.t("&7Подтверждение просрочено. Повтори &f/приват удалить&7.")), false);
            return 0;
        }
        String id = pending.claimId();
        // Look the claim up by id, not through the player's own list: an operator
        // may legitimately be confirming the deletion of someone else's claim.
        Claim c = ClaimManager.byId(id);
        if (c == null) return fail(p, "delete.notFound", "?");
        // Re-check ownership at confirm time: the claim may have been
        // transferred to someone else between the prompt and the confirm, and
        // the pending entry must not outlive that change. Operators keep their
        // explicit cross-owner path.
        if (!c.isOwner(p.getUuid()) && !ProtectionService.isOp(p)) {
            p.sendMessage(Fmt.text(Lang.t("&cВладение приватом изменилось — подтверждение отменено.")), false);
            return 0;
        }
        String name = c.name;
        ClaimManager.remove(c);
        p.sendMessage(Fmt.text(cfg().message("delete.success", name)), false);
        return 1;
    }

    // ------------------------------------------------------------------ helpers

    private static Claim claimAtFeet(ServerPlayerEntity p) {
        return ClaimManager.claimAt(ProtectionService.dimOf(p), p.getBlockX(), p.getBlockY(), p.getBlockZ());
    }

    /**
     * Claim at the player's feet that they may manage, or null (with a message).
     * Operators may manage anyone's claim, but never silently: acting on someone
     * else's land always says whose it is, so nobody deletes a stranger's base
     * thinking it was their own.
     */
    private static Claim ownClaimAtFeet(ServerPlayerEntity p) {
        Claim c = claimAtFeet(p);
        if (c == null) {
            p.sendMessage(Fmt.text(Lang.t("&7Встань внутри своего привата и повтори команду.")), false);
            return null;
        }
        if (ClaimManager.isServerZone(c)) {
            p.sendMessage(Fmt.text(Lang.t("&7Это защита спавна. Её размер задаётся в настройках приватов: &fspawnZone&7.")), false);
            return null;
        }
        if (!c.isOwner(p.getUuid())) {
            if (!ProtectionService.isOp(p)) {
                p.sendMessage(Fmt.text(Lang.t("&cЭто не твой приват (владелец &f") + c.owner + "&c)."), false);
                return null;
            }
            p.sendMessage(Fmt.text(Lang.t("&e⚠ Это ЧУЖОЙ приват &f") + c.name + Lang.t("&e — владелец &f") + c.owner
                    + Lang.t("&e. Действуешь правами оператора.")), false);
        }
        return c;
    }

    private static int fail(ServerPlayerEntity p, String key, Object... args) {
        p.sendMessage(Fmt.text(cfg().message(key, args)), false);
        return 0;
    }

    public static boolean parseOnOff(String s) {
        String v = s.toLowerCase(Locale.ROOT);
        return v.equals("on") || v.equals("вкл") || v.equals("true") || v.equals("да") || v.equals("1");
    }

    static boolean isOnOff(String value) {
        return parseOnOff(value) || List.of("off", "выкл", "false", "нет", "0").contains(value.toLowerCase(Locale.ROOT));
    }

    private static String onOff(boolean on) {
        return on ? Lang.t("&aВКЛ") : Lang.t("&cВЫКЛ");
    }

    // ------------------------------------------------------------------ suggestions

    private static SuggestionProvider<ServerCommandSource> onlinePlayers() {
        return (ctx, b) -> CommandSource.suggestMatching(
                ctx.getSource().getServer().getPlayerManager().getPlayerList().stream()
                        .map(pl -> pl.getGameProfile().name()), b);
    }

    private static SuggestionProvider<ServerCommandSource> members() {
        return (ctx, b) -> {
            try {
                Claim c = claimAtFeet(ctx.getSource().getPlayerOrThrow());
                return c != null ? CommandSource.suggestMatching(c.members, b) : b.buildFuture();
            } catch (Exception e) {
                return b.buildFuture();
            }
        };
    }

    private static SuggestionProvider<ServerCommandSource> roleNames() {
        return (ctx, b) -> {
            try {
                Claim c = claimAtFeet(ctx.getSource().getPlayerOrThrow());
                return c != null && c.roles != null ? CommandSource.suggestMatching(c.roles.keySet(), b) : b.buildFuture();
            } catch (Exception e) {
                return b.buildFuture();
            }
        };
    }

    private static SuggestionProvider<ServerCommandSource> roleNamesOrNone() {
        return (ctx, b) -> {
            try {
                Claim c = claimAtFeet(ctx.getSource().getPlayerOrThrow());
                List<String> names = new java.util.ArrayList<>(List.of(Lang.isRussian() ? "нет" : "none"));
                if (c != null && c.roles != null) names.addAll(c.roles.keySet());
                return CommandSource.suggestMatching(names, b);
            } catch (Exception e) {
                return b.buildFuture();
            }
        };
    }

    private static SuggestionProvider<ServerCommandSource> permNames() {
        return (ctx, b) -> CommandSource.suggestMatching(Lang.isRussian() ? List.of("стройка", "сундуки", "двери", "существа")
                : List.of("build", "containers", "doors", "entities"), b);
    }

    public static SuggestionProvider<ServerCommandSource> flagNames() {
        return (ctx, b) -> CommandSource.suggestMatching(Lang.isRussian() ? FLAGS.keySet() : FLAGS.values(), b);
    }

    public static SuggestionProvider<ServerCommandSource> onOff() {
        return (ctx, b) -> CommandSource.suggestMatching(Lang.isRussian() ? List.of("вкл", "выкл") : List.of("on", "off"), b);
    }

    @SafeVarargs
    static SuggestionProvider<ServerCommandSource> words(SuggestionProvider<ServerCommandSource>... providers) {
        return (ctx, builder) -> {
            String remaining = builder.getRemaining();
            int index = remaining.split("\\s+", -1).length - 1;
            if (index >= providers.length) return builder.buildFuture();
            int start = builder.getStart() + remaining.lastIndexOf(' ') + 1;
            return providers[index].getSuggestions(ctx, builder.createOffset(start));
        };
    }

    private ClaimCommands() {}
}
