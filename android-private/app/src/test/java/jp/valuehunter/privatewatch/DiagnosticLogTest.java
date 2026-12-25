package jp.valuehunter.privatewatch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

public final class DiagnosticLogTest {
    @Test public void realBuild30ScreenCountsAreNotRetries() {
        assertEquals("INFO", DiagnosticLog.classify("東証の条件入り: 財務 0件・予算 12件・急変 145件 · 通知待ち 0件"));
        assertEquals("INFO", DiagnosticLog.classify("割安判定の除外理由を集計 · 株式分割の照合待ち 19件 · 終値の照合待ち 0件"));
        assertEquals("INFO", DiagnosticLog.classify("保存状態: 財務・株数などの照合待ち"));
    }

    @Test public void realFailuresAndRetriesRemainVisible() {
        assertEquals("ERROR", DiagnosticLog.classify("保存失敗 · 再試行"));
        assertEquals("RETRY", DiagnosticLog.classify("実行結果: 再試行"));
        assertEquals("RETRY", DiagnosticLog.classify("通信タイムアウト"));
        assertEquals("ERROR", DiagnosticLog.classify("保存できず"));
    }

    @Test public void savedAssessmentIsAvailableWithoutRecentWorkerLogs() throws Exception {
        var snapshot = new org.json.JSONObject().put("trading_date", "2026-12-09")
                .put("scope", 3690).put("closes", 3653)
                .put("strict_financial_assessed", 2699).put("formal_flexible_assessed", 196)
                .put("total_assessed", 2895).put("unassessed", 795)
                .put("evaluation_including_simple", 3641)
                .put("unassessed_reasons", new org.json.JSONObject().put("missing_close", 37)
                        .put("corporate_action_unverified", 335).put("insufficient_verified_financials", 423));
        var day = java.time.LocalDate.of(2026, 12, 9);
        String report = DiagnosticLog.assessmentSummary(snapshot, day);
        org.junit.Assert.assertTrue(report.contains("2895 / 3690（78.46%）"));
        org.junit.Assert.assertTrue(report.contains("3641（正式判定合計には加算しない）"));
        org.junit.Assert.assertTrue(report.contains("corporate_action_unverified=335"));
        org.junit.Assert.assertTrue(DiagnosticLog.assessmentSummary(snapshot, day.plusDays(1)).contains("未一致"));
        org.junit.Assert.assertTrue(DiagnosticLog.assessmentSummary(null, day).contains("保存待ち"));
        snapshot.put("total_assessed", 3641);
        org.junit.Assert.assertTrue(DiagnosticLog.assessmentSummary(snapshot, day).contains("不整合"));
    }

    @Test public void progressiveUsAssessmentDisplaysPublishedTotal() throws Exception {
        var day = java.time.LocalDate.of(2026, 12, 11);
        var snapshot = new org.json.JSONObject().put("trading_date_et", day.toString())
                .put("progressive", true).put("scope", 5067).put("closes", 4944)
                .put("total_assessed", 1191);
        org.junit.Assert.assertTrue(DiagnosticLog.assessmentSummary(snapshot, day)
                .contains("1191 / 5067（23.51%）"));
        snapshot.put("total_assessed", 5000);
        org.junit.Assert.assertTrue(DiagnosticLog.assessmentSummary(snapshot, day).contains("不整合"));
    }

    @Test public void unknownReasonKeysAreNotExported() throws Exception {
        var snapshot = new org.json.JSONObject().put("trading_date", "2026-12-08")
                .put("scope", 3).put("closes", 3)
                .put("strict_financial_assessed", 1).put("formal_flexible_assessed", 1)
                .put("total_assessed", 2).put("unassessed", 1)
                .put("unassessed_reasons", new org.json.JSONObject().put("arbitrary sensitive text", 1));
        String report = DiagnosticLog.assessmentSummary(snapshot, java.time.LocalDate.of(2026, 12, 8));
        assertFalse(report.contains("arbitrary sensitive text"));
        org.junit.Assert.assertTrue(report.contains("other=1"));
    }

    @Test public void firstEntryHasNoBlankLineAndOnlyTheNewest240AreRetained() {
        assertEquals("first", DiagnosticLog.append("", "first"));
        String report = "";
        for (int i = 0; i < 245; i++) report = DiagnosticLog.append(report, "event-" + i);
        var entries = report.split("\n");
        assertEquals(240, entries.length);
        assertEquals("event-5", entries[0]);
        assertEquals("event-244", entries[239]);
        assertFalse(report.contains("event-4\n"));
    }
}
