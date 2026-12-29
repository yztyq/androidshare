#!/usr/bin/env python3
"""生成 Kotlin 侧的一致性测试向量。

思路：让 Python 版（tools/display-check/assembler.py，已在 17 个用例里验过）
真正跑一遍，把它**每一步的实际输出**录下来，写成 JSON 放进 Kotlin 模块的
test resources。Kotlin 的 FrameAssembler 逐条比对——两边行为必须一模一样。

这样即使本机没有 Android 工具链、Kotlin 代码一次都没编译，等能编译时也能
一键验证两份实现是否等价。

    python make_vectors.py
"""

from __future__ import annotations

import hashlib
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
sys.path.insert(0, os.path.join(ROOT, "tools", "display-check"))

import cshr                                  # noqa: E402
from assembler import FrameAssembler         # noqa: E402


def _load_frame_module():
    """按路径加载 transport/cshr/frame.py（display-check 的 cshr.py 与它重名）。"""
    import importlib.util

    p = os.path.join(ROOT, "transport", "cshr", "frame.py")
    spec = importlib.util.spec_from_file_location("csframe", p)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


cf = _load_frame_module()

OUT = os.path.join(ROOT, "core", "kotlin", "src", "test", "resources", "vectors.json")

# ---- 确定性 NAL，保证每次生成的向量完全一致
SPS = b"\x00\x00\x00\x01\x67" + bytes([0x42, 0x00, 0x1E, 0x95, 0xA8]) + b"\xAA" * 16
PPS = b"\x00\x00\x00\x01\x68" + bytes([0xCE, 0x3C, 0x80]) + b"\xBB" * 5


def idr(size: int = 2000) -> bytes:
    body = bytes((i * 7) % 256 for i in range(size))
    return b"\x00\x00\x00\x01\x65" + body


def pframe(size: int = 300) -> bytes:
    body = bytes((i * 3) % 256 for i in range(size))
    return b"\x00\x00\x00\x01\x41" + body


def step_of(payload: bytes, frame, keyreq) -> dict:
    d = {
        "payloadHex": payload.hex(),
        "frame": None,
        "keyReq": None,
    }
    if frame is not None:
        d["frame"] = {
            "frameSeq": frame.frame_seq,
            "ptsUs": frame.pts_us,
            "fragCount": frame.frag_count,
            "isEntry": bool(frame.is_entry),
            "hasSps": bool(frame.has_sps),
            "nalLen": len(frame.nal),
            "nalSha256": hashlib.sha256(frame.nal).hexdigest(),
        }
    if keyreq is not None:
        d["keyReq"] = cshr.unpack_keyframe_req(keyreq)
    return d


def run(name: str, frags, codec: int = cshr.CODEC_H264, ordered: bool = True) -> dict:
    asm = FrameAssembler(codec=codec, ordered=ordered)
    steps = []
    for p in frags:
        frame, keyreq = asm.push(p)
        steps.append(step_of(p, frame, keyreq))

    tail = asm.flush()
    st = asm.stats
    return {
        "name": name,
        "codec": codec,
        "ordered": ordered,
        "steps": steps,
        "flushKeyReq": cshr.unpack_keyframe_req(tail) if tail is not None else None,
        "expectStats": {
            "framesOk": st.frames_ok,
            "framesDroppedIncomplete": st.frames_dropped_incomplete,
            "framesLost": st.frames_lost,
            "framesSkipped": st.frames_skipped,
            "fragsLate": st.frags_late,
            "fragsDup": st.frags_dup,
            "fragsBad": st.frags_bad,
            "fragsGap": st.frags_gap,
            "keyframeReqs": st.keyframe_reqs,
            "rootFrames": st.root_frames,
        },
    }


# 默认单片上限 60 KiB 太大，一帧切不出几片，测不到「中间片丢」的分支。
# 这里故意用 256 字节切，纯为了把分片逻辑压进小向量。
SPLIT = 256


def split(pts_us: int, seq: int, nal: bytes):
    return cshr.split_frame(pts_us, seq, nal, max_frag=SPLIT)


def build_cases() -> list:
    cases = []

    # 1. 干净流：IDR 拆多片 + 两个 P 帧
    frags = []
    frags += split(0, 0, SPS + PPS + idr(1200))
    frags += split(33_333, 1, pframe(600))
    frags += split(66_666, 2, pframe(500))
    cases.append(run("clean", frags))

    # 2. 挖掉中间一片：有序模式下 index 跳号，应立刻判死并请求 IDR
    frags = split(0, 0, SPS + PPS + idr(1200))
    assert len(frags) >= 3, len(frags)
    del frags[1]
    cases.append(run("missing_frag_ordered", frags, ordered=True))

    # 3. 同一个缺片场景，容乱序模式下要等到换帧才判死
    frags = split(0, 0, SPS + PPS + idr(1200))
    del frags[1]
    cases.append(run("missing_frag_tolerant", frags, ordered=False))

    # 4. 首帧就是 P：解不出来，应请求 IDR；下一帧 IDR 恢复
    frags = split(0, 0, pframe(600))
    frags += split(33_333, 1, SPS + PPS + idr(900))
    frags += split(66_666, 2, pframe(600))
    cases.append(run("p_before_idr", frags))

    # 5. seq 跳号：整帧 P 丢了，必须靠 frameSeq 不连续发现
    frags = split(0, 0, SPS + PPS + idr(800))
    frags += split(33_333, 1, pframe(600))
    # seq 2 整帧缺失
    frags += split(99_999, 3, pframe(600))
    frags += split(133_332, 4, SPS + PPS + idr(800))
    frags += split(166_665, 5, pframe(600))
    cases.append(run("lost_whole_frame", frags))

    # 6. 重复片：收齐后重发第一片
    frags = split(0, 0, SPS + PPS + idr(800))
    frags += [frags[0]]
    cases.append(run("dup_frag", frags))

    # 7. 非法分片：同帧号但 fragCount 变了
    frags = split(0, 0, SPS + PPS + idr(800))
    bad = cshr.pack_video_frame(0, 0, len(frags), len(frags) + 1,
                                b"\x00\x00\x00\x01\x41" + b"\xCC" * 10)
    cases.append(run("fragcount_changed", frags[:1] + [bad]))

    # 8. 超大分片：超过 60 KiB 上限
    big = b"\x00\x00\x00\x01\x41" + b"\x00" * (cshr.MAX_FRAG + 8)
    over = cshr._FRAME.pack(0, 0, 0, 2, len(big)) + big
    cases.append(run("oversize_frag", [over]))

    return cases


def build_proto_cases() -> dict:
    """协议载荷的往返向量，顺带验 Kotlin 的字节序。"""
    cfg = cshr.pack_video_config(1920, 1080, 6_000_000, 30, 30)
    inp = cshr.pack_input(cshr.ACT_MOVE, 2, 32768, 65535)

    # CSD 提取：从 SPS 起、到第一个非参数集（这里是 IDR）为止
    sample = SPS + PPS + idr(120)
    csd = cshr.extract_csd(sample)

    # 切片：采集端切、平板端拼，两端必须切得一模一样
    split_frags = cshr.split_frame(12_345, 9, SPS + PPS + idr(1000), max_frag=SPLIT)

    return {
        "videoConfig": dict(
            hex=cfg.hex(),
            width=1920, height=1080, bitrate=6_000_000, fps=30,
            gopFrames=30, codec=cshr.CODEC_H264, profile=cshr.PROFILE_BASELINE,
        ),
        "input": dict(
            hex=inp.hex(),
            action=cshr.ACT_MOVE, pointerId=2, x=32768, y=65535, keyCode=0,
        ),
        "keyframeReq": dict(hex=cshr.pack_keyframe_req(7).hex(), requestSeq=7),
        "csd": dict(
            inputHex=sample.hex(),
            expectHex=csd.hex(),
            expectSha256=hashlib.sha256(csd).hexdigest(),
            expectLen=len(csd),
        ),
        "split": dict(
            ptsUs=12_345,
            frameSeq=9,
            maxFrag=SPLIT,
            nalHex=(SPS + PPS + idr(1000)).hex(),
            fragHex=[f.hex() for f in split_frags],
            fragSha256=[hashlib.sha256(f).hexdigest() for f in split_frags],
        ),
        "maxFrag": cshr.MAX_FRAG,
        "frameHeaderSize": cshr._FRAME.size,
        "inputSize": cshr._INPUT.size,
        "configSize": cshr._CFG.size,
        "envelope": build_envelope_case(),
    }


def build_envelope_case() -> dict:
    """帧信封：magic / 版本 / 类型 / flags / seq / length 的字节序。"""
    payload = b"\xde\xad\xbe\xef"
    raw = cf.encode(cf.VIDEO_FRAME, 7, payload, flags=1)
    parsed = cf.decode(raw)
    return dict(
        hex=raw.hex(),
        type=parsed.type,
        seq=parsed.seq,
        flags=parsed.flags,
        version=parsed.version,
        payloadHex=parsed.payload.hex(),
        headerSize=cf.HEADER_SIZE,
        maxPayload=cf.MAX_PAYLOAD,
        magicHex=cf.MAGIC.hex(),
        typeNames={
            "VIDEO_CONFIG": cf.VIDEO_CONFIG,
            "VIDEO_FRAME": cf.VIDEO_FRAME,
            "INPUT": cf.INPUT,
            "KEYFRAME_REQ": cf.KEYFRAME_REQ,
            "HEARTBEAT": cf.HEARTBEAT,
            "HEARTBEAT_ACK": cf.HEARTBEAT_ACK,
            "HELLO": cf.HELLO,
            "HELLO_ACK": cf.HELLO_ACK,
            "ERROR": cf.ERROR,
        },
    )


def main() -> int:
    doc = {
        "version": 1,
        "note": "由 tools/display-check/make_vectors.py 生成，勿手改",
        "proto": build_proto_cases(),
        "cases": build_cases(),
    }
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, indent=1, sort_keys=True)

    size = os.path.getsize(OUT)
    print(f"写出 {OUT}  ({size/1024:.1f} KiB)")
    for c in doc["cases"]:
        print(f"  {c['name']:<24} steps={len(c['steps']):>3} "
              f"framesOk={c['expectStats']['framesOk']:>2} "
              f"keyReqs={c['expectStats']['keyframeReqs']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
