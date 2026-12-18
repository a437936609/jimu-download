package com.uestcit.download.remote.adb;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.os.UserManager;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * 免 Settings.apk 无线 ADB 5555 控制器（参考 intent-probe/debug/*）：
 * 直接读写 Global（development_settings_enabled / adb_enabled）、
 * SystemProperties（service.adb.tcp.port / persist.adb.tcp.port）、
 * 清理 no_debugging_features 限制、重启 adbd、快照与恢复、探测本机 5555。
 */
public final class WirelessAdbHelper {

    public static final String KEY_DEV = "development_settings_enabled";
    public static final String KEY_ADB = "adb_enabled";
    public static final String PROP_SERVICE_PORT = "service.adb.tcp.port";
    public static final String PROP_PERSIST_PORT = "persist.adb.tcp.port";
    public static final String RESTRICTION_NO_DEBUG = "no_debugging_features";
    public static final int DEFAULT_ADB_PORT = 5555;

    private static final String PREF_NAME = "remote_mcp_adb_snapshot";
    private static final String KEY_DEBUG_SAVED = "debug_saved";
    private static final String KEY_ORIG_DEV = "orig_dev";
    private static final String KEY_ORIG_ADB = "orig_adb";
    private static final String KEY_PORT_SAVED = "port_saved";
    private static final String KEY_ORIG_SERVICE = "orig_service_port";
    private static final String KEY_ORIG_PERSIST = "orig_persist_port";

    private static final String PERM_WRITE_SECURE = "android.permission.WRITE_SECURE_SETTINGS";
    private static final String PERM_MANAGE_USB = "android.permission.MANAGE_USB";
    private static final long USB_FUNCTION_ADB = 4L;

    private final Context context;
    private final SharedPreferences prefs;

    public WirelessAdbHelper(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public synchronized JSONObject getStatus() {
        JSONObject out = new JSONObject();
        try {
            boolean portOpen = isPort5555Open();
            String devVal = safeGetGlobal(KEY_DEV);
            String adbVal = safeGetGlobal(KEY_ADB);
            String svcPort = safeGetProperty(PROP_SERVICE_PORT);
            String persistPort = safeGetProperty(PROP_PERSIST_PORT);
            String adbdSvc = safeGetProperty("init.svc.adbd");

            out.put("ok", true);
            out.put("uid", Process.myUid());
            out.put("isSystemUid", Process.myUid() == Process.SYSTEM_UID);
            out.put("sdkInt", Build.VERSION.SDK_INT);
            out.put("devEnabled", "1".equals(devVal));
            out.put("devRaw", devVal == null ? "" : devVal);
            out.put("adbEnabled", "1".equals(adbVal));
            out.put("adbRaw", adbVal == null ? "" : adbVal);
            out.put("servicePort", svcPort);
            out.put("persistPort", persistPort);
            out.put("adbdState", adbdSvc);
            out.put("port5555Open", portOpen);
            out.put("hasDebugRestriction", hasDebugRestriction());
            out.put("hasDebugSnapshot", prefs.getBoolean(KEY_DEBUG_SAVED, false));
            out.put("hasPortSnapshot", prefs.getBoolean(KEY_PORT_SAVED, false));
            out.put("writeSecureGranted",
                    context.checkSelfPermission(PERM_WRITE_SECURE) == PackageManager.PERMISSION_GRANTED);
            out.put("manageUsbGranted",
                    context.checkSelfPermission(PERM_MANAGE_USB) == PackageManager.PERMISSION_GRANTED);
            out.put("selinuxDomain", readProcessDomain());

            JSONArray ips = new JSONArray();
            for (String ip : getLocalIpv4Addresses()) {
                ips.put(ip);
            }
            out.put("localIps", ips);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", describeThrowable(e));
            } catch (Exception ignored) {
                // ignore
            }
        }
        return out;
    }

    /**
     * 一键开启无线 ADB 5555（免 Settings.apk）：
     * 1. 若有 no_debugging_features 则清除
     * 2. 快照并写入 Global development_settings_enabled=1 & adb_enabled=1
     * 3. 快照并写入 service.adb.tcp.port=5555（失败退回 persist.adb.tcp.port=5555）
     * 4. 重启 adbd 并轮询等待 127.0.0.1:5555 就绪
     */
    public synchronized JSONObject enableWireless() {
        JSONObject out = new JSONObject();
        try {
            String restrictionNote = clearDebugRestrictionIfNeeded();
            enableDebugGlobalsWithSnapshot();
            enablePort5555WithSnapshot();
            restartAdbd();
            boolean open = waitForPort(true, 18, 350L);

            out.put("ok", open);
            out.put("port5555Open", open);
            out.put("restrictionStatus", restrictionNote);
            out.put("servicePort", safeGetProperty(PROP_SERVICE_PORT));
            out.put("persistPort", safeGetProperty(PROP_PERSIST_PORT));
            out.put("adbdState", safeGetProperty("init.svc.adbd"));
            out.put("devEnabled", "1".equals(safeGetGlobal(KEY_DEV)));
            out.put("adbEnabled", "1".equals(safeGetGlobal(KEY_ADB)));
            out.put("message", open
                    ? "无线 ADB 5555 已开启并监听（127.0.0.1:5555 就绪）"
                    : "端口属性已写入，但 127.0.0.1:5555 暂未监听（请检查 SELinux/adbd 状态）");
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("port5555Open", isPort5555Open());
                out.put("error", describeThrowable(e));
                out.put("message", "开启无线 ADB 失败：" + describeThrowable(e));
            } catch (Exception ignored) {
                // ignore
            }
        }
        return out;
    }

    /**
     * 按首次开启前的快照恢复无线端口（以及可选恢复 Global 调试开关）。
     */
    public synchronized JSONObject restoreWireless(boolean restoreDebugGlobals) {
        JSONObject out = new JSONObject();
        StringBuilder msg = new StringBuilder();
        boolean portRestored = false;
        boolean debugRestored = false;
        try {
            if (prefs.getBoolean(KEY_PORT_SAVED, false)) {
                String origSvc = prefs.getString(KEY_ORIG_SERVICE, "");
                String origPersist = prefs.getString(KEY_ORIG_PERSIST, "");
                restorePortProperties(origSvc, origPersist);
                prefs.edit()
                        .remove(KEY_PORT_SAVED)
                        .remove(KEY_ORIG_SERVICE)
                        .remove(KEY_ORIG_PERSIST)
                        .commit();
                boolean expectOpen = "5555".equals(origSvc.isEmpty() ? origPersist : origSvc);
                waitForPort(expectOpen, 14, 350L);
                portRestored = true;
                msg.append("无线端口已按快照恢复");
            } else {
                msg.append("无端口快照，未修改端口");
            }

            if (restoreDebugGlobals) {
                if (prefs.getBoolean(KEY_DEBUG_SAVED, false)) {
                    String origDev = prefs.getString(KEY_ORIG_DEV, null);
                    String origAdb = prefs.getString(KEY_ORIG_ADB, null);
                    putGlobal(KEY_ADB, origAdb);
                    putGlobal(KEY_DEV, origDev);
                    prefs.edit()
                            .remove(KEY_DEBUG_SAVED)
                            .remove(KEY_ORIG_DEV)
                            .remove(KEY_ORIG_ADB)
                            .commit();
                    debugRestored = true;
                    msg.append("；Global 调试开关已恢复");
                } else {
                    msg.append("；无调试开关快照");
                }
            }

            out.put("ok", true);
            out.put("portRestored", portRestored);
            out.put("debugRestored", debugRestored);
            out.put("port5555Open", isPort5555Open());
            out.put("message", msg.toString());
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("port5555Open", isPort5555Open());
                out.put("error", describeThrowable(e));
                out.put("message", "恢复无线 ADB 失败：" + describeThrowable(e));
            } catch (Exception ignored) {
                // ignore
            }
        }
        return out;
    }

    public boolean hasDebugRestriction() {
        try {
            UserManager um = (UserManager) context.getSystemService(Context.USER_SERVICE);
            return um != null && um.hasUserRestriction(RESTRICTION_NO_DEBUG);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public String clearDebugRestrictionIfNeeded() {
        if (!hasDebugRestriction()) {
            return "无 no_debugging_features 限制";
        }
        try {
            UserManager um = (UserManager) context.getSystemService(Context.USER_SERVICE);
            if (um == null) {
                return "UserManager 不可用";
            }
            Method setRestriction = UserManager.class.getMethod(
                    "setUserRestriction", String.class, boolean.class);
            setRestriction.invoke(um, RESTRICTION_NO_DEBUG, false);
            return hasDebugRestriction()
                    ? "已请求清除 no_debugging_features，但回读仍存在"
                    : "已清除设备策略 no_debugging_features";
        } catch (Throwable t) {
            return "清除 no_debugging_features 失败：" + describeThrowable(t);
        }
    }

    private void enableDebugGlobalsWithSnapshot() throws Exception {
        boolean savedNow = false;
        String origDev = null;
        String origAdb = null;
        if (!prefs.getBoolean(KEY_DEBUG_SAVED, false)) {
            origDev = safeGetGlobal(KEY_DEV);
            origAdb = safeGetGlobal(KEY_ADB);
            if (!prefs.edit()
                    .putString(KEY_ORIG_DEV, origDev)
                    .putString(KEY_ORIG_ADB, origAdb)
                    .putBoolean(KEY_DEBUG_SAVED, true)
                    .commit()) {
                throw new IllegalStateException("保存调试开关原值快照失败");
            }
            savedNow = true;
        }
        try {
            if (!putGlobal(KEY_DEV, "1")) {
                throw new IllegalStateException("写入 Settings.Global." + KEY_DEV + " 返回 false");
            }
            if (!putGlobal(KEY_ADB, "1")) {
                throw new IllegalStateException("写入 Settings.Global." + KEY_ADB + " 返回 false");
            }
            if (!"1".equals(safeGetGlobal(KEY_DEV)) || !"1".equals(safeGetGlobal(KEY_ADB))) {
                throw new IllegalStateException("Global 调试开关回读不一致");
            }
        } catch (Exception e) {
            if (savedNow) {
                try {
                    putGlobal(KEY_ADB, origAdb);
                    putGlobal(KEY_DEV, origDev);
                    prefs.edit().remove(KEY_DEBUG_SAVED).remove(KEY_ORIG_DEV).remove(KEY_ORIG_ADB).commit();
                } catch (Throwable rollbackErr) {
                    e.addSuppressed(rollbackErr);
                }
            }
            throw e;
        }
    }

    private void enablePort5555WithSnapshot() throws Exception {
        boolean savedNow = false;
        String origSvc = safeGetProperty(PROP_SERVICE_PORT);
        String origPersist = safeGetProperty(PROP_PERSIST_PORT);
        if (!prefs.getBoolean(KEY_PORT_SAVED, false)) {
            if (!prefs.edit()
                    .putString(KEY_ORIG_SERVICE, origSvc)
                    .putString(KEY_ORIG_PERSIST, origPersist)
                    .putBoolean(KEY_PORT_SAVED, true)
                    .commit()) {
                throw new IllegalStateException("保存无线端口快照失败");
            }
            savedNow = true;
        } else {
            origSvc = prefs.getString(KEY_ORIG_SERVICE, "");
            origPersist = prefs.getString(KEY_ORIG_PERSIST, "");
        }
        try {
            try {
                setProperty(PROP_SERVICE_PORT, String.valueOf(DEFAULT_ADB_PORT));
            } catch (Exception e) {
                // service 属性受 SELinux 限制且原值为空时退到 persist
                if (safeGetProperty(PROP_SERVICE_PORT).equals(origSvc) && origSvc.isEmpty()) {
                    try {
                        setProperty(PROP_PERSIST_PORT, String.valueOf(DEFAULT_ADB_PORT));
                    } catch (Exception e2) {
                        e2.addSuppressed(e);
                        throw e2;
                    }
                } else {
                    throw e;
                }
            }
            String readBack = safeGetProperty(PROP_SERVICE_PORT);
            if (readBack.isEmpty()) {
                readBack = safeGetProperty(PROP_PERSIST_PORT);
            }
            if (!String.valueOf(DEFAULT_ADB_PORT).equals(readBack)) {
                throw new IllegalStateException("端口属性回读不一致（readBack=" + readBack + "）");
            }
        } catch (Exception e) {
            if (savedNow) {
                try {
                    restorePortProperties(origSvc, origPersist);
                    prefs.edit().remove(KEY_PORT_SAVED).remove(KEY_ORIG_SERVICE).remove(KEY_ORIG_PERSIST).commit();
                } catch (Throwable rollbackErr) {
                    e.addSuppressed(rollbackErr);
                }
            }
            throw e;
        }
    }

    private void restorePortProperties(String origSvc, String origPersist) throws Exception {
        Exception first = null;
        boolean changed = false;
        try {
            if (!origSvc.equals(safeGetProperty(PROP_SERVICE_PORT))) {
                setProperty(PROP_SERVICE_PORT, origSvc);
                changed = true;
            }
        } catch (Exception e) {
            first = e;
        }
        try {
            if (!origPersist.equals(safeGetProperty(PROP_PERSIST_PORT))) {
                setProperty(PROP_PERSIST_PORT, origPersist);
                changed = true;
            }
        } catch (Exception e) {
            if (first == null) {
                first = e;
            } else {
                first.addSuppressed(e);
            }
        }
        if (first != null) {
            throw first;
        }
        if (changed) {
            restartAdbd();
        }
    }

    public void restartAdbd() throws Exception {
        try {
            setProperty("ctl.restart", "adbd");
        } catch (Exception e) {
            if (context.checkSelfPermission(PERM_MANAGE_USB) != PackageManager.PERMISSION_GRANTED) {
                throw e;
            }
            long current = getCurrentUsbFunctions();
            try {
                requestUsbFunctions(current == USB_FUNCTION_ADB ? 0L : USB_FUNCTION_ADB);
                Thread.sleep(1500L);
            } finally {
                requestUsbFunctions(current);
            }
        }
    }

    private long getCurrentUsbFunctions() throws Exception {
        Object usb = context.getSystemService(Context.USB_SERVICE);
        if (usb == null) {
            throw new IllegalStateException("系统未提供 USB 管理服务");
        }
        Object v = usb.getClass().getMethod("getCurrentFunctions").invoke(usb);
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    private void requestUsbFunctions(long functions) throws Exception {
        Object usb = context.getSystemService(Context.USB_SERVICE);
        if (usb == null) {
            throw new IllegalStateException("系统未提供 USB 管理服务");
        }
        usb.getClass().getMethod("setCurrentFunctions", long.class).invoke(usb, functions);
    }

    private String safeGetGlobal(String key) {
        try {
            return Settings.Global.getString(context.getContentResolver(), key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean putGlobal(String key, String value) {
        return Settings.Global.putString(context.getContentResolver(), key, value);
    }

    public static String getProperty(String key) throws Exception {
        Object v = Class.forName("android.os.SystemProperties")
                .getMethod("get", String.class)
                .invoke(null, key);
        return v == null ? "" : String.valueOf(v);
    }

    public static String safeGetProperty(String key) {
        try {
            return getProperty(key);
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static void setProperty(String key, String value) throws Exception {
        Class.forName("android.os.SystemProperties")
                .getMethod("set", String.class, String.class)
                .invoke(null, key, value == null ? "" : value);
    }

    public static boolean isPort5555Open() {
        return isLocalPortOpen(DEFAULT_ADB_PORT, 350);
    }

    public static boolean isLocalPortOpen(int port, int timeoutMs) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), timeoutMs);
            return true;
        } catch (Exception ignored) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    public static boolean waitForPort(boolean expectOpen, int attempts, long intervalMs)
            throws InterruptedException {
        for (int i = 0; i < attempts; i++) {
            if (isPort5555Open() == expectOpen) {
                return true;
            }
            Thread.sleep(intervalMs);
        }
        return false;
    }

    public static String readProcessDomain() {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/attr/current"))) {
            String line = br.readLine();
            return line == null ? "" : line.replace("\u0000", "").trim();
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }

    public static List<String> getLocalIpv4Addresses() {
        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) {
                return Collections.emptyList();
            }
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase();
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.")) {
                        continue;
                    }
                    if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")) {
                        preferred.add(ip);
                    } else {
                        others.add(ip);
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        preferred.addAll(others);
        return preferred;
    }

    public static String describeThrowable(Throwable t) {
        if (t == null) {
            return "";
        }
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        String msg = c.getMessage();
        return (msg == null || msg.isEmpty())
                ? c.getClass().getSimpleName()
                : c.getClass().getSimpleName() + ": " + msg;
    }
}
