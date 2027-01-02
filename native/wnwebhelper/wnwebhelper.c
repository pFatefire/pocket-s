// SPDX-License-Identifier: GPL-3.0-or-later
// Small LD_PRELOAD shim for the browser steamwebhelper. It rewrites only the
// browser process argv, leaving every helper process and every other program
// untouched. The feature-list merging follows DroidDeck's GPL-3.0 webhelper
// preload approach.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#ifndef WN_WEBHELPER_DEFAULT
#define WN_WEBHELPER_DEFAULT \
    "--no-zygote -AudioServiceOutOfProcess --use-gl=angle --use-angle=vulkan " \
    "+Vulkan +VulkanFromANGLE +DefaultANGLEVulkan " \
    "+PurgeOldCacheEntriesOnTimer +PruneOldTransferCacheEntries " \
    "+ReclaimPrepaintTilesWhenIdle +ReclaimOldPrepaintTiles " \
    "+ReclaimResourcesDelayedFlushInBackground"
#endif

extern char **environ;

static int is_webhelper_browser(const char *path, char *const argv[]) {
    if (!path || !argv) return 0;
    const char *base = strrchr(path, '/');
    base = base ? base + 1 : path;
    if (strcmp(base, "steamwebhelper") != 0) return 0;
    for (int i = 1; argv[i]; i++) {
        if (strncmp(argv[i], "--type=", 7) == 0) return 0;
    }
    return 1;
}

static const char *env_value(char *const envp[], const char *name) {
    size_t n = strlen(name);
    for (int i = 0; envp && envp[i]; i++) {
        if (strncmp(envp[i], name, n) == 0 && envp[i][n] == '=') return envp[i] + n + 1;
    }
    return NULL;
}

static char *join_features(const char *have, const char *add) {
    if (!add || !*add) return NULL;
    size_t a = have ? strlen(have) : 0;
    size_t b = strlen(add);
    char *out = malloc(a + b + 2);
    if (!out) return NULL;
    out[0] = 0;
    if (a) {
        memcpy(out, have, a);
        out[a++] = ',';
    }
    memcpy(out + a, add, b + 1);
    return out;
}

static char *resolve_program(const char *file, char *const envp[], char *buf, size_t size) {
    if (!file) return NULL;
    if (strchr(file, '/')) return (char *)file;
    const char *path = env_value(envp, "PATH");
    if (!path || !*path) path = "/usr/local/bin:/usr/bin:/bin";
    while (*path) {
        const char *end = strchr(path, ':');
        size_t len = end ? (size_t)(end - path) : strlen(path);
        if (len == 0) {
            if (snprintf(buf, size, "./%s", file) >= (int)size) return NULL;
        } else {
            if (len + 1 + strlen(file) >= size) {
                if (!end) break;
                path = end + 1;
                continue;
            }
            memcpy(buf, path, len);
            buf[len] = '/';
            strcpy(buf + len + 1, file);
        }
        if (access(buf, X_OK) == 0) return buf;
        if (!end) break;
        path = end + 1;
    }
    return (char *)file;
}

static char *const *rewrite_argv(const char *path, char *const argv[], char *const envp[]) {
    if (!is_webhelper_browser(path, argv)) return (char *const *)argv;
    const char *spec = env_value(envp, "WN_WEBHELPER_ARGS");
    if (!spec) spec = getenv("WN_WEBHELPER_ARGS");
    if (!spec || !*spec) spec = WN_WEBHELPER_DEFAULT;
    if (strcmp(spec, "stock") == 0) return (char *const *)argv;

    int argc = 0;
    while (argv[argc]) argc++;
    int tokens = 1;
    for (const char *c = spec; *c; c++) if (*c == ' ' || *c == '\t') tokens++;
    char **out = calloc((size_t)argc + (size_t)tokens + 8, sizeof *out);
    char *copy = strdup(spec);
    if (!out || !copy) {
        free(out);
        free(copy);
        return (char *const *)argv;
    }

    const char *enable = NULL, *disable = NULL;
    int n = 0;
    for (int i = 0; i < argc; i++) {
        if (i && strncmp(argv[i], "--enable-features=", 18) == 0) enable = argv[i] + 18;
        else if (i && strncmp(argv[i], "--disable-features=", 19) == 0) disable = argv[i] + 19;
        else out[n++] = argv[i];
    }

    char *add_enable = NULL, *add_disable = NULL, *save = NULL;
    for (char *t = strtok_r(copy, " \t\r\n", &save); t; t = strtok_r(NULL, " \t\r\n", &save)) {
        if (t[0] == '+' && t[1]) {
            char *merged = join_features(add_enable, t + 1);
            free(add_enable);
            add_enable = merged;
        } else if (t[0] == '-' && t[1] && t[1] != '-') {
            char *merged = join_features(add_disable, t + 1);
            free(add_disable);
            add_disable = merged;
        } else if (strncmp(t, "--", 2) == 0) {
            out[n++] = t;
        }
    }

    char *merged_enable = join_features(enable, add_enable);
    char *merged_disable = join_features(disable, add_disable);
    if (merged_enable) enable = merged_enable;
    if (merged_disable) disable = merged_disable;
    if (enable) {
        char *flag = malloc(strlen(enable) + 19);
        if (flag) {
            sprintf(flag, "--enable-features=%s", enable);
            out[n++] = flag;
        }
    }
    if (disable) {
        char *flag = malloc(strlen(disable) + 20);
        if (flag) {
            sprintf(flag, "--disable-features=%s", disable);
            out[n++] = flag;
        }
    }
    out[n] = NULL;
    return (char *const *)out;
}

__attribute__((constructor)) static void webhelper_gamescope_layer(void) {
    char exe[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
    if (n <= 0) return;
    exe[n] = 0;
    const char *base = strrchr(exe, '/');
    if (!base || strcmp(base + 1, "steamwebhelper") != 0) return;
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    char cmdline[32768];
    n = read(fd, cmdline, sizeof cmdline - 1);
    close(fd);
    if (n <= 0) return;
    cmdline[n] = 0;
    for (ssize_t at = 0; at < n; at += (ssize_t)strlen(cmdline + at) + 1) {
        if (strcmp(cmdline + at, "--use-angle=vulkan") == 0) {
            setenv("DISABLE_GAMESCOPE_WSI", "1", 1);
            return;
        }
    }
}

typedef int (*execve_fn)(const char *, char *const[], char *const[]);
typedef int (*execv_fn)(const char *, char *const[]);
typedef int (*execvp_fn)(const char *, char *const[]);
typedef int (*spawn_fn)(pid_t *, const char *, const posix_spawn_file_actions_t *,
                        const posix_spawnattr_t *, char *const[], char *const[]);

int execve(const char *path, char *const argv[], char *const envp[]) {
    static execve_fn real;
    if (!real) real = (execve_fn)dlsym(RTLD_NEXT, "execve");
    if (!real) { errno = ENOSYS; return -1; }
    return real(path, (char *const *)rewrite_argv(path, argv, envp), envp);
}

int execv(const char *path, char *const argv[]) {
    static execv_fn real;
    if (!real) real = (execv_fn)dlsym(RTLD_NEXT, "execv");
    if (!real) { errno = ENOSYS; return -1; }
    return real(path, (char *const *)rewrite_argv(path, argv, environ));
}

int execvp(const char *file, char *const argv[]) {
    static execvp_fn real;
    if (!real) real = (execvp_fn)dlsym(RTLD_NEXT, "execvp");
    if (!real) { errno = ENOSYS; return -1; }
    char resolved[PATH_MAX];
    const char *path = resolve_program(file, environ, resolved, sizeof resolved);
    return real(file, (char *const *)rewrite_argv(path, argv, environ));
}

int posix_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *fa,
                const posix_spawnattr_t *attr, char *const argv[], char *const envp[]) {
    static spawn_fn real;
    if (!real) real = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
    if (!real) return ENOSYS;
    return real(pid, path, fa, attr, (char *const *)rewrite_argv(path, argv, envp), envp);
}
