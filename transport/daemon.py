#!/usr/bin/env python3
"""CSHR 传输 daemon：可跑的两侧实现，用于打通链路与排障。

    # 手机侧（服务端），监听并等平板连上来
    python daemon.py --listen 0.0.0.0:7801 --pin 123456

    # 平板侧（客户端）
    python daemon.py --connect 127.0.0.1:7801 --pin 123456

    # 不加密，仅调协议
    python daemon.py --listen 0.0.0.0:7801 --plain

握手时序（docs/02-protocol.md §3 / §4）：

    client                        server
      HELLO          ───────────▶
                     ◀───────────  HELLO_ACK
      PAIR_REQ       ───────────▶
                     ◀───────────  PAIR_RESP
      双方算 ECDH → HKDF → 互验 PIN

握手阶段的帧不加密（协议 §1：未加密仅存在于配对阶段）。
"""

from __future__ import annotations

import argparse
import socket
import sys
import time

from cshr import crypto, frame, handshake, link, reconnect

NAME = "androidshare-daemon"
CAPS = frame.CAP_SMS | frame.CAP_DATA | frame.CAP_APDU | frame.CAP_VOICE

# 置 True 可让 bench 之类调用方拿不到握手日志
QUIET = False


def _log(msg: str) -> None:
    if not QUIET:
        print(msg)


def _send_raw(sock: socket.socket, typ: int, payload: bytes, seq: int) -> None:
    sock.sendall(frame.encode(typ, seq, payload))


def _recv_typed(sock: socket.socket, expect: int, what: str) -> frame.Frame:
    f = frame.read_frame(sock)
    if f.type == frame.ERROR:
        raise handshake.HandshakeError(f"对端报错：{f.payload[1:].decode('utf-8', 'replace')}")
    if f.type != expect:
        raise handshake.HandshakeError(
            f"等 {frame.type_name(expect)} 却收到 {frame.type_name(f.type)}（{what}）")
    return f


# ------------------------------------------------------------------ 服务端


def serve_once(sock: socket.socket, pin: str | None, plain: bool,
               on_message=None) -> link.Link:
    """跑完握手，把连接交给 Link。"""
    seq = 0

    f = _recv_typed(sock, frame.HELLO, "登录")
    hello = handshake.parse_hello(f.payload)
    handshake.check_proto(hello["proto"])
    _log(f"[server] 对端 {hello['name']} caps=0x{hello['caps']:02X}")

    seq += 1
    _send_raw(sock, frame.HELLO_ACK, handshake.build_hello(NAME, CAPS), seq)
    _log("[server] 已回 HELLO_ACK")

    session = None
    if not plain:
        f = _recv_typed(sock, frame.PAIR_REQ, "配对")
        req = handshake.parse_pair_req(f.payload)
        handshake.check_proto(req["proto"])

        priv = crypto.new_keypair()
        pub_b = crypto.public_bytes(priv)
        nonce_b = crypto.random_nonce(16)
        pair = handshake.pair_server(req["nonceA"], nonce_b, priv, req["pubA"], pin or "")

        ok = crypto.pins_match(pair["proof"], crypto.pin_proof(pair["keys"]["auth"], pin or ""))
        seq += 1
        _send_raw(sock, frame.PAIR_RESP,
                  handshake.build_pair_resp(ok, nonce_b, pub_b, pair["proof"]), seq)
        if not ok:
            raise handshake.HandshakeError("PIN 不匹配")
        _log("[server] 配对成功，会话密钥已建立")
        session = crypto.Session(pair["keys"], is_client=False)

    lk = link.Link(sock, session=session, name="server",
                   on_message=on_message or (lambda t, p: _log(
                       f"[server] ◀ {frame.type_name(t)} {len(p)}B")))
    return lk.start()


# ------------------------------------------------------------------ 客户端


def connect_once(sock: socket.socket, pin: str | None, plain: bool,
                 on_message=None) -> link.Link:
    seq = 0

    priv = crypto.new_keypair()
    pub_a = crypto.public_bytes(priv)
    nonce_a = crypto.random_nonce(16)

    seq += 1
    _send_raw(sock, frame.HELLO, handshake.build_hello(NAME, CAPS, nonce_a), seq)
    f = _recv_typed(sock, frame.HELLO_ACK, "登录应答")
    ack = handshake.parse_hello(f.payload)
    handshake.check_proto(ack["proto"])
    _log(f"[client] 对端 {ack['name']} caps=0x{ack['caps']:02X}")

    session = None
    if not plain:
        seq += 1
        _send_raw(sock, frame.PAIR_REQ,
                  handshake.build_pair_req(nonce_a, pub_a, has_pin=bool(pin)), seq)
        f = _recv_typed(sock, frame.PAIR_RESP, "配对应答")
        resp = handshake.parse_pair_resp(f.payload)
        if not resp["ok"]:
            raise handshake.HandshakeError("对端拒绝配对")

        pair = handshake.pair_client(nonce_a, resp["nonceB"], priv, resp["pubB"], pin or "")
        if not crypto.pins_match(pair["proof"], resp["pinProof"]):
            raise handshake.HandshakeError("PIN 校验失败（对端证明与本地不一致）")
        _log("[client] 配对成功，会话密钥已建立")
        session = crypto.Session(pair["keys"], is_client=True)

    lk = link.Link(sock, session=session, name="client",
                   on_message=on_message or (lambda t, p: _log(
                       f"[client] ◀ {frame.type_name(t)} {len(p)}B")))
    return lk.start()


# --------------------------------------------------------------------- main


def main() -> int:
    ap = argparse.ArgumentParser()
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--listen", help="服务端，形如 0.0.0.0:7801")
    g.add_argument("--connect", help="客户端，形如 127.0.0.1:7801")
    ap.add_argument("--pin", help="6 位 PIN，配对模式下两端必须一致")
    ap.add_argument("--plain", action="store_true", help="不配对不加密")
    ap.add_argument("--seconds", type=float, default=0,
                    help="运行时长，0 表示一直跑到 Ctrl+C")
    a = ap.parse_args()

    if not a.plain and not a.pin:
        print("错误：非 plain 模式必须给 --pin", file=sys.stderr)
        return 2

    host_s, _, port_s = (a.listen or a.connect).rpartition(":")
    host = host_s or ("0.0.0.0" if a.listen else "127.0.0.1")
    port = int(port_s)

    if a.listen:
        _log(f"[server] 监听 {host}:{port}")
        runner = reconnect.ServerRunner(
            host, port,
            serve=lambda s: serve_once(s, a.pin, a.plain),
            on_event=lambda m: _log(f"[server] {m}"),
        ).start()
    else:
        _log(f"[client] 拨号 {host}:{port}")
        runner = reconnect.ClientRunner(
            host, port,
            dial=lambda s: connect_once(s, a.pin, a.plain),
            on_event=lambda m: _log(f"[client] {m}"),
        ).start()

    deadline = time.monotonic() + a.seconds if a.seconds > 0 else None
    try:
        while runner.alive:
            time.sleep(0.3)
            if deadline and time.monotonic() > deadline:
                break
    except KeyboardInterrupt:
        pass

    lk = getattr(runner, "link", None)
    if lk:
        print(f"\n统计 {lk.name}: {lk.stats.snapshot()}")
    if isinstance(runner, reconnect.ClientRunner):
        print(f"重连次数 {runner.reconnects}")
    runner.stop()
    return 0


if __name__ == "__main__":
    sys.exit(main())
