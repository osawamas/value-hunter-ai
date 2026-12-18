package jp.valuehunter.privatewatch;

import android.app.Activity;
import android.content.Intent;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;

import java.io.IOException;

/** Portrait-only playback of the original WP100 opening. No renderer or network dependency. */
public final class Wp100VideoSplashActivity extends Activity implements SurfaceHolder.Callback {
    private static final String ASSET = "VH_WP100_Cinematic_60fps.mp4";
    private static final String TAG = "VhCinematic";
    private static final int BACKGROUND = 0xff030912;
    private MediaPlayer player;
    private MediaPlayer chant;
    private SurfaceView video;
    private FrameLayout frame;
    private boolean resumed, prepared, finished;
    private int position;
    private final Runnable timeout = () -> fail("prepare_timeout");

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        if (state != null) position = state.getInt("videoPosition");
        frame = new FrameLayout(this);
        frame.setBackgroundColor(BACKGROUND);
        video = new SurfaceView(this);
        frame.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        frame.addOnLayoutChangeListener((view, left, top, right, bottom, a, b, c, d) -> fit());
        video.getHolder().addCallback(this);
        setContentView(frame);
    }

    @Override public void surfaceCreated(SurfaceHolder surface) {
        if (finished || player != null) return;
        try (var original = getAssets().openFd(ASSET)) {
            MediaPlayer opening = new MediaPlayer();
            player = opening;
            opening.setDisplay(surface);
            opening.setVolume(0f, 0f);
            opening.setDataSource(original.getFileDescriptor(), original.getStartOffset(), original.getLength());
            opening.setOnPreparedListener(ready -> {
                if (ready != player) return;
                prepared = true;
                frame.removeCallbacks(timeout);
                fit();
                if (position > 0) ready.seekTo(position);
                startIfVisible();
            });
            opening.setOnInfoListener((active, what, extra) -> {
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    String event = "VH_WP100_VIDEO_FIRST_FRAME task=" + getTaskId();
                    Log.i(TAG, event);
                    var context = getApplicationContext();
                    new Thread(() -> DiagnosticLog.record(context, DiagnosticLog.Area.STARTUP, event),
                            "wp100-first-frame").start();
                }
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_TRACK_LAGGING)
                    Log.w(TAG, "VH_WP100_VIDEO_TRACK_LAGGING " + extra);
                return false;
            });
            opening.setOnCompletionListener(active -> {
                if (active == player) {
                    Log.i(TAG, "VH_WP100_VIDEO_COMPLETE");
                    enterHome();
                }
            });
            opening.setOnErrorListener((active, what, extra) -> {
                if (active == player) fail("decoder_" + what + "_" + extra);
                return true;
            });
            frame.postDelayed(timeout, 10_000);
            opening.prepareAsync();
        } catch (IOException | RuntimeException unavailable) {
            fail("asset_or_surface_" + unavailable.getClass().getSimpleName());
        }
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.i(TAG, "VH_WP100_SURFACE task=" + getTaskId() + " buffer=" + width + "x" + height);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        rememberPosition();
        stopChant();
        release();
    }

    private void fit() {
        if (!prepared || player == null || frame.getWidth() == 0 || frame.getHeight() == 0) return;
        int width = player.getVideoWidth(), height = player.getVideoHeight();
        if (width <= 0 || height <= 0) return;
        // The approved 1080x2460 export contains approximately 270px of dark padding
        // at each end. Clip through the parent at playback time, preserving the source bytes.
        int compositionHeight = width == 1080 && height == 2460 ? 1920 : height;
        double widthScale = (double) frame.getWidth() / width;
        double heightScale = (double) frame.getHeight() / height;
        double scale = Math.min(widthScale, heightScale);
        if (compositionHeight != height) {
            // A maximum 5% clip on each side protects the composition on very narrow screens.
            double compositionScale = Math.min((double) frame.getHeight() / compositionHeight, widthScale / 0.90);
            scale = Math.max(scale, compositionScale);
        }
        final double appliedScale = scale;
        var layout = (FrameLayout.LayoutParams) video.getLayoutParams();
        int fittedWidth = (int)Math.round(width * scale), fittedHeight = (int)Math.round(height * scale);
        if (layout.width == fittedWidth && layout.height == fittedHeight) return;
        layout.width = fittedWidth;
        layout.height = fittedHeight;
        video.setLayoutParams(layout);
        video.post(() -> Log.i(TAG, "VH_WP100_GEOMETRY task=" + getTaskId()
                + " window=" + getWindow().getDecorView().getWidth() + "x" + getWindow().getDecorView().getHeight()
                + " parent=" + frame.getWidth() + "x" + frame.getHeight()
                + " surface=" + video.getWidth() + "x" + video.getHeight()
                + " position=" + video.getLeft() + "," + video.getTop()
                + " scale=" + appliedScale + " insets=" + video.getRootWindowInsets()));
    }

    private void startIfVisible() {
        if (!resumed || !prepared || finished || player == null || player.isPlaying()) return;
        player.start();
        var audio = getSystemService(android.media.AudioManager.class);
        if (audio == null || audio.getRingerMode() != android.media.AudioManager.RINGER_MODE_NORMAL
                || audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) == 0) return;
        try {
            if (chant == null) chant = MediaPlayer.create(this, R.raw.tarikihonganji_splash_distant_chant_mix);
            if (chant != null) {
                chant.seekTo(player.getCurrentPosition());
                chant.start();
            }
        } catch (RuntimeException unavailable) {
            stopChant();
        }
    }

    private void stopChant() {
        if (chant != null) {
            chant.release();
            chant = null;
        }
    }

    private void rememberPosition() {
        if (prepared && player != null && !finished) position = player.getCurrentPosition();
    }

    private void fail(String reason) {
        if (finished || isDestroyed()) return;
        Log.e(TAG, "VH_WP100_VIDEO_FAILED " + reason);
        var context = getApplicationContext();
        new Thread(() -> DiagnosticLog.record(context, DiagnosticLog.Area.STARTUP,
                "WP100起動動画の再生失敗 · " + reason), "wp100-video-diagnostic").start();
        enterHome();
    }

    private void enterHome() {
        if (finished || isFinishing() || isDestroyed()) return;
        finished = true;
        stopChant();
        frame.removeCallbacks(timeout);
        if (isTaskRoot()) startActivity(new Intent(this, MainActivity.class));
        overridePendingTransition(0, 0);
        finish();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        startIfVisible();
    }

    @Override protected void onPause() {
        resumed = false;
        stopChant();
        rememberPosition();
        if (prepared && player != null && player.isPlaying()) player.pause();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        rememberPosition();
        state.putInt("videoPosition", position);
        super.onSaveInstanceState(state);
    }

    private void release() {
        frame.removeCallbacks(timeout);
        if (player != null) {
            player.release();
            player = null;
        }
        prepared = false;
    }

    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
