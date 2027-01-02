package com.fatefire.pockets;

import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import com.winlator.cmod.runtime.display.wayland.WaylandCompositor;

/**
 * Android IME bridge for the Linux guest.
 *
 * <p>The compositor's Wayland seat is the same seat Xwayland's keyboard uses, so
 * committed text is translated to US-layout evdev key strokes and injected with
 * nativeSendKey. That works for X11 clients such as Steam, which do not speak
 * the Wayland text-input protocol.
 */
final class SoftKeyboard {
    private static final int SHIFT = 42;
    private static final int CTRL_LEFT = 29;
    private static final int KEY_BACKSPACE = 14;
    private static final int KEY_ENTER = 28;
    private static final int KEY_DELETE = 111;
    private static final int SHIFT_FLAG = 0x100;

    /** Linux evdev key codes for a-z on a US keyboard. */
    private static final int[] LETTER_CODES = {
            30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
            49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44
    };

    /** SurfaceView that can host a soft keyboard's InputConnection next to the guest surface. */
    static final class InputSurfaceView extends SurfaceView {
        private SoftKeyboard owner;

        InputSurfaceView(Context context) {
            super(context);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return owner != null;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            if (owner == null) {
                return null;
            }
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
            outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE
                    | EditorInfo.IME_FLAG_NO_FULLSCREEN
                    | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
            outAttrs.initialSelStart = 0;
            outAttrs.initialSelEnd = 0;
            return owner.new GuestInputConnection(this);
        }
    }

    private final SteamActivity host;
    private final SteamSession session;
    private final InputSurfaceView view;
    private final InputMethodManager imm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String composing = "";
    private boolean guestTextActive;

    SoftKeyboard(SteamActivity host, SteamSession session, InputSurfaceView view) {
        this.host = host;
        this.session = session;
        this.view = view;
        this.imm = (InputMethodManager) host.getSystemService(Context.INPUT_METHOD_SERVICE);
        view.owner = this;
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
    }

    void show() {
        view.requestFocus();
        if (imm != null) {
            imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
        }
        Log.i(AppConfig.TAG, "soft keyboard shown");
    }

    void hide() {
        composing = "";
        if (imm != null) {
            imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
        }
        Log.i(AppConfig.TAG, "soft keyboard hidden");
    }

    boolean isVisible() {
        if (view.getWindowToken() == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsets insets = view.getRootWindowInsets();
            return insets != null && insets.isVisible(WindowInsets.Type.ime());
        }
        Rect visible = new Rect();
        view.getWindowVisibleDisplayFrame(visible);
        int height = view.getRootView().getHeight();
        return height > 0 && height - visible.bottom > height * 0.15f;
    }

    void toggle() {
        if (isVisible()) {
            hide();
        } else {
            show();
        }
    }

    /** Called on the compositor thread when a Wayland text-input client starts or stops editing. */
    void onGuestTextInput(boolean enabled, String program, int x, int y, int width, int height) {
        main.post(() -> {
            boolean active = enabled && width > 0 && height > 0;
            if (active && !guestTextActive) {
                Log.i(AppConfig.TAG, "guest text input in " + program);
                composing = "";
                if (!isVisible()) {
                    show();
                }
            }
            guestTextActive = active;
        });
    }

    /** Returns true when the Android key event was consumed and sent to the guest. */
    boolean sendAndroidKey(KeyEvent event) {
        if (!session.isInputReady()) {
            return false;
        }
        int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return false;
        }
        int evdev = androidKeyToEvdev(event.getKeyCode());
        if (evdev >= 0) {
            session.sendKey(evdev, action == KeyEvent.ACTION_DOWN ? 1 : 0);
            return true;
        }
        char composed = composedCharacter(event.getKeyCode());
        if (composed != 0) {
            if (action == KeyEvent.ACTION_DOWN) {
                typeText(String.valueOf(composed));
            }
            return true;
        }
        return false;
    }

    private static char composedCharacter(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_AT:
                return '@';
            case KeyEvent.KEYCODE_POUND:
                return '#';
            case KeyEvent.KEYCODE_STAR:
                return '*';
            case KeyEvent.KEYCODE_PLUS:
                return '+';
            default:
                return 0;
        }
    }

    private static int androidKeyToEvdev(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
            return LETTER_CODES[keyCode - KeyEvent.KEYCODE_A];
        }
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            int digit = keyCode - KeyEvent.KEYCODE_0;
            return digit == 0 ? 11 : digit + 1;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_COMMA:
                return 51;
            case KeyEvent.KEYCODE_PERIOD:
                return 52;
            case KeyEvent.KEYCODE_SPACE:
                return 57;
            case KeyEvent.KEYCODE_GRAVE:
                return 41;
            case KeyEvent.KEYCODE_MINUS:
                return 12;
            case KeyEvent.KEYCODE_EQUALS:
                return 13;
            case KeyEvent.KEYCODE_LEFT_BRACKET:
                return 26;
            case KeyEvent.KEYCODE_RIGHT_BRACKET:
                return 27;
            case KeyEvent.KEYCODE_BACKSLASH:
                return 43;
            case KeyEvent.KEYCODE_SEMICOLON:
                return 39;
            case KeyEvent.KEYCODE_APOSTROPHE:
                return 40;
            case KeyEvent.KEYCODE_SLASH:
                return 53;
            case KeyEvent.KEYCODE_ENTER:
                return KEY_ENTER;
            case KeyEvent.KEYCODE_DEL:
                return KEY_BACKSPACE;
            case KeyEvent.KEYCODE_FORWARD_DEL:
                return KEY_DELETE;
            case KeyEvent.KEYCODE_TAB:
                return 15;
            case KeyEvent.KEYCODE_ESCAPE:
                return 1;
            case KeyEvent.KEYCODE_DPAD_UP:
                return 103;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return 108;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return 105;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return 106;
            case KeyEvent.KEYCODE_MOVE_HOME:
                return 102;
            case KeyEvent.KEYCODE_MOVE_END:
                return 107;
            case KeyEvent.KEYCODE_PAGE_UP:
                return 104;
            case KeyEvent.KEYCODE_PAGE_DOWN:
                return 109;
            case KeyEvent.KEYCODE_INSERT:
                return 110;
            case KeyEvent.KEYCODE_SHIFT_LEFT:
                return 42;
            case KeyEvent.KEYCODE_SHIFT_RIGHT:
                return 54;
            case KeyEvent.KEYCODE_CTRL_LEFT:
                return 29;
            case KeyEvent.KEYCODE_CTRL_RIGHT:
                return 97;
            case KeyEvent.KEYCODE_ALT_LEFT:
                return 56;
            case KeyEvent.KEYCODE_ALT_RIGHT:
                return 100;
            case KeyEvent.KEYCODE_META_LEFT:
                return 125;
            case KeyEvent.KEYCODE_META_RIGHT:
                return 126;
            default:
                return -1;
        }
    }

    /** Maps an ASCII character to evdev code, with SHIFT_FLAG when Shift is needed. */
    private static int charStroke(int codePoint) {
        if (codePoint >= 'a' && codePoint <= 'z') {
            return LETTER_CODES[codePoint - 'a'];
        }
        if (codePoint >= 'A' && codePoint <= 'Z') {
            return SHIFT_FLAG | LETTER_CODES[codePoint - 'A'];
        }
        if (codePoint >= '1' && codePoint <= '9') {
            return codePoint - '0' + 1;
        }
        if (codePoint == '0') {
            return 11;
        }
        switch (codePoint) {
            case ' ':
                return 57;
            case '\n':
            case '\r':
                return KEY_ENTER;
            case '\t':
                return 15;
            case '\b':
                return KEY_BACKSPACE;
            case '\u007f':
                return KEY_DELETE;
            case '`':
                return 41;
            case '~':
                return SHIFT_FLAG | 41;
            case '-':
                return 12;
            case '_':
                return SHIFT_FLAG | 12;
            case '=':
                return 13;
            case '+':
                return SHIFT_FLAG | 13;
            case '[':
                return 26;
            case '{':
                return SHIFT_FLAG | 26;
            case ']':
                return 27;
            case '}':
                return SHIFT_FLAG | 27;
            case '\\':
                return 43;
            case '|':
                return SHIFT_FLAG | 43;
            case ';':
                return 39;
            case ':':
                return SHIFT_FLAG | 39;
            case '\'':
                return 40;
            case '"':
                return SHIFT_FLAG | 40;
            case ',':
                return 51;
            case '<':
                return SHIFT_FLAG | 51;
            case '.':
                return 52;
            case '>':
                return SHIFT_FLAG | 52;
            case '/':
                return 53;
            case '?':
                return SHIFT_FLAG | 53;
            case '!':
                return SHIFT_FLAG | 2;
            case '@':
                return SHIFT_FLAG | 3;
            case '#':
                return SHIFT_FLAG | 4;
            case '$':
                return SHIFT_FLAG | 5;
            case '%':
                return SHIFT_FLAG | 6;
            case '^':
                return SHIFT_FLAG | 7;
            case '&':
                return SHIFT_FLAG | 8;
            case '*':
                return SHIFT_FLAG | 9;
            case '(':
                return SHIFT_FLAG | 10;
            case ')':
                return SHIFT_FLAG | 11;
            default:
                return -1;
        }
    }

    private void tapKey(int evdev) {
        session.sendKey(evdev, 1);
        session.sendKey(evdev, 0);
    }

    private void sendStroke(int stroke) {
        boolean shift = (stroke & SHIFT_FLAG) != 0;
        int code = stroke & 0xff;
        if (shift) {
            session.sendKey(SHIFT, 1);
        }
        session.sendKey(code, 1);
        session.sendKey(code, 0);
        if (shift) {
            session.sendKey(SHIFT, 0);
        }
    }

    /**
     * Types text into the X11 guest. ASCII goes through key strokes; text that
     * cannot be represented on the US layout (Cyrillic and other scripts) is put
     * on the guest clipboard and pasted with Ctrl+V instead.
     */
    private void typeText(String text) {
        if (!session.isInputReady() || text == null || text.isEmpty()) {
            return;
        }
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            if (charStroke(codePoint) < 0) {
                pasteText(text);
                return;
            }
            index += Character.charCount(codePoint);
        }
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            sendStroke(charStroke(codePoint));
            index += Character.charCount(codePoint);
        }
    }

    private void pasteText(String text) {
        WaylandCompositor.setClipboardText(text);
        // Xwayland needs to see the selection change before the paste shortcut.
        main.postDelayed(() -> {
            if (!session.isInputReady()) {
                return;
            }
            session.sendKey(CTRL_LEFT, 1);
            session.sendKey(47, 1);
            session.sendKey(47, 0);
            session.sendKey(CTRL_LEFT, 0);
        }, 80);
    }

    /** Mirrors the IME's composing text into the guest so text appears before a word is committed. */
    private void applyComposing(String next) {
        String previous = composing;
        int prefix = commonPrefixLength(previous, next);
        for (int i = prefix; i < previous.length(); i++) {
            tapKey(KEY_BACKSPACE);
        }
        String suffix = next.substring(prefix);
        if (!suffix.isEmpty()) {
            typeText(suffix);
        }
        composing = next;
    }

    private static int commonPrefixLength(String a, String b) {
        int limit = Math.min(a.length(), b.length());
        int index = 0;
        while (index < limit && a.charAt(index) == b.charAt(index)) {
            index++;
        }
        return index;
    }

    final class GuestInputConnection extends BaseInputConnection {
        GuestInputConnection(InputSurfaceView target) {
            super(target, true);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            String value = text == null ? "" : text.toString();
            String previous = composing;
            composing = "";
            if (value.isEmpty()) {
                // Cancelling a composition leaves the text already typed in the field.
                return true;
            }
            int prefix = commonPrefixLength(previous, value);
            for (int i = prefix; i < previous.length(); i++) {
                tapKey(KEY_BACKSPACE);
            }
            String suffix = value.substring(prefix);
            if (!suffix.isEmpty()) {
                typeText(suffix);
            }
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            applyComposing(text == null ? "" : text.toString());
            return true;
        }

        @Override
        public boolean finishComposingText() {
            composing = "";
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            composing = "";
            for (int i = 0; i < beforeLength; i++) {
                tapKey(KEY_BACKSPACE);
            }
            for (int i = 0; i < afterLength; i++) {
                tapKey(KEY_DELETE);
            }
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            return deleteSurroundingText(beforeLength, afterLength);
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            return host.dispatchKeyEvent(event);
        }

        @Override
        public boolean performEditorAction(int actionCode) {
            tapKey(KEY_ENTER);
            return true;
        }

        @Override
        public CharSequence getTextBeforeCursor(int n, int flags) {
            return composing;
        }

        @Override
        public CharSequence getTextAfterCursor(int n, int flags) {
            return "";
        }

        @Override
        public CharSequence getSelectedText(int flags) {
            return null;
        }
    }
}
