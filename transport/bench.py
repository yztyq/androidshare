#!/usr/bin/env python3
"""P0 验收：1000 包零丢失、往返延迟。

判据来自 docs/04-roadmap.md 的 P0 阶段：「1000 包零丢失，延迟 <30ms」。

    python bench.py                 # 明文 / 加密 各跑一轮
    python bench.py --n 5000
    python bench.py --size 1436     # 接近真实 MTU

跑法是回环：客户端发 DATA，服务端原样回发，客户端按携带的时间戳算 RTT。
两端在同一台机器上，走的是 loopback——**这里量的是协议与实现的自身开销，
不代表真实 Wi-Fi 的端到端延迟**。真实链路要两端真机对接才能测。
"""

from __future__ import annotations

import argparse
import socket
import statistics
import struct
import sys
import threading
import time

from cshr import frame, link
import daemon
from daemon import connect_once, serve_once

daemon.QUIET = True             # 握手日志不要混进基准输出

ECHO = struct.Struct("<IQ")     # seq, 发出时刻 ns
PIN = "246810"


def _pct(vals, p):
    if not vals:
        return 0.0
    s = sorted(vals)
    i = min(len(s) - 1, int(round(p / 100.0 * (len(s) - 1))))
    return s[i]


def bench(n: int, size: int, encrypt: bool, pipeline: bool, window: int = 32,
          timeout: float = 30.0) -> dict:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    port = srv.getsockname()[1]

    rtts: list[float] = []
    box: dict = {}
    ready = threading.Event()
    srv_link: dict = {}

    def on_server(t: int, p: bytes) -> None:
        if t != frame.DATA:
            return
        ready.wait(2.0)
        lk = srv_link.get("lk")
        if lk:
            lk.send(frame.DATA, p)

    def server_thread() -> None:
        conn, _ = srv.accept()
        lk = serve_once(conn, PIN if encrypt else None, not encrypt, on_message=on_server)
        srv_link["lk"] = lk
        ready.set()

    th = threading.Thread(target=server_thread, daemon=True)
    th.start()

    conn = socket.create_connection(("127.0.0.1", port), timeout=10)
    conn.settimeout(None)

    def on_client(t: int, p: bytes) -> None:
        if t != frame.DATA:
            return
        _, ts = ECHO.unpack_from(p, 0)
        rtts.append((time.perf_counter_ns() - ts) / 1e6)

    cli = connect_once(conn, PIN if encrypt else None, not encrypt, on_message=on_client)

    pad = b"\xAB" * max(0, size - ECHO.size)

    t0 = time.perf_counter()
    sent = 0
    if pipeline:
        for i in range(n):
            cli.send(frame.DATA, ECHO.pack(i, time.perf_counter_ns()) + pad)
        sent = n
    else:
        # 窗口限流：同时在途不超过 window 个。
        # 不这么做的话，1000 个包一次全塞进队列，测出来的是排队时间而不是往返延迟。
        while sent < n:
            if sent - len(rtts) >= window:
                time.sleep(0.0002)
                continue
            if cli.send(frame.DATA, ECHO.pack(sent, time.perf_counter_ns()) + pad):
                sent += 1
            else:
                time.sleep(0.001)

    deadline = time.monotonic() + timeout
    while len(rtts) < n and time.monotonic() < deadline:
        time.sleep(0.002)
    elapsed = time.perf_counter() - t0

    lost = n - len(rtts)
    result = dict(
        n=n, size=size, encrypt=encrypt, pipeline=pipeline, window=window,
        got=len(rtts), lost=lost, elapsed=elapsed,
        throughput_mib=(n * size) / elapsed / (1 << 20) if elapsed > 0 else 0,
        rtt_min=min(rtts) if rtts else 0,
        rtt_p50=statistics.median(rtts) if rtts else 0,
        rtt_p95=_pct(rtts, 95),
        rtt_max=max(rtts) if rtts else 0,
        client=cli.stats.snapshot(), server=srv_link["lk"].stats.snapshot(),
    )

    cli.close("bench 结束")
    srv_link["lk"].close("bench 结束")
    srv.close()
    th.join(2.0)
    return result


def report(r: dict) -> bool:
    tag = "加密" if r["encrypt"] else "明文"
    mode = "全量流水（测吞吐）" if r["pipeline"] else f"窗口 {r['window']}（测往返延迟）"
    print(f"\n=== {tag} · {mode} ===")
    print(f"  发送 {r['n']} 包 × {r['size']}B，收到 {r['got']}，丢失 {r['lost']}")
    print(f"  RTT  min {r['rtt_min']:.3f}ms  p50 {r['rtt_p50']:.3f}ms  "
          f"p95 {r['rtt_p95']:.3f}ms  max {r['rtt_max']:.3f}ms")
    print(f"  吞吐 {r['throughput_mib']:.2f} MiB/s（耗时 {r['elapsed']*1000:.1f}ms）")
    print(f"  计数 本端发 {r['client']['sent']} 收 {r['client']['recv']} "
          f"重放 {r['client']['replayed']} 解密失败 {r['client']['decrypt_fail']}")

    ok_loss = r["lost"] == 0
    ok_lat = r["rtt_p95"] < 30.0
    print(f"  P0 判据：零丢失 {'✓' if ok_loss else '✗'}   "
          f"p95 < 30ms {'✓' if ok_lat else '✗'}")
    return ok_loss and ok_lat


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--n", type=int, default=1000)
    ap.add_argument("--size", type=int, default=1024,
                    help="单包载荷字节数，1436 接近 MTU 1400 加头")
    ap.add_argument("--plain-only", action="store_true")
    ap.add_argument("--encrypt-only", action="store_true")
    ap.add_argument("--window", type=int, default=32,
                    help="在途包上限，越小越接近单包往返延迟")
    ap.add_argument("--pipeline", action="store_true",
                    help="一次全发，只看吞吐，延迟数字含排队时间")
    a = ap.parse_args()

    ok = True
    if not a.encrypt_only:
        ok &= report(bench(a.n, a.size, encrypt=False, pipeline=a.pipeline, window=a.window))
    if not a.plain_only:
        ok &= report(bench(a.n, a.size, encrypt=True, pipeline=a.pipeline, window=a.window))

    print("\n结论：" + ("两项均达到 P0 判据" if ok else "存在未达标项，见上面 ✗"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
