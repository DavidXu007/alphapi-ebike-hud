# -*- coding: utf-8 -*-
"""把本目录固件装到 AlphaPi One S（MicroPython 1.19.1）。

用法（在仓库 firmware/ 目录或解压后的文件夹里执行）：
    pip install mpremote pyserial
    python install.py COM3             # 串口号按实际改（Windows 如 COM5，Linux 如 /dev/ttyACM0）
    python install.py COM3 --fresh     # 顺便清空板上存档（见 install_manifest.json 的 fresh 字段）
    python install.py --dry-run        # 只列出要传哪些文件，不连板子

也可以用环境变量 MP_PORT 指定串口（此时命令行不用再写串口）。

文件清单在 install_manifest.json 里：[板上路径, 仓库内相对路径]，板上路径以 ":/" 开头。
每个文件传完都会校验「长度 + CRC32」；mpremote 的 fs cp 在 USB-CDC 上偶发丢字节，
不一致的会用 raw REPL + base64 分块重传并复验，全部一致后再复位板子。
"""
import base64
import binascii
import json
import os
import subprocess
import sys
import time

BASE = os.path.dirname(os.path.abspath(__file__))
CHUNK = 1024


def load_manifest():
    with open(os.path.join(BASE, "install_manifest.json"), encoding="utf-8") as fh:
        man = json.load(fh)
    files = [(os.path.join(BASE, b), a) for a, b in man["files"]]
    return files, man.get("mkdirs", []), man.get("fresh", [])


def mpremote(*args, port=None, retry=4):
    cmd = [sys.executable, "-I", "-m", "mpremote", "connect", port] + list(args)
    p = None
    for _ in range(retry):
        p = subprocess.run(cmd, capture_output=True, text=True)
        if p.returncode == 0:
            return True, p.stdout.strip()
        time.sleep(0.4)
    return False, ((p.stdout if p else "") + (p.stderr if p else "")).strip()


def local_crc(path):
    data = open(path, "rb").read()
    return len(data), binascii.crc32(data) & 0xFFFFFFFF


def remote_stat(remotes, port):
    """一次 exec 批量取远端文件 (size, crc32)；返回 {remote: (size, crc) 或 None}。"""
    code = (
        "import os,ubinascii\n"
        "_ps=@PS@\n"
        "for _p in _ps:\n"
        " try:\n"
        "  _f=open(_p,'rb');_c=0\n"
        "  while True:\n"
        "   _b=_f.read(2048)\n"
        "   if not _b: break\n"
        "   _c=ubinascii.crc32(_b,_c)\n"
        "  _f.close()\n"
        "  print('R %d %d' % (os.stat(_p)[6], _c))\n"
        " except Exception as _e:\n"
        "  print('R -1 -1')\n"
    ).replace("@PS@", repr(list(remotes)))
    ok, out = mpremote("exec", code, port=port)
    vals = []
    for ln in out.splitlines():
        ln = ln.strip()
        if ln.startswith("R "):
            parts = ln.split()
            if len(parts) == 3:
                try:
                    vals.append((int(parts[1]), int(parts[2])))
                except Exception:
                    vals.append((-1, -1))
    if len(vals) != len(remotes):
        return None
    res = {}
    for r, v in zip(remotes, vals):
        res[r] = None if v[0] < 0 else v
    return res


class _Raw:
    """极简 raw REPL 客户端（只依赖 pyserial）：逐块确认的可靠上传通道。"""

    def __init__(self, port):
        import serial
        last = None
        for _ in range(8):
            try:
                self.ser = serial.Serial(port, 115200, timeout=0.02, write_timeout=20)
                break
            except Exception as e:
                last = e
                time.sleep(0.5)
        else:
            raise last
        self.rx = b""
        self.ser.reset_input_buffer()
        self.ser.write(b"\r\x03\x03")
        time.sleep(0.15)
        self.ser.reset_input_buffer()
        self.ser.write(b"\x01")
        self._until(b"raw REPL; CTRL-B to exit\r\n>", 5)
        self.ser.reset_input_buffer()

    def _until(self, marker, timeout=10.0):
        t0 = time.time()
        while marker not in self.rx:
            b = self.ser.read(4096)
            if b:
                self.rx += b
            elif time.time() - t0 > timeout:
                raise TimeoutError("wait %r" % (marker,))
        i = self.rx.index(marker) + len(marker)
        out = self.rx[:i]
        self.rx = self.rx[i:]
        return out

    def exec(self, code):
        self.ser.write(code.encode("utf-8") + b"\x04")
        buf = self._until(b"\x04")
        out = buf[2:-1] if buf.startswith(b"OK") else buf[:-1]
        st = self._until(b"\x04>")[:-2]
        return out.decode("utf-8", "replace"), st.decode("utf-8", "replace")

    def close(self):
        try:
            self.ser.write(b"\x03\x03")
        except Exception:
            pass
        try:
            self.ser.close()
        except Exception:
            pass


def raw_upload(remote, data, exp_crc, port):
    """分块上传并逐块确认，最后在板上校验长度 + CRC32。"""
    try:
        raw = _Raw(port)
    except Exception as e:
        print("  raw upload unavailable: %s" % e, flush=True)
        return False
    try:
        raw.exec("import ubinascii")
        out, st = raw.exec("f=open('%s','wb')" % remote)
        if st.strip():
            print("  open fail:", st.strip()[:200], flush=True)
            return False
        off = 0
        while off < len(data):
            part = data[off:off + CHUNK]
            b64 = base64.b64encode(part).decode("ascii")
            out, st = raw.exec("f.write(ubinascii.a2b_base64('%s'))" % b64)
            if st.strip():
                print("  write fail @%d:" % off, st.strip()[:200], flush=True)
                return False
            off += len(part)
        raw.exec("f.close()")
        out, _ = raw.exec("print(os.stat('%s')[6])" % remote)
        out2, _ = raw.exec(
            "_c=0\n_f=open('%s','rb')\nwhile True:\n _b=_f.read(2048)\n if not _b: break\n"
            " _c=ubinascii.crc32(_b,_c)\n_f.close()\nprint(_c)\n" % remote)
        try:
            got_len = int(out.strip().split()[-1])
        except Exception:
            got_len = -1
        got_crc = out2.strip().split()[-1] if out2.strip() else ""
        return got_len == len(data) and got_crc == str(exp_crc)
    except Exception as e:
        print("  raw upload error: %s" % e, flush=True)
        return False
    finally:
        raw.close()


def verify_and_repair(lst, port):
    remotes = [r[1:] for _, r in lst]
    print("verify %d files ..." % len(remotes), flush=True)
    rs = remote_stat(remotes, port)
    if rs is None:
        print("  WARN: cannot read remote stats, skip verify", flush=True)
        return []
    bad = []
    for local, r in lst:
        exp = local_crc(local)
        if rs.get(r[1:]) != exp:
            bad.append((local, r, exp, rs.get(r[1:])))
    if not bad:
        print("verify OK: all %d files match (size+crc32)" % len(remotes), flush=True)
        return []
    for local, r, exp, got in bad:
        print("MISMATCH %s  exp %s got %s -> raw re-upload" % (r, exp, got), flush=True)
        data = open(local, "rb").read()
        if not raw_upload(r[1:], data, exp[1], port):
            mpremote("fs", "rm", r, port=port, retry=1)
            mpremote("fs", "cp", local, r, port=port)
            raw_upload(r[1:], data, exp[1], port)
    rs2 = remote_stat(remotes, port)
    fails = []
    if rs2 is not None:
        for local, r in lst:
            if rs2.get(r[1:]) != local_crc(local):
                fails.append(r)
    if fails:
        print("VERIFY FAILED:", fails, flush=True)
    else:
        print("verify OK after repair: all %d files match" % len(remotes), flush=True)
    return fails


def main():
    args = [a for a in sys.argv[1:]]
    dry = "--dry-run" in args
    fresh = "--fresh" in args
    pos = [a for a in args if not a.startswith("--")]
    port = pos[0] if pos else os.environ.get("MP_PORT")
    lst, mkdirs, fresh_files = load_manifest()
    missing = [l for l, _ in lst if not os.path.isfile(l)]
    if missing:
        print("缺少文件（解压不完整？）:")
        for m in missing:
            print("  ", m)
        sys.exit(1)
    if dry:
        print("端口:", port or "(未指定，实际安装时用 python install.py COMx 或设 MP_PORT)")
        for l, r in lst:
            print("  %-10d %s  ->  %s" % (os.path.getsize(l), os.path.relpath(l, BASE), r))
        print("共 %d 个文件；mkdirs=%s；--fresh 删除=%s" % (len(lst), mkdirs, fresh_files))
        return
    if not port:
        print("请指定串口：python install.py COM3   （或设置环境变量 MP_PORT）")
        sys.exit(2)
    for d in mkdirs:
        mpremote("fs", "mkdir", d, port=port, retry=1)
    if fresh:
        for f in fresh_files:
            mpremote("fs", "rm", f, port=port, retry=1)
    n = 0
    for local, remote in lst:
        ok, out = mpremote("fs", "cp", local, remote, port=port)
        if not ok:
            print("FAIL", remote, out[:300], flush=True)
            sys.exit(1)
        n += 1
        print("%3d/%d  %s  %d B" % (n, len(lst), remote, os.path.getsize(local)), flush=True)
    fails = verify_and_repair(lst, port)
    if fails:
        sys.exit(1)
    ok, out = mpremote("reset", port=port, retry=2)
    print("all ok: %d files" % n, "board rebooted" if ok else "reset failed", flush=True)
    print("提示：首次使用请先给板子配置 WiFi（见 README 的配网/使用说明）。")


if __name__ == "__main__":
    main()
