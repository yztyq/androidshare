package com.androidshare.home.telecom

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 以 root 身份跑的通话下行采集器。
 *
 * 为什么单开一个进程：[MediaRecorder.AudioSource.VOICE_DOWNLINK] 压在
 * `CAPTURE_AUDIO_OUTPUT`（signature|privileged）之下，普通 App 即使
 * `install -g` 也授不了；要么把 APK 刷进 priv-app（要装 Magisk 模块 + 重启），
 * 要么换个 uid 为 0 的进程去开 —— audioserver 对 uid 0 直接放行，
 * 2026-12-30 在红魔 11 Pro+ 上实测：VOICE_DOWNLINK / VOICE_CALL / VOICE_COMMUNICATION
 * 四个源全部 `state=1` 可开、可读。后者不用改系统也不用重启，所以走这条。
 *
 * 由 [CallAudioTap] 用
 * `su -c "CLASSPATH=<apk> app_process /system/bin com.androidshare.home.telecom.RootTap <port>"`
 * 拉起，连回 App 在 127.0.0.1 上开的 ServerSocket，按 640 字节一帧（20ms @16k/16bit/单声道）
 * 原样写出去。App 那边写失败或主动关连接，这里就会抛异常退出，不留僵尸进程。
 *
 * 这里不能用任何依赖 Context 的东西：app_process 起的环境没有 Application。
 */
object RootTap {

    private const val LOG = "/data/local/tmp/as_tap.log"
    private const val TIMEOUT_MS = 5000

    private fun log(msg: String) {
        runCatching { File(LOG).appendText("${System.currentTimeMillis()} $msg\n") }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toIntOrNull() ?: 7399
        try {
            run(port)
        } catch (t: Throwable) {
            log("退出：$t")
        }
    }

    private fun run(port: Int) {
        // App 那边的 ServerSocket 可能还在 bind，给最多 5 秒
        var sock: Socket? = null
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            sock = runCatching {
                Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress("127.0.0.1", port), 400)
                }
            }.getOrNull()
            if (sock != null) break
            Thread.sleep(100)
        }
        if (sock == null) {
            log("连不上 127.0.0.1:$port，放弃")
            return
        }
        log("已连上 App：port=$port uid=${android.os.Process.myUid()}")

        val rec = open() ?: run {
            log("AudioRecord 打不开")
            runCatching { sock.close() }
            return
        }
        sock.soTimeout = 0
        val out: OutputStream = sock.getOutputStream()
        runCatching { rec.startRecording() }
        log("开始采集：source=${rec.audioSource} state=${rec.recordingState}")

        val frame = ByteArray(CallAudioTap.BYTES_PER_FRAME)
        val tmp = ByteArray(CallAudioTap.BYTES_PER_FRAME)
        var filled = 0
        var total = 0L
        try {
            while (true) {
                val n = rec.read(tmp, 0, tmp.size)
                if (n <= 0) {
                    log("read 返回 $n，停止")
                    break
                }
                var off = 0
                while (off < n) {
                    val take = minOf(n - off, frame.size - filled)
                    System.arraycopy(tmp, off, frame, filled, take)
                    filled += take
                    off += take
                    if (filled == frame.size) {
                        out.write(frame)
                        total += frame.size
                        filled = 0
                        if (total % (frame.size * 500) == 0L) log("已发 ${total / 1024} KB")
                    }
                }
            }
        } finally {
            runCatching { rec.stop() }
            runCatching { rec.release() }
            runCatching { out.flush() }
            runCatching { sock.close() }
            log("采集结束，共 ${total / 1024} KB")
        }
    }

    /**
     * 只取下行（对方的声音）。
     * 不用 VOICE_CALL 是因为它是上下行混音，会把本机麦克风收进来的环境声一起推给平板。
     */
    private fun open(): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(
            CallAudioTap.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val r = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_DOWNLINK,
                CallAudioTap.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, CallAudioTap.BYTES_PER_FRAME * 8),
            )
        }.getOrNull()
        if (r != null && r.state == AudioRecord.STATE_INITIALIZED) return r
        runCatching { r?.release() }
        log("VOICE_DOWNLINK 不可用，退回 VOICE_CALL")
        val r2 = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_CALL,
                CallAudioTap.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, CallAudioTap.BYTES_PER_FRAME * 8),
            )
        }.getOrNull()
        return if (r2 != null && r2.state == AudioRecord.STATE_INITIALIZED) r2 else null
    }
}
