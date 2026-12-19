package jp.valuehunter.privatewatch;

import android.content.Context;
import android.util.AtomicFile;
import org.json.JSONObject;
import org.json.JSONException;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

/** Document-keyed cache of extracted evidence. Never establishes current filing eligibility. */
final class EdinetEvidenceCache {
    private static final int VERSION = 3;
    private static final int LIMIT = 8192;
    private static final long TOTAL_LIMIT = 64L * 1024 * 1024;
    private final File directory;

    EdinetEvidenceCache(Context context) {
        this(new File(context.getNoBackupFilesDir(), "edinet-evidence-v1"));
    }

    EdinetEvidenceCache(File directory) {
        this.directory = directory;
    }

    private AtomicFile file(EdinetAnnualDirectory.Filing filing) {
        if (filing == null || !filing.documentId().matches("[A-Z0-9]{8}"))
            throw new IllegalArgumentException("Invalid EDINET document identity");
        return new AtomicFile(new File(directory, filing.documentId() + ".json"));
    }

    synchronized EdinetCsvFacts.Facts load(EdinetAnnualDirectory.Filing filing) {
        if (!eligible(filing)) return null;
        try (var in = file(filing).openRead()) {
            return decode(new JSONObject(new String(EdinetClient.boundedRead(in, LIMIT),
                    StandardCharsets.UTF_8)), filing);
        } catch (IOException | JSONException | IllegalArgumentException invalid) {
            return null;
        }
    }

    synchronized void invalidate(EdinetAnnualDirectory.Filing filing) {
        invalidateDocument(filing.documentId());
    }

    synchronized void invalidateDocument(String documentId) {
        if (documentId == null || !documentId.matches("[A-Z0-9]{8}"))
            throw new IllegalArgumentException("Invalid EDINET document identity");
        new AtomicFile(new File(directory, documentId + ".json")).delete();
    }

    // Only prune after the entire active directory has been validated.
    synchronized void pruneOutside(java.util.Set<String> activeIds,
                                   java.util.function.BooleanSupplier stopped) {
        if (activeIds.isEmpty()) return;
        File[] entries = directory.listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            if (stopped.getAsBoolean()) return;
            String id = expiredDocumentId(entry.getName(), activeIds);
            if (entry.isFile() && id != null) invalidateDocument(id);
        }
    }

    static String expiredDocumentId(String name, java.util.Set<String> activeIds) {
        if (activeIds.isEmpty() || !name.matches("[A-Z0-9]{8}\\.json(?:\\.bak|\\.new)?"))
            return null;
        String id = name.substring(0,8);
        return activeIds.contains(id) ? null : id;
    }

    synchronized void save(EdinetAnnualDirectory.Filing filing, EdinetCsvFacts.Facts facts)
            throws IOException, JSONException {
        if (!eligible(filing) || facts == null) throw new IllegalArgumentException("Ineligible EDINET evidence");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new IOException("Cannot create EDINET cache");
        var target = file(filing);
        byte[] bytes = encode(filing, facts).toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LIMIT) throw new IOException("EDINET evidence exceeds cache limit");
        EdinetDirectoryCache.requireSpace(directory, bytes.length, TOTAL_LIMIT);
        var out = target.startWrite();
        try {
            out.write(bytes);
            target.finishWrite(out);
        } catch (IOException | RuntimeException unavailable) {
            target.failWrite(out);
            throw unavailable;
        }
    }

    private static boolean eligible(EdinetAnnualDirectory.Filing f) {
        return f != null && !f.correction() && f.csv();
    }

    static JSONObject encode(EdinetAnnualDirectory.Filing filing, EdinetCsvFacts.Facts facts)
            throws JSONException {
        var out = new JSONObject().put("version", VERSION).put("document", filing.documentId())
                .put("issuer", filing.edinetCode()).put("code", filing.code())
                .put("start", filing.periodStart().toString()).put("end", filing.periodEnd().toString())
                .put("submitted", filing.submitted().toString());
        put(out, "eps", facts.eps()); put(out, "bps", facts.bps());
        put(out, "revenue", facts.revenue()); put(out, "cash", facts.cash());
        put(out, "assets", facts.assets()); put(out, "net_assets", facts.netAssets());
        put(out, "shares", facts.shares());
        out.put("reporting_scope", facts.reportingScope());
        out.put("accounting_standard", facts.accountingStandard());
        return out;
    }

    static EdinetCsvFacts.Facts decode(JSONObject in, EdinetAnnualDirectory.Filing f) throws JSONException {
        if (!eligible(f) || in.optInt("version", -1) != VERSION
                || !f.documentId().equals(in.optString("document"))
                || !f.edinetCode().equals(in.optString("issuer"))
                || !f.code().equals(in.optString("code"))
                || !f.periodStart().toString().equals(in.optString("start"))
                || !f.periodEnd().toString().equals(in.optString("end"))
                || !f.submitted().toString().equals(in.optString("submitted"))) return null;
        return new EdinetCsvFacts.Facts(number(in,"eps"),number(in,"bps"),number(in,"revenue"),
                number(in,"cash"),number(in,"assets"),number(in,"net_assets"),number(in,"shares"),scope(in),standard(in));
    }

    private static String standard(JSONObject in) throws JSONException {
        String value = in.getString("accounting_standard");
        if (!java.util.Set.of("", "Japan GAAP", "IFRS", "US GAAP").contains(value))
            throw new JSONException("Invalid EDINET accounting standard");
        return value;
    }

    private static String scope(JSONObject in) throws JSONException {
        if (!in.has("reporting_scope")) throw new JSONException("Missing EDINET reporting scope");
        String value = in.getString("reporting_scope");
        if (!value.equals("") && !value.equals("consolidated") && !value.equals("standalone"))
            throw new JSONException("Invalid EDINET reporting scope");
        return value;
    }

    private static void put(JSONObject out, String name, BigDecimal n) throws JSONException {
        out.put(name, n == null ? JSONObject.NULL : n.toPlainString());
    }

    private static BigDecimal number(JSONObject in, String name) throws JSONException {
        if (!in.has(name)) throw new JSONException("Missing cached fact");
        if (in.isNull(name)) return null;
        String s = in.getString(name);
        if (!s.matches("-?[0-9]{1,24}(?:\\.[0-9]{1,10})?"))
            throw new JSONException("Invalid cached fact");
        return new BigDecimal(s);
    }
}
