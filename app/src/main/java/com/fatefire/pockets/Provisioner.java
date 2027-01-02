package com.fatefire.pockets;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.StatFs;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import com.github.luben.zstd.ZstdInputStream;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class Provisioner {
    interface Listener {
        void progress(String phase, String item, long done, long total);
    }

    private static final long SPACE_MARGIN = 512L * 1024 * 1024;
    private static volatile HttpURLConnection activeConnection;

    private Provisioner() {}

    static void cancel() {
        HttpURLConnection connection = activeConnection;
        if (connection != null) {
            connection.disconnect();
        }
    }

    private static void checkCancelled() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Operation cancelled");
        }
    }

    static synchronized void ensureInstalled(Context context, Listener listener) throws Exception {
        File files = context.getFilesDir();
        File root = new File(files, AppConfig.RUNTIME_DIR);
        File marker = new File(root, AppConfig.RUNTIME_READY_MARKER);
        boolean ready = marker.isFile()
                && new File(root, "usr/local/bin/winnative-session").isFile()
                && new File(root, "usr/local/bin/gamescope").isFile();
        if (!ready) {
            installRuntime(context, root, marker, listener);
        }
        syncOverlay(context, root);
        if (new File("/dev/kgsl-3d0").exists()) {
            installDriver(context, listener);
        }
    }

    private static void installRuntime(Context context, File root, File marker, Listener listener) throws Exception {
        File files = context.getFilesDir();
        long available = new StatFs(files.getPath()).getAvailableBytes();
        long needed = AppConfig.RUNTIME_ARCHIVE_SIZE + AppConfig.RUNTIME_UNPACKED_SIZE + SPACE_MARGIN;
        if (available < needed) {
            throw new IOException(String.format(Locale.ROOT,
                    "Not enough space: need %.1f GB, free %.1f GB",
                    needed / 1073741824.0, available / 1073741824.0));
        }

        File downloads = new File(files, "downloads");
        if (!downloads.isDirectory() && !downloads.mkdirs()) {
            throw new IOException("Cannot create " + downloads);
        }
        File archive = new File(downloads, "linuxfs.tar.zst");
        if (!archive.isFile() || !sha256(archive, listener).equalsIgnoreCase(AppConfig.RUNTIME_ARCHIVE_SHA256)) {
            downloadRuntime(archive, listener);
            if (!sha256(archive, listener).equalsIgnoreCase(AppConfig.RUNTIME_ARCHIVE_SHA256)) {
                throw new IOException("linuxfs checksum mismatch");
            }
        }

        File staging = new File(files, AppConfig.STAGING_DIR);
        deleteTree(staging);
        if (!staging.mkdirs()) {
            throw new IOException("Cannot create " + staging);
        }
        listener.progress("Extracting", "linuxfs.tar.zst", 0, AppConfig.RUNTIME_UNPACKED_SIZE);
        extractTarZstd(archive, staging, listener);
        marker.delete();
        deleteTree(root);
        if (!staging.renameTo(root)) {
            throw new IOException("Cannot move Linux runtime to " + root);
        }
        marker = new File(root, AppConfig.RUNTIME_READY_MARKER);
        Files.write(marker.toPath(), (AppConfig.RUNTIME_VERSION + "\n").getBytes(StandardCharsets.UTF_8));
        archive.delete();
        Log.i(AppConfig.TAG, "Linux runtime installed at " + root);
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(120_000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "PocketS/0.1");
        connection.setRequestProperty("Accept-Encoding", "identity");
        return connection;
    }

    private static void downloadRuntime(File archive, Listener listener) throws Exception {
        File part = new File(archive.getPath() + ".part");
        Exception last = null;
        for (int attempt = 1; attempt <= 8; attempt++) {
            try {
                checkCancelled();
                long existing = part.isFile() ? part.length() : 0;
                HttpURLConnection connection = open(AppConfig.RUNTIME_ARCHIVE_URL);
                activeConnection = connection;
                if (existing > 0) {
                    connection.setRequestProperty("Range", "bytes=" + existing + "-");
                }
                int code = connection.getResponseCode();
                if (code == 416 && part.length() == AppConfig.RUNTIME_ARCHIVE_SIZE) {
                    break;
                }
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException("HTTP " + code + " while downloading linuxfs");
                }
                boolean append = existing > 0 && code == HttpURLConnection.HTTP_PARTIAL;
                if (!append) {
                    existing = 0;
                }
                try (InputStream input = connection.getInputStream();
                     OutputStream output = new FileOutputStream(part, append)) {
                    byte[] buffer = new byte[256 * 1024];
                    long lastReport = 0;
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        checkCancelled();
                        output.write(buffer, 0, read);
                        existing += read;
                        long now = System.currentTimeMillis();
                        if (now - lastReport > 400) {
                            lastReport = now;
                            listener.progress("Downloading linuxfs", archive.getName(),
                                    existing, AppConfig.RUNTIME_ARCHIVE_SIZE);
                        }
                    }
                } finally {
                    activeConnection = null;
                    connection.disconnect();
                }
                if (part.length() == AppConfig.RUNTIME_ARCHIVE_SIZE) {
                    break;
                }
                throw new IOException("Download interrupted at " + part.length() + " bytes");
            } catch (Exception error) {
                last = error;
                Log.w(AppConfig.TAG, "runtime download attempt " + attempt + " failed", error);
                if (attempt < 8) {
                    listener.progress("Download failed, retry " + (attempt + 1) + "/8",
                            error.getClass().getSimpleName() + ": " + error.getMessage(),
                            part.isFile() ? part.length() : 0, AppConfig.RUNTIME_ARCHIVE_SIZE);
                }
                Thread.sleep(Math.min(10_000L, attempt * 1_500L));
            }
        }
        if (last != null && part.length() != AppConfig.RUNTIME_ARCHIVE_SIZE) {
            throw last;
        }
        if (archive.exists()) {
            archive.delete();
        }
        if (!part.renameTo(archive)) {
            throw new IOException("Cannot finish linuxfs download");
        }
    }

    private static void extractTarZstd(File archive, File staging, Listener listener) throws Exception {
        String stagingPrefix = staging.getCanonicalPath() + File.separator;
        long done = 0;
        long lastReport = 0;
        try (InputStream file = new BufferedInputStream(new FileInputStream(archive), 256 * 1024);
             ZstdInputStream zstd = new ZstdInputStream(file);
             TarArchiveInputStream tar = new TarArchiveInputStream(zstd, 256 * 1024)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextTarEntry()) != null) {
                if (entry.isPaxHeader() || entry.isGlobalPaxHeader()) {
                    continue;
                }
                checkCancelled();
                String name = entry.getName();
                if (name == null || name.isEmpty() || name.equals(".") || name.equals("./")) {
                    continue;
                }
                while (name.startsWith("./")) {
                    name = name.substring(2);
                }
                File target = new File(staging, name);
                String canonical = target.getCanonicalPath();
                if (!canonical.startsWith(stagingPrefix)) {
                    throw new IOException("Unsafe path in linuxfs: " + name);
                }
                if (entry.isDirectory()) {
                    if (!target.isDirectory() && !target.mkdirs()) {
                        throw new IOException("Cannot create " + target);
                    }
                    chmod(target, entry.getMode() == 0 ? 0755 : entry.getMode());
                } else if (entry.isSymbolicLink()) {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        throw new IOException("Cannot create " + parent);
                    }
                    if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                        Files.delete(target.toPath());
                    }
                    Os.symlink(entry.getLinkName(), target.getAbsolutePath());
                } else if (entry.isLink()) {
                    File source = new File(staging, entry.getLinkName());
                    String sourceCanonical = source.getCanonicalPath();
                    if (!sourceCanonical.startsWith(stagingPrefix) || !source.isFile()) {
                        throw new IOException("Invalid hard link " + entry.getLinkName());
                    }
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        throw new IOException("Cannot create " + parent);
                    }
                    if (target.exists()) {
                        Files.delete(target.toPath());
                    }
                    // Android refuses link(2) inside app data (EACCES), so hard links become copies.
                    Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    chmod(target, entry.getMode() == 0 ? 0644 : entry.getMode());
                } else if (entry.isFile()) {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        throw new IOException("Cannot create " + parent);
                    }
                    if (target.exists()) {
                        Files.delete(target.toPath());
                    }
                    long remaining = entry.getSize();
                    try (OutputStream output = new FileOutputStream(target)) {
                        byte[] buffer = new byte[128 * 1024];
                        while (remaining > 0) {
                            checkCancelled();
                            int want = (int) Math.min(buffer.length, remaining);
                            int read = tar.read(buffer, 0, want);
                            if (read < 0) {
                                throw new IOException("Archive truncated at " + name);
                            }
                            output.write(buffer, 0, read);
                            remaining -= read;
                            done += read;
                            long now = System.currentTimeMillis();
                            if (now - lastReport > 400) {
                                lastReport = now;
                                listener.progress("Extracting", name, done,
                                        AppConfig.RUNTIME_UNPACKED_SIZE);
                            }
                        }
                    }
                    chmod(target, entry.getMode() == 0 ? 0644 : entry.getMode());
                    target.setLastModified(entry.getModTime().getTime());
                }
            }
        }
        listener.progress("Extracting", "linuxfs.tar.zst",
                AppConfig.RUNTIME_UNPACKED_SIZE, AppConfig.RUNTIME_UNPACKED_SIZE);
    }

    private static void syncOverlay(Context context, File root) throws Exception {
        AssetManager assets = context.getAssets();
        copyAssetTree(assets, "rootfs-overlay", "", root);
        if (!GpuProfile.detect().isAdreno()) {
            copyAssetTree(assets, "soft-overlay", "", root);
        }
        installFile(assets, "session/pockets-soft-session",
                new File(root, "usr/local/bin/pockets-soft-session"), 0755);
    }

    static void installFile(AssetManager assets, String assetName, File target, int mode) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create " + parent);
        }
        File staged = new File(parent, target.getName() + ".staged");
        try (InputStream input = assets.open(assetName);
             OutputStream output = new FileOutputStream(staged)) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                checkCancelled();
                output.write(buffer, 0, read);
            }
        }
        if (!chmod(staged, mode) || (!target.delete() && target.exists()) || !staged.renameTo(target)) {
            staged.delete();
            throw new IOException("Cannot install " + target);
        }
    }

    private static void copyAssetTree(AssetManager assets, String assetRoot, String relative, File root) throws Exception {
        String[] children = assets.list(relative.isEmpty() ? assetRoot : assetRoot + "/" + relative);
        if (children == null || children.length == 0) {
            String assetPath = assetRoot + "/" + relative;
            boolean xz = relative.endsWith(".xz");
            String targetRelative = xz ? relative.substring(0, relative.length() - 3) : relative;
            File target = new File(root, targetRelative);
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Cannot create " + parent);
            }
            File staged = new File(parent, target.getName() + ".staged");
            try (InputStream raw = assets.open(assetPath);
                 InputStream decoded = xz ? new XZInputStream(raw, 1024 * 1024) : raw;
                 OutputStream output = new FileOutputStream(staged)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = decoded.read(buffer)) != -1) {
                    checkCancelled();
                    output.write(buffer, 0, read);
                }
            }
            boolean executable = targetRelative.startsWith("usr/local/bin/");
            if (!chmod(staged, executable ? 0755 : 0644) || (!target.delete() && target.exists())
                    || !staged.renameTo(target)) {
                staged.delete();
                    throw new IOException("Cannot update " + target);
            }
            return;
        }
        for (String child : children) {
            String childRelative = relative.isEmpty() ? child : relative + "/" + child;
            copyAssetTree(assets, assetRoot, childRelative, root);
        }
    }

    private static void installDriver(Context context, Listener listener) throws IOException {
        File target = new File(new File(context.getFilesDir(), "contents/adrenotools"), AppConfig.DRIVER_ID);
        if (new File(target, "libvulkan_freedreno.so").isFile() && new File(target, "meta.json").isFile()) {
            return;
        }
        deleteTree(target);
        if (!target.mkdirs()) {
            throw new IOException("Cannot create " + target);
        }
        try (ZipInputStream zip = new ZipInputStream(context.getAssets().open("wn-turnip.zip"))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (name.contains("..") || name.startsWith("/")) {
                    throw new IOException("Unsafe path in wn-turnip: " + name);
                }
                File out = new File(target, name);
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("Cannot create " + parent);
                }
                try (OutputStream output = new FileOutputStream(out)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        output.write(buffer, 0, read);
                    }
                }
                if (name.endsWith(".so")) {
                    chmod(out, 0755);
                }
            }
        }
        // The driver install has no byte progress; a 1/1 byte report would be
        // formatted as "0 KB / 0 KB" by StatusOverlay.
        listener.progress("Display driver installed", "wn-turnip", 0, 0);
    }

    private static boolean chmod(File file, int mode) {
        try {
            Os.chmod(file.getAbsolutePath(), mode & 0777);
            return true;
        } catch (Exception error) {
            Log.w(AppConfig.TAG, "chmod failed for " + file, error);
            return false;
        }
    }

    static void deleteTree(File file) throws IOException {
        Path path = file.toPath();
        StructStat stat;
        try {
            stat = Os.lstat(file.getAbsolutePath());
        } catch (Exception missing) {
            return;
        }
        if (OsConstants.S_ISLNK(stat.st_mode) || !OsConstants.S_ISDIR(stat.st_mode)) {
            Files.deleteIfExists(path);
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
            for (Path child : children) {
                deleteTree(child.toFile());
            }
        }
        Files.deleteIfExists(path);
    }

    static String sha256(File file, Listener listener) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = file.length();
        long done = 0;
        long lastReport = 0;
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
                done += read;
                if (listener != null) {
                    long now = System.currentTimeMillis();
                    if (now - lastReport > 400) {
                        lastReport = now;
                        listener.progress("SHA-256 check", file.getName(), done, total);
                    }
                }
            }
        }
        if (listener != null) {
            listener.progress("SHA-256 check", file.getName(), total, total);
        }
        StringBuilder text = new StringBuilder();
        for (byte value : digest.digest()) {
            text.append(String.format(Locale.ROOT, "%02x", value));
        }
        return text.toString();
    }

}
