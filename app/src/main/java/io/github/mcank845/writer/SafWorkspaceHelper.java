package io.github.mcank845.writer;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * SAF 持久化目录树授权（方案 A）+ 公共 Download 目录兜底导出。
 * 直接使用 Android Framework DocumentsContract，不引入额外兼容库。
 */
public final class SafWorkspaceHelper {

    private static final String PREF_NAME = "writer_saf";
    private static final String KEY_TREE_URI = "tree_uri";
    private static final String KEY_TREE_LABEL = "tree_label";
    public static final String BACKUP_SUBDIR = "_备份";

    private SafWorkspaceHelper() {}

    private static final class DocEntry {
        final String id;
        final String name;
        final String mime;
        final long size;
        final long modified;

        DocEntry(String id, String name, String mime, long size, long modified) {
            this.id = id;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.modified = modified;
        }
    }

    public static boolean isRestrictedTreeRoot(Uri treeUri) {
        if (treeUri == null) return false;
        String auth = treeUri.getAuthority();
        if ("com.android.providers.downloads.documents".equals(auth)) {
            return true;
        }
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (docId == null) return false;
            String low = docId.trim().toLowerCase();
            if ("primary:".equals(low) || "primary:download".equals(low) || "primary:downloads".equals(low)
                    || "downloads".equals(low) || "msf:downloads".equals(low)) {
                return true;
            }
            if (low.endsWith(":download") || low.endsWith(":downloads") || low.endsWith(":")) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public static JSONObject saveTreePermissionResult(Context ctx, Uri treeUri) {
        JSONObject out = new JSONObject();
        try {
            if (treeUri == null) {
                out.put("connected", isConnected(ctx));
                out.put("label", getTreeLabel(ctx));
                return out;
            }
            ContentResolver cr = ctx.getContentResolver();
            if (isRestrictedTreeRoot(treeUri)) {
                try {
                    cr.releasePersistableUriPermission(
                            treeUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    );
                } catch (Exception ignored) {
                }
                out.put("connected", isConnected(ctx));
                out.put("label", getTreeLabel(ctx));
                out.put("restrictedRoot", true);
                out.put("msg", "系统限制不能直接授权「下载(Download)」或存储根目录，请在其中新建或选择一个子文件夹（如 Download/码字台）");
                return out;
            }

            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            try {
                cr.takePersistableUriPermission(treeUri, flags);
            } catch (SecurityException ignored) {
            }
            String label = formatTreeLabel(treeUri);
            SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            sp.edit()
                    .putString(KEY_TREE_URI, treeUri.toString())
                    .putString(KEY_TREE_LABEL, label)
                    .apply();
            out.put("connected", isConnected(ctx));
            out.put("label", label);
        } catch (Exception e) {
            try {
                out.put("connected", false);
                out.put("msg", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static String formatTreeLabel(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (docId != null) {
                int idx = docId.indexOf(':');
                if (idx >= 0) {
                    String vol = docId.substring(0, idx);
                    String rel = docId.substring(idx + 1);
                    if ("primary".equalsIgnoreCase(vol)) {
                        return rel.isEmpty() ? "内部存储" : rel;
                    }
                    return rel.isEmpty() ? vol : (vol + "/" + rel);
                }
                return docId;
            }
        } catch (Exception ignored) {
        }
        String seg = treeUri.getLastPathSegment();
        return seg == null ? "" : seg;
    }

    public static String getTreeLabel(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        return sp.getString(KEY_TREE_LABEL, "");
    }

    public static Uri getStoredTreeUri(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_TREE_URI, "");
        if (raw == null || raw.isEmpty()) return null;
        return Uri.parse(raw);
    }

    public static boolean isConnected(Context ctx) {
        Uri treeUri = getStoredTreeUri(ctx);
        if (treeUri == null) return false;
        ContentResolver cr = ctx.getContentResolver();
        boolean hasPersisted = false;
        List<UriPermission> perms = cr.getPersistedUriPermissions();
        for (UriPermission p : perms) {
            if (treeUri.equals(p.getUri()) && p.isReadPermission() && p.isWritePermission()) {
                hasPersisted = true;
                break;
            }
        }
        if (!hasPersisted) return false;

        // 真实探测根目录可读性：防止用户删除文件夹或系统静默收回访问权后 UI 仍显示“已连接”
        Cursor cursor = null;
        try {
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri rootDoc = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId);
            cursor = cr.query(
                    rootDoc,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID},
                    null,
                    null,
                    null
            );
            return cursor != null && cursor.moveToFirst();
        } catch (Exception e) {
            return false;
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static List<DocEntry> listChildren(ContentResolver cr, Uri treeUri, String parentDocId) {
        List<DocEntry> out = new ArrayList<>();
        Uri childUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] cols = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        Cursor c = null;
        try {
            c = cr.query(childUri, cols, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    String name = c.getString(1);
                    String mime = c.getString(2);
                    long size = c.isNull(3) ? 0L : c.getLong(3);
                    long mod = c.isNull(4) ? 0L : c.getLong(4);
                    out.add(new DocEntry(id, name, mime, size, mod));
                }
            }
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    private static DocEntry findChildByName(ContentResolver cr, Uri treeUri, String parentDocId, String name) {
        for (DocEntry e : listChildren(cr, treeUri, parentDocId)) {
            if (name.equals(e.name)) return e;
        }
        return null;
    }

    private static String ensureSubdir(ContentResolver cr, Uri treeUri, String rootDocId, String dirName) throws Exception {
        // v1.4.0 P0-2：支持 "《书名》/images" 这种多级子目录（插图随正文一起导出）
        String raw = dirName == null ? "" : dirName;
        String[] parts = raw.split("/");
        String parentId = rootDocId;
        boolean createdAny = false;
        for (String part : parts) {
            if (part == null) continue;
            String safeDir = AtomicFileOps.safeFileSegment(part, "");
            if (safeDir.isEmpty()) continue;
            DocEntry existing = findChildByName(cr, treeUri, parentId, safeDir);
            if (existing != null && DocumentsContract.Document.MIME_TYPE_DIR.equals(existing.mime)) {
                parentId = existing.id;
                continue;
            }
            Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId);
            Uri created = DocumentsContract.createDocument(cr, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, safeDir);
            if (created == null) {
                throw new IllegalStateException("无法创建工作区子目录: " + safeDir);
            }
            parentId = DocumentsContract.getDocumentId(created);
            createdAny = true;
        }
        if (!createdAny && parts.length == 0) {
            throw new IllegalStateException("无法创建工作区子目录: " + dirName);
        }
        return parentId;
    }

    private static void writeDocumentBytes(ContentResolver cr, Uri docUri, byte[] bytes) throws Exception {
        try (ParcelFileDescriptor pfd = cr.openFileDescriptor(docUri, "wt")) {
            if (pfd != null) {
                try (FileOutputStream fos = new FileOutputStream(pfd.getFileDescriptor())) {
                    fos.write(bytes);
                    fos.flush();
                    fos.getFD().sync();
                }
                return;
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
        }
        try (ParcelFileDescriptor pfd = cr.openFileDescriptor(docUri, "w")) {
            if (pfd != null) {
                try (FileOutputStream fos = new FileOutputStream(pfd.getFileDescriptor())) {
                    try { fos.getChannel().truncate(0); } catch (java.io.IOException ignored) {}
                    fos.write(bytes);
                    fos.flush();
                    fos.getFD().sync();
                }
                return;
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
        }
        try (OutputStream os = cr.openOutputStream(docUri, "wt")) {
            if (os != null) {
                os.write(bytes);
                os.flush();
                return;
            }
        } catch (UnsupportedOperationException | SecurityException | IllegalArgumentException ignored) {
        }
        try (OutputStream os = cr.openOutputStream(docUri, "w")) {
            if (os == null) throw new IllegalStateException("无法打开输出流写入工作区文件");
            os.write(bytes);
            os.flush();
        }
    }

    public static JSONObject writeWorkspaceBytesFile(
            Context ctx,
            String subDirName,
            String fileName,
            String mimeType,
            byte[] contentBytes
    ) {
        JSONObject res = new JSONObject();
        String cleanMime = mimeType == null ? "application/octet-stream" : mimeType;
        int semi = cleanMime.indexOf(';');
        if (semi > 0) cleanMime = cleanMime.substring(0, semi).trim();

        try {
            if (!isConnected(ctx)) {
                res.put("ok", false);
                res.put("notConnected", true);
                res.put("msg", "工作区未连接或授权已失效");
                return res;
            }
            Uri treeUri = getStoredTreeUri(ctx);
            ContentResolver cr = ctx.getContentResolver();
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            String targetDirId = ensureSubdir(cr, treeUri, rootId, subDirName);
            String safeFile = AtomicFileOps.safeFileSegment(fileName, "未命名.txt");

            DocEntry existing = findChildByName(cr, treeUri, targetDirId, safeFile);
            Uri docUri;
            if (existing != null && !DocumentsContract.Document.MIME_TYPE_DIR.equals(existing.mime)) {
                docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.id);
            } else {
                Uri dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDirId);
                docUri = DocumentsContract.createDocument(cr, dirUri, cleanMime, safeFile);
            }
            if (docUri == null) {
                throw new IllegalStateException("无法在工作区创建文件: " + safeFile);
            }

            writeDocumentBytes(cr, docUri, contentBytes);

            res.put("ok", true);
            res.put("file", safeFile);
            return res;
        } catch (Exception e) {
            try {
                res.put("ok", false);
                if (!isConnected(ctx)) res.put("notConnected", true);
                res.put("msg", e.getMessage() == null ? "工作区写入失败" : e.getMessage());
            } catch (Exception ignored) {
            }
            return res;
        }
    }

    public static JSONObject writeWorkspaceTextFile(
            Context ctx,
            String subDirName,
            String fileName,
            String mimeType,
            String text,
            boolean addUtf8Bom
    ) {
        byte[] contentBytes = (addUtf8Bom ? "\uFEFF" + text : text).getBytes(StandardCharsets.UTF_8);
        return writeWorkspaceBytesFile(ctx, subDirName, fileName, mimeType, contentBytes);
    }

    public static boolean backupFileExists(Context ctx, String fileName) {
        if (!isConnected(ctx)) return false;
        try {
            Uri treeUri = getStoredTreeUri(ctx);
            ContentResolver cr = ctx.getContentResolver();
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            DocEntry bakDir = findChildByName(cr, treeUri, rootId, BACKUP_SUBDIR);
            if (bakDir == null) return false;
            return findChildByName(cr, treeUri, bakDir.id, fileName) != null;
        } catch (Exception e) {
            return false;
        }
    }

    public static JSONObject listAutoBackups(Context ctx) {
        JSONObject res = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            if (!isConnected(ctx)) {
                res.put("ok", false);
                res.put("notConnected", true);
                res.put("files", arr);
                return res;
            }
            Uri treeUri = getStoredTreeUri(ctx);
            ContentResolver cr = ctx.getContentResolver();
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            DocEntry bakDir = findChildByName(cr, treeUri, rootId, BACKUP_SUBDIR);
            if (bakDir != null) {
                List<DocEntry> items = listChildren(cr, treeUri, bakDir.id);
                List<DocEntry> matched = new ArrayList<>();
                for (DocEntry e : items) {
                    if (e.name != null && e.name.startsWith("写作台-") && e.name.endsWith(".json")) {
                        matched.add(e);
                    }
                }
                Collections.sort(matched, (a, b) -> b.name.compareTo(a.name));
                for (DocEntry e : matched) {
                    JSONObject o = new JSONObject();
                    o.put("name", e.name);
                    o.put("size", e.size);
                    o.put("modified", e.modified);
                    arr.put(o);
                }
            }
            res.put("ok", true);
            res.put("files", arr);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("files", arr);
            } catch (Exception ignored) {
            }
        }
        return res;
    }

    public static JSONObject readAutoBackup(Context ctx, String fileName) {
        JSONObject res = new JSONObject();
        try {
            if (!isConnected(ctx)) {
                res.put("ok", false);
                res.put("notConnected", true);
                return res;
            }
            Uri treeUri = getStoredTreeUri(ctx);
            ContentResolver cr = ctx.getContentResolver();
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            DocEntry bakDir = findChildByName(cr, treeUri, rootId, BACKUP_SUBDIR);
            if (bakDir == null) {
                res.put("ok", false);
                res.put("msg", "未找到 _备份 目录");
                return res;
            }
            DocEntry target = findChildByName(cr, treeUri, bakDir.id, fileName);
            if (target == null) {
                res.put("ok", false);
                res.put("msg", "未找到备份文件");
                return res;
            }
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, target.id);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream is = cr.openInputStream(docUri)) {
                if (is == null) throw new IllegalStateException("无法读取备份文件");
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) >= 0) {
                    bos.write(buf, 0, n);
                }
            }
            String text = AtomicFileOps.stripUtf8Bom(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            res.put("ok", true);
            res.put("text", text);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return res;
    }

    public static void pruneOldAutoBackups(Context ctx, int keepMax) {
        if (!isConnected(ctx)) return;
        try {
            Uri treeUri = getStoredTreeUri(ctx);
            ContentResolver cr = ctx.getContentResolver();
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            DocEntry bakDir = findChildByName(cr, treeUri, rootId, BACKUP_SUBDIR);
            if (bakDir == null) return;
            List<DocEntry> matched = new ArrayList<>();
            for (DocEntry e : listChildren(cr, treeUri, bakDir.id)) {
                if (e.name != null && e.name.startsWith("写作台-") && e.name.endsWith(".json")) {
                    matched.add(e);
                }
            }
            Collections.sort(matched, (a, b) -> b.name.compareTo(a.name));
            for (int i = keepMax; i < matched.size(); i++) {
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, matched.get(i).id);
                try {
                    DocumentsContract.deleteDocument(cr, docUri);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** Download 公共目录兜底导出（适用于 txt / docx / 备份 json）。 */
    public static JSONObject exportToDownloads(Context ctx, String fileName, String mimeType, byte[] bytes) {
        return exportToDownloadsInFolder(ctx, "", fileName, mimeType, bytes);
    }

    /**
     * v1.4.0 P0-2：导出到 Download 下的子目录（如 Download/《书名》/images/），
     * 供插图随正文一起导出用，全程走字节数组，不经过 WebView 的 base64 桥。
     */
    public static JSONObject exportToDownloadsInFolder(Context ctx, String subDir, String fileName, String mimeType, byte[] bytes) {
        JSONObject res = new JSONObject();
        String safeFile = AtomicFileOps.safeFileSegment(fileName, "export.bin");
        String cleanMime = mimeType == null ? "application/octet-stream" : mimeType;
        int semi = cleanMime.indexOf(';');
        if (semi > 0) cleanMime = cleanMime.substring(0, semi).trim();

        // 子目录逐段清洗，拼成 Download/段1/段2
        StringBuilder relBuilder = new StringBuilder(Environment.DIRECTORY_DOWNLOADS);
        if (subDir != null && !subDir.trim().isEmpty()) {
            for (String part : subDir.split("/")) {
                String safePart = AtomicFileOps.safeFileSegment(part, "");
                if (!safePart.isEmpty()) relBuilder.append('/').append(safePart);
            }
        }
        String relPath = relBuilder.toString();

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver cr = ctx.getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, safeFile);
                cv.put(MediaStore.Downloads.MIME_TYPE, cleanMime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, relPath);
                cv.put(MediaStore.Downloads.IS_PENDING, 1);

                Uri itemUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (itemUri == null) throw new IllegalStateException("无法在 Download 创建文件");
                try {
                    try (OutputStream os = cr.openOutputStream(itemUri)) {
                        if (os == null) throw new IllegalStateException("无法打开 Download 输出流");
                        os.write(bytes);
                        os.flush();
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Downloads.IS_PENDING, 0);
                    cr.update(itemUri, done, null, null);
                } catch (Exception ex) {
                    try {
                        cr.delete(itemUri, null, null);
                    } catch (Exception ignored) {
                    }
                    throw ex;
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), relPath.replace(Environment.DIRECTORY_DOWNLOADS + "/", ""));
                AtomicFileOps.ensureDir(dir);
                File target = new File(dir, safeFile);
                AtomicFileOps.writeSyncedBytes(target, bytes);
            }
            res.put("ok", true);
            res.put("file", safeFile);
            res.put("dir", relPath);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("msg", e.getMessage() == null ? "导出失败" : e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return res;
    }
}
