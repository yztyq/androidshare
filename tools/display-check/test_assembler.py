#!/usr/bin/env python3
"""分片重组器的单元测试。

    python -m unittest test_assembler -v
"""

from __future__ import annotations

import unittest

import cshr
from assembler import FrameAssembler
from make_sample import nal


def idr_frame(seq: int, pts: int = 0) -> bytes:
    return nal("sps", 60) + nal("pps", 20) + nal("idr", 140_000)


def p_frame(seq: int, size: int = 9_000) -> bytes:
    return nal("p", size)


class TestAssembler(unittest.TestCase):
    def setUp(self):
        self.asm = FrameAssembler()

    def feed_all(self, frags):
        frames, reqs = [], []
        for f in frags:
            fr, kr = self.asm.push(f)
            if fr is not None:
                frames.append(fr)
            if kr is not None:
                reqs.append(kr)
        return frames, reqs

    def test_clean_stream_all_frames(self):
        frags = []
        for seq in range(10):
            payload = idr_frame(seq) if seq % 5 == 0 else p_frame(seq)
            frags += cshr.split_frame(seq * 33333, seq, payload)
        frames, reqs = self.feed_all(frags)
        self.assertEqual(len(frames), 10)
        self.assertEqual(reqs, [])
        self.assertEqual([f.frame_seq for f in frames], list(range(10)))
        self.assertTrue(frames[0].is_entry)

    def test_idr_splits_into_multiple_frags(self):
        frags = cshr.split_frame(0, 0, idr_frame(0))
        self.assertGreater(len(frags), 1)
        h = cshr.unpack_video_frame(frags[0])
        self.assertEqual(h["fragCount"], len(frags))
        self.assertEqual(h["fragIndex"], 0)
        for f in frags:
            self.assertLessEqual(cshr.unpack_video_frame(f)["fragLen"], cshr.MAX_FRAG)

    def test_missing_frag_drops_whole_frame(self):
        payload = idr_frame(0)
        frags = cshr.split_frame(0, 0, payload)
        self.assertGreaterEqual(len(frags), 3)
        del frags[1]                      # 挖掉中间一片
        frames, reqs = self.feed_all(frags)
        self.assertEqual(frames, [])
        self.assertGreaterEqual(self.asm.stats.frames_dropped_incomplete, 1)
        self.assertEqual(len(reqs), 1)

    def test_reorder_within_frame_is_ok(self):
        payload = idr_frame(0)
        frags = list(reversed(cshr.split_frame(0, 0, payload)))
        asm = FrameAssembler(ordered=False)
        frames, reqs = [], []
        for f in frags:
            fr, kr = asm.push(f)
            if fr is not None:
                frames.append(fr)
            if kr is not None:
                reqs.append(kr)
        self.assertEqual(len(frames), 1)
        self.assertEqual(reqs, [])
        # 逆序拼回去必须还是原来的字节流
        self.assertEqual(frames[0].nal, payload)

    def test_ordered_gap_fails_fast(self):
        frags = cshr.split_frame(0, 0, idr_frame(0))
        del frags[1]
        asm = FrameAssembler(ordered=True)
        frames, reqs = [], []
        for f in frags:
            fr, kr = asm.push(f)
            if fr is not None:
                frames.append(fr)
            if kr is not None:
                reqs.append(kr)
        self.assertEqual(frames, [])
        self.assertEqual(asm.stats.frags_gap, 1)
        self.assertEqual(len(reqs), 1)

    def test_late_frag_of_old_frame_ignored(self):
        f0 = cshr.split_frame(0, 0, idr_frame(0))
        f1 = cshr.split_frame(33333, 1, p_frame(1))
        frames, _ = self.feed_all(f0 + f1)
        self.assertEqual(len(frames), 2)
        # 现在再补一个 seq=0 的残片
        fr, kr = self.asm.push(f0[1])
        self.assertIsNone(fr)
        self.assertIsNone(kr)
        self.assertEqual(self.asm.stats.frags_late, 1)

    def test_dup_frag_ignored(self):
        frags = cshr.split_frame(0, 0, idr_frame(0))
        frames, _ = self.feed_all(frags + [frags[0]])
        self.assertEqual(len(frames), 1)
        self.assertEqual(self.asm.stats.frags_dup, 1)

    def test_p_frame_before_idr_requests_keyframe(self):
        frames, reqs = self.feed_all(cshr.split_frame(0, 0, p_frame(0)))
        self.assertEqual(frames, [])
        self.assertEqual(len(reqs), 1)
        self.assertEqual(cshr.unpack_keyframe_req(reqs[0]), 1)

    def test_keyframe_req_not_repeated_after_recovery(self):
        frags = []
        frags += cshr.split_frame(0, 0, p_frame(0))          # 无入口，触发一次
        frags += cshr.split_frame(33333, 1, idr_frame(1))    # IDR 恢复
        frags += cshr.split_frame(66666, 2, p_frame(2))
        frames, reqs = self.feed_all(frags)
        self.assertEqual(len(reqs), 1)
        self.assertEqual([f.frame_seq for f in frames], [1, 2])

    def test_bad_fragcount_change(self):
        f0 = cshr.split_frame(0, 0, idr_frame(0))
        fr, kr = self.asm.push(f0[0])          # 先建立 fragCount 基准
        self.assertIsNone(fr)
        self.assertIsNone(kr)
        bad = cshr.pack_video_frame(0, 0, len(f0), len(f0) + 1, b"\x00\x00\x00\x01\x41")
        fr, kr = self.asm.push(bad)
        self.assertIsNone(fr)
        self.assertIsNotNone(kr)
        self.assertEqual(self.asm.stats.frags_bad, 1)

    def test_oversize_frag_rejected(self):
        big = b"\x00\x00\x00\x01\x41" + b"\x00" * (cshr.MAX_FRAG + 1)
        payload = cshr._FRAME.pack(0, 0, 0, 2, len(big)) + big
        fr, kr = self.asm.push(payload)
        self.assertIsNone(fr)
        self.assertIsNone(kr)
        self.assertEqual(self.asm.stats.frags_bad, 1)

    def test_flush_abandons_pending(self):
        frags = cshr.split_frame(0, 0, idr_frame(0))
        self.feed_all(frags[:1])
        self.assertIsNotNone(self.asm.flush())


class TestProto(unittest.TestCase):
    def test_config_size_and_roundtrip(self):
        b = cshr.pack_video_config(1920, 1080, 6_000_000, 30, 30)
        self.assertEqual(len(b), 24)
        c = cshr.unpack_video_config(b)
        self.assertEqual(c["width"], 1920)
        self.assertEqual(c["codec"], cshr.CODEC_H264)

    def test_negotiate_takes_min(self):
        a = dict(width=1920, height=1080, bitrate=6_000_000, fps=30,
                 gopFrames=30, codec=cshr.CODEC_H264, profile=cshr.PROFILE_BASELINE)
        b = dict(width=1280, height=720, bitrate=3_000_000, fps=60,
                 gopFrames=60, codec=cshr.CODEC_H265, profile=cshr.PROFILE_MAIN)
        n = cshr.negotiate_config(a, b)
        self.assertEqual((n["width"], n["height"]), (1280, 720))
        self.assertEqual(n["fps"], 30)
        self.assertEqual(n["codec"], cshr.CODEC_H264)

    def test_input_roundtrip(self):
        b = cshr.pack_input(cshr.ACT_MOVE, 1, 32768, 65535)
        self.assertEqual(len(b), 20)
        u = cshr.unpack_input(b)
        self.assertEqual((u["action"], u["pointerId"], u["x"], u["y"]),
                         (cshr.ACT_MOVE, 1, 32768, 65535))

    def test_input_rejects_out_of_range(self):
        with self.assertRaises(ValueError):
            cshr.pack_input(cshr.ACT_DOWN, 0, 70000, 0)

    def test_is_idr_start(self):
        self.assertTrue(cshr.is_idr_start(idr_frame(0)))
        self.assertFalse(cshr.is_idr_start(p_frame(0)))


if __name__ == "__main__":
    unittest.main(verbosity=2)
