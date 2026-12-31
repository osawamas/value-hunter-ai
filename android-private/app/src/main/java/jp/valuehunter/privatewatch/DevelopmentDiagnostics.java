package jp.valuehunter.privatewatch;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Offline, explicit user export. Never copy raw preferences, request logs, or SEC payloads. */
final class DevelopmentDiagnostics {
    private static final int CHECKPOINT_LIMIT = 32 * 1024 * 1024;
    private static final Set<String> METRIC_FIELDS = Set.of("value", "start", "end", "filed", "form", "derived_parent_equity",
            "accession", "shares", "series", "prior", "prior_start", "prior_end", "profit", "prior_profit",
            "fcf", "prior_fcf", "sound_balance", "preferred", "net_cash_floor", "current_assets_after_liabilities");
    private static final Set<String> METRICS = Set.of("eps", "cash_flow", "sales", "book", "cash");

    private DevelopmentDiagnostics() {}

    static String summary(Context context) {
        var directory = context.getNoBackupFilesDir();
        var result = new StringBuilder("VALUE HUNTER AI 簡易診断\n")
                .append(DiagnosticLog.appVersion(context)).append(" · ").append(context.getString(R.string.build_revision))
                .append("\n").append(Build.MODEL).append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" · 端末起動後 ").append(SystemClock.elapsedRealtime() / 60_000).append("分\n")
                .append(Instant.now()).append("\n").append(DiagnosticLog.savedMarketSummary(context))
                .append("\n通信 ").append(DiagnosticLog.route());
        var preferences = ScanWorker.prefs(context);
        for (var update : MarketUpdate.values()) {
            String display = update.display(preferences);
            if (!display.isEmpty()) result.append("\n").append(update.name()).append(" · ").append(display);
        }
        result.append("\n通知許可 ").append(ScanWorker.alertsEnabled(context));
        try {
            var receipts = NotificationHistory.recent(NotificationHistory.file(context), System.currentTimeMillis());
            result.append("\n保存済み通知 ").append(receipts.size()).append("件");
            if (!receipts.isEmpty()) result.append(" · 最新 ").append(Instant.ofEpochMilli(receipts.get(0).postedAt()));
        } catch (IOException unavailable) {
            result.append("\n通知履歴の読込に失敗");
        }
        long errors = DiagnosticLog.entries(context).stream().filter(event -> "ERROR".equals(event.optString("level"))).count();
        result.append("\n直近の記録済みエラー ").append(errors).append("件");
        try (var stream = java.nio.file.Files.newDirectoryStream(new File(directory, "us-close-history-v1").toPath(), "*.tsv")) {
            int days = 0;
            for (var path : stream) if (path.getFileName().toString().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}\\.tsv")) days++;
            result.append("\n保存済み米国日次履歴 ").append(days).append("日");
        } catch (IOException unavailable) {
            result.append("\n保存済み米国日次履歴 未確認");
        }
        try {
            var detail = read(directory, "us-history-summary.json", 4096);
            result.append("\n米国株短期履歴（同日照合） ").append(detail == null ? "未集計" : detail);
        } catch (IOException | JSONException unavailable) {
            result.append("\n米国株短期履歴 未集計");
        }
        result.append("\nデータ保存先 ").append(context.getPackageName()).append("（他アプリからの自動移行なし）");
        return result.toString();
    }

    static File write(Context context) throws IOException, JSONException {
        var directory = context.getNoBackupFilesDir();
        var cache = new File(context.getCacheDir(), "shared-reports");
        if (!cache.isDirectory() && !cache.mkdirs() && !cache.isDirectory())
            throw new IOException("Report directory unavailable");
        for (var old : java.util.Objects.requireNonNullElse(cache.listFiles(), new File[0])) {
            if (old.getName().startsWith("vh-dev-") && old.lastModified() < System.currentTimeMillis() - 86_400_000L)
                old.delete();
        }
        var output = File.createTempFile("vh-dev-", ".zip", cache);
        long started = SystemClock.elapsedRealtime();
        try (var zip = new ZipOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(output)))) {
            put(zip, "summary.txt", summary(context));
            var issues = new JSONArray();
            try {
                put(zip, "jpx-notification-queue.json", JpxWatchWorker.pendingCounts(ScanWorker.prefs(context)).toString());
            } catch (JSONException | ClassCastException unavailable) {
                issues.put("jpx_notification_queue_invalid");
            }
            for (String name : java.util.List.of(IntradayWatchWorker.JP_MORNING,
                    IntradayWatchWorker.JP_AFTERNOON, "jpx-intraday-pm-reconciliation.json")) {
                var bulletin = optional(directory, name, 2 * 1024 * 1024, issues);
                if (bulletin != null) put(zip, name, bulletin.toString());
            }
            var intraday = optional(directory, IntradayWatchWorker.US_DIAGNOSTICS, IntradayWatchWorker.US_DIAGNOSTICS_LIMIT, issues);
            if (intraday != null) put(zip, IntradayWatchWorker.US_DIAGNOSTICS, intraday.toString());
            var sourceAudit = optional(directory, UsDailyProviderAudit.FILE, 64 * 1024, issues);
            if (sourceAudit != null) put(zip, UsDailyProviderAudit.FILE, sourceAudit.toString());
            var activeDaily = optional(directory, "us-daily-closes.json", 16 * 1024 * 1024, issues);
            if (activeDaily != null) put(zip, "us-daily-quote-provenance.json", select(activeDaily, Set.of(
                    "source", "adjusted", "price_definition", "validation", "trading_date_et", "fetched_at_utc",
                    "supplemented_symbols")).toString());
            var progress = new JSONArray();
            var staged = new File(directory, UsCloseProgress.DIRECTORY);
            var checkpoints = staged.list((dir, name) -> name.matches("dolt-[0-9-]{10}-[0-9a-v]{32}\\.json"));
            if (checkpoints != null) {
                java.util.Arrays.sort(checkpoints, java.util.Comparator.reverseOrder());
                for (int i = 0; i < Math.min(16, checkpoints.length); i++) {
                    var partial = optional(staged, checkpoints[i], UsCloseProgress.LIMIT, issues);
                    if (partial == null || partial.optJSONArray("closes") == null) continue;
                    int rows = partial.getJSONArray("closes").length();
                    progress.put(select(partial, Set.of("day", "source", "revision", "total", "updated_at_ms", "version"))
                            .put("validated_rows", rows).put("stage", rows == partial.optInt("total")
                                    ? "provider_rows_complete" : "download_incomplete"));
                }
            }
            for (String name : java.util.List.of("us-dolt-daily-progress.json", "us-dolt-history-progress.json")) {
                var partial = optional(directory, name, 8 * 1024 * 1024, issues);
                if (partial == null || partial.optJSONArray("closes") == null) continue;
                progress.put(select(partial, Set.of("day", "revision", "total", "pinned_at"))
                        .put("queue", name).put("validated_rows", partial.getJSONArray("closes").length()));
            }
            if (progress.length() > 0) put(zip, "us-daily-download-progress.json", progress.toString());
            var historyStatus = optional(directory, UsDailyWorker.HISTORY_STATUS_FILE, 96_000, issues);
            if (historyStatus != null) put(zip, UsDailyWorker.HISTORY_STATUS_FILE, historyStatus.toString());
            try {
                var tdnet = JpxDisclosureCalendar.diagnostics(context.getSharedPreferences("jpx-automatic-finance-v1", Context.MODE_PRIVATE));
                if (tdnet.length() > 0) put(zip, "jpx-tdnet-days.json", tdnet.toString());
            } catch (JSONException invalid) { issues.put("jpx-tdnet-days.json"); }
            var scan = optional(directory, "us-sec-financials.json", CHECKPOINT_LIMIT, issues);
            if (scan != null) writeUs(zip, scan, UsCompanyNames.read(context), verifiedCloses(directory, scan, issues));
            var jp = optional(directory, "jpx-assessment.json", 4 * 1024 * 1024, issues);
            if (jp != null) put(zip, "jpx-assessment.json", select(jp, Set.of("trading_date", "scope", "closes",
                    "total_assessed", "strict_financial_assessed", "formal_flexible_assessed",
                    "financial_hold_counts", "financial_reason_by_issuer", "unassessed_reasons",
                    "close_source", "report_edition", "quote_snapshot_sha256", "security_details")).toString());
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    var manager = context.getSystemService(android.app.ActivityManager.class);
                    var exits = new JSONArray();
                    for (var exit : manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 16)) {
                        if (exit.getReason() == android.app.ApplicationExitInfo.REASON_ANR)
                            exits.put(new JSONObject().put("at_utc", Instant.ofEpochMilli(exit.getTimestamp()).toString())
                                    .put("importance", exit.getImportance()).put("pss_kb", exit.getPss()));
                    }
                    put(zip, "android-process-anr.json", exits.toString());
                } catch (RuntimeException unavailable) {
                    issues.put("android_process_anr_unavailable");
                }
            }
            var runtime = Runtime.getRuntime();
            put(zip, "manifest.json", new JSONObject().put("schema", "vh-development-diagnostics-v1")
                    .put("captured_at", Instant.now().toString()).put("build_revision", context.getString(R.string.build_revision))
                    .put("app_version", DiagnosticLog.appVersion(context))
                    .put("signer_sha256", signingDigest(context))
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                    .put("java_heap_used_bytes", runtime.totalMemory() - runtime.freeMemory())
                    .put("unavailable_inputs", issues).put("us_checkpoint_available", scan != null).put("jpx_assessment_available", jp != null).toString());
            return output;
        } catch (IOException | JSONException | RuntimeException failure) {
            output.delete();
            throw failure;
        }
    }

    @SuppressWarnings("deprecation")
    private static String signingDigest(Context context) {
        try {
            var pm = context.getPackageManager();
            android.content.pm.Signature[] signatures;
            if (Build.VERSION.SDK_INT >= 28) {
                var info = pm.getPackageInfo(context.getPackageName(), android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
                signatures = info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
            } else {
                signatures = pm.getPackageInfo(context.getPackageName(),
                        android.content.pm.PackageManager.GET_SIGNATURES).signatures;
            }
            return signatures != null && signatures.length == 1
                    ? UsReferenceAlerts.sha256(signatures[0].toByteArray()) : "unavailable";
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException failure) {
            return "unavailable";
        }
    }

    static JSONObject read(File directory, String name, int limit) throws IOException, JSONException {
        try (var stream = new AtomicFile(new File(directory, name)).openRead()) {
            var output = new java.io.ByteArrayOutputStream();
            var buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) >= 0) {
                if (output.size() + count > limit) throw new IOException("Diagnostic input exceeds limit");
                output.write(buffer, 0, count);
            }
            return new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
        } catch (java.io.FileNotFoundException absent) {
            return null;
        }
    }

    private static JSONObject optional(File directory, String name, int limit, JSONArray issues) {
        try {
            return read(directory, name, limit);
        } catch (IOException | JSONException unavailable) {
            issues.put(name);
            return null;
        }
    }

    static Map<String, java.math.BigDecimal> verifiedCloses(File directory, JSONObject scan, JSONArray issues) {
        try {
            byte[] bytes = UsDailyWorker.readQuote(new AtomicFile(new File(directory, "us-daily-closes.json")));
            if (!UsReferenceAlerts.sha256(bytes).equals(scan.optString("hash"))) return Map.of();
            var quotes = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            return UsDeviceFinancials.prices(quotes.getJSONArray("closes"));
        } catch (IOException | JSONException unavailable) {
            issues.put("us-daily-closes.json");
            return Map.of();
        }
    }

    private static void writeUs(ZipOutputStream zip, JSONObject scan, Map<String, String> names, Map<String, java.math.BigDecimal> closes) throws IOException, JSONException {
        var byResult = index(scan.optJSONArray("results"));
        var byTarget = index(scan.optJSONArray("targets"));
        var targetOrder = new java.util.HashMap<String, Integer>();
        var targets = scan.optJSONArray("targets");
        if (targets != null) for (int i = 0; i < targets.length(); i++) {
            var target = targets.optJSONObject(i);
            if (target != null) targetOrder.put(target.optString("symbol"), i);
        }
        int cursor = scan.optInt("cursor", -1);

        var scope = new TreeSet<String>();
        var savedScope = scan.optJSONArray("coverage_symbols");
        if (savedScope != null) for (int i = 0; i < savedScope.length(); i++) scope.add(savedScope.getString(i));
        boolean dated = !scope.isEmpty() && scan.optString("coverage_listing_date").equals(scan.optString("trading_date_et",
                scan.optString("day")));
        if (scope.isEmpty()) {
            scope.addAll(byTarget.keySet());
            scope.addAll(byResult.keySet());
        }
        var ledger = scan.optJSONObject("ledger");
        if (ledger == null) ledger = scan.optJSONObject("retained_ledger");
        if (ledger == null) ledger = scan.optJSONObject("progressive_ledger");
        if (ledger != null && (!scan.optString("hash").equals(ledger.optString("close_sha256"))
                || !scan.optString("day").equals(ledger.optString("trading_date_et")))) ledger = null;
        var screen = ledger == null ? null : ledger.optJSONObject("reference_screen");
        var meter = screen == null ? null : screen.optJSONObject("meter_rows");
        var diagnostics = screen == null ? null : screen.optJSONObject("diagnostics");
        var details = diagnostics == null ? null : diagnostics.optJSONObject("us_independent_valuation");
        var routeRows = details == null ? null : details.optJSONObject("by_symbol");
        var holds = scan.optJSONObject("fetch_holds");
        var estimated = ledger == null ? null : ledger.optJSONObject("estimated_value");
        var provisional = index(estimated == null ? null : estimated.optJSONArray("candidates"));
        var shocks = diagnostics == null ? null : diagnostics.optJSONObject("us_price_first_discovery_by_symbol");
        var formallyScreened = new java.util.HashSet<String>();
        if (dated && ledger != null && UsReferenceAlerts.hasTradeDateFx(ledger,
                java.time.LocalDate.parse(scan.getString("day")))) {
            for (var entry : UsReferenceAlerts.read(ledger).rows().entrySet()) {
                String code = entry.getKey();
                if (scope.contains(code) && closes.containsKey(code)
                        && UsSecFinanceWorker.formallyScreened(byResult.get(code), entry.getValue())) {
                    formallyScreened.add(code);
                }
            }
        }
        var splitSource = scan.optJSONObject("valuation_evidence");
        var splits = splitSource == null ? null : splitSource.optJSONObject("splits");
        var run = select(scan, Set.of("trading_date_et", "day", "coverage_listing_date",
                "cursor", "reused", "meter_evidence_version", "progressive_engine", "progressive_evaluated", "history_summary", "hash",
                "cache_review", "filing_index_coverage", "evidence_origin_day"))
                .put("scope_same_session", dated).put("scope_rows", scope.size())
                .put("assessment_engine", UsDeviceFinancials.ASSESSMENT_COUNT_VERSION);
        if (splitSource != null) run.put("valuation_basis", select(splitSource,
                Set.of("fx_rate", "split_window_version")));
        put(zip, "us-run.json", run.toString());
        if (ledger != null && ledger.optBoolean("progressive")) {
            int formal = formallyScreened.size();
            put(zip, "us-summary.json", new JSONObject().put("progressive", true)
                    .put("scope", scope.size()).put("total_assessed", formal).toString());
        } else if (diagnostics != null)
            put(zip, "us-summary.json", select(diagnostics, Set.of("total_assessed", "strict_financial_assessed",
                    "formal_flexible_assessed", "unassessed_reasons", "strict_tiers", "flexible_tiers",
                    "estimated_candidates", "us_price_shock_candidates", "financial_records")).toString());
        zip.putNextEntry(new ZipEntry("us-security.jsonl"));
        for (var code : scope) {
            if (!code.matches("[A-Z0-9.$+^=/_-]{1,24}")) continue;
            var result = byResult.get(code);
            var target = byTarget.get(code);
            var identity = result == null ? target : result;
            var row = select(identity, Set.of("cik", "exchange", "sec_sic", "filed", "accession",
                    "equity_date", "share_date", "strict_hold"));
            row.put("symbol", code);
            if (result != null) row.put("replay_inputs", select(result, Set.of(
                    "shares", "profit", "equity", "market_only", "independent_only", "partial_value",
                    "meter_eps", "meter_cash", "meter_balance", "meter_evidence_version",
                    "disclosure_unavailable")));
            if (closes.containsKey(code)) row.put("close_usd", closes.get(code).toPlainString());
            String name = names.getOrDefault(code, target == null ? "" : target.optString("name"));
            if (!name.isEmpty()) row.put("name", DiagnosticLog.redact(name));
            var facts = result == null ? null : result.optJSONObject("independent_facts");
            var available = new JSONObject();
            var missing = new JSONArray();
            for (String key : METRICS) {
                var fact = facts == null ? null : facts.optJSONObject(key);
                if (fact == null) missing.put(key);
                else available.put(key, select(fact, METRIC_FIELDS));
            }
            row.put("financials", available).put("missing", missing);
            Integer position = targetOrder.get(code);
            row.put("fetch_stage", result != null ? (available.length() > 0 ? "saved_financials" : "saved_without_independent_metrics")
                    : holds != null && holds.has(code) ? "recorded_hold"
                    : position == null ? "not_in_current_queue"
                    : cursor < 0 ? "queue_progress_unknown"
                    : position >= cursor ? "awaiting_fetch" : "attempted_without_saved_row");

            if (splits != null && splits.has(code)) row.put("last_split", splits.optString(code));
            if (holds != null && holds.opt(code) instanceof String hold && hold.matches("[a-z_]{1,80}"))
                row.put("fetch_hold", hold);
            if (identity != null && meter != null) {
                var score = meter.optJSONArray(UsReferenceAlerts.meterKey(identity.optString("exchange"), identity.optInt("cik"), code));
                if (score != null && score.length() >= 4)
                    row.put("score", new JSONArray().put(score.optInt(0)).put(score.optInt(1)).put(score.optInt(2)).put(score.optInt(3)));
            }
            var score = row.optJSONArray("score");
            boolean formal = formallyScreened.contains(code);
            row.put("status", formal ? "formal" : provisional.containsKey(code) ? "provisional"
                    : shocks != null && shocks.has(code) ? "exploration" : "unassessed");
            if (score != null && formal) row.put("default_tier", new ValueAlertMeter.Score(
                    score.optInt(0), score.optInt(1), score.optInt(2)).level(ValueAlertMeter.DEFAULT));
            if (shocks != null && shocks.has(code)) row.put("shock_exploration", shocks.optString(code));
            if (routeRows != null && routeRows.optJSONObject(code) != null)
                row.put("route", select(routeRows.getJSONObject(code),
                        Set.of("selected_route", "hold_reason", "status", "confidence", "risk", "metrics",
                                "supporting", "contrary", "peer_value_range_usd", "route_inputs", "cash_burn_premium_checks", "cash_reserve_evidence")));
            zip.write((row + "\n").getBytes(StandardCharsets.UTF_8));
        }
        zip.closeEntry();
    }

    private static Map<String, JSONObject> index(JSONArray rows) {
        var indexed = new HashMap<String, JSONObject>();
        if (rows != null) for (int i = 0; i < rows.length(); i++) {
            var row = rows.optJSONObject(i);
            if (row != null) indexed.put(row.optString("symbol"), row);
        }
        return indexed;
    }

    private static JSONObject select(JSONObject source, Set<String> keys) throws JSONException {
        var selected = new JSONObject();
        if (source != null) for (String key : keys) if (source.has(key)) selected.put(key, source.opt(key));
        return selected;
    }

    private static void put(ZipOutputStream zip, String name, String value) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(value.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
