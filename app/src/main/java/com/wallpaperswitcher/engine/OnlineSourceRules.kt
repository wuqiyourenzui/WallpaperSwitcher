package com.wallpaperswitcher.engine

import java.io.StringReader
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource

/**
 * Pure rules of the online wallpaper sources: interval limits, endpoint
 * policy, Bing/WebDAV parsing and the small string helpers. Kept free of
 * Android types so every rule is unit-testable on the JVM.
 *
 * Privacy model (see [endpointPolicy]): HTTPS is always allowed; cleartext
 * HTTP is only allowed for a private / local address (a NAS on the same LAN),
 * where the traffic never leaves the user's network. A public `http://` URL is
 * rejected instead of silently sending the user's request in the clear.
 */
object OnlineSourceRules {

    /** Bing image archive entry (one calendar day). */
    data class BingImage(val remoteKey: String, val url: String, val title: String)

    /** WebDAV PROPFIND entry. */
    data class WebDavEntry(
        val href: String,
        val lastModifiedMs: Long,
        val sizeBytes: Long,
        /**
         * PROPFIND 里的 `getcontenttype`（可能为空）。
         *
         * 用来识别**没有扩展名的媒体**（NAS 上很常见：`DCIM/100APPLE/IMG_0001`
         * 这种），同时也能把"扩展名像图片、其实是 HTML 错误页"的条目挡掉。
         */
        val contentType: String = "",
        /**
         * PROPFIND 的 `resourcetype` 里带 `<collection/>`。
         *
         * 有的服务端（PikPak 等）返回的目录 href **不带结尾斜杠**，只靠 href 判断
         * 目录会全部落成"文件"，然后被媒体过滤掉 → 浏览界面只剩文件、看不到文件夹。
         */
        val isCollection: Boolean = false,
    )

    /** 美人图 listing card: album id + its small cover + the model label. */
    data class MeirentuAlbum(
        val id: Long,
        val coverUrl: String,
        val label: String,
    )

    enum class EndpointPolicy { OK, NEEDS_HTTPS, INVALID }

    /**
     * Stable, language-neutral result code stored in
     * [com.wallpaperswitcher.data.OnlineSource.lastResult]. The UI localizes it
     * (so the stored text never depends on the language at fetch time).
     */
    data class ResultInfo(
        val isError: Boolean,
        val added: Int,
        val skipped: Int,
        val reason: String,
    )

    fun encodeOk(added: Int, skipped: Int): String = "ok:$added:$skipped"

    fun encodeError(reason: String): String = "err:$reason"

    fun decodeResult(raw: String): ResultInfo? {
        if (raw.startsWith("ok:")) {
            val parts = raw.split(':')
            if (parts.size != 3) return null
            return ResultInfo(
                isError = false,
                added = parts[1].toIntOrNull() ?: 0,
                skipped = parts[2].toIntOrNull() ?: 0,
                reason = "",
            )
        }
        if (raw.startsWith("err:")) {
            return ResultInfo(true, 0, 0, raw.removePrefix("err:"))
        }
        return null
    }

    /** WorkManager's periodic minimum is 15 minutes, so that is the floor. */
    fun normalizeIntervalMinutes(requested: Int): Int {
        val fallback = com.wallpaperswitcher.data.OnlineSource.DEFAULT_INTERVAL_MINUTES
        val value = if (requested <= 0) fallback else requested
        return value.coerceIn(
            com.wallpaperswitcher.data.OnlineSource.MIN_INTERVAL_MINUTES,
            com.wallpaperswitcher.data.OnlineSource.MAX_INTERVAL_MINUTES,
        )
    }

    fun normalizeKeepCount(requested: Int): Int =
        requested.coerceIn(0, com.wallpaperswitcher.data.OnlineSource.MAX_KEEP_COUNT)

    fun normalizePagesPerAlbum(requested: Int): Int {
        val value = if (requested <= 0) {
            com.wallpaperswitcher.data.OnlineSource.DEFAULT_PAGES_PER_ALBUM
        } else {
            requested
        }
        return value.coerceIn(
            com.wallpaperswitcher.data.OnlineSource.MIN_PAGES_PER_ALBUM,
            com.wallpaperswitcher.data.OnlineSource.MAX_PAGES_PER_ALBUM,
        )
    }

    fun normalizeMaxPerRun(requested: Int): Int {
        val value = if (requested <= 0) {
            com.wallpaperswitcher.data.OnlineSource.DEFAULT_MAX_PER_RUN
        } else {
            requested
        }
        return value.coerceIn(
            com.wallpaperswitcher.data.OnlineSource.MIN_MAX_PER_RUN,
            com.wallpaperswitcher.data.OnlineSource.MAX_MAX_PER_RUN,
        )
    }

    /** 美人图 manual pick list: one URL per line, blanks and duplicates removed. */
    fun parseSelectedImages(raw: String): List<String> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

    fun encodeSelectedImages(urls: Collection<String>): String =
        urls.joinToString("\n")

    /**
     * https is always fine. http is only fine when [host] is private / local
     * (LAN NAS, localhost), because that traffic cannot leave the user's own
     * network; anything else must be upgraded to https.
     */
    /**
     * @param allowCleartext when true (imported 阅读 subscription sources) a
     *   public `http://` endpoint is accepted as well - Legado itself allows
     *   it, and the user explicitly imported that source. Online wallpaper
     *   sources keep the stricter HTTPS-only default.
     */
    fun endpointPolicy(raw: String, allowCleartext: Boolean = false): EndpointPolicy {
        val uri = try {
            URI(raw.trim())
        } catch (_: Exception) {
            return EndpointPolicy.INVALID
        }
        val scheme = uri.scheme?.lowercase() ?: return EndpointPolicy.INVALID
        val host = uri.host?.lowercase() ?: return EndpointPolicy.INVALID
        return when (scheme) {
            "https" -> EndpointPolicy.OK
            "http" -> if (allowCleartext || isPrivateHost(host)) EndpointPolicy.OK
            else EndpointPolicy.NEEDS_HTTPS
            else -> EndpointPolicy.INVALID
        }
    }

    fun isPrivateHost(host: String): Boolean {
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || h == "::1" || h.endsWith(".local") || h.endsWith(".lan")) return true
        val parts = h.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return when {
            a == 127 -> true
            a == 10 -> true
            a == 192 && b == 168 -> true
            a == 172 && b in 16..31 -> true
            a == 169 && b == 254 -> true
            else -> false
        }
    }

    /** `https://www.bing.com` + the API's relative `url` field. */
    fun resolveBingUrl(relative: String): String {
        val value = relative.trim()
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        return "https://www.bing.com" + if (value.startsWith("/")) value else "/$value"
    }

    /**
     * Parse the Bing HPImageArchive response:
     * `{"images":[{"url":"/th?id=...", "enddate":"20261002", "title":"..."}]}`.
     * Uses the project's own [Json] reader (`org.json` is a stub in unit tests).
     * Malformed input yields an empty list instead of throwing.
     */
    fun parseBingPayload(json: String): List<BingImage> {
        val root = try {
            Json.parse(json)
        } catch (_: Exception) {
            return emptyList()
        }
        val images = (root as? Map<*, *>)?.get("images") as? List<*> ?: return emptyList()
        return images.mapNotNull { raw ->
            val map = raw as? Map<*, *> ?: return@mapNotNull null
            val url = map["url"] as? String ?: return@mapNotNull null
            val endDate = map["enddate"] as? String ?: return@mapNotNull null
            if (url.isBlank() || endDate.isBlank()) return@mapNotNull null
            BingImage(
                remoteKey = endDate,
                url = resolveBingUrl(url),
                title = map["title"] as? String ?: "",
            )
        }
    }

    /**
     * Parse a WebDAV PROPFIND listing. Namespace prefixes vary between servers
     * (`D:`, `d:`, `lp1:`), so the walker matches by local name only. External
     * entities are disabled: the XML comes from the network and must never be
     * able to read a local file or make a request.
     */
    fun parseWebDavListing(xml: String): List<WebDavEntry> =
        try {
            parseWebDavListingStrict(xml)
        } catch (_: Throwable) {
            emptyList()
        }

    /**
     * Same as [parseWebDavListing] but propagates a malformed document, so the
     * fetcher can log *why* a listing failed instead of a generic "parse".
     */
    fun parseWebDavListingStrict(xml: String): List<WebDavEntry> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // Android's default factory throws UnsupportedOperationException for
            // XInclude / entity-expansion toggles; the features that matter are
            // attempted separately below.
            try {
                isExpandEntityReferences = false
            } catch (_: Throwable) {
            }
            try {
                isXIncludeAware = false
            } catch (_: Throwable) {
            }
            setFeatureQuietly(
                "http://apache.org/xml/features/disallow-doctype-decl", true
            )
            setFeatureQuietly(
                "http://xml.org/sax/features/external-general-entities", false
            )
            setFeatureQuietly(
                "http://xml.org/sax/features/external-parameter-entities", false
            )
        }
        val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        val out = ArrayList<WebDavEntry>()
        walk(doc.documentElement, out)
        return out
    }

    /** HTTP Basic header, or null when the source has no credentials. */
    fun basicAuthHeader(user: String, password: String): String? =
        if (user.isEmpty() && password.isEmpty()) null
        else "Basic " + Base64.getEncoder()
            .encodeToString("$user:$password".toByteArray(Charsets.UTF_8))

    /**
     * Image extension from the Content-Type first, then the URL path. Returns
     * null when the payload is not one of the image types the app can show
     * (an HTML error page served with 200 must never be stored as a wallpaper).
     */
    fun imageExtension(url: String, contentType: String?): String? {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase()
        val fromContentType = when (ct) {
            "image/jpeg", "image/jpg", "image/pjpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp", "image/x-ms-bmp" -> "bmp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            else -> null
        }
        if (fromContentType != null) return fromContentType
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return ext.takeIf { it in SUPPORTED_IMAGE_EXTENSIONS }
    }

    /**
     * Host only, for the runtime log: never log a full URL, because a URL may
     * carry a token in its query string or userinfo.
     */
    fun logSafeHost(raw: String): String =
        try {
            URI(raw.trim()).host ?: "?"
        } catch (_: Exception) {
            "?"
        }

    /** Reject the URL if it is not an accepted image endpoint of this source. */
    fun looksLikeWebDavDirectory(href: String): Boolean =
        href.endsWith("/") || href.substringAfterLast('/', "").isEmpty()

    /** `response` 里是否出现 `<collection/>`（`resourcetype` 的目录标记）。 */
    private fun hasCollectionType(element: Element): Boolean {
        if (localName(element) == "collection") return true
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (hasCollectionType(child)) return true
        }
        return false
    }

    /** 目录型 Content-Type（不同服务端写法不一）。 */
    private val DIRECTORY_MIME_TYPES = setOf(
        "httpd/unix-directory",
        "inode/directory",
        "application/x-directory",
        "application/directory",
    )

    /**
     * 是不是目录 —— 三条独立证据取并集。
     *
     * 1. href 以 `/` 结尾（规范要求，但不是所有服务端都遵守）；
     * 2. `resourcetype` 带 `<collection/>`（PikPak 这类服务端会给这个）；
     * 3. `getcontenttype` 是目录型 MIME（网关型 WebDAV 常见）。
     *
     * 只靠第 1 条时，不带结尾斜杠的目录会被当成文件，再被媒体过滤掉 →
     * 「只显示视频、不显示文件夹」。
     */
    fun isWebDavDirectory(entry: WebDavEntry): Boolean {
        if (entry.isCollection) return true
        if (looksLikeWebDavDirectory(entry.href)) return true
        val ct = entry.contentType.substringBefore(';').trim().lowercase()
        return ct in DIRECTORY_MIME_TYPES
    }

    // --- 美人图 (meirentu.club) HTML scraping -------------------------------------

    /**
     * Album ids on a listing page, in document order (newest first on the
     * homepage). The hrefs look like `/pic/441354166995.html` or
     * `/pic/441354166995-2.html`; both belong to the same album.
     */
    fun parseMeirentuAlbumIds(html: String): List<Long> {
        val out = LinkedHashSet<Long>()
        for (match in MEIRENTU_ALBUM_LINK.findAll(html)) {
            match.groupValues[1].toLongOrNull()?.let { out.add(it) }
        }
        return out.toList()
    }

    /**
     * Album cards with their cover and label, used by the in-app picker.
     *
     * A card looks like
     * `<a href="/pic/<id>.html"><img data-src=".../<id>/0.jpg" alt="model">`.
     * The cover is validated by `/<id>/` so a card whose image belongs to a
     * neighbouring album cannot leak into this entry.
     */
    fun parseMeirentuAlbums(html: String, pageUrl: String): List<MeirentuAlbum> {
        val out = LinkedHashMap<Long, MeirentuAlbum>()
        for (match in MEIRENTU_ALBUM_LINK.findAll(html)) {
            val id = match.groupValues[1].toLongOrNull() ?: continue
            if (id in out) continue
            val start = match.range.first
            val end = minOf(html.length, start + ALBUM_CARD_WINDOW)
            val window = html.substring(start, end)
            val cover = IMG_URL_ATTRIBUTE.findAll(window)
                .map { it.groupValues[1].trim() }
                .firstOrNull { it.contains("/$id/") }
                ?.let { resolveUrl(pageUrl, it) }
                ?: continue
            val label = decodeHtmlEntities(
                ALT_ATTRIBUTE.find(window)?.groupValues?.get(1)?.trim().orEmpty()
            )
            out[id] = MeirentuAlbum(id = id, coverUrl = cover, label = label)
        }
        return out.values.toList()
    }

    /**
     * Decode the handful of HTML entities an `alt` / title may contain.
     * `&amp;` is replaced LAST, so `&amp;lt;` becomes `&lt;` and not `<`.
     */
    fun decodeHtmlEntities(raw: String): String {
        if ('&' !in raw) return raw
        var text = raw
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&apos;", "'", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
        text = NUMERIC_ENTITY.replace(text) { match ->
            val code = match.groupValues[1].toIntOrNull()
                ?: match.groupValues[2].toIntOrNull(16)
                ?: return@replace match.value
            try {
                String(Character.toChars(code))
            } catch (_: Exception) {
                match.value
            }
        }
        return text.replace("&amp;", "&", ignoreCase = true)
    }

    /**
     * Full-size image URLs of one album page.
     *
     * The page also renders "recommended" albums (other album ids) as lazy
     * images, so a candidate is only accepted when its path contains
     * `/<albumId>/`. Relative and protocol-relative URLs are resolved against
     * [pageUrl].
     */
    fun parseMeirentuImageUrls(
        html: String,
        albumId: Long,
        pageUrl: String,
    ): List<String> {
        val out = LinkedHashSet<String>()
        for (match in IMG_URL_ATTRIBUTE.findAll(html)) {
            val raw = match.groupValues[1].trim()
            if (raw.isEmpty() || !raw.contains("/$albumId/")) continue
            val absolute = resolveUrl(pageUrl, raw) ?: continue
            val ext = absolute.substringBefore('?').substringAfterLast('.', "").lowercase()
            if (ext !in SUPPORTED_IMAGE_EXTENSIONS) continue
            out.add(absolute)
        }
        return out.toList()
    }

    /** `/pic/<id>.html` for page 1, `/pic/<id>-N.html` afterwards. */
    fun meirentuAlbumPageUrl(listingUrl: String, albumId: Long, page: Int): String {
        val origin = originOf(listingUrl) ?: "https://meirentu.club"
        return if (page <= 1) {
            "$origin/pic/$albumId.html"
        } else {
            "$origin/pic/$albumId-$page.html"
        }
    }

    /**
     * `scheme://host[:port]` of [raw]; used as the Referer the image CDN
     * requires (a request without it answers 403).
     */
    fun originOf(raw: String): String? {
        val uri = try {
            URI(raw.trim())
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "$scheme://$host$port"
    }

    /** Absolute URL for a `src` / `data-src` value. */
    fun resolveUrl(base: String, raw: String): String? {
        val value = raw.trim()
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        if (value.startsWith("//")) {
            val scheme = try {
                URI(base).scheme
            } catch (_: Exception) {
                null
            } ?: return null
            return "$scheme:$value"
        }
        return try {
            URI(base).resolve(value).toString()
        } catch (_: Exception) {
            null
        }
    }

    private val MEIRENTU_ALBUM_LINK = Regex("""/pic/(\d+)(?:-\d+)?\.html""")

    private val IMG_URL_ATTRIBUTE =
        Regex("""(?:src|data-src)\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)

    private val ALT_ATTRIBUTE = Regex("""alt\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)

    private val NUMERIC_ENTITY = Regex("""&#(?:x([0-9a-fA-F]+)|(\d+));""")

    /** One listing card is well under 800 chars; the next link is beyond it. */
    private const val ALBUM_CARD_WINDOW = 800

    private val SUPPORTED_IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif"
    )

    /**
     * 网盘目录里允许当壁纸下载的视频容器。
     *
     * 只收 MediaExtractor/MediaCodec 在这台机器上真能解的容器：`MediaTypes` 的清单里
     * 还有 avi / 3gp，但它们在多数机型上解不出来（下载完才发现放不了，白占空间）。
     */
    private val SUPPORTED_VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "webm", "mkv")

    /**
     * 网盘条目的媒体扩展名；`includeVideos=false` 时行为与 [imageExtension] 完全一致
     * （内置源/老配置语义不变）。命中不了返回 null —— 调用方必须把 null 当"跳过"。
     *
     * @param contentType 服务端声明的类型（可为空）；它优先于 URL 后缀，因为网盘直链
     *   常常把真实类型放在 `Content-Type` 里而 URL 没有后缀（WebDAV 镜像常没有后缀）
     *   直链就是这种形态）。
     */
    /**
     * 目录浏览/下载的统一准入判定：**只放行图片和视频**。
     *
     * 以前两处各自用"扩展名白名单"，于是：
     *  - 没有扩展名的媒体（NAS 常见）被漏掉；
     *  - 带 `.jpg` 后缀的 HTML 错误页被当成图片下载；
     *  - 系统垃圾文件（`.DS_Store` / `Thumbs.db` / `.nfo` …）在个别网盘上
     *    会作为普通文件列出来。
     * 这里一次判清楚，目录浏览和同步都走它。
     */
    fun isMediaEntry(
        href: String,
        contentType: String?,
        includeVideos: Boolean,
    ): Boolean {
        if (looksLikeWebDavDirectory(href)) return false
        val name = href.substringBefore('?').substringBefore('#').substringAfterLast('/', "")
        if (name.isEmpty()) return false
        val lower = name.lowercase()
        // 系统/隐藏文件与常见非媒体垃圾：即使服务端给了 image/* 也不收。
        if (lower.startsWith(".")) return false
        if (lower in JUNK_FILE_NAMES) return false
        if (lower.substringAfterLast('.', "") in JUNK_EXTENSIONS) return false
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        // 明确是文本/HTML/JSON 的，不看扩展名（防"错误页伪装成图片"）。
        if (ct.startsWith("text/") || ct == "application/json" || ct == "application/xml") {
            return false
        }
        return mediaExtension(name, ct.ifEmpty { null }, includeVideos) != null
    }

    /** 目录里常见的非媒体垃圾文件（小写比较）。 */
    private val JUNK_FILE_NAMES = setOf(
        "thumbs.db", "desktop.ini", ".ds_store",
    )

    private val JUNK_EXTENSIONS = setOf(
        "nfo", "txt", "srt", "ass", "sub", "idx", "log", "db", "ini", "cfg", "json",
        "xml", "html", "htm", "url", "m3u", "m3u8", "torrent", "part", "tmp", "crdownload",
    )

    fun mediaExtension(url: String, contentType: String?, includeVideos: Boolean): String? {
        if (!includeVideos) return imageExtension(url, contentType)
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase()
        val fromContentType = when (ct) {
            "video/mp4" -> "mp4"
            "video/quicktime" -> "mov"
            "video/webm" -> "webm"
            "video/x-matroska", "video/mkv" -> "mkv"
            "video/x-m4v", "video/m4v" -> "m4v"
            else -> null
        }
        if (fromContentType != null) return fromContentType
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        if (ext in SUPPORTED_VIDEO_EXTENSIONS) return ext
        return imageExtension(url, contentType)
    }

    /** 该扩展名是不是视频容器（下载/入库分流用，避免两套白名单漂移）。 */
    fun isVideoExtension(extension: String): Boolean =
        extension.lowercase() in SUPPORTED_VIDEO_EXTENSIONS

    /**
     * 体积护栏：远程已知大小时提前跳过，别下完再删。
     *
     * @param size 服务端声明的字节数（0/负 = 未知，不能据此跳过）
     * @param maxBytes 本次允许的最大字节数（图片 100MB / 视频可配，默认 300MB）
     */
    fun tooLargeToFetch(size: Long, maxBytes: Long): Boolean =
        size > 0L && maxBytes > 0L && size > maxBytes

    /**
     * 远程文件名的安全形式：只保留 basename，拒绝路径穿越。
     *
     * 网盘（尤其 WebDAV 的 href）由服务端给出，可能是 `../../x` 或含反斜杠；
     * 落盘前必须削成纯文件名，否则能写到 `online/<id>/` 之外。
     *
     * @return null 表示这个名字不可用（空 / 含穿越片段 / 含控制字符）
     */
    fun safeRemoteName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.contains("..") || trimmed.contains('\\')) return null
        val base = trimmed.substringAfterLast('/')
        if (base.isEmpty() || base == ".") return null
        if (base.any { it.code < 0x20 }) return null
        return base
    }

    private fun DocumentBuilderFactory.setFeatureQuietly(name: String, value: Boolean) {
        try {
            setFeature(name, value)
        } catch (_: Exception) {
            // Not every platform parser knows every feature; the three that
            // matter (doctype / external entities) are attempted and the
            // parser is only used for a listing we control the shape of.
        }
    }

    private fun walk(element: Element?, out: MutableList<WebDavEntry>) {
        if (element == null) return
        if (localName(element) == "response") {
            val href = firstDescendantText(element, "href") ?: return
            out.add(
                WebDavEntry(
                    href = href,
                    lastModifiedMs = firstDescendantText(element, "getlastmodified")
                        ?.let { parseHttpDate(it) } ?: 0L,
                    sizeBytes = firstDescendantText(element, "getcontentlength")
                        ?.toLongOrNull() ?: 0L,
                    contentType = firstDescendantText(element, "getcontenttype").orEmpty(),
                    isCollection = hasCollectionType(element),
                )
            )
            return
        }
        val children = element.childNodes
        for (i in 0 until children.length) {
            walk(children.item(i) as? Element, out)
        }
    }

    private fun firstDescendantText(parent: Element, local: String): String? {
        if (localName(parent) == local) return parent.textContent?.trim()
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            firstDescendantText(child, local)?.let { return it }
        }
        return null
    }

    private fun localName(element: Element): String =
        element.localName ?: element.nodeName.substringAfterLast(':')

    private fun parseHttpDate(value: String): Long = try {
        ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli()
    } catch (_: Exception) {
        0L
    }

    // --- 内置在线壁纸源：NASA APOD / Wikimedia / 彼岸图网 / 必应壁纸 --------

    /** 一个可下载的远程图片（内置在线源的统一形态）。 */
    data class FetchedImage(val remoteKey: String, val url: String, val displayName: String)

    /** NASA APOD（science.nasa.gov/apod/）：取当天主图，去掉缩放参数用原图。 */
    fun parseApodPage(html: String): FetchedImage? {
        val doc = org.jsoup.Jsoup.parse(html)
        val img = doc.selectFirst(".media-detail-hero__media img")
            ?: doc.selectFirst(".media-detail-hero img")
            ?: return null
        val raw = img.attr("src").trim().takeIf { it.isNotEmpty() } ?: return null
        val url = stripUrlParams(absoluteHttps(raw))
        if (!url.contains("/apod/")) return null
        return FetchedImage(remoteKey = url, url = url, displayName = fileNameOf(url, "APOD"))
    }

    /**
     * Wikimedia Commons「每日图片」feed：现为 RSS 2.0（`<item>` 的 description
     * 里是转义后的 `<img ...>`），也兼容 Atom 形态的 `<entry><content><img>`。
     * 缩略图地址升级为原始分辨率。
     */
    fun parseWikimediaFeed(xml: String): List<FetchedImage> {
        val doc = org.jsoup.Jsoup.parse(xml, "", org.jsoup.parser.Parser.xmlParser())
        val out = ArrayList<FetchedImage>()
        for (item in doc.select("item")) {
            val link = item.selectFirst("link")?.text()?.trim().orEmpty()
            val description = item.selectFirst("description")?.text().orEmpty()
            val src = IMG_SRC.find(description)?.groupValues?.get(1)
                ?: item.selectFirst("img")?.attr("src")
                ?: continue
            val url = upscaleWikimedia(absoluteHttps(src)) ?: continue
            out.add(FetchedImage(link.ifEmpty { url }, url, fileNameOf(url, "POTD")))
        }
        if (out.isNotEmpty()) return out
        for (entry in doc.select("entry")) {
            val id = entry.selectFirst("id")?.text()?.trim().orEmpty()
            val src = entry.selectFirst("content img")?.attr("src")?.trim().orEmpty()
            if (src.isEmpty()) continue
            val url = upscaleWikimedia(absoluteHttps(src)) ?: continue
            out.add(FetchedImage(id.ifEmpty { url }, url, fileNameOf(url, "POTD")))
        }
        return out
    }

    private val IMG_SRC = Regex("""<img[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    /** 彼岸图网列表页：条目详情页链接。 */
    fun parseNetbianListing(html: String): List<String> {
        val doc = org.jsoup.Jsoup.parse(html, "https://pic.netbian.com/")
        return doc.select("a[href]").mapNotNull { a ->
            val abs = a.absUrl("href").ifBlank { a.attr("href") }
            abs.takeIf {
                it.startsWith("https://pic.netbian.com/tupian/") && it.endsWith(".html")
            }
        }.distinct()
    }

    /** 彼岸图网详情页：`#img img` 就是原图。 */
    fun parseNetbianDetail(html: String, pageUrl: String): FetchedImage? {
        val doc = org.jsoup.Jsoup.parse(html, pageUrl)
        val img = doc.selectFirst("#img img")
            ?: doc.selectFirst("div.photo-pic img")
            ?: return null
        val src = img.absUrl("src").ifBlank { img.attr("src") }.trim()
        if (src.isEmpty()) return null
        val url = absoluteHttps(src)
        val name = img.attr("alt").trim().ifBlank { fileNameOf(url, "Netbian") }
        return FetchedImage(remoteKey = url, url = url, displayName = name)
    }

    /** 必应壁纸站（bing.ioliu.cn）首页：壁纸详情页链接。 */
    fun parseIoliuListing(html: String): List<String> {
        val doc = org.jsoup.Jsoup.parse(html, "https://bing.ioliu.cn/")
        return doc.select("a[href]").mapNotNull { a ->
            val abs = a.absUrl("href").ifBlank { a.attr("href") }
            abs.takeIf { it.startsWith("https://bing.ioliu.cn/wallpapers/") }
        }.distinct()
    }

    private val IOLIU_FULL = Regex(
        """https://(?:cn|global)\.bing\.com/th\?id=[^"'\s&]*_1920x(?:1080|1200)\.jpg"""
    )
    private val IOLIU_ANY = Regex("""https://(?:cn|global)\.bing\.com/th\?id=[^"'\s&]+""")

    /** 必应壁纸站详情页：优先 1920 宽的原图，其次任意 `th?id=` 原图地址。 */
    fun parseIoliuDetail(html: String): FetchedImage? {
        val clean = html.replace("&amp;", "&")
        val url = IOLIU_FULL.find(clean)?.value
            ?: IOLIU_ANY.findAll(clean).map { it.value }
                .firstOrNull { it.contains("_1920x") || it.contains("_UHD") }
            ?: return null
        return FetchedImage(remoteKey = url, url = url, displayName = fileNameOf(url, "Bing"))
    }

    /** Wikimedia 缩略图地址 → 原始文件地址；不是缩略图/不匹配时原样返回。 */
    fun upscaleWikimedia(url: String): String? {
        if (!url.contains("upload.wikimedia.org")) return url
        val marker = "/thumb/"
        val index = url.indexOf(marker)
        if (index < 0) return url
        val prefix = url.substring(0, index)
        val parts = url.substring(index + marker.length).split('/')
        if (parts.size < 3) return url
        return prefix + "/" + parts.dropLast(1).joinToString("/")
    }

    private fun absoluteHttps(url: String): String {
        val value = url.replace("&amp;", "&").trim()
        return when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://") -> "https://" + value.removePrefix("http://")
            else -> value
        }
    }

    private fun stripUrlParams(url: String): String =
        url.replace("&amp;", "&").substringBefore('?').substringBefore('&').trim()

    private fun fileNameOf(url: String, fallback: String): String {
        val name = url.substringAfterLast('/').substringBefore('?')
        return name.takeIf { it.isNotBlank() && it.length <= 80 } ?: fallback
    }
}
