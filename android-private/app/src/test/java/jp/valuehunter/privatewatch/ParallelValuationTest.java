package jp.valuehunter.privatewatch;

import static org.junit.Assert.*;
import java.util.List;
import org.junit.Test;

public class ParallelValuationTest {
    @Test public void annualEarningsAnchorDoesNotRequireBookOrCashFlow() {
        var inputs = new java.util.ArrayList<ParallelValuation.Evidence>();
        ParallelValuation.earnings(inputs, new java.math.BigDecimal("8"), new java.math.BigDecimal("1"), 85);
        assertEquals(1, inputs.size());
        assertNull(ParallelValuation.evaluate(inputs, false, ParallelValuation.Model.HYBRID).score());
        inputs.add(new ParallelValuation.Evidence(ParallelValuation.Origin.PRICE_SERIES, 69, 72, true));
        assertNotNull(ParallelValuation.evaluate(inputs, false, ParallelValuation.Model.HYBRID).score());
        assertNull(ParallelValuation.evaluate(inputs, true, ParallelValuation.Model.HYBRID).score());
        var invalid = new java.util.ArrayList<ParallelValuation.Evidence>();
        ParallelValuation.earnings(invalid, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO, 85);
        assertTrue(invalid.isEmpty());
    }

    @Test public void priceAndFinanceAreSufficientWithoutActivityOrPeers() {
        var finance = new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS, 88, 89, true);
        var market = new ParallelValuation.Evidence(ParallelValuation.Origin.PRICE_SERIES, 77, 77, true);
        var result = ParallelValuation.evaluate(List.of(finance, market), false, ParallelValuation.Model.WEIGHTED);
        assertNotNull(result.score());
        assertEquals(2, result.score().level(ValueAlertMeter.DEFAULT));
    }

    @Test public void duplicatePriceEvidenceAndConflictingAnchorsCannotPromote() {
        var market = new ParallelValuation.Evidence(ParallelValuation.Origin.PRICE_SERIES, 85, 80, true);
        var peer = new ParallelValuation.Evidence(ParallelValuation.Origin.PRICE_SERIES, 83, 79, true);
        var expensive = new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS, 35, 90, true);
        assertNull(ParallelValuation.evaluate(List.of(market, peer), false, ParallelValuation.Model.WEIGHTED).score());
        var conflict = ParallelValuation.evaluate(List.of(market, expensive), false, ParallelValuation.Model.WEIGHTED);
        assertTrue(conflict.conflict());
        assertNull(conflict.score());
    }

    @Test public void hybridCanUseAHighReliabilityAnchorWithoutTreatingModelVotesAsNewEvidence() {
        var anchor = new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS, 66, 95, true);
        var support = new ParallelValuation.Evidence(ParallelValuation.Origin.PRICE_SERIES, 49, 72, false);
        var inputs = List.of(anchor, support);
        assertNull(ParallelValuation.evaluate(inputs, false, ParallelValuation.Model.WEIGHTED).score());
        var hybrid = ParallelValuation.evaluate(inputs, false, ParallelValuation.Model.HYBRID);
        assertEquals(1, hybrid.score().level(ValueAlertMeter.DEFAULT));
        assertEquals(2, hybrid.sources());
        assertNull(ParallelValuation.evaluate(List.of(anchor), false, ParallelValuation.Model.HYBRID).score());
    }

    @Test public void highestTierRequiresIndependentAnchorsAndStrongConfidence() {
        var finance = new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS, 94, 89, true);
        var market = new ParallelValuation.Evidence(ParallelValuation.Origin.PRICE_SERIES, 89, 77, true);
        var activity = new ParallelValuation.Evidence(ParallelValuation.Origin.ISSUER_ACTIVITY, 76, 85, false);
        var result = ParallelValuation.evaluate(List.of(finance, market, activity), false, ParallelValuation.Model.WEIGHTED);
        assertNotNull(result.score());
        assertEquals(3, result.score().level(ValueAlertMeter.DEFAULT));
        assertEquals(3, ParallelValuation.evaluate(List.of(finance, market), false, ParallelValuation.Model.WEIGHTED)
                .score().level(ValueAlertMeter.DEFAULT));
        assertNull(ParallelValuation.evaluate(List.of(finance, market, activity), true, ParallelValuation.Model.WEIGHTED).score());
    }
}
