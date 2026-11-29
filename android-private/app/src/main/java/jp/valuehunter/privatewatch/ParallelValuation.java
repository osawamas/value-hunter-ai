package jp.valuehunter.privatewatch;

import java.util.EnumMap;
import java.util.List;

/** Combines independently sourced observations after comparable price bases are verified. */
final class ParallelValuation {
    enum Origin { FINANCIAL_STATEMENTS, PRICE_SERIES, ISSUER_ACTIVITY }
    enum Model { WEIGHTED, CONSENSUS, PAIRED }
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
        int weight = 0, weighted = 0, anchors = 0, minimum = 100, minimumAnchor = 100, maximum = 0, agreement = 0;
        for (var evidence : sources.values()) {
            weight += evidence.quality();
            weighted += evidence.value() * evidence.quality();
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
        int points = switch (model) {
            case WEIGHTED -> weighted / weight;
            case CONSENSUS -> (weighted / weight + minimum) / 2;
            case PAIRED -> agreement >= 2 ? weighted / weight : Math.min(59, weighted / weight);
        };
        // A non-match requires direct price evidence on the expensive side.
        boolean expensive = sources.values().stream().anyMatch(e -> e.priceAnchor() && e.value() <= 40);
        if (points < 60 && !expensive) return new Result(null, confidence, sources.size(), false);
        int ceiling = points < 60 ? 0 : anchors >= 2 && confidence >= 76 && minimumAnchor >= 85 ? 3
                : anchors >= 2 && confidence >= 73 ? 2 : 1;
        return new Result(new ValueAlertMeter.Score(points, ceiling, sources.size()), confidence, sources.size(), false);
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
        private final boolean detailed;
        Audit(boolean detailed) { this.detailed = detailed; }

        void record(String symbol, List<Evidence> inputs, boolean adverse) {
            for (var model : Model.values()) {
                var result = evaluate(inputs, adverse, model);
                int[] row = counts[model.ordinal()];
                if (result.conflict()) row[4]++;
                if (result.score() != null) {
                    int tier = result.score().level(ValueAlertMeter.DEFAULT);
                    row[tier]++;
                    if (detailed) bySymbol.computeIfAbsent(symbol, unused -> new java.util.TreeMap<>())
                            .put(model.name(), List.of(tier, result.score().points(), result.confidence(), result.sources()));
                }
                else if (!adverse && !result.conflict() && result.sources() >= 2) {
                    row[5]++;
                    discoveries.add(symbol);
                }
            }
        }

        org.json.JSONObject report(long seed) throws org.json.JSONException {
            var result = new org.json.JSONObject();
            for (var model : Model.values()) {
                int[] row = counts[model.ordinal()];
                result.put(model.name(), new org.json.JSONObject().put("non_match", row[0])
                        .put("tiers", new org.json.JSONArray().put(row[1]).put(row[2]).put(row[3]))
                        .put("conflict_holds", row[4]).put("exploration", row[5]));
            }
            if (detailed) result.put("by_symbol", new org.json.JSONObject(bySymbol));
            return result.put("exploration_sample", new org.json.JSONArray(MarketActivityAssessment.explore(discoveries, seed)));
        }
    }

    private ParallelValuation() {}
}
