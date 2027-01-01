# 04 · 路线图

每个阶段独立可验收。**没通过验收不进下一阶段。**

---

## P-1 · 空壳试验（1–2 天）

**目标**：证明目标平板的原厂 radio 栈可以安全 disable。

这是整个项目的**生死闸**：如果 disable 后系统卡在开机，纯开源方案在设备上就不成立。

### 步骤

1. 记录当前 radio 相关进程与 init 入口（见 `03-device-matrix.md` §4.1）
2. 用 Magisk overlay 把对应 `.rc` 置空，逐个 disable
3. 每次只改一个，重启验证
4. 全部 disable 后，不装任何自写 HAL，观察

### 验收

- [ ] 系统能正常进桌面
- [ ] 状态栏无异常（无 SIM 图标或显示「无 SIM」，可接受）
- [ ] `settings` / 系统 App 不崩溃
- [ ] 开关机 3 次稳定

### 失败处理

| 现象 | 处理 |
|---|---|
| 卡开机动画 | 恢复原厂 rc，回退 |
| 进桌面但 system_server 反复重启 | 说明有硬依赖，需找出依赖方 |
| `com.android.phone` 崩溃但系统可用 | 可接受，后续由自写 HAL 接管 |

**若彻底不可 disable → 改路线**：保留原厂栈，评估「写 `IRadioConfig` 代理」的可行性（成本翻倍，见 `01-architecture.md` §2）。

---

## P0 · 两端通道（2 天）

**目标**：任意两台设备之间能稳定收发字节。

### 步骤

1. 实现 `core` 的帧编解码（C++ + Kotlin 各一份，格式见 `02-protocol.md`）
2. 实现 `transport` 的 TCP 收发
3. 实现 mDNS 发现（`NsdManager`）
4. 写 `tools/probe` 压测工具

### 验收

- [x] 1000 个 1 KiB 包零丢失 — 实测 1000/1000，见 `transport/README.md`
- [x] 同机回环往返延迟 < 30 ms — p95 8.90 ms（明文）/ 2.95 ms（加密）
- [x] 断网重连 5 s 内恢复 — 经黑洞代理实测 2.96 s 平均 / 3.66 s 最差
- [ ] 同 Wi-Fi 下往返延迟 < 30 ms — 需两端真机对接才测得出来
- [ ] 两端帧编解码互通（交叉测试） — Python 侧已就绪，Kotlin 侧未编译

> 状态补充（2026-12-28）：`transport/` 已完成 Python 参考实现并通过 30 个用例，
> 前两项与断网恢复在 loopback 上达标。**loopback 数字不代表真实 Wi-Fi**，只证明
> 协议与实现自身没有浪费；真机链路的延迟会多出 Wi-Fi 往返与手机侧调度。
>
> 断网恢复的测法要点：模拟不能靠「关 socket」——那会发 FIN，两端立刻知道，
> 测的是 TCP 感知而非心跳判死。`chaos.py` 用可黑洞的 TCP 代理，静默期照收不转发。

---

## P1 · 平板侧假 SIM 独立跑通（1 周）★

**目标**：不连手机，让平板自己「看起来有卡」。

> **2027-01-01 补充**：本节接口粒度写的是 HIDL。目标平板是 Android 17/18 的 ColorOS 移植线，radio 已经是 **AIDL**（`android.hardware.radio.*`），HIDL 骨架只能当结构参考，不能直接搬。AIDL 版的分层、必报字段清单（按"真/假/缺"三态）、验收顺序与和 OPPO 通信共享的互斥切换，见 [`13-remote-sim.md`](13-remote-sim.md)。

**这是项目最关键的一步。** 过了这关，后面全是体力活。

### 步骤

1. 移植 `hal/template-hidl` 到 `hal/mtk-hidl`
2. 后端全部返回固定值（不联网）
3. 写 `devices/tb375fc/sepolicy/`
4. 写 `devices/tb375fc/init/` 的 `.rc`
5. 打包 Magisk 模块，刷入

### 验收

```bash
# SIM 状态
adb shell dumpsys telephony.registry | grep -i "mSimState"
# 期望 READY（不是 UNKNOWN / ABSENT）

# IMSI
adb shell service call iphonesubinfo 7
# 期望返回固定假 IMSI（如 460001234567890）

# slot 数量
adb shell dumpsys telephony.registry | grep "mPhoneCount"
# 期望 1
```

- [ ] 三项全过
- [ ] 重启 3 次状态稳定
- [ ] 拔掉网络不影响 SIM 状态（因为后端是本地固定值）

### 风险

| 风险 | 应对 |
|---|---|
| HAL 起不来（SELinux 拒绝） | `dmesg | grep avc` 逐条补规则 |
| `UiccController` 不认假 SIM | 检查 `CardStatus.applications[]` 是否含 `APPTYPE_USIM` |
| APDU 响应不对 | 参考 `modem_simulator` 的响应器逐条对 |
| 卡开机 | HAL 必须能失败降级，不允许阻塞 `Phone` 初始化 |

---

## P2 · 接上手机真实信息（3–4 天）

**目标**：平板显示的 IMSI / ICCID 变成手机的真实值。

### 步骤

1. `getImsiForApp` / `getIccCardStatus` / `getIccId` 改成走协议
2. 手机侧 `ComHost` 实现这三个查询
3. APDU 先本地假响应，暂不转发

### 验收

- [ ] 平板 `service call iphonesubinfo 7` 返回手机真实 IMSI
- [ ] 断开手机后，平板回落到假值（降级不崩）
- [ ] 重连后自动恢复真实值

---

## P3 · 短信双向（L1，1 周）★

**目标**：平板的系统短信 App 能发能收。

### 步骤

1. 平板侧 `sendSms` → 协议
2. 手机侧收 `RIL_REQ.SEND_SMS` → `SmsManager.sendTextMessage`
3. 手机侧监听 `SMS_DELIVER_ACTION` → `RIL_IND`
4. 平板侧把 `RIL_IND` 回灌给 HAL

### 验收

- [ ] 平板发一条，手机运营商侧能收到
- [ ] 手机收到一条，平板 3 s 内弹通知
- [ ] 平板短信 App 里能看到对话历史
- [ ] 双卡时能选卡（`subId` 正确）
- [ ] 长短信（>70 字）能拼

### 坑

| 坑 | 处理 |
|---|---|
| SMSC 必须手机侧下发 | 平板侧不能自己拼短信中心号码 |
| 长短信分片 | `SmsMessage.createFromPdu` 拼接 |
| 短信 App 不认虚拟 sub | 检查 `dumpsys` 里 sub 是否 READY |

---

## P4 · 数据共享（L2，1 周）

**目标**：平板用手机流量上网。

### 步骤

1. 手机侧起 `tun0` + NAT
2. 平板侧起 `tun0` + `tidtx`
3. HAL 的 `setupDataCall` 返回 `ifname=tun0`
4. 挂默认路由 watchdog

### 验收

```bash
ping -c 3 223.5.5.5                          # 通
dumpsys connectivity | grep -E "MOBILE.*VALIDATED"   # 系统认了
ip route get 1.1.1.1                        # 走 tun0
```

- [ ] 三项全过
- [ ] 状态栏显示运营商名 + 信号
- [ ] 应用能正常访问 HTTPS

### 坑

见 `docs/05-dataplane.md`（待写），核心是：`ifname` 必须真实存在、MTU 1400、`ip route` 会被 netd 覆盖。

---

## P5 · 通话（L3，2–3 周，可选）

**目标**：能拨号、能接听、能听见声音。

### 分两步

**第一步：只做信令**（1 周）

- `dial` / `acceptCall` / `hangup` 转发
- 验收：能拨通，对方能听到铃声，但**无声音**

**第二步：音频**（1–2 周）

- `AudioRecord` + `AudioTrack`
- 编码：先裸 PCM，再考虑 Opus

### 已知风险

- `VOICE_CALL` 音频源多数机型不出数据 → 需回退 `MIC` 源
- 回退 `MIC` 要自己做 AEC，否则回声严重
- `TelecomService` 状态竞争（手机侧自己的电话 App 可能同时在工作）

**结论**：L3 不承诺，做到哪算哪。

---

## 总工期

| 阶段 | 工期 | 累计 |
|---|---|---|
| P-1 | 1–2 天 | 2 天 |
| P0 | 2 天 | 4 天 |
| P1 | 1 周 | 1.5 周 |
| P2 | 3–4 天 | 2 周 |
| **P3（L1 完成）** | **1 周** | **3 周** |
| **P4（L2 完成）** | **1 周** | **4 周** |
| P5（L3，可选） | 2–3 周 | 6–7 周 |

**3 周出 L1，4 周出 L1+L2。** 这是合理预期。

---

## 里程碑

| 里程碑 | 含义 |
|---|---|
| **M0** | P-1 通过 → 方案在该设备上成立 |
| **M1** | P1 通过 → HAL 能跑 → 项目最难的关过了 |
| **M2** | P3 通过 → 第一个真正能用的功能 |
| **M3** | P4 通过 → 达到「日常可用」 |
