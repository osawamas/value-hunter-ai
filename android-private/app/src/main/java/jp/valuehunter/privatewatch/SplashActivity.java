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
    private static final int BACKGROUND = 0xff030912;
    private static final String ASSET = "file:///android_asset/brand_cinematic.html";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WebView web;
    private boolean entered, resumed, ready, fallback;
    private long watchdogRemaining = 12_000;
    private long resumedAt;
    private final Runnable watchdog = this::showFallback;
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
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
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
                    if (request.isForMainFrame()) showFallback();
                }
                @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                    showFallback();
                    return true;
                }
            });
            web.setWebChromeClient(new WebChromeClient() {
                @Override public void onReceivedTitle(WebView view, String title) {
                    if (view != web || fallback) return;
                    switch (title) {
                        case "VH_SPLASH_OPENING", "VH_SPLASH_COMPLETE" -> Log.i(TAG, title);
                        case "VH_SPLASH_DONE" -> {
                            Log.i(TAG, title);
                            handler.removeCallbacks(watchdog);
                            handler.post(enter);
                        }
                        case "VH_SPLASH_ERROR" -> showFallback();
                    }
                }
            });
            setContentView(web);
            web.loadUrl(ASSET);
        } catch (RuntimeException unavailable) {
            showFallback();
        }
    }

    private void showFallback() {
        if (fallback || entered || isFinishing() || isDestroyed()) return;
        fallback = true;
        Log.w(TAG, "VH_SPLASH_FALLBACK");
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

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (web != null) {
            web.onResume();
            resumedAt = SystemClock.uptimeMillis();
            if (!ready) handler.postDelayed(watchdog, watchdogRemaining);
        }
        if (ready) handler.post(enter);
    }

    @Override protected void onPause() {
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
