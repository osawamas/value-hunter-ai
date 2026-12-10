package jp.valuehunter.privatewatch;

import org.junit.Test;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.zip.*;
import static org.junit.Assert.*;

public final class EdinetCsvFactsTest {
    private static final String HEADER = line("要素ID","項目名","コンテキストID","相対年度",
            "連結・個別","期間・時点","ユニットID","単位","値");
    private static String line(String... cells) {
        return java.util.Arrays.stream(cells).map(s -> "\"" + s.replace("\"", "\"\"") + "\"")
                .collect(java.util.stream.Collectors.joining("\t")) + "\r\n";
    }
    private static String fact(String tag, String context, String unit, String value) {
        return line("jpcrp_cor:" + tag,"説明\t\"引用\"\n改行",context,"当期","その他","期間",unit,"円",value);
    }
    private static EdinetAnnualDirectory.Filing filing() {
        return new EdinetAnnualDirectory.Filing("1234","E12345","S100AAAA","",
                LocalDate.of(2025,4,1),LocalDate.of(2026,3,31),
                LocalDateTime.of(2026,6,25,9,0),false,true,true);
    }
    private static byte[] zip(String name, String body) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(("\uFEFF"+body).getBytes(StandardCharsets.UTF_16LE));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
    private static final String NAME = "XBRL_TO_CSV/jpcrp030000-asr-001_E12345-000_2026-03-31_01_2026-06-25.csv";
    @Test public void extractsOnlyMatchingCurrentFactsWithCorrectUnit() throws Exception {
        String eps = "BasicEarningsLossPerShareSummaryOfBusinessResults";
        var data = EdinetCsvFacts.read(zip(NAME, HEADER
                + fact(eps,"CurrentYearDuration","JPYPerShare","42.50")
                + fact(eps,"Prior1YearDuration","JPYPerShare","900")
                + fact(eps,"CurrentYearDuration_NonConsolidatedMember","JPYPerShare","800")
                + fact(eps,"CurrentYearDuration","USDPerShare","1000")
                + fact("NetAssetsPerShareSummaryOfBusinessResults","CurrentYearInstant","JPYPerShare","300")
                + fact("NetCashProvidedByUsedInOperatingActivitiesSummaryOfBusinessResults","CurrentYearDuration","JPY","-")),
                filing());
        assertEquals(new BigDecimal("42.50"),data.eps());
        assertEquals(new BigDecimal("300"),data.bps());
        assertNull(data.cash());
        assertNull(data.revenue());
    }
    @Test public void conflictingValuesAreNotSelected() throws Exception {
        String eps = "BasicEarningsLossPerShareSummaryOfBusinessResults";
        var data = EdinetCsvFacts.read(zip(NAME, HEADER
                + fact(eps,"CurrentYearDuration","JPYPerShare","42")
                + fact(eps,"CurrentYearDuration","JPYPerShare","43")),filing());
        assertNull(data.eps());
    }
    @Test public void wrongIssuerAndMalformedArchiveAreRejected() {
        assertThrows(IOException.class, () -> EdinetCsvFacts.read(zip(NAME.replace("E12345","E54321"),HEADER),filing()));
        assertThrows(IOException.class, () -> EdinetCsvFacts.read(new byte[]{1,2,3,4},filing()));
    }

    @Test public void structuralEligibilityRejectsMissingOrInconsistentFacts() {
        var one = BigDecimal.ONE;
        var zero = BigDecimal.ZERO;
        assertEquals("missing_per_share_facts", EdinetCsvFacts.structuralHold(null));
        assertEquals("missing_per_share_facts", EdinetCsvFacts.structuralHold(
                new EdinetCsvFacts.Facts(one,null,null,null,null,null,one)));
        for (var shares : new BigDecimal[]{null,zero,one.negate(),new BigDecimal("1.5")}) {
            assertEquals("unverified_issued_shares", EdinetCsvFacts.structuralHold(
                    new EdinetCsvFacts.Facts(one,one,null,null,null,null,shares)));
        }
        assertEquals("invalid_assets", EdinetCsvFacts.structuralHold(
                new EdinetCsvFacts.Facts(one,one,null,null,zero,null,one)));
        assertEquals("inconsistent_net_assets", EdinetCsvFacts.structuralHold(
                new EdinetCsvFacts.Facts(one,one,null,null,one,BigDecimal.TEN,one)));
    }

    @Test public void structuralEligibilityDoesNotConfuseLossWithInvalidData() {
        assertEquals("", EdinetCsvFacts.structuralHold(new EdinetCsvFacts.Facts(
                BigDecimal.ONE.negate(), BigDecimal.ZERO, null, null,
                BigDecimal.TEN, BigDecimal.ONE.negate(), new BigDecimal("100.00"))));
    }
}
