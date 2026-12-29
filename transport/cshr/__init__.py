"""CSHR 传输层。

协议定义见 docs/02-protocol.md。这一层负责：帧信封、配对与会话密钥、
TCP 链路的收发与心跳。不负责 RIL 语义、不负责投屏编解码——它只搬字节。

模块划分：
    frame      帧头与消息类型
    crypto     ECDH / HKDF / AES-GCM
    handshake  HELLO / PAIR_REQ / PAIR_RESP
    link       一条连接的三线程收发
"""

from . import crypto, frame, handshake, link

__all__ = ["frame", "crypto", "handshake", "link"]
__version__ = "0.1.0"
