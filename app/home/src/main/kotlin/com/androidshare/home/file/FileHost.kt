package com.androidshare.home.file

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import com.androidshare.home.FileLog
import com.androidshare.share.FileMsg
import com.androidshare.share.ShareMsg
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 手机侧的文件宿主：平板要什么它就翻什么。
 *
 * 走的是同一条 CSHR 业务通道（DATA 帧），所以手机端不需要额外监听端口，
 * 也不需要用户再点一次授权——链路一通，[com.androidshare.home.LinkServerService]
 * 就会把 FILE_* 的载荷转到这里。
 *
 * 并发模型：
 *  - 读目录/新建/删除/改名/发文件 都在 [metaPool] 上跑，一次请求一条线程，
 *    单个大文件发送不会把列表请求堵住；
 *  - 收文件（PUT/CHUNK/END）单独走 [upPool] 一条线程——分块必须严格按序落盘，
 *    换个线程池就等于把顺序交给调度器，写出来的文件会坏。
 *
 * 不做的事：不递归、不压缩、不断点续传。目录递归由平板侧自己逐条下请求，
 * 这样手机端只有一个"平铺"的实现，出错面小得多。
 */
object FileHost {

    private const val TAG = "AndroidShareFileHost"

    private val metaPool = Executors.newFixedThreadPool(2)
    private val upPool = Executors.newSingleThreadExecutor()

    @Volatile
    private var ctx: Context? = null

    /** 正在接收的上传会话：reqId -> 落在哪、写到哪。 */
    private class Session(val target: File, val out: OutputStream, val declared: Long) {
        var written = 0L

        /** 最后一次收到 CHUNK 的时间，用来收掉对端半路放弃的会话。 */
        var lastAt = System.currentTimeMillis()
    }

    private val sessions = ConcurrentHashMap<Int, Session>()

    /** 多久没收到下一块就认定对端已经放弃。 */
    private const val UPLOAD_IDLE_MS = 30_000L

    @Volatile
    private var reaperOn = false

    fun attach(context: Context) {
        ctx = context.applicationContext
        startReaper()
    }

    /**
     * 收掉"传了一半没下文"的上传会话。
     *
     * 平板侧链路断了或传输出错时不会再发 END，原来这条会话就一直挂在 map 里，
     * 文件句柄不关、半截文件留在手机目录里（用户会以为传完了，其实缺一截）。
     * 这里按"30 秒没有新块"判定放弃，关流并删掉半截文件。
     */
    private fun startReaper() {
        if (reaperOn) return
        reaperOn = true
        Thread({
            while (true) {
                try {
                    Thread.sleep(5_000)
                } catch (e: InterruptedException) {
                    break
                }
                val now = System.currentTimeMillis()
                for ((id, s) in sessions) {
                    if (now - s.lastAt < UPLOAD_IDLE_MS) continue
                    if (!sessions.remove(id, s)) continue
                    runCatching { s.out.close() }
                    runCatching { s.target.delete() }
                    FileLog.w(
                        TAG,
                        "上传 ${s.target.name} ${UPLOAD_IDLE_MS}ms 无数据（对端已放弃），删掉半截文件 ${s.written}/${s.declared}",
                    )
                }
            }
        }, "as-file-upload-reaper").apply { isDaemon = true }.start()
    }

    /** 链路层收到 DATA 帧后，先问 [FileMsg.isFileOp]，是文件帧就丢进来。 */
    fun onPayload(payload: ByteArray) {
        when (ShareMsg.opOf(payload)) {
            FileMsg.OP_FILE_PUT, FileMsg.OP_FILE_CHUNK, FileMsg.OP_FILE_END ->
                upPool.execute { runCatching { handleUpload(payload) }.onFailure { FileLog.w(TAG, "上传处理失败", it) } }

            else -> metaPool.execute { runCatching { handleMeta(payload) }.onFailure { FileLog.w(TAG, "请求处理失败", it) } }
        }
    }

    // ------------------------------------------------------------ 请求分发

    private fun handleMeta(payload: ByteArray) {
        val op = ShareMsg.opOf(payload)
        FileLog.i(TAG, "文件请求 op=0x${Integer.toHexString(op)} ${payload.size}B")
        when (op) {
            FileMsg.OP_FILE_ROOTS -> {
                val reqId = FileMsg.reqIdOf(payload)
                val rs = roots()
                FileLog.i(TAG, "回根 ${rs.size} 个：${rs.joinToString { "${it.label}=${it.path}" }}")
                reply(FileMsg.encodeRoots(FileMsg.Roots(reqId, rs)))
            }

            FileMsg.OP_FILE_LIST -> {
                val req = runCatching { FileMsg.decodeListReq(payload) }.getOrNull() ?: return
                val dir = resolve(req.path)
                if (dir == null || !dir.exists() || !dir.isDirectory) {
                    val raw = File(req.path)
                    FileLog.w(
                        TAG,
                        "LIST 拒绝：${req.path}；存在=${raw.exists()} 目录=${raw.isDirectory} 可读=${raw.canRead()}" +
                            "；允许根=${rootPaths()}",
                    )
                    result(req.reqId, FileMsg.OP_FILE_LIST, false, "目录不存在或不可读")
                    return
                }
                val children = dir.listFiles()?.toList().orEmpty()
                val entries = children
                    .filter { it.name != null }
                    .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
                    .map { FileMsg.Entry(it.name, it.isDirectory, it.length(), it.lastModified()) }
                reply(FileMsg.encodeList(FileMsg.Listing(req.reqId, dir.absolutePath, entries)))
            }

            FileMsg.OP_FILE_GET -> {
                val req = runCatching { FileMsg.decodeGet(payload) }.getOrNull() ?: return
                send(req.reqId, resolve(req.path))
            }

            FileMsg.OP_FILE_MKDIR -> {
                val req = runCatching { FileMsg.decodeMkdir(payload) }.getOrNull() ?: return
                val f = resolve(req.path)
                if (f == null) return result(req.reqId, FileMsg.OP_FILE_MKDIR, false, "路径越界")
                val ok = f.exists() || runCatching { f.mkdirs() }.getOrDefault(false)
                result(req.reqId, FileMsg.OP_FILE_MKDIR, ok, if (ok) "" else "创建失败")
            }

            FileMsg.OP_FILE_DEL -> {
                val req = runCatching { FileMsg.decodeDel(payload) }.getOrNull() ?: return
                val f = resolve(req.path)
                if (f == null) return result(req.reqId, FileMsg.OP_FILE_DEL, false, "路径越界")
                if (f.absolutePath in rootPaths()) {
                    return result(req.reqId, FileMsg.OP_FILE_DEL, false, "根目录不能删")
                }
                val ok = runCatching { deleteTree(f) }.getOrDefault(false)
                result(req.reqId, FileMsg.OP_FILE_DEL, ok, if (ok) "" else "删除失败")
            }

            FileMsg.OP_FILE_RENAME -> {
                val req = runCatching { FileMsg.decodeRename(payload) }.getOrNull() ?: return
                val from = resolve(req.from)
                val to = resolve(req.to)
                if (from == null || to == null) return result(req.reqId, FileMsg.OP_FILE_RENAME, false, "路径越界")
                val ok = when {
                    !from.exists() -> false
                    to.exists() -> false
                    else -> runCatching {
                        to.parentFile?.mkdirs()
                        from.renameTo(to)
                    }.getOrDefault(false)
                }
                result(req.reqId, FileMsg.OP_FILE_RENAME, ok, if (ok) "" else "重命名失败")
            }
        }
    }

    // ------------------------------------------------------------ 发文件

    /**
     * 把一个文件切成 64 KiB 的块发出去。
     *
     * 成功不额外发回执：最后一帧 last=1 就是"传完了"。失败发一条 RESULT，
     * 平板侧看到 ok=false 就删掉半截文件——留着半截比没有更糟，用户会以为传成功。
     */
    private fun send(reqId: Int, f: File?) {
        if (f == null) return result(reqId, FileMsg.OP_FILE_GET, false, "路径越界")
        if (!f.exists() || f.isDirectory) return result(reqId, FileMsg.OP_FILE_GET, false, "文件不存在")
        if (!f.canRead()) return result(reqId, FileMsg.OP_FILE_GET, false, "文件不可读")

        var seq = 0
        try {
            FileInputStream(f).use { input ->
                val buf = ByteArray(FileMsg.CHUNK_SIZE)
                while (true) {
                    var read = 0
                    while (read < buf.size) {
                        val n = input.read(buf, read, buf.size - read)
                        if (n < 0) break
                        read += n
                    }
                    if (read <= 0) {
                        // 空文件也要发一帧，否则平板侧等不到结束标志
                        val ok = FileLink.sendWait(FileMsg.encodeChunk(FileMsg.Chunk(reqId, seq, true, ByteArray(0))))
                        if (!ok) throw IOException("发送失败")
                        return
                    }
                    // 还没到文件尾：只有下一次读到 EOF 才知道这是最后一块，
                    // 所以这里先按"可能还有"发，末块在下一轮用 0 字节补一帧更省事——
                    // 简单起见直接整块发，末尾读到 EOF 时再补一帧空 last。
                    // 背部压力：链路队列满时等，而不是丢块（丢块＝平板收到坏文件）
                    val ok = FileLink.sendWait(FileMsg.encodeChunk(FileMsg.Chunk(reqId, seq, false, buf.copyOf(read))))
                    if (!ok) throw IOException("发送失败")
                    seq = (seq + 1) and 0xFFFF
                    if (read < buf.size) break
                }
                FileLink.sendWait(FileMsg.encodeChunk(FileMsg.Chunk(reqId, seq, true, ByteArray(0))))
            }
            FileLog.i(TAG, "已发送 ${f.name} ${f.length()} 字节")
        } catch (t: Throwable) {
            FileLog.w(TAG, "发送 ${f.name} 失败", t)
            result(reqId, FileMsg.OP_FILE_GET, false, t.message ?: "发送失败")
        }
    }

    // ------------------------------------------------------------ 收文件

    private fun handleUpload(payload: ByteArray) {
        when (ShareMsg.opOf(payload)) {
            FileMsg.OP_FILE_PUT -> {
                val req = runCatching { FileMsg.decodePut(payload) }.getOrNull() ?: return
                val target = resolve(req.path)
                if (target == null) return result(req.reqId, FileMsg.OP_FILE_PUT, false, "路径越界")
                if (target.isDirectory) return result(req.reqId, FileMsg.OP_FILE_PUT, false, "同名目录已存在")
                // 关掉可能残留的同号会话（平板重试时会出现）
                sessions.remove(req.reqId)?.let { runCatching { it.out.close() } }
                val ok = runCatching {
                    target.parentFile?.mkdirs()
                    val out = FileOutputStream(target, false)
                    sessions[req.reqId] = Session(target, out, req.size)
                    true
                }.getOrElse {
                    FileLog.w(TAG, "建立上传会话失败", it)
                    false
                }
                if (!ok) result(req.reqId, FileMsg.OP_FILE_PUT, false, "无法写入目标文件")
            }

            FileMsg.OP_FILE_CHUNK -> {
                val c = runCatching { FileMsg.decodeChunk(payload) }.getOrNull() ?: return
                val s = sessions[c.reqId] ?: return
                s.lastAt = System.currentTimeMillis()
                if (c.data.isNotEmpty()) {
                    s.out.write(c.data)
                    s.written += c.data.size
                }
            }

            FileMsg.OP_FILE_END -> {
                val reqId = FileMsg.decodeEnd(payload)
                val s = sessions.remove(reqId) ?: return result(reqId, FileMsg.OP_FILE_END, false, "没有进行中的上传")
                val ok = runCatching {
                    s.out.flush()
                    s.out.close()
                    true
                }.getOrDefault(false)
                if (!ok) runCatching { s.target.delete() }
                FileLog.i(TAG, "收到文件 ${s.target.name} ${s.written}/${s.declared} 字节 ok=$ok")
                result(reqId, FileMsg.OP_FILE_END, ok, if (ok) "" else "写入失败")
            }
        }
    }

    // ------------------------------------------------------------ 根与路径

    private fun rootPaths(): List<String> = roots().map { it.path }

    fun roots(): List<FileMsg.Root> {
        val out = ArrayList<FileMsg.Root>()
        val seen = HashSet<String>()

        val primary = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
        if (primary != null && primary.canRead()) {
            out += FileMsg.Root("内部存储", primary.absolutePath)
            seen += primary.absolutePath
        }

        val c = ctx
        if (c != null) {
            runCatching {
                c.getSystemService(StorageManager::class.java)?.storageVolumes?.forEach { v ->
                    val d = v.directory ?: return@forEach
                    if (!d.canRead()) return@forEach
                    if (seen.add(d.absolutePath)) out += FileMsg.Root(v.getDescription(c), d.absolutePath)
                }
            }.onFailure { FileLog.w(TAG, "读卷列表失败：${it.message}") }

            // 某些移植 ROM 的 StorageManager 只报内部存储，用外置目录把 SD 卡补回来
            runCatching {
                c.getExternalFilesDirs(null).forEach { f ->
                    val p = f?.absolutePath ?: return@forEach
                    val cut = p.indexOf("/Android/data")
                    val root = if (cut > 0) p.substring(0, cut) else p
                    if (File(root).canRead() && seen.add(root)) {
                        out += FileMsg.Root(if (out.isEmpty()) "内部存储" else "外置存储", root)
                    }
                }
            }.onFailure { FileLog.w(TAG, "枚举外置存储失败：${it.message}") }
        }

        if (out.isEmpty() && primary != null) out += FileMsg.Root("内部存储", primary.absolutePath)
        return out
    }

    /**
     * 把对端给的路径落成 File，并且必须落在某个根下面。
     *
     * 这条校验是整个文件互传唯一的安全边界：不做的话，平板只要发一个
     * `/data/data/com.androidshare/shared_prefs/...` 就能把手机上的私密数据拖走。
     * 用 canonicalPath 而不是 startsWith 原串，是为了挡住 `..` 和符号链接。
     */
    private fun resolve(path: String): File? {
        if (path.isBlank()) return null
        val f = File(path)
        val canonical = runCatching { f.canonicalPath }.getOrNull() ?: return null
        return if (rootPaths().any { canonical == it || canonical.startsWith("$it/") }) File(canonical) else null
    }

    private fun deleteTree(f: File): Boolean {
        if (f.isDirectory) {
            f.listFiles()?.forEach { if (!deleteTree(it)) return false }
        }
        return runCatching { f.delete() }.getOrDefault(false)
    }

    // ------------------------------------------------------------ 回执

    private fun result(reqId: Int, reqOp: Int, ok: Boolean, err: String) {
        reply(ShareMsg.encodeResult(ShareMsg.Result(reqId, reqOp, ok, err)))
    }

    private fun reply(payload: ByteArray) {
        if (!FileLink.send(payload)) FileLog.w(TAG, "回执发不出去，op=${ShareMsg.opOf(payload)}")
    }
}
