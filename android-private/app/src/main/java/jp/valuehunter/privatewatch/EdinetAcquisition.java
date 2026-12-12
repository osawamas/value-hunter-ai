package jp.valuehunter.privatewatch;

import android.content.Context;
import org.json.JSONException;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Optional evidence acquisition, deliberately not a source of formal valuation yet. */
final class EdinetAcquisition {
    private static final int LOOKBACK_DAYS = 490;
    private static final int DIRECTORY_BUDGET = 16;
    private static final long DIRECTORY_TIME_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(90);
    private static final int DOCUMENT_BUDGET = 2;
    private static final long RECENT_RECHECK_MILLIS = java.util.concurrent.TimeUnit.HOURS.toMillis(6);
    private static final long HISTORICAL_RETRY_MILLIS = java.util.concurrent.TimeUnit.HOURS.toMillis(1);
    static boolean historicalRetryDue(long attemptedAt, long now) {
        return !EdinetDirectoryCache.timestampFresh(attemptedAt, now, HISTORICAL_RETRY_MILLIS);
    }
    record Progress(String status, int days, int requiredDays, int eligible, int cached, int downloaded,
                    java.util.Map<String, ConfirmedEvidence> confirmedEvidence, boolean fullWindowFresh) {
        Progress(String status, int days, int requiredDays, int eligible, int cached, int downloaded) {
            this(status,days,requiredDays,eligible,cached,downloaded,java.util.Map.of(),false);
        }
        Progress(String status, int days, int requiredDays, int eligible, int cached, int downloaded,
                 java.util.Map<String, ConfirmedEvidence> confirmedEvidence) {
            this(status,days,requiredDays,eligible,cached,downloaded,confirmedEvidence,false);
        }
        Progress {
            confirmedEvidence = java.util.Map.copyOf(confirmedEvidence);
        }
    }

    // A same-pass publication check, not a certificate of full historical index freshness.
    record ConfirmedEvidence(EdinetAnnualDirectory.Filing filing, EdinetCsvFacts.Facts facts) {}

    static synchronized Progress advance(Context context, LocalDate valuationDay, Set<String> wanted,
                                         BooleanSupplier stopped) throws IOException, JSONException {
        if (stopped.getAsBoolean() || !MarketNetwork.allowed() || wanted.isEmpty())
            return new Progress("paused",0,0,0,0,0);
        String key = EdinetCredentials.load(context);
        if (key.isEmpty()) return new Progress("not_configured",0,0,0,0,0);
        BooleanSupplier cancelled = () -> stopped.getAsBoolean() || !MarketNetwork.allowed()
                || !key.equals(EdinetCredentials.load(context));
        var client = new EdinetClient(key);
        var index = new EdinetDirectoryCache(context);
        var evidence = new EdinetEvidenceCache(context);
        LocalDate last = valuationDay.minusDays(1);
        LocalDate first = last.minusDays(LOOKBACK_DAYS - 1);
        long directoryStarted = System.nanoTime();
        var progress = index.advance(first,last,DIRECTORY_BUDGET,client::directory,cancelled,
                () -> directoryTimeExhausted(directoryStarted,System.nanoTime()));
        if (cancelled.getAsBoolean())
            return new Progress("paused",progress.present(),progress.required(),0,0,0);
        if (!progress.complete())
            return new Progress("directory_pending",progress.present(),progress.required(),0,0,0);
        // Recent cached lists can change even if the trading date has not advanced.
        // Bound rechecks by the existing directory request and time budgets.
        long recheckNow = System.currentTimeMillis();
        int remaining = DIRECTORY_BUDGET - progress.fetched();
        var recentDays = java.util.List.of(last, last.minusDays(1));
        for (var date : recentDays) {
            if (cancelled.getAsBoolean())
                return new Progress("paused",progress.present(),progress.required(),0,0,0);
            if (EdinetDirectoryCache.timestampFresh(index.validatedAt(date),recheckNow,RECENT_RECHECK_MILLIS)) continue;
            if (remaining <= 0 || directoryTimeExhausted(directoryStarted,System.nanoTime()))
                return new Progress("recent_directory_pending",progress.present(),progress.required(),0,0,0);
            var fresh = client.directory(date);
            if (cancelled.getAsBoolean())
                return new Progress("paused",progress.present(),progress.required(),0,0,0);
            index.save(date, fresh);
            remaining--;
        }
        // Reserve a bounded slice for historical revalidation, leaving document acquisition intact.
        // Walk oldest validated dates first, including legacy caches without timestamps.
        if (remaining > 0 && !directoryTimeExhausted(directoryStarted,System.nanoTime())) {
            var historyRetry = context.getSharedPreferences("edinet-history-retry-v1", Context.MODE_PRIVATE);
            var cleanupHistory = historyRetry.edit();
            for (String name : historyRetry.getAll().keySet()) {
                try {
                    var date = LocalDate.parse(name);
                    if (date.isBefore(first) || date.isAfter(last.minusDays(2))) cleanupHistory.remove(name);
                } catch (java.time.format.DateTimeParseException ignored) { }
            }
            cleanupHistory.apply();
            var historical = new ArrayList<LocalDate>();
            var checkedAt = new java.util.HashMap<LocalDate, Long>();
            for (var date : EdinetDirectoryCache.days(first,last.minusDays(2))) {
                if (cancelled.getAsBoolean())
                    return new Progress("paused",progress.present(),progress.required(),0,0,0);
                if (directoryTimeExhausted(directoryStarted,System.nanoTime())) break;
                if (!historicalRetryDue(historyRetry.getLong(date.toString(),0L),recheckNow)) continue;
                long checked = index.validatedAt(date);
                if (!EdinetDirectoryCache.timestampFresh(checked,recheckNow,
                        java.util.concurrent.TimeUnit.DAYS.toMillis(7))) {
                    historical.add(date);
                    checkedAt.put(date, checked > recheckNow ? 0L : checked);
                }
            }
            historical.sort(Comparator.comparingLong((LocalDate date) -> checkedAt.get(date))
                    .thenComparing(Comparator.naturalOrder()));
            int refreshBudget = Math.min(4, remaining);
            for (var date : historical) {
                if (cancelled.getAsBoolean())
                    return new Progress("paused",progress.present(),progress.required(),0,0,0);
                if (refreshBudget <= 0 || directoryTimeExhausted(directoryStarted,System.nanoTime())) break;
                refreshBudget--;
                // Record attempts separately from validated payload timestamps.
                // A failure must rotate out temporarily, not certify stale data.
                historyRetry.edit().putLong(date.toString(),System.currentTimeMillis()).apply();
                try {
                    var fresh = client.directory(date);
                    if (cancelled.getAsBoolean())
                        return new Progress("paused",progress.present(),progress.required(),0,0,0);
                    index.save(date,fresh);
                    historyRetry.edit().remove(date.toString()).apply();
                } catch (EdinetClient.Status status) {
                    throw status;
                } catch (IOException | JSONException unavailable) {
                    // Preserve old evidence; never mark a failed refresh as fresh.
                    if (cancelled.getAsBoolean())
                        return new Progress("paused",progress.present(),progress.required(),0,0,0);
                }
            }
        }
        var filings = index.filings(first,last,cancelled);
        for (String documentId : EdinetAnnualDirectory.blockedDocumentIds(filings, valuationDay)) {
            if (cancelled.getAsBoolean())
                return new Progress("paused",progress.present(),progress.required(),0,0,0);
            evidence.invalidateDocument(documentId);
        }
        var activeIds = new java.util.HashSet<String>();
        for (var filing : filings) {
            if (cancelled.getAsBoolean())
                return new Progress("paused",progress.present(),progress.required(),0,0,0);
            if (filing.documentId().matches("[A-Z0-9]{8}")) activeIds.add(filing.documentId());
        }
        evidence.pruneOutside(activeIds, cancelled);
        if (cancelled.getAsBoolean())
            return new Progress("paused",progress.present(),progress.required(),0,0,0);
        var blockedIds = new java.util.HashSet<>(EdinetAnnualDirectory.blockedDocumentIds(filings, valuationDay));
        var selected = EdinetAnnualDirectory.select(filings,valuationDay);
        var queue = new ArrayList<EdinetAnnualDirectory.Filing>();
        for (var filing : selected.values()) {
            if (wanted.contains(filing.code()) && filing.csv()) queue.add(filing);
        }
        // Snapshot locally stored facts once; count them independently of network budget.
        var storedFacts = new java.util.HashMap<String, EdinetCsvFacts.Facts>();
        for (var filing : queue) {
            if (cancelled.getAsBoolean()) return new Progress("paused",progress.present(),progress.required(),queue.size(),0,0);
            var facts = evidence.load(filing);
            if (facts != null) storedFacts.put(filing.documentId(),facts);
        }
        int cached = 0, downloaded = 0, attempted = 0;
        // Avoid one malformed or oversized document permanently starving the queue.
        var retry = context.getSharedPreferences("edinet-retry-v1",Context.MODE_PRIVATE);
        // Keep retry history bounded by the same validated directory window.
        // Preserve unrelated preference keys and avoid pruning from an empty index.
        if (!activeIds.isEmpty()) {
            var cleanup = retry.edit();
            boolean changed = false;
            for (String id : retry.getAll().keySet()) {
                if (cancelled.getAsBoolean())
                    return new Progress("paused",progress.present(),progress.required(),queue.size(),storedFacts.size(),0);
                if (id.matches("[A-Z0-9]{8}") && !activeIds.contains(id)) {
                    cleanup.remove(id);
                    changed = true;
                }
            }
            if (cancelled.getAsBoolean())
                return new Progress("paused",progress.present(),progress.required(),queue.size(),storedFacts.size(),0);
            if (changed) cleanup.apply();
        }
        long now = System.currentTimeMillis();
        // Prioritize missing facts over cached rechecks; within each group rotate oldest due first.
        // Cooldown checks below still apply to both groups.
        queue.sort(Comparator.comparing((EdinetAnnualDirectory.Filing f) -> storedFacts.containsKey(f.documentId()))
                .thenComparingLong(f -> retry.getLong(f.documentId(),0))
                .thenComparing(EdinetAnnualDirectory.Filing::code));
        cached = storedFacts.size();
        var confirmedEvidence = new java.util.HashMap<String, ConfirmedEvidence>();
        // Reuse only successfully validated and persisted lists within this pass.
        var refreshedDays = new java.util.HashMap<LocalDate, java.util.List<EdinetAnnualDirectory.Filing>>();
        for (var filing : queue) {
            if (cancelled.getAsBoolean()) break;
            if (blockedIds.contains(filing.documentId())) continue;
            var stored = storedFacts.get(filing.documentId());
            // A stored fact is not proof of current publication eligibility.
            // Rotate successful checks using the same bounded retry queue.
            if (attempted >= DOCUMENT_BUDGET) break;
            if (retry.getLong(filing.documentId(),0) > now) continue;
            attempted++;
            try {
                var submissionDay = filing.submitted().toLocalDate();
                var fresh = refreshedDays.get(submissionDay);
                if (fresh == null) {
                    var freshDirectory = client.directory(submissionDay);
                    // Persist changed publication flags even when the document is rejected.
                    if (cancelled.getAsBoolean()) break;
                    index.save(submissionDay, freshDirectory);
                    fresh = EdinetAnnualDirectory.parse(freshDirectory, submissionDay);
                    refreshedDays.put(submissionDay, fresh);
                }
                // A refreshed list can invalidate a different queued issuer's original.
                for (String id : EdinetAnnualDirectory.blockedDocumentIds(fresh, valuationDay)) {
                    if (blockedIds.add(id)) {
                        evidence.invalidateDocument(id);
                        confirmedEvidence.values().removeIf(item -> item.filing().documentId().equals(id));
                        if (storedFacts.remove(id) != null) cached--;
                    }
                }
                if (blockedIds.contains(filing.documentId())) {
                    retry.edit().putLong(filing.documentId(),now + 86400000L).apply();
                    continue;
                }
                var confirmed = EdinetAnnualDirectory.select(fresh,valuationDay).get(filing.code());
                if (!filing.equals(confirmed)) {
                    evidence.invalidate(filing);
                    if (storedFacts.remove(filing.documentId()) != null) cached--;
                    retry.edit().putLong(filing.documentId(),now + 86400000L).apply();
                    continue;
                }
                if (cancelled.getAsBoolean()) break;
                if (stored != null) {
                    confirmedEvidence.put(filing.code(),new ConfirmedEvidence(confirmed,stored));
                    retry.edit().putLong(filing.documentId(),now + 86400000L).apply();
                    continue;
                }
                var facts = EdinetCsvFacts.read(client.annualCsv(filing),filing);
                if (cancelled.getAsBoolean()) break;
                evidence.save(filing,facts);
                retry.edit().putLong(filing.documentId(),now + 86400000L).apply();
                downloaded++;
                storedFacts.put(filing.documentId(),facts);
                confirmedEvidence.put(filing.code(),new ConfirmedEvidence(confirmed,facts));
                cached++;
            } catch (EdinetClient.Status status) {
                if (cancelled.getAsBoolean()) break;
                if (status.code != 404 && status.code != 410) throw status;
                evidence.invalidate(filing);
                if (storedFacts.remove(filing.documentId()) != null) cached--;
                retry.edit().putLong(filing.documentId(),now + 86400000L).apply();
            } catch (IOException | JSONException invalid) {
                if (cancelled.getAsBoolean()) break;
                retry.edit().putLong(filing.documentId(),now + 3600000L).apply();
            }
        }
        if (cancelled.getAsBoolean())
            return new Progress("paused",progress.present(),progress.required(),queue.size(),cached,downloaded);
        // Re-select across the complete cached window after all same-pass list refreshes.
        // A different submission day can reveal a superseding annual report or correction.
        // This is still not a certificate that every cached day was refreshed today.
        if (!confirmedEvidence.isEmpty()) {
            var refreshedFilings = index.filings(first,last,cancelled);
            if (cancelled.getAsBoolean())
                return new Progress("paused",progress.present(),progress.required(),queue.size(),cached,downloaded);
            var refreshedSelection = EdinetAnnualDirectory.select(refreshedFilings,valuationDay);
            var refreshedBlocked = EdinetAnnualDirectory.blockedDocumentIds(refreshedFilings,valuationDay);
            confirmedEvidence.entrySet().removeIf(item ->
                    !item.getValue().filing().equals(refreshedSelection.get(item.getKey()))
                    || refreshedBlocked.contains(item.getValue().filing().documentId()));
        }
        if (cancelled.getAsBoolean())
            return new Progress("paused",progress.present(),progress.required(),queue.size(),cached,downloaded);
        // Continue only when an uncached, unblocked document remains immediately due.
        // Cached publication rechecks and failures in cooldown must not create an endless chain.
        long nextCheck = System.currentTimeMillis();
        boolean pending = queue.stream().anyMatch(filing ->
                !blockedIds.contains(filing.documentId())
                && !storedFacts.containsKey(filing.documentId())
                && retry.getLong(filing.documentId(),0) <= nextCheck);
        // Only evaluate the expensive full-window gate when a caller has evidence to consider.
        boolean windowFresh = !confirmedEvidence.isEmpty()
                && fullWindowFresh(index,first,last,System.currentTimeMillis(),cancelled);
        if (cancelled.getAsBoolean())
            return new Progress("paused",progress.present(),progress.required(),queue.size(),cached,downloaded);
        return new Progress(pending ? "documents_pending" : "evidence_only",
                progress.present(),progress.required(),queue.size(),cached,downloaded,
                confirmedEvidence,windowFresh);
    }

    // Full-window freshness is a separate gate, not proof that a filing is usable.
    static boolean fullWindowFresh(EdinetDirectoryCache index, LocalDate first, LocalDate last,
                                   long now, BooleanSupplier stopped) {
        for (var date : EdinetDirectoryCache.days(first,last)) {
            if (stopped.getAsBoolean()) return false;
            long maxAge = date.isBefore(last.minusDays(1))
                    ? java.util.concurrent.TimeUnit.DAYS.toMillis(7) : RECENT_RECHECK_MILLIS;
            if (!EdinetDirectoryCache.timestampFresh(index.validatedAt(date),now,maxAge)) return false;
        }
        return !stopped.getAsBoolean();
    }

    static boolean recentRecheckDue(long checkedAt, long now) {
        return checkedAt <= 0 || checkedAt > now || now - checkedAt >= RECENT_RECHECK_MILLIS;
    }

    // Monotonic elapsed time; an in-flight request may finish after the soft limit.
    static boolean directoryTimeExhausted(long started, long now) {
        return now - started >= DIRECTORY_TIME_NANOS;
    }

    private EdinetAcquisition() {}
}
