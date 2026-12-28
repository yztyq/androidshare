# 11 · 会话层认证

通信共享、投屏、网络共享都跑在同一条 CSHR 链路上。链路层只有 WPA2 口令，
所以"连得上"就等于"是自己人"——而那个口令是写死在公开仓库里的。这一层补的
是链路上第一个问题的答案：**你知不知道自己人该知道的秘密**。

## 一、为什么不能只靠链路层

| 层 | 之前的状态 | 缺口 |
|---|---|---|
| Wi-Fi 接入 | WPA2 口令固定 `AndroidShare#2026` | 口令在开源仓库里，任何人可读 |
| 客户端识别 | ARP 自动学 MAC，先连先信任 | 先到先得，不验证身份 |
| 转发控制 | iptables 只放行白名单 MAC | 只保证"能上网"，不保证"是谁" |

会话层认证要保证的是：**没有 PSK 的连接，一个业务帧都进不来。**

## 二、协议流程

两端各有 16 字节 nonce，随 HELLO 一起发出。角色由谁拨号决定：

- **客户端（CLIENT）**：主动连人的那端，手机侧的 `CshrLink`
- **服务端（SERVER）**：等人连的那端，平板侧的 `CshrServer`

```
客户端                                    服务端
  |── HELLO(proto, nonceC, caps|CAP_AUTH) ──→|
  |←─ HELLO(proto, nonceS, caps|CAP_AUTH) ───|
  |                                          |
  |  proofC = HMAC(PSK, "AS-AUTH-1" ‖ 'C'    |
  |          ‖ nonceC ‖ nonceS ‖ nameC ‖ nameS)
  |                                          |
  |── PAIR_REQ(proofC) ─────────────────────→|  验 proofC
  |                                          |  sessionKey = HMAC(PSK,"AS-SESSION-1"‖nonceC‖nonceS)
  |                                          |  proofS = HMAC(PSK,"AS-AUTH-1"‖'S'‖nonceS‖nonceC‖nameS‖nameC)
  |←───────────────────── PAIR_RESP(proofS) ─|
  |  验 proofS                               |
  |  sessionKey（与对端同一个值）              |
  |                                          |
  |════ 双方 established，业务帧开始带 MAC ═══|
```

## 三、几个刻意的设计

**proof 绑定四个东西**：双方 nonce、双方设备名、角色字节。少任何一项都能被攻击：

- 少了角色字节 → 把客户端交出的 proof 原样回给客户端当"服务端 proof"就能过（反射）
- 少了 nonce → 上一轮的 proof 可以重放
- 少了设备名 → 两台设备互换身份无法察觉

`Auth.proof()` 的参数以 **签名方 / 验证方** 命名，不以本地 / 对端命名。
验证方重算时"签名方"是对方，用 local/peer 命名极易写反，而写反的表现是
"两端各自自洽、就是互验不过"，日志里只有一个"认证失败"。

**密钥来源**：`Pairing.psk()` 由热点口令经 PBKDF2-HMAC-SHA256（固定盐、
12 万次迭代）派生，按口令缓存。口令取自设置里的 `apPassphrase`，所以改了
热点口令，认证密钥跟着变，两端都得改。将来换随机口令或配对码，只改
`Pairing` 的口令来源，协议不用动。

**口令必须在 Application 里注入，不能在 Activity 里**。这是实测踩到的：
最初把 `Pairing.use(apPassphrase)` 放在 `HomeActivity.onCreate`，用
`am start` 直接拉起 `ReceiverActivity` 时 HomeActivity 根本没跑，平板仍用默认
口令，而手机侧用的是用户改过的值——但那次两端口令恰好"一个默认一个默认"，
于是认证堂而皇之通过了，看起来一切正常。换成真的错误口令后才暴露。

危险的不只是测试方式：系统恢复 Activity、通知栏入口、崩溃后重启、以及
`ScreenCaptureService` 从 `onStartCommand` 自启，都不经过 HomeActivity。
所以注入点放在 `ShareApp.onCreate`（进程初始化一次，任何入口绕不过去）。

**协商而非强制**：`HELLO` 的 caps 最高位（`Auth.CAP_AUTH`）声明支持认证。
PSK 为空或对端不支持时按明文继续，不会把没升级的一端直接踢死。

**握手期间缓冲业务帧**：认证完成前，上层很可能已经在 `send`（投屏、通话都在
`onConnected` 里抢着发）。这些帧进 `pending` 队列，认证完成后再统一放行，
所以上层不必等 `onAuthenticated()` 才开工。心跳与配对帧不受缓冲，直接下发——
心跳必须照发，否则握手期间就先被判死了。

**MAC 渐进启用**：两端切换时刻不可能绝对同时。先到 established 的一端先发带
MAC 的帧；接收端在收到第一个合法 MAC 帧之前**容忍**无 MAC 帧（只是短暂的
"对端还没切过来"），收到合法 MAC 后就锁死，之后再来无 MAC 帧按降级攻击断开。

## 四、帧完整性

established 之后，发送方在每个帧的 payload 尾部追加 16 字节
`HMAC-SHA256(sessionKey, "AS-FRAME-1" ‖ type ‖ flags ‖ seq ‖ payload)` 的截断，
并在帧头 flags 置 `FLAG_MAC`（bit0）。

接收方：

1. 见 `FLAG_MAC` → 去尾 16 字节、重算比对，不符发 `ERROR(E_DECRYPT)` 并断开
2. 已强制之后收到无 MAC 帧 → 按降级攻击断开
3. `seq` 必须严格递增，回退即视为重放，发 `ERROR(E_REPLAY)` 并断开

改任何一个字节（类型、标志、序号、载荷）MAC 都对不上。

## 五、测过什么

`core/kotlin` 单测 `AuthTest`，18 例，合计 80 例 0 失败：

- PSK 派生确定性、不同口令派生不同值
- 两端互验通过
- **反射攻击**（拿客户端 proof 当服务端 proof）被拒
- 错 PSK 被拒
- 重放上一轮 proof（nonce 变了）被拒
- 名字顺序写反、nonce 顺序写反都被拒
- 两端 sessionKey 一致；换 nonce 后不一致
- 帧 MAC：载荷篡改、seq 篡改、类型篡改、错会话密钥全部被拒
- `CAP_AUTH` 与既有能力位不冲突

### 真机双端（红魔 NX809J ↔ 平板 TB375FC，软 AP：平板 172.16.242.159）

三组对照，同一对设备同一网络，只改口令：

| 场景 | 平板日志 | 结果 |
|---|---|---|
| 两端同口令 | `客户端接入` → 互发 HELLO → `等待对端 PAIR_REQ` → **`客户端认证通过，已回 PAIR_RESP`** → **`会话可用（已派生会话密钥），放行缓冲帧`** → `VIDEO_CONFIG 868x1920 6000kbps 30fps` → `SIM 就绪` | 通。连接到会话可用 20ms（PSK 缓存命中），随后 4 秒出 102KB ≈ 1.6Mbps，帧 MAC 未误杀，重传 +1 |
| 平板改错口令 | 每次重连都 `客户端 proof 校验失败` → `连接关闭：客户端认证失败` → `客户端断开` | **被拒，且没有降级成明文**。业务帧一个没进来，连 VIDEO_CONFIG 都没有 |
| 平板恢复默认口令 | 认证通过、会话可用、VIDEO_CONFIG / SIM / 信号 / 通话全部恢复 | 通 |

第二组同时验证了 pending 缓冲的必要性：`onClientConnected` 里抢着发的 `SYNC`
（reqId 1→13 递增）在认证完成前全在缓冲里，认证一失败就被丢弃，不会漏到对端。

"连接稳定 = 认证通过"这种推断不成立——认证未完成时连接同样稳定，只是业务帧
全堵在 pending。判认证要看日志里的 `客户端认证通过` / `会话可用`。

## 六、没做 / 已知限制

- **不防主动中继**：不知道 PSK 的攻击者也能把两端的 proof 原样双向转发
  （relay）。防这个需要 ECDH 绑定信道，当前威胁模型是同一 Wi-Fi 下的旁观者
  与蹭网者，中继需要主动双向代理，成本高于收益。
- **协商可被降级**：`caps` 不带 `CAP_AUTH` 就按明文走，这是为了兼容没升级的
  对端。能改双方报文的中间人，也能把认证位抹掉。威胁模型里没有 MITM，
  但如果哪天要防，做法是"设了口令就强制认证、不吃协商"，代价是老版本连不上。
- **不加密**：只做认证与完整性。`sessionKey` 已经派生好，加密是下一步。
- **口令仍是公开的**：PSK 派生自仓库里的固定口令，所以这一层目前只挡住
  "不知道口令的人"。口令随机化之后，它才成为真正的门槛。
