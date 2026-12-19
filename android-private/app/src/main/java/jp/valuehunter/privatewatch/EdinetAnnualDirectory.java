package jp.valuehunter.privatewatch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** EDINET v2 dated annual-report index. No credentials or network access in this parser. */
final class EdinetAnnualDirectory {
    record Filing(String code, String edinetCode, String documentId, String parentId,
                  LocalDate periodStart, LocalDate periodEnd, LocalDateTime submitted,
                  boolean correction, boolean csv, boolean xbrl) {}

    private static final DateTimeFormatter SUBMITTED = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm[:ss]")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    static List<Filing> parse(JSONObject response, LocalDate requested) throws JSONException {
        var metadata = response.getJSONObject("metadata");
        if (!"200".equals(metadata.optString("status"))
                || !requested.toString().equals(metadata.getJSONObject("parameter").optString("date"))
                || !"2".equals(metadata.getJSONObject("parameter").optString("type")))
            throw new JSONException("EDINET list metadata mismatch");
        JSONArray rows = response.getJSONArray("results");
        if (rows.length() > 30000 || metadata.getJSONObject("resultset").getInt("count") != rows.length())
            throw new JSONException("EDINET list count mismatch");
        var found = new ArrayList<Filing>();
        var ids = new java.util.HashSet<String>();
        for (int i = 0; i < rows.length(); i++) {
            var row = rows.getJSONObject(i);
            String kind = row.optString("docTypeCode", "");
            // A withdrawal or a correction with incomplete identifying fields can still
            // invalidate an original by document ID. Preserve this as a blocker only.
            String rawId = row.optString("docID", "");
            String parentId = row.optString("parentDocID", "");
            boolean withdrawn = "1".equals(row.optString("withdrawalStatus"));
            if (withdrawn && rawId.matches("[A-Z0-9]{8}"))
                found.add(blocker(rawId, requested));
            if ("130".equals(kind) && parentId.matches("[A-Z0-9]{8}"))
                found.add(blocker(parentId, requested));
            if (!"120".equals(kind) && !"130".equals(kind)) continue;
            String code = row.optString("secCode", "");
            String issuer = row.optString("edinetCode", "");
            String id = row.optString("docID", "");
            if (!code.matches("[0-9A-Z]{4}0") || !issuer.matches("E[0-9]{5}")
                    || !id.matches("[A-Z0-9]{8}")) continue;
            if (!ids.add(id)) throw new JSONException("Duplicate EDINET annual document");
            // Retain non-public/withdrawn annual metadata as a barrier rather than
            // allowing an older report to be silently substituted.
            boolean publicDocument = "0".equals(row.optString("withdrawalStatus"))
                    && "0".equals(row.optString("docInfoEditStatus"))
                    && "0".equals(row.optString("disclosureStatus"));
            try {
                var start = LocalDate.parse(row.optString("periodStart", ""));
                var end = LocalDate.parse(row.optString("periodEnd", ""));
                var submitted = LocalDateTime.parse(row.optString("submitDateTime", ""), SUBMITTED);
                long days = java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1;
                if (days < 350 || days > 380 || end.isAfter(submitted.toLocalDate())
                        || submitted.toLocalDate().isAfter(requested)) continue;
                String parent = row.optString("parentDocID", "");
                found.add(new Filing(code.substring(0,4), issuer, id, parent, start, end, submitted,
                        "130".equals(kind), publicDocument && "1".equals(row.optString("csvFlag")),
                        publicDocument && "1".equals(row.optString("xbrlFlag"))));
            } catch (DateTimeParseException invalid) {
                // Unusable date fields cannot provide financial evidence.
            }
        }
        return List.copyOf(found);
    }

    private static Filing blocker(String target, LocalDate day) {
        return new Filing("", "", "", target, day, day, day.atStartOfDay(), true, false, false);
    }

    /** Conservative selection: a later correction blocks the original until resolved. */
    static Map<String, Filing> select(List<Filing> filings, LocalDate valuationDay) {
        var latest = new HashMap<String, Filing>();
        var ambiguous = new java.util.HashSet<String>();
        for (var filing : filings) {
            if (filing.code().isEmpty()) continue; // ID-only blocker is never a candidate.
            if (!filing.submitted().toLocalDate().isBefore(valuationDay)
                    || filing.periodEnd().isBefore(valuationDay.minusMonths(16))) continue;
            var before = latest.get(filing.code());
            if (before != null && !before.edinetCode().equals(filing.edinetCode())) {
                ambiguous.add(filing.code());
                continue;
            }
            if (before == null || filing.periodEnd().isAfter(before.periodEnd())
                    || filing.periodEnd().equals(before.periodEnd()) && filing.submitted().isAfter(before.submitted()))
                latest.put(filing.code(), filing);
            else if (filing.periodEnd().equals(before.periodEnd()) && filing.submitted().equals(before.submitted())
                    && !filing.documentId().equals(before.documentId())) ambiguous.add(filing.code());
        }
        // A correction can concern an older parent document without repeating its
        // accounting period. Never select a report whose document ID is corrected.
        var correctedParents = blockedDocumentIds(filings, valuationDay);
        latest.values().removeIf(f -> correctedParents.contains(f.documentId()));
        latest.keySet().removeAll(ambiguous);
        latest.values().removeIf(f -> f.correction() || !f.csv() && !f.xbrl());
        return Map.copyOf(latest);
    }

    static java.util.Set<String> blockedDocumentIds(List<Filing> filings, LocalDate valuationDay) {
        var blocked = new java.util.HashSet<String>();
        for (var filing : filings) {
            if (filing.correction() && filing.submitted().toLocalDate().isBefore(valuationDay)
                    && filing.parentId().matches("[A-Z0-9]{8}")) blocked.add(filing.parentId());
        }
        return java.util.Set.copyOf(blocked);
    }

    private EdinetAnnualDirectory() {}
}
