package com.uestcit.download.remote.ops;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

/**
 * 车机远程文件操作引擎：
 * 支持 file.list / file.stat / file.read_chunk / file.read_text /
 * file.write_chunk / file.write_text / file.delete。
 */
public final class FileTransferEngine {

    private static final int DEFAULT_CHUNK_BYTES = 256 * 1024;
    private static final int MAX_CHUNK_BYTES = 2 * 1024 * 1024;
    private static final int DEFAULT_TEXT_MAX_BYTES = 512 * 1024;

    private static final Set<String> PROTECTED_DELETE_PATHS = new HashSet<>(Arrays.asList(
            "/", "/system", "/vendor", "/data", "/proc", "/sys", "/dev",
            "/sdcard", "/storage", "/storage/emulated", "/storage/emulated/0"
    ));

    public JSONObject dispatch(String method, JSONObject params, boolean allowWrite) throws Exception {
        JSONObject p = params == null ? new JSONObject() : params;
        switch (method) {
            case "file.list":
                return handleList(p);
            case "file.stat":
                return handleStat(p);
            case "file.read_chunk":
                return handleReadChunk(p);
            case "file.read_text":
                return handleReadText(p);
            case "file.write_chunk":
                requireWrite(allowWrite, method);
                return handleWriteChunk(p);
            case "file.write_text":
                requireWrite(allowWrite, method);
                return handleWriteText(p);
            case "file.delete":
                requireWrite(allowWrite, method);
                return handleDelete(p);
            default:
                throw new IllegalArgumentException("未知的 file 方法：" + method);
        }
    }

    private static void requireWrite(boolean allowWrite, String method) {
        if (!allowWrite) {
            throw new SecurityException("已关闭写入/修改权限（allowWrite=false），禁止执行 " + method);
        }
    }

    private static String requirePath(JSONObject p) {
        String path = p.optString("path", "").trim();
        if (path.isEmpty()) {
            throw new IllegalArgumentException("path 不能为空");
        }
        return path;
    }

    private JSONObject handleList(JSONObject p) throws Exception {
        String path = requirePath(p);
        int limit = Math.max(1, Math.min(2000, p.optInt("limit", 300)));
        boolean showHidden = p.optBoolean("showHidden", true);
        boolean recursive = p.optBoolean("recursive", false);

        File dir = new File(path);
        if (!dir.exists()) {
            throw new IOException("目录不存在：" + path);
        }
        if (!dir.isDirectory()) {
            throw new IOException("不是目录：" + path);
        }

        JSONArray arr = new JSONArray();
        int[] totalCounter = new int[]{0};
        collectDirEntries(dir, arr, totalCounter, limit, showHidden, recursive, 0);

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("path", dir.getAbsolutePath());
        out.put("total", totalCounter[0]);
        out.put("returned", arr.length());
        out.put("truncated", totalCounter[0] > limit);
        out.put("entries", arr);
        return out;
    }

    private static void collectDirEntries(File dir, JSONArray arr, int[] totalCounter,
                                          int limit, boolean showHidden, boolean recursive,
                                          int depth) throws Exception {
        File[] children = dir.listFiles();
        if (children == null) {
            if (depth == 0) {
                throw new IOException("无权限读取目录：" + dir.getAbsolutePath());
            }
            return;
        }
        Arrays.sort(children, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });

        for (File child : children) {
            String name = child.getName();
            if (!showHidden && name.startsWith(".")) {
                continue;
            }
            totalCounter[0]++;
            if (arr.length() < limit) {
                JSONObject item = new JSONObject();
                item.put("name", name);
                item.put("path", child.getAbsolutePath());
                item.put("isDir", child.isDirectory());
                item.put("isFile", child.isFile());
                item.put("size", child.isFile() ? child.length() : 0L);
                item.put("lastModified", child.lastModified());
                item.put("canRead", child.canRead());
                item.put("canWrite", child.canWrite());
                arr.put(item);
            }
            if (recursive && depth < 6 && child.isDirectory() && arr.length() < limit) {
                boolean isSymlink = false;
                try {
                    isSymlink = Files.isSymbolicLink(child.toPath());
                } catch (Throwable ignored) {
                    // ignore
                }
                if (!isSymlink) {
                    collectDirEntries(child, arr, totalCounter, limit, showHidden, true, depth + 1);
                }
            }
        }
    }

    private JSONObject handleStat(JSONObject p) throws Exception {
        String path = requirePath(p);
        File file = new File(path);
        boolean exists = file.exists();
        boolean isSymlink = false;
        try {
            isSymlink = Files.isSymbolicLink(file.toPath());
        } catch (Throwable ignored) {
            // ignore
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("path", file.getAbsolutePath());
        out.put("exists", exists || isSymlink);
        out.put("isSymlink", isSymlink);
        if (exists) {
            try {
                out.put("canonicalPath", file.getCanonicalPath());
            } catch (IOException ignored) {
                out.put("canonicalPath", file.getAbsolutePath());
            }
            out.put("isDir", file.isDirectory());
            out.put("isFile", file.isFile());
            out.put("size", file.isFile() ? file.length() : 0L);
            out.put("lastModified", file.lastModified());
            out.put("canRead", file.canRead());
            out.put("canWrite", file.canWrite());
            out.put("canExecute", file.canExecute());
        }
        return out;
    }

    private JSONObject handleReadChunk(JSONObject p) throws Exception {
        String path = requirePath(p);
        long offset = Math.max(0L, p.optLong("offset", 0L));
        int requested = p.optInt("length",
                p.optInt("chunkSize", p.optInt("chunk_size", DEFAULT_CHUNK_BYTES)));
        int length = Math.max(1, Math.min(MAX_CHUNK_BYTES, requested));
        String encoding = p.optString("encoding", "base64").trim().toLowerCase();

        File file = new File(path);
        if (!file.exists() || !file.isFile()) {
            throw new IOException("文件不存在或不是普通文件：" + path);
        }

        long totalSize;
        byte[] actual;
        int bytesRead;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            totalSize = raf.length();
            if (offset >= totalSize) {
                actual = new byte[0];
                bytesRead = 0;
            } else {
                raf.seek(offset);
                int toRead = (int) Math.min(length, totalSize - offset);
                byte[] buf = new byte[toRead];
                int pos = 0;
                while (pos < toRead) {
                    int n = raf.read(buf, pos, toRead - pos);
                    if (n < 0) {
                        break;
                    }
                    pos += n;
                }
                bytesRead = pos;
                actual = (pos == toRead) ? buf : Arrays.copyOf(buf, pos);
            }
        }

        long nextOffset = offset + bytesRead;
        boolean eof = nextOffset >= totalSize || bytesRead == 0;

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("path", file.getAbsolutePath());
        out.put("offset", offset);
        out.put("nextOffset", nextOffset);
        out.put("bytesRead", bytesRead);
        out.put("totalSize", totalSize);
        out.put("eof", eof);
        out.put("dataBase64", Base64.getEncoder().encodeToString(actual));
        if ("utf8".equals(encoding) || "utf-8".equals(encoding) || "text".equals(encoding)) {
            out.put("text", new String(actual, StandardCharsets.UTF_8));
        }
        return out;
    }

    private JSONObject handleReadText(JSONObject p) throws Exception {
        String path = requirePath(p);
        long offset = Math.max(0L, p.optLong("offset", 0L));
        int maxBytes = Math.max(1, Math.min(MAX_CHUNK_BYTES,
                p.optInt("maxBytes", p.optInt("max_bytes", DEFAULT_TEXT_MAX_BYTES))));

        JSONObject req = new JSONObject();
        req.put("path", path);
        req.put("offset", offset);
        req.put("length", maxBytes);
        req.put("encoding", "utf8");
        JSONObject res = handleReadChunk(req);
        res.put("content", res.optString("text", ""));
        res.put("truncated", !res.optBoolean("eof", true));
        return res;
    }

    private JSONObject handleWriteChunk(JSONObject p) throws Exception {
        String path = requirePath(p);
        long offset = Math.max(0L, p.optLong("offset", 0L));
        boolean append = p.optBoolean("append", false);
        boolean truncate = p.optBoolean("truncate", false);
        boolean mkdirs = p.optBoolean("mkdirs", true);
        String b64 = p.optString("dataBase64", p.optString("data_base64", p.optString("data", "")));

        byte[] bytes = b64.isEmpty() ? new byte[0] : Base64.getDecoder().decode(b64);
        if (bytes.length > MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("单次分片写入超过上限 " + MAX_CHUNK_BYTES + " 字节");
        }

        File file = new File(path);
        File parent = file.getParentFile();
        if (mkdirs && parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建父目录：" + parent.getAbsolutePath());
        }

        long writtenOffset;
        long newSize;
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            if (truncate && offset == 0L) {
                raf.setLength(0L);
            }
            if (append) {
                writtenOffset = raf.length();
                raf.seek(writtenOffset);
            } else {
                writtenOffset = offset;
                raf.seek(writtenOffset);
            }
            if (bytes.length > 0) {
                raf.write(bytes);
            }
            newSize = raf.length();
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("path", file.getAbsolutePath());
        out.put("offset", writtenOffset);
        out.put("bytesWritten", bytes.length);
        out.put("newSize", newSize);
        return out;
    }

    private JSONObject handleWriteText(JSONObject p) throws Exception {
        String path = requirePath(p);
        String content = p.optString("content", p.optString("text", ""));
        boolean append = p.optBoolean("append", false);
        boolean mkdirs = p.optBoolean("mkdirs", true);

        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        File file = new File(path);
        File parent = file.getParentFile();
        if (mkdirs && parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建父目录：" + parent.getAbsolutePath());
        }
        try (FileOutputStream fos = new FileOutputStream(file, append)) {
            fos.write(bytes);
            fos.flush();
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("path", file.getAbsolutePath());
        out.put("bytesWritten", bytes.length);
        out.put("newSize", file.length());
        return out;
    }

    private JSONObject handleDelete(JSONObject p) throws Exception {
        String path = requirePath(p);
        boolean recursive = p.optBoolean("recursive", false);

        File file = new File(path);
        String canonical;
        try {
            canonical = file.getCanonicalPath();
        } catch (IOException e) {
            canonical = file.getAbsolutePath();
        }
        if (PROTECTED_DELETE_PATHS.contains(canonical) || PROTECTED_DELETE_PATHS.contains(path)) {
            throw new SecurityException("禁止删除受保护的系统根路径：" + canonical);
        }
        if (!file.exists()) {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("deleted", false);
            out.put("existed", false);
            out.put("path", canonical);
            return out;
        }
        int deletedCount = deleteInternal(file, recursive);
        JSONObject out = new JSONObject();
        out.put("ok", !file.exists());
        out.put("deleted", !file.exists());
        out.put("existed", true);
        out.put("deletedCount", deletedCount);
        out.put("path", canonical);
        return out;
    }

    private static int deleteInternal(File target, boolean recursive) throws IOException {
        boolean isSymlink = false;
        try {
            isSymlink = Files.isSymbolicLink(target.toPath());
        } catch (Throwable ignored) {
            // ignore
        }
        int count = 0;
        if (!isSymlink && target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null && children.length > 0) {
                if (!recursive) {
                    throw new IOException("目录非空（如需递归删除请传 recursive=true）："
                            + target.getAbsolutePath());
                }
                for (File child : children) {
                    count += deleteInternal(child, true);
                }
            }
        }
        if (target.delete()) {
            count++;
        } else {
            throw new IOException("删除失败：" + target.getAbsolutePath());
        }
        return count;
    }
}
