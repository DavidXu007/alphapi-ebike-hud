package com.ebike.bridge;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.AccessibilityService.ScreenshotResult;
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;

/**
 * 数据源 D（试验性）：用无障碍读 vivo 灵动岛 / SystemUI 上的文字；
 * v3.24 起再加「周期截图」：把高德导航界面每 2 秒截一张存 JPEG，
 * 回来与采集日志对照「屏幕高亮的当前灯 vs 广播/板子显示」。
 *
 * 背景（14:44 室内实测）：vivo 把高德胶囊通知 id=1235（VIVO_SUPERX_TAG，
 * showNotify=false，内含 navMsg=41米后左转 和 capsule 红绿灯 Bundle）完全隔离，
 * 第三方 NotificationListenerService 既收不到 onNotificationPosted，
 * getActiveNotifications() 也不返回它。因此改试 AccessibilityService：
 * 若灵动岛文字是 TextView 绘制的，可访问节点树里应该能读到。
 *
 * 本服务当前只做「采集」：把可见文字与通知事件文字写进 CapsuleLog，不改 BridgeState。
 * 截图能力（takeScreenshot）是 Android 11(API 30)+ 才有的，且要求服务声明了
 * canTakeScreenshot（见 res/xml/accessibility_config.xml + Manifest meta-data）；
 * 老系统或系统没给该能力时自动降级为只记日志，不影响其他功能。
 *
 * 注意：onServiceConnected 里必须基于 getServiceInfo() 改字段再 setServiceInfo，
 * 不能 new 一个空的，否则会把 XML 里声明的截图能力冲掉。
 */
public class SuperxAccessibilityService extends AccessibilityService {
    private static final String TAG = "EbikeBridge";
    private static final long DUMP_INTERVAL_MS = 1500;
    private static final int MAX_TEXT = 8000;
    /** v3.24：截图间隔（系统限制两次截图最短约 0.5 秒，2 秒稳妥且省电）。 */
    private static final long SHOT_INTERVAL_MS = 2000;
    private static final long SHOT_FAIL_LOG_GAP_MS = 30000;
    private static final long SHOT_SKIP_LOG_GAP_MS = 60000;

    private static volatile SuperxAccessibilityService instance;
    private long lastDumpAt = 0;

    /** 截图循环。 */
    private Handler shotHandler;
    private Runnable shotTick;
    private boolean shotBusy = false;
    private long lastShotFailLogAt = 0;
    private long lastSkipLogAt = 0;
    private long shotOk = 0;
    private long shotFail = 0;

    public static boolean isConnected() {
        return instance != null;
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        AccessibilityServiceInfo info = null;
        try {
            info = getServiceInfo();
        } catch (Throwable ignore) {}
        if (info == null) info = new AccessibilityServiceInfo();
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                | AccessibilityEvent.TYPE_WINDOWS_CHANGED
                | AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                | AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        info.notificationTimeout = 300;
        setServiceInfo(info);
        CapsuleLog.note(this, "无障碍服务已连接（开始采集灵动岛/SystemUI 文字）");
        Log.i(TAG, "A11Y service connected");

        // v3.24：检查能否截图（Android 11+ 且服务声明了 canTakeScreenshot）
        int caps = 0;
        try {
            AccessibilityServiceInfo cur = getServiceInfo();
            if (cur != null) caps = cur.getCapabilities();
        } catch (Throwable ignore) {}
        boolean hasCap = Build.VERSION.SDK_INT >= 30
                && (caps & AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0;
        if (hasCap) {
            startShotLoop();
        } else {
            CapsuleLog.note(this, "屏幕截图采集未启用（Android " + Build.VERSION.SDK_INT
                    + " capabilities=" + caps + "；需 Android 11+ 且无障碍里声明了截图能力。"
                    + "若系统是 Android 11+，请到 设置→无障碍 把 EbikeBridge 关掉再打开一次）");
        }
    }

    private void startShotLoop() {
        if (shotHandler != null) return;
        shotHandler = new Handler(Looper.getMainLooper());
        shotTick = new Runnable() {
            @Override public void run() {
                try {
                    maybeShot();
                } catch (Throwable t) {
                    Log.w(TAG, "shot tick fail: " + t);
                }
                if (shotHandler != null) shotHandler.postDelayed(this, SHOT_INTERVAL_MS);
            }
        };
        shotHandler.postDelayed(shotTick, 1500);
        CapsuleLog.note(this, "屏幕截图采集已启动（每 " + (SHOT_INTERVAL_MS / 1000)
                + " 秒一张，仅高德在前台时；存 " + ScreenShotLog.dir(this).getAbsolutePath() + "）");
    }

    private void stopShotLoop() {
        if (shotHandler != null) {
            if (shotTick != null) shotHandler.removeCallbacks(shotTick);
            shotHandler = null;
            shotTick = null;
        }
    }

    /** 每 2 秒调一次：亮屏 + 高德在前台才截。 */
    private void maybeShot() {
        if (Build.VERSION.SDK_INT < 30 || shotBusy) return;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return;
        } catch (Throwable ignore) {}
        String pkg = null;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                CharSequence p = root.getPackageName();
                if (p != null) pkg = p.toString();
                root.recycle();
            }
        } catch (Throwable ignore) {}
        if (pkg == null || !pkg.contains("autonavi")) {
            long now = System.currentTimeMillis();
            if (now - lastSkipLogAt > SHOT_SKIP_LOG_GAP_MS) {
                lastSkipLogAt = now;
                CapsuleLog.note(this, "A11Y SHOT skip 前台不是高德 pkg=" + pkg);
            }
            return;
        }
        shotBusy = true;
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult result) {
                    handleShot(result);
                }

                @Override public void onFailure(int errorCode) {
                    shotBusy = false;
                    shotFail++;
                    long now = System.currentTimeMillis();
                    if (now - lastShotFailLogAt > SHOT_FAIL_LOG_GAP_MS) {
                        lastShotFailLogAt = now;
                        CapsuleLog.note(SuperxAccessibilityService.this,
                                "A11Y SHOT FAIL " + shotErr(errorCode) + " (code=" + errorCode
                                        + " fail#" + shotFail + ")");
                    }
                }
            });
        } catch (Throwable t) {
            shotBusy = false;
            shotFail++;
            long now = System.currentTimeMillis();
            if (now - lastShotFailLogAt > SHOT_FAIL_LOG_GAP_MS) {
                lastShotFailLogAt = now;
                CapsuleLog.note(this, "A11Y SHOT FAIL ex=" + t + " (fail#" + shotFail + ")");
            }
        }
    }

    private void handleShot(ScreenshotResult result) {
        long when = System.currentTimeMillis();
        HardwareBuffer hb = null;
        try {
            hb = result.getHardwareBuffer();
            ColorSpace cs = result.getColorSpace();
            Bitmap hw = Bitmap.wrapHardwareBuffer(hb, cs);
            if (hw == null) {
                shotBusy = false;
                shotFail++;
                return;
            }
            // v3.24 修复：硬件位图不能直接画到软件 Canvas（会抛
            // "Software rendering doesn't support hardware bitmaps"），先 copy 成软件位图再缩放/存盘
            Bitmap sw = hw.copy(Bitmap.Config.ARGB_8888, false);
            hw = null;
            if (sw == null) {
                shotBusy = false;
                shotFail++;
                return;
            }
            int ow = sw.getWidth(), oh = sw.getHeight();
            float sc = Math.min(1f, ScreenShotLog.MAX_SIDE / (float) Math.max(ow, oh));
            int nw = Math.max(1, Math.round(ow * sc));
            int nh = Math.max(1, Math.round(oh * sc));
            String name = ScreenShotLog.save(this, sw, when);
            sw.recycle();
            if (name != null) {
                shotOk++;
                CapsuleLog.note(this, "A11Y SHOT ok " + name + " " + nw + "x" + nh + " #" + shotOk);
            } else {
                shotFail++;
                CapsuleLog.note(this, "A11Y SHOT FAIL save=null (fail#" + shotFail + ")");
            }
        } catch (Throwable t) {
            shotFail++;
            long now = System.currentTimeMillis();
            if (now - lastShotFailLogAt > SHOT_FAIL_LOG_GAP_MS) {
                lastShotFailLogAt = now;
                CapsuleLog.note(this, "A11Y SHOT FAIL ex=" + t + " (fail#" + shotFail + ")");
            }
        } finally {
            if (hb != null) {
                try { hb.close(); } catch (Throwable ignore) {}
            }
            shotBusy = false;
        }
    }

    private static String shotErr(int code) {
        if (Build.VERSION.SDK_INT < 30) return "old-sdk";
        switch (code) {
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT: return "间隔太短";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR: return "内部错误";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY: return "显示器无效";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW: return "窗口无效";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS: return "无截图权限(检查无障碍是否重新开关过)";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW: return "安全窗口禁止截屏";
            default: return "未知错误";
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        // 通知状态事件自带文字，即使节点树里没有也记下来
        List<CharSequence> texts = event.getText();
        if (texts != null && !texts.isEmpty()) {
            StringBuilder e = new StringBuilder("A11Y EVENT type=")
                    .append(AccessibilityEvent.eventTypeToString(event.getEventType()))
                    .append(" pkg=").append(event.getPackageName()).append('\n');
            for (CharSequence t : texts) {
                if (t != null && t.length() > 0) e.append("  text=").append(t).append('\n');
            }
            CapsuleLog.block(this, e.toString());
        }
        long now = System.currentTimeMillis();
        if (now - lastDumpAt < DUMP_INTERVAL_MS) return;
        lastDumpAt = now;
        dumpWindows();
    }

    /** 遍历活动窗口 + 所有交互窗口（含 SystemUI 灵动岛），收集可见文字。 */
    private void dumpWindows() {
        StringBuilder sb = new StringBuilder("A11Y WINDOWS\n");
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                sb.append("[active root]\n");
                collect(root, sb, 0);
                root.recycle();
            }
        } catch (Exception e) {
            sb.append("[active root fail] ").append(e).append('\n');
        }
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r == null) continue;
                    sb.append("[win type=").append(w.getType()).append("]\n");
                    collect(r, sb, 0);
                    r.recycle();
                }
            }
        } catch (Exception e) {
            sb.append("[getWindows fail] ").append(e).append('\n');
        }
        if (sb.length() > MAX_TEXT) sb.setLength(MAX_TEXT);
        CapsuleLog.block(this, sb.toString());
    }

    private void collect(AccessibilityNodeInfo n, StringBuilder sb, int depth) {
        if (n == null || depth > 12 || sb.length() > MAX_TEXT) return;
        try {
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            if (t != null && t.length() > 0) sb.append("T: ").append(t).append('\n');
            if (d != null && d.length() > 0 && !d.toString().equals(String.valueOf(t))) {
                sb.append("D: ").append(d).append('\n');
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) {
                    collect(c, sb, depth + 1);
                    c.recycle();
                }
                if (sb.length() > MAX_TEXT) break;
            }
        } catch (Exception ignored) {
            // 节点可能在遍历中被回收
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        stopShotLoop();
        instance = null;
        CapsuleLog.note(this, "无障碍服务断开（截图 ok=" + shotOk + " fail=" + shotFail + "）");
        super.onDestroy();
    }
}
