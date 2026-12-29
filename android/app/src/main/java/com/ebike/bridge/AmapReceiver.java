package com.ebike.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 数据源 A：高德标准广播 AUTONAVI_STANDARD_BROADCAST_SEND。
 *
 * 2026-12-02 演进：手机版高德在 vivo 上不发这个广播（灵动岛胶囊被系统隔离），
 * 因此装了高德车机版 com.autonavi.amapauto 9.1.0 后，本类升级为【主数据源】：
 * 室内实测收到真实 10001（左转/45米/无名道路/方向80）与
 * 60073（红绿灯倒计时 17→12 逐秒递减），caller=com.autonavi.amapauto。
 * NavNotificationListener（通知）与 GPS 退为兜底。
 *
 * 所有字段统一交给 BridgeState，避免与其他数据源互相覆盖。
 *
 * 协议要点（依据 AMapAuto 标准广播协议 + Navi-Link 反编译源码核实）：
 *   10001 TYPE: 0=GPS导航 1=模拟导航 2=巡航；ICON/NEW_ICON=下一路口转向图标
 *         带 CUR_SPEED/CAR_DIRECTION/CUR_ROAD_NAME/SEG_REMAIN_DIS_AUTO/NEXT_ROAD_NAME
 *   60073 官方车机版 9.1.0 实测（12-02 17:17 骑行日志，TYPE=2 巡航态也有）：
 *         单灯帧 waitRound / trafficLightStatus / redLightCountDownSeconds
 *                / greenLightLastSecond / dir；dir=4 即直行。
 *         dex 里没有 lightsData 字符串 ≠ 不发灯，只是不发多灯 JSON。
 *   部分改包版/旧版会发 lightsData JSON 数组，元素是【同一路口的多个方向】
 *         {"status":0,"countdown":18,"dir":1,"waitNum":0}，不是多个路口
 *   10019 EXTRA_STATE=9 导航结束 / 25 巡航结束
 *
 * dir 方向编码有两套，不能混（Navi-Link TrafficLightView 源码）：
 *   巡航 getCruiseLightDirRes: 1=左转 2=直行 3=右转
 *   导航 getNaviLightDirRes  : 1=左转 2=右转 3=掉头 4=直行
 *
 * 灯态 status 语义在导航/巡航下不同，归一化成板端约定 1红 2绿 3黄：
 *   巡航 isNavi=false: 0=红 1=绿 其他=黄
 *   导航 isNavi=true : 1=红 4=绿 其他=黄
 */
public class AmapReceiver extends BroadcastReceiver {
    private static final String TAG = "EbikeBridge";
    public static final String ACTION = "AUTONAVI_STANDARD_BROADCAST_SEND";

    /** v3.16：灯剩余 > 此秒数的 CLEAR 视为改包版瞬时空列表误报，不清灯。 */
    private static final int CLEAR_GUARD_SEC = 15;

    /** 最近一次收到【真实高德广播】的时间（区别于通知/GPS，用于诊断）。 */
    public static volatile long lastBroadcastAt = 0;

    /** 60073 原始 lightsData 落盘节流：骑行时每分钟最多一条，避免刷爆日志。 */
    private static volatile long lastLightLogAt = 0;
    /** 10001 全量 extras 落盘节流。 */
    private static volatile long lastNaviLogAt = 0;

    // 广播通道诊断快照。骑行日志里即使一条 60073 都没有，心跳也能据此写出
    // 「10001 在发 / 60073 never」，把「车机版没发灯」和「App 没收到广播」分开。
    public static volatile long last10001At = 0;
    public static volatile long last60073At = 0;
    public static volatile int  lastType = -1;      // 10001 TYPE: 0导航 1模拟 2巡航
    public static volatile int  lastMode = 0;
    public static volatile int  lastSpeed = -1;
    public static volatile int  lastDir = -1;
    public static volatile String lastTurn = "";
    public static volatile String lastSeg = "";
    public static volatile int  lastLight = 0;
    public static volatile int  lastCountdown = -1;
    public static volatile String last60073Raw = "";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) return;
        Bundle b = intent.getExtras();
        if (b == null) return;
        int keyType = getInt(b, "KEY_TYPE", 0);
        if (keyType == 0) return;
        lastBroadcastAt = System.currentTimeMillis();
        // v3.20（R02）：连接页第③步「高德已出数据」以此为准（amap 字段 = 距今秒数）
        BridgeState.noteAmapBroadcast();

        // v3.12：改包版车机的红绿灯帧，KEY_TYPE 未必是 60073（skill 文档写 0xEAA9，
        // 但已发布的 APK 可能用别的编号，实测其 dex 里也没有脚本里那两个新方法名）。
        // 只要帧里带 lightsData / clearLights / lightsCount 之一，就一律按红绿灯帧处理，
        // 否则整包数据会因为 KEY_TYPE 对不上被静默丢掉，又要多跑一趟。
        // 原始 KEY_TYPE 会随 60073 ALL 的 raw 落盘，一次实骑即可确认，不用猜。
        if (keyType != 60073 && (b.containsKey("lightsData")
                || b.containsKey("clearLights") || b.containsKey("EXTRA_CLEAR_LIGHTS")
                || b.containsKey("lightsCount"))) {
            keyType = 60073;
        }

        if (keyType == 10001) {
            int icon = getInt(b, "NEW_ICON", 0);
            if (icon == 0) icon = getInt(b, "ICON", 0);
            int type = getInt(b, "TYPE", -1);   // 0 GPS导航 1模拟导航 2巡航

            int mode;
            if (type == 2) mode = 0;
            else if (type == 0 || type == 1) mode = 1;
            else mode = (icon != 0) ? 1 : 0;

            int speed = getInt(b, "CUR_SPEED", -1);
            int dir = getInt(b, "CAR_DIRECTION", -1);
            String road = getStr(b, "CUR_ROAD_NAME", "");
            String turn = mode == 1 ? turnWord(icon) : "";
            String seg = mode == 1 ? getStr(b, "SEG_REMAIN_DIS_AUTO", "") : "";
            String nextRoad = mode == 1 ? getStr(b, "NEXT_ROAD_NAME", "") : "";
            int limit = getInt(b, "LIMITED_SPEED", -1);

            // v3.20（R01）：到目的地剩余距离(米)/预计用时(秒)/ETA 原文。
            // 仅导航态(mode==1, TYPE 0/1) 才取；巡航/未知态一律 -1，让板端收起小字行。
            int rdist = -1, rtime = -1;
            String eta = "";
            if (mode == 1) {
                rdist = getInt(b, "ROUTE_REMAIN_DIS", -1);
                rtime = getInt(b, "ROUTE_REMAIN_TIME", -1);
                eta = getStr(b, "ETA_TEXT", "");
                if (rdist < 0) rdist = -1;
                if (rtime < 0) rtime = -1;
            }

            BridgeState.update(context, "broadcast",
                    "speed", speed >= 0 ? String.valueOf(speed) : "-1",
                    "dir", dir >= 0 ? String.valueOf(dir) : "-1",
                    "roadh", road,
                    "mode", String.valueOf(mode),
                    "icon", String.valueOf(icon),
                    "turn", turn,
                    "seg", seg,
                    "nextroadh", nextRoad,
                    "limit", String.valueOf(limit),
                    "rdist", String.valueOf(rdist),
                    "rtime", String.valueOf(rtime),
                    "eta", eta);
            Log.i(TAG, "BROADCAST 10001 mode=" + mode + " type=" + type + " icon=" + icon
                    + " speed=" + speed + " dir=" + dir + " road=" + road
                    + " turn=" + turn + " seg=" + seg
                    + " rdist=" + rdist + " rtime=" + rtime + " eta=" + eta);

            last10001At = System.currentTimeMillis();
            lastType = type;
            lastMode = mode;
            lastSpeed = speed;
            lastDir = dir;
            lastTurn = turn;
            lastSeg = seg;
            // 10001 全量 extras 低频落盘：确认巡航态 TYPE 是否真是 2、
            // TRAFFIC_LIGHT_NUM 有没有值，以及这一帧里是否存在任何倒计时字段
            // （若 60073 在巡航态缺失，这里可能是唯一能拿到灯的通道）。
            if (last10001At - lastNaviLogAt > 60000) {
                lastNaviLogAt = last10001At;
                CapsuleLog.note(context, "10001 ALL " + dumpExtras(b));
            }

        } else if (keyType == 60073) {
            int light = 0, countdown = -1, next = -1, nextlight = 0;
            boolean validFrame = false;   // 本帧是否真带【有效直行读秒】
            String dirsSeen = "";         // 自证：改包版 lightsData 里实际出现的 dir 值
            int straightDir = 2;          // 默认巡航编码 2=直行；含 4 则切导航编码 4=直行

            // v3.12：改包版车机（amap-cruise-wrapper）在「离开支持路段 / wrapper 为空」时
            // 发 lightsData=[] + lightsCount=0 + clearLights / EXTRA_CLEAR_LIGHTS=true。
            // 必须立即清灯，否则旧读秒按墙钟残留一整个周期（几十秒假数字）。
            // 官方车机版的空心跳帧不带这些字段，不会误触发（v3.11 行为保持不变）。
            boolean clearSignal = getBool(b, "clearLights")
                    || getBool(b, "EXTRA_CLEAR_LIGHTS");
            int lightsCount = getInt(b, "lightsCount", -1);
            String lightsRaw = getStr(b, "lightsData", "");
            boolean emptyArray = "[]".equals(lightsRaw.trim());
            if (clearSignal || lightsCount == 0 || emptyArray) {
                last60073At = System.currentTimeMillis();
                last60073Raw = dumpExtras(b);
                // v3.16：改包版会在【长倒计时尚未结束】时偶发一条瞬时空列表 CLEAR
                // （12-04 10:20:53 实证：灯还有 133 秒就清了，用户停车时 wrapper 丢路口）。
                // 真离开支持路段的 CLEAR 都发生在灯快归零时（7/13/5 秒帧之后）。
                // 所以：灯还剩很多秒的 CLEAR 判为误报，忽略、让灯按墙钟走完；
                // 灯快结束（<= 15 秒）或无灯的 CLEAR 照常立即清。
                int remain = BridgeState.currentCountdown();
                if (remain > CLEAR_GUARD_SEC) {
                    CapsuleLog.note(context, "60073 CLEAR IGNORED countdown=" + remain
                            + " (>=" + CLEAR_GUARD_SEC + "s, transient empty-list glitch)"
                            + " clearLights=" + clearSignal + " lightsCount=" + lightsCount);
                    Log.i(TAG, "BROADCAST 60073 CLEAR ignored, countdown still " + remain + "s");
                    return;
                }
                BridgeState.clearLight(context, "broadcast-clear");
                CapsuleLog.note(context, "60073 CLEAR clearLights=" + clearSignal
                        + " lightsCount=" + lightsCount + " lightsData=" + lightsRaw
                        + " | raw=" + (last60073Raw.length() > 300
                                ? last60073Raw.substring(0, 300) : last60073Raw));
                Log.i(TAG, "BROADCAST 60073 CLEAR (wrapper empty list), lightsData=" + lightsRaw);
                return;
            }

            String lights = lightsRaw;

            if (!lights.isEmpty()) {
                // 巡航/漫游多灯：lightsData 是【同一个路口的多个方向】，不是多个路口。
                // 高德会同时给「直行」和「左转」两组倒计时，旧实现固定取 arr[0]
                // 当主灯，经常取到左转那组（无有效倒计时），主灯就显示 "--"。
                // 用户要求：只取直行那一组，左转/右转完全忽略。
                try {
                    JSONArray arr = new JSONArray(lights);

                    // dir 两套语义：数组里出现 4 说明是导航编码（4=直行），
                    // 否则按巡航编码（2=直行）。先判定再挑，避免把右转当直行。
                    // 顺带把实际出现的 dir 全部记下来：改包版若用了第三套编码，
                    // 一次骑行日志就能看出来，不用靠猜、也不用再出门试第二遍。
                    boolean hasDir4 = false;
                    StringBuilder dirs = new StringBuilder();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        int d = (o == null) ? -1 : optInt(o, "dir", -1);
                        dirs.append(d).append(',');
                        if (d == 4) hasDir4 = true;
                    }
                    dirsSeen = dirs.toString();
                    straightDir = hasDir4 ? 4 : 2;

                    JSONObject pick = null;
                    // 1) 优先：直行那一组
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o != null && optInt(o, "dir", -1) == straightDir) { pick = o; break; }
                    }
                    // 2) 老格式没有 dir 字段、或没标直行：取第一个有有效倒计时的
                    if (pick == null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o != null && optInt(o, "countdown", -1) > 0) { pick = o; break; }
                        }
                    }
                    // 3) 仍无：取第 0 个（保持旧行为兜底，至少不崩）
                    if (pick == null && arr.length() > 0) pick = arr.optJSONObject(0);

                    if (pick != null) {
                        light = normLight(optInt(pick, "status", -1), false);
                        countdown = optInt(pick, "countdown", -1);

                        // v3.14（12-03 二轮需求）：左转那组不再丢弃，放到屏幕右侧。
                        // 12-03 真实骑行日志实证 lightsData 的两组是【同一路口的左转/直行】：
                        //   dir=1 左转, dir=2 直行（两套编码下 1 都是左转）
                        //   例：直行57 / 左转100、直行33 / 左转35 —— 秒数各自独立。
                        // 这不是「当前灯/下一灯」，而是同一路口两个方向的灯。
                        // 用 next/nextlight 承载左转（语义从「下一灯」改为「左转灯」），
                        // 板端据此在右侧画一行小字 + 红绿文字色。
                        JSONObject left = null;
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o != null && optInt(o, "dir", -1) == 1) { left = o; break; }
                        }
                        if (left != null) {
                            int leftCd = optInt(left, "countdown", -1);
                            if (leftCd > 0) {
                                next = leftCd;
                                nextlight = normLight(optInt(left, "status", -1), false);
                            }
                        }
                        if (next < 0) { next = -1; nextlight = 0; }
                        validFrame = (countdown > 0);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "lightsData parse fail: " + e);
                }

            } else {
                // 单灯（官方车机版 9.1.0 实际发的就是这种，12-02 骑行日志实证）：
                //   waitRound / trafficLightStatus / redLightCountDownSeconds
                //   greenLightLastSecond / dir
                // 注意：dex 里搜不到 lightsData 不等于「不发灯」，它只是不发多灯 JSON，
                // 单灯字段一直都有。上一版据此推断「官方版巡航不发灯」是错的。
                // 单灯帧（官方版）没有独立左转数据，next 保持 -1，板端右侧不显示。
                // dir 两套编码：导航 4=直行（1左 2右 3掉头）；巡航 2=直行（1左 3右）。
                int ldir = getInt(b, "dir", -1);
                boolean straight = (ldir < 0) || (ldir == 4) || (ldir == 2);

                // 灯态编码由 dir 反推，比 lastType 可靠：12-02 骑行日志里
                // TYPE=2 巡航态的 60073 仍带 dir=4（导航编码）+ status=4（绿）。
                // 若按 lastType==2 套巡航语义，绿灯会被误判成黄灯。
                boolean isNavi;
                if (ldir == 4) isNavi = true;
                else if (ldir == 2) isNavi = false;
                else isNavi = (lastType != 2);
                light = normLight(getInt(b, "trafficLightStatus", -1), isNavi);
                if (!straight) {
                    light = 0;
                    countdown = -1;
                } else {
                    // 主灯取 redLightCountDownSeconds（用户所说的「下一个灯的秒数」），
                    // 绿灯且该值为空时才退到 greenLightLastSecond。
                    countdown = getInt(b, "redLightCountDownSeconds", -1);
                    if (countdown < 0) countdown = getInt(b, "greenLightLastSecond", -1);
                    // 单灯帧无左转字段，next 保持 -1（板端右侧不显示左转）。
                    next = -1;
                    nextlight = 0;
                    validFrame = (countdown > 0);
                }
            }

            last60073At = System.currentTimeMillis();
            if (validFrame) {
                // 快照只记录【有效帧】，避免被下面那种空心跳冲成 0/-1 后
                // 让 BCAST STAT 出现「light=0 cd=0」的误导读数。
                lastLight = light;
                lastCountdown = countdown;
            }
            String raw = dumpExtras(b);
            last60073Raw = raw.length() > 400 ? raw.substring(0, 400) : raw;

            // 每次 60073 都记一条「全量 extras」（每分钟最多一条），无论走多灯还是
            // 单灯分支。12-02 17:45 骑行日志里 15 条 60073 有 12 条是空心跳，
            // 这条记录用来确认当前路口的 dir / status / 秒数 / 是否 valid，不再靠推理。
            long now = System.currentTimeMillis();
            if (now - lastLightLogAt > 60000) {
                lastLightLogAt = now;
                CapsuleLog.note(context, "60073 ALL " + last60073Raw
                        + " | picked light=" + light + " cd=" + countdown
                        + " left(next)=" + next + " nlight=" + nextlight
                        + " valid=" + validFrame + " cruise=" + (lastType == 2)
                        + " dirs=[" + dirsSeen + "] straightDir=" + straightDir);
            }

            // 官方车机版每 ~30 秒发一条「空心跳」60073：
            //   trafficLightStatus=-1 dir=0 redLightCountDownSeconds=0 greenLightLastSecond=0
            // 它不表示灯结束，只是保活。12-02 17:45 骑行日志里这类帧共 12 条。
            // 若照常提交 countdown=-1，BridgeState.rebaseLightLocked() 会把
            // 有效读秒的递减基准清掉 → 导航态读秒闪一下就变 "--"。
            // 因此只有【直行 + 正倒计时】的帧才写状态中心；其余只留诊断，
            // 当前灯继续按墙钟递减、归零后自动清。
            if (validFrame) {
                BridgeState.update(context, "broadcast",
                        "light", String.valueOf(light),
                        "countdown", String.valueOf(countdown),
                        "next", String.valueOf(next),
                        "nextlight", String.valueOf(nextlight));
                Log.i(TAG, "BROADCAST 60073 light=" + light + " cd=" + countdown
                        + " next=" + next + " nlight=" + nextlight
                        + " raw=" + (lights.isEmpty() ? "single" : lights));
            } else {
                Log.i(TAG, "BROADCAST 60073 IGNORED (empty heartbeat / non-straight), "
                        + "light kept, raw=" + last60073Raw);
            }

        } else if (keyType == 10019) {
            int st = getInt(b, "EXTRA_STATE", -1);
            if (st == 9 || st == 25) {
                // 只清引导信息，绝不清红绿灯：巡航态 10019 很频繁，
                // 旧版 clearNavi() 会把刚到的 60073 灯值秒清成 "--"。
                BridgeState.clearGuidance(context, "broadcast-end");
                CapsuleLog.note(context, "10019 state=" + st + " -> clearGuidance (灯保留)");
                Log.i(TAG, "BROADCAST navi/cruise end state=" + st + " guidance cleared, light kept");
            }
        }
    }

    /** 灯态归一化 -> 板端约定 0未知 1红 2绿 3黄 */
    private static int normLight(int status, boolean isNavi) {
        if (status < 0) return 0;
        if (isNavi) {
            if (status == 1) return 1;
            if (status == 4) return 2;
            return 3;
        } else {
            if (status == 0) return 1;
            if (status == 1) return 2;
            return 3;
        }
    }

    /** 高德转向图标编号 -> 中文动作词（编号表来自 Navi-Link README，非猜测）。
     *  板端 _zh.draw(fb, turn[:4]) 只画前 2 个汉字，故一律 2 字词。 */
    private static String turnWord(int icon) {
        switch (icon) {
            case 2:  return "左转";
            case 3:  return "右转";
            case 4:  return "左前";
            case 5:  return "右前";
            case 8:  return "掉头";
            case 9:  return "直行";
            case 10: return "途经";
            case 11: return "入匝";
            case 12: return "出匝";
            case 15: return "到达";
            default: return "前方";
        }
    }

    /**
     * 心跳每 60 秒调用的「广播通道快照」。
     *
     * 存在的意义：60073 ALL 只在【收到 60073】时才写。若官方车机版巡航态
     * 压根不发 60073，采集日志会像 12-02 那份骑行日志一样完全空白，
     * 无法区分「车机版没发灯」与「App 没收到广播」。这一行无条件输出，
     * 即使 60073 一次都没有，也能看到 10001 是否在发、TYPE 是不是巡航。
     */
    public static String diagnostic() {
        long now = System.currentTimeMillis();
        String a = last10001At == 0 ? "never" : ((now - last10001At) / 1000) + "s ago";
        String l = last60073At == 0 ? "never" : ((now - last60073At) / 1000) + "s ago";
        // v3.10：追加【状态中心实际会发给板子】的灯值。v3.9 只读本类的独立快照，
        // 与 BridgeState 不同步，才会出现「日志 light=2 cd=32、板子却是 --」。
        // 两个读数并列，一眼就能看出灯是不是被清掉了。
        // v3.11：12-02 17:45 真实骑行日志已定死——漫游态(TYPE=2)车机版
        // 完全不发 60073，10001 的 66 个字段里也没有秒数。这里直接给出结论，
        // 免得继续把「数据源边界」误判成 App 故障、反复重装 APK 白跑。
        String verdict = "";
        if (lastType == 2 && (last60073At == 0 || (now - last60073At) > 120000)) {
            verdict = " | VERDICT 漫游态官方车机版不广播红绿灯读秒(能力边界,非App故障)"
                    + "；要读秒请起导航态或改装版车机";
        }
        return "BCAST STAT 10001=" + a + " 60073=" + l
                + " TYPE=" + lastType + " mode=" + lastMode
                + " speed=" + lastSpeed + " dir=" + lastDir
                + " turn=" + lastTurn + " seg=" + lastSeg
                + " light=" + lastLight + " cd=" + lastCountdown
                + " | STATE " + BridgeState.snapshot()
                + (last60073At == 0 ? "" : " last60073=[" + last60073Raw + "]")
                + verdict;
    }

    /** 把 60073 的 extras 全量摊平成一行，供落盘诊断（巡航态字段未知）。 */
    private static String dumpExtras(Bundle b) {
        StringBuilder sb = new StringBuilder();
        try {
            for (String k : b.keySet()) {
                Object v = b.get(k);
                String s = v == null ? "null" : String.valueOf(v);
                if (s.length() > 200) s = s.substring(0, 200) + "...";
                sb.append(k).append('=').append(s).append(' ');
            }
        } catch (Exception e) {
            sb.append("dump fail ").append(e);
        }
        return sb.toString();
    }

    /** JSONObject 取 int，兼容高德把数值塞成字符串的情况。 */
    private static int optInt(JSONObject o, String key, int def) {
        if (o == null) return def;
        Object v = o.opt(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return (int) Float.parseFloat((String) v); } catch (Exception ignored) {}
        }
        return def;
    }

    private static int getInt(Bundle b, String key, int def) {
        Object v = b.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return (int) Float.parseFloat((String) v); } catch (Exception ignored) {}
        }
        return def;
    }

    /** 兼容 Boolean / 数字 1 / 字符串 "true"、"1" 三种写法（改包版 clearLights）。 */
    private static boolean getBool(Bundle b, String key) {
        Object v = b.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        if (v instanceof String) {
            String s = ((String) v).trim();
            return "true".equalsIgnoreCase(s) || "1".equals(s);
        }
        return false;
    }

    private static String getStr(Bundle b, String key, String def) {
        Object v = b.get(key);
        if (v == null) return def;
        String s = String.valueOf(v);
        return s.isEmpty() ? def : s;
    }
}
