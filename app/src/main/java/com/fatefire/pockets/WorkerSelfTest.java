package com.fatefire.pockets;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;

/**
 * Small opt-in harness for checking the worker mechanism with a harmless
 * target ({@code /system/bin/sleep}). It is not used by the Steam session.
 *
 * <p>Normally triggered through {@link WorkerSelfTestService} from adb;
 * see {@code native/wnworker/README.md}. Keeping this separate from production
 * launch paths means the self-test cannot accidentally start during a session.</p>
 */
public final class WorkerSelfTest {
    private static final String TAG = AppConfig.TAG;

    static final String ACTION_RUN = "com.fatefire.pockets.action.WORKER_SELF_TEST_RUN";
    static final String ACTION_STOP = "com.fatefire.pockets.action.WORKER_SELF_TEST_STOP";
    static final String EXTRA_SECONDS = "seconds";
    static final String EXTRA_SLOT = "slot";
    static final String LOG_NAME = "worker-selftest.log";

    private static final int DEFAULT_SECONDS = 120;
    private static final int MAX_SECONDS = 3600;

    private WorkerSelfTest() {}

    static int secondsFromExtra(int seconds) {
        if (seconds <= 0) {
            return DEFAULT_SECONDS;
        }
        return Math.min(seconds, MAX_SECONDS);
    }

    /**
     * Start {@code /system/bin/sleep <seconds>} as an app worker. The caller owns
     * the returned handle and any listener callbacks.
     */
    public static WorkerProcess startSleep(Context context, int seconds, int slot,
                                           WorkerProcess.Listener listener) throws IOException {
        int clamped = secondsFromExtra(seconds);
        File logs = new File(context.getFilesDir(), "logs");
        if (!logs.isDirectory() && !logs.mkdirs()) {
            throw new IOException("Cannot create worker log directory " + logs);
        }
        File log = new File(logs, LOG_NAME);
        // Self-test markers are also visible in logcat; the target log contains
        // the native start banner and anything the target writes.
        Log.i(TAG, "wnworker self-test: starting sleep " + clamped + " in slot "
                + (slot == WorkerProcess.ANY_SLOT ? "auto" : Integer.toString(slot))
                + " log=" + log);
        return new WorkerProcess.Builder("/system/bin/sleep", Integer.toString(clamped))
                .workingDirectory(new File("/"))
                .logFile(log)
                .slot(slot)
                .listener(listener)
                .start(context);
    }
}
