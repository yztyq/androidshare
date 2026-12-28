package com.androidshare.home

import android.bluetooth.BluetoothDevice
import android.os.Build
import android.os.Handler
import android.os.Looper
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

    enum class Outcome { ACCEPTED, REJECTED, NO_PEER, TIMEOUT }

    data class Ask(
        val peerId: String,
        val peerName: String,
        val code: String,
        val respond: (Boolean) -> Unit,
    )

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var serving = false
    @Volatile private var requesting = false

    val isServing: Boolean get() = serving
    val isRequesting: Boolean get() = requesting

    private fun myName(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}".replaceFirstChar { it.uppercase() }

    // ------------------------------------------------------------ 应答方

    /** 开始待命。重复调用安全。 */
    fun startServing(onAsk: (Ask) -> Unit) {
        if (serving) return
        serving = true
        serveOnce(onAsk)
    }

    fun stopServing() {
        serving = false
        try {
            ble.stopConsentHost()
        } catch (_: Exception) {
        }
    }

    private fun serveOnce(onAsk: (Ask) -> Unit) {
        if (!serving) return
        ble.openConsentHost({ link ->
            Thread({
                var handed = false
                try {
                    while (serving) {
                        val p = link.readPacket(180_000) ?: continue
                        if (p.first != ConsentWire.PKT_REQ) continue
                        val req = ConsentWire.parseReq(p.second) ?: continue
                        val d = store.devices().firstOrNull { it.peerId == req.peerId }
                        if (d == null) {
                            Log.w(TAG, "不认识的 ${req.peerId} 来请求，不回应")
                            continue
                        }
                        val expect = ConsentCrypto.proof(d.pairKey, req.nonce, req.peerId, req.peerName)
                        if (!ConsentCrypto.verify(expect, req.proof)) {
                            Log.w(TAG, "请求签名对不上，不回应")
                            continue
                        }
                        val code = ConsentCrypto.code(d.pairKey, req.nonce)
                        val shown = req.peerName.ifBlank { d.peerName }
                        Log.i(TAG, "收到 ${d.peerName} 的建连请求，验证码 $code")
                        handed = true
                        main.post {
                            onAsk(
                                Ask(d.peerId, shown, code) { allow ->
                                    Thread({
                                        try {
                                            link.write(
                                                PairWire.encode(
                                                    if (allow) ConsentWire.PKT_ACCEPT else ConsentWire.PKT_REJECT,
                                                    ConsentWire.echo(req.nonce),
                                                ),
                                            )
                                        } catch (_: Exception) {
                                        }
                                        // 这条通道一问一答就用完了：收掉再开一条继续待命，
                                        // 不然下一次请求会写到已经断掉的链路上。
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
                                },
                            )
                        }
                        // 这一轮到此为止，等 UI 点头后由 respond 重新挂起待命
                        return@Thread
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "待命出错：${t.message}")
                }
                if (!handed && serving) {
                    try {
                        Thread.sleep(500)
                    } catch (_: InterruptedException) {
                    }
                    serveOnce(onAsk)
                }
            }, "as-consent-serve").apply { isDaemon = true; start() }
        }, { why ->
            Log.w(TAG, "授权待命起不来：$why")
            serving = false
        })
    }

    // ------------------------------------------------------------ 发起方

    /**
     * 先问再连：[onDone] 收到 ACCEPTED 才允许去开通道。
     *
     * 扫描到的每台都试着问一次，超时就换下一台——同一间屋子里可能有好几台装了这个
     * App 的设备，只有认得出 `peerId` 的那台会应答。
     */
    fun request(peerId: String, onDone: (Outcome) -> Unit) {
        if (requesting) return
        requesting = true
        Thread({
            try {
                val d = store.devices().firstOrNull { it.peerId == peerId }
                if (d == null) {
                    done(onDone, Outcome.NO_PEER)
                    return@Thread
                }
                val peers = scanBlocking(5000)
                if (peers.isEmpty()) {
                    Log.w(TAG, "没扫到任何装了本 App 的设备")
                    done(onDone, Outcome.NO_PEER)
                    return@Thread
                }
                for (p in peers.sortedByDescending { it.rssi }) {
                    val r = tryOne(p.device, d)
                    if (r == Outcome.ACCEPTED || r == Outcome.REJECTED) {
                        done(onDone, r)
                        return@Thread
                    }
                }
                done(onDone, Outcome.TIMEOUT)
            } catch (t: Throwable) {
                Log.w(TAG, "请求出错：${t.message}")
                done(onDone, Outcome.TIMEOUT)
            } finally {
                requesting = false
            }
        }, "as-consent-requester").apply { isDaemon = true; start() }
    }

    private fun done(onDone: (Outcome) -> Unit, o: Outcome) {
        main.post { onDone(o) }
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
                    // 60 秒是给人留的：对端要看验证码、要核对、还要决定。14 秒那种
                    // 只够机器握手，用户刚读完码链路就已经断了，点同意也发不回来。
                    val p = link.readPacket(60_000)
                    if (p != null) {
                        val echo = ConsentWire.parseEcho(p.second)
                        if (echo != null && echo.contentEquals(nonce)) {
                            outcome = if (p.first == ConsentWire.PKT_ACCEPT) Outcome.ACCEPTED
                            else Outcome.REJECTED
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
            Log.w(TAG, "连不上 ${device.address}：$why")
            latch.countDown()
        })
        latch.await(70, TimeUnit.SECONDS)
        return outcome
    }

    companion object {
        private const val TAG = "AndroidShareConsent"
    }
}
