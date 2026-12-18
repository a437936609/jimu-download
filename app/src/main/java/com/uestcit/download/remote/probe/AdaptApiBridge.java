package com.uestcit.download.remote.probe;

import android.content.Context;

import com.ecarx.xui.adaptapi.FunctionStatus;
import com.ecarx.xui.adaptapi.audio.audiofx.Audio;
import com.ecarx.xui.adaptapi.biometric.Biometric;
import com.ecarx.xui.adaptapi.car.Car;
import com.ecarx.xui.adaptapi.car.ICar;
import com.ecarx.xui.adaptapi.car.base.ICarFunction;
import com.ecarx.xui.adaptapi.device.Device;
import com.ecarx.xui.adaptapi.diminteraction.DimInteraction;
import com.ecarx.xui.adaptapi.dvr.Dvr;
import com.ecarx.xui.adaptapi.evs.EVS;
import com.ecarx.xui.adaptapi.input.Input;
import com.ecarx.xui.adaptapi.lighting.LightingShow;
import com.ecarx.xui.adaptapi.navigation.Navigation;
import com.ecarx.xui.adaptapi.oncall.OnCall;
import com.ecarx.xui.adaptapi.ota.OTA;
import com.ecarx.xui.adaptapi.peripherals.Peripherals;
import com.ecarx.xui.adaptapi.pms.Permission;
import com.ecarx.xui.adaptapi.policy.Policy;
import com.ecarx.xui.adaptapi.tbox.TBox;
import com.ecarx.xui.adaptapi.tpms.TPMS;
import com.ecarx.xui.adaptapi.uiinteraction.UiInteraction;
import com.ecarx.xui.adaptapi.wifiap.WifiAp;
import com.ecarx.xui.adaptapi.wpc.WPC;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 隔离的 AdaptAPI 类型安全桥接层（编译期依赖 {@code compileOnly libs/ecarx.adapterapi.jar}，
 * 运行时走车机 bootclasspath）。独立成类可确保在非车机 JVM 单测加载 {@link DynamicProbeEngine}
 * 时不会触发 {@code com.ecarx.*} 的类校验错误。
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
     * 通过 20 个类型安全工厂创建 AdaptAPI 根对象；未命中或异常时返回 null 由调用方回落反射。
     */
    static Object createTypedFactory(Context context, String factoryFqcnOrSimple,
                                     StringBuilder log) {
        String key = factoryFqcnOrSimple == null ? "" : factoryFqcnOrSimple.trim();
        String simple = key.contains(".") ? key.substring(key.lastIndexOf('.') + 1) : key;
        Context app = context.getApplicationContext();
        try {
            Object root;
            switch (simple) {
                case "Car":
                    root = Car.create(app);
                    break;
                case "Device":
                    root = Device.create(app);
                    break;
                case "Audio":
                    root = Audio.create(app);
                    break;
                case "TBox":
                    root = TBox.create(app);
                    break;
                case "OTA":
                    root = OTA.create(app);
                    break;
                case "TPMS":
                    root = TPMS.create(app);
                    break;
                case "Navigation":
                    root = Navigation.create(app);
                    break;
                case "EVS":
                    root = EVS.create(app);
                    break;
                case "Dvr":
                    root = Dvr.create(app);
                    break;
                case "WifiAp":
                    root = WifiAp.create(app);
                    break;
                case "Policy":
                    root = Policy.create(app);
                    break;
                case "Biometric":
                    root = Biometric.create(app);
                    break;
                case "DimInteraction":
                    root = DimInteraction.create(app);
                    break;
                case "UiInteraction":
                    root = UiInteraction.create(app);
                    break;
                case "OnCall":
                    root = OnCall.create(app);
                    break;
                case "Input":
                    root = Input.create(app);
                    break;
                case "LightingShow":
                    root = LightingShow.create(app);
                    break;
                case "Peripherals":
                    root = Peripherals.create(app);
                    break;
                case "WPC":
                    root = WPC.create(app);
                    break;
                case "Permission":
                    root = Permission.create(app);
                    break;
                default:
                    if (log != null) {
                        log.append("TypedFactories: unmapped ").append(simple)
                                .append(", fallback to reflection\n");
                    }
                    return null;
            }
            if (log != null) {
                log.append("TypedFactories.").append(simple).append(".create -> ")
                        .append(root == null ? "null" : root.getClass().getName()).append('\n');
            }
            return root;
        } catch (Throwable t) {
            if (log != null) {
                log.append("TypedFactories.").append(simple).append(".create FAIL: ")
                        .append(t.getClass().getSimpleName()).append(": ")
                        .append(t.getMessage()).append('\n');
            }
            return null;
        }
    }

    /**
     * 类型安全打开 {@link ICarFunction}。
     */
    static Object openTypedCarFunction(Context context, StringBuilder log) {
        try {
            ICar car = Car.create(context.getApplicationContext());
            if (car == null) {
                if (log != null) {
                    log.append("Car.create -> null\n");
                }
                return null;
            }
            if (log != null) {
                log.append("Car.create -> ").append(car.getClass().getName()).append('\n');
            }
            ICarFunction fn = car.getICarFunction();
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
     * 类型安全注册 {@link ICarFunction.IFunctionValueWatcher}（供 {@link CallbackWatchManager} 使用）。
     */
    static Object registerTypedWatcher(Object fnObj, int[] funcIds, FunctionEventSink sink,
                                       boolean[] outRegistered) {
        if (!(fnObj instanceof ICarFunction)) {
            return null;
        }
        ICarFunction fn = (ICarFunction) fnObj;
        ICarFunction.IFunctionValueWatcher watcher = new ICarFunction.IFunctionValueWatcher() {
            @Override
            public void onFunctionChanged(int funcId) {
                sink.onEvent("onFunctionChanged", funcId, null, null);
            }

            @Override
            public void onFunctionValueChanged(int funcId, int zone, int value) {
                sink.onEvent("onFunctionValueChanged", funcId, zone, value);
            }

            @Override
            public void onCustomizeFunctionValueChanged(int funcId, int zone, float value) {
                sink.onEvent("onCustomizeFunctionValueChanged", funcId, zone, value);
            }

            @Override
            public void onSupportedFunctionStatusChanged(int funcId, int zone,
                                                         FunctionStatus status) {
                sink.onEvent("onSupportedFunctionStatusChanged", funcId, zone,
                        status == null ? null : status.name());
            }

            @Override
            public void onSupportedFunctionValueChanged(int funcId, int[] values) {
                sink.onEvent("onSupportedFunctionValueChanged", funcId, null, values);
            }
        };
        boolean ok;
        if (funcIds != null && funcIds.length > 0) {
            ok = fn.registerFunctionValueWatcher(funcIds, watcher);
        } else {
            ok = fn.registerFunctionValueWatcher(watcher);
        }
        if (outRegistered != null && outRegistered.length > 0) {
            outRegistered[0] = ok;
        }
        return watcher;
    }

    static boolean unregisterTypedWatcher(Object fnObj, Object watcherObj) {
        if (fnObj instanceof ICarFunction
                && watcherObj instanceof ICarFunction.IFunctionValueWatcher) {
            return ((ICarFunction) fnObj).unregisterFunctionValueWatcher(
                    (ICarFunction.IFunctionValueWatcher) watcherObj);
        }
        return false;
    }
}
