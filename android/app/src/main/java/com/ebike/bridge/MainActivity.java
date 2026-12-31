package com.ebike.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** 配置界面：板子 IP/端口、测试发送、vivo 后台保活权限引导、链路状态自检。 */
public class MainActivity extends Activity {
    private EditText ipEdit;
    private EditText portEdit;
    private TextView status;
    private Handler handler;
    private Runnable statusRefresh;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        SharedPreferences p = getSharedPreferences("ebike_bridge", MODE_PRIVATE);

        ipEdit = new EditText(this);
        ipEdit.setHint("板子 IP");
        ipEdit.setText(p.getString("board_ip", "192.168.43.1"));

        portEdit = new EditText(this);
        portEdit.setHint("端口");
        portEdit.setText(String.valueOf(p.getInt("board_port", 7777)));

        Button save = new Button(this);
        save.setText("保存");
        save.setOnClickListener(v -> {
            String ip = ipEdit.getText().toString().trim();
            int port;
            try { port = Integer.parseInt(portEdit.getText().toString().trim()); }
            catch (Exception e) { port = 7777; }
            p.edit().putString("board_ip", ip).putInt("board_port", port).apply();
            Toast.makeText(this, "已保存 " + ip + ":" + port, Toast.LENGTH_SHORT).show();
            refreshStatus();
        });

        Button test = new Button(this);
        test.setText("测试发送（假数据）");
        test.setOnClickListener(v -> {
            String msg = Sender.join(
                    Sender.kv("speed", 42),
                    Sender.kv("dir", 90),
                    Sender.kvHex("roadh", "中山北大街"),
                    Sender.kv("mode", 1),
                    Sender.kv("icon", 2),          // 2=左转（官方图标编号）
                    Sender.kvHex("turn", "左转"),
                    Sender.kvHex("seg", "300米"),
                    Sender.kvHex("nextroadh", "解放内大街"),
                    Sender.kv("light", 1),
                    Sender.kv("countdown", 18),
                    Sender.kv("next", 25),
                    Sender.kv("nextlight", 2));
            Sender.send(this, msg);
            Toast.makeText(this, "已发一帧测试", Toast.LENGTH_SHORT).show();
        });

        // vivo/OriginOS 会把纯后台进程冻结，导致收不到高德广播。
        // 悬浮窗权限是「让进程保持可见」的关键，必须开一次。
        Button overlay = new Button(this);
        overlay.setText("① 开启悬浮窗权限（后台保活必需）");
        overlay.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
                Toast.makeText(this, "请允许「显示在其他应用上层」，返回后自动生效", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "悬浮窗权限已开启", Toast.LENGTH_SHORT).show();
            }
        });

        Button battery = new Button(this);
        battery.setText("② 关闭电池优化 / 后台冻结");
        battery.setOnClickListener(v -> {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (Exception ignored) {}
            }
            Toast.makeText(this, "选「允许后台运行 / 不优化」，并在最近任务里锁定本应用", Toast.LENGTH_LONG).show();
        });

        // 数据源 B：本机高德不发标准广播，靠读导航通知拿转向/距离/红绿灯。
        // 通知使用权必须手动授权一次（adb 也可代授，见 README）。
        Button notif = new Button(this);
        notif.setText("③ 开启通知使用权（读取高德导航数据必需）");
        notif.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, "请到 设置 → 通知与状态栏 → 通知使用权 开启", Toast.LENGTH_LONG).show();
            }
            Toast.makeText(this, "找到 EbikeBridge 并打开开关，返回后自动生效", Toast.LENGTH_LONG).show();
        });

        // 骑行抓数据：通知 extras 自动落盘到手机，出门不用带电脑；骑完在这里查看/导出/分享
        Button logBtn = new Button(this);
        logBtn.setText("④ 查看 / 导出采集日志（骑行后点这里）");
        logBtn.setOnClickListener(v -> showCapsuleLog());

        // 数据源 D（试验）：vivo 隔离了灵动岛胶囊通知，改试无障碍读 SystemUI 文字
        Button a11y = new Button(this);
        a11y.setText("⑤ 开启无障碍（读灵动岛文字 + 骑行自动截图抓灯）");
        a11y.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, "请到 设置 → 无障碍 手动开启", Toast.LENGTH_LONG).show();
            }
            Toast.makeText(this, "找到 EbikeBridge → 打开开关 → 允许", Toast.LENGTH_LONG).show();
        });

        // 在 APP 内给板子配网（写自己手机热点名/密码）
        Button wifiSetup = new Button(this);
        wifiSetup.setText("⑥ 板子配网（写手机热点名称/密码）");
        wifiSetup.setOnClickListener(v -> WifiSetupDialog.show(this));

        // v3.24：清理采集日志/截图，防止长期占用存储
        Button cleanup = new Button(this);
        cleanup.setText("⑦ 清理日志 / 截图（腾存储）");
        cleanup.setOnClickListener(v -> showCleanupDialog());

        status = new TextView(this);
        status.setTextSize(14);
        status.setPadding(0, 24, 0, 0);

        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setPadding(24, 40, 24, 64);
        root.addView(ipEdit);
        root.addView(portEdit);
        root.addView(save);
        root.addView(test);
        root.addView(overlay);
        root.addView(battery);
        root.addView(notif);
        root.addView(logBtn);
        root.addView(a11y);
        root.addView(wifiSetup);
        root.addView(cleanup);
        root.addView(status);
        // v3.24：内容多了（截图状态等）小屏显示不全，整页包进 ScrollView 可上下滑动
        ScrollView pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        pageScroll.addView(root);
        setContentView(pageScroll);

        // v3.24：启动时静默清理 7 天前的旧截图（正常骑完当天就会导出分析，更旧的不会再需要）
        final android.content.Context ctx = this;
        new Thread(() -> ScreenShotLog.deleteOlderThan(ctx, 7 * 86400000L)).start();

        // 通知权限(Android 13+) + 定位权限(GPS 车速/方位)，一次申请
        java.util.ArrayList<String> need = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 1);
        }

        // 启动前台服务：动态注册广播接收器 + 唤醒锁 + 悬浮窗 + 心跳
        Intent svc = new Intent(this, BridgeService.class);
        svc.putExtra("origin", "界面打开App(含自动化)");
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }

        refreshStatus();
        handler = new Handler(Looper.getMainLooper());
        statusRefresh = new Runnable() {
            @Override public void run() {
                refreshStatus();
                handler.postDelayed(this, 2000);
            }
        };
        handler.postDelayed(statusRefresh, 2000);
    }

    private void refreshStatus() {
        SharedPreferences p = getSharedPreferences("ebike_bridge", MODE_PRIVATE);
        String ip = p.getString("board_ip", "192.168.43.1");
        long t = BridgeState.lastRxAt;
        String rx = t == 0 ? "从未收到（检查高德是否在导航/巡航）"
                : ((System.currentTimeMillis() - t) / 1000) + " 秒前";
        boolean overlayOk = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this);
        boolean notifOk = notifEnabled();
        boolean gpsOk = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        long bt = AmapReceiver.lastBroadcastAt;
        String broadcast = bt == 0 ? "本机未发（正常，已改用通知）"
                : ((System.currentTimeMillis() - bt) / 1000) + " 秒前";
        status.setText("链路自检\n"
                + "最近数据：" + rx + "，来自 " + BridgeState.lastSource + "\n"
                + "高德导航通知：" + (notifOk ? "已授权 ✓" : "未授权 ← 点上面的③") + "\n"
                + "GPS 车速/方位：" + (gpsOk ? "已授权 ✓" : "未授权 ← 重新打开本页") + "\n"
                + "悬浮窗保活：" + (overlayOk ? "已开启 ✓" : "未开启 ← 点①，后台会被 vivo 冻结") + "\n"
                + "标准广播：" + broadcast + "\n"
                + "板子 IP：" + ip + "（开机上报后自动更新）\n"
                + "最新导航：" + BridgeState.lastTitle + "\n"
                + "无障碍采集：" + (a11yEnabled() ? "已开启 ✓" : "未开启 ← 点⑤") + "\n"
                + "屏幕截图：" + ScreenShotLog.count(this) + " 张 / "
                + String.format(java.util.Locale.US, "%.1f", ScreenShotLog.bytes(this) / 1048576.0) + " MB"
                + (a11yEnabled() ? "（高德在前台时每 2 秒一张）" : "") + "\n"
                + "采集日志：" + CapsuleLog.size(this) + " 字节\n"
                + "清理存储：点⑦（删截图/清日志，7 天前旧截图自动清）\n\n"
                + "使用：热点常开 → 高德开始导航或巡航（可留后台）→ 板子开机。\n"
                + "换手机/改热点密码：点⑥在 APP 内给板子重新配网。\n"
                + "本机高德不发标准广播，数据来自导航通知 + GPS。\n"
                + "骑行抓数据：点④查看日志，可导出 txt/md 到「下载/EbikeBridge/」，或插电脑 adb pull "
                + "/sdcard/Android/data/com.ebike.bridge/files/capsule.log");
    }

    /** v3.24：清理采集日志 / 截图，防止长期占用存储。 */
    private void showCleanupDialog() {
        long logB = CapsuleLog.size(this);
        int shots = ScreenShotLog.count(this);
        long shotB = ScreenShotLog.bytes(this);
        String msg = "采集日志：" + (logB / 1024) + " KB"
                + "（超 1MB 自动截尾，保留最近 400KB，不删也不会涨到很大）\n\n"
                + "屏幕截图：" + shots + " 张 / "
                + String.format(java.util.Locale.US, "%.1f", shotB / 1048576.0) + " MB"
                + "（上限 300MB 自动删最旧；打开本页时自动清理 7 天前的旧图）";
        final String[] items = {
                "删除 3 天前的截图（保留最近 3 天）",
                "删除全部截图",
                "清空采集日志（重新开始记）"
        };
        new AlertDialog.Builder(this)
                .setTitle("清理日志 / 截图")
                .setMessage(msg)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        int n = ScreenShotLog.deleteOlderThan(this, 3 * 86400000L);
                        Toast.makeText(this, "已删除 " + n + " 张 3 天前的截图", Toast.LENGTH_SHORT).show();
                        refreshStatus();
                    } else if (which == 1) {
                        int n = ScreenShotLog.count(this);
                        new AlertDialog.Builder(this)
                                .setTitle("确认删除全部截图")
                                .setMessage("将删除全部 " + n + " 张截图，不可恢复。\n还没导出的话请先到④导出 zip。")
                                .setPositiveButton("删除", (d2, w2) -> {
                                    Toast.makeText(this, "已删除 "
                                            + ScreenShotLog.clearAll(this) + " 张截图", Toast.LENGTH_SHORT).show();
                                    refreshStatus();
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle("确认清空采集日志")
                                .setMessage("将清空采集日志（当前 " + (CapsuleLog.size(this) / 1024)
                                        + " KB），清空前建议先到④导出留档。")
                                .setPositiveButton("清空", (d2, w2) -> {
                                    CapsuleLog.clear(this);
                                    Toast.makeText(this, "采集日志已清空，重新开始记", Toast.LENGTH_SHORT).show();
                                    refreshStatus();
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 骑行后查看落盘的采集日志（出门不用带电脑，日志已自动写到手机文件）。 */
    private void showCapsuleLog() {
        String text = CapsuleLog.read(this, CapsuleLog.SHARE_CHARS);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11);
        tv.setPadding(16, 16, 16, 16);
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("采集日志（" + CapsuleLog.size(this) + " 字节）")
                .setView(sv)
                .setPositiveButton("导出", (d, w) -> chooseExportFormat())
                .setNeutralButton("分享", (d, w) -> shareCapsuleLog())
                .setNegativeButton("关闭", null)
                .show();
    }

    /** v3.20：选导出格式（.txt 纯文本 / .md Markdown），存到手机本地。 */
    private void chooseExportFormat() {
        final String[] items = {
                "导出日志为 .txt（纯文本）",
                "导出日志为 .md（Markdown，带速查标题）",
                "导出屏幕截图 .zip（v3.24，骑行时自动截的高德界面）"
        };
        new AlertDialog.Builder(this)
                .setTitle("导出采集日志 / 截图")
                .setItems(items, (d, which) -> {
                    if (which == 2) doExportShots(); else doExportCapsuleLog(which == 1);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** v3.24：把 shots/ 里的截图打包导出（文件多时放后台线程，避免卡界面）。 */
    private void doExportShots() {
        final int n = ScreenShotLog.count(this);
        if (n == 0) {
            Toast.makeText(this, "还没有截图：需开启无障碍⑤，且高德导航在前台", Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, "正在打包 " + n + " 张截图…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                final String where = ScreenShotLog.exportZip(MainActivity.this);
                runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this)
                        .setTitle("已导出截图")
                        .setMessage("保存位置：\n" + where
                                + "\n\n把 zip 发给助手即可与采集日志对照分析。")
                        .setPositiveButton("好", null)
                        .show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private void doExportCapsuleLog(boolean md) {
        try {
            String where = CapsuleLog.export(this, md);
            new AlertDialog.Builder(this)
                    .setTitle("已导出")
                    .setMessage("保存位置：\n" + where
                            + "\n\n在手机「文件管理」里按上面的位置找，即可查看、分享或传到电脑。")
                    .setPositiveButton("好", null)
                    .show();
        } catch (Exception e) {
            Toast.makeText(this, "导出失败：" + e, Toast.LENGTH_LONG).show();
        }
    }

    private void shareCapsuleLog() {
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_SUBJECT, "EbikeBridge 采集日志");
            i.putExtra(Intent.EXTRA_TEXT, CapsuleLog.read(this, CapsuleLog.SHARE_CHARS));
            startActivity(Intent.createChooser(i, "分享采集日志"));
        } catch (Exception e) {
            Toast.makeText(this, "分享失败：" + e, Toast.LENGTH_LONG).show();
        }
    }

    /** 无障碍服务是否已在系统设置里启用（vivo 可能需要手动点开关）。 */
    private boolean a11yEnabled() {
        String flat = Settings.Secure.getString(getContentResolver(),
                "enabled_accessibility_services");
        return flat != null && flat.contains(getPackageName());
    }

    /** 通知使用权是否已授权给本 App（adb 也可用 settings put secure 代授）。 */
    private boolean notifEnabled() {
        String flat = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        return flat != null && flat.contains(getPackageName());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    @Override
    protected void onDestroy() {
        if (handler != null && statusRefresh != null) handler.removeCallbacks(statusRefresh);
        super.onDestroy();
    }
}
