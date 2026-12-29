#!/usr/bin/env python3
"""分片重组器。

协议里两条最硬的约束都在这里落地（docs/02-protocol.md §6.2）：

1. 一帧必须收齐全部分片才送解码器，fragIndex 不连续即整帧丢弃
2. 丢帧后要发 KEYFRAME_REQ，且不能连续重复请求

不依赖 Android，可在 PC 上完整验证。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Dict, List, Optional

import cshr


@dataclass
class AssembledFrame:
    frame_seq: int
    pts_us: int
    nal: bytes
    frag_count: int
    is_entry: bool          # 负载是否从 IDR 起头，可作为解码入口
    has_sps: bool


@dataclass
class AssemblerStats:
    frames_ok: int = 0
    frames_dropped_incomplete: int = 0   # 收不齐，整帧丢弃
    frames_lost: int = 0                 # frameSeq 跳号，整帧根本没到
    frames_skipped: int = 0              # 等 IDR 期间解不出来的帧
    frags_late: int = 0
    frags_dup: int = 0
    frags_bad: int = 0
    frags_gap: int = 0          # 有序传输下 index 跳号（中间片已丢）
    keyframe_reqs: int = 0
    root_frames: int = 0    # 收到的帧里有几帧是 IDR


class FrameAssembler:
    """按 frameSeq 归组，收齐才吐整帧。"""

    def __init__(self, codec: int = cshr.CODEC_H264, ordered: bool = True):
        self.codec = codec
        self.ordered = ordered      # True：跑在 TCP 上，分片必然有序
        self.stats = AssemblerStats()

        self._seq: Optional[int] = None
        self._high: int = -1        # 见过的最大 frameSeq
        self._pts: int = 0
        self._count: int = 0
        self._parts: Dict[int, bytes] = {}

        self._key_req_seq = 0
        self._key_pending = False  # 已发出请求、还没等到 IDR：期间不重复发
        self._waiting_key = True   # 起始状态：必须先拿到一个 IDR 才能起播

    # ------------------------------------------------------------- 内部
    def _reset_slot(self, seq: Optional[int]) -> None:
        self._seq = seq
        self._parts = {}
        self._count = 0

    def _abandon_current(self) -> None:
        if self._seq is not None and self._parts:
            self.stats.frames_dropped_incomplete += 1
        self._reset_slot(None)
        self._waiting_key = True

    def _next_key_req(self) -> Optional[bytes]:
        if self._key_pending:
            return None
        self._key_pending = True
        self._key_req_seq += 1
        self.stats.keyframe_reqs += 1
        return cshr.pack_keyframe_req(self._key_req_seq)

    # ------------------------------------------------------------- 对外
    def push(self, payload: bytes):
        """喂一片 VIDEO_FRAME 载荷。

        返回 (frame, keyreq)：
            frame  —— 收齐时给出 AssembledFrame，否则 None
            keyreq —— 需要向手机侧请求 IDR 时给出 4 字节载荷，否则 None
        """
        try:
            h = cshr.unpack_video_frame(payload)
        except Exception:
            self.stats.frags_bad += 1
            return None, None

        seq = h["frameSeq"]
        idx = h["fragIndex"]
        cnt = h["fragCount"]

        if cnt <= 0 or idx < 0 or idx >= cnt:
            self.stats.frags_bad += 1
            return None, None

        if cnt > 1 and h["fragLen"] > cshr.MAX_FRAG:
            self.stats.frags_bad += 1
            return None, None

        # 见过的最大帧号，用来判「迟到片」——帧收齐后槽位会被清空，
        # 光靠 _seq 认不出重发的旧片。
        if seq < self._high:
            self.stats.frags_late += 1
            return None, None

        if seq > self._high:
            # frameSeq 跳号：中间有整帧没到（P 帧只有一片，丢了就是整帧丢失）
            if self._high >= 0 and seq != self._high + 1:
                self.stats.frames_lost += seq - self._high - 1
                self._waiting_key = True
            self._high = seq
            if self._seq is not None:
                # 上一帧没收齐就换帧了，判死并要一个 IDR
                self._abandon_current()
            self._reset_slot(seq)
            self._pts = h["ptsUs"]
            self._count = cnt
        elif self._seq is None:
            # 同一帧号，但这一帧已经完成：是重发的片
            self.stats.frags_dup += 1
            return None, None
        elif cnt != self._count:
            # 同一帧号的分片数变了，这一帧不可信
            self.stats.frags_bad += 1
            self._abandon_current()
            return None, self._next_key_req()

        if idx in self._parts:
            self.stats.frags_dup += 1
            return None, None

        # 有序传输时，index 跳号说明中间那几片已经丢了，不必等收齐
        if self.ordered and self._parts and idx > max(self._parts) + 1:
            self.stats.frags_gap += 1
            self._abandon_current()
            return None, self._next_key_req()

        self._parts[idx] = h["nalBytes"]

        if len(self._parts) != self._count:
            return None, None

        # 收齐
        if sorted(self._parts) != list(range(self._count)):
            self.stats.frags_bad += 1
            self._abandon_current()
            return None, self._next_key_req()

        nal = b"".join(self._parts[i] for i in range(self._count))
        entry = cshr.is_idr_start(nal, self.codec)
        sps = cshr.has_sps(nal, self.codec)

        frame = AssembledFrame(
            frame_seq=seq, pts_us=self._pts, nal=nal,
            frag_count=self._count, is_entry=entry, has_sps=sps,
        )
        self._reset_slot(None)
        self.stats.frames_ok += 1

        if entry:
            self.stats.root_frames += 1
            self._waiting_key = False
            self._key_pending = False
            return frame, None

        if self._waiting_key:
            # 还没拿到起播点，P 帧解不出来，要一个 IDR
            self.stats.frames_skipped += 1
            return None, self._next_key_req()

        return frame, None

    def flush(self):
        """收尾：把挂着没收齐的帧判死，必要时请求 IDR。"""
        if self._seq is not None and self._parts:
            self._abandon_current()
            return self._next_key_req()
        return None
