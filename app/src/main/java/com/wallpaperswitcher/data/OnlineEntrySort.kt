package com.wallpaperswitcher.data

import com.wallpaperswitcher.engine.OnlineBrowser
import java.util.Locale

/** 目录内条目的排序字段。 */
enum class OnlineEntrySortField {
    /** 修改时间（WebDAV 的 getlastmodified / SMB 的 lastModified）。 */
    MODIFIED,

    /** 名称（显示名）。 */
    NAME,

    /** 大小（目录计 0）。 */
    SIZE,
}

/** 正序 / 倒序（desc = 新→旧、Z→A、大→小）。 */
enum class OnlineEntrySortDirection { ASC, DESC }

/**
 * 浏览页里目录内容的排序方式。
 *
 * 两种特殊值：
 *  - [server] = 保持服务端返回的顺序（默认，和以前一致）；
 *  - 其余 = 字段 + 方向，token 形如 `modified_desc`、`size_asc`。
 *
 * 不管怎么排，**目录永远在文件前面**（这里的"顺序"只决定文件/目录各自内部的先后）。
 */
data class OnlineEntrySort(
    val field: OnlineEntrySortField?,
    val direction: OnlineEntrySortDirection = OnlineEntrySortDirection.DESC,
) {

    val isServerOrder: Boolean get() = this.field == null

    val token: String
        get() {
            val f = this.field ?: return SERVER_TOKEN
            return "${f.name.lowercase(Locale.ROOT)}_${direction.name.lowercase(Locale.ROOT)}"
        }

    fun toggledDirection(): OnlineEntrySort = copy(
        direction = if (direction == OnlineEntrySortDirection.ASC) {
            OnlineEntrySortDirection.DESC
        } else {
            OnlineEntrySortDirection.ASC
        },
    )

    companion object {
        const val SERVER_TOKEN = "server"

        /** 默认：服务端顺序（换到"排序"是用户主动动作，不能悄悄改掉原有手感）。 */
        val DEFAULT = OnlineEntrySort(field = null)

        fun server() = DEFAULT

        fun of(field: OnlineEntrySortField, direction: OnlineEntrySortDirection) =
            OnlineEntrySort(field, direction)

        /** 解析 token；认不出来回默认（服务端顺序）。 */
        fun parse(token: String?): OnlineEntrySort {
            val raw = token?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (raw.isEmpty() || raw == SERVER_TOKEN) return DEFAULT
            val parts = raw.split('_')
            if (parts.size != 2) return DEFAULT
            val field = when (parts[0]) {
                "modified" -> OnlineEntrySortField.MODIFIED
                "name" -> OnlineEntrySortField.NAME
                "size" -> OnlineEntrySortField.SIZE
                else -> return DEFAULT
            }
            val direction = when (parts[1]) {
                "asc" -> OnlineEntrySortDirection.ASC
                "desc" -> OnlineEntrySortDirection.DESC
                else -> return DEFAULT
            }
            return OnlineEntrySort(field, direction)
        }
    }
}

/**
 * 排目录条目。纯函数，便于单测。
 *
 * 规则：
 *  - **目录恒在文件前**；
 *  - 组内按字段 + 方向；
 *  - 平手按显示名（不区分大小写）→ 路径，保证顺序稳定（否则每次重排列表会自己跳）；
 *  - [OnlineEntrySort.isServerOrder] 时原样返回（保留服务端顺序）。
 */
object OnlineEntrySorter {

    fun sort(entries: List<OnlineBrowser.Entry>, sort: OnlineEntrySort): List<OnlineBrowser.Entry> {
        if (sort.isServerOrder || entries.size <= 1) return entries
        val field = sort.field ?: return entries
        val primary: Comparator<OnlineBrowser.Entry> = when (field) {
            OnlineEntrySortField.MODIFIED -> compareBy { it.modifiedMs }
            OnlineEntrySortField.NAME -> compareBy { keyOf(it) }
            OnlineEntrySortField.SIZE -> compareBy { if (it.isDir) 0L else it.size }
        }
        val directed = if (sort.direction == OnlineEntrySortDirection.ASC) {
            primary
        } else {
            primary.reversed()
        }
        val dirsFirst = compareBy<OnlineBrowser.Entry> { if (it.isDir) 0 else 1 }
        val tieBreak = compareBy<OnlineBrowser.Entry> { keyOf(it) }.thenBy { it.path }
        return entries.sortedWith(dirsFirst.then(directed).then(tieBreak))
    }

    private fun keyOf(entry: OnlineBrowser.Entry): String =
        entry.displayName.lowercase(Locale.ROOT)
}
