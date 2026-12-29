"""骑行 HUD 固件开机入口：开机图 3 秒 -> 连接进度页 -> 骑行 HUD / 配网。

v4.5（2026-12-29，R02+R03）：
- 开机图固定展示 3 秒，不再阻塞等 WiFi（旧版 wifi_connect(timeout_s=20)
  在热点没开/开得慢时最长把开机图停 20 秒）；
- 一上电（画开机图之前）就「非阻塞」发起 WiFi 连接：读 wifi.txt + wlan.connect()
  立即返回，和 3 秒开机图展示完全并行，不占任何额外时间；
- 3 秒到直接进 hud.run()：先显示「连接进度」页（1 WiFi / 2 App / 3 Amap
  三步打勾），三勾齐自动进漫游 HUD（R02 的界面就是开机后的第一屏）；
- 开机时长按 A 1.5 秒仍进维护模式（配网 / 更新板端程序），
  检测放在 3 秒窗口里做，按住时到 1.5 秒立即进，不额外加时。

救援：若本文件出错，用 mpremote 删掉它，重启会走原厂 main_factory.py。
"""

import sys
import time

for path in ("/lib", "/apps"):
    if path not in sys.path:
        sys.path.insert(0, path)

import _board as B

SPLASH_MS = 3000          # 开机图固定展示时长（R03）
LONG_PRESS_MS = 1500      # 开机长按 A 进维护模式的阈值


def wifi_start():
    """非阻塞发起 WiFi 连接：读完 /wifi.txt 调 wlan.connect() 就返回。

    不等连接结果（旧版 wifi_connect 的阻塞等待已从启动路径移除），
    连没连上由 hud.py 的连接状态机轮询 isconnected()。
    """
    try:
        import network
        wlan = network.WLAN(network.STA_IF)
        wlan.active(True)
        if wlan.isconnected():
            return wlan
        try:
            with open(B.WIFI_CONF) as fh:
                ssid = fh.readline().strip()
                pwd = fh.readline().strip()
        except Exception:
            return wlan
        if ssid:
            wlan.connect(ssid, pwd)
        return wlan
    except Exception:
        return None


def draw_splash(disp):
    """画自定义开机图（/boot_splash.bin，160x128 RGB565）。"""
    try:
        with open("/boot_splash.bin", "rb") as fh:
            data = fh.read()
        if len(data) == B.W * B.H * 2:
            disp.buf[:] = data
            disp.show()
            return True
    except Exception:
        pass
    return False


def wait_splash(ms=SPLASH_MS):
    """开机图展示窗口：固定展示 ms 毫秒，期间长按 A >=1.5s 返回 True。

    按住 A 时一满 1.5s 立即返回（保持老手感：长按就进维护模式，不等满 3 秒）。
    """
    try:
        import machine
        pin = machine.Pin(13, machine.Pin.IN)
    except Exception:
        pin = None
    t0 = time.ticks_ms()
    press_at = -1
    while True:
        now = time.ticks_ms()
        if pin is not None and pin.value() == 1:
            if press_at < 0:
                press_at = now
            elif time.ticks_diff(now, press_at) >= LONG_PRESS_MS:
                return True
        else:
            press_at = -1
        if time.ticks_diff(now, t0) >= ms:
            return False
        time.sleep_ms(20)


def main():
    try:
        disp = B.Display()
    except Exception:
        disp = None

    # 先发起连接（非阻塞，几毫秒就返回），再画开机图：
    # 连网与 3 秒开机图展示完全并行，不优先占显示时间也不等展示结束
    wlan = wifi_start()
    if disp is not None:
        draw_splash(disp)

    # 配网优先：开机图窗口内长按 A 直接进维护模式，不连热点、不进 HUD
    if wait_splash():
        # 进维护模式前先关掉 STA，避免后台连热点干扰配网 AP
        try:
            import network
            network.WLAN(network.STA_IF).active(False)
        except Exception:
            pass
        wlan = None
        try:
            import config_ap
            config_ap.run(disp=disp)
            return
        except Exception as exc:
            sys.print_exception(exc)
            return

    # 默认：进 HUD（先显示连接进度页，三勾齐自动进漫游界面）
    import hud
    hud.run(wlan=wlan)


try:
    main()
except Exception as exc:
    sys.print_exception(exc)
    try:
        import hud
        hud.run()
    except Exception:
        pass
