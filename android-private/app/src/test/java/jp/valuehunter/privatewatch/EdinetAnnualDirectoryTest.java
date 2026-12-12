package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.time.LocalDate;
import java.util.List;
import static org.junit.Assert.*;

public final class EdinetAnnualDirectoryTest {
    private static final LocalDate DAY = LocalDate.of(2026, 6, 25);

    private static JSONObject row(String id, String kind, String issuer, String submitted) throws Exception {
        return new JSONObject().put("docID", id).put("docTypeCode", kind)
                .put("secCode", "12340").put("edinetCode", issuer)
                .put("periodStart", "2025-04-01").put("periodEnd", "2026-03-31")
                .put("submitDateTime", submitted)
                .put("withdrawalStatus", "0").put("docInfoEditStatus", "0").put("disclosureStatus", "0")
                .put("csvFlag", "1").put("xbrlFlag", "1");
    }

    private static JSONObject response(JSONObject... rows) throws Exception {
        return new JSONObject().put("metadata", new JSONObject().put("status", "200")
                .put("parameter", new JSONObject().put("date", DAY.toString()).put("type", "2"))
                .put("resultset", new JSONObject().put("count", rows.length)))
                .put("results", new JSONArray(List.of(rows)));
    }

    @Test public void eligibleAnnualRequiresPriorPublicDate() throws Exception {
        var list = EdinetAnnualDirectory.parse(response(row("S100AAAA", "120", "E12345",
                "2026-06-25 09:00")), DAY);
        assertEquals(1, list.size());
        assertTrue(EdinetAnnualDirectory.select(list, DAY).isEmpty());
        assertEquals("S100AAAA", EdinetAnnualDirectory.select(list, DAY.plusDays(1)).get("1234").documentId());
    }

    @Test public void correctionAndUnavailableDocumentBlockOriginal() throws Exception {
        var original = row("S100AAAA", "120", "E12345", "2026-06-25 09:00");
        var correction = row("S100AAAB", "130", "E12345", "2026-06-25 10:00")
                .put("parentDocID", "S100AAAA");
        assertTrue(EdinetAnnualDirectory.select(EdinetAnnualDirectory.parse(response(original, correction), DAY),
                DAY.plusDays(1)).isEmpty());
        original.put("withdrawalStatus", "1");
        assertTrue(EdinetAnnualDirectory.select(EdinetAnnualDirectory.parse(response(original), DAY),
                DAY.plusDays(1)).isEmpty());
    }

    @Test public void conflictingIssuerIdentityIsNotSelected() throws Exception {
        var a = row("S100AAAA", "120", "E12345", "2026-06-25 09:00");
        var b = row("S100AAAB", "120", "E54321", "2026-06-25 10:00");
        assertTrue(EdinetAnnualDirectory.select(EdinetAnnualDirectory.parse(response(a, b), DAY),
                DAY.plusDays(1)).isEmpty());
    }

    @Test public void incompleteCorrectionAndWithdrawalBlockOriginalById() throws Exception {
        var original = row("S100AAAA", "120", "E12345", "2026-06-25 09:00");
        var correction = new JSONObject().put("docTypeCode","130")
                .put("docID","S100AAAB").put("parentDocID","S100AAAA");
        var withdrawal = new JSONObject().put("docID","S100AAAA").put("withdrawalStatus","1");
        assertTrue(EdinetAnnualDirectory.select(EdinetAnnualDirectory.parse(response(original,correction),DAY),
                DAY.plusDays(1)).isEmpty());
        assertTrue(EdinetAnnualDirectory.select(EdinetAnnualDirectory.parse(response(original,withdrawal),DAY),
                DAY.plusDays(1)).isEmpty());
    }

    @Test public void incompleteListIsRejected() throws Exception {
        var data = response(row("S100AAAA", "120", "E12345", "2026-06-25 09:00"));
        data.getJSONObject("metadata").getJSONObject("resultset").put("count", 2);
        assertThrows(org.json.JSONException.class, () -> EdinetAnnualDirectory.parse(data, DAY));
    }

    @Test public void sharedBlockersAreDeduplicatedAndRespectValuationDate() throws Exception {
        var original = row("S100AAAA","120","E12345","2026-06-25 09:00");
        var correction = row("S100AAAB","130","E12345","2026-06-25 10:00")
                .put("parentDocID","S100AAAA");
        var withdrawal = new JSONObject().put("docID","S100AAAA").put("withdrawalStatus","1");
        var list = EdinetAnnualDirectory.parse(response(original,correction,withdrawal),DAY);
        assertTrue(EdinetAnnualDirectory.blockedDocumentIds(list,DAY).isEmpty());
        assertEquals(java.util.Set.of("S100AAAA"),
                EdinetAnnualDirectory.blockedDocumentIds(list,DAY.plusDays(1)));
        assertTrue(EdinetAnnualDirectory.select(list,DAY.plusDays(1)).isEmpty());
    }

    @Test public void crossDayCorrectionBlocksPreviouslySelectedReport() throws Exception {
        var original = EdinetAnnualDirectory.parse(response(row("S100AAAA","120","E12345",
                "2026-06-25 09:00")),DAY);
        var valuationDay = DAY.plusDays(3);
        assertEquals("S100AAAA",EdinetAnnualDirectory.select(original,valuationDay).get("1234").documentId());
        var correction = response(new JSONObject().put("docTypeCode","130")
                .put("docID","S100AAAB").put("parentDocID","S100AAAA"));
        correction.getJSONObject("metadata").getJSONObject("parameter").put("date",DAY.plusDays(1).toString());
        var combined = new java.util.ArrayList<>(original);
        combined.addAll(EdinetAnnualDirectory.parse(correction,DAY.plusDays(1)));
        assertTrue(EdinetAnnualDirectory.select(combined,valuationDay).isEmpty());
        assertEquals(java.util.Set.of("S100AAAA"),
                EdinetAnnualDirectory.blockedDocumentIds(combined,valuationDay));
        assertEquals("S100AAAA",EdinetAnnualDirectory.select(combined,DAY.plusDays(1)).get("1234").documentId());
    }

    @Test public void crossDayNewerAnnualSupersedesEarlierReport() throws Exception {
        var original = EdinetAnnualDirectory.parse(response(row("S100AAAA","120","E12345",
                "2026-06-25 09:00")),DAY);
        var newer = response(row("S100AAAB","120","E12345","2026-06-26 09:00"));
        newer.getJSONObject("metadata").getJSONObject("parameter").put("date",DAY.plusDays(1).toString());
        var combined = new java.util.ArrayList<>(original);
        combined.addAll(EdinetAnnualDirectory.parse(newer,DAY.plusDays(1)));
        assertEquals("S100AAAB",EdinetAnnualDirectory.select(combined,DAY.plusDays(2)).get("1234").documentId());
        assertEquals("S100AAAA",EdinetAnnualDirectory.select(combined,DAY.plusDays(1)).get("1234").documentId());
    }

    @Test public void malformedParentDoesNotBecomeCacheDeletionTarget() throws Exception {
        var correction = new JSONObject().put("docTypeCode","130")
                .put("parentDocID","../bad");
        var list = EdinetAnnualDirectory.parse(response(correction),DAY);
        assertTrue(EdinetAnnualDirectory.blockedDocumentIds(list,DAY.plusDays(1)).isEmpty());
    }
}
