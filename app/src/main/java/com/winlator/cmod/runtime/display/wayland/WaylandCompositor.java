package com.winlator.cmod.runtime.display.wayland;

import android.util.Log;
import android.view.Surface;

import java.nio.charset.StandardCharsets;

/**
 * JNI facade required by the third-party libwnwayland compositor component.
 * The native library is addressed by these exact class and method names.
 */
public final class WaylandCompositor {
    private static final String TAG = "PocketS/wnwayland";

    public static final int SCALE_OFF = 0;
    public static final int SCALE_FIT = 1;
    public static final int SCALE_STRETCH = 2;
    public static final int SCALE_FILL = 3;
    public static final int SCALE_INTEGER = 4;
    public static final int ALIGN_CENTER = 0;
    public static final int HDR_MODE_OFF = 0;
    // Scene input types for nativeSendSceneInput, matching the patched compositor.
    public static final int SCENE_TOUCH_DOWN = 9;
    public static final int SCENE_TOUCH_MOVE = 10;
    public static final int SCENE_TOUCH_UP = 11;
    public static final int SCENE_TOUCH_CANCEL = 12;
    public static final int SCENE_SCROLL_HORIZONTAL = 13;

    public interface TextInputListener {
        void onTextInput(boolean enabled, String program, int x, int y, int width, int height);
    }

    private static volatile TextInputListener textInputListener;

    public static void setTextInputListener(TextInputListener listener) {
        textInputListener = listener;
    }

    static {
        System.loadLibrary("wnwayland");
    }

    private WaylandCompositor() {}

    @SuppressWarnings("unused")
    static void onFirstFramePresented() {
        Log.i(TAG, "first client frame presented");
    }

    @SuppressWarnings("unused")
    static void onGameSurface(String window, String gpuName) {
        Log.i(TAG, "surface " + (window != null ? "started" : "stopped") + " on " + gpuName);
    }

    @SuppressWarnings("unused")
    static void onGameFrame() {
    }

    @SuppressWarnings("unused")
    static void onGameProgram(int pid, String program) {
    }

    @SuppressWarnings("unused")
    static void onPointerLock(boolean locked, int x, int y) {
    }

    @SuppressWarnings("unused")
    static void onClipboardText(byte[] utf8) {
    }

    @SuppressWarnings("unused")
    static void onTextInput(boolean enabled, String program, int x, int y, int width, int height) {
        TextInputListener listener = textInputListener;
        if (listener != null) {
            listener.onTextInput(enabled, program, x, y, width, height);
        }
    }

    public static void setClipboardText(String text) {
        nativeSetClipboardText(text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8));
    }

    public static native void nativeSetLogDir(String directory);
    public static native void nativeSetHideShell(boolean hide);
    public static native void nativeSetOutputRefreshRate(float hz);
    public static native void nativeSetOutputSize(int width, int height);
    public static native void nativeSetFpsLimit(int fps);
    public static native void nativeSetLayerFrameRate(float hz);
    public static native void nativeSetZeroCopy(boolean enabled);
    public static native void nativeSetUbwc(boolean enabled);
    public static native void nativeSetNoRenderNode(boolean enabled);
    public static native void nativeSetScaleMode(int scaleMode, int alignment);
    public static native void nativeSetHdrRequest(int mode, String source, boolean dxvkHdr, boolean zeroCopyForced);
    public static native void nativeStartWithSurface(Surface surface, String xdgRuntimeDir,
                                                     String driverPath, String libraryName,
                                                     String nativeLibDir);
    public static native void nativeSetSurface(Surface surface);
    public static native void nativeEndSession();
    public static native void nativeSendPointer(int action, int x, int y);
    public static native void nativeSendKey(int evdev, int state);
    public static native void nativeSendSceneInput(int type, int a, int b);
    public static native void nativeSendTouch(int action, int id, int x, int y);
    public static native void nativeVsync(long frameTimeNanos);
    private static native void nativeSetClipboardText(byte[] utf8);
    public static native int nativeRaisePriority(int tid, int nice);
}
