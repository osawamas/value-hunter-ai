package jp.valuehunter.privatewatch;

import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Keeps source evidence independently of the quote hash and the in-flight evaluation. */
final class UsSecEvidenceStore {
    private static final String DIRECTORY = "us-sec-evidence-v1";
    static final int MAX_BYTES = 32 * 1024 * 1024;
    static final int RETAIN_DAYS = 8;
    private final File directory;

    UsSecEvidenceStore(File root) throws IOException {
        directory = new File(root, DIRECTORY);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new IOException("Could not create SEC evidence store");
    }

    static JSONObject snapshot(JSONObject scan, LocalDate day) throws JSONException {
        var date = UsDeviceFinancials.reuseFrom(scan, day);
        if (date == null || !date.equals(day) || scan.getJSONArray("results").length() == 0) return null;
        var rows = scan.getJSONArray("results");
        return new JSONObject().put("schema", "sec-issuer-evidence-v1").put("day", day.toString())
                .put("full_refresh_day", scan.getString("full_refresh_day"))
                .put("evidence_version", scan.optInt("meter_evidence_version"))
                .put("saved_at_utc", Instant.now().toString()).put("results", rows)
                .put("targets", new JSONArray()).put("cursor", 0).put("reused", rows.length())
                .put("fetch_holds", scan.optJSONObject("fetch_holds"));
    }

    void preserve(JSONObject scan, LocalDate target) throws IOException, JSONException {
        if (scan == null) return;
        LocalDate day;
        try { day = LocalDate.parse(scan.optString("day")); }
        catch (java.time.DateTimeException invalid) { return; }
        var value = snapshot(scan, day);
        if (value == null) return;
        var name = "facts-" + day + ".json";
        var old = read(name);
        if (old == null || old.optInt("evidence_version") != value.optInt("evidence_version")
                || old.optInt("reused") <= value.getInt("reused")) {
            UsDailyWorker.writeSnapshot(new AtomicFile(new File(directory, name)), value);
        }
        var cutoff = target.minusDays(RETAIN_DAYS).toString();
        var files = directory.listFiles((dir, item) -> item.matches("(facts|filings)-[0-9]{4}-[0-9]{2}-[0-9]{2}\\.json"));
        if (files != null) for (var file : files) {
            var date = file.getName().substring(file.getName().indexOf('-') + 1, file.getName().length() - 5);
            if (date.compareTo(cutoff) < 0) new AtomicFile(file).delete();
        }
    }

    List<JSONObject> retained(LocalDate target) {
        var candidates = new ArrayList<JSONObject>();
        for (int offset = 0; offset < UsDeviceFinancials.FULL_REFRESH_DAYS; offset++) {
            var day = target.minusDays(offset);
            var saved = read("facts-" + day + ".json");
            if (saved == null || !"sec-issuer-evidence-v1".equals(saved.optString("schema"))
                    || !day.equals(UsDeviceFinancials.reuseFrom(saved, target))) continue;
            candidates.add(saved);
            // Hold at most the latest and the most populated eligible snapshot in memory.
            if (candidates.size() > 2) {
                if (candidates.get(1).optInt("reused") < saved.optInt("reused")) candidates.remove(1);
                else candidates.remove(2);
            }
        }
        return List.copyOf(candidates);
    }

    void storeIndex(LocalDate day, Set<Integer> issuers, Instant now) throws IOException, JSONException {
        if (issuers.isEmpty()) throw new JSONException("Cannot cache an incomplete SEC filing day");
        var saved = new JSONObject().put("day", day.toString()).put("verified_at", now.toString())
                .put("issuers", new JSONArray(new java.util.TreeSet<>(issuers)));
        UsDailyWorker.writeSnapshot(new AtomicFile(new File(directory, "filings-" + day + ".json")), saved);
    }

    Set<Integer> index(LocalDate day, Instant now) {
        var value = read("filings-" + day + ".json");
        if (value == null || !day.toString().equals(value.optString("day"))) return null;
        try {
            var checked = Instant.parse(value.getString("verified_at"));
            if (checked.isAfter(now) || checked.isBefore(now.minusSeconds(6 * 3600))) return null;
            var codes = value.getJSONArray("issuers");
            var issuers = new HashSet<Integer>();
            for (int i = 0; i < codes.length(); i++) {
                int cik = codes.getInt(i);
                if (cik <= 0 || !issuers.add(cik)) return null;
            }
            return issuers.isEmpty() ? null : Set.copyOf(issuers);
        } catch (JSONException | java.time.DateTimeException invalid) {
            return null;
        }
    }

    static Set<Integer> changes(LocalDate since, LocalDate until, Map<LocalDate, Set<Integer>> days) {
        var changes = new HashSet<Integer>();
        for (var day = since; !day.isAfter(until); day = day.plusDays(1)) {
            if (!filingWeekday(day)) continue;
            var issuers = days.get(day);
            if (issuers == null || issuers.isEmpty()) return null;
            changes.addAll(issuers);
        }
        return Set.copyOf(changes);
    }

    static boolean filingWeekday(LocalDate day) {
        return day.getDayOfWeek() != java.time.DayOfWeek.SATURDAY && day.getDayOfWeek() != java.time.DayOfWeek.SUNDAY;
    }

    private JSONObject read(String name) {
        try { return DevelopmentDiagnostics.read(directory, name, MAX_BYTES); }
        catch (IOException | JSONException unavailable) { return null; }
    }
}
