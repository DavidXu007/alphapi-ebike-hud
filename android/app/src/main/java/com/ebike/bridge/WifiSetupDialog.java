package com.ebike.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 板子配网弹窗：连上板子配网热点后，把手机热点名/密码写进板子的 /wifi.txt。 */
public final class WifiSetupDialog {
    private static final String AP_SSID = "EbikeHUD-Setup";
    private static final String AP_PWD = "12345678";

    public static String apSsid() { return AP_SSID; }
    public static String apPwd() { return AP_PWD; }

    private WifiSetupDialog() {}

    public static void show(final Activity activity) {
        final Handler handler = new Handler(Looper.getMainLooper());

        ScrollView sv = new ScrollView(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 20, 24, 20);

        TextView intro = new TextView(activity);
        intro.setTextSize(14);
        intro.setText("操作步骤：\n"
                + "① 板子开机时长按 A 键约 1.5 秒，进 MAINTENANCE 维护模式。\n"
                + "② 手机 WiFi 连板子热点 " + AP_SSID + "，密码 " + AP_PWD + "。\n"
                + "③ 下面填【自己手机热点】的名称和密码，点保存（配网）。\n"
                + "④ 板子会自动重启；然后打开自己手机热点，等约 15 秒。\n"
                + "⑤ 要更新板子程序，用下面的「⑤ 更新板子程序」按钮。");
        root.addView(intro);

        Button openWifi = new Button(activity);
        openWifi.setText("① 打开手机 WiFi 设置");
        openWifi.setOnClickListener(v -> {
            try {
                activity.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(activity, "请手动打开系统 WiFi 设置", Toast.LENGTH_SHORT).show();
            }
            Toast.makeText(activity, "请连接 " + AP_SSID + " / " + AP_PWD, Toast.LENGTH_LONG).show();
        });
        root.addView(openWifi);

        final AutoCompleteTextView ssidEdit = new AutoCompleteTextView(activity);
        ssidEdit.setHint("自己手机热点名称（SSID，可点扫描后选择）");
        root.addView(ssidEdit);

        final EditText pwdEdit = new EditText(activity);
        pwdEdit.setHint("自己手机热点密码");
        pwdEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(pwdEdit);

        Button scan = new Button(activity);
        scan.setText("② 扫描 2.4G 热点（可选）");
        scan.setOnClickListener(v -> scan2G(activity, ssidEdit, handler));
        root.addView(scan);

        final EditText hostEdit = new EditText(activity);
        hostEdit.setHint("配网地址");
        hostEdit.setText("192.168.4.1");
        hostEdit.setInputType(InputType.TYPE_CLASS_TEXT);
        root.addView(hostEdit);

        final Button check = new Button(activity);
        check.setText("③ 检测是否已连到板子");
        root.addView(check);

        final Button saveBtn = new Button(activity);
        saveBtn.setText("④ 保存并重启板子");
        root.addView(saveBtn);

        final Button updateBtn = new Button(activity);
        updateBtn.setText("⑤ 更新板子程序（选 .py 文件）");
        root.addView(updateBtn);

        TextView note = new TextView(activity);
        note.setTextSize(12);
        note.setText("注意：手机热点必须是 2.4GHz。ESP32-S2 不支持 5GHz。\n"
                + "如果保存/更新失败，先确认手机已连 " + AP_SSID + "，且板子停在 MAINTENANCE 界面。\n"
                + "更新程序只改应用层文件，不会刷掉 MicroPython 系统。");
        root.addView(note);

        sv.addView(root);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("板子配网（写入手机热点）")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .create();

        check.setOnClickListener(v -> checkBoard(activity, hostEdit, check, handler));
        saveBtn.setOnClickListener(v -> save(activity, dialog, ssidEdit, pwdEdit, hostEdit, saveBtn, handler));
        updateBtn.setOnClickListener(v -> {
            final String host = hostEdit.getText().toString().trim();
            Intent i = new Intent(activity, FirmwareUpdateActivity.class);
            i.putExtra("host", host.isEmpty() ? "192.168.4.1" : host);
            activity.startActivity(i);
        });

        dialog.show();
    }

    private static void scan2G(Activity activity, AutoCompleteTextView ssidEdit, Handler handler) {
        WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            Toast.makeText(activity, "拿不到 WiFi 服务", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!wm.isWifiEnabled()) {
            if (Build.VERSION.SDK_INT < 29) {
                try {
                    wm.setWifiEnabled(true);
                } catch (Exception ignored) {}
            } else {
                Toast.makeText(activity, "请先打开 WiFi 并连接 " + AP_SSID, Toast.LENGTH_LONG).show();
                try {
                    activity.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                } catch (Exception ignored) {}
                return;
            }
        }
        try {
            boolean started = wm.startScan();
            if (!started) {
                Toast.makeText(activity, "扫描未启动，稍后再试或手动输入", Toast.LENGTH_SHORT).show();
            }
        } catch (SecurityException e) {
            Toast.makeText(activity, "扫描失败：请给 EbikeBridge 定位权限", Toast.LENGTH_LONG).show();
            return;
        }

        handler.postDelayed(() -> {
            try {
                List<ScanResult> results = wm.getScanResults();
                final List<String> ssids = new ArrayList<>();
                if (results != null) {
                    for (ScanResult r : results) {
                        String s = r.SSID == null ? "" : r.SSID.trim();
                        if (s.isEmpty() || s.equals(AP_SSID)) continue;
                        if (r.frequency >= 5000) continue; // 只保留 2.4GHz
                        if (!ssids.contains(s)) ssids.add(s);
                    }
                }
                Collections.sort(ssids, String.CASE_INSENSITIVE_ORDER);
                if (ssids.isEmpty()) {
                    Toast.makeText(activity, "没扫到 2.4G 热点，可直接手动输入", Toast.LENGTH_LONG).show();
                } else {
                    ArrayAdapter<String> adapter = new ArrayAdapter<>(activity,
                            android.R.layout.simple_dropdown_item_1line, ssids);
                    ssidEdit.setAdapter(adapter);
                    ssidEdit.setThreshold(1);
                    Toast.makeText(activity, "扫到 " + ssids.size() + " 个 2.4G 热点，点输入框选择或手动输入", Toast.LENGTH_LONG).show();
                }
            } catch (SecurityException e) {
                Toast.makeText(activity, "读取扫描结果失败：请给定位权限", Toast.LENGTH_LONG).show();
            }
        }, 1200);
    }

    private static void checkBoard(final Activity activity, final EditText hostEdit,
                                   final Button check, final Handler handler) {
        final String host = hostEdit.getText().toString().trim();
        if (host.isEmpty()) {
            Toast.makeText(activity, "请填配网地址（默认 192.168.4.1）", Toast.LENGTH_SHORT).show();
            return;
        }
        check.setEnabled(false);
        check.setText("检测中...");
        new Thread(() -> {
            String result;
            try {
                String body = httpGet("http://" + host + "/");
                result = body.contains("EbikeHUD WiFi Setup") || body.contains("WIFI SETUP")
                        ? "OK: 已连到板子维护页面，可以继续保存/更新。"
                        : "FAIL: 能打开网页，但不像板子维护页面。请确认板子在 MAINTENANCE 模式。";
            } catch (Exception e) {
                result = "FAIL: " + e.getMessage()
                        + "\n请确认手机连的是 " + AP_SSID + "，板子停在 MAINTENANCE 界面。";
            }
            final String finalResult = result;
            handler.post(() -> {
                check.setEnabled(true);
                check.setText("③ 检测是否已连到板子");
                new AlertDialog.Builder(activity)
                        .setTitle("检测结果")
                        .setMessage(finalResult)
                        .setPositiveButton("知道了", null)
                        .show();
            });
        }).start();
    }

    private static void save(final Activity activity, final AlertDialog dialog,
                             final AutoCompleteTextView ssidEdit, final EditText pwdEdit,
                             final EditText hostEdit, final Button saveBtn, final Handler handler) {
        final String ssid = ssidEdit.getText().toString().trim();
        final String pwd = pwdEdit.getText().toString();
        final String host = hostEdit.getText().toString().trim();
        if (ssid.isEmpty()) {
            Toast.makeText(activity, "请填自己手机热点名称", Toast.LENGTH_SHORT).show();
            return;
        }
        if (host.isEmpty()) {
            Toast.makeText(activity, "请填配网地址（默认 192.168.4.1）", Toast.LENGTH_SHORT).show();
            return;
        }
        saveBtn.setEnabled(false);
        saveBtn.setText("保存中...");
        new Thread(() -> {
            try {
                String url = "http://" + host + "/save?ssid=" + enc(ssid) + "&pwd=" + enc(pwd);
                String body = httpGet(url);
                boolean ok = body.contains("SAVED");
                final boolean finalOk = ok;
                final String finalBody = body;
                handler.post(() -> {
                    saveBtn.setEnabled(true);
                    saveBtn.setText("④ 保存并重启板子");
                    if (finalOk) {
                        new AlertDialog.Builder(activity)
                                .setTitle("配网已保存")
                                .setMessage("板子已写入热点：" + ssid
                                        + "\n板子正在重启。现在打开自己手机的热点（2.4GHz），等约 15 秒即可。")
                                .setPositiveButton("知道了", (d, w) -> dialog.dismiss())
                                .show();
                    } else {
                        showError(activity, "保存失败", "板子没有返回 SAVED。\n"
                                + "请确认：\n"
                                + "1. 手机连的是 " + AP_SSID + "\n"
                                + "2. 板子停在 MAINTENANCE 界面\n"
                                + "3. 热点名称不为空\n\n返回内容：" + brief(finalBody));
                    }
                });
            } catch (Exception e) {
                handler.post(() -> {
                    saveBtn.setEnabled(true);
                    saveBtn.setText("④ 保存并重启板子");
                    showError(activity, "保存失败", e.getMessage()
                            + "\n请确认手机已连 " + AP_SSID + "，且板子停在 MAINTENANCE 界面。");
                });
            }
        }).start();
    }

    private static String brief(String s) {
        if (s == null) return "";
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() > 160 ? one.substring(0, 160) + "..." : one;
    }

    private static void showError(Activity activity, String title, String message) {
        try {
            new AlertDialog.Builder(activity)
                    .setTitle(title)
                    .setMessage(message)
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Exception ignored) {}
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private static String httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(8000);
        conn.setInstanceFollowRedirects(false);
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            br.close();
        }
        conn.disconnect();
        if (code < 200 || code >= 400) throw new Exception("HTTP " + code + " " + sb.toString().trim());
        return sb.toString();
    }
}
