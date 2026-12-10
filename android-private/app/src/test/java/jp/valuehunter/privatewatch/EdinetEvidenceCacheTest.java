package jp.valuehunter.privatewatch;

import org.junit.Test;
import org.json.JSONObject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import static org.junit.Assert.*;

public final class EdinetEvidenceCacheTest {
    private static EdinetAnnualDirectory.Filing filing(String code, String issuer, String id, boolean correction) {
        return new EdinetAnnualDirectory.Filing(code, issuer, id, "",
                LocalDate.of(2025,4,1), LocalDate.of(2026,3,31),
                LocalDateTime.of(2026,6,25,9,0), correction, true, true);
    }

    @Test public void retainsExactNumbersAndMissingValues() throws Exception {
        var f = filing("1234","E12345","S100AAAA",false);
        var facts = new EdinetCsvFacts.Facts(new BigDecimal("-12.50"), new BigDecimal("300"),
                null, BigDecimal.ZERO, null, null, null);
        var saved = EdinetEvidenceCache.encode(f,facts);
        assertEquals(facts, EdinetEvidenceCache.decode(new JSONObject(saved.toString()), f));
        assertTrue(saved.isNull("revenue"));
        assertEquals("0",saved.getString("cash"));
    }

    @Test public void rejectsWrongDocumentIssuerCodeOrCorrection() throws Exception {
        var f = filing("1234","E12345","S100AAAA",false);
        var saved = EdinetEvidenceCache.encode(f,new EdinetCsvFacts.Facts(
                BigDecimal.ONE,null,null,null,null,null,null));
        assertNull(EdinetEvidenceCache.decode(saved,filing("1234","E12345","S100AAAB",false)));
        assertNull(EdinetEvidenceCache.decode(saved,filing("1234","E54321","S100AAAA",false)));
        assertNull(EdinetEvidenceCache.decode(saved,filing("1235","E12345","S100AAAA",false)));
        assertNull(EdinetEvidenceCache.decode(saved,filing("1234","E12345","S100AAAA",true)));
        saved.put("version",0);
        assertNull(EdinetEvidenceCache.decode(saved,f));
    }

    @Test public void rejectsCorruptOrMissingNumericFields() throws Exception {
        var f = filing("1234","E12345","S100AAAA",false);
        var saved = EdinetEvidenceCache.encode(f,new EdinetCsvFacts.Facts(
                BigDecimal.ONE,null,null,null,null,null,null));
        saved.put("eps","NaN");
        assertThrows(org.json.JSONException.class,()->EdinetEvidenceCache.decode(saved,f));
        saved.put("eps","1");
        saved.remove("cash");
        assertThrows(org.json.JSONException.class,()->EdinetEvidenceCache.decode(saved,f));
    }

    @Test public void capacityIncludesExistingAndIncomingBytes() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("edinet-capacity");
        try {
            java.nio.file.Files.write(dir.resolve("existing.json"), new byte[8]);
            java.nio.file.Files.write(dir.resolve("existing.json.new"), new byte[2]);
            EdinetDirectoryCache.requireSpace(dir.toFile(), 6, 16);
            assertThrows(java.io.IOException.class,
                    () -> EdinetDirectoryCache.requireSpace(dir.toFile(), 7, 16));
            assertThrows(java.io.IOException.class,
                    () -> EdinetDirectoryCache.requireSpace(dir.toFile(), -1, 16));
            assertEquals(8L, java.nio.file.Files.size(dir.resolve("existing.json")));
        } finally {
            java.nio.file.Files.deleteIfExists(dir.resolve("existing.json.new"));
            java.nio.file.Files.deleteIfExists(dir.resolve("existing.json"));
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    @Test public void directorySoftTimeBudgetUsesMonotonicElapsedTime() {
        long start = 123456789L;
        long limit = java.util.concurrent.TimeUnit.SECONDS.toNanos(90);
        assertFalse(EdinetAcquisition.directoryTimeExhausted(start,start));
        assertFalse(EdinetAcquisition.directoryTimeExhausted(start,start+limit-1));
        assertTrue(EdinetAcquisition.directoryTimeExhausted(start,start+limit));
        assertTrue(EdinetAcquisition.directoryTimeExhausted(start,start+limit+1));
        long wrap = Long.MAX_VALUE - 100;
        assertFalse(EdinetAcquisition.directoryTimeExhausted(wrap,wrap+limit-1));
        assertTrue(EdinetAcquisition.directoryTimeExhausted(wrap,wrap+limit));
    }

    @Test public void capacityRejectsMissingDirectory() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("edinet-missing");
        java.nio.file.Files.delete(dir);
        assertThrows(java.io.IOException.class,
                () -> EdinetDirectoryCache.requireSpace(dir.toFile(), 1, 16));
    }

    @Test public void scopeRoundTripAndLegacyVersionRejection() throws Exception {
        var f = filing("1234","E12345","S100AAAA",false);
        var facts = new EdinetCsvFacts.Facts(BigDecimal.ONE,BigDecimal.TEN,
                null,null,null,null,BigDecimal.TEN,"consolidated");
        var saved = EdinetEvidenceCache.encode(f,facts);
        assertEquals(facts,EdinetEvidenceCache.decode(saved,f));
        saved.put("reporting_scope","unexpected");
        assertThrows(org.json.JSONException.class,()->EdinetEvidenceCache.decode(saved,f));
        saved.put("version",1);
        assertNull(EdinetEvidenceCache.decode(saved,f));
    }

    @Test public void accountingStandardRoundTripAndVersionTwoRejection() throws Exception {
        var f = filing("1234","E12345","S100AAAA",false);
        for (String standard : java.util.List.of("", "Japan GAAP", "IFRS", "US GAAP")) {
            var facts = new EdinetCsvFacts.Facts(BigDecimal.ONE,BigDecimal.TEN,
                    null,null,null,null,BigDecimal.TEN,"consolidated",standard);
            var saved = EdinetEvidenceCache.encode(f,facts);
            assertEquals(facts,EdinetEvidenceCache.decode(new JSONObject(saved.toString()),f));
            saved.put("version",2);
            assertNull(EdinetEvidenceCache.decode(saved,f));
        }
    }

    @Test public void rejectsMissingOrInvalidAccountingStandard() throws Exception {
        var f = filing("1234","E12345","S100AAAA",false);
        var saved = EdinetEvidenceCache.encode(f,new EdinetCsvFacts.Facts(
                BigDecimal.ONE,BigDecimal.TEN,null,null,null,null,BigDecimal.TEN,
                "consolidated","Japan GAAP"));
        saved.put("accounting_standard","unexpected");
        assertThrows(org.json.JSONException.class,()->EdinetEvidenceCache.decode(saved,f));
        saved.remove("accounting_standard");
        assertThrows(org.json.JSONException.class,()->EdinetEvidenceCache.decode(saved,f));
    }

    @Test public void expiredCacheNamesAreStrictlyRecognized() {
        var active = java.util.Set.of("S100AAAA");
        for (String suffix : java.util.List.of(".json",".json.new",".json.bak")) {
            assertNull(EdinetEvidenceCache.expiredDocumentId("S100AAAA"+suffix,active));
            assertEquals("S100AAAB",EdinetEvidenceCache.expiredDocumentId("S100AAAB"+suffix,active));
            assertNull(EdinetEvidenceCache.expiredDocumentId("S100AAAB"+suffix,java.util.Set.of()));
        }
        for (String name : java.util.List.of("../S100AAAB.json","notes.json",
                "s100aaab.json","S100AAAB.json.old","S100AAABX.json"))
            assertNull(EdinetEvidenceCache.expiredDocumentId(name,active));
    }
}
