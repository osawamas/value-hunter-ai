package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;

/** Versioned scoring for the alert preview. Scores measure evidence, not forecasts. */
final class ValueAlertMeter {
    static final Thresholds DEFAULT = new Thresholds(60, 75, 85);
    static final List<String> LABELS = List.of("対象外", "割安", "かなり割安", "超割安");

    record Thresholds(int first, int second, int third) {
        Thresholds {
            if (first < 1 || first >= second || second >= third || third > 100) {
                throw new IllegalArgumentException("Invalid alert thresholds");
            }
        }

        static Thresholds read(String saved) {
            try {
                String[] parts = saved.split(",", -1);
                if (parts.length == 3) return new Thresholds(Integer.parseInt(parts[0]),
                        Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
            } catch (IllegalArgumentException invalid) {
                // Older and malformed settings use the defaults.
            }
            return DEFAULT;
        }

        String encode() { return first + "," + second + "," + third; }

        int level(int points) {
            if (points >= third) return 3;
            if (points >= second) return 2;
            return points >= first ? 1 : 0;
        }
    }

    record Score(int points, int ceiling, int confirmed, String evidence) {
        Score(int points, int ceiling, int confirmed) { this(points, ceiling, confirmed, ""); }
        Score withEvidence(String detail) { return new Score(points, ceiling, confirmed, detail); }
        Score adjusted(int newPoints, int newCeiling) { return new Score(newPoints, newCeiling, confirmed, evidence); }
        org.json.JSONArray encode(int shares, String name) {
            var values = new org.json.JSONArray().put(points).put(ceiling).put(confirmed).put(shares);
            return evidence.isEmpty() && name.isEmpty() ? values : values.put(evidence).put(name);
        }
        int level(Thresholds thresholds) { return Math.min(ceiling, thresholds.level(points)); }
    }

    static Score assess(BigDecimal price, BigDecimal profit, BigDecimal equity, List<BigDecimal> annualEps,
                        Integer cash, Integer peers, Integer balance) {
        if (price == null || profit == null || equity == null
                || price.signum() <= 0 || profit.signum() <= 0 || equity.signum() <= 0) return new Score(0, 0, 0);
        double per = price.divide(profit, MathContext.DECIMAL64).doubleValue();
        double pbr = price.divide(equity, MathContext.DECIMAL64).doubleValue();
        String evidence = String.format(java.util.Locale.ROOT, "実績PER %.2f倍 · PBR %.2f倍", per, pbr);
        int perPoints = multiple(per, 7, 10, 15, 25);
        int pbrPoints = multiple(pbr, .6, .8, 1, 1.8);
        boolean growthKnown = annualEps.size() >= 2 && annualEps.get(1).signum() > 0;
        boolean falling = growthKnown && annualEps.get(0).compareTo(
                annualEps.get(1).multiply(new BigDecimal("0.8"))) <= 0;
        boolean threeProfitable = annualEps.size() >= 3
                && annualEps.subList(0, 3).stream().allMatch(eps -> eps.signum() > 0);
        boolean loss = annualEps.stream().anyMatch(eps -> eps.signum() <= 0);
        int earnings = falling || loss ? 25 : threeProfitable ? 95 : growthKnown ? 80 : 70;
        int score = (35 * perPoints + 25 * pbrPoints + 20 * earnings
                + 10 * neutral(cash) + 5 * neutral(peers) + 5 * neutral(balance)) / 100;
        int confirmed = 3 + (cash == null ? 0 : 1) + (peers == null ? 0 : 1) + (balance == null ? 0 : 1);
        boolean warning = falling || loss || (cash != null && cash == 0) || (balance != null && balance == 0);
        if (warning || !atMost(price, profit, "15") || !atMost(price, equity, "1")) {
            return new Score(score, 0, confirmed, evidence);
        }
        if (threeProfitable && positive(cash) && positive(peers) && positive(balance)
                && atMost(price, profit, "9") && atMost(price, equity, "0.8")) return new Score(score, 3, confirmed, evidence);
        // SEC companyfacts supplies comparable EPS and operating cash flow, but not a
        // reliable peer score or balance-strength score for the broad US universe.
        // Never treat missing evidence as confirmed: require substantially cheaper
        // valuation, three profitable annual EPS observations and positive cash flow
        // in both comparable years before allowing the top tier without those scores.
        // Explicit adverse peer/balance evidence must not be bypassed by this fallback.
        if (threeProfitable && positive(cash) && peers == null && balance == null
                && atMost(price, profit, "7") && atMost(price, equity, "0.6")) {
            return new Score(score, 3, confirmed, evidence);
        }
        if (growthKnown && (positive(cash) || positive(peers))
                && atMost(price, profit, "12") && atMost(price, equity, "0.9")) return new Score(score, 2, confirmed, evidence);
        return new Score(score, 1, confirmed, evidence);
    }

    /**
     * Conservative JPX fallback for current annual reports with two comparable
     * profitable fiscal years. Neither missing cash flow nor missing peer data
     * is represented as verified evidence. Because the ordinary score assigns
     * neutral (50) to unknown evidence, strong PER/PBR + two-year earnings can
     * reach 85 points without manufacturing a third EPS or cash-flow value.
     *
     * This is a screening tier, not an intrinsic valuation or buy signal.
     */
    static Score assessJpx(BigDecimal price, BigDecimal profit, BigDecimal equity,
                           List<BigDecimal> annualEps) {
        var measured = assess(price, profit, equity, annualEps, null, null, null);
        if (measured.ceiling() == 0 || annualEps == null || annualEps.size() < 2
                || annualEps.get(0) == null || annualEps.get(1) == null
                || annualEps.get(0).signum() <= 0 || annualEps.get(1).signum() <= 0) {
            return measured;
        }
        // Reject 20% or greater EPS declines, even when price multiples look cheap.
        if (annualEps.get(0).compareTo(annualEps.get(1).multiply(new BigDecimal("0.8"))) <= 0)
            return measured;
        if (atMost(price, profit, "7") && atMost(price, equity, "0.6"))
            return measured.adjusted(measured.points(), 3);
        return measured;
    }

    /** US SEC path: verified balance health can replace the unknown balance slot,
     * but cannot replace a missing sector-relative comparison without strict valuation. */
    static Score assessUs(BigDecimal price, BigDecimal profit, BigDecimal equity, List<BigDecimal> annualEps,
                          Integer cash, Integer peers, Integer balance) {
        var measured = assess(price, profit, equity, annualEps, cash, peers, balance);
        if (measured.ceiling() == 3 || peers != null || !positive(balance)) return measured;
        var conservative = assess(price, profit, equity, annualEps, cash, null, null);
        if (conservative.ceiling() == 3)
            return measured.adjusted(measured.points(), 3);
        return measured;
    }

    static int promotion(Score previous, Score current, Thresholds thresholds) {
        if (previous == null) return 0;
        int before = previous.level(thresholds);
        int after = current.level(thresholds);
        return after > before ? after : 0;
    }

    private static boolean atMost(BigDecimal price, BigDecimal denominator, String multiple) {
        return price.compareTo(denominator.multiply(new BigDecimal(multiple))) <= 0;
    }

    private static int neutral(Integer evidence) { return evidence == null ? 50 : evidence; }

    private static boolean positive(Integer evidence) { return evidence != null && evidence >= 70; }

    private static int multiple(double value, double strong, double good, double basic, double weak) {
        if (value <= strong) return 100;
        if (value <= good) return interpolate(value, strong, good, 100, 80);
        if (value <= basic) return interpolate(value, good, basic, 80, 60);
        if (value <= weak) return interpolate(value, basic, weak, 60, 0);
        return 0;
    }

    private static int interpolate(double value, double from, double to, int high, int low) {
        return (int) Math.round(high + (low - high) * (value - from) / (to - from));
    }
}
