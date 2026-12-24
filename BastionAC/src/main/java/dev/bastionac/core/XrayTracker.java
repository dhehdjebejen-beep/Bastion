package dev.bastionac.core;

import dev.bastionac.BastionAC;
import net.minecraft.block.BlockState;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/**
 * Statistical X-ray detection — observe-only, EDR-fed.
 *
 * <p>X-ray cannot be caught by a single packet: the cheat's whole point is
 * that every individual block break looks perfectly legitimate. What it
 * cannot hide is the <em>statistical shape</em> of a mining session, so
 * this tracker measures three independent signals over a session and feeds
 * each confirmed one into the attack-chain detector as a PROBE — never a
 * ban on its own. Staff are told (3.1): every verdict at once, hidden-ore
 * breaks at most once a minute per player, with the count in between:
 *
 * <ol>
 *   <li><b>Hidden-ore break</b> — a valuable overworld ore broken with no
 *       air adjacent on any of the 6 sides at the moment of the break. A
 *       vanilla client has no way to even know that ore exists: every
 *       legitimate discovery path (tunneling, caving, following a revealed
 *       vein) produces air-adjacency first. Ancient debris is excluded —
 *       blind bed-bombing in the Nether is the legitimate meta and produces
 *       hidden debris by the dozen.</li>
 *   <li><b>Pure-ore session</b> — 5+ valuable ores with under 20 stone-like
 *       blocks mined, of which at least 3 were hidden. A cave explorer
 *       mines exposed ores and produces stone alongside; the hidden
 *       requirement is what separates a lucky spelunker from a tracer.</li>
 *   <li><b>High ratio</b> — diamond-to-stone-like ratio above 0.12 once
 *       100+ stone-like blocks have been mined. Natural mining sits around
 *       0.05-0.08; a tunneling X-ray sees the diamonds through the wall and
 *       skips everything worthless, pushing the ratio up regardless of the
 *       hidden signal (which tunneling legitimately produces by removing
 *       the cover first).</li>
 * </ol>
 *
 * <p>Each hidden break is one PROBE (weight 1); confirmed pure-ore and
 * high-ratio verdicts are worth 3 and 4 probes respectively. Twenty chain
 * points arm the engine's stricter thresholds; a burned chain (repeated
 * confirmed pattern) escalates to the top of the ban ladder via
 * {@link BanManager#chainBan} — a temp-ban, never an automatic permaban.
 * That is the EDR philosophy: single triggers warn, correlated chains act.
 */
public final class XrayTracker {

    /** Valuable-ore count that starts a pure-ore verdict. */
    static final int PURE_ORE_MIN = 5;
    /** Stone-like cap for a pure-ore verdict (fewer than this = no digging happened). */
    static final int PURE_ORE_MAX_STONE = 20;
    /** Hidden breaks required inside a pure-ore verdict. */
    static final int PURE_ORE_MIN_HIDDEN = 3;
    /** Ore-to-stone-like ratio that confirms a high-ratio verdict. */
    static final double HIGH_RATIO = 0.35;
    /** Stone-like count before the ratio is judged at all. */
    static final int RATIO_STONE_BASELINE = 100;
    /** Stone-like break that freezes the "honest prefix" for the purity-drop verdict. */
    static final int HONEST_PREFIX_STONE = 60;
    /** Altitude at and above which open surface/mountain veins are excluded from ratio/purity-drop probes. */
    static final int SURFACE_ALTITUDE_Y = 64;
    /** Window of stone-like blocks after the prefix in which the drop is judged. */
    static final int DROP_WINDOW_STONE = 40;
    /** Valuable ores inside the window that confirm the drop. */
    static final int DROP_MIN_ORES = 6;

    /** Pure verdict for tests. */
    public static final String KIND_HIDDEN = "hidden-ore";
    public static final String KIND_PURE = "pure-ore";
    public static final String KIND_RATIO = "high-ratio";
    public static final String KIND_DROP = "purity-drop";

    private XrayTracker() {}

    // ------------------------------------------------------------------ classification

    /**
     * Ore families the tracker counts as valuable: diamond and emerald are
     * the crown jewels, but a tracer hoovers iron, gold, copper, lapis,
     * redstone and coal too — an iron-and-diamond mix is the most common
     * xray shape and would be invisible to a diamond-only ratio. Ancient
     * debris is excluded (Nether bed-bombing is the legitimate meta).
     */
    public enum OreFamily { DIAMOND, EMERALD, OTHER_VALUABLE, OTHER }

    /**
     * Classifies a broken block state into the families this tracker counts.
     * Pure function over the state so unit tests can drive it with fake
     * classifiers — see {@link #classify(boolean, boolean)}.
     */
    public static OreFamily classify(BlockState state) {
        if (state == null) return OreFamily.OTHER;
        if (state.isIn(BlockTags.DIAMOND_ORES)) return OreFamily.DIAMOND;
        if (state.isIn(BlockTags.EMERALD_ORES)) return OreFamily.EMERALD;
        if (state.isIn(BlockTags.IRON_ORES) || state.isIn(BlockTags.COPPER_ORES)
                || state.isIn(BlockTags.REDSTONE_ORES) || state.isIn(BlockTags.LAPIS_ORES)
                || state.isIn(BlockTags.COAL_ORES) || state.isIn(BlockTags.GOLD_ORES)) {
            return OreFamily.OTHER_VALUABLE;
        }
        return OreFamily.OTHER;
    }

    /**
     * Pure classification from tag booleans (test-friendly form of
     * {@link #classify(BlockState)}).
     */
    public static OreFamily classify(boolean diamondOre, boolean emeraldOre) {
        if (diamondOre) return OreFamily.DIAMOND;
        if (emeraldOre) return OreFamily.EMERALD;
        return OreFamily.OTHER;
    }

    /**
     * Pure classification with the extended families (test-friendly).
     */
    public static OreFamily classify(boolean diamondOre, boolean emeraldOre, boolean otherValuable) {
        if (diamondOre) return OreFamily.DIAMOND;
        if (emeraldOre) return OreFamily.EMERALD;
        if (otherValuable) return OreFamily.OTHER_VALUABLE;
        return OreFamily.OTHER;
    }

    /**
     * True for stone-like blocks: the ground an honest miner moves through
     * and the material every ore spawns inside of. Counting only these (and
     * not dirt, gravel or netherrack) keeps the ratio about the decision
     * "skip the worthless, take the valuable" that defines X-ray.
     */
    public static boolean isStoneLike(BlockState state) {
        // Deepslate and tuff too (3.0). Diamonds live below y=0, where the
        // ground is deepslate — the old stone-only count saw a deep miner dig
        // almost nothing, so every ore he found pushed the ratio verdicts
        // towards "tracer". That is half of what made an honest deep miner look
        // like one.
        return state != null && (state.isIn(BlockTags.STONE_ORE_REPLACEABLES)
                || state.isIn(BlockTags.DEEPSLATE_ORE_REPLACEABLES)
                || state.isIn(BlockTags.BASE_STONE_OVERWORLD));
    }

    // ------------------------------------------------------------------ verdicts (pure)

    /**
     * Pure-ore verdict. {@code hidden} must have been confirmed per-ore at
     * break time; this only aggregates.
     */
    public static boolean isPureOreSession(int valuableOres, int stoneLike, int hiddenOres) {
        return valuableOres >= PURE_ORE_MIN
                && stoneLike < PURE_ORE_MAX_STONE
                && hiddenOres >= PURE_ORE_MIN_HIDDEN;
    }

    /** High-ratio verdict over the session counters (all valuable ores). */
    public static boolean isHighRatio(int valuableOres, int stoneLike) {
        return stoneLike >= RATIO_STONE_BASELINE
                && (double) valuableOres / stoneLike > HIGH_RATIO;
    }

    /**
     * Purity-drop verdict: an honest prefix (60+ stone-like) followed by a
     * window of near-pure valuable mining. Pure over the window counters.
     */
    public static boolean isPurityDrop(int oresInWindow, int stoneInWindow) {
        return oresInWindow >= DROP_MIN_ORES
                && stoneInWindow <= DROP_WINDOW_STONE;
    }

    // ------------------------------------------------------------------ live path

    /** Whether a valuable ore break counts towards purity-drop and high-ratio counters. */
    public static boolean countsForRatioAndDrop(boolean coalOrCopper, int y, boolean hasAdjacentAir) {
        if (coalOrCopper) return false;
        // Custom mountain generation exposes huge iron/gold/emerald veins on high slopes (Y >= 64).
        // Underground mining (Y < 64) and any buried ore (!hasAdjacentAir) still count as before.
        return y < SURFACE_ALTITUDE_Y || !hasAdjacentAir;
    }

    /**
     * Records one confirmed block break (accepted by WorldChecks — the
     * STOP_DESTROY_BLOCK path or the insta-mine START path) and updates the
     * session counters. Returns the ore family when the break was a hidden
     * valuable ore, or null when nothing noteworthy happened.
     */
    public static OreFamily noteBreak(ServerPlayerEntity player, PlayerData d,
                                       BlockState state, BlockPos pos, boolean hasAdjacentAir) {
        if (state == null) return null;
        if (isStoneLike(state)) {
            d.xrayStoneLike++;
            judgeRatio(player, d);
            judgeDrop(player, d);
            return null;
        }
        OreFamily fam = classify(state);
        if (fam == OreFamily.OTHER) return null;

        // Nether dimension guard is implicit: tracked ore families do not
        // generate there, and ancient debris never matches those tags, so
        // the bed-bombing meta is excluded by classification alone.
        d.xrayValuable++;
        // Coal and copper come in big veins, often open to the air on a hillside: clearing one
        // after a stretch of tunnelling is no jump in luck. prior incident a 59-block coal vein at y 61-66
        // ("скрытых 0") raised four purity-drop warnings. The high ratio leaves them out too: the
        // custom terrain grows mountains with coal on the surface, and 66 open ores to 100 stone
        // raised a high-ratio warning the same evening. They still count everywhere else.
        if (countsForRatioAndDrop(state.isIn(BlockTags.COAL_ORES) || state.isIn(BlockTags.COPPER_ORES),
                pos.getY(), hasAdjacentAir)) {
            d.xrayWindowOres++;
            d.xrayRatioOres++;
        }
        if (!hasAdjacentAir) {
            d.xrayHidden++;
            d.xrayHiddenOreFamily = fam;
            feed(player, d, KIND_HIDDEN, weightOf(fam),
                    " @" + pos.getX() + " " + pos.getY() + " " + pos.getZ());
        }
        if (isPureOreSession(d.xrayValuable, d.xrayStoneLike, d.xrayHidden)
                && d.xrayValuable == PURE_ORE_MIN) {
            feed(player, d, KIND_PURE, 3);
        }
        judgeDrop(player, d);
        return fam;
    }

    /**
     * A break of a valuable ore that InteractWalls refused because none of its
     * faces was in view (3.5). The ore stays where it is, so it is not counted
     * as mined; but with every face covered it was only findable by seeing
     * through stone, which is the hidden-ore signal. Returns the family, or
     * null when the block is not a tracked ore or it was not covered.
     */
    public static OreFamily noteRefusedBreak(ServerPlayerEntity player, PlayerData d,
                                             BlockState state, BlockPos pos, boolean hasAdjacentAir) {
        if (state == null || hasAdjacentAir) return null;
        OreFamily fam = classify(state);
        if (fam == OreFamily.OTHER) return null;
        d.xrayHidden++;
        d.xrayHiddenOreFamily = fam;
        feed(player, d, KIND_HIDDEN, weightOf(fam),
                " @" + pos.getX() + " " + pos.getY() + " " + pos.getZ() + Lang.t(" (сквозь блок)"));
        return fam;
    }

    /**
     * X-ray shows what is behind stone. A miner who has not taken one ore with all faces covered is
     * working what can be seen: prior incident six "jumps" at 138-272 ores with «скрытых 0», a cave with its
     * walls full of ore. No verdict on the ratio alone. Pure.
     */
    public static boolean foundBuried(int hiddenOres) {
        return hiddenOres >= 2;
    }

    private static void judgeRatio(ServerPlayerEntity player, PlayerData d) {
        // Fire once per threshold crossing, not per block: compare against
        // the baseline so the verdict lands on the first stone-like break
        // that completes the evidence window.
        if (d.xrayStoneLike == RATIO_STONE_BASELINE && isHighRatio(d.xrayRatioOres, d.xrayStoneLike)
                && foundBuried(d.xrayHidden)) {
            feed(player, d, KIND_RATIO, 4);
        }
    }

    /**
     * Purity-drop judge: once an honest prefix is frozen, the following
     * stone/ore window is measured. On confirmation the window resets —
     * the verdict fires once per episode, not per block.
     */
    private static void judgeDrop(ServerPlayerEntity player, PlayerData d) {
        if (d.xrayPrefixFrozen) {
            if (d.xrayWindowStone >= HONEST_PREFIX_STONE) {
                // The window is already larger than the honest prefix itself:
                // sustained mixed mining, not a drop. Refreeze and move on.
                d.xrayPrefixFrozen = false;
                return;
            }
            if (d.xrayWindowStone >= DROP_WINDOW_STONE || d.xrayWindowOres >= DROP_MIN_ORES * 3) {
                if (isPurityDrop(d.xrayWindowOres, d.xrayWindowStone) && foundBuried(d.xrayHidden)) {
                    feed(player, d, KIND_DROP, 5);
                    d.xrayWindowStone = 0;
                    d.xrayWindowOres = 0;
                    d.xrayPrefixFrozen = false;
                } else if (d.xrayWindowStone >= DROP_WINDOW_STONE) {
                    // Window closed without a verdict: honest continuation.
                    d.xrayPrefixFrozen = false;
                }
            }
        } else if (d.xrayStoneLike >= HONEST_PREFIX_STONE) {
            d.xrayPrefixFrozen = true;
            d.xrayWindowStone = 0;
            d.xrayWindowOres = 0;
        }
    }

    private static void feed(ServerPlayerEntity player, PlayerData d, String kind, int probes) {
        feed(player, d, kind, probes, "");
    }

    private static void feed(ServerPlayerEntity player, PlayerData d, String kind, int probes, String where) {
        tellStaff(player, d, kind, where);
        AttackChainDetector.probe(new ChainPlayerAdapter(player), "xray",
                kind + where + Lang.t(" (руд ") + d.xrayValuable + Lang.t(", камень ") + d.xrayStoneLike
                        + Lang.t(", скрытых ") + d.xrayHidden + ")", probes);
        // A suspicious mining moment: the analyzer looks at the whole session.
        dev.bastionac.argus.Argus.signal(player, dev.bastionac.argus.Signal.Kind.XRAY_PROBE,
                kind + where + Lang.t(" — руд ") + d.xrayValuable + Lang.t(", камня ") + d.xrayStoneLike + Lang.t(", скрытых ") + d.xrayHidden);
    }

    /**
     * The staff side of a finding. It used to have none: the probes reached the
     * chain and Argus, but no line ever reached chat or the console, so X-ray
     * was the one detection staff could not see. Verdicts (pure-ore, ratio,
     * purity drop) fire once per episode and always go out; hidden-ore breaks
     * fire per block and are throttled, the skipped ones counted into the next.
     */
    private static void tellStaff(ServerPlayerEntity player, PlayerData d, String kind, String where) {
        var cfg = BastionAC.config().general;
        if (!cfg.xrayAlerts) return;
        boolean verdict = !KIND_HIDDEN.equals(kind);
        int batched = verdict ? 1 : hiddenBatch(d, System.currentTimeMillis(), cfg.xrayHiddenAlertSeconds);
        if (batched == 0) return;
        String stats = Lang.t("руд ") + d.xrayValuable + Lang.t(", камня ") + d.xrayStoneLike + Lang.t(", скрытых ") + d.xrayHidden;
        Alerts.sendXray(player, labelOf(kind) + (batched > 1 ? " ×" + batched : ""), where.trim(), stats, verdict);
    }

    /**
     * Throttle for hidden-ore alerts: how many hidden breaks the alert due now
     * reports, or 0 while the player's cooldown is still running (the break is
     * then counted into the next one).
     */
    static int hiddenBatch(PlayerData d, long now, int cooldownSeconds) {
        d.xrayHiddenSinceAlert++;
        if (d.xrayLastHiddenAlertMs != 0 && now - d.xrayLastHiddenAlertMs < cooldownSeconds * 1000L) return 0;
        int n = d.xrayHiddenSinceAlert;
        d.xrayHiddenSinceAlert = 0;
        d.xrayLastHiddenAlertMs = now;
        return n;
    }

    /** Staff-facing name of a finding. */
    static String labelOf(String kind) {
        return switch (kind) {
            case KIND_HIDDEN -> Lang.t("скрытая руда");
            case KIND_PURE -> Lang.t("чистая руда без камня");
            case KIND_RATIO -> Lang.t("слишком много руды на камень");
            case KIND_DROP -> Lang.t("резкий скачок руды");
            default -> kind;
        };
    }

    private static int weightOf(OreFamily fam) {
        // Emerald is biome-gated and appears in clusters a caver can luck
        // into exposed; diamond hidden behind full stone is the strongest
        // single signal in the game.
        return fam == OreFamily.DIAMOND ? 1 : 1;
    }

    /**
     * Whether the ore could be seen from any side: any neighbour that does not
     * fully hide it — air, a liquid, glass, leaves, lichen, moss carpet,
     * dripstone, a slab, a torch… (3.0).
     *
     * <p>Until 2.30 only air counted. An ore beside water, lava or a sheet of
     * glow lichen was "hidden", so everyone who mined along an underwater
     * ravine or a lush cave fed the X-ray probe: one player, who swam
     * a lot, collected fourteen of those. What X-ray actually gives a
     * player is sight through opaque full blocks; anything else the player
     * can look through himself.
     */
    public static boolean hasAdjacentAir(net.minecraft.world.WorldAccess world, BlockPos pos) {
        return exposedFaces(world, pos) != 0;
    }

    /** Bit {@code d.getIndex()} set for every face whose neighbour does not fully hide the block. */
    public static int exposedFaces(net.minecraft.world.BlockView world, BlockPos pos) {
        int mask = 0;
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (Direction dir : Direction.values()) {
            m.set(pos.getX() + dir.getOffsetX(), pos.getY() + dir.getOffsetY(), pos.getZ() + dir.getOffsetZ());
            if (isOpen(world.getBlockState(m))) mask |= 1 << dir.getIndex();
        }
        return mask;
    }

    /** A block one can see through: anything but an opaque full cube, and any liquid. */
    public static boolean isOpen(BlockState s) {
        return s.isAir() || !s.getFluidState().isEmpty() || !s.isOpaqueFullCube();
    }

    /** One nibble of the ore context the telemetry stores around a broken ore. */
    public static int contextOf(BlockState s) {
        if (!s.getFluidState().isEmpty()) return dev.bastionac.telemetry.TelemetryFormat.CTX_LIQUID;
        if (isOpen(s)) return dev.bastionac.telemetry.TelemetryFormat.CTX_OPEN;
        OreFamily f = classify(s);
        if (f == OreFamily.DIAMOND) return dev.bastionac.telemetry.TelemetryFormat.CTX_DIAMOND;
        if (f != OreFamily.OTHER) return dev.bastionac.telemetry.TelemetryFormat.CTX_ORE;
        if (isStoneLike(s)) return dev.bastionac.telemetry.TelemetryFormat.CTX_STONE;
        return dev.bastionac.telemetry.TelemetryFormat.CTX_SOLID;
    }

    /** Called on join: fresh session counters per connection. */
    public static void attach(ServerPlayerEntity player, PlayerData d) {
        d.xrayStoneLike = 0;
        d.xrayValuable = 0;
        d.xrayHidden = 0;
        d.xrayHiddenOreFamily = null;
        d.xrayPrefixFrozen = false;
        d.xrayWindowStone = 0;
        d.xrayWindowOres = 0;
        d.xrayRatioOres = 0;
        d.xrayLastHiddenAlertMs = 0;
        d.xrayHiddenSinceAlert = 0;
    }

    /** Session summary for the player card UI. */
    public static String summary(PlayerData d) {
        if (d == null) return Lang.t("нет данных");
        return Lang.t("руд=") + d.xrayValuable + Lang.t(", камня=") + d.xrayStoneLike
                + Lang.t(", скрытых=") + d.xrayHidden
                + (isHighRatio(d.xrayValuable, d.xrayStoneLike) ? " [ratio]" : "");
    }
}
