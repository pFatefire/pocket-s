/*
 * wnworker: clean-room worker-process exec helper for Pocket S.
 *
 * The Android framework starts a Service in its own app process.  We keep the
 * already-open binder driver descriptor(s) alive across execve(), so the kernel
 * binder_proc (and the client's reference to WorkerService's binder) remains
 * owned by this process after the Java runtime has been replaced by the target
 * executable.  The process stays an app process of our package instead of
 * becoming an untracked child of the app process.
 *
 * This file is original Pocket S code.  It deliberately uses only the public
 * binder device interface and libc; it does not link libbinder.
 */

#define _GNU_SOURCE 1

#include <jni.h>
#include <android/log.h>

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define WORKER_LOG_TAG "PocketS"
#define WORKER_LOG_PREFIX "wnworker: "
#define WORKER_BACKUP_FD_MIN 198

#define MAX_ARGUMENTS 512
#define MAX_ENVIRONMENT 1024
#define MAX_BINDER_FDS 32

typedef struct {
    char *data;
    size_t len;
} WorkerBlob;

static const char *const kBinderNames[] = {
        "binder", "hwbinder", "vndbinder",
};

static bool is_binder_device_path(const char *path) {
    static const char kDevPrefix[] = "/dev/";
    static const char kBinderFsPrefix[] = "/dev/binderfs/";
    size_t names = sizeof(kBinderNames) / sizeof(kBinderNames[0]);

    for (size_t i = 0; i < names; i++) {
        char expected[64];
        snprintf(expected, sizeof(expected), "%s%s", kDevPrefix, kBinderNames[i]);
        if (strcmp(path, expected) == 0) {
            return true;
        }
    }
    if (strncmp(path, kBinderFsPrefix, strlen(kBinderFsPrefix)) == 0) {
        const char *name = path + strlen(kBinderFsPrefix);
        for (size_t i = 0; i < names; i++) {
            if (strcmp(name, kBinderNames[i]) == 0) {
                return true;
            }
        }
    }
    return false;
}

static void throw_io_exception(JNIEnv *env, const char *message) {
    jclass type = (*env)->FindClass(env, "java/io/IOException");
    if (type != NULL) {
        (*env)->ThrowNew(env, type, message);
        (*env)->DeleteLocalRef(env, type);
    }
}

/* Report a pre-exec failure both to logcat and to the target log, then raise it
 * in Java.  report_fd may be -1 when no file is available yet. */
static void fail_pre_exec(JNIEnv *env, int report_fd, int error,
                          const char *format, ...) {
    char detail[384];
    char full[512];
    va_list args;

    va_start(args, format);
    vsnprintf(detail, sizeof(detail), format, args);
    va_end(args);

    if (error != 0) {
        snprintf(full, sizeof(full), "%s: %s (%d)", detail, strerror(error), error);
    } else {
        snprintf(full, sizeof(full), "%s", detail);
    }
    if (report_fd >= 0) {
        dprintf(report_fd, "[wnworker] ERROR: %s\n", full);
    }
    __android_log_print(ANDROID_LOG_ERROR, WORKER_LOG_TAG, "%s%s", WORKER_LOG_PREFIX, full);
    throw_io_exception(env, full);
}

static bool copy_blob(JNIEnv *env, jbyteArray array, WorkerBlob *out) {
    jsize length;

    out->data = NULL;
    out->len = 0;
    if (array == NULL) {
        return false;
    }
    length = (*env)->GetArrayLength(env, array);
    if (length < 0) {
        return false;
    }
    if (length == 0) {
        return true;
    }
    out->data = (char *) malloc((size_t) length + 1);
    if (out->data == NULL) {
        return false;
    }
    (*env)->GetByteArrayRegion(env, array, 0, length, (jbyte *) out->data);
    if ((*env)->ExceptionCheck(env)) {
        free(out->data);
        out->data = NULL;
        out->len = 0;
        return false;
    }
    out->data[length] = '\0';
    out->len = (size_t) length;
    return true;
}

static void free_blob(WorkerBlob *blob) {
    free(blob->data);
    blob->data = NULL;
    blob->len = 0;
}

/* Encode format: each entry is standard UTF-8 followed by NUL; argv must have
 * at least one entry.  The Java side has already checked the entry limits. */
static bool parse_list(WorkerBlob *blob, bool environment, size_t limit,
                       char ***entries_out, size_t *count_out) {
    size_t count = 0;
    size_t start = 0;
    char **entries;
    size_t index = 0;

    *entries_out = NULL;
    *count_out = 0;
    if (blob->data == NULL || blob->len == 0) {
        if (!environment) {
            return false;
        }
        entries = (char **) calloc(1, sizeof(char *));
        if (entries == NULL) {
            return false;
        }
        *entries_out = entries;
        return true;
    }
    if (blob->data[blob->len - 1] != '\0') {
        return false;
    }
    for (size_t i = 0; i < blob->len; i++) {
        if (blob->data[i] == '\0') {
            count++;
        }
    }
    if (count == 0 || count > limit) {
        return false;
    }
    entries = (char **) calloc(count + 1, sizeof(char *));
    if (entries == NULL) {
        return false;
    }
    for (size_t i = 0; i < blob->len; i++) {
        if (blob->data[i] == '\0') {
            entries[index++] = blob->data + start;
            start = i + 1;
        }
    }
    *entries_out = entries;
    *count_out = count;
    return true;
}

static bool validate_single_string(const WorkerBlob *blob, const char *what) {
    if (blob->data == NULL || blob->len < 2 || blob->data[blob->len - 1] != '\0') {
        return false;
    }
    if (memchr(blob->data, '\0', blob->len - 1) != NULL) {
        return false;
    }
    if (strlen(blob->data) != blob->len - 1) {
        return false;
    }
    if (blob->data[0] != '/') {
        return false;
    }
    (void) what;
    return true;
}

static bool validate_lists(char **argv, size_t argc, char **envp, size_t envc) {
    if (argc == 0 || argv == NULL || argv[0] == NULL || argv[0][0] == '\0') {
        return false;
    }
    if (argv[0][0] != '/') {
        return false;
    }
    if (envp == NULL) {
        return false;
    }
    for (size_t i = 0; i < argc; i++) {
        if (argv[i] == NULL) {
            return false;
        }
    }
    for (size_t i = 0; i < envc; i++) {
        const char *entry = envp[i];
        const char *equals;
        if (entry == NULL || entry[0] == '\0' || entry[0] == '=') {
            return false;
        }
        equals = strchr(entry, '=');
        if (equals == NULL) {
            return false;
        }
    }
    return true;
}

static void clear_cloexec(int fd) {
    int flags = fcntl(fd, F_GETFD);
    if (flags >= 0) {
        (void) fcntl(fd, F_SETFD, flags & ~FD_CLOEXEC);
    }
}

static bool collect_binder_fds(int *fds, int capacity, int *count) {
    DIR *directory = opendir("/proc/self/fd");
    int dir_fd = directory != NULL ? dirfd(directory) : -1;

    *count = 0;
    if (directory != NULL) {
        struct dirent *entry;
        while ((entry = readdir(directory)) != NULL) {
            char link_path[64];
            char target[PATH_MAX];
            ssize_t length;
            int fd;
            struct stat info;

            if (entry->d_name[0] < '0' || entry->d_name[0] > '9') {
                continue;
            }
            fd = atoi(entry->d_name);
            if (fd <= STDERR_FILENO || fd == dir_fd) {
                continue;
            }
            snprintf(link_path, sizeof(link_path), "/proc/self/fd/%d", fd);
            length = readlink(link_path, target, sizeof(target) - 1);
            if (length <= 0) {
                continue;
            }
            target[length] = '\0';
            if (!is_binder_device_path(target)) {
                continue;
            }
            if (fstat(fd, &info) != 0 || !S_ISCHR(info.st_mode)) {
                continue;
            }
            if (*count >= capacity) {
                __android_log_print(ANDROID_LOG_WARN, WORKER_LOG_TAG,
                                    "wnworker: more than %d binder fds; extra fds not preserved",
                                    capacity);
                break;
            }
            fds[(*count)++] = fd;
        }
        closedir(directory);
        return true;
    }

    /* Very unlikely fallback: /proc is unavailable.  Binder is opened early by
     * the Android runtime, so low descriptor numbers cover normal processes. */
    for (int fd = STDERR_FILENO + 1; fd < 1024 && *count < capacity; fd++) {
        char link_path[64];
        char target[PATH_MAX];
        ssize_t length;
        struct stat info;

        snprintf(link_path, sizeof(link_path), "/proc/self/fd/%d", fd);
        length = readlink(link_path, target, sizeof(target) - 1);
        if (length <= 0) {
            continue;
        }
        target[length] = '\0';
        if (is_binder_device_path(target) && fstat(fd, &info) == 0 && S_ISCHR(info.st_mode)) {
            fds[(*count)++] = fd;
        }
    }
    return false;
}

/* Keep Android's binder context alive across exec.  We both clear FD_CLOEXEC on
 * the original descriptor and duplicate it to a high descriptor.  Keeping a
 * backup makes the mechanism resilient to targets that close low descriptors
 * during startup.  The fd is only inherited by the target and its children; a
 * target that deliberately closes every descriptor above stderr still defeats
 * this, which is a known limitation of the approach. */
static bool fd_is_main_binder(int fd) {
    char link_path[64];
    char target[PATH_MAX];
    ssize_t length;
    const char *base;

    snprintf(link_path, sizeof(link_path), "/proc/self/fd/%d", fd);
    length = readlink(link_path, target, sizeof(target) - 1);
    if (length <= 0) {
        return false;
    }
    target[length] = '\0';
    base = strrchr(target, '/');
    base = base ? base + 1 : target;
    return strcmp(base, "binder") == 0;
}

static int preserve_binder_fds(JNIEnv *env, int report_fd, int *spare_fd) {
    int fds[MAX_BINDER_FDS];
    int count = 0;
    int preserved = 0;

    *spare_fd = -1;
    (void) collect_binder_fds(fds, MAX_BINDER_FDS, &count);
    for (int i = 0; i < count; i++) {
        int fd = fds[i];
        int original_flags = fcntl(fd, F_GETFD);
        int backup;

        if (original_flags < 0) {
            continue;
        }
        if (fcntl(fd, F_SETFD, original_flags & ~FD_CLOEXEC) == 0) {
            preserved++;
        } else {
            int error = errno;
            __android_log_print(ANDROID_LOG_WARN, WORKER_LOG_TAG,
                                "wnworker: cannot clear close-on-exec on binder fd %d: %s",
                                fd, strerror(error));
        }

        backup = fcntl(fd, F_DUPFD, WORKER_BACKUP_FD_MIN);
        if (backup >= 0) {
            clear_cloexec(backup);
            preserved++;
            if (*spare_fd < 0 && fd_is_main_binder(backup)) {
                *spare_fd = backup;
            }
            __android_log_print(ANDROID_LOG_INFO, WORKER_LOG_TAG,
                                "wnworker: binder fd %d preserved (backup fd %d)", fd, backup);
        } else {
            int error = errno;
            __android_log_print(ANDROID_LOG_WARN, WORKER_LOG_TAG,
                                "wnworker: cannot duplicate binder fd %d: %s", fd, strerror(error));
        }
    }

    if (count == 0) {
        fail_pre_exec(env, report_fd, 0,
                      "no /dev/binder descriptor found; refusing to exec without an app-service binding");
    } else if (preserved == 0) {
        fail_pre_exec(env, report_fd, 0,
                      "could not preserve any binder descriptor across exec");
    }
    return count;
}

static void provide_pulse_binder_fd(char **envp, size_t envc, int fd) {
    static const char prefix[] = "PULSE_PASSED_FD=@WN_BINDER_FD@";
    char replacement[64];

    if (fd < 0) {
        return;
    }
    snprintf(replacement, sizeof(replacement), "PULSE_PASSED_FD=%d", fd);
    for (size_t i = 0; i < envc; i++) {
        if (envp[i] != NULL && strcmp(envp[i], prefix) == 0
                && strlen(replacement) <= strlen(envp[i])) {
            strcpy(envp[i], replacement);
        }
    }
}

/* Reset signal state that belongs to the ART runtime.  exec() resets caught
 * handlers automatically, but the signal mask and ignored dispositions survive
 * exec.  Targets should start with the normal Linux signal defaults. */
static void normalize_signals(void) {
    sigset_t empty;
    struct sigaction defaults;

    sigemptyset(&empty);
    (void) sigprocmask(SIG_SETMASK, &empty, NULL);
    memset(&defaults, 0, sizeof(defaults));
    defaults.sa_handler = SIG_DFL;
    sigemptyset(&defaults.sa_mask);
    for (int signal_number = 1; signal_number < _NSIG; signal_number++) {
        if (signal_number == SIGKILL || signal_number == SIGSTOP) {
            continue;
        }
        (void) sigaction(signal_number, &defaults, NULL);
    }
}

JNIEXPORT void JNICALL
Java_com_fatefire_pockets_WorkerService_nativeExec(JNIEnv *env, jclass type,
                                                    jbyteArray argv_array,
                                                    jbyteArray envp_array,
                                                    jbyteArray cwd_array,
                                                    jbyteArray log_array) {
    WorkerBlob argv_blob = {NULL, 0};
    WorkerBlob envp_blob = {NULL, 0};
    WorkerBlob cwd_blob = {NULL, 0};
    WorkerBlob log_blob = {NULL, 0};
    char **argv = NULL;
    char **envp = NULL;
    size_t argc = 0;
    size_t envc = 0;
    int log_fd = -1;
    int null_fd = -1;
    int report_fd = -1;
    int spare_binder_fd = -1;

    (void) type;

    if (!copy_blob(env, argv_array, &argv_blob) ||
        !copy_blob(env, envp_array, &envp_blob) ||
        !copy_blob(env, cwd_array, &cwd_blob) ||
        !copy_blob(env, log_array, &log_blob)) {
        if (!(*env)->ExceptionCheck(env)) {
            throw_io_exception(env, "wnworker: cannot read exec arguments from JVM");
        }
        goto cleanup;
    }
    if (!parse_list(&argv_blob, false, MAX_ARGUMENTS, &argv, &argc) ||
        !parse_list(&envp_blob, true, MAX_ENVIRONMENT, &envp, &envc) ||
        !validate_lists(argv, argc, envp, envc) ||
        !validate_single_string(&cwd_blob, "working directory") ||
        !validate_single_string(&log_blob, "log path")) {
        throw_io_exception(env, "wnworker: malformed exec arguments");
        goto cleanup;
    }

    log_fd = open(log_blob.data, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (log_fd < 0) {
        fail_pre_exec(env, -1, errno, "open log %s", log_blob.data);
        goto cleanup;
    }
    report_fd = log_fd;

    dprintf(log_fd, "\n[wnworker] pid=%d exec=\"%s\" cwd=\"%s\"\n",
            (int) getpid(), argv[0], cwd_blob.data);

    (void) preserve_binder_fds(env, report_fd, &spare_binder_fd);
    if ((*env)->ExceptionCheck(env)) {
        goto cleanup;
    }
    provide_pulse_binder_fd(envp, envc, spare_binder_fd);

    if (chdir(cwd_blob.data) != 0) {
        fail_pre_exec(env, report_fd, errno, "chdir %s", cwd_blob.data);
        goto cleanup;
    }

    null_fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (null_fd < 0) {
        fail_pre_exec(env, report_fd, errno, "open /dev/null");
        goto cleanup;
    }
    if (dup2(null_fd, STDIN_FILENO) < 0) {
        fail_pre_exec(env, report_fd, errno, "redirect stdin");
        goto cleanup;
    }
    if (dup2(log_fd, STDOUT_FILENO) < 0) {
        fail_pre_exec(env, report_fd, errno, "redirect stdout");
        goto cleanup;
    }
    if (dup2(log_fd, STDERR_FILENO) < 0) {
        fail_pre_exec(env, report_fd, errno, "redirect stderr");
        goto cleanup;
    }
    report_fd = STDERR_FILENO;
    normalize_signals();

    execve(argv[0], argv, envp);
    {
        int error = errno;
        fail_pre_exec(env, report_fd, error, "execve %s", argv[0]);
    }

cleanup:
    if (log_fd > STDERR_FILENO) {
        close(log_fd);
    }
    if (null_fd > STDERR_FILENO) {
        close(null_fd);
    }
    free(argv);
    free(envp);
    free_blob(&argv_blob);
    free_blob(&envp_blob);
    free_blob(&cwd_blob);
    free_blob(&log_blob);
}
