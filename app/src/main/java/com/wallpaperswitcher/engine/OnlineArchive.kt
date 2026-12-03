package com.wallpaperswitcher.engine

import android.content.Context
import com.wallpaperswitcher.data.OnlineSource
import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * 网盘（WebDAV / SMB）里的**压缩包**：列条目、按需取出单个条目。
 *
 * 设计要点（见 [RemoteZip]）：
 *  - 浏览不解压、不整包下载：读尾部 EOCD + 中央目录就够，几百 MB 的合集包也是秒开；
 *  - 添加进分组时只取"勾中的那几个条目"，逐个写盘，不会把整包摊开；
 *  - 只支持 zip 系（`.zip` / `.cbz`）。7z/rar 需要额外解码库，这里返回
 *    "不支持"让界面提示，而不是下载下来再失败。
 */
object OnlineArchive {

    private const val TAG = "OnlineArchive"

    /**
     * 所有 Range 请求串行化。
     *
     * 真机日志：两个缩略图同时加载，服务端立刻回 `http:404` / `http:503`。
     * 这类网盘的 WebDAV 明显按"并发数"限流（不是按流量），串行之后同样的请求
     * 全部成功。代价是慢一点，但总比全部失败强。
     */
    private val RANGE_PERMITS = java.util.concurrent.Semaphore(2)

    /**
     * 中央目录缓存（按包路径，LRU 4 个）。
     *
     * 缩略图是"一张一次读取"，每张都重新读 EOCD + 中央目录会发出 3 倍请求，
     * 63 张图就是 189 次，网盘必然限流。缓存住目录后，每张只剩 1 次数据请求。
     */
    private val entriesCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, List<RemoteZipEntry>>(4, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, List<RemoteZipEntry>>?,
            ): Boolean = size > 4
        }
    )

    private fun remoteEntries(
        range: ByteRangeSource,
        key: String,
    ): List<RemoteZipEntry> {
        entriesCache[key]?.let { return it }
        val list = RemoteZip.entries(range)
        entriesCache[key] = list
        return list
    }

    /** 单个条目解压后的上限：超过就跳过（防压缩炸弹 / 误点超大视频）。 */
    private const val MAX_ENTRY_BYTES = 512L * 1024 * 1024

    /** 整包下载回落路径的上限（服务端不支持 Range 时才会用到）。 */
    private const val MAX_FULL_DOWNLOAD = 4L * 1024 * 1024 * 1024

    /** 能真正打开的压缩包后缀。 */
    private val supportedExtensions = setOf("zip", "cbz")

    /** 只用来决定"要不要在列表里显示 + 点开提示不支持"的后缀。 */
    private val knownArchiveExtensions = setOf("zip", "cbz", "7z", "rar", "tar", "gz", "xz", "zst")

    private fun extensionOf(name: String): String =
        name.substringAfterLast('.', "").lowercase()

    /** 这个文件名是不是能打开的压缩包（zip/cbz）。 */
    fun isSupported(name: String): Boolean = extensionOf(name) in supportedExtensions

    /** 这个文件名看起来是压缩包（含暂不支持的 7z/rar，用于列表里显示）。 */
    fun looksLikeArchive(name: String): Boolean = extensionOf(name) in knownArchiveExtensions

    /**
     * 列出压缩包里的可显示条目。
     *
     * 过滤规则与本地导入（[ArchiveImport]）保持一致：`__MACOSX/`、`.DS_Store`、
     * 隐藏名、非媒体后缀、目录条目、加密条目一律不返回。
     */
    suspend fun listEntries(
        context: Context,
        source: OnlineSource,
        password: String,
        archive: OnlineBrowser.Entry,
    ): List<OnlineBrowser.Entry> = withContext(Dispatchers.IO) {
        if (!isSupported(archive.displayName)) {
            throw OnlineFetcher.FetchException("unsupported_archive")
        }
        val startedAt = System.currentTimeMillis()
        val range = openSource(context, source, password, archive)
        try {
            val entries = remoteEntries(range, archive.path)
            val out = ArrayList<OnlineBrowser.Entry>(entries.size / 4 + 1)
            // 过滤计数：包里明明有几百个条目却"没有可用的图片和视频"时，
            // 这组数字 + 头几条原始名字就是唯一能定位原因的证据。
            var declaredEncrypted = 0
            var junk = 0
            var unsupported = 0
            var unknownSize = 0
            for (entry in entries) {
                // 注意：**不按 flags 的加密位丢弃**。真机日志里这批包的条目是
                // flags=9（bit0 加密 + bit3 数据描述符），但数据其实是明文 deflate，
                // 连目录条目都是 flags=0 —— 按 bit0 一刀切就会把整包图片全丢掉，
                // 界面显示"没有可显示的图片或视频"。能不能解开留到 read() 再看。
                if (entry.isEncrypted) declaredEncrypted++
                if (ArchiveImport.isJunkEntry(entry.path)) {
                    junk++
                    continue
                }
                if (!MediaTypes.isSupportedName(entry.leaf)) {
                    unsupported++
                    continue
                }
                // 大小只用来展示：Zip64 包的中央目录可能写 0xFFFFFFFF，
                // 不能因为读不出真实大小就把条目丢掉。
                val displaySize = if (entry.size in 0 until MAX_ENTRY_BYTES) entry.size else 0L
                if (displaySize == 0L && entry.size > 0L) unknownSize++
                out.add(
                    OnlineBrowser.Entry(
                        // 身份用**包内完整路径**，不是文件名：这批包内部有多个
                        // 子目录、每个目录的文件名都从 (1) 起（"(99).jpg" 出现好几次）。
                        // 用文件名当键会得到两条相同的 path，LazyGrid 的 key 冲突
                        // 直接把整个页面崩掉（dropbox: "Key ... was already used"）。
                        name = entry.path,
                        displayName = entry.leaf,
                        path = "${archive.path}#${entry.path}",
                        isDir = false,
                        size = displaySize,
                        modifiedMs = archive.modifiedMs,
                        mediaType = MediaTypes.fromName(entry.leaf),
                        url = null,
                        archivePath = archive.path,
                        encrypted = entry.isEncrypted,
                    )
                )
            }
            AppLog.d(
                TAG,
                "archive list: ${archive.displayName} entries=${entries.size} media=${out.size} " +
                    "declaredEncrypted=$declaredEncrypted junk=$junk unsupported=$unsupported " +
                    "unknownSize=$unknownSize elapsed=${System.currentTimeMillis() - startedAt}ms"
            )
            // 列表出来了：立刻在后台把整包拉下来（用户这会儿正在输密码）。
            prefetchWhole(context, source, password, archive)
            if (out.isEmpty() && entries.isNotEmpty()) {
                val sample = entries.take(3).joinToString(" | ") { e ->
                    "${com.wallpaperswitcher.util.LogText.short(e.name)} " +
                        "flags=${e.flags} method=${e.method} size=${e.size}"
                }
                AppLog.w(
                    TAG,
                    "archive list is empty for ${archive.displayName}: total=${entries.size} " +
                        "declaredEncrypted=$declaredEncrypted junk=$junk " +
                        "unsupported=$unsupported sample=[$sample]"
                )
                // 给用户一个明确的原因，而不是让人以为"包里什么都没有"。
                throw OnlineFetcher.FetchException(
                    if (junk + unsupported == entries.size) "archive_no_media"
                    else "archive_empty"
                )
            }
            out
        } finally {
            range.close()
        }
    }

    /**
     * 把 [wanted] 里的条目解出来写到 [destRoot]，返回写盘成功的文件。
     *
     * @param wanted 包内条目名（[OnlineBrowser.Entry.name]）
     * @param onProgress (已完成, 总数, 当前条目名)
     */
    suspend fun extract(
        context: Context,
        source: OnlineSource,
        password: String,
        archive: OnlineBrowser.Entry,
        wanted: List<String>,
        destRoot: File,
        /** 压缩包密码（ZipCrypto）。包没加密时忽略；加密包必须给。 */
        archivePassword: String? = null,
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ): List<ExtractedFile> = withContext(Dispatchers.IO) {
        if (wanted.isEmpty()) return@withContext emptyList()
        if (!destRoot.isDirectory && !destRoot.mkdirs()) {
            AppLog.w(TAG, "cannot create ${destRoot.path}")
            return@withContext emptyList()
        }
        val range = openSource(context, source, password, archive)
        val written = ArrayList<ExtractedFile>(wanted.size)
        try {
            val entries = remoteEntries(range, archive.path)
            // 按**包内完整路径**查表：同一个包里可以有多个同名叶子
            // （不同目录下的 (99).jpg），按 leaf 查会解错条目。
            val byPath = HashMap<String, RemoteZipEntry>(entries.size)
            for (entry in entries) byPath[entry.path] = entry
            val used = HashSet<String>(wanted.size * 2)
            wanted.forEachIndexed { index, name ->
                onProgress(index, wanted.size, name)
                val entry = byPath[name] ?: return@forEachIndexed
                try {
                    val bytes = RemoteZip.read(
                        range, entry, MAX_ENTRY_BYTES, archivePassword
                    )
                    if (bytes.isEmpty()) return@forEachIndexed
                    val target = ArchiveImport.uniqueName(
                        destRoot, entry.leaf,
                        used.also { if (it.isEmpty()) it.addAll(existingNames(destRoot)) },
                    )
                    target.outputStream().use { it.write(bytes) }
                    written.add(
                        ExtractedFile(
                            file = target,
                            mediaType = MediaTypes.fromName(entry.leaf),
                            name = entry.leaf,
                        )
                    )
                } catch (t: Throwable) {
                    AppLog.w(
                        TAG,
                        "extract ${entry.leaf} failed: ${t.javaClass.simpleName}: ${t.message} " +
                            "(method=${entry.method} flags=${entry.flags} " +
                            "size=${entry.size} comp=${entry.compressedSize} off=${entry.localHeaderOffset})"
                    )
                }
            }
            onProgress(wanted.size, wanted.size, "")
        } finally {
            range.close()
        }
        AppLog.d(TAG, "archive extract: ${archive.displayName} ok=${written.size}/${wanted.size}")
        written
    }

    /**
     * 校验压缩包密码（只看 12 字节加密头，不读图）。
     *
     * 包没加密时直接返回 true（没有密码可言）。
     */
    suspend fun verifyPassword(
        context: Context,
        source: OnlineSource,
        password: String,
        archive: OnlineBrowser.Entry,
        archivePassword: String,
    ): Boolean = withContext(Dispatchers.IO) {
        if (archivePassword.isEmpty()) return@withContext false
        val range = openSource(context, source, password, archive)
        try {
            val entries = remoteEntries(range, archive.path)
            val first = entries.firstOrNull { it.isEncrypted } ?: return@withContext true
            val header = RemoteZip.readEncryptedHeader(range, first)
            ZipCrypto.verifyPassword(header, archivePassword, first.crc, first.modTime)
        } catch (t: Throwable) {
            AppLog.w(TAG, "verifyPassword failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        } finally {
            range.close()
        }
    }

    /**
     * 把包内单个条目解出来落成缓存文件（查看器用）。
     *
     * 放在 `cacheDir/archive_preview/`：查看完就能被系统清掉，不会像入库那样占
     * `files/archives/`。同一个条目重复查看直接命中文件。
     */
    suspend fun entryFile(
        context: Context,
        source: OnlineSource,
        password: String,
        archive: OnlineBrowser.Entry,
        entryName: String,
        archivePassword: String?,
    ): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "archive_preview")
        if (!dir.isDirectory) dir.mkdirs()
        val key = Integer.toHexString("${archive.path}|$entryName".hashCode())
        val safeName = entryName.replace(Regex("[^\\w.\\-]"), "_").takeLast(60)
        val out = File(dir, "${key}_$safeName")
        if (out.exists() && out.length() > 0L) return@withContext out
        val range = openSource(context, source, password, archive)
        try {
            val entries = remoteEntries(range, archive.path)
            val entry = entries.firstOrNull { it.path == entryName } ?: return@withContext null
            val bytes = RemoteZip.read(range, entry, MAX_ENTRY_BYTES, archivePassword)
            if (bytes.isEmpty()) return@withContext null
            out.outputStream().use { it.write(bytes) }
            out
        } catch (t: Throwable) {
            AppLog.w(TAG, "entryFile $entryName failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            range.close()
        }
    }

    /**
     * 包内条目的缩略图（网格/列表用）。
     *
     * 每条都要把整条数据解出来（zip 里是压缩流，没有"只读一半"的办法），所以
     * 结果落盘缓存：`cacheDir/archive_thumbs/<hash>.jpg`，同一张只算一次。
     */
    suspend fun thumbnail(
        context: Context,
        source: OnlineSource,
        password: String,
        archive: OnlineBrowser.Entry,
        entryName: String,
        archivePassword: String?,
        maxPx: Int = 512,
    ): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "archive_thumbs")
        if (!dir.isDirectory) dir.mkdirs()
        val key = Integer.toHexString("${archive.path}|$entryName|$maxPx".hashCode())
        val out = File(dir, "$key.jpg")
        if (out.exists() && out.length() > 0L) return@withContext out
        val range = openSource(context, source, password, archive)
        try {
            val entries = remoteEntries(range, archive.path)
            val entry = entries.firstOrNull { it.path == entryName } ?: return@withContext null
            val bytes = RemoteZip.read(range, entry, MAX_ENTRY_BYTES, archivePassword)
            if (bytes.isEmpty()) return@withContext null
            val bounds = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (
                bounds.outWidth / (sample * 2) >= maxPx &&
                bounds.outHeight / (sample * 2) >= maxPx
            ) {
                sample *= 2
            }
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
            }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: return@withContext null
            val tmp = File(dir, "$key.tmp")
            tmp.outputStream().use { stream ->
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, stream)
            }
            bmp.recycle()
            if (!tmp.renameTo(out)) {
                tmp.delete()
                return@withContext null
            }
            out
        } catch (t: Throwable) {
            AppLog.w(TAG, "thumbnail $entryName failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            range.close()
        }
    }

    /** 解出来的文件。 */
    data class ExtractedFile(val file: File, val mediaType: String, val name: String)

    private fun existingNames(dir: File): List<String> =
        try {
            dir.list()?.toList().orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }

    // ------------------------------------------------------------------
    // 远程随机读：WebDAV 走 HTTP Range，SMB 走 seek；都不行就整包下载回落。
    // ------------------------------------------------------------------

    private fun openSource(
        context: Context,
        source: OnlineSource,
        password: String,
        archive: OnlineBrowser.Entry,
    ): ByteRangeSource {
        val url = archive.url
            ?: throw OnlineFetcher.FetchException("no_url")
        if (SmbClient.isSmb(url)) {
            return SmbRangeSource(url, source.username, password)
        }
        val headers = OnlineSourceRules.basicAuthHeader(source.username, password)
            ?.let { mapOf("Authorization" to it) }
            ?: emptyMap()
        // 之前已经整包下载过：直接本地读。
        // 否则每次缩略图/查看都要先失败 3 次 Range（带退避 2.4s）才回退，
        // 63 张图就是两分半的纯等待。
        val cachedFile = cacheFile(context, archive)
        if (cachedFile.exists() && cachedFile.length() > 0L) {
            return FileRangeSource(cachedFile)
        }
        val http = HttpRangeSource(url, headers, knownLength = archive.size)
        if (http.supportsRange()) {
            // 再加一层保险：连续读到错误数据/非 206 时，把整包下载到缓存一次，
            // 之后所有条目都从本地文件读。网盘限流时这是唯一能出结果的路。
            return DegradableRangeSource(http) {
                AppLog.w(TAG, "range unreliable for ${archive.displayName}; downloading whole archive once")
                FileRangeSource(downloadToCache(context, url, headers, archive))
            }
        }
        // 服务端不支持 Range（回 200）：整包下到缓存再按本地文件读。
        // 这是慢路径，只在前者不可用时走一次，之后命中缓存。
        http.close()
        val cached = downloadToCache(context, url, headers, archive)
        return FileRangeSource(cached)
    }

    /** HTTP Range 读：`Range: bytes=start-end`，必须拿到 206 才算支持。 */
    private class HttpRangeSource(
        private val url: String,
        private val headers: Map<String, String>,
        /** 列表阶段 PROPFIND 已经给过文件大小，就不必再发一次探测请求。 */
        knownLength: Long = -1L,
    ) : ByteRangeSource {

        private var total = if (knownLength > 0L) knownLength else -1L

        fun supportsRange(): Boolean {
            // 已知长度 = 目录列表里的 Content-Length，服务端支持 Range 才给得出。
            // 万一实际不支持，readAt 会失败并由 DegradableRangeSource 兜底。
            if (total > 0) return true
            return try {
                val request = Request.Builder().url(url).get()
                    .header("Range", "bytes=0-0")
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .build()
                OnlineFetcher.webDavHttpClient().newCall(request).execute().use { response ->
                    if (response.code != 206) return false
                    val contentRange = response.header("Content-Range").orEmpty()
                    // 形如 "bytes 0-0/1234567"
                    val slash = contentRange.substringAfterLast('/', "")
                    total = slash.trim().toLongOrNull() ?: -1L
                    total > 0L
                }
            } catch (t: Throwable) {
                AppLog.w(TAG, "range probe failed: ${t.javaClass.simpleName}")
                false
            }
        }

        override val length: Long get() = total

        override fun readAt(offset: Long, count: Int): ByteArray {
            if (count <= 0) return ByteArray(0)
            // 网盘对密集 Range 请求会限流（实测一个 63 张图的包要发 100+ 次），
            // 偶发一次 200/416 不该让整个条目失败：重试 3 次再往上抛。
            var last: Throwable? = null
            for (attempt in 1..3) {
                try {
                    // 并发 2：实测 6~8 个并发才会 404/503，2 个既不打满限流，
                    // 又比全串行快一倍（缩略图是这里的主要调用方）。
                    RANGE_PERMITS.acquire()
                    try {
                        return readOnce(offset, count)
                    } finally {
                        RANGE_PERMITS.release()
                    }
                } catch (t: Throwable) {
                    last = t
                    if (attempt < 3) {
                        // 退避要够长：服务端的限流窗口是按秒计的，150ms 撞不出去。
                        try {
                            Thread.sleep(800L * attempt)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
            }
            throw last ?: OnlineFetcher.FetchException("range_failed")
        }

        private fun readOnce(offset: Long, count: Int): ByteArray {
            val end = offset + count - 1
            val request = Request.Builder().url(url).get()
                .header("Range", "bytes=$offset-$end")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            return OnlineFetcher.webDavHttpClient().newCall(request).execute().use { response ->
                if (response.code != 206) {
                    // 带上状态码：416 = 偏移算错，200 = 服务端忽略了 Range，
                    // 429/503 = 限流，三种完全不同的处理方式。
                    throw OnlineFetcher.FetchException("range_http_${response.code}")
                }
                val body = response.body ?: return ByteArray(0)
                val bytes = body.bytes()
                if (bytes.size > count) bytes.copyOf(count) else bytes
            }
        }
    }

    /**
     * 先走远程 Range，连续失败就降级到"整包下载 + 本地随机读"。
     *
     * 触发条件故意设得宽（一次失败就降级）：一个 63 张图的包要发 100+ 次 Range
     * 请求，网盘限流时前半段能过、后半段全 416/200，逐条重试只是把失败拖长。
     */
    private class DegradableRangeSource(
        private val remote: ByteRangeSource,
        private val fallback: () -> ByteRangeSource,
    ) : ByteRangeSource {

        private var local: ByteRangeSource? = null
        /** 连续失败次数：单次失败只重试，连续 3 次才认为 Range 这条路不可用。 */
        private var failures = 0

        override val length: Long
            get() = local?.length ?: remote.length

        override fun readAt(offset: Long, count: Int): ByteArray {
            local?.let { return it.readAt(offset, count) }
            return try {
                remote.readAt(offset, count).also { failures = 0 }
            } catch (t: Throwable) {
                failures++
                AppLog.w(
                    TAG,
                    "range read failed at $offset (+$count) " +
                        "[${failures}/3]: ${t.javaClass.simpleName}: ${t.message}"
                )
                if (failures < 3) throw t
                AppLog.w(TAG, "range unreliable — switching to whole-file mode")
                val file = fallback()
                local = file
                failures = 0
                file.readAt(offset, count)
            }
        }

        override fun close() {
            local?.close()
            remote.close()
        }
    }

    /** SMB 随机读：jcifs 的 `SmbRandomAccessFile` + seek。 */
    private class SmbRangeSource(
        private val url: String,
        private val user: String,
        private val password: String,
    ) : ByteRangeSource {

        private val handle: jcifs.smb.SmbRandomAccessFile by lazy {
            val context = SmbClient.cifsContext(user, password)
            jcifs.smb.SmbRandomAccessFile(jcifs.smb.SmbFile(url, context), "r")
        }

        override val length: Long
            get() = try {
                handle.length()
            } catch (t: Throwable) {
                throw OnlineFetcher.FetchException("smb_length")
            }

        override fun readAt(offset: Long, count: Int): ByteArray {
            if (count <= 0) return ByteArray(0)
            synchronized(handle) {
                handle.seek(offset)
                val out = ByteArray(count)
                var filled = 0
                while (filled < count) {
                    val n = handle.read(out, filled, count - filled)
                    if (n <= 0) break
                    filled += n
                }
                return if (filled == count) out else out.copyOf(filled)
            }
        }

        override fun close() {
            runCatching { handle.close() }
        }
    }

    /** 整包下载到缓存（仅在服务端不支持 Range 时使用）。 */
    /** 正在后台预取整包的路径（避免重复下载）。 */
    private val prefetching = java.util.Collections.synchronizedSet(HashSet<String>())

    /** 超过这个大小就不预取了：几百 MB 的下载会把带宽占满。 */
    private const val PREFETCH_MAX_BYTES = 800L * 1024 * 1024

    /**
     * 后台把整个包下载到缓存。
     *
     * 为什么值得：一个 63 张图的包光缩略图就要发 63 次 Range 请求（每次 6MB、
     * 每次 1~3 秒），而整包一次顺序下载完，之后所有缩略图/查看/添加都变成
     * 本地随机读。用户输密码、看第一屏的时间正好用来下载。
     *
     * 只对小包做（≤800MB），且和缩略图请求互不阻塞（走独立的 OkHttp 连接）。
     */
    fun prefetchWhole(
        context: Context,
        source: OnlineSource,
        password: String,
        archive: OnlineBrowser.Entry,
    ) {
        val url = archive.url ?: return
        if (archive.size <= 0L || archive.size > PREFETCH_MAX_BYTES) return
        // 计费网络（移动数据）不预取：几百 MB 不能偷偷花用户的流量。
        if (isMetered(context)) {
            AppLog.d(TAG, "skip prefetch on metered network: ${archive.displayName}")
            return
        }
        val cached = cacheFile(context, archive)
        if (cached.exists() && cached.length() > 0L) return
        if (!prefetching.add(archive.path)) return
        val headers = OnlineSourceRules.basicAuthHeader(source.username, password)
            ?.let { mapOf("Authorization" to it) }
            ?: emptyMap()
        Thread({
            try {
                if (SmbClient.isSmb(url)) {
                    // 先写 .part：openSource 会把"目标文件已存在"当成完整缓存，
                    // 半截文件会让它解析失败。
                    val part = File(cached.parentFile, cached.name + ".part")
                    SmbClient.download(
                        url, source.username, password, part, PREFETCH_MAX_BYTES
                    )
                    if (!part.renameTo(cached)) {
                        part.delete()
                        throw OnlineFetcher.FetchException("cache_write")
                    }
                } else {
                    downloadToCache(context, url, headers, archive)
                }
                AppLog.d(TAG, "prefetch done: ${archive.displayName}")
            } catch (t: Throwable) {
                AppLog.w(TAG, "prefetch failed: ${archive.displayName} ${t.message}")
            } finally {
                prefetching.remove(archive.path)
            }
        }, "ArchivePrefetch").apply { isDaemon = true }.start()
    }

    private fun isMetered(context: Context): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager
        cm?.isActiveNetworkMetered ?: true
    } catch (_: Throwable) {
        true
    }

    /** 整包缓存文件（按 包路径+大小 命名）。 */
    private fun cacheFile(context: Context, archive: OnlineBrowser.Entry): File {
        val dir = File(context.cacheDir, "archive_fallback")
        if (!dir.isDirectory) dir.mkdirs()
        val name = Integer.toHexString("${archive.path}|${archive.size}".hashCode()) + ".zip"
        return File(dir, name)
    }

    private fun downloadToCache(
        context: Context,
        url: String,
        headers: Map<String, String>,
        archive: OnlineBrowser.Entry,
    ): File {
        val target = cacheFile(context, archive)
        if (target.exists() && target.length() > 0L) return target
        val startedAt = System.currentTimeMillis()
        AppLog.d(TAG, "downloading whole archive: ${archive.displayName} (${archive.size} bytes)")
        val tmp = File(target.parentFile, target.name + ".part")
        val request = Request.Builder().url(url).get()
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        OnlineFetcher.webDavHttpClient().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw OnlineFetcher.FetchException("http:${response.code}")
            val body = response.body ?: throw OnlineFetcher.FetchException("empty_body")
            val declared = body.contentLength()
            if (declared > MAX_FULL_DOWNLOAD) throw OnlineFetcher.FetchException("too_large")
            RandomAccessFile(tmp, "rw").use { raf ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        done += read
                        if (done > MAX_FULL_DOWNLOAD) throw OnlineFetcher.FetchException("too_large")
                        raf.write(buffer, 0, read)
                    }
                }
            }
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw OnlineFetcher.FetchException("cache_write")
        }
        AppLog.d(
            TAG,
            "archive cached: ${archive.displayName} ${target.length()} bytes in " +
                "${System.currentTimeMillis() - startedAt}ms"
        )
        return target
    }
}
