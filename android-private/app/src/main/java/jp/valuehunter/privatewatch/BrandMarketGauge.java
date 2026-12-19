package jp.valuehunter.privatewatch;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import java.util.regex.Pattern;

/** Shows coverage from the saved market report. There is no simulated percentage. */
final class BrandMarketGauge extends View {
    private static final Pattern COUNTS = Pattern.compile("割安判定 (\\d+) / (\\d+)銘柄");
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final String market;
    private final int color;
    private long assessed, target;

    BrandMarketGauge(Context context, String market, int color) {
        super(context);
        this.market = market;
        this.color = color;
    }

    void update(String summary) {
        var match = COUNTS.matcher(summary);
        long nextAssessed = 0, nextTarget = 0;
        if (match.find()) {
            try {
                nextAssessed = Long.parseLong(match.group(1));
                nextTarget = Long.parseLong(match.group(2));
                if (nextAssessed > nextTarget) nextTarget = 0;
            } catch (NumberFormatException invalid) {
                nextTarget = 0;
            }
        }
        assessed = nextAssessed;
        target = nextTarget;
        setContentDescription(market + " " + (target > 0 ? assessed + " / " + target + "銘柄" : "未確認"));
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float d = getResources().getDisplayMetrics().density;
        float x = getWidth() / 2f, y = getHeight() / 2f;
        float radius = Math.min(Math.min(x, y) - 5 * d, 49 * d);
        if (radius <= 0) return;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3 * d);
        paint.setColor(0xff33465b);
        canvas.drawCircle(x, y, radius, paint);
        if (target > 0) {
            paint.setColor(color);
            canvas.drawArc(x - radius, y - radius, x + radius, y + radius,
                    -90, 360f * assessed / target, false, paint);
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setColor(0xffedf1f7);
        paint.setTextSize(12 * d);
        canvas.drawText(market, x, y - 6 * d, paint);
        paint.setColor(color);
        canvas.drawText(target > 0 ? String.format(java.util.Locale.JAPAN, "%.1f%%", assessed * 100.0 / target)
                : "未確認", x, y + 14 * d, paint);
    }
}
