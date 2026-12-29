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
| `0x40` | `VIDEO_CONFIG` | 双向 | 投屏参数协商 |
| `0x41` | `VIDEO_FRAME` | 手机→平板 | 编码帧分片 |
| `0x42` | `INPUT` | 平板→手机 | 触摸 / 按键 / 滚轮回流 |
| `0x43` | `KEYFRAME_REQ` | 平板→手机 | 请求立即出 IDR |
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
- `pin_proof = HMAC(auth_key, PIN)`，其中
  `auth_key = HKDF(K, salt=nonce_A||nonce_B, info="androidshare/v1/pin-proof")`
- 双方互验 `pin_proof`，不一致即断开
- 配对成功后密钥存 `/data/local/androidshare/session.key`（权限 0600）

会话密钥的实际派生（`transport/cshr/crypto.py` 已实现）：

```
master  = HKDF(K, salt, info="androidshare/v1/session")
k_c2s   = HKDF(master, salt, info="androidshare/v1/c2s")
k_s2c   = HKDF(master, salt, info="androidshare/v1/s2c")
```

**为什么不是 `HMAC(K, PIN)`**：ECDH 的原始输出不是均匀分布的密钥材料，直接当
HMAC 的 key 不规范。过一遍 HKDF 代价为零，且能把 `pin_proof` 与帧加密密钥
彻底分开——否则 PIN 证明用的密钥和加密用的密钥同源，泄漏面变大。

两个方向各用一把密钥，AES-GCM 的 nonce 前缀就无需再按方向区分；前缀若按
发送/接收区分，同一把密钥在两端会算出不同 nonce，密文直接解不开。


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

## 6. 载荷格式

### 6.1 数据隧道

`DATA` 载荷即原始 IP 包，不做额外封装。MTU 由 `setupDataCall` 协商（默认 1400）。

### 6.2 视频通道

`VIDEO_CONFIG`（协商，两端各发一次，取交集）：

```
偏移  长度  字段        说明
0     4    width       编码宽
4     4    height      编码高
8     4    bitrate     目标码率 bps
12    4    fps         帧率
16    4    gopFrames   I 帧间隔（帧数）
20    1    codec       0x01 = H.264，0x02 = H.265
21    1    profile     0x42 = baseline，0x4D = main，0x64 = high
22    2    reserved
```

`VIDEO_FRAME`（手机→平板，一帧拆多片）：

```
偏移  长度  字段        说明
0     8    ptsUs       采集时间戳（微秒，单调）
8     4    frameSeq    帧序号，单调递增
12    4    fragIndex   本帧分片下标，从 0 开始
16    4    fragCount   本帧总分片数
20    4    fragLen     本分片字节数
24    N    nalBytes    Annex-B 字节流片段
```

约束：

- 单片载荷 ≤ **60 KiB**，避免大包堵塞同一 TCP 连接上的信令
- **一帧必须收齐全部分片才送解码器**，`fragIndex` 不连续即整帧丢弃
- `fragIndex == 0` 的片必须以 SPS/PPS（或 IDR）开始，解码器可直接从这一帧起播
- 丢帧后平板侧发 `KEYFRAME_REQ`，手机侧立即编一个 IDR，不等待下一个 GOP

`KEYFRAME_REQ` 载荷 4 字节：`requestSeq`（用于去重，避免连续丢帧时反复请求）。

### 6.3 输入回流

`INPUT`（平板→手机）：

```
偏移  长度  字段        说明
0     1    action      0x01 DOWN / 0x02 UP / 0x03 MOVE / 0x04 CANCEL / 0x10 KEY
1     1    pointerId    多指时区分
2     2    reserved
4     4    x           归一化 0～65535（非像素，跨分辨率不失效）
8     4    y           归一化 0～65535
12    4    keyCode     action = KEY 时有效，其余填 0
16    4    reserved
```

归一化坐标而不是像素：平板渲染尺寸与手机采集尺寸往往不同，像素坐标需要两端各算一次缩放，归一化后手机侧只除一次。

手机侧注入需要 `INJECT_EVENTS`（`signature|privileged`，priv-app 可拿），见 `07-display-share.md`。


## 7. 心跳与超时

| 项 | 值 |
|---|---|
| 心跳间隔 | **1.5 s** |
| 判死阈值 | **2 次未应答（3 s）** |
| 重连退避 | 1s / 2s / 4s / 8s / 16s / 封顶 30s，带 ±25% 抖动 |
| 单帧超时 | 10 s |

心跳取 1.5 s 而不是 5 s，原因是 `04-roadmap.md` P0 的验收项里写着「断网
5 s 内恢复」：检测要 3 s，加首档退避 1 s，再算上建连与握手，整条链约 4 s。
按 5 s 间隔 + 3 次判死就是 15 s 检测，那条验收永远过不了。

心跳帧只有 16 字节头、无载荷，1.5 s 一次的带宽与唤醒开销可以忽略。接收侧
收到**任何**帧都会刷新活跃时间，所以有正常流量时不会误判。

抖动的作用：多台设备同时发现手机重启时，不加抖动会在同一秒集中重连。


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
