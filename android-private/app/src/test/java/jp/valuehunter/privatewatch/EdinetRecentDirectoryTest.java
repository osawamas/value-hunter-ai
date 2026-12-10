package jp.valuehunter.privatewatch;

import org.junit.Test;
import static org.junit.Assert.*;

public class EdinetRecentDirectoryTest {
    @Test public void missingTimestampRequiresRecheck() {
        assertTrue(EdinetAcquisition.recentRecheckDue(0L,100000L));
        assertTrue(EdinetAcquisition.recentRecheckDue(-1L,100000L));
    }

    @Test public void futureTimestampRequiresRecheckAfterClockRollback() {
        assertTrue(EdinetAcquisition.recentRecheckDue(200000L,100000L));
    }

    @Test public void sixHourBoundaryIsExact() {
        long start = 100000L;
        long sixHours = 6L * 60 * 60 * 1000;
        assertFalse(EdinetAcquisition.recentRecheckDue(start,start));
        assertFalse(EdinetAcquisition.recentRecheckDue(start,start+sixHours-1));
        assertTrue(EdinetAcquisition.recentRecheckDue(start,start+sixHours));
        assertTrue(EdinetAcquisition.recentRecheckDue(start,start+sixHours+1));
    }
}
