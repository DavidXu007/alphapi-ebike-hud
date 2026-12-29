package com.ebike.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一状态中心。
 *
 * 数据源有三个，任何一个更新后都要发「完整一帧」到板子，否则后到的帧会把
 * 别的来源的字段覆盖成 -1（例如 GPS 只发 speed/dir 时，通知帧的 turn 会丢）。
 * 所以所有来源统一走这里，未更新的字段保持上次的值。
 *
 *   A 高德标准广播 AmapReceiver   —— 装高德车机版后的主数据源（10001/60073 实测可达）
 *   B 高德导航通知 NavNotificationListener —— 兜底（vivo 灵动岛胶囊对第三方隔离）
 *   C 手机 GPS    BridgeService   —— 车速 / 方位兜底
 *
 * 中文字段（roadh/turn/seg/nextroadh）传原文，这里统一转 GB2312 hex。
 *
 * v3.10 修正（12-02 17:17 骑行日志实证）：
 *   漫游/巡航态车机版 60073 帧稀疏，而手机版高德常驻通知频繁 remove、
 *   车机版 10019 状态帧也会到达；旧版 clearNavi() 顺手把 light/countdown
 *   清成 0/-1，导致刚收到的灯数据被无关事件秒清，板子长时间显示 "--"。
 *   现在 clearGuidance() 只清导航引导信息，红绿灯独立存活，只由新 60073
 *   覆盖或自身倒计时归零时清除。
 *
 *   60073 是事件式帧（并非每秒都发），手机端按墙钟逐秒递减 countdown，
 *   让板子在两帧之间也能看到走动的读秒；归零自动清，不会永久显示陈旧数字。
 */
public class BridgeState {
    private static final String[] KEYS = {
            "speed", "dir", "roadh", "mode", "icon", "turn", "seg",
            "nextroadh", "limit", "light", "countdown", "next", "nextlight",
            // v3.20（R01）：到目的地剩余距离(米)/预计用时(秒)/高德 ETA 原文(GB2312 hex，备用不显示)
            "rdist", "rtime", "eta",
            // v3.20（R02）：距最近一次收到高德广播的秒数（-1=本次服务从未收到）。
            // 不存 values，buildMsgLocked 时按墙钟实时算，保证 1s 心跳每帧都是新鲜值。
            "amap"
    };
    private static final String[] HEX_KEYS = {"roadh", "turn", "seg", "nextroadh", "eta"};

    private static final Map<String, String> values = new LinkedHashMap<>();

    /** 任意数据源最近一次更新时间（心跳/链路自检用）。 */
    public static volatile long lastRxAt = 0;
    public static volatile String lastSource = "none";
    public static volatile String lastTitle = "";

    /** 直行灯倒计时基准：60073 到达时设定，之后 buildMsg 按墙钟递减。 */
    private static long lightBaseAt = 0;
    private static int  lightBaseCd = -1;
    /** v3.14：左转灯倒计时基准（与直行各自独立，两组秒数常不同）。 */
    private static long nextBaseAt = 0;
    private static int  nextBaseCd = -1;
    /** v3.18：上次 rebase 时的灯色，用于识别换相/换灯（避免把重复帧误判为回跳）。 */
    private static int lastRebaseLight = -1;
    private static int lastRebaseNextLight = -1;
    /** 实际发出帧的低频落盘节流（骑完能直接看板子到底收到了什么）。 */
    private static long lastFrameLogAt = 0;

    /** v3.20（R02）：最近一次收到【任意非 0 KEY_TYPE 高德广播】的时刻（墙钟 ms）。 */
    private static long amapAt = 0;

    /** v3.19：状态快照。服务被杀重建后恢复，避免进程重启就把状态清零、板子长时间横杠。 */
    private static final String SNAP_PREFS = "ebike_state_snap";
    private static final long SNAP_MAX_AGE = 10 * 60 * 1000L;  // 10 分钟内的快照才恢复，太旧无意义

    static {
        reset();
    }

    private static synchronized void reset() {
        values.clear();
        values.put("speed", "-1");
        values.put("dir", "-1");
        values.put("roadh", "");
        values.put("mode", "0");
        values.put("icon", "-1");
        values.put("turn", "");
        values.put("seg", "");
        values.put("nextroadh", "");
        values.put("limit", "-1");
        values.put("light", "0");
        values.put("countdown", "-1");
        values.put("next", "-1");
        values.put("nextlight", "0");
        values.put("rdist", "-1");
        values.put("rtime", "-1");
        values.put("eta", "");
        values.put("amap", "-1");
        amapAt = 0;
        lightBaseCd = -1;
        lightBaseAt = 0;
        nextBaseCd = -1;
        nextBaseAt = 0;
        lastRebaseLight = -1;
        lastRebaseNextLight = -1;
    }

    /**
     * v3.19：把当前状态写入快照（低频，2 秒一次）。
     * 目的：vivo 杀掉 App 进程后蓝牙自动化重新拉起时，服务会全新 onCreate 并把
     * 状态清零，导致发 -1 空帧、板子长时间横杠。有了快照，onCreate 时可先恢复。
     * 与 Sender 的 board_ip 分开存，互不干扰。
     */
    private static long lastSnapAt = 0;

    static synchronized void saveSnapshot(Context c) {
        long now = System.currentTimeMillis();
        if (now - lastSnapAt < 2000) return;   // 2 秒节流，避免每秒写盘
        lastSnapAt = now;
        try {
            SharedPreferences sp = c.getSharedPreferences(SNAP_PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor e = sp.edit();
            for (String k : KEYS) {
                if ("amap".equals(k)) continue;   // v3.20：amap 是派生值，落盘基准时刻
                e.putString(k, values.get(k));
            }
            e.putLong("amapAt", amapAt);
            e.putLong("lightBaseAt", lightBaseAt);
            e.putInt("lightBaseCd", lightBaseCd);
            e.putLong("nextBaseAt", nextBaseAt);
            e.putInt("nextBaseCd", nextBaseCd);
            e.putInt("lastRebaseLight", lastRebaseLight);
            e.putInt("lastRebaseNextLight", lastRebaseNextLight);
            e.putLong("savedAt", now);
            e.apply();
        } catch (Exception ignore) {}
    }

    /**
     * v3.19：服务重建时恢复快照。返回恢复到的状态摘要（供日志显示），无有效快照返回 null。
     * 超时（>10 分钟）不恢复——陈旧的旧速度/旧读秒比横杠更误导人。
     */
    static synchronized String restoreSnapshot(Context c) {
        try {
            SharedPreferences sp = c.getSharedPreferences(SNAP_PREFS, Context.MODE_PRIVATE);
            long savedAt = sp.getLong("savedAt", 0);
            if (savedAt <= 0 || System.currentTimeMillis() - savedAt > SNAP_MAX_AGE) return null;
            for (String k : KEYS) {
                if ("amap".equals(k)) continue;
                String v = sp.getString(k, null);
                if (v != null) values.put(k, v);
            }
            amapAt = sp.getLong("amapAt", 0);
            lightBaseAt = sp.getLong("lightBaseAt", 0);
            lightBaseCd = sp.getInt("lightBaseCd", -1);
            nextBaseAt = sp.getLong("nextBaseAt", 0);
            nextBaseCd = sp.getInt("nextBaseCd", -1);
            lastRebaseLight = sp.getInt("lastRebaseLight", -1);
            lastRebaseNextLight = sp.getInt("lastRebaseNextLight", -1);
            lastRxAt = savedAt;
            // 归一化被保存的倒计时：按墙钟把基准折算到当前时刻，避免恢复出旧数字。
            tickLightLocked();
            return snapshot();
        } catch (Exception e) {
            return null;
        }
    }

    /** 批量更新并立刻发一帧。kv 为 key,value 交替，value 一律传字符串。 */
    public static void update(Context c, String source, String... kv) {
        String msg;
        synchronized (BridgeState.class) {
            boolean touchedLight = false;
            boolean touchedNext = false;
            for (int i = 0; i + 1 < kv.length; i += 2) {
                String k = kv[i];
                String v = kv[i + 1] == null ? "" : kv[i + 1];
                values.put(k, v);
                if ("countdown".equals(k)) touchedLight = true;
                if ("next".equals(k)) touchedNext = true;
            }
            // 本次提交带了灯字段 → 重置各自的递减基准（clearGuidance 不带，不会碰到灯）
            if (touchedLight) rebaseLightLocked();
            if (touchedNext) rebaseNextLocked();
            lastRxAt = System.currentTimeMillis();
            lastSource = source;
            msg = buildMsgLocked();
        }
        Sender.send(c.getApplicationContext(), msg);
        logFrame(c, msg, source);
    }

    /**
     * 导航/巡航「引导信息」结束：只清 mode/icon/turn/seg/nextroadh。
     * 红绿灯与 GPS 车速/方位一律保留 —— 灯属于当前路口的实时状态，
     * 它的生命周期只该由 60073 帧与自身倒计时管理，不该被通知 remove
     * 或 10019 状态帧这种无关事件清掉（v3.10 根因修复）。
     */
    public static void clearGuidance(Context c, String source) {
        // v3.20（R01）：引导结束时一并清掉到目的地距离/用时，避免板端残留旧数字
        update(c, source,
                "mode", "0", "icon", "-1", "turn", "", "seg", "", "nextroadh", "",
                "rdist", "-1", "rtime", "-1", "eta", "");
    }

    /**
     * v3.20（R02）：高德任意非 0 KEY_TYPE 广播到达时调用（AmapReceiver.onReceive 入口）。
     * 板端连接页第③步「高德数据」= 距最近一次高德广播 <=30s；旧 App 不发 amap 字段，
     * 板端见此字段缺失直接放行第③步，故本函数只影响 v3.20 及以后。
     */
    public static synchronized void noteAmapBroadcast() {
        amapAt = System.currentTimeMillis();
    }

    /** v3.20：距最近一次高德广播的秒数，-1=本次服务从未收到。 */
    public static synchronized int amapAgeSec() {
        return amapAgeSecLocked();
    }

    /**
     * v3.12：改包版车机（amap-cruise-wrapper）专用「立即清灯」。
     * 改包版在离开支持路段 / wrapper 列表为空时会发
     *   lightsData=[]  lightsCount=0  clearLights=true  EXTRA_CLEAR_LIGHTS=true
     * 若不认这个信号，旧读秒会按墙钟残留最多一整个周期（几十秒假数字）。
     *
     * 与 clearGuidance() 相反：这里只清灯，导航引导信息 / GPS 车速方位全部保留。
     * 直接改状态中心而不是走 update(c,"countdown","-1")，是因为 update 看到
     * countdown 会触发 rebaseLightLocked()，把基准设成 -1 后 tick 仍可能写回旧值。
     */
    public static void clearLight(Context c, String source) {
        String msg;
        synchronized (BridgeState.class) {
            values.put("light", "0");
            values.put("countdown", "-1");
            values.put("next", "-1");
            values.put("nextlight", "0");
            lightBaseCd = -1;
            lightBaseAt = 0;
            nextBaseCd = -1;
            nextBaseAt = 0;
            lastRebaseLight = -1;
            lastRebaseNextLight = -1;
            lastRxAt = System.currentTimeMillis();
            lastSource = source;
            msg = buildMsgLocked();   // tickLightLocked 见 lightBaseCd<0 会直接跳过
        }
        Sender.send(c.getApplicationContext(), msg);
        logFrame(c, msg, source);
    }

    /** @deprecated 用 {@link #clearGuidance(Context, String)}；保留别名避免外部调用点漏改。 */
    @Deprecated
    public static void clearNavi(Context c, String source) {
        clearGuidance(c, source);
    }

    /**
     * 板子刚上线 / 周期保底：把当前完整状态原样重发一帧。
     * 不改 lastRxAt / lastSource —— 只是把「已经知道的东西」再告诉板子一次。
     * 同时会按墙钟重算倒计时，让稀疏的 60073 之间板子上的读秒也会走。
     */
    public static void resend(Context c) {
        String msg;
        synchronized (BridgeState.class) {
            msg = buildMsgLocked();
        }
        Sender.send(c.getApplicationContext(), msg);
        logFrame(c, msg, "resend");
    }

    private static String buildMsgLocked() {
        tickLightLocked();
        String[] parts = new String[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) {
            String k = KEYS[i];
            String v;
            if ("amap".equals(k)) {
                // v3.20：按墙钟实时算（从不再读 values），心跳/重发每帧都是新鲜值
                v = String.valueOf(amapAgeSecLocked());
            } else {
                v = values.containsKey(k) ? values.get(k) : "";
            }
            parts[i] = isHex(k) ? Sender.kvHex(k, v) : Sender.kv(k, v);
        }
        return Sender.join(parts);
    }

    /** 已在 synchronized(BridgeState.class) 内时的 amap 值计算（amapAgeSec 会重入同一把锁）。 */
    private static int amapAgeSecLocked() {
        if (amapAt <= 0) return -1;
        long d = (System.currentTimeMillis() - amapAt) / 1000;
        if (d < 0) d = 0;
        return (int) d;
    }

    /**
     * 按墙钟逐秒递减【直行灯 + 左转灯】读秒，两者各自独立基准。
     * 归零后各自清灯，避免 60073 停发时板子永远卡在旧数字上。
     * v3.14：next 恢复为【左转灯】秒数（同一路口的另一方向，非下一路口），
     * 与直行分别递减、分别归零——实测两组秒数常不同（直行57/左转100）。
     */
    private static void tickLightLocked() {
        long now = System.currentTimeMillis();
        // 直行灯
        if (lightBaseCd >= 0 && lightBaseAt > 0) {
            int cur = lightBaseCd - (int) ((now - lightBaseAt) / 1000);
            if (cur <= 0) {
                values.put("light", "0");
                values.put("countdown", "-1");
                lightBaseCd = -1;
            } else {
                values.put("countdown", String.valueOf(cur));
            }
        }
        // 左转灯（独立基准；单灯帧无左转数据时 nextBaseCd=-1，直接跳过）
        if (nextBaseCd >= 0 && nextBaseAt > 0) {
            int cur = nextBaseCd - (int) ((now - nextBaseAt) / 1000);
            if (cur <= 0) {
                values.put("next", "-1");
                values.put("nextlight", "0");
                nextBaseCd = -1;
            } else {
                values.put("next", String.valueOf(cur));
            }
        }
    }

    /**
     * v3.18（12-07）：读秒回跳修复。
     *
     * 现象：骑行中 1 秒内出现 17→16→17 的抖动。
     * 根因：改包版高德的 60073 是事件式广播、同一个路口会重复/滞后发多帧，每帧带的是
     *       【绝对倒计时】。旧实现每次广播都无条件把基准 rebase 成该绝对值，于是
     *       "墙钟刚从 17 递减到 16、又来一帧滞后的 17" 就把数字拉回 17 → 肉眼回跳。
     *
     * 修复：单调保护 —— 当前灯还在走、且广播值与墙钟推算值接近（-2~+2s）时，
     *       判为重复/滞后帧，忽略本次 rebase，让墙钟继续递减，并把 values 恢复成墙钟值。
     *       只有「新灯（无基准）/ 换相（灯色变）/ 明显不同的新读数」才接受 rebase。
     *       这样读秒只减不增，彻底杜绝回跳，同时不误伤真实的换灯/换路口。
     */
    private static void rebaseLightLocked() {
        int newCd;
        try {
            newCd = Integer.parseInt(values.get("countdown"));
        } catch (Exception e) {
            lightBaseCd = -1;
            lightBaseAt = 0;
            return;
        }
        if (newCd < 0) {
            lightBaseCd = -1;
            lightBaseAt = 0;
            return;
        }
        long now = System.currentTimeMillis();
        int newLight = -1;
        try { newLight = Integer.parseInt(values.get("light")); } catch (Exception ignore) {}

        if (lightBaseCd >= 0 && lightBaseAt > 0 && newLight == lastRebaseLight) {
            int cur = lightBaseCd - (int) ((now - lightBaseAt) / 1000);
            int delta = newCd - cur;
            // 换灯兜底：旧灯快归零、新读数明显更大 = 新路口同色红灯，放行 rebase
            boolean newLightRound = (cur <= 3 && newCd >= 10);
            // 同色且广播值没有【明显更小】(>= cur-2) → 重复/滞后帧，
            // 忽略 rebase、保持墙钟递减。回跳(newCd>cur)全部落在这一支，被彻底挡掉。
            if (cur > 0 && delta >= -2 && !newLightRound) {
                values.put("countdown", String.valueOf(cur));
                return;
            }
        }
        lastRebaseLight = newLight;
        lightBaseCd = newCd;
        lightBaseAt = now;
    }

    /**
     * v3.16：供 CLEAR 误报判断。返回按墙钟 tick 后的当前直行剩余秒数，
     * 无灯返回 -1。必须在 synchronized 块内调用（这里自己加锁）。
     */
    public static synchronized int currentCountdown() {
        tickLightLocked();
        try {
            return Integer.parseInt(values.get("countdown"));
        } catch (Exception e) {
            return -1;
        }
    }

    /** v3.14：左转灯独立递减基准。v3.18：同样加回跳单调保护。 */
    private static void rebaseNextLocked() {
        int newCd;
        try {
            newCd = Integer.parseInt(values.get("next"));
        } catch (Exception e) {
            nextBaseCd = -1;
            nextBaseAt = 0;
            return;
        }
        if (newCd < 0) {
            nextBaseCd = -1;
            nextBaseAt = 0;
            return;
        }
        long now = System.currentTimeMillis();
        int newLight = -1;
        try { newLight = Integer.parseInt(values.get("nextlight")); } catch (Exception ignore) {}

        if (nextBaseCd >= 0 && nextBaseAt > 0 && newLight == lastRebaseNextLight) {
            int cur = nextBaseCd - (int) ((now - nextBaseAt) / 1000);
            int delta = newCd - cur;
            boolean newLightRound = (cur <= 3 && newCd >= 10);
            if (cur > 0 && delta >= -2 && !newLightRound) {
                values.put("next", String.valueOf(cur));
                return;
            }
        }
        lastRebaseNextLight = newLight;
        nextBaseCd = newCd;
        nextBaseAt = now;
    }

    /**
     * 读【实际会发给板子】的状态，供 AmapReceiver.diagnostic() 落盘。
     * v3.9 的 diagnostic 读的是 AmapReceiver 自己的独立快照，与状态中心
     * 不同步，才会出现「日志有 cd=32、板子却是 --」的误导。
     */
    public static synchronized String snapshot() {
        tickLightLocked();
        return "light=" + values.get("light")
                + " cd=" + values.get("countdown")
                + " next=" + values.get("next")
                + " mode=" + values.get("mode")
                + " speed=" + values.get("speed")
                // v3.20：R01 到目的地距离/用时 + R02 高德广播年龄
                + " rd=" + values.get("rdist")
                + " rt=" + values.get("rtime")
                + " amap=" + amapAgeSecLocked();
    }

    /** 每分钟落盘一条真实发出的 UDP 帧，骑完不用猜板子收到了什么。 */
    private static void logFrame(Context c, String msg, String src) {
        long now = System.currentTimeMillis();
        saveSnapshot(c);   // v3.19：每帧尝试存快照（内部 2 秒节流），供进程重建后恢复
        if (now - lastFrameLogAt > 60000) {
            lastFrameLogAt = now;
            CapsuleLog.note(c, "TX [" + src + "] " + msg);
        }
    }

    private static boolean isHex(String k) {
        for (String h : HEX_KEYS) if (h.equals(k)) return true;
        return false;
    }
}
