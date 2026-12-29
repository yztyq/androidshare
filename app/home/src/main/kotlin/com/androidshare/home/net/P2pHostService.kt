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

/**
 * 红魔侧：Wi-Fi Direct Group Owner + 系统 NAT。
 *
 * 与软 AP 的区别：P2P 不广播 SSID，对端必须主动发现并邀请才能进组，
 * 同一空间里别人扫不到。代价是客户端侧要自己改默认路由（见 P2pClient）。
 */
class P2pHostService : Service(), P2pLink.Listener {

    private lateinit var p2p: P2pLink
    private val worker = Executors.newSingleThreadExecutor()
    private var groupIface: String? = null
    private var natReady = false

    override fun onCreate() {
        super.onCreate()
        p2p = P2pLink(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在建立 Wi-Fi Direct 组"))
        p2p.start(this)
        p2p.createGroup()
        return START_STICKY
    }

    override fun onGroupCreated() {
        Log.i(TAG, "组已建，等 p2p 接口出现")
        worker.execute {
            val iface = waitForGroupIface(8000)
            if (iface == null) {
                Log.w(TAG, "8 秒内没等到 p2p 组接口")
                notify("建组成功但接口未出现")
                return@execute
            }
            groupIface = iface
            Log.i(TAG, "P2P 组接口 = $iface")
            applyNat(iface)
            natReady = true
            notify("网络共享已开启 · $iface")
        }
    }

    override fun onConnection(info: WifiP2pInfo?) {
        if (info?.groupFormed != true) return
        Log.i(TAG, "组已形成 owner=${info.isGroupOwner} addr=${info.groupOwnerAddress?.hostAddress}")
        if (info.isGroupOwner && groupIface != null && !natReady) {
            worker.execute { applyNat(groupIface!!) }
        }
    }

    override fun onPeers(peers: List<WifiP2pDevice>) {
        Log.i(TAG, "发现 ${peers.size} 个对端")
    }

    override fun onP2pAvailable(available: Boolean) {
        if (!available) notify("Wi-Fi Direct 不可用，请先打开 Wi-Fi")
    }

    override fun onFailure(op: String, reason: Int) {
        Log.w(TAG, "$op 失败 reason=$reason")
        notify("$op 失败（reason=$reason）")
    }

    /** 轮询 ip link，找到组接口名。不同机型可能叫 p2p-p2p0-0 / p2p-wlan0-0。 */
    private fun waitForGroupIface(timeoutMs: Long): String? {
        val re = Regex("""^\d+:\s+([^:@\s]+)""")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val names = sh("ip -o link show").lines().mapNotNull { line ->
                re.find(line)?.groupValues?.get(1)
            }
            names.firstOrNull { it.startsWith("p2p-") }?.let { return it }
            if (!sleepQuietly(500)) return null
        }
        return null
    }

    private fun applyNat(iface: String) {
        sh("echo 1 > /proc/sys/net/ipv4/ip_forward")
        // 幂等：先删旧规则再插
        sh("iptables -t nat -D POSTROUTING -s 192.168.49.0/24 ! -o $iface -j MASQUERADE")
        sh("iptables -t nat -D PREROUTING -s 192.168.49.0/24 -p udp --dport 53 -j DNAT --to-destination 223.5.5.5:53")
        sh("iptables -t nat -A POSTROUTING -s 192.168.49.0/24 ! -o $iface -j MASQUERADE")
        sh("iptables -t nat -A PREROUTING -s 192.168.49.0/24 -p udp --dport 53 -j DNAT --to-destination 223.5.5.5:53")
        Log.i(TAG, "NAT + DNS 劫持已就位（$iface）")
    }

    private fun teardown() {
        val iface = groupIface ?: return
        sh("iptables -t nat -D POSTROUTING -s 192.168.49.0/24 ! -o $iface -j MASQUERADE")
        sh("iptables -t nat -D PREROUTING -s 192.168.49.0/24 -p udp --dport 53 -j DNAT --to-destination 223.5.5.5:53")
        Log.i(TAG, "NAT 规则已撤（$iface）")
    }

    private fun sh(cmd: String): String = runCatching {
        // 走常驻会话：P2P 这条路已废弃，但别再留一处处处 fork Magisk 进程的写法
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
        teardown()
        p2p.removeGroup()
        p2p.stop()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AndroidShareP2pHost"
        private const val CHANNEL = "androidshare_p2p"
        private const val NOTIF_ID = 7303
    }
}
