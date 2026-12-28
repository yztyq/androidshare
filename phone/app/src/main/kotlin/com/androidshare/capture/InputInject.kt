package com.androidshare.capture

import android.util.Log
import com.androidshare.video.Cshr
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 平板窗口里的触摸和按键，落到这台手机屏幕上。
 *
 * 为什么走 root 的 `input` 而不是 Instrumentation / uinput：
 *   - Instrumentation 只能往"自己的进程"注事件，管不到别的应用；
 *   - uinput 要一套常驻虚拟设备，先不引入这块复杂度；
 *   - `input` 走的是 shell UID，Magisk 下 `su -c input tap x y` 实测可用，
 *     一条命令一个动作，点击足够跟手，拖动退化成 SWIPE 回放（够用）。
 *
 * 坐标来自平板侧的归一化值（0..65535），与两边分辨率无关，在这里才换算成像素。
 */
class InputInject(
    private val screenW: Int,
    private val screenH: Int,
) {

    /** 一次触摸的起点，UP 时据此决定是点还是划。 */
    @Volatile private var downX = -1
    @Volatile private var downY = -1
    @Volatile private var downAt = 0L
    @Volatile private var endX = 0
    @Volatile private var endY = 0
    @Volatile private var moved = false

    /** 注入串行化：并发 su 会把事件顺序打乱，表现是"点了没点到"或滑错方向。 */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "as-input").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)

    fun onInput(payload: ByteArray) {
        if (payload.size < Cshr.INPUT_SIZE) {
            Log.w(TAG, "输入载荷不足 ${payload.size} 字节")
            return
        }
        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val action = b.get().toInt() and 0xFF
        b.get()                       // pointerId：单指够用，多指先按单指处理
        b.short
        val nx = b.int
        val ny = b.int
        val key = b.int

        when (action) {
            Cshr.ACT_DOWN -> {
                downX = px(nx, screenW)
                downY = px(ny, screenH)
                endX = downX
                endY = downY
                downAt = System.currentTimeMillis()
                moved = false
            }

            Cshr.ACT_MOVE -> {
                if (downX < 0) return
                endX = px(nx, screenW)
                endY = px(ny, screenH)
                if (Math.abs(endX - downX) > 8 || Math.abs(endY - downY) > 8) moved = true
            }

            Cshr.ACT_UP -> {
                if (downX < 0) return
                val x1 = downX
                val y1 = downY
                val x2 = px(nx, screenW)
                val y2 = px(ny, screenH)
                downX = -1
                val dur = (System.currentTimeMillis() - downAt).toInt().coerceIn(1, 1200)
                if (moved || Math.abs(x2 - x1) > 8 || Math.abs(y2 - y1) > 8) {
                    submit("input swipe $x1 $y1 $x2 $y2 $dur")
                } else {
                    submit("input tap $x2 $y2")
                }
            }

            Cshr.ACT_CANCEL -> downX = -1

            Cshr.ACT_KEY -> submit("input keyevent $key")

            else -> Log.d(TAG, "未知输入动作 0x${action.toString(16)}")
        }
    }

    /** 归一化 → 像素。上限夹到屏幕内，避免边缘点被判成越界。 */
    private fun px(v: Int, total: Int): Int =
        ((v.toLong() * total) / 65535L).toInt().coerceIn(0, total - 1)

    private fun submit(cmd: String) {
        if (!busy.compareAndSet(false, true)) {
            // 上一条还没跑完就丢掉：拖动只需要一个大致的起终点，堆积只会越做越旧
            Log.d(TAG, "注入忙，丢弃：$cmd")
            return
        }
        worker.execute {
            try {
                val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                val ok = p.waitFor(SHELL_TIMEOUT_SEC, TimeUnit.SECONDS)
                if (!ok) p.destroyForcibly()
                val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
                if (out.isNotEmpty()) Log.w(TAG, "$cmd -> $out")
                else Log.d(TAG, "$cmd 已执行")
            } catch (e: Exception) {
                Log.w(TAG, "注入失败 $cmd：${e.message}")
            } finally {
                busy.set(false)
            }
        }
    }

    companion object {
        private const val TAG = "AndroidShareInput"
        private const val SHELL_TIMEOUT_SEC = 5L
    }
}
