package com.uestcit.download.perm;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.reflect.Method;

/**
 * 解析「谁在申请权限」的目标包名。
 * <p>
 * 对齐安卓 Settings / PackageInstaller：带 {@code package:} 或 extras 时用显式目标；
 * 否则用 {@code getCallingPackage}（{@code startActivityForResult}）、
 * 隐藏 {@code getLaunchedFromPackage}（普通 {@code startActivity} 也能拿到发起方），
 * 再回落到 {@code getReferrer()} 的 {@code android-app://}。
 * 解析不到才允许走「管理列表」；申请场景不应落到全量列表。
 */
public final class RequesterPackage {

    private RequesterPackage() {
    }

    /**
     * 从 Intent + Activity 解析申请方 / 目标包。
     *
     * @param activity 当前承接页（用于 calling / launchedFrom / referrer）
     * @param intent   系统或应用传入的设置/授权 Intent
     * @return 目标包名；无法识别时 null（调用方再决定是否展示列表）
     */
    @Nullable
    public static String resolve(@Nullable Activity activity, @Nullable Intent intent) {
        String fromIntent = fromIntentDataAndExtras(intent);
        if (!TextUtils.isEmpty(fromIntent)) {
            return fromIntent;
        }
        if (activity == null) {
            return null;
        }
        String caller = activity.getCallingPackage();
        if (!TextUtils.isEmpty(caller) && !isSelfOrPermissionUi(activity, caller)) {
            return caller;
        }
        String launched = launchedFromPackage(activity);
        if (!TextUtils.isEmpty(launched) && !isSelfOrPermissionUi(activity, launched)) {
            return launched;
        }
        String referrer = fromReferrer(activity);
        if (!TextUtils.isEmpty(referrer) && !isSelfOrPermissionUi(activity, referrer)) {
            return referrer;
        }
        return null;
    }

    /** Intent data {@code package:} 与常见 PACKAGE_NAME extras。 */
    @Nullable
    public static String fromIntentDataAndExtras(@Nullable Intent intent) {
        if (intent == null) {
            return null;
        }
        Uri data = intent.getData();
        if (data != null && "package".equals(data.getScheme())) {
            String ssp = data.getSchemeSpecificPart();
            if (!TextUtils.isEmpty(ssp)) {
                return ssp;
            }
        }
        String extra = intent.getStringExtra(Intent.EXTRA_PACKAGE_NAME);
        if (TextUtils.isEmpty(extra)) {
            extra = intent.getStringExtra("android.intent.extra.PACKAGE_NAME");
        }
        if (TextUtils.isEmpty(extra)) {
            // PackageInstaller 偶发把包名塞进此 extra（字符串，非 Parcelable）
            extra = intent.getStringExtra(
                    "com.android.packageinstaller.permission.ui.extra.PACKAGE_INFO");
            if (!TextUtils.isEmpty(extra) && (extra.indexOf('.') <= 0 || extra.contains(" "))) {
                extra = null;
            }
        }
        return TextUtils.isEmpty(extra) ? null : extra;
    }

    /**
     * 应用显示名；未安装时回落包名。
     */
    @NonNull
    public static CharSequence label(@NonNull Activity activity, @NonNull String packageName) {
        try {
            PackageManager pm = activity.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(packageName, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            return label != null ? label : packageName;
        } catch (PackageManager.NameNotFoundException e) {
            return packageName;
        }
    }

    /**
     * 应用图标；失败返回 null（调用方隐藏 ImageView）。
     */
    @Nullable
    public static Drawable icon(@NonNull Activity activity, @NonNull String packageName) {
        try {
            return activity.getPackageManager().getApplicationIcon(packageName);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    @Nullable
    private static String launchedFromPackage(@NonNull Activity activity) {
        // Activity#getLaunchedFromPackage 为 @hide，API27/28 车机可用反射
        try {
            Method m = Activity.class.getMethod("getLaunchedFromPackage");
            Object v = m.invoke(activity);
            if (v instanceof String && !TextUtils.isEmpty((String) v)) {
                return (String) v;
            }
        } catch (Throwable ignored) {
            // 无此隐藏 API 时忽略
        }
        return null;
    }

    @Nullable
    private static String fromReferrer(@NonNull Activity activity) {
        try {
            Uri referrer = activity.getReferrer();
            if (referrer == null) {
                return null;
            }
            // android-app://com.foo.bar
            if ("android-app".equals(referrer.getScheme())) {
                String host = referrer.getHost();
                return TextUtils.isEmpty(host) ? null : host;
            }
        } catch (Throwable ignored) {
            // 旧实现差异
        }
        return null;
    }

    /** 隐式发起方是本应用或系统权限 UI 时，不能当作被授权目标。 */
    private static boolean isSelfOrPermissionUi(@Nullable Activity activity, @Nullable String pkg) {
        if (TextUtils.isEmpty(pkg)) {
            return true;
        }
        if (activity != null && pkg.equals(activity.getPackageName())) {
            return true;
        }
        return "com.android.packageinstaller".equals(pkg)
                || "com.google.android.permissioncontroller".equals(pkg)
                || "com.android.permissioncontroller".equals(pkg)
                || "com.android.settings".equals(pkg);
    }
}
