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
 * 两种 `type` 都见过：
 *  - `video`（样本一，198 MB 单条 mp4）：直接取 `file` 指的 mp4；
 *  - `Scene`（样本二，143 条：scene.json + .tex 纹理 + shader + puppet .mdl）：
 *    **没法在手机上原生渲染**（要 Wallpaper Engine 的 GPU 引擎），退化成取
 *    `preview.gif` —— 那是 WE 自己导出的预览动画，是包里唯一能直接当壁纸的东西。
 *
 * 样本一 `project.json`：`{"file":"202611160541.mp4","preview":"preview.gif","type":"video"}`；
 * 样本二：`{"file":"scene.json","preview":"preview.gif","title":"蕾米埃尔x挽昼","type":"Scene"}`。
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

    /**
     * 解包结果：[file] 为 null 时 [error] 给出原因（见 [ERROR_*]）。
     *
     * [displayName] 是与 [name]（包内路径）不同的**展示名**：有 `project.json` 的
     * `title` 就用它，分组列表里显示「蕾米埃尔x挽昼」比「preview.gif」有用。
     */
    data class Result(
        val file: File?,
        val name: String,
        val mediaType: String?,
        val error: String? = null,
        val displayName: String = "",
    )

    const val ERROR_NOT_MPKG = "not_mpkg"
    const val ERROR_NO_MEDIA = "no_media"
    const val ERROR_TOO_LARGE = "too_large"
    const val ERROR_IO = "io"

    /** Scene / Web 包：包里没有能直接渲染的媒体（连 preview 都没有）。 */
    const val ERROR_SCENE_UNSUPPORTED = "scene_unsupported"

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
        val project = projectFile?.let { readEntryBytes(open, pkg, it, MAX_PROJECT_JSON) }
            ?.let { bytes -> parseProjectJson(bytes) }
        val main = pickMainEntry(pkg, project)
            ?: return Result(null, "", null, missingMediaError(project))
        if (main.size > maxEntryBytes) {
            AppLog.w(TAG, "entry ${main.name} declared ${main.size}B > limit $maxEntryBytes")
            return Result(null, "", null, ERROR_TOO_LARGE)
        }
        val mediaType = MediaTypes.fromName(main.name)

        val target = ArchiveImport.uniqueName(rootDir, main.name, HashSet())
        return try {
            val copied = open().use { input ->
                copyEntry(input, pkg, main, target, maxEntryBytes)
            }
            if (copied <= 0) {
                target.delete()
                Result(null, "", null, ERROR_IO)
            } else {
                val shown = project?.title?.takeIf { it.isNotBlank() } ?: main.name
                AppLog.d(TAG, "extracted ${main.name} (${copied / 1024}KB, type=$mediaType)")
                Result(target, main.name, mediaType, displayName = shown)
            }
        } catch (t: Throwable) {
            target.delete()
            AppLog.w(TAG, "extract failed: ${t.javaClass.simpleName}: ${t.message}")
            Result(null, "", null, ERROR_IO)
        }
    }

    /** `project.json` 里我们真正要用的三个字段。 */
    private data class Project(val title: String, val type: String, val file: String, val preview: String)

    private fun parseProjectJson(bytes: ByteArray): Project? {
        if (bytes.isEmpty()) return null
        val map = (Json.parse(String(bytes, Charsets.UTF_8)) as? Map<*, *>) ?: return null
        fun field(key: String): String = (map[key] as? String).orEmpty().trim()
        return Project(
            title = field("title"),
            type = field("type"),
            file = field("file").replace('\\', '/').substringAfterLast('/'),
            preview = field("preview").replace('\\', '/').substringAfterLast('/'),
        )
    }

    /**
     * 挑要解出来的那一条。
     *
     * 顺序有讲究：
     *  1. `file` 且确实是媒体（video 包）—— 作者指定的入口，最可信；
     *  2. `preview` / `preview.gif`（Scene 包）—— scene.json + .tex 渲染不了，
     *     预览 GIF 是包里唯一能直接当壁纸的东西；
     *  3. 兜底「体积最大的媒体条目」—— 有些包根本没有 project.json。
     */
    private fun pickMainEntry(pkg: Package, project: Project?): Entry? {
        val fileEntry = project?.file?.takeIf { isMediaName(it) }?.let { pkg.entry(it) }
        if (fileEntry != null) return fileEntry

        val previewNames = listOfNotNull(
            project?.preview?.takeIf { isMediaName(it) },
            "preview.gif",
            "preview.webp",
            "preview.jpg",
        )
        for (name in previewNames) pkg.entry(name)?.let { return it }

        return pkg.entries
            .filter { isMediaName(it.name) }
            .maxByOrNull { it.size }
    }

    private fun isMediaName(name: String): Boolean =
        MediaTypes.supportedExtensions.contains(name.substringAfterLast('.', "").lowercase())

    /** 一个能解出来的都没有：区分「Scene 包天生没媒体」与「包里就是空的」。 */
    private fun missingMediaError(project: Project?): String =
        if (project?.type.equals("scene", true) || project?.type.equals("web", true) ||
            project?.type.equals("application", true)
        ) {
            ERROR_SCENE_UNSUPPORTED
        } else {
            ERROR_NO_MEDIA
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
