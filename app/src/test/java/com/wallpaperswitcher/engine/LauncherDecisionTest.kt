package com.wallpaperswitcher.engine

import com.wallpaperswitcher.engine.LauncherDecision.Action
import com.wallpaperswitcher.engine.LauncherDecision.State
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 悬浮按钮显隐决策。钉住三件真机上踩过的事：
 *  - 没有"使用情况访问"权限时，按钮不能就再也不出现（退回壁纸可见性）；
 *  - 光靠壁纸可见性不能一抖就闪掉（滞回）；
 *  - 本应用在前台 / 熄屏 → 立刻收起。
 */
class LauncherDecisionTest {

    private val launcher = "com.miui.home"

    private fun decide(
        appForeground: Boolean = false,
        screenOn: Boolean = true,
        topPackage: String? = launcher,
        wallpaperVisible: Boolean = true,
        shown: Boolean = false,
        state: State = State(),
    ) = LauncherDecision.decide(
        appForeground = appForeground,
        screenOn = screenOn,
        topPackage = topPackage,
        launcherPackage = launcher,
        wallpaperVisible = wallpaperVisible,
        shown = shown,
        state = state,
    )

    @Test
    fun `launcher on top shows the button`() {
        assertEquals(Action.SHOW, decide().first)
    }

    @Test
    fun `another app on top hides it`() {
        assertEquals(Action.HIDE, decide(topPackage = "com.tencent.mm").first)
    }

    @Test
    fun `our own ui in front hides it at once`() {
        assertEquals(Action.HIDE, decide(appForeground = true).first)
    }

    @Test
    fun `screen off hides it`() {
        assertEquals(Action.HIDE, decide(screenOn = false).first)
    }

    @Test
    fun `without usage stats it falls back to wallpaper visibility`() {
        // 第一次可见还不够（防抖），第二次才显示。
        val first = decide(topPackage = null, shown = false)
        assertEquals(Action.HIDE, first.first)
        val second = LauncherDecision.decide(
            appForeground = false, screenOn = true, topPackage = null,
            launcherPackage = launcher, wallpaperVisible = true,
            shown = false, state = first.second,
        )
        assertEquals(Action.SHOW, second.first)
    }

    @Test
    fun `a single invisible tick does not make the button flicker`() {
        // 已经显示，visibility 抖了一下 false：仍然显示（需要连续 3 次才收起）。
        val r = decide(topPackage = null, wallpaperVisible = false, shown = true)
        assertEquals(Action.SHOW, r.first)
    }

    @Test
    fun `three invisible ticks in a row hide it`() {
        var state = State()
        var action = Action.SHOW
        repeat(LauncherDecision.HIDE_AFTER_HIDDEN_TICKS) {
            val r = LauncherDecision.decide(
                appForeground = false, screenOn = true, topPackage = null,
                launcherPackage = launcher, wallpaperVisible = false,
                shown = true, state = state,
            )
            state = r.second
            action = r.first
        }
        assertEquals(Action.HIDE, action)
    }

    @Test
    fun `usage stats wins over a flickering visibility`() {
        // 有权限时完全不看 visibility：launcher 在最前面就显示。
        assertEquals(Action.SHOW, decide(topPackage = launcher, wallpaperVisible = false).first)
        assertEquals(Action.HIDE, decide(topPackage = "com.miui.gallery", wallpaperVisible = true).first)
    }

    @Test
    fun `keyguard keeps the button hidden even on the desktop`() {
        val (action, _) = LauncherDecision.decide(
            appForeground = false, screenOn = true,
            topPackage = "com.miui.home", launcherPackage = "com.miui.home",
            wallpaperVisible = true, shown = true,
            state = LauncherDecision.State(), keyguardShowing = true,
        )
        assertEquals(LauncherDecision.Action.HIDE, action)
    }

    @Test
    fun `unlock falls back to the visibility hysteresis`() {
        // 解锁后 UsageStats 报的是 null（systemui 已被当成"未知"）：
        // 不能立刻判定"不在桌面"，要靠可见性滞回在 2 拍内把按钮显示回来。
        var state = LauncherDecision.State()
        var action = LauncherDecision.Action.HIDE
        repeat(LauncherDecision.SHOW_AFTER_VISIBLE_TICKS) {
            val r = LauncherDecision.decide(
                appForeground = false, screenOn = true,
                topPackage = null, launcherPackage = "com.miui.home",
                wallpaperVisible = true, shown = action == LauncherDecision.Action.SHOW,
                state = state, keyguardShowing = false,
            )
            action = r.first
            state = r.second
        }
        assertEquals(LauncherDecision.Action.SHOW, action)
    }

    @Test
    fun `unlock trust window shows the button immediately`() {
        // 解锁后 UsageStats 还是旧值（systemui → null），缓存也可能过期：
        // 信任窗口内必须直接显示，不能等滞回。
        val (action, _) = LauncherDecision.decide(
            appForeground = false, screenOn = true,
            topPackage = null, launcherPackage = "com.miui.home",
            wallpaperVisible = false, shown = false,
            state = LauncherDecision.State(), keyguardShowing = false,
            desktopTrusted = true,
        )
        assertEquals(LauncherDecision.Action.SHOW, action)
    }

    @Test
    fun `trust window still respects keyguard and our own app`() {
        val (locked, _) = LauncherDecision.decide(
            appForeground = false, screenOn = true,
            topPackage = null, launcherPackage = "com.miui.home",
            wallpaperVisible = true, shown = false,
            state = LauncherDecision.State(), keyguardShowing = true,
            desktopTrusted = true,
        )
        assertEquals(LauncherDecision.Action.HIDE, locked)

        val (ownApp, _) = LauncherDecision.decide(
            appForeground = true, screenOn = true,
            topPackage = null, launcherPackage = "com.miui.home",
            wallpaperVisible = true, shown = false,
            state = LauncherDecision.State(), keyguardShowing = false,
            desktopTrusted = true,
        )
        assertEquals(LauncherDecision.Action.HIDE, ownApp)
    }
}
