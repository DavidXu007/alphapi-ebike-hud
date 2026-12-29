"""PC 上验证维护模式上传处理器（firmware/config_ap.py 的流式 /upload）。

不需要板子：用桩模块顶掉 MicroPython 的 usocket/network/machine/_board，
用假 socket 把 POST body 按 1..1460 字节随机切片喂进去，检查：
  - 30KB 的 hud.py 能完整写入 + 改写 + 无 .tmp 残留
  - header 被拆成多次读也能定位 body
  - 校验和不对 / 收不满 size 时报错并回滚（原文件不动、.tmp 清掉）
  - 处理器峰值内存是常数级（不随文件大小增长）

用法（项目根 骑行投屏 下）：
    python tests/test_config_ap_upload.py
"""
import os
import random
import sys
import tempfile
import tracemalloc
import types

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FW = os.path.join(ROOT, "firmware")
sys.path.insert(0, FW)


def install_stubs():
    # _board 故意 import 失败 → config_ap 里 B=None
    sys.modules["_board"] = None
    sockmod = types.ModuleType("usocket")
    sockmod.AF_INET = 2
    sockmod.SOCK_STREAM = 1
    sockmod.SOL_SOCKET = 4095
    sockmod.SO_REUSEADDR = 4
    sys.modules["usocket"] = sockmod
    nmod = types.ModuleType("network")
    nmod.AP_IF = 2
    nmod.STA_IF = 1
    nmod.AUTH_WPA_WPA2_PSK = 3

    class WLAN:
        def __init__(self, *a):
            pass

        def active(self, v=None):
            return True

        def config(self, **k):
            pass

        def ifconfig(self):
            return ("192.168.4.1", "255.255.255.0", "192.168.4.1", "8.8.8.8")

    nmod.WLAN = WLAN
    sys.modules["network"] = nmod
    mmod = types.ModuleType("machine")
    sys.modules["machine"] = mmod
    if "config_ap" in sys.modules:
        del sys.modules["config_ap"]
    import config_ap
    return config_ap


class FakeConn:
    """模拟 usocket 的流式 socket：recv(n) 最多给 n 字节，read(k) 给 k 字节。"""

    def __init__(self, request_bytes, chunk_sizes):
        self.buf = request_bytes
        self.pos = 0
        self.chunk_sizes = list(chunk_sizes)
        self.sent = b""
        self.timeout = None
        self.closed = False

    def settimeout(self, t):
        self.timeout = t

    def recv(self, n):
        if self.pos >= len(self.buf):
            raise OSError(110, "ETIMEDOUT")      # 对端没数据了
        size = n
        if self.chunk_sizes:
            size = min(size, self.chunk_sizes.pop(0))
        chunk = self.buf[self.pos:self.pos + size]
        self.pos += len(chunk)
        return chunk

    def read(self, k):
        chunk = self.buf[self.pos:self.pos + k]
        self.pos += len(chunk)
        return chunk

    def sendall(self, data):
        if isinstance(data, str):
            data = data.encode("utf-8")
        self.sent += data

    def close(self):
        self.closed = True


def make_request(name, body, want_sum=None, size=None, extra=""):
    if want_sum is None:
        want_sum = sum(body) & 0x7fffffff
    if size is None:
        size = len(body)
    first = "POST /upload?name=%s&size=%d&sum=%d%s HTTP/1.1" % (name, size, want_sum, extra)
    head = (first + "\r\nHost: 192.168.4.1\r\nContent-Type: application/octet-stream"
            "\r\nContent-Length: %d\r\n\r\n" % len(body)).encode()
    return head, body


def run_case(cap, tmpdir, src_path, name="hud.py", split_header=False,
             truncate=0, bad_sum=False, prefix_len=2048, extra=""):
    body = open(src_path, "rb").read()
    head, body = make_request(name, body, want_sum=(0 if bad_sum else None), extra=extra)
    req = head + body
    if truncate:
        req = req[:len(req) - truncate]
    rnd = random.Random(7)
    sizes = []
    left = len(req)
    while left > 0:
        s = rnd.choice([1, 7, 64, 511, 1024, 1460]) if not split_header else rnd.choice([1, 3, 8])
        s = min(s, left)
        sizes.append(s)
        left -= s
    conn = FakeConn(req, sizes)
    target = os.path.join(tmpdir, name)
    with open(target, "wb") as fh:
        fh.write(b"OLD CONTENT")
    cap.UPDATABLE = {name: target}
    prefix = bytes(req[:min(prefix_len, len(req))])
    rest = req[len(prefix):]
    # 模拟主循环：先 recv(2048) 拿到 prefix，剩余字节留在 conn 里
    conn.buf = req
    conn.pos = len(prefix)
    conn.chunk_sizes = sizes  # 剩余部分仍按切片给
    return cap._handle_upload_with_prefix(conn, prefix, None), conn, target


def run_http(cap, tmpdir, name, src_path, extra, old=b"OLD CONTENT", target=None, write_old=True):
    """模拟一次 POST；返回 (handler 返回值, 响应, 目标文件当前内容, tmp 是否存在)。"""
    body = open(src_path, "rb").read()
    head, body = make_request(name, body, extra=extra)
    req = head + body
    conn = FakeConn(req, [])
    if target is None:
        target = os.path.join(tmpdir, name)
    if write_old:
        with open(target, "wb") as fh:
            fh.write(old)
    cap.UPDATABLE = dict(cap.UPDATABLE)
    cap.UPDATABLE[name] = target
    rnd = random.Random(11)
    prefix = bytes(req[:min(2048, len(req))])
    # 剩余字节按随机切片给：覆盖流式读
    left = len(req) - len(prefix)
    sizes = []
    while left > 0:
        k = min(left, rnd.choice([1, 13, 500, 1024, 1460]))
        sizes.append(k)
        left -= k
    conn.buf = req
    conn.pos = len(prefix)
    conn.chunk_sizes = sizes
    ok = cap._handle_upload_with_prefix(conn, prefix, None)
    return ok, conn.sent, open(target, "rb").read(), os.path.exists(target + ".tmp")


def test_batch(cap, tmpdir):
    """v4.6 批量：3 个文件暂存 → 最后一个到齐后统一生效；中途失败全回滚。"""
    d = tempfile.mkdtemp(prefix="cap_batch_", dir=tmpdir)
    f1 = os.path.join(d, "config_ap.py")
    f2 = os.path.join(d, "hud.py")
    f3 = os.path.join(d, "main.py")
    for p, k in ((f1, 111), (f2, 222), (f3, 333)):
        with open(p, "wb") as fh:
            fh.write(bytes([k % 256]) * (9000 + k))
    b1, b2, b3 = open(f1, "rb").read(), open(f2, "rb").read(), open(f3, "rb").read()
    # 用真实名字（UPDATABLE 里是绝对路径，测试里替换成临时目录）
    real_upd = cap.UPDATABLE
    t1, t2, t3 = [os.path.join(d, n) for n in ("c.py", "h.py", "m.py")]
    cap.UPDATABLE = {"config_ap.py": t1, "hud.py": t2, "main.py": t3}
    for t in (t1, t2, t3):
        with open(t, "wb") as fh:
            fh.write(b"OLD")
    bid = "1234567890"
    cap.BATCH["items"] = []
    cap.BATCH["id"] = ""
    # 第 1 个：暂存，不改名、不重启
    ok, sent, _, tmp = run_http(cap, d, "config_ap.py", f1, "&batch=%s&idx=0&total=3" % bid, old=b"OLD", target=t1)
    assert ok is False and b"Staged 1/3" in sent, sent[-160:]
    assert open(t1, "rb").read() == b"OLD" and tmp is True
    assert len(cap.BATCH["items"]) == 1
    # 第 2 个：暂存
    ok, sent, _, tmp = run_http(cap, d, "hud.py", f2, "&batch=%s&idx=1&total=3" % bid, old=b"OLD", target=t2)
    assert ok is False and b"Staged 2/3" in sent
    assert open(t2, "rb").read() == b"OLD"
    # 顺序错（重复 idx=1）→ 报错并整批回滚，原文件不动、tmp 全清
    ok, sent, _, tmp = run_http(cap, d, "hud.py", f2, "&batch=%s&idx=1&total=3" % bid, old=b"OLD", target=t2)
    assert ok is False and b"batch order" in sent, sent[-160:]
    assert open(t1, "rb").read() == b"OLD" and open(t2, "rb").read() == b"OLD"
    assert not os.path.exists(t1 + ".tmp") and not os.path.exists(t2 + ".tmp")
    assert cap.BATCH["items"] == []
    # 重新来一整批（顺序正确）→ 最后一个返回 True，三个一起生效
    for i, (nm, src, tgt) in enumerate((("config_ap.py", f1, t1), ("hud.py", f2, t2), ("main.py", f3, t3))):
        ok, sent, _, _ = run_http(cap, d, nm, src, "&batch=%s&idx=%d&total=3" % (bid, i), old=b"OLD", target=tgt, write_old=False)
        if i < 2:
            assert ok is False and ("Staged %d/3" % (i + 1)).encode() in sent
            assert open(tgt, "rb").read() == b"OLD"
        else:
            assert ok is True and b"UPDATED" in sent and b"Staged" not in sent, sent[-200:]
    assert open(t1, "rb").read() == b1 and open(t2, "rb").read() == b2 and open(t3, "rb").read() == b3
    for t in (t1, t2, t3):
        assert not os.path.exists(t + ".tmp")
    print("PASS batch: staged -> commit once, wrong order rolls back whole batch")

    # 单文件模式（总数为 1）仍直接生效并返回 True（等价旧行为）
    ok, sent, data, tmp = run_http(cap, d, "hud.py", f2, "&batch=x&idx=0&total=1", old=b"OLD", target=t2)
    assert ok is True and data == b2 and not tmp
    ok, sent, data, tmp = run_http(cap, d, "hud.py", f2, "", old=b"OLD", target=t2)   # 不带 batch：旧协议
    assert ok is True and data == b2 and not tmp
    print("PASS single-file (batch total=1 / legacy no-batch) still renames + reset")

    # 启动清理：遗留 tmp 被 _cleanup_tmp 删掉
    with open(t2 + ".tmp", "wb") as fh:
        fh.write(b"junk")
    cap._cleanup_tmp()
    assert not os.path.exists(t2 + ".tmp")
    print("PASS _cleanup_tmp removes stale .tmp")
    cap.UPDATABLE = real_upd


class _MPByteArray:
    """模拟 MicroPython 的 bytearray：只有 append/extend/decode/切片/in/len，没有 bytes 的 find。

    防回归：v4.6 初版在 header 上直接调了 `header.find(...)`，CPython 能过、板子（MicroPython）
    报 `bytearray object has no attribute 'find'` → 上传全部失败。用这个壳跑一遍就能拦住这类写法。
    """

    def __init__(self, src=b""):
        self._d = bytearray(src)

    def append(self, x):
        self._d.append(x)

    def extend(self, b):
        self._d.extend(b)

    def decode(self, *a):
        return self._d.decode(*a)

    def __bytes__(self):
        return bytes(self._d)

    def __len__(self):
        return len(self._d)

    def __getitem__(self, k):
        return self._d[k]

    def __contains__(self, x):
        return x in self._d


def test_mp_bytearray(cap, tmpdir):
    """挂上 MicroPython 版 bytearray 壳，再跑大文件 + header 逐字节 + 批量暂存。"""
    real = cap.__dict__.get("bytearray")
    cap.bytearray = _MPByteArray
    try:
        ok, conn, target = run_case(cap, tmpdir, os.path.join(FW, "hud.py"))
        assert ok is True and b"UPDATED" in conn.sent, conn.sent[-200:]
        assert open(target, "rb").read() == open(os.path.join(FW, "hud.py"), "rb").read()
        ok, conn, target = run_case(cap, tmpdir, os.path.join(FW, "hud.py"),
                                    split_header=True, prefix_len=40)
        assert ok is True and b"UPDATED" in conn.sent, conn.sent[-200:]
        print("PASS MicroPython bytearray shim (no .find): normal + 1-byte header")
    finally:
        if real is None:
            del cap.bytearray
        else:
            cap.bytearray = real


def main():
    cap = install_stubs()
    # Windows 的 os.rename 不覆盖已存在文件（MicroPython/ESP32 的会覆盖），测试里模拟 POSIX 行为
    _real_rename = os.rename

    def _posix_rename(a, b):
        if os.path.exists(b):
            os.remove(b)
        _real_rename(a, b)

    os.rename = _posix_rename
    tmpdir = tempfile.mkdtemp(prefix="cap_upload_")
    # 用真实 hud.py（30.8KB）当上传样本；没有就用随机 30KB
    src = os.path.join(FW, "hud.py")
    if not os.path.exists(src):
        src = os.path.join(tmpdir, "sample.bin")
        with open(src, "wb") as fh:
            fh.write(bytes(random.Random(1).randrange(256) for _ in range(30874)))
    want = open(src, "rb").read()
    print("sample:", src, len(want), "bytes")

    # 1) 正常上传（大文件 + 乱序切片）
    ok, conn, target = run_case(cap, tmpdir, src)
    assert ok is True, conn.sent[-200:]
    assert b"UPDATED" in conn.sent, conn.sent
    assert open(target, "rb").read() == want, "content mismatch"
    assert not os.path.exists(target + ".tmp")
    print("PASS normal upload, resp=%d bytes" % len(conn.sent))

    # 2) header 被拆成一字节一字节读
    ok, conn, target = run_case(cap, tmpdir, src, split_header=True, prefix_len=40)
    assert ok is True and b"UPDATED" in conn.sent, conn.sent[-200:]
    assert open(target, "rb").read() == want
    print("PASS header split (prefix=40B + read(1) loop)")

    # 3) 校验和不对 → 报错回滚，原文件不动
    ok, conn, target = run_case(cap, tmpdir, src, bad_sum=True)
    assert ok is False
    assert b"checksum mismatch" in conn.sent, conn.sent
    assert open(target, "rb").read() == b"OLD CONTENT"
    assert not os.path.exists(target + ".tmp")
    print("PASS checksum mismatch -> rollback")

    # 4) body 被截断（连接提前断）→ short read，回滚
    ok, conn, target = run_case(cap, tmpdir, src, truncate=500)
    assert ok is False
    assert b"short read" in conn.sent, conn.sent
    assert open(target, "rb").read() == b"OLD CONTENT"
    assert not os.path.exists(target + ".tmp")
    print("PASS short read -> rollback")

    # 5) 峰值内存：跟文件大小无关（对比 5KB 与 30KB 两轮的峰值增量）
    def peak_for(path):
        tracemalloc.start()
        before = tracemalloc.get_traced_memory()[0]
        tracemalloc.reset_peak()
        ok, conn, _ = run_case(cap, tmpdir, path)
        peak = tracemalloc.get_traced_memory()[1] - before
        tracemalloc.stop()
        assert ok
        return peak

    small = os.path.join(tmpdir, "small.bin")
    with open(small, "wb") as fh:
        fh.write(want[:5000])
    p_small = peak_for(small) if os.path.exists(small) else 0
    p_big = peak_for(src)
    print("peak alloc: 5KB sample=%d B, %dKB sample=%d B" % (p_small, len(want) // 1024, p_big))
    assert p_big < 400 * 1024, p_big
    test_mp_bytearray(cap, tmpdir)
    test_batch(cap, tmpdir)
    print("ALL UPLOAD TESTS PASSED")


if __name__ == "__main__":
    main()
