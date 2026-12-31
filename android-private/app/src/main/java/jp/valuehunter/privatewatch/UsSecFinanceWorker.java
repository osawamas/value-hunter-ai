package jp.valuehunter.privatewatch;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Downloads SEC filings on-device and resumes through WorkManager between batches. */
public final class UsSecFinanceWorker extends Worker {
    private static final String WORK = "us-sec-financials-on-device";
    private static final String STATE = "us-sec-financials.json";
    private static final String QUOTES = "us-daily-closes.json";
    private static final String SEC_FACTS = "https://data.sec.gov/api/xbrl/companyfacts/CIK%010d.json";
    static final String FX = "https://api.frankfurter.dev/v2/rates?base=USD&quotes=JPY";
    private static final int BUDGET_NOTIFICATION_ID = 8;
    private static final int MAX_NASDAQ_CHECKS = 24;
    private static final int MAX_BUDGET_RETRIES = 3;
    private static final String BUDGET_CURSOR_DAY = "us_budget_cursor_day";
    private static final String BUDGET_CURSOR = "us_budget_cursor";
    static final String BUDGET_RESULTS_DAY = "us_budget_results_day";
    static final String BUDGET_RESULTS = "us_budget_results_json";
    private static final String BUDGET_SENT_DAY = "us_budget_sent_day";
    private static final String BUDGET_SENT_SYMBOLS = "us_budget_sent_symbols";
    private static final String NOCP_PAIR_KEY = "us_nocp_quote_pair";
    private static final String NOCP_RECEIPTS = "us_nocp_receipts";
    private static final Object CHECK_LOCK = new Object();
    private static final int BATCH = 40;
    private static final long REPAIR_DELAY = TimeUnit.HOURS.toMillis(1);
    private static final int REPAIR_ROUNDS = 2;
    private static final long BATCH_MILLIS = 45_000;
    private static final long BETWEEN_REQUESTS_MILLIS = 350;

    @FunctionalInterface
    interface Download {
        String get(String address) throws IOException, JSONException;
    }

    private final Download download;
    private String lastHttpErrorHost = "unknown";

    public UsSecFinanceWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        this(context, parameters, address -> UsDailyWorker.fetchText(address, "", context));
    }

    UsSecFinanceWorker(Context context, WorkerParameters parameters, Download download) {
        super(context, parameters);
        this.download = address -> {
            if (networkStopped()) throw new IOException("Worker stopped");
            try {
                return download.get(address);
            } catch (UsDailyWorker.HttpStatus error) {
                // Never save a complete URL, query string, API token or CIK in diagnostics.
                // Distinguish SEC, Nasdaq and other providers before investigating a 403.
                lastHttpErrorHost = new java.net.URL(address).getHost();
                throw error;
            }
        };
    }

    static void ensureScheduled(Context context) {
        enqueue(context, ExistingWorkPolicy.KEEP);
    }

    /** Append a fresh run after any in-flight SEC work instead of silently ignoring the save. */
    static void contactUpdated(Context context) {
        enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE);
    }

    private static void enqueue(Context context, ExistingWorkPolicy policy) {
        enqueue(context, policy, 0);
    }

    private static void enqueue(Context context, ExistingWorkPolicy policy, long delay) {
        if (!MarketNetwork.requested()) return;
        var request = new OneTimeWorkRequest.Builder(UsSecFinanceWorker.class)
                .setConstraints(MarketNetwork.constraints(NetworkType.UNMETERED))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .setInitialDelay(delay, TimeUnit.MILLISECONDS).build();
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, policy, request);
        DiagnosticLog.requested(context, DiagnosticLog.Area.US_FINANCE,
                delay == 0 ? "SEC財務の取得" : "SEC財務の再確認・待機 " + TimeUnit.MILLISECONDS.toMinutes(delay) + "分");
    }

    private long networkGeneration;

    private boolean networkStopped() {
        return isStopped() || MarketNetwork.interrupted(networkGeneration);
    }

    private Result paused() {
        return MarketNetwork.pausedWork(networkGeneration);
    }

    @NonNull @Override public Result doWork() {
        var area = DiagnosticLog.Area.US_FINANCE;
        return DiagnosticLog.work(getApplicationContext(), area, getRunAttemptCount(), this::runUpdate);
    }

    private Result runUpdate() {
        synchronized (CHECK_LOCK) {
            networkGeneration = MarketNetwork.generation();
            if (networkStopped()) return paused();
            MarketUpdate.US_FINANCE.started();
            try {
                return check();
            } finally {
                MarketUpdate.US_FINANCE.finished();
            }
        }
    }

    private Result check() {
        var context = getApplicationContext();
        var preferences = ScanWorker.prefs(context);
        AlertOutcomes.recoverDeferred(context, AlertOutcomes.Market.US);
        synchronized (UsDailyWorker.QUOTE_LOCK) {
            if (networkStopped()) return paused();
            if (!UsDailyWorker.recoverSubmittedFinancialAlert(context, preferences)) return Result.retry();
        }
        var directory = context.getNoBackupFilesDir();
        var closeFile = new AtomicFile(new File(directory, QUOTES));
        var checkpoint = new AtomicFile(new File(directory, STATE));
        LocalDate attemptedDay = null;
        try {
            byte[] bytes = UsDailyWorker.readQuote(closeFile);
            JSONObject quote = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String hash = UsReferenceAlerts.sha256(bytes);
            var day = LocalDate.parse(quote.getString("trading_date_et"));
            attemptedDay = day;
            var provider = quote.getString("source");
            var prices = UsDeviceFinancials.prices(quote.getJSONArray("closes"));
            var verifiedListings = UsListingHistory.verifiedSupplementSymbols(directory, day);
            var scan = resume(checkpoint);
            if (scan == null || !hash.equals(scan.optString("hash"))
                    || scan.optInt("meter_evidence_version") != UsDeviceFinancials.METER_EVIDENCE_VERSION) {
                // This branch requires SEC even if listings and prices are already cached.
                SecAccess.userAgent(context);
                var nasdaq = listings("nasdaqlisted.txt", true);
                var nyse = listings("otherlisted.txt", false);
                try {
                    UsCompanyNames.save(context, nyse, nasdaq);
                } catch (IOException unavailable) {
                    DiagnosticLog.record(context, DiagnosticLog.Area.ALERT,
                            "米国株の銘柄名保存を保留 · 銘柄コードでの通知は継続");
                }
                var scope = coverageScope(directory, day, nyse, nasdaq);
                var sec = new JSONObject(download.get(UsDeviceFinancials.SEC_DIRECTORY));
                var targets = UsDeviceFinancials.targets(nyse, nasdaq, sec, prices.keySet());
                var reuse = UsDeviceFinancials.reuseFrom(scan, day);
                boolean supplement = reuse != null && reuse.equals(day)
                        && scan.getString("hash").equals(quote.optString("supplement_base_sha"));
                var cachedEvidence = supplement ? scan.optJSONObject("valuation_evidence") : null;
                int repairRound = supplement ? scan.optInt("repair_round") : 0;
                if (networkStopped()) return paused();
                var evidenceStore = new UsSecEvidenceStore(directory);
                // Archive facts before replacing a price-specific scan. Failure leaves the current scan intact.
                evidenceStore.preserve(scan, day);
                scan = supplement ? UsDeviceFinancials.startScan(hash, day, targets, scan, Set.of())
                        : planScan(hash, day, targets, scan, evidenceStore);
                if (networkStopped()) return paused();
                DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                        "米国株財務キャッシュ照合 · " + scan.getJSONObject("cache_review"));
                if (supplement) scan.put("valuation_evidence", cachedEvidence).put("repair_round", repairRound)
                        .put("supplement_recheck", true);
                saveCoverageScope(scan, scope);
                if (targets.length() == 0) {
                    publishCoverage(preferences, closeFile, scan, prices.keySet(), verifiedListings);
                    throw new IOException("No listed issuers matched the SEC directory");
                }
                int reused = scan.getInt("reused");
                updateProgress(day, 0, scan.getJSONArray("targets").length(), reused, reused);
                DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                        "SEC財務照合の対象を準備 " + (scan.getJSONArray("targets").length() + reused)
                                + "銘柄 · うち過去の有効財務を再利用 " + reused
                                + "件 · 新規または再確認 " + scan.getJSONArray("targets").length()
                                + "銘柄 · 取引日 " + day);
                UsDailyWorker.writeSnapshot(checkpoint, scan);
                publishCoverage(preferences, closeFile, scan, prices.keySet(), verifiedListings);
            } else if (!day.toString().equals(scan.optString("coverage_listing_date"))) {
                // Add a dated scope to a checkpoint created before coverage was available.
                var recoveredScope = UsListingHistory.retainedScope(directory, day);
                if (recoveredScope != null) {
                    saveCoverageScope(scan, recoveredScope);
                    scan.remove("ledger");
                    UsDailyWorker.writeSnapshot(checkpoint, scan);
                }
            }
            boolean latestSession = day.equals(UsDailyCloses.onOrBeforeTradingDay(
                    UsDailyCloses.mostRecentEligibleDay(Instant.now())));
            long repairAfter = scan.optLong("repair_after");
            if (latestSession && repairAfter > 0 && repairAfter <= System.currentTimeMillis()
                    && prepareRepair(scan)) {
                DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                        "未取得・照合待ちの再確認を開始 · 前回の有効財務 "
                                + scan.optInt("reused") + "件を再利用 · 再確認対象 "
                                + scan.getJSONArray("targets").length() + "銘柄 · "
                                + scan.optInt("repair_round") + "/" + REPAIR_ROUNDS + "巡目");
                UsDailyWorker.writeSnapshot(checkpoint, scan);
            }
            var targets = scan.getJSONArray("targets");
            var results = scan.getJSONArray("results");
            int position = scan.getInt("cursor");
            int reused = scan.optInt("reused", 0);
            if (reused < 0 || reused > results.length() || position < 0 || position > targets.length()
                    || results.length() > position + reused) {
                checkpoint.delete();
                return Result.retry();
            }

            var priceHistory = withLocalHistory(context, day, provider, prices, scan, priceHistory(context, day));
            if (position == 0 && priceHistory.data().has("price_shocks")) {
                var preferred = new java.util.ArrayList<JSONObject>();
                var others = new java.util.ArrayList<JSONObject>();
                for (int index = 0; index < targets.length(); index++) {
                    var target = targets.getJSONObject(index);
                    var code = target.getString("symbol");
                    var shock = UsDeviceFinancials.verifiedPriceShock(day, code, prices.get(code), priceHistory.data());
                    (shock != null && shock.optBoolean("shock") ? preferred : others).add(target);
                }
                if (!preferred.isEmpty()) {
                    preferred.addAll(others);
                    targets = new JSONArray(preferred);
                    scan.put("targets", targets);
                }
            }
            // A failed request may have saved a batch without publishing its decisions.
            // Use cached FX and split evidence before contacting the failed issuer again.
            var savedEvidence = scan.optJSONObject("valuation_evidence");
            if (position < targets.length() && position > 0 && savedEvidence != null
                    && savedEvidence.optInt("split_window_version") == 2
                    && shouldEvaluateProgressive(scan, results.length())) {
                try {
                    publishProgressive(context, preferences, checkpoint, closeFile, scan, results,
                            day, provider, hash, prices, priceHistory);
                } catch (IOException | JSONException unavailable) {
                    DiagnosticLog.recordError(context, DiagnosticLog.Area.US_FINANCE,
                            "SEC保存済み財務の途中判定", unavailable);
                }
            }
            if (position < targets.length()) {
                long deadline = SystemClock.elapsedRealtime() + BATCH_MILLIS;
                try {
                    int end = Math.min(targets.length(), position + BATCH);
                    while (position < end && !networkStopped() && SystemClock.elapsedRealtime() < deadline) {
                        var target = targets.getJSONObject(position);
                        UsDeviceFinancials.FetchAssessment assessment;
                        try {
                            assessment = facts(target, day, scan.optBoolean("disclosure_suspended"),
                                    UsDeviceFinancials.marketActivityCandidate(day, target.getString("symbol"), prices, priceHistory.data()));
                        } catch (IOException unavailable) {
                            if (!networkStopped()) scan.put("coverage_failed", target.getString("symbol"));
                            if (networkStopped() || !(unavailable instanceof UsDailyWorker.SecPayloadTimeout)) {
                                throw unavailable;
                            }
                            DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                                    "SEC応答本文のタイムアウト · " + target.getString("symbol") + " · 再確認へ");
                            assessment = new UsDeviceFinancials.FetchAssessment(null, "sec_payload_timeout");
                        }
                        if (networkStopped()) break;
                        scan.remove("coverage_failed");
                        if (assessment.row() != null) results.put(assessment.row());
                        UsDeviceFinancials.recordFetchOutcome(scan, target.getString("symbol"), assessment);
                        scan.put("cursor", ++position);
                        if (disclosureThrottle != null) {
                            scan.put("disclosure_suspended", true);
                            throw disclosureThrottle;
                        }
                        if (position < end) Thread.sleep(BETWEEN_REQUESTS_MILLIS);
                    }
                } finally {
                    UsDailyWorker.writeSnapshot(checkpoint, scan);
                    updateProgress(day, position, targets.length(), results.length(), reused);
                    DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                            "SEC財務の分割取得 " + (position + reused) + " / "
                                    + (targets.length() + reused) + "銘柄 · 有効な財務 "
                                    + results.length() + "件 · " + (position < targets.length()
                                    ? "次のバッチへ" : "財務照合へ"));
                    publishCoverage(preferences, closeFile, scan, prices.keySet(), verifiedListings);
                }
                if (networkStopped()) return paused();
                if (position < targets.length()) {
                    try {
                        publishProgressive(context, preferences, checkpoint, closeFile, scan, results,
                                day, provider, hash, prices, priceHistory);
                    } catch (IOException | JSONException unavailable) {
                        DiagnosticLog.recordError(context, DiagnosticLog.Area.US_FINANCE,
                                "SEC途中判定", unavailable);
                    }
                    if (networkStopped()) return paused();
                    enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE);
                    return Result.success();
                }
            }

            if (networkStopped()) return paused();
            var ledger = scan.optJSONObject("ledger");
            boolean rebuilt = !UsReferenceAlerts.hasTradeDateFx(ledger, day)
                    || ledger == null || !ledger.has("estimated_value")
                    || !UsDeviceFinancials.currentScreenVersion(ledger)
                    || !priceHistory.digest().equals(scan.optString("history_digest"))
                    || scan.optJSONObject("valuation_evidence") == null
                    || scan.optJSONObject("valuation_evidence").optInt("split_window_version",0)!=2;
            if (rebuilt) {
                var evidence = scan.optJSONObject("valuation_evidence");
                if (evidence == null || evidence.optInt("split_window_version",0)!=2) {
                    var rates = new JSONArray(download.get(
                            FX + "&from=" + day.minusDays(UsScreen.FX_LOOKBACK_DAYS) + "&to=" + day));
                    var fx = tradeDateFx(rates, day);
                    var dates = splitEvidence(scan, day);
                    evidence = new JSONObject().put("fx_rate", fx.yenPerDollar()).put("splits", dates).put("split_window_version",2);
                    scan.put("valuation_evidence", evidence);
                }
                var fx = new UsScreen.Fx(day, evidence.getDouble("fx_rate"));
                var splitDates = evidence.getJSONObject("splits");
                var splits = new java.util.HashMap<String, LocalDate>();
                var symbols = splitDates.keys();
                while (symbols.hasNext()) {
                    var symbol = symbols.next();
                    splits.put(symbol, LocalDate.parse(splitDates.getString(symbol)));
                }
                var screenInputs = new JSONObject(priceHistory.data().toString()).put("device_diagnostics", true);
                ledger = UsDeviceFinancials.screen(day, provider, hash, results, prices, fx, splits, screenInputs);
                scan.put("history_digest", priceHistory.digest());
                DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                        "米国株価履歴 · " + priceHistory.source() + " · 取引日 " + day
                                + " · " + scan.optString("history_summary", "蓄積・照合待ち"));
                scan.put("ledger", ledger).remove("retained_ledger");
                scan.remove("progressive_ledger");
                scan.remove("progressive_evaluated");
                if (day.toString().equals(scan.optString("coverage_listing_date"))) {
                    try {
                        var summary = UsDeviceFinancials.scopedAssessment(day, provider, hash, scan, prices, fx, splits, priceHistory.data());
                        UsDailyWorker.writeSnapshot(new AtomicFile(new File(directory, "us-assessment.json")), summary);
                        DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                                "米国株全監視対象の判定集計 · " + summary);
                    } catch (IOException | JSONException unavailable) {
                        DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE, "米国株全監視対象の判定集計を保留 · " + unavailable.getClass().getSimpleName());
                    }
                }
                scan.remove("supplement_recheck");
                UsDailyWorker.writeSnapshot(checkpoint, scan);
            }
            var measured = ledger.getJSONObject("reference_screen").optJSONObject("diagnostics");
            if (rebuilt && measured != null && measured.optInt("assessment_count_version") == UsDeviceFinancials.ASSESSMENT_COUNT_VERSION) {
                var scope = scan.optJSONArray("coverage_symbols");
                String scopedCloses = "未確認";
                if (scope != null && day.toString().equals(scan.optString("coverage_listing_date"))) {
                    var matched = new java.util.HashSet<String>();
                    for (int i = 0; i < scope.length(); i++) {
                        String symbol = scope.optString(i);
                        if (prices.containsKey(symbol)) matched.add(symbol);
                    }
                    scopedCloses = Integer.toString(matched.size());
                }
                DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                    "米国株判定可能数実測 · 取引日 " + day
                    + " · 上場対象 " + (scope == null ? "未確認" : scope.length())
                    + " · 上場対象内の終値 " + scopedCloses
                    + " · 取得元の全終値 " + prices.size()
                    + " · 厳格判定 " + measured.getInt("strict_assessed")
                    + " · 柔軟判定追加 " + measured.getInt("partial_assessed")
                    + " · 合計 " + measured.getInt("total_assessed")
                    + " · 予算内三段階該当（標準設定） " + measured.getInt("total_eligible_default")
                    + " · 柔軟三段階内訳 " + measured.getJSONArray("flexible_tiers"));
            }
            var missingReasons = UsDeviceFinancials.fetchHoldCounts(scan);
            if (rebuilt && !missingReasons.isEmpty()) DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                    "SEC財務未取得の理由別集計 · " + missingReasons);
            // The ledger and prior quote identify the work already published for this session.
            // A delayed repair or another close-worker wake can enter the same checkpoint.
            String budgetInput = latestSession ? priorBudgetInput(directory) : "";
            boolean budgetCached = latestSession && !rebuilt && budgetCoolingDown(scan, budgetInput,
                    System.currentTimeMillis());
            var budget = latestSession && !budgetCached
                    ? prepareBudget(quote, ledger, directory, day, hash, preferences) : null;
            synchronized (UsDailyWorker.QUOTE_LOCK) {
                if (networkStopped()) return paused();
                if (!hash.equals(UsReferenceAlerts.sha256(closeFile.readFully()))) {
                    if (!networkStopped()) enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE);
                    return Result.success();
                }
                publishCoverage(preferences, closeFile, scan, prices.keySet(), verifiedListings);
                if (!UsDailyWorker.applyFinancialScreen(context, preferences, ledger, day, provider, hash, this::networkStopped)) {
                    return networkStopped() ? paused() : Result.retry();
                }
                var estimated = ledger.optJSONObject("estimated_value");
                if (estimated != null) publishEstimated(context, preferences, estimated, day, latestSession, this::networkStopped);
                if (!networkStopped()) {
                    UsDailyWorker.screenRepairProgress(preferences, quote, ledger, day);
                    if (latestSession && !budgetCached
                            && !applyBudget(context, preferences, day, budget)) return networkStopped() ? paused() : Result.retry();
                    if (budget != null && budget.retry() && getRunAttemptCount() < MAX_BUDGET_RETRIES) {
                        return Result.retry();
                    }
                    if (budget != null && budget.official().more() && !budget.retry()) {
                        enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE);
                        return Result.success();
                    }
                    if (latestSession && !budgetCached) {
                        scan.put("budget_input", budgetInput)
                                .put("budget_retry_after", System.currentTimeMillis() + REPAIR_DELAY);
                        UsDailyWorker.writeSnapshot(checkpoint, scan);
                    }
                }
            }
            if (networkStopped()) return paused();
            if (latestSession && scan.optLong("repair_after") == 0 && scan.optInt("repair_round") < REPAIR_ROUNDS
                    && repairTargets(scan).length() > 0) {
                scan.put("repair_after", System.currentTimeMillis() + REPAIR_DELAY);
                UsDailyWorker.writeSnapshot(checkpoint, scan);
                enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE, REPAIR_DELAY);
            }
            DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                    "SEC財務の今回の処理が完了 · 取引日 " + day + " · 判定記録を保存");
            return Result.success();
        } catch (FileNotFoundException absent) {
            // The US daily-close worker will enqueue us again after it saves quotes.
            // Keep this distinct from a genuine SEC fetch success in diagnostics.
            DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                    "米国株終値の保存待ち · SEC財務の取得は未開始");
            return Result.success();
        } catch (SecAccess.MissingContactException absent) {
            // A real SEC contact must be supplied in Settings; retrying cannot fix this.
            DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                    "SEC連絡先未設定 · 設定後に取得を再開");
            MarketFreshness.US_FINANCE.waiting(preferences.edit(),
                    MarketFreshness.Phase.FINANCE, attemptedDay)
                    .putString(UsDailyWorker.PRIVATE_STATUS, "SEC連絡先を設定すると米国株の財務取得を開始します")
                    .apply();
            return Result.success();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return Result.retry();
        } catch (IOException | JSONException | DateTimeParseException unavailable) {
            if (networkStopped()) return paused();
            boolean secAccessDenied = unavailable instanceof UsDailyWorker.HttpStatus http
                    && http != disclosureThrottle && http.code == 403 && SecAccess.isSecHost(lastHttpErrorHost);
            if (unavailable instanceof UsDailyWorker.HttpStatus http) {
                DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                        "米国株財務取得先 " + lastHttpErrorHost + " · HTTP " + http.code
                                + (secAccessDenied ? " · SECアクセス拒否・再試行を停止" : " · 次回の再試行待ち"));
            } else {
                DiagnosticLog.recordError(context, DiagnosticLog.Area.US_FINANCE,
                        "SEC財務の取得・解析", unavailable);
            }
            String progress = preferences.getString(UsDailyWorker.PRIVATE_STATUS, "");
            synchronized (UsDailyWorker.QUOTE_LOCK) {
                var market = MarketFreshness.US_FINANCE;
                var latest = market.target(preferences);
                if (latest == null || attemptedDay == null || !latest.isAfter(attemptedDay)) {
                    var edit = market.waiting(preferences.edit(), MarketFreshness.Phase.ERROR, attemptedDay);
                    if (!progress.endsWith(" · 再試行待ち")) {
                        edit.putString(UsDailyWorker.PRIVATE_STATUS,
                                (progress.isEmpty() ? "米国株の財務データ待ち" : progress) + " · 再試行待ち");
                    }
                    edit.apply();
                }
            }
            // SEC 403 is not transient; repeatedly retrying it violates fair-access intent.
            // An explicit contact-settings save schedules a fresh attempt instead.
            return secAccessDenied ? Result.success() : Result.retry();
        }
    }

    private static final int PROGRESSIVE_POOL_VERSION = 1;

    static boolean shouldEvaluateProgressive(JSONObject scan, int size) {
        int evaluated = scan.optInt("progressive_evaluated");
        return size > 0 && (scan.optJSONObject("progressive_ledger") == null
                || scan.optInt("progressive_engine") != UsDeviceFinancials.ASSESSMENT_COUNT_VERSION
                || scan.optInt("progressive_pool_version") != PROGRESSIVE_POOL_VERSION
                || evaluated < 0 || evaluated > size || size - evaluated >= (evaluated >= 1_000 ? 300 : 100));
    }

    private void publishProgressive(Context context, SharedPreferences prefs, AtomicFile checkpoint,
                                    AtomicFile quoteFile, JSONObject scan, JSONArray results,
                                    LocalDate day, String provider, String hash, Map<String, BigDecimal> prices,
                                    PriceHistory history) throws IOException, JSONException {
        if (scan.has("ledger") || scan.has("retained_ledger") || results.length() == 0) return;
        var ledger = scan.optJSONObject("progressive_ledger");
        // Rebuild the entire available peer pool at each publication boundary.
        if (shouldEvaluateProgressive(scan, results.length())) {
            long started = android.os.SystemClock.elapsedRealtime();
            var evidence = scan.optJSONObject("valuation_evidence");
            if (evidence == null || evidence.optInt("split_window_version") != 2) {
                var fx = tradeDateFx(new JSONArray(download.get(
                        FX + "&from=" + day.minusDays(UsScreen.FX_LOOKBACK_DAYS) + "&to=" + day)), day);
                evidence = new JSONObject().put("fx_rate", fx.yenPerDollar())
                        .put("splits", splitEvidence(scan, day)).put("split_window_version", 2);
                scan.put("valuation_evidence", evidence);
            }
            if (networkStopped()) return;
            var pool = new JSONArray();
            var poolPrices = new java.util.HashMap<String, BigDecimal>();
            for (int index = 0; index < results.length(); index++) {
                var row = results.getJSONObject(index);
                String symbol = row.getString("symbol");
                if (!prices.containsKey(symbol)) continue;
                pool.put(row);
                poolPrices.put(symbol, prices.get(symbol));
            }
            var splits = new java.util.HashMap<String, LocalDate>();
            var dates = evidence.getJSONObject("splits");
            for (String symbol : poolPrices.keySet())
                if (dates.has(symbol)) splits.put(symbol, LocalDate.parse(dates.getString(symbol)));
            var change = UsDeviceFinancials.screen(day, provider, hash, pool, poolPrices,
                    new UsScreen.Fx(day, evidence.getDouble("fx_rate")), splits, history.data());
            // Replace, never union: an earlier observation may no longer be valid.
            ledger = mergeProgressive(null, change);
            scan.put("progressive_ledger", ledger).put("progressive_evaluated", results.length())
                    .put("progressive_engine", UsDeviceFinancials.ASSESSMENT_COUNT_VERSION)
                    .put("progressive_pool_version", PROGRESSIVE_POOL_VERSION);
            UsDailyWorker.writeSnapshot(checkpoint, scan);
            DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                    "SEC途中判定（全財務比較）"
                            + " · 評価版 " + UsDeviceFinancials.ASSESSMENT_COUNT_VERSION
                            + " · 対象 " + pool.length() + "件 · 累計評価 " + results.length()
                            + "件 · " + (android.os.SystemClock.elapsedRealtime() - started) + "ms");
        }
        synchronized (UsDailyWorker.QUOTE_LOCK) {
            if (networkStopped() || !hash.equals(UsReferenceAlerts.sha256(quoteFile.readFully()))) return;
            var screen = ledger.getJSONObject("reference_screen");
            DiagnosticLog.record(context, DiagnosticLog.Area.US_FINANCE,
                    "米国株段階公開 · " + day + " · 正式 " + screen.getJSONArray("observations").length() + "件");
            var snapshot = coverage(scan, prices.keySet());
            if (snapshot != null) {
                MarketCoverage.US.track(prefs, prefs.edit(), snapshot, false).apply();
                UsDailyWorker.writeSnapshot(new AtomicFile(new File(context.getNoBackupFilesDir(), "us-assessment.json")),
                        new JSONObject().put("trading_date_et", day.toString())
                                .put("close_sha256", hash).put("progressive", true)
                                .put("scope", snapshot.target()).put("closes", snapshot.closed())
                                .put("total_assessed", snapshot.assessed()));
            }
            UsDailyWorker.applyFinancialScreen(context, prefs, ledger, day, provider, hash, this::networkStopped);
        }
    }

    static JSONObject mergeProgressive(JSONObject previous, JSONObject change) throws JSONException {
        if (previous != null && (!previous.getString("trading_date_et").equals(change.getString("trading_date_et"))
                || !previous.getString("close_provider").equals(change.getString("close_provider"))
                || !previous.getString("close_sha256").equals(change.getString("close_sha256"))))
            throw new JSONException("Cannot merge different US market snapshots");
        var reference = change.getJSONObject("reference_screen");
        var observations = new java.util.LinkedHashMap<String, JSONObject>();
        var combined = new JSONObject();
        for (JSONObject source : previous == null ? java.util.List.of(change) : java.util.List.of(previous, change)) {
            var screen = source.getJSONObject("reference_screen");
            var rows = screen.getJSONArray("observations");
            for (int i = 0; i < rows.length(); i++) {
                var row = rows.getJSONObject(i);
                observations.put(row.getString("symbol"), row);
            }
            var meters = screen.getJSONObject("meter_rows");
            for (var keys = meters.keys(); keys.hasNext();) {
                String key = keys.next();
                combined.put(key, meters.get(key));
            }
        }
        reference.put("observations", new JSONArray(observations.values())).put("meter_rows", combined)
                .put("progressive", true).remove("diagnostics");
        return change.put("progressive", true);
    }

    static JSONArray repairTargets(JSONObject scan) throws JSONException {
        var results = scan.getJSONArray("results");
        var targets = scan.getJSONArray("targets");
        var ledger = scan.optJSONObject("ledger");
        var holds = ledger == null ? null : ledger.optJSONArray("split_holds");
        var splitHolds = new HashSet<String>();
        if (holds != null) {
            for (int index = 0; index < holds.length(); index++) splitHolds.add(holds.getString(index));
        }
        var ready = new HashSet<String>();
        var repair = new JSONArray();
        var fetchHolds = scan.optJSONObject("fetch_holds");
        for (int index = 0; index < results.length(); index++) {
            var row = results.getJSONObject(index);
            var symbol = row.getString("symbol");
            ready.add(symbol);
            if (splitHolds.contains(symbol)) repair.put(row);
        }
        for (int index = 0; index < targets.length(); index++) {
            var target = targets.getJSONObject(index);
            String symbol = target.getString("symbol");
            String reason = fetchHolds == null ? "" : fetchHolds.optString(symbol, "");
            if (!ready.contains(symbol) && retrySameSession(reason)) repair.put(target);
        }
        return repair;
    }

    // A complete response with missing/ambiguous dated facts is not a transport failure.
    // Revisit on the next session; do not repeatedly download unchanged companyfacts today.
    static boolean retrySameSession(String reason) {
        return reason == null || reason.isEmpty() || "unknown".equals(reason)
                || "invalid_sec_payload".equals(reason) || "sec_payload_timeout".equals(reason);
    }

    static boolean prepareRepair(JSONObject scan) throws JSONException {
        if (scan.optJSONObject("ledger") == null || scan.optInt("repair_round") >= REPAIR_ROUNDS) return false;
        var repair = repairTargets(scan);
        if (repair.length() == 0) return false;
        var wanted = new HashSet<String>();
        for (int index = 0; index < repair.length(); index++) wanted.add(repair.getJSONObject(index).getString("symbol"));
        var rows = scan.getJSONArray("results");
        var retained = new JSONArray();
        for (int index = 0; index < rows.length(); index++) {
            var row = rows.getJSONObject(index);
            if (!wanted.contains(row.getString("symbol"))) retained.put(row);
        }
        scan.put("targets", repair).put("results", retained).put("cursor", 0).put("reused", retained.length())
                .put("repair_round", scan.optInt("repair_round") + 1).remove("repair_after");
        scan.put("retained_ledger", scan.getJSONObject("ledger")).remove("ledger");
        scan.remove("budget_input");
        scan.remove("budget_retry_after");
        return true;
    }

    private static int estimatedLimit(SharedPreferences state) {
        return UsEstimatedValue.dailyLimit(state.getInt(UsEstimatedValue.LIMIT,
                state.getBoolean(UsEstimatedValue.NOTIFY, false) ? 1 : 0));
    }

    static void publishEstimated(Context context, SharedPreferences state, JSONObject snapshot, LocalDate day,
                                 boolean latestSession, java.util.function.BooleanSupplier stopped)
            throws IOException, JSONException {
        UsDailyWorker.writeSnapshot(new AtomicFile(new File(context.getNoBackupFilesDir(), UsEstimatedValue.SNAPSHOT)), snapshot);
        if (latestSession && !stopped.getAsBoolean()) notifyEstimated(context, state, snapshot, day, stopped);
    }

    static void notifyEstimated(Context context, SharedPreferences state, JSONObject snapshot, LocalDate day,
                                java.util.function.BooleanSupplier stopped) throws JSONException {
        if (estimatedLimit(state) == 0 || !ScanWorker.alertBlockReason(context).isEmpty()) return;
        var candidates = snapshot.getJSONArray("candidates");
        String key = "us_estimated_sent_" + day;
        var sent = new java.util.HashSet<>(state.getStringSet(key, java.util.Set.of()));
        var recent = new java.util.HashSet<String>();
        for (int i = 0; i <= 3; i++) {
            LocalDate recentDay = day.minusDays(i);
            String prior = state.getString("us_estimated_symbol_" + recentDay, "");
            if (i == 0 && !prior.isEmpty()) sent.add(prior);
            if (i > 0) {
                if (!prior.isEmpty()) recent.add(prior);
                recent.addAll(state.getStringSet("us_estimated_sent_" + recentDay, java.util.Set.of()));
            }
        }
        if (sent.size() >= estimatedLimit(state)) return;
        var names = UsCompanyNames.read(context);
        for (int i = 0; i < candidates.length(); i++) {
            if (stopped.getAsBoolean() || sent.size() >= estimatedLimit(state)) return;
            var item = candidates.getJSONObject(i);
            if (!UsEstimatedValue.eligible(item, sent, recent)) continue;
            String symbol = item.getString("symbol");
            String name = names.getOrDefault(symbol, symbol);
            String title = "推定割安 · " + (name.equals(symbol) ? symbol : name + " (" + symbol + ")");
            String receipt = ScanWorker.notificationReceipt("US estimated value", day + "/" + symbol);
            int notificationId = 0x55000000 | (receipt.hashCode() & 0x00ffffff);
            if (!ScanWorker.postNotification(context, notificationId, title, UsEstimatedValue.detail(item), receipt,
                    () -> !stopped.getAsBoolean() && sent.size() < estimatedLimit(state))) return;
            sent.add(symbol);
            var edit = state.edit().putStringSet(key, new java.util.HashSet<>(sent));
            for (String savedKey : state.getAll().keySet()) {
                if (savedKey.startsWith("us_estimated_sent_") && savedKey.compareTo("us_estimated_sent_" + day.minusDays(3)) < 0)
                    edit.remove(savedKey);
            }
            if (!edit.commit()) return;
        }
    }

    private static UsListingHistory.DatedScope coverageScope(File directory, LocalDate day,
                                                            UsMarketCoverage.Directory nyse,
                                                            UsMarketCoverage.Directory nasdaq) {
        try {
            var saved = UsListingHistory.remember(directory, nyse, nasdaq);
            return UsListingHistory.coverageScope(saved, day, nyse, nasdaq);
        } catch (JSONException unavailable) {
            return null;
        }
    }

    private static void saveCoverageScope(JSONObject scan, UsListingHistory.DatedScope scope) throws JSONException {
        if (scope != null) scan.put("coverage_symbols", new JSONArray(scope.symbols()));
        scan.put("coverage_listing_date", scope == null ? "" : scope.day().toString());
    }

    private static void publishCoverage(android.content.SharedPreferences preferences, AtomicFile closeFile,
                                        JSONObject scan, Set<String> closes, Set<String> verified) {
        try {
            if (scan.optBoolean("supplement_recheck") && scan.optJSONObject("ledger") == null) return;
            var snapshot = coverage(scan, closes, verified);
            if (snapshot == null) return;
            synchronized (UsDailyWorker.QUOTE_LOCK) {
                if (!scan.getString("hash").equals(UsReferenceAlerts.sha256(closeFile.readFully()))) return;
                MarketCoverage.US.track(preferences, preferences.edit(), snapshot,
                        scan.optJSONObject("ledger") != null).apply();
            }
        } catch (IOException | JSONException | DateTimeParseException unavailable) {
            // The previous dated coverage remains available while this snapshot cannot be verified.
        }
    }

    static MarketCoverage.Snapshot savedProgressiveCoverage(Context context) {
        try {
            var directory = context.getNoBackupFilesDir();
            byte[] raw = UsDailyWorker.readQuote(new AtomicFile(new File(directory, "us-daily-closes.json")));
            var quote = new JSONObject(new String(raw, java.nio.charset.StandardCharsets.UTF_8));
            var file = new AtomicFile(new File(directory, "us-sec-financials.json"));
            var scan = new JSONObject(new String(file.readFully(), java.nio.charset.StandardCharsets.UTF_8));
            var ledger = scan.optJSONObject("progressive_ledger");
            String day = quote.getString("trading_date_et");
            if (scan.optJSONObject("ledger") != null || scan.optJSONObject("retained_ledger") != null
                    || ledger == null || !ledger.optBoolean("progressive")
                    || !day.equals(scan.optString("day")) || !day.equals(scan.optString("coverage_listing_date"))
                    || !day.equals(ledger.optString("trading_date_et"))
                    || !quote.getString("source").equals(ledger.optString("close_provider"))
                    || !UsReferenceAlerts.sha256(raw).equals(scan.optString("hash"))) return null;
            return coverage(scan, UsDeviceFinancials.prices(quote.getJSONArray("closes")).keySet());
        } catch (IOException | JSONException | java.time.DateTimeException unavailable) {
            return null;
        }
    }

    static boolean formallyScreened(JSONObject financial, UsReferenceAlerts.Observation observation) {
        return observation != null && (financial == null || !financial.optBoolean("partial_value")
                || "partial_assessed".equals(observation.status()));
    }

    static MarketCoverage.Snapshot coverage(JSONObject scan, Set<String> closes) throws JSONException {
        return coverage(scan, closes, null);
    }

    static MarketCoverage.Snapshot coverage(JSONObject scan, Set<String> closes, Set<String> verified) throws JSONException {
        var scope = scan.optJSONArray("coverage_symbols");
        if (scope == null) return null;
        var ordinary = new HashSet<String>();
        for (int index = 0; index < scope.length(); index++) ordinary.add(scope.getString(index));
        var reasons = new java.util.HashMap<String, MarketCoverage.Reason>();
        for (String symbol : ordinary) reasons.put(symbol, MarketCoverage.Reason.IDENTIFICATION);
        var targets = scan.getJSONArray("targets");
        for (int index = 0; index < targets.length(); index++) {
            reasons.put(targets.getJSONObject(index).getString("symbol"), MarketCoverage.Reason.FINANCIALS);
        }
        var results = scan.getJSONArray("results");
        for (int index = 0; index < results.length(); index++) {
            reasons.put(results.getJSONObject(index).getString("symbol"), MarketCoverage.Reason.VALUATION);
        }

        var ledger = scan.optJSONObject("ledger");
        if (ledger == null) ledger = scan.optJSONObject("retained_ledger");
        if (ledger == null) ledger = scan.optJSONObject("progressive_ledger");
        Set<String> screened = Set.of();
        var day = LocalDate.parse(scan.getString("day"));
        if (UsReferenceAlerts.hasTradeDateFx(ledger, day)
                && day.toString().equals(ledger.optString("trading_date_et"))
                && scan.getString("hash").equals(ledger.optString("close_sha256"))) {
            var observations = UsReferenceAlerts.read(ledger).rows();
            screened = new HashSet<>(observations.keySet());
            for (int index = 0; index < results.length(); index++) {
                var row = results.getJSONObject(index);
                var observation = observations.get(row.getString("symbol"));
                if (row.optBoolean("partial_value")
                        && !formallyScreened(row, observation)) {
                    screened.remove(row.getString("symbol"));
                    reasons.put(row.getString("symbol"), MarketCoverage.Reason.FINANCIALS);
                } else if (UsDeviceFinancials.nonPositiveFinancials(row)) {
                    reasons.put(row.getString("symbol"), MarketCoverage.Reason.NON_POSITIVE_FINANCIALS);
                }
            }
            var splits = ledger.optJSONArray("split_holds");
            if (splits != null) {
                for (int index = 0; index < splits.length(); index++) {
                    reasons.put(splits.getString(index), MarketCoverage.Reason.CORPORATE_ACTION);
                }
            }
        }

        var failed = scan.optString("coverage_failed");
        if (!failed.isEmpty()) reasons.put(failed, MarketCoverage.Reason.DOWNLOAD);
        if (verified != null) {
            for (String symbol : ordinary) {
                if (!closes.contains(symbol) && !verified.contains(symbol)) {
                    reasons.put(symbol, MarketCoverage.Reason.DATED_LISTING);
                }
            }
        }
        return MarketCoverage.build(day, LocalDate.parse(scan.getString("coverage_listing_date")),
                ordinary, closes, screened, reasons);
    }

    record BudgetCheck(UsPriceOnlyBudget.Result result, String cursor, boolean retry,
                       UsNasdaqRecovery.Result official, boolean exactListings) {
        BudgetCheck(UsPriceOnlyBudget.Result result, String cursor, boolean retry) {
            this(result, cursor, retry, UsNasdaqRecovery.Result.empty(), false);
        }
    }

    static UsScreen.Fx tradeDateFx(JSONArray rates, LocalDate day) throws JSONException {
        var fx = UsScreen.readFx(rates, day);
        if (!day.equals(fx.date())) throw new JSONException("US financial screen is waiting for trade-date FX");
        return fx;
    }

    private static String priorBudgetInput(File directory) {
        try {
            var prior = new AtomicFile(new File(directory, UsDailyWorker.PREVIOUS_QUOTE_FILE));
            return UsReferenceAlerts.sha256(UsDailyWorker.readQuote(prior));
        } catch (IOException absent) {
            return "prior-unavailable";
        }
    }

    static boolean budgetCoolingDown(JSONObject scan, String priorInput, long now) {
        return priorInput.equals(scan.optString("budget_input"))
                && scan.optLong("budget_retry_after") > now;
    }

    private BudgetCheck prepareBudget(JSONObject quote, JSONObject ledger, File directory,
                                      LocalDate day, String hash, android.content.SharedPreferences state) {
        if (networkStopped()) return null;
        var expected = UsDailyCloses.onOrBeforeTradingDay(UsDailyCloses.mostRecentEligibleDay(Instant.now()));
        if (!day.equals(expected)) return null;
        try {
            var priorFile = new AtomicFile(new File(directory, UsDailyWorker.PREVIOUS_QUOTE_FILE));
            byte[] previousBytes = UsDailyWorker.readQuote(priorFile);
            var previous = new JSONObject(new String(previousBytes, StandardCharsets.UTF_8));
            var priorDay = UsPriceOnlyBudget.previousSession(day);
            if (!priorDay.toString().equals(previous.optString("trading_date_et"))
                    || !quote.getString("source").equals(previous.optString("source"))) return null;
            var nasdaq = listings("nasdaqlisted.txt", true);
            var nyse = listings("otherlisted.txt", false);
            var scope = UsListingHistory.scope(UsListingHistory.remember(directory, nyse, nasdaq), priorDay, day, nyse, nasdaq);
            var rates = new JSONArray(download.get(FX + "&from=" + priorDay + "&to=" + day));
            var financial = UsReferenceAlerts.read(ledger);
            if (!hash.equals(financial.hash())) return null;
            var budget = UsPriceOnlyBudget.compare(previous, quote, rates, scope.ordinary(), financial, expected);
            if (!UsPriceOnlyBudget.canCorroborateDolt(previous, quote)) {
                return new BudgetCheck(budget, "", false, UsNasdaqRecovery.Result.empty(), scope.exactDates());
            }
            Set<String> sent = sentBudgetSymbols(state, day);
            String cursor = day.toString().equals(state.getString(BUDGET_CURSOR_DAY, ""))
                    ? state.getString(BUDGET_CURSOR, "") : "";
            BudgetCheck primary = new BudgetCheck(budget, cursor, false);
            LocalDate asOf = LocalDate.now(UsDailyCloses.NEW_YORK);
            if (!budget.screen().entered().isEmpty()) {
                try {
                    primary = corroborateBudget(previous, quote, priorDay, day, asOf, budget, download,
                            this::networkStopped, sent, cursor);
                } catch (IOException | JSONException unavailable) {
                    primary = new BudgetCheck(budget, cursor, unavailable instanceof IOException);
                }
            }
            UsNasdaqRecovery.Result official = UsNasdaqRecovery.Result.empty();
            try {
                if (!primary.retry()) {
                    String key = hash + ":" + UsReferenceAlerts.sha256(previousBytes);
                    official = recoverOfficial(previous, quote, scope.nasdaq(), financial, priorDay, day, asOf, rates, state, key);
                }
            } catch (IOException unavailable) {
                official = new UsNasdaqRecovery.Result(PriceOnlyScreen.Result.empty(), true, false);
            } catch (JSONException invalid) {
                // Keep normal alerts when the supplementary dates or market evidence cannot be validated.
            }
            return new BudgetCheck(primary.result(), primary.cursor(), primary.retry() || official.retry(), official, scope.exactDates());
        } catch (IOException | JSONException | DateTimeParseException unavailable) {
            return null;
        }
    }

    private UsNasdaqRecovery.Result recoverOfficial(JSONObject previous, JSONObject latest,
            Set<String> nasdaq, UsReferenceAlerts.Screen financial, LocalDate priorDay,
            LocalDate day, LocalDate asOf, JSONArray rates, android.content.SharedPreferences state, String key)
            throws IOException, JSONException {
        var before = UsDeviceFinancials.prices(previous.getJSONArray("closes"));
        var after = UsDeviceFinancials.prices(latest.getJSONArray("closes"));
        var missing = UsNasdaqRecovery.missing(nasdaq, financial.rows().keySet(), before.keySet(), after.keySet());
        if (missing.isEmpty()) return UsNasdaqRecovery.Result.empty();
        var oldFx = tradeDateFx(rates, priorDay);
        var newFx = tradeDateFx(rates, day);
        var splits = UsDoltCloses.allSplits(priorDay, asOf, url -> new JSONObject(download.get(url)));
        var nasdaqSplits = UsNasdaqCloseCheck.splits(
                new JSONObject(download.get(UsNasdaqCloseCheck.splitCalendarUrl(priorDay))), priorDay, asOf);
        JSONObject receipts = new JSONObject();
        if (key.equals(state.getString(NOCP_PAIR_KEY, ""))) {
            try {
                receipts = new JSONObject(state.getString(NOCP_RECEIPTS, "{}"));
            } catch (JSONException invalid) {
                // A corrupt local cache can be revalidated from Nasdaq.
            }
        }
        var result = UsNasdaqRecovery.check(missing, priorDay, day, oldFx, newFx, splits.keySet(), nasdaqSplits,
                receipts, download, this::networkStopped);
        state.edit().putString(NOCP_PAIR_KEY, key).putString(NOCP_RECEIPTS, receipts.toString()).apply();
        return result;
    }

    static BudgetCheck corroborateBudget(JSONObject previous, JSONObject quote, LocalDate priorDay,
                                        LocalDate day, LocalDate asOf, UsPriceOnlyBudget.Result budget,
                                        Download download, BooleanSupplier stopped, Set<String> sent, String cursor)
            throws IOException, JSONException {
        var splits = UsDoltCloses.allSplits(priorDay, asOf, url -> new JSONObject(download.get(url)));
        var nasdaqSplits = UsNasdaqCloseCheck.splits(
                new JSONObject(download.get(UsNasdaqCloseCheck.splitCalendarUrl(priorDay))), priorDay, asOf);
        var before = UsDeviceFinancials.prices(previous.getJSONArray("closes"));
        var latest = UsDeviceFinancials.prices(quote.getJSONArray("closes"));
        var matched = new HashSet<>(sent);
        var queue = new ArrayList<>(budget.screen().entered().stream()
                .map(PriceOnlyScreen.BudgetEntry::code)
                .filter(symbol -> !sent.contains(symbol) && !UsNasdaqCloseCheck.hasSplit(splits.keySet(), symbol)
                        && !UsNasdaqCloseCheck.hasSplit(nasdaqSplits, symbol)
                        && UsNasdaqCloseCheck.url(symbol, priorDay, day) != null)
                .toList());
        queue.sort(Comparator.comparing((String symbol) -> symbol.compareTo(cursor) <= 0)
                .thenComparing(Comparator.naturalOrder()));
        boolean retry = queue.size() > MAX_NASDAQ_CHECKS;
        String last = cursor;
        for (String symbol : queue.subList(0, Math.min(MAX_NASDAQ_CHECKS, queue.size()))) {
            if (stopped.getAsBoolean()) break;
            last = symbol;
            try {
                String url = UsNasdaqCloseCheck.url(symbol, priorDay, day);
                if (UsNasdaqCloseCheck.matches(new JSONObject(download.get(url)), symbol, priorDay, before.get(symbol),
                        day, latest.get(symbol))) matched.add(symbol);
            } catch (UsDailyWorker.HttpStatus unavailable) {
                if (unavailable.code == 429) {
                    retry = true;
                    break;
                }
                if (unavailable.code >= 500) retry = true;
            } catch (IOException unavailable) {
                retry = true;
            } catch (JSONException invalid) {
                // A malformed second quote cannot confirm this symbol.
            }
        }
        return new BudgetCheck(budget.corroborated(matched), last, retry);
    }

    private static Set<String> sentBudgetSymbols(android.content.SharedPreferences state, LocalDate day) {
        return day.toString().equals(state.getString(BUDGET_SENT_DAY, ""))
                ? new HashSet<>(state.getStringSet(BUDGET_SENT_SYMBOLS, Set.of())) : new HashSet<>();
    }

    private static boolean applyBudget(Context context, android.content.SharedPreferences state, LocalDate day,
                                       BudgetCheck check) {
        var budget = check == null ? null : check.result();
        var date = day.toString();
        var status = state.edit().putString(UsDailyWorker.PRICE_ONLY_DAY, date);
        if (budget == null || (budget.screen().assessed() == 0 && check.official().screen().assessed() == 0)) {
            status.putString(UsDailyWorker.PRICE_ONLY_STATUS, "株価だけの予算判定は終値・上場一覧・当日為替の照合待ち").apply();
            return true;
        }
        var result = budget.screen();
        var official = check.official().screen();
        var entries = new ArrayList<>(budget.notificationEntries());
        entries.addAll(official.entered());
        String summary = "財務または株価で一次判定 " + (budget.combinedAssessed() + official.assessed()) + " / " + budget.listed()
                + "銘柄 · うち株価だけ " + (result.assessed() + official.assessed()) + "銘柄"
                + "\n株価だけで100株10万円以下に入った " + result.entered().size() + "銘柄";
        if (!check.exactListings()) summary += "\n上場一覧は比較2日分の履歴が揃うまで参考集計";
        if (!budget.verifiedPriceBasis()) {
            summary += " · 2つの取得元で終値一致 " + budget.notificationEntries().size()
                    + "銘柄 · 照合待ち " + (result.entered().size() - budget.notificationEntries().size()) + "銘柄";
        }
        if (official.assessed() > 0) summary += "\nNasdaq公式終値2日分で追加判定 " + official.assessed()
                + "銘柄 · 予算入り " + official.entered().size() + "銘柄";
        if (!entries.isEmpty()) {
            summary += "\n予算入り "
                    + String.join("、", entries.stream().map(PriceOnlyScreen.BudgetEntry::code).toList());
        }
        // Persist the complete verified candidate set separately from the
        // notification's "new since last sent" subset. It must survive process
        // death and remain inspectable without network access.
        var saved = new org.json.JSONArray();
        var officialCodes = new HashSet<String>();
        for (var item : official.entered()) officialCodes.add(item.code());
        var unique = new java.util.TreeMap<String, PriceOnlyScreen.BudgetEntry>();
        for (var item : entries) unique.put(item.code(), item);
        for (var item : unique.values()) {
            var row = new org.json.JSONObject();
            try {
                row.put("code", item.code());
                row.put("yen", item.yen().stripTrailingZeros().toPlainString());
                row.put("source", officialCodes.contains(item.code()) ? "Nasdaq公式終値" : "DoltHubとNasdaq照合");
                saved.put(row);
            } catch (org.json.JSONException invalid) {
                return false;
            }
        }
        status.putString(UsDailyWorker.PRICE_ONLY_STATUS, summary)
                .putString(BUDGET_RESULTS_DAY, date)
                .putString(BUDGET_RESULTS, saved.toString()).apply();
        String blocked = ScanWorker.alertBlockReason(context);
        DiagnosticLog.record(context, DiagnosticLog.Area.ALERT, "米国株の参考予算条件入り "
                + entries.size() + "件 · " + (blocked.isEmpty() ? "通知許可あり" : blocked));
        if (!blocked.isEmpty()) return true;
        var sent = sentBudgetSymbols(state, day);
        var progress = state.edit().putString(BUDGET_CURSOR_DAY, date).putString(BUDGET_CURSOR, check.cursor());
        var pending = pendingBudgetEntries(entries, sent);
        if (pending.isEmpty()) return progress.commit();
        var detail = new StringBuilder(day + "の終値と同日の為替で100株の購入額を計算（手数料別）");
        var officialEntries = new HashSet<>(official.entered());
        if (!budget.verifiedPriceBasis() && pending.stream().anyMatch(entry -> !officialEntries.contains(entry)))
            detail.append("\nDoltHubとNasdaq公開履歴を照合した参考通知");
        var issuerNames = UsCompanyNames.read(context);
        for (var entry : pending) {
            String name = issuerNames.get(entry.code());
            detail.append("\n").append(entry.code());
            if (name != null) detail.append(" (").append(name).append(")");
            detail.append(" · ").append(entry.yen().stripTrailingZeros().toPlainString()).append("円");
            if (officialEntries.contains(entry)) detail.append("（Nasdaq公式終値）");
        }
        if (!ScanWorker.postNotification(context, BUDGET_NOTIFICATION_ID,
                "米国株・参考 100株10万円以下に入った " + pending.size() + "銘柄", detail.toString())) return false;
        for (var entry : pending) sent.add(entry.code());
        return progress.putString(BUDGET_SENT_DAY, date).putStringSet(BUDGET_SENT_SYMBOLS, sent).commit();
    }

    static List<PriceOnlyScreen.BudgetEntry> pendingBudgetEntries(
            List<PriceOnlyScreen.BudgetEntry> entries, Set<String> sent) {
        var accounted = new HashSet<>(sent);
        var pending = new ArrayList<PriceOnlyScreen.BudgetEntry>();
        for (var entry : entries) {
            if (accounted.add(entry.code())) pending.add(entry);
        }
        return List.copyOf(pending);
    }

    private UsMarketCoverage.Directory listings(String filename, boolean nasdaq)
            throws IOException, JSONException {
        return UsMarketCoverage.directory(download.get(UsMarketCoverage.DIRECTORY + filename), nasdaq);
    }

    private static JSONObject resume(AtomicFile file) throws IOException {
        try {
            var scan = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
            if (scan.optInt("cursor", -1) >= 0
                    && scan.optJSONArray("targets") != null && scan.optJSONArray("results") != null) return scan;
        } catch (FileNotFoundException | JSONException absent) {
            // A missing or damaged local checkpoint starts a fresh scan.
        }
        return null;
    }

    private record PriceHistory(JSONObject data, String digest, String source) {}

    private static PriceHistory priceHistory(Context context, LocalDate day) {
        var cache = new AtomicFile(new File(context.getNoBackupFilesDir(), "us-valuation-history.json"));
        try (var input = cache.openRead()) {
            var saved = readHistory(input, day, "端末キャッシュ");
            if (saved != null) return saved;
        } catch (IOException | JSONException unavailable) {
            // Missing or unusable cache can fall back to a verified APK asset.
        }
        try (var input = context.getAssets().open("us-valuation-history.json")) {
            var bundled = readHistory(input, day, "APK同梱");
            if (bundled != null) return bundled;
        } catch (IOException | JSONException unavailable) {
            // History is auxiliary. Financial screening continues.
        }
        return new PriceHistory(new JSONObject(), "", "検証済み同日履歴なし");
    }

    private JSONObject splitEvidence(JSONObject scan, LocalDate day) throws IOException, JSONException {
        var existing = scan.optJSONObject("valuation_evidence");
        if (existing != null && existing.optInt("split_window_version") == 2
                && existing.optJSONObject("splits") != null) return existing.getJSONObject("splits");
        var prior = scan.optJSONObject("history_split_evidence");
        if (day.toString().equals(scan.optString("history_split_day")) && prior != null) return prior;
        var splits = UsDoltCloses.allSplits(day.minusMonths(16), day, url -> {
            if (networkStopped()) throw new IOException("Worker stopped");
            return new JSONObject(download.get(url));
        });
        var dates = new JSONObject();
        for (var entry : splits.entrySet()) dates.put(entry.getKey(), entry.getValue().toString());
        scan.put("history_split_day", day.toString()).put("history_split_evidence", dates);
        return dates;
    }

    static java.util.List<LocalDate> historySessions(LocalDate day) {
        var sessions = new java.util.ArrayList<LocalDate>();
        if (day.getYear() < 2026 || day.getYear() > 2028 || !UsDailyCloses.tradingDay(day)) return sessions;
        for (var candidate = day; candidate.getYear() >= 2026 && sessions.size() < 21; candidate = candidate.minusDays(1)) {
            if (UsDailyCloses.tradingDay(candidate)) sessions.add(candidate);
        }
        java.util.Collections.reverse(sessions);
        return sessions;
    }

    private static void saveHistoryHold(Context context, JSONObject scan, LocalDate day, int sessions,
                                        String reason) throws JSONException {
        var summary = new JSONObject().put("day", day.toString()).put("sessions", sessions)
                .put("six", 0).put("twenty_one", 0).put("hold", reason);
        scan.put("history_summary", summary);
        var file = new AtomicFile(new File(context.getNoBackupFilesDir(), "us-history-summary.json"));
        try {
            UsDailyWorker.writeSnapshot(file, summary);
        } catch (IOException unavailable) {
            // Optional diagnostics do not gate the upstream history.
        }
    }

    private PriceHistory withLocalHistory(Context context, LocalDate day, String provider,
            Map<String, BigDecimal> prices, JSONObject scan, PriceHistory upstream) {
        try {
            var sessions = historySessions(day);
            var directory = context.getNoBackupFilesDir();
            var store = new UsDailyHistoryStore(new File(directory, UsDailyWorker.PRIVATE_HISTORY_DIR).toPath());
            var benchmark = UsDailyWorker.EXPLORATION_BENCHMARK;
            if (networkStopped()) return upstream;
            int localSessions = store.availablePrefix(sessions);
            if (!prices.containsKey(benchmark) || localSessions < 6) {
                saveHistoryHold(context, scan, day, localSessions,
                        localSessions < 6 ? "insufficient_local_sessions" : "missing_benchmark_close");
                return upstream;
            }
            String revision = store.revision(sessions);
            var rows = scan.optJSONObject("history_local_rows");
            if (rows == null || !revision.equals(scan.optString("history_local_revision"))) {
                var ids = new java.util.HashMap<>(UsListingHistory.sessionSecurityIds(directory, day));
                if (ids.isEmpty()) {
                    saveHistoryHold(context, scan, day, localSessions, "missing_security_identities");
                    return upstream;
                }
                ids.put(benchmark, UsDailyWorker.EXPLORATION_BENCHMARK_ID);
                var splits = splitEvidence(scan, day);
                var actions = new java.util.HashMap<String, UsDailyHistoryStore.Coverage>();
                for (var code : ids.keySet()) {
                    String split = splits.optString(code);
                    actions.put(code, new UsDailyHistoryStore.Coverage(sessions.get(0), day,
                            split.isEmpty() ? Set.of() : Set.of(LocalDate.parse(split))));
                }
                var batch = store.batch(sessions, ids, provider, actions);
                var verified = new java.util.TreeMap<>(UsDailyHistoryBridge.export(batch, prices));
                boolean hasBenchmark = verified.remove(benchmark) != null;
                int six = verified.size();
                long twentyOne = verified.values().stream().filter(row -> Integer.valueOf(21).equals(row.get("sessions"))).count();
                var summary = new JSONObject().put("day", day.toString())
                        .put("sessions", sessions.size() - batch.unavailableDays())
                        .put("six", hasBenchmark ? six : 0).put("twenty_one", hasBenchmark ? twentyOne : 0)
                        .put("benchmark_verified", hasBenchmark);
                scan.put("history_summary", summary);
                try {
                    UsDailyWorker.writeSnapshot(new AtomicFile(new File(directory, "us-history-summary.json")), summary);
                } catch (IOException unavailable) {
                    // Optional diagnostics cannot stop scan or price exploration.
                }
                verified.entrySet().removeIf(row -> !Boolean.TRUE.equals(row.getValue().get("shock")));
                var merged = UsDailyHistoryMerge.merge(day, hasBenchmark, Map.of(), verified, prices);
                rows = merged.added() == 0 ? new JSONObject() : new JSONObject((Map<?, ?>) merged.data().get("price_shocks"));
                scan.put("history_local_revision", revision).put("history_local_rows", rows);
            }
            if (rows.length() == 0) return upstream;
            var merged = new JSONObject(upstream.data().toString());
            merged.put("date", day.toString()).put("benchmark", benchmark);
            var shocks = merged.optJSONObject("price_shocks");
            if (shocks == null) {
                shocks = new JSONObject();
                merged.put("price_shocks", shocks);
            }
            var keys = rows.keys();
            while (keys.hasNext()) {
                var code = keys.next();
                if (UsDeviceFinancials.verifiedPriceShock(day, code, prices.get(code), upstream.data()) == null)
                    shocks.put(code, rows.getJSONObject(code));
            }
            byte[] bytes = merged.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > UsDeviceFinancials.HISTORY_MAX_BYTES) return upstream;
            return new PriceHistory(merged, UsReferenceAlerts.sha256(bytes), "端末の日次終値・急落探索");
        } catch (IOException | JSONException | RuntimeException unavailable) {
            return upstream;
        }
    }

    private static PriceHistory readHistory(java.io.InputStream input, LocalDate day, String source)
            throws IOException, JSONException {
        int limit = UsDeviceFinancials.HISTORY_MAX_BYTES;
        var output = new java.io.ByteArrayOutputStream();
        var buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > limit) return null;
            output.write(buffer, 0, count);
        }
        var raw = output.toByteArray();
        var data = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        if (!day.toString().equals(data.optString("date")) || !"IWV".equals(data.optString("benchmark")))
            return null;
        return new PriceHistory(data, UsReferenceAlerts.sha256(raw), source);
    }

    private JSONObject planScan(String hash, LocalDate day, JSONArray targets, JSONObject previous,
                                UsSecEvidenceStore evidenceStore) throws IOException, JSONException {
        var candidates = new ArrayList<JSONObject>();
        if (UsDeviceFinancials.reuseFrom(previous, day) != null) candidates.add(previous);
        for (var saved : evidenceStore.retained(day)) {
            if (candidates.stream().noneMatch(candidate -> saved.optString("day").equals(candidate.optString("day"))
                    && saved.optInt("reused") <= candidate.optJSONArray("results").length())) candidates.add(saved);
        }
        candidates.sort(java.util.Comparator.comparingInt((JSONObject value) -> value.optJSONArray("results").length()).reversed());
        var verifiedDays = new java.util.HashMap<LocalDate, Set<Integer>>();
        var attemptStatus = new JSONObject();
        var best = UsDeviceFinancials.startScan(hash, day, targets, previous, null);
        boolean providerBackoff = false;
        int retained = 0, waiting = 0;
        for (var candidate : candidates) {
            var since = UsDeviceFinancials.reuseFrom(candidate, day);
            int size = candidate.getJSONArray("results").length();
            retained = Math.max(retained, size);
            if (targets.length() == 0 || size <= best.optInt("reused") || networkStopped()) continue;
            for (var date = since; !date.isAfter(day); date = date.plusDays(1)) {
                if (attemptStatus.has(date.toString()) || networkStopped()) continue;
                if (!UsSecFilingIndex.filingDay(date)) {
                    attemptStatus.put(date.toString(), "scheduled_closed");
                    continue;
                }
                var now = Instant.now();
                var issuers = evidenceStore.index(date, now);
                String status = "verified_cache";
                if (issuers == null && !providerBackoff) {
                    try {
                        issuers = UsSecFilingIndex.issuers(download.get(UsSecFilingIndex.address(date)), date);
                        status = "verified_source";
                        if (date.isBefore(now.atZone(UsDailyCloses.NEW_YORK).toLocalDate())) {
                            try { evidenceStore.storeIndex(date, issuers, now); }
                            catch (IOException | JSONException ignored) { status = "verified_source_cache_write_failed"; }
                        }
                    } catch (UsDailyWorker.HttpStatus failed) {
                        status = "http_" + failed.code;
                        if (failed.code == 401 || failed.code == 403 || failed.code == 429 || failed.code >= 500) {
                            DiagnosticLog.record(getApplicationContext(), DiagnosticLog.Area.US_FINANCE,
                                    "SEC開示索引の確認を保留 · " + date + " · " + status + " · 財務根拠を保持");
                            throw failed;
                        }
                    } catch (IOException | JSONException failed) {
                        status = failed.getClass().getSimpleName();
                        providerBackoff = failed instanceof IOException;
                    }
                } else if (issuers == null) status = "provider_deferred";
                attemptStatus.put(date.toString(), status);
                if (issuers != null) verifiedDays.put(date, issuers);
            }
            var changed = UsSecEvidenceStore.changes(since, day, verifiedDays);
            if (changed == null) {
                waiting = Math.max(waiting, size);
                continue;
            }
            var plan = UsDeviceFinancials.startScan(hash, day, targets, candidate, changed);
            if (plan.optInt("reused") > best.optInt("reused"))
                best = plan.put("evidence_origin_day", since.toString());
        }
        var review = best.getJSONObject("cache_review");
        review.put("preserved_evidence_rows_max_snapshot", retained)
                .put("index_incomplete_rows_max_snapshot", waiting).put("requires_financial_fetch", best.getJSONArray("targets").length());
        return best.put("filing_index_coverage", attemptStatus);
    }

    private UsDailyWorker.HttpStatus disclosureThrottle;
    private int originalDisclosuresRemaining = 3;

    private UsDeviceFinancials.FetchAssessment facts(JSONObject target, LocalDate day, boolean disclosureSuspended,
                                                boolean marketActivityCandidate) throws IOException, JSONException {
        try {
            int cik = target.getInt("cik");
            UsDeviceFinancials.FetchAssessment assessed;
            try {
                var payload = new JSONObject(download.get(String.format(Locale.ROOT, SEC_FACTS, cik)));
                assessed = UsDeviceFinancials.assessFetch(target, payload, day);
            } catch (UsDailyWorker.HttpStatus error) {
                if (error.code != 404) throw error;
                assessed = new UsDeviceFinancials.FetchAssessment(null, "sec_not_found");
            } catch (JSONException invalidIssuer) {
                assessed = new UsDeviceFinancials.FetchAssessment(null, "invalid_sec_payload");
            }
            // Companyfacts absence must not prevent a separately identity-checked
            // submissions lookup. Keep transport throttles and cancellation intact.
            if (assessed.row() != null && disclosureSuspended) {
                assessed.row().put("disclosure_unavailable", true);
            } else if (!disclosureSuspended && !networkStopped()
                    && (assessed.row() != null || marketActivityCandidate && originalDisclosuresRemaining > 0)) {
                var row = assessed.row() == null ? UsDeviceFinancials.activityRow(target) : assessed.row();
                try {
                    var filings = new JSONObject(download.get(UsDisclosureEvidence.url(cik)));
                    String sic = UsDisclosureEvidence.industryCode(filings, cik);
                    if (!sic.isEmpty()) row.put("sec_sic", sic);
                    row.put("disclosure_events", UsDisclosureEvidence.read(filings, cik, day));
                    var originals = originalDisclosuresRemaining > 0 && (marketActivityCandidate
                            || row.has("operating_recovery") && UsDeviceFinancials.nonPositiveFinancials(row))
                            ? UsDisclosureEvidence.recentActivity(filings, cik, day) : java.util.List.<UsDisclosureEvidence.Original>of();
                    if (originalDisclosuresRemaining > 0 && marketActivityCandidate && !networkStopped()) {
                        var insider = UsDisclosureEvidence.recentInsiderPurchaseFiling(filings,cik,day);
                        if (insider != null) {
                            originalDisclosuresRemaining--;
                            var verified = UsDisclosureEvidence.confirmedInsiderPurchase(insider,download.get(insider.url()));
                            if (verified != null) UsDisclosureEvidence.recordActivity(row,verified);
                        }
                    }
                    for (var original : originals) {
                        if (originalDisclosuresRemaining == 0 || networkStopped()) break;
                        originalDisclosuresRemaining--;
                        var verified = UsDisclosureEvidence.confirmedActivity(original, download.get(original.url()));
                        if (verified != null) UsDisclosureEvidence.recordActivity(row, verified);
                    }
                    if (assessed.row() == null && row.has("verified_activities"))
                        return new UsDeviceFinancials.FetchAssessment(row, assessed.hold());
                } catch (UsDailyWorker.HttpStatus unavailable) {
                    if (unavailable.code == 403 || unavailable.code == 429) disclosureThrottle = unavailable;
                    row.put("disclosure_unavailable", true);
                } catch (IOException | JSONException unavailable) {
                    row.put("disclosure_unavailable", true);
                }
            }
            return assessed;
        } catch (UsDailyWorker.HttpStatus error) {
            if (error.code == 404) return new UsDeviceFinancials.FetchAssessment(null, "sec_not_found");
            throw error;
        } catch (JSONException invalidIssuer) {
            // Invalid issuer facts cannot become a candidate.
            return new UsDeviceFinancials.FetchAssessment(null, "invalid_sec_payload");
        }
    }

    private void updateProgress(LocalDate day, int position, int total, int verified, int reused) {
        var preferences = ScanWorker.prefs(getApplicationContext());
        synchronized (UsDailyWorker.QUOTE_LOCK) {
            var market = MarketFreshness.US_FINANCE;
            var latest = market.target(preferences);
            if (latest != null && latest.isAfter(day)) return;
            market.waiting(preferences.edit(), MarketFreshness.Phase.FINANCE, day)
                    .putString(UsDailyWorker.PRIVATE_STATUS,
                            "SEC財務を取得中 " + (position + reused) + " / " + (total + reused)
                                    + "銘柄 · 財務・株数照合 " + verified + "銘柄").apply();
        }
    }
}
