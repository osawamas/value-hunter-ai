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
            for(String code:List.of("1.02","1.03","2.04","2.06","4.02")) if(codes.contains(code)) risks.add(code);
            if(!risks.isEmpty()) result.put(new JSONObject().put("day",filed.toString()).put("cik",cik)
                .put("accession",id).put("items",new JSONArray(risks))
                .put("source","https://www.sec.gov/Archives/edgar/data/"+cik+"/"+id.replace("-","")+"/"+id+"-index.htm"));
        }
        return result;
    }
    record Original(LocalDate filed, int cik, String accession, String url) {}

    static Original recentAgreement(JSONObject payload, int cik, LocalDate day) {
        var documents = recentActivity(payload, cik, day);
        return documents.isEmpty() ? null : documents.get(0);
    }

    static List<Original> recentActivity(JSONObject payload, int cik, LocalDate day) {
        if (!UsFinancialFacts.matchesIssuer(payload, cik)) return List.of();
        var filings = payload.optJSONObject("filings");
        var recent = filings == null ? null : filings.optJSONObject("recent");
        if (recent == null) return List.of();
        var dates = recent.optJSONArray("filingDate");
        var forms = recent.optJSONArray("form");
        var items = recent.optJSONArray("items");
        var accessions = recent.optJSONArray("accessionNumber");
        var documents = recent.optJSONArray("primaryDocument");
        if (dates == null || forms == null || items == null || accessions == null || documents == null
                || dates.length() != forms.length() || dates.length() != items.length()
                || dates.length() != accessions.length() || dates.length() != documents.length()) return List.of();
        var originals = new ArrayList<Original>();
        var seen = new HashSet<String>();
        for (int i = 0; i < dates.length(); i++) {
            String form = forms.optString(i);
            // Foreign issuers report material business developments on Form 6-K,
            // which does not use domestic 8-K item numbers.
            if (!"6-K".equals(form) && (!"8-K".equals(form)
                    || Collections.disjoint(Arrays.asList(items.optString(i).replace(" ", "").split(",")),
                            List.of("1.01", "2.01", "8.01", "7.01")))) continue;
            String accession = accessions.optString(i);
            String name = documents.optString(i);
            try {
                var filed = LocalDate.parse(dates.optString(i));
                if (!filed.isBefore(day) || filed.isBefore(day.minusDays(60))
                        || !accession.matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")
                        || !name.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,119}[.]html?")) continue;
                if (seen.add(accession)) originals.add(new Original(filed, cik, accession,
                        "https://www.sec.gov/Archives/edgar/data/" + cik + "/" + accession.replace("-", "") + "/" + name));
            } catch (java.time.DateTimeException invalid) {
                // Malformed metadata cannot locate a filing.
            }
        }
        originals.sort(Comparator.comparing(Original::filed).reversed().thenComparing(Original::accession));
        return List.copyOf(originals.subList(0, Math.min(2, originals.size())));
    }

    // Form 4 code P covers open-market OR private purchases; do not claim
    // that an individual filing establishes an open-market purchase.
    static Original recentInsiderPurchaseFiling(JSONObject payload, int cik, LocalDate day) {
        if (!UsFinancialFacts.matchesIssuer(payload,cik)) return null;
        var filings=payload.optJSONObject("filings");
        var recent=filings==null?null:filings.optJSONObject("recent");
        if(recent==null) return null;
        var forms=recent.optJSONArray("form");
        var dates=recent.optJSONArray("filingDate");
        var ids=recent.optJSONArray("accessionNumber");
        var docs=recent.optJSONArray("primaryDocument");
        if(forms==null || dates==null || ids==null || docs==null || forms.length()!=dates.length()
                || forms.length()!=ids.length() || forms.length()!=docs.length()) return null;
        Original newest=null;
        for(int i=0;i<forms.length();i++) {
            if(!"4".equals(forms.optString(i))) continue;
            String id=ids.optString(i), name=docs.optString(i);
            if(!id.matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")
                    || !name.matches("(?:xslF345X[0-9]{2}/)?[A-Za-z0-9_-][A-Za-z0-9_.-]{0,119}[.]xml")) continue;
            try {
                var filed=LocalDate.parse(dates.optString(i));
                if(!filed.isBefore(day)||filed.isBefore(day.minusDays(30))) continue;
                if(newest==null||filed.isAfter(newest.filed()))
                    newest=new Original(filed,cik,id,"https://www.sec.gov/Archives/edgar/data/"+cik+"/"+
                        id.replace("-","")+"/"+name.substring(name.lastIndexOf('/')+1));
            } catch(java.time.DateTimeException invalid) { }
        }
        return newest;
    }

    private static String direct(org.w3c.dom.Element parent,String name) {
        org.w3c.dom.Element child=null;
        for(var n=parent.getFirstChild();n!=null;n=n.getNextSibling()) {
            if(n instanceof org.w3c.dom.Element e && name.equals(e.getTagName())) {
                if(child!=null) return "";
                child=e;
            }
        }
        return child==null?"":child.getTextContent().trim();
    }

    private static org.w3c.dom.Element element(org.w3c.dom.Element parent,String name) {
        org.w3c.dom.Element child=null;
        for(var n=parent.getFirstChild();n!=null;n=n.getNextSibling()) {
            if(n instanceof org.w3c.dom.Element e && name.equals(e.getTagName())) {
                if(child!=null) return null;
                child=e;
            }
        }
        return child;
    }

    static JSONObject confirmedInsiderPurchase(Original original,String xml) throws JSONException {
        if(xml==null || xml.length()>500000 || xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY")) return null;
        try {
            var factory=javax.xml.parsers.DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
            factory.setExpandEntityReferences(false);
            var builder=factory.newDocumentBuilder();
            builder.setEntityResolver((publicId,systemId)->{throw new org.xml.sax.SAXException("External entity denied");});
            var root=builder.parse(new org.xml.sax.InputSource(new java.io.StringReader(xml))).getDocumentElement();
            if(!"ownershipDocument".equals(root.getTagName()) || !"4".equals(direct(root,"documentType"))) return null;
            var issuer=element(root,"issuer");
            if(issuer==null || !direct(issuer,"issuerCik").matches("[0-9]{1,10}")
                    || Long.parseLong(direct(issuer,"issuerCik"))!=original.cik()) return null;
            var owner=element(root,"reportingOwner");
            var relationship=owner==null?null:element(owner,"reportingOwnerRelationship");
            if(relationship==null || !(List.of("1","true").contains(direct(relationship,"isDirector"))
                    || List.of("1","true").contains(direct(relationship,"isOfficer")))) return null;
            if(!List.of("0","false").contains(direct(root,"aff10b5One"))) return null;
            var table=element(root,"nonDerivativeTable");
            if(table==null) return null;
            java.math.BigDecimal total=java.math.BigDecimal.ZERO;
            for(var n=table.getFirstChild();n!=null;n=n.getNextSibling()) {
                if(!(n instanceof org.w3c.dom.Element tx)||!"nonDerivativeTransaction".equals(tx.getTagName())) continue;
                var coding=element(tx,"transactionCoding");
                var amounts=element(tx,"transactionAmounts");
                var ownership=element(tx,"ownershipNature");
                if(coding==null||amounts==null||ownership==null) continue;
                if(!"P".equals(direct(coding,"transactionCode"))
                    || !List.of("0","false").contains(direct(coding,"equitySwapInvolved"))) continue;
                if(tx.getElementsByTagName("footnoteId").getLength()>0) continue;
                var title=element(tx,"securityTitle");
                if(title==null || !direct(title,"value").toLowerCase(Locale.ROOT).matches("common stock|common shares|ordinary shares")) continue;
                var disposition=element(amounts,"transactionAcquiredDisposedCode");
                var owned=element(ownership,"directOrIndirectOwnership");
                if(disposition==null||owned==null||!"A".equals(direct(disposition,"value"))||!"D".equals(direct(owned,"value"))) continue;
                var date=element(tx,"transactionDate");
                var shares=element(amounts,"transactionShares");
                var price=element(amounts,"transactionPricePerShare");
                if(date==null||shares==null||price==null) continue;
                var executed=LocalDate.parse(direct(date,"value"));
                if(executed.isAfter(original.filed())||executed.isBefore(original.filed().minusDays(30))) continue;
                var q=new java.math.BigDecimal(direct(shares,"value"));
                var p=new java.math.BigDecimal(direct(price,"value"));
                if(q.signum()>0&&p.signum()>0) total=total.add(q.multiply(p));
            }
            if(total.signum()<=0) return null;
            return new JSONObject().put("kind","insider_purchase").put("strength",3)
                .put("day",original.filed().toString()).put("cik",original.cik())
                .put("accession",original.accession()).put("source",original.url())
                .put("reported_purchase_amount",total.toPlainString());
        } catch(javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException | java.io.IOException |
                IllegalArgumentException | java.time.DateTimeException invalid) { return null; }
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
        var evidence = new JSONObject().put("kind", "commercial_agreement").put("day", original.filed().toString())
                .put("cik", original.cik()).put("accession", original.accession()).put("source", original.url());
        var amount = disclosedContractValue(item);
        if (amount != null) evidence.put("contract_value_usd", amount.toPlainString());
        return evidence;
    }

    static java.math.BigDecimal disclosedContractValue(String item) {
        if (item.matches("(?s).*(up to|approximately|contingent|estimated|not disclosed|subject to adjustment|(?:cad|aud|nzd|hkd) *[$]).*"))
            return null;
        var match = java.util.regex.Pattern.compile(
                "(?:fixed contract value|total contract value) (?:of |is |was )?(?:us[ ]*[$]|usd *)"
                + "((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:[.][0-9]{1,2})?)(?: (million|billion))?(?![0-9.,]| (?:thousand|trillion))").matcher(item);
        if (!match.find()) return null;
        var number = new java.math.BigDecimal(match.group(1).replace(",", ""));
        String unit = match.group(2);
        if (unit != null) number = number.scaleByPowerOfTen("million".equals(unit) ? 6 : 9);
        return match.find() || number.signum() <= 0 ? null : number;
    }

    static String contractScale(JSONObject row, java.math.BigDecimal capitalization) {
        var events = row.optJSONArray("verified_activities");
        if (events == null || capitalization.signum() <= 0) return null;
        for (int index = 0; index < events.length(); index++) {
            var event = events.optJSONObject(index);
            if (event == null || !event.has("contract_value_usd")) continue;
            try {
                return new java.math.BigDecimal(event.getString("contract_value_usd"))
                        .divide(capitalization, java.math.MathContext.DECIMAL64).toPlainString();
            } catch (JSONException | NumberFormatException invalid) {
                // Missing or malformed disclosure values are unknown.
            }
        }
        return null;
    }

    static JSONObject confirmedActivity(Original original, String html) throws JSONException {
        var contract = confirmedCommercialAgreement(original, html);
        if (contract != null) return contract.put("strength", 5);
        if (html.length() > 1_500_000) return null;
        String text = html.replaceAll("(?is)<!--.*?-->|<(script|style)[ >].*?</(script|style)>", " ")
                .replaceAll("<[^<>]{1,2000}>", " ").replaceAll("(?i)&nbsp;|&#160;", " ")
                .replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        if (text.contains("non-binding") || text.contains("letter of intent") || text.contains("terminated")) return null;
        String family = "";
        if (text.contains("received a patent") && text.contains("patent number")) family = "patent";
        else if (text.contains("commenced commercial operations") || text.contains("began commercial production")
                || text.contains("completed the acquisition")) family = "expansion";
        else if (text.contains("entered into a strategic partnership agreement")
                || text.contains("executed a collaboration agreement")) family = "commercial";
        else if (java.util.regex.Pattern.compile("repurchased [1-9][0-9,]* shares of (its |our )?common stock")
                .matcher(text).find()) family = "capital_return";
        else if (text.contains("achieved cost savings") && text.contains("restructuring")) family = "turnaround";
        if (family.isEmpty()) return null;
        return new JSONObject().put("kind", family).put("strength", 3).put("day", original.filed().toString())
                .put("cik", original.cik()).put("accession", original.accession()).put("source", original.url());
    }

    static void recordActivity(JSONObject row, JSONObject verified) throws JSONException {
        var records = row.optJSONArray("verified_activities");
        if (records == null) {
            records = new JSONArray();
            row.put("verified_activities", records);
        }
        records.put(verified);
        if ("commercial_agreement".equals(verified.optString("kind"))) row.put("verified_disclosure", verified);
    }

    static MarketActivityAssessment.Activity activity(JSONObject row, LocalDate day) {
        var events = new ArrayList<MarketActivityAssessment.Event>();
        var verified = row.optJSONArray("verified_activities");
        if (verified == null && hasCommercialAgreement(row, day)) verified = new JSONArray().put(row.optJSONObject("verified_disclosure"));
        if (verified != null) for (int index = 0; index < verified.length(); index++) {
            var event = verified.optJSONObject(index);
            if (event == null || event.optInt("cik", -1) != row.optInt("cik", -2)) continue;
            String kind = event.optString("kind");
            String accession = event.optString("accession");
            if (!List.of("commercial_agreement", "commercial", "patent", "expansion", "capital_return", "turnaround", "insider_purchase").contains(kind)
                    || !accession.matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")) continue;
            try {
                events.add(new MarketActivityAssessment.Event("commercial_agreement".equals(kind) ? "commercial" : kind,
                        accession, LocalDate.parse(event.getString("day")), "commercial_agreement".equals(kind) ? 5 : 3));
            } catch (JSONException | java.time.DateTimeException invalid) {
                // An invalid filing time cannot be used on a dated assessment.
            }
        }
        return MarketActivityAssessment.evidence(events, day);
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

    static boolean marketAdverse(JSONObject row, LocalDate day) {
        if (adjust(new ValueAlertMeter.Score(100, 3, 2), row, day).points() < 100) return true;
        var events = row.optJSONArray("disclosure_events");
        if (events == null) return false;
        for (int index = 0; index < events.length(); index++) {
            var event = events.optJSONObject(index);
            if (event == null || event.optInt("cik", -1) != row.optInt("cik", -2)) continue;
            try {
                var filed = LocalDate.parse(event.getString("day"));
                if (!filed.isBefore(day) || filed.isBefore(day.minusDays(30))) continue;
                var items = event.getJSONArray("items");
                for (int item = 0; item < items.length(); item++)
                    if ("1.02".equals(items.optString(item))) return true;
            } catch (JSONException | java.time.DateTimeException invalid) {
                // A malformed event does not establish a termination.
            }
        }
        return false;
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
