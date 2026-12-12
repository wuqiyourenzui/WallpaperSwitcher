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
 * bytes magic（"PKGM0014"；前 4 字节固定 PKGM，后 4 字节是 ASCII 版本号）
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
 * 三类包的处理方式：
 *
 *  - **视频包**（`type: video`）：把 `project.json` 的 `file`（或体积最大的视频条目）
 *    原样拷出来，[MediaTypes.VIDEO] 入库。
 *  - **Scene 包**（`type: scene`）：不渲染场景，只从 `scene.json` 里挑**面积最大**的
 *    那张 `.tex` 贴图解码成 PNG（见 [WeTexImage]），[MediaTypes.IMAGE] 入库。
 *    贴图解不出来时退回包里自带的 `preview.*`。
 *  - **Web 包**（`type: web` / 入口是 `*.html`）：不做浏览器引擎烘焙（那套已移除），
 *    直接取包里自带的 `preview.*` 当静态壁纸，同样 [MediaTypes.IMAGE] 入库。
 *
 * Web / Scene 只有在**连 preview 都没有**时才报 [ERROR_UNSUPPORTED_TYPE]。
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

    /** `scene.json` 比 project.json 大得多（样本 35 KB），给到 8 MiB 足够。 */
    private const val MAX_SCENE_JSON = 8L * 1024 * 1024

    /** 单张 `.tex` 读取上限：4096×2901×4 = 45 MB，压缩后约 23 MB，给到 64 MB。 */
    private const val MAX_TEX_BYTES = 64L * 1024 * 1024

    /** 包内自带的预览图上限（`preview.jpg` / `preview.gif`）。 */
    private const val MAX_PREVIEW_BYTES = 16L * 1024 * 1024

    /** 包内预览图的候选名（WE 作者的导出顺序）。 */
    private val PREVIEW_ENTRIES = arrayOf("preview.jpg", "preview.jpeg", "preview.png", "preview.gif")

    /** 包内路径条目（表内单条名字）。 */
    data class Entry(val name: String, val offset: Long, val size: Long) {
        /** 只保留 basename：包里名字可能带 `../`，绝不能拼进目标路径。 */
        val leaf: String = name.substringAfterLast('/')
    }

    data class Package(val version: String, val entries: List<Entry>, val payloadBase: Long) {
        private val byName = HashMap<String, Entry>(entries.size)
        private val byLeaf = HashMap<String, Entry>(entries.size)

        init {
            for (e in entries) {
                byName.putIfAbsent(e.name.lowercase(), e)
                byLeaf.putIfAbsent(e.leaf.lowercase(), e)
            }
        }

        /** 按完整路径或文件名查条目（大小写不敏感）。 */
        fun entry(name: String): Entry? {
            val key = name.replace('\\', '/').lowercase()
            return byName[key] ?: byLeaf[key.substringAfterLast('/')]
        }
    }

    /**
     * 导入结果。
     *
     * [file] 是落盘后的媒体文件，[mediaType] 一定是 [MediaTypes.VIDEO]；
     * [error] 非空表示失败，此时 [file] 为 null。
     */
    data class Result(
        val file: File?,
        val name: String,
        val mediaType: String?,
        val displayName: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val error: String? = null,
    )

    const val ERROR_NOT_MPKG = "not_mpkg"
    const val ERROR_NO_MEDIA = "no_media"
    const val ERROR_TOO_LARGE = "too_large"
    const val ERROR_IO = "io"

    /**
     * 包里是可渲染的 scene / web 工程，本版本不再支持。
     *
     * 与 [ERROR_NO_MEDIA] 分开：调用方要能给用户一句准确的话
     * （「这个包是场景/网页壁纸，当前版本只支持视频包」），而不是笼统的「没找到媒体」。
     */
    const val ERROR_UNSUPPORTED_TYPE = "unsupported_type"

    /** 从流里读表头；[Package.payloadBase] 是 payload 起点（绝对字节偏移）。 */
    fun readTable(input: InputStream): Package? {
        val magicLen = readU32(input)?.toInt() ?: return null
        if (magicLen < 4 || magicLen > 64) return null
        val magic = ByteArray(magicLen)
        if (!readFully(input, magic)) return null
        val magicText = String(magic, Charsets.US_ASCII)
        if (!magicText.startsWith(MAGIC)) return null

        val count = readU32(input)?.toInt() ?: return null
        if (count < 0 || count > MAX_ENTRIES) return null

        var consumed = magicLen.toLong() + 8L
        val entries = ArrayList<Entry>(count)
        repeat(count) {
            val nameLen = readU32(input)?.toInt() ?: return null
            if (nameLen < 0 || nameLen > MAX_NAME_BYTES) return null
            val nameBytes = ByteArray(nameLen)
            if (!readFully(input, nameBytes)) return null
            consumed += 4L + nameLen
            if (consumed > MAX_TABLE_BYTES) return null
            val offset = readU32(input) ?: return null
            val size = readU32(input) ?: return null
            consumed += 8L
            if (consumed > MAX_TABLE_BYTES) return null
            // 包内路径可能用反斜杠；统一成 `/`，basename 才取得到。
            val name = String(nameBytes, Charsets.UTF_8).replace('\\', '/')
            entries += Entry(name, offset, size)
        }
        // version 只保留魔数之后的版本号（"PKGM0014" -> "0014"）。
        return Package(magicText.removePrefix(MAGIC).trim(), entries, consumed)
    }

    /**
     * 解出 [pkg] 里的视频条目并落到 [rootDir]，成功返回 [Result]。
     *
     * 只接受视频：`project.json` 的 `type` 是 `scene` / `web`（或入口文件是
     * `scene.json` / `*.html`）时直接判 [ERROR_UNSUPPORTED_TYPE]。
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
        } ?: return Result(null, "", null, error = ERROR_NOT_MPKG)

        if (!rootDir.isDirectory && !rootDir.mkdirs()) {
            AppLog.w(TAG, "cannot create ${rootDir.path}")
            return Result(null, "", null, error = ERROR_IO)
        }

        val project = pkg.entry("project.json")
            ?.let { readEntryBytes(open, pkg, it, MAX_PROJECT_JSON) }
            ?.let { bytes -> parseProjectJson(bytes) }

        // Web 包：本版本不做浏览器引擎烘焙（那套已移除），只显示包里自带的
        // preview.* 静态图。作者导出时一般都会带一张，够当壁纸看。
        if (isWebProject(pkg, project)) {
            extractPreview(open, pkg, project, rootDir, maxEntryBytes, "web")?.let { return it }
            AppLog.w(TAG, "web package has no preview image: file=${project?.file}")
            return Result(null, "", null, error = ERROR_UNSUPPORTED_TYPE)
        }

        // Scene 包：不渲染场景，只把主贴图当静态图导出来。
        if (isSceneProject(pkg, project)) {
            extractSceneStill(open, pkg, project, rootDir, maxEntryBytes)?.let { return it }
            AppLog.w(TAG, "scene still unavailable, fallback to preview")
            return extractPreview(open, pkg, project, rootDir, maxEntryBytes, "scene")
                ?: Result(null, "", null, error = ERROR_UNSUPPORTED_TYPE)
        }

        val main = pickVideoEntry(pkg, project)
            ?: return Result(null, "", null, error = ERROR_NO_MEDIA)
        if (main.size > maxEntryBytes) {
            AppLog.w(TAG, "entry ${main.name} declared ${main.size}B > limit $maxEntryBytes")
            return Result(null, "", null, error = ERROR_TOO_LARGE)
        }

        val target = ArchiveImport.uniqueName(rootDir, main.leaf, HashSet())
        return try {
            val copied = open().use { input ->
                copyEntry(input, pkg, main, target, maxEntryBytes)
            }
            if (copied <= 0) {
                target.delete()
                Result(null, "", null, error = ERROR_IO)
            } else {
                val shown = project?.title?.takeIf { it.isNotBlank() } ?: main.leaf
                val (w, h) = probeVideoSize(target)
                AppLog.d(TAG, "extracted ${main.leaf} (${copied / 1024}KB, ${w}x$h)")
                Result(
                    file = target,
                    name = main.leaf,
                    mediaType = MediaTypes.VIDEO,
                    displayName = shown,
                    width = w,
                    height = h,
                )
            }
        } catch (t: Throwable) {
            target.delete()
            AppLog.w(TAG, "extract failed: ${t.javaClass.simpleName}: ${t.message}")
            Result(null, "", null, error = ERROR_IO)
        }
    }

    /** `project.json` 里我们真正要用的三个字段。 */
    private data class Project(val title: String, val type: String, val file: String)

    private fun parseProjectJson(bytes: ByteArray): Project? {
        if (bytes.isEmpty()) return null
        val map = (Json.parse(String(bytes, Charsets.UTF_8)) as? Map<*, *>) ?: return null
        fun field(key: String): String = (map[key] as? String).orEmpty().trim()
        return Project(
            title = field("title"),
            type = field("type"),
            file = field("file").replace('\\', '/').substringAfterLast('/'),
        )
    }

    /** web 工程（需要浏览器引擎烘焙，不支持）。 */
    private fun isWebProject(pkg: Package, project: Project?): Boolean {
        val type = project?.type?.lowercase().orEmpty()
        if (type == "web") return true
        return project?.file?.lowercase().orEmpty().endsWith(".html")
    }

    /**
     * scene 工程（按静态图导入，不渲染）。
     *
     * 判据（任一成立）：
     *  - `type` 为 `scene` / `application`；
     *  - 入口文件是 `scene.json`；
     *  - 包里带 `scene.json`（没有 project.json 也认）。
     */
    private fun isSceneProject(pkg: Package, project: Project?): Boolean {
        val type = project?.type?.lowercase().orEmpty()
        if (type == "scene" || type == "application") return true
        if (project?.file?.lowercase().orEmpty() == "scene.json") return true
        return pkg.entry("scene.json") != null
    }

    /**
     * scene 包 → 一张静态 PNG（**不渲染场景**）。
     *
     * 做法：读 `scene.json` 的图层表，把每层 `image` 指向的 `.tex` 都找出来，
     * 挑**面积最大**的那张解成 PNG，以 [MediaTypes.IMAGE] 入库。
     *
     * 为什么按面积挑而不是按图层顺序：实测 3 个真包，`objects[0]` 有三张不同含义
     * （Ender 是 0×0 的 `solidlayer` 纯色占位，2B 是角色主体，西瓜冰是背景大图），
     * 只有「面积最大的贴图」在所有包上都是画面主体。
     *
     * 解不出来返回 null，交给调用方退回包内 `preview.*`。
     */
    private fun extractSceneStill(
        open: () -> InputStream,
        pkg: Package,
        project: Project?,
        rootDir: File,
        maxEntryBytes: Long,
    ): Result? {
        val title = project?.title?.takeIf { it.isNotBlank() } ?: "scene"
        val safe = title.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")
            .take(60).ifBlank { "scene" }

        val texEntry = pickLargestTexture(open, pkg) ?: run {
            AppLog.w(TAG, "scene has no usable texture")
            return null
        }
        val bytes = readEntryBytes(open, pkg, texEntry, maxEntryBytes.coerceAtMost(MAX_TEX_BYTES))
            ?: run {
                AppLog.w(TAG, "texture read failed: ${texEntry.name}")
                return null
            }
        val target = ArchiveImport.uniqueName(rootDir, "$safe.png", HashSet())
        val decoded = WeTexImage.decodeToPng(bytes, target)
        if (decoded == null) {
            AppLog.w(TAG, "texture decode failed: ${texEntry.name}")
            return null
        }
        val (file, w, h) = decoded
        AppLog.d(TAG, "scene still ${file.name} ${w}x$h from ${texEntry.leaf}")
        return Result(
            file = file,
            name = file.name,
            mediaType = MediaTypes.IMAGE,
            displayName = title,
            width = w,
            height = h,
        )
    }

    /**
     * 挑 scene 包里画面主体的那张贴图：优先 `scene.json` 图层引用到的、面积最大的 `.tex`。
     *
     * 只按 `scene.json` 的引用找，不扫描包里所有 `.tex` —— 掩膜（`*_mask_*`）、
     * 噪声图这些也在包里，它们不是画面。
     */
    private fun pickLargestTexture(open: () -> InputStream, pkg: Package): Entry? {
        val referenced = materialsInScene(open, pkg)
        val candidates = if (referenced.isNotEmpty()) {
            pkg.entries.filter { e ->
                e.name.lowercase().endsWith(".tex") &&
                    referenced.any { it == e.leaf.substringBeforeLast('.').lowercase() }
            }
        } else {
            pkg.entries.filter {
                it.name.lowercase().endsWith(".tex") && !it.name.lowercase().contains("mask")
            }
        }
        if (candidates.isEmpty()) return null
        return candidates.maxByOrNull { e ->
            val head = readEntryBytes(open, pkg, e, 512) ?: return@maxByOrNull 0L
            texPixelCount(head)
        }
    }

    /** `scene.json` 里所有图层引用到的材质名（小写、不含扩展名）。 */
    private fun materialsInScene(open: () -> InputStream, pkg: Package): Set<String> {
        val entry = pkg.entry("scene.json") ?: return emptySet()
        val bytes = readEntryBytes(open, pkg, entry, MAX_SCENE_JSON) ?: return emptySet()
        val map = Json.parse(String(bytes, Charsets.UTF_8)) as? Map<*, *> ?: return emptySet()
        val objects = map["objects"] as? List<*> ?: return emptySet()
        val out = HashSet<String>(objects.size)
        for (o in objects) {
            val img = ((o as? Map<*, *>)?.get("image") as? String) ?: continue
            out += img.replace('\\', '/').substringAfterLast('/').substringBeforeLast('.').lowercase()
        }
        return out
    }

    /** 从 `.tex` 头部读宽高，返回像素数；读不出返回 0。 */
    private fun texPixelCount(head: ByteArray): Long {
        if (head.size < 79) return 0L
        fun u32(off: Int): Int =
            (head[off].toInt() and 0xFF) or
                ((head[off + 1].toInt() and 0xFF) shl 8) or
                ((head[off + 2].toInt() and 0xFF) shl 16) or
                ((head[off + 3].toInt() and 0xFF) shl 24)
        fun u32u(off: Int): Long = u32(off).toLong() and 0xFFFFFFFFL
        val w = u32u(71)
        val h = u32u(75)
        if (w <= 0L || h <= 0L || w > 1 shl 16 || h > 1 shl 16) return 0L
        return w * h
    }

    /**
     * 退回包里自带的 `preview.*`（WE 作者导出的官方预览）。
     *
     * 只在贴图解码失败时走这条路：1024 级别的图总比什么都没有强，但绝不用它
     * 顶替能解出来的原始贴图（原始贴图是 1920~4096 宽）。
     */
    private fun extractPreview(
        open: () -> InputStream,
        pkg: Package,
        project: Project?,
        rootDir: File,
        maxEntryBytes: Long,
        fallbackTitle: String,
    ): Result? {
        val entry = PREVIEW_ENTRIES.firstNotNullOfOrNull { pkg.entry(it) } ?: return null
        if (entry.size > MAX_PREVIEW_BYTES) return null
        val title = project?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle
        val safe = title.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")
            .take(60).ifBlank { fallbackTitle }
        val target = ArchiveImport.uniqueName(rootDir, "$safe-${entry.leaf}", HashSet())
        return try {
            val copied = open().use { input -> copyEntry(input, pkg, entry, target, maxEntryBytes) }
            if (copied <= 0) {
                target.delete()
                null
            } else {
                // 宽高必须带上：BitmapUtils.quarterTurnFor() 在宽高 <= 0 时直接返回 null，
                // 尺寸为 0 的条目永远不会自动旋转适配。
                val (w, h) = probeImageSize(target)
                AppLog.d(TAG, "$fallbackTitle preview ${target.name} (${copied / 1024}KB ${w}x$h)")
                Result(
                    file = target,
                    name = target.name,
                    // 统一按 IMAGE 入库：web / scene 包在这条路上拿到的只是作者导出的
                    // 预览图，当成静态壁纸用；GIF 预览也按 IMAGE，避免整屏动画。
                    mediaType = MediaTypes.IMAGE,
                    displayName = title,
                    width = w,
                    height = h,
                )
            }
        } catch (t: Throwable) {
            target.delete()
            null
        }
    }

    /**
     * 挑要解出来的视频条目。
     *
     * 顺序：`project.json` 的 `file`（作者指定）→ 体积最大的视频条目。
     * 只看视频扩展名：图片（含 preview.jpg / preview.gif）一律不当主媒体，
     * 因为本版本只支持视频包。
     */
    private fun pickVideoEntry(pkg: Package, project: Project?): Entry? {
        val declared = project?.file?.takeIf { isVideoName(it) }?.let { pkg.entry(it) }
        if (declared != null) return declared
        return pkg.entries
            .filter { isVideoName(it.name) }
            .maxByOrNull { it.size }
    }

    private fun isVideoName(name: String): Boolean =
        MediaTypes.supportedExtensions.contains(name.substringAfterLast('.', "").lowercase()) &&
            MediaTypes.fromName(name) == MediaTypes.VIDEO

    /**
     * 读图片宽高（只解文件头，不分配像素）。GIF 也能读出画布尺寸。
     *
     * 供 web 工程 zip 的预览图复用 —— 那边拿到的只是落盘的图片文件，
     * 尺寸探测逻辑与这里完全一样，不必再写一份。
     */
    @JvmStatic
    fun probeImageSizePublic(file: File): Pair<Int, Int> = probeImageSize(file)

    /** 读图片宽高（只解文件头，不分配像素）。GIF 也能读出画布尺寸。 */
    private fun probeImageSize(file: File): Pair<Int, Int> = try {
        val opt = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, opt)
        if (opt.outWidth > 0 && opt.outHeight > 0) {
            opt.outWidth to opt.outHeight
        } else {
            // BitmapFactory 读不了 GIF 的首帧尺寸时退回 MediaMetadataRetriever。
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(file.absolutePath)
                val w = r.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,
                )?.toIntOrNull() ?: 0
                val h = r.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT,
                )?.toIntOrNull() ?: 0
                w to h
            } finally {
                r.release()
            }
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "probe image size failed: ${t.javaClass.simpleName}: ${t.message}")
        0 to 0
    }

    /** 读视频宽高（不解码整帧）。 */
    private fun probeVideoSize(file: File): Pair<Int, Int> = try {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            val w = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val h = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            w to h
        } finally {
            r.release()
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "probe size failed: ${t.javaClass.simpleName}: ${t.message}")
        0 to 0
    }

    /**
     * 按条目读原始字节（带上限）。
     *
     * 通用工具：按条目表读 project.json、`.tex` 等原始内容，逻辑一致，不必各写一份。
     */
    internal fun readEntryBytesPublic(
        open: () -> InputStream,
        pkg: Package,
        entry: Entry,
        limit: Long,
    ): ByteArray? = readEntryBytes(open, pkg, entry, limit)

    private fun readEntryBytes(
        open: () -> InputStream,
        pkg: Package,
        entry: Entry,
        limit: Long,
    ): ByteArray? {
        if (entry.size <= 0 || entry.size > limit) return null
        // 只读 min(条目大小, limit)：挑贴图时只需要前 512 字节读表头，
        // 整条读进来会把一张 23 MB 的 .tex 全塞进内存（还只为了读宽高）。
        val want = minOf(entry.size, limit).toInt()
        if (want <= 0) return null
        return try {
            open().use { input ->
                if (!skipFully(input, pkg.payloadBase + entry.offset)) return null
                val out = ByteArray(want)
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

    /**
     * 读一个 u32。**小端序**（低字节在前）—— 这是拿真实样本逐字节核对出来的：
     * 包头的 magicLen 是 `08 00 00 00`，按大端读会得到 134,217,728 直接判非法。
     */
    private fun readU32(input: InputStream): Long? {
        val b = ByteArray(4)
        if (!readFully(input, b)) return null
        return (b[0].toLong() and 0xFF) or
            ((b[1].toLong() and 0xFF) shl 8) or
            ((b[2].toLong() and 0xFF) shl 16) or
            ((b[3].toLong() and 0xFF) shl 24)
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
