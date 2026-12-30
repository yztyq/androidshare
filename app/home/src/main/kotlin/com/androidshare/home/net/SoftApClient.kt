package com.androidshare.home.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import com.androidshare.home.NotifHub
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

    /** 连续几轮没接上热点。用来判断“对端把热点关了”，见看护循环里的 GIVE_UP_ROUNDS。 */
    private var failRounds = 0

    /** 连续几次扫描结果里都找不到对端热点。 */
    private var missing = 0

    /**
     * 对端热点还在不在。
     *
     * 这是判断“对端断开了”最快的依据：手机一点断开就 stop-softap，周围再也扫不到那个名字，
     * 而“连不上”这件事本身要等一段超时才成立。命令失败/输出为空时一律返回 true（当作还在），
     * 宁可多试一轮，也不要把“扫描被系统挡住”误判成“对端断开了”。
     */
    private fun apInScan(ssid: String): Boolean {
        sh("cmd wifi start-scan")
        if (!sleepQuietly(2_500)) return true
        val out = sh("cmd wifi list-scan-results")
        if (out.isBlank()) return true
        return out.contains(ssid)
    }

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
        startForeground(NOTIF_ID, NotifHub.build(this, NotifHub.text(false, false)))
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
                    // 先分清“没连上”和“热点已经没了”：对用户是两件事。
                    // 而且**先扫再连**能省掉一大截空等：热点都没了还去把三个候选挨个
                    // connect-network 试一遍，每轮白耗十几秒（实测断开后拖到 40 秒还在连）。
                    val want = creds(s).firstOrNull()?.ssid.orEmpty()
                    val gone = want.isNotBlank() && !apInScan(want)
                    if (gone) {
                        missing++
                        Log.w(TAG, "扫描结果里没有 $want（第 $missing 次）")
                        if (missing >= MISSING_ROUNDS) {
                            Log.i(TAG, "对端热点已消失，判定对端已断开：停止重连")
                            missing = 0
                            // 撤掉“想连”的愿望，前台 refresh 才不会又把这个服务拉起来。
                            s.wantChannel = false
                            AppState.apUp = false
                            runCatching {
                                startService(
                                    com.androidshare.home.LinkService.stopIntent(this),
                                )
                            }
                            stopSelf()
                            return@execute
                        }
                    } else {
                        missing = 0
                        connect(s)
                        if (!isConnected(s)) {
                            failRounds++
                            Log.w(TAG, "第 $failRounds 轮没连上热点")
                            // 兜底：扫描这条路也可能失败（系统限频、扫描被关、或输出为空
                            // 一律当“还在”），那就按“连续几轮都连不上”判，3 轮 ≈ 45 秒。
                            if (failRounds >= GIVE_UP_ROUNDS && !AppState.connected) {
                                Log.i(TAG, "连续 $failRounds 轮连不上，判定对端热点已关闭，停止重连")
                                failRounds = 0
                                s.wantChannel = false
                                AppState.apUp = false
                                runCatching {
                                    startService(com.androidshare.home.LinkService.stopIntent(this))
                                }
                                stopSelf()
                                return@execute
                            }
                        } else {
                            failRounds = 0
                            missing = 0
                        }
                    }
                } else {
                    failRounds = 0
                    missing = 0
                }
                val ip = currentIp()
                // 每条 `cmd wifi status` 都要 system_server 应答，peak 时段就是给整机添堵。
                // 已经接上了也还要看：系统随时可能把这个热点换掉，间隔放长到 30 秒即可。
                val wait = if (ip != null) CONNECTED_MS else RETRY_MS
                // 状态文案只由 LinkService（真实会话状态）写，这里别去覆盖：
                // 走家用 Wi-Fi 时本服务查不到热点 IP，一覆盖就会把「已连接」刷回「正在连接手机」。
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
    /**
     * 这一轮该试的热点凭据，顺序即优先级。
     *
     * 第一位是手机在"同意建连"时直接报过来的 (热点名, 口令)——真机实测，靠两端
     * 自己按 pairKey + 时间场次推，只要场次差一点或者服务重启换过一版口令，
     * 三个候选就会全部 connect-network 失败，界面永远"未连接"。手机既然已经把
     * 热点开起来了，用它的现值最省事；推不出来（老版本对端）才退回本地派生。
     */
    private fun creds(s: AppSettings): List<ApIdentity.Cred> {
        val out = ArrayList<ApIdentity.Cred>(4)
        val ssid = s.peerApSsid
        val pass = s.peerApPass
        if (ssid.isNotBlank() && pass.isNotBlank()) {
            out += ApIdentity.Cred(ssid, pass, 0L)
        }
        out += ApIdentity.candidates(store, ApIdentity.FALLBACK_SSID, s.apPassphrase)
        return out.distinctBy { it.ssid }
    }

    private fun connect(s: AppSettings) {
        val creds = creds(s)
        for (c in creds) {
            if (isConnectedOn(c.ssid)) return
            val out = sh("cmd wifi connect-network ${c.ssid} wpa2 ${c.pass}")
            Log.i(TAG, "connect-network ${c.ssid}（场次 ${c.session}）-> $out")
            if (out.contains("already", ignoreCase = true)) continue
            // 关联 + DHCP 通常 1–5 秒。原来是一律盲等 6 秒再看结果：连得上也要白等
            // 满 6 秒，连不上还得再等下一个候选的 6 秒。改成 300ms 轮询、8 秒封顶，
            // 连上的那一刻就往下走。
            val deadline = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < deadline) {
                if (isConnectedOn(c.ssid)) {
                    Log.i(TAG, "已接入 ${c.ssid}")
                    return
                }
                if (!sleepQuietly(300)) return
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
        val want = creds(s).map { it.ssid }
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

    private var ssidCacheAt = 0L
    private var ssidCache = ""

    /**
     * 当前连着的 Wi-Fi 名。
     *
     * `WifiManager.connectionInfo.ssid` 从 Android 13 起要位置权限，本机没授予时
     * 永远返回 `<unknown ssid>`——于是 [connect] 里刚连上就判"没连上"，转头去试下一个
     * 候选，把刚建好的关联又切走；看护循环也跟着每 15 秒抢一次 Wi-Fi。真机表现就是
     * "平板一直连不上手机热点、日志里三个候选轮流 connect-network"。
     * 读不到就退回 root 问一次系统（本机有 su），结果缓存 2.5 秒，避免 300ms 轮询里
     * 反复递 su。
     */
    private fun currentSsid(): String {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val raw = wm?.connectionInfo?.ssid ?: ""
        val fast = raw.trim('"')
        if (fast.isNotBlank() && !fast.contains("unknown", ignoreCase = true)) return fast

        val now = android.os.SystemClock.elapsedRealtime()
        if (now - ssidCacheAt < 2_500) return ssidCache
        ssidCacheAt = now
        ssidCache = runCatching {
            val out = sh("cmd wifi status")
            Regex("connected to \"([^\"]+)\"").find(out)?.groupValues?.get(1).orEmpty()
        }.getOrDefault("")
        if (ssidCache.isNotEmpty()) Log.i(TAG, "当前 SSID（root 读取）=$ssidCache")
        return ssidCache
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

    private fun buildNotification(text: String): Notification = NotifHub.build(this, text)

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AndroidShareSoftApCli"
        private const val CHANNEL = "androidshare_softap_client"
        private const val NOTIF_ID = NotifHub.ID

        /** 没接上时的重试间隔。 */
        private const val RETRY_MS = 15_000L

        /** 已经接上之后的看护间隔：系统随时可能把这个热点换成别的 Wi-Fi，30 秒内要能发现。 */
        private const val CONNECTED_MS = 30_000L

        /** 单条 root 命令上限，防止 su 卡住把看护线程挂死。 */
        private const val SHELL_TIMEOUT_SEC = 20L

        /** 连续多少轮连不上就判定对端热点已关闭（15 秒一轮 ≈ 45 秒）。 */
        private const val GIVE_UP_ROUNDS = 3

        /** 连续几次扫描不到对端热点就判“对端已断开”。两次是防一次扫描抖动。 */
        private const val MISSING_ROUNDS = 2
    }
}
