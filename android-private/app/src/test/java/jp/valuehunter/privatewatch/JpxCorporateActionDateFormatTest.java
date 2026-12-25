package jp.valuehunter.privatewatch;

import org.junit.Test;
import java.time.LocalDate;
import static org.junit.Assert.*;

public class JpxCorporateActionDateFormatTest {
    private static JpxIssuerArchive.Disclosure split(LocalDate released) {
        return new JpxIssuerArchive.Disclosure(released, "株式分割について", null, null, false);
    }

    @Test public void explicitPlannedDates() {
        var d = split(LocalDate.of(2026,10,1));
        String body = "株式分割 基準日（予定日）：２０２６年１１月３０日 効力発生日（予定日）：２０２６年１２月１日";
        var effective = JpxCorporateActionDate.effective(body,d);
        assertEquals(LocalDate.of(2026,12,1),effective);
        assertEquals(LocalDate.of(2026,11,30),JpxCorporateActionDate.recordDay(body,d,effective));
    }

    @Test public void historicEraDates() {
        var d = split(LocalDate.of(2018,10,1));
        String body = "株式分割 基準日平成30年11月30日 効力発生日平成30年12月1日";
        var effective = JpxCorporateActionDate.effective(body,d);
        assertEquals(LocalDate.of(2018,12,1),effective);
        assertEquals(LocalDate.of(2018,11,30),JpxCorporateActionDate.recordDay(body,d,effective));
    }

    @Test public void conflictingDatesStillRejected() {
        var d = split(LocalDate.of(2026,10,1));
        assertNull(JpxCorporateActionDate.effective("株式分割 基準日2026年11月30日 効力発生日2026年12月1日 効力発生日（予定日）2026年12月2日",d));
    }

    @Test public void impossibleEraAndConditionalDatesRejected() {
        var d = split(LocalDate.of(2018,10,1));
        assertNull(JpxCorporateActionDate.effective("株式分割 基準日平成31年5月1日 効力発生日平成31年5月2日",d));
        assertNull(JpxCorporateActionDate.effective("株式分割 株主総会の承認を条件 基準日平成30年11月30日 効力発生日平成30年12月1日",d));
    }

    @Test public void recordDateMustPrecedeEffectiveDate() {
        var d = split(LocalDate.of(2026,10,1));
        assertNull(JpxCorporateActionDate.recordDay("基準日（予定）2026年12月1日",d,LocalDate.of(2026,12,1)));
    }
}
