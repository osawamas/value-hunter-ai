package jp.valuehunter.privatewatch;

import java.io.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipInputStream;

/** Conservative extraction of standard Japanese-GAAP summary facts; not yet a valuation input. */
final class EdinetCsvFacts {
    private static final int MAX_EXPANDED = 48 * 1024 * 1024;
    private static final int MAX_ENTRIES = 128;
    private static final String PREFIX = "jpcrp_cor:";
    private static final List<String> HEADER = List.of("要素ID","項目名","コンテキストID","相対年度",
            "連結・個別","期間・時点","ユニットID","単位","値");
    record Facts(BigDecimal eps, BigDecimal bps, BigDecimal revenue, BigDecimal cash,
                 BigDecimal assets, BigDecimal netAssets, BigDecimal shares, String reportingScope, String accountingStandard) {
        Facts(BigDecimal eps, BigDecimal bps, BigDecimal revenue, BigDecimal cash,
              BigDecimal assets, BigDecimal netAssets, BigDecimal shares, String reportingScope) {
            this(eps,bps,revenue,cash,assets,netAssets,shares,reportingScope,"");
        }
        Facts(BigDecimal eps, BigDecimal bps, BigDecimal revenue, BigDecimal cash,
              BigDecimal assets, BigDecimal netAssets, BigDecimal shares) {
            this(eps,bps,revenue,cash,assets,netAssets,shares,"");
        }
    }

    /** Structural eligibility only; publication, accounting basis and share rights
     * must be independently established before these facts enter formal valuation. */
    static String structuralHold(Facts facts) {
        if (facts == null || facts.eps() == null || facts.bps() == null)
            return "missing_per_share_facts";
        if (facts.shares() == null || facts.shares().signum() <= 0
                || facts.shares().stripTrailingZeros().scale() > 0)
            return "unverified_issued_shares";
        if (facts.assets() != null && facts.assets().signum() <= 0)
            return "invalid_assets";
        if (facts.assets() != null && facts.netAssets() != null
                && facts.netAssets().compareTo(facts.assets()) > 0)
            return "inconsistent_net_assets";
        return "";
    }

    /** Independent fiscal facts gate. Passing does not establish publication or share-rights eligibility. */
    static String independentFactsHold(Facts facts, EdinetAnnualDirectory.Filing filing,
                                       String expectedCode, LocalDate valuationDay) {
        String structural = structuralHold(facts);
        if (!structural.isEmpty()) return structural;
        if (filing == null || valuationDay == null || filing.correction() || !filing.csv()
                || !filing.code().equals(expectedCode)
                || !filing.edinetCode().matches("E[0-9]{5}")
                || !filing.documentId().matches("[A-Z0-9]{8}")
                || !filing.submitted().toLocalDate().isBefore(valuationDay)
                || filing.periodEnd().isAfter(filing.submitted().toLocalDate())
                || filing.periodEnd().isBefore(valuationDay.minusMonths(16)))
            return "unverified_filing";
        long days = java.time.temporal.ChronoUnit.DAYS.between(filing.periodStart(),filing.periodEnd()) + 1;
        if (days < 350 || days > 380) return "unmatched_period";
        if (!"Japan GAAP".equals(facts.accountingStandard())) return "unverified_accounting_standard";
        if (!"consolidated".equals(facts.reportingScope()) && !"standalone".equals(facts.reportingScope()))
            return "unverified_reporting_scope";
        return "";
    }

    /** Do not infer an adjusted EDINET share basis from the exchange ratio alone. */
    static String independentShareBasisHold(Facts facts, EdinetAnnualDirectory.Filing filing,
                                            String code, LocalDate day, JpxShareRights rights) {
        String hold = independentFactsHold(facts, filing, code, day);
        if (!hold.isEmpty()) return hold;
        if (rights == null || !rights.holdReason(code, filing.periodEnd(), day).isEmpty())
            return "unverified_share_basis";
        if (rights.firstUnadjustedChange(code, filing.periodEnd(), day, List.of()) != null)
            return "share_basis_review_required";
        return "";
    }

    /** A dated, complete disclosure window is required after the EDINET submission.
     * Same-day notices are ambiguous without intraday reconciliation; fail closed. */
    static String independentDisclosureHold(EdinetAnnualDirectory.Filing filing, String code,
            LocalDate day, Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
        if (filing == null || day == null || updates == null || !filing.code().equals(code)
                || !filing.submitted().toLocalDate().isBefore(day))
            return "unverified_filing";
        LocalDate start = filing.submitted().toLocalDate();
        if (start.isBefore(day.minusMonths(16))) return "unverified_disclosure_window";
        for (LocalDate date = start; !date.isAfter(day); date = date.plusDays(1)) {
            var update = updates.get(date);
            if (update == null || update.rights() == null || update.annual() == null
                    || update.dilution() == null) return "unverified_disclosure_window";
            if (update.rights().contains(code) || update.dilution().contains(code))
                return "share_basis_review_required";
            if (update.annual().contains(code)) return "new_annual_review_required";
        }
        return "";
    }

    /** An archive can bridge a historical gap only when its issuer and coverage
     * were separately verified. A parsed page alone is not a coverage certificate. */
    static String independentArchiveHold(EdinetAnnualDirectory.Filing filing, String code,
            LocalDate through, String verifiedCode, JpxIssuerArchive.Page page,
            JpxIssuerArchive.Review coverage) {
        if (filing == null || through == null || !filing.code().equals(code)
                || !code.equals(verifiedCode)) return "unverified_filing";
        LocalDate start = filing.submitted().toLocalDate();
        if (through.isBefore(start) || page == null || coverage == null
                || !coverage.covers(start,through)) return "unverified_disclosure_window";
        for (var disclosure : page.disclosures()) {
            if (disclosure.day().isBefore(start) || disclosure.day().isAfter(through)) continue;
            if (JpxIssuerArchive.shareChange(disclosure.title())
                    || JpxIssuerArchive.dilutiveEvent(disclosure.title()))
                return "share_basis_review_required";
            if (JpxIssuerArchive.annualTitle(disclosure.title()))
                return "new_annual_review_required";
        }
        return "";
    }

    /** Combine a separately verified historical archive with complete recent daily lists.
     * Never let an archive certificate suppress an adverse event in an overlapping daily list. */
    static String independentCombinedDisclosureHold(EdinetAnnualDirectory.Filing filing, String code,
            LocalDate day, Map<LocalDate, JpxDisclosureCalendar.Day> updates,
            String verifiedCode, JpxIssuerArchive.Page page, JpxIssuerArchive.Review coverage) {
        if (filing == null || day == null || updates == null || !filing.code().equals(code)
                || !filing.submitted().toLocalDate().isBefore(day))
            return "unverified_filing";
        LocalDate start = filing.submitted().toLocalDate();
        if (start.isBefore(day.minusMonths(16))) return "unverified_disclosure_window";
        LocalDate archiveEnd = null;
        if (coverage != null && coverage.through().isBefore(day)
                && !coverage.through().isBefore(start) && coverage.covers(start,coverage.through())) {
            String hold = independentArchiveHold(filing,code,coverage.through(),verifiedCode,page,coverage);
            if (!hold.isEmpty()) return hold;
            archiveEnd = coverage.through();
        }
        for (LocalDate date = start; !date.isAfter(day); date = date.plusDays(1)) {
            var update = updates.get(date);
            boolean complete = update != null && update.rights() != null
                    && update.annual() != null && update.dilution() != null;
            if (update != null) {
                if ((update.rights() != null && update.rights().contains(code))
                        || (update.dilution() != null && update.dilution().contains(code)))
                    return "share_basis_review_required";
                if (update.annual() != null && update.annual().contains(code))
                    return "new_annual_review_required";
            }
            if (!complete && (archiveEnd == null || date.isAfter(archiveEnd)))
                return "unverified_disclosure_window";
        }
        return "";
    }

    /** Cross-source corroboration only. Never infers a reporting basis from matching values.
     * The EDINET basis and issuer match must be independently established by the caller. */
    static String corroborationHold(Facts facts, EdinetAnnualDirectory.Filing filing,
                                    JpxAnnualSummary.Annual annual, String verifiedBasis,
                                    LocalDate valuationDay) {
        String structural = structuralHold(facts);
        if (!structural.isEmpty()) return structural;
        if (filing == null || filing.correction() || !filing.csv() || valuationDay == null
                || !filing.submitted().toLocalDate().isBefore(valuationDay))
            return "unverified_filing";
        if (annual == null || !annual.usable(valuationDay)
                || !filing.periodEnd().equals(annual.end())) return "unmatched_period";
        if (verifiedBasis == null || verifiedBasis.isEmpty()
                || !verifiedBasis.equals(annual.reportingBasis())
                || !verifiedBasis.equals("ConsolidatedMember/NetIncomePerShare")
                && !verifiedBasis.equals("NonConsolidatedMember/NetIncomePerShare"))
            return "unverified_reporting_basis";
        // Only Japanese-GAAP summary tags are currently extracted.
        if (!"Japan GAAP".equals(facts.accountingStandard())) return "unverified_accounting_standard";
        String expectedScope = verifiedBasis.startsWith("ConsolidatedMember/")
                ? "consolidated" : "standalone";
        if (!expectedScope.equals(facts.reportingScope())) return "unverified_reporting_scope";
        // Do not equate raw numbers across an adjusted share basis.
        if (annual.adjustments() == null || !annual.adjustments().isEmpty())
            return "share_basis_review_required";
        if (!sameNumber(facts.eps(), annual.eps()) || !sameNumber(facts.bps(), annual.bps()))
            return "per_share_mismatch";
        if (annual.operating() == null || !sameNumber(facts.shares(), annual.operating().issuedShares()))
            return "issued_shares_mismatch";
        return "";
    }

    private static boolean sameNumber(BigDecimal a, BigDecimal b) {
        return a != null && b != null && a.compareTo(b) == 0;
    }

    static Facts read(byte[] archive, EdinetAnnualDirectory.Filing filing) throws IOException {
        EdinetClient.requireZip(archive);
        if (filing == null || filing.correction() || !filing.csv()) throw new IOException("Ineligible filing");
        var values = new HashMap<String, BigDecimal>();
        var conflicts = new HashSet<String>();
        var basis = new HashSet<String>();
        var standards = new HashSet<String>();
        int count = 0, total = 0, matched = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (++count > MAX_ENTRIES) throw new IOException("Too many EDINET entries");
                String name = entry.getName();
                boolean target = !entry.isDirectory() && name.startsWith("XBRL_TO_CSV/")
                        && name.substring("XBRL_TO_CSV/".length()).matches(
                        "jpcrp030000-asr-[A-Za-z0-9_-]+\\.csv")
                        && name.contains("_" + filing.edinetCode() + "-")
                        && name.contains("_" + filing.periodEnd() + "_");
                byte[] bytes = EdinetClient.boundedRead(zip, Math.max(1, MAX_EXPANDED - total));
                total += bytes.length;
                if (total > MAX_EXPANDED) throw new IOException("EDINET archive exceeds limit");
                if (target) {
                    if (++matched != 1) throw new IOException("Ambiguous annual CSV");
                    parse(bytes, values, conflicts, basis, standards);
                }
                zip.closeEntry();
            }
        }
        if (matched != 1) throw new IOException("Annual CSV unavailable");
        for (String key : conflicts) values.remove(key);
        return new Facts(values.get("eps"), values.get("bps"), values.get("revenue"), values.get("cash"),
                values.get("assets"), values.get("netAssets"), values.get("shares"),
                basis.size() == 1 && !conflicts.contains("eps") && !conflicts.contains("bps")
                        && values.containsKey("eps") && values.containsKey("bps") ? basis.iterator().next() : "",
                standards.size() == 1 ? standards.iterator().next() : "");
    }

    private static void parse(byte[] bytes, Map<String, BigDecimal> values, Set<String> conflicts, Set<String> basis, Set<String> standards) throws IOException {
        if ((bytes.length & 1) != 0) throw new IOException("Invalid UTF-16 data");
        String body;
        try {
            body = StandardCharsets.UTF_16LE.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IOException("Invalid EDINET encoding");
        }
        if (body.startsWith("\uFEFF")) body = body.substring(1);
        try (var reader = new PushbackReader(new StringReader(body), 1)) {
            if (!HEADER.equals(row(reader))) throw new IOException("Unexpected EDINET CSV header");
            int rows = 0;
            for (var cells = row(reader); cells != null; cells = row(reader)) {
                if (++rows > 300000 || cells.size() != 9) throw new IOException("Invalid EDINET CSV row");
                String tag = cells.get(0), context = cells.get(2), unit = cells.get(6);
                if ("jpdei_cor:AccountingStandardsDEI".equals(tag) && "FilingDateInstant".equals(context)) {
                    String standard = cells.get(8);
                    standards.add(Set.of("Japan GAAP","IFRS","US GAAP").contains(standard) ? standard : "");
                    continue;
                }
                if (!tag.startsWith(PREFIX)) continue;
                String key = switch (tag.substring(PREFIX.length())) {
                    case "BasicEarningsLossPerShareSummaryOfBusinessResults" -> "eps";
                    case "NetAssetsPerShareSummaryOfBusinessResults" -> "bps";
                    case "NetSalesSummaryOfBusinessResults" -> "revenue";
                    case "NetCashProvidedByUsedInOperatingActivitiesSummaryOfBusinessResults" -> "cash";
                    case "TotalAssetsSummaryOfBusinessResults" -> "assets";
                    case "NetAssetsSummaryOfBusinessResults" -> "netAssets";
                    case "TotalNumberOfIssuedSharesSummaryOfBusinessResults" -> "shares";
                    default -> "";
                };
                if (key.isEmpty()) continue;
                if (!"当期".equals(cells.get(3))) continue;
                boolean duration = Set.of("eps","revenue","cash").contains(key);
                String expected = duration ? "CurrentYearDuration" : "CurrentYearInstant";
                if ("shares".equals(key)) {
                    if (!context.equals(expected + "_NonConsolidatedMember")) continue;
                    if (!"shares".equals(unit)) continue;
                } else {
                    if (!context.equals(expected)) continue;
                    if (Set.of("eps","bps").contains(key)) {
                        if (!"JPYPerShare".equals(unit)) continue;
                    } else if (!"JPY".equals(unit)) continue;
                }
                String raw = cells.get(8);
                BigDecimal number;
                if ("-".equals(raw)) continue; // Missing or inapplicable is not a verified zero.
                else {
                    if (!raw.matches("-?[0-9]{1,24}(?:\\.[0-9]{1,10})?")) continue;
                    number = new BigDecimal(raw);
                }
                // Record explicit per-share row scope; do not infer the accounting standard from a tag.
                if ("eps".equals(key) || "bps".equals(key)) {
                    String scope = cells.get(4);
                    basis.add("連結".equals(scope) ? "consolidated" : "個別".equals(scope) ? "standalone" : "");
                }
                var previous = values.putIfAbsent(key, number);
                if (previous != null && previous.compareTo(number) != 0) conflicts.add(key);
            }
        }
    }

    // Quoted TSV supports embedded newlines, tabs and doubled quotation marks.
    static List<String> row(PushbackReader reader) throws IOException {
        var cells = new ArrayList<String>();
        int ch = reader.read();
        if (ch == -1) return null;
        while (true) {
            if (ch != '"') throw new IOException("Expected quoted EDINET field");
            var field = new StringBuilder();
            while (true) {
                ch = reader.read();
                if (ch == -1) throw new IOException("Unclosed EDINET field");
                if (ch == '"') {
                    ch = reader.read();
                    if (ch != '"') break;
                }
                if (field.length() >= 120000) throw new IOException("EDINET field exceeds limit");
                field.append((char) ch);
            }
            cells.add(field.toString());
            if (cells.size() > 9) throw new IOException("Too many EDINET columns");
            if (ch == '\t') { ch = reader.read(); continue; }
            if (ch == '\r') {
                if (reader.read() != '\n') throw new IOException("Invalid EDINET line ending");
                return cells;
            }
            if (ch == '\n' || ch == -1) return cells;
            throw new IOException("Invalid EDINET delimiter");
        }
    }
    private EdinetCsvFacts() {}
}
