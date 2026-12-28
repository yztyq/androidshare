package com.androidshare.net

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.util.Log

/**
 * 两端共用的 Wi-Fi Direct 控制器。
 *
 * 为什么不用 wpa_cli 直接建组：Android 把 wpa_supplicant 的控制平面封给了
 * WifiService，外部客户端（哪怕 root）连上 ctrl socket 后发出去的命令一律
 * 不响应——实测 `wpa_cli -p /data/vendor/wifi/wpa/sockets -i wlan0 ping`
 * 直接 PING command timed out。所以 P2P 只能走 App 层的 WifiP2pManager。
 *
 * 与 [NetTunnel] 那条 VpnService 路线并列存在，互不依赖。
 */
class P2pLink(context: Context) {

    interface Listener {
        /** 本机 Wi-Fi Direct 开关状态 */
        fun onP2pAvailable(available: Boolean) {}

        /** 扫描到的对端设备列表 */
        fun onPeers(peers: List<WifiP2pDevice>) {}

        /** 组建立 / 连接状态变化；info.groupFormed 为 true 表示网络就绪 */
        fun onConnection(info: WifiP2pInfo?) {}

        /** 本机作为 GO 时，组已经建起来 */
        fun onGroupCreated() {}

        fun onFailure(op: String, reason: Int) {}
    }

    private val appCtx: Context = context.applicationContext
    private val manager: WifiP2pManager? =
        appCtx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val channel: WifiP2pManager.Channel? =
        manager?.initialize(appCtx, Looper.getMainLooper(), null)

    private var listener: Listener? = null
    private var receiver: BroadcastReceiver? = null

    val isSupported: Boolean get() = manager != null && channel != null

    fun start(l: Listener) {
        if (!isSupported) {
            l.onP2pAvailable(false)
            return
        }
        listener = l
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) = handle(intent)
        }
        receiver = r
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        runCatching { appCtx.registerReceiver(r, filter) }
            .onFailure { Log.w(TAG, "注册 P2P 广播失败: ${it.message}") }
    }

    fun stop() {
        receiver?.let { runCatching { appCtx.unregisterReceiver(it) } }
        receiver = null
        listener = null
    }

    private fun handle(intent: Intent) {
        val l = listener ?: return
        when (intent.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                val state = intent.getIntExtra(
                    WifiP2pManager.EXTRA_WIFI_STATE,
                    WifiP2pManager.WIFI_P2P_STATE_DISABLED,
                )
                l.onP2pAvailable(state == WifiP2pManager.WIFI_P2P_STATE_ENABLED)
            }

            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                if (!isSupported) return
                manager!!.requestPeers(channel) { list ->
                    l.onPeers(list.deviceList.toList())
                }
            }

            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                if (!isSupported) return
                manager!!.requestConnectionInfo(channel) { info -> l.onConnection(info) }
            }
        }
    }

    /** GO 侧：自己建组当网关。 */
    fun createGroup() {
        if (!isSupported) {
            listener?.onFailure("createGroup", -1)
            return
        }
        manager!!.createGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "createGroup 成功")
                listener?.onGroupCreated()
            }

            override fun onFailure(reason: Int) {
                Log.w(TAG, "createGroup 失败 reason=$reason")
                listener?.onFailure("createGroup", reason)
            }
        })
    }

    /** Client 侧：开始扫描对端。 */
    fun discover() {
        if (!isSupported) return
        manager!!.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "discoverPeers 已启动")
            }

            override fun onFailure(reason: Int) {
                Log.w(TAG, "discoverPeers 失败 reason=$reason")
                listener?.onFailure("discoverPeers", reason)
            }
        })
    }

    /** Client 侧：连指定设备，WPS PBC 免 PIN。 */
    fun connect(device: WifiP2pDevice) {
        if (!isSupported) return
        val cfg = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            wps.setup = WpsInfo.PBC
        }
        manager!!.connect(channel, cfg, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "connect 已发起 -> ${device.deviceAddress}")
            }

            override fun onFailure(reason: Int) {
                Log.w(TAG, "connect 失败 reason=$reason")
                listener?.onFailure("connect", reason)
            }
        })
    }

    fun stopDiscover() {
        if (!isSupported) return
        manager!!.stopPeerDiscovery(channel, null)
    }

    fun removeGroup() {
        if (!isSupported) return
        manager!!.removeGroup(channel, null)
    }

    companion object {
        private const val TAG = "AndroidShareP2p"
    }
}
