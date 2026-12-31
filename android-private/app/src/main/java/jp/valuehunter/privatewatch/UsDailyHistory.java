package jp.valuehunter.privatewatch;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

/** Pure calculation; callers must establish issuer identity and corporate-action coverage. */
final class UsDailyHistory {
    record Bar(LocalDate day, BigDecimal close, String source) {}
    record Shock(BigDecimal close, BigDecimal oneDay, BigDecimal fiveDay,
                 int sessions, BigDecimal baseline, boolean relative, boolean shock) {}
    static Shock calculate(List<LocalDate> sessions, Map<LocalDate,Bar> bars,
                           String source, LocalDate verifiedActionsThrough,
                           LocalDate verifiedActionsFrom, Set<LocalDate> splits) {
        if (sessions.size() < 6 || source == null || source.trim().isEmpty()
                || verifiedActionsFrom == null || verifiedActionsThrough == null || splits == null) return null;
        var window = sessions.subList(Math.max(0,sessions.size()-21),sessions.size());
        var first = window.get(0); var last = window.get(window.size()-1);
        if (first.isBefore(verifiedActionsFrom) || last.isAfter(verifiedActionsThrough)) return null;
        if (splits.stream().anyMatch(d -> !d.isBefore(first) && !d.isAfter(last))) return null;
        var prices = new ArrayList<BigDecimal>();
        LocalDate previous = null;
        for (var day : window) {
            if (previous != null && !day.isAfter(previous)) return null;
            var bar = bars.get(day);
            if (bar == null || !day.equals(bar.day()) || !source.equals(bar.source())
                    || bar.close() == null || bar.close().signum() <= 0) return null;
            prices.add(bar.close()); previous = day;
        }
        int n=prices.size(); var close=prices.get(n-1);
        var one=change(close,prices.get(n-2)); var five=change(close,prices.get(n-6));
        BigDecimal baseline=null; boolean relative=false;
        if(n==21){
            var changes=new ArrayList<BigDecimal>();
            for(int i=1;i<20;i++) changes.add(change(prices.get(i),prices.get(i-1)).abs());
            Collections.sort(changes); baseline=changes.get(9);
            relative=one.compareTo(baseline.multiply(BigDecimal.valueOf(5)).max(new BigDecimal("0.04")).negate())<=0;
        }
        return new Shock(close,one,five,n,baseline,relative,relative || one.compareTo(new BigDecimal("-0.08"))<=0 || five.compareTo(new BigDecimal("-0.15"))<=0);
    }
    private static BigDecimal change(BigDecimal now, BigDecimal before){
        return now.divide(before,MathContext.DECIMAL128).subtract(BigDecimal.ONE);
    }
}
