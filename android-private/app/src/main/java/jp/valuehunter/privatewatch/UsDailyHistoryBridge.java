package jp.valuehunter.privatewatch;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** Adapter for verified daily snapshots. Unknown identities and repaired mixed-source rows are omitted. */
final class UsDailyHistoryBridge {
    record Input(String symbol, BigDecimal close) {}
    static int capture(UsDailyHistoryStore store, LocalDate day, String source,
                       List<Input> rows, Map<String,String> verifiedIds, Set<String> repaired) throws IOException {
        var quotes=new ArrayList<UsDailyHistoryStore.Quote>();
        for(var row:rows){
            var id=verifiedIds.get(row.symbol());
            if(id==null || repaired.contains(row.symbol())) continue;
            quotes.add(new UsDailyHistoryStore.Quote(row.symbol(),id,row.close()));
        }
        if(!quotes.isEmpty()) store.merge(day,source,quotes);
        return quotes.size();
    }
    /** Returns only same-close, same-session observations in the existing price_shocks row format.
     * Caller preserves verified upstream history on overlap; never claims valuation from price alone. */
    static Map<String,Map<String,Object>> export(UsDailyHistoryStore.Batch batch, Map<String,BigDecimal> current){
        var out=new TreeMap<String,Map<String,Object>>();
        for(var e:batch.shocks().entrySet()){
            var s=e.getValue();var close=current.get(e.getKey());
            if(close==null || close.compareTo(s.close())!=0)continue;
            var row=new LinkedHashMap<String,Object>();
            row.put("close",s.close().toPlainString());row.put("one_day",s.oneDay().toPlainString());
            row.put("five_day",s.fiveDay().toPlainString());row.put("sessions",s.sessions());row.put("shock",s.shock());
            if(s.baseline()!=null){row.put("baseline_abs_median",s.baseline().toPlainString());row.put("relative_shock",s.relative());}
            out.put(e.getKey(),Map.copyOf(row));
        }
        return Map.copyOf(out);
    }
}
