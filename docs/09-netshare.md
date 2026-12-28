# 09 · 网络共享（平板借手机移动数据上网）

四宫格的第四项。目标是：平板自己不插卡，也能用手机那张卡的流量上网，且**不额外装第二个应用** ——
全部集成在 `com.androidshare` 里，一个包两副面孔：手机侧当网关，平板侧当客户端，跟投屏、通信共享一样。

## 一、走过的路线与结论

| 路线 | 做法 | 结果 |
|---|---|---|
| VpnService 隧道 | 平板侧 tun `10.8.0.2/32` + 自写 TCP 栈 + DNS 代理，手机侧真 socket 出口 | **证伪**：两端都没有 Wi-Fi IP（手机只有 `rmnet_data2`、平板只有 lo），隧道要求同网段 TCP 直连，跑不起来 |
| 软 AP + 系统 NAT | 手机开热点，平板当普通客户端接入 | **可行**，本文件的主线 |
| Wi-Fi Direct（P2P） | GO/GC 建组 + NAT | **证伪**：见下节 |
| 静默热点（隐藏 SSID） | `ignore_broadcast_ssid=1` | **做不到**：`cmd wifi start-softap` 不暴露 hidden 参数，`hostapd_cli` 控制面被封 |
| 热点 + MAC 白名单 | SSID 仍广播，转发层只放行指定 MAC | 当前加固手段 |

### 为什么 P2P 走不通（别再试）

- `dumpsys wifi` 的 `P2pStateMachine` 停在 `P2pDisabledState`，最后一条 `P2pEnabledState.Enter` 之后只有 `DISABLE_P2P`。
- `mInterfaceInfoCache` 里 `p2p0` 的 `RequestorWs` 同时挂着 **`com.zte.carmateservice`（系统级车机互联服务）** 和我们的 App —— 接口被系统服务攥着。
- 完整跑一轮 `cmd wifi set-wifi-enabled disabled` → `enabled`，P2P 状态机记录**一条不增**，说明 `WifiService` 压根不往 `WifiP2pServiceImpl` 下发 `ENABLE_P2P`。
- `wpa_cli` / `hostapd_cli` 的 `PING` 都超时（socket 在 `/data/vendor/wifi/wpa/sockets/`、`/data/vendor/wifi/hostapd/ctrl`，但被 SELinux/权限挡住）。

结论：**非系统签名 App 在这台机器上建不了 P2P 组**，不是调参能解决的。`P2pLink` / `P2pHostService` / `P2pClient` 三个文件保留作备选，换到没有 `com.zte.carmateservice` 的机器上可能可用。

## 二、软 AP 主线

### 起法

```
cmd wifi start-softap AndroidShare wpa2 '<口令>' -b 2
```

- SSID `AndroidShare`，2.4G 信道 6 / 2437MHz。口令长于 8 位且带符号。
- 需要 root：`cmd wifi` 的 softap 子命令只对 shell/system 开放，App 里统一走 `su -c`。
- 前提是 Wi-Fi 与 AP 并发（`WIFI_FEATURE_AP_STA`）可用，`SupportedFeatures` 里要有 `WIFI_FEATURE_MOBILE_HOTSPOT`。

### 判定成功的标志

```
dumpsys tethering | grep '<iface> - TetheredState'
```

AP 接口名不固定（这台是 `wlan2`），要按 `ip -o link show` 里 UP 且不是 `wlan0` 的 `wlan*` 去探测。

## 三、四个必须由 App 自己补的坑（都是实测踩出来的）

### 1. 系统没挂 NAT

热点起来了、平板也拿到 `172.16.242.159/24`，但：

- `/proc/sys/net/ipv4/ip_forward` = **0**
- `iptables -t nat -S tetherctrl_nat_POSTROUTING` 里**只有建链的 `-N`，没有 `-A MASQUERADE`**

现象就是平板只能 ping 通红魔自己，`ping 8.8.8.8` 报 `Network is unreachable`、域名 `unknown host`。
所以 `SoftApHostService` 自己补：

```
echo 1 > /proc/sys/net/ipv4/ip_forward
iptables -t nat -A tetherctrl_nat_POSTROUTING -o <上游> -j MASQUERADE
iptables -A FORWARD -i <ap> -o <上游> -j ACCEPT
iptables -A FORWARD -i <上游> -o <ap> -j ACCEPT
```

上游接口不能写死 `rmnet_data2` —— 换 SIM 会变，用 `ip route get 8.8.8.8` 让内核告诉你从哪个 `dev` 出去。
补完之后 8.8.8.8 与域名都是 **0% 丢包**。

### 2. 热点会自己关掉

`SoftApConfiguration` 里 `AutoShutdownEnabled = true`、`ShutdownTimeoutMillis = -1`，
实测**空转十来分钟就被系统关掉**，表现为平板突然掉线、`dumpsys tethering` 里 `wlan2 - TetheredState` 消失。
`cmd wifi start-softap` 不暴露关闭自动关机的参数，所以 App 侧做常驻看护：30 秒一轮，
`TetheredState` 没了就重新起热点、重补 NAT（全部幂等）。

### 3. `WifiNetworkSuggestion` 不会自动连

平板侧最初只用 `WifiNetworkSuggestion`（`setIsAppInteractionRequired(false)`），
服务起来了、`addNetworkSuggestions` 返回 0（成功），但 `cmd wifi status` 一直是 `Wifi is not connected` ——
普通应用提交的只是「建议」，进列表不自动接入。
真正的接入动作改走 root：

```
cmd wifi connect-network AndroidShare wpa2 '<口令>'
```

实测 15 秒内连上。建议仍然提交（让系统记住 SSID 的安全性），但不指望它连。

### 4. 关开关会把 App 崩掉

`Thread.sleep` 抛 `InterruptedException` 没人接，一路抛到线程池再到默认未捕获处理器，**整个进程被杀**。
两次现场：

```
java.lang.InterruptedException
  at java.lang.Thread.sleep(Native Method)
  at com.androidshare.home.net.SoftApHostService.waitForApIface(SoftApHostService.kt:82)
java.lang.InterruptedException
  at java.lang.Thread.sleep(Native Method)
  at com.androidshare.home.net.P2pHostService.waitForGroupIface(P2pHostService.kt:88)
```

触发条件是「在等待窗口内关掉开关」——`onDestroy` 里 `shutdownNow()` 打断工作线程。
修法：所有轮询等待统一走 `core` 里的 `sleepQuietly()`，被中断就返回 `false`、调用方直接收工；
`onDestroy` 里也改成**先掐线程再关热点**，避免看护线程把刚关掉的热点又拉起来。

### 5. 联调入口的 extra 会在 Activity 重建后二次触发

为了绕开红魔 AutoLaunch（它拦外部 `start-foreground-service`），加了个入口：
`am start --ez netAutoStart true` 进来就自动 `onNetClick()`。第一版没清 extra，
结果 Activity 因配置变化重建时 `getIntent()` 拿到的还是同一个 Intent，又触发一次，
而这一回判定成「已开启」，**把服务关掉了** —— 现象就是热点开着开着突然没了、服务记录消失。
修法：读到就 `intent.removeExtra()`，一次性消费。

## 四、MAC 白名单（针对「开热点谁都能看到」）

SSID 无法隐藏，退而求其次：转发层只放行指定客户端 MAC。

```
iptables -I FORWARD -o <ap> -j ACCEPT
iptables -I FORWARD -i <ap> -m mac --mac-source <MAC> -j ACCEPT
iptables -I FORWARD -i <ap> -j DROP
```

顺序很关键：回程先放开，否则白名单设备能出去但收不到回包。
关闭服务时按实际规则回删。

### 客户端怎么认（零配置）

两端装的是同一个 APK，客户端不该让人手抄 MAC。默认逻辑：

- **`clientMac` 留空 → 自动认**。看护每 15 秒读一次 ARP（`ip neigh show dev <ap>`），
  把当前挂在热点上的客户端 MAC 认下来写进白名单 —— **谁先连谁被信任**。
- **`clientMac` 填了 → 以配置为准**，自动识别不生效（换设备、排查时手动钉死用）。

实测（删掉配置文件，等同于全新安装、什么都没填）：平板接入后 ARP 立刻出现
`172.16.242.159 lladdr 2a:fb:b7:bb:f9:0f REACHABLE`，白名单自动写成该 MAC（14 包命中），
`ping 8.8.8.8` 3/3、0% 丢包。

代价要说清楚：**在平板连上之前的那十几秒里，先连上的设备会被当成自己人**。
这是「不隐藏 SSID」前提下为了零配置做的取舍；真要防止抢占，就把 `clientMac` 钉死。

这两处都踩过坑，都是「规则看似写了、其实没起作用」：

1. **`-I` 的插入顺序会把 DROP 顶到第一位**。依次执行 `-I -o ACCEPT`、`-I -i MAC ACCEPT`、`-I -i DROP`，
   因为是插到链首，最终顺序是 `[DROP, MAC, ACCEPT]` —— DROP 在最前，白名单设备一样被丢。
   改成显式位置：位置 1 = MAC ACCEPT，位置 2 = 其余 DROP，位置 3 = 回程 ACCEPT。
2. **清理不能靠内存标志**。第一版 `clearWhitelist()` 开头判断 `if (!whitelistApplied) return`，
   而进程重启后这个标志是 false，于是上一轮写进内核的旧 MAC 规则一直留着。
   实测把白名单换成假 MAC 之后，旧的真 MAC 规则还在表里、平板照样上网。
   改成每次按 `iptables -S FORWARD` 的实际内容回删，只删形状对得上的。
3. 清理动作在 `onDestroy` 里，而 `onDestroy` 跑在主线程 —— 同步跑一串 `iptables` 会 ANR，
   所以丢到独立线程去做。

注意：客户端 MAC 由系统按 SSID 随机化并持久化（实测同一台平板重连仍是 `2a:fb:b7:bb:f9:0f`），
所以填一次就固定。SSID 依然可见 —— 这是折中，不是隐藏。

### 白名单实测（两分支都验过）

| 场景 | 规则表 | 结果 |
|---|---|---|
| `clientMac` = 平板真 MAC | `MAC 2a:fb:b7:bb:f9:0f` ACCEPT 命中 65 包，DROP 0 包 | 平板 `ping 8.8.8.8` 3/3、域名 2/2，0% 丢包 |
| `clientMac` = 假 MAC `aa:bb:cc:dd:ee:ff` | 旧真 MAC 规则被自动清掉，只剩假 MAC（0 包）；DROP 命中 **24 包 / 1440 字节** | 平板照样关联上、拿到 `172.16.242.159`，但 `ping 8.8.8.8` **100% 丢包** |

也就是说：**别人能连上 Wi-Fi，但拿不到任何转发** —— 在不隐藏 SSID 的前提下，这是能拿到的最好效果。

顺带确认 `oem_fwd`、`fw_FORWARD` 两条厂商链都是空的，报文直穿，不会绕过 DROP。

## 五、实测数据

| 项 | 值 |
|---|---|
| AP 接口 | `wlan2` |
| AP 地址 | `172.16.242.226/24` |
| 平板地址 | `172.16.242.159/24` |
| 平板 MAC | `2a:fb:b7:bb:f9:0f`（按 SSID 随机化，重连不变） |
| 频段/信道 | 2.4G / 信道 6 / 2437MHz |
| 链路速率 | 130Mbps，RSSI −35 |
| `ping 8.8.8.8` | 3/3，0% 丢包，RTT 175–553ms |
| `ping www.baidu.com` | 2/2，0% 丢包（解析到 `www.a.shifen.com`） |
| 上游 | 移动数据，`rmnet_data2` |

## 六、端口与组件

- 包名统一 `com.androidshare`
- `com.androidshare.home.net.SoftApHostService`（TAG `AndroidShareSoftAp`，通知 id 7305）—— 手机侧
- `com.androidshare.home.net.SoftApClient`（TAG `AndroidShareSoftApCli`，通知 id 7306）—— 平板侧
- `com.androidshare.net.sleepQuietly` —— 可中断等待，所有轮询点共用
- 两者都是 `foregroundServiceType="specialUse"`，需 `FOREGROUND_SERVICE_SPECIAL_USE` 权限

## 七、当前状态与未验项

已验通（真机，两端均为 App 内一键触发）：

- 手机侧 App 自行开热点 → 补 NAT → 平板 App 自行接入 → `ping` IP 与域名 0% 丢包
- **掉线自愈**：手动 `cmd wifi stop-softap` 并把 NAT、`ip_forward` 一起清空，等 70 秒后
  热点、`ip_forward=1`、MASQUERADE 全部自动还原，平板 `ping 8.8.8.8` 恢复 3/3、0% 丢包
- 关开关不再崩溃（`sleepQuietly` 之后未再出现 `InterruptedException` 崩溃记录）
- **MAC 白名单两分支**：白名单内 0% 丢包；换成假 MAC 后旧规则被自动清理、DROP 命中 24 包、
  平板关联正常但 100% 丢包
- **零配置自动认客户端**：配置文件删掉（等同全新安装）后，平板接入即被自动信任，3/3、0% 丢包
- 两台设备 App 均需 Magisk 授权（`su` 要放行），否则 `cmd wifi` 里的 softap / connect-network 调不动，
  表现为「服务起来了但热点起不来」——这一条最容易误判成代码问题

未验：

- 平板侧在「热点重开」瞬间的重连时序（本次是 70 秒窗口内完成，未逐秒观测）
- 流量统计（`AppState.netDownBytes/netUpBytes` 有字段没人写）

## 八、UI 真实点击回归（第二轮）

上表是走联调入口（`am start` + `netAutoStart`）触发的。这一轮改成**在界面上点卡片**，走用户真实路径：

| 步骤 | 观测结果 |
|---|---|
| 手机点「网络共享」 | `SoftApHostService` 起来、`wlan2 - TetheredState`、`ip_forward=1`、MASQUERADE 到 `rmnet_data2` |
| 平板点「网络共享」 | 关联拿到 `172.16.242.159/24`，ARP 自动认出 MAC `2a:fb:b7:bb:f9:0f` |
| 平板上网 | `ping 8.8.8.8` 3/3 0% 丢包；`ping www.baidu.com` 解析到 `183.240.99.224`、2/2 0% 丢包 |
| 转发规则 | 位置 1 MAC ACCEPT 命中 78 包、位置 2 DROP 0 包、位置 3 回程 ACCEPT |
| 手机再点一次（关闭） | 服务消失、`TetheredState` 消失、`ip_forward` 回 0、NAT 与 FORWARD 规则全清、**进程存活不崩** |
| 关掉后再开启 | 热点恢复、平板自动重连仍是 `172.16.242.159`、`ping 8.8.8.8` 3/3、域名 2/2、进程 pid 不变 |
| 崩溃记录 | `/data/system/dropbox` 最新仍是修复前那两条（10:46、10:53），本轮无新增 |

一个操作层面的坑（不是 App 的问题）：用 `input tap` 点卡片时，若手机这段时间被切到桌面，
点击会落到桌面图标上、什么都不发生。所以自动化前要先核对 `dumpsys window` 的 `mCurrentFocus`
是不是本 App，且坐标要用 `uiautomator dump` 现取，别按旧坐标硬点。
