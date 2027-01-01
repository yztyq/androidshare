# 14 · ColorOS 虚拟基带的真实门控：一条 feature 声明

> 编号接 `13-remote-sim.md`。这份是把"为什么 OPPO 的虚拟 modem 在移植平板上不动"查到底的结论，
> 以及它对本项目路线选择的实测裁决。

## 0. 一句话

OPPO 的虚拟 modem 在平板上没起来，不是缺服务、不是实例名不对，而是
**`oplus.software.radio.virtualmodem_support` 这条 feature 写在 OPPO 私有的 `<oplus-feature>` 标签里，
`PackageManager.hasSystemFeature()` 认不到**，导致 `OplusRilImpl` 把整条虚拟 RIL 链路第一行就 return 掉。

## 1. 门控在哪儿

`/system_ext/framework/oplus-telephony-common.jar` 里 `OplusRilImpl`：

```java
// <clinit>
VIR_HIDL_SERVICE_NAME = {"vircommslot1", "vircommslot2", "vircommslot3"};
VIR_AIDL_SERVICE_NAME = {"vircomm1", "vircomm2", "vircomm3"};

// <init>
mIsVirtualcommDevice = hasFeature("oplus.hardware.type.tablet")
                     && hasFeature("oplus.software.radio.virtualmodem_support");

// setVirtualRadio / setVirtualServiceProxy 开头
if (!mIsVirtualcommDevice) { log("not support RADIO_VIRTUALMODEM!"); return; }
```

两个 feature 的声明方式不一样，命运也不同：

| feature | 声明文件 | 标签 | PM 认不认 |
|---|---|---|---|
| `oplus.hardware.type.tablet` | `com.oplus.features_allnet_android.xml` | `<feature name=.../>` | ✅ 认 |
| `oplus.software.radio.virtualmodem_support` | `com.oplus.oplus-feature.xml` | `<oplus-feature name=.../>` | ❌ 不认 |

`<oplus-feature>` 是 OPPO 自己的 feature 体系（`FeatureOption` 类解析该 xml）。SystemUI 读的是那套，
所以日志里一直是 `sIsSupportVirtualComm = true`；而电话栈读的是 `PackageManager.hasSystemFeature()`，
拿到 `false` —— **两套体系对同一条 feature 给出不同答案**，这就是所有矛盾的来源。

### 1.1 实测证据

```
$ pm list features | grep -E 'tablet|virtualmodem'
feature:oplus.hardware.type.tablet
feature:oplus.software.support_gp.type_tablet
（没有 oplus.software.radio.virtualmodem_support）
```

后果：

- `mIsVirtualcommDevice = true && false = false`
- `setVirtualRadio()` / `setVirtualServiceProxy()` 从不执行，`IRadio.getService("vircommslot1")` 从未被调用
- `RADIO_HAL_VERSION` 停在 `-1.-1`，SIM 永远是 `ABSENT`
- 此前所有"改 so 里的实例名""`ctl.interface_start` 拉起""killall com.android.phone" 全部作用在**没有执行的代码**上

对照日志：`ImsVoipFeatureCtrl: refreshPhoneTabletVirtualCommGate ... featureSupported=false`
与 `SystemUi--Keyguard: sIsSupportVirtualComm = true` 同时出现，正是两套体系打架。

## 2. 修法：只补一条 PM 能认的声明

不动任何分区，不改 OPPO 任何原文件，用 Magisk 模块新增一个 permissions xml：

```
/data/adb/modules/vmodem-feature/
├── module.prop
└── system/etc/permissions/oplus-virtualmodem-feature.xml
```

```xml
<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <feature name="oplus.software.radio.virtualmodem_support" />
</permissions>
```

OPPO 自己的 `<oplus-feature>` 体系仍读它原有的 xml，所以**不改变 OPPO 通信共享的任何判断**；
只是让 `hasSystemFeature()` 也返回 true，两条体系对齐。

回滚：删掉整个 `/data/adb/modules/vmodem-feature/` 目录重启即可。

## 3. 修完到底通到哪一步

| 项 | 修前 | 修后 |
|---|---|---|
| `pm list features` | 无 `virtualmodem_support` | 有 |
| 电话栈是否查询 `vircommslot1` | 从不执行 | 查询并阻塞重试等待 |
| `IRadio@1.5/vircommslot1` | 未注册 | 已注册且稳定 |
| `IRadio@1.5/vircommslot2` | 已注册 | 保持 |
| `virtual-ril-daemon-0` | 无动作 | running（`-i 0` 有竞态崩溃，见 §5） |
| RILJ 是否拿到 HAL | 否 | **是**，`gsm.version.baseband` 已应答 `Virtual RILD Modem` |
| `gsm.sim.state` | `ABSENT,ABSENT` | 仍 `ABSENT,ABSENT` |

即：**平板侧的接线全部打通，只剩"卡本身"没有**。

## 4. 为什么还是 ABSENT：数据源不在平板手里

`lib-virtual-modem-radio.so` 自己不造卡，它只把"对端告诉它的状态"转给 framework。这个对端必须是
按 **OPPO 私有 DMTP 协议**握手成功的 OPPO 手机（`persist.sys.bt.virtual_comm_spp` 那套）。

平板侧这个 so 是编译好的成品，**没有任何配置项或注入入口能伪造卡信息**。
即使手机端全力配合，不实现 OPPO 那套私有握手与认证，平板 HAL 也不会认。

### 4.1 `ISubsysRadio` 不是缺口

`vendor.oplus.hardware.subsys_interface.subsys_radio.ISubsysRadio` 一直被 `com.oplus.subsys`
每秒等超时，看起来像"缺服务导致无卡"。实测拆开后：

- 接口 **237 个成员**（`oplus-subsystem-service.jar` 里的 java-backend AIDL）
- 方法性质全是 **MTK modem 侧诊断/射频/校准**：`readNv` / `deleteEfsItem` / `refreshModemEfs`、
  `setBandMode` / `setCABandCombo` / `getSarSnsData` / `setAntBlockState`、
  `getModemBasebandVersion` / `manualModemCrash` / `requireModemReboot` / `setCallback(...)`
- 实现库 `/odm/lib64/vendor.oplus.hardware.subsys_radio-V2-ndk.so` 存在，但**没有任何进程加载它**，
  也没有对应的 rc 与可执行文件

结论：这是**真实基带的辅助通道**，无基带平板本来就不该有它。`com.oplus.subsys` 等它超时属于
正常的无基带表现，不是故障，也不是"补上它 SIM 就有了"。补它既要写 237 个方法，也拿不到数据。

## 5. `-i 0` 的竞态崩溃

`subsys_daemon -i 0` 曾在 `DaemonApp::onCreate → PadRadioService::init → PadImsServiceAdapter::init
→ lib-virtual-modem-mtk-ims.so onLoad → IMtkRadioEx::registerAsService` 处 SIGSEGV
（`RefBase::incStrong` 收到野指针），一度连续崩溃 64 次（`/data/tombstones` 计数）。

同一份库 `-i 1` 完全正常（注册 `vircommslot2` + `imsAospSlot2` + `mtkSlot2` + `imsSlot2`）。
崩溃是 **slot 0 路径特有 + 竞态**：修正 feature 后的那次重启里两个实例都稳定 running，
tombstone 64 → 64 不再增长。

如果后续复发，可选的工程绕过：让实例走不崩的 `-i 1` 路径、把库里 `vircommslot2` 原地改名成
`vircommslot1`（已验证可生成，`0x022245` 处等长替换）。该绕过本次未固化 —— 因为 §4 已经说明
这条路整体走不通。

## 6. 对路线的裁决

`README` 原本写着"**明确不做的**：不写虚拟 SIM 插槽固件、不改 modem、不逆向厂商私有 daemon"。
这一轮实测把这句话从"设计选择"变成了"能力边界"：

- 让系统原生认出一张虚拟 SIM，**必要性上依赖厂商私有对端协议**（不是配置问题）
- 因此 HAL 层到此为止，产品形态回到 `13-remote-sim.md` §4/§5 的 Telecom 应用层

顺带留下的价值：这套 OPPO 实现是**己方将来自己写 HAL 时的现成样板** ——
`13-remote-sim.md` §3 的字段取值与回调时序，可以直接拿它对照验证。

## 7. 设备侧改动清单（可回滚）

| 位置 | 内容 | 作用 | 回滚 |
|---|---|---|---|
| `/data/adb/modules/vmodem-feature/` | 一条 feature 声明 | 本文件主题 | 删目录重启 |
| 同上 `odm/lib64/lib-vmr1.so` + `service.sh` | 改名库与自起实例 | **实际无效**（Magisk 未 overlay 到 `/odm`，日志 `missing /odm/lib64/lib-vmr1.so`） | 随模块删除 |
| `/data/adb/modules/vmodem-slot/` | 旧的 so bind mount 方案 | 无效（daemon 早于 service.sh 启动） | 删目录重启 |
| `/data/local/tmp/{vmodemd,vmr.so,lib-vmr-slot.so,vmr1.so,d1.log,d2.log}` | 实验残留 | 无 | 可删 |

没有触碰任何分区，没有格式化，没有清数据。
