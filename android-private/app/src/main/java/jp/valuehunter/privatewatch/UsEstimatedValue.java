package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class UsEstimatedValue {
    static final String NOTIFY = "us_estimated_value_notifications";
    static final String LIMIT = "us_estimated_value_daily_limit";
    static final String SNAPSHOT = "us-estimated-value.json";
    private static final BigDecimal BUDGET = BigDecimal.valueOf(100_000);

    static JSONObject candidate(String symbol, BigDecimal close, BigDecimal fx, LocalDate day,
                                JSONObject assessment, MarketActivityAssessment.Assessment market,
                                MarketActivityAssessment.Activity activity, boolean adverse) throws JSONException {
        var risk = assessment.optJSONObject("risk");
        if (adverse || risk != null && (risk.optBoolean("financial_hold")
                || risk.optBoolean("shrinking_cash") || risk.optBoolean("disclosure"))) return null;
        boolean loss = risk != null && risk.optBoolean("recent_loss");
        var metrics = assessment.optJSONObject("metrics");
        var reasons = new JSONArray();
        boolean financial = false;
        if (metrics != null) {
            for (var keys = metrics.keys(); keys.hasNext();) {
                if ("high".equals(metrics.getJSONObject(keys.next()).optString("direction"))) return null;
            }
            for (String key : List.of("free_cash_flow", "operating_cash_flow", "net_cash_floor", "reported_eps",
                    "normalized_eps", "book_value", "price_sales")) {
                var metric = metrics.optJSONObject(key);
                if (metric == null || !"cheap".equals(metric.optString("direction"))) continue;
                double multiple = metric.optDouble("multiple", Double.NaN);
                if (!Double.isFinite(multiple) || multiple <= 0) continue;
                if (loss && List.of("reported_eps", "normalized_eps").contains(key)) continue;
                financial = true;
                reasons.put(label(key) + " " + multiple + "倍");
            }
        }
        var range = assessment.optJSONObject("peer_value_range_usd");
        boolean discount = range != null && range.optDouble("low", 0) > 0
                && range.optDouble("market_cap", Double.POSITIVE_INFINITY) <= range.optDouble("low") * .7
                && range.optDouble("high", Double.POSITIVE_INFINITY) <= range.optDouble("low") * 6;
        boolean price = market != null && (market.status() == MarketActivityAssessment.Status.EXPLORATION
                || market.status() == MarketActivityAssessment.Status.RELATIVE_VALUE) && market.points() >= 70;
        boolean issuer = activity.qualifying() && activity.originals() > 0;
        if (!financial && !price && !(discount && issuer)) return null;
        if (discount) reasons.put("同業比較による価値下限を下回る");
        if (price) reasons.put("同業比の株価低迷と回復");
        if (issuer) reasons.put("企業活動の原資料を確認");
        int confidence = (financial ? 50 : 34) + (discount ? 9 : 0) + (price && financial ? 10 : 0)
                + (issuer ? 12 : 0) - (loss ? 7 : 0);
        String route = financial ? (price || issuer ? "combined" : "financial")
                : price ? "price" : "peer_activity";
        boolean corroborated = price || issuer || discount;
        String standalone = financial ? standaloneDiscount(metrics, loss) : "";
        boolean alert = financial && (corroborated && confidence >= 59 || !standalone.isEmpty());
        if (!standalone.isEmpty() && (!corroborated || confidence < 59))
            reasons.put("単独指標による参考通知 · " + label(standalone) + " · 追加の裏づけは未確認");
        var yen = close.multiply(fx);
        int quantity = yen.movePointRight(2).compareTo(BUDGET) <= 0 ? 100 : yen.compareTo(BUDGET) <= 0 ? 1 : 0;
        return new JSONObject().put("symbol", symbol).put("trade_date", day.toString()).put("route", route)
                .put("confidence", confidence).put("value_score", financial ? discount ? 72 : 62 : 55)
                .put("risk", loss ? "直近赤字" : "財務リスクの全項目は未確認")
                .put("reasons", reasons).put("close_usd", close.toPlainString())
                .put("yen", yen.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString())
                .put("quantity", quantity).put("purchase_yen",
                        yen.multiply(BigDecimal.valueOf(quantity)).setScale(0, java.math.RoundingMode.CEILING).toPlainString())
                .put("alert", alert && quantity > 0)
                .put("alert_eligibility", quantity == 0 ? "outside_budget" : !financial ? "no_financial_discount"
                        : alert ? "eligible" : !corroborated ? "missing_corroboration" : "low_confidence")
                .put("standalone_basis", standalone);
    }

    private static String standaloneDiscount(JSONObject metrics, boolean loss) {
        if (deepDiscount(metrics, "net_cash_floor", .75)) return "net_cash_floor";
        if (deepDiscount(metrics, "free_cash_flow", loss ? 5 : 6.66)
                && (!loss || deepDiscount(metrics, "operating_cash_flow", 8.33))) return "free_cash_flow";
        if (!loss && deepDiscount(metrics, "book_value", .30)) return "book_value";
        return "";
    }

    private static boolean deepDiscount(JSONObject metrics, String key, double limit) {
        var metric = metrics.optJSONObject(key);
        if (metric == null || !"cheap".equals(metric.optString("direction"))) return false;
        double multiple = metric.optDouble("multiple", Double.NaN);
        return multiple > 0 && multiple <= limit;
    }

    static int dailyLimit(int configured) {
        return switch (configured) {
            case 1, 3, 5 -> configured;
            case -1 -> Integer.MAX_VALUE;
            default -> 0;
        };
    }

    static boolean eligible(JSONObject item, java.util.Set<String> sent, java.util.Set<String> recent) {
        String symbol = item.optString("symbol");
        return item.optBoolean("alert") && symbol.matches("[A-Z0-9.$+^=/_-]{1,24}")
                && !sent.contains(symbol) && !recent.contains(symbol);
    }

    static String detail(JSONObject item) {
        String route = switch (item.optString("route")) {
            case "price" -> "株価分析による推定";
            case "combined" -> "財務と株価・企業活動の複合評価";
            case "peer_activity" -> "同業比較と企業活動";
            default -> "財務指標による推定";
        };
        var reasons = item.optJSONArray("reasons");
        var text = new StringBuilder("参考評価 · ").append(route)
                .append("\n米国取引日 ").append(item.optString("trade_date"))
                .append(" · 評価時刻 ").append(item.optString("evaluated_at_utc"))
                .append("\n終値 USD ").append(item.optString("close_usd"))
                .append(" · 約 ").append(item.optString("yen")).append(" 円／株")
                .append("\n10万円の予算枠: ").append(item.optInt("quantity")).append(" 株")
                .append(" · 約 ").append(item.optString("purchase_yen")).append(" 円")
                .append("\n根拠の信頼度 ").append(item.optInt("confidence"))
                .append("／100 · ").append(item.optString("risk"));
        if (reasons != null) for (int i = 0; i < reasons.length(); i++)
            text.append("\n・").append(reasons.optString(i));
        return text.toString();
    }

    static void sort(List<JSONObject> rows) {
        rows.sort(Comparator.<JSONObject>comparingInt(row -> row.optInt("quantity")).reversed()
                .thenComparing(Comparator.<JSONObject>comparingInt(row -> row.optInt("value_score")).reversed())
                .thenComparing(Comparator.<JSONObject>comparingInt(row -> row.optInt("confidence")).reversed())
                .thenComparing(row -> row.optString("symbol")));
    }

    static String label(String route) {
        return switch (route) {
            case "reported_eps" -> "PER";
            case "normalized_eps" -> "正常化PER";
            case "book_value" -> "PBR";
            case "price_sales" -> "PSR";
            case "operating_cash_flow" -> "時価総額／営業CF";
            case "free_cash_flow" -> "時価総額／FCF";
            case "net_cash_floor" -> "時価総額／純現金下限";
            default -> route;
        };
    }
}
