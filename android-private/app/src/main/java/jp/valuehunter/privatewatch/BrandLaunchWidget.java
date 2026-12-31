package jp.valuehunter.privatewatch;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.widget.RemoteViews;

/** Launcher 2x1 home-screen widget. Tap to start app; no periodic processing. */
public final class BrandLaunchWidget extends AppWidgetProvider {
    @Override public void onUpdate(Context context,AppWidgetManager manager,int[] ids) {
        for(int id:ids) update(context,manager,id);
    }
    @Override public void onAppWidgetOptionsChanged(Context context,AppWidgetManager manager,int id,
                                                       android.os.Bundle options) {
        update(context,manager,id);
    }
    private static void update(Context context,AppWidgetManager manager,int id) {
        RemoteViews remote=new RemoteViews(context.getPackageName(),R.layout.brand_widget);
        remote.setImageViewBitmap(R.id.brand_widget_image,draw(context));
        Intent open=context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (open == null) return;
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int flags=PendingIntent.FLAG_UPDATE_CURRENT;
        if(Build.VERSION.SDK_INT>=23)flags|=PendingIntent.FLAG_IMMUTABLE;
        remote.setOnClickPendingIntent(R.id.brand_widget_image,
                PendingIntent.getActivity(context,id,open,flags));
        manager.updateAppWidget(id,remote);
    }
    private static Bitmap draw(Context context) {
        try (var source = context.getAssets().open("brand_widget_approved_01.webp")) {
            return BitmapFactory.decodeStream(source);
        } catch (java.io.IOException unavailable) {
            return BrandEmblem.bitmap(context);
        }
    }
}
