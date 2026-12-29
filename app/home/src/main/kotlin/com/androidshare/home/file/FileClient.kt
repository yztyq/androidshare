package com.androidshare.home.file

import com.androidshare.home.FileLog

import android.util.Log
import com.androidshare.share.FileMsg
import com.androidshare.share.ShareMsg
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 平板侧的文件客户端：向手机提请求、收响应。
 *
 * 设计上刻意做成**同步阻塞**接口（[list]、[fetch]、[push] 直接返回结果）：
 * 两栏界面里的动作天然是"点一下 → 等结果 → 刷新"，而目录递归上传下载需要
 * 一层层串行执行（先建目录、再传里面的文件）。把这一层写成 kotlin 协程或
 * 回调链，代码量会翻倍、错一处就整条链断掉。调用方保证在后台线程调用即可，
 * 界面只挂一个"正在传…"的状态。
 *
 * 等待靠 [CountDownLatch] + 超时：链路半死时宁可返回失败，也不能把界面永远转圈。
 */
object FileClient {

    private const val TAG = "AndroidShareFileClient"

    /** 一层楼：谁在等这个 reqId 的回执。 */
    private class Pending {
        val latch = CountDownLatch(1)

        @Volatile
        var ok = false

        @Volatile
        var err = ""

        @Volatile
        var listing: FileMsg.Listing? = null

        @Volatile
        var roots: FileMsg.Roots? = null
    }

    /** 正在接收的一份文件。 */
    private class Download(val target: File, val part: File, val out: OutputStream, val total: Long) {
        val latch = CountDownLatch(1)

        @Volatile
        var written = 0L

        @Volatile
        var ok = false

        @Volatile
        var err = ""

        @Volatile
        var progress: ((Long, Long) -> Unit)? = null
    }

    private val pend = ConcurrentHashMap<Int, Pending>()
    private val downloads = ConcurrentHashMap<Int, Download>()
    private val pool = Executors.newFixedThreadPool(3)

    /** 链路层用它判断这一帧该不该交给文件模块（含文件回执的 OP_RESULT）。 */
    fun interested(payload: ByteArray): Boolean {
        val op = ShareMsg.opOf(payload)
        if (FileMsg.isFileOp(payload)) return true
        if (op != ShareMsg.OP_RESULT || payload.size < 4) return false
        return isFileOpCode(payload[3].toInt() and 0xFF)
    }

    private fun isFileOpCode(op: Int): Boolean = when (op) {
        FileMsg.OP_FILE_ROOTS, FileMsg.OP_FILE_LIST, FileMsg.OP_FILE_GET, FileMsg.OP_FILE_PUT,
        FileMsg.OP_FILE_END, FileMsg.OP_FILE_MKDIR, FileMsg.OP_FILE_DEL, FileMsg.OP_FILE_RENAME -> true

        else -> false
    }

    /** 链路收到帧后调这里；内部丢线程池，不会阻塞读循环。 */
    fun onPayload(payload: ByteArray) {
        pool.execute { runCatching { handle(payload) }.onFailure { FileLog.e(TAG, "处理响应失败", it) } }
    }

    private fun handle(payload: ByteArray) {
        when (ShareMsg.opOf(payload)) {
            FileMsg.OP_FILE_LIST_R -> {
                val v = runCatching { FileMsg.decodeList(payload) }.getOrNull() ?: return
                pend.remove(v.reqId)?.let {
                    it.listing = v
                    it.ok = true
                    it.latch.countDown()
                }
            }

            FileMsg.OP_FILE_ROOTS_R -> {
                val v = runCatching { FileMsg.decodeRoots(payload) }.getOrNull() ?: return
                pend.remove(v.reqId)?.let {
                    it.roots = v
                    it.ok = true
                    it.latch.countDown()
                }
            }

            FileMsg.OP_FILE_CHUNK -> {
                val c = runCatching { FileMsg.decodeChunk(payload) }.getOrNull() ?: return
                val d = downloads[c.reqId] ?: return
                if (c.data.isNotEmpty()) {
                    d.out.write(c.data)
                    d.written += c.data.size
                    d.progress?.invoke(d.written, d.total)
                }
                if (c.last) finishDownload(c.reqId, d)
            }

            ShareMsg.OP_RESULT -> {
                val r = runCatching { ShareMsg.decodeResult(payload) }.getOrNull() ?: return
                // 下载失败会在 RESULT 里回来；成功则已经在 last 帧结清
                downloads.remove(r.reqId)?.let { d ->
                    d.ok = false
                    d.err = r.err
                    runCatching { d.out.close() }
                    runCatching { d.part.delete() }
                    d.latch.countDown()
                    return
                }
                pend.remove(r.reqId)?.let {
                    it.ok = r.ok
                    it.err = r.err
                    it.latch.countDown()
                }
            }
        }
    }

    private fun finishDownload(reqId: Int, d: Download) {
        if (!downloads.remove(reqId, d)) return
        val ok = runCatching {
            d.out.flush()
            d.out.close()
            true
        }.getOrDefault(false)
        if (ok && d.part.renameTo(d.target)) {
            d.ok = true
        } else {
            d.err = "落盘失败"
            runCatching { d.part.delete() }
        }
        d.latch.countDown()
    }

    // ------------------------------------------------------------ 对外接口

    fun roots(timeoutMs: Long = 4000): List<FileMsg.Root>? {
        val reqId = FileLink.nextReqId()
        val p = Pending()
        pend[reqId] = p
        if (!FileLink.send(FileMsg.encodeRootsReq(reqId))) {
            pend.remove(reqId)
            return null
        }
        return if (await(p, timeoutMs) && p.ok) p.roots?.items else null
    }

    /** 读一个目录；返回 (规范化后的路径, 条目列表)。 */
    fun list(path: String, timeoutMs: Long = 5000): Pair<String, List<FileMsg.Entry>>? {
        val reqId = FileLink.nextReqId()
        val p = Pending()
        pend[reqId] = p
        if (!FileLink.send(FileMsg.encodeListReq(reqId, path))) {
            pend.remove(reqId)
            return null
        }
        return if (await(p, timeoutMs) && p.ok) {
            p.listing?.let { it.path to it.entries }
        } else {
            null
        }
    }

    /** 把手机上的 [remote] 拉下来存到 [target]（先写 .part，成功后改名）。 */
    fun fetch(
        remote: String,
        target: File,
        total: Long = 0,
        timeoutMs: Long = 120_000,
        progress: ((Long, Long) -> Unit)? = null,
    ): Boolean {
        val reqId = FileLink.nextReqId()
        val part = File(target.path + ".part")
        runCatching {
            target.parentFile?.mkdirs()
            part.delete()
        }
        val out: OutputStream = runCatching { FileOutputStream(part, false) }.getOrElse {
            FileLog.e(TAG, "建不了目标文件 ${part.path}", it)
            return false
        }
        val d = Download(target, part, out, total).also { it.progress = progress }
        downloads[reqId] = d
        if (!FileLink.send(FileMsg.encodeGet(FileMsg.Get(reqId, remote)))) {
            downloads.remove(reqId)
            runCatching { out.close() }
            runCatching { part.delete() }
            return false
        }
        val finished = runCatching { d.latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
            downloads.remove(reqId)
            runCatching { out.close() }
            runCatching { part.delete() }
            FileLog.w(TAG, "拉取超时 $remote")
            return false
        }
        return d.ok
    }

    /** 把本地 [src] 推到手机上的 [remote]。 */
    fun push(
        src: File,
        remote: String,
        timeoutMs: Long = 180_000,
        progress: ((Long, Long) -> Unit)? = null,
    ): Boolean {
        val size = src.length()
        val reqId = FileLink.nextReqId()
        if (!FileLink.sendWait(FileMsg.encodePut(FileMsg.Put(reqId, remote, size)))) return false

        var sent = 0L
        try {
            FileInputStream(src).use { input ->
                val buf = ByteArray(FileMsg.CHUNK_SIZE)
                var seq = 0
                while (true) {
                    var read = 0
                    while (read < buf.size) {
                        val n = input.read(buf, read, buf.size - read)
                        if (n < 0) break
                        read += n
                    }
                    if (read <= 0) break
                    // 用带背压的发送：队列满就等，不丢块，否则手机端收到的是一份缺块的文件
                    if (!FileLink.sendWait(FileMsg.encodeChunk(FileMsg.Chunk(reqId, seq, false, buf.copyOf(read))))) {
                        FileLog.w(TAG, "推送到 ${sent}B 时链路发送超时")
                        return false
                    }
                    sent += read
                    seq = (seq + 1) and 0xFFFF
                    progress?.invoke(sent, size)
                    if (read < buf.size) break
                }
            }
        } catch (t: Throwable) {
            FileLog.e(TAG, "读取源文件失败 ${src.path}", t)
            return false
        }
        if (!FileLink.sendWait(FileMsg.encodeEnd(reqId))) return false

        val p = Pending()
        pend[reqId] = p
        return await(p, timeoutMs) && p.ok
    }

    fun mkdir(path: String, timeoutMs: Long = 5000): Boolean =
        pathOp(FileMsg.encodeMkdir(FileMsg.PathOp(FileLink.nextReqId(), path)), timeoutMs)

    fun delete(path: String, timeoutMs: Long = 8000): Boolean =
        pathOp(FileMsg.encodeDel(FileMsg.PathOp(FileLink.nextReqId(), path)), timeoutMs)

    fun rename(from: String, to: String, timeoutMs: Long = 5000): Boolean {
        val reqId = FileLink.nextReqId()
        val p = Pending()
        pend[reqId] = p
        if (!FileLink.send(FileMsg.encodeRename(FileMsg.Rename(reqId, from, to)))) {
            pend.remove(reqId)
            return false
        }
        return await(p, timeoutMs) && p.ok
    }

    /**
     * 单路径操作共用的等待逻辑。
     *
     * reqId 直接从载荷里抠（明文小端在前三字节内），保证"登记等待"和"发出去的号"
     * 一定是同一个——两边各取一次 nextReqId() 就会永远等不到回执。
     */
    private fun pathOp(payload: ByteArray, timeoutMs: Long): Boolean {
        val reqId = FileMsg.reqIdOf(payload)
        val p = Pending()
        pend[reqId] = p
        if (!FileLink.send(payload)) {
            pend.remove(reqId)
            return false
        }
        return await(p, timeoutMs) && p.ok
    }

    private fun await(p: Pending, timeoutMs: Long): Boolean {
        val done = runCatching { p.latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!done) {
            FileLog.w(TAG, "等待回执超时 ${timeoutMs}ms")
            return false
        }
        if (!p.ok) FileLog.i(TAG, "手机侧回失败：${p.err}")
        return p.ok
    }
}
