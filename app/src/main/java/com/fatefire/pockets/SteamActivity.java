package com.fatefire.pockets;

import android.app.Activity;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.winlator.cmod.runtime.display.wayland.WaylandCompositor;

public final class SteamActivity extends Activity implements SurfaceHolder.Callback {
    private SoftKeyboard.InputSurfaceView surfaceView;
    private SoftKeyboard keyboard;
    private SteamSession session;
    private StatusOverlay overlay;
    private DirectTouchInput touchInput;
    private GamepadInput gamepad;
    private VirtualGamepad virtualGamepad;
    private ArgosySync argosySync;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        long launchAppId = launchAppId(getIntent());
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1001);
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        window.setStatusBarColor(Color.BLACK);
        window.setNavigationBarColor(Color.BLACK);
        // The IME overlays the bottom of the picture; resizing the activity would
        // change the SurfaceView and confuse the guest's display size.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams attributes = window.getAttributes();
            attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attributes);
        }
        hideSystemUi();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surfaceView = new SoftKeyboard.InputSurfaceView(this);
        surfaceView.setZOrderOnTop(true);
        surfaceView.setBackgroundColor(Color.BLACK);
        surfaceView.setFocusable(true);
        surfaceView.setFocusableInTouchMode(true);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        overlay = StatusOverlay.create(this);
        setContentView(root);

        gamepad = new GamepadInput(this);
        session = new SteamSession(this, overlay, gamepad, launchAppId);
        touchInput = new DirectTouchInput(session, surfaceView);
        keyboard = new SoftKeyboard(this, session, surfaceView);
        virtualGamepad = new VirtualGamepad(this, gamepad, launchAppId);
        virtualGamepad.setTouchForwarder(touchInput);
        WaylandCompositor.setTextInputListener((enabled, program, x, y, width, height) ->
                keyboard.onGuestTextInput(enabled, program, x, y, width, height));
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnTouchListener((view, event) -> touchInput.onTouch(event));
        overlay.start();
        virtualGamepad.start();
        argosySync = new ArgosySync(this);
        argosySync.start();
    }

    private static long launchAppId(Intent intent) {
        if (intent == null) {
            return 0;
        }
        Uri data = intent.getData();
        if (data == null || !"steam".equals(data.getScheme()) || !"rungameid".equals(data.getHost())) {
            return 0;
        }
        String path = data.getPath();
        if (path == null) {
            return 0;
        }
        path = path.startsWith("/") ? path.substring(1) : path;
        int slash = path.indexOf('/');
        if (slash >= 0) {
            path = path.substring(0, slash);
        }
        try {
            long appId = Long.parseLong(path);
            return appId > 0 ? appId : 0;
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUi();
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // The scene must use the real surface size: a fixed 1920x1080 image is
        // letterboxed on tall phone panels instead of filling them.
        if (width > 0 && height > 0) {
            session.start(holder.getSurface(), width, height);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        session.onSurfaceDestroyed();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!isChangingConfigurations()) {
            session.stop();
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        if (argosySync != null) {
            argosySync.stop();
        }
        if (virtualGamepad != null) {
            virtualGamepad.destroy();
        }
        if (touchInput != null) {
            touchInput.destroy();
        }
        WaylandCompositor.setTextInputListener(null);
        if (keyboard != null) {
            keyboard.hide();
        }
        if (session != null) {
            session.stop();
        }
        if (gamepad != null) {
            gamepad.destroy();
        }
        if (overlay != null) {
            overlay.destroy();
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (keyboard != null && keyboard.isVisible()) {
            keyboard.hide();
            return;
        }
        session.stop();
        finish();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (gamepad != null && gamepad.handleKeyEvent(event)) {
            return true;
        }
        if (keyboard != null && keyboard.sendAndroidKey(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (gamepad != null && gamepad.handleMotionEvent(event)) {
            return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }
}
