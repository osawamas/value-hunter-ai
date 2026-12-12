package jp.valuehunter.privatewatch;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.json.JSONObject;

public final class JpxPdfGeometryProbe extends Instrumentation {
    private String alertPhase;
    private String coverageDay;
    private boolean liveCoverage;
    private boolean annualParserProbe;
    private boolean liveWatch;
    private boolean wp100Video;
    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        alertPhase = arguments == null ? null : arguments.getString("alert_phase");
        coverageDay = arguments == null ? null : arguments.getString("coverage_day");
        liveCoverage = arguments != null && "true".equals(arguments.getString("coverage_fetch"));
        annualParserProbe = arguments != null && "true".equals(arguments.getString("jpx_xml_probe"));
        liveWatch = arguments != null && "true".equals(arguments.getString("jpx_live_watch"));
        wp100Video = arguments != null && "true".equals(arguments.getString("wp100_video"));
        start();
    }

    @Override
    public void onStart() {
        var result = new Bundle();
        try {
            if (wp100Video) {
                Wp100VideoProbe.run(this);
                result.putString("stream", "\nWP100_VIDEO_ROTATION_OK\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (liveWatch) {
                verifyJapaneseEraDates();
                result.putString("stream", "\n" + runLiveWatch() + "\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (alertPhase != null) {
                result.putString("stream", "\n" + NotificationDeliveryProbe.run(this, alertPhase) + "\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (annualParserProbe) {
                verifyAnnualParser();
                result.putString("stream", "\nJPX_ANNUAL_PARSER_OK\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (coverageDay != null) {
                result.putString("stream", "\n" + runCoverage(LocalDate.parse(coverageDay)) + "\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            var directory = getTargetContext().getDataDir();
            var codes = new HashSet<String>();
            try (var input = new BufferedReader(new FileReader(new File(directory, "jpx-codes.txt")))) {
                for (String code; (code = input.readLine()) != null;) {
                    codes.add(code);
                }
            }
            if (codes.size() < 3000) throw new AssertionError("Missing JPX stock universe");
            JpxShareRights rights;
            try (var input = getContext().getAssets().open("jpx-share-rights-20261117.json")) {
                rights = JpxShareRights.parse(new String(input.readAllBytes(), StandardCharsets.UTF_8)).rights();
            }
            var universe = JpxStockUniverse.load(getTargetContext());
            var history = JpxHistoryReference.load(getTargetContext());
            String logs = digestReport(getTargetContext(), directory, LocalDate.of(2026, 10, 29), codes)
                    + digestReport(getTargetContext(), directory, LocalDate.of(2026, 11, 13), codes)
                    + digestReport(getTargetContext(), directory, LocalDate.of(2026, 11, 16), codes)
                    + checkSampleReport(getTargetContext(), directory, rights, universe, history);
            checkRightsRefresh(getTargetContext());
            checkJpxWatch();
            checkReportEditions();
            JpxWatchDeliveryProbe.run(getTargetContext(), directory, rights, universe);
            UsReferenceDeliveryProbe.run(getTargetContext());
            result.putString("stream", logs + "JPX_ANDROID_RIGHTS_REFRESH_OK\nJPX_ANDROID_WATCH_OK\nJPX_ANDROID_WATCH_DELIVERY_OK\nJPX_ANDROID_EDITION_OK\nUS_ANDROID_REFERENCE_DELIVERY_OK\n");
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError error) {
            result.putString("stream", "JPX_PDF_GEOMETRY_FAILED: " + error + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private static void verifyJapaneseEraDates() {
        if (!LocalDate.of(2019, 5, 1).equals(JpxAnnualSummary.documentDate("令和元年5月1日"))
                || !LocalDate.of(2026, 12, 7).equals(JpxAnnualSummary.documentDate("令和8年12月7日"))
                || !LocalDate.of(2019, 4, 30).equals(JpxAnnualSummary.documentDate("平成31年4月30日"))
                || JpxAnnualSummary.documentDate("令和元年4月30日") != null
                || JpxAnnualSummary.documentDate("平成31年5月1日") != null) {
            throw new AssertionError("JPX filing dates must respect Japanese era boundaries");
        }
    }

    private void verifyAnnualParser() throws Exception {
        try (var input = getContext().getAssets().open("jpx-annual-parser-sample.xhtml")) {
            var bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            for (int size; (size = input.read(buffer)) != -1;) bytes.write(buffer, 0, size);
            String filing = bytes.toString("UTF-8");
            var released = LocalDate.of(2026, 5, 11);
            var annual = JpxAnnualSummary.read(filing, "1420", released, "public-fixture", false);
            if (annual == null || annual.eps().compareTo(BigDecimal.valueOf(60)) != 0
                    || annual.bps().compareTo(BigDecimal.valueOf(1000)) != 0) {
                throw new AssertionError("Android could not parse verified annual EPS and BPS");
            }
            if (JpxAnnualSummary.read("<!DOCTYPE html SYSTEM 'file:///untrusted.dtd'>" + filing,
                    "1420", released, "public-fixture", false) != null) {
                throw new AssertionError("Android accepted an external DTD");
            }
        }
    }

    private JSONObject runLiveWatch() throws Exception {
        var context = getTargetContext();
        var state = ScanWorker.prefs(context);
        state.edit().putBoolean("brand_setup_confirmed", true).commit();
        MarketNetwork.initialize(context);
        if (!MarketNetwork.setAllowed(context, true)) throw new IOException("Could not enable live monitoring");
        context.startActivity(new android.content.Intent(context, MainActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        long end = android.os.SystemClock.elapsedRealtime() + 360_000;
        boolean overlap = false;
        String log = "";
        while (android.os.SystemClock.elapsedRealtime() < end) {
            overlap |= MarketUpdate.JPX.display(state).startsWith("更新中")
                    && MarketUpdate.US_FINANCE.display(state).startsWith("更新中");
            log = DiagnosticLog.report(context);
            int financeStart = log.lastIndexOf("財務取得・株数照合を開始");
            int financeResult = log.lastIndexOf("照合用財務 ");
            if (MarketCoverage.JPX.available(state) && financeStart >= 0 && financeResult > financeStart
                    && log.indexOf("集計保存完了", financeResult) > financeResult
                    && log.contains("財務の次回更新を予約")) break;
            Thread.sleep(1000);
        }
        var view = MarketCoverage.JPX.summary(state);
        var date = MarketCoverage.JPX.day(state);
        boolean saved = date != null && MarketCoverage.JPX.available(state);
        boolean financeStarted = log.contains("財務取得・株数照合を開始");
        boolean scheduled = log.contains("財務の次回更新を予約");
        boolean liveFinancialRows = java.util.regex.Pattern.compile("財務取得・株数照合を開始[^\n]*\n(?:[^\n]*\n){0,6}[^\n]*照合用財務 [1-9][0-9]*件")
                .matcher(log).find();
        var target = ValueAlertPreview.history(state, ValueAlertPreview.Market.JPX).latest();
        var sample = target == null ? null : target.rows().get("9421");
        return new JSONObject().put("api", android.os.Build.VERSION.SDK_INT)
                .put("issuer9421", sample == null ? JSONObject.NULL : new JSONObject()
                        .put("company", sample.name()).put("evidence", sample.score().evidence())
                        .put("tier", sample.score().level(ValueAlertMeter.DEFAULT)))
                .put("saved", saved).put("coverage", view).put("financeStarted", financeStarted)
                .put("financeRowsObserved", liveFinancialRows).put("nextFinanceScheduled", scheduled)
                .put("overlapWithUsFinance", overlap).put("diagnostics", DiagnosticLog.redact(log));
    }

    private JSONObject runCoverage(LocalDate day) throws Exception {
        if (!liveCoverage) return replayCoverage(day);
        var context = getTargetContext();
        boolean wasRequested = MarketNetwork.requested();
        if (!MarketNetwork.setAllowed(context, true)) throw new IOException("Could not start live probe networking");
        try {
            return replayCoverage(day);
        } finally {
            MarketNetwork.setAllowed(context, wasRequested);
        }
    }

    private JSONObject replayCoverage(LocalDate day) throws Exception {
        var context = getTargetContext();
        var directory = context.getDataDir();
        var pdf = new File(directory, "jpx-" + day.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE) + ".pdf");
        var snapshot = new File(directory, "jpx-coverage-universe.txt");
        JpxStockUniverse universe;
        if (liveCoverage) {
            var base = JpxStockUniverse.load(context);
            var listingPage = new File(directory, "jpx-listings.html");
            var delistingPage = new File(directory, "jpx-delistings.html");
            var listings = listingPage.isFile()
                    ? JpxStockUniverse.readListings(new String(java.nio.file.Files.readAllBytes(listingPage.toPath()), StandardCharsets.UTF_8))
                    : JpxStockUniverse.listings();
            var delistings = delistingPage.isFile()
                    ? JpxStockUniverse.readDelistings(new String(java.nio.file.Files.readAllBytes(delistingPage.toPath()), StandardCharsets.UTF_8))
                    : JpxStockUniverse.delistings();
            if (base.asOf().isAfter(day) || listings.isEmpty() || delistings.isEmpty()) {
                throw new IOException("Cannot verify listing events for the live JPX scope");
            }
            universe = base.forTradingDay(day, listings, delistings);
        } else {
            var codes = new HashSet<String>();
            try (var input = new BufferedReader(new FileReader(snapshot))) {
                if (!day.toString().equals(input.readLine())) throw new IOException("Expected a same-session listing scope");
                for (String code; (code = input.readLine()) != null;) {
                    if (!code.matches("[0-9][0-9A-Z]{3}") || !codes.add(code)) throw new IOException("Invalid JPX listing scope");
                }
            }
            if (codes.size() < 3000) throw new IOException("Incomplete JPX listing scope");
            universe = new JpxStockUniverse(day, Set.copyOf(codes));
        }
        var report = JpxDailyCheck.readReport(context, pdf, day, universe, "");
        var comparison = new JpxDailyCheck.Comparison(report, null);
        var rights = liveCoverage ? JpxShareRights.refresh(context).rights() : JpxShareRights.cached(context);
        var trace = new java.util.TreeMap<String, org.json.JSONArray>();
        var explored = new HashSet<String>();
        var explorationEvidence = new HashSet<String>();
        JpxAutomaticFinance.AcquisitionAudit auditTransport = (code, stage, source, outcome) -> {
            trace.computeIfAbsent(code, unused -> new org.json.JSONArray())
                    .put(new JSONObject(Map.of("stage", stage, "source", source, "outcome", outcome)));
            if ("exploration".equals(stage)) {
                if ("attempted".equals(outcome)) explored.add(code);
                if ("new_evidence".equals(outcome)) explorationEvidence.add(code);
            }
        };
        var history = JpxHistoryReference.load(context);
        var beforeAcquisition = JpxAutomaticFinance.cached(context, report);
        var beforeScreening = comparison.screen(rights, beforeAcquisition);
        var beforeRows = comparison.meterRows(beforeScreening, beforeAcquisition, rights, history);
        long deadline = android.os.SystemClock.elapsedRealtime() + 600_000;
        java.util.function.BooleanSupplier expired = () -> android.os.SystemClock.elapsedRealtime() >= deadline;
        var finance = liveCoverage ? JpxAutomaticFinance.refresh(context, comparison, rights, expired, auditTransport)
                : JpxAutomaticFinance.cached(context, report);
        int checked = finance.fetched();
        long priorityBefore = beforeAcquisition.entries().values().stream()
                .filter(JpxAutomaticFinance::shareBasisReviewPending).count();
        for (int pass = 1; liveCoverage && pass < 9 && !expired.getAsBoolean()
                && finance.continueInitial() && (pass < 4 || finance.entries().values().stream()
                        .anyMatch(JpxAutomaticFinance::shareBasisReviewPending)); pass++) {
            finance = JpxAutomaticFinance.refresh(context, comparison, rights, expired, auditTransport);
            checked += finance.fetched();
        }
        var screening = comparison.screen(rights, finance);
        var baseline = comparison.meterRows(screening, finance, rights);
        var historyRows = comparison.meterRows(screening, finance, rights, history.pricesOnly());
        var earningsPeers = comparison.meterRows(screening, finance, rights, history.withoutOperatingPeers());
        var beforeMarketActivity = comparison.meterRowsBeforeMarketActivity(screening, finance, rights, history);
        var marketActivity = comparison.marketActivityAudit(screening, finance, rights, beforeMarketActivity, history);
        var rows = comparison.meterRows(screening, finance, rights, history);
        int historyAdded = historyRows.length() - baseline.length();
        int peerAdded = earningsPeers.length() - historyRows.length();
        int operatingPeersAdded = beforeMarketActivity.length() - earningsPeers.length();
        int operatingPeersRejected = 0;
        for (var keys = rows.keys(); keys.hasNext();) {
            String code = keys.next();
            if (!earningsPeers.has(code) && rows.getJSONArray(code).getInt(1) == 0) operatingPeersRejected++;
        }
        long independentShareBasisAdded = finance.entries().entrySet().stream().filter(item ->
                JpxAutomaticFinance.SHARE_BASIS_HOLD.equals(item.getValue().hold()) && rows.has(item.getKey())).count();
        var acquisition = new JSONObject();
        var holdCounts = new java.util.TreeMap<String, Integer>();
        var strictExclusionsWithAnnual = new java.util.TreeMap<String, Integer>();
        for (var item : finance.entries().entrySet()) {
            String code = item.getKey();
            var entry = item.getValue();
            var annual = entry.annualFor(day);
            String hold = entry.hold();
            boolean strictAssessed = screening.assessedCodes().contains(code);
            String datedFinanceHold = entry.failure(code, day, finance.updates());
            if (annual != null && !strictAssessed) {
                String reason = report.close(code) == null ? "終値なし" : datedFinanceHold;
                strictExclusionsWithAnnual.merge(reason.isEmpty() ? "その他" : reason, 1, Integer::sum);
            }
            if (!hold.isEmpty()) holdCounts.merge(hold, 1, Integer::sum);
            acquisition.put(code, new JSONObject().put("entry_present", true).put("hold", hold)
                    .put("dated_financial", annual != null)
                    .put("source", annual == null ? JSONObject.NULL : annual.source())
                    .put("close_present", report.close(code) != null)
                    .put("dated_finance_hold", datedFinanceHold)
                    .put("eps_sign", annual == null ? JSONObject.NULL : annual.eps().signum())
                    .put("bps_sign", annual == null || annual.bps() == null ? JSONObject.NULL : annual.bps().signum())
                    .put("operating_facts", annual != null && annual.operating() != null)
                    .put("strict_assessed", strictAssessed)
                    .put("flexible_assessed", !strictAssessed && rows.has(code))
                    .put("meter_scored", rows.has(code)));
        }
        for (String code : JpxAutomaticFinance.failedAcquisitions(context)) {
            if (!acquisition.has(code)) acquisition.put(code, new JSONObject().put("transport_retry", true));
        }
        var missingClose = new org.json.JSONArray();
        for (String code : new TreeSet<>(universe.codes())) {
            if (report.close(code) == null) missingClose.put(code);
        }
        var audit = new JSONObject().put("trade_date", day.toString()).put("issuer", acquisition)
                .put("missing_close_codes", missingClose)
                .put("hold_counts", new JSONObject(holdCounts))
                .put("strict_exclusions_with_annual", new JSONObject(strictExclusionsWithAnnual))
                .put("transport", new JSONObject(trace));
        if (liveCoverage) java.nio.file.Files.write(new File(directory, "jpx-finance-audit.json").toPath(),
                audit.toString(2).getBytes(StandardCharsets.UTF_8));
        int crosschecked = liveCoverage ? applyCrosscheckedFinancials(
                new File(directory, "jpx-alternative-valuation.json"), day, report, screening, finance, rows) : 0;
        long exploredNewlyAssessed = explorationEvidence.stream().filter(code -> !beforeRows.has(code)
                && !beforeScreening.assessedCodes().contains(code)
                && (rows.has(code) || screening.assessedCodes().contains(code))).count();
        var formalCodes = new org.json.JSONArray();
        for (String code : new TreeSet<>(universe.codes())) {
            var meter = rows.optJSONArray(code);
            if (report.close(code) != null && (screening.assessedCodes().contains(code)
                    || meter != null && meter.optInt(2) >= 2)) formalCodes.put(code);
        }
        return JpxWatchWorker.assessmentCounts(report, screening, rows)
                .put("formal_codes", formalCodes)
                .put("market_activity", marketActivity)
                .put("exploration_attempted", explored.size())
                .put("exploration_new_evidence", explorationEvidence.size())
                .put("exploration_newly_assessed", exploredNewlyAssessed)
                .put("edinet_crosschecked_added", crosschecked)
                .put("history_recovery_assessed", historyAdded)
                .put("independent_share_basis_assessed", independentShareBasisAdded)
                .put("share_basis_priority_before", priorityBefore)
                .put("share_basis_priority_remaining", finance.entries().values().stream()
                        .filter(JpxAutomaticFinance::shareBasisReviewPending).count())
                .put("peer_recovery_assessed", peerAdded)
                .put("operating_peer_recovery_assessed", operatingPeersAdded)
                .put("operating_peer_supported_non_value", operatingPeersRejected)
                .put("annual_hold_reasons", new JSONObject(holdCounts))
                .put("trading_date", day.toString()).put("close_source", report.source())
                .put("source_pdf_sha256", digest(pdf))
                .put("listing_scope_sha256", liveCoverage
                        ? UsReferenceAlerts.sha256(String.join("\n", new TreeSet<>(universe.codes()))
                                .getBytes(StandardCharsets.UTF_8))
                        : digest(snapshot))
                .put("status", liveCoverage ? "bounded_financial_pass" : "cached_financial_pass")
                .put("annual_acquisition_confirmed", checked)
                .put("annual_acquisition_pending_retry", JpxAutomaticFinance.failedAcquisitions(context).size())
                .put("financial_records", finance.entries().values().stream()
                        .filter(entry -> entry.annualFor(day) != null).count());
    }

    private static int applyCrosscheckedFinancials(File file, LocalDate day, JpxDailyCheck.Report report,
            JpxDailyCheck.Screening screening, JpxAutomaticFinance.Batch finance, JSONObject meter) throws Exception {
        if (!file.isFile()) return 0;
        if (file.length() > 32_768) throw new IllegalArgumentException("Oversized cross-checked finance input");
        var input = new JSONObject(new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        if (!day.toString().equals(input.getString("day")) || report.universe() == null)
            throw new IllegalArgumentException("Cross-checked finance date or scope mismatch");
        var rows = input.getJSONObject("rows");
        if (rows.length() > 40) throw new IllegalArgumentException("Too many cross-checked finance rows");
        int added = 0;
        for (var keys = rows.keys(); keys.hasNext();) {
            String code = keys.next();
            if (!report.universe().codes().contains(code) || screening.assessedCodes().contains(code)
                    || meter.has(code) || finance.entries().containsKey(code)) continue;
            var close = report.close(code);
            if (close == null) continue;
            var row = rows.getJSONObject(code);
            var filed = LocalDate.parse(row.getString("filed"));
            var end = LocalDate.parse(row.getString("period_end"));
            var eps = new java.math.BigDecimal(row.getString("eps"));
            var bps = new java.math.BigDecimal(row.getString("bps"));
            if (!row.getString("edinet_doc").matches("S[0-9A-Z]{7}") || !filed.isBefore(day)
                    || !filed.isAfter(end) || end.isBefore(day.minusDays(365))
                    || eps.signum() <= 0 || bps.signum() <= 0) continue;
            var score = ValueAlertMeter.assessJpx(close, eps, bps, java.util.List.of(eps));
            meter.put(code, ValueAlertPreview.encode(score, JpxDailyCheck.budgetQuantity(close)));
            added++;
        }
        return added;
    }

    private static String digest(File file) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            for (int size; (size = input.read(buffer)) != -1;) digest.update(buffer, 0, size);
        }
        var hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return hex.toString();
    }

    private static String digestReport(android.content.Context context, File directory,
                                       LocalDate day, HashSet<String> codes) throws Exception {
        String filename = "jpx-" + day.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE) + ".pdf";
        var file = new File(directory, filename);
        var table = JpxCompatiblePdfReader.read(context, file, codes, day);
        var prices = table.prices();
        var ambiguous = table.ambiguousCodes();
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            var nativeTable = JpxAndroidPdfReader.read(file, codes, day);
            if (!prices.equals(nativeTable.prices()) || !ambiguous.equals(nativeTable.ambiguousCodes())) {
                throw new AssertionError("JPX native and compatibility extractors differ for " + filename);
            }
        }
        var digest = MessageDigest.getInstance("SHA-256");
        int closes = 0;
        for (String code : new TreeSet<>(prices.keySet())) {
            var quote = prices.get(code);
            if (quote.close() != null) closes++;
            String row = code + "\t" + display(quote.morning()) + "\t" + display(quote.afternoon()) + "\n";
            digest.update(row.getBytes(StandardCharsets.UTF_8));
        }
        for (String code : new TreeSet<>(ambiguous)) {
            digest.update((code + "\tconflict\n").getBytes(StandardCharsets.UTF_8));
        }
        var hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return "JPX_ANDROID_CLOSES " + filename + " " + prices.size() + " " + closes + " " + hex + "\n";
    }

    private static String checkSampleReport(android.content.Context context, File directory, JpxShareRights rights,
                                            JpxStockUniverse universe, JpxHistoryReference history) throws IOException {
        var file = new File(directory, "jpx-20261116.pdf");
        var day = LocalDate.of(2026, 11, 16);
        var report = JpxDailyCheck.readReport(context, file, day, universe, "");
        var previousDay = LocalDate.of(2026, 11, 13);
        var previous = JpxDailyCheck.readReport(context, new File(directory, "jpx-20261113.pdf"), previousDay, universe, "");
        var comparison = JpxDailyCheck.checkRecent(day.plusDays(2), date -> {
            if (date.isAfter(day)) return null;
            if (date.equals(day)) return report;
            if (date.equals(previousDay)) return previous;
            throw new AssertionError("Checked an unexpected JPX date: " + date);
        });
        String html = comparison.html(rights, history);
        if (!html.contains("月次終値レンジ内の位置 25.1%")
                || !html.contains("2021-10-29〜2026-09-30 · 60か月分")
                || html.split("月次終値レンジ内の位置", -1).length != 2) {
            throw new AssertionError("JPX details did not show only the applicable historical range");
        }
        if (!html.contains("直近終値との比較は保留（権利落月報の未確認月 2026-10、2026-11")
                || html.contains("直近終値のレンジ位置")) {
            throw new AssertionError("Missing share-basis evidence allowed a current price comparison");
        }
        var currentMonths = Set.of(YearMonth.of(2026, 10), YearMonth.of(2026, 11));
        var comparable = new JpxShareRights(Set.of("3861"), currentMonths, List.of());
        if (!comparison.html(comparable, history).contains("直近終値のレンジ位置 61.9%")) {
            throw new AssertionError("JPX details did not compare the current close with the verified range");
        }
        var split = new JpxShareRights(Set.of("3861"), currentMonths, List.of(
                new JpxShareRights.Notice("3861", day, "https://www.jpx.co.jp/")));
        if (!comparison.html(split, history).contains("直近終値との比較は保留（権利落日 " + day)) {
            throw new AssertionError("JPX details compared the current close across a share change");
        }
        var outside = new StringBuilder();
        history.appendHtml(outside, "3861", day, new BigDecimal("500"), comparable);
        history.appendHtml(outside, "3861", day, new BigDecimal("1100"), comparable);
        if (!outside.toString().contains("レンジ下限を下回る")
                || !outside.toString().contains("レンジ上限を上回る")) {
            throw new AssertionError("Out-of-range closes were not identified");
        }
        var realScreen = comparison.screen(rights);
        if (!html.contains("終値取得 3676 / 3686銘柄")
                || !html.contains("100株枠 1347銘柄 · 1株枠 2329銘柄")
                || !html.contains("財務照合済み 0 / 登録 " + JpxDailyCheck.WATCH_CODES.size() + "銘柄")) {
            throw new AssertionError("JPX batch coverage did not match the independent stock counts");
        }
        if (realScreen.held() != JpxDailyCheck.WATCH_CODES.size() || !realScreen.entered().isEmpty()) {
            throw new AssertionError("Published JPX reports notified during missing rights coverage");
        }
        var sinceApril = new java.util.HashSet<YearMonth>();
        for (int month = 4; month <= 11; month++) sinceApril.add(YearMonth.of(2026, month));
        var splitBasis = new JpxShareRights(Set.of("7751", "1928"), sinceApril, List.of());
        var reasons = comparison.screen(splitBasis).holds();
        if (reasons.stream().noneMatch(row -> row.code().equals("7751") && row.reason().contains("2026-01、2026-02、2026-03"))
                || reasons.stream().noneMatch(row -> row.code().equals("1928") && row.reason().contains("2026-02、2026-03"))) {
            throw new AssertionError("JPX comparison did not check each issuer's fiscal-period end");
        }
        if (!report.date().equals(day) || !report.source().endsWith("/202611/stq_20261116.pdf")
                || !html.contains("7203  3428 円（後場）")
                || !html.contains("3861  847.4 円（後場）")
                || !html.contains("9432  168.6 円（後場）")
                || !html.contains("9434  242.8 円（後場）")
                || !html.contains("自己株式控除後 81423625037株")
                || !html.contains("自己株式控除後 47801264883株")
                || !html.contains("100株 84740円 / 1株 847.4円")
                || html.contains("参考PER 13.87倍 / 参考PBR 0.67倍")
                || !html.contains("自己株式控除後 850020917株")
                || !html.contains("予算10万円以内 · 100株")
                || !html.contains("予算10万円以内 · 単元未満株の取扱いは証券会社による")
                || html.contains("財務判定 ·")
                || html.indexOf("3861  847.4") > html.indexOf("1301  4705")
                || html.contains("参考PER 8.17倍 / 参考PBR 0.72倍")
                || html.contains("参考PER 11.61倍 / 参考PBR 1.12倍")
                || !html.contains("自己株式控除後 11888495株")
                || !html.contains("自己株式控除後 11737603369株（2026-10-31時点）")
                || !html.contains("S100ZH9B.pdf")
                || !html.contains("比較日 2026-11-13")
                || html.split("参考判定の変化 · 保留（権利落月報の未確認月 2026-10、2026-11", -1).length != 4
                || html.split("参考PER・PBRは保留（権利落月報の未確認月 2026-10、2026-11", -1).length != 4
                || !html.contains("比較日の終値 4660円 / +45円（+0.97%）")
                || !html.contains("比較日の終値 3418円 / +10円（+0.29%）")
                || !html.contains("時価総額は保留（立会日の株式数未照合）")) {
            throw new AssertionError("The Android daily report preview did not match the JPX reference");
        }
        try {
            JpxDailyCheck.readReport(context, file, day.minusDays(1), universe, "");
            throw new AssertionError("JPX report with a different trading date was accepted");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("立会日が取得先の日付と一致しない")) throw expected;
        }
        var beforeDisclosure = new StringBuilder();
        JpxReferenceFinancials.appendHtml(beforeDisclosure, "1301", LocalDate.of(2026, 5, 15),
                new BigDecimal("4705"));
        if (beforeDisclosure.toString().contains("参考PER")
                || beforeDisclosure.toString().contains("自己株式控除後")) {
            throw new AssertionError("Financials disclosed on or after the close must not be used");
        }
        var onShareDisclosure = new StringBuilder();
        JpxReferenceFinancials.appendHtml(onShareDisclosure, "7203", previousDay, new BigDecimal("3418"));
        if (!onShareDisclosure.toString().contains("自己株式控除後 11779620513株（2026-09-30時点）")
                || onShareDisclosure.toString().contains("S100ZH9B.pdf")) {
            throw new AssertionError("Used an EDINET share count before its eligible session");
        }
        var oneReport = JpxDailyCheck.checkRecent(day.plusDays(1), date -> {
            if (date.equals(day.plusDays(1))) return null;
            if (date.equals(day)) return report;
            if (date.equals(previousDay)) throw new IOException("Unavailable report");
            throw new AssertionError("A failed download must not select an older comparison date");
        });
        if (!oneReport.html(rights).contains("7203  3428 円（後場）")
                || !oneReport.html(rights).contains("比較用の日報を取得できなかった")) {
            throw new AssertionError("A failed comparison hid the latest report");
        }
        if (JpxDailyCheck.budgetQuantity(new BigDecimal("1000.00")) != 100
                || JpxDailyCheck.budgetQuantity(new BigDecimal("1000.01")) != 1
                || JpxDailyCheck.budgetQuantity(new BigDecimal("100000.00")) != 1
                || JpxDailyCheck.budgetQuantity(new BigDecimal("100000.01")) != 0) {
            throw new AssertionError("Incorrect JPX purchase budget boundary");
        }
        var nearLimit = new StringBuilder();
        JpxReferenceFinancials.appendHtml(nearLimit, "3861", day, new BigDecimal("916.51"));
        if (!nearLimit.toString().contains("参考PER 15.00倍")
                || !nearLimit.toString().contains("財務判定 · 参考候補")) {
            throw new AssertionError("Rounded display value was used to check the PER limit");
        }
        checkReferenceTransitions(day);
        checkShareRights(rights);
        return "JPX_ANDROID_PREVIEW_OK\n";
    }

    private static void checkReferenceTransitions(LocalDate day) {
        var before = day.minusDays(3);
        var abovePer = sampleReport(before, "3861", "916.51", false);
        var atPer = sampleReport(day, "3861", "916.50", false);
        assertTransition(atPer, abovePer, "新たに優先候補（100株）");
        assertTransition(sampleReport(day, "3861", "1200.00", false),
                sampleReport(before, "3861", "1300.00", false), "新たに参考候補（1株）");
        assertTransition(sampleReport(day, "3861", "916.51", false),
                sampleReport(before, "3861", "916.50", false), "参考候補へ変更（100株）");
        assertTransition(sampleReport(day, "1301", "1000.00", false),
                sampleReport(before, "1301", "1000.01", false), "1株枠から100株枠へ");
        assertTransition(sampleReport(day, "1301", "1000.01", false),
                sampleReport(before, "1301", "1000.00", false), "100株枠から1株枠へ");
        assertTransition(atPer, sampleReport(before, "3861", "916.51", true),
                "保留（比較に必要な終値または通期決算なし）");
        assertTransition(atPer, sampleReport(LocalDate.of(2026, 5, 15), "3861", "916.51", false),
                "保留（比較に必要な終値または通期決算なし）");
    }

    private static JpxDailyCheck.Report sampleReport(LocalDate day, String code, String close,
                                                    boolean ambiguous) {
        return new JpxDailyCheck.Report(day, "", Map.of(code,
                new JpxCloseTable.Sessions(null, new BigDecimal(close))), ambiguous ? Set.of(code) : Set.of());
    }

    private static void assertTransition(JpxDailyCheck.Report latest, JpxDailyCheck.Report previous,
                                         String expected) {
        var months = new HashSet<YearMonth>();
        for (int month = 4; month <= 11; month++) months.add(YearMonth.of(2026, month));
        var complete = new JpxShareRights(Set.of("1301", "3861", "7203"), months, List.of());
        String html = new JpxDailyCheck.Comparison(latest, previous).html(complete);
        if (!html.contains("参考判定の変化 · " + expected)) {
            throw new AssertionError("Missing JPX reference transition: " + expected);
        }
    }

    private static void checkShareRights(JpxShareRights rights) {
        var before = LocalDate.of(2026, 11, 18);
        var exDay = LocalDate.of(2026, 11, 19);
        var start = JpxReferenceFinancials.ANNUAL_END;
        var actual = rights.firstChange("6861", start, exDay);
        if (rights.firstChange("6861", start, before) != null
                || actual == null || !actual.exDay().equals(exDay)
                || !actual.source().endsWith("20261111.xls")
                || rights.firstChange("6861", exDay, exDay.plusDays(1)) != null) {
            throw new AssertionError("KEYENCE's official ex-date was applied outside its boundary");
        }
        var scenario = new JpxShareRights(Set.of("3861"), Set.of(),
                List.of(new JpxShareRights.Notice("3861", exDay, actual.source())));
        var comparison = new JpxDailyCheck.Comparison(
                sampleReport(exDay, "3861", "847.40", false), sampleReport(before, "3861", "916.51", false));
        String html = comparison.html(scenario);
        if (!html.contains("値動きの比較は保留（期間内に権利落日）")
                || !html.contains("参考PER・PBRは保留（権利落日 2026-11-19")
                || !html.contains("参考判定の変化 · 保留（権利落日 2026-11-19")
                || html.contains("新たに")) {
            throw new AssertionError("A share change produced a misleading reference transition");
        }
    }

    private static void checkRightsRefresh(android.content.Context context) throws Exception {
        var file = new android.util.AtomicFile(new File(context.getFilesDir(), "jpx-share-rights.json"));
        try {
            var bundled = JpxShareRights.refresh(context, () -> { throw new IOException("offline"); });
            var publishedMonth = bundled.rights().months().stream().max(YearMonth::compareTo)
                    .orElseThrow(() -> new AssertionError("The bundled rights snapshot has no verified months"));
            if (!bundled.status().contains("アプリ同梱資料")
                    || !bundled.rights().coveredCodes().containsAll(JpxDailyCheck.WATCH_CODES)) {
                throw new AssertionError("Missing bundled rights coverage for the monitored stocks");
            }
            String original;
            try (var input = context.getAssets().open("jpx-share-rights.json")) {
                original = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
            var remote = new JSONObject(original);
            var revision = java.time.Instant.parse(remote.getString("revision")).plusSeconds(60);
            remote.put("revision", revision.toString());
            remote.getJSONObject("monthlySources").remove(publishedMonth.toString());
            var updated = JpxShareRights.refresh(context, remote::toString);
            if (!updated.status().contains("オンライン資料") || updated.rights().months().contains(publishedMonth)) {
                throw new AssertionError("The online rights snapshot did not replace superseded coverage");
            }
            for (String invalid : new String[]{"{}", original}) {
                var result = JpxShareRights.refresh(context, () -> invalid);
                if (!result.status().contains("端末に保存した資料")
                        || result.rights().months().contains(publishedMonth)) {
                    throw new AssertionError("An invalid or older remote snapshot superseded the cache");
                }
            }
        } finally {
            file.delete();
        }
    }

    private static void checkJpxWatch() {
        var before = LocalDate.of(2026, 11, 13);
        var day = LocalDate.of(2026, 11, 16);
        var months = new HashSet<YearMonth>();
        for (int month = 4; month <= 11; month++) months.add(YearMonth.of(2026, month));
        var complete = new JpxShareRights(Set.of("3861"), months, List.of());
        var partial = new JpxShareRights(Set.of("3861"), Set.of(YearMonth.of(2026, 9)), List.of());
        var outdated = sampleReport(before, "3861", "916.51", false);
        var current = sampleReport(day, "3861", "916.50", false);
        var comparison = new JpxDailyCheck.Comparison(current, outdated);
        var screen = comparison.screen(complete);
        var codes = List.of(new JpxDailyCheck.Candidate("3861", 100, ValueCandidateScreen.Level.PRIORITY));
        if (!screen.entered().equals(codes) || !comparison.screen(partial).entered().isEmpty()) {
            throw new AssertionError("JPX watch did not gate entry on verified reference data");
        }
        var unavailable = new JpxDailyCheck.Comparison(current, sampleReport(before, "3861", "916.51", true));
        if (!unavailable.screen(complete).entered().isEmpty()
                || !new JpxDailyCheck.Comparison(current, null).screen(complete).entered().isEmpty()) {
            throw new AssertionError("JPX watch notified without a usable comparison");
        }
        if (!JpxWatchWorker.pending(before, before, day, codes, Set.of()).equals(codes)
                || !JpxWatchWorker.pending(before, day, day, codes, Set.of()).equals(codes)
                || !JpxWatchWorker.pending(before, day, day, codes, Set.of("3861")).isEmpty()
                || !JpxWatchWorker.pending(null, null, day, codes, Set.of()).isEmpty()
                || !JpxWatchWorker.pending(before, day, before, codes, Set.of()).isEmpty()) {
            throw new AssertionError("JPX watch allowed a duplicate, initial or stale notification");
        }
    }

    private static void checkReportEditions() {
        var monday = LocalDate.of(2026, 11, 16);
        var friday = LocalDate.of(2026, 11, 13);
        var today = monday.plusDays(2);
        var latest = new JpxDailyCheck.Report(monday, "", Map.of(), Set.of(), "version:monday");
        var previous = new JpxDailyCheck.Report(friday, "", Map.of(), Set.of(), "version:friday");
        var comparison = new JpxDailyCheck.Comparison(latest, previous);
        String revision = "2026-11-17T00:00:00Z";
        String saved = comparison.processedKey(revision);
        JpxDailyCheck.EditionLoader same = date -> {
            if (date.isAfter(monday)) return new JpxDailyCheck.Edition(false, "");
            if (date.equals(monday)) return new JpxDailyCheck.Edition(true, "version:monday");
            if (date.equals(friday)) return new JpxDailyCheck.Edition(true, "version:friday");
            throw new AssertionError("Unexpected JPX header date " + date);
        };
        if (saved.isEmpty() || !JpxDailyCheck.unchanged(today, saved, revision, same)
                || JpxDailyCheck.unchanged(today, saved, "2026-11-18T00:00:00Z", same)
                || JpxDailyCheck.unchanged(today, saved, revision, date -> date.equals(friday)
                        ? new JpxDailyCheck.Edition(true, "version:corrected") : same.load(date))
                || JpxDailyCheck.unchanged(today, saved, revision,
                        date -> new JpxDailyCheck.Edition(true, ""))
                || JpxDailyCheck.unchanged(today, saved, revision, date -> { throw new IOException("HEAD failed"); })
                || JpxDailyCheck.unchanged(today, saved, revision, date -> date.equals(monday.plusDays(1))
                        ? new JpxDailyCheck.Edition(true, "version:new-day") : same.load(date))) {
            throw new AssertionError("JPX watch skipped a new, corrected, or unverified input");
        }
    }

    private static String display(BigDecimal value) {
        return value == null ? "" : value.toPlainString();
    }
}
