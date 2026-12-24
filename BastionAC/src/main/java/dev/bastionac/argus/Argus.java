package dev.bastionac.argus;

import dev.bastionac.BastionAC;
import dev.bastionac.config.ACConfig;
import dev.bastionac.core.AcJournal;
import dev.bastionac.core.BanManager;
import dev.bastionac.core.Lang;
import dev.bastionac.telemetry.Telemetry;
import dev.bastionac.telemetry.TelemetryFormat;
import dev.bastionac.telemetry.TelemetryIO;
import dev.bastionac.util.SafeFiles;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Argus — the analytical investigation beside the checks.
 *
 * <p>The checks act in the moment, packet by packet, and the EDR chain ties
 * their flags together. Argus does neither. A signal — an EDR chain, a staff
 * alert, an X-ray probe, a loop of server put-backs, an admin's request, or
 * its own background scan of a finished session — opens a <em>case</em>.
 * The case collects for a while, then the Argus thread reads the player's
 * telemetry for the window around it, measures thirty-odd features of
 * movement, timing, aim and digging, compares them with what this server's
 * own honest players do, and returns a calibrated score with the reasons.
 * The first word comes within minutes; the final one by the deadline, or at
 * once when it cannot change any more (guilty, or the player has left).
 *
 * <p>What happens then depends on the mode: SHADOW (only the case), ASSIST
 * (staff are told, one click to act) or AUTO (a confident verdict bans by
 * itself — "бан Аргуса"). The owner's labels on cases ("cheater" / "not a
 * cheater") retrain the weights and keep cheaters out of the norms.
 *
 * <p>Threads: signals may come from anywhere and land in an inbox; cases
 * change only on the server thread; the analysis itself runs on the Argus
 * thread and posts its result back.
 */
public final class Argus {

    private static volatile boolean ready;
    private static final ConcurrentLinkedQueue<Signal> INBOX = new ConcurrentLinkedQueue<>();
    private static CaseStore store;
    private static volatile Baselines baselines = new Baselines();
    private static volatile Calibration calibration = new Calibration();
    private static ArgusWorker worker;
    private static Path dir;
    private static Path reportsDir;
    private static volatile boolean dirtyModel;
    private static volatile long lastAnalysisMs;
    private static volatile long lastDurationMs;
    /** The latest run of each case, for the live menu (3.2). */
    private static final java.util.Map<String, ArgusProgress> PROGRESS = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile int analysesDone;
    private static volatile int scansDone;
    /** Players the owner has called cheaters — kept out of every norm. */
    private static final Set<String> CHEATERS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private Argus() {}

    // ---------------------------------------------------------------- lifecycle

    public static void init(Path configDir, Path gameDir) {
        try {
            dir = configDir.resolve("argus");
            reportsDir = gameDir.resolve("logs").resolve("bastionac").resolve("argus");
            Files.createDirectories(dir);
            Files.createDirectories(reportsDir);
            store = new CaseStore(dir.resolve("cases.json"));
            store.load();
            baselines = Baselines.load(dir.resolve("baselines.json"));
            calibration = Calibration.load(dir.resolve("model.json"));
            for (CaseFile c : store.all()) if (c.label == CaseFile.Label.CHEATER) CHEATERS.add(c.uuid);
            worker = new ArgusWorker();
            Telemetry.setPinnedSupplier(Argus::pinnedFiles);
            ready = true;
            BastionAC.LOGGER.info("Argus ready: {} cases, norms from {} sessions, {} labelled cases, mode {}",
                    store.all().size(), baselines.sessions(), calibration.cheaters + calibration.clean, mode());
            if (baselines.sessions() == 0 && BastionAC.config().argus.analyzeEverySession) seedBaselines();
            // A new prior shipped (or a pre-3.3 model): refit the owner's labels on top of it.
            if (!calibration.onCurrentPrior()) refit();
        } catch (Exception e) {
            BastionAC.LOGGER.error("Argus failed to start; the checks run without it", e);
            ready = false;
        }
    }

    public static void shutdown() {
        if (!ready) return;
        ready = false;
        if (worker != null) worker.shutdown();
        saveAll();
    }

    public static boolean enabled() {
        return ready && BastionAC.config().argus.enabled;
    }

    public static String mode() {
        return BastionAC.config().argus.mode;
    }

    public static void setMode(String m) {
        ACConfig.ArgusCfg c = BastionAC.config().argus;
        c.mode = m.toUpperCase(Locale.ROOT);
        BastionAC.saveConfig();
    }

    // ---------------------------------------------------------------- signals

    public static void signal(ServerPlayerEntity p, Signal.Kind kind, String detail) {
        if (p == null) return;
        signal(p.getUuid(), p.getGameProfile().name(), kind, detail);
    }

    /** Any thread. Never blocks, never throws. */
    public static void signal(UUID uuid, String name, Signal.Kind kind, String detail) {
        if (!ready || uuid == null) return;
        INBOX.add(new Signal(System.currentTimeMillis(), uuid, name, kind, detail));
    }

    // ---------------------------------------------------------------- server tick

    public static void tick(MinecraftServer srv, long tick) {
        if (!ready) return;
        WorldSampler.tick();
        if (tick % 10 == 0) {
            // The live menu: queue positions, then every open case card and list.
            if (worker != null) worker.updateAhead();
            dev.bastionac.gui.ArgusMenu.tickLive();
        }
        if (tick % 20 != 0) return;
        if (advance(srv)) store.save();
        if (tick % (20 * 600) == 0) {
            ACConfig.ArgusCfg cfg = BastionAC.config().argus;
            long now = System.currentTimeMillis();
            int pruned = store.prune(now, cfg.caseRetentionDays);
            if (pruned > 0) store.save();
            PROGRESS.entrySet().removeIf(e -> {
                ArgusProgress.View v = e.getValue().view();
                return v.done() && now - v.finishedAt() > 3_600_000L;
            });
            if (dirtyModel) saveAll();
        }
    }

    /** Takes in the signals and moves every open case on. Server thread. Returns whether anything changed. */
    private static boolean advance(MinecraftServer srv) {
        ACConfig.ArgusCfg cfg = BastionAC.config().argus;
        long now = System.currentTimeMillis();
        Signal s;
        boolean changed = false;
        while ((s = INBOX.poll()) != null) {
            if (!cfg.enabled) continue;
            intake(srv, s, now, cfg);
            changed = true;
        }
        if (!cfg.enabled) return changed;
        for (CaseFile c : store.all()) {
            if (!c.open() || c.inFlight) continue;
            boolean online = srv.getPlayerManager().getPlayer(UUID.fromString(c.uuid)) != null;
            boolean wasFinal = c.finalPass;
            switch (CaseLifecycle.next(c, now, online, cfg)) {
                case ANALYZE -> {
                    queue(srv, c, cfg);
                    changed = true;
                }
                case CLOSE -> {
                    c.status = CaseFile.Status.CLOSED;
                    c.closedAt = now;
                    if (c.awaitsDecision()) c.closeNote = Lang.t("мало данных при алертах — нужен взгляд персонала");
                    changed = true;
                }
                case NONE -> changed |= wasFinal != c.finalPass;
            }
        }
        return changed;
    }

    private static void intake(MinecraftServer srv, Signal s, long now, ACConfig.ArgusCfg cfg) {
        CaseFile c = store.openFor(s.uuid().toString());
        CaseFile previous = null;
        if (CaseLifecycle.newEpisode(c, now)) {
            // Hours after the case went quiet: a new episode gets its own case
            // and its own window (3.1.2). The old one closes with its verdict.
            previous = c;
            c = null;
        }
        if (c == null && s.kind() == Signal.Kind.SESSION_SCAN
                && CaseLifecycle.recentlyDecided(store.ofPlayer(s.uuid().toString()), now)) {
            return;   // the session staff just judged; not a new episode
        }
        boolean fresh = c == null;
        if (fresh) {
            c = store.create(s.uuid().toString(), s.name(), now);
            c.dueAt = now + cfg.collectMinutes * 60_000L;
            c.deadlineAt = now + cfg.deadlineMinutes * 60_000L;
            if (previous != null) {
                c.previousCaseId = previous.id;
                CaseLifecycle.closeAsEpisode(previous, c.id, now);
            }
        } else if (c.status == CaseFile.Status.ANALYZED && c.closedAt == 0 && now > c.deadlineAt) {
            // A new episode long after the old one was decided: give it its own hour.
            c.deadlineAt = now + cfg.deadlineMinutes * 60_000L;
            c.finalPass = false;
        }
        c.addSignal(s);
        if (s.kind() == Signal.Kind.MANUAL) {
            // A staff request may name the span to read (an offline player's
            // last session, the session behind an old alert); without one the
            // case reads around now, as before.
            SessionLocator.Window w = PENDING_WINDOWS.remove(s.uuid().toString());
            c.windowFrom = w == null ? 0 : w.from();
            c.windowTo = w == null ? 0 : w.to();
            c.windowNote = w == null ? null : w.note();
        } else if (c.windowTo > 0) {
            // Live play again: the case reads the present.
            c.windowFrom = 0;
            c.windowTo = 0;
            c.windowNote = null;
        }
        if (s.kind() == Signal.Kind.CHAIN_BURNED || s.kind() == Signal.Kind.CORRECTION_LOOP) {
            c.dueAt = Math.min(c.dueAt, now + 30_000L);
        }
        if (dev.bastionac.core.Proactive.enabled() && s.kind().fromChecks()) {
            // Proactive mode: the checks no longer act on their own, so the
            // alert is read within seconds, not after two minutes of collecting.
            c.dueAt = Math.min(c.dueAt, now + BastionAC.config().proactive.firstLookSeconds * 1000L);
        }
        if (!fresh && c.status == CaseFile.Status.ANALYZED
                && (s.kind() == Signal.Kind.CHAIN_BURNED || s.kind() == Signal.Kind.AC_KICK
                || distinctAlertChecks(c) >= 3)
                && now - c.lastAnalyzedAt >= 5_000L) {
            CaseLifecycle.requestNow(c, now);
        }
        if (s.kind() == Signal.Kind.MANUAL || s.kind() == Signal.Kind.SESSION_SCAN) {
            // Asked for now: an already decided case is read again at once, not
            // in a quarter of an hour — and one being read right now is read
            // again the moment it returns, never a second time beside it.
            CaseLifecycle.requestNow(c, now);
        }
        if (fresh) {
            AcJournal.write("argus-case", s.name(), s.uuid().toString(), s.kind().name().toLowerCase(Locale.ROOT), 0,
                    Lang.t("дело #") + c.id + ": " + s.kind().label() + (s.detail() == null ? "" : " — " + s.detail())
                            + (previous == null ? "" : Lang.t(" (прошлое дело #") + previous.id + ": "
                            + previous.verdict.label() + Lang.t(", закрыто)")), null);
        }
        Telemetry.acAction(s.uuid(), TelemetryFormat.ACT_SIGNAL, Lang.t("Аргус #") + c.id + ": " + s.kind().label()
                + (s.detail() == null ? "" : " — " + s.detail()));
    }

    /** Hands a case to the Argus thread; the result comes back on the server thread. */
    private static void queue(MinecraftServer srv, CaseFile c, ACConfig.ArgusCfg cfg) {
        int gen = CaseLifecycle.begin(c);
        if (gen < 0) return;   // already on the Argus thread; folded into a re-run
        UUID uuid = UUID.fromString(c.uuid);
        Telemetry.flushNow(uuid);
        Analysis.Input in = new Analysis.Input();
        in.uuid = c.uuid;
        in.name = c.name;
        long now = System.currentTimeMillis();
        long[] win = analysisWindow(c, now, cfg, dev.bastionac.core.Proactive.enabled(),
                BastionAC.config().proactive.windowMinutes);
        in.from = win[0];
        in.to = win[1];
        in.worldSample = srv.getPlayerManager().getPlayer(uuid) != null
                && (c.count(Signal.Kind.XRAY_PROBE) > 0 || c.count(Signal.Kind.MANUAL) > 0
                || c.count(Signal.Kind.CHAIN_BURNED) > 0 || c.count(Signal.Kind.SESSION_SCAN) > 0);
        in.signalEvidence = signalEvidence(c);
        String id = c.id;
        ArgusProgress progress = new ArgusProgress(id, gen, now);
        PROGRESS.put(id, progress);
        in.progress = progress;
        int priority = c.analyses == 0 ? ArgusWorker.PRIO_CASE : ArgusWorker.PRIO_RECHECK;
        worker.submit(priority, Lang.t("дело #") + id + " (" + c.name + ")", progress, () -> {
            MinecraftServer s = BastionAC.server();
            if (s != null) s.execute(() -> {
                CaseFile live = store.byId(id);
                if (live != null) CaseLifecycle.started(live, gen);
            });
            long t0 = System.currentTimeMillis();
            Analysis.Output out;
            try {
                out = Analysis.run(in, baselines, calibration);
            } catch (Throwable t) {
                // Analysis.run catches its own failures; this is the last line so
                // the case is never left marked as being analysed forever.
                out = new Analysis.Output();
                out.error = t.toString();
                out.result = Scorer.score(new dev.bastionac.argus.features.FeatureSet(), baselines, in.uuid,
                        calibration, in.signalEvidence);
            }
            progress.stage(ArgusProgress.Stage.DONE);
            lastDurationMs = System.currentTimeMillis() - t0;
            lastAnalysisMs = System.currentTimeMillis();
            analysesDone++;
            Analysis.Output result = out;
            if (s != null) s.execute(() -> applyResult(id, gen, result));
        });
    }

    /** Selects telemetry [from, to] for an Argus analysis without losing final-pass or X-ray evidence. */
    static long[] analysisWindow(CaseFile c, long now, ACConfig.ArgusCfg cfg,
                                 boolean proactiveEnabled, int proactiveWindowMinutes) {
        if (c.windowTo > 0) {
            return new long[]{c.windowFrom, c.windowTo};
        }
        long fullFrom = CaseLifecycle.readFrom(c, now, cfg.windowMinutes * 60_000L);
        if (proactiveEnabled && c.count(Signal.Kind.MANUAL) == 0
                && !c.finalPass && c.count(Signal.Kind.XRAY_PROBE) == 0) {
            long proFrom = now - proactiveWindowMinutes * 60_000L;
            if (c.lastSignalAt > 0 && c.lastSignalAt < proFrom + 60_000L) {
                proFrom = Math.max(fullFrom, c.lastSignalAt - 60_000L);
            }
            return new long[]{proFrom, now};
        }
        return new long[]{fullFrom, now};
    }

    private static final Signal.Kind[] SIGNAL_KINDS = Signal.Kind.values();

    /** Numerical evidence only. A summary involving cadence cannot establish
     * that the other checks would have generated a summary on their own.
     * Keep the underlying alerts; never infer discarded check keys from a count. */
    private static int independentCount(CaseFile c, Signal.Kind kind) {
        int lifetime = c.count(kind);
        if (lifetime <= 0) return 0;
        boolean kick = kind == Signal.Kind.AC_KICK;
        if (!kick && kind != Signal.Kind.PROBE_BURST && kind != Signal.Kind.CHAIN_WATCH
                && kind != Signal.Kind.CHAIN_BURNED) return lifetime;
        if (c.signals == null) return 0;
        int retained = 0;
        for (int i = Math.max(0, c.signals.size() - 60); i < c.signals.size(); i++) {
            var e = c.signals.get(i);
            if (e == null || !kind.name().equals(e.kind) || e.detail == null) continue;
            if (kick ? independentKick(e.detail) : independentSummary(e.detail)) retained++;
        }
        return Math.min(lifetime, retained);
    }

    // These fields are compact check keys, not the translated alert description.
    // The limit covers all check keys in a single summary, even for old case files.
    private static boolean independentSummary(String detail) {
        if (detail.isEmpty() || detail.length() > 1024) return false;
        int start = 0;
        for (int i = 0; i <= detail.length(); i++) {
            if (i < detail.length() && detail.charAt(i) != '+') continue;
            int end = i;
            while (start < end && detail.charAt(start) <= ' ') start++;
            while (end > start && detail.charAt(end - 1) <= ' ') end--;
            if (start == end || cadenceKey(detail, start, end)) return false;
            start = i + 1;
        }
        return true;
    }

    private static final dev.bastionac.core.CheckType[] CHECK_TYPES = dev.bastionac.core.CheckType.values();

    static boolean independentKick(String key) {
        if (key == null || cadenceAlert(key)) return false;
        for (var check : CHECK_TYPES) if (check.key.equalsIgnoreCase(key)) return true;
        return false;
    }

    /** What the signals are worth before the telemetry says anything (per kind, separating distinct alert checks). */
    static double signalEvidence(CaseFile c) {
        if (c == null) return 0;
        double sum = 0;
        boolean hasChain = false;
        for (Signal.Kind k : SIGNAL_KINDS) {
            if (k == Signal.Kind.ALERT) continue;
            int n = independentCount(c, k);
            if (n <= 0 || k.prior <= 0) continue;
            if (k == Signal.Kind.CHAIN_WATCH || k == Signal.Kind.CHAIN_BURNED) hasChain = true;
            sum += k.prior * Math.min(3.0, 1 + Math.log(n));
        }
        int totalAlerts = c.count(Signal.Kind.ALERT);
        if (totalAlerts > 0) {
            String[] keys = null;
            int[] counts = null;
            int distinct = 0;
            int keyedAlerts = 0;
            int cadenceAlerts = 0;
            if (c.signals != null) {
                for (int i = Math.max(0, c.signals.size() - 60); i < c.signals.size(); i++) {
                    var e = c.signals.get(i);
                    if (e == null || !Signal.Kind.ALERT.name().equals(e.kind)) continue;
                    String detail = e.detail;
                    if (detail == null) continue;
                    int limit = Math.min(64, detail.length()), start = 0;
                    while (start < limit && detail.charAt(start) <= ' ') start++;
                    int end = start;
                    while (end < limit && detail.charAt(end) > ' ' && detail.charAt(end) != ':') end++;
                    if (start == end || end == limit && detail.length() > limit) continue;
                    // The same cadence has its own bounded channel in the scorer.
                    if (cadenceKey(detail, start, end)) {
                        cadenceAlerts++;
                        continue;
                    }
                    // Published headers use lower-case keys. Match a repeated header
                    // in place; preserve first-seen order for the floating-point sum.
                    int j = 0;
                    while (j < distinct && (keys[j].length() != end - start || !detail.startsWith(keys[j], start))) j++;
                    if (j == distinct) {
                        String key = detail.substring(start, end).toLowerCase(Locale.ROOT);
                        if (cadenceAlert(key)) {
                            cadenceAlerts++;
                            continue;
                        }
                        if (keys == null) {
                            keys = new String[6];
                            counts = new int[6];
                        }
                        j = 0;
                        while (j < distinct && !keys[j].equals(key)) j++;
                        if (j == distinct) {
                            keys[distinct++] = key;
                            // Even the smaller chain bonus saturates the existing
                            // ceiling at six keys: 6 * 0.25 + 4 * 0.30 > 2.5.
                            if (distinct == keys.length) return 2.5;
                        }
                    }
                    counts[j]++;
                    keyedAlerts++;
                }
            }
            // CaseFile keeps only the latest 60 details. Once a cadence burst has
            // displaced entries, the lifetime count cannot identify another check.
            if (cadenceAlerts > 0 || c.signals != null && c.signals.size() >= 60) totalAlerts = keyedAlerts;
            if (totalAlerts <= 0) return Math.min(2.5, sum);
            if (distinct == 0) {
                sum += Signal.Kind.ALERT.prior * Math.min(3.0, 1 + Math.log(totalAlerts));
            } else {
                for (int j = 0; j < distinct; j++) {
                    sum += Signal.Kind.ALERT.prior * Math.min(2.5, 1 + Math.log(counts[j]));
                }
                int unkeyed = totalAlerts - keyedAlerts;
                if (unkeyed > 0) {
                    sum += Signal.Kind.ALERT.prior * Math.min(1.5, Math.log(1 + unkeyed));
                }
                int extra = hasChain ? Math.max(0, distinct - 2) : Math.max(0, distinct - 1);
                sum += Math.min(1.2, 0.30 * extra);
            }
        }
        return Math.min(2.5, sum);
    }

    static boolean cadenceAlert(String key) {
        return key != null && cadenceKey(key, 0, key.length());
    }

    private static boolean cadenceKey(String text, int start, int end) {
        return switch (end - start) {
            case 3 -> text.regionMatches(true, start, "cps", 0, 3);
            case 9 -> text.regionMatches(true, start, "autoclick", 0, 9);
            default -> false;
        };
    }

    // ---------------------------------------------------------------- results

    private static void applyResult(String id, int gen, Analysis.Output out) {
        CaseFile c = store.byId(id);
        if (c == null) return;
        CaseLifecycle.Outcome outcome = CaseLifecycle.arrive(c, gen);
        if (outcome == CaseLifecycle.Outcome.STALE) return;
        ACConfig.ArgusCfg cfg = BastionAC.config().argus;
        Scorer.Result r = out.result;
        CaseFile.Verdict before = c.verdict;
        long now = System.currentTimeMillis();
        c.analyses++;
        c.lastAnalyzedAt = now;
        c.score = r.score();
        c.evidence = r.evidence();
        c.signalEvidence = r.signalEvidence();
        c.dataMinutes = out.minutes;
        c.worldSampled = out.sampled;
        c.lastError = out.error;
        c.sessionFiles = new ArrayList<>(out.files);
        c.reducedObservation = !out.reducedFiles.isEmpty();
        c.categories.clear();
        r.categories().forEach((k, v) -> c.categories.put(k.label(), v));
        c.evidenceByKey = r.evidenceByKey();
        c.features.clear();
        for (Scorer.Row row : r.rows()) {
            CaseFile.FeatureRow f = new CaseFile.FeatureRow();
            f.key = row.spec().key();
            f.value = row.value();
            f.support = row.support();
            f.ref = row.ref();
            f.scale = row.scale();
            f.z = row.z();
            f.evidence = row.evidence();
            f.source = row.source();
            dev.bastionac.argus.features.FeatureSet.Acc acc = out.features.raw().get(row.spec().key());
            if (acc != null && acc.moments.n > 0) {
                f.moments = CaseFile.sampleMoments(acc.moments.a, acc.moments.n);
                f.momentCount = acc.momentTotal;
            }
            c.features.add(f);
        }
        c.findings = Report.findings(r, out);
        c.verdict = verdictOf(r, c, cfg);
        writeReport(c, out, r);
        AcJournal.write("argus-verdict", c.name, c.uuid, "argus", 0, String.format(Locale.ROOT,
                Lang.t("дело #%s: %s, оценка %.3f — %s"), c.id, c.verdict.label(), c.score,
                c.findings.isEmpty() ? "" : c.findings.get(0)), null);
        tellWaitingStaff(c);
        if (outcome == CaseLifecycle.Outcome.RECORD_ONLY) {
            // Staff decided while this analysis ran. Their word stands: the
            // numbers are kept (a labelled case is what the model learns from),
            // the case stays closed and nobody is alerted again.
            store.save();
            if (c.label == CaseFile.Label.CHEATER || c.label == CaseFile.Label.CLEAN) refit();
            return;
        }
        MinecraftServer srv = BastionAC.server();
        boolean online = srv != null && srv.getPlayerManager().getPlayer(UUID.fromString(c.uuid)) != null;
        CaseLifecycle.settle(c, online, now, solidGround(r, c, cfg));
        act(c, r, before, cfg);
        proactiveVerdict(c, r, cfg);
        tellAlertsCleared(c, cfg);
        store.save();
    }

    /**
     * A case the alerts opened and whose final word is "clean" or "too little
     * data": staff hear it once (3.3.2). Before, only a suspicious or guilty
     * verdict said anything — an alert Argus looked at and cleared looked
     * exactly like one it never looked at.
     */
    private static void tellAlertsCleared(CaseFile c, ACConfig.ArgusCfg cfg) {
        if (!cfg.notifyClearedAlertCases || c.clearedNotified || !c.finalPass || "SHADOW".equals(mode())) return;
        if (c.verdict != CaseFile.Verdict.CLEAN && c.verdict != CaseFile.Verdict.INSUFFICIENT) return;
        String checks = alertChecks(c);
        if (checks.isEmpty()) return;
        c.clearedNotified = true;
        String outcome = c.verdict == CaseFile.Verdict.CLEAN
                ? Lang.t("&aчисто &7— алерты (") + checks + Lang.t(") телеметрией не подтвердились")
                : Lang.t("&7мало данных для вывода при алертах (") + checks + Lang.t(") &e— посмотри сам");
        dev.bastionac.core.Alerts.sendArgusNote(c.name, c.id, outcome);
    }

    /** "fly ×3, highjump" — the checks whose alerts fed this case. */
    static String alertChecks(CaseFile c) {
        java.util.Map<String, Integer> n = new java.util.LinkedHashMap<>();
        for (CaseFile.SignalEntry e : c.signals) {
            if (!Signal.Kind.ALERT.name().equals(e.kind) || e.detail == null) continue;
            int sp = e.detail.indexOf(' ');
            n.merge(sp > 0 ? e.detail.substring(0, sp) : e.detail, 1, Integer::sum);
        }
        List<String> parts = new ArrayList<>();
        n.forEach((k, v) -> parts.add(v > 1 ? k + " ×" + v : k));
        return String.join(", ", parts);
    }

    /** Whoever pressed "investigate" hears the outcome, clean or not — "итог придёт сюда". */
    private static void tellWaitingStaff(CaseFile c) {
        if (c.waitingStaff == null || c.waitingStaff.isEmpty()) return;
        MinecraftServer srv = BastionAC.server();
        if (srv != null) {
            String line = String.format(Locale.ROOT, Lang.t("&5[Аргус] &7Дело &f#%s &7(&f%s&7): %s%s &8(%.0f%%)%s"),
                    c.id, c.name, c.verdict.colour, c.verdict.label(), c.score * 100,
                    c.findings.isEmpty() ? "" : " &7— " + c.findings.get(0));
            for (String who : c.waitingStaff) {
                ServerPlayerEntity staff = srv.getPlayerManager().getPlayer(who);
                if (staff != null) staff.sendMessage(dev.bastionac.core.TextFmt.literal(line), false);
            }
        }
        c.waitingStaff.clear();
    }

    static CaseFile.Verdict verdictOf(Scorer.Result r, ACConfig.ArgusCfg cfg) {
        return verdictOf(r, null, cfg);
    }

    static CaseFile.Verdict verdictOf(Scorer.Result r, CaseFile c, ACConfig.ArgusCfg cfg) {
        if (!r.enoughData() && r.signalEvidence() < 1.0) return CaseFile.Verdict.INSUFFICIENT;
        boolean multi = c != null && r.strong() >= 1 && multiAlertGround(r, c, cfg);
        if (r.score() >= cfg.guiltyScore && (r.strong() >= 2 || r.hardHit() || multi)) return CaseFile.Verdict.GUILTY;
        if (r.score() >= cfg.suspectScore && !onlyWeakPingGapSuspect(r) && !onlyWeakGcdSuspect(r)) return CaseFile.Verdict.SUSPECT;
        return r.enoughData() ? CaseFile.Verdict.CLEAN : CaseFile.Verdict.INSUFFICIENT;
    }

    /** The mode's consequence of a verdict. */
    private static void act(CaseFile c, Scorer.Result r, CaseFile.Verdict before, ACConfig.ArgusCfg cfg) {
        if (c.label == CaseFile.Label.CLEAN) return;   // the owner already cleared this one
        boolean worse = c.verdict.ordinal() > before.ordinal();
        if (c.verdict != CaseFile.Verdict.SUSPECT && c.verdict != CaseFile.Verdict.GUILTY) return;
        String m = mode();
        if ("AUTO".equals(m) && c.verdict == CaseFile.Verdict.GUILTY && c.action != CaseFile.Action.BANNED
                && autoBanAllowed(c, r, cfg)) {
            ban(c.id, Lang.t("Аргус (авто)"));
            return;
        }
        if (!"SHADOW".equals(m) && (worse || c.action == CaseFile.Action.NONE)) {
            c.action = CaseFile.Action.NOTIFIED;
            c.actionAt = System.currentTimeMillis();
            dev.bastionac.core.Alerts.sendArgus(c.name, UUID.fromString(c.uuid), c.id,
                    c.verdict.label() + dev.bastionac.core.ClientVersion.observation(c.reducedObservation),
                    c.verdict == CaseFile.Verdict.GUILTY, c.score, c.findings);
        }
    }

    /**
     * A verdict that may stand without more data: a physically impossible fact,
     * high-confidence multi-alert convergence, or at least {@code autoBanMinMinutes}
     * of telemetry behind it.
     */
    static boolean solidGround(Scorer.Result r, CaseFile c, ACConfig.ArgusCfg cfg) {
        return r.hardHit() || c.dataMinutes >= cfg.autoBanMinMinutes || multiAlertGround(r, c, cfg);
    }

    /** Distinct alert-level check keys behind this case (individual alerts + EDR chain summaries). */
    static int distinctAlertChecks(CaseFile c) {
        if (c == null || c.signals == null) return 0;
        Set<String> checks = new HashSet<>();
        for (CaseFile.SignalEntry e : c.signals) {
            if (e == null || e.detail == null || e.detail.isBlank()) continue;
            if (Signal.Kind.ALERT.name().equals(e.kind)) {
                int sp = e.detail.indexOf(' ');
                String key = (sp > 0 ? e.detail.substring(0, sp) : e.detail).trim().toLowerCase(Locale.ROOT);
                if (!key.isEmpty()) checks.add(key);
            } else if (Signal.Kind.CHAIN_WATCH.name().equals(e.kind)
                    || Signal.Kind.CHAIN_BURNED.name().equals(e.kind)) {
                for (String part : e.detail.split("\\+")) {
                    String key = part.trim().toLowerCase(Locale.ROOT);
                    if (!key.isEmpty()) checks.add(key);
                }
            }
        }
        return checks.size();
    }

    /**
     * High-confidence multi-module convergence: when Argus scores >= 0.99 alongside
     * >= 3 distinct alert checks (or an EDR chain escalation), waiting several minutes
     * for more telemetry is unnecessary — treat it identically to a hard hit.
     */
    static boolean multiAlertGround(Scorer.Result r, CaseFile c, ACConfig.ArgusCfg cfg) {
        if (r == null || c == null || cfg == null) return false;
        if (r.score() < cfg.multiAlertFastBanScore) return false;
        return distinctAlertChecks(c) >= cfg.multiAlertFastBanDistinct
                || c.count(Signal.Kind.CHAIN_WATCH) > 0
                || c.count(Signal.Kind.CHAIN_BURNED) > 0;
    }

    private static boolean autoBanAllowed(CaseFile c, Scorer.Result r, ACConfig.ArgusCfg cfg) {
        return autoBanAllowed(c, r, cfg, cfg.autoBanMinMinutes);
    }

    static boolean onlyWeakGcdSuspect(Scorer.Result r) {
        if (r == null || r.hardHit() || r.rows().isEmpty()) return false;
        boolean hasGcd = false;
        for (Scorer.Row row : r.rows()) {
            if (row.evidence() <= 0.3) continue;
            if ("cmb.gcd_off".equals(row.spec().key())) {
                hasGcd = true;
            } else {
                return false;
            }
        }
        return hasGcd;
    }

    /**
     * An isolated keep-alive ping gap without any check signals or other feature
     * evidence is usually a transient ISP/route jitter spike, not a ping spoof.
     */
    static boolean onlyWeakPingGapSuspect(Scorer.Result r) {
        if (r == null || r.hardHit() || r.signalEvidence() >= 0.2 || r.rows().isEmpty()) return false;
        boolean hasPingGap = false;
        for (Scorer.Row row : r.rows()) {
            if (row.evidence() <= 0.3) continue;
            if ("pkt.ping_gap".equals(row.spec().key())) {
                if (row.support() >= 12 && row.evidence() >= 2.8) return false;
                hasPingGap = true;
            } else {
                return false;
            }
        }
        return hasPingGap;
    }

    private static boolean autoBanAllowed(CaseFile c, Scorer.Result r, ACConfig.ArgusCfg cfg, double minMinutes) {
        if (r.score() < cfg.autoBanScore || onlyWeakGcdSuspect(r) || onlyWeakPingGapSuspect(r)) return false;
        boolean highWatch = false;
        try {
            highWatch = dev.bastionac.core.Proactive.isHighWatch(UUID.fromString(c.uuid), System.currentTimeMillis());
        } catch (IllegalArgumentException ignored) {
        }
        boolean fastGround = r.hardHit() || multiAlertGround(r, c, cfg) || highWatch;
        // With a short initial collection the first verdict can rest on very
        // little; wait for minMinutes unless a fact is impossible, multiple
        // independent checks already fired with extreme score, or the player is under HighWatch.
        if (!(fastGround || c.dataMinutes >= minMinutes)) return false;
        if (r.score() <= calibration.maxCleanScore + 0.01) return false;
        if (baselines.sessions() < cfg.minBaselineSessions && !r.hardHit()) return false;
        MinecraftServer srv = BastionAC.server();
        return srv != null && !BanManager.isExemptOperator(srv, UUID.fromString(c.uuid), c.name);
    }

    /**
     * Proactive mode (3.5 beta): the verdict is the sanction. From
     * enforceScore every check bites for this player; a guilty verdict with
     * the auto-ban evidence bans after only banMinMinutes of telemetry.
     */
    private static void proactiveVerdict(CaseFile c, Scorer.Result r, ACConfig.ArgusCfg cfg) {
        if (!dev.bastionac.core.Proactive.enabled() || c.label == CaseFile.Label.CLEAN) return;
        ACConfig.ProactiveCfg p = BastionAC.config().proactive;
        UUID uuid = UUID.fromString(c.uuid);
        long now = System.currentTimeMillis();
        if (c.verdict == CaseFile.Verdict.GUILTY && c.action != CaseFile.Action.BANNED
                && autoBanAllowed(c, r, cfg, p.banMinMinutes)) {
            ban(c.id, Lang.t("Аргус (проактивный)"));
            return;
        }
        if (r.score() >= p.enforceScore && !onlyWeakGcdSuspect(r) && !onlyWeakPingGapSuspect(r)
                && dev.bastionac.core.Proactive.enforce(uuid, p.enforceMinutes, now)) {
            AcJournal.write("argus-enforce", c.name, c.uuid, "argus", 0, String.format(Locale.ROOT,
                    Lang.t("дело #%s: оценка %.3f — откаты и отмены включены на %d мин"), c.id, r.score(), p.enforceMinutes), null);
            if (!"SHADOW".equals(mode())) {
                dev.bastionac.core.Alerts.sendArgusNote(c.name, c.id, String.format(Locale.ROOT,
                        Lang.t("&cсанкции проверок включены &7на %d мин &8(оценка %.0f%%)"), p.enforceMinutes, r.score() * 100));
            }
        }
    }

    private static void writeReport(CaseFile c, Analysis.Output out, Scorer.Result r) {
        if (reportsDir == null) return;
        try {
            Path day = reportsDir.resolve(LocalDate.now().toString());
            Files.createDirectories(day);
            Path file = day.resolve("case-" + c.id + "-" + c.name.replaceAll("[^A-Za-z0-9_]", "_") + ".txt");
            c.reportFile = reportsDir.getParent().getParent().getParent().relativize(file).toString();
            String text = Report.full(c, out, r, calibration, baselines);
            SafeFiles.writeAsync(file, () -> text, t -> BastionAC.LOGGER.warn("Argus: report not written: {}", t.toString()));
        } catch (Exception e) {
            BastionAC.LOGGER.warn("Argus: report not written: {}", e.toString());
        }
    }

    // ---------------------------------------------------------------- sessions → norms

    /** Disconnect: the case speeds up, and the finished session is scanned for the norms. */
    public static void onDisconnect(UUID uuid, String name, String sessionFile) {
        if (!ready) return;
        CaseFile c = store.openFor(uuid.toString());
        if (c != null && c.status == CaseFile.Status.COLLECTING) {
            c.playerLeft = true;
            c.dueAt = Math.min(c.dueAt, System.currentTimeMillis() + 30_000L);
        }
        if (sessionFile == null || !BastionAC.config().argus.analyzeEverySession) return;
        scan(uuid.toString(), name, TelemetryIO.fileOf(sessionFile));
    }

    private static void scan(String uuid, String name, Path file) {
        worker.submit(ArgusWorker.PRIO_SCAN, Lang.t("фоновый разбор ") + name, () -> {
            TelemetryIO.drain(10_000);
            Analysis.Input in = new Analysis.Input();
            in.uuid = uuid;
            in.name = name;
            in.file = file;
            Analysis.Output out = Analysis.run(in, baselines, calibration);
            scansDone++;
            if (out.minutes < 3 || out.error != null) return;
            Scorer.Result r = out.result;
            ACConfig.ArgusCfg cfg = BastionAC.config().argus;
            // A session full of flags is no picture of normal play, whatever its score.
            double flagsPerHour = out.flags / Math.max(0.05, out.minutes / 60.0);
            boolean clean = !CHEATERS.contains(uuid) && r.score() < cfg.suspectScore && flagsPerHour <= 40;
            if (clean) {
                baselines.addSession(uuid, Analysis.baselineValues(out.features));
                dirtyModel = true;
            } else if (r.score() >= cfg.suspectScore) {
                String top = Report.findings(r, out).get(0);
                signal(UUID.fromString(uuid), name, Signal.Kind.SESSION_SCAN,
                        String.format(Locale.ROOT, Lang.t("оценка %.2f: %s"), r.score(), top));
            }
        });
    }

    /** First start with telemetry already on disk: learn the norms from it in the background. */
    private static void seedBaselines() {
        List<Path> files = TelemetryIO.allFiles();
        int n = 0;
        for (Path f : files) {
            if (n++ >= 150) break;
            String fn = f.getFileName().toString();
            int i = fn.indexOf("__");
            if (i <= 0) continue;
            String uuid = fn.substring(0, i);
            String name = fn.substring(i + 2, fn.lastIndexOf("__"));
            scan(uuid, name, f);
        }
    }

    // ---------------------------------------------------------------- staff actions

    /** An admin asks for an investigation now. Returns the case id. */
    /** The outcome of a staff request: the case it opened, or why there is none; and what is being read. */
    public record Investigation(String caseId, String error, String note) {}

    /** Spans a staff request asked for, handed from {@link #investigate} to the intake of its signal. */
    private static final java.util.Map<String, SessionLocator.Window> PENDING_WINDOWS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Investigate a player whether or not they are online (3.3.2):
     * {@code atMs <= 0} — online: the last hour, as always; offline: their last
     * recorded session. {@code atMs > 0} — the session that was running at
     * that moment (an alert in the history). Before, every request read the
     * hour before now, so a player who had left had nothing to read.
     */
    public static Investigation investigate(UUID uuid, String name, String by, long atMs) {
        if (!ready) return new Investigation(null, Lang.t("Аргус не запущен"), null);
        MinecraftServer srv = BastionAC.server();
        boolean online = srv != null && srv.getPlayerManager().getPlayer(uuid) != null;
        if (online && atMs <= 0) {
            String id = manual(uuid, name, by);
            return new Investigation(id, id == null ? Lang.t("Аргус выключен в конфиге") : null, Lang.t("последний час, игрок в сети"));
        }
        Telemetry.flushNow(uuid);
        SessionLocator.Window w = SessionLocator.find(uuid.toString(), atMs);
        if (w == null) {
            return new Investigation(null, Lang.t("нет телеметрии ") + (atMs > 0 ? Lang.t("за это время") : Lang.t("этого игрока"))
                    + Lang.t(" (хранится ") + BastionAC.config().telemetry.retentionDays + Lang.t(" дн.)"), null);
        }
        if (online && w.to() >= System.currentTimeMillis() - SessionLocator.MARGIN_MS) {
            // The alert is from the session being played right now: the live case.
            String id = manual(uuid, name, by);
            return new Investigation(id, id == null ? Lang.t("Аргус выключен в конфиге") : null, Lang.t("текущая сессия"));
        }
        PENDING_WINDOWS.put(uuid.toString(), w);
        try {
            String id = manual(uuid, name, by, Lang.t("запросил ") + by + ": " + w.note());
            return new Investigation(id, id == null ? Lang.t("Аргус выключен в конфиге") : null, w.note());
        } finally {
            PENDING_WINDOWS.remove(uuid.toString());
        }
    }

    public static String manual(UUID uuid, String name, String by) {
        return manual(uuid, name, by, Lang.t("запросил ") + by);
    }

    private static String manual(UUID uuid, String name, String by, String detail) {
        if (!ready) return null;
        signal(uuid, name, Signal.Kind.MANUAL, detail);
        MinecraftServer srv = BastionAC.server();
        // Take the signal in and queue the case at once. (This used to call the
        // whole tick with tick=0, which also pruned and rewrote every file.)
        if (srv != null && advance(srv)) store.save();
        CaseFile c = store.openFor(uuid.toString());
        if (c == null) return null;
        if (by != null) {
            if (c.waitingStaff == null) c.waitingStaff = java.util.concurrent.ConcurrentHashMap.newKeySet();
            c.waitingStaff.add(by);
        }
        return c.id;
    }

    public static boolean isReady() {
        return ready;
    }

    /**
     * The owner's review of a case : it is read again over its whole span with the features
     * as they are now — a label on numbers from a feature since fixed would teach the model the bug —
     * and then labelled. A confirmed cheater is banned for {@code confirmedCheatBanDays}.
     */
    public static boolean review(String id, CaseFile.Label label, String by, String note) {
        CaseFile c = store == null ? null : store.byId(id);
        if (c == null || c.inFlight) return false;
        long end = c.closedAt > 0 ? c.closedAt : System.currentTimeMillis();
        c.windowFrom = c.openedAt - 10 * 60_000L;
        c.windowTo = Math.max(end, c.lastSignalAt) + 60_000L;
        c.analyses = 0;
        return label(id, label, by, note);
    }

    public static boolean label(String id, CaseFile.Label label, String by, String note) {
        CaseFile c = store == null ? null : store.byId(id);
        if (c == null) return false;
        boolean newCheater = label == CaseFile.Label.CHEATER && c.label != CaseFile.Label.CHEATER;
        c.label = label;
        c.labelBy = by;
        c.labelAt = System.currentTimeMillis();
        c.labelNote = note;
        if (label == CaseFile.Label.CHEATER) {
            CHEATERS.add(c.uuid);
            baselines.forget(c.uuid);
        } else if (label == CaseFile.Label.CLEAN) {
            dev.bastionac.core.Proactive.clear(UUID.fromString(c.uuid));
            boolean other = store.ofPlayer(c.uuid).stream().anyMatch(x -> x != c && x.label == CaseFile.Label.CHEATER);
            if (!other) CHEATERS.remove(c.uuid);
        }
        if (label == CaseFile.Label.CHEATER || label == CaseFile.Label.CLEAN) {
            // The owner's call is the verdict. Before, only "not a cheater"
            // closed the case: one marked "cheater" stayed open and Argus went
            // on re-reading, re-judging and re-alerting as if nobody had decided.
            CaseLifecycle.closeByStaff(c, c.labelAt);
            // Labelled before Argus ever read it: read it once anyway, for the
            // model only — a label without numbers teaches nothing.
            MinecraftServer srv = BastionAC.server();
            if (c.analyses == 0 && !c.inFlight && srv != null) queue(srv, c, BastionAC.config().argus);
        }
        AcJournal.write("argus-label", c.name, c.uuid, "argus", 0, Lang.t("дело #") + c.id + ": " + label.label() + " (" + by + ")", null);
        if (newCheater) BanManager.confirmedCheatBan(UUID.fromString(c.uuid), c.name, Lang.t("дело #") + c.id
                + (c.findings.isEmpty() ? "" : " — " + c.findings.get(0)));
        store.save();
        refit();
        return true;
    }

    /** Retrains the weights from every labelled case (Argus thread). */
    public static void refit() {
        if (!ready) return;
        List<Calibration.Sample> samples = new ArrayList<>();
        for (CaseFile c : store.all()) {
            if (c.analyses == 0) continue;
            if (c.label == CaseFile.Label.CHEATER) samples.add(new Calibration.Sample(c.evidenceByKey, c.signalEvidence, true));
            if (c.label == CaseFile.Label.CLEAN) samples.add(new Calibration.Sample(c.evidenceByKey, c.signalEvidence, false));
        }
        double suspect = BastionAC.config().argus.suspectScore;
        worker.submit(ArgusWorker.PRIO_LABELS, Lang.t("переобучение модели"), () -> {
            calibration.fit(samples, suspect);
            dirtyModel = true;
            MinecraftServer srv = BastionAC.server();
            if (srv != null) srv.execute(Argus::saveAll);
        });
    }

    /** The staff button (ASSIST) or the AUTO verdict: "бан Аргуса". */
    /** A fact no connection can produce carried this case: the longer ladder. */
    private static boolean heavyEvidence(CaseFile c) {
        if (c.features == null) return false;
        for (CaseFile.FeatureRow row : c.features) {
            var spec = dev.bastionac.argus.features.Features.ALL.get(row.key);
            if (spec != null && spec.hard() && row.evidence >= 2.5) return true;
        }
        return false;
    }

    /** Heavy ladder applies to physical impossibilities or high-confidence GUILTY verdicts. */
    static boolean isHeavyVerdict(CaseFile c, ACConfig.ArgusCfg cfg) {
        if (c == null) return false;
        if (heavyEvidence(c)) return true;
        return cfg != null && c.score >= cfg.confidentGuiltyHeavyScore;
    }

    /** Unequivocal GUILTY verdicts (>= extremeGuiltyScore) skip the shortest initial step. */
    static int minBanStepIndex(CaseFile c, ACConfig.ArgusCfg cfg) {
        if (c == null || cfg == null) return 0;
        return c.score >= cfg.extremeGuiltyScore ? Math.max(0, cfg.extremeGuiltyMinStepIndex) : 0;
    }

    public static boolean ban(String id, String by) {
        CaseFile c = store == null ? null : store.byId(id);
        if (c == null) return false;
        ACConfig.ArgusCfg cfg = BastionAC.config().argus;
        String reason = c.findings.isEmpty() ? c.verdict.label() : c.findings.get(0);
        BanManager.argusBan(UUID.fromString(c.uuid), c.name, c.id, reason, by,
                isHeavyVerdict(c, cfg), minBanStepIndex(c, cfg));
        c.action = CaseFile.Action.BANNED;
        c.actionBy = by;
        c.actionAt = System.currentTimeMillis();
        // A ban settles the case; the session scan that follows the kick must
        // not open it again (see CaseLifecycle.recentlyDecided).
        CaseLifecycle.closeByStaff(c, c.actionAt);
        store.save();
        return true;
    }

    public static boolean dismiss(String id, String by) {
        CaseFile c = store == null ? null : store.byId(id);
        if (c == null) return false;
        c.action = CaseFile.Action.DISMISSED;
        c.actionBy = by;
        c.actionAt = System.currentTimeMillis();
        CaseLifecycle.closeByStaff(c, c.actionAt);
        store.save();
        return true;
    }

    /**
     * Re-analyse now (staff button). On an open case this is "investigate now";
     * one already being analysed is re-read right after, not twice at once. A
     * closed case only gets fresh numbers — it is not reopened (the button used
     * to reopen it, which is how a case closed by staff came back to life).
     */
    public static boolean reanalyze(String id, String by) {
        CaseFile c = store == null ? null : store.byId(id);
        MinecraftServer srv = BastionAC.server();
        if (c == null || srv == null) return false;
        if (by != null) {
            if (c.waitingStaff == null) c.waitingStaff = java.util.concurrent.ConcurrentHashMap.newKeySet();
            c.waitingStaff.add(by);
        }
        if (c.inFlight) {
            c.rerunRequested = c.open();
            return true;
        }
        if (c.open()) CaseLifecycle.requestNow(c, System.currentTimeMillis());
        queue(srv, c, BastionAC.config().argus);
        store.save();
        return true;
    }

    // ---------------------------------------------------------------- queries

    public static List<CaseFile> cases() {
        return store == null ? List.of() : store.all();
    }

    public static CaseFile get(String id) {
        return store == null ? null : store.byId(id);
    }

    public static List<CaseFile> casesOf(UUID uuid) {
        return store == null ? List.of() : store.ofPlayer(uuid.toString());
    }

    public static Calibration calibration() {
        return calibration;
    }

    public static Baselines baselines() {
        return baselines;
    }

    /** Session files that must not be deleted yet: open cases and cases labelled "cheater". */
    public static Set<String> pinnedFiles() {
        Set<String> out = new HashSet<>();
        if (store == null) return out;
        for (CaseFile c : store.all()) {
            if (c.open() || c.label == CaseFile.Label.CHEATER) out.addAll(c.sessionFiles);
        }
        return out;
    }

    /** One status block for the panel and the command. */
    /** How far the latest analysis of a case has got (or how its last one went); null if none this session. */
    public static ArgusProgress.View progress(String caseId) {
        ArgusProgress p = caseId == null ? null : PROGRESS.get(caseId);
        return p == null ? null : p.view();
    }

    /** How long the latest analysis took (ms), for a rough "usually takes" in the menu. */
    public static long lastDurationMs() {
        return lastDurationMs;
    }

    /** What the Argus thread is doing right now (null = idle). */
    public static String currentJob() {
        return worker == null ? null : worker.current();
    }

    public static List<String> status() {
        List<String> out = new ArrayList<>();
        if (!ready) {
            out.add(Lang.t("&cАргус не запущен"));
            return out;
        }
        int open = 0, suspect = 0;
        for (CaseFile c : store.all()) {
            if (c.open()) open++;
            if (c.open() && (c.verdict == CaseFile.Verdict.SUSPECT || c.verdict == CaseFile.Verdict.GUILTY)) suspect++;
        }
        out.add(Lang.t("&7Режим: &f") + modeLabel(mode()));
        out.add(Lang.t("&7Открытых дел: &f") + open + Lang.t(" &8(подозрительных ") + suspect + ")");
        out.add(Lang.t("&7Нормы: &f") + baselines.sessions() + Lang.t(" &7сессий"));
        out.add(Lang.t("&7Модель: &f") + Calibration.Prior.get().version()
                + Lang.t(" &7+ меток владельца: &f") + calibration.cheaters + Lang.t(" &7читеров, &f") + calibration.clean + Lang.t(" &7чистых"));
        out.add(Lang.t("&7Разборов: &f") + analysesDone + Lang.t("&7, фоновых: &f") + scansDone
                + (lastAnalysisMs > 0 ? Lang.t(" &8(последний ") + lastDurationMs + Lang.t(" мс)") : ""));
        String cur = worker == null ? null : worker.current();
        out.add(Lang.t("&7Сейчас: &f") + (cur == null ? Lang.t("ожидание") : cur) + Lang.t(" &8(в очереди ") + (worker == null ? 0 : worker.pending()) + ")");
        out.add(Lang.t("&7Телеметрия: &f") + (TelemetryIO.totalBytes() / (1024 * 1024)) + Lang.t(" МБ &7в ") + TelemetryIO.fileCount() + Lang.t(" файлах"));
        return out;
    }

    public static String modeLabel(String m) {
        return switch (m) {
            case "SHADOW" -> Lang.t("тень (только дела)");
            case "AUTO" -> Lang.t("авто (сам банит)");
            default -> Lang.t("помощник (сообщает персоналу)");
        };
    }

    private static void saveAll() {
        if (dir == null) return;
        dirtyModel = false;
        String b = baselines.toJson();
        String m = calibration.toJson();
        SafeFiles.writeAsync(dir.resolve("baselines.json"), () -> b, t -> BastionAC.LOGGER.warn("Argus: norms not saved: {}", t.toString()));
        SafeFiles.writeAsync(dir.resolve("model.json"), () -> m, t -> BastionAC.LOGGER.warn("Argus: model not saved: {}", t.toString()));
        if (store != null) store.save();
    }
}
