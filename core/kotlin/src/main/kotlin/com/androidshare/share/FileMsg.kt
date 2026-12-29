package com.androidshare.share

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 「文件互传」的载荷编解码：平板上的双栏界面左栏是本机、右栏是手机，
 * 中间靠这条协议在已有的 CSHR 业务通道（DATA 帧）里搬字节。
 *
 * 为什么和 [ShareMsg] 分开放：那一层是通话/短信的信令，载荷都很小、同步语义；
 * 这一层是文件，有分块、有进度、有工程量大得多的错误面。混在一个 object 里，
 * 改文件名的一点小改动就会牵动电话那条最不能坏的路。
 *
 * 帧结构约定（与本项目其它载荷一致：小端、无外层长度、首字节恒为 op）：
 *
 *   LIST      op reqId:u16 path:str
 *   LIST_R    op reqId:u16 path:str count:u16 [name:str type:u8 size:i64 mtime:i64]*
 *   ROOTS     op reqId:u16
 *   ROOTS_R   op reqId:u16 count:u16 [label:str path:str]*
 *   GET       op reqId:u16 path:str                     平板 -> 手机：把这个文件发过来
 *   CHUNK     op reqId:u16 seq:u16 last:u8 data:bytes    双向都用这一条搬数据
 *   PUT       op reqId:u16 path:str size:i64             平板 -> 手机：我要推一个文件
 *   END       op reqId:u16                              推完了，手机落盘并回 RESULT
 *   MKDIR     op reqId:u16 path:str
 *   DEL       op reqId:u16 path:str
 *   RENAME    op reqId:u16 from:str to:str
 *
 * 成/败一律用 [ShareMsg.OP_RESULT] 回执（reqOp 填本层对应的 op）：
 * 拉取（GET）的成功不单发回执，最后一帧 CHUNK 的 last=1 就代表“传完了”，
 * 少一次往返；失败才补一个 ok=false 的 RESULT。
 *
 * 分块大小取 64 KiB：CshrFrame 单帧上限 1 MiB，64 KiB 在 40MB/s 的软 AP 上
 * 大约 1.5ms 一块，既不会把小文件拆得太碎，也不会让读循环一次阻塞太久。
 */
object FileMsg {

    // ------------------------------------------------------------ op 定义

    const val OP_FILE_ROOTS = 0x3A
    const val OP_FILE_ROOTS_R = 0x3B
    const val OP_FILE_LIST = 0x31
    const val OP_FILE_LIST_R = 0x32
    const val OP_FILE_GET = 0x33
    const val OP_FILE_PUT = 0x34
    const val OP_FILE_CHUNK = 0x35
    const val OP_FILE_END = 0x36
    const val OP_FILE_MKDIR = 0x37
    const val OP_FILE_DEL = 0x38
    const val OP_FILE_RENAME = 0x39

    /** 分块大小：64 KiB。 */
    const val CHUNK_SIZE = 64 * 1024

    // ------------------------------------------------------------ 数据类

    data class Entry(
        val name: String,
        val dir: Boolean,
        val size: Long,
        val mtime: Long,
    )

    data class Listing(
        val reqId: Int,
        val path: String,
        val entries: List<Entry>,
    )

    data class Root(
        val label: String,
        val path: String,
    )

    data class Roots(
        val reqId: Int,
        val items: List<Root>,
    )

    data class Get(val reqId: Int, val path: String)

    data class Put(val reqId: Int, val path: String, val size: Long)

    data class Chunk(val reqId: Int, val seq: Int, val last: Boolean, val data: ByteArray) {
        // data 是数组，data class 默认的 equals 是引用比较，单测里对拍会假失败
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Chunk) return false
            return reqId == other.reqId && seq == other.seq && last == other.last &&
                data.contentEquals(other.data)
        }

        override fun hashCode(): Int =
            ((reqId * 31 + seq) * 31 + if (last) 1 else 0) * 31 + data.contentHashCode()
    }

    data class PathOp(val reqId: Int, val path: String)

    data class Rename(val reqId: Int, val from: String, val to: String)

    // ------------------------------------------------------------ 辅助

    private fun alloc(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun ByteBuffer.done(): ByteArray = array().copyOf(position())

    private fun ByteBuffer.putStr(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        require(b.size <= 0xFFFF) { "字符串过长：${b.size} 字节" }
        putShort(b.size.toShort())
        put(b)
    }

    private fun ByteBuffer.getStr(): String {
        val n = short.toInt() and 0xFFFF
        require(n <= remaining()) { "字符串长度 $n 超出剩余 ${remaining()} 字节" }
        val b = ByteArray(n)
        get(b)
        return String(b, Charsets.UTF_8)
    }

    private fun wrap(payload: ByteArray): ByteBuffer {
        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        b.get()          // op 已在外面判过
        return b
    }

    /** 首字节是不是本层的 op。链路层只凭这个决定要不要转给文件模块。 */
    fun isFileOp(payload: ByteArray): Boolean = when (ShareMsg.opOf(payload)) {
        OP_FILE_ROOTS, OP_FILE_ROOTS_R, OP_FILE_LIST, OP_FILE_LIST_R, OP_FILE_GET,
        OP_FILE_PUT, OP_FILE_CHUNK, OP_FILE_END, OP_FILE_MKDIR, OP_FILE_DEL, OP_FILE_RENAME -> true

        else -> false
    }

    // ------------------------------------------------------------ 编码

    fun encodeRootsReq(reqId: Int): ByteArray =
        alloc(3).put(OP_FILE_ROOTS.toByte()).putShort(reqId.toShort()).done()

    fun encodeRoots(v: Roots): ByteArray {
        var size = 5
        v.items.forEach { size += 4 + it.label.toByteArray(Charsets.UTF_8).size + it.path.toByteArray(Charsets.UTF_8).size }
        val b = alloc(size)
        b.put(OP_FILE_ROOTS_R.toByte())
        b.putShort(v.reqId.toShort())
        b.putShort(v.items.size.toShort())
        v.items.forEach {
            b.putStr(it.label)
            b.putStr(it.path)
        }
        return b.done()
    }

    fun encodeListReq(reqId: Int, path: String): ByteArray {
        val b = alloc(4 + 2 + path.toByteArray(Charsets.UTF_8).size)
        b.put(OP_FILE_LIST.toByte())
        b.putShort(reqId.toShort())
        b.putStr(path)
        return b.done()
    }

    fun encodeList(v: Listing): ByteArray {
        // 1(op) + 2(reqId) + 2(path 长度) + path + 2(条目数)
        var size = 7 + v.path.toByteArray(Charsets.UTF_8).size
        v.entries.forEach {
            size += 2 + it.name.toByteArray(Charsets.UTF_8).size + 1 + 8 + 8
        }
        val b = alloc(size)
        b.put(OP_FILE_LIST_R.toByte())
        b.putShort(v.reqId.toShort())
        b.putStr(v.path)
        b.putShort(v.entries.size.toShort())
        v.entries.forEach {
            b.putStr(it.name)
            b.put(if (it.dir) 1 else 0)
            b.putLong(it.size)
            b.putLong(it.mtime)
        }
        return b.done()
    }

    fun encodeGet(v: Get): ByteArray {
        val b = alloc(4 + 2 + v.path.toByteArray(Charsets.UTF_8).size)
        b.put(OP_FILE_GET.toByte())
        b.putShort(v.reqId.toShort())
        b.putStr(v.path)
        return b.done()
    }

    fun encodePut(v: Put): ByteArray {
        val b = alloc(4 + 2 + 8 + v.path.toByteArray(Charsets.UTF_8).size)
        b.put(OP_FILE_PUT.toByte())
        b.putShort(v.reqId.toShort())
        b.putStr(v.path)
        b.putLong(v.size)
        return b.done()
    }

    fun encodeChunk(v: Chunk): ByteArray {
        val b = alloc(6 + v.data.size)
        b.put(OP_FILE_CHUNK.toByte())
        b.putShort(v.reqId.toShort())
        b.putShort(v.seq.toShort())
        b.put(if (v.last) 1 else 0)
        b.put(v.data)
        return b.done()
    }

    fun encodeEnd(reqId: Int): ByteArray =
        alloc(3).put(OP_FILE_END.toByte()).putShort(reqId.toShort()).done()

    fun encodeMkdir(v: PathOp): ByteArray = encodePathOp(OP_FILE_MKDIR, v)

    fun encodeDel(v: PathOp): ByteArray = encodePathOp(OP_FILE_DEL, v)

    private fun encodePathOp(op: Int, v: PathOp): ByteArray {
        val b = alloc(4 + 2 + v.path.toByteArray(Charsets.UTF_8).size)
        b.put(op.toByte())
        b.putShort(v.reqId.toShort())
        b.putStr(v.path)
        return b.done()
    }

    fun encodeRename(v: Rename): ByteArray {
        // 1(op) + 2(reqId) + 2(旧路径长度) + 旧路径 + 2(新路径长度) + 新路径
        val b = alloc(7 +
                v.from.toByteArray(Charsets.UTF_8).size +
                v.to.toByteArray(Charsets.UTF_8).size)
        b.put(OP_FILE_RENAME.toByte())
        b.putShort(v.reqId.toShort())
        b.putStr(v.from)
        b.putStr(v.to)
        return b.done()
    }

    // ------------------------------------------------------------ 解码

    fun decodeRoots(payload: ByteArray): Roots {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        val n = b.short.toInt() and 0xFFFF
        val items = ArrayList<Root>(n)
        repeat(n) {
            items += Root(b.getStr(), b.getStr())
        }
        return Roots(reqId, items)
    }

    fun decodeList(payload: ByteArray): Listing {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        val path = b.getStr()
        val n = b.short.toInt() and 0xFFFF
        val entries = ArrayList<Entry>(n)
        repeat(n) {
            val name = b.getStr()
            val dir = (b.get().toInt() and 0xFF) == 1
            val size = b.long
            val mtime = b.long
            entries += Entry(name, dir, size, mtime)
        }
        return Listing(reqId, path, entries)
    }

    fun decodeGet(payload: ByteArray): Get {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        return Get(reqId, b.getStr())
    }

    /** 解 LIST 请求（reqId + path）：手机侧拿它翻目录。 */
    fun decodeListReq(payload: ByteArray): PathOp = decodePathOp(payload)

    fun decodePut(payload: ByteArray): Put {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        val path = b.getStr()
        return Put(reqId, path, b.long)
    }

    fun decodeChunk(payload: ByteArray): Chunk {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        val seq = b.short.toInt() and 0xFFFF
        val last = (b.get().toInt() and 0xFF) == 1
        val data = ByteArray(b.remaining())
        b.get(data)
        return Chunk(reqId, seq, last, data)
    }

    fun decodeEnd(payload: ByteArray): Int = wrap(payload).short.toInt() and 0xFFFF

    fun decodeMkdir(payload: ByteArray): PathOp = decodePathOp(payload)

    fun decodeDel(payload: ByteArray): PathOp = decodePathOp(payload)

    private fun decodePathOp(payload: ByteArray): PathOp {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        return PathOp(reqId, b.getStr())
    }

    fun decodeRename(payload: ByteArray): Rename {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        val from = b.getStr()
        return Rename(reqId, from, b.getStr())
    }

    /** 请求侧只取一个 reqId（ROOTS / END 这种无参数请求用）。 */
    fun reqIdOf(payload: ByteArray): Int =
        if (payload.size >= 3) {
            ((payload[1].toInt() and 0xFF) or ((payload[2].toInt() and 0xFF) shl 8)) and 0xFFFF
        } else {
            0
        }

    /** 名字里带 `/` 或 `..` 的一律不受理：这是两端唯一一处能越过目录的地方。 */
    fun safeName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\u0000')
}
