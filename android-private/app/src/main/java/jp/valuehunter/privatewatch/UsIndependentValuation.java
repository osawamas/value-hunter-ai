package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.HashMap;
import java.util.HashSet;
import org.json.JSONArray;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONException;
import org.json.JSONObject;

final class UsIndependentValuation {
    private enum Signal { ESTIMATE, CHEAP, NON_MATCH }
    private record Result(String route, Signal signal, String multiple) {}
    private record Peer(int cik, double multiple) {}
    record Decision(String route, boolean cheap, int confidence, int points, int ceiling, String evidence) {
        Decision(String route, boolean cheap, int confidence) {
            this(route, cheap, confidence, cheap ? 64 : 0, cheap ? 1 : 0, "");
        }
    }

    private static BigDecimal number(JSONObject row, String field) {
        return decimal(row.optString(field, "0"));
    }

    private static BigDecimal decimal(String raw) {
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException invalid) {
            return BigDecimal.ZERO;
        }
    }

    static List<Result> assess(JSONObject row, BigDecimal price, LocalDate day, LocalDate split) {
        var evidence = row.optJSONObject("independent_facts");
        var results = new ArrayList<Result>();
        if (evidence == null || price.signum() <= 0) return results;
        String sic = row.optString("sec_sic");
        boolean operatingCompany = sic.matches("[0-9]{4}") && !sic.startsWith("6")
                && !sic.startsWith("49") && !sic.startsWith("13") && !sic.startsWith("10");
        boolean clean = operatingCompany && !UsDisclosureEvidence.marketAdverse(row, day)
                && !preferredEquity(row, evidence, day, split)
                && number(row, "equity").signum() >= 0 && row.optInt("meter_balance", -1) != 0;
        var cashFlow = evidence.optJSONObject("cash_flow");
        for (String route : List.of("eps", "book", "sales", "cash_flow", "cash")) {
            var metric = evidence.optJSONObject(route);
            if (metric == null || !usable(metric, day, split)) continue;
            var value = number(metric, "value");
            // No comparison for a non-positive denominator.
            if (value.signum() <= 0) continue;
            boolean safe = clean && !metric.optBoolean("preferred");
            if (route.equals("eps")) {
                var series = metric.optJSONArray("series");
                if (series == null || series.length() == 0) continue;
                boolean stable = true;
                for (int i = 1; i < series.length(); i++) {
                    var previous = decimal(series.optString(i));
                    stable &= previous.signum() > 0 && value.compareTo(previous.multiply(new BigDecimal("0.8"))) >= 0;
                }
                boolean steadyCash = cashFlow != null && usable(cashFlow, day, split)
                        && cashFlow.optString("accession").equals(metric.optString("accession"))
                        && number(cashFlow, "value").signum() > 0 && number(cashFlow, "prior").signum() > 0;
                boolean cheap = safe && stable && series.length() >= 2 && steadyCash
                        && number(row, "profit").signum() >= 0
                        && price.compareTo(value.multiply(BigDecimal.valueOf(8))) <= 0;
                boolean expensive = safe && stable && series.length() >= 2 && number(row, "profit").signum() >= 0;
                for (int i = 0; i < series.length() && expensive; i++) {
                    expensive = price.compareTo(decimal(series.optString(i)).multiply(BigDecimal.valueOf(35))) >= 0;
                }
                add(results, "reported_eps", cheap ? Signal.CHEAP : expensive ? Signal.NON_MATCH : Signal.ESTIMATE, price, value);
                if (series.length() >= 3) {
                    var annual = new ArrayList<BigDecimal>();
                    for (int i = 0; i < series.length(); i++) annual.add(decimal(series.optString(i)));
                    annual.sort(BigDecimal::compareTo);
                    add(results, "normalized_eps", Signal.ESTIMATE, price, annual.get(annual.size() / 2));
                }
                continue;
            }
            var cap = price.multiply(number(metric, "shares"));
            if (cap.signum() <= 0) continue;
            switch (route) {
                case "book" -> add(results, "book_value", Signal.ESTIMATE, cap, value);
                case "sales" -> add(results, "price_sales", Signal.ESTIMATE, cap, value);
                case "cash" -> {
                    if (metric.has("net_cash_floor")) {
                        boolean cheap = safe && metric.optBoolean("sound_balance")
                                && number(metric, "net_cash_floor").compareTo(cap.multiply(BigDecimal.valueOf(2))) >= 0;
                        add(results, "net_cash_floor", cheap ? Signal.CHEAP : Signal.ESTIMATE, cap, number(metric, "net_cash_floor"));
                    }
                }
                case "cash_flow" -> {
                    add(results, "operating_cash_flow", Signal.ESTIMATE, cap, value);
                    if (metric.has("fcf")) {
                        boolean cheap = safe && metric.optBoolean("sound_balance")
                                && number(metric, "prior").signum() > 0
                                && value.compareTo(number(metric, "prior").multiply(new BigDecimal("0.8"))) >= 0
                                && number(metric, "fcf").multiply(BigDecimal.valueOf(5)).compareTo(cap) >= 0;
                        add(results, "free_cash_flow", cheap ? Signal.CHEAP : Signal.ESTIMATE, cap, number(metric, "fcf"));
                    }
                }
                default -> throw new IllegalStateException(route);
            }
        }
        return results;
    }

    static String reportedEpsMultiple(JSONObject row, BigDecimal price, LocalDate day, LocalDate split) {
        return assess(row, price, day, split).stream().filter(result -> result.route().equals("reported_eps"))
                .map(Result::multiple).findFirst().orElse("");
    }

    static String reportedOperatingCashFlow(JSONObject row, LocalDate day) {
        var evidence = row.optJSONObject("independent_facts");
        var cash = evidence == null ? null : evidence.optJSONObject("cash_flow");
        if (cash == null || !usable(cash, day, null)) return "";
        return cash.optString("value");
    }

    private static void add(List<Result> results, String route, Signal signal, BigDecimal price, BigDecimal denominator) {
        if (denominator.signum() > 0) results.add(new Result(route, signal,
                price.divide(denominator, 2, java.math.RoundingMode.HALF_UP).toPlainString()));
    }

    private static boolean usable(JSONObject metric, LocalDate day, LocalDate split) {
        try {
            var end = LocalDate.parse(metric.getString("end"));
            var filed = LocalDate.parse(metric.getString("filed"));
            return !end.isAfter(filed) && filed.isBefore(day) && !end.isBefore(day.minusMonths(13))
                    && (split == null || split.isBefore(end));
        } catch (java.time.DateTimeException | JSONException invalid) {
            return false;
        }
    }

    private static boolean preferredEquity(JSONObject row, JSONObject evidence, LocalDate day, LocalDate split) {
        if ("preferred_equity_present".equals(row.optString("strict_hold"))) return true;
        for (String name : List.of("book", "sales", "cash_flow", "cash")) {
            var metric = evidence.optJSONObject(name);
            if (metric != null && metric.optBoolean("preferred") && usable(metric, day, split)) return true;
        }
        return false;
    }

    record Assessment(List<Result> direct, JSONObject detail, Decision decision) {
        boolean assessed() { return !direct.isEmpty() || decision != null; }
    }

    private static String family(String route) {
        return switch (route) {
            case "reported_eps", "normalized_eps" -> "earnings";
            case "book_value", "net_cash_floor" -> "assets";
            case "operating_cash_flow", "free_cash_flow" -> "cash_flow";
            default -> "sales";
        };
    }

    private static boolean industry(String sic) {
        return sic.matches("[0-9]{4}") && !sic.startsWith("6")
                && !sic.startsWith("49") && !sic.startsWith("13") && !sic.startsWith("10");
    }

    static final class Stage {
        private final Map<String, List<Peer>> groups = new HashMap<>();
        private final Map<Integer, Integer> shareClasses = new HashMap<>();

        Stage(JSONArray records, Map<String, BigDecimal> prices, LocalDate day, Map<String, LocalDate> splits)
                throws JSONException {
            for (int i = 0; i < records.length(); i++) shareClasses.merge(records.getJSONObject(i).getInt("cik"), 1, Integer::sum);
            for (int i = 0; i < records.length(); i++) {
                var row = records.getJSONObject(i);
                int cik = row.getInt("cik");
                String sic = row.optString("sec_sic"), symbol = row.getString("symbol");
                if (!industry(sic) || shareClasses.get(cik) != 1 || !prices.containsKey(symbol)) continue;
                for (var result : assess(row, prices.get(symbol), day, splits.get(symbol))) {
                    double multiple = decimal(result.multiple()).doubleValue();
                    if (multiple > 0 && Double.isFinite(multiple))
                        index(sic, result.route(), new Peer(cik, multiple));
                }
                var sales = row.optJSONObject("independent_facts");
                sales = sales == null ? null : sales.optJSONObject("sales");
                if (sales == null || !usable(sales, day, splits.get(symbol)) || sales.optBoolean("preferred")) continue;
                double revenue = number(sales, "value").doubleValue();
                double profit = number(sales, "profit").doubleValue();
                double cap = prices.get(symbol).multiply(number(sales, "shares")).doubleValue();
                if (profit > 0 && revenue > profit && cap > 0 && Double.isFinite(cap / profit)) {
                    index(sic, "annual_margin", new Peer(cik, profit / revenue));
                    index(sic, "annual_per", new Peer(cik, cap / profit));
                }
            }
        }

        private void index(String sic, String route, Peer value) {
            for (String group : List.of(sic, sic.substring(0, 2)))
                groups.computeIfAbsent(group + "/" + route, unused -> new ArrayList<>()).add(value);
        }

        private List<Double> peers(String group, String route, int cik) {
            return groups.getOrDefault(group + "/" + route, List.of()).stream()
                    .filter(peer -> peer.cik() != cik).map(Peer::multiple).sorted().collect(java.util.stream.Collectors.toList());
        }

        Assessment evaluate(JSONObject row, BigDecimal price, LocalDate day, LocalDate split) throws JSONException {
            return evaluate(row, price, day, split, true, false);
        }

        Assessment evaluate(JSONObject row, BigDecimal price, LocalDate day, LocalDate split,
                            boolean pairedOperating, boolean verifiedHistory) throws JSONException {
            return evaluate(row, price, day, split, pairedOperating, verifiedHistory, Double.NaN, true, true, true);
        }

        Assessment evaluate(JSONObject row, BigDecimal price, LocalDate day, LocalDate split,
                            boolean pairedOperating, boolean verifiedHistory, double yearlyPriceRatio,
                            boolean minimumEvidence, boolean minimumEps, boolean build34) throws JSONException {
            var direct = assess(row, price, day, split);
            var detail = new JSONObject();
            var evidence = row.optJSONObject("independent_facts");
            if (evidence == null) return new Assessment(direct, detail, null);
            String sic = row.optString("sec_sic");
            int cik = row.getInt("cik");
            var book = evidence.optJSONObject("book");
            var sales = evidence.optJSONObject("sales");
            var cash = evidence.optJSONObject("cash_flow");
            boolean disclosureRisk = UsDisclosureEvidence.marketAdverse(row, day);
            boolean negativeEquity = number(row, "equity").signum() < 0
                    || book != null && usable(book, day, split) && number(book, "value").signum() < 0;
            boolean recentLoss = number(row, "profit").signum() < 0
                    || sales != null && usable(sales, day, split) && number(sales, "profit").signum() < 0;
            boolean shrinkingCash = cash != null && usable(cash, day, split) && number(cash, "prior").signum() > 0
                    && number(cash, "value").compareTo(number(cash, "prior").multiply(new BigDecimal("0.8"))) < 0;
            boolean preferred = preferredEquity(row, evidence, day, split);
            boolean financialRisk = disclosureRisk || negativeEquity || row.optInt("meter_balance", -1) == 0
                    || preferred;
            boolean ownGrowth = sales != null && usable(sales, day, split) && number(sales, "prior").signum() > 0
                    && number(sales, "value").compareTo(number(sales, "prior").multiply(new BigDecimal("1.25"))) > 0;
            var cheap = new HashSet<String>();
            var expensive = new HashSet<String>();
            var directCheap = new HashSet<String>();
            var directHigh = new HashSet<String>();
            var metrics = new JSONObject();
            var supporting = new JSONArray();
            var contrary = new JSONArray();
            for (var result : direct) {
                double multiple = decimal(result.multiple()).doubleValue();
                if (!(multiple > 0) || !Double.isFinite(multiple)) continue;
                String route = result.route(), category = family(route);
                var values = industry(sic) ? peers(sic, route, cik) : List.<Double>of();
                boolean broad = values.size() < 5;
                if (industry(sic) && broad) values = peers(sic.substring(0, 2), route, cik);
                double rank = values.isEmpty() ? -1 : percentile(values, multiple);
                boolean low = switch (route) {
                    case "reported_eps", "normalized_eps" -> multiple <= 8;
                    case "book_value" -> multiple <= 0.5;
                    case "price_sales" -> multiple <= 0.6;
                    case "operating_cash_flow" -> multiple <= 8.33;
                    case "free_cash_flow" -> multiple <= 10;
                    case "net_cash_floor" -> multiple <= 1;
                    default -> false;
                };
                boolean high = switch (route) {
                    case "reported_eps", "normalized_eps" -> multiple >= 25;
                    case "book_value" -> multiple >= 2.5;
                    case "price_sales" -> multiple >= 3;
                    case "operating_cash_flow", "free_cash_flow" -> multiple >= 25;
                    default -> false;
                };
                boolean comparable = values.size() >= (broad ? 20 : 5);
                if (low) directCheap.add(category);
                if (high) directHigh.add(category);
                if (low && comparable && rank <= (broad ? 0.2 : 0.35)) {
                    cheap.add(category);
                    supporting.put(route);
                }
                if (high && comparable && rank >= (broad ? 0.8 : 0.65)) {
                    expensive.add(category);
                    contrary.put(route);
                }
                metrics.put(route, new JSONObject().put("multiple", multiple).put("peer_count", values.size())
                        .put("percentile", rank < 0 ? JSONObject.NULL : rank)
                        .put("scope", broad ? "sic2" : "sic4").put("direction", low ? "cheap" : high ? "high" : "neutral"));
            }
            detail.put("metrics", metrics).put("supporting", supporting).put("contrary", contrary)
                    .put("risk", new JSONObject().put("negative_equity", negativeEquity)
                            .put("recent_loss", recentLoss).put("shrinking_cash", shrinkingCash)
                            .put("disclosure", disclosureRisk).put("financial_hold", financialRisk));
            if (row.optJSONObject("independent_facts") != null) {
                detail.put("route_inputs", new JSONObject()
                        .put("cash_usable", cash != null && usable(cash, day, split))
                        .put("sales_usable", sales != null && usable(sales, day, split))
                        .put("book_usable", book != null && usable(book, day, split))
                        .put("single_share_class", shareClasses.getOrDefault(cik, 0) == 1)
                        .put("industrial_comparables", industry(sic))
                        .put("cash_sales_same_filing", cash != null && sales != null
                                && !cash.optString("accession").isEmpty()
                                && cash.optString("accession").equals(sales.optString("accession")))
                        .put("cash_sales_same_period", cash != null && sales != null
                                && !cash.optString("end").isEmpty()
                                && cash.optString("end").equals(sales.optString("end")))
                        .put("cash_sales_same_shares", cash != null && sales != null
                                && number(cash, "shares").signum() > 0
                                && number(cash, "shares").compareTo(number(sales, "shares")) == 0)
                        .put("positive_fcf", cash != null && usable(cash, day, split) && number(cash, "fcf").signum() > 0)
                        .put("confirmed_weak_balance", row.optInt("meter_balance", -1) == 0)
                        .put("preferred_equity", preferred)
                        .put("verified_history", verifiedHistory)
                        .put("premium_signal", !directHigh.isEmpty())
                        .put("discount_signal", !directCheap.isEmpty()));
            }
            int rangeDirection = sales == null || !industry(sic) || !usable(sales, day, split) ? 0
                    : valuationRange(detail, sales, price, sic, cik);
            boolean quality = industry(sic) && shareClasses.getOrDefault(cik, 0) == 1 && !financialRisk && !shrinkingCash;
            Decision decision = null;
            if (quality && !recentLoss && directHigh.isEmpty() && directCheap.size() >= 2 && cheap.size() >= 1)
                decision = new Decision("combined_metrics", true, 67);
            else if (quality && !ownGrowth && directCheap.isEmpty() && directHigh.size() >= 2 && expensive.size() >= 2)
                decision = new Decision("peer_non_match", false, 67);
            else if (quality && rangeDirection > 0 && !recentLoss && directHigh.isEmpty() && cheap.contains("sales"))
                decision = new Decision("supported_value_range", true, 64);
            else if (quality && rangeDirection < 0 && !ownGrowth && directCheap.isEmpty() && expensive.contains("sales"))
                decision = new Decision("supported_value_range", false, 64);
            else if (quality && !recentLoss && directHigh.isEmpty() && cheap.contains("assets")
                    && book != null && book.optBoolean("sound_balance")
                    && metrics.has("book_value") && metrics.getJSONObject("book_value").getDouble("multiple") <= 0.30)
                decision = new Decision("deep_book_discount", true, 60);
            else if (quality && recentLoss && directHigh.isEmpty() && cash != null && cash.optBoolean("sound_balance")
                    && lossCashDiscount(metrics))
                decision = new Decision("loss_with_cash_discount", true, 62);
            else if (quality && recentLoss && directHigh.isEmpty()
                    && supportsOperatingAssetDiscount(book, cash, metrics))
                decision = new Decision("loss_operating_asset_discount", true, 62, 60, 1,
                        "親会社純資産に対する株価の割引と、前年以上の営業CFを確認");
            else if (quality && !recentLoss && directHigh.isEmpty() && book != null && book.optBoolean("sound_balance")
                    && !book.optBoolean("preferred") && below(metrics, "book_value", .30)
                    && cash != null && cash.optBoolean("sound_balance") && below(metrics, "operating_cash_flow", 12.5))
                decision = new Decision("book_cash_discount", true, 62);
            else if (quality && !ownGrowth && directCheap.isEmpty() && sales != null
                    && usable(sales, day, split) && number(sales, "prior").signum() > 0
                    && number(sales, "value").compareTo(number(sales, "prior").multiply(new BigDecimal("1.10"))) <= 0
                    && above(metrics, "price_sales", 5) && above(metrics, "operating_cash_flow", 35)
                    && !sales.optBoolean("preferred") && cash != null && !cash.optBoolean("preferred"))
                decision = new Decision("sales_cash_premium", false, 62);
            if (recentLoss && (sic.isEmpty() || industry(sic)) && shareClasses.getOrDefault(cik, 0) == 1
                    && !financialRisk && !shrinkingCash && directHigh.isEmpty() && cash != null && sales != null
                    && usable(cash, day, split) && usable(sales, day, split)
                    && !cash.optBoolean("preferred") && !sales.optBoolean("preferred")
                    && !cash.optString("accession").isEmpty()
                    && cash.optString("accession").equals(sales.optString("accession"))
                    && cash.optString("end").equals(sales.optString("end"))) {
                var recovery = recoveryRoute(evidence.optJSONObject("eps"), sales, cash, price, day, split);
                if (recovery != null) {
                    detail.put("verified_recovery", recovery);
                    if (decision == null) decision = new Decision(recovery, true, 66);
                }
            }
            // Same-filing operating ratios do not require a peer universe.
            boolean comparableOperatingInputs = (sic.isEmpty() || industry(sic))
                    && shareClasses.getOrDefault(cik, 0) == 1 && !financialRisk && !shrinkingCash;
            if (decision == null && pairedOperating && comparableOperatingInputs && recentLoss) {
                decision = pairedOperatingDecision(cash, sales, price, day, split, verifiedHistory,
                        directHigh.isEmpty(), directCheap.isEmpty());
            }
            if (decision == null && pairedOperating && !recentLoss && !financialRisk && !shrinkingCash
                    && (sic.isEmpty() || industry(sic)) && shareClasses.getOrDefault(cik, 0) == 1
                    && number(row, "profit").signum() == 0 && directHigh.isEmpty()) {
                var operating = pairedOperatingDecision(cash, sales, price, day, split, verifiedHistory,
                        true, false);
                if (operating != null && operating.cheap()) {
                    decision = new Decision("operating_without_reported_profit", true, operating.confidence(), 64, 1,
                            "同一決算の売上・営業CFとFCFで確認した割引");
                }
            }
            if (decision == null && minimumEvidence && !financialRisk && !shrinkingCash
                    && (sic.isEmpty() || industry(sic)) && directHigh.isEmpty()) {
                decision = operatingDivergence(cash, sales, day, split, yearlyPriceRatio, recentLoss);
            }
            // Negative book equity can prevent a buy, but cannot erase a measured premium
            // in both earnings and cash flow. Keep the book risk in the diagnostic.
            if (decision == null && minimumEvidence && !disclosureRisk && !preferred && !ownGrowth && !recentLoss
                    && directCheap.isEmpty() && belowGrowthRisk(cash)
                    && above(metrics, "reported_eps", 35) && above(metrics, "normalized_eps", 30)
                    && above(metrics, "free_cash_flow", 24)) {
                decision = new Decision("earnings_and_fcf_premium", false, 65, 0, 0,
                        "実績・正常化PERとFCF倍率が高水準");
            }
            if (minimumEps && !financialRisk && !shrinkingCash && !recentLoss && directHigh.isEmpty()
                    && (sic.isEmpty() || industry(sic)) && shareClasses.getOrDefault(cik, 0) == 1
                    && (decision == null || decision.cheap())) {
                var epsDecision = minimumEps(evidence.optJSONObject("eps"), cash, metrics, price, day, split);
                if (epsDecision != null && (decision == null || epsDecision.points() > decision.points()))
                    decision = epsDecision;
            }
            if (decision == null && build34 && !disclosureRisk && !preferred && directCheap.isEmpty()
                    && recentLoss && shareClasses.getOrDefault(cik, 0) == 1
                    && sales != null && cash != null && usable(sales, day, split) && usable(cash, day, split)
                    && !sales.optString("accession").isEmpty()
                    && sales.optString("accession").equals(cash.optString("accession"))
                    && sales.optString("end").equals(cash.optString("end"))
                    && number(sales, "prior").signum() > 0
                    && number(sales, "value").compareTo(number(sales, "prior")) < 0
                    && number(cash, "value").signum() < 0
                    && cash.has("fcf") && number(cash, "fcf").signum() < 0
                    && (above(metrics, "price_sales", 12) && above(metrics, "book_value", 5)
                    || (sic.isEmpty() || industry(sic)) && above(metrics, "price_sales", 20)
                        && number(sales, "value").compareTo(number(sales, "prior").multiply(new BigDecimal("0.85"))) <= 0)) {
                String basis = above(metrics, "book_value", 5) ? "PSRとPBRが高水準"
                        : "売上15%以上減少・PSR20倍以上";
                decision = new Decision("loss_cash_burn_premium", false, 68, 0, 0,
                        "売上減、営業CF・FCF赤字。"+basis);
            }
            if (decision == null && build34 && !financialRisk && !shrinkingCash && !recentLoss
                    && directHigh.isEmpty() && (sic.isEmpty() || industry(sic))
                    && shareClasses.getOrDefault(cik, 0) == 1) {
                decision = growthEps(evidence.optJSONObject("eps"), cash, price, day, split);
            }
            // Negative equity prevents an asset-based valuation. A first-tier
            // operating discount can still be assessed against durable earnings and cash.
            if (decision == null && negativeEquity && !recentLoss && !disclosureRisk && !preferred
                    && !shrinkingCash && row.optInt("meter_balance", -1) != 0 && (sic.isEmpty() || industry(sic))
                    && shareClasses.getOrDefault(cik, 0) == 1 && directHigh.isEmpty()
                    && cash != null && sales != null && usable(cash, day, split) && usable(sales, day, split)
                    && !cash.optString("accession").isEmpty()
                    && cash.optString("accession").equals(sales.optString("accession"))
                    && cash.optString("end").equals(sales.optString("end"))
                    && number(cash, "prior").signum() > 0 && number(sales, "prior").signum() > 0
                    && number(sales, "value").compareTo(number(sales, "prior").multiply(new BigDecimal("0.90"))) >= 0
                    && number(cash, "shares").signum() > 0
                    && number(cash, "shares").compareTo(number(sales, "shares")) == 0
                    && (!sic.isEmpty() || below(metrics, "price_sales", .4) && below(metrics, "free_cash_flow", 7.5))
                    && below(metrics, "reported_eps", 10) && below(metrics, "normalized_eps", 10)
                    && below(metrics, "free_cash_flow", 8) && below(metrics, "price_sales", .6)) {
                decision = new Decision("negative_equity_operating_discount", true, 63, 62, 1,
                        "純資産は負。実績・正常化PER、FCFと売上倍率による事業価値の割引");
            }
            // Book premiums are recorded as contrary evidence. In a solvent operating
            // company they cannot alone veto independently demonstrated cash earnings.
            if (decision == null && quality && !recentLoss
                    && (directHigh.isEmpty() || directHigh.size() == 1 && directHigh.contains("assets"))) {
                decision = repeatableCashDiscount(cash, evidence.optJSONObject("cash"), sales, price, day, split,
                        directHigh.contains("assets"));
            }
            if (decision == null && quality && !recentLoss && directHigh.size() == 1
                    && directHigh.contains("assets") && cash != null && cash.optBoolean("sound_balance")
                    && usable(cash, day, split) && number(cash, "prior").signum() > 0
                    && number(cash, "value").compareTo(number(cash, "prior")) >= 0) {
                var eps = evidence.optJSONObject("eps");
                if (eps != null && !eps.optString("accession").isEmpty()
                        && eps.optString("accession").equals(cash.optString("accession"))
                        && eps.optString("end").equals(cash.optString("end"))) {
                    var earnings = minimumEps(eps, cash, metrics, price, day, split);
                    if (earnings != null) decision = new Decision("cash_backed_eps_despite_book_premium",
                            true, 64, 62, 1, earnings.evidence() + "。営業CFは前年以上、PBRは高水準");
                }
            }
            if (decision == null && industry(sic) && shareClasses.getOrDefault(cik, 0) == 1
                    && !disclosureRisk && !preferred && directCheap.isEmpty()) {
                decision = persistentCashBurnPremium(cash, sales, price, day, split, detail);
            }
            // Cash available after liabilities and an operating reserve is a
            // separate valuation basis from earnings or book multiples.
            if (decision == null && industry(sic) && shareClasses.getOrDefault(cik, 0) == 1
                    && !disclosureRisk && !preferred) {
                decision = cashAfterOperatingReserve(evidence.optJSONObject("cash"), book, cash,
                        price, day, split, detail);
            }
            if (decision == null && cash != null) {
                decision = sustainedCashYield(row, cash, evidence.optJSONObject("cash"), price, day, split,
                        industry(sic) && cik > 0 && shareClasses.getOrDefault(cik, 0) == 1,
                        !preferred && !disclosureRisk && directHigh.isEmpty(), financialRisk || recentLoss || shrinkingCash, detail);
            }
            if (decision == null && sales != null && cash != null && !preferred && !disclosureRisk) {
                decision = annualOperatingValue(row, sales, cash, price, day, split,
                        industry(sic) && cik > 0 && shareClasses.getOrDefault(cik, 0) == 1,
                        directHigh.isEmpty(), directCheap.isEmpty(), financialRisk || recentLoss || shrinkingCash,
                        detail);
            }
            boolean verifiedIssuer = industry(sic) && cik > 0 && shareClasses.getOrDefault(cik, 0) == 1
                    && !preferred && !disclosureRisk && price.signum() > 0;
            // Evaluate the book sensitivity even when another route supplies the decision.
            var assetDecision = adjustedBookValue(book, evidence.optJSONObject("cash"), cash, price, day, split,
                    verifiedIssuer, !directHigh.isEmpty(), financialRisk || recentLoss || shrinkingCash, detail);
            if (decision == null) decision = assetDecision;
            if (decision == null) {
                decision = independentBookDiscount(row, book, cash, price, day, split, verifiedIssuer,
                        !directHigh.isEmpty(), financialRisk || recentLoss || shrinkingCash, detail);
            }
            if (decision == null && verifiedIssuer) {
                decision = corroboratedResearchValue(evidence, price, day, split, directCheap, directHigh,
                        financialRisk || recentLoss || shrinkingCash, detail);
            }
            if (decision == null && verifiedIssuer && directHigh.isEmpty() && recentLoss
                    && filingBasis(cash, day, split) && number(cash, "shares").signum() > 0
                    && cash.optBoolean("sound_balance") && verifiedConsecutiveOperatingYears(cash)
                    && number(cash, "prior_fcf").signum() > 0
                    && number(cash, "prior").compareTo(number(cash, "prior_fcf")) >= 0
                    && number(cash, "value").compareTo(number(cash, "fcf")) >= 0
                    && number(cash, "fcf").min(number(cash, "prior_fcf")).compareTo(
                            price.multiply(number(cash, "shares")).multiply(new BigDecimal("0.15"))) >= 0
                    && number(row, "shares").compareTo(number(cash, "shares")) == 0) {
                decision = new Decision("loss_with_repeated_fcf_discount", true, 64, 62, 1,
                        "赤字年度を含むが、2年度のFCF利回り15%以上を営業CFで確認");
            }
            // These absolute ratios have no peer-sector assumptions. Balance-sheet
            // financial firms still require a dedicated model.
            boolean operatingIssuer = sic.matches("[0-9]{4}") && !sic.startsWith("6")
                    && cik > 0 && shareClasses.getOrDefault(cik, 0) == 1
                    && !preferred && !disclosureRisk && price.signum() > 0;
            if (decision == null && operatingIssuer) {
                decision = measuredValueFallback(row, evidence, price, day, split, directHigh, directCheap,
                        financialRisk || recentLoss || shrinkingCash, detail);
            }
            return new Assessment(direct, detail, decision);
        }

        static Decision measuredValueFallback(JSONObject row, JSONObject facts, BigDecimal price,
                LocalDate day, LocalDate split, Set<String> premiums, Set<String> discounts, boolean risk,
                JSONObject detail) throws JSONException {
            var book = facts.optJSONObject("book");
            var sales = facts.optJSONObject("sales");
            var cash = facts.optJSONObject("cash_flow");
            var eps = facts.optJSONObject("eps");
            var checks = new JSONObject().put("risk", risk).put("premium_conflict", !premiums.isEmpty())
                    .put("discount_conflict", !discounts.isEmpty());
            detail.put("measured_value_checks", checks);
            var currentShares = verifiedCurrentShares(row, day, split);
            // Revenue and cash flows are issuer totals. A split affects cap via
            // share count, but does not invalidate these aggregate observations.
            var operatingSplit = currentShares.signum() > 0 ? null : split;
            boolean salesBasis = filingBasis(sales, day, operatingSplit) && verifiedConsecutiveOperatingYears(sales);
            boolean cashBasis = filingBasis(cash, day, operatingSplit) && verifiedConsecutiveOperatingYears(cash);
            boolean bookBasis = filingBasis(book, day, split);
            boolean epsBasis = filingBasis(eps, day, split);
            checks.put("annual_sales_basis", salesBasis).put("annual_cash_basis", cashBasis)
                    .put("book_basis", bookBasis).put("eps_basis", epsBasis);

            String riskText = risk ? "。財務リスクあり" : "";
            if (bookBasis && book.optBoolean("sound_balance")
                    && (premiums.isEmpty() || premiums.equals(Set.of("earnings")))
                    && !LocalDate.parse(book.getString("end")).isBefore(day.minusDays(150))) {
                var cap = conservativeMarketCap(row, book, price, day, split, true);
                var equity = number(book, "value");
                boolean discount = cap.signum() > 0 && equity.compareTo(cap.multiply(BigDecimal.valueOf(2))) >= 0;
                boolean operatingSupport = cashBasis && number(cash, "value").signum() > 0
                        && number(cash, "prior").signum() > 0
                        && number(cash, "value").min(number(cash, "prior"))
                            .compareTo(cap.multiply(new BigDecimal("0.06"))) >= 0
                        && (!cash.has("fcf") || number(cash, "fcf").signum() >= 0);
                checks.put("half_book_discount", discount).put("operating_support", operatingSupport);
                if (discount && operatingSupport)
                    return new Decision("book_discount_with_operating_support", true, 62, 62, 1,
                            "純資産50%減額後も時価総額以上、2年度の営業CF利回り6%以上"
                                    + (premiums.isEmpty() ? "" : "。PERは高水準") + riskText);
                if (cap.signum() > 0 && filingBasis(cash, day, null)
                        && cash.has("value") && (cashBasis && cash.has("prior") || cash.has("fcf"))) {
                    var burn = BigDecimal.ZERO.max(number(cash, "value").negate())
                            .max(number(cash, "prior").negate()).max(number(cash, "fcf").negate())
                            .max(number(cash, "prior_fcf").negate());
                    // With only one operating year use two years of observed burn
                    // as an additional stress assumption.
                    if (!cashBasis) burn = burn.multiply(BigDecimal.valueOf(2));
                    boolean deepDiscount = equity.multiply(new BigDecimal("0.25"))
                            .subtract(burn).compareTo(cap) >= 0;
                    checks.put("quarter_book_after_burn_covers_cap", deepDiscount);
                    if (deepDiscount)
                        return new Decision("deep_book_after_operating_reserve", true, 61, 61, 1,
                                "純資産75%減額と確認済み資金流出を織り込んでも時価総額以上"
                                        + (premiums.isEmpty() ? "" : "。PERは高水準") + riskText);
                }
            }

            if (discounts.isEmpty() && salesBasis) {
                var cap = conservativeMarketCap(row, sales, price, day, split, false);
                var revenue = number(sales, "value");
                var prior = number(sales, "prior");
                if (cap.signum() > 0 && revenue.min(prior).signum() > 0) {
                    var projected = growthAllowance(revenue, prior);
                    boolean hasMargins = sales.has("profit") && sales.has("prior_profit");
                    if (cap.compareTo(projected.multiply(BigDecimal.TEN)) >= 0)
                        return new Decision("extreme_sales_premium_after_growth", false, 63, 0, 0,
                                "増収がもう1年続く場合でも売上倍率10倍以上。利益率25%を仮定した利益倍率も40倍以上" + riskText);
                    var margin = number(sales, "profit").divide(revenue, java.math.MathContext.DECIMAL64)
                            .max(number(sales, "prior_profit").divide(prior, java.math.MathContext.DECIMAL64))
                            .max(new BigDecimal("0.15"));
                    // Give an issuer both its highest observed annual margin and a
                    // minimum 15% margin scenario, plus one year of repeated growth.
                    var projectedProfit = projected.multiply(margin);
                    boolean premium = hasMargins && cap.compareTo(projected.multiply(BigDecimal.valueOf(5))) >= 0
                            && cap.compareTo(projectedProfit.multiply(BigDecimal.valueOf(30))) >= 0;
                    checks.put("projected_sales_premium", premium).put("assumed_margin", margin);
                    if (premium)
                        return new Decision("sales_premium_after_growth_and_margin", false, 64, 0, 0,
                                "増収がもう1年続き、利益率を過去2年度の最高値または15%まで見込んでも、売上倍率5倍・利益倍率30倍以上" + riskText);
                    if (hasMargins && cashBasis && cash.optString("accession").equals(sales.optString("accession"))
                            && number(sales, "profit").compareTo(revenue.multiply(new BigDecimal("0.05"))) <= 0
                            && number(sales, "prior_profit").compareTo(prior.multiply(new BigDecimal("0.05"))) <= 0
                            && cash.has("prior") && cash.has("value")
                            && number(cash, "value").compareTo(revenue.multiply(new BigDecimal("0.08"))) <= 0
                            && number(cash, "prior").compareTo(prior.multiply(new BigDecimal("0.08"))) <= 0
                            && cap.compareTo(projected.multiply(BigDecimal.valueOf(4))) >= 0)
                        return new Decision("low_margin_sales_and_cash_premium", false, 64, 0, 0,
                                "増収継続を見込んでも売上倍率4倍以上。2年度とも利益率5%以下・営業CF率8%以下" + riskText);

                }
            }

            // Strong premium when only one revenue year is usable. A doubled
            // sales scenario and separately observed cash burn replace a
            // calculated growth rate, which may not be available.
            if (discounts.isEmpty() && !salesBasis && filingBasis(sales, day, operatingSplit)
                    && cashBasis && verifiedAnnualPeriod(sales)
                    && number(cash, "value").signum() < 0 && number(cash, "prior").signum() < 0) {
                var revenue = number(sales, "value");
                var cap = conservativeMarketCap(row, sales, price, day, split, false);
                if (revenue.signum() > 0 && cap.compareTo(revenue.multiply(BigDecimal.valueOf(20))) >= 0)
                    return new Decision("single_annual_sales_premium_with_burn", false, 61, 0, 0,
                            "売上が2倍になっても売上倍率10倍以上、別資料で2年度の営業CF赤字を確認" + riskText);
            }

            if (discounts.isEmpty() && cashBasis && number(cash, "value").min(number(cash, "prior")).signum() > 0) {
                var cap = conservativeMarketCap(row, cash, price, day, split, false);
                var projected = growthAllowance(number(cash, "value"), number(cash, "prior"));
                boolean premium = cap.compareTo(projected.multiply(BigDecimal.valueOf(25))) >= 0;
                checks.put("projected_operating_cash_premium", premium);
                if (premium)
                    return new Decision("operating_cash_premium_after_growth", false, 63, 0, 0,
                            "営業CFの増加がもう1年続いても時価総額が営業CFの25倍以上" + riskText);
            }

            if (cashBasis && cash.optBoolean("sound_balance")
                    && (premiums.isEmpty() || premiums.equals(Set.of("assets")))) {
                var cap = conservativeMarketCap(row, cash, price, day, split, true);
                var fcf = number(cash, "fcf");
                var priorFcf = number(cash, "prior_fcf");
                var balance = facts.optJSONObject("cash");
                boolean capitalBurden = filingBasis(balance, day, split)
                        && number(balance, "net_cash_floor").negate().compareTo(fcf.min(priorFcf)
                                .multiply(BigDecimal.valueOf(8))) > 0;
                if (cap.signum() > 0 && fcf.min(priorFcf).signum() > 0
                        && fcf.min(priorFcf).multiply(BigDecimal.TEN).compareTo(cap) >= 0
                        && number(cash, "value").compareTo(fcf) >= 0 && number(cash, "prior").compareTo(priorFcf) >= 0
                        && !capitalBurden)
                    return new Decision("repeat_fcf_discount", true, 64, 62, 1,
                            "低い方の2年度FCF利回りでも10%以上、両年度とも営業CFで裏付け"
                                    + (premiums.isEmpty() ? "" : "。資産倍率は高水準") + riskText);
            }

            var series = epsBasis ? eps.optJSONArray("series") : null;
            if (discounts.isEmpty() && series != null && series.length() >= 2) {
                var latest = decimal(series.optString(0));
                var prior = decimal(series.optString(1));
                if (latest.min(prior).signum() > 0) {
                    var projected = growthAllowance(latest, prior);
                    for (int index = 2; index < series.length(); index++)
                        projected = projected.max(decimal(series.optString(index)));
                    boolean premium = price.compareTo(projected.multiply(BigDecimal.valueOf(30))) >= 0;
                    checks.put("projected_eps_premium", premium);
                    if (premium)
                        return new Decision("earnings_premium_after_growth", false, 63, 0, 0,
                                "過去最高EPSと増益を見込んだEPSの高い方でもPER30倍以上" + riskText);
                }
            }
            return null;
        }

        private static BigDecimal growthAllowance(BigDecimal current, BigDecimal prior) {
            return current.max(prior).max(current.multiply(current)
                    .divide(prior, java.math.MathContext.DECIMAL64));
        }

        private static BigDecimal conservativeMarketCap(JSONObject row, JSONObject metric, BigDecimal price,
                LocalDate day, LocalDate split, boolean forDiscount) {
            var filingShares = number(metric, "shares");
            if (filingShares.signum() <= 0 || row.optString("strict_hold").equals("shares_for_filing_ambiguous"))
                return BigDecimal.ZERO;
            var currentShares = verifiedCurrentShares(row, day, split);
            if (split != null && !split.isBefore(LocalDate.parse(metric.optString("end"))))
                return price.multiply(currentShares);
            if (currentShares.signum() <= 0) {
                var observed = number(row, "shares");
                if (observed.signum() > 0 && filingShares.max(observed).compareTo(
                        filingShares.min(observed).multiply(new BigDecimal("1.25"))) > 0)
                    return BigDecimal.ZERO;
                return price.multiply(observed.signum() <= 0 ? filingShares
                        : forDiscount ? filingShares.max(observed) : filingShares.min(observed));
            }
            return price.multiply(forDiscount ? filingShares.max(currentShares) : filingShares.min(currentShares));
        }

        private static BigDecimal verifiedCurrentShares(JSONObject row, LocalDate day, LocalDate split) {
            try {
                var date = LocalDate.parse(row.getString("share_date"));
                var filed = LocalDate.parse(row.getString("filed"));
                if (date.isBefore(day.minusDays(150)) || date.isAfter(filed) || !filed.isBefore(day)
                        || split != null && !split.isBefore(date)
                        || row.optString("strict_hold").equals("shares_for_filing_ambiguous")) return BigDecimal.ZERO;
                return number(row, "shares");
            } catch (java.time.DateTimeException | JSONException invalid) {
                return BigDecimal.ZERO;
            }
        }

        private static boolean verifiedAnnualPeriod(JSONObject fact) {
            try {
                return annualSpan(LocalDate.parse(fact.getString("start")), LocalDate.parse(fact.getString("end")));
            } catch (java.time.DateTimeException | JSONException invalid) {
                return false;
            }
        }

        private static boolean verifiedConsecutiveOperatingYears(JSONObject fact) {
            try {
                var start = LocalDate.parse(fact.getString("start"));
                var earlierEnd = LocalDate.parse(fact.getString("prior_end"));
                long gap = java.time.temporal.ChronoUnit.DAYS.between(earlierEnd, start);
                return gap >= 1 && gap <= 14 && annualSpan(start, LocalDate.parse(fact.getString("end")))
                        && annualSpan(LocalDate.parse(fact.getString("prior_start")), earlierEnd);
            } catch (java.time.DateTimeException | JSONException invalid) {
                return false;
            }
        }

        static Decision independentBookDiscount(JSONObject row, JSONObject book, JSONObject cash,
                BigDecimal price, LocalDate day, LocalDate split, boolean verifiedIssuer,
                boolean contrary, boolean risk, JSONObject detail) throws JSONException {
            var checks = new JSONObject().put("risk", risk);
            detail.put("independent_book_checks", checks);
            String hold = null;
            var shares = book == null ? BigDecimal.ZERO : number(book, "shares");
            var cap = price.multiply(shares);
            if (!verifiedIssuer || book == null || book.optBoolean("preferred"))
                hold = "issuer_or_book_unverified";
            else if (!filingBasis(book, day, split)
                    || LocalDate.parse(book.getString("end")).isBefore(day.minusDays(150)))
                hold = "book_period_or_split_unverified";
            else if (cap.signum() <= 0 || shares.compareTo(number(row, "shares")) != 0)
                hold = "current_share_basis_unconfirmed";
            else if (number(book, "value").compareTo(cap.multiply(BigDecimal.valueOf(2))) < 0)
                hold = "half_book_below_market_cap";
            else if (contrary)
                hold = "contrary_valuation_signal";
            else if (!book.has("current_assets_after_liabilities"))
                hold = "asset_composition_missing_from_filing_snapshot";
            else if (number(book, "current_assets_after_liabilities").compareTo(cap) < 0)
                hold = "current_assets_after_liabilities_below_cap";
            else if (cash != null && usable(cash, day, null)
                    && number(book, "current_assets_after_liabilities")
                            .add(BigDecimal.ZERO.min(number(cash, "fcf")).min(number(cash, "value")))
                            .compareTo(cap) < 0)
                hold = "operating_burn_erodes_asset_support";
            checks.put("hold", hold == null ? "" : hold);
            if (hold != null) return null;
            return new Decision("current_asset_backed_book_discount", true, 65, 62, 1,
                    "純資産50%減額後と、全負債控除後の流動資産が時価総額以上"
                            + (risk ? "。別途、財務リスクの確認が必要" : ""));
        }

        static Decision adjustedBookValue(JSONObject book, JSONObject liquid, JSONObject cashFlow,
                BigDecimal price, LocalDate day, LocalDate split, boolean verifiedIssuer,
                boolean contrary, boolean risk, JSONObject detail) throws JSONException {
            var checks = new JSONObject().put("risk", risk);
            detail.put("adjusted_book_checks", checks);
            if (book == null || price.signum() <= 0 || number(book, "shares").signum() <= 0
                    || number(book, "value").signum() <= 0) {
                checks.put("hold", "missing_positive_book_price_or_shares");
                return null;
            }
            var bookValue = number(book, "value");
            var cap = price.multiply(number(book, "shares"));
            var adjusted = bookValue.multiply(new BigDecimal("0.50"));
            var scenarios = new JSONObject();
            for (String remaining : List.of("0.75", "0.50", "0.33", "0.25")) {
                var value = bookValue.multiply(new BigDecimal(remaining));
                scenarios.put(remaining, new JSONObject().put("value", value)
                        .put("covers_market_cap", value.compareTo(cap) >= 0));
            }
            checks.put("market_cap", cap).put("scenarios", scenarios);
            String hold = null;
            if (!verifiedIssuer || book.optBoolean("preferred"))
                hold = "issuer_share_class_sector_or_disclosure";
            else if (!filingBasis(book, day, split)
                    || LocalDate.parse(book.getString("end")).isBefore(day.minusDays(150)))
                hold = "book_filing_freshness_or_split";
            else if (adjusted.compareTo(cap) < 0)
                hold = "half_book_below_market_cap";
            else if (!book.optBoolean("sound_balance") || liquid == null || !liquid.has("net_cash_floor")
                    || !liquid.optBoolean("sound_balance") || liquid.optBoolean("preferred")
                    || !book.getString("end").equals(liquid.optString("end"))
                    || !book.getString("accession").equals(liquid.optString("accession"))
                    || number(book, "shares").compareTo(number(liquid, "shares")) != 0)
                hold = "common_book_and_net_cash_basis_unconfirmed";
            else {
                var floor = number(liquid, "net_cash_floor");
                var reserve = cashFlow != null && usable(cashFlow, day, null)
                        ? BigDecimal.ZERO.max(number(cashFlow, "value").negate())
                                .max(number(cashFlow, "prior").negate()).max(number(cashFlow, "fcf").negate())
                                .max(number(cashFlow, "prior_fcf").negate())
                        : BigDecimal.ZERO;
                checks.put("net_cash_floor", floor).put("observed_burn_reserve", reserve);
                if (floor.compareTo(bookValue) > 0 || floor.subtract(reserve).compareTo(cap) < 0)
                    hold = "net_cash_after_reserve_does_not_support_valuation";
                else if (contrary)
                    hold = "contrary_valuation_signal";
            }
            if (hold != null) {
                checks.put("hold", hold);
                return null;
            }
            checks.put("hold", "").put("basis", "cash_backed_half_book");
            return new Decision("cash_backed_half_book", true, 66, 63, 1,
                    "50%減額した純資産が時価総額以上。負債と確認できる資金流出を控除した現金で裏付け"
                            + (risk ? "。別途、財務リスクの確認が必要" : ""));
        }

        private static boolean filingBasis(JSONObject fact, LocalDate day, LocalDate split) {
            return fact != null && usable(fact, day, split)
                    && fact.optString("accession").matches("[0-9]{10}-[0-9]{2}-[0-9]{6}");
        }

        private static Decision corroboratedResearchValue(JSONObject facts, BigDecimal price, LocalDate day,
                LocalDate split, Set<String> discounts, Set<String> premiums, boolean risk,
                JSONObject detail) throws JSONException {
            var liquid = facts.optJSONObject("cash");
            var cash = facts.optJSONObject("cash_flow");
            var earnings = facts.optJSONObject("eps");
            var sales = facts.optJSONObject("sales");
            var checks = new JSONObject().put("risk", risk);
            detail.put("research_route_checks", checks);
            boolean earningsBasis = filingBasis(earnings, day, split);
            boolean cashBasis = filingBasis(cash, day, split) && number(cash, "shares").signum() > 0;
            boolean salesBasis = filingBasis(sales, day, split) && number(sales, "shares").signum() > 0;
            var cap = cashBasis ? price.multiply(number(cash, "shares")) : BigDecimal.ZERO;
            boolean stableCash = cashBasis && cash.optBoolean("sound_balance")
                    && number(cash, "prior").signum() > 0
                    && number(cash, "value").compareTo(number(cash, "prior").multiply(new BigDecimal("0.80"))) >= 0;
            boolean strongFcf = stableCash && number(cash, "fcf").signum() > 0
                    && number(cash, "value").compareTo(number(cash, "fcf")) >= 0
                    && number(cash, "fcf").multiply(BigDecimal.valueOf(5)).compareTo(cap) >= 0;
            boolean strongCash = filingBasis(liquid, day, split) && liquid.optBoolean("sound_balance")
                    && number(liquid, "shares").signum() > 0
                    && !LocalDate.parse(liquid.optString("end")).isBefore(day.minusDays(150))
                    && stableCash && number(cash, "fcf").signum() > 0
                    && number(liquid, "net_cash_floor").compareTo(price.multiply(number(liquid, "shares"))
                            .multiply(new BigDecimal("1.50"))) >= 0;
            checks.put("regular_fcf", strongFcf).put("verified_net_cash", strongCash)
                    .put("earnings_filing", earningsBasis).put("cash_filing", cashBasis)
                    .put("sales_filing", salesBasis).put("premium_conflict", !premiums.isEmpty())
                    .put("discount_conflict", !discounts.isEmpty());
            String riskText = risk ? "。別途、財務リスクの確認が必要" : "";
            if (premiums.isEmpty() && strongCash)
                return new Decision("verified_net_cash_discount", true, 65, 62, 1,
                        "全負債控除後の現金が時価総額の1.5倍以上、営業CFとFCFが正" + riskText);
            if (premiums.isEmpty() && strongFcf)
                return new Decision("corroborated_fcf_discount", true, 64, 62, 1,
                        "FCF利回り20%以上、前年の営業CFと照合" + riskText);
            if (premiums.isEmpty() && stableCash && earningsBasis && discounts.contains("earnings")
                    && discounts.contains("cash_flow")) {
                var result = minimumEps(earnings, cash, new JSONObject(), price, day, split);
                if (result != null) return new Decision("corroborated_earnings_discount", true, 65, 62, 1,
                        result.evidence() + "、営業CFの割引で裏付け" + riskText);
            }
            if (discounts.isEmpty() && cashBasis && salesBasis
                    && number(cash, "shares").compareTo(number(sales, "shares")) == 0
                    && cash.optString("accession").equals(sales.optString("accession"))
                    && cash.optString("end").equals(sales.optString("end"))
                    && premiums.contains("sales") && premiums.contains("cash_flow")
                    && number(sales, "prior").signum() > 0
                    && number(sales, "value").compareTo(number(sales, "prior").multiply(new BigDecimal("1.10"))) <= 0
                    && number(cash, "prior").signum() > 0 && number(cash, "value").signum() > 0
                    && number(cash, "value").compareTo(number(cash, "prior").multiply(new BigDecimal("1.10"))) <= 0)
                return new Decision("corroborated_sales_cash_premium", false, 64, 0, 0,
                        "売上倍率と営業CF倍率の両方が高く、売上・営業CFの伸びが10%以下" + riskText);
            return null;
        }

        static Decision annualOperatingValue(JSONObject row, JSONObject sales, JSONObject cash,
                BigDecimal price, LocalDate day, LocalDate split, boolean identityVerified,
                boolean noPremium, boolean noDiscount, boolean risk, JSONObject detail) throws JSONException {
            if (!identityVerified || price.signum() <= 0 || !usable(sales, day, split)
                    || !usable(cash, day, split) || sales.optBoolean("preferred") || cash.optBoolean("preferred")
                    || !sales.optString("accession").matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")) return null;
            for (String field : List.of("accession", "start", "end", "prior_start", "prior_end")) {
                if (sales.optString(field).isEmpty() || !sales.optString(field).equals(cash.optString(field))) return null;
            }
            try {
                var start = LocalDate.parse(sales.getString("start"));
                var priorEnd = LocalDate.parse(sales.getString("prior_end"));
                long gap = java.time.temporal.ChronoUnit.DAYS.between(priorEnd, start);
                if (!annualSpan(start, LocalDate.parse(sales.getString("end")))
                        || !annualSpan(LocalDate.parse(sales.getString("prior_start")), priorEnd)
                        || gap < 1 || gap > 14) return null;
            } catch (java.time.DateTimeException invalid) {
                return null;
            }

            var annualShares = number(sales, "shares");
            var cashShares = number(cash, "shares");
            var currentShares = number(row, "shares");
            if (annualShares.signum() <= 0 || cashShares.compareTo(annualShares) != 0) return null;
            if (currentShares.signum() <= 0) currentShares = annualShares;
            else {
                try {
                    var shareDay = LocalDate.parse(row.getString("share_date"));
                    if (shareDay.isBefore(LocalDate.parse(sales.getString("end")))
                            || shareDay.isBefore(day.minusDays(150)) || shareDay.isAfter(day)
                            || split != null && !split.isBefore(shareDay)) return null;
                } catch (java.time.DateTimeException | JSONException invalid) {
                    return null;
                }
            }
            var lowerCap = price.multiply(annualShares.min(currentShares));
            var upperCap = price.multiply(annualShares.max(currentShares));
            var revenue = number(sales, "value");
            var priorRevenue = number(sales, "prior");
            if (revenue.min(priorRevenue).signum() <= 0) return null;
            var profit = number(sales, "profit");
            var priorProfit = number(sales, "prior_profit");
            var operating = number(cash, "value");
            var priorOperating = number(cash, "prior");
            var free = number(cash, "fcf");
            var priorFree = number(cash, "prior_fcf");
            String route;
            String basis;
            boolean cheap;
            boolean persistentBurn = profit.max(priorProfit).max(operating).max(priorOperating)
                    .max(free).max(priorFree).signum() < 0;
            boolean highGrowth = revenue.compareTo(priorRevenue.multiply(new BigDecimal("1.20"))) > 0;
            var growthAdjustedSales = revenue.multiply(revenue).divide(priorRevenue, java.math.MathContext.DECIMAL64);
            boolean premiumAfterGrowth = lowerCap.compareTo(growthAdjustedSales.multiply(BigDecimal.valueOf(5))) >= 0;
            boolean lossMarginWorsened = free.multiply(priorRevenue).compareTo(priorFree.multiply(revenue)) <= 0
                    && profit.multiply(priorRevenue).compareTo(priorProfit.multiply(revenue)) <= 0;
            detail.put("annual_growth_premium_checks", new JSONObject()
                    .put("persistent_burn", persistentBurn).put("high_growth", highGrowth)
                    .put("premium_after_growth", premiumAfterGrowth)
                    .put("loss_and_fcf_margins_not_improving", lossMarginWorsened)
                    .put("discount_conflict", !noDiscount));
            if (noDiscount && persistentBurn && highGrowth && premiumAfterGrowth && lossMarginWorsened) {
                route = "growth_adjusted_annual_premium";
                basis = "2年度の赤字と資金流出、利益・FCF率の改善なし。前年並みの増収を仮定しても売上倍率5倍以上";
                cheap = false;
            } else if (noDiscount && persistentBurn && !highGrowth
                    && lowerCap.compareTo(revenue.max(priorRevenue).multiply(BigDecimal.valueOf(5))) >= 0) {
                route = "annual_sales_premium_with_burn";
                basis = "2年度とも利益・営業CF・FCFが赤字で、売上倍率5倍以上";
                cheap = false;
            } else if (noPremium && sales.optBoolean("sound_balance") && cash.optBoolean("sound_balance")
                    && revenue.compareTo(priorRevenue.multiply(new BigDecimal("0.80"))) >= 0
                    && upperCap.compareTo(revenue.min(priorRevenue).multiply(BigDecimal.valueOf(2))) <= 0
                    && free.compareTo(upperCap.multiply(new BigDecimal("0.08"))) >= 0
                    && operating.compareTo(free) >= 0
                    && (priorFree.signum() > 0 && priorOperating.compareTo(priorFree) >= 0
                        || priorFree.signum() < 0 && priorOperating.signum() < 0)
                    && profit.compareTo(upperCap.multiply(new BigDecimal("0.08"))) >= 0
                    && sales.has("prior_profit") && priorProfit.signum() <= 0) {
                route = "annual_cash_backed_turnaround";
                basis = "黒字転換後の利益・FCF利回り8%以上、売上倍率2倍以下";
                cheap = true;
            } else if (noPremium && sales.optBoolean("sound_balance") && cash.optBoolean("sound_balance")
                    && revenue.compareTo(priorRevenue.multiply(new BigDecimal("0.80"))) >= 0
                    && upperCap.compareTo(revenue.min(priorRevenue).multiply(new BigDecimal("0.50"))) <= 0
                    && profit.min(priorProfit).compareTo(upperCap.multiply(new BigDecimal("0.06"))) >= 0
                    && free.min(priorFree).compareTo(upperCap.multiply(new BigDecimal("0.06"))) >= 0
                    && operating.compareTo(free) >= 0 && priorOperating.compareTo(priorFree) >= 0) {
                route = "annual_sales_and_cash_discount";
                basis = "2年度とも売上倍率0.5倍以下、利益・FCF利回り6%以上";
                cheap = true;
            } else if (noPremium && sales.optBoolean("sound_balance") && cash.optBoolean("sound_balance")
                    && sales.has("profit") && sales.has("prior_profit") && profit.min(priorProfit).signum() <= 0
                    && revenue.compareTo(priorRevenue.multiply(new BigDecimal("0.80"))) >= 0
                    && upperCap.compareTo(revenue.max(priorRevenue).multiply(new BigDecimal("1.50"))) <= 0
                    && upperCap.compareTo(revenue.min(priorRevenue).multiply(BigDecimal.valueOf(2))) <= 0
                    && free.min(priorFree).compareTo(upperCap.multiply(new BigDecimal("0.08"))) >= 0
                    && operating.compareTo(free) >= 0 && priorOperating.compareTo(priorFree) >= 0) {
                route = "annual_cash_profit_divergence";
                basis = "赤字年度を含むが、2年度とも営業CFで裏付けたFCF利回り8%以上・売上倍率2倍以下";
                cheap = true;
            } else {
                return null;
            }

            var evidence = new PromotionGuard.Evidence(
                    cheap ? PromotionGuard.Direction.CHEAP : PromotionGuard.Direction.NONCHEAP,
                    identityVerified, lowerCap.signum() > 0, revenue.min(priorRevenue).signum() > 0
                            && operating.signum() != 0 && free.signum() != 0,
                    cheap ? noPremium : noDiscount, risk, true);
            var outcome = PromotionGuard.decide(false, evidence);
            if (outcome != PromotionGuard.Decision.FORMAL_CHEAP && outcome != PromotionGuard.Decision.FORMAL_NONCHEAP)
                return null;
            detail.put("annual_operating_value", new JSONObject().put("route", route).put("risk", risk)
                    .put("accession", sales.getString("accession")));
            return new Decision(route, cheap, 65, cheap ? 62 : 0, cheap ? 1 : 0,
                    basis + (risk ? "。別途、財務リスクの確認が必要" : ""));
        }

        private static Decision sustainedCashYield(JSONObject row, JSONObject cash, JSONObject balance,
                BigDecimal price,
                LocalDate day, LocalDate split, boolean identityVerified, boolean noConflict,
                boolean risk, JSONObject detail) throws JSONException {
            var shares = number(cash, "shares");
            var rowShares = number(row, "shares");
            var fcf = number(cash, "fcf");
            var previousFcf = number(cash, "prior_fcf");
            var cap = price.multiply(shares);
            var lower = fcf.min(previousFcf);
            boolean priceBasisVerified = cap.signum() > 0 && usable(cash, day, split)
                    && (rowShares.signum() <= 0 || shares.compareTo(rowShares) == 0);
            boolean annualPeriods;
            try {
                var start = LocalDate.parse(cash.getString("start"));
                var end = LocalDate.parse(cash.getString("end"));
                var priorStart = LocalDate.parse(cash.getString("prior_start"));
                var priorEnd = LocalDate.parse(cash.getString("prior_end"));
                long gap = java.time.temporal.ChronoUnit.DAYS.between(priorEnd, start);
                annualPeriods = annualSpan(start, end) && annualSpan(priorStart, priorEnd) && gap >= 1 && gap <= 14;
            } catch (java.time.DateTimeException | JSONException invalid) {
                annualPeriods = false;
            }
            boolean verified = annualPeriods && cash.optString("accession").matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")
                    && lower.signum() > 0 && number(cash, "value").compareTo(fcf) >= 0
                    && number(cash, "prior").compareTo(previousFcf) >= 0;
            // A cash-adjusted liability floor is conservative: it includes all
            // verified liabilities, not merely interest-bearing debt.
            var liabilityFloor = balance != null && usable(balance, day, split)
                    ? number(balance, "net_cash_floor").negate().max(BigDecimal.ZERO) : BigDecimal.ZERO;
            var direction = cap.signum() > 0 && lower.multiply(BigDecimal.valueOf(5)).compareTo(cap) >= 0
                    && lower.multiply(BigDecimal.TEN).compareTo(cap.add(liabilityFloor)) >= 0
                    ? PromotionGuard.Direction.CHEAP : PromotionGuard.Direction.UNKNOWN;
            var gate = new PromotionGuard.Evidence(direction, identityVerified, priceBasisVerified,
                    verified, noConflict, risk, true);
            if (PromotionGuard.decide(false, gate) != PromotionGuard.Decision.FORMAL_CHEAP) return null;
            var yield = lower.multiply(BigDecimal.valueOf(100)).divide(cap, 1, java.math.RoundingMode.HALF_UP);
            detail.put("sustained_cash_yield", new JSONObject().put("risk", risk).put("yield_pct", yield));
            return new Decision("sustained_cash_yield", true, 65, 62, 1,
                    "2年度の低い方のFCF利回り " + yield + "%（営業CFで裏付け）"
                            + (risk ? "。別途、財務リスクの確認が必要" : ""));
        }

        private static boolean annualSpan(LocalDate start, LocalDate end) {
            long days = java.time.temporal.ChronoUnit.DAYS.between(start, end);
            return days >= 350 && days <= 380;
        }

        static Decision cashAfterOperatingReserve(JSONObject liquid, JSONObject book, JSONObject operating,
                BigDecimal price, LocalDate day, LocalDate split, JSONObject detail) throws JSONException {
            if (liquid == null || operating == null || price.signum() <= 0
                    || !usable(liquid, day, split) || !usable(operating, day, null)
                    || !liquid.optBoolean("sound_balance") || liquid.optBoolean("preferred")
                    || operating.optBoolean("preferred") || !operating.has("value") || !operating.has("prior")
                    || LocalDate.parse(liquid.getString("end")).isBefore(day.minusDays(150))) return null;
            var floor = number(liquid, "net_cash_floor");
            var shares = number(liquid, "shares");
            if (floor.signum() <= 0 || shares.signum() <= 0) return null;
            if (book != null && usable(book, day, split)
                    && liquid.optString("accession").equals(book.optString("accession"))
                    && liquid.optString("end").equals(book.optString("end"))
                    && (number(book, "value").compareTo(floor) < 0
                        || book.has("shares") && shares.compareTo(number(book, "shares")) != 0)) return null;
            // Cash-flow totals remain comparable across a split. Only today's
            // market cap uses shares, which must be from a post-split filing.
            var reserve = BigDecimal.ZERO.max(number(operating, "value").negate())
                    .max(number(operating, "prior").negate())
                    .max(number(operating, "fcf").negate()).max(number(operating, "prior_fcf").negate());
            var adjusted = floor.subtract(reserve);
            var cap = price.multiply(shares);
            detail.put("cash_reserve_evidence", new JSONObject().put("net_cash_floor", floor)
                    .put("operating_reserve", reserve).put("after_reserve", adjusted).put("market_cap", cap)
                    .put("valuation_basis", "cash_after_all_liabilities").put("cash_period", liquid.getString("end"))
                    .put("has_reported_fcf", operating.has("fcf")));
            if (adjusted.compareTo(cap.multiply(new BigDecimal("1.20"))) < 0) return null;
            var ratio = adjusted.divide(cap, 2, java.math.RoundingMode.HALF_UP);
            return new Decision("cash_after_operating_reserve", true, 65, 62, 1,
                    "全負債と過去の資金流出に備えた額を差し引いた現金が時価総額の " + ratio + "倍"
                    + (reserve.signum() > 0 ? "。注意：資金流出の実績あり" : ""));
        }

        static boolean persistentCashBurnShareBasis(JSONObject sales, JSONObject cash) {
            var shares = number(sales, "shares");
            return shares.signum() > 0 && (!cash.has("shares")
                    || shares.compareTo(number(cash, "shares")) == 0);
        }

        private static Decision persistentCashBurnPremium(JSONObject cash, JSONObject sales, BigDecimal price,
                LocalDate day, LocalDate split, JSONObject detail) throws JSONException {
            if (cash == null || sales == null || !usable(cash, day, split) || !usable(sales, day, split)
                    || cash.optBoolean("preferred") || sales.optBoolean("preferred")) return null;
            boolean samePeriods = !cash.optString("accession").isEmpty();
            for (String field : List.of("accession", "start", "end", "prior_start", "prior_end")) {
                samePeriods &= !cash.optString(field).isEmpty()
                        && cash.optString(field).equals(sales.optString(field));
            }
            var shares = number(sales, "shares");
            // The cash-flow inputs are issuer-level signs. Only sales needs a
            // share basis for PSR. Explicitly conflicting shares still invalidate the join.
            boolean shareBasis = persistentCashBurnShareBasis(sales, cash);
            var revenue = number(sales, "value");
            var priorRevenue = number(sales, "prior");
            boolean salesDeclined = revenue.signum() > 0 && revenue.compareTo(priorRevenue) < 0;
            boolean recurringLoss = number(sales, "profit").signum() < 0 && number(sales, "prior_profit").signum() < 0;
            boolean recurringBurn = number(cash, "value").signum() < 0 && number(cash, "prior").signum() < 0;
            var cap = price.multiply(shares);
            boolean premium = revenue.signum() > 0 && cap.compareTo(revenue.multiply(BigDecimal.valueOf(5))) >= 0;
            detail.put("cash_burn_premium_checks", new JSONObject().put("same_periods", samePeriods)
                    .put("shares", shareBasis).put("sales_declined", salesDeclined).put("recurring_loss", recurringLoss)
                    .put("recurring_cash_burn", recurringBurn).put("sales_premium", premium));
            if (!samePeriods || !shareBasis || !recurringLoss || !recurringBurn || !premium) return null;
            boolean deteriorating = priorRevenue.signum() > 0
                    && revenue.compareTo(priorRevenue.multiply(new BigDecimal("1.10"))) <= 0
                    && number(sales, "profit").compareTo(number(sales, "prior_profit")) <= 0
                    && number(cash, "value").compareTo(number(cash, "prior")) <= 0
                    && cap.compareTo(revenue.multiply(BigDecimal.valueOf(15))) >= 0;
            if (!salesDeclined && !deteriorating) return null;
            var psr = cap.divide(revenue, 2, java.math.RoundingMode.HALF_UP);
            return new Decision(salesDeclined ? "persistent_cash_burn_sales_premium" : "worsening_cash_burn_premium",
                    false, 66, 0, 0, "2期連続で赤字・営業CF赤字、"
                            + (salesDeclined ? "減収" : "増収10%以下・損失と資金流出が改善せず")
                            + "、売上倍率 " + psr + "倍");
        }

        private static Decision repeatableCashDiscount(JSONObject cash, JSONObject balance, JSONObject sales,
                BigDecimal price, LocalDate day, LocalDate split, boolean bookPremium) {
            if (price.signum() <= 0 || cash == null || balance == null || sales == null || !usable(cash, day, split)
                    || !usable(balance, day, split) || !usable(sales, day, split)
                    || !balance.optBoolean("sound_balance") || !balance.has("net_cash_floor")
                    || cash.optBoolean("preferred") || balance.optBoolean("preferred") || sales.optBoolean("preferred")
                    || number(sales, "profit").signum() <= 0 || number(sales, "prior_profit").signum() <= 0
                    || cash.optString("accession").isEmpty()
                    || !cash.optString("accession").equals(sales.optString("accession"))
                    || !cash.optString("end").equals(sales.optString("end"))) return null;
            var cashShares = number(cash, "shares");
            var balanceShares = number(balance, "shares");
            if (cashShares.signum() <= 0 || balanceShares.signum() <= 0
                    || balanceShares.compareTo(cashShares.multiply(new BigDecimal("1.10"))) > 0) return null;
            var cap = price.multiply(cashShares.max(balanceShares));
            var sustainableFcf = number(cash, "fcf").min(number(cash, "prior_fcf"));
            if (sustainableFcf.signum() <= 0 || sustainableFcf.multiply(BigDecimal.TEN).compareTo(cap) < 0
                    || number(balance, "net_cash_floor").negate()
                            .compareTo(sustainableFcf.multiply(BigDecimal.valueOf(3))) > 0) return null;
            var yield = sustainableFcf.multiply(BigDecimal.valueOf(100))
                    .divide(cap, 1, java.math.RoundingMode.HALF_UP);
            return new Decision("repeatable_cash_discount", true, 65, 63, 1,
                    "2期の低い方のFCF利回り " + yield + "%、2期黒字、負債・希薄化を照合"
                            + (bookPremium ? "。PBRは高水準" : ""));
        }

        private static Decision growthEps(JSONObject eps, JSONObject cash, BigDecimal price,
                LocalDate day, LocalDate split) {
            if (eps == null || cash == null || !usable(eps, day, split) || !usable(cash, day, split)
                    || !eps.optString("end").equals(cash.optString("end"))
                    || number(cash, "prior").signum() <= 0
                    || number(cash, "value").compareTo(number(cash, "prior")) < 0
                    || cash.has("fcf") && number(cash, "fcf").signum() <= 0) return null;
            var earnings = eps.optJSONArray("series");
            if (earnings == null || earnings.length() < 3) return null;
            var latest = decimal(earnings.optString(0));
            var prior = decimal(earnings.optString(1));
            var older = decimal(earnings.optString(2));
            if (older.signum() <= 0 || prior.compareTo(older) < 0
                    || latest.compareTo(prior.multiply(new BigDecimal("1.20"))) < 0
                    || price.compareTo(prior.multiply(BigDecimal.valueOf(10))) > 0
                    || price.compareTo(latest.multiply(BigDecimal.valueOf(8))) > 0) return null;
            return new Decision("growing_eps_and_cash", true, 68, 63, 1,
                    "3期のEPS増益、前期EPS基準PER10倍以下、営業CF維持");
        }

        private static Decision minimumEps(JSONObject eps, JSONObject cash, JSONObject metrics,
                BigDecimal price, LocalDate day, LocalDate split) throws JSONException {
            if (eps == null || !usable(eps, day, split)) return null;
            var series = eps.optJSONArray("series");
            if (series == null || series.length() < 2) return null;
            var latest = decimal(series.optString(0));
            var low = latest;
            for (int index = 1; index < series.length(); index++) {
                var prior = decimal(series.optString(index));
                if (prior.signum() <= 0 || latest.compareTo(prior.multiply(new BigDecimal("0.8"))) < 0)
                    return null;
                low = low.min(prior);
            }
            if (low.signum() <= 0 || price.compareTo(low.multiply(BigDecimal.valueOf(6))) > 0) return null;
            if (cash != null && usable(cash, day, split) && number(cash, "value").signum() <= 0) return null;
            boolean stableCash = cash != null && usable(cash, day, split)
                    && number(cash, "prior").signum() > 0
                    && number(cash, "value").compareTo(number(cash, "prior").multiply(new BigDecimal("0.8"))) >= 0;
            boolean very = series.length() >= 3 && stableCash && below(metrics, "free_cash_flow", 6.5)
                    && price.compareTo(low.multiply(BigDecimal.valueOf(4))) <= 0;
            boolean superCheap = very && cash.optBoolean("sound_balance")
                    && below(metrics, "free_cash_flow", 4)
                    && price.compareTo(low.multiply(BigDecimal.valueOf(3))) <= 0;
            var multiple = price.divide(low, 2, java.math.RoundingMode.HALF_UP);
            return new Decision("stable_reported_eps", true, superCheap ? 84 : very ? 76 : 66,
                    superCheap ? 89 : very ? 78 : 62, superCheap ? 3 : very ? 2 : 1,
                    "複数年の最低EPS基準PER " + multiple.toPlainString() + "倍"
                            + (very ? " · 営業CF継続とFCF利回りで裏付け" : ""));
        }

        private static boolean belowGrowthRisk(JSONObject cash) {
            if (cash == null || number(cash, "prior").signum() <= 0) return false;
            return number(cash, "value").compareTo(number(cash, "prior").multiply(new BigDecimal("1.20"))) <= 0;
        }

        private static Decision operatingDivergence(JSONObject cash, JSONObject sales, LocalDate day,
                LocalDate split, double priceRatio, boolean loss) {
            if (!(priceRatio > 0.0 && priceRatio <= 0.80) || cash == null || sales == null
                    || split != null && !split.isBefore(day.minusYears(1))
                    || !usable(cash, day, split) || !usable(sales, day, split)
                    || cash.optString("accession").isEmpty()
                    || !cash.optString("accession").equals(sales.optString("accession"))
                    || !cash.optString("end").equals(sales.optString("end"))
                    || cash.optString("prior_end").isEmpty()
                    || !cash.optString("prior_end").equals(sales.optString("prior_end"))) return null;
            var priorCash = number(cash, "prior");
            var priorSales = number(sales, "prior");
            var currentCash = number(cash, "value");
            var currentSales = number(sales, "value");
            if (priorCash.signum() <= 0 || priorSales.signum() <= 0
                    || currentSales.compareTo(priorSales) < 0) return null;
            double cashGrowth = currentCash.divide(priorCash, java.math.MathContext.DECIMAL64).doubleValue();
            double salesGrowth = currentSales.divide(priorSales, java.math.MathContext.DECIMAL64).doubleValue();
            double margin = currentCash.divide(currentSales, java.math.MathContext.DECIMAL64).doubleValue();
            if (!Double.isFinite(cashGrowth) || !Double.isFinite(salesGrowth) || !Double.isFinite(margin)
                    || cashGrowth < 1.20 || cashGrowth <= salesGrowth || margin < 0.08
                    || cash.has("fcf") && number(cash, "fcf").signum() < 0
                    || loss && (!cash.has("fcf") || number(cash, "fcf").signum() <= 0)) return null;
            String evidence = String.format(java.util.Locale.ROOT, "1年株価 %+.0f%% · 年間営業CF %+.0f%% · 売上 %+.0f%%",
                    (priceRatio - 1) * 100, (cashGrowth - 1) * 100, (salesGrowth - 1) * 100);
            return new Decision("share_independent_operating_divergence", true, 63, 62, 1, evidence);
        }

        private static Decision pairedOperatingDecision(JSONObject cash, JSONObject sales, BigDecimal price,
                LocalDate day, LocalDate split, boolean verifiedHistory, boolean noPremium, boolean noDiscount) {
            if (cash == null || sales == null || !usable(cash, day, split) || !usable(sales, day, split)
                    || !cash.optBoolean("sound_balance") || cash.optString("accession").isEmpty()
                    || !cash.optString("accession").equals(sales.optString("accession"))
                    || !cash.optString("end").equals(sales.optString("end"))
                    || !cash.optString("filed").equals(sales.optString("filed"))) return null;
            for (String key : List.of("start", "prior_start", "prior_end")) {
                if (cash.optString(key).isEmpty() || !cash.optString(key).equals(sales.optString(key))) return null;
            }
            var shares = number(cash, "shares");
            if (shares.signum() <= 0 || shares.compareTo(number(sales, "shares")) != 0) return null;
            var cap = price.multiply(shares);
            var revenue = number(sales, "value");
            var earlierRevenue = number(sales, "prior");
            var flow = number(cash, "value");
            var earlierFlow = number(cash, "prior");
            var fcf = number(cash, "fcf");
            if (cap.signum() <= 0 || earlierRevenue.signum() <= 0 || earlierFlow.signum() <= 0
                    || revenue.signum() <= 0 || flow.signum() <= 0 || fcf.signum() <= 0) return null;
            boolean stableBusiness = revenue.compareTo(earlierRevenue) >= 0 && flow.compareTo(earlierFlow) >= 0;
            if (noPremium && stableBusiness && cap.compareTo(revenue) <= 0
                    && flow.multiply(BigDecimal.TEN).compareTo(cap) >= 0
                    && fcf.multiply(BigDecimal.TEN).compareTo(cap) >= 0) {
                return new Decision("paired_operating_discount", true, 64);
            }
            if (noPremium && verifiedHistory && revenue.compareTo(earlierRevenue) >= 0
                    && flow.compareTo(earlierFlow.multiply(new BigDecimal("0.90"))) >= 0
                    && cap.multiply(BigDecimal.valueOf(2)).compareTo(revenue) <= 0
                    && flow.multiply(BigDecimal.valueOf(6)).compareTo(cap) >= 0
                    && fcf.multiply(BigDecimal.valueOf(16)).compareTo(cap) >= 0) {
                return new Decision("paired_operating_history", true, 66);
            }
            boolean subdued = revenue.compareTo(earlierRevenue.multiply(new BigDecimal("1.10"))) <= 0
                    && flow.compareTo(earlierFlow.multiply(new BigDecimal("1.10"))) <= 0;
            if (noDiscount && subdued && cap.compareTo(revenue.multiply(BigDecimal.valueOf(3))) >= 0
                    && cap.compareTo(flow.multiply(BigDecimal.valueOf(25))) >= 0
                    && cap.compareTo(fcf.multiply(BigDecimal.valueOf(25))) >= 0) {
                return new Decision("paired_operating_premium", false, 64);
            }
            return null;
        }

        static String recoveryRoute(JSONObject eps, JSONObject sales, JSONObject cash, BigDecimal price,
                                    LocalDate day, LocalDate split) {
            if (!cash.optBoolean("sound_balance") || !sales.has("profit") || !cash.has("prior_fcf")
                    || !cash.has("prior")) return null;
            var currentLoss = number(sales, "profit");
            var priorProfit = number(sales, "prior_profit");
            var revenue = number(sales, "value");
            var priorRevenue = number(sales, "prior");
            var fcf = number(cash, "fcf");
            var priorFcf = number(cash, "prior_fcf");
            var cap = price.multiply(number(cash, "shares"));
            if (cap.signum() <= 0 || currentLoss.signum() >= 0 || revenue.signum() <= 0
                    || priorRevenue.signum() <= 0 || revenue.compareTo(priorRevenue) < 0
                    || fcf.signum() <= 0 || fcf.compareTo(priorFcf) <= 0
                    || number(cash, "value").compareTo(number(cash, "prior")) <= 0) return null;
            if (priorProfit.signum() < 0 && priorFcf.signum() > 0
                    && currentLoss.compareTo(priorProfit.multiply(new BigDecimal("0.70"))) >= 0
                    && currentLoss.multiply(priorRevenue).compareTo(priorProfit.multiply(revenue)) > 0
                    && fcf.multiply(BigDecimal.valueOf(8)).compareTo(cap) >= 0) return "narrowing_loss_fcf";
            var series = eps == null ? null : eps.optJSONArray("series");
            if (series == null || series.length() < 3 || !usable(eps, day, split)
                    || !eps.optString("accession").equals(sales.optString("accession"))
                    || !eps.optString("end").equals(sales.optString("end")) || priorProfit.signum() <= 0
                    || !cash.has("prior_fcf") || priorFcf.signum() <= 0
                    || fcf.multiply(BigDecimal.valueOf(10)).compareTo(cap) < 0) return null;
            var values = new ArrayList<BigDecimal>();
            for (int i = 0; i < series.length(); i++) values.add(decimal(series.optString(i)));
            values.sort(BigDecimal::compareTo);
            var median = values.get(values.size() / 2);
            return median.signum() > 0 && median.multiply(BigDecimal.valueOf(6)).compareTo(price) >= 0
                    ? "normalized_earnings_recovery" : null;
        }

        private static boolean supportsOperatingAssetDiscount(JSONObject book, JSONObject cash,
                JSONObject metrics) throws JSONException {
            return book != null && cash != null
                    && book.optBoolean("sound_balance") && cash.optBoolean("sound_balance")
                    && !book.optBoolean("preferred") && !cash.optBoolean("preferred")
                    && number(book, "shares").signum() > 0
                    && number(book, "shares").compareTo(number(cash, "shares")) == 0
                    && number(cash, "prior").signum() > 0
                    && number(cash, "value").compareTo(number(cash, "prior")) >= 0
                    && (!cash.has("fcf") || number(cash, "fcf").signum() > 0)
                    && below(metrics, "book_value", 0.35) && below(metrics, "operating_cash_flow", 6);
        }

        static boolean lossCashDiscount(JSONObject metrics) throws JSONException {
            return below(metrics, "operating_cash_flow", 8.33)
                    && below(metrics, "free_cash_flow", 12.5)
                    && (below(metrics, "book_value", .85) || below(metrics, "price_sales", .85));
        }

        private static boolean below(JSONObject metrics, String route, double limit) throws JSONException {
            var metric = metrics.optJSONObject(route);
            if (metric == null) return false;
            double multiple = metric.getDouble("multiple");
            return multiple > 0 && multiple <= limit;
        }

        private static boolean above(JSONObject metrics, String route, double limit) throws JSONException {
            var metric = metrics.optJSONObject(route);
            return metric != null && metric.getDouble("multiple") >= limit;
        }

        private int valuationRange(JSONObject out, JSONObject sales, BigDecimal price, String sic, int cik) throws JSONException {
            double revenue = number(sales, "value").doubleValue();
            double cap = price.multiply(number(sales, "shares")).doubleValue();
            if (!(revenue > 0 && cap > 0 && Double.isFinite(cap))) return 0;
            var margins = peers(sic, "annual_margin", cik);
            var earnings = peers(sic, "annual_per", cik);
            boolean broad = Math.min(margins.size(), earnings.size()) < 5;
            if (broad) {
                margins = peers(sic.substring(0, 2), "annual_margin", cik);
                earnings = peers(sic.substring(0, 2), "annual_per", cik);
            }
            int count = Math.min(margins.size(), earnings.size());
            if (count < (broad ? 20 : 5)) return 0;
            double per = quantile(earnings, 0.5), requiredMargin = cap / per / revenue;
            double low = revenue * quantile(margins, .25) * quantile(earnings, .25);
            double middle = revenue * quantile(margins, .50) * per;
            double high = revenue * quantile(margins, .75) * quantile(earnings, .75);
            if (!Double.isFinite(high) || !Double.isFinite(requiredMargin)) return 0;
            out.put("peer_value_range_usd", new JSONObject().put("low", low).put("middle", middle).put("high", high)
                    .put("market_cap", cap).put("peers", count).put("required_profit_usd", cap / per)
                    .put("required_margin", requiredMargin));
            if (!sales.has("profit") || sales.optBoolean("preferred") || high > low * 6) return 0;
            double ownMargin = number(sales, "profit").doubleValue() / revenue;
            if (cap < low * .7 && ownMargin >= requiredMargin * 1.25) return 1;
            if (cap > high * 1.5 && ownMargin < requiredMargin * .7) return -1;
            return 0;
        }

        private static double quantile(List<Double> sorted, double fraction) {
            return sorted.get((int) Math.round((sorted.size() - 1) * fraction));
        }

        private static double percentile(List<Double> sorted, double multiple) {
            int lower = 0, equal = 0;
            for (double value : sorted) {
                if (value < multiple) lower++;
                else if (value == multiple) equal++;
                else break;
            }
            return (lower + equal * .5) / sorted.size();
        }
    }

    static final class Audit {
        private final Map<String, Integer> available = new TreeMap<>(), selected = new TreeMap<>(),
                provisional = new TreeMap<>(), overlap = new TreeMap<>();
        private final Map<String, Map<String, String>> provisionalSample = new TreeMap<>();
        private final Map<String, Integer> formalCheap = new TreeMap<>(), formalNonMatch = new TreeMap<>();
        private final JSONObject details = new JSONObject();
        private final java.util.Set<String> evaluated = new HashSet<>();
        private final Map<String, Integer> trials = new TreeMap<>();
        private int provisionalSymbols, conflicts, valueRanges;

        void trials(List<Result> results) {
            for (var result : results) {
                double multiple = decimal(result.multiple()).doubleValue();
                int[] cutoffs = switch (result.route()) {
                    case "reported_eps", "normalized_eps" -> new int[]{6, 8, 10};
                    case "book_value" -> new int[]{40, 50, 70};
                    case "operating_cash_flow" -> new int[]{8, 12, 15};
                    case "free_cash_flow" -> new int[]{8, 10, 15};
                    default -> new int[0];
                };
                for (int cutoff : cutoffs) {
                    boolean fits = switch (result.route()) {
                        case "book_value" -> multiple <= cutoff / 100.0;
                        case "free_cash_flow", "operating_cash_flow" -> multiple <= 100.0 / cutoff;
                        default -> multiple <= cutoff;
                    };
                    if (fits) trials.merge(result.route() + "_" + cutoff, 1, Integer::sum);
                }
            }
        }

        java.util.Set<String> evaluated() { return evaluated; }

        ValueAlertMeter.Score record(String symbol, Assessment assessment, boolean detailed) throws JSONException {
            var results = assessment.direct();
            if (!assessment.assessed()) return null;
            evaluated.add(symbol);
            if (detailed) trials(results);
            var detail = assessment.detail();
            if (detail.has("peer_value_range_usd")) valueRanges++;
            if (detailed) details.put(symbol, detail);
            boolean cheap = false, nonMatch = false;
            String chosen = null;
            var names = new ArrayList<String>();
            for (var result : results) {
                available.merge(result.route(), 1, Integer::sum);
                names.add(result.route());
                if (result.signal() == Signal.CHEAP) cheap = true;
                if (result.signal() == Signal.NON_MATCH) nonMatch = true;
                if (chosen == null && result.signal() != Signal.ESTIMATE) chosen = result.route();
            }
            var decision = assessment.decision();
            int confidence = chosen == null ? 45 : 72;
            if (decision != null) {
                if (chosen == null || decision.cheap() && cheap && decision.ceiling() > 1) {
                    chosen = decision.route();
                    confidence = decision.confidence();
                }
                cheap |= decision.cheap();
                nonMatch |= !decision.cheap();
            }
            if (names.size() > 1) overlap.merge(String.join("+", names), 1, Integer::sum);
            boolean usesDecision = decision != null && chosen != null && chosen.equals(decision.route());
            if (chosen == null || cheap && nonMatch) {
                detail.put("status", "provisional").put("confidence", 45)
                        .put("hold_reason", cheap && nonMatch ? "conflicting_evidence" : "insufficient_support");
                if (cheap && nonMatch) conflicts++;
                provisionalSymbols++;
                for (var name : names) provisional.merge(name, 1, Integer::sum);
                if (provisionalSample.size() < 24) {
                    var multiples = new TreeMap<String, String>();
                    for (var result : results) multiples.put(result.route(), result.multiple());
                    provisionalSample.put(symbol, multiples);
                }
                return null;
            }
            int points = usesDecision ? decision.points() : cheap ? 64 : 0;
            detail.put("status", cheap ? "cheap" : "non_match").put("selected_route", chosen)
                    .put("confidence", confidence).put("value_score", points);
            selected.merge(chosen, 1, Integer::sum);
            (cheap ? formalCheap : formalNonMatch).merge(chosen, 1, Integer::sum);
            return usesDecision ? new ValueAlertMeter.Score(points, decision.ceiling(), 2, decision.evidence())
                    : new ValueAlertMeter.Score(points, cheap ? 1 : 0, 2);
        }

        JSONObject summary() throws JSONException {
            return new JSONObject().put("available", new JSONObject(available)).put("formal_added", new JSONObject(selected))
                    .put("provisional", new JSONObject(provisional)).put("provisional_symbols", provisionalSymbols)
                    .put("formal_cheap", new JSONObject(formalCheap)).put("formal_non_match", new JSONObject(formalNonMatch))
                    .put("provisional_sample_multiples", new JSONObject(provisionalSample))
                    .put("conflicts", conflicts).put("overlap", new JSONObject(overlap)).put("peer_value_ranges", valueRanges)
                    .put("threshold_candidates", new JSONObject(trials)).put("by_symbol", details);
        }
    }
}
