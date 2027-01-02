# Required Notice: Copyright (c) 2026 DavidXu007
# PolyForm Noncommercial 1.0.0. A5 adapted from v3.24 board v4.9.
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


DAY=False
A5_VERSION='A5.1'
def digit(f,x,y,s,w,h,t,c):
    if s=='1':
        f.fill_rect(x+(w-t)//2,y,t,h,c)
        for j in range((w-t)//2):
            f.fill_rect(x+j,y+((w-t)//2-j)//2,1,t,c)
        return
    m=(h-t)//2
    if s in '02356789':
        for j in range(t):
            a=t-1-j if s in '0689' else (t-1-j)//2
            f.fill_rect(x+a,y+j,w-a-(t-1-j),1,c)
    if s in '0235689':
        for j in range(t):
            a=t-1-j
            f.fill_rect(x+a,y+h-1-j,w-2*a,1,c)
    if s in '2345689':
        a=w//4 if s=='3' else 0
        f.fill_rect(x+a,y+m,w-a,t,c)
    for j,chars in enumerate(('045689','0234789','0268','03456789')):
        if s in chars:
            a=0 if j%2==0 else w-t
            u=(t if s!='4' else 0) if j<2 else m
            v=m+t if j<2 else h-(t if s not in '47' else 0)
            f.fill_rect(x+a,y+u,t,v-u,c)

def digits(f,end,y,s,w,h,t,c):
    for i in range(len(s)):
        digit(f,end-w-i*(w+4),y,s[-1-i],w,h,t,c)

def words(f,b,y,c,x=None,limit=18):
    parts=[]
    i=0
    while i<len(b):
        n=1 if b[i]<128 else 2
        if i+n>len(b):break
        parts.append(b[i:i+n])
        i+=n
    if i>limit:
        a=[]
        for p in parts:
            if len(b''.join(a))+len(p)>(limit-2)//2:break
            a.append(p)
        z=[]
        for j in range(len(parts)-1,-1,-1):
            if len(b''.join(z))+len(parts[j])>limit-2-len(b''.join(a)):break
            z.insert(0,parts[j])
        parts=a+[b'.',b'.']+z
    if x is None:x=80-4*len(b''.join(parts))
    for p in parts:
        if len(p)==2:_zh.draw(f,p,x,y,c)
        else:B.text(f,chr(p[0]),x,y+2,c)
        x+=8*len(p)

def symbol(f,turn,c):
    if turn==b'\xd6\xd5\xb5\xe3':
        f.fill_rect(7,32,4,43,c)
        for i in range(4):
            for j in range(3):
                if (i+j)%2==0:f.fill_rect(11+i*9,32+j*9,9,9,c)
    elif turn in (b'\xd7\xf3\xd7\xaa',b'\xd3\xd2\xd7\xaa'):
        left=turn==b'\xd7\xf3\xd7\xaa'
        f.fill_rect(39 if left else 7,45,10,29,c)
        f.fill_rect(16,40,24,10,c)
        f.fill_rect(36 if left else 10,42,10,9,c)
        for i in range(19):
            a=14-14*i//18
            f.fill_rect(24-i if left else 32+i,45-a,1,a*2+1,c)
    elif turn==b'\xd6\xb1\xd0\xd0':
        f.fill_rect(22,47,11,28,c)
        for j in range(20):f.fill_rect(27-j,31+j,j*2+1,1,c)
    elif turn:
        _zh.draw(f,turn[:2],11,36,c,scale=2)
    else:B.text(f,'--',14,42,c,scale=2)

def road_distance(f,num,unit,fg):
    km=unit in (b'\xb9\xab\xc0\xef',b'\xc7\xa7\xc3\xd7',b'km',b'KM')
    if unit not in (b'\xc3\xd7',b'm',b'M') and not km:num=''
    if not num or len(num)>6 or num.count('.')>1 or not num.replace('.','').isdigit():
        B.text(f,'--',91,42,fg,scale=2)
        return
    end=126 if km else 132
    if len(num)<=3 and '.' not in num:
        digits(f,end,31,num,22,45,7,fg)
    elif len(num)<=4 and '.' in num:
        for j in range(len(num)):
            ch=num[-1-j]
            if ch=='.':
                f.fill_rect(end-6,69,6,7,fg)
                end-=10
            else:
                digit(f,end-20,31,ch,20,45,6,fg)
                end-=23
    else:
        B.text(f,num,end-len(num)*12,42,fg,scale=2)
    B.text(f,'km' if km else 'm',130 if km else 138,54,fg,scale=2)

def show_a5(disp,nav):
    f=disp.fb
    s=state
    fg=B.BLACK if DAY else B.WHITE
    bg=B.WHITE if DAY else B.BLACK
    ink=B.rgb(0,65,155) if DAY else B.rgb(58,220,255)
    panel=B.rgb(226,239,248) if DAY else B.CARD
    red=B.rgb(176,0,25) if DAY else B.rgb(255,78,87)
    green=B.rgb(0,102,57) if DAY else B.GREEN
    disp.clear(bg)
    speed=s['speed']
    sp=str(speed) if 0<=speed<=99 else '--'
    turn=unhex(s['turn']) if nav else b''
    rd=s['rdist']
    dest=nav and 0<=rd<=150 and turn in (b'',b'\xd6\xb1\xd0\xd0',b'\xd6\xd5\xb5\xe3',b'\xb5\xbd\xb4\xef')
    if dest:turn=b'\xd6\xd5\xb5\xe3'
    age=time.ticks_diff(time.ticks_ms(),s['last_rx'])
    fresh=0<=age<2300 and (not s['amap_seen'] or 0<=s['amap']<=3)
    left=turn==b'\xd7\xf3\xd7\xaa'
    light=s['nextlight'] if left else s['light']
    cd=s['next'] if left else s['countdown']
    signal=fresh and light in (1,2) and 1<=cd<=99 and (not nav or turn in (b'\xd7\xf3\xd7\xaa',b'\xd6\xb1\xd0\xd0'))
    stopped=signal and speed==0 and nav
    color=red if light==1 else green
    direction=b'\xd7\xf3\xd7\xaa' if left else b'\xd6\xb1\xd0\xd0'
    title=(b'\xbe\xe0\xd6\xd5\xb5\xe3' if dest else turn or b'\xb5\xbc\xba\xbd') if nav else b'\xd1\xb2\xba\xbd'
    if signal:title=direction+(b'\xba\xec\xb5\xc6' if light==1 else b'\xc2\xcc\xb5\xc6')
    f.fill_rect(4,0,152,25,panel)
    f.fill_rect(5,5,4,15,color if signal else ink)
    words(f,title,4,fg,14,8)
    if signal and not stopped:
        ftext(f,str(cd),81,0,color)
        B.text(f,'s',112,9,color)
        if nav:B.text(f,sp,130,1,fg,scale=2)
    elif nav:
        ftext(f,sp,102-15*len(sp),0,fg)
        B.text(f,'km/h',106,1,fg,scale=2)
    else:
        B.text(f,'A5',130,2,ink,scale=2)
    if stopped:
        f.fill_rect(6,29,35,68,panel)
        for j in range(3):
            c=color if j==(0 if light==1 else 2) else B.GREY
            for a in range(-9,10):
                b=int((81-a*a)**0.5)
                f.fill_rect(23-b,43+20*j+a,b*2+1,1,c)
        digits(f,131,31,'%02d'%cd,37,64,10,color)
        B.text(f,'s',137,74,color,scale=2)
        words(f,unhex(s['nextroadh']) or turn,105,fg)
    elif not nav:
        if sp!='--':digits(f,90,30,sp,33,63,9,fg)
        else:B.text(f,'--',16,40,fg,scale=5)
        name,zh=dir_label(s['dir'])
        if zh:words(f,zh,37,ink,113)
        B.text(f,'km/h',101,68,fg,scale=2)
        words(f,road_codes(),105,fg)
    else:
        symbol(f,turn,ink)
        if dest:num,unit=str(rd),b'm'
        else:
            raw=unhex(s['seg'])
            num,unit=split_ascii(raw)
            if not unit and num.lower().endswith('km'):num,unit=num[:-2],b'km'
            elif not unit and num.lower().endswith('m'):num,unit=num[:-1],b'm'
        road_distance(f,num,unit,fg)
        words(f,unhex(s['nextroadh']) or road_codes(),81,fg)
        if dest:words(f,b'\xbd\xd3\xbd\xfc\xd6\xd5\xb5\xe3' if rd else b'\xbe\xe0\xd6\xd5\xb5\xe3',105,fg)
        else:
            dist=fmt_dist(rd) if 0<=rd<=999000 else '--'
            B.text(f,dist,5,103,fg,scale=2)
            mins=fmt_rtime(s['rtime'])
            if mins:
                ftext(f,mins,136-15*len(mins),102,fg)
                words(f,b'\xb7\xd6',105,fg,139)
    f.fill_rect(5,100,150,1,B.DIM)
    disp.show()

def draw(disp):
    show_a5(disp,False)

def draw_navi(disp):
    show_a5(disp,True)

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
    B.text(fb, "A5 / WAIT DATA", 8, 92, B.DIM)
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
    B.text(fb, "A5 LINK", 6, 0, B.CYAN, scale=2)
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
    global demo, debug, page, DAY, demo_tick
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
    stale = False
    last_demo = 0
    dirty = True
    print("HUD ready A5", PORT, "(connect page first)")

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
            elif k == "C":
                DAY = not DAY
                dirty = True
            elif k == "D":
                auto_page = True
                page = 1 if state["mode"] == 1 else 0
                dirty = True

        got = False
        frame = {}
        try:
            data, addr = sock.recvfrom(512)
            frame = parse_payload(data.decode("utf-8"))
            if not ("speed" in frame or "mode" in frame or "light" in frame):
                raise ValueError()
            for field in ("light","nextlight","countdown","next","speed","dir","rdist","rtime"):
                if field not in frame:frame[field]=-1
            for field in ("turn","seg","nextroadh","roadh","road"):
                if field not in frame:frame[field]=""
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

        expired = time.ticks_diff(now,state["last_rx"]) >= 2300
        if expired != stale:
            stale = expired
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
            if stale:
                draw_standby(disp,conn["ip"])
            elif page == 1:
                draw_navi(disp)
            else:
                draw(disp)
            dirty = False
        time.sleep_ms(30)


if __name__ == "__main__":
    run()
