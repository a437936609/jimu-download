package com.uestcit.download.perm;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.annotation.NonNull;

/**
 * 特殊权限（AppOps / 未知来源）「拒绝并不再提醒」的本机记录。
 * <p>
 * 运行时危险权限走 {@code PackageManager.FLAG_PERMISSION_USER_FIXED}；
 * 特殊项无该标志，用 SharedPreferences 记住，下次申请静默 DENIED 且不弹窗。
 * 用户在管理页重新「同意」时应调用 {@link #clear}。
 */
public final class PermissionNeverAsk {

    private static final String PREFS = "uestcit_perm_never_ask";

    private final SharedPreferences prefs;

    public PermissionNeverAsk(@NonNull Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 是否已对 {@code packageName}+{@code permission} 选过「不再提醒」。 */
    public boolean isSet(@NonNull String packageName, @NonNull String permission) {
        if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(permission)) {
            return false;
        }
        return prefs.getBoolean(key(packageName, permission), false);
    }

    /** 写入「拒绝并不再提醒」。 */
    public void set(@NonNull String packageName, @NonNull String permission) {
        if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(permission)) {
            return;
        }
        prefs.edit().putBoolean(key(packageName, permission), true).apply();
    }

    /** 同意或管理页重新授权时清除，允许再次弹窗。 */
    public void clear(@NonNull String packageName, @NonNull String permission) {
        if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(permission)) {
            return;
        }
        prefs.edit().remove(key(packageName, permission)).apply();
    }

    @NonNull
    private static String key(@NonNull String packageName, @NonNull String permission) {
        return packageName + '\u0001' + permission;
    }
}
