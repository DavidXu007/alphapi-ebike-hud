"""维护模式：板子开热点 + 手机配网 / 更新板子程序（应用层 .py）。

进入方式：开机时长按 A 键 1.5s（无菜单，直接进本模式）。
手机连热点 EbikeHUD-Setup（密码 12345678）后：
  - 配网：浏览器打开 192.168.4.1 填 SSID/密码，写 /wifi.txt 并重启；
  - 更新程序：桥接 App 把本地 .py POST 到 /upload?name=xx.py&size=N&sum=S，
    板子流式写临时文件→边收边校验→分块回读→原子替换→重启（只占几 KB 内存）。

安全边界：只允许更新白名单内的应用文件（vfs 区），
不碰 factory 分区里的 MicroPython 系统本体——那必须 USB 烧录。

设计约束：
- 屏幕只能显示 ASCII，所有屏显文字用英文。
- 网页用纯 ASCII HTML，避免 GB2312/UTF-8 字库问题。
- 不依赖任何第三方库，只用 machine/network/usocket/time 和 _board。
"""

import time
import usocket
import network
import machine

try:
    import _board as B
except Exception:
    B = None

AP_SSID = "EbikeHUD-Setup"
AP_PASSWORD = "12345678"
WIFI_CONF = "/wifi.txt"

# 允许通过 App 更新的应用层文件白名单（全部在 vfs 区，不含系统/引导文件）
UPDATABLE = {
    "main.py": "/main.py",
    "hud.py": "/hud.py",
    "config_ap.py": "/config_ap.py",
    "_board.py": "/lib/_board.py",
    "_zh.py": "/lib/_zh.py",
    "_font6x12.py": "/lib/_font6x12.py",
    "_fontbig.py": "/apps/_fontbig.py",
    "wifi.txt": "/wifi.txt",
}

FORM_HTML = (
    "<!doctype html><html><head><meta charset='utf-8'>"
    "<meta name='viewport' content='width=device-width,initial-scale=1'>"
    "<title>EbikeHUD WiFi Setup</title>"
    "<style>body{font-family:sans-serif;margin:24px;max-width:420px}"
    "input,button{font-size:18px;padding:8px;width:100%;box-sizing:border-box;margin:6px 0}"
    "button{background:#07c;color:#fff;border:0;border-radius:4px}</style></head><body>"
    "<h2>EbikeHUD WiFi Setup</h2>"
    "<p>Enter YOUR phone hotspot name and password. "
    "The board will save it and reboot.</p>"
    "<form action='/save' method='get'>"
    "<label>Hotspot name (SSID)</label><input name='ssid' required><br>"
    "<label>Hotspot password</label><input name='pwd' type='password'><br>"
    "<button type='submit'>SAVE &amp; REBOOT</button></form>"
    "<p style='color:#888;font-size:13px'>Note: use 2.4GHz hotspot. "
    "ESP32-S2 does not support 5GHz.</p>"
    "<p style='color:#888;font-size:13px'>To update the HUD program (.py files), "
    "use the EbikeBridge App -&gt; Wifi Setup -&gt; Update Board Program.</p></body></html>"
)

OK_HTML = (
    "<!doctype html><html><head><meta charset='utf-8'>"
    "<meta name='viewport' content='width=device-width,initial-scale=1'>"
    "<title>Saved</title></head><body>"
    "<h2>SAVED</h2><p>WiFi config written to /wifi.txt.</p>"
    "<p>The board is rebooting now. Turn ON your phone hotspot, "
    "then wait about 15 seconds.</p></body></html>"
)

ERR_HTML = (
    "<!doctype html><html><head><meta charset='utf-8'><title>Error</title></head>"
    "<body><h2>ERROR</h2><p>Empty SSID. Please go back and try again.</p>"
    "<p><a href='/'>Back</a></p></body></html>"
)

UPLOAD_OK_HTML = (
    "<!doctype html><html><head><meta charset='utf-8'><title>Updated</title></head>"
    "<body><h2>UPDATED</h2><p>Program written and verified. Rebooting now.</p></body></html>"
)

UPLOAD_ERR_HTML = (
    "<!doctype html><html><head><meta charset='utf-8'><title>Error</title></head>"
    "<body><h2>UPLOAD ERROR</h2><p id='e'>Failed.</p></body></html>"
)

UPLOAD_PART_HTML = (
    "<!doctype html><html><head><meta charset='utf-8'><title>Staged</title></head>"
    "<body><h2>UPDATED</h2><p>Staged %d/%d, waiting for next file.</p></body></html>"
)

# v4.6 批量上传（App 多选一次更新）：每个文件先写 <目标>.tmp 并校验，暂存在内存里；
# 最后一个文件（idx == total-1）也校验通过后才统一 os.rename 并重启一次。
# 中途任何一步失败：删光所有已暂存的 .tmp，原文件一个都不动。
BATCH = {"id": "", "items": []}


def _batch_discard():
    """丢弃当前批次：删掉已暂存的 .tmp，清空状态。"""
    import os
    for tmp, _target in BATCH["items"]:
        try:
            os.remove(tmp)
        except Exception:
            pass
    BATCH["items"] = []
    BATCH["id"] = ""


def _batch_commit():
    """把本批次所有 .tmp 按上传顺序改名生效（App 端按 config_ap→库→hud→main 排序）。"""
    import os
    items = BATCH["items"]
    for i in range(len(items)):
        tmp, target = items[i]
        try:
            os.rename(tmp, target)
        except Exception:
            # 改名失败：删掉还没改的 tmp，已改的无法自动回退（同分区改名几乎不会失败）
            for j in range(i, len(items)):
                try:
                    os.remove(items[j][0])
                except Exception:
                    pass
            BATCH["items"] = []
            BATCH["id"] = ""
            raise
    BATCH["items"] = []
    BATCH["id"] = ""


def _cleanup_tmp():
    """启动时清理上次中断遗留的 .tmp（断电 / App 半途退出）。"""
    import os
    for target in UPDATABLE.values():
        try:
            os.remove(target + ".tmp")
        except Exception:
            pass


def _unquote_plus(s):
    """Decode percent-escaped UTF-8 query value with '+' as space."""
    out = bytearray()
    i = 0
    while i < len(s):
        c = s[i]
        if c == "+":
            out.append(32)
            i += 1
        elif c == "%" and i + 2 < len(s):
            try:
                out.append(int(s[i + 1:i + 3], 16))
                i += 3
            except Exception:
                for b in c.encode("utf-8"):
                    out.append(b)
                i += 1
        else:
            for b in c.encode("utf-8"):
                out.append(b)
            i += 1
    try:
        return out.decode("utf-8")
    except Exception:
        return out.decode("utf-8", "ignore")


def _parse_query(req_line):
    """Return dict from a 'GET /save?ssid=..&pwd=.. HTTP/1.1' line."""
    result = {}
    if "?" not in req_line:
        return result
    query = req_line.split("?", 1)[1].split(" ", 1)[0]
    for pair in query.split("&"):
        if "=" not in pair:
            continue
        k, v = pair.split("=", 1)
        result[_unquote_plus(k)] = _unquote_plus(v)
    return result


def _http_response(conn, body):
    head = (
        "HTTP/1.1 200 OK\r\n"
        "Content-Type: text/html; charset=utf-8\r\n"
        "Content-Length: %d\r\n"
        "Connection: close\r\n\r\n" % len(body)
    )
    try:
        conn.sendall(head + body)
    except Exception:
        pass


def _recv_chunk(conn, n):
    """读 1..n 字节；超时 / 断开返回 b''。"""
    try:
        return conn.recv(n)
    except Exception:
        return b""


def _handle_upload_with_prefix(conn, prefix, disp):
    """POST /upload?name=xx.py&size=N&sum=S  body=raw bytes.

    prefix is the bytes already consumed by the main recv(2048) — may contain
    the whole header and part of the body.

    v4.6（12-29）：支持批量（App 多选一次更新）。URL 可带
    batch=<批次号>&idx=<第几个,0起>&total=<总数>：
      - 每个文件照旧流式写 <目标>.tmp + 校验和 + 分块回读，但先不改名，暂存 BATCH；
      - 最后一个（idx == total-1）也校验通过后，统一 os.rename 全部生效，
        返回 True（主循环画 PROGRAM UPDATED 后重启一次）；
      - 前面几个返回 False（不重启，只回「UPDATED / Staged i/n」），App 继续传下一个；
      - 任一步失败：删光已暂存 .tmp，原文件不动；不带 batch 参数则是原来的单文件模式。

    v4.5（12-29）：改成「边收边写」的流式处理，内存只用几 KB。
    旧写法先把整个 body 拼进 bytearray（hud.py 30KB）再整份回读校验；
    板子堆不够会 MemoryError → 连接直接断开（App 只看到 Connection reset）。
    现在：读完 header 就 open(tmp, 'wb')，每收到一块 ≤1024 字节就写盘并累加
    校验和；收满 size 字节且校验和对 → 分块回读再校验一次（O(1) 内存）→
    os.rename 原子替换。任何一步失败都删 tmp、返回带原因的错误页，原文件不动。
    """
    import os
    # 先把 header 收完整（主循环第一次 recv 只给了 1..2048 字节，可能连请求行
    # 都没收全；必须先拼到 \r\n\r\n 再解析 URL 参数，否则会误报 Bad name）。
    header = bytearray(prefix)
    conn.settimeout(8)
    at = -1
    while True:
        # 注意：MicroPython 的 bytearray 没有 .find（CPython 有）——只在 bytes 上 find。
        # 先用 in 判断（bytearray 支持），再转 bytes 定位，避免板端 AttributeError。
        if b"\r\n\r\n" in header:
            at = bytes(header).find(b"\r\n\r\n")
            if at >= 0:
                break
        try:
            b = conn.read(1)
        except Exception:
            b = b""
        if not b or len(header) > 8192:
            _http_response(conn, UPLOAD_ERR_HTML.replace("Failed.", "Bad headers."))
            return False
        header.extend(b)

    first_line = bytes(header[:at]).split(b"\r\n", 1)[0].decode("utf-8", "ignore")
    q = _parse_query(first_line)
    name = q.get("name", "").strip()
    try:
        size = int(q.get("size", "-1"))
        want_sum = int(q.get("sum", "-1"))
    except Exception:
        size, want_sum = -1, -1

    target = UPDATABLE.get(name)
    if target is None or size < 0 or size > 200000 or want_sum < 0:
        _http_response(conn, UPLOAD_ERR_HTML.replace("Failed.", "Bad name or params."))
        return False

    # v4.6 批量参数（可选）：batch=批次号，idx=0..total-1，total=本轮文件总数
    batch_id = q.get("batch", "").strip()
    try:
        idx = int(q.get("idx", "-1"))
        total = int(q.get("total", "-1"))
    except Exception:
        idx, total = -1, -1
    if batch_id:
        if idx < 0 or total < 1 or idx >= total or total > len(UPDATABLE):
            _http_response(conn, UPLOAD_ERR_HTML.replace("Failed.", "Bad batch params."))
            return False

    split_at = at + 4
    body_left = bytes(header[split_at:]) if len(header) > split_at else b""
    header = None

    tmp = target + ".tmp"
    fh = None
    staged = False
    try:
        fh = open(tmp, "wb")
        got = 0
        got_sum = 0
        if body_left:
            if len(body_left) > size:
                body_left = body_left[:size]
            fh.write(body_left)
            got_sum += sum(body_left)
            got += len(body_left)
            body_left = None
        conn.settimeout(10)
        while got < size:
            chunk = _recv_chunk(conn, min(1024, size - got))
            if not chunk:
                break
            fh.write(chunk)
            got_sum += sum(chunk)
            got += len(chunk)
        fh.close()
        fh = None
        if got != size:
            raise ValueError("short read")
        if (got_sum & 0x7fffffff) != want_sum:
            raise ValueError("checksum mismatch")
        # 分块回读校验（防写 Flash 出错），每次只占 1KB
        rsum = 0
        rlen = 0
        with open(tmp, "rb") as rf:
            while True:
                blk = rf.read(1024)
                if not blk:
                    break
                rlen += len(blk)
                rsum += sum(blk)
        if rlen != size or (rsum & 0x7fffffff) != want_sum:
            raise ValueError("verify failed")
        if batch_id:
            if idx == 0:
                _batch_discard()             # 新批次开头：清掉上一次没传完的残渣
                BATCH["id"] = batch_id
            if batch_id != BATCH["id"] or idx != len(BATCH["items"]):
                raise ValueError("batch order")
            BATCH["items"].append((tmp, target))
            if idx + 1 < total:
                staged = True
            else:
                _batch_commit()              # 最后一个也齐了：统一改名生效
        else:
            os.rename(tmp, target)
    except Exception as exc:
        try:
            if fh is not None:
                fh.close()
        except Exception:
            pass
        try:
            os.remove(tmp)
        except Exception:
            pass
        if batch_id:
            _batch_discard()                 # 整批回滚：已暂存的全删，原文件不动
        _http_response(conn, UPLOAD_ERR_HTML.replace(
            "Failed.", str(exc)[:60] or "write failed"))
        return False

    if staged:
        _http_response(conn, UPLOAD_PART_HTML % (idx + 1, total))
        _draw(disp, "PART %d/%d OK" % (idx + 1, total), name,
              "Keep phone on AP", "Next: send next", "file from App")
        return False

    _http_response(conn, UPLOAD_OK_HTML)
    _draw(disp, "PROGRAM UPDATED", name, "Rebooting...", "New code active", "in ~5 sec")
    return True


def _draw(disp, line1, line2="", line3="", line4="", line5="", line6=""):
    if disp is None:
        return
    try:
        disp.clear(B.BLACK)
        B.text(disp.fb, line1, 8, 6, B.CYAN, scale=2)
        for i, text in enumerate((line2, line3, line4, line5, line6)):
            if text:
                B.text(disp.fb, text, 8, 33 + i * 16,
                       B.WHITE if i % 2 == 0 else B.YELLOW)
        disp.show()
    except Exception:
        pass


def _start_ap():
    ap = network.WLAN(network.AP_IF)
    ap.active(True)
    try:
        ap.config(essid=AP_SSID, password=AP_PASSWORD,
                  authmode=network.AUTH_WPA_WPA2_PSK)
    except Exception:
        try:
            ap.config(essid=AP_SSID, password=AP_PASSWORD)
        except Exception:
            pass
    ap.config(channel=1)
    for _ in range(50):
        if ap.active():
            break
        time.sleep_ms(100)
    return ap


def run(disp=None):
    """Blocking: serve the setup page until WiFi config is saved, then reboot."""
    if B is not None and disp is None:
        try:
            disp = B.Display()
        except Exception:
            disp = None

    _draw(disp, "MAINTENANCE", "1 PHONE WIFI ->", AP_SSID,
          "   PWD " + AP_PASSWORD, "2 OPEN EBIKE APP", "  3 SETUP / UPDATE")

    ap = _start_ap()
    try:
        ip = ap.ifconfig()[0]
    except Exception:
        ip = "192.168.4.1"
    _draw(disp, "MAINTENANCE", "1 PHONE WIFI ->", AP_SSID,
          "   PWD " + AP_PASSWORD, "2 OPEN EBIKE APP", "  " + ip)

    # v4.6：清掉上次批量中断（断电/退出）遗留的 .tmp；内存里的批次状态也归零
    BATCH["items"] = []
    BATCH["id"] = ""
    _cleanup_tmp()

    server = usocket.socket(usocket.AF_INET, usocket.SOCK_STREAM)
    server.setsockopt(usocket.SOL_SOCKET, usocket.SO_REUSEADDR, 1)
    server.bind(("0.0.0.0", 80))
    server.listen(2)
    server.settimeout(1)

    while True:
        try:
            conn, addr = server.accept()
        except Exception:
            continue

        done = False
        reboot_msg = None
        try:
            conn.settimeout(8)
            data = conn.recv(2048)
            text = data.decode("utf-8", "ignore")
            first = text.split("\r\n", 1)[0]
            if first.startswith("POST /upload") or "/upload" in first:
                # 注意：此时 2048 字节里可能已含部分 body，交给 handler 处理
                try:
                    done = _handle_upload_with_prefix(conn, data, disp)
                except Exception as exc:
                    print("upload error:", exc)
                    _http_response(conn, UPLOAD_ERR_HTML.replace(
                        "Failed.", str(exc)[:40] or "internal error"))
                    done = False
                if done:
                    reboot_msg = ("PROGRAM UPDATED", "Rebooting now",
                                  "New code active", "in ~5 sec")
            elif "/save" in first:
                q = _parse_query(first)
                ssid = q.get("ssid", "").strip()
                pwd = q.get("pwd", "")
                if ssid:
                    try:
                        with open(WIFI_CONF, "w") as fh:
                            fh.write(ssid + "\n")
                            fh.write(pwd + "\n")
                        done = True
                    except Exception as exc:
                        print("write wifi.txt failed:", exc)
                _http_response(conn, OK_HTML if done else ERR_HTML)
                if done:
                    reboot_msg = ("SAVED", "Rebooting...", "NOW turn ON your",
                                  "phone hotspot (2.4G)", "then wait ~15 sec")
            else:
                _http_response(conn, FORM_HTML)
        except Exception as exc:
            print("http error:", exc)
        finally:
            try:
                conn.close()
            except Exception:
                pass

        if done:
            if reboot_msg:
                _draw(disp, *reboot_msg)
            try:
                server.close()
            except Exception:
                pass
            time.sleep(2)
            machine.reset()
