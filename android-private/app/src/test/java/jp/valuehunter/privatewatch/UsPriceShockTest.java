package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class UsPriceShockTest {
    @Test public void relativeShockRequiresValidBaselineAndConsistentFlag() throws Exception {
        var day = LocalDate.parse("2026-11-27");
        var row = new JSONObject().put("close","95").put("one_day","-0.05")
                .put("five_day","-0.05").put("sessions",21).put("shock",true)
                .put("baseline_abs_median","0.009").put("relative_shock",true);
        var history = new JSONObject().put("date",day.toString()).put("benchmark","IWV")
                .put("price_shocks",new JSONObject().put("TEST",row));
        assertNotNull(UsDeviceFinancials.verifiedPriceShock(day,"TEST",new BigDecimal("95"),history));
        row.put("baseline_abs_median","0.02");
        assertNull(UsDeviceFinancials.verifiedPriceShock(day,"TEST",new BigDecimal("95"),history));
        row.put("baseline_abs_median","-0.01");
        assertNull(UsDeviceFinancials.verifiedPriceShock(day,"TEST",new BigDecimal("95"),history));
    }

    @Test public void acuteDeclinePrioritizedWithoutAnnualHistoryOrFinancials() throws Exception {
        var day = LocalDate.parse("2026-11-27");
        var close = new BigDecimal("88");
        var row = new JSONObject().put("close","88").put("one_day","-0.12")
                .put("five_day","-0.12").put("sessions",6).put("shock",true);
        var history = new JSONObject().put("date",day.toString()).put("benchmark","IWV")
                .put("price_shocks",new JSONObject().put("TEST",row));
        assertEquals(4,UsDeviceFinancials.marketActivityPriority(day,"TEST",Map.of("TEST",close),history));
        assertNull(UsDeviceFinancials.verifiedPriceShock(day.plusDays(1),"TEST",close,history));
        assertNull(UsDeviceFinancials.verifiedPriceShock(day,"TEST",new BigDecimal("89"),history));
        row.put("shock",false);
        assertNull(UsDeviceFinancials.verifiedPriceShock(day,"TEST",close,history));
        row.put("shock",true).put("sessions",5);
        assertNull(UsDeviceFinancials.verifiedPriceShock(day,"TEST",close,history));
    }
}
