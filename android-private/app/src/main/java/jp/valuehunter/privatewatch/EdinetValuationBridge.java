package jp.valuehunter.privatewatch;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Staging adapter only: never writes the formal finance cache or sends alerts. */
final class EdinetValuationBridge {
    record Review(String hold, JpxAnnualSummary.Annual candidate) {}

    static Review review(EdinetAcquisition.ConfirmedEvidence evidence, String code,
                         LocalDate day, JpxShareRights rights,
                         Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
        return review(evidence, code, day, rights, updates, null, null, null);
    }

    /** Historical coverage must be independently certified for the same issuer.
     * A parsed archive or a share-rights-only review is not such a certificate. */
    static Review review(EdinetAcquisition.ConfirmedEvidence evidence, String code,
                         LocalDate day, JpxShareRights rights,
                         Map<LocalDate, JpxDisclosureCalendar.Day> updates,
                         String verifiedCode, JpxIssuerArchive.Page archive,
                         JpxIssuerArchive.Review coverage) {
        if (evidence == null) return new Review("unverified_filing", null);
        var facts = evidence.facts();
        var filing = evidence.filing();
        String hold = EdinetCsvFacts.independentShareBasisHold(facts, filing, code, day, rights);
        if (!hold.isEmpty()) return new Review(hold, null);
        hold = EdinetCsvFacts.independentCombinedDisclosureHold(filing, code, day, updates,
                verifiedCode, archive, coverage);
        if (!hold.isEmpty()) return new Review(hold, null);
        var annual = preview(facts, filing, code, day);
        // Same-pass confirmation does not certify the whole EDINET publication window.
        return new Review("publication_window_not_certified", annual);
    }

    /** Candidate eligible for downstream review only, never a formal cache write. */
    static Review reviewAcquired(EdinetAcquisition.Progress progress, String code,
                         LocalDate day, JpxShareRights rights,
                         Map<LocalDate, JpxDisclosureCalendar.Day> updates,
                         String verifiedCode, JpxIssuerArchive.Page archive,
                         JpxIssuerArchive.Review coverage) {
        if (progress == null || code == null) return new Review("unverified_filing", null);
        var result = review(progress.confirmedEvidence().get(code), code, day, rights,
                updates, verifiedCode, archive, coverage);
        if (!"publication_window_not_certified".equals(result.hold())) return result;
        if (result.candidate() == null || !progress.fullWindowFresh()) return result;
        // A bounded refresh window is not a live publication certificate.
        return new Review("publication_window_fresh_review_required", result.candidate());
    }

    static JpxAnnualSummary.Annual preview(EdinetCsvFacts.Facts facts,
            EdinetAnnualDirectory.Filing filing, String code, LocalDate day) {
        if (!EdinetCsvFacts.independentFactsHold(facts, filing, code, day).isEmpty()) return null;
        String basis = "consolidated".equals(facts.reportingScope())
                ? "ConsolidatedMember/NetIncomePerShare"
                : "NonConsolidatedMember/NetIncomePerShare";
        var operating = new JpxAnnualSummary.OperatingFacts(facts.cash(), facts.revenue(),
                facts.assets(), facts.netAssets(), facts.shares(), null, null, null);
        return new JpxAnnualSummary.Annual(filing.periodEnd(), filing.submitted().toLocalDate(),
                facts.eps(), facts.bps(), "EDINET:" + filing.documentId(),
                List.of(), basis, operating);
    }

    private EdinetValuationBridge() {}
}
