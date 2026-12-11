package jp.valuehunter.privatewatch;

import java.util.List;

/** Shadow exploration, deliberately not a formal valuation or a buy signal. */
final class PriceFirstDiscovery {
    enum Status { NO_SHOCK, PRICE_ONLY, CONTRADICTION, TRANSFORMATION, BOTH, ADVERSE, MIXED }
    static Status classify(boolean shock, List<ParallelValuation.Evidence> inputs,
                           MarketActivityAssessment.Activity activity, boolean adverse) {
        if (!shock) return Status.NO_SHOCK;
        if (adverse) return Status.ADVERSE;
        boolean cheap = false, expensive = false;
        for (var evidence : inputs) {
            if (evidence.origin() != ParallelValuation.Origin.FINANCIAL_STATEMENTS
                    || !evidence.priceAnchor() || evidence.quality() < 75) continue;
            cheap |= evidence.value() >= 65;
            expensive |= evidence.value() <= 40;
        }
        if (expensive) return Status.MIXED;
        boolean change = activity != null && activity.qualifying() && activity.originals() > 0;
        if (cheap && change) return Status.BOTH;
        if (cheap) return Status.CONTRADICTION;
        if (change) return Status.TRANSFORMATION;
        return Status.PRICE_ONLY;
    }
    enum Opportunity { NONE, FINANCIAL_VALUE, MARKET_VALUE, ISSUER_CHANGE, MULTIPLE_EVIDENCE, PRICE_SHOCK_ONLY, MIXED, ADVERSE }
    // Independent discovery routes. A shock is optional, not a gate.
    static Opportunity opportunity(boolean shock, List<ParallelValuation.Evidence> inputs,
                                   MarketActivityAssessment.Activity activity, boolean adverse) {
        if (adverse) return Opportunity.ADVERSE;
        boolean financial = false, market = false, expensive = false;
        for (var evidence : inputs) {
            if (!evidence.priceAnchor()) continue;
            if (evidence.origin() == ParallelValuation.Origin.FINANCIAL_STATEMENTS && evidence.quality() >= 75) {
                financial |= evidence.value() >= 65;
                expensive |= evidence.value() <= 40;
            }
            if (evidence.origin() == ParallelValuation.Origin.PRICE_SERIES && evidence.quality() >= 67) {
                market |= evidence.value() >= 65;
                expensive |= evidence.value() <= 40;
            }
        }
        boolean change = activity != null && activity.qualifying() && activity.originals() > 0;
        if (expensive && (financial || market || change || shock)) return Opportunity.MIXED;
        if ((financial ? 1 : 0) + (market ? 1 : 0) + (change ? 1 : 0) >= 2)
            return Opportunity.MULTIPLE_EVIDENCE;
        if (financial) return Opportunity.FINANCIAL_VALUE;
        if (market) return Opportunity.MARKET_VALUE;
        if (change) return Opportunity.ISSUER_CHANGE;
        return shock ? Opportunity.PRICE_SHOCK_ONLY : Opportunity.NONE;
    }

    enum MarketContext { UNKNOWN, STOCK_SPECIFIC, BROAD_DECLINE, MIXED }
    // Separate market context from valuation and from issuer-specific causal claims.
    static MarketContext marketContext(org.json.JSONObject shock) {
        try {
            if (shock == null || !shock.optBoolean("shock")) return MarketContext.UNKNOWN;
            var one = new java.math.BigDecimal(shock.getString("one_day"));
            var five = new java.math.BigDecimal(shock.getString("five_day"));
            var marketOne = new java.math.BigDecimal(shock.getString("benchmark_one_day"));
            var marketFive = new java.math.BigDecimal(shock.getString("benchmark_five_day"));
            var minusOne = java.math.BigDecimal.ONE.negate();
            if (marketOne.compareTo(minusOne) <= 0 || marketFive.compareTo(minusOne) <= 0
                    || one.compareTo(minusOne) <= 0 || five.compareTo(minusOne) <= 0)
                return MarketContext.UNKNOWN;
            boolean specific = one.compareTo(new java.math.BigDecimal("-0.04")) <= 0
                    && one.subtract(marketOne).compareTo(new java.math.BigDecimal("-0.04")) <= 0
                    || five.compareTo(new java.math.BigDecimal("-0.10")) <= 0
                    && five.subtract(marketFive).compareTo(new java.math.BigDecimal("-0.08")) <= 0;
            if (specific) return MarketContext.STOCK_SPECIFIC;
            boolean broad = one.signum() < 0 && marketOne.compareTo(new java.math.BigDecimal("-0.03")) <= 0
                    || five.signum() < 0 && marketFive.compareTo(new java.math.BigDecimal("-0.07")) <= 0;
            return broad ? MarketContext.BROAD_DECLINE : MarketContext.MIXED;
        } catch (org.json.JSONException | NumberFormatException invalid) { return MarketContext.UNKNOWN; }
    }
    private PriceFirstDiscovery() {}
}
