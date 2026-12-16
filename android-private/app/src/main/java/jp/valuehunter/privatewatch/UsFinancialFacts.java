package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

final class UsFinancialFacts {
    record Facts(LocalDate filed, LocalDate equityDate, LocalDate shareDate, BigDecimal shares,
                 BigDecimal profit, BigDecimal equity, String accession,
                 String sharesBasis, boolean reconciledParentAmounts, String profitBasis) {}

    record Filing(LocalDate periodEnd, LocalDate filed, String form, String accession) {}
    record Assessment(Facts facts, String hold, Filing filing) {}

    private record Fact(LocalDate start, LocalDate end, LocalDate filed,
                        String form, String accession, BigDecimal value, boolean reconciled) {}

    static boolean matchesIssuer(JSONObject payload, int cik) {
        String value = String.valueOf(payload.opt("cik"));
        return value.matches("[0-9]{1,10}") && Long.parseLong(value) == cik;
    }

    static Facts read(JSONObject payload, int cik, LocalDate session) throws JSONException {
        return assess(payload, cik, session).facts();
    }

    static Assessment assess(JSONObject payload, int cik, LocalDate session) throws JSONException {
        if (!matchesIssuer(payload, cik)) throw new JSONException("SEC issuer mismatch");
        var document = payload.getJSONObject("facts");
        // Preserve an already complete set of directly reported figures.
        var primary = assess(document, session, false, false);
        if (primary.facts() != null) return primary;
        var domestic = assess(document, session, true, false);
        if (domestic.facts() != null) return domestic;
        // A foreign annual report can supply a complete independent set even when
        // domestic facts exist but lack compatible shares or profit. Never mix regimes.
        var foreign = assess(document, session, true, true);
        return foreign.facts() == null ? domestic : foreign;
    }

    // Each metric has its own filing anchor. A missing sales or equity tag cannot
    // remove independently reported cash flow or earnings.
    static JSONObject independentFacts(JSONObject payload, LocalDate day) throws JSONException {
        return independentFacts(payload, day, true);
    }

    static JSONObject independentFacts(JSONObject payload, LocalDate day, boolean expanded) throws JSONException {
        var document = payload.getJSONObject("facts");
        var result = new JSONObject();
        addIndependentFacts(result, document, day, false, false, expanded);
        if (expanded) {
            addIndependentFacts(result, document, day, true, false, true);
            addIndependentFacts(result, document, day, true, true, true);
        }
        return result;
    }

    private static void addIndependentFacts(JSONObject result, JSONObject document, LocalDate day,
                                            boolean foreign, boolean ifrs, boolean expanded) throws JSONException {
        var gaap = document.optJSONObject(ifrs ? "ifrs-full" : "us-gaap");
        if (gaap == null) return;
        var eps = annualEpsFacts(gaap, day, foreign, ifrs);
        var anchor = latest(eps, true);
        if (!result.has("eps") && anchor != null && !anchor.end.isBefore(day.minusMonths(13))) {
            var values = new JSONArray();
            for (var value : annualSeries(eps, anchor)) values.put(value.toPlainString());
            result.put("eps", metric(anchor).put("series", values));
        }
        var routes = ifrs ? List.of(
                new String[]{"cash_flow", "CashFlowsFromUsedInOperatingActivities"},
                new String[]{"sales", "Revenue"},
                new String[]{"book", "EquityAttributableToOwnersOfParent"},
                new String[]{"cash", "CashAndCashEquivalents"}) : List.of(
                new String[]{"cash_flow", "NetCashProvidedByUsedInOperatingActivities"},
                new String[]{"sales", "RevenueFromContractWithCustomerExcludingAssessedTax", "Revenues", "SalesRevenueNet"},
                new String[]{"book", "StockholdersEquity"},
                new String[]{"cash", "CashAndCashEquivalentsAtCarryingValue"});
        for (String[] route : routes) {
            var existing = result.optJSONObject(route[0]);
            if (existing != null && existing.has("shares")) continue;
            boolean instant = route[0].equals("book") || route[0].equals("cash");
            for (int index = 1; index < route.length; index++) {
                var series = facts(gaap, route[index], "USD", day, foreign).stream()
                        .filter(f -> instant ? f.start == null : annualForm(f.form) && fullYear(f))
                        .collect(Collectors.toList());
                if (expanded && !ifrs && route[0].equals("book")) {
                    reconcileParentAmounts(series,
                            facts(gaap, "StockholdersEquityIncludingPortionAttributableToNoncontrollingInterest",
                                    "USD", day, foreign).stream().filter(f -> f.start == null).collect(Collectors.toList()),
                            facts(gaap, "MinorityInterest", "USD", day, foreign).stream()
                                    .filter(f -> f.start == null).collect(Collectors.toList()));
                }
                if (series.isEmpty()) continue;
                var current = latest(series, !instant);
                if (current == null || current.end.isBefore(instant ? day.minusDays(150) : day.minusMonths(13))) {
                    if (!expanded) break;
                    continue;
                }
                var item = metric(current);
                if (route[0].equals("book") && current.reconciled()) item.put("derived_parent_equity", true);
                var cover = facts(document.optJSONObject("dei"), "EntityCommonStockSharesOutstanding",
                        "shares", day, foreign).stream().filter(f -> sameFiling(f, current)
                                && f.start == null && !f.end.isBefore(current.end)).collect(Collectors.toList());
                var shares = latest(cover, false);
                // A period-end common shares count can supply the basis when cover shares are absent.
                // Never replace conflicting cover values, or assume that issued IFRS shares exclude treasury stock.
                if (expanded && cover.isEmpty() && !ifrs) {
                    shares = one(facts(gaap, "CommonStockSharesOutstanding", "shares", day, foreign).stream()
                            .filter(f -> sameFiling(f, current) && f.start == null && f.end.equals(current.end))
                            .collect(Collectors.toList()));
                }
                if (shares != null && shares.value.signum() > 0 && shares.value.stripTrailingZeros().scale() <= 0)
                    item.put("shares", shares.value.toPlainString());
                var preference = facts(gaap, ifrs ? "PreferenceShares" : "PreferredStockValue", "USD", day, foreign).stream()
                        .anyMatch(f -> sameFiling(f, current) && f.value.signum() != 0);
                var assets = sameInstant(gaap, "Assets", current, day, foreign);
                var liabilities = sameInstant(gaap, "Liabilities", current, day, foreign);
                if (assets != null && liabilities != null && assets.value.signum() > 0 && liabilities.value.signum() >= 0)
                    item.put("sound_balance", liabilities.value.compareTo(assets.value.multiply(new BigDecimal("0.65"))) <= 0);
                if (route[0].equals("book")) {
                    var currentAssets = sameInstant(gaap, "AssetsCurrent", current, day, foreign);
                    if (currentAssets != null && liabilities != null && assets != null
                            && currentAssets.value.signum() >= 0 && liabilities.value.signum() >= 0
                            && currentAssets.value.compareTo(assets.value) <= 0) {
                        item.put("current_assets_after_liabilities",
                                currentAssets.value.subtract(liabilities.value).toPlainString());
                    }
                }
                if (preference) item.put("preferred", true);
                if (route[0].equals("cash") && liabilities != null && liabilities.value.signum() >= 0)
                    item.put("net_cash_floor", current.value.subtract(liabilities.value).toPlainString());
                if (route[0].equals("sales")) {
                    var prior = precedingAnnual(series, current, current.end);
                    if (prior != null) item.put("prior", prior.value.toPlainString())
                            .put("prior_start", prior.start.toString()).put("prior_end", prior.end.toString());
                    var profits = facts(gaap, ifrs ? "ProfitLossAttributableToOwnersOfParent" : "NetIncomeLoss", "USD", day, foreign).stream()
                            .filter(f -> sameFiling(f, current) && fullYear(f)).collect(Collectors.toList());
                    var profit = one(profits.stream().filter(f -> samePeriod(f, current)).collect(Collectors.toList()));
                    var pastProfit = precedingAnnual(profits, current, current.end);
                    if (profit != null) item.put("profit", profit.value.toPlainString());
                    if (pastProfit != null) item.put("prior_profit", pastProfit.value.toPlainString());
                }
                if (route[0].equals("cash_flow")) {
                    var prior = precedingAnnual(series, current, current.end);
                    if (prior != null) item.put("prior", prior.value.toPlainString())
                            .put("prior_start", prior.start.toString()).put("prior_end", prior.end.toString());
                    var capitalSpending = facts(gaap, ifrs ? "PurchaseOfPropertyPlantAndEquipmentClassifiedAsInvestingActivities"
                            : "PaymentsToAcquirePropertyPlantAndEquipment", "USD", day, foreign);
                    var broaderSpending = ifrs ? List.<Fact>of()
                            : facts(gaap, "PaymentsToAcquireProductiveAssets", "USD", day, foreign);
                    var capex = capitalSpendingForPeriod(capitalSpending, broaderSpending, current);
                    if (capex != null && capex.value.signum() >= 0)
                        item.put("fcf", current.value.subtract(capex.value).toPlainString());
                    if (prior != null) {
                        var priorCapex = capitalSpendingForPeriod(capitalSpending, broaderSpending, prior);
                        if (priorCapex != null && priorCapex.value.signum() >= 0)
                            item.put("prior_fcf", prior.value.subtract(priorCapex.value).toPlainString());
                    }
                }
                if (existing == null || item.has("shares")) result.put(route[0], item);
                if (!expanded || item.has("shares")) break;
                if (existing == null) existing = item;
            }
        }
    }

    private static Fact capitalSpendingForPeriod(List<Fact> primary, List<Fact> broader, Fact basis) {
        var matching = primary.stream().filter(f -> samePeriod(f, basis)).collect(Collectors.toList());
        if (!matching.isEmpty()) return one(matching);
        // Broader productive-asset purchases are a conservative cash deduction.
        return one(broader.stream().filter(f -> samePeriod(f, basis)).collect(Collectors.toList()));
    }

    private static JSONObject metric(Fact fact) throws JSONException {
        var result = new JSONObject().put("end", fact.end.toString()).put("filed", fact.filed.toString())
                .put("accession", fact.accession).put("value", fact.value.toPlainString());
        if (fact.start != null) result.put("start", fact.start.toString());
        return result;
    }

    private static Fact sameInstant(JSONObject gaap, String tag, Fact anchor, LocalDate day, boolean foreign) {
        return one(facts(gaap, tag, "USD", day, foreign).stream()
                .filter(f -> sameFiling(f, anchor) && f.start == null && f.end.equals(anchor.end))
                .collect(Collectors.toList()));
    }

    record PartialValue(LocalDate end, LocalDate filed, String accession, List<BigDecimal> eps,
                        Integer cash, Integer balance) {}

    // Directly reported annual EPS is independent of the market-cap/share-count join.
    static PartialValue partialValue(JSONObject payload, int cik, LocalDate day) {
        if (!matchesIssuer(payload,cik)) return null;
        var document=payload.optJSONObject("facts");
        var gaap=document==null?null:document.optJSONObject("us-gaap");
        var domestic = partialAnnual(gaap, day, false, false);
        if (domestic != null) return domestic;
        var foreign = partialAnnual(gaap, day, true, false);
        if (foreign != null || !annualEpsFacts(gaap, day, false, false).isEmpty()
                || !annualEpsFacts(gaap, day, true, false).isEmpty()) return foreign;
        return partialAnnual(document == null ? null : document.optJSONObject("ifrs-full"), day, true, true);
    }

    private static PartialValue partialAnnual(JSONObject namespace, LocalDate day, boolean foreign, boolean ifrs) {
        var rows = annualEpsFacts(namespace, day, foreign, ifrs);
        var anchor = latest(rows, true);
        if (anchor == null || anchor.end.isBefore(day.minusMonths(16))) return null;
        var history = annualHistory(namespace, day, anchor, annualSeries(rows, anchor), foreign, ifrs);
        return new PartialValue(anchor.end, anchor.filed, anchor.accession,
                history.annualEps(), history.cash(), history.balance());
    }

    record OperatingEvidence(BigDecimal cashNow, BigDecimal cashPrior, BigDecimal salesNow,
                             BigDecimal salesPrior, LocalDate end, BigDecimal operatingProfit,
                             BigDecimal priorOperatingProfit, boolean repurchasedShares) {}
    record OperatingOnly(OperatingEvidence evidence, BigDecimal shares, LocalDate shareDate,
                         LocalDate filed, String accession, int balance) {}

    static OperatingOnly operatingWithoutParentEquity(JSONObject payload, int cik, LocalDate day) {
        if (!matchesIssuer(payload, cik)) return null;
        var document = payload.optJSONObject("facts");
        if (document == null) return null;
        var domestic = operatingWithoutParentEquity(document, day, false, false);
        if (domestic != null) return domestic;
        var foreign = operatingWithoutParentEquity(document, day, true, false);
        return foreign != null ? foreign : operatingWithoutParentEquity(document, day, true, true);
    }

    private static OperatingOnly operatingWithoutParentEquity(JSONObject document, LocalDate day,
                                                               boolean foreign, boolean ifrs) {
        var gaap = document.optJSONObject(ifrs ? "ifrs-full" : "us-gaap");
        var anchor = latest(facts(gaap, "Assets", "USD", day, foreign).stream()
                .filter(row -> annualForm(row.form) && row.start == null).collect(Collectors.toList()), false);
        if (anchor == null || anchor.end.isBefore(day.minusMonths(13)) || anchor.value.signum() <= 0) return null;
        var liabilities = one(facts(gaap, "Liabilities", "USD", day, foreign).stream()
                .filter(row -> samePeriod(row, anchor) && row.start == null).collect(Collectors.toList()));
        if (liabilities == null || liabilities.value.signum() < 0
                || liabilities.value.compareTo(anchor.value.multiply(new BigDecimal("0.65"))) > 0) return null;
        if (facts(gaap, ifrs ? "PreferenceShares" : "PreferredStockValue", "USD", day, foreign).stream()
                .anyMatch(row -> sameFiling(row, anchor) && row.value.signum() != 0)) return null;
        var shares = one(facts(document.optJSONObject("dei"), "EntityCommonStockSharesOutstanding",
                "shares", day, foreign).stream().filter(row -> sameFiling(row, anchor) && row.start == null
                        && !row.end.isBefore(anchor.end)).collect(Collectors.toList()));
        if (shares == null || shares.value.signum() <= 0
                || shares.value.stripTrailingZeros().scale() > 0) return null;
        var evidence = annualHistory(gaap, day, anchor, List.of(), foreign, ifrs).operating();
        if (evidence == null) return null;
        int balance = liabilities.value.compareTo(anchor.value.multiply(new BigDecimal("0.50"))) <= 0 ? 100 : 70;
        return new OperatingOnly(evidence, shares.value, shares.end, anchor.filed, anchor.accession, balance);
    }

    record MeterHistory(List<BigDecimal> annualEps, Integer cash, Integer balance, OperatingEvidence operating) {
        MeterHistory(List<BigDecimal> annualEps, Integer cash, Integer balance) {
            this(annualEps, cash, balance, null);
        }
    }

    static MeterHistory meterHistory(JSONObject payload, LocalDate day) {
        var document = payload.optJSONObject("facts");
        var gaap = document == null ? null : document.optJSONObject("us-gaap");
        var domestic = annualMeterHistory(gaap, day, false);
        // Only fall back to foreign annual reports when domestic evidence is absent.
        // Do not combine EPS or cash observations from different reporting regimes.
        if (!domestic.annualEps().isEmpty() || domestic.cash() != null || domestic.balance() != null)
            return domestic;
        return annualMeterHistory(gaap, day, true);
    }

    private static List<Fact> annualEpsFacts(JSONObject gaap, LocalDate day, boolean foreign, boolean ifrs) {
        var basic=facts(gaap, ifrs ? "BasicEarningsLossPerShare" : "EarningsPerShareBasic", "USD/shares", day, foreign).stream()
                .filter(row -> annualForm(row.form) && fullYear(row)).collect(Collectors.toList());
        // Diluted EPS is a separately reported valuation denominator. Never mix
        // basic and diluted observations in a comparison or bypass ambiguous basic facts.
        if (!basic.isEmpty()) return basic;
        return facts(gaap, ifrs ? "DilutedEarningsLossPerShare" : "EarningsPerShareDiluted", "USD/shares", day, foreign).stream()
                .filter(row -> annualForm(row.form) && fullYear(row)).collect(Collectors.toList());
    }

    private static MeterHistory annualMeterHistory(JSONObject gaap, LocalDate day, boolean foreign) {
        var eps = annualEpsFacts(gaap, day, foreign, false);
        var latest = latest(eps, true);
        if (latest == null || latest.end.isBefore(day.minusMonths(16))) {
            // EPS is still required for the profit-continuity score. Independently
            // available annual cash and balance evidence must not be discarded.
            var annualEquity = latest(facts(gaap, "StockholdersEquity", "USD", day, foreign).stream()
                    .filter(row -> annualForm(row.form) && row.start == null)
                    .collect(Collectors.toList()), false);
            if (annualEquity == null || annualEquity.end.isBefore(day.minusMonths(16)))
                return new MeterHistory(List.of(), null, null);
            return annualHistory(gaap, day, annualEquity, List.of(), foreign, false);
        }
        return annualHistory(gaap, day, latest, annualSeries(eps, latest), foreign, false);
    }

    private static List<BigDecimal> annualSeries(List<Fact> eps, Fact latest) {
        // The same filing reports prior per-share values on the current share basis.
        var series = new ArrayList<BigDecimal>();
        series.add(latest.value);
        var end = latest.end;
        for (int index = 0; index < 2; index++) {
            var prior = precedingAnnual(eps, latest, end);
            if (prior == null) break;
            series.add(prior.value);
            end = prior.end;
        }
        return List.copyOf(series);
    }

    private static MeterHistory annualHistory(JSONObject gaap, LocalDate day, Fact latest, List<BigDecimal> series, boolean foreign, boolean ifrs) {
        var cash = facts(gaap, ifrs ? "CashFlowsFromUsedInOperatingActivities"
                : "NetCashProvidedByUsedInOperatingActivities", "USD", day, foreign).stream()
                .filter(row -> sameFiling(row, latest) && fullYear(row)).collect(Collectors.toList());
        var cashNow = one(cash.stream().filter(row -> row.end.equals(latest.end))
                .collect(Collectors.toList()));
        var cashPrior = precedingAnnual(cash, latest, latest.end);
        Integer cashScore = null;
        if (cashNow != null && cashPrior != null) {
            cashScore = cashNow.value.signum() > 0 && cashPrior.value.signum() > 0 ? 100
                    : cashNow.value.signum() < 0 && cashPrior.value.signum() < 0 ? 0 : 50;
        }
        // Verify balance-sheet evidence from the same filing and fiscal period as the EPS
        // comparison. Missing/ambiguous assets are unknown, never treated as positive.
        var equityRows = facts(gaap, ifrs ? "EquityAttributableToOwnersOfParent"
                : "StockholdersEquity", "USD", day, foreign).stream()
                .filter(row -> sameFiling(row, latest) && row.start == null
                        && row.end.equals(latest.end)).collect(Collectors.toList());
        var assetRows = facts(gaap, "Assets", "USD", day, foreign).stream()
                .filter(row -> sameFiling(row, latest) && row.start == null
                        && row.end.equals(latest.end)).collect(Collectors.toList());
        var currentEquity = one(equityRows);
        var currentAssets = one(assetRows);
        Integer balanceScore = null;
        if (currentEquity != null && currentEquity.value.signum() <= 0) balanceScore = 0;
        if (currentEquity != null && currentAssets != null
                && currentEquity.value.signum() > 0 && currentAssets.value.signum() > 0
                && currentEquity.value.compareTo(currentAssets.value) <= 0) {
            // Conservative capital-adequacy proxy, not a banking/regulatory rating.
            double ratio = currentEquity.value.divide(currentAssets.value,
                    java.math.MathContext.DECIMAL64).doubleValue();
            balanceScore = ratio >= 0.40 ? 100 : ratio >= 0.25 ? 70 : ratio >= 0.15 ? 50 : 0;
        }
        OperatingEvidence operating = null;
        if (cashScore != null && cashScore == 100) {
            // Use one revenue concept for both years; conflicting candidates are excluded by one().
            for (String tag : ifrs ? List.of("Revenue") : List.of(
                    "RevenueFromContractWithCustomerExcludingAssessedTax", "Revenues", "SalesRevenueNet")) {
                var revenue = facts(gaap, tag, "USD", day, foreign).stream()
                        .filter(row -> sameFiling(row, latest) && fullYear(row)).collect(Collectors.toList());
                if (revenue.isEmpty()) continue;
                var now = one(revenue.stream().filter(row -> row.end.equals(latest.end)).collect(Collectors.toList()));
                var prior = precedingAnnual(revenue, latest, latest.end);
                if (now != null && prior != null && now.value.signum() > 0 && prior.value.signum() > 0) {
                    var profit = facts(gaap, ifrs ? "ProfitLossFromOperatingActivities" : "OperatingIncomeLoss",
                            "USD", day, foreign).stream().filter(row -> sameFiling(row, latest) && fullYear(row))
                            .collect(Collectors.toList());
                    var operatingNow = one(profit.stream().filter(row -> row.end.equals(latest.end))
                            .collect(Collectors.toList()));
                    var operatingPrior = precedingAnnual(profit, latest, latest.end);
                    var repurchases = one(facts(gaap, ifrs ? "PaymentsToAcquireOrRedeemEntitysShares"
                            : "PaymentsForRepurchaseOfCommonStock", "USD", day, foreign).stream()
                            .filter(row -> sameFiling(row, latest) && fullYear(row) && row.end.equals(latest.end))
                            .collect(Collectors.toList()));
                    operating = new OperatingEvidence(cashNow.value, cashPrior.value, now.value, prior.value,
                            latest.end, operatingNow == null ? null : operatingNow.value,
                            operatingPrior == null ? null : operatingPrior.value,
                            repurchases != null && repurchases.value.signum() > 0
                                    && repurchases.value.compareTo(cashNow.value) <= 0);
                }
                break;
            }
        }
        return new MeterHistory(List.copyOf(series), cashScore, balanceScore, operating);
    }

    private static Fact precedingAnnual(List<Fact> rows, Fact filing, LocalDate end) {
        return one(rows.stream().filter(row -> sameFiling(row, filing))
                .filter(row -> {
                    long gap = java.time.temporal.ChronoUnit.DAYS.between(row.end, end);
                    return gap >= 350 && gap <= 380;
                }).collect(Collectors.toList()));
    }

    private static Assessment assess(JSONObject document, LocalDate session, boolean supplementary,
                                     boolean foreignAnnual) {
        var gaap = document.optJSONObject("us-gaap");
        var equities = facts(gaap, "StockholdersEquity", "USD", session, foreignAnnual);
        if (supplementary) reconcileParentAmounts(equities,
                facts(gaap, "StockholdersEquityIncludingPortionAttributableToNoncontrollingInterest", "USD", session, foreignAnnual),
                facts(gaap, "MinorityInterest", "USD", session, foreignAnnual));
        var equity = latest(equities, false);
        if (equities.isEmpty()) return held("parent_equity_missing");
        if (equity == null || equity.start != null) return held("parent_equity_ambiguous");
        if (equity.end.isBefore(session.minusDays(150))) return held("parent_equity_stale");

        var shareRows = facts(document.optJSONObject("dei"), "EntityCommonStockSharesOutstanding", "shares", session, foreignAnnual);
        var cover = shareRows.stream().filter(f -> sameFiling(f, equity)
                && f.start == null && !f.end.isBefore(equity.end)).collect(Collectors.toList());
        // One filing may contain several as-of dates. Select the most recent
        // cover date, retaining the strict rejection of conflicting same-date values.
        var coverDay = cover.stream().map(Fact::end).max(LocalDate::compareTo).orElse(null);
        var shares = one(cover.stream().filter(row -> row.end.equals(coverDay)).collect(Collectors.toList()));
        String sharesBasis = "cover";
        if (supplementary && cover.isEmpty()) {
            var balanceSheet = facts(gaap, "CommonStockSharesOutstanding", "shares", session, foreignAnnual).stream()
                    .filter(f -> samePeriod(f, equity)).collect(Collectors.toList());
            if (balanceSheet.isEmpty()) return held("shares_for_filing_missing", equity);
            shares = one(balanceSheet);
            sharesBasis = "balance_sheet";
        }
        if (!supplementary && cover.isEmpty()) return held("shares_for_filing_missing", equity);
        if (shares == null || shares.value.signum() <= 0 || shares.value.stripTrailingZeros().scale() > 0) {
            return held("shares_for_filing_ambiguous", equity);
        }

        var preferred = facts(gaap, "PreferredStockValue", "USD", session, foreignAnnual);
        if (preferred.stream().anyMatch(f -> sameFiling(f, equity) && f.end.equals(equity.end)
                && f.value.signum() != 0)) return held("preferred_equity_present");

        var profits = facts(gaap, "NetIncomeLoss", "USD", session, foreignAnnual);
        if (supplementary) reconcileParentAmounts(profits, facts(gaap, "ProfitLoss", "USD", session, foreignAnnual),
                facts(gaap, "NetIncomeLossAttributableToNoncontrollingInterest", "USD", session, foreignAnnual));
        var profit = calculateProfit(profits, equity);
        String profitBasis = "parent_net_income";
        if (supplementary && profit.value == null) {
            // Keep one numerator definition across all periods.
            var commonRows = facts(gaap, "NetIncomeLossAvailableToCommonStockholdersBasic", "USD", session, foreignAnnual);
            var common = calculateProfit(commonRows, equity);
            if (common.value != null) {
                profit = common;
                profitBasis = "income_available_to_common";
            } else {
                var quarters = fourQuarters(profits, equity);
                if (quarters != null) {
                    profit = quarters;
                    profitBasis = "parent_four_quarters";
                } else {
                    quarters = fourQuarters(commonRows, equity);
                    if (quarters != null) {
                        profit = quarters;
                        profitBasis = "income_available_to_common_four_quarters";
                    }
                }
            }
        }
        if (profit.value == null) return held(profit.hold);
        return new Assessment(new Facts(equity.filed, equity.end, shares.end, shares.value, profit.value, equity.value,
                equity.accession, sharesBasis, equity.reconciled || profit.reconciled, profitBasis), "", null);
    }

    private record Profit(BigDecimal value, boolean reconciled, String hold) {
        static Profit held(String reason) {
            return new Profit(null, false, reason);
        }
    }

    private static Profit calculateProfit(List<Fact> profits, Fact equity) {
        var atEnd = profits.stream().filter(f -> sameFiling(f, equity) && f.end.equals(equity.end))
                .collect(Collectors.toList());
        if ("10-K".equals(equity.form) || foreignAnnualForm(equity.form)) {
            var annual = one(atEnd.stream().filter(UsFinancialFacts::fullYear).collect(Collectors.toList()));
            return annual == null ? Profit.held("annual_profit_unconfirmed")
                    : new Profit(annual.value, annual.reconciled, "");
        }
        var annual = latest(profits.stream().filter(f -> "10-K".equals(f.form) && fullYear(f)
                && f.end.isBefore(equity.end) && f.filed.isBefore(equity.filed)).collect(Collectors.toList()), true);
        if (annual == null) return Profit.held("previous_annual_profit_unconfirmed");
        var ytd = one(atEnd.stream().filter(f -> annual.end.plusDays(1).equals(f.start)).collect(Collectors.toList()));
        if (ytd == null) return Profit.held("current_ytd_profit_unconfirmed");
        var prior = one(profits.stream().filter(f -> sameFiling(f, equity) && annual.start.equals(f.start)
                && f.end.isBefore(annual.end)
                && Math.abs(ChronoUnit.DAYS.between(f.end, ytd.end.minusYears(1))) <= 7
                && Math.abs(days(ytd) - days(f)) <= 7).collect(Collectors.toList()));
        if (prior == null) return Profit.held("prior_ytd_profit_unconfirmed");
        return new Profit(annual.value.add(ytd.value).subtract(prior.value),
                annual.reconciled || ytd.reconciled || prior.reconciled, "");
    }

    private static Profit fourQuarters(List<Fact> profits, Fact equity) {
        LocalDate end = equity.end;
        var total = BigDecimal.ZERO;
        boolean reconciled = false;
        for (int index = 0; index < 4; index++) {
            LocalDate endOfQuarter = end;
            boolean current = index == 0;
            var matching = profits.stream().filter(f -> f.start != null && f.end.equals(endOfQuarter)
                    && days(f) >= 77 && days(f) <= 105 && !f.filed.isAfter(equity.filed)
                    && (!current || sameFiling(f, equity))).collect(Collectors.toList());
            var quarter = latest(matching, false);
            if (!current && matching.isEmpty()) quarter = fiscalFourthQuarter(profits, end, equity.filed);
            if (quarter == null) return null;
            reconciled |= quarter.reconciled;
            total = total.add(quarter.value);
            end = quarter.start.minusDays(1);
        }
        long span = ChronoUnit.DAYS.between(end, equity.end);
        return span >= 350 && span <= 380 ? new Profit(total, reconciled, "") : null;
    }

    private static Fact fiscalFourthQuarter(List<Fact> profits, LocalDate end, LocalDate filingCutoff) {
        var annual = latest(profits.stream().filter(f -> "10-K".equals(f.form) && f.end.equals(end)
                && !f.filed.isAfter(filingCutoff) && fullYear(f)).collect(Collectors.toList()), false);
        if (annual == null) return null;
        var throughThird = latest(profits.stream().filter(f -> annual.start.equals(f.start)
                && !f.filed.isAfter(annual.filed) && ("10-Q".equals(f.form) || sameFiling(annual, f))
                && f.end.isBefore(end) && days(f) >= 250 && days(f) <= 295
                && ChronoUnit.DAYS.between(f.end, end) >= 77 && ChronoUnit.DAYS.between(f.end, end) <= 105)
                .collect(Collectors.toList()), false);
        if (throughThird == null) return null;
        return new Fact(throughThird.end.plusDays(1), end, annual.filed, annual.form, annual.accession,
                annual.value.subtract(throughThird.value), annual.reconciled || throughThird.reconciled);
    }

    private static Assessment held(String reason) {
        return new Assessment(null, reason, null);
    }

    private static Assessment held(String reason, Fact equity) {
        return new Assessment(null, reason, new Filing(equity.end, equity.filed, equity.form, equity.accession));
    }

    private static void reconcileParentAmounts(List<Fact> parent, List<Fact> consolidated, List<Fact> minority) {
        var periods = new HashSet<Period>();
        for (var direct : parent) periods.add(Period.of(direct));
        var totals = groupPeriods(consolidated);
        var minorities = groupPeriods(minority);
        totals.forEach((period, items) -> {
            if (periods.contains(period) || !minorities.containsKey(period)) return;
            var total = one(items);
            var component = one(minorities.get(period));
            if (total == null || component == null) return;
            parent.add(new Fact(total.start, total.end, total.filed, total.form, total.accession,
                    total.value.subtract(component.value), true));
        });
    }

    private record Period(LocalDate start, LocalDate end, LocalDate filed, String form, String accession) {
        static Period of(Fact fact) {
            return new Period(fact.start, fact.end, fact.filed, fact.form, fact.accession);
        }
    }

    private static Map<Period, List<Fact>> groupPeriods(List<Fact> facts) {
        return facts.stream().collect(Collectors.groupingBy(Period::of));
    }

    private static boolean samePeriod(Fact first, Fact second) {
        return sameFiling(first, second) && first.end.equals(second.end)
                && Objects.equals(first.start, second.start);
    }

    private static List<Fact> facts(JSONObject namespace, String tag, String unit, LocalDate session,
                                    boolean foreignAnnual) {
        var output = new ArrayList<Fact>();
        var concept = namespace == null ? null : namespace.optJSONObject(tag);
        var units = concept == null ? null : concept.optJSONObject("units");
        JSONArray rows = units == null ? null : units.optJSONArray(unit);
        if (rows == null) return output;
        for (int i = 0; i < rows.length(); i++) {
            var row = rows.optJSONObject(i);
            if (row == null) continue;
            String form = row.optString("form");
            String accession = row.optString("accn");
            boolean eligible = foreignAnnual ? foreignAnnualForm(form) : form.equals("10-K") || form.equals("10-Q");
            if (!eligible || !accession.matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")) continue;
            try {
                LocalDate filed = LocalDate.parse(row.getString("filed"));
                LocalDate end = LocalDate.parse(row.getString("end"));
                LocalDate start = row.has("start") ? LocalDate.parse(row.getString("start")) : null;
                Object value = row.get("val");
                if (!filed.isBefore(session) || end.isAfter(filed) || (start != null && start.isAfter(end))
                        || !(value instanceof Number)) continue;
                output.add(new Fact(start, end, filed, form, accession, new BigDecimal(value.toString()), false));
            } catch (DateTimeParseException | JSONException | NumberFormatException invalid) {
                // Other valid filing records may still contain the requested fiscal period.
            }
        }
        return output;
    }

    private static boolean annualForm(String form) {
        return "10-K".equals(form) || foreignAnnualForm(form);
    }

    private static boolean foreignAnnualForm(String form) {
        return "20-F".equals(form) || "40-F".equals(form);
    }

    private static Fact latest(List<Fact> facts, boolean allowRepeatedAnnual) {
        var order = Comparator.comparing(Fact::end).thenComparing(Fact::filed);
        var latest = facts.stream().max(order).orElse(null);
        if (latest == null) return null;
        var tied = facts.stream().filter(f -> order.compare(f, latest) == 0).collect(Collectors.toList());
        if (allowRepeatedAnnual) {
            if (tied.stream().anyMatch(f -> !Objects.equals(f.start, latest.start) || f.value.compareTo(latest.value) != 0)) return null;
            return latest;
        }
        return one(tied);
    }

    private static Fact one(List<Fact> facts) {
        if (facts.isEmpty()) return null;
        var first = facts.get(0);
        // SEC may repeat the same numeric fact with a different decimal scale.
        // Preserve all period and filing identity checks; conflicting values stay held.
        return facts.stream().allMatch(f -> samePeriod(first, f)
                && first.value.compareTo(f.value) == 0
                && first.reconciled == f.reconciled) ? first : null;
    }

    private static boolean sameFiling(Fact left, Fact right) {
        return left.accession.equals(right.accession) && left.filed.equals(right.filed) && left.form.equals(right.form);
    }

    private static long days(Fact fact) {
        return ChronoUnit.DAYS.between(fact.start, fact.end) + 1;
    }

    private static boolean fullYear(Fact fact) {
        return fact.start != null && days(fact) >= 350 && days(fact) <= 380;
    }
}
