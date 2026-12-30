package com.androidshare.capture

import com.androidshare.video.Cshr
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把平板回流的输入（CSHR INPUT 载荷）翻成 scrcpy 控制通道的触摸/按键报文。
 *
 * 平板侧发来的是归一化坐标（0..65535）；scrcpy 控制通道要的是**会话（视频）像素**：
 * 乘当前 scrcpy 会话宽高即可（平板窗口就是按会话宽高比缩的，归一化值直接落进去）。
 *
 * 同一个 [ScrcpyInput] 实例跨 scrcpy 重启复用，所以按下的 pointerId 记在这里；
 * 断链/停采/退回兜底注入时调 [reset]，别把旧指头当成还按着。
 */
class ScrcpyInput {

    /** pointerId → 最近一次坐标（打包成 x 高 32 位 | y 低 32 位）：CANCEL 时按着的手指都要补 UP。 */
    private val active = HashMap<Long, Long>()

    @Synchronized
    fun reset() = active.clear()

    /**
     * 处理一条 CSHR INPUT。
     * 返回 true 表示已由控制通道消化（调用方不要再走 InputInject 兜底）；
     * 返回 false 表示这条输入控制通道处理不了（未知动作），交给上层决定。
     */
    fun handle(cap: ScrcpyCapture, payload: ByteArray): Boolean {
        if (payload.size < Cshr.INPUT_SIZE) return false
        val sw = cap.sessionWidth
        val sh = cap.sessionHeight
        if (sw <= 0 || sh <= 0) return false

        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val action = b.get().toInt() and 0xFF
        val pid = (b.get().toInt() and 0xFF).toLong()
        b.short // reserved
        val nx = b.int
        val ny = b.int
        val key = b.int
        val x = norm(nx, sw)
        val y = norm(ny, sh)

        return when (action) {
            Cshr.ACT_DOWN -> {
                synchronized(this) { active[pid] = pack(x, y) }
                cap.sendTouch(ScrcpyControl.ACTION_DOWN, pid, x, y, 1f)
                true
            }

            Cshr.ACT_MOVE -> {
                val held = synchronized(this) {
                    if (active.containsKey(pid)) {
                        active[pid] = pack(x, y)
                        true
                    } else {
                        false
                    }
                }
                if (held) cap.sendTouch(ScrcpyControl.ACTION_MOVE, pid, x, y, 1f)
                true
            }

            Cshr.ACT_UP -> {
                synchronized(this) { active.remove(pid) }
                cap.sendTouch(ScrcpyControl.ACTION_UP, pid, x, y, 0f)
                true
            }

            Cshr.ACT_CANCEL -> {
                // server 端只有 ACTION_UP 才会把指头槽位释放，所以给每个按着的指头补一个 UP
                val held = synchronized(this) {
                    active.entries.map { it.key to it.value }.also { active.clear() }
                }
                for ((id, packed) in held) {
                    cap.sendTouch(
                        ScrcpyControl.ACTION_UP,
                        id,
                        (packed shr 32).toInt(),
                        (packed and 0xFFFFFFFFL).toInt(),
                        0f,
                    )
                }
                true
            }

            Cshr.ACT_KEY -> cap.sendKeycode(key)

            else -> false
        }
    }

    private fun norm(v: Int, total: Int): Int =
        ((v.toLong() * total) / 65535L).toInt().coerceIn(0, total - 1)

    private fun pack(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)
}