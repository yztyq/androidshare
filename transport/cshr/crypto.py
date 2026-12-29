"""配对与会话密钥，对应 docs/02-protocol.md §4。

曲线 P-256，密钥协商 ECDH，会话密钥经 HKDF 派生，帧载荷用 AES-256-GCM。
Android 端用 BoringSSL（`KeyAgreement` / `AES/GCM/NoPadding`），算法标准，
可以用这里当一致性基准对拍。
"""

from __future__ import annotations

import hmac
import os
import struct

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

CURVE = ec.SECP256R1()
PUB_SIZE = 65                     # 未压缩点：0x04 + 32 + 32
SESSION_KEY_SIZE = 32
TAG_SIZE = 16

HKDF_INFO_SESSION = b"androidshare/v1/session"
HKDF_INFO_PIN = b"androidshare/v1/pin-proof"
HKDF_INFO_C2S = b"androidshare/v1/c2s"
HKDF_INFO_S2C = b"androidshare/v1/s2c"


def new_keypair():
    return ec.generate_private_key(CURVE)


def public_bytes(priv) -> bytes:
    return priv.public_key().public_bytes(
        serialization.Encoding.X962,
        serialization.PublicFormat.UncompressedPoint,
    )


def ecdh(priv, peer_pub: bytes) -> bytes:
    if len(peer_pub) != PUB_SIZE:
        raise ValueError(f"公钥应是 {PUB_SIZE} 字节，实为 {len(peer_pub)}")
    peer = ec.EllipticCurvePublicKey.from_encoded_point(CURVE, peer_pub)
    return priv.exchange(ec.ECDH(), peer)


def hkdf(secret: bytes, salt: bytes, info: bytes, length: int = SESSION_KEY_SIZE) -> bytes:
    return HKDF(
        algorithm=hashes.SHA256(),
        length=length,
        salt=salt,
        info=info,
    ).derive(secret)


def pin_proof(auth_key: bytes, pin: str) -> bytes:
    """PIN 校验标签。

    协议原文写的是 HMAC(K, PIN)，实现里改成 HMAC(HKDF(K), PIN)：
    ECDH 输出不是均匀分布的密钥材料，直接拿来当 HMAC 的 key 不规范。
    HKDF 一次即可归一到均匀分布，代价为零。
    """
    return hmac.new(auth_key, pin.encode("utf-8"), "sha256").digest()


def pins_match(a: bytes, b: bytes) -> bool:
    return hmac.compare_digest(a, b)


def make_session_keys(secret: bytes, salt: bytes) -> dict:
    """由 ECDH 共享密钥派生出双向密钥 + PIN 校验密钥。"""
    master = hkdf(secret, salt, HKDF_INFO_SESSION)
    auth = hkdf(secret, salt, HKDF_INFO_PIN, 32)
    k_c2s = hkdf(master, salt, HKDF_INFO_C2S)
    k_s2c = hkdf(master, salt, HKDF_INFO_S2C)
    return dict(master=master, auth=auth, c2s=k_c2s, s2c=k_s2c)


class Aead:
    """AES-256-GCM，计数器 nonce。

    nonce = 4 字节方向前缀 + 8 字节计数器（大端）。计数器必须严格单调，
    两个方向各用一个 Aead 实例、各带各的前缀，避免 nonce 复用。
    """

    def __init__(self, key: bytes, prefix: bytes):
        if len(key) != SESSION_KEY_SIZE:
            raise ValueError("密钥长度必须是 32 字节")
        if len(prefix) != 4:
            raise ValueError("方向前缀必须是 4 字节")
        self._gcm = AESGCM(key)
        self._prefix = prefix
        self._ctr = 0

    def _nonce(self) -> bytes:
        self._ctr += 1
        if self._ctr >= (1 << 64):
            raise OverflowError("nonce 计数器耗尽，必须重新协商密钥")
        return self._prefix + self._ctr.to_bytes(8, "big")

    def seal(self, plaintext: bytes, aad: bytes = b"") -> bytes:
        return self._gcm.encrypt(self._nonce(), plaintext, aad)

    def open(self, ciphertext: bytes, aad: bytes = b"") -> bytes:
        return self._gcm.decrypt(self._nonce(), ciphertext, aad)


class Session:
    """一个方向的会话：tx 加密发出，rx 解密收到。

    nonce 前缀必须两边一致——方向隔离已经由「两个方向两把密钥」完成，
    前缀再按发送/接收区分会让同一把密钥在两端算出不同的 nonce，
    密文直接解不开。所以这里固定全零前缀，只留参数化的余地给多会话场景。
    """

    NONCE_SLOT = b"\x00\x00\x00\x00"

    def __init__(self, keys: dict, is_client: bool):
        k_send = keys["c2s"] if is_client else keys["s2c"]
        k_recv = keys["s2c"] if is_client else keys["c2s"]
        self.tx = Aead(k_send, self.NONCE_SLOT)
        self.rx = Aead(k_recv, self.NONCE_SLOT)
        self.auth = keys["auth"]

    @staticmethod
    def frame_aad(seq: int, typ: int) -> bytes:
        """把帧头里能被篡改的字段绑进 AAD，密文改了会解不开。"""
        return struct.pack("<IB", seq, typ)


def random_nonce(n: int = 16) -> bytes:
    return os.urandom(n)
