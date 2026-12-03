package com.wallpaperswitcher.engine

/**
 * 悬浮按钮"现在该不该显示"的纯决策（带滞回），从 [com.wallpaperswitcher.wallpaper.FloatingButtonController]
 * 里抽出来单独测。
 *
 * 为什么需要它：之前判据只有"UsageStats 里最前面那个包是不是桌面"。
 * 一旦**使用情况访问权限**没给（重装/系统更新后 MIUI 会收回），
 * `topForegroundPackage()` 永远返回 null → 判定"不在桌面" → 按钮在桌面上再也不出现。
 * （而引擎里明明还有"壁纸是否可见"这个信号可用。）
 *
 * 规则（优先级从上到下）：
 *  1. 熄屏、或本应用 UI 在前台 → 收起（硬条件，立刻生效）；
 *  2. 有 UsageStats 数据：最前面是桌面 → 显示，否则 → 收起；
 *  3. 没有 UsageStats 数据：退回"壁纸是否可见"这个旧信号，并加滞回 ——
 *     连续 [SHOW_AFTER_VISIBLE_TICKS] 次可见才显示，
 *     已经显示时连续 [HIDE_AFTER_HIDDEN_TICKS] 次不可见才收起。
 *     这台 ROM 的 visibility 会抖（桌面静止时也会短暂报 false），
 *     滞回保证"不会点一下就在桌面上闪掉"。
 */
internal object LauncherDecision {

    enum class Action { SHOW, HIDE }

    /** 没有 UsageStats 时：连续多少次"壁纸可见"才显示。 */
    const val SHOW_AFTER_VISIBLE_TICKS = 2

    /** 已经显示时：连续多少次"壁纸不可见"才收起。 */
    const val HIDE_AFTER_HIDDEN_TICKS = 3

    /** 跨 tick 的滞回计数。 */
    data class State(
        val visibleStreak: Int = 0,
        val hiddenStreak: Int = 0,
    )

    /**
     * @param appForeground 本应用 UI 是否在前台（Activity 生命周期给的最权威信号）
     * @param screenOn 屏幕是否亮着
     * @param topPackage UsageStats 里最前面的包；null = 没权限 / 查不到
     * @param launcherPackage 桌面包名；null = 解析失败
     * @param wallpaperVisible 引擎报告的"壁纸是否可见"（可能抖动）
     * @param shown 按钮当前是否显示
     * @param keyguardShowing 锁屏是否还在（解锁后才会变成 false）
     * @param desktopTrusted 刚解锁/刚亮屏的信任窗口：此时 UsageStats 往往还没
     *        产生 launcher 的前台事件，但这**几乎一定**是桌面（否则解锁后不会
     *        看到壁纸），所以直接显示，不等滞回。窗口很短（见控制器），
     *        真正的"另一个 App 在前台"会被下一拍的 topPackage 纠正。
     */
    fun decide(
        appForeground: Boolean,
        screenOn: Boolean,
        topPackage: String?,
        launcherPackage: String?,
        wallpaperVisible: Boolean,
        shown: Boolean,
        state: State,
        keyguardShowing: Boolean = false,
        desktopTrusted: Boolean = false,
    ): Pair<Action, State> {
        // 1) 硬条件：熄屏、锁屏未解、本应用在前台 —— 都不该显示
        if (!screenOn || appForeground || keyguardShowing) return Action.HIDE to State()

        // 2) 有明确的前台包名（无障碍 / UsageStats）：以它为准，**优先于信任窗口**。
        //
        //    以前这条排在"刚解锁/刚亮屏的信任窗口"后面，于是出现：壁纸可见的一瞬间
        //    信任窗口先给 SHOW，1.2 秒后窗口过期再按包名 HIDE —— 按钮在桌面上
        //    "先出现、过一会儿自己消失"（用户报告）。包名是明确结论，不该被
        //    一个按时间推测的窗口推翻。
        if (topPackage != null) {
            val onDesktop = launcherPackage != null && topPackage == launcherPackage
            return (if (onDesktop) Action.SHOW else Action.HIDE) to State()
        }

        // 3) 没有包名（刚解锁、无障碍与 UsageStats 都读不到）：才用信任窗口，
        //    这是"解锁后按钮回来"的关键路径。
        if (desktopTrusted) return Action.SHOW to State()

        // 4) 还是没有数据：退回壁纸可见性 + 滞回
        val visible = state.visibleStreak + if (wallpaperVisible) 1 else 0
        val hidden = state.hiddenStreak + if (wallpaperVisible) 0 else 1
        val next = State(
            visibleStreak = if (wallpaperVisible) visible else 0,
            hiddenStreak = if (wallpaperVisible) 0 else hidden,
        )
        val action = when {
            !shown && next.visibleStreak >= SHOW_AFTER_VISIBLE_TICKS -> Action.SHOW
            shown && next.hiddenStreak >= HIDE_AFTER_HIDDEN_TICKS -> Action.HIDE
            shown -> Action.SHOW
            else -> Action.HIDE
        }
        return action to next
    }
}
