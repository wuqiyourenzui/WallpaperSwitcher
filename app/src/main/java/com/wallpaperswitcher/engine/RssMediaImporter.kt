package com.wallpaperswitcher.engine

import android.content.Context
import android.graphics.BitmapFactory
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.AppDatabase
import com.wallpaperswitcher.data.RssSource
import com.wallpaperswitcher.data.WallpaperGroup
import com.wallpaperswitcher.data.WallpaperImage
import com.wallpaperswitcher.ui.AppLocale
import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 订阅文章图片 → 壁纸分组: downloads the images the user ticked in the reader
 * and inserts them as normal media rows, so they take part in the wallpaper
 * rotation exactly like imported photos.
 *
 * Files stay app-private (`files/rss/<sourceId>/`), are validated with a bounds
 * decode and de-duplicated by content hash + URI.
 */
object RssMediaImporter {

    private const val TAG = "RssMediaImporter"
    /** 图片上限 100MB（与 WebDAV 一致）；视频不受这个常量约束（见 MAX_VIDEO_BYTES）。 */
    private const val MAX_BYTES = 100L * 1024 * 1024
    /** 订阅视频上限：300MB（用户要求"取消视频下载上限"后取的工程上限）。 */
    private const val MAX_VIDEO_BYTES = 300L * 1024 * 1024
    private const val USER_AGENT = RssHttp.USER_AGENT
    private const val AUTO_GROUP_FALLBACK = "在线壁纸"
    /**
     * Parallel image downloads. Each job now also validates + publishes (SAF
     * copy) its own file, so the per-file work that used to run serially after
     * the whole batch overlaps other downloads instead of queueing behind them.
     */
    private const val DOWNLOAD_PARALLELISM = 6
    /** 落盘到用户选的 SAF 目录时的块大小：每次 write 都是一次 binder 调用。 */
    private const val SAF_COPY_BUFFER_BYTES = 1024 * 1024
    /**
     * Ceiling for the body copy of one download attempt. The socket read
     * timeout (120s) only fires when a read returns nothing; a trickle resets
     * it byte by byte. Partial temp bytes survive a timeout + resume, so the
     * retry continues instead of restarting.
     */
    private const val BODY_COPY_TIMEOUT_MS = 5 * 60 * 1000L
    /** 视频单次尝试的上限：比图片宽得多（见 download() 里的注释）。 */
    private const val VIDEO_BODY_COPY_TIMEOUT_MS = 30 * 60 * 1000L

    /**
     * Same client as the rest of the subscription traffic: shared connection
     * pool (keep-alive reuse across the whole import) and Legado-compatible TLS.
     */
    private val client: OkHttpClient get() = RssHttp.client

    /**
     * Downloads go through a dedicated HTTP/1.1 client: several media CDNs
     * answer HTTP/2 with a stream reset / "unexpected end of stream", which
     * OkHttp surfaces as a ProtocolException (`download failed: ProtocolException`
     * in the logs) and the file never lands.
     */
    private val downloadClient: OkHttpClient by lazy {
        RssHttp.client.newBuilder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            // Media files are large and several CDNs throttle hard: give them a
            // long read window and no total-call cap (the old 60s callTimeout
            // aborted HLS segment downloads with InterruptedIOException).
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * [blocked] is a machine-readable policy reason ("wifi" / "limit") when the
     * download never started; null means it ran normally.
     */
    data class Report(val added: Int, val failed: Int, val blocked: String? = null)

    suspend fun importImages(
        context: Context,
        source: RssSource?,
        urls: List<String>,
        groupId: Long,
        extraHeaders: Map<String, String> = emptyMap(),
        /** 每完成一张回调 (已完成, 总数)：用于在 WebDAV 页顶部显示后台进度。 */
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        /**
         * 下载**过程中的字节进度**：(url, 已下载字节, 总字节)。
         *
         * [onProgress] 只在"一项下完"时回调，所以单条视频（几十 MB、要下几十秒到几分钟）
         * 在整段下载里一次进度都不会报 —— 分组详情页那条进度条因此完全不出现，下完才闪一下。
         * 这条回调每 ~200ms 报一次，[total] 为 0 表示服务端没给 Content-Length（HLS 分片合成
         * 也属于这种），调用方应该退化成"已下载 X MB"。
         */
        onBytes: (url: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): Report = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) return@withContext Report(0, 0)
        // 订阅下载策略 (仅 Wi-Fi / 每日上限): refuse BEFORE any network traffic.
        val policy = RssDownloadPolicy.check(context)
        if (!policy.allowed) {
            AppLog.d(TAG, "import blocked by download policy: ${policy.reason}")
            return@withContext Report(
                added = 0,
                failed = urls.size,
                blocked = when (policy.reason) {
                    RssDownloadPolicy.Reason.WIFI_ONLY -> "wifi"
                    RssDownloadPolicy.Reason.DAILY_LIMIT -> "limit"
                    RssDownloadPolicy.Reason.OK -> null
                },
            )
        }
        AppLog.d(
            TAG,
            "import start: ${urls.size} url(s) -> group $groupId " +
                urls.take(3).joinToString(" | ") { it.take(110) },
        )
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val db = AppDatabase.getInstance(context)
        val targetGroup = resolveGroup(context, db, groupId)
        if (targetGroup <= 0L) {
            // 没有目标分组：**不建组**，直接以 no_group 结束（UI 会提示先选分组）。
            return@withContext Report(added = 0, failed = 0, blocked = "no_group")
        }
        val imageDao = db.wallpaperImageDao()
        val existing = try {
            imageDao.getUrisByGroup(targetGroup).toHashSet()
        } catch (_: Throwable) {
            HashSet()
        }
        // 阅读 hands the source's own headers (Referer/UA/…) to every image
        // request; without them many sites 403 or stall and the import crawls.
        val sourceHeaders = source?.let {
            com.wallpaperswitcher.engine.legado.LegadoRss.parseHeaderMap(
                com.wallpaperswitcher.engine.legado.RssSourceEditor.fieldValue(it.rawJson, "header"),
                it.id,
                it.url,
            )
        }.orEmpty()
        // Headers the full-screen browser saw the site's own player use (signed
        // CDNs 403 without them) win over the rule's static header.
        val headers = sourceHeaders + extraHeaders
        val referer = headers.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            ?: source?.url?.let { OnlineSourceRules.originOf(it) }
        val dir = File(context.filesDir, "rss/${source?.id ?: 0}")
        if (!dir.exists() && !dir.mkdirs()) return@withContext Report(0, urls.size)
        // Remove temp files left behind by an interrupted sync (older than 1h).
        try {
            val cutoff = System.currentTimeMillis() - 60L * 60 * 1000
            dir.listFiles()?.forEach { file ->
                if (file.name.startsWith("rss_") && file.name.endsWith(".tmp") &&
                    file.lastModified() < cutoff
                ) {
                    file.delete()
                }
            }
        } catch (_: Throwable) {
        }

        // 1) Download + validate + publish in parallel (bounded), remembering
        //    which URL produced which file so failures can be reported per URL.
        //
        // 原图优先: the page's URL is often a resized variant (`-300x200.jpg`,
        // `?w=300`). Download the upgraded original instead, falling back to
        // the page URL when the guess does not exist. Two URLs of the same
        // image collapse into one download after the upgrade.
        //
        // 速度: 校验（bounds 解码）与发布（拷进用户选的 SAF 目录）以前是"全部
        // 下完再一张张串行做"，几十张图时后半段纯排队；现在每个 URL 的下载 →
        // 校验 → 发布在同一个任务里完成，和别的下载重叠。
        val distinctUrls = urls.distinct()
        val candidates = ArrayList<Pair<String, List<String>>>(distinctUrls.size)
        val failedCount = AtomicInteger(0)
        for (original in distinctUrls) {
            // 原图优先 + 抓最大那张：候选链从"最大"排到页面 URL，
            // 依次尝试，404 就换下一个（见 OriginalImageUrl.candidates）。
            val chain = OriginalImageUrl.candidates(original)
                .filter {
                    OnlineSourceRules.endpointPolicy(it, allowCleartext = true) !=
                        OnlineSourceRules.EndpointPolicy.INVALID
                }
            if (chain.isEmpty()) {
                AppLog.w(TAG, "invalid endpoint: ${original.take(80)}")
                failedCount.incrementAndGet()
                continue
            }
            candidates.add(original to chain)
        }
        val targets = candidates.distinctBy { it.second }
        if (targets.size != candidates.size) {
            AppLog.d(TAG, "原图优先: ${candidates.size - targets.size} duplicate URL(s) collapsed")
        }
        val prepared = ArrayList<Prepared>(targets.size)
        val downloadedBytes = AtomicLong(0L)
        val publishedToTree = AtomicInteger(0)
        // 用户可以在设置里指定下载目录（SAF）；没指定就留在应用私有目录。
        val downloadTree = RssDownloadDir.load(context)
        coroutineScope {
            val gate = Semaphore(DOWNLOAD_PARALLELISM)
            val jobs = targets.map { (original, request) ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val file = downloadWithFallback(
                            chain = request,
                            headers = headers,
                            referer = referer,
                            dir = dir,
                            onBytes = onBytes,
                        ) ?: return@withPermit null
                        downloadedBytes.addAndGet(file.length())
                        // Validate + publish right here: the next image is
                        // already downloading on another slot while this one
                        // gets decoded/copied.
                        prepareDownloadedMedia(
                            context, downloadTree, file, existing, publishedToTree
                        )
                    }
                }
            }
            // 每完成一张就报一次进度（分组详情「添加壁纸」下面的进度条靠它推进）。
            var finishedCount = 0
            for (job in jobs) {
                val item = job.await()
                if (item == null) failedCount.incrementAndGet() else prepared.add(item)
                finishedCount++
                try {
                    onProgress(finishedCount, jobs.size)
                } catch (_: Throwable) {
                }
            }
        }
        // Charge today's counter with everything pulled from the network - the
        // files that fail validation below still cost the user traffic.
        RssDownloadPolicy.record(context, downloadedBytes.get())

        // 2) Batch de-duplication (the parallel jobs above only READ the
        //    existing set), then insert the whole batch in one call.
        val rows = ArrayList<WallpaperImage>(prepared.size)
        for (item in prepared) {
            // 同一批里两条 URL 落到同一个文件（内容相同）时只留一行。
            if (!existing.add(item.uri)) continue
            rows.add(
                WallpaperImage(
                    groupId = targetGroup,
                    uri = item.uri,
                    displayName = item.displayName,
                    mediaType = item.mediaType,
                    isFromFolder = false,
                    folderPath = "rss/${source?.id ?: 0}",
                    width = item.width,
                    height = item.height,
                )
            )
        }
        var added = 0
        var failed = failedCount.get()
        if (rows.isNotEmpty()) {
            try {
                imageDao.insertAll(rows)
                added = rows.size
            } catch (_: Throwable) {
                // One bad row must not lose the whole batch.
                for (row in rows) {
                    try {
                        imageDao.insert(row)
                        added++
                    } catch (_: Throwable) {
                        failed++
                    }
                }
            }
        }
        if (added > 0) MediaPick.invalidateEnabledIds()
        if (publishedToTree.get() > 0) {
            AppLog.d(TAG, "published ${publishedToTree.get()} file(s) into $downloadTree")
        }
        AppLog.d(
            TAG,
            "import done: added=$added failed=$failed in " +
                "${android.os.SystemClock.elapsedRealtime() - startedAt}ms"
        )
        Report(added, failed)
    }

    /** One validated download, ready to become a media row. */
    private class Prepared(
        val uri: String,
        val displayName: String,
        val mediaType: String,
        val width: Int,
        val height: Int,
    )

    /**
     * Validate one downloaded file and (when the user configured a download
     * folder) copy it into that tree, returning the row data - or null when the
     * file is not usable media.
     *
     * [knownUris] is only read here: the batch-level de-duplication runs after
     * every job finished, so this can run on several threads at once.
     */
    private fun prepareDownloadedMedia(
        context: Context,
        downloadTree: String,
        file: File,
        knownUris: Set<String>,
        publishedToTree: AtomicInteger,
    ): Prepared? {
        val isVideo = VIDEO_EXT.containsMatchIn(file.name.lowercase())
        if (isVideo) {
            // Videos cannot be bounds-decoded; the player probes them at
            // playback time, so width/height stay 0 here.
            if (!looksLikeVideoFile(file)) {
                // An HTML error page / m3u8 playlist saved as .mp4 would be
                // unplayable - reject it instead of polluting the group.
                file.delete()
                return null
            }
            var uri = "file://${file.path}"
            if (uri !in knownUris) {
                val published = publishToTree(context, downloadTree, file, isVideo = true)
                if (published != null) {
                    uri = published
                    file.delete()
                    publishedToTree.incrementAndGet()
                }
            }
            return Prepared(uri, file.name, MediaTypes.VIDEO, 0, 0)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            file.delete()
            return null
        }
        var uri = "file://${file.path}"
        if (uri !in knownUris) {
            val published = publishToTree(context, downloadTree, file, isVideo = false)
            if (published != null) {
                uri = published
                file.delete()
                publishedToTree.incrementAndGet()
            }
        }
        return Prepared(uri, file.name, MediaTypes.IMAGE, bounds.outWidth, bounds.outHeight)
    }

    /**
     * Copies a validated download into the user-chosen folder and returns its
     * `content://` URI, or null when no folder is configured / the write failed
     * (the caller then keeps the app-private file).
     */
    private fun publishToTree(
        context: Context,
        treeUri: String,
        source: File,
        isVideo: Boolean,
    ): String? {
        if (treeUri.isBlank()) return null
        return try {
            val tree = androidx.documentfile.provider.DocumentFile
                .fromTreeUri(context, android.net.Uri.parse(treeUri)) ?: return null
            if (!tree.canWrite()) return null
            val existingDoc = tree.findFile(source.name)
            val doc = existingDoc ?: tree.createFile(mimeOf(source.name, isVideo), source.name)
            doc ?: return null
            context.contentResolver.openOutputStream(doc.uri, "wt")?.use { output ->
                // 用 1MB 缓冲，别用 InputStreamReader.copyTo 的 8KB 默认值：
                // 这是往 SAF（MediaProvider / 网盘 provider）里写，每一块都是一次
                // binder 调用 —— 一个 100MB 的视频 8KB 一块就是 12800 次，
                // 实测比下载本身还慢（用户报的"下载到分组速度慢"）。
                source.inputStream().use { input ->
                    val buffer = ByteArray(SAF_COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            } ?: return null
            doc.uri.toString()
        } catch (t: Throwable) {
            AppLog.w(TAG, "publish failed: ${t.javaClass.simpleName}: ${t.message?.take(80)}")
            null
        }
    }

    private fun mimeOf(name: String, isVideo: Boolean): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "ts" -> "video/mp2t"
            "gif" -> "image/gif"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "avif" -> "image/avif"
            else -> if (isVideo) "video/*" else "image/jpeg"
        }
    }

    /** The target group, or the shared auto-created 在线壁纸 group. */
    private suspend fun resolveGroup(
        context: Context,
        db: AppDatabase,
        groupId: Long,
    ): Long {
        if (groupId > 0L) {
            db.wallpaperGroupDao().getGroupById(groupId)?.let { return it.id }
        }
        val name = try {
            AppLocale.localized(context).getString(R.string.online_auto_group_name)
        } catch (_: Throwable) {
            AUTO_GROUP_FALLBACK
        }
        db.wallpaperGroupDao().getGroupByName(name)?.let { return it.id }
        // **不再自动创建**「在线壁纸」分组：返回 0 表示没有目标分组，
        // 调用方会以 blocked = "no_group" 结束并提示用户先选一个分组。
        return 0L
    }

    /**
     * Why a download attempt failed decides whether retrying is worth it:
     * a 404/403 (or an oversized/non-media response) will fail the same way
     * three times, and the original-URL guess plus its fallback used to burn up
     * to 5 requests per image. Permanent failures return immediately so the
     * caller can fall back or move on; only transient ones (5xx, I/O, empty
     * body) use the retry budget.
     */
    private sealed class DownloadOutcome {
        class Ok(val file: File) : DownloadOutcome()
        object Permanent : DownloadOutcome()
        object Transient : DownloadOutcome()
    }

    /**
     * 按 [chain] 的顺序下载：链首是"最大那张"的猜测（`_orig` / `_large` / 去掉尺寸后缀），
     * 链尾一定是页面自己给的 URL。所以猜错**不会丢图**，只是多一次 404。
     *
     * 前几个候选各试一次（猜错的变体通常直接 404，多试几次没有意义），
     * 最后一个（页面 URL）保留重试预算 —— 它才是"一定存在"的那个。
     * Permanent failures skip their remaining retries (see [DownloadOutcome]).
     */
    private fun downloadWithFallback(
        chain: List<String>,
        headers: Map<String, String>,
        referer: String?,
        dir: File,
        onBytes: (url: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): File? {
        if (chain.isEmpty()) return null
        chain.forEachIndexed { index, url ->
            val isLast = index == chain.lastIndex
            // CDNs sometimes drop a connection mid-body; a fresh attempt usually
            // succeeds, so transient failures retry before we report them.
            val attempts = if (isLast) 3 else 1
            attemptDownload(url, headers, referer, dir, attempts = attempts, onBytes = onBytes)
                ?.let { return it }
            if (!isLast) {
                AppLog.d(TAG, "候选 ${index + 1}/${chain.size} 不可用，试下一张: ${url.takeLast(60)}")
            }
        }
        return null
    }

    private fun attemptDownload(
        url: String,
        headers: Map<String, String>,
        referer: String?,
        dir: File,
        attempts: Int,
        onBytes: (url: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): File? {
        for (attempt in 1..attempts) {
            when (val outcome = download(url, headers, referer, dir, onBytes)) {
                is DownloadOutcome.Ok -> return outcome.file
                // 404/403/太大/不是媒体: 再试也是一样的结果。
                DownloadOutcome.Permanent -> return null
                DownloadOutcome.Transient -> Unit
            }
        }
        AppLog.w(TAG, "download gave up after $attempts attempt(s): ${url.takeLast(70)}")
        return null
    }

    private fun download(
        url: String,
        headers: Map<String, String>,
        referer: String?,
        dir: File,
        onBytes: (url: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): DownloadOutcome {
        AppLog.d(TAG, "GET $url")
        if (url.lowercase().contains(".m3u8")) {
            // HLS goes through its own playlist/segment path; a missing
            // playlist is permanent, a segment failure is worth retrying.
            val file = downloadHls(url, headers, referer, dir, onBytes = onBytes)
            return if (file != null) DownloadOutcome.Ok(file) else DownloadOutcome.Transient
        }
        val builder = try {
            Request.Builder().url(url).header("User-Agent", USER_AGENT)
        } catch (t: Throwable) {
            AppLog.w(TAG, "bad url: ${t.javaClass.simpleName} ${url.take(80)}")
            return DownloadOutcome.Permanent
        }
        var hasReferer = false
        for ((name, value) in headers) {
            if (name.equals("Referer", ignoreCase = true)) hasReferer = true
            try {
                builder.header(name, value)
            } catch (_: Exception) {
            }
        }
        if (!hasReferer && referer != null) builder.header("Referer", referer)
        // Stable temp name + Range resume: media CDNs frequently truncate a
        // response ("unexpected end of stream"); each retry continues where the
        // previous one stopped instead of starting over. The Range header has to
        // be on the request built below - adding it to `builder` after execute()
        // (the old code) never reached the server, so every retry restarted at 0.
        val temp = File(dir, "rss_" + urlDigest(url) + ".tmp")
        val already = if (temp.exists()) temp.length() else 0L
        val validator = resumeValidators[url]
        if (already > 0L && validator != null) {
            // Ask the server to treat the resume as valid ONLY while the object
            // is unchanged: an ETag mismatch answers 200 (whole file) instead of
            // concatenating two different versions into one broken file.
            builder.header("If-Range", validator)
        }
        if (already > 0L) builder.header("Range", "bytes=$already-")
        // 网络层的任何异常（unexpected end of stream / SocketTimeout / reset …）都在这里
        // 吞成"本次失败、可重试"，绝不能让它冒到协程顶层 —— 之前 download() 没有
        // try，一条 CDN 中途断流就会以 ProtocolException 打穿到 viewModelScope，
        // 触发未捕获异常 → 整个 App 被系统杀掉（2026-12-20 的两次崩溃）。
        return try {
        downloadClient.newCall(builder.get().build()).execute().use { response ->
            if (response.code == 416) {
                // The temp file is already at/after the remote length: drop it
                // so the next attempt starts clean instead of looping.
                AppLog.w(TAG, "range not satisfiable, restarting: ${url.takeLast(50)}")
                temp.delete()
                return DownloadOutcome.Transient
            }
            if (!response.isSuccessful) {
                AppLog.w(TAG, "http ${response.code} for ${url.takeLast(60)}")
                // 4xx 再试也是一样（408/429 是"稍后再来"，仍算可重试）。
                val code = response.code
                val retryable = code >= 500 || code == 408 || code == 429
                return if (retryable) DownloadOutcome.Transient else DownloadOutcome.Permanent
            }
            val body = response.body ?: return DownloadOutcome.Transient
            // Remember (or refresh) the validator of the object these bytes come
            // from, so the NEXT resume can prove it is still the same object.
            response.header("ETag")?.let { resumeValidators[url] = it }
                ?: response.header("Last-Modified")?.let { resumeValidators[url] = it }
            val type = response.header("Content-Type").orEmpty()
            val extension = OnlineSourceRules.imageExtension(url, type)
                ?: videoExtension(url, type)
                ?: run {
                    AppLog.w(TAG, "unknown media type '$type': ${url.takeLast(50)}")
                    resumeValidators.remove(url)
                    return DownloadOutcome.Permanent
                }
            // 200 here means the server ignored/refused the range (the file
            // changed - see If-Range above): the writer below reopens the temp
            // file with `append=false`, i.e. starts over instead of splicing.
            val resume = already > 0L && response.code == 206
            if (already > 0L && response.code == 200 && validator != null) {
                AppLog.d(
                    TAG,
                    "remote object changed (If-Range rejected); restarting download: " +
                        url.takeLast(40)
                )
                resumeValidators.remove(url)
            }
            // 视频用自己的上限（300MB），图片 100MB：以前两者共用 30MB，
            // 任何成片视频都会被 too large 拒掉（91porn 那条 34MB 的 mp4 就是这样失败的）。
            val isVideoUrl = com.wallpaperswitcher.engine.MediaTypes.fromName(url) ==
                com.wallpaperswitcher.engine.MediaTypes.VIDEO
            val capBytes = if (isVideoUrl) MAX_VIDEO_BYTES else MAX_BYTES
            val limit = if (resume) capBytes - already else capBytes
            if (limit <= 0L || body.contentLength() > limit) {
                AppLog.w(TAG, "too large (${body.contentLength()}): ${url.takeLast(50)}")
                if (limit <= 0L) {
                    temp.delete()
                    resumeValidators.remove(url)
                }
                return DownloadOutcome.Permanent
            }
            // Hash while writing: the final file name is the content hash, and
            // re-reading the whole file just to hash it cost another pass over
            // every (up to 30MB) video. A resumed download seeds the digest
            // with the bytes already on disk.
            // 单次尝试的"拷贝上限"：视频给 30 分钟，图片 5 分钟。
            // 原来对视频也是 5 分钟 —— 300MB 的片子等于要求 1MB/s 以上，
            // 手机上稍慢一点就必然超时，然后重试还要从头来（用户报的
            // "下载到分组速度慢 / 有些视频反复加载"就是这个）。
            // 真正的"卡死"由挂在客户端上的 120 秒读超时兜住，不需要靠这个上限。
            val copyDeadlineAt = android.os.SystemClock.elapsedRealtime() +
                (if (isVideoUrl) VIDEO_BODY_COPY_TIMEOUT_MS else BODY_COPY_TIMEOUT_MS)
            val digest = MessageDigest.getInstance("SHA-256")
            if (resume) {
                temp.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                    }
                }
            }
            var written = 0L
            // 字节进度的节流：每 200ms 报一次就够进度条用了，逐 64KB 块报会白烧 CPU。
            // already = 断点续传前已有的字节，显示时要算进去，否则续传会从 0 重新涨。
            val declaredTotal = body.contentLength().let { if (it > 0L) already + it else 0L }
            var reportingBytes = 0L
            // 0 = 还没报过（**不能用 Long.MIN_VALUE**：now - MIN_VALUE 会溢出成负数，
            // 节流条件永远不成立，整段下载一次都报不出去 —— 见 DownloadProgress.shouldReport）。
            var lastReportAt = 0L
            body.byteStream().use { input ->
                FileOutputStream(temp, resume).use { output ->
                    // Bound each attempt: a trickling CDN resets the socket
                    // read timeout on every byte, so without a deadline one
                    // download could hold a parallelism permit forever. The
                    // partial temp survives a timeout (resume), so the retry
                    // continues where this one stopped instead of starting over.
                    val copied = StreamCopy.copy(
                        input = input,
                        output = output,
                        maxBytes = limit,
                        deadlineAtMs = copyDeadlineAt,
                        nowMs = { android.os.SystemClock.elapsedRealtime() },
                        onChunk = { buffer, read ->
                            digest.update(buffer, 0, read)
                            reportingBytes += read
                            val nowAt = android.os.SystemClock.elapsedRealtime()
                            if (DownloadProgress.shouldReport(nowAt, lastReportAt)) {
                                lastReportAt = nowAt
                                try {
                                    onBytes(url, already + reportingBytes, declaredTotal)
                                } catch (_: Throwable) {
                                }
                            }
                        },
                    )
                    written = copied.bytes
                    // 收尾再报一次：最后一次节流之后剩下的那些字节也要让进度条走到底，
                    // 否则下载完成时条子停在 80% 左右（随后状态被清掉，看起来像"没走完"）。
                    try {
                        onBytes(url, already + written, declaredTotal)
                    } catch (_: Throwable) {
                    }
                    if (copied.timedOut) {
                        val slow = "download too slow after " +
                            "${(if (isVideoUrl) VIDEO_BODY_COPY_TIMEOUT_MS else BODY_COPY_TIMEOUT_MS) / 1000}s"
                        AppLog.w(TAG, "$slow: ${url.takeLast(50)}")
                        if (!resume) temp.delete()
                        return DownloadOutcome.Transient
                    }
                    if (copied.cancelled) {
                        if (!resume) temp.delete()
                        return DownloadOutcome.Transient
                    }
                    if (copied.exceededLimit) {
                        temp.delete()
                        return DownloadOutcome.Permanent
                    }
                    // 下载完整性校验：服务端给了 Content-Length 就必须下满，
                    // 否则会留下"只有前几帧"的残缺 mp4 —— 表现就是壁纸黑屏但有声音
                    //（playback log 里每个 pass 只有 9~10 帧、约 0.37s）。
                    val declaredLen = body.contentLength()
                    if (declaredLen > 0L && temp.exists() && temp.length() < declaredLen) {
                        AppLog.w(
                            TAG,
                            "incomplete download (${temp.length()}/$declaredLen), dropping partial file"
                        )
                        return DownloadOutcome.Transient
                    }
                }
            }
            if (written == 0L) {
                // No progress this attempt. A 200 truncated the temp file, so
                // it must go; a 206 leaves the existing bytes for the retry.
                if (!resume) {
                    AppLog.w(TAG, "empty body: ${url.takeLast(60)}")
                    temp.delete()
                }
                return DownloadOutcome.Transient
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val target = File(dir, "$hash.$extension")
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            // The download is finished: the validator was only needed to prove
            // the resume was the same object. Dropping it keeps the process-wide
            // map from growing by one entry per downloaded URL forever.
            resumeValidators.remove(url)
            return DownloadOutcome.Ok(target)
        }
        } catch (t: Throwable) {
            // 中断类异常（CancellationException）要原样抛给协程框架，其余都当"可重试"。
            if (t is kotlinx.coroutines.CancellationException) throw t
            AppLog.w(
                TAG,
                "download failed: ${t.javaClass.simpleName}: " +
                    t.message?.take(80).orEmpty() + " " + url.takeLast(45),
            )
            DownloadOutcome.Transient
        }
    }

    /**
     * Stable 16-hex-character digest of [url], used for temp/HLS file names.
     *
     * `url.hashCode()` was a 32-bit value: two different media URLs could share
     * it, and a collision made a resumed download append the OTHER URL's bytes
     * into the same temp file (the merged file then still passed the 16-byte
     * header sniff and was published). SHA-256 truncated to 64 bits keeps the
     * names short without ever colliding in practice.
     */
    private fun urlDigest(url: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) sb.append("%02x".format(bytes[i]))
        return sb.toString()
    }

    /**
     * Resume validators of the downloads in flight (url -> ETag/Last-Modified).
     *
     * Only two things are needed from it: the `If-Range` value of a resume, and
     * knowing that the temp bytes belong to the same remote object. Process-local
     * on purpose - after a restart the temp file is simply resumed with a plain
     * Range again, which is the old behaviour.
     */
    private val resumeValidators = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Video download support: 阅读 video sources feed `.mp4`/`.m3u8` links. */
    private fun videoExtension(url: String, contentType: String): String? {
        val lowerType = contentType.lowercase()
        if (lowerType.startsWith("video/")) {
            return when {
                lowerType.contains("webm") -> "webm"
                lowerType.contains("quicktime") -> "mov"
                else -> "mp4"
            }
        }
        val lower = url.lowercase().substringBefore('?')
        return VIDEO_EXT.find(lower)?.groupValues?.get(1)
    }

    private val VIDEO_EXT = Regex("""\.(mp4|webm|mov|m4v|mkv|ts|m3u8)$""")

    /** Hard cap for one merged HLS "video" (see downloadHls). */
    private const val MAX_HLS_BYTES = 512L * 1024 * 1024

    /** 一片 HLS：地址 + 它自己那一段的加密信息（key 可以中途换，所以要逐片记）。 */
    private class HlsSegment(
        val rawLine: String,
        val key: HlsCrypto.Key?,
        val index: Int,
        val baseSequence: Long,
    )

    /**
     * HLS: fetch the playlist, download every segment and concatenate them into
     * one MPEG-TS file the wallpaper engine can play (no new dependency).
     */
    private fun downloadHls(
        url: String,
        headers: Map<String, String>,
        referer: String?,
        dir: File,
        depth: Int = 0,
        /**
         * 字节进度。HLS 是先拿分片列表再逐段下载，**没有 Content-Length**：
         * [total] 报的是"已下字节 ÷ 已下分片数 × 分片总数"的估计值（见
         * [DownloadProgress.hlsEstimatedTotal]，只涨不跌），调用方按普通分数画进度条即可。
         */
        onBytes: (url: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): File? {
        val playlist = requestBytes(url, headers, referer)?.toString(Charsets.UTF_8)
        if (playlist == null) {
            AppLog.w(TAG, "hls playlist failed: ${url.takeLast(60)}")
            return null
        }
        // Master playlist (多码率): follow the highest bandwidth variant.
        if (depth < 3 && playlist.contains("#EXT-X-STREAM-INF")) {
            val variant = bestHlsVariant(playlist, url)
            if (variant == null) {
                AppLog.w(TAG, "hls master playlist without a usable variant")
                return null
            }
            AppLog.d(TAG, "hls master -> ${variant.takeLast(50)}")
            return downloadHls(variant, headers, referer, dir, depth + 1, onBytes)
        }
        var initUri: String? = null
        // 每一片的加密信息（AES-128 支持见 HlsCrypto）：null = 明文分片。
        val segments = ArrayList<HlsSegment>()
        var currentKey: HlsCrypto.Key? = null
        var baseSequence = 0L
        for (raw in playlist.lineSequence()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXT-X-MAP:") -> initUri = hlsAttribute(line, "URI")
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    baseSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-KEY:") -> {
                    val key = HlsCrypto.parseKeyLine(line) { resolveHlsUrl(it, url) }
                    currentKey = if (key.isNone) null else key
                }
                line.startsWith("#") -> Unit
                else -> segments.add(
                    HlsSegment(
                        rawLine = resolveHlsUrl(line, url),
                        key = currentKey,
                        index = segments.size,
                        baseSequence = baseSequence,
                    )
                )
            }
        }
        if (segments.isEmpty()) {
            AppLog.w(TAG, "hls playlist has no segments (${playlist.length} bytes)")
            return null
        }
        // 只支持 AES-128；SAMPLE-AES（每片内部分块加密）需要整套 NAL 处理，放弃并说清原因。
        val unsupported = segments.firstOrNull {
            val key = it.key
            key != null && !key.isAes128
        }
        if (unsupported != null) {
            AppLog.w(
                TAG,
                "hls uses unsupported encryption ${unsupported.key?.method} - skipped",
            )
            return null
        }
        val encryptedSegments = segments.count { it.key != null }
        // fMP4 streams need their init segment in front of the fragments;
        // without it the merged file has no moov and will not play.
        val init = initUri?.let { requestBytes(resolveHlsUrl(it, url), headers, referer) }
        // key 按 URL 缓存（整段视频通常只有一个 key）。**开跑前一次性取好**：
        // 放在分片任务里取会持锁发网络请求，把并行下载串行化，而且失败原因也更难读。
        val keyCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray?>()
        if (encryptedSegments > 0) {
            val keyUris = segments.mapNotNull { it.key?.uri }.distinct()
            for (uri in keyUris) {
                val bytes = requestBytes(uri, headers, referer)
                keyCache[uri] = bytes
                if (!HlsCrypto.isValidAes128Key(bytes)) {
                    AppLog.w(
                        TAG,
                        "hls key unavailable/invalid (${uri.takeLast(50)}) " +
                            "len=${bytes?.size}",
                    )
                    return null
                }
                AppLog.d(TAG, "hls key ok: ${uri.takeLast(40)} digest=${HlsCrypto.keyDigest(bytes)}")
            }
        }
        val fmp4 = init != null || segments.first().rawLine.lowercase().let {
            it.endsWith(".mp4") || it.endsWith(".m4s")
        }
        val target = File(dir, "rss_${urlDigest(url)}.${if (fmp4) "mp4" else "ts"}")
        // 实际会下的分片数（超过 MAX_HLS_SEGMENTS 的部分不下载）：进度估计要用它，
        // 用 segments.size 会把上限之外的分片也算进来，条子永远走不到头。
        val totalSegments = segments.size.coerceAtMost(MAX_HLS_SEGMENTS)
        var done = 0
        var totalBytes = 0L
        // 上一次报出去的"估计总字节"：分片大小不一，估计会抖，用它保证进度条只涨不跌。
        var lastEstimate = 0L
        // 分片**并行**下载（原来是一个接一个：HLS 视频动辄几百个分片，等于把整段
        // 下载串成几百个 RTT —— 用户报的"下载到分组速度慢"主要就是这条）。
        // 只并行下载，**写出顺序不变**：HLS/fMP4 拼接必须按分片顺序。
        val pool = java.util.concurrent.Executors.newFixedThreadPool(
            HLS_SEGMENT_PARALLELISM
        ) { r ->
            Thread(r, "hls-seg").apply { isDaemon = true }
        }
        try {
            target.outputStream().use { out ->
                init?.let { out.write(it) }
                // 只提前排一个有界窗口的任务，避免 4000 个分片一次性全排队。
                val window = ArrayList<java.util.concurrent.Future<ByteArray?>>(
                    HLS_SEGMENT_PARALLELISM * 2
                )
                var nextToSubmit = 0
                val all: List<HlsSegment> = segments.take(totalSegments)
                fun submitMore(want: Int) {
                    while (nextToSubmit < all.size && window.size < want) {
                        val segment = all[nextToSubmit]
                        nextToSubmit++
                        window.add(pool.submit(java.util.concurrent.Callable {
                            // 单个分片失败重试两次：一个卡住的分片不该拖垮整段。
                            var bytes: ByteArray? = null
                            for (attempt in 1..3) {
                                bytes = requestBytes(segment.rawLine, headers, referer)
                                if (bytes != null) break
                            }
                            val plain = bytes ?: return@Callable null
                            val key = segment.key ?: return@Callable plain
                            // AES-128 分片：取 key（按 URL 缓存）+ 解密。
                            val keyBytes = key.uri?.let { keyCache[it] }
                            if (!HlsCrypto.isValidAes128Key(keyBytes)) {
                                AppLog.w(
                                    TAG,
                                    "hls key invalid (${key.uri?.takeLast(40)}) " +
                                        "len=${keyBytes?.size} digest=${HlsCrypto.keyDigest(keyBytes)}",
                                )
                                return@Callable null
                            }
                            val iv = key.iv ?: HlsCrypto.sequenceIv(segment.baseSequence, segment.index)
                            try {
                                HlsCrypto.decryptSegment(keyBytes!!, iv, plain)
                            } catch (t: Throwable) {
                                AppLog.w(TAG, "hls segment decrypt failed: ${t.javaClass.simpleName}")
                                null
                            }
                        }))
                    }
                }
                submitMore(HLS_SEGMENT_PARALLELISM * 2)
                var index = 0
                while (window.isNotEmpty()) {
                    val future = window.removeAt(0)
                    val segmentBytes = try {
                        future.get()
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "hls segment task failed: ${t.javaClass.simpleName}")
                        null
                    }
                    if (segmentBytes == null) {
                        AppLog.w(
                            TAG,
                            "hls segment failed: ${all.getOrNull(index)?.rawLine?.takeLast(60)}",
                        )
                        // 还没跑完的任务直接取消，别继续占带宽。
                        window.forEach { runCatching { it.cancel(true) } }
                        target.delete()
                        return null
                    }
                    index++
                    out.write(segmentBytes)
                    submitMore(HLS_SEGMENT_PARALLELISM * 2)
                    done++
                    totalBytes += segmentBytes.size
                    // 每下完一个分片报一次。HLS 没有 Content-Length，总长度只能估：
                    // 用"已下字节 / 已下分片数 × 分片总数"给出一个单调上涨的估计值 ——
                    // 比固定报 0 强，至少进度条会往前走（单条视频走 m3u8 时这是唯一的进度来源）。
                    try {
                        // previous = 上次报出去的估计：分片大小不一，估计值会小幅抖动，
                        // 取较大者保证进度条只涨不跌。
                        lastEstimate = DownloadProgress.hlsEstimatedTotal(
                            totalBytes, done, totalSegments, lastEstimate,
                        )
                        onBytes(url, totalBytes, lastEstimate)
                    } catch (_: Throwable) {
                    }
                    if (totalBytes > MAX_HLS_BYTES) {
                        // MAX_HLS_SEGMENTS bounds the COUNT, not the size: an
                        // endless/adversarial playlist could otherwise fill the
                        // data partition with one "video".
                        AppLog.w(TAG, "hls too large (>${MAX_HLS_BYTES / (1024 * 1024)}MB) - aborted")
                        target.delete()
                        return null
                    }
                }
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "hls write failed: ${t.javaClass.simpleName}")
            target.delete()
            return null
        } finally {
            pool.shutdownNow()
        }
        AppLog.d(
            TAG,
            "hls merged $done segments (encrypted=$encryptedSegments) -> " +
                "${target.name} (${target.length() / 1024}KB)",
        )
        return target.takeIf { it.length() > 0L }
    }

    /** Highest-bandwidth entry of a master playlist (`#EXT-X-STREAM-INF`). */
    private fun bestHlsVariant(playlist: String, baseUrl: String): String? {
        val lines = playlist.lineSequence().map { it.trim() }.toList()
        var best: Pair<Long, String>? = null
        lines.forEachIndexed { index, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF")) return@forEachIndexed
            val bandwidth = hlsAttribute(line, "BANDWIDTH")?.toLongOrNull() ?: 0L
            val uri = lines.drop(index + 1).firstOrNull {
                it.isNotEmpty() && !it.startsWith("#")
            } ?: return@forEachIndexed
            if (best == null || bandwidth > best!!.first) {
                best = bandwidth to resolveHlsUrl(uri, baseUrl)
            }
        }
        return best?.second
    }

    /** `URI="…"` / `BANDWIDTH=1234` out of an HLS tag. */
    private fun hlsAttribute(line: String, name: String): String? {
        val match = Regex("""$name=(?:"([^"]*)"|([^,]*))""").find(line) ?: return null
        return (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim().ifEmpty { null }
    }

    /** Relative playlists/segments resolve against the playlist URL. */
    private fun resolveHlsUrl(entry: String, playlistUrl: String): String = when {
        entry.startsWith("http://") || entry.startsWith("https://") -> entry
        entry.startsWith("/") ->
            Regex("""^(https?://[^/]+)""").find(playlistUrl)?.groupValues?.get(1) + entry
        else -> playlistUrl.substringBeforeLast('/') + "/" + entry
    }

    /** Plain GET with the source's headers (playlists + HLS segments). */
    private fun requestBytes(
        url: String,
        headers: Map<String, String>,
        referer: String?,
    ): ByteArray? {
        val builder = try {
            Request.Builder().url(url).header("User-Agent", USER_AGENT)
        } catch (_: Throwable) {
            return null
        }
        for ((name, value) in headers) {
            if (name.equals("Referer", ignoreCase = true)) continue
            try {
                builder.header(name, value)
            } catch (_: Exception) {
            }
        }
        val effectiveReferer = headers.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value ?: referer
        if (!effectiveReferer.isNullOrBlank()) builder.header("Referer", effectiveReferer)
        return try {
            downloadClient.newCall(builder.get().build()).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLog.w(TAG, "http ${response.code} (playlist/segment): ${url.takeLast(50)}")
                    return null
                }
                val body = response.body ?: return null
                if (body.contentLength() > MAX_BYTES) return null
                val bytes = body.bytes()
                if (bytes.size.toLong() > MAX_BYTES) null else bytes
            }
        } catch (t: Throwable) {
            AppLog.w(
                TAG,
                "request failed: ${t.javaClass.simpleName}: " +
                    t.message?.take(90).orEmpty() + " " + url.takeLast(45),
            )
            null
        }
    }

    private const val MAX_HLS_SEGMENTS = 4000
    /** HLS 分片并行度：4 条连接足够把延迟藏起来，又不会把站点打痛。 */
    private const val HLS_SEGMENT_PARALLELISM = 4

    /** First bytes decide: MP4/MOV (`ftyp`), WebM/MKV (`EBML`), never HTML/HLS. */
    private fun looksLikeVideoFile(file: File): Boolean = try {
        val head = ByteArray(16)
        val read = file.inputStream().use { it.read(head) }
        if (read < 4) {
            false
        } else {
            val text = String(head, 0, read, Charsets.US_ASCII).lowercase()
            val ebml = head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
            // fMP4 fragments start with styp/moof when the init segment is
            // missing; accept them so a merged HLS file is not thrown away.
            !text.startsWith("<!doctype") && !text.startsWith("<html") &&
                !text.startsWith("#extm3u") &&
                (ebml || head[0] == 0x47.toByte() || text.contains("ftyp") ||
                    text.contains("moov") || text.contains("styp") || text.contains("moof"))
        }
    } catch (_: Throwable) {
        false
    }
}


