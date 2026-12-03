package com.wallpaperswitcher.engine

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目录列表磁盘缓存的「进程重启后还在」这条契约。
 *
 * 用户抱怨的正是：WebDAV 目录列表加载过，退出 App 再进来又要重新拉一遍。
 * 这个测试用**两个实例**模拟"重启"：第一个实例写入，第二个实例从磁盘读回来。
 */
class OnlineBrowseCacheTest {

    private val dir: File = Files.createTempDirectory("online-browse").toFile()

    @After
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun entry(name: String) = OnlineBrowser.Entry(
        name = name,
        displayName = name,
        path = "/$name",
        isDir = false,
        size = 1L,
        modifiedMs = 2L,
        mediaType = MediaTypes.IMAGE,
        url = "https://dav.example/$name",
    )

    /** 写盘是异步的：等文件真的落地（最多 ~3s）。 */
    private fun awaitFile(sourceId: Long): File {
        val file = File(dir, "$sourceId.browse")
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile && file.length() > 0L) return file
            Thread.sleep(20)
        }
        return file
    }

    @Test
    fun `listings survive a simulated restart`() {
        val first = OnlineBrowseCache(dir)
        assertNull("第一次当然没有缓存", first.get(7L, "/2026/"))
        first.put(
            7L, "/2026/",
            OnlineBrowseCache.Snapshot(1234L, listOf(entry("a.jpg"), entry("b.jpg"))),
        )
        awaitFile(7L)

        // 新实例 = 进程重启后
        val afterRestart = OnlineBrowseCache(dir)
        val snapshot = afterRestart.get(7L, "/2026/")
        assertNotNull("重启后必须还能读到目录列表", snapshot)
        assertEquals(1234L, snapshot!!.fetchedAtMs)
        assertEquals(listOf("a.jpg", "b.jpg"), snapshot.entries.map { it.name })
    }

    @Test
    fun `clearing a source drops its file and its in-memory copy`() {
        val cache = OnlineBrowseCache(dir)
        cache.put(9L, "/", OnlineBrowseCache.Snapshot(1L, listOf(entry("x.jpg"))))
        val file = awaitFile(9L)
        assertTrue(file.isFile)
        cache.clear(9L)
        // clear 也是异步删文件
        val deadline = System.currentTimeMillis() + 3_000
        while (file.exists() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("清缓存后文件应被删除", !file.exists())
        assertNull(cache.get(9L, "/"))
    }

    @Test
    fun `cache keeps at most the configured number of directories`() {
        val cache = OnlineBrowseCache(dir)
        // 写 170 个目录（上限 160）
        for (i in 0 until 170) {
            cache.put(
                3L, "/d$i/",
                OnlineBrowseCache.Snapshot(i.toLong(), listOf(entry("f$i.jpg"))),
            )
        }
        awaitFile(3L)
        // 再等一会儿，保证最后一次写落盘
        Thread.sleep(300)
        val restored = OnlineBrowseCache(dir).snapshots(3L)
        assertTrue("目录数应被裁剪到上限内，实际 ${restored.size}", restored.size <= 160)
        // 最新的那些必须还在（最久没更新的先淘汰）
        assertNotNull("/d169/ 应保留", restored["/d169/"])
        assertNull("/d0/ 应被淘汰", restored["/d0/"])
    }
}
