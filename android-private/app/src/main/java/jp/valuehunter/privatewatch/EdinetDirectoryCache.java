package jp.valuehunter.privatewatch;

import android.content.Context;
import android.util.AtomicFile;
import org.json.JSONObject;
import org.json.JSONException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Resumable daily directory acquisition. A historical cache is not proof of current publication status. */
final class EdinetDirectoryCache {
    private static final int LIMIT = 16 * 1024 * 1024;
    private static final int MAX_DAYS = 500;
    private static final long TOTAL_LIMIT = 256L * 1024 * 1024;
    private final File directory;

    interface Loader {
        JSONObject load(LocalDate day) throws IOException, JSONException;
    }

    record Progress(int required, int present, int fetched, boolean complete) {}

    EdinetDirectoryCache(Context context) {
        this.directory = new File(context.getNoBackupFilesDir(), "edinet-directory-v1");
    }

    private AtomicFile file(LocalDate day) {
        return new AtomicFile(new File(directory, day.toString() + ".json"));
    }

    private JSONObject readStored(LocalDate day) throws IOException, JSONException {
        try (var in = file(day).openRead()) {
            return new JSONObject(new String(EdinetClient.boundedRead(in, LIMIT), StandardCharsets.UTF_8));
        }
    }

    private static JSONObject payload(JSONObject stored) throws JSONException {
        return stored.has("vhDirectoryPayload") ? stored.getJSONObject("vhDirectoryPayload") : stored;
    }

    private JSONObject readRaw(LocalDate day) throws IOException, JSONException {
        return payload(readStored(day));
    }

    static boolean timestampFresh(long checkedAt, long now, long maxAgeMillis) {
        return checkedAt > 0 && now >= checkedAt && maxAgeMillis > 0
                && now - checkedAt < maxAgeMillis;
    }

    synchronized long validatedAt(LocalDate day) {
        try {
            var stored = readStored(day);
            if (!stored.has("vhDirectoryPayload")) return 0;
            EdinetAnnualDirectory.parse(payload(stored), day);
            return Math.max(0L, stored.optLong("vhValidatedAtMillis", 0L));
        } catch (IOException | JSONException | RuntimeException invalid) {
            return 0;
        }
    }

    JSONObject load(LocalDate day) {
        try {
            var result = readRaw(day);
            EdinetAnnualDirectory.parse(result, day);
            return result;
        } catch (IOException | JSONException | RuntimeException unavailable) {
            return null;
        }
    }

    void save(LocalDate day, JSONObject data) throws IOException, JSONException {
        EdinetAnnualDirectory.parse(data, day);
        var stored = new JSONObject();
        stored.put("vhDirectoryPayload", data);
        stored.put("vhValidatedAtMillis", System.currentTimeMillis());
        byte[] bytes = stored.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LIMIT) throw new IOException("EDINET directory exceeds cache limit");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new IOException("Cannot create EDINET directory cache");
        var target = file(day);
        requireSpace(directory, bytes.length, TOTAL_LIMIT);
        var out = target.startWrite();
        try {
            out.write(bytes);
            target.finishWrite(out);
        } catch (IOException | RuntimeException failure) {
            target.failWrite(out);
            throw failure;
        }
    }

    static void requireSpace(File directory, long incoming, long limit) throws IOException {
        if (incoming < 0 || limit < 0 || incoming > limit) throw new IOException("EDINET cache capacity exceeded");
        File[] entries = directory.listFiles();
        if (entries == null) throw new IOException("Cannot inspect EDINET cache capacity");
        long remaining = limit - incoming;
        for (File entry : entries) {
            if (!entry.isFile()) continue;
            long size = entry.length();
            if (size > remaining) throw new IOException("EDINET cache capacity exceeded");
            remaining -= size;
        }
    }

    // Delete only recognized daily cache files strictly older than the active window.
    // AtomicFile.delete also clears its recovery files.
    synchronized void pruneBefore(LocalDate first, BooleanSupplier stopped) {
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File entry : files) {
            if (stopped.getAsBoolean()) return;
            String name = entry.getName();
            if (!name.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}\\.json(?:\\.bak|\\.new)?")) continue;
            try {
                LocalDate day = LocalDate.parse(name.substring(0,10));
                if (day.isBefore(first)) file(day).delete();
            } catch (java.time.format.DateTimeParseException invalid) {
                // Unrecognized files are never removed.
            }
        }
    }

    static List<LocalDate> days(LocalDate first, LocalDate last) {
        long count = java.time.temporal.ChronoUnit.DAYS.between(first, last) + 1;
        if (count <= 0 || count > MAX_DAYS) throw new IllegalArgumentException("Invalid EDINET directory interval");
        var result = new ArrayList<LocalDate>();
        for (var day = last; !day.isBefore(first); day = day.minusDays(1)) result.add(day);
        return List.copyOf(result);
    }

    synchronized Progress advance(LocalDate first, LocalDate last, int budget, Loader loader,
                                  BooleanSupplier stopped) throws IOException, JSONException {
        return advance(first,last,budget,loader,stopped,() -> false);
    }

    synchronized Progress advance(LocalDate first, LocalDate last, int budget, Loader loader,
                                  BooleanSupplier stopped, BooleanSupplier timeExhausted)
            throws IOException, JSONException {
        if (budget < 0 || budget > 30) throw new IllegalArgumentException("Invalid EDINET request budget");
        var days = days(first, last);
        pruneBefore(first, stopped);
        int present = 0, fetched = 0;
        for (var day : days) {
            if (stopped.getAsBoolean()) return new Progress(days.size(), present, fetched, false);
            // Full validation is deferred to filings(), before any selection.
            // Include AtomicFile recovery state; a corrupt file is repaired there.
            File base = file(day).getBaseFile();
            if (base.isFile() || new File(base.getPath() + ".bak").isFile()) {
                present++;
                continue;
            }
            if (fetched >= budget || timeExhausted.getAsBoolean()) continue;
            var data = loader.load(day);
            if (stopped.getAsBoolean()) return new Progress(days.size(), present, fetched, false);
            save(day, data);
            fetched++;
            present++;
        }
        return new Progress(days.size(), present, fetched, present == days.size());
    }

    // All days must exist before selecting a report; an incomplete index could hide a correction.
    synchronized List<EdinetAnnualDirectory.Filing> filings(LocalDate first, LocalDate last,
                                                            BooleanSupplier stopped)
            throws IOException, JSONException {
        var found = new ArrayList<EdinetAnnualDirectory.Filing>();
        for (var day : days(first, last)) {
            if (stopped.getAsBoolean()) throw new IOException("EDINET index interrupted");
            List<EdinetAnnualDirectory.Filing> daily;
            try {
                // Parsing also validates metadata, row count and annual document IDs.
                // Avoid repeating that validation and allocating the same filing list twice.
                daily = EdinetAnnualDirectory.parse(readRaw(day), day);
            } catch (IOException | JSONException | RuntimeException unavailable) {
                if (stopped.getAsBoolean()) throw new IOException("EDINET index interrupted", unavailable);
                file(day).delete(); // force reacquisition on the next bounded pass
                throw new IOException("EDINET index incomplete", unavailable);
            }
            if (stopped.getAsBoolean()) throw new IOException("EDINET index interrupted");
            found.addAll(daily);
            if (found.size() > 50000) throw new IOException("EDINET annual index exceeds limit");
        }
        return List.copyOf(found);
    }

    // Refresh a specific historical date before relying on its current status.
    synchronized void revalidate(LocalDate day, Loader loader) throws IOException, JSONException {
        save(day, loader.load(day));
    }
}
