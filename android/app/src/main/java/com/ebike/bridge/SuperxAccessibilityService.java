package com.ebike.bridge;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;

/**
 * 数据源 D（试验性）：用无障碍读 vivo 灵动岛 / SystemUI 上的文字。
 *
 * 背景（14:44 室内实测）：vivo 把高德胶囊通知 id=1235（VIVO_SUPERX_TAG，
 * showNotify=false，内含 navMsg=41米后左转 和 capsule 红绿灯 Bundle）完全隔离，
 * 第三方 NotificationListenerService 既收不到 onNotificationPosted，
 * getActiveNotifications() 也不返回它。因此改试 AccessibilityService：
 * 若灵动岛文字是 TextView 绘制的，可访问节点树里应该能读到。
 *
 * 本服务当前只做「采集」：把可见文字与通知事件文字写进 CapsuleLog，
 * 不改 BridgeState。室内验证能读到「41米后左转 / 红灯 N」之后，
 * 再在这里补解析并 update 到状态中心。
 *
 * 不用 res/xml 配置，onServiceConnected 里动态 setServiceInfo，避免改构建脚本。
 */
public class SuperxAccessibilityService extends AccessibilityService {
    private static final String TAG = "EbikeBridge";
    private static final long DUMP_INTERVAL_MS = 1500;
    private static final int MAX_TEXT = 8000;

    private static volatile SuperxAccessibilityService instance;
    private long lastDumpAt = 0;

    public static boolean isConnected() {
        return instance != null;
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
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
        instance = null;
        CapsuleLog.note(this, "无障碍服务断开");
        super.onDestroy();
    }
}
