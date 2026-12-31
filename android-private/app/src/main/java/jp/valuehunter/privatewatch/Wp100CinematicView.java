package jp.valuehunter.privatewatch;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/** Native playback of the approved opening artwork, fitted uniformly to tall displays. */
final class Wp100CinematicView extends View {
    private static final int BACKGROUND = 0xff030912;
    private static final long DURATION_MS = 5400;
    private final Bitmap artwork;
    private final Runnable completed;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF composition = new RectF();
    private final int[] maskColors = new int[5];
    private final float[] regions = {0f, .30f, .49f, .66f, 1f};
    private long started;
    private long elapsed;
    private boolean done;

    Wp100CinematicView(Context context, Bitmap artwork, Runnable completed) {
        super(context);
        this.artwork = artwork;
        this.completed = completed;
        setContentDescription("CINEMATIC OPENING III — ACTION");
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        float scale = Math.min((float) width / artwork.getWidth(), (float) height / artwork.getHeight());
        float fittedWidth = artwork.getWidth() * scale;
        float fittedHeight = artwork.getHeight() * scale;
        composition.set((width - fittedWidth) / 2, (height - fittedHeight) / 2,
                (width + fittedWidth) / 2, (height + fittedHeight) / 2);
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        long now = SystemClock.uptimeMillis();
        if (visibility == VISIBLE) {
            if (started == 0) started = now;
            invalidate();
        } else if (started != 0) {
            elapsed += now - started;
            started = 0;
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(BACKGROUND);
        if (composition.isEmpty()) return;
        if (started == 0) started = SystemClock.uptimeMillis();
        float time = Math.min(DURATION_MS, elapsed + SystemClock.uptimeMillis() - started);
        paint.setShader(null);
        canvas.drawBitmap(artwork, null, composition, paint);
        if (time < DURATION_MS) {
            float emblem = reveal(time, 150, 1400);
            float earth = reveal(time, 1400, 1600);
            float title = reveal(time, 2900, 1600);
            float finish = reveal(time, 4300, 1100);
            maskColors[0] = shadow(emblem, finish);
            maskColors[1] = shadow(emblem, finish);
            maskColors[2] = shadow(title, finish);
            maskColors[3] = shadow(earth, finish);
            maskColors[4] = shadow(earth, finish);
            paint.setShader(new LinearGradient(0, composition.top, 0, composition.bottom,
                    maskColors, regions, Shader.TileMode.CLAMP));
            canvas.drawRect(composition, paint);
            glow(canvas, .50f, .245f, time, 850, 600, 0xa0ffbf57);
            glow(canvas, .57f, .66f, time, 2200, 650, 0x906bcaff);
            glow(canvas, .15f + .70f * title, .51f, time, 3660, 640, 0x90ffdba0);
            paint.setShader(null);
            postInvalidateOnAnimation();
        } else if (!done) {
            done = true;
            post(completed);
        }
    }

    private void glow(Canvas canvas, float x, float y, float time, float center, float span, int color) {
        float intensity = 1f - Math.abs(time - center) / span;
        if (intensity <= 0f) return;
        float cx = composition.left + x * composition.width();
        float cy = composition.top + y * composition.height();
        float radius = composition.width() * .36f;
        int alpha = Math.round((color >>> 24) * intensity * intensity);
        paint.setShader(new RadialGradient(cx, cy, radius, (color & 0xffffff) | alpha << 24,
                color & 0xffffff, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius, paint);
    }

    private static int shadow(float revealed, float finish) {
        return (BACKGROUND & 0xffffff) | Math.round(225 * (1 - revealed) * (1 - finish)) << 24;
    }

    private static float reveal(float time, float start, float duration) {
        float position = Math.max(0, Math.min(1, (time - start) / duration));
        return position * position * (3 - 2 * position);
    }
}
