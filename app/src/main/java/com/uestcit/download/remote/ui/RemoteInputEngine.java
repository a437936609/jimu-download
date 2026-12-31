package com.uestcit.download.remote.ui;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import com.uestcit.download.remote.ShellBridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 远程操控与输入注入引擎。
 * <p>
 * 主路径反射 {@code android.hardware.input.InputManager.getInstance().injectInputEvent(InputEvent, 2)}
 * （{@code INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH=2}），失败时自动降级到
 * {@link ShellBridge#exec(String, String, long, int, boolean)} 执行 {@code input ...}，
 * 并在返回 JSON 中标注 {@code usedPath}。
 */
public class RemoteInputEngine {

    private static final int INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH = 2;
    private static final long SHELL_INPUT_TIMEOUT_MS = 10_000L;

    private static final Map<String, Integer> KEY_ALIASES = new HashMap<>();

    static {
        KEY_ALIASES.put("BACK", KeyEvent.KEYCODE_BACK);
        KEY_ALIASES.put("HOME", KeyEvent.KEYCODE_HOME);
        KEY_ALIASES.put("RECENTS", KeyEvent.KEYCODE_APP_SWITCH);
        KEY_ALIASES.put("APP_SWITCH", KeyEvent.KEYCODE_APP_SWITCH);
        KEY_ALIASES.put("ENTER", KeyEvent.KEYCODE_ENTER);
        KEY_ALIASES.put("RETURN", KeyEvent.KEYCODE_ENTER);
        KEY_ALIASES.put("DEL", KeyEvent.KEYCODE_DEL);
        KEY_ALIASES.put("BACKSPACE", KeyEvent.KEYCODE_DEL);
        KEY_ALIASES.put("FORWARD_DEL", KeyEvent.KEYCODE_FORWARD_DEL);
        KEY_ALIASES.put("VOLUME_UP", KeyEvent.KEYCODE_VOLUME_UP);
        KEY_ALIASES.put("VOLUME_DOWN", KeyEvent.KEYCODE_VOLUME_DOWN);
        KEY_ALIASES.put("VOLUME_MUTE", KeyEvent.KEYCODE_VOLUME_MUTE);
        KEY_ALIASES.put("MEDIA_NEXT", KeyEvent.KEYCODE_MEDIA_NEXT);
        KEY_ALIASES.put("MEDIA_PREVIOUS", KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        KEY_ALIASES.put("MEDIA_PLAY_PAUSE", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        KEY_ALIASES.put("MEDIA_PLAY", KeyEvent.KEYCODE_MEDIA_PLAY);
        KEY_ALIASES.put("MEDIA_PAUSE", KeyEvent.KEYCODE_MEDIA_PAUSE);
        KEY_ALIASES.put("MEDIA_STOP", KeyEvent.KEYCODE_MEDIA_STOP);
        KEY_ALIASES.put("DPAD_CENTER", KeyEvent.KEYCODE_DPAD_CENTER);
        KEY_ALIASES.put("DPAD_UP", KeyEvent.KEYCODE_DPAD_UP);
        KEY_ALIASES.put("DPAD_DOWN", KeyEvent.KEYCODE_DPAD_DOWN);
        KEY_ALIASES.put("DPAD_LEFT", KeyEvent.KEYCODE_DPAD_LEFT);
        KEY_ALIASES.put("DPAD_RIGHT", KeyEvent.KEYCODE_DPAD_RIGHT);
        KEY_ALIASES.put("TAB", KeyEvent.KEYCODE_TAB);
        KEY_ALIASES.put("ESCAPE", KeyEvent.KEYCODE_ESCAPE);
        KEY_ALIASES.put("ESC", KeyEvent.KEYCODE_ESCAPE);
        KEY_ALIASES.put("PASTE", KeyEvent.KEYCODE_PASTE);
        KEY_ALIASES.put("COPY", KeyEvent.KEYCODE_COPY);
        KEY_ALIASES.put("CUT", KeyEvent.KEYCODE_CUT);
        KEY_ALIASES.put("MENU", KeyEvent.KEYCODE_MENU);
        KEY_ALIASES.put("SEARCH", KeyEvent.KEYCODE_SEARCH);
        KEY_ALIASES.put("POWER", KeyEvent.KEYCODE_POWER);
        KEY_ALIASES.put("WAKEUP", KeyEvent.KEYCODE_WAKEUP);
        KEY_ALIASES.put("SLEEP", KeyEvent.KEYCODE_SLEEP);
        KEY_ALIASES.put("SPACE", KeyEvent.KEYCODE_SPACE);
        KEY_ALIASES.put("MOVE_HOME", KeyEvent.KEYCODE_MOVE_HOME);
        KEY_ALIASES.put("MOVE_END", KeyEvent.KEYCODE_MOVE_END);
    }

    private final Context context;
    private final ShellBridge shell;
    private final UiHierarchyEngine ui;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile Object inputManagerInstance;
    private volatile Method injectMethod;
    private volatile boolean inputManagerInitTried;

    public RemoteInputEngine(Context context, ShellBridge shell, UiHierarchyEngine ui) {
        this.context = context.getApplicationContext();
        this.shell = shell;
        this.ui = ui;
    }

    /**
     * 统一分发 {@code input.*} RPC 请求。
     */
    public JSONObject dispatch(String method, JSONObject params) throws Exception {
        JSONObject p = params != null ? params : new JSONObject();
        String m = method == null ? "" : method.trim().toLowerCase(Locale.US);
        switch (m) {
            case "input.tap":
            case "tap":
                return handleTap(p);
            case "input.long_press":
            case "long_press":
                return handleLongPress(p);
            case "input.swipe":
            case "swipe":
                return handleSwipe(p);
            case "input.keyevent":
            case "keyevent":
                return handleKeyevent(p);
            case "input.back":
            case "back":
                return dispatchKeyCode(KeyEvent.KEYCODE_BACK, "BACK", false);
            case "input.home":
            case "home":
                return dispatchKeyCode(KeyEvent.KEYCODE_HOME, "HOME", false);
            case "input.recents":
            case "recents":
                return dispatchKeyCode(KeyEvent.KEYCODE_APP_SWITCH, "RECENTS", false);
            case "input.text":
            case "text":
                return handleText(p);
            case "input.click_node":
            case "click_node":
                return handleClickNode(p);
            default:
                throw new IllegalArgumentException("Unsupported input method: " + method);
        }
    }

    private JSONObject handleTap(JSONObject p) throws Exception {
        float x = (float) requireDouble(p, "x");
        float y = (float) requireDouble(p, "y");
        long durationMs = clampLong(optLong(p, "durationMs", "duration_ms", 40L), 0L, 10_000L);
        return performTouchTap(x, y, durationMs);
    }

    private JSONObject handleLongPress(JSONObject p) throws Exception {
        float x = (float) requireDouble(p, "x");
        float y = (float) requireDouble(p, "y");
        long durationMs = clampLong(optLong(p, "durationMs", "duration_ms", 700L), 100L, 15_000L);
        return performTouchTap(x, y, durationMs);
    }

    private JSONObject performTouchTap(float x, float y, long durationMs) throws Exception {
        String usedPath;
        if (injectTap(x, y, durationMs)) {
            usedPath = "input_manager";
        } else {
            int xi = Math.round(x);
            int yi = Math.round(y);
            String cmd = durationMs >= 150L
                    ? String.format(Locale.US, "input swipe %d %d %d %d %d",
                    xi, yi, xi, yi, durationMs)
                    : String.format(Locale.US, "input tap %d %d", xi, yi);
            execShellInput(cmd);
            usedPath = "shell_input";
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("x", x);
        out.put("y", y);
        out.put("durationMs", durationMs);
        out.put("usedPath", usedPath);
        return out;
    }

    private JSONObject handleSwipe(JSONObject p) throws Exception {
        float x1 = (float) requireDouble(p, "x1");
        float y1 = (float) requireDouble(p, "y1");
        float x2 = (float) requireDouble(p, "x2");
        float y2 = (float) requireDouble(p, "y2");
        long durationMs = clampLong(optLong(p, "durationMs", "duration_ms", 300L), 10L, 15_000L);
        int defaultSteps = Math.max(8, (int) Math.min(120, durationMs / 16L));
        int steps = clampInt(p.optInt("steps", defaultSteps), 2, 200);

        String usedPath;
        if (injectSwipe(x1, y1, x2, y2, durationMs, steps)) {
            usedPath = "input_manager";
        } else {
            String cmd = String.format(Locale.US, "input swipe %d %d %d %d %d",
                    Math.round(x1), Math.round(y1), Math.round(x2), Math.round(y2), durationMs);
            execShellInput(cmd);
            usedPath = "shell_input";
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("x1", x1);
        out.put("y1", y1);
        out.put("x2", x2);
        out.put("y2", y2);
        out.put("durationMs", durationMs);
        out.put("steps", steps);
        out.put("usedPath", usedPath);
        return out;
    }

    private JSONObject handleKeyevent(JSONObject p) throws Exception {
        Object rawKey = p.has("key") ? p.opt("key")
                : (p.has("keycode") ? p.opt("keycode") : p.opt("keyCode"));
        if (rawKey == null || (JSONObject.NULL != null && JSONObject.NULL.equals(rawKey))) {
            throw new IllegalArgumentException("Missing required parameter: key");
        }
        boolean longPress = optBool(p, "longPress", "long_press", false);
        String keyStr = String.valueOf(rawKey).trim();
        if ("NOTIFICATIONS".equalsIgnoreCase(keyStr)) {
            RemoteAccessibilityService svc = RemoteAccessibilityService.getInstance();
            if (svc != null && svc.performGlobal(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)) {
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("key", "NOTIFICATIONS");
                out.put("usedPath", "accessibility_global");
                return out;
            }
            execShellInput("cmd statusbar expand-notifications");
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("key", "NOTIFICATIONS");
            out.put("usedPath", "shell_statusbar");
            return out;
        }
        int keyCode = resolveKeyCode(rawKey);
        return dispatchKeyCode(keyCode, keyStr, longPress);
    }

    private JSONObject dispatchKeyCode(int keyCode, String keyLabel, boolean longPress)
            throws Exception {
        String usedPath = null;
        if (injectKeyEvent(keyCode, 0, longPress)) {
            usedPath = "input_manager";
        } else {
            // 导航键可走无障碍全局动作兜底，否则回退 shell input keyevent
            if (!longPress) {
                RemoteAccessibilityService svc = RemoteAccessibilityService.getInstance();
                if (svc != null) {
                    int globalAction = mapKeyToGlobalAction(keyCode);
                    if (globalAction > 0 && svc.performGlobal(globalAction)) {
                        usedPath = "accessibility_global";
                    }
                }
            }
            if (usedPath == null) {
                String cmd = longPress
                        ? ("input keyevent --longpress " + keyCode)
                        : ("input keyevent " + keyCode);
                execShellInput(cmd);
                usedPath = "shell_input";
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("key", keyLabel);
        out.put("keyCode", keyCode);
        out.put("longPress", longPress);
        out.put("usedPath", usedPath);
        return out;
    }

    private JSONObject handleText(JSONObject p) throws Exception {
        String text = p.optString("text", "");
        boolean clearFirst = optBool(p, "clearFirst", "clear_first", false);
        boolean submit = p.optBoolean("submit", false);

        String usedPath = null;

        // 路径 1：优先无障碍 ACTION_SET_TEXT，完美支持中文与任意 Unicode
        RemoteAccessibilityService svc = RemoteAccessibilityService.getInstance();
        if (svc != null && svc.setFocusedText(text, clearFirst)) {
            usedPath = "accessibility_set_text";
        }

        // 路径 2：无焦点可编辑节点时，纯 ASCII 走 shell input text，含中文/非 ASCII 走剪贴板 + PASTE(279)
        if (usedPath == null) {
            if (clearFirst) {
                clearFocusedFieldFallback();
            }
            if (text.isEmpty()) {
                usedPath = clearFirst ? "clear_only" : "noop";
            } else if (isPureShellSafeAscii(text)) {
                String encoded = text.replace(" ", "%s");
                execShellInput("input text " + shellSingleQuote(encoded));
                usedPath = "shell_input_text";
            } else {
                setClipboardTextOnMain(text);
                SystemClock.sleep(80L);
                if (injectKeyEvent(KeyEvent.KEYCODE_PASTE, 0, false)) {
                    usedPath = "clipboard_paste_input_manager";
                } else {
                    execShellInput("input keyevent " + KeyEvent.KEYCODE_PASTE);
                    usedPath = "clipboard_paste_shell";
                }
            }
        }

        if (submit) {
            SystemClock.sleep(60L);
            if (!injectKeyEvent(KeyEvent.KEYCODE_ENTER, 0, false)) {
                execShellInput("input keyevent " + KeyEvent.KEYCODE_ENTER);
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("length", text.length());
        out.put("clearFirst", clearFirst);
        out.put("submit", submit);
        out.put("usedPath", usedPath);
        return out;
    }

    private JSONObject handleClickNode(JSONObject p) throws Exception {
        String text = optStr(p, "text", "text", "");
        String textContains = optStr(p, "textContains", "text_contains", "");
        String resourceId = optStr(p, "resourceId", "resource_id", "");
        String contentDesc = optStr(p, "contentDesc", "content_desc", "");
        int index = Math.max(0, p.optInt("index", 0));
        boolean useA11yAction = optBool(
                p, "useAccessibilityAction", "use_accessibility_action", false);

        if (text.isEmpty() && textContains.isEmpty()
                && resourceId.isEmpty() && contentDesc.isEmpty()) {
            throw new IllegalArgumentException(
                    "input.click_node requires at least one selector: text/textContains/resourceId/contentDesc");
        }

        if (useA11yAction) {
            RemoteAccessibilityService svc = RemoteAccessibilityService.getInstance();
            if (svc != null) {
                JSONObject hit = svc.clickNodeBySelector(
                        text, textContains, resourceId, contentDesc, index);
                if (hit != null) {
                    hit.put("usedPath", "accessibility_action");
                    return hit;
                }
            }
        }

        if (ui == null) {
            throw new IllegalStateException("UiHierarchyEngine unavailable");
        }
        JSONObject treeParams = new JSONObject();
        treeParams.put("includeInvisible", false);
        JSONObject tree = ui.getTree(treeParams);
        JSONArray roots = tree.optJSONArray("nodes");
        List<JSONObject> matches = new ArrayList<>();
        collectMatchingJsonNodes(roots, text, textContains, resourceId, contentDesc, matches);

        if (matches.isEmpty()) {
            throw new IllegalArgumentException("No UI node matched selector (text=" + text
                    + ", textContains=" + textContains + ", resourceId=" + resourceId
                    + ", contentDesc=" + contentDesc + ")");
        }
        if (index >= matches.size()) {
            throw new IllegalArgumentException("Matched " + matches.size()
                    + " node(s), but index=" + index + " is out of range");
        }

        JSONObject chosen = matches.get(index);
        JSONArray center = chosen.optJSONArray("center");
        int cx;
        int cy;
        if (center != null && center.length() >= 2) {
            cx = center.optInt(0);
            cy = center.optInt(1);
        } else {
            JSONArray bounds = chosen.optJSONArray("bounds");
            if (bounds == null || bounds.length() < 4) {
                throw new IllegalStateException("Matched UI node has no valid bounds/center");
            }
            cx = (bounds.optInt(0) + bounds.optInt(2)) / 2;
            cy = (bounds.optInt(1) + bounds.optInt(3)) / 2;
        }

        JSONObject tapResult = performTouchTap(cx, cy, 40L);
        JSONObject nodeSummary = new JSONObject();
        nodeSummary.put("id", chosen.optString("id", ""));
        nodeSummary.put("cls", chosen.optString("cls", ""));
        nodeSummary.put("text", chosen.optString("text", ""));
        nodeSummary.put("desc", chosen.optString("desc", ""));
        nodeSummary.put("bounds", chosen.optJSONArray("bounds"));
        nodeSummary.put("center", chosen.optJSONArray("center"));

        tapResult.put("matchedCount", matches.size());
        tapResult.put("index", index);
        tapResult.put("node", nodeSummary);
        tapResult.put("treeSource", tree.optString("source", ""));
        return tapResult;
    }

    private void collectMatchingJsonNodes(JSONArray nodes,
                                          String text, String textContains,
                                          String resourceId, String contentDesc,
                                          List<JSONObject> out) {
        if (nodes == null) {
            return;
        }
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject n = nodes.optJSONObject(i);
            if (n == null) {
                continue;
            }
            if (RemoteAccessibilityService.matchesSelector(
                    n.optString("text", ""),
                    n.optString("desc", ""),
                    n.optString("id", ""),
                    text, textContains, resourceId, contentDesc)) {
                out.add(n);
            }
            JSONArray kids = n.optJSONArray("children");
            if (kids != null) {
                collectMatchingJsonNodes(kids, text, textContains, resourceId, contentDesc, out);
            }
        }
    }

    private void clearFocusedFieldFallback() {
        // 尝试 Ctrl+A 全选后删除，避免遗留旧文本
        if (injectKeyEvent(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON, false)) {
            SystemClock.sleep(30L);
            injectKeyEvent(KeyEvent.KEYCODE_DEL, 0, false);
            SystemClock.sleep(30L);
            return;
        }
        try {
            execShellInput("input keyevent " + KeyEvent.KEYCODE_MOVE_END);
            execShellInput("input keyevent " + KeyEvent.KEYCODE_DEL);
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private void setClipboardTextOnMain(String text) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        Runnable task = () -> {
            try {
                ClipboardManager cm = (ClipboardManager)
                        context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) {
                    throw new IllegalStateException("ClipboardManager unavailable");
                }
                cm.setPrimaryClip(ClipData.newPlainText("remote_mcp", text));
            } catch (Throwable t) {
                err.set(t);
            } finally {
                latch.countDown();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            mainHandler.post(task);
            if (!latch.await(3000L, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Timeout setting clipboard text");
            }
        }
        if (err.get() != null) {
            Throwable t = err.get();
            if (t instanceof Exception) {
                throw (Exception) t;
            }
            throw new RuntimeException(t);
        }
    }

    // ---- InputManager reflection injection ----

    private boolean injectTap(float x, float y, long durationMs) {
        if (!ensureInputManager()) {
            return false;
        }
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = null;
        MotionEvent up = null;
        boolean downInjected = false;
        boolean completed = false;
        try {
            down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
            down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            if (!injectEvent(down)) {
                return false;
            }
            downInjected = true;
            if (durationMs > 0) {
                SystemClock.sleep(durationMs);
            }
            long upTime = SystemClock.uptimeMillis();
            up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0);
            up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            completed = injectEvent(up);
            return completed;
        } catch (Throwable t) {
            return false;
        } finally {
            if (downInjected && !completed) {
                injectPointerCancelQuietly(downTime, x, y);
            }
            if (down != null) {
                down.recycle();
            }
            if (up != null) {
                up.recycle();
            }
        }
    }

    private boolean injectSwipe(float x1, float y1, float x2, float y2,
                                long durationMs, int steps) {
        if (!ensureInputManager()) {
            return false;
        }
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = null;
        MotionEvent up = null;
        boolean downInjected = false;
        boolean completed = false;
        float lastX = x1;
        float lastY = y1;
        try {
            down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0);
            down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            if (!injectEvent(down)) {
                return false;
            }
            downInjected = true;
            long stepSleep = Math.max(1L, durationMs / steps);
            for (int i = 1; i <= steps; i++) {
                float frac = (float) i / (float) steps;
                float cx = x1 + (x2 - x1) * frac;
                float cy = y1 + (y2 - y1) * frac;
                lastX = cx;
                lastY = cy;
                long now = SystemClock.uptimeMillis();
                MotionEvent move = MotionEvent.obtain(
                        downTime, now, MotionEvent.ACTION_MOVE, cx, cy, 0);
                try {
                    move.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                    if (!injectEvent(move)) {
                        return false;
                    }
                } finally {
                    move.recycle();
                }
                if (i < steps) {
                    SystemClock.sleep(stepSleep);
                }
            }
            long upTime = SystemClock.uptimeMillis();
            up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x2, y2, 0);
            up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            completed = injectEvent(up);
            return completed;
        } catch (Throwable t) {
            return false;
        } finally {
            if (downInjected && !completed) {
                injectPointerCancelQuietly(downTime, lastX, lastY);
            }
            if (down != null) {
                down.recycle();
            }
            if (up != null) {
                up.recycle();
            }
        }
    }

    /** DOWN 已注入但手势未正常结束时补 CANCEL，避免 InputDispatcher 指针粘滞导致半死机。 */
    private void injectPointerCancelQuietly(long downTime, float x, float y) {
        MotionEvent cancel = null;
        try {
            cancel = MotionEvent.obtain(
                    downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y, 0);
            cancel.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            injectEvent(cancel);
        } catch (Throwable ignored) {
            // best-effort cleanup
        } finally {
            if (cancel != null) {
                cancel.recycle();
            }
        }
    }

    private boolean injectKeyEvent(int keyCode, int metaState, boolean longPress) {
        if (!ensureInputManager()) {
            return false;
        }
        try {
            long now = SystemClock.uptimeMillis();
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
            if (!injectEvent(down)) {
                return false;
            }
            if (longPress) {
                SystemClock.sleep(600L);
                long repTime = SystemClock.uptimeMillis();
                KeyEvent repeat = new KeyEvent(now, repTime, KeyEvent.ACTION_DOWN, keyCode, 1,
                        metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                        KeyEvent.FLAG_LONG_PRESS, InputDevice.SOURCE_KEYBOARD);
                injectEvent(repeat);
                SystemClock.sleep(100L);
            }
            long upTime = SystemClock.uptimeMillis();
            KeyEvent up = new KeyEvent(now, upTime, KeyEvent.ACTION_UP, keyCode, 0, metaState,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
            return injectEvent(up);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean ensureInputManager() {
        if (inputManagerInitTried) {
            return inputManagerInstance != null && injectMethod != null;
        }
        synchronized (this) {
            if (inputManagerInitTried) {
                return inputManagerInstance != null && injectMethod != null;
            }
            inputManagerInitTried = true;
            try {
                Class<?> imClass = Class.forName("android.hardware.input.InputManager");
                Method getInstance = imClass.getMethod("getInstance");
                Object im = getInstance.invoke(null);
                Method inject = imClass.getMethod("injectInputEvent", InputEvent.class, int.class);
                inputManagerInstance = im;
                injectMethod = inject;
            } catch (Throwable ignored) {
                inputManagerInstance = null;
                injectMethod = null;
            }
            return inputManagerInstance != null && injectMethod != null;
        }
    }

    private boolean injectEvent(InputEvent event) {
        try {
            Object r = injectMethod.invoke(
                    inputManagerInstance, event, INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) {
            return false;
        }
    }

    private void execShellInput(String cmd) throws Exception {
        if (shell == null) {
            throw new IllegalStateException("InputManager injection failed and ShellBridge is null");
        }
        JSONObject res = shell.exec(cmd, "auto", SHELL_INPUT_TIMEOUT_MS, 4096, true);
        if (res != null && res.has("exitCode") && res.optInt("exitCode", 0) != 0) {
            String err = res.optString("stderr", res.optString("output", ""));
            throw new IllegalStateException("Shell input failed (exit="
                    + res.optInt("exitCode") + "): " + err);
        }
    }

    // ---- helpers ----

    static int resolveKeyCode(Object rawKey) {
        if (rawKey instanceof Number) {
            return ((Number) rawKey).intValue();
        }
        String s = String.valueOf(rawKey).trim();
        if (s.isEmpty()) {
            throw new IllegalArgumentException("Empty key value");
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            // 按符号名解析
        }
        String upper = s.toUpperCase(Locale.US);
        if (upper.startsWith("KEYCODE_")) {
            upper = upper.substring("KEYCODE_".length());
        }
        Integer mapped = KEY_ALIASES.get(upper);
        if (mapped != null) {
            return mapped;
        }
        int fromAndroid = KeyEvent.keyCodeFromString("KEYCODE_" + upper);
        if (fromAndroid != KeyEvent.KEYCODE_UNKNOWN) {
            return fromAndroid;
        }
        throw new IllegalArgumentException("Unknown key: " + rawKey);
    }

    private static int mapKeyToGlobalAction(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BACK:
                return AccessibilityService.GLOBAL_ACTION_BACK;
            case KeyEvent.KEYCODE_HOME:
                return AccessibilityService.GLOBAL_ACTION_HOME;
            case KeyEvent.KEYCODE_APP_SWITCH:
                return AccessibilityService.GLOBAL_ACTION_RECENTS;
            default:
                return -1;
        }
    }

    private static boolean isPureShellSafeAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private static double requireDouble(JSONObject p, String key) {
        if (!p.has(key) || p.isNull(key)) {
            throw new IllegalArgumentException("Missing required coordinate: " + key);
        }
        double v = p.optDouble(key, Double.NaN);
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            throw new IllegalArgumentException("Invalid coordinate " + key + "=" + p.opt(key));
        }
        return v;
    }

    private static long optLong(JSONObject p, String k1, String k2, long def) {
        if (p.has(k1)) {
            return p.optLong(k1, def);
        }
        if (p.has(k2)) {
            return p.optLong(k2, def);
        }
        return def;
    }

    private static boolean optBool(JSONObject p, String k1, String k2, boolean def) {
        if (p.has(k1)) {
            return p.optBoolean(k1, def);
        }
        if (p.has(k2)) {
            return p.optBoolean(k2, def);
        }
        return def;
    }

    private static String optStr(JSONObject p, String k1, String k2, String def) {
        if (p.has(k1)) {
            return p.optString(k1, def);
        }
        if (p.has(k2)) {
            return p.optString(k2, def);
        }
        return def;
    }

    private static long clampLong(long v, long min, long max) {
        return Math.max(min, Math.min(max, v));
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String shellSingleQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
