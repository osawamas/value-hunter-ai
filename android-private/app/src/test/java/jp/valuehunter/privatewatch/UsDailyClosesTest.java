package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

public class UsDailyClosesTest {
    private static final LocalDate DAY = LocalDate.of(2026, 11, 16);
    private static final long BAR = Instant.parse("2026-11-16T05:00:00Z").toEpochMilli();

    @Test public void archivedRecheckDayIsStrictAndLiveSessionStillResolves() {
        Instant now = Instant.parse("2026-11-24T05:00:00Z");
        assertEquals(LocalDate.of(2026, 11, 23), UsDailyWorker.targetDay(null, now));
        assertEquals(LocalDate.of(2026, 11, 17),
                UsDailyWorker.targetDay("2026-11-17", now));
        assertThrows(java.time.format.DateTimeParseException.class,
                () -> UsDailyWorker.targetDay("2026-11-17-invalid", now));
        assertThrows(java.time.format.DateTimeParseException.class,
                () -> UsDailyWorker.targetDay("", now));
        assertThrows(java.time.format.DateTimeParseException.class,
                () -> UsDailyWorker.targetDay("2026-02-30", now));
    }

    @Test public void mondayCloseBecomesEligibleAtFourEasternInWinter() {
        assertEquals(LocalDate.of(2026, 12, 11),
                UsDailyWorker.targetDay(null, Instant.parse("2026-12-14T20:59:59Z")));
        assertEquals(LocalDate.of(2026, 12, 14),
                UsDailyWorker.targetDay(null, Instant.parse("2026-12-14T21:00:00Z")));
        assertEquals(LocalDate.of(2026, 12, 14),
                UsDailyWorker.targetDay(null, Instant.parse("2026-12-15T00:35:04Z")));
    }

    @Test public void easternDaylightSavingAndNonTradingDays() {
        assertEquals(LocalDate.of(2026, 7, 10),
                UsDailyCloses.mostRecentEligibleDay(Instant.parse("2026-07-13T19:59:59Z")));
        assertEquals(LocalDate.of(2026, 7, 13),
                UsDailyCloses.mostRecentEligibleDay(Instant.parse("2026-07-13T20:00:00Z")));
        assertEquals(LocalDate.of(2026, 12, 24),
                UsDailyCloses.mostRecentEligibleDay(Instant.parse("2026-12-27T21:00:00Z")));
    }

    @Test public void thanksgivingIsSkippedButTheEarlyCloseIsStillASession() {
        var thanksgiving = LocalDate.of(2026, 11, 26);
        var friday = thanksgiving.plusDays(1);
        assertFalse(UsDailyCloses.tradingDay(thanksgiving));
        assertTrue(UsDailyCloses.tradingDay(friday));
        assertEquals(thanksgiving.minusDays(1), UsPriceOnlyBudget.previousSession(friday));
        assertEquals(friday, UsDailyCloses.onOrBeforeTradingDay(friday.plusDays(2)));
    }

    @Test public void followingYearsHandleObservedHolidaysAndShortSessions() {
        assertEquals(LocalDate.of(2026, 12, 31), UsPriceOnlyBudget.previousSession(LocalDate.of(2027, 1, 4)));
        assertEquals(LocalDate.of(2027, 3, 25), UsPriceOnlyBudget.previousSession(LocalDate.of(2027, 3, 29)));
        assertEquals(LocalDate.of(2027, 12, 23), UsPriceOnlyBudget.previousSession(LocalDate.of(2027, 12, 27)));
        assertTrue(UsDailyCloses.tradingDay(LocalDate.of(2027, 12, 31)));
        assertTrue(UsDailyCloses.tradingDay(LocalDate.of(2028, 7, 3)));
        assertEquals(LocalDate.of(2028, 7, 3), UsPriceOnlyBudget.previousSession(LocalDate.of(2028, 7, 5)));
    }

    @Test public void decemberMissingSessionsAndMassivePublicationUseEasternTime() {
        var early = LocalDate.of(2026, 12, 24);
        assertEquals(early.minusDays(1), UsDailyCloses.mostRecentEligibleDay(Instant.parse("2026-12-24T17:59:59Z")));
        assertEquals(early, UsDailyCloses.mostRecentEligibleDay(Instant.parse("2026-12-24T18:00:00Z")));
        assertEquals(Instant.parse("2026-12-25T01:15:00Z"), UsDailyCloses.massiveBasicPublishedAt(early));
        assertEquals(Instant.parse("2026-07-14T00:15:00Z"),
                UsDailyCloses.massiveBasicPublishedAt(LocalDate.of(2026, 7, 13)));
        var dated = UsDailyCloses.backfillSessions(LocalDate.of(2026, 12, 28));
        assertEquals(early, dated.get(0));
        assertEquals(early.minusDays(1), dated.get(1));
        assertEquals(early.minusDays(2), dated.get(2));
        assertFalse(UsDailyCloses.tradingDay(early.plusDays(1)));
    }

    @Test public void providerAuditRejectsIexAdjustedDaysAndForeignSymbols() throws Exception {
        var day = LocalDate.of(2026, 12, 24);
        var bars = new JSONObject().put("AAPL", new JSONArray().put(new JSONObject()
                .put("t", "2026-12-24T05:00:00Z").put("c", 42.25)));
        var payload = new JSONObject().put("bars", bars).put("next_page_token", JSONObject.NULL);
        assertEquals(1, UsDailyProviderAudit.parseSip(payload, day).prices().size());
        assertThrows(JSONException.class, () -> UsDailyProviderAudit.parseSip(payload, day.minusDays(1)));
        assertThrows(JSONException.class, () -> UsDailyProviderAudit.parseSip(payload.put("feed", "iex"), day));
        payload.remove("feed");
        assertThrows(JSONException.class, () -> UsDailyProviderAudit.parseSip(payload.put("adjustment", "split"), day));
        assertTrue(UsDailyProviderAudit.sipUrl(day, "").contains("feed=sip&timeframe=1Day&adjustment=raw"));
        assertTrue(UsDailyCloses.knownSource(UsDoltCloses.SOURCE, JSONObject.NULL));
        assertFalse(UsDailyCloses.knownSource("alpaca-sip", Boolean.FALSE));
        assertFalse(UsDailyCloses.knownSource(UsDailyCloses.MASSIVE_SOURCE, Boolean.TRUE));
    }

    @Test public void backfillDoesNotReuseADifferentDateProviderOrEmptySnapshot() throws Exception {
        var source = UsDoltCloses.SOURCE;
        var quote = new JSONObject().put("source", source).put("trading_date_et", DAY.toString())
                .put("closes", new JSONArray().put(new JSONObject().put("symbol", "XYZ")));
        assertTrue(UsDailyWorker.matchesPriorSnapshot(quote, DAY, source));
        assertFalse(UsDailyWorker.matchesPriorSnapshot(quote, DAY.minusDays(1), source));
        assertFalse(UsDailyWorker.matchesPriorSnapshot(quote, DAY, UsDailyCloses.MASSIVE_SOURCE));
        assertFalse(UsDailyWorker.matchesPriorSnapshot(quote.put("closes", new JSONArray()), DAY, source));
    }

    @Test public void keepsUnadjustedCloseAndDropsOtcAndMissingPrices() throws JSONException {
        var rows = new JSONArray().put(bar("AAPL", BAR)).put(bar("TEST", BAR).put("otc", true))
                .put(bar("ZERO", BAR).put("c", 0));
        var closes = UsDailyCloses.parse(summary(rows), DAY);
        assertEquals(1, closes.length());
        assertEquals("AAPL", closes.getJSONObject(0).getString("symbol"));
        assertEquals(42.25, closes.getJSONObject(0).getDouble("close_usd"), 0);
    }

    @Test public void rejectsDuplicateStalePartialAndAdjustedBars() throws JSONException {
        assertThrows(JSONException.class, () -> UsDailyCloses.parse(
                summary(new JSONArray().put(bar("AAPL", BAR)).put(bar("AAPL", BAR))), DAY));
        assertThrows(JSONException.class, () -> UsDailyCloses.parse(
                summary(new JSONArray().put(bar("AAPL", BAR - 1))), DAY));
        assertThrows(JSONException.class, () -> UsDailyCloses.parse(
                summary(new JSONArray().put(bar("AAPL", BAR))).put("resultsCount", 2), DAY));
        assertThrows(JSONException.class, () -> UsDailyCloses.parse(
                summary(new JSONArray().put(bar("AAPL", BAR))).put("adjusted", true), DAY));
    }

    @Test public void acceptsAnExplicitEmptyTradingDay() throws JSONException {
        var payload = summary(new JSONArray());
        payload.remove("results");
        assertEquals(0, UsDailyCloses.parse(payload, DAY).length());
    }

    private static JSONObject bar(String ticker, long timestamp) throws JSONException {
        return new JSONObject().put("T", ticker).put("t", timestamp).put("c", 42.25);
    }

    private static JSONObject summary(JSONArray rows) throws JSONException {
        return new JSONObject().put("status", "OK").put("adjusted", false)
                .put("results", rows).put("resultsCount", rows.length());
    }
}
