package com.wallpaperswitcher.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬浮按钮的"应用在前台"闸门必须**会过期**。
 *
 * 曾经的实现是本地布尔闩锁：只有 `onAppForeground(false)` 能解除。真机上那次
 * 回调可能落到一个已被重建的引擎实例上（或 Activity 被划掉不走 onPause），
 * 于是闸门永远关着 ——「回到桌面按钮不出现，进一次 App 再退出才出现」。
 */
class AppForegroundGateTest {

    @Test
    fun `gate is active right after the app opens`() {
        AppForegroundGate.mark(foreground = true, nowMs = 1_000L)
        assertTrue(AppForegroundGate.isActive(1_001L))
        assertTrue(AppForegroundGate.isActive(1_000L + AppForegroundGate.WINDOW_MS - 1))
    }

    @Test
    fun `gate expires on its own`() {
        AppForegroundGate.mark(foreground = true, nowMs = 5_000L)
        assertFalse(AppForegroundGate.isActive(5_000L + AppForegroundGate.WINDOW_MS))
        assertFalse(AppForegroundGate.isActive(5_000L + AppForegroundGate.WINDOW_MS + 60_000L))
    }

    @Test
    fun `leaving the app closes the gate immediately`() {
        AppForegroundGate.mark(foreground = true, nowMs = 9_000L)
        AppForegroundGate.mark(foreground = false, nowMs = 9_200L)
        assertFalse(AppForegroundGate.isActive(9_201L))
    }
}
