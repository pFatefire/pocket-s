package com.fatefire.pockets;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import java.io.IOException;

/**
 * A single-use Android Service that turns its own app process into a worker.
 *
 * <p>The command does not run in a child process. Android starts this Service
 * in a private process ({@code :wnworkerN}); {@link #onBind} returns a Binder
 * and, after the client has received it and sent the one-way start command,
 * this process calls {@code execve()} on itself. The binder driver descriptor
 * is kept open across exec, so Android still owns a live app process with a
 * bound Service instead of a phantom child process. The target inherits this
 * Service's UID, SELinux domain, cgroups and app process identity.</p>
 *
 * <p>One Service instance is one process and runs at most one target. Slots
 * are selected by {@link WorkerProcess}; {@link WorkerService2} is the second
 * manifest component, mapped to {@code :wnworker1}. Both services are private
 * ({@code exported=false}) and bind-only.</p>
 *
 * <p>The returned Binder is intentionally minimal: GET_PID is a synchronous
 * handshake, START is one-way. Once exec happens there is no Java runtime left
 * to answer Binder transactions; the client detects termination through binder
 * death. Do not call the Binder after START.</p>
 */
public class WorkerService extends Service {
    private static final String TAG = AppConfig.TAG;

    static {
        System.loadLibrary("wnworker");
    }

    private final Object stateLock = new Object();
    private WorkerRequest request;
    private Binder binder;
    private boolean startRequested;

    /**
     * Replaces the current process image with the requested command.
     * Only returns by throwing IOException (or another Throwable on a native
     * problem); on success it never returns.
     */
    private static native void nativeExec(byte[] argv, byte[] envp, byte[] cwd, byte[] logPath)
            throws IOException;

    @Override
    public IBinder onBind(Intent intent) {
        WorkerRequest parsed;
        try {
            parsed = WorkerRequest.fromIntent(intent);
            parsed.checkRunnable();
        } catch (IllegalArgumentException | IOException error) {
            Log.e(TAG, "wnworker " + getClass().getSimpleName() + " rejected launch request", error);
            return null;
        }

        synchronized (stateLock) {
            if (request != null) {
                if (startRequested) {
                    Log.w(TAG, "wnworker " + getClass().getSimpleName()
                            + " already started; refusing a second binding");
                    return null;
                }
                // The previous client unbound before ever sending START. Re-arm
                // the same Service instance for the next client.
                Log.i(TAG, "wnworker " + getClass().getSimpleName() + " re-arming unused service");
            }
            request = parsed;
            binder = new WorkerBinder();
        }
        Log.i(TAG, "wnworker ready " + getClass().getSimpleName()
                + " pid=" + Process.myPid() + " exec=" + parsed.argv[0]);
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.i(TAG, "wnworker unbound " + getClass().getSimpleName() + " pid=" + Process.myPid());
        return false;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "wnworker service destroyed " + getClass().getSimpleName()
                + " pid=" + Process.myPid());
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // The worker protocol is bind-only. Do not become a sticky started service
        // if anything sent startService() by mistake or the system tried to restart us.
        Log.w(TAG, "wnworker " + getClass().getSimpleName() + " ignores startService");
        stopSelf(startId);
        return START_NOT_STICKY;
    }

    private void beginExec() {
        final WorkerRequest launch;
        synchronized (stateLock) {
            if (startRequested || request == null) {
                return;
            }
            startRequested = true;
            launch = request;
        }
        Thread thread = new Thread(() -> runExec(launch), "wnworker-exec");
        thread.start();
    }

    private void runExec(WorkerRequest launch) {
        int pid = Process.myPid();
        try {
            Log.i(TAG, "wnworker exec pid=" + pid + " argv0=" + launch.argv[0]
                    + " args=" + launch.argv.length + " cwd=" + launch.cwd
                    + " log=" + launch.logPath);
            nativeExec(launch.argvBytes(), launch.envpBytes(), launch.cwdBytes(), launch.logPathBytes());
            throw new IOException("wnworker native exec returned without replacing the process");
        } catch (Throwable error) {
            Log.e(TAG, "wnworker exec failed pid=" + pid + " argv0=" + launch.argv[0], error);
            // A failed exec must not leave this Service alive with a client that
            // believes it is running a target. Killing ourselves produces binder
            // death so WorkerProcess.waitFor() completes. The native layer wrote
            // the detailed errno to the target log and logcat when it could.
            Process.killProcess(pid);
        }
    }

    /**
     * Direct Binder protocol for this single-use service. The Binder instance is
     * held in {@link #binder} for the lifetime of the Java process so that the
     * kernel node stays alive while the client holds it.
     */
    private final class WorkerBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code != WorkerRequest.TRANSACTION_GET_PID && code != WorkerRequest.TRANSACTION_START) {
                return super.onTransact(code, data, reply, flags);
            }
            if (Binder.getCallingUid() != Process.myUid()) {
                Log.w(TAG, "wnworker rejected binder call from uid " + Binder.getCallingUid());
                return false;
            }
            data.enforceInterface(WorkerRequest.BINDER_DESCRIPTOR);
            int version = data.readInt();
            if (version != WorkerRequest.PROTOCOL_VERSION) {
                Log.w(TAG, "wnworker protocol mismatch: " + version);
                if (reply != null) {
                    reply.writeInt(version);
                    reply.writeInt(-1);
                }
                return true;
            }
            if (code == WorkerRequest.TRANSACTION_GET_PID) {
                if (reply != null) {
                    reply.writeInt(WorkerRequest.PROTOCOL_VERSION);
                    reply.writeInt(Process.myPid());
                }
                return true;
            }
            beginExec();
            return true;
        }
    }
}
