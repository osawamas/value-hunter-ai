package jp.valuehunter.privatewatch;

import static org.junit.Assert.*;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UsDailyHistoryIntegrationTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Test public void batchReadsEachSessionOnceAcross5067SymbolsAndSurvivesAnInvalidSession() throws Exception {
        var directory = files.newFolder().toPath();
        var store = new UsDailyHistoryStore(directory);
        var day = LocalDate.parse("2026-12-10");
        var calendar = UsSecFinanceWorker.historySessions(day);
        assertFalse(calendar.contains(LocalDate.parse("2026-11-26")));
        assertEquals(day, calendar.get(calendar.size() - 1));
        var sessions = calendar.subList(calendar.size() - 6, calendar.size());
        var ids = new HashMap<String, String>();
        var actions = new HashMap<String, UsDailyHistoryStore.Coverage>();
        var before = new ArrayList<UsDailyHistoryBridge.Input>();
        var current = new ArrayList<UsDailyHistoryBridge.Input>();
        var closes = new HashMap<String, BigDecimal>();
        for (int i = 0; i < 5067; i++) {
            String code = "T" + i;
            ids.put(code, "SEC:" + i);
            actions.put(code, new UsDailyHistoryStore.Coverage(sessions.get(0), day,
                    i == 1 ? Set.of(day) : Set.of()));
            before.add(new UsDailyHistoryBridge.Input(code, BigDecimal.TEN));
            current.add(new UsDailyHistoryBridge.Input(code, BigDecimal.valueOf(6)));
            closes.put(code, BigDecimal.valueOf(6));
        }
        for (var session : sessions) {
            UsDailyHistoryBridge.capture(store, session, "DOLT", session.equals(day) ? current : before,
                    ids, session.equals(day) ? Set.of("T0") : Set.of());
        }
        var reopened = new UsDailyHistoryStore(directory);
        assertEquals(6, reopened.availablePrefix(sessions));
        var batch = reopened.batch(sessions, ids, "DOLT", actions);
        assertEquals(6, batch.reads());
        var result = UsDailyHistoryBridge.export(batch, closes);
        assertEquals(5065, result.size());
        assertEquals(true, result.get("T2").get("shock"));
        var upstream = Map.<String, Object>of("date", day.toString(), "benchmark", "IWV");
        assertEquals(0, UsDailyHistoryMerge.merge(day, false, upstream, result, closes).added());
        assertEquals(5065, UsDailyHistoryMerge.merge(day, true, upstream, result, closes).added());
        Files.write(directory.resolve(sessions.get(1) + ".tsv"), new byte[] {1});
        var damaged = reopened.batch(sessions, ids, "DOLT", actions);
        assertEquals(1, damaged.unavailableDays());
        assertTrue(damaged.shocks().isEmpty());
    }
}
