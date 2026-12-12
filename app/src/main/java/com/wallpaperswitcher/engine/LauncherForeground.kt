package com.wallpaperswitcher.engine

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import com.wallpaperswitcher.util.AppLog

/**
 * 判断"桌面（launcher）当前是否在前台"。
 *
 * 悬浮按钮只在桌面显示：其它 App 打开时它也浮在别人界面上面（用户报告）。
 * WallpaperService 的 visibility 回调在这台 ROM 上会抖动（桌面静止时一直报
 * false），所以只能靠 UsageStats 查"最近一个切到前台的包是不是 launcher"。
 *
 * 需要用户在系统设置里给"使用情况访问"权限（`PACKAGE_USAGE_STATS` appop）。
 * 没有权限时**一律返回 false**（宁可不显示，也不要浮在别人的 App 上）。
 */
internal object LauncherForeground {

    private const val TAG = "LauncherForeground"
    private const val LOOKBACK_MS = 60_000L

    /**
     * 判断"最前面是哪个包"时的**事件回看窗口**。
     *
     * 以前是 60 秒：用户在某个 App 里待超过一分钟就再也查不到事件，只能退回
     * 缓存或 `queryUsageStats` 的粗粒度聚合值 —— 那个值会被后台启动的应用污染，
     * 于是出现"在桌面上却不显示 / 在别的应用里却浮着"。放宽到 30 分钟，
     * 绝大多数情况下都能拿到真正的"最后一次切前台"。
     */
    private const val EVENT_LOOKBACK_MS = 30 * 60 * 1000L

    /** `queryUsageStats` 兜底查询的回溯窗口（解锁前那个 App 一定在窗口内）。 */
    private const val LONG_LOOKBACK_MS = 6 * 60 * 60 * 1000L

    private var cachedLauncherPkg: String? = null

    /**
     * 最近一次查到的"最前面那个包"。
     *
     * UsageStats 只在**切换**时产生事件：桌面静止超过 [LOOKBACK_MS] 就没有事件了，
     * 这时查询会返回空 —— 如果直接当成"不在桌面"，按钮会在静置一分钟后自己消失。
     * 所以查不到时沿用上一次的结果（它只会在有新事件时改变）。
     */
    @Volatile private var cachedTopPkg: String? = null

    /**
     * 上次事件查询的结束时间（毫秒）。下次只查这之后的事件。
     *
     * 以前每次轮询都遍历 `EVENT_LOOKBACK_MS`（30 分钟）的全部事件 —— 用户在一个
     * 应用里待十几分钟，事件就是几百上千条，每 900ms 跨进程跑一遍纯属浪费，
     * 而且事件越旧越容易和"现在谁在前台"对不上。改成增量：只看上次之后新增的
     * 那几条，切换前台立刻能读到，空闲时开销近似 0。
     */
    @Volatile private var lastEventQueryEndMs = 0L

    /** 增量窗口的重叠量：UsageStats 写入有延迟，留一点重叠防止漏事件。 */
    private const val INCREMENTAL_OVERLAP_MS = 3_000L


    /**
     * 系统 UI 的包名（锁屏 / 下拉通知 / 最近任务）。
     *
     * 锁屏时最前面的包是它们而不是桌面。如果照字面判定"不是桌面 → 收起"，
     * 解锁后只要没有新的切换事件（锁屏本身往往不产生 launcher 的
     * MOVE_TO_FOREGROUND），这个"最前面"就会**一直是 systemui** ——
     * 悬浮按钮解锁后再也不出现（用户报告）。所以把它们当成"未知"，
     * 交给"壁纸是否可见"的滞回判据兜底。
     */
    private val SYSTEM_PACKAGES = setOf(
        "com.android.systemui",
        "com.miui.systemui",
        "com.miui.aod",
        "com.miui.keyguard",
        "com.android.keyguard",
        "com.android.launcher3.recents",
        "com.miui.home.recents",
    )

    /** 清掉"最前面那个包"的缓存（解锁 / 亮屏时调用，避免用到锁屏期间的旧值）。 */
    fun invalidateCache() {
        cachedTopPkg = null
    }

    fun hasPermission(context: Context): Boolean = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (android.os.Build.VERSION.SDK_INT >= 29) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) {
        false
    }

    /** launcher 的包名（解析 HOME intent）。 */
    fun launcherPackage(context: Context): String? {
        cachedLauncherPkg?.let { return it }
        val pkg = try {
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME)
            context.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        } catch (_: Throwable) {
            null
        }
        cachedLauncherPkg = pkg
        return pkg
    }

    /**
     * 当前在**最前面**的包名（UsageStats 里最后一个"切到前台/恢复"的包）。
     *
     * 悬浮按钮的看门狗要它：只问"桌面是不是在前台"不够用 —— 用户
     * "打开本应用 → 上滑回桌面 → 再下滑回应用"时，本应用自己的前台标志
     * （Activity 生命周期维护）不一定及时更新，于是按钮被判定"桌面在前台"
     * 而留在应用界面上（用户报告）。直接看"最前面是哪个包"就没有这个时序问题：
     * 是本应用就收起，是桌面就显示，是别人就收起。
     *
     * @return 查不到（无权限 / 窗口内没有事件）时 null。
     */
    fun topForegroundPackage(context: Context): String? {
        // 本应用 UI 在前台：直接报自己。
        //
        // UsageStats 只在**切换**时产生事件，从桌面点图标回到应用的那一拍经常还
        // 查不到新事件，下面的"沿用上一次真实应用"于是把缓存里的 launcher 报上去
        // —— 看门狗据此把悬浮按钮留在应用界面上（用户报告：应用没完全退出，
        // 再进来悬钮一直出现）。这里用 Activity 驱动的闸门兜住这一段。
        if (com.wallpaperswitcher.engine.AppForegroundGate.isActive(
                android.os.SystemClock.elapsedRealtime()
            )
        ) {
            return context.packageName
        }
        if (!hasPermission(context)) return null
        // ① 增量查询：只看上次之后新增的事件（空闲时通常一条都没有）。
        val now = System.currentTimeMillis()
        val previousEnd = lastEventQueryEndMs
        lastEventQueryEndMs = now
        val windowMs = if (previousEnd > 0L) {
            (now - previousEnd + INCREMENTAL_OVERLAP_MS).coerceAtMost(EVENT_LOOKBACK_MS)
        } else {
            EVENT_LOOKBACK_MS
        }
        val fresh = queryLastEvent(context, windowMs)
        if (fresh != null && fresh !in SYSTEM_PACKAGES) {
            cachedTopPkg = fresh
            return fresh
        }
        // ② 这段时间没有新的"切前台"事件：最常见的情况就是**什么都没变**
        //    （桌面静止、在某个 App 里静止）。直接沿用上一次的结果。
        //
        //    **不要**在这里用 queryLastUsed 复核：那是聚合视图（lastTimeUsed），
        //    桌面静止时它经常还指向上一个用过的 App（launcher 的 lastTimeUsed
        //    更新滞后），周期性拿它覆盖结论 = 按钮每隔几秒"消失"一下（用户报告）。
        //    增量查询只有在"有人切前台"时才可能漏，而那种情况一定会产生事件。
        cachedTopPkg?.let { return it }
        // ③ 缓存也空（刚开机 / 刚授权）：最后才问"最近使用"。
        val used = queryLastUsed(context)
        if (used != null && used !in SYSTEM_PACKAGES) {
            cachedTopPkg = used
            return used
        }
        return null
    }

    /**
     * 兜底查询：事件流里查不到时（解锁后常见），问"最近使用过的包"。
     *
     * `queryUsageStats` 的 `lastTimeUsed` 是同一份数据源的**聚合视图**，
     * 在"锁屏 → 解锁"这种不产生新前台事件的场景里，它仍然能给出解锁前
     * 最后一个真正在前台的 App（或桌面），比我们自己缓存的旧值可靠得多。
     */
    private fun queryLastUsed(context: Context): String? {
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val stats = usm.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY, now - LONG_LOOKBACK_MS, now,
            ) ?: return null
            var best: String? = null
            var bestAt = 0L
            for (st in stats) {
                if (st.lastTimeUsed > bestAt) {
                    bestAt = st.lastTimeUsed
                    best = st.packageName
                }
            }
            best
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryLastEvent(
        context: Context,
        lookbackMs: Long = LOOKBACK_MS,
    ): String? {
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - lookbackMs, now)
            val event = UsageEvents.Event()
            var last: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                ) {
                    last = event.packageName
                }
            }
            last
        } catch (t: Throwable) {
            AppLog.w(TAG, "topForegroundPackage failed: ${t.javaClass.simpleName}")
            null
        }
    }

    /**
     * "最近使用过的那一个就是桌面"（`queryUsageStats.lastTimeUsed` 视角）。
     *
     * 用途：定时切换要判断"用户是不是回到桌面了"。事件流和引擎可见性在这台
     * ROM 上都会偶发误报（酷安前台时把缓存的 launcher 报上来），但**正在被
     * 使用的应用**的 lastTimeUsed 是持续更新的 —— 酷安在前台时它一定是酷安，
     * 桌面在前台时它一定是桌面。拿它当第三道确认，能挡住前面两路的误报。
     */
    /**
     * "最近在用的那个包名"（`queryUsageStats.lastTimeUsed` 视角）。
     *
     * 定时切换用它当"当前界面"的标识：正在被使用的应用 lastTimeUsed 持续更新，
     * 酷安在前台时它就返回酷安；桌面在前台时返回桌面。比事件流可靠得多 ——
     * 事件查询在切换瞬间经常拿不到（酷安前台却报 launcher）。
     */
    fun mostRecentlyUsedPackage(context: Context): String? = queryLastUsed(context)

    fun isLauncherMostRecentlyUsed(context: Context): Boolean {
        val used = queryLastUsed(context) ?: return false
        val launcher = launcherPackage(context) ?: return false
        return used == launcher
    }

    /**
     * true = 桌面在前台。无权限 / 查不到事件时返回 false（安全侧：不显示按钮）。
     */
    fun isLauncherForeground(context: Context): Boolean {
        if (!hasPermission(context)) return false
        val launcher = launcherPackage(context) ?: return false
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - LOOKBACK_MS, now)
            val event = UsageEvents.Event()
            var lastForegroundPkg: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                ) {
                    lastForegroundPkg = event.packageName
                }
            }
            lastForegroundPkg == launcher
        } catch (t: Throwable) {
            AppLog.w(TAG, "queryEvents failed: ${t.javaClass.simpleName}")
            false
        }
    }
}
