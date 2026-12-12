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
    private static final Set<String> METRIC_FIELDS = Set.of("value", "start", "end", "filed", "form",
            "accession", "shares", "series", "prior", "prior_start", "prior_end", "profit", "prior_profit",
            "fcf", "prior_fcf", "sound_balance", "preferred", "net_cash_floor");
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
            var scan = read(directory, "us-sec-financials.json", CHECKPOINT_LIMIT);
            if (scan != null) writeUs(zip, scan, UsCompanyNames.read(context));
            var jp = read(directory, "jpx-assessment.json", 4 * 1024 * 1024);
            if (jp != null) put(zip, "jpx-assessment.json", select(jp, Set.of("trading_date", "scope", "closes",
                    "total_assessed", "strict_financial_assessed", "formal_flexible_assessed",
                    "financial_hold_counts", "financial_reason_by_issuer", "unassessed_reasons")).toString());
            var runtime = Runtime.getRuntime();
            put(zip, "manifest.json", new JSONObject().put("schema", "vh-development-diagnostics-v1")
                    .put("captured_at", Instant.now().toString()).put("build_revision", context.getString(R.string.build_revision))
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                    .put("java_heap_used_bytes", runtime.totalMemory() - runtime.freeMemory())
                    .put("us_checkpoint_available", scan != null).put("jpx_assessment_available", jp != null).toString());
            return output;
        } catch (IOException | JSONException | RuntimeException failure) {
            output.delete();
            throw failure;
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

    private static void writeUs(ZipOutputStream zip, JSONObject scan, Map<String, String> names) throws IOException, JSONException {
        var byResult = index(scan.optJSONArray("results"));
        var byTarget = index(scan.optJSONArray("targets"));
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
        var screen = ledger == null ? null : ledger.optJSONObject("reference_screen");
        var meter = screen == null ? null : screen.optJSONObject("meter_rows");
        var diagnostics = screen == null ? null : screen.optJSONObject("diagnostics");
        var details = diagnostics == null ? null : diagnostics.optJSONObject("us_independent_valuation");
        var routeRows = details == null ? null : details.optJSONObject("by_symbol");
        var holds = scan.optJSONObject("fetch_holds");
        var estimated = ledger == null ? null : ledger.optJSONObject("estimated_value");
        var provisional = index(estimated == null ? null : estimated.optJSONArray("candidates"));
        var shocks = diagnostics == null ? null : diagnostics.optJSONObject("us_price_first_discovery_by_symbol");
        var observations = index(screen == null ? null : screen.optJSONArray("observations"));
        var splitSource = scan.optJSONObject("valuation_evidence");
        var splits = splitSource == null ? null : splitSource.optJSONObject("splits");
        put(zip, "us-run.json", select(scan, Set.of("trading_date_et", "day", "coverage_listing_date",
                "cursor", "reused", "meter_evidence_version", "history_summary", "hash"))
                .put("scope_same_session", dated).put("scope_rows", scope.size()).toString());
        if (diagnostics != null)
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
            if (splits != null && splits.has(code)) row.put("last_split", splits.optString(code));
            if (holds != null && holds.opt(code) instanceof String hold && hold.matches("[a-z_]{1,80}"))
                row.put("fetch_hold", hold);
            if (identity != null && meter != null) {
                var score = meter.optJSONArray(UsReferenceAlerts.meterKey(identity.optString("exchange"), identity.optInt("cik"), code));
                if (score != null && score.length() >= 4)
                    row.put("score", new JSONArray().put(score.optInt(0)).put(score.optInt(1)).put(score.optInt(2)).put(score.optInt(3)));
            }
            var score = row.optJSONArray("score");
            var observation = observations.get(code);
            boolean formal = score != null && score.optInt(2) >= 2 || observation != null;
            row.put("status", formal ? "formal" : provisional.containsKey(code) ? "provisional"
                    : shocks != null && shocks.has(code) ? "exploration" : "unassessed");
            if (score != null && formal) row.put("default_tier", new ValueAlertMeter.Score(
                    score.optInt(0), score.optInt(1), score.optInt(2)).level(ValueAlertMeter.DEFAULT));
            if (shocks != null && shocks.has(code)) row.put("shock_exploration", shocks.optString(code));
            if (routeRows != null && routeRows.optJSONObject(code) != null)
                row.put("route", select(routeRows.getJSONObject(code),
                        Set.of("selected_route", "hold_reason", "status", "confidence", "risk")));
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
