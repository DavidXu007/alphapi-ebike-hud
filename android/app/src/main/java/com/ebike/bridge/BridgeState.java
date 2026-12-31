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
    /** v3.18/v3.22：当前基准对应的灯色（相位）；-1 表示无活动相位。 */
    private static int lastRebaseLight = -1;
    private static int lastRebaseNextLight = -1;
    /** 实际发出帧的低频落盘节流（骑完能直接看板子到底收到了什么）。 */
    private static long lastFrameLogAt = 0;

    /**
     * v3.22（12-30 读秒 16→17→16→15 抖动 + 变灯横杠）：
     * 原单调保护只在「灯色相同」时生效，status 噪声/选组切换导致灯色翻转时
     * 下一帧滞后的大秒数被无条件接受 → 回跳。现在保护不再依赖灯色：
     *   同色：只认「明显变小(<=cur-3)」或「新一轮(cur<=3&&new>=10 或 new>=cur+10)」；
     *         其余（尤其变大）一律保持墙钟递减、并恢复旧灯色。
     *   异色：秒数与墙钟差 >=+5 或 <=-3 才认作真换相；差在 ±4 内判为颜色噪声，保旧相位。
     * 左转小字另有「隐藏宽限」：帧里没有左转组时只隐藏，基准保留 5 秒，
     * 避免下一帧左转回来时被当作新相位无条件接受（同样会回跳）。
     */
    private static final int LIGHT_STEP_UP_TOL = 5;      // 异色且秒数差在此范围内 → 颜色噪声
    private static final long NEXT_HIDE_GRACE_MS = 5000; // 左转组缺席时保留基准的宽限
    private static boolean nextHidden = false;
    private static long nextHiddenAt = 0;
    /** 最近一次「板子显示 --」的时刻（清灯/到期），用于算重新点亮慢了多久。 */
    private static long lastLightOffAt = 0;

    /** v3.22：诊断事件缓冲（由 update/resend 落盘），以及自动 TRACE 窗口。 */
    private static final StringBuilder evBuf = new StringBuilder();
    private static long traceUntil = 0;
    private static String lastTrace = "";
    private static final long TRACE_MS = 8000;
    /** v3.22：每分钟统计（由 AmapReceiver.diagnostic 读出并清零）。 */
    private static int stAccNew, stAccDown, stAccRound, stAccPhase, stBlkStale, stBlkColor, stExpire, stOnAfterOff;
    /** 快照/诊断展示用：最近一次 rebase 决策的短描述。 */
    private static volatile String lastDecision = "-";

    /**
     * v3.23（12-30 晚 实骑日志）：读秒仍会"加一下又减回去"——日志实证 19:07:26
     * 53→90（CD ROUND 立即采纳），4 秒后 87→52（CD DOWN），是另一盏灯/旧帧短暂
     * 闪进来造成的尖峰。v3.22 只要「同色且新值>=旧值+10」就立即当新一轮，太急。
     * 现在大跳变先作「候补」观察 ROUND_CONFIRM_MS：期间继续按旧基准递减；
     * 候补连续一致（帧秒数与候补推算差<=2）满 4 秒才正式切换（CD ROUND(确认)）；
     * 期间被别的秒数打断就作废（CD ROUND-REJECT），显示不再被拉上去再掉回来。
     */
    private static final long ROUND_CONFIRM_MS = 4000;
    private static final int ROUND_MATCH_TOL = 2;
    private static boolean roundPend = false;
    private static int roundPendCd = -1;
    private static int roundPendLight = -1;
    private static long roundPendAt = 0;
    private static int roundPendHits = 0;
    /** 左转小字独立候补（与直行同规则，共用同一统计）。 */
    private static boolean nxPend = false;
    private static int nxPendCd = -1;
    private static int nxPendLight = -1;
    private static long nxPendAt = 0;
    private static int nxPendHits = 0;
    /** v3.23 统计：候补发起/确认/作废、绿灯→黄灯推断次数。 */
    private static int stPendStart, stPendOk, stPendRej, stYellow;

    /**
     * v3.24（12-31 早 08:16 实骑日志）：异色「早换相」先当候补，下一帧一致才认。
     * 现象：绿灯还剩 7 秒时高德突然来一帧孤立的「红 30（左转+直行）」，旧逻辑按异色大跳变
     * 立即采纳（CD COLOR 2→1 7→30），板子挂了整段假的红 30；下一帧却是空列表 CLEAR，
     * 之后 51 秒没有 60073，直到 08:17:00 来「绿 63」才和屏幕一致（中间板子 -- 51 秒）。
     * 现在：旧相位还剩 >3 秒（且不是黄灯推演中）时颜色变了，不立即切，记作「换相候补」：
     *   - 显示继续按旧相位墙钟递减；
     *   - 后续帧同色、秒数按候补推算差<=ROUND_MATCH_TOL、且距首帧 >=PHASE_CONFIRM_MS → 确认真换相；
     *   - 期间来空列表 CLEAR / 旧颜色帧 / 对不上号的帧 → 候补作废；
     *   - 旧相位走到 0 仍未确认 → 候补丢弃，照旧走黄灯推演 / 到期清空。
     * 正常到点换相（旧值<=3 秒）与黄灯推演后的红灯帧仍立即采纳（日志仍为 CD COLOR）。
     */
    private static final long PHASE_CONFIRM_MS = 300;
    private static boolean phasePend = false;
    private static int phasePendLight = -1;
    private static int phasePendCd = -1;
    private static long phasePendAt = 0;
    private static int phasePendHits = 0;
    /** v3.24 统计：换相候补发起/确认/作废。 */
    private static int stPhaseStart, stPhaseOk, stPhaseRej;
    /** v3.22 日志里 CD BLOCK stale 在持续 +2 时会每帧刷屏，限到 5 秒/或 delta 变化才记。 */
    private static long lastBlkLogAt = 0;
    private static int lastBlkDelta = 999;

    /**
     * v3.23：绿灯归零后高德没有黄灯数据（wrapper 只发 0红/1绿，绿灭后 CLEAR，
     * 过几秒才来红），期间板子只能显示 "--"。板端 hud.py 本来就有黄灯态
     * （light=3 画黄色数字+黄色块），所以这里在绿灯墙钟归零时推演黄灯 3 秒
     * （board 显示黄 3→2→1），黄灯走完仍无数据再回到 "--"。
     */
    private static final int GREEN_YELLOW_SEC = 3;

    /**
     * v3.23（12-30 19:24 实骑 v3.22 日志）：绿灯归零→黄灯推演 3 秒走完后，高德常常
     * 几十秒都不给红灯帧（实证 19:12:39 CLEAR 后 84s 才来红 58/60；19:16:28 后 96s
     * 才来下一灯绿 15）。若此时车停着（speed<=5km/h），基本就是在路口等红灯：
     * 发 light=1(红)+countdown=-1 → 板端画红色色块 + 红色 "--"（红灯、秒数未到），
     * 比灰色 "--" 有信息量；一旦起步（speed>5）就退回灰色 "--"，避免过路口后
     * 还一直挂着红灯。骑行中（speed>5）仍保持旧行为：走完黄灯直接灰 "--"。
     */
    private static final int RED_WAIT_SPEED_KMH = 5;
    /** v3.23 统计：停车等红灯时进入「红--」占位的次数。 */
    private static int stRedWait;

    /**
     * v3.23：等待高德进入漫游/导航状态。收到第一帧 10001（TYPE 0/1/2）之前，
     * 发出去的帧统一清成「等待进入漫游状态」（speed/dir=-1，roadh=该文字，
     * 灯全清），板子显示 `-- km/h`、`--` 方位、`--` 灯 + 底部提示文字；
     * 不再把快照里的旧速度/方向/路名/灯当成真实数据展示。
     */
    private static final String WAIT_TEXT = "等待进入漫游状态";
    private static boolean waiting = true;
    private static int stWaitEnd;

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
        nextHidden = false;
        nextHiddenAt = 0;
        lastLightOffAt = 0;
        traceUntil = 0;
        lastTrace = "";
        evBuf.setLength(0);
        roundPend = false;
        roundPendCd = -1;
        roundPendLight = -1;
        roundPendAt = 0;
        roundPendHits = 0;
        nxPend = false;
        nxPendCd = -1;
        nxPendLight = -1;
        nxPendAt = 0;
        nxPendHits = 0;
        phasePend = false;
        phasePendLight = -1;
        phasePendCd = -1;
        phasePendAt = 0;
        phasePendHits = 0;
        lastBlkLogAt = 0;
        lastBlkDelta = 999;
        waiting = true;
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
            e.putBoolean("nextHidden", nextHidden);
            e.putLong("nextHiddenAt", nextHiddenAt);
            e.putLong("savedAt", now);
            e.apply();
        } catch (Exception ignore) {}
    }

    /**
     * v3.19 → v3.23：服务重建时的快照恢复。
     * v3.19 原本把上次的 speed/dir/roadh/light 一并恢复并补发，结果用户「刚启动 App、
     * 高德还没进漫游」时板子显示的是上次/陌生的速度、方位和路名（12-30 19:03 日志实证：
     * 快照补发了 speed=0 dir=180 road=西三环南路辅路，直到 19:03:35 第一帧 10001 才被覆盖）。
     * v3.23 起只续 amapAt（连接页第③步不因重启卡 15 秒），显示字段一律不恢复，
     * 统一进入「等待进入漫游状态」，收到实时 10001 后自然显示真数据。
     */
    static synchronized String restoreSnapshot(Context c) {
        try {
            SharedPreferences sp = c.getSharedPreferences(SNAP_PREFS, Context.MODE_PRIVATE);
            long savedAt = sp.getLong("savedAt", 0);
            if (savedAt <= 0 || System.currentTimeMillis() - savedAt > SNAP_MAX_AGE) return null;
            amapAt = sp.getLong("amapAt", 0);
            lastRxAt = savedAt;
            return "amap时刻已续(旧speed/dir/road/light不恢复)";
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
        flushEvents(c);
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
            String was = "light=" + values.get("light") + " cd=" + values.get("countdown")
                    + " next=" + values.get("next");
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
            nextHidden = false;
            nextHiddenAt = 0;
            roundPend = false;
            roundPendCd = -1;
            nxPend = false;
            nxPendCd = -1;
            // v3.24：清灯时换相候补一并作废（高德这次给的是空列表，不是新颜色）
            if (phasePend) {
                ev("CD PHASE-REJECT 因清灯作废 cand=" + phasePendLight + "/" + phasePendCd);
                stPhaseRej++;
            }
            phasePend = false;
            phasePendCd = -1;
            lastLightOffAt = System.currentTimeMillis();
            lastRxAt = System.currentTimeMillis();
            lastSource = source;
            ev("CD CLEAR (" + source + ") was[" + was + "] -> --");
            msg = buildMsgLocked();   // tickLightLocked 见 lightBaseCd<0 会直接跳过
        }
        Sender.send(c.getApplicationContext(), msg);
        logFrame(c, msg, source);
        flushEvents(c);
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
        flushEvents(c);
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
            } else if (waiting) {
                // v3.23：未收到高德 10001 前统一发「等待进入漫游状态」占位
                v = waitingValue(k);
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
     * v3.23：等待态下发给板子的字段（板端 v4.9 无需改动即可显示）：
     *   speed=-1 → 板子车速 "--"；dir=-1 → 方位 "--"；light=0/countdown=-1 → 灯 "--"；
     *   roadh="等待进入漫游状态" → 板子底部道路名一行显示这 8 个汉字（16px×8=128 宽，
     *   在 160 宽内）作为等待提示。
     */
    private static String waitingValue(String k) {
        if ("speed".equals(k)) return "-1";
        if ("dir".equals(k)) return "-1";
        if ("roadh".equals(k)) return WAIT_TEXT;
        if ("mode".equals(k)) return "0";
        if ("icon".equals(k)) return "-1";
        if ("turn".equals(k)) return "";
        if ("seg".equals(k)) return "";
        if ("nextroadh".equals(k)) return "";
        if ("limit".equals(k)) return "-1";
        if ("light".equals(k)) return "0";
        if ("countdown".equals(k)) return "-1";
        if ("next".equals(k)) return "-1";
        if ("nextlight".equals(k)) return "0";
        if ("rdist".equals(k)) return "-1";
        if ("rtime".equals(k)) return "-1";
        if ("eta".equals(k)) return "";
        return "";
    }

    /** v3.23：高德 10001（导航/漫游）到达 → 结束等待，恢复正常显示。 */
    public static synchronized void endWaiting(String why) {
        if (!waiting) return;
        waiting = false;
        stWaitEnd++;
        ev("WAIT 结束: " + why + " → 恢复正常显示");
    }

    /** v3.23：板子此刻处于「等待进入漫游状态」占位。 */
    public static synchronized boolean isWaiting() {
        return waiting;
    }

    // ===== v3.23（12-30 20:28 日志）：手机 GPS 旧点过滤 =====
    // 现象：装上后重启，室内「高德还在获取位置」，板子却显示 16→15 的虚拟速度 + 方位后卡住。
    // 根因①：高德 10001 TYPE=2 空路名帧结束了等待（AmapReceiver 已收紧）；
    // 根因②：手机 GPS 在室内会给出上次骑行的缓存点(getLastKnownLocation)/飘点（speed≈15km/h、方位 169），
    //        1Hz 回调不断覆盖高德给的 speed=0/dir=27。→ 旧点(>10s)、低精度(>100m)、等待态一律不用。
    public static final long GPS_MAX_AGE_MS = 10000;
    public static final float GPS_MAX_ACC_M = 100f;

    /** 纯函数（便于 JVM 测试）：返回 null=该 GPS 点可用；否则返回丢弃原因 old/inaccurate/waiting。 */
    public static String gpsRejectReason(long nowMs, long fixTimeMs, boolean hasAcc, float accM,
                                         boolean waitingNow) {
        long age = nowMs - fixTimeMs;
        if (age < 0 || age > GPS_MAX_AGE_MS) return "old";
        if (hasAcc && accM > GPS_MAX_ACC_M) return "inaccurate";
        if (waitingNow) return "waiting";
        return null;
    }

    /** v3.23：正处在绿灯归零后的黄灯推断 3 秒内（此期间 CLEAR 不清灯）。 */
    public static synchronized boolean isYellowInferring() {
        tickLightLocked();
        return lastRebaseLight == 3 && lightBaseCd > 0 && lightBaseAt > 0;
    }

    /** v3.23：正处在「红灯--」占位（停车等灯、红灯秒数未到；此期间 CLEAR 不清灯）。 */
    public static synchronized boolean isRedWaiting() {
        tickLightLocked();
        return lastRebaseLight == 1 && lightBaseCd < 0 && "1".equals(values.get("light"));
    }

    /**
     * v3.24：高德发来空列表 CLEAR（含被守卫挡下的误报）→ 说明它此刻并没有在给新颜色，
     * 换相候补直接作废（下一帧真换了颜色会重新发起候补）。
     */
    public static synchronized void rejectPhasePending(String why) {
        if (!phasePend) return;
        ev("CD PHASE-REJECT cand=" + phasePendLight + "/" + phasePendCd + " 因" + why + "作废");
        phasePend = false;
        phasePendCd = -1;
        stPhaseRej++;
        lastDecision = "phase-rej " + why;
    }

    /** v3.23：车速<=5km/h 视为停车等灯（speed 未知/-1 一律按不在停车处理）。 */
    private static boolean stoppedLocked() {
        try {
            int sp = Integer.parseInt(values.get("speed"));
            return sp >= 0 && sp <= RED_WAIT_SPEED_KMH;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 按墙钟逐秒递减【直行灯 + 左转灯】读秒，两者各自独立基准。
     * 归零后各自清灯，避免 60073 停发时板子永远卡在旧数字上。
     * v3.14：next 恢复为【左转灯】秒数（同一路口的另一方向，非下一路口），
     * 与直行分别递减、分别归零——实测两组秒数常不同（直行57/左转100）。
     * v3.22：左转「隐藏宽限」：帧里没有左转组时仅隐藏 5 秒，基准不立刻清；
     *        到期清基准时同时复位相位灯色，方便下一轮当新相位接受。
     */
    private static void tickLightLocked() {
        long now = System.currentTimeMillis();
        // v3.23：红-- 占位只在停车等灯时成立；一旦起步就退回灰 --（可能已过路口）
        if (lastRebaseLight == 1 && lightBaseCd < 0 && lightBaseAt == 0
                && "1".equals(values.get("light"))) {
            if (!stoppedLocked()) {
                values.put("light", "0");
                values.put("countdown", "-1");
                lastRebaseLight = -1;
                lastDecision = "redwait-end";
                ev("CD RED-WAIT 起步 -> --(speed=" + values.get("speed") + ")");
            }
        }
        // 直行灯
        if (lightBaseCd >= 0 && lightBaseAt > 0) {
            int cur = lightBaseCd - (int) ((now - lightBaseAt) / 1000);
            if (cur <= 0) {
                // v3.24：旧相位到期仍未确认的异色换相候补 → 丢弃（不采纳）
                if (phasePend) {
                    ev("CD PHASE-REJECT cand=" + phasePendLight + "/" + phasePendCd + " 旧相位到期未确认");
                    stPhaseRej++;
                    phasePend = false;
                    phasePendCd = -1;
                }
                int pendRem = -1;
                if (roundPend && roundPendLight == lastRebaseLight) {
                    pendRem = roundPendCd - (int) ((now - roundPendAt) / 1000);
                }
                if (pendRem > 0) {
                    // v3.23：候补观察期内旧基准先到期、期间又没有反驳帧 → 到期采纳候补值。
                    // 否则「加了不回落」的新相位（19:08:16 9→74、19:09:16 14→114 实证：
                    // 之后同组秒数一直连续递减）会被当成尖峰丢掉，板子长时间 --。
                    lastRebaseLight = roundPendLight;
                    lightBaseCd = pendRem;
                    lightBaseAt = now;
                    values.put("light", String.valueOf(lastRebaseLight));
                    values.put("countdown", String.valueOf(pendRem));
                    lastLightOffAt = 0;
                    stAccRound++;
                    stPendOk++;
                    ev("CD ROUND(到期采纳) light=" + lastRebaseLight + " rem=" + pendRem
                            + " 候补" + ((now - roundPendAt) / 1000) + "s");
                    startTrace(now);
                    lastDecision = "round-expire rem" + pendRem;
                } else if (lastRebaseLight == 2) {
                    // v3.23：绿灯走到 0 → 高德不给黄灯帧（绿灭后 CLEAR，几秒后才来红），
                    // 板子 v4.9 本身支持 light=3 黄灯显示，这里推演 3 秒黄灯 3→2→1。
                    values.put("light", "3");
                    values.put("countdown", String.valueOf(GREEN_YELLOW_SEC));
                    lightBaseCd = GREEN_YELLOW_SEC;
                    lightBaseAt = now;
                    lastRebaseLight = 3;
                    lastLightOffAt = 0;
                    stYellow++;
                    ev("CD GREEN→YELLOW(推断" + GREEN_YELLOW_SEC + "s，高德无黄灯帧)");
                } else if (lastRebaseLight == 3 && stoppedLocked()) {
                    // v3.23：黄灯走完仍无红灯帧，且车停着（多半在路口等红灯）→
                    // 发 light=1(红)+countdown=-1：板端画红色色块 + 红色 "--"（红灯、秒数未到）。
                    values.put("light", "1");
                    values.put("countdown", "-1");
                    lightBaseCd = -1;
                    lightBaseAt = 0;
                    lastRebaseLight = 1;
                    lastLightOffAt = now;
                    stRedWait++;
                    lastDecision = "redwait";
                    ev("CD YELLOW EXPIRE -> 红--(停车等灯，高德红灯秒数未到)");
                } else {
                    boolean wasYellow = (lastRebaseLight == 3);
                    values.put("light", "0");
                    values.put("countdown", "-1");
                    lightBaseCd = -1;
                    lightBaseAt = 0;
                    lastRebaseLight = -1;
                    lastLightOffAt = now;
                    stExpire++;
                    ev(wasYellow ? "CD YELLOW EXPIRE -> --" : "CD EXPIRE wall=0 -> --");
                }
                roundPend = false;
                roundPendCd = -1;
            } else {
                values.put("countdown", String.valueOf(cur));
            }
        }
        // 左转灯（独立基准）
        if (nextHidden) {
            if (nextHiddenAt <= 0 || now - nextHiddenAt > NEXT_HIDE_GRACE_MS) {
                nextHidden = false;
                nextHiddenAt = 0;
                nextBaseCd = -1;
                nextBaseAt = 0;
                lastRebaseNextLight = -1;
                nxPend = false;
            }
        } else if (nextBaseCd >= 0 && nextBaseAt > 0) {
            int cur = nextBaseCd - (int) ((now - nextBaseAt) / 1000);
            if (cur <= 0) {
                int pendRem = -1;
                if (nxPend && nxPendLight == lastRebaseNextLight) {
                    pendRem = nxPendCd - (int) ((now - nxPendAt) / 1000);
                }
                if (pendRem > 0) {
                    // v3.23：左转小字同样「到期采纳候补」（规则同直行）
                    lastRebaseNextLight = nxPendLight;
                    nextBaseCd = pendRem;
                    nextBaseAt = now;
                    values.put("next", String.valueOf(pendRem));
                    values.put("nextlight", String.valueOf(lastRebaseNextLight));
                    ev("CD NEXT ROUND(到期采纳) light=" + lastRebaseNextLight + " rem=" + pendRem);
                } else {
                    values.put("next", "-1");
                    values.put("nextlight", "0");
                    nextBaseCd = -1;
                    nextBaseAt = 0;
                    lastRebaseNextLight = -1;
                }
                nxPend = false;
                nxPendCd = -1;
            } else {
                values.put("next", String.valueOf(cur));
            }
        }
        traceTickLocked(now);
    }

    /** 追加一条诊断事件（下一次 update/resend 落盘）。 */
    private static void ev(String s) {
        if (evBuf.length() > 12000) evBuf.setLength(0);
        evBuf.append(s).append('\n');
    }

    /** v3.22：把事件缓冲逐行写进采集日志（调用方不在 synchronized 内）。 */
    private static void flushEvents(Context c) {
        String s;
        synchronized (BridgeState.class) {
            if (evBuf.length() == 0) return;
            s = evBuf.toString();
            evBuf.setLength(0);
        }
        int start = 0;
        while (start < s.length()) {
            int nl = s.indexOf('\n', start);
            if (nl < 0) nl = s.length();
            if (nl > start) CapsuleLog.note(c, s.substring(start, nl));
            start = nl + 1;
        }
    }

    /** v3.22：进入 8 秒 TRACE 窗口，逐秒记录实际显示值，用来回看抖动序列。 */
    private static void startTrace(long now) {
        traceUntil = now + TRACE_MS;
        lastTrace = "";
    }

    /** v3.22：供 AmapReceiver 在收到灯色跳变/回跳帧时触发 TRACE。 */
    public static synchronized void traceStart() {
        startTrace(System.currentTimeMillis());
    }

    private static void traceTickLocked(long now) {
        if (traceUntil <= 0) return;
        if (now > traceUntil) {
            traceUntil = 0;
            lastTrace = "";
            return;
        }
        String t = "TR light=" + values.get("light") + " cd=" + values.get("countdown")
                + " nx=" + values.get("next") + "/" + values.get("nextlight");
        if (!t.equals(lastTrace)) {
            lastTrace = t;
            ev(t);
        }
    }

    /**
     * v3.22：直行灯读秒基准裁决（取代 v3.18 只在同色时生效的单调保护）。
     * 返回：无。任何「拒绝」都会把 values 恢复成当前墙钟值 + 旧灯色，
     * 保证板子收到的数字只会随时间递减（真换相/新一轮/下一路口除外）。
     */
    private static void rebaseLightLocked() {
        int newCd;
        try {
            newCd = Integer.parseInt(values.get("countdown"));
        } catch (Exception e) {
            lightBaseCd = -1;
            lightBaseAt = 0;
            lastRebaseLight = -1;
            return;
        }
        if (newCd < 0) {
            lightBaseCd = -1;
            lightBaseAt = 0;
            lastRebaseLight = -1;
            return;
        }
        long now = System.currentTimeMillis();
        int newLight = -1;
        try { newLight = Integer.parseInt(values.get("light")); } catch (Exception ignore) {}

        // 1) 没有活动基准（首帧 / 刚被 CLEAR / 上轮已到期）→ 直接作为新相位
        if (lightBaseCd < 0 || lightBaseAt <= 0) {
            boolean wasOff = lastLightOffAt > 0;
            long gap = wasOff ? (now - lastLightOffAt) / 1000 : -1;
            lastRebaseLight = newLight;
            lightBaseCd = newCd;
            lightBaseAt = now;
            lastLightOffAt = 0;
            stAccNew++;
            if (wasOff) {
                stOnAfterOff++;
                ev("CD ON light=" + newLight + " cd=" + newCd + " after_--=" + gap + "s");
                startTrace(now);
            }
            lastDecision = "new l" + newLight + " cd" + newCd;
            return;
        }
        int cur = lightBaseCd - (int) ((now - lightBaseAt) / 1000);
        // 2) 墙钟已到期 → 视作无灯，本帧是新相位/新一轮
        if (cur <= 0) {
            int old = lastRebaseLight;
            roundPend = false;
            roundPendCd = -1;
            lastRebaseLight = newLight;
            lightBaseCd = newCd;
            lightBaseAt = now;
            stExpire++;
            ev("CD PHASE(expired) old=" + old + " newlight=" + newLight + " cd=" + newCd);
            startTrace(now);
            lastDecision = "phase-expired " + old + "→" + newLight + " cd" + newCd;
            return;
        }
        int delta = newCd - cur;
        // 2.4) v3.24：异色早换相候补 —— 观察中；来帧与候补一致（同色、秒数对得上、间隔够）才确认为真换相
        if (phasePend) {
            int expect = phasePendCd - (int) ((now - phasePendAt) / 1000);
            boolean sameColor = (newLight == phasePendLight);
            boolean match = sameColor && Math.abs(newCd - expect) <= ROUND_MATCH_TOL;
            if (match && now - phasePendAt >= PHASE_CONFIRM_MS) {
                phasePendHits++;
                int oldLight = lastRebaseLight;
                phasePend = false;
                lastRebaseLight = newLight;
                lightBaseCd = newCd;
                lightBaseAt = now;
                values.put("countdown", String.valueOf(newCd));
                values.put("light", String.valueOf(newLight));
                stAccPhase++;
                stPhaseOk++;
                ev("CD PHASE(确认) light " + oldLight + "→" + newLight + " " + cur + "→" + newCd
                        + " 观察" + (now - phasePendAt) + "ms/" + phasePendHits + "帧");
                startTrace(now);
                lastDecision = "phase-ok " + oldLight + "→" + newLight + " " + cur + "→" + newCd;
                return;
            }
            if (match) {
                // 同色且秒数对得上，但距首帧太近（同一次刷新的连发帧）→ 继续等，显示保持旧相位
                phasePendHits++;
                values.put("countdown", String.valueOf(cur));
                values.put("light", String.valueOf(lastRebaseLight));
                lastDecision = "phase-pend-wait " + phasePendLight + " " + phasePendCd;
                return;
            }
            // 对不上号（旧颜色继续 / 别的颜色 / 别的秒数）→ 候补作废，本帧按现有规则继续处理
            ev("CD PHASE-REJECT light=" + newLight + " cand=" + phasePendLight + "/" + phasePendCd
                    + " frame=" + newCd + " 观察" + (now - phasePendAt) + "ms");
            stPhaseRej++;
            phasePend = false;
            phasePendCd = -1;
            startTrace(now);
        }
        // 2.5) v3.23：大跳变候补观察（先不跳，4 秒稳定才正式切换）
        if (roundPend) {
            int expect = roundPendCd - (int) ((now - roundPendAt) / 1000);
            if (newLight == roundPendLight && Math.abs(newCd - expect) <= ROUND_MATCH_TOL) {
                roundPendHits++;
                if (now - roundPendAt >= ROUND_CONFIRM_MS && roundPendHits >= 2) {
                    int oldCur = cur;
                    roundPend = false;
                    lastRebaseLight = newLight;
                    lightBaseCd = newCd;
                    lightBaseAt = now;
                    values.put("countdown", String.valueOf(newCd));
                    values.put("light", String.valueOf(newLight));
                    stAccRound++;
                    stPendOk++;
                    ev("CD ROUND(确认) light=" + newLight + " " + oldCur + "→" + newCd
                            + " 候补" + ((now - roundPendAt) / 1000) + "s/" + roundPendHits + "帧");
                    startTrace(now);
                    lastDecision = "round-ok " + oldCur + "→" + newCd;
                    return;
                }
                // 观察期内保持旧值继续按墙钟递减
                values.put("countdown", String.valueOf(cur));
                values.put("light", String.valueOf(lastRebaseLight));
                lastDecision = "pend " + roundPendCd + " cur" + cur;
                return;
            }
            // 被别的秒数/颜色打断 → 候补作废，继续按旧基准处理本帧
            ev("CD ROUND-REJECT light=" + newLight + " cand=" + roundPendCd + " frame=" + newCd
                    + " 候补仅" + (now - roundPendAt) + "ms");
            stPendRej++;
            roundPend = false;
            roundPendCd = -1;
            startTrace(now);
        }
        // 3) 同色：单调保护 + 大跳变先候补
        if (newLight == lastRebaseLight) {
            boolean newRound = (cur <= 3 && newCd >= 10) || newCd >= cur + 10;
            if (newRound) {
                roundPend = true;
                roundPendCd = newCd;
                roundPendLight = newLight;
                roundPendAt = now;
                roundPendHits = 1;
                values.put("countdown", String.valueOf(cur));
                values.put("light", String.valueOf(lastRebaseLight));
                stPendStart++;
                ev("CD ROUND-PEND light=" + newLight + " " + cur + "→" + newCd
                        + " (候补" + ROUND_CONFIRM_MS + "ms，先不跳)");
                startTrace(now);
                lastDecision = "pend-start " + cur + "→" + newCd;
                return;
            }
            if (delta >= -2) {
                // 重复 / 滞后 / 回跳帧：保持墙钟递减，并恢复旧色
                values.put("countdown", String.valueOf(cur));
                values.put("light", String.valueOf(lastRebaseLight));
                stBlkStale++;
                lastDecision = "blk-stale f" + newCd + " cur" + cur;
                if (delta >= 1 && (delta != lastBlkDelta || now - lastBlkLogAt > 5000)) {
                    lastBlkDelta = delta;
                    lastBlkLogAt = now;
                    ev("CD BLOCK stale light=" + newLight + " frame_cd=" + newCd
                            + " cur=" + cur + " (+" + delta + " blocked)");
                    if (delta >= 2) startTrace(now);
                }
                return;
            }
            lastRebaseLight = newLight;
            lightBaseCd = newCd;
            lightBaseAt = now;
            stAccDown++;
            ev("CD DOWN light=" + newLight + " " + cur + "→" + newCd);
            lastDecision = "down " + cur + "→" + newCd;
            return;
        }
        // 4) 异色：秒数明显变化才认作真换相；差在 ±4 内判为颜色噪声/重复帧
        if (delta >= LIGHT_STEP_UP_TOL || delta <= -3) {
            int old = lastRebaseLight;
            // v3.24：早换相（旧相位还剩 >3 秒，且不是黄灯推演中）不立即切，先当换相候补
            if (cur > 3 && old != 3) {
                phasePend = true;
                phasePendLight = newLight;
                phasePendCd = newCd;
                phasePendAt = now;
                phasePendHits = 1;
                values.put("countdown", String.valueOf(cur));
                values.put("light", String.valueOf(old));
                stPhaseStart++;
                ev("CD PHASE-PEND light " + old + "→" + newLight + " " + cur + "→" + newCd
                        + " (早换相先不跳，等下一帧一致; " + PHASE_CONFIRM_MS + "ms)");
                startTrace(now);
                lastDecision = "phase-pend " + old + "→" + newLight + " " + cur + "→" + newCd;
                return;
            }
            lastRebaseLight = newLight;
            lightBaseCd = newCd;
            lightBaseAt = now;
            stAccPhase++;
            ev("CD COLOR light " + old + "→" + newLight + " " + cur + "→" + newCd);
            startTrace(now);
            lastDecision = "color " + old + "→" + newLight + " " + cur + "→" + newCd;
            return;
        }
        values.put("countdown", String.valueOf(cur));
        values.put("light", String.valueOf(lastRebaseLight));
        stBlkColor++;
        lastDecision = "blk-color l" + newLight + " f" + newCd + " cur" + cur;
        ev("CD BLOCK color light=" + newLight + " frame_cd=" + newCd
                + " cur=" + cur + " old_light=" + lastRebaseLight);
        startTrace(now);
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

    /**
     * v3.14：左转灯独立递减基准。v3.18 加回跳保护；v3.22：
     *   - 与直行同一套裁决规则（异色噪声保护等）；
     *   - 本帧无左转组(next=-1)时只隐藏、基准保留 5 秒：下一帧左转回来仍按墙钟
     *     继续递减比较，不会因为基准被清而把小字拉回更大的旧值。
     */
    private static void rebaseNextLocked() {
        int newCd;
        try {
            newCd = Integer.parseInt(values.get("next"));
        } catch (Exception e) {
            nextBaseCd = -1;
            nextBaseAt = 0;
            lastRebaseNextLight = -1;
            return;
        }
        long now = System.currentTimeMillis();
        if (newCd < 0) {
            // 本帧没有左转组：先隐藏
            values.put("next", "-1");
            values.put("nextlight", "0");
            nxPend = false;
            nxPendCd = -1;
            if (nextBaseCd >= 0 && nextBaseAt > 0) {
                if (!nextHidden) {
                    nextHidden = true;
                    nextHiddenAt = now;
                }
            } else {
                nextBaseCd = -1;
                nextBaseAt = 0;
                lastRebaseNextLight = -1;
            }
            return;
        }
        int newLight = -1;
        try { newLight = Integer.parseInt(values.get("nextlight")); } catch (Exception ignore) {}
        if (nextHidden) {
            nextHidden = false;
            if (nextHiddenAt <= 0 || now - nextHiddenAt > NEXT_HIDE_GRACE_MS) {
                // 超过宽限：基准作废，按新相位接受
                nextBaseCd = -1;
                nextBaseAt = 0;
                lastRebaseNextLight = -1;
            }
            nextHiddenAt = 0;
        }
        // 1) 无基准 → 接受
        if (nextBaseCd < 0 || nextBaseAt <= 0) {
            lastRebaseNextLight = newLight;
            nextBaseCd = newCd;
            nextBaseAt = now;
            return;
        }
        int cur = nextBaseCd - (int) ((now - nextBaseAt) / 1000);
        // 2) 到期 → 新相位
        if (cur <= 0) {
            lastRebaseNextLight = newLight;
            nextBaseCd = newCd;
            nextBaseAt = now;
            nxPend = false;
            return;
        }
        int delta = newCd - cur;
        // 2.5) v3.23：左转小字同样「大跳变候补确认」，避免一闪而过的另一组秒数把小字拉上去
        if (nxPend) {
            int expect = nxPendCd - (int) ((now - nxPendAt) / 1000);
            if (newLight == nxPendLight && Math.abs(newCd - expect) <= ROUND_MATCH_TOL) {
                nxPendHits++;
                if (now - nxPendAt >= ROUND_CONFIRM_MS && nxPendHits >= 2) {
                    int oldCur = cur;
                    nxPend = false;
                    lastRebaseNextLight = newLight;
                    nextBaseCd = newCd;
                    nextBaseAt = now;
                    values.put("next", String.valueOf(newCd));
                    values.put("nextlight", String.valueOf(newLight));
                    ev("CD NEXT ROUND(确认) light=" + newLight + " " + oldCur + "→" + newCd
                            + " 候补" + ((now - nxPendAt) / 1000) + "s");
                    return;
                }
                values.put("next", String.valueOf(cur));
                values.put("nextlight", String.valueOf(lastRebaseNextLight));
                return;
            }
            ev("CD NEXT ROUND-REJECT light=" + newLight + " cand=" + nxPendCd + " frame=" + newCd
                    + " 候补仅" + (now - nxPendAt) + "ms");
            nxPend = false;
            nxPendCd = -1;
        }
        // 3) 同色
        if (newLight == lastRebaseNextLight) {
            boolean newRound = (cur <= 3 && newCd >= 10) || newCd >= cur + 10;
            if (newRound) {
                nxPend = true;
                nxPendCd = newCd;
                nxPendLight = newLight;
                nxPendAt = now;
                nxPendHits = 1;
                values.put("next", String.valueOf(cur));
                values.put("nextlight", String.valueOf(lastRebaseNextLight));
                ev("CD NEXT ROUND-PEND light=" + newLight + " " + cur + "→" + newCd
                        + " (候补" + ROUND_CONFIRM_MS + "ms)");
                return;
            }
            if (delta >= -2) {
                values.put("next", String.valueOf(cur));
                values.put("nextlight", String.valueOf(lastRebaseNextLight));
                return;
            }
            lastRebaseNextLight = newLight;
            nextBaseCd = newCd;
            nextBaseAt = now;
            return;
        }
        // 4) 异色：明显变化才认
        if (delta >= LIGHT_STEP_UP_TOL || delta <= -3) {
            int old = lastRebaseNextLight;
            // 左转小字按 v3.23 约定照实立即显示，不做早换相候补
            lastRebaseNextLight = newLight;
            nextBaseCd = newCd;
            nextBaseAt = now;
            if (delta >= LIGHT_STEP_UP_TOL) {
                ev("CD NEXT COLOR " + old + "→" + newLight + " " + cur + "→" + newCd);
            }
            return;
        }
        values.put("next", String.valueOf(cur));
        values.put("nextlight", String.valueOf(lastRebaseNextLight));
    }

    /**
     * v3.22：灯读秒裁决统计（每分钟由 AmapReceiver.diagnostic 落盘并清零），
     * 以及当前基准状态。用于分析「回跳/横杠」：blkStale/blkColor 有值说明
     * 保护正在挡滞后帧；accColor/round 多说明真实换相/新路口频繁。
     */
    public static synchronized String lightStatAndReset() {
        long now = System.currentTimeMillis();
        String base = (lightBaseCd >= 0 && lightBaseAt > 0)
                ? ("base=" + lightBaseCd + "@" + ((now - lightBaseAt) / 1000) + "s") : "base=-";
        String nb;
        if (nextHidden) nb = "nxHidden=" + ((now - nextHiddenAt) / 1000) + "s";
        else if (nextBaseCd >= 0 && nextBaseAt > 0) nb = "nxBase=" + nextBaseCd + "@" + ((now - nextBaseAt) / 1000) + "s";
        else nb = "nxBase=-";
        String s = "accNew=" + stAccNew + " accOn=" + stOnAfterOff + " accDown=" + stAccDown
                + " accRound=" + stAccRound + " accColor=" + stAccPhase
                + " blkStale=" + stBlkStale + " blkColor=" + stBlkColor + " exp=" + stExpire
                // v3.23：大跳变候补发起/确认/作废、绿→黄推断次数、等待态结束次数
                + " pendStart=" + stPendStart + " pendOk=" + stPendOk + " pendRej=" + stPendRej
                + " yellow=" + stYellow + " waitEnd=" + stWaitEnd
                + " redWait=" + stRedWait
                // v3.24：异色早换相候补 发起/确认/作废
                + " phaseStart=" + stPhaseStart + " phaseOk=" + stPhaseOk + " phaseRej=" + stPhaseRej
                + " " + base + " " + nb + " last=[" + lastDecision + "]";
        stAccNew = 0; stOnAfterOff = 0; stAccDown = 0; stAccRound = 0;
        stAccPhase = 0; stBlkStale = 0; stBlkColor = 0; stExpire = 0;
        stPendStart = 0; stPendOk = 0; stPendRej = 0; stYellow = 0; stWaitEnd = 0; stRedWait = 0;
        stPhaseStart = 0; stPhaseOk = 0; stPhaseRej = 0;
        return s;
    }

    /**
     * 读【实际会发给板子】的状态，供 AmapReceiver.diagnostic() 落盘。
     * v3.9 的 diagnostic 读的是 AmapReceiver 自己的独立快照，与状态中心
     * 不同步，才会出现「日志有 cd=32、板子却是 --」的误导。
     */
    public static synchronized String snapshot() {
        tickLightLocked();
        // v3.23：等待态下实际发给板子的是占位值（见 waitingValue），这里也按实际发值报，避免误读
        String light = waiting ? waitingValue("light") : values.get("light");
        String cd = waiting ? waitingValue("countdown") : values.get("countdown");
        String nx = waiting ? waitingValue("next") : values.get("next");
        String mode = waiting ? waitingValue("mode") : values.get("mode");
        String speed = waiting ? waitingValue("speed") : values.get("speed");
        String rd = waiting ? waitingValue("rdist") : values.get("rdist");
        String rt = waiting ? waitingValue("rtime") : values.get("rtime");
        return "light=" + light
                + " cd=" + cd
                + " next=" + nx
                + " mode=" + mode
                + " speed=" + speed
                // v3.20：R01 到目的地距离/用时 + R02 高德广播年龄
                + " rd=" + rd
                + " rt=" + rt
                + " amap=" + amapAgeSecLocked()
                // v3.23：wait=1 板子当前显示「等待进入漫游状态」占位；pend=候补观察中
                + " wait=" + (waiting ? 1 : 0)
                + (roundPend ? " pend=1" : "")
                + (phasePend ? " phPend=1" : "");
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
