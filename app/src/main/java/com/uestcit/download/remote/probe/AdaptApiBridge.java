package com.uestcit.download.remote.probe;

import android.content.Context;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 纯反射解耦的 AdaptAPI 桥接层：零编译期专有 Jar 依赖（无需 libs/ecarx.adapterapi.jar），
 * 运行时动态绑定车机 bootclasspath 中的 AdaptAPI 实现。
 * 在非车机环境或缺库设备上优雅降级为 null，不触发任何 NoClassDefFoundError。
 */
final class AdaptApiBridge {

    static final Map<String, String> FACTORY_FQCN_MAP = new LinkedHashMap<>();

    static {
        FACTORY_FQCN_MAP.put("Car", "com.ecarx.xui.adaptapi.car.Car");
        FACTORY_FQCN_MAP.put("Device", "com.ecarx.xui.adaptapi.device.Device");
        FACTORY_FQCN_MAP.put("Audio", "com.ecarx.xui.adaptapi.audio.audiofx.Audio");
        FACTORY_FQCN_MAP.put("TBox", "com.ecarx.xui.adaptapi.tbox.TBox");
        FACTORY_FQCN_MAP.put("OTA", "com.ecarx.xui.adaptapi.ota.OTA");
        FACTORY_FQCN_MAP.put("TPMS", "com.ecarx.xui.adaptapi.tpms.TPMS");
        FACTORY_FQCN_MAP.put("Navigation", "com.ecarx.xui.adaptapi.navigation.Navigation");
        FACTORY_FQCN_MAP.put("EVS", "com.ecarx.xui.adaptapi.evs.EVS");
        FACTORY_FQCN_MAP.put("Dvr", "com.ecarx.xui.adaptapi.dvr.Dvr");
        FACTORY_FQCN_MAP.put("WifiAp", "com.ecarx.xui.adaptapi.wifiap.WifiAp");
        FACTORY_FQCN_MAP.put("Policy", "com.ecarx.xui.adaptapi.policy.Policy");
        FACTORY_FQCN_MAP.put("Biometric", "com.ecarx.xui.adaptapi.biometric.Biometric");
        FACTORY_FQCN_MAP.put("DimInteraction", "com.ecarx.xui.adaptapi.diminteraction.DimInteraction");
        FACTORY_FQCN_MAP.put("UiInteraction", "com.ecarx.xui.adaptapi.uiinteraction.UiInteraction");
        FACTORY_FQCN_MAP.put("OnCall", "com.ecarx.xui.adaptapi.oncall.OnCall");
        FACTORY_FQCN_MAP.put("Input", "com.ecarx.xui.adaptapi.input.Input");
        FACTORY_FQCN_MAP.put("LightingShow", "com.ecarx.xui.adaptapi.lighting.LightingShow");
        FACTORY_FQCN_MAP.put("Peripherals", "com.ecarx.xui.adaptapi.peripherals.Peripherals");
        FACTORY_FQCN_MAP.put("WPC", "com.ecarx.xui.adaptapi.wpc.WPC");
        FACTORY_FQCN_MAP.put("Permission", "com.ecarx.xui.adaptapi.pms.Permission");
    }

    private AdaptApiBridge() {
    }

    static String resolveFactoryFqcn(String nameOrFqcn) {
        if (nameOrFqcn == null || nameOrFqcn.trim().isEmpty()) {
            return FACTORY_FQCN_MAP.get("Car");
        }
        String trimmed = nameOrFqcn.trim();
        if (trimmed.contains(".")) {
            return trimmed;
        }
        String mapped = FACTORY_FQCN_MAP.get(trimmed);
        if (mapped != null) {
            return mapped;
        }
        for (Map.Entry<String, String> kv : FACTORY_FQCN_MAP.entrySet()) {
            if (kv.getKey().equalsIgnoreCase(trimmed)) {
                return kv.getValue();
            }
        }
        return trimmed;
    }

    /**
     * 通过反射创建 AdaptAPI 根工厂对象（所有 AdaptAPI 均遵循 public static T create(Context)）。
     */
    static Object createTypedFactory(Context context, String factoryFqcnOrSimple,
                                     StringBuilder log) {
        String fqcn = resolveFactoryFqcn(factoryFqcnOrSimple);
        if (context == null || fqcn == null) {
            return null;
        }
        Context app = context.getApplicationContext();
        try {
            Class<?> cls = Class.forName(fqcn);
            Method create = cls.getMethod("create", Context.class);
            Object root = create.invoke(null, app);
            if (log != null) {
                log.append("AdaptApiBridge.create(").append(fqcn).append(") -> ")
                        .append(root == null ? "null" : root.getClass().getName()).append('\n');
            }
            return root;
        } catch (Throwable t) {
            if (log != null) {
                log.append("AdaptApiBridge.create(").append(fqcn).append(") FAIL: ")
                        .append(t.getClass().getSimpleName()).append(": ")
                        .append(t.getMessage()).append('\n');
            }
            return null;
        }
    }

    /**
     * 通过反射打开 ICarFunction。
     */
    static Object openTypedCarFunction(Context context, StringBuilder log) {
        try {
            Object car = createTypedFactory(context, "Car", log);
            if (car == null) {
                return null;
            }
            Method getFn = car.getClass().getMethod("getICarFunction");
            Object fn = getFn.invoke(car);
            if (log != null) {
                log.append("getICarFunction -> ")
                        .append(fn == null ? "null" : fn.getClass().getName()).append('\n');
            }
            return fn;
        } catch (Throwable t) {
            if (log != null) {
                log.append("openTypedCarFunction FAIL: ")
                        .append(t.getClass().getSimpleName()).append(": ")
                        .append(t.getMessage()).append('\n');
            }
            return null;
        }
    }

    interface FunctionEventSink {
        void onEvent(String callback, int funcId, Integer zone, Object value);
    }

    /**
     * 通过动态代理为 ICarFunction$IFunctionValueWatcher 注册监听器（纯反射，无编译期类绑定）。
     */
    static Object registerTypedWatcher(Object fnObj, int[] funcIds, FunctionEventSink sink,
                                       boolean[] outRegistered) {
        if (fnObj == null) {
            return null;
        }
        try {
            Class<?> watcherIface = Class.forName(
                    "com.ecarx.xui.adaptapi.car.base.ICarFunction$IFunctionValueWatcher");
            InvocationHandler handler = new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                    String name = method.getName();
                    if ("onFunctionChanged".equals(name) && args != null && args.length >= 1) {
                        sink.onEvent("onFunctionChanged", (Integer) args[0], null, null);
                    } else if ("onFunctionValueChanged".equals(name) && args != null && args.length >= 3) {
                        sink.onEvent("onFunctionValueChanged", (Integer) args[0], (Integer) args[1], args[2]);
                    } else if ("onCustomizeFunctionValueChanged".equals(name) && args != null && args.length >= 3) {
                        sink.onEvent("onCustomizeFunctionValueChanged", (Integer) args[0], (Integer) args[1], args[2]);
                    } else if ("onSupportedFunctionStatusChanged".equals(name) && args != null && args.length >= 3) {
                        Object st = args[2];
                        sink.onEvent("onSupportedFunctionStatusChanged", (Integer) args[0], (Integer) args[1],
                                st == null ? null : st.toString());
                    } else if ("onSupportedFunctionValueChanged".equals(name) && args != null && args.length >= 2) {
                        sink.onEvent("onSupportedFunctionValueChanged", (Integer) args[0], null, args[1]);
                    } else if ("equals".equals(name)) {
                        return proxy == (args != null && args.length > 0 ? args[0] : null);
                    } else if ("hashCode".equals(name)) {
                        return System.identityHashCode(proxy);
                    } else if ("toString".equals(name)) {
                        return "DynamicIFunctionValueWatcher@" + Integer.toHexString(System.identityHashCode(proxy));
                    }
                    return null;
                }
            };

            Object watcher = Proxy.newProxyInstance(
                    watcherIface.getClassLoader() != null ? watcherIface.getClassLoader() : fnObj.getClass().getClassLoader(),
                    new Class<?>[]{watcherIface},
                    handler);

            Method regMethod;
            Object regResult;
            if (funcIds != null && funcIds.length > 0) {
                regMethod = fnObj.getClass().getMethod("registerFunctionValueWatcher", int[].class, watcherIface);
                regResult = regMethod.invoke(fnObj, funcIds, watcher);
            } else {
                regMethod = fnObj.getClass().getMethod("registerFunctionValueWatcher", watcherIface);
                regResult = regMethod.invoke(fnObj, watcher);
            }

            if (outRegistered != null && outRegistered.length > 0) {
                outRegistered[0] = !(regResult instanceof Boolean) || (Boolean) regResult;
            }
            return watcher;
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean unregisterTypedWatcher(Object fnObj, Object watcherObj) {
        if (fnObj == null || watcherObj == null) {
            return false;
        }
        try {
            Class<?> watcherIface = Class.forName(
                    "com.ecarx.xui.adaptapi.car.base.ICarFunction$IFunctionValueWatcher");
            Method unregMethod = fnObj.getClass().getMethod("unregisterFunctionValueWatcher", watcherIface);
            Object res = unregMethod.invoke(fnObj, watcherObj);
            return !(res instanceof Boolean) || (Boolean) res;
        } catch (Throwable t) {
            return false;
        }
    }
}
