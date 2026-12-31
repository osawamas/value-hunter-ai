package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

/** Raw pages are a staged download, independent of the listing-verified history. */
final class UsCloseProgress {
    static final String DIRECTORY = "us-close-progress-v2";
    static final int LIMIT = 8 * 1024 * 1024;
    static final String DAILY_V1 = "us-dolt-daily-progress.json";
    static final String HISTORY_V1 = "us-dolt-history-progress.json";

    static String file(LocalDate day, String revision) {
        if (!revision.matches("[0-9a-v]{32}")) throw new IllegalArgumentException("Invalid Dolt revision");
        return "dolt-" + day + "-" + revision + ".json";
    }

    static JSONObject encode(LocalDate day, UsDoltCloses.Progress progress, long now) throws JSONException {
        var rows = progress.closes();
        return new JSONObject().put("version", 2).put("source", UsDoltCloses.SOURCE).put("day", day.toString())
                .put("revision", progress.revision()).put("total", progress.total()).put("updated_at_ms", now)
                .put("cursor", cursor(rows)).put("closes", rows)
                .put("sha256", hash(day, progress.revision(), progress.total(), rows, now));
    }

    static UsDoltCloses.Progress decode(JSONObject saved, LocalDate day, String revision, int total, boolean legacy)
            throws JSONException {
        if (saved == null || !day.toString().equals(saved.optString("day"))
                || !revision.equals(saved.optString("revision")) || saved.optInt("total", -1) != total) return null;
        var rows = saved.getJSONArray("closes");
        if (total < 1 || total > 50_000 || rows.length() == 0 || rows.length() > total)
            throw new JSONException("Invalid quote checkpoint count");
        var at = saved.optLong(legacy ? "pinned_at" : "updated_at_ms");
        if (at <= 0 || !legacy && (saved.optInt("version") != 2 || !UsDoltCloses.SOURCE.equals(saved.optString("source"))
                || !cursor(rows).equals(saved.optString("cursor")))) throw new JSONException("Invalid quote checkpoint metadata");
        String expected = legacy ? digest(revision + "\n" + total + "\n" + rows)
                : hash(day, revision, total, rows, at);
        if (!expected.equals(saved.optString("sha256"))) throw new JSONException("Invalid quote checkpoint digest");
        String last = "";
        for (int index = 0; index < rows.length(); index++) {
            var row = rows.getJSONObject(index);
            String symbol = row.getString("symbol");
            double price = row.getDouble("close_usd");
            if (!symbol.matches("[A-Z0-9.$+^=/_-]{1,24}") || symbol.compareTo(last) <= 0
                    || !Double.isFinite(price) || price <= 0) throw new JSONException("Invalid quote checkpoint row");
            last = symbol;
        }
        return new UsDoltCloses.Progress(revision, total, rows);
    }

    private static String cursor(JSONArray rows) throws JSONException {
        return rows.length() == 0 ? "" : rows.getJSONObject(rows.length() - 1).getString("symbol");
    }

    private static String hash(LocalDate day, String revision, int total, JSONArray rows, long now) {
        return digest("2\n" + UsDoltCloses.SOURCE + "\n" + day + "\n" + revision + "\n" + total + "\n" + now + "\n" + rows);
    }

    private static String digest(String payload) {
        return UsReferenceAlerts.sha256(payload.getBytes(StandardCharsets.UTF_8));
    }
}
