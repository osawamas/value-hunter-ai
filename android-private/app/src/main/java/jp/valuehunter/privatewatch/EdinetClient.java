package jp.valuehunter.privatewatch;

import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/** Bounded EDINET v2 transport. Credentials are supplied by the caller, never embedded. */
final class EdinetClient {
    private static final String ROOT = "https://api.edinet-fsa.go.jp/api/v2/";
    private static final int MAX_LIST = 16 * 1024 * 1024;
    private static final int MAX_DOCUMENT = 24 * 1024 * 1024;
    private final String key;

    EdinetClient(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_-]{16,128}"))
            throw new IllegalArgumentException("Invalid EDINET credential format");
        this.key = key;
    }

    List<EdinetAnnualDirectory.Filing> filings(LocalDate day) throws IOException, JSONException {
        return EdinetAnnualDirectory.parse(directory(day), day);
    }

    JSONObject directory(LocalDate day) throws IOException, JSONException {
        byte[] bytes = request("documents.json?date=" + day + "&type=2", MAX_LIST);
        var result = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        // Validate before exposing the original rows to the durable directory cache.
        EdinetAnnualDirectory.parse(result, day);
        return result;
    }

    byte[] annualCsv(EdinetAnnualDirectory.Filing filing) throws IOException {
        if (filing == null || filing.correction() || !filing.csv()
                || !filing.documentId().matches("[A-Z0-9]{8}"))
            throw new IllegalArgumentException("EDINET document not eligible");
        byte[] bytes = request("documents/" + filing.documentId() + "?type=5", MAX_DOCUMENT);
        requireZip(bytes);
        return bytes;
    }

    static void requireZip(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 4 || bytes[0] != 80 || bytes[1] != 75
                || bytes[2] != 3 || bytes[3] != 4)
            throw new IOException("EDINET response is not a document archive");
    }

    static byte[] boundedRead(InputStream input, int limit) throws IOException {
        if (limit <= 0) throw new IllegalArgumentException("Invalid limit");
        var out = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        for (int n; (n = input.read(buffer)) != -1;) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("EDINET interrupted");
            if (n > limit - out.size()) throw new IOException("EDINET response exceeds size limit");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private byte[] request(String path, int limit) throws IOException {
        // The official API specifies the Subscription-Key query parameter.
        // Never propagate an exception containing the full request URL.
        javax.net.ssl.HttpsURLConnection connection = null;
        try {
            connection = MarketNetwork.open(new URL(ROOT + path + "&Subscription-Key=" + key));
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(20000);
            int status = MarketNetwork.response(connection);
            if (status != 200) throw new Status(status);
            if (MarketNetwork.contentLength(connection) > limit)
                throw new IOException("EDINET response exceeds size limit");
            try (var input = MarketNetwork.input(connection)) {
                return boundedRead(input, limit);
            }
        } catch (Status status) {
            throw status;
        } catch (IOException | RuntimeException unavailable) {
            throw new IOException("EDINET communication or response read failed");
        } finally {
            if (connection != null) MarketNetwork.close(connection);
        }
    }

    static final class Status extends IOException {
        final int code;
        Status(int code) {
            super("EDINET HTTP " + code);
            this.code = code;
        }
    }
}
