package com.fatefire.pockets;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import java.io.IOException;

/**
 * Opt-in trigger for the worker self-test. This service is private to the
 * app ({@code exported=false}), inert unless explicitly started with
 * {@link WorkerSelfTest#ACTION_RUN}, and can only launch the harmless
 * {@code /system/bin/sleep} target. It lives in the main app process so that
 * the worker it controls occupies its own {@code :wnworker0/1} process.
 *
 * <p>See {@code native/wnworker/README.md} for the adb command. This component
 * is not used by the Steam session and can be removed once the mechanism has
 * been integrated and verified.</p>
 */
public final class WorkerSelfTestService extends Service {
    private static final String TAG = AppConfig.TAG;

    private WorkerProcess worker;
    private int workerSlot = WorkerProcess.ANY_SLOT;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (WorkerSelfTest.ACTION_STOP.equals(action)) {
            stopActiveWorker();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (!WorkerSelfTest.ACTION_RUN.equals(action)) {
            Log.w(TAG, "wnworker self-test ignoring unknown action: " + action);
            if (worker == null) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (worker != null && worker.isAlive()) {
            Log.w(TAG, "wnworker self-test already running pid=" + worker.pid());
            return START_NOT_STICKY;
        }
        worker = null;
        int seconds = intent.getIntExtra(WorkerSelfTest.EXTRA_SECONDS, 0);
        workerSlot = intent.getIntExtra(WorkerSelfTest.EXTRA_SLOT, 0);
        final int selectedSlot = workerSlot;
        WorkerProcess.Listener listener = new WorkerProcess.Listener() {
            @Override
            public void onStarted(WorkerProcess process, int pid) {
                Log.i(TAG, "wnworker self-test started slot=" + selectedSlot + " pid=" + pid
                        + " target=/system/bin/sleep");
            }

            @Override
            public void onExited(WorkerProcess process) {
                Log.i(TAG, "wnworker self-test exited slot=" + selectedSlot + " pid=" + process.pid());
                finish(process);
            }

            @Override
            public void onFailed(WorkerProcess process, IOException error) {
                Log.e(TAG, "wnworker self-test failed slot=" + selectedSlot, error);
                finish(process);
            }
        };
        try {
            worker = WorkerSelfTest.startSleep(this, seconds, workerSlot, listener);
            Log.i(TAG, "wnworker self-test bound slot=" + workerSlot + " log="
                    + new java.io.File(getFilesDir(), "logs/" + WorkerSelfTest.LOG_NAME));
        } catch (IOException | RuntimeException error) {
            Log.e(TAG, "wnworker self-test cannot start", error);
            worker = null;
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void finish(WorkerProcess process) {
        if (worker == process) {
            worker = null;
            stopSelf();
        }
    }

    private void stopActiveWorker() {
        WorkerProcess current = worker;
        worker = null;
        if (current != null) {
            current.close();
        }
    }

    @Override
    public void onDestroy() {
        stopActiveWorker();
        super.onDestroy();
    }
}
