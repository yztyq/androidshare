package com.androidshare.home

import android.bluetooth.BluetoothDevice
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.androidshare.ble.BlePair
import com.androidshare.ble.BlePeer
import com.androidshare.ble.ConsentCrypto
import com.androidshare.ble.ConsentWire
import com.androidshare.pair.PairStore
import com.androidshare.pair.PairWire
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 二次连接的「请示 / 许可」。
 *
 * ## 分工
 *
 * - **发起方** [request]：扫描 → 连上对方 GATT → 发一条 REQ → 等对方点头。
 *   点头之前**不开热点、不连热点、不建任何通道**。
 * - **应答方** [startServing]：App 在首页时一直待命（广播 + GATT server），
 *   收到 REQ 先验签名，通过才把「谁想连你、验证码是多少」交给 UI 弹框。
 *
 * ## 为什么应答方"不认识的人一律不回应"
 *
 * 如果对任何写进来的 REQ 都回一个 REJECT，那么扫到隔壁家的设备也会回一句
 * "拒绝"，发起方就没法区分"对方拒绝了"和"连错人了"。核实不到 `peerId` 或者
 * HMAC 不对，就当作没听见，发起方超时后自然会去试下一台。
 *
 * ## 为什么验证码两端显示同一个
 *
 * 码由 `HMAC(pairKey, nonce)` 派生。中间人拿不到 `pairKey`，改 `nonce` 只会让两端
 * 算出不同的码，用户一比就露馅——这比"发起方生成一个码发过去"强得多。
 */
class ConsentRunner(
    private val ctx: android.content.Context,
    private val ble: BlePair,
    private val store: PairStore,
) {

    enum class Outcome { ACCEPTED, REJECTED, STALE_KEY, NO_PEER, TIMEOUT }

    /**
     * 一次等待人点头的请求。
     *
     * 有寿命：发起方的等待窗口只有 20 秒，过了这一刻再点"同意"，
     * 那边的通道早收掉了，点了也只会静默失败（真机现象：弹窗一直挂在屏幕上，
     * 人点了半天"没反应"，还以为界面卡了）。所以到点必须把框收掉、把点击作废。
     */
    class Ask(
        val peerId: String,
        val peerName: String,
        val code: String,
        private val inner: (Boolean) -> Unit,
    ) {
        @Volatile private var expired = false
        @Volatile private var answeredFlag = false

        /** 寿命到了：UI 层拿它收掉弹窗。 */
        var onExpire: (() -> Unit)? = null

        /** 是否已经点过（同意/拒绝）——重复点直接忽略，别把同一条链路写两遍。 */
        val answered: Boolean get() = answeredFlag

        fun respond(allow: Boolean) {
            if (expired || answeredFlag) {
                FileLog.w(TAG, "这次请求已${if (expired) "过期" else "答复过"}，忽略点击")
                return
            }
            answeredFlag = true
            inner(allow)
        }

        internal fun expire() {
            if (answeredFlag || expired) return
            expired = true
            onExpire?.invoke()
        }
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var serving = false
    @Volatile private var requesting = false

    /**
     * 本次请求的起始时刻（`elapsedRealtime`）。
     *
     * `requesting` 是"同一时刻只允许一次请求"的门闩，但光有一个布尔值会变成永久静默：
     * 扫描/连接一旦卡住（`tryOne` 最坏 70s，多台设备叠加更久），后续每次点击都在
     * `request()` 第一行被 return 掉，界面上既不弹框也不提示、日志里也什么都没有——
     * 实测就是这样"点了没反应"。所以超过 [REQUEST_STALE_MS] 视为上一次已经失联，
     * 允许重新发起。
     */
    @Volatile private var requestSince = 0L

    /** 最近一次 ACCEPT / PKT_PUSH 包里带过来的对端热点地址。 */
    @Volatile private var lastAcceptedIp = ""

    /** 对端报过来的热点名与口令（手机开热点、平板照着连）。 */
    @Volatile private var lastApSsid = ""
    @Volatile private var lastApPass = ""

    /** 被动方收到手机推过来的热点凭据时回调（A=平板 的那条路径）。 */
    var onPeerAp: ((String, String, String) -> Unit)? = null

    /** 对端要断开：热点在本机（手机）时就把热点关掉，本机是平板时只做本地收尾。 */
    var onPeerBye: (() -> Unit)? = null

    val peerAp: Triple<String, String, String>?
        get() = lastApSsid.takeIf { it.isNotBlank() }?.let { Triple(it, lastApPass, lastAcceptedIp) }

    val isServing: Boolean get() = serving
    val isRequesting: Boolean get() = requesting

    private fun myName(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}".replaceFirstChar { it.uppercase() }

    // ------------------------------------------------------------ 应答方

    /** 开始待命。重复调用安全。 */
    fun startServing(onAsk: (Ask) -> Unit) {
        if (serving) return
        serving = true
        FileLog.i(TAG, "startServing：开始待命")
        serveOnce(onAsk)
    }

    fun stopServing() {
        FileLog.i(
            TAG,
            "stopServing：由 " + Throwable().stackTrace.drop(1).take(3).joinToString(" ← ") { "${it.methodName}:${it.lineNumber}" },
        )
        serving = false
        try {
            ble.stopConsentHost()
        } catch (_: Exception) {
        }
    }

    private fun serveOnce(onAsk: (Ask) -> Unit) {
        if (!serving) return
        FileLog.i(TAG, "应答待命：开 GATT server 等 REQ")
        ble.openConsentHost({ link ->
            FileLog.i(TAG, "应答 GATT 已开，开始等 REQ")
            Thread({
                var handed = false
                try {
                    while (serving) {
                        FileLog.i(
                            TAG,
                            "等 REQ 中 serving=$serving link=${System.identityHashCode(link)}",
                        )
                        val p = link.readPacket(180_000)
                        if (p == null) {
                            FileLog.w(TAG, "等 REQ 超时（3 分钟），重新挂起待命")
                            continue
                        }
                        FileLog.i(TAG, "应答通道收到包 type=${p.first} ${p.second.size}B")
                        // 「我要断开」：不自作主张断谁，只把决定交给上层——
                        // 手机收到就关热点，平板收到只做本地收尾（它本来也不开热点）。
                        if (p.first == ConsentWire.PKT_BYE) {
                            FileLog.i(TAG, "对端请求断开（BYE），交给上层收尾")
                            main.post { onPeerBye?.invoke() }
                            try {
                                link.close()
                            } catch (_: Exception) {
                            }
                            serveOnce(onAsk)
                            return@Thread
                        }
                        if (p.first != ConsentWire.PKT_REQ) continue
                        val req = ConsentWire.parseReq(p.second)
                        if (req == null) {
                            FileLog.w(TAG, "REQ 解析失败（${p.second.size}B，type=${p.first}）")
                            continue
                        }
                        val d = store.devices().firstOrNull { it.peerId == req.peerId }
                        if (d == null) {
                            FileLog.w(TAG, "不认识的 ${req.peerId} 来请求，不回应")
                            continue
                        }
                        val expect = ConsentCrypto.proof(d.pairKey, req.nonce, req.peerId, req.peerName)
                        if (!ConsentCrypto.verify(expect, req.proof)) {
                            // id 认识、密钥对不上：本机这份记录已经过期（对端重装过 App、
                            // deviceId 换过，或同一台设备配了两次）。原来这里静默丢弃，
                            // 发起方只能白等 60 秒，界面就是"点了没反应"。回一个 STALE
                            // 让它直接提示去重新配对。
                            FileLog.w(TAG, "${d.peerName} 的 REQ 签名对不上（本地记录已过期），回 STALE")
                            try {
                                link.write(
                                    PairWire.encode(
                                        ConsentWire.PKT_STALE,
                                        ConsentWire.echo(req.nonce),
                                    ),
                                )
                            } catch (_: Exception) {
                            }
                            try {
                                link.close()
                            } catch (_: Exception) {
                            }
                            serveOnce(onAsk)
                            return@Thread
                        }
                        val code = ConsentCrypto.code(d.pairKey, req.nonce)
                        val shown = req.peerName.ifBlank { d.peerName }
                        FileLog.i(TAG, "收到 ${d.peerName} 的建连请求，验证码 $code")
                        // 已经连着就别再打扰人。真机上反复出现这一幕：链路好好的，
                        // 对端又发一次 REQ（它那侧按钮还没切成「断开连接」），平板就弹个框；
                        // 人一看框就去点「同意」，点完又把链路重建一遍——界面闪、看着像卡了。
                        // 这时谁都没错，只是不该问：把当前凭据原样回过去，链路保持不动。
                        if (com.androidshare.share.AppState.connected) {
                            val s = AppSettings(ctx)
                            val ip = lastAcceptedIp.ifBlank { s.host }
                            FileLog.i(
                                TAG,
                                "已连接，直接回 ACCEPT（不再问人）：热点=${s.peerApSsid.ifBlank { "(空)" }}",
                            )
                            try {
                                link.write(
                                    PairWire.encode(
                                        ConsentWire.PKT_ACCEPT,
                                        ConsentWire.accept(req.nonce, s.peerApSsid, s.peerApPass, ip),
                                    ),
                                )
                                Thread.sleep(400)
                            } catch (_: Exception) {
                            }
                            try {
                                link.close()
                            } catch (_: Exception) {
                            }
                            serveOnce(onAsk)
                            return@Thread
                        }
                        FileLog.i(TAG, "收到「${d.peerName}」的建连请求，验证码 $code，等用户点头")
                        // 先回一条回执：让人在这头慢慢看验证码，那头别 20 秒就判超时。
                        // 发起方收到它就重置等待窗口（见 tryOne 里的读包循环）。
                        try {
                            link.write(
                                PairWire.encode(ConsentWire.PKT_RCV, ConsentWire.echo(req.nonce)),
                            )
                            FileLog.i(TAG, "已回回执 RCV：请求已收到，等人确认")
                        } catch (_: Exception) {
                        }
                        handed = true
                        val answered = CountDownLatch(1)
                        val ask = Ask(d.peerId, shown, code) { allow ->
                                    Thread({
                                        try {
                                            val payload = if (allow) {
                                                // 按新流程：谁被确认、谁是手机，谁就把热点开起来，
                                                // 然后把 (热点名, 口令, 地址) 一起回给发起方。
                                                //   A=手机：点"同意"即开热点 → 凭据随 ACCEPT 回去；
                                                //   A=平板：热点由对端（手机）来开，这条 ACCEPT 先空着，
                                                //           手机的凭据走 PKT_PUSH 补过来。
                                                val ap = if (com.androidshare.home.Role.isPhone(ctx)) {
                                                    try {
                                                        com.androidshare.home.net.SoftApHostService
                                                            .startAndWait(ctx, 8_000)
                                                    } catch (t: Throwable) {
                                                        FileLog.w(TAG, "起热点失败：${t.message}")
                                                        null
                                                    }
                                                } else {
                                                    null
                                                }
                                                if (ap != null) {
                                                    FileLog.i(TAG, "回 ACCEPT，热点=${ap.first} 地址=${ap.third}")
                                                    ConsentWire.accept(req.nonce, ap.first, ap.second, ap.third)
                                                } else {
                                                    val ip = awaitApIp(1_000)
                                                    FileLog.i(TAG, "回 ACCEPT，热点凭据待推送，地址=${ip.ifBlank { "(空)" }}")
                                                    ConsentWire.accept(req.nonce, "", "", ip)
                                                }
                                            } else {
                                                ConsentWire.echo(req.nonce)
                                            }
                                            link.write(
                                                PairWire.encode(
                                                    if (allow) ConsentWire.PKT_ACCEPT else ConsentWire.PKT_REJECT,
                                                    payload,
                                                ),
                                            )
                                            // A=平板 的那条路径：热点由对端（手机）开，凭据走 PKT_PUSH
                                            // 补过来。这条链路刚写完应答还开着，就地等一会儿。
                                            // 等不到也不影响什么——凭据本来就是"能连就更好"的加速信息。
                                            if (allow && !com.androidshare.home.Role.isPhone(ctx)) {
                                                val end = SystemClock.elapsedRealtime() + 12_000
                                                while (SystemClock.elapsedRealtime() < end) {
                                                    val left =
                                                        (end - SystemClock.elapsedRealtime()).coerceAtLeast(500)
                                                    val q = link.readPacket(left) ?: break
                                                    if (q.first != ConsentWire.PKT_PUSH) continue
                                                    val ap = ConsentWire.parsePushAp(q.second)
                                                    if (ap != null && ap.first.isNotBlank()) {
                                                        FileLog.i(
                                                            TAG,
                                                            "收到手机推来的热点：${ap.first} 地址=${ap.third}",
                                                        )
                                                        lastApSsid = ap.first
                                                        lastApPass = ap.second
                                                        lastAcceptedIp = ap.third
                                                        main.post { onPeerAp?.invoke(ap.first, ap.second, ap.third) }
                                                    }
                                                    break
                                                }
                                            }
                                        } catch (_: Exception) {
                                        }
                                        // 这条通道一问一答就用完了：收掉再开一条继续待命，
                                        // 不然下一次请求会写到已经断掉的链路上。
                                        // 但写完不能立刻断：BLE 的写是异步落地的，链路一断
                                        // 这一包就丢在半路，对端只能等到 20 秒超时（真机复现：
                                        // 手机 12 秒后才回 ACCEPT，平板恰好在同一秒判 TIMEOUT）。
                                        try {
                                            Thread.sleep(400)
                                        } catch (_: InterruptedException) {
                                        }
                                        try {
                                            link.close()
                                        } catch (_: Exception) {
                                        }
                                        serveOnce(onAsk)
                                    }, "as-consent-reply").apply { isDaemon = true; start() }
                                    answered.countDown()
                        }
                        main.post { onAsk(ask) }
                        // 等用户点头，但必须设上限。原来这里直接 return@Thread（读线程退出、
                        // 不重挂待命）：只要弹框没人点（界在后台、用户没看见、被别的框盖住），
                        // 这条待命就永久停摆——之后对端再发 REQ 会写到这条死链路上，
                        // 手机日志只剩「路由 type=33 → 授权通道」，再没有「应答通道收到包」，
                        // 对端永远等不到应答（实测就是这样卡住的）。
                        if (!answered.await(CONFIRM_WAIT_MS, TimeUnit.MILLISECONDS)) {
                            FileLog.w(TAG, "等用户点头超时（${CONFIRM_WAIT_MS / 1000}s），收掉通道重新挂起")
                            // 弹窗也必须收掉：发起方那边的通道已经等着过期了，
                            // 框还留在屏幕上就是个"点不动的僵尸框"（真机原样复现）。
                            main.post { ask.expire() }
                            try {
                                link.close()
                            } catch (_: Exception) {
                            }
                            serveOnce(onAsk)
                        }
                        // 这一轮到此为止；应答分支自己会重挂待命
                        return@Thread
                    }
                } catch (t: Throwable) {
                    FileLog.w(TAG, "待命出错：${t.message}")
                }
                if (!handed && serving) {
                    try {
                        Thread.sleep(100)
                    } catch (_: InterruptedException) {
                    }
                    serveOnce(onAsk)
                }
            }, "as-consent-serve").apply { isDaemon = true; start() }
        }, { why ->
            FileLog.w(TAG, "授权待命起不来：$why")
            serving = false
        })
    }

    // ------------------------------------------------------------ 发起方

    /**
     * 先问再连：[onDone] 收到 ACCEPTED 才允许去开通道。
     *
     * 扫描到的每台都试着问一次，超时就换下一台——同一间屋子里可能有好几台装了这个
     * App 的设备，只有认得出 `peerId` 的那台会应答。
     *
     * [onPeerIp]：对端点头之后顺带把它自己报的热点地址读回来。平板接进手机热点之后
     * 拿不到默认路由（热点没有外网，Android 只留一条 10.x 的直连路由），`NetRoute`
     * 的网关/ DHCP 兜底在这种网络上会返回空，链路就只能一直去连 settings.host 里那个
     * 早就作废的地址（实测连着 192.168.3.1 重试 8 次、永远 ENETUNREACH）。BLE 上这个
     * 20 字节的 IP 是唯一不依赖"这张网能不能上网"的地址来源。
     */
    fun request(
        peerId: String,
        onPeerIp: (String) -> Unit = {},
        onDone: (Outcome) -> Unit,
    ) {
        if (requesting) {
            val age = SystemClock.elapsedRealtime() - requestSince
            if (age < REQUEST_STALE_MS) {
                // 上一次还在跑：告诉用户"正在问"，别让人以为点了没反应
                FileLog.i(TAG, "已在请求中（${age}ms），本次点击忽略")
                done(onDone, Outcome.TIMEOUT)
                return
            }
            FileLog.w(TAG, "上一次请求卡了 ${age}ms，视为失联，重新发起")
        }
        requesting = true
        requestSince = SystemClock.elapsedRealtime()
        lastAcceptedIp = ""
        lastApSsid = ""
        lastApPass = ""
        Thread({
            try {
                val d = store.devices().firstOrNull { it.peerId == peerId }
                if (d == null) {
                    FileLog.w(TAG, "本地没有 $peerId 的配对记录")
                    done(onDone, Outcome.NO_PEER)
                    return@Thread
                }
                // 3 秒足够把"就在旁边的对端"扫出来：BLE 低延迟模式下广播间隔 100ms 级，
                // 对端在广播时第 1 秒就能进列表。原来固定 5 秒，纯等的那 2 秒就是白等。
                // 但只扫一轮太脆：对端广播被系统压制、或刚好在重启广播的那几百毫秒里，
                // 一次 0 台就判失败，用户体感就是"配对说不定哪次不成"。所以空手再补一扫。
                var peers = scanBlocking(3000)
                if (peers.isEmpty()) {
                    FileLog.w(TAG, "第一轮扫到 0 台，补扫一轮")
                    peers = scanBlocking(3000)
                }
                FileLog.i(TAG, "建连请求：扫到 ${peers.size} 台，逐个问")
                if (peers.isEmpty()) {
                    FileLog.w(TAG, "没扫到任何装了本 App 的设备")
                    done(onDone, Outcome.NO_PEER)
                    return@Thread
                }
                for (p in peers.sortedByDescending { it.rssi }) {
                    val r = tryOne(p.device, d)
                    FileLog.i(TAG, "问 ${p.name}@${p.device.address} → $r")
                    if (r == Outcome.ACCEPTED) {
                        // 优先用 ACCEPT 包里带过来的地址；万一对端热点起得慢没带上，
                        // 再退回读一次身份特征（这条路在对方忙起热点时容易超时，只作兜底）。
                        var ip = lastAcceptedIp
                        if (ip.isBlank()) {
                            FileLog.w(TAG, "ACCEPT 没带地址，退回读特征")
                            ip = resolveIp(p.device)
                        }
                        if (ip.isNotBlank()) {
                            FileLog.i(TAG, "对端报的热点地址：$ip")
                            main.post { onPeerIp(ip) }
                        } else {
                            FileLog.w(TAG, "对端没报热点地址，交给网关兜底")
                        }
                        // 热点名/口令一并交给上层：平板要拿它一次连对热点
                        if (lastApSsid.isNotBlank()) {
                            val s = lastApSsid
                            val pw = lastApPass
                            main.post { onPeerAp?.invoke(s, pw, ip) }
                        }
                        done(onDone, r)
                        return@Thread
                    }
                    if (r == Outcome.REJECTED || r == Outcome.STALE_KEY) {
                        done(onDone, r)
                        return@Thread
                    }
                }
                FileLog.w(TAG, "全部设备都没应答，判超时")
                done(onDone, Outcome.TIMEOUT)
            } catch (t: Throwable) {
                FileLog.w(TAG, "请求出错：${t.message}")
                done(onDone, Outcome.TIMEOUT)
            } finally {
                requesting = false
                requestSince = 0L
            }
        }, "as-consent-requester").apply { isDaemon = true; start() }
    }

    /**
     * 通知对端「我要断开，请把热点关掉」。
     *
     * 平板没有关手机热点的能力，只能请；手机收到 BYE 就 stop-softap。
     * 整个动作放后台、且**不等回执**：断开这件事本地立刻就做了，蓝牙只用来让
     * 对面比“空闲 120 秒自动回收”早一点关热点。发不出去也不影响本地断开
     * （蓝牙关着、对端 App 不在首页待命时都可能发不到）。
     */
    fun tellPeerStop(onDone: (Boolean) -> Unit = {}) {
        Thread({
            var ok = false
            try {
                var peers = scanBlocking(3000)
                if (peers.isEmpty()) peers = scanBlocking(3000)
                FileLog.i(TAG, "断开通知：扫到 ${peers.size} 台")
                for (p in peers.sortedByDescending { it.rssi }.take(3)) {
                    val latch = CountDownLatch(1)
                    var wrote = false
                    ble.openClientChannel(p.device, { link ->
                        Thread({
                            try {
                                link.write(PairWire.encode(ConsentWire.PKT_BYE, ByteArray(0)))
                                wrote = true
                                FileLog.i(TAG, "已发 BYE（请关热点）→ ${p.name}@${p.device.address}")
                                // 与 ACCEPT 同理：写完要留一点落地时间，立刻断会把包丢在半路。
                                Thread.sleep(300)
                            } catch (_: Exception) {
                            } finally {
                                try {
                                    link.close()
                                } catch (_: Exception) {
                                }
                                latch.countDown()
                            }
                        }, "as-consent-bye").apply { isDaemon = true; start() }
                    }, { why ->
                        FileLog.w(TAG, "断开通知连不上 ${p.device.address}：$why")
                        latch.countDown()
                    })
                    latch.await(5, TimeUnit.SECONDS)
                    if (wrote) {
                        ok = true
                        break
                    }
                }
                if (!ok) FileLog.w(TAG, "BYE 没发出去，对端只能靠空闲回收关热点")
            } catch (t: Throwable) {
                FileLog.w(TAG, "断开通知出错：${t.message}")
            }
            val r = ok
            main.post { onDone(r) }
        }, "as-consent-bye-req").apply { isDaemon = true; start() }
    }

    /**
     * 等本机软 AP 的地址就位（点完同意之后热点才开始起）。
     *
     * 只认点分十进制：热点没起来时 [AppState.apIp] 是空串，"?" 这种占位也不能回给对端。
     */
    private fun awaitApIp(maxMs: Long): String {
        val end = SystemClock.elapsedRealtime() + maxMs
        while (true) {
            val ip = com.androidshare.share.AppState.apIp
            if (ip.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) return ip
            if (SystemClock.elapsedRealtime() >= end) return ""
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                return ""
            }
        }
    }

    private fun done(onDone: (Outcome) -> Unit, o: Outcome) {
        main.post { onDone(o) }
    }

    /**
     * 读对端自报的 Wi-Fi 地址；读不到就返回空串，绝不抛。
     *
     * 要重试：对端点头之后才去开热点，热点拿到 IPv4 还需要几秒，第一次读到的
     * 往往是空。这里给 4 轮、每轮 6 秒，覆盖"热点从 0 起到就绪"的实测耗时。
     */
    private fun resolveIp(device: BluetoothDevice): String {
        repeat(2) { round ->
            val latch = CountDownLatch(1)
            var ip = ""
            try {
                ble.resolve(device, { ident ->
                    ip = ident.ip.trim()
                    latch.countDown()
                }, { why ->
                    FileLog.w(TAG, "读对端地址失败（第 ${round + 1} 轮）：$why")
                    latch.countDown()
                })
            } catch (_: Exception) {
            }
            latch.await(6, TimeUnit.SECONDS)
            // 只认点分十进制：对端热点还没起时它报空串
            if (ip.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) return ip
            if (round < 3) {
                FileLog.i(TAG, "对端还没报出热点地址（第 ${round + 1} 轮），2 秒后再读")
                try {
                    Thread.sleep(2000)
                } catch (_: InterruptedException) {
                }
            }
        }
        return ""
    }

    private fun scanBlocking(ms: Long): List<BlePeer> {
        val latch = CountDownLatch(1)
        var out: List<BlePeer> = emptyList()
        ble.scan(ms, {}, { list ->
            out = list
            latch.countDown()
        })
        latch.await(ms + 6000, TimeUnit.MILLISECONDS)
        return out
    }

    private fun tryOne(device: BluetoothDevice, d: PairStore.Device): Outcome {
        val nonce = ConsentCrypto.nonce()
        val me = store.deviceId
        val who = myName()
        val body = ConsentWire.req(
            nonce,
            ConsentCrypto.proof(d.pairKey, nonce, me, who),
            me,
            who,
        )
        val latch = CountDownLatch(1)
        var outcome = Outcome.TIMEOUT
        ble.openClientChannel(device, { link ->
            // readPacket 是阻塞的，必须在自己的线程里等：BLE 回调线程一旦堵住，
            // onCharacteristicChanged 就进不来，应答永远收不到。
            Thread({
                try {
                    link.write(PairWire.encode(ConsentWire.PKT_REQ, body))
                    FileLog.i(TAG, "已发 REQ ${body.size}B，等对端点头")
                    // 20 秒是给人留的：对端要看验证码、要核对、还要决定，但这个窗口
                    // 不能无限长——过期就终止，重来一次比"界面挂了半小时"清楚得多。
                    // 两段等待：
                    //  1) 先给 20 秒，等的是"请求到没到 + 对端有没有弹框"。对端一收到就先回 RCV，
                    //     这一步在 BLE 上一两秒就完成；
                    //  2) 拿到 RCV 说明人在看了，把窗口放长到给人确认的长度。
                    // 只有 RCV 会延长窗口；一直收不到就是真失联，20 秒照旧终止。
                    var deadline = android.os.SystemClock.elapsedRealtime() + 20_000
                    var p: Pair<Int, ByteArray>? = null
                    while (true) {
                        val left = deadline - android.os.SystemClock.elapsedRealtime()
                        if (left <= 0) break
                        val q = link.readPacket(left) ?: break
                        if (q.first == ConsentWire.PKT_RCV) {
                            FileLog.i(TAG, "对端已收到请求（等人确认中），窗口延长到 ${CONFIRM_WAIT_MS / 1000}s")
                            deadline = android.os.SystemClock.elapsedRealtime() + CONFIRM_WAIT_MS
                            continue
                        }
                        p = q
                        break
                    }
                    if (p != null) {
                        val echo = ConsentWire.parseEcho(p.second)
                        if (echo != null && echo.contentEquals(nonce)) {
                            outcome = when (p.first) {
                                ConsentWire.PKT_ACCEPT -> {
                                    // 应答里带了对方热点的 (名字, 口令, 地址)
                                    val ap = ConsentWire.apOf(p.second)
                                    if (ap != null) {
                                        if (ap.third.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) {
                                            lastAcceptedIp = ap.third
                                        }
                                        if (ap.first.isNotBlank()) lastApSsid = ap.first
                                        if (ap.second.isNotBlank()) lastApPass = ap.second
                                        FileLog.i(
                                            TAG,
                                            "ACCEPT：热点=${ap.first.ifBlank { "(空)" }} 地址=${ap.third.ifBlank { "(空)" }}",
                                        )
                                    }
                                    // A=平板（本机发起、对端是手机）时凭据已经在包里；反过来
                                    // 本机是手机、对端是平板时，热点得由本机开起来再推给它。
                                    if (com.androidshare.home.Role.isPhone(ctx)) {
                                        val mine = com.androidshare.home.net.SoftApHostService
                                            .startAndWait(ctx, 8_000)
                                        if (mine != null) {
                                            lastApSsid = mine.first
                                            lastApPass = mine.second
                                            lastAcceptedIp = mine.third
                                            runCatching {
                                                link.write(
                                                    PairWire.encode(
                                                        ConsentWire.PKT_PUSH,
                                                        ConsentWire.pushAp(mine.first, mine.second, mine.third),
                                                    ),
                                                )
                                                FileLog.i(TAG, "已把热点凭据推送给对端：${mine.first}")
                                            }
                                        } else {
                                            FileLog.w(TAG, "本机热点没起来，凭据推不出去")
                                        }
                                    }
                                    Outcome.ACCEPTED
                                }

                                ConsentWire.PKT_REJECT -> Outcome.REJECTED
                                ConsentWire.PKT_STALE -> Outcome.STALE_KEY
                                else -> Outcome.TIMEOUT
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try {
                        link.close()
                    } catch (_: Exception) {
                    }
                    latch.countDown()
                }
            }, "as-consent-wait").apply { isDaemon = true; start() }
        }, { why ->
            FileLog.w(TAG, "连不上 ${device.address}：$why")
            latch.countDown()
        })
        latch.await(70, TimeUnit.SECONDS)
        return outcome
    }

    companion object {
        private const val TAG = "AndroidShareConsent"

        /** 一次请求最长允许多久；超过就认为上一次已经失联，允许重新发起。 */
        private const val REQUEST_STALE_MS = 20_000L

        /**
         * 拿到对端回执之后，留给人确认的时间。
         *
         * 20 秒对"看验证码 + 核对 + 点一下"太紧：真机两次都是刚看到框就过期了，
         * 再点「同意」只写进一条已关闭的链路，界面上就是"点了没反应、卡住了"。
         * 90 秒够慢手慢脚点完，也不至于让人对着一个框干等太久。
         */
        private const val CONFIRM_WAIT_MS = 90_000L
    }
}
