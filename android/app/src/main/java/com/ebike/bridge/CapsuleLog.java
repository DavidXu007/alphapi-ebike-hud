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
    /** v3.22：单文件上限提到 1MB；超过时不再整份清空，而是保留最后 KEEP_BYTES 字节（相位事件不再丢）。 */
    private static final long MAX_BYTES = 1024 * 1024;
    private static final long KEEP_BYTES = 400 * 1024;
    private static final long DEDUP_MS = 60000;
    /** v3.22：界面查看 / 分享时保留的尾部字数（原 30000；日志更细后 30000 只够十几分钟骑行）。 */
    public static final int SHARE_CHARS = 60000;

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
                // v3.22：保留最后 KEEP_BYTES 字节，前面截掉；不再整份清空
                try {
                    java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "rw");
                    long len = raf.length();
                    byte[] tail = new byte[(int) KEEP_BYTES];
                    raf.seek(len - KEEP_BYTES);
                    raf.readFully(tail);
                    int start = 0;
                    while (start < tail.length && (tail[start] & 0xFF) != '\n') start++; // 从下一行开始
                    if (start < tail.length) start++;
                    raf.seek(0);
                    raf.setLength(0);
                    raf.write(("--- 日志超过 1MB，已截去前 " + ((len - KEEP_BYTES) / 1024)
                            + "KB，保留最近 400KB ---\n").getBytes("UTF-8"));
                    raf.write(tail, start, tail.length - start);
                    raf.close();
                } catch (Exception e) {
                    // 兜底：退回旧的整份清空
                    f.delete();
                    FileOutputStream os0 = new FileOutputStream(f, true);
                    os0.write(("--- 日志超过上限且截尾失败，已清空重新采集 ---\n")
                            .getBytes("UTF-8"));
                    os0.close();
                }
            }
            FileOutputStream os = new FileOutputStream(f, true);
            os.write(s.getBytes("UTF-8"));
            os.close();
        } catch (Exception e) {
            Log.w(TAG, "capsule log write fail: " + e);
        }
    }

    /** v3.24：手动清空采集日志（删文件，下次写入自动重建）。@return 清空前的字节数 */
    public static synchronized long clear(Context c) {
        File f = file(c);
        long len = f.exists() ? f.length() : 0;
        if (f.exists()) f.delete();
        lastBlock = null;
        return len;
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
                    + "- App 版本：v3.24\n\n"
                    + "## 诊断速查\n\n```\n" + GUIDE + "```\n\n"
                    + "## 日志正文\n\n```\n" + raw + "\n```\n";
        } else {
            body = "EbikeBridge 采集日志\n"
                    + "导出时间：" + when + "\n"
                    + "原始大小：" + size + " 字节" + (empty ? "（空）" : "") + "\n"
                    + "App 版本：v3.24\n\n"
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
            "【诊断速查 v3.24】\n"
            + "★ 12-31 v3.24（依据 12-31 早 08:15~08:17 实骑：绿灯剩 7 秒时来一帧孤立「红 30」被立即采纳，之后 51 秒无 60073，红灯没走完就 --，直到 08:17:00 来绿 63 才恢复；只动 App，板端 v4.9 不动）：\n"
            + "· 异色早换相候补：主灯颜色变了但旧相位还剩 >3 秒（且不是黄灯推演中）先不跳，仍按旧相位墙钟递减，记「换相候补」：\n"
            + "  'CD PHASE-PEND light 2→1 7→30 (早换相先不跳，等下一帧一致; 300ms)'=发起候补(快照尾部 phPend=1)；\n"
            + "  'CD PHASE(确认) light 2→1 7→30 观察626ms/2帧'=下一帧同色且秒数按候补推算差<=2、距首帧>=300ms → 才真换相；\n"
            + "  'CD PHASE-REJECT cand=1/30 因clear-ignored作废' / 'CD PHASE-REJECT light=.. cand=../.. frame=.. 观察Nms' / 'CD PHASE-REJECT cand=../.. 旧相位到期未确认' / '因清灯作废'=候补作废；\n"
            + "  期间空列表 CLEAR（含被守卫挡下的）一律作废候补；旧值<=3 秒到点换相、黄灯推演后的红灯帧仍立即采纳（日志照旧 'CD COLOR'）；\n"
            + "  左转小字不做候补（照 v3.23 约定：高德给左转就照实立即显示）；LSTAT 新增 phaseStart/phaseOk/phaseRej；\n"
            + "· 屏幕截图采集（Android 11+，无障碍服务里）：高德在前台且亮屏时每 2 秒截一张导航界面，存\n"
            + "  /sdcard/Android/data/com.ebike.bridge/files/shots/shot_yyyyMMdd-HHmmss-SSS.jpg（长边<=1280，JPEG，上限 6000 张/300MB 自动删旧）；\n"
            + "  日志里对应 'A11Y SHOT ok shot_....jpg 576x1280 #N'；失败节流记 'A11Y SHOT FAIL ...'；非高德前台记 'A11Y SHOT skip ...'；\n"
            + "  用途：对照「高德屏幕高亮的当前灯」与广播/板子显示（12-31 早 08:16 屏幕已高亮红灯但广播 51 秒没来）；\n"
            + "  App ④ → 导出 → 「导出屏幕截图 .zip」→ 下载/EbikeBridge/EbikeBridge-shots-时间.zip；\n"
            + "  若日志出现 '屏幕截图采集未启用'：需 Android 11+，并把 设置→无障碍 里的 EbikeBridge 关掉再打开一次（重新读取 canTakeScreenshot 配置）；\n"
            + "★ 12-30 夜补丁（20:28 日志：室内「获取位置中」仍显示虚拟速度 15/16、无等待占位；只动 App，板端 v4.9 不动）：\n"
            + "· 原因①：高德室内未定位时也会发 10001 TYPE=2（CUR_ROAD_NAME=\"\"、CUR_SPEED=0、CAR_DIRECTION=旧方位），旧版当成真数据 1 秒就 WAIT 结束 →\n"
            + "  现在 TYPE=2 必须路名非空才算真漫游（TYPE 0/1 导航/模拟导航照旧直接算真），否则继续等待占位：\n"
            + "  'WAIT 继续: 10001 TYPE=2 但 road=\"\" speed=0 dir=27 (高德还在获取位置/未进入漫游，不算真数据)'（30s 节流）；\n"
            + "· 原因②：手机 GPS 旧点/低精度点（室内常见上次骑行的缓存 speed=15 dir=169，1Hz 覆盖高德给的 speed=0）→\n"
            + "  现在 GPS 点必须 age<=10s 且 精度<=100m，等待期间一律不用：'GPS 忽略 why=old|inaccurate|waiting|no-value age=..s acc=..m speed=.. dir=.. wait=1'；\n"
            + "  可用点记 'GPS 更新 age=..s acc=..m speed=.. dir=..'（节流）；WAIT 结束事件会带 road= speed= 便于确认；\n"
            + "★ 12-30 v3.23（依据 19:10 + 19:24 两份 v3.22 实骑日志；只动 App，板端 v4.9 不动）：\n"
            + "· 读秒加减抖动=大跳变尖峰：同色新值 >=旧值+10(或<=3 秒突然变大)不立即采纳，先作候补观察 4 秒：\n"
            + "  'CD ROUND-PEND light=.. 54→90 (候补4000ms，先不跳)'=发起候补，期间仍按旧秒数递减；\n"
            + "  'CD ROUND(确认)'=候补连续一致满 4s 正式切换；'CD ROUND-REJECT ... 候补仅Nms'=被别的帧打断作废；\n"
            + "  'CD ROUND(到期采纳)'=旧秒数先走完且无人反驳→采纳候补值继续递减；左转小字同理(CD NEXT ROUND-*)；\n"
            + "  LSTAT 新增 pendStart/pendOk/pendRej(=候补发起/确认/作废次数) 与 yellow/waitEnd；\n"
            + "· 绿→红横杠：板子支持黄灯(light=3 黄数字+黄块)，但高德广播只有红/绿(status 0/1，实骑 117 帧未见黄灯值)。绿灯归零时 App 推演 3 秒黄灯：\n"
            + "  'CD GREEN→YELLOW(推断3s，高德无黄灯帧)' → 板子黄 3/2/1；黄灯推演期间的 CLEAR 被忽略：'60073 CLEAR IGNORED (yellow-infer) countdown=N'；\n"
            + "  黄灯走完仍无红灯帧：若车速<=5km/h(停车等灯) → 发 light=1(红)+countdown=-1，板端显示【红色色块 + 红色 --】(=红灯、秒数还没到)：\n"
            + "  'CD YELLOW EXPIRE -> 红--(停车等灯，高德红灯秒数未到)'；起步(speed>5)自动退回灰 --：'CD RED-WAIT 起步 -> --(speed=N)'；\n"
            + "  （v3.22 日志实证空窗可达 22~96 秒；红-- 期间空列表 CLEAR 被忽略：'60073 CLEAR IGNORED (red-wait)'；LSTAT 新增 redWait=次数）\n"
            + "  骑行中(speed>5)黄灯走完仍无数据 → 'CD YELLOW EXPIRE -> --'；\n"
            + "· 启动假速度/方位：旧版快照会把上次 speed/dir/路名/灯原样补发。v3.23 快照只续高德时刻，\n"
            + "  未收到真正的 10001(导航/或带路名的巡航) 前板子显示占位：车速/方位 '--'、灯 '--'、底部路名行 '等待进入漫游状态'；\n"
            + "  'WAIT 结束: 10001 TYPE=N road=.. speed=.. → 恢复正常显示'（或 '60073 有效灯帧'）=首次真实数据到达；\n"
            + "  BCAST STAT 的 STATE 尾部 'wait=1'=仍在等待占位，'pend=1'=直行候补观察中；\n"
            + "· 左转：高德给左转组(dir=1)就照实显示右侧小字，不做任何隐藏/镜像判断（19:24 日志：同色恒差 +1/+2/+3 真实存在，差0 也有）；\n"
            + "  另修 nextlight 归一化：导航编码(dir 含4)按 1红/4绿，巡航按 0红/1绿（旧版左转绿会误判黄）；\n"
            + "★ 12-30 变灯横杠/读秒抖动(16→17→16) 诊断增强，以后再遇到直接把这页日志发给我即可：\n"
            + "· 清灯前后：'60073 CLEAR PRE n=[...]'=清灯前最后8帧；'60073 CLEAR ... before=[...] sincePrevFrame=Ns'；\n"
            + "  '60073 POST +Xs'=清灯后15s内逐帧；'60073 POST FIRST-VALID +Xs'=新相位首条有效帧；\n"
            + "  '60073 POST NONE Ns'=清灯后N秒仍无有效灯帧(板子一直 --)；\n"
            + "· 丢帧：'60073 DROP why=zero|non-straight|empty-heartbeat|no-straight(left-only)' + 原始帧；\n"
            + "· 跳变：'60073 NOTE why=color 1→2 / up 16→17 / tail' 记灯色跳变/秒数回跳/尾帧原始帧；\n"
            + "· 裁决(BridgeState)：'CD BLOCK stale/color ...'=滞后或颜色噪声帧被挡；'CD COLOR/ROUND/DOWN/ON/EXPIRE'=换相/新一轮/下调/点亮/到期；\n"
            + "  'TR light=.. cd=.. nx=../..'=触发跳变后8秒逐秒实际显示值(直接看有无 16→17→16)；\n"
            + "· 每分钟统计：BCAST STAT 末尾 'FSTAT'(有效/各类丢帧/清灯) 'LSTAT'(裁决次数/基准) 'KEYS'(各 KEY_TYPE 帧数)；\n"
            + "· 修复：单调保护不再依赖灯色(异色但秒数差±4内判噪声、保旧相位)；左转组缺席只隐藏5s不清基准；\n"
            + "  clearLights=true 但 lightsData 非空时按数据用；刚见直行组8s内仅左转帧不顶替主灯；\n"
            + "  日志超1MB轮转保留尾部400KB；界面查看/分享保留最后 60000 字(导出为全文)。\n"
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
