package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

final class UsDeviceFinancials {
    // Bounded whole-market history now includes short-window shock metadata.
    static final int HISTORY_MAX_BYTES = 4_194_304;
    static final String SEC_DIRECTORY = "https://www.sec.gov/files/company_tickers_exchange.json";
    private enum ScreenHold { SPLIT, PARTIAL, INSUFFICIENT, BOTH, PROFIT, EQUITY, OTHER }

    private static final BigDecimal BUDGET = new BigDecimal("100000");

    private record Registration(int cik, String exchange) {}

    static Map<String, BigDecimal> prices(JSONArray rows) throws JSONException {
        var prices = new HashMap<String, BigDecimal>();
        for (int index = 0; index < rows.length(); index++) {
            var row = rows.getJSONObject(index);
            String symbol = row.getString("symbol");
            double price = row.getDouble("close_usd");
            if (!symbol.matches("[A-Z0-9.$+^=/_-]{1,24}") || !Double.isFinite(price) || price <= 0
                    || prices.put(symbol, BigDecimal.valueOf(price)) != null) {
                throw new JSONException("Invalid US close");
            }
        }
        if (prices.isEmpty()) throw new JSONException("Missing US closes");
        return prices;
    }

    static JSONArray targets(UsMarketCoverage.Directory nyse, UsMarketCoverage.Directory nasdaq,
                             JSONObject directory, Set<String> priced) throws JSONException {
        if (!nyse.date().equals(nasdaq.date()) || !java.util.Collections.disjoint(nyse.listed(), nasdaq.listed())) {
            throw new JSONException("Listing directories disagree");
        }
        var fields = directory.getJSONArray("fields");
        if (fields.length() != 4 || !"cik".equals(fields.getString(0)) || !"name".equals(fields.getString(1))
                || !"ticker".equals(fields.getString(2)) || !"exchange".equals(fields.getString(3))) {
            throw new JSONException("Unexpected SEC listing format");
        }
        var listed = new HashSet<>(nyse.listed());
        listed.addAll(nasdaq.listed());
        var other = new HashSet<>(nyse.other());
        other.addAll(nasdaq.other());
        var registrations = new HashMap<String, Set<Registration>>();
        var issuerSymbols = new HashMap<Integer, Set<String>>();
        var rows = directory.getJSONArray("data");
        if (rows.length() == 0 || rows.length() > 50_000) throw new JSONException("Invalid SEC listing count");
        for (int index = 0; index < rows.length(); index++) {
            var row = rows.getJSONArray(index);
            if (row.length() != 4) throw new JSONException("Invalid SEC listing row");
            int cik = row.getInt(0);
            String symbol = row.getString(2);
            if (cik <= 0 || !symbol.matches("[A-Z0-9.$+^=/_-]{1,24}")) throw new JSONException("Invalid SEC listing");
            if (!listed.contains(symbol) && symbol.matches("[A-Z]+-[A-Z]")) {
                String dotted = symbol.replace('-', '.');
                if (listed.contains(dotted)) symbol = dotted;
            }
            if (!other.contains(symbol)) issuerSymbols.computeIfAbsent(cik, unused -> new HashSet<>()).add(symbol);
            registrations.computeIfAbsent(symbol, unused -> new HashSet<>())
                    .add(new Registration(cik, row.optString(3, "")));
        }
        var symbols = new TreeSet<>(nyse.symbols());
        symbols.addAll(nasdaq.symbols());
        symbols.retainAll(priced);
        var result = new JSONArray();
        for (String symbol : symbols) {
            String exchange = nyse.symbols().contains(symbol) ? "NYSE" : "Nasdaq";
            var candidates = new HashSet<Integer>();
            for (var entry : registrations.getOrDefault(symbol, Set.of())) {
                if (exchange.equals(entry.exchange())) candidates.add(entry.cik());
            }
            if (candidates.size() != 1) continue;
            int cik = candidates.iterator().next();
            if (issuerSymbols.getOrDefault(cik, Set.of()).size() != 1) continue;
            result.put(new JSONObject().put("cik", cik).put("exchange", exchange).put("symbol", symbol));
        }
        if (result.length() > 12_000) throw new JSONException("Too many eligible SEC issuers");
        return result;
    }

    static final int FULL_REFRESH_DAYS = 7;
    static final int METER_EVIDENCE_VERSION = 12;

    static JSONObject startScan(String hash, LocalDate day, JSONArray targets, JSONObject previous,
                                Set<Integer> changed) throws JSONException {
        var matching = new HashMap<String, JSONObject>();
        var cacheReview = new java.util.TreeMap<String, Integer>();
        var fullRefresh = day;
        if (changed != null) {
            fullRefresh = LocalDate.parse(previous.getString("full_refresh_day"));
            var oldResults = previous.getJSONArray("results");
            for (int index = 0; index < oldResults.length(); index++) {
                var item = oldResults.getJSONObject(index);
                // Reuse a dated partial financial row for at most one subsequent session.
                // The caller must have verified the filing index; changed issuers remain excluded.
                boolean crossSession = !day.toString().equals(previous.optString("day"));
                if (item.optBoolean("partial_value") && crossSession) {
                    if (previous.optString("day").isEmpty() || item.has("partial_reuse_day")
                            || item.optBoolean("market_only") || item.optBoolean("disclosure_unavailable")) continue;
                    try {
                        var priorDay = LocalDate.parse(previous.getString("day"));
                        if (!priorDay.isBefore(day) || priorDay.isBefore(day.minusDays(4))) continue;
                    } catch (DateTimeParseException invalid) { continue; }
                    item = new JSONObject(item.toString()).put("partial_reuse_day", day.toString());
                }
                String reason = !reusable(item, day) ? "period_or_filing_date"
                        : !item.has("meter_balance") || item.optInt("meter_evidence_version", 0) != METER_EVIDENCE_VERSION
                        ? "format" : changed.contains(item.getInt("cik")) ? "new_filing" : "";
                if (reason.isEmpty()) matching.put(item.getString("symbol"), item);
                else cacheReview.merge(reason, 1, Integer::sum);
            }
        }
        var refresh = new JSONArray();
        var reused = new JSONArray();
        var reusedHolds = new JSONObject();
        var previousHolds = previous == null ? null : previous.optJSONObject("fetch_holds");
        for (int index = 0; index < targets.length(); index++) {
            var target = targets.getJSONObject(index);
            var cached = matching.get(target.getString("symbol"));
            if (cached != null && cached.getInt("cik") == target.getInt("cik")
                    && cached.getString("exchange").equals(target.getString("exchange"))) {
                reused.put(cached);
                cacheReview.merge(cached.optBoolean("partial_value") ? "partial_reused" : "complete_reused",
                        1, Integer::sum);
                if (cached.optBoolean("partial_value") || cached.optBoolean("market_only")) {
                    String symbol = target.getString("symbol");
                    String reason = previousHolds == null ? "" : previousHolds.optString(symbol, "");
                    if (reason.isEmpty()) reason = cached.optString("strict_hold", "");
                    reusedHolds.put(symbol, reason.isEmpty() ? "unknown" : reason);
                }
            } else {
                refresh.put(target);
                if (cached != null) cacheReview.merge("issuer_or_exchange", 1, Integer::sum);
            }
        }
        if (changed == null) cacheReview.put("refresh_without_verified_cache", refresh.length());
        return new JSONObject().put("cache_review", new JSONObject(cacheReview)).put("hash", hash).put("day", day.toString())
                .put("meter_evidence_version", METER_EVIDENCE_VERSION).put("full_refresh_day", fullRefresh.toString()).put("cursor", 0)
                .put("reused", reused.length()).put("results", reused).put("targets", refresh)
                .put("fetch_holds", reusedHolds);
    }

    static LocalDate reuseFrom(JSONObject previous, LocalDate day) {
        if (previous == null) return null;
        var targets = previous.optJSONArray("targets");
        var results = previous.optJSONArray("results");
        int cursor = previous.optInt("cursor", -1);
        int reused = previous.optInt("reused", 0);
        if (targets == null || results == null || cursor < 0 || cursor > targets.length() || reused < 0
                || reused > results.length() || results.length() > cursor + reused) return null;
        try {
            var old = LocalDate.parse(previous.getString("day"));
            var full = LocalDate.parse(previous.getString("full_refresh_day"));
            return old.isAfter(day) || full.isAfter(old) || !day.isBefore(full.plusDays(FULL_REFRESH_DAYS))
                    ? null : old;
        } catch (JSONException | DateTimeParseException invalid) {
            return null;
        }
    }

    private static boolean reusable(JSONObject row, LocalDate day) {
        try {
            var period = LocalDate.parse(row.getString("equity_date"));
            var filed = LocalDate.parse(row.getString("filed"));
            var earliest = row.optBoolean("partial_value") ? day.minusMonths(16) : day.minusDays(150);
            return !period.isBefore(earliest) && !period.isAfter(filed) && filed.isBefore(day);
        } catch (JSONException | DateTimeParseException invalid) {
            return false;
        }
    }

    record FetchAssessment(JSONObject row, String hold) {}

    static JSONObject financialRow(JSONObject target, JSONObject payload, LocalDate day) throws JSONException {
        return assessFetch(target, payload, day).row();
    }

    static FetchAssessment assessFetch(JSONObject target, JSONObject payload, LocalDate day) throws JSONException {
        return assessFetch(target, payload, day, true);
    }

    static FetchAssessment assessFetch(JSONObject target, JSONObject payload, LocalDate day, boolean expanded)
            throws JSONException {
        int cik = target.getInt("cik");
        var assessed = UsFinancialFacts.assess(payload, cik, day);
        var independent = UsFinancialFacts.independentFacts(payload, day, expanded);
        var figures = assessed.facts();
        if (figures == null) {
            // Preserve a separate alternative evidence row; never invent missing aggregate figures.
            var partial = UsFinancialFacts.partialValue(payload,cik,day);
            boolean alternativeAllowed = Set.of("parent_equity_missing", "parent_equity_stale",
                    "annual_profit_unconfirmed", "previous_annual_profit_unconfirmed", "current_ytd_profit_unconfirmed",
                    "prior_ytd_profit_unconfirmed", "shares_for_filing_missing").contains(assessed.hold());
            JSONObject operatingRow = null;
            if (alternativeAllowed) {
                var operating = UsFinancialFacts.operatingWithoutParentEquity(payload, cik, day);
                if (operating != null) {
                    var evidence = operating.evidence();
                    operatingRow = new JSONObject().put("partial_value", true).put("operating_only", true)
                            .put("symbol", target.getString("symbol")).put("exchange", target.getString("exchange"))
                            .put("cik", cik).put("meter_evidence_version", METER_EVIDENCE_VERSION)
                            .put("share_date", operating.shareDate().toString()).put("equity_date", evidence.end().toString())
                            .put("filed", operating.filed().toString()).put("accession", operating.accession())
                            .put("shares", operating.shares().toPlainString()).put("meter_balance", operating.balance())
                            .put("operating_recovery", operatingJson(evidence)).put("strict_hold", assessed.hold());
                    if (partial == null || partial.eps().isEmpty() || partial.eps().get(0).signum() <= 0) {
                        return new FetchAssessment(operatingRow.put("independent_facts", independent), assessed.hold());
                    }
                }
            }
            if (partial == null || !alternativeAllowed)
                return new FetchAssessment(independent.length() == 0 ? null :
                        activityRow(target).put("independent_only", true)
                                .put("strict_hold", assessed.hold()).put("independent_facts", independent), assessed.hold());
            var eps = new JSONArray();
            for (var value : partial.eps()) eps.put(value.toPlainString());
            var row = new JSONObject().put("partial_value",true)
                .put("meter_evidence_version",METER_EVIDENCE_VERSION)
                .put("symbol",target.getString("symbol")).put("exchange",target.getString("exchange"))
                .put("cik",cik).put("share_date",partial.end().toString()).put("equity_date",partial.end().toString())
                .put("filed",partial.filed().toString()).put("accession",partial.accession())
                .put("meter_eps",eps).put("meter_cash",partial.cash()==null?JSONObject.NULL:partial.cash())
                .put("meter_balance",partial.balance()==null?JSONObject.NULL:partial.balance())
                .put("strict_hold",assessed.hold());
            if (operatingRow != null) row.put("parallel_operating", operatingRow);
            return new FetchAssessment(row.put("independent_facts", independent),assessed.hold());
        }
        var history = UsFinancialFacts.meterHistory(payload, day);
        var eps = new JSONArray();
        for (var value : history.annualEps()) eps.put(value.toPlainString());
        var row = new JSONObject().put("meter_evidence_version", METER_EVIDENCE_VERSION)
                .put("meter_eps", eps).put("meter_cash", history.cash())
                .put("meter_balance", history.balance() == null ? JSONObject.NULL : history.balance())
                .put("symbol", target.getString("symbol")).put("exchange", target.getString("exchange"))
                .put("cik", cik).put("share_date", figures.shareDate().toString())
                .put("equity_date", figures.equityDate().toString()).put("filed", figures.filed().toString())
                .put("profit_basis", figures.profitBasis())
                .put("shares", figures.shares().toPlainString()).put("profit", figures.profit().toPlainString())
                .put("equity", figures.equity().toPlainString());
        var operating = history.operating();
        if (operating != null) {
            row.put("operating_recovery", operatingJson(operating));
        }
        return new FetchAssessment(row.put("independent_facts", independent), "");
    }

    private static JSONObject operatingJson(UsFinancialFacts.OperatingEvidence operating) throws JSONException {
        var result = new JSONObject().put("end", operating.end().toString())
                .put("cash", operating.cashNow().toPlainString()).put("prior_cash", operating.cashPrior().toPlainString())
                .put("sales", operating.salesNow().toPlainString()).put("prior_sales", operating.salesPrior().toPlainString());
        if (operating.operatingProfit() != null && operating.priorOperatingProfit() != null) {
            result.put("operating_profit", operating.operatingProfit().toPlainString())
                    .put("prior_operating_profit", operating.priorOperatingProfit().toPlainString());
        }
        return result.put("repurchases_within_operating_cash", operating.repurchasedShares());
    }

    static void recordFetchOutcome(JSONObject scan, String symbol, FetchAssessment result) throws JSONException {
        var holds = scan.optJSONObject("fetch_holds");
        if (holds == null) { holds = new JSONObject(); scan.put("fetch_holds", holds); }
        if (result.row() != null && !result.row().optBoolean("partial_value")
                && !result.row().optBoolean("market_only")) holds.remove(symbol);
        else holds.put(symbol, result.hold() == null || result.hold().isEmpty() ? "unknown" : result.hold());
    }

    static Map<String, Integer> fetchHoldCounts(JSONObject scan) {
        var counts = new java.util.TreeMap<String, Integer>();
        var holds = scan.optJSONObject("fetch_holds");
        if (holds != null) {
            var keys = holds.keys();
            while (keys.hasNext()) counts.merge(holds.optString(keys.next(), "unknown"), 1, Integer::sum);
        }
        return counts;
    }

    static final int ASSESSMENT_COUNT_VERSION = 21;

    static boolean currentScreenVersion(JSONObject ledger) {
        var screen = ledger == null ? null : ledger.optJSONObject("reference_screen");
        var diagnostics = screen == null ? null : screen.optJSONObject("diagnostics");
        return screen != null && screen.has("meter_rows") && diagnostics != null
                && diagnostics.optInt("budget_count_version", 0) == 2
                && diagnostics.optInt("assessment_count_version", 0) == ASSESSMENT_COUNT_VERSION;
    }

    static boolean nonPositiveFinancials(JSONObject row) {
        try {
            return new BigDecimal(row.optString("profit")).signum() <= 0
                    || new BigDecimal(row.optString("equity")).signum() <= 0;
        } catch (NumberFormatException incomplete) {
            return false;
        }
    }

    static JSONObject screen(LocalDate day, String provider, String hash, JSONArray records,
                             Map<String, BigDecimal> prices, UsScreen.Fx fx, Map<String, LocalDate> splits)
            throws JSONException {
        return screen(day, provider, hash, records, prices, fx, splits, new JSONObject());
    }

    static JSONObject screen(LocalDate day, String provider, String hash, JSONArray records,
                             Map<String, BigDecimal> prices, UsScreen.Fx fx, Map<String, LocalDate> splits,
                             JSONObject history) throws JSONException {
        int nyse = 0;
        int nasdaq = 0;
        var observations = new JSONArray();
        var observedSymbols = new HashSet<String>();
        var splitHolds = new JSONArray();
        var meter = new JSONObject();
        var pending = new java.util.LinkedHashMap<String, ScreenHold>();
        int missingClose = 0, splitHoldCount = 0;
        int outsideBudget = 0, outsideValuation = 0, referenceCount = 0, priorityCount = 0;
        int affordable100 = 0, singleShare = 0;
        int partialInsufficient = 0, partialWithinBudget = 0;
        int partialAssessed = 0, partialEligible = 0, strictAssessed = 0, strictEligible = 0;
        int peerAssessed = 0, peerNonValue = 0, cycleAssessed = 0;
        int compositeAdded = 0, compositeNonValue = 0, bookHistoryAdded = 0;
        int simpleAdded = 0;
        var compositeAudit = new JSONObject();
        var discoveryBySymbol = new HashMap<String, PriceFirstDiscovery.Status>();
        var opportunities = new HashMap<String, PriceFirstDiscovery.Opportunity>();
        var fusion = new ParallelValuation.Audit(history.optBoolean("activity_audit"));
        int fused = 0;
        var contractScales = new JSONObject();
        int activityAdded = 0, activityNonMatch = 0;
        var marketExploration = new HashSet<String>();
        var marketOnlyCandidates = new HashSet<String>();
        var marketPrices = marketPrices(day, prices, history);
        var marketSectors = new HashMap<String, String>();
        var activityRows = new HashMap<String, JSONObject>();
        var activityAudit = new JSONObject();
        boolean auditActivity = history.optBoolean("activity_audit");
        boolean deviceDiagnostics = history.optBoolean("device_diagnostics");
        for (int index = 0; index < records.length(); index++) {
            var row = records.getJSONObject(index);
            marketSectors.put(row.getString("symbol"), row.optString("sec_sic"));
            activityRows.put(row.getString("symbol"), row);
        }
        int peerPromotions = 0, peerWithOriginalDisclosure = 0;
        int industryRows = 0, sectorCandidates = 0, sparseCandidates = 0;
        var peers = peerGroups(records, prices, splits, day, history);
        int historyAssessed = 0, operatingHistoryAssessed = 0;
        int parallelOperatingSelected = 0, parallelOperatingNewCandidates = 0;
        int operatingRecoveryAssessed = 0, bookRecoveryAssessed = 0, missingEquityOperatingAssessed = 0;
        int[] flexibleTiers = new int[4], strictTiers = new int[4];
        var seen = new HashSet<String>();
        int nonPositiveProfit = 0, nonPositiveEquity = 0, nonPositiveBoth = 0, otherFinancialHold = 0;
        var rate = BigDecimal.valueOf(fx.yenPerDollar());
        for (int index = 0; index < records.length(); index++) {
            var row = records.getJSONObject(index);
            String symbol = row.getString("symbol");
            String exchange = row.getString("exchange");
            if (!seen.add(symbol)) throw new JSONException("Duplicate financial assessment symbol");
            var close = prices.get(symbol);
            if (close == null) { missingClose++; continue; }
            if (row.optBoolean("market_only")) {
                if (row.optBoolean("independent_only")) {
                    pending.put(symbol, ScreenHold.INSUFFICIENT);
                    continue;
                }
                var path = marketPrices.get(symbol);
                var comparisons = MarketActivityAssessment.comparables(marketPrices, marketSectors, symbol, marketSectors.get(symbol));
                var issuerActivity = UsDisclosureEvidence.activity(row, day);
                boolean adverse = UsDisclosureEvidence.marketAdverse(row, day);
                var explorationInputs = new ArrayList<ParallelValuation.Evidence>();
                ParallelValuation.market(explorationInputs, path, comparisons);
                var marketShock = verifiedPriceShock(day, symbol, close, history);
                opportunities.put(symbol, PriceFirstDiscovery.opportunity(
                        marketShock != null && marketShock.optBoolean("shock"), explorationInputs, issuerActivity, adverse));
                var activity = MarketActivityAssessment.assess(path, comparisons, issuerActivity, adverse);
                boolean value = activity.status() == MarketActivityAssessment.Status.RELATIVE_VALUE;
                ValueAlertMeter.Score marketScore = new ValueAlertMeter.Score(activity.points(), value ? 1 : 0, 2);
                boolean usedFusion = !value && activity.status() != MarketActivityAssessment.Status.NON_MATCH;
                if (usedFusion) {
                    var inputs = new ArrayList<ParallelValuation.Evidence>();
                    ParallelValuation.market(inputs, path, comparisons);
                    ParallelValuation.activity(inputs, issuerActivity);
                    fusion.record(symbol, inputs, adverse);
                    marketScore = ParallelValuation.evaluate(inputs, adverse, ParallelValuation.Model.HYBRID).score();
                    if (marketScore == null) {
                        pending.put(symbol, ScreenHold.INSUFFICIENT);
                        continue;
                    }
                }
                int level = marketScore.level(ValueAlertMeter.DEFAULT);
                int cik = row.getInt("cik");
                var yen = close.multiply(rate);
                int quantity = yen.movePointRight(2).compareTo(BUDGET) <= 0 ? 100 : yen.compareTo(BUDGET) <= 0 ? 1 : 0;
                if (auditActivity) activityAudit.put(symbol, new JSONObject().put("status", activity.status().name())
                        .put("reason", "assessed").put("confidence", activity.confidence()));
                if (usedFusion) fused++;
                else activityAdded++;
                partialAssessed++;
                if (quantity == 100) affordable100++;
                else if (quantity == 1) singleShare++;
                if (quantity == 0) outsideBudget++;
                else partialWithinBudget++;
                if (level == 0 && !usedFusion) activityNonMatch++;
                if (level > 0 && quantity > 0) {
                    partialEligible++;
                    flexibleTiers[level]++;
                }
                observedSymbols.add(symbol);
                observations.put(new JSONObject().put("symbol", symbol).put("exchange", exchange)
                        .put("cik", cik).put("status", "partial_assessed").put("quantity", quantity == 0 ? 1 : quantity));
                meter.put(UsReferenceAlerts.meterKey(exchange, cik, symbol),
                        new JSONArray().put(marketScore.points()).put(marketScore.ceiling()).put(marketScore.confirmed()).put(quantity));
                continue;
            }
            if (!row.optBoolean("partial_value")) {
                if ("NYSE".equals(exchange)) nyse++;
                else nasdaq++;
            }
            var split = splits.get(symbol);
            if (split != null && !split.isBefore(LocalDate.parse(row.getString("share_date")))) {
                // Keep strict-basis rows eligible for the finance worker's repair pass.
                splitHolds.put(symbol);
                pending.put(symbol, ScreenHold.SPLIT);
                continue;
            }
            boolean partial = row.optBoolean("partial_value");
            var recovery = partial ? null : recoverNonPositiveProfit(row, close);
            boolean operatingOnly = row.optBoolean("operating_only");
            boolean verifiedHistory = historySupports(history, symbol, day, close);
            var operatingRecovery = (!partial || operatingOnly) && recovery == null
                    ? recoverFromCashAndSales(row, close, day, false) : null;
            boolean usesOperatingHistory = operatingRecovery == null && verifiedHistory
                    && (!partial || operatingOnly) && recovery == null;
            if (usesOperatingHistory) {
                operatingRecovery = recoverFromCashAndSales(row, close, day, true);
            }
            if (!row.optString("sec_sic").isEmpty()) industryRows++;
            var inputs = peerInputs(row, close, day, history);
            boolean needsAlternative = operatingOnly || !partial && nonPositiveFinancials(row);
            if (needsAlternative && inputs != null && recovery == null && operatingRecovery == null) {
                sectorCandidates++;
                var industry = peers.get(inputs.sic());
                if (industry == null || !industry.containsKey(inputs.cik()) || industry.size() < 6)
                    sparseCandidates++;
            }
            var peerScore = needsAlternative
                    ? independentOperatingScore(inputs, peers, verifiedHistory) : null;
            var composite = needsAlternative && recovery == null && operatingRecovery == null && peerScore == null
                    ? compositeEvidence(row, close, day, history, CompositePolicy.STANDARD) : null;
            var marketPrice = marketPrices.get(symbol);
            var activity = marketPrice == null ? null : MarketActivityAssessment.assess(marketPrice,
                    MarketActivityAssessment.comparables(marketPrices, marketSectors, symbol, marketSectors.get(symbol)),
                    UsDisclosureEvidence.activity(row, day),
                    UsDisclosureEvidence.marketAdverse(row, day)
                            || Integer.valueOf(0).equals(meterBalance(row)));
            boolean bookAndHistory = composite == null && needsAlternative && !partial
                    && recovery == null && operatingRecovery == null && peerScore == null;
            if (bookAndHistory) composite = bookHistoryEvidence(row, close, day, history);
            boolean classifiedByActivity = activity != null && (activity.status() == MarketActivityAssessment.Status.RELATIVE_VALUE
                    || activity.status() == MarketActivityAssessment.Status.NON_MATCH);
            var inputsForFusion = new ArrayList<ParallelValuation.Evidence>();
            if (partial || needsAlternative) {
                ParallelValuation.market(inputsForFusion, marketPrice, MarketActivityAssessment.comparables(
                        marketPrices, marketSectors, symbol, marketSectors.get(symbol)));
                ParallelValuation.activity(inputsForFusion, UsDisclosureEvidence.activity(row, day));
                if (partial && !operatingOnly) {
                    var earnings = meterEps(row);
                    try {
                        var end = LocalDate.parse(row.optString("equity_date"));
                        var filed = LocalDate.parse(row.optString("filed"));
                        if (!earnings.isEmpty() && !end.isAfter(filed) && filed.isBefore(day)
                                && !end.isBefore(day.minusMonths(13))) {
                            ParallelValuation.earnings(inputsForFusion, close, earnings.get(0), 85);
                        }
                    } catch (java.time.DateTimeException missingDate) {
                        // Legacy or incomplete rows must retain their existing assessment path.
                    }
                }
                if (!partial) {
                    var dated = row.optString("equity_date");
                    if (!dated.isEmpty() && LocalDate.parse(dated).isBefore(day)
                            && !LocalDate.parse(dated).isBefore(day.minusDays(150))) {
                        ParallelValuation.book(inputsForFusion, close.multiply(new BigDecimal(row.getString("shares"))),
                                new BigDecimal(row.getString("equity")), 89);
                    }
                }
            }
            if (auditActivity && !partial) {
                String scale = UsDisclosureEvidence.contractScale(row, close.multiply(new BigDecimal(row.getString("shares"))));
                if (scale != null) contractScales.put(symbol, scale);
            }
            boolean fusionAdverse = UsDisclosureEvidence.marketAdverse(row, day)
                    || Integer.valueOf(0).equals(meterBalance(row))
                    || !partial && new BigDecimal(row.getString("equity")).signum() <= 0;
            var verifiedShock = verifiedPriceShock(day, symbol, close, history);
            if (verifiedShock != null && verifiedShock.optBoolean("shock")) {
                discoveryBySymbol.put(symbol, PriceFirstDiscovery.classify(true, inputsForFusion,
                        UsDisclosureEvidence.activity(row, day), fusionAdverse));
            }
            // Keep formal fusion untouched; build separate discovery evidence for strict rows too.
            var explorationInputs = new ArrayList<>(inputsForFusion);
            if (!partial && !needsAlternative) {
                ParallelValuation.market(explorationInputs, marketPrice, MarketActivityAssessment.comparables(
                        marketPrices, marketSectors, symbol, marketSectors.get(symbol)));
                var earnings = meterEps(row);
                if (earnings.size() >= 2 && earnings.get(0).signum() > 0 && earnings.get(1).signum() > 0
                        && close.compareTo(earnings.get(0).multiply(BigDecimal.TEN)) <= 0) {
                    explorationInputs.add(new ParallelValuation.Evidence(
                            ParallelValuation.Origin.FINANCIAL_STATEMENTS, 73, 83, true));
                }
                try {
                    var end = LocalDate.parse(row.optString("equity_date"));
                    if (end.isBefore(day) && !end.isBefore(day.minusDays(150))) {
                        var shares = new BigDecimal(row.getString("shares"));
                        ParallelValuation.book(explorationInputs, close.multiply(shares),
                                new BigDecimal(row.getString("equity")), 89);
                    }
                } catch (java.time.DateTimeException | NumberFormatException invalid) {
                    // Missing dates or values do not create a new anchor.
                }
            }
            opportunities.put(symbol, PriceFirstDiscovery.opportunity(
                    verifiedShock != null && verifiedShock.optBoolean("shock"), explorationInputs,
                    UsDisclosureEvidence.activity(row, day), fusionAdverse));
            var fusedResult = ParallelValuation.evaluate(inputsForFusion, fusionAdverse, ParallelValuation.Model.HYBRID);
            var simple = needsAlternative ? simpleAssetScore(row, close, day) : null;
            if (partial || recovery != null || operatingRecovery != null || peerScore != null || composite != null || simple != null
                    || needsAlternative && (classifiedByActivity || fusedResult.score() != null)) {
                var score = operatingRecovery != null ? operatingRecovery : operatingOnly
                        ? new ValueAlertMeter.Score(0, 0, 0)
                        : partial ? flexibleUsScore(row, close, day) : recovery;
                if (score == null) score = new ValueAlertMeter.Score(0, 0, 0);
                if (partial && !operatingOnly && score.confirmed() == 1
                        && verifiedHistory) {
                    var earnings = meterEps(row);
                    if (close.compareTo(earnings.get(0).multiply(BigDecimal.valueOf(10))) <= 0) {
                        score = new ValueAlertMeter.Score(65, 1, 2);
                        historyAssessed++;
                    }
                }
                score = UsDisclosureEvidence.adjust(score, row, day);
                if (score.confirmed() < 2 && composite != null) {
                    score = UsDisclosureEvidence.adjust(composite.score(), row, day);
                    compositeAdded++;
                    if (bookAndHistory) bookHistoryAdded++;
                    if (score.level(ValueAlertMeter.DEFAULT) == 0) compositeNonValue++;
                    compositeAudit.put(symbol, new JSONObject().put("confidence", composite.confidence())
                            .put("families", composite.families()).put("score", score.points())
                            .put("tier", score.level(ValueAlertMeter.DEFAULT)));
                }
                if (peerScore != null) {
                    boolean verifiedAgreement = UsDisclosureEvidence.hasCommercialAgreement(row, day);
                    var originalScore = peerScore.score();
                    if (verifiedAgreement && originalScore.ceiling() > 0) {
                        originalScore = new ValueAlertMeter.Score(Math.min(100, originalScore.points() + 2),
                                originalScore.ceiling(), originalScore.confirmed());
                        peerWithOriginalDisclosure++;
                    }
                    var combined = UsDisclosureEvidence.adjust(originalScore, row, day);
                    if (score.confirmed() < 2) {
                        score = combined;
                    } else if (combined.level(ValueAlertMeter.DEFAULT) > score.level(ValueAlertMeter.DEFAULT)) {
                        score = combined;
                        peerPromotions++;
                    }
                }
                if (score.confirmed() < 2 && classifiedByActivity) {
                    boolean relativeValue = activity.status() == MarketActivityAssessment.Status.RELATIVE_VALUE;
                    score = new ValueAlertMeter.Score(activity.points(), relativeValue ? 1 : 0, 2);
                    if (auditActivity) activityAudit.put(symbol, new JSONObject().put("status", activity.status().name())
                            .put("reason", "assessed").put("confidence", activity.confidence()));
                    activityAdded++;
                    if (!relativeValue) activityNonMatch++;
                }
                if (score.confirmed() < 2 || ParallelValuation.improvesPositiveTier(score, fusedResult.score())) {
                    fusion.record(symbol, inputsForFusion, fusionAdverse);
                    if (fusedResult.score() != null) {
                        score = fusedResult.score();
                        fused++;
                    }
                }
                var yen=close.multiply(rate);
                int quantity=yen.movePointRight(2).compareTo(BUDGET)<=0?100:yen.compareTo(BUDGET)<=0?1:0;
                if (score.confirmed() < 2 && simple != null && !fusionAdverse) {
                    score = simple;
                    simpleAdded++;
                }
                var operatingAlternative = row.optJSONObject("parallel_operating");
                var alternativeScore = scoreParallelOperating(operatingAlternative, close, day, split, verifiedHistory);
                if (!fusionAdverse && alternativeScore != null) {
                    alternativeScore = UsDisclosureEvidence.adjust(alternativeScore, row, day);
                    int priorLevel = score.level(ValueAlertMeter.DEFAULT);
                    if (alternativeScore.level(ValueAlertMeter.DEFAULT) > priorLevel) {
                        if (priorLevel == 0 && quantity > 0) parallelOperatingNewCandidates++;
                        parallelOperatingSelected++;
                        score = alternativeScore;
                    }
                }
                if (score.confirmed() < 2) {
                    pending.put(symbol, ScreenHold.PARTIAL);
                    continue;
                }
                if (quantity == 100) affordable100++;
                else if (quantity == 1) singleShare++;
                partialAssessed++;
                if (peerScore != null && recovery == null && operatingRecovery == null) {
                    if (peerScore.cycleOnly()) cycleAssessed++;
                    else peerAssessed++;
                    if (score.level(ValueAlertMeter.DEFAULT) == 0) peerNonValue++;
                }
                if (operatingRecovery != null && usesOperatingHistory) operatingHistoryAssessed++;
                else if (operatingRecovery != null && operatingOnly) missingEquityOperatingAssessed++;
                else if (operatingRecovery != null) operatingRecoveryAssessed++;
                if (recovery != null) bookRecoveryAssessed++;
                if(quantity>0 && score.level(ValueAlertMeter.DEFAULT)>0) {
                    partialEligible++; flexibleTiers[score.level(ValueAlertMeter.DEFAULT)]++;
                }
                if (quantity == 0) outsideBudget++;
                else partialWithinBudget++;
                observedSymbols.add(symbol);
                observations.put(new JSONObject().put("symbol",symbol).put("exchange",exchange)
                    .put("cik",row.getInt("cik")).put("status","partial_assessed").put("quantity",quantity==0?1:quantity));
                meter.put(UsReferenceAlerts.meterKey(exchange,row.getInt("cik"),symbol),
                    score.encode(quantity, ""));
                continue;
            }
            if (needsAlternative) fusion.record(symbol, inputsForFusion, fusionAdverse);
            var cap = close.multiply(new BigDecimal(row.getString("shares")));
            var profit = new BigDecimal(row.getString("profit"));
            var equity = new BigDecimal(row.getString("equity"));
            var level = ValueCandidateScreen.assess(cap, profit, equity);
            if (level == ValueCandidateScreen.Level.HELD) {
                if (profit.signum() <= 0 && equity.signum() <= 0) pending.put(symbol, ScreenHold.BOTH);
                else if (profit.signum() <= 0) pending.put(symbol, ScreenHold.PROFIT);
                else if (equity.signum() <= 0) pending.put(symbol, ScreenHold.EQUITY);
                else pending.put(symbol, ScreenHold.OTHER);
                continue;
            }
            strictAssessed++;
            var yen = close.multiply(rate);
            int quantity = yen.movePointRight(2).compareTo(BUDGET) <= 0 ? 100 : 1;
            if (quantity == 100) affordable100++;
            else if (yen.compareTo(BUDGET) <= 0) singleShare++;
            String status = yen.compareTo(BUDGET) > 0 ? "outside_budget" : switch (level) {
                case PRIORITY -> "priority";
                case REFERENCE -> "reference";
                default -> "outside_valuation";
            };
            switch (status) {
                case "outside_budget" -> outsideBudget++;
                case "outside_valuation" -> outsideValuation++;
                case "reference" -> referenceCount++;
                case "priority" -> priorityCount++;
                default -> throw new JSONException("Unknown financial screen state");
            }
            observedSymbols.add(symbol);
            observations.put(new JSONObject().put("symbol", symbol).put("exchange", exchange)
                    .put("cik", row.getInt("cik")).put("status", status).put("quantity", quantity));
            var score = ValueAlertMeter.assessUs(cap, profit, equity, meterEps(row), meterCash(row), null, meterBalance(row));
            score = UsDisclosureEvidence.adjust(score, row, day);
            if (!"outside_budget".equals(status) && score.level(ValueAlertMeter.DEFAULT)>0) {
                strictEligible++; strictTiers[score.level(ValueAlertMeter.DEFAULT)]++;
            }
            meter.put(UsReferenceAlerts.meterKey(exchange, row.getInt("cik"), symbol),
                    score.encode("outside_budget".equals(status) ? 0 : quantity, ""));
        }
        for (var item : marketPrices.entrySet()) {
            String symbol = item.getKey();
            if (observedSymbols.contains(symbol)) continue;
            var comparisons = MarketActivityAssessment.comparables(marketPrices, marketSectors, symbol, marketSectors.get(symbol));
            var row = activityRows.get(symbol);
            var evidence = row == null ? MarketActivityAssessment.Activity.EMPTY : UsDisclosureEvidence.activity(row, day);
            boolean adverse = row != null && (UsDisclosureEvidence.marketAdverse(row, day)
                    || Integer.valueOf(0).equals(meterBalance(row)));
            var marketOnly = MarketActivityAssessment.assess(item.getValue(), comparisons, MarketActivityAssessment.Activity.EMPTY, adverse);
            if (auditActivity) {
                var prospective = MarketActivityAssessment.assess(item.getValue(), comparisons, evidence, adverse);
                String reason = MarketActivityAssessment.barrier(prospective, evidence, comparisons.size(), adverse, true);
                if ("assessed".equals(reason)) reason = "blocked_by_primary_identity_or_share_checks";
                activityAudit.put(symbol, new JSONObject().put("status", marketOnly.status().name())
                        .put("reason", reason).put("activity_strength", evidence.strength())
                        .put("activity_families", evidence.families()).put("peer_count", comparisons.size())
                        .put("confidence", prospective.confidence()));
            }
            if (marketOnly.status() == MarketActivityAssessment.Status.EXPLORATION) {
                marketExploration.add(symbol);
                if (marketOnly.points() >= 70) marketOnlyCandidates.add(symbol);
            }
        }
        var independentAudit = new UsIndependentValuation.Audit();
        var review = new ArrayList<JSONObject>();
        var provisional = new HashMap<String, JSONObject>();
        boolean staged = !history.optBoolean("disable_staged_valuation");
        var stage = staged && !history.optBoolean("disable_independent_valuation")
                ? new UsIndependentValuation.Stage(records, prices, day, splits) : null;
        for (int index = 0; !history.optBoolean("disable_independent_valuation") && index < records.length(); index++) {
            var row = records.getJSONObject(index);
            String symbol = row.getString("symbol");
            if (observedSymbols.contains(symbol) || !prices.containsKey(symbol)) continue;
            var close = prices.get(symbol);
            double yearlyRatio = historicPriceRatio(history, symbol, day, close);
            if (history.optBoolean("disable_build33_deep_decline") && yearlyRatio < 0.35) yearlyRatio = Double.NaN;
            var assessment = stage == null
                    ? new UsIndependentValuation.Assessment(UsIndependentValuation.assess(row, close, day, splits.get(symbol)), new JSONObject(), null)
                    : stage.evaluate(row, close, day, splits.get(symbol),
                            !history.optBoolean("disable_paired_operating"), historySupports(history, symbol, day, close),
                            yearlyRatio,
                            !history.optBoolean("disable_minimum_evidence"),
                            !history.optBoolean("disable_build32_eps"), !history.optBoolean("disable_build34"));
            var score = independentAudit.record(symbol, assessment, auditActivity || deviceDiagnostics);
            if (score == null) {
                if (assessment.assessed()) provisional.put(symbol, assessment.detail());
                continue;
            }
            pending.remove(symbol);
            var yen = close.multiply(rate);
            int quantity = yen.movePointRight(2).compareTo(BUDGET) <= 0 ? 100 : yen.compareTo(BUDGET) <= 0 ? 1 : 0;
            partialAssessed++;
            if (quantity == 100) affordable100++;
            else if (quantity == 1) singleShare++;
            if (quantity == 0) outsideBudget++;
            else partialWithinBudget++;
            if (quantity > 0 && score.level(ValueAlertMeter.DEFAULT) > 0) {
                partialEligible++;
                flexibleTiers[score.level(ValueAlertMeter.DEFAULT)]++;
            }
            int cik = row.getInt("cik");
            String exchange = row.getString("exchange");
            observedSymbols.add(symbol);
            observations.put(new JSONObject().put("symbol", symbol).put("exchange", exchange).put("cik", cik)
                    .put("status", "partial_assessed").put("quantity", quantity == 0 ? 1 : quantity));
            meter.put(UsReferenceAlerts.meterKey(exchange, cik, symbol),
                    score.encode(quantity, ""));
        }
        for (var entry : pending.entrySet()) {
            switch (entry.getValue()) {
                case SPLIT -> splitHoldCount++;
                case PARTIAL -> {
                    partialInsufficient++;
                    var yen = prices.get(entry.getKey()).multiply(rate);
                    if (yen.movePointRight(2).compareTo(BUDGET) <= 0) affordable100++;
                    else if (yen.compareTo(BUDGET) <= 0) singleShare++;
                }
                case INSUFFICIENT -> partialInsufficient++;
                case BOTH -> nonPositiveBoth++;
                case PROFIT -> nonPositiveProfit++;
                case EQUITY -> nonPositiveEquity++;
                case OTHER -> otherFinancialHold++;
            }
        }
        int unusableFinancials = nonPositiveBoth + nonPositiveProfit + nonPositiveEquity + otherFinancialHold;
        var shockMonitored = new HashSet<String>();
        int shockCandidates = 0, shockAlreadyAssessed = 0;
        var shockSymbols = new JSONArray();
        var discoveryCounts = new java.util.TreeMap<String, Integer>();
        var discoveryDetails = new JSONObject();
        var marketContextCounts = new java.util.TreeMap<String, Integer>();
        var marketContextDetails = new JSONObject();
        for (var symbol : new java.util.TreeSet<>(prices.keySet())) {
            var shock = verifiedPriceShock(day, symbol, prices.get(symbol), history);
            if (shock == null) continue;
            shockMonitored.add(symbol);
            if (!shock.optBoolean("shock")) continue;
            shockCandidates++;
            if (observedSymbols.contains(symbol)) shockAlreadyAssessed++;
            var discovery = discoveryBySymbol.getOrDefault(symbol, PriceFirstDiscovery.Status.PRICE_ONLY);
            discoveryCounts.merge(discovery.name(), 1, Integer::sum);
            var marketContext = PriceFirstDiscovery.marketContext(shock);
            marketContextCounts.merge(marketContext.name(), 1, Integer::sum);
            if (auditActivity || deviceDiagnostics) {
                shockSymbols.put(symbol);
                discoveryDetails.put(symbol, discovery.name());
                marketContextDetails.put(symbol, marketContext.name());
            }
        }
        var opportunityCounts = new java.util.TreeMap<String, Integer>();
        var opportunityWithoutShock = new java.util.TreeMap<String, Integer>();
        var opportunityDetails = new JSONObject();
        for (var entry : opportunities.entrySet()) {
            var status = entry.getValue().name();
            opportunityCounts.merge(status, 1, Integer::sum);
            var shock = verifiedPriceShock(day, entry.getKey(), prices.get(entry.getKey()), history);
            if (shock != null && !shock.optBoolean("shock"))
                opportunityWithoutShock.merge(status, 1, Integer::sum);
            if (auditActivity || deviceDiagnostics) opportunityDetails.put(entry.getKey(), status);
        }
        var sampledExploration = MarketActivityAssessment.explore(marketExploration, day.toEpochDay());
        var primaryEvaluated = new HashSet<>(observedSymbols);
        primaryEvaluated.addAll(independentAudit.evaluated());
        primaryEvaluated.addAll(marketPrices.keySet());
        primaryEvaluated.addAll(discoveryBySymbol.keySet());
        String reviewedAt = java.time.Instant.now().toString();
        for (String symbol : primaryEvaluated) {
            if (observedSymbols.contains(symbol)) continue;
            var row = activityRows.get(symbol);
            var activity = row == null ? MarketActivityAssessment.Activity.EMPTY : UsDisclosureEvidence.activity(row, day);
            boolean adverse = row != null && (UsDisclosureEvidence.marketAdverse(row, day)
                    || Integer.valueOf(0).equals(meterBalance(row)));
            var path = marketPrices.get(symbol);
            var comparables = path == null ? List.<Double>of()
                    : MarketActivityAssessment.comparables(marketPrices, marketSectors, symbol, marketSectors.get(symbol));
            var market = MarketActivityAssessment.assess(path, comparables, activity, adverse);
            var candidate = UsEstimatedValue.candidate(symbol, prices.get(symbol), rate, day,
                    provisional.getOrDefault(symbol, new JSONObject()), market, activity, adverse);
            if (candidate != null) review.add(candidate.put("evaluated_at_utc", reviewedAt));
        }
        UsEstimatedValue.sort(review);
        var reviewRoutes = new java.util.TreeMap<String, Integer>();
        int alertEligible = 0;
        var eligibility = new java.util.TreeMap<String, Integer>();
        for (var item : review) {
            eligibility.merge(item.getString("alert_eligibility"), 1, Integer::sum);
            reviewRoutes.merge(item.getString("route"), 1, Integer::sum);
            if (item.optBoolean("alert")) alertEligible++;
        }
        var evaluationIncludingSimple = new HashSet<>(primaryEvaluated);
        evaluationIncludingSimple.addAll(shockMonitored);
        var diagnostics = new JSONObject()
                .put("strict_financial_assessed", strictAssessed)
                .put("formal_flexible_assessed", partialAssessed)
                .put("evaluation_including_simple", evaluationIncludingSimple.size())
                .put("simple_or_provisional_only", evaluationIncludingSimple.size() - observedSymbols.size())
                .put("candidate_evaluated_including_formal", observedSymbols.size() + review.size())
                .put("simple_shock_monitoring_additional", evaluationIncludingSimple.size() - primaryEvaluated.size())
                .put("estimated_candidates", review.size()).put("estimated_routes", new JSONObject(reviewRoutes))
                .put("estimated_alert_eligible", alertEligible)
                .put("estimated_alert_eligibility", new JSONObject(eligibility))
                .put("primary_evaluated", new JSONArray(new java.util.TreeSet<>(primaryEvaluated)))
                .put("us_independent_valuation", independentAudit.summary())
                .put("financial_records", records.length())
                .put("missing_close", missingClose)
                .put("split_hold", splitHoldCount)
                .put("unusable_financials", unusableFinancials)
                .put("non_positive_profit_only", nonPositiveProfit)
                .put("non_positive_equity_only", nonPositiveEquity)
                .put("non_positive_both", nonPositiveBoth)
                .put("other_financial_hold", otherFinancialHold)
                .put("assessment_count_version", ASSESSMENT_COUNT_VERSION)
                .put("partial_insufficient", partialInsufficient)
                .put("history_recovery_assessed", historyAssessed)
                .put("us_financial_rows_with_sec_sic", industryRows)
                .put("us_sic_peer_groups", peers.size())
                .put("us_alternative_sparse_peers", sparseCandidates)
                .put("us_alternative_operating_inputs", sectorCandidates)
                .put("us_operating_peer_added", peerAssessed)
                .put("us_market_paths_verified", marketPrices.size())
                .put("us_price_shock_assessable", shockMonitored.size())
                .put("us_price_shock_candidates", shockCandidates)
                .put("us_price_shock_already_assessed", shockAlreadyAssessed)
                .put("us_price_shock_symbols", shockSymbols)
                .put("us_opportunity_counts", new JSONObject(opportunityCounts))
                .put("us_opportunity_verified_no_shock_counts", new JSONObject(opportunityWithoutShock))
                .put("us_opportunity_by_symbol", opportunityDetails)
                .put("us_price_first_discovery_counts", new JSONObject(discoveryCounts))
                .put("us_price_first_discovery_by_symbol", discoveryDetails)
                .put("us_price_first_market_context_counts", new JSONObject(marketContextCounts))
                .put("us_price_first_market_context_by_symbol", marketContextDetails)
                .put("us_market_exploration_candidates", marketExploration.size())
                .put("us_market_relative_exploration_candidates", marketOnlyCandidates.size())
                .put("us_market_exploration_sample", new JSONArray(sampledExploration))
                .put("us_market_activity_by_symbol", activityAudit)
                .put("us_contract_value_to_market_cap", contractScales)
                .put("us_parallel_added", fused).put("us_parallel_models", fusion.report(day.toEpochDay()))
                .put("us_market_activity_added", activityAdded)
                .put("us_market_activity_non_match", activityNonMatch)
                .put("us_composite_added", compositeAdded)
                .put("us_book_history_composite_added", bookHistoryAdded)
                .put("us_simple_asset_added", simpleAdded)
                .put("us_composite_non_value", compositeNonValue)
                .put("us_composite_evidence", compositeAudit)
                .put("us_peer_with_original_disclosure", peerWithOriginalDisclosure)
                .put("us_operating_peer_promotions", peerPromotions)
                .put("us_sparse_peer_cycle_added", cycleAssessed)
                .put("us_peer_or_cycle_non_value", peerNonValue)
                .put("operating_history_recovery_assessed", operatingHistoryAssessed)
                .put("parallel_operating_selected", parallelOperatingSelected)
                .put("parallel_operating_new_candidates", parallelOperatingNewCandidates)
                .put("operating_recovery_assessed", operatingRecoveryAssessed)
                .put("book_recovery_assessed", bookRecoveryAssessed)
                .put("missing_equity_operating_assessed", missingEquityOperatingAssessed)
                .put("partial_within_budget", partialWithinBudget)
                .put("strict_assessed",strictAssessed).put("strict_eligible_default",strictEligible)
                .put("partial_assessed",partialAssessed).put("partial_eligible_default",partialEligible)
                .put("total_assessed",strictAssessed+partialAssessed)
                .put("total_eligible_default",strictEligible+partialEligible)
                .put("strict_tiers",new JSONArray().put(strictTiers[1]).put(strictTiers[2]).put(strictTiers[3]))
                .put("flexible_tiers",new JSONArray().put(flexibleTiers[1]).put(flexibleTiers[2]).put(flexibleTiers[3]))
                .put("budget_count_version", 2)
                .put("outside_budget", outsideBudget)
                .put("outside_valuation", outsideValuation)
                .put("reference", referenceCount)
                .put("priority", priorityCount)
                .put("affordable_100", affordable100)
                .put("single_share", singleShare);
        var coverage = new JSONObject().put("NYSE", coverage(nyse)).put("Nasdaq", coverage(nasdaq));
        return new JSONObject().put("estimated_value", new JSONObject().put("trade_date", day.toString())
                        .put("evaluated_at_utc", reviewedAt)
                        .put("candidates", new JSONArray(review)))
                .put("trading_date_et", day.toString()).put("close_provider", provider)
                .put("close_sha256", hash).put("coverage", coverage).put("split_holds", splitHolds)
                .put("reference_screen", new JSONObject().put("provider", provider).put("close_sha256", hash)
                        .put("fx_date", fx.date().toString()).put("observations", observations)
                        .put("diagnostics", diagnostics).put("meter_rows", meter));
    }

    static JSONObject scopedAssessment(LocalDate day, String source, String hash, JSONObject checkpoint,
                                       Map<String, BigDecimal> allPrices, UsScreen.Fx fx,
                                       Map<String, LocalDate> splits) throws JSONException {
        return scopedAssessment(day, source, hash, checkpoint, allPrices, fx, splits, new JSONObject());
    }

    static JSONObject scopedAssessment(LocalDate day, String source, String hash, JSONObject checkpoint,
                                       Map<String, BigDecimal> allPrices, UsScreen.Fx fx,
                                       Map<String, LocalDate> splits, JSONObject history) throws JSONException {
        var listingDay = LocalDate.parse(checkpoint.getString("coverage_listing_date"));
        if (!listingDay.equals(day)) throw new JSONException("Expected a same-session listing scope");
        var symbols = checkpoint.getJSONArray("coverage_symbols");
        var scope = new java.util.HashSet<String>();
        for (int i = 0; i < symbols.length(); i++) {
            if (!scope.add(symbols.getString(i))) throw new JSONException("Duplicate listing symbol");
        }
        if (scope.isEmpty()) throw new JSONException("Listing scope is empty");
        var prices = new HashMap<>(allPrices);
        prices.keySet().retainAll(scope);
        var raw = checkpoint.getJSONArray("results");
        var records = new JSONArray();
        var recordsBySymbol = new HashMap<String, JSONObject>();
        for (int i = 0; i < raw.length(); i++) {
            var row = raw.getJSONObject(i);
            String symbol = row.getString("symbol");
            if (scope.contains(symbol)) {
                records.put(row);
                recordsBySymbol.put(symbol, row);
            }
        }
        var ledger = screen(day, source, hash, records, prices, fx, splits, history);
        var assessed = UsReferenceAlerts.read(ledger, Set.of(source)).rows();
        var diagnostics = ledger.getJSONObject("reference_screen").getJSONObject("diagnostics");
        int budget = 0, budgetAssessed = 0;
        var reasonCounts = new java.util.TreeMap<String, Integer>();
        var legacyHistoryOutcomes = new java.util.TreeMap<String, Integer>();
        var adaptiveHistoryOutcomes = new java.util.TreeMap<String, Integer>();
        var legacyConfirmed = history.optJSONObject("legacy_confirmed");
        var adaptiveConfirmed = history.optJSONObject("confirmed");
        boolean datedHistory = day.toString().equals(history.optString("date"))
                && "IWV".equals(history.optString("benchmark"));
        var baseline = datedHistory ? UsReferenceAlerts.read(
                screen(day, source, hash, records, prices, fx, splits), Set.of(source)).rows() : assessed;
        var holds = checkpoint.optJSONObject("fetch_holds");
        var compoundBarriers = new java.util.TreeMap<String, Integer>();
        var conditionTrials = new java.util.TreeMap<String, Integer>();
        var conditionTrialRisk = new java.util.TreeMap<String, Integer>();
        var symbolBarriers = new JSONObject();
        var symbolEvidence = new JSONObject();
        var replayRows = new JSONArray();
        boolean exportRows = checkpoint.optBoolean("host_replay_export");
        boolean auditConditions = checkpoint.optBoolean("replay_condition_audit");
        var splitHolds = new java.util.HashSet<String>();
        var heldSplits = ledger.getJSONArray("split_holds");
        for (int i = 0; i < heldSplits.length(); i++) splitHolds.add(heldSplits.getString(i));
        for (String symbol : exportRows ? new java.util.TreeSet<>(scope) : scope) {
            var price = prices.get(symbol);
            var financial = recordsBySymbol.get(symbol);
            if (price != null && price.multiply(BigDecimal.valueOf(fx.yenPerDollar())).compareTo(BUDGET) <= 0) {
                budget++;
                if (assessed.containsKey(symbol)) budgetAssessed++;
            }
            String reason = scopedHoldReason(symbol, price, financial, splitHolds, holds);
            if (exportRows) {
                var observed = assessed.get(symbol);
                var meterRows = ledger.getJSONObject("reference_screen").getJSONObject("meter_rows");
                var meter = observed == null ? null : meterRows.optJSONArray(
                        UsReferenceAlerts.meterKey(observed.exchange(), observed.cik(), symbol));
                Integer level = meter == null ? null : new ValueAlertMeter.Score(
                        meter.getInt(0), meter.getInt(1), meter.getInt(2)).level(ValueAlertMeter.DEFAULT);
                var row = new JSONObject().put("symbol", symbol).put("day", day.toString())
                        .put("currency", "USD").put("price", price == null ? JSONObject.NULL : price.toPlainString())
                        .put("latest_split", splits.containsKey(symbol) ? splits.get(symbol).toString() : JSONObject.NULL)
                        .put("baseline_level", level == null ? JSONObject.NULL : level)
                        .put("within_budget", meter == null ? JSONObject.NULL : meter.getInt(3) > 0)
                        .put("baseline_meter", meter == null ? JSONObject.NULL : meter)
                        .put("baseline_hold", observed == null ? reason : JSONObject.NULL);
                if (financial != null) {
                    row.put("cik", financial.getInt("cik")).put("exchange", financial.getString("exchange"))
                            .put("financial_evidence", financial.optJSONObject("independent_facts"))
                            .put("documented_adverse_disclosure", UsDisclosureEvidence.marketAdverse(financial, day)
                                    ? true : JSONObject.NULL);
                }
                replayRows.put(row);
            }
            if (!assessed.containsKey(symbol)) {
                reasonCounts.merge(reason, 1, Integer::sum);
                if (auditConditions) {
                    var barriers = new JSONArray().put(reason);
                    if (financial != null && !financial.optBoolean("market_only") && price != null && !splitHolds.contains(symbol)) {
                        var facts = financial.optJSONObject("operating_recovery");
                        if (facts == null) barriers.put("missing_operating_cash_sales_pair");
                        Integer balance = meterBalance(financial);
                        if (balance == null) barriers.put("missing_balance_quality");
                        else if (balance == 0) barriers.put("adverse_balance");
                        else if (balance < 70) barriers.put("weak_balance");
                        String sic = financial.optString("sec_sic");
                        if (sic.startsWith("6") || sic.startsWith("49")) barriers.put("non_comparable_industry");
                        if (facts != null) auditOperatingBarriers(financial, facts, price, day, barriers);
                        if (!historySupports(history, symbol, day, price)) barriers.put("no_verified_price_recovery");
                        if (!Double.isFinite(historicPriceRatio(history, symbol, day, price)))
                            barriers.put("missing_annual_price_path");
                        if (financial.optString("sec_sic").isEmpty()) barriers.put("missing_industry_code");
                        if (!UsDisclosureEvidence.hasCommercialAgreement(financial, day))
                            barriers.put("no_confirmed_original_agreement");
                        for (var policy : List.of(CompositePolicy.SHADOW_ONE_CORROBORATOR,
                                CompositePolicy.SHADOW_MISSING_BALANCE_CONTINUITY,
                                CompositePolicy.SHADOW_LOWER_CASH_YIELD, CompositePolicy.SHADOW_HIGHER_SALES_MULTIPLE)) {
                            var trial = compositeEvidence(financial, price, day, history, policy);
                            if (trial == null) continue;
                            conditionTrials.merge(policy.name(), 1, Integer::sum);
                            if (trial.confidence() < 60)
                                conditionTrialRisk.merge(policy.name(), 1, Integer::sum);
                        }
                    }
                    for (int index = 0; index < barriers.length(); index++)
                        compoundBarriers.merge(barriers.getString(index), 1, Integer::sum);
                    symbolBarriers.put(symbol, barriers);
                    var available = new JSONArray();
                    var independent = financial == null ? null : financial.optJSONObject("independent_facts");
                    if (independent != null) {
                        var names = new java.util.TreeSet<String>();
                        independent.keys().forEachRemaining(names::add);
                        for (var name : names) {
                            available.put(name);
                            var metric = independent.optJSONObject(name);
                            if (metric != null && metric.has("shares")) available.put(name + "_share_basis");
                            if (metric != null && metric.has("fcf")) available.put("fcf");
                            if (metric != null && metric.has("profit")) available.put("annual_profit");
                        }
                    }
                    symbolEvidence.put(symbol, new JSONObject().put("close_verified", price != null)
                            .put("industry_available", financial != null && !financial.optString("sec_sic").isEmpty())
                            .put("price_history_verified", price != null && Double.isFinite(historicPriceRatio(history, symbol, day, price)))
                            .put("available_inputs", available));
                }
            }
            if (datedHistory) {
                if (legacyConfirmed != null && legacyConfirmed.has(symbol)) {
                    recordHistoryOutcome(legacyHistoryOutcomes, legacyConfirmed, assessed, baseline, symbol, price, reason);
                }
                if (adaptiveConfirmed != null && adaptiveConfirmed.has(symbol)) {
                    recordHistoryOutcome(adaptiveHistoryOutcomes, adaptiveConfirmed, assessed, baseline, symbol, price, reason);
                }
            }
        }
        if (auditConditions) {
            diagnostics.put("condition_barriers", new JSONObject(compoundBarriers))
                    .put("condition_barriers_by_symbol", symbolBarriers).put("unassessed_evidence_by_symbol", symbolEvidence)
                    .put("shadow_extra_assessed", new JSONObject(conditionTrials))
                    .put("shadow_extra_assessed_confidence_under_60", new JSONObject(conditionTrialRisk));
        }
        if (exportRows) diagnostics.put("host_replay", new JSONObject()
                .put("day", day.toString()).put("source", source).put("quote_sha256", hash)
                .put("rows", replayRows));
        var primary = diagnostics.getJSONArray("primary_evaluated");
        diagnostics.remove("primary_evaluated");
        int primaryCount = 0;
        for (int i = 0; i < primary.length(); i++) if (scope.contains(primary.getString(i))) primaryCount++;
        return diagnostics.put("evaluation_including_simple_percent",
                        100.0 * diagnostics.getInt("evaluation_including_simple") / scope.size())
                .put("primary_assessed", primaryCount)
                .put("primary_assessed_percent", 100.0 * primaryCount / scope.size())
                .put("primary_other_assessed", primaryCount - assessed.size() - diagnostics.getInt("estimated_candidates"))
                .put("primary_unassessed", scope.size() - primaryCount)
                .put("trading_date", day.toString()).put("listing_date", listingDay.toString())
                .put("close_provider", source).put("close_sha256", hash)
                .put("scope", scope.size()).put("closes", prices.size())
                .put("unassessed", scope.size() - assessed.size())
                .put("full_scope_assessed_percent", 100.0 * assessed.size() / scope.size())
                .put("budget", budget).put("budget_assessed", budgetAssessed)
                .put("budget_assessed_percent", budget == 0 ? JSONObject.NULL : 100.0 * budgetAssessed / budget)
                .put("unassessed_reasons", new JSONObject(reasonCounts))
                .put("legacy_history_outcomes", new JSONObject(legacyHistoryOutcomes))
                .put("adaptive_history_outcomes", new JSONObject(adaptiveHistoryOutcomes));
    }

    // Keep the specific acquisition barrier for partial evidence instead of hiding it
    // behind a generic valuation failure. No additional network requests are needed.
    static String scopedHoldReason(String symbol, BigDecimal price, JSONObject financial,
                                  Set<String> splitHolds, JSONObject holds) {
        if (price == null) return "missing_close";
        if (splitHolds.contains(symbol)) return "split_hold";
        if (financial != null && nonPositiveFinancials(financial)) return "non_positive_financials";
        String reason = holds == null ? "" : holds.optString(symbol, "");
        if (financial != null) {
            if (financial.optBoolean("partial_value") || financial.optBoolean("market_only")) {
                if (reason.isEmpty()) reason = financial.optString("strict_hold", "");
                if (!reason.isEmpty()) return reason;
            }
            if (!financial.optBoolean("market_only")) return "insufficient_valuation_evidence";
        }
        return reason.isEmpty() ? "financial_or_identity_unavailable" : reason;
    }

    private static void recordHistoryOutcome(Map<String, Integer> counts, JSONObject confirmed,
            Map<String, UsReferenceAlerts.Observation> assessed, Map<String, UsReferenceAlerts.Observation> baseline,
            String symbol, BigDecimal price, String reason) {
        String outcome = reason;
        if (baseline.containsKey(symbol)) outcome = "already_assessed_without_history";
        else if (assessed.containsKey(symbol)) outcome = "newly_assessed_with_history";
        else if (price != null) {
            try {
                if (price.compareTo(new BigDecimal(confirmed.optString(symbol))) != 0) outcome = "close_basis_mismatch";
            } catch (NumberFormatException invalid) {
                outcome = "invalid_history_close";
            }
        }
        counts.merge(outcome, 1, Integer::sum);
    }

    private static void auditOperatingBarriers(JSONObject row, JSONObject facts, BigDecimal close,
                                               LocalDate day, JSONArray barriers) throws JSONException {
        try {
            LocalDate period = LocalDate.parse(facts.getString("end"));
            if (period.isBefore(day.minusMonths(13))) barriers.put("stale_operating_financials");
            if (!period.isBefore(day) || !LocalDate.parse(row.getString("filed")).isBefore(day)
                    || !LocalDate.parse(row.getString("share_date")).isBefore(day))
                barriers.put("financial_evidence_not_available_as_of_close");
            var cash = new BigDecimal(facts.getString("cash"));
            var priorCash = new BigDecimal(facts.getString("prior_cash"));
            var sales = new BigDecimal(facts.getString("sales"));
            var priorSales = new BigDecimal(facts.getString("prior_sales"));
            var cap = close.multiply(new BigDecimal(row.getString("shares")));
            if (cap.signum() <= 0 || cash.signum() <= 0 || priorCash.signum() <= 0
                    || sales.signum() <= 0 || priorSales.signum() <= 0) {
                barriers.put("non_positive_operating_inputs");
                return;
            }
            if (sales.compareTo(priorSales.multiply(new BigDecimal("0.85"))) < 0)
                barriers.put("sales_deterioration");
            if (cash.compareTo(priorCash.multiply(new BigDecimal("0.80"))) < 0)
                barriers.put("operating_cash_deterioration");
            if (cash.compareTo(cap.multiply(new BigDecimal("0.075"))) < 0)
                barriers.put("below_cheap_cash_yield");
            if (cap.compareTo(sales.multiply(new BigDecimal("1.50"))) > 0)
                barriers.put("above_cheap_sales_multiple");
        } catch (JSONException | DateTimeParseException | NumberFormatException invalid) {
            barriers.put("malformed_operating_evidence");
        }
    }

    private enum CompositePolicy { STANDARD, SHADOW_ONE_CORROBORATOR,
        SHADOW_MISSING_BALANCE_CONTINUITY, SHADOW_LOWER_CASH_YIELD, SHADOW_HIGHER_SALES_MULTIPLE }
    private record CompositeEvidence(ValueAlertMeter.Score score, int confidence, JSONArray families) {}

    /**
     * Absolute cash-flow and sales multiples share a market-cap denominator and
     * count as one valuation family. Price history, balance and trends are corroborators.
     */
    private static CompositeEvidence compositeEvidence(JSONObject row, BigDecimal close, LocalDate day,
            JSONObject history, CompositePolicy policy) {
        var facts = row.optJSONObject("operating_recovery");
        if (facts == null || close == null || close.signum() <= 0) return null;
        try {
            var end = LocalDate.parse(facts.getString("end"));
            var filed = LocalDate.parse(row.getString("filed"));
            var shares = LocalDate.parse(row.getString("share_date"));
            if (!filed.isBefore(day) || !shares.isBefore(day) || !end.isBefore(day)
                    || end.isBefore(day.minusMonths(13)) || shares.isBefore(day.minusMonths(13))) return null;
            String sic = row.optString("sec_sic");
            if (sic.startsWith("6") || sic.startsWith("49")) return null;
            Integer balance = meterBalance(row);
            if (Integer.valueOf(0).equals(balance) || !row.optBoolean("operating_only")
                    && new BigDecimal(row.getString("equity")).signum() <= 0) return null;
            double cap = close.multiply(new BigDecimal(row.getString("shares"))).doubleValue();
            double sales = new BigDecimal(facts.getString("sales")).doubleValue();
            double priorSales = new BigDecimal(facts.getString("prior_sales")).doubleValue();
            double cash = new BigDecimal(facts.getString("cash")).doubleValue();
            double priorCash = new BigDecimal(facts.getString("prior_cash")).doubleValue();
            if (!Double.isFinite(cap) || !Double.isFinite(sales) || !Double.isFinite(priorSales)
                    || !Double.isFinite(cash) || !Double.isFinite(priorCash)
                    || !(cap > 0 && sales > 0 && priorSales > 0 && cash > 0 && priorCash > 0)) return null;
            double multiple = cap / sales;
            double cashYield = cash / cap;
            double salesTrend = sales / priorSales;
            double cashTrend = cash / priorCash;
            boolean priceRecovery = historySupports(history, row.getString("symbol"), day, close);
            double priceRatio = historicPriceRatio(history, row.getString("symbol"), day, close);
            boolean historyPresent = Double.isFinite(priceRatio);
            if (sic.isEmpty() && (!priceRecovery || !Integer.valueOf(100).equals(balance))) return null;
            boolean sufficientHistory = priceRecovery || historyPresent && priceRatio >= 0.80;
            boolean healthyBalance = balance != null && balance >= 70;
            boolean stableActivity = salesTrend >= 0.85 && cashTrend >= 0.80;
            boolean severeDeterioration = salesTrend < 0.70 || cashTrend < 0.60;
            boolean earningsDeterioration = facts.has("operating_profit") && facts.has("prior_operating_profit")
                    && new BigDecimal(facts.getString("operating_profit")).compareTo(
                            new BigDecimal(facts.getString("prior_operating_profit"))) < 0;
            boolean cheap = cashYield >= (policy == CompositePolicy.SHADOW_LOWER_CASH_YIELD ? 0.06 : 0.075)
                    && multiple <= (policy == CompositePolicy.SHADOW_HIGHER_SALES_MULTIPLE ? 1.75 : 1.50);
            boolean expensive = cashYield <= 0.035 && multiple >= 2.50;
            if ((!cheap && !expensive) || severeDeterioration
                    || healthyBalance && balance < 100 && earningsDeterioration && !priceRecovery) return null;

            int corroborators = (sufficientHistory ? 1 : 0)
                    + (healthyBalance ? 1 : 0) + (stableActivity ? 1 : 0);
            boolean oneCorroborator = policy == CompositePolicy.SHADOW_ONE_CORROBORATOR
                    && (sufficientHistory || healthyBalance);
            if (corroborators < (oneCorroborator ? 1 : 2)) return null;
            // A missing balance sheet requires actual recovery, not price continuity alone.
            if (balance == null && !priceRecovery
                    && policy != CompositePolicy.SHADOW_MISSING_BALANCE_CONTINUITY) return null;
            var families = new JSONArray().put("absolute_cash_sales");
            if (sufficientHistory) families.put("price_history");
            if (healthyBalance) families.put("balance_sheet");
            // Trend shares sales and cash inputs with the value anchor. Count it in
            // confidence at lower weight and require an independent balance or price family.
            if (stableActivity) families.put("operating_trend");
            int confidence = 33 + (sufficientHistory ? priceRecovery ? 20 : 12 : 0)
                    + (healthyBalance ? balance == 100 ? 19 : 14 : 0)
                    + (stableActivity ? 10 : 0);
            long age = java.time.temporal.ChronoUnit.DAYS.between(end, day);
            confidence -= (int) Math.max(0, age - 180) / 30;
            if (earningsDeterioration) confidence -= 8;
            if (confidence < 50) return null;
            if (expensive) return new CompositeEvidence(new ValueAlertMeter.Score(0, 0, corroborators + 1),
                    confidence, families);
            int points = cashYield >= 0.15 && multiple <= 0.75 ? 83 : cashYield >= 0.10 && multiple <= 1.0 ? 73 : 64;
            if (priceRecovery) points += 7;
            if (salesTrend >= 1.02 && cashTrend >= 1.02) points += 5;
            if (!row.optBoolean("operating_only") && nonPositiveFinancials(row)) points -= 4;
            if (earningsDeterioration) points -= 8;
            if (UsDisclosureEvidence.hasCommercialAgreement(row, day)
                    || facts.optBoolean("repurchases_within_operating_cash")) points += 2;
            int ceiling = confidence >= 78 && priceRecovery && points >= 85
                    && healthyBalance && !earningsDeterioration ? 3
                    : confidence >= 63 && !earningsDeterioration ? 2 : 1;
            return new CompositeEvidence(new ValueAlertMeter.Score(Math.min(100, points), ceiling, corroborators + 1),
                    confidence, families);
        } catch (JSONException | DateTimeParseException | NumberFormatException invalid) {
            return null;
        }
    }

    private static CompositeEvidence bookHistoryEvidence(JSONObject row, BigDecimal close, LocalDate day,
            JSONObject history) {
        if (!historySupports(history, row.optString("symbol"), day, close)) return null;
        String sic = row.optString("sec_sic");
        if (!sic.matches("[0-9]{4}") || sic.startsWith("6") || sic.startsWith("49")) return null;
        if (!Integer.valueOf(100).equals(meterBalance(row)) || !Integer.valueOf(100).equals(meterCash(row)))
            return null;
        try {
            var equityDate = LocalDate.parse(row.getString("equity_date"));
            var filed = LocalDate.parse(row.getString("filed"));
            var shareDate = LocalDate.parse(row.getString("share_date"));
            var cap = close.multiply(new BigDecimal(row.getString("shares")));
            var book = new BigDecimal(row.getString("equity"));
            if (!equityDate.isBefore(day) || !filed.isBefore(day) || !shareDate.isBefore(day)
                    || equityDate.isBefore(day.minusDays(150)) || shareDate.isBefore(day.minusDays(150))
                    || cap.signum() <= 0 || book.signum() <= 0
                    || cap.compareTo(book.multiply(new BigDecimal("0.65"))) > 0) return null;
            var families = new JSONArray().put("balance_sheet_discount").put("operating_cash_continuity")
                    .put("price_history");
            return new CompositeEvidence(new ValueAlertMeter.Score(65, 1, 3), 62, families);
        } catch (JSONException | DateTimeParseException | NumberFormatException invalid) {
            return null;
        }
    }

    private record OperatingPeer(int cik, String sic, double priceSales, double cashYield,
                                 double salesChange, double cashChange, int balance, boolean loss, double priceRatio,
                                 boolean profitDeterioration, boolean repurchasesWithinOperatingCash) {}
    private record IndependentOperating(ValueAlertMeter.Score score, boolean cycleOnly) {}

    private static OperatingPeer peerInputs(JSONObject row, BigDecimal close, LocalDate day, JSONObject history) {
        var facts = row.optJSONObject("operating_recovery");
        Integer balance = meterBalance(row);
        String sic = row.optString("sec_sic");
        if (close == null || facts == null || balance == null || balance < 70
                || !sic.matches("[0-9]{4}") || sic.charAt(0) == '6' || sic.startsWith("49")) return null;
        try {
            LocalDate end = LocalDate.parse(facts.getString("end"));
            LocalDate filed = LocalDate.parse(row.getString("filed"));
            LocalDate shares = LocalDate.parse(row.getString("share_date"));
            boolean operatingOnly = row.optBoolean("operating_only");
            if (end.isBefore(day.minusMonths(13)) || !end.isBefore(day) || !filed.isBefore(day)
                    || !shares.isBefore(day) || shares.isBefore(day.minusMonths(13))
                    || !operatingOnly && new BigDecimal(row.getString("equity")).signum() <= 0) return null;
            double capital = close.multiply(new BigDecimal(row.getString("shares"))).doubleValue();
            double sales = new BigDecimal(facts.getString("sales")).doubleValue();
            double pastSales = new BigDecimal(facts.getString("prior_sales")).doubleValue();
            double cash = new BigDecimal(facts.getString("cash")).doubleValue();
            double pastCash = new BigDecimal(facts.getString("prior_cash")).doubleValue();
            if (!(capital > 0 && sales > 0 && pastSales > 0 && cash > 0 && pastCash > 0)) return null;
            double multiple = capital / sales;
            double yield = cash / capital;
            double salesChange = sales / pastSales;
            double cashChange = cash / pastCash;
            if (!(Double.isFinite(multiple) && Double.isFinite(yield)
                    && Double.isFinite(salesChange) && Double.isFinite(cashChange))) return null;
            return new OperatingPeer(row.getInt("cik"), sic, multiple, yield, salesChange, cashChange,
                    balance, !operatingOnly && new BigDecimal(row.getString("profit")).signum() <= 0,
                    historicPriceRatio(history, row.getString("symbol"), day, close),
                    facts.has("operating_profit") && facts.has("prior_operating_profit")
                            && new BigDecimal(facts.getString("operating_profit")).compareTo(
                                    new BigDecimal(facts.getString("prior_operating_profit"))) < 0,
                    facts.optBoolean("repurchases_within_operating_cash"));
        } catch (JSONException | DateTimeParseException | NumberFormatException invalid) {
            return null;
        }
    }

    private static Map<String, Map<Integer, OperatingPeer>> peerGroups(JSONArray records,
            Map<String, BigDecimal> prices, Map<String, LocalDate> splits, LocalDate day,
            JSONObject history) throws JSONException {
        var groups = new HashMap<String, Map<Integer, OperatingPeer>>();
        var issuers = new HashSet<Integer>();
        var duplicated = new HashSet<Integer>();
        for (int index = 0; index < records.length(); index++) {
            int cik = records.getJSONObject(index).getInt("cik");
            if (!issuers.add(cik)) duplicated.add(cik);
        }
        for (int index = 0; index < records.length(); index++) {
            var row = records.getJSONObject(index);
            String symbol = row.getString("symbol");
            var split = splits.get(symbol);
            var candidate = peerInputs(row, prices.get(symbol), day, history);
            if (candidate == null || duplicated.contains(candidate.cik())
                    || split != null && !split.isBefore(LocalDate.parse(row.getString("share_date")))) continue;
            groups.computeIfAbsent(candidate.sic(), ignored -> new HashMap<>()).put(candidate.cik(), candidate);
        }
        return groups;
    }

    private static IndependentOperating independentOperatingScore(OperatingPeer company,
            Map<String, Map<Integer, OperatingPeer>> groups, boolean priceRecovery) {
        if (company == null) return null;
        var industry = groups.get(company.sic());
        if (industry == null || !industry.containsKey(company.cik())) return null;
        var comparable = industry.values().stream().filter(peer -> peer.cik() != company.cik()).collect(java.util.stream.Collectors.toList());
        if (comparable.size() < 5) {
            if (!priceRecovery || company.profitDeterioration() || company.balance() != 100 || company.priceSales() > 0.8
                    || company.cashYield() < 0.15 || company.salesChange() < 0.95 || company.cashChange() < 0.95)
                return null;
            return new IndependentOperating(new ValueAlertMeter.Score(68, 1, 3), true);
        }
        double salesMedian = median(comparable, OperatingPeer::priceSales);
        double yieldMedian = median(comparable, OperatingPeer::cashYield);
        double salesCycle = median(comparable, OperatingPeer::salesChange);
        double cashCycle = median(comparable, OperatingPeer::cashChange);
        var pricePeers = comparable.stream().filter(peer -> Double.isFinite(peer.priceRatio())).collect(java.util.stream.Collectors.toList());
        boolean hasRelativePrice = pricePeers.size() >= 5 && Double.isFinite(company.priceRatio());
        boolean relativeWeakness = hasRelativePrice
                && company.priceRatio() < median(pricePeers, OperatingPeer::priceRatio) * 0.70;
        if (relativeWeakness && !priceRecovery) return null;
        if (company.priceSales() >= salesMedian && company.cashYield() <= yieldMedian)
            return new IndependentOperating(new ValueAlertMeter.Score(0, 0, 2), false);
        if (company.salesChange() < Math.max(0.85, salesCycle * 0.90)
                || company.cashChange() < Math.max(0.85, cashCycle * 0.90)
                || company.priceSales() > salesMedian * 0.75 || company.cashYield() < yieldMedian * 1.25
                || company.cashYield() < 0.09) return null;
        // Renormalize available independent evidence. Correlated multiples form one peer component.
        int peerPoints = company.priceSales() <= salesMedian * 0.50 && company.cashYield() >= yieldMedian * 1.75 ? 96 : 74;
        int cyclePoints = company.salesChange() >= Math.max(1.02, salesCycle)
                && company.cashChange() >= Math.max(1.02, cashCycle) ? 94 : 68;
        int points = (peerPoints * 55 + cyclePoints * 30 + (priceRecovery ? 95 * 15 : 0))
                / (priceRecovery ? 100 : 85);
        // Repurchases within reported operating cash flow are supplemental to, and correlated with, operating cash flow.
        if (company.repurchasesWithinOperatingCash()) points += 2;
        if (company.loss()) points -= 4;
        if (company.profitDeterioration()) points -= 10;
        int ceiling = priceRecovery && company.balance() == 100 && cyclePoints == 94 && peerPoints == 96 ? 3
                : priceRecovery || cyclePoints == 94 ? 2 : 1;
        if (company.profitDeterioration()) ceiling = Math.min(ceiling, 1);
        return new IndependentOperating(new ValueAlertMeter.Score(points, ceiling, priceRecovery ? 3 : 2), false);
    }

    private static double median(List<OperatingPeer> rows, java.util.function.ToDoubleFunction<OperatingPeer> metric) {
        var sorted = rows.stream().mapToDouble(metric).sorted().toArray();
        return sorted[sorted.length / 2] * 0.5 + sorted[(sorted.length - 1) / 2] * 0.5;
    }

    static JSONObject activityRow(JSONObject target) throws JSONException {
        return new JSONObject().put("symbol", target.getString("symbol")).put("exchange", target.getString("exchange"))
                .put("cik", target.getInt("cik")).put("market_only", true).put("partial_value", true);
    }

    // Price-only observations are exploration signals, not valuation evidence.
    static JSONObject verifiedPriceShock(LocalDate day, String symbol, BigDecimal close, JSONObject history) {
        if (close == null || close.signum() <= 0 || !day.toString().equals(history.optString("date"))
                || !"IWV".equals(history.optString("benchmark"))) return null;
        var paths = history.optJSONObject("price_shocks");
        var row = paths == null ? null : paths.optJSONObject(symbol);
        if (row == null || row.optInt("sessions") < 6 || row.optInt("sessions") > 21) return null;
        try {
            if (close.compareTo(new BigDecimal(row.getString("close"))) != 0) return null;
            var one = new BigDecimal(row.getString("one_day"));
            var five = new BigDecimal(row.getString("five_day"));
            if (one.compareTo(BigDecimal.ONE.negate()) <= 0 || five.compareTo(BigDecimal.ONE.negate()) <= 0) return null;
            boolean shock = one.compareTo(new BigDecimal("-0.08")) <= 0 || five.compareTo(new BigDecimal("-0.15")) <= 0;
            if (row.has("baseline_abs_median") || row.has("relative_shock")) {
                if (row.optInt("sessions") != 21 || !(row.opt("relative_shock") instanceof Boolean)) return null;
                var baseline = new BigDecimal(row.getString("baseline_abs_median"));
                if (baseline.signum() < 0) return null;
                boolean relative = one.compareTo(baseline.multiply(BigDecimal.valueOf(5))
                        .max(new BigDecimal("0.04")).negate()) <= 0;
                if (relative != row.optBoolean("relative_shock")) return null;
                shock |= relative;
            }
            if (!(row.opt("shock") instanceof Boolean) || shock != row.optBoolean("shock")) return null;
            return row;
        } catch (JSONException | NumberFormatException invalid) { return null; }
    }

    static int marketActivityPriority(LocalDate day, String symbol, Map<String, BigDecimal> closes, JSONObject history) {
        var close = closes.get(symbol);
        if (close == null) return 0;
        var shock = verifiedPriceShock(day, symbol, close, history);
        if (shock != null && shock.optBoolean("shock")) return 4;
        var path = marketPrices(day, Map.of(symbol, close), history).get(symbol);
        if (path == null) return 0;
        if (MarketActivityAssessment.assess(path, List.of(), false, false).status() == MarketActivityAssessment.Status.EXPLORATION)
            return 3;
        if (path.position() <= 0.55 && path.drawdown() >= 0.70 && path.rebound() >= 1.025) return 2;
        return path.position() >= 0.85 ? 1 : 0;
    }

    static boolean marketActivityCandidate(LocalDate day, String symbol, Map<String, BigDecimal> closes, JSONObject history) {
        return marketActivityPriority(day, symbol, closes, history) > 0;
    }

    private static Map<String, MarketActivityAssessment.Price> marketPrices(LocalDate day,
            Map<String, BigDecimal> closes, JSONObject history) {
        var result = new HashMap<String, MarketActivityAssessment.Price>();
        var paths = history.optJSONObject("market_paths");
        if (paths == null || !day.toString().equals(history.optString("date"))
                || !"IWV".equals(history.optString("benchmark"))) return result;
        for (var item : closes.entrySet()) {
            var path = paths.optJSONArray(item.getKey());
            if (path == null || path.length() != 6 && path.length() != 7) continue;
            try {
                if (item.getValue().compareTo(new BigDecimal(path.getString(0))) != 0) continue;
                var price = MarketActivityAssessment.parse(path, 1);
                if (price != null) result.put(item.getKey(), price);
            } catch (JSONException | NumberFormatException invalid) {
                // Mismatched history is not evidence.
            }
        }
        return result;
    }

    private static double historicPriceRatio(JSONObject history, String symbol, LocalDate day, BigDecimal close) {
        var values = history.optJSONObject("one_year_price_ratio");
        if (values == null || !day.toString().equals(history.optString("date"))
                || !"IWV".equals(history.optString("benchmark"))) return Double.NaN;
        var ratio = values.optJSONArray(symbol);
        if (ratio == null || ratio.length() != 2) return Double.NaN;
        try {
            double yearly = new BigDecimal(ratio.getString(1)).doubleValue();
            return Double.isFinite(yearly) && yearly > 0 && close.compareTo(new BigDecimal(ratio.getString(0))) == 0
                    ? yearly : Double.NaN;
        } catch (JSONException | NumberFormatException invalid) {
            return Double.NaN;
        }
    }

    private static boolean historySupports(JSONObject history, String symbol, LocalDate day, BigDecimal close) {
        var verified = history.optJSONObject("confirmed");
        if (verified == null || !day.toString().equals(history.optString("date"))
                || !"IWV".equals(history.optString("benchmark"))) return false;
        try {
            return close.compareTo(new BigDecimal(verified.optString(symbol))) == 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    static ValueAlertMeter.Score flexibleUsScore(JSONObject row, BigDecimal close, LocalDate day) {
        var earnings = meterEps(row);
        var score = FlexibleValueMeter.assess(close, earnings, meterCash(row), meterBalance(row));
        String filedOn = row.optString("filed");
        if (score.ceiling() != 3 || filedOn.isEmpty()) return score;
        LocalDate filed;
        try {
            filed = LocalDate.parse(filedOn);
        } catch (DateTimeParseException invalid) {
            return new ValueAlertMeter.Score(0, 0, 0);
        }
        long age = java.time.temporal.ChronoUnit.DAYS.between(filed, day);
        if (age < 0) return new ValueAlertMeter.Score(0, 0, 0);
        var multiple = close.divide(earnings.get(0), java.math.MathContext.DECIMAL64);
        int valuationDiscount = multiple.multiply(BigDecimal.valueOf(0.8)).intValue();
        int freshnessDiscount = (int) Math.min(6, Math.max(0, age - 120) / 35);
        return new ValueAlertMeter.Score(score.points() - valuationDiscount - freshnessDiscount,
                score.ceiling(), score.confirmed());
    }

    static ValueAlertMeter.Score simpleAssetScore(JSONObject row, BigDecimal close, LocalDate day) {
        // Reported positive book and recurring operating cash can support a very deep
        // discount even when trailing earnings are negative. Keep this at tier one.
        String sic = row.optString("sec_sic");
        if (row.optBoolean("partial_value") || !sic.matches("[0-9]{4}")
                || sic.startsWith("6") || sic.startsWith("49") || sic.startsWith("10")
                || sic.startsWith("13") || sic.startsWith("67")
                || !Integer.valueOf(100).equals(meterCash(row))
                || !Integer.valueOf(100).equals(meterBalance(row))
                || UsDisclosureEvidence.marketAdverse(row, day) || close.signum() <= 0) return null;
        try {
            var equityDay = LocalDate.parse(row.getString("equity_date"));
            var shareDay = LocalDate.parse(row.getString("share_date"));
            var filed = LocalDate.parse(row.getString("filed"));
            if (equityDay.isBefore(day.minusDays(120)) || shareDay.isBefore(day.minusDays(120))
                    || equityDay.isAfter(filed) || shareDay.isAfter(filed) || !filed.isBefore(day)) return null;
            var cap = close.multiply(new BigDecimal(row.getString("shares")));
            var equity = new BigDecimal(row.getString("equity"));
            if (cap.signum() <= 0 || equity.signum() <= 0
                    || cap.compareTo(equity.multiply(new BigDecimal("0.4"))) > 0) return null;
            return new ValueAlertMeter.Score(65, 1, 2);
        } catch (JSONException | DateTimeParseException | NumberFormatException invalid) {
            return null;
        }
    }

    private static ValueAlertMeter.Score recoverNonPositiveProfit(JSONObject row, BigDecimal close) throws JSONException {
        var profit = new BigDecimal(row.getString("profit"));
        var equity = new BigDecimal(row.getString("equity"));
        if (profit.signum() > 0 || equity.signum() <= 0
                || !Integer.valueOf(100).equals(meterCash(row))) return null;
        var earnings = meterEps(row);
        if (earnings.size() < 2 || earnings.get(1).signum() <= 0
                || earnings.get(0).compareTo(earnings.get(1)) <= 0) return null;
        var cap = close.multiply(new BigDecimal(row.getString("shares")));
        if (cap.signum() <= 0) return null;
        // Documented strong cash evidence and growing annual EPS corroborate the book
        // valuation. Non-positive trailing profit limits this route to the first tier.
        return cap.multiply(BigDecimal.valueOf(2)).compareTo(equity) <= 0
                ? new ValueAlertMeter.Score(65, 1, 3) : new ValueAlertMeter.Score(0, 0, 3);
    }

    private static ValueAlertMeter.Score scoreParallelOperating(JSONObject evidence, BigDecimal close,
            LocalDate day, LocalDate split, boolean verifiedHistory) throws JSONException {
        if (evidence == null || !reusable(evidence, day)) return null;
        LocalDate shares;
        try {
            shares = LocalDate.parse(evidence.getString("share_date"));
        } catch (JSONException | DateTimeParseException invalid) {
            return null;
        }
        if (shares.isAfter(LocalDate.parse(evidence.getString("filed")))
                || split != null && !split.isBefore(shares)) return null;
        var score = recoverFromCashAndSales(evidence, close, day, false);
        return score == null && verifiedHistory ? recoverFromCashAndSales(evidence, close, day, true) : score;
    }

    private static ValueAlertMeter.Score recoverFromCashAndSales(JSONObject row, BigDecimal close, LocalDate day,
            boolean supportedByHistory)
            throws JSONException {
        var facts = row.optJSONObject("operating_recovery");
        Integer balance = meterBalance(row);
        if (facts == null || balance == null || balance < 70) return null;
        if (!row.optBoolean("operating_only") && (new BigDecimal(row.getString("profit")).signum() > 0
                || new BigDecimal(row.getString("equity")).signum() <= 0)) return null;
        var end = LocalDate.parse(facts.getString("end"));
        if (!end.isBefore(day) || end.isBefore(day.minusMonths(13))) return null;
        var cash = new BigDecimal(facts.getString("cash"));
        var priorCash = new BigDecimal(facts.getString("prior_cash"));
        var sales = new BigDecimal(facts.getString("sales"));
        var priorSales = new BigDecimal(facts.getString("prior_sales"));
        var cap = close.multiply(new BigDecimal(row.getString("shares")));
        if (cash.signum() <= 0 || priorCash.signum() <= 0 || sales.signum() <= 0
                || priorSales.signum() <= 0 || cap.signum() <= 0) return null;
        var evidence = String.format(java.util.Locale.ROOT, "営業CF利回り %.1f%% · PSR %.2f倍",
                cash.divide(cap, java.math.MathContext.DECIMAL64).movePointRight(2).doubleValue(),
                cap.divide(sales, java.math.MathContext.DECIMAL64).doubleValue());
        if (supportedByHistory) {
            // Consider limited softness only with cash generation in both periods,
            // stable revenue and a large discount to cash flow as well as price evidence.
            if (cash.compareTo(priorCash.multiply(new BigDecimal("0.90"))) < 0
                    || sales.compareTo(priorSales) < 0
                    || cash.multiply(BigDecimal.valueOf(6)).compareTo(cap) < 0
                    || sales.compareTo(cap.multiply(BigDecimal.valueOf(2))) < 0) return null;
            return new ValueAlertMeter.Score(78, 2, 5, evidence);
        }
        if (cash.compareTo(priorCash) < 0 || sales.compareTo(priorSales) < 0) {
            // Weakening operations plus both expensive multiples are enough for a non-match.
            // A discount on either measure still needs the independent checks or price history.
            if (row.optBoolean("operating_only") && cash.multiply(BigDecimal.valueOf(20)).compareTo(cap) < 0
                    && cap.compareTo(sales.multiply(BigDecimal.valueOf(2))) > 0) {
                return new ValueAlertMeter.Score(0, 0, 4, evidence + " · 前年比で営業CFまたは売上が低下");
            }
            return null;
        }
        boolean lowPrice = cash.multiply(BigDecimal.TEN).compareTo(cap) >= 0 && sales.compareTo(cap) >= 0;
        boolean strongDiscount = cash.multiply(BigDecimal.valueOf(5)).compareTo(cap) >= 0
                && sales.compareTo(cap.multiply(BigDecimal.valueOf(2))) >= 0 && balance == 100;
        return strongDiscount ? new ValueAlertMeter.Score(82, 2, 4, evidence)
                : lowPrice ? new ValueAlertMeter.Score(66, 1, 4, evidence) : new ValueAlertMeter.Score(0, 0, 4);
    }

    static JSONArray ultraAudit(LocalDate day, String provider, String hash, JSONArray records,
            Map<String, BigDecimal> prices, UsScreen.Fx fx, Map<String, LocalDate> splits) throws JSONException {
        return ultraAudit(day, provider, hash, records, prices, fx, splits, new JSONObject());
    }

    static JSONArray ultraAudit(LocalDate day, String provider, String hash, JSONArray records,
            Map<String, BigDecimal> prices, UsScreen.Fx fx, Map<String, LocalDate> splits, JSONObject history)
            throws JSONException {
        var meter = screen(day, provider, hash, records, prices, fx, splits, history)
                .getJSONObject("reference_screen").getJSONObject("meter_rows");
        var results = new JSONArray();
        for (int i = 0; i < records.length(); i++) {
            var row = records.getJSONObject(i);
            var symbol = row.getString("symbol");
            var scored = meter.optJSONArray(UsReferenceAlerts.meterKey(row.getString("exchange"),
                    row.getInt("cik"), symbol));
            if (scored == null || scored.getInt(3) == 0
                    || new ValueAlertMeter.Score(scored.getInt(0), scored.getInt(1), scored.getInt(2))
                            .level(ValueAlertMeter.DEFAULT) != 3) continue;
            var evidence = new JSONObject().put("symbol", symbol).put("cik", row.getInt("cik"))
                    .put("route", row.optBoolean("partial_value") || nonPositiveFinancials(row) ? "flexible" : "strict")
                    .put("filed", row.getString("filed")).put("share_date", row.getString("share_date"))
                    .put("accession", row.optString("accession")).put("score", scored.getInt(0))
                    .put("ceiling", scored.getInt(1)).put("confirmed", scored.getInt(2))
                    .put("budget_quantity", scored.getInt(3)).put("eps", row.optJSONArray("meter_eps"))
                    .put("cash_evidence_score", row.opt("meter_cash")).put("balance_evidence_score", row.opt("meter_balance"))
                    .put("sec_sic", row.opt("sec_sic"))
                    .put("operating_facts", row.optJSONObject("operating_recovery"))
                    .put("verified_disclosure", row.optJSONObject("verified_disclosure"))
                    .put("notification_delivery_tested", false);
            var eps = meterEps(row);
            if (!eps.isEmpty() && eps.get(0).signum() > 0) {
                evidence.put("price_to_latest_annual_eps", prices.get(symbol)
                        .divide(eps.get(0), 2, java.math.RoundingMode.HALF_UP).toPlainString());
            }
            results.put(evidence);
        }
        return results;
    }

    private static List<BigDecimal> meterEps(JSONObject row) {
        var history = row.optJSONArray("meter_eps");
        if (history == null || history.length() > 3) return List.of();
        var eps = new ArrayList<BigDecimal>();
        for (int index = 0; index < history.length(); index++) {
            var value = history.optString(index, "");
            try {
                eps.add(new BigDecimal(value));
            } catch (NumberFormatException invalid) {
                return List.of();
            }
        }
        return eps;
    }

    private static Integer meterCash(JSONObject row) {
        int cash = row.optInt("meter_cash", -1);
        return cash == 0 || cash == 50 || cash == 100 ? cash : null;
    }

    private static Integer meterBalance(JSONObject row) {
        int value = row.optInt("meter_balance", -1);
        return value == 0 || value == 50 || value == 70 || value == 100 ? value : null;
    }

    private static JSONObject coverage(int count) throws JSONException {
        return new JSONObject().put("with_close_and_reference_financials", count);
    }

    private UsDeviceFinancials() {}
}
