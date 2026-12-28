package jp.valuehunter.privatewatch;

import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationManager;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Switch;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.util.function.BooleanSupplier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

final class NotificationDeliveryProbe {
    private static final int JAPAN = 51;
    private static final int US = 52;
    private static final String JP_TITLE = "東証の割安候補";
    private static final String JP_DETAIL = "2026-11-19の終値\n1301 · PER条件入り";
    private static final String US_TITLE = "米国株の参考条件入り";
    private static final String US_DETAIL = "2026-11-19の終値\nABC · 予算条件入り";

    private NotificationDeliveryProbe() {}

    static String run(Instrumentation instrumentation, String phase) throws Exception {
        if ("market_credentials".equals(phase)) return exerciseMarketCredentials(instrumentation);
        var context = instrumentation.getTargetContext();
        var manager = context.getSystemService(NotificationManager.class);
        var power = context.getSystemService(PowerManager.class);
        var history = NotificationHistory.file(context);
        var prefs = ScanWorker.prefs(context);
        if ("delivery_core".equals(phase)) {
            var file = DevelopmentDiagnostics.write(context);
            try (var zip = new java.util.zip.ZipFile(file)) {
                var manifest = zip.getEntry("manifest.json");
                require(manifest != null && zip.getEntry("summary.txt") != null, "Missing offline diagnostic sections");
                try (var input = zip.getInputStream(manifest); var bytes = new java.io.ByteArrayOutputStream()) {
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) >= 0) bytes.write(buffer, 0, count);
                    var parsed = new org.json.JSONObject(new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
                    require("vh-development-diagnostics-v1".equals(parsed.getString("schema")), "Invalid diagnostic schema");
                }
            } finally {
                file.delete();
            }
        }
        if ("composite_tiers".equals(phase)) return UsReferenceDeliveryProbe.verifyCompositeTiers(context, manager);
        if ("splash_renderer".equals(phase)) return exerciseSplashRendererFailure(instrumentation);
        if ("estimated".equals(phase)) return estimatedDelivery(context, manager, history, prefs);
        if ("recovery".equals(phase)) return exerciseMarketRecovery(instrumentation);
        if ("archive_repair_prep".equals(phase)) return ArchivedRepairProbe.prepare(context);
        if ("archive_repair_resume".equals(phase)) return ArchivedRepairProbe.resume(context);
        if ("interrupted_prepare".equals(phase)) return prepareInterruptedDelivery(context, manager, history);
        if ("interrupted_resume".equals(phase)) return resumeInterruptedDelivery(context, manager, history);
        if ("delivery_core_restore".equals(phase)) {
            var saved = NotificationHistory.recent(history, System.currentTimeMillis());
            require(saved.size() == 2 && saved.stream().anyMatch(row -> row.detail().equals(JP_DETAIL))
                    && saved.stream().anyMatch(row -> row.detail().equals(US_DETAIL)),
                    "Core delivery history should survive restart");
            require(prefs.edit().putBoolean(NotificationScreenWake.ENABLED, true).commit(),
                    "Cannot enable wake for replay check");
            sleep(instrumentation, power);
            require(ScanWorker.postNotification(context, JAPAN, JP_TITLE, JP_DETAIL),
                    "Saved JPX receipt was not acknowledged");
            SystemClock.sleep(350);
            require(active(manager, JAPAN) == null && !power.isInteractive(),
                    "Saved receipt allowed a duplicate or a second screen wake");
            return "ALERT_CORE_RESTART_OK";
        }
        if ("restore".equals(phase)) {
            require("60,75,90".equals(ScanWorker.prefs(context).getString(ValueAlertPreview.SETTINGS, "")),
                    "Saved alert thresholds did not survive reboot");
            require(DiagnosticLog.read(context).contains("テスト通知をAndroidに投稿"),
                    "Diagnostic events did not survive reboot");
            require(!MarketNetwork.allowed(), "Market communication was re-enabled by reboot");
            require(MarketNetwork.wifiOnly(), "Wi-Fi-only choice did not survive reboot");
            requireBlocked();
            require(MarketNetwork.setWifiOnly(context, false) && MarketNetwork.setAllowed(context, true),
                    "Cannot restore communication for the alert replay");
            require(!ScanWorker.notificationsRequested(context)
                    && prefs.getBoolean(NotificationScreenWake.ENABLED, false),
                    "The two switch settings did not survive reboot");
            var saved = NotificationHistory.recent(history, System.currentTimeMillis());
            require(saved.size() == 2, "Both notifications should survive reboot");
            require(saved.stream().anyMatch(row -> row.title().equals(JP_TITLE) && row.detail().equals(JP_DETAIL))
                    && saved.stream().anyMatch(row -> row.title().equals(US_TITLE) && row.detail().equals(US_DETAIL)),
                    "History did not retain market, issuer and reason");
            require(saved.get(0).postedAt() > saved.get(1).postedAt(), "Newest notification must appear first");
            require(prefs.edit().putBoolean(ScanWorker.NOTIFICATIONS_ENABLED, true).commit(),
                    "Cannot re-enable notifications");
            sleep(instrumentation, power);
            require(ScanWorker.postNotification(context, JAPAN, JP_TITLE, JP_DETAIL), "Replay was not acknowledged");
            SystemClock.sleep(350);
            require(active(manager, JAPAN) == null && !power.isInteractive(), "Replay posted or woke again after reboot");
            ListingArchiveProbe.checkAfterReboot(context);
            return "ALERT_HISTORY_AFTER_REBOOT_OK\nUS_LISTING_ARCHIVE_AFTER_REBOOT_OK";
        }
        boolean coreOnly = "delivery_core".equals(phase);
        if (!coreOnly && !"post".equals(phase)) throw new IllegalArgumentException("Unknown alert probe phase");
        if (coreOnly) {
            require(MarketNetwork.setAllowed(context, true), "Cannot enable communication for core delivery");
        } else {
            progress(instrumentation, "communication_notice");
            exerciseCommunicationNotice(instrumentation, power);
        }
        progress(instrumentation, "silent_post_and_wake");
        ScanWorker.setNotificationSoundRequested(prefs, false);
        manager.cancelAll();
        if (history.exists() && !history.delete()) throw new IOException("Cannot clear alert probe state");
        require(prefs.edit().putBoolean(NotificationScreenWake.ENABLED, true).commit(), "Cannot enable wake");
        sleep(instrumentation, power);
        require(ScanWorker.postNotification(context, JAPAN, JP_TITLE, JP_DETAIL), "JPX notification submission failed");
        require(await(() -> active(manager, JAPAN) != null), "JPX notification did not appear");
        require(await(power::isInteractive), "Screen did not wake for a new JPX notification");
        require(await(() -> DiagnosticLog.read(context).contains("点灯を観測")),
                "Diagnostic log did not distinguish the wake request from the observation");
        var posted = active(manager, JAPAN);
        require(posted != null && posted.getGroup() == null && posted.visibility == Notification.VISIBILITY_PUBLIC
                && posted.fullScreenIntent == null, "Notification did not preserve ungrouped public visibility");
        var channel = manager.getNotificationChannel(ScanWorker.CHANNEL);
        require(channel.getImportance() == NotificationManager.IMPORTANCE_DEFAULT
                && channel.getSound() == null && !channel.shouldVibrate(), "Channel is not silent");

        long originalPostTime = postTime(manager, JAPAN);
        require(history.delete(), "Cannot reproduce interruption before saving history");
        require(ScanWorker.postNotification(context, JAPAN, JP_TITLE, JP_DETAIL), "Active notification recovery failed");
        SystemClock.sleep(350);
        require(postTime(manager, JAPAN) == originalPostTime
                && NotificationHistory.recent(history, System.currentTimeMillis()).get(0).postedAt() == originalPostTime,
                "Recovery should keep the original Android post");

        manager.cancel(JAPAN);
        require(await(() -> active(manager, JAPAN) == null), "JPX notification did not clear");
        require(prefs.edit().putBoolean(NotificationScreenWake.ENABLED, false).commit(), "Cannot disable wake");
        sleep(instrumentation, power);
        require(ScanWorker.postNotification(context, US, US_TITLE, US_DETAIL), "US notification submission failed");
        require(await(() -> active(manager, US) != null), "US notification did not appear with screen wake disabled");
        require(!power.isInteractive(), "Disabled screen wake still lit the screen");
        manager.cancel(US);
        require(NotificationHistory.recent(history, System.currentTimeMillis()).size() == 2,
                "Clearing the notification tray erased history");

        require(ScanWorker.testNotification(context), "Diagnostic notification did not submit");
        require(await(() -> active(manager, ScanWorker.TEST_NOTIFICATION_ID) != null),
                "Diagnostic notification did not reach Android");
        require(!power.isInteractive() && NotificationHistory.recent(history, System.currentTimeMillis()).size() == 2,
                "Diagnostic notification ignored disabled wake or changed real history");
        manager.cancel(ScanWorker.TEST_NOTIFICATION_ID);

        progress(instrumentation, "bell_channel_and_preference");
        ScanWorker.setNotificationSoundRequested(prefs, true);
        try {
            require(ScanWorker.notificationSoundRequested(context), "Bell preference not saved");
            require(ScanWorker.testNotification(context), "Bell diagnostic notification failed");
            require(await(() -> {
                var coinPost = active(manager, ScanWorker.TEST_NOTIFICATION_ID);
                return coinPost != null && ScanWorker.COIN_CHANNEL.equals(coinPost.getChannelId());
            }), "Coin notification channel was not selected");
            var bellChannel = manager.getNotificationChannel(ScanWorker.COIN_CHANNEL);
            require(bellChannel != null && bellChannel.getSound() != null && !bellChannel.shouldVibrate()
                    && bellChannel.getAudioAttributes().getUsage() == android.media.AudioAttributes.USAGE_NOTIFICATION,
                    "Bell channel audio configuration incorrect");
            try (var stream = context.getContentResolver().openInputStream(bellChannel.getSound())) {
                require(stream != null && stream.read() >= 0, "Bell sound resource not readable");
            }
            require(NotificationHistory.recent(history, System.currentTimeMillis()).size() == 2,
                    "Bell test changed real history");
        } finally {
            manager.cancel(ScanWorker.TEST_NOTIFICATION_ID);
            ScanWorker.setNotificationSoundRequested(prefs, false);
        }
        require(ScanWorker.CHANNEL.equals(ScanWorker.alertChannelId(context)), "Silent mode not restored");
        if (coreOnly) return "ALERT_CORE_DELIVERY_OK";
        progress(instrumentation, "settings_and_wifi");
        var disconnected = new CountDownLatch(1);
        var connection = MarketNetwork.open(openUntilStopped(disconnected));
        var input = MarketNetwork.input(connection);
        exerciseSettings(instrumentation, power);
        require(disconnected.await(5, TimeUnit.SECONDS), "OFF did not disconnect an open market connection");
        try (input) {
            try {
                input.read();
                throw new AssertionError("An open market stream was readable after OFF");
            } catch (IOException stopped) {
                require(!MarketNetwork.allowed(), "Stream should fail after explicit OFF");
            }
        }
        sleep(instrumentation, power);
        require(!ScanWorker.postNotification(context, 53, "抑止テスト", "1299")
                && !ScanWorker.testNotification(context), "Disabled notifications still accepted submission");
        SystemClock.sleep(350);
        require(active(manager, 53) == null && !power.isInteractive(),
                "Notifications off should block posts and screen wake even with wake preference on");
        require(NotificationHistory.recent(history, System.currentTimeMillis()).size() == 2,
                "A suppressed notification changed history");
        exerciseWifiOnly(instrumentation, power);
        ListingArchiveProbe.prepare(context);
        return "ALERT_SILENT_WAKE_AND_HISTORY_OK\nMARKET_WIFI_SWITCH_OK";
    }

    private static String estimatedDelivery(android.content.Context context, NotificationManager manager, File history,
                                            android.content.SharedPreferences prefs) throws Exception {
        require(MarketNetwork.setAllowed(context, true) && MarketNetwork.setWifiOnly(context, false),
                "Cannot enable market network for estimated delivery");
        require(prefs.edit().putBoolean(ScanWorker.NOTIFICATIONS_ENABLED, true).commit(), "Cannot enable notifications");
        var day = java.time.LocalDate.of(2026, 12, 3);
        var rows = new org.json.JSONArray();
        for (String symbol : java.util.List.of("SAMPLEA", "SAMPLEB", "SAMPLEC", "SAMPLED")) {
            var assessment = new org.json.JSONObject().put("metrics", new org.json.JSONObject()
                    .put("book_value", new org.json.JSONObject().put("direction", "cheap").put("multiple", .29)));
            rows.put(UsEstimatedValue.candidate(symbol, java.math.BigDecimal.ONE, java.math.BigDecimal.valueOf(150),
                    day, assessment, null, MarketActivityAssessment.Activity.EMPTY, false));
        }
        var snapshot = new org.json.JSONObject().put("candidates", rows);
        UsSecFinanceWorker.publishEstimated(context, prefs, snapshot, day, true, () -> false);
        require(NotificationHistory.recent(history, System.currentTimeMillis()).isEmpty(), "Default setting posted an alert");
        var file = new android.util.AtomicFile(new File(context.getNoBackupFilesDir(), UsEstimatedValue.SNAPSHOT));
        var saved = new org.json.JSONObject(new String(file.readFully(), java.nio.charset.StandardCharsets.UTF_8));
        require(saved.getJSONArray("candidates").length() == 4, "Estimated candidates were not persisted");
        require(prefs.edit().putInt(UsEstimatedValue.LIMIT, 3).commit(), "Cannot set estimated limit");
        UsSecFinanceWorker.publishEstimated(context, prefs, snapshot, day, true, () -> false);
        require(NotificationHistory.recent(history, System.currentTimeMillis()).size() == 3, "Expected three saved estimated alerts");
        require(prefs.edit().putInt(UsEstimatedValue.LIMIT, -1).commit(), "Cannot enable all eligible");
        UsSecFinanceWorker.notifyEstimated(context, prefs, snapshot, day, () -> true);
        require(NotificationHistory.recent(history, System.currentTimeMillis()).size() == 3, "Paused worker posted an alert");
        UsSecFinanceWorker.publishEstimated(context, prefs, snapshot, day, true, () -> false);
        UsSecFinanceWorker.notifyEstimated(context, prefs, snapshot, day.plusDays(1), () -> false);
        var entries = NotificationHistory.recent(history, System.currentTimeMillis());
        require(entries.size() == 4 && entries.stream().allMatch(item -> item.title().startsWith("推定割安")
                && item.detail().contains("単独指標による参考通知")),
                "Estimated duplicates or mislabelled history");
        return "US_ESTIMATED_DELIVERY_AND_LIMIT_OK";
    }

    private static void progress(Instrumentation instrumentation, String phase) {
        var status = new android.os.Bundle();
        status.putString("stream", "\nALERT_PROBE_PHASE " + phase + "\n");
        instrumentation.sendStatus(1, status);
    }

    private static final int INTERRUPTED_ID = 54;
    private static final String INTERRUPTED_TITLE = "米国株の通知中断テスト";
    private static final String INTERRUPTED_DETAIL = "TEST · 100株 · かなり割安";

    private static String prepareInterruptedDelivery(android.content.Context context, NotificationManager manager,
                                                     File history) throws IOException {
        boolean previous = MarketNetwork.requested();
        require(MarketNetwork.setAllowed(context, true), "Cannot enable market alert fixture");
        var writeBlock = new File(history.getParentFile(), history.getName() + ".tmp");
        require(writeBlock.mkdir(), "Cannot block the notification history write");
        try {
            require(!ScanWorker.postNotification(context, INTERRUPTED_ID, INTERRUPTED_TITLE, INTERRUPTED_DETAIL),
                    "Posting with a failed history write was acknowledged");
            require(await(() -> active(manager, INTERRUPTED_ID) != null), "The test notification was not posted");
            require(NotificationHistory.recent(history, System.currentTimeMillis()).stream()
                    .noneMatch(row -> row.title().equals(INTERRUPTED_TITLE)), "History was unexpectedly written");
            // The receipt must survive the loss of Android's live notification list as well as a device reboot.
            manager.cancel(INTERRUPTED_ID);
            require(await(() -> active(manager, INTERRUPTED_ID) == null), "Cannot remove the live notification");
        } finally {
            writeBlock.delete();
            require(MarketNetwork.setAllowed(context, previous), "Cannot restore market fixture settings");
        }
        return "INTERRUPTED_NOTIFICATION_BEFORE_REBOOT_OK";
    }

    private static String resumeInterruptedDelivery(android.content.Context context, NotificationManager manager,
                                                    File history) throws IOException {
        require(active(manager, INTERRUPTED_ID) == null, "Live interrupted notification survived the reboot fixture");
        boolean previous = MarketNetwork.requested();
        try {
            // A persisted receipt can be repaired with market communication off.
            require(MarketNetwork.setAllowed(context, false), "Cannot pause the market in receipt replay");
            require(ScanWorker.postNotification(context, INTERRUPTED_ID, INTERRUPTED_TITLE, INTERRUPTED_DETAIL),
                    "The restarted app did not acknowledge the known delivery");
            require(MarketNetwork.setAllowed(context, true), "Cannot resume market communication in receipt replay");
            require(ScanWorker.postNotification(context, INTERRUPTED_ID, INTERRUPTED_TITLE, INTERRUPTED_DETAIL),
                    "The restarted app did not acknowledge the receipt after market communication resumed");
        } finally {
            require(MarketNetwork.setAllowed(context, previous), "Cannot restore market fixture settings");
        }
        require(active(manager, INTERRUPTED_ID) == null, "The restarted app posted the notification again");
        require(NotificationHistory.recent(history, System.currentTimeMillis()).stream()
                .filter(row -> row.title().equals(INTERRUPTED_TITLE)).count() == 1,
                "Recovered history did not contain exactly one notification");
        return "INTERRUPTED_NOTIFICATION_AFTER_REBOOT_OK";
    }

    private static String exerciseMarketRecovery(Instrumentation instrumentation) throws Exception {
        var context = instrumentation.getTargetContext();
        var work = androidx.work.WorkManager.getInstance(context);
        work.cancelAllWork().getResult().get(10, TimeUnit.SECONDS);
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context,
                new androidx.work.Configuration.Builder().setExecutor(new androidx.work.testing.SynchronousExecutor()).build());
        var settings = ScanWorker.prefs(context);
        require(settings.edit().putBoolean(ScanWorker.NOTIFICATIONS_ENABLED, true)
                .putBoolean(NotificationScreenWake.ENABLED, false).commit(), "Cannot set alert recovery controls");
        require(MarketNetwork.setWifiOnly(context, true) && MarketNetwork.setAllowed(context, true),
                "Cannot enable Wi-Fi-only recovery");
        shell(instrumentation, "input keyevent KEYCODE_WAKEUP");
        shell(instrumentation, "wm dismiss-keyguard");
        shell(instrumentation, "svc data enable");
        var activity = startMainActivity(instrumentation);
        Runnable disconnect = () -> changeWifi(instrumentation, false);
        Runnable reconnect = () -> changeWifi(instrumentation, true);
        try {
            changeWifi(instrumentation, true);
            try {
                JpxWatchDeliveryProbe.verifyWifiRecovery(context, disconnect, reconnect);
            } catch (AssertionError error) {
                throw new AssertionError("JPX Wi-Fi recovery: " + error.getMessage(), error);
            }
            try {
                UsReferenceDeliveryProbe.run(context, disconnect, reconnect);
            } catch (AssertionError error) {
                throw new AssertionError("US Wi-Fi recovery: " + error.getMessage(), error);
            }
            instrumentation.waitForIdleSync();
            instrumentation.runOnMainSync(() -> {
                var button = control(activity.getWindow().getDecorView(), "米国株の未判定の内訳", Button.class);
                require(button != null && button.isEnabled() && button.performClick(), "Cannot open US market coverage");
            });
            require(await(() -> findDialogText(instrumentation, "当日・比較日の上場市場と株式の種類を確認待ち · 1銘柄") != null),
                    "US coverage did not present the missing-close group");
            var group = findDialogText(instrumentation, "当日・比較日の上場市場と株式の種類を確認待ち · 1銘柄");
            require(group != null && group.performAction(AccessibilityNodeInfo.ACTION_CLICK),
                    "Could not open the missing-close group");
            require(await(() -> findDialogText(instrumentation, "OTHER") != null),
                    "The missing-close group did not show its ticker");
            return "MARKET_WIFI_RECOVERY_OK";
        } finally {
            // Leave the next instrumentation process offline until its test scheduler is installed.
            require(MarketNetwork.setAllowed(context, false), "Could not isolate the next market probe");
            shell(instrumentation, "svc wifi enable");
            shell(instrumentation, "svc data enable");
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static void changeWifi(Instrumentation instrumentation, boolean connected) {
        try {
            if (connected) {
                shell(instrumentation, "svc wifi enable");
                if (android.os.Build.VERSION.SDK_INT >= 30 && !await(MarketNetwork::allowed, 5_000)) {
                    shell(instrumentation, "cmd wifi connect-network AndroidWifi open");
                }
                if (!await(MarketNetwork::allowed, 10_000)) {
                    // Some emulator images prefer their cellular transport after reconnecting.
                    // Force route selection for the fixture, then require the normal Wi-Fi gate to open.
                    shell(instrumentation, "svc data disable");
                }
                require(await(MarketNetwork::allowed, 40_000),
                        "Wi-Fi connection did not enable the market path: "
                                + wifiDiagnostics(instrumentation.getTargetContext()));
            } else {
                shell(instrumentation, "svc data enable");
                shell(instrumentation, "svc wifi disable");
                require(await(MarketNetwork::waitingForWifi, 40_000), "Recovery probe did not lose Wi-Fi");
            }
        } catch (IOException error) {
            throw new AssertionError("Cannot toggle Wi-Fi in the recovery probe", error);
        }
    }

    private static void exerciseWifiOnly(Instrumentation instrumentation, PowerManager power) throws Exception {
        var context = instrumentation.getTargetContext();
        shell(instrumentation, "input keyevent KEYCODE_WAKEUP");
        shell(instrumentation, "wm dismiss-keyguard");
        shell(instrumentation, "svc data enable");
        shell(instrumentation, "svc wifi disable");
        require(await(power::isInteractive), "Screen could not turn on for the Wi-Fi test");
        var activity = startMainActivity(instrumentation);
        try {
            instrumentation.runOnMainSync(() -> {
                var root = activity.getWindow().getDecorView();
                var wifi = control(root, "Wi-Fi接続時のみ更新", Switch.class);
                var network = control(root, "相場データの通信", Switch.class);
                require(wifi != null && network != null && !network.isChecked(), "Communication options missing");
                wifi.performClick();
                network.performClick();
            });
            awaitCommunicationSave(instrumentation, activity);
            instrumentation.runOnMainSync(() -> {
                var root = activity.getWindow().getDecorView();
                require(control(root, "Wi-Fi接続時のみ更新", Switch.class).isChecked()
                        && control(root, "相場データの通信", Switch.class).isChecked() && MarketNetwork.requested()
                        && MarketNetwork.wifiOnly(), "Wi-Fi wait changed the user's ON setting");
            });
            require(await(MarketNetwork::waitingForWifi, 25_000), "App did not wait while Wi-Fi was disabled");
            requireBlocked();

            changeWifi(instrumentation, true);
            var bound = MarketNetwork.open(new URL("https://127.0.0.1:1/"));
            try {
                changeWifi(instrumentation, false);
                requireBlocked();
                try {
                    MarketNetwork.response(bound);
                    throw new AssertionError("Old Wi-Fi connection remained active after Wi-Fi loss");
                } catch (IOException stopped) {
                    require("Market data communication stopped".equals(stopped.getMessage()),
                            "Lost-Wi-Fi request reached the transport");
                }
            } finally {
                MarketNetwork.close(bound);
            }

            changeWifi(instrumentation, true);
            var work = androidx.work.WorkManager.getInstance(context);
            long enqueueDeadline = SystemClock.elapsedRealtime() + 10_000;
            var queued = work.getWorkInfosForUniqueWork(UsDailyWorker.ON_WIFI).get(5, TimeUnit.SECONDS);
            while (queued.isEmpty() && SystemClock.elapsedRealtime() < enqueueDeadline) {
                SystemClock.sleep(100);
                queued = work.getWorkInfosForUniqueWork(UsDailyWorker.ON_WIFI).get(5, TimeUnit.SECONDS);
            }
            require(!queued.isEmpty(), "Restoring Wi-Fi did not queue the US update");
            instrumentation.runOnMainSync(() -> {
                var network = control(activity.getWindow().getDecorView(), "相場データの通信", Switch.class);
                require(network.isChecked(), "Wi-Fi loss changed the requested communication state");
                network.performClick();
            });
            require(MarketNetwork.wifiOnly() && !MarketNetwork.requested(), "OFF did not keep the Wi-Fi preference");
            awaitCommunicationSave(instrumentation, activity);
        } finally {
            shell(instrumentation, "svc wifi enable");
            shell(instrumentation, "svc data enable");
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static String wifiDiagnostics(android.content.Context context) {
        var manager = context.getSystemService(android.net.ConnectivityManager.class);
        if (manager == null) return "ConnectivityManager unavailable";
        var network = manager.getActiveNetwork();
        if (network == null) return "no active default network";
        var caps = manager.getNetworkCapabilities(network);
        if (caps == null) return "default network has no capabilities";
        return "default transport wifi=" + caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                + ", cellular=" + caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                + ", vpn=" + caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                + ", internet=" + caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                + ", requested=" + MarketNetwork.requested()
                + ", wifiOnly=" + MarketNetwork.wifiOnly();
    }

    private static void exerciseCommunicationNotice(Instrumentation instrumentation, PowerManager power)
            throws IOException {
        var context = instrumentation.getTargetContext();
        require(MarketNetwork.noticeRequired(context) && !MarketNetwork.allowed(),
                "Fresh install should require a choice before allowing communication");
        requireBlocked();
        require(ScanWorker.prefs(context).edit().putBoolean("public_jpx_watch_paused", true).commit(),
                "Cannot pause JPX in notice probe");
        shell(instrumentation, "input keyevent KEYCODE_WAKEUP");
        shell(instrumentation, "wm dismiss-keyguard");
        require(await(power::isInteractive), "Screen could not turn on to show the communication notice");

        chooseCommunication(instrumentation, "通信オフで使う");
        require(!MarketNetwork.noticeRequired(context) && !MarketNetwork.allowed(),
                "Offline choice did not acknowledge the warning");
        requireBlocked();

        var oldSettings = context.getSharedPreferences("market-network", android.content.Context.MODE_PRIVATE);
        require(oldSettings.edit().putBoolean(MarketNetwork.ALLOWED, true).remove(MarketNetwork.NOTICE).commit(),
                "Cannot prepare a pre-warning upgrade fixture");
        MarketNetwork.initialize(context);
        require(MarketNetwork.noticeRequired(context) && !MarketNetwork.allowed(),
                "Pre-warning ON preference bypassed the updated notice");
        requireBlocked();

        chooseCommunication(instrumentation, "相場通信をオン");
        require(MarketNetwork.allowed() && !MarketNetwork.noticeRequired(context),
                "Explicit approval did not enable communication");
    }

    private static void chooseCommunication(Instrumentation instrumentation, String choice) {
        var context = instrumentation.getTargetContext();
        var activity = startMainActivity(instrumentation);
        try {
            require(await(() -> findDialogText(instrumentation, "通信量について") != null, 12_000),
                    "First-open communication notice was not visible for " + choice);
            boolean warningVisible = await(() -> findDialogText(instrumentation, "従量制のモバイル回線") != null
                    && findDialogText(instrumentation, "データ無制限") != null, 12_000);
            if (!warningVisible) {
                boolean metered = findDialogText(instrumentation, "従量制のモバイル回線") != null;
                boolean unlimited = findDialogText(instrumentation, "データ無制限") != null;
                boolean title = findDialogText(instrumentation, "通信量について") != null;
                boolean buttonVisible = findDialogText(instrumentation, choice) != null;
                require(false, "The warning did not describe affected plans and recommended networks"
                        + " [api=" + android.os.Build.VERSION.SDK_INT
                        + ", choice=" + choice + ", title=" + title + ", metered=" + metered
                        + ", unlimited=" + unlimited + ", button=" + buttonVisible + "]");
            }
            var button = findDialogText(instrumentation, choice);
            require(button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK),
                    "Could not select " + choice);
            require(await(() -> !MarketNetwork.noticeRequired(context)), "Communication choice was not saved");
        } finally {
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static String exerciseSplashRendererFailure(Instrumentation instrumentation) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29) return "VH_RENDERER_TERMINATION_UNAVAILABLE";
        var context = instrumentation.getTargetContext();
        var splashMonitor = instrumentation.addMonitor(LegacySplashActivity.class.getName(), null, false);
        var mainMonitor = instrumentation.addMonitor(MainActivity.class.getName(), null, false);
        try {
            shell(instrumentation, "am start -W -f 0x10008000 -n "
                    + context.getPackageName() + "/jp.valuehunter.privatewatch.SplashActivity");
            var splash = instrumentation.waitForMonitorWithTimeout(splashMonitor, 8_000);
            require(splash != null, "Splash did not open");
            var terminated = new java.util.concurrent.atomic.AtomicBoolean();
            require(await(() -> {
                instrumentation.runOnMainSync(() -> {
                    ViewGroup content = splash.findViewById(android.R.id.content);
                    if (content.getChildAt(0) instanceof android.webkit.WebView web
                            && web.getWebViewRenderProcess() != null) {
                        terminated.set(web.getWebViewRenderProcess().terminate());
                    }
                });
                return terminated.get();
            }, 4_000), "Could not terminate the cinematic WebView renderer");
            var fallback = new java.util.concurrent.atomic.AtomicBoolean();
            require(await(() -> {
                instrumentation.runOnMainSync(() -> {
                    ViewGroup content = splash.findViewById(android.R.id.content);
                    fallback.set(content.getChildAt(0) instanceof android.widget.ImageView);
                });
                return fallback.get();
            }, 4_000), "Renderer failure did not show the legacy image");
            var main = instrumentation.waitForMonitorWithTimeout(mainMonitor, 8_000);
            require(main != null, "Could not open home after falling back");
            var resumedHome = new java.util.concurrent.atomic.AtomicBoolean();
            require(await(() -> {
                instrumentation.runOnMainSync(() -> resumedHome.set(splash.isDestroyed() && main.hasWindowFocus()));
                return resumedHome.get();
            }, 8_000), "Fallback did not return focus to the existing home");
            instrumentation.runOnMainSync(main::finish);
            return "VH_RENDERER_FALLBACK_OK";
        } finally {
            instrumentation.removeMonitor(splashMonitor);
            instrumentation.removeMonitor(mainMonitor);
        }
    }

    private static android.app.Activity startMainActivity(Instrumentation instrumentation) {
        var context = instrumentation.getTargetContext();
        var monitor = instrumentation.addMonitor(MainActivity.class.getName(), null, false);
        try {
            var launch = new android.content.Intent(context, MainActivity.class)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK);
            context.startActivity(launch);
            var activity = instrumentation.waitForMonitorWithTimeout(monitor, 12_000);
            require(activity != null, "Main activity did not start");
            require(await(() -> {
                var laidOut = new java.util.concurrent.atomic.AtomicBoolean();
                instrumentation.runOnMainSync(() ->
                        laidOut.set(activity.getWindow().getDecorView().getHeight() > 0));
                return laidOut.get();
            }, 12_000), "Main activity did not lay out");
            return activity;
        } finally {
            instrumentation.removeMonitor(monitor);
        }
    }

    private static AccessibilityNodeInfo findDialogText(Instrumentation instrumentation, String text) {
        var automation = instrumentation.getUiAutomation();
        var root = automation.getRootInActiveWindow();
        if (root != null) {
            var matches = root.findAccessibilityNodeInfosByText(text);
            if (!matches.isEmpty()) return matches.get(0);
        }
        // API 35 may keep the launcher or permission window active briefly after startActivitySync.
        // Search all accessible windows rather than assuming the foreground root is our dialog.
        for (var window : automation.getWindows()) {
            var candidate = window.getRoot();
            if (candidate == null) continue;
            var matches = candidate.findAccessibilityNodeInfosByText(text);
            if (!matches.isEmpty()) return matches.get(0);
        }
        return null;
    }

    private static void exerciseValueMeter(Instrumentation instrumentation, android.app.Activity activity) {
        var state = ScanWorker.prefs(instrumentation.getTargetContext());
        require(state.edit().remove(ValueAlertPreview.SETTINGS).commit(), "Cannot reset the meter fixture");
        openValueMeter(instrumentation, activity);
        var main = (MainActivity) activity;
        instrumentation.runOnMainSync(() -> {
            var dialog = main.valueMeterDialogView();
            require(dialog != null && control(dialog, "割安 · 60点以上", TextView.class) != null
                    && control(dialog, "かなり割安 · 75点以上", TextView.class) != null
                    && control(dialog, "超割安 · 85点以上", TextView.class) != null, "Bad meter defaults");
            var slider = meterSlider(dialog, "下限スライダー 超割安 · 85点以上");
            var value = new android.os.Bundle();
            value.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 90);
            require(slider != null && slider.performAccessibilityAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId(), value),
                    "Cannot change the highest threshold");
            require(control(dialog, "超割安 · 90点以上", TextView.class) != null, "Meter did not update");
            require(control(dialog, "境界を保存", Button.class).performClick(), "Cannot save the threshold");
        });
        require("60,75,90".equals(state.getString(ValueAlertPreview.SETTINGS, "")), "Meter did not persist thresholds");
        openValueMeter(instrumentation, activity);
        instrumentation.runOnMainSync(() -> {
            var dialog = main.valueMeterDialogView();
            require(dialog != null && control(dialog, "超割安 · 90点以上", TextView.class) != null,
                    "Saved threshold did not reopen");
            require(control(dialog, "初期値に戻す", Button.class).performClick(), "Cannot reset the meter");
            require(control(dialog, "超割安 · 85点以上", TextView.class) != null, "Reset did not restore defaults");
            var recreation = new android.os.Bundle();
            instrumentation.callActivityOnSaveInstanceState(activity, recreation);
            require("60,75,85".equals(recreation.getString("valueMeterDraft")),
                    "Uncommitted thresholds were lost from the activity state");
            require(control(dialog, "キャンセル", Button.class).performClick(), "Cannot close the meter");
        });
        require("60,75,90".equals(state.getString(ValueAlertPreview.SETTINGS, "")),
                "Cancel persisted the reset without saving");
    }

    private static android.widget.SeekBar meterSlider(View view, String description) {
        if (view instanceof android.widget.SeekBar slider && description.equals(slider.getContentDescription())) return slider;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                var match = meterSlider(group.getChildAt(i), description);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void openValueMeter(Instrumentation instrumentation, android.app.Activity activity) {
        instrumentation.runOnMainSync(() -> {
            var button = control(activity.getWindow().getDecorView(), "割安アラートの境界", Button.class);
            require(button != null && button.performClick(), "Cannot open the threshold meter");
        });
    }

    private static void exerciseSettings(Instrumentation instrumentation, PowerManager power) throws IOException {
        var context = instrumentation.getTargetContext();
        // Leave market monitoring paused while driving the notification controls.
        require(ScanWorker.prefs(context).edit().putBoolean("public_jpx_watch_paused", true).commit(),
                "Cannot pause JPX in UI probe");
        shell(instrumentation, "input keyevent KEYCODE_WAKEUP");
        shell(instrumentation, "wm dismiss-keyguard");
        require(await(power::isInteractive), "Screen could not turn on to inspect settings");
        var activity = startMainActivity(instrumentation);
        try {
            instrumentation.runOnMainSync(() -> {
                var root = activity.getWindow().getDecorView();
                var emblem = brandImage(root);
                require(emblem != null && emblem.getDrawable() instanceof android.graphics.drawable.BitmapDrawable,
                        "Official gold emblem was not decoded/displayed");
                require(emblem.getWidth() > 0 && emblem.getHeight() > 0,
                        "Official gold emblem has no display area");
                var bitmap = ((android.graphics.drawable.BitmapDrawable) emblem.getDrawable()).getBitmap();
                require(bitmap == BrandEmblem.bitmap(context) && bitmap.hasAlpha()
                                && bitmap.getWidth() == 1303 && bitmap.getHeight() == 1207,
                        "Header is not displaying the original transparent gold emblem");
                var alerts = control(root, "通知", Switch.class);
                var wake = control(root, "通知時に画面を点灯", Switch.class);
                var network = control(root, "相場データの通信", Switch.class);
                require(network != null && network.isChecked(), "Market communication switch did not start enabled");
                require(alerts != null && wake != null, "Notification switches could not be found");
                require(alerts.isChecked() && !wake.isChecked(), "Switches did not show the saved state");
                alerts.performClick();
                require(!alerts.isChecked() && !wake.isChecked()
                        && !ScanWorker.notificationsRequested(context), "Alerts OFF changed the wake preference");
                wake.performClick();
                require(wake.isChecked() && !alerts.isChecked()
                        && ScanWorker.prefs(context).getBoolean(NotificationScreenWake.ENABLED, false),
                        "Wake ON incorrectly enabled notifications");
                alerts.performClick();
                require(alerts.isChecked() && wake.isChecked(), "Alerts ON did not retain the wake preference");
                alerts.performClick();
                require(!alerts.isChecked() && wake.isChecked(), "Could not retain wake with notifications off");

                network.performClick();
                require(!network.isChecked() && !MarketNetwork.allowed(), "Communication OFF did not apply");
                require(!control(root, "今すぐ更新", Button.class).isEnabled()
                        && !control(root, "終値と判定の詳細", Button.class).isEnabled(),
                        "Manual network actions are available with communication off");
                require(control(root, "通知履歴（7日間）", Button.class).isEnabled(), "Offline history is unavailable");
                require(!alerts.isChecked() && wake.isChecked(), "Communication toggle affected notification options");
            });
            awaitCommunicationSave(instrumentation, activity);
            instrumentation.runOnMainSync(() -> control(activity.getWindow().getDecorView(),
                    "相場データの通信", Switch.class).performClick());
            awaitCommunicationSave(instrumentation, activity);
            instrumentation.runOnMainSync(() -> {
                var root = activity.getWindow().getDecorView();
                var network = control(root, "相場データの通信", Switch.class);
                require(network.isChecked() && MarketNetwork.allowed()
                        && control(root, "終値と判定の詳細", Button.class).isEnabled(),
                        "Turning communication on did not restore manual updates");
                network.performClick();
            });
            awaitCommunicationSave(instrumentation, activity);
            exerciseValueMeter(instrumentation, activity);
            exerciseMeterEntries(context);
            exerciseDiagnosticCopy(instrumentation, activity);
            requireBlocked();
        } finally {
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static void awaitCommunicationSave(Instrumentation instrumentation, android.app.Activity activity) {
        var ready = new java.util.concurrent.atomic.AtomicBoolean();
        require(await(() -> {
            instrumentation.runOnMainSync(() -> ready.set(control(activity.getWindow().getDecorView(),
                    "相場データの通信", Switch.class).isEnabled()));
            return ready.get();
        }), "Communication settings did not finish saving");
    }

    private static void exerciseMeterEntries(android.content.Context context) {
        var state = context.getSharedPreferences("instrumented-meter", android.content.Context.MODE_PRIVATE);
        var market = ValueAlertPreview.Market.JPX;
        var today = java.time.LocalDate.of(2026, 11, 19);
        var yesterday = today.minusDays(1);
        try {
            var prior = new org.json.JSONObject();
            var current = new org.json.JSONObject();
            for (var code : java.util.List.of("1111", "2222", "3333", "4444")) {
                prior.put(code, ValueAlertPreview.encode(new ValueAlertMeter.Score(50, 3, 6), 100));
            }
            current.put("1111", ValueAlertPreview.encode(new ValueAlertMeter.Score(66, 1, 3), 100));
            current.put("2222", ValueAlertPreview.encode(new ValueAlertMeter.Score(79, 2, 4), 100));
            current.put("3333", ValueAlertPreview.encode(new ValueAlertMeter.Score(88, 3, 6), 1));
            current.put("4444", ValueAlertPreview.encode(new ValueAlertMeter.Score(91, 3, 6), 100));
            current.put("5555", ValueAlertPreview.encode(new ValueAlertMeter.Score(92, 3, 6), 100));
            require(state.edit().clear().commit(), "Cannot reset meter alert test data");
            require(ValueAlertPreview.entries(state, market, today, "JPX", current, java.util.Set.of(),
                    code -> code).isEmpty(), "First session generated a meter alert");
            var edit = state.edit();
            ValueAlertPreview.save(state, edit, market, yesterday, "JPX", prior);
            require(edit.commit(), "Cannot save previous day meter evidence");
            var qualified = ValueAlertPreview.entries(state, market, today, "JPX", current,
                    java.util.Set.of(), code -> code.equals("4444") ? null : code);
            require(qualified.keySet().equals(java.util.Set.of("meter:1:1111", "meter:2:2222", "meter:3:3333")),
                    "Meter bands, issuer filter, or previous evidence check failed: " + qualified.keySet());
            require(ValueAlertPreview.title("東証", qualified).contains("超割安"), "Highest tier missing from heading");
            edit = state.edit();
            ValueAlertPreview.save(state, edit, market, today, "JPX", current);
            require(edit.putString(ValueAlertPreview.SETTINGS, "60,75,90").commit(), "Cannot store revised boundaries");
            var retry = ValueAlertPreview.entries(state, market, today, "JPX", current, qualified.keySet(),
                    code -> code.equals("4444") ? null : code);
            require(retry.isEmpty(), "Same-day retry lowered or duplicated a delivered tier");
            var corrupted = new org.json.JSONObject().put("latest", new org.json.JSONObject().put("day", "unknown"));
            require(state.edit().putString(market.key, corrupted.toString()).commit(), "Cannot write damaged meter metadata");
            edit = state.edit();
            ValueAlertPreview.save(state, edit, market, today, "JPX", current);
            require(edit.commit() && today.equals(ValueAlertPreview.history(state, market).latest().day()),
                    "Valid meter evidence did not recover from damaged metadata");
        } catch (org.json.JSONException invalid) {
            throw new AssertionError(invalid);
        }
    }

    private static String exerciseMarketCredentials(Instrumentation instrumentation) throws Exception {
        var context = instrumentation.getTargetContext();
        context.getSharedPreferences("market-network", 0).edit()
                .putInt(MarketNetwork.NOTICE, 1).putBoolean(MarketNetwork.ALLOWED, true).commit();
        ScanWorker.prefs(context).edit().putBoolean("public_jpx_watch_paused", true)
                .putBoolean("brand_setup_confirmed", true).commit();
        MarketNetwork.initialize(context);
        var automation = instrumentation.getUiAutomation();
        var service = automation.getServiceInfo();
        service.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        automation.setServiceInfo(service);
        String stockdio = java.util.UUID.randomUUID().toString().replace("-", "");
        String id = java.util.UUID.randomUUID().toString().replace("-", "");
        String secret = java.util.UUID.randomUUID().toString().replace("-", "");
        IntradayMarketData.testTransport = (address, keyId, keySecret) -> {
            if (address.startsWith("https://api.stockdio.com/")) {
                require(address.endsWith("app-key=" + stockdio), "Stockdio key was not supplied");
                return new org.json.JSONObject("{\"status\":{\"code\":0},\"data\":{\"prices\":{"
                        + "\"columns\":[\"symbol\",\"date\",\"price\"],\"values\":[]}}}");
            }
            require(address.startsWith("https://data.alpaca.markets/") && id.equals(keyId)
                    && secret.equals(keySecret), "Alpaca credentials were not supplied");
            return new org.json.JSONObject("{\"bars\":{}}");
        };
        var activity = startMainActivity(instrumentation);
        try {
            require(await(() -> js(instrumentation, activity, "typeof receive === 'function' && Array.from(document.querySelectorAll('.nav button')).some(b=>b.textContent.trim().endsWith('設定') && b.onclick)"), 15_000),
                    "Approved settings navigation unavailable");
            require(js(instrumentation, activity,
                    "document.querySelectorAll('.nav button')[4].click();"
                    + "!!document.querySelector('[data-native=marketDataCredentials]')"),
                    "Connection dialog absent from approved settings");
            openMarketCredentials(instrumentation, activity);
            setCredential(instrumentation, "Stockdio App Key", stockdio);
            setCredential(instrumentation, "Alpaca Key ID", id);
            setCredential(instrumentation, "Alpaca Secret", secret);
            if (shell(instrumentation, "dumpsys input_method").contains("mInputShown=true"))
                shell(instrumentation, "input keyevent KEYCODE_BACK");
            instrumentation.waitForIdleSync();
            clickText(instrumentation, "保存・接続テスト");
            boolean confirmed = await(() -> credentialDialogText(instrumentation, "Stockdio 応答確認済み · Alpaca IEX応答確認済み"));
            if (!confirmed) {
                // Report only known status labels, never the credential dialog or editable fields.
                var states = java.util.List.of("保存・接続を確認中", "キーの形式を確認してください", "キーの保存に失敗しました",
                        "通信を許可すると接続試験できます", "応答を確認できず", "未設定", "保存済み");
                var visibleStatus = states.stream().filter(label -> findDialogText(instrumentation, label) != null)
                        .collect(java.util.stream.Collectors.toList());
                throw new AssertionError("Mock connection test did not confirm both providers: " + visibleStatus);
            }
            String log = DiagnosticLog.read(context);
            require(!log.contains(stockdio) && !log.contains(id) && !log.contains(secret),
                    "Diagnostics contain credential material");
            clickText(instrumentation, "閉じる");
            require(await(() -> js(instrumentation, activity,
                    "['stockdio','alpaca'].every(p=>document.querySelector('[data-'+p+'-status]').textContent.includes('登録済み'))")),
                    "Provider registration did not refresh");
            openMarketCredentials(instrumentation, activity);
            require(await(() -> findDialogText(instrumentation, "キーを削除") != null), "Delete button is missing");
            clickText(instrumentation, "キーを削除");
            require(await(() -> findDialogText(instrumentation, "保存済みキーを削除しました") != null), "Deletion failed");
            clickText(instrumentation, "閉じる");
            require(await(() -> js(instrumentation, activity,
                    "['stockdio','alpaca'].every(p=>document.querySelector('[data-'+p+'-status]').textContent.includes('未設定'))")),
                    "Provider state did not reset");
            require(await(() -> js(instrumentation, activity,
                    "prefs.alpacaIntraday === true && document.querySelector('#pref-alpacaIntraday').checked")),
                    "Saved Alpaca preference was not rendered");
            require(js(instrumentation, activity,
                    "document.querySelector('#pref-alpacaIntraday').click(); true"), "Cannot toggle Alpaca");
            require(await(() -> !ScanWorker.prefs(context).getBoolean("alpaca-intraday-enabled", true)),
                    "Alpaca toggle was not persisted");
            return "VH_APPROVED_MARKET_CREDENTIALS_OK";
        } finally {
            IntradayMarketData.testTransport = null;
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static void openMarketCredentials(Instrumentation instrumentation, android.app.Activity activity) {
        var hasFocus = new java.util.concurrent.atomic.AtomicBoolean();
        require(await(() -> {
            instrumentation.runOnMainSync(() -> hasFocus.set(activity.hasWindowFocus()));
            return hasFocus.get() && js(instrumentation, activity, "typeof prototypeDraw === 'function'"
                    + " && !!window.VhDevice && !!document.querySelector('[data-native=marketDataCredentials]')");
        }), "Market settings or Android bridge not ready");
        require(js(instrumentation, activity,
                "(() => { const button = document.querySelector('[data-native=marketDataCredentials]');"
                + " if (!button || !button.isConnected) return false; button.click(); return true; })()"),
                "Cannot click the connection settings control");
        require(await(() -> credentialDialogText(instrumentation, "保存・接続テスト"), 15_000),
                "Connection dialog did not appear from approved settings");
    }

    private static boolean credentialDialogText(Instrumentation instrumentation, String text) {
        if (android.os.Build.VERSION.SDK_INT < 29) return findDialogText(instrumentation, text) != null;
        // The native dialog may be visible before UIAutomator exposes its window after a focus change.
        var found = new java.util.concurrent.atomic.AtomicBoolean();
        instrumentation.runOnMainSync(() -> {
            for (var root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                if (root.getWindowVisibility() != View.VISIBLE || passwordField(root, "Stockdio App Key") == null) continue;
                var view = control(root, text, TextView.class);
                if (view != null && view.isShown() && view.getGlobalVisibleRect(new android.graphics.Rect())) {
                    found.set(true);
                    return;
                }
            }
        });
        return found.get();
    }

    private static void clickText(Instrumentation instrumentation, String text) {
        var node = findDialogText(instrumentation, text);
        require(node != null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK), "Cannot select " + text);
    }

    private static void setCredential(Instrumentation instrumentation, String hint, String value) throws IOException {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            var entered = new java.util.concurrent.atomic.AtomicBoolean();
            instrumentation.runOnMainSync(() -> {
                for (var root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    var input = passwordField(root, hint);
                    if (input != null && input.isShown()) {
                        input.requestFocus();
                        input.setText(value);
                        entered.set(true);
                        break;
                    }
                }
            });
            require(entered.get(), "Cannot find visible password field " + hint);
            return;
        }
        var field = new java.util.concurrent.atomic.AtomicReference<AccessibilityNodeInfo>();
        require(await(() -> {
            field.set(credentialNode(instrumentation.getUiAutomation().getRootInActiveWindow(), hint));
            return field.get() != null;
        }), "Cannot find password field " + hint);
        var args = new android.os.Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        if (field.get().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return;
        var bounds = new android.graphics.Rect();
        field.get().getBoundsInScreen(bounds);
        require(!bounds.isEmpty(), "Password field has no touch target: " + hint);
        shell(instrumentation, "input tap " + bounds.centerX() + " " + bounds.centerY());
        // The value is randomly generated, URL-safe test data. It is never printed.
        shell(instrumentation, "input text " + value);
    }

    private static android.widget.EditText passwordField(View view, String hint) {
        if (view instanceof android.widget.EditText input && hint.contentEquals(
                input.getHint() == null ? "" : input.getHint())) return input;
        if (view instanceof ViewGroup parent) {
            for (int i = 0; i < parent.getChildCount(); i++) {
                var found = passwordField(parent.getChildAt(i), hint);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static AccessibilityNodeInfo credentialNode(AccessibilityNodeInfo node, String hint) {
        if (node == null) return null;
        if (node.isEditable() && (hint.contentEquals(node.getHintText() == null ? "" : node.getHintText())
                || hint.contentEquals(node.getText() == null ? "" : node.getText()))) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            var found = credentialNode(node.getChild(i), hint);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean js(Instrumentation instrumentation, android.app.Activity activity, String script) {
        var result = new java.util.concurrent.atomic.AtomicBoolean();
        var done = new CountDownLatch(1);
        instrumentation.runOnMainSync(() -> {
            var web = webView(activity.getWindow().getDecorView());
            if (web == null) done.countDown();
            else web.evaluateJavascript(script, value -> {
                result.set("true".equals(value));
                done.countDown();
            });
        });
        try { return done.await(2, TimeUnit.SECONDS) && result.get(); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static android.webkit.WebView webView(View view) {
        if (view instanceof android.webkit.WebView web) return web;
        if (view instanceof ViewGroup parent) {
            for (int i = 0; i < parent.getChildCount(); i++) {
                var found = webView(parent.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void exerciseDiagnosticCopy(Instrumentation instrumentation, android.app.Activity activity) throws IOException {
        // Notification wake tests deliberately change screen state. Restore it
        // before exercising a screen that requires foreground clipboard access.
        shell(instrumentation, "input keyevent KEYCODE_WAKEUP");
        shell(instrumentation, "wm dismiss-keyguard");
        var context = instrumentation.getTargetContext();
        shell(instrumentation, "cmd statusbar collapse");
        var monitor = instrumentation.addMonitor(DebugDiagnosticsActivity.class.getName(), null, false);
        final android.app.Activity diagnostics;
        try {
            instrumentation.runOnMainSync(() -> {
                var button = control(activity.getWindow().getDecorView(), "デバッグ診断・エラー一覧", Button.class);
                require(button != null && button.performClick(), "Cannot open diagnostics offline");
            });
            diagnostics = instrumentation.waitForMonitorWithTimeout(monitor, 12_000);
            require(diagnostics != null, "Branded diagnostics activity did not start");
        } finally {
            instrumentation.removeMonitor(monitor);
        }
        var hit = new java.util.concurrent.atomic.AtomicReference<android.graphics.Rect>();
        var activityFocus = new java.util.concurrent.atomic.AtomicBoolean();
        var condition = new java.util.concurrent.atomic.AtomicReference<>("not laid out");
        boolean ready = await(() -> {
            instrumentation.runOnMainSync(() -> {
                var decor = diagnostics.getWindow().getDecorView();
                var copy = control(decor, "診断ログをすべてコピー", Button.class);
                if (copy == null) {
                    condition.set("control missing");
                    return;
                }
                var bounds = new android.graphics.Rect();
                boolean inWindow = copy.isShown() && copy.getGlobalVisibleRect(bounds)
                        && bounds.height() >= copy.getHeight() / 2;
                boolean focused = diagnostics.hasWindowFocus();
                condition.set("focus=" + focused + " attached=" + copy.isAttachedToWindow()
                        + " visibleHeight=" + bounds.height() + " buttonHeight=" + copy.getHeight()
                        + " decorHeight=" + decor.getHeight());
                activityFocus.set(focused);
                var location = new int[2];
                copy.getLocationOnScreen(location);
                hit.set(inWindow && copy.getHeight() > 0 ? new android.graphics.Rect(location[0], location[1],
                        location[0] + copy.getWidth(), location[1] + copy.getHeight()) : null);
            });
            if (hit.get() == null) return false;
            if (activityFocus.get()) return true;
            // WindowManager owns input focus. On API 34/35 the Activity focus callback
            // can disagree even while this is the OS-reported focused window.
            try {
                return java.util.Arrays.stream(shell(instrumentation, "dumpsys window").split("\n")).anyMatch(line ->
                        line.contains("mCurrentFocus=") && line.contains(context.getPackageName() + "/"
                                + DebugDiagnosticsActivity.class.getName()));
            } catch (IOException failure) {
                throw new AssertionError("Cannot determine diagnostic window focus", failure);
            }
        });
        if (!ready) {
            // Capture before failing instrumentation can itself return to the launcher.
            var focus = java.util.Arrays.stream(shell(instrumentation, "dumpsys window").split("\n"))
                    .filter(line -> line.contains("mCurrentFocus=") || line.contains("mFocusedApp="))
                    .collect(java.util.stream.Collectors.joining("\n"));
            var task = java.util.Arrays.stream(shell(instrumentation, "dumpsys activity activities").split("\n"))
                    .filter(line -> line.contains("topResumedActivity") || line.contains("mResumedActivity"))
                    .collect(java.util.stream.Collectors.joining("\n"));
            throw new AssertionError("Diagnostic copy control is not visible and focused: "
                    + condition.get() + "\n" + focus + task);
        }
        instrumentation.runOnMainSync(() -> {
            var button = control(diagnostics.getWindow().getDecorView(), "診断ログをすべてコピー", Button.class);
            require(button != null && button.isShown() && button.performClick(), "Cannot activate diagnostic copy");
        });
        var clipboard = context.getSystemService(android.content.ClipboardManager.class);
        var copyCheck = new java.util.concurrent.atomic.AtomicReference<>("empty");
        boolean copied = await(() -> {
            var clip = clipboard.getPrimaryClip();
            if (clip == null) return false;
            var report = clip.getItemAt(0).getText().toString();
            boolean build = report.contains("アプリ: ") && report.contains("（ビルド ");
            boolean offline = report.contains("現在の通信状態: 相場通信オフ");
            boolean posted = report.contains("テスト通知をAndroidに投稿");
            boolean woke = report.contains("点灯を観測");
            boolean privateDetails = report.contains(JP_DETAIL) || report.contains(US_DETAIL);
            copyCheck.set("build=" + build + " offline=" + offline + " posted=" + posted
                    + " woke=" + woke + " privateDetails=" + privateDetails);
            return build && offline && posted && woke && !privateDetails;
        });
        require(copied, "Offline diagnostic copy failed: " + copyCheck.get());
    }

    private static android.widget.ImageView brandImage(View view) {
        if (view instanceof android.widget.ImageView iv
                && iv.getContentDescription() != null
                && "正式採用の黄金エンブレム".contentEquals(iv.getContentDescription()))
            return iv;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                var found = brandImage(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static <T extends TextView> T control(View view, String text, Class<T> type) {
        if (type.isInstance(view) && text.contentEquals(type.cast(view).getText())) return type.cast(view);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                var found = control(group.getChildAt(i), text, type);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static URL openUntilStopped(CountDownLatch disconnected) throws IOException {
        return new URL(null, "https://market.invalid/", new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL address) {
                return new HttpsURLConnection(address) {
                    @Override public void connect() {}
                    @Override public boolean usingProxy() { return false; }
                    @Override public void disconnect() { disconnected.countDown(); }
                    @Override public String getCipherSuite() { return ""; }
                    @Override public java.security.cert.Certificate[] getLocalCertificates() { return null; }
                    @Override public java.security.cert.Certificate[] getServerCertificates() { return null; }
                    @Override public java.io.InputStream getInputStream() {
                        return new java.io.ByteArrayInputStream(new byte[]{1});
                    }
                };
            }
        });
    }

    private static void requireBlocked() throws IOException {
        var destination = new URL(null, "https://market.invalid/", new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL address) {
                throw new AssertionError("Market request reached the transport while off");
            }
        });
        try {
            MarketNetwork.open(destination);
            throw new AssertionError("MarketNetwork.open accepted a request while off");
        } catch (IOException stopped) {
            require(!MarketNetwork.allowed(), "Blocked test should exercise the explicit OFF state");
        }
    }

    private static void sleep(Instrumentation instrumentation, PowerManager power) throws IOException {
        shell(instrumentation, "input keyevent KEYCODE_SLEEP");
        require(await(() -> !power.isInteractive()), "Emulator could not enter screen-off state");
    }

    private static String shell(Instrumentation instrumentation, String command) throws IOException {
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.getUiAutomation().executeShellCommand(command));
             var output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            for (int size; (size = input.read(buffer)) != -1;) output.write(buffer, 0, size);
            return output.toString("UTF-8");
        }
    }

    private static Notification active(NotificationManager manager, int id) {
        for (var item : manager.getActiveNotifications()) {
            if (item.getId() == id) return item.getNotification();
        }
        return null;
    }

    private static long postTime(NotificationManager manager, int id) {
        for (var item : manager.getActiveNotifications()) {
            if (item.getId() == id) return item.getPostTime();
        }
        return 0;
    }

    private static boolean await(BooleanSupplier condition) {
        return await(condition, 3500);
    }

    private static boolean await(BooleanSupplier condition, long timeout) {
        long until = SystemClock.elapsedRealtime() + timeout;
        do {
            if (condition.getAsBoolean()) return true;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < until);
        return false;
    }

    private static void require(boolean success, String message) {
        if (!success) throw new AssertionError(message);
    }
}
