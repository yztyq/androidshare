# platform_hardware_ril · AOSP radio HAL 参考件

入仓原因：`docs/06-port-plan.md` 的任务表依赖 `ril_service.cpp` 当方法体样板，
但此前只在 `docs/05-opensource-inventory.md` 里记了拉取记录，文件本体没进仓，
导致「照抄哪一段」无从对照。

## 来源

| 目录 | 上游 | commit | 许可 |
|---|---|---|---|
| `libril/` | `aosp-mirror/platform_hardware_ril` | `474332d44af303d4b84d8861ab79ac9c3bb09014` | Apache-2.0 |
| `radio-hal/` | `LineageOS/android_hardware_interfaces` | `a0221f11248a924532444fc7de85d41998b9fe1e` | Apache-2.0 |

文件原样保留，未作任何修改。

## 内容

### libril/

| 文件 | 行数 | 说明 |
|---|---|---|
| `ril_service.cpp` | 8478 | `RadioImpl` / `RadioResponseImpl` / `RadioIndicationImpl` 的 **1.0 实现**，129 个 HAL 方法全部有实现 |
| `ril_service.h` | 738 | 对应的类声明 |

**重要：这份 `ril_service.cpp` 只实现到 1.0。** 1.1～1.6 的 71 个增量方法
（`setAllowedCarriers` 之后的 `enableModem`、`getModemStackStatus`、
`setSignalStrengthReportingCriteria` 等）在这个文件里**不存在**，需要按
`.hal` 声明自写。

### radio-hal/

`IRadio-1.0.hal` ～ `IRadio-1.6.hal`，各版本的接口定义原文。

## 派生文件

| 文件 | 说明 |
|---|---|
| `methods-raw.csv` | 从上面 7 个 `.hal` 解析出的 200 个方法，含首版、参数、返回 |
| `methods-full.txt` | 逐字签名，抄写时以这份为准 |
| `docs/08-ril-methods.md` | 排版后的完整方法表 + 版本累计 + cpp 覆盖情况 |

## 版本累计（已核对）

| 版本 | 新增 | 累计 |
|---|---|---|
| 1.0 | 129 | 129 |
| 1.1 | 6 | 135 |
| 1.2 | 6 | 141 |
| 1.3 | 3 | 144 |
| 1.4 | 10 | 154 |
| 1.5 | 17 | 171 |
| 1.6 | 29 | 200 |

`setResponseFunctions` 是绑定响应回调的辅助方法，不计入。

## 不要做的事

- 不要把 `ril_service.cpp` 整份复制进我们的 HAL 再改——它是 1.0 的实现，
  结构上挂在 `RIL_register` / `RILC` 的 C 接口上，与我们的帧传输层不兼容。
- 只抄**单个方法体**的骨架（参数校验、`checkReturnStatus`、响应路径），
  把中间「转给 C 接口」那两行换成调 `*_bridge.cpp`。
