package com.fatefire.pockets;

import android.app.Activity;
import android.animation.ValueAnimator;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The small loading text from 0.0.49, extended with a log that fills the
 * screen. It is shown in a non-touchable window above the output SurfaceView
 * so it stays readable over Steam's update/check window, and is dismissed as
 * soon as Steam reports that the Big Picture main window has been painted.
 */
final class StatusOverlay {
    private static final String TAG = AppConfig.TAG;
    private static final long POLL_MS = 200L;
    private static final int LOG_LINES = 26;
    private static final int MAX_LOG_CHARS = 150;
    private static final int MAX_TEXT_CHARS = 120;
    private static final String STEAM_MAIN_WINDOW_MARKER = "STARTUP gamepad main window painted";

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout layout;
    private final TextView logView;
    private final TextView bottomView;
    private final SpinningGear loadingGear;
    private final ValueAnimator gearSpin;
    private final PopupWindow popup;
    private final String versionLine;
    private final long[] consoleLogOffset = {-1L};

    private String status = "";
    private String progress = "";
    private String progressPhase = "";
    private long progressDone = -1L;
    private long progressTime = 0L;
    private double progressSpeed = 0.0;
    private long sessionLogStart = 0L;
    private boolean started;
    private boolean destroyed;
    private boolean uiHidden;
    private long steamLaunchAt = 0L;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !started || uiHidden) {
                return;
            }
            checkSteamUi();
            if (uiHidden) {
                return;
            }
            render();
            main.postDelayed(this, POLL_MS);
        }
    };

    private StatusOverlay(Activity activity) {
        this.activity = activity;
        versionLine = "v" + resolveVersion();
        File sessionLog = Rootfs.logFile(activity);
        sessionLogStart = sessionLog.isFile() ? sessionLog.length() : 0L;

        layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(Color.TRANSPARENT);

        logView = new TextView(activity);
        logView.setTextColor(Color.WHITE);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setGravity(Gravity.BOTTOM);
        logView.setClickable(false);
        logView.setFocusable(false);
        logView.setFocusableInTouchMode(false);

        bottomView = new TextView(activity);
        bottomView.setTextColor(Color.WHITE);
        bottomView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        bottomView.setTypeface(Typeface.MONOSPACE);
        bottomView.setGravity(Gravity.TOP);
        bottomView.setMaxLines(10);
        bottomView.setClickable(false);
        bottomView.setFocusable(false);
        bottomView.setFocusableInTouchMode(false);

        layout.addView(logView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        layout.addView(bottomView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        loadingGear = new SpinningGear(activity);
        gearSpin = ValueAnimator.ofFloat(0f, 360f);
        gearSpin.addUpdateListener(animation ->
                loadingGear.setAngle((float) animation.getAnimatedValue()));
        gearSpin.setDuration(12000L);
        gearSpin.setInterpolator(new LinearInterpolator());
        gearSpin.setRepeatCount(ValueAnimator.INFINITE);

        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(0xB0000000);
        root.setPadding(dp(8), dp(5), dp(8), dp(5));
        root.addView(loadingGear, new FrameLayout.LayoutParams(dp(220), dp(220), Gravity.CENTER));
        root.addView(layout, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        popup = new PopupWindow(root, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT, false);
        popup.setFocusable(false);
        popup.setTouchable(false);
        popup.setOutsideTouchable(false);
        popup.setBackgroundDrawable(null);
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private String resolveVersion() {
        try {
            PackageInfo info = activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0);
            String name = info.versionName != null ? info.versionName : AppConfig.VERSION;
            return name + " (" + info.versionCode + ")";
        } catch (Throwable error) {
            return AppConfig.VERSION;
        }
    }

    static StatusOverlay create(Activity activity) {
        return new StatusOverlay(activity);
    }

    void start() {
        if (started || destroyed) {
            return;
        }
        started = true;
        main.postDelayed(this::showPopup, 150L);
    }

    private void showPopup() {
        if (destroyed || activity.isFinishing()
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed())) {
            return;
        }
        if (popup.isShowing()) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        if (decor.getWindowToken() == null) {
            main.postDelayed(this::showPopup, 150L);
            return;
        }
        render();
        try {
            popup.showAtLocation(decor, Gravity.BOTTOM, 0, 0);
            loadingGear.setAngle(0f);
            gearSpin.start();
            startPolling();
        } catch (Throwable error) {
            Log.w(TAG, "cannot show loading text", error);
            main.postDelayed(this::showPopup, 300L);
        }
    }

    private void startPolling() {
        main.removeCallbacks(poller);
        if (!destroyed && started && !uiHidden) {
            main.postDelayed(poller, POLL_MS);
        }
    }

    private void hidePopup() {
        uiHidden = true;
        main.removeCallbacks(poller);
        gearSpin.cancel();
        loadingGear.setAngle(0f);
        if (popup.isShowing()) {
            try {
                popup.dismiss();
            } catch (Throwable error) {
                Log.w(TAG, "cannot hide loading text", error);
            }
        }
        Log.i(TAG, "Big Picture main window painted; loading text hidden");
    }

    void setStatus(String message) {
        String value = message == null ? "" : message;
        main.post(() -> {
            status = value;
            if (popup.isShowing()) {
                render();
            }
        });
    }

    void setProgress(String phase, String item, long done, long total) {
        String safePhase = phase == null ? "" : phase;
        String safeItem = item == null ? "" : item;
        main.post(() -> {
            updateProgress(safePhase, safeItem, done, total);
            if (popup.isShowing()) {
                render();
            }
        });
    }

    private void updateProgress(String phase, String item, long done, long total) {
        long now = SystemClock.elapsedRealtime();
        if (!phase.equals(progressPhase) || done < progressDone || now - progressTime > 5_000L) {
            progressPhase = phase;
            progressDone = done;
            progressTime = now;
            progressSpeed = 0.0;
        } else {
            long elapsed = now - progressTime;
            long delta = done - progressDone;
            if (elapsed >= 100L && delta >= 0) {
                double instant = delta * 1000.0 / elapsed;
                progressSpeed = progressSpeed <= 0.0
                        ? instant : progressSpeed * 0.7 + instant * 0.3;
                progressTime = now;
                progressDone = done;
            }
        }
        StringBuilder line = new StringBuilder();
        line.append("▶ ").append(shortenEnd(phase, MAX_TEXT_CHARS));
        if (!item.isEmpty()) {
            line.append(": ").append(shortenStart(item, MAX_TEXT_CHARS));
        }
        if (total > 0) {
            int percent = (int) Math.max(0, Math.min(100, done * 100 / total));
            line.append('\n').append(String.format(Locale.ROOT, "  %d%% · %s / %s",
                    percent, size(done), size(total)));
            if (progressSpeed > 0.0) {
                line.append(" · ").append(speed(progressSpeed));
                if (done < total) {
                    line.append(" · ~").append(duration((long) ((total - done) / progressSpeed)));
                }
            }
            if (done >= total) {
                line.append(" · done");
            }
        } else if (done > 0) {
            line.append(" · ").append(size(done));
        }
        progress = line.toString();
    }

    void onSteamLaunch() {
        main.post(() -> {
            steamLaunchAt = SystemClock.elapsedRealtime();
            File console = consoleLog();
            consoleLogOffset[0] = console.isFile() ? console.length() : 0L;
            uiHidden = false;
            showPopup();
            startPolling();
            Log.i(TAG, "waiting for Big Picture main window, console offset "
                    + consoleLogOffset[0]);
        });
    }

    private void checkSteamUi() {
        if (steamLaunchAt == 0L || uiHidden) {
            return;
        }
        if (containsAppended(consoleLog(), consoleLogOffset, STEAM_MAIN_WINDOW_MARKER)) {
            hidePopup();
        }
    }

    private boolean containsAppended(File file, long[] offsetRef, String needle) {
        if (file == null || !file.isFile()) {
            return false;
        }
        long length = file.length();
        long offset = offsetRef[0];
        if (offset < 0L || length < offset) {
            offset = 0L;
        }
        if (length <= offset) {
            return false;
        }
        long start = Math.max(0L, offset - 256L);
        long maxRead = 64L * 1024L;
        if (length - start > maxRead) {
            start = length - maxRead;
        }
        try (RandomAccessFile stream = new RandomAccessFile(file, "r")) {
            stream.seek(start);
            byte[] bytes = new byte[(int) (length - start)];
            stream.readFully(bytes);
            offsetRef[0] = length;
            return new String(bytes, StandardCharsets.UTF_8).contains(needle);
        } catch (Throwable error) {
            Log.w(TAG, "cannot read " + file.getName(), error);
        }
        return false;
    }

    private File consoleLog() {
        return new File(Rootfs.root(activity),
                "root/.local/share/Steam/logs/console_log.txt");
    }

    private String readLogTail() {
        File log = Rootfs.logFile(activity);
        if (!log.isFile()) {
            return "(linux-session.log not created yet)";
        }
        try (RandomAccessFile file = new RandomAccessFile(log, "r")) {
            long length = file.length();
            if (length < sessionLogStart) {
                sessionLogStart = 0L;
            }
            if (length <= sessionLogStart) {
                return "(no new log entries yet)";
            }
            long start = Math.max(sessionLogStart, length - 16384L);
            file.seek(start);
            byte[] bytes = new byte[(int) (length - start)];
            file.readFully(bytes);
            String content = new String(bytes, StandardCharsets.UTF_8);
            String[] raw = content.split("\\r?\\n");
            List<String> lines = new ArrayList<>();
            for (String line : raw) {
                line = line.replace('\u0000', ' ').trim();
                if (!line.isEmpty()) {
                    lines.add(line);
                }
            }
            if (lines.isEmpty()) {
                return "(log is empty)";
            }
            StringBuilder tail = new StringBuilder();
            int first = Math.max(0, lines.size() - LOG_LINES);
            for (int index = first; index < lines.size(); index++) {
                if (tail.length() > 0) {
                    tail.append('\n');
                }
                tail.append(shortenEnd(lines.get(index), MAX_LOG_CHARS));
            }
            return tail.toString();
        } catch (Throwable error) {
            return "log unavailable: " + error.getClass().getSimpleName();
        }
    }

    private void render() {
        logView.setText(readLogTail());
        StringBuilder bottom = new StringBuilder();
        if (!progress.isEmpty()) {
            bottom.append(progress).append('\n');
        }
        bottom.append(versionLine);
        if (!status.isEmpty()) {
            int count = 0;
            for (String line : status.split("\\n")) {
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                bottom.append('\n').append(shortenEnd(line, MAX_TEXT_CHARS));
                if (++count >= 3) {
                    break;
                }
            }
        }
        bottomView.setText(bottom.toString());
    }

    private static String size(long bytes) {
        if (bytes >= 1073741824L) {
            return String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0);
        }
        if (bytes >= 1048576L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
    }

    private static String speed(double bytesPerSecond) {
        if (bytesPerSecond >= 1048576.0) {
            return String.format(Locale.ROOT, "%.1f MB/s", bytesPerSecond / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.0f KB/s", bytesPerSecond / 1024.0);
    }

    private static String duration(long seconds) {
        if (seconds >= 3600L) {
            return String.format(Locale.ROOT, "%d:%02d:%02d",
                    seconds / 3600L, (seconds % 3600L) / 60L, seconds % 60L);
        }
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60L, seconds % 60L);
    }

    private static String shortenEnd(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max - 1) + "…";
    }

    private static String shortenStart(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : "…" + value.substring(value.length() - max + 1);
    }

    void destroy() {
        destroyed = true;
        main.removeCallbacks(poller);
        gearSpin.cancel();
        if (popup.isShowing()) {
            try {
                popup.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }
}
