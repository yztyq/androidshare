#!/usr/bin/env python3
"""CSHR 投屏通道载荷编解码。

逐字段对应 docs/02-protocol.md §6.2（视频通道）与 §6.3（输入回流）。
纯标准库实现，不依赖 Android —— 目的是让「分片 + 重组」这两处最容易出
错的地方能在 PC 上先跑通，不必等平板。

对应关系：
    VIDEO_CONFIG  0x40  24 字节
    VIDEO_FRAME   0x41  24 字节头 + NAL 负载
    INPUT         0x42  20 字节
    KEYFRAME_REQ  0x43   4 字节
"""

from __future__ import annotations

import struct

MSG_VIDEO_CONFIG = 0x40
MSG_VIDEO_FRAME = 0x41
MSG_INPUT = 0x42
MSG_KEYFRAME_REQ = 0x43

CODEC_H264 = 0x01
CODEC_H265 = 0x02

PROFILE_BASELINE = 0x42
PROFILE_MAIN = 0x4D
PROFILE_HIGH = 0x64

MAX_FRAG = 60 * 1024  # 单片 NAL 负载上限，见协议 §6.2 约束

# 输入动作
ACT_DOWN = 0x01
ACT_UP = 0x02
ACT_MOVE = 0x03
ACT_CANCEL = 0x04
ACT_KEY = 0x10

# VIDEO_CONFIG: width, height, bitrate, fps, gopFrames, codec, profile, reserved
_CFG = struct.Struct("<IIIIIBBH")
# VIDEO_FRAME 头: ptsUs(Q), frameSeq(I), fragIndex(I), fragCount(I), fragLen(I)
_FRAME = struct.Struct("<QIIII")
# INPUT: action(B), pointerId(B), reserved(H), x(I), y(I), keyCode(I), reserved(I)
_INPUT = struct.Struct("<BBHIIII")
_KR = struct.Struct("<I")

assert _CFG.size == 24, _CFG.size
assert _FRAME.size == 24, _FRAME.size
assert _INPUT.size == 20, _INPUT.size
assert _KR.size == 4, _KR.size


# ---------------------------------------------------------------- VIDEO_CONFIG


def pack_video_config(
    width: int,
    height: int,
    bitrate: int,
    fps: int,
    gop_frames: int,
    codec: int = CODEC_H264,
    profile: int = PROFILE_BASELINE,
) -> bytes:
    return _CFG.pack(width, height, bitrate, fps, gop_frames, codec, profile, 0)


def unpack_video_config(buf: bytes) -> dict:
    w, h, br, fps, gop, codec, prof, _ = _CFG.unpack_from(buf, 0)
    return dict(
        width=w, height=h, bitrate=br, fps=fps,
        gopFrames=gop, codec=codec, profile=prof,
    )


def negotiate_config(local: dict, remote: dict) -> dict:
    """两端各发一次 VIDEO_CONFIG，取交集。

    取小的那一侧：宽高、码率、帧率都服从更保守的一方，GOP 取短。
    codec 不一致时退回 H.264（兼容性优先）。
    """
    return dict(
        width=min(local["width"], remote["width"]),
        height=min(local["height"], remote["height"]),
        bitrate=min(local["bitrate"], remote["bitrate"]),
        fps=min(local["fps"], remote["fps"]),
        gopFrames=min(local["gopFrames"], remote["gopFrames"]),
        codec=local["codec"] if local["codec"] == remote["codec"] else CODEC_H264,
        profile=min(local["profile"], remote["profile"]),
    )


# ---------------------------------------------------------------- VIDEO_FRAME


def pack_video_frame(
    pts_us: int, frame_seq: int, frag_index: int, frag_count: int, nal: bytes
) -> bytes:
    if len(nal) > MAX_FRAG:
        raise ValueError(f"单片 {len(nal)} 字节超过上限 {MAX_FRAG}")
    return _FRAME.pack(pts_us, frame_seq, frag_index, frag_count, len(nal)) + nal


def split_frame(pts_us: int, frame_seq: int, nal: bytes, max_frag: int = MAX_FRAG):
    """把一整帧 NAL 字节流切成若干 VIDEO_FRAME 载荷。"""
    if not nal:
        raise ValueError("空帧")
    chunks = [nal[i:i + max_frag] for i in range(0, len(nal), max_frag)]
    out = []
    for i, c in enumerate(chunks):
        out.append(pack_video_frame(pts_us, frame_seq, i, len(chunks), c))
    return out


def unpack_video_frame(buf: bytes) -> dict:
    pts, seq, idx, cnt, flen = _FRAME.unpack_from(buf, 0)
    nal = bytes(buf[_FRAME.size:_FRAME.size + flen])
    if len(nal) != flen:
        raise ValueError(f"fragLen={flen}，实际收到 {len(nal)}")
    return dict(ptsUs=pts, frameSeq=seq, fragIndex=idx,
                fragCount=cnt, fragLen=flen, nalBytes=nal)


# ------------------------------------------------------------------ NAL 探测

_NAL_TYPE_H264_IDR = 5
_NAL_TYPE_H265_BLA = (16, 17, 18)   # BLA_W_LP / BLA_W_RADL / BLA_N_LP
_NAL_TYPE_H265_IDR = (19, 20, 21)   # IDR_W_RADL / IDR_N_LP / CRA


def _iter_nal(annexb: bytes):
    """遍历 Annex-B 流里的 NAL 单元，返回 (nal_type, 起始偏移)。"""
    n = len(annexb)
    starts = []
    i = 0
    while i + 2 < n:
        if annexb[i] == 0 and annexb[i + 1] == 0:
            if annexb[i + 2] == 1:
                starts.append(i)
                i += 3
                continue
            if i + 3 < n and annexb[i + 2] == 0 and annexb[i + 3] == 1:
                starts.append(i)
                i += 4
                continue
        i += 1
    for k, s in enumerate(starts):
        hdr_off = s + (4 if annexb[s + 2] == 0 else 3)
        if hdr_off < n:
            yield annexb[hdr_off], s


def is_idr_start(nal: bytes, codec: int = CODEC_H264) -> bool:
    """判断这一帧的负载是否从 IDR（或 SPS/PPS）起头，能作为解码入口。"""
    for hdr, _ in _iter_nal(nal):
        if codec == CODEC_H265:
            t = (hdr >> 1) & 0x3F          # HEVC 的 nal_unit_type 在 bit1..6
            if t in _NAL_TYPE_H265_IDR or t in _NAL_TYPE_H265_BLA:
                return True
            if t == 32 or t == 33:         # VPS / SPS
                continue
        else:
            t = hdr & 0x1F
            if t == _NAL_TYPE_H264_IDR:
                return True
    return False


def has_sps(nal: bytes, codec: int = CODEC_H264) -> bool:
    for hdr, _ in _iter_nal(nal):
        if codec == CODEC_H265:
            if ((hdr >> 1) & 0x3F) in (32, 33):
                return True
        elif (hdr & 0x1F) == 7:
            return True
    return False


def extract_csd(annexb: bytes, codec: int = CODEC_H264) -> bytes:
    """取出从第一个参数集到第一个非参数集之间的字节，作 MediaFormat 的 csd-0。

    对应 Kotlin 侧 `Cshr.extractCsd`。解 H.264/H.265 时解码器必须拿到 SPS/PPS，
    这块取错是「解码器一启动就报错」最常见的原因，所以两端必须逐字节一致。
    找不到参数集时返回空数组。
    """
    n = len(annexb)
    begin = -1
    end = -1
    i = 0
    while i + 2 < n:
        sc = 0
        if annexb[i] == 0 and annexb[i + 1] == 0:
            if annexb[i + 2] == 1:
                sc = 3
            elif i + 3 < n and annexb[i + 2] == 0 and annexb[i + 3] == 1:
                sc = 4

        if sc > 0:
            hdr_off = i + sc
            if hdr_off < n:
                hdr = annexb[hdr_off]
                if codec == CODEC_H265:
                    is_param = ((hdr >> 1) & 0x3F) in (32, 33, 34)
                else:
                    is_param = (hdr & 0x1F) in (7, 8)
                if is_param and begin < 0:
                    begin = i
                if not is_param and begin >= 0 and end < 0:
                    end = i
                    break
            i = hdr_off
            continue
        i += 1

    if begin < 0:
        return b""
    if end < 0:
        end = n
    return annexb[begin:end]


# ---------------------------------------------------------------------- INPUT


def pack_input(action: int, pointer_id: int, x: int, y: int, key_code: int = 0) -> bytes:
    if not (0 <= x <= 0xFFFF and 0 <= y <= 0xFFFF):
        raise ValueError("坐标必须先归一化到 0..65535")
    return _INPUT.pack(action, pointer_id, 0, int(x), int(y), int(key_code), 0)


def unpack_input(buf: bytes) -> dict:
    a, pid, _, x, y, kc, _ = _INPUT.unpack_from(buf, 0)
    return dict(action=a, pointerId=pid, x=x, y=y, keyCode=kc)


def pack_keyframe_req(request_seq: int) -> bytes:
    return _KR.pack(request_seq & 0xFFFFFFFF)


def unpack_keyframe_req(buf: bytes) -> int:
    return _KR.unpack_from(buf, 0)[0]
