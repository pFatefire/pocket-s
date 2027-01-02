package com.fatefire.pockets;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.PopupWindow;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * On-screen gamepad for touch-only sessions. The face labels keep the Switch
 * positions (A right, B down, X top, Y left); Steam itself uses its standard
 * Xbox-style interface. It is a separate PopupWindow because the game
 * SurfaceView is drawn above ordinary views.
 */
final class VirtualGamepad extends View {
    private static final String TAG = AppConfig.TAG;
    private static final long POLL_MS = 350L;
    private static final long LAUNCH_GRACE_MS = 15_000L;

    private static final int C_LSTICK = 0;
    private static final int C_RSTICK = 1;
    private static final int C_DUP = 2;
    private static final int C_DRIGHT = 3;
    private static final int C_DDOWN = 4;
    private static final int C_DLEFT = 5;
    private static final int C_X = 6;
    private static final int C_A = 7;
    private static final int C_B = 8;
    private static final int C_Y = 9;
    private static final int C_LT = 10;
    private static final int C_RT = 11;
    private static final int C_L = 12;
    private static final int C_R = 13;
    private static final int C_MINUS = 14;
    private static final int C_PLUS = 15;
    /** Dead space inside a button cluster: consumed so it cannot click Steam. */
    private static final int C_NONE = 16;
    private static final int C_COUNT = 16;
    private static final int MAX_POINTERS = 32;

    private final Activity activity;
    private final GamepadInput gamepad;
    private final long launchAppId;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final InputManager inputManager;
    private final PopupWindow popup;
    private final GamepadState state = new GamepadState();
    private final int[] pointerForControl = new int[C_COUNT];
    private final boolean[] active = new boolean[C_COUNT];
    private final boolean[] forwardedPointers = new boolean[MAX_POINTERS];
    private final boolean[] ignoredPointers = new boolean[MAX_POINTERS];

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activeFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activeStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();

    private float leftStickX, leftStickY, rightStickX, rightStickY;
    private float stickOuter, stickInner, stickTravel;
    private float dpadX, dpadY, dpadSize, dpadOffset;
    private float faceX, faceY, faceSize, faceOffset;
    private float ltX, ltY, ltW, ltH, lX, lY, lW, lH;
    private float rtX, rtY, rtW, rtH, rX, rY, rW, rH;
    private float selectX, selectY, selectW, selectH;
    private float startX, startY, startW, startH;

    private float axisLX, axisLY, axisRX, axisRY;
    private float thumbLX, thumbLY, thumbRX, thumbRY;

    private DirectTouchInput touchForwarder;
    private File logFile;
    private long logOffset;
    private long startedAt;
    private boolean started;
    private boolean destroyed;
    private boolean visible;
    private boolean gameActive;
    private boolean sawGameStop;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            if (destroyed) {
                return;
            }
            try {
                pollLog();
                pollLaunchFallback();
                updateVisibility();
            } catch (Throwable error) {
                Log.w(TAG, "virtual gamepad poll failed", error);
            }
            main.postDelayed(this, POLL_MS);
        }
    };

    private final InputManager.InputDeviceListener deviceListener = new InputManager.InputDeviceListener() {
        @Override
        public void onInputDeviceAdded(int deviceId) {
            main.post(() -> updateVisibility());
        }

        @Override
        public void onInputDeviceRemoved(int deviceId) {
            main.post(() -> updateVisibility());
        }

        @Override
        public void onInputDeviceChanged(int deviceId) {
            main.post(() -> updateVisibility());
        }
    };

    VirtualGamepad(Activity activity, GamepadInput gamepad, long launchAppId) {
        super(activity);
        this.activity = activity;
        this.gamepad = gamepad;
        this.launchAppId = launchAppId;
        this.inputManager = (InputManager) activity.getSystemService(Activity.INPUT_SERVICE);
        Arrays.fill(pointerForControl, -1);

        setBackgroundColor(Color.TRANSPARENT);
        setFocusable(false);
        setClickable(false);
        setVisibility(GONE);

        popup = new PopupWindow(this,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT, false);
        popup.setFocusable(false);
        popup.setTouchable(true);
        popup.setOutsideTouchable(false);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(Color.argb(72, 8, 16, 28));
        activeFillPaint.setStyle(Paint.Style.FILL);
        activeFillPaint.setColor(Color.argb(155, 70, 155, 255));
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setColor(Color.argb(155, 255, 255, 255));
        activeStrokePaint.setStyle(Paint.Style.STROKE);
        activeStrokePaint.setColor(Color.argb(240, 255, 255, 255));
        thumbPaint.setStyle(Paint.Style.FILL);
        thumbPaint.setColor(Color.argb(110, 255, 255, 255));
        textPaint.setColor(Color.argb(238, 255, 255, 255));
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        arrowPaint.setStyle(Paint.Style.FILL);
        arrowPaint.setColor(Color.argb(228, 255, 255, 255));
    }

    void setTouchForwarder(DirectTouchInput input) {
        touchForwarder = input;
    }

    void start() {
        if (started || destroyed) {
            return;
        }
        started = true;
        logFile = Rootfs.logFile(activity);
        logOffset = logFile != null && logFile.isFile() ? logFile.length() : 0L;
        startedAt = SystemClock.elapsedRealtime();
        if (inputManager != null) {
            inputManager.registerInputDeviceListener(deviceListener, main);
        }
        Log.i(TAG, "Virtual gamepad monitor started; launchAppId=" + launchAppId
                + " physical=" + physicalGamepadName());
        main.postDelayed(poller, POLL_MS);
    }

    void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        main.removeCallbacks(poller);
        if (inputManager != null) {
            try {
                inputManager.unregisterInputDeviceListener(deviceListener);
            } catch (Throwable error) {
                Log.w(TAG, "virtual gamepad listener cleanup failed", error);
            }
        }
        if (visible) {
            clearTouchState();
        }
        dismissPopup();
    }

    private void pollLog() {
        if (logFile == null) {
            logFile = Rootfs.logFile(activity);
        }
        if (logFile == null || !logFile.isFile()) {
            return;
        }
        long length = logFile.length();
        if (length < logOffset) {
            logOffset = 0L;
        }
        if (length <= logOffset) {
            return;
        }
        long start = Math.max(logOffset, length - 512L * 1024L);
        int count = (int) (length - start);
        byte[] bytes = new byte[count];
        try (RandomAccessFile stream = new RandomAccessFile(logFile, "r")) {
            stream.seek(start);
            stream.readFully(bytes);
            logOffset = length;
        } catch (Throwable error) {
            Log.w(TAG, "virtual gamepad log read failed", error);
            return;
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        for (String line : text.split("\\r?\\n")) {
            if (line.contains("Game Recording - game stopped")) {
                sawGameStop = true;
                if (gameActive) {
                    Log.i(TAG, "Virtual gamepad: game stopped");
                }
                gameActive = false;
            } else if (line.contains("Game Recording - would start recording game")
                    || line.contains("Game Recording - game started")
                    || line.contains("Game Recording - started recording game")) {
                if (!gameActive) {
                    Log.i(TAG, "Virtual gamepad: game launch detected");
                }
                gameActive = true;
            }
        }
    }

    private void pollLaunchFallback() {
        if (launchAppId <= 0 || gameActive || sawGameStop) {
            return;
        }
        if (SystemClock.elapsedRealtime() - startedAt >= LAUNCH_GRACE_MS) {
            gameActive = true;
            Log.i(TAG, "Virtual gamepad: launch fallback activated");
        }
    }

    private void updateVisibility() {
        String physical = physicalGamepadName();
        boolean show = gameActive && physical == null;
        if (show) {
            if (!visible) {
                visible = true;
                clearTouchState();
                setVisibility(VISIBLE);
                Log.i(TAG, "Virtual gamepad shown");
            }
            showPopup();
        } else {
            if (visible) {
                visible = false;
                clearTouchState();
                setVisibility(GONE);
                Log.i(TAG, "Virtual gamepad hidden: "
                        + (physical != null ? "physical gamepad " + physical : "no active game"));
            }
            dismissPopup();
        }
    }

    private String physicalGamepadName() {
        if (inputManager == null) {
            return null;
        }
        for (int id : inputManager.getInputDeviceIds()) {
            InputDevice device = inputManager.getInputDevice(id);
            if (device == null) {
                continue;
            }
            int sources = device.getSources();
            if ((sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                return device.getName();
            }
        }
        return null;
    }

    private void showPopup() {
        if (destroyed || popup.isShowing()) {
            return;
        }
        if (activity.isFinishing()
                || (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.JELLY_BEAN_MR1
                && activity.isDestroyed())) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        if (decor.getWindowToken() == null) {
            main.postDelayed(() -> {
                if (!destroyed && visible) {
                    showPopup();
                }
            }, 150L);
            return;
        }
        try {
            if (getVisibility() != VISIBLE) {
                setVisibility(VISIBLE);
            }
            popup.showAtLocation(decor, Gravity.TOP | Gravity.START, 0, 0);
            applyPopupCutoutMode();
        } catch (Throwable error) {
            Log.w(TAG, "cannot show virtual gamepad", error);
        }
    }

    /**
     * Let only the gamepad popup draw edge-to-edge. By default a popup window
     * is constrained to the camera cutout safe area (on this phone that shifts
     * it 120 px right and narrows it to 2272 px). The rest of the app keeps the
     * normal safe-area behaviour.
     */
    private void applyPopupCutoutMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return;
        }
        View content = popup.getContentView();
        if (content == null) {
            return;
        }
        View root = content.getRootView();
        if (root == null || root == activity.getWindow().getDecorView()) {
            return;
        }
        ViewGroup.LayoutParams params = root.getLayoutParams();
        if (!(params instanceof WindowManager.LayoutParams)) {
            return;
        }
        WindowManager.LayoutParams windowParams = (WindowManager.LayoutParams) params;
        int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        if (windowParams.layoutInDisplayCutoutMode == mode) {
            return;
        }
        windowParams.layoutInDisplayCutoutMode = mode;
        WindowManager manager = (WindowManager) activity.getSystemService(Context.WINDOW_SERVICE);
        if (manager == null) {
            return;
        }
        try {
            manager.updateViewLayout(root, windowParams);
        } catch (Throwable error) {
            Log.w(TAG, "cannot extend gamepad popup into cutout", error);
        }
    }

    private void dismissPopup() {
        if (popup.isShowing()) {
            try {
                popup.dismiss();
            } catch (Throwable error) {
                Log.w(TAG, "cannot hide virtual gamepad", error);
            }
        }
    }

    private void clearTouchState() {
        if (hasForwardedPointers() && touchForwarder != null) {
            touchForwarder.cancelGesture();
        }
        Arrays.fill(forwardedPointers, false);
        Arrays.fill(ignoredPointers, false);
        Arrays.fill(pointerForControl, -1);
        Arrays.fill(active, false);
        axisLX = axisLY = axisRX = axisRY = 0f;
        thumbLX = thumbLY = thumbRX = thumbRY = 0f;
        publishState();
        invalidate();
    }

    private boolean hasForwardedPointers() {
        for (boolean forwarded : forwardedPointers) {
            if (forwarded) {
                return true;
            }
        }
        return false;
    }

    private void publishState() {
        state.clear();
        if (active[C_DUP]) state.dpad[0] = true;
        if (active[C_DRIGHT]) state.dpad[1] = true;
        if (active[C_DDOWN]) state.dpad[2] = true;
        if (active[C_DLEFT]) state.dpad[3] = true;
        // The right face button is labelled A and sends button A; the bottom
        // one is labelled B and sends button B. This matches what Steam
        // actually receives on this fake pad.
        if (active[C_A]) state.setPressed(GamepadState.BUTTON_A, true);
        if (active[C_B]) state.setPressed(GamepadState.BUTTON_B, true);
        if (active[C_X]) state.setPressed(GamepadState.BUTTON_X, true);
        if (active[C_Y]) state.setPressed(GamepadState.BUTTON_Y, true);
        if (active[C_L]) state.setPressed(GamepadState.BUTTON_L1, true);
        if (active[C_R]) state.setPressed(GamepadState.BUTTON_R1, true);
        if (active[C_LT]) state.triggerL = 1f;
        if (active[C_RT]) state.triggerR = 1f;
        if (active[C_MINUS]) state.setPressed(GamepadState.BUTTON_SELECT, true);
        if (active[C_PLUS]) state.setPressed(GamepadState.BUTTON_START, true);
        state.thumbLX = axisLX;
        state.thumbLY = axisLY;
        state.thumbRX = axisRX;
        state.thumbRY = axisRY;
        gamepad.setVirtualState(state);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (destroyed || !visible) {
            return false;
        }
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                Arrays.fill(forwardedPointers, false);
                Arrays.fill(ignoredPointers, false);
                return handlePointerDown(event.getActionIndex(), event);
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                handlePointerDown(event.getActionIndex(), event);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                boolean changed = false;
                for (int i = 0; i < event.getPointerCount(); i++) {
                    int pointerId = event.getPointerId(i);
                    int control = controlForPointer(pointerId);
                    if (control == C_LSTICK || control == C_RSTICK) {
                        updateStick(control, event.getX(i), event.getY(i));
                        changed = true;
                    } else if (isForwarded(pointerId) && touchForwarder != null) {
                        touchForwarder.pointerMove(pointerId, event.getX(i), event.getY(i));
                    }
                }
                if (changed) {
                    publishState();
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP: {
                handlePointerUp(event.getActionIndex(), event);
                if (action == MotionEvent.ACTION_UP) {
                    Arrays.fill(forwardedPointers, false);
                    Arrays.fill(ignoredPointers, false);
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                clearTouchState();
                return true;
            }
            default:
                return true;
        }
    }

    private boolean handlePointerDown(int index, MotionEvent event) {
        int pointerId = event.getPointerId(index);
        float x = event.getX(index);
        float y = event.getY(index);
        int control = controlAt(x, y);
        if (control == C_NONE) {
            markIgnored(pointerId);
            return true;
        }
        if (control >= 0) {
            if (assignPointer(control, pointerId, x, y)) {
                publishState();
                invalidate();
            } else {
                markIgnored(pointerId);
            }
            return true;
        }
        if (touchForwarder != null) {
            markForwarded(pointerId);
            touchForwarder.pointerDown(pointerId, x, y);
            return true;
        }
        return false;
    }

    private void handlePointerUp(int index, MotionEvent event) {
        int pointerId = event.getPointerId(index);
        int control = controlForPointer(pointerId);
        if (control >= 0) {
            releasePointer(pointerId);
            handOverControl(control, event, index);
            publishState();
            invalidate();
        } else if (isForwarded(pointerId)) {
            markForwarded(pointerId, false);
            if (touchForwarder != null) {
                touchForwarder.pointerUp(pointerId, event.getX(index), event.getY(index));
            }
        } else if (isIgnored(pointerId)) {
            markIgnored(pointerId, false);
        }
    }

    /** If another finger is already resting on a control, give it the control. */
    private void handOverControl(int control, MotionEvent event, int liftedIndex) {
        for (int i = 0; i < event.getPointerCount(); i++) {
            if (i == liftedIndex) {
                continue;
            }
            int otherId = event.getPointerId(i);
            if (!isIgnored(otherId) || controlAt(event.getX(i), event.getY(i)) != control) {
                continue;
            }
            if (assignPointer(control, otherId, event.getX(i), event.getY(i))) {
                markIgnored(otherId, false);
            }
            return;
        }
    }

    private void markForwarded(int pointerId) {
        markForwarded(pointerId, true);
    }

    private void markForwarded(int pointerId, boolean value) {
        if (pointerId >= 0 && pointerId < forwardedPointers.length) {
            forwardedPointers[pointerId] = value;
        }
    }

    private boolean isForwarded(int pointerId) {
        return pointerId >= 0 && pointerId < forwardedPointers.length
                && forwardedPointers[pointerId];
    }

    private void markIgnored(int pointerId) {
        markIgnored(pointerId, true);
    }

    private void markIgnored(int pointerId, boolean value) {
        if (pointerId >= 0 && pointerId < ignoredPointers.length) {
            ignoredPointers[pointerId] = value;
        }
    }

    private boolean isIgnored(int pointerId) {
        return pointerId >= 0 && pointerId < ignoredPointers.length
                && ignoredPointers[pointerId];
    }

    private boolean assignPointer(int control, int pointerId, float x, float y) {
        if (control < 0 || control >= C_COUNT || pointerForControl[control] != -1) {
            return false;
        }
        pointerForControl[control] = pointerId;
        active[control] = true;
        if (control == C_LSTICK || control == C_RSTICK) {
            updateStick(control, x, y);
        }
        return true;
    }

    private int controlForPointer(int pointerId) {
        for (int control = 0; control < C_COUNT; control++) {
            if (pointerForControl[control] == pointerId) {
                return control;
            }
        }
        return -1;
    }

    private void releasePointer(int pointerId) {
        for (int control = 0; control < C_COUNT; control++) {
            if (pointerForControl[control] != pointerId) {
                continue;
            }
            pointerForControl[control] = -1;
            active[control] = false;
            if (control == C_LSTICK) {
                axisLX = axisLY = thumbLX = thumbLY = 0f;
            } else if (control == C_RSTICK) {
                axisRX = axisRY = thumbRX = thumbRY = 0f;
            }
        }
    }

    private void updateStick(int control, float x, float y) {
        boolean left = control == C_LSTICK;
        float cx = left ? leftStickX : rightStickX;
        float cy = left ? leftStickY : rightStickY;
        float dx = x - cx;
        float dy = y - cy;
        float distance = (float) Math.hypot(dx, dy);
        if (distance > stickTravel && distance > 0f) {
            float scale = stickTravel / distance;
            dx *= scale;
            dy *= scale;
        }
        float nx = stickTravel > 0f ? dx / stickTravel : 0f;
        float ny = stickTravel > 0f ? dy / stickTravel : 0f;
        float magnitude = (float) Math.hypot(nx, ny);
        if (magnitude < 0.12f) {
            nx = 0f;
            ny = 0f;
        } else {
            float scaled = (magnitude - 0.12f) / 0.88f;
            nx = nx / magnitude * scaled;
            ny = ny / magnitude * scaled;
        }
        if (left) {
            axisLX = nx;
            axisLY = ny;
            thumbLX = dx;
            thumbLY = dy;
        } else {
            axisRX = nx;
            axisRY = ny;
            thumbRX = dx;
            thumbRY = dy;
        }
    }

    private int controlAt(float x, float y) {
        if (distance(x, y, leftStickX, leftStickY) <= stickOuter * 1.18f) {
            return C_LSTICK;
        }
        if (distance(x, y, rightStickX, rightStickY) <= stickOuter * 1.18f) {
            return C_RSTICK;
        }
        if (insideRect(x, y, dpadX, dpadY - dpadOffset, dpadSize, dpadSize)) {
            return C_DUP;
        }
        if (insideRect(x, y, dpadX + dpadOffset, dpadY, dpadSize, dpadSize)) {
            return C_DRIGHT;
        }
        if (insideRect(x, y, dpadX, dpadY + dpadOffset, dpadSize, dpadSize)) {
            return C_DDOWN;
        }
        if (insideRect(x, y, dpadX - dpadOffset, dpadY, dpadSize, dpadSize)) {
            return C_DLEFT;
        }
        if (insideRect(x, y, faceX, faceY - faceOffset, faceSize, faceSize)) {
            return C_X;
        }
        if (insideRect(x, y, faceX + faceOffset, faceY, faceSize, faceSize)) {
            return C_A;
        }
        if (insideRect(x, y, faceX, faceY + faceOffset, faceSize, faceSize)) {
            return C_B;
        }
        if (insideRect(x, y, faceX - faceOffset, faceY, faceSize, faceSize)) {
            return C_Y;
        }
        if (insideRect(x, y, ltX, ltY, ltW, ltH)) {
            return C_LT;
        }
        if (insideRect(x, y, lX, lY, lW, lH)) {
            return C_L;
        }
        if (insideRect(x, y, rtX, rtY, rtW, rtH)) {
            return C_RT;
        }
        if (insideRect(x, y, rX, rY, rW, rH)) {
            return C_R;
        }
        if (insideRect(x, y, selectX, selectY, selectW, selectH + 16f)) {
            return C_MINUS;
        }
        if (insideRect(x, y, startX, startY, startW, startH + 16f)) {
            return C_PLUS;
        }
        // Swallow the gaps and the centre of each cluster so a stray tap
        // between buttons cannot click the Steam UI underneath.
        float dpadExtent = dpadOffset + dpadSize * 0.5f;
        if (Math.abs(x - dpadX) <= dpadExtent && Math.abs(y - dpadY) <= dpadExtent) {
            return C_NONE;
        }
        float faceExtent = faceOffset + faceSize * 0.5f;
        if (Math.abs(x - faceX) <= faceExtent && Math.abs(y - faceY) <= faceExtent) {
            return C_NONE;
        }
        return -1;
    }

    private static boolean insideRect(float x, float y, float cx, float cy, float w, float h) {
        return Math.abs(x - cx) <= w * 0.5f && Math.abs(y - cy) <= h * 0.5f;
    }

    private static float distance(float x1, float y1, float x2, float y2) {
        return (float) Math.hypot(x1 - x2, y1 - y2);
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        updateGeometry(width, height);
        invalidate();
    }

    private void updateGeometry(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        Log.i(TAG, "Virtual gamepad geometry " + width + "x" + height);
        float unit = Math.min(width, height);
        // Wide shoulder rectangles in the top corners, D-pad and ABXY in the
        // top row, both sticks in the bottom row, Select/Start at bottom centre.
        stickOuter = unit * 0.1798f;
        stickInner = stickOuter * 0.414f;
        stickTravel = stickOuter - stickInner;

        // Both button clusters share the top row and leave a small gap between
        // neighbouring buttons so their hit areas do not overlap.
        dpadX = width * 0.3045f;
        dpadY = height * 0.2712f;
        dpadOffset = unit * 0.130f;
        dpadSize = unit * 0.1222f;

        // Right column mirrors the left: ABXY is on top and the right stick is
        // at the bottom, level with the D-pad and left stick respectively.
        faceX = width * 0.6953f;
        faceY = dpadY;
        faceOffset = unit * 0.130f;
        faceSize = unit * 0.1222f;

        // Both sticks sit in a common bottom row, below both button clusters.
        leftStickX = dpadX;
        rightStickX = faceX;
        float clusterBottom = dpadY + dpadOffset + dpadSize * 0.5f;
        float stickCenterY = clusterBottom + unit * 0.0965f + stickOuter;
        leftStickY = stickCenterY;
        rightStickY = stickCenterY;

        ltX = width * 0.10625f;
        ltY = height * 0.09853f;
        ltW = width * 0.18086f;
        ltH = height * 0.12360f;
        lX = width * 0.09727f;
        lY = height * 0.25670f;
        lW = width * 0.16289f;
        lH = height * 0.12360f;
        rtX = width * 0.89356f;
        rtY = height * 0.09810f;
        rtW = width * 0.18125f;
        rtH = height * 0.12446f;
        rX = width * 0.90234f;
        rY = height * 0.25670f;
        rW = width * 0.16289f;
        rH = height * 0.12360f;

        selectX = width * 0.45469f;
        selectY = height * 0.92913f;
        selectW = width * 0.05586f;
        selectH = height * 0.04408f;
        startX = width * 0.54492f;
        startY = selectY;
        startW = selectW;
        startH = selectH;

        float stroke = Math.max(2f, unit * 0.0036f);
        strokePaint.setStrokeWidth(stroke);
        activeStrokePaint.setStrokeWidth(stroke);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        drawStick(canvas, leftStickX, leftStickY, thumbLX, thumbLY, active[C_LSTICK]);
        drawStick(canvas, rightStickX, rightStickY, thumbRX, thumbRY, active[C_RSTICK]);

        float unit = Math.min(getWidth(), getHeight());
        drawArrowButton(canvas, dpadX, dpadY - dpadOffset, dpadSize, 0, active[C_DUP]);
        drawArrowButton(canvas, dpadX + dpadOffset, dpadY, dpadSize, 1, active[C_DRIGHT]);
        drawArrowButton(canvas, dpadX, dpadY + dpadOffset, dpadSize, 2, active[C_DDOWN]);
        drawArrowButton(canvas, dpadX - dpadOffset, dpadY, dpadSize, 3, active[C_DLEFT]);

        drawRectButton(canvas, faceX, faceY - faceOffset, faceSize, faceSize,
                "X", active[C_X], faceSize * 0.56f);
        drawRectButton(canvas, faceX + faceOffset, faceY, faceSize, faceSize,
                "A", active[C_A], faceSize * 0.56f);
        drawRectButton(canvas, faceX, faceY + faceOffset, faceSize, faceSize,
                "B", active[C_B], faceSize * 0.56f);
        drawRectButton(canvas, faceX - faceOffset, faceY, faceSize, faceSize,
                "Y", active[C_Y], faceSize * 0.56f);

        drawRectButton(canvas, ltX, ltY, ltW, ltH, "LT", active[C_LT], unit * 0.047f);
        drawRectButton(canvas, lX, lY, lW, lH, "L", active[C_L], unit * 0.047f);
        drawRectButton(canvas, rtX, rtY, rtW, rtH, "RT", active[C_RT], unit * 0.047f);
        drawRectButton(canvas, rX, rY, rW, rH, "R", active[C_R], unit * 0.047f);

        drawRectButton(canvas, selectX, selectY, selectW, selectH,
                "Select", active[C_MINUS], unit * 0.028f);
        drawRectButton(canvas, startX, startY, startW, startH,
                "Start", active[C_PLUS], unit * 0.028f);
    }

    private void drawStick(Canvas canvas, float cx, float cy, float dx, float dy, boolean pressed) {
        canvas.drawCircle(cx, cy, stickOuter, fillPaint);
        canvas.drawCircle(cx, cy, stickOuter, pressed ? activeStrokePaint : strokePaint);
        canvas.drawCircle(cx + dx, cy + dy, stickInner, pressed ? activeFillPaint : thumbPaint);
        canvas.drawCircle(cx + dx, cy + dy, stickInner, pressed ? activeStrokePaint : strokePaint);
    }

    private void drawRectButton(Canvas canvas, float cx, float cy, float w, float h,
                                String label, boolean pressed, float textSize) {
        float halfW = w * 0.5f;
        float halfH = h * 0.5f;
        float radius = Math.min(w, h) * 0.24f;
        canvas.drawRoundRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH, radius, radius,
                pressed ? activeFillPaint : fillPaint);
        canvas.drawRoundRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH, radius, radius,
                pressed ? activeStrokePaint : strokePaint);
        textPaint.setTextSize(textSize);
        Paint.FontMetrics metrics = textPaint.getFontMetrics();
        float baseline = cy - (metrics.ascent + metrics.descent) * 0.5f;
        canvas.drawText(label, cx, baseline, textPaint);
    }

    private void drawArrowButton(Canvas canvas, float cx, float cy, float buttonSize, int direction,
                                 boolean pressed) {
        float half = buttonSize * 0.5f;
        float radius = buttonSize * 0.24f;
        canvas.drawRoundRect(cx - half, cy - half, cx + half, cy + half, radius, radius,
                pressed ? activeFillPaint : fillPaint);
        canvas.drawRoundRect(cx - half, cy - half, cx + half, cy + half, radius, radius,
                pressed ? activeStrokePaint : strokePaint);
        float size = buttonSize * 0.19f;
        arrowPath.reset();
        switch (direction) {
            case 0:
                arrowPath.moveTo(cx, cy - size);
                arrowPath.lineTo(cx + size, cy + size * 0.75f);
                arrowPath.lineTo(cx - size, cy + size * 0.75f);
                break;
            case 1:
                arrowPath.moveTo(cx + size, cy);
                arrowPath.lineTo(cx - size * 0.75f, cy + size);
                arrowPath.lineTo(cx - size * 0.75f, cy - size);
                break;
            case 2:
                arrowPath.moveTo(cx, cy + size);
                arrowPath.lineTo(cx + size, cy - size * 0.75f);
                arrowPath.lineTo(cx - size, cy - size * 0.75f);
                break;
            default:
                arrowPath.moveTo(cx - size, cy);
                arrowPath.lineTo(cx + size * 0.75f, cy - size);
                arrowPath.lineTo(cx + size * 0.75f, cy + size);
                break;
        }
        arrowPath.close();
        canvas.drawPath(arrowPath, arrowPaint);
    }
}
