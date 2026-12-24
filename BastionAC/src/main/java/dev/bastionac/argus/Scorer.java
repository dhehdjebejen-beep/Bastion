package dev.bastionac.argus;

import dev.bastionac.argus.features.FeatureSet;
import dev.bastionac.argus.features.Features;
import dev.bastionac.argus.features.Stats;
import dev.bastionac.core.Lang;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Features → evidence → one calibrated score.
 *
 * <pre>
 *   z         = direction · (value − reference) / scale          robust: median and MAD
 *   evidence  = weight · support/(support + half) · clamp((z − 3)/2, 0, 4)
 *   category  = 1 − exp(−Σ evidence / 2)                          for the panel
 *   score     = sigmoid(bias + Σ β·evidence + β_sig·signals)      see Calibration
 * </pre>
 *
 * A value within three robust σ of normal is worth nothing at all: most of
 * what a session does is ordinary, and ordinary must add up to zero, not to
 * a slow drift towards a ban. Evidence also grows with how much data stands
 * behind it, so twelve attacks never weigh as much as two hundred.
 */
public final class Scorer {

    public record Row(Features.Spec spec, double value, double support, double ref, double scale, double z,
                      double evidence, String source) {}

    public record Result(List<Row> rows, Map<Features.Category, Double> categories, double evidence,
                         double signalEvidence, double score, int strong, boolean hardHit, boolean enoughData) {

        /** Pre-weighting evidence per feature key — what the calibration learns from. */
        public Map<String, Double> evidenceByKey() {
            Map<String, Double> m = new LinkedHashMap<>();
            for (Row r : rows) if (r.evidence() > 0) m.put(r.spec().key(), r.evidence());
            return m;
        }
    }

    /** Episodes at which a per-hour feature counts half, whatever the hours. */
    static final double EVENTS_HALF = 4;

    private Scorer() {}

    static boolean reviewOnly(String key) {
        return switch (key) {
            case "cmb.click_rhythm", "cmb.rhythm_kurt", "cmb.oscillator", "cmb.farm_rate",
                 "cmb.pursuit_response", "enc.pursuit", "enc.aim_lock", "enc.reach_series",
                 "enc.reach_tail", "cmb.trailing_view", "inv.drive_series", "mine.short_series", "pkt.overtakes" -> true;
            default -> false;
        };
    }

    public static Result score(FeatureSet fs, Baselines base, String uuid, Calibration cal, double signalEvidence) {
        List<Row> rows = new ArrayList<>();
        Map<Features.Category, Double> sums = new EnumMap<>(Features.Category.class);
        boolean enough = false;
        int strong = 0;
        boolean hard = false;
        for (Features.Spec spec : Features.ALL.values()) {
            FeatureSet.Value v = fs.value(spec);
            if (v == null || !Double.isFinite(v.value())) continue;
            // A short session with a full half-confidence sample of physical jumps
            // or repeated symmetric snap-backs is informative too.
            if (v.support() < spec.minSupport()
                    && !(spec.key().equals("move.teleport") && v.events() >= EVENTS_HALF)
                    && !(spec.key().equals("cmb.snap_back") && v.support() >= 40 && v.value() * v.support() >= 6)) continue;
            enough = true;
            double ref, scale, z;
            String source;
            if (spec.agg() == Features.Agg.FLAG) {
                ref = 0;
                scale = 1;
                z = v.value() > 0 ? 9 : 0;
                source = Lang.t("факт");
            } else if (spec.agg() == Features.Agg.Z) {
                ref = 0;
                scale = 1;
                z = v.value();
                source = Lang.t("против случайного копания");
            } else {
                Baselines.Ref r = base == null
                        ? new Baselines.Ref(spec.priorRef(), spec.priorScale(), 0, Lang.t("норма по умолчанию"))
                        : base.population(spec);
                ref = r.ref();
                scale = r.scale();
                z = spec.direction() * (v.value() - ref) / scale;
                source = r.source();
            }
            double conf = v.support() / (v.support() + spec.halfSupport());
            if (spec.agg() == Features.Agg.FLAG) conf = 1;
            // A handful of irregular arrivals can move the median by seconds.
            // Below half confidence require the delay to persist across the whole
            // short sample, including the comparison to the player's own norm.
            if (spec.key().equals("pkt.ping_gap") && conf <= .5 && z > 3) {
                var samples = fs.acc(spec.key()).samples;
                double floor = v.value();
                for (int i = 0; i < samples.n; i++) floor = Math.min(floor, samples.a[i]);
                conf *= clamp(((floor - ref) / scale - 3) / (z - 3), 0, 1);
            }
            // Per hour: the count of episodes is the data, not the hours they
            // came in. Seven Blink stalls in ten minutes are seven, however
            // short the window (3.3: a 10-minute case could never weigh them).
            if (spec.agg() == Features.Agg.PER_HOUR && Double.isFinite(v.events())) {
                // A renewed upward impulse is only emitted after a second independent reset.
                // Give that verified pair half confidence, leaving isolated events at zero.
                double half = spec.key().equals("move.air_jump") && v.events() >= 2 ? 2 : EVENTS_HALF;
                conf = Math.max(conf, v.events() / (v.events() + half));
            }
            double cap = spec.hard() ? 5 : 4;
            double e = spec.weight() * conf * clamp((z - 3) / 2, 0, cap);
            // A sudden change of this player's own play (only on top of an unusual value).
            if (base != null && e > 0 && spec.agg() != Features.Agg.FLAG && spec.agg() != Features.Agg.Z) {
                Baselines.Ref own = base.self(uuid, spec);
                if (own != null) {
                    // A few off-view observations can exceed a player's near-zero
                    // median. Require a credible rise before counting them twice.
                    double ownValue = spec.key().equals("cmb.blind_hit")
                            ? Stats.wilsonLower(v.value() * v.support(), v.support()) : v.value();
                    double zs = spec.direction() * (ownValue - own.ref()) / own.scale();
                    double bonus = 0.5 * spec.weight() * conf * clamp((zs - 4) / 2, 0, 2);
                    if (bonus > 0) {
                        e += bonus;
                        source += Lang.t(" + резко не как обычно у игрока");
                    }
                }
            }
            if (spec.key().equals("move.air_turn")) {
                var turns = fs.acc(spec.key());
                if (turns.unverified > 0 && turns.momentTotal - turns.unverified < 10)
                    e = Math.min(e, 1.2 / Calibration.MAX_WEIGHT);
            }
            // Sustained symmetric snap-back (>25 deg jump followed by <1 deg return
            // across >=15% of combat turns and >=15 occurrences) is unmistakable
            // Snap KillAura — promote above the default bias ceiling.
            if (spec.key().equals("cmb.snap_back") && v.value() >= 0.15 && v.value() * v.support() >= 15) {
                e = Math.max(e, 4.5);
                hard = true;
            }
            rows.add(new Row(spec, v.value(), v.support(), ref, scale, z, e, source));
        }
        // Bound the unverified tail even after a local refit. Apply before category,
        // strength and calibration so training and live scoring use the same evidence.
        boolean confirmed = rows.stream().anyMatch(r -> r.evidence() > 0
                && (r.spec().key().equals("cmb.reach_lc") || r.spec().key().equals("cmb.reach_over")));
        double sig = Math.min(2.5, Math.max(0, signalEvidence));
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            double e = r.evidence();
            if (!confirmed && r.spec().key().equals("cmb.reach") && fs.acc("cmb.reach").unverified > 0) {
                e = Math.min(e, 3.4 / Calibration.MAX_WEIGHT);
                rows.set(i, new Row(r.spec(), r.value(), r.support(), r.ref(), r.scale(), r.z(), e, r.source()));
            }
        }
        // Correlated review descriptors share one evidence budget. Independently supported
        // scores are never reduced. Keep exported evidence and calibrated scores aligned.
        double other = cal == null ? Calibration.DEFAULT_BIAS + sig : cal.logit(Map.of(), sig);
        // Session, encounter and burst centring all use the same historical
        // angle. Credit only the excess of the local estimate over the existing
        // pair, in calibrated units. Retain the original pair and its support.
        double review = 0, centres = 0, burst = 0;
        for (Row r : rows) {
            if (r.evidence() <= 0) continue;
            String key = r.spec().key();
            double term = r.evidence() * (cal == null ? 1 : cal.weight(key));
            if (key.equals("cmb.aim_lc_center") || key.equals("enc.aim_lc_center")) centres += term;
            if (key.equals("enc.aim_lock")) burst = term;
            else if (reviewOnly(key)) review += term;
            else other += term;
        }
        double extra = Math.max(0, burst - centres);
        review += extra;
        double fraction = review > 0 ? clamp((.55 - other) / review, 0, 1) : 1;
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            double e = r.evidence();
            boolean advisory = reviewOnly(r.spec().key());
            double share = advisory ? fraction : 1;
            if (burst > 0 && r.spec().key().equals("enc.aim_lock")) share *= extra / burst;
            if (share < 1 && e > 0) {
                e *= share;
                rows.set(i, new Row(r.spec(), r.value(), r.support(), r.ref(), r.scale(), r.z(), e, r.source()));
            }
            sums.merge(r.spec().cat(), e, Double::sum);
            if (e >= 1.0 && !advisory) strong++;
            if (r.spec().hard() && e >= 2.5) hard = true;
        }
        rows.sort((a, b) -> Double.compare(b.evidence(), a.evidence()));
        Map<Features.Category, Double> cats = new EnumMap<>(Features.Category.class);
        sums.forEach((k, s) -> cats.put(k, 1 - Math.exp(-s / 2)));
        Map<String, Double> byKey = new LinkedHashMap<>();
        double total = 0;
        for (Row r : rows) {
            if (r.evidence() <= 0) continue;
            byKey.put(r.spec().key(), r.evidence());
            total += r.evidence() * (cal == null ? 1 : cal.weight(r.spec().key()));
        }
        double score = cal == null ? Stats.sigmoid(Calibration.DEFAULT_BIAS + total + sig) : cal.score(byKey, sig);
        return new Result(rows, cats, total, sig, score, strong, hard, enough);
    }

    static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
