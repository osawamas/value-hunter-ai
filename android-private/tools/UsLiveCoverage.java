package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.TreeSet;

/** Public-source runner for the same US screening code used by the app. */
public final class UsLiveCoverage {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static final String FX = "https://api.frankfurter.dev/v2/rates?base=USD&quotes=JPY";
    private static final String FACTS = "https://data.sec.gov/api/xbrl/companyfacts/CIK%010d.json";
    private static final JSONArray SOURCES = new JSONArray();
    private static final java.util.Set<String> SEEN_HOSTS = new java.util.HashSet<>();

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[1].equals("--share-holds")) {
            System.out.println(sampleShareHolds(new JSONObject(Files.readString(Path.of(args[0])))));
            return;
        }
        if (args.length == 2 && args[1].equals("--parallel-sample")) {
            System.out.println(compareSample(new JSONObject(Files.readString(Path.of(args[0])))));
            return;
        }
        var directory = Path.of(args[0]);
        var report = new JSONObject().put("status", "inputs_unavailable").put("stage", "listing_scope").put("sources", SOURCES);
        try {
            var options = java.util.Arrays.asList(args).subList(1, args.length);
            if (options.contains("--export-scope")) {
                var nyse = UsMarketCoverage.directory(Files.readString(directory.resolve("otherlisted.txt")), false);
                var nasdaq = UsMarketCoverage.directory(Files.readString(directory.resolve("nasdaqlisted.txt")), true);
                if (!nyse.date().equals(nasdaq.date()) || !UsDailyCloses.tradingDay(nyse.date())
                        || !UsMarketCoverage.sessionSnapshot(nyse.timestamp())
                        || !UsMarketCoverage.sessionSnapshot(nasdaq.timestamp()))
                    throw new IOException("Unverified listing scope");
                var scope = new TreeSet<>(nyse.symbols());
                scope.addAll(nasdaq.symbols());
                Files.writeString(directory.resolve("verified-scope.json"), new JSONObject()
                        .put("trade_date", nyse.date().toString()).put("symbols", new JSONArray(scope)).toString());
                report.put("status", "scope_exported").put("scope", scope.size());
            } else {
                assess(directory, report, options.contains("--probe-nasdaq-close"), options.contains("--alpaca"));
            }
        } catch (HttpFailure denied) {
            report.put("error", "HttpFailure").put("http_status", denied.status);
        } catch (IOException | org.json.JSONException unavailable) {
            report.put("error", unavailable.getClass().getSimpleName());
        } finally {
            Files.writeString(directory.resolve("us-public-coverage.json"), report.toString(2));
            System.out.println(new JSONObject(report, new String[]{"status", "stage", "error", "trade_date", "scope", "closes", "batch_history_import", "batch_history_bytes", "early_disclosure_groups_queued", "sec_original_disclosure_attempts_by_group", "sec_original_disclosure_confirmed", "valuation"}));
        }
    }

    private static void assess(Path directory, JSONObject report, boolean probeNasdaq, boolean useAlpaca) throws Exception {
        var nyse = UsMarketCoverage.directory(Files.readString(directory.resolve("otherlisted.txt")), false);
        var nasdaq = UsMarketCoverage.directory(Files.readString(directory.resolve("nasdaqlisted.txt")), true);
        var day = nyse.date();
        report.put("trade_date", day.toString()).put("listing_inputs", new JSONObject()
                .put("nyse_date", nyse.date().toString()).put("nyse_time", String.valueOf(nyse.timestamp()))
                .put("nasdaq_date", nasdaq.date().toString()).put("nasdaq_time", String.valueOf(nasdaq.timestamp())));
        if (probeNasdaq && UsDailyCloses.tradingDay(day)) report.put("nasdaq_official_preview", probeNasdaqClose(day));
        if (!day.equals(nasdaq.date()) || !UsDailyCloses.tradingDay(day)
                || !UsMarketCoverage.sessionSnapshot(nyse.timestamp())
                || !UsMarketCoverage.sessionSnapshot(nasdaq.timestamp())) {
            var reasons = new JSONArray();
            if (!day.equals(nasdaq.date())) reasons.put("listing_dates_disagree");
            if (!UsDailyCloses.tradingDay(day)) reasons.put("not_a_trading_session");
            if (!UsMarketCoverage.sessionSnapshot(nyse.timestamp())) reasons.put("nyse_outside_session_window");
            if (!UsMarketCoverage.sessionSnapshot(nasdaq.timestamp())) reasons.put("nasdaq_outside_session_window");
            report.put("status", "dated_listing_pair_unverified").put("listing_rejection_reasons", reasons);
            return;
        }
        var scope = new TreeSet<>(nyse.symbols());
        scope.addAll(nasdaq.symbols());
        report.put("scope", scope.size()).put("stage", "closing_prices");
        var alpacaSplits = new java.util.HashMap<String, java.time.LocalDate>();
        var priceHistory = new JSONObject();
        var closes = useAlpaca ? alpacaCloses(day, scope, report, alpacaSplits, priceHistory) : null;
        var expandedHistory = directory.resolve("verified-history.json");
        if (useAlpaca && Files.isRegularFile(expandedHistory)) {
            long bytes = Files.size(expandedHistory);
            report.put("batch_history_bytes", bytes);
            if (bytes > UsDeviceFinancials.HISTORY_MAX_BYTES) {
                report.put("batch_history_import", "size_limit");
            } else {
                var imported = new JSONObject(Files.readString(expandedHistory));
                if (day.toString().equals(imported.optString("date")) && "IWV".equals(imported.optString("benchmark"))) {
                    for (String field : imported.keySet()) priceHistory.put(field, imported.get(field));
                    var confirmed = imported.optJSONObject("confirmed");
                    report.put("batch_history_confirmed", confirmed == null ? 0 : confirmed.length())
                            .put("batch_history_import", "verified");
                } else {
                    report.put("batch_history_import", "scope_mismatch");
                }
            }
        }
        String closeSource = closes == null ? UsDoltCloses.SOURCE : "alpaca_delayed_sip_raw";
        if (closes != null) report.put("quote_path", closeSource);
        UsDoltCloses.Download download = url -> new JSONObject(read(url, ""));
        if (closes == null) try {
            try {
                closes = UsDoltCloses.fetch(day, download);
            } catch (java.net.SocketTimeoutException timeout) {
                closes = null;
            }
            if (closes == null || closes.length() == 0) {
                report.put("quote_path", "dolt_scoped_symbol_batches");
                var scoped = UsDoltCloses.fetchScoped(day, scope, download);
                closes = scoped.rows();
                report.put("quote_symbols_queried", scoped.queriedSymbols())
                        .put("quote_pass_timed_out", scoped.timedOut());
            } else {
                report.put("quote_path", "dolt_date_manifest");
            }
        } catch (org.json.JSONException invalidCloses) {
            report.put("status", "dated_close_provider_response_unverified");
            return;
        }
        if (closes.length() == 0) {
            report.put("closes", 0).put("status", report.optBoolean("quote_pass_timed_out")
                    ? "scoped_close_timeout" : "dated_closes_unavailable");
            return;
        }
        var prices = UsDeviceFinancials.prices(closes);
        long matchingCloses = scope.stream().filter(prices::containsKey).count();
        report.put("closes", matchingCloses);
        var missingClose = new TreeSet<>(scope);
        missingClose.removeAll(prices.keySet());
        report.put("missing_close_count", missingClose.size());
        if (!missingClose.isEmpty() && missingClose.size() <= 100) {
            report.put("missing_close_symbols", new JSONArray(missingClose));
            if (useAlpaca && closeSource.equals("alpaca_delayed_sip_raw")) {
                try {
                    var repairs = UsDoltCloses.supplement(day, missingClose,
                            url -> new JSONObject(read(url, "", Duration.ofSeconds(12))));
                    report.put("dolt_missing_close_candidates", repairs.length());
                } catch (IOException | JSONException unavailable) {
                    report.put("dolt_missing_close_error", unavailable.getClass().getSimpleName());
                }
            }
        }
        if (matchingCloses == 0) {
            report.put("status", "no_dated_closes_for_listed_scope");
            return;
        }
        var contact = System.getenv().getOrDefault("SEC_USER_AGENT", "").trim();
        if (!contact.contains("@") || contact.contains("\n") || contact.contains("\r")) {
            report.put("status", "sec_contact_unconfigured");
            return;
        }
        report.put("stage", "trade_date_fx");
        var rates = new JSONArray(read(FX + "&from=" + day.minusDays(7) + "&to=" + day, ""));
        var fx = UsScreen.readFx(rates, day);
        if (!day.equals(fx.date())) {
            report.put("status", "trade_date_fx_unavailable");
            return;
        }
        report.put("stage", "split_verification");
        var splits = alpacaSplits.isEmpty()
                ? UsDoltCloses.allSplits(day.minusMonths(16), day, url -> new JSONObject(read(url, ""))) : alpacaSplits;
        report.put("split_source", alpacaSplits.isEmpty() ? UsDoltCloses.SOURCE : "alpaca_corporate_actions");
        report.put("stage", "sec_facts");
        var registry = new JSONObject(read(UsDeviceFinancials.SEC_DIRECTORY, contact));
        var targets = UsDeviceFinancials.targets(nyse, nasdaq, registry, prices.keySet());
        report.put("financial_targets", targets.length()).put("financial_processed", 0);
        var rows = new JSONArray();
        var checkpoint = new JSONObject().put("coverage_listing_date", day.toString())
                .put("replay_condition_audit", true)
                .put("host_replay_export", privateReplayExport())
                .put("coverage_symbols", new JSONArray(scope)).put("results", rows);
        var deadline = Instant.now().plus(Duration.ofMinutes(useAlpaca ? 5 : 7));
        int processed = 0;
        int identityRetries = 0;
        int identityRecovered = 0;
        boolean identityRetryStopped = false;
        var retriedIssuers = new java.util.HashSet<Integer>();
        var identityOutcomes = new JSONObject();
        var fsds = readFsds(directory, report);
        var beforeFsds = new java.util.HashMap<String, JSONObject>();
        var beforeExpandedFacts = new java.util.HashMap<String, JSONObject>();
        var factsByIssuer = new java.util.HashMap<Integer, JSONObject>();
        var originals = new DisclosureBudget(contact);
        try (var archive = companyFactsArchive(report); var submissions = submissionsArchive(report)) {
            var submissionEntries = new SubmissionEntries(submissions, report);
            // Explore all three groups before companyfacts can consume the deadline.
            // Local archive reads are bounded; original-document network cap is unchanged.
            var earlyRows = new java.util.HashMap<String, DisclosureBudget.Candidate>();
            var earlyTargets = new java.util.ArrayList<JSONObject>();
            for (int index = 0; index < targets.length(); index++) earlyTargets.add(targets.getJSONObject(index));
            java.util.Collections.shuffle(earlyTargets, new java.util.Random(day.toEpochDay()));
            int[] examined = new int[3], queued = new int[3];
            for (var target : earlyTargets) {
                if (Instant.now().isAfter(deadline.minusSeconds(60))) break;
                String symbol = target.getString("symbol");
                if (!prices.containsKey(symbol)) continue;
                int priority = UsDeviceFinancials.marketActivityPriority(day, symbol, prices, priceHistory);
                int group = DisclosureBudget.group(priority);
                if (examined[group] >= 32 || queued[group] >= 8) continue;
                examined[group]++;
                var row = UsDeviceFinancials.activityRow(target);
                var documents = submissionEntries.attach(target.getInt("cik"), day, row);
                if (documents.isEmpty()) continue;
                var candidate = new DisclosureBudget.Candidate(row, documents, priority);
                earlyRows.put(symbol, candidate);
                originals.queue.add(candidate);
                queued[group]++;
            }
            report.put("price_first_shock_issuers_queued", queued[0])
                    .put("early_disclosure_groups_examined", new JSONArray(examined))
                    .put("early_disclosure_groups_queued", new JSONArray(queued));
            for (; processed < targets.length() && Instant.now().isBefore(originals.queue.isEmpty() ? deadline : deadline.minusSeconds(45)); processed++) {
                var target = targets.getJSONObject(processed);
                int cik = target.getInt("cik");
                var payload = factsByIssuer.get(cik);
                if (payload == null) {
                    try {
                        try {
                            payload = archive == null
                                    ? new JSONObject(read(String.format(Locale.ROOT, FACTS, cik), contact))
                                    : archiveFacts(archive, cik);
                        } catch (InvalidCompanyFacts rejected) {
                            if (!"sec_archive_cik_mismatch".equals(rejected.reason)
                                    || identityRetryStopped || identityRetries >= 20
                                    || Duration.between(Instant.now(), deadline).toSeconds() < 100
                                    || !retriedIssuers.add(cik)) throw rejected;
                            identityRetries++;
                            try {
                                payload = new JSONObject(read(String.format(Locale.ROOT, FACTS, cik), contact,
                                        Duration.ofSeconds(6)));
                                if (!UsFinancialFacts.matchesIssuer(payload, cik)) {
                                    identityOutcomes.put(Integer.toString(cik), "response_cik_mismatch");
                                    throw rejected;
                                }
                                identityOutcomes.put(Integer.toString(cik), "recovered");
                                identityRecovered++;
                            } catch (HttpFailure denied) {
                                identityOutcomes.put(Integer.toString(cik), "http_" + denied.status);
                                if (denied.status != 404) identityRetryStopped = true;
                                throw rejected;
                            } catch (IOException unverified) {
                                identityOutcomes.put(Integer.toString(cik), "transport_unavailable");
                                identityRetryStopped = true;
                                throw rejected;
                            } finally {
                                Thread.sleep(350);
                            }
                        }
                        if (payload == null) {
                            UsDeviceFinancials.recordFetchOutcome(checkpoint, target.getString("symbol"),
                                    new UsDeviceFinancials.FetchAssessment(null, "sec_not_in_bulk_archive"));
                            continue;
                        }
                        if ((archive == null || retriedIssuers.contains(cik)) && factsByIssuer.size() < 64)
                            factsByIssuer.put(cik, payload);
                    } catch (HttpFailure denied) {
                        if (denied.status != 404) break;
                        UsDeviceFinancials.recordFetchOutcome(checkpoint, target.getString("symbol"),
                                new UsDeviceFinancials.FetchAssessment(null, "sec_not_found"));
                        if (archive == null) Thread.sleep(350);
                        continue;
                    } catch (org.json.JSONException invalidIssuer) {
                        String reason = invalidIssuer instanceof InvalidCompanyFacts invalid
                                ? invalid.reason : jsonRejection(invalidIssuer);
                        UsDeviceFinancials.recordFetchOutcome(checkpoint, target.getString("symbol"),
                                new UsDeviceFinancials.FetchAssessment(null, reason));
                        if (archive == null) Thread.sleep(350);
                        continue;
                    } catch (IOException unavailable) {
                        report.put("financial_stop", unavailable.getClass().getSimpleName());
                        break;
                    }
                    if (archive == null) Thread.sleep(350);
                }
                UsDeviceFinancials.FetchAssessment result;
                try {
                    var selectedPayload = payload;
                    result = UsDeviceFinancials.assessFetch(target, payload, day);
                    if (result.row() == null || result.row().optBoolean("partial_value")) {
                        var supplement = fsds.optJSONObject(Integer.toString(cik));
                        var merged = supplement == null ? null : supplementBalance(payload, supplement);
                        if (merged != null) {
                            var alternate = UsDeviceFinancials.assessFetch(target, merged, day);
                            if (alternate.row() != null && (result.row() == null
                                    || !alternate.row().optBoolean("partial_value"))) {
                                beforeFsds.put(target.getString("symbol"),
                                        result.row() == null ? UsDeviceFinancials.activityRow(target) : result.row());
                                result = alternate;
                                selectedPayload = merged;
                                result.row().put("financial_supplement", "sec_fsds");
                            }
                        }
                    }
                    if (result.row() != null) {
                        var before = UsFinancialFacts.independentFacts(selectedPayload, day, false);
                        if (!before.similar(result.row().optJSONObject("independent_facts"))) {
                            var baseline = UsDeviceFinancials.assessFetch(target, selectedPayload, day, false).row();
                            beforeExpandedFacts.put(target.getString("symbol"),
                                    baseline == null ? UsDeviceFinancials.activityRow(target) : baseline);
                        }
                    }
                } catch (JSONException malformedIssuer) {
                    result = new UsDeviceFinancials.FetchAssessment(null, "sec_unusable_financial_row");
                }
                int activityPriority = UsDeviceFinancials.marketActivityPriority(
                        day, target.getString("symbol"), prices, priceHistory);
                var early = earlyRows.remove(target.getString("symbol"));
                if (result.row() != null || activityPriority > 0 || early != null) {
                    var row = result.row() != null ? result.row() : early != null
                            ? early.row() : UsDeviceFinancials.activityRow(target);
                    java.util.List<UsDisclosureEvidence.Original> documents;
                    if (early != null) {
                        originals.queue.remove(early);
                        documents = early.documents();
                        for (String field : java.util.List.of("sec_sic", "disclosure_events"))
                            if (early.row().has(field)) row.put(field, early.row().get(field));
                    } else documents = submissionEntries.attach(cik, day, row);
                    if (!documents.isEmpty())
                        originals.queue.add(new DisclosureBudget.Candidate(row, documents, activityPriority));
                    if (result.row() != null) rows.put(row);
                }
                UsDeviceFinancials.recordFetchOutcome(checkpoint, target.getString("symbol"), result);
                report.put("financial_processed", processed + 1);
            }
        }
        originals.resolve(day, deadline, rows);
        var hash = UsReferenceAlerts.sha256(closes.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        report.put("fsds_improved_financial_rows", beforeFsds.size());
        report.put("stage", "valuation_join").put("sec_evidence_rows", rows.length())
                .put("sec_identity_retries", identityRetries).put("sec_identity_recovered", identityRecovered)
                .put("sec_identity_retry_outcomes", identityOutcomes);
        priceHistory.put("activity_audit", true);
        report.put("sec_original_disclosure_attempts", originals.attempted)
                .put("sec_original_disclosure_confirmed", originals.confirmed)
                .put("sec_original_disclosure_attempts_by_group", new JSONArray(originals.attemptsByGroup))
                .put("sec_original_disclosure_by_symbol", originals.outcomes);
        var measured = UsDeviceFinancials.scopedAssessment(day, closeSource, hash, checkpoint, prices, fx, splits, priceHistory);
        report.put("parallel_operating_comparison",
                compareParallelOperating(day, closeSource, hash, rows, prices, fx, splits, priceHistory));
        report.put("expanded_facts_comparison", compareFinancialInputs(day, closeSource, hash, rows,
                prices, fx, splits, priceHistory, beforeExpandedFacts)
                .put("changed_input_rows", beforeExpandedFacts.size()));
        if (!fsds.isEmpty()) {
            report.put("fsds_valuation_comparison", compareFinancialInputs(day, closeSource, hash, rows,
                    prices, fx, splits, priceHistory, beforeFsds));
        }
        var withoutPaired = new JSONObject(priceHistory.toString())
                .put("disable_paired_operating", true).put("activity_audit", false);
        var withPaired = new JSONObject(priceHistory.toString()).put("activity_audit", false);
        var beforePaired = UsReferenceAlerts.read(UsDeviceFinancials.screen(day, closeSource, hash, rows,
                prices, fx, splits, withoutPaired), java.util.Set.of(closeSource)).rows().keySet();
        var afterPaired = UsReferenceAlerts.read(UsDeviceFinancials.screen(day, closeSource, hash, rows,
                prices, fx, splits, withPaired), java.util.Set.of(closeSource)).rows().keySet();
        var pairedAdded = afterPaired.stream().filter(symbol -> !beforePaired.contains(symbol)).sorted().toList();
        var pairedLost = beforePaired.stream().filter(symbol -> !afterPaired.contains(symbol)).sorted().toList();
        report.put("paired_operating_comparison", new JSONObject()
                .put("before", beforePaired.size()).put("after", afterPaired.size())
                .put("added_symbols", new JSONArray(pairedAdded)).put("lost_symbols", new JSONArray(pairedLost)));
        var withoutIndependent = new JSONObject(priceHistory.toString()).put("disable_independent_valuation", true);
        var beforeIndependent = UsReferenceAlerts.read(UsDeviceFinancials.screen(day, closeSource, hash, rows,
                prices, fx, splits, withoutIndependent), java.util.Set.of(closeSource)).rows().keySet();
        int afterIndependent = measured.getInt("total_assessed");
        report.put("independent_valuation_comparison", new JSONObject()
                .put("before", beforeIndependent.size()).put("after", afterIndependent)
                .put("net_added", afterIndependent - beforeIndependent.size()));
        var previousStage = new JSONObject(priceHistory.toString())
                .put("disable_staged_valuation", true).put("activity_audit", false);
        var beforeStaged = UsReferenceAlerts.read(UsDeviceFinancials.screen(day, closeSource, hash, rows,
                prices, fx, splits, previousStage), java.util.Set.of(closeSource)).rows().keySet();
        report.put("staged_valuation_comparison", new JSONObject()
                .put("before", beforeStaged.size()).put("after", afterIndependent)
                .put("net_added", afterIndependent - beforeStaged.size()));
        String status = processed != targets.length() ? "partial_financial_pass"
                : report.optBoolean("quote_pass_timed_out") ? "partial_quote_pass" : "completed_scope";
        report.put("ultra_value_audit", UsDeviceFinancials.ultraAudit(day, closeSource, hash, rows, prices, fx, splits, priceHistory));
        report.put("stage", "valuation").put("status", status)
                .put("financial_targets", targets.length()).put("financial_processed", processed)
                .put("valuation", measured);
    }

    private static JSONArray sampleShareHolds(JSONObject sample) throws JSONException {
        var day = java.time.LocalDate.parse(sample.getString("day"));
        var outputs = new JSONArray();
        var targets = sample.getJSONArray("targets");
        for (int i = 0; i < targets.length(); i++) {
            var target = targets.getJSONObject(i);
            String symbol = target.getString("symbol");
            var payload = sample.getJSONObject("facts").optJSONObject(symbol);
            if (payload == null) continue;
            var assessment = UsFinancialFacts.assess(payload, target.getInt("cik"), day);
            var filing = assessment.filing();
            if (!"shares_for_filing_missing".equals(assessment.hold()) || filing == null) continue;
            outputs.put(new JSONObject(target.toString()).put("period_end", filing.periodEnd().toString())
                    .put("filed", filing.filed().toString()).put("form", filing.form())
                    .put("accession", filing.accession()));
        }
        return outputs;
    }

    private static JSONObject compareSample(JSONObject sample) throws JSONException {
        var day = java.time.LocalDate.parse(sample.getString("day"));
        var quotes = sample.getJSONArray("quotes");
        var prices = UsDeviceFinancials.prices(quotes);
        var hash = UsReferenceAlerts.sha256(quotes.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var splits = new java.util.HashMap<String, java.time.LocalDate>();
        var events = sample.getJSONObject("splits");
        for (var keys = events.keys(); keys.hasNext();) {
            var code = keys.next();
            splits.put(code, java.time.LocalDate.parse(events.getString(code)));
        }
        var targets = sample.getJSONArray("targets");
        var rows = new JSONArray();
        var fetchHolds = new java.util.TreeMap<String, Integer>();
        var facts = sample.getJSONObject("facts");
        var originals = sample.optJSONObject("original_cover");
        var originalRows = new JSONArray();
        var verifiedHolds = new JSONArray();
        for (int i = 0; i < targets.length(); i++) {
            var target = targets.getJSONObject(i);
            var payload = facts.optJSONObject(target.getString("symbol"));
            if (payload == null) continue;
            var fetched = UsDeviceFinancials.assessFetch(target, payload, day);
            if (!fetched.hold().isEmpty()) fetchHolds.merge(fetched.hold(), 1, Integer::sum);
            if (fetched.row() != null) rows.put(fetched.row());
            var candidate = originals == null ? null : originals.optJSONObject(target.getString("symbol"));
            if (candidate != null && "exact_as_disclosed".equals(candidate.optString("status"))
                    && "shares_for_filing_missing".equals(fetched.hold())) {
                var repair = UsFinancialFacts.assess(payload, target.getInt("cik"), day).filing();
                if (repair != null) {
                    var updated = appendOriginalCover(payload, repair, candidate, target.getInt("cik"));
                    var reassessed = UsDeviceFinancials.assessFetch(target, updated, day);
                    verifiedHolds.put(new JSONObject().put("symbol", target.getString("symbol"))
                            .put("name", target.optString("name")).put("before_hold", fetched.hold())
                            .put("after_hold", reassessed.hold()).put("original", candidate));
                    if (reassessed.row() != null) originalRows.put(reassessed.row());
                    else if (fetched.row() != null) originalRows.put(fetched.row());
                } else if (fetched.row() != null) originalRows.put(fetched.row());
            } else if (fetched.row() != null) originalRows.put(fetched.row());
        }
        var rate = new UsScreen.Fx(day, sample.getDouble("fx"));
        var history = sample.optJSONObject("history");
        if (history == null) history = new JSONObject();
        history.put("activity_audit", true);
        long started = System.nanoTime();
        var minimumBefore = UsDeviceFinancials.screen(day, "Alpaca SIP sample", hash, rows, prices, rate, splits,
                new JSONObject(history.toString()).put("disable_build33_deep_decline", true))
                .getJSONObject("reference_screen");
        long afterBaseline = System.nanoTime();
        var minimumAfter = UsDeviceFinancials.screen(day, "Alpaca SIP sample", hash, rows, prices, rate, splits, history)
                .getJSONObject("reference_screen");
        long afterCandidate = System.nanoTime();
        var scopeCodes = new JSONArray();
        for (int i = 0; i < targets.length(); i++) scopeCodes.put(targets.getJSONObject(i).getString("symbol"));
        var replay = new JSONObject().put("coverage_listing_date", day.toString()).put("coverage_symbols", scopeCodes)
                .put("results", rows).put("host_replay_export", true).put("replay_condition_audit", true);
        var export = UsDeviceFinancials.scopedAssessment(day, "Alpaca SIP sample", hash, replay, prices, rate, splits,
                new JSONObject(history.toString()).put("disable_build33_deep_decline", true)).getJSONObject("host_replay");
        String revision = System.getenv("GITHUB_SHA");
        if (revision != null && revision.matches("[0-9a-f]{40}")) export.put("source_revision", revision);
        var inputHashes = new JSONObject();
        for (String field : java.util.List.of("targets", "quotes", "splits", "facts", "fx", "history")) {
            var value = sample.opt(field);
            if (value != null) inputHashes.put(field, UsReferenceAlerts.sha256(
                    value.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        var minimum = new JSONObject().put("before_ms", (afterBaseline - started) / 1_000_000)
                .put("after_ms", (afterCandidate - afterBaseline) / 1_000_000)
                .put("comparison_network_bytes", 0)
                .put("price_history_rows", history.optJSONObject("one_year_price_ratio") == null ? 0
                        : history.getJSONObject("one_year_price_ratio").length())
                .put("before", minimumBefore.getJSONObject("diagnostics"))
                .put("after", minimumAfter.getJSONObject("diagnostics"))
                .put("before_meter", minimumBefore.getJSONObject("meter_rows"))
                .put("after_meter", minimumAfter.getJSONObject("meter_rows"));
        var baseline = UsDeviceFinancials.screen(day, "Alpaca SIP sample", hash, rows, prices, rate, splits)
                .getJSONObject("reference_screen");
        var recovered = UsDeviceFinancials.screen(day, "Alpaca SIP sample", hash, originalRows, prices, rate, splits)
                .getJSONObject("reference_screen");
        var comparison = compareParallelOperating(day, "Alpaca SIP sample", hash, rows, prices,
                new UsScreen.Fx(day, sample.getDouble("fx")), splits, new JSONObject())
                .put("minimum_evidence_comparison", minimum).put("shared_input_sha256", inputHashes)
                .put("sample_scope", targets.length()).put("fx_source", sample.optString("fx_source")).put("sample_targets", targets)
                .put("fetch_holds", new JSONObject(fetchHolds)).put("sec_failures", sample.getJSONArray("failures"))
                .put("sec_fetch_ms", sample.getLong("sec_fetch_ms"))
                .put("sec_and_fx_bytes", sample.getLong("sec_and_fx_bytes"))
                .put("original_cover_bytes", sample.optLong("original_cover_bytes"))
                .put("original_cover_results", originals == null ? new JSONObject() : originals)
                .put("original_cover_reassessment", verifiedHolds)
                .put("original_cover_before", baseline.getJSONObject("diagnostics"))
                .put("original_cover_after", recovered.getJSONObject("diagnostics"))
                .put("original_cover_meter_before", baseline.getJSONObject("meter_rows"))
                .put("original_cover_meter_after", recovered.getJSONObject("meter_rows"));
        if (privateReplayExport()) comparison.put("host_replay_before", export);
        else {
            var unresolved = new JSONObject();
            var exported = export.getJSONArray("rows");
            for (int i = 0; i < exported.length(); i++) {
                var row = exported.getJSONObject(i);
                if (!row.isNull("baseline_hold"))
                    unresolved.put(row.getString("symbol"), row.getString("baseline_hold"));
            }
            comparison.put("baseline_holds_by_symbol", unresolved);
        }
        return comparison;
    }

    private static boolean privateReplayExport() {
        return "true".equals(System.getenv("VH_PRIVATE_REPLAY_EXPORT"))
                && !"true".equals(System.getenv("GITHUB_ACTIONS"));
    }

    private static JSONObject appendOriginalCover(JSONObject payload, UsFinancialFacts.Filing filing,
            JSONObject candidate, int cik) throws JSONException {
        if (candidate.optInt("cik") != cik || !candidate.optString("filed").equals(filing.filed().toString())
                || !candidate.optString("accession").equals(filing.accession())
                || !"issuer".equals(candidate.optString("share_scope"))) return payload;
        var day = java.time.LocalDate.parse(candidate.getString("share_date"));
        long shares = candidate.getLong("shares");
        if (day.isBefore(filing.periodEnd()) || day.isAfter(filing.filed()) || shares <= 0) return payload;
        var copy = new JSONObject(payload.toString());
        var facts = copy.getJSONObject("facts");
        if (!facts.has("dei")) facts.put("dei", new JSONObject());
        var dei = facts.getJSONObject("dei");
        String tag = "EntityCommonStockSharesOutstanding";
        if (!dei.has(tag)) dei.put(tag, new JSONObject().put("units", new JSONObject().put("shares", new JSONArray())));
        dei.getJSONObject(tag).getJSONObject("units").getJSONArray("shares")
                .put(new JSONObject().put("end", day.toString()).put("val", shares)
                        .put("filed", filing.filed().toString()).put("form", filing.form()).put("accn", filing.accession()));
        return copy;
    }

    private static JSONObject compareParallelOperating(java.time.LocalDate day, String source, String hash,
            JSONArray rows, java.util.Map<String, java.math.BigDecimal> prices, UsScreen.Fx fx,
            java.util.Map<String, java.time.LocalDate> splits, JSONObject history) throws JSONException {
        var baseline = new JSONArray();
        int parallelRows = 0;
        for (int i = 0; i < rows.length(); i++) {
            var row = rows.getJSONObject(i);
            if (row.has("parallel_operating")) {
                row = new JSONObject(row.toString());
                row.remove("parallel_operating");
                parallelRows++;
            }
            baseline.put(row);
        }
        var quiet = new JSONObject(history.toString()).put("activity_audit", false);
        long started = System.nanoTime();
        var before = UsDeviceFinancials.screen(day, source, hash, baseline, prices, fx, splits, quiet);
        long baselineMillis = (System.nanoTime() - started) / 1_000_000;
        started = System.nanoTime();
        var after = UsDeviceFinancials.screen(day, source, hash, rows, prices, fx, splits, quiet);
        long updatedMillis = (System.nanoTime() - started) / 1_000_000;
        return new JSONObject().put("session", day.toString()).put("price_sha256", hash)
                .put("scoped_close_symbols", prices.size()).put("financial_input_rows", rows.length())
                .put("parallel_operating_input_rows", parallelRows)
                .put("before", before.getJSONObject("reference_screen").getJSONObject("diagnostics"))
                .put("after", after.getJSONObject("reference_screen").getJSONObject("diagnostics"))
                .put("before_screen_ms", baselineMillis).put("after_screen_ms", updatedMillis)
                .put("comparison_network_bytes", 0);
    }

    private static JSONObject compareFinancialInputs(java.time.LocalDate day, String source, String hash,
            JSONArray rows, java.util.Map<String, java.math.BigDecimal> prices, UsScreen.Fx fx,
            java.util.Map<String, java.time.LocalDate> splits, JSONObject history,
            java.util.Map<String, JSONObject> previous) throws JSONException {
        var baseline = new JSONArray();
        for (int i = 0; i < rows.length(); i++) {
            var row = rows.getJSONObject(i);
            var original = previous.get(row.getString("symbol"));
            if (original != null) {
                for (String field : java.util.List.of("sec_sic", "disclosure_events", "verified_disclosure", "verified_activities")) {
                    if (row.has(field)) original.put(field, row.get(field));
                }
            }
            baseline.put(original == null ? row : original);
        }
        var quietHistory = new JSONObject(history.toString()).put("activity_audit", false);
        var after = UsReferenceAlerts.read(UsDeviceFinancials.screen(day, source, hash, rows,
                prices, fx, splits, quietHistory), java.util.Set.of(source)).rows().keySet();
        var before = previous.isEmpty() ? after : UsReferenceAlerts.read(UsDeviceFinancials.screen(day, source, hash,
                baseline, prices, fx, splits, quietHistory), java.util.Set.of(source)).rows().keySet();
        var added = after.stream().filter(symbol -> !before.contains(symbol)).sorted().toList();
        var lost = before.stream().filter(symbol -> !after.contains(symbol)).sorted().toList();
        return new JSONObject().put("before", before.size()).put("after", after.size())
                .put("added", added.size()).put("lost", lost.size())
                .put("added_symbols", new JSONArray(added)).put("lost_symbols", new JSONArray(lost))
                .put("supplemented_unassessed", previous.keySet().stream().filter(symbol -> !after.contains(symbol)).count());
    }

    private static java.util.zip.ZipFile submissionsArchive(JSONObject report) {
        String path = System.getenv().getOrDefault("SEC_SUBMISSIONS_ZIP", "");
        if (!path.isEmpty()) {
            try {
                var archive = new java.util.zip.ZipFile(path);
                report.put("industry_source", "sec_nightly_submissions_zip");
                return archive;
            } catch (IOException invalid) {
                report.put("industry_source", "archive_unreadable");
                return null;
            }
        }
        report.put("industry_source", "archive_unavailable");
        return null;
    }

    private static final class SubmissionEntries {
        final java.util.zip.ZipFile archive;
        final java.util.Map<Integer, java.util.zip.ZipEntry> byCik = new java.util.HashMap<>();
        final java.util.Set<Integer> ambiguous = new java.util.HashSet<>();
        final JSONObject outcomes = new JSONObject();

        SubmissionEntries(java.util.zip.ZipFile archive, JSONObject report) throws JSONException {
            this.archive = archive;
            report.put("sec_submissions_outcomes", outcomes);
            if (archive == null) return;
            var pattern = java.util.regex.Pattern.compile("(?:.*/)?(?:CIK)?([0-9]{1,10})[.]json",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
            var entries = archive.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                var match = pattern.matcher(entry.getName());
                if (entry.isDirectory() || !match.matches()) continue;
                long cik = Long.parseLong(match.group(1));
                if (cik <= 0 || cik > Integer.MAX_VALUE || ambiguous.contains((int) cik)) continue;
                if (byCik.putIfAbsent((int) cik, entry) != null) {
                    byCik.remove((int) cik);
                    ambiguous.add((int) cik);
                }
            }
            report.put("sec_submissions_indexed_issuers", byCik.size())
                    .put("sec_submissions_ambiguous_issuers", ambiguous.size());
        }

        java.util.List<UsDisclosureEvidence.Original> attach(int cik, java.time.LocalDate day, JSONObject row) throws JSONException {
            if (archive == null) return java.util.List.of();
            var entry = byCik.get(cik);
            int sizeLimit = 4 * 1024 * 1024;
            if (entry == null) return missing(ambiguous.contains(cik) ? "ambiguous_entry" : "entry_not_found");
            if (entry.getSize() > sizeLimit) return missing("entry_size_limit");
            try (var stream = archive.getInputStream(entry)) {
                var bytes = stream.readNBytes(sizeLimit + 1);
                if (bytes.length > sizeLimit) return missing("entry_size_limit");
                var payload = new JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                if (!UsFinancialFacts.matchesIssuer(payload, cik)) return missing("cik_mismatch");
                String sic = UsDisclosureEvidence.industryCode(payload, cik);
                if (!sic.isEmpty()) row.put("sec_sic", sic);
                missing(sic.isEmpty() ? "industry_missing" : "industry_verified");
                row.put("disclosure_events", UsDisclosureEvidence.read(payload, cik, day));
                var documents = new java.util.ArrayList<>(UsDisclosureEvidence.recentActivity(payload, cik, day));
                var insider = UsDisclosureEvidence.recentInsiderPurchaseFiling(payload,cik,day);
                if (insider != null) documents.add(0,insider);
                return java.util.List.copyOf(documents);
            } catch (IOException | JSONException rejected) {
                return missing("entry_unreadable");
            }
        }

        private java.util.List<UsDisclosureEvidence.Original> missing(String outcome) throws JSONException {
            outcomes.put(outcome, outcomes.optInt(outcome) + 1);
            return java.util.List.of();
        }
    }

    private static final class DisclosureBudget {
        record Candidate(JSONObject row, java.util.List<UsDisclosureEvidence.Original> documents, int priority) {}
        final String contact;
        final java.util.List<Candidate> queue = new java.util.ArrayList<>();
        final JSONObject outcomes = new JSONObject();
        int attempted;
        int confirmed;
        boolean stopped;

        DisclosureBudget(String contact) { this.contact = contact; }

        // Group order: acute shock, other market patterns, no market trigger.
        static int group(int priority) { return priority == 4 ? 0 : priority > 0 ? 1 : 2; }
        final int[] attemptsByGroup = new int[3];

        void resolve(java.time.LocalDate day, Instant deadline, JSONArray rows) throws InterruptedException, JSONException {
            java.util.Collections.shuffle(queue, new java.util.Random(day.toEpochDay()));
            var groups = java.util.List.of(new java.util.ArrayList<Candidate>(),
                    new java.util.ArrayList<Candidate>(), new java.util.ArrayList<Candidate>());
            for (var candidate : queue) groups.get(group(candidate.priority())).add(candidate);
            // One document per group per round, one per issuer before second documents.
            // Empty groups do not waste slots. Rotate first group with the session.
            int first = Math.floorMod(day.toEpochDay(), 3);
            var checked = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Candidate, Boolean>());
            int depth = 0;
            boolean progress = true;
            while (progress && !stopped && attempted < 24) {
                progress = false;
                int max = groups.stream().mapToInt(java.util.List::size).max().orElse(0);
                for (int index = 0; index < max; index++) {
                    for (int offset = 0; offset < 3; offset++) {
                        int group = (first + offset) % 3;
                        if (stopped || attempted >= 24 || Duration.between(Instant.now(), deadline).toSeconds() < 5) break;
                        if (index >= groups.get(group).size()) continue;
                        var candidate = groups.get(group).get(index);
                        if (depth >= candidate.documents().size()) continue;
                        int before = attempted;
                        check(candidate.documents().get(depth), candidate.row());
                        attemptsByGroup[group] += attempted - before;
                        if (attempted > before) { checked.add(candidate); progress = true; }
                    }
                    if (stopped || attempted >= 24 || Duration.between(Instant.now(), deadline).toSeconds() < 5) break;
                }
                depth++;
            }
            for (var candidate : queue) {
                if (checked.contains(candidate) && candidate.row().optBoolean("market_only")
                        && candidate.row().has("verified_activities")) rows.put(candidate.row());
            }
        }

        void check(UsDisclosureEvidence.Original original, JSONObject row) throws InterruptedException, JSONException {
            if (stopped || attempted >= 24 || contact.isBlank()) return;
            attempted++;
            String symbol = row.getString("symbol");
            String outcome = "contents_did_not_confirm_activity";
            try {
                var text = read(original.url(), contact, Duration.ofSeconds(4));
                var verified = original.url().endsWith(".xml")
                        ? UsDisclosureEvidence.confirmedInsiderPurchase(original,text)
                        : UsDisclosureEvidence.confirmedActivity(original,text);
                if (verified != null) {
                    UsDisclosureEvidence.recordActivity(row, verified);
                    confirmed++;
                    outcome = "confirmed_" + verified.optString("kind");
                }
            } catch (HttpFailure denied) {
                outcome = "http_" + denied.status;
                stopped = denied.status == 403 || denied.status == 429 || denied.status == 503;
            } catch (IOException unavailable) {
                outcome = "transport_unavailable";
                stopped = true;
            } finally {
                var existing = outcomes.optJSONArray(symbol);
                if (existing == null) {
                    existing = new JSONArray();
                    outcomes.put(symbol, existing);
                }
                existing.put(outcome);
                Thread.sleep(350);
            }
        }
    }

    private static JSONObject readFsds(Path directory, JSONObject report) throws JSONException {
        var source = directory.resolve("sec-fsds-balance.json");
        try {
            if (Files.isRegularFile(source) && Files.size(source) <= 12_000_000) {
                var result = new JSONObject(Files.readString(source));
                report.put("fsds_indexed_issuers", result.length());
                return result;
            }
        } catch (IOException | JSONException unavailable) {
            report.put("fsds_status", "unreadable");
            return new JSONObject();
        }
        report.put("fsds_status", "unavailable");
        return new JSONObject();
    }

    private static JSONObject supplementBalance(JSONObject primary, JSONObject supplement) throws JSONException {
        var original = primary.getJSONObject("facts").optJSONObject("us-gaap");
        if (original == null) return null;
        var accessions = new java.util.HashSet<String>();
        for (String tag : original.keySet()) {
            var units = original.getJSONObject(tag).getJSONObject("units");
            for (String unit : units.keySet()) {
                var values = units.getJSONArray(unit);
                for (int index = 0; index < values.length(); index++)
                    accessions.add(values.getJSONObject(index).optString("accn"));
            }
        }
        JSONObject merged = null;
        for (String tag : supplement.keySet()) {
            var units = supplement.getJSONObject(tag);
            for (String unit : units.keySet()) {
                var rows = units.getJSONArray(unit);
                var known = new java.util.HashSet<String>();
                var concept = original.optJSONObject(tag);
                var primaryRows = concept == null ? null : concept.getJSONObject("units").optJSONArray(unit);
                if (primaryRows != null) for (int index = 0; index < primaryRows.length(); index++)
                    known.add(filingPeriodKey(primaryRows.getJSONObject(index)));
                for (int index = 0; index < rows.length(); index++) {
                    var row = rows.getJSONObject(index);
                    if (!accessions.contains(row.getString("accn")) || !known.add(filingPeriodKey(row))) continue;
                    if (merged == null) merged = new JSONObject(primary.toString());
                    var namespace = merged.getJSONObject("facts").getJSONObject("us-gaap");
                    if (!namespace.has(tag)) namespace.put(tag, new JSONObject().put("units", new JSONObject()));
                    var target = namespace.getJSONObject(tag).getJSONObject("units");
                    if (!target.has(unit)) target.put(unit, new JSONArray());
                    target.getJSONArray(unit).put(new JSONObject(row.toString())
                            .put("val", new java.math.BigDecimal(row.getString("val"))));
                }
            }
        }
        return merged;
    }

    private static String filingPeriodKey(JSONObject row) {
        return row.optString("accn") + "/" + row.optString("end");
    }

    private static java.util.zip.ZipFile companyFactsArchive(JSONObject report) {
        String path = System.getenv().getOrDefault("SEC_COMPANYFACTS_ZIP", "");
        if (!path.isEmpty()) {
            try {
                var archive = new java.util.zip.ZipFile(path);
                report.put("financial_source", "sec_nightly_companyfacts_zip");
                return archive;
            } catch (IOException invalid) {
                report.put("financial_archive", "unavailable");
            }
        }
        report.put("financial_source", "sec_companyfacts_per_issuer");
        return null;
    }

    private static final class InvalidCompanyFacts extends JSONException {
        final String reason;

        InvalidCompanyFacts(String reason) {
            super(reason);
            this.reason = reason;
        }
    }

    private static String jsonRejection(JSONException error) {
        String message = error.getMessage();
        if (message != null && message.startsWith("Duplicate key")) return "sec_json_duplicate_key";
        return "sec_json_malformed";
    }

    private static JSONObject archiveFacts(java.util.zip.ZipFile archive, int cik) throws IOException {
        var entry = archive.getEntry(String.format(Locale.ROOT, "CIK%010d.json", cik));
        if (entry == null) return null;
        final int maxBytes = 16_000_000;
        if (entry.getSize() > maxBytes) throw new InvalidCompanyFacts("sec_archive_entry_size_limit");
        try (var stream = archive.getInputStream(entry)) {
            var bytes = stream.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) throw new InvalidCompanyFacts("sec_archive_entry_size_limit");
            var facts = new JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            if (!UsFinancialFacts.matchesIssuer(facts, cik)) throw new InvalidCompanyFacts("sec_archive_cik_mismatch");
            return facts;
        }
    }

    private static JSONArray alpacaCloses(java.time.LocalDate day, TreeSet<String> scope, JSONObject report,
            java.util.Map<String, java.time.LocalDate> splits, JSONObject history)
            throws IOException, InterruptedException {
        var scratch = Files.createTempDirectory("us-alpaca-");
        var scopeFile = scratch.resolve("scope.json");
        var closeFile = scratch.resolve("close.json");
        var summaryFile = scratch.resolve("summary.json");
        try {
            Files.writeString(scopeFile, new JSONObject().put("trade_date", day.toString())
                    .put("symbols", new JSONArray(scope)).toString());
            var process = new ProcessBuilder("python", "android-private/tools/us_alpaca_close_probe.py",
                    "--scope", scopeFile.toString(), "--close-output", closeFile.toString())
                    .redirectOutput(summaryFile.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(100, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor();
                report.put("alpaca", new JSONObject().put("status", "transport_deadline"));
                return null;
            }
            if (process.exitValue() != 0 || Files.size(summaryFile) > 16_384) {
                report.put("alpaca", new JSONObject().put("status", "probe_incomplete"));
                return null;
            }
            var summary = new JSONObject(Files.readString(summaryFile));
            report.put("alpaca", summary);
            if (!"sample_verified".equals(summary.optString("status")) || !Files.isRegularFile(closeFile))
                return null;
            if (Files.size(closeFile) > 1_000_000) throw new JSONException("Oversized Alpaca input");
            var input = new JSONObject(Files.readString(closeFile));
            var rows = input.getJSONArray("closes");
            var daily = summary.getJSONObject("daily");
            if (!day.toString().equals(input.getString("trade_date"))
                    || daily.getInt("scope") != scope.size() || daily.getInt("closes") != rows.length()
                    || !scope.containsAll(UsDeviceFinancials.prices(rows).keySet())) {
                throw new JSONException("Unverified Alpaca listing scope");
            }
            var historyInput = input.optJSONObject("history");
            if (historyInput != null) {
                for (String field : historyInput.keySet()) history.put(field, historyInput.get(field));
            }
            var datedSplits = input.optJSONObject("splits");
            if (datedSplits != null && summary.getJSONObject("splits").getInt("scoped_symbols") == datedSplits.length()) {
                for (String symbol : datedSplits.keySet()) {
                    var effective = java.time.LocalDate.parse(datedSplits.getString(symbol));
                    if (!scope.contains(symbol) || effective.isAfter(day)) {
                        throw new JSONException("Unverified Alpaca corporate action");
                    }
                    splits.put(symbol, effective);
                }
            }
            report.put("quote_symbols_queried", daily.getInt("queried"))
                    .put("quote_pass_timed_out", !"complete_request_pass".equals(daily.optString("status")));
            return rows;
        } finally {
            Files.deleteIfExists(closeFile);
            Files.deleteIfExists(scopeFile);
            Files.deleteIfExists(summaryFile);
            Files.deleteIfExists(scratch);
        }
    }

    private static JSONObject probeNasdaqClose(java.time.LocalDate day) {
        var result = new JSONObject().put("symbol", "AAPL").put("trade_date", day.toString());
        var previous = UsDailyCloses.onOrBeforeTradingDay(day.minusDays(1));
        try {
            var pair = UsNasdaqOfficialClose.read(
                    new JSONObject(read(UsNasdaqOfficialClose.url("AAPL"), "", Duration.ofSeconds(8))),
                    "AAPL", previous, day);
            return result.put("status", pair == null ? "requested_dates_unavailable" : "dated_sample_verified");
        } catch (HttpFailure denied) {
            return result.put("status", "http_failure").put("http_status", denied.status);
        } catch (IOException | org.json.JSONException unverified) {
            return result.put("status", "unverified").put("error", unverified.getClass().getSimpleName());
        }
    }

    private static String read(String url, String contact) throws IOException {
        return read(url, contact, Duration.ofSeconds(25));
    }

    private static String read(String url, String contact, Duration requestTimeout) throws IOException {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(requestTimeout)
                .header("User-Agent", contact.isEmpty() ? "ValueHunter-public-market-audit/1.0" : contact).build();
        try {
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            // SEC facts are uniform requests. Record the first response and every failure without
            // publishing the contact or a ticker-by-ticker issuer list.
            String host = request.uri().getHost();
            if (SEEN_HOSTS.add(host) || response.statusCode() != 200) {
                SOURCES.put(new JSONObject().put("host", host).put("http", response.statusCode())
                        .put("at", Instant.now().toString()));
            }
            if (response.statusCode() != 200) throw new HttpFailure(response.statusCode());
            return response.body();
        } catch (java.net.http.HttpTimeoutException timeout) {
            var failure = new java.net.SocketTimeoutException(timeout.getMessage());
            failure.initCause(timeout);
            throw failure;
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new IOException(cancelled);
        }
    }

    private static final class HttpFailure extends IOException {
        final int status;

        HttpFailure(int status) {
            this.status = status;
        }
    }
}
