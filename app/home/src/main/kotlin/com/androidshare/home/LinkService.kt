package com.androidshare.home

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.androidshare.R
import com.androidshare.auth.Pairing
import com.androidshare.capture.PhoneTelephony
import com.androidshare.home.file.FileClient
import com.androidshare.home.file.FileLink
import com.androidshare.home.net.NetRoute
import com.androidshare.home.net.RootShell
import com.androidshare.home.telecom.CallAudioPlayer
import com.androidshare.home.telecom.CallAudioTap
import com.androidshare.home.telecom.CallBus
import com.androidshare.home.telecom.RemoteDialer
import com.androidshare.net.NetTunnel
import com.androidshare.share.AppState
import com.androidshare.share.ShareMsg
import com.androidshare.transport.CshrFrame
import com.androidshare.transport.CshrLink

/**
 * 手机侧的"只连链路"服务：通信共享与网络共享出口都靠它，不需要投屏授权。
 *
 * 为什么和投屏分开：投屏必须先拿到 MediaProjection 授权（用户每次都要点一下系统弹窗），
 * 但"用平板接手机的电话、短信、上网"跟屏幕一点关系都没有。
 * 绑在一起的结果是——想发条短信也得先同意录屏，这不合理。
 *
 * 与 [com.androidshare.capture.ScreenCaptureService] 共用同一套协议和同一条
 * CSHR 链路形态，区别只在于这里不起编码器、不建 VirtualDisplay。
 */
class LinkService : Service() {

    private var link: CshrLink? = null
    private var telephony: PhoneTelephony? = null
    private var netTunnel: NetTunnel? = null

    /** 当前链路的目标地址，用来忽略"地址没变"的重连广播。 */
    private var currentHost: String = ""

    /** 这条链路是否已经向 [AppState] 记过一笔引用，保证加减成对。 */
    @Volatile private var refHeld = false

    /** 等对端地址的后台线程（热点刚起、ARP 还没学到时用）。 */
    private var waitThread: Thread? = null

    /** 平板侧压住 Wi-Fi 省电用；不持有就扔。 */
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    /** 平板那边开了网络共享又没连上时，会把地址告诉这里重试，省得再点一次课程界面。 */
    private val rebootRev = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val host = intent?.getStringExtra(EXTRA_HOST) ?: return
            val port = intent.getIntExtra(EXTRA_PORT, AppSettings.CHANNEL_PORT)
            if (host == currentHost && link != null) return
            FileLog.i(TAG, "收到重连请求 → $host:$port")
            stopAll("重新连接")
            startLink(host, port)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 角色自校验：这条"往外连"的客户端只属于平板（使用方）。
        // 手机端要是也跑起来，它和 7303 的监听端就是同一对设备上开两个方向，
        // 两边都往 AppState 里写 connected / peerIp，界面就会忽亮忽灭。
        if (!Role.isPad(this)) {
            FileLog.w(TAG, "本机是 PHONE 角色，客户端链路不该在这里起，退场")
            stopSelf()
        }
        createChannel()
        // 平板这侧是"连出去"的一端，Wi-Fi 一进省电就会连续丢心跳，
        // 12 秒判死之后界面就"一会儿已连接、一会儿未连接"。持一把高性能锁压住省电。
        runCatching {
            val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
            wifiLock = wm
                .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "androidshare:link")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
            FileLog.i(TAG, "Wi-Fi 高性能锁已持有")
        }.onFailure { FileLog.w(TAG, "Wi-Fi 高性能锁拿不到：${it.message}") }
        val f = IntentFilter(ACTION_RECONNECT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(rebootRev, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(rebootRev, f)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, AppSettings.CHANNEL_PORT)
                if (port <= 0) {
                    FileLog.e(TAG, "目标端口无效：$port")
                    stopSelf()
                    return START_NOT_STICKY
                }
                // 地址为空不是错误：热点刚起、ARP 还没学到时就是这样。
                // 以前这里直接 stopSelf，界面就一直"未连接"，用户只能反复点——真正的
                // 问题在下面那行：站住等服务自己把地址等出来。
                userStopping = false
                // 信号要一直有人接：手机侧每报一次 OP_SIGNAL，这里写文件 + 刷通知
                CallBus.addListener(signalListener)
                startForegroundCompat(
                    buildNotification(if (host.isBlank()) "正在等待对端地址" else "正在连 $host:$port")
                )
                if (link == null) {
                    if (host.isNotBlank()) startLink(host, port) else waitForHost(port)
                } else if (host.isNotBlank() && host != currentHost) {
                    // 已经在连一个错地址时，链路自己的重连循环会一直只试那一个地址，
                    // 新传进来的地址根本轮不到。实测平板连上手机热点（10.94.52.228）后，
                    // 这条链路仍对着 settings 里残留的 192.168.3.1 重试了 8 次，
                    // 界面就长期停在"手机：未连接"。地址一变就重建。
                    FileLog.i(TAG, "目标地址变了：$currentHost → $host，重建链路")
                    stopAll("地址变更")
                    startLink(host, port)
                }
            }

            ACTION_STOP -> {
                stopAll("用户停止")
                stopSelf()
            }

            else -> FileLog.w(TAG, "未知指令：${intent?.action}")
        }
        return START_NOT_STICKY
    }

    /**
     * 地址还没学到：站住等它。
     *
     * 手机侧是先开热点、再由对端接进来，那时 ARP 表里才有地址；平板侧是先连上热点、
     * 才知道网关在哪。两种情况都可能出现"点了建立连接但地址还是空的"，直接判失败
     * 就会表现成点了没反应。
     */
    private fun waitForHost(port: Int) {
        if (waitThread?.isAlive == true) return
        val s = AppSettings(this)
        waitThread = Thread({
            var waited = 0
            // 永不放弃：热点刚起、对端隔几分钟才连进来都很正常。原来的 3 分钟上限一到就
            // 退出，而前台服务还挂着——界面于是永远停在"等待对方连接"，点哪都没反应，
            // 只能杀进程重来。这里改成前 3 分钟每秒找，之后每 60 秒找一次，一直等下去。
            while (!Thread.currentThread().isInterrupted) {
                if (link != null) return@Thread
                val h = hotspotHost().ifBlank {
                    AppState.peerIp.ifBlank { s.host }.ifBlank { discoverPeerIp() }
                }
                if (h.isNotBlank()) {
                    FileLog.i(TAG, "等到对端地址 → $h，开始连接")
                    // 自己发现的地址也回写：投屏卡片、采集服务都从这两处取地址，
                    // 只在链路服务内部知道的话，界面那边还是"不知道对端在哪"。
                    AppState.peerIp = h
                    s.host = h
                    startLink(h, port)
                    return@Thread
                }
                val stepMs = if (waited < 180) 1000L else 60_000L
                try {
                    Thread.sleep(stepMs)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (waited < 180) waited++
            }
        }, "as-wait-host").apply { isDaemon = true; start() }
    }

    /**
     * 自己从 ARP 表里找对端。
     *
     * 正常路径是 [SoftApHostService] 每轮看护时学 ARP 写 [AppState.peerIp]，但那个服务
     * 可能压根没被拉起（后台限制、进程重启后热点已在跑而被自己停掉），链路服务就永远
     * 等不到地址。热点接口上的邻居表是现成的事实来源，直接读一遍就够，不必依赖别的服务。
     */
    private fun discoverPeerIp(): String {
        val defIface = Regex("""dev\s+(\S+)""")
            .find(sh("ip route get 8.8.8.8"))?.groupValues?.get(1)
        val out = sh("ip neigh show")
        return Regex("""^(\d+\.\d+\.\d+\.\d+)\s+dev\s+(\S+)\s+.*(REACHABLE|STALE|DELAY)""",
            RegexOption.MULTILINE)
            .findAll(out)
            .map { it.groupValues[1] to it.groupValues[2] }
            .filter { (_, dev) ->
                (dev.startsWith("wlan") || dev.startsWith("ap")) && dev != defIface
            }
            .map { it.first }
            .firstOrNull()
            ?.also { FileLog.i(TAG, "从 ARP 表发现对端 $it") }
            ?: ""
    }

    /**
     * 当前就挂在手机的软热点上时，手机地址就是**本机 Wi-Fi 的网关**。
     *
     * 为什么必须以这里为优先：手机同时连着家里 Wi-Fi 时，蓝牙特征里报出来的"我的 IP"
     * 是家里那个网段（实测 `192.168.3.1`），而热点接口是另一个网段（实测 `10.94.52.155`）。
     * 平板照着蓝牙报的地址去连 7303，必然 `ECONNREFUSED / ENETUNREACH`——现象就是
     * "同意也点了、双方都显示已授权，但通道永远连不上"。
     *
     * 之所以再判一次 SSID 前缀 `AS`：平板也可能连在别的 Wi-Fi 上，那时候网关是路由器，
     * 拿它当手机地址只会白试一轮。
     */
    private fun hotspotHost(): String {
        val ssid = currentSsid()
        if (!ssid.startsWith("AS")) return ""
        val gw = NetRoute.defaultGateway(this) ?: return ""
        FileLog.i(TAG, "当前在热点 $ssid 上，网关 $gw 当手机地址")
        return gw
    }

    /** 取当前 SSID：root 的 `cmd wifi status` 最稳（App 内 connectionInfo 在部分 ROM 上是 `<unknown ssid>`）。 */
    private fun currentSsid(): String {
        val out = sh("cmd wifi status")
        Regex("""connected to "([^"]+)"""").find(out)?.groupValues?.get(1)?.let { return it }
        return runCatching {
            val wm = getSystemService(android.net.wifi.WifiManager::class.java)
            wm?.connectionInfo?.ssid?.trim('"') ?: ""
        }.getOrDefault("")
    }

    /** 走 [RootShell] 常驻会话：这里只是在等地址时读一次 ARP，别为它现起一个 Magisk app_process。 */
    private fun sh(cmd: String): String = try {
        RootShell.exec(cmd, 10).trim()
    } catch (t: Throwable) {
        FileLog.e(TAG, "sh 失败：$cmd", t)
        ""
    }

    private fun startLink(host: String, port: Int) {
        currentHost = host
        // 所有走到这里的路径（手点、等 ARP 等到、心跳自愈、对端请求重连）都算"地址已确定"，
        // 统一在这里落一份：投屏卡片和采集服务只从 AppState / settings 取地址，
        // 链路段自己知道是不够的——否则会出现"通道明明是通的，点投屏却说等对端"。
        AppState.peerIp = host
        val s = AppSettings(this)
        s.host = host
        // 端口也要落：重连线程用的是 settings.channelPort，不落就会出现"首次连对端口、
        // 重连一次退回默认 7301"的错位。
        s.channelPort = port
        link = CshrLink(
            host = host,
            port = port,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            // 声明本机可以出短信与语音，平板据此点亮对应卡片
            caps = CshrFrame.CAP_SMS or CshrFrame.CAP_VOICE,
            listener = linkListener,
            psk = Pairing.psk(),
        ).also { it.start() }

        // 电话业务的出口：CallBus 不持有链路对象，拨号时现取。
        // 链路被替换或置空后自然失效，不会往已经断掉的 socket 里写。
        CallBus.sender = { type, payload -> link?.send(type, payload) ?: false }
        // 文件互传共用这条链路：平板侧是"提请求"的一端，发送口同样现取
        FileLink.sender = { type, payload -> link?.send(type, payload) ?: false }

        // 本机是平板（使用方）：SIM 在手机那头，这台机器没有 telephony 可读，
        // 也就不该注册任何通话/短信监听。以前这里无条件启动，等于在平板上白占
        // 一个 TelephonyCallback 注册位——而那个注册位是有上限的，攒满了整进程崩。
        if (Role.isPhone(this)) {
            telephony = PhoneTelephony.get(
                ctx = this,
                sink = { type, payload -> link?.send(type, payload) ?: false },
            ).also { it.start() }
        }

        // 只有手机端当"拨号执行端"；平板端只发请求，不需要自己拨
        if (Role.isPhone(this)) {
            RemoteDialer.enable(this)
            // 手机侧无论是"监听"还是"连出"，都得把通话音频采出来推给平板
            CallAudioTap.enable(this)
        }

        // 平板 tun 里的每条 TCP 都从这条链路转发出去
        netTunnel = NetTunnel(
            sender = object : NetTunnel.Sender {
                override fun sendFrame(type: Int, payload: ByteArray) =
                    link?.send(type, payload) ?: false
            },
            log = { FileLog.i(TAG, "[网络] $it") },
        )
        FileLog.i(TAG, "链路启动 → $host:$port（不采集屏幕）")
    }

    /** 用户主动停止（点「断开连接」/ 服务销毁）时置位：只有此时才不自动重连。 */
    @Volatile
    private var userStopping = false

    private val linkListener = object : CshrLink.Listener {
        override fun onConnected() {
            // 这里只是 TCP 通了，还不算"通道通了"：HELLO 与 PSK 认证随后才到。
            FileLog.i(TAG, "TCP 已连上，等待会话认证")
            updateNotification("已建立 TCP，正在认证…")
        }

        override fun onPeerHello(name: String, caps: Int) {
            AppState.peerName = name
            AppState.peerCaps = caps
        }

        /**
         * 会话认证通过 = 真正的"通"。
         *
         * 判定顺序：TCP 建连 → HELLO 交换（拿到对方名字与能力位）→ PSK 认证通过。
         * 只有走到这一步才把 connected 置真，界面才点亮那一行；只看 TCP 会早亮一步：
         * 端口通但密钥不对时，界面会先显示"已连接"，一两秒后又跳回未连接。
         */
        override fun onAuthenticated() {
            FileLog.i(TAG, "会话认证通过，通道可用")
            // 用引用计数而不是直接置真：投屏那条链路也在写 connected，
            // 这里置真、那边断开置假的话，两条一起跑时界面会来回跳。
            if (!refHeld) {
                refHeld = true
                AppState.attachLink()
            }
            updateNotification("通道已就绪 · 通话 / 短信 / 网络共享可用")
            // 主动拉一次同步：手机侧收到 OP_SYNC 会把 SIM / 信号 / 通话状态整包重推。
            // 只靠手机那边"新连接时 pushAll"不够 —— 链路是平板自己重连的，
            // 手机端有时没把它当"新平板接入"，状态栏那格 AL-sim 就一直空着。
            Thread {
                // 认证刚过那一刻发送口可能还没挂上，隔 1.5 秒重试几次，把 SIM/信号拉回来
                repeat(3) { i ->
                    if (i > 0) runCatching { Thread.sleep(1500) }
                    val ok = runCatching {
                        CallBus.sender?.invoke(CshrFrame.RIL_REQ, ShareMsg.encodeSync(ShareMsg.Sync(0)))
                    }.getOrNull() ?: false
                    FileLog.i(TAG, "拉取状态 SYNC 第 ${i + 1} 次 → $ok")
                    if (ok) return@Thread
                }
            }.start()
        }

        override fun onDisconnected(reason: String) {
            FileLog.w(TAG, "链路断开：$reason")
            // 同上：只减自己这一份引用，投屏那条还活着时 connected 保持为真
            if (refHeld) {
                refHeld = false
                AppState.detachLink()
            }
            updateNotification("链路断开：$reason")
            // 自己恢复：热点抖动、对端重启都会走到这里。用户没喊停就收掉旧链路、
            // 回到"等地址"状态自己重连，免得界面一直停在未连接等人来点。
            if (!userStopping) {
                val old = link
                link = null
                try {
                    old?.stop()
                } catch (_: Throwable) {
                }
                waitForHost(AppSettings(this@LinkService).channelPort)
            }
        }

        override fun onFrame(frame: CshrFrame.Frame) {
            when (frame.type) {
                CshrFrame.RIL_REQ -> {
                    val t = telephony
                    if (t == null) FileLog.w(TAG, "收到 RIL 请求但通信共享未启动")
                    else t.onRequest(frame.payload)
                }
                CshrFrame.NET_OPEN, CshrFrame.NET_DATA,
                CshrFrame.NET_CLOSE, CshrFrame.NET_DNS -> {
                    val n = netTunnel
                    if (n == null) FileLog.w(TAG, "收到 ${frame.typeName()} 但出口未就绪")
                    else n.onFrame(frame.type, frame.payload)
                }
                // 通话/短信业务帧：op 首字节由 ShareMsg 区分。
                // RIL_IND 是手机侧主动上报的通道（SIM/信号/通话状态），和 DATA 一样要进业务层，
                // 否则"手机端挂断"这类状态永远到不了平板，通话会一直挂在 ACTIVE。
                CshrFrame.DATA, CshrFrame.RIL_IND -> {
                    // 文件互传（PUT/CHUNK/GET/LIST… 以及它们的 RESULT 回执）跟通话业务
                    // 共用 DATA 通道，靠载荷首字节分开；文件帧动辄几十 KB，不能进 CallBus。
                    if (FileClient.interested(frame.payload)) {
                        FileClient.onPayload(frame.payload)
                    } else {
                        CallBus.dispatch(frame.payload)
                    }
                }

                // 通话音频帧：手机采的通话下行 PCM，直接灌进平板 AudioTrack
                CshrFrame.AUDIO -> CallAudioPlayer.write(frame.payload)
                CshrFrame.HEARTBEAT -> { /* 心跳由 CshrLink 内部回 ACK */ }
                CshrFrame.VIDEO_FRAME, CshrFrame.KEYFRAME_REQ, CshrFrame.INPUT ->
                    Log.d(TAG, "投屏帧 ${frame.typeName()}，本条链路不处理")
                else -> Log.d(TAG, "收到 ${frame.typeName()} ${frame.payload.size} 字节")
            }
        }
    }

    /**
     * 手机那张卡的信号：写文件给 LSPosed 模块读，同时刷前台通知。
     *
     * 跨 uid 传一个整数，用文件最省事：模块注入在 contacts / mms / systemui 进程里，
     * 既不能 bind 我们的服务，也不该被广播权限牵着走；/data/local/tmp 是这几方都能读的位置。
     */
    private val signalListener = object : CallBus.Listener {
        override fun onRemoteSignal(slot: Int, level: Int, dBm: Int) {
            AppState.signalLevel = level
            AppState.signalDbm = dBm
            val carrier = AppState.simText.replace("|", "/").take(12)
            FileLog.i(TAG, "ALsim 信号 level=$level ${dBm}dBm")
            Thread {
                runCatching {
                    RootShell.exec(
                        "echo '${level}|${carrier}|${dBm}' > /data/local/tmp/as_alsim.signal" +
                            " && chmod 644 /data/local/tmp/as_alsim.signal", 5
                    )
                }
            }.start()
            updateNotification("ALsim 信号 ${bars(level)} · ${carrier}")
            // 状态栏那格「AL-sim」：overlay 小窗，蓝牙图标左边，格数跟着信号走
            StatusIconWindow.update(applicationContext, level)
        }
    }

    /** level 0~4 → 1~5 段方波，界面上直接看得出强弱。 */
    private fun bars(level: Int): String = "▁▂▃▄▅".take(level.coerceIn(0, 4) + 1)

    private fun stopAll(reason: String) {
        userStopping = true
        // 先断电话出口，避免停止过程中还有通话往死链路里写
        CallBus.sender = null
        CallBus.removeListener(signalListener)
        FileLink.sender = null
        // 链路一断就把信号文件删掉：状态栏那枚 AL-sim 靠"文件在不在"决定显示与否，
        // 留着旧值会让它在没连接时还亮着（用户要求未连接不显示）。
        AppState.signalLevel = -1
        // 未连接就把状态栏那格 AL-sim 收掉（用户要求：没连上不显示）
        StatusIconWindow.hide()
        Thread {
            runCatching { RootShell.exec("rm -f /data/local/tmp/as_alsim.signal", 5) }
        }.start()
        // 未连接就不该在状态栏留那格 AL-sim（用户要求），直接把前台通知撤掉
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        FileLog.i(TAG, "停止链路：$reason")
        waitThread?.interrupt()
        waitThread = null
        AppState.clearLink()
        telephony?.stop()
        telephony = null
        netTunnel?.shutdown()
        netTunnel = null
        val l = link
        link = null
        currentHost = ""
        l?.stop()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(rebootRev)
        } catch (_: Exception) {
        }
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
            wifiLock = null
        }
        stopAll("服务销毁")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        // LOW 重要度的通知在 Android 15+ 上不进状态栏，图标就看不见；这里必须是 DEFAULT，
        // 但通道本身设成无声无振动，所以仍然不会响、不会弹横幅。
        val old = nm.getNotificationChannel(CHANNEL)
        if (old != null && old.importance < NotificationManager.IMPORTANCE_DEFAULT) {
            nm.deleteNotificationChannel(CHANNEL)
        }
        if (nm.getNotificationChannel(CHANNEL) == null) {
            val ch = NotificationChannel(CHANNEL, "通信共享链路", NotificationManager.IMPORTANCE_DEFAULT)
            ch.setSound(null, null)
            ch.enableVibration(false)
            ch.setShowBadge(false)
            ch.lockscreenVisibility = Notification.VISIBILITY_SECRET
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setContentTitle("安卓互联 · 通信共享")
            .setContentText(text)
            .setSmallIcon(signalIcon())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()

    /**
     * 状态栏那格图标：4 根柱按当前信号点亮，颜色由系统统一染色 —— 所以看上去跟蓝牙、
     * 电量那一排是同一个颜色，弱网就是 2 格，满格 4 格。
     *
     * 2026-12-30 换过一次实现：原来是 LSPosed 往 SystemUI 的状态栏布局里 addView，
     * 实测会让 SystemUI 在 Compose measure 阶段崩、连崩 3 次把 LSPosed 打进安全模式，
     * 所以改成走通知 smallIcon —— 同样是状态栏图标，但一毫秒都不碰系统界面进程。
     */
    private fun signalIcon(): Int = when (AppState.signalLevel) {
        0 -> R.drawable.ic_alsim_1
        1 -> R.drawable.ic_alsim_2
        2 -> R.drawable.ic_alsim_3
        3, 4 -> R.drawable.ic_alsim_4
        else -> R.drawable.ic_alsim_0
    }

    private fun startForegroundCompat(n: Notification) {
        // 与 SoftApHostService 一个路子：specialUse，不带 type 的 startForeground 在
        // Android 14 上仍然可用（本机已验证），省得再申请一类前台权限。
        startForeground(NOTIF_ID, n)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "AndroidShareLink"
        // 换过一次 id：同 id 删了再建会被系统当作"恢复原通道"，重要度还是 LOW，
        // 状态栏就不显示图标，所以直接起一个新 id。
        private const val CHANNEL = "androidshare_link_v2"
        private const val NOTIF_ID = 7303

        const val ACTION_START = "com.androidshare.link.START"
        const val ACTION_STOP = "com.androidshare.link.STOP"

        /** 广播：对端地址变了（比如平板重新连上热点），让已在跑的链路换目标重连。 */
        const val ACTION_RECONNECT = "com.androidshare.link.RECONNECT"

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"

        fun startIntent(ctx: Context, host: String, port: Int): Intent =
            Intent(ctx, LinkService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_PORT, port)

        fun stopIntent(ctx: Context): Intent =
            Intent(ctx, LinkService::class.java).setAction(ACTION_STOP)

        fun reconnect(ctx: Context, host: String, port: Int) {
            ctx.sendBroadcast(
                Intent(ACTION_RECONNECT)
                    .setPackage(ctx.packageName)
                    .putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_PORT, port),
            )
        }
    }
}
