package dev.bastionac.argus;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reproduces startup's prior-version migration on copies, without a server.
 * It deliberately fits the STORED evidence, just as Argus.refit does; new
 * feature extraction is a separate experiment and must not replace this gate.
 * Output is restricted to the local build directory.
 */
public final class OfflineCalibrationMigration {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Set<String> CONFIRMED_BANS = Set.of("O", "Q", "W");

    public record CaseScore(String id, String name, String label, int analyses,
                            double oldScore, double migratedScore) {}

    public record Result(String oldPriorVersion, String priorVersion, boolean refitted,
                         int clean, int cheaters, int ignoredUnanalyzed,
                         double maxCleanScore, int cleanAt060, int bansAt095,
                         int missedCheaters, boolean labelsPreserved,
                         boolean sourceCasesUnchanged, boolean sourceModelUnchanged,
                         List<CaseScore> scores) {
        public boolean migrationGatePassed() {
            return labelsPreserved && sourceCasesUnchanged && sourceModelUnchanged
                    && clean == 56 && cheaters == 4 && cleanAt060 == 0 && bansAt095 == 3;
        }
    }

    private OfflineCalibrationMigration() {}

    public static Calibration.Prior readPrior(Path path) throws Exception {
        JsonObject json = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject();
        String version = json.get("version").getAsString();
        double bias = json.get("bias").getAsDouble();
        if (!Double.isFinite(bias) || bias < Calibration.MIN_BIAS || bias > Calibration.MAX_BIAS) {
            throw new IllegalArgumentException("Prior bias outside runtime bounds");
        }
        Map<String, Double> weights = new LinkedHashMap<>();
        for (var entry : json.getAsJsonObject("weights").entrySet()) {
            double value = entry.getValue().getAsDouble();
            if (!Double.isFinite(value) || value < Calibration.MIN_WEIGHT || value > Calibration.MAX_WEIGHT) {
                throw new IllegalArgumentException("Prior weight outside runtime bounds: " + entry.getKey());
            }
            weights.put(entry.getKey(), value);
        }
        return new Calibration.Prior(version, bias, Map.copyOf(weights));
    }

    public static Result run(Path sourceCases, Path sourceModel, Calibration.Prior oldPrior,
                             Calibration.Prior candidate, Path output) throws Exception {
        Path work = Path.of("build/argus41").toAbsolutePath().normalize();
        Path target = output.toAbsolutePath().normalize();
        if (!target.startsWith(work) || target.equals(work)) {
            throw new IllegalArgumentException("Migration output must be a subdirectory of build/argus41");
        }
        Files.createDirectories(target);
        // Also reject links leading outside work after directory creation.
        if (!target.toRealPath().startsWith(work.toRealPath())) {
            throw new IllegalArgumentException("Migration output resolves outside build/argus41");
        }
        byte[] originalCases = Files.readAllBytes(sourceCases);
        byte[] originalModel = Files.readAllBytes(sourceModel);
        String casesHash = sha256(originalCases), modelHash = sha256(originalModel);
        Path localCases = target.resolve("cases.json"), localModel = target.resolve("model.json");
        if (localCases.equals(sourceCases.toAbsolutePath().normalize())
                || localModel.equals(sourceModel.toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("Input and output files must be different");
        }
        Files.write(localCases, originalCases);
        Files.write(target.resolve("model-before.json"), originalModel);
        Files.write(localModel, originalModel);
        CaseStore store = new CaseStore(localCases);
        store.load();
        List<CaseFile> cases = store.all();
        List<Calibration.Sample> samples = new ArrayList<>();
        int ignored = 0;
        for (CaseFile c : cases) {
            if (c.label != CaseFile.Label.CLEAN && c.label != CaseFile.Label.CHEATER) continue;
            if (c.analyses == 0) { ignored++; continue; }
            samples.add(new Calibration.Sample(c.evidenceByKey, c.signalEvidence,
                    c.label == CaseFile.Label.CHEATER));
        }
        Calibration.Prior previous = Calibration.Prior.get();
        Result result;
        try {
            Calibration.Prior.override(oldPrior);
            Calibration model = Calibration.load(localModel);
            String previousVersion = model.priorVersion;
            Map<String, Double> oldScores = new LinkedHashMap<>();
            for (CaseFile c : cases) {
                oldScores.put(c.id, model.score(c.evidenceByKey, c.signalEvidence));
            }
            Calibration.Prior.override(candidate);
            boolean refitted = !model.onCurrentPrior();
            if (refitted) model.fit(samples, 0.60);
            Files.writeString(localModel, model.toJson(), StandardCharsets.UTF_8);
            Calibration restored = Calibration.load(localModel);
            if (!restored.onCurrentPrior()) throw new IllegalStateException("Migrated model lost priorVersion");
            List<CaseScore> scores = new ArrayList<>();
            int cleanAt060 = 0, bansAt095 = 0;
            double maxClean = 0;
            for (CaseFile c : cases) {
                double score = restored.score(c.evidenceByKey, c.signalEvidence);
                if (c.analyses > 0 && c.label == CaseFile.Label.CLEAN) {
                    maxClean = Math.max(maxClean, score);
                    if (score >= 0.60) cleanAt060++;
                }
                if (c.analyses > 0 && c.label == CaseFile.Label.CHEATER
                        && CONFIRMED_BANS.contains(c.id) && score >= 0.95) bansAt095++;
                scores.add(new CaseScore(c.id, c.name, c.label.name(), c.analyses, oldScores.get(c.id), score));
            }
            boolean copiedCasesUnchanged = casesHash.equals(sha256(Files.readAllBytes(localCases)));
            result = new Result(previousVersion, restored.priorVersion, refitted,
                    restored.clean, restored.cheaters, ignored, maxClean, cleanAt060, bansAt095,
                    restored.missedCheaters, copiedCasesUnchanged,
                    casesHash.equals(sha256(Files.readAllBytes(sourceCases))),
                    modelHash.equals(sha256(Files.readAllBytes(sourceModel))), List.copyOf(scores));
        } finally {
            Calibration.Prior.override(previous);
        }
        Files.writeString(target.resolve("migration-summary.json"), GSON.toJson(result), StandardCharsets.UTF_8);
        StringBuilder csv = new StringBuilder("case,name,label,analyses,old_stored_score,new_stored_score\n");
        for (CaseScore row : result.scores()) {
            csv.append(quote(row.id())).append(',').append(quote(row.name())).append(',')
                    .append(row.label()).append(',').append(row.analyses()).append(',')
                    .append(row.oldScore()).append(',').append(row.migratedScore()).append('\n');
        }
        Files.writeString(target.resolve("migration-scores.csv"), csv, StandardCharsets.UTF_8);
        return result;
    }

    private static String quote(String value) {
        return "\"" + (value == null ? "" : value.replace("\"", "\"\"")) + "\"";
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

}
