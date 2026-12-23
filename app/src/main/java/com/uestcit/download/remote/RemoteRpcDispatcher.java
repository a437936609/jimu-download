package com.uestcit.download.remote;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import com.uestcit.download.remote.adb.AdbKeyManager;
import com.uestcit.download.remote.adb.DualCommandExecutor;
import com.uestcit.download.remote.adb.WirelessAdbHelper;
import com.uestcit.download.remote.ops.AppControlEngine;
import com.uestcit.download.remote.ops.FileTransferEngine;
import com.uestcit.download.remote.probe.CallbackWatchManager;
import com.uestcit.download.remote.probe.DynamicProbeEngine;
import com.uestcit.download.remote.ui.RemoteInputEngine;
import com.uestcit.download.remote.ui.ScreenCaptureEngine;
import com.uestcit.download.remote.ui.UiHierarchyEngine;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * 远程 MCP 统一 RPC 路由器：
 * 覆盖 device.* / adb.* / shell.* / screen.capture / ui.* / input.* / app.* / file.* /
 * probe.* / adaptapi.* / reflect.* / watch.events，严格执行三项权限门闸并记录审计日志。
 */
public final class RemoteRpcDispatcher {

    private final Context context;
    private final RemoteMcpConfig config;
    private final PairingSessionManager sessionManager;
    private final RemoteAuditLog auditLog;
    private final WirelessAdbHelper wirelessAdb;
    private final AdbKeyManager adbKeyManager;
    private final DualCommandExecutor dualExecutor;
    private final CapabilityConsentController capabilityConsent;

    private final ScreenCaptureEngine screenCaptureEngine;
    private final UiHierarchyEngine uiHierarchyEngine;
    private final RemoteInputEngine remoteInputEngine;
    private final AppControlEngine appControlEngine;
    private final FileTransferEngine fileTransferEngine;
    private final DynamicProbeEngine dynamicProbeEngine;
    private final CallbackWatchManager callbackWatchManager;

    public RemoteRpcDispatcher(Context context,
                               RemoteMcpConfig config,
                               PairingSessionManager sessionManager,
                               RemoteAuditLog auditLog,
                               WirelessAdbHelper wirelessAdb,
                               AdbKeyManager adbKeyManager,
                               DualCommandExecutor dualExecutor,
                               CapabilityConsentController capabilityConsent) {
        this.context = context.getApplicationContext();
        this.config = config;
        this.sessionManager = sessionManager;
        this.auditLog = auditLog;
        this.wirelessAdb = wirelessAdb;
        this.adbKeyManager = adbKeyManager;
        this.dualExecutor = dualExecutor;
        this.capabilityConsent = capabilityConsent;

        this.screenCaptureEngine = new ScreenCaptureEngine(this.context, dualExecutor);
        this.uiHierarchyEngine = new UiHierarchyEngine(this.context, dualExecutor);
        this.remoteInputEngine = new RemoteInputEngine(this.context, dualExecutor, uiHierarchyEngine);
        this.appControlEngine = new AppControlEngine(this.context);
        this.fileTransferEngine = new FileTransferEngine();
        this.dynamicProbeEngine = new DynamicProbeEngine(this.context);
        this.callbackWatchManager = new CallbackWatchManager(this.context, dynamicProbeEngine);
    }

    public UiHierarchyEngine getUiHierarchyEngine() {
        return uiHierarchyEngine;
    }

    public void clearSessionState() {
        try {
            dynamicProbeEngine.clearHandles();
        } catch (Throwable ignored) {
            // ignore
        }
        if (capabilityConsent != null) {
            capabilityConsent.clearSession();
        }
    }

    private String peerLabel() {
        String peer = sessionManager.snapshot().peerName;
        return peer == null ? "" : peer;
    }

    private void requireWirelessAdbConsentIfNeeded() throws Exception {
        if (capabilityConsent == null) {
            return;
        }
        if (WirelessAdbHelper.isPort5555Open()) {
            return;
        }
        capabilityConsent.requireConsent(
                CapabilityConsentController.Kind.WIRELESS_ADB, peerLabel());
    }

    private void requireAccessibilityConsentIfNeeded() throws Exception {
        if (capabilityConsent == null) {
            return;
        }
        if (uiHierarchyEngine.isAccessibilityRunning()) {
            return;
        }
        capabilityConsent.requireConsent(
                CapabilityConsentController.Kind.ACCESSIBILITY, peerLabel());
    }

    /**
     * 供 LAN GET /screenshot 直接输出原始图片字节。
     */
    public byte[] captureScreenshotBytes(JSONObject rawParams, String[] outMime) throws Exception {
        JSONObject p = normalizeParams(rawParams);
        long startMs = System.currentTimeMillis();
        try {
            byte[] bytes = screenCaptureEngine.captureBytes(p, outMime);
            auditLog.info("rpc", "GET /screenshot ok (" + (bytes == null ? 0 : bytes.length)
                    + "B, " + (System.currentTimeMillis() - startMs) + "ms)");
            return bytes;
        } catch (Exception e) {
            auditLog.error("rpc", "GET /screenshot 失败：" + WirelessAdbHelper.describeThrowable(e));
            throw e;
        }
    }

    /**
     * 构造供 /health、/pair/claim 与 register_pair 共用的非敏感设备元信息。
     */
    public JSONObject buildDeviceMeta() {
        JSONObject meta = new JSONObject();
        try {
            meta.put("deviceName", config.getDeviceName());
            meta.put("manufacturer", Build.MANUFACTURER);
            meta.put("model", Build.MODEL);
            meta.put("product", Build.PRODUCT);
            meta.put("device", Build.DEVICE);
            meta.put("sdkInt", Build.VERSION.SDK_INT);
            meta.put("release", Build.VERSION.RELEASE);
            meta.put("uid", Process.myUid());
            meta.put("isSystemUid", Process.myUid() == Process.SYSTEM_UID);
            meta.put("packageName", context.getPackageName());

            try {
                PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                meta.put("versionName", pi.versionName == null ? "" : pi.versionName);
                meta.put("versionCode", pi.versionCode);
            } catch (Throwable ignored) {
                // ignore
            }

            int[] dims = readDisplaySize();
            meta.put("screenWidth", dims[0]);
            meta.put("screenHeight", dims[1]);
            meta.put("densityDpi", dims[2]);
            meta.put("lanPort", config.getLanPort());

            JSONArray ips = new JSONArray();
            List<String> list = WirelessAdbHelper.getLocalIpv4Addresses();
            for (String ip : list) {
                ips.put(ip);
            }
            meta.put("lanIps", ips);
            meta.put("port5555Open", WirelessAdbHelper.isPort5555Open());
            meta.put("accessibilityRunning", uiHierarchyEngine.isAccessibilityRunning());
            meta.put("allowShell", config.isAllowShell());
            meta.put("allowInput", config.isAllowInput());
            meta.put("allowWrite", config.isAllowWrite());
        } catch (Throwable ignored) {
            // ignore
        }
        return meta;
    }

    /**
     * 执行单条 RPC 请求并返回结构化 JSONObject。异常抛给调用层（HTTP/WS）转错误帧。
     */
    public JSONObject dispatch(String method, JSONObject rawParams) throws Exception {
        if (method == null || method.trim().isEmpty()) {
            throw new IllegalArgumentException("RPC method 不能为空");
        }
        String m = method.trim();
        JSONObject p = normalizeParams(rawParams);
        long startMs = System.currentTimeMillis();

        boolean allowShell = config.isAllowShell();
        boolean allowInput = config.isAllowInput();
        boolean allowWrite = config.isAllowWrite();

        try {
            JSONObject result = route(m, p, allowShell, allowInput, allowWrite);
            long elapsed = System.currentTimeMillis() - startMs;
            if (!"device.ping".equals(m) && !"device.audit_log".equals(m)) {
                auditLog.info("rpc", m + summarizeParams(m, p) + " → ok (" + elapsed + "ms)");
            }
            return result;
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - startMs;
            auditLog.error("rpc", m + summarizeParams(m, p) + " → 失败 (" + elapsed + "ms): "
                    + WirelessAdbHelper.describeThrowable(e));
            throw e;
        }
    }

    private JSONObject route(String m, JSONObject p,
                             boolean allowShell, boolean allowInput, boolean allowWrite)
            throws Exception {
        switch (m) {
            case "device.ping": {
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("pong", true);
                out.put("timeMs", System.currentTimeMillis());
                out.put("remainingSec", sessionManager.getRemainingSeconds());
                return out;
            }
            case "device.info":
                return handleDeviceInfo();
            case "device.audit_log": {
                int limit = Math.max(1, Math.min(RemoteAuditLog.MAX_ENTRIES, p.optInt("limit", 50)));
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("entries", auditLog.toJsonArray(limit));
                return out;
            }
            case "adb.status": {
                JSONObject status = wirelessAdb.getStatus();
                status.put("hasLocalKey", adbKeyManager.hasPersistedKey());
                status.put("inAdbKeysFile", adbKeyManager.isKeyInAdbKeysFile());
                return status;
            }
            case "adb.enable_wireless": {
                requirePermission(allowWrite, "allowWrite", m);
                requireWirelessAdbConsentIfNeeded();
                JSONObject res = wirelessAdb.enableWireless();
                if (p.optBoolean("authorizeKey", true)) {
                    res.put("keyAuth", adbKeyManager.authorizeLocalKey());
                }
                return res;
            }
            case "adb.restore_wireless": {
                requirePermission(allowWrite, "allowWrite", m);
                boolean restoreDebug = p.optBoolean("restoreDebug", true);
                return wirelessAdb.restoreWireless(restoreDebug);
            }
            case "adb.authorize_local_key": {
                requirePermission(allowWrite, "allowWrite", m);
                return adbKeyManager.authorizeLocalKey();
            }
            case "shell.exec": {
                requirePermission(allowShell, "allowShell", m);
                String cmd = p.optString("command", p.optString("cmd", ""));
                String engine = p.optString("engine", DualCommandExecutor.ENGINE_AUTO);
                long timeoutMs = p.optLong("timeoutMs", 15_000L);
                int maxOutputBytes = p.optInt("maxOutputBytes", 256 * 1024);
                boolean autoEnableAdb = p.optBoolean("autoEnableAdb", false);
                if (autoEnableAdb && !allowWrite) {
                    autoEnableAdb = false;
                }
                if (autoEnableAdb) {
                    requireWirelessAdbConsentIfNeeded();
                }
                return dualExecutor.exec(cmd, engine, timeoutMs, maxOutputBytes, autoEnableAdb);
            }
            case "shell.logcat":
            case "app.logcat": {
                requirePermission(allowShell, "allowShell", m);
                if (p.optBoolean("clear", false)) {
                    requirePermission(allowWrite, "allowWrite", m + "(clear)");
                }
                return dualExecutor.logcat(p);
            }
            case "screen.capture":
                return screenCaptureEngine.capture(p);
            case "ui.tree": {
                if (p.optBoolean("enableAccessibility", false)
                        && !uiHierarchyEngine.isAccessibilityRunning()
                        && allowWrite) {
                    try {
                        requireAccessibilityConsentIfNeeded();
                        uiHierarchyEngine.enableAccessibility();
                    } catch (CapabilityConsentController.DeniedException denied) {
                        // 车主拒绝：继续尝试树抓取 / uiautomator 兜底
                        auditLog.warn("consent", denied.getMessage());
                    } catch (Throwable ignored) {
                        // 允许继续尝试树抓取或 uiautomator 兜底
                    }
                }
                return uiHierarchyEngine.getTree(p);
            }
            case "ui.foreground":
                return uiHierarchyEngine.getForeground();
            case "ui.enable_accessibility": {
                requirePermission(allowWrite, "allowWrite", m);
                requireAccessibilityConsentIfNeeded();
                return uiHierarchyEngine.enableAccessibility();
            }
            default:
                break;
        }

        if (m.startsWith("input.")) {
            requirePermission(allowInput, "allowInput", m);
            return remoteInputEngine.dispatch(m, p);
        }
        if (m.startsWith("app.")) {
            return appControlEngine.dispatch(m, p, allowWrite);
        }
        if (m.startsWith("file.")) {
            return fileTransferEngine.dispatch(m, p, allowWrite);
        }
        if (m.startsWith("probe.") || m.startsWith("adaptapi.") || m.startsWith("reflect.")) {
            return dynamicProbeEngine.dispatch(m, p, allowWrite);
        }
        if ("watch.events".equals(m) || m.startsWith("watch.")) {
            return callbackWatchManager.watch(p);
        }

        throw new IllegalArgumentException("不支持的 RPC 方法：" + m);
    }

    private JSONObject handleDeviceInfo() throws Exception {
        JSONObject info = buildDeviceMeta();
        PairingSessionManager.Snapshot snap = sessionManager.snapshot();
        info.put("ok", true);
        info.put("state", snap.stateName());
        info.put("sessionId", snap.sessionId);
        info.put("peerName", snap.peerName);
        info.put("transportMode", snap.transportMode);
        info.put("expiresAt", snap.expiresAtMs);
        info.put("remainingSec", (snap.remainingMs + 999L) / 1000L);
        info.put("relayConfigured", !config.getRelayUrl().isEmpty());
        info.put("adb", wirelessAdb.getStatus());
        return info;
    }

    private static void requirePermission(boolean allowed, String gateName, String method) {
        if (!allowed) {
            throw new SecurityException("车机端已关闭权限开关 " + gateName + "，拒绝执行 " + method);
        }
    }

    /**
     * 将常见 snake_case 参数同步映射为 camelCase（不覆盖已有 camelCase 键），
     * 兼容 Python MCP 与直接 JSON-RPC 两种命名习惯。
     */
    private static JSONObject normalizeParams(JSONObject raw) {
        JSONObject copy = new JSONObject();
        if (raw == null) {
            return copy;
        }
        try {
            java.util.Iterator<String> keys = raw.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                copy.put(k, raw.opt(k));
            }
            aliasKey(copy, "timeout_ms", "timeoutMs");
            aliasKey(copy, "max_output_bytes", "maxOutputBytes");
            aliasKey(copy, "auto_enable_adb", "autoEnableAdb");
            aliasKey(copy, "display_id", "displayId");
            aliasKey(copy, "only_interactive", "onlyInteractive");
            aliasKey(copy, "max_depth", "maxDepth");
            aliasKey(copy, "query_text", "queryText");
            aliasKey(copy, "include_invisible", "includeInvisible");
            aliasKey(copy, "fallback_uiautomator", "fallbackUiautomator");
            aliasKey(copy, "enable_accessibility", "enableAccessibility");
            aliasKey(copy, "duration_ms", "durationMs");
            aliasKey(copy, "clear_first", "clearFirst");
            aliasKey(copy, "long_press", "longPress");
            aliasKey(copy, "package_name", "packageName");
            aliasKey(copy, "chunk_size", "chunkSize");
            aliasKey(copy, "data_base64", "dataBase64");
            aliasKey(copy, "max_bytes", "maxBytes");
            aliasKey(copy, "restore_debug", "restoreDebug");
            aliasKey(copy, "authorize_key", "authorizeKey");
            aliasKey(copy, "max_events", "maxEvents");
            aliasKey(copy, "func_ids", "funcIds");
            aliasKey(copy, "func_id", "funcId");
            aliasKey(copy, "handle_id", "handleId");
            aliasKey(copy, "listener_interface", "listenerInterface");
            aliasKey(copy, "register_method", "registerMethod");
            aliasKey(copy, "unregister_method", "unregisterMethod");
            aliasKey(copy, "class_name", "className");
            aliasKey(copy, "member_filter", "memberFilter");
            aliasKey(copy, "include_constants", "includeConstants");
            aliasKey(copy, "include_inherited", "includeInherited");
            aliasKey(copy, "selection_args", "selectionArgs");
            aliasKey(copy, "catalog_id", "catalogId");
            aliasKey(copy, "factory_class", "factoryClass");
            aliasKey(copy, "obtain_getters", "obtainGetters");
            aliasKey(copy, "arg_types", "argTypes");
            aliasKey(copy, "include_supported_values", "includeSupportedValues");
            aliasKey(copy, "save_handle", "saveHandle");
            aliasKey(copy, "show_hidden", "showHidden");
            aliasKey(copy, "delete_after", "deleteAfter");
            aliasKey(copy, "apk_path", "apkPath");
            aliasKey(copy, "mime_type", "mimeType");
        } catch (Throwable ignored) {
            // ignore
        }
        return copy;
    }

    private static void aliasKey(JSONObject obj, String snakeKey, String camelKey) {
        if (obj.has(snakeKey) && !obj.has(camelKey)) {
            try {
                obj.put(camelKey, obj.opt(snakeKey));
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private int[] readDisplaySize() {
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Display d = wm.getDefaultDisplay();
                if (d != null) {
                    DisplayMetrics dm = new DisplayMetrics();
                    d.getRealMetrics(dm);
                    return new int[]{dm.widthPixels, dm.heightPixels, dm.densityDpi};
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        return new int[]{dm.widthPixels, dm.heightPixels, dm.densityDpi};
    }

    private static String summarizeParams(String method, JSONObject p) {
        if (p == null || p.length() == 0) {
            return "";
        }
        if ("shell.exec".equals(method)) {
            String cmd = p.optString("command", p.optString("cmd", ""));
            return " [" + truncate(cmd, 80) + "]";
        }
        if (method.startsWith("file.")) {
            return " [" + truncate(p.optString("path", ""), 80) + "]";
        }
        if (method.startsWith("app.")) {
            String pkg = p.optString("packageName", p.optString("package", p.optString("path", "")));
            return pkg.isEmpty() ? "" : (" [" + truncate(pkg, 60) + "]");
        }
        if ("input.tap".equals(method) || "input.long_press".equals(method)) {
            return " (" + p.optInt("x", 0) + "," + p.optInt("y", 0) + ")";
        }
        if ("input.keyevent".equals(method)) {
            return " [" + p.optString("key", "") + "]";
        }
        if ("input.text".equals(method)) {
            return " [len=" + p.optString("text", "").length() + "]";
        }
        return "";
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
