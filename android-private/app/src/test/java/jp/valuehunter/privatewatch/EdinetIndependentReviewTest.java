package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public final class EdinetIndependentReviewTest {
    private static final LocalDate DAY = LocalDate.of(2026,6,26);
    private static final EdinetAnnualDirectory.Filing FILING = new EdinetAnnualDirectory.Filing(
            "1234","E12345","S100AAAA","",LocalDate.of(2025,4,1),
            LocalDate.of(2026,3,31),DAY.minusDays(1).atStartOfDay(),false,true,true);
    private static final EdinetCsvFacts.Facts FACTS = new EdinetCsvFacts.Facts(
            new BigDecimal("100"),new BigDecimal("1000"),null,null,null,null,
            BigDecimal.TEN,"consolidated","Japan GAAP");
    private static final JpxShareRights RIGHTS = new JpxShareRights(Set.of("1234"),
            Set.of(YearMonth.of(2026,4),YearMonth.of(2026,5),YearMonth.of(2026,6)),List.of());
    private static final JpxDisclosureCalendar.Day EMPTY = new JpxDisclosureCalendar.Day(Set.of(),Set.of(),Set.of());
    private static final Map<LocalDate,JpxDisclosureCalendar.Day> UPDATES = Map.of(DAY.minusDays(1),EMPTY,DAY,EMPTY);
    private static EdinetIndependentReview.Result evaluate(String close, EdinetAnnualDirectory.Filing fresh,
            Map<String,EdinetAnnualDirectory.Filing> selected, Map<LocalDate,JpxDisclosureCalendar.Day> updates) {
        return EdinetIndependentReview.evaluate("1234",DAY,close == null ? null : new BigDecimal(close),
                FILING,FACTS,selected,fresh,RIGHTS,updates,null,null,null);
    }
    @Test public void usesExistingValuationThresholds() {
        for (String price : List.of("1000","1200","1600","100000")) {
            var result = evaluate(price,FILING,Map.of("1234",FILING),UPDATES);
            assertEquals("",result.hold());
            assertEquals(ValueCandidateScreen.assess(new BigDecimal(price),FACTS.eps(),FACTS.bps()),result.level());
        }
    }
    @Test public void missingOrChangedPublicationCannotPass() {
        assertEquals("unverified_publication",evaluate("1000",null,Map.of("1234",FILING),UPDATES).hold());
        assertEquals("unverified_publication",evaluate("1000",FILING,Map.of(),UPDATES).hold());
        var other = new EdinetAnnualDirectory.Filing("1234","E12345","S100AAAB","",
                FILING.periodStart(),FILING.periodEnd(),FILING.submitted(),false,true,true);
        assertEquals("unverified_publication",evaluate("1000",other,Map.of("1234",FILING),UPDATES).hold());
    }
    @Test public void gapsAndInvalidPricesCannotPass() {
        assertEquals("unverified_disclosure_window",evaluate("1000",FILING,Map.of("1234",FILING),Map.of()).hold());
        for (String price : new String[]{null,"0","-1"})
            assertEquals("unverified_close",evaluate(price,FILING,Map.of("1234",FILING),UPDATES).hold());
        assertEquals("outside_budget",evaluate("100001",FILING,Map.of("1234",FILING),UPDATES).hold());
    }
}
