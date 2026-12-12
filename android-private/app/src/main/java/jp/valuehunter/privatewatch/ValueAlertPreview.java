package jp.valuehunter.privatewatch;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.function.Function;
import java.util.Map;

final class ValueAlertPreview {
    static final String SETTINGS = "value_alert_thresholds";
    static final String LIVE = "value_alert_live";

    enum Market {
        JPX("東証", "value_alert_preview_jpx"), US("米国株", "value_alert_preview_us");
        final String label;
        final String key;
        Market(String label, String key) {
            this.label = label;
            this.key = key;
        }
        LocalDate expectedPrior(LocalDate day) {
            return this == JPX ? JpxTradingDays.onOrBefore(day.minusDays(1)) : UsPriceOnlyBudget.previousSession(day);
        }
    }

    record Row(ValueAlertMeter.Score score, int shares, String name) {
        Row(ValueAlertMeter.Score score, int shares) { this(score, shares, ""); }
    }
    record Session(LocalDate day, String source, Map<String, Row> rows) {}
    record History(Session latest, Session previous) {}
    record Entry(String code, int shares, int level, int points, String name, String evidence) {
        Entry(String code, int shares, int level, int points) { this(code, shares, level, points, "", ""); }
        String key() { return receiptKey(code, level); }
        String summary() {
            return code + (name.isEmpty() ? "" : " (" + name + ")") + " · " + shares + "株 · "
                    + ValueAlertMeter.LABELS.get(level) + " · " + points + "点"
                    + (evidence.isEmpty() ? "" : " · " + evidence);
        }
    }

    // Discovery is separate from a verified price-session promotion.
    // Missing previous evidence must not hide a currently verified candidate.
    static Map<String, Entry> discoveries(SharedPreferences state, LocalDate day, String source,
            JSONObject rows, Session prior, Set<String> sent, Function<String,String> verifiedCode)
            throws JSONException {
        var current = session(day, source, rows);
        if (current == null) return Map.of();
        var thresholds = ValueAlertMeter.Thresholds.read(state.getString(SETTINGS, ""));
        var found = new java.util.ArrayList<Entry>();
        for (var candidate : current.rows().entrySet()) {
            var row = candidate.getValue();
            String code = verifiedCode.apply(candidate.getKey());
            if (code == null || row.shares() == 0 || sent.contains(code)) continue;
            var before = prior == null ? null : prior.rows().get(candidate.getKey());
            int level = discoveryLevel(before, row, thresholds);
            if (level == 0) continue;
            boolean delivered = false;
            for (int rank = level; rank <= 3; rank++) delivered |= sent.contains(receiptKey(code,rank));
            if (!delivered) found.add(new Entry(code,row.shares(),level,row.score().points(),row.name(),row.score().evidence()));
        }
        found.sort(java.util.Comparator.comparingInt(Entry::shares).reversed()
            .thenComparing(java.util.Comparator.comparingInt(Entry::level).reversed()).thenComparing(Entry::code));
        var result = new LinkedHashMap<String,Entry>();
        for (var entry : found) result.put(entry.key(),entry);
        return result;
    }

    static String discoveryDiagnostics(SharedPreferences state, LocalDate day, String source,
            JSONObject rows, Session prior, Set<String> sent, Function<String,String> verifiedCode)
            throws JSONException {
        var current = session(day, source, rows);
        if (current == null) return "割安度の保存形式を確認できず";
        var thresholds = ValueAlertMeter.Thresholds.read(state.getString(SETTINGS, ""));
        int identity=0, budget=0, evidence=0, below=0, unchanged=0, delivered=0;
        int[] eligible=new int[4];
        for (var candidate:current.rows().entrySet()) {
            var row=candidate.getValue();
            String code=verifiedCode.apply(candidate.getKey());
            if(code==null){identity++;continue;}
            if(row.shares()==0){budget++;continue;}
            if(row.score().confirmed()==0){evidence++;continue;}
            int level=row.score().level(thresholds);
            if(level==0){below++;continue;}
            eligible[level]++;
            var before=prior==null?null:prior.rows().get(candidate.getKey());
            if(discoveryLevel(before,row,thresholds)==0){unchanged++;continue;}
            boolean already=sent.contains(code);
            for(int rank=level;rank<=3;rank++) already |= sent.contains(receiptKey(code,rank));
            if(already) delivered++;
        }
        return "割安度の判定内訳 "+current.rows().size()+"銘柄 · 割安 "+eligible[1]
            +" · かなり割安 "+eligible[2]+" · 超割安 "+eligible[3]
            +" · 銘柄照合不可 "+identity+" · 予算外 "+budget+" · 根拠不足 "+evidence
            +" · 閾値未満 "+below+" · 前日から段階不変 "+unchanged+" · 通知済 "+delivered;
    }

    static int discoveryLevel(Row before, Row current, ValueAlertMeter.Thresholds thresholds) {
        if (current.shares() == 0 || current.score().confirmed() == 0) return 0;
        return before == null ? current.score().level(thresholds) : promotion(before,current,thresholds);
    }

    private static String receiptKey(String code, int level) { return "meter:" + level + ":" + code; }

    static Map<String, Entry> entries(SharedPreferences state, Market market, LocalDate day, String source,
                                      JSONObject rows, Set<String> sent, Function<String, String> verifiedCode) throws JSONException {
        var history = history(state, market);
        var prior = history.latest();
        if (prior != null && day.equals(prior.day())) prior = history.previous();
        return entries(state, market, day, source, rows, prior, sent, verifiedCode);
    }

    static Map<String, Entry> entries(SharedPreferences state, Market market, LocalDate day, String source,
                                      JSONObject rows, Session prior, Set<String> sent,
                                      Function<String, String> verifiedCode) throws JSONException {
        if (prior == null || !source.equals(prior.source()) || !prior.day().equals(market.expectedPrior(day))) {
            return Map.of();
        }
        var current = session(day, source, rows);
        if (current == null) return Map.of();
        var thresholds = ValueAlertMeter.Thresholds.read(state.getString(SETTINGS, ""));
        var entries = new java.util.ArrayList<Entry>();
        for (var candidate : current.rows().entrySet()) {
            var identity = candidate.getKey();
            var row = candidate.getValue();
            var before = prior.rows().get(identity);
            if (before == null || row.shares() == 0) continue;
            // Match the stored identity across sessions before choosing the notification symbol.
            String code = verifiedCode.apply(identity);
            if (code == null) continue;
            int level = promotion(before, row, thresholds);
            if (level == 0 || sent.contains(code)) continue;
            boolean alreadySent = false;
            for (int rank = level; rank <= 3; rank++) alreadySent |= sent.contains(receiptKey(code, rank));
            if (!alreadySent) entries.add(new Entry(code, row.shares(), level, row.score().points(), row.name(), row.score().evidence()));
        }
        entries.sort(java.util.Comparator.comparingInt(Entry::shares).reversed()
                .thenComparing(java.util.Comparator.comparingInt(Entry::level).reversed()).thenComparing(Entry::code));
        var ordered = new LinkedHashMap<String, Entry>();
        for (var entry : entries) ordered.put(entry.key(), entry);
        return ordered;
    }

    static Set<String> previouslyNotified(Set<String> sent) {
        var codes = new java.util.HashSet<>(sent);
        for (var key : sent) {
            if (key.startsWith("meter:") && key.length() > 8) codes.add(key.substring(8));
        }
        return codes;
    }

    static String title(String market, Map<String, Entry> entries) {
        int[] levels = new int[4];
        for (var entry : entries.values()) levels[entry.level()]++;
        var details = new java.util.StringJoiner(" / ");
        for (int level = 1; level < levels.length; level++) {
            if (levels[level] == entries.size() && levels[level] > 0)
                return market + " · " + ValueAlertMeter.LABELS.get(level)
                        + " · 割安度の新規・昇格 " + entries.size() + "銘柄";
            if (levels[level] > 0) details.add(ValueAlertMeter.LABELS.get(level) + " " + levels[level]);
        }
        return market + " · 割安度の新規・昇格 " + entries.size() + "銘柄 · " + details;
    }

    private static int promotion(Row prior, Row current, ValueAlertMeter.Thresholds thresholds) {
        var priorScore = prior.shares() == 0 ? new ValueAlertMeter.Score(0, 0, 0) : prior.score();
        return ValueAlertMeter.promotion(priorScore, current.score(), thresholds);
    }

    static void save(SharedPreferences state, SharedPreferences.Editor edit, Market market,
                     LocalDate day, String source, JSONObject rows) throws JSONException {
        save(state, edit, market, day, source, rows, null);
    }

    static void save(SharedPreferences state, SharedPreferences.Editor edit, Market market, LocalDate day,
                     String source, JSONObject rows, JSONObject verifiedPriorRows) throws JSONException {
        var saved = read(state, market);
        var latest = saved.optJSONObject("latest");
        var version = snapshot(day, source, rows);
        if (latest != null) {
            try {
                LocalDate oldDay = LocalDate.parse(latest.getString("day"));
                if (latest.getString("source").isBlank()) throw new JSONException("Missing meter source");
                latest.getJSONObject("rows");
                if (oldDay.isAfter(day)) return;
                if (oldDay.isBefore(day)) saved.put("previous", latest);
            } catch (JSONException | java.time.DateTimeException invalid) {
                // Replace invalid metadata while retaining any separately stored previous session.
            }
        }
        if (verifiedPriorRows != null) {
            var priorDay = market.expectedPrior(day);
            if (priorDay != null) saved.put("previous", snapshot(priorDay, source, verifiedPriorRows));
        }
        edit.putString(market.key, saved.put("latest", version).toString());
    }

    static Session session(LocalDate day, String source, JSONObject rows) throws JSONException {
        return decode(snapshot(day, source, rows));
    }

    private static JSONObject snapshot(LocalDate day, String source, JSONObject rows) throws JSONException {
        return new JSONObject().put("day", day.toString()).put("source", source).put("rows", rows);
    }

    static JSONArray encode(ValueAlertMeter.Score score, int shares) {
        return encode(score, shares, "");
    }

    static JSONArray encode(ValueAlertMeter.Score score, int shares, String name) {
        return score.encode(shares, name);
    }

    static History history(SharedPreferences state, Market market) {
        var snapshot = read(state, market);
        return new History(decode(snapshot.optJSONObject("latest")), decode(snapshot.optJSONObject("previous")));
    }

    static String summary(Market market, History history, ValueAlertMeter.Thresholds thresholds) {
        var latest = history.latest();
        if (latest == null || latest.rows().isEmpty()) return market.label + " · 財務付きの判定データ待ち";
        var previous = history.previous();
        boolean comparable = previous != null && latest.source().equals(previous.source())
                && previous.day().equals(market.expectedPrior(latest.day()));
        int[][] current = new int[2][4];
        int[][] changes = new int[2][4];
        int comparableRows = 0;
        for (var entry : latest.rows().entrySet()) {
            var row = entry.getValue();
            if (row.shares() == 0) continue;
            int lot = row.shares() == 100 ? 0 : 1;
            current[lot][row.score().level(thresholds)]++;
            var prior = comparable ? previous.rows().get(entry.getKey()) : null;
            if (prior != null) {
                comparableRows++;
                changes[lot][promotion(prior, row, thresholds)]++;
            }
        }
        var text = new StringBuilder(market.label).append(" · ").append(latest.day())
                .append("\n100株枠 ").append(counts(current[0]))
                .append("\n1株枠（参考） ").append(counts(current[1]));
        if (!comparable || comparableRows == 0) return text.append("\n新規・昇格の試算は前取引日の照合待ち").toString();
        return text.append("\n新規・昇格の試算（比較可能 ").append(comparableRows).append("銘柄）")
                .append("\n100株枠 ").append(counts(changes[0]))
                .append("\n1株枠（参考） ").append(counts(changes[1])).toString();
    }

    private static String counts(int[] levels) {
        return "割安 " + levels[1] + " · かなり割安 " + levels[2] + " · 超割安 " + levels[3];
    }

    private static JSONObject read(SharedPreferences state, Market market) {
        try {
            return new JSONObject(state.getString(market.key, "{}"));
        } catch (JSONException invalid) {
            return new JSONObject();
        }
    }

    private static Session decode(JSONObject object) {
        if (object == null) return null;
        try {
            var day = LocalDate.parse(object.getString("day"));
            var source = object.getString("source");
            var data = object.getJSONObject("rows");
            var rows = new HashMap<String, Row>();
            var keys = data.keys();
            while (keys.hasNext()) {
                var key = keys.next();
                var values = data.optJSONArray(key);
                if (values == null || values.length() != 4 && values.length() != 6) continue;
                int points = values.optInt(0, -1);
                int cap = values.optInt(1, -1);
                int confirmed = values.optInt(2, -1);
                int shares = values.optInt(3, -1);
                if (points < 0 || points > 100 || cap < 0 || cap > 3 || confirmed < 0 || confirmed > 6
                        || (shares != 0 && shares != 1 && shares != 100)) continue;
                rows.put(key, new Row(new ValueAlertMeter.Score(points, cap, confirmed, values.optString(4, "")), shares, values.optString(5, "")));
            }
            return new Session(day, source, Map.copyOf(rows));
        } catch (JSONException | java.time.DateTimeException invalid) {
            return null;
        }
    }
}
