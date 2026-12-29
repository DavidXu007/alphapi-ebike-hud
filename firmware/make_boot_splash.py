"""把任意图片转成 AlphaPi One S 的开机图 boot_splash.bin。

板端 main.py 已内置 splash 逻辑：开机读 /boot_splash.bin，长度须为
160*128*2 = 40960 字节，disp.buf[:] = data 后 show()。MicroPython 没有
PNG 解码器，所以输入的 PNG 必须在 PC 端转成 RGB565 裸数据，板端代码不用动。

用法:
    python make_boot_splash.py "splash.png"
    python make_boot_splash.py in.png --threshold 190   # 墨迹更饱满
    python make_boot_splash.py in.png --invert          # 黑底白字

产出:
    boot_splash.bin          40960 字节 RGB565(大端)，上传到板子根目录
    boot_splash_preview.png  5 倍放大预览，模拟 160x128 实际观感
"""

import argparse
from pathlib import Path
from PIL import Image, ImageOps

W, H, SCALE = 160, 128, 5
OUT_BIN = "boot_splash.bin"
OUT_PNG = "boot_splash_preview.png"


def fit_to_screen(img):
    """等比缩放 + 白底居中留白(contain)，任何输入比例都不会切掉笔画。"""
    scale = min(W / img.width, H / img.height)
    nw = max(1, round(img.width * scale))
    nh = max(1, round(img.height * scale))
    fitted = img.resize((nw, nh), Image.LANCZOS)
    canvas = Image.new("RGB", (W, H), (255, 255, 255))
    canvas.paste(fitted, ((W - nw) // 2, (H - nh) // 2))
    return canvas, (nw, nh)


def to_rgb565(img, threshold, invert):
    """灰度 -> 纯黑白 -> RGB565 大端字节流（白=FFFF 黑=0000）。"""
    # 自动拉对比度：救回浅灰底 / 发灰的墨色
    g = ImageOps.autocontrast(img.convert("L"), cutoff=1)
    # 先缩小再二值化，边缘比先二值化后缩小更干净
    bw = g.point(lambda p: 255 if p > threshold else 0)

    black, white = 0x0000, 0xFFFF
    if invert:
        black, white = white, black

    buf = bytearray()
    for p in bw.tobytes():  # L 模式每像素 1 字节，比 getdata() 快且无弃用警告
        v = white if p > 127 else black
        buf.append(v >> 8)
        buf.append(v & 0xFF)
    return bytes(buf), bw


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src", help="输入图片路径")
    ap.add_argument("--threshold", type=int, default=160,
                    help="黑白分界 0-255；调大墨迹更饱满(默认160)，调小更干净但细笔画可能断")
    ap.add_argument("--invert", action="store_true", help="改成黑底白字")
    args = ap.parse_args()

    src = Path(args.src)
    if not src.exists():
        raise SystemExit("找不到图片: %s" % src)

    img = Image.open(src).convert("RGB")
    canvas, fitted = fit_to_screen(img)
    data, bw = to_rgb565(canvas, args.threshold, args.invert)
    assert len(data) == W * H * 2, len(data)

    Path(OUT_BIN).write_bytes(data)
    bw.resize((W * SCALE, H * SCALE), Image.NEAREST).save(OUT_PNG)

    ink = sum(1 for p in bw.tobytes() if p < 128)
    print("源图尺寸 : %s -> 适配后 %s" % (img.size, fitted))
    print("输出     : %s  %d 字节 (RGB565 大端, 白=FFFF 黑=0000)" % (OUT_BIN, len(data)))
    print("预览     : %s (5 倍放大)" % OUT_PNG)
    print("黑色像素 : %d / %d = %.1f%%" % (ink, W * H, 100.0 * ink / (W * H)))
    print("上传命令 : python -m mpremote connect COM7 fs cp boot_splash.bin :/boot_splash.bin")


if __name__ == "__main__":
    main()
