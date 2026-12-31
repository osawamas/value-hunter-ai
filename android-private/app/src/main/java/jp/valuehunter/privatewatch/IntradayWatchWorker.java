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
    private static final int US_VALUE_NOTICE = 6252;
    static final String JP_MORNING = "stockdio-jpx-am.json";
    static final String JP_AFTERNOON = "jpx-intraday-pm.json";
    static final String US_DIAGNOSTICS = "us-intraday-diagnostics.json";
    static final int US_DIAGNOSTICS_LIMIT = 12 * 1024 * 1024;
    private static final long US_INTERVAL = 55;
    private static final java.util.concurrent.locks.ReentrantLock US_SCAN =
            new java.util.concurrent.locks.ReentrantLock();
    private static final java.util.concurrent.locks.ReentrantLock JP_SCAN =
            new java.util.concurrent.locks.ReentrantLock();
    private static final String JAPAN = "japan";
    private long generation;

    public IntradayWatchWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    static void schedule(Context context) {
        if (!MarketNetwork.requested()) return;
        schedule(context, JAPAN, 15);
        schedule(context, "us", US_INTERVAL);
        scheduleUsOpening(context, Instant.now());
    }

    private static void schedule(Context context, String market, long minutes) {
        var request = new PeriodicWorkRequest.Builder(IntradayWatchWorker.class, minutes, TimeUnit.MINUTES)
                .setInputData(new Data.Builder().putString("market", market).build())
                .setConstraints(MarketNetwork.constraints(NetworkType.CONNECTED))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES).build();
        DiagnosticLog.requested(context, JAPAN.equals(market) ? DiagnosticLog.Area.JPX : DiagnosticLog.Area.US_CLOSE,
                "日中監視 " + minutes + "分周期 · 接続制約 " + constraintsLabel());
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("intraday-" + market,
                JAPAN.equals(market) ? ExistingPeriodicWorkPolicy.KEEP : ExistingPeriodicWorkPolicy.UPDATE, request);
    }

    private static void scheduleUsOpening(Context context, Instant now) {
        if (!MarketNetwork.requested() || !ScanWorker.prefs(context).getBoolean("alpaca-intraday-enabled", true)
                || !EdinetCredentials.stored(context, IntradayMarketData.ALPACA_ID)
                || !EdinetCredentials.stored(context, IntradayMarketData.ALPACA_SECRET)) return;
        var day = now.atZone(IntradayMarketData.NEW_YORK).toLocalDate();
        var proposed = day.atTime(9, 40).atZone(IntradayMarketData.NEW_YORK).toInstant();
        // A second trigger protects the first monitoring window. Periodic work and
        // the recovery lane share the same cursor and no-overlap guard.
        if (!now.isBefore(proposed) || !UsDailyCloses.tradingDay(day)) return;
        var request = new OneTimeWorkRequest.Builder(IntradayWatchWorker.class)
                .setInitialDelay(Duration.between(now, proposed).toMillis(), TimeUnit.MILLISECONDS)
                .setConstraints(MarketNetwork.constraints(NetworkType.CONNECTED))
                .setInputData(new Data.Builder().putString("market", "us")
                        .putLong("not_before_ms", proposed.toEpochMilli()).build()).build();
        WorkManager.getInstance(context).enqueueUniqueWork("intraday-us-open-" + day, ExistingWorkPolicy.KEEP, request);
    }

    static void resumeUs(Context context) {
        var now = Instant.now();
        var state = ScanWorker.prefs(context);
        if (!usWindow(now) || !state.getBoolean("alpaca-intraday-enabled", true)
                || !EdinetCredentials.stored(context, IntradayMarketData.ALPACA_ID)
                || !EdinetCredentials.stored(context, IntradayMarketData.ALPACA_SECRET)
                || now.toEpochMilli() - state.getLong("intraday-us-last-complete", 0)
                        < TimeUnit.MINUTES.toMillis(US_INTERVAL)) return;
        DiagnosticLog.requested(context, DiagnosticLog.Area.US_CLOSE, "通信復旧後のIEX監視");
        var request = new OneTimeWorkRequest.Builder(IntradayWatchWorker.class)
                .setInputData(new Data.Builder().putString("market", "us").build())
                .setConstraints(MarketNetwork.constraints(NetworkType.CONNECTED))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES).build();
        WorkManager.getInstance(context).enqueueUniqueWork("intraday-us-recovery", ExistingWorkPolicy.KEEP, request);
    }

    static void resumeJapan(Context context) {
        var local = Instant.now().atZone(IntradayMarketData.TOKYO);
        var state = ScanWorker.prefs(context);
        boolean retryLunch = lunchRecheckDue(state, local) || afternoonRecheckDue(state, local);
        if ((!lunchWindow(local) && !afternoonWindow(local) && !retryLunch)
                || !JpxWatchWorker.enabled(context) || !EdinetCredentials.stored(context, IntradayMarketData.STOCKDIO)) return;
        String checkpoint = afternoonWindow(local) ? "intraday-jpx-stockdio-pm-day" : "intraday-jpx-day";
        if (!retryLunch && local.toLocalDate().toString().equals(state.getString(checkpoint, ""))) return;
        var request = new OneTimeWorkRequest.Builder(IntradayWatchWorker.class)
                .setInputData(new Data.Builder().putString("market", JAPAN).build())
                .setConstraints(MarketNetwork.constraints(NetworkType.CONNECTED))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES).build();
        DiagnosticLog.requested(context, DiagnosticLog.Area.JPX, "通信復旧後のStockdio速報");
        WorkManager.getInstance(context).enqueueUniqueWork("intraday-japan-recovery", ExistingWorkPolicy.KEEP, request);
    }

    private static String constraintsLabel() {
        return MarketNetwork.wifiOnly() ? "Wi-Fi" : "接続あり";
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
        if (!japan) scheduleUsOpening(context, now);
        var local = now.atZone(IntradayMarketData.TOKYO);
        if (japan && (!JpxWatchWorker.enabled(context)
                || !(lunchWindow(local) || afternoonWindow(local) || lunchRecheckDue(state, local))))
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
        var lock = japan ? JP_SCAN : US_SCAN;
        if (!lock.tryLock()) return Result.success();
        String lastStartKey = "intraday-last-start-" + market;
        long lastStart = state.getLong(lastStartKey, 0);
        state.edit().putLong(lastStartKey, now.toEpochMilli()).apply();
        var power = context.getSystemService(android.os.PowerManager.class);
        var usage = context.getSystemService(android.app.usage.UsageStatsManager.class);
        int bucket = android.os.Build.VERSION.SDK_INT >= 28 && usage != null ? usage.getAppStandbyBucket() : -1;
        long notBefore = getInputData().getLong("not_before_ms", 0);
        log(context, market, "日中監視開始 " + now + " · 前回開始から "
                + (lastStart == 0 ? "未記録" : Duration.between(Instant.ofEpochMilli(lastStart), now).toMinutes() + "分")
                + " · 再試行 " + getRunAttemptCount() + " · 接続制約 " + constraintsLabel()
                + (notBefore == 0 ? "" : " · 補助予約 " + Instant.ofEpochMilli(notBefore)
                    + " · 遅延 " + Math.max(0, now.toEpochMilli() - notBefore) / 1000 + "秒")
                + " · Doze " + (power != null && power.isDeviceIdleMode()) + " · Standby bucket " + bucket);
        var meter = new MarketNetwork.ResponseMeter();
        try {
            if (japan) runJapan(context, state, now);
            else if (!runUs(context, state, now) && getRunAttemptCount() < 2) return Result.retry();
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
            lock.unlock();
            log(context, market, "取得終了UTC " + Instant.now() + " · 処理時間 " + Duration.between(now, Instant.now()).toMillis() + " ms · 受信本文 " + meter.bytes + " B");
            String next = japan ? "15分周期 · 取引日11:55〜12:29・15:50〜23:59 · 前場の確認待ちは午後に再照合"
                    : US_INTERVAL + "分周期 · 米国通常取引時間と引け後90分まで";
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

    static boolean afternoonWindow(ZonedDateTime time) {
        return JpxTradingDays.onOrBefore(time.toLocalDate()).equals(time.toLocalDate())
                && !time.toLocalTime().isBefore(LocalTime.of(15, 50));
    }

    private static boolean lunchRecheckDue(SharedPreferences state, ZonedDateTime local) {
        return lunchRecheckDue(local, state.getString("intraday-jpx-day", ""),
                state.getString("intraday-jpx-am-price-complete", ""), state.getLong("intraday-jpx-am-recheck-at", 0));
    }

    static boolean lunchRecheckDue(ZonedDateTime local, String savedDay, String verifiedDay, long lastAttempt) {
        String day = local.toLocalDate().toString();
        return !local.toLocalTime().isBefore(LocalTime.of(14, 40))
                && day.equals(savedDay) && !day.equals(verifiedDay)
                && local.toInstant().toEpochMilli() - lastAttempt >= TimeUnit.HOURS.toMillis(1);
    }

    private void runJapan(Context context, SharedPreferences state, Instant now) throws Exception {
        var local = now.atZone(IntradayMarketData.TOKYO);
        try {
            runJapanSession(context, state, local);
        } finally {
            if (lunchRecheckDue(state, local) && !stopped()) {
                try {
                    recheckJapanLunch(context, state, local);
                } catch (Exception unavailable) {
                    log(context, JAPAN, "前場速報再照合を保留 · " + unavailable.getClass().getSimpleName());
                }
            }
            if (afternoonRecheckDue(state, local) && !stopped()) {
                try { recheckJapanPriorClose(context, state, local, true); }
                catch (Exception unavailable) {
                    log(context, JAPAN, "後場の前日比再照合を保留 · " + unavailable.getClass().getSimpleName());
                }
            }
        }
    }

    private void runJapanSession(Context context, SharedPreferences state, ZonedDateTime local) throws Exception {
        boolean afternoon = afternoonWindow(local);
        if (!JpxWatchWorker.enabled(context) || !afternoon && !lunchWindow(local)) return;
        var day = local.toLocalDate();
        var finish = day.atTime(afternoon ? LocalTime.of(15, 30) : LocalTime.of(11, 30))
                .atZone(IntradayMarketData.TOKYO).toInstant();
        String session = afternoon ? "PM" : "AM";
        String label = afternoon ? "後場速報" : "前場速報";
        String last = afternoon ? "intraday-jpx-stockdio-pm-day" : "intraday-jpx-day";
        String key = EdinetCredentials.load(context, IntradayMarketData.STOCKDIO);
        if (key.isEmpty()) return;
        if (day.toString().equals(state.getString(last, ""))) return;
        var universe = JpxStockUniverse.load(context).forTradingDay(day,
                JpxStockUniverse.listings(), JpxStockUniverse.delistings());
        if (stopped()) return;
        var fetched = IntradayMarketData.japan(context, day, universe.codes(), key, afternoon);
        var completed = Instant.now();
        if (stopped() || !(afternoon ? afternoonWindow(completed.atZone(IntradayMarketData.TOKYO))
                : lunchWindow(completed.atZone(IntradayMarketData.TOKYO)))) return;
        var quotes = new HashMap<String, JpxCloseTable.Sessions>();
        var stored = new JSONObject();
        for (var item : fetched.quotes().entrySet()) {
            var quote = item.getValue();
            quotes.put(item.getKey(), afternoon ? new JpxCloseTable.Sessions(null, quote.price())
                    : new JpxCloseTable.Sessions(quote.price(), null));
            stored.put(item.getKey(), new JSONArray().put(quote.price().toPlainString()).put(quote.tradedAt().toString()));
        }
        log(context, JAPAN, "Stockdio " + label + " 取得 " + quotes.size() + "/" + universe.codes().size()
                + " · 古い値 " + fetched.stale() + " · 時間外 " + fetched.outsideSession()
                + " · 無効 " + fetched.invalid() + " · 重複 " + fetched.duplicate());
        if (quotes.isEmpty()) return;
        var latest = new JpxDailyCheck.Report(day, "Stockdio", quotes, Set.of(), "stockdio-" + session, universe);
        var priorDay = JpxTradingDays.onOrBefore(day.minusDays(1));
        JpxDailyCheck.Report previous = null;
        try {
            previous = cachedOfficial(context, priorDay, universe);
        } catch (java.io.IOException unavailable) {
            log(context, JAPAN, label + " 前日終値の照合を保留");
        }
        var rights = JpxShareRights.cached(context);
        var snapshot = new JSONObject().put("day", day).put("collected_at", completed.toString())
                .put("source", "Stockdio").put("session", session).put("quotes", stored)
                .put("official", false).put("late_recovery", afternoon && !local.toLocalTime().isBefore(LocalTime.of(16, 40)))
                .put("delay_from_session_end_seconds", Duration.between(finish, completed).getSeconds());
        var file = afternoon ? new AtomicFile(new File(context.getNoBackupFilesDir(), JP_AFTERNOON)) : japanFile(context);
        UsDailyWorker.writeSnapshot(file, snapshot);
        var edit = state.edit().putString(last, day.toString());

        PriceBulletin priceAlerts;
        try {
            priceAlerts = priceBulletin(context, latest, previous, rights, afternoon, false, Set.of(), true);
        } catch (java.io.IOException | org.json.JSONException | NumberFormatException invalidBaseline) {
            priceAlerts = new PriceBulletin(0, 0, 0, false, false, 0, 0, Set.of());
            log(context, JAPAN, label + " 株価比較の基準を確認できず");
        }
        writePriceBulletin(snapshot, priceAlerts);
        if (priceAlerts.priorReady() && !stopped())
            edit.putString(afternoon ? "intraday-jpx-pm-price-complete" : "intraday-jpx-am-price-complete", day.toString());
        if (priceAlerts.posted() && afternoon)
            edit.putString("intraday-jpx-pm-rapid", day.toString());
        if (!edit.commit()) throw new java.io.IOException("Intraday state write");
        UsDailyWorker.writeSnapshot(file, snapshot);

        var comparison = new JpxDailyCheck.Comparison(latest, previous);
        var finance = JpxAutomaticFinance.cachedIntraday(context, latest, this::stopped);
        if (stopped()) return;
        var screen = comparison.screen(rights, finance);
        var history = JpxHistoryReference.load(context);
        var meter = comparison.meterRowsBeforeMarketActivity(screen, finance, rights, history);
        var counts = JpxWatchWorker.assessmentCounts(latest, screen, meter);
        var holdReasons = new TreeMap<String, Integer>();
        for (var item : screen.holds()) holdReasons.merge(
                item.reason().split(" · ", 2)[0], 1, Integer::sum);
        var prior = previous == null ? null : ValueAlertPreview.session(priorDay, "JPX",
                comparison.previousMeterRows(screen, finance, rights, history));
        var notices = previous == null ? Map.<String, ValueAlertPreview.Entry>of()
                : ValueAlertPreview.discoveries(state, day, "JPX", meter, prior, jpReceipts(state, day), code -> code);
        boolean posted = !notices.isEmpty() && !stopped()
                && !(afternoon && day.equals(MarketFreshness.JPX.day(state))) && ScanWorker.postNotification(context, JP_NOTICE,
                "東証 " + label + " · " + ValueAlertPreview.title("割安候補", notices),
                notices.values().stream().limit(20).map(ValueAlertPreview.Entry::summary)
                        .collect(java.util.stream.Collectors.joining("\n")));
        if (posted) {
            var sent = new HashSet<>(jpReceipts(state, day));
            sent.addAll(notices.keySet());
            if (!state.edit().putString("intraday-jpx-sent-day", day.toString()).putStringSet("intraday-jpx-sent", sent).commit())
                throw new java.io.IOException("Intraday notification receipt");
        }
        snapshot.put("assessment", counts).put("financial_cache_entries", finance.entries().size())
                .put("same_day_tdnet_verified", finance.updates().containsKey(day))
                .put("holds", new JSONObject(holdReasons)).put("financial_candidates", notices.size())
                .put("financial_posted", posted);
        UsDailyWorker.writeSnapshot(file, snapshot);
        log(context, JAPAN, label + " 財務キャッシュ " + finance.entries().size()
                + "件 · 厳格 " + counts.optInt("strict_assessed") + " · 柔軟 " + counts.optInt("flexible_added")
                + " · 当日TDnet " + finance.updates().containsKey(day) + " · 除外 " + counts.optJSONObject("unassessed_reasons")
                + " · 財務通知 " + notices.size() + "銘柄／投稿 " + (posted ? 1 : 0)
                + "件 · 株価比較 " + priceAlerts.compared() + "銘柄 · 急落 " + priceAlerts.candidates()
                + "銘柄／投稿 " + (priceAlerts.posted() ? 1 : 0) + "件");
    }

    private static boolean afternoonRecheckDue(SharedPreferences state, ZonedDateTime local) {
        String day = local.toLocalDate().toString();
        return !local.toLocalTime().isBefore(LocalTime.of(16, 40))
                && day.equals(state.getString("intraday-jpx-stockdio-pm-day", ""))
                && !day.equals(state.getString("intraday-jpx-pm-price-complete", ""))
                && local.toInstant().toEpochMilli() - state.getLong("intraday-jpx-pm-recheck-at", 0)
                        >= TimeUnit.HOURS.toMillis(1);
    }

    private void recheckJapanLunch(Context context, SharedPreferences state, ZonedDateTime local) throws Exception {
        recheckJapanPriorClose(context, state, local, false);
    }

    private void recheckJapanPriorClose(Context context, SharedPreferences state, ZonedDateTime local, boolean afternoon)
            throws Exception {
        if (stopped()) return;
        var day = local.toLocalDate();
        String prefix = afternoon ? "intraday-jpx-pm" : "intraday-jpx-am";
        String fileName = afternoon ? JP_AFTERNOON : JP_MORNING;
        var snapshot = DevelopmentDiagnostics.read(context.getNoBackupFilesDir(), fileName, 2 * 1024 * 1024);
        if (snapshot == null || !day.toString().equals(snapshot.optString("day"))) return;
        if (snapshot.optBoolean("prior_close_ready")) {
            state.edit().putString(prefix + "-price-complete", day.toString()).apply();
            return;
        }
        state.edit().putLong(prefix + "-recheck-at", local.toInstant().toEpochMilli()).apply();
        var universe = JpxStockUniverse.load(context).forTradingDay(day,
                JpxStockUniverse.listings(), JpxStockUniverse.delistings());
        var values = snapshot.getJSONObject("quotes");
        var quotes = new HashMap<String, JpxCloseTable.Sessions>();
        for (var codes = values.keys(); codes.hasNext();) {
            String code = codes.next();
            if (!universe.codes().contains(code)) continue;
            var price = new BigDecimal(values.getJSONArray(code).getString(0));
            if (price.signum() > 0) quotes.put(code, afternoon ? new JpxCloseTable.Sessions(null, price)
                    : new JpxCloseTable.Sessions(price, null));
        }
        if (quotes.isEmpty()) return;
        var previous = cachedOfficial(context, JpxTradingDays.onOrBefore(day.minusDays(1)), universe);
        var report = new JpxDailyCheck.Report(day, "Stockdio", quotes, Set.of(), afternoon ? "stockdio-PM" : "stockdio-AM", universe);
        var alreadyPosted = new HashSet<String>();
        var receipts = snapshot.optJSONArray("price_notified_symbols");
        if (receipts != null) for (int i = 0; i < receipts.length(); i++) alreadyPosted.add(receipts.getString(i));
        var result = priceBulletin(context, report, previous, JpxShareRights.cached(context), afternoon, true,
                alreadyPosted, receipts != null || !snapshot.optBoolean("price_posted"));
        if (stopped() && !result.posted()) return;
        boolean receiptKnown = receipts != null || !snapshot.optBoolean("price_posted");
        alreadyPosted.addAll(result.postedCodes());
        if (!afternoon) snapshot.put("price_compared", result.priorCompared()).put("price_candidates", result.candidates());
        snapshot.put("price_posted", snapshot.optBoolean("price_posted") || result.posted())
                .put("prior_close_compared", result.priorCompared()).put("prior_close_ready", result.priorReady())
                .put("prior_close_rights_pending", result.rightsPending()).put("prior_close_rights_excluded", result.rightsExcluded())
                .put("prior_close_recheck_candidates", result.candidates()).put("prior_close_recheck_posted", result.posted())
                .put("price_rechecked_at", Instant.now().toString());
        if (receiptKnown) snapshot.put("price_notified_symbols", new JSONArray(new TreeSet<>(alreadyPosted)));
        UsDailyWorker.writeSnapshot(new AtomicFile(new File(context.getNoBackupFilesDir(), fileName)), snapshot);
        var edit = state.edit();
        if (result.priorReady()) edit.putString(prefix + "-price-complete", day.toString());
        if (afternoon && result.posted()) edit.putString("intraday-jpx-pm-rapid", day.toString());
        edit.apply();
        log(context, JAPAN, (afternoon ? "後場" : "前場") + "速報の再照合 · 前日比 " + result.priorCompared()
                + "銘柄 · 投稿 " + (result.posted() ? 1 : 0) + "件");
    }

    private record PriceBulletin(int compared, int priorCompared, int candidates, boolean posted, boolean priorReady,
                                 int rightsPending, int rightsExcluded, Set<String> postedCodes) {}

    private static void writePriceBulletin(JSONObject snapshot, PriceBulletin bulletin) throws org.json.JSONException {
        snapshot.put("price_compared", bulletin.compared()).put("prior_close_compared", bulletin.priorCompared())
                .put("price_candidates", bulletin.candidates()).put("price_posted", bulletin.posted())
                .put("price_notified_symbols", new JSONArray(new TreeSet<>(bulletin.postedCodes())))
                .put("prior_close_ready", bulletin.priorReady()).put("prior_close_rights_pending", bulletin.rightsPending())
                .put("prior_close_rights_excluded", bulletin.rightsExcluded());
    }

    private PriceBulletin priceBulletin(Context context, JpxDailyCheck.Report latest, JpxDailyCheck.Report previous,
                                        JpxShareRights rights, boolean afternoon, boolean priorOnly,
                                        Set<String> alreadyPosted, boolean allowNotification) throws Exception {
        var morning = afternoon && !priorOnly ? DevelopmentDiagnostics.read(context.getNoBackupFilesDir(),
                JP_MORNING, 2 * 1024 * 1024) : null;
        var rapid = new ArrayList<String>();
        var eligibleCodes = new HashSet<String>();
        int candidates = 0;
        int compared = 0;
        int priorCompared = 0;
        int rightsPending = 0, rightsExcluded = 0;
        var scope = previous == null || stopped() ? null
                : JpxRapidEvidence.refresh().excluded(previous.date(), latest.date());
        log(context, JAPAN, "速報比較の資料 · 前取引日公式終値 "
                + (previous == null ? "未確認" : previous.quotes().size() + "銘柄")
                + " · 当該期間の権利落ち資料 " + (scope == null ? "未確認" : "確認済み"));
        var morningQuotes = morning != null && latest.date().toString().equals(morning.optString("day"))
                ? morning.getJSONObject("quotes") : null;
        for (var item : latest.quotes().entrySet()) {
            if (stopped()) break;
            String code = item.getKey();
            var price = latest.close(code);
            boolean versusMorning = false;
            var am = morningQuotes == null ? null : morningQuotes.optJSONArray(code);
            if (am != null) {
                var base = new BigDecimal(am.getString(0));
                if (base.signum() > 0) {
                    compared++;
                    versusMorning = price.compareTo(base.multiply(new BigDecimal("0.92"))) <= 0;
                }
            }
            boolean versusPrior = false;
            if (previous != null && previous.close(code) != null) {
                if (rights.firstUnadjustedChange(code, previous.date(), latest.date(), List.of()) != null
                        || scope != null && scope.contains(code)) rightsExcluded++;
                else if (scope == null) rightsPending++;
                else {
                    priorCompared++;
                    versusPrior = price.compareTo(previous.close(code).multiply(new BigDecimal("0.92"))) <= 0;
                }
            }
            if (versusMorning || versusPrior) {
                candidates++;
                if (alreadyPosted.contains(code)) continue;
                eligibleCodes.add(code);
                rapid.add(code + (versusMorning ? " · 前場比 −8%以上" : "")
                        + (versusPrior ? " · 前日後場比 −8%以上" : ""));
            }
        }
        boolean posted = allowNotification && !stopped() && !rapid.isEmpty()
                && !latest.date().equals(MarketFreshness.JPX.day(ScanWorker.prefs(context))) && postRapid(context, afternoon ? 6244 : 6243,
                "東証 " + (afternoon ? "後場速報" : "前場速報") + "の株価急落", rapid);
        return new PriceBulletin(afternoon && !priorOnly ? compared : priorCompared, priorCompared, candidates, posted,
                scope != null, rightsPending, rightsExcluded, posted ? Set.copyOf(eligibleCodes) : Set.of());
    }

    static void compareJapanAfternoon(Context context, JpxDailyCheck.Report report) {
        var state = ScanWorker.prefs(context);
        String day = report.date().toString();
        reconcileAfternoon(context, report);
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

    private static void reconcileAfternoon(Context context, JpxDailyCheck.Report official) {
        try {
            var directory = context.getNoBackupFilesDir();
            var preview = DevelopmentDiagnostics.read(directory, JP_AFTERNOON, 2 * 1024 * 1024);
            if (preview == null || !official.date().toString().equals(preview.optString("day"))) return;
            var quotes = preview.getJSONObject("quotes");
            int matched = 0, different = 0, early = 0, numeric = 0;
            var discrepancies = new JSONArray();
            for (var symbol = quotes.keys(); symbol.hasNext();) {
                String code = symbol.next();
                var sessions = official.quotes().get(code);
                if (sessions == null || sessions.afternoon() == null || official.ambiguous().contains(code)) continue;
                var sample = quotes.getJSONArray(code);
                var price = new BigDecimal(sample.getString(0));
                if (sessions.afternoon().compareTo(price) == 0) {
                    matched++;
                } else {
                    different++;
                    var when = Instant.parse(sample.getString(1)).atZone(IntradayMarketData.TOKYO);
                    String reason = jpxPriceDifference(when.toLocalTime(), price, sessions.afternoon());
                    if ("trade_before_close".equals(reason)) early++;
                    if ("numeric_representation_candidate".equals(reason)) numeric++;
                    discrepancies.put(new JSONObject().put("code", code).put("stockdio_jpy", sample.getString(0))
                            .put("last_trade_utc", sample.getString(1)).put("official_jpy", sessions.afternoon().toPlainString())
                            .put("difference_jpy", price.subtract(sessions.afternoon()).toPlainString())
                            .put("observation", reason));
                }
            }
            var audit = new JSONObject().put("day", official.date().toString()).put("edition", official.edition())
                    .put("preview_count", quotes.length()).put("matched", matched).put("different", different)
                    .put("trade_before_close", early).put("numeric_representation_candidates", numeric)
                    .put("official_unavailable", quotes.length() - matched - different).put("discrepancies", discrepancies);
            UsDailyWorker.writeSnapshot(new AtomicFile(new File(directory, "jpx-intraday-pm-reconciliation.json")), audit);
            log(context, JAPAN, "Stockdio後場速報とJPX公式照合 · 一致 " + matched + " · 差異 " + different);
        } catch (Exception unavailable) {
            log(context, JAPAN, "後場速報の照合保留 · " + unavailable.getClass().getSimpleName());
        }
    }

    static String jpxPriceDifference(LocalTime time, BigDecimal sample, BigDecimal official) {
        if (time.isBefore(LocalTime.of(15, 30))) return "trade_before_close";
        double value = official.doubleValue();
        if (Double.isFinite(value) && value > 0 && sample.subtract(official).abs()
                .compareTo(BigDecimal.valueOf(2 * Math.ulp(value))) <= 0)
            return "numeric_representation_candidate";
        return "closing_timestamp_price_difference";
    }

    static Set<String> jpReceipts(SharedPreferences state, LocalDate day) {
        return day.toString().equals(state.getString("intraday-jpx-sent-day", ""))
                ? state.getStringSet("intraday-jpx-sent", Set.of()) : Set.of();
    }

    private static AtomicFile japanFile(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), JP_MORNING));
    }

    private static JpxDailyCheck.Report cachedOfficial(Context context, LocalDate day, JpxStockUniverse scope)
            throws java.io.IOException {
        var cache = new AtomicFile(new File(context.getNoBackupFilesDir(), android.os.Build.VERSION.SDK_INT >= 35
                ? "jpx-report-quotes-v1.json" : "jpx-report-compatible-v1.json"));
        var saved = JpxQuoteCache.read(cache).optJSONObject(day.toString());
        var parsed = JpxQuoteCache.restoreHistorical(saved, day, scope);
        if (parsed != null) return JpxWatchWorker.officialAfternoon(parsed);
        // If today's listing digest differs or the cache was never written, use
        // the verified official report for the exact preceding trading session.
        var official = JpxDailyCheck.outcomeReport(context, day, scope.codes());
        return official == null ? null : JpxWatchWorker.officialAfternoon(official);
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

    private boolean runUs(Context context, SharedPreferences state, Instant now) throws Exception {
        var local = now.atZone(IntradayMarketData.NEW_YORK);
        var day = local.toLocalDate();
        var open = day.atTime(9, 30).atZone(IntradayMarketData.NEW_YORK).toInstant();
        var close = day.atTime(IntradayMarketData.usClose(day)).atZone(IntradayMarketData.NEW_YORK).toInstant();
        if (!UsDailyCloses.tradingDay(day) || !now.isAfter(open.plusSeconds(300))
                || now.isAfter(close.plusSeconds(5400))) return true;
        if (!state.getBoolean("alpaca-intraday-enabled", true)
                || now.toEpochMilli() - state.getLong("intraday-us-last-complete", 0)
                        < TimeUnit.MINUTES.toMillis(US_INTERVAL - 5)) return true;
        String id = EdinetCredentials.load(context, IntradayMarketData.ALPACA_ID);
        String secret = EdinetCredentials.load(context, IntradayMarketData.ALPACA_SECRET);
        if (id.isEmpty() || secret.isEmpty()) return true;
        var scope = UsListingHistory.retainedScope(context.getNoBackupFilesDir(),
                UsDailyCloses.onOrBeforeTradingDay(day.minusDays(1)));
        if (scope == null || scope.symbols().isEmpty() || scope.day().isAfter(day)) { log(context, "us", "上場一覧待ち"); return true; }
        var symbols = new ArrayList<>(scope.symbols());
        Collections.sort(symbols);
        var end = Instant.ofEpochSecond(Math.min(close.getEpochSecond(), now.getEpochSecond() / 300 * 300));
        var session = day + "-" + scope.day() + "-" + Integer.toHexString(symbols.hashCode());
        if (!session.equals(state.getString("intraday-us-session", ""))) {
            var edit = state.edit().putString("intraday-us-session", session)
                    .remove("intraday-us-sent").remove("intraday-us-value-sent").remove("intraday-us-pending").remove("intraday-us-next-batch");
            for (String k : state.getAll().keySet()) if (k.startsWith("intraday-us-cursor-")) edit.remove(k);
            if (!edit.commit()) throw new java.io.IOException("Intraday checkpoint");
        }
        int requests = 0, incomplete = 0;
        var noBars = new TreeSet<String>();
        var invalidBars = new TreeSet<String>();
        var observed = new HashMap<String, Instant>();
        int unfinishedSymbols = 0;
        var coverage = new JSONArray();
        String failure = "";
        var pending = new JSONObject(state.getString("intraday-us-pending", "{}"));
        var sent = new HashSet<>(state.getStringSet("intraday-us-sent", Set.of()));
        var valuations = new JSONObject(pending.toString());
        int batches = (symbols.size() + 99) / 100;
        int first = Math.floorMod(state.getInt("intraday-us-next-batch", 0), batches);
        long deadline = android.os.SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(7);
        try {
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
                var expected = previous == 0 ? open : Instant.ofEpochSecond(previous);
                if (start.isAfter(expected))
                    coverage.put(coverageGap(offset, batch.size(), expected, start, "outside_backfill_window"));
                var attempt = coverageGap(offset, batch.size(), start, end, "interrupted_or_incomplete");
                coverage.put(attempt);
                var page = "";
                var peaks = new HashMap<String, Double>();
                var sample = new HashMap<String, Instant>();
                var returned = new HashSet<String>();
                var group = new TreeMap<String, Move>();
                do {
                    var payload = IntradayMarketData.bars(batch, start, end, page, id, secret);
                    requests++;
                    var bars = payload.getJSONObject("bars");
                    for (String symbol : batch) {
                        var rows = bars.optJSONArray(symbol);
                        if (rows == null || rows.length() == 0) continue;
                        returned.add(symbol);
                        for (int i = 0; i < rows.length(); i++) {
                            var bar = rows.optJSONObject(i);
                            if (bar == null) continue;
                            Instant time;
                            try {
                                time = Instant.parse(bar.optString("t"));
                            } catch (java.time.format.DateTimeParseException invalidTime) {
                                continue;
                            }
                            if (time.isBefore(start) || !time.isBefore(end)) continue;
                            double opening = bar.optDouble("o"), high = bar.optDouble("h"), low = bar.optDouble("l");
                            if (!Double.isFinite(opening) || !Double.isFinite(high) || !Double.isFinite(low)
                                    || low <= 0 || opening < low || high < opening) continue;
                            sample.merge(symbol, time, (a, b) -> a.isAfter(b) ? a : b);
                            double peak = Math.max(opening, peaks.getOrDefault(symbol, opening));
                            int level = dropLevel(peak, low);
                            if (level > 0 && time.getEpochSecond() >= previous - 300) {
                                double price = bar.optDouble("c");
                                var move = new Move(level, time, Double.isFinite(price) && price >= low && price <= high
                                        ? price : 0, opening, (1 - low / peak) * 100);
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
                observed.putAll(sample);
                for (String symbol : batch) {
                    if (!returned.contains(symbol)) noBars.add(symbol);
                    else if (!sample.containsKey(symbol)) invalidBars.add(symbol);
                }
                if (ScanWorker.notificationsRequested(context)) {
                    for (var item : group.entrySet()) {
                        String symbol = item.getKey();
                        var move = item.getValue();
                        var event = new JSONArray().put(move.level).put(move.time.toString()).put(move.price)
                                .put(move.opening).put(Instant.now().toString()).put(move.declinePercent);
                        valuations.put(symbol, event);
                        boolean duplicate = false;
                        for (int rank = move.level; rank <= 3; rank++)
                            duplicate |= sent.contains(symbol + ":" + rank);
                        var queued = pending.optJSONArray(symbol);
                        if (!duplicate && (queued == null || queued.getInt(0) < move.level))
                            pending.put(symbol, event);
                    }
                }
                if (!state.edit().putString("intraday-us-pending", pending.toString())
                        .putInt("intraday-us-next-batch", (index + 1) % batches)
                        .putLong(cursor, end.getEpochSecond()).commit()) throw new java.io.IOException("Intraday checkpoint");
                attempt.put("reason", "complete").put("observed", sample.size());
            }
        } catch (Exception interrupted) {
            failure = interrupted instanceof IntradayMarketData.HttpFailure http
                    ? "http_" + http.code : interrupted.getClass().getSimpleName();
            throw interrupted;
        } finally {
            // Cursor gaps include batches skipped because of the request/deadline limit.
            var uncollected = new JSONArray();
            for (int offset = 0; offset < symbols.size(); offset += 100) {
                long cursor = state.getLong("intraday-us-cursor-" + offset, 0);
                var from = cursor == 0 ? open : Instant.ofEpochSecond(cursor);
                if (from.isBefore(end)) {
                    int missing = Math.min(100, symbols.size() - offset);
                    unfinishedSymbols += missing;
                    uncollected.put(coverageGap(offset, missing, from, end, "cursor_behind"));
                }
            }
            publishUsDiagnostics(context, session, scope.day(), now, symbols, observed, noBars, invalidBars,
                    coverage, uncollected, pending, failure);
            if (uncollected.length() == 0 && !stopped())
                state.edit().putLong("intraday-us-last-complete", now.toEpochMilli()).apply();
        }
        long late = 0;
        var messages = new ArrayList<String>();
        var issuerNames = pending.length() == 0 ? Map.<String, String>of() : UsCompanyNames.read(context);
        var keys = pending.keys();
        while (keys.hasNext()) {
            String symbol = keys.next();
            var datum = pending.getJSONArray(symbol);
            long minutes = Duration.between(Instant.parse(datum.getString(1)), now).toMinutes();
            if (minutes > 120) late++;
            String change = datum.length() > 5 ? String.format(Locale.ROOT, " · −%.1f%%", datum.optDouble(5)) : "";
            messages.add(UsCompanyNames.decorate(symbol + change + " · 段階" + datum.getInt(0), issuerNames)
                    + " · 同一バッチ内の先行足高値または当該足始値→安値 · 足の鮮度 " + minutes + "分");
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
        if (!stopped() && alerts && valuations.length() != 0) {
            try {
                IntradayUsValuation.notifyPromotions(context, state, day, valuations, this::stopped, US_VALUE_NOTICE);
            } catch (Exception unavailable) {
                log(context, "us", "財務再評価を保留 · " + unavailable.getClass().getSimpleName());
            }
        }
        log(context, "us", "Alpaca IEX · 取得処理完了 · 対象 " + symbols.size() + " · 観測 " + observed.size()
                + " · 急落判定 " + observed.size() + "銘柄 · 通知対象 " + messages.size() + "銘柄 · Android投稿 " + (posted ? 1 : 0)
                + "件 · 取得対象末尾UTC " + end + " · 末尾から " + Duration.between(end, Instant.now()).toMinutes() + "分"
                + " · 照会 " + requests + " · 未完了バッチ " + incomplete + " · 未回収 " + unfinishedSymbols
                + "銘柄 · 120分超 " + late);
        return unfinishedSymbols == 0 || stopped() || !usWindow(Instant.now());
    }

    private record Move(int level, Instant time, double price, double opening, double declinePercent) {}

    private static JSONObject coverageGap(int offset, int symbols, Instant from, Instant until, String reason)
            throws org.json.JSONException {
        return new JSONObject().put("batch_offset", offset).put("symbols", symbols)
                .put("from_utc", from).put("until_utc", until).put("reason", reason);
    }

    private static void publishUsDiagnostics(Context context, String session, LocalDate listingDay, Instant now, List<String> scope,
            Map<String, Instant> observed, Set<String> noBars, Set<String> invalidBars, JSONArray coverage, JSONArray uncollected,
            JSONObject pending, String failure) {
        try {
            var file = new AtomicFile(new File(context.getNoBackupFilesDir(), US_DIAGNOSTICS));
            var prior = DevelopmentDiagnostics.read(context.getNoBackupFilesDir(), US_DIAGNOSTICS, US_DIAGNOSTICS_LIMIT);
            var unique = new TreeSet<>(observed.keySet());
            var lastSeen = new JSONObject();
            var runs = new JSONArray();
            long maxRunGap = 0, maxBarGap = 0;
            if (prior != null) {
                var old = prior.getJSONArray("runs");
                if (session.equals(prior.optString("session"))) {
                    maxRunGap = prior.optLong("max_run_start_interval_seconds");
                    maxBarGap = prior.optLong("max_symbol_bar_interval_seconds");
                    Instant lastStart = null;
                    for (int i = 0; i < old.length(); i++) {
                        var start = Instant.parse(old.getJSONObject(i).getString("started_utc"));
                        if (lastStart != null) maxRunGap = Math.max(maxRunGap, Duration.between(lastStart, start).getSeconds());
                        lastStart = start;
                    }
                    if (lastStart != null) maxRunGap = Math.max(maxRunGap, Duration.between(lastStart, now).getSeconds());
                    for (int i = Math.max(0, old.length() - 7); i < old.length(); i++) runs.put(old.get(i));
                    var savedTimes = prior.optJSONObject("observation_by_symbol");
                    if (savedTimes != null) lastSeen = savedTimes;
                    var saved = prior.getJSONArray("session_observed_symbols");
                    for (int i = 0; i < saved.length(); i++) unique.add(saved.getString(i));
                }
            }
            int within120 = 0;
            for (var item : observed.entrySet()) {
                String symbol = item.getKey();
                var time = item.getValue();
                var before = lastSeen.optJSONObject(symbol);
                var stats = new JSONObject().put("last_bar_utc", time.toString());
                if (before != null) {
                    var old = Instant.parse(before.getString("last_bar_utc"));
                    if (!time.isAfter(old)) continue;
                    long gap = Duration.between(old, time).getSeconds();
                    long maximum = Math.max(gap, before.optLong("max_observation_interval_seconds",
                            before.optLong("prior_observation_interval_seconds")));
                    stats.put("prior_observation_interval_seconds", gap).put("max_observation_interval_seconds", maximum);
                    maxBarGap = Math.max(maxBarGap, maximum);
                }
                lastSeen.put(symbol, stats);
            }
            Instant measuredAt = Instant.now();
            for (var it = lastSeen.keys(); it.hasNext();) {
                var row = lastSeen.getJSONObject(it.next());
                long age = Duration.between(Instant.parse(row.getString("last_bar_utc")), measuredAt).getSeconds();
                row.put("bar_age_seconds", age);
                if (age >= 0 && age <= 7200) within120++;
            }
            var targets = new JSONArray();
            Instant detected = Instant.now();
            for (var it = pending.keys(); it.hasNext();) {
                String symbol = it.next();
                var bar = pending.getJSONArray(symbol);
                var time = Instant.parse(bar.getString(1));
                var firstDetected = Instant.parse(bar.optString(4, detected.toString()));
                targets.put(new JSONObject().put("symbol", symbol).put("level", bar.getInt(0))
                        .put("first_detected_utc", firstDetected)
                        .put("detection_delay_seconds", Duration.between(time, firstDetected).getSeconds())
                        .put("bar_utc", time).put("drop_percent", bar.opt(5)).put("age_at_run_seconds", Duration.between(time, now).getSeconds())
                        .put("delay_until_processing_seconds", Duration.between(time, detected).getSeconds()));
            }
            runs.put(new JSONObject().put("started_utc", now).put("processed_utc", detected)
                    .put("scope", scope.size()).put("observed", observed.size())
                    .put("provider_returned_no_bars", noBars.size()).put("no_bar_symbols", new JSONArray(noBars))
                    .put("returned_without_usable_bar", invalidBars.size())
                    .put("unusable_bar_symbols", new JSONArray(invalidBars))
                    .put("notification_targets", targets).put("batch_coverage", coverage)
                    .put("uncollected", uncollected).put("failure", failure));
            var exchanges = UsListingHistory.sessionExchanges(context.getNoBackupFilesDir(), listingDay);
            var missing = missingObservations(scope, unique, exchanges, runs);
            UsDailyWorker.writeSnapshot(file, new JSONObject().put("session", session)
                    .put("scope_symbols", new JSONArray(scope)).put("observation_by_symbol", lastSeen)
                    .put("feed", "iex").put("measurement_utc", measuredAt)
                    .put("max_run_start_interval_seconds", maxRunGap).put("max_symbol_bar_interval_seconds", maxBarGap)
                    .put("observed_within_120_minutes", within120)
                    .put("observed_within_120_minutes_percent", within120 * 100.0 / scope.size())
                    .put("session_monitoring_percent", unique.size() * 100.0 / scope.size())
                    .put("session_observed_count", unique.size()).put("session_observed_symbols", new JSONArray(unique))
                    .put("listing_date", listingDay.toString()).put("unobserved_breakdown", missing)
                    .put("runs", runs));
        } catch (Exception unavailable) {
            log(context, "us", "監視診断の保存を保留 · " + unavailable.getClass().getSimpleName());
        }
    }

    static JSONObject missingObservations(List<String> scope, Set<String> observed, Map<String,String> exchanges,
                                          JSONArray runs) throws org.json.JSONException {
        Set<String> alwaysAbsent = null;
        var invalid = new HashSet<String>();
        int completed = 0;
        for (int i = 0; i < runs.length(); i++) {
            var run = runs.getJSONObject(i);
            var holes = run.optJSONArray("uncollected");
            if (!run.optString("failure").isEmpty() || holes == null || holes.length() > 0) continue;
            var noBars = run.optJSONArray("no_bar_symbols");
            if (noBars == null) continue;
            var absent = new HashSet<String>();
            for (int index = 0; index < noBars.length(); index++) absent.add(noBars.getString(index));
            if (alwaysAbsent == null) alwaysAbsent = absent;
            else alwaysAbsent.retainAll(absent);
            var bad = run.optJSONArray("unusable_bar_symbols");
            if (bad != null) for (int index = 0; index < bad.length(); index++) invalid.add(bad.getString(index));
            completed++;
        }
        var reasons = new java.util.TreeMap<String, Integer>();
        var listing = new java.util.TreeMap<String, Integer>();
        var rows = new JSONObject();
        for (String symbol : scope) {
            if (observed.contains(symbol)) continue;
            String outcome = alwaysAbsent != null && alwaysAbsent.contains(symbol) ? "no_bar_in_all_retained_complete_runs"
                    : invalid.contains(symbol) ? "returned_unusable_bar" : "incomplete_or_unclassified";
            String exchange = exchanges.getOrDefault(symbol, "unconfirmed");
            rows.put(symbol, new JSONArray().put(outcome).put(exchange));
            reasons.merge(outcome, 1, Integer::sum);
            listing.merge(exchange, 1, Integer::sum);
        }
        return new JSONObject().put("complete_runs_retained", completed).put("by_outcome", new JSONObject(reasons))
                .put("by_listing_exchange", new JSONObject(listing)).put("symbols", rows);
    }

    private static boolean postRapid(Context context, int id, String title, List<String> rows) {
        return rows.isEmpty() || MarketNetwork.allowed() && ScanWorker.postNotification(context, id,
                title + " " + rows.size() + "件", "価格変動の参考通知\n"
                        + rows.stream().limit(20).collect(java.util.stream.Collectors.joining("\n")));
    }

    private static void log(Context context, String market, String message) {
        DiagnosticLog.record(context, JAPAN.equals(market) ? DiagnosticLog.Area.JPX : DiagnosticLog.Area.US_CLOSE, message);
    }
}
