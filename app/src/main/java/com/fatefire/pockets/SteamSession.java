package com.fatefire.pockets;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;

import com.winlator.cmod.runtime.display.wayland.WaylandCompositor;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class SteamSession {
    private final Activity activity;
    private final StatusOverlay overlay;
    private final GamepadInput gamepad;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CountDownLatch displayLatch = new CountDownLatch(1);
    private final long launchAppId;

    private volatile boolean started;
    private volatile boolean stopping;
    private volatile boolean displayStarted;
    private volatile boolean displayEnded;
    private volatile WorkerProcess process;
    private volatile PulseAudioHost audio;
    private volatile Surface surface;
    private volatile Throwable displayError;
    private volatile int displayWidth = AppConfig.DISPLAY_WIDTH;
    private volatile int displayHeight = AppConfig.DISPLAY_HEIGHT;
    private volatile int surfaceWidth = AppConfig.DISPLAY_WIDTH;
    private volatile int surfaceHeight = AppConfig.DISPLAY_HEIGHT;
    private Thread worker;
    private boolean vsyncRunning;
    private long lastLogTrimNanos;

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!vsyncRunning) {
                return;
            }
            try {
                WaylandCompositor.nativeVsync(frameTimeNanos);
            } catch (Throwable error) {
                Log.w(AppConfig.TAG, "vsync failed", error);
                return;
            }
            long now = System.nanoTime();
            if (now - lastLogTrimNanos >= 1_000_000_000L) {
                lastLogTrimNanos = now;
                trimSessionLog();
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    /**
     * The session used to pipe its output through a dd+cat process substitution
     * inside the guest to keep linux-session.log bounded. That cost two phantom
     * processes for the whole session, so the guest now appends directly and
     * this in-app check trims the file in place once per second instead.
     */
    private void trimSessionLog() {
        File log = Rootfs.logFile(activity);
        if (log.isFile() && log.length() > AppConfig.SESSION_LOG_LIMIT) {
            try (RandomAccessFile file = new RandomAccessFile(log, "rw")) {
                file.setLength(0L);
                Log.w(AppConfig.TAG, "session log exceeded " + AppConfig.SESSION_LOG_LIMIT
                        + " bytes; trimmed");
            } catch (Throwable error) {
                Log.w(AppConfig.TAG, "cannot trim session log", error);
            }
        }
    }

    SteamSession(Activity activity, StatusOverlay overlay, GamepadInput gamepad, long launchAppId) {
        this.activity = activity;
        this.overlay = overlay;
        this.gamepad = gamepad;
        this.launchAppId = launchAppId;
    }

    void start(Surface surface, int width, int height) {
        if (started) {
            return;
        }
        started = true;
        this.surface = surface;
        surfaceWidth = width;
        surfaceHeight = height;
        displayWidth = width;
        displayHeight = height;
        worker = new Thread(this::runSession, "pocket-s-session");
        worker.start();
    }

    private void status(String message) {
        overlay.setStatus(message);
        Log.i(AppConfig.TAG, message.replace('\n', ' '));
    }

    private void progress(String phase, String item, long done, long total) {
        overlay.setProgress(phase, item, done, total);
    }

    private void runSession() {
        try {
            status("Checking Linux environment");
            Provisioner.ensureInstalled(activity, this::progress);
            if (stopping) {
                return;
            }
            GpuProfile gpu = GpuProfile.detect();
            if (!gpu.isAdreno() && !gpu.isPanvk()) {
                // Software Vulkan (lavapipe) is fill-rate bound: render at reduced
                // resolution and let the compositor upscale the finished frame.
                float scale = AppConfig.SOFT_RENDER_SCALE;
                displayWidth = Math.max(1, Math.round(surfaceWidth * scale));
                displayHeight = Math.max(1, Math.round(surfaceHeight * scale));
                Log.i(AppConfig.TAG, "software render size " + displayWidth + "x" + displayHeight
                        + " -> surface " + surfaceWidth + "x" + surfaceHeight);
            } else {
                // Games run in the same session surface as Big Picture; keep it at
                // a 720p-class size matching the panel aspect and let the compositor
                // upscale. This is what makes newly launched games default to ~720p.
                int[] size = AppConfig.gameRenderSize(surfaceWidth, surfaceHeight);
                displayWidth = size[0];
                displayHeight = size[1];
                Log.i(AppConfig.TAG, "game render size " + displayWidth + "x" + displayHeight
                        + " -> surface " + surfaceWidth + "x" + surfaceHeight);
            }
            status("Preparing " + (gpu.isAdreno() ? "Adreno/Turnip" : (gpu.isPanvk() ? "Mali/PanVK" : "software output")));
            Rootfs.prepareStart(activity, gpu);
            gamepad.attach(Rootfs.root(activity));
            File runtimeDir = Rootfs.runtimeDir(activity);
            Rootfs.Driver driver = Rootfs.compositorDriver(activity, gpu);
            main.post(() -> startDisplayOnMain(runtimeDir, driver));
            if (!displayLatch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Compositor did not start within 60 seconds");
            }
            if (displayError != null) {
                throw new IllegalStateException("Compositor: " + errorText(displayError), displayError);
            }
            if (stopping) {
                return;
            }
            String pulseServer = null;
            try {
                PulseAudioHost host = new PulseAudioHost(activity);
                audio = host;
                host.start();
                pulseServer = host.serverAddress();
                if (stopping) {
                    host.stop();
                    return;
                }
            } catch (Throwable error) {
                Log.e(AppConfig.TAG, "audio host failed", error);
                status("Audio unavailable: " + errorText(error));
                stopAudio();
            }
            status("Starting Steam Big Picture" + (gpu.isAdreno() ? ""
                    : (gpu.isPanvk() ? " (Mali/PanVK)" : " (software renderer)")));
            WorkerProcess launched = Rootfs.launchSteam(activity, gpu, Rootfs.logFile(activity),
                    displayWidth, displayHeight, pulseServer, launchAppId);
            process = launched;
            overlay.onSteamLaunch();
            if (stopping) {
                launched.close();
                return;
            }
            launched.waitFor();
            if (stopping) {
                return;
            }
            stopAudio();
            String failure = launched.failureReason();
            if (failure != null) {
                Log.e(AppConfig.TAG, "Linux session worker failed: " + failure);
                status("Error: " + failure);
                return;
            }
            Log.i(AppConfig.TAG, "Linux session worker exited; closing");
            main.post(activity::finish);
        } catch (Throwable error) {
            Log.e(AppConfig.TAG, "session failed", error);
            stopAudio();
            if (!stopping) {
                status("Error: " + errorText(error));
            }
        }
    }

    private static String errorText(Throwable error) {
        StringBuilder text = new StringBuilder();
        Throwable current = error;
        for (int depth = 0; current != null && depth < 3; depth++) {
            if (depth > 0) {
                text.append(" <- ");
            }
            text.append(current.getClass().getSimpleName());
            if (current.getMessage() != null) {
                text.append(": ").append(current.getMessage());
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return text.toString();
    }

    private void startDisplayOnMain(File runtimeDir, Rootfs.Driver driver) {
        try {
            if (stopping) {
                return;
            }
            File logs = Rootfs.logFile(activity).getParentFile();
            if (logs != null) {
                WaylandCompositor.nativeSetLogDir(logs.getAbsolutePath());
            }
            WaylandCompositor.nativeSetHideShell(true);
            WaylandCompositor.nativeSetOutputRefreshRate(60f);
            WaylandCompositor.nativeSetOutputSize(displayWidth, displayHeight);
            WaylandCompositor.nativeSetFpsLimit(AppConfig.TARGET_FPS);
            WaylandCompositor.nativeSetLayerFrameRate(AppConfig.TARGET_FPS);
            WaylandCompositor.nativeSetZeroCopy(false);
            WaylandCompositor.nativeSetUbwc(true);
            WaylandCompositor.nativeSetNoRenderNode(false);
            // Stretch fills the screen even when the software scene is rendered
            // smaller than the Android surface; the aspect ratio is kept, so this
            // is a uniform GPU upscale.
            WaylandCompositor.nativeSetScaleMode(WaylandCompositor.SCALE_STRETCH, WaylandCompositor.ALIGN_CENTER);
            WaylandCompositor.nativeSetHdrRequest(WaylandCompositor.HDR_MODE_OFF, "", false, false);
            String nativeLibDir = activity.getApplicationInfo().nativeLibraryDir;
            WaylandCompositor.nativeStartWithSurface(surface, runtimeDir.getAbsolutePath(),
                    driver.path, driver.libraryName, driver.path == null ? null : nativeLibDir);
            displayStarted = true;
            startVsync();
            Log.i(AppConfig.TAG, "Wayland compositor started"
                    + (driver.path == null ? " with host system Vulkan" : " with " + driver.libraryName));
        } catch (Throwable error) {
            displayError = error;
            Log.e(AppConfig.TAG, "compositor start failed", error);
        } finally {
            displayLatch.countDown();
        }
    }

    private void startVsync() {
        if (vsyncRunning) {
            return;
        }
        vsyncRunning = true;
        Choreographer.getInstance().postFrameCallback(frameCallback);
    }

    private void stopVsync() {
        vsyncRunning = false;
        Choreographer.getInstance().removeFrameCallback(frameCallback);
    }

    void onSurfaceDestroyed() {
        stop();
    }

    void stop() {
        if (stopping) {
            return;
        }
        stopping = true;
        Provisioner.cancel();
        gamepad.detach();
        WorkerProcess current = process;
        boolean askedToExit = current != null && current.isAlive() && askSteamToExit();
        if (askedToExit) {
            // Keep the Wayland session (and Steam's X connection) alive while it
            // saves state and shuts itself down; only the Android surface goes
            // away with the activity.
            try {
                WaylandCompositor.nativeSetSurface(null);
            } catch (Throwable error) {
                Log.w(AppConfig.TAG, "compositor detach failed", error);
            }
            Thread cleanup = new Thread(() -> {
                try {
                    if (current.waitFor(12000, TimeUnit.MILLISECONDS)) {
                        Log.i(AppConfig.TAG, "Steam exited cleanly");
                    } else {
                        Log.i(AppConfig.TAG, "Steam did not exit in time; terminating");
                        current.kill();
                        current.waitFor(1000, TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException error) {
                    current.kill();
                    Thread.currentThread().interrupt();
                }
                current.close();
                stopAudio();
                finishDisplay();
            }, "pocket-s-cleanup");
            cleanup.setDaemon(true);
            cleanup.start();
            return;
        }
        if (current != null) {
            current.kill();
            current.close();
        }
        Thread thread = worker;
        if (thread != null) {
            thread.interrupt();
        }
        stopAudio();
        finishDisplay();
    }

    /**
     * The session script watches this file and runs {@code steam -shutdown},
     * so the client ends the way it does on a Steam Deck instead of being
     * killed. That avoids the "Verifying installation" check on next start.
     */
    private boolean askSteamToExit() {
        try {
            File request = new File(Rootfs.runtimeDir(activity), "winnative-steam-stop");
            File parent = request.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            request.delete();
            if (!request.createNewFile()) {
                Log.w(AppConfig.TAG, "could not create Steam stop request");
                return false;
            }
            Log.i(AppConfig.TAG, "asked Steam to shut down cleanly");
            return true;
        } catch (Throwable error) {
            Log.w(AppConfig.TAG, "could not ask Steam to shut down", error);
            return false;
        }
    }

    private void finishDisplay() {
        if (displayEnded) {
            return;
        }
        displayEnded = true;
        main.post(this::stopVsync);
        if (displayStarted) {
            displayStarted = false;
            try {
                WaylandCompositor.nativeEndSession();
                WaylandCompositor.nativeSetSurface(null);
            } catch (Throwable error) {
                Log.w(AppConfig.TAG, "compositor stop failed", error);
            }
        }
    }

    private void stopAudio() {
        PulseAudioHost host = audio;
        audio = null;
        if (host != null) {
            host.stop();
        }
    }

    boolean isInputReady() {
        return displayStarted && !stopping;
    }

    void sendKey(int evdev, int state) {
        if (!isInputReady()) {
            return;
        }
        try {
            WaylandCompositor.nativeSendKey(evdev, state);
        } catch (Throwable error) {
            Log.w(AppConfig.TAG, "key injection failed", error);
        }
    }

    /** Real touch gesture for the guest: action 0=down, 1=move, 2=up, 3=cancel all. */
    void touch(int action, int pointerId, int x, int y) {
        if (!isInputReady()) {
            return;
        }
        try {
            WaylandCompositor.nativeSendTouch(action, pointerId, x, y);
        } catch (Throwable error) {
            Log.w(AppConfig.TAG, "touch injection failed", error);
        }
    }

}
