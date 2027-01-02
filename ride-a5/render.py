"""Run from a checkout with the upstream firmware/ directory. Python 3.9+, Pillow."""
import builtins
import importlib.util
from pathlib import Path
import sys
from PIL import Image, ImageChops, GifImagePlugin, PngImagePlugin

HERE = Path(__file__).resolve().parent
FW = HERE.parent / 'firmware'
OUT = HERE / 'images'
OUT.mkdir(exist_ok=True)

def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod

# Use upstream's virtual hardware and the actual HZK16 file, not a PC typeface.
sim = load('sim', FW / 'sim/sim_hud.py')
old_open = builtins.open
sim.build_stubs()
builtins.open = old_open
import framebuf
def blit(self, src, x, y, key):
    for j in range(src.h):
        for i in range(src.w):
            p = (j * src.w + i) * 2
            value = src.buf[p] + (src.buf[p+1] << 8)
            if value != key:
                self.fill_rect(x+i, y+j, 1, 1, value)
framebuf.FrameBuffer.blit = blit
zh = load('board_zh', FW / '_zh.py')
zh.HZK_PATH = str(FW / 'fonts/HZK16')
sys.modules['_zh'] = zh
import _board as board
original = load('old_hud', FW / 'hud.py')
hud = load('a5_hud', HERE / 'hud.py')
sim.SIM.now = 10000
disp = board.Display(use_hw=False)

def hexgb(s):
    return s.encode('gb2312').hex().upper()

def snapshot():
    # Display.buf stores RGB565, most significant byte first.
    values = []
    for k in range(0, len(disp.buf), 2):
        v = (disp.buf[k] << 8) | disp.buf[k+1]
        values.append(((v >> 11)*255//31, ((v >> 5)&63)*255//63, (v&31)*255//31))
    out = Image.new('RGB', (160,128))
    out.putdata(values)
    return out

def frame(mod=hud, day=False, nav=True, turn='右转', speed=17, distance='28米',
          road='广渠门内大街', target='幸福大街', remain=14200, seconds=1620,
          light=1, cd=29, left=0, lc=-1, age=0):
    mod.DAY = day
    fields = dict(speed=speed, dir=90, mode=int(nav), turn=hexgb(turn),
                  seg=hexgb(distance), roadh=hexgb(road), nextroadh=hexgb(target),
                  rdist=remain, rtime=seconds, light=light, countdown=cd,
                  nextlight=left, next=lc, amap=age)
    mod.apply(mod.parse_payload('&'.join('%s=%s' % item for item in fields.items())))
    (mod.draw_navi if nav else mod.draw)(disp)
    return snapshot()

def grid(images, columns, scale=3):
    rows = (len(images)+columns-1)//columns
    out = Image.new('RGB',(166*columns-6,134*rows-6),'#405061')
    for j, im in enumerate(images):
        out.paste(im, ((j%columns)*166, (j//columns)*134))
    return out.resize((out.width*scale,out.height*scale),0)

cases = [
    dict(nav=False, speed=23, light=0, cd=-1),
    dict(),
    dict(speed=0, turn='直行', cd=10, target='广渠门内大街'),
    dict(speed=15, turn='直行', remain=80)
]
for mode, day in [('night',False),('day',True)]:
    shots = [frame(day=day, **c) for c in cases]
    grid(shots,2).save(OUT/(mode+'.png'))
    for name, pic in zip(['cruise','right','stop','finish'],shots):
        pic.save(OUT/(mode+'-'+name+'.png'))
grid([frame(original),frame()],2).save(OUT/'compare.png')
grid([frame(turn='左转', left=1, lc=8, speed=0),frame(turn='左转',speed=0),
      frame(turn='直行',age=4,speed=0),frame(distance='1.2公里',target='北京市朝阳区建国门外大街辅路')],2).save(OUT/'edge.png')
def same(a,b):
    return ImageChops.difference(a,b).getbbox() is None
assert same(frame(),frame(light=2,cd=12))
assert same(frame(turn='左转',speed=0),frame(turn='左转',speed=0,light=0))
assert not same(frame(turn='左转',speed=0),frame(turn='左转',speed=0,left=1,lc=8))
assert same(frame(turn='直行',age=4),frame(turn='直行',light=0))
assert not same(frame(turn='直行',remain=150),frame(turn='直行',remain=151))
assert not same(frame(turn='右转',remain=80),frame(turn='直行',remain=80))
assert same(frame(turn='直行',cd=100),frame(turn='直行',light=0))
sequence = [cases[0],dict(nav=False,speed=12,cd=6)]
sequence += [dict(turn='直行',speed=0,cd=n,target='广渠门内大街') for n in range(5,0,-1)]
sequence += [dict(turn='直行',speed=0,cd=25,light=2,target='广渠门内大街')]
sequence += [dict(distance=d,speed=v,remain=r,seconds=t,light=0) for d,v,r,t in
             [('1.2公里',20,1500,360),('300米',23,600,180),('100米',21,400,130),
              ('28米',17,328,120),('6米',10,306,115)]]
sequence += [cases[3],dict(turn='直行',remain=15,speed=7)]
frames = [grid([frame(day=day,**c) for day in (False,True)],2) for c in sequence]
frames[0].save(OUT/'ride.gif',save_all=True,append_images=frames[1:],
               duration=[1800,1200]+[1000]*6+[1400]*7,loop=0,disposal=2)
print('7 checks passed. Frames:',len(frames))
