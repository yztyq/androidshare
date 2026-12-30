package com.androidshare.share

/**
 * 两端的运行状态汇总点。
 *
 * 采集服务、接收界面、主界面分属三个组件，谁都不该直接持有别人的引用
 * （服务比 Activity 活得久，那样必漏内存），中间用这个单例传话。
 *
 * 放在 core 而不是 app/home：采集端和接收端都要写它，
 * 如果它留在 home 就变成 home → capture → home 的循环依赖。
 *
 * 字段全部 `@Volatile`：写的一方在连接线程/服务线程，读的一方在 UI 线程。
 * 这些都是单次读写就够用的标志位与字符串，不需要再加锁。
 */
object AppState {

    /** 链路是否已连上。发送端=已连上对方；接收端=对方已连进来。 */
    @Volatile var connected = false

    /**
     * 承载网是否就绪：手机侧热点在跑、平板侧已接入那个热点。
     *
     * 这一层只是"网段通了"，**不等于**链路通了，更不等于开了网络共享。
     * 以前这三件事共用 [netSharing] 一个标志，结果一连上就把"网络共享"
     * 这张卡片点亮成"已开启"，而用户其实只想建一条通道。
     */
    @Volatile var apUp = false

    /**
     * 平板侧是否**正挂在本次对接的那个热点上**。
     *
     * 这是"连接"的唯一判据（用户 2026-12-30 定的口径）：平板没连上这次的热点就是断开了，
     * 反过来只要还挂在这个 SSID 上，7303 通道断没断、投屏开没开都不算断开 —— 通道断了
     * 只是重连，不该把界面刷成"未连接"。
     *
     * 与 [connected] 的区别：[connected] 是"链路层通了"（任何一条链路在线），
     * 这里问的是"承载网够不够格"。热点被关掉时它会跟着变 false，而且只由
     * [com.androidshare.home.net.SoftApClient] 的看护循环写。
     */
    @Volatile var apJoined = false

    /** 对端名字，来自 HELLO。 */
    @Volatile var peerName = ""

    /** 对端声明的能力位，用来判断四宫格里哪几个该亮。 */
    @Volatile var peerCaps = 0

    /**
     * 对端在本次通道网段上的地址。
     *
     * 手机当网关时它由软 AP 的 ARP 表得出（对方连上热点就有）；
     * 配过对就不该再让人手抄 IP。
     */
    @Volatile var peerIp = ""

    /**
     * 本机软 AP 接口上的地址（手机侧）。
     *
     * 红魔这类机器上同时有 wlan0（上游 Wi-Fi，家里路由 192.168.3.x）和 wlan2
     * （软 AP，10.94.52.155）。蓝牙里要告诉对端"连我哪个地址"时必须给热点那个，
     * 而"取第一个 wlan 接口地址"会拿到 wlan0 —— 平板就会去连一个有它才有的地址，
     * 表现成一直连不上。所以热点起好之后把地址记在这儿，报地址时优先用它。
     */
    @Volatile var apIp = ""

    /** 本机是否正在采集发送。 */
    @Volatile var casting = false

    /** 本机是否正在监听接收。 */
    @Volatile var receiving = false

    /** 最近一次收到的 SIM 状态描述。 */
    @Volatile var simText = ""

    /**
     * 最近一次收到的卡身份：ICCID / IMSI / MCC / MNC。
     *
     * 手机侧只有 root 读得到，取不到时是空串。OPPO vircomm 的虚拟卡要这几项，
     * 所以单独存一份，不塞进 [simText] 那个给人看的字符串里。
     */
    @Volatile var simIccid = ""
    @Volatile var simImsi = ""
    @Volatile var simMcc = ""
    @Volatile var simMnc = ""

    /** 最近一次收到的短信摘要。 */
    @Volatile var smsText = ""

    /**
     * 手机那张卡的信号：level 0~4，dBm 原始值。
     *
     * 平板自己没卡，界面上要显示"ALsim 信号"只能靠手机通过 OP_SIGNAL 报上来。
     * -1 / 0 表示还没收到过。
     */
    @Volatile var signalLevel = -1
    @Volatile var signalDbm = 0

    /** 当前通话状态描述，空闲时为空串。 */
    @Volatile var callText = ""

    /** 网络共享隧道是否已建立（平板侧）。只有人点了「网络共享」才会为真。 */
    @Volatile var netSharing = false

    /**
     * 通话 / 短信这两项，用户是否已经点开。
     *
     * 建通道只是把线接好，不等于把四个功能全打开：连上之后这几个卡片仍然是
     * "可用未启用"，点一下才点亮。断开不清这两个开关（那是人的意愿，不是链路状态）。
     */
    @Volatile var callOn = false
    @Volatile var smsOn = false

    /**
     * 平板侧是否真的在收画面。
     *
     * [receiving] 只表示"监听端在跑、准备接收"；连上通道之后它必然为真，不能拿它当
     * "正在投屏"的依据，否则一连上投屏卡片就亮了。只有收到第一份视频配置才算真的有画面。
     */
    @Volatile var mirroring = false

    /** 网络共享累计字节：平板收 / 平板发。 */
    @Volatile var netDownBytes = 0L
    @Volatile var netUpBytes = 0L

    /**
     * 当前活着的链路条数。
     *
     * 手机侧同一时刻可能有两条：通信共享走 [com.androidshare.home.LinkService]，
     * 投屏走 [com.androidshare.capture.ScreenCaptureService]。它们是各自独立连上
     * 平板、各自断开的，所以 [connected] 不能由某一条自己说了算——通道那条断了
     * 而投屏还在时，界面必须继续显示"已连接"，否则会出现"手机显示未连接、平板显示
     * 已连接"那种两端打架的状态。
     */
    private val linkRefs = java.util.concurrent.atomic.AtomicInteger(0)

    /** 一条链路建好（认证通过）：计数 +1，有任意一条在线就算已连接。 */
    fun attachLink() {
        linkRefs.incrementAndGet()
        connected = true
    }

    /** 一条链路断开：计数 -1，只有一条都不剩才算整条通道断了。 */
    fun detachLink() {
        val n = linkRefs.decrementAndGet()
        if (n <= 0) {
            linkRefs.set(0)
            connected = false
        }
    }

    /** 链路断开时清掉连接相关部分；最近一次的短信/通话文本刻意保留，免得界面突然变空。 */
    fun clearLink() {
        linkRefs.set(0)
        connected = false
        peerName = ""
        peerCaps = 0
        casting = false
        receiving = false
        mirroring = false
        netSharing = false
        apUp = false
        apJoined = false
    }
}
