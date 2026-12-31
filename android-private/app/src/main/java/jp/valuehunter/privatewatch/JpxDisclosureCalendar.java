package jp.valuehunter.privatewatch;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Complete dated TDnet listings extend a verified issuer archive without re-querying each company daily. */
final class JpxDisclosureCalendar {
    private static final String CACHE = "disclosure-days";
    private static final String ROOT = "https://www.release.tdnet.info/inbs/";
    private static final int PAGE_SIZE = 100;
    private static final int MAX_TOTAL = 3_000;
    private static final int RETAIN_DAYS = 29;
    private static final DateTimeFormatter TITLE_DATE = DateTimeFormatter.ofPattern("uuuu年M月d日", Locale.JAPAN)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern DATE = Pattern.compile("id=\"kaiji-date-1\">([^<]+)</div>");
    private static final Pattern TOTAL = Pattern.compile(
            "class=\"kaijiSum\">(\\d+)～(\\d+)件(?:&nbsp;|\\s)*/(?:&nbsp;|\\s)*全(\\d+)件</div>");
    private static final Pattern ROW = Pattern.compile(
            "<tr(?:\\s[^>]*)?>\\s*<td[^>]*kjTime\"[^>]*>[^<]*</td>\\s*"
            + "<td[^>]*kjCode\"[^>]*>\\s*([0-9A-Z]{5})\\s*</td>\\s*"
            + "<td[^>]*kjName\"[^>]*>(.*?)</td>\\s*<td[^>]*kjTitle\"[^>]*>(.*?)</td>", Pattern.DOTALL);
    private static final Pattern RETRACTED_TITLE =
            Pattern.compile("<s(?:\\s[^>]*)?>.*?</s\\s*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @FunctionalInterface
    interface PageLoader { String fetch(URI uri) throws IOException; }

    record Day(Set<String> rights, Set<String> annual, Set<String> dilution, Map<String,String> names) {
        Day(Set<String> rights, Set<String> annual, Set<String> dilution) { this(rights, annual, dilution, Map.of()); }
        Day(Set<String> rights, Set<String> annual) { this(rights, annual, Set.of()); }
    }
    private record Page(int total, int first, int last, Day day) {}

    private JpxDisclosureCalendar() {}

    static Day read(LocalDate day, PageLoader network, BooleanSupplier stopped) throws IOException {
        var rights = new HashSet<String>();
        var annual = new HashSet<String>();
        var dilution = new HashSet<String>();
        var names = new HashMap<String, String>();
        int total = -1;
        for (int page = 1; total < 0 || (page - 1) * PAGE_SIZE < total; page++) {
            if (stopped.getAsBoolean()) throw new IOException("TDnet check interrupted");
            URI url = URI.create(ROOT + String.format(Locale.ROOT, "I_list_%03d_%s.html", page,
                    day.format(DateTimeFormatter.BASIC_ISO_DATE)));
            Page parsed = page(network.fetch(url), day);
            if (parsed == null || total >= 0 && parsed.total() != total
                    || parsed.first() != (page - 1) * PAGE_SIZE + 1
                    || parsed.last() != Math.min(page * PAGE_SIZE, parsed.total())) {
                if (page == 1 && parsed != null && parsed.total() == 0) return parsed.day();
                throw new IOException("TDnet listing is incomplete");
            }
            total = parsed.total();
            rights.addAll(parsed.day().rights());
            annual.addAll(parsed.day().annual());
            dilution.addAll(parsed.day().dilution());
            names.putAll(parsed.day().names());
        }
        return new Day(Set.copyOf(rights), Set.copyOf(annual), Set.copyOf(dilution), Map.copyOf(names));
    }

    private static Page page(String html, LocalDate day) {
        var date = DATE.matcher(html);
        if (!date.find()) return null;
        try {
            if (!LocalDate.parse(date.group(1), TITLE_DATE).equals(day)) return null;
        } catch (DateTimeException invalid) {
            return null;
        }
        var count = TOTAL.matcher(html);
        if (!count.find()) {
            if (html.contains("に開示された情報") && (html.contains("開示情報はありません")
                    || html.contains("開示された情報はありません"))) {
                return new Page(0, 0, 0, new Day(Set.of(), Set.of()));
            }
            return null;
        }
        int first = Integer.parseInt(count.group(1));
        int last = Integer.parseInt(count.group(2));
        int total = Integer.parseInt(count.group(3));
        if (first < 1 || first > last || last > total || total > MAX_TOTAL) return null;
        var rights = new HashSet<String>();
        var annual = new HashSet<String>();
        var dilution = new HashSet<String>();
        var names = new HashMap<String, String>();
        var rows = ROW.matcher(html);
        int seen = 0;
        while (rows.find()) {
            seen++;
            String code = rows.group(1).substring(0, 4);
            String name = JpxIssuerArchive.visibleText(rows.group(2));
            if (!name.isEmpty() && name.length() <= 120 && name.chars().noneMatch(Character::isISOControl)) names.put(code, name);
            String title = JpxIssuerArchive.visibleText(RETRACTED_TITLE.matcher(rows.group(3)).replaceAll(""));
            if (title.isEmpty()) return null;
            if (JpxIssuerArchive.shareChange(title)) rights.add(code);
            if (JpxIssuerArchive.annualTitle(title)) annual.add(code);
            if (JpxIssuerArchive.dilutiveEvent(title)) dilution.add(code);
        }
        return seen == last - first + 1 ? new Page(total, first, last, new Day(rights, annual, dilution, names)) : null;
    }

    /** Read a bounded snapshot without network requests or rewriting the shared cache. */
    static Map<LocalDate, Day> cached(SharedPreferences state, LocalDate latest) {
        var days = new HashMap<LocalDate, Day>();
        try {
            var saved = new JSONObject(state.getString(CACHE, "{}"));
            var keys = saved.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                try {
                    LocalDate date = LocalDate.parse(key);
                    if (date.isBefore(latest.minusDays(RETAIN_DAYS)) || date.isAfter(latest)) continue;
                    var entry = saved.getJSONObject(key);
                    if (entry.optBoolean("recheck_pending")) continue;
                    var dilution = entry.optJSONArray("dilution");
                    days.put(date, new Day(codes(entry.getJSONArray("rights")), codes(entry.getJSONArray("annual")),
                            dilution == null ? null : codes(dilution), readNames(entry.optJSONObject("names"))));
                } catch (JSONException | DateTimeException invalid) {
                    // Missing or malformed dates cannot establish complete disclosure coverage.
                }
            }
        } catch (JSONException invalid) {
            return Map.of();
        }
        return Map.copyOf(days);
    }

    static Map<LocalDate, Day> refresh(SharedPreferences state, LocalDate latest, LocalDate earliest,
                                       BooleanSupplier stopped, PageLoader loader, LocalDate recheckFrom) {
        var days = new HashMap<>(cached(state, latest));
        int fetched = 0;
        int consecutiveFailures = 0;
        for (LocalDate day = latest; !day.isBefore(earliest) && !day.isBefore(latest.minusDays(RETAIN_DAYS))
                && fetched < 8 && !stopped.getAsBoolean(); day = day.minusDays(1)) {
            boolean recheck = recheckFrom != null && !day.isBefore(recheckFrom);
            if (!recheck && days.containsKey(day) && days.get(day).dilution() != null) continue;
            fetched++;
            try {
                var verified = read(day, loader, stopped);
                if (stopped.getAsBoolean()) break;
                days.put(day, verified);
                saveDay(state, day, latest, verified, "");
                consecutiveFailures = 0;
            } catch (IOException | IllegalArgumentException error) {
                if (stopped.getAsBoolean()) break;
                days.remove(day);
                String failure = error instanceof JpxIssuerArchive.HttpFailure http
                        ? (http.status == 404 ? "http_404_unconfirmed" : "http_" + http.status)
                        : error.getClass().getSimpleName();
                saveDay(state, day, latest, null, failure);
                if (++consecutiveFailures >= 2 || error instanceof JpxIssuerArchive.HttpFailure http
                        && (http.status == 429 || http.status == 503)) break;
            }
        }
        return Map.copyOf(days);
    }

    private static synchronized void saveDay(SharedPreferences state, LocalDate day, LocalDate latest,
                                             Day result, String failure) {
        JSONObject saved;
        try { saved = new JSONObject(state.getString(CACHE, "{}")); }
        catch (JSONException invalid) { saved = new JSONObject(); }
        try {
            var key = day.toString();
            if (result == null) {
                var old = saved.optJSONObject(key);
                if (old == null) old = new JSONObject();
                saved.put(key, old.put("recheck_pending", true).put("last_check", failure));
            } else {
                saved.put(key, new JSONObject().put("rights", new JSONArray(result.rights()))
                        .put("annual", new JSONArray(result.annual())).put("names", new JSONObject(result.names()))
                        .put("dilution", result.dilution() == null ? JSONObject.NULL : new JSONArray(result.dilution()))
                        .put("verified_at", java.time.Instant.now().toString()));
            }
            var cutoff = latest.minusDays(RETAIN_DAYS).toString();
            for (var keys = saved.keys(); keys.hasNext();) if (keys.next().compareTo(cutoff) < 0) keys.remove();
            state.edit().putString(CACHE, saved.toString()).apply();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static JSONObject diagnostics(SharedPreferences state) throws JSONException {
        var days = new JSONObject(state.getString(CACHE, "{}"));
        var statuses = new JSONObject();
        for (var keys = days.keys(); keys.hasNext();) {
            String date = keys.next();
            var day = days.optJSONObject(date);
            if (day == null) continue;
            statuses.put(date, new JSONObject().put("state", day.optBoolean("recheck_pending") ? "unconfirmed" : "saved")
                    .put("last_check", day.optString("last_check")).put("verified_at", day.optString("verified_at"))
                    .put("previously_saved", day.has("rights")));
        }
        return statuses;
    }

    private static Map<String,String> readNames(JSONObject values) {
        if (values == null) return Map.of();
        var names = new HashMap<String,String>();
        values.keys().forEachRemaining(key -> names.put(key, values.optString(key, "")));
        return Map.copyOf(names);
    }

    private static Set<String> codes(JSONArray values) throws JSONException {
        var result = new HashSet<String>();
        for (int i = 0; i < values.length(); i++) {
            String code = values.getString(i);
            if (!code.matches("[0-9A-Z]{4}")) throw new JSONException("Invalid TDnet security code");
            result.add(code);
        }
        return Set.copyOf(result);
    }
}
