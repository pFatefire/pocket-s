package com.fatefire.pockets;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs the third-party PulseAudio 13 server (same build WinNative ships) inside
 * the Android app process, with its AAudio sink writing to the phone speaker.
 * The Linux guest only runs clients and connects to the Unix socket.
 */
final class PulseAudioHost {
    private static final String SOCKET_NAME = "pulse.sock";
    private final Context context;
    private final File directory;
    private final File socket;
    private WorkerProcess process;

    PulseAudioHost(Context context) {
        this.context = context.getApplicationContext();
        this.directory = new File(context.getFilesDir(), "pulseaudio");
        this.socket = new File(directory, SOCKET_NAME);
    }

    /** Value for PULSE_SERVER in the Linux guest. The guest sees the same absolute path. */
    String serverAddress() {
        return "unix:" + socket.getAbsolutePath();
    }

    void start() throws Exception {
        killStaleServers();
        installRuntimeFiles();
        if (socket.exists() && !socket.delete()) {
            throw new IOException("Cannot remove old audio socket");
        }
        String socketPath = socket.getAbsolutePath();
        String config =
                "load-module module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=false socket=\"" + socketPath + "\"\n"
                        + "load-module module-aaudio-sink volume=1.0 performance_mode=1\n";
        Files.write(new File(directory, "default.pa").toPath(), config.getBytes(StandardCharsets.UTF_8));

        String nativeLibraryDir = context.getApplicationInfo().nativeLibraryDir;
        File executable = new File(nativeLibraryDir, "libpulseaudio.so");
        List<String> command = new ArrayList<>();
        command.add(executable.getAbsolutePath());
        command.add("--system=false");
        command.add("--disable-shm=true");
        command.add("--fail=false");
        command.add("-n");
        command.add("--file=" + new File(directory, "default.pa").getAbsolutePath());
        command.add("--use-pid-file=false");
        command.add("--exit-idle-time=-1");

        File log = new File(new File(context.getFilesDir(), "logs"), "pulseaudio.log");
        File logDir = log.getParentFile();
        if (logDir != null && !logDir.isDirectory() && !logDir.mkdirs()) {
            throw new IOException("Cannot create " + logDir);
        }
        process = new WorkerProcess.Builder(command)
                .workingDirectory(directory)
                .logFile(log)
                .slot(0)
                .environment("LD_LIBRARY_PATH",
                        "/system/lib64:" + nativeLibraryDir + ":" + new File(directory, "modules").getAbsolutePath())
                .environment("HOME", directory.getAbsolutePath())
                .environment("TMPDIR", context.getCacheDir().getAbsolutePath())
                .environment("PULSE_PASSED_FD", "@WN_BINDER_FD@")
                .start(context);
        process.awaitPid(8, TimeUnit.SECONDS);
        Log.i(AppConfig.TAG, "PulseAudio host starting: " + executable + " -> " + socketPath);

        long deadline = System.currentTimeMillis() + 8_000;
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                String reason = process.failureReason();
                throw new IOException("PulseAudio worker stopped" + (reason == null ? "" : ": " + reason));
            }
            if (socket.exists()) {
                Log.i(AppConfig.TAG, "PulseAudio host listening on " + socketPath);
                return;
            }
            Thread.sleep(100);
        }
            throw new IOException("PulseAudio did not create a socket within 8 seconds");
    }

    void stop() {
        WorkerProcess current = process;
        process = null;
        if (current != null) {
            current.terminate();
            try {
                if (!current.waitFor(1, TimeUnit.SECONDS)) {
                    current.kill();
                    current.waitFor(1, TimeUnit.SECONDS);
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                current.kill();
            }
            current.close();
        }
    }

    /** Copies the PulseAudio modules and pactl from APK assets into app files. */
    private void installRuntimeFiles() throws Exception {
        AssetManager assets = context.getAssets();
        File modules = new File(directory, "modules");
        if (!modules.isDirectory() && !modules.mkdirs()) {
            throw new IOException("Cannot create " + modules);
        }
        Provisioner.installFile(assets, "pulseaudio/modules/module-aaudio-sink.so",
                new File(modules, "module-aaudio-sink.so"), 0755);
        Provisioner.installFile(assets, "pulseaudio/modules/module-native-protocol-unix.so",
                new File(modules, "module-native-protocol-unix.so"), 0755);
        Provisioner.installFile(assets, "pulseaudio/modules/libprotocol-native.so",
                new File(modules, "libprotocol-native.so"), 0755);
        Provisioner.installFile(assets, "pulseaudio/pactl", new File(directory, "pactl"), 0755);
    }

    /**
     * A previous session that crashed without onStop can leave the server alive
     * and holding the socket / AAudio stream. Kill only processes of our own UID
     * whose command line is this PulseAudio server.
     */
    private static void killStaleServers() {
        File proc = new File("/proc");
        String[] entries = proc.list();
        if (entries == null) {
            return;
        }
        for (String entry : entries) {
            if (!entry.matches("[0-9]+")) {
                continue;
            }
            try {
                int pid = Integer.parseInt(entry);
                if (pid == android.os.Process.myPid()) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(new File(proc, entry + "/cmdline").toPath());
                String command = new String(bytes, StandardCharsets.UTF_8).replace('\0', ' ');
                if (command.contains("libpulseaudio.so")) {
                    Log.i(AppConfig.TAG, "Stopping stale PulseAudio pid " + pid);
                    android.os.Process.killProcess(pid);
                }
            } catch (Exception ignored) {
                // Other UIDs are not readable and are not ours.
            }
        }
    }
}
