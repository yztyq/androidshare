# 03 · 设备准入

判断一台设备能不能做、要做多久。分角色看。

---

## 1. 平板侧

### 1.1 硬门槛（不满足即淘汰）

| 条件 | 为什么 | 不满足 |
|---|---|---|
| **能 root / 能改 vendor 分区** | 写 radio HAL、改 SELinux | ❌ 完全做不了 |
| **有 recovery 或 fastboot** | HAL 挂了要能救 | ❌ 风险不可控 |
| **能 disable 原厂 radio 服务** | 否则 `IRadioConfig` 冲突 | ❌ 做不了 |
| **`/dev/net/tun` 存在** | L2 数据共享 | ⚠️ 只能做 L1 |

### 1.2 加分项（决定工期）

| 条件 | 影响 |
|---|---|
| 无物理基带（WiFi-only） | 基线工期 |
| 有基带但可安全屏蔽 | +1 周，风险高 |
| radio HAL 为 HIDL | 基线 |
| radio HAL 为 AIDL | +4 周（要重写 HAL） |
| Android 10–13 | 最舒服 |
| Android 14+ | AIDL，最麻烦 |

### 1.3 分档

| 档 | 特征 | L1 工期 |
|---|---|---|
| **A** | 无基带 + HIDL + 可 root + 有 recovery | 2–3 周 |
| **B** | 无基带 + AIDL + 可 root | 6–8 周 |
| **C** | 有基带但可屏蔽 + 可 root | 4–6 周 |
| **D** | 不能 root | ❌ 不可行 |

---

## 2. 手机侧

### 2.1 硬门槛

| 条件 | 说明 |
|---|---|
| Android 8+（API 26+） | 低版本 API 不全 |
| 有可用 SIM 卡 | 它就是要共享真实卡 |
| 能安装 App | 宿主本体是 App |

### 2.2 加分项

| 条件 | 影响 |
|---|---|
| 可 root / 有 Magisk | 能装 priv-app、能建 tun0 |
| 能装 priv-app | 免授权拿 `READ_PRIVILEGED_PHONE_STATE` |
| 单卡 | 简单 |
| 双卡 | 要处理 `subId` 路由 |

### 2.3 分档

| 档 | 特征 | 能力上限 |
|---|---|---|
| **A** | 可 root + priv-app | 完整（L1/L2/L3） |
| **B** | 仅普通 App 权限 | L1 短信（无 APDU、无数据） |
| **C** | Android 7 及以下 | ❌ 不可行 |

---

## 3. 组合矩阵

| 平板档 | 手机档 | 结果 | 总工期 |
|---|---|---|---|
| A | A | **完整** | 2–3 周 |
| A | B | L1 可用（短信），L2 做不了 | 1–2 周 |
| B | A | 完整 | 6–8 周 |
| C | A | 完整但风险高 | 4–6 周 |
| D | 任意 | ❌ 不可行 | — |

---

## 4. 自查脚本

`tools/device-check.sh` 会跑下面这些检查并输出分档结论。

### 4.1 平板侧

```bash
# ① 有没有真基带 / 几个 Phone
adb shell dumpsys telephony.registry | grep -E "mPhoneCount|mSimState"

# ② radio HAL 形态
adb shell grep -A4 "android.hardware.radio" /vendor/etc/vintf/manifest.xml 2>/dev/null | head -20
adb shell ls /vendor/bin/hw/ | grep -i radio

# ③ 能不能建 tun
adb shell ls -l /dev/net/tun

# ④ 有没有 recovery / fastboot
adb reboot recovery   # 手动确认

# ⑤ 现在跑着哪些 radio 服务（要 disable 的对象）
adb shell ps -A | grep -iE "radio|rild|modem"
adb shell ls /vendor/etc/init/ | grep -iE "radio|ril"
```

### 4.2 手机侧

```bash
# ① API 级别
adb shell getprop ro.build.version.sdk

# ② 卡状态
adb shell dumpsys telephony.registry | grep -E "mPhoneCount|mSimState"

# ③ root 状态
adb shell su -c id 2>/dev/null || echo "no root"

# ④ 能否装 priv-app（需 root）
adb shell ls /system/priv-app | head -5
```

---

## 5. 判读表

| 现象 | 结论 |
|---|---|
| `mPhoneCount=0`，无 `gsm.sim.state` | 无基带 → **A/B 档候选** |
| `mPhoneCount=1` 或 `2`，`gsm.sim.state` 有值 | 有基带 → C 档（要屏蔽） |
| manifest 里 `format="aidl"` | AIDL → B 档（多 4 周） |
| manifest 里 `android.hardware.radio@1.` | HIDL → A 档 |
| `/dev/net/tun` 不存在 | 只能 L1 |
| `adb reboot recovery` 进不去 | 降级为「不建议」 |
| 手机 `su` 不可用 | 手机侧降为 B 档 |

---

## 6. 已评估设备

| 设备 | 角色 | SoC | HAL | 基带 | 档位 |
|---|---|---|---|---|---|
| 联想小新 Pad TB375FC | 平板 | MT6897 | HIDL 1.5 | 无 | **A** |
| 红魔 11 Pro+ NX809J | 手机 | 骁龙 8 Elite | AIDL v4 | 有（宿主需要） | **A**（手机侧） |

> 红魔的 AIDL 对「手机侧」不构成障碍 —— 它是宿主，用 Java API，不碰 radio HAL。

---

## 7. 移植到新设备要做什么

只需写 `devices/<机型>/` 这一层：

```
devices/<机型>/
├── README.md            该机型的关键参数与坑
├── disable-radio.sh     屏蔽原厂 radio 服务的脚本
├── sepolicy/            HAL 的 SELinux 策略
├── init/                HAL 的 .rc
└── build.sh             产出 Magisk 模块
```

`hal/`、`transport/`、`core/` 不需要改。

| 场景 | 移植工期 |
|---|---|
| 同 SoC + 同 HAL 形态 | 3–5 天 |
| 不同 SoC + 同 HAL 形态 | 1–1.5 周 |
| 不同 SoC + 不同 HAL 形态 | 3–4 周（要新写 HAL） |
