package jp.valuehunter.privatewatch;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.widget.ImageView;

final class BrandEmblem {
    static final String SOURCE = "VH_OFFICIAL_GOLD_EMBLEM_20261208.webp";
    private static Bitmap original;

    private BrandEmblem() {}

    static synchronized Bitmap bitmap(Context context) {
        if (original == null) {
            try (var stream = context.getAssets().open(SOURCE)) {
                original = BitmapFactory.decodeStream(stream);
            } catch (java.io.IOException unavailable) {
                throw new IllegalStateException("Official emblem missing", unavailable);
            }
            if (original == null) throw new IllegalStateException("Official emblem cannot be decoded");
        }
        return original;
    }

    static ImageView create(Context context) {
        var image = new ImageView(context);
        image.setImageBitmap(bitmap(context));
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription("正式採用の黄金エンブレム");
        return image;
    }
}
