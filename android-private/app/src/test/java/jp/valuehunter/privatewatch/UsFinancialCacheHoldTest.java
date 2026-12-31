package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.time.LocalDate;
import java.util.Set;
import static org.junit.Assert.*;

public final class UsFinancialCacheHoldTest {
    private static JSONObject target(String symbol, int cik) throws Exception {
        return new JSONObject().put("symbol", symbol).put("cik", cik).put("exchange", "Nasdaq");
    }

    private static JSONObject cached(String symbol, int cik, boolean partial) throws Exception {
        return target(symbol, cik).put("partial_value", partial)
                .put("equity_date", "2026-09-30").put("filed", "2026-11-15")
                .put("meter_balance", JSONObject.NULL)
                .put("meter_evidence_version", UsDeviceFinancials.METER_EVIDENCE_VERSION);
    }

    @Test public void keepsOnlyHoldReasonsForReusedPartialRows() throws Exception {
        var old = new JSONObject().put("day", "2026-12-09").put("full_refresh_day", "2026-12-07")
                .put("results", new JSONArray()
                        .put(cached("AAA", 1, true))
                        .put(cached("BBB", 2, true).put("strict_hold", "annual_profit_unconfirmed"))
                        .put(cached("CCC", 3, false))
                        .put(cached("DDD", 4, true))
                        .put(cached("EEE", 5, true)))
                .put("fetch_holds", new JSONObject()
                        .put("AAA", "parent_equity_missing")
                        .put("CCC", "obsolete")
                        .put("DDD", "shares_for_filing_missing")
                        .put("EEE", "parent_equity_missing"));
        var targets = new JSONArray().put(target("AAA", 1)).put(target("BBB", 2))
                .put(target("CCC", 3)).put(target("DDD", 4));
        var next = UsDeviceFinancials.startScan("hash", LocalDate.of(2026, 12, 9), targets, old, Set.of(4));
        assertEquals(3, next.getInt("reused"));
        assertEquals(1, next.getJSONArray("targets").length());
        var holds = next.getJSONObject("fetch_holds");
        assertEquals(2, holds.length());
        assertEquals("parent_equity_missing", holds.getString("AAA"));
        assertEquals("annual_profit_unconfirmed", holds.getString("BBB"));
        assertFalse(holds.has("CCC"));
        assertFalse(holds.has("DDD"));
        assertFalse(holds.has("EEE"));
    }

    @Test public void newSessionAndLegacyCacheRefreshPartialRowsWithoutRebuildingCompleteRows() throws Exception {
        var old = new JSONObject().put("full_refresh_day", "2026-12-07")
                .put("results", new JSONArray().put(cached("AAA", 1, true))
                        .put(cached("BBB", 2, false)).put(cached("CCC", 3, false)));
        var targets = new JSONArray().put(target("AAA", 1)).put(target("BBB", 2))
                .put(target("CCC", 30));
        var day = LocalDate.of(2026, 12, 9);
        for (String previousDay : new String[]{"", "2026-12-08"}) {
            if (!previousDay.isEmpty()) old.put("day", previousDay);
            var scan = UsDeviceFinancials.startScan("hash", day, targets, old, Set.of());
            boolean dated = !previousDay.isEmpty();
            assertEquals(dated ? 2 : 1, scan.getInt("reused"));
            assertEquals(dated ? "AAA" : "BBB", scan.getJSONArray("results").getJSONObject(0).getString("symbol"));
            assertEquals(dated ? 1 : 2, scan.getJSONArray("targets").length());
            assertEquals(dated ? "CCC" : "AAA", scan.getJSONArray("targets").getJSONObject(0).getString("symbol"));
            assertEquals(dated ? 1 : 0, scan.getJSONObject("fetch_holds").length());
            if (dated) {
                assertEquals(day.toString(), scan.getJSONArray("results").getJSONObject(0).getString("partial_reuse_day"));
                var next = UsDeviceFinancials.startScan("next", day.plusDays(1), targets, scan, Set.of());
                assertEquals(1, next.getInt("reused"));
                assertEquals("AAA", next.getJSONArray("targets").getJSONObject(0).getString("symbol"));
            }
        }
    }

    @Test public void scopedReasonsPreserveSpecificPartialFinancialBarriers() throws Exception {
        var price = java.math.BigDecimal.TEN;
        var partial = new JSONObject().put("partial_value", true)
                .put("strict_hold", "parent_equity_missing");
        var holds = new JSONObject().put("AAA", "shares_for_filing_missing");
        assertEquals("shares_for_filing_missing",
                UsDeviceFinancials.scopedHoldReason("AAA", price, partial, Set.of(), holds));
        assertEquals("parent_equity_missing",
                UsDeviceFinancials.scopedHoldReason("AAA", price, partial, Set.of(), null));
        assertEquals("split_hold",
                UsDeviceFinancials.scopedHoldReason("AAA", price, partial, Set.of("AAA"), holds));
        assertEquals("missing_close",
                UsDeviceFinancials.scopedHoldReason("AAA", null, partial, Set.of("AAA"), holds));
        assertEquals("financial_or_identity_unavailable",
                UsDeviceFinancials.scopedHoldReason("AAA", price, null, Set.of(), null));
        assertEquals("insufficient_valuation_evidence",
                UsDeviceFinancials.scopedHoldReason("AAA", price, new JSONObject(), Set.of(), holds));
    }

    @Test public void freshScanStartsWithEmptyHoldReasons() throws Exception {
        var next = UsDeviceFinancials.startScan("hash", LocalDate.of(2026, 12, 9),
                new JSONArray().put(target("AAA", 1)), null, null);
        assertEquals(0, next.getJSONObject("fetch_holds").length());
        assertEquals(0, next.getInt("reused"));
    }
}
