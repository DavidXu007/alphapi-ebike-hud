"""PC 端预览 HUD v3 双页布局（160x128 TFT，放大 5 倍输出 PNG）。

仅用于看 UI 效果，不是板端代码。板端数字用 _fontbig（Arial Bold 点阵），
这里用 Arial Bold 近似；中文用微软雅黑近似板载 HZK16。
"""

import os

from PIL import Image, ImageDraw, ImageFont

W, H, SCALE = 160, 128, 5
BG = (0, 0, 0)
CYAN = (60, 210, 220)
GREEN = (60, 220, 120)
YELLOW = (250, 210, 60)
WHITE = (255, 255, 255)
RED = (235, 60, 60)
GREY = (70, 76, 86)
LIGHT = {0: GREY, 1: RED, 2: GREEN, 3: YELLOW}


def font(size):
    for p in ["C:/Windows/Fonts/arialbd.ttf", "C:/Windows/Fonts/arial.ttf"]:
        try:
            return ImageFont.truetype(p, size)
        except Exception:
            continue
    return ImageFont.load_default()


def zhfont(size):
    for p in ["C:/Windows/Fonts/msyhbd.ttc", "C:/Windows/Fonts/msyh.ttc"]:
        try:
            return ImageFont.truetype(p, size)
        except Exception:
            continue
    return font(size)


def render_hud(speed=42, direction="东北", light=1, countdown=18,
               next_s=-1, nextlight=0, road="中山北大街"):
    """HUD 页 v4.1：上=车速|方向，下=当前灯(唯一读秒)|右下道路名。

    高德无独立下一灯数据，v4.1 删掉重复的下一灯行；next_s/nextlight
    仅为兼容旧调用保留，不再渲染。
    """
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)

    spd = str(speed)
    f = font(48)
    d.text((6, -2), spd, font=f, fill=WHITE)
    d.text((10 + d.textlength(spd, font=f), 34), "km/h", font=font(12), fill=CYAN)
    d.text((94, 2), direction, font=zhfont(30), fill=YELLOW)
    d.line([(4, 58), (W - 4, 58)], fill=GREY, width=1)

    lc = LIGHT.get(light, GREY)
    d.rectangle([(2, 64), (10, 102)], fill=lc)
    d.text((14, 54), str(countdown), font=font(48), fill=lc)

    if road:
        d.text((108, 88), road[:3], font=zhfont(16), fill=CYAN)
    return img.resize((W * SCALE, H * SCALE), Image.NEAREST)


def render_navi(speed=42, turn="左转", seg="300米", nextroad="解放内大街",
                light=1, countdown=18, direction="东北"):
    """导航页 v4（用户 2026-12-02 重排）：三行两列，红绿灯读秒提到行1大字。

      行1  左=红绿灯倒数读秒(超大/灯色)   右=当前车速(超大/白)
      行2  左=下一步转向(黄大字)          右=路口距离几公里(白/右对齐)
      行3  左=方向朝向/方位(黄大字)       右=地名(青)

    对比 v3.2：读秒由行3的 24px 小字升到行1的 48px 大字；转向词从行1
    挪到行2左；方位大字从行2右挪到行3左；地名仍在行3右。
    """
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)

    # ---- 行1 y=0..48：左上 灯色读秒大字 | 右上 车速大字 ----
    lc = LIGHT.get(light, GREY)
    cd = str(countdown) if countdown >= 0 else "--"
    fbig = font(48)
    # 灯态色块：两位数时放在数字左侧；三位数(>99s)省略色块、数字左移让位
    if len(cd) <= 2:
        d.rectangle([(6, 4), (18, 42)], fill=lc)
        cx = 22
    else:
        cx = 6
    d.text((cx, -2), cd, font=fbig, fill=lc)
    d.text((cx + d.textlength(cd, font=fbig), 34), "s", font=font(12), fill=lc)

    spd = str(speed)
    fspd = font(48) if len(spd) <= 2 else font(36)
    d.text((96, -2), spd, font=fspd, fill=WHITE)
    d.line([(4, 48), (W - 4, 48)], fill=GREY, width=1)

    # ---- 行2 y=50..82：左 转向词 | 右 距离（数字+中文单位，整体右对齐）----
    d.text((6, 48), turn, font=zhfont(30), fill=YELLOW)
    head = "".join(c for c in seg if c.isdigit() or c == ".")
    unit = seg[len(head):]
    fnum, fzh = font(24), zhfont(16)
    gap = 2
    seg_w = d.textlength(head, font=fnum) + gap + d.textlength(unit, font=fzh)
    sx = W - 6 - seg_w
    d.text((sx, 52), head, font=fnum, fill=WHITE)
    d.text((sx + d.textlength(head, font=fnum) + gap, 58), unit, font=fzh, fill=WHITE)
    d.line([(4, 84), (W - 4, 84)], fill=GREY, width=1)

    # ---- 行3 y=86..124：左 方位朝向 | 右 地名 ----
    d.text((6, 88), direction, font=zhfont(30), fill=YELLOW)
    if nextroad:
        d.text((92, 98), nextroad[:4], font=zhfont(16), fill=CYAN)
    return img.resize((W * SCALE, H * SCALE), Image.NEAREST)


if __name__ == "__main__":
    base = os.path.dirname(os.path.abspath(__file__)) + os.sep
    render_hud().save(base + "hud_preview.png")
    render_hud(speed=0, direction="未知", light=1, countdown=15,
               road="建国路").save(base + "hud_preview_red.png")
    # v4.1 三位数读秒边界：确认不与右下角地名重叠、不截断
    render_hud(speed=38, direction="东", light=1, countdown=146,
               road="人民东路").save(base + "hud_preview_v41_3digit.png")
    # 导航页 v4 三种典型场景（红灯大字 / 绿灯+长距离 / 三位数读秒边界）
    render_navi().save(base + "hud_preview_navi_v4.png")
    render_navi(speed=58, turn="右转", seg="1.2公里",
                nextroad="建设门外大街", light=2, countdown=3,
                direction="东南").save(base + "hud_preview_navi_v4_demo.png")
    render_navi(speed=36, turn="直行", seg="850米",
                nextroad="中山北大街", light=1, countdown=107,
                direction="西北").save(base + "hud_preview_navi_v4_long.png")
    # 兼容旧文件名（内容已是 v4）
    render_navi(speed=58, turn="右转", seg="1.2公里",
                nextroad="建设门外大街", light=2, countdown=3,
                direction="东南").save(base + "hud_preview_demo.png")
    render_navi().save(base + "hud_preview_navi.png")
    print("saved 4 previews + 3 navi-v4 previews")
