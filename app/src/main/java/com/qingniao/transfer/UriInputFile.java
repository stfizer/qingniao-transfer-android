package com.qingniao.transfer;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import com.qingniao.transfer.core.InputFile;

import java.io.IOException;
import java.io.InputStream;

/** 以 content Uri 作为发送文件来源。 */
public class UriInputFile implements InputFile {
    private final Context ctx;
    private final Uri uri;
    private final String name;
    private final long size;

    public UriInputFile(Context ctx, Uri uri, String name, long size) {
        this.ctx = ctx.getApplicationContext();
        this.uri = uri;
        this.name = name;
        this.size = size;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public long getSize() {
        return size;
    }

    @Override
    public InputStream open() throws Exception {
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("无法打开文件");
        return in;
    }

    /** 从 ContentResolver 查询显示名和大小。 */
    public static String[] queryMeta(Context ctx, Uri uri) {
        String name = null;
        long size = -1;
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx);
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx);
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.isEmpty()) {
            String last = uri.getLastPathSegment();
            if (last == null || last.isEmpty()) last = "未命名文件";
            int slash = last.lastIndexOf('/');
            if (slash >= 0) last = last.substring(slash + 1);
            name = last;
        }
        if (size < 0) size = 0;
        return new String[]{name, String.valueOf(size)};
    }
}
