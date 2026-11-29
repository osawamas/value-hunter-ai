package jp.valuehunter.privatewatch;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;
public class PriceFirstDiscoveryTest {
    @Test public void separatesExplorationEvidenceAndAdverseRisk() {
        var cheap = new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS,82,85,true);
        var expensive = new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS,30,85,true);
        var positive = new MarketActivityAssessment.Activity(5,2,2,true,1);
        var empty = MarketActivityAssessment.Activity.EMPTY;
        assertEquals(PriceFirstDiscovery.Status.PRICE_ONLY,PriceFirstDiscovery.classify(true,List.of(),empty,false));
        assertEquals(PriceFirstDiscovery.Status.CONTRADICTION,PriceFirstDiscovery.classify(true,List.of(cheap),empty,false));
        assertEquals(PriceFirstDiscovery.Status.TRANSFORMATION,PriceFirstDiscovery.classify(true,List.of(),positive,false));
        assertEquals(PriceFirstDiscovery.Status.BOTH,PriceFirstDiscovery.classify(true,List.of(cheap),positive,false));
        assertEquals(PriceFirstDiscovery.Status.ADVERSE,PriceFirstDiscovery.classify(true,List.of(cheap),positive,true));
        assertEquals(PriceFirstDiscovery.Status.MIXED,PriceFirstDiscovery.classify(true,List.of(cheap,expensive),positive,false));
        assertEquals(PriceFirstDiscovery.Status.NO_SHOCK,PriceFirstDiscovery.classify(false,List.of(cheap),positive,false));
    }
}
