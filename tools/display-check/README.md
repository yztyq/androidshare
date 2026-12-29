# display-check · 投屏通道 PC 侧验证

平板侧解码闭环的第一步：**不碰真机，先把「分片 + 重组」验通。**

协议里最容易出错的地方就在这两处——分片边界、丢片判死。它们全是纯逻辑，
没有一行依赖 Android，所以没必要等平板适配完再调。

## 跑起来

```bash
cd tools/display-check

python make_sample.py                 # 生成 sample.cshr（120 帧 / 128 片）
python replay.py sample.cshr          # 无损伤回放
python replay.py sample.cshr --drop 0.05      # 模拟丢 5% 的片
python -m unittest test_assembler -v  # 17 个用例
```

依赖只有 Python 3.8+，无第三方包。

## 输出怎么读

| 指标 | 正常值 | 异常说明 |
|---|---|---|
| 完整率 | 100%（无损伤时） | 低于 100% 说明归组逻辑错了 |
| 整帧丢失 | 等于丢掉的分片数 | 一片一帧的 P 帧，丢一片即丢整帧 |
| 跳号片 | 0 | 非 0 说明分片序号生成有 bug |
| 非法片 | 0 | 非 0 说明头构造或边界检查有问题 |
| KEYFRAME_REQ | 损伤后 1～3 次 | 次数远大于损伤数说明去重失效 |

`--drop 0.05` 的典型结果：丢 5 片 → 整帧丢失 5、等 IDR 丢弃一批、
KEYFRAME_REQ 3 次。丢的那几帧要等手机侧重编 IDR 才能恢复，这是协议设计的
预期行为，不是 bug。

## 文件

| 文件 | 作用 |
|---|---|
| `cshr.py` | 协议载荷编解码，逐字段对应 `docs/02-protocol.md` §6 |
| `assembler.py` | 分片重组器（有序/容乱序两种模式） |
| `make_sample.py` | 生成合成帧流 + 简单容器读写 |
| `replay.py` | 回放与统计 |
| `test_assembler.py` | 单元测试 |

## 调试中发现的坑（已修）

**P 帧整帧丢失不会触发请求。** P 帧通常只有一片，丢一片等于丢整帧。原来的
实现只在新帧到达时判死半帧，`_parts` 是空的，于是既不计数也不请求 IDR——
画面会一路花到下个 GOP 边界。

修法：用 `frameSeq` 跳号判断整帧缺失（`seq != high + 1`），立刻置
`waitingKey`，下一帧收齐时丢弃并发 `KEYFRAME_REQ`。这也顺带解释了为什么
协议要把 `frameSeq` 和 `fragIndex` 分开两个字段——只靠后者看不出整帧没了。

**连续丢帧会连发请求。** 加了 `keyPending` 标志，发出请求到收到 IDR 之间
不再重复发；`requestSeq` 递增供手机侧去重。

## 与平板端的关系

`core/kotlin/.../FrameAssembler.kt` 是这份 Python 的逐条移植，行为必须一致。
改任何一边都要同步另一边，并重跑这里的 17 个用例。

## 这轮没验的

- 解码与上屏（要真机 `MediaCodec` + `Surface`）
- 真实 x264/H.265 码流的 NAL 类型判断（样本用结构合法的合成 NAL）
- 手机侧编码

所以下一步是拿一段真实录屏的 H.264 转成 `sample.cshr` 再回放一次，
确认 `is_entry` 判断在真实码流上不误判。
