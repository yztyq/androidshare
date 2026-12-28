package com.androidshare.home.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.androidshare.home.AppSettings
import com.androidshare.home.LinkService
import com.androidshare.net.sleepQuietly
import com.androidshare.share.AppState
import java.io.BufferedReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 手机侧：用系统软 AP 把移动数据分给平板。
 *
 * 为什么不用 Wi-Fi Direct：这台机器的 P2P 被系统级的 com.zte.carmateservice
 * 攥着，WifiP2pServiceImpl 一直停在 P2pDisabledState，完整跑一轮
 * `cmd wifi set-wifi-enabled disabled -> enabled` 之后状态机记录一条不增，
 * 说明 WifiService 压根不往 WifiP2pService 下发 ENABLE_P2P。普通应用建不了组。
 *
 * 为什么不用 hidden SSID：SoftApConfiguration 本身有 HiddenSsid 字段，
 * dumpsys tethering 里能看到它，但 `cmd wifi start-softap` 不暴露这个参数，
 * hostapd_cli 的控制面又被封着（实测 PING command timed out），所以运行期改不了。
 *
 * 于是改用 MAC 白名单：SSID 是可见的，别人也能试着连，但转发层直接 DROP，
 * 连上也拿不到任何东西。白名单挂在 FORWARD 链最前面，先 ACCEPT 目标 MAC，
 * 再 DROP 掉 wlan2 进来的一切。
 */
class SoftApHostService : Service() {

    private val worker = Executors.newSingleThreadExecutor()
    private var apIface: String? = null
    private var whitelistApplied = false
    private var allowedMac: String = ""

    /** 当前实际生效的白名单目标，用来避免每轮看护都重写一遍规则。 */
    private var appliedMac: String = ""

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在开启热点"))
        val s = AppSettings(this)
        worker.execute {
            // 不是「开一次就完」：这台机器的软 AP 带 AutoShutdownEnabled=true，
            // 空转约 10 分钟就被系统关掉（实测走了一轮：热点自己没了、平板掉线）。
            // 所以这里是常驻看护——掉了重新顶上，每轮把 NAT 补齐（幂等）。
            while (!Thread.currentThread().isInterrupted) {
                if (!ensureApUp(s)) notify("热点未能开启，稍后重试")
                if (!sleepQuietly(WATCHDOG_MS)) return@execute
            }
        }
        return START_STICKY
    }

    /** 确保热点在跑、IP 拿到、NAT 与白名单就位。返回本轮是否成功。 */
    private fun ensureApUp(s: AppSettings): Boolean {
        var iface = apIface
        if (iface == null || !isApUp(iface)) {
            if (!startAp(s)) return false
            iface = waitForApIface(15000) ?: return false
            apIface = iface
        }
        waitForIp(iface, 15000)
        val upstream = upstreamIface() ?: return false
        applyNat(iface, upstream)
        applyWhitelist(iface, s.clientMac)

        // 对端地址不让人手抄：连上热点的客户端本来就写在 ARP 表里，
        // 这里把它交出去，上层点「通话/短信/网络」时直接用它建链路。
        val peers = learnedPeers(iface)
        val apIp = firstIpv4(iface) ?: "?"
        val picked = peers.firstOrNull()
        if (picked != null) {
            if (AppState.peerIp != picked.first) {
                Log.i(TAG, "对端地址 → ${picked.first}（${picked.second}）")
                // 已经连着旧地址的链路换到新地址重连
                LinkService.reconnect(this, picked.first, s.port)
            }
            AppState.peerIp = picked.first

            // 用户点过卡片就一直算"想连"：对端晚一点接进来也照样能自动连上，
            // 不用人回到首页再点一次。LinkService 自己会忽略重复启动。
            if (s.wantChannel && !AppState.connected) {
                runCatching {
                    startForegroundService(LinkService.startIntent(this, picked.first, s.port))
                }.onFailure { Log.w(TAG, "起链路服务失败：${it.message}") }
            }
        } else if (AppState.peerIp.isNotEmpty()) {
            // ARP 条目过期（对方掉线）：保留旧值不主动清，避免抖动时链路来回重连
            Log.i(TAG, "ARP 表暂无客户端，沿用上次地址 ${AppState.peerIp}")
        }

        val who = appliedMac.ifEmpty { "等待客户端接入" }
        Log.i(TAG, "热点就绪 iface=$iface ip=$apIp 上游=$upstream 白名单=$who 对端=${AppState.peerIp.ifEmpty { "?" }}")
        notify("热点已开 · $apIp · $who")
        return true
    }

    private fun isApUp(iface: String): Boolean =
        sh("dumpsys tethering | grep '$iface - TetheredState'").isNotBlank()

    /** 上游数据口：问内核去 8.8.8.8 从哪个接口出。换 SIM 时接口名会变，不能写死 rmnet_data2。 */
    private fun upstreamIface(): String? =
        Regex("""dev\s+(\S+)""")
            .find(sh("ip route get 8.8.8.8"))
            ?.groupValues?.get(1)

    /**
     * 系统 tethering 在这台机器上没把 NAT 挂上：热点起来、平板也拿到 172.16.242.159，
     * 但 ip_forward=0、tetherctrl_nat_POSTROUTING 是空链，只能 ping 通红魔自己、上不了网。
     * 补上转发、MASQUERADE 和双向 FORWARD 之后 8.8.8.8 与域名都通（实测 0% 丢包）。
     * 全部幂等，重复执行安全。
     */
    private fun applyNat(iface: String, upstream: String) {
        sh("echo 1 > /proc/sys/net/ipv4/ip_forward")
        sh("iptables -t nat -D tetherctrl_nat_POSTROUTING -o $upstream -j MASQUERADE")
        sh("iptables -t nat -A tetherctrl_nat_POSTROUTING -o $upstream -j MASQUERADE")
        sh("iptables -D FORWARD -i $iface -o $upstream -j ACCEPT")
        sh("iptables -A FORWARD -i $iface -o $upstream -j ACCEPT")
        sh("iptables -D FORWARD -i $upstream -o $iface -j ACCEPT")
        sh("iptables -A FORWARD -i $upstream -o $iface -j ACCEPT")
    }

    private fun startAp(s: AppSettings): Boolean {
        // 先清掉上一次可能残留的热点，否则 start 会因为已经在跑而返回失败
        sh("cmd wifi stop-softap")
        if (!sleepQuietly(800)) return false
        val out = sh("cmd wifi start-softap ${AppSettings.AP_SSID} wpa2 ${s.apPassphrase} -b 2")
        Log.i(TAG, "start-softap -> $out")
        return !out.contains("Invalid args") && !out.contains("Exception")
    }

    /** 热点接口名不固定（这台是 wlan2），按 ip link 里 UP 而 wlan0 之外的 wlan 找。 */
    private fun waitForApIface(timeoutMs: Long): String? {
        val re = Regex("""^\d+:\s+([^:@\s]+)""")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val lines = sh("ip -o link show").lines()
            val up = lines.mapNotNull { line ->
                val name = re.find(line)?.groupValues?.get(1) ?: return@mapNotNull null
                if (!name.startsWith("wlan") || name == "wlan0") return@mapNotNull null
                if (!line.contains("state UP") && !line.contains("LOWER_UP")) return@mapNotNull null
                name
            }
            up.firstOrNull()?.let { return it }
            if (!sleepQuietly(600)) return null
        }
        return null
    }

    private fun waitForIp(iface: String, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            firstIpv4(iface)?.let { return it }
            if (!sleepQuietly(500)) return null
        }
        return null
    }

    private fun firstIpv4(iface: String): String? =
        Regex("""inet\s+(\d+\.\d+\.\d+\.\d+)/\d+""")
            .find(sh("ip -4 -o addr show $iface"))
            ?.groupValues?.get(1)

    /**
     * 白名单：FORWARD 链最前面先放行目标 MAC，再把 ap 进来的其他流量全丢。
     *
     * 顺序必须显式指定位置。`iptables -I` 是插到链首，若按「回程 ACCEPT → MAC ACCEPT → DROP」
     * 依次插入，结果是 [DROP, MAC, ACCEPT] —— DROP 跑到第一位，白名单设备照样被丢。
     * 所以固定成：位置 1 = MAC ACCEPT，位置 2 = 其余 DROP，位置 3 = 回程 ACCEPT。
     */
    private fun applyWhitelist(iface: String, mac: String) {
        // 两端装的是同一个 APK，客户端不该让人手抄 MAC。
        // 配置里没填就自动认：从 ARP 表取当前挂在热点上的客户端，谁先连谁被信任；
        // 配置里填了则以配置为准（换设备、排查时手动钉死用）。
        val target = mac.ifBlank { learnedClients(iface).firstOrNull().orEmpty() }
        if (target.isBlank()) {
            if (appliedMac.isNotBlank()) {
                clearWhitelist(iface)
                appliedMac = ""
            }
            Log.i(TAG, "还没有客户端连上来，暂不限制")
            return
        }
        if (target == appliedMac && whitelistPresent(iface)) return
        clearWhitelist(iface)
        sh("iptables -I FORWARD 3 -o $iface -j ACCEPT")
        sh("iptables -I FORWARD 2 -i $iface -j DROP")
        sh("iptables -I FORWARD 1 -i $iface -m mac --mac-source $target -j ACCEPT")
        allowedMac = target
        appliedMac = target
        whitelistApplied = true
        val how = if (mac.isBlank()) "自动信任首个客户端" else "按配置"
        Log.i(TAG, "白名单已生效：$target（$how），其余 $iface 流量丢弃")
    }

    /** ARP 表里当前连着热点的客户端 MAC。 */
    private fun learnedClients(iface: String): List<String> =
        Regex("""lladdr\s+([0-9a-fA-F:]{17})""")
            .findAll(sh("ip neigh show dev $iface"))
            .map { it.groupValues[1].lowercase() }
            .distinct()
            .toList()

    /**
     * ARP 表里客户端的 (IP, MAC)。
     *
     * `ip neigh show` 一行长这样：`172.16.242.159 dev wlan2 lladdr 2a:fb:... REACHABLE`，
     * 失败态（FAILED/INCOMPLETE）的行没有 lladdr，正则不匹配自然被剔除。
     */
    private fun learnedPeers(iface: String): List<Pair<String, String>> =
        Regex("""^(\d+\.\d+\.\d+\.\d+)\s+dev\s+\S+\s+lladdr\s+([0-9a-fA-F:]{17})""", RegexOption.MULTILINE)
            .findAll(sh("ip neigh show dev $iface"))
            .map { it.groupValues[1] to it.groupValues[2].lowercase() }
            .distinctBy { it.second }
            .toList()

    private fun whitelistPresent(iface: String): Boolean {
        val dump = sh("iptables -S FORWARD")
        return dump.contains("-i $iface -m mac --mac-source $allowedMac -j ACCEPT") &&
            dump.contains("-i $iface -j DROP")
    }

    /**
     * 清掉本服务留下的白名单规则。
     *
     * 不能靠内存标志：进程重启后 `whitelistApplied` 是 false，直接 return 的话，
     * 上一轮写进内核的旧 MAC 规则会一直留着 —— 实测把白名单改成假 MAC 之后，
     * 旧的真相 MAC 规则仍在表里、平板照样上网。所以每次按 `iptables -S` 的实际
     * 内容回删，只删形状完全对得上的，不碰 vendor 规则。
     */
    private fun clearWhitelist(iface: String) {
        val dump = sh("iptables -S FORWARD")
        Regex("""-A FORWARD -i $iface -m mac --mac-source (\S+) -j ACCEPT""")
            .findAll(dump)
            .map { it.groupValues[1] }
            .toList()
            .forEach { mac ->
                sh("iptables -D FORWARD -i $iface -m mac --mac-source $mac -j ACCEPT")
            }
        repeat(3) { sh("iptables -D FORWARD -i $iface -j DROP") }
        repeat(3) { sh("iptables -D FORWARD -o $iface -j ACCEPT") }
        allowedMac = ""
        appliedMac = ""
        whitelistApplied = false
    }

    /**
     * 跑一条 root 命令，带 20 秒超时。
     *
     * 不设界很危险：Magisk 万一弹授权框、或者 cmd wifi 卡住，线程就永久挂在
     * p.waitFor() 上，看护循环从此不动，表现为「热点关了再也不回来」。
     * 这些命令输出都很短，先等退出再读流不会撑满管道缓冲。
     */
    private fun sh(cmd: String): String = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        if (!p.waitFor(SHELL_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            Log.w(TAG, "shell 超时: $cmd")
        }
        val out = p.inputStream.bufferedReader().use(BufferedReader::readText)
        out.trim()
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
                NotificationChannel(CHANNEL, "软 AP 网络共享", NotificationManager.IMPORTANCE_LOW)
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
        // 先掐掉看护线程，再关热点：反过来的话看护线程会把刚关掉的热点又拉起来。
        worker.shutdownNow()
        val iface = apIface
        // 清理丢到独立线程：onDestroy 跑在主线程，同步执行一串 iptables 会直接 ANR。
        Thread {
            if (iface != null) clearWhitelist(iface)
            sh("cmd wifi stop-softap")
        }.start()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AndroidShareSoftAp"
        private const val CHANNEL = "androidshare_softap"
        private const val NOTIF_ID = 7305

        /** 看护周期。自动认客户端也靠它：平板连上来后最多这么久就被信任放行。 */
        private const val WATCHDOG_MS = 15_000L

        /** 单条 root 命令的上限，防止 su 卡住把看护线程挂死。 */
        private const val SHELL_TIMEOUT_SEC = 20L
    }
}
