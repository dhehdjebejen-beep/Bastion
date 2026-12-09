package dev.bastionclaims.core;

import dev.bastionclaims.BastionClaims;
import dev.bastionclaims.config.ClaimConfig;
import dev.bastionclaims.model.Claim;
import dev.bastionclaims.util.Fmt;
import dev.bastionclaims.util.Lang;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;

/**
 * Shared claim-creation logic (validation + limits + overlap) used by both the
 * {@code /claim create} command and the GUI "create" buttons, so the two never
 * drift apart. Returns a ready-to-send, colourised message.
 */
public final class ClaimService {

    private static final int MAX_NAME_LEN = 24;

    public record Result(boolean ok, String message, Claim claim) {}

    private static ClaimConfig cfg() {
        return BastionClaims.config();
    }

    /**
     * Validates the player's current wand selection and creates a claim from it.
     * When {@code fullHeight} is true the claim spans the whole world column and
     * is costed by footprint area; otherwise it is a 3D cuboid costed by volume.
     */
    public static Result tryCreate(ServerPlayerEntity p, String rawName, boolean fullHeight) {
        String owner = p.getGameProfile().name();
        // Strip colour markers before storing: the name is rendered through
        // Fmt.color everywhere it appears, so "&c&l[SERVER]" would show up as a
        // formatted system line to everyone entering the claim.
        String name = Fmt.sanitize(rawName);
        if (name.isEmpty()) return fail("create.noName");
        if (name.length() > MAX_NAME_LEN) name = name.substring(0, MAX_NAME_LEN).trim();
        if (name.isEmpty()) return fail("create.noName");

        Selection sel = Selection.of(p.getUuid());
        if (!sel.complete()) return fail("sel.none");

        int minX = Math.min(sel.x1, sel.x2), maxX = Math.max(sel.x1, sel.x2);
        int minY = Math.min(sel.y1, sel.y2), maxY = Math.max(sel.y1, sel.y2);
        int minZ = Math.min(sel.z1, sel.z2), maxZ = Math.max(sel.z1, sel.z2);
        String dim = sel.dim;

        MinecraftServer server = p.getEntityWorld().getServer();
        ServerWorld world = resolve(server, dim);
        if (fullHeight && world != null) {
            minY = world.getBottomY();
            maxY = world.getBottomY() + world.getHeight() - 1;
        }

        if (ClaimManager.nameTaken(owner, name)) return fail("create.nameTaken");

        int sideX = maxX - minX + 1, sideZ = maxZ - minZ + 1;
        if (Math.min(sideX, sideZ) < cfg().minSideLength) {
            return fail("create.tooSmall", cfg().minSideLength);
        }

        long cost = fullHeight ? (long) sideX * sideZ : (long) sideX * (maxY - minY + 1) * sideZ;

        boolean unlimited = ProtectionService.isOp(p) && cfg().opBypassLimits;
        if (!unlimited) {
            int hours = ProtectionService.playHours(p);
            int maxClaims = cfg().maxClaimsFor(hours);
            if (ClaimManager.countOf(p.getUuid()) >= maxClaims) {
                return failRaw(cfg().message("create.limitClaims", maxClaims, hours)
                        + "\n" + cfg().message("limit.progress", cfg().progressText(hours)));
            }
            long maxBlocks = maxBlocksFor(p);
            if (cost > maxBlocks) return failRaw(cfg().message("create.limitBlocks", cost, maxBlocks) + expandHint());
        }

        Claim overlap = ClaimManager.firstOverlap(dim, minX, minY, minZ, maxX, maxY, maxZ, null);
        if (overlap != null) return fail("create.overlap", overlap.name, overlap.owner);

        Claim c = ClaimManager.create(owner, name, dim, fullHeight, minX, minY, minZ, maxX, maxY, maxZ);
        Selection.clear(p.getUuid());
        String msg = cfg().message(fullHeight ? "create.success2d" : "create.success3d", c.name, cost);
        return new Result(true, msg, c);
    }

    /**
     * Adds the player's current wand selection to {@code c} as another zone, so
     * one claim can be several cuboids joined together instead of eating a claim
     * slot for every wing of a base.
     */
    public static Result tryAddZone(ServerPlayerEntity p, Claim c) {
        Selection sel = Selection.of(p.getUuid());
        if (!sel.complete()) return fail("sel.none");
        if (!sel.dim.equals(c.dim)) return failRaw(cfg().message("sel.diffWorld"));

        if (c.zoneCount() >= cfg().maxZonesPerClaim && !(ProtectionService.isOp(p) && cfg().opBypassLimits)) {
            return failRaw(cfg().message("zone.limit", cfg().maxZonesPerClaim));
        }

        int minX = Math.min(sel.x1, sel.x2), maxX = Math.max(sel.x1, sel.x2);
        int minY = Math.min(sel.y1, sel.y2), maxY = Math.max(sel.y1, sel.y2);
        int minZ = Math.min(sel.z1, sel.z2), maxZ = Math.max(sel.z1, sel.z2);

        // A full-height claim stays full height in every zone, or its cost model
        // (area rather than volume) would stop making sense.
        ServerWorld world = resolve(p.getEntityWorld().getServer(), c.dim);
        if (c.fullHeight && world != null) {
            minY = world.getBottomY();
            maxY = world.getBottomY() + world.getHeight() - 1;
        }

        int sideX = maxX - minX + 1, sideZ = maxZ - minZ + 1;
        if (Math.min(sideX, sideZ) < cfg().minSideLength) {
            return fail("create.tooSmall", cfg().minSideLength);
        }

        Claim.Box zone = Claim.Box.of(minX, minY, minZ, maxX, maxY, maxZ);
        int gap = c.distanceToNearestZone(zone);
        if (gap > cfg().zoneMaxDistance) {
            return failRaw(cfg().message("zone.tooFar", gap, cfg().zoneMaxDistance));
        }

        Claim overlap = ClaimManager.firstOverlap(c.dim, minX, minY, minZ, maxX, maxY, maxZ, null);
        if (overlap != null) {
            return overlap.id.equals(c.id)
                    ? failRaw(cfg().message("zone.overlapSelf"))
                    : fail("create.overlap", overlap.name, overlap.owner);
        }

        boolean unlimited = ProtectionService.isOp(p) && cfg().opBypassLimits;
        if (!unlimited) {
            long maxBlocks = maxBlocksFor(p);
            long after = c.cost() + (c.fullHeight ? zone.area() : zone.volume());
            if (after > maxBlocks) return failRaw(cfg().message("create.limitBlocks", after, maxBlocks) + expandHint());
        }

        ClaimManager.addZone(c, zone);
        Selection.clear(p.getUuid());
        return new Result(true, cfg().message("zone.added", c.name, c.zoneCount(), c.cost()), c);
    }

    /**
     * Resizes an existing zone of {@code c} ({@code zoneIndex == 0} for primary,
     * {@code >= 1} for extra zones) to the player's current wand selection,
     * verifying side length, overlaps, self-zone constraints, and block limits.
     */
    public static Result tryResize(ServerPlayerEntity p, Claim c, int zoneIndex) {
        if (c == null) return fail("delete.notFound", "?");
        Selection sel = Selection.of(p.getUuid());
        if (!sel.complete()) return fail("sel.none");
        if (!sel.dim.equals(c.dim)) return failRaw(cfg().message("sel.diffWorld"));

        int idx = (zoneIndex >= 0 && zoneIndex < c.zoneCount()) ? zoneIndex : 0;

        int minX = Math.min(sel.x1, sel.x2), maxX = Math.max(sel.x1, sel.x2);
        int minY = Math.min(sel.y1, sel.y2), maxY = Math.max(sel.y1, sel.y2);
        int minZ = Math.min(sel.z1, sel.z2), maxZ = Math.max(sel.z1, sel.z2);

        ServerWorld world = resolve(p.getEntityWorld().getServer(), c.dim);
        if (c.fullHeight && world != null) {
            minY = world.getBottomY();
            maxY = world.getBottomY() + world.getHeight() - 1;
        }

        int sideX = maxX - minX + 1, sideZ = maxZ - minZ + 1;
        if (Math.min(sideX, sideZ) < cfg().minSideLength) {
            return fail("create.tooSmall", cfg().minSideLength);
        }

        Claim.Box newBox = Claim.Box.of(minX, minY, minZ, maxX, maxY, maxZ);

        Claim overlap = ClaimManager.firstOverlap(c.dim, minX, minY, minZ, maxX, maxY, maxZ, c.id);
        if (overlap != null) return fail("create.overlap", overlap.name, overlap.owner);

        String selfProblem = resizeSelfConflict(c, idx, newBox, cfg().zoneMaxDistance);
        if (selfProblem != null) {
            if ("overlap".equals(selfProblem)) return fail("resize.overlapSelf");
            int gap = Integer.parseInt(selfProblem);
            return failRaw(cfg().message("zone.tooFar", gap, cfg().zoneMaxDistance));
        }

        boolean unlimited = ProtectionService.isOp(p) && cfg().opBypassLimits;
        long afterCost = resizeCostAfter(c, idx, newBox);
        if (!unlimited) {
            long maxBlocks = maxBlocksFor(p);
            if (afterCost > maxBlocks) {
                return failRaw(cfg().message("create.limitBlocks", afterCost, maxBlocks) + expandHint());
            }
        }

        ClaimManager.resizeZone(c, idx, newBox);
        Selection.clear(p.getUuid());
        return new Result(true, cfg().message("resize.success", c.name, c.cost()), c);
    }

    /** Pure cost calculation after replacing zone {@code zoneIndex} with {@code newBox}. */
    public static long resizeCostAfter(Claim c, int zoneIndex, Claim.Box newBox) {
        java.util.List<Claim.Box> boxes = c.zones();
        long total = 0;
        for (int i = 0; i < boxes.size(); i++) {
            Claim.Box b = (i == zoneIndex) ? newBox : boxes.get(i);
            total += c.fullHeight ? b.area() : b.volume();
        }
        return total;
    }

    /**
     * Checks self-overlap and max-distance against the claim's other zones.
     * Returns {@code null} if OK, {@code "overlap"} if overlapping another zone of {@code c},
     * or the gap distance as a decimal string if too far from the other zones.
     */
    public static String resizeSelfConflict(Claim c, int zoneIndex, Claim.Box newBox, int maxDistance) {
        java.util.List<Claim.Box> boxes = c.zones();
        if (boxes.size() <= 1) return null;
        int nearest = Integer.MAX_VALUE;
        for (int i = 0; i < boxes.size(); i++) {
            if (i == zoneIndex) continue;
            Claim.Box other = boxes.get(i);
            if (Claim.boxesIntersect(newBox.minX, newBox.minY, newBox.minZ, newBox.maxX, newBox.maxY, newBox.maxZ,
                    other.minX, other.minY, other.minZ, other.maxX, other.maxY, other.maxZ)) {
                return "overlap";
            }
            nearest = Math.min(nearest, newBox.distanceTo(other));
        }
        if (nearest > maxDistance) return String.valueOf(nearest);
        return null;
    }

    /**
     * What to tell a player the moment their selection is complete. Naming the
     * exact command to type is the whole point: the mod had a full-height mode
     * from early on, but the only place it was written down was the help screen,
     * so in practice everyone made 3D claims without ever knowing why.
     */
    public static String selectionHint() {
        boolean twoD = cfg().fullHeightByDefault;
        String primary = Lang.t("&aСоздать: &f/claim create <название>");
        String primaryNote = twoD ? Lang.t(" &8(во всю высоту, от бедрока до неба)") : Lang.t(" &8(куб ровно по двум точкам)");
        String other = twoD
                ? Lang.t("&8Нужен куб ровно по точкам: &7/claim create3d <название>")
                : Lang.t("&8Нужно во всю высоту: &7/claim create2d <название>");
        return primary + primaryNote + "\n" + other;
    }

    /** Effective block limit for {@code p} (play-time tier plus purchased expansions). */
    public static long maxBlocksFor(ServerPlayerEntity p) {
        return maxBlocksFor(ProtectionService.playHours(p), PlayerExpansions.bonusBlocks(p.getUuid()));
    }

    /** Effective block limit from play-time hours and purchased bonus blocks (overflow-safe). */
    public static long maxBlocksFor(int playHours, long bonusBlocks) {
        long base = cfg().maxBlocksFor(playHours);
        if (bonusBlocks <= 0) return base;
        return base > Long.MAX_VALUE - bonusBlocks ? Long.MAX_VALUE : base + bonusBlocks;
    }

    private static String expandHint() {
        ClaimConfig.Expansion ex = cfg().expansion;
        if (ex == null || !ex.enabled) return "";
        return "\n" + String.format(Lang.t("&7Увеличить лимит на &f%s&7 блоков за &f%s&7: &f/claim expand"),
                Fmt.num(ex.blocksPerPack), MaxCoreBridge.formatMoney(ex.priceKopecks));
    }

    /**
     * Purchases one block-limit expansion pack via MaxCore Treasury and records it
     * atomically in {@link PlayerExpansions}.
     */
    public static Result tryExpandBlocks(ServerPlayerEntity p) {
        ClaimConfig.Expansion ex = cfg().expansion;
        if (ex == null || !ex.enabled) {
            return failRaw(Lang.t("&cПокупка расширения приватов сейчас отключена."));
        }
        if (ProtectionService.isOp(p) && cfg().opBypassLimits) {
            return failRaw(Lang.t("&7У операторов и так нет лимита блоков — покупать расширение не нужно."));
        }
        if (PlayerExpansions.isReadFailed()) {
            return failRaw(Lang.t("&cНе удалось сохранить расширение: повреждён файл expansions.json. Обратитесь к администрации."));
        }
        int currentPacks = PlayerExpansions.packsOf(p.getUuid());
        if (ex.maxPacks > 0 && currentPacks >= ex.maxPacks) {
            return failRaw(String.format(Lang.t("&cДостигнут предел купленных расширений (%s)."), ex.maxPacks));
        }
        long currentBonus = PlayerExpansions.bonusBlocks(p.getUuid());
        if (currentBonus > Long.MAX_VALUE / 4 - ex.blocksPerPack) {
            return failRaw(Lang.t("&cДостигнут максимальный предел расширения блоков."));
        }
        if (!MaxCoreBridge.hasEconomy()) {
            return failRaw(Lang.t("&cПокупка недоступна: экономика сервера не отвечает."));
        }
        MaxCoreBridge.ChargeResult charge = MaxCoreBridge.charge(
                p, ex.priceKopecks, "claim.expand", "+" + ex.blocksPerPack + " блоков лимита привата");
        if (!charge.ok()) {
            return failRaw(charge.errorMessage());
        }
        PlayerExpansions.grant(p.getUuid(), p.getGameProfile().name(), ex.blocksPerPack, ex.priceKopecks);
        long nextLimit = maxBlocksFor(p);
        String msg = String.format(
                Lang.t("&aЛимит блоков расширен на &f+%s&a за &f%s&a! &7Новый лимит: &f%s &7блоков."),
                Fmt.num(ex.blocksPerPack), MaxCoreBridge.formatMoney(ex.priceKopecks), Fmt.num(nextLimit));
        return new Result(true, msg, null);
    }

    /**
     * Why {@code target} may not take ownership of {@code c}, or {@code null}
     * when they may. Checks target limits unless bypassed.
     */
    public static String transferProblem(ServerPlayerEntity target, Claim c) {
        return transferProblem(null, target, c);
    }

    /**
     * Why {@code target} may not take ownership of {@code c} from {@code from},
     * or {@code null} when allowed. An operator with {@code opBypassLimits}
     * ignores the receiver's claim-count and block-size caps so admin-built
     * claims can be handed over to regular players without hitting their cap.
     */
    public static String transferProblem(ServerPlayerEntity from, ServerPlayerEntity target, Claim c) {
        boolean senderUnlimited = from != null && ProtectionService.isOp(from) && cfg().opBypassLimits;
        boolean targetUnlimited = ProtectionService.isOp(target) && cfg().opBypassLimits;
        int hours = ProtectionService.playHours(target);
        return transferProblem(
                senderUnlimited,
                targetUnlimited,
                target.getGameProfile().name(),
                hours,
                ClaimManager.countOf(target.getUuid()),
                cfg().maxClaimsFor(hours),
                c.cost(),
                maxBlocksFor(target));
    }

    static String transferProblem(boolean senderUnlimited, boolean targetUnlimited,
                                  String targetName, int targetHours, int targetClaimCount,
                                  int targetMaxClaims, long claimCost, long targetMaxBlocks) {
        if (senderUnlimited || targetUnlimited) return null;
        if (targetClaimCount >= targetMaxClaims) {
            return Lang.t("&cУ игрока &f") + targetName + Lang.t("&c уже максимум приватов (")
                    + targetMaxClaims + Lang.t(" при ") + targetHours + Lang.t("ч игры).");
        }
        if (claimCost > targetMaxBlocks) {
            return Lang.t("&cЭтот приват (&f") + claimCost + Lang.t("&c блоков) больше лимита игрока &f")
                    + targetName + "&c (&f" + targetMaxBlocks + Lang.t("&c при ") + targetHours + Lang.t("ч игры).");
        }
        return null;
    }

    private static Result fail(String key, Object... args) {
        return new Result(false, cfg().message(key, args), null);
    }

    /** For a message that is already a full string (not a message key). */
    private static Result failRaw(String literalMessage) {
        return new Result(false, literalMessage, null);
    }

    private static ServerWorld resolve(MinecraftServer server, String dim) {
        try {
            ServerWorld w = server.getWorld(RegistryKey.of(RegistryKeys.WORLD, Identifier.of(dim)));
            if (w != null) return w;
        } catch (Exception ignored) {
        }
        return server.getOverworld();
    }

    private ClaimService() {}
}
