package com.uestcit.download.perm;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.provider.Settings;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 通知监听（NotificationListener）与勿扰策略访问的读写。
 * <p>
 * API 28 无 {@code POST_NOTIFICATIONS} 运行时权限。通知使用权必须以
 * {@code INotificationManager}/{@link NotificationManager}
 * {@code setNotificationListenerAccessGranted} 为准——只写 Secure
 * {@code enabled_notification_listeners} 时开关可读成已开，但 NMS
 * Allowed listeners 仍为空，外部应用会反复唤起授权页。
 * 勿扰用 {@link NotificationManager} 隐藏 API
 * {@code setNotificationPolicyAccessGranted}。
 * <p>
 * 「允许通知」必须走 {@code INotificationManager}（RankingHelper / AppSettings
 * importance），不能只调 {@link NotificationManager} 客户端反射：820A 等 OEM 的
 * framework 客户端未暴露 {@code set/areNotificationsEnabledForPackage}，反射失败后
 * 若仅写 AppOps，开关显示已关但高德等仍可发通知。
 * <p>
 * 枚举 NLS 组件时兼容第三方非标准声明（如 HY {@code exported=false}、默认
 * {@code enabled=false}）：以 {@link PackageManager#getPackageInfo} +
 * {@code BIND_NOTIFICATION_LISTENER_SERVICE} 为主，intent 查询仅作补充；不得只靠
 * {@code queryIntentServices}（跨包解析不到非 exported 服务）。
 */
public final class NotificationAccessHelper {

    /** {@link android.service.notification.NotificationListenerService} 的 action。 */
    private static final String ACTION_NLS =
            "android.service.notification.NotificationListenerService";

    /** NLS 绑定权限；Manifest 以此声明即可被枚举，不依赖 exported。 */
    private static final String BIND_NLS =
            "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE";

    /**
     * 含禁用组件（与 {@link BootAutoStartHelper} 一致；
     * {@code MATCH_DISABLED_COMPONENTS} 同值）。
     */
    private static final int LISTENER_QUERY_FLAGS =
            PackageManager.GET_SERVICES | PackageManager.GET_DISABLED_COMPONENTS;

    /** Secure 键名（平台 @hide；仅作 NMS API 不可用时的只读兜底）。 */
    private static final String KEY_ENABLED_NLS = "enabled_notification_listeners";

    private final Context context;

    public NotificationAccessHelper(Context context) {
        this.context = context.getApplicationContext();
    }

    /** 该包是否声明了 NotificationListenerService。 */
    public boolean hasNotificationListener(String packageName) {
        return !listListenerComponents(packageName).isEmpty();
    }

    /**
     * 包内是否有任一 NLS 组件已被 NMS 授予监听权。
     * <p>
     * 优先 {@link NotificationManager#isNotificationListenerAccessGranted} /
     * Binder；二者皆不可用时才读 Secure（旧假写路径会把 Secure 写亮但 NMS 未开）。
     */
    public boolean isListenerEnabled(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return false;
        }
        List<ComponentName> components = listListenerComponents(packageName);
        if (components.isEmpty()) {
            return false;
        }
        boolean sawNms = false;
        for (ComponentName cn : components) {
            Boolean nms = isListenerAccessGrantedNms(cn);
            if (nms != null) {
                sawNms = true;
                if (nms) {
                    return true;
                }
            }
        }
        // NMS 可读则只信 NMS，避免 Secure 假阳性导致 UI 亮、应用仍未授权
        if (sawNms) {
            return false;
        }
        Set<ComponentName> enabled = readEnabledListeners();
        for (ComponentName cn : components) {
            if (enabled.contains(cn)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 开启/关闭该包全部 NLS 组件的通知使用权（经 NMS，与
     * {@code cmd notification allow_listener} 同路径）。
     *
     * @return 人类可读结果
     */
    public String setListenerEnabled(String packageName, boolean enable) {
        if (TextUtils.isEmpty(packageName)) {
            return "失败: 包名为空";
        }
        List<ComponentName> components = listListenerComponents(packageName);
        if (components.isEmpty()) {
            return "失败: 该包未声明通知监听服务（无 BIND_NOTIFICATION_LISTENER_SERVICE）";
        }
        StringBuilder errors = new StringBuilder();
        int invoked = 0;
        for (ComponentName cn : components) {
            String err = setListenerAccessGrantedNms(cn, enable);
            if (err == null) {
                invoked++;
            } else {
                if (errors.length() > 0) {
                    errors.append("; ");
                }
                errors.append(cn.flattenToShortString()).append(": ").append(err);
            }
        }
        if (invoked == 0) {
            return "失败: 无法经 NMS 写入通知使用权（"
                    + errors
                    + "；勿只写 Secure，外部应用不会认）";
        }
        boolean now = isListenerEnabled(packageName);
        if (enable != now) {
            return "已调用 setNotificationListenerAccessGranted，但回读仍"
                    + (enable ? "未允许 " : "未拒绝 ")
                    + packageName
                    + (errors.length() == 0 ? "" : ("；部分组件: " + errors));
        }
        return (enable ? "已允许「通知使用权」 " : "已拒绝「通知使用权」 ") + packageName;
    }

    /**
     * 经 NMS 查询单组件是否已授权；API 不可用时返回 null。
     *
     * @param component NLS 组件
     * @return true/false，或 null 表示读不到 NMS
     */
    @Nullable
    private Boolean isListenerAccessGrantedNms(ComponentName component) {
        if (component == null) {
            return null;
        }
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                return nm.isNotificationListenerAccessGranted(component);
            }
        } catch (Throwable ignored) {
            // 回落 Binder
        }
        try {
            Object inm = iNotificationManager();
            if (inm == null) {
                return null;
            }
            Class<?> iface = Class.forName("android.app.INotificationManager");
            Method m = iface.getMethod(
                    "isNotificationListenerAccessGranted", ComponentName.class);
            Object v = m.invoke(inm, component);
            if (v instanceof Boolean) {
                return (Boolean) v;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    /**
     * 经 NMS 授予/撤销单组件通知使用权（与 Settings / cmd notification 同路径）。
     *
     * @return null 成功；否则失败原因
     */
    @Nullable
    private String setListenerAccessGrantedNms(ComponentName component, boolean granted) {
        if (component == null) {
            return "组件为空";
        }
        String binderErr = setListenerAccessGrantedViaBinder(component, granted);
        if (binderErr == null) {
            return null;
        }
        String clientErr = setListenerAccessGrantedViaClient(component, granted);
        if (clientErr == null) {
            return null;
        }
        return "INotificationManager=" + binderErr + "；NotificationManager=" + clientErr;
    }

    /** Binder：优先 2 参，其次 3 参（userSet）或 ForUser。 */
    @Nullable
    private String setListenerAccessGrantedViaBinder(ComponentName component, boolean granted) {
        try {
            Object inm = iNotificationManager();
            if (inm == null) {
                return "INotificationManager 不可用";
            }
            Class<?> iface = Class.forName("android.app.INotificationManager");
            try {
                Method m = iface.getMethod(
                        "setNotificationListenerAccessGranted",
                        ComponentName.class, boolean.class);
                m.invoke(inm, component, granted);
                return null;
            } catch (NoSuchMethodException twoArgMissing) {
                try {
                    Method three = iface.getMethod(
                            "setNotificationListenerAccessGranted",
                            ComponentName.class, boolean.class, boolean.class);
                    // userSet=true：与 Settings 拨动一致，避免被策略改回
                    three.invoke(inm, component, granted, true);
                    return null;
                } catch (NoSuchMethodException threeMissing) {
                    Method forUser = iface.getMethod(
                            "setNotificationListenerAccessGrantedForUser",
                            ComponentName.class, int.class, boolean.class);
                    // myUserId 为 @hide，车机多为 user 0；反射失败则用 0
                    forUser.invoke(inm, component, currentUserId(), granted);
                    return null;
                }
            }
        } catch (Throwable t) {
            return shortThrowable(t);
        }
    }

    /** 客户端 @SystemApi 反射（部分 OEM 仅 Binder 有、客户端无）。 */
    @Nullable
    private String setListenerAccessGrantedViaClient(ComponentName component, boolean granted) {
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return "NotificationManager 不可用";
            }
            try {
                Method m = NotificationManager.class.getMethod(
                        "setNotificationListenerAccessGranted",
                        ComponentName.class, boolean.class);
                m.invoke(nm, component, granted);
                return null;
            } catch (NoSuchMethodException twoArgMissing) {
                Method three = NotificationManager.class.getMethod(
                        "setNotificationListenerAccessGranted",
                        ComponentName.class, boolean.class, boolean.class);
                three.invoke(nm, component, granted, true);
                return null;
            }
        } catch (Throwable t) {
            return shortThrowable(t);
        }
    }

    /** 是否已授予勿扰 / 通知策略访问。 */
    public boolean isPolicyAccessGranted(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return false;
        }
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return false;
            }
            Method m = NotificationManager.class.getMethod(
                    "isNotificationPolicyAccessGrantedForPackage", String.class);
            Object v = m.invoke(nm, packageName);
            return v instanceof Boolean && (Boolean) v;
        } catch (Throwable t) {
            // 旧路径：仅能查「本包」
            try {
                NotificationManager nm =
                        (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && packageName.equals(context.getPackageName())) {
                    return nm.isNotificationPolicyAccessGranted();
                }
            } catch (Throwable ignored) {
                // ignore
            }
            return false;
        }
    }

    /**
     * 授予/撤销勿扰策略访问（隐藏 API，需 system）。
     *
     * @return 人类可读结果
     */
    public String setPolicyAccessGranted(String packageName, boolean grant) {
        if (TextUtils.isEmpty(packageName)) {
            return "失败: 包名为空";
        }
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return "失败: NotificationManager 不可用";
            }
            Method m = NotificationManager.class.getMethod(
                    "setNotificationPolicyAccessGranted", String.class, boolean.class);
            m.invoke(nm, packageName, grant);
            boolean now = isPolicyAccessGranted(packageName);
            if (grant && !now) {
                return "已调用 setNotificationPolicyAccessGranted，但回读仍未允许";
            }
            return (grant ? "已允许「勿扰权限」 " : "已拒绝「勿扰权限」 ") + packageName;
        } catch (Throwable t) {
            Throwable c = t;
            while (c.getCause() != null && c.getCause() != c) {
                c = c.getCause();
            }
            String msg = c.getMessage();
            return "勿扰权限失败: " + c.getClass().getSimpleName()
                    + (TextUtils.isEmpty(msg) ? "" : (": " + msg));
        }
    }

    /**
     * 同步 SystemUI / NMS 的「应用通知」开关（RankingHelper importance）。
     * <p>
     * 优先 {@code INotificationManager.setNotificationsEnabledWithImportanceLockForPackage}
     *（与 AOSP Settings 一致，锁定用户选择）；其次无 lock 的同名 API；最后才尝试
     * {@link NotificationManager} 客户端 @hide 方法（部分 AOSP 有、本车 OEM 常无）。
     *
     * @return null 表示成功；非 null 为失败说明
     */
    @Nullable
    public String setNotificationsEnabledForPackage(String packageName, int uid, boolean enabled) {
        String binderErr = setNotificationsEnabledViaBinder(packageName, uid, enabled);
        if (binderErr == null) {
            return null;
        }
        String clientErr = setNotificationsEnabledViaClient(packageName, uid, enabled);
        if (clientErr == null) {
            return null;
        }
        return "INotificationManager=" + binderErr + "；NotificationManager=" + clientErr;
    }

    /** 读 NMS 侧通知是否开启（importance != NONE）；失败返回 null。 */
    public Boolean areNotificationsEnabledForPackage(String packageName, int uid) {
        Boolean viaBinder = areNotificationsEnabledViaBinder(packageName, uid);
        if (viaBinder != null) {
            return viaBinder;
        }
        return areNotificationsEnabledViaClient(packageName, uid);
    }

    /**
     * 经 {@code INotificationManager} 写开关（本车实际生效路径）。
     *
     * @return null 成功；否则失败原因
     */
    @Nullable
    private String setNotificationsEnabledViaBinder(String packageName, int uid, boolean enabled) {
        try {
            Object inm = iNotificationManager();
            if (inm == null) {
                return "INotificationManager 不可用";
            }
            Class<?> iface = Class.forName("android.app.INotificationManager");
            // Settings 用户拨动走 WithImportanceLock，避免随后被系统策略改回
            try {
                Method locked = iface.getMethod(
                        "setNotificationsEnabledWithImportanceLockForPackage",
                        String.class, int.class, boolean.class);
                locked.invoke(inm, packageName, uid, enabled);
                return null;
            } catch (NoSuchMethodException missingLock) {
                Method plain = iface.getMethod(
                        "setNotificationsEnabledForPackage",
                        String.class, int.class, boolean.class);
                plain.invoke(inm, packageName, uid, enabled);
                return null;
            }
        } catch (Throwable t) {
            return shortThrowable(t);
        }
    }

    /**
     * 经 {@link NotificationManager} 客户端 @hide 方法写开关（AOSP 常见；OEM 可能无此方法）。
     *
     * @return null 成功；否则失败原因
     */
    @Nullable
    private String setNotificationsEnabledViaClient(String packageName, int uid, boolean enabled) {
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return "NotificationManager 不可用";
            }
            try {
                Method locked = NotificationManager.class.getMethod(
                        "setNotificationsEnabledWithImportanceLockForPackage",
                        String.class, int.class, boolean.class);
                locked.invoke(nm, packageName, uid, enabled);
                return null;
            } catch (NoSuchMethodException missingLock) {
                Method plain = NotificationManager.class.getMethod(
                        "setNotificationsEnabledForPackage",
                        String.class, int.class, boolean.class);
                plain.invoke(nm, packageName, uid, enabled);
                return null;
            }
        } catch (Throwable t) {
            return shortThrowable(t);
        }
    }

    @Nullable
    private Boolean areNotificationsEnabledViaBinder(String packageName, int uid) {
        try {
            Object inm = iNotificationManager();
            if (inm == null) {
                return null;
            }
            Class<?> iface = Class.forName("android.app.INotificationManager");
            Method m = iface.getMethod(
                    "areNotificationsEnabledForPackage", String.class, int.class);
            Object v = m.invoke(inm, packageName, uid);
            if (v instanceof Boolean) {
                return (Boolean) v;
            }
        } catch (Throwable ignored) {
            // 回落客户端
        }
        return null;
    }

    @Nullable
    private Boolean areNotificationsEnabledViaClient(String packageName, int uid) {
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return null;
            }
            Method m = NotificationManager.class.getMethod(
                    "areNotificationsEnabledForPackage", String.class, int.class);
            Object v = m.invoke(nm, packageName, uid);
            if (v instanceof Boolean) {
                return (Boolean) v;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    /**
     * 取 {@code INotificationManager} Binder 代理（ServiceManager + Stub.asInterface）。
     *
     * @return 代理或 null
     */
    @Nullable
    private Object iNotificationManager() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getService = sm.getMethod("getService", String.class);
            Object raw = getService.invoke(null, Context.NOTIFICATION_SERVICE);
            if (!(raw instanceof IBinder)) {
                return null;
            }
            Class<?> stub = Class.forName("android.app.INotificationManager$Stub");
            Method asInterface = stub.getMethod("asInterface", IBinder.class);
            return asInterface.invoke(null, raw);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 展开 cause 后的短错误文案。 */
    private static String shortThrowable(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        String msg = c.getMessage();
        return c.getClass().getSimpleName()
                + (TextUtils.isEmpty(msg) ? "" : (": " + msg));
    }

    /** 当前 userId（{@code UserHandle.myUserId} @hide；失败回落 0）。 */
    private static int currentUserId() {
        try {
            Method m = Class.forName("android.os.UserHandle").getMethod("myUserId");
            Object v = m.invoke(null);
            if (v instanceof Integer) {
                return (Integer) v;
            }
        } catch (Throwable ignored) {
            // 车机单用户
        }
        return 0;
    }

    /**
     * 枚举包内可授权的 NLS 组件。
     * <p>
     * 主路径按 {@link #BIND_NLS} 扫 {@link PackageInfo#services}（兼容
     * {@code exported=false} / 默认 disabled）；再合并标准 action 的
     * {@code queryIntentServices} 结果并去重。
     */
    private List<ComponentName> listListenerComponents(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return Collections.emptyList();
        }
        PackageManager pm = context.getPackageManager();
        LinkedHashSet<ComponentName> out = new LinkedHashSet<>();

        try {
            PackageInfo pi = pm.getPackageInfo(packageName, LISTENER_QUERY_FLAGS);
            if (pi != null && pi.services != null) {
                for (ServiceInfo si : pi.services) {
                    if (si == null || !packageName.equals(si.packageName)) {
                        continue;
                    }
                    if (BIND_NLS.equals(si.permission)) {
                        out.add(new ComponentName(si.packageName, si.name));
                    }
                }
            }
        } catch (PackageManager.NameNotFoundException e) {
            return Collections.emptyList();
        } catch (Exception ignored) {
            // 继续 intent 补充
        }

        try {
            Intent intent = new Intent(ACTION_NLS);
            intent.setPackage(packageName);
            List<ResolveInfo> resolved = pm.queryIntentServices(intent, LISTENER_QUERY_FLAGS);
            if (resolved != null) {
                for (ResolveInfo ri : resolved) {
                    ServiceInfo si = ri.serviceInfo;
                    if (si == null || !packageName.equals(si.packageName)) {
                        continue;
                    }
                    out.add(new ComponentName(si.packageName, si.name));
                }
            }
        } catch (Exception ignored) {
            // ignore
        }

        if (out.isEmpty()) {
            return Collections.emptyList();
        }
        return new ArrayList<>(out);
    }

    /** 仅 NMS API 均不可用时的只读兜底；不得再据此 putString 假装已授权。 */
    private Set<ComponentName> readEnabledListeners() {
        Set<ComponentName> out = new HashSet<>();
        String raw;
        try {
            raw = Settings.Secure.getString(
                    context.getContentResolver(), KEY_ENABLED_NLS);
        } catch (Throwable t) {
            return out;
        }
        if (TextUtils.isEmpty(raw)) {
            return out;
        }
        for (String part : raw.split(":")) {
            if (TextUtils.isEmpty(part)) {
                continue;
            }
            ComponentName cn = ComponentName.unflattenFromString(part);
            if (cn != null) {
                out.add(cn);
            }
        }
        return out;
    }
}
