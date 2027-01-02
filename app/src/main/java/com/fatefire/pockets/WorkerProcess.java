package com.fatefire.pockets;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Client-side handle for one app-owned worker process.
 *
 * <p>A worker is not forked by this process. It is a private Android Service in
 * its own process ({@code :wnworker0} or {@code :wnworker1}). Android creates the
 * process, we obtain its PID from the Service Binder, and the Service then
 * replaces itself with the target via {@code execve()} while keeping the binder
 * driver descriptor open. As a result the target runs as an app process
 * belonging to our package, not as a phantom child of this process.</p>
 *
 * <h3>Usage</h3>
 * <pre>
 * WorkerProcess worker = new WorkerProcess.Builder(command)
 *         .workingDirectory(cwd)
 *         .logFile(log)
 *         .environment("KEY", "value")
 *         .start(context);
 * int pid = worker.awaitPid(10, TimeUnit.SECONDS);
 * ...
 * worker.terminate();          // optional SIGTERM
 * worker.waitFor(3, TimeUnit.SECONDS);
 * worker.kill();               // SIGKILL if still alive
 * worker.waitFor(3, TimeUnit.SECONDS);
 * </pre>
 *
 * <p>{@link #awaitPid} and blocking {@link #waitFor} must not run on the main
 * thread while callbacks are still pending. Use a {@link Listener} or call them
 * from a worker thread. Binding callbacks are delivered on the main thread.</p>
 *
 * <h3>Exit semantics</h3>
 * <p>The target replaces the worker process, so no parent remains to collect an
 * exit status: there is deliberately no exit code. A started worker is
 * considered finished when its binder dies ({@link ServiceConnection#onServiceDisconnected}
 * or {@link ServiceConnection#onBindingDied}). A failed native {@code exec}
 * also ends in binder death; the reason is in logcat and in the worker log, not
 * in this API. A target that closes its inherited binder fd can make the
 * binding die while the target keeps running; that is a known limitation of
 * this first-stage mechanism.</p>
 *
 * <p>Keep this object alive (and do not unbind externally) for as long as the
 * worker should stay an app-owned process. {@link #close()} kills a running
 * target, unbinds and releases its slot.</p>
 */
public final class WorkerProcess implements AutoCloseable {
    public static final int ANY_SLOT = -1;

    private static final String TAG = AppConfig.TAG;
    private static final Object SLOT_LOCK = new Object();
    private static final Class<?>[] SERVICE_CLASSES = {
            WorkerService.class, WorkerService2.class,
    };
    private static final boolean[] SLOT_IN_USE = new boolean[SERVICE_CLASSES.length];

    /** Optional asynchronous notifications. All methods are invoked on the main thread. */
    public interface Listener {
        void onStarted(WorkerProcess process, int pid);

        void onExited(WorkerProcess process);

        void onFailed(WorkerProcess process, IOException error);
    }

    private enum State {
        NEW, BINDING, CONNECTED, RUNNING, EXITED, FAILED, CLOSED
    }

    private final Context context;
    private final WorkerRequest request;
    private final int requestedSlot;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final CountDownLatch startedLatch = new CountDownLatch(1);
    private final CountDownLatch terminalLatch = new CountDownLatch(1);

    private volatile int slot = ANY_SLOT;
    private State state = State.NEW;
    private boolean bindRequested;
    private boolean bindingReleased;
    private IBinder binder;
    private int pid = -1;
    private String failure;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            handleConnected(service);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            handleDisconnected();
        }

        @Override
        public void onBindingDied(ComponentName name) {
            handleBindingDied();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            failStart("worker service returned a null Binder (launch request rejected; see logcat)", null);
        }
    };

    private WorkerProcess(Context context, WorkerRequest request, int requestedSlot, Listener listener) {
        Context application = context.getApplicationContext();
        this.context = application != null ? application : context;
        this.request = request;
        this.requestedSlot = requestedSlot;
        this.listener = listener;
    }

    /** Fluent builder for one worker launch. The environment starts as a snapshot of the caller's. */
    public static final class Builder {
        private final List<String> command = new ArrayList<>();
        private final Map<String, String> environment = new LinkedHashMap<>();
        private File workingDirectory;
        private File logFile;
        private int requestedSlot = ANY_SLOT;
        private Listener listener;

        public Builder(String... command) {
            if (command == null) {
                throw new IllegalArgumentException("command == null");
            }
            Collections.addAll(this.command, command);
            this.environment.putAll(System.getenv());
        }

        public Builder(List<String> command) {
            if (command == null) {
                throw new IllegalArgumentException("command == null");
            }
            this.command.addAll(command);
            this.environment.putAll(System.getenv());
        }

        /**
         * Set or replace one environment variable. The target receives the full
         * environment snapshot: the caller's environment at builder creation time
         * plus these changes. Use {@link #clearEnvironment()} for an empty base.
         */
        public Builder environment(String name, String value) {
            if (name == null || value == null) {
                throw new IllegalArgumentException("environment name and value must not be null");
            }
            if (name.isEmpty() || name.indexOf('=') >= 0) {
                throw new IllegalArgumentException("invalid environment name: " + name);
            }
            this.environment.put(name, value);
            return this;
        }

        /** Apply a map of overrides on top of the current environment snapshot. */
        public Builder environment(Map<String, String> values) {
            if (values == null) {
                throw new IllegalArgumentException("environment map == null");
            }
            for (Map.Entry<String, String> entry : values.entrySet()) {
                environment(entry.getKey(), entry.getValue());
            }
            return this;
        }

        public Builder clearEnvironment() {
            this.environment.clear();
            return this;
        }

        public Builder workingDirectory(File directory) {
            this.workingDirectory = directory;
            return this;
        }

        public Builder logFile(File logFile) {
            this.logFile = logFile;
            return this;
        }

        /** 0 or 1; the default automatically picks a free slot. */
        public Builder slot(int slot) {
            if (slot != ANY_SLOT && (slot < 0 || slot >= SERVICE_CLASSES.length)) {
                throw new IllegalArgumentException("worker slot out of range: " + slot);
            }
            this.requestedSlot = slot;
            return this;
        }

        public Builder listener(Listener listener) {
            this.listener = listener;
            return this;
        }

        /**
         * Validate, reserve a worker slot, bind the Service, and return a handle.
         * The actual target process starts asynchronously; use {@link #awaitPid}
         * or a {@link Listener} to wait for it.
         */
        public WorkerProcess start(Context context) throws IOException {
            if (context == null) {
                throw new IllegalArgumentException("context == null");
            }
            if (workingDirectory == null) {
                throw new IllegalArgumentException("workingDirectory is required");
            }
            if (logFile == null) {
                throw new IllegalArgumentException("logFile is required");
            }
            List<String> sortedEnvironment = new ArrayList<>(environment.size());
            for (Map.Entry<String, String> entry : environment.entrySet()) {
                sortedEnvironment.add(entry.getKey() + "=" + entry.getValue());
            }
            Collections.sort(sortedEnvironment);
            WorkerRequest request = new WorkerRequest(
                    command.toArray(new String[0]),
                    sortedEnvironment.toArray(new String[0]),
                    workingDirectory.getPath(),
                    logFile.getPath());
            request.checkRunnable();

            WorkerProcess process = new WorkerProcess(context, request, requestedSlot, listener);
            process.startInternal();
            return process;
        }
    }

    private void startInternal() throws IOException {
        int selected;
        synchronized (SLOT_LOCK) {
            if (requestedSlot == ANY_SLOT) {
                selected = -1;
                for (int i = 0; i < SLOT_IN_USE.length; i++) {
                    if (!SLOT_IN_USE[i]) {
                        selected = i;
                        break;
                    }
                }
                if (selected < 0) {
                    throw new IllegalStateException("all worker slots are busy");
                }
            } else {
                if (SLOT_IN_USE[requestedSlot]) {
                    throw new IllegalStateException("worker slot " + requestedSlot + " is busy");
                }
                selected = requestedSlot;
            }
            SLOT_IN_USE[selected] = true;
        }
        slot = selected;

        Class<?> serviceClass = SERVICE_CLASSES[selected];
        Intent intent = new Intent(context, serviceClass);
        request.writeTo(intent);

        synchronized (lock) {
            state = State.BINDING;
            bindRequested = true;
        }
        boolean bound;
        try {
            bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        } catch (RuntimeException error) {
            synchronized (lock) {
                bindRequested = false;
                state = State.FAILED;
                failure = "cannot bind worker service " + serviceClass.getName() + ": " + error;
                startedLatch.countDown();
                terminalLatch.countDown();
            }
            releaseSlot();
            throw new IOException("cannot bind worker service " + serviceClass.getName(), error);
        }
        if (!bound) {
            synchronized (lock) {
                bindRequested = false;
                state = State.FAILED;
                failure = "bindService refused worker service " + serviceClass.getName();
                startedLatch.countDown();
                terminalLatch.countDown();
            }
            releaseSlot();
            throw new IOException("bindService refused worker service " + serviceClass.getName());
        }
        Log.i(TAG, "worker slot " + selected + " binding " + serviceClass.getSimpleName()
                + " for " + request.argv[0]);
    }

    private void handleConnected(IBinder service) {
        synchronized (lock) {
            if (state != State.BINDING) {
                return;
            }
            binder = service;
            state = State.CONNECTED;
        }

        int remotePid;
        try {
            remotePid = queryPid(service);
        } catch (RemoteException | RuntimeException error) {
            failStart("cannot query worker pid", error);
            return;
        }
        if (remotePid == Process.myPid()) {
            failStart("worker service shares the client process (check the manifest process attribute)", null);
            return;
        }

        RemoteException sendError = null;
        boolean transitioned = false;
        synchronized (lock) {
            if (state != State.CONNECTED) {
                return;
            }
            pid = remotePid;
            // Send START while still holding the state lock: a concurrent close()
            // then either cancels before START or sees RUNNING and kills the PID.
            try {
                sendStart(service);
            } catch (RemoteException error) {
                sendError = error;
            }
            if (sendError == null) {
                state = State.RUNNING;
                startedLatch.countDown();
                transitioned = true;
            }
        }
        if (sendError != null) {
            failStart("cannot start worker", sendError);
            return;
        }
        if (transitioned) {
            Log.i(TAG, "worker slot " + slot + " started pid=" + remotePid
                    + " (" + request.argv[0] + ")");
            notifyStarted(remotePid);
        }
    }

    private void handleDisconnected() {
        int exitedSlot = slot;
        boolean wasRunning;
        String reason = null;
        synchronized (lock) {
            if (isTerminalLocked()) {
                return;
            }
            wasRunning = state == State.RUNNING;
            if (wasRunning) {
                state = State.EXITED;
                terminalLatch.countDown();
            } else {
                state = State.FAILED;
                reason = "worker service disconnected before start";
                failure = reason;
                startedLatch.countDown();
                terminalLatch.countDown();
            }
        }
        releaseBinding();
        releaseSlot();
        if (wasRunning) {
            Log.i(TAG, "worker slot " + exitedSlot + " exited (binder disconnected) pid=" + pid);
            notifyExited();
        } else {
            Log.e(TAG, "worker failed: " + reason);
            notifyFailed(new IOException(reason));
        }
    }

    private void handleBindingDied() {
        int exitedSlot = slot;
        boolean wasRunning;
        String reason = null;
        synchronized (lock) {
            if (isTerminalLocked()) {
                return;
            }
            wasRunning = state == State.RUNNING;
            if (wasRunning) {
                state = State.EXITED;
                terminalLatch.countDown();
            } else {
                state = State.FAILED;
                reason = "worker binding died before start";
                failure = reason;
                startedLatch.countDown();
                terminalLatch.countDown();
            }
        }
        releaseBinding();
        releaseSlot();
        if (wasRunning) {
            Log.i(TAG, "worker slot " + exitedSlot + " exited (binding died) pid=" + pid);
            notifyExited();
        } else {
            Log.e(TAG, "worker failed: " + reason);
            notifyFailed(new IOException(reason));
        }
    }

    private void failStart(String message, Throwable cause) {
        int targetPid;
        String fullMessage = cause == null
                ? message
                : message + ": " + cause.getClass().getSimpleName()
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        synchronized (lock) {
            if (isTerminalLocked()) {
                return;
            }
            state = State.FAILED;
            failure = fullMessage;
            targetPid = pid;
            startedLatch.countDown();
            terminalLatch.countDown();
        }
        if (targetPid > 0) {
            killPidQuietly(targetPid);
        }
        releaseBinding();
        releaseSlot();
        Log.e(TAG, "worker failed: " + fullMessage, cause);
        notifyFailed(new IOException(fullMessage, cause));
    }

    private boolean isTerminalLocked() {
        return state == State.EXITED || state == State.FAILED || state == State.CLOSED;
    }

    private static int queryPid(IBinder binder) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(WorkerRequest.BINDER_DESCRIPTOR);
            data.writeInt(WorkerRequest.PROTOCOL_VERSION);
            if (!binder.transact(WorkerRequest.TRANSACTION_GET_PID, data, reply, 0)) {
                throw new RemoteException("worker rejected GET_PID");
            }
            int version = reply.readInt();
            int remotePid = reply.readInt();
            if (version != WorkerRequest.PROTOCOL_VERSION) {
                throw new RemoteException("worker protocol mismatch: " + version);
            }
            if (remotePid <= 0) {
                throw new RemoteException("worker returned invalid pid " + remotePid);
            }
            return remotePid;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void sendStart(IBinder binder) throws RemoteException {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(WorkerRequest.BINDER_DESCRIPTOR);
            data.writeInt(WorkerRequest.PROTOCOL_VERSION);
            if (!binder.transact(WorkerRequest.TRANSACTION_START, data, null, IBinder.FLAG_ONEWAY)) {
                throw new RemoteException("worker rejected START");
            }
        } finally {
            data.recycle();
        }
    }

    private void releaseBinding() {
        boolean unbind;
        synchronized (lock) {
            unbind = bindRequested && !bindingReleased;
            if (unbind) {
                bindingReleased = true;
            }
        }
        if (!unbind) {
            return;
        }
        try {
            context.unbindService(connection);
        } catch (RuntimeException error) {
            Log.w(TAG, "unbind worker service failed", error);
        }
    }

    private void releaseSlot() {
        int selected = slot;
        if (selected < 0) {
            return;
        }
        synchronized (SLOT_LOCK) {
            if (slot == selected && selected < SLOT_IN_USE.length) {
                SLOT_IN_USE[selected] = false;
                slot = ANY_SLOT;
            }
        }
    }

    /**
     * Wait until the Service has returned its PID and START has been sent.
     *
     * @throws IOException      if the worker could not start
     * @throws TimeoutException if it did not start within the timeout
     * @throws IllegalStateException if called on the main thread before the
     *                               result is available (that would deadlock)
     */
    public int awaitPid(long timeout, TimeUnit unit)
            throws InterruptedException, TimeoutException, IOException {
        Objects.requireNonNull(unit, "unit");
        if (timeout < 0) {
            throw new IllegalArgumentException("timeout < 0");
        }
        if (Looper.myLooper() == Looper.getMainLooper() && startedLatch.getCount() > 0) {
            throw new IllegalStateException(
                    "awaitPid() would block the main thread; call it from another thread or use a Listener");
        }
        if (!startedLatch.await(timeout, unit)) {
            throw new TimeoutException("worker did not start within " + timeout + " " + unit);
        }
        synchronized (lock) {
            if (pid > 0) {
                return pid;
            }
            throw new IOException(failure != null ? failure : "worker did not start");
        }
    }

    /** Wait indefinitely for terminal state (started target exit, start failure, or close). */
    public void waitFor() throws InterruptedException {
        ensureNotBlockingMain("waitFor()");
        terminalLatch.await();
    }

    /**
     * Wait for terminal state. Returns false on timeout. A failed start counts as
     * terminal; use {@link #awaitPid} or {@link #failureReason()} to distinguish
     * a failure from a target that ran and exited.
     */
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(unit, "unit");
        if (timeout < 0) {
            throw new IllegalArgumentException("timeout < 0");
        }
        ensureNotBlockingMain("waitFor()");
        return terminalLatch.await(timeout, unit);
    }

    private void ensureNotBlockingMain(String method) {
        if (Looper.myLooper() == Looper.getMainLooper() && terminalLatch.getCount() > 0) {
            throw new IllegalStateException(
                    method + " would block the main thread; call it from another thread or use a Listener");
        }
    }

    /** The worker process PID, or -1 before it has started. */
    public int pid() {
        synchronized (lock) {
            return pid;
        }
    }

    /** True while the target is running and its binding has not ended. */
    public boolean isAlive() {
        synchronized (lock) {
            return state == State.RUNNING;
        }
    }

    /** Failure text if start failed, otherwise null. */
    public String failureReason() {
        synchronized (lock) {
            return failure;
        }
    }

    /**
     * Send SIGTERM to the target. This does not wait and does not unbind; the
     * target may ignore the signal. Follow with {@link #waitFor} and {@link #kill}.
     *
     * @return true if the signal was sent
     */
    public boolean terminate() {
        return sendSignal(OsConstants.SIGTERM);
    }

    /**
     * Send SIGKILL to the target. Binding cleanup and exit notification happen
     * asynchronously when binder death is delivered.
     *
     * @return true if the signal was sent
     */
    public boolean kill() {
        return sendSignal(OsConstants.SIGKILL);
    }

    private boolean sendSignal(int signal) {
        int target;
        synchronized (lock) {
            if (state != State.RUNNING || pid <= 0) {
                return false;
            }
            target = pid;
        }
        try {
            Os.kill(target, signal);
            return true;
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.ESRCH) {
                Log.w(TAG, "cannot signal worker pid " + target + " with " + signal, error);
            }
            return false;
        }
    }

    private void killPidQuietly(int target) {
        try {
            Os.kill(target, OsConstants.SIGKILL);
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.ESRCH) {
                Log.w(TAG, "cannot kill failed worker pid " + target, error);
            }
        }
    }

    /**
     * Cancel a pending start, or SIGKILL a running target, then unbind and
     * release the slot. No listener callback is delivered for an explicit close.
     * This does not block waiting for the process to disappear.
     */
    @Override
    public void close() {
        int targetPid = -1;
        synchronized (lock) {
            if (isTerminalLocked()) {
                return;
            }
            if (state == State.RUNNING) {
                targetPid = pid;
            }
            state = State.CLOSED;
            startedLatch.countDown();
            terminalLatch.countDown();
        }
        if (targetPid > 0) {
            killPidQuietly(targetPid);
        }
        releaseBinding();
        releaseSlot();
        Log.i(TAG, "worker close requested" + (targetPid > 0 ? " pid=" + targetPid : ""));
    }

    private void notifyStarted(int targetPid) {
        Listener current = listener;
        if (current == null) {
            return;
        }
        mainHandler.post(() -> {
            try {
                current.onStarted(this, targetPid);
            } catch (RuntimeException error) {
                Log.e(TAG, "worker listener onStarted failed", error);
            }
        });
    }

    private void notifyExited() {
        Listener current = listener;
        if (current == null) {
            return;
        }
        mainHandler.post(() -> {
            try {
                current.onExited(this);
            } catch (RuntimeException error) {
                Log.e(TAG, "worker listener onExited failed", error);
            }
        });
    }

    private void notifyFailed(IOException error) {
        Listener current = listener;
        if (current == null) {
            return;
        }
        mainHandler.post(() -> {
            try {
                current.onFailed(this, error);
            } catch (RuntimeException listenerError) {
                Log.e(TAG, "worker listener onFailed failed", listenerError);
            }
        });
    }
}
