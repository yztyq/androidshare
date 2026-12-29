package com.androidshare.home.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.IBinder
import android.util.Log
import com.androidshare.home.AppSettings
import com.androidshare.home.Role
import com.androidshare.net.sleepQuietly
import com.androidshare.pair.PairStore
import com.androidshare.share.AppState
import java.io.BufferedReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 平板侧：加入手机的软 AP，并把整机流量交给它。
 *
 * 为什么不用 WifiNetworkSpecifier：它是应用级的，只有发起请求的那个应用的流量会走它，
 * 系统里其他应用照旧走默认出口，做不到「整台平板借手机上网」。
 *
 * 为什么最终不靠 WifiNetworkSuggestion 自动连：实测在这台平板（TB375FC / ColorOS 17 移植）
 * 上，普通应用提交的建议只会进「网络建议」列表，不会自动接入 —— 服务起来了、
 * 建议也提交成功，但 cmd wifi status 仍是 "Wifi is not connected"。
 * 所以真正的接入动作走 root：`cmd wifi connect-network`（实测 15 秒内连上、拿到 172.16.242.159）。
 * 建议仍然保留提交，作用是让系统记住这个 SSID 的安全性，不指望它自己连。
 */
class SoftApClient : Service() {

    private val worker = Executors.newSingleThreadExecutor()

    /** 手机端热点名/口令来自它的 pairKey，本机用同一次配对的记录算出同一个。 */
    private val store by lazy { PairStore(this) }

    /**
     * 角色自校验：接热点只属于平板（使用方）。
     *
     * 手机要是也跑这份服务，它会拿同一份 pairKey 算出自己的热点名去连自己，
     * 连不上还会每 15 秒重试一次，白白拖着一条线程和一个前台服务。
     */
    override fun onCreate() {
        super.onCreate()
        if (!Role.isPad(this)) {
            Log.w(TAG, "本机是 PHONE 角色，热点客户端不该在这里起，退场")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在接入热点"))
        val s = AppSettings(this)
        suggest(s)
        worker.execute {
            // 常驻看护，**连上也不退场**。
            //
            // 以前这里一旦 AppState.connected 就 stopSelf()：链路通了就没人再看 Wi-Fi 了。
            // 可系统会把"看起来没网"的热点判成差网络，自动切回家用路由器（实测
            // HUAWEI-XN7NWR_HiLink），一切走就 ENETUNREACH，界面就"连着一会又未连接"。
            // 所以看护得一直在，掉了马上抢回来。
            while (!Thread.currentThread().isInterrupted) {
                // Wi-Fi 关着的时候 connect-network 一定失败，界面就永远"等待对方连接"。
                // 实测平板被关过 Wi-Fi（Wifi is disabled），点建立连接毫无反应，只能手动去设置里开。
                if (!wifiEnabled()) enableWifi()
                if (!isConnected(s)) {
                    connect(s)
                }
                val ip = currentIp()
                // 每条 `cmd wifi status` 都要 system_server 应答，peak 时段就是给整机添堵。
                // 已经接上了也还要看：系统随时可能把这个热点换掉，间隔放长到 30 秒即可。
                val wait = if (ip != null) CONNECTED_MS else RETRY_MS
                notify(if (ip != null) "已接入热点 · $ip" else "正在接入热点")
                if (!sleepQuietly(wait)) return@execute
            }
        }
        return START_STICKY
    }

    /**
     * 依次尝试候选凭据接入。
     *
     * 热点名/口令每 30 分钟换一场，而两端时钟不一定刚好同场（差几分钟、或正跨过整点），
     * 所以按"当前场 → 上一场 → 下一场"逐个试：连错的口令只会失败，不会有什么副作用。
     * 每个候选之间给足时间让系统真正去关联，别三条命令挤在一秒里发完。
     */
    private fun connect(s: AppSettings) {
        val creds = ApIdentity.candidates(store, ApIdentity.FALLBACK_SSID, s.apPassphrase)
        for (c in creds) {
            if (isConnectedOn(c.ssid)) return
            val out = sh("cmd wifi connect-network ${c.ssid} wpa2 ${c.pass}")
            Log.i(TAG, "connect-network ${c.ssid}（场次 ${c.session}）-> $out")
            if (out.contains("already", ignoreCase = true)) continue
            // 关联 + DHCP + 认证通常 3–10 秒；给 6 秒再问一次，连上了就不再试下一个。
            if (!sleepQuietly(6000)) return
            if (isConnectedOn(c.ssid)) {
                Log.i(TAG, "已接入 ${c.ssid}")
                return
            }
        }
    }

    private fun suggest(s: AppSettings) {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val creds = ApIdentity.candidates(store, ApIdentity.FALLBACK_SSID, s.apPassphrase)
        val list = creds.map { c ->
            WifiNetworkSuggestion.Builder()
                .setSsid(c.ssid)
                .setWpa2Passphrase(c.pass)
                .setIsAppInteractionRequired(false)
                // 不写这一句，建议出来的网络默认是"计费网络"。
                // 系统会因此给这条 Wi-Fi 打低分（实测 WifiInfo "Metered hint: true, score: 60"），
                // 一有机会就切回家用路由器 —— 就是"连上一会又未连接"的根因。
                .setIsMetered(false)
                .build()
        }
        // 同名建议重复添加会失败，先按完全相同的字段移除一次
        runCatching { wm.removeNetworkSuggestions(list) }
            .onFailure { Log.w(TAG, "移除旧建议失败: ${it.message}") }
        val status = wm.addNetworkSuggestions(list)
        Log.i(TAG, "addNetworkSuggestions ${list.size} 条 -> $status（0 = 成功）")
    }

    /**
     * 三个状态判断全部走系统 API，不碰 root。
     *
     * 以前这里每条都 `cmd wifi status`，等于每轮看护给 Magisk 递两次 su。
     * 这些信息普通权限就能读：Wi-Fi 开关看 WifiManager，连没连上看 connectionInfo 的
     * SSID，本机地址遍历一遍网卡。root 只在真的要 `connect-network` 时用一次。
     */
    private fun isConnected(s: AppSettings): Boolean {
        val want = ApIdentity.candidates(store, ApIdentity.FALLBACK_SSID, s.apPassphrase)
            .map { it.ssid }
        val ssid = currentSsid()
        // 链路已经通了就一律认"已连接"，哪怕当前挂的不是热点。
        //
        // 实测：平板连在家用路由器上、链路直连手机 192.168.3.108:7303 明明能用，
        // 这里因为 ssid 不在热点候选里返回 false，看护每 15 秒发一次 connect-network
        // 把 Wi-Fi 从家用路由器上抢下来，抢一次链路断一次 —— 就是"连着一会又未连接"。
        if (AppState.connected) return true
        if (ssid.isNotBlank()) return ssid in want
        // 读不到（Android 13 起读 SSID 要位置权限，可能被系统挡掉）：只信链路状态。
        // 链路通了就说明热点是好的，不用再去连一次；没通才值得试。
        // 这里刻意不看网段：软 AP 的网段是会变的（实测同一台机器从 172.16.242.x
        // 换到过 10.108.235.x），把网段前缀写死迟早误判。
        return AppState.connected
    }

    private fun isConnectedOn(ssidWant: String): Boolean = currentSsid() == ssidWant

    /** 当前连着的 Wi-Fi 名；读不到（没权限/没连）返回空串。 */
    private fun currentSsid(): String {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val raw = wm?.connectionInfo?.ssid ?: ""
        val ssid = raw.trim('"')
        return if (ssid.isNotBlank() && !ssid.contains("unknown", ignoreCase = true)) ssid else ""
    }

    private fun wifiEnabled(): Boolean {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return wm?.isWifiEnabled == true
    }

    private fun enableWifi() {
        // setWifiEnabled 在普通 App 上受限制（Android 10+），root 下用 shell 命令才靠得住。
        // 只在 Wi-Fi 确实关着时才走这一次，不是每轮都跑。
        val a = sh("cmd wifi set-wifi-enabled enabled")
        Log.i(TAG, "打开 Wi-Fi -> $a")
        if (!wifiEnabled()) {
            runCatching {
                (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                    ?.isWifiEnabled = true
            }
        }
        sleepQuietly(1500)
    }

    /** 本机 wlan 上的 IPv4；免 root，遍历网卡即可。 */
    private fun currentIp(): String? = try {
        var found: String? = null
        for (n in java.net.NetworkInterface.getNetworkInterfaces()) {
            val name = n.name ?: continue
            if (!n.isUp || n.isLoopback || !name.startsWith("wlan")) continue
            for (a in n.inetAddresses) {
                if (a is java.net.Inet4Address && !a.isLoopbackAddress) {
                    found = a.hostAddress
                    break
                }
            }
            if (found != null) break
        }
        found
    } catch (_: Throwable) {
        null
    }

    /**
     * 走 [RootShell] 常驻会话。
     *
     * 这条尤其要紧：Magisk 的 `su` 每被调一次就 fork 一个
     * `content call ... magisk.provider` 的 app_process（吃满一个核），
     * 而这个服务是每轮看护都要跑两三条命令的常驻循环。
     */
    private fun sh(cmd: String): String = RootShell.exec(cmd, SHELL_TIMEOUT_SEC).trim()

    private var lastNotif = ""

    private fun notify(text: String) {
        // 内容没变就别再 notify：每刷一次都要走通知栏重绘，白占主线程。
        if (text == lastNotif) return
        lastNotif = text
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "软 AP 接入", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("安卓互联 · 网络共享")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AndroidShareSoftApCli"
        private const val CHANNEL = "androidshare_softap_client"
        private const val NOTIF_ID = 7306

        /** 没接上时的重试间隔。 */
        private const val RETRY_MS = 15_000L

        /** 已经接上之后的看护间隔：系统随时可能把这个热点换成别的 Wi-Fi，30 秒内要能发现。 */
        private const val CONNECTED_MS = 30_000L

        /** 单条 root 命令上限，防止 su 卡住把看护线程挂死。 */
        private const val SHELL_TIMEOUT_SEC = 20L
    }
}
