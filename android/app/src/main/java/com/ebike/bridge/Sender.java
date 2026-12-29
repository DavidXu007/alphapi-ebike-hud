package com.ebike.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

/** 把解析后的字段打包成 key=value 文本，UDP 发到板子（协议 v3）。 */
public class Sender {
    private static final String TAG = "EbikeBridge";
    private static final String PREFS = "ebike_bridge";
    private static final String KEY_IP = "board_ip";
    private static final String KEY_PORT = "board_port";
    private static final String DEFAULT_IP = "192.168.43.1";
    private static final int DEFAULT_PORT = 7777;

    private static DatagramSocket socket;
    private static InetAddress cachedAddr;
    private static String cachedIp = "";
    private static volatile String discoveredIp = "";   // 板子上报的 IP
    private static volatile long discoveredAt = 0;
    private static volatile boolean discoveryRunning = false;
    private static final int DISCOVERY_PORT = 7778;

    /** 主线程只负责入队，网络发送在子线程。msg 为已拼好的 key=value 串。 */
    static synchronized void send(Context c, String msg) {
        final String msgCopy = msg;
        new Thread(new Runnable() {
            @Override
            public void run() {
                doSend(c.getApplicationContext(), msgCopy);
            }
        }, "udp-sender").start();
    }

    /** 板子开机后向 7778 发 "HELLO <自己的IP>"，App 自动记住它。
     *  解决手机热点每次给板子分配不同 IP、写死地址失效的问题。 */
    static synchronized void startDiscovery(Context c) {
        if (discoveryRunning) return;
        discoveryRunning = true;
        final Context app = c.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                DatagramSocket ds = null;
                try {
                    ds = new DatagramSocket(DISCOVERY_PORT);
                    ds.setReuseAddress(true);
                    byte[] buf = new byte[128];
                    while (true) {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        ds.receive(pkt);
                        String s = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
                        if (s.startsWith("HELLO")) {
                            String ip = pkt.getAddress().getHostAddress();
                            discoveredIp = ip;
                            discoveredAt = System.currentTimeMillis();
                            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                                    .edit().putString(KEY_IP, ip).apply();
                            Log.i(TAG, "discovered board at " + ip + " -> resend full state");
                            // 板子刚上线：立刻把当前完整状态补发一帧。
                            // 否则要等下一次 GPS/通知变化才有包，板子开机时会一直停在横杠。
                            BridgeState.resend(app);
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "discovery stopped", e);
                } finally {
                    if (ds != null) ds.close();
                    discoveryRunning = false;
                }
            }
        }, "board-discovery");
        t.setDaemon(true);
        t.start();
    }

    private static void doSend(Context c, String msg) {
        try {
            SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            // 已知板子 IP（HELLO 学到 / 配置值）——保留单播，双保险。
            // 但不再依赖它：下面还会向本机所有网段的广播地址各发一份，
            // 这样换手机/换热点/板子换 IP 时，即使 HELLO 丢失也不会失联。
            String ip;
            if (!discoveredIp.isEmpty()
                    && System.currentTimeMillis() - discoveredAt < 30000) {
                ip = discoveredIp;
            } else {
                ip = p.getString(KEY_IP, DEFAULT_IP);
            }
            int port = p.getInt(KEY_PORT, DEFAULT_PORT);
            byte[] data = msg.getBytes("UTF-8");

            synchronized (Sender.class) {
                if (socket == null) {
                    socket = new DatagramSocket();
                    // 允许发子网广播，否则 send 到 x.x.x.255 会抛 Permission denied
                    try { socket.setBroadcast(true); } catch (Exception ignore) {}
                }

                // 目标去重：单播 IP + 本机所有活跃网段的广播地址
                Set<InetAddress> targets = collectBroadcastTargets();
                try { targets.add(InetAddress.getByName(ip)); } catch (Exception ignore) {}

                for (InetAddress target : targets) {
                    DatagramPacket pkt = new DatagramPacket(data, data.length, target, port);
                    socket.send(pkt);
                }
            }
            Log.i(TAG, "UDP -> " + ip + ":" + port + " (+" + broadcastCount() + " bc) " + msg);
        } catch (Exception e) {
            Log.e(TAG, "send fail", e);
        }
    }

    /** 枚举本机所有活跃网卡的 IPv4 广播地址，用于兜底发现板子。
     *  用 InterfaceAddress.getBroadcast()；部分机型返回 null 时用 掩码按位或 兜底。 */
    private static Set<InetAddress> collectBroadcastTargets() {
        Set<InetAddress> set = new HashSet<InetAddress>();
        LAST_BC_COUNT = 0;
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) return set;
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress bc = ia.getBroadcast();
                    if (bc != null) {
                        set.add(bc);
                    } else {
                        InetAddress host = ia.getAddress();
                        short prefix = ia.getNetworkPrefixLength();
                        if (host != null && prefix >= 0 && prefix < 32) {
                            byte[] h = host.getAddress();
                            if (h.length == 4) {
                                int mask = prefix == 0 ? 0 : (0xFFFFFFFF << (32 - prefix));
                                int v = ((h[0] & 0xFF) << 24) | ((h[1] & 0xFF) << 16)
                                        | ((h[2] & 0xFF) << 8) | (h[3] & 0xFF);
                                v |= ~mask;
                                try {
                                    set.add(InetAddress.getByName(
                                            ((v >>> 24) & 0xFF) + "." + ((v >>> 16) & 0xFF)
                                                    + "." + ((v >>> 8) & 0xFF) + "." + (v & 0xFF)));
                                } catch (Exception ignore) {}
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "collectBroadcastTargets", e);
        }
        LAST_BC_COUNT = set.size();
        return set;
    }

    private static volatile int LAST_BC_COUNT = 0;
    private static int broadcastCount() { return LAST_BC_COUNT; }

    /** 把 key=value 片段拼起来（跳过空值）。 */
    static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String s : parts) {
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append('&');
            sb.append(s);
        }
        return sb.toString();
    }

    static String kv(String k, int v) { return k + "=" + v; }
    static String kv(String k, String v) { return k + "=" + safe(v); }
    static String kvHex(String k, String v) { return k + "=" + gbHex(v); }

    private static String safe(String s) {
        if (s == null) return "";
        return s.replace("&", " ").replace("=", " ").replace("\n", " ").trim();
    }

    /** 中文字符串 -> GB2312 字节的十六进制串（板端 hex 解码后交 _zh 渲染）。
     *  MicroPython 无法做 UTF-8→GB2312 转换，所以在手机端转好。 */
    static String gbHex(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            byte[] b = s.getBytes("GB2312");
            StringBuilder sb = new StringBuilder(b.length * 2);
            for (byte x : b) {
                int v = x & 0xFF;
                sb.append(Character.forDigit(v >>> 4, 16));
                sb.append(Character.forDigit(v & 0x0F, 16));
            }
            return sb.toString().toUpperCase();
        } catch (Exception e) {
            return "";
        }
    }
}
