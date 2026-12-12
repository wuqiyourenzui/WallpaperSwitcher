package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.OnlineSource
import com.wallpaperswitcher.util.AppLog
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 网盘「浏览」：列一层目录，给选择器用（不是同步用的清单）。
 *
 * 与 `OnlineFetcher.listWebDav` 的区别：
 *  - 这里**要目录**（文件夹要能点进去），同步那边只要媒体文件；
 *  - 不做 maxPerRun 截断、不排序成"最新在前"，保持服务端顺序（用户是按位置找的）。
 *
 * 直链策略：WebDAV 的地址可以直接由 href 拼（同一服务器）。
 */
object OnlineBrowser {

    data class Entry(
        /** 服务端原样的名字（percent-encoded）。用于拼 URL/路径。 */
        val name: String,
        /** 给人看的名字（href 已解码）。UI 一律显示这个。 */
        val displayName: String = name,
        /** 相对来源根的路径（目录以 `/` 结尾），用于下钻与去重键。 */
        val path: String,
        val isDir: Boolean,
        val size: Long = 0L,
        val modifiedMs: Long = 0L,
        /** [MediaTypes.IMAGE] / [MediaTypes.GIF] / [MediaTypes.VIDEO]，非媒体为空串。 */
        val mediaType: String = "",
        /** 绝对地址（列表阶段就能给出，缩略图/下载/观看都用它）。 */
        val url: String? = null,
        /**
         * 非空表示这一条**在压缩包内部**，值是这个包的 `path`。
         *
         * 浏览列表里点开压缩包后，包内条目就是带着它的 Entry：选中集合、入库
         * 分流（走 OnlineArchive 而不是直接下载）都靠这个字段区分。
         */
        val archivePath: String = "",
        /**
         * 包内条目：这条是否声明了 ZipCrypto 加密。
         *
         * 列表阶段只用来提示"这个包需要密码"，不影响能不能显示条目。
         */
        val encrypted: Boolean = false,
    ) {
        /** 能不能当壁纸媒体用（压缩包是"容器"，不算媒体）。 */
        val isMedia: Boolean get() = mediaType.isNotEmpty() && mediaType != MediaTypes.ARCHIVE
    }

    private const val TAG = "OnlineBrowser"

    /**
     * 单次列目录的条目上限。
     *
     * WebDAV 的 `PROPFIND Depth:1` 没有分页协议，服务端会把整层一次返回；这里只是防止
     * 一个目录里上万项把内存和 UI 拖死。超限时 UI 会提示"只显示前 N 项"。
     */
    private const val MAX_ENTRIES = 2000

    /** 目录列表的重试次数（超大目录首请求常被网关断流）。 */
    private const val BROWSE_ATTEMPTS = 3

    /** 重试间隔基数：第 n 次失败后等 n × 800ms。 */
    private const val BROWSE_RETRY_DELAY_MS = 800L

    /** 列一层目录。失败抛 [OnlineFetcher.FetchException]（reason: auth / parse / network …）。 */
    suspend fun list(
        source: OnlineSource,
        password: String,
        path: String,
        /**
         * 失败重试次数。浏览界面用默认的 [BROWSE_ATTEMPTS]（一次抖动不该让用户重进）；
         * 全盘索引爬取传 1 —— 某个目录打不开就跳过，别为它卡好几秒。
         */
        attempts: Int = BROWSE_ATTEMPTS,
    ): List<Entry> = withContext(Dispatchers.IO) {
        // 协议只影响"怎么列目录"：SMB 由 SmbBrowser 映射成同一个 Entry，
        // 上层的目录缓存、预热、下载入组因此一行都不用改。
        val listed = if (source.type == OnlineSource.TYPE_SMB) {
            SmbBrowser.list(source, password, path)
        } else {
            listWebDav(source, password, path, attempts)
        }
        // `.` / `..`：有的服务端把"目录自己"和"上级"也当条目返回，界面上就会多出
        // 一个叫 "." 的文件夹（点进去还是当前目录）。统一在这个出口剔掉，
        // 缓存、下载、入组都不用各自再判一遍。
        dropDotEntries(listed)
    }

    /** 名字是不是 "." 或 ".."（目录自己 / 上级）。 */
    fun isDotEntryName(name: String): Boolean = name == "." || name == ".."

    /**
     * 剔掉 "." / ".." 条目（[Entry.name] 与 [Entry.displayName] 任一命中即丢）。
     *
     * 纯函数、无副作用：列表里没有这种条目时**原样返回**，不做多余拷贝。
     */
    fun dropDotEntries(entries: List<Entry>): List<Entry> {
        if (entries.isEmpty()) return entries
        val dirty = entries.any {
            isDotEntryName(it.name) || isDotEntryName(it.displayName)
        }
        if (!dirty) return entries
        return entries.filterNot {
            isDotEntryName(it.name) || isDotEntryName(it.displayName)
        }
    }

    /** 递归收集一个目录下的媒体（「选文件夹下载」用）。有层数/条数/目录数上限。 */
    suspend fun listMediaRecursive(
        source: OnlineSource,
        password: String,
        rootPath: String,
        maxItems: Int = 200,
        maxDepth: Int = 4,
        maxDirs: Int = 60,
    ): List<Entry> = walk(source, password, rootPath, maxItems, maxDepth, maxDirs, needle = null)

    /**
     * 一次性把整个来源拉下来（`PROPFIND Depth: infinity`）。
     *
     * 支持 infinity 的服务器可以用**一次请求**拿回整棵树 —— 比逐目录 BFS 快一到两个
     * 数量级，这是全盘搜索索引的首选路径。Nextcloud / nginx-dav 之类会直接 403 / 400
     * 或超时，这时返回 null，调用方回退到并发 BFS（行为与以前一致）。
     *
     * 返回的条目与 [list] 同一套约定：`path` 相对来源根、目录带尾部 `/`、
     * `url` 是可直接下载的绝对地址。
     */
    suspend fun listRecursiveFast(
        source: OnlineSource,
        password: String,
        rootPath: String,
        maxEntries: Int = 20000,
    ): List<Entry>? = withContext(Dispatchers.IO) {
        if (source.type == OnlineSource.TYPE_SMB) return@withContext null
        val collection = collectionUrl(source, rootPath)
        if (OnlineSourceRules.endpointPolicy(collection) != OnlineSourceRules.EndpointPolicy.OK) {
            return@withContext null
        }
        val auth = OnlineSourceRules.basicAuthHeader(source.username, password)
        val base = if (collection.endsWith("/")) collection else "$collection/"
        // infinity 的响应可能是几十 MB，给足超时；失败就当服务器不支持。
        val client = OnlineFetcher.webDavHttpClient().newBuilder()
            .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val startedAt = System.currentTimeMillis()
        try {
            val request = Request.Builder().url(collection)
                .header("User-Agent", WebDavProps.USER_AGENT)
                .apply { if (auth != null) header("Authorization", auth) }
                .header("Depth", "infinity")
                .method(
                    "PROPFIND",
                    WebDavProps.PROPFIND_BODY_LEAN
                        .toRequestBody("application/xml; charset=utf-8".toMediaType())
                )
                .build()
            val raw = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLog.d(TAG, "WEBDAV infinity refused: http:${response.code}")
                    return@withContext null
                }
                OnlineSourceRules.parseWebDavListingStrict(
                    response.peekBody(64L * 1024 * 1024).string()
                )
            }
            val out = ArrayList<Entry>(raw.size)
            val selfPath = normalizePath(collection)
            // 有的服务器会**忽略** Depth: infinity，只回一层（等于 Depth: 1）。
            // 那样索引会悄悄缺一半内容，比慢更糟：发现"有子目录却一条嵌套条目都没有"
            // 就判定不支持，回退到逐目录 BFS。
            var nestedSeen = false
            var dirSeen = false
            for (entry in raw) {
                if (out.size >= maxEntries) break
                val resolved = resolveHref(URI(collection), entry.href)
                if (normalizePath(resolved) == selfPath) continue
                if (!resolved.startsWith(base)) continue
                val rel = resolved.removePrefix(base).trimEnd('/')
                if (rel.isEmpty()) continue
                val segments = rel.split('/')
                if (segments.size > 1) nestedSeen = true
                val rawName = segments.last()
                if (rawName.isEmpty() || isDotEntryName(rawName)) continue
                val safeName = OnlineSourceRules.safeRemoteName(rawName) ?: continue
                val shown = decodePercent(safeName) ?: safeName
                val isDir = OnlineSourceRules.isWebDavDirectory(entry)
                if (isDir) dirSeen = true
                val path = "/" + segments.joinToString("/") + if (isDir) "/" else ""
                if (isDir) {
                    out.add(
                        Entry(
                            name = safeName,
                            displayName = shown,
                            path = path,
                            isDir = true,
                            modifiedMs = entry.lastModifiedMs,
                        )
                    )
                } else {
                    if (!OnlineSourceRules.isMediaEntry(
                            entry.href, entry.contentType, includeVideos = true
                        )
                    ) {
                        continue
                    }
                    val media = mediaTypeOf(shown, entry.contentType)
                    if (media.isEmpty()) continue
                    out.add(
                        Entry(
                            name = safeName,
                            displayName = shown,
                            path = path,
                            isDir = false,
                            size = entry.sizeBytes,
                            modifiedMs = entry.lastModifiedMs,
                            mediaType = media,
                            url = resolved,
                        )
                    )
                }
            }
            AppLog.d(
                TAG,
                "WEBDAV infinity: raw=${raw.size} kept=${out.size} " +
                    "in ${System.currentTimeMillis() - startedAt}ms",
            )
            if (dirSeen && !nestedSeen) {
                AppLog.d(TAG, "WEBDAV infinity ignored by server (depth looks like 1)")
                return@withContext null
            }
            if (out.isEmpty()) null else out
        } catch (t: Throwable) {
            AppLog.d(TAG, "WEBDAV infinity failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /**
     * 在 [rootPath] 及其子目录里按文件名搜索。
     *
     * 与 [listMediaRecursive] 共用同一段 BFS（[walk]），只差"是否要匹配 needle"——
     * 以前这两段是逐字重复的两份循环。
     */
    suspend fun searchMedia(
        source: OnlineSource,
        password: String,
        rootPath: String,
        query: String,
        maxItems: Int = 120,
        maxDepth: Int = 5,
        maxDirs: Int = 80,
    ): List<Entry> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        return walk(source, password, rootPath, maxItems, maxDepth, maxDirs, needle)
    }

    /** 去掉查询串、percent-decode、去尾部斜杠后的路径，用于"这是不是我自己"的比对。 */
    private fun normalizePath(url: String): String {
        val raw = url.substringBefore('?').substringBefore('#')
        val decoded = try {
            java.net.URLDecoder.decode(raw, "UTF-8")
        } catch (_: Throwable) {
            raw
        }
        return decoded.trimEnd('/')
    }

    /** BFS 收集媒体；[needle] 为 null 表示不按名字过滤。 */
    private suspend fun walk(
        source: OnlineSource,
        password: String,
        rootPath: String,
        maxItems: Int,
        maxDepth: Int,
        maxDirs: Int,
        needle: String?,
    ): List<Entry> = withContext(Dispatchers.IO) {
        val collected = ArrayList<Entry>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.add(rootPath to 0)
        var visitedDirs = 0
        while (queue.isNotEmpty() && collected.size < maxItems && visitedDirs < maxDirs) {
            val (dir, depth) = queue.removeFirst()
            visitedDirs++
            val entries = try {
                list(source, password, dir)
            } catch (t: Throwable) {
                AppLog.w(TAG, "walk list failed at depth $depth: ${t.javaClass.simpleName}")
                continue
            }
            for (entry in entries) {
                if (entry.isDir) {
                    if (depth + 1 <= maxDepth) queue.add(entry.path to (depth + 1))
                } else if (entry.isMedia &&
                    (needle == null || entry.displayName.contains(needle, ignoreCase = true))
                ) {
                    collected.add(entry)
                    if (collected.size >= maxItems) break
                }
            }
        }
        collected
    }
    /**
     * 在线观看用的地址 + 需要的认证头。
     *
     * 只算不下载：WebDAV 用 href 解析出的绝对地址 + Basic 头。
     */
    suspend fun viewTarget(
        source: OnlineSource,
        password: String,
        entry: Entry,
    ): Pair<String, Map<String, String>>? = withContext(Dispatchers.IO) {
        val url = entry.url ?: return@withContext null
        val auth = OnlineSourceRules.basicAuthHeader(source.username, password)
        val headers = if (auth != null) mapOf("Authorization" to auth) else emptyMap()
        url to headers
    }

    // --- WebDAV ---------------------------------------------------------------

    private fun listWebDav(
        source: OnlineSource,
        password: String,
        path: String,
        attempts: Int = BROWSE_ATTEMPTS,
    ): List<Entry> {
        val collection = collectionUrl(source, path)
        when (OnlineSourceRules.endpointPolicy(collection)) {
            OnlineSourceRules.EndpointPolicy.NEEDS_HTTPS ->
                throw OnlineFetcher.FetchException("https_required")
            OnlineSourceRules.EndpointPolicy.INVALID ->
                throw OnlineFetcher.FetchException("bad_url")
            OnlineSourceRules.EndpointPolicy.OK -> Unit
        }
        val auth = OnlineSourceRules.basicAuthHeader(source.username, password)
        // 与 [OnlineFetcher.webDavClient] 同一个理由：HTTP/2 会被网关 RST。
        val entries = fetchListing(collection, auth, OnlineFetcher.webDavHttpClient(), attempts)
        val base = URI(collection)
        val selfPath = normalizePath(collection)
        val out = ArrayList<Entry>(entries.size)
        // 诊断计数：目录是靠哪条证据认出来的（斜杠 / resourcetype / content-type），
        // 以及有多少条被媒体过滤掉 —— 出"看不到文件夹"时一行日志就能定位。
        var dirsBySlash = 0
        var dirsByType = 0
        var dropped = 0
        for (entry in entries) {
            if (out.size >= MAX_ENTRIES) break
            val isDir = OnlineSourceRules.isWebDavDirectory(entry)
            if (isDir) {
                if (OnlineSourceRules.looksLikeWebDavDirectory(entry.href)) {
                    dirsBySlash++
                } else {
                    dirsByType++
                }
            }
            if (isDir) {
                // 目录项：PROPFIND Depth:1 会把**当前集合自己**也返回（根目录时它的名字
                // 是空的，子目录时它的名字跟当前目录同名）。以前只过滤了空名字，所以
                // 点进 2026年 会看到一个也叫 2026年 的"子目录"，点它就成了
                // /2026年/2026年 → 404。这里按路径比对，一律排除自己。
                val resolved = resolveHref(base, entry.href)
                if (normalizePath(resolved) == selfPath) continue
                val dirName = resolved.trimEnd('/').substringAfterLast('/', "")
                if (dirName.isEmpty()) continue
                val safe = OnlineSourceRules.safeRemoteName(dirName)
                if (safe == null) {
                    dropped++
                    continue
                }
                // href 是 percent-encoded：展示要解码，但 path 保留原样（要拼回 URL）。
                // 解码失败/名字里有可疑字符时**退回显示原文**，不能像以前那样 continue ——
                // 那会让"名字里带 + 或 %xx 的文件夹"整条消失，而文件却因为下面有兜底还在。
                val shown = decodePercent(safe) ?: safe
                out.add(
                    Entry(
                        name = safe,
                        displayName = shown,
                        path = joinPath(path, safe) + "/",
                        isDir = true,
                        modifiedMs = entry.lastModifiedMs,
                    )
                )
            } else {
                val fileName = OnlineSourceRules.safeRemoteName(entry.href) ?: continue
                val shown = decodePercent(fileName) ?: fileName
                // 压缩包：列表里要能看见（点进去看包内条目），但它不是媒体 —
                // Entry.isMedia 对 ARCHIVE 返回 false，所以"递归收集/同步/
                // 下载整个文件夹"都不会把 zip 当媒体拖进分组。
                if (OnlineArchive.looksLikeArchive(shown)) {
                    out.add(
                        Entry(
                            name = fileName,
                            displayName = shown,
                            path = joinPath(path, fileName),
                            isDir = false,
                            size = entry.sizeBytes,
                            modifiedMs = entry.lastModifiedMs,
                            mediaType = MediaTypes.ARCHIVE,
                            url = resolveHref(base, entry.href),
                        )
                    )
                    continue
                }
                // 统一准入：只放行图片/视频（含"没有扩展名但 Content-Type 是媒体"
                // 的条目），垃圾文件与伪装成图片的 HTML 一律不显示。
                if (!OnlineSourceRules.isMediaEntry(entry.href, entry.contentType, includeVideos = true)) {
                    dropped++
                    continue
                }
                val media = mediaTypeOf(shown, entry.contentType)
                if (media.isEmpty()) continue
                out.add(
                    Entry(
                        name = fileName,
                        displayName = shown,
                        path = joinPath(path, fileName),
                        isDir = false,
                        size = entry.sizeBytes,
                        modifiedMs = entry.lastModifiedMs,
                        mediaType = media,
                        url = resolveHref(base, entry.href),
                    )
                )
            }
        }
        AppLog.d(
            TAG,
            "WEBDAV list: entries=${entries.size} dirs=${out.count { it.isDir }} " +
                "(slash=$dirsBySlash resourcetype/ctype=$dirsByType) " +
                "media=${out.count { it.isMedia }} files=${out.count { !it.isDir }} " +
                "archives=${out.count { it.mediaType == MediaTypes.ARCHIVE }} " +
                "dropped=$dropped",
        )
        return out.sortedBy { if (it.isDir) 0 else 1 }
    }

    /**
     * 发一次 PROPFIND 并把 multistatus 解析成条目，失败自动重试。
     *
     * 为什么需要重试：超大目录（PikPak 上一个 1 万多项目录）第一次常常直接
     * `IOException`（网关中途断流），而同一台服务器上的小目录每次都正常 —— 用户看到
     * 的就是"只有这个大文件夹打不开，提示网络不可达"。重试时改用精简请求体
     * （[WebDavProps.PROPFIND_BODY_LEAN]），响应体小一圈，成功率更高。
     *
     * 401/403/HTTP 状态错误属于确定性失败，**不重试**，直接上抛。
     */
    private fun fetchListing(
        collection: String,
        auth: String?,
        client: okhttp3.OkHttpClient,
        attempts: Int = BROWSE_ATTEMPTS,
    ): List<OnlineSourceRules.WebDavEntry> {
        val total = attempts.coerceIn(1, BROWSE_ATTEMPTS)
        var lastError: Throwable? = null
        for (attempt in 1..total) {
            val body = if (attempt == 1) WebDavProps.PROPFIND_BODY else WebDavProps.PROPFIND_BODY_LEAN
            val request = Request.Builder().url(collection)
                .header("User-Agent", WebDavProps.USER_AGENT)
                .apply { if (auth != null) header("Authorization", auth) }
                .header("Depth", "1")
                .method(
                    "PROPFIND",
                    body.toRequestBody("application/xml; charset=utf-8".toMediaType())
                )
                .build()
            try {
                return client.newCall(request).execute().use { response ->
                    if (response.code == 401 || response.code == 403) {
                        throw OnlineFetcher.FetchException("auth")
                    }
                    if (!response.isSuccessful) {
                        throw OnlineFetcher.FetchException("http:${response.code}")
                    }
                    val xml = response.peekBody(16L * 1024 * 1024).string()
                    OnlineSourceRules.parseWebDavListingStrict(xml)
                }
            } catch (t: OnlineFetcher.FetchException) {
                throw t
            } catch (t: Throwable) {
                lastError = t
                // 详细到 message：以前只记 simpleName，`IOException` 三个字等于没记。
                AppLog.w(
                    TAG,
                    "WEBDAV browse attempt $attempt/$total failed: " +
                        "${t.javaClass.simpleName}: ${t.message} (${collection.takeLast(40)})"
                )
                if (attempt < total) {
                    try {
                        Thread.sleep(BROWSE_RETRY_DELAY_MS * attempt)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
        }
        val t = lastError
        throw OnlineFetcher.FetchException(
            when (t) {
                is java.net.SocketTimeoutException -> "timeout"
                is java.io.IOException -> "network"
                else -> "parse"
            },
            cause = t,
        )
    }

    // --- 共用 -----------------------------------------------------------------

    /**
     * WebDAV 的 href 是 percent-encoded（`%E5%9B%BE%E7%89%87`）。
     *
     * 返回解码后的名字；**解码后含 `..` / `\` / `/` / 控制字符时返回 null**（这类名字既
     * 不能展示也不能下钻：服务端会把 `%2e%2e` 还原成路径穿越）。
     */
    private fun decodePercent(raw: String): String? {
        if (!raw.contains('%')) return raw
        val decoded = try {
            java.net.URLDecoder.decode(raw, "UTF-8")
        } catch (_: Throwable) {
            return null
        }
        if (decoded.contains("..") || decoded.contains('\\') || decoded.contains('/')) return null
        if (decoded.any { it.code < 0x20 }) return null
        return decoded
    }

    private fun mediaTypeOf(name: String, contentType: String?): String {
        val ext = OnlineSourceRules.mediaExtension(name, contentType, includeVideos = true)
            ?: return ""
        if (OnlineSourceRules.isVideoExtension(ext)) return MediaTypes.VIDEO
        return if (ext == "gif") MediaTypes.GIF else MediaTypes.IMAGE
    }

    private fun joinPath(dir: String, name: String): String {
        val d = dir.trim().trim('/')
        return if (d.isEmpty()) "/$name" else "/$d/$name"
    }

    private fun collectionUrl(source: OnlineSource, path: String): String {
        val base = source.webdavUrl.trim().trimEnd('/')
        val sub = path.trim().trim('/').ifEmpty { source.webdavPath.trim().trim('/') }
        return if (sub.isEmpty()) "$base/" else "$base/$sub/"
    }

    private fun resolveHref(base: URI, href: String): String = try {
        if (href.startsWith("http://") || href.startsWith("https://")) href
        else base.resolve(href).toString()
    } catch (_: Throwable) {
        href
    }

}
