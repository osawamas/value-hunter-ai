package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;

/** Same-session comparison restricted to candidates in a previous market audit. */
public final class UsTargetedRecovery {
    private static JSONObject read(Path directory, String file) throws Exception {
        return new JSONObject(Files.readString(directory.resolve(file)));
    }

    private static HashSet<String> symbols(JSONArray input) throws Exception {
        var result = new HashSet<String>();
        for (int i = 0; i < input.length(); i++) result.add(input.getString(i));
        return result;
    }

    public static void main(String[] args) throws Exception {
        var directory = Path.of(args[0]);
        var scope = read(directory, "targeted_scope.json");
        var day = LocalDate.parse(scope.getString("trade_date"));
        var prior = read(directory, "us-archived-coverage.json");
        if (!day.toString().equals(prior.getString("trade_date"))) throw new IllegalArgumentException("Wrong audit date");
        var previous = prior.getJSONObject("valuation").getJSONObject("us_independent_valuation").getJSONObject("by_symbol");
        var recovery = symbols(scope.getJSONArray("recovery"));
        var reference = symbols(scope.getJSONArray("reference"));
        var prices = UsDeviceFinancials.prices(new JSONArray(Files.readString(directory.resolve("targeted_quotes.json"))));
        var splitData = read(directory, "targeted_splits.json");
        var splits = new HashMap<String, LocalDate>();
        for (var iterator = splitData.keys(); iterator.hasNext();) {
            String symbol = iterator.next();
            splits.put(symbol, LocalDate.parse(splitData.getString(symbol)));
        }
        var nyse = UsMarketCoverage.directory(Files.readString(directory.resolve("otherlisted.txt")), false);
        var nasdaq = UsMarketCoverage.directory(Files.readString(directory.resolve("nasdaqlisted.txt")), true);
        var targets = UsDeviceFinancials.targets(nyse, nasdaq, read(directory, "targeted_directory.json"), prices.keySet());
        var rows = new JSONArray();
        var targetCount = new HashSet<String>();
        var blocks = new TreeMap<String, Integer>();
        for (int i = 0; i < targets.length(); i++) {
            var target = targets.getJSONObject(i);
            String symbol = target.getString("symbol");
            if (!recovery.contains(symbol)) continue;
            targetCount.add(symbol);
            int cik = target.getInt("cik");
            String id = String.format(java.util.Locale.ROOT, "CIK%010d.json", cik);
            try {
                var facts = read(directory.resolve("targeted_sec"), "facts-" + id);
                var issuer = read(directory.resolve("targeted_sec"), "issuer-" + id);
                String sic = UsDisclosureEvidence.industryCode(issuer, cik);
                if (sic.isEmpty()) {
                    blocks.merge("industry_unverified", 1, Integer::sum);
                    continue;
                }
                var row = UsDeviceFinancials.assessFetch(target, facts, day).row();
                if (row == null) {
                    blocks.merge("no_financial_record", 1, Integer::sum);
                    continue;
                }
                rows.put(row.put("sec_sic", sic));
            } catch (java.io.IOException | org.json.JSONException unavailable) {
                blocks.merge("sec_inputs_unavailable", 1, Integer::sum);
            }
        }

        var stage = new UsIndependentValuation.Stage(rows, prices, day, splits);
        var byRoute = new TreeMap<String, Integer>();
        var ready = new JSONObject();
        for (int i = 0; i < rows.length(); i++) {
            var row = rows.getJSONObject(i);
            String symbol = row.getString("symbol");
            var saved = previous.getJSONObject(symbol);
            var risk = saved.getJSONObject("risk");
            if (!"provisional".equals(saved.optString("status")) || risk.optBoolean("financial_hold")
                    || risk.optBoolean("disclosure") || risk.optBoolean("shrinking_cash")) {
                blocks.merge("prior_financial_risk_or_status", 1, Integer::sum);
                continue;
            }
            var assessment = stage.evaluate(row, prices.get(symbol), day, splits.get(symbol));
            String route = assessment.detail().optString("verified_recovery");
            if (route.isEmpty()) {
                blocks.merge("recovery_not_verified", 1, Integer::sum);
                continue;
            }
            var decision = assessment.decision();
            if (decision == null || !decision.cheap() || !route.equals(decision.route())) {
                blocks.merge("existing_or_conflicting_route", 1, Integer::sum);
                continue;
            }
            var score = new UsIndependentValuation.Audit().record(symbol, assessment, false);
            if (score == null || score.level(ValueAlertMeter.DEFAULT) != 1) {
                blocks.merge("conflicting_signal", 1, Integer::sum);
                continue;
            }
            ready.put(symbol, route);
            byRoute.merge(route, 1, Integer::sum);
        }
        var rate = new BigDecimal(scope.getString("fx"));
        int budget100 = 0, budgetOne = 0, budgetOutside = 0, missing = 0;
        for (String symbol : reference) {
            var close = prices.get(symbol);
            if (close == null) missing++;
            else if (close.multiply(rate).movePointRight(2).compareTo(BigDecimal.valueOf(100_000)) <= 0) budget100++;
            else if (close.multiply(rate).compareTo(BigDecimal.valueOf(100_000)) <= 0) budgetOne++;
            else budgetOutside++;
        }
        var out = new JSONObject().put("trade_date", day.toString())
                .put("recovery_targeted", recovery.size()).put("recovery_identity_matched", targetCount.size())
                .put("recovery_financial_rows", rows.length()).put("recovery_tier_one_candidates", ready.length())
                .put("route_counts", new JSONObject(byRoute)).put("candidate_routes", ready)
                .put("blocked", new JSONObject(blocks)).put("reference_targeted", reference.size())
                .put("reference_budget_100", budget100).put("reference_budget_one", budgetOne)
                .put("reference_outside_budget", budgetOutside).put("reference_missing_close", missing)
                .put("device_history_verified", false).put("broad_market_replayed", false)
                .put("estimated_or_non_match_additions_measured", false)
                .put("quotes", scope.getJSONObject("quote_status"))
                .put("sec", read(directory, "targeted_acquisition.json"));
        Files.writeString(directory.resolve("targeted-recovery-result.json"), out.toString(2));
        System.out.println(out.toString(2));
    }
}
