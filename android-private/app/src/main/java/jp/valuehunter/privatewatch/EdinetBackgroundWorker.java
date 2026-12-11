package jp.valuehunter.privatewatch;

import android.content.Context;
import androidx.work.*;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;

/** Separate optional job so EDINET latency/failure cannot delay JPX alerts. */
public final class EdinetBackgroundWorker extends Worker {
    static final String WORK = "edinet-evidence-acquisition-v1";
    private final long generation;

    public EdinetBackgroundWorker(Context context, WorkerParameters parameters) {
        super(context, parameters);
        generation = MarketNetwork.generation();
    }

    static void enqueue(Context context, LocalDate day, java.util.Set<String> wanted) {
        enqueue(context, day, wanted, "", java.util.Set.of());
    }

    static void enqueue(Context context, LocalDate day, java.util.Set<String> wanted,
                        String edition, java.util.Set<String> closes) {
        if (!MarketNetwork.requested() || !JpxWatchWorker.enabled(context)) return;
        if (EdinetCredentials.load(context).isEmpty()) return;
        // WorkManager Data has a 10KB ceiling. Save the scope separately.
        var state = context.getSharedPreferences("edinet-work-scope-v1", Context.MODE_PRIVATE);
        synchronized (EdinetBackgroundWorker.class) {
            String prior = state.getString("day", "");
            if (prior.compareTo(day.toString()) > 0) return;
            boolean changed = !prior.equals(day.toString())
                    || !wanted.equals(state.getStringSet("wanted", java.util.Set.of()))
                    || !edition.equals(state.getString("edition", ""))
                    || !closes.equals(state.getStringSet("closes", java.util.Set.of()));
            if (!state.edit().putString("day", day.toString())
                    .putStringSet("wanted", new HashSet<>(wanted))
                    .putString("edition", edition)
                    .putStringSet("closes", new HashSet<>(closes)).commit()) return;
            // Empty scope invalidates earlier work without scheduling a new acquisition.
            if (wanted.isEmpty()) return;
            var request = new OneTimeWorkRequest.Builder(EdinetBackgroundWorker.class)
                    .setConstraints(MarketNetwork.constraints(NetworkType.CONNECTED))
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build();
            // KEEP can discard a changed scope while the preceding worker is finishing.
            // Serialize submission with scope publication; replace only changed scopes.
            WorkManager.getInstance(context).enqueueUniqueWork(WORK,
                    changed ? ExistingWorkPolicy.REPLACE : ExistingWorkPolicy.KEEP, request);
        }
    }

    private boolean stopped() {
        return isStopped() || MarketNetwork.interrupted(generation)
                || !MarketNetwork.allowed() || !JpxWatchWorker.enabled(getApplicationContext());
    }

    static String archiveAdverseFinding(JpxIssuerArchive.Page page, LocalDate start, LocalDate day) {
        if (page == null || start == null || day == null || start.isAfter(day))
            return "archive_unavailable";
        boolean annual = false;
        for (var disclosure : page.disclosures()) {
            if (disclosure.day().isBefore(start) || disclosure.day().isAfter(day)) continue;
            if (JpxIssuerArchive.shareChange(disclosure.title())
                    || JpxIssuerArchive.dilutiveEvent(disclosure.title()))
                return "share_basis_review_required";
            if (JpxIssuerArchive.annualTitle(disclosure.title())) annual = true;
        }
        return annual ? "new_annual_review_required" : "archive_coverage_unverified";
    }

    // Diagnostic-only: a parsed issuer page does not certify historical coverage.
    static java.util.List<JpxShareRights.Adjustment> verifiedSplitEvents(
            Context context, JpxIssuerArchive.Page page, String code,
            LocalDate periodEnd, LocalDate released, LocalDate day, JpxShareRights rights,
            java.util.function.BooleanSupplier cancelled, long deadline) throws java.io.IOException {
        if (page == null || rights == null) return null;
        var events = new java.util.ArrayList<JpxShareRights.Adjustment>();
        int requests = 0;
        for (var disclosure : page.disclosures()) {
            if (disclosure.day().isBefore(periodEnd) || disclosure.day().isAfter(day)) continue;
            if (JpxIssuerArchive.dilutiveEvent(disclosure.title())
                    || (disclosure.day().isAfter(released) && JpxIssuerArchive.annualTitle(disclosure.title())))
                return null;
            if (!JpxIssuerArchive.shareChange(disclosure.title())) continue;
            if (!disclosure.day().isAfter(released) || !JpxCorporateActionDate.supported(disclosure.title())
                    || disclosure.pdfLink() == null || requests >= 2 || cancelled.getAsBoolean()
                    || android.os.SystemClock.elapsedRealtime() >= deadline) return null;
            requests++;
            String body = JpxCorporateActionDate.readPdf(disclosure.pdfLink(),context);
            if (cancelled.getAsBoolean()) return null;
            var effective = JpxCorporateActionDate.effective(body,disclosure);
            var record = JpxCorporateActionDate.recordDay(body,disclosure,effective);
            if (effective == null || record == null) return null;
            var event = rights.adjustment(code,disclosure,record);
            if (event == null || event.exDay().isAfter(day)
                    || !JpxAutomaticFinance.mergeShareAdjustment(events,event,code)) return null;
        }
        return events.isEmpty() ? null : java.util.List.copyOf(events);
    }

    @Override public Result doWork() {
        var context = getApplicationContext();
        if (stopped()) return MarketNetwork.pausedWork(generation);
        var state = context.getSharedPreferences("edinet-work-scope-v1", Context.MODE_PRIVATE);
        java.util.function.BooleanSupplier superseded = () -> false;
        try {
            LocalDate day;
            HashSet<String> wanted;
            String edition;
            HashSet<String> closes;
            synchronized (EdinetBackgroundWorker.class) {
                day = LocalDate.parse(state.getString("day", ""));
                wanted = new HashSet<>(state.getStringSet("wanted", java.util.Set.of()));
                edition = state.getString("edition", "");
                closes = new HashSet<>(state.getStringSet("closes", java.util.Set.of()));
            }
            superseded = () -> {
                synchronized (EdinetBackgroundWorker.class) {
                    return !day.toString().equals(state.getString("day", ""))
                            || !wanted.equals(state.getStringSet("wanted", java.util.Set.of()))
                            || !edition.equals(state.getString("edition", ""))
                            || !closes.equals(state.getStringSet("closes", java.util.Set.of()));
                }
            };
            if (wanted.isEmpty()) return Result.success();
            var scopeChanged = superseded;
            var progress = EdinetAcquisition.advance(context,day,wanted,
                    () -> stopped() || scopeChanged.getAsBoolean());
            if (stopped()) return MarketNetwork.pausedWork(generation);
            if (superseded.getAsBoolean()) return Result.retry();
            if ("paused".equals(progress.status())) return MarketNetwork.pausedWork(generation);
            var holds = new java.util.TreeMap<String,Integer>();
            int fiscalReady = 0;
            int staged = 0;
            var reviewHolds = new java.util.TreeMap<String,Integer>();
            var shadowHolds = new java.util.TreeMap<String,Integer>();
            var shadowLevels = new java.util.TreeMap<String,Integer>();
            var prices = new java.util.HashMap<String,java.math.BigDecimal>();
            var duplicates = new HashSet<String>();
            if (!edition.isEmpty()) {
                for (String row : closes) {
                    int split = row.indexOf('=');
                    if (split <= 0) continue;
                    String code = row.substring(0,split);
                    if (!wanted.contains(code)) continue;
                    try {
                        var price = new java.math.BigDecimal(row.substring(split + 1));
                        if (prices.putIfAbsent(code,price) != null) duplicates.add(code);
                    } catch (NumberFormatException invalid) {
                        duplicates.add(code);
                    }
                }
                duplicates.forEach(prices::remove);
            }
            var rights = JpxShareRights.cached(context);
            var updates = JpxDisclosureCalendar.cached(
                    context.getSharedPreferences("jpx-automatic-finance-v1", Context.MODE_PRIVATE), day);
            // Positive adverse events can be detected in an issuer page even when
            // historical coverage has not been independently certified.
            // Never use absence of an event on that page to promote a candidate.
            var archiveSession = new JpxIssuerArchive.Session();
            int archiveRequests = 0;
            var archiveFindings = new java.util.TreeMap<String,Integer>();
            var splitPreviews = new java.util.TreeMap<String,Integer>();
            long archiveDeadline = android.os.SystemClock.elapsedRealtime() + 20000L;
            for (var item : progress.confirmedEvidence().entrySet()) {
                if (stopped()) return MarketNetwork.pausedWork(generation);
                if (superseded.getAsBoolean()) return Result.retry();
                var evidence = item.getValue();
                String hold = EdinetCsvFacts.independentFactsHold(evidence.facts(),evidence.filing(),item.getKey(),day);
                if (hold.isEmpty()) fiscalReady++;
                else holds.merge(hold,1,Integer::sum);
                var review = EdinetValuationBridge.reviewAcquired(progress, item.getKey(), day, rights, updates,
                        null, null, null);
                if (("unverified_disclosure_window".equals(review.hold())
                        || "unverified_share_basis".equals(review.hold())
                        || "share_basis_review_required".equals(review.hold()))
                        && archiveRequests < 2
                        && android.os.SystemClock.elapsedRealtime() < archiveDeadline) {
                    archiveRequests++;
                    try {
                        var page = archiveSession.archive(item.getKey());
                        if (stopped()) return MarketNetwork.pausedWork(generation);
                        if (superseded.getAsBoolean()) return Result.retry();
                        String finding = archiveAdverseFinding(page,
                                evidence.filing().submitted().toLocalDate(), day);
                        archiveFindings.merge(finding,1,Integer::sum);
                        var events = verifiedSplitEvents(context,page,item.getKey(),evidence.filing().periodEnd(),
                                evidence.filing().submitted().toLocalDate(),day,rights,
                                () -> stopped() || scopeChanged.getAsBoolean(),archiveDeadline);
                        if (events != null) {
                            var candidate = EdinetValuationBridge.previewAdjusted(evidence.facts(),evidence.filing(),
                                    item.getKey(),day,rights,events);
                            var shares = EdinetValuationBridge.previewAdjustedShares(evidence.facts(),evidence.filing(),
                                    item.getKey(),day,rights,events);
                            var price = prices.get(item.getKey());
                            if (candidate != null && shares != null && price != null && price.signum() > 0)
                                splitPreviews.merge(candidate.level(day,price).name(),1,Integer::sum);
                        }
                    } catch (java.io.IOException | RuntimeException unavailable) {
                        archiveFindings.merge("archive_unavailable",1,Integer::sum);
                    }
                }
                if (review.candidate() != null) staged++;
                reviewHolds.merge(review.hold(),1,Integer::sum);
                // Same-pass evidence was reselected against the cached directory by acquisition.
                // This is a shadow result only; the entire publication window is not certified.
                var shadow = EdinetIndependentReview.evaluate(item.getKey(), day,
                        prices.get(item.getKey()), evidence.filing(), evidence.facts(),
                        java.util.Map.of(item.getKey(), evidence.filing()), evidence.filing(),
                        rights, updates, null, null, null);
                if (shadow.hold().isEmpty()) shadowLevels.merge(shadow.level().name(),1,Integer::sum);
                else shadowHolds.merge(shadow.hold(),1,Integer::sum);
            }
            synchronized (EdinetBackgroundWorker.class) {
                if (stopped()) return MarketNetwork.pausedWork(generation);
                if (superseded.getAsBoolean()) return Result.retry();
                DiagnosticLog.record(context, DiagnosticLog.Area.JPX,
                        "EDINET独立判定準備（今回のみ・正式判定外） " + day
                        + " · 公開再確認 " + progress.confirmedEvidence().size()
                        + " · 財務適格 " + fiscalReady + " · 保留内訳 " + holds);
                DiagnosticLog.record(context, DiagnosticLog.Area.JPX,
                        "EDINET接続準備（正式判定外・保存済み開示のみ） " + day
                        + " · 全期間鮮度 " + (progress.fullWindowFresh() ? "条件内" : "未確認")
                        + " · 変換候補 " + staged + " · 照合保留内訳 " + reviewHolds
                        + " · 企業別開示の検出（網羅性未認証） " + archiveFindings
                        + " · 株式異動補正試算（正式判定外） " + splitPreviews);
                DiagnosticLog.record(context, DiagnosticLog.Area.JPX,
                        "EDINET独立試算（正式判定外・今回のみ） " + day
                        + " · 確認済み終値 " + prices.size()
                        + " · 試算内訳 " + shadowLevels + " · 保留内訳 " + shadowHolds);
                DiagnosticLog.record(context, DiagnosticLog.Area.JPX,
                        "EDINET補完（判定未接続） " + progress.status()
                        + " · 書類一覧 " + progress.days() + "/" + progress.requiredDays()
                        + " · 財務保存済み " + progress.cached() + " · 今回 " + progress.downloaded());
                if (stopped()) return MarketNetwork.pausedWork(generation);
                // Successful bounded batches are not network failures. Start a fresh
                // delayed successor so repeated progress does not inflate retry backoff.
                if ("directory_pending".equals(progress.status())
                        || "recent_directory_pending".equals(progress.status())
                        || "documents_pending".equals(progress.status())) {
                    var next = new OneTimeWorkRequest.Builder(EdinetBackgroundWorker.class)
                            .setConstraints(MarketNetwork.constraints(NetworkType.CONNECTED))
                            .setInitialDelay(30, TimeUnit.MINUTES)
                            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                            .build();
                    WorkManager.getInstance(context).enqueueUniqueWork(WORK,
                            ExistingWorkPolicy.APPEND_OR_REPLACE, next);
                }
                return Result.success();
            }
        } catch (EdinetClient.Status status) {
            synchronized (EdinetBackgroundWorker.class) {
                if (stopped()) return MarketNetwork.pausedWork(generation);
                if (superseded.getAsBoolean()) return Result.retry();
                DiagnosticLog.record(context, DiagnosticLog.Area.JPX, "EDINET HTTP " + status.code);
                return status.code == 429 || status.code >= 500 ? Result.retry() : Result.success();
            }
        } catch (java.io.IOException | org.json.JSONException | RuntimeException failure) {
            synchronized (EdinetBackgroundWorker.class) {
                if (stopped()) return MarketNetwork.pausedWork(generation);
                if (superseded.getAsBoolean()) return Result.retry();
                DiagnosticLog.record(context, DiagnosticLog.Area.JPX, "EDINET補完取得を保留");
                return Result.success();
            }
        }
    }
}
