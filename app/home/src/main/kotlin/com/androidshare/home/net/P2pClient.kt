package com.androidshare.home.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.os.IBinder
import android.util.Log
import com.androidshare.net.P2pLink
import com.androidshare.net.sleepQuietly
import java.io.BufferedReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 平板侧：作为 Wi-Fi Direct client 连上手机的 GO。
 *
 * 连上之后必须自己补默认路由——P2P 网络类型是 TYPE_WIFI_P2P，系统不会给它
 * NET_CAPABILITY_INTERNET，app 的流量默认不会走它。这一步要 root。
 *
 * 与软 AP 的差别：软 AP 走 Captive Portal 检测，系统自动认；P2P 不会，
 * 所以只能手写路由。换来的是不广播 SSID，同空间别人扫不到。
 */
class P2pClient : Service(), P2pLink.Listener {

    private lateinit var p2p: P2pLink
    private val worker = Executors.newSingleThreadExecutor()
    private val connecting = AtomicBoolean(false)
    private var clientIface: String? = null

    override fun onCreate() {
        super.onCreate()
        p2p = P2pLink(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在扫描手机"))
        p2p.start(this)
        p2p.discover()
        return START_STICKY
    }

    override fun onP2pAvailable(available: Boolean) {
        if (available) {
            Log.i(TAG, "Wi-Fi Direct 可用，开始扫描")
            p2p.discover()
        } else {
            notify("Wi-Fi Direct 不可用，请先打开 Wi-Fi")
        }
    }

    override fun onPeers(peers: List<WifiP2pDevice>) {
        if (connecting.get()) return
        // 优先认手机型号名，扫不到就取第一个可用的
        val target = peers.firstOrNull { it.deviceName?.contains(PHONE_HINT, true) == true }
            ?: peers.firstOrNull { it.status == WifiP2pDevice.AVAILABLE }
            ?: return
        Log.i(TAG, "选中对端 name=${target.deviceName} addr=${target.deviceAddress}")
        connecting.set(true)
        p2p.stopDiscover()
        p2p.connect(target)
    }

    override fun onConnection(info: WifiP2pInfo?) {
        if (info?.groupFormed != true) return
        if (info.isGroupOwner) return          // 我们要当 client
        val goIp = info.groupOwnerAddress?.hostAddress ?: return
        Log.i(TAG, "已连上 GO，网关 = $goIp")
        notify("已连上手机 · 网关 $goIp")

        worker.execute {
            val iface = waitForClientIface(10000)
            if (iface == null) {
                Log.w(TAG, "等不到 p2p 组接口")
                notify("连上了但找不到组接口")
                return@execute
            }
            waitForIp(iface, 10000)
            clientIface = iface
            addDefaultRoute(iface, goIp)
            notify("网络共享已开启 · $iface -> $goIp")
        }
    }

    override fun onGroupCreated() {}

    override fun onFailure(op: String, reason: Int) {
        Log.w(TAG, "$op 失败 reason=$reason")
        connecting.set(false)
        notify("$op 失败（reason=$reason）")
    }

    /** 组接口名不固定，从 ip link 里按前缀找，排除常驻的 p2p0/p2p1。 */
    private fun waitForClientIface(timeoutMs: Long): String? {
        val re = Regex("""^\d+:\s+([^:@\s]+)""")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val names = sh("ip -o link show").lines().mapNotNull { re.find(it)?.groupValues?.get(1) }
            names.firstOrNull { it.startsWith("p2p-") && it != "p2p0" && it != "p2p1" }
                ?.let { return it }
            if (!sleepQuietly(500)) return null
        }
        return null
    }

    private fun waitForIp(iface: String, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val out = sh("ip -4 -o addr show $iface")
            Regex("""inet\s+(\d+\.\d+\.\d+\.\d+)/\d+""").find(out)
                ?.groupValues?.get(1)?.let { return it }
            if (!sleepQuietly(500)) return null
        }
        return null
    }

    private fun addDefaultRoute(iface: String, goIp: String) {
        sh("ip route add 192.168.49.0/24 dev $iface")
        sh("ip route add default via $goIp dev $iface")
        Log.i(TAG, "默认路由已加：default via $goIp dev $iface")
    }

    private fun removeRoute() {
        val iface = clientIface ?: return
        sh("ip route del default dev $iface")
        sh("ip route del 192.168.49.0/24 dev $iface")
        Log.i(TAG, "默认路由已撤（$iface）")
    }

    private fun sh(cmd: String): String = runCatching {
        // 走常驻会话，别再每次 su -c 现起一个 Magisk 的 app_process
        RootShell.exec(cmd, 15).trim()
    }.getOrElse {
        Log.w(TAG, "shell 失败: ${it.message}")
        ""
    }

    private fun notify(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "P2P 网络共享", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("安卓互联 · 网络共享")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        removeRoute()
        p2p.removeGroup()
        p2p.stop()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AndroidShareP2pClient"
        private const val CHANNEL = "androidshare_p2p_client"
        private const val NOTIF_ID = 7304
        /** 手机型号名里挑一段稳定片段做匹配 */
        private const val PHONE_HINT = "NX809J"
    }
}
