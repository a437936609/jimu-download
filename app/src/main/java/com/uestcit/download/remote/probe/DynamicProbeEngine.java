package com.uestcit.download.remote.probe;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 动态系统探针、AdaptAPI 探测与通用反射求值引擎。
 * <p>
 * 覆盖三组 RPC 能力：
 * <ul>
 *   <li>{@code probe.*}：{@code run}、{@code service_list}、{@code provider_query}、
 *       {@code class_inspect}、{@code broadcast}</li>
 *   <li>{@code adaptapi.*}：{@code catalog_search}、{@code factory_smoke}、
 *       {@code car_function}、{@code batch_scan}、{@code invoke}</li>
 *   <li>{@code reflect.*}：{@code eval}、{@code handles}、{@code release}</li>
 * </ul>
 */
public class DynamicProbeEngine {

    private static final String CATALOG_ASSET_NAME = "invoke-catalog.json";
    private static final int SCAN_CAP = 200;
    private static final int RECEIVER_CAP = 50;
    private static final long BIND_TIMEOUT_MS = 2000L;

    private final Context context;
    private final ReflectSessionStore handles = new ReflectSessionStore();

    private volatile CatalogData cachedCatalog;

    public DynamicProbeEngine(Context context) {
        this.context = context != null ? context.getApplicationContext() : null;
    }

    public void clearHandles() {
        handles.clear();
    }

    ReflectSessionStore getHandles() {
        return handles;
    }

    /**
     * 统一分发 {@code probe.*} / {@code adaptapi.*} / {@code reflect.*} 方法。
     */
    public JSONObject dispatch(String method, JSONObject params, boolean allowWrite)
            throws Exception {
        JSONObject p = params != null ? params : new JSONObject();
        String m = method == null ? "" : method.trim().toLowerCase(Locale.US);
        switch (m) {
            // ---- probe.* ----
            case "probe.run":
                return handleProbeRun(p);
            case "probe.service_list":
                return handleServiceList(p);
            case "probe.provider_query":
                return handleProviderQuery(p);
            case "probe.class_inspect":
                return handleClassInspect(p);
            case "probe.broadcast":
                requireWrite(allowWrite, "probe.broadcast");
                return handleBroadcast(p);

            // ---- adaptapi.* ----
            case "adaptapi.catalog_search":
                return handleCatalogSearch(p);
            case "adaptapi.factory_smoke":
                return handleFactorySmoke(p);
            case "adaptapi.car_function":
                return handleCarFunction(p, allowWrite);
            case "adaptapi.batch_scan":
                return handleBatchScan(p);
            case "adaptapi.invoke":
                return handleAdaptApiInvoke(p, allowWrite);

            // ---- reflect.* ----
            case "reflect.eval":
                return handleReflectEval(p, allowWrite);
            case "reflect.handles":
                return handleReflectHandles();
            case "reflect.release":
                return handleReflectRelease(p);

            default:
                throw new IllegalArgumentException("Unsupported probe/adaptapi/reflect method: " + method);
        }
    }

    // =========================================================================
    // 1. probe.*
    // =========================================================================

    private JSONObject handleProbeRun(JSONObject p) throws Exception {
        requireContext();
        String type = p.optString("type", "").trim().toLowerCase(Locale.US);
        if (type.isEmpty()) {
            throw new IllegalArgumentException("Missing required parameter: type");
        }
        String pkgSubst = optStr(p, "packageName", "package", context.getPackageName());
        String rawTarget = p.optString("target", "");
        String target = rawTarget.replace("{{package}}", pkgSubst);

        StringBuilder log = new StringBuilder();
        JSONObject details = new JSONObject();
        boolean ok = true;

        switch (type) {
            case "package":
                ok = probePackage(target, details, log);
                break;
            case "package_scan":
                ok = probePackageScan(target, details, log);
                break;
            case "binder":
                ok = probeBinder(target, details, log);
                break;
            case "class":
                ok = probeClass(target, details, log);
                break;
            case "platform_hint":
                ok = probePlatformHint(details, log);
                break;
            case "service":
                ok = probeService(target, false, details, log);
                break;
            case "bind_service":
                ok = probeService(target, true, details, log);
                break;
            case "provider":
                ok = probeProvider(target, details, log);
                break;
            case "receiver":
                ok = probeReceiver(target, details, log);
                break;
            case "apk_readable":
                ok = probeApkReadable(target, details, log);
                break;
            case "props":
                ok = probeProps(details, log);
                break;
            case "network":
                ok = probeNetwork(details, log);
                break;
            default:
                throw new IllegalArgumentException("Unsupported probe.run type: " + type);
        }

        JSONObject out = new JSONObject();
        out.put("ok", ok);
        out.put("type", type);
        out.put("target", target);
        out.put("details", details);
        out.put("output", log.toString());
        return out;
    }

    private boolean probePackage(String pkg, JSONObject details, StringBuilder out) throws Exception {
        PackageManager pm = context.getPackageManager();
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, 0);
            ApplicationInfo ai = pi.applicationInfo;
            boolean system = ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            details.put("installed", true);
            details.put("packageName", pi.packageName);
            details.put("versionName", pi.versionName);
            details.put("versionCode", pi.versionCode);
            details.put("enabled", ai != null && ai.enabled);
            details.put("system", system);
            details.put("uid", ai != null ? ai.uid : -1);
            details.put("sourceDir", ai != null ? ai.sourceDir : null);
            int splitCount = (ai != null && ai.splitSourceDirs != null) ? ai.splitSourceDirs.length : 0;
            details.put("splitCount", splitCount);
            out.append("OK installed versionName=").append(pi.versionName)
                    .append(" versionCode=").append(pi.versionCode)
                    .append(" system=").append(system).append('\n');
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            details.put("installed", false);
            out.append("FAIL not installed: ").append(pkg).append('\n');
            return false;
        }
    }

    private boolean probePackageScan(String keywordsCsv, JSONObject details, StringBuilder out)
            throws Exception {
        String[] keys = keywordsCsv.split(",");
        for (int i = 0; i < keys.length; i++) {
            keys[i] = keys[i].trim().toLowerCase(Locale.US);
        }
        PackageManager pm = context.getPackageManager();
        List<PackageInfo> all = pm.getInstalledPackages(0);
        JSONArray hits = new JSONArray();
        int totalHits = 0;
        for (PackageInfo pi : all) {
            String nameLower = pi.packageName.toLowerCase(Locale.US);
            boolean match = keys.length == 0 || (keys.length == 1 && keys[0].isEmpty());
            if (!match) {
                for (String k : keys) {
                    if (!k.isEmpty() && nameLower.contains(k)) {
                        match = true;
                        break;
                    }
                }
            }
            if (!match) {
                continue;
            }
            totalHits++;
            if (hits.length() < SCAN_CAP) {
                JSONObject item = new JSONObject();
                item.put("packageName", pi.packageName);
                item.put("versionName", pi.versionName);
                item.put("versionCode", pi.versionCode);
                hits.put(item);
                out.append(pi.packageName).append("  ").append(pi.versionName).append('\n');
            }
        }
        details.put("installedTotal", all.size());
        details.put("hitCount", totalHits);
        details.put("truncated", totalHits > SCAN_CAP);
        details.put("packages", hits);
        out.append("OK hits=").append(totalHits).append('\n');
        return true;
    }

    private boolean probeBinder(String serviceName, JSONObject details, StringBuilder out)
            throws Exception {
        try {
            IBinder binder = getServiceBinder(serviceName);
            details.put("serviceName", serviceName);
            details.put("found", binder != null);
            if (binder == null) {
                out.append("FAIL binder=null\n");
                return false;
            }
            String desc = null;
            try {
                desc = binder.getInterfaceDescriptor();
            } catch (Throwable ignored) {
                // ignore
            }
            details.put("binderClass", binder.getClass().getName());
            details.put("interfaceDescriptor", desc);
            details.put("isBinderAlive", binder.isBinderAlive());
            details.put("pingBinder", binder.pingBinder());
            out.append("OK binder=").append(binder)
                    .append(" descriptor=").append(desc).append('\n');
            return true;
        } catch (Throwable t) {
            details.put("error", shortEx(t));
            out.append("FAIL ").append(shortEx(t)).append('\n');
            return false;
        }
    }

    private boolean probeClass(String className, JSONObject details, StringBuilder out)
            throws Exception {
        try {
            Class<?> cl = Class.forName(className);
            details.put("found", true);
            details.put("className", cl.getName());
            details.put("superClass", cl.getSuperclass() == null ? null : cl.getSuperclass().getName());
            details.put("isInterface", cl.isInterface());
            out.append("OK Class.forName success: ").append(cl.getName()).append('\n');
            return true;
        } catch (Throwable t) {
            details.put("found", false);
            details.put("error", shortEx(t));
            out.append("FAIL ").append(shortEx(t)).append('\n');
            return false;
        }
    }

    private boolean probePlatformHint(JSONObject details, StringBuilder out) throws Exception {
        boolean prop = classExists("ecarx.car.hardware.property.ECarXCarPropertyManagerBase");
        boolean signal = classExists("ecarx.car.hardware.signal.CarSignalManager");
        boolean cevt = classExists("se.cevt.vehiclesignals.VendorExtensionController");
        boolean adaptCar = classExists("com.ecarx.xui.adaptapi.car.Car");
        int hint = (prop && signal) ? 102 : (cevt ? 101 : 100);
        details.put("propertyManagerBase", prop);
        details.put("carSignalManager", signal);
        details.put("vendorExtensionController", cevt);
        details.put("adaptApiCar", adaptCar);
        details.put("hint", hint);
        out.append("PropertyManagerBase=").append(prop)
                .append(" CarSignalManager=").append(signal)
                .append(" VendorExtensionController=").append(cevt)
                .append(" AdaptAPI.Car=").append(adaptCar)
                .append(" hint=").append(hint).append('\n');
        return true;
    }

    private boolean probeService(String target, boolean doBind,
                                 JSONObject details, StringBuilder out) throws Exception {
        Intent intent = parseLooseIntent(target);
        PackageManager pm = context.getPackageManager();
        List<ResolveInfo> list = pm.queryIntentServices(intent, 0);
        JSONArray services = new JSONArray();
        for (int i = 0; i < Math.min(list.size(), 20); i++) {
            ResolveInfo ri = list.get(i);
            if (ri.serviceInfo != null) {
                JSONObject item = new JSONObject();
                item.put("packageName", ri.serviceInfo.packageName);
                item.put("name", ri.serviceInfo.name);
                item.put("exported", ri.serviceInfo.exported);
                item.put("permission", ri.serviceInfo.permission);
                services.put(item);
                out.append("  ").append(ri.serviceInfo.packageName)
                        .append('/').append(ri.serviceInfo.name).append('\n');
            }
        }
        details.put("resolveCount", list.size());
        details.put("services", services);
        if (list.isEmpty()) {
            out.append("FAIL no services resolved\n");
            return false;
        }
        if (!doBind) {
            out.append("OK resolved=").append(list.size()).append('\n');
            return true;
        }

        // 短超时 bind / 立即在 finally 中 unbind，防止 ServiceConnection 泄漏
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> bindStatus = new AtomicReference<>("timeout");
        AtomicReference<Boolean> hasBinder = new AtomicReference<>(false);
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                bindStatus.set("connected:" + name.flattenToShortString());
                hasBinder.set(service != null);
                latch.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                // ignore
            }
        };
        boolean requested = false;
        try {
            requested = context.bindService(intent, conn, Context.BIND_AUTO_CREATE);
            details.put("bindRequested", requested);
            if (requested) {
                latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable t) {
            bindStatus.set("error:" + shortEx(t));
            details.put("bindError", shortEx(t));
        } finally {
            try {
                context.unbindService(conn);
            } catch (Throwable ignored) {
                // 未连上时 unbind 可能抛错
            }
        }
        details.put("bindResult", bindStatus.get());
        details.put("hasBinder", hasBinder.get());
        out.append("bind requested=").append(requested)
                .append(" result=").append(bindStatus.get()).append('\n');
        return requested && bindStatus.get().startsWith("connected:");
    }

    private boolean probeProvider(String uriStr, JSONObject details, StringBuilder out)
            throws Exception {
        Uri uri = Uri.parse(uriStr);
        try {
            String mimeType = context.getContentResolver().getType(uri);
            details.put("getType", mimeType);
            out.append("getType=").append(mimeType).append('\n');
        } catch (Throwable t) {
            details.put("getTypeError", shortEx(t));
            out.append("getType FAIL: ").append(shortEx(t)).append('\n');
        }

        if (uriStr.contains("settings/")) {
            String[] interesting = {"adb_enabled", "development_settings_enabled", "adb_wifi_enabled"};
            JSONObject settingsMap = new JSONObject();
            for (String key : interesting) {
                try (Cursor c = context.getContentResolver().query(
                        uri, new String[]{"value"}, "name=?", new String[]{key}, null)) {
                    if (c != null && c.moveToFirst()) {
                        String val = c.getString(0);
                        settingsMap.put(key, val);
                        out.append(key).append('=').append(val).append('\n');
                    } else {
                        settingsMap.put(key, JSONObject.NULL);
                        out.append(key).append("=(no row)\n");
                    }
                } catch (Throwable t) {
                    settingsMap.put(key, "ERR:" + shortEx(t));
                    out.append(key).append(" ERR: ").append(shortEx(t)).append('\n');
                }
            }
            details.put("settings", settingsMap);
            return true;
        }

        try (Cursor c = context.getContentResolver().query(uri, null, null, null, null)) {
            if (c == null) {
                details.put("cursorNull", true);
                out.append("FAIL cursor=null\n");
                return false;
            }
            details.put("rowCount", c.getCount());
            JSONArray cols = new JSONArray();
            for (String col : c.getColumnNames()) {
                cols.put(col);
            }
            details.put("columns", cols);
            out.append("OK rows=").append(c.getCount()).append('\n');
            return true;
        } catch (Throwable t) {
            details.put("error", shortEx(t));
            out.append("FAIL ").append(shortEx(t)).append('\n');
            return false;
        }
    }

    private boolean probeReceiver(String action, JSONObject details, StringBuilder out)
            throws Exception {
        Intent intent = new Intent(action);
        List<ResolveInfo> list = context.getPackageManager().queryBroadcastReceivers(intent, 0);
        JSONArray receivers = new JSONArray();
        int n = Math.min(list.size(), RECEIVER_CAP);
        for (int i = 0; i < n; i++) {
            ResolveInfo ri = list.get(i);
            ActivityInfo ai = ri.activityInfo;
            if (ai != null) {
                JSONObject item = new JSONObject();
                item.put("packageName", ai.packageName);
                item.put("name", ai.name);
                item.put("exported", ai.exported);
                item.put("permission", ai.permission);
                receivers.put(item);
                out.append("  ").append(ai.packageName).append('/').append(ai.name).append('\n');
            }
        }
        details.put("resolveCount", list.size());
        details.put("receivers", receivers);
        out.append(list.isEmpty() ? "FAIL none\n" : "OK\n");
        return !list.isEmpty();
    }

    private boolean probeApkReadable(String pkg, JSONObject details, StringBuilder out)
            throws Exception {
        PackageManager pm = context.getPackageManager();
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            JSONArray files = new JSONArray();
            files.put(inspectFileStat("sourceDir", ai.sourceDir, out));
            if (ai.splitSourceDirs != null) {
                for (int i = 0; i < ai.splitSourceDirs.length; i++) {
                    files.put(inspectFileStat("split[" + i + "]", ai.splitSourceDirs[i], out));
                }
            }
            details.put("packageName", pkg);
            details.put("files", files);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            details.put("installed", false);
            out.append("FAIL not installed: ").append(pkg).append('\n');
            return false;
        }
    }

    private static JSONObject inspectFileStat(String label, String path, StringBuilder out)
            throws Exception {
        JSONObject j = new JSONObject();
        j.put("label", label);
        j.put("path", path);
        if (path != null) {
            File f = new File(path);
            j.put("exists", f.exists());
            j.put("canRead", f.canRead());
            j.put("length", f.exists() ? f.length() : -1L);
            out.append(label).append('=').append(path)
                    .append(" exists=").append(f.exists())
                    .append(" canRead=").append(f.canRead())
                    .append(" length=").append(f.exists() ? f.length() : -1L).append('\n');
        }
        return j;
    }

    private boolean probeProps(JSONObject details, StringBuilder out) throws Exception {
        details.put("fingerprint", Build.FINGERPRINT);
        details.put("model", Build.MODEL);
        details.put("device", Build.DEVICE);
        details.put("brand", Build.BRAND);
        details.put("sdkInt", Build.VERSION.SDK_INT);
        String[] keys = {
                "ro.vendor.sw.version",
                "ro.build.type",
                "ro.debuggable",
                "persist.sys.usb.config",
                "service.adb.tcp.port"
        };
        JSONObject props = new JSONObject();
        for (String key : keys) {
            String v = readSystemProperty(key);
            props.put(key, v == null ? JSONObject.NULL : v);
            out.append(key).append('=').append(v == null ? "(null)" : v).append('\n');
        }
        details.put("systemProperties", props);
        return true;
    }

    private boolean probeNetwork(JSONObject details, StringBuilder out) throws Exception {
        JSONArray addrsOut = new JSONArray();
        Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
        if (ifaces != null) {
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        JSONObject item = new JSONObject();
                        item.put("interface", nif.getName());
                        item.put("ip", a.getHostAddress());
                        addrsOut.put(item);
                        out.append(nif.getName()).append(' ').append(a.getHostAddress()).append('\n');
                    }
                }
            }
        }
        details.put("interfaces", addrsOut);
        return addrsOut.length() > 0;
    }

    private JSONObject handleServiceList(JSONObject p) throws Exception {
        String filter = p.optString("filter", "").trim().toLowerCase(Locale.US);
        int limit = clampInt(p.optInt("limit", 500), 1, 2000);
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method listServices = sm.getMethod("listServices");
        String[] all = (String[]) listServices.invoke(null);
        if (all == null) {
            all = new String[0];
        }
        Arrays.sort(all);

        JSONArray matched = new JSONArray();
        int totalMatched = 0;
        for (String svc : all) {
            if (svc == null) {
                continue;
            }
            if (!filter.isEmpty() && !svc.toLowerCase(Locale.US).contains(filter)) {
                continue;
            }
            totalMatched++;
            if (matched.length() < limit) {
                matched.put(svc);
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("total", all.length);
        out.put("matched", totalMatched);
        out.put("returned", matched.length());
        out.put("truncated", totalMatched > matched.length());
        out.put("services", matched);
        return out;
    }

    private JSONObject handleProviderQuery(JSONObject p) throws Exception {
        requireContext();
        String uriStr = p.optString("uri", "").trim();
        if (uriStr.isEmpty()) {
            throw new IllegalArgumentException("Missing required parameter: uri");
        }
        String[] projection = jsonToStringArray(p.optJSONArray("projection"));
        String selection = p.has("selection") && !p.isNull("selection")
                ? p.optString("selection", null) : null;
        JSONArray selArgsJson = p.has("selectionArgs") ? p.optJSONArray("selectionArgs")
                : p.optJSONArray("selection_args");
        String[] selectionArgs = jsonToStringArray(selArgsJson);
        String sortOrder = optNullableStr(p, "sortOrder", "sort_order");
        int limit = clampInt(p.optInt("limit", 100), 1, 500);

        Uri uri = Uri.parse(uriStr);
        JSONArray cols = new JSONArray();
        JSONArray rows = new JSONArray();
        int totalCount;
        boolean truncated = false;

        try (Cursor c = context.getContentResolver().query(
                uri, projection, selection, selectionArgs, sortOrder)) {
            if (c == null) {
                JSONObject out = new JSONObject();
                out.put("ok", false);
                out.put("uri", uriStr);
                out.put("error", "ContentResolver.query returned null cursor");
                return out;
            }
            totalCount = c.getCount();
            String[] colNames = c.getColumnNames();
            for (String col : colNames) {
                cols.put(col);
            }
            int count = 0;
            while (c.moveToNext()) {
                if (count >= limit) {
                    truncated = true;
                    break;
                }
                JSONObject row = new JSONObject();
                for (int i = 0; i < colNames.length; i++) {
                    String colName = colNames[i];
                    int fieldType = c.getType(i);
                    switch (fieldType) {
                        case Cursor.FIELD_TYPE_NULL:
                            row.put(colName, JSONObject.NULL);
                            break;
                        case Cursor.FIELD_TYPE_INTEGER:
                            row.put(colName, c.getLong(i));
                            break;
                        case Cursor.FIELD_TYPE_FLOAT:
                            double dv = c.getDouble(i);
                            row.put(colName, (Double.isNaN(dv) || Double.isInfinite(dv))
                                    ? String.valueOf(dv) : dv);
                            break;
                        case Cursor.FIELD_TYPE_BLOB:
                            byte[] blob = c.getBlob(i);
                            int slice = Math.min(blob == null ? 0 : blob.length, 256);
                            JSONObject bj = new JSONObject();
                            bj.put("type", "blob");
                            bj.put("length", blob == null ? 0 : blob.length);
                            if (blob != null && slice > 0) {
                                bj.put("base64", Base64.encodeToString(
                                        blob, 0, slice, Base64.NO_WRAP));
                            }
                            row.put(colName, bj);
                            break;
                        case Cursor.FIELD_TYPE_STRING:
                        default:
                            row.put(colName, c.getString(i));
                            break;
                    }
                }
                rows.put(row);
                count++;
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("uri", uriStr);
        out.put("totalCount", totalCount);
        out.put("returned", rows.length());
        out.put("truncated", truncated);
        out.put("columns", cols);
        out.put("rows", rows);
        return out;
    }

    private JSONObject handleClassInspect(JSONObject p) throws Exception {
        String className = optStr(p, "className", "class_name", "").trim();
        if (className.isEmpty()) {
            throw new IllegalArgumentException("Missing required parameter: className");
        }
        String memberFilter = optStr(p, "memberFilter", "member_filter", "");
        boolean includeConstants = optBool(p, "includeConstants", "include_constants", true);
        boolean includeInherited = optBool(p, "includeInherited", "include_inherited", false);
        int limit = clampInt(p.optInt("limit", 200), 1, 1000);

        Map<String, Object> raw = inspectClassRaw(
                className, memberFilter, includeConstants, includeInherited, limit);
        return (JSONObject) JsonCoercer.toJsonValue(raw);
    }

    /**
     * 纯 Java 类内省核心实现（返回标准 {@link Map}/{@link List}，同时支撑 RPC 与纯 JVM 单元测试）。
     */
    public static Map<String, Object> inspectClassRaw(String className,
                                                      String memberFilter,
                                                      boolean includeConstants,
                                                      boolean includeInherited,
                                                      int limit) throws Exception {
        Class<?> cls = JsonCoercer.resolveType(className);
        String filterLower = memberFilter == null ? "" : memberFilter.trim().toLowerCase(Locale.US);
        int cap = clampInt(limit, 1, 1000);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("className", cls.getName());
        out.put("simpleName", cls.getSimpleName());
        out.put("modifiers", Modifier.toString(cls.getModifiers()));
        out.put("isInterface", cls.isInterface());
        out.put("isEnum", cls.isEnum());
        out.put("isAbstract", Modifier.isAbstract(cls.getModifiers()));
        out.put("superClass", cls.getSuperclass() == null ? null : cls.getSuperclass().getName());

        List<String> interfaces = new ArrayList<>();
        for (Class<?> iface : cls.getInterfaces()) {
            interfaces.add(iface.getName());
        }
        out.put("interfaces", interfaces);

        // 构造器
        List<Map<String, Object>> ctors = new ArrayList<>();
        for (Constructor<?> c : cls.getDeclaredConstructors()) {
            if (c.isSynthetic()) {
                continue;
            }
            String sig = formatConstructorSig(c);
            if (!filterLower.isEmpty() && !sig.toLowerCase(Locale.US).contains(filterLower)) {
                continue;
            }
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("modifiers", Modifier.toString(c.getModifiers()));
            cm.put("paramTypes", classNames(c.getParameterTypes()));
            cm.put("signature", sig);
            ctors.add(cm);
        }
        out.put("constructors", ctors);

        // 方法（去重，支持 includeInherited）
        List<Method> collectedMethods = new ArrayList<>();
        Set<String> seenMethodKeys = new HashSet<>();
        if (includeInherited) {
            for (Method m : cls.getMethods()) {
                addMethodUnique(m, seenMethodKeys, collectedMethods);
            }
            Class<?> cur = cls;
            while (cur != null && cur != Object.class) {
                for (Method m : cur.getDeclaredMethods()) {
                    addMethodUnique(m, seenMethodKeys, collectedMethods);
                }
                cur = cur.getSuperclass();
            }
        } else {
            for (Method m : cls.getDeclaredMethods()) {
                addMethodUnique(m, seenMethodKeys, collectedMethods);
            }
        }
        Collections.sort(collectedMethods, (a, b) -> {
            int cmp = a.getName().compareTo(b.getName());
            return cmp != 0 ? cmp : Integer.compare(a.getParameterCount(), b.getParameterCount());
        });

        List<Map<String, Object>> methodsOut = new ArrayList<>();
        int totalMatchedMethods = 0;
        for (Method m : collectedMethods) {
            if (m.isSynthetic() || m.isBridge()) {
                continue;
            }
            String sig = formatMethodSig(m);
            if (!filterLower.isEmpty()
                    && !m.getName().toLowerCase(Locale.US).contains(filterLower)
                    && !sig.toLowerCase(Locale.US).contains(filterLower)) {
                continue;
            }
            totalMatchedMethods++;
            if (methodsOut.size() < cap) {
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("name", m.getName());
                mm.put("modifiers", Modifier.toString(m.getModifiers()));
                mm.put("returnType", m.getReturnType().getName());
                mm.put("paramTypes", classNames(m.getParameterTypes()));
                mm.put("signature", sig);
                mm.put("declaringClass", m.getDeclaringClass().getName());
                methodsOut.add(mm);
            }
        }
        out.put("methodCount", totalMatchedMethods);
        out.put("methodsTruncated", totalMatchedMethods > methodsOut.size());
        out.put("methods", methodsOut);

        // 静态常量字段及其值与十六进制表示
        if (includeConstants) {
            List<Field> collectedFields = new ArrayList<>();
            Set<String> seenFields = new HashSet<>();
            if (includeInherited) {
                for (Field f : cls.getFields()) {
                    if (seenFields.add(f.getName())) {
                        collectedFields.add(f);
                    }
                }
                Class<?> cur = cls;
                while (cur != null && cur != Object.class) {
                    for (Field f : cur.getDeclaredFields()) {
                        if (seenFields.add(f.getName())) {
                            collectedFields.add(f);
                        }
                    }
                    cur = cur.getSuperclass();
                }
            } else {
                for (Field f : cls.getDeclaredFields()) {
                    if (seenFields.add(f.getName())) {
                        collectedFields.add(f);
                    }
                }
            }
            Collections.sort(collectedFields, (a, b) -> a.getName().compareTo(b.getName()));

            List<Map<String, Object>> constantsOut = new ArrayList<>();
            int totalMatchedConsts = 0;
            for (Field f : collectedFields) {
                if (f.isSynthetic() || !Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                if (!filterLower.isEmpty()
                        && !f.getName().toLowerCase(Locale.US).contains(filterLower)) {
                    continue;
                }
                totalMatchedConsts++;
                if (constantsOut.size() < cap) {
                    Map<String, Object> fm = new LinkedHashMap<>();
                    fm.put("name", f.getName());
                    fm.put("type", f.getType().getName());
                    fm.put("modifiers", Modifier.toString(f.getModifiers()));
                    fm.put("declaringClass", f.getDeclaringClass().getName());
                    try {
                        f.setAccessible(true);
                        Object v = f.get(null);
                        if (v instanceof Integer || v instanceof Long
                                || v instanceof Short || v instanceof Byte) {
                            fm.put("value", v);
                            fm.put("hex", JsonCoercer.formatHex(v, ((Number) v).longValue()));
                        } else if (v instanceof Float) {
                            float fv = (Float) v;
                            fm.put("value", (Float.isNaN(fv) || Float.isInfinite(fv))
                                    ? String.valueOf(fv) : fv);
                        } else if (v instanceof Double) {
                            double dv = (Double) v;
                            fm.put("value", (Double.isNaN(dv) || Double.isInfinite(dv))
                                    ? String.valueOf(dv) : dv);
                        } else if (v instanceof Boolean || v instanceof String || v == null) {
                            fm.put("value", v);
                        } else {
                            fm.put("value", String.valueOf(v));
                        }
                    } catch (Throwable t) {
                        fm.put("error", shortEx(t));
                    }
                    constantsOut.add(fm);
                }
            }
            out.put("constantCount", totalMatchedConsts);
            out.put("constantsTruncated", totalMatchedConsts > constantsOut.size());
            out.put("constants", constantsOut);
        }

        return out;
    }

    private JSONObject handleBroadcast(JSONObject p) throws Exception {
        requireContext();
        Intent intent = JsonCoercer.coerceIntent(p);
        if ((intent.getAction() == null || intent.getAction().isEmpty())
                && intent.getComponent() == null) {
            throw new IllegalArgumentException(
                    "probe.broadcast requires at least action or component");
        }
        String permission = optNullableStr(p, "permission", "receiverPermission");
        boolean ordered = p.optBoolean("ordered", false);

        List<ResolveInfo> list = context.getPackageManager().queryBroadcastReceivers(intent, 0);
        JSONArray receivers = new JSONArray();
        for (int i = 0; i < Math.min(list.size(), RECEIVER_CAP); i++) {
            ResolveInfo ri = list.get(i);
            if (ri.activityInfo != null) {
                JSONObject item = new JSONObject();
                item.put("packageName", ri.activityInfo.packageName);
                item.put("name", ri.activityInfo.name);
                item.put("exported", ri.activityInfo.exported);
                item.put("permission", ri.activityInfo.permission);
                receivers.put(item);
            }
        }

        if (ordered) {
            context.sendOrderedBroadcast(intent, permission);
        } else if (permission != null && !permission.isEmpty()) {
            context.sendBroadcast(intent, permission);
        } else {
            context.sendBroadcast(intent);
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("action", intent.getAction());
        out.put("package", intent.getPackage());
        out.put("component", intent.getComponent() == null
                ? null : intent.getComponent().flattenToString());
        out.put("ordered", ordered);
        out.put("receiverCount", list.size());
        out.put("resolvedReceivers", receivers);
        return out;
    }

    // =========================================================================
    // 2. adaptapi.*
    // =========================================================================

    private JSONObject handleCatalogSearch(JSONObject p) throws Exception {
        CatalogData catalog = getOrLoadCatalog();
        String factory = p.optString("factory", "").trim();
        String domain = p.optString("domain", "").trim();
        String query = p.optString("query", "").trim().toLowerCase(Locale.US);
        String risk = p.optString("risk", "").trim().toLowerCase(Locale.US);
        String trust = p.optString("trust", "").trim().toLowerCase(Locale.US);
        String kind = p.optString("kind", "").trim().toLowerCase(Locale.US);
        int limit = clampInt(p.optInt("limit", 50), 1, 200);
        int offset = Math.max(0, p.optInt("offset", 0));

        JSONArray matchedEntries = new JSONArray();
        int totalMatched = 0;

        for (CatalogItem item : catalog.items) {
            if (!factory.isEmpty() && !factory.equalsIgnoreCase(item.factory)) {
                continue;
            }
            if (!domain.isEmpty() && !domain.equalsIgnoreCase(item.domain)) {
                continue;
            }
            if (!risk.isEmpty() && !risk.equalsIgnoreCase(item.risk)) {
                continue;
            }
            if (!trust.isEmpty() && !trust.equalsIgnoreCase(item.trust)) {
                continue;
            }
            if (!kind.isEmpty() && !kind.equalsIgnoreCase(item.kind)) {
                continue;
            }
            if (!query.isEmpty() && !item.searchHaystack.contains(query)) {
                continue;
            }
            if (totalMatched >= offset && matchedEntries.length() < limit) {
                matchedEntries.put(item.raw);
            }
            totalMatched++;
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("version", catalog.version);
        out.put("totalEntries", catalog.items.size());
        out.put("matched", totalMatched);
        out.put("offset", offset);
        out.put("returned", matchedEntries.length());
        out.put("entries", matchedEntries);
        out.put("factories", new JSONArray(catalog.factories));
        out.put("domains", new JSONArray(catalog.domains));
        return out;
    }

    private JSONObject handleFactorySmoke(JSONObject p) throws Exception {
        requireContext();
        String factoryArg = optStr(p, "factoryClass", "factory_class", "");
        if (factoryArg.isEmpty()) {
            factoryArg = p.optString("factory", "Car");
        }
        boolean saveHandle = optBool(p, "saveHandle", "save_handle", false);

        String fqcn = AdaptApiBridge.resolveFactoryFqcn(factoryArg);
        StringBuilder log = new StringBuilder();
        FactoryOpenResult opened = openAdaptApiFactory(fqcn, log);

        JSONObject out = new JSONObject();
        out.put("factory", factoryArg);
        out.put("factoryClass", fqcn);
        out.put("typed", opened.typed);

        if (opened.root == null) {
            out.put("ok", false);
            out.put("error", "Factory create returned null");
            out.put("log", log.toString());
            return out;
        }

        out.put("ok", true);
        out.put("rootClass", opened.root.getClass().getName());
        if (saveHandle) {
            out.put("handleId", handles.put(opened.root, "adaptapi:" + factoryArg));
        }

        // 探测根对象上所有无参 getter 返回的子接口状态
        JSONArray subInterfaces = new JSONArray();
        Set<String> seen = new HashSet<>();
        Method[] methods = opened.root.getClass().getMethods();
        Arrays.sort(methods, (a, b) -> a.getName().compareTo(b.getName()));
        for (Method m : methods) {
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            String name = m.getName();
            if (!name.startsWith("get") || "getClass".equals(name) || !seen.add(name)) {
                continue;
            }
            Class<?> retType = m.getReturnType();
            if (retType == void.class || retType.isPrimitive() || retType == String.class) {
                continue;
            }
            JSONObject sub = new JSONObject();
            sub.put("getter", name);
            sub.put("returnType", retType.getName());
            try {
                Object val = m.invoke(opened.root);
                sub.put("nonNull", val != null);
                sub.put("runtimeClass", val == null ? JSONObject.NULL : val.getClass().getName());
            } catch (Throwable t) {
                sub.put("nonNull", false);
                sub.put("error", shortEx(t));
            }
            subInterfaces.put(sub);
        }

        out.put("subInterfaces", subInterfaces);
        out.put("log", log.toString());
        return out;
    }

    private JSONObject handleCarFunction(JSONObject p, boolean allowWrite) throws Exception {
        requireContext();
        String op = p.optString("op", "read").trim().toLowerCase(Locale.US);
        if ("write".equals(op) || "roundtrip".equals(op)) {
            requireWrite(allowWrite, "adaptapi.car_function(" + op + ")");
        }
        Object rawFuncId = p.has("funcId") ? p.opt("funcId") : p.opt("func_id");
        if (rawFuncId == null || (JSONObject.NULL != null && JSONObject.NULL.equals(rawFuncId))) {
            throw new IllegalArgumentException("Missing required parameter: funcId");
        }
        int funcId = JsonCoercer.parseIntFlexible(rawFuncId);
        Integer zone = (p.has("zone") && !p.isNull("zone") && !String.valueOf(p.opt("zone")).trim().isEmpty())
                ? JsonCoercer.parseIntFlexible(p.opt("zone")) : null;
        boolean customize = p.optBoolean("customize", false);

        StringBuilder log = new StringBuilder();
        Object fn = openCarFunctionObject(log);
        if (fn == null) {
            throw new IllegalStateException("Car / ICarFunction unavailable: " + log);
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("op", op);
        out.put("funcId", funcId);
        out.put("funcIdHex", hex32(funcId));
        out.put("zone", zone == null ? JSONObject.NULL : zone);
        out.put("customize", customize);

        switch (op) {
            case "read": {
                if (customize) {
                    float fv = invokeGetCustomizeFunctionValue(fn, funcId, zone);
                    out.put("value", (Float.isNaN(fv) || Float.isInfinite(fv))
                            ? String.valueOf(fv) : fv);
                } else {
                    int iv = invokeGetFunctionValue(fn, funcId, zone);
                    out.put("value", iv);
                    out.put("valueHex", hex32(iv));
                }
                try {
                    Object sup = invokeIsFunctionSupported(fn, funcId, zone);
                    out.put("supported", sup == null ? JSONObject.NULL : String.valueOf(sup));
                } catch (Throwable ignored) {
                    // ignore
                }
                break;
            }
            case "supported": {
                Object sup = invokeIsFunctionSupported(fn, funcId, zone);
                out.put("status", sup == null ? JSONObject.NULL : String.valueOf(sup));
                try {
                    int[] vals = invokeGetSupportedFunctionValues(fn, funcId, zone);
                    putIntArrayWithHex(out, "supportedValues", "supportedValuesHex", vals);
                } catch (Throwable t) {
                    out.put("supportedValuesError", shortEx(t));
                }
                try {
                    int[] zones = invokeGetSupportedFunctionZones(fn, funcId);
                    putIntArrayWithHex(out, "supportedZones", "supportedZonesHex", zones);
                } catch (Throwable t) {
                    out.put("supportedZonesError", shortEx(t));
                }
                break;
            }
            case "write": {
                if (!p.has("value") || p.isNull("value")) {
                    throw new IllegalArgumentException("write op requires parameter: value");
                }
                if (customize) {
                    try {
                        out.put("beforeValue", invokeGetCustomizeFunctionValue(fn, funcId, zone));
                    } catch (Throwable ignored) {
                        // ignore
                    }
                    float fv = JsonCoercer.parseFloatFlexible(p.opt("value"));
                    Object writeRet = invokeSetCustomizeFunctionValue(fn, funcId, zone, fv);
                    out.put("writtenValue", fv);
                    out.put("result", JsonCoercer.serializeResult(writeRet, 2));
                } else {
                    try {
                        int before = invokeGetFunctionValue(fn, funcId, zone);
                        out.put("beforeValue", before);
                        out.put("beforeValueHex", hex32(before));
                    } catch (Throwable ignored) {
                        // ignore
                    }
                    int iv = JsonCoercer.parseIntFlexible(p.opt("value"));
                    Object writeRet = invokeSetFunctionValue(fn, funcId, zone, iv);
                    out.put("writtenValue", iv);
                    out.put("writtenValueHex", hex32(iv));
                    out.put("result", JsonCoercer.serializeResult(writeRet, 2));
                }
                break;
            }
            case "roundtrip": {
                if (!p.has("value") || p.isNull("value")) {
                    throw new IllegalArgumentException("roundtrip op requires parameter: value");
                }
                long settleMs = clampLong(optLong(p, "settleMs", "settle_ms", 150L), 0L, 3000L);
                if (customize) {
                    float before = invokeGetCustomizeFunctionValue(fn, funcId, zone);
                    float fv = JsonCoercer.parseFloatFlexible(p.opt("value"));
                    Object writeRet = invokeSetCustomizeFunctionValue(fn, funcId, zone, fv);
                    if (settleMs > 0) {
                        SystemClock.sleep(settleMs);
                    }
                    Object fnAfter = openCarFunctionObject(new StringBuilder());
                    float after = invokeGetCustomizeFunctionValue(
                            fnAfter != null ? fnAfter : fn, funcId, zone);
                    out.put("beforeValue", before);
                    out.put("writtenValue", fv);
                    out.put("afterValue", after);
                    out.put("writeResult", JsonCoercer.serializeResult(writeRet, 2));
                    out.put("matched", Math.abs(after - fv) < 1e-4f);
                } else {
                    int before = invokeGetFunctionValue(fn, funcId, zone);
                    int iv = JsonCoercer.parseIntFlexible(p.opt("value"));
                    Object writeRet = invokeSetFunctionValue(fn, funcId, zone, iv);
                    if (settleMs > 0) {
                        SystemClock.sleep(settleMs);
                    }
                    Object fnAfter = openCarFunctionObject(new StringBuilder());
                    int after = invokeGetFunctionValue(
                            fnAfter != null ? fnAfter : fn, funcId, zone);
                    out.put("beforeValue", before);
                    out.put("beforeValueHex", hex32(before));
                    out.put("writtenValue", iv);
                    out.put("writtenValueHex", hex32(iv));
                    out.put("afterValue", after);
                    out.put("afterValueHex", hex32(after));
                    out.put("writeResult", JsonCoercer.serializeResult(writeRet, 2));
                    out.put("matched", after == iv);
                }
                break;
            }
            default:
                throw new IllegalArgumentException(
                        "Unsupported adaptapi.car_function op: " + op);
        }

        out.put("log", log.toString());
        return out;
    }

    private JSONObject handleBatchScan(JSONObject p) throws Exception {
        requireContext();
        JSONArray funcIdsJson = p.has("funcIds") ? p.optJSONArray("funcIds")
                : p.optJSONArray("func_ids");
        if (funcIdsJson == null || funcIdsJson.length() == 0) {
            throw new IllegalArgumentException("adaptapi.batch_scan requires non-empty funcIds[]");
        }
        List<Integer> funcIds = new ArrayList<>(funcIdsJson.length());
        for (int i = 0; i < funcIdsJson.length(); i++) {
            funcIds.add(JsonCoercer.parseIntFlexible(funcIdsJson.get(i)));
        }

        JSONArray zonesJson = p.optJSONArray("zones");
        List<Integer> explicitZones = new ArrayList<>();
        if (zonesJson != null) {
            for (int i = 0; i < zonesJson.length(); i++) {
                Object z = zonesJson.get(i);
                if (z == null || (JSONObject.NULL != null && JSONObject.NULL.equals(z))) {
                    explicitZones.add(null);
                } else {
                    explicitZones.add(JsonCoercer.parseIntFlexible(z));
                }
            }
        }
        boolean includeSupportedValues = optBool(
                p, "includeSupportedValues", "include_supported_values", false);
        boolean autoZones = optBool(p, "autoZones", "auto_zones", false);
        boolean customize = p.optBoolean("customize", false);

        StringBuilder log = new StringBuilder();
        Object fn = openCarFunctionObject(log);
        if (fn == null) {
            throw new IllegalStateException("Car / ICarFunction unavailable: " + log);
        }

        JSONArray results = new JSONArray();
        for (int funcId : funcIds) {
            int[] supportedZones = null;
            if (includeSupportedValues || (autoZones && explicitZones.isEmpty())) {
                try {
                    supportedZones = invokeGetSupportedFunctionZones(fn, funcId);
                } catch (Throwable ignored) {
                    // ignore
                }
            }

            List<Integer> scanZones;
            if (!explicitZones.isEmpty()) {
                scanZones = explicitZones;
            } else if (autoZones && supportedZones != null && supportedZones.length > 0) {
                scanZones = new ArrayList<>(supportedZones.length);
                for (int z : supportedZones) {
                    scanZones.add(z);
                }
            } else {
                scanZones = Collections.singletonList(null);
            }

            for (Integer zone : scanZones) {
                JSONObject cell = new JSONObject();
                cell.put("funcId", funcId);
                cell.put("funcIdHex", hex32(funcId));
                cell.put("zone", zone == null ? JSONObject.NULL : zone);
                try {
                    Object sup = invokeIsFunctionSupported(fn, funcId, zone);
                    cell.put("supported", sup == null ? JSONObject.NULL : String.valueOf(sup));
                } catch (Throwable t) {
                    cell.put("supportedError", shortEx(t));
                }
                try {
                    if (customize) {
                        float fv = invokeGetCustomizeFunctionValue(fn, funcId, zone);
                        cell.put("value", (Float.isNaN(fv) || Float.isInfinite(fv))
                                ? String.valueOf(fv) : fv);
                    } else {
                        int iv = invokeGetFunctionValue(fn, funcId, zone);
                        cell.put("value", iv);
                        cell.put("valueHex", hex32(iv));
                    }
                } catch (Throwable t) {
                    cell.put("valueError", shortEx(t));
                }
                if (includeSupportedValues) {
                    try {
                        int[] vals = invokeGetSupportedFunctionValues(fn, funcId, zone);
                        putIntArrayWithHex(cell, "supportedValues", "supportedValuesHex", vals);
                    } catch (Throwable t) {
                        cell.put("supportedValuesError", shortEx(t));
                    }
                    if (supportedZones != null) {
                        putIntArrayWithHex(cell, "supportedZones", "supportedZonesHex", supportedZones);
                    }
                }
                results.put(cell);
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("funcCount", funcIds.size());
        out.put("zoneCount", explicitZones.isEmpty() ? 1 : explicitZones.size());
        out.put("cellCount", results.length());
        out.put("results", results);
        return out;
    }

    private JSONObject handleAdaptApiInvoke(JSONObject p, boolean allowWrite) throws Exception {
        requireContext();
        String catalogId = optStr(p, "catalogId", "catalog_id", "").trim();
        boolean saveHandle = optBool(p, "saveHandle", "save_handle", false);
        int maxDepth = clampInt(optInt(p, "maxDepth", "max_depth", 3), 0, 6);

        String factoryClass;
        String[] obtainGetters;
        String methodName;
        JSONArray argTypesJson;
        JSONArray argsJson;
        String risk;

        if (!catalogId.isEmpty()) {
            CatalogData catalog = getOrLoadCatalog();
            CatalogItem item = catalog.byId.get(catalogId);
            if (item == null) {
                throw new IllegalArgumentException("Unknown catalogId: " + catalogId);
            }
            risk = item.risk;
            boolean isRead = "read".equalsIgnoreCase(risk);
            if (!isRead) {
                requireWrite(allowWrite, "adaptapi.invoke(catalogId=" + catalogId + ", risk=" + risk + ")");
            }
            if ("factory_smoke".equals(item.kind)) {
                JSONObject sp = new JSONObject();
                sp.put("factoryClass", item.factoryClass);
                sp.put("factory", item.factory);
                sp.put("saveHandle", saveHandle);
                return handleFactorySmoke(sp);
            }
            if ("icar_function".equals(item.kind) && (item.method == null || item.method.isEmpty())) {
                JSONObject cf = new JSONObject();
                cf.put("op", p.optString("op", isRead ? "read" : "write"));
                if (p.has("funcId")) {
                    cf.put("funcId", p.opt("funcId"));
                } else if (item.raw.has("funcId")) {
                    cf.put("funcId", item.raw.opt("funcId"));
                }
                if (p.has("zone")) {
                    cf.put("zone", p.opt("zone"));
                } else if (item.raw.has("zone")) {
                    cf.put("zone", item.raw.opt("zone"));
                }
                if (p.has("value")) {
                    cf.put("value", p.opt("value"));
                } else if (item.raw.has("value")) {
                    cf.put("value", item.raw.opt("value"));
                }
                cf.put("customize", p.optBoolean("customize", item.raw.optBoolean("customize", false)));
                return handleCarFunction(cf, allowWrite);
            }

            factoryClass = item.factoryClass;
            obtainGetters = jsonToStringArray(item.raw.optJSONArray("obtainGetters"));
            methodName = p.has("method") ? p.optString("method", item.method) : item.method;
            argTypesJson = p.has("argTypes") ? p.optJSONArray("argTypes")
                    : item.raw.optJSONArray("argTypes");
            argsJson = p.has("args") ? p.optJSONArray("args")
                    : item.raw.optJSONArray("defaultArgs");
        } else {
            boolean declaredReadOnly = optBool(p, "readOnly", "read_only", false);
            if (!declaredReadOnly) {
                requireWrite(allowWrite, "adaptapi.invoke(free-form without readOnly=true)");
            }
            risk = declaredReadOnly ? "read" : "write";
            String f = optStr(p, "factoryClass", "factory_class", "");
            if (f.isEmpty()) {
                f = p.optString("factory", "Car");
            }
            factoryClass = AdaptApiBridge.resolveFactoryFqcn(f);
            JSONArray gettersJson = p.has("obtainGetters") ? p.optJSONArray("obtainGetters")
                    : p.optJSONArray("obtain_getters");
            obtainGetters = jsonToStringArray(gettersJson);
            methodName = p.optString("method", "").trim();
            argTypesJson = p.has("argTypes") ? p.optJSONArray("argTypes")
                    : p.optJSONArray("arg_types");
            argsJson = p.optJSONArray("args");
        }

        StringBuilder log = new StringBuilder();
        FactoryOpenResult opened = openAdaptApiFactory(factoryClass, log);
        if (opened.root == null) {
            throw new IllegalStateException("Failed to create factory " + factoryClass + ": " + log);
        }

        Object target = opened.root;
        if (obtainGetters != null) {
            for (String getter : obtainGetters) {
                if (getter == null || getter.isEmpty() || "create".equals(getter)) {
                    continue;
                }
                Method gm = findMethodExact(target.getClass(), getter, new Class<?>[0]);
                if (gm == null) {
                    throw new NoSuchMethodException("Missing getter " + getter + "() on "
                            + target.getClass().getName());
                }
                target = invokeMethodUnwrapped(gm, target, new Object[0]);
                log.append(getter).append("() -> ")
                        .append(target == null ? "null" : target.getClass().getName()).append('\n');
                if (target == null) {
                    throw new IllegalStateException(getter + "() returned null");
                }
            }
        }

        Object resultObj;
        if (methodName == null || methodName.isEmpty()) {
            // 仅 obtain 子接口对象本身
            resultObj = target;
        } else {
            resultObj = invokeDynamic(target.getClass(), target, methodName, argTypesJson, argsJson);
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        if (!catalogId.isEmpty()) {
            out.put("catalogId", catalogId);
        }
        out.put("factoryClass", factoryClass);
        out.put("targetClass", target.getClass().getName());
        out.put("method", methodName);
        out.put("risk", risk);
        out.put("resultType", resultObj == null ? "null" : resultObj.getClass().getName());
        out.put("result", JsonCoercer.serializeResult(resultObj, maxDepth));
        if (saveHandle && resultObj != null) {
            out.put("handleId", handles.put(resultObj,
                    "adaptapi:" + (methodName == null || methodName.isEmpty() ? factoryClass : methodName)));
        }
        out.put("log", log.toString());
        return out;
    }

    // =========================================================================
    // 3. reflect.*
    // =========================================================================

    private JSONObject handleReflectEval(JSONObject p, boolean allowWrite) throws Exception {
        boolean readOnly = optBool(p, "readOnly", "read_only", false);
        boolean explicitWrite = p.optBoolean("write", false);
        if (explicitWrite || !readOnly) {
            requireWrite(allowWrite, "reflect.eval");
        }

        JSONObject rootSpec = p.optJSONObject("root");
        if (rootSpec == null) {
            throw new IllegalArgumentException("reflect.eval requires parameter: root");
        }
        boolean saveHandle = optBool(p, "saveHandle", "save_handle", false);
        int maxDepth = clampInt(optInt(p, "maxDepth", "max_depth", 3), 0, 6);

        JSONArray stepTrace = new JSONArray();
        JSONObject savedHandles = new JSONObject();

        Object current = evaluateRoot(rootSpec, stepTrace);

        JSONArray steps = p.optJSONArray("steps");
        if (steps != null) {
            for (int i = 0; i < steps.length(); i++) {
                JSONObject step = steps.getJSONObject(i);
                if (current == null) {
                    throw new IllegalStateException("Step #" + i + " cannot run on null target");
                }
                String fieldName = step.optString("field", "").trim();
                String stepMethod = step.optString("method", "").trim();
                if (!fieldName.isEmpty()) {
                    current = readFieldValue(current, fieldName);
                    stepTrace.put("field:" + fieldName + " -> " + describeObj(current));
                } else if (!stepMethod.isEmpty()) {
                    JSONArray argTypesJson = step.has("argTypes") ? step.optJSONArray("argTypes")
                            : step.optJSONArray("arg_types");
                    JSONArray argsJson = step.optJSONArray("args");
                    current = invokeOnTargetOrClass(current, stepMethod, argTypesJson, argsJson);
                    stepTrace.put("call:" + stepMethod + " -> " + describeObj(current));
                } else {
                    throw new IllegalArgumentException(
                            "Step #" + i + " must specify either 'method' or 'field'");
                }

                String saveAs = optStr(step, "saveAs", "save_as", "").trim();
                if (!saveAs.isEmpty() && current != null) {
                    String hid = handles.put(current, "reflect:" + saveAs);
                    savedHandles.put(saveAs, hid);
                }
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("resultType", current == null ? "null" : current.getClass().getName());
        out.put("result", JsonCoercer.serializeResult(current, maxDepth));
        if (saveHandle && current != null) {
            out.put("handleId", handles.put(current, "reflect:result"));
        }
        if (savedHandles.length() > 0) {
            out.put("savedHandles", savedHandles);
        }
        out.put("stepTrace", stepTrace);
        return out;
    }

    private Object evaluateRoot(JSONObject root, JSONArray trace) throws Exception {
        String kind = root.optString("kind", "").trim().toLowerCase(Locale.US);
        String className = optStr(root, "className", "class_name", "").trim();
        String serviceName = optStr(root, "serviceName", "service_name", "").trim();
        String handleId = optStr(root, "handleId", "handle_id", "").trim();
        String methodName = root.optString("method", "").trim();
        JSONArray argTypesJson = root.has("argTypes") ? root.optJSONArray("argTypes")
                : root.optJSONArray("arg_types");
        JSONArray argsJson = root.optJSONArray("args");

        Object target;
        switch (kind) {
            case "class_static": {
                if (className.isEmpty()) {
                    throw new IllegalArgumentException("root.kind=class_static requires className");
                }
                Class<?> cls = JsonCoercer.resolveType(className);
                trace.put("class_static:" + cls.getName());
                if (!methodName.isEmpty()) {
                    target = invokeDynamic(cls, null, methodName, argTypesJson, argsJson);
                    trace.put("staticCall:" + methodName + " -> " + describeObj(target));
                } else {
                    target = cls;
                }
                return target;
            }
            case "context_service": {
                requireContext();
                if (serviceName.isEmpty()) {
                    throw new IllegalArgumentException(
                            "root.kind=context_service requires serviceName");
                }
                target = context.getSystemService(serviceName);
                trace.put("context_service:" + serviceName + " -> " + describeObj(target));
                break;
            }
            case "service_binder": {
                if (serviceName.isEmpty()) {
                    throw new IllegalArgumentException(
                            "root.kind=service_binder requires serviceName");
                }
                IBinder binder = getServiceBinder(serviceName);
                if (binder == null) {
                    throw new IllegalStateException("ServiceManager.getService(" + serviceName + ") returned null");
                }
                target = binder;
                if (!className.isEmpty()) {
                    String stubName = className.endsWith("$Stub") ? className : (className + "$Stub");
                    Class<?> stubCls;
                    try {
                        stubCls = JsonCoercer.resolveType(stubName);
                    } catch (ClassNotFoundException e) {
                        stubCls = JsonCoercer.resolveType(className);
                    }
                    Method asInterface = findMethodExact(stubCls, "asInterface",
                            new Class<?>[]{IBinder.class});
                    if (asInterface == null) {
                        throw new NoSuchMethodException("asInterface(IBinder) missing on " + stubCls.getName());
                    }
                    target = invokeMethodUnwrapped(asInterface, null, new Object[]{binder});
                    trace.put("service_binder:" + serviceName + " as " + stubCls.getName()
                            + " -> " + describeObj(target));
                } else {
                    trace.put("service_binder:" + serviceName + " -> " + describeObj(target));
                }
                break;
            }
            case "new_instance": {
                if (className.isEmpty()) {
                    throw new IllegalArgumentException("root.kind=new_instance requires className");
                }
                Class<?> cls = JsonCoercer.resolveType(className);
                target = constructDynamic(cls, argTypesJson, argsJson);
                trace.put("new_instance:" + cls.getName() + " -> " + describeObj(target));
                break;
            }
            case "handle": {
                if (handleId.isEmpty()) {
                    throw new IllegalArgumentException("root.kind=handle requires handleId");
                }
                target = handles.get(handleId);
                if (target == null) {
                    throw new IllegalArgumentException("Handle not found or expired: " + handleId);
                }
                trace.put("handle:" + handleId + " -> " + describeObj(target));
                break;
            }
            default:
                throw new IllegalArgumentException("Unsupported root.kind: " + kind);
        }

        if (!methodName.isEmpty()) {
            if (target == null) {
                throw new IllegalStateException("Cannot call " + methodName + " on null root target");
            }
            target = invokeOnTargetOrClass(target, methodName, argTypesJson, argsJson);
            trace.put("rootCall:" + methodName + " -> " + describeObj(target));
        }
        return target;
    }

    private JSONObject handleReflectHandles() throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("count", handles.size());
        out.put("maxHandles", handles.getMaxHandles());
        out.put("ttlMs", handles.getTtlMs());
        out.put("handles", handles.list());
        return out;
    }

    private JSONObject handleReflectRelease(JSONObject p) throws Exception {
        boolean all = p.optBoolean("all", false);
        JSONObject out = new JSONObject();
        if (all) {
            int before = handles.size();
            handles.clear();
            out.put("ok", true);
            out.put("releasedCount", before);
            out.put("remaining", 0);
            return out;
        }
        String handleId = optStr(p, "handleId", "handle_id", "").trim();
        if (handleId.isEmpty()) {
            throw new IllegalArgumentException("reflect.release requires handleId or all=true");
        }
        boolean released = handles.release(handleId);
        out.put("ok", true);
        out.put("handleId", handleId);
        out.put("released", released);
        out.put("remaining", handles.size());
        return out;
    }

    // =========================================================================
    // AdaptAPI / ICarFunction 内部桥接（类型安全优先 + 反射兜底）
    // =========================================================================

    private FactoryOpenResult openAdaptApiFactory(String fqcn, StringBuilder log) {
        FactoryOpenResult res = new FactoryOpenResult();
        try {
            Object typedRoot = AdaptApiBridge.createTypedFactory(context, fqcn, log);
            if (typedRoot != null) {
                res.root = typedRoot;
                res.typed = true;
                return res;
            }
        } catch (Throwable t) {
            log.append("TypedFactory bridge skipped: ").append(shortEx(t)).append('\n');
        }

        try {
            Class<?> cls = Class.forName(fqcn);
            Method create = findMethodExact(cls, "create", new Class<?>[]{Context.class});
            if (create == null) {
                log.append("MISSING create(Context) on ").append(fqcn).append('\n');
                return res;
            }
            res.root = invokeMethodUnwrapped(create, null,
                    new Object[]{context.getApplicationContext()});
            log.append("reflect ").append(fqcn).append(".create -> ")
                    .append(res.root == null ? "null" : res.root.getClass().getName()).append('\n');
        } catch (Throwable t) {
            log.append("reflect create FAIL: ").append(shortEx(t)).append('\n');
        }
        return res;
    }

    Object openCarFunctionObject(StringBuilder log) {
        try {
            Object typedFn = AdaptApiBridge.openTypedCarFunction(context, log);
            if (typedFn != null) {
                return typedFn;
            }
        } catch (Throwable t) {
            if (log != null) {
                log.append("TypedCarFunction skipped: ").append(shortEx(t)).append('\n');
            }
        }
        FactoryOpenResult opened = openAdaptApiFactory("com.ecarx.xui.adaptapi.car.Car",
                log != null ? log : new StringBuilder());
        if (opened.root == null) {
            return null;
        }
        try {
            Method m = findMethodExact(opened.root.getClass(), "getICarFunction", new Class<?>[0]);
            if (m != null) {
                return invokeMethodUnwrapped(m, opened.root, new Object[0]);
            }
        } catch (Throwable t) {
            if (log != null) {
                log.append("reflect getICarFunction FAIL: ").append(shortEx(t)).append('\n');
            }
        }
        return null;
    }

    private static int invokeGetFunctionValue(Object fn, int funcId, Integer zone) throws Exception {
        Object r = zone == null
                ? invokeExact(fn, "getFunctionValue", new Class<?>[]{int.class}, new Object[]{funcId})
                : invokeExact(fn, "getFunctionValue", new Class<?>[]{int.class, int.class},
                new Object[]{funcId, zone});
        if (r instanceof Number) {
            return ((Number) r).intValue();
        }
        throw new IllegalStateException("getFunctionValue returned non-int: " + r);
    }

    private static Object invokeSetFunctionValue(Object fn, int funcId, Integer zone, int value)
            throws Exception {
        return zone == null
                ? invokeExact(fn, "setFunctionValue", new Class<?>[]{int.class, int.class},
                new Object[]{funcId, value})
                : invokeExact(fn, "setFunctionValue",
                new Class<?>[]{int.class, int.class, int.class},
                new Object[]{funcId, zone, value});
    }

    private static float invokeGetCustomizeFunctionValue(Object fn, int funcId, Integer zone)
            throws Exception {
        Object r = zone == null
                ? invokeExact(fn, "getCustomizeFunctionValue", new Class<?>[]{int.class},
                new Object[]{funcId})
                : invokeExact(fn, "getCustomizeFunctionValue", new Class<?>[]{int.class, int.class},
                new Object[]{funcId, zone});
        if (r instanceof Number) {
            return ((Number) r).floatValue();
        }
        throw new IllegalStateException("getCustomizeFunctionValue returned non-float: " + r);
    }

    private static Object invokeSetCustomizeFunctionValue(Object fn, int funcId,
                                                          Integer zone, float value)
            throws Exception {
        return zone == null
                ? invokeExact(fn, "setCustomizeFunctionValue",
                new Class<?>[]{int.class, float.class}, new Object[]{funcId, value})
                : invokeExact(fn, "setCustomizeFunctionValue",
                new Class<?>[]{int.class, int.class, float.class},
                new Object[]{funcId, zone, value});
    }

    private static Object invokeIsFunctionSupported(Object fn, int funcId, Integer zone)
            throws Exception {
        return zone == null
                ? invokeExact(fn, "isFunctionSupported", new Class<?>[]{int.class},
                new Object[]{funcId})
                : invokeExact(fn, "isFunctionSupported", new Class<?>[]{int.class, int.class},
                new Object[]{funcId, zone});
    }

    private static int[] invokeGetSupportedFunctionValues(Object fn, int funcId, Integer zone)
            throws Exception {
        Object r = null;
        if (zone != null) {
            Method m2 = findMethodExact(fn.getClass(), "getSupportedFunctionValue",
                    new Class<?>[]{int.class, int.class});
            if (m2 != null) {
                r = invokeMethodUnwrapped(m2, fn, new Object[]{funcId, zone});
            }
        }
        if (r == null) {
            Method m1 = findMethodExact(fn.getClass(), "getSupportedFunctionValue",
                    new Class<?>[]{int.class});
            if (m1 != null) {
                r = invokeMethodUnwrapped(m1, fn, new Object[]{funcId});
            } else {
                Method mSub = findMethodExact(fn.getClass(), "getSupportedFunctionSubs",
                        new Class<?>[]{int.class});
                if (mSub != null) {
                    r = invokeMethodUnwrapped(mSub, fn, new Object[]{funcId});
                }
            }
        }
        return (r instanceof int[]) ? (int[]) r : null;
    }

    private static int[] invokeGetSupportedFunctionZones(Object fn, int funcId) throws Exception {
        Method m = findMethodExact(fn.getClass(), "getSupportedFunctionZones",
                new Class<?>[]{int.class});
        if (m == null) {
            return null;
        }
        Object r = invokeMethodUnwrapped(m, fn, new Object[]{funcId});
        return (r instanceof int[]) ? (int[]) r : null;
    }

    private static Object invokeExact(Object target, String name,
                                      Class<?>[] paramTypes, Object[] args) throws Exception {
        Method m = findMethodExact(target.getClass(), name, paramTypes);
        if (m == null) {
            throw new NoSuchMethodException(name + "(" + Arrays.toString(paramTypes)
                    + ") on " + target.getClass().getName());
        }
        return invokeMethodUnwrapped(m, target, args);
    }

    // =========================================================================
    // 动态反射调用与字段读取
    // =========================================================================

    private Object invokeOnTargetOrClass(Object current, String methodName,
                                         JSONArray argTypesJson, JSONArray argsJson)
            throws Exception {
        if (current instanceof Class<?>) {
            // 先找该 Class 上的静态方法，再退回 Class<?> 本身的实例方法（如 getName()）
            Class<?> targetCls = (Class<?>) current;
            try {
                return invokeDynamic(targetCls, null, methodName, argTypesJson, argsJson);
            } catch (NoSuchMethodException e) {
                return invokeDynamic(Class.class, current, methodName, argTypesJson, argsJson);
            }
        }
        return invokeDynamic(current.getClass(), current, methodName, argTypesJson, argsJson);
    }

    private Object invokeDynamic(Class<?> cls, Object receiver, String methodName,
                                 JSONArray argTypesJson, JSONArray argsJson) throws Exception {
        int argCount = argsJson == null ? 0 : argsJson.length();
        boolean hasExplicitTypes = argTypesJson != null && argTypesJson.length() > 0;
        if (argTypesJson != null && argTypesJson.length() == 0 && argCount == 0) {
            hasExplicitTypes = true;
        }

        if (hasExplicitTypes) {
            Class<?>[] types = new Class<?>[argTypesJson.length()];
            for (int i = 0; i < types.length; i++) {
                types[i] = JsonCoercer.resolveType(argTypesJson.getString(i));
            }
            Method m = findMethodExact(cls, methodName, types);
            if (m == null) {
                throw new NoSuchMethodException(cls.getName() + "#" + methodName
                        + "(" + Arrays.toString(classNames(types).toArray()) + ")");
            }
            Object[] coerced = new Object[types.length];
            for (int i = 0; i < types.length; i++) {
                Object raw = (argsJson != null && i < argsJson.length()) ? argsJson.get(i) : null;
                coerced[i] = JsonCoercer.coerceArg(raw, types[i], context, handles);
            }
            return invokeMethodUnwrapped(m, Modifier.isStatic(m.getModifiers()) ? null : receiver,
                    coerced);
        }

        // 未显式指定 argTypes：按方法名与参数个数自动匹配可转换的重载
        List<Method> candidates = collectMethodsByNameAndArity(cls, methodName, argCount,
                receiver == null);
        if (candidates.isEmpty()) {
            throw new NoSuchMethodException(cls.getName() + "#" + methodName
                    + " with " + argCount + " arg(s)");
        }
        Throwable lastCoerceErr = null;
        for (Method m : candidates) {
            Class<?>[] paramTypes = m.getParameterTypes();
            Object[] coerced = new Object[paramTypes.length];
            try {
                for (int i = 0; i < paramTypes.length; i++) {
                    Object raw = argsJson != null ? argsJson.get(i) : null;
                    coerced[i] = JsonCoercer.coerceArg(raw, paramTypes[i], context, handles);
                }
                return invokeMethodUnwrapped(m,
                        Modifier.isStatic(m.getModifiers()) ? null : receiver, coerced);
            } catch (IllegalArgumentException | ClassNotFoundException e) {
                lastCoerceErr = e;
            }
        }
        throw new IllegalArgumentException("Failed to match overload for "
                + cls.getName() + "#" + methodName + ": "
                + (lastCoerceErr == null ? "no compatible overload" : lastCoerceErr.getMessage()));
    }

    private Object constructDynamic(Class<?> cls, JSONArray argTypesJson, JSONArray argsJson)
            throws Exception {
        int argCount = argsJson == null ? 0 : argsJson.length();
        if (argTypesJson != null && (argTypesJson.length() > 0 || argCount == 0)) {
            Class<?>[] types = new Class<?>[argTypesJson.length()];
            for (int i = 0; i < types.length; i++) {
                types[i] = JsonCoercer.resolveType(argTypesJson.getString(i));
            }
            Constructor<?> c = cls.getDeclaredConstructor(types);
            safeSetAccessible(c);
            Object[] coerced = new Object[types.length];
            for (int i = 0; i < types.length; i++) {
                Object raw = (argsJson != null && i < argsJson.length()) ? argsJson.get(i) : null;
                coerced[i] = JsonCoercer.coerceArg(raw, types[i], context, handles);
            }
            try {
                return c.newInstance(coerced);
            } catch (InvocationTargetException ite) {
                throw unwrapInvocationException(ite);
            }
        }

        for (Constructor<?> c : cls.getDeclaredConstructors()) {
            if (c.getParameterCount() != argCount) {
                continue;
            }
            Class<?>[] paramTypes = c.getParameterTypes();
            Object[] coerced = new Object[paramTypes.length];
            try {
                for (int i = 0; i < paramTypes.length; i++) {
                    Object raw = argsJson != null ? argsJson.get(i) : null;
                    coerced[i] = JsonCoercer.coerceArg(raw, paramTypes[i], context, handles);
                }
                safeSetAccessible(c);
                return c.newInstance(coerced);
            } catch (InvocationTargetException ite) {
                throw unwrapInvocationException(ite);
            } catch (IllegalArgumentException | ClassNotFoundException ignored) {
                // try next constructor
            }
        }
        throw new NoSuchMethodException("No matching constructor on " + cls.getName()
                + " with " + argCount + " arg(s)");
    }

    private static Object readFieldValue(Object target, String fieldName) throws Exception {
        Class<?> cls = (target instanceof Class<?>) ? (Class<?>) target : target.getClass();
        Object instance = (target instanceof Class<?>) ? null : target;
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                safeSetAccessible(f);
                return f.get(Modifier.isStatic(f.getModifiers()) ? null : instance);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        Field pub = cls.getField(fieldName);
        safeSetAccessible(pub);
        return pub.get(Modifier.isStatic(pub.getModifiers()) ? null : instance);
    }

    static Method findMethodExact(Class<?> cls, String name, Class<?>[] params) {
        try {
            Method pub = cls.getMethod(name, params);
            safeSetAccessible(pub);
            return pub;
        } catch (NoSuchMethodException ignored) {
            // 回落声明方法与父类私有方法
        }
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                safeSetAccessible(m);
                return m;
            } catch (NoSuchMethodException ignored) {
                // continue
            }
            cur = cur.getSuperclass();
        }
        for (Class<?> iface : cls.getInterfaces()) {
            try {
                Method m = iface.getMethod(name, params);
                safeSetAccessible(m);
                return m;
            } catch (NoSuchMethodException ignored) {
                // continue
            }
        }
        return null;
    }

    private static List<Method> collectMethodsByNameAndArity(Class<?> cls, String name,
                                                             int arity, boolean staticOnly) {
        List<Method> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == arity
                    && (!staticOnly || Modifier.isStatic(m.getModifiers()))) {
                safeSetAccessible(m);
                addMethodUnique(m, seen, out);
            }
        }
        Class<?> cur = cls;
        while (cur != null) {
            for (Method m : cur.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == arity
                        && (!staticOnly || Modifier.isStatic(m.getModifiers()))) {
                    safeSetAccessible(m);
                    addMethodUnique(m, seen, out);
                }
            }
            cur = cur.getSuperclass();
        }
        return out;
    }

    private static void safeSetAccessible(java.lang.reflect.AccessibleObject obj) {
        try {
            obj.setAccessible(true);
        } catch (Throwable ignored) {
            // JDK 17+ 模块封装下 public 成员无需 setAccessible 也可调用
        }
    }

    static Object invokeMethodUnwrapped(Method m, Object receiver, Object[] args)
            throws Exception {
        try {
            return m.invoke(receiver, args);
        } catch (InvocationTargetException ite) {
            throw unwrapInvocationException(ite);
        }
    }

    private static Exception unwrapInvocationException(InvocationTargetException ite) {
        Throwable cause = ite.getTargetException();
        if (cause instanceof Exception) {
            return (Exception) cause;
        }
        if (cause instanceof Error) {
            throw (Error) cause;
        }
        return new RuntimeException(cause);
    }

    // =========================================================================
    // Catalog 懒加载（assets/invoke-catalog.json）
    // =========================================================================

    private CatalogData getOrLoadCatalog() throws Exception {
        CatalogData c = cachedCatalog;
        if (c != null) {
            return c;
        }
        synchronized (this) {
            if (cachedCatalog != null) {
                return cachedCatalog;
            }
            requireContext();
            String json = null;
            try (InputStream in = context.getAssets().open(CATALOG_ASSET_NAME);
                 BufferedReader br = new BufferedReader(
                         new InputStreamReader(in, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder(256 * 1024);
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
                json = sb.toString();
            } catch (Exception ex) {
                // assets/invoke-catalog.json 缺失时优雅降级为空 Catalog，不阻断其它 RPC 与动态反射能力
            }
            if (json == null || json.trim().isEmpty()) {
                cachedCatalog = new CatalogData("0.0.0", Collections.emptyList(),
                        Collections.emptyMap(), Collections.emptyList(), Collections.emptyList());
                return cachedCatalog;
            }
            JSONObject root = new JSONObject(json);
            String version = root.optString("version", "1.0.0");
            JSONArray entries = root.getJSONArray("entries");
            List<CatalogItem> items = new ArrayList<>(entries.length());
            Map<String, CatalogItem> byId = new LinkedHashMap<>(entries.length());
            Set<String> factorySet = new LinkedHashSet<>();
            Set<String> domainSet = new LinkedHashSet<>();

            for (int i = 0; i < entries.length(); i++) {
                JSONObject o = entries.getJSONObject(i);
                CatalogItem item = new CatalogItem(o);
                items.add(item);
                if (!item.id.isEmpty()) {
                    byId.put(item.id, item);
                }
                if (!item.factory.isEmpty()) {
                    factorySet.add(item.factory);
                }
                if (!item.domain.isEmpty()) {
                    domainSet.add(item.domain);
                }
            }
            List<String> factories = new ArrayList<>(factorySet);
            Collections.sort(factories);
            List<String> domains = new ArrayList<>(domainSet);
            Collections.sort(domains);
            cachedCatalog = new CatalogData(version, items, byId, factories, domains);
            return cachedCatalog;
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private void requireContext() {
        if (context == null) {
            throw new IllegalStateException("Android Context unavailable");
        }
    }

    private static void requireWrite(boolean allowWrite, String action) {
        if (!allowWrite) {
            throw new SecurityException("Write permission disabled (allowWrite=false) for " + action);
        }
    }

    private static IBinder getServiceBinder(String serviceName) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method getService = sm.getMethod("getService", String.class);
        Object raw = getService.invoke(null, serviceName);
        return (raw instanceof IBinder) ? (IBinder) raw : null;
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String readSystemProperty(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, key, "");
            if (v == null) {
                return null;
            }
            String s = String.valueOf(v);
            return s.isEmpty() ? null : s;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Intent parseLooseIntent(String target) {
        Intent intent = new Intent();
        boolean hasAction = false;
        String[] parts = target.trim().split("\\s+");
        for (String part : parts) {
            int colon = part.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = part.substring(0, colon).toLowerCase(Locale.US);
            String value = part.substring(colon + 1);
            switch (key) {
                case "action":
                    intent.setAction(value);
                    hasAction = true;
                    break;
                case "package":
                    intent.setPackage(value);
                    break;
                case "component":
                    if (value.contains("/")) {
                        int slash = value.indexOf('/');
                        String pkg = value.substring(0, slash);
                        String cls = value.substring(slash + 1);
                        if (cls.startsWith(".")) {
                            cls = pkg + cls;
                        }
                        intent.setComponent(new ComponentName(pkg, cls));
                    }
                    break;
                default:
                    break;
            }
        }
        if (!hasAction && intent.getComponent() == null) {
            throw new IllegalArgumentException("Service probe target requires action: or component:");
        }
        return intent;
    }

    private static void addMethodUnique(Method m, Set<String> seen, List<Method> out) {
        StringBuilder key = new StringBuilder(m.getName()).append('(');
        for (Class<?> pt : m.getParameterTypes()) {
            key.append(pt.getName()).append(',');
        }
        key.append(')');
        if (seen.add(key.toString())) {
            out.add(m);
        }
    }

    private static String formatMethodSig(Method m) {
        StringBuilder sb = new StringBuilder();
        String mod = Modifier.toString(m.getModifiers());
        if (!mod.isEmpty()) {
            sb.append(mod).append(' ');
        }
        sb.append(m.getReturnType().getSimpleName()).append(' ')
                .append(m.getName()).append('(');
        Class<?>[] ps = m.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(ps[i].getSimpleName());
        }
        sb.append(')');
        return sb.toString();
    }

    private static String formatConstructorSig(Constructor<?> c) {
        StringBuilder sb = new StringBuilder();
        String mod = Modifier.toString(c.getModifiers());
        if (!mod.isEmpty()) {
            sb.append(mod).append(' ');
        }
        sb.append(c.getDeclaringClass().getSimpleName()).append('(');
        Class<?>[] ps = c.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(ps[i].getSimpleName());
        }
        sb.append(')');
        return sb.toString();
    }

    private static List<String> classNames(Class<?>[] classes) {
        List<String> out = new ArrayList<>(classes.length);
        for (Class<?> c : classes) {
            out.add(c.getName());
        }
        return out;
    }

    private static void putIntArrayWithHex(JSONObject dest, String key, String hexKey, int[] vals)
            throws Exception {
        if (vals == null) {
            dest.put(key, JSONObject.NULL);
            return;
        }
        JSONArray dec = new JSONArray();
        JSONArray hex = new JSONArray();
        for (int v : vals) {
            dec.put(v);
            hex.put(hex32(v));
        }
        dest.put(key, dec);
        dest.put(hexKey, hex);
    }

    private static String[] jsonToStringArray(JSONArray arr) {
        if (arr == null) {
            return null;
        }
        String[] out = new String[arr.length()];
        for (int i = 0; i < arr.length(); i++) {
            out[i] = arr.optString(i, "");
        }
        return out;
    }

    private static String hex32(int v) {
        return "0x" + Integer.toHexString(v).toUpperCase(Locale.US);
    }

    private static String describeObj(Object o) {
        return o == null ? "null" : o.getClass().getName();
    }

    private static String shortEx(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        String msg = c.getMessage();
        return c.getClass().getSimpleName() + (msg == null || msg.isEmpty() ? "" : (": " + msg));
    }

    private static String optStr(JSONObject p, String k1, String k2, String def) {
        if (p.has(k1) && !p.isNull(k1)) {
            return p.optString(k1, def);
        }
        if (p.has(k2) && !p.isNull(k2)) {
            return p.optString(k2, def);
        }
        return def;
    }

    private static String optNullableStr(JSONObject p, String k1, String k2) {
        if (p.has(k1) && !p.isNull(k1)) {
            return p.optString(k1, null);
        }
        if (p.has(k2) && !p.isNull(k2)) {
            return p.optString(k2, null);
        }
        return null;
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

    private static long optLong(JSONObject p, String k1, String k2, long def) {
        if (p.has(k1)) {
            return p.optLong(k1, def);
        }
        if (p.has(k2)) {
            return p.optLong(k2, def);
        }
        return def;
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static long clampLong(long v, long min, long max) {
        return Math.max(min, Math.min(max, v));
    }

    private static final class FactoryOpenResult {
        Object root;
        boolean typed;
    }

    private static final class CatalogItem {
        final JSONObject raw;
        final String id;
        final String factory;
        final String factoryClass;
        final String domain;
        final String risk;
        final String trust;
        final String kind;
        final String method;
        final String searchHaystack;

        CatalogItem(JSONObject o) {
            this.raw = o;
            this.id = o.optString("id", "");
            this.factory = o.optString("factory", "");
            this.factoryClass = o.optString("factoryClass", "");
            this.domain = o.optString("domain", "");
            this.risk = o.optString("risk", "read");
            this.trust = o.optString("trust", "scaffold");
            this.kind = o.optString("kind", "invoke");
            this.method = o.optString("method", "");
            StringBuilder hay = new StringBuilder();
            hay.append(id).append(' ')
                    .append(o.optString("title", "")).append(' ')
                    .append(factory).append(' ')
                    .append(domain).append(' ')
                    .append(method).append(' ')
                    .append(o.optString("notes", ""));
            if (o.has("funcId") && !o.isNull("funcId")) {
                int fid = o.optInt("funcId");
                hay.append(' ').append(fid)
                        .append(" 0x").append(Integer.toHexString(fid));
            }
            this.searchHaystack = hay.toString().toLowerCase(Locale.US);
        }
    }

    private static final class CatalogData {
        final String version;
        final List<CatalogItem> items;
        final Map<String, CatalogItem> byId;
        final List<String> factories;
        final List<String> domains;

        CatalogData(String version, List<CatalogItem> items, Map<String, CatalogItem> byId,
                    List<String> factories, List<String> domains) {
            this.version = version;
            this.items = items;
            this.byId = byId;
            this.factories = factories;
            this.domains = domains;
        }
    }
}
