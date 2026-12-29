package com.ebike.bridge;

import android.app.Notification;
import android.content.Context;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 数据源 B（本机主数据源）：读取高德地图的导航通知。
 *
 * 2026-12-02 真机排查结论：这台 vivo 上的高德手机版在导航态下
 * 【完全不发】AUTONAVI_STANDARD_BROADCAST_SEND 标准广播（系统广播历史里
 * 只有我们用 adb 发的模拟帧）。但高德会把导航信息推成系统通知 / vivo 原子通知
 * （灵动岛胶囊），extras 实测内容：
 *
 *   notification.superx.infos.navMsg = "49米后左转"
 *   notification.superx.infos.navIcon = Icon(...)
 *   notification.superx.capsule      = Bundle（红绿灯胶囊，字段待实机展开）
 *   notification.superx.shortInfos   = Bundle
 *   notification.superx.scene       = "NAVIGATION"
 *   android.title                   = "左转,随后七十米右转"
 *   com.autonavi.minimap.navigating = true   （常驻导航通知 id=99910003）
 *
 * 因此改为监听通知取「转向 / 距离 / 红绿灯」，车速与方位由 GPS 补。
 * 优点：高德无需前台、无需任何开关，符合「手机端无感」。
 *
 * 所有 extras（含嵌套 Bundle）都会打到 Log.i，第一次实机跑一遍即可确认
 * 红绿灯倒计时的确切字段名，再补精确解析。
 */
public class NavNotificationListener extends NotificationListenerService {
    private static final String TAG = "EbikeBridge";
    private static final String AMAP = "com.autonavi.minimap";
    private static final int NAV_NOTIFICATION_ID = 99910003;

    // 心跳需要主动扫现有通知时，通过它拿到系统绑定的服务实例
    private static volatile NavNotificationListener instance;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    private static final Pattern DIST = Pattern.compile(
            "([0-9]+(?:\\.[0-9]+)?|[零一二三四五六七八九十百两]+)(米|公里|千米)");
    private static final Pattern RED = Pattern.compile("红(?:灯)?[^0-9]{0,6}([0-9]{1,3})");
    private static final Pattern GREEN = Pattern.compile("绿(?:灯)?[^0-9]{0,6}([0-9]{1,3})");

    /** 长词优先，避免「左前方」被「左转」抢先。板端只画 2 个汉字，故输出统一 2 字。 */
    private static final String[][] TURN_MAP = {
            {"左前方", "左前"}, {"右前方", "右前"}, {"左后方", "左后"}, {"右后方", "右后"},
            {"进入匝道", "入匝"}, {"驶出匝道", "出匝"},
            {"左转", "左转"}, {"右转", "右转"}, {"左前", "左前"}, {"右前", "右前"},
            {"掉头", "掉头"}, {"直行", "直行"}, {"靠左", "靠左"}, {"靠右", "靠右"},
            {"匝道", "匝道"}, {"到达", "到达"}, {"途经", "途经"},
    };

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        Log.i(TAG, "notification listener CONNECTED");
        // 导航可能在本服务启动前就已经开始，主动读一次现有通知
        try {
            StatusBarNotification[] arr = getActiveNotifications();
            if (arr != null) {
                for (StatusBarNotification s : arr) onNotificationPosted(s);
            }
        } catch (Exception e) {
            Log.e(TAG, "read active notifications fail", e);
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !AMAP.equals(sbn.getPackageName())) return;
        try {
            Notification n = sbn.getNotification();
            if (n == null || n.extras == null) return;
            Bundle ex = n.extras;

            // 每次通知的所有 extras（含嵌套 Bundle）同时进 Log 和手机本地文件。
            // 骑行时不可能背电脑跑 logcat，落盘后骑完在 App 里查看/分享即可。
            StringBuilder sb = new StringBuilder();
            dumpBundle("NTF", ex, 0, sb);

            boolean navigating = ex.getBoolean("com.autonavi.minimap.navigating", false);
            String title = cs(ex.get("android.title"));
            String navMsg = "";

            Bundle infos = ex.getBundle("notification.superx.infos");
            if (infos != null) {
                navMsg = cs(infos.get("notification.superx.infos.navMsg"));
                dumpBundle("INFOS", infos, 0, sb);
            }
            Bundle capsule = ex.getBundle("notification.superx.capsule");
            if (capsule != null) dumpBundle("CAPSULE", capsule, 0, sb);
            Bundle shortInfos = ex.getBundle("notification.superx.shortInfos");
            if (shortInfos != null) dumpBundle("SHORT", shortInfos, 0, sb);

            String header = "id=" + sbn.getId() + " title=" + title
                    + " navMsg=" + navMsg + " navigating=" + navigating + "\n";

            // 灵动岛通知的 title 只是「高德地图」，不能当作导航语句
            if ("高德地图".equals(title)) title = "";
            String src = !navMsg.isEmpty() ? navMsg : title;
            if (src.isEmpty() && !navigating) {
                CapsuleLog.block(this, header + sb + "[忽略：无引导信息且非导航态]\n");
                return;
            }

            String turn = pickTurn(src);
            String seg = pickDist(src);
            int[] li = pickLight(ex);

            BridgeState.lastTitle = src;
            // 高德会周期性刷新常驻导航通知（title="高德地图持续为您导航"，实测 14:16），
            // 里面没有任何引导信息。若把空结果原样 update，会把上一次路口的 turn/seg
            // 覆盖成空，板子导航页瞬间变成 "GO" + 空白距离。
            // 因此只提交「本次真正解析出来的字段」，解析不出就保留上次有效值；
            // 导航结束由 onNotificationRemoved -> clearGuidance 只清引导信息
            // （v3.10 起不再清红绿灯，避免把车机版 60073 灯值秒清）。
            ArrayList<String> kv = new ArrayList<>();
            kv.add("mode");
            kv.add((navigating || !turn.isEmpty() || !seg.isEmpty()) ? "1" : "0");
            if (!turn.isEmpty()) { kv.add("turn"); kv.add(turn); }
            if (!seg.isEmpty()) { kv.add("seg"); kv.add(seg); }
            if (li[0] != 0 || li[1] >= 0) {
                kv.add("light"); kv.add(String.valueOf(li[0]));
                kv.add("countdown"); kv.add(String.valueOf(li[1]));
            }
            BridgeState.update(this, "notification", kv.toArray(new String[0]));

            Log.i(TAG, "NTF id=" + sbn.getId() + " title=" + title
                    + " navMsg=" + navMsg + " -> turn=" + turn + " seg=" + seg
                    + " light=" + li[0] + " cd=" + li[1]);
            sb.append("=> turn=").append(turn).append(" seg=").append(seg)
                    .append(" light=").append(li[0]).append(" cd=").append(li[1]).append('\n');
            CapsuleLog.block(this, header + sb.toString());
        } catch (Exception e) {
            Log.e(TAG, "NTF parse fail", e);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null || !AMAP.equals(sbn.getPackageName())) return;
        if (sbn.getId() == NAV_NOTIFICATION_ID) {
            // 常驻通知在骑行中反复 remove/post（12-02 日志里 POLL 结果来回跳），
            // 旧版在这里 clearNavi() 会把车机版刚发来的 60073 灯值秒清。
            // 只清引导信息，红绿灯保留。
            BridgeState.clearGuidance(this, "notification-end");
            CapsuleLog.note(this, "NTF removed id=" + NAV_NOTIFICATION_ID
                    + " -> clearGuidance (灯保留)");
            Log.i(TAG, "NTF removed: guidance cleared, light kept");
        }
    }

    // ---------- 解析 ----------

    private static String pickTurn(String s) {
        if (s == null) return "";
        for (String[] pair : TURN_MAP) {
            if (s.contains(pair[0])) return pair[1];
        }
        return "";
    }

    private static String pickDist(String s) {
        if (s == null) return "";
        Matcher m = DIST.matcher(s);
        return m.find() ? m.group(1) + m.group(2) : "";
    }

    /** 递归收集所有字符串值，找「红灯19 / 绿灯25」形态的倒计时。 */
    private static int[] pickLight(Bundle root) {
        ArrayList<String> texts = new ArrayList<>();
        collectStrings(root, texts, 0);
        for (String t : texts) {
            Matcher mr = RED.matcher(t);
            if (mr.find()) return new int[]{1, parseInt(mr.group(1))};
            Matcher mg = GREEN.matcher(t);
            if (mg.find()) return new int[]{2, parseInt(mg.group(1))};
        }
        return new int[]{0, -1};
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return -1; }
    }

    private static void collectStrings(Bundle b, ArrayList<String> out, int depth) {
        if (b == null || depth > 4) return;
        try {
            for (String k : b.keySet()) {
                Object v = b.get(k);
                if (v instanceof Bundle) {
                    collectStrings((Bundle) v, out, depth + 1);
                } else if (v != null) {
                    String s = String.valueOf(v);
                    if (s.length() < 200 && out.size() < 60) out.add(s);
                }
            }
        } catch (Exception ignored) {
            // vivo 自定义 Parcelable 可能抛 BadParcelableException，忽略即可
        }
    }

    /** 把 extras 全部打日志 + 落盘：实机跑一遍就能看到红绿灯倒计时的确切字段。 */
    private static void dumpBundle(String tag, Bundle b, int depth, StringBuilder sb) {
        if (b == null || depth > 4) return;
        try {
            for (String k : b.keySet()) {
                Object v = b.get(k);
                if (v instanceof Bundle) {
                    String line = "EX " + tag + " [" + k + "] = <Bundle>";
                    Log.i(TAG, line);
                    sb.append(line).append('\n');
                    dumpBundle(tag + "/" + k, (Bundle) v, depth + 1, sb);
                } else {
                    String s = v == null ? "null" : String.valueOf(v);
                    if (s.length() > 160) s = s.substring(0, 160) + "...";
                    String line = "EX " + tag + " [" + k + "] = " + s;
                    Log.i(TAG, line);
                    sb.append(line).append('\n');
                }
            }
        } catch (Exception e) {
            String line = "EX " + tag + " dump fail: " + e;
            Log.w(TAG, line);
            sb.append(line).append('\n');
        }
    }

    /**
     * 心跳定期主动扫一遍现有通知（纯采集，不改 BridgeState）。
     *
     * 干净重启实测：vivo 不把带引导信息的灵动岛胶囊通知投递给第三方 listener，
     * 静止态 getActiveNotifications() 也不返回它。但骑行中高德随距离刷新时系统
     * 状态可能不同 —— 每 30 秒扫一次，只要能看见就把全部 extras 落盘，
     * 即使 onNotificationPosted 不触发，出门一次也能拿到 capsule 字段。
     */
    public static void pollActive(Context c) {
        NavNotificationListener l = instance;
        if (l == null) return;
        try {
            StatusBarNotification[] arr = l.getActiveNotifications();
            if (arr == null) return;
            int amapCount = 0;
            for (StatusBarNotification s : arr) {
                if (s == null || !AMAP.equals(s.getPackageName())) continue;
                amapCount++;
                Notification n = s.getNotification();
                if (n == null || n.extras == null) continue;
                StringBuilder sb = new StringBuilder();
                NavNotificationListener.dumpBundle("POLL/NTF", n.extras, 0, sb);
                Bundle infos = n.extras.getBundle("notification.superx.infos");
                if (infos != null) NavNotificationListener.dumpBundle("POLL/INFOS", infos, 0, sb);
                Bundle cap = n.extras.getBundle("notification.superx.capsule");
                if (cap != null) NavNotificationListener.dumpBundle("POLL/CAPSULE", cap, 0, sb);
                Bundle sh = n.extras.getBundle("notification.superx.shortInfos");
                if (sh != null) NavNotificationListener.dumpBundle("POLL/SHORT", sh, 0, sb);
                CapsuleLog.block(c, "POLL id=" + s.getId() + "\n" + sb.toString());
            }
            // 诊断块：骑完看日志能分清「没扫到高德通知」还是「扫到了但字段为空」
            CapsuleLog.block(c, "POLL 结果：高德通知 " + amapCount + " 条，系统通知共 "
                    + arr.length + " 条");
        } catch (Exception e) {
            Log.w(TAG, "poll active notifications fail: " + e);
        }
    }

    private static String cs(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
