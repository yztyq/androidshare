package com.androidshare.home

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.VpnService
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.androidshare.R
import com.androidshare.auth.Pairing
import com.androidshare.ble.BlePair
import com.androidshare.ble.BlePeer
import com.androidshare.capture.PhoneTelephony
import com.androidshare.capture.ScreenCaptureService
import com.androidshare.home.net.NetRoute
import com.androidshare.home.net.P2pClient
import com.androidshare.home.net.P2pHostService
import com.androidshare.home.net.SoftApClient
import com.androidshare.home.net.SoftApHostService
import com.androidshare.home.net.TunnelVpnService
import com.androidshare.home.file.FileManagerActivity
import com.androidshare.home.dialer.RoleSetup
import com.androidshare.pair.PairAgent
import com.androidshare.pair.PairChannel
import com.androidshare.pair.PairCrypto
import com.androidshare.pair.PairStore
import com.androidshare.home.telecom.CallBus
import com.androidshare.home.telecom.ShareCalls
import com.androidshare.home.telecom.ShareConnectionService
import com.androidshare.recv.MirrorService
import com.androidshare.recv.ReceiverActivity
import com.androidshare.share.AppState
import com.androidshare.share.ShareMsg
import com.androidshare.transport.CshrFrame
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 「安卓互联」主界面。
 *
 * 一个应用两副面孔：设置里选角色，发送端负责采集推送，接收端负责监听出画面。
 * 不拆成「手机版/平板版」两个包 —— 用户装的就该是同一个东西，
 * 换台设备换个角色而已。
 *
 * 界面不做二级页：四张卡点下去要么直接动作，要么弹一个对话框。
 * 齿轮里的设置也是对话框，不是新页面。
 */
class HomeActivity : Activity() {

    private lateinit var settings: AppSettings
    private lateinit var subTitle: TextView

    private lateinit var iconNet: ImageView
    private lateinit var dotNet: View
    private lateinit var subNet: TextView

    /** 通话与短信合成一张「通信共享」卡：它们跑的是同一条通道、同一张远端 SIM。 */
    private lateinit var iconComm: ImageView
    private lateinit var dotComm: View
    private lateinit var subComm: TextView

    private lateinit var iconCast: ImageView
    private lateinit var dotCast: View
    private lateinit var subCast: TextView

    private val ui = Handler(Looper.getMainLooper())

    private lateinit var btnPair: TextView
    private lateinit var btnBeacon: TextView
    private lateinit var pairStore: PairStore

    /** 蓝牙只做发现与交换 IP，不做数据传输，见 BlePair 的类注释。 */
    private val ble by lazy { BlePair(this) }

    /** 二次连接的请示/许可：一律先问过对端，才允许开热点建通道。 */
    private val consent by lazy { ConsentRunner(this, ble, pairStore) }

    /** 在后台收到的建连请求：回到前台再弹，避免"对方在问、这台界面没反应"。 */
    private var pendingAsk: ConsentRunner.Ask? = null

    /**
     * 当前挂在 Activity 布局上的建连确认遮罩。
     *
     * 不用 `android.app.Dialog`：独立窗口在 ColorOS 17（OPPO Pad 6）上收不到真实手指触摸，
     * 而 `adb input tap` 注入同一坐标却能生效 —— 见 [showConsentAsk] 里的记录。
     */
    private var consentMask: android.view.View? = null

    /** 界面是否在前台可见（纯 framework Activity，没有 androidx lifecycle 可用）。 */
    @Volatile private var resumed = false

    /** 一次只能有一个配对流程在跑：端口是独占的，两个 agent 会互相把 bind 抢掉。 */
    private var pairAgent: PairAgent? = null
    private var pairDialog: AlertDialog? = null

    /** 本端是否正在广播等人连进来（点了扫描才开，扫完就关）。 */
    private var beaconOn = false

    /** 上一次由前台补起链路服务的时间，用来限频（对端没起时不至于每秒打一次）。 */
    private var linkTryAt = 0L

    /**
     * 对端在蓝牙里报过来的热点地址（平板侧）。
     *
     * 手机热点没有外网，Android 只给一条 10.x 的直连路由、不给默认路由，于是
     * `NetRoute.defaultGateway` 在这种网上返回空，平板就永远不去连手机。这个地址
     * 由对端在 GATT 特征里报出来，是"这张网能不能上网"之外的第二条来源，优先用它。
     */
    @Volatile private var peerIpFromBle = ""

    /**
     * 右列设备列表的当前状态指纹。
     *
     * refresh() 每秒跑一次，若每次都重建那几行，手指正按在行上时 View 会被换掉，
     * ACTION_UP 就丢了——表现成"按钮时灵时不灵"。所以只有内容真变了才重建。
     */
    private var peerSig: String? = null

    /**
     * 巡检里会被反复问到、但其实一辈子不变的东西，问一次就记住。
     *
     * `hasSystemFeature` 是同步 binder 到 PackageManagerService：系统一忙，它就跟着慢，
     * 而它每秒被问一次，等于把一个外部延迟直接挂到我们主线程上。
     */
    private val localTelephony: Boolean by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    }

    private val colPeer: View by lazy { findViewById(R.id.col_peer) }
    private val boxPeer: LinearLayout by lazy { findViewById(R.id.peer_list) }

    /** 被动侧的配对状态机：被连进来时用，和主动侧的 [pairAgent] 分开，互不打断。 */
    private var hostAgent: PairAgent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        settings = AppSettings(this)
        CallBus.addListener(smsReporter)

        // 口令注入与 PSK 预热都在 ShareApp.onCreate 里做过了：那才是任何入口都绕不过的时机

        subTitle = findViewById(R.id.tv_subtitle)

        findViewById<TextView>(R.id.dev_model).text = DeviceInfo.model(this)
        findViewById<TextView>(R.id.dev_version).text = DeviceInfo.version()
        findViewById<TextView>(R.id.dev_platform).text = DeviceInfo.platform()
        findViewById<TextView>(R.id.dev_kernel).text = DeviceInfo.kernel()

        iconNet = findViewById(R.id.icon_net)
        dotNet = findViewById(R.id.dot_net)
        subNet = findViewById(R.id.sub_net)

        iconComm = findViewById(R.id.icon_comm)
        dotComm = findViewById(R.id.dot_comm)
        subComm = findViewById(R.id.sub_comm)

        iconCast = findViewById(R.id.icon_cast)
        dotCast = findViewById(R.id.dot_cast)
        subCast = findViewById(R.id.sub_cast)

        findViewById<View>(R.id.btn_settings).setOnClickListener { showSettings() }

        pairStore = PairStore(this)
        btnPair = findViewById(R.id.btn_pair)
        btnPair.setOnClickListener { onPairClick() }
        btnBeacon = findViewById(R.id.btn_beacon)
        btnBeacon.setOnClickListener { onBeaconClick() }

        // 这里只把"我能告诉别人什么"准备好，不开广播、不开监听。
        // 没配对之前蓝牙、热点、Wi-Fi 一概不碰——配对这台机器单独就能完成，
        // 不该为了配对先把网络支起来。等用户点了「配对扫描」再开广播。
        ble.nameProvider = { DeviceInfo.model(this) }
        ble.idProvider = { pairStore.deviceId }
        // 蓝牙这一路在红魔上 logcat 一行都读不到，只能靠文件日志看断在哪一步
        ble.logSink = { FileLog.i("BlePair", it) }
        ble.ipProvider = { localIpv4() }

        findViewById<View>(R.id.card_cast).setOnClickListener { onCastClick() }
        findViewById<View>(R.id.card_net).setOnClickListener { onNetClick() }
        // 一张卡管两件事：通话与短信都在手机那张 SIM 上，界面分开反而要用户点两次。
        // 平板点它进拨号盘（短信从拨号盘右上进），手机点它只把两项能力打开。
        findViewById<View>(R.id.card_comm).setOnClickListener {
            ensureChannel {
                AppState.callOn = true
                AppState.smsOn = true
                refresh()
                if (Role.isPad(this)) openSystemDialer()
                else if (AppState.callText.isNotEmpty()) toast(AppState.callText)
                else toast("通信共享已开启，平板可直接拨号、收发短信")
            }
        }
        findViewById<View>(R.id.card_file).setOnClickListener {
            FileManagerActivity.start(this)
        }

        ui.post(tick)

        // 联调入口：am start --ez netAutoStart true 直接拉起网络共享。
        // 红魔的 AutoLaunch 会拦外部 start-foreground-service，走 App 内部启动才放行。
        // 用完立刻清掉：Activity 因配置变化重建时 getIntent() 仍是同一个 Intent，
        // 留着 extra 会在重建后再触发一次 onNetClick，那一次判定为「已开启」就把服务关了。
        if (intent?.getBooleanExtra(EXTRA_NET_AUTOSTART, false) == true) {
            intent.removeExtra(EXTRA_NET_AUTOSTART)
            ui.postDelayed({ onNetClick() }, 800)
        }

        // 联调入口，冷启动/热启动都要接：见 handleLaunchExtras
        handleLaunchExtras(intent)

        // 手机端（提供方）：进门就起监听 7303，等平板连进来。
        // 平板端是客户端，只连出去，绝不在本地监听同一件事。
        if (Role.isPhone(this)) {
            runCatching { LinkServerService.start(this) }
                .onFailure { toast("监听启动失败：${it.message}") }
        }

        // 对端点「断开连接」时走这里：谁开的热点谁关——手机收到就 stop-softap，
        // 平板只做本地收尾（它没有关别人热点的能力，也不需要等回执）。
        consent.onPeerBye = { onPeerBye() }
    }

    /**
     * 对端要断开：本地按角色收尾。
     *
     * 断开这件事**不需要握手**：热点一消失，平板自然就没连线了，所以这里只管
     * “把热点关掉 / 把接入撤掉 + 清状态”。平板解除与这个热点的绑定后，系统自己
     * 会回到家里那个 Wi-Fi，界面下一轮 refresh 就是“未连接”。
     */
    private fun onPeerBye() {
        val who = pairStore.active()?.peerName?.ifBlank { "对端" } ?: "对端"
        FileLog.i(TAG, "对端（$who）请求断开：${if (settings.isSender) "关热点" else "撤接入"}")
        settings.wantChannel = false
        stopService(ScreenCaptureService.stopIntent(this))
        stopService(MirrorService.stopIntent(this))
        startService(LinkService.stopIntent(this))
        // 手机：停掉热点宿主服务 → onDestroy 里 stop-softap + 清白名单；
        // 平板：停掉接入服务，不再抢 Wi-Fi。
        stopService(Intent(this, SoftApHostService::class.java))
        stopService(Intent(this, SoftApClient::class.java))
        AppState.netSharing = false
        AppState.apUp = false
        AppState.casting = false
        AppState.clearLink()
        toast("「$who」已断开${if (settings.isSender) "，热点已关闭" else ""}")
        refresh()
    }

    /**
     * 联调用的 am start extra。singleTop 下第二次起会走 [onNewIntent]，
     * 所以两个入口共用这一份，免得"第一次能拨、第二次没反应"。
     */
    /**
     * 短信回执：手机侧把短信交给短信栈后回 OP_RESULT(op=0x14)，这里提示一下。
     * App 内还没有会话界面，先用 toast 兜住；拨号另有 ShareConnectionService 自己处理回执。
     */
    private val smsReporter = object : CallBus.Listener {
        override fun onResult(reqId: Int, reqOp: Int, ok: Boolean, err: String) {
            if (reqOp != ShareMsg.OP_SMS_SEND) return
            ui.post { toast(if (ok) "短信已发出" else "短信发送失败：$err") }
        }

        /**
         * 手机侧：平板点了投屏。
         *
         * 画面采集走 scrcpy-server（root），不再需要人手点"同意录屏"，但用户要看得到
         * 状态，所以还是把手机首页带到前台提示一声。后台起 Activity 受系统限制，
         * 起不来也只是"没反应"，不会崩。
         */
        override fun onCastRequest() {
            if (!Role.isPhone(this@HomeActivity)) return
            ui.post {
                runCatching {
                    startActivity(
                        Intent(this@HomeActivity, HomeActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                }
                toast("平板请求投屏")
                ui.postDelayed({ if (!AppState.casting) requestCapture() }, 700)
            }
        }

        /** 平板侧：手机要发画面了，先把 7301 的监听端立起来，否则它连不进来。 */
        override fun onCastOffer() {
            if (!Role.isPad(this@HomeActivity)) return
            ui.post {
                if (!AppState.receiving) startReceiver(ui = true)
                toast("手机开始投屏")
            }
        }

        /** 对方停了投屏：这边对应的服务也要收，否则会一直挂着"正在接收/正在发送"。 */
        override fun onCastStop() {
            ui.post {
                if (AppState.casting) {
                    runCatching { startService(ScreenCaptureService.stopIntent(this@HomeActivity)) }
                    AppState.casting = false
                }
                if (AppState.receiving) {
                    runCatching { stopService(MirrorService.stopIntent(this@HomeActivity)) }
                    AppState.receiving = false
                    AppState.mirroring = false
                }
            }
        }
    }

    private fun handleLaunchExtras(intent: Intent?) {
        intent ?: return

        // 平板请求投屏（CastAgent 拉起的）：直接走录屏授权，不必用户再点一次卡片
        if (intent.getBooleanExtra(EXTRA_CAST_REQ, false)) {
            intent.removeExtra(EXTRA_CAST_REQ)
            FileLog.i(TAG, "收到投屏请求标记，准备开始投屏")
            ui.postDelayed({ if (!AppState.casting) requestCapture() }, 500)
        }

        // am start --ei as_listen 7303：本端当监听端（联调用，正常由角色自动决定）
        if (intent.hasExtra("as_listen")) {
            val p = intent.getIntExtra("as_listen", AppSettings.CHANNEL_PORT)
            intent.removeExtra("as_listen")
            ui.postDelayed({
                LinkServerService.start(this, p)
                toast("正在监听 $p")
            }, 500)
        }

        // am start --es as_sms 10086 --es as_sms_body 内容：交给手机侧真实发一条短信
        intent.getStringExtra("as_sms")?.let { num ->
            val body = intent.getStringExtra("as_sms_body").orEmpty().ifEmpty { "安卓互联测试短信" }
            intent.removeExtra("as_sms")
            intent.removeExtra("as_sms_body")
            ui.postDelayed({
                val req = CallBus.nextReqId()
                val ok = CallBus.sendBusiness(
                    ShareMsg.encodeSmsSend(ShareMsg.SmsSend(req, 0, num, body)),
                )
                toast(if (ok) "已交给手机发送（reqId=$req）" else "通道未连接，短信没发出")
            }, 600)
        }

        // am start --es as_link 192.168.49.1 --ei as_port 7303：按给定地址起通信共享链路
        intent.getStringExtra("as_link")?.let { h ->
            val p = intent.getIntExtra("as_port", AppSettings.CHANNEL_PORT)
            intent.removeExtra("as_link")
            intent.removeExtra("as_port")
            ui.postDelayed({
                startForegroundService(LinkService.startIntent(this, h, p))
                toast("正在连 $h:$p")
            }, 600)
        }

        // am start --ez as_hangup true：挂掉当前这通（走本机挂断，会发 OP_HANGUP）
        if (intent.hasExtra("as_hangup")) {
            intent.removeExtra("as_hangup")
            ui.postDelayed({
                val ok = ShareConnectionService.hangupCurrent()
                toast(if (ok) "已挂断" else "当前没有通话")
            }, 500)
        }

        // am start --es as_rdial 10086：绕过 Telecom，直接把 OP_DIAL 发给手机。
        // ColorOS 的 TelecomManager 会把指定账号的 placeCall 改投回真实 SIM 账号，
        // 所以「拿自带拨号器走 PhoneAccount」这条路在真机上不成立；先用这条入口
        // 确认手机侧执行端（RemoteDialer）是好的，界面注入再单独做。
        intent.getStringExtra("as_rdial")?.let { num ->
            intent.removeExtra("as_rdial")
            ui.postDelayed({
                val req = CallBus.nextReqId()
                val ok = CallBus.sendBusiness(ShareMsg.encodeDial(ShareMsg.Dial(req, 0, num)))
                toast(if (ok) "已交手机拨号 $num（reqId=$req）" else "通道未连接，拨号没发出")
            }, 600)
        }

        // am start --es as_dial 10000：直接用安卓互联账号拨出
        // 联调入口跳过配对校验，通道是否真的通由日志判断（业务路径仍走 ensureChannel）。
        intent.getStringExtra("as_dial")?.let { num ->
            intent.removeExtra("as_dial")
            ui.postDelayed({
                val ok = ShareCalls.place(this, num)
                toast(if (ok) "正在经安卓互联拨号 $num" else "拨号失败：电话账号未就绪")
            }, 800)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 热启动（singleTop，Activity 已在栈顶）只会走这里，onCreate 不再跑。
        handleLaunchExtras(intent)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        refresh()
        // 已配对就待命：对端点「建立连接」时要能立刻问到我。
        // 不待命的话，对端只能看到「对端未响应」，用户会以为功能坏了。
        if (pairStore.isPaired && !consent.isServing) {
            consent.onPeerAp = { ssid, pass, ip -> rememberPeerAp(ssid, pass, ip) }
            consent.startServing { ask -> showConsentAsk(ask) }
        }
        // 在后台收到的建连请求先攒着，回到前台立刻补弹，别让它超时作废
        pendingAsk?.let {
            pendingAsk = null
            showConsentAsk(it)
        }
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        // **不再在这里收待命**。以前一失去前台就 stopServing，而恢复待命只发生在
        // onResume —— 于是"首页被下拉通知栏盖一下 / 用户切到别的 App 一下"之后，
        // 这台设备在蓝牙上就永久不可寻址了：对端点「建立连接」只会扫到广告、
        // 连上去发现 svc=false（实测手机日志 rpm 记录的正是这个）。
        // 待命保留在后台的代价只是几条广播包；弹框则改成回到前台再弹（见 onResume）。
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        CallBus.removeListener(smsReporter)
        consent.stopServing()
        // 配对通道不能留在后台：它占着蓝牙收发，Activity 走了就该收
        pairAgent?.cancel()
        pairAgent = null
        hostAgent?.cancel()
        hostAgent = null
        stopHostChannel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 状态刷新

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            // 两秒巡检一次。这些状态都是秒级的事，一秒一次换不来更多信息。
            // 点亮/熄灭的那一刻各条链路会主动调 refresh()，不靠这里兜。
            ui.postDelayed(this, 2000)
        }
    }

    /**
     * “连上了没有”的统一口径（用户 2026-12-30 定）。
     *
     * 平板 = 还挂在那次对接的热点上（[AppState.apJoined]），7303 断没断、投屏开没开都不算断开；
     * 手机 = 链路真的通了（它是热点宿主，没有“接入”这回事）。
     *
     * 全界面必须都走这一个函数：以前顶部副标题按这个口径、右上角设备列表却直接用
     * `AppState.connected`，于是 7303 抖一下重连的十几秒里，顶部写“已连接”、列表写
     * “未连接”，同屏两个答案。
     */
    private fun linkOn(): Boolean =
        if (settings.isSender) AppState.connected
        else (AppState.apJoined || AppState.connected)

    private fun refresh() {
        // "连上了没有"的口径（用户 2026-12-30 定）：
        //   平板 = 还挂在那次对接的热点上（ApState.apJoined），7303 断不断、投屏开不开都不算断开；
        //   手机 = 链路真的通了（它是热点宿主，没有"接入"这回事）。
        // 以前一律看 AppState.connected，结果平板只是丢了 7303 通道（正在重连），
        // 界面就刷成"未连接"，用户以为整条连接没了。
        val on = linkOn()

        // 点了投屏但对端地址还没学到（首次配对后热点刚起）：地址一出来就自己开始，
        // 不再让用户"等一会儿再点一次"——那看起来就像点了没反应。
        if (pendingCast && settings.isSender && !AppState.casting) {
            val h = settings.host.ifBlank { AppState.peerIp }
            if (h.isNotBlank()) {
                pendingCast = false
                settings.host = h
                requestCapture()
            }
        }

        // 「想连但还没连上」时由前台补一脚：从后台服务里再去起另一个前台服务，
        // Android 12+ 会按"后台启动"拒掉——手机一锁屏就复现，表现成点了没反应。
        // Activity 可见时启动是允许的，所以在这里兜。8 秒一次，对端迟迟不来也不至于打转。
        //
        // 两个角色各自只补自己该做的事，绝不互相代劳：
        //  - 手机：只保证 7303 监听在跑，不主动出连（出连会和平板的连接撞方向）；
        //  - 平板：只保证热点接入 + 拿网关去连手机 7303。
        val now = System.currentTimeMillis()
        if (now - linkTryAt > 8000) {
            if (settings.isSender && settings.wantChannel && !AppState.connected && !AppState.casting) {
                linkTryAt = now
                runCatching { LinkServerService.start(this, settings.channelPort) }
                    .onFailure { Log.w(TAG, "补起 7303 监听失败：${it.message}") }
            }
            if (!settings.isSender && settings.wantChannel && !AppState.connected) {
                linkTryAt = now
                // 不再用 AppState.apUp 当门闩：那个标志只在"我起过服务"时置真，服务被系统
                // 杀掉、或者热点被系统按空闲策略关掉之后它还是 true，于是这里一路跳过，
                // 热点永远不重建（实测红魔上就退化成"只有 7303 在听、wlan2 不存在"）。
                // 服务本身是幂等的，重复 start 只是再调一次 onStartCommand。
                runCatching {
                    startForegroundService(Intent(this, SoftApClient::class.java))
                    AppState.apUp = true
                }.onFailure { Log.w(TAG, "前台补起热点看护失败：${it.message}") }
                // 默认网关就是手机的热点地址；还没接上热点时它是空的，等下一轮。
                // 软 AP 网络没有默认路由（Android 判定无外网就不给 default route），
                // 所以蓝牙里报过来的地址要优先。
                val gw = peerIpFromBle.ifBlank { NetRoute.defaultGateway(this).orEmpty() }
                if (gw.isNotBlank()) {
                    runCatching {
                        startForegroundService(LinkService.startIntent(this, gw, settings.channelPort))
                    }.onFailure { Log.w(TAG, "前台补起链路失败：${it.message}") }
                }
            }
        }
        // 同样只在内容变化时才写：setText 每次都会触发一次 layout pass，
        // 每秒无条件写一遍，主线程就一直在做无意义的排版。
        val statusText = when {
            on && AppState.peerName.isNotBlank() -> "通信共享 · 已连接 ${AppState.peerName}"
            on -> "通信共享 · 已连接"
            AppState.casting -> "通信共享 · 正在发送"
            AppState.receiving -> "通信共享 · 等待对方连接"
            else -> "通信共享 · 未连接"
        }
        if (subTitle.text?.toString() != statusText) subTitle.text = statusText

        // 网络共享：两端连上就等于在共享了（用户 2026-12-30 定的口径）。
        // 以前要等隧道/VPN 就绪才点亮，结果是"明明能上网，卡片还写未开启"。
        val netOn = AppState.connected
        val netText = if (AppState.connected) "网络共享 · 已连接" else "需先连上手机"
        setFeature(iconNet, dotNet, subNet, netOn, netText)

        // 通信共享（通话 + 短信）"能不能用"从哪看，取决本机角色：
        //   发送端 = 拿我自己的 SIM 出去，看本机有没有 telephony；
        //   接收端 = 借用对方的 SIM，看对端 HELLO 声明的能力位。
        // 一律只看对端的话，手机明明插着卡却会显示"对方未声明语音能力"。
        val localTelephony = this.localTelephony
        val voiceCap = on && (
            if (settings.isSender) localTelephony
            else (AppState.peerCaps and CshrFrame.CAP_VOICE) != 0
            )
        val smsCap = on && (
            if (settings.isSender) localTelephony
            else (AppState.peerCaps and CshrFrame.CAP_SMS) != 0
            )
        // 通道通了只代表"这条能力可以用"，点亮要用户自己点开这张卡
        val voice = voiceCap && AppState.callOn
        val sms = smsCap && AppState.smsOn
        val commOn = voice || sms

        // 一张卡两种状态，叙述顺序按"用户最关心"排：正在通话 > 正有短信往来 >
        // 可用未开 > 对端不支持 > 还没连。短信那条单独提示，否则"能打电话但短信没开"看不出来。
        val commText = when {
            voice && AppState.callText.isNotEmpty() -> AppState.callText
            voice && AppState.smsText.isNotEmpty() -> AppState.smsText.take(18)
            voice && sms -> "通话与短信均已开启"
            voice -> "通话已开启 · 短信未开"
            sms -> "短信已开启 · 通话未开"
            voiceCap && smsCap -> "通道已就绪 · 点此开启"
            voiceCap -> "仅语音可用 · 对端未声明短信能力"
            smsCap -> "仅短信可用 · 对端未声明语音能力"
            on -> "对方未声明语音与短信能力"
            else -> "需先连上手机"
        }
        setFeature(iconComm, dotComm, subComm, commOn, commText)

        // 投屏：只有真的在收发画面才点亮。监听端开着、通道通了都只是"可以投"，不算开着。
        val castOn = AppState.casting || AppState.mirroring
        setFeature(
            iconCast, dotCast, subCast, castOn,
            when {
                AppState.casting -> "正在发送"
                AppState.mirroring -> "正在接收"
                on -> "通道已就绪 · 点此投屏"
                else -> "需先连上手机"
            },
        )

        // 配对入口永远是「配对扫描」：配对完成之后点它也不藏起来，
        // 只是改成弹设备信息（里面有取消配对），否则配对完就找不到重新配的路了。
        // 只在字面真变了才写。TextView.setText 收到一个新构造的相同字符串时不会短路，
        // 一路 requestLayout + invalidate 走到底；这块屏 2944×1840 一次全刷就是几十毫秒，
        // 每秒刷一遍，主线程就长期挂在这上面。
        val pairLabel = getString(R.string.pair_scan)
        if (btnPair.text?.toString() != pairLabel) btnPair.text = pairLabel

        // 广播开关：开着就写着"关闭广播"，一眼能看出来现在能不能被别人扫到
        val beaconLabel = getString(if (beaconOn) R.string.beacon_off else R.string.beacon_on)
        if (btnBeacon.text?.toString() != beaconLabel) btnBeacon.text = beaconLabel

        // 右列填历史配对设备：一台都没有就把整列收起来
        showPeerList()
    }

    // ------------------------------------------------------------ 配对设备列表

    /**
     * 右列：历史配对过的设备，最近配的在上，最多四台。
     *
     * 每行三件事：绿点/红点（这台现在连没连上）、名字与状态、这一台自己的
     * 「建立连接 / 断开连接」。通道同一时刻只有一条，所以只有"活动设备且链路在"
     * 那一行是绿的，其余都是红的——这也顺带回答了"我到底连着谁"。
     */
    private fun showPeerList() {
        val col = colPeer
        val box = boxPeer
        val list = pairStore.devices()
        val activeId = pairStore.active()?.peerId ?: ""

        // 内容没变就什么都不做，免得每秒重建把手上的点击打断
        val sig = buildString {
            append(if (linkOn()) "1" else "0").append('|').append(activeId)
            list.forEach {
                append(';').append(it.peerId).append(',').append(it.peerName)
                    .append(',').append(it.pairedAt)
            }
        }
        if (sig == peerSig) return
        peerSig = sig

        box.removeAllViews()
        if (list.isEmpty()) {
            col.visibility = View.GONE
            return
        }
        col.visibility = View.VISIBLE

        list.forEach { d ->
            val row = layoutInflater.inflate(R.layout.item_peer_device, box, false)
            // 绿点只在"这就是活动设备，且整条连接确实在"时亮；断开后立刻回红。
            // 判据和顶部副标题同一个（linkOn），否则 7303 抖动时两处会打架。
            val linked = linkOn() && d.peerId == activeId
            row.findViewById<View>(R.id.dot)
                .setBackgroundResource(if (linked) R.drawable.dot_online else R.drawable.dot_offline)
            row.findViewById<TextView>(R.id.name).text = d.peerName.ifBlank { "对端设备" }
            row.findViewById<TextView>(R.id.state).text = if (linked) {
                val plat = d.peerPlatform.takeIf { it.isNotBlank() && it != "—" }
                if (plat != null) "已连接 · $plat" else "已连接"
            } else {
                val at = fmtPairedAt(d.pairedAt)
                if (at.isNotEmpty()) "未连接 · 配对 $at" else "未连接"
            }

            val action = row.findViewById<TextView>(R.id.action)
            action.text = getString(if (linked) R.string.disconnect else R.string.connect_action)
            action.setOnClickListener { switchPeer(d.peerId, linked) }
            // 长按看这台是谁、解绑它（解绑只动这一条，其余保留）
            row.setOnLongClickListener {
                showPairedInfo(d.peerId)
                true
            }
            box.addView(row)
        }
    }

    /**
     * 点某台设备的「建立连接 / 断开连接」。
     *
     * 连着的那台点断开就是断链路；没连的点建立，先把活动设备切到它——每台的
     * 配对密钥不同，热点口令由密钥派生，切了设备不换密钥就连不上人家 —— 再建通道。
     * 如果当前正连着另一台，先静默收掉旧链路，避免两条同时挂着打架。
     */
    private fun switchPeer(peerId: String, linked: Boolean) {
        val t0 = android.os.SystemClock.elapsedRealtime()
        if (linked) {
            disconnectAll()
            Log.i("ASTime", "disconnectAll +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            return
        }
        if (AppState.connected || AppState.apUp) {
            val old = pairStore.active()?.peerId
            if (old != null && old != peerId) {
                Log.i(TAG, "切换活动配对设备：$old → $peerId，先收掉旧链路")
                silentDisconnect()
                Log.i("ASTime", "  silentDisconnect +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            }
        }
        val d = pairStore.setActive(peerId) ?: return
        syncActiveKey(d)
        Log.i("ASTime", "  setActive+syncKey +${android.os.SystemClock.elapsedRealtime() - t0}ms")
        // 不清 settings.host：它就是"上次连过的地址"，同一个热点里地址一般不变，
        // 清掉会让手机侧只能干等 ARP 学习，表现成点了「建立连接」半天没反应。
        // 真换了网段也不要紧，服务学到 ARP 后 AppState.peerIp 优先于它。

        // 先问、后连：对方点了同意才开热点/连热点。
        // **这里不能收自己的待命**。以前在发起前调了 consent.stopServing()，理由是
        // "待命和对端请求共用同一个 GATT server，会被待命那条吃掉"——但请求本身是靠
        // peerId + nonce + HMAC 区分的，自己不会自问自答；反过来把待命一收，这台设备
        // 在蓝牙上就不可寻址了。两端各自点过一次「建立连接」之后，就变成双方都收着
        // 自己的 server 互相对着扫：手机连平板拿到 svc=false，平板转头去轮询一个
        // 根本不存在热点（实测就是 AS-f8076f / AS-6840c5 / AS-ea64d4 轮着连、全 ENETUNREACH）。
        // 所以发起时只**确保**自己在待命，绝不关闭。
        val who = d.peerName.ifBlank { "对端设备" }
        if (!consent.isServing) {
            consent.startServing { ask -> showConsentAsk(ask) }
            FileLog.i(TAG, "发起前重新挂起待命")
        }
        toast("已向「$who」请求建立连接，等待对方确认")
        FileLog.i(TAG, "向 $peerId（$who）发起建连请求（蓝牙信令）")
        // 对端（手机）把热点名/口令直接报过来：平板照着连，一次就对。
        consent.onPeerAp = { ssid, pass, ip -> rememberPeerAp(ssid, pass, ip) }
        consent.request(
            peerId,
            onPeerIp = { ip ->
                // 对端点头并报上它热点里的地址：这就是平板该连的 7303。
                peerIpFromBle = ip
                if (settings.host != ip) settings.host = ip
                FileLog.i(TAG, "对端热点地址已记下：$ip")
            },
        ) { outcome ->
            when (outcome) {
                ConsentRunner.Outcome.ACCEPTED -> {
                    toast("「$who」已同意，正在建通道")
                    ensureChannel()
                    Log.i("ASTime", "  ensureChannel +${android.os.SystemClock.elapsedRealtime() - t0}ms")
                }

                ConsentRunner.Outcome.REJECTED -> {
                    toast("「$who」拒绝了本次连接请求")
                    // 不要在这里写 AppState.connected = false：被拒绝的是"这一次请求"，
                    // 跟已经存在的链路没有关系。直写会把另一条活着的链路（投屏/通信共享）
                    // 一起判死，界面就无端跳成"未连接"。
                    FileLog.w("AndroidShareHome", "对端拒绝本次请求，链路状态保持不动")
                }

                ConsentRunner.Outcome.NO_PEER ->
                    toast("没扫到对端：请确认对方 App 开着并停在首页")

                ConsentRunner.Outcome.STALE_KEY -> {
                    // 对端认得这个 id，但用来验签的密钥已经作废——通常是对端重装/清过
                    // 数据，deviceId 换了，本机这条记录就被落在旧 key 上。这条记录留着
                    // 只会每次都失败，直接删掉并让用户重配，比反复"无响应"好。
                    FileLog.w(TAG, "配对密钥已失效：$peerId（$who），删除本机记录等重配")
                    pairStore.remove(peerId)
                    toast("「$who」的配对已失效（对方重装过），请重新配对")
                }

                ConsentRunner.Outcome.TIMEOUT ->
                    toast("对端未响应：请确认对方 App 在前台")
            }
            // 问完（无论结果）回到待命，否则下一次对端来请求就没人应答了
            if (pairStore.isPaired && !isFinishing && !consent.isServing) {
                consent.startServing { ask -> showConsentAsk(ask) }
            }
            refresh()
        }
    }

    /**
     * 对端来请求建连：问人。
     *
     * 验证码两端显示同一个，用户对一眼再点同意。码对不上就是有人在中间动报文——
     * 这比"发起方生成一个码发过来"可靠，因为中间人改 nonce 只会让两端算出的码不同。
     */
    private fun showConsentAsk(ask: ConsentRunner.Ask) {
        if (isFinishing) return
        // 界面不在前台时不弹（弹了也看不见，用户回来时框已经超时了）：先攒着，
        // onResume 里补弹。请求本身有 60s 生命期，攒太久就作废，这不影响对端重试。
        if (!resumed) {
            pendingAsk = ask
            FileLog.i(TAG, "建连请求到达时界面不在前台，攒着等回来再弹")
            return
        }
        val name = ask.peerName.ifBlank { "对端设备" }
        // 这里**不用 AlertDialog 的 setPositiveButton**。
        //
        // 真机现象：框在屏幕上看得清清楚楚，「同意」怎么点都没反应；同一坐标用
        // `adb shell input tap` 注入却立刻生效（日志当场出现"回 ACCEPT"）。也就是说
        // 逻辑和坐标都没错，是系统对话框那条按钮面板（由主题提供）在 ColorOS 上没接住触摸。
        // 改成自己拼的 Dialog + 普通 Button：点击直接落在自己的 View 上，跟主题、
        // 按钮面板、窗口动画都无关。
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(px(22), px(20), px(22), px(12))
            setBackgroundColor(0xFFFFFFFF.toInt())
            minimumWidth = px(300)
        }
        box.addView(android.widget.TextView(this).apply {
            text = "「$name」请求与本机连接"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(0xFF1A1A1A.toInt())
        })
        // 用户 2026-12-30 定：这一步只确认"要不要连"，不再让两端对验证码。
        // 码还照旧算、照旧写日志（排查用），只是不摆在界面上——两台设备都是自己的，
        // 多一步对数字只会让人多点一下、多等二十秒。
        box.addView(android.widget.TextView(this).apply {
            text = "同意后开始建连，本机自动接入对方热点。"
            textSize = 14f
            setTextColor(0xFF666666.toInt())
            setPadding(0, px(10), 0, px(6))
            setLineSpacing(px(4).toFloat(), 1f)
        })
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            setPadding(0, px(16), 0, 0)
        }
        val btnReject = android.widget.Button(this).apply { text = "拒绝" }
        val btnAgree = android.widget.Button(this).apply { text = "同意" }
        row.addView(
            btnReject,
            android.widget.LinearLayout.LayoutParams(px(92), android.widget.LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        row.addView(
            btnAgree,
            android.widget.LinearLayout.LayoutParams(px(100), android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = px(10)
            },
        )
        box.addView(row)
        // 挂在 Activity 自己的布局上，不再新开独立窗口。
        //
        // 2026-12-30 复核：同一个「同意」按钮，`adb shell input tap` 注入能立刻生效
        // （日志当场出现"回 ACCEPT"），手指点却毫无反应 —— 逻辑、坐标、监听器都对，
        // 卡在"独立窗口收不收得到真实触摸"这一层。国产 ROM 会按窗口层级挡触摸，
        // 而注入事件直接投给目标窗口，所以从注入看一切正常，最容易误判。
        // 现在遮罩是 HomeActivity 内容区的一个普通子 View，跟"建立连接"按钮同一条
        // 事件路径，不再有第二层窗口。
        val host = findViewById<android.view.ViewGroup>(android.R.id.content)
        val mask = android.widget.FrameLayout(this).apply {
            setBackgroundColor(0x66000000)
            isClickable = true
            isFocusable = true
        }
        mask.addView(
            box,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER,
            ),
        )
        // 上一次的框还挂着（对端重发请求）就先摘掉，别叠成一摞
        consentMask?.let { old -> runCatching { host.removeView(old) } }
        host.addView(
            mask,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
        )
        consentMask = mask
        FileLog.i(TAG, "确认框已挂到 Activity 布局（不用独立窗口）")

        fun closeMask() {
            runCatching { host.removeView(mask) }
            if (consentMask === mask) consentMask = null
        }
        btnReject.setOnClickListener {
            ask.respond(false)
            toast("已拒绝本次连接请求")
            closeMask()
        }
        fun agreeNow() {
            consent.onPeerAp = { ssid, pass, ip -> rememberPeerAp(ssid, pass, ip) }
            ask.respond(true)
            toast("已同意，正在建通道")
            closeMask()
            // 起服务、读路由这些别压在 UI 线程上：一步没做完，整块界面就是"点了没反应"。
            Thread { ensureChannel() }.apply { isDaemon = true; start() }
        }
        btnAgree.setOnClickListener { agreeNow() }
        // 整个卡片都当"同意"：真机上出现过「拒绝能点、同意点不动」，既然这一步的默认
        // 期望就是同意，那就别让点击只落在一个 100dp 的小按钮上——点卡片里任何地方都算。
        box.setOnClickListener { agreeNow() }
        // 请求只有一段寿命（发起方那边等着应答）。到点必须把这个框收掉：
        // 留着它，用户点了"同意"其实是在往一条已经关掉的链路上写，界面上就是一直没反应。
        ask.onExpire = {
            closeMask()
            toast("请求已过期，请重新点「建立连接」")
        }
    }

    /**
     * 记下手机报来的热点凭据（热点名 / 口令 / 地址），并直接去接。
     *
     * 这里**不再弹二次确认**。凭据是手机在"同意建连"之后主动报过来的，热点名和口令
     * 都没有需要人判断的东西；再插一层"连接 XXX 的热点？"只会把流程卡住（真机实测
     * 平板就停在那个弹窗上，人不在跟前就再也不往下走）。人在手机那头已经确认过一次了。
     */
    private fun rememberPeerAp(ssid: String, pass: String, ip: String) {
        if (ssid.isBlank()) return
        val ipOk = ip.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
        if (ipOk) {
            peerIpFromBle = ip
            if (settings.host != ip) settings.host = ip
        }
        if (settings.isSender) {
            FileLog.i(TAG, "本机是热点宿主，凭据无需再确认：$ssid")
            return
        }
        FileLog.i(TAG, "收到手机热点凭据：$ssid 地址=${ip.ifBlank { "(空)" }}，直接接入")
        applyPeerAp(ssid, pass, ip)
    }

    private fun applyPeerAp(ssid: String, pass: String, ip: String) {
        settings.peerApSsid = ssid
        settings.peerApPass = pass
        if (ip.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) {
            peerIpFromBle = ip
            if (settings.host != ip) settings.host = ip
        }
        FileLog.i(TAG, "用户确认接入热点：$ssid")
        // 接热点和连 7303 是同一件事的两半，必须一起立起来。
        //
        // 真机踩过：这里只起了 SoftApClient，Wi-Fi 明明通了（平板 wlan0 拿到 10.57.86.x），
        // 可两端界面都写"未连接"——因为 wantChannel 还停在上次断开时的 false，
        // 前台那脚补连看它一眼就跳过了，谁都不去连手机的 7303。
        settings.wantChannel = true
        AppState.apUp = true
        // 平板角色：让热点接入服务立刻按这份凭据去连
        runCatching { startForegroundService(Intent(this, SoftApClient::class.java)) }
            .onFailure { FileLog.w(TAG, "起热点接入服务失败：${it.message}") }
        if (ip.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) {
            // 软 AP 网段没有默认路由，对端地址只能来自蓝牙里报过来的这个 ip。
            runCatching {
                startForegroundService(LinkService.startIntent(this, ip, settings.channelPort))
            }.onFailure { FileLog.w(TAG, "起链路失败：${it.message}") }
        }
        toast("正在连接热点 $ssid")
    }

    /** 把 [PairStore.active] 的密钥与热点口令同步进认证层（配对成功、切换设备、解绑后都要走一遍）。 */    private fun syncActiveKey(d: PairStore.Device?) {
        Pairing.usePairKey(d?.pairKey)
        if (d == null) return
        val pwd = Pairing.apPassphrase(d.pairKey)
        if (settings.apPassphrase != pwd) settings.apPassphrase = pwd
        Pairing.use(pwd)
    }

    /** 静默收链路：不提示、不清 wantChannel 之外的东西，给"切设备"用。 */
    private fun silentDisconnect() {
        stopService(ScreenCaptureService.stopIntent(this))
        stopService(MirrorService.stopIntent(this))
        startService(LinkService.stopIntent(this))
        stopService(Intent(this, SoftApHostService::class.java))
        stopService(Intent(this, SoftApClient::class.java))
        stopService(Intent(this, P2pHostService::class.java))
        stopService(Intent(this, P2pClient::class.java))
        AppState.netSharing = false
        AppState.apUp = false
        AppState.casting = false
        AppState.clearLink()
    }

    /** 配对时间压成"MM-dd HH:mm"，太长的串会把一行的状态挤断。 */
    private fun fmtPairedAt(ms: Long): String {
        if (ms <= 0) return ""
        return java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date(ms))
    }

    // ------------------------------------------------------------ 断开连接

    /**
     * 一键断掉当前链路：先把跑在这条链路上的服务停掉，再收通道，最后撤网段。
     *
     * 顺序不能反——先断网段的话，采集/投屏服务会在断网瞬间疯狂重连，
     * 日志里会刷一片失败，看起来像"连不上"而不是"我主动断的"。
     * 配对关系保留：断开的是连接，不是这份信任，下次还能直接用。
     */
    private fun disconnectAll() {
        // 谁是热点宿主，谁负责关热点。
        //  - 本机是手机：下面 stopService(SoftApHostService) 走 onDestroy 直接 stop-softap，
        //    平板侧靠“热点没了”自然就断开；
        //  - 本机是平板：自己没有关别人热点的能力，先请手机去关。
        // 两端都顺手发一条 BYE：对面收到就立刻收尾，收不到也不会卡住——
        // 手机会在 120 秒空闲回收时收掉热点，平板会自己扫到"热点已消失"后停止重连。
        val onAp = AppState.connected || AppState.apUp
        FileLog.i(TAG, if (settings.isSender) "手机断开：关热点并通知平板" else "平板断开：请手机关热点")
        consent.tellPeerStop { ok ->
            FileLog.i(TAG, "断开通知${if (ok) "已送达" else "没送到，等对端自己收尾"}")
        }

        stopService(ScreenCaptureService.stopIntent(this))
        stopService(MirrorService.stopIntent(this))
        startService(LinkService.stopIntent(this))
        stopService(Intent(this, SoftApHostService::class.java))
        stopService(Intent(this, SoftApClient::class.java))
        stopService(Intent(this, P2pHostService::class.java))
        stopService(Intent(this, P2pClient::class.java))

        // 平板这边还要把 Wi-Fi 关联撤掉：否则仍挂在一个“没有出口的热点”上，
        // 界面写着未连接、上网却是断的。只在刚才真走过热点链路时做，别去动家里那个 Wi-Fi。
        //
        // 必须在后台线程：这是 root 命令，而 RootShell 是一条全局串行的会话。
        // 以前它在 UI 线程上同步等 —— 正好撞上看护线程的 connect-network（每条最多 4 秒 ×
        // 3 个候选），主线程一排就是好几秒；超过 5 秒 InputDispatcher 就冻结整条输入流，
        // 表现就是“一点就没反应，锁屏解锁又好了”。
        if (!settings.isSender && onAp) {
            Thread({
                runCatching { com.androidshare.home.net.RootShell.exec("cmd wifi disconnect", 10) }
                    .onFailure { FileLog.w(TAG, "断开 Wi-Fi 失败：${it.message}") }
            }, "as-wifi-disc").apply { isDaemon = true; start() }
        }

        settings.wantChannel = false
        AppState.netSharing = false
        AppState.apUp = false
        AppState.casting = false
        AppState.clearLink()
        toast("已断开连接")
        Log.i(TAG, "用户点了断开连接，链路与相关服务全部收掉")
        refresh()
    }

    /**
     * 每张卡上一次刷成什么样，用来去抖。
     *
     * [refresh] 每秒跑一次，而 `setBackgroundResource` 每次都会重新解析 drawable、
     * 触发一次 invalidate。稳态下这四张卡的内容根本不变，却每秒重设 16 次属性，
     * 白白把主线程和内存都拖住（这台平板内存本来就吃紧，整机一忙就"卡住"）。
     */
    private val featureSig = HashMap<View, String>()

    private fun setFeature(
        icon: ImageView,
        dot: View,
        sub: TextView,
        on: Boolean,
        text: String,
    ) {
        val sig = "$on|$text"
        if (featureSig[sub] == sig) return
        featureSig[sub] = sig
        icon.setBackgroundResource(if (on) R.drawable.bg_tile else R.drawable.bg_tile_off)
        icon.imageTintList =
            ColorStateList.valueOf(getColor(if (on) R.color.accent else R.color.text_sub))
        dot.setBackgroundResource(if (on) R.drawable.dot_on else R.drawable.dot_off)
        sub.text = text
        sub.setTextColor(getColor(if (on) R.color.accent else R.color.text_sub))
    }

    // ------------------------------------------------------------ 通道（配对之后才开）

    /**
     * 没配对就不给开通道。
     *
     * 这不是为了多一次点击：链路靠配对密钥认证，没这份密钥就只能退回到热点口令派生值，
     * 那等于谁抄了口令都能连上来。所以按钮先拦住，并顺手把配对入口递出去。
     */
    private fun requirePaired(): Boolean {
        if (pairStore.isPaired) return true
        AlertDialog.Builder(this)
            .setTitle("先配对")
            .setMessage(
                "通道只在配对之后建立。\n\n" +
                    "A 端点右上「开启广播」，B 端点「配对扫描」→ 选中对方 → 两端显示同一个配对码，" +
                    "被请求方点确认即完成配对。",
            )
            .setPositiveButton("开启广播") { _, _ -> onBeaconClick() }
            .setNegativeButton("关闭", null)
            .show()
        return false
    }

    /**
     * 建通道：网段可达 + 一条 CSHR 连接，通话 / 短信 / 网络共享 / 投屏都跑在同一份上。
     *
     * 方向固定为**平板连手机**，两边各只跑一个角色：
     *  - 手机（提供方）：开软 AP 当网关 + 监听 7303，等平板连进来；
     *  - 平板（使用方）：接入那个热点 + 拿默认网关地址去连手机 7303。
     * 以前两边都会"既监听又出连"，同一对设备上开着两个方向，两条链路抢同一个
     * AppState，表现就是点一下卡住、状态来回跳。
     */
    private fun ensureChannel(then: (() -> Unit)? = null) {
        if (!requirePaired()) return
        val t0 = android.os.SystemClock.elapsedRealtime()

        // 记下这份愿望：对端晚接入时由各自的看护服务自动补连
        settings.wantChannel = true

        if (settings.isSender) {
            // 无条件拉起：软 AP 会被系统按空闲策略关掉，而 AppState.apUp 只在"我起过"时置真，
            // 拿它当门闩就等于"热点没了也不重建"。服务自己幂等，重复 start 只是再走一遍 onStartCommand。
            startForegroundService(Intent(this, SoftApHostService::class.java))
            AppState.apUp = true
            Log.i("ASTime", "    startSoftApHost +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            // 监听端必须常驻：平板一接进热点就会连过来。这里不等 ARP、也不主动出连。
            runCatching { LinkServerService.start(this, settings.channelPort) }
            toast("热点就绪后，平板会自动连上")
            then?.invoke()
        } else {
            startForegroundService(Intent(this, SoftApClient::class.java))
            AppState.apUp = true
            Log.i("ASTime", "    startSoftApClient +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            // 平板侧要有个监听端：ReceiverActivity 就是那个 CshrServer（7301，收画面）
            if (!AppState.receiving) startReceiver(ui = false)
            // 已经接上热点时默认网关就是手机，立刻连一次；还没接上就交给 refresh() 兜
            // 蓝牙报过来的地址优先：软 AP 网络没有默认路由，网关那条路会返回空。
            val gw = peerIpFromBle.ifBlank { NetRoute.defaultGateway(this).orEmpty() }
            if (gw.isNotBlank()) {
                startForegroundService(LinkService.startIntent(this, gw, settings.channelPort))
                Log.i("ASTime", "    linkTo($gw) +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            }
            toast(if (AppState.connected) "通道已就绪" else "正在接入热点，接上后自动连手机")
            then?.invoke()
        }
    }

    // 旧的 connectWhenPeerArrives（手机等 ARP 出现后主动去连平板）已删除：
    // 方向统一成"平板连手机"之后它没有调用者了，留着只会有人再把它接回去。

    // ------------------------------------------------------------ 投屏卡片

    // ------------------------------------------------------------ 投屏卡片

    private fun onCastClick() {
        if (AppState.casting) {
            startService(ScreenCaptureService.stopIntent(this))
            AppState.casting = false
            // 告诉对端这轮结束了：不然平板那边窗口一直挂着"正在接收"
            CallBus.sendBusiness(ShareMsg.encodeCast(ShareMsg.OP_CAST_STOP, castSeq()))
            toast("已停止发送")
            return
        }
        // 只有"真的在收画面"才算停：receiving 只表示 7301 的监听端立着（建通道时就会起），
        // 拿它判断会把用户第一次点投屏当成"停止接收"，点下去什么都发不出去。
        if (AppState.mirroring) {
            runCatching { stopService(MirrorService.stopIntent(this)) }
            AppState.receiving = false
            AppState.mirroring = false
            CallBus.sendBusiness(ShareMsg.encodeCast(ShareMsg.OP_CAST_STOP, castSeq()))
            toast("已停止接收")
            return
        }
        if (!requirePaired()) return
        // 出画面的方向固定是 手机 → 平板，与谁点这张卡片无关。
        if (settings.isSender) {
            // 热点必须同时起来，否则平板无处可连；采集自带重连，平板后接入也能自己连上
            startForegroundService(Intent(this, SoftApHostService::class.java))
            AppState.apUp = true
            settings.wantChannel = true
            // 先打招呼再要授权：反过来的话手机会先往 7301 发画面，而平板还没开始监听，
            // 那一段画面就白发了（用户看到的就是"点了投屏没反应"）。
            CallBus.sendBusiness(ShareMsg.encodeCast(ShareMsg.OP_CAST_OFFER, castSeq()))
            val host = settings.host.ifBlank { AppState.peerIp }
            if (host.isBlank()) {
                // 第一次用、还没有对方地址：先把 ARP 等出来，地址一学到就由 refresh() 自动接上
                pendingCast = true
                toast("热点正在开启，对端接入后自动开始投屏")
                ensureChannel()
                return
            }
            settings.host = host
            requestCapture()
        } else {
            // 平板侧：先把本地的接收端立起来（CshrServer 7301），再请手机开始采集。
            // 只做后半句的话，手机上根本没人去要录屏授权，什么都不会发生。
            startReceiver()
            val ok = CallBus.sendBusiness(ShareMsg.encodeCast(ShareMsg.OP_CAST_REQ, castSeq()))
            toast(if (ok) "已请手机开始投屏" else "通道未连接，投屏请求没发出")
        }
    }

    /** 投屏控制帧的序号：只用来在日志里对上是哪一次，不参与重传，取时间低 8 位够用。 */
    private fun castSeq(): Int = (System.currentTimeMillis() and 0xFF).toInt()

    private fun requestCapture() {
        // 地址不再靠手抄：配对之后由 ARP / 对端接入自动填进 settings.host，
        // 万一还没有就先建通道，连上后再点一次投屏即可。
        val host = settings.host.ifBlank { AppState.peerIp }
        FileLog.i(
            TAG,
            "申请采集：host=${host.ifBlank { "(空)" }} casting=${AppState.casting} " +
                "权限完整=${permsGranted()}",
        )
        if (host.isBlank()) {
            pendingCast = true
            toast("热点正在开启，对端接入后自动开始投屏")
            ensureChannel()
            return
        }
        settings.host = host
        // 通信共享的权限先要一遍，被拒也照样能投屏，只是对应功能降级
        if (!permsGranted()) {
            // 以前这里被 permAsked 门闩锁死：只要问过一次（哪怕用户点了同意），
            // 之后再走到这儿就什么都不做、连日志都没有，表现就是"平板点投屏，
            // 手机一点反应都没有"。改成每次都问，用户拒两次由系统自己压住。
            permAsked = true
            @Suppress("DEPRECATION")
            requestPermissions(PhoneTelephony.PERMISSIONS, REQ_PERMS)
            return
        }
        goCapture()
    }

    private fun permsGranted(): Boolean = PhoneTelephony.PERMISSIONS.all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT) {
            if (btPermsReady()) ble.startBeacon() else toast("没给蓝牙权限，配对扫描用不了")
            return
        }
        if (requestCode != REQ_PERMS) return
        val missing = PhoneTelephony.PERMISSIONS.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            toast("缺 ${missing.size} 项权限，通话短信会降级")
        }
        goCapture()
    }

    private fun goCapture() {
        FileLog.i(TAG, "起投屏（scrcpy-server），不再申请录屏授权")
        // 画面采集改走 scrcpy-server（root），不再需要 MediaProjection 授权框：
        // 点了投屏就直接起服务，"同意录屏"那一步整个消失。
        val intent = ScreenCaptureService.startIntent(this, settings.host, settings.port)
        // 投屏和通信共享各跑一条 CSHR 连接，平板侧 [CshrServer] 按连接分别受理，
        // 谁断了只影响谁。以前为了"平板只能挂一条"把只连不采的链路停掉，结果一开
        // 投屏通话短信就跟着断——现在不用让位了，两条并行。
        startService(intent)
        AppState.casting = true
        FileLog.i(TAG, "起采集服务 → ${settings.host}:${settings.port}")
        toast("开始投屏到 ${settings.host}:${settings.port}")
        Log.i(TAG, "起采集服务 → ${settings.host}:${settings.port}")
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) startTunnel()
            else toast("没给 VPN 授权，网络共享用不了")
        }
    }

    private fun startReceiver(ui: Boolean = true) {
        // 接收端也得先把网段接上：没有这条通路，手机那边连不进来。
        // 放在这里而不是只在 ensureChannel 里，是因为投屏卡片直接就能走到这一步。
        // 同样不吃 apUp 门闩：热点掉了就是掉了，服务幂等，再拉一次即可。
        if (!settings.isSender) {
            startForegroundService(Intent(this, SoftApClient::class.java))
            AppState.apUp = true
        }
        // 画面是悬浮小窗，平板本身继续可用：不再跳一个占满屏幕的页面。
        // 只建通道（ui=false）时不摆窗口——浮窗会压住主页右上的按钮，点不到「断开连接」。
        startForegroundService(MirrorService.startIntent(this, settings.port, ui))
        AppState.receiving = true
    }

    // ------------------------------------------------------------ 网络共享

    /**
     * 网络共享是平板借手机的数据出去。它必须排在链路之后：
     * 隧道里所有帧都要走那条已经连上的 CSHR 连接，没连上就开隧道只是白建一个 tun。
     */
    private fun onNetClick() {
        if (AppState.netSharing) {
            // 只关"共享"这一层：链路还在，通话 / 短信 / 投屏继续可用。
            // 以前这里连软 AP 和链路一起收，等于顺手把通道断了。
            AppState.netSharing = false
            stopService(Intent(this, TunnelVpnService::class.java))
            toast("网络共享已关闭（通道保留）")
            return
        }
        // 共享跑在通道上：先有通道再谈共享，没连上就去建
        if (!AppState.connected) {
            AppState.netSharing = true
            ensureChannel()
            toast("正在建通道，连上后即开启网络共享")
            return
        }
        AppState.netSharing = true
        toast("网络共享已开启")
    }

    /** 旧路线保留：VpnService 隧道，暂时不再从这里启动。 */
    private fun startTunnel() {
        startForegroundService(Intent(this, TunnelVpnService::class.java))
        toast("网络共享已开启")
        Log.i(TAG, "起隧道服务")
    }

    // ------------------------------------------------------------ 自带界面（平板）

    /**
     * 点「通信共享」：直接打系统拨号器。
     *
     * 应用内的拨号盘、短信界面已经在 2026-12-30 03:5x 按用户要求删掉了——
     * ALsim 现在是 LSPosed 钩进**系统自带**拨号器/短信里的一个按钮，
     * 所以这里只需要把用户送到系统拨号器，按键就在那儿。
     */
    private fun openSystemDialer() {
        runCatching { startActivity(Intent(Intent.ACTION_DIAL)) }
            .onFailure { toast("没找到可用的电话应用，先打开系统「电话」") }
    }

    // ------------------------------------------------------------ 配对

    /**
     * 配对不是"把口令换个地方写"：它是两台设备之间建立一份只有它们知道的密钥。
     * 配对成功后这条密钥优先于热点口令派生值，会话认证改用它（要重连一次才生效）。
     *
     * 已经有配对记录时，点进来就是管理页（看是谁、解绑），不再无条件重新配对——
     * 否则手滑一次就把正常的关系覆盖掉了。
     */
    /**
     * 「配对扫描」永远能扫：配过一台不代表不给配第二台，右列那四台就是配出来的。
     * 想解绑哪台，去右列长按那台。
     */
    private fun onPairClick() {
        // 这里原来先 consent.stopServing()"让位"。现在不必了：配对报文（0x01–0x04）
        // 和授权报文（0x21–0x23）在 BlePair 里按 type 精确路由，两条通道各占一个槽
        // （hostLink / consentLink），互不吞噬。而一旦撤了待命，本机在蓝牙上就不可寻址，
        // 对方那边正发着的建连请求会直接落空——配对和建连本来就没必要互相让路。
        startScan()
    }

    /** 这台配对的详情与解绑。列表行里长按某台进来；不传就是当前活动设备。 */
    private fun showPairedInfo(peerId: String? = null) {
        val d = peerId?.let { id -> pairStore.devices().firstOrNull { it.peerId == id } }
            ?: pairStore.active()
        if (d == null) {
            startScan()
            return
        }
        val name = d.peerName.ifBlank { "对端设备" }
        val at = fmtPairedAt(d.pairedAt)
        AlertDialog.Builder(this)
            .setTitle("已配对")
            .setMessage(
                "已与「$name」配对${if (at.isNotEmpty()) "\n配对时间：$at" else ""}\n\n" +
                    "配对密钥用于链路认证，改热点口令不会影响它。",
            )
            .setPositiveButton("解绑这台") { _, _ ->
                pairStore.remove(d.peerId)
                // 解完可能换了活动设备，密钥与热点口令都要跟着换；链路先静默收掉
                if (AppState.connected || AppState.apUp) silentDisconnect()
                syncActiveKey(pairStore.active())
                toast("已解绑「$name」，其余配对设备保留")
                refresh()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ------------------------------------------------------------ 配对：开启广播

    /**
     * A 端开广播：广播包里带本 App 的 Service UUID，别人扫到的就只会是装了安卓互联的设备。
     * 开了之后本机等别人连进来，配对请求由对方（扫描方）提出。
     *
     * 广播不是常驻的：不开就谁也不知道这台机器在附近，符合"没配对前什么都不启动"。
     */
    private fun onBeaconClick() {
        if (beaconOn) {
            stopHostChannel()
            refresh()
            toast("已关闭广播")
            return
        }
        if (!btPermsReady()) {
            askBtPerms()
            toast("先给蓝牙权限，广播要用")
            return
        }
        if (!ble.isEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("开启广播")
                .setMessage("蓝牙没开。广播靠蓝牙发，先在系统设置里把蓝牙打开。")
                .setPositiveButton("好", null)
                .show()
            return
        }
        // 广播和授权待命共用一个 GATT server，开配对广播前先让位
        // ——这条"让位"就是「发过去对方没反应」的根因：stopServing 会把授权通道
        // 一并撤掉，之后对端发来的 CONSENT_REQ 没人接。改成先把待命补回来再开配对通道，
        // 两条通道在 BlePair 里按报文 type 分开路由，不再互相顶掉。
        consent.startServing { ask -> showConsentAsk(ask) }
        openHostChannel()
    }

    // ------------------------------------------------------------ 配对：蓝牙扫描

    /**
     * 配对第一步不再是手填 IP，而是蓝牙扫描。
     *
     * 扫的是自定义 Service UUID，列表里只会出现装了本 App 的设备；
     * 点一台过去就连它的配对通道，握手由本端（扫描方）发起。
     *
     * 这里**不**开本机广播：一端广播、一端扫描，角色不重叠，界面和密钥都不会打架。
     */
    private fun startScan() {
        if (!btPermsReady()) {
            askBtPerms()
            toast("先给蓝牙权限，配对扫描要用")
            return
        }
        if (!ble.isEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("配对扫描")
                .setMessage("蓝牙没开。配对靠蓝牙发现设备，先在系统设置里把蓝牙打开。")
                .setPositiveButton("好", null)
                .show()
            return
        }

        // 扫之前先把自己也挂上广播。
        //
        // 这是"配对可能不成功"最典型的一种：两端都点「配对扫描」就变成两边都在扫、
        // 没人广播，**物理上互相看不见**（真机实测两端日志都是「扫描结束，发现 0 台」）。
        // 广播和扫描在同一个 adapter 上可以并存，所以本机既广播又扫描，任一端点
        // 「配对扫描」都能发现对方，不必先教用户"只能一边点广播"。
        if (!beaconOn) openHostChannel(quiet = true)

        val d = AlertDialog.Builder(this)
            .setTitle("配对扫描")
            .setMessage(getString(R.string.pair_scanning))
            .setNegativeButton("取消") { _, _ -> ble.stopScan() }
            .create()
        d.show()

        ble.scan(SCAN_MS, { _ ->
            // 中间结果不刷新列表：重建对话框会让"取消"点不稳
        }, { peers ->
            post {
                if (d.isShowing) d.dismiss()
                onScanDone(peers)
            }
        })
    }

    private fun onScanDone(peers: List<BlePeer>) {
        if (peers.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("没扫到设备")
                .setMessage(
                    "附近没有在广播的「安卓互联」设备。\n\n" +
                        "让对方那一端点一下「开启广播」（两边蓝牙都要开着），再扫一次。",
                )
                .setPositiveButton("重新扫描") { _, _ -> startScan() }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val labels = peers.map { "${it.name}    ${signalText(it.rssi)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择配对设备")
            .setItems(labels) { _, which -> pickPeer(peers[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickPeer(peer: BlePeer) {
        val d = AlertDialog.Builder(this)
            .setTitle("配对")
            .setMessage("正在连到「${peer.name}」…")
            .setNegativeButton("取消", null)
            .create()
        d.show()

        // 谁连过去谁就是发起方：链路由它建立，配对请求也由它提出。
        // 这一整段只走蓝牙，不碰 Wi-Fi、不碰热点——配对完成才去开通道。
        ble.openClientChannel(peer.device, { ch ->
            FileLog.i(TAG, "配对通道已开 → 交给 PairAgent（peer=${peer.name}）")
            post {
                if (d.isShowing) d.dismiss()
                pairAsInitiator(ch, peer.name)
            }
        }, { why ->
            FileLog.w(TAG, "配对通道没开起来：$why")
            post {
                if (d.isShowing) d.dismiss()
                toast("连不上「${peer.name}」：$why")
            }
        })
    }

    private fun signalText(rssi: Int): String = when {
        rssi >= -55 -> "强"
        rssi >= -70 -> "中"
        else -> "弱"
    }

    private fun btPermsReady(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return BT_PERMS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun askBtPerms() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val need = BT_PERMS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) {
            @Suppress("DEPRECATION")
            requestPermissions(need.toTypedArray(), REQ_BT)
        }
    }

    /**
     * A 端开广播：起 GATT server + 带 UUID 的广播，等对端连进来。
     *
     * 这里**不弹任何对话框**：刚开广播时没人连，先弹"配对请求"反而莫名其妙。
     * 真正的对话框等对端把请求写进来、双方算出同一个码之后才开。
     */
    private fun openHostChannel(quiet: Boolean = false) {
        if (beaconOn) return
        ble.openHostChannel({ ch ->
            post {
                beaconOn = true
                refresh()
                if (!quiet) toast(getString(R.string.beacon_waiting))
                // 被动侧不跟主动侧抢 [pairAgent] 那个槽：以前这里也调 newAgent()，
                // 平板那边只要残留一个主动侧的僵尸状态机，手机端"被连进来"时就建不出
                // 状态机，只能把通道一关——表现成对端永远等不到回应。
                hostAgent?.let { runCatching { it.cancel() } }
                val agent = makeAgent()
                hostAgent = agent
                agent.runOnChannel(false, ch, object : PairAgent.Listener {
                    override fun onWaiting() = Unit

                    override fun onCode(code: Int, peerName: String, role: Byte) = post {
                        showJoinDialog(agent, code, peerName)
                    }

                    override fun onPaired(peerName: String) = post {
                        syncActiveKey(pairStore.active())
                        pairDialog?.takeIf { it.isShowing }?.apply {
                            setMessage(pairedDoneText(peerName))
                            getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = false
                            getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                        }
                        if (hostAgent === agent) hostAgent = null
                        // 配上了就不用再招手了
                        stopHostChannel()
                        refresh()
                    }

                    override fun onRejected(reason: String) = post {
                        pairDialog?.takeIf { it.isShowing }?.apply {
                            setMessage("配对未完成：$reason")
                            getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = false
                            getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                        }
                        if (hostAgent === agent) hostAgent = null
                    }

                    override fun onFailed(reason: String) = post {
                        Log.w(TAG, "被动配对失败：$reason")
                        if (hostAgent === agent) hostAgent = null
                    }
                })
            }
        }, { why ->
            post { Log.w(TAG, "起配对广播失败：$why") }
        })
    }

    /** 对端连进来提请求时的确认框：显示码，由本机用户点头。 */
    private fun showJoinDialog(agent: PairAgent, code: Int, peerName: String) {
        val d = AlertDialog.Builder(this)
            .setTitle("配对请求")
            .setMessage(
                "「$peerName」请求与本机配对。\n\n配对码\n${PairCrypto.formatCode(code)}\n\n" +
                    "核对对方屏幕上是同一串，一致再点「确认」。",
            )
            .setPositiveButton("确认") { _, _ -> agent.confirm() }
            .setNegativeButton("拒绝") { _, _ -> agent.reject() }
            .create()
        d.setOnDismissListener { if (hostAgent === agent) hostAgent = null }
        d.show()
        pairDialog = d
    }

    /** 发起方：请求已发出，把码显示出来，等对面确认。 */
    private fun pairAsInitiator(ch: PairChannel, peerNameHint: String) {
        FileLog.i(TAG, "pairAsInitiator 进入：pairAgent=${pairAgent != null} finishing=$isFinishing")
        // 自己要连过去了，就别再挂着"等别人连进来"的广播，
        // 否则两套通道同时对端说话，界面和密钥都会打架。
        stopHostChannel()

        // 主动发起是用户刚点下的动作，优先级高于任何残留状态机。
        // 以前这里只判断"有没有旧 agent"，有就直接放弃——可旧 agent 可能是上一次
        // 失败后没走完 onFailed 留下的僵尸（界面早关了、通道早断了），结果这台机器
        // 从此再也配对不成功，只能重启 App（真机复现：pairAgent=true finishing=false
        // → 新建状态机失败 → 关通道）。所以这里先作废旧的重建。
        pairAgent?.let { old ->
            FileLog.w(TAG, "pairAsInitiator：清掉残留的旧配对状态机重建")
            runCatching { old.cancel() }
            pairAgent = null
        }

        val agent = newAgent() ?: run {
            FileLog.w(TAG, "pairAsInitiator：新建状态机失败（已有配对在进行），关通道")
            try {
                ch.close()
            } catch (_: Exception) {
            }
            return
        }
        val d = AlertDialog.Builder(this)
            .setTitle("配对请求已发出")
            .setMessage("已连上「$peerNameHint」，正在交换密钥…")
            .setNegativeButton("取消") { _, _ -> endPair("已取消配对") }
            .create()
        d.setOnDismissListener { if (pairAgent === agent) pairAgent = null }
        d.show()
        pairDialog = d

        agent.runOnChannel(true, ch, object : PairAgent.Listener {
            override fun onWaiting() = Unit

            override fun onCode(code: Int, peerName: String, role: Byte) = post {
                d.setMessage(
                    "「$peerName」已收到配对请求。\n\n配对码\n${PairCrypto.formatCode(code)}\n\n" +
                        "核对对方屏幕上是同一串，对上之后在那台设备上点「确认」。",
                )
            }

            override fun onPaired(peerName: String) = post {
                syncActiveKey(pairStore.active())
                d.setMessage(pairedDoneText(peerName))
                d.getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                if (pairAgent === agent) pairAgent = null
                stopHostChannel()
                refresh()
            }

            override fun onRejected(reason: String) = post {
                d.setMessage("配对未完成：$reason")
                d.getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                if (pairAgent === agent) pairAgent = null
            }

            override fun onFailed(reason: String) = post {
                d.setMessage("配对失败：$reason")
                d.getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                if (pairAgent === agent) pairAgent = null
            }
        })
    }

    private fun pairedDoneText(peerName: String) = buildString {
        append("已与「$peerName」配对完成。\n\n")
        append("从现在起认证用这把配对密钥，改热点口令不会影响它。")
        append("接下来去开共享通道（网络共享 / 投屏）就能按这个身份连上。")
    }

    /** 收掉"等别人连进来"的那套：停广播、关 server、撤掉被动配对的状态机。 */
    private fun stopHostChannel() {
        beaconOn = false
        hostAgent?.cancel()
        hostAgent = null
        // 授权待命要用同一条广播被对端找到，这里不能连它一起撤。
        // 以前无条件 stopBeacon：配对一结束广播就没了，对端下次点「建立连接」
        // 扫 3 秒扫到 0 台，直接判「没扫到任何装了本 App 的设备」——真机复现过。
        if (!consent.isServing) {
            try {
                ble.stopBeacon()
            } catch (_: Exception) {
            }
        }
    }

    /** 本机在 Wi-Fi 上的地址；给蓝牙特征读走的现值。 */
    private fun localIpv4(): String {
        // 只报热点（软 AP）的地址。红魔上 wlan0 是上游 Wi-Fi（家里路由 192.168.3.x）、
        // wlan2 才是热点（10.94.52.155）；退到"第一个 wlan 接口"就会把 wlan0 报给
        // 对端，平板拿着一个它根本不在的网段去连，永远 ENETUNREACH。
        // 热点还没起来时**宁可返回空**：对端会重试读取，等热点就绪再拿到真地址。
        val ap = AppState.apIp
        if (ap.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) return ap
        return ""
    }

    // ---- 旧的 TCP 配对入口（手填 IP / 监听 7302）已废弃：
    // 配对必须能在"两端都还没有网络"时完成，所以整条流程搬到了蓝牙上。

    private fun makeAgent(): PairAgent = PairAgent(pairStore).also {
        it.deviceName = DeviceInfo.model(this)
        // 这三项随 HELLO 一起过去，对端首页右列就能显示，不用配完再单独问一遍
        it.deviceVersion = DeviceInfo.version()
        it.devicePlatform = DeviceInfo.platform()
        it.deviceKernel = DeviceInfo.kernel()
    }

    private fun newAgent(): PairAgent? {
        if (pairAgent != null) {
            toast("已有配对流程在进行")
            return null
        }
        return makeAgent().also { pairAgent = it }
    }

    private fun endPair(msg: String) {
        pairAgent?.cancel()
        pairAgent = null
        pairDialog?.dismiss()
        pairDialog = null
        stopHostChannel()
        toast(msg)
    }

    // ------------------------------------------------------------ 设置

    private fun showSettings() {
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val rg = v.findViewById<RadioGroup>(R.id.rg_role)
        val etHost = v.findViewById<EditText>(R.id.et_host)
        val etPort = v.findViewById<EditText>(R.id.et_port)

        rg.check(if (settings.isSender) R.id.rb_send else R.id.rb_recv)
        etHost.setText(settings.host)
        etPort.setText(settings.port.toString())

        AlertDialog.Builder(this)
            .setTitle("设置")
            .setView(v)
            .setPositiveButton("保存") { _, _ ->
                settings.role = if (rg.checkedRadioButtonId == R.id.rb_recv) {
                    AppSettings.ROLE_RECV
                } else {
                    AppSettings.ROLE_SEND
                }
                settings.host = etHost.text.toString()
                etPort.text.toString().toIntOrNull()
                    ?.takeIf { it in 1..65535 }
                    ?.let { settings.port = it }
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun post(block: () -> Unit) {
        ui.post(block)
    }

    /**
     * 弹一条短提示。
     *
     * 必须容忍从没有 Looper 的后台线程调用：`ensureChannel()` 这类"起服务 + 读路由"的重活
     * 已经挪到工作线程里跑了，它中途还要 toast。直接 `Toast.makeText(...).show()` 会抛
     * `Can't toast on a thread that has not called Looper.prepare()` 把整个进程打死
     * （真机崩在 showConsentAsk 点「同意」那一下）。没有 Looper 就 post 回主线程。
     */
    private fun toast(s: String) {
        if (Looper.myLooper() == null) {
            post { runCatching { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() } }
            return
        }
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "AndroidShareHome"
        private const val REQ_PERMS = 1002
        private const val REQ_VPN = 1003
        private const val REQ_BT = 1004

        /** 扫太久用户会以为卡住；6 秒够走到隔壁房间。 */
        // 3.5 秒而不是 6 秒：广播方是 LOW_LATENCY 广播（100ms 间隔），第一秒内就该出现。
        // 真出现不了，多等 2.5 秒也只是把一个空列表递得更晚。
        private const val SCAN_MS = 3500L

        /** 手机侧等对端接进热点、ARP 里出现地址的上限。 */

        private val BT_PERMS = arrayOf(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_ADVERTISE,
        )

        /** 联调入口：am start --ez netAutoStart true 直接拉起网络共享，省掉人工点卡片。 */
        const val EXTRA_NET_AUTOSTART = "netAutoStart"

        /**
         * 平板点了投屏：由 [com.androidshare.home.cast.CastAgent] 拉起首页时带上的标记。
         * 看到它就当场走录屏授权，用户不用再回首页点一次卡片。
         */
        const val EXTRA_CAST_REQ = "as_cast_req"

        /** 权限只问一次，跨 Activity 重建保留。 */
        private var permAsked = false

        /** 点了投屏但还在等对端地址：学到地址后由 refresh() 自动续上。 */
        private var pendingCast = false
    }
}
