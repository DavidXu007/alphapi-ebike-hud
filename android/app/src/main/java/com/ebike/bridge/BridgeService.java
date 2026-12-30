package com.ebike.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * 前台服务：动态注册高德广播接收器 + 保活。
 *
 * vivo / OriginOS 会把「纯后台」进程冻结（BroadcastProcessQueue INFINITE_DEFER，
 * reason: "Background execution not allowed"），导致高德广播永远不投递、
 * 板子一直停在待机画面。实测仅靠前台服务 + 电池白名单不够。
 *
 * 三重保活（缺一不可，参考 Navi-Link 悬浮窗能稳定收广播的原理）：
 *   1. PARTIAL_WAKE_LOCK —— 阻止 CPU 休眠 / freezer 冻结进程
 *   2. 1x1 常驻悬浮窗   —— 让进程保持「可见窗口」优先级，vivo 不冻结
 *   3. 5 秒心跳         —— 长时间无广播时主动 RECV 查询高德 + 重注册接收器
 */
public class BridgeService extends Service {
    private static final String TAG = "EbikeBridge";
    private static final String CHANNEL_ID = "ebike_bridge_ch";
    private static final int NOTIFY_ID = 1001;
    // 2 秒：既是保活自愈检查周期，也是「无条件重发当前状态」的保底周期。
    // 板子任何时刻开机 / Wi-Fi 重连 / HELLO 丢包，最迟 2 秒内必收到一帧。
    // v3.15：2000 -> 1000。户外 GPS 每秒回调补帧时两种间隔观感相同；
    // 但室内无有效定位、高德也不广播时，2 秒心跳会让板子读秒每 2 秒才跳一次。
    // 改成 1 秒后无数据源也逐秒走，帧约百字节，耗电/流量可忽略。
    private static final long HEARTBEAT_MS = 1000;
    private static final long STALE_MS = 20000;
    private static final long QUERY_MS = 30000;   // 查询/重注册节流，避免高频广播被系统反制
    private long lastGpsNoteAt = 0;               // v3.23：GPS 接受/忽略日志节流
    private long lastQueryAt = 0;
    private long lastPollAt = 0;      // 通知主动扫描节流（骑行抓 capsule 字段用）
    private long lastStatAt = 0;      // 车机版广播通道快照落盘节流

    private AmapReceiver receiver;
    private boolean registered = false;
    private PowerManager.WakeLock wakeLock;
    private WindowManager windowManager;
    private View overlayView;
    private Handler handler;
    private Runnable heartbeat;
    private LocationManager locationManager;
    private LocationListener gpsListener;

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundNotification();
        registerDynamically();
        Sender.startDiscovery(this);   // 板子 IP 自动发现（热点重新分配 IP 也能跟上）
        acquireWakeLock();
        addKeepAliveOverlay();
        startGps();                    // 数据源 C：真实车速 + 东南西北方位
        startHeartbeat();
        Log.i(TAG, "BridgeService started (wakelock=" + (wakeLock != null && wakeLock.isHeld())
                + " overlay=" + (overlayView != null) + " heartbeat=on)");
        // v3.19 → v3.23：服务重建时从快照只续高德时刻（连接页第③步不卡），
        // 旧 speed/dir/roadh/light 一律不恢复；未收到高德 10001 前板子显示
        // 「等待进入漫游状态」占位，收到后自动恢复正常显示。
        String restored = BridgeState.restoreSnapshot(this);
        if (restored != null) {
            BridgeState.resend(this);
            CapsuleLog.note(this, "服务启动 pid=" + android.os.Process.myPid()
                    + "；快照仅续高德时刻并补发一帧，旧速度/方向/路名/灯不恢复 (" + restored + ")");
        } else {
            CapsuleLog.note(this, "服务启动 pid=" + android.os.Process.myPid()
                    + "；无有效快照，从等待态开始；采集文件=" + CapsuleLog.path(this));
        }
    }

    // ---------- 4. GPS：车速与方位 ----------
    // 高德通知里没有车速/方位，用手机 GPS 自己算：getSpeed() m/s -> km/h，
    // getBearing() 即正北 0 顺时针的方位角，与板端 dir_label() 约定一致。
    private void startGps() {
        try {
            if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "GPS permission NOT granted - 请在 App 里授权定位");
                return;
            }
            locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (locationManager == null) return;
            gpsListener = new LocationListener() {
                @Override
                public void onLocationChanged(Location loc) {
                    if (loc == null) return;
                    String speed = "-1";
                    String dir = "-1";
                    if (loc.hasSpeed()) {
                        int kmh = Math.round(loc.getSpeed() * 3.6f);
                        if (kmh >= 0) speed = String.valueOf(kmh);
                    }
                    if (loc.hasBearing()) {
                        int bear = Math.round(loc.getBearing()) % 360;
                        if (bear >= 0) dir = String.valueOf(bear);
                    }
                    // v3.23：室内旧点/低精度点/等待期间一律不用（20:28 日志里的 15km/h 虚拟速度）
                    long nowMs = System.currentTimeMillis();
                    long age = nowMs - loc.getTime();
                    boolean hasAcc = loc.hasAccuracy();
                    float acc = hasAcc ? loc.getAccuracy() : 0f;
                    boolean waiting = BridgeState.isWaiting();
                    String reject = BridgeState.gpsRejectReason(nowMs, loc.getTime(), hasAcc, acc, waiting);
                    boolean haveVal = !"-1".equals(speed) || !"-1".equals(dir);
                    if (reject != null || !haveVal) {
                        if (nowMs - lastGpsNoteAt > 30000) {
                            lastGpsNoteAt = nowMs;
                            CapsuleLog.note(BridgeService.this, "GPS 忽略 why=" + (reject != null ? reject : "no-value")
                                    + " age=" + (age / 1000) + "s acc=" + (hasAcc ? String.valueOf((int) acc) : "?")
                                    + "m speed=" + speed + " dir=" + dir + " wait=" + (waiting ? 1 : 0));
                        }
                        return;
                    }
                    if (nowMs - lastGpsNoteAt > 15000) {
                        lastGpsNoteAt = nowMs;
                        CapsuleLog.note(BridgeService.this, "GPS 更新 age=" + (age / 1000) + "s acc="
                                + (hasAcc ? String.valueOf((int) acc) : "?") + "m speed=" + speed + " dir=" + dir);
                    }
                    BridgeState.update(BridgeService.this, "gps", "speed", speed, "dir", dir);
                }
                @Override public void onStatusChanged(String p, int s, android.os.Bundle e) {}
                @Override public void onProviderEnabled(String p) {}
                @Override public void onProviderDisabled(String p) {}
            };
            locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1000, 0, gpsListener, Looper.getMainLooper());
            Location last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last != null) gpsListener.onLocationChanged(last);
            Log.i(TAG, "GPS listener started");
        } catch (Exception e) {
            Log.e(TAG, "GPS fail", e);
        }
    }

    // ---------- 1. 唤醒锁 ----------
    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ebike:bridge");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Exception e) {
            Log.e(TAG, "wakelock fail", e);
        }
    }

    // ---------- 2. 常驻悬浮窗（vivo 保活关键） ----------
    private void addKeepAliveOverlay() {
        try {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                Log.w(TAG, "overlay permission NOT granted - 请在设置里开启悬浮窗，否则后台会被冻结");
                return;
            }
            windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (windowManager == null) return;

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
            lp.type = Build.VERSION.SDK_INT >= 26
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            lp.width = 2;
            lp.height = 2;
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 0;
            lp.y = 0;
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            lp.format = PixelFormat.TRANSPARENT;

            overlayView = new View(this);
            overlayView.setBackgroundColor(Color.argb(1, 0, 255, 0)); // 近乎不可见但确为有效窗口
            windowManager.addView(overlayView, lp);
            Log.i(TAG, "keepalive overlay added");
        } catch (Exception e) {
            Log.e(TAG, "overlay fail", e);
            overlayView = null;
        }
    }

    // ---------- 3. 心跳：无数据时主动查询高德 + 自愈重注册 ----------
    private void startHeartbeat() {
        handler = new Handler(Looper.getMainLooper());
        heartbeat = new Runnable() {
            @Override
            public void run() {
                // 保底：不管有没有数据源变化，都把当前完整状态重发一帧。
                // 板子开机 / Wi-Fi 重连 / HELLO 丢包 / App 重启，最迟 2 秒内自动恢复，
                // 与「先开导航还是先开板子」的顺序完全无关。
                BridgeState.resend(BridgeService.this);
                // 每 30 秒主动扫一遍现有高德通知并落盘：vivo 静止态不投递胶囊通知，
                // 骑行中高德刷新时若 getActiveNotifications() 能看见，也能把 capsule 字段抓下来。
                long pollNow = System.currentTimeMillis();
                if (pollNow - lastPollAt > 30000) {
                    lastPollAt = pollNow;
                    NavNotificationListener.pollActive(BridgeService.this);
                }
                // 每 60 秒无条件写一行车机版广播通道快照。即使巡航态一条 60073
                // 都不发，日志里也有「10001 在发 / 60073 never」，骑完一眼定性，
                // 不再出现「整份日志空白、不知道是高德没发还是 App 没收到」。
                if (pollNow - lastStatAt > 60000) {
                    lastStatAt = pollNow;
                    CapsuleLog.note(BridgeService.this, AmapReceiver.diagnostic());
                }
                // v3.22：清灯后 5/15/30/60 秒仍无有效灯帧时播报一次（量化板子挂 -- 的时长）
                try {
                    AmapReceiver.postClearTick(BridgeService.this);
                } catch (Exception ignored) {
                }
                try {
                    long now = System.currentTimeMillis();
                    long gap = now - BridgeState.lastRxAt;
                    if ((BridgeState.lastRxAt == 0 || gap > STALE_MS)
                            && now - lastQueryAt > QUERY_MS) {
                        lastQueryAt = now;
                        queryAmap();
                        reRegister();
                        Log.i(TAG, "heartbeat: no data from any source (gap="
                                + (BridgeState.lastRxAt == 0 ? "never" : gap + "ms")
                                + "), query + re-register");
                    }
                } catch (Exception ignored) {
                }
                handler.postDelayed(this, HEARTBEAT_MS);
            }
        };
        handler.postDelayed(heartbeat, HEARTBEAT_MS);
    }

    /** 向高德发 RECV 查询，促使其重新透出状态/引导信息（车机标准协议）。 */
    private void queryAmap() {
        try {
            Intent q1 = new Intent("AUTONAVI_STANDARD_BROADCAST_RECV");
            q1.putExtra("KEY_TYPE", 10061);          // 请求最后一次地图状态
            sendBroadcast(q1);
            Intent q2 = new Intent("AUTONAVI_STANDARD_BROADCAST_RECV");
            q2.putExtra("KEY_TYPE", 12404);          // 请求查询地图状态
            q2.putExtra("EXTRA_REQUEST_AUTO_STATE", 1);
            sendBroadcast(q2);
        } catch (Exception ignored) {
        }
    }

    private synchronized void reRegister() {
        try {
            if (registered && receiver != null) {
                unregisterReceiver(receiver);
            }
            receiver = new AmapReceiver();
            IntentFilter filter = new IntentFilter(AmapReceiver.ACTION);
            filter.setPriority(2147483647);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(receiver, filter);
            }
            registered = true;
        } catch (Exception e) {
            Log.e(TAG, "re-register fail", e);
        }
    }

    private void registerDynamically() {
        try {
            receiver = new AmapReceiver();
            IntentFilter filter = new IntentFilter(AmapReceiver.ACTION);
            filter.setPriority(2147483647);
            if (Build.VERSION.SDK_INT >= 33) {
                // Android 13+ 必须显式声明导出标志（高德广播来自外部 App，用 EXPORTED）
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(receiver, filter);
            }
            registered = true;
            Log.i(TAG, "receiver dynamically registered");
        } catch (Exception e) {
            Log.e(TAG, "register fail", e);
        }
    }

    private void startForegroundNotification() {
        NotificationManager nm =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "EbikeBridge", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        Notification n = b.setContentTitle("EbikeBridge 运行中")
                .setContentText("读取高德导航通知 + GPS → 转发到板子")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+ 必须传 foregroundServiceType，与 Manifest 声明一致
            startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFY_ID, n);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // v3.19：记录是谁拉起的服务，便于判断是不是「连蓝牙自动化」在反复重启。
        //  extra 由 BootReceiver / MainActivity 写入；系统 START_STICKY 重拉时 intent 为 null。
        String origin = "系统重拉(START_STICKY)";
        if (intent != null) {
            String o = intent.getStringExtra("origin");
            if (o != null && !o.isEmpty()) origin = o;
        }
        CapsuleLog.note(this, "服务被拉起 来源=" + origin);
        // 被系统杀掉后自动重启，保证广播接收不中断
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (handler != null && heartbeat != null) handler.removeCallbacks(heartbeat);
        if (locationManager != null && gpsListener != null) {
            try { locationManager.removeUpdates(gpsListener); } catch (Exception ignored) {}
        }
        if (registered && receiver != null) {
            try { unregisterReceiver(receiver); } catch (Exception ignored) {}
        }
        if (overlayView != null && windowManager != null) {
            try { windowManager.removeView(overlayView); } catch (Exception ignored) {}
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
