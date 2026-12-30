package com.androidshare.home.net

import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.androidshare.home.FileLog
import java.io.BufferedReader
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 常驻的 root shell 会话。
 *
 * 为什么必须常驻：这台机器（红魔 / 小新平板）用的是 Magisk，它的 `su` **每被调用一次**都要
 * fork 一个 `app_process ... com.android.commands.content.Content call --uri
 * content://com.topjohnwu.magisk.provider --method notify`，那是完整起一个 ART 虚拟机：
 * 实测单个这种进程就吃满一个核（100% CPU）、VIRT 4.9G / RES 80M+。看护逻辑每轮跑两三条
 * `su -c`，等于每十几秒给系统灌几个这样的进程 —— 内存本来就吃紧的时候，整机就会卡死到
 * 只能锁屏解锁才回来。别的 App 不卡，是因为它们从不这么干。
 *
 * 所以这里只 `su` 一次，之后所有命令写进同一个 stdin，靠标记行切分输出。
 *
 * ## 2026-12-30 第二轮加固：主线程绝不许在这里排队
 *
 * 真机复现出来的"点一下就没反应、锁屏解锁又好了"，主线程栈是**空的**（停在 Looper），
 * 不是死循环，而是**主线程在等这把锁**：`disconnectAll()` 在 UI 线程上直接调
 * `RootShell.exec("cmd wifi disconnect")`，而看护线程此刻正跑着 `connect-network`
 * （每条最多 4 秒 × 3 个候选）。主线程一卡超过 5 秒，Android 的 InputDispatcher
 * 就冻结整条输入流 —— 手指点哪儿都没反应；锁屏会重置输入状态，所以解锁就恢复。
 *
 * 于是这里加了两道闸：
 *   1. **主线程不同步执行**：检测到调用来自主线程，命令丢给后台单线程跑，立刻返回上次结果；
 *   2. **只读命令带 1.5 秒缓存**：`cmd wifi status` / `ip neigh` 这类被三处轮询抢着读的命令，
 *      缓存期内直接返回，不再往 root 会话里塞。
 *
 * 两道闸都不改变调用方的语义：写命令（connect-network / start-softap）主线程本来就不该调，
 * 真调了也只是变成"异步执行 + 返回上次结果"，不会再冻住界面。
 */
object RootShell {

    private const val TAG = "AndroidShareRoot"
    private const val MARK = "__AS_ROOT_DONE__"

    /** 只读命令的缓存有效期。比看护的 300ms 轮询长，比 8 秒的看护间隔短。 */
    private const val READ_CACHE_MS = 1_500L

    /** 主线程调用超过这个时长才告警，避免正常快命令也刷日志。 */
    private const val MAIN_WARN_MS = 800L

    /**
     * 只读、可缓存的命令前缀。
     *
     * 只收"读状态"的：查询类命令重复执行没有副作用，缓存一下纯粹是省 su。
     * `connect-network`、`start-softap`、`set-wifi-enabled` 这些有副作用的绝不进这里。
     */
    private val READ_ONLY = listOf(
        "cmd wifi status",
        "cmd wifi list-scan-results",
        "ip neigh show",
        "ip route",
        "ip addr",
        "ip -4 addr",
        "dumpsys ",
        "getprop ",
        "settings get ",
    )

    private val lock = Any()
    private var proc: Process? = null
    private var stdin: OutputStream? = null
    private val lines = LinkedBlockingQueue<String>()

    /** 后台执行池：主线程递过来的命令都走这里，保证只有一个 root 会话在排队。 */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "as-root-io").apply { isDaemon = true }
    }

    private val cache = HashMap<String, Pair<Long, String>>()

    private fun isReadOnly(cmd: String): Boolean =
        READ_ONLY.any { cmd.trim().startsWith(it) }

    private fun cached(cmd: String): String? {
        if (!isReadOnly(cmd)) return null
        val hit = synchronized(cache) { cache[cmd] } ?: return null
        return if (SystemClock.elapsedRealtime() - hit.first < READ_CACHE_MS) hit.second else null
    }

    private fun putCache(cmd: String, out: String) {
        if (!isReadOnly(cmd)) return
        synchronized(cache) { cache[cmd] = SystemClock.elapsedRealtime() to out }
    }

    /**
     * 跑一条命令并拿回 stdout+stderr。失败/超时返回已读到的部分（可能为空串）。
     *
     * **在 UI 线程调用不会阻塞**：命令转后台执行，立即返回该命令的上次结果（没有就给空串）。
     * 需要"一定要拿到这次结果"的调用方请自己在后台线程里调。
     */
    fun exec(cmd: String, timeoutSec: Long = 20): String {
        cached(cmd)?.let { return it }

        val onMain = Looper.myLooper() == Looper.getMainLooper()
        if (onMain) {
            // 主线程不排队：这是"点不动、锁屏解锁才好"的入口，必须无条件让路。
            FileLog.w(TAG, "主线程要 root 命令，已转后台不阻塞：$cmd")
            io.execute { runCatching { execInner(cmd, timeoutSec) } }
            return cacheOf(cmd)
        }

        val began = SystemClock.elapsedRealtime()
        val out = execInner(cmd, timeoutSec)
        val cost = SystemClock.elapsedRealtime() - began
        if (cost > MAIN_WARN_MS) {
            FileLog.i(TAG, "root 命令耗时 ${cost}ms：$cmd")
        }
        putCache(cmd, out)
        return out
    }

    private fun cacheOf(cmd: String): String = synchronized(cache) { cache[cmd]?.second } ?: ""

    /** 真正执行：全局串行，保证一个 stdin 上不会有两个命令的输出互相串。 */
    private fun execInner(cmd: String, timeoutSec: Long): String = synchronized(lock) {
        // 空串是"命令没跑起来"和"命令跑了但没输出"的公共结果，光看它无法区分。
        // 以前就是这里静默：start-softap 返回空 → 上层当成成功 → 热点永远起不来还不报错。
        if (!ensure()) {
            FileLog.w(TAG, "root 会话不可用，命令没执行：$cmd")
            return ""
        }
        val w = stdin ?: return ""
        val p = proc ?: return ""
        return try {
            lines.clear()
            // 用子 shell 包一层，保证 `;` 之后的标记一定会执行到
            w.write("( $cmd ) 2>&1\n".toByteArray())
            w.write("echo $MARK\n".toByteArray())
            w.flush()
            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutSec * 1000
            var timedOut = false
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) {
                    timedOut = true
                    Log.w(TAG, "命令超时：$cmd")
                    break
                }
                val line = lines.poll(left, TimeUnit.MILLISECONDS) ?: break
                if (line == MARK) break
                sb.append(line).append('\n')
            }
            if (timedOut) FileLog.w(TAG, "root 命令超时 ${timeoutSec}s：$cmd")
            else if (sb.isBlank()) FileLog.w(TAG, "root 命令无输出：$cmd")
            sb.toString()
        } catch (t: Throwable) {
            Log.w(TAG, "写入失败，重建会话：${t.message}")
            FileLog.w(TAG, "root 会话写入失败，重建：${t.message}")
            kill()
            ""
        }.also {
            if (!p.isAlive) kill()
        }
    }

    /** 当前会话是否可用（调试用）。 */
    fun alive(): Boolean = proc?.isAlive == true

    private fun ensure(): Boolean {
        val p = proc
        if (p != null && p.isAlive) return true
        kill()
        return try {
            val np = ProcessBuilder("su").redirectErrorStream(true).start()
            val reader: BufferedReader = np.inputStream.bufferedReader()
            Thread({
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        lines.put(line)
                    }
                } catch (_: Throwable) {
                }
            }, "as-root-reader").apply { isDaemon = true; start() }
            proc = np
            stdin = np.outputStream
            // 丢掉 Magisk 的登录横幅之类的东西，确认会话真的通了。
            // 注意这里必须走 execInner：走 exec 会再判一次主线程/缓存，递归绕回来。
            val probe = execInner("echo ok", 8)
            Log.i(TAG, "root 会话就绪：${probe.trim()}")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "起不了 root 会话：${t.message}")
            false
        }
    }

    private fun kill() {
        runCatching { stdin?.close() }
        runCatching { proc?.destroy() }
        proc = null
        stdin = null
        lines.clear()
    }
}
