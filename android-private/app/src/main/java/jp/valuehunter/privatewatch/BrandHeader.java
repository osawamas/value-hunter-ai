package jp.valuehunter.privatewatch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Complete offline brand header: never silently render an empty image placeholder. */
final class BrandHeader {
    private BrandHeader() {}

    static View create(Activity activity) {
        FrameLayout root = new FrameLayout(activity);
        var panel = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff101e31, 0xff060e1a});
        panel.setStroke(dp(activity, 1), 0xff5e4b2b);
        root.setBackground(panel);
        var configuration = activity.getResources().getConfiguration();
        boolean compact = configuration.screenHeightDp < 400;
        int headerHeight = compact ? 80 : 132;
        int emblemSize = compact ? 54 : 86;
        root.setMinimumHeight(dp(activity, headerHeight));

        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(activity, 18), dp(activity, compact ? 5 : 14),
                dp(activity, 14), dp(activity, compact ? 5 : 18));
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(-1, dp(activity, headerHeight));
        root.addView(row, rp);

        View emblem = BrandEmblem.create(activity);
        row.addView(emblem, new LinearLayout.LayoutParams(dp(activity, emblemSize), dp(activity, emblemSize)));
        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, -2, 1f);
        tp.leftMargin = dp(activity, 13);
        row.addView(titles, tp);

        TextView name = text(activity, "他力本願寺", compact ? 21 : 24, 0xfff8e1a0, true);
        titles.addView(name);
        TextView brand = text(activity, "VALUE HUNTER AI", 14, 0xffefc760, true);
        brand.setLetterSpacing(.065f);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
        bp.topMargin = dp(activity, 5);
        titles.addView(brand, bp);

        titles.addView(text(activity, "株式市場監視・割安判定システム", 11, 0xffaabed0, false));
        TextView menu = text(activity, "⋮", 27, 0xffffdfc4, true);
        menu.setGravity(Gravity.CENTER);
        menu.setContentDescription("他力本願寺のメニュー");
        menu.setClickable(true);
        menu.setFocusable(true);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0x553e5366);
        background.setCornerRadius(dp(activity, 16));
        menu.setBackground(background);
        row.addView(menu, new LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 48)));
        menu.setOnClickListener(v -> showBrandMenu(activity));
        return root;
    }

    private static TextView text(Activity a, String value, int sp, int color, boolean bold) {
        TextView result = new TextView(a);
        result.setText(value);
        result.setTextSize(sp);
        result.setTextColor(color);
        result.setMaxLines(2);
        result.setIncludeFontPadding(false);
        if (bold) result.setTypeface(Typeface.create("serif", Typeface.BOLD));
        return result;
    }

    private static void showBrandMenu(Activity activity) {
        new AlertDialog.Builder(activity).setTitle("他力本願寺")
                .setItems(new String[]{"ホーム", "デバッグ診断", "初期設定・確認", "相場監視 司令室"}, (dialog, which) -> {
                    if (which == 0 && !(activity instanceof MainActivity)) {
                        Intent intent = new Intent(activity, MainActivity.class);
                        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                        activity.startActivity(intent);
                        activity.finish();
                    } else if (which == 1 && !(activity instanceof DebugDiagnosticsActivity)) {
                        activity.startActivity(new Intent(activity, DebugDiagnosticsActivity.class));
                    } else if (which >= 2) {
                        if (activity instanceof MainActivity main) {
                            if (which == 2) main.showSetupWizard();
                            else main.showSignage();
                        } else {
                            var intent = new Intent(activity, MainActivity.class)
                                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    .putExtra("focus", which == 2 ? "wizard" : "signage");
                            activity.startActivity(intent);
                        }
                    }
                }).show();
    }

    private static int dp(Activity a, int n) {
        return Math.round(n * a.getResources().getDisplayMetrics().density);
    }
}
