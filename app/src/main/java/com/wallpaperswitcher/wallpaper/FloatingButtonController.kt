package com.wallpaperswitcher.wallpaper

import android.content.Context
import android.os.Handler
import com.wallpaperswitcher.data.SettingsKeys
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Launcher-independent floating double-tap button, split out of
 * `LiveWallpaperService` verbatim.
 *
 * Owns the single overlay window ([FloatingSwitchButton]) and the debounced
 * hide. WindowManager calls must run on the main thread, so the settings read
 * happens off-main and the window ops are posted to the main handler. The
 * engine-side state (visibility, app foreground, whether this is the preview
 * engine) arrives through [Host].
 */
internal class FloatingButtonController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val mainHandler: Handler,
    private val host: Host,
) {

    internal interface Host {
        fun isPreview(): Boolean
        fun engineDestroyed(): Boolean
        fun wallpaperVisible(): Boolean
        fun appInForeground(): Boolean
        /** The engine's `noteFloatingWindowChange` (power-save coalescing). */
        fun onWindowChanged()

        /**
         * 窗口变化发生在**桌面侧**（把按钮显示到桌面上）。
         *
         * 电源策略只在"我们的 overlay 刚在桌面上动过"时，才把随后的"壁纸被遮挡"
         * 当成自家窗口造成的抖动合并掉。离开桌面时按钮是**隐藏**，那种变化不能
         * 算桌面侧 —— 否则"点其他应用"会被误判成抖动，暂停被延迟 600ms，
         * 声音就会晚停（用户报告）。
         */
        fun onDesktopSideWindowChange() = Unit

        suspend fun buttonEnabled(): Boolean
        suspend fun canDrawOverlays(): Boolean
        suspend fun colorHex(): String
        suspend fun alphaValue(): Long
        suspend fun buttonText(): String
        suspend fun buttonImageUri(): String

        /** 悬浮按钮大小（触摸区 dp）。 */
        suspend fun buttonSizeDp(): Int
    }

    /**
     * Delay before the floating button is actually removed when the wallpaper
     * stops being visible. Visibility flips back within a few tens of
     * milliseconds during app switches / picker transitions, and every flip
     * used to removeView + addView the overlay twice. A settle removes that
     * churn; showing is still immediate.
     */
    private val hideSettleMs = 150L

    /** 看门狗间隔（亮屏）。 */
    /**
     * 看门狗轮询间隔（自适应）。
     *
     * 按钮**正在显示**时用快间隔：用户随时可能切走，越早收起越好；
     * 已经**隐藏**时也要尽快发现"回到桌面了" —— 以前慢间隔是 1.5s，
     * 快速切应用时回桌面要等一两拍按钮才回来（用户报告"不跟着桌面出现"）。
     * 每次判定只是读一次无障碍缓存 + 一次 UsageStats 增量查询，800ms 足够省。
     */
    private val LAUNCHER_WATCH_FAST_MS = 500L
    private val LAUNCHER_WATCH_SLOW_MS = 800L

    /** 回桌面后延迟这么久再显示：UsageStats 在切换瞬间会抖，立即显示会闪。 */
    private val SHOW_SETTLE_MS = 250L

    /** 熄屏时的看门狗间隔（只查电源状态，不查 UsageStats）。 */
    private val LAUNCHER_WATCH_SLEEP_MS = 3000L

    private var floatingButton: FloatingSwitchButton? = null

    /** 最近一次读到的外观（颜色 / 透明度 / 文字 / 图片 / 尺寸）。 */
    private data class Appearance(
        val colorArgb: Int,
        val opacity: Int,
        val text: String,
        val imageUri: String,
        val sizeDp: Int,
    )

    /**
     * 外观缓存：**所有"要显示"的路径都要先把它写进按钮**。
     *
     * 为什么需要：按钮是进程级单例，构造时用的是写死的默认值（蓝色圆 + 默认文字 +
     * 48dp + 无图片）。以前只有 [update] 走到"在桌面"那个分支才会把设置写进去，
     * 而"回到桌面"最快的路径是引擎的可见性回调（[onWallpaperVisible]）和看门狗，
     * 它们直接 [FloatingSwitchButton.showOnDesktop] —— 于是用户看到设置了图片和尺寸
     * 却显示成默认样式，进一次 App（触发 [applyAppearance]）才恢复。
     */
    @Volatile
    private var cachedAppearance: Appearance? = null

    init {
        // 进程刚起（开机、壁纸被系统重建、预览引擎）就先读一次设置，
        // 别等 update() 走到某个分支。
        scope.launch {
            cachedAppearance = readAppearance()
            // 极端时序：第一次显示发生在读完之前 → 按钮已是默认样式，
            // 之后再没人写它。这里补一次（setter 幂等，值没变几乎零开销）。
            mainHandler.post { floatingButton?.let { applyCachedAppearance(it) } }
        }
    }

    /** 从设置里读一份外观；单字段失败只影响该字段（沿用原来的兜底值）。 */
    private suspend fun readAppearance(): Appearance {
        val colorArgb = try {
            FloatingSwitchButton.parseColor(host.colorHex())
        } catch (_: Throwable) {
            FloatingSwitchButton.DEFAULT_COLOR
        }
        val opacity = try {
            host.alphaValue().toInt()
                .coerceIn(SettingsKeys.FLOATING_BUTTON_ALPHA_MIN, 100)
        } catch (_: Throwable) {
            SettingsKeys.FLOATING_BUTTON_ALPHA_DEFAULT
        }
        val text = try {
            host.buttonText()
        } catch (_: Throwable) {
            SettingsKeys.FLOATING_BUTTON_TEXT_DEFAULT
        }
        val image = try {
            host.buttonImageUri()
        } catch (_: Throwable) {
            ""
        }
        val size = try {
            host.buttonSizeDp().coerceIn(
                SettingsKeys.FLOATING_BUTTON_SIZE_MIN,
                SettingsKeys.FLOATING_BUTTON_SIZE_MAX,
            )
        } catch (_: Throwable) {
            SettingsKeys.FLOATING_BUTTON_SIZE_DEFAULT
        }
        return Appearance(colorArgb, opacity, text, image, size)
    }

    /**
     * 显示前确保按钮带的是用户设置的外观。
     *
     * 缓存为空（进程刚起、init 的读还没回来）时**补读一次**再应用：
     * 否则首次显示会停留在构造时的默认样式，而下一个事件可能要等到用户进一次 App。
     */
    private fun ensureAppearance(button: FloatingSwitchButton) {
        if (cachedAppearance != null) {
            applyCachedAppearance(button)
            return
        }
        scope.launch {
            val a = readAppearance()
            cachedAppearance = a
            mainHandler.post { applyCachedAppearance(button) }
        }
    }

    /** 把缓存的外观写进按钮（幂等：三个 setter 值没变就直接返回）。 */
    private fun applyCachedAppearance(button: FloatingSwitchButton) {
        val a = cachedAppearance ?: return
        button.setSizeDp(a.sizeDp)
        button.setAppearance(a.colorArgb, a.opacity)
        button.setContent(a.text, a.imageUri)
    }
    /** Pending debounced hide of the floating button (see [hideSettleMs]). */
    private var floatingButtonHideRunnable: Runnable? = null
    // Serialize floating-button state updates (DB read is async, so two
    // overlapping calls could apply stale state in the wrong order).
    private val floatingButtonUpdateLock = AtomicBoolean(false)
    // An update that arrived while [floatingButtonUpdateLock] was busy.
    // Without this, a fast "hidden while covered -> visible again" burst
    // (e.g. quick app switch back to the desktop) could drop the SHOW
    // request and leave the button missing until the next event.
    private val floatingButtonUpdatePending = AtomicBoolean(false)
    /**
     * 应用是否在前台（**带时限**，见 AppForegroundGate）。
     *
     * 以前这是本地布尔闩锁，只由 onAppForeground(false) 解除；一旦那次回调
     * 没落到真正在跑的引擎实例上（引擎重建 / 任务被划掉），按钮就会**永远**
     * 不显示，只有"进一次 App 再退出"才恢复（用户报告的现象）。
     * 现在改成有时限的闸门，超时自愈。
     *
     * 注意：这里只保留**说明**；实际判断在 [appForegroundGateActive]。
     */
    /**
     * "刚解锁/刚亮屏，此刻几乎一定在桌面"的信任窗口截止时间。
     *
     * 为什么需要：UsageStats 在"锁屏 → 解锁"时**不一定**产生 launcher 的前台事件
     * （launcher 本来就处于 resumed 状态，只是被锁屏盖住），所以我们既查不到新事件、
     * 缓存里又是 systemui —— 光靠事件永远判不出"回到桌面了"。
     * 解锁事件 + 亮屏事件给一个 3 秒的信任窗口，直接把按钮显示回来；
     * 若真的是另一个 App 在前台，下一拍的 topPackage 会立刻把它收回去。
     */
    @Volatile private var desktopTrustedUntilMs = 0L

    /** "壁纸刚变可见"的信任窗口截止时间（见 [onWallpaperVisible]）。 */
    @Volatile private var visibleTrustedUntilMs = 0L

    /**
     * **壁纸变可见**时调用（引擎的 onVisibilityChanged(true)）。
     *
     * 这是"回到桌面"最快、最可靠的信号：桌面一露出来，系统立刻把壁纸标成可见
     * （通常 <100ms），而 UsageStats 要晚几百毫秒才更新。所以这里**不等看门狗**
     * （900ms 一拍），直接满足硬条件就显示：
     *  - 亮屏、未锁屏、本应用不在前台 → 立刻 [FloatingSwitchButton.showOnDesktop]；
     *  - 同时清掉 UsageStats 缓存，避免下一拍用旧值把它收回去；
     *  - 开一个 1.2s 的"可见信任窗口"，让下一拍看门狗不要因为旧的 topPackage 收起。
     */
    fun onWallpaperVisible() {
        val now = android.os.SystemClock.elapsedRealtime()
        com.wallpaperswitcher.engine.LauncherForeground.invalidateCache()
        visibleTrustedUntilMs = now + VISIBLE_TRUST_WINDOW_MS
        // 锁屏还没解开时不能显示，但**不能就此放弃** —— 解锁那一刻可见回调
        // 常常比 USER_PRESENT 早到，交给 onScreenUnlocked 的复查循环收尾。
        if (!desktopConditionsMet()) return
        // 壁纸"可见"回调有时比 Activity 的 onStart 早一帧：若此刻桌面并不在最前
        // （例如刚解锁、本应用马上要回到前台），不要抢着显示。
        if (!hasDesktopEvidence()) {
            // 但**不能就此放弃**：从应用切回桌面时这个回调比无障碍轮询（300ms）
            // 和 UsageStats 都早，此刻两路可能都还停在上一个 App。交给短间隔复查，
            // 别等看门狗（那要等一整拍）。
            settleDesktop(0)
            return
        }
        showOnDesktopNow()
    }

    /** 立刻把按钮显示出来（主线程、取消待执行的隐藏）。 */
    private fun showOnDesktopNow() {
        mainHandler.post {
            cancelPendingHide()
            host.onWindowChanged()
            host.onDesktopSideWindowChange()
            val button = floatingButton ?: com.wallpaperswitcher.wallpaper.FloatingSwitchButton
                .obtain(context).also { floatingButton = it }
            // 这条路径（引擎可见性回调）常常是"回到桌面"最先到的事件：
            // 先把外观写进去，否则会闪一下默认样式。
            ensureAppearance(button)
            button.showOnDesktop()
        }
        launcherState = com.wallpaperswitcher.engine.LauncherDecision.State()
    }

    /**
     * 有"确实在桌面"的正面证据：桌面包在最前，或者引擎说壁纸可见。
     *
     * 解锁时序里 `ACTION_USER_PRESENT` 往往比我们 Activity 的 onStart 早几百毫秒，
     * 光看"本应用不在前台"会误判成桌面并闪出按钮。这里要求正面证据，
     * 没有证据（查不到 UsageStats 且壁纸不可见）时**不显示**。
     */
    private fun hasDesktopEvidence(): Boolean {
        val launcherPkg = try {
            com.wallpaperswitcher.engine.LauncherForeground.launcherPackage(context)
        } catch (_: Throwable) {
            null
        }
        // 和 [evaluateDesktop] 用同一份"最前面是哪个包"：无障碍（新鲜时）优先，
        // 退回 UsageStats。以前这里只用 UsageStats，解锁的那几拍它还是旧值，
        // 证据就取不到，按钮要等下一拍看门狗才回来。
        val topPkg = try {
            com.wallpaperswitcher.engine.AppForegroundTracker.foregroundPackage()
                ?: com.wallpaperswitcher.engine.LauncherForeground.topForegroundPackage(context)
        } catch (_: Throwable) {
            null
        }
        // ① 最强证据：UsageStats 说"桌面在最前"。解锁时虽然不一定有新事件，
        //    但**缓存**里的值仍然是锁屏前那个前台包：在桌面锁 → launcher；
        //    在应用里锁 → 本应用。这一条就足以区分两种解锁路径。
        if (launcherPkg != null && topPkg == launcherPkg) return true
        // ② 只有完全查不到 UsageStats（没授权/引擎刚起来）时，才退回"壁纸可见"。
        //    以前无条件把"壁纸可见"当证据 —— 这台 ROM 的可见性会误报，
        //    于是应用内解锁时也判成"在桌面"，悬钮闪一下再被收起（用户报告）。
        if (topPkg == null) {
            return try {
                host.wallpaperVisible()
            } catch (_: Throwable) {
                false
            }
        }
        return false
    }

    /** 亮屏 && 未锁屏 && 本应用不在前台。 */
    private fun desktopConditionsMet(): Boolean {
        if (keyguardShowing()) return false
        if (appForegroundGateActive()) return false
        return try {
            (context.getSystemService(android.content.Context.POWER_SERVICE)
                as? android.os.PowerManager)?.isInteractive != false
        } catch (_: Throwable) {
            true
        }
    }

    /** 解锁 / 亮屏时调用：开一个信任窗口并立刻重判。 */
    fun onScreenUnlocked() {
        desktopTrustedUntilMs =
            android.os.SystemClock.elapsedRealtime() + DESKTOP_TRUST_WINDOW_MS
        // 锁屏期间的旧值不可信，清掉。
        com.wallpaperswitcher.engine.LauncherForeground.invalidateCache()
        launcherState = com.wallpaperswitcher.engine.LauncherDecision.State()
        update()
        settleUnlock(0)
    }

    /**
     * 解锁后的"等锁屏真的解开"复查。
     *
     * `ACTION_USER_PRESENT` 到达时 `KeyguardManager.isKeyguardLocked` 常常还是
     * true（锁屏动画没结束），此时判据 HIDE，而下一次看门狗要 900ms ——
     * 用户看到的就是"解锁后按钮要等一下才出现"。这里每 120ms 复查一次，
     * 条件一满足就**当场**显示，最多复查 10 次（≈1.2s）后交给看门狗。
     */
    private fun settleUnlock(attempt: Int) = settleDesktop(attempt)

    /**
     * 条件一满足就当场显示；最多复查 [UNLOCK_SETTLE_ATTEMPTS] 次（≈1.2s）后交给看门狗。
     *
     * 两条路径共用：解锁（USER_PRESENT 早于锁屏真正解开）和"壁纸刚变可见"
     * （可见回调早于无障碍/UsageStats 的包名更新）。
     */
    private fun settleDesktop(attempt: Int) {
        if (attempt >= UNLOCK_SETTLE_ATTEMPTS) return
        mainHandler.postDelayed({
            if (desktopConditionsMet() && hasDesktopEvidence()) {
                showOnDesktopNow()
            } else {
                settleDesktop(attempt + 1)
            }
        }, UNLOCK_SETTLE_STEP_MS)
    }

    /** 信任窗口长度：足够覆盖解锁动画 + UsageStats 更新，又不至于误显示太久。 */
    private companion object {
        const val DESKTOP_TRUST_WINDOW_MS = 3_000L

        /** 壁纸刚可见后的信任窗口：覆盖 UsageStats 那几百毫秒的延迟。 */
        const val VISIBLE_TRUST_WINDOW_MS = 1_200L

        /** 解锁后复查锁屏状态的间隔/次数（≈1.2s 内一定把按钮找回来）。 */
        const val UNLOCK_SETTLE_STEP_MS = 120L
        const val UNLOCK_SETTLE_ATTEMPTS = 10
    }

    private fun keyguardShowing(): Boolean = try {
        val km = context.getSystemService(android.content.Context.KEYGUARD_SERVICE)
            as? android.app.KeyguardManager
        km?.isKeyguardLocked == true
    } catch (_: Throwable) {
        false
    }

    /**
     * 自己的界面是否在前台。
     *
     * = 进程级"有一 Activity 处于 started"（[LiveWallpaperService.ownUiVisible]，
     * 由 Application 的生命周期回调维护，**不会过期**）
     *   OR 刚打开/刚退出的 4 秒过渡闸门（覆盖 UsageStats 还没更新的那一小段）。
     *
     * 为什么不能只用时限闸门：用户在应用里停留超过 4 秒后闸门过期，此时
     * **锁屏再解锁**会被判成"不在应用里"，悬钮就盖在应用界面上了（用户报告）。
     */
    private fun appForegroundGateActive(): Boolean =
        com.wallpaperswitcher.wallpaper.LiveWallpaperService.ownUiVisible() ||
            com.wallpaperswitcher.engine.AppForegroundGate.isActive(
                android.os.SystemClock.elapsedRealtime(),
            )

    /**
     * 统一的"现在该不该显示悬钮"判定。
     *
     * 以前三处各写一套：[update] 只认 `LauncherForeground.isLauncherForeground`
     * （**必须有使用情况访问权限**，没有就永远 false），看门狗走
     * [com.wallpaperswitcher.engine.LauncherDecision] 的滞回兜底，防抖收尾又只看
     * "壁纸是否可见"。后果：
     *  - 没给权限时 update 收起、看门狗 1.8s 后按"壁纸可见"再显示 → 按钮闪；
     *  - 防抖收尾只要"壁纸可见"就跳过隐藏（这台 ROM 的可见性会报旧值）→ 一次跳过
     *    就再也不会隐藏，按钮留在别人的 App 上。
     *
     * 现在只有这一份判据。**会读 UsageStats（跨进程）**，别在渲染线程上疯狂调。
     */
    /** 上一次的判定结果，仅用于"状态变化时打一行日志"（不刷屏）。 */
    private var lastDecision: Boolean? = null

    /** 一次判定的结果：要不要显示 + 这个结论有多可信。 */
    private data class DesktopVerdict(
        val onDesktop: Boolean,
        /**
         * 无障碍通道给出的是**明确的窗口证据**（有包名、且在新鲜度窗口内）：
         * 这种结论可以直接执行，收起不必再等第二拍。
         */
        val confident: Boolean,
    )

    private fun desktopDecision(): Boolean = evaluateDesktop().onDesktop

    private fun evaluateDesktop(): DesktopVerdict {
        // ① 无障碍通道（最准）：服务每 300ms 主动轮询活动窗口的包名，
        //    Scene / HyperIsland / KernelSU 这类 UsageStats 查不到的工具也能拿到。
        //    缓存过期（服务被冻结/断了/刚起来）时返回 null，自动退回 UsageStats。
        val a11yPkg = com.wallpaperswitcher.engine.AppForegroundTracker.foregroundPackage()
        val a11yAge = com.wallpaperswitcher.engine.AppForegroundTracker.ageMs()
        // ② 退回 UsageStats。
        val usagePkg = try {
            com.wallpaperswitcher.engine.LauncherForeground.topForegroundPackage(context)
        } catch (_: Throwable) {
            null
        }
        val topPkg = a11yPkg ?: usagePkg
        val launcherPkg = try {
            com.wallpaperswitcher.engine.LauncherForeground.launcherPackage(context)
        } catch (_: Throwable) {
            null
        }
        // 注意：**不要再拿 UsageStats 去"纠正"这里的结论**。
        // 之前加过一层兜底（UsageStats 说桌面 + lastTimeUsed 也说桌面 → 认成桌面），
        // 结果 Scene 前台时两路同时误报 launcher，把 Scene 判成桌面，按钮不隐藏
        // （用户报告）。现在无障碍是**主动轮询活动窗口**，桌面/工具应用都能拿到，
        // 不需要这个兜底。
        val effectiveTop = topPkg
        // 判定结果变化时打一行：复现"按钮盖在别的 App 上"或"桌面上消失"
        // 都能直接看出当时每个输入是什么（a11y / usage / 新鲜度分开打，
        // 否则分不清是哪一路给的结论）。
        val keyguard = keyguardShowing()
        val desktopTrusted =
            !keyguard &&
                android.os.SystemClock.elapsedRealtime() <
                maxOf(desktopTrustedUntilMs, visibleTrustedUntilMs) &&
                hasDesktopEvidence()
        val decision = com.wallpaperswitcher.engine.LauncherDecision.decide(
            appForeground = appForegroundGateActive(),
            screenOn = true, // 熄屏在看门狗里已经提前 return 了
            topPackage = effectiveTop,
            launcherPackage = launcherPkg,
            wallpaperVisible = try {
                host.wallpaperVisible()
            } catch (_: Throwable) {
                true
            },
            shown = floatingButton?.isShown == true,
            state = launcherState,
            keyguardShowing = keyguard,
            // 信任窗口也必须**有桌面侧的正面证据**：只按时间判断会漏掉
            // "解锁回应用"这条路径（USER_PRESENT 到达时 Activity 还没 onStart）。
            desktopTrusted = desktopTrusted,
        )
        launcherState = decision.second
        val onDesktop =
            decision.first == com.wallpaperswitcher.engine.LauncherDecision.Action.SHOW
        if (lastDecision != onDesktop) {
            lastDecision = onDesktop
            val a11yAgeText =
                if (a11yAge == Long.MAX_VALUE) "never" else "${a11yAge}ms"
            com.wallpaperswitcher.util.AppLog.d(
                "FloatingButtonController",
                "desktop decision=$onDesktop top=$topPkg " +
                    "a11y=${a11yPkg ?: "-"}@$a11yAgeText usage=${usagePkg ?: "-"} " +
                    "launcher=${launcherPkg ?: "-"} " +
                    "gate=${appForegroundGateActive()} keyguard=$keyguard " +
                    "trusted=$desktopTrusted shown=${floatingButton?.isShown}",
            )
        }
        return DesktopVerdict(onDesktop = onDesktop, confident = a11yPkg != null)
    }


    /**
     * 只在桌面显示 → 必须有一个"现在到底在不在桌面"的兜底检查。
     *
     * 以前按钮的显隐只由 [update] 驱动，而 [update] 依赖引擎的 visibility 回调 /
     * 设置变化 / 亮灭屏 —— 这些事件在"从桌面切到别的 App"（以及切回来）时
     * **不一定来**，于是按钮有时浮在别人的界面上不消失（用户报告），
     * 有时回到桌面又不出现。
     *
     * 这里加一个自己的看门狗：功能开着的时候每 [LAUNCHER_WATCH_MS] 查一次，
     * 在桌面就确保显示、不在（或本应用在前台）就收起。两个方向都能自愈。
     * 稳态下 [FloatingSwitchButton.showOnDesktop] / [FloatingSwitchButton.hideOverlay]
     * 都是幂等的（见 isShown / visibility 判断），所以一次 tick 几乎没有开销。
     */
    private var launcherWatchdogRunning = false
    /** LauncherDecision 的跨 tick 滞回计数（判定在后台线程跑，见看门狗）。 */
    @Volatile
    private var launcherState = com.wallpaperswitcher.engine.LauncherDecision.State()
    /** 最近一次 [update] 读到的"功能是否开启"（看门狗要用）。 */
    @Volatile private var lastEnabled = false

    /** 功能是否开着（引擎的快速前台探测按它决定轮询频率）。 */
    fun isEnabled(): Boolean = lastEnabled
    private val launcherWatchdog: Runnable = object : Runnable {
        override fun run() {
            if (!lastEnabled) {
                launcherWatchdogRunning = false
                return
            }
            // 熄屏期间完全不查（UsageStats 查询是跨进程调用，没必要）。
            val interactive = try {
                (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .isInteractive
            } catch (_: Throwable) {
                true
            }
            if (!interactive) {
                mainHandler.postDelayed(this, LAUNCHER_WATCH_SLEEP_MS)
                return
            }
            // [desktopDecision] 要读 UsageStats（跨进程）还要读壁纸可见性。
            // 以前整段跑在主线程：900ms 一次的 binder 查询在桌面上会掉帧。
            // 现在判定放后台线程，窗口操作回主线程（WindowManager 必须在主线程）。
            // 记下自己：`scope.launch {}` 的 receiver 是 CoroutineScope，
            // 在它内部 `this` 已经不代表这个 Runnable 了。
            val self: Runnable = this
            scope.launch {
                val verdict = try {
                    evaluateDesktop()
                } catch (_: Throwable) {
                    DesktopVerdict(onDesktop = false, confident = false)
                }
                mainHandler.post {
                    try {
                        // 判定期间功能可能已被关掉（update() 会清 lastEnabled 并
                        // 停掉看门狗）：那就别再补显示。
                        if (!lastEnabled) return@post
                        applyDesktopState(verdict)
                    } finally {
                        if (launcherWatchdogRunning && lastEnabled) {
                            mainHandler.postDelayed(self, watchIntervalMs())
                        }
                    }
                }
            }
        }
    }

    /**
     * 把"现在在不在桌面"落到窗口上（主线程调用；两向都幂等）。
     */
    /** 连续判定"不在桌面"的拍数（隐藏要两拍确认，见 [applyDesktopState]）。 */
    private var hideConfirmCount = 0

    private fun applyDesktopState(verdict: DesktopVerdict) {
        val onDesktop = verdict.onDesktop
        val button = floatingButton
        if (!onDesktop) {
            cancelPendingShow()
            if (button == null || !button.isShown) {
                hideConfirmCount = 0
                return
            }
            // **两拍确认**才收起：桌面上偶尔会有一拍 UsageStats 抖成 null /
            // 系统界面，单拍就隐藏会看到按钮在桌面上一闪一闪（用户报告：
            // 「悬钮在桌面时会出现消失的情况」）。
            //
            // 但无障碍通道给的是**明确的窗口证据**（有包名且新鲜）：这种拍不用
            // 再等第二拍，否则离开桌面时按钮要贴着别人的界面多留 500ms
            // （用户报告：切走时按钮不跟着消失）。
            if (!verdict.confident && ++hideConfirmCount < 2) return
            hideConfirmCount = 0
            cancelPendingHide()
            host.onWindowChanged()
            button.hideOverlay()
            return
        }
        hideConfirmCount = 0
        if (button != null && button.isShown) return
        // 明确的窗口证据（无障碍给了新鲜包名，且就是桌面）：直接上屏。
        // [SHOW_SETTLE_MS] 的防抖只为 UsageStats 那几百毫秒的抖动，有明确
        // 证据还等 250ms，用户看到的就是"回到桌面按钮慢半拍才出来"。
        if (verdict.confident) {
            cancelPendingShow()
            cancelPendingHide()
            host.onWindowChanged()
            host.onDesktopSideWindowChange()
            val target = floatingButton
                ?: com.wallpaperswitcher.wallpaper.FloatingSwitchButton
                    .obtain(context).also { floatingButton = it }
            ensureAppearance(target)
            target.showOnDesktop()
            return
        }
        // 显示延迟 [SHOW_SETTLE_MS]：切换瞬间 UsageStats 会抖（一会儿 launcher、
        // 一会儿 null），立即显示就是"闪一下又消失"。等它稳定再上屏。
        if (pendingShowScheduled) return
        pendingShowScheduled = true
        mainHandler.postDelayed(pendingShowRunnable, SHOW_SETTLE_MS)
    }

    private var pendingShowScheduled = false

    private val pendingShowRunnable = Runnable {
        pendingShowScheduled = false
        if (!lastEnabled) return@Runnable
        // 到点了再确认一次：这 250ms 里用户可能已经切走了。
        if (!desktopDecision()) return@Runnable
        cancelPendingHide()
        host.onWindowChanged()
        val target = floatingButton
            ?: com.wallpaperswitcher.wallpaper.FloatingSwitchButton
                .obtain(context).also { floatingButton = it }
        ensureAppearance(target)
        target.showOnDesktop()
    }

    private fun cancelPendingShow() {
        if (!pendingShowScheduled) return
        pendingShowScheduled = false
        mainHandler.removeCallbacks(pendingShowRunnable)
    }

    /** 当前该用多快轮询（见 [LAUNCHER_WATCH_FAST_MS]）。 */
    private fun watchIntervalMs(): Long =
        if (floatingButton?.isShown == true) LAUNCHER_WATCH_FAST_MS
        else LAUNCHER_WATCH_SLOW_MS

    /** 立刻跑一拍看门狗（不等下一个轮询周期）。 */
    private fun kickWatchdog() {
        if (!launcherWatchdogRunning) {
            startLauncherWatchdog()
            return
        }
        mainHandler.removeCallbacks(launcherWatchdog)
        mainHandler.post(launcherWatchdog)
    }

    private fun startLauncherWatchdog() {
        if (launcherWatchdogRunning) return
        launcherWatchdogRunning = true
        mainHandler.postDelayed(launcherWatchdog, watchIntervalMs())
    }

    /**
     * Show/hide the floating double-tap button according to the setting,
     * applying the user's color/opacity appearance. WindowManager calls must
     * run on the main thread, so the DB read happens off-main and the window
     * ops are posted to the main handler.
     */
    fun update() {
        // 应用在前台期间永久隐藏：以前只依赖 host.appInForeground()，而那个标志
        // 在"引擎实例换过/活动先 hide 后 re-evaluate"的时序里可能是旧值，
        // 结果就是点了悬钮进应用，按钮 0.5s 后又冒出来。这里用一个本类自己的
        // 显式闸门，只有"应用离开前台"才解除。
        if (appForegroundGateActive()) {
            mainHandler.post {
                host.onWindowChanged()
                floatingButton?.hideOverlay()
            }
            return
        }
        // Only the REAL engine owns the floating button. The picker's preview
        // engine used to create a second overlay window at the same spot
        // (verified with dumpsys: two APPLICATION_OVERLAY windows of ours,
        // Window #12 and #13, both 144x144), which left a stale duplicate
        // behind whenever the preview engine outlived its dismiss - and the
        // live content updates only ever reached the instance held by the real
        // engine's field.
        if (host.isPreview()) return
        if (!floatingButtonUpdateLock.compareAndSet(false, true)) {
            floatingButtonUpdatePending.set(true)
            return
        }
        scope.launch {
            try {
                val enabled = try {
                    host.buttonEnabled()
                } catch (_: Exception) {
                    false
                }
                val canOverlayEarly = try {
                    host.canDrawOverlays()
                } catch (_: Exception) {
                    false
                }
                lastEnabled = enabled && canOverlayEarly
                if (lastEnabled) {
                    // 功能开着就让看门狗一直转：离开/回到桌面都能自愈，
                    // 不依赖引擎的 visibility 回调（它在这台 ROM 上会漏事件）。
                    startLauncherWatchdog()
                }
                if (!enabled || !canOverlayEarly) {
                    launcherWatchdogRunning = false
                    mainHandler.removeCallbacks(launcherWatchdog)
                    // The feature is off: drop the window instead of leaving a
                    // hidden overlay attached.
                    mainHandler.post {
                        host.onWindowChanged()
                        floatingButton?.removeOverlay()
                        floatingButton = null
                        finishUpdate()
                    }
                    return@launch
                }

                // Same value the enable check above used (one permission read).
                val canOverlay = canOverlayEarly
                // 读一次设置并缓存：之后任何"要显示"的路径都能先把它写进按钮。
                cachedAppearance = readAppearance()
                // 和看门狗同一套判据（内部要读 UsageStats，留在后台线程算）。
                // 以前这里直接调 isLauncherForeground()：没权限时恒为 false，
                // 于是 update 把按钮收起、看门狗随后又显示 → 按钮闪。
                val onDesktopNow = try {
                    desktopDecision()
                } catch (_: Throwable) {
                    false
                }
                mainHandler.post {
                    try {
                        if (host.engineDestroyed()) return@post
                        // 真机（MIUI）上 WallpaperService 的 onVisibilityChanged 会
                        // 「true 立刻 false」地抖：桌面静止时挂在 false 上，
                        // 手指一碰又跳一次 true —— 用它当"桌面可见"的判据，
                        // 结果就是"没触摸时按钮消失、点一下又出现"。
                        // 现在只按「本应用是否在前台」决定：不在前台就显示（桌面/其它 App 之上），
                        // 只有打开本应用才收起（用户要求）。
                        // 只有桌面前台才显示：其它 App 打开时不要浮在别人界面上。
                        if (enabled && canOverlay && onDesktopNow) {
                            // Visible again (or still): a hide that was only
                            // scheduled must be cancelled, so a transient
                            // cover costs no window churn at all.
                            cancelPendingHide()
                            // ONE overlay window per process, attached once
                            // and then only shown/hidden (see
                            // FloatingSwitchButton): re-creating it per engine
                            // left duplicates behind (removeView reported no
                            // error while dumpsys showed three live windows)
                            // and every add/remove made the ROM flip the
                            // wallpaper's visibility.
                            val button = floatingButton
                                ?: FloatingSwitchButton.obtain(context)
                                    .also { floatingButton = it }
                            ensureAppearance(button)
                            host.onWindowChanged()
                            host.onDesktopSideWindowChange()
                            button.showOnDesktop()
                            startLauncherWatchdog()
                        } else if (host.appInForeground()) {
                            // Our own app is in front: hide at once instead of
                            // after the settle debounce, otherwise the button
                            // lingers over the app's window transition.
                            cancelPendingHide()
                            launcherWatchdogRunning = false
                            mainHandler.removeCallbacks(launcherWatchdog)
                            host.onWindowChanged()
                            floatingButton?.hideOverlay()
                        } else {
                            scheduleHide()
                        }
                    } finally {
                        finishUpdate()
                    }
                }
            } catch (_: Exception) {
                finishUpdate()
            }
        }
    }

    /**
     * 引擎通知"应用在前台/已离开前台"。
     *
     * 进前台：立刻隐藏并**保持隐藏**（见 [update] 的闸门）；
     * 离开前台：解除闸门让 [update] 按正常规则重新决定显示。
     */
    fun onAppForeground(foreground: Boolean) {
        // 引擎侧也要把闸门打开：Activity 与引擎实例可能不是同一条时序
        // （引擎被 MIUI 重建时 activeEngine 指的还是旧实例），两边都 mark 才稳。
        com.wallpaperswitcher.engine.AppForegroundGate.mark(
            foreground = foreground,
            nowMs = android.os.SystemClock.elapsedRealtime(),
        )
        if (foreground) {
            mainHandler.post {
                cancelPendingHide()
                host.onWindowChanged()
                floatingButton?.hideOverlay()
            }
        } else {
            update()
            // 离开应用 → 很可能回到桌面：立刻判一拍，别等下一个轮询周期
            // （慢间隔 1.5s 时，用户会明显觉得"按钮出来得慢"）。
            kickWatchdog()
        }
    }
    fun applyAppearance(
        colorArgb: Int,
        opacity: Int,
        text: String,
        imageUri: String,
        sizeDp: Int,
    ) {
        // 设置页改过外观：先更新缓存，这样即便按钮此刻还没创建，
        // 下一次显示也会用这份新值（而不是构造时的默认值）。
        cachedAppearance = Appearance(
            colorArgb = colorArgb,
            opacity = opacity,
            text = text,
            imageUri = imageUri.orEmpty().trim(),
            sizeDp = sizeDp,
        )
        mainHandler.post {
            floatingButton?.let { applyCachedAppearance(it) }
        }
    }

    /** Immediate hide (the app just opened); wins over a pending debounce. */
    fun dismissNow() {
        mainHandler.post {
            cancelPendingHide()
            host.onWindowChanged()
            floatingButton?.hideOverlay()
        }
    }

    /** Engine teardown: leave the singleton window hidden, never attached. */
    fun shutdown() {
        floatingButton?.hideOverlay()
    }

    /**
     * Release the update lock and, if another update was requested while this
     * one was running (hide/show toggling during an app transition), re-run it
     * so the LAST state always wins.
     */
    private fun finishUpdate() {
        floatingButtonUpdateLock.set(false)
        if (floatingButtonUpdatePending.compareAndSet(true, false)) {
            update()
        }
    }

    /**
     * Remove the button after [hideSettleMs], unless the wallpaper became
     * visible again in the meantime.
     */
    private fun scheduleHide() {
        if (floatingButton == null || floatingButtonHideRunnable != null) return
        val runnable = Runnable {
            floatingButtonHideRunnable = null
            if (host.engineDestroyed()) return@Runnable
            // 收尾时用统一判据复查（以前只看"壁纸可见"）：这台 ROM 的壁纸可见性
            // 会报旧值（桌面静止、甚至在别的 App 之上都可能是 true），一次跳过
            // 隐藏就再也不会重来 —— 按钮就留在别人的界面上。
            if (desktopDecision()) return@Runnable
            host.onWindowChanged()
            floatingButton?.hideOverlay()
        }
        floatingButtonHideRunnable = runnable
        mainHandler.postDelayed(runnable, hideSettleMs)
    }

    private fun cancelPendingHide() {
        floatingButtonHideRunnable?.let { mainHandler.removeCallbacks(it) }
        floatingButtonHideRunnable = null
    }
}
