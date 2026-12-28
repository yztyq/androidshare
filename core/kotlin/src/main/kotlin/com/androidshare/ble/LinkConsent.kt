package com.androidshare.ble

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 二次连接的授权信令：**对方点头之后才建通道**。
 *
 * ## 为什么要多这一问一答
 *
 * 首次配对已经用 ECDH + 配对码把信任建立起来了，但"信任"和"此刻允许你连进来"
 * 是两件事。原来的「建立连接」是单方动作：本机一按就去开热点或连热点，对端只能
 * 被动接受——谁拿着配对记录都能随时把通道拉起来。改成先问一句、对方确认，才和
 * 用户对"互联"的直觉一致。
 *
 * ## 为什么走蓝牙而不是别的
 *
 * 问这一句的时候，热点还没起、Wi-Fi 同网段不存在、TCP 更没有，四个通道一个都还没
 * 通。唯一不依赖网络的链路就是 BLE，所以请求只能从这里出去。蓝牙在这里**只送
 * 几十字节的信令**，画面和共享数据仍旧全部走 Wi-Fi，不会拿 BLE 的几十 KB/s 去扛。
 *
 * ## 报文
 *
 * ```
 * REQ    = nonce(8) | HMAC(pairKey, "AS-CONSENT-v1|req"|nonce|peerId|name)(32) | len(id) id | len(name) name
 * ACCEPT = nonce(8)
 * REJECT = nonce(8)
 * ```
 *
 * - `nonce` 每次现生成：同一个 `pairKey` 下重放旧 REQ 也过不了"这次是不是新的"这一关，
 *   而且 4 位验证码由 `nonce` 派生，重放会让两端显示的码对不上。
 * - REQ 里带发起方的 `peerId`：应答方据此在自己的配对记录里取出对应的 `pairKey`
 *   来验 HMAC，不用靠"连上来的蓝牙地址"猜是谁（地址在双模设备上还可能是随机化的）。
 * - 验证码只给人看，不进任何字段——两端各自算，算出来不一样就说明中间有人在动报文。
 */
object ConsentWire {

    const val PKT_REQ = 0x21
    const val PKT_ACCEPT = 0x22
    const val PKT_REJECT = 0x23

    private const val NONCE_LEN = 8
    private const val PROOF_LEN = 32

    fun req(nonce: ByteArray, proof: ByteArray, peerId: String, name: String): ByteArray {
        val id = peerId.toByteArray(Charsets.UTF_8)
        val nm = name.toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream(NONCE_LEN + PROOF_LEN + 2 + id.size + nm.size)
        out.write(nonce)
        out.write(proof)
        out.write(id.size)
        out.write(id)
        out.write(nm.size)
        out.write(nm)
        return out.toByteArray()
    }

    fun parseReq(payload: ByteArray): ConsentReq? {
        if (payload.size < NONCE_LEN + PROOF_LEN + 2) return null
        var pos = 0
        val nonce = payload.copyOfRange(pos, pos + NONCE_LEN)
        pos += NONCE_LEN
        val proof = payload.copyOfRange(pos, pos + PROOF_LEN)
        pos += PROOF_LEN

        val idLen = payload[pos].toInt() and 0xFF
        pos++
        if (pos + idLen > payload.size) return null
        val id = String(payload, pos, idLen, Charsets.UTF_8)
        pos += idLen

        var name = ""
        if (pos < payload.size) {
            val nmLen = payload[pos].toInt() and 0xFF
            pos++
            if (pos + nmLen <= payload.size) name = String(payload, pos, nmLen, Charsets.UTF_8)
        }
        return ConsentReq(nonce, proof, id, name)
    }

    /** ACCEPT / REJECT 只回显 nonce，让发起方确认"这条应答是对着我这次请求的"。 */
    fun echo(nonce: ByteArray): ByteArray = nonce

    fun parseEcho(payload: ByteArray): ByteArray? =
        if (payload.size >= NONCE_LEN) payload.copyOfRange(0, NONCE_LEN) else null
}

data class ConsentReq(
    val nonce: ByteArray,
    val proof: ByteArray,
    val peerId: String,
    val peerName: String,
)

object ConsentCrypto {

    private const val LABEL = "AS-CONSENT-v1"
    private val rng = SecureRandom()

    fun nonce(): ByteArray = ByteArray(8).also { rng.nextBytes(it) }

    /**
     * 4 位验证码，两端各算一次必须相同。
     *
     * 只取 4 位是刻意的：它要在对话框里一眼比对完，太长用户就不看了；而它能防的
     * 只是"同网段有人冒充"，真正的完整性由 HMAC 和后续 CSHR 的 PSK 认证负责。
     */
    fun code(pairKey: ByteArray, nonce: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairKey, "HmacSHA256"))
        mac.update(LABEL.toByteArray())
        mac.update(2)
        mac.update(nonce)
        val h = mac.doFinal()
        val v = ((h[0].toInt() and 0xFF) shl 8) or (h[1].toInt() and 0xFF)
        return (v % 10000).toString().padStart(4, '0')
    }

    fun proof(pairKey: ByteArray, nonce: ByteArray, peerId: String, name: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairKey, "HmacSHA256"))
        mac.update(LABEL.toByteArray())
        mac.update(1)
        mac.update(nonce)
        mac.update(0)
        mac.update(peerId.toByteArray(Charsets.UTF_8))
        mac.update(0)
        mac.update(name.toByteArray(Charsets.UTF_8))
        return mac.doFinal()
    }

    fun verify(expected: ByteArray, actual: ByteArray): Boolean =
        MessageDigest.isEqual(expected, actual)
}
