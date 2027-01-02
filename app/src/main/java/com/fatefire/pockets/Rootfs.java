package com.fatefire.pockets;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

final class Rootfs {
    static final class Driver {
        final String path;
        final String libraryName;

        Driver(String path, String libraryName) {
            this.path = path;
            this.libraryName = libraryName;
        }
    }

    private static final String KGSL_DEVICE = "/dev/kgsl-3d0";
    private static volatile boolean stockProtonWatcherStarted;

    private Rootfs() {}

    static File root(Context context) {
        return new File(context.getFilesDir(), AppConfig.RUNTIME_DIR);
    }

    static File runtimeDir(Context context) {
        return new File(context.getFilesDir(), ".wayland-rt");
    }

    static File logFile(Context context) {
        return new File(context.getFilesDir(), AppConfig.SESSION_LOG);
    }

    static void prepareStart(Context context, GpuProfile gpu) throws Exception {
        File root = root(context);
        File runtimeDir = runtimeDir(context);
        if (!runtimeDir.isDirectory() && !runtimeDir.mkdirs()) {
            throw new IOException("Cannot create " + runtimeDir);
        }
        File logs = logFile(context).getParentFile();
        if (logs != null && !logs.isDirectory() && !logs.mkdirs()) {
            throw new IOException("Cannot create " + logs);
        }
        new File(context.getCacheDir(), "shm").mkdirs();
        clearDirectory(new File(context.getCacheDir(), "shm"));
        writeAccounts(root);
        writeMachineId(root);
        writeResolver(context, root);
        writeNetworkLink(context, root);
        writeFakeProc(root);
        writePreload(root);
        copyAssetIfPresent(context.getAssets(), "wayland/keymap.xkb", new File(runtimeDir, "keymap.xkb"));
        patchStockProtonRuntime(context, root);
        startStockProtonWatcher(context, root);
        Log.i(AppConfig.TAG, "Rootfs prepared for " + gpu.kind);
    }

    /**
     * Stock ARM64 Proton tools require SteamLinuxRuntime_4-arm64. Its
     * pressure-vessel/bwrap launcher cannot create namespaces inside proot, so
     * those Steam entries fail before Proton starts. Replace the runtime's
     * entry point with a small shim which sends a Proton command directly to
     * WinNative's ARM64 Proton launcher; other runtime commands still go to
     * the saved original entry point.
     */
    private static void patchStockProtonRuntime(Context context, File root) {
        File runtime = new File(root,
                "root/.local/share/Steam/steamapps/common/SteamLinuxRuntime_4-arm64");
        File entry = new File(runtime, "_v2-entry-point");
        if (!entry.isFile()) {
            return;
        }
        try {
            String current = new String(Files.readAllBytes(entry.toPath()), StandardCharsets.UTF_8);
            if (current.contains("WINNATIVE_STOCK_PROTON_SHIM")) {
                return;
            }
            File original = new File(runtime, "_v2-entry-point.winnative-original");
            Files.copy(entry.toPath(), original.toPath(), StandardCopyOption.REPLACE_EXISTING);
            try {
                Os.chmod(original.getAbsolutePath(), 0755);
            } catch (ErrnoException ignored) {
            }
            File staged = new File(runtime, "_v2-entry-point.winnative-staged");
            try (InputStream input = context.getAssets().open(
                    "rootfs-overlay/usr/local/bin/steamlinuxruntime-proton-shim");
                 OutputStream output = new FileOutputStream(staged)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                }
            }
            try {
                Os.chmod(staged.getAbsolutePath(), 0755);
            } catch (ErrnoException ignored) {
            }
            Files.move(staged.toPath(), entry.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Log.i(AppConfig.TAG, "Installed stock ARM64 Proton runtime shim");
        } catch (Throwable error) {
            Log.w(AppConfig.TAG, "Cannot install stock ARM64 Proton runtime shim", error);
        }
    }

    /**
     * Steam can download or update SteamLinuxRuntime_4-arm64 after the app
     * session has started. Re-check periodically so stock Proton entries work
     * without requiring another app restart.
     */
    private static void startStockProtonWatcher(Context context, File root) {
        if (stockProtonWatcherStarted) {
            return;
        }
        stockProtonWatcherStarted = true;
        Context appContext = context.getApplicationContext();
        Thread watcher = new Thread(() -> {
            while (true) {
                patchStockProtonRuntime(appContext, root);
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException error) {
                    return;
                }
            }
        }, "stock-proton-shim");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void writeAccounts(File root) throws IOException {
        int uid = Process.myUid();
        writeText(new File(root, "etc/passwd"),
                "root:x:" + uid + ":" + uid + ":root:/root:/bin/bash\n");
        writeText(new File(root, "etc/group"), "root:x:" + uid + ":\n");
    }

    private static void writeMachineId(File root) throws IOException {
        File file = new File(root, "etc/machine-id");
        if (file.isFile() && file.length() >= 32) {
            return;
        }
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder id = new StringBuilder();
        for (byte value : bytes) {
            id.append(String.format(Locale.ROOT, "%02x", value));
        }
        writeText(file, id + "\n");
    }

    private static void writeResolver(Context context, File root) throws IOException {
        List<String> servers = new ArrayList<>();
        try {
            ConnectivityManager connectivity = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = connectivity != null ? connectivity.getActiveNetwork() : null;
            LinkProperties properties = active != null && connectivity != null
                    ? connectivity.getLinkProperties(active) : null;
            if (properties != null) {
                List<InetAddress> addresses = new ArrayList<>(properties.getDnsServers());
                addresses.sort(Comparator.comparingInt(address -> address instanceof Inet4Address ? 0 : 1));
                for (InetAddress address : addresses) {
                    if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress()) {
                        continue;
                    }
                    String value = address.getHostAddress();
                    if (value != null) {
                        value = value.substring(0, value.indexOf('%') >= 0 ? value.indexOf('%') : value.length());
                        if (!servers.contains(value)) {
                            servers.add(value);
                        }
                    }
                }
            }
        } catch (Exception error) {
            Log.w(AppConfig.TAG, "DNS lookup from Android failed", error);
        }
        if (servers.isEmpty()) {
            servers.add("8.8.8.8");
            servers.add("1.1.1.1");
        }
        StringBuilder resolver = new StringBuilder();
        for (int i = 0; i < Math.min(3, servers.size()); i++) {
            resolver.append("nameserver ").append(servers.get(i)).append('\n');
        }
        resolver.append("options edns0 timeout:2 attempts:2\n");
        writeText(new File(root, "etc/resolv.conf"), resolver.toString());
    }

    private static void writeNetworkLink(Context context, File root) throws IOException {
        LinkProperties properties = null;
        try {
            ConnectivityManager connectivity = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = connectivity != null ? connectivity.getActiveNetwork() : null;
            if (active != null && connectivity != null) {
                properties = connectivity.getLinkProperties(active);
            }
        } catch (Exception error) {
            Log.w(AppConfig.TAG, "link lookup from Android failed", error);
        }
        String interfaceName = properties != null ? properties.getInterfaceName() : null;
        List<String> addresses = new ArrayList<>();
        List<String> gateways = new ArrayList<>();
        int mtu = 1500;
        if (properties != null) {
            if (properties.getMtu() > 0) {
                mtu = properties.getMtu();
            }
            for (LinkAddress address : properties.getLinkAddresses()) {
                InetAddress inet = address.getAddress();
                String value = inet != null ? inet.getHostAddress() : null;
                if (value != null) {
                    int percent = value.indexOf('%');
                    addresses.add((percent >= 0 ? value.substring(0, percent) : value) + " " + address.getPrefixLength());
                }
            }
            for (RouteInfo route : properties.getRoutes()) {
                if (!route.isDefaultRoute()) {
                    continue;
                }
                InetAddress gateway = route.getGateway();
                if (gateway == null || gateway.isAnyLocalAddress()) {
                    continue;
                }
                String value = gateway.getHostAddress();
                if (value != null) {
                    int percent = value.indexOf('%');
                    gateways.add(percent >= 0 ? value.substring(0, percent) : value);
                }
            }
        }
        if (interfaceName == null || interfaceName.isEmpty() || addresses.isEmpty()) {
            interfaceName = "eth0";
            addresses.clear();
            addresses.add("10.0.0.2 24");
            gateways.clear();
        }
        StringBuilder link = new StringBuilder();
        link.append("if ").append(interfaceName).append(" 2 ").append(mtu).append('\n');
        link.append("mac 02:00:00:00:00:01\n");
        for (String address : addresses) {
            link.append("addr ").append(address).append('\n');
        }
        for (String gateway : gateways) {
            link.append("gw ").append(gateway).append('\n');
        }
        writeText(new File(root, "etc/winnative-net"), link.toString());
    }

    private static void writeFakeProc(File root) throws IOException {
        File dir = new File(root, "etc/winnative/proc");
        writeIfMissing(new File(dir, "pci_devices"), "");
        writeIfMissing(new File(dir, "file_max"), "1048576\n");
        new File(root, "etc/winnative/empty").mkdirs();
    }

    private static void writePreload(File root) throws IOException {
        writeText(new File(root, "etc/ld.so.preload"),
                "/usr/local/lib/libwnwebhelper.so\n/usr/local/lib/libwnsession.so\n/usr/local/lib/libwninput.so\n");
    }

    private static void writeIfMissing(File file, String content) throws IOException {
        if (!file.exists()) {
            writeText(file, content);
        }
    }

    private static void writeText(File file, String content) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create " + parent);
        }
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static void copyAssetIfPresent(AssetManager assets, String name, File target) {
        try (InputStream input = assets.open(name);
             OutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
        } catch (IOException ignored) {
        }
    }

    static void clearDirectory(File directory) {
        if (directory == null || !directory.isDirectory()) {
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(directory.toPath())) {
            for (Path child : children) {
                try {
                    Provisioner.deleteTree(child.toFile());
                } catch (IOException error) {
                    Log.w(AppConfig.TAG, "cannot remove " + child, error);
                }
            }
        } catch (IOException error) {
            Log.w(AppConfig.TAG, "cannot clear " + directory, error);
        }
    }

    static Driver compositorDriver(Context context, GpuProfile gpu) throws Exception {
        if (!gpu.isAdreno()) {
            return new Driver(null, null);
        }
        File dir = new File(new File(context.getFilesDir(), "contents/adrenotools"), AppConfig.DRIVER_ID);
        File meta = new File(dir, "meta.json");
        String libraryName = "libvulkan_freedreno.so";
        if (meta.isFile()) {
            String text = new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8);
            String parsed = new JSONObject(text).optString("libraryName", "");
            if (!parsed.isEmpty()) {
                libraryName = parsed;
            }
        }
        return new Driver(dir.getAbsolutePath() + "/", libraryName);
    }

    private static String findVulkanIcd(File root, boolean software) {
        File directory = new File(root, "usr/share/vulkan/icd.d");
        File[] files = directory.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null || files.length == 0) {
            return null;
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        if (software) {
            for (File file : files) {
                String name = file.getName().toLowerCase(Locale.ROOT);
                if (name.contains("panfrost_kbase")) {
                    return "/usr/share/vulkan/icd.d/" + file.getName();
                }
            }
        }
        for (File file : files) {
            String name = file.getName().toLowerCase(Locale.ROOT);
            String wanted = software ? "lvp" : "freedreno";
            if (name.contains(wanted)) {
                return "/usr/share/vulkan/icd.d/" + file.getName();
            }
        }
        return null;
    }

    static List<String> binds(Context context, GpuProfile gpu) throws IOException {
        File root = root(context);
        File files = context.getFilesDir();
        File cache = context.getCacheDir();
        List<String> binds = new ArrayList<>();
        binds.add("/dev");
        binds.add("/proc");
        binds.add("/sys");
        binds.add("/dev/urandom:/dev/random");
        binds.add("/proc/self/fd:/dev/fd");
        binds.add("/proc/self/fd/0:/dev/stdin");
        binds.add("/proc/self/fd/1:/dev/stdout");
        binds.add("/proc/self/fd/2:/dev/stderr");
        binds.add(new File(root, "etc/winnative/empty").getAbsolutePath() + ":/sys/fs/selinux");
        binds.add(files.getAbsolutePath());
        binds.add(cache.getAbsolutePath());
        binds.add(runtimeDir(context).getAbsolutePath());
        File shm = new File(cache, "shm");
        shm.mkdirs();
        binds.add(shm.getAbsolutePath() + ":/dev/shm");
        addFakeProcBinds(root, binds);
        if (gpu.isAdreno()) {
            addGpuBinds(context, binds);
        }
        File fakeInput = new File(root, "dev/input");
        if (!fakeInput.isDirectory() && !fakeInput.mkdirs()) {
            throw new IOException("Cannot create " + fakeInput);
        }
        binds.add(fakeInput.getAbsolutePath() + ":/dev/input");
        return binds;
    }

    private static void addFakeProcBinds(File root, List<String> binds) {
        File fakeProc = new File(root, "etc/winnative/proc");
        String[][] procFiles = {
                {"stat", "/proc/stat"},
                {"version", "/proc/version"},
                {"loadavg", "/proc/loadavg"},
                {"uptime", "/proc/uptime"},
                {"vmstat", "/proc/vmstat"},
                {"pci_devices", "/proc/bus/pci/devices"},
                {"file_max", "/proc/sys/fs/file-max"},
                {"cap_last_cap", "/proc/sys/kernel/cap_last_cap"},
                {"overflowuid", "/proc/sys/kernel/overflowuid"},
                {"overflowgid", "/proc/sys/kernel/overflowgid"},
        };
        for (String[] entry : procFiles) {
            File fake = new File(fakeProc, entry[0]);
            if (fake.isFile() && !new File(entry[1]).canRead()) {
                binds.add(fake.getAbsolutePath() + ":" + entry[1]);
            }
        }
    }

    private static void addGpuBinds(Context context, List<String> binds) throws IOException {
        StructStat stat;
        try {
            stat = Os.stat(KGSL_DEVICE);
        } catch (ErrnoException error) {
            Log.w(AppConfig.TAG, "KGSL device is not visible", error);
            return;
        }
        long dev = stat.st_rdev;
        long major = ((dev >> 8) & 0xfff) | ((dev >> 32) & ~0xfffL);
        long minor = (dev & 0xff) | ((dev >> 12) & ~0xffL);
        String node = "renderD" + minor;
        File base = new File(context.getCacheDir(), "drm");
        File dri = new File(base, "dri");
        File device = new File(base, "sys/" + major + ":" + minor + "/device");
        File drm = new File(device, "drm/" + node);
        if ((!dri.isDirectory() && !dri.mkdirs()) || (!drm.isDirectory() && !drm.mkdirs())) {
            throw new IOException("Cannot prepare GPU directories");
        }
        new File(dri, node).createNewFile();
        Files.write(new File(drm, "dev").toPath(), (major + ":" + minor + "\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(device, "uevent").toPath(),
                "DRIVER=kgsl-3d0\nMODALIAS=platform:kgsl-3d0\n".getBytes(StandardCharsets.UTF_8));
        File subsystem = new File(device, "subsystem");
        if (!Files.isSymbolicLink(subsystem.toPath()) && !subsystem.exists()) {
            try {
                Os.symlink("/sys/bus/platform", subsystem.getAbsolutePath());
            } catch (ErrnoException error) {
                Log.w(AppConfig.TAG, "cannot link GPU subsystem", error);
            }
        }
        binds.add(new File(base, "sys").getAbsolutePath() + ":/sys/dev/char");
        binds.add(dri.getAbsolutePath() + ":/dev/dri");
        binds.add(KGSL_DEVICE + ":/dev/dri/" + node);
    }

    static WorkerProcess launchSteam(Context context, GpuProfile gpu, File logFile,
                                     int displayWidth, int displayHeight,
                                     String pulseServer, long launchAppId) throws IOException {
        File root = root(context);
        File runtimeDir = runtimeDir(context);
        List<String> command = new ArrayList<>();
        command.add(new File(context.getApplicationInfo().nativeLibraryDir, "libproot.so").getAbsolutePath());
        command.add("--kill-on-exit");
        if (!gpu.isAdreno()) {
            // Xwayland only honors -nolock (no Android-denied link for the X lock) for uid 0.
            command.add("-0");
        }
        command.add("-r");
        command.add(root.getAbsolutePath());
        command.add("-w");
        command.add("/root");
        for (String bind : binds(context, gpu)) {
            command.add("-b");
            command.add(bind);
        }

        List<String> guest = new ArrayList<>();
        guest.add("/usr/bin/env");
        guest.add("-i");
        guest.add("HOME=/root");
        guest.add("USER=root");
        guest.add("PATH=/usr/local/bin:/usr/bin:/bin");
        guest.add("TERM=xterm-256color");
        guest.add("LANG=C.UTF-8");
        guest.add("TZ=" + TimeZone.getDefault().getID());
        guest.add("XDG_RUNTIME_DIR=" + runtimeDir.getAbsolutePath());
        guest.add("XDG_SESSION_TYPE=wayland");
        guest.add("WAYLAND_DISPLAY=wayland-0");
        guest.add("GAMESCOPE_FORCE_GENERAL_QUEUE=1");
        guest.add("SDL_JOYSTICK_DISABLE_UDEV=1");
        guest.add("SDL_HIDAPI_JOYSTICK_DISABLE_UDEV=1");
        guest.add("SDL_JOYSTICK_HIDAPI=0");
        File fakeInput = new File(root, "dev/input");
        if (!fakeInput.isDirectory() && !fakeInput.mkdirs()) {
            throw new IOException("Cannot create " + fakeInput);
        }
        FakeInputWriter.prepareRingSlots(fakeInput, 1);
        String inputRings = FakeInputWriter.getRingEnv(fakeInput);
        if (!inputRings.isEmpty()) {
            guest.add("FAKE_EVDEV_MEMFD_PATHS=" + inputRings);
        }
        guest.add("FAKE_EVDEV_DIR=" + fakeInput.getAbsolutePath());
        guest.add("FAKE_EVDEV_VIBRATION=1");
        // Keeps Steam itself on the generic Xbox-style identity while giving
        // game processes the Valve pad identity and ABS_Z/RZ trigger axes.
        guest.add("FAKE_EVDEV_STEAM_VIRTUAL=1");
        guest.add("MESA_DISK_CACHE_DATABASE=1");
        guest.add("GLIBC_TUNABLES=glibc.pthread.rseq=0:glibc.malloc.top_pad=16777216");
        guest.add("PROTON_USE_XALIA=0");
        if (pulseServer != null) {
            guest.add("PULSE_SERVER=" + pulseServer);
            guest.add("PULSE_LATENCY_MSEC=40");
        }
        String icd = findVulkanIcd(root, !gpu.isAdreno());
        if (icd != null) {
            guest.add("VK_ICD_FILENAMES=" + icd);
        }
        boolean panvk = !gpu.isAdreno() && icd != null
                && icd.contains("panfrost_kbase");
        if (gpu.isAdreno()) {
            guest.add("MESA_LOADER_DRIVER_OVERRIDE=zink");
            guest.add("GALLIUM_DRIVER=zink");
            guest.add("LIBGL_KOPPER_DRI2=true");
        } else if (panvk) {
            guest.add("PANVK_KBASE_DEVICE=/dev/mali0");
            guest.add("PAN_KMOD_RESTRICT_TO_BACKENDS=kbase");
            guest.add("PANVK_KBASE_WSI_NATIVE=0");
            guest.add("PANVK_KBASE_WSI_SW=1");
            guest.add("PANVK_KBASE_MTK_PROFILE=off");
            guest.add("POCKETS_STEAM_CPUS=4-7");
            // GL stays on llvmpipe: Zink in Steam's environment broke CEF's GPU
            // process in the direct Xwayland tests. CEF uses ANGLE Vulkan.
            guest.add("MESA_LOADER_DRIVER_OVERRIDE=swrast");
            guest.add("GALLIUM_DRIVER=llvmpipe");
            guest.add("LIBGL_ALWAYS_SOFTWARE=1");
        } else {
            guest.add("MESA_LOADER_DRIVER_OVERRIDE=swrast");
            guest.add("GALLIUM_DRIVER=llvmpipe");
            guest.add("LIBGL_ALWAYS_SOFTWARE=1");
        }
        guest.add("WN_WIDTH=" + displayWidth);
        guest.add("WN_HEIGHT=" + displayHeight);
        guest.add("WN_FPS=" + AppConfig.TARGET_FPS);
        guest.add("WN_REFRESH=60");
        guest.add("WN_WEBHELPER_ARGS=" + AppConfig.WEBHELPER_ARGS);
        guest.add("WN_LOG=" + logFile.getAbsolutePath());
        if (gpu.isAdreno()) {
            guest.add("/usr/local/bin/winnative-session");
            guest.add("steam");
        } else {
            guest.add("/usr/local/bin/pockets-soft-session");
        }
        command.addAll(guest);
        if (launchAppId > 0) {
            command.add("steam://rungameid/" + launchAppId);
        }

        Log.i(AppConfig.TAG, "Starting Linux session with " + command.size() + " arguments");
        WorkerProcess worker = new WorkerProcess.Builder(command)
                .workingDirectory(root)
                .logFile(logFile)
                .slot(1)
                .environment("PROOT_LOADER",
                        new File(context.getApplicationInfo().nativeLibraryDir, "libproot-loader.so").getAbsolutePath())
                .environment("PROOT_TMP_DIR", context.getCacheDir().getAbsolutePath())
                .start(context);
        try {
            worker.awaitPid(15, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            worker.close();
            throw new IOException("Interrupted while starting the Linux session worker", error);
        } catch (java.util.concurrent.TimeoutException error) {
            worker.close();
            throw new IOException("Linux session worker did not start in time", error);
        }
        return worker;
    }
}
