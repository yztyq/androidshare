"""断线重连：退避策略 + 持续拨号 + 持续受理。

协议 §7 的退避序列 1/2/4/8/16/30（封顶 30s），带 ±25% 抖动避免多台设备
同时重连打成尖峰。

设计上把「建连 + 握手」当成一个可重试的整体（`dial` / `serve` 回调），
这样上层不必区分「TCP 没连上」和「连上了但握手失败」——两种都走同一套退避。
"""

from __future__ import annotations

import random
import socket
import threading
import time
from typing import Callable, Optional

from . import link as link_mod


class Backoff:
    """指数退避。首次 1s，之后翻倍，封顶 30s，带抖动。"""

    def __init__(self, base: float = 1.0, cap: float = 30.0,
                 factor: float = 2.0, jitter: float = 0.25):
        self.base = base
        self.cap = cap
        self.factor = factor
        self.jitter = jitter
        self._n = 0

    def next(self) -> float:
        raw = min(self.cap, self.base * (self.factor ** self._n))
        self._n += 1
        d = raw * (1.0 + random.uniform(-self.jitter, self.jitter))
        return max(0.05, min(self.cap, d))

    def peek(self) -> float:
        """不推进次数，用来看下一档是多少（日志/测试用）。"""
        return min(self.cap, self.base * (self.factor ** self._n))

    def reset(self) -> None:
        self._n = 0

    @property
    def attempts(self) -> int:
        return self._n


class ClientRunner:
    """持续拨号：连上 → 交给上层 → Link 死了就退避重连。

    `dial(sock)` 负责建链并返回一个已 start 的 Link，失败就抛异常。
    """

    def __init__(
        self,
        host: str,
        port: int,
        dial: Callable[[socket.socket], link_mod.Link],
        on_link: Optional[Callable[[link_mod.Link], None]] = None,
        on_event: Optional[Callable[[str], None]] = None,
        backoff: Optional[Backoff] = None,
        connect_timeout: float = 5.0,
    ):
        self.host = host
        self.port = port
        self.dial = dial
        self.on_link = on_link
        self.on_event = on_event or (lambda m: None)
        self.backoff = backoff or Backoff()
        self.connect_timeout = connect_timeout

        self._alive = False
        self._thread: Optional[threading.Thread] = None
        self._current: Optional[link_mod.Link] = None
        self._lock = threading.Lock()

        # 观测用：最近一次断开的时刻与恢复的时刻
        self.last_drop: Optional[float] = None
        self.last_recover: Optional[float] = None
        self.reconnects = 0

    @property
    def link(self) -> Optional[link_mod.Link]:
        with self._lock:
            return self._current

    @property
    def alive(self) -> bool:
        return self._alive

    def start(self) -> "ClientRunner":
        self._alive = True
        self._thread = threading.Thread(target=self._loop, name="cshr-dialer", daemon=True)
        self._thread.start()
        return self

    def stop(self) -> None:
        self._alive = False
        with self._lock:
            lk = self._current
        if lk:
            lk.close("主动停止")
        if self._thread:
            self._thread.join(3.0)

    def wait_connected(self, timeout: float = 10.0) -> bool:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if self.link is not None and self.link.alive:
                return True
            time.sleep(0.01)
        return False

    # ------------------------------------------------------------------ 内部

    def _loop(self) -> None:
        while self._alive:
            lk = None
            try:
                sock = socket.create_connection((self.host, self.port),
                                                timeout=self.connect_timeout)
                sock.settimeout(None)
                lk = self.dial(sock)
            except (OSError, Exception) as e:
                self.on_event(f"建连失败：{e}")
                lk = None

            if lk is not None:
                self.backoff.reset()
                with self._lock:
                    self._current = lk
                if self.last_drop is not None and self.last_recover is None:
                    self.last_recover = time.monotonic()
                    self.reconnects += 1
                self.on_event("已连接")
                if self.on_link:
                    try:
                        self.on_link(lk)
                    except Exception as e:
                        self.on_event(f"on_link 异常：{e}")

                while self._alive and lk.alive:
                    time.sleep(0.05)

                self.last_drop = time.monotonic()
                self.last_recover = None
                self.on_event(f"断开：{lk.close_reason or '未知'}")
                with self._lock:
                    self._current = None
                lk.close("重连前清理")

            if not self._alive:
                break
            delay = self.backoff.next()
            self.on_event(f"{delay:.2f}s 后重连（第 {self.backoff.attempts} 次）")
            slept = 0.0
            while slept < delay and self._alive:
                time.sleep(min(0.05, delay - slept))
                slept += 0.05


class ServerRunner:
    """持续受理：一个时段只服务一个客户端，断了就回去 accept。"""

    def __init__(
        self,
        host: str,
        port: int,
        serve: Callable[[socket.socket], link_mod.Link],
        on_link: Optional[Callable[[link_mod.Link], None]] = None,
        on_event: Optional[Callable[[str], None]] = None,
        backlog: int = 4,
    ):
        self.host = host
        self.port = port
        self.serve = serve
        self.on_link = on_link
        self.on_event = on_event or (lambda m: None)
        self.backlog = backlog

        self._alive = False
        self._thread: Optional[threading.Thread] = None
        self._srv: Optional[socket.socket] = None
        self._current: Optional[link_mod.Link] = None
        self._lock = threading.Lock()
        self.accepts = 0

    @property
    def link(self) -> Optional[link_mod.Link]:
        with self._lock:
            return self._current

    @property
    def alive(self) -> bool:
        return self._alive

    def start(self) -> "ServerRunner":
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.host, self.port))
        srv.listen(self.backlog)
        srv.settimeout(0.5)
        self._srv = srv
        self._alive = True
        self._thread = threading.Thread(target=self._loop, name="cshr-acceptor", daemon=True)
        self._thread.start()
        return self

    def port_actual(self) -> int:
        return self._srv.getsockname()[1] if self._srv else self.port

    def stop(self) -> None:
        self._alive = False
        with self._lock:
            lk = self._current
        if lk:
            lk.close("主动停止")
        if self._srv:
            try:
                self._srv.close()
            except OSError:
                pass
        if self._thread:
            self._thread.join(3.0)

    def _loop(self) -> None:
        while self._alive:
            try:
                conn, addr = self._srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break

            conn.settimeout(None)
            lk = None
            try:
                lk = self.serve(conn)
            except Exception as e:
                self.on_event(f"握手失败：{e}")
                try:
                    conn.close()
                except OSError:
                    pass

            if lk is None:
                continue

            self.accepts += 1
            with self._lock:
                self._current = lk
            self.on_event(f"接入 {addr}")
            if self.on_link:
                try:
                    self.on_link(lk)
                except Exception as e:
                    self.on_event(f"on_link 异常：{e}")

            while self._alive and lk.alive:
                time.sleep(0.05)

            with self._lock:
                self._current = None
            lk.close("客户端断开")
            self.on_event("客户端已断开，等待重连")
