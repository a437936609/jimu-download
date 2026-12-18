package com.uestcit.download.perm;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 开机自启管理：按包启用/禁用监听 BOOT 类广播的 Receiver。
 * <p>
 * 753 原车应用自启策略在 {@code /system|data/etc/app_ecarx_policy.xml}
 * （FTAppManager {@code AppPolicyManagerImpl} 的 {@code autostart}/{@code bgstart}），
 * 无面向普通应用的公开写接口。本助手用
 * {@link PackageManager#setComponentEnabledSetting} 落盘，与权限页其它开关一致，
 * 需 {@code CHANGE_COMPONENT_ENABLED_STATE} + system UID。
 */
public final class BootAutoStartHelper {

    /** 视为「开机自启」的广播 action（含部分 OEM quickboot）。 */
    private static final String[] BOOT_ACTIONS = {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
    };

    private final Context context;

    public BootAutoStartHelper(Context context) {
        this.context = context.getApplicationContext();
    }

    /** 该包是否声明了任一开机类广播 Receiver。 */
    public boolean hasBootReceivers(String packageName) {
        return !listBootReceivers(packageName).isEmpty();
    }

    /**
     * 是否允许自启：至少一个开机 Receiver 当前有效启用。
     * 无开机 Receiver 时返回 false（权限列表应不展示）。
     */
    public boolean isAllowed(String packageName) {
        List<ComponentName> comps = listBootReceivers(packageName);
        if (comps.isEmpty()) {
            return false;
        }
        PackageManager pm = context.getPackageManager();
        for (ComponentName cn : comps) {
            if (isComponentEffectivelyEnabled(pm, cn)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 允许：全部开机 Receiver 恢复 DEFAULT；拒绝：全部 DISABLED。
     *
     * @return 人类可读结果
     */
    public String setAllowed(String packageName, boolean allow) {
        if (TextUtils.isEmpty(packageName)) {
            return "失败: 参数无效";
        }
        List<ComponentName> comps = listBootReceivers(packageName);
        if (comps.isEmpty()) {
            return "失败: 无开机自启组件";
        }
        PackageManager pm = context.getPackageManager();
        int state = allow
                ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        int ok = 0;
        String firstErr = null;
        for (ComponentName cn : comps) {
            try {
                pm.setComponentEnabledSetting(cn, state, PackageManager.DONT_KILL_APP);
                ok++;
            } catch (Throwable t) {
                Throwable c = t;
                while (c.getCause() != null && c.getCause() != c) {
                    c = c.getCause();
                }
                if (firstErr == null) {
                    String msg = c.getMessage();
                    firstErr = c.getClass().getSimpleName()
                            + (TextUtils.isEmpty(msg) ? "" : (": " + msg));
                }
            }
        }
        boolean now = isAllowed(packageName);
        if (allow && !now) {
            return "已调用写入，但回读仍未允许（ok=" + ok + "/" + comps.size()
                    + (firstErr != null ? (", err=" + firstErr) : "") + "）";
        }
        if (!allow && now) {
            return "已调用写入，但回读仍允许（ok=" + ok + "/" + comps.size()
                    + (firstErr != null ? (", err=" + firstErr) : "") + "）";
        }
        String base = (allow ? "已允许「开机自启」 " : "已拒绝「开机自启」 ")
                + packageName + "（" + ok + "/" + comps.size() + " 组件）";
        if (firstErr != null && ok < comps.size()) {
            return base + "；部分失败: " + firstErr;
        }
        return base;
    }

    /** 调试摘要：组件数 + 允许状态。 */
    public String describe(String packageName) {
        List<ComponentName> comps = listBootReceivers(packageName);
        return "bootReceivers=" + comps.size()
                + " allowed=" + isAllowed(packageName)
                + " systemUid=" + (android.os.Process.myUid() == android.os.Process.SYSTEM_UID);
    }

    /**
     * 枚举包内监听开机类 action 的 Receiver（去重）。
     * 用 {@link PackageManager#queryBroadcastReceivers}，不依赖 GET_RECEIVERS 全量解析。
     */
    public List<ComponentName> listBootReceivers(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return Collections.emptyList();
        }
        PackageManager pm = context.getPackageManager();
        Set<String> seen = new LinkedHashSet<>();
        List<ComponentName> out = new ArrayList<>();
        for (String action : BOOT_ACTIONS) {
            Intent intent = new Intent(action);
            List<ResolveInfo> ris;
            try {
                ris = pm.queryBroadcastReceivers(intent, PackageManager.GET_DISABLED_COMPONENTS);
            } catch (Exception e) {
                continue;
            }
            if (ris == null) {
                continue;
            }
            for (ResolveInfo ri : ris) {
                if (ri == null || ri.activityInfo == null) {
                    continue;
                }
                if (!packageName.equals(ri.activityInfo.packageName)) {
                    continue;
                }
                if (TextUtils.isEmpty(ri.activityInfo.name)) {
                    continue;
                }
                ComponentName cn = new ComponentName(
                        ri.activityInfo.packageName, ri.activityInfo.name);
                String key = cn.flattenToString();
                if (seen.add(key)) {
                    out.add(cn);
                }
            }
        }
        return out;
    }

    /**
     * DEFAULT 时跟 Manifest {@code android:enabled}；DISABLED* 视为关。
     */
    private static boolean isComponentEffectivelyEnabled(PackageManager pm, ComponentName cn) {
        int state = pm.getComponentEnabledSetting(cn);
        if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED) {
            return false;
        }
        if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
            return true;
        }
        // DEFAULT：看组件自身 enabled 标志
        try {
            return pm.getReceiverInfo(cn, PackageManager.GET_DISABLED_COMPONENTS).enabled;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }
}
