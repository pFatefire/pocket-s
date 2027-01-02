package com.fatefire.pockets;

final class AppConfig {
    static final String TAG = "PocketS";
    static final String VERSION = "0.1.0-beta";
    static final int VERSION_CODE = 103;

    static final String RUNTIME_ARCHIVE_URL =
            "https://github.com/pFatefire/pocket-s/releases/download/runtime-202609201900/linuxfs.tar.zst";
    static final String RUNTIME_ARCHIVE_SHA256 =
            "95a8084480af7a7e837ec20ec3edc4b04d5e1394c29aee74dc296a961a0ad1d8";
    static final long RUNTIME_ARCHIVE_SIZE = 1_046_711_584L;
    static final long RUNTIME_UNPACKED_SIZE = 4_214_667_423L;
    static final String RUNTIME_VERSION = "202609201900";

    static final String RUNTIME_DIR = "linuxfs";
    static final String STAGING_DIR = "linuxfs.staging";
    static final String DRIVER_ID = "wn-turnip";

    static final int DISPLAY_WIDTH = 1920;
    static final int DISPLAY_HEIGHT = 1080;
    /** Fixed coordinate space accepted by WaylandCompositor.nativeSendTouch. */
    static final int INPUT_WIDTH = 1920;
    static final int INPUT_HEIGHT = 1080;
    /** Internal scale for the software-Vulkan fallback; the compositor upscales to the panel. */
    static final float SOFT_RENDER_SCALE = 0.25f;
    /** The session (Steam UI and games) renders at about 720p; the compositor upscales to the panel. */
    static final int GAME_RENDER_HEIGHT = 720;
    static final int TARGET_FPS = 60;

    /** Aspect-correct 720p-class session size for a given physical surface. */
    static int[] gameRenderSize(int surfaceWidth, int surfaceHeight) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0
                || surfaceHeight <= GAME_RENDER_HEIGHT
                || surfaceWidth <= surfaceHeight) {
            return new int[]{surfaceWidth, surfaceHeight};
        }
        int height = GAME_RENDER_HEIGHT;
        int width = Math.round(surfaceWidth * (float) height / surfaceHeight);
        width = Math.max(8, ((width + 4) / 8) * 8);
        width = Math.min(width, surfaceWidth);
        return new int[]{width, height};
    }
    /**
     * Extra arguments for the browser steamwebhelper only. Kept out of the
     * client's argv so the stock file verification never sees a modified
     * binary. The preload hook merges feature lists with the client's own.
     */
    static final String WEBHELPER_ARGS =
            "--no-zygote -AudioServiceOutOfProcess --use-gl=angle --use-angle=vulkan "
            + "+Vulkan +VulkanFromANGLE +DefaultANGLEVulkan "
            + "+PurgeOldCacheEntriesOnTimer +PruneOldTransferCacheEntries "
            + "+ReclaimPrepaintTilesWhenIdle +ReclaimOldPrepaintTiles "
            + "+ReclaimResourcesDelayedFlushInBackground";

    static final String SESSION_LOG = "logs/linux-session.log";
    /** Cap for the guest session log; trimmed in place by SteamSession. */
    static final long SESSION_LOG_LIMIT = 32L * 1024L * 1024L;
    static final String RUNTIME_READY_MARKER = ".pocket-s-runtime";

    private AppConfig() {}
}
