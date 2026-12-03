package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「网盘下载位置」并进统一「下载目录」的迁移决策。
 *
 * 真机上踩过的点：迁移逻辑原本写在读路径里（load() 读到旧值再写回新键），
 * 结果设置页一次界面往返就把新键写回了空串 —— 用户的目录白挑。现在决策是纯函数，
 * 只在启动时跑一次，这里把四种输入钉住。
 */
class DownloadDirMergeTest {

    private val shared = "content://com.android.externalstorage.documents/tree/primary%3APictures"
    private val legacy = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FTestDir"

    @Test
    fun `legacy only is adopted`() {
        assertEquals(legacy, RssDownloadDir.mergeLegacyValue(null, legacy))
        assertEquals(legacy, RssDownloadDir.mergeLegacyValue("", legacy))
        // 空白也算「没设置过」——存过的空串不该挡住迁移。
        assertEquals(legacy, RssDownloadDir.mergeLegacyValue("   ", legacy))
    }

    @Test
    fun `existing shared value wins`() {
        assertNull(RssDownloadDir.mergeLegacyValue(shared, legacy))
    }

    @Test
    fun `nothing set stays nothing`() {
        assertNull(RssDownloadDir.mergeLegacyValue(null, null))
        assertNull(RssDownloadDir.mergeLegacyValue("", ""))
        assertNull(RssDownloadDir.mergeLegacyValue(shared, null))
    }

    @Test
    fun `webdav and subscriptions share one key`() {
        // 合并后两个入口指向同一个键：改一处就等于改两处。
        assertEquals(RssDownloadDir.KEY, com.wallpaperswitcher.engine.OnlineDownloadDir.KEY)
    }
}
