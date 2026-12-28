package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Read-only checks of delayed daily aggregates. Results are never inputs to valuation. */
final class UsDailyProviderAudit {
    private static final String ENDPOINT = "https://data.alpaca.markets/v2/stocks/bars";
    static final List<String> SYMBOLS = List.of("AAPL", "BRK.B", "CMCT", "IWV", "NVDA");
    static final String FILE = "us-daily-provider-audit.json";

    record DayBars(Map<String, BigDecimal> prices, String nextPage) {}

    static String sipUrl(LocalDate day, String page) {
        var start = day.atStartOfDay(UsDailyCloses.NEW_YORK).toInstant();
        var end = day.plusDays(1).atStartOfDay(UsDailyCloses.NEW_YORK).toInstant().minusSeconds(1);
        String address = ENDPOINT + "?feed=sip&timeframe=1Day&adjustment=raw&limit=100"
                + "&symbols=" + encode(String.join(",", SYMBOLS)) + "&start=" + encode(start.toString())
                + "&end=" + encode(end.toString());
        return page.isEmpty() ? address : address + "&page_token=" + encode(page);
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static DayBars parseSip(JSONObject payload, LocalDate day) throws JSONException {
        var bars = payload.getJSONObject("bars");
        if (payload.has("feed") && !"sip".equals(payload.optString("feed"))
                || payload.has("adjustment") && !"raw".equals(payload.optString("adjustment")))
            throw new JSONException("Unexpected daily feed or adjustment");
        var prices = new TreeMap<String, BigDecimal>();
        for (var keys = bars.keys(); keys.hasNext();) {
            String code = keys.next();
            if (!SYMBOLS.contains(code)) throw new JSONException("Unexpected daily symbol");
            var samples = bars.getJSONArray(code);
            if (samples.length() != 1) throw new JSONException("Empty or duplicate daily bar");
            var bar = samples.getJSONObject(0);
            if (!day.equals(Instant.parse(bar.getString("t")).atZone(UsDailyCloses.NEW_YORK).toLocalDate()))
                throw new JSONException("Daily bar date mismatch");
            var value = bar.opt("c");
            if (!(value instanceof Number) || !Double.isFinite(((Number) value).doubleValue())
                    || ((Number) value).doubleValue() <= 0) throw new JSONException("Invalid daily close");
            prices.put(code, new BigDecimal(value.toString()));
        }
        String page = payload.isNull("next_page_token") ? "" : payload.getString("next_page_token");
        if (page.length() > 2048) throw new JSONException("Invalid daily page token");
        return new DayBars(Map.copyOf(prices), page);
    }

    static List<LocalDate> sessions(Instant now) {
        var latest = UsDailyCloses.mostRecentEligibleDay(now.minusSeconds(15 * 60));
        var days = new java.util.TreeSet<LocalDate>();
        for (int offset = 22; offset <= 28; offset++) {
            var day = LocalDate.of(2026, 12, offset);
            if (!day.isAfter(latest) && UsDailyCloses.tradingDay(day)) days.add(day);
        }
        days.add(latest);
        return List.copyOf(days);
    }

    static JSONObject summarize(LocalDate day, Map<String, BigDecimal> prices, Map<String, BigDecimal> reference,
                                String source, int requests, long elapsedMillis) throws JSONException {
        int comparable = 0, differences = 0;
        for (var entry : prices.entrySet()) {
            var prior = reference.get(entry.getKey());
            if (prior != null) {
                comparable++;
                if (prior.compareTo(entry.getValue()) != 0) differences++;
            }
        }
        return new JSONObject().put("day", day.toString()).put("status", prices.isEmpty() ? "no_bars" : "parsed")
                .put("requested", SYMBOLS.size()).put("received", prices.size()).put("missing", SYMBOLS.size() - prices.size())
                .put("compared", comparable).put("price_differences", differences).put("reference_source", source)
                .put("requests", requests).put("elapsed_ms", elapsedMillis);
    }

    static JSONObject report(JSONArray sessions) throws JSONException {
        return new JSONObject().put("mode", "diagnostic_only").put("feed", "sip").put("adjustment", "raw")
                .put("price_definition", "daily_aggregate_not_verified_official_close").put("sessions", sessions);
    }
}
