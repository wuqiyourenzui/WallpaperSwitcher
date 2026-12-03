package com.wallpaperswitcher.engine

import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.io.InputStream

/**
 * Wallpaper Engine 的 `.mpkg` 包读取。
 *
 * 容器结构（拿附件样本 198,863,470 B 逐字节核对过，不是照文档抄的）：
 *
 * ```
 * u32   magicLen（样本 8）
 * bytes magic（样本 "PKGM0014"；前 4 字节固定 PKGM，后 4 字节是 ASCII 版本号）
 * u32   count（样本 3）
 * count × {
 *     u32   nameLen
 *     bytes name（UTF-8）
 *     u32   offset   ← **相对 payload 起点**，不是文件绝对偏移
 *     u32   size     ← 原始字节数（包内不压缩）
 * }
 * payload           ← 紧接在表后，各条目首尾相接
 * ```
 *
 * 样本三条：`202611160541.mp4`（198 MB 视频）、`preview.gif`、`project.json`：
 * `{"file":"202611160541.mp4","preview":"preview.gif","title":"少女-哥伦比亚","type":"video"}`。
 *
 * 三处必须防，缺一个就出问题：
 *  - offset/size 是包里自称的：一律按「真实剩余字节」与 [maxEntryBytes] 双向夹紧，
 *    否则一个改过的包头就能让我们读出 4 GB 垃圾或直接写爆存储；
 *  - 名字可能是 `../` 之类：只取 basename，绝不拼进目标路径；
 *  - 表本身可以被撑爆：表区上限 [MAX_TABLE_BYTES]，超了直接判非法。
 */
object MpkgImport {

    private const val TAG = "MpkgImport"

    /** 魔数前 4 字节。 */
    const val MAGIC = "PKGM"

    /** 单条目默认上限，与压缩包导入保持一致（4 GiB）。 */
    const val DEFAULT_MAX_ENTRY_BYTES = 4L * 1024 * 1024 * 1024

    private const val MAX_TABLE_BYTES = 64L * 1024
    private const val MAX_ENTRIES = 4096
    private const val MAX_NAME_BYTES = 512
    private const val MAX_PROJECT_JSON = 1L * 1024 * 1024

    data class Entry(val name: String, val offset: Long, val size: Long)

    data class Package(val version: String, val entries: List<Entry>, val payloadBase: Long) {
        fun entry(name: String): Entry? = entries.firstOrNull { it.name.equals(name, true) }
    }

    /** 解包结果：[file] 为 null 时 [error] 给出原因（见 [ERROR_*]）。 */
    data class Result(val file: File?, val name: String, val mediaType: String?, val error: String? = null)

    const val ERROR_NOT_MPKG = "not_mpkg"
    const val ERROR_NO_MEDIA = "no_media"
    const val ERROR_TOO_LARGE = "too_large"
    const val ERROR_IO = "io"

    /**
     * 只读头与表，不碰 payload。
     *
     * 不是 mpkg、表被截断、名字非法、条目过界 —— 一律返回 null，调用方按
     * [ERROR_NOT_MPKG] 报错即可。
     */
    fun readTable(input: InputStream): Package? {
        var consumed = 0L

        fun readU32(): Long? {
            val b = ByteArray(4)
            if (!readFully(input, b)) return null
            consumed += 4
            if (consumed > MAX_TABLE_BYTES) return null
            return (b[0].toLong() and 0xFF) or
                ((b[1].toLong() and 0xFF) shl 8) or
                ((b[2].toLong() and 0xFF) shl 16) or
                ((b[3].toLong() and 0xFF) shl 24)
        }

        val magicLen = readU32()?.toInt() ?: return null
        if (magicLen < 4 || magicLen > 64) return null
        val magic = ByteArray(magicLen)
        if (!readFully(input, magic)) return null
        consumed += magicLen
        if (consumed > MAX_TABLE_BYTES) return null
        val magicText = String(magic, Charsets.US_ASCII)
        if (!magicText.startsWith(MAGIC)) return null
        val version = magicText.removePrefix(MAGIC).trim()

        val count = readU32() ?: return null
        if (count <= 0 || count > MAX_ENTRIES) return null

        val entries = ArrayList<Entry>(count.toInt())
        repeat(count.toInt()) {
            val nameLen = readU32()?.toInt() ?: return null
            if (nameLen <= 0 || nameLen > MAX_NAME_BYTES) return null
            val raw = ByteArray(nameLen)
            if (!readFully(input, raw)) return null
            consumed += nameLen
            if (consumed > MAX_TABLE_BYTES) return null
            val full = String(raw, Charsets.UTF_8)
            // 只认 basename：`../evil.mp4` 这种不能把目标路径带出去。
            val leaf = full.replace('\\', '/').substringAfterLast('/').trim()
            if (leaf.isEmpty() || leaf.contains('\u0000')) return null
            val offset = readU32() ?: return null
            val size = readU32() ?: return null
            entries += Entry(leaf, offset, size)
        }
        if (entries.isEmpty()) return null
        return Package(version, entries, consumed)
    }

    /**
     * 解出包里唯一的媒体文件，写进 [rootDir]。
     *
     * 挑哪一条：优先 `project.json` 的 `file` 字段（Wallpaper Engine 自己写的入口），
     * 其次「名字像媒体、体积最大」的那条 —— 有的包没有 project.json，但视频是最大的。
     */
    fun extract(
        open: () -> InputStream,
        rootDir: File,
        maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
    ): Result {
        val pkg = try {
            open().use { readTable(it) }
        } catch (t: Throwable) {
            AppLog.w(TAG, "read table failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } ?: return Result(null, "", null, ERROR_NOT_MPKG)

        if (!rootDir.isDirectory && !rootDir.mkdirs()) {
            AppLog.w(TAG, "cannot create ${rootDir.path}")
            return Result(null, "", null, ERROR_IO)
        }

        val projectFile = pkg.entry("project.json")
        val declared = projectFile?.let { readEntryBytes(open, pkg, it, MAX_PROJECT_JSON) }
        val main = pickMainEntry(pkg, declared) ?: return Result(null, "", null, ERROR_NO_MEDIA)
        if (main.size > maxEntryBytes) {
            AppLog.w(TAG, "entry ${main.name} declared ${main.size}B > limit $maxEntryBytes")
            return Result(null, "", null, ERROR_TOO_LARGE)
        }
        val mediaType = MediaTypes.fromName(main.name)
        if (!MediaTypes.supportedExtensions.contains(main.name.substringAfterLast('.', "").lowercase())) {
            return Result(null, "", null, ERROR_NO_MEDIA)
        }

        val target = ArchiveImport.uniqueName(rootDir, main.name, HashSet())
        return try {
            val copied = open().use { input ->
                copyEntry(input, pkg, main, target, maxEntryBytes)
            }
            if (copied <= 0) {
                target.delete()
                Result(null, "", null, ERROR_IO)
            } else {
                AppLog.d(TAG, "extracted ${main.name} (${copied / 1024}KB, type=$mediaType)")
                Result(target, main.name, mediaType)
            }
        } catch (t: Throwable) {
            target.delete()
            AppLog.w(TAG, "extract failed: ${t.javaClass.simpleName}: ${t.message}")
            Result(null, "", null, ERROR_IO)
        }
    }

    /** project.json 里的 `file` 字段；没有就退化成「最大的媒体条目」。 */
    private fun pickMainEntry(pkg: Package, projectJson: ByteArray?): Entry? {
        val declaredName = projectJson?.let { bytes ->
            if (bytes.isEmpty()) null else {
                (Json.parse(String(bytes, Charsets.UTF_8)) as? Map<*, *>)?.get("file") as? String
            }
        }?.replace('\\', '/')?.substringAfterLast('/')?.trim()
        if (!declaredName.isNullOrEmpty()) {
            pkg.entry(declaredName)?.let { return it }
        }
        return pkg.entries
            .filter { MediaTypes.supportedExtensions.contains(it.name.substringAfterLast('.', "").lowercase()) }
            .maxByOrNull { it.size }
    }

    /** 读整条小条目（只用于 project.json）。越界/超限返回 null。 */
    private fun readEntryBytes(
        open: () -> InputStream,
        pkg: Package,
        entry: Entry,
        limit: Long,
    ): ByteArray? {
        if (entry.size <= 0 || entry.size > limit) return null
        return try {
            open().use { input ->
                if (!skipFully(input, pkg.payloadBase + entry.offset)) return null
                val out = ByteArray(entry.size.toInt())
                if (!readFully(input, out)) null else out
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 把 [entry] 拷进 [target]，最多 [limit] 字节。
     *
     * 声明的 size 只是参考：真读到文件尾就停（防止声明值大于实际），
     * 到达 [limit] 也停（防止声明值小于实际、后面挂着别的东西）。
     */
    private fun copyEntry(
        input: InputStream,
        pkg: Package,
        entry: Entry,
        target: File,
        limit: Long,
    ): Long {
        if (!skipFully(input, pkg.payloadBase + entry.offset)) return 0
        val want = minOf(entry.size, limit)
        var written = 0L
        val buf = ByteArray(64 * 1024)
        target.outputStream().use { out ->
            while (written < want) {
                val room = (want - written).coerceAtMost(buf.size.toLong()).toInt()
                val n = try {
                    input.read(buf, 0, room)
                } catch (_: Throwable) {
                    -1
                }
                if (n <= 0) break
                out.write(buf, 0, n)
                written += n
            }
            out.flush()
        }
        return written
    }

    private fun readFully(input: InputStream, out: ByteArray): Boolean {
        var read = 0
        while (read < out.size) {
            val n = input.read(out, read, out.size - read)
            if (n <= 0) return false
            read += n
        }
        return true
    }

    /** 流式跳过 [count] 字节；不支持 skip 的流逐块读掉。 */
    private fun skipFully(input: InputStream, count: Long): Boolean {
        if (count <= 0) return true
        var left = count
        val scratch = ByteArray(64 * 1024)
        while (left > 0) {
            val skipped = try {
                input.skip(left)
            } catch (_: Throwable) {
                0L
            }
            if (skipped > 0) {
                left -= skipped
                continue
            }
            val n = try {
                input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            } catch (_: Throwable) {
                -1
            }
            if (n <= 0) return false
            left -= n
        }
        return true
    }
}
