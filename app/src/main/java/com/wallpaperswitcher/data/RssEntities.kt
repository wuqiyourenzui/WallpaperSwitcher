package com.wallpaperswitcher.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 阅读订阅源: an RSS / Atom feed, primarily imported from a Legado (阅读)
 * subscription-source JSON so an existing Legado setup can be reused as-is.
 *
 * [rawJson] keeps the original Legado object: the extra rule fields
 * (`ruleArticles`, `ruleImage`, `header`, …) are not interpreted yet, but the
 * source stays a faithful copy that can be re-exported or upgraded later.
 */
@Entity(tableName = "rss_sources")
data class RssSource(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String = "",
    /** The feed URL (`sourceUrl` in Legado). */
    val url: String = "",
    /** Legado `type`: 0 = RSS, 1 = Atom, 2 = JSON; anything else is rule-based. */
    val type: Int = 0,
    /**
     * 阅读 `articleStyle`: 0 = 默认列表、1 = 列表、2 = 两列网格、3 = 瀑布流、
     * 4 = 三列网格。源怎么排版，列表就怎么排（见 SubscriptionScreen）。
     */
    val articleStyle: Int = 0,
    val enabled: Boolean = true,
    /** The original Legado JSON object (empty for a manually added feed). */
    val rawJson: String = "",
    val lastFetchAt: Long = 0L,
    /** Language-neutral result code (see OnlineSourceRules.ResultInfo). */
    val lastResult: String = "",
    val lastErrorAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    /** 每轮抓取上限（0 = 用该类型的内置默认，见 RssSync）。 */
    val maxPerFetch: Int = 0,
    /** 每源保留上限（0 = 用该类型的内置默认）。 */
    val keepCount: Int = 0,
    /** 自动刷新冷却分钟（0 = 用该类型的内置默认）。 */
    val refreshCooldownMinutes: Int = 0,
) {
    companion object {
        /** 普通订阅源（RSS / Atom / JSON feed），[type] 的默认值。 */
        const val TYPE_FEED = 0
        /** 阅读 `type = 1`：Atom 源。 */
        const val TYPE_ATOM = 1
        /** 阅读 `type = 2`：JSON 规则源（含视频源）。 */
        const val TYPE_JSON_RULES = 2
        /**
         * 图片 API 源。
         *
         * `url` 里**每行一个端点**（空行与 `#` 开头的行忽略），例如：
         * ```
         * https://t.alcy.cc/json?mp=4
         * https://t.alcy.cc/json?pc=4
         * # https://t.alcy.cc/json?acg=2   ← 视频分类，留给以后的视频链路
         * ```
         * 抓取时把返回的图片链接转成文章条目，用户在订阅页浏览后**手动**
         * 选择加入分组（不像「在线来源」那样自动下载）。
         */
        const val TYPE_IMAGE_API = 3
    }
}

/**
 * One feed item. `(sourceId, guid)` is the identity: a re-fetch updates the
 * existing row instead of duplicating it. [isRead] survives a refresh.
 */
@Entity(
    tableName = "rss_articles",
    primaryKeys = ["sourceId", "guid"],
    foreignKeys = [ForeignKey(
        entity = RssSource::class,
        parentColumns = ["id"],
        childColumns = ["sourceId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("sourceId")]
)
data class RssArticle(
    val sourceId: Long,
    val guid: String,
    val title: String = "",
    val link: String = "",
    val description: String = "",
    /** Full article body when the feed provides one (may contain HTML). */
    val content: String = "",
    /** First usable image of the item, for the list thumbnail / 设为壁纸. */
    val imageUrl: String = "",
    /**
     * 阅读 `URL,{…}` 请求选项里的请求头（JSON 对象，空串 = 没有）。
     * 文章页在 WebView 里打开、封面用 Coil 抓取时按它补齐 Referer 之类。
     */
    val requestHeaders: String = "",
    /** 阅读 category (`sortUrl` entry) this article was fetched from. */
    val sort: String = "",
    val publishedAt: Long = 0L,
    val fetchedAt: Long = System.currentTimeMillis(),
    val isRead: Boolean = false,
)

/** Projection: a cached article body (see RssArticleDao.getContents). */
data class GuidContent(val guid: String = "", val content: String = "")

