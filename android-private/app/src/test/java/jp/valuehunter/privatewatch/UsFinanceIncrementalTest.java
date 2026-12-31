package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.time.LocalDate;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public class UsFinanceIncrementalTest {
    private static final LocalDate OLD = LocalDate.of(2026, 11, 16);
    private static final LocalDate NEXT = OLD.plusDays(1);

    @Test public void includesEarlierCorrectionsAndRejectsAnIncompleteIndex() throws Exception {
        String index = """
                Last Data Received: Nov 16, 2026
                CIK|Company Name|Form Type|Date Filed|File Name
                ------
                12|One|10-Q|20261116|edgar/data/12/0000000012-26-000001.txt
                34|Two|8-K|2026-11-13|edgar/data/34/0000000034-26-000001.txt
                """;
        assertEquals(Set.of(12, 34), UsSecFilingIndex.issuers(index, OLD));
        assertThrows(JSONException.class, () -> UsSecFilingIndex.issuers(index, NEXT));
        assertThrows(JSONException.class, () -> UsSecFilingIndex.issuers(index + "34|Two|8-K", OLD));
        assertEquals("https://www.sec.gov/Archives/edgar/daily-index/2027/QTR1/master.20270104.idx",
                UsSecFilingIndex.address(LocalDate.of(2027, 1, 4)));
    }

    @Test public void refreshesChangedExpiredAndRemappedIssuers() throws Exception {
        var prior = new JSONArray().put(cached("UNCHANGED", 1, OLD.minusDays(10)))
                .put(cached("CHANGED", 2, OLD.minusDays(10)))
                .put(cached("EXPIRED", 3, OLD.minusDays(150)))
                .put(cached("REMAPPED", 4, OLD.minusDays(10)));
        var previous = new JSONObject().put("day", OLD.toString()).put("full_refresh_day", OLD.toString())
                .put("targets", new JSONArray().put(target("UNCHANGED", 1)).put(target("CHANGED", 2))
                        .put(target("EXPIRED", 3)).put(target("REMAPPED", 4)))
                .put("cursor", 4).put("results", prior);
        var targets = new JSONArray().put(target("UNCHANGED", 1)).put(target("CHANGED", 2))
                .put(target("EXPIRED", 3)).put(target("REMAPPED", 5)).put(target("NEW", 6));

        assertEquals(OLD, UsDeviceFinancials.reuseFrom(previous, NEXT));
        var incremental = UsDeviceFinancials.startScan("hash", NEXT, targets, previous, Set.of(2));
        assertEquals(1, incremental.getInt("reused"));
        assertEquals("UNCHANGED", incremental.getJSONArray("results").getJSONObject(0).getString("symbol"));
        assertEquals(4, incremental.getJSONArray("targets").length());
        assertEquals(OLD.toString(), incremental.getString("full_refresh_day"));

        var full = UsDeviceFinancials.startScan("hash", NEXT, targets, previous, null);
        assertEquals(0, full.getInt("reused"));
        assertEquals(5, full.getJSONArray("targets").length());
        assertEquals(NEXT.toString(), full.getString("full_refresh_day"));
        assertNull(UsDeviceFinancials.reuseFrom(previous, OLD.plusDays(7)));
        previous.put("targets", targets);
        assertEquals(OLD, UsDeviceFinancials.reuseFrom(previous, NEXT));
        previous.put("cursor", 3);
        assertNull(UsDeviceFinancials.reuseFrom(previous, NEXT));
    }

    @Test public void evidenceSurvivesQuoteRolloverWithoutCertifyingAnUnverifiedFilingDay() throws Exception {
        var from = LocalDate.of(2026, 12, 24);
        var next = LocalDate.of(2026, 12, 28);
        var targets = new JSONArray().put(target("KEEP", 1)).put(target("CORRECTION", 2));
        var scan = new JSONObject().put("day", from.toString()).put("full_refresh_day", from.toString())
                .put("hash", "old-close-hash").put("cursor", 2).put("targets", targets)
                .put("ledger", new JSONObject().put("old_rate", 1980))
                .put("results", new JSONArray().put(cached("KEEP", 1, from.minusDays(40)))
                        .put(cached("CORRECTION", 2, from.minusDays(40))));
        var retained = UsSecEvidenceStore.snapshot(scan, from);
        org.junit.Assert.assertFalse(retained.has("hash"));
        org.junit.Assert.assertFalse(retained.has("ledger"));
        assertEquals(2, retained.getInt("reused"));
        var coverage = new java.util.HashMap<LocalDate, Set<Integer>>();
        coverage.put(from, Set.of(22));
        var unconfirmed = UsSecEvidenceStore.changes(from, next, coverage);
        assertNull(unconfirmed);
        assertEquals(0, UsDeviceFinancials.startScan("new-quote-hash", next, targets, retained, unconfirmed).getInt("reused"));
        coverage.put(next, Set.of(2));
        var confirmed = UsSecEvidenceStore.changes(from, next, coverage);
        var rebuilt = UsDeviceFinancials.startScan("new-quote-hash", next, targets, retained, confirmed);
        assertEquals(1, rebuilt.getInt("reused"));
        assertEquals("CORRECTION", rebuilt.getJSONArray("targets").getJSONObject(0).getString("symbol"));
        assertEquals(2, retained.getJSONArray("results").length());
    }

    @Test public void filingCalendarUsesFederalClosuresIndependentlyOfMarkets() {
        var christmas = LocalDate.of(2026, 12, 25);
        var goodFriday = LocalDate.of(2026, 4, 3);
        var federalOctoberHoliday = LocalDate.of(2026, 10, 12);
        org.junit.Assert.assertFalse(UsSecFilingIndex.filingDay(christmas));
        org.junit.Assert.assertFalse(UsSecFilingIndex.filingDay(LocalDate.of(2027, 12, 24)));
        org.junit.Assert.assertFalse(UsSecFilingIndex.filingDay(LocalDate.of(2027, 12, 31)));
        org.junit.Assert.assertFalse(UsDailyCloses.tradingDay(goodFriday));
        org.junit.Assert.assertTrue(UsSecFilingIndex.filingDay(goodFriday));
        org.junit.Assert.assertTrue(UsDailyCloses.tradingDay(federalOctoberHoliday));
        org.junit.Assert.assertFalse(UsSecFilingIndex.filingDay(federalOctoberHoliday));
    }

    @Test public void sameDayReceiptChangesWhenEvidenceOrNotificationSettingsChange() throws Exception {
        var day = OLD;
        var evidence = new JSONObject().put("observations", new JSONObject().put("TEST", 1));
        String first = UsDailyWorker.financialScreenReceipt(
                day, "dolt", "hash", evidence, true, "", true, true, 0, 0);
        assertEquals(first, UsDailyWorker.financialScreenReceipt(
                day, "dolt", "hash", evidence, true, "", true, true, 0, 0));
        org.junit.Assert.assertNotEquals(first, UsDailyWorker.financialScreenReceipt(
                day, "dolt", "hash", evidence, false, "", true, true, 0, 0));
        org.junit.Assert.assertNotEquals(first, UsDailyWorker.financialScreenReceipt(
                day, "dolt", "hash", evidence, true, "", true, false, 0, 0));
        org.junit.Assert.assertNotEquals(first, UsDailyWorker.financialScreenReceipt(
                day, "dolt", "hash", evidence, true, "", true, true, 1, 0));
        evidence.getJSONObject("observations").put("TEST", 2);
        org.junit.Assert.assertNotEquals(first, UsDailyWorker.financialScreenReceipt(
                day, "dolt", "hash", evidence, true, "", true, true, 0, 0));
    }

    @Test public void missingReasonsSurviveCheckpointAndClearAfterRecovery() throws Exception {
        var scan = new JSONObject();
        UsDeviceFinancials.recordFetchOutcome(scan, "AAA", new UsDeviceFinancials.FetchAssessment(null, "sec_not_found"));
        UsDeviceFinancials.recordFetchOutcome(scan, "BBB", new UsDeviceFinancials.FetchAssessment(null, "parent_equity_missing"));
        scan = new JSONObject(scan.toString());
        assertEquals(java.util.Map.of("sec_not_found", 1, "parent_equity_missing", 1), UsDeviceFinancials.fetchHoldCounts(scan));
        UsDeviceFinancials.recordFetchOutcome(scan, "AAA", new UsDeviceFinancials.FetchAssessment(new JSONObject(), ""));
        assertEquals(java.util.Map.of("parent_equity_missing", 1), UsDeviceFinancials.fetchHoldCounts(scan));
        UsDeviceFinancials.recordFetchOutcome(scan, "BBB", new UsDeviceFinancials.FetchAssessment(null, "shares_for_filing_missing"));
        assertEquals(java.util.Map.of("shares_for_filing_missing", 1), UsDeviceFinancials.fetchHoldCounts(scan));
    }

    @Test public void oldCachedScreenRequiresRecalculation() throws Exception {
        var screen = new JSONObject().put("meter_rows", new JSONObject());
        var ledger = new JSONObject().put("reference_screen", screen);
        org.junit.Assert.assertFalse(UsDeviceFinancials.currentScreenVersion(ledger));
        screen.put("diagnostics", new JSONObject().put("budget_count_version", 2));
        org.junit.Assert.assertFalse(UsDeviceFinancials.currentScreenVersion(ledger));
        screen.getJSONObject("diagnostics").put("assessment_count_version", 2);
        org.junit.Assert.assertFalse(UsDeviceFinancials.currentScreenVersion(ledger));
        screen.getJSONObject("diagnostics").put("assessment_count_version", UsDeviceFinancials.ASSESSMENT_COUNT_VERSION);
        org.junit.Assert.assertTrue(UsDeviceFinancials.currentScreenVersion(ledger));
    }

    @Test public void outdatedEvidenceIsRefetchedRatherThanReused() throws Exception {
        var old = cached("LEGACY", 1, OLD.minusDays(10));
        old.remove("meter_evidence_version");
        var current = cached("CURRENT", 2, OLD.minusDays(10));
        var targets = new JSONArray().put(target("LEGACY", 1)).put(target("CURRENT", 2));
        var previous = new JSONObject().put("day", OLD.toString()).put("full_refresh_day", OLD.toString())
                .put("cursor", 2).put("targets", targets).put("results", new JSONArray().put(old).put(current));
        var scan = UsDeviceFinancials.startScan("hash", NEXT, targets, previous, Set.of());
        assertEquals(UsDeviceFinancials.METER_EVIDENCE_VERSION, scan.getInt("meter_evidence_version"));
        assertEquals(1, scan.getInt("reused"));
        assertEquals("LEGACY", scan.getJSONArray("targets").getJSONObject(0).getString("symbol"));
        assertEquals("CURRENT", scan.getJSONArray("results").getJSONObject(0).getString("symbol"));
    }

    private static JSONObject target(String symbol, int cik) throws JSONException {
        return new JSONObject().put("symbol", symbol).put("cik", cik).put("exchange", "NYSE");
    }

    private static JSONObject cached(String symbol, int cik, LocalDate period) throws JSONException {
        return target(symbol, cik).put("equity_date", period.toString()).put("filed", OLD.minusDays(1).toString())
                .put("meter_balance", 80)
                .put("meter_evidence_version", UsDeviceFinancials.METER_EVIDENCE_VERSION);
    }
}
