package com.uestcit.download.remote.ui;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Xml;

import com.uestcit.download.remote.ShellBridge;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * UI 层级树与前台应用识别引擎。
 * <p>
 * 优先走 {@link RemoteAccessibilityService}（毫秒级、无磁盘 IO、支持多窗口），
 * 不可用或显式 {@code fallbackUiautomator=true} 时降级至
 * {@code uiautomator dump /dev/tty} 解析 XML 输出同一紧凑 JSON 节点结构。
 */
public class UiHierarchyEngine {

    private static final int DEFAULT_MAX_DEPTH = 16;
    private static final int MAX_XML_NODES = 1500;
    private static final String TMP_DUMP_PATH = "/data/local/tmp/uestcit_ui_dump.xml";

    private static final Pattern BOUNDS_PATTERN =
            Pattern.compile("\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");
    private static final Pattern ACTIVITY_TOP_PATTERN =
            Pattern.compile("ACTIVITY\\s+([a-zA-Z0-9._$]+/[a-zA-Z0-9._$]+)");
    private static final Pattern RESUMED_ACTIVITY_PATTERN =
            Pattern.compile("mResumedActivity:.*?\\s([a-zA-Z0-9._$]+/[a-zA-Z0-9._$]+)");
    private static final Pattern CURRENT_FOCUS_PATTERN =
            Pattern.compile("mCurrentFocus=Window\\{[^}]*\\s([a-zA-Z0-9._$]+/[a-zA-Z0-9._$]+)\\}");
    private static final Pattern FOCUSED_APP_PATTERN =
            Pattern.compile("mFocusedApp=.*?([a-zA-Z0-9._$]+/[a-zA-Z0-9._$]+)");

    private final Context context;
    private final ShellBridge shell;

    public UiHierarchyEngine(Context context, ShellBridge shell) {
        this.context = context.getApplicationContext();
        this.shell = shell;
    }

    public boolean isAccessibilityRunning() {
        return RemoteAccessibilityService.getInstance() != null;
    }

    /**
     * UID 1000 写 {@code Settings.Secure}，无损追加本应用无障碍服务组件到
     * {@code enabled_accessibility_services} 并开启 {@code accessibility_enabled=1}，
     * 绝不覆盖已有无障碍服务。
     */
    public JSONObject enableAccessibility() throws Exception {
        ComponentName target = new ComponentName(
                context.getPackageName(),
                RemoteAccessibilityService.class.getName());
        String targetFull = target.flattenToString();
        ContentResolver cr = context.getContentResolver();

        String existing = Settings.Secure.getString(
                cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        Set<String> services = new LinkedHashSet<>();
        boolean alreadyPresent = false;
        if (existing != null && !existing.trim().isEmpty()) {
            for (String raw : existing.split(":")) {
                String trimmed = raw.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                ComponentName parsed = ComponentName.unflattenFromString(trimmed);
                if (parsed != null && parsed.equals(target)) {
                    alreadyPresent = true;
                    services.add(targetFull);
                } else {
                    services.add(trimmed);
                }
            }
        }
        if (!alreadyPresent) {
            services.add(targetFull);
        }

        StringBuilder joined = new StringBuilder();
        for (String item : services) {
            if (joined.length() > 0) {
                joined.append(':');
            }
            joined.append(item);
        }
        String newValue = joined.toString();

        String writeMethod = "settings_secure";
        try {
            Settings.Secure.putString(
                    cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, newValue);
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
        } catch (SecurityException se) {
            if (shell == null) {
                throw se;
            }
            writeMethod = "shell_settings";
            String escaped = shellSingleQuote(newValue);
            shell.exec("settings put secure enabled_accessibility_services " + escaped
                            + " && settings put secure accessibility_enabled 1",
                    "auto", 8000L, 4096, true);
        }

        // 等待系统绑定无障碍服务（最长 1.5s）
        long deadline = SystemClock.elapsedRealtime() + 1500L;
        while (!isAccessibilityRunning() && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100L);
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("running", isAccessibilityRunning());
        out.put("service", targetFull);
        out.put("enabledServices", newValue);
        out.put("method", writeMethod);
        return out;
    }

    /**
     * 获取当前 UI 节点树，附带前台应用信息。
     */
    public JSONObject getTree(JSONObject params) throws Exception {
        JSONObject p = params != null ? params : new JSONObject();
        boolean onlyInteractive = optBool(p, "onlyInteractive", "only_interactive", false);
        int maxDepth = optInt(p, "maxDepth", "max_depth", DEFAULT_MAX_DEPTH);
        String queryText = optStr(p, "queryText", "query_text", "");
        boolean includeInvisible = optBool(p, "includeInvisible", "include_invisible", false);
        boolean fallbackUiautomator = optBool(
                p, "fallbackUiautomator", "fallback_uiautomator", false);

        JSONObject tree = null;
        if (!fallbackUiautomator) {
            RemoteAccessibilityService svc = RemoteAccessibilityService.getInstance();
            if (svc != null) {
                tree = svc.dumpTree(onlyInteractive, maxDepth, queryText, includeInvisible);
            }
        }

        if (tree == null) {
            tree = dumpViaUiautomator(onlyInteractive, maxDepth, queryText);
        }

        try {
            tree.put("foreground", getForeground());
        } catch (Throwable ignored) {
            // 不因前台读取失败中断 UI 树返回
        }
        return tree;
    }

    /**
     * 综合无障碍事件 + {@code dumpsys activity top} / {@code dumpsys window windows} 解析前台应用与 Activity。
     */
    public JSONObject getForeground() throws Exception {
        String pkg = "";
        String activity = "";
        String source = "none";

        RemoteAccessibilityService svc = RemoteAccessibilityService.getInstance();
        boolean a11yRunning = svc != null;

        // 优先尝试 dumpsys 拿到准确 Activity 组件名
        if (shell != null) {
            String topOut = runShellText("dumpsys activity top", 4000L, 65536);
            String comp = extractFirstGroup(ACTIVITY_TOP_PATTERN, topOut);
            if (comp.isEmpty()) {
                comp = extractFirstGroup(RESUMED_ACTIVITY_PATTERN, topOut);
            }
            if (!comp.isEmpty()) {
                String[] parts = splitComponent(comp);
                pkg = parts[0];
                activity = parts[1];
                source = "dumpsys_activity_top";
            } else {
                String winOut = runShellText("dumpsys window windows", 4000L, 65536);
                comp = extractFirstGroup(CURRENT_FOCUS_PATTERN, winOut);
                if (comp.isEmpty()) {
                    comp = extractFirstGroup(FOCUSED_APP_PATTERN, winOut);
                }
                if (!comp.isEmpty()) {
                    String[] parts = splitComponent(comp);
                    pkg = parts[0];
                    activity = parts[1];
                    source = "dumpsys_window";
                }
            }
        }

        // 结合无障碍实时状态补全或兜底
        if (pkg.isEmpty() && a11yRunning) {
            String activeRootPkg = svc.getActiveRootPackage();
            String lastPkg = RemoteAccessibilityService.getLastForegroundPackage();
            String lastCls = RemoteAccessibilityService.getLastForegroundClass();
            if (!lastPkg.isEmpty()) {
                pkg = lastPkg;
                activity = lastCls;
                source = "accessibility_event";
            } else if (!activeRootPkg.isEmpty()) {
                pkg = activeRootPkg;
                source = "accessibility_root";
            }
        } else if (pkg.isEmpty()) {
            String lastPkg = RemoteAccessibilityService.getLastForegroundPackage();
            if (!lastPkg.isEmpty()) {
                pkg = lastPkg;
                activity = RemoteAccessibilityService.getLastForegroundClass();
                source = "accessibility_cached";
            }
        }

        JSONObject out = new JSONObject();
        out.put("packageName", pkg);
        out.put("activity", activity);
        out.put("component", (!pkg.isEmpty() && !activity.isEmpty()) ? (pkg + "/" + activity) : "");
        out.put("accessibilityRunning", a11yRunning);
        out.put("source", source);
        return out;
    }

    private JSONObject dumpViaUiautomator(boolean onlyInteractive, int maxDepth,
                                          String queryText) throws Exception {
        if (shell == null) {
            throw new IllegalStateException(
                    "AccessibilityService not running and ShellBridge unavailable");
        }
        String xml = "";
        JSONObject r = shell.exec("uiautomator dump /dev/tty", "local_adbd",
                15_000L, 2 * 1024 * 1024, true);
        String out = extractStdout(r);
        int xmlIdx = out.indexOf("<hierarchy");
        if (xmlIdx >= 0) {
            int endIdx = out.lastIndexOf("</hierarchy>");
            xml = endIdx > xmlIdx
                    ? out.substring(xmlIdx, endIdx + "</hierarchy>".length())
                    : out.substring(xmlIdx);
        }

        if (xml.isEmpty()) {
            String cmd = "uiautomator dump " + TMP_DUMP_PATH
                    + " >/dev/null 2>&1 && cat " + TMP_DUMP_PATH
                    + "; rm -f " + TMP_DUMP_PATH;
            JSONObject r2 = shell.exec(cmd, "local_adbd", 15_000L, 2 * 1024 * 1024, true);
            String out2 = extractStdout(r2);
            int idx2 = out2.indexOf("<hierarchy");
            if (idx2 >= 0) {
                int end2 = out2.lastIndexOf("</hierarchy>");
                xml = end2 > idx2
                        ? out2.substring(idx2, end2 + "</hierarchy>".length())
                        : out2.substring(idx2);
            }
        }

        if (xml.isEmpty()) {
            throw new IllegalStateException("uiautomator dump returned empty XML");
        }

        return parseUiautomatorXml(xml, onlyInteractive, maxDepth, queryText);
    }

    /**
     * 解析 {@code uiautomator dump} 输出 XML 为与无障碍路径完全一致的紧凑 JSON 节点结构。
     */
    private JSONObject parseUiautomatorXml(String xml, boolean onlyInteractive,
                                           int maxDepth, String queryText) throws Exception {
        int depthLimit = maxDepth <= 0 ? DEFAULT_MAX_DEPTH : Math.min(maxDepth, 40);
        String qLower = queryText == null ? "" : queryText.trim().toLowerCase(Locale.US);
        boolean filtering = onlyInteractive || !qLower.isEmpty();

        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        parser.setInput(new StringReader(xml));

        List<XmlNodeFrame> stack = new ArrayList<>();
        List<JSONObject> rootNodes = new ArrayList<>();
        int[] nodeCounter = new int[]{0};
        boolean[] truncated = new boolean[]{false};

        int eventType = parser.getEventType();
        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG && "node".equals(parser.getName())) {
                int depth = stack.size();
                XmlNodeFrame frame = new XmlNodeFrame();
                frame.depth = depth;
                frame.id = safeAttr(parser, "resource-id");
                frame.cls = safeAttr(parser, "class");
                frame.text = safeAttr(parser, "text");
                frame.desc = safeAttr(parser, "content-desc");
                frame.pkg = safeAttr(parser, "package");
                frame.bounds = parseBounds(safeAttr(parser, "bounds"));
                frame.clickable = "true".equals(parser.getAttributeValue(null, "clickable"))
                        || "true".equals(parser.getAttributeValue(null, "long-clickable"));
                frame.scrollable = "true".equals(parser.getAttributeValue(null, "scrollable"));
                frame.checked = "true".equals(parser.getAttributeValue(null, "checked"));
                frame.focused = "true".equals(parser.getAttributeValue(null, "focused"));
                frame.enabled = !"false".equals(parser.getAttributeValue(null, "enabled"));
                frame.checkable = "true".equals(parser.getAttributeValue(null, "checkable"));
                frame.editable = frame.cls.contains("EditText");
                stack.add(frame);
            } else if (eventType == XmlPullParser.END_TAG && "node".equals(parser.getName())) {
                if (!stack.isEmpty()) {
                    XmlNodeFrame frame = stack.remove(stack.size() - 1);
                    List<JSONObject> produced = finalizeXmlFrame(
                            frame, depthLimit, onlyInteractive, qLower, filtering,
                            nodeCounter, truncated);
                    if (stack.isEmpty()) {
                        rootNodes.addAll(produced);
                    } else {
                        stack.get(stack.size() - 1).children.addAll(produced);
                    }
                }
            }
            eventType = parser.next();
        }

        JSONArray nodesArr = new JSONArray();
        for (JSONObject n : rootNodes) {
            nodesArr.put(n);
        }

        JSONObject result = new JSONObject();
        result.put("source", "uiautomator");
        result.put("windowCount", 1);
        result.put("nodeCount", nodeCounter[0]);
        result.put("truncated", truncated[0]);
        result.put("nodes", nodesArr);
        return result;
    }

    private List<JSONObject> finalizeXmlFrame(XmlNodeFrame frame,
                                              int depthLimit,
                                              boolean onlyInteractive,
                                              String qLower,
                                              boolean filtering,
                                              int[] nodeCounter,
                                              boolean[] truncated) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        if (frame.depth > depthLimit) {
            return out;
        }
        boolean interactive = frame.clickable || frame.scrollable || frame.editable || frame.checkable;
        boolean selfMatch = true;
        if (onlyInteractive && !interactive) {
            selfMatch = false;
        }
        if (selfMatch && !qLower.isEmpty()) {
            selfMatch = containsIgnoreCase(frame.text, qLower)
                    || containsIgnoreCase(frame.desc, qLower)
                    || containsIgnoreCase(frame.id, qLower)
                    || containsIgnoreCase(frame.cls, qLower);
        }
        if (filtering && !selfMatch) {
            return frame.children;
        }
        if (nodeCounter[0] >= MAX_XML_NODES) {
            truncated[0] = true;
            return out;
        }

        nodeCounter[0]++;
        JSONObject j = new JSONObject();
        j.put("id", frame.id);
        j.put("cls", frame.cls);
        j.put("text", frame.text);
        j.put("desc", frame.desc);
        j.put("pkg", frame.pkg);
        JSONArray b = new JSONArray();
        b.put(frame.bounds[0]);
        b.put(frame.bounds[1]);
        b.put(frame.bounds[2]);
        b.put(frame.bounds[3]);
        j.put("bounds", b);
        JSONArray c = new JSONArray();
        c.put((frame.bounds[0] + frame.bounds[2]) / 2);
        c.put((frame.bounds[1] + frame.bounds[3]) / 2);
        j.put("center", c);
        j.put("clickable", frame.clickable);
        j.put("scrollable", frame.scrollable);
        j.put("checked", frame.checked);
        j.put("focused", frame.focused);
        j.put("enabled", frame.enabled);
        j.put("editable", frame.editable);
        if (!frame.children.isEmpty()) {
            JSONArray kids = new JSONArray();
            for (JSONObject kid : frame.children) {
                kids.put(kid);
            }
            j.put("children", kids);
        }
        out.add(j);
        return out;
    }

    private String runShellText(String cmd, long timeoutMs, int maxBytes) {
        try {
            JSONObject r = shell.exec(cmd, "auto", timeoutMs, maxBytes, false);
            return extractStdout(r);
        } catch (Throwable t) {
            return "";
        }
    }

    static String extractStdout(JSONObject r) {
        if (r == null) {
            return "";
        }
        String s = r.optString("stdout", "");
        if (!s.isEmpty()) {
            return s;
        }
        s = r.optString("output", "");
        if (!s.isEmpty()) {
            return s;
        }
        return r.optString("combined", "");
    }

    private static String extractFirstGroup(Pattern p, String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        Matcher m = p.matcher(text);
        if (m.find() && m.groupCount() >= 1) {
            String g = m.group(1);
            return g == null ? "" : g.trim();
        }
        return "";
    }

    private static String[] splitComponent(String comp) {
        int slash = comp.indexOf('/');
        if (slash <= 0) {
            return new String[]{comp, ""};
        }
        String pkg = comp.substring(0, slash);
        String cls = comp.substring(slash + 1);
        if (cls.startsWith(".")) {
            cls = pkg + cls;
        }
        return new String[]{pkg, cls};
    }

    private static int[] parseBounds(String raw) {
        if (raw != null) {
            Matcher m = BOUNDS_PATTERN.matcher(raw);
            if (m.find()) {
                try {
                    return new int[]{
                            Integer.parseInt(m.group(1)),
                            Integer.parseInt(m.group(2)),
                            Integer.parseInt(m.group(3)),
                            Integer.parseInt(m.group(4))
                    };
                } catch (NumberFormatException ignored) {
                    // fallback
                }
            }
        }
        return new int[]{0, 0, 0, 0};
    }

    private static String safeAttr(XmlPullParser parser, String name) {
        String v = parser.getAttributeValue(null, name);
        return v == null ? "" : v;
    }

    private static boolean containsIgnoreCase(String haystack, String needleLower) {
        return haystack != null && !haystack.isEmpty()
                && haystack.toLowerCase(Locale.US).contains(needleLower);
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

    private static int optInt(JSONObject p, String k1, String k2, int def) {
        if (p.has(k1)) {
            return p.optInt(k1, def);
        }
        if (p.has(k2)) {
            return p.optInt(k2, def);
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

    private static String shellSingleQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static final class XmlNodeFrame {
        int depth;
        String id;
        String cls;
        String text;
        String desc;
        String pkg;
        int[] bounds;
        boolean clickable;
        boolean scrollable;
        boolean checked;
        boolean focused;
        boolean enabled;
        boolean checkable;
        boolean editable;
        final List<JSONObject> children = new ArrayList<>();
    }
}
