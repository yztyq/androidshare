package com.androidshare.home.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.androidshare.home.AppSettings
import com.androidshare.home.FileLog
import com.androidshare.home.Role
import com.androidshare.net.sleepQuietly
import com.androidshare.pair.PairStore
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

    /** 当前活动设备的配对记录；热点名和口令都由它的 pairKey 派生。 */
    private val store by lazy { PairStore(this) }

    /** 当前实际生效的白名单目标，用来避免每轮看护都重写一遍规则。 */
    private var appliedMac: String = ""

    /**
     * 角色自校验：热点宿主只属于手机（提供方）。
     *
     * 平板这边以前也会被拉起这份服务（点"建通道"时无条件起），结果平板自己开热点、
     * 又去连手机的热点，两条路同时在跑，状态互相覆盖。这里不符就退场。
     */
    override fun onCreate() {
        super.onCreate()
        if (!Role.isPhone(this)) {
            FileLog.w(TAG, "本机是 PAD 角色，热点宿主不该在这里起，退场")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在开启热点"))
        val s = AppSettings(this)
        worker.execute {
            // 不是「开一次就完」：这台机器的软 AP 带 AutoShutdownEnabled=true，
            // 空转约 10 分钟就被系统关掉（实测走了一轮：热点自己没了、平板掉线）。
            // 所以这里是常驻看护——掉了重新顶上，每轮把 NAT 补齐（幂等）。
            while (!Thread.currentThread().isInterrupted) {
                if (!ensureApUp(s)) notify("热点未能开启，稍后重试")
                // 每轮 ensureApUp 要问 `dumpsys tethering` 和 `cmd wifi`，全是找 system_server
                // 要答案，频率太高就是往整机的负载上加码（这台平板内存本来就吃紧）。
                // 通道已经连上时说明一切正常，把间隔拉开；还没连上才按 15 秒盯。
                val settled = AppState.connected && AppState.apUp
                if (!sleepQuietly(if (settled) SETTLED_MS else WATCHDOG_MS)) return@execute
            }
        }
        return START_STICKY
    }

    /** 确保热点在跑、IP 拿到、NAT 与白名单就位。返回本轮是否成功。 */
    private fun ensureApUp(s: AppSettings): Boolean {
        // 热点名/口令按 30 分钟一场轮换（见 Pairing.AP_ROTATE_MS）：换了活动设备、
        // 或者跨到了下一场，名字都会变。老热点还在跑的时候不能直接认领——平板是
        // 拿着**新名字**去找的，认领了老热点它永远找不到，界面就一直在"等待对方连接"。
        // 但正在通话/投屏时不能为了换个名字把对端踢下线：那正好是用户在用的时候。
        // 所以"有人连着"就先沿用旧名字，等这一轮业务结束、看护循环再轮换。
        val want = ApIdentity.ssid(store)
        val busy = AppState.connected || AppState.casting || AppState.mirroring
        if (s.apSsidInUse.isNotBlank() && s.apSsidInUse != want && !busy) {
            FileLog.i(TAG, "热点名 ${s.apSsidInUse} → $want，重建热点")
            sh("cmd wifi stop-softap")
            s.apSsidInUse = ""
            apIface = null
            if (!sleepQuietly(800)) return false
        }

        var iface = apIface
        if (iface == null || !isApUp(iface)) {
            // 服务被系统重启、App 重装之后，内存里的接口名丢了，但热点可能还在跑
            // （平板正连着）。这时候直接走 startAp 会先 stop-softap，把对端踢下线；
            // 更糟的是"已在运行"时 start 返回失败，整轮 ensureApUp 直接 return false，
            // 后面的 ARP 学习永远不执行 —— 界面就一直卡在"等对端"。
            // 所以先认领现成的 AP 接口，认不出来才重新开。
            iface = adoptExistingAp()
            if (iface != null) FileLog.i(TAG, "认领已有热点接口 $iface")
        }
        if (iface == null) {
            if (!startAp(s)) return false
            val got = waitForApIface(15000)
            if (got == null) {
                FileLog.w(TAG, "start-softap 之后 15s 仍没拿到热点接口")
                // 名字可能压根没被系统接受（比如旧版本带连字符的 SSID 会被
                // `cmd wifi start-softap` 的 argparse 当成选项而失败）。不清掉它，
                // 下一轮就会以为"热点已经是我要的这个名字"而跳过重建，永远起不来。
                s.apSsidInUse = ""
                return false
            }
            iface = got
        }
        apIface = iface
        waitForIp(iface, 15000)
        val upstream = upstreamIface()
        if (upstream == null) {
            FileLog.w(TAG, "查不到上游接口（ip route get 8.8.8.8 为空）")
            return false
        }
        applyNat(iface, upstream)
        applyWhitelist(iface, s.clientMac)

        // 对端地址不让人手抄：连上热点的客户端本来就写在 ARP 表里，
        // 这里把它交出去，上层点「通话/短信/网络」时直接用它建链路。
        val peers = learnedPeers(iface)
        val apIp = firstIpv4(iface) ?: "?"
        // 记下热点地址：蓝牙里要向对端报"连我哪个地址"，报 wlan0（上游 Wi-Fi）
        // 是错的，对端根本到不了那个网段。
        if (apIp != "?" && AppState.apIp != apIp) AppState.apIp = apIp
        val picked = peers.firstOrNull()
        if (picked != null) {
            if (AppState.peerIp != picked.first) {
                FileLog.i(TAG, "对端地址 → ${picked.first}（${picked.second}）")
            }
            AppState.peerIp = picked.first
            // 地址也落进设置：App 进程重启后 AppState 就是空的，而投屏卡片、采集服务
            // 都从 settings.host 取地址。只记在内存里，重开一次 App 就会退化成
            // "热点开着、平板连着，点投屏却提示等对端"。
            if (s.host != picked.first) s.host = picked.first

            // 这里刻意**不**去起 LinkService 连对端。
            // 通信共享的方向已经统一成"平板连手机的 7303"：平板一接进热点就会自己
            // 拿网关地址连过来。热点宿主再主动出连一次，等于同一对设备上开两个方向，
            // 两条链路抢同一个 AppState，表现就是点一下卡住、界面状态来回跳。
        } else if (AppState.peerIp.isNotEmpty()) {
            // ARP 条目过期（对方掉线）：保留旧值不主动清，避免抖动时链路来回重连
            FileLog.i(TAG, "ARP 表暂无客户端，沿用上次地址 ${AppState.peerIp}")
        }

        val who = appliedMac.ifEmpty { "等待客户端接入" }
        FileLog.i(TAG, "热点就绪 ssid=${s.apSsidInUse} iface=$iface ip=$apIp 上游=$upstream 白名单=$who 对端=${AppState.peerIp.ifEmpty { "?" }}")
        notify("热点已开 · ${s.apSsidInUse} · $apIp · $who")
        return true
    }

    private fun isApUp(iface: String): Boolean =
        sh("dumpsys tethering | grep '$iface - TetheredState'").isNotBlank()

    /**
     * 认领一个已经在跑的热点接口。
     *
     * 判断依据只有两条：名字是 wlan/ap 开头、**不是**默认路由接口（默认路由那个是
     * 上网用的 client 口），且确实拿到了 IPv4。这样不必依赖 tethering 的状态字符串
     * ——进程重启后 `apIface` 是空的，`isApUp(null)` 也无从判断。
     */
    private fun adoptExistingAp(): String? {
        val defIface = Regex("""dev\s+(\S+)""")
            .find(sh("ip route get 8.8.8.8"))
            ?.groupValues?.get(1)
        val re = Regex("""^\d+:\s+([^:\s]+)\s+inet\s+(\d+\.\d+\.\d+\.\d+)/""", RegexOption.MULTILINE)
        val cands = re.findAll(sh("ip -4 -o addr show"))
            .map { it.groupValues[1] to it.groupValues[2] }
            .filter { (name, _) ->
                (name.startsWith("wlan") || name.startsWith("ap")) && name != defIface
            }
            .toList()
        // 热点网段就在 172.16.242.x：优先它，其次任意一个非默认路由的 wlan 口
        return cands.firstOrNull { it.second.startsWith("172.16.242.") }?.first
            ?: cands.firstOrNull()?.first
    }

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
        // 名字和口令按本场次从 pairKey 派生：两端不传参也能算出同一个，配对成功即同步。
        val sess = ApIdentity.session()
        val ssid = ApIdentity.ssid(store, sess)
        val pwd = ApIdentity.passphrase(store, s.apPassphrase, sess)
        // **这条必须用独立的一次性 su**，不能走 RootShell 的常驻会话：
        // 实测常驻会话里跑 `cmd wifi start-softap` 只会拿回空串、热点压根不起来
        // （同一句话在 adb 的 `su -c` 里立刻成功），而空串又被上层当成"已成功"，
        // 于是界面上永远"等待对方连接"、看护循环也认为不必重建。
        // 起热点是一次性动作，不是每轮看护都做，多 fork 一次 su 的代价可以接受。
        val out = suOnce("cmd wifi start-softap $ssid wpa2 $pwd -b 2", 25)
        val brief = out.replace("\n", " ").replace("\r", " ").trim().take(200)
        // 顺便把 root 身份与 SELinux 上下文记下来：`cmd wifi` 回 "Permission denied" 时，
        // 到底是 su 被 Magisk 拒了，还是 su 拿到了 root 但 binder 被 SELinux 拒，全靠这一行区分。
        val who = suOnce("id -u; id -Z; getenforce", 8).replace("\n", " ").trim().take(120)
        FileLog.i(TAG, "start-softap $ssid(场次 $sess) -> ${out.length}B [$brief] ; root=[$who]")
        val ok = brief.isNotEmpty() && !out.contains("Invalid args") && !out.contains("Exception")
        if (ok) s.apSsidInUse = ssid else s.apSsidInUse = ""
        return ok
    }

    /**
     * 用一次性 `su -c` 跑一条命令，拿回 stdout+stderr。
     *
     * 与 [RootShell] 的分工：看护循环里那些幂等的小命令走常驻会话（避免每十几秒
     * fork 一个 ART 虚拟机把整机拖死）；起热点这种"一次成败"的关键动作走这里，
     * 因为它在常驻会话里实测不生效。
     */
    private fun suOnce(cmd: String, timeoutSec: Long): String {
        // 不能写死 /system/bin/su：红魔这台根本没有这个路径（实测
        // `Cannot run program "/system/bin/su": error=2`），它的 su 在
        // /debug_ramdisk/su，靠 PATH 也能找到。逐个试，第一个能起来的算数。
        for (bin in SU_PATHS) {
            var p: Process? = null
            try {
                p = ProcessBuilder(bin, "-c", cmd)
                    .redirectErrorStream(true)
                    .start()
                val sb = StringBuilder()
                val reader = Thread {
                    runCatching {
                        p!!.inputStream.bufferedReader().forEachLine { sb.append(it).append('\n') }
                    }
                }
                reader.isDaemon = true
                reader.start()
                val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
                if (!done) {
                    p.destroy()
                    FileLog.w(TAG, "su -c 超时 ${timeoutSec}s（$bin）：$cmd")
                }
                reader.join(1500)
                return sb.toString()
            } catch (t: Throwable) {
                runCatching { p?.destroy() }
                if (bin == SU_PATHS.last()) FileLog.w(TAG, "su -c 失败（$bin）：${t.message}")
            }
        }
        return ""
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
            FileLog.i(TAG, "还没有客户端连上来，暂不限制")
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
        FileLog.i(TAG, "白名单已生效：$target（$how），其余 $iface 流量丢弃")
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
     * 两种输出都要认：`ip neigh show dev wlan2` 的行里**不带** `dev` 字段
     * （`10.108.235.184 lladdr 56:01:... REACHABLE`），而 `ip neigh show` 全量输出
     * 带（`... dev wlan2 lladdr ...`）。原来只认带 `dev` 的写法，结果限定接口查出来的
     * 行一条都匹配不上，`AppState.peerIp` 永远是空 —— 表现成"热点明明开好了、平板
     * 也接进来了，界面却一直提示等对端，点投屏也不动"。
     *
     * 失败态（FAILED/INCOMPLETE）的行没有 lladdr，正则不匹配自然被剔除。
     */
    private fun learnedPeers(iface: String): List<Pair<String, String>> =
        Regex(
            """^(\d+\.\d+\.\d+\.\d+)\s+(?:dev\s+\S+\s+)?lladdr\s+([0-9a-fA-F:]{17})""",
            RegexOption.MULTILINE,
        )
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
     * 跑一条 root 命令。
     *
     * 走 [RootShell] 的常驻会话，不再每条命令 `su -c` 一次 —— Magisk 每被调一次都要
     * fork 一个 `content call ... magisk.provider` 的 app_process（整台机一个核），
     * 看护循环每轮两三条，足以把低内存的整机拖到卡死。会话自带超时，不会挂死线程。
     */
    private fun sh(cmd: String): String = try {
        RootShell.exec(cmd, SHELL_TIMEOUT_SEC).trim()
    } catch (t: Throwable) {
        FileLog.w(TAG, "shell 失败: ${t.message}")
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

        /** 通道已连上之后的看护间隔。 */
        private const val SETTLED_MS = 60_000L

        /** 单条 root 命令的上限，防止 su 卡住把看护线程挂死。 */
        private const val SHELL_TIMEOUT_SEC = 20L

        /** su 的候选路径：不同 ROM 放的位置完全不同，写死一个必然在某台机器上失败。 */
        private val SU_PATHS = listOf("su", "/debug_ramdisk/su", "/system/xbin/su", "/sbin/su", "/system/bin/su")
    }
}
