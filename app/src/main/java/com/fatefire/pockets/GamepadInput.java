package com.fatefire.pockets;

import android.app.Activity;
import android.content.Context;
import android.hardware.input.InputManager;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.File;

/**
 * Bridges an Android gamepad to the Linux guest as a standard Xbox-like evdev
 * pad through WinNative's fake-input rings. The guest sees real ABS/KEY events,
 * so Steam Input and games receive one predictable device regardless of the
 * physical controller model.
 */
final class GamepadInput {
    private static final String TAG = AppConfig.TAG;
    private static final float STICK_DEADZONE = 0.08f;
    private static final float TRIGGER_DEADZONE = 0.02f;

    private final Activity activity;
    private final InputManager inputManager;
    private final InputManager.InputDeviceListener deviceListener;
    private final Object lock = new Object();
    private final GamepadState state = new GamepadState();
    private final GamepadState virtualState = new GamepadState();
    private final GamepadState combinedState = new GamepadState();

    private FakeInputWriter writer;
    private int activeDeviceId = -1;

    GamepadInput(Activity activity) {
        this.activity = activity;
        this.inputManager = (InputManager) activity.getSystemService(Context.INPUT_SERVICE);
        this.deviceListener = new InputManager.InputDeviceListener() {
            @Override
            public void onInputDeviceAdded(int deviceId) {
                Log.i(TAG, "Gamepad device added: " + deviceId);
            }

            @Override
            public void onInputDeviceRemoved(int deviceId) {
                synchronized (lock) {
                    if (activeDeviceId == -1 || activeDeviceId == deviceId) {
                        resetLocked();
                    }
                }
            }

            @Override
            public void onInputDeviceChanged(int deviceId) {
            }
        };
        if (inputManager != null) {
            inputManager.registerInputDeviceListener(deviceListener, null);
        }
    }

    void attach(File root) {
        File dir = new File(root, "dev/input");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.w(TAG, "Cannot create fake input directory " + dir);
            return;
        }
        synchronized (lock) {
            if (writer != null) {
                writer.destroy();
                writer = null;
            }
            FakeInputWriter.prepareRingSlots(dir, 1);
            FakeInputWriter next = new FakeInputWriter(dir.getAbsolutePath(), 0);
            if (!next.open()) {
                Log.w(TAG, "Cannot open fake gamepad writer");
                return;
            }
            writer = next;
            state.clear();
            virtualState.clear();
            activeDeviceId = -1;
            Log.i(TAG, "Gamepad bridge attached: " + dir);
        }
    }

    void detach() {
        synchronized (lock) {
            if (writer != null) {
                try {
                    writer.destroy();
                } catch (Throwable error) {
                    Log.w(TAG, "Gamepad writer cleanup failed", error);
                }
                writer = null;
            }
            state.clear();
            virtualState.clear();
            activeDeviceId = -1;
        }
    }

    void destroy() {
        detach();
        if (inputManager != null) {
            inputManager.unregisterInputDeviceListener(deviceListener);
        }
    }

    boolean handleKeyEvent(KeyEvent event) {
        if (!isGamepadSource(event.getSource())) {
            return false;
        }
        int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return false;
        }
        synchronized (lock) {
            if (writer == null) {
                return false;
            }
            if (activeDeviceId != event.getDeviceId()) {
                state.clear();
                activeDeviceId = event.getDeviceId();
            }
            boolean pressed = action == KeyEvent.ACTION_DOWN;
            boolean repeat = pressed && event.getRepeatCount() > 0;
            if (!mapKey(event.getKeyCode(), pressed)) {
                return false;
            }
            if (!repeat) {
                publishLocked();
            }
            return true;
        }
    }

    boolean handleMotionEvent(MotionEvent event) {
        if (!isJoystickSource(event.getSource()) || event.getAction() != MotionEvent.ACTION_MOVE) {
            return false;
        }
        synchronized (lock) {
            if (writer == null) {
                return false;
            }
            InputDevice device = event.getDevice();
            if (device == null) {
                return false;
            }
            if (activeDeviceId != event.getDeviceId()) {
                state.clear();
                activeDeviceId = event.getDeviceId();
            }
            updateAxes(event, device);
            publishLocked();
            return true;
        }
    }

    private void publishLocked() {
        if (writer == null) {
            return;
        }
        combineLocked();
        try {
            writer.writeGamepadState(combinedState);
        } catch (Throwable error) {
            Log.w(TAG, "Gamepad write failed", error);
        }
    }

    /**
     * Replaces the on-screen pad's contribution and republishes the merged
     * physical + virtual state.
     */
    void setVirtualState(GamepadState virtual) {
        synchronized (lock) {
            if (virtual == null) {
                virtualState.clear();
            } else {
                virtualState.copy(virtual);
            }
            if (writer != null) {
                publishLocked();
            }
        }
    }

    private void combineLocked() {
        combinedState.copy(state);
        combinedState.thumbLX = clampAxis(state.thumbLX + virtualState.thumbLX);
        combinedState.thumbLY = clampAxis(state.thumbLY + virtualState.thumbLY);
        combinedState.thumbRX = clampAxis(state.thumbRX + virtualState.thumbRX);
        combinedState.thumbRY = clampAxis(state.thumbRY + virtualState.thumbRY);
        combinedState.triggerL = Math.max(state.triggerL, virtualState.triggerL);
        combinedState.triggerR = Math.max(state.triggerR, virtualState.triggerR);
        combinedState.buttons |= virtualState.buttons;
        for (int i = 0; i < 4; i++) {
            combinedState.dpad[i] |= virtualState.dpad[i];
        }
    }

    private static float clampAxis(float value) {
        return Math.max(-1f, Math.min(1f, value));
    }

    private void resetLocked() {
        state.clear();
        virtualState.clear();
        activeDeviceId = -1;
        if (writer != null) {
            try {
                writer.reset();
            } catch (Throwable error) {
                Log.w(TAG, "Gamepad reset failed", error);
            }
        }
    }

    private boolean mapKey(int keyCode, boolean pressed) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
                state.dpad[0] = pressed;
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                state.dpad[1] = pressed;
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                state.dpad[2] = pressed;
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                state.dpad[3] = pressed;
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_BUTTON_A:
                state.setPressed(GamepadState.BUTTON_A, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_B:
                state.setPressed(GamepadState.BUTTON_B, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_X:
                state.setPressed(GamepadState.BUTTON_X, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_Y:
                state.setPressed(GamepadState.BUTTON_Y, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_L1:
                state.setPressed(GamepadState.BUTTON_L1, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_R1:
                state.setPressed(GamepadState.BUTTON_R1, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_L2:
                state.setPressed(GamepadState.BUTTON_L2, pressed);
                if (!hasAnalogTrigger(activeDeviceId)) {
                    state.triggerL = pressed ? 1.0f : 0.0f;
                }
                return true;
            case KeyEvent.KEYCODE_BUTTON_R2:
                state.setPressed(GamepadState.BUTTON_R2, pressed);
                if (!hasAnalogTrigger(activeDeviceId)) {
                    state.triggerR = pressed ? 1.0f : 0.0f;
                }
                return true;
            case KeyEvent.KEYCODE_BUTTON_SELECT:
                state.setPressed(GamepadState.BUTTON_SELECT, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_START:
                state.setPressed(GamepadState.BUTTON_START, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_THUMBL:
                state.setPressed(GamepadState.BUTTON_L3, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_THUMBR:
                state.setPressed(GamepadState.BUTTON_R3, pressed);
                return true;
            case KeyEvent.KEYCODE_BUTTON_MODE:
                state.setPressed(GamepadState.BUTTON_GUIDE, pressed);
                return true;
            default:
                return false;
        }
    }

    private void updateAxes(MotionEvent event, InputDevice device) {
        state.thumbLX = deadzone(centered(event, MotionEvent.AXIS_X, device), STICK_DEADZONE);
        state.thumbLY = deadzone(centered(event, MotionEvent.AXIS_Y, device), STICK_DEADZONE);

        boolean hasZ = device.getMotionRange(MotionEvent.AXIS_Z, event.getSource()) != null;
        boolean hasRZ = device.getMotionRange(MotionEvent.AXIS_RZ, event.getSource()) != null;
        boolean hasRX = device.getMotionRange(MotionEvent.AXIS_RX, event.getSource()) != null;
        boolean hasRY = device.getMotionRange(MotionEvent.AXIS_RY, event.getSource()) != null;
        int rightXAxis = hasZ ? MotionEvent.AXIS_Z : (hasRX ? MotionEvent.AXIS_RX : -1);
        int rightYAxis = hasRZ ? MotionEvent.AXIS_RZ : (hasRY ? MotionEvent.AXIS_RY : -1);
        state.thumbRX = rightXAxis < 0 ? 0f
                : deadzone(centered(event, rightXAxis, device), STICK_DEADZONE);
        state.thumbRY = rightYAxis < 0 ? 0f
                : deadzone(centered(event, rightYAxis, device), STICK_DEADZONE);

        float leftTrigger = Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_BRAKE));
        float rightTrigger = Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_GAS));
        state.triggerL = trigger(leftTrigger);
        state.triggerR = trigger(rightTrigger);

        if (device.getMotionRange(MotionEvent.AXIS_HAT_X, event.getSource()) != null
                && device.getMotionRange(MotionEvent.AXIS_HAT_Y, event.getSource()) != null) {
            float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
            float hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
            state.dpad[0] = hatY < -0.5f;
            state.dpad[1] = hatX > 0.5f;
            state.dpad[2] = hatY > 0.5f;
            state.dpad[3] = hatX < -0.5f;
        }
    }

    private static float centered(MotionEvent event, int axis, InputDevice device) {
        float value = event.getAxisValue(axis);
        if (Float.isNaN(value)) {
            return 0f;
        }
        if (Math.abs(value) > 1.5f) {
            InputDevice.MotionRange range = device.getMotionRange(axis, event.getSource());
            if (range != null) {
                float center = (range.getMin() + range.getMax()) * 0.5f;
                float half = (range.getMax() - range.getMin()) * 0.5f;
                if (half > 0f) {
                    value = (value - center) / half;
                }
            }
        }
        return Math.max(-1f, Math.min(1f, value));
    }

    private static float deadzone(float value, float threshold) {
        return Math.abs(value) < threshold ? 0f : value;
    }

    private static float trigger(float value) {
        value = Math.max(0f, Math.min(1f, value));
        return value < TRIGGER_DEADZONE ? 0f : value;
    }

    private boolean hasAnalogTrigger(int deviceId) {
        InputDevice device = InputDevice.getDevice(deviceId);
        if (device == null) {
            return true;
        }
        return device.getMotionRange(MotionEvent.AXIS_LTRIGGER) != null
                || device.getMotionRange(MotionEvent.AXIS_RTRIGGER) != null
                || device.getMotionRange(MotionEvent.AXIS_GAS) != null
                || device.getMotionRange(MotionEvent.AXIS_BRAKE) != null;
    }

    private static boolean isGamepadSource(int source) {
        return (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private static boolean isJoystickSource(int source) {
        return (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
    }
}
