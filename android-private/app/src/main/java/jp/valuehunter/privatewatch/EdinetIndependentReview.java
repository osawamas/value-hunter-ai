package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

/** Shadow evaluation only: never writes a formal candidate or sends a notification. */
final class EdinetIndependentReview {
    record Result(String hold, ValueCandidateScreen.Level level) {}

    static Result evaluate(String code, LocalDate day, BigDecimal close,
            EdinetAnnualDirectory.Filing filing, EdinetCsvFacts.Facts facts,
            Map<String, EdinetAnnualDirectory.Filing> selected,
            EdinetAnnualDirectory.Filing freshlyConfirmed,
            JpxShareRights rights, Map<LocalDate, JpxDisclosureCalendar.Day> updates,
            String archiveCode, JpxIssuerArchive.Page archive, JpxIssuerArchive.Review coverage) {
        if (code == null || day == null || filing == null || selected == null
                || !filing.equals(selected.get(code)) || !filing.equals(freshlyConfirmed))
            return held("unverified_publication");
        String hold = EdinetCsvFacts.independentShareBasisHold(facts,filing,code,day,rights);
        if (!hold.isEmpty()) return held(hold);
        hold = EdinetCsvFacts.independentCombinedDisclosureHold(filing,code,day,updates,
                archiveCode,archive,coverage);
        if (!hold.isEmpty()) return held(hold);
        if (close == null || close.signum() <= 0) return held("unverified_close");
        if (close.compareTo(new BigDecimal("100000")) > 0) return held("outside_budget");
        var level = ValueCandidateScreen.assess(close,facts.eps(),facts.bps());
        return level == ValueCandidateScreen.Level.HELD ? held("nonpositive_per_share_facts")
                : new Result("",level);
    }

    private static Result held(String reason) {
        return new Result(reason,ValueCandidateScreen.Level.HELD);
    }

    private EdinetIndependentReview() {}
}
