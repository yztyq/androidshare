package com.androidshare.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通信共享载荷的编解码自测。这层是平板和手机之间唯一的协议面，
 * 一旦字段错位，表现是「平板上显示的号码少一位」这类很难当场看穿的问题，
 * 所以每个 op 都做一次往返，另外把边界（超长串、截断载荷、负 dBm、高位短信 id）测住。
 */
class ShareMsgTest {

    @Test
    fun simRoundTrips() {
        val v = ShareMsg.SimState(slot = 1, simState = 5, signalLevel = 3,
            carrier = "中国移动", number = "+8613800138000")
        val back = ShareMsg.decodeSim(ShareMsg.encodeSim(v))
        assertEquals(v, back)
    }

    @Test
    fun simEncodedLengthIsExact() {
        val v = ShareMsg.SimState(0, 5, 4, "CMCC", "13800138000")
        // 1 op + 3 标量 + (2+4) + (2+11) + 卡身份四项各 2 字节空串长度前缀
        assertEquals(1 + 3 + 6 + 13 + 8, ShareMsg.encodeSim(v).size)
    }

    @Test
    fun simCarriesCardIdentity() {
        val v = ShareMsg.SimState(
            slot = 0, simState = 5, signalLevel = 3, carrier = "中国移动", number = "+8613800138000",
            iccid = "898602A1248747245253", imsi = "460025137284525", mcc = "460", mnc = "02",
        )
        val back = ShareMsg.decodeSim(ShareMsg.encodeSim(v))
        assertEquals(v, back)
        assertEquals("898602A1248747245253", back.iccid)
        assertEquals("460", back.mcc)
        assertEquals("02", back.mnc)
    }

    @Test
    fun simDecodesLegacyFrameWithoutIdentity() {
        // 老版本帧到 number 就结束，新解码器必须补空串而不是抛异常
        val legacy = java.nio.ByteBuffer.allocate(1 + 3 + 2 + 4 + 2 + 11)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put(ShareMsg.OP_SIM.toByte())
            .put(0).put(5).put(4)
            .putShort(4).put("CMCC".toByteArray())
            .putShort(11).put("13800138000".toByteArray())
            .array()
        val back = ShareMsg.decodeSim(legacy)
        assertEquals("CMCC", back.carrier)
        assertEquals("13800138000", back.number)
        assertEquals("", back.iccid)
        assertEquals("", back.imsi)
    }

    @Test
    fun callRoundTrips() {
        val v = ShareMsg.CallState(state = ShareMsg.CALL_RINGING, slot = 0,
            durationMs = 65_000, number = "13800138000", displayName = "张三")
        val back = ShareMsg.decodeCall(ShareMsg.encodeCall(v))
        assertEquals(v, back)
    }

    @Test
    fun callDurationIsCarriedInSeconds() {
        // 载荷只存秒，毫秒部分必然丢掉；这里把预期写死，免得以后有人以为能精确到毫秒
        val v = ShareMsg.CallState(ShareMsg.CALL_OFFHOOK, 0, 1_500, "", "")
        assertEquals(1_000L, ShareMsg.decodeCall(ShareMsg.encodeCall(v)).durationMs)
    }

    @Test
    fun smsRoundTripsWithChinese() {
        val v = ShareMsg.SmsItem(id = 42, tsMillis = 1_766_000_000_000, slot = 0,
            address = "10690001", body = "【验证码】您的验证码是 1234，5 分钟内有效。")
        val back = ShareMsg.decodeSms(ShareMsg.encodeSms(v))
        assertEquals(v, back)
    }

    @Test
    fun smsIdHighBitDoesNotBecomeNegative() {
        // 短信 id 是 int64 的 rowid，但载荷按 32 位传；高位一旦被当有符号读，UI 上会显示负数
        val v = ShareMsg.SmsItem(id = 0xFFFFFFFFL, tsMillis = 0, slot = 0, address = "a", body = "b")
        assertEquals(0xFFFFFFFFL, ShareMsg.decodeSms(ShareMsg.encodeSms(v)).id)
    }

    @Test
    fun signalRoundTripsNegativeDbm() {
        val v = ShareMsg.Signal(slot = 1, level = 2, dBm = -97)
        assertEquals(v, ShareMsg.decodeSignal(ShareMsg.encodeSignal(v)))
    }

    @Test
    fun dialRoundTrips() {
        val v = ShareMsg.Dial(reqId = 7, slot = 1, number = "10086")
        assertEquals(v, ShareMsg.decodeDial(ShareMsg.encodeDial(v)))
    }

    @Test
    fun hangupAndAnswerCarryReqId() {
        assertEquals(513, ShareMsg.decodeHangup(ShareMsg.encodeHangup(ShareMsg.Hangup(513))).reqId)
        assertEquals(2, ShareMsg.decodeAnswer(ShareMsg.encodeAnswer(ShareMsg.Answer(2))).reqId)
        assertEquals(9, ShareMsg.decodeSync(ShareMsg.encodeSync(ShareMsg.Sync(9))).reqId)
    }

    @Test
    fun smsSendRoundTrips() {
        val v = ShareMsg.SmsSend(reqId = 11, slot = 0, number = "13800138000", body = "在开会，稍后回")
        assertEquals(v, ShareMsg.decodeSmsSend(ShareMsg.encodeSmsSend(v)))
    }

    @Test
    fun resultRoundTrips() {
        val ok = ShareMsg.Result(3, ShareMsg.OP_DIAL, true, "")
        assertEquals(ok, ShareMsg.decodeResult(ShareMsg.encodeResult(ok)))

        val bad = ShareMsg.Result(4, ShareMsg.OP_SMS_SEND, false, "没有 SEND_SMS 权限")
        assertEquals(bad, ShareMsg.decodeResult(ShareMsg.encodeResult(bad)))
    }

    @Test
    fun opOfReadsFirstByte() {
        assertEquals(ShareMsg.OP_SIM, ShareMsg.opOf(ShareMsg.encodeSim(ShareMsg.SimState(0, 5, 0, "", ""))))
        assertEquals(ShareMsg.OP_DIAL, ShareMsg.opOf(ShareMsg.encodeDial(ShareMsg.Dial(1, 0, "1"))))
        assertEquals(-1, ShareMsg.opOf(ByteArray(0)))
    }

    @Test
    fun oversizedStringIsRejected() {
        val huge = "啊".repeat(30_000)          // UTF-8 下 3 字节/字 = 90000 字节，超 65535
        var thrown = false
        try {
            ShareMsg.encodeSms(ShareMsg.SmsItem(1, 0, 0, "x", huge))
        } catch (e: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("超长正文应在编码侧就被拦下", thrown)
    }

    @Test
    fun truncatedPayloadThrows() {
        val full = ShareMsg.encodeSmsSend(ShareMsg.SmsSend(1, 0, "13800138000", "hello world"))
        var thrown = false
        try {
            ShareMsg.decodeSmsSend(full.copyOf(full.size - 4))   // 砍掉正文尾部
        } catch (e: Exception) {
            thrown = true
        }
        assertTrue("截断载荷不能静默返回半条数据", thrown)
    }

    @Test
    fun emptyCarrierAndNumberAreLegal() {
        // 双卡机上空槽位读不到运营商和号码，空串是正常值而不是错误
        val v = ShareMsg.SimState(slot = 1, simState = 1, signalLevel = 0, carrier = "", number = "")
        val back = ShareMsg.decodeSim(ShareMsg.encodeSim(v))
        assertEquals("", back.carrier)
        assertEquals("", back.number)
        assertFalse(back.simState == 5)
    }
}
