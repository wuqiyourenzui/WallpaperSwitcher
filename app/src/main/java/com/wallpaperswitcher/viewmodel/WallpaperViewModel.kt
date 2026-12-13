package com.wallpaperswitcher.viewmodel

import com.wallpaperswitcher.util.AppLog

import com.wallpaperswitcher.util.LogText

import android.app.Application
import coil.imageLoader

import android.net.Uri

import android.provider.MediaStore

import androidx.lifecycle.AndroidViewModel

import androidx.lifecycle.viewModelScope

import androidx.room.withTransaction

import androidx.work.Constraints

import androidx.work.ExistingPeriodicWorkPolicy

import androidx.work.ExistingWorkPolicy

import androidx.work.OneTimeWorkRequestBuilder

import androidx.work.PeriodicWorkRequestBuilder

import androidx.work.WorkManager

import com.wallpaperswitcher.WallpaperSwitcherApp

import androidx.annotation.StringRes

import com.wallpaperswitcher.R

import com.wallpaperswitcher.data.*

import com.wallpaperswitcher.engine.FloatingButtonContentPolicy
import com.wallpaperswitcher.engine.MediaScanner

import com.wallpaperswitcher.engine.MediaProbe

import com.wallpaperswitcher.engine.MediaTypes
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import com.wallpaperswitcher.engine.clearMediaCursors

import com.wallpaperswitcher.engine.ScannedFolder

import com.wallpaperswitcher.engine.WallpaperTarget

import com.wallpaperswitcher.service.WallpaperSwitchService

import com.wallpaperswitcher.service.StaticApplyOutcome

import com.wallpaperswitcher.wallpaper.LiveWallpaperService

import com.wallpaperswitcher.worker.FolderAutoScanWorker

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import kotlinx.coroutines.*

import kotlinx.coroutines.ExperimentalCoroutinesApi

import kotlinx.coroutines.channels.BufferOverflow

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*

import kotlinx.coroutines.withContext



class WallpaperViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        private const val TAG = "WallpaperViewModel"
        /** 页面 Flow 失去订阅 60 秒后才停（底栏来回切不再让 Flow 变冷、重查库）。 */
        const val FLOW_STOP_TIMEOUT_MS = 60_000L
        /** 手动设壁纸后 HOME 定时器让路的时间（够走完系统动态壁纸确认页）。 */
        const val MANUAL_PICK_HOLD_MS = 15_000L
        /** 最近 N 张不重复窗口的上限。 */
        const val MAX_RECENT_NO_REPEAT = 50

        /** WebDAV 目录列表缓存有效期：60 秒内返回上一级/重进目录直接复用。 */
        private const val BROWSE_CACHE_TTL_MS = 60_000L

        /** 磁盘缓存命中后，同一个目录两次后台刷新之间的最小间隔。 */
        private const val BROWSE_REVALIDATE_GAP_MS = 30_000L

        /** WebDAV 页面打开时的预热节流：这段时间内只预热一次。 */
        private const val BROWSE_WARM_GAP_MS = 60_000L
    }

    private val db = (getApplication() as WallpaperSwitcherApp).database
    private val groupDao = db.wallpaperGroupDao()
    private val imageDao = db.wallpaperImageDao()
    private val settingsDao = db.settingsDao()
    /** Storage accounting / cleanup (see [StorageController]). */
    private val storage = StorageController(getApplication(), settingsDao)
    /** 阅读订阅子系统 (see [RssController]); the public methods below forward to it. */
    private val rss = RssController(
        app = getApplication(),
        db = db,
        scope = viewModelScope,
        onToast = { message -> _toastMessage.emit(message) },
    )
    /** 分组增删改与调度参数 (see [GroupController]); the public methods below forward to it. */
    private val groupOps = GroupController(
        app = getApplication(),
        db = db,
        storage = storage,
        scope = viewModelScope,
        selectedGroupId = { _selectedGroupId.value },
        onSelectGroup = { id -> selectGroup(id) },
        guard = { errorMessage, block -> guardedWrite(errorMessage, block) },
        onCreateFailed = { detail ->
            _toastMessage.emit(str(R.string.toast_create_group_failed, detail))
        },
        onScheduleChanged = { refreshNextPreview() },
    )
    /** 设为壁纸的两条流程 (see [WallpaperApplyController]); the public methods below forward to it. */
    private val applyCtl = WallpaperApplyController(
        app = getApplication(),
        db = db,
        scope = viewModelScope,
        localize = { id, args -> str(id, *args.toTypedArray()) },
        onToast = { message -> _toastMessage.emit(message) },
        onHint = { message -> _hintMessage.emit(message) },
        onPickerBlocked = { _liveWallpaperBlocked.tryEmit(Unit) },
        launchPicker = { launchLiveWallpaperPicker() },
    )

    /**
     * Localised string for the app's current locale. Toasts and the floating
     * hint are emitted from the ViewModel (outside any composable), so they read
     * their text through [AppLocale.localized] instead of `stringResource`: the
     * plain application context always follows the SYSTEM locale, so every
     * toast/hint would stay in the default language after an in-app switch.
     */
    private fun str(@StringRes id: Int, vararg args: Any): String =
        com.wallpaperswitcher.ui.AppLocale.localized(getApplication()).getString(id, *args)


    // --- States ---

    val groups: StateFlow<List<WallpaperGroup>> = groupDao.getAllGroups()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), emptyList())

    // Per-group media counts for the home screen cards (image + video + GIF).
    // distinctUntilChanged suppresses identical emissions, so a batch folder
    // import that triggers many table invalidations only recomposes the home
    // screen once the counts actually change.
    val mediaCounts: StateFlow<Map<Long, Int>> = imageDao.getMediaCounts()
        .map { list -> list.associate { it.groupId to it.mediaCount } }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), emptyMap())

    /** 阅读订阅源 (Legado-compatible RSS/Atom feeds), newest first. */
    /**
     * 启动时预热订阅源图标（前 [count] 个）：这些图标本来要在订阅页首帧同时请求+解码，
     * 提前丢进 Coil（参数与格子一致，命中同一份缓存），切到订阅页时通常已在内存里。
     */
    fun prefetchRssIcons(count: Int = 24) {
        viewModelScope.launch {
            val list = try {
                rssSources.value.ifEmpty { rssSources.first() }
            } catch (_: Throwable) {
                emptyList()
            }
            if (list.isEmpty()) return@launch
            val loader = getApplication<Application>().imageLoader
            withContext(Dispatchers.IO) {
                list.take(count).forEach { source ->
                    val icon = com.wallpaperswitcher.engine.RssIcons.iconUrl(source.url)
                        ?: return@forEach
                    try {
                        loader.enqueue(
                            com.wallpaperswitcher.ui.screens.imageRequest(
                                getApplication(), icon, null, sizePx = 160
                            )
                        )
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    val rssSources: StateFlow<List<com.wallpaperswitcher.data.RssSource>> = rss.rssSources

    /**
     * 订阅源列表的显示方式：false = 卡片列表（默认，老安装不变），
     * true = 缩略图网格（见 engine.RssIcons）。
     */
    val rssGridView: StateFlow<Boolean> = rss.rssGridView

    fun setRssGridView(enabled: Boolean) = rss.setRssGridView(enabled)

    val serviceEnabled: StateFlow<Boolean> = settingsDao.getValueFlow(SettingsKeys.SERVICE_ENABLED)
        .map { it?.toBooleanStrictOrNull() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)

    /**
     * 一键暂停: wall-clock ms until which both timed loops hold their ticks
     * (0 = running). Declared here, before [homeUiState] reads it - a property
     * referenced from an earlier initializer would still be uninitialized.
     */
    val pauseUntil: StateFlow<Long> = settingsDao.getValueFlow(SettingsKeys.PAUSE_UNTIL)
        .map { it?.toLongOrNull() ?: 0L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), 0L)

    val doubleTapEnabled: StateFlow<Boolean> = settingsDao.getValueFlow(SettingsKeys.DOUBLE_TAP_ENABLED)
        .map { it?.toBooleanStrictOrNull() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)

    val unlockSwitchEnabled: StateFlow<Boolean> = settingsDao.getValueFlow(SettingsKeys.UNLOCK_SWITCH_ENABLED)
        .map { it?.toBooleanStrictOrNull() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)

    val floatingButtonEnabled: StateFlow<Boolean> = settingsDao.getValueFlow(SettingsKeys.FLOATING_BUTTON_ENABLED)
        .map { it?.toBooleanStrictOrNull() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)


    // Floating button appearance (base color + rest-state opacity percent).
    val floatingButtonColor: StateFlow<String> = settingsDao.getValueFlow(SettingsKeys.FLOATING_BUTTON_COLOR)
        .map { it ?: SettingsKeys.FLOATING_BUTTON_COLOR_DEFAULT }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), SettingsKeys.FLOATING_BUTTON_COLOR_DEFAULT)

    val floatingButtonAlpha: StateFlow<Int> = settingsDao.getValueFlow(SettingsKeys.FLOATING_BUTTON_ALPHA)
        .map { it?.toIntOrNull()?.coerceIn(SettingsKeys.FLOATING_BUTTON_ALPHA_MIN, 100) ?: SettingsKeys.FLOATING_BUTTON_ALPHA_DEFAULT }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), SettingsKeys.FLOATING_BUTTON_ALPHA_DEFAULT)

    // Floating button content: a short label, or a picture that replaces it
    // (see FloatingButtonContentPolicy).
    /** 悬浮按钮大小（触摸区 dp）：36–72，默认 48。 */
    val floatingButtonSize: StateFlow<Int> =
        settingsDao.getValueFlow(SettingsKeys.FLOATING_BUTTON_SIZE)
            .map {
                it?.toIntOrNull()?.coerceIn(
                    SettingsKeys.FLOATING_BUTTON_SIZE_MIN,
                    SettingsKeys.FLOATING_BUTTON_SIZE_MAX,
                ) ?: SettingsKeys.FLOATING_BUTTON_SIZE_DEFAULT
            }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS),
                SettingsKeys.FLOATING_BUTTON_SIZE_DEFAULT,
            )

    val floatingButtonText: StateFlow<String> = settingsDao.getValueFlow(SettingsKeys.FLOATING_BUTTON_TEXT)
        .map { it ?: SettingsKeys.FLOATING_BUTTON_TEXT_DEFAULT }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS),
            SettingsKeys.FLOATING_BUTTON_TEXT_DEFAULT
        )

    val floatingButtonImageUri: StateFlow<String> = settingsDao.getValueFlow(SettingsKeys.FLOATING_BUTTON_IMAGE_URI)
        .map { it.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), "")

    private val _selectedGroupId = MutableStateFlow<Long?>(null)
    val selectedGroupId: StateFlow<Long?> = _selectedGroupId

    @OptIn(ExperimentalCoroutinesApi::class)
    val selectedGroup: StateFlow<WallpaperGroup?> = _selectedGroupId
        .filterNotNull()
        .flatMapLatest { groupDao.getGroupByIdFlow(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), null)

    // 已加载的媒体窗口（见 engine.MediaWindow）：窗口状态由 [MediaWindowController]
    // 持有，这里只暴露 UI 需要的流。
    private val mediaWindow = MediaWindowController(
        app = getApplication(),
        imageDao = imageDao,
        scope = viewModelScope,
        currentGroupId = { _selectedGroupId.value },
        // 分组排序（时间正/倒序、视频/图片在前）：网格取页时按它排 SQL。
        // 现读数据库而不是读 groups Flow（见 MediaWindowController 的注释）。
        currentSortOrder = {
            val id = _selectedGroupId.value
            if (id == null) "" else groupDao.getGroupById(id)?.sortOrder.orEmpty()
        },
        onToast = { message -> _toastMessage.emit(message) },
    )
    val loadedImages: StateFlow<List<WallpaperImage>> = mediaWindow.loadedImages
    val windowStart: StateFlow<Int> = mediaWindow.windowStart
    val totalImageCount: StateFlow<Int> = mediaWindow.totalImageCount
    val isLoadingImages: StateFlow<Boolean> = mediaWindow.isLoadingImages

    /** 扫描进度（见 [MediaLibraryController]）。 */
    private val mediaLibrary = MediaLibraryController(
        app = getApplication(),
        db = db,
        imageDao = imageDao,
        groupDao = groupDao,
        settingsDao = settingsDao,
        storage = storage,
        scope = viewModelScope,
        onToast = { message -> _toastMessage.emit(message) },
        currentGroupId = { _selectedGroupId.value },
        onLibraryChanged = { groupId ->
            refreshCount(groupId)
            refreshImages()
        },
    )

    val scanProgress: StateFlow<String> = mediaLibrary.scanProgress

    // Toast events. extraBufferCapacity + DROP_OLDEST means emit() NEVER
    // suspends: with a zero-buffer flow, emit() would hang forever while the
    // app is in the background (no subscribers), freezing e.g. a folder import
    // or leaving _isLoadingImages stuck after a load failure.

    /** Images collected by the full-screen browser mode, consumed by the picker. */
    val rssBrowserResult =
        kotlinx.coroutines.flow.MutableStateFlow<List<String>?>(null)

    fun setRssBrowserResult(urls: List<String>) {
        rssBrowserResult.value = urls
    }

    /**
     * Headers the site's own player used for the streams the browser collected;
     * the downloader replays them so signed CDNs answer instead of 403-ing.
     */
    var rssBrowserHeaders: Map<String, String> = emptyMap()

    /** The stream the full-screen player was actually showing (pre-selected). */
    var rssBrowserSelected: List<String> = emptyList()

    fun consumeRssBrowserResult(): List<String>? {
        val value = rssBrowserResult.value
        rssBrowserResult.value = null
        return value
    }

    /**
     * The article whose full-screen browser is open. Kept here (not in the list
     * screen's `remember`) because that screen is disposed while the browser
     * overlay is showing, which lost the article and the picker never opened.
     */
    var rssBrowserArticle: com.wallpaperswitcher.data.RssArticle? = null

    private val _toastMessage = MutableSharedFlow<String>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val toastMessage: SharedFlow<String> = _toastMessage

    // Long-lived "nstructions (e.g. inow tap 设为壁纸 in the system dialog").
    // They are shown as a floating bubble / repeated toast for several seconds
    // because the system live-wallpaper picker covers the app right after the
    // tap, so a normal ~2s toast is gone before the user can read it.
    private val _hintMessage = MutableSharedFlow<String>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val hintMessage: SharedFlow<String> = _hintMessage

    /**
     * The system live-wallpaper screen cannot be shown because HyperOS/MIUI
     * has this app's 「动态壁纸服务」 permission turned off (see
     * [com.wallpaperswitcher.engine.LiveWallpaperPermission]). The picker
     * closes itself before it is drawn, so without this the tap would look like
     * a no-op; the UI answers with a dialog that opens the right settings page.
     *
     * `Unit` payload: the dialog only needs "it happened" and is idempotent.
     */
    private val _liveWallpaperBlocked = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val liveWallpaperBlocked: SharedFlow<Unit> = _liveWallpaperBlocked

    /**
     * Run a settings/CRUD write with a shared exception guard: a Room or
     * WorkManager failure (e.g. corrupted DB during migration) must never leave
     * the user with a silently dead toggle or a crashed coroutine.
     */
    private fun guardedWrite(errorMessage: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, errorMessage, e)
                _toastMessage.emit(str(R.string.toast_save_failed, e.message.orEmpty()))
            }
        }
    }

    /**
     * If a media row that is still referenced as a cursor / write memo was just
     * deleted, clear those keys so no path keeps a dangling reference. Shares one
     * implementation with the automatic drops (engine self-heal, static applier)
     * - see [clearMediaCursors] - because the three used to clear different
     * subsets (the applier cleared nothing at all).
     */

    // Last alpha value written to the database (see setFloatingButtonAlpha).
    private var lastWrittenFloatingAlpha: Int? = null
    // Debounce job for slider commits (see setFloatingButtonAlpha).
    private var alphaWriteJob: Job? = null

    // --- Actions ---

    /**
     * 点分组时先预热首屏缩略图：分组详情第一帧只有灰占位，图要等解码回来。
     * 这里在导航之前就把前 12 张丢给 Coil（解码参数与格子一致，命中同一份缓存）。
     */
    fun prefetchGroupThumbnails(groupId: Long) {
        if (groupId <= 0L) return
        viewModelScope.launch {
            val images = try {
                imageDao.getImagesByGroupSync(groupId)
            } catch (t: Throwable) {
                AppLog.w(TAG, "prefetch thumbs: read group failed", t)
                return@launch
            }
            try {
            com.wallpaperswitcher.ui.screens.prefetchGroupThumbnails(
                // 一台机一屏约 5 行 × 7 列 ≈ 35 格；预取 48 张覆盖一屏多一点，
                // 滚动时才不会频繁出现"灰占位 → 图"的替换（那一下手感就是卡）。
                getApplication(), images, 48
            )
            } catch (t: Throwable) {
                AppLog.w(TAG, "prefetch thumbs: read group failed", t)
            }
        }
    }

    fun selectGroup(id: Long?) {
        _selectedGroupId.value = id
        mediaWindow.reset()
        if (id != null) {
            loadAllImages(id)
        }
    }

    /**
     * Load the FIRST page of the group (see [com.wallpaperswitcher.engine.MediaWindow]).
     *
     * 原来的实现一次把整组读进内存（"开页就要全部拿到"）；几百上千张的分组里
     * 光是元数据就是好几 MB，开页与每次 refresh 都要重查一遍。现在只取首页，
     * 其余交给 [ensureMediaRange] 在滚动到边缘/跳转时按需补。
     */
    fun loadAllImages(groupId: Long) {
        mediaWindow.load(groupId)
    }

    /**
     * 保证 [firstIndex]..[lastIndex]（0 基、按整组顺序）这一段已经加载：
     * 靠近窗口尾部接一页、靠近头部前插一页、离得远就换成以目标为中心的一页
     * （快速滚动条跳转）。判定见 [com.wallpaperswitcher.engine.MediaWindow.plan]。
     *
     * 请求会被合并：同一时刻只跑一个补页任务，滚动过程中连续到达的请求取并集，
     * 不会因为快速滑动排出一长串重复查询。
     */
    fun ensureMediaRange(firstIndex: Int, lastIndex: Int) {
        mediaWindow.ensureRange(firstIndex, lastIndex)
    }

    /**
     * 每个分组上次停留的网格位置。
     *
     * 为什么放在 ViewModel 而不是只靠 `rememberSaveable`：在分组里"设为壁纸"
     * 会拉起系统壁纸确认流程，回来后如果页面是被**重新导航进入**的（而不是
     * 同一个 composable 复用），`rememberSaveable` 也没有可恢复的状态；
     * 用 VM 记住就两条路径都能回到原位置。
     */
    private val gridIndexByGroup = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    fun gridIndexFor(groupId: Long): Int = gridIndexByGroup[groupId] ?: 0

    fun rememberGridIndex(groupId: Long, index: Int) {
        if (groupId > 0L && index >= 0) gridIndexByGroup[groupId] = index
    }

    fun toggleService(enabled: Boolean) {
        viewModelScope.launch {
            try {
                settingsDao.setBool(SettingsKeys.SERVICE_ENABLED, enabled)
            } catch (e: Exception) {
                AppLog.w(TAG, "toggleService write failed: ${e.javaClass.simpleName}")
                return@launch
            }
            if (enabled) {
                try {
                    // Restart the interval from now: a stale anchor from an
                    // earlier session must not fire an "mmediate icatch-up"
                    // right after the user turns the timer on.
                    settingsDao.setLong(
                        SettingsKeys.TIMER_LAST_SWITCH_WALL_MS,
                        System.currentTimeMillis()
                    )
                    WallpaperSwitchService.start(getApplication())
                } catch (e: Exception) {
                    AppLog.e(TAG, "Failed to start wallpaper switch service", e)
                    // Revert the toggle so the UI reflects reality (the
                    // service did not start; boot/self-heal paths that ARE
                    // guarded will retry later).
                    settingsDao.setBool(SettingsKeys.SERVICE_ENABLED, false)
                    _toastMessage.emit(
                        str(R.string.toast_service_start_failed, e.message.orEmpty())
                    )
                }
            } else {
                // The lock timer is independent: only stop the service when the
                // lock timer is off too, otherwise keep it running for the lock.
                if (!settingsDao.getBool(SettingsKeys.LOCK_TIMER_ENABLED, false)) {
                    WallpaperSwitchService.stop(getApplication())
                }
            }
        }
    }

    fun toggleDoubleTap(enabled: Boolean) {
        guardedWrite("切换双击失败") {
            settingsDao.setBool(SettingsKeys.DOUBLE_TAP_ENABLED, enabled)
        }
    }


    fun toggleUnlockSwitch(enabled: Boolean) {
        guardedWrite("切换解锁失败") {
            settingsDao.setBool(SettingsKeys.UNLOCK_SWITCH_ENABLED, enabled)
            // Unlock switching works in both modes: with the engine it switches
            // the live wallpaper, without it ScreenUnlockReceiver writes a static
            // home wallpaper. Only the *appearance* differs, so the hint says so
            // "nstead of the old ineeds the live wallpaper engine" (which was
            // wrong ever since the static fallback was added).
            if (enabled && !LiveWallpaperService.engineRunning) {
                _hintMessage.emit(str(R.string.hint_unlock_static_mode))
            }
        }
    }

    /**
     * 「锁屏跟随动态壁纸」的一次性说明，只在 App 回到前台时检查。
     *
     * 触发条件三件同时成立才算这个取舍需要被点明：**从没提示过** + **桌面确实是我们的
     * 动态壁纸** + **锁屏独立定时开着**（默认开，于是锁屏每 10s 还会单独做一次
     * decode+encode+系统写）。关掉那个开关，锁屏就跟随动态壁纸，省掉整条写入。
     *
     * 一次性由 [SettingsKeys.LOCK_FOLLOW_HINT_SHOWN] 保证，且在 emit 之前就落库：
     * 提示没显示出来（进程被杀）也不该在下次再追问一次。所有查询都在 IO 上
     * （一次 settings 读 + 一次 wallpaper binder 查询）。
     */
    fun maybeShowLockFollowHint() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (settingsDao.getBool(SettingsKeys.LOCK_FOLLOW_HINT_SHOWN, false)) return@launch
                if (!settingsDao.getBool(SettingsKeys.LOCK_TIMER_ENABLED, false)) return@launch
                if (!LiveWallpaperService.isHomeLiveWallpaper(getApplication())) return@launch
                settingsDao.setBool(SettingsKeys.LOCK_FOLLOW_HINT_SHOWN, true)
                _hintMessage.emit(str(R.string.hint_lock_follow_live))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                AppLog.w(TAG, "lock-follow hint check failed", e)
            }
        }
    }

    /**
     * Floating double-tap button fallback. Needs the "display over other apps"
     * permission; when it is missing, open the system permission screen first
     * (the button appears once permission is granted and the wallpaper engine
     * re-checks on the next visibility change).
     */
    fun toggleFloatingButton(enabled: Boolean) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            if (enabled) {
                try {
                    if (!android.provider.Settings.canDrawOverlays(app)) {
                        val intent = android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${app.packageName}")
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        app.startActivity(intent)
                    }
                } catch (_: Exception) {}
            }
            settingsDao.setBool(SettingsKeys.FLOATING_BUTTON_ENABLED, enabled)
        }
    }

    /**
     * Set the floating button base color as "#RRGGBB". The engine applies it
     * to the button live (no restart needed).
     */
    fun setFloatingButtonColor(hex: String) {
        guardedWrite("保存按钮颜色失败") {
            settingsDao.setString(SettingsKeys.FLOATING_BUTTON_COLOR, hex)
        }
    }

    /**
     * Set the floating button's label (see [FloatingButtonContentPolicy]: it is
     * trimmed, capped and never blank). The engine applies it live.
     */
    fun setFloatingButtonText(text: String) {
        val clamped = FloatingButtonContentPolicy.clampText(text)
        guardedWrite("保存按钮文字失败") {
            settingsDao.setString(SettingsKeys.FLOATING_BUTTON_TEXT, clamped)
        }
    }

    /**
     * Set (or clear, with null/blank) the floating button's custom picture. The
     * URI must be a persisted content URI - the Settings screen takes the
     * persistable read permission before calling this.
     */
    fun setFloatingButtonImageUri(uri: String?) {
        val value = uri?.trim().orEmpty()
        guardedWrite("保存按钮图片失败") {
            settingsDao.setString(SettingsKeys.FLOATING_BUTTON_IMAGE_URI, value)
        }
    }

    /**
     * Set the floating button rest-state opacity in percent (5..100). The
     * write is debounced (~200ms): a slider drag fires one tick per frame,
     * and committing every tick would spam the database and invalidate every
     * settings flow (the whole Settings screen recomposes once per write).
     * The last value within the window always wins, so the live desktop
     * preview stays responsive.
     */
    /** 悬浮按钮大小：写库后会通过 [floatingButtonSize] 回流到按钮上（立即生效）。 */
    /** 壁纸音量 0–100 的防抖写库状态（拖动滑块时不该每一帧都写一次）。 */
    private var lastWrittenVideoSoundVolume = -1
    private var videoSoundVolumeWriteJob: Job? = null
    /** 上一次真正写进库的模糊强度（滑块防抖，见 [setBlurStrength]）。 */
    private var lastWrittenBlurStrength = -1
    private var blurStrengthWriteJob: Job? = null

    /** 「最近 N 张不重复」的防抖写库状态（同上）。 */
    private var lastWrittenRecentNoRepeat = -1
    private var recentNoRepeatWriteJob: Job? = null

    fun setFloatingButtonSize(dp: Int) {
        val clamped = dp.coerceIn(
            SettingsKeys.FLOATING_BUTTON_SIZE_MIN,
            SettingsKeys.FLOATING_BUTTON_SIZE_MAX,
        )
        viewModelScope.launch(Dispatchers.IO) {
            try {
                settingsDao.setString(SettingsKeys.FLOATING_BUTTON_SIZE, clamped.toString())
            } catch (e: Exception) {
                AppLog.w(TAG, "floating size write failed: ${e.javaClass.simpleName}")
            }
        }
    }

    fun setFloatingButtonAlpha(alpha: Int) {
        val clamped = alpha.coerceIn(SettingsKeys.FLOATING_BUTTON_ALPHA_MIN, 100)
        if (clamped == lastWrittenFloatingAlpha) return
        alphaWriteJob?.cancel()
        alphaWriteJob = viewModelScope.launch {
            try {
                delay(200)
                lastWrittenFloatingAlpha = clamped
                settingsDao.setString(SettingsKeys.FLOATING_BUTTON_ALPHA, clamped.toString())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLog.e(TAG, "保存按钮透明度失败", e)
            }
        }
    }

    /**
     * Create a group on the ViewModel scope and invoke [onCreated] with the
     * new id. Unlike a composition scope launch, the insert survives activity
     * recreation: a rotation mid-insert can no longer cancel it silently.
     */
    fun createGroupAndOpen(name: String, onCreated: (Long) -> Unit) =
        groupOps.createGroupAndOpen(name, onCreated)

    fun updateGroup(group: WallpaperGroup) = groupOps.updateGroup(group)

    fun deleteGroup(group: WallpaperGroup) = groupOps.deleteGroup(group)

    /**
     * Delete several groups at once (home screen multi-select).
     *
     * Each group's media ROWS go with it (the Room relation cascades) - the files
     * on the phone are untouched, exactly like the single-group delete.
     */
    fun deleteGroups(ids: Set<Long>) = groupOps.deleteGroups(ids)

    /**
     * Enable/disable several groups at once (home screen multi-select).
     *
     * One [WallpaperSwitchService.poke] at the end instead of one per group: the
     * timer loops only need to re-evaluate which groups may feed each screen, and
     * poking N times would restart those loops N times.
     */
    fun setGroupsEnabled(ids: Set<Long>, enabled: Boolean) =
        groupOps.setGroupsEnabled(ids, enabled)

    fun toggleGroupEnabled(groupId: Long, enabled: Boolean) =
        groupOps.toggleGroupEnabled(groupId, enabled)

    /**
     * Choose where this group's media may be shown: 桌面 / 锁屏 / 桌面和锁屏.
     * The home screen and the lock screen are switched independently, each from
     * the enabled groups that target it (Paperize-style dual screen).
     */
    fun setGroupTarget(groupId: Long, target: WallpaperTarget) =
        groupOps.setGroupTarget(groupId, target)

    /**
     * 分组独立间隔: [intervalMs] = 0 means "follow the screen's global
     * interval" (the default). Anything else makes this group due on its own
     * rhythm (see GroupPacing) - the timer wakes for whichever group is due
     * first, and the switch then only shows THIS group's media.
     */
    fun setGroupInterval(groupId: Long, intervalMs: Long) =
        groupOps.setGroupInterval(groupId, intervalMs)

    /**
     * 时间规则: the minutes-of-day window this group may be shown in
     * (-1 = 全天) + the weekday mask. Saved as ONE row update: two separate
     * read-modify-writes could overwrite each other (that made 时段 randomly
     * revert, see GroupController.setGroupActiveWindowAndDays).
     */
    fun setGroupActiveWindowAndDays(
        groupId: Long,
        fromMinute: Int,
        toMinute: Int,
        daysMask: Int,
    ) = groupOps.setGroupActiveWindowAndDays(groupId, fromMinute, toMinute, daysMask)

    /**
     * 分组素材类型: "" = 两者都切换, "IMAGE" = 仅图片, "MOTION" = 仅视频（含 GIF）.
     * 只影响这个分组的取图，桌面/锁屏各自的节奏与全局模式都不变。
     */
    fun setGroupMediaFilter(groupId: Long, filter: String) =
        groupOps.setGroupMediaFilter(groupId, filter)

    /**
     * 分组排序（时间正/倒序、视频/图片在前），见 [GroupController.setGroupSortOrder]。
     *
     * 改完立刻把当前分组的网格窗口重载一遍 —— 排序是 SQL 层的，不重查看不到变化。
     */
    fun setGroupSortOrder(groupId: Long, sortOrder: String) {
        groupOps.setGroupSortOrder(groupId, sortOrder) {
            // 落库之后再重载：只点一次就按新顺序排好。
            if (_selectedGroupId.value == groupId) {
                mediaWindow.reset()
                mediaWindow.load(groupId)
            }
        }
    }

    // --- 一键暂停（稍后切换）--- (restored after the accidental edit)

    fun snooze(durationMs: Long) {
        val safe = durationMs.coerceIn(60_000L, 7L * 24 * 60 * 60 * 1000)
        guardedWrite("暂停失败") {
            settingsDao.setLong(SettingsKeys.PAUSE_STARTED_AT, System.currentTimeMillis())
            settingsDao.setLong(SettingsKeys.PAUSE_UNTIL, System.currentTimeMillis() + safe)
            AppLog.d(TAG, "snooze: ${safe}ms")
            WallpaperSwitchService.poke(getApplication())
        }
    }

    /** 暂停到明天早上 8 点。 */
    fun snoozeUntilMorning() {
        val now = java.util.Calendar.getInstance()
        val target = java.util.Calendar.getInstance().apply {
            add(java.util.Calendar.DAY_OF_YEAR, 1)
            set(java.util.Calendar.HOUR_OF_DAY, 8)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        if (target.timeInMillis <= now.timeInMillis + 60_000L) {
            target.add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        pauseUntilAt(target.timeInMillis)
    }

    private fun pauseUntilAt(wallClockMs: Long) {
        guardedWrite("暂停失败") {
            settingsDao.setLong(SettingsKeys.PAUSE_STARTED_AT, System.currentTimeMillis())
            settingsDao.setLong(SettingsKeys.PAUSE_UNTIL, wallClockMs)
            AppLog.d(TAG, "pauseUntil: $wallClockMs")
            WallpaperSwitchService.poke(getApplication())
        }
    }

    fun resumeNow() {
        guardedWrite("继续失败") {
            settingsDao.setLong(SettingsKeys.PAUSE_UNTIL, 0L)
            AppLog.d(TAG, "resumeNow")
            WallpaperSwitchService.poke(getApplication())
        }
    }

    // --- 下一张预览 ---

    private val _previewImage = MutableStateFlow<WallpaperImage?>(null)
    val previewImage: StateFlow<WallpaperImage?> = _previewImage

    /**
     * 当前壁纸的主色调（ARGB；0 = 取不到，按"不染色"处理）。
     *
     * 卡片底色靠它随壁纸自动变化（见 HiUi.hiCardGradientColors），
     * 视频与纯黑白图取不到色时保持主题色不变。
     */
    private val _cardTint = MutableStateFlow(0)
    val cardTint: StateFlow<Int> = _cardTint
    private var cardTintJob: Job? = null
    private val _previewLoading = MutableStateFlow(false)
    val previewLoading: StateFlow<Boolean> = _previewLoading
    private val _previewVisible = MutableStateFlow(false)
    val previewVisible: StateFlow<Boolean> = _previewVisible
    /** 预览针对哪一块屏（HOME/LOCK）：确认时写回同一块。 */
    private val _previewSlot = MutableStateFlow(WallpaperTarget.SLOT_HOME)
    val previewSlot: StateFlow<String> = _previewSlot
    private var previewJob: Job? = null
    private var nextPreviewJob: Job? = null

    /** 预览下一张: read-only (no cursor move, no wallpaper write). */
    fun previewNext() {
        _previewVisible.value = true
        if (previewJob?.isActive == true) return
        // 必须**在 launch 之前**置位：协程体跑在 IO 线程（见下），不会像原来的
        // Main.immediate 那样内联执行到第一个挂起点。否则 _previewImage 还是 null 时，
        // 对话框会先命中"没有可预览的媒体"分支、闪一下再切 loading。
        _previewLoading.value = true
        // 和 refreshNextPreview 同一个理由：挑选收尾是全池 CPU 活，不能占主线程。
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                _previewImage.value = com.wallpaperswitcher.engine.NextPreview.nextHome(db)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "previewNext failed", e)
                _previewImage.value = null
            } finally {
                _previewLoading.value = false
            }
        }
    }

    /**
     * 首页内嵌的「下一张」预览：只取下一张是什么，不打开全屏预览、
     * 不动游标（[com.wallpaperswitcher.engine.NextPreview.nextHome] 是只读的）。
     *
     * 必须走 IO：这条路径不是"查一行"——它会读设置、取最近 N 张的 id 集合、按分组
     * 拉候选池，最后在 [com.wallpaperswitcher.engine.MediaPick.weightedPick] 里对整个
     * 池做一次 filter + 求和 + 抽取。Room 的 suspend 查询自己会切线程，但 weightedPick
     * 这类**纯 CPU** 的收尾落在调用方线程上；原来这里是 `viewModelScope.launch {}`
     * （= 主线程），于是首页每 5 秒往 UI 线程塞一次全池扫描，正好和滑动帧抢时间。
     * 「下一张」只是展示，不赶那几毫秒。
     */
    fun refreshNextPreview() {
        // 取消上一次（而不是直接 return）：启停分组后会立刻调用这里，
        // 若上一次计算还在跑就会被静默跳过，预览停留在旧候选池上。
        nextPreviewJob?.cancel()
        nextPreviewJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                _previewImage.value = com.wallpaperswitcher.engine.NextPreview.nextHome(db)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "refreshNextPreview failed", e)
            }
        }
    }

    /**
     * 每次**真的切换了**（引擎 / 手动 / 悬浮按钮 / 锁屏）就刷新首页「下一张」。
     *
     * 以前只靠首页那个 5 秒轮询，而且轮询还有三个前置条件（不在滚动、列表在顶部、
     * 预览对话框没开）：用悬浮按钮在别的 app 里连点几次再回首页，预览可能还是
     * 几张之前的。真机日志统计：90 次切换里有 39 次超过 6 秒没更新，最长一次
     * 直接没有下一条预览。
     *
     * `PICK_SEQ` 是"已应用切换"的单调计数器，任何一条切换路径成功后都会推进它
     * （见 SwitchExecutor / WallpaperApplier），所以它是"该刷新预览了"的最强信号。
     */
    init {
        // 卡片底色跟随当前壁纸：预览图一变就重新采样主色调（视频/黑白图给 0）。
        viewModelScope.launch {
            previewImage.collect { img ->
                cardTintJob?.cancel()
                val uri = img?.uri
                if (uri.isNullOrBlank() ||
                    img.mediaType.equals(com.wallpaperswitcher.engine.MediaTypes.VIDEO, ignoreCase = true)
                ) {
                    _cardTint.value = 0
                    return@collect
                }
                cardTintJob = viewModelScope.launch {
                    val sampled = com.wallpaperswitcher.engine.ImageTint.sample(getApplication(), uri)
                    // 换图很快时，旧图的取色结果不该覆盖新图
                    if (previewImage.value?.uri == uri) _cardTint.value = sampled
                }
            }
        }
        viewModelScope.launch {
            try {
                settingsDao.getValueFlow(SettingsKeys.PICK_SEQ)
                    .map { it?.trim()?.toLongOrNull() ?: 0L }
                    .distinctUntilChanged()
                    // 连点悬浮按钮时别每次都算：300ms 内的多次切换合并成一次。
                    .debounce(300)
                    .collect { refreshNextPreview() }
            } catch (_: Exception) {
            }
        }
    }

    fun dismissPreview() {
        _previewVisible.value = false
    }

    fun applyPreview() {
        val image = _previewImage.value
        _previewVisible.value = false
        if (image != null) setImageAsWallpaper(image)
    }

    // --- 回滚 / 下一张预览 ---

    /**
     * 「下一张预览」的带槽位版本：悬浮按钮长按时要按**那块屏**预览
     * （桌面走 HOME 的选择路径、锁屏走 LOCK 的），确认后写到同一块屏。
     */
    fun previewNextFor(slot: String) {
        _previewVisible.value = true
        _previewSlot.value = slot
        if (previewJob?.isActive == true) return
        // 同上：加载态在 launch 之前置位（IO 协程不会内联执行），挑选走 IO。
        _previewLoading.value = true
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                _previewImage.value = com.wallpaperswitcher.engine.NextPreview
                    .nextForSlot(db, slot)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "previewNextFor($slot) failed", e)
                _previewImage.value = null
            } finally {
                _previewLoading.value = false
            }
        }
    }

    /** 长按预览确认：把预览到的那张写到 [slot]（用户主动选，会重锚该屏定时）。 */
    fun applyPreviewTo(slot: String) {
        val image = _previewImage.value
        _previewVisible.value = false
        if (image == null) {
            AppLog.d(TAG, "applyPreviewTo($slot): nothing previewed")
            return
        }
        setImageAsWallpaper(image, slot)
    }

    /** 「最近显示」：这一屏（或两屏）最近显示过的媒体，新的在前。 */    suspend fun recentShown(limit: Int = 60, slot: String? = null): List<WallpaperImage> =
        withContext(Dispatchers.IO) {
            try {
                db.recentDao().recentMedia(slot, limit).map { it.image }
            } catch (e: Exception) {
                AppLog.w(TAG, "recentShown failed: ${e.javaClass.simpleName}")
                emptyList()
            }
        }

    /**
     * 「最近显示」带回滚需要的行级信息：媒体本体 + 哪块屏 + 什么时候显示的。
     *
     * 合并两屏（slot = null）时同一个 mediaId 可能出现两行（HOME/LOCK 各一次），
     * 去重交给调用方（它才知道要按屏分组还是只留最新）。
     */
    suspend fun recentShownRows(limit: Int = 60, slot: String? = null): List<RecentShownEntry> =
        withContext(Dispatchers.IO) {
            try {
                db.recentDao().recentMedia(slot, limit)
            } catch (e: Exception) {
                AppLog.w(TAG, "recentShownRows failed: ${e.javaClass.simpleName}")
                emptyList()
            }
        }

    // --- 存储与流量守门 ---

    /**
     * 存储占用统计（挂起，进页面时算一次）。
     *
     * 分三类是因为它们的清理方式完全不同：
     *  - `rss` / `online`：应用私有目录里下载的订阅源 / 在线源媒体，**可以**被清；
     *  - 相册 / 文件夹来源：只登记 uri，清不动也不该动。
     */
    suspend fun storageUsage(): StorageUsage = storage.usage()

    /**
     * 只统计、不删除：`files/rss`、`files/online` 里数据库已不再引用的文件有多少。
     *
     * 与 [cleanOrphanMedia] 共用同一套判断（引用集合 + 10 分钟保护期），所以界面上
     * 「可清理 280MB」和实际释放量不会对不上。
     */
    suspend fun measureOrphanMedia(): StorageCleanResult = storage.measureOrphans()

    /**
     * 清理"孤儿文件"：数据库里已经没有引用的订阅源 / 在线源下载文件。
     *
     * 复用启动时那次扫描的同一套判断（见
     * [com.wallpaperswitcher.engine.OwnedMediaCleaner]），先算大小再删，
     * 这样界面能告诉用户"释放了多少"，而不是只报"清理完成"。
     */
    suspend fun cleanOrphanMedia(): StorageCleanResult = storage.cleanOrphans()

    /**
     * 清理网盘目录浏览缓存（磁盘 + 内存索引），返回释放量。
     *
     * 必须连内存一起清：只删磁盘文件的话，已经读进内存的目录快照还会继续
     * 沿用，界面上会表现成「点了清理，进目录还是秒开」。
     */
    suspend fun clearOnlineBrowseCache(): StorageCleanResult {
        val result = storage.clearOnlineBrowseCache()
        invalidateOnlineBrowseCache(null)
        return result
    }

    // --- 在线壁纸源（设置里的内置选项） -------------------------------------

    /** 内置在线源对应的行（type/开关/上次结果），设置页按 order 列出。 */
    val onlineSources: StateFlow<List<com.wallpaperswitcher.data.OnlineSource>> =
        db.onlineSourceDao().observeAll()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), emptyList())

    fun setOnlineSourceEnabled(type: String, enabled: Boolean) {
        viewModelScope.launch {
            try {
                val app = getApplication<android.app.Application>()
                val updated =
                    com.wallpaperswitcher.engine.OnlineBuiltins.setEnabled(app, type, enabled)
                if (updated == null) {
                    _toastMessage.emit(str(R.string.online_error_unknown))
                    return@launch
                }
                if (enabled) {
                    com.wallpaperswitcher.engine.OnlineSourceScheduler.schedule(app, updated)
                    com.wallpaperswitcher.engine.OnlineSourceScheduler.refreshNow(app, updated.id)
                    _toastMessage.emit(str(R.string.settings_online_source_started, updated.name))
                } else {
                    com.wallpaperswitcher.engine.OnlineSourceScheduler.cancel(app, updated.id)
                }
            } catch (_: Throwable) {
                _toastMessage.emit(str(R.string.online_error_unknown))
            }
        }
    }

    /** 「立即更新」：所有已开启的内置源各排一次一次性任务（不受间隔限制）。 */
    fun refreshOnlineSources() {
        viewModelScope.launch {
            val app = getApplication<android.app.Application>()
            val enabled = try {
                db.onlineSourceDao().getEnabled()
            } catch (_: Throwable) {
                emptyList()
            }.let { com.wallpaperswitcher.engine.OnlineBuiltins.builtinEnabled(it) }
            if (enabled.isEmpty()) {
                _toastMessage.emit(str(R.string.settings_online_source_none))
                return@launch
            }
            enabled.forEach {
                com.wallpaperswitcher.engine.OnlineSourceScheduler.refreshNow(app, it.id)
            }
            _toastMessage.emit(str(R.string.settings_online_source_refreshing))
        }
    }

    // --- 自定义网盘来源（WebDAV） --------------------------------------------

    /**
     * 用户自己添加的网盘来源。内置源（Bing/NASA/图站）不在这里 —— 它们的开关在
     * [onlineSources] 里由 OnlineBuiltins 管。
     */
    val customOnlineSources: StateFlow<List<com.wallpaperswitcher.data.OnlineSource>> =
        db.onlineSourceDao().observeAll()
            .map { list ->
                // WebDAV 和 SMB 都是"网上邻居"：同一个浏览页、同一套目录缓存。
                list.filter {
                    it.type == com.wallpaperswitcher.data.OnlineSource.TYPE_WEBDAV ||
                        it.type == com.wallpaperswitcher.data.OnlineSource.TYPE_SMB
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), emptyList())

    /**
     * 新建/更新一个网盘来源。
     *
     * @param id 0 = 新建；>0 = 更新
     * @param password 空字符串 = **保持原口令密文**（编辑时不必重输密码）
     * @return 保存后的 source id（0 = 失败）
     */
    suspend fun saveOnlineSource(
        id: Long,
        type: String,
        name: String,
        baseUrl: String,
        path: String,
        username: String,
        password: String,
        intervalMinutes: Int,
        keepCount: Int,
        wifiOnly: Boolean,
        chargingOnly: Boolean,
        enabled: Boolean,
    ): Long = try {
        val dao = db.onlineSourceDao()
        val existing = if (id > 0L) dao.getById(id) else null
        val cipher = when {
            password.isNotEmpty() ->
                // 加密失败（Keystore 不可用，清除数据后偶发）→ null：
                // 直接抛错让上层提示"密码保存失败，请重试"，
                // 而不是静默存一个空密码、之后被服务端报成"账号密码错误"。
                com.wallpaperswitcher.engine.OnlineSecretStore.encryptOrNull(password)
                    ?: throw IllegalStateException("credential_store_failed")
            existing != null -> existing.passwordCipher
            else -> ""
        }
        val row = (existing ?: com.wallpaperswitcher.data.OnlineSource(type = type)).copy(
            type = type,
            name = name.trim().ifEmpty { baseUrl.trim() },
            enabled = enabled,
            webdavUrl = baseUrl.trim(),
            webdavPath = path.trim(),
            username = username.trim(),
            passwordCipher = cipher,
            intervalMinutes = com.wallpaperswitcher.engine.OnlineSourceRules
                .normalizeIntervalMinutes(intervalMinutes),
            keepCount = com.wallpaperswitcher.engine.OnlineSourceRules
                .normalizeKeepCount(keepCount),
            wifiOnly = wifiOnly,
            chargingOnly = chargingOnly,
        )
        val newId = if (existing == null) dao.insert(row) else {
            dao.update(row)
            row.id
        }
        // 开关状态决定调度：开 → 排周期 + 立刻跑一次；关 → 取消。
        val app = getApplication<android.app.Application>()
        if (enabled) {
            com.wallpaperswitcher.engine.OnlineSourceScheduler.schedule(app, row.copy(id = newId))
            com.wallpaperswitcher.engine.OnlineSourceScheduler.refreshNow(app, newId)
        } else {
            com.wallpaperswitcher.engine.OnlineSourceScheduler.cancel(app, newId)
        }
        newId
    } catch (e: Exception) {
        AppLog.w(TAG, "saveOnlineSource failed", e)
        0L
    }

    /** 删除一个网盘来源：调度取消 + 行删除（文件由下一次清理任务回收）。 */
    suspend fun deleteOnlineSource(id: Long) {
        if (id <= 0L) return
        try {
            com.wallpaperswitcher.engine.OnlineSourceScheduler
                .cancel(getApplication(), id)
            db.onlineSourceDao().delete(id)
        } catch (e: Exception) {
            AppLog.w(TAG, "deleteOnlineSource failed", e)
        }
    }

    /** 「立即更新」单个来源。 */
    fun refreshOnlineSource(id: Long) {
        if (id <= 0L) return
        com.wallpaperswitcher.engine.OnlineSourceScheduler.refreshNow(getApplication(), id)
    }

    /** 「测试连接」：只探测，不写库（只支持 WebDAV）。 */
    internal suspend fun testOnlineSource(
        baseUrl: String,
        path: String,
        username: String,
        password: String,
    ): com.wallpaperswitcher.engine.OnlineProbe.Result {
        // SMB（网上邻居）没有 HTTP 探针：列一次目录，能列出来就是通的。
        if (com.wallpaperswitcher.engine.SmbClient.isSmb(baseUrl)) {
            return try {
                val base = com.wallpaperswitcher.engine.SmbClient.normalizeBase(baseUrl)
                    ?: return com.wallpaperswitcher.engine.OnlineProbe.Result(false, "bad_url")
                val entries = com.wallpaperswitcher.engine.SmbClient.list(
                    base, path.trim().trim('/'), username, password,
                )
                val media = entries.count {
                    !it.isDir && com.wallpaperswitcher.engine.SmbBrowser
                        .mediaTypeOf(it.name, false).isNotEmpty()
                }
                com.wallpaperswitcher.engine.OnlineProbe.Result(true, "ok", media)
            } catch (e: com.wallpaperswitcher.engine.SmbClient.SmbBrowseException) {
                com.wallpaperswitcher.engine.OnlineProbe.Result(false, e.reason)
            } catch (t: Throwable) {
                com.wallpaperswitcher.engine.OnlineProbe.Result(false, "network")
            }
        }
        return com.wallpaperswitcher.engine.OnlineProbe.testWebDav(baseUrl, path, username, password)
    }

    /**
     * WebDAV / HTTP 条目的缩略图（浏览网格与列表用）：下载 → 缩成 512px → 落盘缓存。
     *
     * 不把 URL 直接交给 Coil 的原因见 [com.wallpaperswitcher.engine.OnlineThumbs]：
     * 网盘没有缩略图接口，交给 Coil 就是每格拉一张 3~9 MB 的原图。
     * 认证头由界面传进来（已按源算好），省一次数据库查询。
     */
    internal suspend fun loadOnlineThumb(
        sourceId: Long,
        entry: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
        headers: Map<String, String>,
    ): java.io.File? = com.wallpaperswitcher.engine.OnlineThumbs.load(
        getApplication(), sourceId, entry, headers,
    )

    /**
     * 查看器：本地已经有的 512px 小图（**不联网**）。点开先拿它上屏，避免黑屏。
     */
    internal suspend fun peekOnlineThumb(
        sourceId: Long,
        entry: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
    ): java.io.File? = withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.wallpaperswitcher.engine.OnlineThumbs.peek(getApplication(), sourceId, entry)
    }

    /**
     * 查看器：2048px 大图。
     *
     * 第一次仍要下原图（网盘没有缩略图接口，这是物理下限），但会缩成 2048 落盘，
     * 之后再看同一张是纯本地读盘；断流走 [com.wallpaperswitcher.engine.OnlineThumbs]
     * 的分段续传，不会从头重来。
     */
    internal suspend fun loadOnlineFullThumb(
        sourceId: Long,
        entry: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
        headers: Map<String, String>,
    ): java.io.File? = com.wallpaperswitcher.engine.OnlineThumbs.load(
        getApplication(), sourceId, entry, headers,
        maxPx = 2048,
        quality = 90,
    )

    /**
     * SMB 条目的缩略图（浏览网格用）：下载 → 缩小 → 缓存，返回本地文件。
     *
     * 走这里而不是把凭据交给 UI：密码解密的唯一入口仍然在 ViewModel 里。
     */
    internal suspend fun loadSmbThumb(
        sourceId: Long,
        entry: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
    ): java.io.File? {
        val source = try {
            db.onlineSourceDao().getById(sourceId)
        } catch (_: Throwable) {
            null
        } ?: return null
        if (source.type != com.wallpaperswitcher.data.OnlineSource.TYPE_SMB) return null
        val password = try {
            com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
        } catch (_: Throwable) {
            ""
        }
        // 视频没有"缩略图文件"可下：抓首帧（MediaMetadataRetriever + SMB 随机读）。
        return if (entry.mediaType == com.wallpaperswitcher.engine.MediaTypes.VIDEO) {
            com.wallpaperswitcher.engine.SmbVideoThumbs.load(
                getApplication(), sourceId, source, password, entry,
            )
        } else {
            com.wallpaperswitcher.engine.SmbThumbs.load(
                getApplication(), sourceId, source, password, entry,
            )
        }
    }

    /**
     * 查看器用的 SMB 大图（2048px，缓存在 `cacheDir/smb-thumbs`）。
     *
     * 查看器不能把 `smb://` 直接交给 Coil：那是 SMB 协议，Coil 只认 http/file。
     */
    internal suspend fun loadSmbFullThumb(
        sourceId: Long,
        entry: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
    ): java.io.File? {
        val source = try {
            db.onlineSourceDao().getById(sourceId)
        } catch (_: Throwable) {
            null
        } ?: return null
        if (source.type != com.wallpaperswitcher.data.OnlineSource.TYPE_SMB) return null
        val password = try {
            com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
        } catch (_: Throwable) {
            ""
        }
        return com.wallpaperswitcher.engine.SmbThumbs.loadFull(
            getApplication(), sourceId, source, password, entry,
        )
    }

    /** 某个来源的已解密口令（SMB 视频播放要拿它建 DataSource）。 */
    internal suspend fun onlineSourcePassword(sourceId: Long): String? {
        val source = try {
            db.onlineSourceDao().getById(sourceId)
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
        } catch (_: Throwable) {
            null
        }
    }

    /** 一个来源的下载统计：条目数 + 总字节。 */
    data class OnlineSourceStat(val items: Int, val bytes: Long)

    private val _onlineSourceStats = MutableStateFlow<Map<Long, OnlineSourceStat>>(emptyMap())
    val onlineSourceStats: StateFlow<Map<Long, OnlineSourceStat>> = _onlineSourceStats

    /**
     * 重算各来源的下载统计：扫 `filesDir/online/<sourceId>/`，一次遍历同时得到
     * 条目数与字节数（列表里显示「12 项 · 1.2 GB」）。
     *
     * 为什么不查库：`wallpaper_images` 没有 size 列，而下载文件本来就按来源分目录，
     * 扫目录最准确也最便宜（每个来源几百个文件，毫秒级）。
     */
    fun refreshOnlineSourceStats(ids: List<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val root = java.io.File(
                getApplication<android.app.Application>().filesDir, "online",
            )
            val map = HashMap<Long, OnlineSourceStat>(ids.size)
            for (id in ids) {
                val dir = java.io.File(root, id.toString())
                var items = 0
                var bytes = 0L
                if (dir.isDirectory) {
                    dir.walkTopDown().forEach { f ->
                        if (f.isFile) {
                            items++
                            bytes += f.length()
                        }
                    }
                }
                map[id] = OnlineSourceStat(items, bytes)
            }
            _onlineSourceStats.value = map
        }
    }
    /** WebDAV 浏览页显示方式："grid" | "list"。 */
    val webdavViewMode: StateFlow<String> =
        settingsDao.getValueFlow(SettingsKeys.WEBDAV_VIEW_MODE)
            // 注意方向：只有明确存了 "grid" 才算网格，**null（从没设置过）落到列表**。
            // 反过来写（"list" 才算列表、其余都算网格）会让新装/升级后首次进入
            // 浏览页直接是网格 —— 那时界面还是老的，用户会以为"没重构"。
            .map { if (it == "grid") "grid" else "list" }
            // 默认列表：大目录（两千条那种）在列表下更流畅，也更好扫名字/大小/时间；
            // 用户手动切到网格后会一直记住（设置里持久化）。
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), "list")


    /** 浏览页目录内容的排序（token，见 [com.wallpaperswitcher.data.OnlineEntrySort]）。 */
    val webdavEntrySort: StateFlow<String> =
        settingsDao.getValueFlow(SettingsKeys.WEBDAV_ENTRY_SORT)
            .map { com.wallpaperswitcher.data.OnlineEntrySort.parse(it).token }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS),
                com.wallpaperswitcher.data.OnlineEntrySort.DEFAULT.token,
            )

    fun setWebdavEntrySort(token: String) {
        guardedWrite("保存排序方式失败") {
            settingsDao.setString(
                SettingsKeys.WEBDAV_ENTRY_SORT,
                com.wallpaperswitcher.data.OnlineEntrySort.parse(token).token,
            )
        }
    }

    /**
     * 浏览页是否显示隐藏项（点开头：`.piko`、`.thumbnails` 这类系统目录）。
     *
     * 默认不显示。过滤放在界面层而不是列表解析层：磁盘缓存里照旧留着这些条目，
     * 用户在这个开关上一开一关就立刻生效，不需要重新联网拉目录。
     */
    val webdavShowHidden: StateFlow<Boolean> =
        settingsDao.getValueFlow(SettingsKeys.WEBDAV_SHOW_HIDDEN)
            .map { it == "1" || it == "true" }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)

    fun setWebdavShowHidden(enabled: Boolean) {
        guardedWrite("保存隐藏项设置失败") {
            settingsDao.setString(SettingsKeys.WEBDAV_SHOW_HIDDEN, if (enabled) "1" else "0")
        }
    }

    fun setWebdavViewMode(mode: String) {
        guardedWrite("保存视图方式失败") {
            settingsDao.setString(SettingsKeys.WEBDAV_VIEW_MODE, if (mode == "list") "list" else "grid")
        }
    }

    /**
     * 浏览网盘一层目录（浏览页用）。失败时返回 failure，带上稳定原因码，
     * 由 UI 决定怎么显示（空目录与"连不上"必须能区分）。
     */
    /**
     * 目录列表缓存：`sourceId|path` → (时间戳, 条目)。
     *
     * WebDAV 每次 PROPFIND 都要一次往返 + XML 解析，返回上一级/来回切目录时特别慢。
     * 这里按 TTL 命中缓存：第一次进目录照常联网，**返回上一级**或短时间内重复进入
     * 直接复用，列表瞬间出来。TTL 到期后静默刷新，内容不会长期陈旧。
     */
    private val browseCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>>>()

    /** 索引新鲜度：超过 6 小时就后台重爬（旧列表仍然先给界面用）。 */
    private val ONLINE_INDEX_MAX_AGE_MS = 6L * 60 * 60 * 1000

    /** 爬索引时同时发几个目录请求（网盘延迟高，串行等于不可用）。 */
    private val ONLINE_INDEX_CONCURRENCY = 10

    /** 索引上限：目录数与条目数（超大网盘也不能把内存吃光）。 */
    /** 索引推进的推送节流：每爬完一个目录最多 150ms 推一次给界面。 */
    private val ONLINE_INDEX_PUBLISH_GAP_MS = 150L

    /** 边爬边落盘的间隔：中途被杀也能留下能用的索引，不必从头再来。 */
    private val ONLINE_INDEX_PARTIAL_SAVE_GAP_MS = 8_000L

    private val ONLINE_INDEX_MAX_DIRS = 400
    private val ONLINE_INDEX_MAX_ENTRIES = 20000

    private fun browseCacheKey(sourceId: Long, path: String) = "$sourceId|$path"

    /**
     * 目录列表的**磁盘**缓存（进程重启后仍然有效，见 [com.wallpaperswitcher.engine.OnlineBrowseCache]）。
     *
     * 只有内存缓存时，退出 App 再进来每个目录都要重新 PROPFIND —— 目录多的网盘
     * 就要等很久。现在内存没命中时先读磁盘，命中就立刻出列表，再在后台静默刷新。
     */
    private val browseDisk by lazy {
        com.wallpaperswitcher.engine.OnlineBrowseCache(
            java.io.File(getApplication<android.app.Application>().filesDir, "online_browse")
        )
    }

    /** 同一个目录的后台刷新节流（磁盘命中时用，避免来回切目录反复联网）。 */
    private val browseRevalidatedAt =
        java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 后台刷新返回的目录列表（UI 收到后把"静默刷新"的结果画上去）。 */
    data class BrowseRefreshed(
        val sourceId: Long,
        val path: String,
        val entries: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>,
    )

    /** 上一次预热的时刻（WebDAV 页面反复进出时不重复预热）。 */
    private val browseWarmedAt = java.util.concurrent.atomic.AtomicLong(0L)

    private val _browseRefreshed =
        kotlinx.coroutines.flow.MutableSharedFlow<BrowseRefreshed>(extraBufferCapacity = 16)
    val browseRefreshed: kotlinx.coroutines.flow.SharedFlow<BrowseRefreshed> =
        _browseRefreshed.asSharedFlow()

    /** 手动让某个源的缓存失效（编辑源、下拉刷新时调）：内存和磁盘一起清。 */
    fun invalidateOnlineBrowseCache(sourceId: Long? = null) {
        if (sourceId == null) {
            browseCache.clear()
            browseRevalidatedAt.clear()
        } else {
            browseCache.keys.removeAll { it.startsWith("$sourceId|") }
            browseRevalidatedAt.keys.removeAll { it.startsWith("$sourceId|") }
        }
        try {
            browseDisk.clear(sourceId)
        } catch (t: Throwable) {
            AppLog.w(TAG, "clear browse cache failed", t)
        }
    }

    internal suspend fun browseOnlineSource(
        sourceId: Long,
        path: String,
    ): Result<List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>> {
        val key = browseCacheKey(sourceId, path)
        val now = System.currentTimeMillis()
        browseCache[key]?.let { cached ->
            if (now - cached.first < BROWSE_CACHE_TTL_MS) {
                AppLog.d(TAG, "browse: mem hit $path (${cached.second.size} entries)")
                return Result.success(cached.second)
            }
        }
        // ① 内存没有 / 过期 → 先看磁盘：命中就立刻返回，界面不用等联网。
        val disk = try {
            browseDisk.get(sourceId, path)
        } catch (t: Throwable) {
            AppLog.w(TAG, "browse disk cache read failed", t)
            null
        }
        if (disk != null && disk.entries.isNotEmpty()) {
            browseCache[key] = disk.fetchedAtMs to disk.entries
            AppLog.d(
                TAG,
                "browse: disk hit $path (${disk.entries.size} entries, " +
                    "age=${(now - disk.fetchedAtMs) / 1000}s)"
            )
            revalidateBrowseInBackground(sourceId, path, disk.entries)
            return Result.success(disk.entries)
        }
        // ② 都没有 → 联网（第一次进这个目录）。
        return try {
            val startedAt = System.currentTimeMillis()
            val entries = loadBrowseEntries(sourceId, path)
            rememberBrowseListing(sourceId, path, entries)
            AppLog.d(
                TAG,
                "browse: net $path (${entries.size} entries, " +
                    "${System.currentTimeMillis() - startedAt}ms)"
            )
            Result.success(entries)
        } catch (t: Throwable) {
            AppLog.w(TAG, "browseOnlineSource failed", t)
            // 网络失败时，宁可给一份稍旧的缓存，也不要让用户看到"读取失败"。
            val stale = browseCache[key]
            if (stale != null) Result.success(stale.second) else Result.failure(t)
        }
    }

    /**
     * 预热目录缓存：WebDAV 页面一打开就把各源的**根目录**静默拉一遍。
     *
     * 目的：连"第一次点开"也不用等。根目录通常只有几百毫秒到两三秒，
     * 而浏览对话框打开时就直接命中内存/磁盘。
     *
     * 规则：
     *  - 内存里还是新鲜的（< [BROWSE_CACHE_TTL_MS]）→ 跳过；
     *  - 磁盘里有 → 走一次静默刷新（自带 30s 节流，不额外打服务端）；
     *  - 什么都没有 → 联网拉一次并写进两级缓存。
     * 整体 [BROWSE_WARM_GAP_MS] 内只跑一次，来回切 tab 不会反复联网。
     */
    fun warmOnlineBrowseCache() {
        val now = System.currentTimeMillis()
        // 节流：CAS 抢到"上一次预热时刻"的那次才真正去联网，其余直接返回。
        while (true) {
            val last = browseWarmedAt.get()
            if (now - last < BROWSE_WARM_GAP_MS) return
            if (browseWarmedAt.compareAndSet(last, now)) break
        }
        viewModelScope.launch(Dispatchers.IO) {
            val sources = try {
                db.onlineSourceDao().observeAll().first()
                    .filter {
                        it.type == com.wallpaperswitcher.data.OnlineSource.TYPE_WEBDAV ||
                            it.type == com.wallpaperswitcher.data.OnlineSource.TYPE_SMB
                    }
            } catch (t: Throwable) {
                AppLog.d(TAG, "browse warm: list sources failed: ${t.message}")
                return@launch
            }
            for (source in sources) {
                val key = browseCacheKey(source.id, "/")
                val fresh = browseCache[key]?.let {
                    System.currentTimeMillis() - it.first < BROWSE_CACHE_TTL_MS
                } == true
                if (fresh) continue
                val disk = try {
                    browseDisk.get(source.id, "/")
                } catch (_: Throwable) {
                    null
                }
                if (disk != null && disk.entries.isNotEmpty()) {
                    browseCache[key] = disk.fetchedAtMs to disk.entries
                    revalidateBrowseInBackground(source.id, "/", disk.entries)
                    continue
                }
                try {
                    val entries = loadBrowseEntries(source.id, "/")
                    rememberBrowseListing(source.id, "/", entries)
                    AppLog.d(
                        TAG,
                        "browse: warmed root of source ${source.id} (${entries.size} entries)",
                    )
                } catch (t: Throwable) {
                    AppLog.d(TAG, "browse: warm failed for source ${source.id}: ${t.message}")
                }
            }
        }
    }

    /** 真正联网列一层目录（认证 / 密码失效的判断都在这里）。 */
    private suspend fun loadBrowseEntries(
        sourceId: Long,
        path: String,
    ): List<com.wallpaperswitcher.engine.OnlineBrowser.Entry> {
        val source = db.onlineSourceDao().getById(sourceId)
            ?: throw IllegalStateException("missing_source")
        // 存过密码却解不出来（清除数据 / 换机恢复）→ 直接报"密码已失效"。
        // 以前会把空密码发过去，服务端 401，界面显示"账号或密码错误"，
        // 用户永远猜不到其实是本地密钥丢了。
        if (com.wallpaperswitcher.engine.OnlineSecretStore
                .isCredentialLost(source.passwordCipher)
        ) {
            throw IllegalStateException("credential_lost")
        }
        val password =
            com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
        return com.wallpaperswitcher.engine.OnlineBrowser.list(source, password, path)
    }

    /** 把一份新列表写进内存 + 磁盘缓存（内存里保留最近 60 个目录）。 */
    private fun rememberBrowseListing(
        sourceId: Long,
        path: String,
        entries: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>,
    ) {
        val at = System.currentTimeMillis()
        browseCache[browseCacheKey(sourceId, path)] = at to entries
        if (browseCache.size > 60) {
            browseCache.entries
                .sortedBy { it.value.first }
                .take(browseCache.size - 60)
                .forEach { browseCache.remove(it.key) }
        }
        try {
            browseDisk.put(
                sourceId,
                path,
                com.wallpaperswitcher.engine.OnlineBrowseCache.Snapshot(at, entries),
            )
        } catch (t: Throwable) {
            AppLog.w(TAG, "browse disk cache write failed", t)
        }
    }

    /**
     * 磁盘命中后的静默刷新（stale-while-revalidate）。
     *
     * 界面已经拿到缓存列表了，这里只是把服务端的最新状态补上：拿到结果就更新
     * 两级缓存，**内容真的变了**才通过 [browseRefreshed] 通知界面重绘
     * （避免列表在用户眼前闪一下又变回原样）。
     *
     * 同一个目录 [BROWSE_REVALIDATE_GAP_MS] 内只刷一次：来回切目录不会反复联网。
     */
    private fun revalidateBrowseInBackground(
        sourceId: Long,
        path: String,
        shown: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>,
    ) {
        val key = browseCacheKey(sourceId, path)
        val now = System.currentTimeMillis()
        val last = browseRevalidatedAt[key] ?: 0L
        if (now - last < BROWSE_REVALIDATE_GAP_MS) return
        browseRevalidatedAt[key] = now
        viewModelScope.launch(Dispatchers.IO) {
            val fetched = try {
                loadBrowseEntries(sourceId, path)
            } catch (t: Throwable) {
                // 静默刷新失败：继续用缓存，不打扰用户（下次进目录再试）。
                AppLog.d(TAG, "browse revalidate failed: ${t.message}")
                return@launch
            }
            rememberBrowseListing(sourceId, path, fetched)
            if (fetched != shown) {
                _browseRefreshed.tryEmit(BrowseRefreshed(sourceId, path, fetched))
            }
        }
    }

    // ─────────────────── 全盘搜索索引 ───────────────────

    /**
     * 某个来源的搜索索引状态。
     *
     * [entries] 是**整个来源**（配置目录及所有子目录）里已经爬到的条目；界面拿它
     * 在本地做子串过滤，所以输入即出结果，不用每敲一个字都发一次请求。
     */
    data class OnlineIndexState(
        val entries: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry> = emptyList(),
        val scannedDirs: Int = 0,
        val queuedDirs: Int = 0,
        val running: Boolean = false,
        val complete: Boolean = false,
        val updatedAtMs: Long = 0L,
    )

    private val _onlineIndex = kotlinx.coroutines.flow.MutableStateFlow(
        emptyMap<Long, OnlineIndexState>()
    )
    val onlineIndex: kotlinx.coroutines.flow.StateFlow<Map<Long, OnlineIndexState>> =
        _onlineIndex.asStateFlow()

    /** 索引爬取任务：key = "sourceId|scope"（同一范围不会并发爬两次）。 */
    private val onlineIndexJobs =
        java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    private val onlineIndexStore by lazy {
        com.wallpaperswitcher.engine.OnlineSearchIndex(
            java.io.File(getApplication<android.app.Application>().filesDir, "online_index")
        )
    }

    /** 已爬过的范围（内存记录）：key = "sourceId|scope"，值 = 完成时间。 */
    private val onlineIndexScopes =
        java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 确保**某个范围**的索引可用：内存 → 磁盘 → 后台重爬。
     *
     * [scope] 是相对来源根的目录路径（`/` = 整个来源）。搜索是按范围做的：在子目录里
     * 搜就只爬这个目录**及其子目录**——要爬的目录少一两个数量级，首屏结果自然更快，
     * 也不会为了搜一个文件夹去爬整盘。
     *
     * 磁盘那份只是"先给点东西看"：内存里已有条目时直接开爬，不阻塞界面。
     */
    fun ensureOnlineIndex(sourceId: Long, scope: String = "/", prefetch: Boolean = false) {
        val normalized = normalizeIndexScope(scope)
        val key = "$sourceId|$normalized"
        val now = System.currentTimeMillis()
        if (now - (onlineIndexScopes[key] ?: 0L) < ONLINE_INDEX_MAX_AGE_MS) return
        if (onlineIndexJobs[key]?.isActive == true) return
        if (prefetch) {
            // 预建是"顺手做的好事"，不能变成负担：
            // ① 已经在爬别的范围就先算了（避免多个爬取同时打服务器）；
            // ② 计费网络（移动数据 / 热点）不预建，等用户真的搜索时再爬。
            if (onlineIndexJobs.values.any { it.isActive }) return
            if (isMeteredNetwork()) return
        }
        onlineIndexJobs[key] = viewModelScope.launch(Dispatchers.IO) {
            if (_onlineIndex.value[sourceId]?.entries.isNullOrEmpty()) {
                val snapshot = try {
                    onlineIndexStore.load(sourceId)
                } catch (t: Throwable) {
                    AppLog.w(TAG, "index: disk read failed", t)
                    null
                }
                if (snapshot != null && snapshot.entries.isNotEmpty()) {
                    _onlineIndex.update {
                        it + (sourceId to OnlineIndexState(
                            entries = snapshot.entries,
                            complete = snapshot.complete,
                            updatedAtMs = snapshot.updatedAtMs,
                        ))
                    }
                }
            }
            crawlOnlineIndex(sourceId, normalized)
            onlineIndexScopes[key] = System.currentTimeMillis()
        }
    }

    /** 当前网络是否计费（移动数据 / 热点）：预建索引据此决定要不要跑。 */
    private fun isMeteredNetwork(): Boolean = try {
        val cm = getApplication<android.app.Application>()
            .getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager
        cm?.isActiveNetworkMetered ?: true
    } catch (_: Throwable) {
        // 拿不到网络状态时按"计费"处理：宁可不预建，也不偷跑流量。
        true
    }

    /** 统一范围写法：`"" `/`"/"` → `/`；其余补上前导斜杠、去掉尾部斜杠。 */
    private fun normalizeIndexScope(scope: String): String {
        val trimmed = scope.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        return "/" + trimmed.trim('/')
    }

    /**
     * 爬一个范围的索引。
     *
     * ① 先试 `PROPFIND Depth: infinity`（一次请求拿整棵子树，支持时 1~3 秒结束）；
     * ② 不支持就并发 worker 池 BFS（没有"波"的栅栏，10 个 worker 谁空谁领活）。
     */
    private suspend fun crawlOnlineIndex(sourceId: Long, scope: String) {
        val source = db.onlineSourceDao().getById(sourceId) ?: return
        val password = try {
            com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
        } catch (t: Throwable) {
            AppLog.w(TAG, "index: decrypt failed", t)
            ""
        }
        val root = if (scope == "/") {
            "/" + source.webdavPath.trim().trim('/')
        } else {
            scope
        }
        val known = LinkedHashMap<String, com.wallpaperswitcher.engine.OnlineBrowser.Entry>()
        // 冷启动种子：内存里已经拉过的目录（当前这一层 + 之前走过的层级）先塞进去，
        // 搜索框一打开就能命中这些内容，不用等索引从根目录慢慢爬过来。
        for ((cacheKey, cached) in browseCache) {
            if (!cacheKey.startsWith("$sourceId|")) continue
            for (entry in cached.second) {
                known[entry.path] = entry
            }
        }
        for (entry in browseDisk.allEntries(sourceId)) {
            known[entry.path] = entry
        }
        for (entry in _onlineIndex.value[sourceId]?.entries.orEmpty()) {
            known[entry.path] = entry
        }

        val lock = Any()
        var scanned = 0
        var lastPublishAt = 0L
        var lastSavedAt = System.currentTimeMillis()

        fun publish(running: Boolean, complete: Boolean) {
            val snapshot = synchronized(lock) { known.values.toList() }
            val dirs = synchronized(lock) { scanned }
            _onlineIndex.update {
                it + (sourceId to OnlineIndexState(
                    entries = snapshot,
                    scannedDirs = dirs,
                    queuedDirs = 0,
                    running = running,
                    complete = complete,
                    updatedAtMs = System.currentTimeMillis(),
                ))
            }
        }

        fun saveIndex(complete: Boolean) {
            val snapshot = synchronized(lock) { known.values.toList() }
            onlineIndexStore.save(
                sourceId,
                com.wallpaperswitcher.engine.OnlineSearchIndex.Snapshot(
                    entries = snapshot,
                    updatedAtMs = System.currentTimeMillis(),
                    complete = complete,
                ),
            )
        }

        publish(running = true, complete = false)
        val startedAt = System.currentTimeMillis()

        // ① 首选：Depth: infinity —— 一次请求拿整棵子树。
        val fast = try {
            com.wallpaperswitcher.engine.OnlineBrowser.listRecursiveFast(
                source, password, root, ONLINE_INDEX_MAX_ENTRIES,
            )
        } catch (t: Throwable) {
            AppLog.w(TAG, "index: infinity failed", t)
            null
        }
        if (!fast.isNullOrEmpty()) {
            synchronized(lock) {
                for (entry in fast) known[entry.path] = entry
            }
            publish(running = false, complete = true)
            saveIndex(complete = true)
            AppLog.d(
                TAG,
                "index: infinity $root (${known.size} entries, " +
                    "${System.currentTimeMillis() - startedAt}ms)",
            )
            return
        }

        // ② 回退：并发爬（worker 池 + 无界队列）。
        val visited = HashSet<String>()
        val pending = java.util.concurrent.atomic.AtomicInteger(0)
        val channel = kotlinx.coroutines.channels.Channel<String>(
            kotlinx.coroutines.channels.Channel.UNLIMITED
        )
        fun enqueue(dir: String) {
            pending.incrementAndGet()
            channel.trySend(dir)
        }
        visited.add(root)
        enqueue(root)
        try {
            kotlinx.coroutines.coroutineScope {
                repeat(ONLINE_INDEX_CONCURRENCY) {
                    launch {
                        for (dir in channel) {
                            val listed = runCatching {
                                // 爬索引用 1 次尝试：打不开的目录跳过就行，
                                // 别为它卡住 3 次重试（每次 0.8s/1.6s 退避）。
                                com.wallpaperswitcher.engine.OnlineBrowser.list(
                                    source, password, dir, attempts = 1
                                )
                            }
                            val entries = listed.getOrNull()
                            if (entries != null) {
                                synchronized(lock) {
                                    for (entry in entries) {
                                        if (known.size < ONLINE_INDEX_MAX_ENTRIES) {
                                            known[entry.path] = entry
                                        }
                                        if (entry.isDir && visited.add(entry.path)) {
                                            pending.incrementAndGet()
                                            channel.trySend(entry.path)
                                        }
                                    }
                                    scanned++
                                }
                            } else {
                                synchronized(lock) { scanned++ }
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastPublishAt >= ONLINE_INDEX_PUBLISH_GAP_MS) {
                                lastPublishAt = now
                                publish(running = true, complete = false)
                            }
                            // 边爬边落盘：中途退出/被杀，下次打开也有一份能用的索引。
                            if (now - lastSavedAt >= ONLINE_INDEX_PARTIAL_SAVE_GAP_MS) {
                                lastSavedAt = now
                                saveIndex(complete = false)
                            }
                            val capped = synchronized(lock) {
                                scanned >= ONLINE_INDEX_MAX_DIRS ||
                                    known.size >= ONLINE_INDEX_MAX_ENTRIES
                            }
                            if (capped || pending.decrementAndGet() == 0) channel.close()
                        }
                    }
                }
            }
            publish(running = false, complete = true)
            saveIndex(complete = true)
            AppLog.d(
                TAG,
                "index: bfs $root (${known.size} entries, $scanned dirs, " +
                    "${System.currentTimeMillis() - startedAt}ms)",
            )
        } catch (c: kotlinx.coroutines.CancellationException) {
            publish(running = false, complete = false)
            throw c
        } catch (t: Throwable) {
            AppLog.w(TAG, "index: crawl failed $sourceId", t)
            publish(running = false, complete = false)
        }
    }

    /**
     * 下拉刷新：**忽略缓存**重新拉当前这一层目录。
     *
     * 和 [browseOnlineSource] 的唯一区别是"不读缓存"——用户下拉就是明确表示
     * "我要看服务端的现状"，这时再回一份几分钟前的磁盘缓存等于骗人。
     *
     * 失败时**不动**已有的两级缓存，由界面保留眼前的列表并提示一行：
     * 网络抖一下不该把用户正在看的内容清空。
     */
    internal suspend fun refreshOnlineFolder(
        sourceId: Long,
        path: String,
    ): Result<List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>> {
        return try {
            val entries = loadBrowseEntries(sourceId, path)
            rememberBrowseListing(sourceId, path, entries)
            // 手动刷过就别让后台"静默刷新"紧接着再来一次（节流从此刻重新计时）。
            browseRevalidatedAt[browseCacheKey(sourceId, path)] = System.currentTimeMillis()
            AppLog.d(TAG, "browse: manual refresh $path (${entries.size} entries)")
            Result.success(entries)
        } catch (t: Throwable) {
            AppLog.w(TAG, "browse: manual refresh failed $path", t)
            Result.failure(t)
        }
    }


    /**
     * 列表缩略图用的认证头（WebDAV Basic）。只含 `Authorization`，不含口令明文。
     */
    internal suspend fun onlineMediaHeaders(sourceId: Long): Map<String, String> = try {
        val source = db.onlineSourceDao().getById(sourceId)
        if (source == null) {
            emptyMap()
        } else {
            val password =
                com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
            com.wallpaperswitcher.engine.OnlineSourceRules
                .basicAuthHeader(source.username, password)
                ?.let { mapOf("Authorization" to it) }
                ?: emptyMap()
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "onlineMediaHeaders failed", t)
        emptyMap()
    }

    /**
     * 在线观看：返回 (地址, 认证头)。不下载、不入库 —— 查看器直接流式读取。
     */
    internal suspend fun onlineMediaViewTarget(
        sourceId: Long,
        entry: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
    ): Pair<String, Map<String, String>>? = try {
        val source = db.onlineSourceDao().getById(sourceId)
        if (source == null) {
            null
        } else {
            val password =
                com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
            com.wallpaperswitcher.engine.OnlineBrowser.viewTarget(source, password, entry)
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "onlineMediaViewTarget failed", t)
        null
    }

    /**
     * 「添加到分组」的**后台**执行体：跑在 viewModelScope 上，所以退出浏览页/切 Tab
     * 也不会中断（之前 UI 用 rememberCoroutineScope，一关页面协程就被取消，下载半路死掉）。
     */
    /** 「添加到分组」串行队列：同时只跑一批，其余排队（不再丢弃第二次点击）。 */
    private val importLock = Mutex()
    private val importQueueDepth = AtomicInteger(0)

    /**
     * 「添加到分组」一次同时下载几条。
     *
     * 1 条（老行为）时下行带宽基本喂不饱：每张图都要重新握手 + 等首字节，中间
     * 全是空转。2 条能把这部分填上；再往上加收益递减，还容易被网盘网关当成爬虫
     * 限流，所以固定为 2。
     */
    private val ONLINE_IMPORT_CONCURRENCY = 2

    /**
     * 写进度条状态。[queued] > 0 时在名字后面标出还有多少批在排队，用户能看出
     * "点了两次、只有一批在跑"不是丢了。
     */
    private fun publishImportProgress(done: Int, total: Int, queued: Int, groupId: Long = 0L) {
        val suffix = if (queued > 0) "  (+${queued} 排队)" else ""
        _onlineImportProgress.value = OnlineImportProgress(
            name = "媒体 $done/$total$suffix",
            groupId = groupId,
            doneBytes = done.toLong(),
            totalBytes = total.toLong(),
            finished = total > 0 && done >= total,
        )
    }

    private val _onlineImportProgress = MutableStateFlow<OnlineImportProgress?>(null)
    val onlineImportProgress: StateFlow<OnlineImportProgress?> = _onlineImportProgress

    /** 上一轮「添加到分组」的结果码（UI 取走后置空）。 */
    private val _onlineImportResult = MutableStateFlow<String?>(null)
    val onlineImportResult: StateFlow<String?> = _onlineImportResult

    fun clearOnlineImportResult() {
        _onlineImportResult.value = null
    }

    fun importOnlineToGroup(
        sourceId: Long,
        entries: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>,
        groupId: Long,
    ) {
        if (entries.isEmpty()) return
        viewModelScope.launch {
            // 同一把锁：一次只跑一批，后来的排队而不是被丢弃。
            importQueueDepth.incrementAndGet()
            var ok = 0
            var failed = 0
            try {
                importLock.withLock {
                    // 逐条容错：单条网络失败只记一条日志，接着下一条。
                    // 以前 importOne 的异常会冒到最外层 catch，整批剩下的条目
                    // 一条都不再下（日志里的 "importOnlineToGroup failed |
                    // FetchException: network"），用户看到的就是「加到一半停了」。
                    var currentLabel = ""
                    val batchStartedAt = System.currentTimeMillis()
                    // 失败项收集：跑完一轮后补跑一次。
                    // 网盘网关的限流是「一段一段」的（实测 122 张里失败序号正好是
                    // 14-25、38-49、60-70… 这样的连续区间），补跑时那段时间已经过去，
                    // 绝大多数能补上 —— 用户要的是「122 张都在」，不是「一半」。
                    val failedEntries = java.util.Collections.synchronizedList(
                        ArrayList<com.wallpaperswitcher.engine.OnlineBrowser.Entry>()
                    )

                    suspend fun runRound(
                        batch: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>,
                        round: Int,
                    ): com.wallpaperswitcher.engine.BatchImport.Outcome =
                        com.wallpaperswitcher.engine.BatchImport.runConcurrent(
                            items = batch,
                            concurrency = ONLINE_IMPORT_CONCURRENCY,
                            labelOf = { index, entry ->
                                // 只有一条时把"1/1"前缀去掉：分组页那条进度条要和订阅源
                                // 视频下载显示成一样的东西（名字 + 已下/总大小），多条目才
                                // 需要"第几个/共几个"。
                                val prefix = if (batch.size == 1) "" else "${index + 1}/${batch.size} "
                                if (round <= 1) "$prefix${entry.displayName}" else "补跑 $prefix${entry.displayName}"
                            },
                            onStart = { index, _, label ->
                                currentLabel = label
                                _onlineImportProgress.value = OnlineImportProgress(
                                    name = label,
                                    doneBytes = 0L,
                                    totalBytes = batch[index].size,
                                    finished = false,
                                    groupId = groupId,
                                    bytes = true,
                                )
                            },
                            action = { entry ->
                                com.wallpaperswitcher.engine.OnlineSync.importOne(
                                    getApplication(), sourceId, entry, targetGroupId = groupId
                                ) { done, total ->
                                    _onlineImportProgress.value = OnlineImportProgress(
                                        name = currentLabel,
                                        doneBytes = done,
                                        totalBytes = if (total > 0L) total else entry.size,
                                        finished = false,
                                        groupId = groupId,
                                        bytes = true,
                                    )
                                } != null
                            },
                            onError = { index, entry, t ->
                                failedEntries.add(entry)
                                AppLog.w(
                                    TAG,
                                    "online import item failed (round=$round ${index + 1}/${batch.size}) " +
                                        "reason=${com.wallpaperswitcher.engine.OnlineFetcher.classify(t)} " +
                                        "ex=${t.javaClass.simpleName}",
                                )
                            },
                        )

                    val first = runRound(entries, 1)
                    var totalOk = first.ok
                    var totalFailed = first.failed
                    var firstFailure = first.firstError
                    AppLog.d(
                        TAG,
                        "online import round 1: ok=${first.ok} failed=${first.failed} " +
                            "items=${entries.size} elapsed=${System.currentTimeMillis() - batchStartedAt}ms",
                    )

                    val retryBatch = failedEntries.toList()
                    if (retryBatch.isNotEmpty()) {
                        failedEntries.clear()
                        // 补跑前稍等：给限流窗口留出恢复时间。
                        kotlinx.coroutines.delay(3000L)
                        val retry = runRound(retryBatch, 2)
                        totalOk += retry.ok
                        totalFailed = retry.failed
                        if (firstFailure.isEmpty()) firstFailure = retry.firstError
                        AppLog.d(
                            TAG,
                            "online import round 2 (retry): ok=${retry.ok} failed=${retry.failed} " +
                                "items=${retryBatch.size}",
                        )
                    }

                    ok = totalOk
                    failed = totalFailed
                    AppLog.d(
                        TAG,
                        "online import batch: ok=$totalOk failed=$totalFailed items=${entries.size} " +
                            "elapsed=${System.currentTimeMillis() - batchStartedAt}ms" +
                            (if (firstFailure.isEmpty()) "" else " firstError=$firstFailure"),
                    )
                }
                _onlineImportResult.value = if (failed == 0) "added:$ok" else "added:$ok:$failed"
            } catch (t: Throwable) {
                _onlineImportResult.value = if (failed == 0) "added:$ok" else "added:$ok:$failed"
                AppLog.w(TAG, "importOnlineToGroup failed", t)
                failed = entries.size - ok
            } finally {
                importQueueDepth.decrementAndGet()
                if (importQueueDepth.get() == 0) _onlineImportProgress.value = null
            }
        }
    }

    /** 「添加到分组」的进度（null = 没在跑）。 */
    data class OnlineImportProgress(
        /** 这批下载属于哪个分组（0 = 自动分组）：分组详情页只显示自己那一份进度。 */
        val groupId: Long = 0L,
        val name: String,
        val doneBytes: Long,
        val totalBytes: Long,
        val finished: Boolean,
        /**
         * `doneBytes`/`totalBytes` 是**字节**还是**条目数**。
         *
         * 网盘下载和订阅源单条视频按字节报（进度条平滑、还能显示 "12.3 MB / 45.6 MB"）；
         * 批量导入（一批图/一批网盘文件）按"完成几项/共几项"报，那两个字段装的是条数，
         * 界面不能把它当字节格式化成 "3 B / 20 B"。
         */
        val bytes: Boolean = false,
    )

    /** 下载浏览页里点中的那一项并入库到**指定分组**（查看器里的「添加到分组」）。 */
    internal suspend fun importOnlineEntryToGroup(
        sourceId: Long,
        entry: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
        groupId: Long,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): com.wallpaperswitcher.data.WallpaperImage? =
        com.wallpaperswitcher.engine.OnlineSync.importOne(
            getApplication(), sourceId, entry,
            targetGroupId = groupId,
            onProgress = onProgress,
        )
    /** 下载浏览页里点中的那一项并入库；返回插入后的媒体行（失败 null）。 */
    internal suspend fun importOnlineEntry(
        sourceId: Long,
        entry: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
    ): com.wallpaperswitcher.data.WallpaperImage? =
        com.wallpaperswitcher.engine.OnlineSync.importOne(
            getApplication(), sourceId, entry
        )

    /**
     * 批量下载（多选 / 选文件夹）：逐项走与 [importOnlineEntry] 完全相同的逻辑。
     *
     * 串行而不是并发：网盘多半有并发风控，而且这是用户主动等待的操作，稳定比快重要。
     * 单项失败不影响其余项（返回失败计数）。
     *
     * @param onProgress (已完成, 总数, 当前文件名)
     * @return Pair(成功数, 失败数)
     */
    internal suspend fun importOnlineEntries(
        sourceId: Long,
        entries: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>,
        onProgress: (done: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): Pair<Int, Int> {
        var ok = 0
        var failed = 0
        entries.forEachIndexed { index, entry ->
            onProgress(index, entries.size, entry.displayName)
            val image = importOnlineEntry(sourceId, entry)
            if (image != null) ok++ else failed++
        }
        onProgress(entries.size, entries.size, "")
        return ok to failed
    }

    /**
     * 后台批量下载（网盘「下载整个文件夹 / 批量下载」用）。
     *
     * 之前是浏览页自己在 rememberCoroutineScope 里跑，**离开页面就取消**；
     * 现在挂在 viewModelScope 上，并把进度写进 onlineImportProgress ——
     * 进度条显示在「分组详情」的添加壁纸按钮下面（见 GroupDetailScreen）。
     */
    fun importOnlineEntriesBackground(
        sourceId: Long,
        entries: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>,
    ) {
        if (entries.isEmpty()) return
        if (entries.isEmpty()) return
        viewModelScope.launch {
            importQueueDepth.incrementAndGet()
            try {
                importLock.withLock {
                    importOnlineEntries(sourceId, entries) { done, total, name ->
                        val queued = (importQueueDepth.get() - 1).coerceAtLeast(0)
                        _onlineImportProgress.value = OnlineImportProgress(
                            name = ("$done/$total $name").trim() +
                                if (queued > 0) "  (+${queued} 排队)" else "",
                            doneBytes = done.toLong(),
                            totalBytes = total.toLong(),
                            finished = done >= total,
                            // 批量下载落"自动分组"：0 表示不限定分组，任何分组页都显示进度。
                            groupId = 0L,
                        )
                    }
                }
            } catch (t: Throwable) {
                AppLog.w(TAG, "importOnlineEntriesBackground failed", t)
            } finally {
                importQueueDepth.decrementAndGet()
                if (importQueueDepth.get() == 0) _onlineImportProgress.value = null
            }
        }
    }

    /** 在子目录里递归搜索媒体（当前目录搜不到时的兜底）。 */
    internal suspend fun searchOnlineFolder(
        sourceId: Long,
        path: String,
        query: String,
    ): Result<List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>> = try {
        val source = db.onlineSourceDao().getById(sourceId)
        if (source == null) {
            Result.failure(IllegalStateException("missing_source"))
        } else {
            val password =
                com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
            Result.success(
                com.wallpaperswitcher.engine.OnlineBrowser.searchMedia(
                    source, password, path, query
                )
            )
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "searchOnlineFolder failed", t)
        Result.failure(t)
    }

    /** 递归收集目录下的媒体（「选文件夹下载」用），有层数/条数上限。 */
    internal suspend fun collectOnlineFolder(
        sourceId: Long,
        path: String,
        maxItems: Int = 200,
    ): Result<List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>> = try {
        val source = db.onlineSourceDao().getById(sourceId)
        if (source == null) {
            Result.failure(IllegalStateException("missing_source"))
        } else {
            val password =
                com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
            Result.success(
                com.wallpaperswitcher.engine.OnlineBrowser.listMediaRecursive(
                    source, password, path, maxItems
                )
            )
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "collectOnlineFolder failed", t)
        Result.failure(t)
    }

    /**
     * 列出网盘压缩包里的媒体条目（不解压、不整包下载）。
     *
     * 失败原因（不是 zip / 服务端不支持 Range / 包太大）由异常 message 带回去，
     * 界面据此提示；正常回来的是 `Entry`，`archivePath` 指向这个包。
     */
    internal suspend fun listArchiveEntries(
        sourceId: Long,
        archive: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
    ): Result<List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>> = try {
        val source = db.onlineSourceDao().getById(sourceId)
        if (source == null) {
            Result.failure(IllegalStateException("missing_source"))
        } else {
            val password =
                com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
            Result.success(
                com.wallpaperswitcher.engine.OnlineArchive.listEntries(
                    getApplication(), source, password, archive
                )
            )
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "listArchiveEntries failed", t)
        Result.failure(t)
    }

    /**
     * 校验压缩包密码（只读 12 字节加密头，不下载图片）。
     *
     * 界面在"点开压缩包"时用它决定要不要弹密码框、以及密码对不对。
     */
    internal suspend fun verifyArchivePassword(
        sourceId: Long,
        archive: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
        archivePassword: String,
    ): Boolean = try {
        val source = db.onlineSourceDao().getById(sourceId)
        if (source == null) {
            false
        } else {
            val password =
                com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
            com.wallpaperswitcher.engine.OnlineArchive.verifyPassword(
                getApplication(), source, password, archive, archivePassword
            )
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "verifyArchivePassword failed", t)
        false
    }

    /** 包内条目的缩略图（落盘缓存，命中直接返回）。 */
    internal suspend fun archiveThumbnail(
        sourceId: Long,
        archive: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
        entryName: String,
        archivePassword: String?,
    ): java.io.File? = try {
        val source = db.onlineSourceDao().getById(sourceId)
        val password = source?.let {
            com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(it.passwordCipher)
        } ?: ""
        if (source == null) {
            null
        } else {
            com.wallpaperswitcher.engine.OnlineArchive.thumbnail(
                getApplication(), source, password, archive, entryName, archivePassword
            )
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "archiveThumbnail failed", t)
        null
    }

    /** 包内条目解成本地文件（查看器用，cacheDir 下，可被系统清理）。 */
    internal suspend fun archiveEntryFile(
        sourceId: Long,
        archive: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
        entryName: String,
        archivePassword: String?,
    ): java.io.File? = try {
        val source = db.onlineSourceDao().getById(sourceId)
        val password = source?.let {
            com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(it.passwordCipher)
        } ?: ""
        if (source == null) {
            null
        } else {
            com.wallpaperswitcher.engine.OnlineArchive.entryFile(
                getApplication(), source, password, archive, entryName, archivePassword
            )
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "archiveEntryFile failed", t)
        null
    }

    /**
     * 把压缩包里勾中的条目解出来，加进 [groupId]。
     *
     * 只解"勾中的那几个"，落盘到 `files/archives/<包名>/`（与本地压缩包导入同一个
     * 目录，删行后由 OwnedMediaCleaner 回收）。进度写进 onlineImportProgress ——
     * 分组详情页那条进度条直接复用。
     */
    fun importArchiveEntriesToGroup(
        sourceId: Long,
        archive: com.wallpaperswitcher.engine.OnlineBrowser.Entry,
        targets: List<com.wallpaperswitcher.engine.OnlineBrowser.Entry>,
        groupId: Long,
        /** 压缩包密码（ZipCrypto）；界面在检测到包加密时会让用户输入。 */
        archivePassword: String? = null,
    ) {
        if (targets.isEmpty() || groupId <= 0L) return
        viewModelScope.launch {
            importQueueDepth.incrementAndGet()
            var ok = 0
            var failed = 0
            try {
                importLock.withLock {
                    val source = db.onlineSourceDao().getById(sourceId)
                    if (source == null) {
                        _onlineImportResult.value = "added:0:${targets.size}"
                        return@withLock
                    }
                    val password =
                        com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(source.passwordCipher)
                    // 目录名按包名（去掉后缀、清掉路径非法字符）：同名包不同目录也
                    // 会落到一起，但 ArchiveImport.uniqueName 保证文件不互相覆盖。
                    val dirName = archive.displayName.substringBeforeLast('.').ifBlank { "archive" }
                        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val destRoot = java.io.File(
                        getApplication<Application>().filesDir, "archives/$dirName"
                    )
                    _onlineImportProgress.value = OnlineImportProgress(
                        groupId = groupId,
                        name = archive.displayName,
                        doneBytes = 0L,
                        totalBytes = targets.size.toLong(),
                        finished = false,
                        bytes = false,
                    )
                    val files = com.wallpaperswitcher.engine.OnlineArchive.extract(
                        getApplication(), source, password, archive,
                        targets.map { it.name }, destRoot, archivePassword,
                    ) { done, total, name ->
                        _onlineImportProgress.value = OnlineImportProgress(
                            groupId = groupId,
                            name = name.ifEmpty { archive.displayName },
                            doneBytes = done.toLong(),
                            totalBytes = total.toLong(),
                            finished = done >= total,
                            bytes = false,
                        )
                    }
                    if (files.isEmpty()) {
                        failed = targets.size
                        // 加密包解不出来只有两种原因：没给密码 / 密码错。
                        // 分开报，界面才能给出"重新输入密码"的提示。
                        val encrypted = targets.any { it.encrypted }
                        _onlineImportResult.value = when {
                            encrypted && archivePassword.isNullOrBlank() ->
                                "archive_password_required"
                            encrypted -> "archive_wrong_password"
                            else -> "added:0:$failed"
                        }
                        return@withLock
                    } else {
                        val dao = db.wallpaperImageDao()
                        val known = try {
                            dao.getUrisByGroup(groupId).toHashSet()
                        } catch (_: Exception) {
                            HashSet<String>()
                        }
                        val rows = ArrayList<WallpaperImage>(files.size)
                        for (file in files) {
                            val uri = "file://${file.file.absolutePath}"
                            if (!known.add(uri)) continue
                            rows.add(
                                WallpaperImage(
                                    groupId = groupId,
                                    uri = uri,
                                    displayName = file.name,
                                    mediaType = file.mediaType,
                                    isFromFolder = false,
                                    folderPath = "archive:${archive.displayName}",
                                    sourceKind = source.type,
                                    sourceId = source.id,
                                )
                            )
                        }
                        rows.chunked(100).forEach { dao.insertAll(it) }
                        ok = rows.size
                        failed = (targets.size - ok).coerceAtLeast(0)
                    }
                    _onlineImportResult.value =
                        if (failed == 0) "added:$ok" else "added:$ok:$failed"
                    AppLog.d(
                        TAG,
                        "archive import done: ok=$ok failed=$failed targets=${targets.size} " +
                            "archive=${archive.displayName}",
                    )
                }
            } catch (t: Throwable) {
                _onlineImportResult.value = "added:$ok:$failed"
                AppLog.w(TAG, "importArchiveEntriesToGroup failed", t)
            } finally {
                importQueueDepth.decrementAndGet()
                if (importQueueDepth.get() == 0) _onlineImportProgress.value = null
            }
        }
    }

    // --- Settings writers (restored) ---

    fun setGlobalInterval(ms: Long) {
        guardedWrite("保存切换间隔失败") {
            settingsDao.setLong(
                SettingsKeys.GLOBAL_INTERVAL_MS,
                ms.coerceAtLeast(com.wallpaperswitcher.engine.SwitchSchedule.MIN_INTERVAL_MS)
            )
            WallpaperSwitchService.poke(getApplication())
        }
    }

    fun setLockInterval(ms: Long) {
        guardedWrite("保存锁屏间隔失败") {
            settingsDao.setLong(
                SettingsKeys.LOCK_INTERVAL_MS,
                ms.coerceAtLeast(com.wallpaperswitcher.engine.SwitchSchedule.MIN_INTERVAL_MS)
            )
            WallpaperSwitchService.poke(getApplication())
        }
    }

    fun toggleLockTimer(enabled: Boolean) {
        guardedWrite("切换锁屏定时失败") {
            settingsDao.setBool(SettingsKeys.LOCK_TIMER_ENABLED, enabled)
            if (enabled) {
                WallpaperSwitchService.ensureRunning(getApplication())
            } else {
                // 关闭锁屏独立定时：锁屏改为跟随动态壁纸（视频随桌面播放），
                // 立刻清掉独立锁屏图，不必等下一次应用/切换动态壁纸。
                viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        android.app.WallpaperManager.getInstance(getApplication())
                            .clear(android.app.WallpaperManager.FLAG_LOCK)
                        com.wallpaperswitcher.util.AppLog.d(
                            "WallpaperViewModel",
                            "Lock timer OFF: static lock wallpaper cleared (lock follows the live wallpaper)"
                        )
                    } catch (t: Throwable) {
                        com.wallpaperswitcher.util.AppLog.w(
                            "WallpaperViewModel",
                            "Clearing the lock wallpaper failed: ${t.message}"
                        )
                    }
                }
            }
            WallpaperSwitchService.poke(getApplication())
        }
    }

    fun setGlobalSwitchMode(mode: SwitchMode) {
        guardedWrite("保存切换模式失败") {
            settingsDao.setString(SettingsKeys.GLOBAL_SWITCH_MODE, mode.name)
            com.wallpaperswitcher.engine.MediaPick.invalidateEnabledIds()
            WallpaperSwitchService.poke(getApplication())
        }
    }

    fun setGlobalScaleMode(mode: ScaleMode) {
        guardedWrite("保存缩放模式失败") {
            settingsDao.setString(SettingsKeys.GLOBAL_SCALE_MODE, mode.name)
        }
    }

    fun toggleRotateMismatch(enabled: Boolean) {
        guardedWrite("保存自动旋转设置失败") {
            settingsDao.setBool(SettingsKeys.ROTATE_MISMATCH_ENABLED, enabled)
        }
    }

    fun setRotateMismatchClockwise(clockwise: Boolean) {
        guardedWrite("保存旋转方向失败") {
            settingsDao.setBool(SettingsKeys.ROTATE_MISMATCH_CW, clockwise)
        }
    }

    fun setSwitchTransition(value: String) {
        val safe = when (value) {
            SettingsKeys.SWITCH_TRANSITION_SLIDE,
            SettingsKeys.SWITCH_TRANSITION_ZOOM,
            SettingsKeys.SWITCH_TRANSITION_NONE -> value
            else -> SettingsKeys.SWITCH_TRANSITION_FADE
        }
        guardedWrite("保存过渡动画失败") {
            settingsDao.setString(SettingsKeys.SWITCH_TRANSITION, safe)
            settingsDao.setBool(
                SettingsKeys.SWITCH_FADE_ENABLED,
                safe != SettingsKeys.SWITCH_TRANSITION_NONE
            )
            LiveWallpaperService.applyTransitionFromSettings(getApplication(), safe)
        }
    }

    /**
     * 静态图微动效 (Ken Burns): still images slowly zoom in and out. Default
     * off (an old install behaves exactly as before); the running engine adopts
     * the change via the companion, and every switch re-reads the setting.
     */
    fun setKenBurnsEnabled(enabled: Boolean) {
        guardedWrite("保存微动效设置失败") {
            settingsDao.setBool(SettingsKeys.KEN_BURNS_ENABLED, enabled)
            LiveWallpaperService.applyKenBurnsFromSettings(getApplication(), enabled)
        }
    }

    /**
     * 首启自检向导 done flag.
     *
     * Initial value is `true` so an install that already dismissed the wizard
     * never flashes it while the database read is in flight; a fresh install's
     * missing key emits false and the wizard opens (see WallpaperSwitcherApp).
     */
    val setupWizardDone: StateFlow<Boolean> =
        settingsDao.getValueFlow(SettingsKeys.SETUP_WIZARD_DONE)
            .map { it?.toBooleanStrictOrNull() ?: false }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), true)

    fun markSetupWizardDone() {
        guardedWrite("保存向导状态失败") {
            settingsDao.setBool(SettingsKeys.SETUP_WIZARD_DONE, true)
        }
    }

    // --- 订阅下载策略 (see engine.RssDownloadPolicy) ---

    /** 仅 Wi-Fi 下载: block subscription imports on metered networks. */
    val rssWifiOnly: StateFlow<Boolean> =
        settingsDao.getValueFlow(SettingsKeys.RSS_WIFI_ONLY)
            .map { it?.toBooleanStrictOrNull() ?: false }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)

    /** Daily cap in MB; 0 = 不限. */
    val rssDailyLimitMb: StateFlow<Int> =
        settingsDao.getValueFlow(SettingsKeys.RSS_DAILY_LIMIT_MB)
            .map { it?.toIntOrNull() ?: 0 }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), 0)

    /** 残留自动清理 TTL in days; 0 = 关闭. */
    val rssOrphanTtlDays: StateFlow<Int> =
        settingsDao.getValueFlow(SettingsKeys.RSS_ORPHAN_TTL_DAYS)
            .map { it?.toIntOrNull() ?: 0 }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), 0)

    fun setRssWifiOnly(enabled: Boolean) {
        guardedWrite("保存下载设置失败") {
            settingsDao.setBool(SettingsKeys.RSS_WIFI_ONLY, enabled)
        }
    }

    fun setRssDailyLimitMb(mb: Int) {
        guardedWrite("保存下载设置失败") {
            settingsDao.setLong(SettingsKeys.RSS_DAILY_LIMIT_MB, mb.coerceAtLeast(0).toLong())
        }
    }

    fun setRssOrphanTtlDays(days: Int) {
        guardedWrite("保存下载设置失败") {
            settingsDao.setLong(SettingsKeys.RSS_ORPHAN_TTL_DAYS, days.coerceAtLeast(0).toLong())
        }
    }

    /**
     * 缓存 TTL: run the expired-orphan sweep (no-op while 残留自动清理 = 关闭).
     * Called once when the app comes to the foreground; failures only log.
     */
    suspend fun sweepExpiredDownloads(): Int = storage.sweepExpiredDownloads()

    /**
     * 去重: delete app-owned images whose perceptual hash matches a larger copy
     * in the same group (subscription thumbnails vs originals, repeated shares).
     * The storage page calls this from its own coroutine and renders the result.
     */
    suspend fun dedupeOwnedImages(): com.wallpaperswitcher.engine.MediaDedupe.Result =
        storage.dedupeOwnedImages()

    /**
     * 清晰度增强的「增强」换成「画质增强（超分）」的一次性迁移：上一版独立开关
     * （4.9.151 之前短暂存在）如果开着、且清晰度还是"自动"，就把清晰度提升为
     * "超分"，然后删掉旧键（之后任何代码都不再读它）。
     */
    suspend fun migrateLegacyQualityEnhance() = storage.migrateLegacyQualityEnhance()

    // --- 清晰度增强（开/关）+ 超分算法二选一 ---

    /** 清晰度增强开关：只有显式 "off" 是关，历史值/缺失都算开启。 */
    val clarityEnabled: StateFlow<Boolean> =
        settingsDao.getValueFlow(SettingsKeys.CLARITY_MODE)
            .map { com.wallpaperswitcher.engine.ClarityMode.isEnabled(it) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), true)

    /** 超分算法："fsr1" / "anime4k"（未知值归一到 fsr1）。 */
    val enhanceAlgo: StateFlow<String> =
        settingsDao.getValueFlow(SettingsKeys.ENHANCE_ALGO)
            .map { key ->
                if (key == com.wallpaperswitcher.engine.EnhanceMode.ANIME4K_KEY) {
                    com.wallpaperswitcher.engine.EnhanceMode.ANIME4K_KEY
                } else {
                    com.wallpaperswitcher.engine.EnhanceMode.FSR1_KEY
                }
            }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS),
                com.wallpaperswitcher.engine.EnhanceMode.FSR1_KEY,
            )

    fun setClarityEnabled(enabled: Boolean) {
        guardedWrite("保存清晰度设置失败") {
            settingsDao.setString(
                SettingsKeys.CLARITY_MODE,
                if (enabled) com.wallpaperswitcher.engine.ClarityMode.ON
                else com.wallpaperswitcher.engine.ClarityMode.OFF,
            )
        }
    }

    fun setEnhanceAlgo(key: String) {
        guardedWrite("保存超分算法失败") {
            val safe = if (key == com.wallpaperswitcher.engine.EnhanceMode.ANIME4K_KEY) {
                com.wallpaperswitcher.engine.EnhanceMode.ANIME4K_KEY
            } else {
                com.wallpaperswitcher.engine.EnhanceMode.FSR1_KEY
            }
            settingsDao.setString(SettingsKeys.ENHANCE_ALGO, safe)
            pushEnhanceMode()
        }
    }

    /** 把当前算法推给运行中的引擎（见 engine.EnhanceMode）。 */
    private suspend fun pushEnhanceMode() {
        val key = settingsDao.getString(SettingsKeys.ENHANCE_ALGO, "")
        LiveWallpaperService.applyEnhanceModeFromSettings(
            getApplication(),
            com.wallpaperswitcher.engine.EnhanceMode.fromKey(key),
        )
    }

    // --- 图片柔化（模糊 + 可选压暗）---
    // 用户确认先做图片这一档；视频路径不消费这些参数。

    /** 柔化总开关（只作用于图片壁纸）。 */
    val blurEnabled: StateFlow<Boolean> =
        settingsDao.getValueFlow(SettingsKeys.BLUR_ENABLED)
            .map { it == "true" }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)

    /** 模糊强度 0..100。 */
    val blurStrength: StateFlow<Int> =
        settingsDao.getValueFlow(SettingsKeys.BLUR_STRENGTH)
            .map { it?.toIntOrNull()?.coerceIn(0, 100) ?: SettingsKeys.BLUR_STRENGTH_DEFAULT }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS),
                SettingsKeys.BLUR_STRENGTH_DEFAULT,
            )

    fun setBlurEnabled(enabled: Boolean) {
        guardedWrite("保存模糊设置失败") {
            settingsDao.setBool(SettingsKeys.BLUR_ENABLED, enabled)
            pushBlur()
        }
    }

    /**
     * 模糊强度：拖动滑块时每个像素都会回调，直接写库会把 IO 打满
     * （照 [setVideoSoundVolume] 的 200ms 防抖）。
     */
    fun setBlurStrength(strength: Int) {
        val clamped = strength.coerceIn(0, 100)
        if (clamped == lastWrittenBlurStrength) return
        blurStrengthWriteJob?.cancel()
        blurStrengthWriteJob = viewModelScope.launch {
            try {
                delay(200)
                lastWrittenBlurStrength = clamped
                settingsDao.setLong(SettingsKeys.BLUR_STRENGTH, clamped.toLong())
                pushBlur()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLog.e(TAG, "保存模糊强度失败", e)
            }
        }
    }

    /** 把当前柔化参数推给运行中的引擎（见 LiveWallpaperService.applyBlurFromSettings）。 */
    private suspend fun pushBlur() {
        val enabled = settingsDao.getBool(SettingsKeys.BLUR_ENABLED, false)
        val strength = settingsDao.getLong(
            SettingsKeys.BLUR_STRENGTH,
            SettingsKeys.BLUR_STRENGTH_DEFAULT.toLong(),
        ).toInt()
        LiveWallpaperService.applyBlurFromSettings(
            getApplication(),
            if (enabled) com.wallpaperswitcher.engine.BlurTuning.radiusPx(strength) else 0f,
        )
    }

    /** 向导用：打开系统动态壁纸选择器；false = 两个入口都打不开。 */
    fun openLiveWallpaperPicker(): Boolean = launchLiveWallpaperPicker()

    fun setVideoSoundEnabled(enabled: Boolean) {
        guardedWrite("保存视频声音设置失败") {
            settingsDao.setBool(SettingsKeys.VIDEO_SOUND_ENABLED, enabled)
        }
    }

    /** 壁纸音量 0–100：乘在系统音量上（100 = 不衰减），引擎侧实时生效。 */
    fun setVideoSoundVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        if (clamped == lastWrittenVideoSoundVolume) return
        videoSoundVolumeWriteJob?.cancel()
        videoSoundVolumeWriteJob = viewModelScope.launch {
            try {
                delay(200)
                lastWrittenVideoSoundVolume = clamped
                settingsDao.setString(SettingsKeys.VIDEO_SOUND_VOLUME, clamped.toString())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLog.e(TAG, "保存壁纸音量失败", e)
            }
        }
    }

    /**
     * 最近 N 张不重复（0 = 关闭；上限 [MAX_RECENT_NO_REPEAT]）。
     *
     * 只影响「随机」模式：洗牌本身一轮不重复，顺序按定义有序。
     * 这一项以前只有设置键和引擎实现、**界面上没有入口**，现在补上滑块；
     * 拖动时按 200ms 防抖写库，避免每帧一次 fsync。
     */
    fun setRecentNoRepeat(count: Int) {
        val clamped = count.coerceIn(0, MAX_RECENT_NO_REPEAT)
        if (clamped == lastWrittenRecentNoRepeat) return
        recentNoRepeatWriteJob?.cancel()
        recentNoRepeatWriteJob = viewModelScope.launch {
            try {
                delay(200)
                lastWrittenRecentNoRepeat = clamped
                settingsDao.setLong(SettingsKeys.RECENT_NO_REPEAT, clamped.toLong())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLog.e(TAG, "保存最近不重复设置失败", e)
            }
        }
    }

    /** 独立音量轨：不跟随系统媒体音量。 */
    fun setVideoSoundIndependent(enabled: Boolean) {
        guardedWrite("保存独立音量设置失败") {
            settingsDao.setBool(SettingsKeys.VIDEO_SOUND_INDEPENDENT, enabled)
        }
    }

    /** 视频循环播放（默认开）：关掉后视频只播一遍停在最后一帧。 */
    /** 订阅 / WebDAV 图片按需加载（默认开）。 */
    fun setRemoteOnDemand(enabled: Boolean) {
        guardedWrite("保存按需加载设置失败") {
            settingsDao.setBool(SettingsKeys.REMOTE_ON_DEMAND, enabled)
        }
    }

    /** 远程图片是否参与锁屏（默认关）。 */
    fun setRemoteLockScreen(enabled: Boolean) {
        guardedWrite("保存远程锁屏设置失败") {
            settingsDao.setBool(SettingsKeys.REMOTE_LOCK_SCREEN, enabled)
        }
    }

    fun setVideoLoopEnabled(enabled: Boolean) {
        guardedWrite("保存视频循环播放设置失败") {
            settingsDao.setBool(SettingsKeys.VIDEO_LOOP_ENABLED, enabled)
        }
    }

    fun setVideoPlayToEnd(enabled: Boolean) {
        guardedWrite("保存视频播完再切设置失败") {
            settingsDao.setBool(SettingsKeys.VIDEO_PLAY_TO_END, enabled)
        }
    }

    /** 视频播完再切: 播几次后切换（1..MAX，越界值夹到范围内再存）。 */
    /** 播完再切：只切视频（动图以外不切）。 */
    fun setVideoPlayToEndOnlyVideo(enabled: Boolean) {
        guardedWrite("保存只切视频设置失败") {
            settingsDao.setBool(SettingsKeys.VIDEO_PLAY_TO_END_ONLY_VIDEO, enabled)
        }
    }

    fun setVideoPlayToEndRepeats(repeats: Int) {
        guardedWrite("保存视频播放次数失败") {
            settingsDao.setLong(
                SettingsKeys.VIDEO_PLAY_TO_END_REPEATS,
                repeats.coerceAtLeast(1).toLong(),
            )
        }
    }

    fun toggleAutoScan(enabled: Boolean, intervalMs: Long) {
        guardedWrite("保存自动扫描设置失败") {
            val safeInterval = intervalMs.coerceAtLeast(15 * 60_000L)
            settingsDao.setBool(SettingsKeys.AUTO_SCAN_ENABLED, enabled)
            settingsDao.setLong(SettingsKeys.AUTO_SCAN_INTERVAL_MS, safeInterval)
            val work = WorkManager.getInstance(getApplication())
            if (enabled) {
                work.enqueueUniquePeriodicWork(
                    "folder_auto_scan",
                    ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<FolderAutoScanWorker>(
                        safeInterval, TimeUnit.MILLISECONDS
                    ).setConstraints(Constraints.NONE).build()
                )
            } else {
                work.cancelUniqueWork("folder_auto_scan")
            }
        }
    }

    // --- 在线壁纸源 (Bing 每日图 / 指定 URL / WebDAV) ---

    // --- 阅读订阅源 (Legado-compatible) ---
    // 实现已拆到 [RssController]；这里保留 UI 既有调用入口（薄转发）。

    fun rssArticles(sourceId: Long) = rss.rssArticles(sourceId)
    fun rssArticlesOfSort(sourceId: Long, sort: String) = rss.rssArticlesOfSort(sourceId, sort)
    fun rssCategoryNames(source: com.wallpaperswitcher.data.RssSource) = rss.rssCategoryNames(source)
    suspend fun rssCachedCategories(source: com.wallpaperswitcher.data.RssSource) = rss.rssCachedCategories(source)
    suspend fun rssCachedCategoriesOnly(source: com.wallpaperswitcher.data.RssSource) = rss.rssCachedCategoriesOnly(source)
    suspend fun rssRefreshCategories(source: com.wallpaperswitcher.data.RssSource) = rss.rssRefreshCategories(source)
    suspend fun rssSelectedCategory(sourceId: Long) = rss.rssSelectedCategory(sourceId)
    suspend fun rssSelectCategory(source: com.wallpaperswitcher.data.RssSource, index: Int) {
        rss.rssSelectCategory(source, index)
    }

    suspend fun rssArticleCount(sourceId: Long) = rss.rssArticleCount(sourceId)
    suspend fun rssArticleCountOfSort(sourceId: Long, sort: String) = rss.rssArticleCountOfSort(sourceId, sort)
    /** 后台刷新当前分类（列表已有缓存时用，不阻塞界面）。 */
    fun launchRefreshRss(source: com.wallpaperswitcher.data.RssSource, index: Int) =
        rss.launchRefreshRss(source, index)
    /** 阅读编辑页菜单的「清除 Cookie」。 */
    suspend fun rssClearCookie(source: com.wallpaperswitcher.data.RssSource) = rss.rssClearCookie(source)
    /** 阅读的「切换布局」：articleStyle 循环 0→1→2→3→4→0（当前值从库里现读）。 */
    suspend fun rssCycleArticleStyle(sourceId: Long): Int = rss.rssCycleArticleStyle(sourceId)
    /** 阅读的「调试源」：抓一页并报告规则产出，不写库。 */
    suspend fun rssDebugSource(source: com.wallpaperswitcher.data.RssSource): String =
        rss.rssDebugSource(source)

    /** 同步发一条 toast（非挂起，供 Compose 回调直接用）。 */
    fun showToast(message: String) {
        if (message.isNotBlank()) _toastMessage.tryEmit(message)
    }

    fun clearRssSourceCache(sourceId: Long) = rss.clearRssSourceCache(sourceId)
    suspend fun rssDownloadDirValue() = rss.rssDownloadDirValue()
    fun setRssDownloadDir(treeUri: String) = rss.setRssDownloadDir(treeUri)
    suspend fun rssRefreshOnOpen(sourceId: Long) = rss.rssRefreshOnOpen(sourceId)
    suspend fun rssHasMore(sourceId: Long) = rss.rssHasMore(sourceId)
    suspend fun rssLoadMore(sourceId: Long) = rss.rssLoadMore(sourceId)
    fun requestRssLoadMore(sourceId: Long, onDone: (Boolean) -> Unit = {}) = rss.requestRssLoadMore(sourceId, onDone)

    fun addRssSource(name: String, url: String) = rss.addRssSource(name, url)
    fun deleteRssSource(source: com.wallpaperswitcher.data.RssSource) = rss.deleteRssSource(source)
    fun setRssSourceEnabled(source: com.wallpaperswitcher.data.RssSource, enabled: Boolean) = rss.setRssSourceEnabled(source, enabled)
    fun deleteRssSources(ids: Set<Long>) = rss.deleteRssSources(ids)
    fun refreshRssSource(source: com.wallpaperswitcher.data.RssSource) = rss.refreshRssSource(source)

    /** 下拉刷新：直接抓一次，不走图片 API 的自动刷新冷却。 */
    suspend fun rssRefreshNow(sourceId: Long) = rss.refreshRssNow(sourceId)
    fun importLegadoSources(text: String) = rss.importLegadoSources(text)

    fun markRssArticleRead(sourceId: Long, guid: String) = rss.markRssArticleRead(sourceId, guid)
    suspend fun loadRssArticleContent(
        article: com.wallpaperswitcher.data.RssArticle,
        force: Boolean = false,
    ) = rss.loadRssArticleContent(article, force)
    suspend fun loadRssGalleryImages(
        article: com.wallpaperswitcher.data.RssArticle,
        pageHtml: String,
        baseHtml: String,
    ) = rss.loadRssGalleryImages(article, pageHtml, baseHtml)
    fun addRssImagesToGroup(
        article: com.wallpaperswitcher.data.RssArticle,
        urls: List<String>,
        groupId: Long,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        if (urls.isEmpty()) return
        // 单条 = 订阅源里的视频（「加入分组」一次只下这一条）。它跟一批图片不一样：
        // 图片是"下完一张 +1"，而一条几十 MB 的视频要下几十秒到几分钟，按条数算的进度
        // 在这段时间里**一次都不会更新** —— 分组详情页那条进度条于是根本不出现，
        // 下完才闪一下（用户报的"订阅源的视频添加进分组看不到下载进度条"）。
        // 所以单条走字节进度：立刻亮出 0%，之后每 ~200ms 往前推。
        val single = urls.size == 1
        val label = if (single) rssMediaLabel(article, urls.first()) else ""
        viewModelScope.launch {
            importQueueDepth.incrementAndGet()
            try {
                importLock.withLock {
                    if (single) {
                        _onlineImportProgress.value = OnlineImportProgress(
                            name = label,
                            doneBytes = 0L,
                            totalBytes = 0L,
                            finished = false,
                            groupId = groupId,
                            bytes = true,
                        )
                    }
                    rss.importRssImagesToGroup(
                        article = article,
                        urls = urls,
                        groupId = groupId,
                        extraHeaders = extraHeaders,
                        onProgress = { done, total ->
                            // 多条目保持原来的"张数"进度；单条由 onBytes 负责。
                            if (!single) {
                                publishImportProgress(
                                    done, total,
                                    queued = (importQueueDepth.get() - 1).coerceAtLeast(0),
                                    groupId = groupId,
                                )
                            }
                        },
                        onBytes = { _, done, total ->
                            if (single) {
                                _onlineImportProgress.value = OnlineImportProgress(
                                    name = label,
                                    doneBytes = done,
                                    totalBytes = total,
                                    finished = total > 0L && done >= total,
                                    groupId = groupId,
                                    bytes = true,
                                )
                            }
                        },
                    )
                }
            } finally {
                importQueueDepth.decrementAndGet()
                if (importQueueDepth.get() == 0) _onlineImportProgress.value = null
            }
        }
    }

    /**
     * 进度条上显示的名字：优先用 **URL 的最后一段**（视频常常是 `xxx.mp4`，用户一眼认得），
     * 拿不到像文件名的片段时退回文章标题。
     */
    private fun rssMediaLabel(
        article: com.wallpaperswitcher.data.RssArticle,
        url: String,
    ): String = com.wallpaperswitcher.engine.DownloadProgress.mediaLabel(url, article.title)

    fun rssLoginEndpoint(source: com.wallpaperswitcher.data.RssSource) = rss.rssLoginEndpoint(source)
    fun rssLoginCheckJs(source: com.wallpaperswitcher.data.RssSource) = rss.rssLoginCheckJs(source)
    fun rssLoginIsScript(source: com.wallpaperswitcher.data.RssSource) = rss.rssLoginIsScript(source)
    fun rssLoginFields(source: com.wallpaperswitcher.data.RssSource) = rss.rssLoginFields(source)
    fun rssLoginSavedValues(source: com.wallpaperswitcher.data.RssSource) = rss.rssLoginSavedValues(source)
    suspend fun rssLoginRunScript(
        source: com.wallpaperswitcher.data.RssSource,
        values: Map<String, String>,
    ) = rss.rssLoginRunScript(source, values)
    suspend fun rssSourceSave(
        source: com.wallpaperswitcher.data.RssSource,
        name: String,
        url: String,
        type: Int,
        enabled: Boolean,
        changes: Map<String, String?>,
        rawOverride: String?,
        maxPerFetch: Int = source.maxPerFetch,
        keepCount: Int = source.keepCount,
        refreshCooldownMinutes: Int = source.refreshCooldownMinutes,
    ) = rss.rssSourceSave(
        source, name, url, type, enabled, changes, rawOverride,
        maxPerFetch, keepCount, refreshCooldownMinutes,
    )
    fun rssLoginCompleted(source: com.wallpaperswitcher.data.RssSource) = rss.rssLoginCompleted(source)

    /**
     * 分享入库 (ACTION_SEND / ACTION_SEND_MULTIPLE): copy the shared streams
     * into app-private storage and add them to [groupId] as normal media rows.
     *
     * Runs on [viewModelScope] (copying a video can take a moment) and reports
     * the outcome as a toast; the dialog is dismissed immediately so the user
     * can keep using the app while the copy finishes.
     */
    fun importSharedMedia(
        uris: List<android.net.Uri>,
        groupId: Long,
    ) {
        guardedWrite("分享入库失败") {
            val report = com.wallpaperswitcher.engine.SharedMediaImporter
                .importMedia(getApplication(), uris, groupId)
            if (report.added > 0) {
                WallpaperSwitchService.poke(getApplication())
            }
            val message = when {
                report.added > 0 && report.failed > 0 ->
                    str(R.string.share_import_partial, report.added, report.failed)
                report.added > 0 -> str(R.string.share_import_done, report.added)
                report.skipped > 0 && report.failed == 0 ->
                    str(R.string.share_import_duplicate)
                else -> str(R.string.share_import_error)
            }
            _toastMessage.emit(message)
        }
    }

    /** Device/version/settings header lines for the exported log report. */
    suspend fun buildLogReportHeader(): List<String> = withContext(Dispatchers.IO) {
        val app = getApplication<Application>()
        val version = try {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        } catch (_: Exception) {
            ""
        }
        val interval = try {
            settingsDao.getLong(SettingsKeys.GLOBAL_INTERVAL_MS, 60_000L)
        } catch (_: Exception) {
            60_000L
        }
        val mode = try {
            settingsDao.getString(SettingsKeys.GLOBAL_SWITCH_MODE, "RANDOM")
        } catch (_: Exception) {
            "RANDOM"
        }
        val groups = try {
            settingsDao.getLong(SettingsKeys.PICK_SEQ)
        } catch (_: Exception) {
            0L
        }
        listOf(
            "App: Wallpaper Switcher $version",
            "Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} " +
                "(Android ${android.os.Build.VERSION.RELEASE}, API ${android.os.Build.VERSION.SDK_INT})",
            "Interval: ${interval}ms, mode=$mode, applied switches=$groups",
            "Engine running: ${LiveWallpaperEngineRunning()}"
        )
    }

    private fun LiveWallpaperEngineRunning(): Boolean = try {
        LiveWallpaperService.engineRunning
    } catch (_: Exception) {
        false
    }

    /** 配置导出: groups + global wallpaper settings as one JSON document. */
    suspend fun exportConfigText(): String = withContext(Dispatchers.IO) {
        com.wallpaperswitcher.engine.ConfigBackup.encode(
            com.wallpaperswitcher.engine.ConfigBackup.read(db)
        )
    }

    /** 配置导入: returns how many groups / subscriptions were created. */
    suspend fun importConfigText(
        text: String,
    ): com.wallpaperswitcher.engine.ConfigBackup.ApplyResult =
        withContext(Dispatchers.IO) {
        val config = com.wallpaperswitcher.engine.ConfigBackup.decode(text)
            ?: throw IllegalArgumentException("not a wallpaper-switcher config")
        val result = com.wallpaperswitcher.engine.ConfigBackup.apply(db, config)
        AppLog.d(TAG, "importConfig: ${result.groups} groups, ${result.sources} sources")
        WallpaperSwitchService.poke(getApplication())
        result
    }

    // Theme color (stored as hex string like "#6750A4", empty = system default)
    val themeColor: StateFlow<String> = settingsDao.getValueFlow(SettingsKeys.THEME_COLOR)
        .map { it ?: "" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), "")

    // Light/dark mode: "system" (follow the phone) / "light" / "dark".
    val themeMode: StateFlow<String> = settingsDao.getValueFlow(SettingsKeys.THEME_MODE)
        .map { it ?: SettingsKeys.THEME_MODE_SYSTEM }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS),
            SettingsKeys.THEME_MODE_SYSTEM
        )

    // UI language: a locale tag from SettingsKeys.TRANSLATED_LOCALES, or "system".
    val locale: StateFlow<String> = settingsDao.getValueFlow(SettingsKeys.LOCALE)
        .map { it ?: SettingsKeys.LOCALE_SYSTEM }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS),
            SettingsKeys.LOCALE_SYSTEM
        )

    // --- Combined screen states ---
    //
    // Each screen subscribes to ONE combined StateFlow instead of N separate
    // Room-backed flows. Previously a screen's first composition subscribed to
    // every flow at once (13 for Settings), and each Room query emitted on the
    // main thread at its own time -> the whole screen was recomposed once per
    // emission, spread across several frames right in the middle of the tab
    // transition animation (the 首页↔设置 stutter). A combined flow still runs
    // the same queries, but emits ONE value -> ONE recomposition per change.
    // Declared after all inputs so the property initializers run in order.

    /**
     * Rows that can only be read with READ_MEDIA_* (see the DAO): the home screen
     * uses it to decide whether a missing permission is worth a hint.
     *
     * Declared BEFORE [homeUiState] on purpose - Kotlin initializes properties in
     * declaration order, and `combine(...)` reads this one eagerly.
     */
    private val mediaStoreRowCount: StateFlow<Int> = imageDao.getMediaStoreRowCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), 0)

    // --- Settings flows (rebuilt after the accidental edit that removed them) ---

    val globalIntervalMs: StateFlow<Long> = settingsDao.getValueFlow(SettingsKeys.GLOBAL_INTERVAL_MS)
        .map { it?.toLongOrNull() ?: 60_000L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), 60_000L)

    val globalSwitchMode: StateFlow<SwitchMode> = settingsDao.getValueFlow(SettingsKeys.GLOBAL_SWITCH_MODE)
        .map { name ->
            try {
                SwitchMode.valueOf(name ?: SwitchMode.RANDOM.name)
            } catch (_: Exception) {
                SwitchMode.RANDOM
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), SwitchMode.RANDOM)

    val globalScaleMode: StateFlow<ScaleMode> = settingsDao.getValueFlow(SettingsKeys.GLOBAL_SCALE_MODE)
        .map { name ->
            try {
                ScaleMode.valueOf(name ?: ScaleMode.FIT.name)
            } catch (_: Exception) {
                ScaleMode.FIT
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), ScaleMode.FIT)

    val clarityMode: StateFlow<String> = settingsDao.getValueFlow(SettingsKeys.CLARITY_MODE)
        .map { it ?: "auto" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), "auto")

    val switchFadeEnabled: StateFlow<Boolean> = settingsDao.getValueFlow(SettingsKeys.SWITCH_FADE_ENABLED)
        .map { it?.toBooleanStrictOrNull() ?: true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), true)

    val rotateMismatchEnabled: StateFlow<Boolean> =
        settingsDao.getValueFlow(SettingsKeys.ROTATE_MISMATCH_ENABLED)
            .map { it?.toBooleanStrictOrNull() ?: true }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), true)

    val rotateMismatchClockwise: StateFlow<Boolean> =
        settingsDao.getValueFlow(SettingsKeys.ROTATE_MISMATCH_CW)
            .map { it?.toBooleanStrictOrNull() ?: true }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), true)

    val switchTransition: StateFlow<String> =
        settingsDao.getValueFlow(SettingsKeys.SWITCH_TRANSITION)
            .map { it ?: SettingsKeys.SWITCH_TRANSITION_DEFAULT }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS),
                SettingsKeys.SWITCH_TRANSITION_DEFAULT
            )

    val lockTimerEnabled: StateFlow<Boolean> = settingsDao.getValueFlow(SettingsKeys.LOCK_TIMER_ENABLED)
        .map { it?.toBooleanStrictOrNull() ?: true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), true)

    val lockIntervalMs: StateFlow<Long> = settingsDao.getValueFlow(SettingsKeys.LOCK_INTERVAL_MS)
        .map { it?.toLongOrNull() ?: 60_000L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), 60_000L)

    val videoSoundEnabled: StateFlow<Boolean> = settingsDao.getValueFlow(SettingsKeys.VIDEO_SOUND_ENABLED)
        .map { it?.toBooleanStrictOrNull() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)

    val autoScanEnabled: StateFlow<Boolean> = settingsDao.getValueFlow(SettingsKeys.AUTO_SCAN_ENABLED)
        .map { it?.toBooleanStrictOrNull() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), false)

    val autoScanIntervalMs: StateFlow<Long> = settingsDao.getValueFlow(SettingsKeys.AUTO_SCAN_INTERVAL_MS)
        .map { it?.toLongOrNull() ?: 86_400_000L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), 86_400_000L)

    val autoScanLastRunAt: StateFlow<Long> = settingsDao.getValueFlow(SettingsKeys.AUTO_SCAN_LAST_RUN_AT)
        .map { it?.toLongOrNull() ?: 0L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), 0L)

    val homeUiState: StateFlow<HomeUiState> = combine(
        groups,
        mediaCounts,
        serviceEnabled,
        lockTimerEnabled,
        mediaStoreRowCount
    ) { g, m, s, lock, storeRows ->
        HomeUiState(
            groups = g,
            mediaCounts = m,
            serviceEnabled = s,
            lockTimerEnabled = lock,
            mediaStoreRowCount = storeRows
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), HomeUiState())

    /**
     * The whole settings screen state, driven by ONE Room query over
     * `app_settings` (see [SettingsProjection] for the per-field parse/default).
     *
     * It used to be a 28-way `combine` of the 28 single-key flows above, so any
     * settings write re-ran all 28 queries and re-read 28 values through a
     * reflection index; the screen also updated field by field, so it could
     * show a mix of loaded and still-default fields. One query = one emission =
     * one consistent state. The single-key flows above stay as they are: other
     * screens and the wallpaper service collect them directly.
     */
    val settingsUiState: StateFlow<SettingsUiState> = settingsDao.getAllFlow()
        .map { rows -> SettingsProjection.of(rows.associate { it.key to it.value }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(FLOW_STOP_TIMEOUT_MS), SettingsUiState())

    fun setThemeColor(hex: String) {
        guardedWrite("保存主题色失败") {
            settingsDao.setString(SettingsKeys.THEME_COLOR, hex)
        }
    }

    /** Light/dark mode: [SettingsKeys.THEME_MODE_SYSTEM] / _LIGHT / _DARK. */
    fun setThemeMode(mode: String) {
        guardedWrite("保存主题模式失败") {
            settingsDao.setString(SettingsKeys.THEME_MODE, mode)
        }
    }

    /** UI language: a tag from [SettingsKeys.TRANSLATED_LOCALES], or "system". */
    fun setLocale(tag: String) {
        guardedWrite("保存语言设置失败") {
            settingsDao.setString(SettingsKeys.LOCALE, tag)
            // Mirror for MainActivity.attachBaseContext, which runs before Room.
            com.wallpaperswitcher.ui.AppLocale.store(getApplication(), tag)
        }
    }

    fun addImage(groupId: Long, uri: Uri, displayName: String) =
        mediaLibrary.addImage(groupId, uri, displayName)

    fun addImages(groupId: Long, uris: List<Uri>, names: List<String>) =
        mediaLibrary.addImages(groupId, uris, names)

    fun addFolder(groupId: Long, folderUri: Uri) =
        mediaLibrary.addFolder(groupId, folderUri)

    /** 「添加壁纸 → 压缩包」：解压其中的图片 / 视频并加进分组。 */
    fun importArchives(groupId: Long, archiveUris: List<Uri>) =
        mediaLibrary.importArchives(groupId, archiveUris)

    /** 「添加壁纸 → Wallpaper Engine 包」：解出 .mpkg 里的主媒体并加进分组。 */
    fun importMpkgs(groupId: Long, packageUris: List<Uri>) =
        mediaLibrary.importMpkgs(groupId, packageUris)

    fun deleteImage(image: WallpaperImage) = mediaLibrary.deleteImage(image)

    fun deleteImages(images: List<WallpaperImage>) = mediaLibrary.deleteImages(images)

    /**
     * Delete images by IDs directly — works across all pages, not just loaded ones.
     */
    fun deleteImagesByIds(ids: Set<Long>) = mediaLibrary.deleteImagesByIds(ids)

    /**
     * Get ALL image IDs in a group (across all pages) for select-all + batch delete.
     */
    suspend fun getAllImageIds(groupId: Long): List<Long> = mediaLibrary.getAllImageIds(groupId)

    /**
     * Scan every media entry in a group and return the ones whose files can no
     * longer be opened (deleted / moved / unreadable).
     */
    suspend fun scanBrokenMedia(groupId: Long): List<WallpaperImage> =
        mediaLibrary.scanBrokenMedia(groupId)
    fun switchNow() {
        // 首页内嵌预览跟着更新：切换在服务里异步执行，等它落盘后再取下一张。
        viewModelScope.launch {
            kotlinx.coroutines.delay(1500)
            refreshNextPreview()
        }
        WallpaperSwitchService.switchNow(getApplication())
    }

    /**
     * Make one media item the displayed wallpaper, applied to the screen(s) its
     * group targets (Paperize-style dual screen):
     * - 桌面 (HOME): the live engine shows it (broadcast) when the engine is
     *   running, otherwise it is written as the static home wallpaper;
     * - 锁屏 (LOCK): always written as the static lock-screen wallpaper (a live
     *   wallpaper cannot render a different image there);
     * - a video/GIF that would have to be written statically is applied as its
     *   first frame, and the user is told so.
     */
    fun setImageAsWallpaper(
        image: WallpaperImage,
        forceSlot: String? = null,
        /**
         * 应用结果回调（可选）。
         *
         * 调用方如果自己有"成功"提示（例如「最近显示」推回时弹的"已推回"），
         * 必须用这个回调决定要不要弹：失败时 Controller 自己会发失败 Toast
         * （分组被禁用 / 文件读不了 / 正忙），那时再弹一句"已推回"就是自相矛盾。
         */
        onResult: ((Boolean) -> Unit)? = null,
    ) = applyCtl.applyToScreen(image, forceSlot, onResult)

    /**
     * Live wallpaper flow: the media becomes the displayed item and the SYSTEM
     * live-wallpaper preview/confirmation screen is ALWAYS shown (even when our
     * engine is already running) so the user explicitly confirms the change.
     */
    fun setAsLiveWallpaper(image: WallpaperImage) = applyCtl.applyAsLive(image)

    /**
     * Opens the system live-wallpaper preview for this app's service.
     *
     * @return `false` when neither the preview nor the chooser could be
     * started, so the caller can say so instead of appearing dead.
     */
    private fun launchLiveWallpaperPicker(): Boolean {
        try {
            val intent = android.content.Intent(android.app.WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                putExtra(
                    android.app.WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    android.content.ComponentName(getApplication(), com.wallpaperswitcher.wallpaper.LiveWallpaperService::class.java)
                )
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            getApplication<Application>().startActivity(intent)
            return true
        } catch (e: Exception) {
            AppLog.w(TAG, "ACTION_CHANGE_LIVE_WALLPAPER failed: ${e.message}")
            try {
                val intent = android.content.Intent(android.app.WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                getApplication<Application>().startActivity(intent)
                return true
            } catch (e2: Exception) {
                AppLog.e(TAG, "no live-wallpaper picker available", e2)
                return false
            }
        }
    }

    private suspend fun refreshCount(groupId: Long) {
        mediaWindow.setTotal(imageDao.getImageCountByGroup(groupId))
        // Don't reload images here - let the UI trigger paged loading
        // This avoids OOM when adding large folders
    }

    /**
     * Reload the full image list of the selected group (call from UI after
     * adds/deletes so the grid reflects the database).
     */
    fun refreshImages() {
        val groupId = _selectedGroupId.value ?: return
        loadAllImages(groupId)
    }

    // ======== Folder scanning (background) ========

    /** Cached device-folder scan (see [MediaLibraryController.loadScannedFolders]). */
    suspend fun loadScannedFolders(): List<ScannedFolder> = mediaLibrary.loadScannedFolders()

    /** Force a fresh MediaStore folder scan. */
    suspend fun rescanFolders(): List<ScannedFolder> = mediaLibrary.rescanFolders()

    /** Import several scanned folders into a group (images + videos, deduped). */
    fun importScannedFolders(groupId: Long, folders: List<ScannedFolder>) =
        mediaLibrary.importScannedFolders(groupId, folders)
}
