package jp.valuehunter.privatewatch;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.IOException;

/** Approved cinematic artwork, entirely local. No network or JavaScript bridge. */
public final class SplashActivity extends Activity {
    private static final String TAG = "VhCinematic";
    private static final long WATCHDOG_MS = 12_000;
    private static final int BACKGROUND = 0xff030912;
    private static final String ASSET = "file:///android_asset/brand_cinematic.html";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WebView web;
    private boolean entered, resumed, ready, fallback;
    private boolean openingDrawn;
    private long watchdogRemaining = WATCHDOG_MS;
    private long resumedAt;
    private boolean wp100LaunchDispatched;
    private boolean wp100RootPaused;
    private final Runnable watchdog = () -> showFallback(openingDrawn ? "playback timeout" : "load timeout");
    private final Runnable enter = () -> {
        if (entered || isFinishing() || isDestroyed()) return;
        ready = true;
        if (!resumed) return;
        entered = true;
        handler.removeCallbacks(watchdog);
        startActivity(new Intent(this, MainActivity.class));
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finish();
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Log.i(TAG, "VH_LAUNCH task=" + getTaskId() + " root=" + isTaskRoot()
                + " restored=" + (state != null) + " flags=" + getIntent().getFlags()
                + " action=" + getIntent().getAction());
        if (Intent.ACTION_MAIN.equals(getIntent().getAction())
                && getIntent().hasCategory(Intent.CATEGORY_LAUNCHER) && !isTaskRoot()) {
            finish();
            return;
        }
        if (state != null) {
            startActivity(new Intent(this, MainActivity.class));
            finish();
            return;
        }
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        if (android.os.Build.MANUFACTURER.equalsIgnoreCase("OUKITEL")
                && android.os.Build.MODEL.replaceAll("[^A-Za-z0-9]", "").toUpperCase(java.util.Locale.ROOT)
                        .startsWith("WP100TITAN")) {
            if (resumeExistingWp100Task()) {
                finish();
                return;
            }
            // Keep the MAIN/LAUNCHER component as the task root for OEM launchers.
            wp100LaunchDispatched = true;
            Log.i(TAG, "VH_LAUNCH_VIDEO new_task=" + getTaskId());
            startActivity(new Intent(this, Wp100VideoSplashActivity.class));
            overridePendingTransition(0, 0);
            return;
        }
        try {
            web = new WebView(this);
            web.setBackgroundColor(BACKGROUND);
            web.setVerticalScrollBarEnabled(false);
            web.setHorizontalScrollBarEnabled(false);
            web.getSettings().setJavaScriptEnabled(true);
            web.getSettings().setAllowFileAccess(false);
            web.getSettings().setAllowContentAccess(false);
            web.getSettings().setBlockNetworkLoads(true);
            web.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return true;
                }
                @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                    if (request.isForMainFrame()) showFallback("page load");
                }
                @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                    showFallback("renderer gone");
                    return true;
                }
            });
            web.setWebChromeClient(new WebChromeClient() {
                @Override public void onReceivedTitle(WebView view, String title) {
                    if (view != web || fallback) return;
                    switch (title) {
                        case "VH_SPLASH_OPENING" -> {
                            Log.i(TAG, title);
                            if (!openingDrawn) {
                                openingDrawn = true;
                                // Give a cold renderer separate budgets for loading and playback.
                                watchdogRemaining = WATCHDOG_MS;
                                if (resumed) armWatchdog();
                            }
                        }
                        case "VH_SPLASH_COMPLETE" -> Log.i(TAG, title);
                        case "VH_SPLASH_DONE" -> {
                            Log.i(TAG, title);
                            handler.removeCallbacks(watchdog);
                            handler.post(enter);
                        }
                        case "VH_SPLASH_ERROR" -> showFallback("artwork decode");
                    }
                }
            });
            setContentView(web);
            web.loadUrl(ASSET);
        } catch (RuntimeException unavailable) {
            showFallback("WebView unavailable");
        }
    }

    private void showFallback(String reason) {
        if (fallback || entered || isFinishing() || isDestroyed()) return;
        fallback = true;
        Log.w(TAG, "VH_SPLASH_FALLBACK " + reason);
        handler.removeCallbacks(watchdog);
        handler.removeCallbacks(enter);
        releaseWeb();
        Bitmap art = null;
        try (var stream = getAssets().open("brand_splash.webp")) {
            art = BitmapFactory.decodeStream(stream);
        } catch (IOException ignored) { }
        if (art != null) {
            ImageView image = new ImageView(this);
            image.setBackgroundColor(BACKGROUND);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setImageBitmap(art);
            setContentView(image);
        } else {
            TextView title = new TextView(this);
            title.setBackgroundColor(BACKGROUND);
            title.setGravity(Gravity.CENTER);
            title.setTextColor(0xffffe3c5);
            title.setTextSize(24);
            title.setText("他力本願寺VH\nVALUE HUNTER AI");
            setContentView(title);
        }
        handler.postDelayed(enter, 2350);
    }

    private void releaseWeb() {
        if (web == null) return;
        WebView old = web;
        web = null;
        if (old.getParent() instanceof ViewGroup) ((ViewGroup) old.getParent()).removeView(old);
        old.destroy();
    }

    private boolean resumeExistingWp100Task() {
        var manager = getSystemService(android.app.ActivityManager.class);
        if (manager == null) return false;
        String main = MainActivity.class.getName();
        String videoActivity = Wp100VideoSplashActivity.class.getName();
        for (var task : manager.getAppTasks()) {
            try {
                var info = task.getTaskInfo();
                if (info.taskId == getTaskId() || info.topActivity == null) continue;
                String top = info.topActivity.getClassName();
                var base = info.baseActivity;
                if (!main.equals(top) && !videoActivity.equals(top)
                        && (base == null || !main.equals(base.getClassName())
                                && !SplashActivity.class.getName().equals(base.getClassName()))) continue;
                task.moveToFront();
                Log.i(TAG, "VH_LAUNCH_RESUME incoming=" + getTaskId() + " existing=" + info.taskId);
                return true;
            } catch (IllegalArgumentException | IllegalStateException | SecurityException vanished) {
                Log.w(TAG, "VH_LAUNCH_RECENT_UNAVAILABLE " + vanished.getClass().getSimpleName());
            }
        }
        return false;
    }

    @Override protected void onResume() {
        super.onResume();
        if (wp100RootPaused) {
            finish();
            return;
        }
        resumed = true;
        if (web != null) {
            web.onResume();
            if (!ready) armWatchdog();
        }
        if (ready) handler.post(enter);
    }

    private void armWatchdog() {
        handler.removeCallbacks(watchdog);
        resumedAt = SystemClock.uptimeMillis();
        handler.postDelayed(watchdog, watchdogRemaining);
    }

    @Override protected void onPause() {
        if (wp100LaunchDispatched) wp100RootPaused = true;
        resumed = false;
        handler.removeCallbacks(watchdog);
        if (web != null) {
            watchdogRemaining = Math.max(0, watchdogRemaining - (SystemClock.uptimeMillis() - resumedAt));
            web.onPause();
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(enter);
        handler.removeCallbacks(watchdog);
        releaseWeb();
        super.onDestroy();
    }
}
