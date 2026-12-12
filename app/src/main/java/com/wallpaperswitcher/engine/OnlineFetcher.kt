package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.OnlineSource
import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Network layer of the online wallpaper sources, built on OkHttp (already on
 * the classpath through Coil; a plain HttpURLConnection rejects the WebDAV
 * PROPFIND method on Android).
 *
 * Power / privacy choices, deliberately conservative:
 *
 *  - one request at a time (the sync is serialized), short timeouts, a hard cap
 *    of [MAX_DOWNLOAD_BYTES] per file and [MAX_NEW_PER_RUN] new files per run,
 *    so a scheduled sync cannot drain the battery or the user's data plan;
 *  - no idle sockets are kept (`ConnectionPool(0, …)`): once a sync is done its
 *    radio/CPU wakeups are over, which is what a background wallpaper fetch
 *    should cost;
 *  - the runtime log records the source type, host and HTTP status - never the
 *    full URL (it may carry a token) and never a credential;
 *  - OkHttp strips the Authorization header on a cross-host redirect, so the
 *    WebDAV password cannot be forwarded to another server.
 */
internal object OnlineFetcher {

    const val MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024
    /** 每次同步最多新增的文件数（避免一次跑满带宽/空间）。 */
    const val MAX_NEW_PER_RUN = 8
    private const val MAX_BING_ITEMS = 8
    private const val MAX_LISTING_BYTES = 4L * 1024 * 1024
    private const val CONNECT_TIMEOUT_SECONDS = 15L
    private const val READ_TIMEOUT_SECONDS = 30L
    private const val CALL_TIMEOUT_SECONDS = 90L

    /**
     * 下载尝试次数：网络抖动/断流重试，续传不从头来。
     *
     * 原来只有 3 次、且两次尝试之间**没有等待**——网盘网关被限流的瞬间会连着失败
     * 三次，用户看到的就是「下到一半停了」。多给一次机会并拉开间隔（见
     * [downloadBackoffMs]）才能真正吃掉瞬时抖动。
     */
    private const val DOWNLOAD_ATTEMPTS = 5

    /**
     * 连续被服务端"拒"（404 / 429 / 5xx）时的退避：1s、2s、4s、8s，封顶 8s。
     *
     * 为什么 404 也要退避：PikPak 这类网盘网关在速率超限时**不返回 429，而是把请求
     * 当成不存在的资源回 404**。实测一批 122 张图，失败序号是连续区间
     * （14-25、38-49、60-70、81-93、107-119），正好是"打得太快 → 被限流一段"。
     * 以前 404 被判成不可重试，那一整段就直接失败，用户看到的就是"只下载了一半"。
     */
    internal fun throttleBackoffMs(consecutiveRejects: Int): Long {
        val n = consecutiveRejects.coerceIn(1, 4)
        return (1000L shl (n - 1)).coerceAtMost(8000L)
    }

    /** 第 n 次尝试失败后的等待（线性退避）：500/1000/1500ms。 */
    private const val DOWNLOAD_RETRY_BACKOFF_MS = 500L

    /** 退避毫秒数（纯函数，单测覆盖；attempt 从 1 开始）。 */
    internal fun downloadBackoffMs(attempt: Int): Long =
        DOWNLOAD_RETRY_BACKOFF_MS * attempt.coerceAtLeast(1)

    /** 下载的读超时：媒体 CDN 会刻意限速，比列表请求宽松得多。 */
    private const val DOWNLOAD_READ_TIMEOUT_SECONDS = 120L

    /**
     * WebDAV 目录列表的读超时/总时长：一万多条的目录，PROPFIND 的响应体要几 MB，
     * 30 秒的共享超时经常刚好卡在边界上（日志里的 `WEBDAV browse failed:
     * SocketTimeoutException`）。
     */
    private const val WEBDAV_READ_TIMEOUT_SECONDS = 90L
    private const val WEBDAV_CALL_TIMEOUT_SECONDS = 180L

    /** 单次尝试的拷贝上限（与订阅源下载同值）：卡死的连接不能无限占用。 */
    private const val DOWNLOAD_COPY_TIMEOUT_MS = 5 * 60 * 1000L
    
    private const val TAG = "OnlineFetcher"

    private const val BING_ARCHIVE_URL =
        "https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=8"

    // --- 内置在线壁纸源（设置里的选项） -------------------------------------
    private const val APOD_PAGE_URL = "https://science.nasa.gov/apod/"
    private const val WIKIMEDIA_FEED_URL =
        "https://commons.wikimedia.org/w/api.php?action=featuredfeed&feed=potd"
    private const val NETBIAN_ORIGIN = "https://pic.netbian.com"
    private val NETBIAN_CATEGORIES = listOf(
        "/4kfengjing/", "/4kdongman/", "/4kmeinv/", "/4kziran/", "/4kyouxi/", "/4kqiche/",
    )
    private const val IOLIU_HOME = "https://bing.ioliu.cn/"

    /**
     * 目录列表请求体直接复用 [WebDavProps.PROPFIND_BODY]：以前这里自己维护一份，
     * 少了 `getcontenttype`，于是同步路径对「没有扩展名的媒体」和「Content-Type
     * 是目录的条目」都判不出来（浏览页用的是 WebDavProps 那份，所以两边行为不一致）。
     */
    private val PROPFIND_BODY = WebDavProps.PROPFIND_BODY

    /**
     * 保活连接池：下载一批图时**复用同一条 TLS 连接**。
     *
     * 共享的 [client] 用 `ConnectionPool(0, 1ms)`（列表请求一天几次，不值得养连接），
     * 但那对「一次导入几十张」是灾难：每张图都要重新 TCP + TLS 握手，PikPak 这种
     * Cloudflare 前端单次握手就要几百毫秒，20 张图光握手就白等十几秒。
     * 30 秒空闲后自然回收，不会让 radio 一直醒着。
     */
    private val keepAlivePool = ConnectionPool(5, 30L, TimeUnit.SECONDS)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            // No keep-alive sockets between syncs: an online source runs at most
            // a few times a day, so holding an idle connection only keeps the
            // radio awake for nothing.
            .connectionPool(ConnectionPool(0, 1L, TimeUnit.MILLISECONDS))
            .build()
    }

    /**
     * 下载专用客户端：**去掉总时长上限**（[client] 上的 90 秒 callTimeout 会把
     * 几十上百 MB 的视频从中途掐断），读超时放宽到 120 秒。其余（连接池、重定向、
     * 认证头由请求携带）沿用共享实例。
     */
    private val downloadClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(DOWNLOAD_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            // 下载走 HTTP/1.1：网盘网关（PikPak 的 dav 前端就在 Cloudflare 后面）
            // 在 HTTP/2 上经常中途 RST_STREAM，OkHttp 抛的是一条看不出原因的
            // IOException（日志里只剩 "network"），单连接既传响应头又传几十 MB
            // 的 body 时最容易踩到。列表请求仍用共享的 h2 客户端。
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(keepAlivePool)
            .build()
    }

    /**
     * WebDAV 专用客户端：**HTTP/1.1**。
     *
     * 网盘网关（PikPak 的 dav 前端在 Cloudflare 后面）在 HTTP/2 上会毫无征兆地
     * 甩 RST_STREAM，OkHttp 侧抛 StreamResetException —— 日志里成片的
     * `WEBDAV browse failed: StreamResetException` 和下载的 `reason=network` 就是它。
     * h1.1 下单条连接不会因为多路复用被重置，列表和下载都稳得多。
     */
    private val webDavClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(WEBDAV_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(WEBDAV_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(keepAlivePool)
            .build()
    }

    /** url -> 远端对象的校验值（ETag/Last-Modified）：续传时用 If-Range 证明没换过。 */
    private val downloadValidators = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** A remote file that can be downloaded. */
    data class RemoteItem(
        val remoteKey: String,
        val url: String,
        val displayName: String,
        val lastModifiedMs: Long = 0L,
        /**
         * 服务端声明的字节数（0 = 未知）。WebDAV 的 getcontentlength 能给出来，用它
         * 在**下载前**就执行体积护栏，别下完再删。
         */
        val size: Long = 0L,
    )

    sealed class Download {
        data class Success(
            val file: File,
            val contentHash: String,
            val extension: String,
            val etag: String,
            val lastModified: String,
        ) : Download()

        /** HTTP 304: the URL source still serves the media we already have. */
        data object NotModified : Download()

        data class Failure(val reason: String) : Download()
    }

    /** Thrown with a stable, language-neutral reason code (see OnlineResult). */
    class FetchException(
        val reason: String,
        val httpStatus: Int = 0,
        cause: Throwable? = null,
    ) : Exception(reason, cause)

    /**
     * 美人图 listing: the new images of the newest unprocessed albums plus the
     * albums that were fully processed (their `album:<id>` marker may be
     * written so the next sync moves on to the following albums).
     */
    data class MeirentuListing(
        val items: List<RemoteItem>,
        val completedAlbums: List<Long>,
    )

    /** Bing 每日图: the API lists the last days; the caller de-dupes by date. */
    suspend fun listBing(): List<RemoteItem> = withContext(Dispatchers.IO) {
        val request = requestBuilder(BING_ARCHIVE_URL).get().build()
        client.newCall(request).execute().use { response ->
            checkStatus(response, "BING")
            val body = response.peekBody(512 * 1024).string()
            val images = OnlineSourceRules.parseBingPayload(body)
            if (images.isEmpty()) throw FetchException("parse")
            images.take(MAX_BING_ITEMS).map { image ->
                RemoteItem(
                    remoteKey = image.remoteKey,
                    url = image.url,
                    displayName = "Bing_${image.remoteKey}.jpg",
                )
            }
        }
    }

    /** Plain GET of an HTML/JSON page with the caller's referer and a size cap. */
    private suspend fun getText(url: String, referer: String? = null): String =
        withContext(Dispatchers.IO) {
            val request = requestBuilder(url, credentials = null, referer = referer)
                // 部分站点（彼岸图网等）会按 UA/缺省头拒绝非浏览器请求。
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                checkStatus(response, "ONLINE")
                response.peekBody(MAX_LISTING_BYTES).string()
            }
        }

    /** NASA APOD: today's hero image (1 item; video days yield a parse error). */
    suspend fun listNasaApod(): List<RemoteItem> {
        val image = OnlineSourceRules.parseApodPage(getText(APOD_PAGE_URL))
            ?: throw FetchException("parse")
        return listOf(RemoteItem(image.remoteKey, image.url, image.displayName))
    }

    /** Wikimedia Commons picture of the day (Atom feed, newest first). */
    suspend fun listWikimedia(): List<RemoteItem> {
        val images = OnlineSourceRules.parseWikimediaFeed(getText(WIKIMEDIA_FEED_URL))
        if (images.isEmpty()) throw FetchException("parse")
        return images.take(MAX_NEW_PER_RUN)
            .map { RemoteItem(it.remoteKey, it.url, it.displayName) }
    }

    /** 彼岸图网: one random 4K category; each item's detail page holds the original. */
    suspend fun listNetbian(maxItems: Int): List<RemoteItem> = withContext(Dispatchers.IO) {
        var links: List<String> = emptyList()
        for (category in NETBIAN_CATEGORIES.shuffled()) {
            links = try {
                OnlineSourceRules.parseNetbianListing(getText(NETBIAN_ORIGIN + category))
            } catch (_: Throwable) {
                emptyList()
            }
            if (links.isNotEmpty()) break
        }
        if (links.isEmpty()) throw FetchException("parse")
        val out = ArrayList<RemoteItem>()
        for (link in links.take(maxItems)) {
            val image = try {
                // 详情页逐页抓取，放慢一点避免被站点限流（405）。
                kotlinx.coroutines.delay(350L)
                OnlineSourceRules.parseNetbianDetail(
                    getText(link, referer = "$NETBIAN_ORIGIN/"),
                    link,
                )
            } catch (_: Throwable) {
                null
            }
            if (image != null) out.add(RemoteItem(image.remoteKey, image.url, image.displayName))
        }
        if (out.isEmpty()) throw FetchException("parse")
        out
    }

    /** 必应壁纸站: home page cards -> detail pages -> full-resolution Bing URL. */
    suspend fun listIoliu(maxItems: Int): List<RemoteItem> = withContext(Dispatchers.IO) {
        val links = OnlineSourceRules.parseIoliuListing(getText(IOLIU_HOME)).take(maxItems)
        if (links.isEmpty()) throw FetchException("parse")
        val out = ArrayList<RemoteItem>()
        for (link in links) {
            val image = try {
                OnlineSourceRules.parseIoliuDetail(getText(link, referer = IOLIU_HOME))
            } catch (_: Throwable) {
                null
            }
            if (image != null) out.add(RemoteItem(image.remoteKey, image.url, image.displayName))
        }
        if (out.isEmpty()) throw FetchException("parse")
        out
    }

    /** WebDAV PROPFIND Depth:1 on the configured collection. */
    suspend fun listWebDav(
        source: OnlineSource,
        password: String,
        /**
         * 是否把视频也列出来（网盘来源可开）。默认 false = 维持历史行为：内置源/
         * 老配置只看图片，WebDAV 目录里的视频被跳过。
         */
        includeVideos: Boolean = false,
    ): List<RemoteItem> = withContext(Dispatchers.IO) {
        val collection = webDavCollectionUrl(source)
        val credentials = OnlineSourceRules.basicAuthHeader(source.username, password)
        val request = requestBuilder(collection, credentials)
            .header("Depth", "1")
            .method(
                "PROPFIND",
                PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType()),
            )
            .build()
        webDavClient.newCall(request).execute().use { response ->
            checkStatus(response, "WEBDAV")
            val xml = response.peekBody(MAX_LISTING_BYTES).string()
            val entries = try {
                OnlineSourceRules.parseWebDavListingStrict(xml)
            } catch (t: Throwable) {
                AppLog.w(
                    TAG,
                    "WEBDAV listing parse failed (${xml.length} chars): " +
                        "${t.javaClass.simpleName}: ${t.message}"
                )
                throw FetchException("parse")
            }
            if (entries.isEmpty()) throw FetchException("parse")
            val base = URI(collection)
            entries
                .filter { entry ->
                    // 统一准入：只放行图片/视频，垃圾文件与"伪装成图片的 HTML"都挡掉。
                    OnlineSourceRules.isMediaEntry(entry.href, entry.contentType, includeVideos)
                }
                // 只接受与配置 collection 同 scheme/host/port 的条目：requestBuilder()
                // 会把 Basic 口令附到最终 URL 上，跨主机 href 等于把口令交出去。
                .filter { entry -> sameOrigin(base, resolveHref(base, entry.href)) }
                .sortedByDescending { it.lastModifiedMs }
                .map { entry ->
                    RemoteItem(
                        // 去重键与浏览页同口径：文件名（percent-encoded，和 OnlineBrowser.Entry.path
                        // 在"仅列一层"时的值一致），以前用 href 导致同步/手动添加互不命中。
                        remoteKey = OnlineSourceRules.safeRemoteName(entry.href) ?: entry.href,
                        url = resolveHref(base, entry.href),
                        displayName = displayNameOf(entry.href),
                        lastModifiedMs = entry.lastModifiedMs,
                        // PROPFIND 已经请求了 getcontentlength（见 PROPFIND_BODY），
                        // 用它做下载前的体积护栏。
                        size = entry.sizeBytes,
                    )
                }
        }
    }

    /**
     * 美人图 (meirentu.club): scrape a listing page for album links and walk
     * the first [MAX_ALBUM_PAGES] pages of the newest albums that do not have
     * an `album:<id>` marker yet.
     *
     * One album page shows three full-size photos (the covers in the listing
     * are only 560x850 thumbnails), so an album contributes up to
     * `MAX_ALBUM_PAGES * 3` images; [maxItems] caps one sync.
     */
    suspend fun listMeirentu(
        source: OnlineSource,
        knownKeys: Set<String>,
        maxItems: Int,
    ): MeirentuListing = withContext(Dispatchers.IO) {
        val listingUrl = source.url
        val origin = OnlineSourceRules.originOf(listingUrl) ?: throw FetchException("bad_url")
        val pagesPerAlbum = OnlineSourceRules.normalizePagesPerAlbum(source.pagesPerAlbum)
        val listingHtml = httpGetText(listingUrl, origin, 2L * 1024 * 1024)
        val albumIds = OnlineSourceRules.parseMeirentuAlbumIds(listingHtml)
        if (albumIds.isEmpty()) throw FetchException("parse")
        val items = ArrayList<RemoteItem>()
        val completed = ArrayList<Long>()
        for (albumId in albumIds) {
            if (items.size >= maxItems) break
            if ("album:$albumId" in knownKeys) continue
            var albumDone = true
            var pageLoadFailed = false
            for (page in 1..pagesPerAlbum) {
                val pageUrl = OnlineSourceRules.meirentuAlbumPageUrl(listingUrl, albumId, page)
                val pageHtml = try {
                    httpGetText(pageUrl, origin, MAX_LISTING_BYTES)
                } catch (t: FetchException) {
                    if (t.reason == "not_found") {
                        // A missing page 1 is a stale album link (mark it done);
                        // a missing later page just means "no more pages".
                        albumDone = true
                        pageLoadFailed = page == 1
                        break
                    }
                    throw t
                }
                for (url in OnlineSourceRules.parseMeirentuImageUrls(pageHtml, albumId, pageUrl)) {
                    if (url in knownKeys) continue
                    if (items.any { it.remoteKey == url }) continue
                    if (items.size >= maxItems) {
                        // The album is only half consumed: do NOT mark it, so
                        // the next sync continues with its remaining images.
                        albumDone = false
                        break
                    }
                    items.add(
                        RemoteItem(
                            remoteKey = url,
                            url = url,
                            displayName = displayNameOf(url),
                        )
                    )
                }
                if (!albumDone) break
            }
            if (albumDone) completed.add(albumId)
            if (pageLoadFailed) continue
        }
        MeirentuListing(items = items, completedAlbums = completed)
    }

    /**
     * 美人图 manual mode: the images the user ticked in the picker, in their
     * order. [maxItems] still bounds one sync; the rest are picked up by the
     * next run (the pick list itself stays stored on the source).
     */
    fun selectedMeirentuItems(
        selectedUrls: List<String>,
        knownKeys: Set<String>,
        maxItems: Int,
    ): List<RemoteItem> =
        selectedUrls.asSequence()
            .filter { it !in knownKeys }
            .take(maxItems)
            .map { url ->
                RemoteItem(remoteKey = url, url = url, displayName = displayNameOf(url))
            }
            .toList()

    /** Picker: album cards of a listing page (cover + label). */
    suspend fun listMeirentuAlbums(listingUrl: String): List<OnlineSourceRules.MeirentuAlbum> =
        withContext(Dispatchers.IO) {
            val origin = OnlineSourceRules.originOf(listingUrl) ?: throw FetchException("bad_url")
            val html = httpGetText(listingUrl, origin, 2L * 1024 * 1024)
            val albums = OnlineSourceRules.parseMeirentuAlbums(html, listingUrl)
            if (albums.isEmpty()) throw FetchException("parse")
            albums
        }

    /** Picker: the full-size image URLs of one album page. */
    suspend fun listMeirentuAlbumImages(
        listingUrl: String,
        albumId: Long,
        page: Int,
    ): List<String> = withContext(Dispatchers.IO) {
        val origin = OnlineSourceRules.originOf(listingUrl) ?: throw FetchException("bad_url")
        val pageUrl = OnlineSourceRules.meirentuAlbumPageUrl(listingUrl, albumId, page)
        val html = httpGetText(pageUrl, origin, MAX_LISTING_BYTES)
        OnlineSourceRules.parseMeirentuImageUrls(html, albumId, pageUrl)
    }

    /**
     * Download one item into [targetDir]. For a URL source ([useValidators])
     * the previous ETag / Last-Modified is sent, so an unchanged endpoint
     * answers 304 and nothing is transferred.
     *
     * 与**订阅源视频下载**（[com.wallpaperswitcher.engine.RssMediaImporter]）对齐：
     *
     *  - **不带总时长上限的客户端**：网盘里的片子动辄几十上百 MB，原来那个 90 秒
     *    `callTimeout` 会在下到一半时直接掐断（订阅那条早就改成 0 了）；
     *  - **断点续传**：按 URL 固定临时文件名，重试时发 `Range: bytes=<已下>-`，
     *    并用 `If-Range` 证明远端对象没变（变了服务端回 200，就从头下，绝不把两个
     *    版本的字节拼成一个坏文件）；
     *  - **重试**：网络/5xx/超时/不完整重试；403/类型不符/超限不重试；404 前两次也重试
     *    （网关限流会把它伪装成 404，见 [throttleBackoffMs]）；
     *  - **完整性校验**：服务端给了 Content-Length 就必须下满，否则当可重试错误，
     *    别把"只有前几帧"的残缺视频存成壁纸（表现为黑屏但有声音）；
     *  - **进度节流**：200ms 一次（原来每个 64KB 块都回调，300MB 的视频会向
     *    分组页推几千次状态）。
     */
    suspend fun download(
        source: OnlineSource,
        password: String,
        item: RemoteItem,
        targetDir: File,
        useValidators: Boolean,
        referer: String? = null,
        /** 本次允许的最大字节数：图片 100MB，视频由调用方按设置给（默认 300MB）。 */
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
        /** 允许视频容器（与 [listWebDav] 的 includeVideos 保持一致）。 */
        includeVideos: Boolean = false,
        /** 下载进度回调（已写字节, 总字节；总字节 0 = 服务端没给 Content-Length）。 */
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Download = withContext(Dispatchers.IO) {
        // SMB（网上邻居）：走自己的流式下载，不进下面的 HTTP 重试/续传/Range 逻辑。
        if (SmbClient.isSmb(item.url)) {
            return@withContext downloadFromSmb(
                source = source,
                password = password,
                item = item,
                targetDir = targetDir,
                maxBytes = maxBytes,
                onProgress = onProgress,
            )
        }
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return@withContext Download.Failure("storage")
        }
        val credentials = OnlineSourceRules.basicAuthHeader(source.username, password)
        // 临时文件按 URL 固定命名（不是 createTempFile）：续传要在下一次尝试里找回
        // 已经下到一半的字节。
        val temp = File(targetDir, "dl_" + Hashes.sha256Hex(item.url).take(16) + ".tmp")
        var reason = "network"
        var attempt = 0
        // 最近一次尝试的落盘字节数/声明总长：失败日志里带上它，才能区分
        // 「一次都没连上」和「真的下到一半断了」。
        var lastDone = 0L
        var lastTotal = 0L
        var lastDetail = ""
        // 连续"被拒"（限流伪装成 404 等）：连着被拒就成倍拉长等待，一旦下载成功立刻归零。
        var consecutiveRejects = 0
        val trackedProgress: (Long, Long) -> Unit = { done, total ->
            lastDone = done
            if (total > 0L) lastTotal = total
            onProgress(done, total)
        }
        while (attempt < DOWNLOAD_ATTEMPTS) {
            attempt++
            val result = try {
                attemptDownload(
                    item = item,
                    credentials = credentials,
                    source = source,
                    temp = temp,
                    useValidators = useValidators,
                    referer = referer,
                    maxBytes = maxBytes,
                    includeVideos = includeVideos,
                    attempt = attempt,
                    onProgress = trackedProgress,
                    // 调用方取消（离开页面/被替换的下载）时必须立刻停：
                    // 每读一块问一次，别等下完再发现没人要了。
                    isCancelled = { !isActive },
                )
            } catch (t: FetchException) {
                temp.delete()
                return@withContext Download.Failure(t.reason)
            } catch (t: Throwable) {
                lastDetail = t.javaClass.simpleName + ": " + (t.message ?: "-")
                DownloadAttempt.Fail(classify(t), retryable = true)
            }
            when (result) {
                is DownloadAttempt.Ok -> return@withContext result.result
                DownloadAttempt.NotModified -> return@withContext Download.NotModified
                is DownloadAttempt.Fail -> {
                    reason = result.reason
                    if (!result.retryable) {
                        // 取消/中断时保留已下的字节（下一次点同一个文件可以续传），
                        // 其余失败把半截临时文件清掉，别在应用目录里留垃圾。
                        if (!result.keepPartial) temp.delete()
                        return@withContext Download.Failure(reason)
                    }
                    if (reason == "not_found" || reason == "rate_limited" || reason == "server") {
                        consecutiveRejects++
                    } else {
                        consecutiveRejects = 0
                    }
                    AppLog.w(
                        TAG,
                        "download attempt $attempt/$DOWNLOAD_ATTEMPTS failed ($reason) " +
                            "after=$lastDone/$lastTotal rejects=$consecutiveRejects" +
                            (if (lastDetail.isEmpty()) "" else " ex=$lastDetail") +
                            ": " + item.url.takeLast(60),
                    )
                    // 排队重试前的退避：网关限流是「秒级」的，连着撞三次等于一次。
                    // 被拒（而不是断流）时按连续次数成倍退避，给限流窗口让路。
                    if (attempt < DOWNLOAD_ATTEMPTS) {
                        val wait = if (consecutiveRejects > 0) {
                            throttleBackoffMs(consecutiveRejects)
                        } else {
                            downloadBackoffMs(attempt)
                        }
                        delayInFetcher(wait)
                    }
                }
            }
        }
        temp.delete()
        Download.Failure(reason)
    }

    /** 下载重试前的等待（挂起点，取消时立刻抛出）。 */
    private suspend fun delayInFetcher(ms: Long) {
        kotlinx.coroutines.delay(ms)
    }

    /** 单次下载尝试的结果（续传/重试由 [download] 的外层循环决定）。 */
    private sealed class DownloadAttempt {
        class Ok(val result: Download.Success) : DownloadAttempt()
        data object NotModified : DownloadAttempt()
        class Fail(
            val reason: String,
            val retryable: Boolean,
            /** true = 临时文件里的半截数据还能续传，别删。 */
            val keepPartial: Boolean = false,
        ) : DownloadAttempt()
    }

    /** 一次 GET（可能带 Range 续传）。不删除临时文件：外层决定续传还是丢弃。 */
    private fun attemptDownload(
        item: RemoteItem,
        credentials: String?,
        source: OnlineSource,
        temp: File,
        useValidators: Boolean,
        referer: String?,
        maxBytes: Long,
        includeVideos: Boolean,
        /** 第几次尝试（1 起）：404 只在前两次重试，避免真·失效链接白等。 */
        attempt: Int,
        onProgress: (Long, Long) -> Unit,
        isCancelled: () -> Boolean,
    ): DownloadAttempt {
        val attemptStartedAt = android.os.SystemClock.elapsedRealtime()
        val already = if (temp.exists()) temp.length() else 0L
        val builder = requestBuilder(item.url, credentials, referer)
            // 显式要求不压缩：OkHttp 默认加 Accept-Encoding: gzip 并透明解压，
            // 于是 body.contentLength() 拿到的是压缩后的长度，和写盘的字节数对不上，
            // 「完整性校验」会把已经下完的文件误判成残缺而反复重下。
            .header("Accept-Encoding", "identity")
            .get()
        // 只有"从头下"才发条件请求：带 Range 时用 If-Range 表达"对象没变就续"。
        if (useValidators && already <= 0L) {
            if (source.etag.isNotEmpty()) builder.header("If-None-Match", source.etag)
            if (source.lastModified.isNotEmpty()) {
                builder.header("If-Modified-Since", source.lastModified)
            }
        }
        if (already > 0L) {
            builder.header("Range", "bytes=$already-")
            downloadValidators[item.url]?.let { builder.header("If-Range", it) }
        }
        downloadClient.newCall(builder.build()).execute().use { response ->
            if (response.code == 304) return DownloadAttempt.NotModified
            if (response.code == 416) {
                // 临时文件已经到/超过远端长度：丢掉重来，别在这里死循环。
                AppLog.w(TAG, "range not satisfiable, restarting: ${item.url.takeLast(50)}")
                temp.delete()
                return DownloadAttempt.Fail("range", retryable = true)
            }
            if (!response.isSuccessful) {
                val code = response.code
                // 4xx 再试也一样（408/429 是"稍后再来"）。
                // 404/410：网盘网关限流时会伪装成"资源不存在"，前两次照样重试。
                val notFoundMaybeThrottled = (code == 404 || code == 410) && attempt <= 2
                val retryable = code >= 500 || code == 408 || code == 429 || notFoundMaybeThrottled
                if (notFoundMaybeThrottled) {
                    AppLog.w(TAG, "HTTP $code on ${item.url.takeLast(50)} (maybe throttling, retrying)")
                }
                return DownloadAttempt.Fail(httpReason(code), retryable)
            }
            val body = response.body ?: return DownloadAttempt.Fail("empty", retryable = true)
            // 远端对象变了（If-Range 被拒）→ 服务端回 200：下面用 resume=false 重写。
            val resume = already > 0L && response.code == 206
            if (already > 0L && response.code == 200) {
                AppLog.d(TAG, "remote object changed, restarting: ${item.url.takeLast(40)}")
                downloadValidators.remove(item.url)
            }
            response.header("ETag")?.let { downloadValidators[item.url] = it }
                ?: response.header("Last-Modified")?.let { downloadValidators[item.url] = it }
            val extension =
                OnlineSourceRules.mediaExtension(
                    item.url, response.header("Content-Type"), includeVideos
                ) ?: return DownloadAttempt.Fail("not_image", retryable = false)
            val base = if (resume) already else 0L
            val declared = body.contentLength()
            val total = if (declared > 0L) base + declared else 0L
            if (base + declared > maxBytes || (declared > 0L && declared > maxBytes)) {
                return DownloadAttempt.Fail("too_large", retryable = false)
            }
            val digest = Hashes.sha256Digest()
            if (resume) {
                // 续传：摘要先吃进磁盘上已有的字节，最终 hash 才是整份文件的。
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
            var lastReportAt = 0L
            val copied = body.byteStream().use { input ->
                FileOutputStream(temp, resume).use { output ->
                    StreamCopy.copy(
                        input = input,
                        output = output,
                        maxBytes = (maxBytes - base).coerceAtLeast(0L),
                        deadlineAtMs = android.os.SystemClock.elapsedRealtime() +
                            DOWNLOAD_COPY_TIMEOUT_MS,
                        nowMs = { android.os.SystemClock.elapsedRealtime() },
                        isCancelled = isCancelled,
                        onChunk = { buffer, read ->
                            digest.update(buffer, 0, read)
                            written += read
                            val nowAt = android.os.SystemClock.elapsedRealtime()
                            if (DownloadProgress.shouldReport(nowAt, lastReportAt)) {
                                lastReportAt = nowAt
                                onProgress(base + written, total)
                            }
                        },
                    )
                }
            }
            // 收尾补报：最后一次节流之后剩下的字节也要让进度走到底。
            if (written > 0L) onProgress(base + written, total)
            if (copied.timedOut) {
                if (!resume) temp.delete()
                return DownloadAttempt.Fail("timeout", retryable = true)
            }
            if (copied.cancelled) {
                // 取消不是失败：保留已下的字节（下次可续），也不要重试。
                return DownloadAttempt.Fail("cancelled", retryable = false, keepPartial = true)
            }
            if (copied.exceededLimit) {
                temp.delete()
                return DownloadAttempt.Fail("too_large", retryable = false)
            }
            if (written <= 0L) {
                if (!resume) temp.delete()
                return DownloadAttempt.Fail("empty", retryable = true)
            }
            // 完整性：服务端声明了长度就必须下满，否则留着 temp 让下一次续传。
            if (total > 0L && base + written < total) {
                AppLog.w(
                    TAG,
                    "incomplete download (${base + written}/$total): ${item.url.takeLast(50)}",
                )
                return DownloadAttempt.Fail("incomplete", retryable = true)
            }
            // 每个文件的真实速率：用户抱怨"下载慢"时，这一行直接给出结论
            // （是链路慢、还是每条都在重新握手、还是服务端限速）。
            val elapsed = (android.os.SystemClock.elapsedRealtime() - attemptStartedAt)
                .coerceAtLeast(1L)
            AppLog.d(
                TAG,
                "downloaded ${base + written} bytes in ${elapsed}ms " +
                    "(${(written * 1000L / elapsed) / 1024L} KB/s" +
                    (if (resume) ", resumed from $already" else "") + "): " +
                    item.url.takeLast(40),
            )
            downloadValidators.remove(item.url)
            return DownloadAttempt.Ok(
                Download.Success(
                    file = temp,
                    contentHash = Hashes.finishHex(digest),
                    extension = extension,
                    etag = response.header("ETag").orEmpty(),
                    lastModified = response.header("Last-Modified").orEmpty(),
                )
            )
        }
    }


    /**
     * SMB 下载：流式写临时文件 + 边写边算摘要，成功后交给 [com.wallpaperswitcher.engine.OnlineSync]
     * 的 `storeDownloaded` 改名入库（和 HTTP 路径同一个收尾）。
     *
     * 只重试 [SMB_DOWNLOAD_ATTEMPTS] 次：SMB 失败基本是"NAS 睡着 / 网络断了"，
     * 重试价值低，再重试只会让用户干等。
     */
    private suspend fun downloadFromSmb(
        source: OnlineSource,
        password: String,
        item: RemoteItem,
        targetDir: File,
        maxBytes: Long,
        onProgress: (Long, Long) -> Unit,
    ): Download = withContext(Dispatchers.IO) {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return@withContext Download.Failure("storage")
        }
        val temp = File(targetDir, "dl_" + Hashes.sha256Hex(item.url).take(16) + ".tmp")
        val digest = Hashes.sha256Digest()
        var lastReason = "network"
        for (attempt in 1..SMB_DOWNLOAD_ATTEMPTS) {
            try {
                if (temp.exists()) temp.delete()
                digest.reset()
                SmbClient.download(
                    url = item.url,
                    user = source.username,
                    password = password,
                    sink = temp,
                    maxBytes = maxBytes,
                    onProgress = onProgress,
                    digest = digest,
                )
                val extension =
                    OnlineSourceRules.mediaExtension(item.displayName, null, true)
                        ?: OnlineSourceRules.mediaExtension(item.url, null, true)
                        ?: "bin"
                AppLog.d(
                    TAG,
                    "smb downloaded ${temp.length()} bytes: " + item.url.takeLast(48),
                )
                return@withContext Download.Success(
                    file = temp,
                    contentHash = Hashes.finishHex(digest),
                    extension = extension,
                    etag = "",
                    lastModified = if (item.lastModifiedMs > 0L) {
                        item.lastModifiedMs.toString()
                    } else {
                        ""
                    },
                )
            } catch (e: SmbClient.SmbBrowseException) {
                // 确定性失败（不存在 / 太大 / 不完整）：不重试。
                temp.delete()
                return@withContext Download.Failure(e.reason)
            } catch (t: Throwable) {
                lastReason = "network"
                temp.delete()
                if (attempt < SMB_DOWNLOAD_ATTEMPTS) {
                    kotlinx.coroutines.delay(downloadBackoffMs(attempt))
                } else {
                    AppLog.w(TAG, "smb download failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
        Download.Failure(lastReason)
    }

    /** SMB 下载的重试次数（见 [downloadFromSmb]）。 */
    private const val SMB_DOWNLOAD_ATTEMPTS = 2

    /** 共享的 OkHttp 实例（「测试连接」等探针复用，别开第二个连接池）。 */
    internal fun httpClient(): OkHttpClient = client

    /** WebDAV 用的 HTTP/1.1 客户端（列表与浏览都走它，见 [webDavClient]）。 */
    internal fun webDavHttpClient(): OkHttpClient = webDavClient

    /** URL of a TYPE_URL source with its validators, for tests/diagnostics. */
    fun webDavCollectionUrl(source: OnlineSource): String {
        val base = source.webdavUrl.trim().trimEnd('/')
        val path = source.webdavPath.trim().trim('/')
        val suffix = if (path.isEmpty()) "" else "/$path"
        return "$base$suffix/"
    }

    private fun requestBuilder(
        url: String,
        credentials: String? = null,
        referer: String? = null,
    ): Request.Builder {
        when (OnlineSourceRules.endpointPolicy(url)) {
            OnlineSourceRules.EndpointPolicy.NEEDS_HTTPS -> throw FetchException("https_required")
            OnlineSourceRules.EndpointPolicy.INVALID -> throw FetchException("bad_url")
            OnlineSourceRules.EndpointPolicy.OK -> Unit
        }
        val builder = try {
            Request.Builder().url(url)
        } catch (t: Throwable) {
            throw FetchException("bad_url", cause = t)
        }
        builder.header("User-Agent", WebDavProps.USER_AGENT)
        if (credentials != null) builder.header("Authorization", credentials)
        if (referer != null) builder.header("Referer", referer)
        return builder
    }

    /** Plain GET of an HTML/JSON page with a hard size cap. */
    private fun httpGetText(url: String, referer: String, maxBytes: Long): String {
        val request = requestBuilder(url, credentials = null, referer = referer).get().build()
        client.newCall(request).execute().use { response ->
            checkStatus(response, "GET")
            return response.peekBody(maxBytes).string()
        }
    }

    private fun checkStatus(response: Response, label: String) {
        val status = response.code
        AppLog.d(TAG, "$label ${response.request.url.host} -> $status")
        if (!response.isSuccessful) throw FetchException(httpReason(status), status)
    }

    private fun resolveHref(base: URI, href: String): String =
        try {
            base.resolve(href).toString()
        } catch (_: Exception) {
            href
        }

    /** 与配置的 collection 同 scheme+host+port 才允许附上 Basic 口令
     *  （见 requestBuilder）。 */
    private fun sameOrigin(base: URI, url: String): Boolean = try {
        val u = URI(url)
        u.scheme.equals(base.scheme, true) &&
            u.host.equals(base.host, true) &&
            effectivePort(u) == effectivePort(base)
    } catch (_: Exception) {
        false
    }

    private fun effectivePort(u: URI): Int = when {
        u.port > 0 -> u.port
        u.scheme.equals("https", true) -> 443
        else -> 80
    }

    private fun displayNameOf(href: String): String {
        val raw = href.substringBefore('?').trimEnd('/').substringAfterLast('/')
        return try {
            URLDecoder.decode(raw, "UTF-8").ifBlank { "online.jpg" }
        } catch (_: Exception) {
            raw.ifBlank { "online.jpg" }
        }
    }

    private fun httpReason(status: Int): String = when (status) {
        401 -> "auth"
        403 -> "forbidden"
        404 -> "not_found"
        429 -> "rate_limited"
        in 500..599 -> "server"
        else -> "http_$status"
    }

    fun classify(t: Throwable): String = when (t) {
        is FetchException -> t.reason
        is UnknownHostException -> "network"
        is SocketTimeoutException -> "timeout"
        is SSLException -> "ssl"
        is IOException -> "network"
        else -> "unknown"
    }
}
