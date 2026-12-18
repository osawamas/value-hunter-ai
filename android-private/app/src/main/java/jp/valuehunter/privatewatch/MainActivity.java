package jp.valuehunter.privatewatch;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Html;
import android.text.method.LinkMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final String METER_DRAFT = "valueMeterDraft";
    private static final String PAUSED = "public_jpx_watch_paused";
    private static final int PAGE = 0xff071320;
    private static final int SURFACE = 0xff101f31;
    private static final int FOREST = 0xff091b2e;
    private static final int INK = 0xffedf1f7;
    private static final int MUTED = 0xffa8b9cb;
    private static final int LIGHT_TEXT = 0xfff8e1a0;
    private static final int ACCENT = 0xffefc760;
    private static final int OUTLINE = 0xff33465b;

    private ScrollView rootScroll;
    private View notificationSection;
    private View usSection;
    private SharedPreferences state;
    private ApprovedUi approvedUi;
    private View nativeLayout;
    private boolean nativeVisible;
    private boolean approvedSignage;
    private Switch monitorSwitch;
    private TextView monitorStatus;
    private final TextView[] phaseLabels = new TextView[4];
    private final android.widget.ProgressBar[] phaseSpinners = new android.widget.ProgressBar[4];
    private final BrandMarketGauge[] gauges = new BrandMarketGauge[2];
    private Switch notificationSwitch;
    private Switch notificationSoundSwitch;
    private Switch wakeScreen;
    private TextView marketMeters;
    private final Button[] resultBadges = new Button[3];
    private AlertDialog signage;
    private TextView signageStatus;
    private TextView notificationStatus;
    private TextView communicationStatus;
    private Switch networkSwitch;
    private Switch wifiSwitch;
    private AlertDialog communicationNotice;
    private AlertDialog valueMeterDialog;
    private ValueAlertMeter.Thresholds valueMeterDraft;
    private TextView lastCheck;
    private TextView detail;
    private TextView usDailyStatus;
    private Button notificationButton;
    private Button testNotificationButton;
    private boolean notificationTestPending;
    private boolean notificationWasBlocked;
    private Button checkNow;
    private Button showDetail;
    private Button jpxCoverageButton;
    private Button usCoverageButton;
    private TextView jpxCoverage;
    private TextView usCoverage;
    private Thread detailThread;
    private boolean communicationPreferenceSaved = true;
    private boolean savingCommunication;
    private static final java.util.concurrent.ExecutorService MARKET_SETTINGS =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private final android.os.Handler renderHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable pendingRender = this::render;
    private final SharedPreferences.OnSharedPreferenceChangeListener onChange = (prefs, name) -> queueRender();
    private final Runnable onRouteChange = this::queueRender;
    private boolean renderActive;
    private boolean statusReading;
    private boolean statusPending;

    private void queueRender() {
        renderHandler.removeCallbacks(pendingRender);
        renderHandler.post(pendingRender);
    }


    private final Runnable sendTestNotification = () -> {
        notificationTestPending = false;
        if (!ScanWorker.testNotification(this) && ScanWorker.notificationsRequested(this)) {
            Toast.makeText(this, "テスト通知を出せなかった。端末の通知設定を確認", Toast.LENGTH_LONG).show();
        }
        render();
    };

    private boolean opening;

    private boolean launcherEntry(Intent intent) {
        var component = intent.getComponent();
        return component != null && component.getClassName().equals("jp.valuehunter.privatewatch.SplashActivity");
    }

    private void recordLaunch(String event) {
        var context = getApplicationContext();
        String entry = "MainActivity task=" + getTaskId() + " " + event;
        android.util.Log.i("VhCinematic", entry);
        MARKET_SETTINGS.execute(() -> DiagnosticLog.record(context, DiagnosticLog.Area.STARTUP, entry));
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        boolean launcher = launcherEntry(getIntent());
        boolean fromHistory = (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        opening = launcher && saved == null && !fromHistory && isTaskRoot()
                && getIntent().getStringExtra("focus") == null;
        recordLaunch("create launcher=" + launcher + " root=" + isTaskRoot()
                + " restored=" + (saved != null) + " history=" + fromHistory + " opening=" + opening);
        if (launcher && saved == null && !isTaskRoot()) {
            finish();
            return;
        }
        getWindow().setStatusBarColor(FOREST);
        getWindow().setNavigationBarColor(PAGE);
        getWindow().getDecorView().setSystemUiVisibility(0);
        state = ScanWorker.prefs(this);
        var application = getApplicationContext();
        MARKET_SETTINGS.execute(() -> ScanWorker.cancelLegacyApiWork(application));

        var scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(PAGE);
        var content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, 0, 0, dp(24));
        int availableWidth = getResources().getConfiguration().screenWidthDp;
        int contentWidth = availableWidth > 620 ? dp(620) : ScrollView.LayoutParams.MATCH_PARENT;
        scroll.addView(content, new ScrollView.LayoutParams(contentWidth,
                ScrollView.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        rootScroll=scroll;
        LinearLayout shell=new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(PAGE);
        shell.addView(scroll,new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,0,1f));
        shell.addView(BrandNav.create(this,"ホーム"),new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT));
        setContentView(shell);
        nativeLayout = shell;

        content.addView(BrandHeader.create(this),new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT));
        var hero = section(content, FOREST, false);
        hero.setBackgroundColor(FOREST);
        monitorStatus = label(hero, "", 15, ACCENT, true, 10);
        label(hero, "新しく条件に入った銘柄を無音で通知", 13, LIGHT_TEXT, false, 5);

        var dashboard = section(content, SURFACE, true);
        label(dashboard, "相場監視ダッシュボード", 20, ACCENT, true, 0);
        String[] phases = {"データ収集", "割安判定", "結果整理", "通知・保存"};
        int[] colors = {0xff38f49a, 0xff45c7ff, 0xfff1c760, 0xffc78cff};
        var phaseRow = new LinearLayout(this);
        phaseRow.setOrientation(getResources().getConfiguration().screenWidthDp < 420
                ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        place(dashboard, phaseRow, 8);
        for (int i = 0; i < phases.length; i++) {
            var stage = new TextView(this);
            stage.setText("◉ " + phases[i]);
            stage.setContentDescription(phases[i]);
            stage.setTextColor(colors[i]);
            stage.setPadding(dp(6), dp(7), dp(6), dp(7));
            stage.setTextSize(13);
            var cell = new LinearLayout(this);
            cell.setGravity(Gravity.CENTER_VERTICAL);
            var spinner = new android.widget.ProgressBar(this);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(colors[i]));
            spinner.setVisibility(View.GONE);
            cell.addView(spinner, new LinearLayout.LayoutParams(dp(22), dp(22)));
            cell.addView(stage);
            phaseRow.addView(cell, phaseRow.getOrientation() == LinearLayout.VERTICAL
                    ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1f));
            phaseLabels[i] = stage;
            phaseSpinners[i] = spinner;
        }
        var meters = new LinearLayout(this);
        place(dashboard, meters, 8);
        gauges[0] = new BrandMarketGauge(this, "日本株", colors[0]);
        gauges[1] = new BrandMarketGauge(this, "米国株", colors[1]);
        for (var gauge : gauges) meters.addView(gauge, new LinearLayout.LayoutParams(0, dp(116), 1f));
        marketMeters = label(dashboard, "", 14, LIGHT_TEXT, false, 8);
        for (int i = 0; i < resultBadges.length; i++) {
            var badge = button(dashboard, ValueAlertMeter.LABELS.get(i + 1), PAGE, 5);
            badge.setTextColor(new int[]{0xff50e99f, 0xffefca68, 0xffff737a}[i]);
            badge.setOnClickListener(v -> startActivity(new Intent(this, CurrentCandidatesActivity.class)));
            resultBadges[i] = badge;
        }
        button(dashboard, "初期設定・確認", PAGE, 6).setOnClickListener(v -> showSetupWizard());
        button(dashboard, "相場監視 司令室", PAGE, 6).setOnClickListener(v -> showSignage());

        if (getResources().getConfiguration().screenHeightDp < 400) {
            content.removeView(hero);
            content.addView(hero, 2);
        }
        var communication = section(content, SURFACE, true);
        networkSwitch = optionSwitch(communication, "相場データの通信", MarketNetwork.requested());
        wifiSwitch = optionSwitch(communication, "Wi-Fi接続時のみ更新", MarketNetwork.wifiOnly());
        communicationStatus = label(communication, "", 13, MUTED, false, 5);
        networkSwitch.setOnClickListener(view -> applyMarketNetworkPreference(networkSwitch.isChecked()));
        wifiSwitch.setOnClickListener(view -> {
            communicationPreferenceSaved = MarketNetwork.setWifiOnly(this, wifiSwitch.isChecked());
            DiagnosticLog.record(this, DiagnosticLog.Area.NETWORK,
                    "Wi-Fi限定の設定" + (communicationPreferenceSaved ? "を変更" : "を保存できず")
                            + " · " + DiagnosticLog.route());
            // Replace saved jobs so their network constraint matches the selected mode.
            androidx.work.WorkManager.getInstance(this).cancelAllWork();
            scheduleMarketChecks();
            render();
        });
        var alpacaWatch = optionSwitch(communication, "Alpaca 米国株の日中監視",
                state.getBoolean("alpaca-intraday-enabled", true));
        alpacaWatch.setOnCheckedChangeListener((view, checked) ->
                state.edit().putBoolean("alpaca-intraday-enabled", checked).apply());
        button(communication, "Stockdio / Alpaca 接続設定", PAGE, 5)
                .setOnClickListener(view -> marketDataCredentials());
        button(communication, "SEC財務取得用の連絡先メールを設定", PAGE, 5)
                .setOnClickListener(view -> showSecContactSettings());
        label(communication, SecAccess.validEmail(SecAccess.contact(this))
                ? "SEC連絡先: 設定済み" : "SEC連絡先: 未設定（米国株財務の取得には設定が必要）",
                13, MUTED, false, 5);
        button(communication, "EDINET財務補完用APIキーを設定", PAGE, 5)
                .setOnClickListener(view -> showEdinetSettings());
        button(communication, "通信量について", PAGE, 5).setOnClickListener(view -> showCommunicationNotice(false));

        var notifications = section(content, SURFACE, true);
        notificationSection=notifications;
        label(notifications, "通知", 19, INK, true, 0);
        notificationSwitch = optionSwitch(notifications, "通知", ScanWorker.notificationsRequested(this));
        notificationSwitch.setOnCheckedChangeListener((view, checked) -> {
            ScanWorker.setNotificationsRequested(state, checked);
            logSetting(DiagnosticLog.Area.ALERT, checked ? "設定で通知オン" : "設定で通知オフ");
        });
        notificationSoundSwitch = optionSwitch(notifications, "通知音あり",
                ScanWorker.notificationSoundRequested(this));
        notificationSoundSwitch.setOnCheckedChangeListener((view, checked) -> {
            ScanWorker.setNotificationSoundRequested(state, checked);
            logSetting(DiagnosticLog.Area.ALERT, checked ? "通知音: あり" : "通知音: 無音");
            render();
        });
        var oldBell = optionSwitch(notifications, "通知音を寺の鐘にする（標準は賽銭）",
                state.getBoolean("use_old_bell", false));
        oldBell.setOnCheckedChangeListener((view, checked) ->
                state.edit().putBoolean("use_old_bell", checked).apply());
        label(notifications, "オフ：無音通知。マナーモード時は端末の設定に従い無音になります。",
                13, MUTED, false, 5);
        wakeScreen = optionSwitch(notifications, "通知時に画面を点灯",
                state.getBoolean(NotificationScreenWake.ENABLED, true));
        wakeScreen.setOnCheckedChangeListener((view, checked) -> {
            state.edit().putBoolean(NotificationScreenWake.ENABLED, checked).apply();
            logSetting(DiagnosticLog.Area.WAKE, checked ? "設定で点灯オン" : "設定で点灯オフ");
        });
        notificationStatus = label(notifications, "", 13, MUTED, false, 5);
        notificationButton = button(notifications, "", PAGE, 7);
        notificationButton.setOnClickListener(view -> {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED
                    && !state.getBoolean("public_notification_permission_requested", false)) {
                state.edit().putBoolean("public_notification_permission_requested", true).apply();
                requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
            } else {
                openAlertSettings();
            }
        });
        testNotificationButton = button(notifications, "", PAGE, 5);
        testNotificationButton.setOnClickListener(view -> {
            notificationTestPending = true;
            render();
            Toast.makeText(this, "画面を消すと点灯も確認できる", Toast.LENGTH_SHORT).show();
            testNotificationButton.postDelayed(sendTestNotification, 5000);
        });
        button(notifications, "当日＋過去3日の通知銘柄一覧", PAGE, 5)
                .setOnClickListener(view -> startActivity(new Intent(this, RecentAlertsActivity.class)));
        button(notifications, "通知履歴（" + NotificationHistory.DAYS + "日間）", PAGE, 5)
                .setOnClickListener(view -> showNotificationHistory());
        button(notifications, "米国株の通知成績（試験）", PAGE, 5)
                .setOnClickListener(view -> showAlertOutcomes(AlertOutcomes.Market.US));
        button(notifications, "東証株の通知成績（試験）", PAGE, 5)
                .setOnClickListener(view -> showAlertOutcomes(AlertOutcomes.Market.JPX));
        var useMeter = optionSwitch(notifications, "割安メーターで通知", state.getBoolean(ValueAlertPreview.LIVE, true));
        useMeter.setOnCheckedChangeListener((view, checked) -> {
            state.edit().putBoolean(ValueAlertPreview.LIVE, checked)
                    .putLong(ScanWorker.FINANCIAL_ALERT_GENERATION,
                            state.getLong(ScanWorker.FINANCIAL_ALERT_GENERATION, 0) + 1).apply();
            logSetting(DiagnosticLog.Area.ALERT, checked ? "割安メーター通知オン" : "割安メーター通知オフ");
        });
        label(notifications, "オンで新規入り・昇格を3段階で通知。比較資料のある銘柄が対象。", 13, MUTED, false, 5);
        button(notifications, "割安アラートの境界", PAGE, 5)
                .setOnClickListener(view -> showValueAlertMeter());
        button(notifications, "デバッグ診断・エラー一覧", PAGE, 5)
                .setOnClickListener(view -> startActivity(new Intent(this, DebugDiagnosticsActivity.class)));

        button(notifications, "現在の米国株・割安候補一覧（通知なしでも確認）", PAGE, 5)
                .setOnClickListener(view -> startActivity(new Intent(this, CurrentCandidatesActivity.class)));

        button(notifications, "米国株の推定割安通知件数", PAGE, 5)
                .setOnClickListener(view -> {
                    int[] values = {0, 1, 3, 5, -1};
                    int savedLimit = state.getInt(UsEstimatedValue.LIMIT,
                            state.getBoolean(UsEstimatedValue.NOTIFY, false) ? 1 : 0);
                    int checked = 0;
                    for (int i = 0; i < values.length; i++) if (values[i] == savedLimit) checked = i;
                    new AlertDialog.Builder(this).setTitle("米国株の推定割安通知")
                            .setSingleChoiceItems(new String[]{"OFF", "1日最大1件", "1日最大3件", "1日最大5件",
                                    "条件を満たした新規候補すべて"}, checked, (dialog, choice) -> {
                                state.edit().putInt(UsEstimatedValue.LIMIT, values[choice]).apply();
                                dialog.dismiss();
                            }).setNegativeButton("閉じる", null).show();
                });
        button(notifications, "米国株の推定割安候補一覧", PAGE, 5)
                .setOnClickListener(view -> showEstimatedValue());

        var japan = section(content, SURFACE, true);
        label(japan, "日本株  ·  東証日報", 19, INK, true, 0);
        label(japan, "普通株の終値を一括取得 · 通期決算を順次自動取得", 13, MUTED, false, 5);
        label(japan, "PER・PBRから優先候補と参考候補を判定\n10万円以内で100株を優先", 13, MUTED, false, 7);

        monitorSwitch = optionSwitch(japan, "自動監視", !state.getBoolean(PAUSED, false));
        monitorSwitch.setOnCheckedChangeListener((view, checked) -> {
            state.edit().putBoolean(PAUSED, !checked).apply();
            JpxWatchWorker.setEnabled(this, checked);
            if (checked) JpxWatchWorker.checkNow(this);
            render();
        });

        checkNow = button(japan, "今すぐ更新", ACCENT, 3);
        checkNow.setOnClickListener(view -> {
            if (JpxWatchWorker.checkNow(this)) {
                lastCheck.setText("通信可能になり次第、東証日報を確認");
            }
        });

        var unitedStates = section(content, SURFACE, true);
        usSection=unitedStates;
        label(unitedStates, "米国株  ·  NYSE / Nasdaq", 17, INK, true, 0);
        usCoverage = label(unitedStates, "", 13, MUTED, false, 5);
        usCoverageButton = button(unitedStates, "米国株の未判定の内訳", PAGE, 4);
        usCoverageButton.setOnClickListener(view -> showCoverage(MarketCoverage.US, "米国株"));
        button(unitedStates, "参考予算候補一覧（銘柄・購入額）", PAGE, 4)
                .setOnClickListener(view -> showUsBudgetCandidates());
        usDailyStatus = label(unitedStates, "", 13, MUTED, false, 4);

        var singapore = section(content, SURFACE, true);
        label(singapore, "シンガポール株  ·  SGX", 17, INK, true, 0);
        label(singapore, "終値の自動監視は準備中", 13, MUTED, false, 4);

        var result = section(content, SURFACE, true);
        label(result, "最新の確認", 19, INK, true, 0);
        jpxCoverage = label(result, "", 13, MUTED, false, 5);
        jpxCoverageButton = button(result, "東証の未判定の内訳", PAGE, 4);
        jpxCoverageButton.setOnClickListener(view -> showCoverage(MarketCoverage.JPX, "東証"));
        lastCheck = label(result, "", 14, MUTED, false, 5);
        showDetail = button(result, "終値と判定の詳細", PAGE, 10);
        detail = label(result, "", 14, INK, false, 8);
        detail.setTextIsSelectable(true);
        detail.setMovementMethod(LinkMovementMethod.getInstance());
        detail.setVisibility(View.GONE);
        showDetail.setOnClickListener(view -> checkDetails());

        render();
        if (!MarketNetwork.noticeRequired(this)) installApprovedUi();
        scrollToFocus(getIntent().getStringExtra("focus"));
        String draft = saved == null ? null : saved.getString(METER_DRAFT);
        if (draft != null && !MarketNetwork.noticeRequired(this)) {
            showValueAlertMeter(ValueAlertMeter.Thresholds.read(draft));
        }
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        if (!opening || isFinishing()) return;
        opening = false;
        boolean wp100 = android.os.Build.MANUFACTURER.equalsIgnoreCase("OUKITEL")
                && android.os.Build.MODEL.replaceAll("[^A-Za-z0-9]", "").toUpperCase(java.util.Locale.ROOT)
                        .startsWith("WP100TITAN");
        recordLaunch("open " + (wp100 ? "Wp100VideoSplashActivity" : "LegacySplashActivity"));
        startActivity(new Intent(this, wp100 ? Wp100VideoSplashActivity.class : LegacySplashActivity.class));
        overridePendingTransition(0, 0);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (valueMeterDialog != null && valueMeterDialog.isShowing() && valueMeterDraft != null) {
            out.putString(METER_DRAFT, valueMeterDraft.encode());
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        recordLaunch("reuse launcher=" + launcherEntry(intent) + " opening=false");
        scrollToFocus(intent.getStringExtra("focus"));
    }
    private void scrollToFocus(String focus) {
        if (focus == null) return;
        if (approvedUi != null && !nativeVisible) {
            approvedUi.focus(focus);
            return;
        }
        if (rootScroll == null) return;
        if ("wizard".equals(focus) || "signage".equals(focus)) {
            rootScroll.post(() -> { if ("wizard".equals(focus)) showSetupWizard(); else showSignage(); });
            return;
        }
        View target="us".equals(focus)?usSection:"notifications".equals(focus)?notificationSection:null;
        rootScroll.post(()->rootScroll.smoothScrollTo(0,target==null?0:target.getTop()));
    }

    @Override protected void onStart() {
        super.onStart();
        if (isFinishing()) return;
        renderActive = true;
        render();
        state.registerOnSharedPreferenceChangeListener(onChange);
        MarketNetwork.addListener(onRouteChange);
        MarketUpdate.addListener(onRouteChange);
        if (MarketNetwork.noticeRequired(this)) showCommunicationNotice(true);
        scheduleMarketChecks();
    }

    private void applyMarketNetworkPreference(boolean allowed) {
        if (savingCommunication) return;
        savingCommunication = true;
        if (!allowed) {
            MarketNetwork.stopImmediately();
            checkNow.setEnabled(false);
            showDetail.setEnabled(false);
        }
        networkSwitch.setEnabled(false);
        wifiSwitch.setEnabled(false);
        var application = getApplicationContext();
        boolean watchJpx = monitorSwitch.isChecked();
        MARKET_SETTINGS.execute(() -> {
            boolean saved = MarketNetwork.setAllowed(application, allowed);
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                savingCommunication = false;
                communicationPreferenceSaved = saved;
                if (!MarketNetwork.requested() && detailThread != null) {
                    detailThread.interrupt();
                    detail.setText("通信を停止した");
                }
                if (MarketNetwork.noticeRequired(this)) showCommunicationNotice(true);
                else if (approvedUi == null && saved) {
                    installApprovedUi();
                    scrollToFocus(getIntent().getStringExtra("focus"));
                }
                render();
            });
            DiagnosticLog.record(application, DiagnosticLog.Area.NETWORK,
                    "相場通信の設定" + (saved ? "を変更" : "を保存できず") + " · " + DiagnosticLog.route());
            if (MarketNetwork.requested()) scheduleMarketChecks(application, watchJpx);
            else androidx.work.WorkManager.getInstance(application).cancelAllWork();
        });
    }

    private void showSecContactSettings() {
        var field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        field.setText(SecAccess.contact(this));
        field.setHint("contact@example.com");
        var dialog = new AlertDialog.Builder(this)
                .setTitle("SEC財務取得用メールアドレス")
                .setMessage("米国SECから財務を取得するための連絡先です。通知やアカウント登録には使いません。日本株のみ利用する場合は省略でき、後から設定できます。")
                .setView(field)
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", null)
                .create();
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                    var address = field.getText().toString().trim();
                    if (!SecAccess.validEmail(address)) {
                        field.setError("メールアドレスの形式を確認してください");
                        return;
                    }
                    if (!state.edit().putString(SecAccess.CONTACT_KEY, address).commit()) {
                        Toast.makeText(this, "SEC連絡先を保存できなかった", Toast.LENGTH_LONG).show();
                        return;
                    }
                    DiagnosticLog.record(this, DiagnosticLog.Area.US_FINANCE, "SEC連絡先を端末に設定");
                    if (MarketNetwork.requested()) UsSecFinanceWorker.contactUpdated(this);
                    Toast.makeText(this, MarketNetwork.requested() ? "保存しました。通信条件が整い次第、米国株財務を確認します。"
                            : "保存しました。相場通信を再開すると取得できます。", Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                    render();
                });
    }

    private void showEdinetSettings() {
        var field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setSaveEnabled(false);
        field.setHint("EDINET APIキー");
        if (android.os.Build.VERSION.SDK_INT >= 26)
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        var dialog = new AlertDialog.Builder(this)
                .setTitle("EDINET APIキー")
                .setMessage((EdinetCredentials.load(this).isEmpty() ? "未設定" : "設定済み")
                        + "。任意の財務補完用です。現在は取得機能を開発中です。")
                .setView(field)
                .setNegativeButton("キャンセル", null)
                .setNeutralButton("削除", null)
                .setPositiveButton("保存", null)
                .create();
        if (dialog.getWindow() != null)
            dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        if (dialog.getWindow() != null)
            dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String key = field.getText().toString().trim();
            if (!EdinetCredentials.valid(key)) {
                field.setError("APIキーの形式を確認してください");
                return;
            }
            if (!EdinetCredentials.save(this, key)) {
                field.setError("APIキーを保存できませんでした");
                return;
            }
            field.setText("");
            Toast.makeText(this, "APIキーを端末に保存しました", Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(button -> {
            EdinetCredentials.clear(this);
            field.setText("");
            Toast.makeText(this, "APIキーを削除しました", Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
    }

    private void showEstimatedValue() {
        var dialog = new AlertDialog.Builder(this).setTitle("米国株の推定割安 · 参考評価")
                .setNegativeButton("閉じる", null);
        var file = new android.util.AtomicFile(new java.io.File(getNoBackupFilesDir(), UsEstimatedValue.SNAPSHOT));
        try {
            var snapshot = new org.json.JSONObject(new String(UsDailyWorker.readQuote(file),
                    java.nio.charset.StandardCharsets.UTF_8));
            var rows = snapshot.getJSONArray("candidates");
            if (rows.length() == 0) {
                dialog.setMessage(snapshot.getString("trade_date") + " · 推定割安候補なし").show();
                return;
            }
            var names = UsCompanyNames.read(this);
            var lines = new String[rows.length()];
            for (int i = 0; i < rows.length(); i++) {
                var row = rows.getJSONObject(i);
                String symbol = row.getString("symbol");
                String name = names.getOrDefault(symbol, symbol);
                lines[i] = name + (name.equals(symbol) ? "" : " (" + symbol + ")")
                        + " · " + row.getInt("quantity") + "株 · 信頼度 " + row.getInt("confidence");
            }
            dialog.setItems(lines, (ignored, position) -> new AlertDialog.Builder(this).setTitle(lines[position])
                    .setMessage(UsEstimatedValue.detail(rows.optJSONObject(position)))
                    .setPositiveButton("閉じる", null).show()).show();
        } catch (java.io.FileNotFoundException absent) {
            dialog.setMessage("次回の米国株更新で一次評価が保存されます。").show();
        } catch (java.io.IOException | org.json.JSONException invalid) {
            dialog.setMessage("保存した一次評価を読み込めませんでした。").show();
        }
    }

    private void showCommunicationNotice(boolean firstLaunch) {
        if (communicationNotice != null && communicationNotice.isShowing()) return;
        var notice = new AlertDialog.Builder(this).setTitle("通信量について").setMessage(
                "通信量に上限がある回線や従量制のモバイル回線では、インストールや相場監視はおすすめしません。"
                        + "\n\nWi-Fiやデータ無制限の回線での利用をおすすめします。"
                        + "\n\n相場監視は株価や財務データを繰り返し取得します。通信設定はあとから変更できます。");
        if (firstLaunch) {
            notice.setCancelable(false)
                    .setNegativeButton("通信オフで使う", (dialog, which) -> applyMarketNetworkPreference(false))
                    .setPositiveButton("相場通信をオン", (dialog, which) -> applyMarketNetworkPreference(true));
        } else {
            notice.setPositiveButton("閉じる", null);
        }
        communicationNotice = notice.show();
    }

    private void marketDataCredentials() {
        var content = new android.widget.LinearLayout(this);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        content.setPadding(24, 8, 24, 8);
        var stockdio = credentialField(content, "Stockdio App Key");
        var alpacaId = credentialField(content, "Alpaca Key ID");
        var alpacaSecret = credentialField(content, "Alpaca Secret");
        var status = new android.widget.TextView(this);
        content.addView(status);
        var context = getApplicationContext();
        var dialog = new android.app.AlertDialog.Builder(this).setTitle("市場データ接続")
                .setView(content).setNegativeButton("閉じる", null)
                .setPositiveButton("保存・接続テスト", null)
                .setNeutralButton("キーを削除", null).create();
        dialog.show();
        if (dialog.getWindow() != null)
            dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        var state = ScanWorker.prefs(context);
        MARKET_SETTINGS.execute(() -> {
            boolean jp = !EdinetCredentials.load(context, IntradayMarketData.STOCKDIO).isEmpty();
            boolean us = !EdinetCredentials.load(context, IntradayMarketData.ALPACA_ID).isEmpty()
                    && !EdinetCredentials.load(context, IntradayMarketData.ALPACA_SECRET).isEmpty();
            runOnUiThread(() -> status.setText("Stockdio " + (jp ? "保存済み" : "未設定")
                    + " · Alpaca " + (us ? "保存済み" : "未設定")));
        });
        dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            MARKET_SETTINGS.execute(() -> {
                EdinetCredentials.clear(context, IntradayMarketData.STOCKDIO);
                EdinetCredentials.clear(context, IntradayMarketData.ALPACA_ID);
                EdinetCredentials.clear(context, IntradayMarketData.ALPACA_SECRET);
                runOnUiThread(() -> {
                    stockdio.setText(""); alpacaId.setText(""); alpacaSecret.setText("");
                    status.setText("保存済みキーを削除しました");
                    render();
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                });
            });
        });
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String jp = stockdio.getText().toString().trim();
            String id = alpacaId.getText().toString().trim();
            String secret = alpacaSecret.getText().toString().trim();
            if ((!jp.isEmpty() && !EdinetCredentials.valid(jp))
                    || ((!id.isEmpty() || !secret.isEmpty())
                        && (!EdinetCredentials.valid(id) || !EdinetCredentials.valid(secret)))) {
                status.setText("キーの形式を確認してください。AlpacaはIDとSecretの両方が必要です。");
                return;
            }
            stockdio.setText(""); alpacaId.setText(""); alpacaSecret.setText("");
            view.setEnabled(false);
            status.setText("保存・接続を確認中");
            MARKET_SETTINGS.execute(() -> {
                boolean saved = jp.isEmpty() || EdinetCredentials.save(context, IntradayMarketData.STOCKDIO, jp);
                if (!id.isEmpty()) {
                    if (EdinetCredentials.save(context, IntradayMarketData.ALPACA_ID, id)
                            && EdinetCredentials.save(context, IntradayMarketData.ALPACA_SECRET, secret)) {
                        state.edit().remove("intraday-auth-blocked-us").commit();
                    } else {
                        EdinetCredentials.clear(context, IntradayMarketData.ALPACA_ID);
                        EdinetCredentials.clear(context, IntradayMarketData.ALPACA_SECRET);
                        saved = false;
                    }
                }
                if (!jp.isEmpty() && saved) state.edit().remove("intraday-auth-blocked-japan").commit();
                String result = saved ? testMarketData(context) : "キーの保存に失敗しました";
                IntradayWatchWorker.schedule(context);
                runOnUiThread(() -> { status.setText(result); view.setEnabled(true); render(); });
            });
        });
    }

    private android.widget.EditText credentialField(android.widget.LinearLayout content, String hint) {
        var input = new android.widget.EditText(this);
        input.setHint(hint);
        input.setSingleLine(true);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        content.addView(input);
        return input;
    }

    private static String testMarketData(android.content.Context context) {
        if (!MarketNetwork.allowed()) return "保存済み · 通信を許可すると接続試験できます";
        var jp = EdinetCredentials.load(context, IntradayMarketData.STOCKDIO);
        var id = EdinetCredentials.load(context, IntradayMarketData.ALPACA_ID);
        var secret = EdinetCredentials.load(context, IntradayMarketData.ALPACA_SECRET);
        String jpx = "未設定";
        String us = "未設定";
        if (!jp.isEmpty()) {
            try {
                IntradayMarketData.japan(context, java.time.LocalDate.now(IntradayMarketData.TOKYO), java.util.Set.of(), jp);
                jpx = "応答確認済み";
            } catch (Exception unavailable) {
                jpx = unavailable instanceof IntradayMarketData.HttpFailure http ? "HTTP " + http.code : "応答を確認できず";
            }
        }
        if (!id.isEmpty() && !secret.isEmpty()) {
            try {
                var end = java.time.Instant.now().minusSeconds(900);
                IntradayMarketData.bars(java.util.List.of("AAPL"), end.minusSeconds(3600), end, "", id, secret)
                        .getJSONObject("bars");
                us = "IEX応答確認済み";
            } catch (Exception unavailable) {
                us = unavailable instanceof IntradayMarketData.HttpFailure http ? "HTTP " + http.code : "応答を確認できず";
            }
        }
        return "Stockdio " + jpx + " · Alpaca " + us;
    }

    private void scheduleMarketChecks() {
        if (!MarketNetwork.requested()) return;
        var application = getApplicationContext();
        boolean watchJpx = monitorSwitch.isChecked();
        MARKET_SETTINGS.execute(() -> scheduleMarketChecks(application, watchJpx));
    }

    private static void scheduleMarketChecks(android.content.Context context, boolean watchJpx) {
        if (!MarketNetwork.requested()) return;
        if (watchJpx || JpxWatchWorker.enabled(context)) {
            JpxWatchWorker.setEnabled(context, watchJpx);
            if (watchJpx && !MarketCoverage.JPX.available(ScanWorker.prefs(context))) {
                JpxWatchWorker.ensureInitialCheck(context);
            }
        }
        UsDailyWorker.schedule(context);
        UsListingArchiveWorker.schedule(context);
        IntradayWatchWorker.schedule(context);
    }

    @Override protected void onResume() {
        super.onResume();
        if (isFinishing()) return;
        resumePendingAlerts();
        if (approvedSignage) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        render();
    }

    @Override protected void onStop() {
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        renderActive = false;
        renderHandler.removeCallbacks(pendingRender);
        if (state != null) state.unregisterOnSharedPreferenceChangeListener(onChange);
        MarketNetwork.removeListener(onRouteChange);
        MarketUpdate.removeListener(onRouteChange);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (detailThread != null) detailThread.interrupt();
        if (communicationNotice != null) communicationNotice.dismiss();
        if (valueMeterDialog != null) valueMeterDialog.dismiss();
        if (testNotificationButton != null) testNotificationButton.removeCallbacks(sendTestNotification);
        if (approvedUi != null) approvedUi.close();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == 1) resumePendingAlerts();
        render();
    }

    private void resumePendingAlerts() {
        boolean blocked = !ScanWorker.systemAllowsAlerts(this);
        if (notificationWasBlocked && !blocked && ScanWorker.notificationsRequested(this) && MarketNetwork.allowed()) {
            JpxWatchWorker.checkNow(this);
            if (UsDailyWorker.hasPendingFinancialAlert(state)) UsSecFinanceWorker.ensureScheduled(this);
        }
        notificationWasBlocked = blocked;
    }

    private void render() {
        if (!renderActive) return;
        if (approvedUi == null || nativeVisible) renderDashboard();
        jpxCoverage.setText(MarketCoverage.JPX.summary(state));
        usCoverage.setText(MarketCoverage.US.summary(state));
        jpxCoverageButton.setEnabled(MarketCoverage.JPX.available(state));
        usCoverageButton.setEnabled(MarketCoverage.US.available(state));
        refreshUsStatus();
        boolean connected = MarketNetwork.allowed();
        boolean awaitingNotice = MarketNetwork.noticeRequired(this);
        networkSwitch.setChecked(MarketNetwork.requested());
        networkSwitch.setEnabled(!awaitingNotice && !savingCommunication);
        wifiSwitch.setChecked(MarketNetwork.wifiOnly());
        wifiSwitch.setEnabled(!awaitingNotice && !savingCommunication);
        boolean active = monitorSwitch.isChecked();
        String status = !MarketNetwork.requested() ? "通信オフ · 自動更新・手動更新を停止中"
                : MarketNetwork.waitingForWifi() ? "Wi-Fi接続待ち · 更新を一時停止中"
                : MarketNetwork.wifiOnly() ? "Wi-Fi接続中 · 相場データの取得を許可" : "相場データの取得を許可";
        communicationStatus.setText(communicationPreferenceSaved ? status : status + "\n設定を保存できなかった");
        monitorStatus.setText(MarketNetwork.waitingForWifi() ? "○  Wi-Fi接続待ち · 保存済みの結果を表示中"
                : !connected ? "○  通信オフ · 保存済みの結果を表示中" : active ? "●  東証日報の自動監視中"
                + (Build.VERSION.SDK_INT < 35 ? "（互換モード）" : "") : "○  日本株の自動監視を停止中");
        checkNow.setEnabled(connected && active);
        showDetail.setEnabled(connected && detailThread == null);
        boolean requested = ScanWorker.notificationsRequested(this);
        boolean permitted = ScanWorker.systemAllowsAlerts(this);
        notificationSoundSwitch.setEnabled(requested);
        notificationSoundSwitch.setChecked(ScanWorker.notificationSoundRequested(this));
        if (!requested && notificationTestPending) {
            testNotificationButton.removeCallbacks(sendTestNotification);
            notificationTestPending = false;
        }
        notificationStatus.setText(!requested ? "通知と点灯は停止中"
                : permitted ? "通知は有効" : "端末側で通知を許可すると受け取れる");
        notificationButton.setText(permitted ? "端末の通知設定" : "端末で通知を許可する");
        testNotificationButton.setEnabled(requested && permitted && !notificationTestPending);
        testNotificationButton.setText(notificationTestPending ? "テスト通知を予約中" : "5秒後にテスト通知");
        String report = JpxWatchWorker.displayStatus(state);
        if (active) report = JpxWatchWorker.displayFreshness(state) + (report.isEmpty() ? "" : "\n" + report);
        String update = active ? MarketUpdate.JPX.display(state) : "";
        if (!update.isEmpty()) report = update + (report.isEmpty() ? "" : "\n" + report);
        lastCheck.setText(!report.isEmpty() ? report : !connected ? "保存済みの確認結果はまだない"
                : active ? "初回の東証日報を確認待ち" : "自動監視をオンにすると確認を開始");
        if (approvedUi != null) approvedUi.refresh();
    }

    private void logSetting(DiagnosticLog.Area area, String event) {
        var context = getApplicationContext();
        MARKET_SETTINGS.execute(() -> DiagnosticLog.record(context, area, event));
    }

    private void refreshUsStatus() {
        if (statusReading) {
            statusPending = true;
            return;
        }
        statusReading = true;
        boolean refreshBadges = approvedUi == null || nativeVisible;
        var context = getApplicationContext();
        new Thread(() -> {
            String result;
            try {
                var status = new StringBuilder(UsListingArchiveWorker.displayStatus(state, java.time.Instant.now()))
                        .append('\n');
                appendUpdateStatus(status, "終値", MarketUpdate.US_CLOSE.display(state));
                appendUpdateStatus(status, "財務", MarketUpdate.US_FINANCE.display(state));
                result = status.append(UsDailyWorker.displayStatus(context, state)).toString();
            } catch (RuntimeException unavailable) {
                result = "米国株の保存状態を再確認中";
            }
            final String status = result;
            int[] badges = refreshBadges ? readBadgeCounts() : null;
            runOnUiThread(() -> {
                statusReading = false;
                if (!renderActive || isFinishing() || isDestroyed()) return;
                usDailyStatus.setText(status);
                if (refreshBadges) showBadgeCounts(badges);
                if (statusPending) {
                    statusPending = false;
                    refreshUsStatus();
                }
            });
        }, "market-status-summary").start();
    }

    private void installApprovedUi() {
        // The legacy settings still expose every advanced operation to the user.
        button((LinearLayout) rootScroll.getChildAt(0), "採用済み画面に戻る", PAGE, 5)
                .setOnClickListener(v -> hideNativeSettings());
        try {
            approvedUi = new ApprovedUi(this);
            addContentView(approvedUi.view, new android.view.ViewGroup.LayoutParams(-1, -1));
            nativeLayout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        } catch (RuntimeException unavailable) {
            if (approvedUi != null) approvedUi.close();
            approvedUi = null;
        }
    }

    void approvedFallback() {
        if (approvedUi == null) return;
        nativeVisible = true;
        approvedUi.view.setVisibility(View.GONE);
        nativeLayout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        render();
    }

    private void hideNativeSettings() {
        if (approvedUi == null) return;
        if (!approvedUi.available()) return;
        nativeVisible = false;
        nativeLayout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        approvedUi.view.setVisibility(View.VISIBLE);
        approvedUi.refresh();
    }

    @Override public void onBackPressed() {
        if (approvedUi == null) {
            super.onBackPressed();
        } else if (nativeVisible) {
            hideNativeSettings();
        } else {
            approvedUi.back(super::onBackPressed);
        }
    }

    String approvedStatus() {
        return monitorStatus.getText() + " · " + notificationStatus.getText();
    }

    org.json.JSONObject approvedPreferences() throws org.json.JSONException {
        return new org.json.JSONObject().put("jp", monitorSwitch.isChecked())
                .put("notify", ScanWorker.notificationsRequested(this))
                .put("bell", ScanWorker.notificationSoundRequested(this))
                .put("wake", state.getBoolean(NotificationScreenWake.ENABLED, true))
                .put("wifi", MarketNetwork.wifiOnly()).put("stop", !MarketNetwork.requested())
                .put("motion", state.getBoolean("approved_ui_motion", true))
                .put("keep", state.getBoolean("brand_signage_keep_awake", false))
                .put("secConfigured", SecAccess.validEmail(SecAccess.contact(this)))
                .put("stockdioConfigured", EdinetCredentials.stored(this, IntradayMarketData.STOCKDIO))
                .put("alpacaConfigured", EdinetCredentials.stored(this, IntradayMarketData.ALPACA_ID)
                        && EdinetCredentials.stored(this, IntradayMarketData.ALPACA_SECRET))
                .put("alpacaIntraday", state.getBoolean("alpaca-intraday-enabled", true));
    }

    private void showJpxIssuerReferences() {
        var dialog = new AlertDialog.Builder(this).setTitle("日本株の参考候補").setPositiveButton("閉じる", null);
        var savedDay = MarketCoverage.JPX.day(state);
        var file = new android.util.AtomicFile(new java.io.File(getNoBackupFilesDir(), "jpx-assessment.json"));
        var details = new java.util.ArrayList<String>();
        try {
            var snapshot = new org.json.JSONObject(new String(UsDailyWorker.readQuote(file),
                    java.nio.charset.StandardCharsets.UTF_8));
            var trial = snapshot.optJSONObject("issuer_totals_shadow");
            var rows = trial == null ? null : trial.optJSONObject("by_symbol");
            if (savedDay != null && savedDay.toString().equals(snapshot.optString("trading_date")) && rows != null) {
                for (var codes = rows.keys(); codes.hasNext();) {
                    String code = codes.next();
                    var row = rows.optJSONObject(code);
                    if (row == null || !row.optBoolean("additional_positive") || row.optInt("quantity") <= 0) continue;
                    details.add(code + " " + row.optString("company") + " · " + row.optInt("quantity") + "株");
                }
            }
        } catch (java.io.IOException | org.json.JSONException unavailable) {
            dialog.setMessage("同日の参考評価はまだ取得できていません。").show();
            return;
        }
        java.util.Collections.sort(details);
        dialog.setMessage(details.isEmpty() ? "同日の企業全体財務による新規参考候補はありません。"
                : "価格履歴と併せて、営業CF・営業利益の前年以上の水準を確認した参考候補です。"
                    + " 株式異動の照合は未完了です。\n\n" + String.join("\n", details)).show();
    }

    void approvedAction(String name, org.json.JSONObject data) {
        switch (name) {
            case "preferences", "wizard" -> {
                var edit = state.edit();
                if (data.opt("motion") instanceof Boolean motion) edit.putBoolean("approved_ui_motion", motion);
                if (data.opt("keep") instanceof Boolean keep) edit.putBoolean("brand_signage_keep_awake", keep);
                if (data.opt("alpacaIntraday") instanceof Boolean enabled)
                    edit.putBoolean("alpaca-intraday-enabled", enabled);
                if (data.opt("wake") instanceof Boolean wake) wakeScreen.setChecked(wake);
                if (name.equals("wizard") && !MarketNetwork.noticeRequired(this)) {
                    edit.putBoolean("brand_setup_confirmed", true);
                }
                edit.apply();
                if (MarketNetwork.noticeRequired(this)) return;
                if (data.opt("notify") instanceof Boolean alerts) notificationSwitch.setChecked(alerts);
                if (data.opt("bell") instanceof Boolean bell) notificationSoundSwitch.setChecked(bell);
                if (data.opt("jp") instanceof Boolean jp) monitorSwitch.setChecked(jp);
                if (data.opt("stop") instanceof Boolean stop && stop && MarketNetwork.requested()) {
                    applyMarketNetworkPreference(false);
                }
                if (data.opt("wifi") instanceof Boolean wifi && MarketNetwork.wifiOnly() != wifi) wifiSwitch.performClick();
                if (data.opt("stop") instanceof Boolean stop && !stop && !MarketNetwork.requested()) {
                    applyMarketNetworkPreference(true);
                }
                render();
            }
            case "display" -> {
                approvedSignage = data.optBoolean("sign") && data.optBoolean("keep");
                int flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
                if (approvedSignage) getWindow().addFlags(flag); else getWindow().clearFlags(flag);
                int base = View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
                getWindow().getDecorView().setSystemUiVisibility(data.optBoolean("sign")
                        ? base | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : base);
            }
            case "jpxIssuerReferences" -> showJpxIssuerReferences();
            case "diagnostics" -> startActivity(new Intent(this, DebugDiagnosticsActivity.class));
            case "history" -> startActivity(new Intent(this, RecentAlertsActivity.class));
            case "settings" -> {
                nativeVisible = true;
                approvedUi.view.setVisibility(View.GONE);
                nativeLayout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
                scrollToFocus("notifications");
            }
            case "notificationSettings" -> openAlertSettings();
            case "secContact" -> showSecContactSettings();
            case "marketDataCredentials" -> marketDataCredentials();
            case "battery" -> {
                try { startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (android.content.ActivityNotFoundException unavailable) {
                    startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
                }
            }
            default -> { }
        }
    }

    private void renderDashboard() {
        boolean connected = MarketNetwork.allowed();
        String jp = MarketUpdate.JPX.display(state);
        String us = MarketUpdate.US_CLOSE.display(state);
        String finance = MarketUpdate.US_FINANCE.display(state);
        boolean collecting = connected && (jp.startsWith("更新中") || us.startsWith("更新中"));
        boolean judging = connected && finance.startsWith("更新中");
        boolean failed = java.util.Arrays.stream(MarketFreshness.values()).anyMatch(market ->
                market.phase(state) == MarketFreshness.Phase.ERROR || market.phase(state) == MarketFreshness.Phase.NEXT_CHECK);
        String[] phases = {"データ収集", "割安判定", "結果整理", "通知・保存"};
        boolean[] running = {collecting, judging, false, false};
        boolean[] completed = {!jp.isEmpty() || !us.isEmpty(), !finance.isEmpty(),
                MarketCoverage.JPX.available(state) || MarketCoverage.US.available(state),
                NotificationHistory.file(this).isFile()};
        for (int i = 0; i < phases.length; i++) {
            String status = running[i] ? "実行中" : completed[i] ? "記録あり"
                    : !connected ? "通信停止" : i == 0 && failed ? "取得異常" : "待機";
            phaseLabels[i].setText("◉ " + phases[i] + " · " + status);
            phaseSpinners[i].setVisibility(running[i] ? View.VISIBLE : View.GONE);
        }
        String marketText = "日本株\n" + MarketCoverage.JPX.summary(state)
                + "\n\n米国株\n" + MarketCoverage.US.summary(state);
        gauges[0].update(MarketCoverage.JPX.summary(state));
        gauges[1].update(MarketCoverage.US.summary(state));
        marketMeters.setText(marketText);
        if (signageStatus != null) signageStatus.setText(marketText + "\n\n" + monitorStatus.getText());
    }

    private int[] readBadgeCounts() {
        int[] counts = new int[4];
        boolean available = false;
        var thresholds = ValueAlertMeter.Thresholds.read(state.getString(ValueAlertPreview.SETTINGS, ""));
        for (var market : ValueAlertPreview.Market.values()) {
            var latest = ValueAlertPreview.history(state, market).latest();
            if (latest == null) continue;
            available = true;
            for (var entry : latest.rows().values()) {
                if (entry.shares() > 0) counts[entry.score().level(thresholds)]++;
            }
        }
        return available ? counts : null;
    }

    private void showBadgeCounts(int[] counts) {
        for (int i = 0; i < resultBadges.length; i++) {
            resultBadges[i].setText(ValueAlertMeter.LABELS.get(i + 1) + " · "
                    + (counts != null ? counts[i + 1] + "件" : "未確認"));
        }
    }

    void showSetupWizard() {
        showSetupStep(0, new SetupDraft());
    }

    private final class SetupDraft {
        final boolean[] confirmed = new boolean[4];
        boolean alerts = ScanWorker.notificationsRequested(MainActivity.this);
        boolean bell = ScanWorker.notificationSoundRequested(MainActivity.this);
        boolean network = MarketNetwork.requested();
        boolean wifi = MarketNetwork.wifiOnly();
    }

    private void showSetupStep(int step, SetupDraft draft) {
        boolean[] confirmed = draft.confirmed;
        String[] titles = {"通知の設定", "省電力設定の確認", "監視市場・通信設定", "投資予算の確認"};
        var panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(18), dp(12), dp(18), dp(12));
        panel.addView(BrandEmblem.create(this), new LinearLayout.LayoutParams(dp(72), dp(72)));
        int reviewed = 0;
        for (boolean done : confirmed) if (done) reviewed++;
        label(panel, "初期設定 · " + reviewed + " / 4 項目確認", 16, ACCENT, true, 5);
        switch (step) {
            case 0 -> {
                var requested = optionSwitch(panel, "通知", draft.alerts);
                requested.setOnCheckedChangeListener((v, checked) -> draft.alerts = checked);
                var bell = optionSwitch(panel, "通知音あり", draft.bell);
                bell.setOnCheckedChangeListener((v, checked) -> draft.bell = checked);
                button(panel, "端末の通知設定", PAGE, 4).setOnClickListener(v -> openAlertSettings());
            }
            case 1 -> {
                var power = getSystemService(android.os.PowerManager.class);
                label(panel, power != null && power.isIgnoringBatteryOptimizations(getPackageName())
                        ? "電池の最適化 · 対象外" : "電池の最適化 · バックグラウンド制限を確認してください", 14, LIGHT_TEXT, false, 6);
                button(panel, "端末の電池設定", PAGE, 4).setOnClickListener(v -> {
                    var intent = new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                    try { startActivity(intent); } catch (android.content.ActivityNotFoundException unavailable) {
                        startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
                    }
                });
            }
            case 2 -> {
                label(panel, "日本株・米国株", 14, LIGHT_TEXT, false, 5);
                var network = optionSwitch(panel, "相場データの通信", draft.network);
                network.setOnCheckedChangeListener((v, checked) -> draft.network = checked);
                var wifi = optionSwitch(panel, "Wi-Fi接続時のみ更新", draft.wifi);
                wifi.setOnCheckedChangeListener((v, checked) -> draft.wifi = checked);
            }
            default -> label(panel, "投資予算 100,000円 · 現行判定の固定上限", 15, LIGHT_TEXT, false, 6);
        }
        var scroll = new ScrollView(this);
        scroll.addView(panel);
        var dialog = new AlertDialog.Builder(this).setTitle(titles[step]).setView(scroll)
                .setNegativeButton("閉じる", null)
                .setPositiveButton(step == 3 ? "確認を保存" : "確認して次へ", (d, which) -> {
                    confirmed[step] = true;
                    if (step < 3) showSetupStep(step + 1, draft);
                    else {
                        notificationSwitch.setChecked(draft.alerts);
                        notificationSoundSwitch.setChecked(draft.bell);
                        if (MarketNetwork.wifiOnly() != draft.wifi) wifiSwitch.performClick();
                        if (MarketNetwork.requested() != draft.network) applyMarketNetworkPreference(draft.network);
                        state.edit().putBoolean("brand_setup_confirmed", true).apply();
                    }
                });
        if (step > 0) dialog.setNeutralButton("戻る", (d, which) -> showSetupStep(step - 1, draft));
        dialog.show();
    }

    void showSignage() {
        if (signage != null && signage.isShowing()) return;
        var panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(18), dp(12), dp(18), dp(12));
        panel.addView(BrandEmblem.create(this), new LinearLayout.LayoutParams(dp(84), dp(84)));
        signageStatus = label(panel, "", 16, LIGHT_TEXT, false, 8);
        var keep = optionSwitch(panel, "スリープ防止", state.getBoolean("brand_signage_keep_awake", false));
        keep.setOnCheckedChangeListener((v, checked) -> {
            state.edit().putBoolean("brand_signage_keep_awake", checked).apply();
            panel.setKeepScreenOn(checked);
        });
        panel.setKeepScreenOn(keep.isChecked());
        var scroll = new ScrollView(this);
        scroll.addView(panel);
        signage = new AlertDialog.Builder(this).setTitle("相場監視 司令室").setView(scroll)
                .setPositiveButton("通常画面", null).create();
        signage.setOnDismissListener(d -> {
            panel.setKeepScreenOn(false);
            signageStatus = null;
        });
        renderDashboard();
        signage.show();
    }

    private static void appendUpdateStatus(StringBuilder target, String label, String status) {
        if (!status.isEmpty()) target.append(label).append(" · ").append(status).append('\n');
    }

    private void checkDetails() {
        if (detailThread != null || !MarketNetwork.allowed()) return;
        showDetail.setEnabled(false);
        detail.setVisibility(View.VISIBLE);
        detail.setText("東証日報を確認中");
        detailThread = new Thread(() -> {
            CharSequence message;
            try {
                var daily = JpxDailyCheck.check(this);
                var rights = JpxShareRights.refresh(this);
                var history = JpxHistoryReference.load(this);
                var finance = JpxAutomaticFinance.cached(this, daily.latest());
                message = Html.fromHtml(daily.html(rights.rights(), history, finance) + "<br><br>" + rights.status(),
                        Html.FROM_HTML_MODE_LEGACY);
            } catch (IOException error) {
                DiagnosticLog.recordError(this, DiagnosticLog.Area.JPX, "東証詳細 · 日報の取得", error);
                message = "東証日報の確認に失敗（診断ログに詳細を保存）";
            } catch (RuntimeException error) {
                DiagnosticLog.recordError(this, DiagnosticLog.Area.JPX, "東証詳細 · 解析", error);
                message = "東証日報のPDFを読み取れなかった（診断ログに詳細を保存）";
            } catch (LinkageError error) {
                // On Android 9 a library can call an API absent on the device.
                // Preserve the failing method in the on-device stack instead of
                // crashing the process from the detail worker thread.
                DiagnosticLog.recordError(this, DiagnosticLog.Area.JPX, "東証詳細 · Android互換性", error);
                message = "東証詳細の互換性エラー（診断ログに詳細を保存）";
            }
            CharSequence result = message;
            boolean cancelled = Thread.currentThread().isInterrupted();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                detailThread = null;
                if (!cancelled && MarketNetwork.allowed()) detail.setText(result);
                render();
            });
        }, "jpx-daily-detail");
        detailThread.start();
    }

    private void showUsBudgetCandidates() {
        var day = state.getString(UsSecFinanceWorker.BUDGET_RESULTS_DAY, "");
        var json = state.getString(UsSecFinanceWorker.BUDGET_RESULTS, "");
        var dialog = new AlertDialog.Builder(this).setTitle("米国株 · 参考予算候補一覧");
        if (day.isEmpty() || json.isEmpty()) {
            dialog.setMessage("このビルドで保存した候補一覧はまだない。次の財務・予算判定で自動保存される。\n"
                    + "以前の判定は米国株欄の「予算入り」で確認できる。")
                    .setPositiveButton("閉じる", null).show();
            return;
        }
        try {
            var values = new org.json.JSONArray(json);
            var detail = new StringBuilder("取引日 " + day + "（米東部）\n"
                    + "100株購入額・円換算・手数料別。株価による参考判定で、財務的な割安評価ではない。\n");
            if (values.length() == 0) detail.append("\n候補なし");
            for (int i = 0; i < values.length(); i++) {
                var row = values.getJSONObject(i);
                detail.append("\n").append(row.getString("code"))
                        .append("  ·  ").append(row.getString("yen"))
                        .append("円 / 100株\n    ").append(row.getString("source"));
            }
            dialog.setMessage(detail.toString()).setPositiveButton("閉じる", null).show();
        } catch (org.json.JSONException invalid) {
            dialog.setMessage("保存した候補一覧を読み取れなかった。診断ログを確認して。")
                    .setPositiveButton("閉じる", null).show();
        }
    }

    private void showCoverage(MarketCoverage market, String name) {
        var summary = market.summary(state);
        var dialog = new AlertDialog.Builder(this).setTitle(name + "の未判定").setNegativeButton("閉じる", null);
        try {
            var groups = market.groups(state);
            var reasons = java.util.Arrays.stream(MarketCoverage.Reason.values()).filter(groups::containsKey).toList();
            if (reasons.isEmpty()) {
                dialog.setMessage(summary + "\n\n未判定の銘柄なし").show();
                return;
            }
            var labels = reasons.stream().map(reason -> reason.label + " · " + groups.get(reason).size() + "銘柄")
                    .toArray(String[]::new);
            // Keep the cohort date and the counts visible while the user picks a reason.
            dialog.setTitle(name + "の未判定\n" + summary.split("\n", 2)[0]);
            dialog.setItems(labels, (list, index) -> {
                var reason = reasons.get(index);
                new AlertDialog.Builder(this).setTitle(reason.label + " · " + groups.get(reason).size() + "銘柄")
                        .setItems(groups.get(reason).toArray(String[]::new), null)
                        .setNeutralButton("内訳に戻る", (detail, which) -> showCoverage(market, name))
                        .setNegativeButton("閉じる", null).show();
            }).show();
        } catch (org.json.JSONException invalid) {
            dialog.setMessage("未判定の内訳を読み込めなかった").show();
        }
    }

    View valueMeterDialogView() {
        return valueMeterDialog == null || !valueMeterDialog.isShowing()
                ? null : valueMeterDialog.getWindow().getDecorView();
    }

    private void showValueAlertMeter() {
        showValueAlertMeter(ValueAlertMeter.Thresholds.read(state.getString(ValueAlertPreview.SETTINGS, "")));
    }

    private void showValueAlertMeter(ValueAlertMeter.Thresholds saved) {
        if (valueMeterDialog != null && valueMeterDialog.isShowing()) return;
        var jpx = ValueAlertPreview.history(state, ValueAlertPreview.Market.JPX);
        var us = ValueAlertPreview.history(state, ValueAlertPreview.Market.US);
        var scroll = new ScrollView(this);
        var controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(20), dp(8), dp(20), dp(12));
        scroll.addView(controls);
        label(controls, "0〜100点の境界を変更。下の件数は端末に保存された取引日の試算。", 14, INK, false, 0);
        label(controls, "日本株の超割安は直近2期の黒字・大幅減益なし・PER7倍以下・PBR0.6倍以下を使う簡易判定。米国株は利益・営業CFと厳格なPER・PBRで簡易判定。", 13, MUTED, false, 5);
        var band = new LinearLayout(this);
        band.setOrientation(LinearLayout.HORIZONTAL);
        place(controls, band, 12);
        int[] colors = {OUTLINE, 0xffa2c59e, 0xff659c7d, FOREST};
        int[] values = {saved.first(), saved.second(), saved.third()};
        var captions = new TextView[3];
        var sliders = new SeekBar[3];
        for (int i = 0; i < values.length; i++) {
            captions[i] = label(controls, "", 14, INK, true, 10);
            sliders[i] = new SeekBar(this);
            sliders[i].setMin(1);
            sliders[i].setMax(100);
            sliders[i].setProgress(values[i]);
            sliders[i].setMinimumHeight(dp(44));
            place(controls, sliders[i], 0);
        }
        var preview = label(controls, "", 13, INK, false, 8);
        Runnable refresh = () -> {
            var thresholds = new ValueAlertMeter.Thresholds(values[0], values[1], values[2]);
            valueMeterDraft = thresholds;
            band.removeAllViews();
            int from = 0;
            for (int i = 0; i < colors.length; i++) {
                int to = i < values.length ? values[i] : 100;
                if (to > from) {
                    var color = new View(this);
                    color.setBackgroundColor(colors[i]);
                    band.addView(color, new LinearLayout.LayoutParams(0, dp(12), to - from));
                }
                from = to;
            }
            band.setContentDescription("割安度の境界 " + values[0] + "、" + values[1] + "、" + values[2] + " 点");
            for (int i = 0; i < values.length; i++) {
                String caption = ValueAlertMeter.LABELS.get(i + 1) + " · " + values[i] + "点以上";
                captions[i].setText(caption);
                sliders[i].setContentDescription("下限スライダー " + caption);
            }
            preview.setText("保存済みデータによる試算 · "
                    + (state.getBoolean(ValueAlertPreview.LIVE, true)
                    ? "通知は保存した境界で判定" : "割安メーター通知はオフ") + "\n\n"
                    + ValueAlertPreview.summary(ValueAlertPreview.Market.JPX, jpx, thresholds) + "\n\n"
                    + ValueAlertPreview.summary(ValueAlertPreview.Market.US, us, thresholds));
        };
        for (int i = 0; i < values.length; i++) {
            int index = i;
            sliders[i].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    if (!fromUser) return;
                    int min = index == 0 ? 1 : values[index - 1] + 1;
                    int max = index == 2 ? 100 : values[index + 1] - 1;
                    values[index] = Math.max(min, Math.min(max, value));
                    if (values[index] != value) bar.setProgress(values[index]);
                    refresh.run();
                }

                @Override public void onStartTrackingTouch(SeekBar bar) {}
                @Override public void onStopTrackingTouch(SeekBar bar) {}
            });
        }
        refresh.run();
        var dialog = new AlertDialog.Builder(this).setTitle("割安アラートの境界").setView(scroll)
                .setNeutralButton("初期値に戻す", null).setNegativeButton("キャンセル", null)
                .setPositiveButton("境界を保存", null).create();
        valueMeterDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (valueMeterDialog == dialog) {
                valueMeterDialog = null;
                valueMeterDraft = null;
            }
        });
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                var defaults = ValueAlertMeter.DEFAULT;
                values[0] = defaults.first();
                values[1] = defaults.second();
                values[2] = defaults.third();
                for (int i = 0; i < values.length; i++) sliders[i].setProgress(values[i]);
                refresh.run();
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                var thresholds = new ValueAlertMeter.Thresholds(values[0], values[1], values[2]);
                var edit = state.edit().putString(ValueAlertPreview.SETTINGS, thresholds.encode());
                if (state.getBoolean(ValueAlertPreview.LIVE, true)
                        && !thresholds.equals(ValueAlertMeter.Thresholds.read(state.getString(ValueAlertPreview.SETTINGS, "")))) {
                    edit.putLong(ScanWorker.FINANCIAL_ALERT_GENERATION,
                            state.getLong(ScanWorker.FINANCIAL_ALERT_GENERATION, 0) + 1);
                }
                if (edit.commit()) {
                    dialog.dismiss();
                } else {
                    Toast.makeText(this, "境界を保存できなかった", Toast.LENGTH_SHORT).show();
                }
            });
        });
        dialog.show();
    }

    private void showDiagnostics() {
        var report = DiagnosticLog.report(this);
        var scroll = new ScrollView(this);
        var text = new TextView(this);
        text.setPadding(dp(20), dp(10), dp(20), dp(12));
        text.setTextColor(INK);
        text.setTextSize(13);
        text.setTextIsSelectable(true);
        text.setText(report);
        scroll.addView(text);
        new AlertDialog.Builder(this).setTitle("診断ログ").setView(scroll)
                .setNegativeButton("閉じる", null)
                .setPositiveButton("診断ログをコピー", (dialog, which) -> {
                    var clipboard = getSystemService(ClipboardManager.class);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name) + " 診断ログ", DiagnosticLog.report(this)));
                        Toast.makeText(this, "診断ログをコピーした", Toast.LENGTH_SHORT).show();
                    }
                }).show();
    }

    private void showAlertOutcomes(AlertOutcomes.Market market) {
        String report;
        try {
            report = AlertOutcomes.report(this, market);
        } catch (IOException | org.json.JSONException unavailable) {
            report = "試験記録を読み込めなかった";
        }
        var scroll = new ScrollView(this);
        var message = new TextView(this);
        message.setText(report);
        message.setTextColor(INK);
        message.setTextSize(14);
        message.setPadding(dp(22), dp(8), dp(22), dp(12));
        message.setTextIsSelectable(true);
        scroll.addView(message);
        new AlertDialog.Builder(this).setTitle(market.label + "の通知成績（試験）").setView(scroll)
                .setPositiveButton("閉じる", null).show();
    }

    private void showNotificationHistory() {
        var dialog = new AlertDialog.Builder(this).setTitle("通知履歴").setNegativeButton("閉じる", null);
        try {
            var entries = NotificationHistory.recent(NotificationHistory.file(this), System.currentTimeMillis());
            if (entries.isEmpty()) {
                dialog.setMessage("過去" + NotificationHistory.DAYS + "日間の通知はまだない").show();
                return;
            }
            var clock = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.JAPAN)
                    .withZone(ZoneId.of("Asia/Tokyo"));
            var labels = new String[entries.size()];
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                labels[i] = clock.format(Instant.ofEpochMilli(entry.postedAt())) + "\n" + entry.title();
            }
            dialog.setItems(labels, (list, index) -> new AlertDialog.Builder(this)
                    .setTitle(entries.get(index).title())
                    .setMessage(clock.format(Instant.ofEpochMilli(entries.get(index).postedAt())) + " JST\n\n"
                            + entries.get(index).detail())
                    .setNeutralButton("履歴に戻る", (detailDialog, which) -> showNotificationHistory())
                    .setPositiveButton("閉じる", null).show()).show();
        } catch (IOException unavailable) {
            dialog.setMessage("通知履歴を読み込めなかった").show();
        }
    }

    private void openAlertSettings() {
        try {
            startActivity(ScanWorker.alertSettings(this));
        } catch (ActivityNotFoundException error) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        }
    }

    private LinearLayout section(LinearLayout parent, int color, boolean border) {
        var group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setPadding(dp(20), dp(19), dp(20), dp(19));
        group.setBackground(border ? shape(color, 17, true) : shape(color, 0, false));
        if (border) {
            var layout = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT);
            layout.setMargins(dp(17),dp(12),dp(17),0);
            parent.addView(group,layout);
        } else {
            place(parent,group,0);
        }
        return group;
    }

    private TextView label(LinearLayout parent, String value, int size, int color, boolean bold, int margin) {
        var view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(size >= 17 ? Typeface.create("serif", Typeface.BOLD) : Typeface.DEFAULT, Typeface.BOLD);
        place(parent, view, margin);
        return view;
    }

    private Switch optionSwitch(LinearLayout parent, String title, boolean checked) {
        var view = new Switch(this);
        view.setText(title);
        view.setTextSize(15);
        view.setTextColor(INK);
        view.setMinHeight(dp(48));
        view.setShowText(false);
        view.setThumbTintList(new ColorStateList(
                new int[][] {new int[] {android.R.attr.state_checked}, new int[] {}},
                new int[] {FOREST, MUTED}));
        view.setTrackTintList(new ColorStateList(
                new int[][] {new int[] {android.R.attr.state_checked}, new int[] {}},
                new int[] {ACCENT, OUTLINE}));
        view.setChecked(checked);
        place(parent, view, 5);
        return view;
    }

    private Button button(LinearLayout parent, String value, int color, int margin) {
        var view = new Button(this);
        view.setText(value);
        view.setTextSize(15);
        view.setAllCaps(false);
        view.setTextColor(INK);
        view.setMinHeight(dp(54));
        view.setMinimumHeight(dp(54));
        view.setPadding(dp(12), dp(5), dp(12), dp(5));
        view.setBackgroundTintList(null);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22173b33),
                shape(color, 19, color == PAGE), null));
        place(parent, view, margin);
        return view;
    }

    private GradientDrawable shape(int color, int radius, boolean border) {
        var shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        if (border) shape.setStroke(dp(1), OUTLINE);
        return shape;
    }

    private void place(LinearLayout parent, View element, int margin) {
        var params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(margin);
        parent.addView(element, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
