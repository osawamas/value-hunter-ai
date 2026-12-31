package jp.valuehunter.privatewatch;

import org.json.JSONObject;
import org.junit.Test;
import java.time.*;
import java.util.Set;

import static org.junit.Assert.*;

public class IntradayMarketDataTest {
    @Test public void stockdioMatchesColumnsDatesAndOfficialCodes() throws Exception {
        var payload = new JSONObject("""
            {"status":{"code":0},"data":{"prices":{"columns":["price","date","symbol"],"values":[
            [100,"2026-12-18T02:20:00Z","123A"],
            [110,"2026-12-18T02:30:00Z","7203"],
            [111,"2026-12-18T02:29:00Z","7203"],
            [120,"2026-12-18T03:31:00Z","9984"],
            [130,"2026-12-17T02:30:00Z","8306"],
            [0,"2026-12-18T02:30:00Z","6758"],
            [200,"2026-12-18T02:30:00Z","ETF"]
            ]}}}""");
        var parsed = IntradayMarketData.stockdio(payload, LocalDate.of(2026,12,18),
                Set.of("123A","7203","9984","8306","6758"));
        assertEquals(Set.of("123A"), parsed.quotes().keySet());
        assertEquals(1, parsed.stale());
        assertEquals(1, parsed.outsideSession());
        assertEquals(1, parsed.duplicate());
        assertEquals(1, parsed.invalid());
    }

    @Test public void lunchAndShortTradingDayBounds() {
        var friday = LocalDate.of(2026,12,18);
        assertTrue(IntradayWatchWorker.lunchWindow(friday.atTime(12,25).atZone(IntradayMarketData.TOKYO)));
        assertFalse(IntradayWatchWorker.lunchWindow(friday.atTime(12,30).atZone(IntradayMarketData.TOKYO)));
        assertFalse(IntradayWatchWorker.lunchWindow(friday.plusDays(1).atTime(12,0).atZone(IntradayMarketData.TOKYO)));
        assertEquals(LocalTime.of(13,0), IntradayMarketData.usClose(LocalDate.of(2026,11,27)));
        assertEquals(3, IntradayWatchWorker.dropLevel(100, 83));
        assertEquals(0, IntradayWatchWorker.dropLevel(100, 95));
    }

    @Test public void stockdioAfternoonRejectsMorningAndOtherTradingDays() throws Exception {
        var day = LocalDate.of(2026, 12, 17);
        var payload = new JSONObject("""
            {"status":{"code":0},"data":{"prices":{"columns":["symbol","date","price"],"values":[
            ["7203","2026-12-17T06:30:00Z",110],
            ["9984","2026-12-17T02:30:00Z",120],
            ["8306","2026-12-16T06:30:00Z",130],
            ["6758","2026-12-17T06:31:00Z",140]
            ]}}}""");
        var result = IntradayMarketData.stockdio(payload, day, Set.of("7203", "9984", "8306", "6758"), true);
        assertEquals(Set.of("7203"), result.quotes().keySet());
        assertEquals(2, result.outsideSession());
        assertEquals(1, result.stale());
        assertTrue(IntradayWatchWorker.afternoonWindow(day.atTime(16, 0).atZone(IntradayMarketData.TOKYO)));
        assertTrue(IntradayWatchWorker.afternoonWindow(day.atTime(16, 40).atZone(IntradayMarketData.TOKYO)));
    }

    @Test public void historicalCloseSurvivesListingChangeButNeverPassesOffOldDate() throws Exception {
        var day = LocalDate.of(2026, 12, 23);
        var price = new java.math.BigDecimal("100");
        var original = new JpxStockUniverse(day, Set.of("7203", "8306"));
        var later = new JpxStockUniverse(day.plusDays(1), Set.of("7203", "9984"));
        var report = new JpxDailyCheck.Report(day, "JPX",
                java.util.Map.of("7203", new JpxCloseTable.Sessions(null, price),
                        "8306", new JpxCloseTable.Sessions(null, price)), Set.of(), "official", original);
        var encoded = JpxQuoteCache.encode(report);
        var earlier = JpxQuoteCache.restoreHistorical(encoded, day, later);
        assertEquals(Set.of("7203"), earlier.quotes().keySet());
        assertNull(JpxQuoteCache.restoreHistorical(encoded, day.plusDays(1), later));
        assertNull(JpxQuoteCache.restoreHistorical(encoded.put("sha256", "bad"), day, later));
        assertTrue(IntradayWatchWorker.afternoonWindow(day.atTime(22, 20).atZone(IntradayMarketData.TOKYO)));
        assertFalse(IntradayWatchWorker.afternoonWindow(day.plusDays(1).atStartOfDay(IntradayMarketData.TOKYO)));
    }

    @Test public void rechecksSavedMorningAfterRightsPublicationWithoutReusingYesterday() {
        var day = LocalDate.of(2026, 12, 24);
        var noon = day.atTime(12, 20).atZone(IntradayMarketData.TOKYO);
        var afternoon = day.atTime(14, 45).atZone(IntradayMarketData.TOKYO);
        var date = day.toString();
        assertFalse(IntradayWatchWorker.lunchRecheckDue(noon, date, "", 0));
        assertTrue(IntradayWatchWorker.lunchRecheckDue(afternoon, date, "", 0));
        assertFalse(IntradayWatchWorker.lunchRecheckDue(afternoon, date, date, 0));
        assertFalse(IntradayWatchWorker.lunchRecheckDue(afternoon.plusDays(1), date, "", 0));
        assertFalse(IntradayWatchWorker.lunchRecheckDue(afternoon.plusMinutes(59), date, "",
                afternoon.toInstant().toEpochMilli()));
        assertTrue(IntradayWatchWorker.lunchRecheckDue(afternoon.plusHours(1), date, "",
                afternoon.toInstant().toEpochMilli()));
    }

    @Test public void morningFallbackIsNotAnOfficialAfternoonPrice() {
        var report = new JpxDailyCheck.Report(LocalDate.of(2026,12,18), "JPX",
                java.util.Map.of("7203", new JpxCloseTable.Sessions(new java.math.BigDecimal("100"), null)), Set.of());
        assertTrue(JpxWatchWorker.officialAfternoon(report).quotes().isEmpty());
    }

    @Test public void iexCompleteBatchesDoNotConfuseEmptyBarsWithAPartialNetworkFailure() throws Exception {
        var runs = new org.json.JSONArray();
        for (int i = 0; i < 6; i++) runs.put(new JSONObject().put("failure", "")
                .put("uncollected", new org.json.JSONArray()).put("no_bar_symbols", new org.json.JSONArray().put("EMPTY"))
                .put("unusable_bar_symbols", new org.json.JSONArray().put("INVALID")));
        runs.put(new JSONObject().put("failure", "NoRouteToHostException")
                .put("uncollected", new org.json.JSONArray().put(1)).put("no_bar_symbols", new org.json.JSONArray().put("OFFLINE")));
        var counts = IntradayWatchWorker.missingObservations(java.util.List.of("EMPTY", "INVALID", "OFFLINE", "SEEN"),
                Set.of("SEEN"), java.util.Map.of("EMPTY", "NYSE"), runs);
        assertEquals(6, counts.getInt("complete_runs_retained"));
        var symbols = counts.getJSONObject("symbols");
        assertEquals("no_bar_in_all_retained_complete_runs", symbols.getJSONArray("EMPTY").getString(0));
        assertEquals("returned_unusable_bar", symbols.getJSONArray("INVALID").getString(0));
        assertEquals("incomplete_or_unclassified", symbols.getJSONArray("OFFLINE").getString(0));
        assertFalse(symbols.has("SEEN"));
    }

    @Test public void closingPrecisionIsOnlyADiagnosticAndNeverMasksAnEarlyTrade() {
        var official = new java.math.BigDecimal("100.3");
        var floating = new java.math.BigDecimal("100.30000000000001");
        assertEquals("trade_before_close", IntradayWatchWorker.jpxPriceDifference(LocalTime.of(15, 29), floating, official));
        assertEquals("numeric_representation_candidate",
                IntradayWatchWorker.jpxPriceDifference(LocalTime.of(15, 30), floating, official));
        assertEquals("closing_timestamp_price_difference", IntradayWatchWorker.jpxPriceDifference(
                LocalTime.of(15, 30), new java.math.BigDecimal("100.4"), official));
    }
}
