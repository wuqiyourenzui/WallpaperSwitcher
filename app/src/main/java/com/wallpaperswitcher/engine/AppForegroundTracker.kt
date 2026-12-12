package com.wallpaperswitcher.engine

import android.os.SystemClock

/**
 * "当前前台是哪个包"的**无障碍通道**（参见 [com.wallpaperswitcher.service.WallpaperA11yService]）。
 *
 * 为什么需要它：悬浮按钮只该在桌面显示。现在的判据是 UsageStats，但 Scene /
 * HyperIsland / KernelSU 这类**透明或系统级工具**根本进不了 UsageStats：
 * `queryEvents` 读不到它们的切前台事件，`lastTimeUsed` 也不刷新 —— 两个信号
 * 都返回 launcher，于是判定"在桌面"，按钮盖在它们上面不消失（实测复现）。
 *
 * 无障碍的 `windows`（每 300ms 主动轮询活动窗口）由系统维护，跟应用是不是
 * 系统级、界面是不是透明无关。这里只缓存包名，不读窗口内容。
 *
 * **包名的唯一来源是轮询**：`onAccessibilityEvent` 的事件包名**不能**当结论写进
 * 缓存 —— 输入法、Toast、通知栏、还有我们自己的悬浮窗都会发窗口状态事件，
 * 实测前台是 `com.android.settings` 时缓存被写成了 `com.wallpaperswitcher`，
 * 按钮随之按错误的包名判定。
 */
internal object AppForegroundTracker {

    /**
     * 缓存的新鲜度上限（毫秒）。
     *
     * 服务里每 300ms 主动轮询一次活动窗口，**桌面静止不动时也在刷新**，所以
     * 超过这个时长还没刷新就说明轮询真的停了（服务被冻结 / 断了 / MIUI 掐了
     * 无障碍连接）；此时必须让调用方退回 UsageStats，而不是一直拿旧包名判断。
     *
     * 旧实现给的是 30 分钟，注释理由是"事件驱动时静止不派发事件" —— 那条
     * 理由只对事件驱动的实现成立，对现在的主动轮询不成立：错误的缓存值
     * 可以滞留半小时，按钮就会一直按错的结论显示/隐藏（用户报告"开了无障碍
     * 也不跟随桌面"）。
     */
    const val FRESH_MS = 1_200L

    /** 无障碍服务是否连着（由 Service 自己在 onServiceConnected/onDestroy 维护）。 */
    @Volatile
    private var serviceEnabled = false

    @Volatile
    private var lastPackage: String? = null

    @Volatile
    private var lastAtMs = 0L

    fun setServiceEnabled(enabled: Boolean) {
        serviceEnabled = enabled
        if (!enabled) {
            lastPackage = null
            lastAtMs = 0L
        }
    }

    fun isServiceEnabled(): Boolean = serviceEnabled

    /**
     * 无障碍服务成功读到一次活动窗口包名时调用。
     *
     * @param nowMs 用 `SystemClock.elapsedRealtime()`；参数化是为了单测能控制时间
     */
    fun onForegroundPackage(pkg: String?, nowMs: Long = SystemClock.elapsedRealtime()) {
        val value = pkg?.trim().orEmpty()
        if (value.isEmpty()) return
        lastPackage = value
        lastAtMs = nowMs
    }

    /**
     * 最近一次成功读到包名距现在多久；从未读到（或服务没开）返回 [Long.MAX_VALUE]。
     *
     * 只用于诊断日志：判定"这个结论可不可信"由 [foregroundPackage] 的
     * [FRESH_MS] 把关。
     */
    fun ageMs(nowMs: Long = SystemClock.elapsedRealtime()): Long {
        if (lastPackage == null) return Long.MAX_VALUE
        return (nowMs - lastAtMs).coerceAtLeast(0L)
    }

    /**
     * 最近看到的前台包名；服务没开过、已断开、或轮询超过 [maxAgeMs] 没刷新时
     * 返回 null（调用方退回 UsageStats）。
     *
     * @param maxAgeMs 新鲜度上限，默认 [FRESH_MS]
     */
    fun foregroundPackage(
        nowMs: Long = SystemClock.elapsedRealtime(),
        maxAgeMs: Long = FRESH_MS,
    ): String? {
        if (!serviceEnabled) return null
        val pkg = lastPackage ?: return null
        if (nowMs - lastAtMs > maxAgeMs) return null
        return pkg
    }
}
