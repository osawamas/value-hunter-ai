package jp.valuehunter.privatewatch;

import java.util.EnumMap;
import java.util.List;

/** Combines independently sourced observations after comparable price bases are verified. */
final class ParallelValuation {
    enum Origin { FINANCIAL_STATEMENTS, PRICE_SERIES, ISSUER_ACTIVITY }
    enum Model { WEIGHTED, CONSENSUS, PAIRED, ADAPTIVE, HYBRID }
    record Evidence(Origin origin, int value, int quality, boolean priceAnchor) {}
    record Result(ValueAlertMeter.Score score, int confidence, int sources, boolean conflict) {}

    static Result evaluate(List<Evidence> inputs, boolean adverse, Model model) {
        var sources = new EnumMap<Origin, Evidence>(Origin.class);
        boolean conflict = false;
        for (var evidence : inputs) {
            var existing = sources.get(evidence.origin());
            if (existing != null && existing.priceAnchor() && evidence.priceAnchor()
                    && Math.abs(existing.value() - evidence.value()) >= 45) conflict = true;
            if (existing == null || existing.quality() < evidence.quality()) sources.put(evidence.origin(), evidence);
        }
        int weight = 0, weighted = 0, adaptiveWeight = 0, adaptiveSum = 0, anchors = 0, minimum = 100, minimumAnchor = 100, maximum = 0, agreement = 0;
        for (var evidence : sources.values()) {
            weight += evidence.quality();
            weighted += evidence.value() * evidence.quality();
            int reliability = evidence.quality() * evidence.quality() / 100;
            if (!evidence.priceAnchor()) reliability = reliability * 3 / 4;
            adaptiveWeight += reliability;
            adaptiveSum += evidence.value() * reliability;
            if (evidence.priceAnchor()) {
                anchors++;
                minimumAnchor = Math.min(minimumAnchor, evidence.value());
            }
            minimum = Math.min(minimum, evidence.value());
            maximum = Math.max(maximum, evidence.value());
            if (evidence.value() >= 60) agreement++;
        }
        int confidence = weight == 0 ? 0 : Math.min(100, weight / sources.size() * 3 / 4 + 7 * sources.size());
        if (adverse || conflict || anchors == 0 || sources.size() < 2 || confidence < 60 || maximum - minimum > 44)
            return new Result(null, confidence, sources.size(), conflict || maximum - minimum > 44);
        int average = weighted / weight;
        int consensus = (average + minimum) / 2;
        int paired = agreement >= 2 ? average : Math.min(59, average);
        int adaptive = adaptiveWeight > 0 ? adaptiveSum / adaptiveWeight : average;
        int points = switch (model) {
            case WEIGHTED -> average;
            case CONSENSUS -> consensus;
            case PAIRED -> paired;
            case ADAPTIVE -> adaptive;
            // Strong anchors can recover a near miss. Otherwise independent agreement
            // corroborates a positive score without lowering the existing weighted score.
            case HYBRID -> average < 60 && adaptive >= 60 && minimumAnchor >= 65 && confidence >= 72
                    ? adaptive : average >= 60 && consensus >= 60 && paired >= 60
                        ? Math.max(average, Math.min(average + 4, adaptive)) : average;
        };
        // A non-match requires direct price evidence on the expensive side.
        boolean expensive = sources.values().stream().anyMatch(e -> e.priceAnchor() && e.value() <= 40);
        if (points < 60 && !expensive) return new Result(null, confidence, sources.size(), false);
        int ceiling = points < 60 ? 0 : anchors >= 2 && confidence >= 76 && minimumAnchor >= 85 ? 3
                : anchors >= 2 && confidence >= 73 ? 2 : 1;
        return new Result(new ValueAlertMeter.Score(points, ceiling, sources.size()), confidence, sources.size(), false);
    }

    static boolean improvesPositiveTier(ValueAlertMeter.Score current, ValueAlertMeter.Score combined) {
        if (combined == null) return false;
        int previousTier = current.level(ValueAlertMeter.DEFAULT);
        return previousTier > 0 && combined.level(ValueAlertMeter.DEFAULT) > previousTier;
    }

    static void market(List<Evidence> inputs, MarketActivityAssessment.Price path, List<Double> peers) {
        if (path == null || !path.valid() || path.drawdown() < 0.60
                || path.worstDrawdown() != null && path.worstDrawdown() < 0.50) return;
        int value = path.position() <= 0.45 && path.rebound() >= 1.025 ? 69
                : path.position() >= 0.90 ? 37 : 54;
        int quality = 67 + (path.volumeRatio() != null && path.volumeRatio() >= 0.85 ? 5 : 0);
        if (peers.size() >= 5) {
            var sorted = new java.util.ArrayList<>(peers);
            java.util.Collections.sort(sorted);
            double median = sorted.get(sorted.size() / 2);
            if (median >= 0.90 && path.annual() >= median * 0.72 && path.annual() <= median * 0.93
                    && path.position() <= 0.55 && path.rebound() >= 1.025) value = Math.max(value, 78);
            if (value == 78 && path.position() <= 0.24 && path.rebound() >= 1.09
                    && path.volumeRatio() != null && path.volumeRatio() >= 1.10) value = 89;
            if (path.annual() >= median * 1.15 && path.position() >= 0.85) value = 32;
            quality += 5;
        }
        inputs.add(new Evidence(Origin.PRICE_SERIES, value, quality, value >= 65 || value <= 40));
    }

    static void activity(List<Evidence> inputs, MarketActivityAssessment.Activity activity) {
        if (activity.strength() == 0) return;
        inputs.add(new Evidence(Origin.ISSUER_ACTIVITY, activity.qualifying() ? 76 : 64,
                Math.min(activity.originals() > 0 ? 85 : 64, 46 + activity.strength() * 5), false));
    }

    // Directly reported annual EPS can be a price anchor without book value,
    // sales or a complete operating cash-flow pair. It remains one financial origin.
    static void earnings(List<Evidence> inputs, java.math.BigDecimal price,
            java.math.BigDecimal eps, int quality) {
        if (price == null || eps == null || price.signum() <= 0 || eps.signum() <= 0) return;
        double multiple = price.divide(eps, java.math.MathContext.DECIMAL64).doubleValue();
        int value = multiple <= 7 ? 92 : multiple <= 10 ? 82 : multiple <= 15 ? 66
                : multiple >= 35 ? 30 : 54;
        inputs.add(new Evidence(Origin.FINANCIAL_STATEMENTS, value, quality, value >= 65 || value <= 40));
    }

    static void book(List<Evidence> inputs, java.math.BigDecimal price, java.math.BigDecimal book, int quality) {
        if (price == null || book == null || price.signum() <= 0 || book.signum() <= 0) return;
        double multiple = price.divide(book, java.math.MathContext.DECIMAL64).doubleValue();
        int value = multiple <= .45 ? 94 : multiple <= .70 ? 83 : multiple <= .95 ? 66 : multiple >= 2 ? 30 : 54;
        inputs.add(new Evidence(Origin.FINANCIAL_STATEMENTS, value, quality, value >= 65 || value <= 40));
    }

    static final class Audit {
        private final int[][] counts = new int[Model.values().length][6];
        private final java.util.Set<String> discoveries = new java.util.HashSet<>();
        private final java.util.Map<String, java.util.Map<String, List<Integer>>> bySymbol = new java.util.TreeMap<>();
        private final java.util.Map<String, Integer> overlap = new java.util.TreeMap<>();
        private final java.util.Map<String, Integer> positiveOverlap = new java.util.TreeMap<>();
        private final java.util.Map<String, List<Evidence>> explorationInputs = new java.util.TreeMap<>();
        private final boolean detailed;
        Audit(boolean detailed) { this.detailed = detailed; }

        void record(String symbol, List<Evidence> inputs, boolean adverse) {
            var assessed = new java.util.ArrayList<String>();
            var positive = new java.util.ArrayList<String>();
            boolean explore = false;
            for (var model : Model.values()) {
                var result = evaluate(inputs, adverse, model);
                int[] row = counts[model.ordinal()];
                if (result.conflict()) row[4]++;
                if (result.score() != null) {
                    int tier = result.score().level(ValueAlertMeter.DEFAULT);
                    row[tier]++;
                    if (model.ordinal() <= Model.PAIRED.ordinal()) {
                        assessed.add(model.name());
                        if (tier > 0) positive.add(model.name());
                    }
                    if (detailed) bySymbol.computeIfAbsent(symbol, unused -> new java.util.TreeMap<>())
                            .put(model.name(), List.of(tier, result.score().points(), result.confidence(), result.sources()));
                }
                else if (!adverse && !result.conflict() && result.sources() >= 2) {
                    row[5]++;
                    discoveries.add(symbol);
                    explore = true;
                }
            }
            if (!assessed.isEmpty()) overlap.merge(String.join("+", assessed), 1, Integer::sum);
            if (!positive.isEmpty()) positiveOverlap.merge(String.join("+", positive), 1, Integer::sum);
            if (detailed && explore) explorationInputs.put(symbol, List.copyOf(inputs));
        }

        org.json.JSONObject report(long seed) throws org.json.JSONException {
            var result = new org.json.JSONObject();
            for (var model : Model.values()) {
                int[] row = counts[model.ordinal()];
                result.put(model.name(), new org.json.JSONObject().put("non_match", row[0])
                        .put("tiers", new org.json.JSONArray().put(row[1]).put(row[2]).put(row[3]))
                        .put("conflict_holds", row[4]).put("exploration", row[5]));
            }
            result.put("overlap", new org.json.JSONObject(overlap))
                    .put("positive_overlap", new org.json.JSONObject(positiveOverlap));
            var sample = MarketActivityAssessment.explore(discoveries, seed);
            if (detailed) {
                var trials = new java.util.TreeMap<String, Integer>();
                for (String symbol : sample) {
                    var inputs = explorationInputs.get(symbol);
                    if (inputs == null) continue;
                    for (var origin : Origin.values()) {
                        if (inputs.stream().noneMatch(input -> input.origin() == origin)) continue;
                        var subset = new java.util.ArrayList<>(inputs);
                        subset.removeIf(input -> input.origin() == origin);
                        var trial = evaluate(subset, false, Model.HYBRID);
                        if (trial.score() != null) trials.merge("omit_" + origin.name(), 1, Integer::sum);
                    }
                }
                result.put("by_symbol", new org.json.JSONObject(bySymbol))
                        .put("shadow_origin_omission_matches", new org.json.JSONObject(trials));
            }
            return result.put("exploration_sample", new org.json.JSONArray(sample));
        }
    }

    private ParallelValuation() {}
}
