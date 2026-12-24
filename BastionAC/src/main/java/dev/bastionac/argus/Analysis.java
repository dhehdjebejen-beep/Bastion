package dev.bastionac.argus;

import dev.bastionac.BastionAC;
import dev.bastionac.argus.features.ClientFeatures;
import dev.bastionac.argus.features.CombatFeatures;
import dev.bastionac.argus.features.ElytraFeatures;
import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.argus.features.MiningFeatures;
import dev.bastionac.argus.features.MovementFeatures;
import dev.bastionac.argus.features.PacketFeatures;
import dev.bastionac.argus.features.VehicleFeatures;
import dev.bastionac.argus.features.WorldFeatures;
import dev.bastionac.core.Lang;
import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.TelemetryIO;
import dev.bastionac.telemetry.TelemetryReader;
import net.minecraft.block.Block;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * One analysis, start to finish, on the Argus thread: find the player's
 * session files that overlap the window, decode them, measure every feature,
 * read the world around the tunnels if there was digging, score.
 */
final class Analysis {

    /** What to analyse. */
    static final class Input {
        String uuid;
        String name;
        long from, to;
        boolean worldSample;
        double signalEvidence;
        /** A single file instead of a window (the background session scan). */
        Path file;
        /** Where the live menu reads how far this run has got; null for background scans. */
        ArgusProgress progress;
    }

    /** What came out. */
    static final class Output {
        final FeatureSet features = new FeatureSet();
        Scorer.Result result;
        final List<String> files = new ArrayList<>();
        final List<String> reducedFiles = new ArrayList<>();
        double minutes;
        boolean sampled;
        String sampleNote;
        String brand;
        boolean brandUnknown;
        final List<String> channels = new ArrayList<>();
        int protocol = -1;
        boolean keys;
        String cheatChannel;
        int flags;
        final Map<String, Integer> flagsByCheck = new LinkedHashMap<>();
        long attacks, broken, ores;
        String error;
    }

    private static final Map<Integer, Float> SLIP = new ConcurrentHashMap<>();
    private static final Map<Integer, Integer> CATEGORY = new ConcurrentHashMap<>();

    static boolean blockItem(int raw) {
        return raw > 0 && net.minecraft.registry.Registries.ITEM.get(raw) instanceof net.minecraft.item.BlockItem;
    }

    static final MovementFeatures.BlockInfo BLOCKS = new MovementFeatures.BlockInfo() {
      public float slipperiness(int raw) { return SLIP.computeIfAbsent(raw, r -> {
        try {
            return Block.getStateFromRawId(r).getBlock().getSlipperiness();
        } catch (Throwable t) {
            return 0.6f;
        }
      }); }
      public boolean spear(int raw) {
          if (raw < 0) return false;
          try {
              var item = net.minecraft.registry.Registries.ITEM.get(raw);
              return item != null && item.getComponents().contains(net.minecraft.component.DataComponentTypes.KINETIC_WEAPON);
          } catch (Throwable t) {
              return false;
          }
      }
      public float useMultiplier(int raw) {
          if (raw < 0) return Float.NaN;
          try {
              var item = net.minecraft.registry.Registries.ITEM.get(raw);
              if (item == null) return Float.NaN;
              if (spear(raw)) return 1f;
              var action = item.getDefaultStack().getUseAction();
              return switch(action) {
                  case EAT, DRINK, BLOCK, BOW, CROSSBOW, SPEAR -> .2f;
                  default -> Float.NaN;
              };
          } catch (Throwable t) {
              return Float.NaN;
          }
      }
    };

    static final MiningFeatures.Classifier CLASSIFY = raw -> CATEGORY.computeIfAbsent(raw, r -> {
        try {
            return dev.bastionac.core.XrayTracker.contextOf(Block.getStateFromRawId(r));
        } catch (Throwable t) {
            return dev.bastionac.telemetry.TelemetryFormat.CTX_SOLID;
        }
    });

    static final VehicleFeatures.Context VEHICLES = new VehicleFeatures.Context() {
        public String vehicle(int storedType) {
            if (storedType <= 0) return null;
            try {
                var type = net.minecraft.registry.Registries.ENTITY_TYPE.get(storedType - 1);
                return type == null ? null : net.minecraft.registry.Registries.ENTITY_TYPE.getId(type).toString();
            } catch (Throwable t) {
                return null;
            }
        }

        public VehicleFeatures.Surface surface(int raw) {
            try {
                var state = Block.getStateFromRawId(raw);
                var block = state.getBlock();
                var kind = VehicleFeatures.SurfaceKind.UNKNOWN;
                if (state.isAir()) kind = VehicleFeatures.SurfaceKind.AIR;
                else if (!state.getFluidState().isEmpty()) kind = VehicleFeatures.SurfaceKind.LIQUID;
                else if (block.getSlipperiness() > 0.9f) kind = VehicleFeatures.SurfaceKind.ICE;
                else if (block != net.minecraft.block.Blocks.SLIME_BLOCK && block != net.minecraft.block.Blocks.HONEY_BLOCK
                        && state.isFullCube(net.minecraft.world.EmptyBlockView.INSTANCE, net.minecraft.util.math.BlockPos.ORIGIN))
                    kind = VehicleFeatures.SurfaceKind.LAND;
                return new VehicleFeatures.Surface(kind, block.getSlipperiness());
            } catch (Throwable t) {
                return new VehicleFeatures.Surface(VehicleFeatures.SurfaceKind.UNKNOWN, 0.6);
            }
        }
    };

    private Analysis() {}

    static Output run(Input in, Baselines base, Calibration cal) {
        Output out = new Output();
        ArgusProgress p = in.progress;
        try {
            at(p, ArgusProgress.Stage.READING);
            TelemetryIO.drain(10_000);   // chunks the server thread handed over must be on disk first
            List<SessionData> sessions = load(in, out);
            if (sessions.isEmpty()) {
                at(p, ArgusProgress.Stage.SCORING);
                out.result = Scorer.score(out.features, base, in.uuid, cal, in.signalEvidence);
                return out;
            }
            // One stage at a time over all sessions, so the live menu moves
            // forward only. Every feature still sees its sessions in order.
            int n = sessions.size();
            at(p, ArgusProgress.Stage.MOVEMENT);
            for (int i = 0; i < n; i++) {
                step(p, i, n);
                MovementFeatures.analyze(sessions.get(i), out.features, BLOCKS);
                VehicleFeatures.analyze(sessions.get(i), out.features, VEHICLES);
                ElytraFeatures.analyze(sessions.get(i), out.features);
            }
            at(p, ArgusProgress.Stage.PACKETS);
            for (int i = 0; i < n; i++) {
                step(p, i, n);
                PacketFeatures.analyze(sessions.get(i), out.features);
            }
            at(p, ArgusProgress.Stage.COMBAT);
            for (int i = 0; i < n; i++) {
                step(p, i, n);
                CombatFeatures.analyze(sessions.get(i), out.features);
            }
            int actKicks = 0;
            for (SessionData s : sessions) {
                out.minutes += s.durationMs() / 60_000.0;
                out.attacks += s.attacks.size();
                out.broken += s.brokenT.n;
                out.ores += s.oreContexts.size();
                for (int i = 0; i < s.flagT.n; i++) {
                    out.flags++;
                    out.flagsByCheck.merge(s.flagCheck.get(i), 1, Integer::sum);
                }
                for (int i = 0; i < s.actKind.n; i++) {
                    if (s.actKind.a[i] == dev.bastionac.telemetry.TelemetryFormat.ACT_KICK
                            && i < s.actText.size() && independentKick(s.actText.get(i))) actKicks++;
                }
            }
            at(p, ArgusProgress.Stage.CLIENT);
            SessionData last = sessions.get(sessions.size() - 1);
            var client = ClientFeatures.analyze(sessions, out.features);
            if (client != null) {
                out.brand = client.snapshot().brand();
                out.brandUnknown = !ClientFeatures.isKnownBrand(out.brand);
                out.channels.addAll(client.snapshot().channels());
                out.cheatChannel = client.cheatChannel();
            }
            out.protocol = last.protocol;
            out.keys = last.hasInput && !dev.bastionac.core.ClientVersion.legacy(last.protocol);

            if (in.worldSample) at(p, ArgusProgress.Stage.WORLD);
            WorldSample sample = in.worldSample ? sample(sessions, out, p) : null;
            at(p, ArgusProgress.Stage.MINING);
            for (int i = 0; i < n; i++) {
                step(p, i, n);
                WorldFeatures.analyze(sessions.get(i), out.features, Analysis::blockItem);
                MiningFeatures.analyze(sessions.get(i), out.features, CLASSIFY, sample);
            }
            at(p, ArgusProgress.Stage.SCORING);
            double sig = Math.max(in.signalEvidence, telemetryFlagEvidence(out.flagsByCheck, actKicks));
            out.result = Scorer.score(out.features, base, in.uuid, cal, sig);
        } catch (Throwable t) {
            out.error = t.toString();
            BastionAC.LOGGER.warn("Argus analysis of {} failed", in.name, t);
            if (out.result == null) out.result = Scorer.score(new FeatureSet(), base, in.uuid, cal, in.signalEvidence);
        }
        return out;
    }

    /** The player's session files overlapping the window, decoded inside it. */
    private static List<SessionData> load(Input in, Output out) throws java.io.IOException {
        List<Path> files = new ArrayList<>();
        if (in.file != null) {
            files.add(in.file);
        } else {
            List<Path> all = TelemetryIO.filesOf(in.uuid);
            for (int i = 0; i < all.size(); i++) {
                long start = startOf(all.get(i));
                long nextStart = i + 1 < all.size() ? startOf(all.get(i + 1)) : Long.MAX_VALUE;
                if (start <= in.to && nextStart >= in.from) files.add(all.get(i));
            }
        }
        List<SessionData> sessions = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            Path f = files.get(i);
            step(in.progress, i, files.size());
            SessionData s = in.file != null ? TelemetryReader.read(f) : TelemetryReader.read(f, in.from, in.to);
            if (s.moveT.n == 0 && s.actionT.n == 0 && s.brokenT.n == 0 && s.attacks.isEmpty() && s.tickEndT.n == 0) continue;
            sessions.add(s);
            out.files.add(f.getFileName().toString());
            if (dev.bastionac.core.ClientVersion.legacy(s.protocol)) out.reducedFiles.add(f.getFileName().toString());
        }
        return sessions;
    }

    /** Start time encoded in a session file name ("…__yyyyMMdd-HHmmss.btl.gz"). */
    static long startOf(Path p) {
        String n = p.getFileName().toString();
        int i = n.lastIndexOf("__");
        try {
            java.time.LocalDateTime t = java.time.LocalDateTime.parse(n.substring(i + 2, i + 17),
                    java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            return t.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * The rock around the tunnels: the box of every overworld block the player
     * broke, grown by a few blocks — only when there was real digging, and
     * only as much as the sampler allows (the most recent digging first).
     */
    private static WorldSample sample(List<SessionData> sessions, Output out, ArgusProgress progress) {
        List<long[]> dug = new ArrayList<>();
        for (SessionData s : sessions) {
            for (int i = 0; i < s.brokenT.n; i++) {
                if (s.brokenWorld.a[i] != 0) continue;
                long p = s.brokenPos.a[i];
                dug.add(new long[]{MiningFeatures.unpackX(p), MiningFeatures.unpackY(p), MiningFeatures.unpackZ(p)});
            }
        }
        if (dug.size() < 40) {
            out.sampleNote = Lang.t("копания мало — мир не читался");
            return null;
        }
        // Most recent digging first, until the box would be too large.
        int from = Math.max(0, dug.size() - 1500);
        long[] box = null;
        for (int i = dug.size() - 1; i >= from; i--) {
            long[] d = dug.get(i);
            long[] nb = box == null ? new long[]{d[0], d[1], d[2], d[0], d[1], d[2]} : box.clone();
            nb[0] = Math.min(nb[0], d[0]);
            nb[1] = Math.min(nb[1], d[1]);
            nb[2] = Math.min(nb[2], d[2]);
            nb[3] = Math.max(nb[3], d[0]);
            nb[4] = Math.max(nb[4], d[1]);
            nb[5] = Math.max(nb[5], d[2]);
            long vol = (nb[3] - nb[0] + 13) * (nb[4] - nb[1] + 9) * (nb[5] - nb[2] + 13);
            if (vol > WorldSampler.MAX_CELLS) break;
            box = nb;
        }
        if (box == null) return null;
        try {
            java.util.concurrent.CompletableFuture<WorldSample> f = WorldSampler.request((int) box[0] - 6,
                    (int) box[1] - 4, (int) box[2] - 6, (int) box[3] + 6, (int) box[4] + 4, (int) box[5] + 6);
            // Wait in small steps, reporting how many cells the server has read.
            long until = System.currentTimeMillis() + 90_000;
            WorldSample w;
            while (true) {
                try {
                    w = f.get(250, TimeUnit.MILLISECONDS);
                    break;
                } catch (java.util.concurrent.TimeoutException te) {
                    if (System.currentTimeMillis() > until) throw te;
                    int[] pr = WorldSampler.progressOf(f);
                    if (progress != null && pr != null) {
                        progress.step(pr[0], pr[1]);
                        progress.detail(pr[2] > 0 ? Lang.t("ждёт очереди чтения мира (") + pr[2] + ")"
                                : String.format(java.util.Locale.ROOT, Lang.t("прочитано %,d из %,d блоков"), pr[0], pr[1]));
                    }
                }
            }
            out.sampled = w != null;
            out.sampleNote = w == null ? Lang.t("мир не прочитан") : Lang.t("прочитано ") + w.volume() + Lang.t(" блоков вокруг туннелей");
            return w;
        } catch (Exception e) {
            out.sampleNote = Lang.t("мир не прочитан: ") + e.getClass().getSimpleName();
            return null;
        }
    }

    private static void at(ArgusProgress p, ArgusProgress.Stage s) {
        if (p != null) p.stage(s);
    }

    /** Before item {@code i} of {@code n} (so the bar shows work done, not started). */
    private static void step(ArgusProgress p, int i, int n) {
        if (p != null) {
            p.step(i, n);
            p.detail(n > 1 ? (i + 1) + Lang.t(" из ") + n : null);
        }
    }

    /** Feature values with enough data behind them — what a finished session adds to the baselines. */
    static Map<String, Double> baselineValues(FeatureSet fs) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (Features.Spec spec : Features.ALL.values()) {
            if (spec.agg() == Features.Agg.FLAG || spec.agg() == Features.Agg.Z) continue;
            FeatureSet.Value v = fs.value(spec);
            if (v != null && Double.isFinite(v.value()) && v.support() >= spec.minSupport()) m.put(spec.key(), v.value());
        }
        return m;
    }

    /** Read only the structured text emitted for a check kick. Recording and
     * replay may use different languages. An unattributed kick is not a vote. */
    static boolean independentKick(String text) {
        if (text == null) return false;
        String ru = "кик по проверке ", en = "kick by check ";
        String prefix = text.startsWith(ru) ? ru : text.startsWith(en) ? en : Lang.t(ru);
        return !prefix.isEmpty() && text.startsWith(prefix) && Argus.independentKick(text.substring(prefix.length()));
    }

    /**
     * Multi-check flag burst evidence recorded in session telemetry (including
     * cooldown-suppressed repeats and sub-alert probes across distinct checks).
     * Requires at least two distinct checks flagging repeatedly so isolated
     * lag hiccups or single-check quirks stay 0.
     */
    static double telemetryFlagEvidence(Map<String, Integer> flagsByCheck) {
        return telemetryFlagEvidence(flagsByCheck, 0);
    }

    static double telemetryFlagEvidence(Map<String, Integer> flagsByCheck, int actKicks) {
        double sum = 0;
        int repeatedChecks = 0;
        if (flagsByCheck != null && !flagsByCheck.isEmpty()) {
            for (var entry : flagsByCheck.entrySet()) {
                if (Argus.cadenceAlert(entry.getKey())) continue;
                int count = entry.getValue();
                if (count < 2) continue;
                repeatedChecks++;
                sum += Signal.Kind.ALERT.prior * Math.min(2.5, 1.0 + Math.log(count));
            }
        }
        if (actKicks > 0) {
            sum += Signal.Kind.AC_KICK.prior * Math.min(1.5, 1.0 + 0.25 * (actKicks - 1));
            return Math.min(2.5, sum + 0.35 * Math.max(0, repeatedChecks - 1));
        }
        if (repeatedChecks < 2) return 0;
        return Math.min(2.5, sum + 0.35 * (repeatedChecks - 1));
    }
}
