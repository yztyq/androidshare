#!/usr/bin/env python3
"""生成一段合成的 CSHR 视频帧流，用来验证平板侧「分片 + 重组」。

没有真机、没有编码器也能跑：用结构合法的 Annex-B NAL 头（SPS/PPS/IDR/P）
加随机负载模拟帧大小分布，重点验证的是分片、归组、丢片判死这几条逻辑，
不是像素。

用法：
    python make_sample.py                       # 默认 300 帧, 1920x1080
    python make_sample.py --frames 600 --out big.cshr
"""

from __future__ import annotations

import argparse
import os
import random
import struct

import cshr

HDR = struct.Struct(">I")


def nal(kind: str, size: int) -> bytes:
    """构造一个 Annex-B NAL。kind: sps / pps / idr / p"""
    if kind == "sps":
        body = bytes([0x67, 0x42, 0x00, 0x1E, 0x95, 0xA8, 0x14, 0x01, 0x6E, 0x9B])
        body += bytes(random.getrandbits(8) for _ in range(max(0, size - len(body))))
        return b"\x00\x00\x00\x01" + body
    if kind == "pps":
        body = bytes([0x68, 0xCE, 0x3C, 0x80])
        body += bytes(random.getrandbits(8) for _ in range(max(0, size - len(body))))
        return b"\x00\x00\x00\x01" + body
    if kind == "idr":
        body = bytes([0x65]) + bytes(random.getrandbits(8) for _ in range(size - 1))
        return b"\x00\x00\x00\x01" + body
    body = bytes([0x41]) + bytes(random.getrandbits(8) for _ in range(size - 1))
    return b"\x00\x00\x00\x01" + body


def build(frames: int, gop: int, fps: int, idr_size: int, p_size: int, seed: int):
    random.seed(seed)
    out = []
    seq = 0
    pts = 0
    step = 1_000_000 // fps

    while seq < frames:
        if seq % gop == 0:
            payload = nal("sps", 60) + nal("pps", 20) + nal("idr", idr_size)
        else:
            payload = nal("p", p_size)
        for frag in cshr.split_frame(pts, seq, payload):
            out.append(frag)
        seq += 1
        pts += step
    return out


def write_container(path: str, frags) -> None:
    """简单容器：[4B 大端长度][载荷] 重复，便于 replay 逐步喂。"""
    with open(path, "wb") as f:
        for p in frags:
            f.write(HDR.pack(len(p)))
            f.write(p)


def read_container(path: str):
    with open(path, "rb") as f:
        while True:
            head = f.read(4)
            if len(head) < 4:
                return
            (n,) = HDR.unpack(head)
            body = f.read(n)
            if len(body) != n:
                raise ValueError("容器被截断")
            yield body


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--frames", type=int, default=300)
    ap.add_argument("--gop", type=int, default=30)
    ap.add_argument("--fps", type=int, default=30)
    ap.add_argument("--idr-size", type=int, default=140_000, help="IDR 帧字节数，会被切成多片")
    ap.add_argument("--p-size", type=int, default=9_000)
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--out", default="sample.cshr")
    a = ap.parse_args()

    frags = build(a.frames, a.gop, a.fps, a.idr_size, a.p_size, a.seed)
    out = a.out
    if not os.path.isabs(out):
        out = os.path.join(os.path.dirname(os.path.abspath(__file__)), out)
    write_container(out, frags)

    total = sum(len(p) - cshr._FRAME.size for p in frags)
    print(f"写出 {out}")
    print(f"  帧数 {a.frames}  分片 {len(frags)}  负载合计 {total/1024:.1f} KiB")
    print(f"  每 IDR 帧切 {a.idr_size // cshr.MAX_FRAG + 1} 片，P 帧 1 片")


if __name__ == "__main__":
    main()
