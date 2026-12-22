package jp.valuehunter.privatewatch;

import android.content.Context;
import org.json.JSONObject;
import java.io.IOException;
import java.net.URL;
import java.time.*;
import java.util.*;
import java.math.BigDecimal;

final class IntradayMarketData {
    static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");
    static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    static final String STOCKDIO = "stockdio";
    static final String ALPACA_ID = "alpaca-id";
    static final String ALPACA_SECRET = "alpaca-secret";
    private static final String JAPAN = "https://api.stockdio.com/data/financial/prices/v1/getlatestpricesmostsymbols?stockExchange=TSE&app-key=";
    private static final String US = "https://data.alpaca.markets/v2/stocks/bars?feed=iex&timeframe=5Min&adjustment=raw&limit=10000";

    static final class HttpFailure extends IOException {
        final int code;
        final long retrySeconds;
        HttpFailure(int code, long retrySeconds) {
            super("Market data HTTP " + code);
            this.code = code;
            this.retrySeconds = retrySeconds;
        }
    }

    record Quote(BigDecimal price, Instant tradedAt) {}
    record JapanQuotes(Map<String,Quote> quotes, int stale, int outsideSession, int invalid, int duplicate) {}

    static JapanQuotes japan(Context context, LocalDate day, Set<String> universe, String key) throws Exception {
        return japan(context, day, universe, key, false);
    }

    static JapanQuotes japan(Context context, LocalDate day, Set<String> universe, String key, boolean afternoon)
            throws Exception {
        return stockdio(request(JAPAN + key, "", ""), day, universe, afternoon);
    }

    static JSONObject bars(List<String> symbols, Instant start, Instant end, String page, String id, String secret)
            throws Exception {
        return request(US + "&symbols=" + encode(String.join(",", symbols)) + "&start=" + encode(start.toString())
                + "&end=" + encode(end.toString()) + (page.isEmpty() ? "" : "&page_token=" + encode(page)), id, secret);
    }

    private static String encode(String value) throws java.io.UnsupportedEncodingException {
        return java.net.URLEncoder.encode(value, "UTF-8");
    }

    interface Transport { JSONObject request(String address, String id, String secret) throws Exception; }

    // Package-local instrumentation seam. The release path always uses HTTPS.
    static volatile Transport testTransport;

    private static JSONObject request(String address, String id, String secret) throws Exception {
        var mock = testTransport;
        if (mock != null) return mock.request(address, id, secret);

        var connection = MarketNetwork.open(new URL(address));
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(12_000);
            connection.setReadTimeout(22_000);
            connection.setRequestProperty("Accept", "application/json");
            if (!id.isEmpty()) {
                connection.setRequestProperty("APCA-API-KEY-ID", id);
                connection.setRequestProperty("APCA-API-SECRET-KEY", secret);
            }
            int status = MarketNetwork.response(connection);
            if (status != 200) {
                long delay = 60;
                String header = connection.getHeaderField("Retry-After");
                if (header != null) {
                    try { delay = Long.parseLong(header); }
                    catch (NumberFormatException invalid) {
                        try {
                            delay = Duration.between(Instant.now(), ZonedDateTime.parse(header,
                                    java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).getSeconds();
                        } catch (DateTimeException ignored) {}
                    }
                }
                throw new HttpFailure(status, Math.max(60, Math.min(86400, delay)));
            }
            try (var in = MarketNetwork.input(connection)) {
                return new JSONObject(new String(EdinetClient.boundedRead(in, 4_000_000),
                        java.nio.charset.StandardCharsets.UTF_8));
            }
        } finally {
            MarketNetwork.close(connection);
        }
    }

    static JapanQuotes stockdio(JSONObject payload, LocalDate day, Set<String> universe) throws Exception {
        return stockdio(payload, day, universe, false);
    }

    static JapanQuotes stockdio(JSONObject payload, LocalDate day, Set<String> universe, boolean afternoon)
            throws Exception {
        var first = afternoon ? LocalTime.of(12, 30) : LocalTime.of(9, 0);
        var last = afternoon ? LocalTime.of(15, 30) : LocalTime.of(11, 30);
        if (payload.getJSONObject("status").getInt("code") != 0) throw new IOException("Stockdio status");
        var data = payload.getJSONObject("data").getJSONObject("prices");
        var columns = data.getJSONArray("columns");
        var fields = new HashMap<String,Integer>();
        for (int i = 0; i < columns.length(); i++) {
            if (fields.put(columns.getString(i), i) != null) throw new IOException("Duplicate columns");
        }
        if (!fields.keySet().containsAll(Set.of("symbol", "date", "price"))) throw new IOException("Quote schema");
        var quotes = new TreeMap<String,Quote>();
        var observed = new HashSet<String>();
        int stale = 0, outside = 0, invalid = 0, duplicates = 0;
        var values = data.getJSONArray("values");
        for (int i = 0; i < values.length(); i++) {
            var row = values.getJSONArray(i);
            String code = row.optString(fields.get("symbol")).toUpperCase(Locale.ROOT);
            if (!universe.contains(code)) continue;
            try {
                var timestamp = Instant.parse(row.getString(fields.get("date")));
                var local = timestamp.atZone(TOKYO);
                if (!day.equals(local.toLocalDate())) { stale++; continue; }
                if (local.toLocalTime().isBefore(first) || local.toLocalTime().isAfter(last)) { outside++; continue; }
                var price = new BigDecimal(String.valueOf(row.get(fields.get("price"))));
                if (price.signum() <= 0) { invalid++; continue; }
                if (!observed.add(code)) {
                    duplicates++;
                    quotes.remove(code);
                    continue;
                }
                quotes.put(code, new Quote(price, timestamp));
            } catch (DateTimeException | NumberFormatException | org.json.JSONException malformed) {
                invalid++;
            }
        }
        return new JapanQuotes(quotes, stale, outside, invalid, duplicates);
    }

    static LocalTime usClose(LocalDate day) {
        boolean afterThanksgiving = day.getMonthValue() == 11 && day.getDayOfWeek() == DayOfWeek.FRIDAY
                && day.getDayOfMonth() >= 23 && day.getDayOfMonth() <= 29;
        boolean early = afterThanksgiving || day.getMonthValue() == 7 && day.getDayOfMonth() == 3
                || day.getMonthValue() == 12 && day.getDayOfMonth() == 24;
        return LocalTime.of(early ? 13 : 16, 0);
    }

    private IntradayMarketData() {}
}
