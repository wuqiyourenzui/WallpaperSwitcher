package com.wallpaperswitcher

import com.wallpaperswitcher.util.AppLog

import android.app.Activity
import android.app.Application.ActivityLifecycleCallbacks
import android.app.Application
import android.content.ComponentCallbacks2
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import coil.Coil
import coil.ImageLoader
import coil.request.CachePolicy
import com.wallpaperswitcher.data.AppDatabase
import com.wallpaperswitcher.data.SettingsKeys
import com.wallpaperswitcher.data.setBool
import com.wallpaperswitcher.data.setString
import com.wallpaperswitcher.engine.ClarityMode
import com.wallpaperswitcher.receiver.ScreenUnlockReceiver
import com.wallpaperswitcher.util.logCoroutineFailures
import com.wallpaperswitcher.wallpaper.LiveWallpaperService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class WallpaperSwitcherApp : Application() {

    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }

    /**
     * 当前处于 resumed 的 Activity（弱引用）。
     *
     * 为什么要存这个：Android 10+ 会拦「后台启动 Activity」。导入 mpkg 的烘焙 Activity
     * 是从 ViewModel 的 IO 线程用 `applicationContext + FLAG_ACTIVITY_NEW_TASK` 起的，
     * 被系统当成后台启动**静默拦掉** —— Activity 建了、onResume 也叫了，但不在前台，
     * WebView 不合成，抓到的帧全黑（实测成片 93 KB），用户看到的就是「渲染在后台进行」。
     * 改从这个前台 Activity 起就没这个问题。
     */
    @Volatile
    var currentActivity: java.lang.ref.WeakReference<Activity>? = null

    fun foregroundActivity(): Activity? = currentActivity?.get()?.takeIf { !it.isFinishing }
    private var unlockReceiver: ScreenUnlockReceiver? = null

    /**
     * Start the whole process in the chosen language, not just the Activity.
     *
     * Anything built outside composition - the notification channel name and its
     * description, and every `getApplication().getString(...)` - used to resolve
     * against the SYSTEM locale, so it stayed Chinese while the UI was English
     * (see [com.wallpaperswitcher.ui.AppLocale.localized], which covers the
     * strings read after a language change, when this context is already stale).
     */
    override fun attachBaseContext(base: Context) {
        // Keep the untouched base around: "跟随系统" has to resolve against the
        // system/per-app locale even after this process was started in another
        // language (see AppLocale.rememberSystemBase).
        com.wallpaperswitcher.ui.AppLocale.rememberSystemBase(base)
        super.attachBaseContext(com.wallpaperswitcher.ui.AppLocale.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        // Start capturing runtime logs first so startup/engine logs are kept.
        AppLog.init(this)
        // 进程级"自己的界面是否可见"：悬钮靠它判断"在不在应用里"。
        // onStart/onStop 成对，转屏/多窗口都正确（manifest 已声明 configChanges）。
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                com.wallpaperswitcher.wallpaper.LiveWallpaperService.noteOwnUiVisible(true)
            }

            override fun onActivityStopped(activity: Activity) {
                com.wallpaperswitcher.wallpaper.LiveWallpaperService.noteOwnUiVisible(false)
            }

            override fun onActivityCreated(activity: Activity, bundle: android.os.Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) {
                currentActivity = java.lang.ref.WeakReference(activity)
            }
            override fun onActivityPaused(activity: Activity) {
                if (currentActivity?.get() === activity) currentActivity = null
            }
            override fun onActivitySaveInstanceState(activity: Activity, bundle: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // 订阅源 HTTP 磁盘缓存（离线/网络失败时的兜底）。Must be set before the
        // HTTP client is built, so it runs first.
        runCatching { com.wallpaperswitcher.engine.RssHttp.init(this) }
            .onFailure { AppLog.e(TAG, "RssHttp.init failed", it) }
        // None of the startup steps below may take the app down: a notification
        // channel, a receiver (OEM policy) or the image loader failing must
        // degrade that one feature, not crash every launch.
        runCatching { createNotificationChannel() }
            .onFailure { AppLog.e(TAG, "createNotificationChannel failed", it) }
        initDefaultSettings()
        runCatching { registerUnlockReceiver() }
            .onFailure { AppLog.e(TAG, "registerUnlockReceiver failed", it) }
        runCatching { initCoil() }
            .onFailure { AppLog.e(TAG, "initCoil failed", it) }
        // 订阅源的会话 Cookie（loginUrl / Set-Cookie）持久化。
        runCatching { com.wallpaperswitcher.engine.RssCookieStore.init(this) }
            .onFailure { AppLog.e(TAG, "RssCookieStore.init failed", it) }
        // 订阅源登录信息（loginUi 表单值 / putLoginHeader）持久化。
        runCatching { com.wallpaperswitcher.engine.legado.RssLoginStore.init(this) }
            .onFailure { AppLog.e(TAG, "RssLoginStore.init failed", it) }
        // 订阅源代理（阅读的 proxy 等价物），写进 HTTP 层。
        CoroutineScope(Dispatchers.IO + logCoroutineFailures(TAG)).launch {
            runCatching { com.wallpaperswitcher.engine.RssProxySetting.apply(this@WallpaperSwitcherApp) }
                .onFailure { AppLog.w(TAG, "RssProxySetting.apply failed: ${it.javaClass.simpleName}") }
        }
        // @webjs: rules run inside a hidden WebView, which needs an app context.
        runCatching { com.wallpaperswitcher.engine.legado.WebJsRunner.init(this) }
            .onFailure { AppLog.e(TAG, "WebJsRunner.init failed", it) }
        // 在线壁纸源: heal the WorkManager queue (an edit while the process was
        // dead, a restore, or an OEM cleanup must still end up scheduled with
        // the right network/charging constraints).
        CoroutineScope(Dispatchers.IO + logCoroutineFailures(TAG)).launch {
            try {
                com.wallpaperswitcher.engine.OnlineSourceScheduler.ensureScheduled(this@WallpaperSwitcherApp)
            } catch (t: Throwable) {
                AppLog.e(TAG, "ensureScheduled (online sources) failed", t)
            }
        }
        // 订阅源的后台刷新任务继续保留：文章缓存现在会留在本地（见下面的启动维护），
        // 后台刷新让用户点进去时直接看到更新后的列表。
        CoroutineScope(Dispatchers.IO + logCoroutineFailures(TAG)).launch {
            try {
                com.wallpaperswitcher.engine.RssScheduler.ensureScheduled(this@WallpaperSwitcherApp)
            } catch (t: Throwable) {
                AppLog.e(TAG, "ensureScheduled (subscriptions) failed", t)
            }
            // 订阅文章缓存**保留**：以前这里是无条件 deleteAll()，于是每次冷启动后
            // 第一次点进任何源都没有缓存，只能干等一次网络抓取（实测 4–6 秒，源站
            // 慢时更久）——「订阅源内容加载慢」的直接原因就在这里。现在只清很旧的
            // （7 天前更新过的），近期缓存留着：进源即显示旧列表，刷新在后台跑。
            try {
                val dao = com.wallpaperswitcher.data.AppDatabase
                    .getInstance(this@WallpaperSwitcherApp).rssArticleDao()
                val kept = dao.countAll()
                val removed = dao.deleteFetchedBefore(
                    System.currentTimeMillis() - RSS_CACHE_KEEP_MS
                )
                AppLog.d(
                    TAG,
                    "rss cache: kept=$kept pruned=$removed " +
                        "(older than ${RSS_CACHE_KEEP_MS / DAY_MS}d)",
                )
            } catch (t: Throwable) {
                AppLog.w(TAG, "rss cache housekeeping failed: ${t.javaClass.simpleName}")
            }
            // 顺手清掉"行已删、文件还在"的导入媒体（历史遗留会占几百 MB）。
            try {
                com.wallpaperswitcher.engine.OwnedMediaCleaner
                    .sweep(this@WallpaperSwitcherApp)
            } catch (t: Throwable) {
                AppLog.w(TAG, "owned media sweep failed: ${t.javaClass.simpleName}")
            }
        }
    }

    /**
     * When the system is running low on memory, drop the image cache so the
     * wallpaper engine (video decode buffers + GL textures) has the best
     * chance of surviving instead of being killed.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            trimThumbnailCache("trim level $level")
            // Also drop the wallpaper engine's prefetched next-image bitmap
            // (one screen-size ARGB) so the currently displayed media's decode
            // buffers + GL textures have the best chance of surviving. The
            // next switch simply decodes fresh.
            LiveWallpaperService.onTrimMemory(level)
            // ...and the static path's cached encoded wallpapers (a few MB).
            com.wallpaperswitcher.engine.WallpaperApplier.trimMemory()
        }
    }

    /**
     * The UI went to the background: drop the thumbnail memory cache after
     * [UI_CACHE_TRIM_DELAY_MS], unless the UI comes back first (the system
     * wallpaper picker, a quick app switch, a permission screen - all of them
     * return within seconds, and clearing eagerly would re-decode every visible
     * thumbnail).
     *
     * Measured on a 65k-media tablet with the launcher in front and our Activity
     * only sitting in the back stack: Coil's cache held 2662 bitmaps / 92-115MB,
     * the single biggest item of the process (PSS 284MB), and the system never
     * sent a trim callback to make us release it. Clearing it there is what takes
     * the process back to roughly the engine-only footprint (~180MB).
     */
    fun scheduleThumbnailCacheTrim() {
        uiCacheTrimHandler.removeCallbacks(uiCacheTrimRunnable)
        uiCacheTrimHandler.postDelayed(uiCacheTrimRunnable, UI_CACHE_TRIM_DELAY_MS)
    }

    /** The UI is visible again: keep the thumbnails. */
    fun cancelThumbnailCacheTrim() {
        uiCacheTrimHandler.removeCallbacks(uiCacheTrimRunnable)
    }

    /**
     * Release part of Coil's in-memory thumbnails (the disk cache is untouched).
     *
     * This used to be `memoryCache.clear()`, and the measured cost was the jank
     * the user reported: coming back from the launcher and scrolling a group grid
     * re-decoded every visible thumbnail - 262 frames with **23.3% janky**,
     * p50 32ms / p90 73ms / p99 150ms, versus 6.8% / 21ms / 44ms on the very next
     * scroll with a warm cache. Trimming to Coil's own UI-hidden level keeps about
     * half of the working set, so the first scroll after re-entry stays warm while
     * the biggest single process item (measured 92-115MB at 20% on a 65k-media
     * library) is still cut roughly in half.
     */
    private fun trimThumbnailCache(reason: String) {
        try {
            val cache = Coil.imageLoader(this).memoryCache ?: return
            val before = cache.size
            cache.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            AppLog.d(TAG, "Thumbnail memory cache trimmed ($reason): $before -> ${cache.size}")
        } catch (_: Exception) {
        }
    }

    private val uiCacheTrimHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val uiCacheTrimRunnable = Runnable { trimThumbnailCache("UI hidden") }

    private fun initCoil() {
        val imageLoader = ImageLoader.Builder(this)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .memoryCache {
                coil.memory.MemoryCache.Builder(this)
                    // 10% instead of 25%: the thumbnails are the biggest single
                    // item in a normal session (measured 92-115MB at 20% on a
                    // 65k-media library), and they compete with the wallpaper
                    // engine's video decode buffers + GL textures. The disk cache
                    // still makes a re-decode cheap, so the smaller cap only costs
                    // a few decodes while scrolling.
                    // 10% → 14%：解码边长从 208 提到按格子算（本机 504），单张
                    // 缩略图从 ~173KB 涨到 ~1MB；比例不跟着提，滚一屏就把缓存挤空，
                    // 回滚时要重新解码 → 反而更卡。上屏隐藏时仍会 trim，峰值有界。
                    .maxSizePercent(0.14)
                    .build()
            }
            .diskCachePolicy(CachePolicy.ENABLED)
            // 视频先帧：网盘浏览页的网格里，mp4 也能出缩略图（否则只能显示图标）。
            // coil-video 的解码器只在数据源是视频时才生效，图片路径不受影响。
            .components {
                add(coil.decode.VideoFrameDecoder.Factory())
            }
            .allowHardware(false) // Software bitmaps for compatibility
            .bitmapConfig(android.graphics.Bitmap.Config.RGB_565) // 16-bit for thumbnails (less memory)
            // 缩略图走专用客户端：复用连接（PikPak 这类网盘一次翻屏几十张图，每次重新
            // TLS 握手就是"内容一直转圈"的主因）、同 host 并发限 3（不会把网盘网关
            // 惹成限流），见 [com.wallpaperswitcher.engine.OnlineImageHttp]。
            .okHttpClient(com.wallpaperswitcher.engine.OnlineImageHttp.client)
            // 忽略服务端的 Cache-Control / no-store：网盘直链常带 `no-store`，Coil 尊重
            // 它的话磁盘缓存永远不命中，退出再进同一个目录又要全部重下。壁纸是静态
            // 资源，本地缓存安全。
            .respectCacheHeaders(false)
            .build()
        Coil.setImageLoader(imageLoader)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun initDefaultSettings() {
        CoroutineScope(Dispatchers.IO + logCoroutineFailures(TAG)).launch {
            try {
                val dao = database.settingsDao()
                if (dao.getValue(SettingsKeys.SERVICE_ENABLED) == null) {
                    dao.setBool(SettingsKeys.SERVICE_ENABLED, false)
                }
                // 双击切换默认关闭（"除视频循环播放外全部默认关闭"）：
                // 显式写 false，和 UiStates / 引擎读取处的默认值保持一致。
                if (dao.getValue(SettingsKeys.DOUBLE_TAP_ENABLED) == null) {
                    dao.setBool(SettingsKeys.DOUBLE_TAP_ENABLED, false)
                }
                if (dao.getValue(SettingsKeys.UNLOCK_SWITCH_ENABLED) == null) {
                    dao.setBool(SettingsKeys.UNLOCK_SWITCH_ENABLED, false)
                }
                // 锁屏定时默认关闭（用户要求"除视频循环播放外全部默认关闭"）：
                // 显式写入 false，和所有读取处的 getBool(..., false) 保持一致。
                if (dao.getValue(SettingsKeys.LOCK_TIMER_ENABLED) == null) {
                    dao.setBool(SettingsKeys.LOCK_TIMER_ENABLED, false)
                }
                // 默认订阅源（好壁纸）已取消：订阅是用户自己导入的东西，不该预置。
                // 这里只把「已播种」标记补上，避免更早的版本再次走一遍播种逻辑；
                // 已经存在的那一行**不删** —— 用户可能在用它或改过规则，由他自己
                // 在订阅页删除。
                if (dao.getValue(SettingsKeys.RSS_DEFAULT_SEEDED) == null) {
                    dao.setBool(SettingsKeys.RSS_DEFAULT_SEEDED, true)
                }
                // 内置图片 API 源（栗次元 t.alcy.cc）：装完打开「订阅」就能看到，
                // 不用自己拼端点。独立标记见 SettingsKeys.RSS_ALCY_SEEDED_V1。
                if (dao.getValue(SettingsKeys.RSS_ALCY_SEEDED_V1) == null) {
                    try {
                        val rssDao = database.rssSourceDao()
                        val already = rssDao.getAll().any {
                            it.type == com.wallpaperswitcher.data.RssSource.TYPE_IMAGE_API &&
                                it.url.contains(com.wallpaperswitcher.engine.ImageApiRules.ALCY_HOST)
                        }
                        if (!already) {
                            rssDao.insert(
                                com.wallpaperswitcher.data.RssSource(
                                    name = "栗次元 · 二次元壁纸",
                                    url = com.wallpaperswitcher.engine.ImageApiRules.endpointsFor(
                                        host = com.wallpaperswitcher.engine.ImageApiRules.ALCY_HOST,
                                        selected = com.wallpaperswitcher.engine.ImageApiRules.ALCY_DEFAULT_SELECTED,
                                        perCategory = com.wallpaperswitcher.engine.ImageApiRules.DEFAULT_PER_CATEGORY,
                                    ),
                                    type = com.wallpaperswitcher.data.RssSource.TYPE_IMAGE_API,
                                    // 3 = 瀑布流：图片源用两列瀑布观感最好
                                    articleStyle = 3,
                                    enabled = true,
                                )
                            )
                            AppLog.d(TAG, "seeded built-in image API source: t.alcy.cc")
                        }
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "seed built-in alcy source failed", t)
                    }
                    dao.setBool(SettingsKeys.RSS_ALCY_SEEDED_V1, true)
                }
                // 一次性迁移：旧版「网盘下载位置」并进统一的「下载目录」。
                // 统一后的键是 RssDownloadDir.KEY（订阅 + 网盘共用）；旧键只在
                // 这里读一次，读到的值写进新键后旧键删掉，之后代码里不再有第二处。
                if (dao.getValue(SettingsKeys.DOWNLOAD_DIR_MERGED_V1) == null) {
                    val shared = dao.getValue(com.wallpaperswitcher.engine.RssDownloadDir.KEY)
                    val legacy = dao.getValue("webdav_download_dir")
                    val merged = com.wallpaperswitcher.engine.RssDownloadDir
                        .mergeLegacyValue(shared, legacy)
                    if (merged != null) {
                        dao.setString(com.wallpaperswitcher.engine.RssDownloadDir.KEY, merged)
                        AppLog.d(TAG, "merged legacy webdav download dir into the shared one")
                    }
                    if (!legacy.isNullOrBlank()) dao.deleteKey("webdav_download_dir")
                    dao.setBool(SettingsKeys.DOWNLOAD_DIR_MERGED_V1, true)
                }
                // 一次性迁移：把"还停在旧默认值（开）"的开关改成新的默认值（关）。
                // 用户显式关过的键已经是 false，不会被改回去。
                if (dao.getValue(SettingsKeys.DEFAULTS_OFF_V1) == null) {
                    for (key in OLD_DEFAULT_ON_KEYS) {
                        if (dao.getValue(key)?.toBooleanStrictOrNull() == true) {
                            dao.setBool(key, false)
                        }
                    }
                    // 清晰度增强：旧默认（含键缺失）算开，这里统一落到 off。
                    val clarity = dao.getValue(SettingsKeys.CLARITY_MODE)
                    if (clarity == null || clarity in OLD_CLARITY_ON_VALUES) {
                        dao.setString(SettingsKeys.CLARITY_MODE, ClarityMode.OFF)
                    }
                    dao.setBool(SettingsKeys.DEFAULTS_OFF_V1, true)
                }
                // Housekeeping: the "swipe / page-flip switch" feature was
                // removed, and its toggle row was left behind in existing
                // installs. Nothing reads it any more, so drop it instead of
                // carrying a dead key forever.
                for (obsolete in OBSOLETE_KEYS) {
                    if (dao.getValue(obsolete) != null) {
                        val removed = dao.deleteKey(obsolete)
                        AppLog.d(TAG, "Removed obsolete setting '$obsolete' (rows=$removed)")
                    }
                }
                // 阅读排版（`articleStyle`）：老版本没有把它读进独立列，已导入的源
                // 全是 0（列表）。按源的 rawJson 回填一次，源怎么排版列表就怎么显示，
                // 用户不用为了排版重新导入一遍。幂等（值相同就跳过）。
                try {
                    val filled = com.wallpaperswitcher.engine.RssSourceImport
                        .backfillArticleStyle(database)
                    if (filled > 0) {
                        AppLog.d(TAG, "articleStyle backfilled for $filled subscription(s)")
                    }
                } catch (e: Exception) {
                    AppLog.w(TAG, "articleStyle backfill failed: ${e.javaClass.simpleName}")
                }
            } catch (e: Exception) {
                AppLog.e(TAG, "initDefaultSettings failed", e)
            }
        }
    }

    /**
     * ACTION_USER_PRESENT must be registered dynamically: it is an implicit
     * broadcast, so a manifest-declared receiver for it is silently never
     * delivered on Android 8+ (captured logs confirmed zero callbacks with a
     * manifest registration). The wallpaper engine keeps this process alive,
     * so the dynamic receiver is registered whenever the wallpaper is active.
     */
    private fun registerUnlockReceiver() {
        unlockReceiver = ScreenUnlockReceiver()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val flags = if (Build.VERSION.SDK_INT >= 33) {
            Context.RECEIVER_EXPORTED
        } else {
            0
        }
        registerReceiver(unlockReceiver, filter, flags)
    }

    // Note: onTerminate() is never called on real devices (only emulators).
    // The OS automatically cleans up registered receivers when the process dies.

    companion object {
        private const val TAG = "WallpaperSwitcherApp"
        /**
         * 订阅文章缓存保留时长：启动维护只清比这更旧的行。
         *
         * 以前是每次启动全清，代价是「重开 App 后进订阅必须重新抓一次」。
         */
        private const val RSS_CACHE_KEEP_MS = 7L * 24 * 60 * 60 * 1000
        private const val DAY_MS = 24L * 60 * 60 * 1000
        const val CHANNEL_ID = "wallpaper_switch_service"
        /**
         * How long the UI has to stay hidden before its thumbnail cache is trimmed
         * to Coil's UI-hidden level - about half of it, see
         * [scheduleThumbnailCacheTrim]. Long enough to survive a trip through the
         * system wallpaper picker or a quick app switch, short enough that an app
         * left in the background stops holding its whole working set.
         *
         * This used to be memoryCache.clear(), which dropped everything; the
         * cost showed up as jank on the first scroll after coming back to the app
         * (measured: 20-26% janky frames / p50 31-36ms on a cold cache versus
         * 2.8% / 19ms with the working set kept, and 0.05% / 5ms once warm).
         */
        private const val UI_CACHE_TRIM_DELAY_MS = 60_000L
        /**
         * Setting keys whose feature no longer exists. Removed once on startup
         * so an upgraded install does not keep writing/reading dead state.
         */
        /**
         * 旧默认值是"开"的开关：迁移时只要它还停在 true 就改成 false
         * （见 [SettingsKeys.DEFAULTS_OFF_V1]）。
         */
        private val OLD_DEFAULT_ON_KEYS = listOf(
            SettingsKeys.DOUBLE_TAP_ENABLED,
            SettingsKeys.LOCK_TIMER_ENABLED,
            SettingsKeys.SWITCH_FADE_ENABLED,
            SettingsKeys.ROTATE_MISMATCH_ENABLED,
            SettingsKeys.REMOTE_ON_DEMAND,
        )

        /** 旧的清晰度值：都算"开"，迁移时统一落到 off。 */
        private val OLD_CLARITY_ON_VALUES = setOf("on", "auto", "super", "strong")

        private val OBSOLETE_KEYS = listOf(
            "swipe_switch_enabled", // 滑动/翻页切换（已移除的功能）
            "shuffle_all_count_lock", // 锁屏洗牌计数（只写不读，已删除写入方）
            "static_when_image_only", // 仅图片时用静态壁纸（已撤销的功能）
            // "锁屏壁纸切换"开关（曾短暂取代锁屏定时，已按需求回退）
            "lock_switch_enabled"
        )
    }
}
