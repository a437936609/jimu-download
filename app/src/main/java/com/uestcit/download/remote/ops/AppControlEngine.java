package com.uestcit.download.remote.ops;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

import com.uestcit.download.DownloadInstaller;
import com.uestcit.download.PackageAdminController;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * 远程应用管理引擎：复用 {@link PackageAdminController} 与 {@link DownloadInstaller}，
 * 支持 app.list / app.info / app.start / app.stop / app.install。
 */
public final class AppControlEngine {

    private final Context context;
    private final PackageAdminController packageAdmin;
    private final DownloadInstaller installer;

    public AppControlEngine(Context context) {
        this.context = context.getApplicationContext();
        this.packageAdmin = new PackageAdminController(this.context);
        this.installer = new DownloadInstaller(this.context);
    }

    public JSONObject dispatch(String method, JSONObject params, boolean allowWrite) throws Exception {
        JSONObject p = params == null ? new JSONObject() : params;
        switch (method) {
            case "app.list":
                return handleList(p);
            case "app.info":
                return handleInfo(p);
            case "app.start":
                return handleStart(p);
            case "app.stop":
                if (!allowWrite) {
                    throw new SecurityException("已关闭写入/修改权限（allowWrite=false），禁止强停应用");
                }
                return handleStop(p);
            case "app.install":
                if (!allowWrite) {
                    throw new SecurityException("已关闭写入/修改权限（allowWrite=false），禁止安装应用");
                }
                return handleInstall(p);
            default:
                throw new IllegalArgumentException("未知的 app 方法：" + method);
        }
    }

    private JSONObject handleList(JSONObject p) throws Exception {
        String filterStr = p.optString("filter", "all").trim().toLowerCase(Locale.US);
        int filter = PackageAdminController.FILTER_ALL;
        if ("third_party".equals(filterStr) || "user".equals(filterStr)) {
            filter = PackageAdminController.FILTER_THIRD_PARTY;
        } else if ("disabled".equals(filterStr)) {
            filter = PackageAdminController.FILTER_DISABLED;
        }
        String query = p.optString("query", "");
        int limit = Math.max(1, Math.min(1000, p.optInt("limit", 200)));

        List<PackageAdminController.AppEntry> entries = packageAdmin.listApps(filter, query);
        JSONArray arr = new JSONArray();
        int count = Math.min(entries.size(), limit);
        for (int i = 0; i < count; i++) {
            PackageAdminController.AppEntry e = entries.get(i);
            JSONObject item = new JSONObject();
            item.put("packageName", e.packageName);
            item.put("label", e.label);
            item.put("versionName", e.versionName);
            item.put("versionCode", e.versionCode);
            item.put("systemApp", e.systemApp);
            item.put("updatedSystemApp", e.updatedSystemApp);
            item.put("enabled", e.enabled);
            arr.put(item);
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("total", entries.size());
        out.put("returned", arr.length());
        out.put("truncated", entries.size() > limit);
        out.put("apps", arr);
        return out;
    }

    private JSONObject handleInfo(JSONObject p) throws Exception {
        String pkg = p.optString("packageName", p.optString("package", "")).trim();
        if (pkg.isEmpty()) {
            throw new IllegalArgumentException("packageName 不能为空");
        }
        PackageAdminController.AppEntry entry = packageAdmin.getApp(pkg);
        if (entry == null) {
            JSONObject notFound = new JSONObject();
            notFound.put("ok", false);
            notFound.put("installed", false);
            notFound.put("packageName", pkg);
            notFound.put("error", "包未安装：" + pkg);
            return notFound;
        }

        PackageManager pm = context.getPackageManager();
        PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS);
        ApplicationInfo ai = pi.applicationInfo;

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("installed", true);
        out.put("packageName", entry.packageName);
        out.put("label", entry.label);
        out.put("versionName", entry.versionName);
        out.put("versionCode", entry.versionCode);
        out.put("systemApp", entry.systemApp);
        out.put("updatedSystemApp", entry.updatedSystemApp);
        out.put("enabled", entry.enabled);
        out.put("enabledSetting", entry.enabledSetting);
        out.put("firstInstallTime", pi.firstInstallTime);
        out.put("lastUpdateTime", pi.lastUpdateTime);
        if (ai != null) {
            out.put("uid", ai.uid);
            out.put("targetSdkVersion", ai.targetSdkVersion);
            if (Build.VERSION.SDK_INT >= 24) {
                out.put("minSdkVersion", ai.minSdkVersion);
            }
            out.put("sourceDir", ai.sourceDir == null ? "" : ai.sourceDir);
            out.put("dataDir", ai.dataDir == null ? "" : ai.dataDir);
            out.put("processName", ai.processName == null ? "" : ai.processName);
        }

        Intent launch = pm.getLaunchIntentForPackage(pkg);
        if (launch != null && launch.getComponent() != null) {
            out.put("launchActivity", launch.getComponent().flattenToShortString());
        } else {
            out.put("launchActivity", "");
        }

        if (p.optBoolean("includeStorage", true)) {
            PackageAdminController.StorageInfo st = packageAdmin.queryStorage(pkg);
            JSONObject stObj = new JSONObject();
            stObj.put("available", st.available);
            stObj.put("codeBytes", st.codeBytes);
            stObj.put("dataBytes", st.dataBytes);
            stObj.put("cacheBytes", st.cacheBytes);
            stObj.put("totalBytes", st.totalBytes());
            String summary = packageAdmin.formatStorageSummary(st);
            if (summary != null) {
                stObj.put("summary", summary);
            }
            out.put("storage", stObj);
        }

        JSONArray perms = new JSONArray();
        int totalPerms = 0;
        if (pi.requestedPermissions != null) {
            totalPerms = pi.requestedPermissions.length;
            int cap = Math.min(totalPerms, 120);
            for (int i = 0; i < cap; i++) {
                perms.put(pi.requestedPermissions[i]);
            }
        }
        out.put("requestedPermissionsCount", totalPerms);
        out.put("requestedPermissions", perms);
        return out;
    }

    private JSONObject handleStart(JSONObject p) throws Exception {
        String pkg = p.optString("packageName", p.optString("package", "")).trim();
        String componentStr = p.optString("component", "").trim();
        String activity = p.optString("activity", "").trim();
        String action = p.optString("action", "").trim();
        String data = p.optString("data", "").trim();
        String mimeType = p.optString("mimeType", p.optString("type", "")).trim();

        Intent intent;
        if (action.isEmpty() && componentStr.isEmpty() && activity.isEmpty()
                && data.isEmpty() && !pkg.isEmpty()) {
            intent = context.getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent == null) {
                throw new IllegalStateException("未找到包 " + pkg + " 的默认启动 Activity");
            }
        } else {
            intent = new Intent();
            if (!action.isEmpty()) {
                intent.setAction(action);
            }
            if (!componentStr.isEmpty()) {
                ComponentName cn = ComponentName.unflattenFromString(componentStr);
                if (cn == null) {
                    throw new IllegalArgumentException("无效的 component 格式（需 pkg/class）：" + componentStr);
                }
                intent.setComponent(cn);
            } else if (!pkg.isEmpty() && !activity.isEmpty()) {
                String cls = activity.startsWith(".") ? pkg + activity : activity;
                intent.setComponent(new ComponentName(pkg, cls));
            } else if (!pkg.isEmpty()) {
                intent.setPackage(pkg);
            }

            if (!data.isEmpty() && !mimeType.isEmpty()) {
                intent.setDataAndType(Uri.parse(data), mimeType);
            } else if (!data.isEmpty()) {
                intent.setData(Uri.parse(data));
            } else if (!mimeType.isEmpty()) {
                intent.setType(mimeType);
            }
        }

        JSONArray categories = p.optJSONArray("categories");
        if (categories != null) {
            for (int i = 0; i < categories.length(); i++) {
                String cat = categories.optString(i, "").trim();
                if (!cat.isEmpty()) {
                    intent.addCategory(cat);
                }
            }
        }

        JSONObject extras = p.optJSONObject("extras");
        if (extras != null) {
            applyExtras(intent, extras);
        }

        int extraFlags = p.optInt("flags", 0);
        if (extraFlags != 0) {
            intent.addFlags(extraFlags);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        context.startActivity(intent);

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("intentUri", intent.toUri(0));
        out.put("component", intent.getComponent() == null
                ? "" : intent.getComponent().flattenToShortString());
        out.put("packageName", intent.getPackage() == null ? pkg : intent.getPackage());
        return out;
    }

    private JSONObject handleStop(JSONObject p) throws Exception {
        String pkg = p.optString("packageName", p.optString("package", "")).trim();
        if (pkg.isEmpty()) {
            throw new IllegalArgumentException("packageName 不能为空");
        }
        String res = packageAdmin.forceStop(pkg);
        boolean ok = res.startsWith("已强行停止");
        JSONObject out = new JSONObject();
        out.put("ok", ok);
        out.put("packageName", pkg);
        out.put("message", res);
        return out;
    }

    private JSONObject handleInstall(JSONObject p) throws Exception {
        String path = p.optString("path", p.optString("apkPath", "")).trim();
        String url = p.optString("url", "").trim();
        boolean deleteAfter = p.optBoolean("deleteAfter", !url.isEmpty());

        if (path.isEmpty() && url.isEmpty()) {
            throw new IllegalArgumentException("必须提供 path（本地 APK 路径）或 url");
        }

        final StringBuilder logs = new StringBuilder();
        DownloadInstaller.Progress progress = new DownloadInstaller.Progress() {
            @Override
            public void onProgress(String line) {
                if (line != null && logs.length() < 8192) {
                    logs.append(line);
                }
            }
        };

        File apkFile;
        if (!url.isEmpty()) {
            String defaultName = p.optString("fileName", "remote-install.apk");
            apkFile = installer.download(url, defaultName, progress);
        } else {
            apkFile = new File(path);
            if (!apkFile.isFile()) {
                throw new IllegalArgumentException("APK 文件不存在：" + path);
            }
        }

        String summary = installer.installApk(apkFile, progress, deleteAfter);
        String trimmedSummary = summary == null ? "" : summary.trim();
        boolean ok = trimmedSummary.contains("安装成功") || trimmedSummary.contains("已打开安装确认");

        JSONObject out = new JSONObject();
        out.put("ok", ok);
        out.put("path", apkFile.getAbsolutePath());
        out.put("message", trimmedSummary);
        out.put("logs", logs.toString().trim());
        return out;
    }

    private static void applyExtras(Intent intent, JSONObject extras) {
        Iterator<String> keys = extras.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object val = extras.opt(key);
            if (val == null || val == JSONObject.NULL) {
                continue;
            }
            if (val instanceof Boolean) {
                intent.putExtra(key, (Boolean) val);
            } else if (val instanceof Integer) {
                intent.putExtra(key, (Integer) val);
            } else if (val instanceof Long) {
                intent.putExtra(key, (Long) val);
            } else if (val instanceof Double) {
                intent.putExtra(key, (Double) val);
            } else if (val instanceof JSONArray) {
                JSONArray arr = (JSONArray) val;
                String[] strs = new String[arr.length()];
                for (int i = 0; i < arr.length(); i++) {
                    strs[i] = arr.optString(i, "");
                }
                intent.putExtra(key, strs);
            } else {
                intent.putExtra(key, String.valueOf(val));
            }
        }
    }
}
