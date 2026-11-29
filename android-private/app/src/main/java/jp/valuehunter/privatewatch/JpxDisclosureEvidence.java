package jp.valuehunter.privatewatch;

import java.time.LocalDate;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONException;

/** Dated, issuer-matched exchange disclosure titles. Headlines are not executed transactions. */
final class JpxDisclosureEvidence {
    record Event(LocalDate day, String title, String source, String kind, boolean originalVerified) {
        Event(LocalDate day, String title, String source, String kind) {
            this(day, title, source, kind, false);
        }
    }

    static boolean supportsOriginal(Event event, String text) {
        if (text == null || text.length() > 500_000) return false;
        String normalized = text.replaceAll("[\\s　]+", "");
        if (normalized.contains("契約締結予定") || normalized.contains("基本合意")
                || normalized.contains("契約の解除") || normalized.contains("受注取消")) return false;
        return switch (event.kind()) {
            case "order" -> normalized.contains("受注")
                    && (normalized.contains("契約を締結しました") || normalized.contains("契約を締結いたしました"));
            case "executed_buyback" -> normalized.contains("取得した株式の総数")
                    && java.util.regex.Pattern.compile("取得した株式の総数[^0-9]{0,20}[1-9][0-9,]*株").matcher(normalized).find();
            case "patent" -> normalized.contains("特許番号") && (normalized.contains("登録") || normalized.contains("特許を取得"));
            case "capex" -> normalized.contains("投資額") && (normalized.contains("建設を決定") || normalized.contains("設備投資を決定"));
            case "new_business" -> normalized.contains("事業を開始しました") || normalized.contains("事業を開始いたしました");
            case "partnership" -> normalized.contains("業務提携契約を締結しました") || normalized.contains("業務提携契約を締結いたしました");
            case "turnaround" -> normalized.contains("実施済") && (normalized.contains("削減額") || normalized.contains("改善効果"));
            default -> false;
        };
    }

    static boolean verifiable(String kind) {
        return List.of("order", "executed_buyback", "patent", "capex", "new_business", "partnership", "turnaround").contains(kind);
    }

    static MarketActivityAssessment.Activity activity(List<Event> events, LocalDate session) {
        var facts = new ArrayList<MarketActivityAssessment.Event>();
        for (var event : events) {
            int strength = switch (event.kind()) {
                case "order", "executed_buyback" -> event.originalVerified() ? 5 : 2;
                case "patent", "capex", "new_business", "partnership", "turnaround" -> event.originalVerified() ? 3 : 2;
                case "buyback" -> 1;
                default -> 0;
            };
            if (strength == 0) continue;
            String family = switch (event.kind()) {
                case "order", "partnership" -> "commercial";
                case "buyback", "executed_buyback" -> "capital_return";
                case "new_business", "capex" -> "expansion";
                default -> event.kind();
            };
            facts.add(new MarketActivityAssessment.Event(family, event.source(), event.day(), strength));
        }
        return MarketActivityAssessment.evidence(facts, session);
    }

    static boolean adverse(List<Event> events, LocalDate session) {
        return events.stream().anyMatch(event -> event.day().isBefore(session)
                && !event.day().isBefore(session.minusDays(30))
                && ("risk".equals(event.kind()) || "distress".equals(event.kind()) || "cancelled_activity".equals(event.kind())));
    }
    private static String kind(String title) {
        if (title.contains("訂正")) return "";
        if (title.contains("債務超過に関するお知らせ") || title.contains("民事再生手続開始の申立")
                || title.contains("会社更生手続開始の申立")
                || title.contains("監理銘柄（確認中）への指定")) return "distress";
        if ((title.contains("解除") || title.contains("取消") || title.contains("中止"))
                && (title.contains("業務提携") || title.contains("受注") || title.contains("自己株式")
                || title.contains("新規事業") || title.contains("設備投資"))) return "cancelled_activity";
        if (title.contains("自己株式") && title.contains("取得結果") && !title.contains("中止"))
            return "executed_buyback";
        if (title.contains("取消") || title.contains("中止")
                || title.contains("終了") || title.contains("取得状況")) return "";
        if (title.contains("下方修正") || title.contains("業績予想の下方") || title.contains("行政処分")
                || title.contains("不正会計") || title.contains("継続企業の前提")) return "risk";
        if ((title.contains("自己株式") || title.contains("自己株")) && title.contains("取得")
                && (title.contains("決定") || title.contains("取得に係る事項"))) return "buyback";
        if (title.contains("大型受注") || title.contains("受注契約の締結")) return "order";
        if (title.contains("特許取得") || title.contains("特許登録")) return "patent";
        if (title.contains("設備投資") || title.contains("新工場の建設")) return "capex";
        if (title.contains("新規事業の開始") || title.contains("事業の開始に関する")) return "new_business";
        if (title.contains("業務提携契約の締結") || title.contains("資本業務提携契約の締結")) return "partnership";
        if (title.contains("経営改善計画") || title.contains("事業再構築計画")) return "turnaround";
        return "";
    }
    static boolean relevant(String title) { return !kind(title).isEmpty(); }
    private static boolean source(String code, String url) {
        return code.matches("[0-9][0-9A-Z]{3}") && url.matches("https://www2\\.jpx\\.co\\.jp/disc/" + code + "0/[0-9]+\\.pdf");
    }
    static List<Event> extract(String code, LocalDate through, JpxIssuerArchive.Page page) {
        var events = new ArrayList<Event>();
        for (var item : page.disclosures()) {
            if (item.pdfLink() == null || item.day().isAfter(through) || item.day().isBefore(through.minusDays(90))) continue;
            String url = item.pdfLink().toString(), kind = kind(item.title());
            if (!kind.isEmpty() && source(code, url)) events.add(new Event(item.day(), item.title(), url, kind));
        }
        return events.stream().distinct().sorted(Comparator.comparing(Event::day).reversed()).limit(100)
                .collect(java.util.stream.Collectors.toUnmodifiableList());
    }
    static JSONArray encode(List<Event> events) {
        var rows = new JSONArray();
        for (var e : events) rows.put(new JSONArray().put(e.day().toString()).put(e.title()).put(e.source()).put(e.originalVerified()));
        return rows;
    }
    static List<Event> decode(String code, JSONArray rows, LocalDate through) {
        var result = new ArrayList<Event>();
        if (rows != null) for (int i=0; i<Math.min(100,rows.length()); i++) {
            try {
                var row = rows.getJSONArray(i);
                var day = LocalDate.parse(row.getString(0));
                String title = row.getString(1), url = row.getString(2), kind = kind(title);
                if (!kind.isEmpty() && source(code,url) && !day.isAfter(through) && !day.isBefore(through.minusDays(90)))
                    result.add(new Event(day,title,url,kind,verifiable(kind) && row.optBoolean(3, false)));
            } catch (JSONException | java.time.DateTimeException invalid) { /* Skip damaged evidence. */ }
        }
        return List.copyOf(result);
    }
    static ValueAlertMeter.Score adjust(ValueAlertMeter.Score score, List<Event> events, LocalDate session) {
        if (score == null || score.ceiling() == 0) return score;
        var kinds = new HashSet<String>();
        for (var e : events) if (e.day().isBefore(session) && !e.day().isBefore(session.minusDays(30))) kinds.add(e.kind());
        if (kinds.contains("distress")) {
            return new ValueAlertMeter.Score(Math.max(0, score.points() - 10), 0, score.confirmed());
        }
        // One contribution per category; title-only positives cannot lift the existing evidence ceiling.
        int delta = kinds.contains("risk") ? -10 : Math.min(6, (kinds.contains("buyback") ? 3 : 0)
                + (kinds.contains("order") ? 2 : 0) + (kinds.contains("patent") ? 1 : 0));
        return new ValueAlertMeter.Score(Math.max(0,Math.min(100,score.points()+delta)),score.ceiling(),score.confirmed());
    }
}
