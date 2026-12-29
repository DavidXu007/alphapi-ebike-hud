"""PC 端仿真运行真实的 firmware/hud.py 与 firmware/main.py（不是重画的近似图）。

思路：把 MicroPython 才有的模块（machine / network / usocket / framebuf /
st7789 / hal / _zh）用最小桩替换，时间换成可控的虚拟时钟，然后直接 import
项目里的 hud.py / main.py 跑它们的真实主循环，从 Display.buf（160x128 RGB565）
直接导出 PNG —— 布局、字号、坐标全部是板端代码真实画出来的。

用法（在项目根 骑行投屏 下）：
    python firmware/sim/sim_hud.py                # 跑全部场景，截图到 firmware/sim/out/
    python firmware/sim/sim_hud.py --scenario r01 # 只跑某个场景

中文用 _zh 桩（HZK16 不在 PC 上）拿微软雅黑 16px 近似；ASCII/数字走板载
_font6x12 / _fontbig 真点阵，与实机逐像素一致。
"""

import builtins
import io
import os
import sys
import types
from PIL import Image, ImageDraw, ImageFont
import PIL.PngImagePlugin  # 提前加载 PNG 插件（它内部 import logging 会调用 time.time_ns，必须在 time 被桩替换前完成）

SIM_DIR = os.path.dirname(os.path.abspath(__file__))
FW_DIR = os.path.dirname(SIM_DIR)
ROOT = os.path.dirname(FW_DIR)
DELIV = FW_DIR  # 直接使用 firmware 源码目录（无需额外交付包）
OUT_DIR = os.path.join(SIM_DIR, "out")

SHOT_SCALE = 5


class StopSim(BaseException):
    """场景结束：用 BaseException 以免被被测代码的 except Exception 吞掉。"""


# ======================================================================
# 仿真状态（虚拟时钟 / WiFi / UDP 帧 / 按键）
# ======================================================================
class Sim:
    def __init__(self):
        self.now = 0
        self.wifi_connected = False
        self.hotspot_on = False
        self.wifi_delay_ms = 400
        self.ip = "192.168.43.1"
        self.gw = "192.168.43.1"
        self.wifi_cfg = "MyHotspot\n12345678\n"   # None=没有 /wifi.txt
        self.frames = []          # [(at_ms, payload_str)]
        self.keys = {"A": 0, "B": 0, "C": 0, "D": 0}
        self.sent = []            # [(t_ms, data_str, addr)]
        self.events = []          # [(at_ms, fn)]
        self.connect_calls = []   # [(t_ms, ssid)]
        self.notes = []
        self.disp = None

    # -------- 事件调度 --------
    def at(self, ms, fn):
        self.events.append((ms, fn))
        self.events.sort(key=lambda e: e[0])

    def run_due(self):
        while self.events and self.events[0][0] <= self.now:
            _, fn = self.events.pop(0)
            fn()

    def note(self, *a):
        s = "[%6d] " % self.now + " ".join(str(x) for x in a)
        self.notes.append(s)
        print(s)

    # -------- 帧池 --------
    def push_frame(self, payload):
        self.frames.append((self.now, payload))

    def drop_frames(self):
        self.frames.clear()


SIM = Sim()


def fmtshot(disp, name):
    """把 Display.buf（RGB565 小端）导成 PNG（放大 5 倍，最近邻）。"""
    os.makedirs(OUT_DIR, exist_ok=True)
    buf = bytes(disp.buf)
    w, h = 160, 128
    img = Image.new("RGB", (w, h))
    px = img.load()
    for y in range(h):
        row = y * w * 2
        for x in range(w):
            b0 = buf[row + x * 2]
            b1 = buf[row + x * 2 + 1]
            c = b0 | (b1 << 8)
            n = ((c & 0xFF) << 8) | (c >> 8)      # _board.rgb 交换过，换回来
            r = (n >> 11) & 0x1F
            g = (n >> 5) & 0x3F
            b = n & 0x1F
            px[x, y] = (r * 255 // 31, g * 255 // 63, b * 255 // 31)
    path = os.path.join(OUT_DIR, name + ".png")
    img.resize((w * SHOT_SCALE, h * SHOT_SCALE), Image.NEAREST).save(path)
    SIM.note("SHOT", name, "ink=%s" % (ink_bounds(disp),))
    if not name.startswith("sim_main"):
        assert check_margin(disp, name), name + " 越界(压边)"
    return path


def ink_bounds(disp, x0=0, y0=0, x1=160, y1=128, bg=(0, 0, 0)):
    """返回区域 [x0,x1)×[y0,y1) 内非背景像素的 (xmin, ymin, xmax, ymax)；无则 None。"""
    buf = bytes(disp.buf)
    w = 160
    xs, ys = [], []
    for y in range(y0, y1):
        row = y * w * 2
        for x in range(x0, x1):
            c = buf[row + x * 2] | (buf[row + x * 2 + 1] << 8)
            if c:
                xs.append(x)
                ys.append(y)
    if not xs:
        return None
    return (min(xs), min(ys), max(xs), max(ys))


def check_margin(disp, name, left=4, top=0, right=156, bottom=124):
    """整屏墨迹必须落在 [left,right)×[top,bottom)：不压边、不裁切。"""
    b = ink_bounds(disp)
    assert b is not None, name + " blank"
    ok = b[0] >= left and b[2] <= right - 1 and b[1] >= top and b[3] <= bottom - 1
    if not ok:
        print("MARGIN FAIL", name, b, "allowed x>=%d x<=%d y>=%d y<=%d"
              % (left, right - 1, top, bottom - 1))
    return ok


def dump_ascii(disp, y0=0, y1=128, x0=0, x1=160):
    """把帧缓冲按字符画出来（'#'=非黑），用来在纯文本里核对布局。"""
    buf = bytes(disp.buf)
    w = 160
    for y in range(y0, y1):
        row = y * w * 2
        line = "".join("#" if (buf[row + x * 2] | (buf[row + x * 2 + 1] << 8)) else "."
                       for x in range(x0, x1))
        print("%3d %s" % (y, line))


# ======================================================================
# 桩模块
# ======================================================================
def build_stubs():
    import traceback

    for p in (DELIV, FW_DIR):
        if p in sys.path:
            sys.path.remove(p)
    sys.path.insert(0, DELIV)
    sys.path.insert(0, FW_DIR)

    def _print_exc(e):
        traceback.print_exception(type(e), e, e.__traceback__)

    sys.print_exception = _print_exc

    # ---- framebuf（RGB565 小端，与 MicroPython 一致） ----
    fbmod = types.ModuleType("framebuf")

    class FrameBuffer:
        RGB565 = 1

        def __init__(self, buf, w, h, fmt):
            self.buf = buf
            self.w = w
            self.h = h

        def fill(self, c):
            row = bytes((c & 0xFF, (c >> 8) & 0xFF)) * self.w
            for y in range(self.h):
                st = y * self.w * 2
                self.buf[st:st + self.w * 2] = row

        def fill_rect(self, x, y, w, h, c):
            x2 = min(self.w, x + w)
            y2 = min(self.h, y + h)
            if x < 0:
                x = 0
            if y < 0:
                y = 0
            if x2 <= x or y2 <= y:
                return
            row = bytes((c & 0xFF, (c >> 8) & 0xFF)) * (x2 - x)
            n = (x2 - x) * 2
            for yy in range(y, y2):
                st = (yy * self.w + x) * 2
                self.buf[st:st + n] = row

    fbmod.FrameBuffer = FrameBuffer
    fbmod.RGB565 = 1
    sys.modules["framebuf"] = fbmod

    # ---- time（虚拟时钟） ----
    tmod = types.ModuleType("time")

    def ticks_ms():
        return SIM.now

    def ticks_diff(a, b):
        d = (a - b) & 0x3FFFFFFF
        if d & 0x20000000:
            d -= 0x40000000
        return d

    def sleep_ms(ms):
        SIM.now += ms
        SIM.run_due()

    tmod.ticks_ms = ticks_ms
    tmod.ticks_diff = ticks_diff
    tmod.sleep_ms = sleep_ms
    tmod.sleep = lambda s: sleep_ms(int(s * 1000))
    tmod.time = lambda: 1767000000 + SIM.now // 1000
    tmod.localtime = lambda *a: (2026, 12, 29, 12, 0, 0, 0, 0)
    sys.modules["time"] = tmod

    # ---- machine ----
    mmod = types.ModuleType("machine")

    class Pin:
        IN = 1
        OUT = 3

        def __init__(self, no, mode=None, value=None):
            self.no = no

        def value(self, v=None):
            if v is not None:
                return None
            if self.no == 13:
                return SIM.keys.get("A", 0)
            if self.no == 12:
                return SIM.keys.get("B", 0)
            if self.no == 11:
                return SIM.keys.get("C", 0)
            if self.no == 10:
                return SIM.keys.get("D", 0)
            return 0

    class SPI:
        def __init__(self, *a, **k):
            pass

    class _Reset(BaseException):
        pass

    def reset():
        raise StopSim("machine.reset()")

    mmod.Pin = Pin
    mmod.SPI = SPI
    mmod.reset = reset
    sys.modules["machine"] = mmod

    # ---- network ----
    nmod = types.ModuleType("network")

    class WLAN:
        STA_IF = 1
        AP_IF = 2

        def __init__(self, iface):
            self.iface = iface
            self._active = False

        def active(self, val=None):
            if val is None:
                return self._active
            self._active = bool(val)
            if not val and self.iface == 1:
                SIM.wifi_connected = False
            return None

        def isconnected(self):
            return bool(self._active and self.iface == 1 and SIM.wifi_connected)

        def ifconfig(self):
            return (SIM.ip, "255.255.255.0", SIM.gw, "8.8.8.8")

        def connect(self, ssid=None, pwd=None):
            SIM.connect_calls.append((SIM.now, ssid))
            if self.iface != 1 or not ssid:
                return
            SIM.note("wlan.connect(%s)" % ssid)
            if not SIM.hotspot_on:
                return                     # 热点没开：连接失败，等下次重试

            def _up():
                SIM.wifi_connected = True
                SIM.note("(sim) wifi associated")

            SIM.at(SIM.now + SIM.wifi_delay_ms, _up)

        def config(self, **kw):
            pass

        def scan(self):
            return []

    nmod.WLAN = WLAN
    nmod.STA_IF = 1
    nmod.AP_IF = 2
    nmod.AUTH_WPA_WPA2_PSK = 3
    sys.modules["network"] = nmod

    # ---- usocket ----
    sockmod = types.ModuleType("usocket")
    sockmod.AF_INET = 2
    sockmod.SOCK_DGRAM = 2
    sockmod.SOCK_STREAM = 1
    sockmod.SOL_SOCKET = 4095
    sockmod.SO_REUSEADDR = 4

    class USock:
        def __init__(self, af, st):
            self.st = st
            self.bound = None

        def bind(self, addr):
            self.bound = addr

        def settimeout(self, t):
            pass

        def setsockopt(self, *a):
            pass

        def recvfrom(self, n):
            for i, (at, payload) in enumerate(SIM.frames):
                if at <= SIM.now:
                    SIM.frames.pop(i)
                    return payload.encode("utf-8"), (SIM.gw, 7777)
            raise OSError(11, "EAGAIN")

        def sendto(self, data, addr):
            SIM.sent.append((SIM.now, data.decode("utf-8", "ignore"), addr))

        def close(self):
            pass

    sockmod.socket = USock
    sys.modules["usocket"] = sockmod

    # ---- hal / st7789（只给 _board.Display 建对象，不真刷屏） ----
    hal = types.ModuleType("hal")
    hal.gpio_map = {"tft_sck": 1, "tft_mosi": 2, "tft_rest": 3,
                    "tft_cs": 4, "tft_dc": 5, "tft_bgl": 6}
    sys.modules["hal"] = hal

    st = types.ModuleType("st7789")

    class ST7789:
        def __init__(self, *a, **k):
            pass

        def init(self):
            pass

        def inversion_mode(self, v):
            pass

        def blit_buffer(self, *a):
            pass

        def fill(self, *a):
            pass

    st.ST7789 = ST7789
    sys.modules["st7789"] = st

    # ---- _zh（HZK16 不在 PC：用微软雅黑 16px 近似，位置/步进与真库一致） ----
    zhmod = types.ModuleType("_zh")
    font_cache = {}

    def _font():
        if "f" not in font_cache:
            f = None
            for p in ("C:/Windows/Fonts/simhei.ttf", "C:/Windows/Fonts/msyh.ttc",
                      "C:/Windows/Fonts/simsun.ttc"):
                try:
                    f = ImageFont.truetype(p, 16)
                    break
                except Exception:
                    continue
            font_cache["f"] = f or ImageFont.load_default()
        return font_cache["f"]

    mask_cache = {}

    def _mask(ch):
        m = mask_cache.get(ch)
        if m is not None:
            return m
        img = Image.new("L", (16, 16), 0)
        d = ImageDraw.Draw(img)
        try:
            d.text((0, -2), ch, font=_font(), fill=255)
        except Exception:
            pass
        px = img.load()
        rows = []
        for y in range(16):
            bits = 0
            for x in range(16):
                if px[x, y] > 80:
                    bits |= (1 << (15 - x))
            rows.append(bits)
        mask_cache[ch] = rows
        return rows

    def glyph(hi, lo):
        return None                    # zh_bold（未用）不需要

    def zwidth(codes, scale=1):
        total = 0
        i = 0
        while i < len(codes):
            if codes[i] < 0xA1:
                total += 8 * scale
                i += 1
            else:
                total += 16 * scale
                i += 2
        return total

    def zdraw(fb, codes, x, y, fg, bg=None, scale=1):
        if bg is not None:
            fb.fill_rect(x, y, zwidth(codes, scale), 16 * scale, bg)
        cx = x
        i = 0
        while i < len(codes):
            if codes[i] < 0xA1:
                cx += 8 * scale
                i += 1
                continue
            if i + 1 >= len(codes):
                break
            try:
                ch = bytes((codes[i], codes[i + 1])).decode("gb2312")
            except Exception:
                ch = "?"
            rows = _mask(ch)
            for row in range(16):
                bits = rows[row]
                col = 0
                while col < 16:
                    if bits & (1 << (15 - col)):
                        run = 1
                        while col + run < 16 and bits & (1 << (15 - col - run)):
                            run += 1
                        fb.fill_rect(cx + col * scale, y + row * scale,
                                     run * scale, scale, fg)
                        col += run
                    else:
                        col += 1
            cx += 16 * scale
            i += 2

    zhmod.width = zwidth
    zhmod.draw = zdraw
    zhmod.glyph = glyph
    sys.modules["_zh"] = zhmod

    # ---- builtins.open：把板端绝对路径 /xxx 映射到交付包源码目录 / 内存 wifi.txt ----
    real_open = builtins.open

    def sim_open(file, *a, **kw):
        if isinstance(file, str) and file.startswith("/"):
            name = file[1:]
            if name == "wifi.txt":
                if SIM.wifi_cfg is None:
                    raise OSError("no /wifi.txt")
                return io.StringIO(SIM.wifi_cfg)
            p = os.path.join(DELIV, name)
            if not os.path.exists(p):
                raise OSError("no such file: " + file)
            return real_open(p, *a, **kw)
        return real_open(file, *a, **kw)

    builtins.open = sim_open


# ======================================================================
# 帧生成（与 App v3.20 实际发送的字段一致）
# ======================================================================
GB = "gb2312"


def hexgb(s):
    return s.encode(GB).hex().upper()


def app_frame(speed=25, dir_=90, mode=0, light=0, cd=-1, nxt=-1, nlight=0,
              road="", turn="", seg="", nextroad="", rdist=-1, rtime=-1,
              eta="", amap=None):
    parts = [
        "speed=%d" % speed, "dir=%d" % dir_, "roadh=" + hexgb(road),
        "mode=%d" % mode, "icon=%d" % (3 if turn else 0),
        "turn=" + hexgb(turn), "seg=" + hexgb(seg),
        "nextroadh=" + hexgb(nextroad), "limit=-1",
        "light=%d" % light, "countdown=%d" % cd,
        "next=%d" % nxt, "nextlight=%d" % nlight,
        "rdist=%d" % rdist, "rtime=%d" % rtime, "eta=" + hexgb(eta),
    ]
    if amap is not None:
        parts.append("amap=%d" % amap)
    return "&".join(parts)


def frames_every(start, end, step, make):
    """从 start 到 end（不含）每 step 毫秒放一帧，make(t) -> payload"""
    t = start
    while t < end:
        def _push(tt=t):
            SIM.push_frame(make(tt))
        SIM.at(t, _push)
        t += step


# ======================================================================
# 场景：R02 连接页 + R01 导航页（真实 hud.py）
# ======================================================================
def scenario_r02_r01():
    # 重置仿真状态
    SIM.now = 0
    SIM.frames.clear()
    SIM.events.clear()
    SIM.sent.clear()
    SIM.connect_calls.clear()
    SIM.notes.clear()
    SIM.wifi_connected = False
    SIM.hotspot_on = False
    SIM.keys = {"A": 0, "B": 0, "C": 0, "D": 0}
    SIM.wifi_cfg = "MyHotspot\n12345678\n"

    build_stubs()
    for m in ("_board", "hud", "_fontbig", "_font6x12"):
        sys.modules.pop(m, None)

    import _board as B
    import hud

    disp = B.Display()

    # --- 时间线 ---
    # 0    热点没开；main 已非阻塞发起过 connect（这里模拟：第一次 connect 失败）
    # 1500 手机热点打开
    # 5000 hud 重试 connect -> 5400 连上（① OK）
    # 6500 起 App 心跳帧（amap=60 过期 -> ② OK ③ 未就绪）
    # 9500 起 高德开始广播（amap=0..1、带红绿灯/导航） -> 三勾齐
    # 11000 保持 1.5s 后自动进 HUD（巡航页）
    # 12000 起 进入导航态（mode=1）：自动切导航页，带 R01 全程距离/时间
    # 18000 起 App 停发（断②） -> 6s 后回退连接页
    # 26000 起 恢复帧（导航态） -> 1s 内三勾齐 + 1.5s -> 回导航页
    # 31500 WiFi 断开（断①） -> 回连接页第①步

    SIM.at(1500, lambda: (setattr(SIM, "hotspot_on", True), SIM.note("(sim) hotspot ON")))

    def _amap_stale(t):
        return app_frame(speed=22, dir_=85, mode=0, light=0, cd=-1,
                         road="人民东路", amap=60)

    def _amap_live_cruise(t):
        return app_frame(speed=24, dir_=85, mode=0, light=2, cd=15, nxt=33,
                         nlight=1, road="人民东路", amap=(t // 1000) % 2)

    def _amap_live_navi(t):
        k = max(0, (t - 12000) // 1000)
        return app_frame(speed=26, dir_=82, mode=1, light=1, cd=max(1, 42 - k),
                         nxt=-1, nlight=0, road="人民东路", turn="左转",
                         seg="300米", nextroad="和平路",
                         rdist=4094 - k * 55, rtime=940 - k * 12,
                         eta="预计17:30到达", amap=(t // 1000) % 2)

    # 6500..9500 App 在发但高德数据过期（amap=60）；9500 起高德有数据（巡航）
    frames_every(6500, 9500, 1000, _amap_stale)
    frames_every(9500, 12000, 1000, _amap_live_cruise)
    frames_every(12000, 18000, 1000, _amap_live_navi)
    frames_every(26000, 31500, 1000, _amap_live_navi)
    SIM.at(31500, lambda: (setattr(SIM, "hotspot_on", False),
                           setattr(SIM, "wifi_connected", False),
                           SIM.note("(sim) hotspot OFF -> wifi lost")))

    SIM.at(2500, lambda: fmtshot(disp, "sim_r02_1_wifi_wait"))
    SIM.at(6200, lambda: fmtshot(disp, "sim_r02_2_app_wait"))
    SIM.at(8450, lambda: fmtshot(disp, "sim_r02_3_amap_wait"))
    SIM.at(10200, lambda: fmtshot(disp, "sim_r02_4_all_ok_ready"))
    SIM.at(11500, lambda: fmtshot(disp, "sim_r01_hud_cruise"))
    SIM.at(13000, lambda: fmtshot(disp, "sim_r01_navi_1"))
    SIM.at(16800, lambda: fmtshot(disp, "sim_r01_navi_2"))
    SIM.at(25000, lambda: fmtshot(disp, "sim_r02_5_app_lost"))
    SIM.at(30200, lambda: fmtshot(disp, "sim_r02_6_recovered_navi"))
    SIM.at(32300, lambda: fmtshot(disp, "sim_r02_7_wifi_lost"))
    SIM.at(33000, lambda: (_ for _ in ()).throw(StopSim("done")))

    wlan = hud.wifi_start()          # 0ms 发起（热点关 -> 失败）
    try:
        hud.run(wlan=wlan)
    except StopSim:
        pass


def scenario_no_cfg():
    """没有 /wifi.txt（从没配过网）：①一直点、底部提示 NO WIFI CFG - HOLD A。"""
    SIM.now = 0
    SIM.frames.clear()
    SIM.events.clear()
    SIM.sent.clear()
    SIM.connect_calls.clear()
    SIM.notes.clear()
    SIM.wifi_connected = False
    SIM.hotspot_on = True
    SIM.keys = {"A": 0, "B": 0, "C": 0, "D": 0}
    SIM.wifi_cfg = None

    build_stubs()
    for m in ("_board", "hud", "_fontbig", "_font6x12"):
        sys.modules.pop(m, None)
    import _board as B
    import hud
    disp = B.Display()
    SIM.at(2600, lambda: fmtshot(disp, "sim_r02_0_no_wifi_cfg"))
    SIM.at(3000, lambda: (_ for _ in ()).throw(StopSim("done")))
    wlan = hud.wifi_start()
    try:
        hud.run(wlan=wlan)
    except StopSim:
        pass


def scenario_old_app():
    """旧版 App（v3.18/v3.19，帧里没有 amap 字段）：①②通了就判三勾齐，不卡第③步。"""
    SIM.now = 0
    SIM.frames.clear()
    SIM.events.clear()
    SIM.sent.clear()
    SIM.connect_calls.clear()
    SIM.notes.clear()
    SIM.wifi_connected = True
    SIM.hotspot_on = True
    SIM.keys = {"A": 0, "B": 0, "C": 0, "D": 0}
    SIM.wifi_cfg = "MyHotspot\n12345678\n"

    build_stubs()
    for m in ("_board", "hud", "_fontbig", "_font6x12"):
        sys.modules.pop(m, None)
    import _board as B
    import hud
    disp = B.Display()

    def _old(t):
        return app_frame(speed=31, dir_=180, mode=0, light=1, cd=25,
                         road="中山北大街", amap=None)

    frames_every(500, 6000, 1000, _old)
    SIM.at(900, lambda: fmtshot(disp, "sim_r02_7_oldapp_1of2"))
    SIM.at(3200, lambda: fmtshot(disp, "sim_r02_8_oldapp_hud"))
    SIM.at(4000, lambda: (_ for _ in ()).throw(StopSim("done")))
    wlan = hud.wifi_start()
    try:
        hud.run(wlan=wlan)
    except StopSim:
        pass


# ======================================================================
# 场景：R01 导航页各种边界（直接调 draw_navi，检查不压字/不贴边）
# ======================================================================
def scenario_r01_edges():
    SIM.now = 0
    SIM.events.clear()
    build_stubs()
    for m in ("_board", "hud", "_fontbig", "_font6x12"):
        sys.modules.pop(m, None)
    import _board as B
    import hud
    disp = B.Display()

    cases = [
        ("r01_a_4km_16min", dict(speed=26, dir_=82, mode=1, light=1, cd=42,
                                 road="人民东路", turn="左转", seg="300米",
                                 nextroad="和平路", rdist=4094, rtime=940)),
        ("r01_b_850m", dict(speed=15, dir_=0, mode=1, light=2, cd=8,
                            road="中山北大街", turn="右转", seg="80米",
                            nextroad="解放内大街", rdist=850, rtime=240)),
        ("r01_c_99km_nodir", dict(speed=30, dir_=0, mode=1, light=0, cd=-1,
                                  road="建国路", turn="直行", seg="1.2公里",
                                  nextroad="建设门外大街", rdist=99400, rtime=5999)),
        ("r01_d_no_nextroad", dict(speed=18, dir_=255, mode=1, light=1, cd=60,
                                   road="人民东路", turn="掉头", seg="150米",
                                   nextroad="", rdist=12300, rtime=300)),
        ("r01_e_dist_only", dict(speed=18, dir_=45, mode=1, light=0, cd=-1,
                                 road="人民东路", turn="左前", seg="200米",
                                 nextroad="和平路", rdist=2000, rtime=-1)),
        ("r01_f_cruise_none", dict(speed=33, dir_=270, mode=1, light=0, cd=-1,
                                   road="中山北大街", turn="", seg="",
                                   nextroad="解放内大街", rdist=-1, rtime=-1)),
    ]
    for name, kw in cases:
        hud.apply({
            "speed": kw["speed"], "dir": kw["dir_"], "mode": kw["mode"],
            "light": kw["light"], "countdown": kw["cd"],
            "roadh": hexgb(kw["road"]), "turn": hexgb(kw["turn"]) if kw["turn"] else "",
            "seg": hexgb(kw["seg"]) if kw["seg"] else "",
            "nextroadh": hexgb(kw["nextroad"]) if kw["nextroad"] else "",
            "rdist": kw["rdist"], "rtime": kw["rtime"], "eta": "",
        })
        hud.draw_navi(disp)
        fmtshot(disp, name)


# ======================================================================
# 场景：main.py 启动时序（3 秒开机图 + 非阻塞 WiFi + 长按 A）
# ======================================================================
def scenario_main():
    results = {}

    def run_main(a_press_at=None, a_release_at=None, wifi_delay_ms=5000):
        SIM.now = 0
        SIM.events.clear()
        SIM.sent.clear()
        SIM.connect_calls.clear()
        SIM.notes.clear()
        SIM.wifi_connected = False
        SIM.hotspot_on = True
        SIM.wifi_delay_ms = wifi_delay_ms
        SIM.keys = {"A": 0, "B": 0, "C": 0, "D": 0}
        SIM.wifi_cfg = "MyHotspot\n12345678\n"
        SIM.frames.clear()

        build_stubs()
        for m in ("_board", "main", "hud_fake", "config_ap", "hud"):
            sys.modules.pop(m, None)
        sys.modules.pop("config_ap", None)

        def _press():
            SIM.keys["A"] = 1
            SIM.note("(sim) A pressed")

        def _release():
            SIM.keys["A"] = 0
            SIM.note("(sim) A released")

        if a_press_at is not None:
            SIM.at(a_press_at, _press)
            SIM.at(a_release_at, _release)

        # 假 hud / config_ap：只记录被调用的时刻与状态
        fake_hud = types.ModuleType("hud")

        def hud_run(ip=None, start_debug=False, start_demo=False, gateway=None, wlan=None):
            results["hud_at"] = SIM.now
            results["hud_wlan_connected"] = bool(wlan and wlan.isconnected())
            results["hud_connect_calls"] = list(SIM.connect_calls)
            raise StopSim("hud.run")

        fake_hud.run = hud_run
        sys.modules["hud"] = fake_hud

        fake_cap = types.ModuleType("config_ap")

        def cap_run(disp=None):
            results["config_ap_at"] = SIM.now
            results["sta_disabled"] = True
            results["disp_is_none"] = disp is None
            raise StopSim("config_ap.run")

        fake_cap.run = cap_run
        sys.modules["config_ap"] = fake_cap

        try:
            import main            # main.py 顶层会立刻执行 main()
        except StopSim as e:
            results["stop"] = str(e)
        except BaseException as e:
            results["stop"] = "ERR " + repr(e)
        finally:
            sys.modules.pop("main", None)

    # 1) 不按 A：3 秒整进 hud.run(wlan=...)，且 connect 在 0ms 就发出
    run_main()
    t_hud = results.get("hud_at")
    t_conn = results["hud_connect_calls"][0][0] if results.get("hud_connect_calls") else None
    print("main(no A): hud.run at %s ms, first wlan.connect at %s ms" % (t_hud, t_conn))
    assert t_hud == 3000, "splash must be exactly 3000ms, got %r" % t_hud
    assert t_conn == 0, "wifi connect must start immediately, got %r" % t_conn
    assert results.get("hud_wlan_connected") is False, "hud must receive wlan while still connecting"

    # 2) 500ms 按下、按住 1 秒后松开（不足 1.5s）：不进维护模式，3 秒照走
    results.clear()
    run_main(a_press_at=500, a_release_at=1500)
    print("main(short A 1.0s): hud.run at %s ms" % results.get("hud_at"))
    assert results.get("hud_at") == 3000, results

    # 3) 500ms 按下并一直按住：2000ms 整（1.5s 长按）进维护模式，不等满 3 秒
    results.clear()
    run_main(a_press_at=500, a_release_at=9000)
    print("main(long A from 500ms): config_ap.run at %s ms" % results.get("config_ap_at"))
    assert results.get("config_ap_at") == 2000, results
    assert "hud_at" not in results

    # 4) 开机瞬间就按住 A：1500ms 进维护模式
    results.clear()
    run_main(a_press_at=0, a_release_at=9000)
    print("main(A held from boot): config_ap.run at %s ms" % results.get("config_ap_at"))
    assert 1500 <= results.get("config_ap_at", -1) <= 1560, results
    assert results.get("disp_is_none") is False


def scenario_main_splash_shot():
    """把真实 main.py 画出的开机图也抓一张（验证 boot_splash.bin 读取正常）。"""
    SIM.now = 0
    SIM.events.clear()
    SIM.keys = {"A": 0, "B": 0, "C": 0, "D": 0}
    SIM.hotspot_on = True
    SIM.wifi_cfg = "MyHotspot\n12345678\n"
    build_stubs()
    for m in ("_board", "main", "hud", "config_ap"):
        sys.modules.pop(m, None)

    fake_hud = types.ModuleType("hud")

    def hud_run(**kw):
        fmtshot(SIM.disp, "sim_main_splash")
        raise StopSim("hud")

    fake_hud.run = hud_run
    sys.modules["hud"] = fake_hud
    import _board as B
    SIM.disp = B.Display()
    try:
        import main
    except StopSim:
        pass
    sys.modules.pop("main", None)


def scenario_inspect():
    """布局核对：把连接页/导航页画到帧缓冲，纯文本字符画出来 + 校验边距。"""
    SIM.now = 1800
    SIM.events.clear()
    build_stubs()
    for m in ("_board", "hud", "_fontbig", "_font6x12"):
        sys.modules.pop(m, None)
    import _board as B
    import hud
    disp = B.Display()

    def set_conn(wifi, app, amap, ip="192.168.43.1", gateway="192.168.43.1", cfg=True):
        hud.conn.update({"wifi": wifi, "app": app, "amap": amap, "ip": ip,
                         "gateway": gateway, "cfg": cfg})

    print("========== connect: wifi 等待（热点没开） ==========")
    set_conn(False, False, False)
    hud.draw_connect(disp)
    dump_ascii(disp)
    assert check_margin(disp, "connect wifi wait")

    print("========== connect: ①②OK ③等待 ==========")
    set_conn(True, True, False)
    hud.draw_connect(disp)
    dump_ascii(disp, 28, 128)
    assert check_margin(disp, "connect amap wait")

    print("========== connect: 3/3 READY ==========")
    set_conn(True, True, True)
    hud.draw_connect(disp)
    dump_ascii(disp, 0, 128)
    assert check_margin(disp, "connect ready")

    print("========== connect: 无 wifi.txt ==========")
    set_conn(False, False, False, ip="", gateway="", cfg=False)
    hud.draw_connect(disp)
    dump_ascii(disp, 104, 128)
    assert check_margin(disp, "connect no cfg")

    print("========== connect: 长 IP ==========")
    set_conn(True, False, False, ip="192.168.100.123")
    hud.draw_connect(disp)
    dump_ascii(disp, 104, 128)
    assert check_margin(disp, "connect long ip")

    print("========== navi: R01 4.1km 16分 ==========")
    hud.apply({"speed": 26, "dir": 82, "mode": 1, "light": 1, "countdown": 42,
               "roadh": hexgb("人民东路"), "turn": hexgb("左转"),
               "seg": hexgb("300米"), "nextroadh": hexgb("和平路"),
               "rdist": 4094, "rtime": 940, "eta": ""})
    hud.draw_navi(disp)
    dump_ascii(disp, 48, 128)
    assert check_margin(disp, "navi r01")
    tb_top = ink_bounds(disp, 4, 86, 160, 101)
    print("navi line3 top (dir+nextroad) ink bbox =", tb_top)
    assert tb_top[0] >= 4 and tb_top[2] <= 155 and tb_top[3] <= 100, tb_top
    tb = ink_bounds(disp, 4, 102, 160, 128)
    print("trip line ink bbox (xmin,ymin,xmax,ymax) =", tb)
    assert tb[0] >= 4 and tb[2] <= 155 and tb[3] <= 123 and tb[1] >= 104, tb


def scenario_thresholds():
    """R02 连接页阈值边界：③ amap 15/16s 分界（v4.9：30→15）；② App 6s 分界。"""
    SIM.now = 100000
    SIM.events.clear()
    build_stubs()
    for m in ("_board", "hud", "_fontbig", "_font6x12"):
        sys.modules.pop(m, None)
    import hud
    assert hud.CONN_AMAP_MAX_AGE == 15, hud.CONN_AMAP_MAX_AGE

    def steps(now, ago_ms, amap, wifi=True):
        SIM.now = now
        hud.conn["wifi"] = wifi
        hud.state["last_rx"] = now - ago_ms
        hud.state["amap_seen"] = True
        hud.state["amap"] = amap
        return hud.conn_steps(now)

    now = 100000
    assert steps(now, 1000, 14) == (True, True, True)
    assert steps(now, 1000, 15) == (True, True, True)
    assert steps(now, 1000, 16) == (True, True, False)
    assert steps(now, 1000, -1)[2] is False
    assert steps(now, 6000, 0) == (True, True, True)
    assert steps(now, 6001, 0)[1] is False
    assert steps(now, 0, 0, wifi=False) == (False, False, False)
    print("thresholds: amap<=15 ok / >=16 fail; app<=6000ms ok / 6001 fail; CONN_AMAP_MAX_AGE=15")


SCENARIOS = {
    "r02_r01": scenario_r02_r01,
    "thresholds": scenario_thresholds,
    "no_cfg": scenario_no_cfg,
    "old_app": scenario_old_app,
    "r01_edges": scenario_r01_edges,
    "inspect": scenario_inspect,
}


def main_cli():
    os.makedirs(OUT_DIR, exist_ok=True)
    arg = sys.argv[1] if len(sys.argv) > 1 else "all"
    if arg in ("all", "r02_r01"):
        scenario_r02_r01()
    if arg in ("all", "no_cfg"):
        scenario_no_cfg()
    if arg in ("all", "old_app"):
        scenario_old_app()
    if arg in ("all", "r01_edges"):
        scenario_r01_edges()
    if arg in ("all", "thresholds"):
        scenario_thresholds()
    if arg in ("all", "main"):
        scenario_main()
        scenario_main_splash_shot()
    if arg == "inspect":
        scenario_inspect()
    print("SIM DONE ->", OUT_DIR)


if __name__ == "__main__":
    main_cli()
