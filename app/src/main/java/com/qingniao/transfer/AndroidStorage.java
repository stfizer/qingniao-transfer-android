package com.qingniao.transfer;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import androidx.annotation.RequiresApi;
import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;

import com.qingniao.transfer.core.Protocol;
import com.qingniao.transfer.core.StorageProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Set;

/**
 * Android 端接收存储：
 * 1) 默认位置 Download/青鸟快传（API 29+ 走 MediaStore，无需存储权限；API 26-28 走公共下载目录）；
 * 2) 用户通过系统文件夹选择器自选的 SAF 目录。
 * 同名文件不覆盖，按「文件名 (1).后缀」递增重命名。
 */
public final class AndroidStorage {
    public static final String DEFAULT_FOLDER = "青鸟快传";
    public static final String DEFAULT_LABEL = "Download/" + DEFAULT_FOLDER;

    private AndroidStorage() {}

    public static StorageProvider createDefault(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new MediaStoreStorage(ctx.getApplicationContext());
        }
        return new LegacyStorage();
    }

    public static StorageProvider createTree(Context ctx, Uri treeUri) throws IOException {
        return new TreeStorage(ctx.getApplicationContext(), treeUri);
    }

    /** 按文件名后缀推断 MIME 类型，未知时回退 application/octet-stream。 */
    public static String mimeTypeForName(String name) {
        String n = name == null ? "" : name;
        int dot = n.lastIndexOf('.');
        if (dot > 0 && dot < n.length() - 1) {
            String ext = n.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
            try {
                String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (mime != null && !mime.isEmpty()) return mime;
            } catch (Exception ignored) {
            }
        }
        return "application/octet-stream";
    }

    /**
     * 解析已接收文件的“可打开” Uri：媒体库文件直接用 MediaStore Uri，自选目录用 SAF Document Uri，
     * 公共下载目录（Android 8/9）通过 FileProvider 生成 content:// Uri 供其他应用读取。
     * 文件不存在或无法解析时返回 null。
     */
    public static Uri resolveViewUri(Context ctx, StorageProvider sp, String savedName) {
        if (ctx == null || sp == null || savedName == null || savedName.isEmpty()) return null;
        try {
            if (sp instanceof MediaStoreStorage) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
                return ((MediaStoreStorage) sp).findUri(savedName);
            }
            if (sp instanceof LegacyStorage) {
                File f = ((LegacyStorage) sp).dir();
                if (!f.exists()) return null;
                return FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".files", f);
            }
            if (sp instanceof TreeStorage) {
                DocumentFile f = ((TreeStorage) sp).dir.findFile(savedName);
                if (f == null || !f.exists()) return null;
                return f.getUri();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void closeQuietly(OutputStream os) {
        if (os != null) {
            try {
                os.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ===================== MediaStore（Android 10+） =====================

    @RequiresApi(Build.VERSION_CODES.Q)
    private static final class MediaStoreStorage implements StorageProvider {
        private static final String REL_PATH = Environment.DIRECTORY_DOWNLOADS + "/" + DEFAULT_FOLDER + "/";
        private final Context ctx;
        private final Set<String> reserved = new HashSet<>();

        MediaStoreStorage(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public String label() {
            return DEFAULT_LABEL;
        }

        private Set<String> listNames(ContentResolver cr) {
            Set<String> names = new HashSet<>();
            String[] projection = new String[]{MediaStore.MediaColumns.DISPLAY_NAME};
            String selection = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
            try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection,
                    new String[]{REL_PATH + "%"}, null)) {
                while (c != null && c.moveToNext()) {
                    String n = c.getString(0);
                    if (n != null) names.add(n);
                }
            } catch (Exception ignored) {
            }
            return names;
        }

        @Override
        public ReceiveFileWriter prepareFile(String rawName) throws Exception {
            ContentResolver cr = ctx.getContentResolver();
            String base = Protocol.sanitizeFilename(rawName);
            Set<String> existing = listNames(cr);
            String chosen = null;
            synchronized (reserved) {
                for (int i = 0; i < 10000; i++) {
                    String cand = Protocol.candidateName(base, i);
                    if (!existing.contains(cand) && !reserved.contains(cand)) {
                        chosen = cand;
                        reserved.add(cand);
                        break;
                    }
                }
            }
            if (chosen == null) chosen = Protocol.candidateName(base, (int) (System.currentTimeMillis() % 100000));

            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, chosen);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, REL_PATH);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeTypeForName(chosen));
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri;
            try {
                uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            } catch (Exception e) {
                throw new IOException("无法在下载目录创建文件：" + safeMsg(e));
            }
            if (uri == null) throw new IOException("无法在下载目录创建文件");
            OutputStream os;
            try {
                os = cr.openOutputStream(uri, "w");
            } catch (Exception e) {
                try {
                    cr.delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw new IOException("无法写入下载目录：" + safeMsg(e));
            }
            if (os == null) {
                try {
                    cr.delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw new IOException("无法写入下载目录");
            }
            return new MediaWriter(cr, uri, chosen, os);
        }

        /** 按文件名在当前保存目录中查找已保存文件的 MediaStore Uri。 */
        Uri findUri(String savedName) {
            ContentResolver cr = ctx.getContentResolver();
            String[] projection = new String[]{MediaStore.MediaColumns._ID};
            String selection = MediaStore.MediaColumns.DISPLAY_NAME + " = ? AND "
                    + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
            try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection,
                    new String[]{savedName, REL_PATH + "%"}, null)) {
                if (c != null && c.moveToFirst()) {
                    long id = c.getLong(0);
                    return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                }
            } catch (Exception ignored) {
            }
            return null;
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private static final class MediaWriter implements StorageProvider.ReceiveFileWriter {
        private final ContentResolver cr;
        private final Uri uri;
        private final String savedName;
        private final OutputStream os;
        private boolean finished = false;

        MediaWriter(ContentResolver cr, Uri uri, String savedName, OutputStream os) {
            this.cr = cr;
            this.uri = uri;
            this.savedName = savedName;
            this.os = os;
        }

        @Override
        public String savedName() {
            return savedName;
        }

        @Override
        public String viewUri() {
            return uri.toString();
        }

        @Override
        public void write(byte[] data, int offset, int length) throws Exception {
            os.write(data, offset, length);
        }

        @Override
        public void commit() throws Exception {
            if (finished) return;
            finished = true;
            os.flush();
            os.close();
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            try {
                cr.update(uri, values, null, null);
            } catch (Exception e) {
                try {
                    cr.delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw new IOException("保存文件失败：" + safeMsg(e));
            }
        }

        @Override
        public void abort() {
            if (finished) return;
            finished = true;
            closeQuietly(os);
            try {
                cr.delete(uri, null, null);
            } catch (Exception ignored) {
            }
        }
    }

    // ===================== 公共下载目录（Android 8/9） =====================

    private static final class LegacyStorage implements StorageProvider {
        private static final Object LOCK = new Object();

        private File dir() throws IOException {
            File d = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DEFAULT_FOLDER);
            if (!d.exists() && !d.mkdirs() && !d.exists()) throw new IOException("无法创建保存文件夹");
            if (!d.canWrite()) throw new IOException("没有写入下载目录的权限");
            return d;
        }

        @Override
        public String label() {
            return DEFAULT_LABEL;
        }

        @Override
        public ReceiveFileWriter prepareFile(String rawName) throws Exception {
            File d = dir();
            String base = Protocol.sanitizeFilename(rawName);
            File target = null;
            synchronized (LOCK) {
                for (int i = 0; i < 10000; i++) {
                    String cand = Protocol.candidateName(base, i);
                    File f = new File(d, cand);
                    if (!f.exists()) {
                        try {
                            if (f.createNewFile()) {
                                target = f;
                                break;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            if (target == null) throw new IOException("无法创建保存文件");
            FileOutputStream fos;
            try {
                fos = new FileOutputStream(target);
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
                throw new IOException("无法写入保存文件：" + safeMsg(e));
            }
            return new LegacyWriter(target, fos);
        }
    }

    private static final class LegacyWriter implements StorageProvider.ReceiveFileWriter {
        private final File file;
        private final FileOutputStream fos;
        private boolean finished = false;

        LegacyWriter(File file, FileOutputStream fos) {
            this.file = file;
            this.fos = fos;
        }

        @Override
        public String savedName() {
            return file.getName();
        }

        @Override
        public void write(byte[] data, int offset, int length) throws Exception {
            fos.write(data, offset, length);
        }

        @Override
        public void commit() throws Exception {
            if (finished) return;
            finished = true;
            fos.flush();
            fos.close();
        }

        @Override
        public void abort() {
            if (finished) return;
            finished = true;
            closeQuietly(fos);
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    // ===================== 用户自选文件夹（SAF） =====================

    private static final class TreeStorage implements StorageProvider {
        private static final Object LOCK = new Object();
        private final Context ctx;
        private final Uri treeUri;
        private final DocumentFile dir;
        private final String label;

        TreeStorage(Context ctx, Uri treeUri) throws IOException {
            this.ctx = ctx;
            this.treeUri = treeUri;
            DocumentFile d = DocumentFile.fromTreeUri(ctx, treeUri);
            if (d == null || !d.isDirectory() || !d.canWrite()) {
                throw new IOException("所选文件夹不可用或不可写");
            }
            this.dir = d;
            this.label = buildLabel(treeUri, d);
        }

        private static String buildLabel(Uri uri, DocumentFile d) {
            String docId = null;
            try {
                docId = DocumentsContract.getTreeDocumentId(uri);
            } catch (Exception ignored) {
            }
            String name = d.getName();
            if (docId != null && !docId.isEmpty()) {
                if (docId.startsWith("primary:")) {
                    String rest = docId.substring("primary:".length());
                    if (name != null && !name.isEmpty() && !rest.endsWith(name)) {
                        rest = rest.isEmpty() ? name : rest + "/" + name;
                    }
                    return "内部存储/" + rest;
                }
                int colon = docId.indexOf(':');
                String root = colon > 0 ? docId.substring(0, colon) : docId;
                String rest = colon >= 0 ? docId.substring(colon + 1) : "";
                if (name != null && !name.isEmpty() && !rest.endsWith(name)) {
                    rest = rest.isEmpty() ? name : rest + "/" + name;
                }
                return root + "/" + rest;
            }
            return name == null || name.isEmpty() ? "已选文件夹" : name;
        }

        @Override
        public String label() {
            return label;
        }

        @Override
        public ReceiveFileWriter prepareFile(String rawName) throws Exception {
            String base = Protocol.sanitizeFilename(rawName);
            DocumentFile created = null;
            String chosen = base;
            synchronized (LOCK) {
                for (int i = 0; i < 10000; i++) {
                    String cand = Protocol.candidateName(base, i);
                    if (dir.findFile(cand) == null) {
                        chosen = cand;
                        break;
                    }
                }
                try {
                    created = dir.createFile("application/octet-stream", chosen);
                } catch (Exception e) {
                    throw new IOException("无法在所选文件夹创建文件：" + safeMsg(e));
                }
                if (created == null) throw new IOException("无法在所选文件夹创建文件（请重新选择保存位置）");
            }
            String savedName = created.getName() != null ? created.getName() : chosen;
            OutputStream os;
            try {
                os = ctx.getContentResolver().openOutputStream(created.getUri(), "w");
            } catch (Exception e) {
                try {
                    created.delete();
                } catch (Exception ignored) {
                }
                throw new IOException("无法写入所选文件夹：" + safeMsg(e));
            }
            if (os == null) {
                try {
                    created.delete();
                } catch (Exception ignored) {
                }
                throw new IOException("无法写入所选文件夹");
            }
            return new TreeWriter(created, savedName, os);
        }
    }

    private static final class TreeWriter implements StorageProvider.ReceiveFileWriter {
        private final DocumentFile file;
        private final String savedName;
        private final OutputStream os;
        private boolean finished = false;

        TreeWriter(DocumentFile file, String savedName, OutputStream os) {
            this.file = file;
            this.savedName = savedName;
            this.os = os;
        }

        @Override
        public String savedName() {
            return savedName;
        }

        @Override
        public String viewUri() {
            Uri u = file.getUri();
            return u == null ? null : u.toString();
        }

        @Override
        public void write(byte[] data, int offset, int length) throws Exception {
            os.write(data, offset, length);
        }

        @Override
        public void commit() throws Exception {
            if (finished) return;
            finished = true;
            os.flush();
            os.close();
        }

        @Override
        public void abort() {
            if (finished) return;
            finished = true;
            closeQuietly(os);
            try {
                file.delete();
            } catch (Exception ignored) {
            }
        }
    }

    private static String safeMsg(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
