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

    /** 连续几轮没接上热点。用来判断“对端把热点关了”，见看护循环里的 JOIN_FAIL_ROUNDS。 */
    private var failRounds = 0

    /** 上次提交网络建议用的凭据指纹；一样就不重复提交，见 [onStartCommand]。 */
    private var lastSuggestSig: String? = null

    /**
     * 当前这条 Wi-Fi 是不是本次对接的那个热点。
     *
     * 这是"连着"的唯一判据（用户 2026-12-30 定的口径：**平板没连上这次对接的 Wi-Fi 就是断开**）。
     * 以前用 `cmd wifi start-scan` 扫不到就判断开，实测会误伤：关个投屏、系统限频一次扫描，
     * 就被当成"对端把热点关了"，把好好的连接收掉。
     */
    private fun joinedAny(s: AppSettings): Boolean {
        val cur = currentSsid()
        if (cur.isBlank()) return false
        return wanted(s).any { it == cur }
    }

    /** 本次对接的热点名，按优先级（手机报来的现值 → 本地派生）。 */
    private fun wanted(s: AppSettings): List<String> =
        creds(s).map { it.ssid }.filter { it.isNotBlank() }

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
        // 网络建议只在凭据变化时提交一次。
        //
        // 前台 refresh() 每 8 秒会把这个服务再 start 一次（`wantChannel && !connected` 时补一脚），
        // 而每次 onStartCommand 都 removeNetworkSuggestions + addNetworkSuggestions，等于让
        // Wi-Fi 子系统反复重建建议表 —— 系统进程那边每 8 秒被拖一次，平板本来内存就紧。
        // 建议提交一次就够，系统自己会记住；凭据（热点名/口令）换了才需要重来。
        val sig = creds(s).joinToString("|") { it.ssid + "," + it.pass }
        if (sig != lastSuggestSig) {
            lastSuggestSig = sig
            runCatching { suggest(s) }
                .onFailure { Log.w(TAG, "提交网络建议失败：${it.message}") }
        }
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
                // 判据只有一条：现在还挂不挂在那次对接的热点上。
                // 7303 通道、投屏这些都不是连接本身 —— 它们断了只该重连，不该把接入收掉。
                if (joinedAny(s)) {
                    failRounds = 0
                    if (!AppState.apJoined) {
                        AppState.apJoined = true
                        AppState.apUp = true
                        Log.i(TAG, "已挂在本次热点上：${currentSsid()}")
                    }
                    val wait = if (AppState.connected) CONNECTED_MS else RETRY_MS
                    if (!sleepQuietly(wait)) return@execute
                    continue
                }

                // 没挂上：先试着连回来（可能是系统把 Wi-Fi 切到家里那个路由上了）
                AppState.apJoined = false
                connect(s)
                if (joinedAny(s)) {
                    failRounds = 0
                    AppState.apJoined = true
                    AppState.apUp = true
                    Log.i(TAG, "重新接上 ${currentSsid()}")
                    if (!sleepQuietly(CONNECTED_MS)) return@execute
                    continue
                }

                val cur = currentSsid()
                if (cur.isBlank()) {
                    // 读不到当前 SSID（位置权限被挡、正在切换、扫描被限频）——
                    // 属于"不知道"，不是"断了"，这一轮不计数。
                    Log.w(TAG, "读不到当前 SSID，本轮不判定")
                    if (!sleepQuietly(RETRY_MS)) return@execute
                    continue
                }
                val want = wanted(s).firstOrNull().orEmpty()
                failRounds++
                Log.w(TAG, "第 $failRounds 轮没连上 $want（当前 $cur）")
                if (failRounds >= JOIN_FAIL_ROUNDS) {
                    Log.i(TAG, "连续 $failRounds 轮没连上 $want，判定对端热点已关，断开")
                    failRounds = 0
                    // 撤掉“想连”的愿望，前台 refresh 才不会又把这个服务拉起来。
                    s.wantChannel = false
                    AppState.apUp = false
                    AppState.apJoined = false
                    runCatching {
                        startService(com.androidshare.home.LinkService.stopIntent(this))
                    }
                    stopSelf()
                    return@execute
                }
                if (!sleepQuietly(RETRY_MS)) return@execute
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
            // 满 6 秒，连不上还得再等下一个候选的 6 秒。改成 300ms 轮询、4 秒封顶：
            // 热点被关掉时，三个候选串起来也不会把"判断开"这一轮拖到一分钟以上。
            val deadline = System.currentTimeMillis() + 4_000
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
        // 服务被收掉（用户断开、对端关热点、进程被杀）就不是"挂着"了，
        // 别让界面拿一个陈旧的真值继续显示已连接。
        AppState.apJoined = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AndroidShareSoftApCli"
        private const val CHANNEL = "androidshare_softap_client"
        private const val NOTIF_ID = NotifHub.ID

        /** 没接上时的重试间隔。热点被关掉后靠这个轮次攒够证据，太快会误判。 */
        private const val RETRY_MS = 8_000L

        /** 已经接上之后的看护间隔：系统随时可能把这个热点换成别的 Wi-Fi，30 秒内要能发现。 */
        private const val CONNECTED_MS = 30_000L

        /** 单条 root 命令上限，防止 su 卡住把看护线程挂死。 */
        private const val SHELL_TIMEOUT_SEC = 20L

        /**
         * 连续多少轮"没能挂在本次热点上"就判定对端已断开。
         *
         * 只看 Wi-Fi 关联：这是用户定的口径，也是唯一不会误伤的判据。一轮最长约
         * 3 个候选 × 4 秒 + 8 秒间隔 ≈ 20 秒，3 轮 ≈ 40–60 秒判定，宁可慢一点也不乱断。
         */
        private const val JOIN_FAIL_ROUNDS = 3
    }
}
