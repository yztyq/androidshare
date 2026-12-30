package com.androidshare.home.diag

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.androidshare.home.FileLog
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主线程看门狗。
 *
 * 为什么要它：这台平板上的「点哪儿都没反应、锁屏解锁又好了」，系统那侧留下的证据是
 * `Input dispatching timed out (HomeActivity is not responding. Waited 5000ms ...)`。
 * 也就是说主线程真的超过 5 秒没跑消息队列。但等用户报「卡了」再去抓栈时，它往往已经
 * 自己恢复了（栈是空的、停在 Looper），抓十次有九次是空手。
 *
 * 所以把抓栈这件事搬进进程里：每 800ms 往主线程 post 一个心跳，两轮都没被吃掉
 * 就认定主线程卡住（>1.6s，正常绘制一帧也才 16ms，不会误报），立刻把主线程和所有
 * `as-*` 线程的栈追加到 `files/stalls.log`。下次卡住不用人守着，日志自己会说话。
 *
 * 冷却 15 秒：一次卡顿往往会连续触发多轮，只要第一份栈就够了，不然文件会被刷爆。
 */
object MainWatchdog {

    private const val TAG = "AndroidShareWatchdog"

    /** 心跳间隔。 */
    private const val BEAT_MS = 800L

    /** 连续多少轮没被主线程吃掉才算卡住。 */
    private const val STALL_ROUNDS = 2

    /** 两次抓栈之间的冷却，避免一次卡顿写几十份。 */
    private const val COOLDOWN_MS = 15_000L

    private val main = Handler(Looper.getMainLooper())

    private val started = AtomicBoolean(false)

    @Volatile
    private var lastDump = 0L

    fun start(dir: File) {
        if (!started.compareAndSet(false, true)) return
        val out = File(dir, "stalls.log")

        Thread({
            var miss = 0
            while (true) {
                val acked = AtomicBoolean(false)
                main.post { acked.set(true) }
                Thread.sleep(BEAT_MS)

                if (acked.get()) {
                    miss = 0
                    continue
                }
                if (++miss < STALL_ROUNDS) continue

                val now = SystemClock.elapsedRealtime()
                if (now - lastDump < COOLDOWN_MS) {
                    // 还在冷却窗口里：继续数轮次，但别再写文件
                    miss = 0
                    continue
                }
                lastDump = now
                miss = 0
                runCatching { dump(out) }
            }
        }, "as-watchdog").apply { isDaemon = true }.start()

        FileLog.i(TAG, "主线程看门狗已启动，卡住 >${BEAT_MS * STALL_ROUNDS}ms 自动抓栈")
    }

    private fun dump(out: File) {
        val all = Thread.getAllStackTraces()
        val sb = StringBuilder()
        sb.append("\n==== 主线程卡住：").append(java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())).append(" ====\n")
        sb.append("线程总数=").append(all.size).append('\n')

        // 主线程永远排第一：它卡在哪儿就是这次卡顿的答案
        val ordered = all.entries.sortedBy { e ->
            when {
                e.key.name == "main" -> 0
                e.key.name.startsWith("as-") -> 1
                else -> 2
            }
        }
        for ((t, stack) in ordered) {
            if (t.name != "main" && !t.name.startsWith("as-")) continue  // 只收主线程和自家的
            sb.append("--- ").append(t.name).append(" state=").append(t.state)
                .append(" daemon=").append(t.isDaemon).append('\n')
            stack.take(48).forEach { sb.append("    at ").append(it).append('\n') }
        }

        // 顺带把自家的 as.log 尾巴也钉进来：卡住前的最后几行往往就是起因
        runCatching {
            val log = File(out.parentFile, "as.log")
            if (log.exists()) {
                sb.append("--- as.log 尾部 ---\n")
                val tail = log.readLines().takeLast(40)
                tail.forEach { sb.append(it).append('\n') }
            }
        }

        out.appendText(sb.toString())
        FileLog.w(TAG, "主线程卡住，已抓栈到 stalls.log（${all.size} 线程）")
    }
}
