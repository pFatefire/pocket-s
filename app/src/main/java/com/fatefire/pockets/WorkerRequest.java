package com.fatefire.pockets;

import android.content.Intent;
import android.os.IBinder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * Immutable, validated description of one worker launch.
 *
 * <p>This is also the wire contract between the main app process and
 * {@link WorkerService}. The request travels in explicit Intent extras because
 * the service is private to this package and is started with an explicit
 * component. The service validates it again before touching the process.</p>
 */
final class WorkerRequest {
    /* Binder protocol. Only the client (WorkerProcess) and our own service
     * (WorkerService) speak it; no AIDL is needed because the service dies at exec. */
    static final String BINDER_DESCRIPTOR = "com.fatefire.pockets.WorkerService";
    static final int PROTOCOL_VERSION = 1;
    static final int TRANSACTION_GET_PID = IBinder.FIRST_CALL_TRANSACTION;
    static final int TRANSACTION_START = IBinder.FIRST_CALL_TRANSACTION + 1;

    static final String EXTRA_ARGV = "com.fatefire.pockets.worker.ARGV";
    static final String EXTRA_ENVP = "com.fatefire.pockets.worker.ENVP";
    static final String EXTRA_CWD = "com.fatefire.pockets.worker.CWD";
    static final String EXTRA_LOG = "com.fatefire.pockets.worker.LOG";

    static final int MAX_ARGUMENTS = 256;
    static final int MAX_ENVIRONMENT = 512;
    static final int MAX_VALUE_BYTES = 32 * 1024;
    static final int MAX_TOTAL_BYTES = 128 * 1024;

    final String[] argv;
    final String[] envp;
    final String cwd;
    final String logPath;

    WorkerRequest(String[] argv, String[] envp, String cwd, String logPath) {
        validateArgv(argv);
        validateEnvironment(envp);
        validatePath(cwd, "working directory");
        validatePath(logPath, "log path");
        this.argv = argv.clone();
        this.envp = envp.clone();
        this.cwd = cwd;
        this.logPath = logPath;
    }

    void writeTo(Intent intent) {
        intent.putExtra(EXTRA_ARGV, argv);
        intent.putExtra(EXTRA_ENVP, envp);
        intent.putExtra(EXTRA_CWD, cwd);
        intent.putExtra(EXTRA_LOG, logPath);
    }

    static WorkerRequest fromIntent(Intent intent) {
        if (intent == null) {
            throw new IllegalArgumentException("worker launch without an Intent");
        }
        String[] argv = intent.getStringArrayExtra(EXTRA_ARGV);
        String[] envp = intent.getStringArrayExtra(EXTRA_ENVP);
        String cwd = intent.getStringExtra(EXTRA_CWD);
        String logPath = intent.getStringExtra(EXTRA_LOG);
        if (argv == null || envp == null || cwd == null || logPath == null) {
            throw new IllegalArgumentException("worker Intent is missing launch extras");
        }
        return new WorkerRequest(argv, envp, cwd, logPath);
    }

    /**
     * Check the filesystem preconditions in the caller's process before binding.
     * The service repeats the checks, and execve remains the final authority;
     * this call exists mainly to produce a useful error before any IPC.
     */
    void checkRunnable() throws IOException {
        File executable = new File(argv[0]);
        if (!executable.isAbsolute()) {
            throw new IOException("worker executable is not absolute: " + executable);
        }
        if (!executable.isFile()) {
            throw new IOException("worker executable not found: " + executable);
        }
        if (!executable.canExecute()) {
            throw new IOException("worker executable is not executable: " + executable);
        }
        File directory = new File(cwd);
        if (!directory.isDirectory()) {
            throw new IOException("worker working directory not found: " + directory);
        }
        File log = new File(logPath);
        if (log.isDirectory()) {
            throw new IOException("worker log path is a directory: " + log);
        }
        if (log.exists()) {
            if (!log.canWrite()) {
                throw new IOException("worker log is not writable: " + log);
            }
            return;
        }
        File parent = log.getParentFile();
        if (parent == null || !parent.isDirectory()) {
            throw new IOException("worker log directory not found: " + log);
        }
        if (!parent.canWrite()) {
            throw new IOException("worker log directory is not writable: " + parent);
        }
    }

    /* Native code receives NUL-separated UTF-8 instead of JNI modified UTF-8. */
    byte[] argvBytes() {
        return encodeList(argv);
    }

    byte[] envpBytes() {
        return encodeList(envp);
    }

    byte[] cwdBytes() {
        return encodeString(cwd);
    }

    byte[] logPathBytes() {
        return encodeString(logPath);
    }

    private static byte[] encodeList(String[] values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String value : values) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            out.write(bytes, 0, bytes.length);
            out.write(0);
        }
        return out.toByteArray();
    }

    private static byte[] encodeString(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        byte[] result = new byte[bytes.length + 1];
        System.arraycopy(bytes, 0, result, 0, bytes.length);
        result[bytes.length] = 0;
        return result;
    }

    private static void validateArgv(String[] argv) {
        if (argv == null || argv.length == 0) {
            throw new IllegalArgumentException("worker argv is empty");
        }
        if (argv.length > MAX_ARGUMENTS) {
            throw new IllegalArgumentException("too many worker arguments: " + argv.length);
        }
        long total = 0;
        for (int i = 0; i < argv.length; i++) {
            String value = argv[i];
            if (value == null) {
                throw new IllegalArgumentException("worker argv[" + i + "] is null");
            }
            checkNoNul(value, "argv[" + i + "]");
            total += utf8Length(value, "argv[" + i + "]");
            if (i == 0 && value.isEmpty()) {
                throw new IllegalArgumentException("worker executable path is empty");
            }
        }
        if (total > MAX_TOTAL_BYTES) {
            throw new IllegalArgumentException("worker argv is too large: " + total + " bytes");
        }
        if (!argv[0].startsWith("/")) {
            throw new IllegalArgumentException("worker executable must be an absolute path: " + argv[0]);
        }
    }

    private static void validateEnvironment(String[] envp) {
        if (envp == null) {
            throw new IllegalArgumentException("worker environment is null");
        }
        if (envp.length > MAX_ENVIRONMENT) {
            throw new IllegalArgumentException("too many worker environment entries: " + envp.length);
        }
        Set<String> names = new HashSet<>();
        long total = 0;
        for (int i = 0; i < envp.length; i++) {
            String entry = envp[i];
            if (entry == null) {
                throw new IllegalArgumentException("worker environment[" + i + "] is null");
            }
            checkNoNul(entry, "environment[" + i + "]");
            int equals = entry.indexOf('=');
            if (equals <= 0) {
                throw new IllegalArgumentException("worker environment entry is not NAME=VALUE: "
                        + (equals == 0 ? "<empty name>" : entry));
            }
            String name = entry.substring(0, equals);
            if (!names.add(name)) {
                throw new IllegalArgumentException("duplicate worker environment name: " + name);
            }
            total += utf8Length(entry, "environment[" + i + "]");
        }
        if (total > MAX_TOTAL_BYTES) {
            throw new IllegalArgumentException("worker environment is too large: " + total + " bytes");
        }
    }

    private static void validatePath(String value, String label) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("worker " + label + " is empty");
        }
        checkNoNul(value, label);
        if (!value.startsWith("/")) {
            throw new IllegalArgumentException("worker " + label + " must be absolute: " + value);
        }
        utf8Length(value, label);
    }

    private static void checkNoNul(String value, String label) {
        if (value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("worker " + label + " contains NUL");
        }
    }

    private static int utf8Length(String value, String label) {
        int length = value.getBytes(StandardCharsets.UTF_8).length;
        if (length > MAX_VALUE_BYTES) {
            throw new IllegalArgumentException("worker " + label + " is too long: " + length + " bytes");
        }
        return length;
    }
}
