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
        // 不放免提的话 USAGE_VOICE_COMMUNICATION 默认走听筒，桌上根本听不清
        runCatching { appCtx?.getSystemService(AudioManager::class.java)?.isSpeakerphoneOn = true }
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
        Log.i(TAG, "通话音频播放已停止")
    }
}
