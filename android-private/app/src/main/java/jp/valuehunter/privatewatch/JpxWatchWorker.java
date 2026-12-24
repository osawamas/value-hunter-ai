package jp.valuehunter.privatewatch;

import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.Html;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class JpxWatchWorker extends Worker {
    static final String WORK = "jpx-daily-watch";
    static final String MANUAL = "jpx-daily-check-now";
    private static final String FINANCE = "jpx-annual-finance";
    private static final String FINANCE_PASS = "jpx_finance_pass";
    private static final String PERIODIC_FINANCE = "jpx_periodic_finance";
    private static final String TOKEN = "jpx_watch_token";
    private static final String BASELINE = "jpx_watch_baseline";
    private static final String LATEST = "jpx_watch_latest";
    private static final String VERIFIED_CLOSE = "jpx_watch_verified_close";
    private static final String PROCESSED = "jpx_watch_processed";
    private static final String ALERTED = "jpx_watch_alerted";
    private static final String PENDING = "jpx_watch_pending";
    private static final String CHECKED_AT = "jpx_watch_checked_at";
    private static final String OUTCOME = "jpx_watch_outcome";
    static JSONObject pendingCounts(SharedPreferences state) throws JSONException {
        var pending = new JSONArray(state.getString(PENDING, "[]"));
        var days = new java.util.TreeMap<String, Integer>();
        int queuedSecurities = 0;
        for (int index = 0; index < pending.length(); index++) {
            var entry = pending.optJSONObject(index);
            String day = entry == null ? "" : entry.optString("day");
            if (!day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) day = "unknown";
            days.merge(day, 1, Integer::sum);
            var codes = entry == null ? null : entry.optJSONArray("codes");
            if (codes != null) queuedSecurities += codes.length();
        }
        return new JSONObject().put("queued_alerts", pending.length())
                .put("queued_security_entries", queuedSecurities).put("by_day", new JSONObject(days));
    }

    private static final String FINANCE_PENDING = "jpx_finance_pending";
    private static final DateTimeFormatter JAPAN_TIME = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.JAPAN)
            .withZone(ZoneId.of("Asia/Tokyo"));
    static final String STATUS = "jpx_watch_status";
    private static final int NOTIFICATION_ID = 5;
    private static final int PRICE_NOTIFICATION_ID = 7;
    private static final int RAPID_NOTIFICATION_ID = 9;
    private static final BigDecimal RAPID_THRESHOLD = BigDecimal.valueOf(8);
    private static final String PRICE_ALERT_PREFIX = "price-budget:";
    private static final Object STATE_LOCK = new Object();
    private static final java.util.concurrent.locks.ReentrantLock CHECK_LOCK = new java.util.concurrent.locks.ReentrantLock();

    @FunctionalInterface
    interface ComparisonLoader {
        JpxDailyCheck.Comparison load(Context context, String processedKey, String rightsRevision) throws IOException;
    }

    @FunctionalInterface
    interface AlertSender {
        boolean post(Context context, int id, String title, String detail);
    }

    private final ComparisonLoader comparisons;
    private final Function<Context, JpxShareRights.Selection> rights;
    private final AlertSender alerts;
    private final boolean automaticFinance;
    private final java.util.function.Supplier<LocalDate> expectedDay;

    public JpxWatchWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        this(context, parameters, (app, key, revision) -> JpxDailyCheck.checkWatch(app, key, revision),
                JpxShareRights::refresh, ScanWorker::postNotification, true, () -> JpxTradingDays.expected(Instant.now()));
    }

    JpxWatchWorker(Context context, WorkerParameters parameters, ComparisonLoader comparisons,
                   Function<Context, JpxShareRights.Selection> rights, AlertSender alerts) {
        this(context, parameters, comparisons, rights, alerts, false, () -> null);
    }

    JpxWatchWorker(Context context, WorkerParameters parameters, ComparisonLoader comparisons,
                   Function<Context, JpxShareRights.Selection> rights, AlertSender alerts,
                   java.util.function.Supplier<LocalDate> expectedDay) {
        this(context, parameters, comparisons, rights, alerts, false, expectedDay);
    }

    private JpxWatchWorker(Context context, WorkerParameters parameters, ComparisonLoader comparisons,
                           Function<Context, JpxShareRights.Selection> rights, AlertSender alerts,
                           boolean automaticFinance, java.util.function.Supplier<LocalDate> expectedDay) {
        super(context, parameters);
        this.comparisons = comparisons;
        this.rights = rights;
        this.alerts = alerts;
        this.automaticFinance = automaticFinance;
        this.expectedDay = expectedDay;
    }

    static boolean enabled(Context context) {
        return !ScanWorker.prefs(context).getString(TOKEN, "").isEmpty();
    }

    static void setEnabled(Context context, boolean enabled) {
        if (enabled && !MarketNetwork.requested()) return;
        synchronized (STATE_LOCK) {
            var state = ScanWorker.prefs(context);
            var work = WorkManager.getInstance(context);
            if (enabled) {
                if (!enabled(context)) {
                    state.edit().putString(TOKEN, UUID.randomUUID().toString())
                            .putString(STATUS, "東証日報の確認を予約した").apply();
                }
                var request = new PeriodicWorkRequest.Builder(JpxWatchWorker.class, 6, TimeUnit.HOURS)
                        .setConstraints(connected()).build();
                work.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request);
                DiagnosticLog.requested(context, DiagnosticLog.Area.JPX, "日報・財務の定期更新");
                scheduleFinance(work, 0);
            } else {
                var reset = state.edit().remove(TOKEN).remove(BASELINE).remove(LATEST).remove(VERIFIED_CLOSE).remove(ALERTED).remove(PROCESSED)
                        .remove(STATUS).remove(CHECKED_AT).remove(OUTCOME).remove(PENDING).remove(FINANCE_PENDING).remove(MarketUpdate.JPX.lastUpdate);
                MarketFreshness.JPX.clear(reset);
                MarketCoverage.JPX.clear(reset);
                reset.apply();
                work.cancelUniqueWork(WORK);
                work.cancelUniqueWork(MANUAL);
                work.cancelUniqueWork("jpx-initial-coverage");
                work.cancelUniqueWork(FINANCE);
                work.cancelUniqueWork(EdinetBackgroundWorker.WORK);
                var notifications = context.getSystemService(NotificationManager.class);
                notifications.cancel(NOTIFICATION_ID);
                notifications.cancel(PRICE_NOTIFICATION_ID);
                notifications.cancel(RAPID_NOTIFICATION_ID);
            }
        }
    }

    /** Bootstrap persists independently of the Activity and respects WorkManager network constraints. */
    static void ensureInitialCheck(Context context) {
        synchronized (STATE_LOCK) {
            if (!MarketNetwork.requested() || !enabled(context)
                    || MarketCoverage.JPX.available(ScanWorker.prefs(context))) return;
            var request = new OneTimeWorkRequest.Builder(JpxWatchWorker.class)
                    .setConstraints(connected()).setInputData(new Data.Builder().putBoolean("initial_coverage", true).build()).build();
            WorkManager.getInstance(context).enqueueUniqueWork("jpx-initial-coverage", ExistingWorkPolicy.KEEP, request);
        }
    }

    static boolean checkNow(Context context) {
        synchronized (STATE_LOCK) {
            if (!MarketNetwork.allowed() || !enabled(context)) return false;
            var request = new OneTimeWorkRequest.Builder(JpxWatchWorker.class)
                    .setConstraints(connected()).setInputData(financePass()).build();
            WorkManager.getInstance(context).enqueueUniqueWork(MANUAL, ExistingWorkPolicy.KEEP, request);
            DiagnosticLog.requested(context, DiagnosticLog.Area.JPX, "追加の更新");
            return true;
        }
    }

    private static Data financePass() {
        return new Data.Builder().putBoolean(FINANCE_PASS, true).build();
    }

    private static void scheduleFinance(WorkManager work, long nextStart) {
        if (!MarketNetwork.requested()) return;
        var request = new PeriodicWorkRequest.Builder(JpxWatchWorker.class, 30, TimeUnit.MINUTES)
                .setConstraints(connected()).setInitialDelay(30, TimeUnit.MINUTES)
                .setInputData(new Data.Builder().putBoolean(FINANCE_PASS, true)
                        .putBoolean(PERIODIC_FINANCE, true).build());
        if (nextStart > 0) request.setNextScheduleTimeOverride(nextStart);
        var policy = nextStart > 0 ? ExistingPeriodicWorkPolicy.UPDATE : ExistingPeriodicWorkPolicy.KEEP;
        work.enqueueUniquePeriodicWork(FINANCE, policy, request.build());
    }

    static long nextFinanceStart(long completed, boolean financePass, boolean periodicFinance,
                                 JpxAutomaticFinance.Batch batch) {
        if (financePass && !periodicFinance) return 0;
        if (batch.archiveResumeAt() > completed) return batch.archiveResumeAt();
        return batch.continueInitial() ? completed + TimeUnit.MINUTES.toMillis(15) : 0;
    }

    private static Constraints connected() {
        return MarketNetwork.constraints(NetworkType.CONNECTED);
    }

    private long networkGeneration;

    private boolean networkStopped() {
        return isStopped() || MarketNetwork.interrupted(networkGeneration);
    }

    private Result paused() {
        return MarketNetwork.pausedWork(networkGeneration);
    }

    @NonNull @Override public Result doWork() {
        var area = DiagnosticLog.Area.JPX;
        return DiagnosticLog.work(getApplicationContext(), area, getRunAttemptCount(), () -> {
            try {
                return runUpdate();
            } catch (RuntimeException failure) {
                if (!automaticFinance || !getInputData().getBoolean(FINANCE_PASS, false)) throw failure;
                DiagnosticLog.recordError(getApplicationContext(), area, "財務更新の実行例外・再試行", failure);
                return networkStopped() ? paused() : Result.retry();
            }
        });
    }

    private Result runUpdate() {
        if (!CHECK_LOCK.tryLock()) {
            DiagnosticLog.record(getApplicationContext(), DiagnosticLog.Area.JPX, "先行する東証更新が実行中 · 再試行");
            return Result.retry();
        }
        long started = android.os.SystemClock.elapsedRealtime();
        try {
            networkGeneration = MarketNetwork.generation();
            if (networkStopped()) return paused();
            if (getInputData().getBoolean("initial_coverage", false)
                    && MarketCoverage.JPX.available(ScanWorker.prefs(getApplicationContext()))) {
                stage("初回ジョブを省略 · 別ジョブが集計済み", started);
                return Result.success();
            }
            MarketUpdate.JPX.started();
            try {
                var result = check();
                var context = getApplicationContext();
                if (automaticFinance && !getInputData().getBoolean(PERIODIC_FINANCE, false)
                        && Result.success().equals(result) && !networkStopped() && enabled(context)) {
                    var day = dateOrNull(ScanWorker.prefs(context).getString(LATEST, ""));
                    JpxAlertOutcomes.update(context, day, this::networkStopped);
                }
                return result;
            } finally {
                MarketUpdate.JPX.finished();
            }
        } finally {
            CHECK_LOCK.unlock();
            if (automaticFinance) stage(isStopped()
                    ? "処理枠を解放 · WorkManager停止理由 " + getStopReason()
                    : MarketNetwork.interrupted(networkGeneration)
                            ? "処理枠を解放 · 通信条件が変更" : "処理枠を解放", started);
        }
    }

    private void stage(String message, long started) {
        DiagnosticLog.record(getApplicationContext(), DiagnosticLog.Area.JPX, message
                + " · " + (android.os.SystemClock.elapsedRealtime() - started) + "ms");
    }

    private Result check() {
        if (networkStopped()) return paused();
        var context = getApplicationContext();
        var state = ScanWorker.prefs(context);
        String token = state.getString(TOKEN, "");
        if (token.isEmpty()) return Result.success();
        AlertOutcomes.recoverDeferred(context, AlertOutcomes.Market.JPX);

        LocalDate expected = expectedDay.get();
        long started = android.os.SystemClock.elapsedRealtime();
        String step = "通知保留確認";
        try {
            boolean financePass = getInputData().getBoolean(FINANCE_PASS, false);
            if (!financePass) {
                synchronized (STATE_LOCK) {
                    if (!token.equals(state.getString(TOKEN, ""))) return Result.success();
                    Result waiting = deliverPending(context, state, pendingAlerts(state), expected,
                            dateOrNull(state.getString(VERIFIED_CLOSE, "")));
                    if (waiting != null) return waiting;
                }
            }
            step = "株式異動資料";
            if (automaticFinance) stage(step + "を確認開始", started);
            var evidence = rights.apply(context);
            if (automaticFinance) stage(evidence.status(), started);
            var rapidEvidence = automaticFinance ? JpxRapidEvidence.refresh() : JpxRapidEvidence.unavailable();
            String revision = automaticFinance ? evidence.revision() + "|" + rapidEvidence.revision() : evidence.revision();
            if (networkStopped()) return paused();
            String processedKey = ScanWorker.alertsEnabled(context) ? state.getString(PROCESSED, "") : "";
            if ((automaticFinance && getInputData().getBoolean(FINANCE_PASS, false))
                    || !state.contains(ValueAlertPreview.Market.JPX.key)) processedKey = "";
            step = "日報取得・PDF解析";
            if (automaticFinance) stage(step + "を開始", started);
            JpxDailyCheck.Comparison comparison;
            Instant collected;
            long reportBytes;
            try (var meter = new MarketNetwork.ResponseMeter()) {
                comparison = comparisons.load(context, processedKey, revision);
                collected = Instant.now();
                reportBytes = meter.bytes;
            }
            if (automaticFinance && comparison != null) {
                var afternoon = officialAfternoon(comparison.latest());
                if (afternoon.quotes().isEmpty()) {
                    synchronized (STATE_LOCK) {
                        return retryReport(state, "東証後場終値の公開を待機", MarketFreshness.Phase.PUBLICATION,
                                comparison.latest().date());
                    }
                }
                comparison = new JpxDailyCheck.Comparison(afternoon,
                        comparison.previous() == null ? null : officialAfternoon(comparison.previous()),
                        comparison.comparisonFailed());
            }
            if (automaticFinance && comparison != null) {
                stage("日報確認 " + comparison.latest().date() + " · 確認対象 " + expected + " · 価格行 "
                        + comparison.latest().quotes().size() + "件", started);
                if (expected != null && comparison.latest().date().isBefore(expected))
                    stage("対象日の公式日報が未確認 · 提供元の初回公開時刻は不明", started);
                if (comparison.latest().date().equals(expected) && reportBytes > 0
                        && !expected.toString().equals(state.getString("jpx-first-body-day", ""))) {
                    state.edit().putString("jpx-first-body-day", expected.toString()).apply();
                    stage("対象日公式日報の本文取得を端末で確認 · " + collected, started);
                }
            }
            if (networkStopped()) return paused();
            if (comparison != null) {
                synchronized (STATE_LOCK) {
                    if (!token.equals(state.getString(TOKEN, ""))) return Result.success();
                    var recorded = dateOrNull(state.getString(LATEST, ""));
                    if (recorded != null && comparison.latest().date().isBefore(recorded)) {
                        recordCheck(state.edit(), "取得した日報が保存済みより古いため、前回の判定を保持").apply();
                        return Result.success();
                    }
                }
            }
            step = "財務取得・株数照合";
            if (automaticFinance && comparison != null) stage(step + (financePass ? "を開始" : " · 保存済み財務で先行集計"), started);
            if (automaticFinance && comparison != null) JpxAutomaticFinance.refreshPublishedFinance(context, this::networkStopped);
            var finance = !automaticFinance || comparison == null ? JpxAutomaticFinance.Batch.empty()
                    : financePass ? JpxAutomaticFinance.refresh(context, comparison, evidence.rights(), this::networkStopped)
                    : JpxAutomaticFinance.reconcileCached(context, comparison.latest(), this::networkStopped);
            if (automaticFinance && comparison != null) stage("照合用財務 " + finance.entries().size() + "件 · TDnet確認済み日 "
                    + new java.util.TreeSet<>(finance.updates().keySet()), started);
            if (automaticFinance && financePass && comparison != null && !networkStopped()) {
                // Optional EDINET evidence job; never blocks the normal valuation or notifications.
                try {
                    var wanted = new java.util.HashSet<String>();
                    for (var item : finance.entries().entrySet()) {
                        if (item.getValue().annual() == null && comparison.latest().close(item.getKey()) != null)
                            wanted.add(item.getKey());
                    }
                    var closes = new java.util.HashSet<String>();
                    for (String code : wanted) {
                        var close = comparison.latest().close(code);
                        if (close != null) closes.add(code + "=" + close.toPlainString());
                    }
                    EdinetBackgroundWorker.enqueue(context, comparison.latest().date(), wanted,
                            comparison.latest().edition(), closes);
                } catch (RuntimeException unavailable) {
                    DiagnosticLog.record(context, DiagnosticLog.Area.JPX, "EDINET補完予約を保留");
                }
            }
            step = "割安判定・集計・保存";
            synchronized (STATE_LOCK) {
                if (networkStopped()) return paused();
                if (!token.equals(state.getString(TOKEN, ""))) return Result.success();
                if (comparison == null) {
                    var edit = recordCheck(state.edit(), "日報と照合資料の版に変更なし · PDFの再取得を省略");
                    LocalDate last = dateOrNull(state.getString(LATEST, ""));
                    if (expected != null && (last == null || last.isBefore(expected))) {
                        MarketFreshness.JPX.waiting(edit, MarketFreshness.Phase.PUBLICATION, expected);
                    } else if (MarketFreshness.JPX.phase(state) == MarketFreshness.Phase.PUBLICATION
                            || MarketFreshness.JPX.phase(state) == MarketFreshness.Phase.ERROR
                            || MarketFreshness.JPX.phase(state) == MarketFreshness.Phase.NEXT_CHECK) {
                        var phase = state.getBoolean(FINANCE_PENDING, false) ? MarketFreshness.Phase.FINANCE : null;
                        MarketFreshness.JPX.waiting(edit, phase, last);
                    }
                    MarketUpdate.JPX.completed(edit).apply();
                    return Result.success();
                }
                var screen = comparison.screen(evidence.rights(), finance);
                if (automaticFinance) stage("割安判定可能 " + screen.assessed() + "銘柄", started);
                LocalDate date = comparison.latest().date();
                LocalDate verifiedClose = !comparison.latest().edition().isEmpty()
                        && JpxDailyCheck.hasUsableClose(comparison.latest().quotes(), comparison.latest().ambiguous()) ? date : null;
                var baseline = dateOrNull(state.getString(BASELINE, ""));
                var last = dateOrNull(state.getString(LATEST, ""));
                var priorDay = expected == null ? null : JpxTradingDays.onOrBefore(date.minusDays(1));
                if (comparison.previous() == null || (priorDay != null && !priorDay.equals(comparison.previous().date()))) {
                    var partial = new StringBuilder("比較用の日報を取得できなかった");
                    partial.append("\n").append(date).append("の当日判定");
                    comparison.appendCoverage(partial, screen.assessed(), "\n", finance);
                    appendCandidates(partial, screen);
                    var preview = state.edit();
                    if (verifiedClose != null) preview.putString(VERIFIED_CLOSE, verifiedClose.toString());
                    var meter = saveMeter(state, preview, comparison, screen, finance, evidence.rights(), JpxHistoryReference.load(getApplicationContext()));
                    recordAssessment(comparison, screen, meter, finance, null);
                    MarketCoverage.JPX.track(state, preview, coverage(comparison.latest(), screen,
                            automaticFinance ? JpxAutomaticFinance.failedAcquisitions(context) : Set.of(),
                            meter == null ? null : meter.rows()), true);
                    if (automaticFinance && state.getBoolean(ValueAlertPreview.LIVE, true)
                            && (last == null || !date.isBefore(last))
                            && (expected == null || !date.isBefore(expected) || verifiedClose != null
                                    && date.equals(JpxTradingDays.onOrBefore(expected.minusDays(1))))
                            && ScanWorker.alertsEnabled(context)) {
                        var pending = pendingAlerts(state);
                        var alerted = date.equals(last)
                                ? new HashSet<>(state.getStringSet(ALERTED, Set.of())) : new HashSet<String>();
                        queueMeterAlerts(state, pending, date, meter, null, alerted,
                                state.getLong(ScanWorker.ALERT_GENERATION, 0),
                                state.getLong(ScanWorker.FINANCIAL_ALERT_GENERATION, 0));
                        preview.putString(PENDING, pending.toString());
                        // Anchor successful receipts to this date even before a comparison is available.
                        if (!date.equals(last) && pending.length() > 0) {
                            preview.putString(LATEST, date.toString()).putStringSet(ALERTED, alerted);
                        }
                        if (!preview.commit()) return Result.retry();
                        var waiting = deliverPending(context, state, pending, expected, verifiedClose);
                        if (waiting != null) return waiting;
                    } else {
                        preview.apply();
                    }
                    if (automaticFinance) stage("当日分を保存 · 比較日待ち", started);
                    var phase = comparison.comparisonFailed() ? failedPhase() : MarketFreshness.Phase.COMPARISON;
                    return retryReport(state, partial.toString(), phase, priorDay != null ? priorDay : date);
                }
                var alerted = date.equals(last)
                        ? new HashSet<>(state.getStringSet(ALERTED, Set.of())) : new HashSet<String>();
                long alertGeneration = state.getLong(ScanWorker.ALERT_GENERATION, 0);
                long financialGeneration = state.getLong(ScanWorker.FINANCIAL_ALERT_GENERATION, 0);
                boolean notifyEnabled = ScanWorker.alertsEnabled(context);
                boolean useMeter = automaticFinance && state.getBoolean(ValueAlertPreview.LIVE, true);
                var added = notifyEnabled && !useMeter ? pending(baseline, last, date, screen.entered(), ValueAlertPreview.previouslyNotified(alerted))
                        : List.<JpxDailyCheck.Candidate>of();
                var priceOnly = comparison.priceOnly(screen);
                var budgetAdded = notifyEnabled && automaticFinance
                        ? pendingBudget(baseline, last, date, priceOnly.entered(), alerted)
                        : List.<PriceOnlyScreen.BudgetEntry>of();
                var exclusions = rapidEvidence.excluded(comparison.previous().date(), date);
                var rapid = rapidCandidates(comparison, screen, finance, exclusions);
                var rapidAdded = notifyEnabled ? pendingRapid(baseline, last, date, rapid, alerted)
                        : List.<PriceOnlyScreen.RapidMove>of();
                DiagnosticLog.record(context, DiagnosticLog.Area.ALERT, "東証の条件入り: 財務 "
                        + screen.entered().size() + "件・予算 " + priceOnly.entered().size() + "件・急変 "
                        + rapid.size() + "件 · 財務・予算・急変の比較通過 " + (added.size() + budgetAdded.size() + rapidAdded.size())
                        + "件" + (notifyEnabled ? "" : " · " + ScanWorker.alertBlockReason(context)));
                DiagnosticLog.record(context, DiagnosticLog.Area.JPX, "東証財務判定の内訳: 判定済み "
                        + screen.assessed() + "件・現在候補 " + screen.candidates().size()
                        + "件・比較保留 " + screen.held() + "件・自動財務確認 "
                        + finance.entries().size() + "/" + finance.budget() + "件"
                        + "・割安度通知方式 " + (useMeter ? "有効" : "無効"));
                var summary = new StringBuilder(date + " 東証日報を確認 · 比較保留 " + screen.held() + "銘柄");
                summary.append("\n比較日 ").append(comparison.previous().date());
                comparison.appendCoverage(summary, screen.assessed(), "\n", finance);
                appendCandidates(summary, screen);
                appendHolds(summary, screen);
                summary.append("\n財務または株価で一次判定 ")
                        .append(screen.assessed() + priceOnly.assessed());
                if (comparison.latest().universe() != null) {
                    summary.append(" / ").append(comparison.latest().universe().codes().size());
                }
                summary.append("銘柄");
                summary.append("\n株価だけで予算判定 ").append(priceOnly.assessed())
                        .append("銘柄 · 100株10万円以下に入った ").append(priceOnly.entered().size()).append("銘柄");
                if (!priceOnly.entered().isEmpty()) {
                    summary.append("\n予算入り ").append(String.join("、",
                            priceOnly.entered().stream().map(PriceOnlyScreen.BudgetEntry::code).collect(Collectors.toUnmodifiableList())));
                }
                if (automaticFinance) summary.append("\n株価急変（前日比±8%以上） ")
                        .append(exclusions == null ? "権利落ち資料の確認待ち" : rapid.size() + "銘柄");
                if (!ScanWorker.notificationsRequested(context)) summary.append("\n無音通知はオフ");
                else if (!notifyEnabled) summary.append("\n通知設定を確認");
                LocalDate savedBaseline = baseline == null || last == null ? date : baseline;
                var update = recordCheck(state.edit(), "日報を取得して再判定")
                        .putString(BASELINE, savedBaseline.toString())
                        .putString(LATEST, date.toString()).putStringSet(ALERTED, alerted)
                        .putString(STATUS, summary.toString());
                if (verifiedClose != null) update.putString(VERIFIED_CLOSE, verifiedClose.toString());
                boolean financePending = screen.assessed() == 0 || screen.held() > 0
                        || finance.entries().size() < finance.budget();
                update.putBoolean(FINANCE_PENDING, financePending);
                var phase = expected != null && date.isBefore(expected) ? MarketFreshness.Phase.PUBLICATION
                        : financePending ? MarketFreshness.Phase.FINANCE : null;
                MarketFreshness.JPX.waiting(update, phase, phase == MarketFreshness.Phase.PUBLICATION ? expected : date);
                var meter = saveMeter(state, update, comparison, screen, finance, evidence.rights(), JpxHistoryReference.load(getApplicationContext()));
                var coverage = coverage(comparison.latest(), screen,
                        automaticFinance ? JpxAutomaticFinance.failedAcquisitions(context) : Set.of(),
                        meter == null ? null : meter.rows());
                MarketCoverage.JPX.track(state, update, coverage, true);
                if (screen.assessed() > 0) {
                    String candidates = screen.candidates().stream().map(JpxDailyCheck.Candidate::summary)
                            .collect(Collectors.joining("\n"));
                    MarketFreshness.JPX.verified(update, date, screen.assessed(), screen.candidates().size(), candidates);
                }
                recordAssessment(comparison, screen, meter, finance, exclusions);
                var pending = pendingAlerts(state);
                queueAlerts(pending, date, added, budgetAdded, rapidAdded, alertGeneration, financialGeneration);
                if (useMeter && notifyEnabled) {
                    queueMeterAlerts(state, pending, date, meter,
                            baseline == null || date.equals(baseline) || meter == null ? null : meter.prior(),
                            alerted, alertGeneration, financialGeneration);
                }
                String processed = notifyEnabled ? comparison.processedKey(revision) : "";
                // Commit the alert payload with its comparison before attempting Android delivery.
                update.putString(PROCESSED, pending.length() == 0 ? processed : "")
                        .putString(PENDING, pending.toString());
                if (!MarketUpdate.JPX.completed(update).commit()) {
                    stage("集計保存に失敗 · 再試行", started);
                    return Result.retry();
                }
                if (automaticFinance) {
                    var close = date.atTime(15, 30).atZone(IntradayMarketData.TOKYO).toInstant();
                    stage("JPX後場 · 取得UTC " + collected + " · 終値 " + comparison.latest().quotes().size()
                            + "銘柄 · 厳格判定 " + screen.assessed() + "銘柄 · 引けから "
                            + java.time.Duration.between(close, collected).toMinutes()
                            + "分 · 日報受信本文 " + reportBytes + " B · 通知候補 " + pending.length() + "件", started);
                }
                if (!networkStopped()) IntradayWatchWorker.compareJapanAfternoon(context, comparison.latest());
                long nextFinance = nextFinanceStart(System.currentTimeMillis(),
                        getInputData().getBoolean(FINANCE_PASS, false),
                        getInputData().getBoolean(PERIODIC_FINANCE, false), finance);
                if (automaticFinance && !financePass && financePending) nextFinance = System.currentTimeMillis();
                if (nextFinance > 0) {
                    scheduleFinance(WorkManager.getInstance(context), nextFinance);
                    stage("財務の次回更新を予約", started);
                }
                Result waiting = deliverPending(context, state, pending, expected, verifiedClose);
                if (waiting != null) return waiting;
                if (pending.length() == 0 && !state.edit().putString(PROCESSED, processed).commit()) {
                    return Result.retry();
                }
            }
            return Result.success();
        } catch (IOException error) {
            if (networkStopped()) return paused();
            stage(step + "失敗 · " + error.getClass().getSimpleName() + " · " + error.getMessage(), started);
            synchronized (STATE_LOCK) {
                if (networkStopped()) return paused();
                if (!token.equals(state.getString(TOKEN, ""))) return Result.success();
                return retryReport(state, "日報を取得できなかった",
                        error instanceof JpxDailyCheck.ReportUnavailable ? MarketFreshness.Phase.PUBLICATION : failedPhase(),
                        expected);
            }
        }
    }

    private void recordAssessment(JpxDailyCheck.Comparison comparison, JpxDailyCheck.Screening screen,
                                  MeterPair meter, JpxAutomaticFinance.Batch finance, Set<String> exclusions) {
        var report = comparison.latest();
        if (meter == null) return;
        try {
            var financeReasons = new JSONObject();
            var reasonCounts = new java.util.TreeMap<String, Integer>();
            var holds = new java.util.HashMap<String, String>();
            for (var hold : screen.holds()) holds.put(hold.code(), hold.reason());
            for (var item : new java.util.TreeMap<>(finance.entries()).entrySet()) {
                String code = item.getKey();
                var row = meter.rows().optJSONArray(code);
                String reason = screen.assessedCodes().contains(code) ? "厳格判定"
                        : row != null && (row.length() == 4 || row.length() == 6) && row.optInt(2, 0) >= 2 ? "柔軟判定"
                        : report.close(code) == null ? "終値なし" : holds.getOrDefault(code, item.getValue().hold());
                if (reason.isEmpty()) reason = "正式判定の根拠不足";
                financeReasons.put(code, reason);
                reasonCounts.merge(reason, 1, Integer::sum);
            }
            var comparablePrices = verifiedPriceMonitoring(comparison, exclusions);
            var assessment = assessmentCounts(report, screen, meter.rows(),
                    comparablePrices, exclusions != null && comparison.previous() != null)
                    .put("trading_date", report.date().toString()).put("close_source", report.source())
                    .put("report_edition", report.edition())
                    .put("quote_snapshot_sha256", report.universe() == null ? JSONObject.NULL
                            : JpxQuoteCache.encode(report).getString("sha256"))
                    .put("financial_handoff", finance.entries().size())
                    .put("financial_hold_counts", new JSONObject(reasonCounts))
                    .put("financial_records", finance.entries().values().stream()
                            .filter(entry -> entry.annualFor(report.date()) != null).count());
            var priorAssessment = DiagnosticLog.savedAssessment(getApplicationContext(), "jpx-assessment.json");
            var details = new JSONObject();
            for (var codes = meter.rows().keys(); codes.hasNext();) {
                String code = codes.next();
                var close = report.close(code);
                if (close == null || close.signum() <= 0) continue;
                var detail = new JSONObject().put("close_jpy", close.toPlainString())
                        .put("route", financeReasons.optString(code));
                var scored = meter.rows().optJSONArray(code);
                if (scored != null && !scored.optString(4).isBlank())
                    detail.put("evidence", scored.optString(4));
                var entry = finance.entries().get(code);
                var annual = entry == null ? null : entry.annualFor(report.date());
                if (annual != null) detail.put("financial_period_end", annual.end().toString())
                        .put("financial_release_day", annual.released().toString());
                if (annual != null && screen.assessedCodes().contains(code)) {
                    var adjusted = annual.onShareBasis(report.date(), close, true);
                    putMultiple(detail, "per", adjusted, annual.onShareBasis(report.date(), annual.eps(), false));
                    putMultiple(detail, "pbr", adjusted, annual.onShareBasis(report.date(), annual.bps(), false));
                }
                if (comparablePrices.contains(code) && hasAfternoonClose(report, code)) {
                    var previous = comparison.previous();
                    detail.put("previous_day", previous.date().toString())
                            .put("previous_close_jpy", previous.quotes().get(code).afternoon().toPlainString());
                }
                if (detail.has("previous_day")) {
                    var oldDetails = priorAssessment == null ? null : priorAssessment.optJSONObject("security_details");
                    var old = oldDetails == null ? null : oldDetails.optJSONObject(code);
                    String from = detail.getString("previous_day");
                    String value = detail.getString("previous_close_jpy");
                    var points = new JSONArray();
                    boolean connected = old != null && ((from.equals(priorAssessment.optString("trading_date"))
                            && value.equals(old.optString("close_jpy")))
                            || (report.date().toString().equals(priorAssessment.optString("trading_date"))
                            && close.toPlainString().equals(old.optString("close_jpy"))
                            && from.equals(old.optString("previous_day"))
                            && value.equals(old.optString("previous_close_jpy"))));
                    if (connected) {
                        var history = old.optJSONArray("history");
                        for (int point = history == null ? 0 : Math.max(0, history.length() - 20);
                             history != null && point < history.length(); point++) {
                            var pair = history.optJSONArray(point);
                            if (pair != null && pair.optString(0).compareTo(from) < 0) points.put(pair);
                        }
                    }
                    points.put(new JSONArray().put(from).put(value))
                            .put(new JSONArray().put(report.date().toString()).put(close.toPlainString()));
                    detail.put("history", points);
                }
                details.put(code, detail);
            }
            assessment.put("security_details", details);
            var file = new android.util.AtomicFile(new java.io.File(getApplicationContext().getNoBackupFilesDir(),
                    "jpx-assessment.json"));
            DiagnosticLog.record(getApplicationContext(), DiagnosticLog.Area.JPX,
                    "東証判定可能数実測 · 取引日 " + report.date() + " · 正式 " + assessment.optInt("total_assessed")
                            + " / " + assessment.optInt("scope") + "銘柄");
            if (meter.issuerTotalsShadow() != null)
                assessment.put("issuer_totals_shadow", meter.issuerTotalsShadow());
            UsDailyWorker.writeSnapshot(file, assessment.put("financial_reason_by_issuer", financeReasons));
        } catch (IOException | JSONException invalid) {
            DiagnosticLog.record(getApplicationContext(), DiagnosticLog.Area.JPX, "東証判定可能数の集計を保留");
        }
    }

    private static void putMultiple(JSONObject detail, String key, java.math.BigDecimal price,
                                    java.math.BigDecimal fundamental) throws JSONException {
        if (price != null && price.signum() > 0 && fundamental != null && fundamental.signum() > 0)
            detail.put(key, price.divide(fundamental, 2, java.math.RoundingMode.HALF_UP).toPlainString());
    }

    private void queueMeterAlerts(SharedPreferences state, JSONArray pending, LocalDate date, MeterPair meter,
                                  ValueAlertPreview.Session prior, Set<String> alerted,
                                  long alertGeneration, long financialGeneration) throws IOException {
        if (meter == null) return;
        var context = getApplicationContext();
        try {
            var delivered = new HashSet<>(alerted);
            delivered.addAll(IntradayWatchWorker.jpReceipts(state, date));
            var entries = ValueAlertPreview.discoveries(state, date, "JPX",
                    meter.rows(), prior,
                    delivered, code -> code);
            DiagnosticLog.record(context, DiagnosticLog.Area.ALERT,
                    "東証 · " + ValueAlertPreview.discoveryDiagnostics(state, date, "JPX", meter.rows(),
                            prior,
                            alerted, code -> code));
            DiagnosticLog.record(context, DiagnosticLog.Area.ALERT, "東証の割安度 · 送信キュー追加前の候補 " + entries.size() + "件");
            if (!entries.isEmpty()) {
                var detail = new StringBuilder(date + "の東証終値（参考）");
                detail.append("\n企業開示の補助評価を含む場合あり（見出しベース・財務評価とは別）");
                if (entries.values().stream().anyMatch(item -> item.level() == 3)) {
                    detail.append("\n超割安は2期黒字・大幅減益なし・低PER/PBRによる簡易判定。CF・同業比較は未確認。");
                }
                long unnamed = entries.values().stream().filter(entry -> entry.name().isEmpty()).count();
                if (unnamed > 0) DiagnosticLog.record(context, DiagnosticLog.Area.JPX,
                        "割安通知の会社名未取得 " + unnamed + "件 · 開示原本・TDnetの次回確認を待機");
                for (var entry : entries.values()) detail.append("\n").append(entry.summary());
                queueAlert(pending, date, NOTIFICATION_ID, ValueAlertPreview.title("東証", entries).replace("新規・昇格", "発掘・昇格"),
                        detail, List.copyOf(entries.keySet()), "割安度の無音通知を送信できなかった",
                        alertGeneration, financialGeneration);
            }
        } catch (JSONException invalid) {
            DiagnosticLog.record(context, DiagnosticLog.Area.ALERT, "東証の割安度を比較できず");
        }
    }

    record MeterPair(JSONObject rows, ValueAlertPreview.Session prior, JSONObject issuerTotalsShadow) {
        MeterPair(JSONObject rows, ValueAlertPreview.Session prior) { this(rows, prior, null); }
    }

    static MeterPair saveMeter(SharedPreferences state, SharedPreferences.Editor edit, JpxDailyCheck.Comparison comparison,
                               JpxDailyCheck.Screening screen, JpxAutomaticFinance.Batch finance, JpxShareRights rights) {
        return saveMeter(state, edit, comparison, screen, finance, rights, JpxHistoryReference.empty());
    }

    private static MeterPair saveMeter(SharedPreferences state, SharedPreferences.Editor edit,
            JpxDailyCheck.Comparison comparison, JpxDailyCheck.Screening screen,
            JpxAutomaticFinance.Batch finance, JpxShareRights rights, JpxHistoryReference history) {
        try {
            var date = comparison.latest().date();
            var market = ValueAlertPreview.Market.JPX;
            var rows = comparison.meterRows(screen, finance, rights, history);
            var expected = market.expectedPrior(date);
            JSONObject priorRows = comparison.previous() != null && comparison.previous().date().equals(expected)
                    ? comparison.previousMeterRows(screen, finance, rights, history) : null;
            ValueAlertPreview.save(state, edit, market, date, "JPX", rows, priorRows);
            var prior = priorRows == null ? null : ValueAlertPreview.session(expected, "JPX", priorRows);
            JSONObject shadow = new JSONObject();
            try {
                if (!history.operatingPeersEnabled()) {
                    shadow.put("status", "history_disabled");
                } else if (finance.entries().values().stream()
                        .noneMatch(entry -> JpxAutomaticFinance.SHARE_BASIS_HOLD.equals(entry.hold()))) {
                    shadow.put("status", "no_share_basis_holds");
                } else {
                    // Use completed production rows; never mutate notification rows.
                    var trial = comparison.marketActivityAudit(screen, finance, rights, rows, history)
                            .optJSONObject("issuer_totals_shadow");
                    if (trial == null) shadow.put("status", "missing_result");
                    else shadow = trial.put("status", "completed");
                }
            } catch (JSONException | RuntimeException unavailable) {
                // Optional shadow diagnostics must not prevent the normal meter save.
                shadow = new JSONObject();
                try { shadow.put("status", "failed"); }
                catch (JSONException ignored) { shadow = null; }
            }
            return new MeterPair(rows, prior, shadow);
        } catch (JSONException unavailable) {
            return null;
        }
    }

    static Set<String> verifiedPriceMonitoring(JpxDailyCheck.Comparison comparison, Set<String> exclusions) {
        var latest = comparison.latest();
        var previous = comparison.previous();
        if (exclusions == null || previous == null || !previous.date().isBefore(latest.date())) return Set.of();
        var scope = latest.universe() == null ? latest.quotes().keySet() : latest.universe().codes();
        return scope.stream().filter(code -> !exclusions.contains(code)
                && hasAfternoonClose(latest, code) && hasAfternoonClose(previous, code))
                .collect(Collectors.toUnmodifiableSet());
    }

    static JpxDailyCheck.Report officialAfternoon(JpxDailyCheck.Report source) {
        var verified = new java.util.HashMap<String, JpxCloseTable.Sessions>();
        source.quotes().forEach((symbol, session) -> {
            if (!source.ambiguous().contains(symbol) && session.afternoon() != null
                    && session.afternoon().signum() > 0) verified.put(symbol, session);
        });
        return new JpxDailyCheck.Report(source.date(), source.source(), java.util.Map.copyOf(verified),
                source.ambiguous(), source.edition(), source.universe());
    }

    private static boolean hasAfternoonClose(JpxDailyCheck.Report report, String code) {
        var quote = report.quotes().get(code);
        return quote != null && !report.ambiguous().contains(code) && quote.afternoon() != null
                && quote.afternoon().signum() > 0;
    }

    static JSONObject assessmentCounts(JpxDailyCheck.Report report, JpxDailyCheck.Screening screen,
                                       JSONObject meter) throws JSONException {
        return assessmentCounts(report, screen, meter, Set.of(), false);
    }

    static JSONObject assessmentCounts(JpxDailyCheck.Report report, JpxDailyCheck.Screening screen,
                                       JSONObject meter, Set<String> priceMonitoring, boolean priceMonitoringVerified)
            throws JSONException {
        var scope = report.universe() == null ? report.quotes().keySet() : report.universe().codes();
        int simpleOnly = 0;
        int closes = 0, strict = 0, budget = 0, budgetAssessed = 0, assessed = 0, flexible = 0;
        int[] tiers = new int[4];
        var holds = new java.util.HashMap<String, String>();
        for (var hold : screen.holds()) holds.put(hold.code(), hold.reason());
        var reasons = new java.util.TreeMap<String, Integer>();
        for (String code : scope) {
            var close = report.close(code);
            if (close == null) {
                reasons.merge("missing_close", 1, Integer::sum);
                continue;
            }
            closes++;
            boolean isStrict = screen.assessedCodes().contains(code);
            var row = meter.optJSONArray(code);
            boolean hasScore = row != null && (row.length() == 4 || row.length() == 6) && row.optInt(2, 0) >= (isStrict ? 1 : 2);
            if (isStrict) strict++;
            if (hasScore) assessed++;
            if (hasScore && !isStrict) flexible++;
            if (priceMonitoringVerified && !isStrict && !hasScore && priceMonitoring.contains(code)) simpleOnly++;
            int quantity = JpxDailyCheck.budgetQuantity(close);
            if (!isStrict && !hasScore) {
                String hold = holds.getOrDefault(code, "");
                String reason = hold.contains("分割") || hold.contains("併合") || hold.contains("権利落")
                        ? "corporate_action_unverified"
                        : quantity == 0 ? "outside_finance_acquisition_budget" : "insufficient_verified_financials";
                reasons.merge(reason, 1, Integer::sum);
            }
            if (quantity == 0) continue;
            budget++;
            if (isStrict || hasScore) budgetAssessed++;
            if (!hasScore || row.optInt(3, 0) <= 0) continue;
            var score = new ValueAlertMeter.Score(row.getInt(0), row.getInt(1), row.getInt(2));
            tiers[score.level(ValueAlertMeter.DEFAULT)]++;
        }
        int total = strict + flexible;
        boolean universeVerified = report.universe() != null;
        return new JSONObject().put("universe_verified", universeVerified)
                .put("listing_reference_date", universeVerified ? report.universe().asOf().toString() : JSONObject.NULL)
                .put("scope", scope.size()).put("closes", closes).put("strict_assessed", strict)
                .put("meter_assessed", assessed).put("flexible_added", flexible)
                .put("strict_financial_assessed", strict).put("formal_flexible_assessed", flexible)
                .put("simple_price_monitoring_only", priceMonitoringVerified ? simpleOnly : JSONObject.NULL)
                .put("evaluation_including_simple", priceMonitoringVerified ? total + simpleOnly : JSONObject.NULL)
                .put("evaluation_including_simple_percent", priceMonitoringVerified && universeVerified && !scope.isEmpty()
                        ? 100.0 * (total + simpleOnly) / scope.size() : JSONObject.NULL)
                .put("total_assessed", total).put("unassessed", scope.size() - total)
                .put("unassessed_reasons", new JSONObject(reasons))
                .put("full_scope_assessed_percent", universeVerified && !scope.isEmpty()
                        ? 100.0 * total / scope.size() : JSONObject.NULL)
                .put("price_budget_only_or_overlap", budget).put("budget_assessed", budgetAssessed)
                .put("budget_assessed_percent", budget > 0 ? 100.0 * budgetAssessed / budget : JSONObject.NULL)
                .put("eligible_default", tiers[1] + tiers[2] + tiers[3])
                .put("tiers", new JSONArray().put(tiers[1]).put(tiers[2]).put(tiers[3]));
    }

    private static JSONArray pendingAlerts(SharedPreferences state) throws IOException {
        try {
            return new JSONArray(state.getString(PENDING, "[]"));
        } catch (JSONException invalid) {
            // Recover from a corrupt local queue using the saved report and sent-code list.
            if (!state.edit().remove(PENDING).remove(PROCESSED).commit()) throw new IOException(invalid);
            return new JSONArray();
        }
    }

    private Result deliverPending(Context context, SharedPreferences state, JSONArray pending, LocalDate expected, LocalDate verifiedLatest)
            throws IOException {
        if (networkStopped()) return paused();
        if (pending.length() == 0) return null;
        try {
            while (pending.length() > 0) {
                if (networkStopped()) return paused();
                var alert = pending.getJSONObject(0);
                int id = alert.getInt("id");
                var day = dateOrNull(alert.getString("day"));
                String exclusion = !ScanWorker.notificationsRequested(context) ? "通知OFF"
                        : day == null ? "日付なし"
                        : alert.optLong("alertGeneration", 0) != state.getLong(ScanWorker.ALERT_GENERATION, 0)
                            || id == NOTIFICATION_ID && alert.optLong("financialGeneration", 0)
                                    != state.getLong(ScanWorker.FINANCIAL_ALERT_GENERATION, 0) ? "世代違い"
                        : null;
                if (exclusion == null) {
                    var datePolicy = pendingDate(day, expected, verifiedLatest);
                    switch (datePolicy) {
                        case WAIT -> {
                            logPending(context, "最新終値の照合待ち", day, expected, verifiedLatest, alert, pending.length());
                            return null;
                        }
                        case EXPIRED -> exclusion = "通知期限経過";
                        case SUPERSEDED -> exclusion = "新しい終値を確認済み";
                        default -> { }
                    }
                }
                if (exclusion != null) {
                    logPending(context, exclusion, day, expected, verifiedLatest, alert, pending.length());
                    // An obsolete notification can still have been submitted before the worker stopped.
                    var codes = alert.optJSONArray("codes");
                    if (id == NOTIFICATION_ID && codes != null && !JpxAlertOutcomes.recoverSubmitted(context, id,
                            alert.optString("title"), alert.optString("detail"), codes)) {
                        return Result.retry();
                    }
                    pending.remove(0);
                    if (!state.edit().putString(PENDING, pending.toString()).commit()) return Result.retry();
                    continue;
                }
                if (!ScanWorker.alertsEnabled(context)) {
                    logPending(context, "通知許可待ち", day, expected, verifiedLatest, alert, pending.length());
                    return null;
                }
                String title = alert.getString("title");
                String detail = alert.getString("detail");
                if (!alerts.post(context, id, title, detail)) {
                    logPending(context, "通知投稿または履歴保存失敗", day, expected, verifiedLatest, alert, pending.length());
                    return networkStopped() ? paused() : retryReport(state, alert.getString("error"));
                }
                if (id == NOTIFICATION_ID && !JpxAlertOutcomes.record(context, id, title, detail, alert.getJSONArray("codes"))) {
                    return Result.retry();
                }
                var sent = new HashSet<>(state.getStringSet(ALERTED, Set.of()));
                if (alert.getString("day").equals(state.getString(LATEST, ""))) {
                    var codes = alert.getJSONArray("codes");
                    for (int index = 0; index < codes.length(); index++) sent.add(codes.getString(index));
                }
                logPending(context, "投稿済み受付・照合完了", day, expected, verifiedLatest, alert, pending.length());
                pending.remove(0);
                if (!state.edit().putString(PENDING, pending.toString()).putStringSet(ALERTED, sent).commit()) {
                    return Result.retry();
                }
            }
            return null;
        } catch (JSONException invalid) {
            if (!state.edit().remove(PENDING).remove(PROCESSED).commit()) return Result.retry();
            throw new IOException("Invalid JPX notification queue", invalid);
        }
    }

    enum PendingDate { READY, WAIT, EXPIRED, SUPERSEDED }

    static PendingDate pendingDate(LocalDate day, LocalDate expected, LocalDate verifiedLatest) {
        if (expected == null || !day.isBefore(expected)) return PendingDate.READY;
        if (!day.equals(JpxTradingDays.onOrBefore(expected.minusDays(1)))) return PendingDate.EXPIRED;
        if (verifiedLatest == null || verifiedLatest.isBefore(day)) return PendingDate.WAIT;
        return day.equals(verifiedLatest) ? PendingDate.READY : PendingDate.SUPERSEDED;
    }

    private static void logPending(Context context, String outcome, LocalDate day, LocalDate expected,
                                   LocalDate verified, JSONObject alert, int queued) {
        var codes = alert.optJSONArray("codes");
        DiagnosticLog.record(context, DiagnosticLog.Area.ALERT, "東証通知キュー · " + outcome
                + " · 対象 " + day + " · 期待 " + expected + " · 確認済み " + verified
                + " · キュー " + queued + "項目 · 銘柄 " + (codes == null ? 0 : codes.length()) + "件");
    }

    private static void queueAlerts(JSONArray pending, LocalDate day,
                                    List<JpxDailyCheck.Candidate> added,
                                    List<PriceOnlyScreen.BudgetEntry> budget,
                                    List<PriceOnlyScreen.RapidMove> rapid,
                                    long alertGeneration, long financialGeneration) {
        if (!added.isEmpty()) {
            var detail = new StringBuilder(day + "の終値（参考）");
            for (var entry : added) detail.append("\n").append(entry.summary());
            queueAlert(pending, day, NOTIFICATION_ID, "東証日報で参考条件入り " + added.size() + "銘柄",
                    detail, added.stream().map(JpxDailyCheck.Candidate::code).collect(Collectors.toList()),
                    "無音通知を送信できなかった", alertGeneration, financialGeneration);
        }
        if (!budget.isEmpty()) {
            var detail = new StringBuilder(day + "の終値で100株の購入額を計算（手数料別）");
            for (var entry : budget) {
                detail.append("\n").append(entry.code()).append(" · ")
                        .append(entry.yen().stripTrailingZeros().toPlainString()).append("円");
            }
            queueAlert(pending, day, PRICE_NOTIFICATION_ID,
                    "東証・参考 100株10万円以下に入った " + budget.size() + "銘柄", detail,
                    budget.stream().map(entry -> PRICE_ALERT_PREFIX + entry.code()).collect(Collectors.toList()),
                    "予算入りの無音通知を送信できなかった", alertGeneration, financialGeneration);
        }
        if (!rapid.isEmpty()) {
            var detail = new StringBuilder(day + "の東証終値 · 分割・併合・配当落ち等を除外\n株価異変の探索情報（割安確定ではない）");
            for (var entry : rapid) {
                detail.append("\n").append(entry.code()).append(" · ")
                        .append(entry.percent().stripTrailingZeros().toPlainString()).append("%");
            }
            queueAlert(pending, day, RAPID_NOTIFICATION_ID, "東証・参考 株価急変 " + rapid.size() + "銘柄",
                    detail, rapid.stream().map(entry -> RAPID_ALERT_PREFIX + entry.code()).collect(Collectors.toList()),
                    "急変の無音通知を送信できなかった", alertGeneration, financialGeneration);
        }
    }

    private static void queueAlert(JSONArray pending, LocalDate day, int id, String title,
                                   StringBuilder detail, List<String> codes, String error,
                                   long alertGeneration, long financialGeneration) {
        String detailText = detail.toString();
        for (int i = 0; i < pending.length(); i++) {
            var item = pending.optJSONObject(i);
            if (item != null && item.optInt("id") == id && day.toString().equals(item.optString("day"))
                    && item.optLong("alertGeneration", -1) == alertGeneration
                    && item.optLong("financialGeneration", -1) == financialGeneration
                    && detailText.equals(item.optString("detail"))) return;
        }
        pending.put(new JSONObject(java.util.Map.of("day", day.toString(), "id", id, "title", title,
                "detail", detailText, "codes", new JSONArray(codes), "error", error,
                "alertGeneration", alertGeneration, "financialGeneration", financialGeneration)));
    }

    private MarketFreshness.Phase failedPhase() {
        return getRunAttemptCount() < 2 ? MarketFreshness.Phase.ERROR : MarketFreshness.Phase.NEXT_CHECK;
    }

    private Result retryReport(SharedPreferences state, String message) {
        return retryReport(state, message, null, null);
    }

    private Result retryReport(SharedPreferences state, String message, MarketFreshness.Phase phase, LocalDate target) {
        boolean retry = getRunAttemptCount() < 2;
        DiagnosticLog.record(getApplicationContext(), DiagnosticLog.Area.JPX,
                phase == null ? "日報の確認を保留" : "更新保留: " + phase.label);
        var edit = recordCheck(state.edit(), retry ? message + " · 再試行を予約した" : message);
        if (phase != null) MarketFreshness.JPX.waiting(edit, phase, target);
        edit.apply();
        return retry ? Result.retry() : Result.success();
    }

    private static SharedPreferences.Editor recordCheck(SharedPreferences.Editor edit, String outcome) {
        return edit.putLong(CHECKED_AT, System.currentTimeMillis()).putString(OUTCOME, outcome);
    }

    static String displayStatus(SharedPreferences state) {
        var check = new StringBuilder();
        long last = state.getLong(CHECKED_AT, 0L);
        if (last > 0) {
            check.append("最終確認 ").append(JAPAN_TIME.format(Instant.ofEpochMilli(last))).append("（日本時間）");
            check.append("\n").append(state.getString(OUTCOME, ""));
        }
        String summary = state.getString(STATUS, "");
        if (!summary.isEmpty()) {
            if (check.length() > 0) check.append("\n");
            check.append(summary);
        }
        return check.toString();
    }

    static MarketCoverage.Snapshot coverage(JpxDailyCheck.Report report, JpxDailyCheck.Screening screen,
                                            Set<String> failed) {
        return coverage(report, screen, failed, null);
    }

    static MarketCoverage.Snapshot coverage(JpxDailyCheck.Report report, JpxDailyCheck.Screening screen,
                                            Set<String> failed, JSONObject meter) {
        var universe = report.universe();
        var scope = universe == null ? report.quotes().keySet() : universe.codes();
        var closes = new HashSet<String>();
        var reasons = new java.util.HashMap<String, MarketCoverage.Reason>();
        for (String code : scope) {
            var close = report.close(code);
            if (close == null) continue;
            closes.add(code);
            if (JpxDailyCheck.budgetQuantity(close) == 0) {
                reasons.put(code, MarketCoverage.Reason.OUTSIDE_BUDGET);
            } else if (failed.contains(code)) {
                reasons.put(code, MarketCoverage.Reason.DOWNLOAD);
            }
        }
        for (var hold : screen.holds()) {
            var reason = hold.reason();
            if (reason.contains("分割") || reason.contains("併合") || reason.contains("権利落")) {
                reasons.putIfAbsent(hold.code(), MarketCoverage.Reason.CORPORATE_ACTION);
            }
        }
        var formal = new HashSet<>(screen.assessedCodes());
        if (meter != null) {
            for (String code : closes) {
                var row = meter.optJSONArray(code);
                if (row != null && (row.length() == 4 || row.length() == 6) && row.optInt(2, 0) >= 2) {
                    formal.add(code);
                }
            }
        }
        return MarketCoverage.build(report.date(), universe == null ? report.date() : universe.asOf(),
                scope, closes, formal, reasons);
    }

    static String displayFreshness(SharedPreferences state) {
        var market = MarketFreshness.JPX;
        String waiting = market.waiting(state);
        String saved = market.details(state);
        return market.result(state) + (waiting.isEmpty() ? "" : "\n" + waiting)
                + (!saved.isEmpty() && !market.day(state).equals(dateOrNull(state.getString(LATEST, "")))
                        ? "\n保存済みの候補\n" + saved : "");
    }

    private static void appendCandidates(StringBuilder message, JpxDailyCheck.Screening screen) {
        long priority = screen.candidates().stream()
                .filter(candidate -> candidate.level() == ValueCandidateScreen.Level.PRIORITY).count();
        message.append("\n優先候補 ").append(priority).append("銘柄 · 参考候補 ")
                .append(screen.candidates().size() - priority).append("銘柄");
        for (var candidate : screen.candidates()) message.append("\n").append(candidate.summary());
    }

    private static void appendHolds(StringBuilder message, JpxDailyCheck.Screening screen) {
        var byReason = new LinkedHashMap<String, List<String>>();
        for (var hold : screen.holds()) {
            String reason = Html.fromHtml(hold.reason(), Html.FROM_HTML_MODE_LEGACY).toString();
            byReason.computeIfAbsent(reason, ignored -> new ArrayList<>()).add(hold.code());
        }
        byReason.forEach((reason, codes) ->
                message.append("\n").append(String.join("・", codes)).append(" · ").append(reason));
    }

    static List<JpxDailyCheck.Candidate> pending(LocalDate baseline, LocalDate last, LocalDate date,
                                             List<JpxDailyCheck.Candidate> entered, Set<String> alerted) {
        if (baseline == null || last == null || !date.isAfter(baseline) || date.isBefore(last)) return List.of();
        if (!date.equals(last)) return entered;
        return entered.stream().filter(entry -> !alerted.contains(entry.code())).collect(Collectors.toUnmodifiableList());
    }

    static List<PriceOnlyScreen.BudgetEntry> pendingBudget(LocalDate baseline, LocalDate last, LocalDate date,
                                                             List<PriceOnlyScreen.BudgetEntry> entered,
                                                             Set<String> alerted) {
        if (baseline == null || last == null || !date.isAfter(baseline) || date.isBefore(last)) return List.of();
        if (!date.equals(last)) return entered;
        return entered.stream().filter(entry -> !alerted.contains(PRICE_ALERT_PREFIX + entry.code())).collect(Collectors.toUnmodifiableList());
    }

    private static final String RAPID_ALERT_PREFIX = "price-rapid:";

    static List<PriceOnlyScreen.RapidMove> rapidCandidates(JpxDailyCheck.Comparison comparison,
            JpxDailyCheck.Screening screen, JpxAutomaticFinance.Batch finance, Set<String> exclusions) {
        if (exclusions == null) return List.of();
        // Preserve the existing reference rapid-move channel and include declines
        // from financially assessed issuers; same-day keys deduplicate the union.
        var combined = new java.util.TreeMap<String, PriceOnlyScreen.RapidMove>();
        for (var move : comparison.verifiedRapidMoves(screen, finance,
                code -> !exclusions.contains(code), code -> !exclusions.contains(code), RAPID_THRESHOLD))
            combined.put(move.code(), move);
        for (var move : comparison.verifiedPriceFirstDeclines(exclusions, RAPID_THRESHOLD))
            combined.put(move.code(), move);
        return List.copyOf(combined.values());
    }

    static List<PriceOnlyScreen.RapidMove> pendingRapid(LocalDate baseline, LocalDate last,
            LocalDate date, List<PriceOnlyScreen.RapidMove> entered, Set<String> alerted) {
        if (baseline == null || last == null || date == null || !date.isAfter(baseline)
                || date.isBefore(last)) return List.of();
        if (!date.equals(last)) return entered;
        return entered.stream().filter(entry ->
                !alerted.contains(RAPID_ALERT_PREFIX + entry.code())).collect(Collectors.toUnmodifiableList());
    }

    private static LocalDate dateOrNull(String text) {
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException error) {
            return null;
        }
    }
}
