package jp.valuehunter.privatewatch;

import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class Wp100VideoProbe {
    private Wp100VideoProbe() {}

    static void run(Instrumentation test) throws IOException {
        var automation = test.getUiAutomation();
        try {
            play(test, UiAutomation.ROTATION_FREEZE_0, UiAutomation.ROTATION_FREEZE_90);
            play(test, UiAutomation.ROTATION_FREEZE_90, UiAutomation.ROTATION_FREEZE_0);
        } finally {
            automation.setRotation(UiAutomation.ROTATION_UNFREEZE);
        }
    }

    private static void play(Instrumentation test, int initialRotation, int duringPlayback) throws IOException {
        var automation = test.getUiAutomation();
        automation.setRotation(initialRotation);
        var before = logs(automation);
        var monitor = test.addMonitor(MainActivity.class.getName(), null, false);
        try {
            var opening = test.startActivitySync(new Intent(test.getTargetContext(), Wp100VideoSplashActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            requirePortrait(opening);
            long deadline = SystemClock.uptimeMillis() + 4000;
            while (count(logs(automation), "VH_WP100_VIDEO_FIRST_FRAME")
                    == count(before, "VH_WP100_VIDEO_FIRST_FRAME") && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(75);
            }
            test.runOnMainSync(() -> {
                var content = (android.widget.FrameLayout) opening.findViewById(android.R.id.content);
                var frame = (android.widget.FrameLayout) content.getChildAt(0);
                var surface = frame.getChildAt(0);
                double baseline = Math.min(frame.getWidth() / 1080.0, frame.getHeight() / 2460.0);
                double scale = surface.getWidth() / 1080.0;
                if (scale <= baseline || Math.abs(surface.getHeight() / 2460.0 - scale) > .002
                        || surface.getWidth() * .90 > frame.getWidth() + 2)
                    throw new AssertionError("Unexpected surface geometry: " + surface.getWidth()
                            + "x" + surface.getHeight() + " in " + frame.getWidth() + "x" + frame.getHeight());
            });
            automation.setRotation(duringPlayback);
            test.waitForIdleSync();
            requirePortrait(opening);
            var home = test.waitForMonitorWithTimeout(monitor, 9500);
            if (home == null) throw new AssertionError("MP4 did not reach the home activity");
            var after = logs(automation);
            if (count(after, "VH_WP100_VIDEO_FIRST_FRAME") != count(before, "VH_WP100_VIDEO_FIRST_FRAME") + 1
                    || count(after, "VH_WP100_VIDEO_COMPLETE") != count(before, "VH_WP100_VIDEO_COMPLETE") + 1
                    || count(after, "VH_WP100_VIDEO_FAILED") != count(before, "VH_WP100_VIDEO_FAILED"))
                throw new AssertionError("Expected one real decode and completion with no restart or fallback");
            test.runOnMainSync(home::finish);
        } finally {
            test.removeMonitor(monitor);
        }
    }

    private static void requirePortrait(android.app.Activity activity) {
        if (activity.isDestroyed() || activity.getResources().getConfiguration().orientation
                != Configuration.ORIENTATION_PORTRAIT)
            throw new AssertionError("WP100 video did not remain in its original portrait activity");
    }

    private static String logs(UiAutomation automation) throws IOException {
        try (var in = new ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(
                "logcat -d --pid=" + android.os.Process.myPid() + " -s VhCinematic:I"))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static long count(String log, String marker) {
        return log.lines().filter(line -> line.contains(marker)).count();
    }
}
