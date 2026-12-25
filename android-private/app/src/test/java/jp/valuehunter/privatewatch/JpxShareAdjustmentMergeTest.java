package jp.valuehunter.privatewatch;

import org.junit.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import static org.junit.Assert.*;

public class JpxShareAdjustmentMergeTest {
    private static final LocalDate EX = LocalDate.of(2026,11,27);
    private static JpxShareRights.Adjustment action(String code, LocalDate ex, LocalDate record, String oldShares, String newShares) {
        return new JpxShareRights.Adjustment(code,ex,record,new BigDecimal(oldShares),new BigDecimal(newShares));
    }
    private static JpxShareRights.Adjustment split(String oldShares, String newShares) {
        return action("1234",EX,EX.plusDays(3),oldShares,newShares);
    }

    @Test public void equivalentRatiosAreAppliedOnce() {
        var applied = new ArrayList<JpxShareRights.Adjustment>();
        assertTrue(JpxAutomaticFinance.mergeShareAdjustment(applied,split("1","2"),"1234"));
        assertTrue(JpxAutomaticFinance.mergeShareAdjustment(applied,split("100","200"),"1234"));
        assertTrue(JpxAutomaticFinance.mergeShareAdjustment(applied,split("1.0","2.00"),"1234"));
        assertEquals(1,applied.size());
    }

    @Test public void conflictingRatioOrRecordDateFailsClosed() {
        var applied = new ArrayList<JpxShareRights.Adjustment>();
        assertTrue(JpxAutomaticFinance.mergeShareAdjustment(applied,split("1","2"),"1234"));
        assertFalse(JpxAutomaticFinance.mergeShareAdjustment(applied,split("1","3"),"1234"));
        assertFalse(JpxAutomaticFinance.mergeShareAdjustment(applied,action("1234",EX,EX.plusDays(4),"1","2"),"1234"));
        assertEquals(1,applied.size());
    }

    @Test public void distinctEventsArePreserved() {
        var applied = new ArrayList<JpxShareRights.Adjustment>();
        assertTrue(JpxAutomaticFinance.mergeShareAdjustment(applied,split("1","2"),"1234"));
        assertTrue(JpxAutomaticFinance.mergeShareAdjustment(applied,action("1234",EX.plusDays(30),EX.plusDays(33),"10","1"),"1234"));
        assertEquals(2,applied.size());
    }

    @Test public void invalidActionsCannotEnterList() {
        var applied = new ArrayList<JpxShareRights.Adjustment>();
        assertFalse(JpxAutomaticFinance.mergeShareAdjustment(applied,split("0","2"),"1234"));
        assertFalse(JpxAutomaticFinance.mergeShareAdjustment(applied,split("2","2.0"),"1234"));
        assertFalse(JpxAutomaticFinance.mergeShareAdjustment(applied,split("1","2"),"9999"));
        assertFalse(JpxAutomaticFinance.mergeShareAdjustment(applied,action("1234",EX,EX.minusDays(1),"1","2"),"1234"));
        assertTrue(applied.isEmpty());
    }
}
