package jp.valuehunter.privatewatch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.text.TextWatcher;
import android.text.Editable;
import org.json.JSONObject;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** On-device, no-login diagnostic screens for the private APK. */
public final class DebugDiagnosticsActivity extends Activity {
    private static final int NAVY = 0xff091b2e, COPPER = 0xffefc760;
    private static final int INK = 0xffedf1f7, CREAM = 0xff071320, OUTLINE = 0xff33465b;
    private static final int RED = 0xffad3434, AMBER = 0xffb16b24, GREEN = 0xff277052;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("MM/dd HH:mm:ss", Locale.JAPAN)
            .withZone(ZoneId.of("Asia/Tokyo"));
    private LinearLayout body;
    private int page;
    private String filter = "ERROR";
    private String query = "";

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(NAVY);
        getWindow().setNavigationBarColor(CREAM);
        getWindow().getDecorView().setSystemUiVisibility(0);
        showPage(0);
    }

    private void showPage(int next) {
        page = next;
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(CREAM);
        LinearLayout root = column();
        scroll.addView(root);
        LinearLayout shell=column();
        shell.setBackgroundColor(CREAM);
        shell.addView(scroll,new LinearLayout.LayoutParams(-1,0,1f));
        if (page == 0) {
            var footer = column();
            footer.setPadding(dp(16), 0, dp(16), 0);
            action(footer, "診断ログをすべてコピー", this::copyReport, true);
            shell.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        }
        shell.addView(BrandNav.create(this,"診断"),new LinearLayout.LayoutParams(-1,-2));
        setContentView(shell);
        header(root);
        body = column();
        body.setPadding(dp(16), dp(18), dp(16), dp(32));
        root.addView(body);
        if (page == 0) overview();
        else if (page == 1) listing();
        else if (page == 2) detailLog();
        else sharedReport();
    }

    private void header(LinearLayout root) {
        root.addView(BrandHeader.create(this),new LinearLayout.LayoutParams(-1,-2));
        LinearLayout strip=row();
        strip.setPadding(dp(20),dp(11),dp(16),dp(11));
        strip.setBackground(new CopperWaveDrawable());
        root.addView(strip);
        View accent=new View(this);
        accent.setBackgroundColor(COPPER);
        strip.addView(accent,new LinearLayout.LayoutParams(dp(4),dp(30)));
        TextView section=text(page == 1 ? "エラー一覧" : page == 2 ? "詳細ログ"
                : page == 3 ? "共有レポート" : "デバッグ診断",21,0xffffe7cc,true);
        section.setTypeface(Typeface.create("serif",Typeface.BOLD));
        LinearLayout.LayoutParams st=new LinearLayout.LayoutParams(0,-2,1);
        st.leftMargin=dp(12);
        strip.addView(section,st);
        LinearLayout controls = column();
        controls.setPadding(dp(16), 0, dp(16), 0);
        root.addView(controls, new LinearLayout.LayoutParams(-1, -2));
        if (page == 3) {
            action(controls, "簡易診断をコピー", this::copyQuickDiagnostic, true);
            action(controls, "開発用完全診断ZIPを共有", this::prepareDevelopmentZip, false);
            action(controls, "検証用全レポートを一括コピー", () -> copySection(-1), true);
            for (int i = 0; i < REPORT_SECTIONS.length; i++) {
                int sectionIndex = i;
                action(controls, REPORT_SECTIONS[i] + "をコピー", () -> copySection(sectionIndex), false);
            }
        }
        LinearLayout tabs=row();
        tabs.setPadding(dp(14),dp(10),dp(14),dp(4));
        root.addView(tabs);
        String[] labels={"概要","エラー一覧","詳細ログ","共有"};
        for(int i=0;i<labels.length;i++){
            final int index=i;
            Button b=new Button(this);
            b.setText(labels[i]);b.setAllCaps(false);b.setTextSize(12);
            b.setTextColor(i==page?0xffffe5c6:INK);
            b.setBackground(shape(i==page?NAVY:0xff071320,20,true));
            b.setOnClickListener(v->showPage(index));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(48),1);
            lp.setMargins(dp(3),0,dp(3),0);
            tabs.addView(b,lp);
        }
    }

    private void overview() {
        LinearLayout overviewBody = body;
        var context = getApplicationContext();
        new Thread(() -> {
            List<JSONObject> entries = DiagnosticLog.entries(context);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && body == overviewBody)
                    renderDiagnosticSummary(overviewBody, entries);
            });
        }, "diagnostic-summary").start();
        action(body, "エラー一覧を見る", () -> { filter = "ERROR"; showPage(1); }, true);
        action(body, "共有レポート", () -> showPage(3), false);
    }

    private void renderDiagnosticSummary(LinearLayout summary, List<JSONObject> all) {
        int errors = 0, retry = 0, success = 0;
        for (JSONObject event : all) {
            switch (event.optString("level")) {
                case "ERROR" -> errors++;
                case "RETRY" -> retry++;
                default -> success++;
            }
        }
        LinearLayout stats = row();
        summary.addView(stats, 0);
        stat(stats, "エラー", errors, RED);
        stat(stats, "再試行", retry, AMBER);
        stat(stats, "通常記録", success, GREEN);
        LinearLayout latest = column();
        summary.addView(latest, 1);
        heading(latest, "最新の異常");
        int shown = 0;
        for (JSONObject event : all) {
            if ("INFO".equals(event.optString("level"))) continue;
            eventCard(latest, event);
            if (++shown == 5) break;
        }
        if (shown == 0) latest.addView(text("直近7日間のエラーは記録されていない", 15, INK, false));
    }

    private void listing() {
        heading(body, "エラー・再試行の一覧");
        LinearLayout choices = row();body.addView(choices);
        for (String kind : new String[]{"ERROR", "RETRY", "ALL"}) {
            Button b = new Button(this);
            b.setText(kind.equals("ERROR") ? "エラー" : kind.equals("RETRY") ? "再試行" : "すべて");
            b.setAllCaps(false);b.setTextSize(13);
            b.setTextColor(filter.equals(kind) ? Color.WHITE : INK);
            b.setBackground(shape(filter.equals(kind) ? NAVY : CREAM, 14, true));
            b.setOnClickListener(v -> {filter=kind;showPage(1);});
            choices.addView(b, new LinearLayout.LayoutParams(0, dp(48), 1));
        }
        EditText search = new EditText(this);
        search.setSingleLine(true);search.setTextSize(14);
        search.setHint("処理名・エラー名で検索");
        search.setText(query);
        body.addView(search);
        LinearLayout results = column();body.addView(results);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s,int st,int c,int a){}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count){
                query=s.toString();fillResults(results);
            }
            @Override public void afterTextChanged(Editable e){}
        });
        fillResults(results);
        action(body, "診断ログをコピー", this::copyReport, true);
    }

    private void fillResults(LinearLayout container) {
        container.removeAllViews();
        int count=0;
        for (JSONObject event: DiagnosticLog.entries(this)) {
            String level=event.optString("level");
            if (!"ALL".equals(filter) && !filter.equals(level)) continue;
            if (!query.isEmpty() && !(event.optString("area")+" "+event.optString("operation")
                    +" "+event.optString("exception")).toLowerCase(Locale.ROOT)
                    .contains(query.toLowerCase(Locale.ROOT))) continue;
            eventCard(container,event);
            count++;
        }
        if(count==0)container.addView(text("該当する記録はない",15,INK,false));
    }

    private void detailLog() {
        heading(body,"詳細ログ");
        TextView log=text(DiagnosticLog.detailedReport(this),12,INK,false);
        log.setTextIsSelectable(true);
        log.setTypeface(Typeface.MONOSPACE);
        log.setPadding(dp(14),dp(12),dp(14),dp(12));
        log.setBackground(shape(0xff101f31,12,true));
        body.addView(log);
        action(body,"ログ全文をコピー",this::copyReport,true);
    }

    private void sharedReport() {
        heading(body,"共有レポート");
        body.addView(text("端末・OS・アプリ版・通信状態・エラーの種類と発生位置をまとめる。",14,INK,false));
        var preview = text("コピーする項目を選択してください。", 14, INK, false);
        body.addView(preview);
        action(body, "診断レポートをTXTで共有", this::prepareDiagnosticText, false);
        body.addView(text("共有前にログ内容を確認して。認証情報を含む診断データは送信しないで。",12,INK,false));
    }

    private void eventCard(LinearLayout root,JSONObject event) {
        String level=event.optString("level");
        int status="ERROR".equals(level)?RED:"RETRY".equals(level)?AMBER:GREEN;
        String tag="ERROR".equals(level)?"エラー":"RETRY".equals(level)?"再試行":"記録";
        LinearLayout card=column();
        card.setPadding(dp(16),dp(15),dp(16),dp(15));
        card.setBackground(shape(0xff101f31,18,true));
        card.setElevation(dp(2));
        LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);
        cp.topMargin=dp(14);root.addView(card,cp);

        LinearLayout titleRow=row();
        card.addView(titleRow,new LinearLayout.LayoutParams(-1,-2));
        TextView badge=text(tag,13,status,true);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(12),dp(5),dp(12),dp(5));
        badge.setBackground(shape("ERROR".equals(level)?0xffffe0d8:
                "RETRY".equals(level)?0xffffead8:0xffe2f2e8,9,false));
        titleRow.addView(badge);
        TextView title=text(event.optString("area"),17,INK,true);
        LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(0,-2,1f);
        tp.leftMargin=dp(12);titleRow.addView(title,tp);
        TextView chevron=text("›",28,COPPER,true);
        titleRow.addView(chevron);

        String exception=event.optString("exception");
        if(!exception.isEmpty()){
            TextView type=text(exception,17,COPPER,true);
            type.setTypeface(Typeface.create("serif",Typeface.BOLD));
            type.setPadding(dp(2),dp(10),0,0);
            card.addView(type);
        }
        TextView operation=text(event.optString("operation"),14,INK,false);
        operation.setPadding(dp(2),dp(5),0,dp(5));card.addView(operation);
        String when=CLOCK.format(Instant.ofEpochMilli(event.optLong("time")));
        card.addView(text("◷  "+when,12,0xffa8b9cb,false));
        card.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(event.optString("area")+"  ·  詳細")
                .setMessage(event.optString("operation")+"\\n"+event.optString("exception")
                        +"\\n"+event.optString("location")+"\\n\\n"+event.optString("trace"))
                .setPositiveButton("このエラーをコピー",(d,w)->copy(event.toString()))
                .setNegativeButton("閉じる",null).show());
        card.setContentDescription("診断記録 "+event.optString("area")+" "+event.optString("operation"));
    }
    private void stat(LinearLayout root,String name,int count,int color) {
        LinearLayout box=column();
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(4),dp(10),dp(4),dp(10));
        box.setBackground(shape(0xff101f31,11,true));
        LinearLayout.LayoutParams bp=new LinearLayout.LayoutParams(0,dp(96),1);
        bp.setMargins(dp(3),0,dp(3),0);
        root.addView(box,bp);
        box.addView(text(name,13,INK,true));
        TextView value=text(Integer.toString(count)+" 件",24,color,true);
        value.setGravity(Gravity.CENTER);
        box.addView(value);
    }
    private static final String[] REPORT_SECTIONS = {
            "診断レポート", "現在の割安候補一覧", "通知履歴", "通知・監視設定", "財務取得・判定状況", "エラー・保留理由"
    };

    private void copyReport() { copySection(0); }

    private void copySection(int section) {
        var context = getApplicationContext();
        new Thread(() -> {
            try {
                var now = Instant.now();
                var state = ScanWorker.prefs(context);
                var output = new StringBuilder("生成日時 ").append(CLOCK.format(now)).append(" JST");
                for (int i = 0; i < REPORT_SECTIONS.length; i++) {
                    if (section >= 0 && section != i) continue;
                    output.append("\n\n--- ").append(REPORT_SECTIONS[i]).append(" ---\n");
                    switch (i) {
                        case 0 -> output.append(DiagnosticLog.detailedReport(context));
                        case 1 -> {
                            var thresholds = ValueAlertMeter.Thresholds.read(state.getString(ValueAlertPreview.SETTINGS, ""));
                            var usNames = UsCompanyNames.read(context);
                            for (var market : ValueAlertPreview.Market.values()) {
                                var snapshot = ValueAlertPreview.history(state, market).latest();
                                output.append(market.label).append(" · 取引日 ")
                                        .append(snapshot == null ? "未確認" : snapshot.day()).append('\n');
                                if (snapshot == null) continue;
                                var prices = savedPrices(context, market, snapshot.day());
                                for (var entry : new java.util.TreeMap<>(snapshot.rows()).entrySet()) {
                                    var row = entry.getValue();
                                    var score = row.score();
                                    int level = score.level(thresholds);
                                    if (row.shares() <= 0 || score.confirmed() < 2 || level <= 0) continue;
                                    String code = entry.getKey();
                                    if (market == ValueAlertPreview.Market.US) code = code.substring(code.lastIndexOf(':') + 1);
                                    String name = row.name().isEmpty() && market == ValueAlertPreview.Market.US
                                            ? usNames.getOrDefault(code, "") : row.name();
                                    output.append(code).append(" · ").append(name.isEmpty() ? "名称未確認" : name)
                                            .append(" · ").append(prices.getOrDefault(code, "終値未照合"))
                                            .append(" · ").append(ValueAlertMeter.LABELS.get(level)).append(" · ")
                                            .append(row.shares()).append("株 · ").append(score.points()).append("点 · ")
                                            .append(score.evidence().isEmpty() ? "詳細根拠の記録なし" : score.evidence()).append('\n');
                                }
                            }
                        }
                        case 2 -> {
                            List<NotificationHistory.Entry> entries;
                            try {
                                entries = NotificationHistory.recent(NotificationHistory.file(context), now.toEpochMilli());
                            } catch (java.io.IOException unavailable) {
                                output.append("通知履歴の読み取りに失敗。診断を確認してください。");
                                continue;
                            }
                            for (var row : RecentAlerts.rows(entries, now.atZone(RecentAlerts.JAPAN).toLocalDate(),
                                    UsCompanyNames.read(context))) {
                                output.append("Android投稿記録 · ").append(row.postedDay()).append(' ')
                                        .append(row.time()).append(" JST · ").append(row.grade())
                                        .append(" · ").append(row.detail()).append('\n');
                            }
                        }
                        case 3 -> output.append(ScanWorker.alertBlockReason(context)).append("\n通知希望 ")
                                .append(ScanWorker.notificationsRequested(context))
                                .append("\nOSを含む通知可否 ").append(ScanWorker.alertsEnabled(context))
                                .append("\n割安通知方式 ").append(state.getBoolean(ValueAlertPreview.LIVE, true))
                                .append("\n段階の設定 ").append(ValueAlertMeter.Thresholds.read(
                                        state.getString(ValueAlertPreview.SETTINGS, "")).encode())
                                .append("\n市場別保存日・更新状態\n").append(DiagnosticLog.savedMarketSummary(context));
                        case 4 -> output.append(DiagnosticLog.savedMarketSummary(context));
                        case 5 -> {
                            output.append(DiagnosticLog.savedMarketSummary(context)).append('\n');
                            for (var event : DiagnosticLog.entries(context)) {
                                if (!"INFO".equals(event.optString("level"))) output.append(event).append('\n');
                            }
                        }
                        default -> throw new IllegalArgumentException("Unknown report");
                    }
                }
                String report = DiagnosticLog.redact(output.toString());
                var textFile = report.length() > 350_000 ? writeReportText(context, report) : null;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (textFile == null) copy(report);
                    else new AlertDialog.Builder(this).setMessage("一括コピー上限を超えました。TXTとして共有できます。")
                            .setPositiveButton("TXTを共有", (dialog, which) -> shareReportText(textFile))
                            .setNegativeButton("閉じる", null).show();
                });
            } catch (java.io.IOException | RuntimeException failed) {
                runOnUiThread(() -> announce("保存済みレポートを読み込めなかった"));
            }
        }, "saved-report").start();
    }

    private static java.util.Map<String, String> savedPrices(android.content.Context context,
            ValueAlertPreview.Market market, java.time.LocalDate day) {
        var prices = new java.util.HashMap<String, String>();
        try {
            var directory = context.getNoBackupFilesDir();
            if (market == ValueAlertPreview.Market.US) {
                var file = new android.util.AtomicFile(new java.io.File(directory, "us-daily-closes.json"));
                var quote = new JSONObject(new String(UsDailyWorker.readQuote(file), java.nio.charset.StandardCharsets.UTF_8));
                if (!day.toString().equals(quote.getString("trading_date_et"))) return prices;
                UsDeviceFinancials.prices(quote.getJSONArray("closes")).forEach(
                        (code, price) -> prices.put(code, "USD " + price.toPlainString()));
            } else {
                String name = android.os.Build.VERSION.SDK_INT >= 35
                        ? "jpx-report-quotes-v1.json" : "jpx-report-compatible-v1.json";
                var cache = JpxQuoteCache.read(new android.util.AtomicFile(new java.io.File(directory, name)));
                var entry = cache.optJSONObject(day.toString());
                if (entry == null) return prices;
                String payload = entry.getString("payload");
                if (!UsReferenceAlerts.sha256(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .equals(entry.optString("sha256"))) return prices;
                var quote = new JSONObject(payload);
                if (!day.toString().equals(quote.getString("day"))) return prices;
                var rows = quote.getJSONArray("rows");
                for (int i = 0; i < rows.length(); i++) {
                    var row = rows.getJSONArray(i);
                    if (!row.isNull(2)) prices.put(row.getString(0), "JPY " + row.getString(2));
                }
            }
        } catch (java.io.IOException | org.json.JSONException | IllegalArgumentException unavailable) {
            prices.clear();
        }
        return prices;
    }

    private static java.io.File writeReportText(android.content.Context context, String report) throws java.io.IOException {
        var directory = new java.io.File(context.getCacheDir(), "shared-reports");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new java.io.IOException("Report directory unavailable");
        var previous = directory.listFiles();
        if (previous != null) {
            long cutoff = System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(1);
            for (var file : previous) if (file.lastModified() < cutoff) file.delete();
        }
        var file = java.io.File.createTempFile("valuehunter-", ".txt", directory);
        java.nio.file.Files.write(file.toPath(), report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return file;
    }

    private void copyQuickDiagnostic() {
        var context = getApplicationContext();
        new Thread(() -> {
            String report = DevelopmentDiagnostics.summary(context);
            runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) copy(report); });
        }, "quick-diagnostic").start();
    }

    private void prepareDevelopmentZip() {
        var context = getApplicationContext();
        new Thread(() -> {
            try {
                var file = DevelopmentDiagnostics.write(context);
                runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) shareReport(file, "application/zip"); });
            } catch (java.io.IOException | org.json.JSONException | RuntimeException unavailable) {
                runOnUiThread(() -> announce("完全診断ZIPを作成できなかった"));
            }
        }, "development-diagnostic").start();
    }

    private void prepareDiagnosticText() {
        var context = getApplicationContext();
        new Thread(() -> {
            try {
                var file = writeReportText(context, DiagnosticLog.detailedReport(context));
                runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) shareReportText(file); });
            } catch (java.io.IOException | RuntimeException unavailable) {
                runOnUiThread(() -> announce("TXTを作成できなかった"));
            }
        }, "diagnostic-text").start();
    }

    private void shareReportText(java.io.File file) { shareReport(file, "text/plain"); }

    private void shareReport(java.io.File file, String mimeType) {
        var uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".reports", file);
        var share = new Intent(Intent.ACTION_SEND).setType(mimeType)
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        share.setClipData(ClipData.newRawUri("共有レポート", uri));
        var chooser = Intent.createChooser(share, "共有レポートを共有");
        chooser.setClipData(share.getClipData());
        chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(chooser);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            announce("共有先を開けなかった");
        }
    }

    private void announce(String message) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
    }

    private void copy(String value) {
        try {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard == null || value.length() > 350_000) {
                announce("一括コピーの上限を超えたため、個別レポートをコピーしてください");
                return;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("他力本願寺 共有レポート", value));
            announce("レポートをコピーした");
        } catch (RuntimeException unavailable) {
            announce("コピーできなかった。個別レポートで再試行してください");
        }
    }
    private void heading(LinearLayout root,String title){
        TextView label=text(title,19,INK,true);
        label.setTypeface(Typeface.create("serif",Typeface.BOLD));
        label.setPadding(0,dp(22),0,dp(9));
        root.addView(label);
    }
    private void action(LinearLayout root,String title,Runnable run,boolean primary){
        Button button=new Button(this);button.setText(title);button.setAllCaps(false);
        button.setTextSize(15);button.setMinimumHeight(dp(54));
        button.setTextColor(primary?Color.WHITE:INK);
        button.setBackground(shape(primary?NAVY:0xff101f31,12,true));
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,dp(54));
        p.topMargin=dp(12);root.addView(button,p);
        button.setOnClickListener(v->run.run());
    }
    private TextView text(String value,int size,int color,boolean bold){
        TextView v=new TextView(this);v.setText(value);v.setTextSize(size);v.setTextColor(color);
        if(bold)v.setTypeface(size>=18?Typeface.create("serif",Typeface.BOLD):Typeface.DEFAULT,Typeface.BOLD);
        return v;
    }
    private LinearLayout column(){LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.VERTICAL);return v;}
    private LinearLayout row(){LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.HORIZONTAL);v.setGravity(Gravity.CENTER_VERTICAL);return v;}
    private GradientDrawable shape(int color,int radius,boolean stroke){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));
        if(stroke)d.setStroke(dp(1),OUTLINE);
        return d;
    }
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
}
