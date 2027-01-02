#!/usr/bin/env python3
"""AlphaPi One S only. No flash erasure. Preserve WiFi and vendor libraries."""
import glob,sys,time,hashlib,datetime,os
from pathlib import Path
HERE=Path(__file__).resolve().parent
LIVE='/hud.py'
BAK='/a5prev.bak'
STAGE='/a5stage.py'
OLD='/a5swap.bak'
A5=b"A5_VERSION='A5.1'"
def check(ok,reason):
    if not ok:raise RuntimeError(reason)
def digest(b):return hashlib.sha256(b).hexdigest()
def until(s,marker,limit=10):
    end=time.monotonic()+limit
    buf=bytearray()
    while time.monotonic()<end:
        buf.extend(s.read(1))
        if buf.endswith(marker):return bytes(buf[:-len(marker)])
    raise RuntimeError('串口响应超时，检查板子和占用程序')
class Board:
    def __init__(self,s):self.s=s
    def enter(self):
        s=self.s
        s.reset_input_buffer()
        for _ in range(3):
            s.write(b'\r\x03');time.sleep(.13)
        s.write(b'\r\x01')
        until(s,b'raw REPL; CTRL-B to exit\r\n>',5)
    def run(self,src):
        s=self.s
        b=src.encode()
        for start in range(0,len(b),192):
            s.write(b[start:start+192]);time.sleep(.007)
        s.write(b'\x04')
        until(s,b'OK',4)
        v=until(s,b'\x04',20);err=until(s,b'\x04')
        until(s,b'>')
        check(not err,err.decode(errors='replace'))
        return v.strip()
    def exists(self,p):return self.run("print(%r in os.listdir('/'))"%p[1:])==b'True'
    def read(self,p):
        data=bytearray()
        size=int(self.run("print(os.stat(%r)[6])"%p))
        check(0<size<=131072,'文件长度异常 '+p)
        for off in range(0,size,1024):
            line=self.run("f=open(%r,'rb');f.seek(%d);print(binascii.hexlify(f.read(1024)).decode());f.close()"%(p,off))
            data.extend(bytes.fromhex(line.decode().splitlines()[-1]))
        check(len(data)==size,'读取不完整')
        return bytes(data)
    def write(self,p,b):
        check(not self.exists(p),'临时路径已占用 '+p)
        for i in range(0,len(b),448):
            self.run("f=open(%r,%r);n=f.write(binascii.unhexlify(%r));f.close();assert n==%d"%(p,'ab' if i else 'wb',b[i:i+448].hex(),len(b[i:i+448])))
        check(self.read(p)==b,'逐字节回读不符 '+p)
    def move(self,a,b):self.run("os.rename(%r,%r)"%(a,b))
    def rm(self,p):self.run("os.remove(%r)"%p)
    def smoke(self):
        code="""import sys,gc
for p in ('/','/lib','/apps'):
 if p not in sys.path:sys.path.append(p)
gc.collect()
import a5stage as h5
d5=h5.B.Display(use_hw=False)
h5.apply({'mode':1,'speed':0,'light':1,'countdown':9,'turn':'D6B1D0D0','seg':'3238C3D7','rdist':1200,'amap':0})
h5.draw_navi(d5)
h5.state['turn']='D3D2D7AA'
h5.draw_navi(d5)
h5.draw(d5)
print('STAGE_PASS')"""
        check(b'STAGE_PASS' in self.run(code),'板端导入或绘制失败')
def install(board,restore=False):
    b=board
    b.run("import os,sys,machine,gc;import ubinascii as binascii;gc.collect()")
    ident=b.run("print(sys.implementation.name,os.uname().machine)").lower()
    check(b'micropython' in ident and (b'esp32' in ident or b'alphapi' in ident),'设备类型不符')
    if not b.exists(LIVE) and b.exists(OLD):
        b.move(OLD,LIVE)
        raise RuntimeError('检测到中断，已恢复原文件。请检查暂存文件后再继续')
    check(b.exists(LIVE) and b.exists('/main.py') and b.exists('/HZK16'),'缺少 HUD 文件或字库，已停止')
    cur=b.read(LIVE)
    check(b'CONN_AMAP_MAX_AGE' in cur and b'7777' in cur and b'def run(' in cur,'未识别为兼容的 HUD，已停止')
    target=b.read(BAK) if restore else (HERE/'hud.py').read_bytes()
    if cur==target:print('板上已是目标版本，未修改');return
    if restore:check(A5 in cur and b'CONN_AMAP_MAX_AGE' in target,'恢复对象不符')
    else:check(A5 in target and A5 not in cur,'请先核对版本')
    check(not b.exists(STAGE) and not b.exists(OLD),'发现上次暂存文件，请保留并检查')
    saved=HERE/'backups'/datetime.datetime.now().strftime('%Y%m%d-%H%M%S-%f')
    saved.mkdir(parents=True)
    (saved/'hud.py').write_bytes(cur)
    check((saved/'hud.py').read_bytes()==cur,'本机备份不符')
    print('本机备份',saved,'SHA256',digest(cur),flush=True)
    if not restore:
        if b.exists(BAK):check(b.read(BAK)==cur,'板载备份与现程序不同，停止')
        else:b.write(BAK,cur)
    try:
        b.write(STAGE,target)
        b.smoke()
    except Exception:
        if b.exists(STAGE):b.rm(STAGE)
        raise
    b.move(LIVE,OLD)
    try:
        b.move(STAGE,LIVE)
        check(b.read(LIVE)==target,'安装后回读失败')
    except BaseException:
        if b.exists(LIVE):b.move(LIVE,STAGE)
        b.move(OLD,LIVE)
        raise
    b.rm(OLD)
    print('板端程序已核验',digest(target),flush=True)
def main():
    import serial
    check(sys.argv[1:] in ([],['--restore']),'仅支持 --restore')
    ports=glob.glob('/dev/cu.usbmodemAlphaPi_ONES*')
    check(len(ports)==1,'请仅连接一块 AlphaPi One S')
    restore='--restore' in sys.argv
    with serial.Serial(ports[0],115200,timeout=.15,write_timeout=4,exclusive=True) as s:
        b=Board(s);b.enter()
        try:install(b,restore)
        finally:
            s.write(b'\x02\r\x03');time.sleep(.15)
            s.write(b'\x04')
        log=bytearray()
        end=time.monotonic()+18
        marker=b'HUD ready' if restore else b'HUD ready A5'
        while time.monotonic()<end:
            log.extend(s.read(256))
            if marker in log:break
        check(marker in log,'未收到启动标志，检查屏幕，必要时运行恢复程序')
        print('恢复验证通过' if restore else 'A5 启动验证通过')
if __name__=='__main__':
    try:main()
    except Exception as exc:print('停止：',exc);sys.exit(1)
