"""CSHR 帧信封，逐字段对应 docs/02-protocol.md §1。

所有消息共用这一个头，载荷独立。多字节一律小端。
"""

from __future__ import annotations

import struct

MAGIC = b"CSHR"
VERSION = 0x01

# magic(4) version(1) type(1) flags(2) seq(4) length(4)
HEADER = struct.Struct("<4sBBHII")
HEADER_SIZE = HEADER.size          # 16
MAX_PAYLOAD = 1 << 20              # 1 MiB，见协议 §1

# ---- 消息类型（§2）
HELLO = 0x01
HELLO_ACK = 0x02
PAIR_REQ = 0x03
PAIR_RESP = 0x04
RIL_REQ = 0x10
RIL_RESP = 0x11
RIL_IND = 0x12
DATA = 0x20
AUDIO = 0x21
HEARTBEAT = 0x30
HEARTBEAT_ACK = 0x31
VIDEO_CONFIG = 0x40
VIDEO_FRAME = 0x41
INPUT = 0x42
KEYFRAME_REQ = 0x43
ERROR = 0x7F

# ---- 错误码（§8）
E_VERSION = 0x01
E_UNPAIRED = 0x02
E_DECRYPT = 0x03
E_REPLAY = 0x04
E_TOO_LARGE = 0x05
E_NO_CAP = 0x06
E_INTERNAL = 0x07

# ---- 能力位（§3）
CAP_SMS = 1 << 0
CAP_DATA = 1 << 1
CAP_VOICE = 1 << 2
CAP_APDU = 1 << 3
CAP_MULTISIM = 1 << 4

TYPE_NAMES = {
    0x01: "HELLO", 0x02: "HELLO_ACK", 0x03: "PAIR_REQ", 0x04: "PAIR_RESP",
    0x10: "RIL_REQ", 0x11: "RIL_RESP", 0x12: "RIL_IND",
    0x20: "DATA", 0x21: "AUDIO", 0x30: "HEARTBEAT", 0x31: "HEARTBEAT_ACK",
    0x40: "VIDEO_CONFIG", 0x41: "VIDEO_FRAME", 0x42: "INPUT",
    0x43: "KEYFRAME_REQ", 0x7F: "ERROR",
}


def type_name(t: int) -> str:
    return TYPE_NAMES.get(t, f"0x{t:02X}")


class ProtocolError(Exception):
    pass


class Frame:
    __slots__ = ("type", "flags", "seq", "payload", "version")

    def __init__(self, type: int, seq: int, payload: bytes = b"",
                 flags: int = 0, version: int = VERSION):
        self.type = type
        self.seq = seq
        self.payload = payload
        self.flags = flags
        self.version = version

    def __repr__(self) -> str:
        return f"Frame({type_name(self.type)}, seq={self.seq}, len={len(self.payload)})"


def encode(type: int, seq: int, payload: bytes = b"", flags: int = 0,
           version: int = VERSION) -> bytes:
    if len(payload) > MAX_PAYLOAD:
        raise ProtocolError(f"载荷 {len(payload)} 超过 {MAX_PAYLOAD}")
    return HEADER.pack(MAGIC, version, type, flags, seq, len(payload)) + payload


def decode(buf: bytes) -> Frame:
    """解一个完整帧（含头）。用于内存内测试，socket 走 read_frame。"""
    if len(buf) < HEADER_SIZE:
        raise ProtocolError("帧头不足 16 字节")
    magic, ver, typ, flags, seq, length = HEADER.unpack_from(buf, 0)
    if magic != MAGIC:
        raise ProtocolError(f"magic 不是 CSHR: {magic!r}")
    if length > MAX_PAYLOAD:
        raise ProtocolError(f"length {length} 超过上限")
    if len(buf) < HEADER_SIZE + length:
        raise ProtocolError(f"载荷不足：声明 {length}，实收 {len(buf) - HEADER_SIZE}")
    return Frame(typ, seq, bytes(buf[HEADER_SIZE:HEADER_SIZE + length]), flags, ver)


def recv_exact(sock, n: int) -> bytes:
    """读满 n 字节；对端关闭就抛 ConnectionError。"""
    if n == 0:
        return b""
    chunks = []
    got = 0
    while got < n:
        part = sock.recv(n - got)
        if not part:
            raise ConnectionError("对端关闭")
        chunks.append(part)
        got += len(part)
    return b"".join(chunks)


def read_frame(sock) -> Frame:
    """从 socket 阻塞读一帧。"""
    head = recv_exact(sock, HEADER_SIZE)
    magic, ver, typ, flags, seq, length = HEADER.unpack(head)
    if magic != MAGIC:
        raise ProtocolError(f"magic 不是 CSHR: {magic!r}")
    if length > MAX_PAYLOAD:
        raise ProtocolError(f"length {length} 超过上限")
    payload = recv_exact(sock, length) if length else b""
    return Frame(typ, seq, payload, flags, ver)


def error_payload(code: int, message: str = "") -> bytes:
    """ERROR 载荷：1 字节码 + 人类可读说明。"""
    return struct.pack("<B", code) + message.encode("utf-8", "replace")
