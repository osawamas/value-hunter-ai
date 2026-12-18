package jp.valuehunter.privatewatch;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONException;

import java.text.NumberFormat;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public final class ScanWorker extends Worker {
    private static final String PERIODIC = "japan-watch";
    private static final String MANUAL = "japan-check-now";
    static final String LEGACY_API_REQUEST = "explicit_legacy_api_request";
    private static final String LEGACY_CHANNEL = "value-alerts";
    static final String CHANNEL = "value-alerts-visible-v2";
    static final String COIN_CHANNEL = "value-alerts-coin-v2";
    private static final String PREVIOUS_COIN_CHANNEL = "value-alerts-coin-v1";
    static final String SOUND_CHANNEL = "value-alerts-bell-v1";
    static final String NOTIFICATION_SOUND = "notification_bell_enabled";
    static final String NOTIFICATIONS_ENABLED = "notification_posts_enabled";
    static final int TEST_NOTIFICATION_ID = 2;
    private static final int SCREEN_VERSION = 2;
    private static final Object SCAN_LOCK = new Object();

    public ScanWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("private-stock-watch", Context.MODE_PRIVATE);
    }

    static void cancelLegacyApiWork(Context context) {
        var work = WorkManager.getInstance(context);
        for (String name : new String[] {PERIODIC, MANUAL, "us-watch", "us-check-now", "sg-watch", "sg-check-now"}) {
            work.cancelUniqueWork(name);
        }
        var manager = context.getSystemService(NotificationManager.class);
        manager.cancel(1);
        manager.cancel(3);
        manager.cancel(4);
    }

    private static Data legacyApiRequest() {
        return new Data.Builder().putBoolean(LEGACY_API_REQUEST, true).build();
    }

    static void schedule(Context context) {
        if (!MarketNetwork.requested()) return;
        var connected = connected();
        var work = WorkManager.getInstance(context);
        work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(ScanWorker.class, 6, TimeUnit.HOURS)
                        .setInputData(legacyApiRequest()).setConstraints(connected).build());
    }

    static void scheduleUs(Context context) {
        if (!MarketNetwork.requested()) return;
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("us-watch", ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(UsScanWorker.class, 6, TimeUnit.HOURS)
                        .setInitialDelay(6, TimeUnit.HOURS).setInputData(legacyApiRequest()).setConstraints(connected()).build());
        WorkManager.getInstance(context).enqueueUniqueWork("us-check-now", ExistingWorkPolicy.KEEP,
                new OneTimeWorkRequest.Builder(UsScanWorker.class).setInputData(legacyApiRequest()).setConstraints(connected()).build());
    }

    static void checkSingapore(Context context) {
        if (!MarketNetwork.requested()) return;
        WorkManager.getInstance(context).enqueueUniqueWork("sg-check-now", ExistingWorkPolicy.REPLACE,
                new OneTimeWorkRequest.Builder(SgCheckWorker.class).setInputData(legacyApiRequest()).setConstraints(connected())
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build());
    }

    static void scheduleSingaporeWatch(Context context) {
        if (!MarketNetwork.requested()) return;
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("sg-watch", ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(SgCheckWorker.class, 6, TimeUnit.HOURS)
                        .setInitialDelay(6, TimeUnit.HOURS).setInputData(legacyApiRequest()).setConstraints(connected())
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build());
    }

    static void stopSingaporeWatch(Context context) {
        WorkManager.getInstance(context).cancelUniqueWork("sg-watch");
    }

    private static Constraints connected() {
        return MarketNetwork.constraints(NetworkType.CONNECTED);
    }

    static void checkNow(Context context) {
        if (!MarketNetwork.requested()) return;
        var connected = connected();
        WorkManager.getInstance(context).enqueueUniqueWork(MANUAL, ExistingWorkPolicy.KEEP,
                new OneTimeWorkRequest.Builder(ScanWorker.class).setInputData(legacyApiRequest()).setConstraints(connected).build());
    }

    @NonNull @Override public Result doWork() {
        if (!MarketNetwork.allowed()) return MarketNetwork.pausedWork();
        if (!getInputData().getBoolean(LEGACY_API_REQUEST, false)) return Result.success();
        synchronized (SCAN_LOCK) {
            return scan();
        }
    }

    private Result scan() {
        Context context = getApplicationContext();
        SharedPreferences state = prefs(context);
        String key = state.getString("key", "");
        if (key.isEmpty()) return Result.success();
        boolean delayed = state.getBoolean("delayed", true);
        // Rebuild the baseline when introducing a new screening tier.
        boolean currentScreen = state.getInt("screen_version", 1) == SCREEN_VERSION;
        String lastDate = currentScreen ? state.getString("latest_date", "") : "";
        status(state, "株価と指標を確認中…");
        try {
            var snapshot = new JQuants(key).scan(delayed, lastDate);
            if (isStopped() || !key.equals(state.getString("key", ""))
                    || delayed != state.getBoolean("delayed", true)) return Result.success();
            if (snapshot == null) {
                status(state, "この時点で取得できる新しい取引日はなかった");
                return Result.success();
            }
            if (!WatchTransitions.shouldStoreSnapshot(lastDate, snapshot.date())) {
                status(state, "取得した取引日が保存済みの基準日以前のため、監視履歴を維持した");
                return Result.success();
            }
            var candidates = snapshot.candidates();
            var previous = state.getStringSet("qualified", new HashSet<>());
            var added = WatchTransitions.newEntrants(lastDate, snapshot.date(), candidates, previous);
            var codes = new HashSet<String>();
            var lines = new JSONArray();
            for (var candidate : candidates) {
                codes.add(candidate.code());
                lines.put(format(candidate));
            }
            var editor = state.edit().putInt("screen_version", SCREEN_VERSION)
                    .putString("latest_date", snapshot.date().toString())
                    .putStringSet("qualified", codes).putString("rows", lines.toString())
                    .putString("status", "取得完了 · 条件に該当 " + codes.size() + "銘柄");
            // Commit the date and the qualifying set together before posting the notification.
            if (!editor.commit()) return Result.retry();
            if (!added.isEmpty()) {
                notifyUser(snapshot.date().toString(), added.size(), format(added.get(0)), delayed);
            }
            return Result.success();
        } catch (JQuants.HttpFailure error) {
            status(state, "J-Quantsから取得できなかった（HTTP " + error.status + "）。キー・プラン・接続を確認");
            return retryTransient(error.status == 429 || error.status >= 500);
        } catch (JSONException error) {
            status(state, "株価・銘柄・指標の応答を照合できなかった");
            return retryTransient(true);
        } catch (java.io.IOException error) {
            status(state, "接続できないか、取得できる終値がまだない");
            return retryTransient(true);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Result.retry();
        }
    }

    private Result retryTransient(boolean transientFailure) {
        return transientFailure && getRunAttemptCount() < 2 ? Result.retry() : Result.failure();
    }

    private static void status(SharedPreferences state, String value) {
        state.edit().putString("status", value).apply();
    }

    private static String format(JapanScreen.Candidate row) {
        var currency = NumberFormat.getNumberInstance(Locale.JAPAN);
        currency.setMaximumFractionDigits(3);
        String lotNote = row.quantity() == 1 ? "（単元未満）" : "";
        return String.format(Locale.JAPAN, "%s %s\n%d株 %s円%s   PER %.2f倍   PBR %.2f倍",
                row.code(), row.name(), row.quantity(), currency.format(row.cost()), lotNote, row.per(), row.pbr());
    }

    private void notifyUser(String date, int count, String example, boolean delayed) {
        String detail = date + "の終値" + (delayed ? "（遅延データ）" : "") + "\n" + example;
        postNotification(getApplicationContext(), 1, "新しい割安候補 " + count + "銘柄", detail);
    }

    static boolean testNotification(Context context) {
        String mode = notificationSoundRequested(context) ? "通知音あり" : "無音通知";
        return postNotification(context, TEST_NOTIFICATION_ID, context.getString(R.string.app_name) + " " + mode + "テスト", mode + "と画面点灯のテスト");
    }

    static final String ALERT_GENERATION = "public_alert_generation";
    static final String FINANCIAL_ALERT_GENERATION = "public_financial_alert_generation";

    static void setNotificationsRequested(android.content.SharedPreferences state, boolean enabled) {
        if (state.getBoolean(NOTIFICATIONS_ENABLED, true) == enabled) return;
        var edit = state.edit().putBoolean(NOTIFICATIONS_ENABLED, enabled);
        if (!enabled) edit.putLong(ALERT_GENERATION, state.getLong(ALERT_GENERATION, 0) + 1);
        edit.apply();
    }

    static boolean notificationsRequested(Context context) {
        return prefs(context).getBoolean(NOTIFICATIONS_ENABLED, true);
    }

    static boolean notificationSoundRequested(Context context) {
        return prefs(context).getBoolean(NOTIFICATION_SOUND, false);
    }

    static void setNotificationSoundRequested(SharedPreferences state, boolean enabled) {
        if (state.getBoolean(NOTIFICATION_SOUND, false) != enabled)
            state.edit().putBoolean(NOTIFICATION_SOUND, enabled).apply();
    }

    static String alertChannelId(Context context) {
        if (!notificationSoundRequested(context)) return CHANNEL;
        var manager = context.getSystemService(NotificationManager.class);
        if (manager == null || manager.getNotificationChannel(COIN_CHANNEL) != null) return COIN_CHANNEL;
        // An old channel may carry deliberate user restrictions or a custom sound.
        // Preserve those settings rather than silently enabling a fresh audible channel.
        for (String previous : new String[]{PREVIOUS_COIN_CHANNEL, SOUND_CHANNEL}) {
            var old = manager.getNotificationChannel(previous);
            if (old != null && (old.getSound() == null
                    || old.getImportance() < NotificationManager.IMPORTANCE_DEFAULT
                    || Build.VERSION.SDK_INT >= 30 && old.hasUserSetSound())) return previous;
        }
        return COIN_CHANNEL;
    }

    static boolean alertsEnabled(Context context) {
        return notificationsRequested(context) && systemAllowsAlerts(context);
    }

    static boolean systemAllowsAlerts(Context context) {
        return systemAlertBlockReason(context).isEmpty();
    }

    static String alertBlockReason(Context context) {
        return notificationsRequested(context) ? systemAlertBlockReason(context) : "アプリの通知がオフ";
    }

    private static String systemAlertBlockReason(Context context) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return "通知の権限が未許可";
        var manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return "端末の通知設定でブロック";
        // Preserve the existing channel block, including legacy installations.
        var channel = manager.getNotificationChannel(CHANNEL);
        if (channel == null) channel = manager.getNotificationChannel(LEGACY_CHANNEL);
        if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE)
            return "割安通知チャンネルがオフ";
        if (notificationSoundRequested(context)) channel = manager.getNotificationChannel(alertChannelId(context));
        return channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE
                ? "割安通知チャンネルがオフ" : "";
    }

    static Intent alertSettings(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) {
            return new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
        }
        var old = manager.getNotificationChannel(LEGACY_CHANNEL);
        var silent = manager.getNotificationChannel(CHANNEL);
        String settingsChannel = silent == null && old != null
                && old.getImportance() == NotificationManager.IMPORTANCE_NONE ? LEGACY_CHANNEL
                : silent != null && silent.getImportance() == NotificationManager.IMPORTANCE_NONE ? CHANNEL
                : alertChannelId(context);
        if (!LEGACY_CHANNEL.equals(settingsChannel)) createAlertChannel(context, manager, settingsChannel);
        return new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName())
                .putExtra(Settings.EXTRA_CHANNEL_ID, settingsChannel);
    }

    private static void createAlertChannel(Context context, NotificationManager manager, String channelId) {
        boolean bell = SOUND_CHANNEL.equals(channelId);
        boolean coin = COIN_CHANNEL.equals(channelId) || PREVIOUS_COIN_CHANNEL.equals(channelId);
        var channel = new NotificationChannel(channelId, bell ? "割安候補（寺の鐘）" : coin ? "割安候補（賽銭箱の音）" : "割安候補（無音）",
                NotificationManager.IMPORTANCE_DEFAULT);
        if (bell || coin) {
            // Resource name rather than numeric ID stays valid across app updates.
            var uri = android.net.Uri.parse("android.resource://" + context.getPackageName()
                    + (bell ? "/raw/temple_bell_notification" : "/raw/saisen_coin_two_hits_1sec"));
            var attributes = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
            channel.setSound(uri, attributes);
        } else channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        manager.createNotificationChannel(channel);
    }

    static boolean postNotification(Context context, int id, String title, String detail) {
        return postNotification(context, id, title, detail, notificationReceipt(title, detail), () -> true);
    }

    static boolean postNotification(Context context, int id, String title, String detail, String receipt,
                                    java.util.function.BooleanSupplier enabled) {
        boolean trackInteraction = id != TEST_NOTIFICATION_ID;
        String kind = trackInteraction ? "相場通知" : "テスト通知";
        var manager = context.getSystemService(NotificationManager.class);
        String receiptKey = id + "-" + receipt;
        var tap = trackInteraction ? NotificationDismissal.openIntent(context, receiptKey)
                : PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        var extras = new android.os.Bundle();
        extras.putString(NOTIFICATION_RECEIPT, receipt);
        String preview = notificationPreview(detail);
        try {
            boolean[] submitted = {false};
            Runnable post = () -> {
                String blocked = alertBlockReason(context);
                if (!enabled.getAsBoolean() || !blocked.isEmpty() || (trackInteraction && !MarketNetwork.allowed())) {
                    DiagnosticLog.record(context, DiagnosticLog.Area.ALERT,
                            kind + "を投稿せず: " + (blocked.isEmpty() ? DiagnosticLog.route() : blocked));
                    throw new SecurityException("Notifications disabled before submission");
                }
                String channelId = alertChannelId(context);
                createAlertChannel(context, manager, channelId);
                // Android enforces ringer mode, notification volume and Do Not Disturb.
                // Never play separately through a media player or alarm stream.
                if (!trackInteraction) manager.cancel(id);
                manager.notify(id, new Notification.Builder(context, channelId)
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setContentTitle(title)
                        .setContentText(preview.replace('\n', ' '))
                        .setStyle(new Notification.BigTextStyle().bigText(preview))
                        .setDeleteIntent(trackInteraction ? NotificationDismissal.intent(context, receiptKey) : null)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .addExtras(extras).setContentIntent(tap).setAutoCancel(true).setOnlyAlertOnce(trackInteraction).build());
                submitted[0] = true;
                if (trackInteraction) NotificationDismissal.recordSubmission(context, receiptKey);
                DiagnosticLog.record(context, DiagnosticLog.Area.ALERT, kind + "をAndroidに投稿");
            };
            if (!trackInteraction) {
                post.run();
                NotificationScreenWake.afterPost(context);
                return true;
            }
            long now = System.currentTimeMillis();
            boolean delivered = NotificationHistory.deliver(NotificationHistory.file(context), receiptKey, title, detail, now, () -> {
                if (manager != null) {
                    for (var active : manager.getActiveNotifications()) {
                        if (active.getId() == id && active.getTag() == null && active.getNotification().extras != null
                                && receipt.equals(active.getNotification().extras.getString(NOTIFICATION_RECEIPT))) {
                            return active.getPostTime();
                        }
                    }
                }
                return NotificationDismissal.recordedAt(context, receiptKey, now);
            }, post, () -> NotificationScreenWake.afterPost(context));
            if (delivered && !submitted[0]) DiagnosticLog.record(context, DiagnosticLog.Area.ALERT,
                    "同じ相場通知は投稿済み · 再投稿を省略");
            return delivered;
        } catch (SecurityException | java.io.IOException unavailable) {
            DiagnosticLog.record(context, DiagnosticLog.Area.ALERT,
                    kind + (unavailable instanceof SecurityException ? "の投稿を拒否" : "の履歴を保存できず"));
            return false;
        }
    }

    private static final String NOTIFICATION_RECEIPT = "jp.valuehunter.privatewatch.delivery";

    static String notificationPreview(String detail) {
        int end = -1;
        for (int line = 0; line < 13; line++) {
            end = detail.indexOf('\n', end + 1);
            if (end < 0) return detail;
        }
        return detail.substring(0, end) + "\n続きは通知履歴";
    }

    static String notificationReceipt(String title, String detail) {
        return UsReferenceAlerts.sha256((title.length() + ":" + title + detail)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

}
