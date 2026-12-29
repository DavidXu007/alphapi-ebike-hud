"""AlphaPi One S 板级公共模块（MicroPython）

只依赖 machine / st7789 / framebuf，不依赖 forTeach231128，避免它阻塞。
颜色：面板要求 RGB565 高字节在前；ESP32 上 framebuf 用小端写 uint16，
所以所有颜色常量都经 rgb() 交换，可以直接传给 framebuf 使用。

AlphaPi One S（ESP32-S2R2，160x128 ST7789）。
"""

import framebuf
import time

from _font6x12 import CW, CH, FIRST, DATA

W = 160
H = 128

_GLYPH_COUNT = len(DATA) // CH


def rgb(r, g, b):
    v = ((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3)
    return ((v << 8) | (v >> 8)) & 0xFFFF


BLACK = rgb(0, 0, 0)
WHITE = rgb(255, 255, 255)
DIM = rgb(120, 128, 140)
GREY = rgb(70, 76, 86)
BG = rgb(10, 14, 22)
CARD = rgb(22, 28, 40)
RED = rgb(235, 60, 60)
GREEN = rgb(60, 220, 120)
BLUE = rgb(70, 140, 255)
CYAN = rgb(60, 210, 220)
YELLOW = rgb(250, 210, 60)
ORANGE = rgb(255, 150, 50)
PURPLE = rgb(160, 110, 250)
PINK = rgb(250, 110, 170)

ACCENT = ORANGE


def text_width(s, scale=1):
    return len(s) * CW * scale


def text(fb, s, x, y, fg, bg=None, scale=1):
    """在位图上写字。bg 不为 None 时先铺底色，用于覆盖旧字。"""
    if bg is not None:
        fb.fill_rect(x, y, text_width(s, scale), CH * scale, bg)
    ox = x
    for ch in s:
        code = ord(ch)
        if code < FIRST or code >= FIRST + _GLYPH_COUNT:
            code = 63
        base = (code - FIRST) * CH
        for row in range(CH):
            bits = DATA[base + row]
            if not bits:
                continue
            col = 0
            while col < CW:
                if bits & (1 << (CW - 1 - col)):
                    run = 1
                    while col + run < CW and bits & (1 << (CW - 1 - col - run)):
                        run += 1
                    fb.fill_rect(ox + col * scale, y + row * scale, run * scale, scale, fg)
                    col += run
                else:
                    col += 1
        ox += CW * scale


def text_center(fb, s, y, fg, bg=None, scale=1):
    text(fb, s, (W - text_width(s, scale)) // 2, y, fg, bg, scale)


KEY_PINS = {"A": 13, "B": 12, "C": 11, "D": 10}

# 可以做 ADC 的脚：0/3 是协处理器 UART，10-13 是按键，19/20 是 USB，
# 这几路一旦配成 ADC 就会把数字功能抢走（实测按键会直接失效）。
ADC_PINS = tuple(p for p in range(0, 19) if p not in (0, 3, 10, 11, 12, 13))


_SHARED = None


class Display:
    """160x128 横屏。use_hw=False 时只建内存帧缓冲，供 PC 预览使用。"""

    def __new__(cls, use_hw=True, *args, **kwargs):
        global _SHARED
        if use_hw and _SHARED is not None:
            return _SHARED
        return object.__new__(cls)

    def __init__(self, use_hw=True, rotation=1, baudrate=26666666):
        global _SHARED
        if getattr(self, "_ready", False):
            return
        self.buf = bytearray(W * H * 2)
        self.fb = framebuf.FrameBuffer(self.buf, W, H, framebuf.RGB565)
        self.tft = None
        if not use_hw:
            self._ready = True
            return
        import hal
        import machine
        import st7789
        spi = machine.SPI(2, baudrate=baudrate, polarity=0, phase=0,
                          sck=machine.Pin(hal.gpio_map["tft_sck"]),
                          mosi=machine.Pin(hal.gpio_map["tft_mosi"]))
        self.tft = st7789.ST7789(spi, 128, 160,
                                 reset=machine.Pin(hal.gpio_map["tft_rest"], machine.Pin.OUT),
                                 cs=machine.Pin(hal.gpio_map["tft_cs"], machine.Pin.OUT),
                                 dc=machine.Pin(hal.gpio_map["tft_dc"], machine.Pin.OUT),
                                 backlight=machine.Pin(hal.gpio_map["tft_bgl"], machine.Pin.OUT),
                                 rotation=rotation)
        self.tft.init()
        self.tft.inversion_mode(False)
        self._ready = True
        _SHARED = self

    def show(self):
        if self.tft is not None:
            self.tft.blit_buffer(self.buf, 0, 0, W, H)

    def clear(self, color=BLACK):
        self.fb.fill(color)


class Keys:
    """A=GPIO13 B=GPIO12 C=GPIO11 D=GPIO10，外部下拉，按下为 1。"""

    def __init__(self, debounce_ms=25):
        import machine
        self.pins = {}
        for name in KEY_PINS:
            self.pins[name] = machine.Pin(KEY_PINS[name], machine.Pin.IN)
        self.state = {name: 0 for name in KEY_PINS}
        self.stamp = {name: 0 for name in KEY_PINS}
        self.debounce_ms = debounce_ms

    def poll(self):
        """返回本次新按下的键名列表。"""
        hits = []
        now = time.ticks_ms()
        for name, pin in self.pins.items():
            value = pin.value()
            if value != self.state[name] and time.ticks_diff(now, self.stamp[name]) > self.debounce_ms:
                self.stamp[name] = now
                self.state[name] = value
                if value:
                    hits.append(name)
        return hits

    def held(self, name):
        return self.pins[name].value() == 1


def accel():
    """SC7A20 三轴原始值，约 1000 = 1g。"""
    import protocol
    return protocol.GetAccelerationRaw()


WIFI_CONF = "/wifi.txt"
TZ_OFFSET = 8 * 3600


def wifi_connect(timeout_s=20):
    """读 /wifi.txt（第一行 SSID，第二行密码）并连接，失败返回 None。"""
    import network
    wlan = network.WLAN(network.STA_IF)
    wlan.active(True)
    if wlan.isconnected():
        return wlan
    try:
        with open(WIFI_CONF) as fh:
            ssid = fh.readline().strip()
            pwd = fh.readline().strip()
    except Exception:
        return None
    if not ssid:
        return None
    wlan.connect(ssid, pwd)
    start = time.ticks_ms()
    while not wlan.isconnected():
        if time.ticks_diff(time.ticks_ms(), start) > timeout_s * 1000:
            return None
        time.sleep_ms(200)
    return wlan


def ntp_sync(host="ntp.aliyun.com"):
    """联网后对时，返回同步后的 epoch 秒。"""
    import ntptime
    ntptime.host = host
    ntptime.settime()
    return time.time()


def localtime():
    """本地时间（东八区），返回 time.localtime 结构。"""
    return time.localtime(time.time() + TZ_OFFSET)


def wifi_scan():
    """返回 [(ssid, rssi, channel, security)]，已按信号强度排序。"""
    import network
    wlan = network.WLAN(network.STA_IF)
    if not wlan.active():
        wlan.active(True)
    out = []
    for item in wlan.scan():
        ssid = item[0]
        try:
            ssid = ssid.decode()
        except Exception:
            pass
        out.append((ssid, item[3], item[2], item[4]))
    out.sort(key=lambda r: -r[1])
    return out
