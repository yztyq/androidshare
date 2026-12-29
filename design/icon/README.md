# 应用图标（定稿）

两套配色，同一套几何：**亮模式 A（白底 · 绿人墨环）**、**暗模式 D（墨底 · 绿人白环）**。

![图标预览](../icon-final.png)

## 图形构成

| 位置 | 内容 | 含义 |
|---|---|---|
| 中心 | 安卓机器人（Android 绿 `#3DDC84`） | 系统层原生能力，不依赖外部 App |
| 四段空心弧带腔内 | 麦克风 / 气泡 / WiFi / 投屏箭头 | 通话 / 短信 / 网络 / 投屏 |
| 弧带末端 | 实心三角，顺时针 | 请求经 RIL 转发、循环互传 |
| 缺口（箭头连接处） | 电视 / 手机 / 平板 / 车机 | 参与互联的终端 |

眼睛用 `mask` 挖成透明孔，不是填色 —— 这样前景层单独拿出去时，孔会自动透出背景层的颜色（亮模式白孔、暗模式黑孔），一版前景适配两种背景。

## 几何规格（1024 画布，全部为比例值）

| 参数 | 值 | 占画布 |
|---|---|---|
| 环中心半径 `R` | 370 | 36.1% |
| 弧带总宽 `W` | 124 | 12.1% |
| 弧带描边 | 14 | 1.4% |
| 每段弧角度 | 40° | — |
| 缺口角度 | 50° | — |
| 箭头底边 `ARROW_W` | 160 | 15.6% |
| 箭头高 `ARROW_H` | 100 | 9.8% |
| 图形总外径 | 864 | 84.4%（留边 80） |
| 小人缩放 | 17.5×（24 单位坐标系） | 高约 355 |
| 圆角方遮罩 | 22.5% | — |

四个功能图标锚在 0° / 90° / 180° / 270°，四个设备图标锚在 45° / 135° / 225° / 315°，正好落在缺口中心。

## 色彩

| Token | 亮模式 A | 暗模式 D |
|---|---|---|
| 背景 | `#FFFFFF` | `#141414` |
| 机器人 | `#3DDC84` | `#3DDC84` |
| 环带 / 箭头 / 小图标 | `#1A1A1A` | `#FFFFFF` |

`#3DDC84` 是 Android 品牌绿，两种底上都不用改色。

## 目录

```
icon/
├── light/                         亮模式 A
│   ├── mipmap-mdpi|hdpi|xhdpi|xxhdpi|xxxhdpi/ic_launcher.png     48/72/96/144/192
│   ├── drawable-mdpi|...|xxxhdpi/ic_launcher_foreground.png       108/162/216/324/432
│   ├── drawable-mdpi|...|xxxhdpi/ic_launcher_monochrome.png       同上（主题图标）
│   ├── mipmap-anydpi-v26/ic_launcher.xml, ic_launcher_round.xml
│   └── values/ic_launcher.xml                                   背景色 #FFFFFF
├── dark/                          暗模式 D（结构同上，背景 #141414）
└── play-store/
    ├── ic_launcher-light-512.png  直角全出血，Play 商店用
    └── ic_launcher-dark-512.png
```

`play-store/` 的两张是**直角方形全出血**（Play 要求上传图不带圆角，由商店自己裁）；`mipmap-*` 里的是 22.5% 圆角方，供 Android 7 及以下的老 launcher 兜底。

## 接入

把 `light/` 下的五个目录整体拷进 `app/src/main/res/`，即可得到亮模式图标；`dark/` 同理。

自适应图标配置（`mipmap-anydpi-v26/ic_launcher.xml`）：

```xml
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background"/>
    <foreground android:drawable="@drawable/ic_launcher_foreground"/>
    <monochrome android:drawable="@drawable/ic_launcher_monochrome"/>
</adaptive-icon>
```

前景层图形外径是 68dp / 108dp 画布，在 Google 建议的 66dp 安全圈外一点点、72dp 可见区内，各厂商遮罩（圆、圆角方、水滴）都不会切到主体。

## 明暗自动切换：三种做法

Android 的原生 launcher 图标**不会**跟随系统深浅色自动换色，只能从下面三条路里选：

1. **主题图标（monochrome）** —— 已内置。用户开启「主题图标」后，系统把 `ic_launcher_monochrome` 按壁纸/主题取色重绘，这是唯一真正自动的方式，但需要用户手动开启。
2. **`values-night` 换背景色** —— 把 `values/ic_launcher.xml` 复制一份到 `values-night/`，把 `ic_launcher_background` 改成 `#141414`。背景会自动变黑，但前景 PNG 的环带颜色不会变（还是墨色），在墨底上几乎看不见。所以这条**不能单独用**。
3. **两套资源 + App 内图标切换** —— 用 `activity-alias` 暴露两个入口，用户在设置里选「浅色图标 / 深色图标」，靠 `PackageManager.setComponentEnabledSetting` 切。这是唯一能把 A、D 两套完整效果都拿出来的做法。

建议：**默认装 A，同时保留 monochrome 层**；想要 D 的完整效果就走第 3 条，在 App 里做一个图标切换开关。

## 重新生成

源文件 `design/icon-export.html`，用 URL hash 选配色和输出模式：

```
icon-export.html#light/store     直角全出血 1024 母版
icon-export.html#dark/store
icon-export.html#light/rounded   圆角方 1024（legacy PNG 用）
icon-export.html#dark/rounded
icon-export.html#light/fg        自适应前景 108dp（432px @4x）
icon-export.html#dark/fg
icon-export.html#light/mono      主题图标单色层
```

改完参数后，用 Edge headless 渲染 1024（或 432）再缩放即可：

```powershell
& "msedge.exe" --headless=new --hide-scrollbars --window-size=1024,1024 `
  --default-background-color=00000000 --screenshot="out.png" `
  "file:///<path>/icon-export.html#light/store"
```

注意 `--default-background-color=00000000` 不能省，否则圆角外的区域会被填成白底而不是透明。

## 已知取舍

- 箭头头是**实心**，弧带是**空心**。试过整体都空心的版本：48px 时箭头尖只剩十几像素，14px 描边会糊成一坨黑块，所以箭头保持实心、只让弧带留空承载图标。
- 手机图标在四个设备里最瘦长（1:1.9），已按视觉长边单独缩放（1.52×）而不是统一倍率，避免和其他三个不一致。
