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
    private val ble: BlePair,
    private val store: PairStore,
) {

    enum class Outcome { ACCEPTED, REJECTED, STALE_KEY, NO_PEER, TIMEOUT }

    data class Ask(
        val peerId: String,
        val peerName: String,
        val code: String,
        val respond: (Boolean) -> Unit,
    )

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

    /** 最近一次 ACCEPT 包里带过来的对端热点地址（见 [ConsentWire.accept]）。 */
    @Volatile private var lastAcceptedIp = ""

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
                        FileLog.i(TAG, "收到「${d.peerName}」的建连请求，验证码 $code，等用户点头")
                        handed = true
                        val answered = CountDownLatch(1)
                        main.post {
                            onAsk(
                                Ask(d.peerId, shown, code) { allow ->
                                    Thread({
                                        try {
                                            val payload = if (allow) {
                                                // 热点是点了同意之后才开始起的，此刻地址多半还没
                                                // 就位。这里只等 1.5 秒：等不到就先回 ACCEPT（不带地址），
                                                // 让对端立刻拿到"同意"这个结论去接热点，地址由它自己
                                                // 用 GATT 读特征兜底（resolveIp，最长 12s 轮询）。
                                                //
                                                // 原来是死等 12 秒——对一个已经点了"同意"的用户来说，
                                                // 这 12 秒就是"点了没反应"，是最伤体感的一段。
                                                val ip = awaitApIp(1_500)
                                                FileLog.i(TAG, "回 ACCEPT，附热点地址=${ip.ifBlank { "(空)" }}")
                                                ConsentWire.accept(req.nonce, ip)
                                            } else {
                                                ConsentWire.echo(req.nonce)
                                            }
                                            link.write(
                                                PairWire.encode(
                                                    if (allow) ConsentWire.PKT_ACCEPT else ConsentWire.PKT_REJECT,
                                                    payload,
                                                ),
                                            )
                                        } catch (_: Exception) {
                                        }
                                        // 这条通道一问一答就用完了：收掉再开一条继续待命，
                                        // 不然下一次请求会写到已经断掉的链路上。400ms 的等
                                        // 已经没必要——对端收到应答后自己会断开，重挂是幂等的。
                                        try {
                                            link.close()
                                        } catch (_: Exception) {
                                        }
                                        serveOnce(onAsk)
                                    }, "as-consent-reply").apply { isDaemon = true; start() }
                                    answered.countDown()
                                },
                            )
                        }
                        // 等用户点头，但必须设上限。原来这里直接 return@Thread（读线程退出、
                        // 不重挂待命）：只要弹框没人点（界在后台、用户没看见、被别的框盖住），
                        // 这条待命就永久停摆——之后对端再发 REQ 会写到这条死链路上，
                        // 手机日志只剩「路由 type=33 → 授权通道」，再没有「应答通道收到包」，
                        // 对端永远等不到应答（实测就是这样卡住的）。
                        if (!answered.await(120, TimeUnit.SECONDS)) {
                            FileLog.w(TAG, "等用户点头超时（120s），收掉通道重新挂起")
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
                val peers = scanBlocking(3000)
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
                    // 60 秒是给人留的：对端要看验证码、要核对、还要决定。14 秒那种
                    // 只够机器握手，用户刚读完码链路就已经断了，点同意也发不回来。
                    val p = link.readPacket(60_000)
                    if (p != null) {
                        val echo = ConsentWire.parseEcho(p.second)
                        if (echo != null && echo.contentEquals(nonce)) {
                            outcome = when (p.first) {
                                ConsentWire.PKT_ACCEPT -> {
                                    // 同意包里带了对方热点的地址（15 字节，见 ConsentWire.accept）
                                    val ip = ConsentWire.ipOf(p.second)
                                    if (ip.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) {
                                        lastAcceptedIp = ip
                                        FileLog.i(TAG, "ACCEPT 里带的地址：$ip")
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
        private const val REQUEST_STALE_MS = 120_000L
    }
}
