package jp.valuehunter.privatewatch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.Test;

public class JpxRapidPendingTest {
    private static final LocalDate PREVIOUS = LocalDate.of(2026, 11, 16);
    private static final LocalDate CURRENT = LocalDate.of(2026, 11, 17);
    private static final List<PriceOnlyScreen.RapidMove> MOVES =
            List.of(new PriceOnlyScreen.RapidMove("1001", new BigDecimal("12.5")));

    @Test public void previousSessionCanDeliverOnlyAgainstLatestVerifiedClose() {
        var friday = java.time.LocalDate.parse("2026-12-11");
        var monday = java.time.LocalDate.parse("2026-12-14");
        assertEquals(JpxWatchWorker.PendingDate.WAIT, JpxWatchWorker.pendingDate(friday, monday, null));
        assertEquals(JpxWatchWorker.PendingDate.READY, JpxWatchWorker.pendingDate(friday, monday, friday));
        assertEquals(JpxWatchWorker.PendingDate.SUPERSEDED, JpxWatchWorker.pendingDate(friday, monday, monday));
        assertEquals(JpxWatchWorker.PendingDate.EXPIRED, JpxWatchWorker.pendingDate(friday.minusDays(1), monday, friday));
        assertEquals(JpxWatchWorker.PendingDate.READY, JpxWatchWorker.pendingDate(monday, monday, null));
    }

    @Test public void sameDaySameReasonDoesNotRepeat() {
        assertTrue(JpxWatchWorker.pendingRapid(PREVIOUS, CURRENT, CURRENT, MOVES,
                Set.of("price-rapid:1001")).isEmpty());
    }

    @Test public void budgetAlertDoesNotSuppressRapidMove() {
        assertEquals(1, JpxWatchWorker.pendingRapid(PREVIOUS, CURRENT, CURRENT, MOVES,
                Set.of("price-budget:1001")).size());
    }

    @Test public void firstDayAndStaleDataNeverAlert() {
        assertTrue(JpxWatchWorker.pendingRapid(null, CURRENT, CURRENT, MOVES, Set.of()).isEmpty());
        assertTrue(JpxWatchWorker.pendingRapid(CURRENT, CURRENT, CURRENT, MOVES, Set.of()).isEmpty());
        assertTrue(JpxWatchWorker.pendingRapid(PREVIOUS, CURRENT, PREVIOUS, MOVES, Set.of()).isEmpty());
    }

    @Test public void newTradingDayAllowsNewReasonKey() {
        assertEquals(1, JpxWatchWorker.pendingRapid(PREVIOUS, PREVIOUS, CURRENT, MOVES,
                Set.of("price-rapid:1001")).size());
    }
}
