"""握手与配对消息，对应 docs/02-protocol.md §3 / §4。

载荷布局固定、小端：

    HELLO / HELLO_ACK
        0   4   proto       0x00010000 = v1.0
        4   16  nonce       随机，用于防重放与派生 salt
        20  4   caps        能力位图
        24  2   nameLen
        26  N   name        UTF-8 设备名

    PAIR_REQ
        0   4   proto
        4   16  nonce_a
        20  65  pub_a       未压缩 P-256 公钥
        85  1   has_pin     1 = 自带 pin_proof（平板已输入 PIN）

    PAIR_RESP
        0   1   ok          1 成功 / 0 失败
        1   16  nonce_b
        17  65  pub_b
        82  32  pin_proof   HMAC(auth_key, PIN)
"""

from __future__ import annotations

import struct

from . import crypto, frame

PROTO = 0x00010000            # v1.0

_HELLO = struct.Struct("<I16sIH")     # 26
_PAIR_REQ = struct.Struct("<I16s65sB")  # 86
_PAIR_RESP = struct.Struct("<B16s65s32s")  # 114


class HandshakeError(Exception):
    pass


# ------------------------------------------------------------------ HELLO


def build_hello(name: str, caps: int, nonce: bytes | None = None) -> bytes:
    nb = nonce or crypto.random_nonce(16)
    raw = name.encode("utf-8")[:255]
    return _HELLO.pack(PROTO, nb, caps, len(raw)) + raw


def parse_hello(payload: bytes) -> dict:
    if len(payload) < _HELLO.size:
        raise HandshakeError("HELLO 载荷不足")
    proto, nonce, caps, name_len = _HELLO.unpack_from(payload, 0)
    name = payload[_HELLO.size:_HELLO.size + name_len]
    if len(name) != name_len:
        raise HandshakeError("HELLO 设备名被截断")
    return dict(proto=proto, nonce=nonce, caps=caps,
                name=name.decode("utf-8", "replace"))


def check_proto(remote: int) -> None:
    if (remote >> 16) != (PROTO >> 16):
        raise HandshakeError(f"协议版本不兼容：对端 0x{remote:08X}")
    if remote != PROTO:
        # 次版本差异只告警不拒绝，留给调用方决定
        pass


# ---------------------------------------------------------------- PAIR_REQ


def build_pair_req(nonce_a: bytes, pub_a: bytes, has_pin: bool = False) -> bytes:
    return _PAIR_REQ.pack(PROTO, nonce_a, pub_a, 1 if has_pin else 0)


def parse_pair_req(payload: bytes) -> dict:
    if len(payload) < _PAIR_REQ.size:
        raise HandshakeError("PAIR_REQ 载荷不足")
    proto, nonce_a, pub_a, has_pin = _PAIR_REQ.unpack_from(payload, 0)
    return dict(proto=proto, nonceA=nonce_a, pubA=pub_a, hasPin=bool(has_pin))


def build_pair_resp(ok: bool, nonce_b: bytes, pub_b: bytes,
                    pin_proof: bytes = b"\x00" * 32) -> bytes:
    return _PAIR_RESP.pack(1 if ok else 0, nonce_b, pub_b, pin_proof)


def parse_pair_resp(payload: bytes) -> dict:
    if len(payload) < _PAIR_RESP.size:
        raise HandshakeError("PAIR_RESP 载荷不足")
    ok, nonce_b, pub_b, proof = _PAIR_RESP.unpack_from(payload, 0)
    return dict(ok=bool(ok), nonceB=nonce_b, pubB=pub_b, pinProof=proof)


# ------------------------------------------------------------------- 组装


def pair_client(nonce_a: bytes, nonce_b: bytes, priv, peer_pub: bytes,
                pin: str) -> dict:
    """平板侧：算出密钥并给出自己的 pin_proof。"""
    secret = crypto.ecdh(priv, peer_pub)
    salt = nonce_a + nonce_b
    keys = crypto.make_session_keys(secret, salt)
    return dict(keys=keys, proof=crypto.pin_proof(keys["auth"], pin))


def pair_server(nonce_a: bytes, nonce_b: bytes, priv, peer_pub: bytes,
                pin: str) -> dict:
    """手机侧：同上，两侧算出的密钥必须一致。"""
    return pair_client(nonce_a, nonce_b, priv, peer_pub, pin)


def error_frame_payload(code: int, message: str = "") -> bytes:
    return frame.error_payload(code, message)
