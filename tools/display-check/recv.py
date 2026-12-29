#!/usr/bin/env python3
"""PC 端接收器：收手机采集端发来的 CSHR 视频流，实时统计，可选存盘。

用途是在**平板还没适配**的时候先验证手机侧的采集 + 编码 + 分片 + 传输。
它做四件事：

  1. 读 CSHR 帧信封（复用 transport/cshr/frame.py，不另写一套）
  2. 把 VIDEO_FRAME 载荷喂给 display-check 的 FrameAssembler，报重组质量
  3. 需要时回发 KEYFRAME_REQ，验证「丢片 → 请求 IDR → 恢复」这条路径
  4. --dump 把收到的分片存成容器，之后可以用 replay.py 回放验证

    python recv.py                       # 监听 0.0.0.0:7301
    python recv.py --seconds 30
    python recv.py --dump live.cshr      # 存盘后：python replay.py live.cshr
"""

from __future__ import annotations

import argparse
import importlib.util
import os
import socket
import struct
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
sys.path.insert(0, HERE)

import cshr                                  # noqa: E402  display-check 的载荷编解码
from assembler import FrameAssembler         # noqa: E402

# 容器格式与 make_sample.write_container 一致：[4B 大端长度][载荷]
HDR = struct.Struct(">I")


def load_frame_module():
    """按路径加载 transport/cshr/frame.py。

    不能 `import cshr.frame`：display-check 自己的 cshr.py 和 transport 的 cshr
    包重名，往 sys.path 里塞路径会打到错的那一个。
    """
    p = os.path.join(ROOT, "transport", "cshr", "frame.py")
    if not os.path.exists(p):
        sys.exit(f"找不到 {p}")
    spec = importlib.util.spec_from_file_location("csframe", p)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


cf = load_frame_module()


class Receiver:
    def __init__(self, dump_path: str | None = None):
        self.dump = open(dump_path, "wb") if dump_path else None
        self.asm: FrameAssembler | None = None
        self.codec = cshr.CODEC_H264

        self.frames = 0            # 重组成功的帧
        self.frags = 0             # 收到的分片
        self.bytes = 0             # 收到的 VIDEO_FRAME 载荷字节
        self.key_reqs = 0
        self.conn: socket.socket | None = None
        self.out_seq = 0
        self.device = "?"
        self.config: dict | None = None

        self.t0 = time.monotonic()
        self.last_report = self.t0
        self.last_frames = 0
        self.last_bytes = 0

    # ---------------------------------------------------------------- 发送

    def send(self, mtype: int, payload: bytes = b"") -> None:
        c = self.conn
        if c is None:
            return
        try:
            c.sendall(cf.encode(mtype, self.out_seq, payload))
            self.out_seq += 1
        except OSError:
            pass

    # ---------------------------------------------------------------- 收帧

    def handle(self, f) -> None:
        t = f.type

        if t == cf.VIDEO_FRAME:
            self.frags += 1
            self.bytes += len(f.payload)
            if self.dump:
                self.dump.write(HDR.pack(len(f.payload)))
                self.dump.write(f.payload)
            if self.asm is None:
                self.asm = FrameAssembler(codec=self.codec)
            frame, keyreq = self.asm.push(f.payload)
            if keyreq is not None:
                self.key_reqs += 1
                self.send(cf.KEYFRAME_REQ, keyreq)
            if frame is not None:
                self.frames += 1

        elif t == cf.VIDEO_CONFIG:
            self.config = cshr.unpack_video_config(f.payload)
            self.codec = self.config.get("codec", cshr.CODEC_H264)
            self.asm = FrameAssembler(codec=self.codec)
            print(f"\n[配置] {self.config['width']}x{self.config['height']} "
                  f"{self.config['bitrate'] // 1000}kbps {self.config['fps']}fps "
                  f"gop={self.config['gopFrames']} codec=0x{self.codec:02X}")

        elif t == cf.HELLO:
            try:
                caps = int.from_bytes(f.payload[20:24], "little")
                nlen = int.from_bytes(f.payload[24:26], "little")
                name = f.payload[26:26 + nlen].decode("utf-8", "replace")
                self.device = name
                print(f"[设备] {name}  caps=0x{caps:02X}")
            except Exception as e:
                print(f"[设备] HELLO 解析失败：{e}")

        elif t == cf.HEARTBEAT:
            self.send(cf.HEARTBEAT_ACK)

        elif t == cf.HEARTBEAT_ACK:
            pass

        elif t == cf.KEYFRAME_REQ:
            self.send(cf.KEYFRAME_REQ, f.payload)   # 转给采集端，让它插 IDR

        elif t == cf.ERROR:
            code = f.payload[0] if f.payload else -1
            msg = f.payload[1:].decode("utf-8", "replace")
            print(f"\n[对端报错] code={code} {msg}")

        else:
            print(f"\n[{cf.type_name(t)}] {len(f.payload)} 字节")

    # ---------------------------------------------------------------- 统计

    def report(self, force: bool = False) -> None:
        now = time.monotonic()
        if not force and now - self.last_report < 2.0:
            return
        dt = max(now - self.last_report, 1e-6)
        df = self.frames - self.last_frames
        db = self.bytes - self.last_bytes
        self.last_report = now
        self.last_frames = self.frames
        self.last_bytes = self.bytes

        line = (f"[{now - self.t0:6.1f}s] {self.device}  "
                f"帧 {self.frames} ({df / dt:5.1f} fps)  "
                f"{db * 8 / dt / 1e6:5.2f} Mbps  分片 {self.frags}")
        st = self.asm.stats if self.asm else None
        if st:
            line += (f"  ok={st.frames_ok} 缺片={st.frags_gap} "
                     f"丢帧={st.frames_lost} 丢弃={st.frames_dropped_incomplete}")
        line += f"  IDR请求={self.key_reqs}"
        print(line)

    def reset_stream(self) -> None:
        """换了连接就重来一遍重组器，统计累计不动（要看全局）。"""
        self.asm = None

    def close(self) -> None:
        if self.dump:
            self.dump.close()
            self.dump = None


def serve(host: str, port: int, seconds: float | None, dump: str | None) -> int:
    r = Receiver(dump)
    started = time.monotonic()

    def timed_out() -> bool:
        return seconds is not None and time.monotonic() - started > seconds

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, port))
    srv.listen(1)
    srv.settimeout(1.0)

    print(f"监听 {host}:{port}，等手机连进来…（Ctrl-C 退出）")

    done = False
    try:
        while not done:
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                if timed_out():
                    print("\n到达时限，退出")
                    break
                continue

            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            r.conn = conn
            r.reset_stream()
            r.t0 = time.monotonic()
            r.last_report = r.t0
            r.last_frames = r.frames
            r.last_bytes = r.bytes
            print(f"\n已连接 {addr[0]}:{addr[1]}")

            try:
                while True:
                    f = cf.read_frame(conn)
                    r.handle(f)
                    r.report()
                    if timed_out():
                        print("\n到达时限，退出")
                        done = True
                        break
            except (ConnectionError, EOFError, OSError) as e:
                print(f"\n连接断开：{e}")
            finally:
                r.report(force=True)
                try:
                    conn.close()
                except OSError:
                    pass
                r.conn = None

            if not done and not timed_out():
                print("等待重连…")
    except KeyboardInterrupt:
        print("\n收到 Ctrl-C")
    finally:
        srv.close()
        r.close()

    print(f"\n汇总：{r.device}  重组 {r.frames} 帧 / {r.frags} 分片 / "
          f"{r.bytes / 1024 / 1024:.1f} MiB  IDR 请求 {r.key_reqs}")
    if dump:
        print(f"分片已存 {dump}，可用：python replay.py {dump}")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description="CSHR 视频流接收器（PC 侧验证用）")
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=7301)
    ap.add_argument("--seconds", type=float, default=None, help="跑够这么久就退出")
    ap.add_argument("--dump", default=None, help="把分片存成容器，供 replay.py 回放")
    a = ap.parse_args()
    return serve(a.host, a.port, a.seconds, a.dump)


if __name__ == "__main__":
    sys.exit(main())
