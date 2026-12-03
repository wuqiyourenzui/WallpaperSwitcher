package com.wallpaperswitcher.data

import com.wallpaperswitcher.engine.OnlineBrowser
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 浏览页"目录内容"排序的契约。
 *
 * 重点钉住三件事：目录恒在文件前、六个方向都对、token 认不出来时回"服务端顺序"
 *（旧数据/被改坏不能让列表乱掉）。
 */
class OnlineEntrySortTest {

    private fun entry(
        name: String,
        isDir: Boolean = false,
        size: Long = 0L,
        modifiedMs: Long = 0L,
    ) = OnlineBrowser.Entry(
        name = name,
        displayName = name,
        path = if (isDir) "/$name/" else "/$name",
        isDir = isDir,
        size = size,
        modifiedMs = modifiedMs,
    )

    @Test
    fun `token round-trips and garbage falls back to server order`() {
        assertEquals(OnlineEntrySort.DEFAULT, OnlineEntrySort.parse(null))
        assertEquals(OnlineEntrySort.DEFAULT, OnlineEntrySort.parse(""))
        assertEquals(OnlineEntrySort.DEFAULT, OnlineEntrySort.parse("server"))
        assertEquals(OnlineEntrySort.DEFAULT, OnlineEntrySort.parse("bogus"))
        assertEquals(OnlineEntrySort.DEFAULT, OnlineEntrySort.parse("name_sideways"))
        for (field in OnlineEntrySortField.entries) {
            for (direction in OnlineEntrySortDirection.entries) {
                val sort = OnlineEntrySort.of(field, direction)
                assertEquals(sort, OnlineEntrySort.parse(sort.token))
            }
        }
    }

    @Test
    fun `server order keeps the input untouched`() {
        val a = entry("b.jpg")
        val b = entry("a.jpg")
        val list = listOf(a, b)
        assertEquals(list, OnlineEntrySorter.sort(list, OnlineEntrySort.DEFAULT))
    }

    @Test
    fun `sorts by modified time in both directions`() {
        val old = entry("old.jpg", modifiedMs = 100)
        val mid = entry("mid.jpg", modifiedMs = 200)
        val new = entry("new.jpg", modifiedMs = 300)
        val list = listOf(old, new, mid)
        assertEquals(
            listOf("new.jpg", "mid.jpg", "old.jpg"),
            OnlineEntrySorter.sort(
                list,
                OnlineEntrySort.of(
                    OnlineEntrySortField.MODIFIED, OnlineEntrySortDirection.DESC,
                ),
            ).map { it.displayName },
        )
        assertEquals(
            listOf("old.jpg", "mid.jpg", "new.jpg"),
            OnlineEntrySorter.sort(
                list,
                OnlineEntrySort.of(
                    OnlineEntrySortField.MODIFIED, OnlineEntrySortDirection.ASC,
                ),
            ).map { it.displayName },
        )
    }

    @Test
    fun `sorts by name case-insensitively`() {
        val list = listOf(entry("beta.jpg"), entry("Alpha.jpg"), entry("gamma.jpg"))
        assertEquals(
            listOf("Alpha.jpg", "beta.jpg", "gamma.jpg"),
            OnlineEntrySorter.sort(
                list,
                OnlineEntrySort.of(OnlineEntrySortField.NAME, OnlineEntrySortDirection.ASC),
            ).map { it.displayName },
        )
        assertEquals(
            listOf("gamma.jpg", "beta.jpg", "Alpha.jpg"),
            OnlineEntrySorter.sort(
                list,
                OnlineEntrySort.of(OnlineEntrySortField.NAME, OnlineEntrySortDirection.DESC),
            ).map { it.displayName },
        )
    }

    @Test
    fun `sorts by size and keeps directories first`() {
        val dir = entry("2026", isDir = true, size = 0L)
        val small = entry("small.jpg", size = 10)
        val big = entry("big.mp4", size = 9_000)
        val list = listOf(small, dir, big)
        // 按大小降序：目录仍然排最前，文件按大小
        assertEquals(
            listOf("2026", "big.mp4", "small.jpg"),
            OnlineEntrySorter.sort(
                list,
                OnlineEntrySort.of(OnlineEntrySortField.SIZE, OnlineEntrySortDirection.DESC),
            ).map { it.displayName },
        )
        // 按大小升序：目录依旧在前
        assertEquals(
            listOf("2026", "small.jpg", "big.mp4"),
            OnlineEntrySorter.sort(
                list,
                OnlineEntrySort.of(OnlineEntrySortField.SIZE, OnlineEntrySortDirection.ASC),
            ).map { it.displayName },
        )
    }

    @Test
    fun `ties are resolved stably by name then path`() {
        val a = entry("b.jpg", modifiedMs = 5)
        val b = entry("a.jpg", modifiedMs = 5)
        val sorted = OnlineEntrySorter.sort(
            listOf(a, b),
            OnlineEntrySort.of(OnlineEntrySortField.MODIFIED, OnlineEntrySortDirection.DESC),
        )
        assertEquals(listOf("a.jpg", "b.jpg"), sorted.map { it.displayName })
        // 输入顺序换了，结果必须一致
        assertEquals(
            sorted.map { it.path },
            OnlineEntrySorter.sort(
                listOf(b, a),
                OnlineEntrySort.of(OnlineEntrySortField.MODIFIED, OnlineEntrySortDirection.DESC),
            ).map { it.path },
        )
    }

    @Test
    fun `empty list and single entry are returned as-is`() {
        val empty = emptyList<OnlineBrowser.Entry>()
        assertEquals(
            empty,
            OnlineEntrySorter.sort(
                empty,
                OnlineEntrySort.of(OnlineEntrySortField.NAME, OnlineEntrySortDirection.ASC),
            ),
        )
        val one = listOf(entry("only.jpg"))
        assertEquals(
            one,
            OnlineEntrySorter.sort(
                one,
                OnlineEntrySort.of(OnlineEntrySortField.NAME, OnlineEntrySortDirection.DESC),
            ),
        )
    }
}
