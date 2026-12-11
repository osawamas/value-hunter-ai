package jp.valuehunter.privatewatch;

import org.junit.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import static org.junit.Assert.*;

public class EdinetValuationBridgeTest {
    private static final LocalDate DAY = LocalDate.of(2026,12,10);
    private static final EdinetAnnualDirectory.Filing FILING =
            new EdinetAnnualDirectory.Filing("1234","E12345","S100ABCD","",
                    LocalDate.of(2025,4,1),LocalDate.of(2026,3,31),
                    LocalDate.of(2026,6,25).atTime(10,0),false,true,true);

    private static EdinetCsvFacts.Facts facts(String standard, String scope) {
        return new EdinetCsvFacts.Facts(new BigDecimal("50"),new BigDecimal("500"),
                null,null,null,null,new BigDecimal("1000000"),scope,standard);
    }

    @Test public void previewPreservesFinancialFactsAndProvenance() {
        var annual = EdinetValuationBridge.preview(facts("Japan GAAP","consolidated"),FILING,"1234",DAY);
        assertNotNull(annual);
        assertEquals(new BigDecimal("50"),annual.eps());
        assertEquals(new BigDecimal("500"),annual.bps());
        assertEquals(new BigDecimal("1000000"),annual.operating().issuedShares());
        assertEquals("EDINET:S100ABCD",annual.source());
        assertEquals(FILING.periodEnd(),annual.end());
        assertEquals(FILING.submitted().toLocalDate(),annual.released());
        assertEquals("ConsolidatedMember/NetIncomePerShare",annual.reportingBasis());
        assertNull(annual.operating().operatingProfit());
    }

    @Test public void standaloneBasisIsPreserved() {
        var annual = EdinetValuationBridge.preview(facts("Japan GAAP","standalone"),FILING,"1234",DAY);
        assertNotNull(annual);
        assertEquals("NonConsolidatedMember/NetIncomePerShare",annual.reportingBasis());
    }

    @Test public void rejectUnknownBasisAndWrongIssuer() {
        assertNull(EdinetValuationBridge.preview(facts("IFRS","consolidated"),FILING,"1234",DAY));
        assertNull(EdinetValuationBridge.preview(facts("Japan GAAP",""),FILING,"1234",DAY));
        assertNull(EdinetValuationBridge.preview(facts("Japan GAAP","consolidated"),FILING,"9999",DAY));
        assertNull(EdinetValuationBridge.preview(facts("Japan GAAP","consolidated"),FILING,"1234",FILING.submitted().toLocalDate()));
    }

    @Test public void missingRightsCannotProduceCandidate() {
        var result = EdinetValuationBridge.review(new EdinetAcquisition.ConfirmedEvidence(
                FILING,facts("Japan GAAP","consolidated")),"1234",DAY,null,Map.of());
        assertEquals("unverified_share_basis",result.hold());
        assertNull(result.candidate());
    }

    @Test public void missingEvidenceCannotProduceCandidate() {
        var result = EdinetValuationBridge.review(null,"1234",DAY,null,Map.of());
        assertEquals("unverified_filing",result.hold());
        assertNull(result.candidate());
    }

    private static JpxShareRights completeRights() {
        var months = new java.util.HashSet<java.time.YearMonth>();
        for (var m = java.time.YearMonth.from(FILING.periodEnd().plusDays(1));
                !m.isAfter(java.time.YearMonth.from(DAY)); m = m.plusMonths(1)) months.add(m);
        return new JpxShareRights(java.util.Set.of("1234"),months,java.util.List.of());
    }

    private static EdinetAcquisition.ConfirmedEvidence evidence() {
        return new EdinetAcquisition.ConfirmedEvidence(FILING,facts("Japan GAAP","consolidated"));
    }

    @Test public void certifiedHistoryAndRecentDaysProduceStagedCandidateOnly() {
        var coverage = new JpxIssuerArchive.Review(FILING.submitted().toLocalDate(),DAY.minusDays(1));
        var page = new JpxIssuerArchive.Page(java.util.List.of());
        var updates = Map.of(DAY,new JpxDisclosureCalendar.Day(java.util.Set.of(),java.util.Set.of(),java.util.Set.of()));
        var result = EdinetValuationBridge.review(evidence(),"1234",DAY,completeRights(),updates,"1234",page,coverage);
        assertNotNull(result.candidate());
        assertEquals("publication_window_not_certified",result.hold());
        assertNull(EdinetValuationBridge.review(evidence(),"1234",DAY,completeRights(),updates).candidate());
    }

    @Test public void historyCannotHideRecentGapOrOverlappingAdverseEvent() {
        var coverage = new JpxIssuerArchive.Review(FILING.submitted().toLocalDate(),DAY.minusDays(1));
        var page = new JpxIssuerArchive.Page(java.util.List.of());
        assertNull(EdinetValuationBridge.review(evidence(),"1234",DAY,completeRights(),Map.of(),"1234",page,coverage).candidate());
        var clear = new JpxDisclosureCalendar.Day(java.util.Set.of(),java.util.Set.of(),java.util.Set.of());
        var adverse = new JpxDisclosureCalendar.Day(java.util.Set.of(),java.util.Set.of(),java.util.Set.of("1234"));
        var updates = Map.of(DAY,clear,DAY.minusDays(1),adverse);
        var result = EdinetValuationBridge.review(evidence(),"1234",DAY,completeRights(),updates,"1234",page,coverage);
        assertEquals("share_basis_review_required",result.hold());
        assertNull(result.candidate());
        assertNull(EdinetValuationBridge.review(evidence(),"1234",DAY,completeRights(),Map.of(DAY,clear),"9999",page,coverage).candidate());
    }

    @Test public void acquiredFreshnessCannotBypassDisclosureOrRightsChecks() {
        var progress = new EdinetAcquisition.Progress("evidence_only",490,490,1,1,0,
                Map.of("1234",evidence()),true);
        assertNull(EdinetValuationBridge.reviewAcquired(progress,"1234",DAY,null,Map.of(),
                null,null,null).candidate());
        assertNull(EdinetValuationBridge.reviewAcquired(progress,"1234",DAY,completeRights(),Map.of(),
                null,null,null).candidate());
        assertNull(EdinetValuationBridge.reviewAcquired(progress,"9999",DAY,completeRights(),Map.of(),
                null,null,null).candidate());
        var coverage = new JpxIssuerArchive.Review(FILING.submitted().toLocalDate(),DAY.minusDays(1));
        var page = new JpxIssuerArchive.Page(java.util.List.of());
        var updates = Map.of(DAY,new JpxDisclosureCalendar.Day(java.util.Set.of(),java.util.Set.of(),java.util.Set.of()));
        var result = EdinetValuationBridge.reviewAcquired(progress,"1234",DAY,completeRights(),updates,
                "1234",page,coverage);
        assertNotNull(result.candidate());
        assertEquals("publication_window_fresh_review_required",result.hold());
    }

    @Test public void issuerPageDetectsEventsButNeverCertifiesAbsence() {
        var start = FILING.submitted().toLocalDate();
        assertEquals("archive_unavailable",EdinetBackgroundWorker.archiveAdverseFinding(null,start,DAY));
        assertEquals("archive_coverage_unverified",EdinetBackgroundWorker.archiveAdverseFinding(
                new JpxIssuerArchive.Page(java.util.List.of()),start,DAY));
        var split = new JpxIssuerArchive.Disclosure(start,"株式分割のお知らせ",null,null,false);
        var annual = new JpxIssuerArchive.Disclosure(DAY,"2026年3月期 決算短信",null,null,true);
        assertEquals("share_basis_review_required",EdinetBackgroundWorker.archiveAdverseFinding(
                new JpxIssuerArchive.Page(java.util.List.of(annual,split)),start,DAY));
        assertEquals("new_annual_review_required",EdinetBackgroundWorker.archiveAdverseFinding(
                new JpxIssuerArchive.Page(java.util.List.of(annual)),start,DAY));
        var future = new JpxIssuerArchive.Disclosure(DAY.plusDays(1),"株式分割のお知らせ",null,null,false);
        assertEquals("archive_coverage_unverified",EdinetBackgroundWorker.archiveAdverseFinding(
                new JpxIssuerArchive.Page(java.util.List.of(future)),start,DAY));
    }

    private static JpxShareRights.Adjustment ratio(String oldShares, String newShares) {
        return new JpxShareRights.Adjustment("1234",DAY.minusDays(10),DAY.minusDays(7),
                new BigDecimal(oldShares),new BigDecimal(newShares));
    }

    private static JpxShareRights officialRatios(JpxShareRights.Adjustment... events) {
        var rights = completeRights();
        return new JpxShareRights(rights.coveredCodes(),rights.months(),rights.notices(),
                rights.issuerReviews(),java.util.List.of(events));
    }

    @Test public void splitPreviewMatchesEconomicallyEquivalentUnsplitValuation() {
        var event = ratio("1","2");
        var annual = EdinetValuationBridge.previewAdjusted(facts("Japan GAAP","consolidated"),
                FILING,"1234",DAY,officialRatios(event),java.util.List.of(event,ratio("100","200")));
        assertNotNull(annual);
        assertEquals(1,annual.adjustments().size());
        assertEquals(0,new BigDecimal("50").compareTo(annual.eps()));
        assertEquals(0,new BigDecimal("500").compareTo(annual.bps()));
        assertNull(annual.operating());
        var raw = EdinetValuationBridge.preview(facts("Japan GAAP","consolidated"),FILING,"1234",DAY);
        assertEquals(raw.level(DAY,new BigDecimal("400")),annual.level(DAY,new BigDecimal("200")));
    }

    @Test public void consolidationPreviewMatchesEconomicallyEquivalentUnadjustedValuation() {
        var event = ratio("5","1");
        var annual = EdinetValuationBridge.previewAdjusted(facts("Japan GAAP","consolidated"),
                FILING,"1234",DAY,officialRatios(event),java.util.List.of(event));
        assertNotNull(annual);
        var raw = EdinetValuationBridge.preview(facts("Japan GAAP","consolidated"),FILING,"1234",DAY);
        assertEquals(raw.level(DAY,new BigDecimal("400")),annual.level(DAY,new BigDecimal("2000")));
    }

    @Test public void splitPreviewRejectsUnofficialAndConflictingRatios() {
        var event = ratio("1","2");
        var inputs = facts("Japan GAAP","consolidated");
        assertNull(EdinetValuationBridge.previewAdjusted(inputs,FILING,"1234",DAY,
                completeRights(),java.util.List.of(event)));
        assertNull(EdinetValuationBridge.previewAdjusted(inputs,FILING,"1234",DAY,
                officialRatios(event),java.util.List.of(ratio("1","3"))));
        assertNull(EdinetValuationBridge.previewAdjusted(inputs,FILING,"1234",DAY,
                officialRatios(event,ratio("1","3")),java.util.List.of(event)));
    }

    @Test public void adjustedSharePreviewHandlesSplitsConsolidationsAndDuplicates() {
        var input = facts("Japan GAAP","consolidated");
        var split = ratio("1","2");
        var consolidation = ratio("5","1");
        assertEquals(new BigDecimal("2000000"),EdinetValuationBridge.previewAdjustedShares(
                input,FILING,"1234",DAY,officialRatios(split),java.util.List.of(split,ratio("100","200"))));
        assertEquals(new BigDecimal("200000"),EdinetValuationBridge.previewAdjustedShares(
                input,FILING,"1234",DAY,officialRatios(consolidation),java.util.List.of(consolidation)));
        var later = new JpxShareRights.Adjustment("1234",DAY.minusDays(4),DAY.minusDays(1),
                new BigDecimal("2"),new BigDecimal("3"));
        assertEquals(new BigDecimal("3000000"),EdinetValuationBridge.previewAdjustedShares(
                input,FILING,"1234",DAY,officialRatios(split,later),java.util.List.of(split,later)));
        var fractional = ratio("3","1");
        assertNull(EdinetValuationBridge.previewAdjustedShares(input,FILING,"1234",DAY,
                officialRatios(fractional),java.util.List.of(fractional)));
        assertNull(EdinetValuationBridge.previewAdjustedShares(input,FILING,"1234",DAY,
                completeRights(),java.util.List.of(split)));
    }
}
