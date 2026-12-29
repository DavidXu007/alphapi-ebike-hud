package com.ebike.bridge;

import android.content.ContentValues;
import android.content.Context;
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
import java.util.Date;
import java.util.Locale;

/**
 * 手机端「胶囊采集日志」落盘。
 *
 * 解决的问题：骑行时人带着手机，不可能背电脑跑 adb logcat。
 * 因此把每条高德通知的 extras 全量内容（含灵动岛 capsule / infos / shortInfos）
 * 直接写到手机本地文件；骑行结束后在 App 里点「查看 / 分享采集日志」，
 * 或回家插电脑用 adb pull 导出即可，全程不需要带电脑出门。
 *
 * 路径：getExternalFilesDir(null)/capsule.log
 *   = /sdcard/Android/data/com.ebike.bridge/files/capsule.log
 * 这是 App 专属外部目录，不需要任何存储权限，adb shell / adb pull 可直接读。
 *
 * 去重：内容完全相同的块 60 秒内只写一次，避免高德常驻通知刷爆文件。
 * 上限：超过 400KB 自动清空重新采集，一次骑行远远用不到。
 */
public final class CapsuleLog {
    private static final String TAG = "EbikeBridge";
    private static final String NAME = "capsule.log";
    private static final long MAX_BYTES = 400 * 1024;
    private static final long DEDUP_MS = 60000;

    private static String lastBlock = "";
    private static long lastAt = 0;

    private CapsuleLog() {}

    private static File file(Context c) {
        File dir = c.getExternalFilesDir(null);
        if (dir == null) dir = c.getFilesDir();
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, NAME);
    }

    public static String path(Context c) {
        return file(c).getAbsolutePath();
    }

    public static long size(Context c) {
        File f = file(c);
        return f.exists() ? f.length() : 0;
    }

    private static String ts() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    /** 写一个「事件块」：带时间戳，内容完全相同且 60 秒内则跳过。 */
    public static synchronized void block(Context c, String text) {
        if (text == null) return;
        String norm = text.trim();
        long now = System.currentTimeMillis();
        if (norm.equals(lastBlock) && now - lastAt < DEDUP_MS) return;
        lastBlock = norm;
        lastAt = now;
        write(c, "=== " + ts() + " ===\n" + norm + "\n\n");
    }

    /** 写一行简短状态事件（服务启动、监听连接等），不走块去重。 */
    public static synchronized void note(Context c, String text) {
        write(c, "--- " + ts() + " " + text + "\n");
    }

    private static void write(Context c, String s) {
        try {
            File f = file(c);
            if (f.exists() && f.length() > MAX_BYTES) {
                f.delete();
                FileOutputStream os0 = new FileOutputStream(f, true);
                os0.write(("--- 日志超过 400KB，已自动清空重新采集 ---\n")
                        .getBytes("UTF-8"));
                os0.close();
            }
            FileOutputStream os = new FileOutputStream(f, true);
            os.write(s.getBytes("UTF-8"));
            os.close();
        } catch (Exception e) {
            Log.w(TAG, "capsule log write fail: " + e);
        }
    }

    /** 读取日志尾部，供界面查看 / 分享。 */
    public static synchronized String read(Context c, int maxChars) {
        File f = file(c);
        if (!f.exists() || f.length() == 0) {
            return "（还没有采集到任何通知）\n\n"
                    + "采集文件：" + f.getAbsolutePath() + "\n\n"
                    + "请保持 EbikeBridge 运行、高德进入导航，骑行到有倒计时的路口。\n"
                    + "高德每刷新一次灵动岛通知，或 App 每 30 秒主动扫一次现有通知，\n"
                    + "都会自动落盘一条。骑完回来再看这里即可。";
        }
        try {
            FileInputStream is = new FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int n = is.read(buf);
            is.close();
            if (n <= 0) return "(空文件)";
            String s = new String(buf, 0, n, "UTF-8");
            if (s.length() > maxChars) {
                s = "…（前面已省略，只显示最后 " + maxChars + " 字）…\n\n"
                        + s.substring(s.length() - maxChars);
            }
            return GUIDE + s;
        } catch (Exception e) {
            return "读取失败：" + e;
        }
    }

    /** 读取原始日志全文（不截断、不带 GUIDE），供导出使用。 */
    private static String readRaw(Context c) {
        File f = file(c);
        if (!f.exists() || f.length() == 0) return "";
        try {
            FileInputStream is = new FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int n = is.read(buf);
            is.close();
            return n <= 0 ? "" : new String(buf, 0, n, "UTF-8");
        } catch (Exception e) {
            Log.w(TAG, "capsule log readRaw fail: " + e);
            return "";
        }
    }

    /**
     * v3.20：把整份采集日志（速查 + 全文，不截断）导出成本地文件。
     *
     * md=true  → .md（Markdown：标题/导出时间/诊断速查/日志正文）
     * md=false → .txt（纯文本）
     *
     * 保存位置：
     *   Android 10+（API 29+）→ 公共「下载」目录：下载/EbikeBridge/EbikeBridge-log-时间.txt|md
     *     （走 MediaStore，不需要任何存储权限，文件管理里直接能看到/分享/传电脑）
     *   更老系统或 MediaStore 失败 → App 专属外部目录 export/（无需权限，adb pull 可读）
     *
     * @return 实际保存位置的显示路径（下载/EbikeBridge/xxx 或 绝对路径）
     * @throws Exception 落盘失败（调用方 Toast 提示）
     */
    public static String export(Context c, boolean md) throws Exception {
        File f = file(c);
        String raw = readRaw(c);
        boolean empty = raw.isEmpty();
        if (empty) raw = "（还没有采集到日志）\n";
        Date now = new Date();
        String when = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now);
        String name = "EbikeBridge-log-" + stamp + (md ? ".md" : ".txt");
        String size = f.exists() ? String.valueOf(f.length()) : "0";

        String body;
        if (md) {
            body = "# EbikeBridge 采集日志\n\n"
                    + "- 导出时间：" + when + "\n"
                    + "- 原始大小：" + size + " 字节" + (empty ? "（空）" : "") + "\n"
                    + "- App 版本：v3.21\n\n"
                    + "## 诊断速查\n\n```\n" + GUIDE + "```\n\n"
                    + "## 日志正文\n\n```\n" + raw + "\n```\n";
        } else {
            body = "EbikeBridge 采集日志\n"
                    + "导出时间：" + when + "\n"
                    + "原始大小：" + size + " 字节" + (empty ? "（空）" : "") + "\n"
                    + "App 版本：v3.21\n\n"
                    + "================ 诊断速查 ================\n"
                    + GUIDE
                    + "\n================ 日志正文 ================\n"
                    + raw + "\n";
        }
        byte[] data = body.getBytes("UTF-8");

        // 优先：公共「下载」目录（Android 10+，MediaStore，免权限）
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, md ? "text/markdown" : "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/EbikeBridge");
                Uri uri = c.getContentResolver()
                        .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream os = c.getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        os.write(data);
                        os.close();
                        return "下载/EbikeBridge/" + name;
                    }
                    try { c.getContentResolver().delete(uri, null, null); } catch (Exception ignore) {}
                }
            } catch (Exception e) {
                Log.w(TAG, "export via MediaStore fail, fallback: " + e);
            }
        }

        // 兜底：App 专属外部目录（任何版本都免权限；文件管理里在 Android/data/... 下）
        File dir = new File(c.getExternalFilesDir(null), "export");
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
            dir = new File(c.getFilesDir(), "export");
            if (!dir.exists()) dir.mkdirs();
        }
        File out = new File(dir, name);
        FileOutputStream os = new FileOutputStream(out);
        os.write(data);
        os.close();
        return out.getAbsolutePath();
    }

    /** 打开日志时置顶的「怎么读」提示，避免骑完面对一堆字段不知道该看哪行。 */
    private static final String GUIDE =
            "【诊断速查 v3.21】\n"
            + "★ 12-29 新增：R01 到目的地剩余距离/预计用时 + R02 连接页第三步自检。\n"
            + "· 帧尾新增 rdist=米 rtime=秒 eta=ETA原文(GB2312 hex,备用不显示) amap=距最近高德广播秒数(-1=从未)\n"
            + "· 板端 v4.5 连接页三步：①WiFi ②App 心跳 ③高德广播(amap<=30s)；旧App无 amap 字段则第③步自动放行\n"
            + "· BCAST STAT ... STATE ... rd=... rt=... amap=N → 导航态 amap 应为 0~5；长期 >30/-1 第③步会等\n"
            + "· 导航页下一路名下方小字「12.3km 25分」= R01；rd/rt 只在导航态(TYPE 0/1)取，巡航记 -1 不显示\n"
            + "· 日志页「导出」→ 存 .txt 或 .md 到 手机「下载/EbikeBridge/」，长日志不用手动复制\n"
            + "★ 12-14 服务反复重启已处理：每次拉起记「来源+PID」，服务重建时先从快照\n"
            + "  恢复上次状态并补发一帧，不再因进程被杀就长时间横杠。\n"
            + "· 服务启动 pid=N / 服务被拉起 来源=... → 来源=界面打开App(含自动化)=\n"
            + "  蓝牙快捷指令在重启；=系统重拉=vivo杀了进程；=开机自启=正常。\n"
            + "· 状态已从快照恢复并补发一帧 → 重启后已自动恢复数据，不用等 GPS/广播。\n"
            + "★ 12-07 读秒回跳已修：改包版同路口重复/滞后广播不再把已递减的秒数拉回\n"
            + "  （17→16→17 抖动）；同色只读减、换相/换灯才重置基准。\n"
            + "★ 12-07 不绑定板子 IP 已修：每帧除单播外，同时向本机所有网段广播地址发送\n"
            + "  (+N bc)，板子绑定 0.0.0.0:7777 必收；换手机/换热点/板子换 IP/HELLO 丢失都不失联。\n"
            + "· UDP -> IP:7777 (+N bc)  → (+N bc) 为广播目标数，>0 即广播兜底生效\n"
            + "★ 12-04 长倒计时被误清已修：灯剩 >15s 的 CLEAR 判为改包版瞬时空列表误报，\n"
            + "  忽略并让灯走完；快归零(<=15s)或无灯时照常清。真实骑行 148s 灯曾被 15s 误清。\n"
            + "· 60073 CLEAR IGNORED countdown=N → 误报被挡住，灯继续走\n"
            + "★ 18:26 室内 2 秒跳已修：心跳 1000ms，无 GPS 时也逐秒发帧；\n"
            + "  户外/导航态有 GPS 或高德高频广播时观感不变。\n"
            + "★ 12-03 骑行实证：改包版漫游态【真发】60073 lightsData，读秒已通！\n"
            + "  lightsData 两组是【同一路口的左转/直行】（非当前灯/下一灯）。\n"
            + "  v3.14 起两组都显示：countdown=直行(大字), next=左转(右侧小字,红绿文字色)；\n"
            + "  两者独立递减、独立归零；单灯帧无左转时 next=-1。\n"
            + "★ v3.12 为「改包版车机」(amap-cruise-wrapper) 补齐支持：\n"
            + "  改包版发 KEY_TYPE=60073 + lightsData 多方向数组，只取直行那组；\n"
            + "  收到 clearLights / EXTRA_CLEAR_LIGHTS / lightsCount=0 → 立即清灯(60073 CLEAR)。\n"
            + "★ 12-02 17:45 真实骑行已定死：官方车机版漫游态(TYPE=2)【完全不发 60073】，\n"
            + "  10001 的 66 个字段里也没有任何秒数 → 官方版漫游读秒是数据源能力边界，\n"
            + "  不是 App 故障，重装/改解析都无效。要读秒只有：起导航态 / 装改包版车机。\n"
            + "· BCAST STAT ... VERDICT ...          → 出现这句=已自动判定漫游态无灯源\n"
            + "· TX [...] light=1&countdown=12       → 实际发给板子的帧，灯值以此为准\n"
            + "· BCAST STAT ... | STATE light=1 cd=12→ 状态中心实际灯值；与 raw 不符=曾被清掉\n"
            + "· 60073 ALL ... valid=false           → 空心跳帧(status=-1 dir=0 red=0)，v3.11 起忽略、不清灯\n"
            + "· 60073 ALL ... dir=4 redLight..=12   → 官方版单灯帧（直行），已按 dir 只认直行\n"
            + "· 60073 ALL ... dirs=[1,2,] straightDir=2 → 改包版巡航编码：2=直行(1左/3右)\n"
            + "· 60073 ALL ... dirs 含 4 straightDir=4 → 改包版导航编码：4=直行(1左/2右/3掉头)\n"
            + "· 60073 CLEAR ...                      → 改包版离开支持路段，灯已立即清空（不是故障）\n"
            + "· BCAST STAT TYPE=2 且 60073=never    → 漫游态且无灯源；TYPE=0 才是导航态\n"
            + "· 60073 ALL ... lightsData=[...]      → 多方向灯（改包版），直行筛选自动生效\n"
            + "· 10001 ALL ...                       → 只有红绿灯【个数】，没有秒数（已核实全部字段）\n"
            + "· POLL 结果：高德通知 N 条            → 通知/灵动岛路线（本机已证实拿不到数据）\n\n";
}
