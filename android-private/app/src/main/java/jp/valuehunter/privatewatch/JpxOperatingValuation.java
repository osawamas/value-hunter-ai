package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Valuation using cash generation, sales and balance-sheet resilience. */
final class JpxOperatingValuation {
    private JpxOperatingValuation() {}

    static ValueAlertMeter.Score assess(JpxAnnualSummary.Annual annual, LocalDate day, BigDecimal close) {
        var facts = annual.operating();
        if (facts == null || close == null || close.signum() <= 0) return null;
        // Use issued ordinary shares including treasury for a conservative price multiple.
        var marketCap = annual.onShareBasis(day, close, true).multiply(facts.issuedShares());
        var cashFlow = annual.onShareBasis(day, facts.cashFlow(), false);
        var revenue = annual.onShareBasis(day, facts.revenue(), false);
        boolean soundBalance = atLeast(facts.netAssets(), facts.assets(), "0.25");
        boolean weakParentEquity = annual.bps() != null && annual.bps().signum() <= 0;
        if (cashFlow == null) {
            var profit = facts.operatingProfit();
            var prior = facts.priorProfit();
            // Both periods must show operating profitability. This first-tier route does not
            // infer cash generation and never substitutes for disclosed weak cash flow.
            if (profit == null || prior == null || prior.signum() <= 0
                    || annual.bps() == null || weakParentEquity
                    || !atLeast(facts.netAssets(), facts.assets(), "0.50")
                    || !atLeast(facts.revenue(), marketCap, "2")
                    || !atLeast(annual.onShareBasis(day, profit, false), marketCap, "0.15")) return null;
            var bookPerShare = annual.onShareBasis(day, annual.bps(), false);
            String evidence = String.format(java.util.Locale.ROOT, "営業利益利回り %.1f%% · 売上高に対する時価総額 %.2f倍",
                    annual.onShareBasis(day, profit, false).divide(marketCap, java.math.MathContext.DECIMAL64)
                            .movePointRight(2).doubleValue(),
                    marketCap.divide(facts.revenue(), java.math.MathContext.DECIMAL64).doubleValue());
            if (profit.compareTo(prior) <= 0) {
                // Flat earnings may support tier one only with a deeper book discount
                // and independently sufficient yields in both fiscal periods.
                return atLeast(profit, prior, "0.95") && atLeast(bookPerShare, close, "2.5")
                        && atLeast(facts.netAssets(), facts.assets(), "0.60")
                        && atLeast(annual.onShareBasis(day, prior, false), marketCap, "0.20")
                        && atLeast(annual.onShareBasis(day, profit, false), marketCap, "0.20")
                        ? new ValueAlertMeter.Score(64, 1, 4, evidence) : null;
            }
            // A deep discount to reported parent equity can corroborate two years of
            // operating earnings when no usable operating cash flow was disclosed.
            if (atLeast(bookPerShare, close, "2")
                    && atLeast(facts.netAssets(), facts.assets(), "0.60")
                    && atLeast(annual.onShareBasis(day, prior, false), marketCap, "0.15")
                    && atLeast(annual.onShareBasis(day, profit, false), marketCap, "0.20")) {
                return new ValueAlertMeter.Score(80, 2, 4, evidence);
            }
            return new ValueAlertMeter.Score(65, 1, 4, evidence);
        }
        if (!soundBalance || weakParentEquity || !atLeast(cashFlow, marketCap, "0.08")
                || !atLeast(revenue, marketCap, "1")) {
            return new ValueAlertMeter.Score(0, 0, 3);
        }

        String evidence = String.format(java.util.Locale.ROOT, "営業CF利回り %.1f%% · 売上高に対する時価総額 %.2f倍",
                cashFlow.divide(marketCap, java.math.MathContext.DECIMAL64).movePointRight(2).doubleValue(),
                marketCap.divide(revenue, java.math.MathContext.DECIMAL64).doubleValue());
        var profit = facts.operatingProfit();
        var previous = facts.priorProfit();
        boolean profitable = profit != null && profit.signum() > 0;
        boolean improving = profitable && previous != null && profit.compareTo(previous) > 0;
        var priorCash = annual.onShareBasis(day, facts.priorCashFlow(), false);
        boolean sustainedCash = profitable && previous != null && previous.signum() > 0
                && atLeast(profit, previous, "0.95") && priorCash != null
                && atLeast(priorCash, marketCap, "0.20")
                && atLeast(profit, facts.revenue(), "0.10")
                && atLeast(facts.netAssets(), facts.assets(), "0.60");
        if ((improving || sustainedCash) && atLeast(profit, facts.revenue(), "0.05")
                && atLeast(facts.netAssets(), facts.assets(), "0.50")
                && atLeast(cashFlow, marketCap, "0.20") && atLeast(revenue, marketCap, "2.5")) {
            return new ValueAlertMeter.Score(93, 3, 4, evidence);
        }
        if (profitable && (previous == null || profit.compareTo(previous) >= 0)
                && atLeast(facts.netAssets(), facts.assets(), "0.40")
                && atLeast(cashFlow, marketCap, "0.14") && atLeast(revenue, marketCap, "1.5")) {
            return new ValueAlertMeter.Score(82, 2, improving ? 4 : 3, evidence);
        }
        // A firm with an operating loss can only enter the first tier with
        // both materially stronger cash generation and improving operating results.
        if (!profitable && (profit == null || previous == null || profit.compareTo(previous) <= 0
                || !atLeast(cashFlow, marketCap, "0.14"))) {
            return new ValueAlertMeter.Score(0, 0, 3);
        }
        return new ValueAlertMeter.Score(69, 1, improving ? 4 : 3, evidence);
    }

    static ValueAlertMeter.Score assessRecoverableBook(BigDecimal close, BigDecimal currentBook,
            BigDecimal priorBook, BigDecimal currentEps, BigDecimal priorEps) {
        // Require a narrowing loss and stable book value before interpreting a book discount.
        if (close.signum() <= 0 || currentBook.signum() <= 0 || priorBook.signum() <= 0
                || currentEps.signum() > 0 || priorEps.signum() >= 0
                || !atLeast(currentEps.subtract(priorEps), priorEps.abs(), "0.25")
                || !atLeast(currentBook, priorBook, "0.90")
                || !atLeast(currentBook, currentEps.abs(), "20")) return null;
        if (!atLeast(currentBook, close, "2")) return new ValueAlertMeter.Score(0, 0, 3);
        return new ValueAlertMeter.Score(65, 1, 3);
    }

    private static boolean atLeast(BigDecimal numerator, BigDecimal denominator, String minimum) {
        return numerator.compareTo(denominator.multiply(new BigDecimal(minimum))) >= 0;
    }
}
