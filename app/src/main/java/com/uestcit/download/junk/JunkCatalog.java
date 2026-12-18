package com.uestcit.download.junk;

import com.uestcit.download.DownloadInstaller;
import com.uestcit.download.R;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 客户向垃圾清理白名单目录：仅声明可扫/可删的文件残留类别与条目。
 * <p>
 * 硬拒绝（禁止写入本目录）：{@code /sdcard/amapauto9}、autotask 任务库/logs、
 * videowallpaper 正片、launcher3_config、intent-probe、整树 files/SP/DB、批量 clearCache。
 */
public final class JunkCatalog {

    /** 条目落点：应用 externalFiles 子路径。 */
    public static final int ROOT_EXTERNAL_FILES = 1;
    /** 条目落点：应用 cacheDir 子路径或 cache 根下按名匹配。 */
    public static final int ROOT_CACHE = 2;
    /** 条目落点：公共 Download 根目录按文件名匹配。 */
    public static final int ROOT_PUBLIC_DOWNLOAD = 3;
    /** 条目落点：公共绝对目录（如 Music/mediacenter/images）。 */
    public static final int ROOT_PUBLIC_ABS = 4;

    /** 匹配：相对路径目录整棵删除。 */
    public static final int MATCH_DIR_ALL = 1;
    /** 匹配：相对路径单文件。 */
    public static final int MATCH_FILE = 2;
    /** 匹配：父目录下列表，按前缀/后缀/精确名过滤。 */
    public static final int MATCH_NAME_FILTER = 3;

    private JunkCatalog() {
    }

    /** 四类客户向清理分组（顺序即 UI 列表顺序）。 */
    public static List<CategoryDef> categories() {
        List<CategoryDef> out = new ArrayList<>(4);
        out.add(new CategoryDef(
                "apk_residue",
                R.string.junk_cat_apk_title,
                R.string.junk_cat_apk_hint,
                apkResidueEntries()));
        out.add(new CategoryDef(
                "public_download",
                R.string.junk_cat_public_title,
                R.string.junk_cat_public_hint,
                publicDownloadEntries()));
        out.add(new CategoryDef(
                "ota_diag",
                R.string.junk_cat_ota_title,
                R.string.junk_cat_ota_hint,
                otaDiagEntries()));
        out.add(new CategoryDef(
                "media_cache",
                R.string.junk_cat_media_title,
                R.string.junk_cat_media_hint,
                mediaCacheEntries()));
        return Collections.unmodifiableList(out);
    }

    private static List<EntryDef> apkResidueEntries() {
        List<EntryDef> list = new ArrayList<>();
        list.add(EntryDef.pkgDir("com.uestcit.download", ROOT_EXTERNAL_FILES,
                "downloads", MATCH_DIR_ALL));
        list.add(EntryDef.pkgDir("ecarx.upgrade", ROOT_EXTERNAL_FILES,
                "downloads", MATCH_DIR_ALL));
        return list;
    }

    private static List<EntryDef> publicDownloadEntries() {
        List<EntryDef> list = new ArrayList<>();
        // 下载器公共副本：uestcit-download-*
        list.add(EntryDef.publicDownloadPrefix(DownloadInstaller.PUBLIC_APK_PREFIX));
        // autotask 导出 / 探针：仅 Download 根、autotask_*.json
        list.add(EntryDef.publicDownloadPrefixSuffix("autotask_", ".json"));
        list.add(EntryDef.publicDownloadExact("dvr-probe-result.txt"));
        return list;
    }

    private static List<EntryDef> otaDiagEntries() {
        List<EntryDef> list = new ArrayList<>();
        list.add(EntryDef.pkgDir("ecarx.upgrade", ROOT_CACHE,
                "amapauto9-patch", MATCH_DIR_ALL));
        // cache 根下诊断残片：对齐 DiagLogCollector.isDiagJunk
        list.add(EntryDef.pkgCacheNameFilter("ecarx.upgrade",
                new NameFilter() {
                    @Override
                    public boolean accept(String name) {
                        return isUpgradeDiagJunk(name);
                    }
                }));
        return list;
    }

    private static List<EntryDef> mediaCacheEntries() {
        List<EntryDef> list = new ArrayList<>();
        list.add(EntryDef.pkgDir("ecarx.camera.dvr", ROOT_EXTERNAL_FILES,
                "video", MATCH_DIR_ALL));
        list.add(EntryDef.pkgDir("ecarx.camera.dvr", ROOT_EXTERNAL_FILES,
                "dvrDownload", MATCH_DIR_ALL));
        list.add(EntryDef.pkgDir("ecarx.xsf.mediacenter", ROOT_CACHE,
                "session_artwork", MATCH_DIR_ALL));
        list.add(EntryDef.pkgDir("ecarx.xsf.mediacenter", ROOT_CACHE,
                "GlideImageCache", MATCH_DIR_ALL));
        list.add(EntryDef.publicAbsDir("Music/mediacenter/images", MATCH_DIR_ALL));
        list.add(EntryDef.pkgFile("com.uestcit.jimu.dvrprobe", ROOT_EXTERNAL_FILES,
                "dvr-probe-result.txt"));
        return list;
    }

    /**
     * 与 ecarx.upgrade {@code DiagLogCollector.isDiagJunk} 同规则，
     * 避免漏清进程被杀残留。
     */
    static boolean isUpgradeDiagJunk(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (name.startsWith("diag-work-") || name.startsWith("diag-bundle-")) {
            return true;
        }
        if ("logcat.full.tmp".equals(name) || name.endsWith(".hdr")) {
            return true;
        }
        return name.startsWith("diag-")
                && (name.endsWith(".tmp") || name.endsWith(".zip"));
    }

    /** 一类清理分组。 */
    public static final class CategoryDef {
        public final String id;
        public final int titleRes;
        public final int hintRes;
        public final List<EntryDef> entries;

        CategoryDef(String id, int titleRes, int hintRes, List<EntryDef> entries) {
            this.id = id;
            this.titleRes = titleRes;
            this.hintRes = hintRes;
            this.entries = Collections.unmodifiableList(entries);
        }
    }

    /** 单条路径规则。 */
    public static final class EntryDef {
        public final String packageName;
        public final int rootKind;
        public final String relativePath;
        public final int matchKind;
        public final String namePrefix;
        public final String nameSuffix;
        public final String exactName;
        public final NameFilter nameFilter;

        private EntryDef(String packageName, int rootKind, String relativePath,
                         int matchKind, String namePrefix, String nameSuffix,
                         String exactName, NameFilter nameFilter) {
            this.packageName = packageName;
            this.rootKind = rootKind;
            this.relativePath = relativePath;
            this.matchKind = matchKind;
            this.namePrefix = namePrefix;
            this.nameSuffix = nameSuffix;
            this.exactName = exactName;
            this.nameFilter = nameFilter;
        }

        static EntryDef pkgDir(String pkg, int rootKind, String rel, int matchKind) {
            return new EntryDef(pkg, rootKind, rel, matchKind,
                    null, null, null, null);
        }

        static EntryDef pkgFile(String pkg, int rootKind, String fileName) {
            return new EntryDef(pkg, rootKind, fileName, MATCH_FILE,
                    null, null, null, null);
        }

        static EntryDef pkgCacheNameFilter(String pkg, NameFilter filter) {
            return new EntryDef(pkg, ROOT_CACHE, null, MATCH_NAME_FILTER,
                    null, null, null, filter);
        }

        static EntryDef publicDownloadPrefix(String prefix) {
            return new EntryDef(null, ROOT_PUBLIC_DOWNLOAD, null, MATCH_NAME_FILTER,
                    prefix, null, null, null);
        }

        static EntryDef publicDownloadPrefixSuffix(String prefix, String suffix) {
            return new EntryDef(null, ROOT_PUBLIC_DOWNLOAD, null, MATCH_NAME_FILTER,
                    prefix, suffix, null, null);
        }

        static EntryDef publicDownloadExact(String name) {
            return new EntryDef(null, ROOT_PUBLIC_DOWNLOAD, null, MATCH_NAME_FILTER,
                    null, null, name, null);
        }

        static EntryDef publicAbsDir(String relUnderExtStorage, int matchKind) {
            return new EntryDef(null, ROOT_PUBLIC_ABS, relUnderExtStorage, matchKind,
                    null, null, null, null);
        }

        /** 公共 Download / cache 根下列名是否命中本条目。 */
        public boolean acceptChildName(String name) {
            if (name == null) {
                return false;
            }
            if (nameFilter != null) {
                return nameFilter.accept(name);
            }
            if (exactName != null) {
                return exactName.equals(name);
            }
            if (namePrefix != null && !name.startsWith(namePrefix)) {
                return false;
            }
            if (nameSuffix != null && !name.endsWith(nameSuffix)) {
                return false;
            }
            return namePrefix != null || nameSuffix != null;
        }
    }

    /** cache/Download 根下按文件名过滤。 */
    public interface NameFilter {
        boolean accept(String name);
    }
}
