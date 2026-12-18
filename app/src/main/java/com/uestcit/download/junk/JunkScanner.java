package com.uestcit.download.junk;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.text.format.Formatter;
import android.util.Log;

import com.uestcit.download.junk.JunkCatalog.CategoryDef;
import com.uestcit.download.junk.JunkCatalog.EntryDef;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 按 {@link JunkCatalog} 白名单解析路径并统计体积/文件数。
 * <p>
 * 包路径经 {@link Context#createPackageContext}；公共路径用 ExternalStorage。
 * 未安装包跳过，不抛错。
 */
public final class JunkScanner {

    private static final String TAG = "JunkScanner";

    private final Context app;

    public JunkScanner(Context context) {
        this.app = context.getApplicationContext();
    }

    /** 扫描全部类别（IO 线程调用）。 */
    public List<CategoryStat> scanAll() {
        List<CategoryDef> cats = JunkCatalog.categories();
        List<CategoryStat> out = new ArrayList<>(cats.size());
        for (CategoryDef cat : cats) {
            out.add(scanCategory(cat));
        }
        return out;
    }

    /** 扫描单类：汇总命中文件字节与个数。 */
    public CategoryStat scanCategory(CategoryDef cat) {
        long bytes = 0L;
        int files = 0;
        for (EntryDef entry : cat.entries) {
            List<File> hits = resolveHits(entry);
            for (File f : hits) {
                long[] acc = new long[2];
                accumulate(f, acc);
                bytes += acc[0];
                files += (int) acc[1];
            }
        }
        return new CategoryStat(cat, bytes, files);
    }

    /**
     * 解析条目命中的文件/目录列表（供 Cleaner 复用）。
     * 目录命中时返回目录本身，由调用方递归处理。
     */
    public List<File> resolveHits(EntryDef entry) {
        List<File> hits = new ArrayList<>();
        try {
            switch (entry.rootKind) {
                case JunkCatalog.ROOT_EXTERNAL_FILES:
                case JunkCatalog.ROOT_CACHE:
                    resolvePackageEntry(entry, hits);
                    break;
                case JunkCatalog.ROOT_PUBLIC_DOWNLOAD:
                    resolvePublicDownload(entry, hits);
                    break;
                case JunkCatalog.ROOT_PUBLIC_ABS:
                    resolvePublicAbs(entry, hits);
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "resolve skip: " + safeMsg(t));
        }
        return hits;
    }

    private void resolvePackageEntry(EntryDef entry, List<File> hits) {
        Context pkgCtx = packageContextOrNull(entry.packageName);
        if (pkgCtx == null) {
            return;
        }
        File root;
        if (entry.rootKind == JunkCatalog.ROOT_EXTERNAL_FILES) {
            root = pkgCtx.getExternalFilesDir(null);
        } else {
            root = pkgCtx.getCacheDir();
        }
        if (root == null) {
            return;
        }
        if (entry.matchKind == JunkCatalog.MATCH_NAME_FILTER) {
            // cache 根下按名过滤（diag 残片）
            File[] children = root.listFiles();
            if (children == null) {
                return;
            }
            for (File child : children) {
                if (child != null && entry.acceptChildName(child.getName())) {
                    hits.add(child);
                }
            }
            return;
        }
        if (entry.relativePath == null || entry.relativePath.isEmpty()) {
            return;
        }
        File target = new File(root, entry.relativePath);
        if (!isUnderCanonical(root, target)) {
            Log.w(TAG, "path escape blocked: " + target);
            return;
        }
        if (entry.matchKind == JunkCatalog.MATCH_FILE) {
            if (target.isFile()) {
                hits.add(target);
            }
            return;
        }
        // MATCH_DIR_ALL：目录存在则整棵计入
        if (target.exists()) {
            hits.add(target);
        }
    }

    private void resolvePublicDownload(EntryDef entry, List<File> hits) {
        File dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child != null && child.isFile() && entry.acceptChildName(child.getName())) {
                hits.add(child);
            }
        }
    }

    private void resolvePublicAbs(EntryDef entry, List<File> hits) {
        File ext = Environment.getExternalStorageDirectory();
        if (ext == null || entry.relativePath == null) {
            return;
        }
        File target = new File(ext, entry.relativePath);
        if (!isUnderCanonical(ext, target)) {
            Log.w(TAG, "abs path escape blocked: " + target);
            return;
        }
        if (target.exists()) {
            hits.add(target);
        }
    }

    private Context packageContextOrNull(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return null;
        }
        try {
            return app.createPackageContext(packageName, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "createPackageContext " + packageName + ": " + safeMsg(t));
            return null;
        }
    }

    /** 累加文件/目录：acc[0]=bytes，acc[1]=fileCount。 */
    static void accumulate(File node, long[] acc) {
        if (node == null || !node.exists()) {
            return;
        }
        if (node.isFile()) {
            long len = node.length();
            if (len > 0L) {
                acc[0] += len;
            }
            acc[1] += 1L;
            return;
        }
        File[] children = node.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            accumulate(child, acc);
        }
    }

    /**
     * 确认 {@code child} 规范化后仍落在 {@code root} 下，防 {@code ..} 穿越。
     */
    static boolean isUnderCanonical(File root, File child) {
        if (root == null || child == null) {
            return false;
        }
        try {
            String rootPath = root.getCanonicalPath();
            String childPath = child.getCanonicalPath();
            if (!rootPath.endsWith(File.separator)) {
                rootPath = rootPath + File.separator;
            }
            return childPath.equals(root.getCanonicalPath())
                    || childPath.startsWith(rootPath);
        } catch (IOException e) {
            return false;
        }
    }

    /** 人类可读体积（供 Activity 汇总/列表）。 */
    public static String formatBytes(Context context, long bytes) {
        return Formatter.formatFileSize(context, Math.max(0L, bytes));
    }

    private static String safeMsg(Throwable t) {
        String m = t.getMessage();
        return m != null ? m : t.getClass().getSimpleName();
    }

    /** 单类扫描结果。 */
    public static final class CategoryStat {
        public final CategoryDef category;
        public final long bytes;
        public final int fileCount;

        public CategoryStat(CategoryDef category, long bytes, int fileCount) {
            this.category = category;
            this.bytes = bytes;
            this.fileCount = fileCount;
        }
    }
}
