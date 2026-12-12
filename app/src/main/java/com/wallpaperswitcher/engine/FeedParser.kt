package com.wallpaperswitcher.engine

import java.io.StringReader
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource

/**
 * Feed reader for the 阅读订阅源: RSS 2.0 / RSS 1.0 (RDF) / Atom / JSON Feed.
 *
 * Legado rule-based sources (JS selectors in `ruleArticles`) are not executed
 * here - the vast majority of shared Legado subscription sources are plain
 * RSS/Atom/JSON feeds, and those need no rules. The HTML helpers are shared
 * with the UI (description preview, first image).
 */
object FeedParser {

    data class ParsedArticle(
        val guid: String,
        val title: String,
        val link: String,
        val description: String,
        val content: String,
        val imageUrl: String,
        val publishedAt: Long,
        /** 阅读 category (`sortUrl` entry) the article came from; "" for feeds. */
        val sort: String = "",
        /** 阅读 `URL,{…}` 选项里的请求头（JSON 对象），"" = 没有。 */
        val requestHeaders: String = "",
    )

    fun parse(body: String): List<ParsedArticle> {
        val trimmed = body.trimStart()
        return when {
            trimmed.startsWith("{") || trimmed.startsWith("[") ->
                // 图片 API（栗次元风格）优先：`{"links":[…],"data":[{"link":…}]}`。
                // 普通 JSON feed 没有这两个字段，会落回 parseJsonFeed。
                parseImageApi(trimmed).ifEmpty { parseJsonFeed(trimmed) }
            else -> parseXml(trimmed)
        }
    }

    /**
     * 图片 API 源的响应（栗次元 t.alcy.cc 的格式）：
     *
     * ```json
     * {"category":"mp","code":200,"count":2,
     *  "data":[{"id":"a.webp","link":"https://…/pic/mp/a.webp"}],
     *  "links":["https://…/pic/mp/a.webp"]}
     * ```
     *
     * **不按扩展名过滤**：`acg` 分类返回的是 mp4，壁纸软件本来就支持视频壁纸，
     * 以后接视频链路时不需要再改解析层。
     *
     * `guid` = `分类/文件名`：同一个文件名在不同分类下不会互相覆盖，重复抓取
     * 同一张图时也不会重复入库（`rss_articles` 的主键就是 sourceId+guid）。
     */
    fun parseImageApi(body: String): List<ParsedArticle> {
        val parsed = try {
            Json.parse(body)
        } catch (_: Exception) {
            return emptyList()
        }
        val root = parsed as? Map<*, *>
        val category = ((root?.get("category") as? String) ?: "").trim()
        val links = LinkedHashSet<String>()
        (root?.get("links") as? List<*>)?.forEach { entry ->
            (entry as? String)?.let { absoluteUrl(it) }?.let { links.add(it) }
        }
        // 实测 `?pc=1&mp=1` 这种多参数请求会把 data 变成**单个对象**而不是数组，
        // 老代码只处理数组，那种响应会被当成"空结果"整批丢掉。
        when (val data = root?.get("data")) {
            is List<*> -> data.forEach { entry ->
                val map = entry as? Map<*, *> ?: return@forEach
                absoluteUrl((map["link"] as? String).orEmpty())?.let { links.add(it) }
            }
            is Map<*, *> -> {
                absoluteUrl((data["link"] as? String).orEmpty())?.let { links.add(it) }
            }
        }
        // 通用图片 API（anime-pictures.net 风格）：
        // `{"posts":[{"file_url":"//images.…/x.jpg","preview_url":"//op…/x_bp.jpg"}]}`
        // 只在上面两个栗次元式字段都拿不到时才走这里 —— 否则普通 JSON Feed 会被
        // 误判成图片源（`items[].url` 是文章链接，不是图片）。
        if (links.isEmpty()) links.addAll(postMediaUrls(parsed))
        if (links.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        return links.map { link ->
            val fileName = link.substringAfterLast('/').substringBefore('?').ifBlank { link }
            // 分类优先取响应里的 category；没有就从链接反推（/pic/<cat>/xxx）
            // —— 多分类端点拼起来的源里，guid 必须带分类才不会互相覆盖。
            val cat = category.ifBlank { categoryFromLink(link) }
            ParsedArticle(
                guid = if (cat.isEmpty()) fileName else "$cat/$fileName",
                title = fileName,
                link = link,
                description = "",
                content = "",
                imageUrl = link,
                publishedAt = now,
                sort = cat,
            )
        }
    }

    /** 通用图片 API 里"条目数组"的候选字段名。**不含 `items`**：那是 JSON Feed 的键。 */
    private val POST_LIST_KEYS = listOf("posts", "results", "images", "pictures", "list", "files")

    /** 单条记录里图片直链的候选字段，按优先级取第一个能用的。 */
    private val POST_URL_KEYS = listOf(
        "file_url", "fileUrl", "image", "image_url", "imageUrl",
        "url", "link", "src", "preview_url", "previewUrl", "thumb", "thumbnail",
    )

    /**
     * 从"posts 风格"响应里取图片直链。
     *
     * anime-pictures 的响应是 `{"posts":[…]}`，字段名带下划线；这里只认扩展名像
     * 媒体的 URL，站内链接、作者主页、标签页都会被挡掉。
     */
    private fun postMediaUrls(parsed: Any?): List<String> {
        val out = LinkedHashSet<String>()
        val containers = ArrayList<Any?>()
        when (parsed) {
            is Map<*, *> -> for (key in POST_LIST_KEYS) containers.add(parsed[key])
            is List<*> -> containers.add(parsed)
        }
        for (container in containers) {
            val rows: List<*> = when (container) {
                is List<*> -> container
                is Map<*, *> -> listOf(container)
                else -> continue
            }
            for (row in rows) {
                val map = row as? Map<*, *> ?: continue
                for (key in POST_URL_KEYS) {
                    val url = mediaUrl((map[key] as? String).orEmpty()) ?: continue
                    out.add(url)
                    break
                }
            }
        }
        return out.toList()
    }

    /** 协议相对地址（`//images.example/x.jpg`）补成 `https:`；非 http(s) 一律拒绝。 */
    private fun absoluteUrl(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("//")) s = "https:$s"
        return if (s.startsWith("http://") || s.startsWith("https://")) s else null
    }

    /** 只接受看起来是媒体文件的地址：扩展名命中，或路径里明确带 `/images/`。 */
    private fun mediaUrl(raw: String): String? {
        val s = absoluteUrl(raw) ?: return null
        val path = s.substringBefore('?').substringBefore('#').lowercase()
        val media = MEDIA_SUFFIXES.any { path.endsWith(it) } || path.contains("/images/")
        return if (media) s else null
    }

    private val MEDIA_SUFFIXES = listOf(
        ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif", ".jxl",
        ".mp4", ".webm", ".mkv", ".mov", ".m4v",
    )

    /** 从图片直链反推分类：`https://t.alcy.cc/pic/mp/87.webp` → `mp`。 */
    private fun categoryFromLink(link: String): String {
        val marker = "/pic/"
        val idx = link.indexOf(marker)
        if (idx < 0) return ""
        return link.substring(idx + marker.length)
            .substringBefore('/')
            .ifBlank { "" }
    }

    // --- XML (RSS / Atom / RDF) --------------------------------------------------

    private fun parseXml(xml: String): List<ParsedArticle> {
        val doc = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                hardenForUntrustedXml()
            }
            factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        } catch (_: Throwable) {
            return emptyList()
        }
        val items = ArrayList<Element>()
        collect(doc.documentElement, items)
        return items.mapNotNull { articleFrom(it) }
    }

    private fun collect(element: Element?, out: MutableList<Element>) {
        if (element == null) return
        if (localName(element) == "item" || localName(element) == "entry") {
            out.add(element)
            return
        }
        val children = element.childNodes
        for (i in 0 until children.length) {
            collect(children.item(i) as? Element, out)
        }
    }

    private fun articleFrom(item: Element): ParsedArticle? {
        val title = childText(item, "title").orEmpty()
        val link = linkOf(item)
        val content = childText(item, "encoded")
            ?: childText(item, "content")
            ?: childText(item, "description")
            ?: childText(item, "summary")
            ?: ""
        val description = childText(item, "description")
            ?: childText(item, "summary")
            ?: content
        val published = parseDate(
            childText(item, "pubDate")
                ?: childText(item, "published")
                ?: childText(item, "updated")
                ?: childText(item, "date")
        )
        val image = imageOf(item, content, link)
        val guid = childText(item, "guid")
            ?: childText(item, "id")
            ?: link
        if (title.isBlank() && link.isBlank() && content.isBlank()) return null
        return ParsedArticle(
            guid = guid.ifBlank { "$title|$published" },
            title = title,
            link = link,
            description = description,
            content = content,
            imageUrl = image,
            publishedAt = published,
        )
    }

    private fun linkOf(item: Element): String {
        // Atom: <link rel="alternate" href="…"/>; RSS: <link>url</link>.
        val children = item.childNodes
        var fallback: String? = null
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (localName(child) != "link") continue
            val href = child.getAttribute("href").trim()
            if (href.isEmpty()) {
                val text = child.textContent?.trim().orEmpty()
                if (text.isNotEmpty()) return text
                continue
            }
            val rel = child.getAttribute("rel")
            if (rel.isEmpty() || rel == "alternate") return href
            if (fallback == null) fallback = href
        }
        return fallback ?: ""
    }

    private fun imageOf(item: Element, content: String, link: String): String {
        val candidates = listOf("enclosure", "content", "thumbnail")
        for (tag in candidates) {
            val el = firstDescendant(item, tag) ?: continue
            val url = el.getAttribute("url").trim().ifBlank {
                el.getAttribute("href").trim()
            }
            if (url.isNotEmpty() && looksLikeImage(url)) {
                return OnlineSourceRules.resolveUrl(link, url) ?: url
            }
        }
        return firstImageUrl(content)?.let {
            OnlineSourceRules.resolveUrl(link, it) ?: it
        } ?: ""
    }

    // --- JSON Feed ---------------------------------------------------------------

    private fun parseJsonFeed(body: String): List<ParsedArticle> {
        val root = try {
            Json.parse(body)
        } catch (_: Exception) {
            return emptyList()
        } as? Map<*, *> ?: return emptyList()
        val items = root["items"] as? List<*> ?: return emptyList()
        return items.mapNotNull { raw ->
            val map = raw as? Map<*, *> ?: return@mapNotNull null
            val title = map["title"] as? String ?: ""
            val link = ((map["url"] ?: map["external_url"]) as? String).orEmpty()
            val content = ((map["content_html"] ?: map["content_text"]) as? String).orEmpty()
            val summary = (map["summary"] as? String).orEmpty()
            val image = (map["image"] as? String).orEmpty()
            val published = parseDate(
                (map["date_published"] as? String) ?: (map["date_modified"] as? String)
            )
            val guid = (map["id"] as? String).orEmpty()
            if (title.isBlank() && link.isBlank() && content.isBlank()) return@mapNotNull null
            ParsedArticle(
                guid = guid.ifBlank { link.ifBlank { "$title|$published" } },
                title = title,
                link = link,
                description = summary.ifBlank { content },
                content = content,
                imageUrl = image.ifBlank { firstImageUrl(content).orEmpty() },
                publishedAt = published,
            )
        }
    }

    // --- HTML / text helpers -----------------------------------------------------

    /** Plain text of an HTML fragment (tags removed, entities decoded). */
    fun stripHtml(html: String): String {
        if (html.isEmpty()) return ""
        val noTags = html
            .replace(Regex("(?s)<script.*?</script>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("(?s)<style.*?</style>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<[^>]+>"), " ")
        return OnlineSourceRules.decodeHtmlEntities(noTags)
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * 订阅源文章列表里那一行**摘要**的文本。
     *
     * 与 [stripHtml] 的区别：**丢掉源规则自己生成的"抓不到"占位提示**。
     * 有些源在规则抓不到图片时会自己拼一段占位 HTML 作为正文/摘要，例如
     * `悄悄的看2019`：
     *
     * ```html
     * <div style="padding:12px 0"><a href="https://qqdk2019.net/"
     *   style="color:#e60000">未识别到图片，点此打开原页面</a></div>
     * ```
     *
     * 这是**规则作者写给阅读用户看的调试/兜底文案**，不是文章内容 —— 一屏
     * 几十行都挂同一句"未识别到图片"只会淹没标题（用户要求删掉）。
     * 只在整段摘要**恰好就是**这类提示时丢弃，正文里正常出现这些字不受影响。
     */
    fun summaryText(description: String, content: String): String {
        val plain = stripHtml(description.ifBlank { content })
        return if (isPlaceholderSummary(plain)) "" else plain
    }

    /**
     * True when [plain] 整段就是源规则生成的占位提示（见 [summaryText]）。
     *
     * 按**关键词**判断而不是写死整句：不同源的措辞不一样（"未识别到图片"、
     * "未解析到图片"、"图片解析失败"…），但它们都同时含有一个"没拿到"的词
     * 与一个"点这里去原站"的指引。
     */
    private fun isPlaceholderSummary(plain: String): Boolean {
        if (plain.isBlank()) return true
        // 太长的摘要不可能只是占位提示：避免误杀正常正文。
        if (plain.length > PLACEHOLDER_MAX_LEN) return false
        val missed = placeholderMissed.any { it.containsMatchIn(plain) }
        val action = placeholderAction.containsMatchIn(plain)
        return missed && action
    }

    /** "没拿到内容"的措辞。 */
    private val placeholderMissed = listOf(
        Regex("未识别到"),
        Regex("未识别"),
        Regex("未解析到"),
        Regex("识别失败"),
        Regex("解析失败"),
        Regex("没有识别"),
        Regex("未找到"),
        Regex("获取失败"),
    )

    /** "去原站看"的指引。 */
    private val placeholderAction = Regex("点此|点击|打开原页面|打开原文|原页面")

    /** 超过这个长度的摘要一律当正常内容（占位提示都是一句话）。 */
    private const val PLACEHOLDER_MAX_LEN = 60

    /** First `<img src>` / `<img data-src>` of an HTML fragment. */
    fun firstImageUrl(html: String): String? {
        if (html.isEmpty()) return null
        for (match in IMG_TAG.findAll(html)) {
            imageUrlOfTag(match.value)?.let { return OnlineSourceRules.decodeHtmlEntities(it) }
        }
        return Css_BG.find(html)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Every image of an HTML fragment, in document order, duplicates removed. */
    fun allImageUrls(html: String): List<String> {
        if (html.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        for (match in IMG_TAG.findAll(html)) {
            imageUrlOfTag(match.value)?.let { out.add(OnlineSourceRules.decodeHtmlEntities(it)) }
        }
        // CSS backgrounds (gallery thumbnails are often `<div style="background-image:url(..)">`).
        for (match in Css_BG.findAll(html)) {
            val url = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (url.isNotEmpty() && !url.startsWith("data:", ignoreCase = true)) {
                out.add(OnlineSourceRules.decodeHtmlEntities(url))
            }
        }
        // Images that only exist in the page's data (`var imgList=["…jpg"]`,
        // `{"src":"…"}`, `"image":"…"`): the site builds the gallery from these,
        // so a static <img> scan alone would miss them.
        for (match in EMBEDDED_IMG.findAll(html)) {
            val url = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (url.isNotEmpty()) out.add(OnlineSourceRules.decodeHtmlEntities(url))
        }
        return out.toList()
    }

    /**
     * src/srcset/data-* of one `<img>` tag, both quote styles.
     *
     * 原图优先: a lazy-loading gallery keeps a tiny placeholder in `src` and the
     * real (often much larger) URL in `data-src` / `data-original` /
     * `data-lazy-src` / `data-echo` / `data-url`. The old scanner took whichever
     * attribute came FIRST in the tag, so a placeholder `src` won and the
     * library ended up with blurry thumbnails. The scan now collects every
     * candidate and ranks them: data-* attributes first (in the order above),
     * then the LARGEST srcset entry (see [OriginalImageUrl.largestFromSrcset] -
     * the list doubles as the download source, so a display-sized pick would
     * land in the group), then plain src.
     */
    private fun imageUrlOfTag(tag: String): String? {
        var dataUrl: String? = null
        var dataRank = Int.MAX_VALUE
        var srcsetUrl: String? = null
        var plainSrc: String? = null
        for (match in IMG_ATTR.findAll(tag)) {
            val name = match.groupValues.getOrNull(1).orEmpty().lowercase()
            val raw = (match.groupValues.getOrNull(2).orEmpty().ifBlank {
                match.groupValues.getOrNull(3).orEmpty()
            }).trim()
            if (raw.isEmpty() || raw.startsWith("data:", ignoreCase = true)) continue
            when (name) {
                "src" -> if (plainSrc == null) {
                    plainSrc = raw.substringBefore(',').substringBefore(' ').trim()
                }
                // 原图优先: 取 srcset 里**最大**的一项，而不是第一项 ——
                // 列表/选择器上的 URL 同时也是"加入分组"要下载的那个地址，
                // 站点把 srcset 从小到大排列，取第一项就等于下缩略图。
                "srcset", "data-srcset" -> if (srcsetUrl == null) {
                    srcsetUrl = OriginalImageUrl.largestFromSrcset(raw)
                }
                else -> {
                    val rank = DATA_ATTR_RANK[name] ?: DATA_ATTR_RANK.size
                    if (rank < dataRank) {
                        dataRank = rank
                        dataUrl = raw.substringBefore(' ').trim()
                    }
                }
            }
        }
        return (dataUrl ?: srcsetUrl ?: plainSrc)?.takeIf { it.isNotEmpty() }
    }

    private fun looksLikeImage(url: String): Boolean =
        OnlineSourceRules.imageExtension(url, null) != null

    private fun parseDate(raw: String?): Long {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        for (formatter in DATE_FORMATS) {
            try {
                return ZonedDateTime.parse(text, formatter).toInstant().toEpochMilli()
            } catch (_: Exception) {
            }
            try {
                return OffsetDateTime.parse(text, formatter).toInstant().toEpochMilli()
            } catch (_: Exception) {
            }
            try {
                return LocalDateTime.parse(text, formatter)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    private fun childText(parent: Element, local: String): String? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (localName(child) == local) return child.textContent?.trim()
        }
        return null
    }

    private fun firstDescendant(parent: Element, local: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (localName(child) == local) return child
            firstDescendant(child, local)?.let { return it }
        }
        return null
    }

    private fun localName(element: Element): String =
        element.localName ?: element.nodeName.substringAfterLast(':')

    private val DATE_FORMATS = listOf(
        DateTimeFormatter.RFC_1123_DATE_TIME,
        DateTimeFormatter.ISO_OFFSET_DATE_TIME,
        DateTimeFormatter.ISO_ZONED_DATE_TIME,
        DateTimeFormatter.ISO_LOCAL_DATE_TIME,
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
    )

    private val IMG_TAG = Regex("""<img[^>]*>""", RegexOption.IGNORE_CASE)

    private val IMG_ATTR = Regex(
        """(data-original|data-src|data-lazy-src|data-echo|data-url|data-actualsrc|data-srcset|srcset|src)\s*=\s*(?:"([^"]+)"|'([^']+)')""",
        RegexOption.IGNORE_CASE
    )

    /** 懒加载真实地址的优先级（数字越小越优先）。 */
    private val DATA_ATTR_RANK = mapOf(
        "data-original" to 0,
        "data-src" to 1,
        "data-lazy-src" to 2,
        "data-echo" to 3,
        "data-url" to 4,
        "data-actualsrc" to 5,
    )

    private val Css_BG = Regex(
        """background-image\s*:\s*url\(\s*['"]?([^'")]+)""",
        RegexOption.IGNORE_CASE
    )

    /** Absolute image URLs quoted inside page scripts / JSON data. */
    private val EMBEDDED_IMG = Regex(
        """["']((?:https?://|/)[^"'\\\s]+?\.(?:jpe?g|png|webp|gif|bmp|avif)(?:\?[^"'\s]*)?)["']""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Video sources (阅读 `type = 2`) hide the playable URL behind an iframe or a
     * player config. This collects direct media URLs plus the iframe/player page
     * that probably contains them (the caller fetches those one level deeper).
     */
    fun allVideoUrls(html: String): List<String> {
        if (html.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        for (match in VIDEO_URL.findAll(html)) {
            val url = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (url.isNotEmpty()) out.add(OnlineSourceRules.decodeHtmlEntities(url))
        }
        for (match in IFRAME_SRC.findAll(html)) {
            val url = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (url.isNotEmpty()) out.add(OnlineSourceRules.decodeHtmlEntities(url))
        }
        return out.toList()
    }

    /** Direct media links, quoted or bare (also inside player JS). */
    private val VIDEO_URL = Regex(
        """["']?((?:https?://|/)[^"'\\\s<>]+?\.(?:mp4|m3u8|webm|mov|m4v|mkv|ts)(?:\?[^"'\s<>]*)?)["']?""",
        RegexOption.IGNORE_CASE
    )

    private val IFRAME_SRC = Regex(
        """<iframe[^>]+src\s*=\s*(?:"([^"]+)"|'([^']+)')""",
        RegexOption.IGNORE_CASE
    )
}
