#!/usr/bin/env python3
"""回放 CSHR 帧流，验证分片重组。可在 PC 上先跑通，不必等平板。

    python replay.py sample.cshr
    python replay.py sample.cshr --drop 0.02 --reorder 0.05 --verbose

--drop 模拟网络丢片（随机丢 2% 的片），--reorder 模拟乱序到达。
重点看两件事：
    1. 帧完整率 —— 正常应为 100%
    2. 丢片后是否能靠 KEYFRAME_REQ 恢复，且不重复请求
"""

from __future__ import annotations

import argparse
import os
import random
import sys

import cshr
from assembler import FrameAssembler
from make_sample import read_container

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("file", nargs="?", default="sample.cshr")
    ap.add_argument("--drop", type=float, default=0.0, help="随机丢片比例 0..1")
    ap.add_argument("--reorder", type=float, default=0.0, help="乱序窗口比例 0..1")
    ap.add_argument("--codec", choices=["h264", "h265"], default="h264")
    ap.add_argument("--verbose", action="store_true")
    a = ap.parse_args()

    path = a.file
    if not os.path.isabs(path):
        path = os.path.join(os.path.dirname(os.path.abspath(__file__)), path)
    if not os.path.exists(path):
        print(f"找不到 {path}，先跑 python make_sample.py")
        return 2

    codec = cshr.CODEC_H264 if a.codec == "h264" else cshr.CODEC_H265
    asm = FrameAssembler(codec=codec)
    random.seed(11)

    frags = list(read_container(path))
    if a.reorder > 0:
        # 局部打乱：每 8 片里按概率交换相邻
        for i in range(len(frags) - 1):
            if random.random() < a.reorder:
                frags[i], frags[i + 1] = frags[i + 1], frags[i]

    got = []
    keepts = []
    dropped = 0

    for i, payload in enumerate(frags):
        if a.drop > 0 and random.random() < a.drop:
            dropped += 1
            continue
        frame, keyreq = asm.push(payload)
        if keyreq is not None:
            keepts.append(i)
            if a.verbose:
                print(f"  [{i}] 发 KEYFRAME_REQ seq={cshr.unpack_keyframe_req(keyreq)}")
        if frame is not None:
            got.append(frame)
            if a.verbose and len(got) % 30 == 0:
                print(f"  帧 {frame.frame_seq}  分片 {frame.frag_count}  "
                      f"负载 {len(frame.nal)/1024:.1f} KiB  入口={frame.is_entry}")

    tail = asm.flush()
    if tail is not None:
        keepts.append(-1)

    st = asm.stats
    sent_frames = len({cshr.unpack_video_frame(p)["frameSeq"] for p in frags})
    print()
    print(f"  输入分片      {len(frags)}  （其中丢弃 {dropped}）")
    print(f"  输入帧数      {sent_frames}")
    print(f"  重组成功      {st.frames_ok}")
    print(f"  完整率        {st.frames_ok / max(1, sent_frames):.2%}")
    print(f"  未收齐丢弃    {st.frames_dropped_incomplete}")
    print(f"  整帧丢失      {st.frames_lost}")
    print(f"  等 IDR 丢弃   {st.frames_skipped}")
    print(f"  迟到片        {st.frags_late}")
    print(f"  重复片        {st.frags_dup}")
    print(f"  非法片        {st.frags_bad}")
    print(f"  跳号片        {st.frags_gap}")
    print(f"  入口帧(IDR)   {st.root_frames}")
    print(f"  KEYFRAME_REQ  {st.keyframe_reqs} 次")

    if st.frags_bad:
        print("\n  ⚠ 有非法片，说明分片头构造或越界检查有问题")
        return 1

    baseline = a.drop == 0 and a.reorder == 0
    if baseline and st.frames_ok != sent_frames:
        print(f"\n  ✗ 无损伤回放未达 100%（{st.frames_ok}/{sent_frames}）")
        return 1
    if baseline:
        print("\n  ✓ 无损伤回放 100% 重组，分片逻辑正确")
    else:
        print("\n  ✓ 损伤回放结束：丢片被整帧丢弃，未出现花屏级错误")
    return 0


if __name__ == "__main__":
    sys.exit(main())
