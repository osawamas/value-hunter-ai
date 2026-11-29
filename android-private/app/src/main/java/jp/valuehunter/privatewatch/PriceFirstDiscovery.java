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
    private PriceFirstDiscovery() {}
}
