#!/usr/bin/env python3
"""传输层单元测试。

    python -m unittest test_transport -v

覆盖：帧信封、截断读、重放拒绝、加解密往返、双方密钥一致、握手消息。
"""

from __future__ import annotations

import socket
import struct
import threading
import time
import unittest

from cshr import crypto, frame, handshake, link, reconnect


class TestFrame(unittest.TestCase):
    def test_roundtrip(self):
        raw = frame.encode(frame.HELLO, 7, b"payload")
        self.assertEqual(len(raw), frame.HEADER_SIZE + 7)
        f = frame.decode(raw)
        self.assertEqual(f.type, frame.HELLO)
        self.assertEqual(f.seq, 7)
        self.assertEqual(f.payload, b"payload")

    def test_header_is_16_bytes_little_endian(self):
        raw = frame.encode(frame.DATA, 0x01020304, b"x")
        self.assertEqual(len(raw), 17)
        self.assertEqual(raw[:4], b"CSHR")
        self.assertEqual(raw[8:12], b"\x04\x03\x02\x01")   # seq 小端

    def test_bad_magic(self):
        raw = b"XXXX" + frame.encode(frame.DATA, 1, b"")[4:]
        with self.assertRaises(frame.ProtocolError):
            frame.decode(raw)

    def test_truncated_payload(self):
        raw = frame.encode(frame.DATA, 1, b"0123456789")
        with self.assertRaises(frame.ProtocolError):
            frame.decode(raw[:-3])

    def test_oversize_rejected(self):
        with self.assertRaises(frame.ProtocolError):
            frame.encode(frame.DATA, 1, b"0" * (frame.MAX_PAYLOAD + 1))

    def test_empty_payload(self):
        f = frame.decode(frame.encode(frame.HEARTBEAT, 1))
        self.assertEqual(f.payload, b"")


class TestRecvExact(unittest.TestCase):
    def test_partial_reads(self):
        a, b = socket.socketpair()
        try:
            def drip():
                for byte in b"0123456789":
                    a.send(bytes([byte]))
                    time.sleep(0.001)
            t = threading.Thread(target=drip, daemon=True)
            t.start()
            got = frame.recv_exact(b, 10)
            self.assertEqual(got, b"0123456789")
        finally:
            a.close()
            b.close()

    def test_closed_peer_raises(self):
        a, b = socket.socketpair()
        a.close()
        try:
            with self.assertRaises(ConnectionError):
                frame.recv_exact(b, 4)
        finally:
            b.close()


class TestCrypto(unittest.TestCase):
    def setUp(self):
        self.pa = crypto.new_keypair()
        self.pb = crypto.new_keypair()
        self.pub_a = crypto.public_bytes(self.pa)
        self.pub_b = crypto.public_bytes(self.pb)

    def test_pub_is_65_bytes_uncompressed(self):
        self.assertEqual(len(self.pub_a), 65)
        self.assertEqual(self.pub_a[0], 0x04)

    def test_ecdh_agrees_both_sides(self):
        s1 = crypto.ecdh(self.pa, self.pub_b)
        s2 = crypto.ecdh(self.pb, self.pub_a)
        self.assertEqual(s1, s2)
        self.assertEqual(len(s1), 32)

    def test_session_keys_identical(self):
        na, nb = crypto.random_nonce(16), crypto.random_nonce(16)
        salt = na + nb
        k1 = crypto.make_session_keys(crypto.ecdh(self.pa, self.pub_b), salt)
        k2 = crypto.make_session_keys(crypto.ecdh(self.pb, self.pub_a), salt)
        for key in ("master", "auth", "c2s", "s2c"):
            self.assertEqual(k1[key], k2[key], key)

    def test_key_differs_on_other_salt(self):
        s = crypto.ecdh(self.pa, self.pub_b)
        k1 = crypto.make_session_keys(s, b"\x00" * 32)
        k2 = crypto.make_session_keys(s, b"\x01" * 32)
        self.assertNotEqual(k1["master"], k2["master"])

    def test_pin_proof_matches(self):
        keys = crypto.make_session_keys(crypto.ecdh(self.pa, self.pub_b), b"\x11" * 32)
        p1 = crypto.pin_proof(keys["auth"], "123456")
        p2 = crypto.pin_proof(keys["auth"], "123456")
        p3 = crypto.pin_proof(keys["auth"], "654321")
        self.assertTrue(crypto.pins_match(p1, p2))
        self.assertFalse(crypto.pins_match(p1, p3))

    def test_aead_roundtrip_and_tamper(self):
        keys = crypto.make_session_keys(crypto.ecdh(self.pa, self.pub_b), b"\x22" * 32)
        tx = crypto.Aead(keys["c2s"], b"\x00\x00\x00\x01")
        rx = crypto.Aead(keys["c2s"], b"\x00\x00\x00\x01")
        aad = crypto.Session.frame_aad(1, frame.DATA)
        ct = tx.seal(b"hello", aad)
        self.assertEqual(rx.open(ct, aad), b"hello")

        tx2 = crypto.Aead(keys["c2s"], b"\x00\x00\x00\x01")
        ct2 = tx2.seal(b"hello", aad)
        with self.assertRaises(Exception):
            rx.open(ct2, crypto.Session.frame_aad(2, frame.DATA))  # AAD 不符

    def test_nonce_counter_changes(self):
        keys = crypto.make_session_keys(b"\x33" * 32, b"\x44" * 32)
        a = crypto.Aead(keys["c2s"], b"\x00\x00\x00\x01")
        self.assertNotEqual(a._nonce(), a._nonce())


class TestHandshake(unittest.TestCase):
    def test_hello_roundtrip(self):
        raw = handshake.build_hello("TB375FC", frame.CAP_SMS | frame.CAP_DATA)
        h = handshake.parse_hello(raw)
        self.assertEqual(h["name"], "TB375FC")
        self.assertEqual(h["caps"] & frame.CAP_SMS, frame.CAP_SMS)
        self.assertEqual(h["proto"], handshake.PROTO)
        self.assertEqual(len(h["nonce"]), 16)

    def test_hello_rejects_truncation(self):
        raw = handshake.build_hello("abc", 0)
        with self.assertRaises(handshake.HandshakeError):
            handshake.parse_hello(raw[:10])

    def test_pair_req_resp(self):
        priv = crypto.new_keypair()
        pub = crypto.public_bytes(priv)
        na = crypto.random_nonce(16)

        req = handshake.parse_pair_req(handshake.build_pair_req(na, pub, True))
        self.assertTrue(req["hasPin"])
        self.assertEqual(req["pubA"], pub)

        nb = crypto.random_nonce(16)
        resp = handshake.parse_pair_resp(
            handshake.build_pair_resp(True, nb, pub, b"\xAA" * 32))
        self.assertTrue(resp["ok"])
        self.assertEqual(resp["pinProof"], b"\xAA" * 32)

    def test_version_mismatch_rejected(self):
        with self.assertRaises(handshake.HandshakeError):
            handshake.check_proto(0x00020000)


class TestLink(unittest.TestCase):
    def _pair(self, encrypt: bool = False):
        a, b = socket.socketpair()
        if encrypt:
            pa, pb = crypto.new_keypair(), crypto.new_keypair()
            na, nb = crypto.random_nonce(16), crypto.random_nonce(16)
            keys = crypto.make_session_keys(
                crypto.ecdh(pa, crypto.public_bytes(pb)), na + nb)
            sa = crypto.Session(keys, is_client=True)
            sb = crypto.Session(keys, is_client=False)
        else:
            sa = sb = None

        got_a, got_b = [], []
        la = link.Link(a, session=sa, on_message=lambda t, p: got_a.append((t, p)),
                       name="a", heartbeat_interval=0.2).start()
        lb = link.Link(b, session=sb, on_message=lambda t, p: got_b.append((t, p)),
                       name="b", heartbeat_interval=0.2).start()
        return la, lb, got_a, got_b

    def test_message_passes(self):
        la, lb, ga, gb = self._pair()
        try:
            self.assertTrue(la.send(frame.DATA, b"hello"))
            deadline = time.monotonic() + 2
            while not gb and time.monotonic() < deadline:
                time.sleep(0.005)
            self.assertEqual(gb, [(frame.DATA, b"hello")])
        finally:
            la.close()
            lb.close()

    def test_encrypted_message_passes(self):
        la, lb, ga, gb = self._pair(encrypt=True)
        try:
            self.assertTrue(la.send(frame.DATA, b"secret"))
            deadline = time.monotonic() + 2
            while not gb and time.monotonic() < deadline:
                time.sleep(0.005)
            self.assertEqual(gb, [(frame.DATA, b"secret")])
            self.assertEqual(la.stats.decrypt_fail, 0)
        finally:
            la.close()
            lb.close()

    def test_heartbeat_keeps_alive(self):
        la, lb, ga, gb = self._pair()
        try:
            time.sleep(0.9)          # 4 个心跳周期
            self.assertTrue(la.alive)
            self.assertTrue(lb.alive)
            self.assertGreater(la.stats.heartbeats + lb.stats.heartbeats, 0)
        finally:
            la.close()
            lb.close()

    def test_peer_close_detected(self):
        la, lb, ga, gb = self._pair()
        tour = time.monotonic() + 2
        la.close("主动断开")
        while lb.alive and time.monotonic() < tour:
            time.sleep(0.01)
        self.assertFalse(lb.alive)
        lb.close()

    def test_replay_rejected(self):
        """手工灌一个重复 seq 的帧，接收侧应记重放并丢弃。"""
        a, b = socket.socketpair()
        got = []
        lb = link.Link(b, on_message=lambda t, p: got.append(p), name="b",
                       heartbeat_interval=60).start()
        try:
            a.sendall(frame.encode(frame.DATA, 5, b"first"))
            a.sendall(frame.encode(frame.DATA, 5, b"again"))   # 同一个 seq
            deadline = time.monotonic() + 2
            while len(got) < 1 and time.monotonic() < deadline:
                time.sleep(0.005)
            time.sleep(0.1)
            self.assertEqual(got, [b"first"])
            self.assertEqual(lb.stats.replayed, 1)
        finally:
            lb.close()
            a.close()


class TestBackoff(unittest.TestCase):
    def test_sequence_doubles_then_caps(self):
        b = reconnect.Backoff(base=1.0, cap=30.0, factor=2.0, jitter=0.0)
        seq = [b.next() for _ in range(7)]
        self.assertEqual(seq, [1.0, 2.0, 4.0, 8.0, 16.0, 30.0, 30.0])

    def test_jitter_stays_within_bounds(self):
        b = reconnect.Backoff(base=1.0, cap=30.0, factor=2.0, jitter=0.25)
        for _ in range(20):
            d = b.next()
            self.assertGreater(d, 0)
            self.assertLessEqual(d, 30.0)

    def test_reset_restarts_from_base(self):
        b = reconnect.Backoff(base=2.0, jitter=0.0)
        b.next(); b.next()
        self.assertEqual(b.attempts, 2)
        b.reset()
        self.assertEqual(b.next(), 2.0)

    def test_jitter_can_be_negative_but_never_zero(self):
        b = reconnect.Backoff(base=1.0, cap=30.0, jitter=0.9)
        for _ in range(50):
            self.assertGreater(b.next(), 0.049)


class TestReconnect(unittest.TestCase):
    def test_client_runner_reconnects_after_drop(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", 0))
        srv.listen(4)
        srv.settimeout(0.2)
        port = srv.getsockname()[1]
        accepted = {"n": 0}

        def server_loop():
            while accepted["n"] < 4:
                try:
                    c, _ = srv.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                accepted["n"] += 1
                # 主动断开，逼客户端重连
                time.sleep(0.05)
                c.close()

        th = threading.Thread(target=server_loop, daemon=True)
        th.start()

        def dial(sock):
            return link.Link(sock, name="t", heartbeat_interval=0.2).start()

        runner = reconnect.ClientRunner(
            "127.0.0.1", port, dial=dial,
            backoff=reconnect.Backoff(base=0.05, cap=0.2, jitter=0.0),
            connect_timeout=1.0,
        ).start()
        try:
            deadline = time.monotonic() + 5
            while runner.reconnects < 2 and time.monotonic() < deadline:
                time.sleep(0.02)
            self.assertGreaterEqual(runner.reconnects, 2,
                                    "客户端在反复断开的情况下没能持续重连")
        finally:
            runner.stop()
            srv.close()

    def test_runner_stops_cleanly(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", 0))
        srv.listen(1)
        port = srv.getsockname()[1]

        runner = reconnect.ClientRunner(
            "127.0.0.1", port,
            dial=lambda s: link.Link(s, name="t", heartbeat_interval=0.2).start(),
            backoff=reconnect.Backoff(base=0.05, jitter=0.0),
        ).start()
        time.sleep(0.2)
        runner.stop()
        self.assertFalse(runner.alive)
        srv.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
