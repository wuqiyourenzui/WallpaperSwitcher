package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.RssSource
import com.wallpaperswitcher.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Downloads and parses a subscription feed.
 *
 * A Legado source may carry a custom `header` string ("Name: Value" per line);
 * those headers are applied to the request. Everything else is the standard
 * feed body (RSS/Atom/JSON) parsed by [FeedParser].
 */
internal object RssFetcher {

    private const val MAX_BODY_BYTES = 6L * 1024 * 1024
    private const val USER_AGENT = RssHttp.USER_AGENT
    private const val TAG = "RssFetcher"

    private val client: OkHttpClient get() = RssHttp.client

    suspend fun fetch(
        source: RssSource,
        categoryIndex: Int = 0,
    ): List<FeedParser.ParsedArticle> =
        fetchPages(source, categoryIndex, startCursor = null).articles

    /**
     * One incremental fetch of a source's article list. Plain feeds have no
     * pagination (the cursor stays null); 阅读 rule sources follow their
     * `ruleNextPage` / category `|rule` (see [LegadoRss.fetchPages]).
     */
    suspend fun fetchPages(
        source: RssSource,
        categoryIndex: Int = 0,
        startCursor: String? = null,
        maxPages: Int = 3,
    ): com.wallpaperswitcher.engine.legado.LegadoRss.PageResult =
        withContext(Dispatchers.IO) {
            // 图片 API 源：url 里每行一个端点，逐个抓 JSON 再合并。
            // 必须在 Legado 规则之前判断 —— 这类源的 url 不是一条 feed。
            if (source.type == com.wallpaperswitcher.data.RssSource.TYPE_IMAGE_API) {
                return@withContext com.wallpaperswitcher.engine.legado.LegadoRss.PageResult(
                    fetchImageApi(source), null,
                )
            }
            // 阅读 (Legado) rule-based source: parse the imported rules first.
            // JS 源（jsLib + getJs()）在这里把规则跑出来，拿不到才算不支持。
            com.wallpaperswitcher.engine.legado.LegadoRss.rulesFor(source)?.let { rules ->
                return@withContext com.wallpaperswitcher.engine.legado.LegadoRss
                    .fetchPages(source, rules, categoryIndex, startCursor, maxPages)
            }
            // 阅读 的 JS / 加密源：尝试过运行时仍拿不到规则（jsLib 下载失败、
            // 脚本报错、或用到白名单之外的类）—— 报明确原因，而不是
            // 「返回内容无法解析」。
            if (com.wallpaperswitcher.engine.legado.LegadoRss.requiresJsRuntime(source)) {
                throw FetchException("unsupported_js")
            }
            when (OnlineSourceRules.endpointPolicy(source.url, allowCleartext = true)) {
                OnlineSourceRules.EndpointPolicy.NEEDS_HTTPS ->
                    throw FetchException("https_required")
                OnlineSourceRules.EndpointPolicy.INVALID ->
                    throw FetchException("bad_url")
                OnlineSourceRules.EndpointPolicy.OK -> Unit
            }
            val builder = try {
                Request.Builder().url(source.url)
            } catch (t: Throwable) {
                throw FetchException("bad_url", cause = t)
            }
            builder.header("User-Agent", USER_AGENT)
            builder.header("Accept", "application/rss+xml, application/atom+xml, application/json, */*")
            for ((name, value) in customHeaders(source)) {
                try {
                    builder.header(name, value)
                } catch (_: Exception) {
                }
            }
            client.newCall(builder.build()).execute().use { response ->
                val status = response.code
                AppLog.d(TAG, "RSS ${response.request.url.host} -> $status")
                if (!response.isSuccessful) {
                    throw FetchException(HttpFailureReason.of(status), status)
                }
                val body = response.peekBody(MAX_BODY_BYTES).string()
                if (body.isBlank()) throw FetchException("empty", status)
                com.wallpaperswitcher.engine.legado.LegadoRss
                    .checkLoginScript(source, null, body, source.url)
                val articles = FeedParser.parse(body)
                if (articles.isEmpty()) throw FetchException("parse", status)
                com.wallpaperswitcher.engine.legado.LegadoRss.PageResult(articles, null)
            }
        }

    /**
     * 图片 API 源：`url` 里每行一个端点（例如 `https://t.alcy.cc/json?mp=4`）。
     *
     * 逐个端点抓取并合并：单个端点失败不中断整轮（第三方 API 偶尔 5xx / 限流），
     * 只要有一行成功就返回；全部失败才抛最后一个错误。
     */
    private fun fetchImageApi(source: com.wallpaperswitcher.data.RssSource): List<FeedParser.ParsedArticle> {
        val endpoints = imageApiEndpoints(source.url)
        if (endpoints.isEmpty()) throw FetchException("bad_url")
        val merged = LinkedHashMap<String, FeedParser.ParsedArticle>()
        var lastError: Throwable? = null
        for (endpoint in endpoints) {
            try {
                for (article in fetchImageApiEndpoint(endpoint)) {
                    merged.putIfAbsent(article.guid, article)
                }
            } catch (t: Throwable) {
                lastError = t
                AppLog.w(
                    TAG,
                    "image api endpoint failed: " +
                        (t as? FetchException)?.reason.orEmpty().ifBlank { t.javaClass.simpleName },
                )
            }
        }
        if (merged.isEmpty()) {
            throw (lastError as? FetchException ?: FetchException("parse", cause = lastError))
        }
        return merged.values.toList()
    }

    /**
     * 端点列表解析：空行与 `#` 开头的行忽略（用户可以在配置里注释掉一行）。
     * 纯字符串函数，单测覆盖。
     */
    internal fun imageApiEndpoints(raw: String): List<String> =
        raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }

    private fun fetchImageApiEndpoint(url: String): List<FeedParser.ParsedArticle> {
        when (OnlineSourceRules.endpointPolicy(url, allowCleartext = true)) {
            OnlineSourceRules.EndpointPolicy.NEEDS_HTTPS -> throw FetchException("https_required")
            OnlineSourceRules.EndpointPolicy.INVALID -> throw FetchException("bad_url")
            OnlineSourceRules.EndpointPolicy.OK -> Unit
        }
        val request = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json, */*")
                .get()
                .build()
        } catch (t: Throwable) {
            throw FetchException("bad_url", cause = t)
        }
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw FetchException(HttpFailureReason.of(response.code), response.code)
            }
            val body = response.peekBody(MAX_BODY_BYTES).string()
            if (body.isBlank()) throw FetchException("empty", response.code)
            val articles = FeedParser.parseImageApi(body)
            if (articles.isEmpty()) throw FetchException("parse", response.code)
            return articles
        }
    }

    /**
     * Plain text download, used to resolve a `legado://…?src=<http url>` share
     * link whose payload is a remote JSON file.
     */
    suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
        when (OnlineSourceRules.endpointPolicy(url, allowCleartext = true)) {
            OnlineSourceRules.EndpointPolicy.NEEDS_HTTPS ->
                throw FetchException("https_required")
            OnlineSourceRules.EndpointPolicy.INVALID ->
                throw FetchException("bad_url")
            OnlineSourceRules.EndpointPolicy.OK -> Unit
        }
        val request = try {
            Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()
        } catch (t: Throwable) {
            throw FetchException("bad_url", cause = t)
        }
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw FetchException(
                    HttpFailureReason.of(response.code), response.code
                )
            }
            response.peekBody(4L * 1024 * 1024).string()
        }
    }

    /** 阅读 `header`: a JSON object (or a JS snippet producing one). */
    private fun customHeaders(source: RssSource): List<Pair<String, String>> {
        if (source.rawJson.isBlank()) return emptyList()
        // 对象或数组（`[{…}]`）两种导出形式都要能取到 header。
        val map = com.wallpaperswitcher.engine.legado.LegadoRss
            .sourceFields(source.rawJson) ?: return emptyList()
        val header = map["header"] as? String ?: return emptyList()
        return com.wallpaperswitcher.engine.legado.LegadoRss
            .parseHeaderMap(header, source.id, source.url)
            .toList()
    }

    fun classify(t: Throwable): String = HttpFailureReason.classify(t)
}
