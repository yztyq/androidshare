package com.androidshare.pair

import java.security.KeyPair
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配对密码学。
 *
 * 重点不是"ECDH 能用"，而是**两端的派生顺序必须一致**：
 * 上一轮会话认证就栽在 proof 里 local/peer 命名写反——两端各自算得通、就是互验不过。
 * 所以这里把 PairAgent 里"发起方在前"的组装规则原样复刻成函数，
 * 分别以发起方视角和接受方视角各算一次，必须得到同一个码、同一个密钥。
 */
class PairCryptoTest {

    private class Side(val id: String, val kp: KeyPair, val nonce: ByteArray)

    private fun side(id: String): Side = Side(
        id = id,
        kp = PairCrypto.newKeyPair(),
        nonce = ByteArray(16) { (it * 31 + id.length).toByte() },
    )

    /** 与 PairAgent.runHandshake 里的组装规则一致：发起方的 id/nonce 在前。 */
    private fun derive(me: Side, peer: Side, asInitiator: Boolean): Pair<Int, ByteArray> {
        val shared = PairCrypto.sharedSecret(me.kp.private, peer.kp.public)
        val idInit = if (asInitiator) me.id else peer.id
        val idJoin = if (asInitiator) peer.id else me.id
        val nonceInit = if (asInitiator) me.nonce else peer.nonce
        val nonceJoin = if (asInitiator) peer.nonce else me.nonce
        val code = PairCrypto.sasCode(shared, idInit, idJoin, nonceInit, nonceJoin)
        return code to PairCrypto.pairKey(shared, code, idInit, idJoin)
    }

    @Test
    fun ecdh_bothSidesAgree() {
        val a = PairCrypto.newKeyPair()
        val b = PairCrypto.newKeyPair()
        val ab = PairCrypto.sharedSecret(a.private, b.public)
        val ba = PairCrypto.sharedSecret(b.private, a.public)
        assertArrayEquals(ab, ba)
        assertEquals(32, ab.size)
    }

    @Test
    fun publicKeyRoundTrips() {
        val kp = PairCrypto.newKeyPair()
        val encoded = PairCrypto.encodePublic(kp.public)
        val back = PairCrypto.decodePublic(encoded)
        assertArrayEquals(encoded, PairCrypto.encodePublic(back))
    }

    @Test
    fun sasAndKey_matchFromBothSides() {
        val a = side("id-aaaa")
        val b = side("id-bbbb")
        val (codeA, keyA) = derive(a, b, asInitiator = true)   // a 发起
        val (codeB, keyB) = derive(b, a, asInitiator = false)  // b 接受
        assertEquals("两端配对码必须一致，否则用户看到两个数字", codeA, codeB)
        assertArrayEquals(keyA, keyB)
        assertEquals(32, keyA.size)
    }

    @Test
    fun sas_isSixDigits() {
        val a = side("x")
        val b = side("y")
        repeat(20) {
            val s = side("n$it")
            val (code, _) = derive(a, s, asInitiator = true)
            assertTrue("码必须在 0..999999：$code", code in 0..999_999)
        }
        // 未用到的 b 只是占位，避免编译器告警
        assertTrue(b.id.isNotEmpty())
    }

    @Test
    fun formatCode_padsAndSplits() {
        assertEquals("000 000", PairCrypto.formatCode(0))
        assertEquals("000 042", PairCrypto.formatCode(42))
        assertEquals("123 456", PairCrypto.formatCode(123456))
    }

    /** 中间人各与一端做一次 ECDH，两端派生的密钥不可能相同，proof 也互验不过。 */
    @Test
    fun mitm_endUpWithDifferentKeys() {
        val a = side("id-aaaa")
        val b = side("id-bbbb")
        val m1 = side("id-m1")   // 冒充 b 对 a
        val m2 = side("id-m2")   // 冒充 a 对 b

        val (codeA, keyA) = derive(a, m1, asInitiator = true)
        val (codeB, keyB) = derive(b, m2, asInitiator = false)

        assertNotEquals(
            "两端密钥不同，攻击者无法让两边都算成一样",
            keyA.toList(),
            keyB.toList(),
        )

        // 发起方验"接受方"的 proof：拿自己的 key 算，必然对不上
        val forged = PairCrypto.proof(keyB, codeB, PairCrypto.ROLE_JOINER)
        assertFalse(PairCrypto.verify(PairCrypto.proof(keyA, codeA, PairCrypto.ROLE_JOINER), forged))
    }

    @Test
    fun proof_directionalAndVerifiable() {
        val a = side("id-aaaa")
        val b = side("id-bbbb")
        val (codeA, keyA) = derive(a, b, asInitiator = true)
        val (_, keyB) = derive(b, a, asInitiator = false)

        // 接受方的证明，发起方能验
        assertTrue(
            PairCrypto.verify(
                PairCrypto.proof(keyA, codeA, PairCrypto.ROLE_JOINER),
                PairCrypto.proof(keyB, codeA, PairCrypto.ROLE_JOINER),
            )
        )
        // 发起方的证明，接受方能验
        assertTrue(
            PairCrypto.verify(
                PairCrypto.proof(keyB, codeA, PairCrypto.ROLE_INITIATOR),
                PairCrypto.proof(keyA, codeA, PairCrypto.ROLE_INITIATOR),
            )
        )
    }

    @Test
    fun proof_rejectsWrongRole() {
        val key = ByteArray(32) { it.toByte() }
        val asJoiner = PairCrypto.proof(key, 123456, PairCrypto.ROLE_JOINER)
        val asInitiator = PairCrypto.proof(key, 123456, PairCrypto.ROLE_INITIATOR)
        assertFalse("角色字节必须绑定进 proof，否则两端可互换身份", PairCrypto.verify(asJoiner, asInitiator))
    }

    @Test
    fun proof_rejectsWrongCode() {
        val key = ByteArray(32) { it.toByte() }
        assertFalse(
            PairCrypto.verify(
                PairCrypto.proof(key, 123456, PairCrypto.ROLE_JOINER),
                PairCrypto.proof(key, 123457, PairCrypto.ROLE_JOINER),
            )
        )
    }

    /** 配对码变了，密钥必须跟着变（HKDF 的 salt 取自 code）。 */
    @Test
    fun pairKey_dependsOnCode() {
        val shared = ByteArray(32) { (it * 3).toByte() }
        val k1 = PairCrypto.pairKey(shared, 111111, "a", "b")
        val k2 = PairCrypto.pairKey(shared, 222222, "a", "b")
        assertNotEquals(k1.toList(), k2.toList())
    }

    /** 角色互换（谁发起）会改变顺序，密钥应不同——同一对设备换方向配对不该复用旧密钥。 */
    @Test
    fun pairKey_dependsOnOrder() {
        val shared = ByteArray(32) { (it * 5).toByte() }
        val forward = PairCrypto.pairKey(shared, 654321, "a", "b")
        val backward = PairCrypto.pairKey(shared, 654321, "b", "a")
        assertNotEquals(forward.toList(), backward.toList())
    }
}
