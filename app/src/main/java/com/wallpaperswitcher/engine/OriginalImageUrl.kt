package com.wallpaperswitcher.engine

/**
 * 原图优先: subscription pages hand us whatever URL their `<img>` carried, and
 * gallery sites very often put a RESIZED copy there (WordPress `-300x200`
 * suffixes, CDN `?w=300&quality=70` params). Downloading that copy as a
 * wallpaper means the library only ever holds the thumbnail-resolution source.
 *
 * [upgrade] turns those URLs back into the original-image URL. It is a pure
 * string transformation; the importer still falls back to the given URL when
 * the upgraded one fails to download, so a wrong guess can never lose an image.
 */
object OriginalImageUrl {

    /**
     * WordPress / WooCommerce style size suffix right before the extension:
     * `photo-300x200.jpg` -> `photo.jpg`. Only 2-5 digit sizes are touched so a
     * legitimate name like `shot-4x4.png` keeps its suffix.
     */
    private val SIZE_SUFFIX = Regex(
        """[-_]\d{2,5}x\d{2,5}(?:-c)?(?=\.[A-Za-z0-9]{2,5}$)""",
        RegexOption.IGNORE_CASE,
    )

    /** One `url [descriptor]` entry of a `srcset`. */
    private val SRCSET_SEPARATOR = Regex("\\s+")

    /**
     * 描述符缺失时的权重：按 srcset 规范等于 `1x`。它高于 `300w` 这类小图
     * 变体、低于 `2x` / `1200w`，所以"只写 URL 的那一项"通常就是原图。
     */
    private const val BARE_ENTRY_WEIGHT = 1000.0

    /**
     * Query parameters that only describe a resized/derived variant. Dropping
     * them (in a URL with no unrelated params left) asks the origin for the
     * stored original. Params not in this list are preserved, and a query that
     * still has unknown params keeps them.
     */
    private val RESIZE_PARAMS = setOf(
        "w", "h", "width", "height",
        "resize", "fit", "crop", "size", "thumb", "thumbnail",
        "quality", "q", "format", "auto", "dpr",
        "x-oss-process", "image_process", "imageview", "imagemogr2",
    )

    /**
     * 文件名里的"尺寸词"：很多站点用 `xxx_thumb.jpg` / `xxx_small.jpg` /
     * `xxx_large.jpg` 表示不同尺寸。命中这些词说明当前这张是**被缩过的**。
     */
    private val SIZE_WORDS = listOf(
        "thumbnail", "thumb", "smaller", "small", "medium", "preview", "prev",
        "large", "big", "xl", "hd",
    )

    /** 一条链里最多保留几个"猜测"（链尾的页面 URL 不算在内）。 */
    private const val MAX_GUESSES = 3

    /**
     * 命中"被缩过"时依次尝试的后缀。
     *
     * 顺序是"**去掉尺寸后缀**优先"：绝大多数站点（Tumblr、WordPress、各类图床）
     * 的原图就是**没有后缀**的那个名字；`_orig` / `_original` / `_large` 是
     * 少数站点额外的"更大版本"。把最常见的那条放最前，能少付一次 404。
     */
    private val ORIGINAL_SUFFIXES = listOf("", "_orig", "_original", "_large")

    /**
     * Tumblr / 图床常见的纯数字尺寸后缀（`xxx_500.jpg` → `xxx.jpg` 通常就是原图）。
     */
    private val NUMERIC_SIZE_SUFFIX = Regex(
        """[_-](250|320|400|500|540|640|1280)(?=\.[A-Za-z0-9]{2,5}$)""",
        RegexOption.IGNORE_CASE,
    )

    /** Blogspot 的 `/s1600/`、`/s320-c/` 这类"路径中间"的尺寸段。 */
    private val PATH_SIZE_SEGMENT = Regex("""/s\d{2,4}(?:-c)?/""", RegexOption.IGNORE_CASE)

    /** 文件名（去掉扩展名）里是否带"尺寸词"，带则返回命中的那个词（小写）。 */
    private fun sizeWordIn(path: String): String? {
        val dot = path.lastIndexOf('.')
        val name = if (dot > 0) path.substring(0, dot) else path
        val lower = name.lowercase()
        // 从长到短匹配，避免 "small" 先命中 "smaller"。
        return SIZE_WORDS.firstOrNull { word ->
            lower.endsWith("_$word") || lower.endsWith("-$word")
        }
    }

    /**
     * "抓最大那张"的**候选链**（按从大到小排列，最后一项一定是 [url] 本身）。
     *
     * 为什么是链而不是一个 URL：站点命名没有统一标准，`_orig` 有的站有、有的站没有。
     * 调用方按顺序试，404 就换下一个，最后一定回到页面给的 URL —— 猜错不会丢图。
     *
     * 规则（全部是纯字符串变换）：
     *  - 文件名带尺寸词（`_thumb` / `_small` / `_medium` / `_large` …）→
     *    依次试 `_orig` / `_original` / `_large` / 去掉后缀；
     *  - Tumblr 式纯数字后缀（`_500` / `_640` / `_1280`）→ 去掉后缀；
     *  - Blogspot 式路径段（`/s320-c/`）→ `/s0/`；
     *  - 再加上 [upgrade] 已经处理的 WordPress 尺寸后缀与 resize 查询参数。
     */
    fun candidates(url: String): List<String> {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return listOf(url)
        val upgraded = upgrade(trimmed)

        val out = LinkedHashSet<String>()
        val hashIndex = upgraded.indexOf('#')
        val noFragment = if (hashIndex >= 0) upgraded.substring(0, hashIndex) else upgraded
        val queryIndex = noFragment.indexOf('?')
        val path = if (queryIndex >= 0) noFragment.substring(0, queryIndex) else noFragment

        // 1) Blogspot 式路径尺寸段 → /s0/
        if (PATH_SIZE_SEGMENT.containsMatchIn(path)) {
            out += PATH_SIZE_SEGMENT.replace(path, "/s0/") +
                if (queryIndex >= 0) noFragment.substring(queryIndex) else ""
        }

        val word = sizeWordIn(path)
        when {
            // 2) 文件名带尺寸词：按"大 → 小"试变体
            word != null -> {
                val dot = path.lastIndexOf('.')
                val stem = if (dot > 0) path.substring(0, dot) else path
                val ext = if (dot > 0) path.substring(dot) else ""
                val tail = if (queryIndex >= 0) noFragment.substring(queryIndex) else ""
                val base = stemWithoutSizeWord(stem, word)
                for (suffix in ORIGINAL_SUFFIXES) {
                    // 当前词本身就是 large 时，不必再试 _large
                    if (suffix == "_large" && word == "large") continue
                    out += base + suffix + ext + tail
                }
            }
            // 3) 纯数字尺寸后缀
            NUMERIC_SIZE_SUFFIX.containsMatchIn(path) -> {
                out += NUMERIC_SIZE_SUFFIX.replace(path, "") +
                    if (queryIndex >= 0) noFragment.substring(queryIndex) else ""
            }
        }

        // 4) upgrade() 的结果与页面原始 URL 兜底
        out += upgraded
        out += trimmed
        // **链尾必须是页面给的 URL**（猜错不能丢图）。所以先给"猜测"限个数量，
        // 再把兜底项接在最前面 —— 之前这里直接 take(4)，把兜底项裁掉了（测试抓到）。
        val guesses = out.toList().filter { it != trimmed }.take(MAX_GUESSES)
        return (guesses + trimmed).distinct()
    }

    /** [stem] 去掉结尾 `_word` / `-word` 之后的词干；去不掉就返回 [stem]。 */
    private fun stemWithoutSizeWord(stem: String, word: String): String = when {
        stem.endsWith("_$word") -> stem.dropLast(word.length + 1)
        stem.endsWith("-$word") -> stem.dropLast(word.length + 1)
        else -> stem
    }

    /** The original-image URL for [url], or [url] itself when nothing matches. */
    fun upgrade(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return url
        val hashIndex = trimmed.indexOf('#')
        val withoutFragment = if (hashIndex >= 0) trimmed.substring(0, hashIndex) else trimmed
        val queryIndex = withoutFragment.indexOf('?')
        val path = if (queryIndex >= 0) {
            withoutFragment.substring(0, queryIndex)
        } else {
            withoutFragment
        }
        val query = if (queryIndex >= 0) withoutFragment.substring(queryIndex + 1) else null

        val upgradedPath = SIZE_SUFFIX.replace(path, "")

        if (query == null || query.isEmpty()) {
            return upgradedPath + if (hashIndex >= 0) trimmed.substring(hashIndex) else ""
        }
        val kept = query.split('&')
            .filter { part ->
                val name = part.substringBefore('=').lowercase()
                name.isNotEmpty() && name !in RESIZE_PARAMS
            }
        val rebuilt = if (kept.isEmpty()) upgradedPath else "$upgradedPath?" + kept.joinToString("&")
        return rebuilt + if (hashIndex >= 0) trimmed.substring(hashIndex) else ""
    }

    /**
     * `srcset` / `data-srcset` 里**最大的一张**，解析不出来时返回 null。
     *
     * 为什么不取第一项：srcset 按约定从小到大排列，而浏览器交给 `currentSrc`
     * 的是"为当前屏幕/DPR 选中的展示尺寸"——`<picture>` 里还经常是 WebP 这种
     * 转码变体。订阅源"下到分组"的必须是原图，所以这里按尺寸描述符排序：
     * `1200w` > `2x`(=2000) > 无描述符(=1000) > `480w`；同样大小时取后一项。
     */
    fun largestFromSrcset(srcset: String?): String? {
        val raw = srcset?.trim().orEmpty()
        if (raw.isEmpty()) return null
        // 整条属性就是一个 data: URI 时它的 payload 里也有逗号，不能当 srcset 切。
        if (raw.startsWith("data:", ignoreCase = true)) return null
        var best: String? = null
        var bestWeight = Double.NEGATIVE_INFINITY
        for (entry in raw.split(',')) {
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split(SRCSET_SEPARATOR)
            val url = parts.firstOrNull().orEmpty()
            if (url.isEmpty() || url.startsWith("data:", ignoreCase = true)) continue
            val descriptor = parts.getOrNull(1)?.lowercase().orEmpty()
            val weight = when {
                descriptor.endsWith("w") ->
                    descriptor.dropLast(1).toDoubleOrNull() ?: BARE_ENTRY_WEIGHT
                descriptor.endsWith("x") ->
                    (descriptor.dropLast(1).toDoubleOrNull() ?: 1.0) * BARE_ENTRY_WEIGHT
                else -> BARE_ENTRY_WEIGHT
            }
            // `>=`: srcset 约定从小到大，同样大小时取后出现的一项。
            if (weight >= bestWeight) {
                bestWeight = weight
                best = url
            }
        }
        return best
    }
}
