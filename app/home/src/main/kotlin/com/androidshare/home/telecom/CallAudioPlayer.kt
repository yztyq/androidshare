package com.androidshare.home.telecom

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log

/**
 * 平板侧的通话音频播放。
 *
 * 手机把通话下行 PCM（16k / 单声道 / 16bit，20ms 一帧）推过来，这里原样灌进
 * AudioTrack。使用 USAGE_VOICE_COMMUNICATION，跟着 self-managed 通话的
 * MODE_IN_COMMUNICATION 一起路由；打开免提就从小喇叭出到扬声器。
 */
object CallAudioPlayer {
    private const val TAG = "AndroidShareAudio"

    @Volatile private var track: AudioTrack? = null
    private var appCtx: Context? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    @Synchronized
    fun start() {
        if (track != null) return
        val min = AudioTrack.getMinBufferSize(
            CallAudioTap.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val t = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(CallAudioTap.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(min, CallAudioTap.BYTES_PER_FRAME * 8))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()
        if (t == null) {
            Log.w(TAG, "AudioTrack 建不出来")
            return
        }
        runCatching { t.play() }
        track = t
        // 只设免提不够：mode 还在 NORMAL 时，USAGE_VOICE_COMMUNICATION 会被路由到听筒，
        // 平板（OPPO Pad 6）没有听筒，等于静音输出 —— 2026-12-30 现场就是"两端都像没声"。
        // 先切进通话模式再开免提，声音才会落到扬声器上。
        val am = runCatching { appCtx?.getSystemService(AudioManager::class.java) }.getOrNull()
        if (am != null) {
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            runCatching { am.isSpeakerphoneOn = true }
            runCatching { am.isMicrophoneMute = false }
            // STREAM_VOICE_CALL 被压到 0 时扬声器照样没声，拉回一半再播
            runCatching {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                if (am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) <= 0) {
                    am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, maxOf(1, max / 2), 0)
                }
            }
            Log.i(TAG, "已切通话模式并开免提：mode=${am.mode} spk=${am.isSpeakerphoneOn}")
        }
        Log.i(TAG, "通话音频播放已启动")
    }

    fun write(pcm: ByteArray) {
        val t = track ?: return
        runCatching { t.write(pcm, 0, pcm.size) }
            .onFailure { Log.w(TAG, "写入 AudioTrack 失败", it) }
    }

    @Synchronized
    fun stop() {
        val t = track ?: return
        track = null
        runCatching { t.pause() }
        runCatching { t.flush() }
        runCatching { t.release() }
        // 退出通话模式，否则平板上所有媒体声音都会被按通话音量/扬声器路由处理
        val am = runCatching { appCtx?.getSystemService(AudioManager::class.java) }.getOrNull()
        if (am != null) {
            runCatching { am.isSpeakerphoneOn = false }
            runCatching { am.mode = AudioManager.MODE_NORMAL }
        }
        Log.i(TAG, "通话音频播放已停止")
    }
}
