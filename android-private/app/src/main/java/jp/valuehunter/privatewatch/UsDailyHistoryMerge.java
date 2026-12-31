package jp.valuehunter.privatewatch;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.*;

/** Merge only price exploration rows, never replace independently verified valuation evidence. */
final class UsDailyHistoryMerge {
    record Result(Map<String,Object> data, int added) {}
    static Result merge(LocalDate day, boolean benchmarkVerified, Map<String,Object> upstream,
                        Map<String,Map<String,Object>> local, Map<String,BigDecimal> closes) {
        Objects.requireNonNull(day);
        boolean sameDay=day.toString().equals(upstream.get("date")) && "IWV".equals(upstream.get("benchmark"));
        if(!benchmarkVerified) return new Result(Map.copyOf(upstream),0);
        var out=new LinkedHashMap<String,Object>();
        if(sameDay) out.putAll(upstream);
        else {out.put("date",day.toString());out.put("benchmark","IWV");}
        var rows=new TreeMap<String,Object>();
        Object existing=out.get("price_shocks");
        if(existing instanceof Map<?,?> map) for(var e:map.entrySet()) {
            if(e.getKey() instanceof String key && e.getValue()!=null) rows.put(key,e.getValue());
        } else if(existing!=null) return new Result(Map.copyOf(upstream),0);
        int added=0;
        for(var e:local.entrySet()){
            if(rows.containsKey(e.getKey()))continue;
            var close=closes.get(e.getKey());var row=e.getValue();
            if(close==null||close.signum()<=0||row==null)continue;
            try {
                if(close.compareTo(new BigDecimal(String.valueOf(row.get("close"))))!=0)continue;
                if(!(row.get("shock") instanceof Boolean)||!(row.get("sessions") instanceof Integer n)||n<6||n>21)continue;
            } catch(NumberFormatException invalid){continue;}
            rows.put(e.getKey(),Map.copyOf(row));added++;
        }
        if(added==0)return new Result(Map.copyOf(upstream),0);
        out.put("price_shocks",Map.copyOf(rows));
        return new Result(Map.copyOf(out),added);
    }
}
