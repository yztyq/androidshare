# transport · 传输层

协议见 [docs/02-protocol.md](../docs/02-protocol.md)。这一层只搬字节：帧信封、配对与会话密钥、TCP 收发与心跳。**不**理解 RIL 语义，**不**做投屏编解码。

## 这是什么，不是什么

这里是一份**可执行的协议参考实现**，用途有三个：

1. **协议基准**：Android 侧（Kotlin / C++）照这份对齐，行为不一致就以这里的 24 个用例为准
2. **对拍工具**：真机两端连不上时，拿 PC 上的 daemon 冒充一端，快速定位是协议问题还是实现问题
3. **P0 验收**：`bench.py` 直接给出「1000 包零丢失、延迟 <30ms」的实测数据

它**不是**最终要装到平板上的东西——Android 上没有 Python 运行时。最终实现是 Kotlin（平板 App 内）与 C++（daemon / HAL 侧）。

## 目录

```
transport/
├── cshr/
│   ├── frame.py       帧信封（16 字节头）+ 消息类型 + 错误码
│   ├── crypto.py      ECDH P-256 / HKDF / AES-256-GCM / Session
│   ├── handshake.py   HELLO / PAIR_REQ / PAIR_RESP
│   ├── link.py        一条连接的三线程收发
│   └── reconnect.py   退避策略 + 持续拨号 + 持续受理
├── daemon.py          可跑的两侧 daemon（--listen / --connect，自动重连）
├── bench.py           P0 验收：吞吐与往返延迟
├── chaos.py           P0 验收：断网恢复时间（可黑洞代理）
└── test_transport.py  30 个用例
```

## 跑起来

```bash
cd transport

# 单元测试
python -m unittest test_transport -v

# P0 验收：吞吐与延迟（明文 / 加密各一轮，窗口 32）
python bench.py
python bench.py --n 3000 --size 1436     # MTU 尺寸

# P0 验收：断网恢复（黑洞代理模拟 Wi-Fi 掉线）
python chaos.py
python chaos.py --rounds 5 --encrypt

# 起真 daemon，两端互连（默认断线自动重连）
python daemon.py --listen 0.0.0.0:7801 --pin 123456
python daemon.py --connect 127.0.0.1:7801 --pin 123456

# 不配对不加密，只调协议
python daemon.py --listen 0.0.0.0:7801 --plain
```

依赖：Python 3.10+、`cryptography`（配对与加密需要）。

## 实测结果

本机 loopback，窗口 32：

| 场景 | 包数 × 包长 | 丢失 | RTT p50 | RTT p95 | 吞吐 |
|---|---|---|---|---|---|
| 明文 | 1000 × 1024B | 0 | 1.35 ms | 8.90 ms | 11.9 MiB/s |
| 加密 | 1000 × 1024B | 0 | 2.11 ms | 2.95 ms | 12.6 MiB/s |
| 明文 | 3000 × 1436B | 0 | 1.53 ms | 12.88 ms | 13.6 MiB/s |
| 加密 | 3000 × 1436B | 0 | 2.07 ms | 2.94 ms | 16.8 MiB/s |

断网恢复（经黑洞代理，模拟无 FIN 的链路中断）：

| 模式 | 轮数 | 平均 | 最差 |
|---|---|---|---|
| 明文 | 3 | 2.96 s | 3.66 s |
| 加密 | 3 | 2.93 s | 3.65 s |

**这些数字只证明协议与实现自身没有浪费**，不代表真实 Wi-Fi 的端到端延迟——两端在同一台机器上，走的是 loopback。真机链路要两端对接才测得出来，那时会多出 Wi-Fi 往返与手机侧调度。

加密相对明文的增量在 p50 上约 0.5～0.7 ms/包，AES-256-GCM 的开销就是这个量级，可以接受。

## 断网恢复怎么测的

不是「关掉 socket 看多久重连」——关 socket 会发 FIN，两端立刻就知道了，那测的是 TCP 感知，不是心跳判死。真实 Wi-Fi 掉线不会发任何 FIN，两端 socket 都安静地阻塞着。

所以 `chaos.py` 里插了一个**可以黑洞的 TCP 代理**：静默期照常收数据但不转发，两端都察觉不到链路没了，只有心跳能发现。

链路组成：`client → proxy → server`。黑洞时把当前这批隧道标记为丢弃，**新**连接不受影响，所以重连一次就能恢复。

这个测法暴露了一个实现细节：心跳线程原来每 1.5 s 才检查一次，判死最多晚 1.5 s 触发（`idle 3.0` 恰好不满足 `> 3.0`，要等下一轮 4.5 s），加上退避就超过 5 s 验收线。改成固定 0.2 s 检查周期后，判死落在 3.2 s 内。

## 三个设计点

**1. 接收侧只认递增的 seq。**
`seq <= last_seq` 一律判重放并丢弃。TCP 保证有序，所以「不递增」只可能是重放或对端实现有 bug，两种情况都该丢。

**2. 帧头绑进 AAD。**
加密时 `aad = seq(4) + type(1)`。攻击者改帧头里的 type 或 seq，密文就解不开；改 length 会在读帧阶段就被上限检查挡掉。

**3. nonce 前缀两方向相同。**
方向隔离靠「两个方向两把密钥」（`c2s` / `s2c` 分别 HKDF 派生），不靠 nonce 前缀。前缀若按发送/接收区分，同一把密钥在两端会算出不同的 nonce，密文直接解不开——这个坑在单元测试 `test_encrypted_message_passes` 第一版里就踩到了。

## 关于延迟测量

`bench.py` 默认用**窗口限流**（在途 ≤32 个）。如果一次把 1000 个包全塞进队列，量到的是排队时间：实测 p95 会从 8.9 ms 涨到 48 ms，那是队列深度，不是往返延迟。

要测吞吐用 `--pipeline`，报告里会标注「延迟数字含排队时间」。

## 还没做

| 项 | 说明 |
|---|---|
| 持久会话密钥 | 配对结果应存 `/data/local/androidshare/session.key`（0600）。现在每次重连都要重新配一次（用同一 PIN，无需用户干预） |
| 多平板会话隔离 | 协议 §9 的待定项，现在一个 server 只服务一个 client |
| `DATA` 载荷的 MTU 分片 | 现在 `DATA` 里放整包 IP，超过 MTU 由内核或上层处理，协议未定义分片 |
| 网络状态回调 | Android 上 `ConnectivityManager` 能在 Wi-Fi 断开瞬间就通知，比等心跳快得多；PC 侧没有对应机制，只能靠心跳 |
| Android 实现 | 见 `core/kotlin/`，那部分还没编译验证 |
