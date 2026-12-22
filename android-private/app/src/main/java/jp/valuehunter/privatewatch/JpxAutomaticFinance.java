package jp.valuehunter.privatewatch;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/** Incrementally acquires public annual summaries for affordable JPX ordinary shares. */
final class JpxAutomaticFinance {
    private static final int BATCH_SIZE = 24;
    private static final int INITIAL_BATCH_SIZE = 96;
    private static final int EXTENDED_INITIAL_BATCH_SIZE = 144;
    private static final int MAX_INITIAL_BATCH_SIZE = 192;
    private static final long BATCH_NANOS = TimeUnit.SECONDS.toNanos(75);
    private static final long EXTENDED_INITIAL_NANOS = TimeUnit.SECONDS.toNanos(120);
    private static final long FINAL_EXTENSION_GATE_NANOS = TimeUnit.SECONDS.toNanos(110);
    private static final long MAX_INITIAL_NANOS = TimeUnit.SECONDS.toNanos(165);
    private static final int RECHECK_DAYS = 21;
    private static final int RETRY_MISSING_DAYS = 7;
    private static final int ANNUAL_PARSER_VERSION = 5;
    private static final int SHARE_BASIS_REVIEW_VERSION = 5;
    static final String SHARE_BASIS_HOLD = "株式分割・併合等の開示を確認中";
    private static final String ANNUAL_PARSE_HOLD = "通期EPS・BPSを照合できなかった";
    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");
    private static final String SHARE_REVIEW_PREFIX = "official-share-review-v1:";
    // Local date-parser migration is separate from the compatible finance-feed schema.
    private static final String SHARE_DATE_REVIEW_PREFIX = "share-date-review:";
    private static final String SHARE_DATE_REVIEW_VERSION = "1";
    private static final String PREFIX = "annual-";
    private static final String RETRY_PREFIX = "retry-after-";
    private static final String MISSING_RETRY_PREFIX = "repair-after-";
    private static final long SAME_DAY_RECHECK = TimeUnit.HOURS.toMillis(2);
    private static final String ARCHIVE_RETRY = "archive-retry-after";

    record Entry(LocalDate checkedThrough, JpxAnnualSummary.Annual annual, String hold,
                 JpxAnnualSummary.Annual previousAnnual, List<JpxDisclosureEvidence.Event> events,
                 int parserVersion) {
        Entry(LocalDate checkedThrough, JpxAnnualSummary.Annual annual, String hold,
              JpxAnnualSummary.Annual previousAnnual, List<JpxDisclosureEvidence.Event> events) {
            this(checkedThrough, annual, hold, previousAnnual, events, ANNUAL_PARSER_VERSION);
        }

        Entry(LocalDate checkedThrough, JpxAnnualSummary.Annual annual, String hold,
              JpxAnnualSummary.Annual previousAnnual) {
            this(checkedThrough, annual, hold, previousAnnual, List.of());
        }
        Entry(LocalDate checkedThrough, JpxAnnualSummary.Annual annual, String hold) {
            this(checkedThrough, annual, hold, null);
        }

        JpxAnnualSummary.Annual annualFor(LocalDate day) {
            if (annual != null && annual.usable(day)) return annual;
            return previousAnnual != null && previousAnnual.usable(day) ? previousAnnual : null;
        }

        String failure(String code, LocalDate day, Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
            var asOf = annualFor(day);
            String failure = evidenceFailure(code, day, updates);
            if (!failure.isEmpty() || asOf == null) return failure;
            if (asOf.eps().signum() <= 0 || asOf.bps() != null && asOf.bps().signum() <= 0)
                return "実績EPS・BPSのいずれかがゼロ以下";
            return "";
        }

        String evidenceFailure(String code, LocalDate day, Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
            if (annual == null || !hold.isEmpty()) return hold;
            if (annualFor(day) == null) return "立会日時点の通期決算なし";
            for (LocalDate next = checkedThrough.plusDays(1); !next.isAfter(day); next = next.plusDays(1)) {
                var update = updates.get(next);
                if (update == null) return "TDnet日次開示の確認待ち";
                if (update.rights().contains(code)) return "新しい分割・併合等の開示を確認中";
                if (update.dilution() != null && update.dilution().contains(code))
                    return "新しい希薄化関連の開示を確認中";
                if (next.isBefore(day) && update.annual().contains(code)) return "新しい通期決算の取得待ち";
            }
            return "";
        }
    }

    record Batch(Map<String, Entry> entries, Map<LocalDate, JpxDisclosureCalendar.Day> updates,
                 int budget, int fetched, boolean continueInitial, long archiveResumeAt) {
        Batch(Map<String, Entry> entries, Map<LocalDate, JpxDisclosureCalendar.Day> updates,
              int budget, int fetched, boolean continueInitial) {
            this(entries, updates, budget, fetched, continueInitial, 0);
        }
        Batch(Map<String, Entry> entries, Map<LocalDate, JpxDisclosureCalendar.Day> updates, int budget, int fetched) {
            this(entries, updates, budget, fetched, false, 0);
        }
        static Batch empty() { return new Batch(Map.of(), Map.of(), 0, 0); }

        String status() {
            if (budget == 0) return "";
            long financials = entries.values().stream().filter(entry -> entry.annual() != null).count();
            var message = new StringBuilder("通期決算の自動取得 ").append(financials)
                    .append(" / 予算内 ").append(budget).append("銘柄 · 取得保留 ")
                    .append(entries.size() - financials).append("銘柄 · 初回確認待ち ").append(budget - entries.size())
                    .append("銘柄 · 今回 ").append(fetched).append("銘柄確認");
            var holds = new java.util.TreeMap<String, Integer>();
            for (var entry : entries.values()) {
                if (entry.annual() == null) holds.merge(entry.hold(), 1, Integer::sum);
            }
            holds.forEach((reason, count) -> message.append("\n").append(reason).append(" ").append(count).append("銘柄"));
            return message.toString();
        }
    }

    private JpxAutomaticFinance() {}

    @FunctionalInterface
    interface AcquisitionAudit {
        void record(String code, String stage, String source, String result);
    }

    static Batch refresh(Context context, JpxDailyCheck.Comparison comparison, JpxShareRights rights,
                         BooleanSupplier stopped) {
        return refresh(context, comparison, rights, stopped, null);
    }

    static Batch refresh(Context context, JpxDailyCheck.Comparison comparison, JpxShareRights rights,
                         BooleanSupplier stopped, AcquisitionAudit audit) {
        var state = context.getSharedPreferences("jpx-automatic-finance-v1", Context.MODE_PRIVATE);
        var report = comparison.latest();
        var session = new JpxIssuerArchive.Session();
        // The company archive receives the current TDnet documents on the following day.
        // Use completed archive days and reconcile later dates against the dated TDnet lists.
        LocalDate through = LocalDate.now(TOKYO).minusDays(2);
        var history = JpxHistoryReference.load(context);
        var shareHoldReasons = new java.util.TreeMap<String,java.util.Set<String>>();
        var result = refresh(state, report, through, new Sources() {
            private int originalBudget = 3;

            @Override public boolean verifyActivity(JpxDisclosureEvidence.Event event) {
                if (originalBudget == 0 || stopped.getAsBoolean()
                        || !JpxDisclosureEvidence.verifiable(event.kind())) return false;
                originalBudget--;
                try {
                    return JpxDisclosureEvidence.supportsOriginal(event,
                            JpxCorporateActionDate.readPdf(java.net.URI.create(event.source()), context));
                } catch (JpxIssuerArchive.HttpFailure unavailable) {
                    if (unavailable.status == 429 || unavailable.status == 503) originalBudget = 0;
                    return false;
                } catch (IOException unavailable) {
                    return false;
                }
            }

            @Override public void shareBasisHold(String code, String reason) {
                shareHoldReasons.computeIfAbsent(reason, ignored -> new java.util.HashSet<>()).add(code);
                if (audit != null) audit.record(code, "share_basis", JpxIssuerArchive.archiveEndpoint(), reason);
            }

            @Override public void exploration(String code, String outcome) {
                if (audit != null) audit.record(code, "exploration", JpxIssuerArchive.archiveEndpoint(), outcome);
            }

            @Override public LocalDate historyCheckpoint(String code) {
                return history.recoveryCheckpoint(code, report.date());
            }

            @Override public JpxIssuerArchive.Page archive(String code) throws IOException {
                if (audit == null) return session.archive(code);
                var source = JpxIssuerArchive.archiveEndpoint();
                try {
                    var page = session.archive(code);
                    audit.record(code, "company_archive", source, page == null ? "archive_parse_rejected" : "parsed");
                    return page;
                } catch (IOException failure) {
                    audit.record(code, "company_archive", source, acquisitionFailure(failure));
                    throw failure;
                }
            }

            @Override public boolean hasShareAdjustments(String code) {
                return rights.adjustments().stream().anyMatch(action -> action.code().equals(code));
            }

            @Override public String shareAdjustmentRevision(String code, LocalDate basisEnd) {
                return rights.adjustments().stream()
                        .filter(action -> action.code().equals(code) && action.exDay().isAfter(basisEnd))
                        .map(action -> action.exDay() + "/" + action.recordDay() + "/"
                                + action.oldShares().stripTrailingZeros().toPlainString() + "/"
                                + action.newShares().stripTrailingZeros().toPlainString())
                        .distinct().sorted().collect(Collectors.joining(","));
            }

            @Override public String financial(JpxIssuerArchive.Disclosure disclosure) throws IOException {
                var link = disclosure.annualLink();
                if (audit == null) return session.annual(link);
                String code = link.getPath().split("/")[2].substring(0, 4);
                try {
                    String body = session.annual(link);
                    audit.record(code, "inline_xbrl_download", link.toString(), "received");
                    return body;
                } catch (IOException failure) {
                    audit.record(code, "inline_xbrl_download", link.toString(), acquisitionFailure(failure));
                    throw failure;
                }
            }

            @Override public LocalDate effective(JpxIssuerArchive.Disclosure disclosure) throws IOException {
                String key = "share-action-v1:" + disclosure.pdfLink();
                String saved = state.getString(key, "");
                try {
                    if (!saved.isEmpty()) return LocalDate.parse(saved);
                } catch (java.time.DateTimeException invalid) {
                    // Revalidate an invalid cached date from the official document.
                }
                var date = JpxCorporateActionDate.effective(
                        JpxCorporateActionDate.readPdf(disclosure.pdfLink(), context), disclosure);
                if (date != null && !stopped.getAsBoolean()) state.edit().putString(key, date.toString()).apply();
                return date;
            }

            @Override public JpxShareRights.Adjustment adjustment(String code, JpxIssuerArchive.Disclosure disclosure)
                    throws IOException {
                // The exchange table establishes the ex-day and ratio. The issuer must identify the same event.
                if (rights.adjustments().stream().noneMatch(action -> action.code().equals(code))) return null;
                String key = "share-record-v1:" + disclosure.pdfLink();
                String saved = state.getString(key, "");
                LocalDate recordDay;
                try {
                    recordDay = saved.isEmpty() ? null : LocalDate.parse(saved);
                } catch (java.time.DateTimeException invalid) {
                    recordDay = null;
                }
                if (recordDay == null) {
                    var text = JpxCorporateActionDate.readPdf(disclosure.pdfLink(), context);
                    recordDay = JpxCorporateActionDate.recordDay(
                            text, disclosure, JpxCorporateActionDate.effective(text, disclosure));
                    if (recordDay != null && !stopped.getAsBoolean()) {
                        state.edit().putString(key, recordDay.toString()).apply();
                    }
                }
                return rights.adjustment(code, disclosure, recordDay);
            }
        }, stopped, System::currentTimeMillis, System::nanoTime, JpxIssuerArchive::publicPage,
                comparison.previous() == null ? report.date() : comparison.previous().date());
        if (!stopped.getAsBoolean() && !shareHoldReasons.isEmpty()) {
            var counts = new java.util.TreeMap<String,Integer>();
            shareHoldReasons.forEach((reason, codes) -> counts.put(reason, codes.size()));
            DiagnosticLog.record(context, DiagnosticLog.Area.JPX,
                    "株式異動照合保留（今回の確認分・理由別重複あり） " + counts);
        }
        return result;
    }

    private static final String FEED_URL =
            "https://raw.githubusercontent.com/osawamas/value-hunter-ai/jpx-finance-feed/finance.json";
    private static final String FEED_CHECKED = "official-finance-feed-checked";
    private static final int MAX_FEED_BYTES = 8_000_000;

    /** Refresh derived official filings without bypassing the existing date or share-basis checks. */
    static void refreshPublishedFinance(Context context, BooleanSupplier stopped) {
        var state = context.getSharedPreferences("jpx-automatic-finance-v1", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long checked = state.getLong(FEED_CHECKED, 0);
        if (stopped.getAsBoolean() || checked <= now && now - checked < TimeUnit.MINUTES.toMillis(30)) return;
        javax.net.ssl.HttpsURLConnection connection = null;
        try {
            connection = MarketNetwork.open(new java.net.URL(FEED_URL));
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(10000);
            connection.setInstanceFollowRedirects(false);
            String previousTag = state.getString("official-finance-feed-etag", "");
            if (!previousTag.isEmpty()) connection.setRequestProperty("If-None-Match", previousTag);
            int status = MarketNetwork.response(connection);
            if (status == 304) {
                if (!stopped.getAsBoolean()) state.edit().putLong(FEED_CHECKED, now).apply();
                return;
            }
            if (status != 200) throw new IOException("HTTP " + status);
            var bytes = new java.io.ByteArrayOutputStream();
            try (var stream = MarketNetwork.input(connection)) {
                byte[] buffer = new byte[8192];
                for (int count; (count = stream.read(buffer)) != -1;) {
                    if (stopped.getAsBoolean()) return;
                    if (bytes.size() + count > MAX_FEED_BYTES) throw new IOException("JPX feed exceeds limit");
                    bytes.write(buffer, 0, count);
                }
            }
            var rows = publishedRows(bytes.toString("UTF-8"));
            var edit = state.edit();
            LocalDate through = LocalDate.now(TOKYO).minusDays(2);
            int added = 0;
            for (var codes = rows.keys(); codes.hasNext();) {
                if (stopped.getAsBoolean()) return;
                String code = codes.next();
                var incoming = decodeEntry(rows.getJSONObject(code), code, through);
                var current = read(state, code, LocalDate.MAX);
                if (incoming == null || incoming.annual() == null || !incoming.hold().isEmpty()
                        || !incoming.annual().usable(through)
                        || incoming.parserVersion() != ANNUAL_PARSER_VERSION
                        || current != null && (!incoming.checkedThrough().isAfter(current.checkedThrough())
                        || current.annual() != null && incoming.annual().released().isBefore(current.annual().released()))) continue;
                edit.putString(PREFIX + code, encode(incoming).toString());
                added++;
            }
            if (stopped.getAsBoolean()) return;
            String tag = MarketNetwork.header(connection, "ETag");
            if (!edit.putString("official-finance-feed-etag", tag == null ? "" : tag)
                    .putLong(FEED_CHECKED, now).commit()) throw new IOException("JPX feed save failed");
            DiagnosticLog.record(context, DiagnosticLog.Area.JPX, "配信の公式財務を保存 " + added + "件");
        } catch (IOException | JSONException | IllegalArgumentException | java.time.DateTimeException failure) {
            if (!stopped.getAsBoolean()) {
                state.edit().putLong(FEED_CHECKED, now).apply();
                DiagnosticLog.record(context, DiagnosticLog.Area.JPX, "公式財務配信を保留 · "
                        + failure.getClass().getSimpleName() + " · " + failure.getMessage());
            }
        } finally {
            if (connection != null) MarketNetwork.close(connection);
        }
    }

    static JSONObject publishedRows(String body) throws JSONException {
        var json = new JSONObject(body);
        if (json.getInt("schema") != 1) throw new JSONException("Unknown JPX feed version");
        var rows = json.getJSONObject("rows");
        if (rows.length() < 1 || rows.length() > 5000) throw new JSONException("Unexpected JPX feed size");
        for (var codes = rows.keys(); codes.hasNext();) {
            String code = codes.next();
            if (!code.matches("[0-9][0-9A-Z]{3}")) throw new JSONException("Invalid JPX issuer");
            var row = rows.getJSONObject(code);
            if (!JpxIssuerArchive.annualSource(row.getString("source"), code))
                throw new JSONException("Invalid JPX filing source");
        }
        return rows;
    }

    private static String acquisitionFailure(IOException failure) {
        return failure instanceof JpxIssuerArchive.HttpFailure http ? "http_" + http.status
                : failure.getClass().getSimpleName();
    }

    static Set<String> failedAcquisitions(Context context) {
        var state = context.getSharedPreferences("jpx-automatic-finance-v1", Context.MODE_PRIVATE);
        var failed = new java.util.HashSet<String>();
        for (String key : state.getAll().keySet()) {
            if (key.startsWith(RETRY_PREFIX)) failed.add(key.substring(RETRY_PREFIX.length()));
        }
        return failed;
    }

    static Batch cached(Context context, JpxDailyCheck.Report report) {
        var state = context.getSharedPreferences("jpx-automatic-finance-v1", Context.MODE_PRIVATE);
        return refresh(state, report, LocalDate.now(TOKYO).minusDays(2), null, () -> true);
    }

    static Batch intradayFinanceCache(SharedPreferences state, JpxDailyCheck.Report report) {
        return refresh(state, report, report.date(), null, () -> true);
    }

    static Batch cachedIntraday(Context context, JpxDailyCheck.Report report, BooleanSupplier stopped) {
        var state = context.getSharedPreferences("jpx-automatic-finance-v1", Context.MODE_PRIVATE);
        var day = report.date();
        var batch = intradayFinanceCache(state, report);
        if (stopped.getAsBoolean()) return batch;
        // Today's listing is an intraday snapshot. Do not persist it as a completed
        // disclosure day or use it to bypass the official after-hours refresh.
        var updates = new HashMap<>(JpxDisclosureCalendar.refresh(state, day.minusDays(1),
                day.minusDays(4), stopped, JpxIssuerArchive::publicPage, null));
        try {
            updates.put(day, JpxDisclosureCalendar.read(day, JpxIssuerArchive::publicPage, stopped));
        } catch (IOException unavailable) {
            // A missing disclosure day remains a hold in the existing valuation.
        }
        return new Batch(batch.entries(), Map.copyOf(updates), batch.budget(), 0);
    }

    /** Check dated amendments for downloaded rows before starting issuer-by-issuer acquisition. */
    static Batch reconcileCached(Context context, JpxDailyCheck.Report report, BooleanSupplier stopped) {
        var state = context.getSharedPreferences("jpx-automatic-finance-v1", Context.MODE_PRIVATE);
        return refresh(state, report, LocalDate.now(TOKYO).minusDays(2), null, stopped);
    }

    interface Sources {
        JpxIssuerArchive.Page archive(String code) throws IOException;
        String financial(JpxIssuerArchive.Disclosure disclosure) throws IOException;
        default boolean verifyActivity(JpxDisclosureEvidence.Event event) { return false; }
        default void exploration(String code, String outcome) {}
        default void shareBasisHold(String code, String reason) {}
        default LocalDate historyCheckpoint(String code) { return null; }
        default boolean hasShareAdjustments(String code) { return false; }
        default String shareAdjustmentRevision(String code, LocalDate basisEnd) { return ""; }
        default LocalDate effective(JpxIssuerArchive.Disclosure disclosure) throws IOException { return null; }
        default JpxShareRights.Adjustment adjustment(String code, JpxIssuerArchive.Disclosure disclosure)
                throws IOException { return null; }
    }

    static Batch refresh(SharedPreferences state, JpxDailyCheck.Report report, LocalDate through,
                         Sources sources, BooleanSupplier stopped) {
        return refresh(state, report, through, sources, stopped, System::currentTimeMillis);
    }

    static Batch refresh(SharedPreferences state, JpxDailyCheck.Report report, LocalDate through,
                         Sources sources, BooleanSupplier stopped, LongSupplier clock) {
        return refresh(state, report, through, sources, stopped, clock, System::nanoTime,
                JpxIssuerArchive::publicPage, null);
    }

    static Batch refresh(SharedPreferences state, JpxDailyCheck.Report report, LocalDate through,
                         Sources sources, BooleanSupplier stopped, LongSupplier clock,
                         LongSupplier nanoTime, JpxDisclosureCalendar.PageLoader disclosureLoader, LocalDate recheckFrom) {
        var entries = new HashMap<String, Entry>();
        var eligible = new ArrayList<String>();
        LocalDate earliest = report.date().isAfter(through) ? through.plusDays(1) : report.date().plusDays(1);
        for (String code : report.quotes().keySet()) {
            if (JpxDailyCheck.budgetQuantity(report.close(code)) == 0) continue;
            eligible.add(code);
            var entry = read(state, code, through);
            if (entry == null) continue;
            entries.put(code, entry);
            LocalDate tomorrow = entry.checkedThrough().plusDays(1);
            // Held issuers also need fresh official disclosures to trigger targeted recovery.
            if (tomorrow.isBefore(earliest)) earliest = tomorrow;
            if (sources != null && entry.annual() != null && entry.annual().operating() != null
                    && SHARE_BASIS_HOLD.equals(entry.hold())) {
                LocalDate checkpoint = sources.historyCheckpoint(code);
                if (checkpoint != null && checkpoint.plusDays(1).isBefore(earliest)) earliest = checkpoint.plusDays(1);
            }
        }
        var updates = JpxDisclosureCalendar.refresh(state, report.date(), earliest, stopped,
                disclosureLoader, recheckFrom);
        long now = clock.getAsLong();
        if (sources == null || stopped.getAsBoolean()) {
            return new Batch(Map.copyOf(entries), updates, eligible.size(), 0);
        }
        long archiveResumeAt = state.getLong(ARCHIVE_RETRY, 0L);
        if (archiveResumeAt > now) {
            return new Batch(Map.copyOf(entries), updates, eligible.size(), 0, false, archiveResumeAt);
        }
        archiveResumeAt = 0;
        var newShareReviews = new java.util.HashMap<String, String>();
        for (var code : eligible) {
            var entry = entries.get(code);
            if (entry == null || entry.annual() == null || !SHARE_BASIS_HOLD.equals(entry.hold())) continue;
            var revision = sources.shareAdjustmentRevision(code, entry.annual().end());
            if (shareDateReviewDue(state.getString(SHARE_DATE_REVIEW_PREFIX + code, ""))
                    || !revision.isEmpty() && !revision.equals(state.getString(SHARE_REVIEW_PREFIX + code, ""))) {
                newShareReviews.put(code, revision);
            }
        }
        var ordered = eligible.stream()
                .filter(code -> state.getLong(RETRY_PREFIX + code, 0L) <= now)
                .filter(code -> state.getLong(MISSING_RETRY_PREFIX + code, 0L) <= now
                        || needsPriorityReview(entries.get(code), code, sources) || newShareReviews.containsKey(code)
                        || freshRepairDisclosure(entries.get(code), code, through, updates))
                .filter(code -> due(entries.get(code), code, through, report.date(), updates)
                        || needsPriorityReview(entries.get(code), code, sources) || newShareReviews.containsKey(code)
                        || state.getLong(RETRY_PREFIX + code, Long.MAX_VALUE) <= now
                        || state.getLong(MISSING_RETRY_PREFIX + code, Long.MAX_VALUE) <= now)
                .sorted(Comparator.<String>comparingInt(code -> newShareReviews.containsKey(code) || shareBasisReviewPending(entries.get(code)) ? 0
                                : urgent(entries.get(code), code, report.date(), updates) ? 1 : 2)
                        .thenComparingInt(code -> shareBasisReviewPending(entries.get(code))
                                && sources.hasShareAdjustments(code) ? 0 : 1)
                        .thenComparingInt(code -> needsPriorityReview(entries.get(code), code, sources) ? 0 : 1)
                        // Finish first-time coverage before routine rechecks so the one-share queue can advance.
                        .thenComparingInt(code -> entries.containsKey(code) ? 1 : 0)
                        .thenComparingInt(code -> -JpxDailyCheck.budgetQuantity(report.close(code)))
                        .thenComparing(code -> entries.containsKey(code) ? entries.get(code).checkedThrough() : LocalDate.MIN)
                        .thenComparing(Comparator.naturalOrder()))
                .collect(Collectors.toUnmodifiableList());

        var exploration = new java.util.HashSet<String>();
        var pending = explorationOrder(ordered, report.date(), code -> {
            var entry = entries.get(code);
            return !urgent(entry, code, report.date(), updates)
                    && (entry == null || entry.annual() == null || needsOperatingUpgrade(entry));
        }, exploration);

        int checked = 0;
        int attempted = 0;
        int consecutiveFailures = 0;
        boolean limited = false;
        int initial = (int) pending.stream().filter(code -> !entries.containsKey(code)).count();
        int limit = Math.min(INITIAL_BATCH_SIZE, Math.max(BATCH_SIZE, initial));
        boolean canExtendInitial = initial > INITIAL_BATCH_SIZE;
        long budget = BATCH_NANOS;
        long started = nanoTime.getAsLong();
        for (String code : pending) {
            if (stopped.getAsBoolean()) break;
            long elapsed = nanoTime.getAsLong() - started;
            if (elapsed >= budget) break;
            if (attempted >= INITIAL_BATCH_SIZE && (!canExtendInitial || entries.containsKey(code))) break;
            if (attempted == limit) {
                // Keep 144 as the last limit if the first extension was slow.
                if (limit == INITIAL_BATCH_SIZE && canExtendInitial) {
                    limit = EXTENDED_INITIAL_BATCH_SIZE;
                    budget = EXTENDED_INITIAL_NANOS;
                } else if (limit == EXTENDED_INITIAL_BATCH_SIZE && initial > limit
                        && elapsed < FINAL_EXTENSION_GATE_NANOS) {
                    limit = MAX_INITIAL_BATCH_SIZE;
                    budget = MAX_INITIAL_NANOS;
                } else {
                    break;
                }
            }
            attempted++;
            boolean explored = exploration.contains(code);
            if (explored) sources.exploration(code, "attempted");
            try {
                var previous = entries.get(code);
                var entry = acquire(code, through, previous, sources);
                if (stopped.getAsBoolean()) break;
                var edit = state.edit().putString(PREFIX + code, encode(entry).toString()).remove(RETRY_PREFIX + code);
                var review = newShareReviews.get(code);
                if (review != null) edit.putString(SHARE_REVIEW_PREFIX + code, review);
                // Record only completed acquisition attempts, never interrupted or HTTP failures.
                edit.putString(SHARE_DATE_REVIEW_PREFIX + code, SHARE_DATE_REVIEW_VERSION);
                if (entry.annual() == null || !entry.hold().isEmpty()) {
                    edit.putLong(MISSING_RETRY_PREFIX + code, now + SAME_DAY_RECHECK);
                } else {
                    edit.remove(MISSING_RETRY_PREFIX + code);
                }
                edit.apply();
                entries.put(code, entry);
                if (explored && newEvidence(previous, entry)) sources.exploration(code, "new_evidence");
                checked++;
                consecutiveFailures = 0;
            } catch (IOException unavailable) {
                if (stopped.getAsBoolean()) break;
                canExtendInitial = false;
                if (unavailable instanceof JpxIssuerArchive.HttpFailure http
                        && (http.status == 429 || http.status == 503)) {
                    long retryAt = archiveRetryAt(clock.getAsLong(), http.retryAfter);
                    if (state.edit().putLong(ARCHIVE_RETRY, retryAt)
                            .putLong(RETRY_PREFIX + code, retryAt).commit()) archiveResumeAt = retryAt;
                    limited = true;
                    break;
                }
                // Keep verified data and move on when an individual issuer stalls.
                state.edit().putLong(RETRY_PREFIX + code,
                        clock.getAsLong() + TimeUnit.HOURS.toMillis(1)).apply();
                if (++consecutiveFailures >= 3) break;
            } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
                canExtendInitial = false;
                var entry = held(through, entries.get(code), "東証の決算開示を確認できなかった");
                state.edit().putString(PREFIX + code, encode(entry).toString()).remove(RETRY_PREFIX + code)
                        .putLong(MISSING_RETRY_PREFIX + code, now + SAME_DAY_RECHECK).apply();
                entries.put(code, entry);
                checked++;
            }
        }
        boolean interrupted = stopped.getAsBoolean();
        boolean more = checked > 0 && !limited && consecutiveFailures < 3 && !interrupted
                && pending.subList(attempted, pending.size()).stream()
                        .anyMatch(code -> !entries.containsKey(code) || needsOperatingUpgrade(entries.get(code))
                                || shareBasisReviewPending(entries.get(code)) || newShareReviews.containsKey(code));
        // Flush acquired issuers before the next run, even if this run ended on a lost connection.
        boolean saved = !(more || (interrupted && checked > 0)) || state.edit().commit();
        boolean continueInitial = more && saved;
        return new Batch(Map.copyOf(entries), updates, eligible.size(), checked, continueInitial, archiveResumeAt);
    }

    private static boolean newEvidence(Entry old, Entry entry) {
        var annual = entry.annual();
        var previous = old == null ? null : old.annual();
        return annual != null && (previous == null || !annual.source().equals(previous.source())
                    || previous.operating() == null && annual.operating() != null)
                || entry.events().stream().anyMatch(event -> old == null || !old.events().contains(event));
    }

    static long archiveRetryAt(long now, String retryAfter) {
        long fallback = now + TimeUnit.HOURS.toMillis(1);
        if (retryAfter == null || retryAfter.isBlank()) return fallback;
        String value = retryAfter.strip();
        try {
            long requested = value.matches("[0-9]+")
                    ? Math.addExact(now, Math.multiplyExact(Long.parseLong(value), 1000))
                    : java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                            .toInstant().toEpochMilli();
            return Math.max(fallback, requested);
        } catch (java.time.DateTimeException | IllegalArgumentException | ArithmeticException invalid) {
            return fallback;
        }
    }

    // Reserve three slots for unverified names in the normal-sized batch, then keep
    // existing exploration slots in larger batches. The request count is unchanged.
    static List<String> explorationOrder(List<String> ordered, LocalDate day,
                                         java.util.function.Predicate<String> mayExplore) {
        return explorationOrder(ordered, day, mayExplore, new java.util.HashSet<>());
    }

    static List<String> explorationOrder(List<String> ordered, LocalDate day,
                                        java.util.function.Predicate<String> mayExplore, Set<String> selectedCodes) {
        if (ordered.size() <= 4) return ordered;
        var result = new ArrayList<>(ordered);
        var random = new java.util.Random(day.toEpochDay());
        for (int slot = 3; slot < result.size(); slot = slot < 8 ? 8 : slot < 15 ? 15 : slot < 49 ? 49 : slot + 50) {
            if (slot >= 49 && !mayExplore.test(result.get(slot))) continue;
            int selected = -1;
            int candidates = 0;
            for (int index = slot + 1; index < result.size(); index++) {
                if (mayExplore.test(result.get(index)) && random.nextInt(++candidates) == 0) selected = index;
            }
            if (selected >= 0) {
                selectedCodes.add(result.get(selected));
                java.util.Collections.swap(result, slot, selected);
            }
        }
        return List.copyOf(result);
    }

    static boolean shareDateReviewDue(String savedVersion) {
        return !SHARE_DATE_REVIEW_VERSION.equals(savedVersion);
    }

    private static boolean needsPriorityReview(Entry entry, String code, Sources sources) {
        return staleParserHold(entry) || needsOperatingUpgrade(entry) || shareBasisReviewPending(entry)
                || entry != null && entry.parserVersion() < SHARE_BASIS_REVIEW_VERSION
                    && SHARE_BASIS_HOLD.equals(entry.hold()) && sources.hasShareAdjustments(code);
    }

    static boolean shareBasisReviewPending(Entry entry) {
        return entry != null && entry.parserVersion() < SHARE_BASIS_REVIEW_VERSION
                && SHARE_BASIS_HOLD.equals(entry.hold()) && entry.annual() != null
                && entry.annual().operating() != null;
    }

    private static boolean staleParserHold(Entry entry) {
        return entry != null && entry.parserVersion() < 1
                && ANNUAL_PARSE_HOLD.equals(entry.hold());
    }

    private static boolean needsOperatingUpgrade(Entry entry) {
        if (entry == null || entry.parserVersion() >= 3 || !entry.hold().isEmpty()) return false;
        var annual = entry.annual();
        return annual != null && annual.operating() == null && annual.reportingBasis().endsWith("/NetIncomePerShare")
                && (annual.eps().signum() <= 0 || annual.bps() == null || annual.bps().signum() <= 0);
    }

    private static boolean urgent(Entry entry, String code, LocalDate day,
                                  Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
        if (entry == null) return false;
        for (var update : updates.entrySet()) {
            if (update.getKey().isAfter(entry.checkedThrough()) && !update.getKey().isAfter(day)
                    && (update.getValue().annual().contains(code) || update.getValue().rights().contains(code)
                        || (update.getValue().dilution() != null && update.getValue().dilution().contains(code)))) return true;
        }
        return false;
    }

    // Bypass only the missing-financial cooldown, never HTTP or archive throttling.
    // Restrict the trigger to the acquisition cutoff so the same announcement cannot
    // repeatedly requeue a held issuer before its filing is eligible for valuation.
    static boolean freshRepairDisclosure(Entry entry, String code, LocalDate through,
                                         Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
        return entry != null && (entry.annual() == null || !entry.hold().isEmpty())
                && entry.checkedThrough().isBefore(through)
                && urgent(entry, code, through, updates);
    }

    private static boolean due(Entry entry, String code, LocalDate through, LocalDate day,
                               Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
        if (entry == null) return true;
        if (!entry.checkedThrough().isBefore(through)) return false;
        int retry = entry.annual() == null || !entry.hold().isEmpty() ? RETRY_MISSING_DAYS : RECHECK_DAYS;
        return urgent(entry, code, day, updates) || !entry.checkedThrough().plusDays(retry).isAfter(through);
    }

    static Entry acquire(String code, LocalDate through, Entry old, Sources sources) throws IOException {
        try {
            return fromPublicFiling(code, through, old, sources);
        } catch (JpxIssuerArchive.HttpFailure missing) {
            if (missing.status != 404 && missing.status != 410) throw missing;
            return held(through, old, "公開の通期決算を取得できなかった");
        }
    }

    private static Entry fromPublicFiling(String code, LocalDate through, Entry old, Sources sources) throws IOException {
        var page = sources.archive(code);
        if (page == null) return held(through, old, "東証の決算開示一覧を確認できなかった");
        var events = new ArrayList<JpxDisclosureEvidence.Event>();
        for (var event : JpxDisclosureEvidence.extract(code, through, page)) {
            boolean alreadyVerified = old != null && old.events().stream().anyMatch(previous ->
                    previous.originalVerified() && previous.source().equals(event.source()));
            boolean verified = alreadyVerified || event.day().isAfter(through.minusDays(30))
                    && sources.verifyActivity(event);
            events.add(new JpxDisclosureEvidence.Event(event.day(), event.title(), event.source(), event.kind(), verified));
        }
        var result = fromArchive(code, through, old, sources, page);
        return new Entry(result.checkedThrough(), result.annual(), result.hold(), result.previousAnnual(), List.copyOf(events));
    }

    private static Entry fromArchive(String code, LocalDate through, Entry old, Sources sources,
                                     JpxIssuerArchive.Page page) throws IOException {
        LocalDate followingDay = through.plusDays(1);
        var filing = page.annualOn(followingDay);
        if (filing == null) return held(through, old, "通期決算の開示を特定できなかった");
        if (filing.annualLink() == null) {
            String reason = filing.corrected() ? "訂正版のiXBRLなし" : "通期資料のiXBRLなし";
            return held(through, old, reason);
        }
        String source = filing.annualLink().toString();
        var annual = old != null && old.annual() != null && !needsOperatingUpgrade(old)
                && source.equals(old.annual().source())
                && filing.day().equals(old.annual().released()) ? old.annual()
                : JpxAnnualSummary.read(sources.financial(filing), code, filing.day(), source, filing.corrected());
        if (annual == null || !annual.usable(followingDay)
                || filing.fiscalMonth() != null && !filing.fiscalMonth().equals(java.time.YearMonth.from(annual.end()))) return held(through, old, ANNUAL_PARSE_HOLD);
        JpxAnnualSummary.Annual previous = null;
        if (old != null) {
            // A session must only be valued with a filing that was already public.
            var last = old.annual();
            previous = last != null && last.released().isBefore(annual.released()) ? last : old.previousAnnual();
            if (previous != null && (!previous.released().isBefore(annual.released())
                    || !previous.usable(annual.released()))) previous = null;
        }
        if (previous == null && annual.bps() == null) {
            previous = archivedPreviousAnnual(code, annual, page, sources);
        }
        var resolved = withShareBasis(code, page, annual, through, sources);
        if (previous != null) previous = withShareBasis(code, page, previous, through, sources);
        return resolved == null ? new Entry(through, annual, SHARE_BASIS_HOLD, previous)
                : new Entry(through, resolved, "", previous);
    }

    private static JpxAnnualSummary.Annual archivedPreviousAnnual(String code, JpxAnnualSummary.Annual annual,
                                                                  JpxIssuerArchive.Page page, Sources sources)
            throws IOException {
        var filing = page.annualOn(annual.released());
        if (filing == null || filing.annualLink() == null || filing.fiscalMonth() == null) return null;
        var expected = java.time.YearMonth.from(annual.end()).minusYears(1);
        if (!expected.equals(filing.fiscalMonth())) return null;
        JpxAnnualSummary.Annual previous;
        try {
            previous = JpxAnnualSummary.read(sources.financial(filing), code, filing.day(),
                    filing.annualLink().toString(), filing.corrected());
        } catch (JpxIssuerArchive.HttpFailure unavailable) {
            if (unavailable.status == 404 || unavailable.status == 410) return null;
            throw unavailable;
        }
        if (previous == null || !expected.equals(java.time.YearMonth.from(previous.end()))
                || !previous.reportingBasis().equals(annual.reportingBasis())
                || !previous.usable(annual.released())) return null;
        return previous;
    }

    private static Entry held(LocalDate through, Entry old, String reason) {
        var previous = old == null ? null : old.annual() != null ? old.annual() : old.previousAnnual();
        return new Entry(through, null, reason, previous, old == null ? List.of() : old.events());
    }

    private static JpxAnnualSummary.Annual withShareBasis(String code, JpxIssuerArchive.Page page,
                                                        JpxAnnualSummary.Annual annual, LocalDate through, Sources sources) throws IOException {
        var since = annual.end().minusYears(1);
        var relevant = page.disclosures().stream().filter(d -> !d.day().isBefore(since) && !d.day().isAfter(through)
                && JpxIssuerArchive.shareChange(d.title())).distinct().collect(Collectors.toUnmodifiableList());
        if (relevant.size() > 6) {
            sources.shareBasisHold(code, "too_many_share_events");
            return null;
        }
        for (var disclosure : relevant) {
            if (disclosure.pdfLink() == null) {
                sources.shareBasisHold(code, "missing_original_pdf");
                return null;
            }
            if (!JpxCorporateActionDate.supported(disclosure.title())) {
                sources.shareBasisHold(code, "unsupported_share_event");
                return null;
            }
            if (disclosure.day().isAfter(annual.end()) && !disclosure.day().isAfter(annual.released())) {
                sources.shareBasisHold(code, "event_between_period_end_and_release");
                return null;
            }
        }
        var adjustments = new ArrayList<JpxShareRights.Adjustment>();
        for (var disclosure : relevant) {
            if (disclosure.day().isAfter(annual.released())) {
                var adjustment = sources.adjustment(code, disclosure);
                if (adjustment == null || !disclosure.day().isBefore(adjustment.exDay())) {
                    sources.shareBasisHold(code, adjustment == null ? "unmatched_official_adjustment" : "invalid_ex_day");
                    return null;
                }
                if (!mergeShareAdjustment(adjustments, adjustment, code)) {
                    sources.shareBasisHold(code, "conflicting_official_adjustments");
                    return null;
                }
            } else {
                var date = sources.effective(disclosure);
                if (date == null || date.isBefore(disclosure.day()) || date.isAfter(annual.end())) {
                    sources.shareBasisHold(code, date == null ? "unverified_effective_date" : "effective_date_outside_basis");
                    return null;
                }
            }
        }
        return new JpxAnnualSummary.Annual(annual.end(), annual.released(), annual.eps(), annual.bps(),
                annual.source(), List.copyOf(adjustments), annual.reportingBasis(),
                page.disclosures().stream().anyMatch(d -> d.day().isAfter(annual.end()) && !d.day().isAfter(through)
                        && JpxIssuerArchive.dilutiveEvent(d.title())) ? null : annual.operating(), annual.name());
    }

    // One economic event must never be multiplied twice, even when equivalent
    // exchange ratios use different decimal scales or share units.
    static boolean mergeShareAdjustment(List<JpxShareRights.Adjustment> applied,
                                        JpxShareRights.Adjustment incoming, String code) {
        if (!code.equals(incoming.code()) || incoming.oldShares().signum() <= 0
                || incoming.newShares().signum() <= 0
                || incoming.oldShares().compareTo(incoming.newShares()) == 0
                || incoming.exDay().isAfter(incoming.recordDay())) return false;
        boolean duplicate = false;
        for (var prior : applied) {
            if (!prior.exDay().equals(incoming.exDay())) continue;
            if (!prior.code().equals(incoming.code()) || !prior.recordDay().equals(incoming.recordDay())
                    || prior.oldShares().multiply(incoming.newShares()).compareTo(
                            incoming.oldShares().multiply(prior.newShares())) != 0) return false;
            duplicate = true;
        }
        if (!duplicate) applied.add(incoming);
        return true;
    }

    private static Entry read(SharedPreferences state, String code, LocalDate through) {
        String saved = state.getString(PREFIX + code, null);
        if (saved == null || saved.isEmpty()) return null;
        try {
            var json = new JSONObject(saved);
            return decodeEntry(json, code, through);
        } catch (JSONException | IllegalArgumentException | java.time.DateTimeException invalid) {
            return null;
        }
    }

    private static Entry decodeEntry(JSONObject json, String code, LocalDate through) throws JSONException {
    LocalDate checked = LocalDate.parse(json.getString("checked"));
    if (checked.isAfter(through)) return null;
    String hold = json.getString("hold");
    var annual = decodeAnnual(json, code);
    var previous = json.optJSONObject("previous");
    return new Entry(checked, annual, hold, previous == null ? null : decodeAnnual(previous, code),
            JpxDisclosureEvidence.decode(code, json.optJSONArray("events"), checked),
            json.optInt("parser_version"));
    }

    private static JpxAnnualSummary.Annual decodeAnnual(JSONObject object, String code) throws JSONException {
        if (!object.has("source")) return null;
        String source = object.getString("source");
        if (!JpxIssuerArchive.annualSource(source, code)) throw new JSONException("Invalid JPX filing source");
        var rows = object.optJSONArray("basis");
        var adjustments = new ArrayList<JpxShareRights.Adjustment>();
        if (rows != null) for (int i = 0; i < rows.length(); i++) {
            var row = rows.getJSONArray(i);
            var adjustment = new JpxShareRights.Adjustment(code, LocalDate.parse(row.getString(0)),
                    LocalDate.parse(row.getString(1)), decimal(row, 2), decimal(row, 3));
            if (adjustment.oldShares() == null || adjustment.newShares() == null
                    || !mergeShareAdjustment(adjustments, adjustment, code))
                throw new JSONException("Conflicting or invalid cached JPX share adjustment");
        }
        return new JpxAnnualSummary.Annual(LocalDate.parse(object.getString("end")),
                LocalDate.parse(object.getString("released")), new BigDecimal(object.getString("eps")),
                object.isNull("bps") ? null : new BigDecimal(object.getString("bps")), source, List.copyOf(adjustments),
                object.optString("reporting_basis"), decodeOperating(object.optJSONArray("operating")), object.optString("company_name", ""));
    }

    private static JpxAnnualSummary.OperatingFacts decodeOperating(JSONArray row) {
        if (row == null || (row.length() != 7 && row.length() != 8)) return null;
        try {
            var facts = new JpxAnnualSummary.OperatingFacts(decimal(row, 0), decimal(row, 1),
                    decimal(row, 2), decimal(row, 3), decimal(row, 4), decimal(row, 5), decimal(row, 6),
                    row.length() == 8 ? decimal(row, 7) : null);
            return facts.revenue() != null && facts.revenue().signum() > 0
                    && facts.assets() != null && facts.assets().signum() > 0 && facts.netAssets() != null
                    && facts.netAssets().compareTo(facts.assets()) <= 0 && facts.issuedShares() != null
                    && facts.issuedShares().signum() > 0 && facts.issuedShares().stripTrailingZeros().scale() <= 0
                    ? facts : null;
        } catch (JSONException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static BigDecimal decimal(JSONArray row, int index) throws JSONException {
        if (row.isNull(index)) return null;
        String value = row.getString(index);
        if (value.length() > 45 || !value.matches("-?[0-9]+(?:[.][0-9]+)?"))
            throw new IllegalArgumentException("Invalid cached operating fact");
        return new BigDecimal(value);
    }

    private static JSONObject encode(Entry entry) {
        try {
            var json = new JSONObject().put("checked", entry.checkedThrough().toString()).put("hold", entry.hold())
                    .put("parser_version", entry.parserVersion()).put("events", JpxDisclosureEvidence.encode(entry.events()));
            if (entry.annual() != null) encodeAnnual(json, entry.annual());
            if (entry.previousAnnual() != null) {
                json.put("previous", encodeAnnual(new JSONObject(), entry.previousAnnual()));
            }
            return json;
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static JSONObject encodeAnnual(JSONObject destination, JpxAnnualSummary.Annual annual) throws JSONException {
        if (!annual.adjustments().isEmpty()) {
            var rows = new JSONArray();
            for (var action : annual.adjustments()) {
                rows.put(new JSONArray().put(action.exDay().toString()).put(action.recordDay().toString())
                        .put(action.oldShares().toPlainString()).put(action.newShares().toPlainString()));
            }
            destination.put("basis", rows);
        }
        var facts = annual.operating();
        if (facts != null) {
            var row = new JSONArray();
            for (var value : new BigDecimal[]{facts.cashFlow(), facts.revenue(), facts.assets(),
                    facts.netAssets(), facts.issuedShares(), facts.operatingProfit(), facts.priorProfit(), facts.priorCashFlow()}) {
                row.put(value == null ? JSONObject.NULL : value.toPlainString());
            }
            destination.put("operating", row);
        }
        if (!annual.reportingBasis().isEmpty()) destination.put("reporting_basis", annual.reportingBasis());
        if (!annual.name().isEmpty()) destination.put("company_name", annual.name());
        return destination.put("end", annual.end().toString()).put("released", annual.released().toString())
                .put("eps", annual.eps().toPlainString()).put("bps", annual.bps()==null ? JSONObject.NULL : annual.bps().toPlainString())
                .put("source", annual.source());
    }
}
