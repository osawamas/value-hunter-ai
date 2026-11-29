package jp.valuehunter.privatewatch;

import org.json.JSONArray;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

final class MarketActivityAssessment {
    record Price(double annual, double position, double drawdown, double rebound, Double volumeRatio, Double worstDrawdown) {
        Price(double annual, double position, double drawdown, double rebound, Double volumeRatio) {
            this(annual, position, drawdown, rebound, volumeRatio, null);
        }

        boolean valid() {
            return Double.isFinite(annual) && Double.isFinite(position) && Double.isFinite(drawdown)
                    && Double.isFinite(rebound) && annual > 0 && position >= 0 && position <= 1
                    && drawdown > 0 && drawdown <= 1 && rebound > 0
                    && (volumeRatio == null || Double.isFinite(volumeRatio) && volumeRatio > 0)
                    && (worstDrawdown == null || Double.isFinite(worstDrawdown) && worstDrawdown > 0 && worstDrawdown <= 1);
        }
    }
    enum Status { UNKNOWN, EXPLORATION, RELATIVE_VALUE, NON_MATCH }
    record Assessment(Status status, int points, int confidence, boolean volumeAvailable) {}
    record Event(String family, String source, LocalDate day, int strength) {}
    record Activity(int strength, int families, int filings, boolean qualifying, int originals) {
        static final Activity EMPTY = new Activity(0, 0, 0, false, 0);
    }

    static Activity evidence(List<Event> events, LocalDate day) {
        var bySource = new HashMap<String, Event>();
        for (var event : events) {
            if (event.day().isBefore(day) && !event.day().isBefore(day.minusDays(60))) {
                bySource.merge(event.source(), event, (first, second) -> first.strength() >= second.strength() ? first : second);
            }
        }
        var families = new HashMap<String, Integer>();
        var dates = new HashSet<LocalDate>();
        int strongest = 0, originals = 0;
        for (var event : bySource.values()) {
            int weight = event.strength() - (event.day().isBefore(day.minusDays(30)) ? 1 : 0);
            if (weight <= 0) continue;
            dates.add(event.day());
            if (event.strength() >= 3) originals++;
            strongest = Math.max(strongest, weight);
            families.merge(event.family(), weight, Math::max);
        }
        int strength = families.values().stream().mapToInt(Integer::intValue).sum();
        // Same filing, category repeats and same-day multi-document packages cannot manufacture corroboration.
        boolean qualifying = strongest >= 5 || families.size() >= 2 && dates.size() >= 2 && strength >= 4;
        return new Activity(Math.min(strength, 9), families.size(), bySource.size(), qualifying, originals);
    }

    static Assessment assess(Price price, List<Double> peerReturns, Activity activity, boolean adverse) {
        var legacy = assess(price, peerReturns, activity.strength() >= 5 && activity.qualifying(), adverse);
        if (legacy.status() == Status.RELATIVE_VALUE || legacy.status() == Status.NON_MATCH
                || price == null || !price.valid() || adverse || peerReturns.size() < 5) return legacy;
        var sorted = new ArrayList<>(peerReturns);
        Collections.sort(sorted);
        int size = sorted.size();
        double median = (sorted.get(size / 2) + sorted.get((size - 1) / 2)) / 2;
        boolean acceptableVolume = price.volumeRatio() == null || price.volumeRatio() >= 0.85;
        boolean resilientDiscount = median >= 0.90 && price.annual() >= median * 0.72
                && price.annual() <= median * 0.94 && price.drawdown() >= 0.70
                && price.position() <= 0.55 && price.rebound() >= 1.025 && acceptableVolume
                && (price.worstDrawdown() == null || price.worstDrawdown() >= 0.55);
        boolean premium = median >= 0.90 && price.annual() >= median * 1.12
                && price.position() >= 0.85 && price.drawdown() >= 0.85;
        int confidence = 38 + (size >= 10 ? 5 : 0) + (price.volumeRatio() == null ? 0 : 7)
                + Math.min(28, activity.strength() * 5);
        if (activity.qualifying() && confidence >= 63) {
            if (resilientDiscount) return new Assessment(Status.RELATIVE_VALUE,
                    Math.min(79, 62 + activity.strength()), confidence, price.volumeRatio() != null);
            if (premium) return new Assessment(Status.NON_MATCH, 0, confidence, price.volumeRatio() != null);
        }
        if (resilientDiscount) return new Assessment(Status.EXPLORATION, 70, confidence, price.volumeRatio() != null);
        return legacy;
    }

    static String barrier(Assessment result, Activity activity, int peers, boolean adverse, boolean basis) {
        if (result.status() == Status.RELATIVE_VALUE || result.status() == Status.NON_MATCH) return "assessed";
        if (adverse) return "adverse_disclosure";
        if (peers < 5) return "insufficient_peers";
        if (!activity.qualifying()) return activity.strength() > 0 ? "insufficient_independent_activity" : "no_activity";
        if (!basis) return "share_basis_unconfirmed";
        return "market_conditions_or_confidence";
    }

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
                row.optDouble(offset + 3), row.isNull(offset + 4) ? null : row.optDouble(offset + 4),
                row.isNull(offset + 5) ? null : row.optDouble(offset + 5));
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
