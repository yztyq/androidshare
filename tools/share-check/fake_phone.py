#!/usr/bin/env python3
"""假手机：向平板推一串模拟的通信共享状态，用来验证平板侧链路。

为什么要这个东西：真机上那台 ZTE A2022 没插 SIM 卡，
`gsm.sim.state` 读出来永远是 `ABSENT,ABSENT`，`defaultSubId=-1`，
通话状态恒为 IDLE、短信库是空的。协议另一端收到真实数据时是什么反应，
在真机上一辈子触发不到，只能用脚本把那些状态造出来。

跑法（平板 App 先开起来，且不要让真手机连着，CshrServer 一次只服务一台）：

    python tools/share-check/fake_phone.py 192.168.3.130

然后盯着平板左上角的状态栏：SIM 行应该从「无卡」变成「就绪 中国移动 信号4/4」，
几秒后出现「来电 张三」，再变成「通话中」，最后冒出两条「最近短信」。

脚本会一直挂着，平板发来的拨号/发短信请求都会立刻回成功，
所以平板上点这些按钮不会报错 —— 它验证的是"请求发得出去、应答收得回来"，
不是"真的拨了一通电话"。
"""

from __future__ import annotations

import argparse
import socket
import struct
import sys
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))

from transport.cshr import frame as F  # noqa: E402

PROTO = 0x00010000
CAPS = F.CAP_SMS | F.CAP_VOICE

# ---- 载荷编码，逐字段对应 core/kotlin/.../share/ShareMsg.kt


def _s(text: str) -> bytes:
    b = text.encode("utf-8")
    if len(b) > 0xFFFF:
        raise ValueError(f"字符串过长：{len(b)}")
    return struct.pack("<H", len(b)) + b


def enc_sim(slot=0, state=5, level=3, carrier="中国移动", number="+8613800138000") -> bytes:
    return (struct.pack("<B", 0x01) + struct.pack("<BBB", slot, state, level)
            + _s(carrier) + _s(number))


def enc_call(state, slot=0, dur_sec=0, number="", name="") -> bytes:
    return (struct.pack("<B", 0x02) + struct.pack("<BBB", state, slot, 0)
            + struct.pack("<i", dur_sec) + _s(number) + _s(name))


def enc_sms(sms_id, ts_ms, slot=0, address="", body="") -> bytes:
    return (struct.pack("<B", 0x03) + struct.pack("<I", sms_id)
            + struct.pack("<q", ts_ms) + struct.pack("<B", slot)
            + _s(address) + _s(body))


def enc_signal(slot=0, level=4, dbm=-75) -> bytes:
    return struct.pack("<BBBb", 0x04, slot, level, dbm)


def enc_result(req_id, req_op, ok=True, err="") -> bytes:
    return (struct.pack("<B", 0x20) + struct.pack("<H", req_id)
            + struct.pack("<BB", req_op, 1 if ok else 0) + _s(err))


OP_NAMES = {
    0x01: "SIM", 0x02: "CALL", 0x03: "SMS", 0x04: "SIGNAL",
    0x11: "DIAL", 0x12: "HANGUP", 0x13: "ANSWER", 0x14: "SMS_SEND",
    0x15: "SYNC", 0x20: "RESULT",
}


class FakePhone:
    def __init__(self, ip: str, port: int):
        self.sock = socket.create_connection((ip, port), timeout=5)
        self.sock.settimeout(0.2)
        self.seq = 0
        self.wlock = threading.Lock()
        self.stop = threading.Event()

    def send(self, typ: int, payload: bytes = b"") -> None:
        with self.wlock:
            self.seq += 1
            self.sock.sendall(F.encode(typ, self.seq, payload))

    def hello(self) -> None:
        body = (struct.pack("<I", PROTO) + bytes(16)   # nonce 明文阶段全零
                + struct.pack("<I", CAPS) + _s("假手机 ZTE A2022"))
        self.send(F.HELLO, body)

    def heartbeat(self) -> None:
        while not self.stop.is_set():
            time.sleep(1.5)
            if self.stop.is_set():
                break
            try:
                self.send(F.HEARTBEAT)
            except OSError:
                break

    def run(self) -> None:
        self.hello()
        print("已发 HELLO：假手机 ZTE A2022 caps=0x%02X" % CAPS)

        threading.Thread(target=self.heartbeat, daemon=True, name="hb").start()

        now_ms = int(time.time() * 1000)
        timeline = [
            (0.0, "SIM 就绪", enc_sim()),
            (1.0, "信号 4/4 -75dBm", enc_signal(level=4, dbm=-75)),
            (3.0, "来电 张三", enc_call(1, 0, 0, "13800138000", "张三")),
            (8.0, "通话中 5s", enc_call(2, 0, 5, "13800138000", "张三")),
            (16.0, "通话结束", enc_call(0, 0, 13, "", "")),
            (17.0, "短信 10690001",
             enc_sms(1001, now_ms, 0, "10690001", "【验证码】您的验证码是 1234，5 分钟内有效。")),
            (19.0, "短信 95588",
             enc_sms(1002, now_ms, 0, "95588", "【工商银行】您尾号 8888 的账户入账 100.00 元。")),
            (22.0, "信号 3/4 -89dBm", enc_signal(level=3, dbm=-89)),
        ]

        t0 = time.time()
        pending = list(timeline)
        deadline = t0 + 120

        print("开始按时间线推送，Ctrl+C 结束\n")
        try:
            while time.time() < deadline:
                el = time.time() - t0
                # 到点就发
                while pending and el >= pending[0][0]:
                    _, label, payload = pending.pop(0)
                    self.send(F.RIL_IND, payload)
                    print(f"[{el:5.1f}s] → RIL_IND {label}")
                # 读平板发来的请求
                try:
                    f = F.read_frame(self.sock)
                except (socket.timeout, TimeoutError):
                    continue
                except (ConnectionError, OSError) as e:
                    print(f"连接断了：{e}")
                    return
                self.on_frame(f)
        except KeyboardInterrupt:
            print("\n收到 Ctrl+C，收尾")
        finally:
            self.stop.set()
            try:
                self.sock.close()
            except OSError:
                pass

    def on_frame(self, f: F.Frame) -> None:
        name = F.type_name(f.type)
        if f.type in (F.HEARTBEAT, F.HEARTBEAT_ACK):
            if f.type == F.HEARTBEAT:
                self.send(F.HEARTBEAT_ACK)
            return
        if f.type == F.RIL_REQ:
            op, req_id = self.parse_req(f.payload)
            print(f"     ← RIL_REQ {OP_NAMES.get(op, hex(op))} reqId={req_id}")
            self.send(F.RIL_RESP, enc_result(req_id, op, True))
            print(f"     → RIL_RESP ok")
            return
        print(f"     ← {name} {len(f.payload)} 字节")

    @staticmethod
    def parse_req(p: bytes):
        if not p:
            return -1, 0
        op = p[0]
        if op in (0x11, 0x12, 0x13, 0x14, 0x15) and len(p) >= 3:
            return op, struct.unpack_from("<H", p, 1)[0]
        return op, 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("ip", nargs="?", default="192.168.3.130", help="平板 IP")
    ap.add_argument("port", nargs="?", type=int, default=7301)
    a = ap.parse_args()

    print(f"连 {a.ip}:{a.port} …")
    try:
        FakePhone(a.ip, a.port).run()
    except OSError as e:
        print(f"连不上：{e}")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
