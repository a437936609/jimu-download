package com.uestcit.download.remote.ui;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 远程 MCP 无障碍辅助服务：导出紧凑 AI 友好 UI 树、支持中文/Unicode 焦点文本注入及全局导航动作。
 * <p>
 * 严格按路径回收所有 {@link AccessibilityNodeInfo} 与 {@link AccessibilityWindowInfo}，防止内存泄漏。
 */
public class RemoteAccessibilityService extends AccessibilityService {

    private static final int DEFAULT_MAX_DEPTH = 16;
    private static final int ABSOLUTE_MAX_DEPTH = 40;
    private static final int MAX_NODES = 1500;

    private static volatile WeakReference<RemoteAccessibilityService> instanceRef =
            new WeakReference<>(null);

    private static volatile String lastForegroundPackage = "";
    private static volatile String lastForegroundClass = "";
    private static volatile long lastForegroundTimeMs = 0L;

    public static RemoteAccessibilityService getInstance() {
        WeakReference<RemoteAccessibilityService> ref = instanceRef;
        return ref == null ? null : ref.get();
    }

    public static String getLastForegroundPackage() {
        return lastForegroundPackage;
    }

    public static String getLastForegroundClass() {
        return lastForegroundClass;
    }

    public static long getLastForegroundTimeMs() {
        return lastForegroundTimeMs;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instanceRef = new WeakReference<>(this);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence pkgCs = event.getPackageName();
            CharSequence clsCs = event.getClassName();
            String pkg = pkgCs == null ? "" : pkgCs.toString();
            String cls = clsCs == null ? "" : clsCs.toString();
            if (pkg.isEmpty()) {
                return;
            }
            // 跳过本应用悬浮红框 / 系统 Toast 等瞬态遮罩，避免污染前台记录
            if (getPackageName().equals(pkg) && isOverlayViewClass(cls)) {
                return;
            }
            if ("android.widget.Toast$TN".equals(cls) || "android.widget.Toast".equals(cls)) {
                return;
            }
            lastForegroundPackage = pkg;
            if (!cls.isEmpty()) {
                lastForegroundClass = cls;
            }
            lastForegroundTimeMs = System.currentTimeMillis();
        }
    }

    @Override
    public void onInterrupt() {
        // 无语音播报状态需中断
    }

    @Override
    public boolean onUnbind(Intent intent) {
        clearInstanceIfSelf();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        clearInstanceIfSelf();
        super.onDestroy();
    }

    private void clearInstanceIfSelf() {
        WeakReference<RemoteAccessibilityService> ref = instanceRef;
        if (ref != null && ref.get() == this) {
            instanceRef = new WeakReference<>(null);
        }
    }

    private static boolean isOverlayViewClass(String cls) {
        if (cls == null || cls.isEmpty()) {
            return false;
        }
        return cls.contains("RedBorder")
                || "android.widget.FrameLayout".equals(cls)
                || "android.widget.LinearLayout".equals(cls)
                || "android.view.View".equals(cls);
    }

    /**
     * 遍历 {@link #getWindows()}（兜底 {@link #getRootInActiveWindow()}），导出紧凑 AI 友好 JSON UI 树。
     */
    public JSONObject dumpTree(boolean onlyInteractive, int maxDepth,
                               String queryText, boolean includeInvisible) throws Exception {
        int depthLimit = maxDepth <= 0 ? DEFAULT_MAX_DEPTH : Math.min(maxDepth, ABSOLUTE_MAX_DEPTH);
        String qLower = queryText == null ? "" : queryText.trim().toLowerCase(Locale.US);
        DumpCounter counter = new DumpCounter();

        JSONArray windowsOut = new JSONArray();
        JSONArray combinedNodes = new JSONArray();

        List<AccessibilityWindowInfo> windows = null;
        try {
            windows = getWindows();
        } catch (Throwable ignored) {
            // 回落 active window
        }

        if (windows != null && !windows.isEmpty()) {
            for (AccessibilityWindowInfo win : windows) {
                if (win == null) {
                    continue;
                }
                AccessibilityNodeInfo root = null;
                try {
                    root = win.getRoot();
                    if (root == null) {
                        continue;
                    }
                    // 跳过本应用不可点击的全屏红框悬浮层，避免干扰 AI 识别目标画面
                    CharSequence rootPkg = root.getPackageName();
                    if (win.getType() == AccessibilityWindowInfo.TYPE_APPLICATION
                            && getPackageName().equals(rootPkg != null ? rootPkg.toString() : "")
                            && !win.isFocused()
                            && root.getChildCount() == 0) {
                        continue;
                    }
                    List<JSONObject> built = serializeNode(
                            root, 0, depthLimit, onlyInteractive, qLower, includeInvisible, counter);
                    if (built.isEmpty()) {
                        continue;
                    }
                    JSONObject wJson = new JSONObject();
                    wJson.put("windowId", win.getId());
                    wJson.put("type", windowTypeName(win.getType()));
                    wJson.put("layer", win.getLayer());
                    wJson.put("active", win.isActive());
                    wJson.put("focused", win.isFocused());
                    CharSequence title = win.getTitle();
                    if (title != null && title.length() > 0) {
                        wJson.put("title", title.toString());
                    }
                    Rect wb = new Rect();
                    win.getBoundsInScreen(wb);
                    wJson.put("bounds", rectToJson(wb));
                    JSONArray wNodes = new JSONArray();
                    for (JSONObject n : built) {
                        wNodes.put(n);
                        combinedNodes.put(n);
                    }
                    wJson.put("nodes", wNodes);
                    windowsOut.put(wJson);
                } finally {
                    safeRecycle(root);
                    safeRecycle(win);
                }
            }
        }

        if (combinedNodes.length() == 0) {
            AccessibilityNodeInfo activeRoot = null;
            try {
                activeRoot = getRootInActiveWindow();
                if (activeRoot != null) {
                    List<JSONObject> built = serializeNode(
                            activeRoot, 0, depthLimit, onlyInteractive, qLower,
                            includeInvisible, counter);
                    JSONArray wNodes = new JSONArray();
                    for (JSONObject n : built) {
                        wNodes.put(n);
                        combinedNodes.put(n);
                    }
                    if (wNodes.length() > 0) {
                        JSONObject wJson = new JSONObject();
                        wJson.put("type", "active_window");
                        wJson.put("active", true);
                        wJson.put("nodes", wNodes);
                        windowsOut.put(wJson);
                    }
                }
            } finally {
                safeRecycle(activeRoot);
            }
        }

        JSONObject result = new JSONObject();
        result.put("source", "accessibility");
        result.put("windowCount", windowsOut.length());
        result.put("nodeCount", counter.count);
        result.put("truncated", counter.truncated);
        result.put("windows", windowsOut);
        result.put("nodes", combinedNodes);
        return result;
    }

    /**
     * 递归序列化节点；开启 {@code onlyInteractive} 或 {@code queryText} 时折叠非匹配中间容器，保持输出紧凑。
     */
    private List<JSONObject> serializeNode(AccessibilityNodeInfo node,
                                           int depth,
                                           int maxDepth,
                                           boolean onlyInteractive,
                                           String qLower,
                                           boolean includeInvisible,
                                           DumpCounter counter) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        if (node == null || depth > maxDepth) {
            return out;
        }
        if (counter.count >= MAX_NODES) {
            counter.truncated = true;
            return out;
        }

        boolean visible = node.isVisibleToUser();
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (!includeInvisible && !visible) {
            return out;
        }

        List<JSONObject> childResults = new ArrayList<>();
        if (depth < maxDepth) {
            int childCount = node.getChildCount();
            for (int i = 0; i < childCount; i++) {
                if (counter.count >= MAX_NODES) {
                    counter.truncated = true;
                    break;
                }
                AccessibilityNodeInfo child = null;
                try {
                    child = node.getChild(i);
                    if (child != null) {
                        childResults.addAll(serializeNode(
                                child, depth + 1, maxDepth, onlyInteractive, qLower,
                                includeInvisible, counter));
                    }
                } finally {
                    safeRecycle(child);
                }
            }
        }

        String id = safeString(node.getViewIdResourceName());
        String cls = safeString(node.getClassName());
        String text = safeString(node.getText());
        String desc = safeString(node.getContentDescription());
        String pkg = safeString(node.getPackageName());

        boolean clickable = node.isClickable() || node.isLongClickable();
        boolean scrollable = node.isScrollable();
        boolean checked = node.isChecked();
        boolean focused = node.isFocused();
        boolean enabled = node.isEnabled();
        boolean editable = node.isEditable();

        boolean interactive = clickable || scrollable || editable || node.isCheckable();
        boolean filtering = onlyInteractive || !qLower.isEmpty();

        boolean selfMatch = true;
        if (onlyInteractive && !interactive) {
            selfMatch = false;
        }
        if (selfMatch && !qLower.isEmpty()) {
            selfMatch = containsIgnoreCase(text, qLower)
                    || containsIgnoreCase(desc, qLower)
                    || containsIgnoreCase(id, qLower)
                    || containsIgnoreCase(cls, qLower);
        }

        if (filtering && !selfMatch) {
            // 折叠非匹配容器，直接向上提升匹配的子节点
            return childResults;
        }

        if (!includeInvisible && bounds.width() <= 0 && bounds.height() <= 0
                && childResults.isEmpty() && !selfMatch) {
            return out;
        }

        counter.count++;
        JSONObject j = new JSONObject();
        j.put("id", id);
        j.put("cls", cls);
        j.put("text", text);
        j.put("desc", desc);
        j.put("pkg", pkg);
        j.put("bounds", rectToJson(bounds));
        JSONArray center = new JSONArray();
        center.put((bounds.left + bounds.right) / 2);
        center.put((bounds.top + bounds.bottom) / 2);
        j.put("center", center);
        j.put("clickable", clickable);
        j.put("scrollable", scrollable);
        j.put("checked", checked);
        j.put("focused", focused);
        j.put("enabled", enabled);
        j.put("editable", editable);
        if (!childResults.isEmpty()) {
            JSONArray childrenArr = new JSONArray();
            for (JSONObject c : childResults) {
                childrenArr.put(c);
            }
            j.put("children", childrenArr);
        }
        out.add(j);
        return out;
    }

    /**
     * 查找当前输入焦点或可编辑节点，通过 {@code ACTION_SET_TEXT} 注入文本（原生支持中文与 Unicode）。
     */
    public boolean setFocusedText(String text, boolean clearFirst) {
        String input = text == null ? "" : text;
        AccessibilityNodeInfo target = null;
        try {
            target = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (target != null && !target.isEditable()) {
                safeRecycle(target);
                target = null;
            }
            if (target == null) {
                target = findFirstEditableNode();
            }
            if (target == null) {
                return false;
            }

            String finalText = input;
            if (!clearFirst) {
                boolean showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        && target.isShowingHintText();
                CharSequence existing = showingHint ? null : target.getText();
                if (existing != null && existing.length() > 0) {
                    finalText = existing.toString() + input;
                }
            }

            Bundle args = new Bundle();
            args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
            return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } catch (Throwable t) {
            return false;
        } finally {
            safeRecycle(target);
        }
    }

    /**
     * 执行全局系统动作（{@link #GLOBAL_ACTION_BACK} / {@link #GLOBAL_ACTION_HOME} /
     * {@link #GLOBAL_ACTION_RECENTS} / {@link #GLOBAL_ACTION_NOTIFICATIONS}）。
     */
    public boolean performGlobal(int globalAction) {
        try {
            return performGlobalAction(globalAction);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 通过无障碍节点选择器定位并直接触发 {@code ACTION_CLICK}（用于 {@code input.click_node} 可选加速路径）。
     */
    public JSONObject clickNodeBySelector(String text, String textContains,
                                          String resourceId, String contentDesc,
                                          int index) throws Exception {
        List<AccessibilityNodeInfo> matches = new ArrayList<>();
        try {
            collectMatchingNodes(text, textContains, resourceId, contentDesc, matches);
            if (matches.isEmpty() || index < 0 || index >= matches.size()) {
                return null;
            }
            AccessibilityNodeInfo target = matches.get(index);
            Rect bounds = new Rect();
            target.getBoundsInScreen(bounds);
            boolean clicked = performClickOrAncestor(target);
            if (!clicked) {
                return null;
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("matchedCount", matches.size());
            res.put("index", index);
            res.put("x", (bounds.left + bounds.right) / 2);
            res.put("y", (bounds.top + bounds.bottom) / 2);
            res.put("id", safeString(target.getViewIdResourceName()));
            res.put("text", safeString(target.getText()));
            res.put("desc", safeString(target.getContentDescription()));
            return res;
        } finally {
            for (AccessibilityNodeInfo n : matches) {
                safeRecycle(n);
            }
        }
    }

    /**
     * 获取当前活跃窗口根包名（若无障碍可用）。
     */
    public String getActiveRootPackage() {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                return root.getPackageName().toString();
            }
        } catch (Throwable ignored) {
            // ignore
        } finally {
            safeRecycle(root);
        }
        return "";
    }

    private AccessibilityNodeInfo findFirstEditableNode() {
        List<AccessibilityWindowInfo> windows = null;
        try {
            windows = getWindows();
        } catch (Throwable ignored) {
            // ignore
        }
        if (windows != null && !windows.isEmpty()) {
            AccessibilityNodeInfo found = null;
            for (AccessibilityWindowInfo win : windows) {
                if (win == null) {
                    continue;
                }
                AccessibilityNodeInfo root = null;
                try {
                    if (found == null) {
                        root = win.getRoot();
                        if (root != null) {
                            found = searchEditable(root, 0);
                        }
                    }
                } finally {
                    if (root != null && root != found) {
                        safeRecycle(root);
                    }
                    safeRecycle(win);
                }
            }
            if (found != null) {
                return found;
            }
        }
        AccessibilityNodeInfo active = null;
        AccessibilityNodeInfo found = null;
        try {
            active = getRootInActiveWindow();
            if (active != null) {
                found = searchEditable(active, 0);
            }
            return found;
        } finally {
            if (active != null && active != found) {
                safeRecycle(active);
            }
        }
    }

    private AccessibilityNodeInfo searchEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > ABSOLUTE_MAX_DEPTH) {
            return null;
        }
        if (node.isEditable() && node.isVisibleToUser() && node.isEnabled()) {
            return node;
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            AccessibilityNodeInfo hit = searchEditable(child, depth + 1);
            if (hit != null) {
                if (hit != child) {
                    safeRecycle(child);
                }
                return hit;
            }
            safeRecycle(child);
        }
        return null;
    }

    private void collectMatchingNodes(String text, String textContains,
                                      String resourceId, String contentDesc,
                                      List<AccessibilityNodeInfo> out) {
        List<AccessibilityWindowInfo> windows = null;
        try {
            windows = getWindows();
        } catch (Throwable ignored) {
            // ignore
        }
        if (windows != null && !windows.isEmpty()) {
            for (AccessibilityWindowInfo win : windows) {
                if (win == null) {
                    continue;
                }
                AccessibilityNodeInfo root = null;
                try {
                    root = win.getRoot();
                    if (root != null) {
                        searchMatching(root, 0, text, textContains, resourceId, contentDesc, out);
                    }
                } finally {
                    if (root != null && !out.contains(root)) {
                        safeRecycle(root);
                    }
                    safeRecycle(win);
                }
            }
            if (!out.isEmpty()) {
                return;
            }
        }
        AccessibilityNodeInfo active = null;
        try {
            active = getRootInActiveWindow();
            if (active != null) {
                searchMatching(active, 0, text, textContains, resourceId, contentDesc, out);
            }
        } finally {
            if (active != null && !out.contains(active)) {
                safeRecycle(active);
            }
        }
    }

    private void searchMatching(AccessibilityNodeInfo node, int depth,
                                String text, String textContains,
                                String resourceId, String contentDesc,
                                List<AccessibilityNodeInfo> out) {
        if (node == null || depth > ABSOLUTE_MAX_DEPTH || out.size() >= 64) {
            return;
        }
        if (node.isVisibleToUser()
                && matchesSelector(
                safeString(node.getText()),
                safeString(node.getContentDescription()),
                safeString(node.getViewIdResourceName()),
                text, textContains, resourceId, contentDesc)) {
            out.add(node);
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            int sizeBefore = out.size();
            searchMatching(child, depth + 1, text, textContains, resourceId, contentDesc, out);
            boolean kept = out.size() > sizeBefore && out.contains(child);
            if (!kept) {
                safeRecycle(child);
            }
        }
    }

    private static boolean performClickOrAncestor(AccessibilityNodeInfo node) {
        if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true;
        }
        AccessibilityNodeInfo cur = node.getParent();
        int hops = 0;
        while (cur != null && hops < 6) {
            try {
                if (cur.isClickable() && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
                AccessibilityNodeInfo next = cur.getParent();
                safeRecycle(cur);
                cur = next;
                hops++;
            } catch (Throwable t) {
                safeRecycle(cur);
                return false;
            }
        }
        safeRecycle(cur);
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    static boolean matchesSelector(String nodeText, String nodeDesc, String nodeId,
                                   String text, String textContains,
                                   String resourceId, String contentDesc) {
        boolean anyCriteria = false;
        if (text != null && !text.isEmpty()) {
            anyCriteria = true;
            if (!text.equals(nodeText)) {
                return false;
            }
        }
        if (textContains != null && !textContains.isEmpty()) {
            anyCriteria = true;
            String needle = textContains.toLowerCase(Locale.US);
            if (!containsIgnoreCase(nodeText, needle) && !containsIgnoreCase(nodeDesc, needle)) {
                return false;
            }
        }
        if (resourceId != null && !resourceId.isEmpty()) {
            anyCriteria = true;
            if (!resourceId.equals(nodeId)
                    && !nodeId.endsWith(":id/" + resourceId)
                    && !nodeId.endsWith("/" + resourceId)) {
                return false;
            }
        }
        if (contentDesc != null && !contentDesc.isEmpty()) {
            anyCriteria = true;
            if (!contentDesc.equals(nodeDesc)
                    && !containsIgnoreCase(nodeDesc, contentDesc.toLowerCase(Locale.US))) {
                return false;
            }
        }
        return anyCriteria;
    }

    private static JSONArray rectToJson(Rect r) {
        JSONArray a = new JSONArray();
        a.put(r.left);
        a.put(r.top);
        a.put(r.right);
        a.put(r.bottom);
        return a;
    }

    private static String windowTypeName(int type) {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "application";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "input_method";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "system";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "accessibility_overlay";
            case AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER:
                return "split_screen_divider";
            default:
                return "type_" + type;
        }
    }

    private static String safeString(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private static boolean containsIgnoreCase(String haystack, String needleLower) {
        return haystack != null && !haystack.isEmpty()
                && haystack.toLowerCase(Locale.US).contains(needleLower);
    }

    private static void safeRecycle(AccessibilityNodeInfo node) {
        if (node != null) {
            try {
                node.recycle();
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private static void safeRecycle(AccessibilityWindowInfo win) {
        if (win != null) {
            try {
                win.recycle();
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private static final class DumpCounter {
        int count = 0;
        boolean truncated = false;
    }
}
