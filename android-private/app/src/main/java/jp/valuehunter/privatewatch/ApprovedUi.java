package jp.valuehunter.privatewatch;

import android.annotation.SuppressLint;
import android.content.SharedPreferences;
import android.net.Uri;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/** Local Prototype 04 renderer. Workers, data files and preferences remain owned by Android. */
final class ApprovedUi {
    private static final String HOST = "valuehunter.invalid";
    private static final Map<String, String> MIME = Map.of(
            "/approved-ui/index.html", "text/html",
            "/approved-ui/prototype.js", "application/javascript",
            "/approved-ui/android-ui.js", "application/javascript",
            "/" + BrandEmblem.SOURCE, "image/webp");
    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");
    private final MainActivity activity;
    final WebView view;
    private boolean ready;
    private boolean closed;
    private String focus;
    private JSONArray candidates = new JSONArray();
    private boolean loading;
    private boolean refreshPending;
    private String candidateRevision;
    private final Runnable pendingRefresh = this::refreshNow;
    private final Runnable startupCheck;
    private String lastSnapshot = "";

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    ApprovedUi(MainActivity activity) {
        this.activity = activity;
        startupCheck = () -> {
            if (!ready && !closed) activity.approvedFallback();
        };
        view = new WebView(activity);
        view.setBackgroundColor(0xff06111e);
        var settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean onRenderProcessGone(WebView web, android.webkit.RenderProcessGoneDetail detail) {
                activity.approvedFallback();
                if (web.getParent() instanceof android.view.ViewGroup parent) parent.removeView(web);
                close();
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView web, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String path = uri.getPath();
                if (!"https".equals(uri.getScheme()) || !HOST.equals(uri.getHost()) || path == null
                        || !MIME.containsKey(path) || !"GET".equals(request.getMethod())) {
                    return blocked();
                }
                try {
                    String type = MIME.get(path);
                    return new WebResourceResponse(type, type.startsWith("image/") ? null : "UTF-8",
                            activity.getAssets().open(path.substring(1)));
                } catch (IOException missing) {
                    return blocked();
                }
            }

            @Override public boolean shouldOverrideUrlLoading(WebView web, WebResourceRequest request) {
                return true;
            }
        });
        view.addJavascriptInterface(new Commands(), "VhDevice");
        view.loadUrl("https://" + HOST + "/approved-ui/index.html");
        view.postDelayed(startupCheck, 8_000);
    }

    private static WebResourceResponse blocked() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", Map.of(),
                new ByteArrayInputStream(new byte[0]));
    }

    private void loadStoredChart(JSONObject input) {
        String code = input.optString("code");
        String date = input.optString("date");
        if (!code.matches("[A-Z0-9.$+^=/_-]{1,24}") || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return;
        var directory = activity.getNoBackupFilesDir();
        new Thread(() -> {
            var data = new JSONArray();
            try {
                var day = java.time.LocalDate.parse(date);
                var file = new android.util.AtomicFile(new java.io.File(directory, "us-sec-financials.json"));
                var scan = new JSONObject(new String(file.readFully(), java.nio.charset.StandardCharsets.UTF_8));
                var evidence = scan.optJSONObject("valuation_evidence");
                if (date.equals(scan.optString("day")) && evidence != null && evidence.optInt("split_window_version") == 2) {
                    var store = new UsDailyHistoryStore(new java.io.File(directory, UsDailyWorker.PRIVATE_HISTORY_DIR).toPath());
                    var current = store.read(day);
                    String identity = UsListingHistory.sessionSecurityIds(directory, day).get(code);
                    if (current != null && identity != null) {
                        String splitDate = evidence.getJSONObject("splits").optString(code);
                        var sessions = UsSecFinanceWorker.historySessions(day);
                        var bars = new java.util.TreeMap<>(store.bars(sessions, code, identity, current.source()));
                        for (var item : bars.entrySet()) {
                            if (!splitDate.isEmpty() && item.getKey().toString().compareTo(splitDate) < 0) continue;
                            data.put(new JSONArray().put(item.getKey().toString()).put(item.getValue().close()));
                        }
                    }
                }
            } catch (java.io.IOException | JSONException | RuntimeException unavailable) {
                // Missing or unmatched stored data leaves the existing empty state.
            }
            String script = "receiveStoredChart(" + JSONObject.quote(code) + "," + JSONObject.quote(date) + "," + data + ")";
            activity.runOnUiThread(() -> { if (!closed) view.evaluateJavascript(script, null); });
        }, "approved-ui-chart").start();
    }

    final class Commands {
        @JavascriptInterface public void request(String name, String json) {
            if (name == null || name.length() > 40 || json == null || json.length() > 2048) return;
            activity.runOnUiThread(() -> {
                if (closed) return;
                if ("ready".equals(name)) {
                    ready = true;
                    view.removeCallbacks(startupCheck);
                    refresh();
                    if (focus != null) focus(focus);
                    return;
                }
                try {
                    var input = new JSONObject(json);
                    if ("chart".equals(name)) loadStoredChart(input);
                    else activity.approvedAction(name, input);
                } catch (JSONException invalid) {
                    // Invalid bridge data cannot mutate device settings.
                }
            });
        }
    }

    boolean available() { return ready && !closed; }

    void focus(String route) {
        focus = route;
        if (ready) view.evaluateJavascript("focusRoute(" + JSONObject.quote(route) + ")", null);
    }

    void back(Runnable finish) {
        if (!ready) { finish.run(); return; }
        view.evaluateJavascript("back()", handled -> {
            if (!closed && !"true".equals(handled)) finish.run();
        });
    }

    void close() {
        if (closed) return;
        closed = true;
        view.removeCallbacks(pendingRefresh);
        view.removeCallbacks(startupCheck);
        view.removeJavascriptInterface("VhDevice");
        view.destroy();
    }

    void refresh() {
        if (!ready || closed) return;
        view.removeCallbacks(pendingRefresh);
        view.postDelayed(pendingRefresh, 180);
    }

    private MarketCoverage.Snapshot progressiveCoverage;

    private void refreshNow() {
        if (closed) return;
        if (loading) {
            refreshPending = true;
            return;
        }
        var state = ScanWorker.prefs(activity);
        String revision = state.getLong(MarketUpdate.US_CLOSE.lastUpdate, 0) + ":"
                + state.getLong(MarketUpdate.US_FINANCE.lastUpdate, 0) + ":"
                + state.getString(UsDailyWorker.PRIVATE_SCREEN_RECEIPT, "") + ":"
                + state.getString(ValueAlertPreview.SETTINGS, "");
        String status = activity.approvedStatus();
        final JSONObject preferences;
        try {
            preferences = activity.approvedPreferences();
        } catch (JSONException invalid) {
            return;
        }
        boolean load = !revision.equals(candidateRevision);
        loading = true;
        var previous = candidates;
        new Thread(() -> {
            JSONArray results = load ? loadCandidates() : previous;
            if (load) progressiveCoverage = UsSecFinanceWorker.savedProgressiveCoverage(activity);
            String json = buildSnapshot(state, results, status, preferences);
            activity.runOnUiThread(() -> {
                if (closed) return;
                candidateRevision = revision;
                candidates = results;
                loading = false;
                if (json != null && !json.equals(lastSnapshot)) {
                    lastSnapshot = json;
                    view.evaluateJavascript("receive(JSON.parse(" + JSONObject.quote(json) + "))", null);
                }
                if (refreshPending) {
                    refreshPending = false;
                    refresh();
                }
            });
        }, "approved-ui-snapshot").start();
    }

    private JSONArray loadCandidates() {
        var results = new JSONArray();
        try {
            var saved = CurrentCandidates.load(activity);
            for (var row : saved.rows()) {
                results.put(new JSONObject().put("code", row.code()).put("m", "US")
                        .put("n", row.name() == null || row.name().isEmpty() ? row.code() : row.name())
                        .put("r", ValueAlertMeter.LABELS.indexOf(row.grade()) - 1)
                        .put("p", row.closeUsd()).put("yen", row.purchaseYen())
                        .put("per", row.per()).put("pbr", row.pbr()).put("evidence", row.rationale())
                        .put("quantity", row.quantity()).put("operatingCashUsd", row.operatingCashUsd()).put("filed", row.filed())
                        .put("date", saved.date().toString()));
            }
        } catch (IOException | JSONException unavailable) {
            // The existing loader keeps mismatched or incomplete sessions out of this display.
        }
        return results;
    }

    private String buildSnapshot(SharedPreferences state, JSONArray candidates, String status, JSONObject preferences) {
        try {
            String jpx = MarketUpdate.JPX.display(state);
            String us = MarketUpdate.US_CLOSE.display(state);
            String finance = MarketUpdate.US_FINANCE.display(state);
            boolean collecting = jpx.startsWith("更新中") || us.startsWith("更新中");
            boolean judging = finance.startsWith("更新中");
            int active = collecting ? 0 : judging ? 1 : -1;
            boolean error = java.util.Arrays.stream(MarketFreshness.values())
                    .anyMatch(market -> market.phase(state) == MarketFreshness.Phase.ERROR);
            String phase = collecting ? "相場データ収集中" : judging ? "米国株財務を確認中"
                    : error ? "データ取得状況を確認" : MarketNetwork.allowed() ? "次回監視まで待機中" : "相場通信停止中";
            var markets = new JSONArray();
            for (var market : MarketCoverage.values()) {
                var progressive = market == MarketCoverage.US ? progressiveCoverage : null;
                var date = progressive == null ? market.day(state) : progressive.day();
                markets.put(new JSONObject().put("name", market == MarketCoverage.JPX ? "日本株" : "米国株")
                        .put("summary", progressive == null ? market.summary(state) : progressive.summary())
                        .put("date", date == null ? "" : date.toString()));
            }
            var stocks = new JSONArray();
            var seenUs = new java.util.HashMap<String, JSONObject>();
            var usNames = UsCompanyNames.read(activity);
            for (int i = 0; i < candidates.length(); i++) {
                var row = new JSONObject(candidates.getJSONObject(i).toString());
                stocks.put(row);
                seenUs.put(row.getString("code"), row);
            }
            var counts = new int[3];
            boolean hasSession = false;
            var thresholds = ValueAlertMeter.Thresholds.read(state.getString(ValueAlertPreview.SETTINGS, ""));
            for (var market : ValueAlertPreview.Market.values()) {
                var saved = ValueAlertPreview.history(state, market).latest();
                if (saved == null) continue;
                hasSession = true;
                var savedPrices = market == ValueAlertPreview.Market.JPX
                        ? DebugDiagnosticsActivity.savedPrices(activity, market, saved.day()) : java.util.Map.<String, String>of();
                var assessment = market == ValueAlertPreview.Market.JPX
                        ? DiagnosticLog.savedAssessment(activity, "jpx-assessment.json") : null;
                var jpxDetails = assessment != null && saved.day().toString().equals(assessment.optString("trading_date"))
                        ? assessment.optJSONObject("security_details") : null;
                for (var member : saved.rows().entrySet()) {
                    var row = member.getValue();
                    int rank = row.score().level(thresholds) - 1;
                    if (rank >= 0 && row.shares() > 0) counts[rank]++;
                    String key = member.getKey();
                    String code = market == ValueAlertPreview.Market.US ? key.substring(key.lastIndexOf(':') + 1) : key;
                    if (row.shares() <= 0) continue;
                    boolean usMarket = market == ValueAlertPreview.Market.US;
                    String name = usMarket ? usNames.getOrDefault(code, row.name()) : row.name();
                    var stock = usMarket ? seenUs.get(code) : null;
                    if (stock != null) {
                        if (code.equals(stock.optString("n")) && !name.isEmpty()) stock.put("n", name);
                        if (saved.day().toString().equals(stock.optString("date"))) {
                            stock.put("r", rank);
                            if (!row.score().evidence().isBlank()) stock.put("evidence", row.score().evidence());
                        }
                    } else {
                        stocks.put(new JSONObject().put("code", code).put("n", name.isEmpty() ? code : name)
                                .put("m", market.name()).put("quantity", row.shares()).put("r", rank).put("date", saved.day().toString())
                                .put("evidence", row.score().evidence()));
                        var latest = stocks.getJSONObject(stocks.length() - 1);
                        var detail = jpxDetails == null ? null : jpxDetails.optJSONObject(code);
                        String close = detail == null ? savedPrices.get(code) : "JPY " + detail.optString("close_jpy");
                        if (close != null && close.startsWith("JPY ") && close.length() > 4) {
                            var price = new java.math.BigDecimal(close.substring(4));
                            latest.put("p", price).put("yen", price.multiply(java.math.BigDecimal.valueOf(row.shares())));
                        }
                        if (detail != null) {
                            latest.put("per", detail.opt("per")).put("pbr", detail.opt("pbr"));
                            if (detail.optJSONArray("history") != null) {
                                latest.put("history", detail.optJSONArray("history"));
                            } else if (detail.has("previous_day") && detail.has("previous_close_jpy")) {
                                latest.put("history", new JSONArray()
                                        .put(new JSONArray().put(detail.getString("previous_day"))
                                                .put(detail.getString("previous_close_jpy")))
                                        .put(new JSONArray().put(saved.day().toString())
                                                .put(detail.getString("close_jpy"))));
                            }
                            latest.put("financialPeriod", detail.optString("financial_period_end"))
                                    .put("filed", detail.optString("financial_release_day"));
                            if (row.score().evidence().isBlank())
                                latest.put("evidence", detail.optString("evidence", detail.optString("route")));
                        }
                    }
                }
            }
            var countArray = new JSONArray();
            for (int value : counts) countArray.put(hasSession ? value : JSONObject.NULL);
            var stages = new JSONArray()
                    .put(collecting ? "実行中" : jpx.isEmpty() && us.isEmpty() ? "待機" : "記録あり")
                    .put(judging ? "実行中" : finance.isEmpty() ? "待機" : "記録あり")
                    .put(MarketCoverage.JPX.available(state) || MarketCoverage.US.available(state) ? "記録あり" : "待機")
                    .put(NotificationHistory.file(activity).isFile() ? "記録あり" : "待機");
            long latest = Math.max(state.getLong(MarketUpdate.JPX.lastUpdate, 0),
                    Math.max(state.getLong(MarketUpdate.US_CLOSE.lastUpdate, 0),
                            state.getLong(MarketUpdate.US_FINANCE.lastUpdate, 0)));
            String latestText = latest == 0 ? "" : "最終更新 " + DateTimeFormatter.ofPattern("M月d日 HH:mm")
                    .withZone(TOKYO).format(Instant.ofEpochMilli(latest));
            var data = new JSONObject().put("phase", phase).put("active", active).put("error", error)
                    .put("markets", markets).put("counts", countArray).put("stocks", stocks)
                    .put("stages", stages).put("events", notifications()).put("latest", latestText)
                    .put("status", status).put("log", DiagnosticLog.read(activity))
                    .put("firstRun", !MarketNetwork.noticeRequired(activity)
                            && !state.getBoolean("brand_setup_confirmed", false))
                    .put("prefs", preferences);
            return data.toString();
        } catch (JSONException malformed) {
            return null;
        }
    }

    private JSONArray notifications() throws JSONException {
        var result = new JSONArray();
        LocalDate now = LocalDate.now(TOKYO);
        try {
            var time = DateTimeFormatter.ofPattern("HH:mm").withZone(TOKYO);
            for (var row : NotificationHistory.recent(NotificationHistory.file(activity), System.currentTimeMillis())) {
                var instant = Instant.ofEpochMilli(row.postedAt());
                long day = ChronoUnit.DAYS.between(instant.atZone(TOKYO).toLocalDate(), now);
                if (day < 0 || day > 3) continue;
                int rank = -1;
                for (int i = 3; i > 0; i--) {
                    if (row.title().contains(ValueAlertMeter.LABELS.get(i))) { rank = i - 1; break; }
                }
                result.put(new JSONObject().put("time", time.format(instant)).put("day", day)
                        .put("rank", rank).put("title", row.title()).put("detail", row.detail()));
            }
        } catch (IOException unavailable) {
            // A failed read does not overwrite the receipt file.
        }
        return result;
    }
}
