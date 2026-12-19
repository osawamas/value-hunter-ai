package jp.valuehunter.privatewatch;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/** Reprice cached SEC evidence in memory. Intraday quotes never replace the official daily ledger. */
final class IntradayUsValuation {
    private IntradayUsValuation() {}

    static Set<String> receipts(SharedPreferences state, LocalDate day) {
        return day.toString().equals(state.getString("intraday-us-value-day", ""))
                ? state.getStringSet("intraday-us-value-sent", Set.of()) : Set.of();
    }

    static void notifyPromotions(Context context, SharedPreferences state, LocalDate day, JSONObject pending,
                                 BooleanSupplier stopped, int notificationId) throws Exception {
        if (!state.getBoolean(ValueAlertPreview.LIVE, true) || !ScanWorker.alertsEnabled(context)) return;
        var directory = context.getNoBackupFilesDir();
        var scan = DevelopmentDiagnostics.read(directory, "us-sec-financials.json", 32 * 1024 * 1024);
        var priorDay = UsPriceOnlyBudget.previousSession(day);
        if (scan == null || !priorDay.toString().equals(scan.optString("day"))
                || !priorDay.toString().equals(scan.optString("coverage_listing_date"))) return;
        var evidence = scan.optJSONObject("valuation_evidence");
        if (evidence == null || evidence.optInt("split_window_version") != 2) return;
        var splitDates = evidence.getJSONObject("splits");
        double rate = evidence.optDouble("fx_rate");
        if (!Double.isFinite(rate) || rate <= 0) return;
        var closes = DevelopmentDiagnostics.verifiedCloses(directory, scan, new JSONArray());
        if (closes.isEmpty()) return;
        var results = scan.getJSONArray("results");
        var sent = new HashSet<>(receipts(state, day));
        sent.addAll(UsDailyWorker.privateReceipts(state, day));
        var promotions = new TreeMap<String, ValueAlertPreview.Entry>();
        var checked = new HashSet<String>();
        int reassessed = 0;
        var now = Instant.now();
        var fx = new UsScreen.Fx(priorDay, rate);
        var thresholds = ValueAlertMeter.Thresholds.read(state.getString(ValueAlertPreview.SETTINGS, ""));
        var names = UsCompanyNames.read(context);
        for (int i = 0; i < results.length() && !stopped.getAsBoolean(); i++) {
            var row = results.getJSONObject(i);
            String symbol = row.optString("symbol");
            var event = pending.optJSONArray(symbol);
            var prior = closes.get(symbol);
            if (event == null || row.optBoolean("market_only") || prior == null || !checked.add(symbol)) continue;
            var when = Instant.parse(event.getString(1));
            var delay = Duration.between(when, now);
            if (delay.isNegative() || delay.toMinutes() >= 120) continue;
            double price = event.optDouble(2);
            if (!comparablePrice(prior.doubleValue(), event.optDouble(3), price)) continue;
            var split = splitDates.has(symbol) ? Map.of(symbol, LocalDate.parse(splitDates.getString(symbol)))
                    : Map.<String, LocalDate>of();
            String identity = UsReferenceAlerts.meterKey(row.getString("exchange"), row.getInt("cik"), symbol);
            var record = new JSONArray().put(row);
            var before = evaluate(day, record, symbol, prior, fx, split, identity);
            var after = evaluate(day, record, symbol, BigDecimal.valueOf(price), fx, split, identity);
            reassessed++;
            if (after == null || after.score().confirmed() < 2 || sent.contains(symbol)) continue;
            int level = ValueAlertPreview.discoveryLevel(before, after, thresholds);
            if (level == 0) continue;
            String name = names.getOrDefault(symbol, after.name());
            var entry = new ValueAlertPreview.Entry(symbol, after.shares(), level, after.score().points(),
                    name, after.score().evidence() + " · IEX足終値 " + price + " USD");
            boolean duplicate = false;
            for (int rank = level; rank <= 3; rank++)
                duplicate |= sent.contains("meter:" + rank + ":" + symbol);
            if (!duplicate) promotions.put(entry.key(), entry);
        }
        boolean posted = !promotions.isEmpty() && !stopped.getAsBoolean()
                && ScanWorker.postNotification(context, notificationId, ValueAlertPreview.title("米国株 日中財務", promotions),
                "Alpaca IEX · 保存済みSEC財務で再評価\n" + promotions.values().stream()
                        .limit(20).map(ValueAlertPreview.Entry::summary).collect(java.util.stream.Collectors.joining("\n")));
        if (posted) {
            var receipt = new HashSet<>(receipts(state, day));
            receipt.addAll(promotions.keySet());
            if (!state.edit().putString("intraday-us-value-day", day.toString())
                    .putStringSet("intraday-us-value-sent", receipt).commit())
                throw new java.io.IOException("Intraday valuation receipt");
        }
        DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE, "米国株日中財務再評価 " + reassessed
                + "銘柄 · 昇格・新規 " + promotions.size() + "銘柄 · Android投稿 " + (posted ? 1 : 0) + "件");
    }

    // A discontinuous bar opening cannot safely be compared with prior-day per-share
    // evidence until the daily split reference catches up. The price-only alert still runs.
    static boolean comparablePrice(double prior, double open, double close) {
        return Double.isFinite(prior) && prior > 0 && Double.isFinite(open) && Double.isFinite(close)
                && close > 0 && close < prior && open >= prior * 0.75 && open <= prior * 1.25;
    }

    static ValueAlertPreview.Row evaluate(LocalDate day, JSONArray records, String symbol,
            BigDecimal price, UsScreen.Fx fx, Map<String, LocalDate> splits, String identity) throws Exception {
        var screen = UsDeviceFinancials.screen(day, "alpaca-iex-intraday", "", records, Map.of(symbol, price), fx, splits);
        var meters = screen.getJSONObject("reference_screen").getJSONObject("meter_rows");
        var snapshot = ValueAlertPreview.session(day, "alpaca-iex-intraday", meters);
        return snapshot == null ? null : snapshot.rows().get(identity);
    }
}
