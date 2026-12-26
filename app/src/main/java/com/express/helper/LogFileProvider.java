package com.express.helper;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.UriMatcher;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * v1.40：项目是纯 android.jar 构建，没有 androidx/core，因此自己实现一个最小 FileProvider，
 * 仅用于把日志文件以 content:// URI 安全地分享给微信/网盘等外部应用。
 * 只暴露 getCacheDir()/shared_logs 下的文件，路径做了严格白名单校验，杜绝目录穿越。
 */
public class LogFileProvider extends ContentProvider {

    public static final String AUTHORITY = "com.express.helper.fileprovider";
    private static final UriMatcher MATCHER = new UriMatcher(UriMatcher.NO_MATCH);
    private static final int LOG_FILE = 1;
    /** v1.97：应用内更新下载的 APK（cache/update/ 下）只读暴露给系统安装器。 */
    private static final int UPDATE_FILE = 2;

    static {
        MATCHER.addURI(AUTHORITY, "shared_logs/*", LOG_FILE);
        MATCHER.addURI(AUTHORITY, "update/*", UPDATE_FILE);
    }

    /** 生成某个日志文件的分享 URI（文件名即 取件助手日志_yyyyMMdd.txt）。 */
    public static Uri uriFor(String fileName) {
        return Uri.parse("content://" + AUTHORITY + "/shared_logs/" + fileName);
    }

    /** v1.97：生成下载好的更新 APK 的 URI（文件位于 cache/update/ 下）。 */
    public static Uri uriForUpdate(String fileName) {
        return Uri.parse("content://" + AUTHORITY + "/update/" + fileName);
    }

    /** 分享前把日志内容写入 cache/shared_logs，返回可供外部读取的 URI。 */
    public static Uri stage(File cacheDir, String fileName, String content) {
        try {
            File dir = new File(cacheDir, "shared_logs");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, fileName);
            java.io.OutputStream os = new java.io.FileOutputStream(f);
            os.write(content.getBytes("UTF-8"));
            os.flush();
            os.close();
            return uriFor(fileName);
        } catch (Exception e) {
            return null;
        }
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        int match = MATCHER.match(uri);
        if (match != LOG_FILE && match != UPDATE_FILE) throw new FileNotFoundException("unsupported uri");
        String name = uri.getLastPathSegment();
        // 只允许纯文件名，拒绝 .. 与分隔符，防止穿越到目标目录之外。
        if (name == null || name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new FileNotFoundException("illegal name");
        }
        File dir = (match == UPDATE_FILE)
                ? new File(getContext().getCacheDir(), "update")
                : new File(getContext().getCacheDir(), "shared_logs");
        File f = new File(dir, name);
        if (!f.exists()) throw new FileNotFoundException("not found");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        return MATCHER.match(uri) == UPDATE_FILE
                ? "application/vnd.android.package-archive" : "text/plain";
    }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] args, String sortOrder) { return null; }
}
