# 02 · 协议

版本：v0.1（草案，P0 阶段定稿前可改）

## 1. 帧结构

所有消息共用一个信封，载荷独立：

```
偏移  长度  字段        说明
0     4    magic       0x43 0x53 0x48 0x52  ("CSHR")
4     1    version     协议版本，当前 0x01
5     1    type        消息类型（见 §2）
6     2    flags       保留，当前 0
8     4    seq         包序号，单调递增，用于防重放与去重
12    4    length      载荷长度（不含头），最大 1 MiB
16    N    payload     载荷（加密后）
```

- 多字节字段一律**小端**
- 加密模式下 `payload` 为 `AES-256-GCM(明文) + 16 字节 tag`，`length` 含 tag
- 未加密仅存在于配对阶段

## 2. 消息类型

| 值 | 名称 | 方向 | 说明 |
|---|---|---|---|
| `0x01` | `HELLO` | 双向 | 握手，交换能力位与设备信息 |
| `0x02` | `HELLO_ACK` | 双向 | 握手应答 |
| `0x03` | `PAIR_REQ` | 平板→手机 | 请求配对，含平板公钥 |
| `0x04` | `PAIR_RESP` | 手机→平板 | 配对结果，含手机公钥 + PIN 校验标签 |
| `0x10` | `RIL_REQ` | 平板→手机 | RIL 请求 |
| `0x11` | `RIL_RESP` | 手机→平板 | RIL 响应 |
| `0x12` | `RIL_IND` | 手机→平板 | RIL 主动上报（新短信、来电、信号变化） |
| `0x20` | `DATA` | 双向 | 隧道数据包 |
| `0x21` | `AUDIO` | 双向 | 通话音频帧（L3） |
| `0x30` | `HEARTBEAT` | 双向 | 心跳 |
| `0x31` | `HEARTBEAT_ACK` | 双向 | 心跳应答 |
| `0x7F` | `ERROR` | 双向 | 协议级错误 |

## 3. 握手

```
平板                                         手机
  │  HELLO {proto, device, caps, nonce}  →   │
  │  ←  HELLO_ACK {proto, device, caps, nonce}
  │  双方校验 proto 兼容、nonce 非重放
```

`caps` 位图：

| bit | 能力 |
|---|---|
| 0 | SMS |
| 1 | DATA |
| 2 | VOICE |
| 3 | APDU 转发 |
| 4 | 多卡 |

握手失败 → 断开，5s 后重试，最多 3 次。

## 4. 配对

首次连接必须配对，之后用持久会话密钥。

```
平板                                          手机
  │  PAIR_REQ {pub_A, pin_proof}            →  │
  │                                            │  用户确认 PIN
  │  ←  PAIR_RESP {pub_B, ok, pin_proof}       │
  │  双方计算 K = ECDH(pub_A, pub_B)           │
  │  会话密钥 = HKDF(K, salt=nonce_A||nonce_B)  │
```

- 曲线：P-256（BoringSSL 内置）
- PIN 由手机侧生成 6 位数字并显示
- `pin_proof = HMAC(K, PIN)`，双方互验
- 配对成功后密钥存 `/data/local/androidshare/session.key`（权限 0600）

## 5. RIL 透传

### 5.1 请求

```
RIL_REQ payload:
  4B  serial           RIL 请求序号（与 HAL 侧一致）
  4B  requestCode      RIL_REQUEST_* 常量
  4B  slotId           目标 slot
  N   parcelBytes      原始 Parcel 字节流（不含长度前缀）
```

### 5.2 响应

```
RIL_RESP payload:
  4B  serial
  4B  errorCode        RIL_E_* （0 = 成功）
  4B  reserved
  N   parcelBytes      响应 Parcel 字节流
```

### 5.3 主动上报

```
RIL_IND payload:
  4B  indicationCode   RIL_UNSOL_* 常量
  4B  reserved
  N   parcelBytes
```

**关键约束**：`parcelBytes` 必须原样透传，不做字段级解析。这样平板侧不需要理解 RIL 语义，手机侧只需要按 `requestCode` 分发。

## 6. 数据隧道

`DATA` 载荷即原始 IP 包，不做额外封装。MTU 由 `setupDataCall` 协商（默认 1400）。

## 7. 心跳与超时

| 项 | 值 |
|---|---|
| 心跳间隔 | 5 s |
| 判死阈值 | 3 次未应答（15 s） |
| 重连退避 | 1s / 2s / 4s / 8s / 最大 30s |
| 单帧超时 | 10 s |

## 8. 错误码

| 值 | 含义 |
|---|---|
| `0x01` | 协议版本不兼容 |
| `0x02` | 未配对 |
| `0x03` | 解密失败 |
| `0x04` | 序号重放 |
| `0x05` | 载荷过大 |
| `0x06` | 不支持的能力 |
| `0x07` | 手机侧内部错误 |

## 9. 待定项

- [ ] `HELLO` 是否携带设备型号（隐私考量）
- [ ] 多平板连同一手机时的会话隔离
- [ ] 音频编码格式（PCM 裸流 vs Opus）
- [ ] 是否需要前向保密（每次重连换密钥）
