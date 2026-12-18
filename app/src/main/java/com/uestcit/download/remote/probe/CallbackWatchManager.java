package com.uestcit.download.remote.probe;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 实时回调与系统事件监听引擎（{@code watch.events}）。
 * <p>
 * 支持四种监听模式，全部在 {@code finally} 中强制注销监听器/接收器/观察者与后台线程，确保零泄漏：
 * <ol>
 *   <li>{@code adaptapi_function_watcher}：向 {@code ICarFunction} 注册 {@code IFunctionValueWatcher}</li>
 *   <li>{@code proxy_listener}：基于 {@link Proxy} 给句柄对象动态挂载任意接口回调监听器</li>
 *   <li>{@code broadcast}：临时 {@link BroadcastReceiver} 监听指定 actions 及 Extras</li>
 *   <li>{@code content_observer}：临时 {@link ContentObserver} 监听指定 URI 变更</li>
 * </ol>
 */
public class CallbackWatchManager {

    private static final long DEFAULT_DURATION_MS = 10_000L;
    private static final long MIN_DURATION_MS = 500L;
    private static final long MAX_DURATION_MS = 30_000L;
    private static final int DEFAULT_MAX_EVENTS = 100;
    private static final int MAX_EVENTS_CAP = 500;

    private final Context context;
    private final DynamicProbeEngine probeEngine;

    public CallbackWatchManager(Context context, DynamicProbeEngine probeEngine) {
        this.context = context != null ? context.getApplicationContext() : null;
        this.probeEngine = probeEngine;
    }

    /**
     * 执行一次限时事件/回调捕获，超时或达到 {@code maxEvents} 自动结束并清理资源。
     */
    public JSONObject watch(JSONObject params) throws Exception {
        JSONObject p = params != null ? params : new JSONObject();
        String kind = p.optString("kind", "").trim().toLowerCase(Locale.US);
        long durationMs = clampLong(optLong(p, "durationMs", "duration_ms", DEFAULT_DURATION_MS),
                MIN_DURATION_MS, MAX_DURATION_MS);
        int maxEvents = clampInt(optInt(p, "maxEvents", "max_events", DEFAULT_MAX_EVENTS),
                1, MAX_EVENTS_CAP);

        switch (kind) {
            case "adaptapi_function_watcher":
                return watchAdaptApiFunction(p, durationMs, maxEvents);
            case "proxy_listener":
                return watchProxyListener(p, durationMs, maxEvents);
            case "broadcast":
                return watchBroadcast(p, durationMs, maxEvents);
            case "content_observer":
                return watchContentObserver(p, durationMs, maxEvents);
            default:
                throw new IllegalArgumentException("Unsupported watch kind: " + kind
                        + " (expected adaptapi_function_watcher|proxy_listener|broadcast|content_observer)");
        }
    }

    // =========================================================================
    // 1. adaptapi_function_watcher
    // =========================================================================

    private JSONObject watchAdaptApiFunction(JSONObject p, long durationMs, int maxEvents)
            throws Exception {
        if (probeEngine == null) {
            throw new IllegalStateException("DynamicProbeEngine unavailable");
        }
        StringBuilder log = new StringBuilder();
        Object fn = probeEngine.openCarFunctionObject(log);
        if (fn == null) {
            throw new IllegalStateException("Car / ICarFunction unavailable: " + log);
        }

        int[] funcIds = parseOptionalFuncIds(p);
        long t0 = SystemClock.elapsedRealtime();
        EventCollector collector = new EventCollector(maxEvents, t0);

        Object watcher = null;
        boolean usedTyped = false;
        boolean registered = false;
        boolean unregistered = false;
        Class<?> watcherIface = null;

        try {
            // 优先通过 AdaptApiBridge 类型安全注册
            try {
                boolean[] regFlag = new boolean[]{false};
                watcher = AdaptApiBridge.registerTypedWatcher(fn, funcIds,
                        (callback, funcId, zone, value) -> {
                            try {
                                JSONObject ev = new JSONObject();
                                ev.put("ts", System.currentTimeMillis());
                                ev.put("elapsedMs", SystemClock.elapsedRealtime() - t0);
                                ev.put("callback", callback);
                                ev.put("funcId", funcId);
                                ev.put("funcIdHex", hex32(funcId));
                                if (zone != null) {
                                    ev.put("zone", zone);
                                }
                                if (value != null) {
                                    ev.put("value", JsonCoercer.serializeResult(value, 2));
                                }
                                collector.add(ev);
                            } catch (Throwable ignored) {
                                // ignore malformed event
                            }
                        }, regFlag);
                if (watcher != null) {
                    usedTyped = true;
                    registered = regFlag[0];
                }
            } catch (Throwable t) {
                log.append("Typed watcher fallback to Proxy: ").append(shortEx(t)).append('\n');
            }

            // 反射 Proxy 兜底
            if (watcher == null) {
                watcherIface = Class.forName(
                        "com.ecarx.xui.adaptapi.car.base.ICarFunction$IFunctionValueWatcher");
                watcher = createEventProxy(watcherIface, collector);
                if (funcIds != null && funcIds.length > 0) {
                    Method reg = DynamicProbeEngine.findMethodExact(
                            fn.getClass(), "registerFunctionValueWatcher",
                            new Class<?>[]{int[].class, watcherIface});
                    if (reg == null) {
                        throw new NoSuchMethodException(
                                "registerFunctionValueWatcher(int[], IFunctionValueWatcher)");
                    }
                    Object r = DynamicProbeEngine.invokeMethodUnwrapped(
                            reg, fn, new Object[]{funcIds, watcher});
                    registered = !(r instanceof Boolean) || (Boolean) r;
                } else {
                    Method reg = DynamicProbeEngine.findMethodExact(
                            fn.getClass(), "registerFunctionValueWatcher",
                            new Class<?>[]{watcherIface});
                    if (reg == null) {
                        throw new NoSuchMethodException(
                                "registerFunctionValueWatcher(IFunctionValueWatcher)");
                    }
                    Object r = DynamicProbeEngine.invokeMethodUnwrapped(
                            reg, fn, new Object[]{watcher});
                    registered = !(r instanceof Boolean) || (Boolean) r;
                }
            }

            collector.await(durationMs);
        } finally {
            if (watcher != null) {
                try {
                    if (usedTyped) {
                        unregistered = AdaptApiBridge.unregisterTypedWatcher(fn, watcher);
                    } else if (watcherIface != null) {
                        Method unreg = DynamicProbeEngine.findMethodExact(
                                fn.getClass(), "unregisterFunctionValueWatcher",
                                new Class<?>[]{watcherIface});
                        if (unreg != null) {
                            Object r = DynamicProbeEngine.invokeMethodUnwrapped(
                                    unreg, fn, new Object[]{watcher});
                            unregistered = !(r instanceof Boolean) || (Boolean) r;
                        }
                    }
                } catch (Throwable t) {
                    log.append("unregisterFunctionValueWatcher error: ")
                            .append(shortEx(t)).append('\n');
                }
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("kind", "adaptapi_function_watcher");
        out.put("registered", registered);
        out.put("unregistered", unregistered);
        out.put("typed", usedTyped);
        out.put("durationMs", durationMs);
        out.put("elapsedMs", SystemClock.elapsedRealtime() - t0);
        out.put("eventCount", collector.size());
        out.put("truncated", collector.isTruncated());
        out.put("events", collector.toJsonArray());
        if (log.length() > 0) {
            out.put("log", log.toString());
        }
        return out;
    }

    // =========================================================================
    // 2. proxy_listener
    // =========================================================================

    private JSONObject watchProxyListener(JSONObject p, long durationMs, int maxEvents)
            throws Exception {
        if (probeEngine == null) {
            throw new IllegalStateException("DynamicProbeEngine unavailable");
        }
        String handleId = optStr(p, "handleId", "handle_id", "").trim();
        String ifaceName = optStr(p, "listenerInterface", "listener_interface", "").trim();
        String registerMethod = optStr(p, "registerMethod", "register_method", "").trim();
        String unregisterMethod = optStr(p, "unregisterMethod", "unregister_method", "").trim();

        if (handleId.isEmpty()) {
            throw new IllegalArgumentException("proxy_listener requires parameter: handleId");
        }
        if (ifaceName.isEmpty()) {
            throw new IllegalArgumentException("proxy_listener requires parameter: listenerInterface");
        }
        if (registerMethod.isEmpty()) {
            throw new IllegalArgumentException("proxy_listener requires parameter: registerMethod");
        }

        Object target = probeEngine.getHandles().get(handleId);
        if (target == null) {
            throw new IllegalArgumentException("Handle not found or expired: " + handleId);
        }
        Class<?> ifaceClass = JsonCoercer.resolveType(ifaceName);
        if (!ifaceClass.isInterface()) {
            throw new IllegalArgumentException(
                    "listenerInterface must be an interface, got: " + ifaceClass.getName());
        }
        if (unregisterMethod.isEmpty()) {
            unregisterMethod = inferUnregisterMethodName(registerMethod);
        }

        JSONArray regArgTypesJson = p.has("registerArgTypes") ? p.optJSONArray("registerArgTypes")
                : p.optJSONArray("register_arg_types");
        JSONArray regArgsJson = p.has("registerArgs") ? p.optJSONArray("registerArgs")
                : p.optJSONArray("register_args");
        JSONArray unregArgTypesJson = p.has("unregisterArgTypes")
                ? p.optJSONArray("unregisterArgTypes") : p.optJSONArray("unregister_arg_types");
        JSONArray unregArgsJson = p.has("unregisterArgs") ? p.optJSONArray("unregisterArgs")
                : p.optJSONArray("unregister_args");

        long t0 = SystemClock.elapsedRealtime();
        EventCollector collector = new EventCollector(maxEvents, t0);
        Object proxy = createEventProxy(ifaceClass, collector);

        Object regResult = null;
        boolean unregistered = false;
        String unregisterError = null;
        boolean registered = false;

        try {
            regResult = invokeListenerLifecycle(
                    target, registerMethod, ifaceClass, proxy, regArgTypesJson, regArgsJson);
            registered = true;
            collector.await(durationMs);
        } finally {
            if (registered && unregisterMethod != null && !unregisterMethod.isEmpty()) {
                try {
                    invokeListenerLifecycle(target, unregisterMethod, ifaceClass, proxy,
                            unregArgTypesJson, unregArgsJson);
                    unregistered = true;
                } catch (Throwable t) {
                    unregisterError = shortEx(t);
                }
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("kind", "proxy_listener");
        out.put("handleId", handleId);
        out.put("targetClass", target.getClass().getName());
        out.put("listenerInterface", ifaceClass.getName());
        out.put("registerMethod", registerMethod);
        out.put("registerResult", JsonCoercer.serializeResult(regResult, 2));
        out.put("unregisterMethod", unregisterMethod);
        out.put("unregistered", unregistered);
        if (unregisterError != null) {
            out.put("unregisterError", unregisterError);
        }
        out.put("durationMs", durationMs);
        out.put("elapsedMs", SystemClock.elapsedRealtime() - t0);
        out.put("eventCount", collector.size());
        out.put("truncated", collector.isTruncated());
        out.put("events", collector.toJsonArray());
        return out;
    }

    private Object invokeListenerLifecycle(Object target, String methodName,
                                           Class<?> ifaceClass, Object proxy,
                                           JSONArray argTypesJson, JSONArray argsJson)
            throws Exception {
        if (argTypesJson == null && argsJson == null) {
            Method m = DynamicProbeEngine.findMethodExact(
                    target.getClass(), methodName, new Class<?>[]{ifaceClass});
            if (m == null) {
                throw new NoSuchMethodException(target.getClass().getName()
                        + "#" + methodName + "(" + ifaceClass.getName() + ")");
            }
            return DynamicProbeEngine.invokeMethodUnwrapped(m, target, new Object[]{proxy});
        }

        int len = argTypesJson != null ? argTypesJson.length()
                : (argsJson != null ? argsJson.length() : 0);
        Class<?>[] types = new Class<?>[len];
        Object[] args = new Object[len];
        for (int i = 0; i < len; i++) {
            Object raw = (argsJson != null && i < argsJson.length()) ? argsJson.get(i) : null;
            boolean isListenerSlot = "$listener".equals(raw);
            if (argTypesJson != null && i < argTypesJson.length()) {
                types[i] = JsonCoercer.resolveType(argTypesJson.getString(i));
            } else if (isListenerSlot) {
                types[i] = ifaceClass;
            } else {
                types[i] = raw == null ? Object.class : raw.getClass();
            }
            if (isListenerSlot || types[i] == ifaceClass) {
                args[i] = proxy;
            } else {
                args[i] = JsonCoercer.coerceArg(raw, types[i], context,
                        probeEngine.getHandles());
            }
        }
        Method m = DynamicProbeEngine.findMethodExact(target.getClass(), methodName, types);
        if (m == null) {
            throw new NoSuchMethodException(target.getClass().getName() + "#" + methodName);
        }
        return DynamicProbeEngine.invokeMethodUnwrapped(m, target, args);
    }

    // =========================================================================
    // 3. broadcast
    // =========================================================================

    private JSONObject watchBroadcast(JSONObject p, long durationMs, int maxEvents)
            throws Exception {
        if (context == null) {
            throw new IllegalStateException("Android Context unavailable");
        }
        List<String> actions = new ArrayList<>();
        JSONArray actionsJson = p.optJSONArray("actions");
        if (actionsJson != null) {
            for (int i = 0; i < actionsJson.length(); i++) {
                String a = actionsJson.optString(i, "").trim();
                if (!a.isEmpty()) {
                    actions.add(a);
                }
            }
        }
        String singleAction = p.optString("action", "").trim();
        if (!singleAction.isEmpty() && !actions.contains(singleAction)) {
            actions.add(singleAction);
        }
        if (actions.isEmpty()) {
            throw new IllegalArgumentException("broadcast watch requires non-empty actions[]");
        }

        IntentFilter filter = new IntentFilter();
        for (String a : actions) {
            filter.addAction(a);
        }
        JSONArray categories = p.optJSONArray("categories");
        if (categories != null) {
            for (int i = 0; i < categories.length(); i++) {
                String c = categories.optString(i, "").trim();
                if (!c.isEmpty()) {
                    filter.addCategory(c);
                }
            }
        }
        JSONArray schemes = p.optJSONArray("schemes");
        if (schemes != null) {
            for (int i = 0; i < schemes.length(); i++) {
                String s = schemes.optString(i, "").trim();
                if (!s.isEmpty()) {
                    filter.addDataScheme(s);
                }
            }
        }
        String permission = p.has("permission") && !p.isNull("permission")
                ? p.optString("permission", null) : null;

        long t0 = SystemClock.elapsedRealtime();
        EventCollector collector = new EventCollector(maxEvents, t0);
        HandlerThread ht = new HandlerThread("mcp-watch-broadcast");
        ht.start();
        Handler handler = new Handler(ht.getLooper());

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent == null) {
                    return;
                }
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("ts", System.currentTimeMillis());
                    ev.put("elapsedMs", SystemClock.elapsedRealtime() - t0);
                    ev.put("action", intent.getAction());
                    if (intent.getDataString() != null) {
                        ev.put("data", intent.getDataString());
                    }
                    if (intent.getPackage() != null) {
                        ev.put("package", intent.getPackage());
                    }
                    Bundle extras = intent.getExtras();
                    if (extras != null) {
                        ev.put("extras", JsonCoercer.serializeResult(extras, 2));
                    }
                    collector.add(ev);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        };

        boolean registered = false;
        try {
            context.registerReceiver(receiver, filter, permission, handler);
            registered = true;
            collector.await(durationMs);
        } finally {
            if (registered) {
                try {
                    context.unregisterReceiver(receiver);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            ht.quitSafely();
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("kind", "broadcast");
        out.put("actions", new JSONArray(actions));
        out.put("durationMs", durationMs);
        out.put("elapsedMs", SystemClock.elapsedRealtime() - t0);
        out.put("eventCount", collector.size());
        out.put("truncated", collector.isTruncated());
        out.put("events", collector.toJsonArray());
        return out;
    }

    // =========================================================================
    // 4. content_observer
    // =========================================================================

    private JSONObject watchContentObserver(JSONObject p, long durationMs, int maxEvents)
            throws Exception {
        if (context == null) {
            throw new IllegalStateException("Android Context unavailable");
        }
        String uriStr = p.optString("uri", "").trim();
        if (uriStr.isEmpty()) {
            throw new IllegalArgumentException("content_observer requires parameter: uri");
        }
        boolean notifyDescendants = optBool(
                p, "notifyForDescendants", "notify_for_descendants", true);
        Uri uri = Uri.parse(uriStr);

        long t0 = SystemClock.elapsedRealtime();
        EventCollector collector = new EventCollector(maxEvents, t0);
        HandlerThread ht = new HandlerThread("mcp-watch-observer");
        ht.start();
        Handler handler = new Handler(ht.getLooper());

        ContentObserver observer = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                onChange(selfChange, null);
            }

            @Override
            public void onChange(boolean selfChange, Uri changedUri) {
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("ts", System.currentTimeMillis());
                    ev.put("elapsedMs", SystemClock.elapsedRealtime() - t0);
                    ev.put("selfChange", selfChange);
                    ev.put("uri", changedUri != null ? changedUri.toString() : uriStr);
                    collector.add(ev);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        };

        boolean registered = false;
        try {
            context.getContentResolver().registerContentObserver(uri, notifyDescendants, observer);
            registered = true;
            collector.await(durationMs);
        } finally {
            if (registered) {
                try {
                    context.getContentResolver().unregisterContentObserver(observer);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            ht.quitSafely();
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("kind", "content_observer");
        out.put("uri", uriStr);
        out.put("notifyForDescendants", notifyDescendants);
        out.put("durationMs", durationMs);
        out.put("elapsedMs", SystemClock.elapsedRealtime() - t0);
        out.put("eventCount", collector.size());
        out.put("truncated", collector.isTruncated());
        out.put("events", collector.toJsonArray());
        return out;
    }

    // =========================================================================
    // Proxy & helpers
    // =========================================================================

    private static Object createEventProxy(Class<?> ifaceClass, EventCollector collector) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                String name = method.getName();
                if ("equals".equals(name)) {
                    return args != null && args.length == 1 && proxy == args[0];
                }
                if ("hashCode".equals(name)) {
                    return System.identityHashCode(proxy);
                }
                if ("toString".equals(name)) {
                    return "RemoteMcpProxy<" + ifaceClass.getName() + ">@"
                            + Integer.toHexString(System.identityHashCode(proxy));
                }
            }

            try {
                JSONObject ev = new JSONObject();
                ev.put("ts", System.currentTimeMillis());
                ev.put("elapsedMs", SystemClock.elapsedRealtime() - collector.startElapsedMs);
                ev.put("method", method.getName());
                JSONArray serializedArgs = new JSONArray();
                if (args != null) {
                    for (Object a : args) {
                        serializedArgs.put(JsonCoercer.serializeResult(a, 2));
                    }
                }
                ev.put("args", serializedArgs);
                collector.add(ev);
            } catch (Throwable ignored) {
                // 不因序列化异常影响回调线程返回
            }

            return defaultReturnValue(method.getReturnType());
        };

        ClassLoader cl = ifaceClass.getClassLoader();
        if (cl == null) {
            cl = CallbackWatchManager.class.getClassLoader();
        }
        return Proxy.newProxyInstance(cl, new Class<?>[]{ifaceClass}, handler);
    }

    private static Object defaultReturnValue(Class<?> retType) {
        if (retType == void.class || retType == Void.class || !retType.isPrimitive()) {
            return null;
        }
        if (retType == boolean.class) {
            return Boolean.FALSE;
        }
        if (retType == byte.class) {
            return (byte) 0;
        }
        if (retType == short.class) {
            return (short) 0;
        }
        if (retType == int.class) {
            return 0;
        }
        if (retType == long.class) {
            return 0L;
        }
        if (retType == float.class) {
            return 0f;
        }
        if (retType == double.class) {
            return 0d;
        }
        if (retType == char.class) {
            return '\0';
        }
        return null;
    }

    private static String inferUnregisterMethodName(String registerMethod) {
        if (registerMethod.startsWith("register")) {
            return "un" + registerMethod;
        }
        if (registerMethod.startsWith("add")) {
            return "remove" + registerMethod.substring(3);
        }
        return "";
    }

    private static int[] parseOptionalFuncIds(JSONObject p) throws Exception {
        JSONArray arr = p.has("funcIds") ? p.optJSONArray("funcIds")
                : p.optJSONArray("func_ids");
        if (arr == null || arr.length() == 0) {
            return null;
        }
        int[] out = new int[arr.length()];
        for (int i = 0; i < arr.length(); i++) {
            out[i] = JsonCoercer.parseIntFlexible(arr.get(i));
        }
        return out;
    }

    private static String hex32(int v) {
        return "0x" + Integer.toHexString(v).toUpperCase(Locale.US);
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

    private static final class EventCollector {
        final int maxEvents;
        final long startElapsedMs;
        private final List<JSONObject> events = new ArrayList<>();
        private final CountDownLatch doneLatch = new CountDownLatch(1);
        private boolean truncated = false;

        EventCollector(int maxEvents, long startElapsedMs) {
            this.maxEvents = maxEvents;
            this.startElapsedMs = startElapsedMs;
        }

        synchronized void add(JSONObject event) {
            if (events.size() >= maxEvents) {
                truncated = true;
                doneLatch.countDown();
                return;
            }
            events.add(event);
            if (events.size() >= maxEvents) {
                doneLatch.countDown();
            }
        }

        void await(long durationMs) {
            try {
                doneLatch.await(durationMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        synchronized int size() {
            return events.size();
        }

        synchronized boolean isTruncated() {
            return truncated;
        }

        synchronized JSONArray toJsonArray() {
            JSONArray arr = new JSONArray();
            for (JSONObject ev : events) {
                arr.put(ev);
            }
            return arr;
        }
    }
}
