package jp.valuehunter.privatewatch;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import androidx.work.ListenableWorker;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONObject;
import org.json.JSONException;
import java.util.regex.Pattern;
import java.util.function.Supplier;

/** Bounded, on-device diagnostics. Callers provide statuses and counts, never payloads. */
final class DiagnosticLog {
    private static final String PREFS = "diagnostic-log";
    private static final String EVENTS = "events";
    private static final String JPX_EVENTS = "jpx_recent_events";
    private static final String STRUCTURED = "structured_events";
    private static final long RETENTION_MS = 7L * 24 * 60 * 60 * 1000;
    private static final Pattern SECRET = Pattern.compile("(?i)(api[_-]?key|token|authorization|password|secret)\\s*[:=]\\s*[^\\s,;]+");
    private static final int LIMIT = 240;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.JAPAN)
            .withZone(ZoneId.of("Asia/Tokyo"));

    enum Area {
        NETWORK("通信"), JPX("東証更新"), US_CLOSE("米国株終値"), US_FINANCE("米国株財務"),
        US_LISTING("米国株上場一覧"), US_BUDGET("米国株予算チェック"), ALERT("通知"), WAKE("画面点灯"), CRASH("クラッシュ"), STARTUP("起動");

        final String label;
        Area(String label) { this.label = label; }
    }

    static synchronized void record(Context context, Area area, String event) {
        var row = CLOCK.format(Instant.now()) + "  " + area.label + "  " + redact(event);
        Log.i("ValueHunterDiag", row);
        try {
            var state = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            var editor = state.edit().putString(EVENTS, append(state.getString(EVENTS, ""), row));
            if (area == Area.JPX) {
                editor.putString(JPX_EVENTS, append(state.getString(JPX_EVENTS, ""), row, 24));
            }
            editor.apply();
            String level = classify(event);
            String location = "";
            String trace = "";
            if (!"INFO".equals(level)) {
                for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                    if (!frame.getClassName().startsWith("jp.valuehunter.")
                            || frame.getClassName().equals(DiagnosticLog.class.getName())) continue;
                    location = frame.getFileName() + ":" + frame.getLineNumber();
                    trace = frame.getClassName() + "." + frame.getMethodName() + " (" + location + ")";
                    break;
                }
            }
            persistStructured(state, level, area.label, event, "", location, trace, false);
        } catch (RuntimeException unavailable) {
            // Local diagnostics must never stop market work or a notification.
        }
    }

    static String diagnosticErrorKind(Throwable failure) {
        for (Throwable cause = failure; cause != null && cause.getCause() != cause; cause = cause.getCause()) {
            if (cause instanceof java.net.UnknownHostException) return "DNS_NAME_RESOLUTION";
            if (cause instanceof javax.net.ssl.SSLException) return "TLS_FAILURE";
            if (cause instanceof java.net.SocketTimeoutException) return "SOCKET_TIMEOUT";
            if (cause instanceof java.net.ConnectException) return "CONNECTION_FAILURE";
        }
        return failure == null ? "Unknown" : failure.getClass().getSimpleName();
    }

    private static String networkEvidence(Context context) {
        try {
            var manager = context.getSystemService(android.net.ConnectivityManager.class);
            var network = manager == null ? null : manager.getActiveNetwork();
            var caps = network == null ? null : manager.getNetworkCapabilities(network);
            if (caps == null) return "active_network=false";
            String result = "active_network=true wifi=" + caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    + " validated=" + caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                var link = manager.getLinkProperties(network);
                if (link != null) result += " private_dns_active=" + link.isPrivateDnsActive();
            }
            return result;
        } catch (RuntimeException unavailable) {
            return "network_state=unavailable";
        }
    }

    static synchronized void recordError(Context context, Area area, String operation, Throwable error) {
        String kind = diagnosticErrorKind(error);
        var row = CLOCK.format(Instant.now()) + "  " + area.label + "  "
                + redact(operation) + " · " + kind + " · 失敗"
                + ("DNS_NAME_RESOLUTION".equals(kind) ? " · " + networkEvidence(context) : "");
        Log.e("ValueHunterDiag", row);
        if (error == null) return;
        try {
            String location = "";
            StringBuilder stack = new StringBuilder(kind);
            if (error instanceof LinkageError && error.getMessage() != null) {
                // LinkageError's message names the missing JVM method, unlike
                // the worker call-site shown in previous diagnostic reports.
                String detail = redact(error.getMessage());
                stack.append(": ").append(detail.substring(0, Math.min(detail.length(), 360)));
            }
            int frames = 0;
            for (StackTraceElement frame : error.getStackTrace()) {
                if (!frame.getClassName().startsWith("jp.valuehunter.")) continue;
                String line = frame.getFileName() + ":" + frame.getLineNumber();
                if (location.isEmpty()) location = line;
                if (frames++ >= 12) break;
                stack.append("\n at ").append(frame.getClassName()).append(".")
                        .append(frame.getMethodName()).append("(").append(line).append(")");
            }
            var state = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            state.edit().putString(EVENTS, append(state.getString(EVENTS, ""), row)).commit();
            persistStructured(state, "ERROR", area.label, operation, kind, location, stack.toString(), true);
        } catch (RuntimeException ignored) {
            // Diagnostics must never obstruct notifications, workers or UI.
        }
    }

    static String classify(String event) {
        // Counts in a completed screen are not worker retries (including nonzero holds).
        if (event.startsWith("東証の条件入り:") || event.startsWith("割安判定の除外理由を集計")) return "INFO";
        // A finance phase is not evidence of a failed write.
        if (event.equals("保存状態: 財務・株数などの照合待ち")) return "INFO";
        if (event.contains("失敗") || event.contains("例外") || event.contains("エラー")
                || event.contains("保存できず") || event.contains("取得できず")
                || event.contains("読み込めなかった")) return "ERROR";
        if (event.contains("再試行") || event.contains("待ち") || event.contains("タイムアウト")) return "RETRY";
        return "INFO";
    }

    private static void persistStructured(android.content.SharedPreferences prefs, String level,
                                          String area, String operation, String exception,
                                          String location, String trace, boolean urgent) {
        try {
            long now = System.currentTimeMillis();
            var entry = new JSONObject().put("time", now).put("level", level)
                    .put("area", area).put("operation", redact(operation))
                    .put("exception", exception).put("location", location)
                    .put("trace", redact(trace));
            String existing = prefs.getString(STRUCTURED, "");
            StringBuilder keep = new StringBuilder();
            if (!existing.isEmpty()) for (String row : existing.split("\n")) {
                try {
                    var old = new JSONObject(row);
                    if (now - old.optLong("time") > RETENTION_MS || now < old.optLong("time")) continue;
                    if (keep.length() > 0) keep.append('\n');
                    keep.append(row);
                } catch (JSONException ignored) {
                    // One corrupted event must not destroy remaining diagnostics.
                }
            }
            if (keep.length() > 0) keep.append('\n');
            keep.append(entry);
            String[] records = keep.toString().split("\n");
            var edit = prefs.edit().putString(STRUCTURED, String.join("\n",
                    java.util.Arrays.asList(records).subList(Math.max(0, records.length - LIMIT),
                            records.length)));
            if (urgent) edit.commit(); else edit.apply();
        } catch (JSONException | RuntimeException ignored) {
            // Logging never blocks actual work.
        }
    }

    static String redact(String value) {
        if (value == null) return "";
        return SECRET.matcher(value).replaceAll("$1=[REDACTED]");
    }

    static synchronized List<JSONObject> entries(Context context) {
        List<JSONObject> result = new ArrayList<>();
        try {
            String rows = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(STRUCTURED, "");
            long now = System.currentTimeMillis();
            for (String row : rows.split("\n")) {
                if (row.isEmpty()) continue;
                try {
                    JSONObject event = new JSONObject(row);
                    long when = event.optLong("time");
                    if (when > 0 && now >= when && now - when <= RETENTION_MS) result.add(event);
                } catch (JSONException ignored) {}
            }
        } catch (RuntimeException ignored) {}
        java.util.Collections.reverse(result);
        return result;
    }

    static String detailedReport(Context context) {
        var builder = new StringBuilder(report(context)).append("\n\n--- 詳細診断 ---");
        for (JSONObject event : entries(context)) {
            builder.append("\n").append(CLOCK.format(Instant.ofEpochMilli(event.optLong("time"))))
                    .append(" [").append(event.optString("level")).append("] ")
                    .append(event.optString("area")).append(" ")
                    .append(event.optString("operation"));
            if (!event.optString("location").isEmpty())
                builder.append(" @ ").append(event.optString("location"));
            if (!event.optString("trace").isEmpty())
                builder.append("\n").append(event.optString("trace"));
        }
        return redact(builder.toString());
    }

    static String append(String saved, String row) {
        return append(saved, row, LIMIT);
    }

    private static String append(String saved, String row, int limit) {
        var entries = new ArrayList<>(saved.isEmpty() ? List.<String>of() : List.of(saved.split("\n")));
        entries.add(row);
        return String.join("\n", entries.subList(Math.max(0, entries.size() - limit), entries.size()));
    }

    static synchronized String read(Context context) {
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(EVENTS, "");
        } catch (RuntimeException unavailable) {
            return "";
        }
    }

    static String report(Context context) {
        String events = read(context);
        String jpx = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(JPX_EVENTS, "");
        return context.getString(R.string.app_name) + " 診断ログ（日本時間）\n"
                + Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE
                + "（API " + Build.VERSION.SDK_INT + "）\n"
                + "アプリ: " + appVersion(context) + " · " + context.getPackageName() + " · " + context.getString(R.string.build_revision) + "\n"
                + "現在の通信状態: " + route() + "\n\n"
                + savedMarketSummary(context) + "\n\n"
                + (events.isEmpty() ? "診断の記録はまだありません" : events)
                + (jpx.isEmpty() ? "" : "\n\n東証更新の直近記録（最大24件）\n" + jpx);
    }

    // Read existing atomic snapshots only. Never initiate network or valuation work from sharing.
    private static JSONObject savedAssessment(Context context, String name) {
        try {
            var file = new android.util.AtomicFile(new java.io.File(context.getNoBackupFilesDir(), name));
            return new JSONObject(new String(UsDailyWorker.readQuote(file), java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException | JSONException | RuntimeException unavailable) {
            return null;
        }
    }

    static String assessmentSummary(JSONObject snapshot, java.time.LocalDate coverageDay) {
        if (snapshot == null) return "正式判定の詳細集計を保存待ち";
        String day;
        try {
            day = java.time.LocalDate.parse(snapshot.optString("trading_date", snapshot.optString("trading_date_et"))).toString();
        } catch (java.time.DateTimeException invalid) {
            return "正式判定の詳細集計の日付を確認できない";
        }
        int scope = snapshot.optInt("scope", -1);
        int strict = snapshot.optInt("strict_financial_assessed", -1);
        int flexible = snapshot.optInt("formal_flexible_assessed", -1);
        int total = snapshot.optInt("total_assessed", -1);
        int closes = snapshot.optInt("closes", -1);
        if (snapshot.optBoolean("progressive")) {
            return progressiveSummary(day, scope, closes, total, coverageDay);
        }

        if (scope <= 0 || strict < 0 || flexible < 0 || total < 0 || closes < 0
                || (long) strict + flexible != total || total > closes || closes > scope
                || snapshot.optInt("unassessed", -1) != scope - total) {
            return day + " · 正式判定の詳細集計に不整合あり";
        }
        var result = new StringBuilder(day).append(" · 保存済み正式判定の詳細集計");
        if (coverageDay == null || !day.equals(coverageDay.toString()))
            result.append("（現在の市場メーターとは取引日が未一致・未確認）");
        result.append("\n監視対象 ").append(scope).append(" · 終値 ").append(closes)
                .append("\n厳格判定 ").append(strict).append(" · 柔軟判定 ").append(flexible)
                .append(" · 正式判定合計 ").append(total).append(" / ").append(scope)
                .append(String.format(Locale.ROOT, "（%.2f%%）", 100.0 * total / scope))
                .append(" · 未判定 ").append(scope - total);
        int inclusive = snapshot.optInt("evaluation_including_simple", -1);
        if (inclusive >= total && inclusive <= scope) {
            result.append("\n簡易監視等を含む別集計 ").append(inclusive)
                    .append("（正式判定合計には加算しない）");
        }
        appendCount(result, snapshot, "financial_records", "財務記録数");
        appendCount(result, snapshot, "primary_assessed", "一次判定数（正式判定とは別）");
        appendCount(result, snapshot, "split_hold", "分割保留数");
        appendCount(result, snapshot, "unassessed", "未判定数");
        appendCount(result, snapshot, "estimated_candidates", "暫定候補数");
        appendCount(result, snapshot, "us_price_shock_candidates", "急落探索候補数");
        var strictTiers = snapshot.optJSONArray("strict_tiers");
        var flexibleTiers = snapshot.optJSONArray("flexible_tiers");
        if (strictTiers != null && flexibleTiers != null && strictTiers.length() == 3 && flexibleTiers.length() == 3) {
            result.append("\n割安・かなり割安・超割安 ");
            for (int index = 0; index < 3; index++) {
                if (index > 0) result.append('/');
                result.append(strictTiers.optInt(index) + flexibleTiers.optInt(index));
            }
        }
        appendCount(result, snapshot, "unusable_financials", "利用不可財務数");
        appendCount(result, snapshot, "partial_insufficient", "柔軟判定根拠不足数");
        var reasons = snapshot.optJSONObject("unassessed_reasons");
        if (reasons != null) {
            var counts = new java.util.TreeMap<String, Integer>();
            int other = 0;
            var keys = reasons.keys();
            var allowed = java.util.Set.of("missing_close", "corporate_action_unverified",
                    "insufficient_verified_financials", "outside_finance_acquisition_budget",
                    "split_hold", "non_positive_financials", "insufficient_valuation_evidence",
                    "financial_or_identity_unavailable", "parent_equity_missing",
                    "parent_equity_ambiguous", "parent_equity_stale", "shares_for_filing_missing",
                    "shares_for_filing_ambiguous", "preferred_equity_present",
                    "annual_profit_unconfirmed", "previous_annual_profit_unconfirmed",
                    "current_ytd_profit_unconfirmed", "prior_ytd_profit_unconfirmed",
                    "invalid_sec_payload", "unknown");
            while (keys.hasNext()) {
                String key = keys.next();
                int count = reasons.optInt(key, -1);
                if (count < 0 || count > scope) continue;
                if (allowed.contains(key)) counts.put(key, count);
                else other += count;
            }
            if (other > 0) counts.put("other", other);
            result.append("\n未判定理由別集計 ").append(counts);
        }
        return result.toString();
    }

    private static String progressiveSummary(String day, int scope, int closes, int total,
                                             java.time.LocalDate coverageDay) {
        if (scope <= 0 || total < 0 || total > closes || closes > scope)
            return day + " · 正式判定の詳細集計に不整合あり";
        String dateStatus = day.equals(String.valueOf(coverageDay)) ? ""
                : "（現在の市場メーターとは取引日が未一致・未確認）";
        return day + " · 保存済み正式判定の途中集計" + dateStatus
                + "\n監視対象 " + scope + " · 終値 " + closes
                + "\n正式判定合計 " + total + " / " + scope
                + String.format(Locale.ROOT, "（%.2f%%）", 100.0 * total / scope)
                + " · 未判定 " + (scope - total);
    }

    private static void appendCount(StringBuilder out, JSONObject source, String key, String label) {
        int count = source.optInt(key, -1);
        if (count >= 0) out.append("\n").append(label).append(" ").append(count);
    }

    static String savedMarketSummary(Context context) {
        try {
            var state = ScanWorker.prefs(context);
            var out = new StringBuilder("--- 保存済み市場集計（共有時点・通信なし） ---");
            for (var market : MarketCoverage.values()) {
                boolean us = market == MarketCoverage.US;
                var progressive = us ? UsSecFinanceWorker.savedProgressiveCoverage(context) : null;
                out.append("\n").append(us ? "米国株" : "日本株").append("\n")
                        .append(progressive == null ? market.summary(state) : progressive.summary()).append("\n");
                if (progressive != null) {
                    out.append(progressiveSummary(progressive.day().toString(), progressive.target(),
                            progressive.closed(), progressive.assessed(), progressive.day()));
                } else {
                    out.append(assessmentSummary(savedAssessment(context,
                            us ? "us-assessment.json" : "jpx-assessment.json"), market.day(state)));
                }
                if (us) {
                    out.append("\n終値保存日: ").append(MarketFreshness.US_CLOSE.day(state))
                            .append(" · 財務判定保存日: ").append(MarketFreshness.US_FINANCE.day(state))
                            .append("\n終値更新待ち: ").append(MarketFreshness.US_CLOSE.waiting(state))
                            .append(" · 財務更新待ち: ").append(MarketFreshness.US_FINANCE.waiting(state));
                }
                out.append("\n");
            }
            return out.toString();
        } catch (RuntimeException unavailable) {
            return "保存済み市場集計を読み込めなかった";
        }
    }

    @SuppressWarnings("deprecation")
    static String appVersion(Context context) {
        try {
            var info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return info.versionName + "（ビルド " + code + "）";
        } catch (PackageManager.NameNotFoundException unavailable) {
            return "ビルド情報を取得できず";
        }
    }

    static void requested(Context context, Area area, String kind) {
        record(context, area, "更新の予約を依頼（" + kind + "） · " + route());
    }

    static ListenableWorker.Result work(Context context, Area area, int attempt,
                                        Supplier<ListenableWorker.Result> action) {
        record(context, area, "実行開始 · 試行 " + (attempt + 1) + " · " + route());
        try {
            var result = action.get();
            String status = ListenableWorker.Result.retry().equals(result) ? "再試行"
                    : ListenableWorker.Result.success().equals(result) ? "完了（データの更新状態は個別の記録を確認）" : "失敗";
            record(context, area, "実行結果: " + status + " · " + route());
            recordFreshness(context, area);
            return result;
        } catch (RuntimeException failure) {
            recordError(context, area, "実行例外", failure);
            throw failure;
        }
    }

    private static void recordFreshness(Context context, Area area) {
        var market = switch (area) {
            case JPX -> MarketFreshness.JPX;
            case US_CLOSE -> MarketFreshness.US_CLOSE;
            case US_FINANCE -> MarketFreshness.US_FINANCE;
            default -> null;
        };
        if (market == null) return;
        try {
            var state = ScanWorker.prefs(context);
            var phase = market.phase(state);
            String status = phase != null ? "保存状態: " + phase.label
                    : market.day(state) != null ? "保存済み取引日: " + market.day(state) : "";
            if (!status.isEmpty()) record(context, area, status);
        } catch (RuntimeException unavailable) {
            // A diagnostic read is optional even when a saved market status is unreadable.
        }
    }

    static String route() {
        if (!MarketNetwork.requested()) return "相場通信オフ";
        if (!MarketNetwork.allowed()) return MarketNetwork.waitingForWifi() ? "Wi-Fi待ち" : "通信を一時停止";
        return MarketNetwork.wifiOnly() ? "Wi-Fi接続・通信許可" : "相場通信を許可";
    }
}
