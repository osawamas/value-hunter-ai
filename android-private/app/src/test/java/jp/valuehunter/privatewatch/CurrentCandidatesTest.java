package jp.valuehunter.privatewatch;

import static org.junit.Assert.*;
import java.util.Map;
import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;

public class CurrentCandidatesTest {
    private static JSONObject data() throws Exception {
        JSONObject quote=new JSONObject().put("trading_date_et","2026-11-23").put("source","testprovider")
                .put("closes",new JSONArray()
                        .put(new JSONObject().put("symbol","ABC").put("close_usd",5))
                        .put(new JSONObject().put("symbol","XYZ").put("close_usd",20)));
        JSONObject screen=new JSONObject().put("fx_date","2026-11-23").put("provider","testprovider")
                .put("observations",new JSONArray()
                    .put(new JSONObject().put("symbol","ABC").put("exchange","NYSE")
                        .put("cik",11).put("status","priority").put("quantity",100))
                    .put(new JSONObject().put("symbol","XYZ").put("exchange","NYSE")
                        .put("cik",12).put("status","reference").put("quantity",1))
                    .put(new JSONObject().put("symbol","SKIP").put("exchange","NYSE")
                        .put("cik",13).put("status","outside_valuation").put("quantity",1)))
                .put("meter_rows",new JSONObject().put(UsReferenceAlerts.meterKey("NYSE",11,"ABC"),
                        new JSONArray().put(90).put(2).put(3).put(100)));
        JSONObject state=new JSONObject().put("ledger",new JSONObject()
                .put("trading_date_et","2026-11-23").put("reference_screen",screen))
                .put("valuation_evidence",new JSONObject().put("fx_rate",150))
                .put("results",new JSONArray()
                    .put(new JSONObject().put("symbol","ABC").put("exchange","NYSE")
                         .put("cik",11).put("shares","100").put("profit","1000").put("equity","2000"))
                    .put(new JSONObject().put("symbol","XYZ").put("exchange","NYSE")
                         .put("cik",12).put("shares","100").put("profit","200").put("equity","400")));
        return new JSONObject().put("quote",quote).put("state",state);
    }
    @Test public void existingLedgerShowsCandidatesWithoutAnyNewNotifications() throws Exception {
        JSONObject d=data();
        var result=CurrentCandidates.parse(d.getJSONObject("quote"),d.getJSONObject("state"),
                Map.of("ABC","ABC INTERNATIONAL"),ValueAlertMeter.DEFAULT);
        assertEquals(2,result.rows().size());
        assertEquals(1,result.priority());assertEquals(1,result.reference());
        assertEquals("ABC INTERNATIONAL",result.rows().get(0).name());
        assertEquals("75000",result.rows().get(0).purchaseYen());
        assertEquals("0.50",result.rows().get(0).per());
        assertEquals("0.25",result.rows().get(0).pbr());
        assertEquals("かなり割安",result.rows().get(0).grade());
        assertEquals("3段階未判定",result.rows().get(1).grade());
    }
    @Test public void displaysSavedFlexibleTierWithoutPerOrPbr() throws Exception {
        JSONObject d=data();
        var state=d.getJSONObject("state");
        var screen=state.getJSONObject("ledger").getJSONObject("reference_screen");
        state.getJSONArray("results").getJSONObject(1).remove("profit");
        state.getJSONArray("results").getJSONObject(1).remove("equity");
        state.getJSONArray("results").getJSONObject(1).put("filed","2026-11-20");
        screen.getJSONArray("observations").getJSONObject(1).put("status","partial_assessed");
        var meter=new JSONArray().put(98).put(3).put(3).put(1).put("FCF利回り 16%");
        screen.getJSONObject("meter_rows").put(UsReferenceAlerts.meterKey("NYSE",12,"XYZ"),meter);
        var quote=d.getJSONObject("quote").put("fetched_at_utc","2026-11-23T23:00:00Z");
        var snapshot=CurrentCandidates.parse(quote,state,Map.of(),ValueAlertMeter.DEFAULT);
        var row=snapshot.rows().get(0);
        assertEquals("XYZ",row.code());
        assertEquals("超割安",row.grade());
        assertEquals("",row.per());
        assertEquals("FCF利回り 16%",row.rationale());
        assertEquals("2026-11-20",row.filed());
        assertEquals("2026-11-23T23:00:00Z",snapshot.quoteFetched());

        // The ledger encodes out-of-budget partial rows with quantity 0.
        meter.put(3,0);
        assertEquals(1,CurrentCandidates.parse(quote,state,Map.of(),ValueAlertMeter.DEFAULT).rows().size());
    }
    @Test public void wp100ImppPartialRowShowsReportedMultipleWithoutInventingBookValue() throws Exception {
        // SEC inputs and the meter come from the Build 44 diagnostic. FX is a test-only value.
        var day = "2026-12-11";
        var eps = new JSONObject().put("filed", "2026-04-29").put("end", "2025-12-31")
                .put("value", "1.35").put("series", new JSONArray().put("1.35").put("1.54").put("3.22"));
        var cash = new JSONObject().put("filed", "2026-04-29").put("end", "2025-12-31")
                .put("value", "80781402").put("shares", "44648737").put("preferred", true);
        var identity = new JSONObject().put("symbol", "IMPP").put("exchange", "Nasdaq").put("cik", 1876581);
        var facts = new JSONObject(identity.toString()).put("partial_value", true).put("filed", "2026-04-29")
                .put("sec_sic", "4412").put("independent_facts", new JSONObject().put("eps", eps).put("cash_flow", cash));
        var observation = new JSONObject(identity.toString()).put("status", "partial_assessed").put("quantity", 100);
        var quote = new JSONObject().put("source", "testprovider").put("trading_date_et", day)
                .put("closes", new JSONArray().put(new JSONObject().put("symbol", "IMPP").put("close_usd", "4.19")));
        var screen = new JSONObject().put("provider", "testprovider").put("fx_date", day)
                .put("observations", new JSONArray().put(observation))
                .put("meter_rows", new JSONObject().put("Nasdaq:1876581:IMPP",
                        new JSONArray().put(98).put(2).put(4).put(100)));
        var splits = new JSONObject();
        var state = new JSONObject().put("progressive_ledger", new JSONObject()
                .put("trading_date_et", day).put("reference_screen", screen))
                .put("valuation_evidence", new JSONObject().put("fx_rate", 150)
                        .put("split_window_version", 2).put("splits", splits))
                .put("results", new JSONArray().put(facts));
        var row = CurrentCandidates.parse(quote, state, Map.of(), ValueAlertMeter.DEFAULT).rows().get(0);
        assertEquals("かなり割安", row.grade());
        assertEquals("3.10", row.per());
        assertEquals("", row.pbr());
        assertEquals("80781402", row.operatingCashUsd());
        splits.put("IMPP", "2026-12-10");
        assertEquals("", CurrentCandidates.parse(quote, state, Map.of(), ValueAlertMeter.DEFAULT).rows().get(0).per());
    }

    @Test public void mismatchedTradeDateCannotBeShown() throws Exception {
        JSONObject d=data();
        d.getJSONObject("quote").put("trading_date_et","2026-11-24");
        assertThrows(org.json.JSONException.class,()->CurrentCandidates.parse(
                d.getJSONObject("quote"),d.getJSONObject("state"),Map.of(),ValueAlertMeter.DEFAULT));
    }
    @Test public void changedIssuerCIKDoesNotAcquireUnrelatedFinancials() throws Exception {
        JSONObject d=data();
        d.getJSONObject("state").getJSONArray("results").getJSONObject(0).put("cik",999);
        var result=CurrentCandidates.parse(d.getJSONObject("quote"),d.getJSONObject("state"),Map.of(),ValueAlertMeter.DEFAULT);
        assertEquals(1,result.rows().size());
        assertEquals("XYZ",result.rows().get(0).code());
    }
}
