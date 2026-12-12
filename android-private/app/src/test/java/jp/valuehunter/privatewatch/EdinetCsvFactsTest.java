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

    private static final String BASIS = "ConsolidatedMember/NetIncomePerShare";
    private static JpxAnnualSummary.Annual comparisonAnnual(BigDecimal eps, BigDecimal shares,
            String basis, java.util.List<JpxShareRights.Adjustment> adjustments) {
        return new JpxAnnualSummary.Annual(filing().periodEnd(), LocalDate.of(2026,5,15),
                eps, new BigDecimal("300.00"), "fixture", adjustments, basis,
                new JpxAnnualSummary.OperatingFacts(null,null,null,null,shares,null,null,null));
    }

    @Test public void corroborationRequiresMatchingBasisAndNumbers() {
        var facts = new EdinetCsvFacts.Facts(new BigDecimal("42.50"),new BigDecimal("300"),
                null,null,null,null,new BigDecimal("100"),"consolidated","Japan GAAP");
        var day = LocalDate.of(2026,6,26);
        var annual = comparisonAnnual(new BigDecimal("42.500"),new BigDecimal("100.00"),
                BASIS,java.util.List.of());
        assertEquals("", EdinetCsvFacts.corroborationHold(facts,filing(),annual,BASIS,day));
        assertEquals("unverified_reporting_basis",
                EdinetCsvFacts.corroborationHold(facts,filing(),annual,"",day));
        assertEquals("unverified_reporting_basis",
                EdinetCsvFacts.corroborationHold(facts,filing(),annual,
                        "NonConsolidatedMember/NetIncomePerShare",day));
        assertEquals("per_share_mismatch", EdinetCsvFacts.corroborationHold(facts,filing(),
                comparisonAnnual(BigDecimal.ONE,new BigDecimal("100"),BASIS,java.util.List.of()),BASIS,day));
        assertEquals("issued_shares_mismatch", EdinetCsvFacts.corroborationHold(facts,filing(),
                comparisonAnnual(new BigDecimal("42.50"),BigDecimal.ONE,BASIS,java.util.List.of()),BASIS,day));
        assertEquals("unverified_filing",
                EdinetCsvFacts.corroborationHold(facts,filing(),annual,BASIS,day.minusDays(1)));
        assertEquals("unmatched_period",
                EdinetCsvFacts.corroborationHold(facts,filing(),null,BASIS,day));
    }

    @Test public void corroborationHoldsAdjustedShareBasis() {
        var facts = new EdinetCsvFacts.Facts(new BigDecimal("42.50"),new BigDecimal("300"),
                null,null,null,null,new BigDecimal("100"),"consolidated","Japan GAAP");
        var action = new JpxShareRights.Adjustment("1234",LocalDate.of(2026,6,1),
                LocalDate.of(2026,6,3),BigDecimal.ONE,BigDecimal.TEN);
        var annual = comparisonAnnual(facts.eps(),facts.shares(),BASIS,java.util.List.of(action));
        assertEquals("share_basis_review_required",EdinetCsvFacts.corroborationHold(
                facts,filing(),annual,BASIS,LocalDate.of(2026,6,26)));
    }

    @Test public void unknownOrConflictingScopeCannotCorroborate() {
        var day = LocalDate.of(2026,6,26);
        var annual = comparisonAnnual(new BigDecimal("42.50"),new BigDecimal("100"),BASIS,java.util.List.of());
        for (String scope : java.util.List.of("", "standalone")) {
            var facts = new EdinetCsvFacts.Facts(new BigDecimal("42.50"),new BigDecimal("300"),
                    null,null,null,null,new BigDecimal("100"),scope,"Japan GAAP");
            assertEquals("unverified_reporting_scope",
                    EdinetCsvFacts.corroborationHold(facts,filing(),annual,BASIS,day));
        }
    }

    @Test public void parserPreservesOnlyConsistentExplicitScope() throws Exception {
        String eps = "BasicEarningsLossPerShareSummaryOfBusinessResults";
        String bps = "NetAssetsPerShareSummaryOfBusinessResults";
        String a = fact(eps,"CurrentYearDuration","JPYPerShare","42").replace("その他","連結");
        String b = fact(bps,"CurrentYearInstant","JPYPerShare","300").replace("その他","連結");
        assertEquals("consolidated",EdinetCsvFacts.read(zip(NAME,HEADER+a+b),filing()).reportingScope());
        assertEquals("",EdinetCsvFacts.read(zip(NAME,HEADER+a+b.replace("連結","個別")),filing()).reportingScope());
    }

    private static String standard(String value, String context) {
        return line("jpdei_cor:AccountingStandardsDEI","会計基準",context,"その他","その他","時点","","",value);
    }

    @Test public void accountingStandardRequiresExplicitConsistentFilingMetadata() throws Exception {
        for (String value : java.util.List.of("Japan GAAP","IFRS","US GAAP")) {
            assertEquals(value,EdinetCsvFacts.read(zip(NAME,HEADER+
                    standard(value,"FilingDateInstant")),filing()).accountingStandard());
        }
        assertEquals("",EdinetCsvFacts.read(zip(NAME,HEADER),filing()).accountingStandard());
        assertEquals("",EdinetCsvFacts.read(zip(NAME,HEADER+
                standard("Japan GAAP","CurrentYearInstant")),filing()).accountingStandard());
        assertEquals("",EdinetCsvFacts.read(zip(NAME,HEADER+
                standard("Japan GAAP","FilingDateInstant")+
                standard("IFRS","FilingDateInstant")),filing()).accountingStandard());
        assertEquals("",EdinetCsvFacts.read(zip(NAME,HEADER+
                standard("unknown","FilingDateInstant")),filing()).accountingStandard());
    }

    @Test public void unsupportedAccountingStandardsCannotCorroborate() {
        var day = LocalDate.of(2026,6,26);
        var annual = comparisonAnnual(new BigDecimal("42.50"),new BigDecimal("100"),BASIS,java.util.List.of());
        for (String standard : java.util.List.of("", "IFRS", "US GAAP")) {
            var facts = new EdinetCsvFacts.Facts(new BigDecimal("42.50"),new BigDecimal("300"),
                    null,null,null,null,new BigDecimal("100"),"consolidated",standard);
            assertEquals("unverified_accounting_standard",
                    EdinetCsvFacts.corroborationHold(facts,filing(),annual,BASIS,day));
        }
    }

    @Test public void independentFactsRequireIssuerDateStandardAndScope() {
        var day = LocalDate.of(2026,6,26);
        var one = BigDecimal.ONE;
        var valid = new EdinetCsvFacts.Facts(one,one,null,null,null,null,one,"consolidated","Japan GAAP");
        assertEquals("",EdinetCsvFacts.independentFactsHold(valid,filing(),"1234",day));
        assertEquals("unverified_filing",EdinetCsvFacts.independentFactsHold(valid,filing(),"9999",day));
        assertEquals("unverified_filing",EdinetCsvFacts.independentFactsHold(valid,filing(),"1234",day.minusDays(1)));
        assertEquals("unverified_filing",EdinetCsvFacts.independentFactsHold(valid,filing(),"1234",day.plusYears(2)));
        assertEquals("unverified_accounting_standard",EdinetCsvFacts.independentFactsHold(
                new EdinetCsvFacts.Facts(one,one,null,null,null,null,one,"consolidated","IFRS"),filing(),"1234",day));
        assertEquals("unverified_reporting_scope",EdinetCsvFacts.independentFactsHold(
                new EdinetCsvFacts.Facts(one,one,null,null,null,null,one,"","Japan GAAP"),filing(),"1234",day));
        assertEquals("",EdinetCsvFacts.independentFactsHold(
                new EdinetCsvFacts.Facts(one,one,null,null,null,null,one,"standalone","Japan GAAP"),filing(),"1234",day));
    }

    @Test public void independentShareBasisRequiresCoverageAndNoUnadjustedAction() {
        var day = LocalDate.of(2026,6,26);
        var one = BigDecimal.ONE;
        var facts = new EdinetCsvFacts.Facts(one,one,null,null,null,null,one,"consolidated","Japan GAAP");
        var codes = java.util.Set.of("1234");
        var months = java.util.Set.of(java.time.YearMonth.of(2026,4),
                java.time.YearMonth.of(2026,5),java.time.YearMonth.of(2026,6));
        var clean = new JpxShareRights(codes,months,java.util.List.of());
        assertEquals("",EdinetCsvFacts.independentShareBasisHold(facts,filing(),"1234",day,clean));
        assertEquals("unverified_share_basis",EdinetCsvFacts.independentShareBasisHold(facts,filing(),"1234",day,null));
        var incomplete = new JpxShareRights(codes,java.util.Set.of(java.time.YearMonth.of(2026,6)),java.util.List.of());
        assertEquals("unverified_share_basis",EdinetCsvFacts.independentShareBasisHold(facts,filing(),"1234",day,incomplete));
        var action = new JpxShareRights.Adjustment("1234",LocalDate.of(2026,6,1),
                LocalDate.of(2026,6,3),one,BigDecimal.TEN);
        var changed = new JpxShareRights(codes,months,java.util.List.of(),java.util.Map.of(),java.util.List.of(action));
        assertEquals("share_basis_review_required",EdinetCsvFacts.independentShareBasisHold(facts,filing(),"1234",day,changed));
        var notice = new JpxShareRights.Notice("1234",LocalDate.of(2026,6,1),"https://www.jpx.co.jp/markets/");
        var noticed = new JpxShareRights(codes,months,java.util.List.of(notice));
        assertEquals("unverified_share_basis",EdinetCsvFacts.independentShareBasisHold(facts,filing(),"1234",day,noticed));
    }

    @Test public void independentDisclosureRequiresEveryDayAndKnownDilution() {
        var day = LocalDate.of(2026,6,26);
        var empty = new JpxDisclosureCalendar.Day(java.util.Set.of(),java.util.Set.of(),java.util.Set.of());
        var updates = new java.util.HashMap<LocalDate,JpxDisclosureCalendar.Day>();
        updates.put(day.minusDays(1),empty);
        updates.put(day,empty);
        assertEquals("",EdinetCsvFacts.independentDisclosureHold(filing(),"1234",day,updates));
        assertEquals("unverified_filing",EdinetCsvFacts.independentDisclosureHold(filing(),"9999",day,updates));
        updates.remove(day.minusDays(1));
        assertEquals("unverified_disclosure_window",EdinetCsvFacts.independentDisclosureHold(filing(),"1234",day,updates));
        updates.put(day.minusDays(1),new JpxDisclosureCalendar.Day(java.util.Set.of(),java.util.Set.of(),null));
        assertEquals("unverified_disclosure_window",EdinetCsvFacts.independentDisclosureHold(filing(),"1234",day,updates));
    }

    @Test public void independentDisclosureBlocksRelevantEventsIncludingSubmissionDay() {
        var day = LocalDate.of(2026,6,26);
        var none = java.util.Set.<String>of();
        var issuer = java.util.Set.of("1234");
        var empty = new JpxDisclosureCalendar.Day(none,none,none);
        for (var eventDay : java.util.List.of(day.minusDays(1),day)) {
            var updates = new java.util.HashMap<LocalDate,JpxDisclosureCalendar.Day>();
            updates.put(day.minusDays(1),empty);
            updates.put(day,empty);
            updates.put(eventDay,new JpxDisclosureCalendar.Day(issuer,none,none));
            assertEquals("share_basis_review_required",EdinetCsvFacts.independentDisclosureHold(filing(),"1234",day,updates));
            updates.put(eventDay,new JpxDisclosureCalendar.Day(none,none,issuer));
            assertEquals("share_basis_review_required",EdinetCsvFacts.independentDisclosureHold(filing(),"1234",day,updates));
            updates.put(eventDay,new JpxDisclosureCalendar.Day(none,issuer,none));
            assertEquals("new_annual_review_required",EdinetCsvFacts.independentDisclosureHold(filing(),"1234",day,updates));
        }
    }

    @Test public void archiveBridgeRequiresIssuerCoverageAndNoMaterialEvents() {
        var start = LocalDate.of(2026,6,25);
        var through = start.plusDays(2);
        var review = new JpxIssuerArchive.Review(start,through);
        var empty = new JpxIssuerArchive.Page(java.util.List.of());
        assertEquals("",EdinetCsvFacts.independentArchiveHold(filing(),"1234",through,"1234",empty,review));
        assertEquals("unverified_filing",EdinetCsvFacts.independentArchiveHold(filing(),"1234",through,"9999",empty,review));
        assertEquals("unverified_disclosure_window",EdinetCsvFacts.independentArchiveHold(
                filing(),"1234",through,"1234",empty,new JpxIssuerArchive.Review(start.plusDays(1),through)));
        for (String title : java.util.List.of("株式分割のお知らせ","第三者割当増資のお知らせ","決算短信の訂正")) {
            var page = new JpxIssuerArchive.Page(java.util.List.of(
                    new JpxIssuerArchive.Disclosure(start,title,null,null,false)));
            String expected = title.contains("決算短信") ? "new_annual_review_required" : "share_basis_review_required";
            assertEquals(expected,EdinetCsvFacts.independentArchiveHold(filing(),"1234",through,"1234",page,review));
        }
    }

    @Test public void combinedDisclosureRequiresContiguousCoverageAndHonorsOverlappingEvents() {
        var start = LocalDate.of(2026,6,25);
        var day = start.plusDays(35);
        var boundary = day.minusDays(29);
        var none = java.util.Set.<String>of();
        var empty = new JpxDisclosureCalendar.Day(none,none,none);
        var updates = new java.util.HashMap<LocalDate,JpxDisclosureCalendar.Day>();
        for (var date = boundary; !date.isAfter(day); date = date.plusDays(1)) updates.put(date,empty);
        var archive = new JpxIssuerArchive.Page(java.util.List.of());
        var review = new JpxIssuerArchive.Review(start,boundary.minusDays(1));
        assertEquals("",EdinetCsvFacts.independentCombinedDisclosureHold(filing(),"1234",day,updates,"1234",archive,review));
        assertEquals("unverified_disclosure_window",EdinetCsvFacts.independentCombinedDisclosureHold(
                filing(),"1234",day,updates,"1234",archive,new JpxIssuerArchive.Review(start,boundary.minusDays(2))));
        updates.put(start,new JpxDisclosureCalendar.Day(none,java.util.Set.of("1234"),none));
        assertEquals("new_annual_review_required",EdinetCsvFacts.independentCombinedDisclosureHold(
                filing(),"1234",day,updates,"1234",archive,review));
        updates.remove(start);
        updates.remove(day);
        assertEquals("unverified_disclosure_window",EdinetCsvFacts.independentCombinedDisclosureHold(
                filing(),"1234",day,updates,"1234",archive,review));
    }
}
