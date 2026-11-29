package jp.valuehunter.privatewatch;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;
public class PriceFirstDiscoveryTest {
    @Test public void distinguishesMarketWideDeclinesFromRelativeUnderperformance() throws Exception {
        var shock = new org.json.JSONObject().put("shock",true).put("one_day","-0.08").put("five_day","-0.10");
        assertEquals(PriceFirstDiscovery.MarketContext.UNKNOWN,PriceFirstDiscovery.marketContext(shock));
        shock.put("benchmark_one_day","-0.01").put("benchmark_five_day","-0.02");
        assertEquals(PriceFirstDiscovery.MarketContext.STOCK_SPECIFIC,PriceFirstDiscovery.marketContext(shock));
        shock.put("benchmark_one_day","-0.07").put("benchmark_five_day","-0.09");
        assertEquals(PriceFirstDiscovery.MarketContext.BROAD_DECLINE,PriceFirstDiscovery.marketContext(shock));
        shock.put("benchmark_one_day","-1");
        assertEquals(PriceFirstDiscovery.MarketContext.UNKNOWN,PriceFirstDiscovery.marketContext(shock));
    }
    @Test public void opportunitiesDoNotRequireAnAcuteDecline() {
        var cheap = new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS,82,85,true);
        var market = new ParallelValuation.Evidence(ParallelValuation.Origin.PRICE_SERIES,78,75,true);
        var expensive = new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS,30,85,true);
        var positive = new MarketActivityAssessment.Activity(5,2,2,true,1);
        var empty = MarketActivityAssessment.Activity.EMPTY;
        assertEquals(PriceFirstDiscovery.Opportunity.FINANCIAL_VALUE,PriceFirstDiscovery.opportunity(false,List.of(cheap),empty,false));
        assertEquals(PriceFirstDiscovery.Opportunity.MARKET_VALUE,PriceFirstDiscovery.opportunity(false,List.of(market),empty,false));
        assertEquals(PriceFirstDiscovery.Opportunity.ISSUER_CHANGE,PriceFirstDiscovery.opportunity(false,List.of(),positive,false));
        assertEquals(PriceFirstDiscovery.Opportunity.MULTIPLE_EVIDENCE,PriceFirstDiscovery.opportunity(false,List.of(cheap,market),empty,false));
        assertEquals(PriceFirstDiscovery.Opportunity.MIXED,PriceFirstDiscovery.opportunity(false,List.of(expensive,market),empty,false));
        assertEquals(PriceFirstDiscovery.Opportunity.ADVERSE,PriceFirstDiscovery.opportunity(false,List.of(cheap),positive,true));
        assertEquals(PriceFirstDiscovery.Opportunity.PRICE_SHOCK_ONLY,PriceFirstDiscovery.opportunity(true,List.of(),empty,false));
        assertEquals(PriceFirstDiscovery.Opportunity.NONE,PriceFirstDiscovery.opportunity(false,List.of(),empty,false));
    }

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
