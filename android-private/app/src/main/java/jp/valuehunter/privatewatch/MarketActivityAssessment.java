package jp.valuehunter.privatewatch;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

final class MarketActivityAssessment {
    record Price(double annual, double position, double drawdown, double rebound, Double volumeRatio) {
        boolean valid() {
            return Double.isFinite(annual) && Double.isFinite(position) && Double.isFinite(drawdown)
                    && Double.isFinite(rebound) && annual > 0 && position >= 0 && position <= 1
                    && drawdown > 0 && drawdown <= 1 && rebound > 0
                    && (volumeRatio == null || Double.isFinite(volumeRatio) && volumeRatio > 0);
        }
    }
    enum Status { UNKNOWN, EXPLORATION, RELATIVE_VALUE, NON_MATCH }
    record Assessment(Status status, int points, int confidence, boolean volumeAvailable) {}

    static Assessment assess(Price price, List<Double> peerReturns, boolean materialActivity, boolean adverse) {
        if (price == null || !price.valid()) return new Assessment(Status.UNKNOWN, 0, 0, false);
        boolean liquidRecovery = price.volumeRatio() == null || price.volumeRatio() >= 0.85;
        boolean recovery = price.position() <= 0.45 && price.drawdown() >= 0.55
                && price.rebound() >= 1.05 && liquidRecovery;
        boolean expensivePosition = price.position() >= 0.85 && price.drawdown() >= 0.85;
        boolean comparable = peerReturns.size() >= 5;
        if (!comparable || adverse) return new Assessment(
                recovery && !adverse ? Status.EXPLORATION : Status.UNKNOWN, 0, recovery && !adverse ? 30 : 0,
                price.volumeRatio() != null);
        var sorted = new ArrayList<>(peerReturns);
        Collections.sort(sorted);
        int size = sorted.size();
        double median = sorted.get(size / 2) * 0.5 + sorted.get((size - 1) / 2) * 0.5;
        boolean relativeDiscount = price.annual() <= median * 0.90 && price.annual() >= median * 0.62;
        boolean relativePremium = price.annual() >= median * 1.12;
        int marketPoints = recovery && relativeDiscount ? 74 : recovery ? 59 : 0;
        int points = materialActivity ? (marketPoints * 75 + 68 * 25) / 100 : marketPoints;
        int confidence = 35 + (price.volumeRatio() != null ? 8 : 0)
                + (size >= 10 ? 5 : 0) + (materialActivity ? 25 : 0);
        if (materialActivity && recovery && relativeDiscount && confidence >= 65) {
            return new Assessment(Status.RELATIVE_VALUE, points, confidence, price.volumeRatio() != null);
        }
        if (materialActivity && expensivePosition && relativePremium && confidence >= 65) {
            return new Assessment(Status.NON_MATCH, 0, confidence, price.volumeRatio() != null);
        }
        return new Assessment(recovery ? Status.EXPLORATION : Status.UNKNOWN, points, confidence,
                price.volumeRatio() != null);
    }

    static Price parse(JSONArray row, int offset) {
        if (row == null || row.length() < offset + 4) return null;
        var price = new Price(row.optDouble(offset), row.optDouble(offset + 1), row.optDouble(offset + 2),
                row.optDouble(offset + 3), row.isNull(offset + 4) ? null : row.optDouble(offset + 4));
        return price.valid() ? price : null;
    }

    static List<Double> comparables(Map<String, Price> prices, Map<String, String> sectors,
                                   String code, String sector) {
        if (sector == null || sector.isEmpty()) return List.of();
        var returns = new ArrayList<Double>();
        for (var item : prices.entrySet()) {
            if (!item.getKey().equals(code) && sector.equals(sectors.get(item.getKey())))
                returns.add(item.getValue().annual());
        }
        return returns;
    }

    static List<String> explore(Set<String> candidates, long seed) {
        var sorted = new ArrayList<>(new TreeSet<>(candidates));
        Collections.shuffle(sorted, new Random(seed));
        return List.copyOf(sorted.subList(0, Math.min(64, sorted.size())));
    }

    private MarketActivityAssessment() {}
}
