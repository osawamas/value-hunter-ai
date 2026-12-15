package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class UsProgressiveLedgerTest {
    @Test public void olderCheckpointReplaysEvenWithoutNewFinancialRows() throws Exception {
        var version = UsDeviceFinancials.ASSESSMENT_COUNT_VERSION;
        var scan = new JSONObject().put("progressive_ledger", new JSONObject())
                .put("progressive_evaluated", 3419).put("progressive_engine", version - 1);
        assertTrue(UsSecFinanceWorker.shouldEvaluateProgressive(scan, 3419));
        assertFalse(UsSecFinanceWorker.shouldEvaluateProgressive(scan, 0));
        scan.put("progressive_engine", version);
        assertTrue(UsSecFinanceWorker.shouldEvaluateProgressive(scan, 3419));
        scan.put("progressive_pool_version", 1);
        assertFalse(UsSecFinanceWorker.shouldEvaluateProgressive(scan, 3419));
        assertFalse(UsSecFinanceWorker.shouldEvaluateProgressive(scan, 3519));
        assertTrue(UsSecFinanceWorker.shouldEvaluateProgressive(scan, 3719));
        assertTrue(UsSecFinanceWorker.shouldEvaluateProgressive(scan, 3400));
    }

    private JSONObject ledger(String symbol, String hash, int points) throws JSONException {
        var row = new JSONObject().put("symbol", symbol);
        var screen = new JSONObject().put("observations", new JSONArray().put(row))
                .put("meter_rows", new JSONObject().put(symbol, new JSONArray().put(points)));
        return new JSONObject().put("trading_date_et", "2026-12-10").put("close_provider", "test")
                .put("close_sha256", hash).put("reference_screen", screen);
    }

    @Test public void retainsPriorRowsAndUpdatesOnlyTheMatchingSymbol() throws Exception {
        var first = UsSecFinanceWorker.mergeProgressive(null, ledger("AAA", "same", 60));
        var second = UsSecFinanceWorker.mergeProgressive(first, ledger("BBB", "same", 72));
        var third = UsSecFinanceWorker.mergeProgressive(second, ledger("AAA", "same", 50));
        var screen = third.getJSONObject("reference_screen");
        assertTrue(third.getBoolean("progressive"));
        assertEquals(2, screen.getJSONArray("observations").length());
        assertEquals(50, screen.getJSONObject("meter_rows").getJSONArray("AAA").getInt(0));
        assertEquals(72, screen.getJSONObject("meter_rows").getJSONArray("BBB").getInt(0));
        assertFalse(screen.getJSONObject("meter_rows").has("UNPROCESSED"));
    }

    @Test public void homeCoverageIncludesOnlyMatchedProgressiveObservations() throws Exception {
        String hash = "a".repeat(64);
        var active = ledger("AAA", hash, 60);
        var row = active.getJSONObject("reference_screen").getJSONArray("observations").getJSONObject(0);
        row.put("exchange", "NYSE").put("cik", 1).put("quantity", 1).put("status", "outside_valuation");
        active.getJSONObject("reference_screen").put("provider", UsDoltCloses.SOURCE).put("close_sha256", hash)
                .put("fx_date", "2026-12-10");
        var scan = new JSONObject().put("day", "2026-12-10").put("coverage_listing_date", "2026-12-10")
                .put("hash", hash).put("coverage_symbols", new JSONArray().put("AAA").put("BBB"))
                .put("results", new JSONArray()).put("targets", new JSONArray())
                .put("progressive_ledger", active);
        var scope = java.util.Set.of("AAA", "BBB");
        assertEquals(1, UsSecFinanceWorker.coverage(scan, scope).assessed());
        scan.put("hash", "revised");
        assertEquals(0, UsSecFinanceWorker.coverage(scan, scope).assessed());
    }

    @Test public void fullPoolReplacementRemovesInvalidatedObservations() throws Exception {
        var first = UsSecFinanceWorker.mergeProgressive(null, ledger("AAA", "same", 60));
        var replacement = UsSecFinanceWorker.mergeProgressive(null, ledger("BBB", "same", 72));
        var screen = replacement.getJSONObject("reference_screen");
        assertEquals(1, screen.getJSONArray("observations").length());
        assertFalse(screen.getJSONObject("meter_rows").has("AAA"));
        assertTrue(screen.getJSONObject("meter_rows").has("BBB"));
        assertTrue(first.getJSONObject("reference_screen").getJSONObject("meter_rows").has("AAA"));
    }

    @Test public void refusesToMergeDifferentQuoteRevisions() throws Exception {
        assertThrows(JSONException.class, () -> UsSecFinanceWorker.mergeProgressive(
                ledger("AAA", "old", 60), ledger("BBB", "new", 72)));
    }
}
