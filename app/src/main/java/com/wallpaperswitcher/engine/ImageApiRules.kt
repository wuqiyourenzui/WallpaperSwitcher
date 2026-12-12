package com.wallpaperswitcher.engine

/**
 * 图片 API 源（栗次元 t.alcy.cc 一类）的规则：分类目录、端点生成、链接基址。
 *
 * 纯字符串运算，不依赖 Android，单测直接覆盖（见 `ImageApiRulesTest`）。
 *
 * ## 为什么需要"分类目录"
 *
 * 这类站点有十几个分类（横图 / 竖图 / 萌版 / 原神 / 风景 / 初音 / 头像 / ACG 动图 …），
 * 让用户自己拼 `?xx=N` 不现实。用户提需求时说的是"显示所有分类"，所以这里维护
 * 一份分类表，UI 用开关勾选，保存时折算成多行端点。
 *
 * ## 端点格式（实测）
 *
 * - 单分类：`https://t.alcy.cc/json?<cat>=<n>` → 返回 n 条
 * - **不要**试图一次请求多个分类：`?pc=1&mp=1` 只会返回第一条，`?all=3` 返回首页 HTML
 * - 未知分类 / 自适应类（`ycy` / `moez` / `ysz` / `mikuz`）不支持 json 接口，返回 HTML
 */
internal object ImageApiRules {

    /** 一个分类：接口键 + 中文名（品牌/专有名不进翻译）。 */
    data class Category(val key: String, val label: String, val video: Boolean = false)

    /**
     * 栗次元全部分类（顺序 = 首页标签顺序，横图在前、竖图紧随其后）。
     *
     * `acg` 是视频分类（实测返回 mp4，单条能到 16MB），单独标出来，UI 里加"视频"
     * 角标，抓取后走订阅源的视频链路（点条目直接进原生播放器）。
     */
    val ALCY_CATEGORIES: List<Category> = listOf(
        Category("pc", "PC 横图"),
        Category("mp", "移动竖图"),
        Category("moe", "萌版横图"),
        Category("moemp", "萌版竖图"),
        Category("ys", "原神横图"),
        Category("ysmp", "原神竖图"),
        Category("fj", "风景横图"),
        Category("miku", "初音未来横图"),
        Category("mikump", "初音未来竖图"),
        Category("bd", "白底横图"),
        Category("tx", "头像方图"),
        Category("lai", "七濑胡桃"),
        Category("xhl", "小狐狸"),
        Category("acg", "ACG 动图", video = true),
    )

    /** 默认勾选的分类：手机壁纸最常用的三类（用户确认过的组合）。 */
    val ALCY_DEFAULT_SELECTED: Set<String> = setOf("mp", "pc", "moe")

    /** 默认每个分类每次抓几张。 */
    const val DEFAULT_PER_CATEGORY = 4

    const val ALCY_HOST = "t.alcy.cc"

    /** `?mp=4` / `?acg=2` 这种端点。 */
    fun endpoint(host: String, category: String, count: Int): String {
        val n = count.coerceIn(1, 20)
        return "https://$host/json?$category=$n"
    }

    /**
     * 把"勾选的分类"折成多行端点文本（存进 `RssSource.url`）。
     *
     * 按 [ALCY_CATEGORIES] 的顺序输出，保证同一组勾选每次生成的结果一致
     * （否则保存一次就变一次，`remember` 的键会抖）。
     */
    fun endpointsFor(
        host: String,
        selected: Set<String>,
        perCategory: Int = DEFAULT_PER_CATEGORY,
        categories: List<Category> = ALCY_CATEGORIES,
    ): String = categories
        .filter { it.key in selected }
        .joinToString("\n") { endpoint(host, it.key, perCategory) }

    /**
     * 从已有端点文本反推勾选的分类。
     *
     * 用于"打开已有源时把开关点亮"。认不出任何分类时返回空集合，调用方保留原状。
     */
    fun selectedFrom(
        endpoints: String,
        categories: List<Category> = ALCY_CATEGORIES,
    ): Set<String> {
        val known = categories.map { it.key }.toSet()
        return endpoints.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                // https://t.alcy.cc/json?mp=4 → mp
                val query = line.substringAfter("?", "")
                if (query.isEmpty()) null
                else query.substringBefore("&").substringBefore("=").takeIf { it in known }
            }
            .toSet()
    }

    /**
     * 列表缩略图 URL。
     *
     * 用户要求**下载用原图**，这一点不变；但列表一次性加载 12 张原图（单张可达
     * 3.4MB）会把订阅页拖慢到几秒。栗次元的直链支持 `?w=<像素>` 实时缩放
     * （实测 3.39MB → 161KB），所以只有**列表缩略图**走缩放，点进去看图和
     * 加入分组仍然拿原图。
     */
    fun thumbnailUrl(url: String, width: Int = 400): String {
        if (url.isBlank()) return url
        if (url.startsWith("content://") || url.startsWith("file://")) return url
        if (url.contains("?w=") || url.contains("&w=")) return url
        val sep = if (url.contains('?')) "&" else "?"
        return "$url$sep" + "w=" + width.coerceIn(120, 2000)
    }

    // --- 可自定义的抓取限制（0 = 用内置默认）---

    /** 每轮抓取上限：用户填 0 或越界时回落到 [defaultMaxPerFetch]。 */
    fun maxPerFetch(custom: Int, defaultMaxPerFetch: Int): Int =
        if (custom in 1..200) custom else defaultMaxPerFetch

    /** 每源保留上限：自定义值不能小于一轮的抓取量（否则刚进来的图立刻被丢）。 */
    fun keepCount(custom: Int, perFetch: Int, defaultKeep: Int): Int {
        val want = if (custom in 1..5000) custom else defaultKeep
        return want.coerceAtLeast(perFetch)
    }

    /** 自动刷新冷却（分钟 → 毫秒）：0 或越界时回落到 [defaultCooldownMs]。 */
    fun cooldownMs(customMinutes: Int, defaultCooldownMs: Long): Long =
        if (customMinutes in 1..10_080) customMinutes * 60_000L else defaultCooldownMs

    /** 这个链接是不是视频（用来决定走播放器还是图片选择页）。 */
    fun isVideoUrl(url: String): Boolean =
        Regex("""\.(mp4|webm|mov|m4v|mkv)(\?|$)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(url)
}
