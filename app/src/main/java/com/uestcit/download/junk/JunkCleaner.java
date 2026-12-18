package com.uestcit.download.junk;

import android.util.Log;

import com.uestcit.download.junk.JunkCatalog.CategoryDef;
import com.uestcit.download.junk.JunkCatalog.EntryDef;
import com.uestcit.download.junk.JunkScanner.CategoryStat;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 按白名单删除 {@link JunkScanner} 解析到的文件/目录。
 * <p>
 * 单文件失败只记 log，不中断同类其它项；删前再次做 canonical 落点校验。
 */
public final class JunkCleaner {

    private static final String TAG = "JunkCleaner";

    private final JunkScanner scanner;

    public JunkCleaner(JunkScanner scanner) {
        this.scanner = scanner;
    }

    /**
     * 清理选中类别。
     *
     * @param selected 与 scan 结果对应、且 {@code selected} 为 true 的项
     * @return 每类实际删除统计
     */
    public List<CleanResult> clean(List<CategoryStat> stats, boolean[] selected) {
        List<CleanResult> out = new ArrayList<>();
        if (stats == null || selected == null) {
            return out;
        }
        int n = Math.min(stats.size(), selected.length);
        for (int i = 0; i < n; i++) {
            if (!selected[i]) {
                continue;
            }
            CategoryStat stat = stats.get(i);
            out.add(cleanCategory(stat.category));
        }
        return out;
    }

    /** 清理单类全部白名单条目。 */
    public CleanResult cleanCategory(CategoryDef cat) {
        long freed = 0L;
        int removed = 0;
        int failed = 0;
        for (EntryDef entry : cat.entries) {
            List<File> hits = scanner.resolveHits(entry);
            for (File hit : hits) {
                long[] before = new long[2];
                JunkScanner.accumulate(hit, before);
                if (!deleteRecursive(hit)) {
                    failed++;
                    Log.w(TAG, "delete failed: " + hit.getAbsolutePath());
                    continue;
                }
                freed += before[0];
                removed += (int) before[1];
            }
        }
        return new CleanResult(cat, freed, removed, failed);
    }

    /**
     * 递归删除文件或目录；目录先清子项再删自身。
     *
     * @return 全部成功为 true；有失败仍尽量继续删其余子项
     */
    static boolean deleteRecursive(File node) {
        if (node == null || !node.exists()) {
            return true;
        }
        boolean ok = true;
        if (node.isDirectory()) {
            File[] children = node.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!deleteRecursive(child)) {
                        ok = false;
                    }
                }
            }
        }
        if (!node.delete() && node.exists()) {
            ok = false;
        }
        return ok;
    }

    /** 单类清理结果。 */
    public static final class CleanResult {
        public final CategoryDef category;
        public final long freedBytes;
        public final int removedFiles;
        public final int failedOps;

        public CleanResult(CategoryDef category, long freedBytes,
                           int removedFiles, int failedOps) {
            this.category = category;
            this.freedBytes = freedBytes;
            this.removedFiles = removedFiles;
            this.failedOps = failedOps;
        }
    }
}
