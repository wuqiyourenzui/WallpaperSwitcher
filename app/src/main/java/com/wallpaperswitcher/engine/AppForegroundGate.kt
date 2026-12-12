package com.wallpaperswitcher.engine

/**
 * "本应用 UI 刚才是前台"的**带时限**闸门（纯逻辑，单测见 AppForegroundGateTest）。
 *
 * 为什么不能用一个布尔值：悬浮按钮的显隐依赖"应用在前台就别显示"这个闸门，
 * 而闸门的**解除**是靠 `MainActivity.onPause → setAppForeground(false)` 驱动的。
 * 真机上下面两种情况都会让那次解除**没有落到真正在跑的那个引擎实例上**：
 *  - 引擎被重建（换壁纸/预览引擎/进程回收），`activeEngine` 还指着旧实例；
 *  - 用户直接把任务从最近任务里划掉，Activity 没走 onPause。
 * 结果：闸门永远关着 → **回到桌面按钮再也不出现**；而"进一次 App 再退出"恰好
 * 会重新走一遍真引擎的 onPause，于是又出现了（用户报告的就是这个现象）。
 *
 * 修法：闸门只在**一小段时间**内有效（只是覆盖"打开/退出应用"那一两秒的过渡，
 * 期间 UsageStats 还没更新）。超过时限自动失效，任何残留状态都会自愈。
 */
internal object AppForegroundGate {

    /** 闸门有效期：足够覆盖打开/退出动画 + UsageStats 更新，又不会卡住按钮。 */
    const val WINDOW_MS = 4_000L

    @Volatile
    private var untilMs = 0L

    /** 记录一次前后台切换。[nowMs] 用 `SystemClock.elapsedRealtime()`。 */
    fun mark(foreground: Boolean, nowMs: Long) {
        untilMs = if (foreground) nowMs + WINDOW_MS else 0L
    }

    /** 闸门此刻是否有效（= 应该"因为应用在前台"而隐藏按钮）。 */
    fun isActive(nowMs: Long): Boolean = untilMs > 0L && nowMs < untilMs
}
