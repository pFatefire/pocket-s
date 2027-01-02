package com.fatefire.pockets;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ArgosySync {
    static final String FOLDER = "PocketS";
    private static final String PLACEHOLDER = "PocketS-sync.json";
    private static final long SCAN_INTERVAL_MS = 3_000L;
    private static final Pattern APP_ID = Pattern.compile("\"appid\"\\s+\"(\\d+)\"");
    private static final Pattern NAME = Pattern.compile("\"name\"\\s+\"([^\"]*)\"");
    private static final Pattern STATE_FLAGS = Pattern.compile("\"StateFlags\"\\s+\"(\\d+)\"");
    private static final Pattern INSTALL_DIR = Pattern.compile("\"installdir\"\\s+\"([^\"]*)\"");
    private static final Set<Long> TOOL_APP_IDS = new LinkedHashSet<>(Arrays.asList(
            228980L, 1070560L, 1391110L, 1628350L, 2180100L
    ));

    private final Context context;
    private final Thread thread;
    private volatile boolean running = true;
    private String lastError;

    ArgosySync(Context context) {
        this.context = context.getApplicationContext();
        this.thread = new Thread(this::run, "pockets-argosy-sync");
    }

    void start() {
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        thread.interrupt();
    }

    private void run() {
        while (running) {
            try {
                if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED) {
                    syncOnce();
                    lastError = null;
                }
            } catch (Throwable error) {
                String message = error.getClass().getSimpleName() + ": " + error.getMessage();
                if (!message.equals(lastError)) {
                    lastError = message;
                    Log.w(AppConfig.TAG, "Argosy sync failed: " + message, error);
                }
            }
            try {
                Thread.sleep(SCAN_INTERVAL_MS);
            } catch (InterruptedException interrupted) {
                return;
            }
        }
    }

    private void syncOnce() throws IOException {
        Map<String, Long> desired = installedGames();
        if (desired == null) {
            return;
        }
        File directory = new File(Environment.getExternalStorageDirectory(), FOLDER);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Cannot create " + directory);
        }
        File placeholder = new File(directory, PLACEHOLDER);
        if (!placeholder.isFile()) {
            writeFile(placeholder, "{\"manager\":\"PocketS\"}\n");
        }
        boolean changed = false;
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                if (!file.isFile() || !file.getName().endsWith(".steam")) {
                    continue;
                }
                Long appId = desired.get(file.getName());
                if (appId == null) {
                    if (file.delete()) {
                        changed = true;
                    }
                    continue;
                }
                String wanted = appId.toString();
                String current = readSmall(file);
                if (!wanted.equals(current == null ? null : current.trim())) {
                    writeFile(file, wanted + "\n");
                    changed = true;
                }
            }
        }
        for (Map.Entry<String, Long> entry : desired.entrySet()) {
            File marker = new File(directory, entry.getKey());
            if (!marker.isFile()) {
                writeFile(marker, entry.getValue() + "\n");
                changed = true;
            }
        }
        if (changed) {
            Log.i(AppConfig.TAG, "Argosy sync: " + desired.size()
                    + " installed Steam games -> " + directory.getAbsolutePath());
        }
    }

    private static void writeFile(File file, String content) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file, false)) {
            output.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readSmall(File file) {
        try (InputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[64];
            int read;
            while (output.size() < 256 && (read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
            return output.toString("UTF-8");
        } catch (IOException error) {
            return null;
        }
    }

    private Map<String, Long> installedGames() {
        List<File> roots = new ArrayList<>();
        File root = Rootfs.root(context);
        File main = new File(root, "root/.local/share/Steam/steamapps");
        if (main.isDirectory()) {
            roots.add(main);
        }
        File libraries = new File(root, "mnt/winnative-lib");
        File[] libraryDirs = libraries.listFiles();
        if (libraryDirs != null) {
            for (File library : libraryDirs) {
                File apps = new File(library, "steamapps");
                if (apps.isDirectory()) {
                    roots.add(apps);
                }
            }
        }
        if (roots.isEmpty()) {
            return null;
        }
        Map<Long, String> titles = new LinkedHashMap<>();
        for (File apps : roots) {
            File[] manifests = apps.listFiles((dir, name) ->
                    name.startsWith("appmanifest_") && name.endsWith(".acf"));
            if (manifests == null) {
                continue;
            }
            Arrays.sort(manifests, (left, right) -> left.getName().compareTo(right.getName()));
            for (File manifest : manifests) {
                InstalledGame game = parseManifest(manifest);
                if (game != null) {
                    titles.put(game.appId, game.title);
                }
            }
        }
        Map<String, Long> desired = new LinkedHashMap<>();
        Set<String> used = new LinkedHashSet<>();
        for (Map.Entry<Long, String> entry : titles.entrySet()) {
            long appId = entry.getKey();
            String base = sanitize(entry.getValue());
            String fileName = base + ".steam";
            if (used.contains(fileName)) {
                fileName = base + " (" + appId + ").steam";
            }
            int suffix = 2;
            while (used.contains(fileName)) {
                fileName = base + " (" + appId + "-" + suffix++ + ").steam";
            }
            used.add(fileName);
            desired.put(fileName, appId);
        }
        return desired;
    }

    private InstalledGame parseManifest(File manifest) {
        try {
            String text = readFile(manifest);
            Matcher appIdMatcher = APP_ID.matcher(text);
            Matcher nameMatcher = NAME.matcher(text);
            Matcher stateMatcher = STATE_FLAGS.matcher(text);
            Matcher dirMatcher = INSTALL_DIR.matcher(text);
            if (!appIdMatcher.find() || !nameMatcher.find() || !stateMatcher.find()) {
                return null;
            }
            long appId = Long.parseLong(appIdMatcher.group(1));
            String name = nameMatcher.group(1).trim();
            long state = Long.parseLong(stateMatcher.group(1));
            String installDir = dirMatcher.find() ? dirMatcher.group(1).trim() : "";
            String lowerDir = installDir.toLowerCase(Locale.ROOT);
            String lowerName = name.toLowerCase(Locale.ROOT);
            if ((state & 4L) == 0L || name.isEmpty() || TOOL_APP_IDS.contains(appId)
                    || lowerDir.startsWith("proton") || lowerDir.contains("steamlinuxruntime")
                    || lowerDir.contains("steam linux runtime") || lowerName.startsWith("proton ")
                    || lowerName.contains("steam linux runtime")) {
                return null;
            }
            return new InstalledGame(appId, name);
        } catch (Throwable error) {
            return null;
        }
    }

    private static String readFile(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String sanitize(String title) {
        String clean = title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        while (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (clean.isEmpty()) {
            clean = "Game";
        }
        if (clean.length() > 90) {
            clean = clean.substring(0, 90).trim();
        }
        return clean;
    }

    private static final class InstalledGame {
        final long appId;
        final String title;

        InstalledGame(long appId, String title) {
            this.appId = appId;
            this.title = title;
        }
    }
}
