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
}
