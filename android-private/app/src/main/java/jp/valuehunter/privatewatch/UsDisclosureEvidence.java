package jp.valuehunter.privatewatch;
import org.json.*;
import java.time.LocalDate;
import java.util.*;
/** SEC 8-K item codes are event metadata, not an assertion that a contract is profitable. */
final class UsDisclosureEvidence {
    static String url(int cik) { return String.format(Locale.ROOT,"https://data.sec.gov/submissions/CIK%010d.json",cik); }
    static String industryCode(JSONObject payload, int cik) {
        String sic = payload.optString("sic");
        return UsFinancialFacts.matchesIssuer(payload, cik) && sic.matches("[1-9][0-9]{3}|0[1-9][0-9]{2}") ? sic : "";
    }

    static JSONArray read(JSONObject payload, int cik, LocalDate day) throws JSONException {
        var result = new JSONArray();
        if (!UsFinancialFacts.matchesIssuer(payload, cik)) return result;
        var recent = payload.getJSONObject("filings").getJSONObject("recent");
        var forms = recent.getJSONArray("form");
        var dates = recent.getJSONArray("filingDate");
        var items = recent.getJSONArray("items");
        var ids = recent.getJSONArray("accessionNumber");
        if (forms.length()!=dates.length() || forms.length()!=items.length() || forms.length()!=ids.length()) return result;
        var seen = new HashSet<String>();
        for(int i=0;i<forms.length();i++) {
            if(!"8-K".equals(forms.optString(i))) continue;
            LocalDate filed;
            try { filed=LocalDate.parse(dates.optString(i)); } catch(java.time.DateTimeException e) { continue; }
            String id=ids.optString(i);
            if(!filed.isBefore(day) || filed.isBefore(day.minusDays(60)) || !id.matches("[0-9]{10}-[0-9]{2}-[0-9]{6}") || !seen.add(id)) continue;
            var codes=Arrays.asList(items.optString(i).replace(" ","").split(","));
            var risks=new ArrayList<String>();
            for(String code:List.of("1.03","2.04","2.06","4.02")) if(codes.contains(code)) risks.add(code);
            if(!risks.isEmpty()) result.put(new JSONObject().put("day",filed.toString()).put("cik",cik)
                .put("accession",id).put("items",new JSONArray(risks))
                .put("source","https://www.sec.gov/Archives/edgar/data/"+cik+"/"+id.replace("-","")+"/"+id+"-index.htm"));
        }
        return result;
    }
    record Original(LocalDate filed, int cik, String accession, String url) {}

    static Original recentAgreement(JSONObject payload, int cik, LocalDate day) {
        if (!UsFinancialFacts.matchesIssuer(payload, cik)) return null;
        var filings = payload.optJSONObject("filings");
        var recent = filings == null ? null : filings.optJSONObject("recent");
        if (recent == null) return null;
        var dates = recent.optJSONArray("filingDate");
        var forms = recent.optJSONArray("form");
        var items = recent.optJSONArray("items");
        var accessions = recent.optJSONArray("accessionNumber");
        var documents = recent.optJSONArray("primaryDocument");
        if (dates == null || forms == null || items == null || accessions == null || documents == null
                || dates.length() != forms.length() || dates.length() != items.length()
                || dates.length() != accessions.length() || dates.length() != documents.length()) return null;
        Original latest = null;
        for (int i = 0; i < dates.length(); i++) {
            if (!"8-K".equals(forms.optString(i))
                    || !Arrays.asList(items.optString(i).replace(" ", "").split(",")).contains("1.01")) continue;
            String accession = accessions.optString(i);
            String name = documents.optString(i);
            try {
                var filed = LocalDate.parse(dates.optString(i));
                if (!filed.isBefore(day) || filed.isBefore(day.minusDays(30))
                        || !accession.matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")
                        || !name.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,119}[.]html?")) continue;
                if (latest == null || filed.isAfter(latest.filed()))
                    latest = new Original(filed, cik, accession, "https://www.sec.gov/Archives/edgar/data/"
                            + cik + "/" + accession.replace("-", "") + "/" + name);
            } catch (java.time.DateTimeException invalid) {
                // Malformed metadata cannot locate a filing.
            }
        }
        return latest;
    }

    static JSONObject confirmedCommercialAgreement(Original original, String html) throws JSONException {
        if (html.length() > 1_500_000) return null;
        String text = html.replaceAll("(?is)<!--.*?-->|<(script|style)[ >].*?</(script|style)>", " ")
                .replaceAll("<[^<>]{1,2000}>", " ").replaceAll("(?i)&nbsp;|&#160;", " ")
                .replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        int start = text.lastIndexOf("item 1.01");
        if (start < 0) return null;
        String item = text.substring(start, Math.min(text.length(), start + 10000));
        var next = java.util.regex.Pattern.compile("item [2-9][.][0-9]{2}").matcher(item);
        if (next.find()) item = item.substring(0, next.start());
        // The filing can establish a signed agreement, while its value and margin remain unknown.
        if (!item.matches("(?s).*(entered into|executed|signed).{0,160}(supply agreement|purchase agreement|customer contract|services agreement).*")
                || !item.matches("(?s).*(customer|supply of|purchase of|provide services).*")
                || item.matches("(?s).*(did not enter|has not entered|may enter|expected to enter|non.binding|letter of intent|terminated|rescinded|securities purchase|asset purchase).*"))
            return null;
        return new JSONObject().put("kind", "commercial_agreement").put("day", original.filed().toString())
                .put("cik", original.cik()).put("accession", original.accession()).put("source", original.url());
    }

    static boolean hasCommercialAgreement(JSONObject row, LocalDate day) {
        var original = row.optJSONObject("verified_disclosure");
        if (original == null || !"commercial_agreement".equals(original.optString("kind"))
                || original.optInt("cik", -1) != row.optInt("cik", -2)) return false;
        try {
            var filed = LocalDate.parse(original.getString("day"));
            return filed.isBefore(day) && !filed.isBefore(day.minusDays(30));
        } catch (JSONException | java.time.DateTimeException invalid) {
            return false;
        }
    }

    static ValueAlertMeter.Score adjust(ValueAlertMeter.Score score, JSONObject row, LocalDate day) {
        var events=row.optJSONArray("disclosure_events");
        if(events==null) return score;
        boolean risk = false;
        for(int i=0;i<events.length();i++) {
            var event=events.optJSONObject(i);
            if(event==null || event.optInt("cik",-1)!=row.optInt("cik",-2)) continue;
            try {
                var filed=LocalDate.parse(event.getString("day"));
                if(!filed.isBefore(day)||filed.isBefore(day.minusDays(30))) continue;
                var items=event.getJSONArray("items");
                for (int j = 0; j < items.length(); j++) {
                    String item = items.optString(j);
                    if ("1.03".equals(item)) {
                        return new ValueAlertMeter.Score(Math.max(0, score.points() - 10), 0, score.confirmed());
                    }
                    if (List.of("2.04", "2.06", "4.02").contains(item)) risk = true;
                }
            } catch(JSONException | java.time.DateTimeException invalid) { }
        }
        return risk ? new ValueAlertMeter.Score(Math.max(0, score.points() - 10),
                Math.min(2, score.ceiling()), score.confirmed()) : score;
    }
}
