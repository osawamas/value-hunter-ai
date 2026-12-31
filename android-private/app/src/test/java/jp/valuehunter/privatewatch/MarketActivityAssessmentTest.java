package jp.valuehunter.privatewatch;

import static org.junit.Assert.*;

import java.util.List;
import java.util.TreeSet;
import org.junit.Test;

public class MarketActivityAssessmentTest {
    @Test public void marketMovementNeedsIndependentActivityBeforeEnteringTheValuationLedger() {
        var price = new MarketActivityAssessment.Price(0.85, 0.30, 0.70, 1.15, 1.10);
        var peers = List.of(0.98, 1.00, 1.02, 1.05, 1.08);
        assertEquals(MarketActivityAssessment.Status.EXPLORATION,
                MarketActivityAssessment.assess(price, peers, false, false).status());
        assertEquals(MarketActivityAssessment.Status.RELATIVE_VALUE,
                MarketActivityAssessment.assess(price, peers, true, false).status());
        assertEquals(MarketActivityAssessment.Status.UNKNOWN,
                MarketActivityAssessment.assess(price, peers, true, true).status());
        assertEquals(MarketActivityAssessment.Status.EXPLORATION,
                MarketActivityAssessment.assess(price, List.of(1.04), true, false).status());
        var premium = new MarketActivityAssessment.Price(1.3, 0.93, 0.97, 1.06, null);
        assertEquals(MarketActivityAssessment.Status.NON_MATCH,
                MarketActivityAssessment.assess(premium,
                        List.of(0.98, 1.00, 1.02, 1.05, 1.08, 0.98, 1.00, 1.02, 1.05, 1.08),
                        true, false).status());
    }

    @Test public void onlyIndependentRecentActivityCanPromoteResilientPriceEvidence() {
        var day = java.time.LocalDate.of(2026, 11, 27);
        var one = new MarketActivityAssessment.Event("patent", "filing1", day.minusDays(10), 3);
        var sameFiling = new MarketActivityAssessment.Event("expansion", "filing1", day.minusDays(10), 3);
        var repeatedCategory = new MarketActivityAssessment.Event("patent", "filing2", day.minusDays(11), 3);
        var otherCategory = new MarketActivityAssessment.Event("expansion", "filing3", day.minusDays(11), 3);
        assertFalse(MarketActivityAssessment.evidence(List.of(one, sameFiling, repeatedCategory), day).qualifying());
        var evidence = MarketActivityAssessment.evidence(List.of(one, otherCategory), day);
        assertTrue(evidence.qualifying());
        assertEquals(2, evidence.families());
        var price = new MarketActivityAssessment.Price(0.89, 0.50, 0.80, 1.032, null, 0.73);
        var peers = List.of(0.99, 1.00, 1.01, 1.03, 1.11);
        assertEquals(MarketActivityAssessment.Status.EXPLORATION,
                MarketActivityAssessment.assess(price, peers, MarketActivityAssessment.Activity.EMPTY, false).status());
        assertEquals(MarketActivityAssessment.Status.RELATIVE_VALUE,
                MarketActivityAssessment.assess(price, peers, evidence, false).status());
        assertEquals(MarketActivityAssessment.Status.UNKNOWN,
                MarketActivityAssessment.assess(price, peers, evidence, true).status());
    }

    @Test public void explorationIsBoundedAndReproducible() {
        var universe = new TreeSet<String>();
        for (int i = 0; i < 100; i++) universe.add(Integer.toString(i));
        var sample = MarketActivityAssessment.explore(universe, 85);
        assertEquals(64, sample.size());
        assertEquals(64, new TreeSet<>(sample).size());
        assertEquals(sample, MarketActivityAssessment.explore(universe, 85));
        assertNotEquals(sample, MarketActivityAssessment.explore(universe, 86));
    }
}
