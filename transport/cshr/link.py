"""一条 CSHR TCP 链路：发送队列、接收循环、心跳、统计。

不负责重连与握手——那是 daemon 的事。这里只管「一条已经建立的连接」，
这样上层重连逻辑可以干净地丢掉整个 Link 重建。

线程模型固定为三条：
    tx  从队列取帧写 socket（保证帧顺序、避免多线程写交错）
    rx  阻塞读帧、校验、解密、分发
    hb  心跳与判死
"""

from __future__ import annotations

import queue
import socket
import threading
import time
from dataclasses import dataclass, field

from . import crypto, frame

DEFAULT_HEARTBEAT = 1.5       # §7 心跳间隔：1.5s 而非 5s，为了满足「断网 5s 内恢复」
DEFAULT_MISS = 2              # 2 次未应答 = 3s 判死，加首档退避 1s 约 4s 恢复


@dataclass
class Stats:
    sent: int = 0
    recv: int = 0
    bytes_tx: int = 0
    bytes_rx: int = 0
    replayed: int = 0
    dropped: int = 0
    decrypt_fail: int = 0
    heartbeats: int = 0
    last_rx_age: float = 0.0
    rtt_ms: list = field(default_factory=list)

    def snapshot(self) -> dict:
        return dict(
            sent=self.sent, recv=self.recv,
            bytes_tx=self.bytes_tx, bytes_rx=self.bytes_rx,
            replayed=self.replayed, dropped=self.dropped,
            decrypt_fail=self.decrypt_fail, heartbeats=self.heartbeats,
        )


class Link:
    def __init__(
        self,
        sock: socket.socket,
        on_message=None,
        session: crypto.Session | None = None,
        on_close=None,
        heartbeat_interval: float = DEFAULT_HEARTBEAT,
        heartbeat_miss: int = DEFAULT_MISS,
        name: str = "",
    ):
        self.sock = sock
        self.on_message = on_message
        self.on_close = on_close
        self.session = session
        self.name = name

        self.stats = Stats()
        self._q: queue.Queue = queue.Queue(maxsize=2048)
        self._alive = True
        self._seq = 0
        self._last_rx_seq = -1
        self._last_ack = time.monotonic()
        self._hb_interval = heartbeat_interval
        self._hb_miss = heartbeat_miss
        self._close_reason: str | None = None

        self._threads = [
            threading.Thread(target=self._tx_loop, name=f"cshr-{name}-tx", daemon=True),
            threading.Thread(target=self._rx_loop, name=f"cshr-{name}-rx", daemon=True),
            threading.Thread(target=self._hb_loop, name=f"cshr-{name}-hb", daemon=True),
        ]

    # ------------------------------------------------------------ 生命周期

    def start(self) -> "Link":
        for t in self._threads:
            t.start()
        return self

    @property
    def alive(self) -> bool:
        return self._alive

    @property
    def close_reason(self) -> str | None:
        return self._close_reason

    def close(self, reason: str = "正常关闭") -> None:
        if not self._alive:
            return
        self._alive = False
        self._close_reason = reason
        try:
            self._q.put_nowait(None)
        except queue.Full:
            pass
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass
        if self.on_close:
            try:
                self.on_close(reason)
            except Exception:
                pass

    def join(self, timeout: float = 3.0) -> None:
        for t in self._threads:
            t.join(timeout)

    # ---------------------------------------------------------------- 发送

    def send(self, typ: int, payload: bytes = b"", timeout: float = 2.0) -> bool:
        """入队发送。队列满说明对端消费跟不上，直接返回 False 让上层决定丢还是等。"""
        if not self._alive:
            return False
        try:
            self._q.put((typ, payload), timeout=timeout)
            return True
        except queue.Full:
            self.stats.dropped += 1
            return False

    def _tx_loop(self) -> None:
        while self._alive:
            item = self._q.get()
            if item is None:
                break
            typ, payload = item
            self._seq += 1
            seq = self._seq
            try:
                if self.session:
                    aad = crypto.Session.frame_aad(seq, typ)
                    body = self.session.tx.seal(payload, aad)
                else:
                    body = payload
                raw = frame.encode(typ, seq, body)
                self.sock.sendall(raw)
                self.stats.sent += 1
                self.stats.bytes_tx += len(raw)
            except (OSError, ValueError) as e:
                self.close(f"发送失败：{e}")
                break

    # ---------------------------------------------------------------- 接收

    def _rx_loop(self) -> None:
        while self._alive:
            try:
                f = frame.read_frame(self.sock)
            except ConnectionError:
                self.close("对端关闭")
                break
            except (OSError, frame.ProtocolError) as e:
                self.close(f"接收失败：{e}")
                break

            self.stats.recv += 1
            self.stats.bytes_rx += frame.HEADER_SIZE + len(f.payload)

            if f.seq <= self._last_rx_seq:
                # 序号不递增：重放或乱序。TCP 下只可能是重放
                self.stats.replayed += 1
                continue
            self._last_rx_seq = f.seq
            self._last_ack = time.monotonic()

            if f.type == frame.HEARTBEAT:
                self.send(frame.HEARTBEAT_ACK)
                continue
            if f.type == frame.HEARTBEAT_ACK:
                self.stats.heartbeats += 1
                continue

            payload = f.payload
            if self.session and f.type not in (frame.HELLO, frame.HELLO_ACK,
                                               frame.PAIR_REQ, frame.PAIR_RESP):
                try:
                    aad = crypto.Session.frame_aad(f.seq, f.type)
                    payload = self.session.rx.open(f.payload, aad)
                except Exception:
                    self.stats.decrypt_fail += 1
                    self.send(frame.ERROR, frame.error_payload(frame.E_DECRYPT, "解密失败"))
                    continue

            if self.on_message:
                try:
                    self.on_message(f.type, payload)
                except Exception as e:
                    # 回调里的异常不能带走接收线程
                    self.send(frame.ERROR,
                              frame.error_payload(frame.E_INTERNAL, str(e)[:120]))

    # ---------------------------------------------------------------- 心跳

    def _hb_loop(self) -> None:
        """心跳与判死。

        检查周期固定 0.2s 而不是等于心跳间隔：若每 1.5s 才查一次，判死最多
        会晚 1.5s 触发（idle 3.0 恰好不满足 >3.0，要等下一轮 4.5s 才发现），
        加上退避就超过「5s 恢复」的验收线。0.2s 一查，判死落在 3.2s 内。
        """
        check = 0.2
        next_beat = time.monotonic() + self._hb_interval
        while self._alive:
            time.sleep(check)
            if not self._alive:
                break
            now = time.monotonic()
            idle = now - self._last_ack
            if idle > self._hb_interval * self._hb_miss:
                self.close(f"心跳超时 {idle:.1f}s 无应答")
                break
            if now >= next_beat:
                self.send(frame.HEARTBEAT)
                next_beat = now + self._hb_interval
