package jp.valuehunter.privatewatch;

import org.junit.Test;
import static org.junit.Assert.*;

public class EdinetDirectoryFreshnessTest {
    @Test public void freshnessRejectsMissingFutureAndExpiredTimestamps() {
        assertFalse(EdinetDirectoryCache.timestampFresh(0,100,10));
        assertFalse(EdinetDirectoryCache.timestampFresh(101,100,10));
        assertFalse(EdinetDirectoryCache.timestampFresh(90,100,10));
        assertTrue(EdinetDirectoryCache.timestampFresh(91,100,10));
        assertTrue(EdinetDirectoryCache.timestampFresh(100,100,10));
        assertFalse(EdinetDirectoryCache.timestampFresh(100,100,0));
    }

    @Test public void retryCooldownExpiresAndRecoversFromClockRollback() {
        long hour = 3600000L;
        long now = 3 * hour;
        assertTrue(EdinetAcquisition.historicalRetryDue(0,now));
        assertFalse(EdinetAcquisition.historicalRetryDue(now,now));
        assertFalse(EdinetAcquisition.historicalRetryDue(now-hour+1,now));
        assertTrue(EdinetAcquisition.historicalRetryDue(now-hour,now));
        assertTrue(EdinetAcquisition.historicalRetryDue(now+1,now));
    }
}
