package jp.valuehunter.privatewatch;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import androidx.annotation.NonNull;
import androidx.work.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class IntradayWatchWorker extends Worker {
    private static final int JP_NOTICE = 6241;
    private static final int US_NOTICE = 6242;
    private static final String JAPAN = "japan";
    private long generation;

    public IntradayWatchWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    static void schedule(Context context) {
        if (!MarketNetwork.requested()) return;
        schedule(context, JAPAN, 15);
        schedule(context, "us", 60);
    }

    private static void schedule(Context context, String market, long minutes) {
        var request = new PeriodicWorkRequest.Builder(IntradayWatchWorker.class, minutes, TimeUnit.MINUTES)
                .setInputData(new Data.Builder().putString("market", market).build())
                .setConstraints(MarketNetwork.constraints(NetworkType.CONNECTED))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES).build();
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("intraday-" + market,
                ExistingPeriodicWorkPolicy.KEEP, request);
    }

    private boolean stopped() {
        return isStopped() || MarketNetwork.interrupted(generation) || !MarketNetwork.allowed();
    }

    @NonNull @Override public Result doWork() {
        var context = getApplicationContext();
        var state = ScanWorker.prefs(context);
        String market = getInputData().getString("market");
        generation = MarketNetwork.generation();
        boolean japan = JAPAN.equals(market);
        var now = Instant.now();
        if (japan && (!JpxWatchWorker.enabled(context) || !lunchWindow(now.atZone(IntradayMarketData.TOKYO))))
            return Result.success();
        if (!japan && (!state.getBoolean("alpaca-intraday-enabled", true) || !usWindow(now))) return Result.success();
        boolean configured = japan ? EdinetCredentials.stored(context, IntradayMarketData.STOCKDIO)
                : EdinetCredentials.stored(context, IntradayMarketData.ALPACA_ID)
                    && EdinetCredentials.stored(context, IntradayMarketData.ALPACA_SECRET);
        if (!configured) {
            noteOnce(context, state, market, "APIキー未設定");
            return Result.success();
        }
        noteOnce(context, state, market, "接続キー登録済み");
        if (stopped() || state.getLong("intraday-backoff-" + market, 0) > System.currentTimeMillis()
                || state.getBoolean("intraday-auth-blocked-" + market, false)) return Result.success();
        var meter = new MarketNetwork.ResponseMeter();
        try {
            if (japan) runJapan(context, state, now);
            else runUs(context, state, now);
            return stopped() && MarketNetwork.requested() && !isStopped() ? Result.retry() : Result.success();
        } catch (IntradayMarketData.HttpFailure failure) {
            if (failure.code == 429)
                state.edit().putLong("intraday-backoff-" + market,
                        System.currentTimeMillis() + failure.retrySeconds * 1000).commit();
            if (failure.code == 401 || failure.code == 403)
                state.edit().putBoolean("intraday-auth-blocked-" + market, true).commit();
            log(context, market, "取得失敗 HTTP " + failure.code
                    + (failure.code == 429 ? " · 再試行まで " + failure.retrySeconds + "秒" : ""));
            return failure.code >= 500 && !stopped() ? Result.retry() : Result.success();
        } catch (Exception failure) {
            // Never log a transport exception message: a provider URL can contain the key.
            log(context, market, "取得または保存に失敗 · " + failure.getClass().getSimpleName());
            return MarketNetwork.requested() && !isStopped() ? Result.retry() : Result.success();
        } finally {
            meter.close();
            log(context, market, "取得終了UTC " + Instant.now() + " · 処理時間 " + Duration.between(now, Instant.now()).toMillis() + " ms · 受信本文 " + meter.bytes + " B");
            String next = japan ? "15分周期 · 取引日11:55〜12:29"
                    : "60分周期 · 米国通常取引時間と引け後90分まで";
            log(context, market, "次回実行予定（WorkManagerの目安） " + next);
        }
    }

    private static void noteOnce(Context context, SharedPreferences state, String market, String message) {
        String key = "intraday-diagnostic-state-" + market;
        if (!message.equals(state.getString(key, ""))) {
            state.edit().putString(key, message).apply();
            log(context, market, message);
        }
    }

    static boolean lunchWindow(ZonedDateTime time) {
        return JpxTradingDays.onOrBefore(time.toLocalDate()).equals(time.toLocalDate())
                && !time.toLocalTime().isBefore(LocalTime.of(11, 55))
                && time.toLocalTime().isBefore(LocalTime.of(12, 30));
    }

    private void runJapan(Context context, SharedPreferences state, Instant now) throws Exception {
        var local = now.atZone(IntradayMarketData.TOKYO);
        if (!JpxWatchWorker.enabled(context) || !lunchWindow(local)) return;
        var day = local.toLocalDate();
        String key = EdinetCredentials.load(context, IntradayMarketData.STOCKDIO);
        if (key.isEmpty() || day.toString().equals(state.getString("intraday-jpx-day", ""))) return;
        var universe = JpxStockUniverse.load(context).forTradingDay(day,
                JpxStockUniverse.listings(), JpxStockUniverse.delistings());
        if (stopped()) return;
        var fetched = IntradayMarketData.japan(context, day, universe.codes(), key);
        var completed = Instant.now();
        if (stopped() || !lunchWindow(completed.atZone(IntradayMarketData.TOKYO))) return;
        var quotes = new HashMap<String, JpxCloseTable.Sessions>();
        var stored = new JSONObject();
        fetched.quotes().forEach((code, quote) -> {
            quotes.put(code, new JpxCloseTable.Sessions(quote.price(), null));
            try {
                stored.put(code, new JSONArray().put(quote.price().toPlainString()).put(quote.tradedAt().toString()));
            } catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
        });
        log(context, JAPAN, "Stockdio前場 取得成功 " + quotes.size() + "/" + universe.codes().size()
                + " · 古い値 " + fetched.stale() + " · 時間外 " + fetched.outsideSession()
                + " · 無効 " + fetched.invalid() + " · 重複 " + fetched.duplicate());
        if (quotes.isEmpty()) return;
        var latest = new JpxDailyCheck.Report(day, "Stockdio", quotes, Set.of(), "stockdio-am", universe);
        var priorDay = JpxTradingDays.onOrBefore(day.minusDays(1));
        var previous = cachedOfficial(context, priorDay);
        var comparison = new JpxDailyCheck.Comparison(latest, previous);
        var finance = JpxAutomaticFinance.cached(context, latest);
        var rights = JpxShareRights.cached(context);
        var screen = comparison.screen(rights, finance);
        var history = JpxHistoryReference.load(context);
        var meter = comparison.meterRows(screen, finance, rights, history);
        if (stopped()) return;
        var prior = previous == null ? null : ValueAlertPreview.session(priorDay, "JPX",
                comparison.previousMeterRows(screen, finance, rights, history));
        var notices = ValueAlertPreview.discoveries(state, day, "JPX", meter, prior, jpReceipts(state, day), code -> code);
        var edit = state.edit().putString("intraday-jpx-day", day.toString());
        UsDailyWorker.writeSnapshot(japanFile(context), new JSONObject().put("day", day.toString())
                .put("collected_at", completed.toString()).put("source", "Stockdio").put("session", "AM")
                .put("quotes", stored).put("assessed", screen.assessed()));
        boolean posted = !notices.isEmpty() && !stopped() && ScanWorker.postNotification(context, JP_NOTICE,
                "東証 前場 · " + ValueAlertPreview.title("割安候補", notices),
                notices.values().stream().limit(20).map(ValueAlertPreview.Entry::summary)
                        .collect(java.util.stream.Collectors.joining("\n")));
        if (posted) {
            var sent = new HashSet<>(jpReceipts(state, day));
            sent.addAll(notices.keySet());
            edit.putString("intraday-jpx-sent-day", day.toString()).putStringSet("intraday-jpx-sent", sent);
        }
        if (!edit.commit()) throw new java.io.IOException("Intraday state write");
        log(context, JAPAN, "前場財務判定 " + screen.assessed() + "件 · 発見 " + notices.size() + "件 · Android投稿 " + (posted ? 1 : 0)
                + "件 · 前場終了から " + Duration.between(day.atTime(11, 30).atZone(IntradayMarketData.TOKYO).toInstant(), completed).toMinutes() + "分");
        if (previous != null && !stopped()) {
            var rapid = new ArrayList<String>();
            for (var entry : quotes.entrySet()) {
                var official = previous.quotes().get(entry.getKey());
                if (official == null || official.afternoon() == null || rights == null
                        || previous.ambiguous().contains(entry.getKey())
                        || !rights.holdReason(entry.getKey(), priorDay, day).isEmpty()) continue;
                if (entry.getValue().morning().compareTo(official.afternoon().multiply(new BigDecimal("0.92"))) <= 0)
                    rapid.add(entry.getKey() + " · 前日後場比 −8%以上");
            }
            postRapid(context, 6243, "東証 前場の株価急落", rapid);
        }
    }

    static void compareJapanAfternoon(Context context, JpxDailyCheck.Report report) {
        var state = ScanWorker.prefs(context);
        String day = report.date().toString();
        if (day.equals(state.getString("intraday-jpx-pm-rapid", ""))) return;
        try {
            JSONObject morning = null;
            try {
                morning = new JSONObject(new String(japanFile(context).readFully(),
                        java.nio.charset.StandardCharsets.UTF_8));
            } catch (java.io.IOException | org.json.JSONException unavailable) {
                // The official session columns can recover a missed midday snapshot.
            }
            JSONObject quotes;
            if (morning != null && day.equals(morning.optString("day"))) {
                quotes = morning.getJSONObject("quotes");
            } else {
                quotes = new JSONObject();
                for (var entry : report.quotes().entrySet()) {
                    var price = entry.getValue().morning();
                    if (price != null && price.signum() > 0 && !report.ambiguous().contains(entry.getKey()))
                        quotes.put(entry.getKey(), new JSONArray().put(price.toPlainString()));
                }
                if (quotes.length() == 0) return;
                UsDailyWorker.writeSnapshot(new AtomicFile(new File(context.getNoBackupFilesDir(), "jpx-official-am.json")),
                        new JSONObject().put("day", day).put("source", "JPX").put("session", "AM")
                                .put("quotes", quotes).put("recovered_at", Instant.now().toString()));
                log(context, JAPAN, "公式前場を遡及保存 " + quotes.length() + "件");
            }
            var rapid = new ArrayList<String>();
            for (var row : report.quotes().entrySet()) {
                var prior = quotes.optJSONArray(row.getKey());
                var price = row.getValue().afternoon();
                if (prior != null && price != null && price.signum() > 0 && !report.ambiguous().contains(row.getKey())
                        && price.compareTo(new BigDecimal(prior.getString(0)).multiply(new BigDecimal("0.92"))) <= 0)
                    rapid.add(row.getKey() + " · 前場比 −8%以上");
            }
            if (postRapid(context, 6244, "東証 後場の株価急落", rapid))
                state.edit().putString("intraday-jpx-pm-rapid", day).apply();
        } catch (Exception unavailable) {
            // Morning data is optional and must not hold the official report.
        }
    }

    static Set<String> jpReceipts(SharedPreferences state, LocalDate day) {
        return day.toString().equals(state.getString("intraday-jpx-sent-day", ""))
                ? state.getStringSet("intraday-jpx-sent", Set.of()) : Set.of();
    }

    private static AtomicFile japanFile(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), "stockdio-jpx-am.json"));
    }

    private static JpxDailyCheck.Report cachedOfficial(Context context, LocalDate day) throws Exception {
        var universe = JpxStockUniverse.load(context).forTradingDay(day,
                JpxStockUniverse.listings(), JpxStockUniverse.delistings());
        var cache = new AtomicFile(new File(context.getNoBackupFilesDir(), android.os.Build.VERSION.SDK_INT >= 35
                ? "jpx-report-quotes-v1.json" : "jpx-report-compatible-v1.json"));
        var saved = JpxQuoteCache.read(cache).optJSONObject(day.toString());
        if (saved == null) return null;
        var payload = new JSONObject(saved.getString("payload"));
        var parsed = JpxQuoteCache.restore(saved, day, "JPX", universe,
                new JpxDailyCheck.Edition(true, payload.optString("edition")));
        if (parsed == null) return null;
        var afternoon = new HashMap<String, JpxCloseTable.Sessions>();
        parsed.quotes().forEach((code, session) -> {
            if (session.afternoon() != null) afternoon.put(code, new JpxCloseTable.Sessions(null, session.afternoon()));
        });
        return new JpxDailyCheck.Report(day, "JPX", afternoon, parsed.ambiguous(), parsed.edition(), universe);
    }

    static int dropLevel(double start, double low) {
        if (!Double.isFinite(start) || !Double.isFinite(low) || start <= 0 || low <= 0) return 0;
        double ratio = low / start;
        return ratio <= .85 ? 3 : ratio <= .90 ? 2 : ratio <= .94 ? 1 : 0;
    }

    static boolean usWindow(Instant now) {
        var day = now.atZone(IntradayMarketData.NEW_YORK).toLocalDate();
        var start = day.atTime(9, 35).atZone(IntradayMarketData.NEW_YORK).toInstant();
        var end = day.atTime(IntradayMarketData.usClose(day)).atZone(IntradayMarketData.NEW_YORK)
                .toInstant().plusSeconds(5400);
        return UsDailyCloses.tradingDay(day) && now.isAfter(start) && !now.isAfter(end);
    }

    private void runUs(Context context, SharedPreferences state, Instant now) throws Exception {
        var local = now.atZone(IntradayMarketData.NEW_YORK);
        var day = local.toLocalDate();
        var open = day.atTime(9, 30).atZone(IntradayMarketData.NEW_YORK).toInstant();
        var close = day.atTime(IntradayMarketData.usClose(day)).atZone(IntradayMarketData.NEW_YORK).toInstant();
        if (!UsDailyCloses.tradingDay(day) || !now.isAfter(open.plusSeconds(300))
                || now.isAfter(close.plusSeconds(5400))) return;
        if (!state.getBoolean("alpaca-intraday-enabled", true)) return;
        String id = EdinetCredentials.load(context, IntradayMarketData.ALPACA_ID);
        String secret = EdinetCredentials.load(context, IntradayMarketData.ALPACA_SECRET);
        if (id.isEmpty() || secret.isEmpty()) return;
        var scope = UsListingHistory.retainedScope(context.getNoBackupFilesDir(),
                UsDailyCloses.onOrBeforeTradingDay(day.minusDays(1)));
        if (scope == null || scope.symbols().isEmpty() || scope.day().isAfter(day)) { log(context, "us", "上場一覧待ち"); return; }
        var symbols = new ArrayList<>(scope.symbols());
        Collections.sort(symbols);
        var end = Instant.ofEpochSecond(Math.min(close.getEpochSecond(), now.getEpochSecond() / 300 * 300));
        var session = day + "-" + scope.day() + "-" + Integer.toHexString(symbols.hashCode());
        if (!session.equals(state.getString("intraday-us-session", ""))) {
            var edit = state.edit().putString("intraday-us-session", session)
                    .remove("intraday-us-sent").remove("intraday-us-pending").remove("intraday-us-next-batch");
            for (String k : state.getAll().keySet()) if (k.startsWith("intraday-us-cursor-")) edit.remove(k);
            if (!edit.commit()) throw new java.io.IOException("Intraday checkpoint");
        }
        int requests = 0, observed = 0, incomplete = 0;
        var pending = new JSONObject(state.getString("intraday-us-pending", "{}"));
        var sent = new HashSet<>(state.getStringSet("intraday-us-sent", Set.of()));
        int batches = (symbols.size() + 99) / 100;
        int first = Math.floorMod(state.getInt("intraday-us-next-batch", 0), batches);
        long deadline = android.os.SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(7);
        for (int processed = 0; processed < batches && requests < 110 && !stopped()
                && android.os.SystemClock.elapsedRealtime() < deadline; processed++) {
            int index = (first + processed) % batches;
            int offset = index * 100;
            var batch = symbols.subList(offset, Math.min(offset + 100, symbols.size()));
            String cursor = "intraday-us-cursor-" + offset;
            long previous = state.getLong(cursor, 0);
            if (previous >= end.getEpochSecond()) continue;
            var start = end.minusSeconds(7200);
            if (previous > 0 && Instant.ofEpochSecond(previous).minusSeconds(300).isAfter(start))
                start = Instant.ofEpochSecond(previous).minusSeconds(300);
            if (start.isBefore(open)) start = open;
            var page = "";
            var peaks = new HashMap<String, Double>();
            var sample = new HashSet<String>();
            var group = new TreeMap<String, Move>();
            do {
                var payload = IntradayMarketData.bars(batch, start, end, page, id, secret);
                requests++;
                var bars = payload.getJSONObject("bars");
                for (String symbol : batch) {
                    var rows = bars.optJSONArray(symbol);
                    if (rows == null) continue;
                    for (int i = 0; i < rows.length(); i++) {
                        var bar = rows.getJSONObject(i);
                        var time = Instant.parse(bar.getString("t"));
                        if (time.isBefore(start) || !time.isBefore(end)) continue;
                        double opening = bar.optDouble("o"), high = bar.optDouble("h"), low = bar.optDouble("l");
                        if (!Double.isFinite(opening) || !Double.isFinite(high) || !Double.isFinite(low)
                                || low <= 0 || opening < low || high < opening) continue;
                        sample.add(symbol);
                        double peak = Math.max(opening, peaks.getOrDefault(symbol, opening));
                        int level = dropLevel(peak, low);
                        if (level > 0 && time.getEpochSecond() >= previous - 300) {
                            var move = new Move(level, time, Duration.between(time, now).toMinutes());
                            group.merge(symbol, move, (a,b) -> a.level >= b.level ? a : b);
                        }
                        peaks.put(symbol, Math.max(peak, high));
                    }
                }
                String token = payload.optString("next_page_token", "");
                page = "null".equals(token) ? "" : token;
            } while (!page.isEmpty() && requests < 110 && !stopped()
                    && android.os.SystemClock.elapsedRealtime() < deadline);
            if (!page.isEmpty() || stopped()) { incomplete++; break; }
            observed += sample.size();
            if (ScanWorker.notificationsRequested(context)) {
                for (var item : group.entrySet()) {
                    String symbol = item.getKey();
                    var move = item.getValue();
                    boolean duplicate = false;
                    for (int rank = move.level; rank <= 3; rank++)
                        duplicate |= sent.contains(symbol + ":" + rank);
                    var queued = pending.optJSONArray(symbol);
                    if (!duplicate && (queued == null || queued.getInt(0) < move.level))
                        pending.put(symbol, new JSONArray().put(move.level).put(move.time.toString()));
                }
            }
            if (!state.edit().putString("intraday-us-pending", pending.toString())
                    .putInt("intraday-us-next-batch", (index + 1) % batches)
                    .putLong(cursor, end.getEpochSecond()).commit()) throw new java.io.IOException("Intraday checkpoint");
        }
        long late = 0;
        var messages = new ArrayList<String>();
        var keys = pending.keys();
        while (keys.hasNext()) {
            String symbol = keys.next();
            var datum = pending.getJSONArray(symbol);
            long minutes = Duration.between(Instant.parse(datum.getString(1)), now).toMinutes();
            if (minutes > 120) late++;
            messages.add(symbol + " · 段階" + datum.getInt(0) + " · 経過" + minutes + "分");
        }
        boolean alerts = ScanWorker.notificationsRequested(context);
        boolean posted = !stopped() && alerts && !messages.isEmpty()
                && postRapid(context, US_NOTICE, "米国株急落 · Alpaca IEX", messages);
        if (!stopped() && (!alerts || messages.isEmpty() || posted)) {
            for (var symbolsToMark = pending.keys(); symbolsToMark.hasNext();) {
                String symbol = symbolsToMark.next();
                sent.add(symbol + ":" + pending.getJSONArray(symbol).getInt(0));
            }
            if (!state.edit().putStringSet("intraday-us-sent", sent).remove("intraday-us-pending").commit())
                throw new java.io.IOException("Intraday delivery receipt");
        }
        log(context, "us", "Alpaca IEX · 取得処理完了 · 対象 " + symbols.size() + " · 観測 " + observed
                + " · 急落判定 " + observed + "銘柄 · 通知対象 " + messages.size() + "銘柄 · Android投稿 " + (posted ? 1 : 0)
                + "件 · 取得対象末尾UTC " + end + " · 末尾から " + Duration.between(end, Instant.now()).toMinutes() + "分"
                + " · 照会 " + requests + " · 未完了バッチ " + incomplete + " · 120分超 " + late);
    }

    private record Move(int level, Instant time, long minutes) {}

    private static boolean postRapid(Context context, int id, String title, List<String> rows) {
        return rows.isEmpty() || MarketNetwork.allowed() && ScanWorker.postNotification(context, id,
                title + " " + rows.size() + "件", "価格変動の参考通知\n"
                        + rows.stream().limit(20).collect(java.util.stream.Collectors.joining("\n")));
    }

    private static void log(Context context, String market, String message) {
        DiagnosticLog.record(context, JAPAN.equals(market) ? DiagnosticLog.Area.JPX : DiagnosticLog.Area.US_CLOSE, message);
    }
}
