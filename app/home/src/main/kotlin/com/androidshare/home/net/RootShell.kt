package com.androidshare.home.net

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
 * 所以这里只 `su` 一次，之后所有命令写进同一个 stdin，靠标记行切分输出。`
 * 顺带解决第二个问题：单条命令超时可以把读取让出去，不会把看护线程挂在 readLine 上。
 */
object RootShell {

    private const val TAG = "AndroidShareRoot"
    private const val MARK = "__AS_ROOT_DONE__"

    private val lock = Any()
    private var proc: Process? = null
    private var stdin: OutputStream? = null
    private val lines = LinkedBlockingQueue<String>()

    /** 跑一条命令并拿回 stdout+stderr。失败/超时返回已读到的部分（可能为空串）。 */
    fun exec(cmd: String, timeoutSec: Long = 20): String = synchronized(lock) {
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
            // 丢掉 Magisk 的登录横幅之类的东西，确认会话真的通了
            val probe = exec("echo ok", 8)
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
