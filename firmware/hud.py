"""AlphaPi One S · 骑行 HUD 显示程序（v4.9：连接进度页 + 导航页全程信息大字；③高德超时 30→15s）

UDP 监听 7777，接收手机桥接 App 发来的字段，全屏大字显示：
  上半：左=车速  右=行进方向(方位)
  下半：当前灯秒数 + 左转灯秒数 + 当前道路名

数据格式（UTF-8 文本，& 分隔 key=value）：
  speed=38&dir=90&light=1&countdown=18&next=25&nextlight=2&roadh=CEF7B5A5
        &mode=1&turn=D7F3D7AA&seg=333030C3D7&nextroadh=...&rdist=4094&rtime=940
        &eta=...&amap=0
    speed     车速 km/h（CUR_SPEED）
    dir       方位角，正北 0 顺时针（CAR_DIRECTION）；-1 无
    light     当前灯 0=未知 1=红 2=绿 3=黄
    countdown 当前灯剩余秒数
    next      左转灯秒数（同一路口另一方向，-1 无）
    nextlight 左转灯状态 0/1/2/3
    roadh     当前道路名 GB2312 十六进制串
    road      道路名 ASCII 兜底（调试用）
    mode      0=巡航(漫游) 1=导航，决定自动切页（手机端按官方 TYPE 字段判定）
    icon      高德原始转向图标编号，调试页显示，用于实机校准转向词
    turn      转向动作词 GB2312 hex（导航页，2 字词）
    seg       路口距离文本 GB2312 hex（导航页，数字部分板端单独放大）
    nextroadh 下一路名 GB2312 hex（导航页）
    rdist     到目的地全程剩余距离，米（v4.5 R01，<0 不显示）
    rtime     到目的地预计剩余时间，秒（v4.5 R01，<0 不显示）
    eta       高德 ETA 文案 GB2312 hex（v4.5 R01，备用，板端不显示）
    amap      App 距最近一次收到高德广播的秒数（v4.5 R02，-1=从未收到；
              旧版 App 不带此字段时第③步自动放行，等同旧行为）

    注意：不传时间。按用户要求只显示 车速/方向/红绿灯/导航信息 + 到目的地距离/时间。

v4.5（2026-12-29）：
  R02  连接进度页 draw_connect()：①WiFi ②桥接 App ③高德数据 三步打勾，
       全 OK 保持 1.5 秒自动进 HUD；任一断链退回本页（持续检测，不只开机判一次）。
  R03  WiFi 改非阻塞：run(wlan=...) 由 main.py 在开机图期间发起，本文件轮询
       isconnected()，未连上每 5 秒重发 connect()；不再调用阻塞版 wifi_connect()。
  R01  导航页行3两行：上=方位+下一路名(16px)，下=「12.3km 25分」全程剩余距离/时间(大字)。
  v4.8 R01 可读性：为把「4.1km 16分」从 6x12 小字(墨迹 8px 高)明显放大，
       行3 改为上排 16px 方位/下一路名、下排 ftext 24px 数字 + 大字单位/「分」；
       原有六项信息(读秒/灯色/车速/转向词/路口距离/方位/下一路名)一项不少。
  v4.9 R02 阈值：③高德数据超时 CONN_AMAP_MAX_AGE 30s -> 15s（实测「强行关掉高德进程后
       要等约 30 秒才退回连接页，太久」；高德正常 1s 一帧，15s 仍是 15 倍余量，不会误退）。

交互：
  默认开机进连接进度页 -> 三勾齐自动进 HUD（由 /main.py 决定）
  HUD 运行中：A/B = HUD/导航页 翻页；D 短按 = 回待机
  开机长按 A(1.5s) = 维护模式（配网 / 更新板端程序），见 main.py

运行（临时）：
  python -m mpremote connect COM7 run firmware/hud.py
"""

import _board as B
import _zh
import _fontbig as F
import time
import usocket

PORT = 7777

# ---------- v4.5 R02：连接进度（三步打勾）判定参数 ----------
CONN_APP_TIMEOUT_MS = 6000     # ② 桥接 App：超过这么久没收到任何 UDP 帧判断开（心跳 1s × 6 容差）
CONN_AMAP_MAX_AGE = 15         # ③ 高德数据：App 上报 amap（秒）超过这么久判断开（v4.9：30→15；高德约 1s 一帧，15 倍余量）
CONN_READY_HOLD_MS = 1500      # 三勾齐后保持显示 1.5s（让人看清三勾齐了）再进 HUD
CONN_WIFI_RETRY_MS = 5000      # ① WiFi 还没连上时，每 5s 重发一次 connect()

# 方位：正北 0 顺时针；中文用 GB2312 字节串供 _zh.draw 渲染
DIRS = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"]
DIRS_ZH = [
    b"\xb1\xb1",             # 北
    b"\xb6\xab\xb1\xb1",     # 东北
    b"\xb6\xab",             # 东
    b"\xb6\xab\xc4\xcf",     # 东南
    b"\xc4\xcf",             # 南
    b"\xce\xf7\xc4\xcf",     # 西南
    b"\xce\xf7",             # 西
    b"\xce\xf7\xb1\xb1",     # 西北
]
HEXDIGITS = "0123456789ABCDEF"

state = {
    "speed": -1, "dir": -1,
    "light": 0, "countdown": -1,
    "next": -1, "nextlight": 0,
    "road": "", "roadh": "",
    "mode": 0,          # 0 巡航(漫游) 1 导航
    "icon": -1,         # 高德原始转向图标编号（调试页显示，用于校准转向词）
    "turn": "",         # 转向词 GB2312 hex
    "seg": "",          # 路口距离文本 GB2312 hex
    "nextroadh": "",    # 下一路名 GB2312 hex
    "rdist": -1,        # v4.5 R01：到目的地全程剩余距离（米），<0 无
    "rtime": -1,        # v4.5 R01：到目的地预计剩余时间（秒），<0 无
    "eta": "",          # v4.5 R01：高德 ETA 文案 GB2312 hex（备用，不显示）
    "amap": -1,         # v4.5 R02：App 距最近一次收到高德广播的秒数，-1 从未
    "amap_seen": False, # 收到过带 amap 字段的帧 = 新版 App；旧版 App 不带 → 第③步放行
    "updates": 0, "last_rx": 0,
    "raw_light": "", "raw_navi": "",
}

# v4.5 R02：连接状态（WiFi / 桥接 App / 高德数据 三步进度）
conn = {
    "wlan": None, "ssid": "", "pwd": "", "cfg": False,
    "wifi": False, "app": False, "amap": False,
    "ip": "", "gateway": "",
    "ready_at": -1, "last_retry": 0,
}
demo = False
demo_tick = 0
debug = False
page = 0              # 0=HUD 页  1=导航页（A/B 翻页）
PAGES = ("HUD", "NAVI")


def parse_payload(msg):
    out = {}
    for part in msg.split("&"):
        if "=" not in part:
            continue
        k, v = part.split("=", 1)
        k = k.strip()
        if k in ("speed", "dir", "light", "countdown", "next", "nextlight", "mode", "icon",
                 "rdist", "rtime", "amap"):
            try:
                out[k] = int(float(v))
            except Exception:
                pass
        else:
            out[k] = v.strip()
    return out


def apply(fields):
    for k in ("speed", "dir", "light", "countdown", "next", "nextlight",
              "road", "roadh", "mode", "icon", "turn", "seg", "nextroadh",
              "rdist", "rtime", "eta", "amap"):
        if k in fields:
            state[k] = fields[k]
    if "amap" in fields:
        state["amap_seen"] = True
    if "light" in fields or "countdown" in fields or "next" in fields:
        state["raw_light"] = "&".join("%s=%s" % (k, state[k]) for k in
                                      ("light", "countdown", "next", "nextlight"))
    state["raw_navi"] = "spd=%s md=%s ic=%s" % (state["speed"], state["mode"], state["icon"])
    state["updates"] += 1
    state["last_rx"] = time.ticks_ms()


def load_wifi_cfg():
    """读 /wifi.txt（第一行 SSID 第二行密码）到 conn，供连接重试用。"""
    conn["ssid"] = ""
    conn["pwd"] = ""
    try:
        with open(B.WIFI_CONF) as fh:
            conn["ssid"] = fh.readline().strip()
            conn["pwd"] = fh.readline().strip()
    except Exception:
        pass
    conn["cfg"] = bool(conn["ssid"])


def wifi_start():
    """非阻塞发起 WiFi 连接，返回 wlan（此时可能仍在连接）。

    单独运行本文件（没经 main.py）时用；板端正常启动由 main.py 在开机图
    期间发起并传 wlan= 进来。连没连上交给主循环轮询 isconnected()。
    """
    load_wifi_cfg()
    try:
        import network
        wlan = network.WLAN(network.STA_IF)
        wlan.active(True)
        if not wlan.isconnected() and conn["ssid"]:
            wlan.connect(conn["ssid"], conn["pwd"])
        return wlan
    except Exception:
        return None


def conn_steps(now):
    """R02 三步判定 → (wifi_ok, app_ok, amap_ok)。

    ① WiFi：wlan.isconnected()（由主循环轮询写入 conn["wifi"]）
    ② App ：收到任意 UDP 帧（心跳 1s 重发全量帧，任意帧≈App 活着且链路通）
    ③ 高德：帧里 amap（App 距最近一次收到高德广播的秒数）在 CONN_AMAP_MAX_AGE（v4.9：15s）内；
             旧版 App 不带 amap 字段 → 自动放行（不卡第③步，等同旧行为）
    """
    wifi = bool(conn["wifi"])
    app = (wifi and bool(state["last_rx"])
           and time.ticks_diff(now, state["last_rx"]) <= CONN_APP_TIMEOUT_MS)
    if not app:
        amap = False
    elif state["amap_seen"]:
        amap = 0 <= state["amap"] <= CONN_AMAP_MAX_AGE
    else:
        amap = True
    return wifi, app, amap


def dir_label(deg):
    if deg is None or deg < 0:
        return "--", None
    idx = int((deg % 360) / 45 + 0.5) % 8
    return DIRS[idx], DIRS_ZH[idx]


def unhex(s):
    """把十六进制字符串解成 bytes（道路名 GB2312）。"""
    out = bytearray()
    s = s.upper()
    i = 0
    while i + 1 < len(s):
        h = HEXDIGITS.find(s[i])
        l = HEXDIGITS.find(s[i + 1])
        if h < 0 or l < 0:
            break
        out.append((h << 4) | l)
        i += 2
    return bytes(out)


def ftext(fb, s, x, y, fg, scale=1, bold=0):
    """用板载 _fontbig（15x24 Arial Bold）画数字/符号。

    v4.2：bold>0 时把每个笔画点扩成 (scale+bold) 见方，字更粗、远距离更清晰。
    字符步进仍按 scale 计算，相邻字不会被挤走。
    """
    ox = x
    dot = scale + bold
    for ch in s:
        idx = F.CHARS.find(ch)
        if idx < 0:
            idx = F.CHARS.find("?")
        if idx < 0:
            continue
        base = idx * F.CH
        for row in range(F.CH):
            bits = F.DATA[base + row]
            col = 0
            while col < F.CW:
                if bits & (1 << (F.CW - 1 - col)):
                    fb.fill_rect(ox + col * scale, y + row * scale, dot, dot, fg)
                col += 1
        ox += F.CW * scale
    return ox - x


def fwidth(s, scale=1):
    return len(s) * F.CW * scale


def zh_bold(fb, codes, x, y, fg, scale=1, bold=1):
    """v4.2：HZK16 是细宋体，这里逐点膨胀加粗（每点扩成 scale+bold 见方）。

    _zh.draw 走字形缓存很快但字细；这里直接读 _zh.glyph 的点阵自己画，
    仅在地名/方位这种短文本上用，代价可接受。codes 为 GB2312 字节串。
    """
    cx = x
    dot = scale + bold
    i = 0
    n = len(codes)
    while i + 1 < n:
        if codes[i] < 0xA1 or codes[i + 1] < 0xA1:
            cx += 8 * scale
            i += 1
            continue
        bits_all = _zh.glyph(codes[i], codes[i + 1])
        if bits_all:
            for row in range(16):
                bits = (bits_all[row * 2] << 8) | bits_all[row * 2 + 1]
                col = 0
                while col < 16:
                    if bits & (1 << (15 - col)):
                        fb.fill_rect(cx + col * scale, y + row * scale, dot, dot, fg)
                    col += 1
        cx += 16 * scale
        i += 2
    return cx - x


def light_color(status):
    if status == 1:
        return B.RED
    if status == 2:
        return B.GREEN
    if status == 3:
        return B.YELLOW
    return B.GREY


def road_codes():
    """优先用 GB2312 hex；否则退回 ASCII。"""
    if state["roadh"]:
        try:
            return unhex(state["roadh"])
        except Exception:
            pass
    r = state["road"] or ""
    return "".join(c for c in r[:16] if ord(c) < 128).encode()


def split_ascii(codes):
    """把 GB2312 字节串开头的 ASCII 数字/符号与后面的中文分开。
    _zh 字库不含 ASCII 字形，ASCII 需用 B.text/ftext 单独画。"""
    i = 0
    while i < len(codes) and codes[i] < 0xA1:
        i += 1
    head = "".join(chr(c) for c in codes[:i] if 32 <= c < 127)
    return head, codes[i:]


def draw(disp):
    """三分布局 v4.4（12-03 三轮反馈）：上半 车速|方向；中部 直行(左)|左转(右)；底部 路名整行。

    v4.4 相对 v4.3（只动巡航页中部）：
    - 恢复【左转灯】显示在右侧（同一路口的另一方向，非"下一灯"）：
      小字、红绿文字色、无色块，上方一个小"左"字做标识；
    - 直行两位数保留左色块，三位数去掉色块并把数字左移，
      避免与右侧左转双三位数时互相压字；
    - 上半车速/方位、底部地名、导航页均保持 v4.3 不变。
    """
    fb = disp.fb
    disp.clear(B.BLACK)

    # ---------- 上半：车速（左，加大视觉重量） y=0..50 ----------
    spd = state["speed"]
    spd_text = str(spd) if spd >= 0 else "--"
    spd_scale = 2 if len(spd_text) <= 2 else 1
    sw = ftext(fb, spd_text, 6, 0, B.WHITE, scale=spd_scale, bold=2)
    B.text(fb, "km/h", 8 + sw, 2 + 24 * spd_scale - 14, B.CYAN)

    # ---------- 上半：方位（右，细体大字、无英文、右对齐） ----------
    # 单字 scale=3（48px，吃满上半区）；双字 scale=2（32px）——
    # 两字放大到 96px 会压住左侧车速和 km/h，故双字降一档，仍为原生细体。
    en, zh = dir_label(state["dir"])
    if zh is not None:
        zs = 3 if len(zh) <= 2 else 2
        zw = _zh.width(zh, zs)
        _zh.draw(fb, zh, B.W - 4 - zw, 2 if zs == 3 else 4, B.YELLOW, scale=zs)
    else:
        B.text(fb, "--", 108, 8, B.DIM, scale=3)

    # 分隔线
    fb.fill_rect(4, 56, B.W - 8, 1, B.GREY)

    # ---------- 中部：直行灯（左，大字）+ 左转灯（右，小字）y=58..106 ----------
    # 直行：两位数保留左侧色块；三位数去掉色块、数字左移，
    # 给右侧左转让出空间——双三位数时两者仍有 >=14px 间隔，不互相压字。
    lc = light_color(state["light"])
    cd = state["countdown"]
    cd_text = str(cd) if cd >= 0 else "--"
    if len(cd_text) <= 2:
        fb.fill_rect(4, 60, 10, 42, lc)
        cd_x = 20
    else:
        cd_x = 4
    ftext(fb, cd_text, cd_x, 57, lc, scale=2, bold=1)

    # 左转：同一路口的另一方向（不是"下一灯"）。右侧小字、红绿文字色、无色块；
    # 数字上方画一个黄色小"左"字做标识，一眼能认出这是左转灯。
    # 单灯帧没有左转数据时 next=-1，整块不画。
    nx = state["next"]
    if nx >= 0:
        nc = light_color(state["nextlight"])
        nx_text = str(nx)
        nx_x = B.W - 4 - fwidth(nx_text, 1)   # 右对齐贴边
        ftext(fb, nx_text, nx_x, 76, nc, scale=1)
        # 黄色"左"字标识（GB2312 D7F3），放在数字上方、右对齐贴边。
        _zh.draw(fb, b"\xd7\xf3", B.W - 4 - 16, 57, B.YELLOW)

    # ---------- 底部：道路名一整行（原生细体，最多 9 汉字；不加分隔线） ----------
    codes = road_codes()
    if codes:
        head, zh = split_ascii(codes)
        x = 4
        if head:
            head = head[:6]
            B.text(fb, head, x, 113, B.CYAN)
            x += len(head) * 6 + 2
        if zh:
            _zh.draw(fb, zh[:18], x, 109, B.CYAN)

    disp.show()


FEN = b"\xb7\xd6"      # GB2312「分」


def fmt_dist(m):
    """全程剩余距离文本：<1000m 显示「850m」，>=1000m 显示「4.1km」（>=100km 不带小数）。"""
    if m < 0:
        return ""
    if m < 1000:
        return "%dm" % m
    km10 = (m + 50) // 100          # 0.1km 精度四舍五入
    if km10 >= 1000:
        return "%dkm" % ((km10 + 5) // 10)
    return "%d.%dkm" % (km10 // 10, km10 % 10)


def fmt_rtime(s):
    """预计剩余时间：秒 → 向上取整到分钟的数字串（「分」字由 draw_trip 单独画）。"""
    if s < 0:
        return ""
    mins = (s + 59) // 60
    if mins < 1:
        mins = 1
    if mins > 999:
        mins = 999
    return "%d" % mins


def split_dist(s):
    """把「4.1km」/「850m」拆成数字与单位两段（ftext 字库无 k/m）。"""
    i = 0
    while i < len(s) and s[i] != "k" and s[i] != "m":
        i += 1
    return s[:i], s[i:]


def draw_trip(fb, rdist, rtime):
    """v4.8 R01 可读性：导航页行3下排大字「4.1km 16分」（全程剩余距离 + 预计时间）。

    行3 上排 16px 方位/下一路名，下排整行留给本函数：
      数字用 ftext 24px 字格（墨迹 17px 高、15px/字），单位 km/m 用 B.text scale=2
      （24px 字格），「分」用 _zh 16px；整行右对齐到 x=156，左界 x=4，
      墨迹 y=105..121（底留白 ≥2px）。
    装不下时依次退化：带「分」→ 不带「分」→ 只留距离 → 去单位 → 缩短距离，
    任何情况不压字、不贴边。
    """
    right = B.W - 4          # 156
    xmin = 4
    dy = 102                 # 数字字格顶：ftext 墨迹 +3..+19 -> 105..121
    uy = 104                 # km/m 字格顶：B.text s2 墨迹 +2..+17 -> 106..121
    fy = 105                 # 「分」16px 字格顶：墨迹 +0..+13 -> 105..118
    gap = 8

    dist = fmt_dist(rdist)
    tmin = fmt_rtime(rtime) if rtime >= 0 else ""

    def dw(s):
        num, unit = split_dist(s)
        return fwidth(num, 1) + (1 if num and unit else 0) + len(unit) * 12

    def tw(t, fen):
        if not t:
            return 0
        return fwidth(t, 1) + ((2 + 16) if fen else 0)

    plan = None
    for fen in (True, False):
        w = dw(dist) + (gap + tw(tmin, fen) if tmin else 0)
        if right - w >= xmin:
            plan = (dist, tmin, fen, w)
            break
    if plan is None:
        w = dw(dist)
        if right - w >= xmin:
            plan = (dist, "", False, w)
    if plan is None:
        num, unit = split_dist(dist)
        cand = num + ("km" if unit else "")
        w = dw(cand)
        if right - w >= xmin:
            plan = (cand, "", False, w)
    if plan is None:
        cand = dist[:6]
        plan = (cand, "", False, dw(cand))
    dist, tmin, fen, w = plan

    x = right - w
    num, unit = split_dist(dist)
    if num:
        x += ftext(fb, num, x, dy, B.CYAN, scale=1)
    if unit:
        x += 1 if num else 0
        B.text(fb, unit, x, uy, B.CYAN, scale=2)
        x += len(unit) * 12
    if tmin:
        x += gap
        x += ftext(fb, tmin, x, dy, B.CYAN, scale=1)
        if fen:
            _zh.draw(fb, FEN, x + 2, fy, B.CYAN)


def draw_navi(disp):
    """导航页 v4（用户 2026-12-02 看预览图确认）：三行两列，读秒为第一屏最大字。

      行1  左=当前灯倒数读秒(48px/灯色)   右=当前车速(48px/白)
      行2  左=下一步转向(黄大字)          右=路口距离(白/右对齐)
      行3  上=方位(黄16px) + 下一路名(青16px)  下=全程距离/时间(青大字)
            （v4.8：为放大「4.1km 16分」，方位由 32px 改 16px 并上移与下一路名同排，
             腾出整行给 24px 大字；分隔线仍在 y=48/84，实测无重叠无裁切）
    """
    fb = disp.fb
    disp.clear(B.BLACK)

    # ---- 行1 y=0..48：左上 灯色读秒大字 | 右上 车速大字 ----
    lc = light_color(state["light"])
    cd = state["countdown"]
    cd_text = str(cd) if cd >= 0 else "--"
    if len(cd_text) <= 2:
        fb.fill_rect(6, 4, 12, 38, lc)          # 灯态色块
        cx = 22
    else:                                       # >99s：省色块、数字左移避让车速
        cx = 0
    ftext(fb, cd_text, cx, 0, lc, scale=2)      # v4.3：撤销加粗，恢复 v4.1 原生细体
    if len(cd_text) <= 2:
        B.text(fb, "s", cx + fwidth(cd_text, 2), 34, lc)

    spd = state["speed"]
    spd_text = str(spd) if spd >= 0 else "--"
    spd_scale = 2 if len(spd_text) <= 2 else 1
    spd_w = fwidth(spd_text, spd_scale)
    spd_y = 0 if spd_scale == 2 else 10
    ftext(fb, spd_text, B.W - 4 - spd_w, spd_y, B.WHITE, scale=spd_scale)

    fb.fill_rect(4, 48, B.W - 8, 1, B.GREY)

    # ---- 行2 y=50..82：左 转向词 | 右 路口距离（右对齐）----
    turn = unhex(state["turn"]) if state["turn"] else b""
    if turn:
        _zh.draw(fb, turn[:4], 6, 50, B.YELLOW, scale=2)   # v4.3：撤销加粗
    else:
        B.text(fb, "GO", 6, 56, B.YELLOW, scale=2)

    seg = unhex(state["seg"]) if state["seg"] else b""
    if seg:
        head, zh = split_ascii(seg)
        head = head[:4]
        zh = zh[:8]                             # 最多 4 个汉字
        num_w = fwidth(head, 1) if head else 0
        zh_w = (len(zh) // 2) * 16              # _zh scale=1：16px/字
        gap = 2 if head and zh else 0
        seg_w = num_w + gap + zh_w
        x = B.W - 6 - seg_w
        if x < 72:                              # 极长距离兜底：丢单位，保证不压转向词
            zh = b""
            seg_w = num_w
            x = B.W - 6 - seg_w
        if head:
            x += ftext(fb, head, x, 52, B.WHITE, scale=1)
        if zh:
            _zh.draw(fb, zh, x + gap, 56, B.WHITE)        # v4.3：撤销加粗

    fb.fill_rect(4, 84, B.W - 8, 1, B.GREY)

    # ---- 行3 y=86..123：v4.8 两行排布 ----
    # 上排 y=86..101：左=方位(黄 16px)  右=下一路名(青 16px, 右对齐, 最多 6 汉字)
    # 下排 y=102..123：全程剩余距离/时间大字(ftext 24px)，由 draw_trip 绘制
    en, zh_dir = dir_label(state["dir"])
    if zh_dir is not None:
        _zh.draw(fb, zh_dir, 4, 86, B.YELLOW)
    else:
        B.text(fb, "--", 4, 89, B.DIM)

    rdist = state["rdist"]
    nr = unhex(state["nextroadh"]) if state["nextroadh"] else b""
    if nr:
        nr = nr[:12]                                      # 最多 6 汉字（96px）
        ny = 86 if rdist >= 0 else 94                     # 无全程数据时保持垂直居中
        _zh.draw(fb, nr, B.W - 4 - _zh.width(nr), ny, B.CYAN)
    if rdist >= 0:
        draw_trip(fb, rdist, state["rtime"])
    disp.show()


def draw_debug(disp, ip):
    """调试页：原始字段 + 连接状态，供实机验证高德广播。"""
    fb = disp.fb
    disp.clear(B.BLACK)
    B.text(fb, "DEBUG", 6, 4, B.YELLOW, scale=2)
    B.text(fb, "rx=%d" % state["updates"], 108, 6, B.GREEN)
    B.text(fb, ip, 6, 28, B.WHITE)
    B.text(fb, "UDP :%d" % PORT, 6, 40, B.GREY)
    fb.fill_rect(4, 54, B.W - 8, 1, B.GREY)
    B.text(fb, "NAVI", 6, 60, B.CYAN)
    B.text(fb, state["raw_navi"][:24] or "-", 6, 74, B.WHITE)
    B.text(fb, "LIGHT", 6, 92, B.CYAN)
    B.text(fb, state["raw_light"][:24] or "-", 6, 106, B.WHITE)
    disp.show()


def draw_standby(disp, ip):
    """未收到任何数据时的等待页：明确告诉用户是「还没连上手机」，不是屏坏了。
    收到第一帧后主循环会自动切到 HUD/导航页，无需按键。"""
    fb = disp.fb
    disp.clear(B.BLACK)
    B.text(fb, "WAIT PHONE", 8, 8, B.CYAN, scale=2)
    B.text(fb, ip, 8, 40, B.WHITE)
    B.text(fb, "UDP :%d" % PORT, 8, 58, B.GREY)
    B.text(fb, "no data yet / C dbg", 8, 92, B.DIM)
    disp.show()


def draw_connect(disp):
    """v4.5 R02：连接进度页（纯 ASCII，与维护模式同风格）。

      标题 CONNECT + 右上 已完成步数 N/3
      行1 1 WIFI   行2 2 APP   行3 3 AMAP      （右列 [OK] / 点动画）
      底部：左=提示（卡在哪步、该做什么），右=IP（WiFi 通了才显示）
    配色：已达成=绿；当前卡住的这步=黄（点闪烁）；还没轮到的=暗灰。
    """
    fb = disp.fb
    disp.clear(B.BLACK)
    ok_n = (1 if conn["wifi"] else 0) + (1 if conn["app"] else 0) + (1 if conn["amap"] else 0)
    B.text(fb, "CONNECT", 6, 0, B.CYAN, scale=2)
    B.text(fb, "%d/3" % ok_n, B.W - 6 - 3 * 12, 0, B.GREEN if ok_n == 3 else B.YELLOW, scale=2)
    fb.fill_rect(4, 27, B.W - 8, 1, B.GREY)

    dots = "." * (1 + (time.ticks_ms() // 450) % 4)
    rows = (("1 WIFI", conn["wifi"]), ("2 APP", conn["app"]), ("3 AMAP", conn["amap"]))
    prev_ok = True
    y = 29
    for label, ok in rows:
        if ok:
            col = B.GREEN
        elif prev_ok:
            col = B.YELLOW      # 当前卡在这一步
        else:
            col = B.DIM         # 前面还没通，这一步还没轮到
        B.text(fb, label, 8, y, col, scale=2)
        if ok:
            B.text(fb, "[OK]", 104, y, B.GREEN, scale=2)
        else:
            B.text(fb, dots, 104, y, B.YELLOW if prev_ok else B.DIM, scale=2)
        prev_ok = ok
        y += 26

    # 底部一行：左=提示，右=IP
    if ok_n == 3:
        B.text(fb, "READY", 6, 110, B.GREEN)
    elif not conn["cfg"]:
        B.text(fb, "NO WIFI CFG - HOLD A", 6, 110, B.YELLOW)
    elif not conn["wifi"]:
        B.text(fb, "WAIT HOTSPOT", 6, 110, B.WHITE)
    elif not conn["app"]:
        B.text(fb, "OPEN APP", 6, 110, B.YELLOW)
    else:
        B.text(fb, "OPEN AMAP", 6, 110, B.YELLOW)
    if conn["wifi"] and conn["ip"]:
        s = conn["ip"][:15]
        B.text(fb, s, B.W - 6 - len(s) * 6, 110, B.GREEN)
    disp.show()


def run(ip=None, start_debug=False, start_demo=False, gateway=None, wlan=None):
    """v4.5 主循环：R02 连接状态机 + HUD/导航页（A/B 翻页）。

    main.py 在开机图 3 秒期间已非阻塞发起 WiFi 连接并传入 wlan；
    单独运行本文件（wlan=None）时这里自己发起，不再走阻塞版 wifi_connect()。
    """
    global demo, debug, page
    debug = start_debug
    demo = start_demo
    auto_page = True   # 自动跟随高德模式切页；手动翻页后暂停自动
    disp = B.Display()
    if wlan is None:
        wlan = wifi_start()
    else:
        load_wifi_cfg()
    conn["wlan"] = wlan
    conn["wifi"] = False
    conn["app"] = False
    conn["amap"] = False
    conn["ip"] = ""
    conn["gateway"] = ""
    conn["ready_at"] = -1
    conn["last_retry"] = time.ticks_ms()

    sock = usocket.socket(usocket.AF_INET, usocket.SOCK_DGRAM)
    sock.bind(("0.0.0.0", PORT))
    sock.settimeout(0.2)

    # 向手机网关上报自身 IP，让桥接 App 自动发现（热点 IP 变了也不用手动改）
    hello_sock = None
    last_hello = -100000
    keys = B.Keys()
    show_hud = False        # False=连接进度页  True=HUD/导航页
    last_dots = -1
    last_demo = 0
    dirty = True
    print("HUD ready", PORT, "(connect page first)")

    while True:
        for k in keys.poll():
            if k == "A":                       # 上一页
                page = (page - 1) % len(PAGES)
                auto_page = False
                dirty = True
                print("page =", PAGES[page])
            elif k == "B":                     # 下一页
                page = (page + 1) % len(PAGES)
                auto_page = False
                dirty = True
                print("page =", PAGES[page])
            elif k == "C":                     # 精简版：调试入口已移除，C 键不改任何显示
                pass
            elif k == "D":                     # 退出：待机
                demo = False
                draw_standby(disp, conn["ip"] or "NO WIFI")
                dirty = False

        got = False
        frame = {}
        try:
            data, addr = sock.recvfrom(512)
            frame = parse_payload(data.decode("utf-8"))
            apply(frame)
            got = True
            if state["updates"] % 20 == 1:
                print("RX", data.decode("utf-8"))
        except Exception:
            pass

        now = time.ticks_ms()

        # ---------- R02 连接状态机：① WiFi 轮询（含断线/重连/重试） ----------
        wlan_now = conn["wlan"]
        connected = False
        if wlan_now is not None:
            try:
                connected = wlan_now.isconnected()
            except Exception:
                connected = False
        if connected:
            if not conn["wifi"]:
                try:
                    cfg = wlan_now.ifconfig()
                    conn["ip"], conn["gateway"] = cfg[0], cfg[2]
                except Exception:
                    conn["ip"], conn["gateway"] = "", ""
                conn["wifi"] = True
                print("WiFi UP", conn["ip"], conn["gateway"])
                if conn["gateway"] and hello_sock is None:
                    try:
                        hello_sock = usocket.socket(usocket.AF_INET, usocket.SOCK_DGRAM)
                    except Exception:
                        hello_sock = None
                last_hello = -100000       # 刚连上：立刻 HELLO 一次
        else:
            if conn["wifi"]:
                conn["wifi"] = False
                conn["ip"] = ""
                conn["gateway"] = ""
                # WiFi 掉线：②③ 归零，恢复后必须收到新帧才算数
                state["last_rx"] = 0
                print("WiFi DOWN")
            if (conn["cfg"] and wlan_now is not None
                    and time.ticks_diff(now, conn["last_retry"]) > CONN_WIFI_RETRY_MS):
                conn["last_retry"] = now
                try:
                    wlan_now.connect(conn["ssid"], conn["pwd"])
                except Exception:
                    pass

        # ---------- R02 三步判定：② App ③ 高德 + 三勾齐保持 1.5s 自动进 HUD ----------
        wifi_ok, app_ok, amap_ok = conn_steps(now)
        conn["app"] = app_ok
        conn["amap"] = amap_ok
        all_ok = wifi_ok and app_ok and amap_ok
        if all_ok or demo:
            if conn["ready_at"] < 0:
                conn["ready_at"] = now
            elif (not show_hud
                    and time.ticks_diff(now, conn["ready_at"]) >= CONN_READY_HOLD_MS):
                show_hud = True
                auto_page = True              # 从连接页进来：恢复自动切页
                page = 1 if state["mode"] == 1 else 0
                dirty = True
        else:
            conn["ready_at"] = -1
            if show_hud:                      # 断链：退回连接进度页
                show_hud = False
                dirty = True

        # 未收到任何数据时每 2 秒重报一次 IP：板子开机那一刻手机往往静止、
        # 导航通知又没变，只有快速 HELLO 才能让 App 立刻补发一帧。
        # 连上之后降回 10 秒，省包；App 重启 / 热点换 IP 也能重新被发现。
        hello_period = 2000 if state["updates"] == 0 else 10000
        if (hello_sock is not None and conn["gateway"]
                and time.ticks_diff(now, last_hello) > hello_period):
            last_hello = now
            try:
                hello_sock.sendto(("HELLO %s" % conn["ip"]).encode(),
                                  (conn["gateway"], 7778))
            except Exception:
                pass
        if demo and time.ticks_diff(now, last_demo) > 1000:
            last_demo = now
            demo_tick += 1
            cycle = demo_tick % 12
            if cycle < 6:
                light, cd, nxt, nlight = 2, 6 - cycle, 9 - cycle, 3
            elif cycle < 9:
                light, cd, nxt, nlight = 3, 9 - cycle, 15 - cycle, 1
            else:
                light, cd, nxt, nlight = 1, 15 - (cycle - 9), 20 - cycle, 2
            apply({
                "speed": 30 + (demo_tick % 20),
                "dir": (demo_tick * 15) % 360,
                "light": light, "countdown": cd,
                "next": nxt, "nextlight": nlight,
                "roadh": "D6D0C9BDB1B1B4F3BDD6",  # 中山北大街
                "mode": 1,
                "turn": "D7F3D7AA",                # 左转
                "seg": "333030C3D7",               # 300米
                "nextroadh": "BDE2B7C5C4DAB4F3BDD6",  # 解放内大街
                "rdist": 4094, "rtime": 940,
            })
            got = True

        # 自动跟随高德模式：导航→导航页，巡航/漫游→HUD 页（手动翻页后不再自动）
        if show_hud and got and auto_page and "mode" in frame:
            want = 1 if state["mode"] == 1 else 0
            if want != page:
                page = want
                dirty = True

        if got:
            dirty = True

        if debug:
            if dirty:
                draw_debug(disp, conn["ip"] or "NO WIFI")
                dirty = False
        elif not show_hud:
            # 连接进度页：点动画每 450ms 变一次，变了才重绘
            slot = now // 450
            if dirty or slot != last_dots:
                draw_connect(disp)
                last_dots = slot
                dirty = False
        elif dirty:
            if page == 1:
                draw_navi(disp)
            else:
                draw(disp)
            dirty = False
        time.sleep_ms(30)


if __name__ == "__main__":
    run()
