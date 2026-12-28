package com.androidshare.pair

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 配对的密码学部分：ECDH 协商 + 短认证串（SAS）+ 配对密钥派生。
 *
 * ## 为什么配对码不是"发起方生成、发过去"
 *
 * 把码发过去，码就成了信道里的一个字段——能改双方报文的人可以给两边各发一个
 * 不同的码，用户看着"都是 6 位数字"根本没法分辨。真正的做法是让两端**各自算出**
 * 同一个码：码由 ECDH 共享秘密派生，攻击者没有私钥就参与不进这个值，改任何
 * 传输字段也只会让两端算出的码**不一致**，用户一比就发现。
 *
 * 所以这里的分工是：
 *   - ECDH 共享秘密 → 派生出 [pairKey]（长期用）和 6 位配对码（一次用，给人看）
 *   - 配对码只用于**人眼比对**，不进任何字段
 *   - [proof] 用 pairKey 签，用来证明"你这端算出的共享秘密和我一样"
 *
 * ## 为什么是 P-256 而不是 X25519
 *
 * XDH 要 API 30 起，minSdk 是 29。P-256 全版本可用，安全强度对这条链绰绰有余。
 */
object PairCrypto {

    private const val CURVE = "secp256r1"
    private const val SAS_LABEL = "AS-PAIR-SAS-v1"
    private const val KEY_LABEL = "AS-PAIR-KEY-v1"
    private const val PROOF_LABEL = "AS-PAIR-PROOF-v1"

    /** 发起方角色字节。与 [ROLE_JOINER] 一起绑定进 proof，防止两端互换身份。 */
    const val ROLE_INITIATOR: Byte = 0x49
    const val ROLE_JOINER: Byte = 0x4A

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec(CURVE))
        }.generateKeyPair()

    fun encodePublic(key: PublicKey): ByteArray = key.encoded

    fun decodePublic(bytes: ByteArray): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))

    fun sharedSecret(mine: PrivateKey, peer: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(mine)
        ka.doPhase(peer, true)
        return ka.generateSecret()
    }

    /**
     * 6 位配对码。绑定双方 nonce 与设备 id，顺序固定为"发起方在前"，
     * 两端各算一次必须相等——不等就说明中间有人在动报文。
     */
    fun sasCode(
        shared: ByteArray,
        idInitiator: String,
        idJoiner: String,
        nonceInitiator: ByteArray,
        nonceJoiner: ByteArray,
    ): Int {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(shared, "HmacSHA256"))
        mac.update(SAS_LABEL.toByteArray())
        mac.update(0)
        mac.update(idInitiator.toByteArray())
        mac.update(0)
        mac.update(idJoiner.toByteArray())
        mac.update(0)
        mac.update(nonceInitiator)
        mac.update(nonceJoiner)
        val h = mac.doFinal()
        val v = ((h[0].toInt() and 0xFF) shl 24) or
            ((h[1].toInt() and 0xFF) shl 16) or
            ((h[2].toInt() and 0xFF) shl 8) or
            (h[3].toInt() and 0xFF)
        return Math.floorMod(v, 1_000_000)
    }

    /** 配对码的显示形式：`123 456`。 */
    fun formatCode(code: Int): String {
        val s = code.toString().padStart(6, '0')
        return "${s.substring(0, 3)} ${s.substring(3)}"
    }

    /**
     * 配对密钥：HKDF-SHA256(shared, salt = code 的十进制, info = 双方 id)。
     *
     * 把 code 塞进 salt 是为了让"同一个 ECDH 秘密在不同配对码下得出不同密钥"，
     * 虽然 code 本来就是 shared 的函数，但这样写意图更清楚，也省得将来换
     * SAS 派生方式时忘了同步。
     */
    fun pairKey(
        shared: ByteArray,
        code: Int,
        idInitiator: String,
        idJoiner: String,
    ): ByteArray = hkdf(
        ikm = shared,
        salt = code.toString().toByteArray(),
        info = "$KEY_LABEL|$idInitiator|$idJoiner".toByteArray(),
        len = 32,
    )

    /** 配对完成证明：证明对端算出的 pairKey 与自己相同。 */
    fun proof(pairKey: ByteArray, code: Int, role: Byte): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairKey, "HmacSHA256"))
        mac.update(PROOF_LABEL.toByteArray())
        mac.update(role)
        mac.update(code.toString().toByteArray())
        return mac.doFinal()
    }

    fun verify(expected: ByteArray, actual: ByteArray): Boolean =
        MessageDigest.isEqual(expected, actual)

    // ------------------------------------------------------------ HKDF

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        val out = ByteArray(len)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < len) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, len - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }
}
