package com.uestcit.download.perm;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Process;
import android.os.UserHandle;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按包装载<strong>全部</strong>危险运行时权限（逐条）+ 常见特殊 AppOps，并特权开关。
 * <p>
 * 车机无 Settings.apk / 系统授权页不可靠：管理页列出所有可开项；
 * API 走 {@code grantRuntimePermission} / {@code revokeRuntimePermission} /
 * {@code AppOpsManager.setMode}（需 system UID）。
 * <p>
 * 申请弹窗三选项对齐安卓：同意 / 本次拒绝 / 拒绝并不再提醒
 * （运行时用 {@code USER_SET}/{@code USER_FIXED}；特殊项用 {@link PermissionNeverAsk}）。
 */
public final class AppPermissionController {

    /** {@link PermissionInfo#PROTECTION_DANGEROUS}。 */
    private static final int PROTECTION_DANGEROUS = 1;
    /** {@code PermissionInfo.PROTECTION_MASK_BASE}。 */
    private static final int PROTECTION_MASK_BASE = 0xf;
    /** {@code PackageManager.FLAG_PERMISSION_USER_SET}。 */
    private static final int FLAG_PERMISSION_USER_SET = 1;
    /** {@code PackageManager.FLAG_PERMISSION_USER_FIXED}（不再询问）。 */
    private static final int FLAG_PERMISSION_USER_FIXED = 1 << 1;
    /** {@code PackageManager.FLAG_PERMISSION_POLICY_FIXED}。 */
    private static final int FLAG_PERMISSION_POLICY_FIXED = 1 << 2;
    /** {@code PackageManager.FLAG_PERMISSION_SYSTEM_FIXED}。 */
    private static final int FLAG_PERMISSION_SYSTEM_FIXED = 1 << 4;
    private static final int IMMUTABLE_PERMISSION_FLAGS =
            FLAG_PERMISSION_POLICY_FIXED | FLAG_PERMISSION_SYSTEM_FIXED;
    /** {@code PackageInfo.REQUESTED_PERMISSION_GRANTED}。 */
    private static final int REQUESTED_PERMISSION_GRANTED = 1 << 1;

    /** 申请弹窗决策：同意。 */
    public static final int DECISION_ALLOW = 1;
    /** 申请弹窗决策：本次拒绝（下次仍可弹）。 */
    public static final int DECISION_DENY_ONCE = 2;
    /** 申请弹窗决策：拒绝并不再提醒。 */
    public static final int DECISION_DENY_FOREVER = 3;

    private final Context context;
    private final SpecialAppOps specialAppOps;
    private final PermissionNeverAsk neverAsk;

    public AppPermissionController(Context context) {
        this.context = context.getApplicationContext();
        this.specialAppOps = new SpecialAppOps(this.context);
        this.neverAsk = new PermissionNeverAsk(this.context);
    }

    /** 特殊权限「不再提醒」记录（供 ManageAppOp / 未知来源复用）。 */
    @NonNull
    public PermissionNeverAsk neverAsk() {
        return neverAsk;
    }

    /**
     * 列出目标包全部可管理项：每条危险运行时权限一行 + 已声明的特殊 AppOps。
     *
     * @return 按类型/标签排序；包不存在返回空列表
     */
    public List<RuntimePermissionGroup> listGroups(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return Collections.emptyList();
        }
        PackageManager pm = context.getPackageManager();
        PackageInfo pi;
        try {
            pi = pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS);
        } catch (PackageManager.NameNotFoundException e) {
            return Collections.emptyList();
        }
        if (pi.requestedPermissions == null || pi.requestedPermissions.length == 0) {
            return appendSpecialAppOps(packageName, pi, new ArrayList<RuntimePermissionGroup>());
        }

        // 用 LinkedHashMap 保序，key=权限名 → 一行一条，不再合并 modern 组
        Map<String, RuntimePermissionGroup> byPerm = new LinkedHashMap<>();
        UserHandle user = Process.myUserHandle();
        int[] flagsArr = pi.requestedPermissionsFlags;

        for (int i = 0; i < pi.requestedPermissions.length; i++) {
            String permName = pi.requestedPermissions[i];
            PermissionInfo permInfo = runtimePermissionInfo(pi, permName);
            if (permInfo == null) {
                continue;
            }

            CharSequence label = permInfo.loadLabel(pm);
            if (label == null || label.length() == 0) {
                label = permName;
            }
            RuntimePermissionGroup row = new RuntimePermissionGroup(
                    permName, label, permName, RuntimePermissionGroup.KIND_RUNTIME);
            boolean granted = flagsArr != null
                    && i < flagsArr.length
                    && (flagsArr[i] & REQUESTED_PERMISSION_GRANTED) != 0;
            int pmFlags = getPermissionFlags(pm, permName, packageName, user);
            boolean systemFixed = (pmFlags & IMMUTABLE_PERMISSION_FLAGS) != 0;
            row.add(new RuntimePermissionGroup.PermEntry(permName, granted, systemFixed));
            byPerm.put(permName, row);
        }

        List<RuntimePermissionGroup> out = new ArrayList<>(byPerm.values());
        appendSpecialAppOps(packageName, pi, out);
        Collections.sort(out);
        return out;
    }

    /**
     * 将请求数组中的权限做成行（供系统权限申请弹窗复用）。
     * <p>
     * 已管理的特殊项（如 API28 合成的 {@code POST_NOTIFICATIONS}）走 AppOps 行，
     * 用 {@link SpecialAppOps.Kind#label} 与 {@link SpecialAppOps#isAllowed}，
     * 避免当未知运行时权限展示导致点允许却落不了盘。
     * <p>
     * 仅包含<strong>可交互</strong>项：已授权、Manifest 未声明的运行时权限不会进列表
     * （后者平台无法 grant，展示只会误导用户反复点允许）。完整结果见
     * {@link #reviewRequest}。
     *
     * @param packageName 申请方包名
     * @param requested   Intent 里的权限名数组
     */
    public List<RuntimePermissionGroup> listRequested(
            String packageName, String[] requested) {
        return reviewRequest(packageName, requested).promptRows;
    }

    /**
     * 校验并拆分一次 {@code REQUEST_PERMISSIONS}：哪些可弹窗、哪些应静默回传。
     * <ul>
     *   <li>特殊 AppOps：先校验 Manifest/组件资格；已允许 → 静默 GRANTED</li>
     *   <li>运行时：未在目标包 Manifest 声明 → 静默 DENIED（无法 grant）</li>
     *   <li>运行时：已授权 → 静默 GRANTED</li>
     *   <li>仅未锁定、支持运行时授权的危险权限可弹窗</li>
     * </ul>
     */
    @NonNull
    public RequestReview reviewRequest(String packageName, String[] requested) {
        RequestReview review = new RequestReview(
                requested != null ? requested : new String[0]);
        if (TextUtils.isEmpty(packageName) || requested == null || requested.length == 0) {
            return review;
        }
        PackageInfo pi = packageInfo(packageName);
        if (pi == null) {
            return review;
        }
        PackageManager pm = context.getPackageManager();
        UserHandle user = Process.myUserHandle();
        for (int i = 0; i < requested.length; i++) {
            String permName = requested[i];
            if (TextUtils.isEmpty(permName)) {
                review.autoResults[i] = PackageManager.PERMISSION_DENIED;
                continue;
            }
            SpecialAppOps.Kind special = SpecialAppOps.findByPermission(permName);
            if (special != null) {
                if (!specialAppOps.shouldShow(packageName, pi, special)) {
                    continue;
                }
                boolean allowed = specialAppOps.isAllowed(packageName, special);
                if (allowed) {
                    review.autoResults[i] = PackageManager.PERMISSION_GRANTED;
                    continue;
                }
                // 「拒绝并不再提醒」：静默 DENIED，不再弹窗
                if (isPermissionFixed(packageName, permName)
                        || neverAsk.isSet(packageName, special.permission)) {
                    review.autoResults[i] = PackageManager.PERMISSION_DENIED;
                    continue;
                }
                String detail = special.opstr != null
                        ? (special.permission + " / " + special.opstr)
                        : special.permission;
                RuntimePermissionGroup row = new RuntimePermissionGroup(
                        special.permission,
                        special.label,
                        detail,
                        RuntimePermissionGroup.KIND_APP_OP);
                row.appOpAllowed = false;
                review.promptRows.add(row);
                review.promptIndex.add(i);
                continue;
            }
            // 未声明：平台 grantRuntimePermission 必失败，不进弹窗
            if (!packageDeclaresPermission(pi, permName)) {
                review.autoResults[i] = PackageManager.PERMISSION_DENIED;
                review.undeclaredCount++;
                continue;
            }
            boolean granted = pm.checkPermission(permName, packageName)
                    == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                review.autoResults[i] = PackageManager.PERMISSION_GRANTED;
                continue;
            }
            PermissionInfo permInfo = runtimePermissionInfo(pi, permName);
            if (permInfo == null) {
                continue;
            }
            CharSequence label = permInfo.loadLabel(pm);
            if (TextUtils.isEmpty(label)) {
                label = permName;
            }
            int pmFlags = getPermissionFlags(pm, permName, packageName, user);
            boolean systemFixed = (pmFlags & IMMUTABLE_PERMISSION_FLAGS) != 0;
            boolean userFixed = (pmFlags & FLAG_PERMISSION_USER_FIXED) != 0;
            RuntimePermissionGroup row = new RuntimePermissionGroup(
                    permName, label, permName, RuntimePermissionGroup.KIND_RUNTIME);
            row.add(new RuntimePermissionGroup.PermEntry(permName, false, systemFixed));
            if (systemFixed || userFixed || neverAsk.isSet(packageName, permName)) {
                // 系统/策略锁定或用户「不再提醒」：静默 DENIED
                review.autoResults[i] = PackageManager.PERMISSION_DENIED;
                continue;
            }
            // 待用户决定：先占 DENIED（0=GRANTED，不能留默认 0）
            review.autoResults[i] = PackageManager.PERMISSION_DENIED;
            review.promptRows.add(row);
            review.promptIndex.add(i);
        }
        return review;
    }

    /**
     * 一次权限申请的拆分结果：弹窗行 + 与 {@code requested} 对齐的结果槽。
     * 无需 UI 的下标已是最终 GRANTED/DENIED；需弹窗的下标先为 DENIED，
     * 由 {@link com.uestcit.download.GrantPermissionsActivity} 在允许/拒绝时覆盖。
     */
    public static final class RequestReview {
        /** 与请求数组等长；静默项已是终态，弹窗项先为 DENIED。 */
        public final int[] autoResults;
        /** 需要用户点允许/拒绝的行。 */
        public final List<RuntimePermissionGroup> promptRows = new ArrayList<>();
        /** {@link #promptRows} 对应在请求数组中的下标。 */
        public final List<Integer> promptIndex = new ArrayList<>();
        /** Manifest 未声明而被静默拒绝的条数（诊断用）。 */
        public int undeclaredCount;

        RequestReview(String[] requested) {
            this.autoResults = new int[requested.length];
            // 默认 DENIED；PERMISSION_GRANTED==0，切勿依赖数组零值当「未填」
            for (int i = 0; i < this.autoResults.length; i++) {
                this.autoResults[i] = PackageManager.PERMISSION_DENIED;
            }
        }

        /** 是否还有需要弹窗的可授予项。 */
        public boolean needsUi() {
            return !promptRows.isEmpty();
        }
    }

    /**
     * 一键授予列表中全部可改项。
     *
     * @return 人类可读摘要
     */
    public String grantAll(String packageName, List<RuntimePermissionGroup> groups) {
        if (groups == null || groups.isEmpty()) {
            return "无可开启权限";
        }
        int ok = 0;
        int fail = 0;
        for (RuntimePermissionGroup g : groups) {
            if (g.isSystemFixed()) {
                continue;
            }
            boolean skipped = g.kind == RuntimePermissionGroup.KIND_RUNTIME
                    && !g.getPermissions().isEmpty();
            for (RuntimePermissionGroup.PermEntry p : g.getPermissions()) {
                skipped &= p.systemFixed;
            }
            grantGroup(packageName, g);
            if (skipped || refreshGrantedState(packageName, g)) {
                ok++;
            } else {
                fail++;
            }
        }
        return "已开启 " + ok + " 项" + (fail > 0 ? ("，失败 " + fail) : "");
    }

    /**
     * 申请弹窗统一决策入口。
     *
     * @param decision {@link #DECISION_ALLOW} / {@link #DECISION_DENY_ONCE} /
     *                 {@link #DECISION_DENY_FOREVER}
     * @return 同意时表示是否已允许；拒绝时恒为 false（结果仍为 DENIED）
     */
    public boolean applyDecision(String packageName, String permission, int decision) {
        if (decision == DECISION_ALLOW) {
            return grantPermission(packageName, permission);
        }
        if (decision == DECISION_DENY_FOREVER) {
            return denyPermissionForever(packageName, permission);
        }
        return denyPermissionOnce(packageName, permission);
    }

    /**
     * 授予单条权限（供系统申请弹窗「同意」）。
     * <p>
     * 特殊项（通知等）走 {@link SpecialAppOps#setAllowed}，用 {@code isAllowed} 判定；
     * 勿对 API28 的 {@code POST_NOTIFICATIONS} 调 {@code grantRuntimePermission}
     *（平台无此运行时权限，会失败并导致调用方反复拉起申请页）。
     * 同意时清除「不再提醒」并写 {@code USER_SET}、清 {@code USER_FIXED}。
     *
     * @return true 表示写入后已允许（运行时看 checkPermission，特殊项看 isAllowed）
     */
    public boolean grantPermission(String packageName, String permission) {
        if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(permission)) {
            return false;
        }
        PackageInfo pi = packageInfo(packageName);
        if (pi == null) {
            return false;
        }
        SpecialAppOps.Kind special = SpecialAppOps.findByPermission(permission);
        if (special != null) {
            if (!specialAppOps.shouldShow(packageName, pi, special)
                    || isPermissionFixed(packageName, permission)) {
                return false;
            }
            specialAppOps.setAllowed(packageName, special, true);
            if (specialAppOps.isAllowed(packageName, special)) {
                neverAsk.clear(packageName, permission);
            }
            return specialAppOps.isAllowed(packageName, special);
        }
        if (!grantRuntime(packageName, permission)) {
            return false;
        }
        // 同意：标记用户已决定，并清除「不再询问」
        updatePermissionFlags(permission, packageName,
                FLAG_PERMISSION_USER_SET | FLAG_PERMISSION_USER_FIXED,
                FLAG_PERMISSION_USER_SET);
        boolean granted = context.getPackageManager().checkPermission(permission, packageName)
                == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            neverAsk.clear(packageName, permission);
        }
        return granted;
    }

    /**
     * 本次拒绝：回传 DENIED，下次申请仍可弹窗。
     * <p>
     * 运行时写 {@code USER_SET}、清 {@code USER_FIXED}；特殊项落盘拒绝但不记 neverAsk。
     */
    public boolean denyPermissionOnce(String packageName, String permission) {
        if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(permission)) {
            return false;
        }
        PackageInfo pi = packageInfo(packageName);
        if (pi == null) {
            return false;
        }
        SpecialAppOps.Kind special = SpecialAppOps.findByPermission(permission);
        if (special != null) {
            if (!specialAppOps.shouldShow(packageName, pi, special)) {
                return false;
            }
            specialAppOps.setAllowed(packageName, special, false);
            boolean denied = !specialAppOps.isAllowed(packageName, special);
            if (denied) {
                neverAsk.clear(packageName, permission);
            }
            return denied;
        }
        if (runtimePermissionInfo(pi, permission) == null
                || isPermissionFixed(packageName, permission)) {
            return false;
        }
        updatePermissionFlags(permission, packageName,
                FLAG_PERMISSION_USER_SET | FLAG_PERMISSION_USER_FIXED,
                FLAG_PERMISSION_USER_SET);
        neverAsk.clear(packageName, permission);
        return context.getPackageManager().checkPermission(permission, packageName)
                == PackageManager.PERMISSION_DENIED;
    }

    /**
     * 拒绝并不再提醒：回传 DENIED，后续同权限申请静默拒绝。
     * <p>
     * 运行时写 {@code USER_SET|USER_FIXED}；特殊项落盘拒绝 + {@link PermissionNeverAsk}。
     */
    public boolean denyPermissionForever(String packageName, String permission) {
        if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(permission)) {
            return false;
        }
        PackageInfo pi = packageInfo(packageName);
        if (pi == null) {
            return false;
        }
        SpecialAppOps.Kind special = SpecialAppOps.findByPermission(permission);
        if (special != null) {
            if (!specialAppOps.shouldShow(packageName, pi, special)) {
                return false;
            }
            specialAppOps.setAllowed(packageName, special, false);
            if (specialAppOps.isAllowed(packageName, special)) {
                return false;
            }
            neverAsk.set(packageName, special.permission);
            return true;
        }
        if (runtimePermissionInfo(pi, permission) == null
                || isPermissionFixed(packageName, permission)) {
            return false;
        }
        updatePermissionFlags(permission, packageName,
                FLAG_PERMISSION_USER_SET | FLAG_PERMISSION_USER_FIXED,
                FLAG_PERMISSION_USER_SET | FLAG_PERMISSION_USER_FIXED);
        if ((getPermissionFlags(context.getPackageManager(), permission,
                packageName, Process.myUserHandle()) & FLAG_PERMISSION_USER_FIXED) == 0) {
            return false;
        }
        neverAsk.set(packageName, permission);
        return true;
    }

    /**
     * @deprecated 使用 {@link #denyPermissionOnce}；保留给旧调用点。
     */
    @Deprecated
    public boolean denyPermission(String packageName, String permission) {
        return denyPermissionOnce(packageName, permission);
    }

    /**
     * 开启一行（运行时或 AppOps）。
     *
     * @return 人类可读结果
     */
    public String grantGroup(String packageName, RuntimePermissionGroup group) {
        if (group == null || TextUtils.isEmpty(packageName)) {
            return "失败: 参数无效";
        }
        if (group.isSystemFixed()) {
            return "失败: 系统锁定，不可更改";
        }
        if (group.kind == RuntimePermissionGroup.KIND_APP_OP) {
            return setAppOp(packageName, group, true);
        }
        int ok = 0;
        int fail = 0;
        for (RuntimePermissionGroup.PermEntry p : group.getPermissions()) {
            if (p.systemFixed) {
                continue;
            }
            if (p.granted) {
                ok++;
                continue;
            }
            if (grantPermission(packageName, p.name)) {
                p.granted = true;
                ok++;
            } else {
                fail++;
            }
        }
        if (fail > 0 && ok == 0) {
            return "授权失败: " + group.name;
        }
        if (fail > 0) {
            return "部分授权成功（失败 " + fail + "）";
        }
        return "已允许「" + group.label + "」";
    }

    /**
     * 关闭一行（运行时或 AppOps）。
     *
     * @return 人类可读结果
     */
    public String revokeGroup(String packageName, RuntimePermissionGroup group) {
        if (group == null || TextUtils.isEmpty(packageName)) {
            return "失败: 参数无效";
        }
        if (group.isSystemFixed()) {
            return "失败: 系统锁定，不可更改";
        }
        if (group.kind == RuntimePermissionGroup.KIND_APP_OP) {
            return setAppOp(packageName, group, false);
        }
        int ok = 0;
        int fail = 0;
        for (RuntimePermissionGroup.PermEntry p : group.getPermissions()) {
            if (p.systemFixed) {
                continue;
            }
            if (!p.granted) {
                ok++;
                continue;
            }
            if (revokeRuntime(packageName, p.name)) {
                neverAsk.clear(packageName, p.name);
                updatePermissionFlags(p.name, packageName,
                        FLAG_PERMISSION_USER_SET | FLAG_PERMISSION_USER_FIXED,
                        FLAG_PERMISSION_USER_SET);
                p.granted = false;
                ok++;
            } else {
                fail++;
            }
        }
        if (fail > 0 && ok == 0) {
            return "撤销失败: " + group.name;
        }
        if (fail > 0) {
            return "部分撤销成功（失败 " + fail + "）";
        }
        return "已拒绝「" + group.label + "」";
    }

    /**
     * 追加特殊权限行：允许通知（alwaysShow）+ 已声明/有组件的特殊项。
     * 见 {@link SpecialAppOps#MANAGED_KINDS}。
     */
    private List<RuntimePermissionGroup> appendSpecialAppOps(
            String packageName, PackageInfo pi, List<RuntimePermissionGroup> out) {
        for (SpecialAppOps.Kind kind : SpecialAppOps.MANAGED_KINDS) {
            if (!specialAppOps.shouldShow(packageName, pi, kind)) {
                continue;
            }
            String detail = kind.opstr != null
                    ? (kind.permission + " / " + kind.opstr)
                    : kind.permission;
            RuntimePermissionGroup row = new RuntimePermissionGroup(
                    kind.permission,
                    kind.label,
                    detail,
                    RuntimePermissionGroup.KIND_APP_OP);
            row.appOpAllowed = specialAppOps.isAllowed(packageName, kind);
            out.add(row);
        }
        return out;
    }

    private String setAppOp(String packageName, RuntimePermissionGroup group, boolean allow) {
        SpecialAppOps.Kind kind = SpecialAppOps.findByPermission(group.name);
        if (kind == null) {
            return "失败: 未知 AppOps";
        }
        String msg = specialAppOps.setAllowed(packageName, kind, allow);
        group.appOpAllowed = specialAppOps.isAllowed(packageName, kind);
        return msg;
    }

    private boolean grantRuntime(String packageName, String permission) {
        PackageInfo pi = packageInfo(packageName);
        if (pi == null || runtimePermissionInfo(pi, permission) == null) {
            return false;
        }
        if (isPermissionFixed(packageName, permission)) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            Method m = PackageManager.class.getMethod(
                    "grantRuntimePermission", String.class, String.class, UserHandle.class);
            m.invoke(pm, packageName, permission, Process.myUserHandle());
            return pm.checkPermission(permission, packageName)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    @Nullable
    private PackageInfo packageInfo(String packageName) {
        try {
            return context.getPackageManager()
                    .getPackageInfo(packageName, PackageManager.GET_PERMISSIONS);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean packageDeclaresPermission(@Nullable PackageInfo pi,
                                                      String permission) {
        if (pi == null || pi.requestedPermissions == null) {
            return false;
        }
        for (String p : pi.requestedPermissions) {
            if (permission.equals(p)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private PermissionInfo runtimePermissionInfo(PackageInfo pi, String permission) {
        if (!packageDeclaresPermission(pi, permission)) {
            return null;
        }
        try {
            PermissionInfo info = context.getPackageManager()
                    .getPermissionInfo(permission, 0);
            if ((info.protectionLevel & PROTECTION_MASK_BASE) != PROTECTION_DANGEROUS) {
                return null;
            }
            if (pi.applicationInfo != null
                    && pi.applicationInfo.targetSdkVersion <= 22
                    && !"android".equals(info.packageName)) {
                return null;
            }
            return info;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean isPermissionFixed(String packageName, String permission) {
        int flags = getPermissionFlags(context.getPackageManager(), permission,
                packageName, Process.myUserHandle());
        return (flags & IMMUTABLE_PERMISSION_FLAGS) != 0;
    }

    private boolean refreshGrantedState(String packageName, RuntimePermissionGroup group) {
        if (group.kind == RuntimePermissionGroup.KIND_APP_OP) {
            SpecialAppOps.Kind kind = SpecialAppOps.findByPermission(group.name);
            return kind != null && specialAppOps.isAllowed(packageName, kind);
        }
        for (RuntimePermissionGroup.PermEntry p : group.getPermissions()) {
            if (p.systemFixed) {
                continue;
            }
            boolean granted = context.getPackageManager().checkPermission(
                    p.name, packageName) == PackageManager.PERMISSION_GRANTED;
            if (granted != p.granted) {
                p.granted = granted;
            }
        }
        return group.isGranted();
    }

    private boolean revokeRuntime(String packageName, String permission) {
        PackageInfo pi = packageInfo(packageName);
        if (pi == null || runtimePermissionInfo(pi, permission) == null
                || isPermissionFixed(packageName, permission)) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            Method m = PackageManager.class.getMethod(
                    "revokeRuntimePermission", String.class, String.class, UserHandle.class);
            m.invoke(pm, packageName, permission, Process.myUserHandle());
            return pm.checkPermission(permission, packageName)
                    == PackageManager.PERMISSION_DENIED;
        } catch (Throwable t) {
            return false;
        }
    }

    private int getPermissionFlags(PackageManager pm, String permission,
                                   String packageName, UserHandle user) {
        try {
            Method m = PackageManager.class.getMethod(
                    "getPermissionFlags", String.class, String.class, UserHandle.class);
            Object v = m.invoke(pm, permission, packageName, user);
            if (v instanceof Integer) {
                return (Integer) v;
            }
        } catch (Throwable ignored) {
            // 旧 stub 无此方法则视为无锁定标志
        }
        return 0;
    }

    /**
     * 写运行时权限用户标志（{@code updatePermissionFlags}）。
     * mask 指定改哪些位，values 为新值（对齐 AOSP GrantPermissionsActivity）。
     */
    private void updatePermissionFlags(String permission, String packageName,
                                       int flagMask, int flagValues) {
        try {
            PackageManager pm = context.getPackageManager();
            Method m = PackageManager.class.getMethod(
                    "updatePermissionFlags",
                    String.class, String.class, int.class, int.class, UserHandle.class);
            m.invoke(pm, permission, packageName, flagMask, flagValues,
                    Process.myUserHandle());
        } catch (Throwable ignored) {
            // 无特权或 stub 缺方法时忽略；至少 DENIED 结果仍会回传
        }
    }
}
