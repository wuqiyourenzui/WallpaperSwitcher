package com.wallpaperswitcher.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.RssArticle
import com.wallpaperswitcher.data.RssSource
import com.wallpaperswitcher.ui.theme.HiLoadingHint
import com.wallpaperswitcher.util.AppLog
import com.wallpaperswitcher.viewmodel.WallpaperViewModel

private const val TAG = "RssArticle"

/** 文章打开后走哪条路。 */
private enum class ArticleMode { VIDEO, IMAGE, BROWSER }

/**
 * 订阅源文章的入口：**先看正文内容，再决定怎么显示**。
 *
 *  - 正文里能抠出媒体地址（或页面里有播放器钩子）→ 视频播放页（[RssVideoScreen]）；
 *  - 正文是图文/图集 → 图片收集页（[RssImageScreen]，原来的流程）；
 *  - **正文压根没拿到**（网页源：规则抓不到内容、要登录或跑站点脚本）→
 *    直接用浏览器打开原文（[RssArticleBrowserScreen]）。
 *
 * 判定用的是**规则求值后的正文**，也就是「点开文章里面的内容」，不是列表项的字段。
 */
@Composable
fun RssArticleScreen(
    viewModel: WallpaperViewModel,
    source: RssSource?,
    article: RssArticle,
    onBack: () -> Unit,
    /** 图片收集页点了「用这些图」：把结果交回文章列表，由它打开选择器。 */
    onUseImages: (List<String>, Map<String, String>, List<String>) -> Unit,
) {
    var mode by remember(article.sourceId, article.guid) { mutableStateOf<ArticleMode?>(null) }
    /** 浏览器页里嗅到的流：有值就直接切原生播放器（网页源其实是个视频页）。 */
    var sniffed by remember(article.sourceId, article.guid) {
        mutableStateOf<SniffedStream?>(null)
    }

    LaunchedEffect(article.sourceId, article.guid) {
        val html = try {
            viewModel.loadRssArticleContent(article).html
        } catch (t: Throwable) {
            AppLog.w(TAG, "content load failed: ${t.javaClass.simpleName}")
            ""
        }
        val decided = when {
            // 图片 API 源：条目本身就是一条媒体直链，loadRssArticleContent 对这类源
            // 直接返回空正文 + 一条链接。先判它，否则会落到下面的"空正文 → 浏览器"
            // 分支，用户点进条目只能看到"用系统浏览器打开"（真机复现）。
            //
            // 按**链接扩展名**分图片/视频：栗次元的 acg 分类返回 mp4（单条可达
            // 16MB），这类条目要走原生播放器，而不是图片选择页。
            source?.type == RssSource.TYPE_IMAGE_API ->
                if (com.wallpaperswitcher.engine.ImageApiRules.isVideoUrl(article.link)) {
                    ArticleMode.VIDEO
                } else {
                    ArticleMode.IMAGE
                }
            // 空正文 = 没抓到内容（网页源 / 被 CDN 挡回来）：交给浏览器，
            // 用户在网页里至少能看到文章本身 —— 真机上一堆 `image article (0B)`
            // 就是这么来的（规则脚本跟我们的引擎不兼容，或站点回挑战页）。
            html.isBlank() -> ArticleMode.BROWSER
            // 视频文章走原生播放器。**这里的解析是能成功的**：真机日志里
            // 91porn 的文章被解出了真正的 mp4 地址
            // （`la.btc620.com//mp43/1242134.mp4?st=…`）并播放。
            // 播放器内部自带兜底：解析不出来时才退到网页嗅探
            // （见 RssVideoScreen 的 VideoState.Sniffing）。
            // 曾经把这里改成 BROWSER 想让观感和阅读一致，结果绕过了解析 ——
            // 站点给未解析的请求只回 639B 的 stub，视频反而看不了（已回退）。
            isVideoArticle(html, article.link) -> ArticleMode.VIDEO
            else -> ArticleMode.IMAGE
        }
        AppLog.d(
            TAG,
            "${decided.name.lowercase()} article (${html.length}B): ${article.link.take(90)}",
        )
        mode = decided
    }

    // 加载阶段（mode == null）也要有自己的返回处理：
    // 否则系统返回事件会落空到外层的通用 BackHandler（它不知道文章叠层正开着，
    // 会把 currentScreen 从 SubscriptionArticles 改成 Subscriptions → 用户看到
    // "点开文章过一会儿自动回到订阅列表"）。见 2026-12-20 日志：
    //   RssArticle: browser article (0B) ...
    //   NavBack: generic back: currentScreen=SubscriptionArticles(sourceId=32)
    androidx.activity.compose.BackHandler { onBack() }

    when (mode) {
        null -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            HiLoadingHint(text = stringResource(R.string.rss_content_loading))
        }

        ArticleMode.VIDEO -> RssVideoScreen(
            viewModel = viewModel,
            article = article,
            onCancel = onBack,
            // 图片 API 源的视频条目本身就是可播地址（acg/*.mp4）：
            // 直接把它当"已解析出的流"，省掉一次网页嗅探（那颗直链当成
            // 网页去嗅探只会白白多等几秒，真机日志里的 `video article (0B)`）。
            directStream = if (source?.type == RssSource.TYPE_IMAGE_API) {
                article.link to emptyMap()
            } else {
                null
            },
        )

        ArticleMode.IMAGE -> RssImageScreen(
            viewModel = viewModel,
            source = source,
            article = article,
            onCancel = onBack,
            onUseImages = onUseImages,
        )

        ArticleMode.BROWSER -> {
            val stream = sniffed
            if (stream != null) {
                // 用户在网页里点了「用这个视频」→ 原生播放器（+ 加入分组）。
                RssVideoScreen(
                    viewModel = viewModel,
                    article = article,
                    onCancel = onBack,
                    directStream = stream,
                )
            } else {
                RssArticleBrowserScreen(
                    article = article,
                    onBack = onBack,
                    onStreamFound = { url, headers -> sniffed = url to headers },
                )
            }
        }
    }
}
