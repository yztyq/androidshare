package com.androidshare.net

/**
 * 平板侧「当前活跃链路」的出口。
 *
 * 为什么要有这么个全局点：`VpnService` 由系统拉起、跟 Activity 生命周期无关，
 * 而真正往外发帧的是接收端那条 `CshrConn`。两边不在一个组件里，又不能互相持有
 * 引用（会漏内存、也会把服务绑死在某个界面上），所以中间放一个只存函数的地方。
 *
 * 约定：连上就填、断开就置 null。填之前隧道里发出的帧都会被丢掉（返回 false），
 * 上层据此回 RST，不会静默卡死。
 */
object TunnelBus {

    /** 参数是 (帧类型, 载荷)，返回 false 表示链路已断。 */
    @Volatile
    var sender: ((Int, ByteArray) -> Boolean)? = null

    /**
     * 反向：链路收到手机发来的 `NET_*` 帧时交给隧道。
     *
     * 为什么要走这里而不是直接调：隧道服务在 `app/home`，收帧的界面在
     * `app/display-recv`，后者不能反向依赖前者（会形成循环）。两边各认一个函数位即可。
     */
    @Volatile
    var onFrame: ((Int, ByteArray) -> Unit)? = null
}
