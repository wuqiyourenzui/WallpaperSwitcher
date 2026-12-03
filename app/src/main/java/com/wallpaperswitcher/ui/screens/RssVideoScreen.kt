package com.wallpaperswitcher.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.RssArticle
import com.wallpaperswitcher.engine.legado.LegadoRss
import com.wallpaperswitcher.ui.theme.HiLoadingHint
import com.wallpaperswitcher.util.AppLog
import com.wallpaperswitcher.viewmodel.WallpaperViewModel

/**
 * 订阅源的视频播放页：**只负责把视频放出来**。
 *
 * 视频来源是规则（`ruleContent`）求值出的那条媒体地址 —— 正文只给一条地址的源
 * （91porn / Rule34 / Pornhub）和正文是完整播放页 HTML 的源（h视频），最后都收敛成
 * 「一条地址交给原生 Media3 播放器」。这里不再渲染规则网页、不再做图片收集，
 * 也没有「加入分组 / 系统播放器 / 阅读 / 用这些图」那一排按钮：打开就是看视频。
 *
 * 两个真机问题在这里处理：
 *  1. **签名会过期**：Pornhub 这类 CDN 的分片地址带短时效签名，下一次打开或播放
 *     中途可能直接 502。所以失败时**重新抓一次正文**拿新地址再试（[MAX_ATTEMPTS] 次），
 *     而不是抱着过期地址空转。
 *  2. **清单里最高档常常放不动**：交给 ExoPlayer 自适应，播放器侧封顶 1080
 *     （见 [RssVideoPlayer]）。
 *
 * 万一整篇正文里一个地址都没有（规则变了、站点改了），退回网页模式打开原文链接，
 * 至少不是一屏黑。
 */
private const val TAG = "RssVideo"
private const val MAX_ATTEMPTS = 3

private sealed interface VideoState {
    data object Loading : VideoState
    /**
     * **规则驱动**：`ruleContent` 输出的是 HTML，按规则渲染（h视频那类）。
     * 这种内容只有规则知道长什么样，不能交给站点页面。[mediaUrl] 是顺带抠出的
     * 地址（可能为空），给「加入分组」用。
     */
    data class RuleHtml(
        val html: String,
        val mediaUrl: String?,
        val headers: Map<String, String>,
    ) : VideoState

    /**
     * `ruleContent` 只给出一条**媒体地址**（91porn 这类）：不在本地合成播放页，
     * 改为加载**站点自己的播放页**让站点播放器出画，地址从 DOM 读回来。
     */
    data object Sniffing : VideoState
    /** 地址拿到了但放不动（签名/网络）。 */
    data class Failed(val reason: String) : VideoState
}

@Composable
fun RssVideoScreen(
    viewModel: WallpaperViewModel,
    article: RssArticle,
    onCancel: () -> Unit,
    /**
     * 已知的流（网页源在浏览器里嗅到的）：直接用这条播，不再去抓正文。
     * 为空时按正文里的地址播。
     */
    directStream: SniffedStream? = null,
) {
    var state by remember { mutableStateOf<VideoState>(VideoState.Loading) }
    var attempt by remember { mutableIntStateOf(0) }
    /** 每次重试都换 key，保证播放器真的被重建（而不是复用上一个失败实例）。 */
    var mediaKey by remember { mutableIntStateOf(0) }
    /** 播放器报错只触发一次重试，避免「报错 -> 重建 -> 再报错」的循环。 */
    var errorHandled by remember { mutableStateOf(false) }
    var articleHeaders by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var showGroupPicker by remember { mutableStateOf(false) }
    /** 「新建分组」弹层（与网盘 view 同一套流程）。 */
    var creatingGroup by remember { mutableStateOf(false) }
    var newGroupName by remember { mutableStateOf("") }
    /**
     * 原生播放器重试到上限仍失败时置 true：退回站点自己的播放页（WebView）。
     * 有些源的流只有站点播放器能放（合成播放页出不了画），这条兜底不能丢；
     * 置位后不再切回原生，避免「原生失败 → 站点 → 又切回原生」来回跳。
     */
    var useSitePlayer by remember(article.guid) { mutableStateOf(false) }
    /**
     * 当前播放地址是"复用来的"（缓存/正文里直接抠的）还是"刚解析出来的"。
     *
     * 只有复用来的才值得"清缓存 + 重新解析"再试一次（签名过期是常态）；
     * 刚解析出来就放不动的，多半是原生播放器跟这条流的兼容问题（CORS/加密/编码），
     * 再解析两遍只是让用户多等两次重新加载 —— 直接退回站点播放页。
     */
    var playUrlFromCache by remember(article.guid) { mutableStateOf(false) }
    /** 原生播放失败后"补一轮强制 Referer 请求头"的开关（只多试一次）。 */
    var headerRetry by remember(article.guid) { mutableStateOf(false) }
    /**
     * 站点播放器真正在用的媒体地址（从页面 DOM 里读出来的）。
     *
     * 播放现在交给站点自己的页面，所以「加入分组」要的地址不能只看规则解析结果
     * —— 站点用 `strencode2` 加密地址时，规则解不开（列表里那句"解析失败"），
     * 但站点自己的 JS 解得开。这里存它 DOM 里真正用的那条。
     */
    var resolvedMediaUrl by remember(article.guid) { mutableStateOf<String?>(null) }

    LaunchedEffect(article.sourceId, article.guid, attempt, directStream) {
        // 网页源在浏览器里嗅到的流：地址与请求头都现成，直接播，不再抓正文。
        val known = directStream
        if (known != null) {
            AppLog.d(TAG, "play direct stream: ${known.first.take(160)}")
            articleHeaders = known.second
            mediaKey++
            errorHandled = false
            state = VideoState.RuleHtml(known.first, known.first, known.second)
            return@LaunchedEffect
        }
        errorHandled = false
        // 刚解析过同一个视频 → 直接用记下来的地址起播，省掉一整轮"抓正文 + 抠地址"。
        // 播放失败会 invalidate 这条记录并走下面的重新解析。
        val cacheKey = "${article.sourceId}:${article.guid}"
        val cached = if (attempt == 0) RssVideoUrlCache.get(cacheKey) else null
        if (cached != null) {
            AppLog.d(TAG, "play cached url (${cached.url.takeLast(60)})")
            articleHeaders = cached.headers
            mediaKey++
            playUrlFromCache = true
            state = VideoState.RuleHtml("", cached.url, cached.headers)
            return@LaunchedEffect
        }
        state = VideoState.Loading
        val headers = try {
            LegadoRss.requestHeaders(article)
        } catch (_: Throwable) {
            emptyMap()
        }
        // 同时带上会话 cookie（登录态源取流常常要它）；导入器自己会合并源的
        // `header`（Referer/UA）并把 Referer 兜到源的 origin。
        articleHeaders = withOriginHeaders(article, headers + cookieHeadersFor(article.link))
        // 列表行里已经带着正文的（有些源列表就给了直链）：先就地抠一次地址，
        // 抠到就直接起播，省掉"抓整篇 + 跑规则（Rhino）"那一轮网络与求值。
        // 地址过期也没关系：播放失败会清缓存并重走下面这条完整解析。
        if (attempt == 0 && article.content.isNotBlank()) {
            val inline = extractVideoUrl(article.content, article.link)
            if (inline != null) {
                AppLog.d(TAG, "inline content url, play immediately: ${inline.takeLast(60)}")
                mediaKey++
                playUrlFromCache = true
                state = VideoState.RuleHtml("", inline, articleHeaders)
                RssVideoUrlCache.put(cacheKey, inline, articleHeaders)
                return@LaunchedEffect
            }
        }
        // 第 2 次起强制重抓：缓存里的地址可能带着过期签名。
        val content = try {
            viewModel.loadRssArticleContent(article, force = attempt > 0)
        } catch (t: Throwable) {
            AppLog.w(TAG, "content load failed: ${t.javaClass.simpleName}")
            null
        }
        val url = content?.let { extractVideoUrl(it.html, article.link) }
        if (url == null) {
            // 抠不出地址不代表没有视频：CDN 挑战页 / 403 的源，正文里什么都没有。
            // 打开文章页看站点自己的播放器请求什么（见 RssPageSniffer）。
            AppLog.d(TAG, "no media url (attempt=$attempt) -> sniff the page")
            state = VideoState.Sniffing
            return@LaunchedEffect
        }
        // 方案 3 的分流：**两种都按规则来**，区别只在怎么渲染。
        //  1) `ruleContent` 输出是 HTML（h视频那类，规则自己拼播放器标签）→
        //     直接渲染规则结果；
        //  2) 输出只是一条媒体地址（Rule34 / rou.video / 91porn 这类
        //     "正文=一条直链"）→ 这条地址**就是规则的结果**，必须用它播；
        //     渲染交给 WebView 自带的播放器（`loadUrl(媒体地址)`），
        //     而不是我们合成的播放页 —— 合成那条路在这台设备上
        //     CORS 要 XHR、blob 又 `readyState` 停在 0/1，一帧都不出。
        // 只有规则**什么都没给**时才退到站点页面。
        val raw = content?.html.orEmpty()
        if (raw.contains('<')) {
            AppLog.d(TAG, "rule content is HTML (${raw.length}B) -> render it as-is")
            playUrlFromCache = false
            state = VideoState.RuleHtml(raw, url, articleHeaders)
            RssVideoUrlCache.put("${article.sourceId}:${article.guid}", url, articleHeaders)
            return@LaunchedEffect
        }
        AppLog.d(
            TAG,
            "rule content is a media url -> play the RULE's url directly: ${url.take(130)}",
        )
        playUrlFromCache = false
        state = VideoState.RuleHtml("", url, articleHeaders)
        RssVideoUrlCache.put("${article.sourceId}:${article.guid}", url, articleHeaders)
    }

    // 播放地址：规则给的那条，或站点 DOM 里读出来的那条（加密源只有站点自己解得开）。
    val playing = state as? VideoState.RuleHtml
    val playUrl = resolvedMediaUrl ?: playing?.mediaUrl
    // 播放头：缓存里存的可能是补齐 Referer 之前的记录，这里再兜一次。
    // headerRetry = true 时强制把 Referer 换成文章页本身（CDN 只认这个）。
    val playHeaders = withOriginHeaders(
        article,
        playing?.headers ?: articleHeaders,
        forceReferer = headerRetry,
    )

    /** 原生播放器报错：先重抓正文换新地址（签名过期是常态），仍放不动则退回站点播放页。 */
    fun handlePlaybackFailure(reason: String) {
        AppLog.w(
            TAG,
            "native playback failed: $reason (attempt=$attempt cached=$playUrlFromCache)",
        )
        // 地址可能只是签名过期：丢掉缓存，重试那条路会重新解析。
        RssVideoUrlCache.invalidate("${article.sourceId}:${article.guid}")
        // 1) 地址是复用来的 → 可能是签名过期：清缓存重新解析再试。
        val worthRetry = playUrlFromCache && !errorHandled && attempt + 1 < MAX_ATTEMPTS
        if (worthRetry) {
            errorHandled = true
            attempt++
            return
        }
        // 2) 刚解析出来的地址也放不动，先补一轮最严格的请求头（Referer=文章页）再试：
        //    不少站点 CDN 缺 Referer 直接 403，而规则里未必写了 Referer。
        if (!headerRetry) {
            headerRetry = true
            mediaKey++
            return
        }
        // 刚解析出来就放不动（CORS / 加密 / 编码兼容），或者重试也用完了：
        // 退回站点自己的播放页 —— 别再让用户多看两遍"重新加载"。
        AppLog.w(TAG, "falling back to the site player")
        useSitePlayer = true
    }

    // 起播前记一行：主机 + 带上的请求头名字（值是 Cookie/Referer，不进日志）。
    // 排查"某个源放不出来"时，这一行能直接看出是不是缺 Referer / 缺 Cookie。
    LaunchedEffect(playUrl, headerRetry) {
        val url = playUrl ?: return@LaunchedEffect
        val host = try {
            java.net.URI(url).host ?: "?"
        } catch (_: Throwable) {
            "?"
        }
        AppLog.d(
            TAG,
            "native play: host=$host headers=${playHeaders.keys.sorted()} " +
                "referer=${playHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value?.take(60)}",
        )
    }

    // 外壳与网盘（WebDAV）的查看器一致：黑底、顶部标题 + 返回、底部提示 + 添加到分组。
    // 播放交给原生 Media3（原来是套 WebView 让站点播放器出画，按钮/手势都不统一）。
    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Black,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = article.title.ifBlank { stringResource(R.string.rss_video_title) },
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCancel) {
                    Text(stringResource(R.string.action_back), color = Color.White)
                }
            }

            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                when (val current = state) {
                    is VideoState.RuleHtml -> if (playUrl != null && !useSitePlayer) {
                        // 有地址就用原生播放器（与网盘同一套：ExoPlayer + 请求头 + 1080 封顶）。
                        RssVideoPlayer(
                            url = playUrl,
                            headers = current.headers,
                            modifier = Modifier.fillMaxSize(),
                            mediaKey = mediaKey,
                            onError = { reason -> handlePlaybackFailure(reason) },
                        )
                    } else {
                        // 纯 HTML 规则源（规则自己拼播放器标签）：只有渲染规则页才出画。
                        RssSitePlayer(
                            pageUrl = article.link,
                            modifier = Modifier.fillMaxSize(),
                            headers = current.headers,
                            ruleHtml = current.html.takeIf { it.isNotBlank() },
                            // 原生放不动时，这条地址仍交给站点播放器直接播。
                            mediaUrl = playUrl,
                        )
                    }

                    VideoState.Sniffing -> if (resolvedMediaUrl != null && !useSitePlayer) {
                        // 地址已经从站点 DOM 里读到了 → 交回原生播放器。
                        RssVideoPlayer(
                            url = resolvedMediaUrl!!,
                            headers = articleHeaders,
                            modifier = Modifier.fillMaxSize(),
                            mediaKey = mediaKey,
                            onError = { reason -> handlePlaybackFailure(reason) },
                        )
                    } else {
                        // 还没有地址：先让站点自己的播放页跑起来，从 DOM 里把地址读回来。
                        RssSitePlayer(
                            pageUrl = article.link,
                            modifier = Modifier.fillMaxSize(),
                            headers = articleHeaders,
                            onStreamFound = { url, _ -> resolvedMediaUrl = url },
                        )
                    }

                    VideoState.Loading -> HiLoadingHint(
                        text = stringResource(R.string.rss_video_loading),
                    )

                    is VideoState.Failed -> Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.rss_video_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.8f),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (attempt + 1 < MAX_ATTEMPTS) {
                                TextButton(onClick = {
                                    errorHandled = false
                                    attempt++
                                }) {
                                    Text(stringResource(R.string.rss_reload), color = Color.White)
                                }
                            }
                            TextButton(onClick = onCancel) {
                                Text(stringResource(R.string.action_back), color = Color.White)
                            }
                        }
                    }
                }
            }

            // 底部：和网盘查看器一样的一行（说明 + 添加到分组）。
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.online_viewer_online_hint),
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    enabled = playUrl != null,
                    onClick = { showGroupPicker = true },
                ) {
                    Text(stringResource(R.string.online_viewer_add_to_group))
                }
            }
        }
    }

    // 「添加到分组」：和网盘 view 用**同一个**选分组弹层（含「新建分组…」）。
    if (showGroupPicker && playUrl != null) {
        val groups by viewModel.groups.collectAsStateWithLifecycle()
        GroupPickerDialog(
            groups = groups,
            onDismiss = { showGroupPicker = false },
            onPick = { groupId ->
                showGroupPicker = false
                viewModel.addRssImagesToGroup(article, listOf(playUrl), groupId, playHeaders)
            },
            onCreateGroup = { creatingGroup = true },
        )
    }
    // 新建分组 → 建完立刻把这条视频下进去（与网盘同一套流程）。
    if (creatingGroup) {
        CreateGroupDialog(
            name = newGroupName,
            onNameChange = { newGroupName = it },
            onConfirm = {
                val name = newGroupName.trim()
                creatingGroup = false
                newGroupName = ""
                showGroupPicker = false
                if (name.isNotEmpty() && playUrl != null) {
                    viewModel.createGroupAndOpen(name) { newId ->
                        if (newId > 0L) {
                            viewModel.addRssImagesToGroup(
                                article, listOf(playUrl), newId, playHeaders,
                            )
                        }
                    }
                }
            },
            onDismiss = {
                creatingGroup = false
                newGroupName = ""
            },
        )
    }
}

/**
 * 播放/下载用的请求头：规则给的 + cookie，再补上 **Referer / Origin**。
 *
 * 为什么必须补：不少站点的 CDN（Pornhub 的 ev.phncdn.com 这类）缺 Referer 直接 403，
 * 而"阅读"规则里通常只写了 UA —— 于是下载（导入器自己会兜 origin）能成，
 * 原生播放却一直失败、最后退回站点播放页（用户报的现象）。
 *
 * [forceReferer] = true 时把 Referer 一律换成文章页本身（第二轮重试用）。
 */
private fun withOriginHeaders(
    article: RssArticle,
    base: Map<String, String>,
    forceReferer: Boolean = false,
): Map<String, String> {
    val origin = try {
        com.wallpaperswitcher.engine.OnlineSourceRules.originOf(article.link)
    } catch (_: Throwable) {
        null
    }
    val out = LinkedHashMap(base)
    if (forceReferer || out.keys.none { it.equals("Referer", ignoreCase = true) }) {
        val referer = article.link.takeIf { it.startsWith("http") }
            ?: origin?.let { "$it/" }
        if (referer != null) out["Referer"] = referer
    }
    if (out.keys.none { it.equals("Origin", ignoreCase = true) } && origin != null) {
        out["Origin"] = origin
    }
    return out
}

/**
 * 会话 jar 里该地址的 cookie，包成 `Cookie` 头给导入器用。
 *
 * 抓取/播放时 cookie 走 OkHttp 的 jar，而下载走的是导入器自己的客户端（不带 jar），
 * 所以这里显式把 cookie 传下去 —— 登录态的源（91porn 这类）取流常常要它。
 */
private fun cookieHeadersFor(link: String): Map<String, String> {
    if (link.isBlank()) return emptyMap()
    val cookie = try {
        com.wallpaperswitcher.engine.RssCookieStore.cookieHeader(link)
    } catch (_: Throwable) {
        ""
    }
    return if (cookie.isBlank()) emptyMap() else mapOf("Cookie" to cookie)
}
