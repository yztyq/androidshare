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

    /** 本机是否正在采集发送。 */
    @Volatile var casting = false

    /** 本机是否正在监听接收。 */
    @Volatile var receiving = false

    /** 最近一次收到的 SIM 状态描述。 */
    @Volatile var simText = ""

    /** 最近一次收到的短信摘要。 */
    @Volatile var smsText = ""

    /** 当前通话状态描述，空闲时为空串。 */
    @Volatile var callText = ""

    /** 网络共享隧道是否已建立（平板侧）。 */
    @Volatile var netSharing = false

    /** 网络共享累计字节：平板收 / 平板发。 */
    @Volatile var netDownBytes = 0L
    @Volatile var netUpBytes = 0L

    /** 链路断开时清掉连接相关部分；最近一次的短信/通话文本刻意保留，免得界面突然变空。 */
    fun clearLink() {
        connected = false
        peerName = ""
        peerCaps = 0
        casting = false
        receiving = false
        netSharing = false
    }
}
