package com.ebike.bridge;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * v3.24：屏幕截图落盘（配合 SuperxAccessibilityService 的周期截图）。
 *
 * 目的：12-31 早实骑发现「高德屏幕已高亮新灯，但广播 51 秒没给 60073」，
 * 静态反汇编只能看到 native 回调入口，看不到屏幕上到底高亮了哪一个灯/几秒。
 * 所以骑车时让无障碍服务每 2 秒截一张高德导航界面存成 JPEG，回来和采集日志对照。
 *
 * 目录：getExternalFilesDir(null)/shots/
 *   = /sdcard/Android/data/com.ebike.bridge/files/shots/（App 专属目录，免存储权限，adb pull 可直接读）
 * 文件名：shot_yyyyMMdd-HHmmss-SSS.jpg（手机本地时间，和日志 HH:mm:ss.SSS 对得上）
 * 尺寸：长边压到 <=1280，JPEG 质量 80（只看得清灯色/读秒/高亮即可，省空间）
 * 上限：6000 张或 300MB，超出自动删最旧的（约够 3 小时连续骑行）
 * 导出：App 内 ④ → 导出 → 「屏幕截图 zip」→ 下载/EbikeBridge/EbikeBridge-shots-时间.zip
 */
public final class ScreenShotLog {
    private static final String TAG = "EbikeBridge";
    /** 存图最长边（像素）。 */
    public static final int MAX_SIDE = 1280;
    public static final int MAX_KEEP_FILES = 6000;
    public static final long MAX_KEEP_BYTES = 300L * 1024 * 1024;
    private static final Comparator<File> BY_NAME = new Comparator<File>() {
        @Override public int compare(File a, File b) { return a.getName().compareTo(b.getName()); }
    };

    private ScreenShotLog() {}

    public static File dir(Context c) {
        File base = c.getExternalFilesDir(null);
        if (base == null) base = c.getFilesDir();
        File d = new File(base, "shots");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static int count(Context c) {
        File[] fs = dir(c).listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            if (f.isFile() && f.getName().endsWith(".jpg")) n++;
        }
        return n;
    }

    public static long bytes(Context c) {
        File[] fs = dir(c).listFiles();
        if (fs == null) return 0;
        long s = 0;
        for (File f : fs) {
            if (f.isFile()) s += f.length();
        }
        return s;
    }

    private static String stamp(long whenMs, String fmt) {
        return new SimpleDateFormat(fmt, Locale.US).format(new Date(whenMs));
    }

    /** 超出张数/体积上限时删最旧的截图。 */
    public static synchronized void rotate(Context c) {
        try {
            File[] fs = dir(c).listFiles();
            if (fs == null) return;
            Arrays.sort(fs, BY_NAME);
            long total = 0;
            int n = 0;
            for (File f : fs) {
                if (f.isFile()) { total += f.length(); n++; }
            }
            for (File f : fs) {
                if (n <= MAX_KEEP_FILES && total <= MAX_KEEP_BYTES) break;
                if (!f.isFile()) continue;
                total -= f.length();
                n--;
                f.delete();
            }
        } catch (Exception e) {
            Log.w(TAG, "shots rotate fail: " + e);
        }
    }

    /** v3.24：删除 N 毫秒之前的截图（按文件修改时间）。@return 删除张数 */
    public static synchronized int deleteOlderThan(Context c, long ageMs) {
        File[] fs = dir(c).listFiles();
        if (fs == null) return 0;
        long cutoff = System.currentTimeMillis() - ageMs;
        int n = 0;
        for (File f : fs) {
            if (f.isFile() && f.lastModified() < cutoff && f.delete()) n++;
        }
        return n;
    }

    /** v3.24：清空全部截图。@return 删除张数 */
    public static synchronized int clearAll(Context c) {
        File[] fs = dir(c).listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            if (f.isFile() && f.delete()) n++;
        }
        return n;
    }

    /**
     * 保存一张已转成软件 Bitmap 的截图（JPEG q=80；超过 MAX_SIDE 会再缩一次兜底）。
     * @return 落盘文件名（如 shot_20261231-081608-349.jpg），失败返回 null
     */
    public static String save(Context c, Bitmap bmp, long whenMs) {
        if (bmp == null) return null;
        Bitmap out = bmp;
        try {
            int w = bmp.getWidth(), h = bmp.getHeight();
            float sc = Math.min(1f, MAX_SIDE / (float) Math.max(w, h));
            int nw = Math.max(1, Math.round(w * sc));
            int nh = Math.max(1, Math.round(h * sc));
            if (nw != w || nh != h) out = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            File f = new File(dir(c), "shot_" + stamp(whenMs, "yyyyMMdd-HHmmss-SSS") + ".jpg");
            FileOutputStream os = new FileOutputStream(f);
            out.compress(Bitmap.CompressFormat.JPEG, 80, os);
            os.close();
            rotate(c);
            return f.getName();
        } catch (Exception e) {
            Log.w(TAG, "shot save fail: " + e);
            return null;
        } finally {
            if (out != bmp) {
                try { out.recycle(); } catch (Throwable ignore) {}
            }
        }
    }

    /**
     * 把所有截图打成一个 zip 导出（不含日志正文）。
     * 优先 下载/EbikeBridge/EbikeBridge-shots-时间.zip（API 29+ MediaStore，免权限）；
     * 失败退回 App 专属目录 export/。
     * @return 保存位置显示路径
     */
    public static String exportZip(Context c) throws Exception {
        File dir = dir(c);
        File[] fs = dir.listFiles();
        if (fs == null || fs.length == 0) throw new Exception("还没有截图（需开启无障碍并让高德在前台）");
        Arrays.sort(fs, BY_NAME);
        long now = System.currentTimeMillis();
        String name = "EbikeBridge-shots-" + stamp(now, "yyyyMMdd-HHmmss") + ".zip";

        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/EbikeBridge");
                Uri uri = c.getContentResolver()
                        .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream os = c.getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        try {
                            writeZip(fs, os);
                        } finally {
                            try { os.close(); } catch (Exception ignore) {}
                        }
                        return "下载/EbikeBridge/" + name;
                    }
                    try { c.getContentResolver().delete(uri, null, null); } catch (Exception ignore) {}
                }
            } catch (Exception e) {
                Log.w(TAG, "shots export via MediaStore fail, fallback: " + e);
            }
        }
        File outDir = new File(c.getExternalFilesDir(null) != null ? c.getExternalFilesDir(null) : c.getFilesDir(), "export");
        if (!outDir.exists() && !outDir.mkdirs() && !outDir.isDirectory()) {
            outDir = new File(c.getFilesDir(), "export");
            if (!outDir.exists()) outDir.mkdirs();
        }
        File out = new File(outDir, name);
        FileOutputStream os = new FileOutputStream(out);
        try {
            writeZip(fs, os);
        } finally {
            try { os.close(); } catch (Exception ignore) {}
        }
        return out.getAbsolutePath();
    }

    private static void writeZip(File[] fs, OutputStream os) throws Exception {
        ZipOutputStream zos = new ZipOutputStream(os);
        byte[] buf = new byte[16384];
        for (File f : fs) {
            if (!f.isFile() || !f.getName().endsWith(".jpg")) continue;
            zos.putNextEntry(new ZipEntry(f.getName()));
            FileInputStream is = new FileInputStream(f);
            int n;
            while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
            is.close();
            zos.closeEntry();
        }
        zos.finish();
        zos.flush();
    }
}
