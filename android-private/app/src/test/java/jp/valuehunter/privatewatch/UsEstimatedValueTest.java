package jp.valuehunter.privatewatch;

import static org.junit.Assert.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

public class UsEstimatedValueTest {
    private static final LocalDate DAY = LocalDate.parse("2026-12-03");
    private static final BigDecimal FX = BigDecimal.valueOf(150);

    @Test public void priceOnlyIsReferenceAndCannotAlert() throws Exception {
        var market = new MarketActivityAssessment.Assessment(MarketActivityAssessment.Status.EXPLORATION, 72, 44, true);
        var item = UsEstimatedValue.candidate("PRICE", BigDecimal.TEN, FX, DAY, new JSONObject(), market,
                MarketActivityAssessment.Activity.EMPTY, false);
        assertEquals("price", item.getString("route"));
        assertFalse(item.getBoolean("alert"));
        assertTrue(UsEstimatedValue.detail(item).contains("株価分析による推定"));
    }

    @Test public void supportedFinancialDiscountRespectsBudgetAndRisk() throws Exception {
        var evidence = new JSONObject().put("metrics", new JSONObject()
                .put("book_value", new JSONObject().put("direction", "cheap").put("multiple", .45)));
        var market = new MarketActivityAssessment.Assessment(MarketActivityAssessment.Status.EXPLORATION, 72, 44, true);
        var one = UsEstimatedValue.candidate("ONE", BigDecimal.TEN, FX, DAY, evidence, market,
                MarketActivityAssessment.Activity.EMPTY, false);
        var hundred = UsEstimatedValue.candidate("LOT", BigDecimal.ONE, FX, DAY, evidence, market,
                MarketActivityAssessment.Activity.EMPTY, false);
        var outside = UsEstimatedValue.candidate("OUT", BigDecimal.valueOf(1000), FX, DAY, evidence, market,
                MarketActivityAssessment.Activity.EMPTY, false);
        assertTrue(one.getBoolean("alert"));
        assertEquals(1, one.getInt("quantity"));
        assertFalse(outside.getBoolean("alert"));
        var ordered = new ArrayList<>(List.of(one, outside, hundred));
        UsEstimatedValue.sort(ordered);
        assertEquals("LOT", ordered.get(0).getString("symbol"));
        evidence.put("risk", new JSONObject().put("financial_hold", true));
        assertNull(UsEstimatedValue.candidate("HELD", BigDecimal.ONE, FX, DAY, evidence, market,
                MarketActivityAssessment.Activity.EMPTY, false));
    }
}
