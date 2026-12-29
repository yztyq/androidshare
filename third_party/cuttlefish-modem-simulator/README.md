# cuttlefish modem_simulator（上游源码原样引入）

## 来源

| 项 | 值 |
|---|---|
| 仓库 | https://github.com/google/android-cuttlefish |
| commit | `2d1688b55669b3d982b9e2f8cdce4276d6c90d73` |
| 原始路径 | `base/cvd/cuttlefish/host/commands/modem_simulator/` |
| 许可证 | Apache License 2.0 |
| 引入方式 | 逐字节拷贝，未改动任何一行；37 个 `.cpp/.h` 全部保留原始版权头 |
| 规模 | 37 个文件，9067 行 |

## 它原本做什么

Cuttlefish 是 Google 的 Android 虚拟设备，它的 modem 分两半：

- **guest 内**：vendor RIL（`libril-qemu` / `reference-ril` 一脉）把 HIDL `IRadio` 调用翻译成 AT 指令；
- **host 侧**：本目录这个程序通过 vsock 通道收 AT 指令，扮演一台真实 modem。

所以它本质上已经实现了「一台 modem 该有的软件行为」，只是：上行入口是 AT 字符串，下行通道是 vsock。

## 为什么原样引入

我们要的四块逻辑它全有，而且是唯一成熟的开源实现：

| 能力 | 承载文件 | 行数 |
|---|---|---|
| SIM 卡文件系统（EF 读写 / PIN / 逻辑通道） | `sim_service.cpp/.h` | 1843 + 277 |
| 网络注册、信号强度、运营商、小区信息 | `network_service.cpp/.h` | 1317 + 317 |
| 通话状态机、补充业务、USSD | `call_service.cpp/.h`、`sup_service.cpp/.h` | 721 + 158 / 334 + 113 |
| 短信收发与 PDU 编解码 | `sms_service.cpp/.h`、`pdu_parser.cpp/.h` | 389 + 89 / 340 + 60 |
| 数据连接（PDP / APN） | `data_service.cpp/.h` | 336 |
| STK | `stk_service.cpp/.h` | 303 |
| 杂项（版本号、IMEI、NV、重定点） | `misc_service.cpp/.h`、`nvram_config.cpp/.h` | 239 / 201 |
| AT 命令解析与命令分发 | `command_parser.cpp/.h`、`modem_service.cpp/.h` | 133 / 120 |
| 通道层（**要替换掉的部分**） | `channel_monitor.cpp/.h`、`client.h`、`main.cpp` | 260 / 178 |

实测规模：**86 条 AT 命令**，分属 8 个 service；**54 个 SIM EF 定义**；协议错误码常量（`+CME ERROR` / `+CMS ERROR`）成体系。

## 我们的改法

不修改本目录，改造在上层和下层：

- **上端**：把「AT 字符串入口」换成 HIDL/AIDL 门面 —— 新建 `RadioImpl` 直接调用 `SimService`/`SmsService` 等的 handler，绕过字符串拼接；
- **下端**：把 vsock 通道（`ChannelMonitor`）换成 AndroidShare 传输层，让「远端手机」代替「host 上的模拟 modem」。

具体文件级改动清单见 `docs/06-port-plan.md`。

## 编译依赖（移植时要处理）

| 依赖 | 处理方式 |
|---|---|
| `absl/strings/string_view.h`、`absl/strings/strip.h` | AOSP 自带 `external/absl`，直接可用 |
| `cuttlefish::SharedFD`（`cuttlefish/common/libs/posix/...`） | 需要 shim，或只保留被替换前的接口签名 |
| `ChannelMonitor` | **不引入**，由我们的 transport 层实现等价接口 |
| `LOG(...)` / `VLOG(...)` | AOSP 的 `<log/log.h>` 提供 `LOG`，需加 `#define` 适配层 |
| `ThreadLooper` | 自带，可直接编（依赖 `SharedFD` 的 fd 等待） |
| `etc/*.xml`（ICC profile、`numeric_operator.xml`） | 直接随包安装到 `/data/local/androidshare/etc/` |

## 升级方式

上游仍在演进。需要跟进时按上面的 commit 重新取该目录覆盖本目录，并重跑 `tools/check-upstream-diff.sh`（待补）确认差异。
