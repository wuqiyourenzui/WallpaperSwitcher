package com.wallpaperswitcher.engine

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.Inflater

/**
 * 「按偏移读远程文件的一小段」——远程压缩包只读中央目录 / 单个条目时用。
 *
 * 两个实现见 [OnlineArchive]：WebDAV 走 HTTP `Range:`，SMB 走 `seek`；
 * 单测里用本地文件实现（[FileRangeSource]），所以解析逻辑完全不碰 Android。
 */
interface ByteRangeSource {
    /** 文件总长度（字节）。 */
    val length: Long

    /** 读 [count] 字节；返回实际读到的（可能少于请求 = 到文件尾）。 */
    fun readAt(offset: Long, count: Int): ByteArray

    /** 释放底层句柄；无状态实现空实现即可。 */
    fun close() {}
}

/** 本地文件：单测与"服务端不支持 Range 时先整包下载"的回落路径共用。 */
class FileRangeSource(private val file: java.io.File) : ByteRangeSource {
    private val raf = java.io.RandomAccessFile(file, "r")
    override val length: Long get() = raf.length()

    override fun readAt(offset: Long, count: Int): ByteArray {
        if (count <= 0 || offset >= length) return ByteArray(0)
        val size = minOf(count.toLong(), length - offset).toInt()
        val out = ByteArray(size)
        synchronized(raf) {
            raf.seek(offset)
            raf.readFully(out)
        }
        return out
    }

    override fun close() {
        runCatching { raf.close() }
    }
}

/** 包格式不合法（不是 zip / 结构坏了）。 */
class ZipFormatException(message: String) : java.io.IOException(message)

/**
 * 压缩包里的一个条目（中央目录里的信息，不含数据）。
 *
 * 字段名与 zip 规范一致：`compressedSize` 是磁盘上的字节数，`size` 是解压后大小。
 */
data class RemoteZipEntry(
    val name: String,
    /** 0 = stored（不压缩），8 = deflate。其它算法这里不支持。 */
    val method: Int,
    val compressedSize: Long,
    val size: Long,
    /** 本地文件头相对文件起点的偏移。 */
    val localHeaderOffset: Long,
    /** 通用标志位；bit0 = 加密。 */
    val flags: Int,
    val crc: Long,
    /** 修改时间（DOS 格式）。ZipCrypto 的密码校验字节可能取它的高字节。 */
    val modTime: Int = 0,
) {
    val isEncrypted: Boolean get() = flags and 0x1 != 0
    /** 包内路径（统一成 `/`）。 */
    val path: String get() = name.replace('\\', '/')
    val leaf: String get() = path.substringAfterLast('/')
}

/**
 * 远程 zip 的**只读**解析：扫 EOCD → 中央目录 → 按需取单个条目。
 *
 * 为什么不用 `java.util.zip.ZipFile`：它要一个可 seek 的本地文件，网盘上动辄几 GB
 * 的合集包不可能先整包下载。这里只需要读文件的头尾各一小段：
 *  - 浏览：读尾部 ≤66KB 找 EOCD，再读中央目录（几十 KB）；
 *  - 取单个条目：读它的 local header + 压缩数据，只下载这一张图/这一段视频。
 *
 * 只支持 stored / deflate（zip 与 cbz 都是这两种），加密条目由调用方跳过。
 * 不处理"分卷 zip"和 `method=14` 之类的 LZMA 条目。
 */
object RemoteZip {

    private const val EOCD_SIG: Long = 0x06054b50L
    private const val EOCD64_SIG: Long = 0x06064b50L
    private const val EOCD64_LOCATOR_SIG: Long = 0x07064b50L
    private const val CD_SIG: Long = 0x02014b50L
    private const val LOCAL_SIG: Long = 0x04034b50L

    /** EOCD 最大长度：22 字节固定头 + 64KB 注释。 */
    private const val EOCD_MAX = 22 + 0xFFFF

    /**
     * 一次读多少尾部。
     *
     * 取 256KB：既覆盖 64KB 注释的极端 EOCD，也覆盖 377 张图（约 40KB）这种规模
     * 的中央目录，于是"进包"通常只要 1 次 Range 请求。
     */
    private const val TAIL_READ_BYTES = 256 * 1024

    /** 中央目录最多读这么多：超过就判定包太大，提示而不是把内存吃光。 */
    private const val MAX_CENTRAL_DIR_BYTES = 32L * 1024 * 1024

    /**
     * 单次 range 读取的块大小。
     *
     * 以前是 256KB：一张 6MB 的图要发 **25 次** Range 请求，一个 63 张图的包就是
     * 1500+ 次，网盘必然限流；而中途中止时下面的循环以前会 `break` —— 拿到半截
     * deflate 数据去 inflate，失败后被报成"压缩包已加密"，把两个完全不同的原因
     * 混在了一起。现在一次取 8MB，绝大多数图片一条请求就够。
     */
    private const val READ_CHUNK = 8 * 1024 * 1024

    /** 单条目读取的默认硬上限。 */
    const val MAX_ENTRY_BYTES = 512L * 1024 * 1024

    /** 解析出错时抛 [ZipFormatException]（UI 据此提示"不是有效的 zip"）。 */
    fun entries(src: ByteRangeSource): List<RemoteZipEntry> {
        val total = src.length
        if (total < 22L) throw ZipFormatException("too_short")
        // 一次把"尾部 + 中央目录"都读回来。
        //
        // 真实网盘的每次 Range 请求要 1~3 秒（PikPak 实测），进一个包发 3 次请求
        // （探测长度 + 尾部 EOCD + 中央目录）就是 8~11 秒。而 256KB 对 zip 来说
        // 足够覆盖 EOCD 和绝大多数包的中央目录（63 张图的包约 8KB，377 张约 40KB），
        // 所以这里直接把尾巴读大一点，下面能命中就直接切片 —— 省掉一次往返。
        val tailLen = minOf(total, TAIL_READ_BYTES.toLong()).toInt()
        val tailStart = total - tailLen
        val tail = src.readAt(tailStart, tailLen)
        val eocd = findEocd(tail) ?: throw ZipFormatException("no_eocd")
        var count = u16(tail, eocd + 10).toLong()
        var cdSize = u32(tail, eocd + 12)
        var cdOffset = u32(tail, eocd + 16)

        if (count == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            // Zip64：定位器紧挨在 EOCD 前面 20 字节（通常也在刚读的尾部里）。
            val eocdAbs = tailStart + eocd
            val locatorAt = eocdAbs - 20
            if (locatorAt >= 0) {
                val loc = if (locatorAt >= tailStart) {
                    val from = (locatorAt - tailStart).toInt()
                    if (from + 20 <= tail.size) tail.copyOfRange(from, from + 20) else src.readAt(locatorAt, 20)
                } else {
                    src.readAt(locatorAt, 20)
                }
                if (loc.size == 20 && u32(loc, 0) == EOCD64_LOCATOR_SIG) {
                    val z64At = u64(loc, 8)
                    val z64 = if (z64At >= tailStart && z64At + 56 <= total) {
                        val from = (z64At - tailStart).toInt()
                        if (from + 56 <= tail.size) {
                            tail.copyOfRange(from, from + 56)
                        } else {
                            src.readAt(z64At, 56)
                        }
                    } else {
                        src.readAt(z64At, 56)
                    }
                    if (z64.size == 56 && u32(z64, 0) == EOCD64_SIG) {
                        count = u64(z64, 32)
                        cdSize = u64(z64, 40)
                        cdOffset = u64(z64, 48)
                    }
                }
            }
        }
        if (cdSize <= 0L || cdOffset < 0L) throw ZipFormatException("bad_central_dir")
        if (cdSize > MAX_CENTRAL_DIR_BYTES) throw ZipFormatException("central_dir_too_big")

        // 中央目录已经在那次尾部读取里 → 直接切片，不再发请求。
        val cd = if (cdOffset >= tailStart && cdOffset + cdSize <= total) {
            val from = (cdOffset - tailStart).toInt()
            val to = from + cdSize.toInt()
            if (to <= tail.size) tail.copyOfRange(from, to) else readExact(src, cdOffset, cdSize.toInt())
        } else {
            readExact(src, cdOffset, cdSize.toInt())
        }
        val out = ArrayList<RemoteZipEntry>(count.toInt().coerceIn(0, 4096))
        var p = 0
        while (p + 46 <= cd.size) {
            if (u32(cd, p) != CD_SIG) break
            val flags = u16(cd, p + 8)
            val method = u16(cd, p + 10)
            val modTime = u16(cd, p + 12)
            var crc = u32(cd, p + 16)
            var comp = u32(cd, p + 20)
            var size = u32(cd, p + 24)
            val nameLen = u16(cd, p + 28)
            val extraLen = u16(cd, p + 30)
            val commentLen = u16(cd, p + 32)
            var localOff = u32(cd, p + 42)
            val nameStart = p + 46
            if (nameStart + nameLen > cd.size) break
            val name = decodeName(cd, nameStart, nameLen, flags)
            // Zip64 扩展字段 0x0001：只补那些被写成 0xFFFFFFFF 的字段，顺序固定。
            if (size == 0xFFFFFFFFL || comp == 0xFFFFFFFFL || localOff == 0xFFFFFFFFL) {
                val extraStart = nameStart + nameLen
                val extraEnd = minOf(extraStart + extraLen, cd.size)
                var q = extraStart
                while (q + 4 <= extraEnd) {
                    val id = u16(cd, q)
                    val len = u16(cd, q + 2)
                    val body = q + 4
                    if (id == 0x0001) {
                        var r = body
                        if (size == 0xFFFFFFFFL && r + 8 <= body + len) {
                            size = u64(cd, r); r += 8
                        }
                        if (comp == 0xFFFFFFFFL && r + 8 <= body + len) {
                            comp = u64(cd, r); r += 8
                        }
                        if (localOff == 0xFFFFFFFFL && r + 8 <= body + len) {
                            localOff = u64(cd, r)
                        }
                        break
                    }
                    q = body + len
                }
            }
            if (crc == 0L && size == 0L) {
                // 空目录条目：仍然解析出来（调用方按后缀过滤掉）。
            }
            out.add(
                RemoteZipEntry(
                    name = name,
                    method = method,
                    compressedSize = comp,
                    size = size,
                    localHeaderOffset = localOff,
                    flags = flags,
                    crc = crc,
                    modTime = modTime,
                )
            )
            p = nameStart + nameLen + extraLen + commentLen
        }
        if (out.isEmpty()) throw ZipFormatException("empty_central_dir")
        return out
    }

    /**
     * 只读加密条目的 12 字节加密头（不解密、不读整条数据）。
     *
     * 进压缩包时用它校验密码：一次小 Range 请求，比下载 6MB 试解密快几个数量级。
     */
    fun readEncryptedHeader(src: ByteRangeSource, entry: RemoteZipEntry): ByteArray {
        val header = src.readAt(entry.localHeaderOffset, 30)
        if (header.size < 30 || u32(header, 0) != LOCAL_SIG) {
            throw ZipFormatException("bad_local_header")
        }
        val nameLen = u16(header, 26)
        val extraLen = u16(header, 28)
        val dataStart = entry.localHeaderOffset + 30 + nameLen + extraLen
        return src.readAt(dataStart, ZipCrypto.HEADER_BYTES)
    }

    /**
     * 读出 [entry] 的原始字节（已解压）。
     *
     * @param maxBytes 单条目上限；超过直接抛 [ZipFormatException]（"too_large"），
     *        不去分配一个可能几百 MB 的数组。
     */
    fun read(
        src: ByteRangeSource,
        entry: RemoteZipEntry,
        maxBytes: Long = MAX_ENTRY_BYTES,
        /** ZipCrypto 密码；加密条目必给，否则抛 `password_required`。 */
        password: String? = null,
    ): ByteArray {
        if (entry.size > maxBytes || entry.compressedSize > maxBytes) {
            throw ZipFormatException("too_large")
        }
        val header = src.readAt(entry.localHeaderOffset, 30)
        if (header.size < 30 || u32(header, 0) != LOCAL_SIG) {
            throw ZipFormatException("bad_local_header")
        }
        val nameLen = u16(header, 26)
        val extraLen = u16(header, 28)
        val dataStart = entry.localHeaderOffset + 30 + nameLen + extraLen
        val raw = readExact(src, dataStart, entry.compressedSize.toInt())
        // 真加密（ZipCrypto）：先解密，再把 12 字节加密头去掉。
        // 真机日志里 `head=` 是随机字节、`inflate` 抛 DataFormatException 的就是这种。
        val payload = if (entry.isEncrypted) {
            val pwd = password ?: throw ZipFormatException("password_required")
            ZipCrypto.decryptEntry(raw, pwd)
        } else {
            raw
        }
        return when (entry.method) {
            0 -> {
                // stored + 加密：解密结果直接就是明文，inflate 帮不上忙，
                // 用 CRC 判密码对不对（不然密码错了也会"成功"写入一堆乱码）。
                if (entry.isEncrypted && entry.crc != 0L) {
                    val crc = java.util.zip.CRC32()
                    crc.update(payload)
                    if (crc.value != entry.crc) throw ZipFormatException("wrong_password")
                }
                payload
            }
            8 -> try {
                inflate(payload, entry.size.toInt().coerceAtLeast(0))
            } catch (t: Throwable) {
                // bit0（"加密"）只表示打包器**声明**过加密。真机日志里见过
                // flags=9 的包（bit0+bit3），但数据其实是明文 deflate：某些
                // 打包/转存工具会误置这一位，按标志位一刀切会把整包图片全部丢掉。
                // 真加密时 inflate 必然立刻失败，所以这里以"能不能解出来"为准。
                //
                // 失败时把原始字节头带出来：真 ZipCrypto 是随机密文（12 字节头），
                // 而"Range 读串了"通常是别的内容（图片数据、全 0、deflate 头）。
                // 没有这几个字节，加密 / 错位 这两种原因根本分不开。
                // 这个类不碰 Android（纯 JVM，单测直接跑），所以诊断信息放进异常
                // message，由 OnlineArchive 那边打日志。
                val head = payload.take(12).joinToString("") { b ->
                    "%02x".format(b.toInt() and 0xFF)
                }
                val detail = "head=$head off=${entry.localHeaderOffset} " +
                    "comp=${entry.compressedSize} size=${entry.size} flags=${entry.flags} " +
                    "method=${entry.method} got=${payload.size} err=${t.javaClass.simpleName}"
                // 已经解过密还解不开 → 密码不对，而不是包损坏。
                if (entry.isEncrypted) throw ZipFormatException("wrong_password")
                throw ZipFormatException("inflate_failed($detail)")
            }
            else -> throw ZipFormatException("unsupported_method_${entry.method}")
        }
    }

    private fun inflate(raw: ByteArray, expected: Int): ByteArray {
        if (expected <= 0) return ByteArray(0)
        val inflater = Inflater(true)
        try {
            inflater.setInput(raw)
            val out = ByteArray(expected)
            var filled = 0
            while (filled < expected) {
                val n = inflater.inflate(out, filled, expected - filled)
                if (n <= 0) {
                    if (inflater.finished() || inflater.needsInput()) break
                    throw ZipFormatException("inflate_stalled")
                }
                filled += n
            }
            return if (filled == expected) out else out.copyOf(filled)
        } finally {
            inflater.end()
        }
    }

    /**
     * 从尾部数据里定位 EOCD。
     *
     * 压缩包注释里完全可能碰巧出现 EOCD 签名（截图、二进制注释），所以不能"取最后一个
     * 签名就算"。真正的 EOCD 一定满足：`注释长度` 正好把它推到**文件末尾**
     * （我们读的 tail 就是文件最后那几十 KB）。先按这个严格条件找，找不到再放宽 ——
     * 放宽那一步只用于个别把一个字节的尾部填充写错的服务端。
     */
    private fun findEocd(tail: ByteArray): Int? {
        if (tail.size < 22) return null
        var i = tail.size - 22
        while (i >= 0) {
            if (u32(tail, i) == EOCD_SIG) {
                val commentLen = u16(tail, i + 20)
                if (i + 22 + commentLen == tail.size) return i
            }
            i--
        }
        i = tail.size - 22
        while (i >= 0) {
            if (u32(tail, i) == EOCD_SIG) {
                val commentLen = u16(tail, i + 20)
                if (i + 22 + commentLen <= tail.size) return i
            }
            i--
        }
        return null
    }

    private fun readExact(src: ByteRangeSource, offset: Long, count: Int): ByteArray {
        if (count <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(count)
        var got = 0
        while (got < count) {
            val want = minOf(READ_CHUNK, count - got)
            val chunk = src.readAt(offset + got, want)
            if (chunk.isEmpty()) {
                // **绝不能静默返回半截数据**：以前这里 break，调用方拿到不完整的
                // deflate 流，inflate 失败后被当成"加密包"。短读要显式失败，
                // 上层（DegradableRangeSource）才会切到整包下载。
                throw ZipFormatException("short_read(got=$got want=$count at=${offset + got})")
            }
            out.write(chunk)
            got += chunk.size
        }
        return out.toByteArray()
    }

    /**
     * 文件名解码。
     *
     * zip 只有"通用标志位 bit 11"说起名字是 UTF-8；没打这个标记的包，中文环境里
     * 绝大多数是 **GBK**。以前一律按 ISO-8859-1 硬解，名字会变成乱码（扩展名还在，
     * 但排查时完全看不出是什么文件）。这里的顺序：有标记 → UTF-8；没标记 → 先试
     * 严格 UTF-8（不少工具其实写的是 UTF-8 却忘了置位），失败再 GBK，最后兜底
     * ISO-8859-1（保证永远能解出字符串）。
     */
    private fun decodeName(bytes: ByteArray, offset: Int, len: Int, flags: Int): String {
        val raw = bytes.copyOfRange(offset, offset + len)
        if (flags and 0x800 != 0) return String(raw, Charsets.UTF_8)
        strictDecode(raw, Charsets.UTF_8)?.let { return it }
        strictDecode(raw, charsetOrNull("GBK"))?.let { return it }
        return String(raw, Charsets.ISO_8859_1)
    }

    private fun strictDecode(raw: ByteArray, charset: Charset?): String? {
        if (charset == null) return null
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(raw)).toString()
        } catch (_: Throwable) {
            null
        }
    }

    private fun charsetOrNull(name: String): Charset? =
        try {
            Charset.forName(name)
        } catch (_: Throwable) {
            null
        }

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, at: Int): Long =
        ((b[at].toInt() and 0xFF).toLong()) or
            ((b[at + 1].toInt() and 0xFF).toLong() shl 8) or
            ((b[at + 2].toInt() and 0xFF).toLong() shl 16) or
            ((b[at + 3].toInt() and 0xFF).toLong() shl 24)

    private fun u64(b: ByteArray, at: Int): Long {
        var value = 0L
        for (k in 7 downTo 0) value = (value shl 8) or (b[at + k].toLong() and 0xFF)
        return value
    }
}
