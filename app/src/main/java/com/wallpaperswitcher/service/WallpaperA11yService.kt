package com.wallpaperswitcher.service

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.wallpaperswitcher.engine.AppForegroundTracker
import com.wallpaperswitcher.util.AppLog

/**
 * 把"当前哪个应用在活动"告诉 [AppForegroundTracker]。
 *
 * 为什么**不能只靠事件**：实测这台机器上「回到桌面」**不产生**有意义的
 * `TYPE_WINDOW_STATE_CHANGED`（桌面窗口一直存在，只是重新获得焦点），于是
 * 缓存会停在上一个应用，桌面被判成"不在桌面"，按钮刚出现又收起。Scene /
 * HyperIsland / KernelSU 这类系统级/透明工具的事件也不全。
 *
 * 所以这里改成**主动轮询**：每 [POLL_MS] 读一次 `windows` 里活动窗口的包名。
 * `windows` 不依赖任何事件，桌面、系统工具、Flutter 界面都一视同仁。
 * 只取 `packageName`，不读窗口内容；配置里仍需声明
 * `flagRetrieveInteractiveWindows`（系统要求）。
 */
class WallpaperA11yService : AccessibilityService() {

    companion object {
        private const val TAG = "WallpaperA11y"
        private const val POLL_MS = 300L

        /**
         * 事件触发的"补一拍"最小间隔。
         *
         * 事件**只当提示**用（见 [onAccessibilityEvent]）：滚动、打字这类
         * 事件风暴里每个事件都去 `getRoot()` 就是纯 IPC 浪费，限一下频率。
         */
        private const val EVENT_POLL_GAP_MS = 120L
    }

    private val handler = Handler(Looper.getMainLooper())

    private val pollLock = Any()
    private var pollScheduled = false

    @Volatile
    private var lastPollAtMs = 0L

    private val pollActiveWindow = object : Runnable {
        override fun run() {
            synchronized(pollLock) { pollScheduled = false }
            lastPollAtMs = SystemClock.elapsedRealtime()
            try {
                val pkg = readActivePackage()
                if (!pkg.isNullOrBlank()) AppForegroundTracker.onForegroundPackage(pkg)
            } catch (_: Throwable) {
                // 窗口列表偶尔会抛（窗口正在销毁）：忽略，下一拍再试。
            }
            schedule(POLL_MS)
        }
    }

    /**
     * 读"当前活动窗口"的包名。
     *
     * 三点都踩过：
     *  - **只认默认屏**：虚拟屏（投屏 / Eta 灵屏）上的应用不该影响主屏桌面上的
     *    悬浮按钮，否则主屏明明在桌面，按钮也被收起；
     *  - **优先有焦点的窗口**：输入法、系统悬浮层（搜狗输入法实测会被标成
     *    isActive）会抢走 isActive，但它们不持有焦点，按 isActive 优先时
     *    桌面上弹输入法按钮就消失一下；
     *  - **取不到就换下一个窗口**：旧实现只试首选窗口，一失败就整拍放弃，
     *    缓存停在旧值 —— 判定于是跟着错，直到下一次成功的窗口读取（可能很久）。
     */
    private fun readActivePackage(): String? {
        val all = windows ?: return null
        if (all.isEmpty()) return null
        val own = ArrayList<AccessibilityWindowInfo>(all.size)
        for (w in all) {
            // getDisplayId 是 API 30 才有的（minSdk 26）。30 之前无障碍窗口
            // 本身就只在默认屏上，直接收下即可 —— 不加这个版本判断，
            // CI 的 lintDebug 会以 NewApi 直接 fail 掉构建。
            val onDefaultDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                w.displayId == Display.DEFAULT_DISPLAY
            } else {
                true
            }
            if (onDefaultDisplay) own.add(w)
        }
        if (own.isEmpty()) return null
        val ordered = ArrayList<AccessibilityWindowInfo>(own.size * 3)
        for (w in own) if (w.isFocused) ordered.add(w)
        for (w in own) if (w.isActive && !w.isFocused) ordered.add(w)
        for (w in own) if (!w.isActive && !w.isFocused) ordered.add(w)
        for (w in ordered) {
            val pkg = try {
                w.root?.packageName?.toString()
            } catch (_: Throwable) {
                null
            }
            if (!pkg.isNullOrBlank()) return pkg
        }
        return null
    }

    private fun schedule(delayMs: Long) {
        synchronized(pollLock) {
            if (pollScheduled) return
            pollScheduled = true
            handler.postDelayed(pollActiveWindow, delayMs)
        }
    }

    /** 立刻补一拍（不等下一个 [POLL_MS] 周期），受 [EVENT_POLL_GAP_MS] 限流。 */
    private fun pollNow() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPollAtMs < EVENT_POLL_GAP_MS) return
        synchronized(pollLock) {
            if (pollScheduled) handler.removeCallbacks(pollActiveWindow)
            pollScheduled = true
            handler.post(pollActiveWindow)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppForegroundTracker.setServiceEnabled(true)
        AppLog.d(TAG, "accessibility service connected (active-window polling)")
        lastPollAtMs = 0L
        pollNow()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // **不要**把 event.packageName 当"前台包"写进缓存。
        // 输入法、Toast、通知栏、我们自己的悬浮窗都会发窗口状态事件；实测
        // 前台是 com.android.settings 时缓存被写成了 com.wallpaperswitcher，
        // 按钮按错误的包名显示/隐藏（用户报告"开了无障碍也不跟随桌面"）。
        // 事件在这里只有一条用途：催一次"立刻重读活动窗口"。
        if (event == null) return
        pollNow()
    }

    override fun onInterrupt() {
        // 没有长任务需要打断。
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopPolling()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopPolling()
        super.onDestroy()
    }

    private fun stopPolling() {
        synchronized(pollLock) {
            handler.removeCallbacks(pollActiveWindow)
            pollScheduled = false
        }
        AppForegroundTracker.setServiceEnabled(false)
        AppLog.d(TAG, "accessibility service stopped")
    }
}
