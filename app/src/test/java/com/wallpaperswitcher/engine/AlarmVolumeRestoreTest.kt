package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「上一版把闹钟音量抬到最大」的收尾判定。
 *
 * 用户报过闹钟音量一直停在最大：老版本开启独立音量时抬到 max、关闭时还原，但进程被杀
 * 就还原不了。这里钉住两件事：什么时候值得提示、恢复到哪一档。
 */
class AlarmVolumeRestoreTest {

    @Test
    fun `only a real max is reported as stuck`() {
        assertTrue(AlarmVolumeRestore.looksStuckAtMax(16, 16))
        assertFalse(AlarmVolumeRestore.looksStuckAtMax(15, 16))
        assertFalse(AlarmVolumeRestore.looksStuckAtMax(0, 16))
    }

    @Test
    fun `single step devices are never reported`() {
        // max <= 1 时"最大"和"最小"是同一档，提示只会误导。
        assertFalse(AlarmVolumeRestore.looksStuckAtMax(1, 1))
        assertFalse(AlarmVolumeRestore.looksStuckAtMax(0, 1))
    }

    @Test
    fun `restore target is five eighths of max`() {
        assertEquals(10, AlarmVolumeRestore.targetFor(16))
        assertEquals(9, AlarmVolumeRestore.targetFor(15))
        assertEquals(8, AlarmVolumeRestore.targetFor(13))
    }

    @Test
    fun `restore target stays inside the volume range`() {
        assertEquals(1, AlarmVolumeRestore.targetFor(1))
        assertEquals(1, AlarmVolumeRestore.targetFor(0))
        for (max in 2..40) {
            val t = AlarmVolumeRestore.targetFor(max)
            assertTrue("max=$max target=$t", t in 1..max)
            assertTrue("max=$max target=$t 必须低于最大档", t < max)
        }
    }
}
