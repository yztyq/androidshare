#!/usr/bin/env python3
"""断网恢复验收：测「链路静默 → 检测 → 退避 → 重连成功」的真实耗时。

    python chaos.py                 # 3 轮，每轮静默一次
    python chaos.py --rounds 5

为什么要一个代理而不直接关连接：关连接会发 FIN，两端立刻知道断了，测出来
的是「TCP 感知」而不是「心跳判死」。真实 Wi-Fi 掉线时不会有任何 FIN，两端
socket 都安安静静地阻塞着——只有心跳能发现。所以这里用一个**可以黑洞的
TCP 代理**：静默期把数据收下但不转发，模拟链路中途断掉。

判据来自 docs/04-roadmap.md P0：断网重连 5 s 内恢复。
"""

from __future__ import annotations

import argparse
import socket
import sys
import threading
import time

import daemon
from cshr import frame, link, reconnect
from daemon import connect_once, serve_once

daemon.QUIET = True
PIN = "246810"


class Tunnel:
    """代理里的一条连接：两个方向各一个转发线程，可单独打上丢弃标记。"""

    def __init__(self, client_sock: socket.socket, upstream_sock: socket.socket):
        self.client = client_sock
        self.upstream = upstream_sock
        self.drop = False          # True = 收下但不转发，模拟中间链路断
        self._alive = True
        for a, b in ((client_sock, upstream_sock), (upstream_sock, client_sock)):
            threading.Thread(target=self._pump, args=(a, b), daemon=True).start()

    def _pump(self, src: socket.socket, dst: socket.socket) -> None:
        try:
            while self._alive:
                data = src.recv(65536)
                if not data:
                    break
                if self.drop:
                    continue        # 黑洞：丢弃，且不关闭，两端都察觉不到
                dst.sendall(data)
        except OSError:
            pass
        finally:
            self.close()

    def close(self) -> None:
        if not self._alive:
            return
        self._alive = False
        for s in (self.client, self.upstream):
            try:
                s.close()
            except OSError:
                pass


class ChaosProxy:
    """监听并转发到上游；随时可以把「当前这批连接」变成黑洞。"""

    def __init__(self, upstream_host: str, upstream_port: int):
        self.upstream = (upstream_host, upstream_port)
        self.tunnels: list[Tunnel] = []
        self._srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._srv.bind(("127.0.0.1", 0))
        self._srv.listen(8)
        self._srv.settimeout(0.5)
        self._alive = True
        self._lock = threading.Lock()
        threading.Thread(target=self._accept_loop, daemon=True).start()

    @property
    def port(self) -> int:
        return self._srv.getsockname()[1]

    def _accept_loop(self) -> None:
        while self._alive:
            try:
                c, _ = self._srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                up = socket.create_connection(self.upstream, timeout=5)
            except OSError:
                c.close()
                continue
            up.settimeout(None)
            c.settimeout(None)
            with self._lock:
                self.tunnels.append(Tunnel(c, up))

    def blackhole(self) -> int:
        """把当前所有连接变黑洞，返回受影响的条数。之后的**新**连接正常。"""
        with self._lock:
            n = 0
            for t in self.tunnels:
                if not t.drop:
                    t.drop = True
                    n += 1
            return n

    def stop(self) -> None:
        self._alive = False
        try:
            self._srv.close()
        except OSError:
            pass
        with self._lock:
            for t in self.tunnels:
                t.close()


def run_round(rnd: int, proxy: ChaosProxy, runner: reconnect.ClientRunner,
              timeout: float = 20.0) -> float:
    # 等这一轮开始前是连着且健康的
    if not runner.wait_connected(timeout=10.0):
        raise RuntimeError(f"第 {rnd} 轮：开始前就没连上")
    time.sleep(0.5)

    before = runner.reconnects
    t0 = time.monotonic()
    hit = proxy.blackhole()
    print(f"  第 {rnd} 轮：已把 {hit} 条连接置为黑洞")

    deadline = t0 + timeout
    while time.monotonic() < deadline:
        if runner.reconnects > before and runner.link is not None and runner.link.alive:
            break
        time.sleep(0.01)
    else:
        raise RuntimeError(f"第 {rnd} 轮：{timeout}s 内没恢复")

    return time.monotonic() - t0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rounds", type=int, default=3)
    ap.add_argument("--size", type=int, default=256)
    ap.add_argument("--encrypt", action="store_true", help="走配对+加密")
    a = ap.parse_args()

    plain = not a.encrypt
    pin = None if plain else PIN

    # 上游：服务端
    server = reconnect.ServerRunner(
        "127.0.0.1", 0,
        serve=lambda s: serve_once(s, pin, plain),
        on_event=lambda m: None,
    ).start()
    proxy = ChaosProxy("127.0.0.1", server.port_actual())

    # 客户端：连代理
    got = {"n": 0}
    runner = reconnect.ClientRunner(
        "127.0.0.1", proxy.port,
        dial=lambda s: connect_once(
            s, pin, plain,
            on_message=lambda t, p: got.__setitem__("n", got["n"] + 1)),
        on_event=lambda m: None,
    ).start()

    if not runner.wait_connected(10.0):
        print("首次连接失败", file=sys.stderr)
        return 1
    print(f"首连成功，代理端口 {proxy.port} → 服务端 {server.port_actual()}")

    times = []
    try:
        for i in range(1, a.rounds + 1):
            try:
                dt = run_round(i, proxy, runner)
            except RuntimeError as e:
                print(f"  ✗ {e}")
                return 1
            times.append(dt)
            print(f"       恢复耗时 {dt:.2f}s")
            time.sleep(1.0)
    finally:
        runner.stop()
        proxy.stop()
        server.stop()

    worst = max(times)
    avg = sum(times) / len(times)
    print(f"\n  轮数 {len(times)}  平均 {avg:.2f}s  最差 {worst:.2f}s")
    ok = worst < 5.0
    print(f"  P0 判据：断网 5s 内恢复 {'✓' if ok else '✗'}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
