package jp.valuehunter.privatewatch;

import android.os.Build;
import android.content.Context;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.FileInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import javax.net.ssl.HttpsURLConnection;

import org.json.JSONException;
import org.json.JSONObject;

import jp.valuehunter.privatewatch.ValueCandidateScreen.Level;

final class JpxDailyCheck {
    private static final String REPORT_ROOT =
            "https://www.jpx.co.jp/automation/markets/statistics-equities/daily/files/";
    private static final int MAX_PDF_BYTES = 32_000_000;
    static final List<String> WATCH_CODES = JpxReferenceFinancials.watchCodes();
    private static volatile Comparison cachedComparison;

    private static final BigDecimal BUDGET = BigDecimal.valueOf(JapanScreen.BUDGET);
    private static final BigDecimal LOT_PRICE_LIMIT = BUDGET.movePointLeft(2);

    record Report(LocalDate date, String source, Map<String, JpxCloseTable.Sessions> quotes,
                  Set<String> ambiguous, String edition, JpxStockUniverse universe) {
        Report(LocalDate date, String source, Map<String, JpxCloseTable.Sessions> quotes, Set<String> ambiguous) {
            this(date, source, quotes, ambiguous, "");
        }

        Report(LocalDate date, String source, Map<String, JpxCloseTable.Sessions> quotes,
               Set<String> ambiguous, String edition) {
            this(date, source, quotes, ambiguous, edition, null);
        }

        BigDecimal close(String code) {
            var sessions = quotes.get(code);
            if (ambiguous.contains(code) || sessions == null || sessions.close() == null
                    || sessions.close().signum() <= 0) return null;
            return sessions.close();
        }
    }

    record Comparison(Report latest, Report previous, boolean comparisonFailed) {
        Comparison(Report latest, Report previous) {
            this(latest, previous, false);
        }

        String processedKey(String rightsRevision) {
            if (previous == null) return "";
            return editionKey(latest.date(), latest.edition(), previous.date(), previous.edition(), rightsRevision);
        }
        String html(JpxShareRights rights) {
            return html(rights, JpxHistoryReference.empty());
        }

        String html(JpxShareRights rights, JpxHistoryReference history) {
            return html(rights, history, JpxAutomaticFinance.Batch.empty());
        }

        String html(JpxShareRights rights, JpxHistoryReference history, JpxAutomaticFinance.Batch finance) {
            var message = new StringBuilder("立会日 ").append(latest.date());
            if (previous == null) {
                message.append("<br>比較用の日報を取得できなかった");
            } else {
                message.append("<br>比較日 ").append(previous.date()).append("（分割等の調整前の終値）");
            }
            var screening = screen(rights, finance);
            appendCoverage(message, screening.assessed(), "<br>", finance);
            var automaticCandidates = screening.candidates().stream()
                    .filter(candidate -> !WATCH_CODES.contains(candidate.code())
                            && finance.entries().containsKey(candidate.code())).collect(Collectors.toUnmodifiableList());
            if (!automaticCandidates.isEmpty()) message.append("<br><br>自動取得の割安候補");
            for (var candidate : automaticCandidates.subList(0, Math.min(50, automaticCandidates.size()))) {
                var annual = finance.entries().get(candidate.code()).annualFor(latest.date());
                var close = annual.onShareBasis(latest.date(), latest.close(candidate.code()), true);
                message.append("<br>").append(candidate.summary())
                        .append(" · 参考PER ").append(close.divide(annual.onShareBasis(latest.date(), annual.eps(), false), 2, RoundingMode.HALF_UP))
                        .append(" · 参考PBR ").append(close.divide(annual.onShareBasis(latest.date(), annual.bps(), false), 2, RoundingMode.HALF_UP))
                        .append(" · <a href='").append(annual.source()).append("'>通期決算 ")
                        .append(annual.end()).append("</a>");
            }
            if (automaticCandidates.size() > 50) {
                message.append("<br>ほか ").append(automaticCandidates.size() - 50).append("銘柄");
            }
            var ordered = new ArrayList<>(WATCH_CODES);
            ordered.sort(Comparator.comparingInt((String code) -> budgetQuantity(latest.close(code))).reversed());
            for (String code : ordered) {
                var close = latest.close(code);
                var sessions = latest.quotes().get(code);
                message.append("<br><br>").append(code).append("  ");
                if (latest.ambiguous().contains(code)) {
                    message.append("終値を一意に読み取れなかった");
                } else if (sessions == null) {
                    message.append("銘柄行が見つからなかった");
                } else if (close == null) {
                    message.append("終値なし");
                } else {
                    message.append(close.toPlainString()).append(" 円")
                            .append(sessions.afternoon() == null ? "（前場）" : "（後場）");
                    appendBudget(message, close);
                    history.appendHtml(message, code, latest.date(), close, rights);
                    if (previous != null) appendChange(message, code, close, rights);
                    // Missing monthly evidence is not evidence that no split occurred.
                    // Keep the displayed valuation on hold, not only its day-to-day transition.
                    String valuationHold = rights.holdReason(
                            code, JpxReferenceFinancials.periodEnd(code), latest.date());
                    if (valuationHold.isEmpty()) {
                        JpxReferenceFinancials.appendHtml(message, code, latest.date(), close);
                    } else {
                        message.append("<br>参考PER・PBRは保留（")
                                .append(valuationHold)
                                .append("）");
                        JpxReferenceFinancials.appendShareData(message, code, latest.date());
                    }
                    if (previous != null) appendReferenceTransition(message, code, rights);
                }
            }
            appendSource(message.append("<br>"), latest);
            if (previous != null) appendSource(message, previous);
            return message.toString();
        }

        void appendCoverage(StringBuilder message, int assessed, String newline) {
            appendCoverage(message, assessed, newline, JpxAutomaticFinance.Batch.empty());
        }

        void appendCoverage(StringBuilder message, int assessed, String newline, JpxAutomaticFinance.Batch finance) {
            var universe = latest.universe();
            if (universe == null) return;
            int closes = 0;
            int lots = 0;
            int single = 0;
            for (String code : latest.quotes().keySet()) {
                var close = latest.close(code);
                if (close == null) continue;
                closes++;
                int quantity = budgetQuantity(close);
                if (quantity == 100) lots++;
                if (quantity == 1) single++;
            }
            message.append(newline).append("終値取得 ").append(closes).append(" / ")
                    .append(universe.codes().size()).append("銘柄")
                    .append("（銘柄一覧 ").append(universe.asOf()).append("）")
                    .append(newline).append("購入額10万円以内 · 100株枠 ").append(lots)
                    .append("銘柄 · 1株枠 ").append(single).append("銘柄")
                    .append(newline).append("財務照合済み ").append(assessed)
                    .append(" / 登録 ").append(screenCodes(finance).size()).append("銘柄");
            String financeStatus = finance.status();
            if (!financeStatus.isEmpty()) message.append(newline).append(financeStatus.replace("\n", newline));
        }

        private Set<String> screenCodes(JpxAutomaticFinance.Batch finance) {
            var codes = new LinkedHashSet<>(WATCH_CODES);
            for (var entry : finance.entries().entrySet()) {
                if (entry.getValue().annual() != null || entry.getValue().previousAnnual() != null) {
                    codes.add(entry.getKey());
                }
            }
            return codes;
        }

        private static void appendBudget(StringBuilder message, BigDecimal close) {
            message.append("<br>100株 ").append(close.movePointRight(2).stripTrailingZeros().toPlainString())
                    .append("円 / 1株 ").append(close.toPlainString()).append("円（終値換算・手数料別）");
            int quantity = budgetQuantity(close);
            if (quantity == 100) {
                message.append("<br>予算10万円以内 · 100株");
            } else if (quantity == 1) {
                message.append("<br>予算10万円以内 · 単元未満株の取扱いは証券会社による");
            } else {
                message.append("<br>予算10万円超 · 1株でも対象外");
            }
        }

        private void appendChange(StringBuilder message, String code, BigDecimal close, JpxShareRights rights) {
            BigDecimal previousClose = previous.close(code);
            if (previousClose == null) {
                message.append("<br>比較日の終値を確認できなかった");
                return;
            }
            message.append("<br>比較日の終値 ").append(previousClose.toPlainString()).append("円");
            if (rights.firstChange(code, previous.date(), latest.date()) != null) {
                message.append(" · 値動きの比較は保留（期間内に権利落日）");
                return;
            }
            var change = close.subtract(previousClose);
            var percent = change.movePointRight(2).divide(previousClose, 2, RoundingMode.HALF_UP);
            message.append(" / ")
                    .append(change.signum() > 0 ? "+" : "").append(change.stripTrailingZeros().toPlainString())
                    .append("円（").append(percent.signum() > 0 ? "+" : "")
                    .append(percent.toPlainString()).append("%）");
        }

        Screening screen(JpxShareRights rights) {
            return screen(rights, JpxAutomaticFinance.Batch.empty());
        }

        Screening screen(JpxShareRights rights, JpxAutomaticFinance.Batch finance) {
            var candidates = new ArrayList<Candidate>();
            var entered = new ArrayList<Candidate>();
            var held = new ArrayList<Held>();
            var assessed = new HashSet<String>();
            for (String code : screenCodes(finance)) {
                var automatic = finance.entries().get(code);
                var change = automatic != null && (automatic.annual() != null || automatic.previousAnnual() != null)
                        ? automaticChange(code, rights, finance, automatic) : referenceChange(code, rights);
                if (change.now().level() != Level.HELD) assessed.add(code);
                if (change.now().qualifies()) candidates.add(change.now());
                if (!change.hold().isEmpty()) held.add(new Held(code, change.hold()));
                if (change.entered()) entered.add(change.now());
            }
            candidates.sort(CANDIDATE_ORDER);
            entered.sort(CANDIDATE_ORDER);
            return new Screening(List.copyOf(candidates), List.copyOf(entered), List.copyOf(held), Set.copyOf(assessed));
        }

        JSONObject meterRows(Screening screen, JpxAutomaticFinance.Batch finance, JpxShareRights rights)
                throws JSONException {
            return meterRows(screen, finance, rights, JpxHistoryReference.empty());
        }

        JSONObject meterRows(Screening screen, JpxAutomaticFinance.Batch finance, JpxShareRights rights,
                             JpxHistoryReference history) throws JSONException {
            var rows = meterRowsBeforeMarketActivity(screen, finance, rights, history);
            if (history.operatingPeersEnabled()) applyMarketActivity(latest, screen, finance, rights, rows, history, true);
            return rows;
        }

        JSONObject meterRowsBeforeMarketActivity(Screening screen, JpxAutomaticFinance.Batch finance,
                                                JpxShareRights rights, JpxHistoryReference history) throws JSONException {
            return withPartialRows(latest, screen.assessedCodes(), finance, rights,
                    meterRows(latest, screen.assessedCodes(), finance, rights), history);
        }

        JSONObject previousMeterRows(Screening screen, JpxAutomaticFinance.Batch finance, JpxShareRights rights)
                throws JSONException {
            return previousMeterRows(screen, finance, rights, JpxHistoryReference.empty());
        }

        JSONObject previousMeterRows(Screening screen, JpxAutomaticFinance.Batch finance, JpxShareRights rights,
                                     JpxHistoryReference history) throws JSONException {
            var comparable = new HashSet<>(screen.assessedCodes());
            for (var held : screen.holds()) comparable.remove(held.code());
            return withPartialRows(previous,comparable,finance,rights,
                    meterRows(previous, comparable, finance, rights), history);
        }

        JSONObject marketActivityAudit(Screening screen, JpxAutomaticFinance.Batch finance, JpxShareRights rights,
                                       JSONObject baseline, JpxHistoryReference history) throws JSONException {
            return applyMarketActivity(latest, screen, finance, rights, baseline, history, false);
        }

        private static JSONObject applyMarketActivity(Report report, Screening screen, JpxAutomaticFinance.Batch finance,
                JpxShareRights rights, JSONObject rows, JpxHistoryReference history, boolean apply) throws JSONException {
            var day = report.date();
            var paths = history.marketPaths(day, report.quotes().keySet());
            var sectors = new java.util.HashMap<String, String>();
            for (String code : paths.keySet()) sectors.put(code, history.sector(code, day));
            var exploration = new HashSet<String>();
            int relativeExploration = 0, added = 0, nonMatch = 0, verifiedActivities = 0;
            var details = new JSONObject();
            var fusion = new ParallelValuation.Audit(!apply);
            int fused = 0;
            int totalsEligible = 0, totalsAdditional = 0, totalsTierUpgrade = 0;
            var totalsDetails = new JSONObject();
            var headlineKinds = new java.util.TreeMap<String, Integer>();
            for (String code : report.quotes().keySet()) {
                var path = paths.get(code);
                if (rows.has(code) || screen.assessedCodes().contains(code)) continue;
                var close = report.close(code);
                if (close == null) continue;
                var entry = finance.entries().get(code);
                var events = entry == null ? java.util.List.<JpxDisclosureEvidence.Event>of() : entry.events();
                var activity = JpxDisclosureEvidence.activity(events, day);
                var annual = entry == null ? null : entry.annualFor(day);
                boolean adverse = JpxDisclosureEvidence.adverse(events, day)
                        || annual != null && annual.bps() != null && annual.bps().signum() <= 0;
                var kinds = new HashSet<String>();
                for (var event : events) {
                    if (event.day().isBefore(day) && !event.day().isBefore(day.minusDays(30))) kinds.add(event.kind());
                }
                for (String kind : kinds) headlineKinds.merge(kind, 1, Integer::sum);
                if (events.stream().anyMatch(event -> event.originalVerified() && event.day().isBefore(day)
                        && !event.day().isBefore(day.minusDays(60)))) verifiedActivities++;
                var peers = MarketActivityAssessment.comparables(paths, sectors, code, sectors.get(code));
                boolean basis = path != null && history.marketBasisVerified(code, day, close, rights, finance.updates());
                var result = MarketActivityAssessment.assess(path, peers,
                        basis ? activity : MarketActivityAssessment.Activity.EMPTY, adverse);
                if (result.status() != MarketActivityAssessment.Status.NON_MATCH) {
                    var inputs = new java.util.ArrayList<ParallelValuation.Evidence>();
                    if (basis) ParallelValuation.market(inputs, path, peers);
                    ParallelValuation.activity(inputs, activity);
                    if (annual != null && annual.bps() != null
                            && entry.evidenceFailure(code, day, finance.updates()).isEmpty()
                            && rights.confirmsAdjustments(annual.adjustments())
                            && rights.firstUnadjustedChange(code, annual.end(), day, annual.adjustments()) == null) {
                        ParallelValuation.book(inputs, close, bookPerTradingShare(annual, day), 89);
                    }
                    if (!apply && basis && annual != null && entry != null
                            && JpxAutomaticFinance.SHARE_BASIS_HOLD.equals(entry.hold())
                            && annual.end().isBefore(day)
                            && !annual.end().isBefore(day.minusMonths(13))
                            && operatingShareCountVerified(code, entry.checkedThrough(), day, finance.updates())
                            && freshIssuerTotals(code, entry.checkedThrough(), day, finance.updates())) {
                        var health = issuerTotalsEvidence(annual.operating());
                        if (health != null) {
                            totalsEligible++;
                            var baseline = ParallelValuation.evaluate(inputs, adverse, ParallelValuation.Model.HYBRID);
                            var trialInputs = new java.util.ArrayList<>(inputs);
                            trialInputs.add(health);
                            var trial = ParallelValuation.evaluate(trialInputs, adverse, ParallelValuation.Model.HYBRID);
                            int before = baseline.score() == null ? -1 : baseline.score().level(ValueAlertMeter.DEFAULT);
                            int after = trial.score() == null ? -1 : trial.score().level(ValueAlertMeter.DEFAULT);
                            // Count only genuinely new positive candidates, excluding existing relative matches.
                            boolean additional = after > 0 && before < 0
                                    && result.status() != MarketActivityAssessment.Status.RELATIVE_VALUE;
                            boolean upgrade = before > 0 && after > before;
                            if (additional) totalsAdditional++;
                            if (upgrade) totalsTierUpgrade++;
                            totalsDetails.put(code, new JSONObject().put("baseline_tier", before)
                                    .put("trial_tier", after).put("additional_positive", additional)
                                    .put("tier_upgrade", upgrade).put("confidence", trial.confidence())
                                    .put("quantity", budgetQuantity(close))
                                    .put("company", companyName(code, day, annual, finance)));
                        }
                    }
                    if (!apply) fusion.record(code, inputs, adverse);
                    var combined = ParallelValuation.evaluate(inputs, adverse, ParallelValuation.Model.HYBRID);
                    var relativeScore = new ValueAlertMeter.Score(result.points(), 1, 2);
                    if (combined.score() != null && (result.status() != MarketActivityAssessment.Status.RELATIVE_VALUE
                            || ParallelValuation.improvesPositiveTier(relativeScore, combined.score()))) {
                        fused++;
                        if (apply) rows.put(code, ValueAlertPreview.encode(combined.score(), budgetQuantity(close)));
                        if (!apply) details.put(code, new JSONObject().put("status", "PARALLEL_ASSESSED")
                                .put("confidence", combined.confidence()).put("sources", combined.sources())
                                .put("tier", combined.score().level(ValueAlertMeter.DEFAULT)));
                        continue;
                    }
                }
                if (!apply) details.put(code, new JSONObject().put("status", result.status().name())
                        .put("reason", MarketActivityAssessment.barrier(result, activity, peers.size(), adverse, basis))
                        .put("activity_strength", activity.strength()).put("activity_families", activity.families())
                        .put("peer_count", peers.size()).put("confidence", result.confidence()));
                if (result.status() == MarketActivityAssessment.Status.EXPLORATION) {
                    exploration.add(code);
                    if (result.points() >= 70) relativeExploration++;
                } else if (result.status() == MarketActivityAssessment.Status.RELATIVE_VALUE
                        || result.status() == MarketActivityAssessment.Status.NON_MATCH) {
                    added++;
                    boolean value = result.status() == MarketActivityAssessment.Status.RELATIVE_VALUE;
                    if (!value) nonMatch++;
                    if (apply) rows.put(code, ValueAlertPreview.encode(
                            new ValueAlertMeter.Score(result.points(), value ? 1 : 0, 2), budgetQuantity(close)));
                }
            }
            if (apply) return null;
            return new JSONObject().put("paths", paths.size()).put("exploration_candidates", exploration.size())
                    .put("relative_exploration_candidates", relativeExploration)
                    .put("sample", new org.json.JSONArray(MarketActivityAssessment.explore(exploration, day.toEpochDay())))
                    .put("parallel_added", fused).put("parallel_models", fusion.report(day.toEpochDay()))
                    .put("issuer_totals_shadow", new JSONObject().put("eligible", totalsEligible)
                            .put("additional_positive", totalsAdditional).put("tier_upgrade", totalsTierUpgrade)
                            .put("by_symbol", totalsDetails))
                    .put("by_symbol", details).put("headline_categories", new JSONObject(headlineKinds)).put("verified_activity", verifiedActivities).put("added", added).put("non_match", nonMatch);
        }

        private JSONObject withPartialRows(Report report, Set<String> strict, JpxAutomaticFinance.Batch finance,
                                           JpxShareRights rights, JSONObject rows, JpxHistoryReference history) throws JSONException {
            if (report==null) return rows;
            var day=report.date();
            for (var item:finance.entries().entrySet()) {
                var code=item.getKey();
                if(strict.contains(code) || rows.has(code)) continue;
                var entry=item.getValue();
                var annual=entry.annualFor(day);
                var close=report.close(code);
                if (annual != null && close != null && JpxAutomaticFinance.SHARE_BASIS_HOLD.equals(entry.hold())) {
                    var score = unresolvedShareBasisScore(code, entry, annual, day, close, finance, rights, history);
                    if (score != null) rows.put(code, ValueAlertPreview.encode(
                            JpxDisclosureEvidence.adjust(score, entry.events(), day), budgetQuantity(close), companyName(code, day, annual, finance)));
                    continue;
                }
                if(entry.annual()==null || annual==null || close==null
                    || !entry.evidenceFailure(code,day,finance.updates()).isEmpty()
                    || !rights.confirmsAdjustments(annual.adjustments())
                    || rights.firstUnadjustedChange(code,annual.end(),day,annual.adjustments())!=null) continue;
                var score = partialEarningsScore(code, entry, annual, day, rights, close);
                if (score == null && (annual.bps() == null || annual.bps().signum() <= 0
                        || annual.eps().signum() <= 0)
                        && operatingShareCountVerified(code, entry.checkedThrough(), day, finance.updates())) {
                    score = JpxOperatingValuation.assess(annual, day, close);
                }
                if (score == null && annual.operating() == null && annual.eps().signum() <= 0
                        && operatingShareCountVerified(code, entry.checkedThrough(), day, finance.updates())) {
                    score = recoverableBookScore(code, entry, annual, day, rights, close);
                }
                if (score == null && annual.bps() == null && annual.operating() == null) {
                    var eps = annual.onShareBasis(day, annual.eps(), false)
                            .divide(annual.onShareBasis(day, BigDecimal.ONE, true), java.math.MathContext.DECIMAL64);
                    score = history.corroborateEarnings(code, day, close, eps, rights);
                    var peer = peerEarningsScore(code, annual, report, finance, rights, history, close, eps);
                    if (peer != null && score == null) score = peer;
                    else if (peer != null) score = new ValueAlertMeter.Score(78, 2, 3, "実績利益に対する株価の割引を過去の価格推移と同業比較で確認");
                }
                if (history.operatingPeersEnabled() && (score == null || score.ceiling() == 0)
                        && operatingShareCountVerified(code, entry.checkedThrough(), day, finance.updates())) {
                    var operatingPeer = peerOperatingScore(code, annual, report, finance, rights, history, close);
                    if (score == null || (operatingPeer != null && operatingPeer.ceiling() > 0)) score = operatingPeer;
                }
                if (score != null) {
                    score = JpxDisclosureEvidence.adjust(score, entry.events(), day);
                    rows.put(code, ValueAlertPreview.encode(score, budgetQuantity(close), companyName(code, day, annual, finance)));
                }
            }
            return rows;
        }

        private static ValueAlertMeter.Score unresolvedShareBasisScore(String code, JpxAutomaticFinance.Entry entry,
                JpxAnnualSummary.Annual annual, LocalDate day, BigDecimal close, JpxAutomaticFinance.Batch finance,
                JpxShareRights rights, JpxHistoryReference history) {
            if (annual.end().isBefore(day.minusMonths(13)) || annual.bps() != null && annual.bps().signum() <= 0
                    || !history.supportsIndependentRecovery(code, day, close, rights, finance.updates())
                    || !operatingShareCountVerified(code, entry.checkedThrough(), day, finance.updates())) return null;
            for (var next = entry.checkedThrough().plusDays(1); !next.isAfter(day); next = next.plusDays(1)) {
                var update = finance.updates().get(next);
                if (update == null || update.rights().contains(code) || update.annual().contains(code)) return null;
            }
            var facts = annual.operating();
            if (facts == null || facts.cashFlow() == null || facts.priorCashFlow() == null
                    || facts.priorCashFlow().signum() <= 0 || facts.cashFlow().compareTo(facts.priorCashFlow()) < 0
                    || facts.priorProfit() == null || facts.operatingProfit() == null || facts.priorProfit().signum() <= 0
                    || facts.operatingProfit().compareTo(facts.priorProfit()) < 0
                    || facts.cashFlow().compareTo(facts.revenue().multiply(new BigDecimal("0.15"))) < 0
                    || facts.netAssets().compareTo(facts.assets().multiply(new BigDecimal("0.60"))) < 0) return null;
            // Margins and operating trends use issuer totals. The history independently
            // verifies its own share basis, and no financial multiple uses a share count.
            return new ValueAlertMeter.Score(65, 1, 4, "営業CF・営業利益が前年以上、営業CFは売上の15%以上、純資産は総資産の60%以上。株式基準を照合できた株価推移を使用");
        }

        // Diagnostic-only corroboration: issuer totals are not a price anchor.
        static ParallelValuation.Evidence issuerTotalsEvidence(JpxAnnualSummary.OperatingFacts facts) {
            if (facts == null || facts.revenue() == null || facts.assets() == null
                    || facts.netAssets() == null || facts.cashFlow() == null
                    || facts.operatingProfit() == null || facts.priorProfit() == null
                    || facts.priorCashFlow() == null || facts.revenue().signum() <= 0
                    || facts.assets().signum() <= 0 || facts.priorProfit().signum() <= 0
                    || facts.priorCashFlow().signum() <= 0
                    || facts.operatingProfit().compareTo(facts.priorProfit()) < 0
                    || facts.cashFlow().compareTo(facts.priorCashFlow()) < 0
                    || facts.netAssets().compareTo(facts.assets()) > 0
                    || facts.netAssets().compareTo(facts.assets().multiply(new BigDecimal("0.40"))) < 0
                    || facts.cashFlow().compareTo(facts.revenue().multiply(new BigDecimal("0.10"))) < 0)
                return null;
            return new ParallelValuation.Evidence(ParallelValuation.Origin.FINANCIAL_STATEMENTS, 70, 75, false);
        }

        private static boolean freshIssuerTotals(String code, LocalDate through, LocalDate day,
                Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
            if (through.isAfter(day)) return false;
            for (var next = through.plusDays(1); !next.isAfter(day); next = next.plusDays(1)) {
                var update = updates.get(next);
                if (update == null || update.rights().contains(code) || update.annual().contains(code))
                    return false;
            }
            return true;
        }

        private record OperatingMultiples(BigDecimal priceToSales, BigDecimal cashYield) {}

        private static OperatingMultiples operatingMultiples(JpxAnnualSummary.Annual annual, LocalDate day,
                                                             BigDecimal close) {
            var facts = annual.operating();
            if (facts == null || facts.cashFlow() == null || close.signum() <= 0
                    || facts.revenue().signum() <= 0 || facts.issuedShares().signum() <= 0) return null;
            var cap = annual.onShareBasis(day, close, true).multiply(facts.issuedShares());
            var sales = annual.onShareBasis(day, facts.revenue(), false);
            var cash = annual.onShareBasis(day, facts.cashFlow(), false);
            var precision = java.math.MathContext.DECIMAL64;
            return new OperatingMultiples(cap.divide(sales, precision), cash.divide(cap, precision));
        }

        private static ValueAlertMeter.Score peerOperatingScore(String code, JpxAnnualSummary.Annual annual,
                Report report, JpxAutomaticFinance.Batch finance, JpxShareRights rights,
                JpxHistoryReference history, BigDecimal close) {
            var day = report.date();
            var sector = history.sector(code, day);
            var current = operatingMultiples(annual, day, close);
            if (sector == null || annual.reportingBasis().isEmpty() || current == null) return null;
            var sales = new java.util.ArrayList<BigDecimal>();
            var cash = new java.util.ArrayList<BigDecimal>();
            for (var item : finance.entries().entrySet()) {
                var peer = item.getKey();
                if (code.equals(peer) || !sector.equals(history.sector(peer, day))) continue;
                var entry = item.getValue();
                var facts = entry.annualFor(day);
                var price = report.close(peer);
                if (facts == null || price == null || !annual.reportingBasis().equals(facts.reportingBasis())
                        || Math.abs(java.time.temporal.ChronoUnit.DAYS.between(annual.end(), facts.end())) > 92
                        || !entry.evidenceFailure(peer, day, finance.updates()).isEmpty()
                        || !operatingShareCountVerified(peer, entry.checkedThrough(), day, finance.updates())
                        || !rights.confirmsAdjustments(facts.adjustments())
                        || rights.firstUnadjustedChange(peer, facts.end(), day, facts.adjustments()) != null) continue;
                var multiples = operatingMultiples(facts, day, price);
                if (multiples == null) continue;
                sales.add(multiples.priceToSales());
                cash.add(multiples.cashYield());
            }
            if (sales.size() < 8) return null;
            var facts = annual.operating();
            var salesMedian = peerMedian(sales);
            var cashMedian = peerMedian(cash);
            boolean cheap = current.priceToSales().compareTo(salesMedian.multiply(new BigDecimal("0.70"))) <= 0
                    && current.cashYield().compareTo(cashMedian) > 0
                    && current.cashYield().compareTo(new BigDecimal("0.10")) >= 0;
            boolean weak = (annual.bps() != null && annual.bps().signum() <= 0)
                    || facts.operatingProfit() != null && facts.operatingProfit().signum() < 0
                    || current.cashYield().signum() <= 0;
            boolean expensive = current.priceToSales().compareTo(salesMedian) >= 0
                    && current.cashYield().compareTo(cashMedian) <= 0;
            if (weak || expensive) return new ValueAlertMeter.Score(0, 0, 2);
            boolean sound = facts.operatingProfit() != null && facts.operatingProfit().signum() > 0
                    && facts.netAssets().compareTo(facts.assets().multiply(new BigDecimal("0.40"))) >= 0;
            if (!cheap || !sound) return null;
            boolean historyConfirmed = history.supportsRecovery(code, day, close, rights);
            return operatingPeerGrade(facts, current.cashYield(), historyConfirmed);
        }

        static ValueAlertMeter.Score operatingPeerGrade(JpxAnnualSummary.OperatingFacts facts,
                BigDecimal cashYield, boolean historyConfirmed) {
            String evidence = "同業比で低い売上倍率、営業CF利回り "
                    + cashYield.movePointRight(2).setScale(1, RoundingMode.HALF_UP).toPlainString()
                    + "%、黒字の営業利益";
            if (!historyConfirmed) return new ValueAlertMeter.Score(65, 1, 3, evidence);
            evidence += "、照合済みの株価回復履歴";
            boolean expandingProfit = facts.priorProfit() != null && facts.priorProfit().signum() > 0
                    && facts.operatingProfit().compareTo(facts.priorProfit()) > 0;
            boolean expandingCash = facts.priorCashFlow() != null && facts.priorCashFlow().signum() > 0
                    && facts.cashFlow().compareTo(facts.priorCashFlow()) >= 0;
            if (expandingProfit && expandingCash && cashYield.compareTo(new BigDecimal("0.25")) >= 0
                    && facts.netAssets().compareTo(facts.assets().multiply(new BigDecimal("0.60"))) >= 0) {
                return new ValueAlertMeter.Score(88, 3, 5, evidence + "、営業利益増加・営業CF維持");
            }
            return new ValueAlertMeter.Score(78, 2, 4, evidence);
        }

        private static BigDecimal peerMedian(java.util.ArrayList<BigDecimal> values) {
            values.sort(BigDecimal::compareTo);
            int mid = values.size() / 2;
            return values.size() % 2 == 0 ? values.get(mid).add(values.get(mid - 1)).divide(BigDecimal.valueOf(2))
                    : values.get(mid);
        }

        private static ValueAlertMeter.Score peerEarningsScore(String code, JpxAnnualSummary.Annual annual,
                Report report, JpxAutomaticFinance.Batch finance, JpxShareRights rights,
                JpxHistoryReference history, BigDecimal close, BigDecimal eps) {
            var day = report.date();
            var sector = history.sector(code, day);
            if (sector == null || annual.reportingBasis().isEmpty() || eps.signum() <= 0) return null;
            var multiple = close.divide(eps, java.math.MathContext.DECIMAL64);
            if (multiple.compareTo(BigDecimal.valueOf(12)) > 0) return null;
            var peers = new java.util.ArrayList<BigDecimal>();
            for (var item : finance.entries().entrySet()) {
                var peer = item.getKey();
                if (code.equals(peer) || !sector.equals(history.sector(peer, day))) continue;
                var entry = item.getValue();
                var facts = entry.annualFor(day);
                var price = report.close(peer);
                if (facts == null || price == null || price.signum() <= 0 || facts.eps().signum() <= 0
                        || facts.bps() == null || facts.bps().signum() <= 0
                        || !annual.reportingBasis().equals(facts.reportingBasis())
                        || Math.abs(java.time.temporal.ChronoUnit.DAYS.between(annual.end(), facts.end())) > 92
                        || !entry.evidenceFailure(peer, day, finance.updates()).isEmpty()
                        || !rights.confirmsAdjustments(facts.adjustments())
                        || rights.firstUnadjustedChange(peer, facts.end(), day, facts.adjustments()) != null) continue;
                peers.add(facts.onShareBasis(day, price, true).divide(
                        facts.onShareBasis(day, facts.eps(), false), java.math.MathContext.DECIMAL64));
            }
            if (peers.size() < 8) return null;
            peers.sort(BigDecimal::compareTo);
            int mid = peers.size() / 2;
            var median = peers.get(mid);
            if (peers.size() % 2 == 0) median = median.add(peers.get(mid - 1)).divide(BigDecimal.valueOf(2));
            return multiple.compareTo(median.multiply(new BigDecimal("0.70"))) <= 0
                    ? new ValueAlertMeter.Score(65, 1, 2) : null;
        }

        private ValueAlertMeter.Score partialEarningsScore(String code, JpxAutomaticFinance.Entry entry,
                JpxAnnualSummary.Annual annual, LocalDate day, JpxShareRights rights, BigDecimal close) {
            if (annual.bps() != null || annual.eps().signum() <= 0) return null;
            var eps = recentEps(code, entry, annual, day, rights);
            var prior = entry.previousAnnual();
            BigDecimal priorBook = null;
            if (eps.size() == 2 && !annual.reportingBasis().isEmpty()
                    && annual.reportingBasis().equals(prior.reportingBasis()) && prior.bps() != null) {
                priorBook = bookPerTradingShare(prior, day);
            }
            var score = FlexibleValueMeter.withVerifiedPriorBook(close, eps, priorBook);
            return score.confirmed() >= 2 ? score : null;
        }

        private ValueAlertMeter.Score recoverableBookScore(String code, JpxAutomaticFinance.Entry entry,
                JpxAnnualSummary.Annual current, LocalDate session, JpxShareRights rights, BigDecimal close) {
            var previous = entry.previousAnnual();
            var earnings = recentEps(code, entry, current, session, rights);
            if (earnings.size() != 2 || current.reportingBasis().isEmpty()
                    || !current.reportingBasis().equals(previous.reportingBasis())
                    || current.bps() == null || previous.bps() == null
                    || previous.bps().signum() <= 0 || current.bps().signum() <= 0) return null;
            var currentBook = bookPerTradingShare(current, session);
            var priorBook = bookPerTradingShare(previous, session);
            return JpxOperatingValuation.assessRecoverableBook(close, currentBook, priorBook,
                    earnings.get(0), earnings.get(1));
        }

        private static BigDecimal bookPerTradingShare(JpxAnnualSummary.Annual annual, LocalDate day) {
            return annual.onShareBasis(day, annual.bps(), false)
                    .divide(annual.onShareBasis(day, BigDecimal.ONE, true), java.math.MathContext.DECIMAL64);
        }

        private static boolean operatingShareCountVerified(String code, LocalDate through, LocalDate day,
                Map<LocalDate, JpxDisclosureCalendar.Day> updates) {
            for (LocalDate next = through.plusDays(1); !next.isAfter(day); next = next.plusDays(1)) {
                var update = updates.get(next);
                if (update == null || update.dilution() == null || update.dilution().contains(code)) return false;
            }
            return true;
        }

        private JSONObject meterRows(Report report, Set<String> codes, JpxAutomaticFinance.Batch finance,
                                     JpxShareRights rights) throws JSONException {
            var rows = new JSONObject();
            var day = report.date();
            for (String code : codes) {
                var close = report.close(code);
                int shares = budgetQuantity(close);
                var entry = finance.entries().get(code);
                var annual = entry == null ? null : entry.annualFor(day);
                var score = annual == null ? JpxReferenceFinancials.meterScore(code, day, close)
                        : ValueAlertMeter.assessJpx(annual.onShareBasis(day, close, true),
                        annual.onShareBasis(day, annual.eps(), false), annual.onShareBasis(day, annual.bps(), false),
                        recentEps(code, entry, annual, day, rights));
                if (entry != null) score = JpxDisclosureEvidence.adjust(score, entry.events(), day);
                if (score != null && score.confirmed() > 0) rows.put(code, ValueAlertPreview.encode(score, shares, companyName(code, day, annual, finance)));
            }
            return rows;
        }

        private static String companyName(String code, LocalDate day, JpxAnnualSummary.Annual annual,
                                          JpxAutomaticFinance.Batch finance) {
            if (annual != null && !annual.name().isEmpty()) return annual.name();
            return finance.updates().entrySet().stream()
                    .filter(item -> !item.getKey().isAfter(day) && item.getValue().names().containsKey(code))
                    .max(Map.Entry.comparingByKey())
                    .map(item -> item.getValue().names().get(code)).orElse("");
        }

        private List<BigDecimal> recentEps(String code, JpxAutomaticFinance.Entry entry,
                                           JpxAnnualSummary.Annual annual, LocalDate day, JpxShareRights rights) {
            var prior = entry.previousAnnual();
            if (prior == null || !prior.released().isBefore(day) || !prior.end().isBefore(annual.end())) return List.of(annual.eps());
            long gap = java.time.temporal.ChronoUnit.DAYS.between(prior.end(), annual.end());
            boolean distinctBasis = !prior.reportingBasis().isEmpty() && !annual.reportingBasis().isEmpty()
                    && !prior.reportingBasis().equals(annual.reportingBasis());
            if (distinctBasis || gap < 350 || gap > 380 || !rights.confirmsAdjustments(prior.adjustments())
                    || rights.firstUnadjustedChange(code, prior.end(), day, prior.adjustments()) != null) {
                return List.of(annual.eps());
            }
            var currentEps = annual.onShareBasis(day, annual.eps(), false)
                    .divide(annual.onShareBasis(day, BigDecimal.ONE, true), java.math.MathContext.DECIMAL64);
            var priorEps = prior.onShareBasis(day, prior.eps(), false)
                    .divide(prior.onShareBasis(day, BigDecimal.ONE, true), java.math.MathContext.DECIMAL64);
            return List.of(currentEps, priorEps);
        }

        PriceOnlyScreen.Result priceOnly(Screening financial) {
            if (previous == null || !previous.date().isBefore(latest.date())) return PriceOnlyScreen.Result.empty();
            var codes = latest.universe() == null ? latest.quotes().keySet() : latest.universe().codes();
            return PriceOnlyScreen.budgetEntries(codes, financial.assessedCodes(), previous::close, latest::close);
        }

        // Do not infer a clean corporate-action interval from missing evidence.
        // Callers must supply independently verified split/consolidation and ex-dividend
        // coverage for the exact previous/latest trading-day interval.
        List<PriceOnlyScreen.RapidMove> verifiedRapidMoves(
                Screening financial, JpxAutomaticFinance.Batch finance,
                java.util.function.Predicate<String> splitIntervalVerifiedFree,
                java.util.function.Predicate<String> dividendIntervalVerifiedFree,
                BigDecimal minimumAbsolutePercent) {
            if (previous == null || !previous.date().isBefore(latest.date())) return List.of();
            var codes = latest.universe() == null ? latest.quotes().keySet() : latest.universe().codes();
            var registeredFinancial = new HashSet<>(screenCodes(finance));
            registeredFinancial.addAll(financial.assessedCodes());
            return PriceOnlyScreen.rapidMoves(codes, registeredFinancial,
                    previous::close, latest::close, splitIntervalVerifiedFree,
                    dividendIntervalVerifiedFree, minimumAbsolutePercent);
        }

        // Separate price-first exploration across the entire listing scope,
        // including financially assessed issuers. No formal valuation promotion.
        List<PriceOnlyScreen.RapidMove> verifiedPriceFirstDeclines(Set<String> exclusions,
                BigDecimal threshold) {
            if (exclusions == null || previous == null || !previous.date().isBefore(latest.date())) return List.of();
            var codes = latest.universe() == null ? latest.quotes().keySet() : latest.universe().codes();
            return PriceOnlyScreen.rapidMoves(codes, Set.of(),
                    previous::close, latest::close, code -> !exclusions.contains(code),
                    code -> !exclusions.contains(code), threshold).stream()
                    .filter(move -> move.percent().signum() < 0).collect(java.util.stream.Collectors.toUnmodifiableList());
        }

        private ReferenceChange automaticChange(String code, JpxShareRights rights,
                                                JpxAutomaticFinance.Batch finance, JpxAutomaticFinance.Entry entry) {
            var held = new Candidate(code, 0, Level.HELD);
            String reason = entry.failure(code, latest.date(), finance.updates());
            if (!reason.isEmpty()) return new ReferenceChange(held, held, reason);
            var annual = entry.annualFor(latest.date());
            if (annual.bps()==null) return new ReferenceChange(held,held,"BPS未取得・柔軟判定経路");
            if (!rights.confirmsAdjustments(annual.adjustments())) {
                return new ReferenceChange(held, held, "JPX分割比率の再確認待ち");
            }
            var notice = rights.firstUnadjustedChange(code, annual.end(), latest.date(), annual.adjustments());
            if (notice != null) return new ReferenceChange(held, held, notice.description());
            var now = candidate(code, latest.close(code), annual.level(latest.date(), latest.close(code)));
            if (previous == null || !previous.date().isBefore(latest.date())) {
                return new ReferenceChange(held, now, "比較用の日報なし");
            }
            var previousAnnual = entry.annualFor(previous.date());
            if (previousAnnual == null) return new ReferenceChange(held, now, "比較日時点の通期決算なし");
            if (!rights.confirmsAdjustments(previousAnnual.adjustments())) {
                return new ReferenceChange(held, now, "比較日のJPX分割比率の再確認待ち");
            }
            var previousNotice = rights.firstUnadjustedChange(
                    code, previousAnnual.end(), previous.date(), previousAnnual.adjustments());
            if (previousNotice != null) return new ReferenceChange(held, now, previousNotice.description());
            var before = candidate(code, previous.close(code),
                    previousAnnual.level(previous.date(), previous.close(code)));
            if (before.level() == Level.HELD || now.level() == Level.HELD) {
                return new ReferenceChange(before, now, "比較に必要な終値または通期決算なし");
            }
            return new ReferenceChange(before, now, "");
        }

        private ReferenceChange referenceChange(String code, JpxShareRights rights) {
            String reason = rights.holdReason(code, JpxReferenceFinancials.periodEnd(code), latest.date());
            if (!reason.isEmpty()) {
                var held = new Candidate(code, 0, Level.HELD);
                return new ReferenceChange(held, held, reason);
            }
            var now = assess(latest, code);
            if (previous == null || !previous.date().isBefore(latest.date())) {
                return new ReferenceChange(new Candidate(code, 0, Level.HELD), now, "比較用の日報なし");
            }
            var before = assess(previous, code);
            if (before.level() == Level.HELD || now.level() == Level.HELD) {
                return new ReferenceChange(before, now, "比較に必要な終値または通期決算なし");
            }
            return new ReferenceChange(before, now, "");
        }

        private void appendReferenceTransition(StringBuilder message, String code, JpxShareRights rights) {
            if (!previous.date().isBefore(latest.date())) return;
            var comparison = referenceChange(code, rights);
            var before = comparison.before();
            var now = comparison.now();
            String change;
            if (!comparison.hold().isEmpty()) {
                change = "保留（" + comparison.hold() + "）";
            } else if (before.equals(now)) {
                change = "条件の変化なし";
            } else if (!now.qualifies()) {
                change = "条件から外れた";
            } else if (before.qualifies() && now.qualifies()
                    && before.level() == now.level() && before.quantity() != now.quantity()) {
                // A move into the 100-share budget is a new notification event,
                // but not a new valuation qualification. Name the lot change.
                change = before.quantity() + "株枠から" + now.quantity() + "株枠へ";
            } else if (comparison.entered()) {
                change = "新たに" + now.level().label + "（" + now.quantity() + "株）";
            } else if (before.level() != now.level()) {
                change = now.level().label + "へ変更（" + now.quantity() + "株）";
            } else {
                change = before.quantity() + "株枠から" + now.quantity() + "株枠へ";
            }
            message.append("<br>参考判定の変化 · ").append(change);
        }

        private static void appendSource(StringBuilder message, Report report) {
            message.append("<br><a href='").append(report.source()).append("'>JPX 株式相場表 ")
                    .append(report.date()).append("（PDF）</a>");
        }
    }

    record Candidate(String code, int quantity, Level level) {
        boolean qualifies() { return level.qualifies(); }

        String summary() {
            return code + " · " + quantity + "株枠 · " + level.label;
        }
    }

    private static final Comparator<Candidate> CANDIDATE_ORDER =
            Comparator.comparingInt(Candidate::quantity).reversed()
                    .thenComparing(candidate -> candidate.level() != Level.PRIORITY)
                    .thenComparing(Candidate::code);

    record Held(String code, String reason) {}

    record Screening(List<Candidate> candidates, List<Candidate> entered, List<Held> holds,
                     Set<String> assessedCodes) {
        int assessed() { return assessedCodes.size(); }
        int held() { return holds.size(); }
    }

    private record ReferenceChange(Candidate before, Candidate now, String hold) {
        boolean entered() {
            return hold.isEmpty() && (now.level().entersFrom(before.level())
                    || before.qualifies() && now.qualifies() && before.quantity() == 1 && now.quantity() == 100);
        }
    }

    private static Candidate assess(Report report, String code) {
        var close = report.close(code);
        var level = JpxReferenceFinancials.level(code, report.date(), close);
        return candidate(code, close, level);
    }

    private static Candidate candidate(String code, BigDecimal close, Level level) {
        int quantity = budgetQuantity(close);
        if (level.qualifies() && quantity == 0) level = Level.OUTSIDE;
        return new Candidate(code, level.qualifies() ? quantity : 0, level);
    }

    static int budgetQuantity(BigDecimal close) {
        if (close == null || close.signum() <= 0 || close.compareTo(BUDGET) > 0) return 0;
        return close.compareTo(LOT_PRICE_LIMIT) <= 0 ? 100 : 1;
    }

    @FunctionalInterface
    interface ReportLoader {
        Report load(LocalDate day) throws IOException;
    }

    static Comparison check(Context context) throws IOException {
        return check(context, JpxDailyCheck::head);
    }

    private static Comparison check(Context context, EditionLoader editions) throws IOException {
        var today = LocalDate.now(ZoneId.of("Asia/Tokyo"));
        var universe = JpxStockUniverse.load(context);
        var listings = JpxStockUniverse.listings();
        var delistings = JpxStockUniverse.delistings();
        var cache = new AtomicFile(new File(context.getNoBackupFilesDir(),
                Build.VERSION.SDK_INT >= 35 ? "jpx-report-quotes-v1.json" : "jpx-report-compatible-v1.json"));
        var saved = JpxQuoteCache.read(cache);
        return checkRecent(today, day -> {
            var listed = universe.forTradingDay(day, listings, delistings);
            return cachedReport(day, listed, saved.optJSONObject(day.toString()), editions, requested -> {
                var pdf = File.createTempFile("jpx-daily-", ".pdf", context.getCacheDir());
                try {
                    var response = download(reportUrl(requested), pdf);
                    if (!response.exists()) return null;
                    var report = readReport(context, pdf, requested, listed, response.version());
                    JpxQuoteCache.save(cache, report);
                    return report;
                } finally {
                    pdf.delete();
                }
            });
        });
    }

    static Report outcomeReport(Context context, LocalDate day, Set<String> codes) throws IOException {
        var pdf = File.createTempFile("jpx-outcome-", ".pdf", context.getCacheDir());
        try {
            var response = download(reportUrl(day), pdf);
            if (!response.exists()) return null;
            return readReport(context, pdf, day, new JpxStockUniverse(day, codes), response.version(), false);
        } finally {
            pdf.delete();
        }
    }

    static Report cachedReport(LocalDate day, JpxStockUniverse universe, JSONObject saved,
                               EditionLoader editions, ReportLoader download) throws IOException {
        if (saved != null) {
            try {
                var cached = JpxQuoteCache.restore(saved, day, reportUrl(day), universe, editions.load(day));
                if (cached != null) return cached;
            } catch (IOException unavailable) {
                // Retry through the normal GET when HEAD cannot validate a cached report.
            }
        }
        return download.load(day);
    }

    static Comparison checkWatch(Context context, String processedKey, String rightsRevision) throws IOException {
        var today = LocalDate.now(ZoneId.of("Asia/Tokyo"));
        var observed = new HashMap<LocalDate, Edition>();
        EditionLoader editions = day -> {
            var saved = observed.get(day);
            if (saved != null) return saved;
            var fresh = head(day);
            observed.put(day, fresh);
            return fresh;
        };
        if (unchanged(today, processedKey, rightsRevision, editions)) return null;
        var saved = cachedComparison;
        if (saved != null && unchanged(today, saved.processedKey("quotes"), "quotes", editions)) {
            return saved;
        }
        var comparison = check(context, editions);
        cachedComparison = comparison;
        return comparison;
    }

    record Edition(boolean exists, String version) {}

    @FunctionalInterface
    interface EditionLoader {
        Edition load(LocalDate day) throws IOException;
    }

    static boolean unchanged(LocalDate today, String processedKey, String rightsRevision, EditionLoader loader) {
        if (processedKey.isEmpty() || rightsRevision.isEmpty()) return false;
        LocalDate latest = null;
        String latestEdition = "";
        try {
            for (LocalDate date : candidateDays(today)) {
                if (Thread.currentThread().isInterrupted()) return false;
                var edition = loader.load(date);
                if (!edition.exists()) continue;
                if (edition.version().isEmpty()) return false;
                if (latest != null) {
                    return processedKey.equals(editionKey(latest, latestEdition, date, edition.version(), rightsRevision));
                }
                latest = date;
                latestEdition = edition.version();
            }
        } catch (IOException ignored) {
            // A failed header probe must go through the normal PDF acquisition.
        }
        return false;
    }

    private static String editionKey(LocalDate latest, String latestEdition, LocalDate previous,
                                     String previousEdition, String rightsRevision) {
        if (latestEdition.isEmpty() || previousEdition.isEmpty() || rightsRevision.isEmpty()) return "";
        String identity = "bulk-quotes-v2|" + latest + "|" + latestEdition + "|" + previous + "|" + previousEdition + "|" + rightsRevision;
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static final class ReportUnavailable extends IOException {
        ReportUnavailable() {
            super("直近10日間に公表された株式相場表が見つからなかった");
        }
    }

    static Comparison checkRecent(LocalDate today, ReportLoader load) throws IOException {
        Report latest = null;
        for (LocalDate day : candidateDays(today)) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("東証日報の確認を中断");
            Report report;
            try {
                report = load.load(day);
            } catch (IOException error) {
                if (latest == null || Thread.currentThread().isInterrupted()) throw error;
                return new Comparison(latest, null, true);
            }
            if (report == null) continue;
            // A stale cache or a mismatched response must not masquerade as the
            // requested trading day. Reject it rather than comparing false dates.
            if (report.date() == null || !report.date().equals(day)) {
                throw new IOException("東証日報の取引日が要求日と一致しない: " + day);
            }
            if (latest != null) {
                if (!report.date().isBefore(latest.date())) {
                    throw new IOException("東証日報の比較日が最新日より前ではない");
                }
                return new Comparison(latest, report);
            }
            latest = report;
        }
        if (latest != null) return new Comparison(latest, null);
        throw new ReportUnavailable();
    }

    static Report readReport(Context context, File pdf, LocalDate day, JpxStockUniverse universe,
                             String edition) throws IOException {
        return readReport(context, pdf, day, universe, edition, true);
    }

    private static Report readReport(Context context, File pdf, LocalDate day, JpxStockUniverse universe,
                                     String edition, boolean requireUsable) throws IOException {
        try {
            var table = Build.VERSION.SDK_INT >= 35
                    ? JpxAndroidPdfReader.read(pdf, universe.codes(), day)
                    : JpxCompatiblePdfReader.read(context, pdf, universe.codes(), day);
            var quotes = table.prices();
            var ambiguous = table.ambiguousCodes();
            // A valid PDF header does not guarantee a usable equity table. A layout
            // change or a partial CDN response must not advance the watch baseline.
            if (requireUsable && !hasUsableClose(quotes, ambiguous)) {
                throw new IOException("東証日報から普通株の有効な終値を取得できなかった");
            }
            return new Report(day, reportUrl(day), quotes, ambiguous, edition, universe);
        } catch (IllegalArgumentException | SecurityException error) {
            throw new IOException("東証日報のPDFを読み取れなかった", error);
        }
    }

    static boolean hasUsableClose(Map<String, JpxCloseTable.Sessions> quotes, Set<String> ambiguous) {
        for (var entry : quotes.entrySet()) {
            var sessions = entry.getValue();
            if (!ambiguous.contains(entry.getKey()) && sessions != null && sessions.close() != null
                    && sessions.close().signum() > 0) return true;
        }
        return false;
    }

    static List<LocalDate> candidateDays(LocalDate today) {
        var days = new ArrayList<LocalDate>();
        // Include today's report when JPX has already published it; 404 means not yet available.
        // Starting at yesterday silently leaves a published same-day close one session stale.
        for (int offset = 0; offset <= 10; offset++) {
            var day = today.minusDays(offset);
            if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY) {
                days.add(day);
            }
        }
        return days;
    }

    private static String reportUrl(LocalDate day) {
        String digits = day.format(DateTimeFormatter.BASIC_ISO_DATE);
        return REPORT_ROOT + digits.substring(0, 6) + "/stq_" + digits + ".pdf";
    }

    private static HttpsURLConnection open(String source) throws IOException {
        var connection = MarketNetwork.open(new URL(source));
        connection.setConnectTimeout(12_000);
        connection.setReadTimeout(20_000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        return connection;
    }

    private static Edition head(LocalDate day) throws IOException {
        var connection = open(reportUrl(day));
        try {
            connection.setRequestMethod("HEAD");
            return edition(connection);
        } finally {
            MarketNetwork.close(connection);
        }
    }

    private static Edition edition(HttpsURLConnection connection) throws IOException {
        int status = MarketNetwork.response(connection);
        if (status == 404) return new Edition(false, "");
        if (status != 200) throw new IOException("JPXの応答 HTTP " + status);
        String version = MarketNetwork.header(connection, "x-amz-version-id");
        if (version != null && !version.equals("null") && version.matches("[A-Za-z0-9_.-]{1,128}")) {
            return new Edition(true, "version:" + version);
        }
        String tag = MarketNetwork.header(connection, "ETag");
        return new Edition(true, tag != null && tag.matches("\"[A-Za-z0-9_.-]{1,128}\"") ? "etag:" + tag : "");
    }

    private static Edition download(String source, File pdf) throws IOException {
        var connection = open(source);
        try {
            var result = edition(connection);
            if (!result.exists()) return result;
            if (MarketNetwork.contentLength(connection) > MAX_PDF_BYTES) {
                throw new IOException("東証日報のPDFが上限サイズを超えている");
            }
            try (var input = MarketNetwork.input(connection); var output = new FileOutputStream(pdf)) {
                byte[] buffer = new byte[32_768];
                int total = 0;
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("東証日報の確認を中断");
                    total += count;
                    if (total > MAX_PDF_BYTES) {
                        throw new IOException("東証日報のPDFが上限サイズを超えている");
                    }
                    output.write(buffer, 0, count);
                }
            }
            // A CDN or proxy can return an HTML error page with HTTP 200.
            // Never pass such a response to the Android PDF engine.
            try (var header = new FileInputStream(pdf)) {
                byte[] signature = new byte[5];
                if (header.read(signature) != signature.length
                        || signature[0] != '%' || signature[1] != 'P'
                        || signature[2] != 'D' || signature[3] != 'F'
                        || signature[4] != '-') {
                    throw new IOException("東証日報の取得内容がPDFではない");
                }
            }
            return result;
        } finally {
            MarketNetwork.close(connection);
        }
    }
}
