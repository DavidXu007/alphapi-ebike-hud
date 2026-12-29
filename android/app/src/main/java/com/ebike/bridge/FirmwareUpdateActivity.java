package com.ebike.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 更新板子应用层程序（.py）：从手机选 1 个或多个文件，POST 到板子 /upload。
 * 只写 vfs 区的应用文件，不碰 MicroPython 系统本体。
 *
 * v3.21（12-29 晚）：支持多选一次更新（板端 v4.6 的批量协议）：
 *   选多个文件 → 按依赖顺序（config_ap/库 → hud → main）逐个带
 *   &batch=<批次号>&idx=i&total=n 上传；板端每个先写 .tmp 暂存、回 UPDATED，
 *   最后一个到齐后统一改名并只重启一次；任一步失败板端整批回滚、原文件不动。
 *   只选 1 个文件也走同一协议（total=1，等价旧行为）；旧板子不认识 batch 参数会忽略，
 *   多选时会在第 2 个文件失败（旧板子每收一个就重启），弹窗会提示先单传 config_ap.py。
 */
public final class FirmwareUpdateActivity extends Activity {
    private static final int REQ_PICK = 1001;
    private static final String EXTRA_HOST = "host";
    private static final String[] ALLOWED = {
            "main.py", "hud.py", "config_ap.py", "_board.py", "_zh.py",
            "_font6x12.py", "_fontbig.py", "wifi.txt"
    };

    private String host = "192.168.4.1";
    private Handler handler;
    private TextView info;
    private TextView status;
    private Button pickBtn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        handler = new Handler(Looper.getMainLooper());
        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) host = "192.168.4.1";

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = 24;
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setTextSize(18);
        title.setText("更新板子程序（应用层 .py）");
        root.addView(title);

        info = new TextView(this);
        info.setTextSize(14);
        info.setText("说明：\n"
                + "1. 先让板子进 MAINTENANCE 模式（开机长按 A 键）。\n"
                + "2. 手机 WiFi 连 " + WifiSetupDialog.apSsid() + " / " + WifiSetupDialog.apPwd() + "。\n"
                + "3. 点下面按钮，从手机里选 1 个或多个 .py 文件（可多选）。\n"
                + "4. 板子全部校验通过后统一替换并只重启一次，约 5 秒后新程序生效。\n"
                + "   多选会自动按依赖顺序传：config_ap/字库 → hud.py → main.py；\n"
                + "   中途任何一个失败，板子整体回滚，原文件不动。\n\n"
                + "可更新的文件：" + String.join(", ", ALLOWED) + "\n"
                + "目标地址：http://" + host + "/upload");
        root.addView(info);

        pickBtn = new Button(this);
        pickBtn.setText("选择 .py 文件（可多选）并上传");
        pickBtn.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try {
                startActivityForResult(i, REQ_PICK);
            } catch (Exception e) {
                showError("无法打开文件选择器", String.valueOf(e.getMessage()));
            }
        });
        root.addView(pickBtn);

        status = new TextView(this);
        status.setTextSize(14);
        status.setText("");
        root.addView(status);

        setContentView(root);
    }

    /** 按依赖顺序排序用的权重：库/配置先，hud 其次，main 最后（main 依赖 hud 的连接页）。 */
    private static int orderOf(String name) {
        if ("hud.py".equals(name)) return 1;
        if ("main.py".equals(name)) return 2;
        return 0;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;

        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int k = 0; k < clip.getItemCount(); k++) {
                Uri u = clip.getItemAt(k).getUri();
                if (u != null) uris.add(u);
            }
        }
        if (uris.isEmpty() && data.getData() != null) uris.add(data.getData());
        if (uris.isEmpty()) return;

        // v3.20 修复：从「下载/文件管理/微信」选文件时 URI 末段是 msf:1000000123、
        // document/1234 这类内部 ID，不是文件名，必须向 ContentResolver 查 DISPLAY_NAME。
        List<String[]> picked = new ArrayList<>();
        List<String> bad = new ArrayList<>();
        for (Uri u : uris) {
            String raw = displayName(u);
            String name = safeName(raw);
            if (name == null) {
                bad.add(raw == null || raw.trim().isEmpty() ? "(空)" : raw);
                continue;
            }
            boolean dup = false;
            for (String[] p : picked) if (p[0].equals(name)) dup = true;
            if (!dup) picked.add(new String[]{name, u.toString()});
        }
        if (!bad.isEmpty()) {
            showError("文件名不对", "选到的文件名：" + String.join("、", bad)
                    + "\n请选择这些文件之一：\n" + String.join(", ", ALLOWED));
            return;
        }
        // 稳定排序：同权重保持选择顺序
        Collections.sort(picked, new Comparator<String[]>() {
            @Override
            public int compare(String[] a, String[] b) {
                return Integer.compare(orderOf(a[0]), orderOf(b[0]));
            }
        });

        pickBtn.setEnabled(false);
        pickBtn.setText("上传中，请勿退出...");
        uploadBatch(picked);
    }

    /** 取用户看到的真实文件名：优先 ContentResolver 的 DISPLAY_NAME，取不到再退回 URI 末段。 */
    private String displayName(Uri uri) {
        String n = null;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) n = c.getString(i);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
        if (n == null || n.trim().isEmpty()) n = uri.getLastPathSegment();
        return n;
    }

    private static String safeName(String raw) {
        if (raw == null) return null;
        String n = raw.trim();
        for (String a : ALLOWED) if (a.equals(n)) return n;
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        for (String a : ALLOWED) if (a.equals(n)) return n;
        return null;
    }

    private void setStatus(final String s) {
        handler.post(() -> {
            if (status != null) status.setText(s);
        });
    }

    /** 顺序上传整批文件；只选 1 个也走同一协议（total=1）。 */
    private void uploadBatch(final List<String[]> files) {
        new Thread(() -> {
            final int total = files.size();
            final String batchId = String.valueOf(System.currentTimeMillis());
            StringBuilder done = new StringBuilder();
            try {
                for (int i = 0; i < total; i++) {
                    final String name = files.get(i)[0];
                    final Uri uri = Uri.parse(files.get(i)[1]);
                    final int idx = i;
                    setStatus("正在上传 " + (idx + 1) + "/" + total + "：" + name);
                    uploadOne(name, uri, batchId, idx, total);
                    if (done.length() > 0) done.append("、");
                    done.append(name);
                    setStatus("已写入 " + (idx + 1) + "/" + total + "：" + name);
                }
                final String names = done.toString();
                handler.post(() -> {
                    pickBtn.setEnabled(true);
                    pickBtn.setText("选择 .py 文件（可多选）并上传");
                    status.setText("完成：" + names + "，板子重启中");
                    new AlertDialog.Builder(this)
                            .setTitle("更新成功")
                            .setMessage("已写入板子（共 " + total + " 个）：" + names + "\n"
                                    + "板子正在重启，约 5 秒后新程序生效。\n"
                                    + "请确认手机已连 " + WifiSetupDialog.apSsid() + "，"
                                    + "板子重启后会去连你自己的热点。")
                            .setPositiveButton("知道了", (d, w) -> finish())
                            .show();
                });
            } catch (Exception e) {
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                handler.post(() -> {
                    pickBtn.setEnabled(true);
                    pickBtn.setText("选择 .py 文件（可多选）并上传");
                    status.setText("上传失败，板子原文件未改动");
                    showError("更新失败", msg + "\n请确认手机已连 " + WifiSetupDialog.apSsid()
                            + "，板子停在 MAINTENANCE 界面。");
                });
            }
        }).start();
    }

    private void uploadOne(String name, Uri uri, String batchId, int idx, int total) throws Exception {
        byte[] body = readAll(uri);
        if (body.length == 0) throw new Exception(name + "：文件是空的");
        if (body.length > 200000) throw new Exception(name + "：文件太大（上限 200KB）");
        int sum = 0;
        for (byte b : body) sum += (b & 0xff);
        sum &= 0x7fffffff;

        String urlStr = "http://" + host + "/upload?name=" + enc(name)
                + "&size=" + body.length + "&sum=" + sum
                + "&batch=" + enc(batchId) + "&idx=" + idx + "&total=" + total;
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(15000);
        conn.setFixedLengthStreamingMode(body.length);
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        String resp;
        int code;
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }
            code = conn.getResponseCode();
            resp = readResp(conn);
        } finally {
            conn.disconnect();
        }
        boolean ok = code >= 200 && code < 300 && resp.contains("UPDATED");
        if (!ok) {
            String tip = "";
            if (total > 1 && idx > 0) {
                tip = "\n（若板子是 v4.5 旧上传器：它每收一个文件就重启，多选会在第 2 个文件断开；"
                        + "请先用「单文件」方式传一次 config_ap.py 把板上传器升到 v4.6，再回来多选。）";
            }
            throw new Exception("板子没有返回 UPDATED（" + name + "）。\n板子返回：" + brief(resp) + tip);
        }
    }

    private byte[] readAll(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("打不开文件");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String readResp(HttpURLConnection conn) {
        try {
            InputStream in = conn.getInputStream();
            if (in == null) return "";
            byte[] b = new byte[Math.min(2048, in.available() > 0 ? in.available() : 2048)];
            int n = in.read(b);
            in.close();
            return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8) : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void showError(String title, String message) {
        try {
            new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                    .setPositiveButton("知道了", null).show();
        } catch (Exception ignored) {}
    }

    private static String brief(String s) {
        if (s == null) return "";
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() > 160 ? one.substring(0, 160) + "..." : one;
    }

    private static String enc(String s) throws Exception {
        return java.net.URLEncoder.encode(s, "UTF-8");
    }
}
