"""GB2312 中文点阵渲染：用板上现成的 /HZK16（16x16 字库，267616 字节）。

汉字用 GB2312 字节串传入，避开 MicroPython 源码里的 UTF-8 编码问题：
    _zh.draw(fb, b"\xd6\xd0\xce\xc4", 8, 20, B.WHITE)   # 中文

scale=1 时走"字形缓存 + blit"，比逐点画快 8 倍左右；彩色不同各缓存一份。
"""

import framebuf

HZK_PATH = "/HZK16"

_KEY = 0x1FF8
_KEYMASK = 0xFF00FF00

_CACHE = {}
_IMG = {}
_FILE = None
_FILE_PATH = None


def _hzk():
    global _FILE, _FILE_PATH
    if _FILE is None or _FILE_PATH != HZK_PATH:
        _FILE = open(HZK_PATH, "rb")
        _FILE_PATH = HZK_PATH
        _CACHE.clear()
        _IMG.clear()
    return _FILE


def glyph(hi, lo):
    key = (hi << 8) | lo
    cached = _CACHE.get(key)
    if cached is not None:
        return cached
    if hi < 0xA1 or lo < 0xA1:
        return None
    index = ((hi - 0xA1) * 94 + (lo - 0xA1)) * 32
    fh = _hzk()
    fh.seek(index)
    data = fh.read(32)
    if len(data) < 32:
        return None
    _CACHE[key] = data
    return data


def _img(hi, lo, fg):
    key = (hi << 8) | lo | ((fg & 0xFFFF) << 16)
    img = _IMG.get(key)
    if img is not None:
        return img
    bits_all = glyph(hi, lo)
    if not bits_all:
        return None
    if len(_IMG) > 90:
        _IMG.clear()
    buf = bytearray(16 * 16 * 2)
    fb = framebuf.FrameBuffer(buf, 16, 16, framebuf.RGB565)
    fb.fill(_KEY)
    for row in range(16):
        bits = (bits_all[row * 2] << 8) | bits_all[row * 2 + 1]
        if not bits:
            continue
        col = 0
        while col < 16:
            if bits & (1 << (15 - col)):
                run = 1
                while col + run < 16 and bits & (1 << (15 - col - run)):
                    run += 1
                fb.fill_rect(col, row, run, 1, fg)
                col += run
            else:
                col += 1
    _IMG[key] = fb
    return fb


def width(codes, scale=1):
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


def draw(fb, codes, x, y, fg, bg=None, scale=1):
    """codes 为 GB2312 字节串；bg 不为 None 时先铺底色。"""
    count = width(codes, scale) // scale
    if bg is not None:
        fb.fill_rect(x, y, count * scale, 16 * scale, bg)
    if scale == 1:
        cx = x
        i = 0
        while i < len(codes):
            if codes[i] < 0xA1:
                cx += 8
                i += 1
                continue
            if i + 1 >= len(codes):
                break
            img = _img(codes[i], codes[i + 1], fg)
            if img is not None:
                fb.blit(img, cx, y, _KEY)
            cx += 16
            i += 2
        return
    cx = x
    i = 0
    while i < len(codes):
        if codes[i] < 0xA1:
            cx += 8 * scale
            i += 1
            continue
        if i + 1 >= len(codes):
            break
        bits_all = glyph(codes[i], codes[i + 1])
        if bits_all:
            for row in range(16):
                bits = (bits_all[row * 2] << 8) | bits_all[row * 2 + 1]
                if not bits:
                    continue
                col = 0
                while col < 16:
                    if bits & (1 << (15 - col)):
                        run = 1
                        while col + run < 16 and bits & (1 << (15 - col - run)):
                            run += 1
                        fb.fill_rect(cx + col * scale, y + row * scale, run * scale, scale, fg)
                        col += run
                    else:
                        col += 1
        cx += 16 * scale
        i += 2