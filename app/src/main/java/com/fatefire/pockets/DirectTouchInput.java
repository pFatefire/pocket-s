package com.fatefire.pockets;

import android.util.Log;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

/**
 * Passes the Android touch screen to the guest as real Wayland touch events
 * (wl_touch via Xwayland/XInput2 to Steam's CEF UI). Taps, drags, scrolling and
 * pinch are handled by Steam itself; nothing here synthesizes clicks, wheel
 * steps or a pointer.
 *
 * VirtualGamepad routes touches pointer-by-pointer: fingers on gamepad controls
 * stay out of here while other fingers can still reach Steam at the same time.
 */
final class DirectTouchInput {
    private final SteamSession session;
    private final View view;
    private final Choreographer choreographer;
    private final Choreographer.FrameCallback flushFrame;
    private final int[] pendingIds = new int[10];
    private final float[] pendingX = new float[10];
    private final float[] pendingY = new float[10];

    private int pendingCount;
    private boolean frameScheduled;

    DirectTouchInput(SteamSession session, View view) {
        this.session = session;
        this.view = view;
        choreographer = Choreographer.getInstance();
        flushFrame = frameTimeNanos -> {
            frameScheduled = false;
            flushPendingMoves();
        };
    }

    /** Direct touch path used by the SurfaceView when the gamepad overlay is hidden. */
    boolean onTouch(MotionEvent event) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int index = event.getActionIndex();
                pointerDown(event.getPointerId(index), event.getX(index), event.getY(index));
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    pointerMove(event.getPointerId(i), event.getX(i), event.getY(i));
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP: {
                int index = event.getActionIndex();
                pointerUp(event.getPointerId(index), event.getX(index), event.getY(index));
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                cancelGesture();
                return true;
            }
            default:
                return true;
        }
    }

    void pointerDown(int pointerId, float viewX, float viewY) {
        flushPendingMoves();
        send(0, pointerId, viewX, viewY);
        Log.i(AppConfig.TAG, "touch down id=" + pointerId
                + " at " + Math.round(viewX) + "," + Math.round(viewY));
    }

    void pointerMove(int pointerId, float viewX, float viewY) {
        // Android delivers touch samples much faster than the 60 Hz output.
        // Keep only the latest position of each forwarded pointer and deliver it
        // once per display frame, like a normal input pipeline.
        int slot = -1;
        for (int i = 0; i < pendingCount; i++) {
            if (pendingIds[i] == pointerId) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            if (pendingCount >= pendingIds.length) {
                return;
            }
            slot = pendingCount++;
            pendingIds[slot] = pointerId;
        }
        pendingX[slot] = viewX;
        pendingY[slot] = viewY;
        scheduleFlush();
    }

    void pointerUp(int pointerId, float viewX, float viewY) {
        flushPendingMoves();
        send(2, pointerId, viewX, viewY);
        Log.i(AppConfig.TAG, "touch up id=" + pointerId);
    }

    private void scheduleFlush() {
        if (!frameScheduled && pendingCount > 0) {
            frameScheduled = true;
            choreographer.postFrameCallback(flushFrame);
        }
    }

    private void flushPendingMoves() {
        if (pendingCount == 0) {
            return;
        }
        int count = pendingCount;
        pendingCount = 0;
        for (int i = 0; i < count; i++) {
            send(1, pendingIds[i], pendingX[i], pendingY[i]);
        }
    }

    private void cancelScheduledFlush() {
        if (frameScheduled) {
            choreographer.removeFrameCallback(flushFrame);
            frameScheduled = false;
        }
    }

    private void send(int action, int pointerId, float viewX, float viewY) {
        int width = view.getWidth();
        int height = view.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        int x = clamp(Math.round(viewX * AppConfig.INPUT_WIDTH / (float) width),
                0, AppConfig.INPUT_WIDTH - 1);
        int y = clamp(Math.round(viewY * AppConfig.INPUT_HEIGHT / (float) height),
                0, AppConfig.INPUT_HEIGHT - 1);
        session.touch(action, pointerId, x, y);
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    /** Ends any forwarded gesture without waiting for its ACTION_UP. */
    void cancelGesture() {
        cancelScheduledFlush();
        pendingCount = 0;
        session.touch(3, 0, 0, 0);
    }

    void destroy() {
        cancelGesture();
    }
}
