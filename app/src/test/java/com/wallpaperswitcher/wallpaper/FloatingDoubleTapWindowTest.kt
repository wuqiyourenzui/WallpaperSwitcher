package com.wallpaperswitcher.wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬钮双击窗口：**只按 250ms 判双击**。
 *
 * 曾经有一条 800ms 的"补救窗口"（第一下已经切走后，800ms 内的第二下也算双击的
 * 第二下，用来补偿手慢的双击）。代价是「连续快速单击想连切两张」会被吞成一次
 * **退回上一张**（用户报告），所以它被删掉了。这两个断言把窗口钉死。
 */
class FloatingDoubleTapWindowTest {

    @Test
    fun `double tap window is short enough for rapid single taps`() {
        assertEquals(250L, FloatingSwitchButton.DOUBLE_TAP_MS)
        assertTrue(
            "窗口必须明显短于 300ms（Android 默认双击超时），否则连点会被吞",
            FloatingSwitchButton.DOUBLE_TAP_MS < 300L,
        )
    }
}
