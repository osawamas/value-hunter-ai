package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.Assert.*;

public class IntradayUsValuationTest {
    @Test public void cachesFinancialEvidenceAndRepricesUsingExistingEngine() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var period = new JSONObject().put("filed", "2026-11-11").put("end", "2026-09-30");
        var eps = new JSONObject(period.toString()).put("value", "6")
                .put("series", new JSONArray().put("6").put("4").put("3.5"));
        var cf = new JSONObject(period.toString()).put("value", "140").put("prior", "120");
        var row = new JSONObject().put("symbol", "TEST").put("exchange", "NYSE").put("cik", 1)
                .put("partial_value", true).put("share_date", "2026-09-30").put("independent_facts", new JSONObject().put("eps", eps).put("cash_flow", cf));
        var records = new JSONArray().put(row);
        var preserved = row.toString();
        var fx = new UsScreen.Fx(day.minusDays(1), 150);
        var key = UsReferenceAlerts.meterKey("NYSE", 1, "TEST");
        var before = IntradayUsValuation.evaluate(day, records, "TEST", BigDecimal.valueOf(60), fx, Map.of(), key);
        var after = IntradayUsValuation.evaluate(day, records, "TEST", BigDecimal.valueOf(39), fx, Map.of(), key);
        assertNotNull(after);
        assertTrue(after.score().confirmed() >= 2);
        assertEquals(1, ValueAlertPreview.discoveryLevel(before, after, ValueAlertMeter.DEFAULT));
        assertEquals(preserved, row.toString());
    }

    @Test public void holdsDiscontinuousOpeningAndInvalidIntradayPriceWithoutChangingShockRule() {
        assertTrue(IntradayUsValuation.comparablePrice(60, 58, 39));
        assertFalse(IntradayUsValuation.comparablePrice(60, 30, 28));
        assertFalse(IntradayUsValuation.comparablePrice(60, 58, Double.NaN));
        assertFalse(IntradayUsValuation.comparablePrice(60, 58, 65));
        assertEquals(3, IntradayWatchWorker.dropLevel(58, 39));
    }
}
