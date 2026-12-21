package com.wallpaperswitcher.wallpaper

import com.wallpaperswitcher.util.AppLog
import com.wallpaperswitcher.util.LogText

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.MotionEvent
import android.view.SurfaceHolder
import com.wallpaperswitcher.data.*
import com.wallpaperswitcher.engine.BitmapUtils
import com.wallpaperswitcher.engine.BlurTuning
import com.wallpaperswitcher.engine.ClarityMode
import com.wallpaperswitcher.engine.EnhanceMode
import com.wallpaperswitcher.engine.GroupPick
import com.wallpaperswitcher.engine.MediaPick
import com.wallpaperswitcher.engine.MediaScanner
import com.wallpaperswitcher.engine.MediaProbe
import com.wallpaperswitcher.engine.MediaTypes
import com.wallpaperswitcher.engine.ScreenPowerPolicy
import com.wallpaperswitcher.engine.dropGoneMedia
import com.wallpaperswitcher.engine.SwitchPicking
import com.wallpaperswitcher.engine.WallpaperApplier
import com.wallpaperswitcher.engine.WallpaperGeometry
import com.wallpaperswitcher.engine.WallpaperTarget
import com.wallpaperswitcher.service.WallpaperSwitchService
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class SwitchRequest(
    val source: String,
    val targetId: Long? = null,
    /**
     * Non-zero when the tick belongs to one group with its own switch rhythm
     * (see GroupPacing): the engine then picks the next media of THAT group
     * instead of the whole screen.
     */
    val groupId: Long = 0L,
)


class LiveWallpaperService : WallpaperService() {

    companion object {
        private const val TAG = "LiveWallpaperService"
        // The live wallpaper surface IS the home screen, so the engine picks
        // only from groups whose 应用位置 includes 桌面 (HOME / BOTH). Groups
        // reserved for the lock screen are applied there by the static path.
        private val HOME_SLOT = com.wallpaperswitcher.engine.WallpaperTarget.SLOT_HOME
        const val ACTION_SWITCH = "com.wallpaperswitcher.ACTION_SWITCH"
        const val EXTRA_TARGET_ID = "target_id"
        /** The group a per-group timer tick belongs to (0 = the whole screen). */
        const val EXTRA_GROUP_ID = "group_id"
        const val EXTRA_SOURCE = "switch_source"
        const val SOURCE_TIMER = "timer"
        const val SOURCE_UNLOCK = "unlock"
        /** 视频播完再切: the held timed switch, run when the clip ends. */
        const val SOURCE_VIDEO_END = "video-end"
        const val SOURCE_MANUAL = "manual"
        const val SOURCE_DOUBLE_TAP = "double-tap"
        /** User tapped 下一张 on the foreground notification. */
        const val SOURCE_NOTIFICATION = "notification"
        /** User tapped the floating switch button (see FloatingSwitchButton). */
        const val SOURCE_FLOATING = "floating-tap"

        /** 悬浮按钮「快速双击」= 回到上一张。 */
        const val SOURCE_FLOATING_PREVIOUS = "floating-double-tap"
        /**
         * How long after the picker closes to wait for the REAL engine before
         * deciding the user cancelled (see onDestroy). The real engine is created
         * by the system as part of confirming, typically within a few hundred ms.
         */
        private const val PICK_CANCEL_GRACE_MS = 1_500L

        /** 「上一张」最多能连退多少张（内存里保留，进程重启即清空）。 */
        private const val BACK_STACK_KEEP = 20

        /** 「上一张」在回退栈为空时，从 recent_shown 往回找几张。 */
        private const val RECENT_FALLBACK_LIMIT = 20
        /**
         * How long a CONFIRMED pick waits before it applies the media.
         *
         * Short on purpose: the user just tapped 设置壁纸 and is looking at the
         * desktop, so the picked media has to appear right away. The old 1.5s
         * cancel-grace made the wallpaper sit unchanged for ~2s (user report:
         * 点击设置壁纸后卡顿). 250ms is still enough to let a ROM that re-creates
         * the service hand over to the new engine (that path is detected by the
         * generation counter before anything else happens).
         */
        private const val PICK_CONFIRM_GRACE_MS = 250L
        /**
         * Delay before the lock/slot correction runs after a confirmed pick.
         * That correction writes a static wallpaper (full-screen decode + JPEG
         * encode), which must not compete with the desktop switch and the system
         * dialog's closing animation the user is looking at.
         */
        private const val PICK_CONFIRM_ENFORCE_DELAY_MS = 1_200L
        /**
         * Fire-and-forget bookkeeping that must survive the engine scope being
         * cancelled in onDestroy (e.g. the shuffle deck flush), with the same
         * uncaught-failure guard as the engine's own scope.
         */
        private val ioScope = CoroutineScope(
            Dispatchers.IO + SupervisorJob() + com.wallpaperswitcher.util.logCoroutineFailures(TAG)
        )
        /**
         * Attempts before a failed shuffle-progress write is dropped (it is only
         * a hint).
         *
         * The writes themselves need no serialization any more: since schema v6
         * the deck is one row per shown media and the insert is idempotent
         * (INSERT OR IGNORE), so an "older" write cannot resurrect ids the way a
         * whole-deck snapshot could. That removed the mutex + write-stamp pair the
         * comma-separated version needed.
         */
        /**
         * Delay before a blocked redraw is retried, and how many retries one
         * episode may use (see [retryDrawCurrentImageSoon]). The budget has to
         * cover the longest legitimate wait - a media load that hits its 15s
         * timeout with `switchInProgress` still set - plus its settling time,
         * while still bounding a wedged state (200 x 100ms = 20s).
         */
        private const val REDRAW_RETRY_DELAY_MS = 100L
        private const val REDRAW_RETRY_LIMIT = 200
        /**
         * How long the LOCK screen may cover the wallpaper before its
         * decoder/drawable is released instead of parked.
         *
         * Only the lock screen releases (see [scheduleMediaReleaseWhileLocked]):
         * a wallpaper that is merely covered by another app keeps its parked
         * decoder, so returning to the desktop resumes from the same frame.
         * While locked nobody sees the restart that releasing it causes.
         */
        private const val MEDIA_RELEASE_AFTER_SCREEN_OFF_MS = 10_000L
        /**
         * 锁屏壁纸探测的节流间隔：WallpaperManager 的 id 查询是一次 binder 调用，
         * 不能挂在每次 power-save 重判的路径上。
         */
        private const val LOCK_SCREEN_PROBE_MS = 30_000L
        // How many alternative media a switch tries when the picked one is on
        // the "recently failed to start" blocklist.

        @Volatile
        var engineRunning = false
            private set

        /**
         * True when the engine could not open the database (corrupt file, disk
         * error). The engine keeps running - it just cannot render anything - and
         * this flag makes that state visible in the exported runtime report
         * instead of only in one log line.
         */
        @Volatile
        var databaseUnavailable = false
            private set

        /**
         * True while the SYSTEM live-wallpaper picker is showing a preview of
         * this service.
         *
         * The picker binds a preview engine ("isPreview") for as long as the
         * dialog is open, so this flag is a precise "the user is in the system
         * dialog right now" signal - also when the dialog was opened from the
         * system wallpaper settings instead of from this app.
         *
         * While it is set the timers must not write a static wallpaper: such a
         * write changes the system wallpaper underneath the dialog, the picker
         * tears its preview down mid-apply and crashes (AOSP picker:
         * `WallpaperConnection.connect()` on a null reference - reproduced on the
         * AOSP 14 emulator), and on the tablet it showed up as "设置动态壁纸后
         * 又要重新设置" - the just-applied live wallpaper replaced by a static
         * image.
         */
        @Volatile
        private var previewEngineActive = false
        @Volatile
        private var previewEngineSince = 0L
        /**
         * How many times a REAL (non-preview) engine has been created in this
         * process. A preview engine remembers the value it started with, so its
         * onDestroy can tell "the user confirmed and the system created the real
         * engine" (counter moved on) from "the user cancelled the picker"
         * (counter unchanged).
         *
         * The old test was `engineRunning`, which is TRUE the whole time when our
         * live wallpaper is already the active one - i.e. exactly when a second
         * pick is made - so a cancelled pick was never cleared (tablet log
         * 09-20 23:32: a picker opened and dismissed, and `manual_pick_media_id`
         * stayed in the database; within its 3-minute freshness window any engine
         * recreation would have written that unconfirmed media to the lock
         * screen).
         */
        @Volatile
        private var realEngineGeneration = 0L
        /**
         * HOME cursor value before the last "click an image" pick, and the media
         * that pick previewed.
         *
         * The picker's preview engine renders `LAST_IMAGE_ID`, so setAsLiveWallpaper
         * moves that cursor to make the preview show the tapped media. If the user
         * then CANCELS, the cursor must be moved back: otherwise the real engine,
         * on becoming visible again, compares the cursor with what it is showing,
         * decides the media changed and applies the previewed image - i.e. the
         * home wallpaper changed even though nothing was confirmed (user report:
         * 「点击图片弹出系统动态壁纸界面，就设置了动态壁纸」/「还是会出现」).
         */
        @Volatile private var previewPickPreviousHomeId = -1L
        @Volatile private var previewPickHomeId = -1L
        @Volatile private var previewPickAtMs = 0L
        /**
         * 同一次「设为动态壁纸」里**分组游标**的旧值，用于取消时回滚：
         * 顺序模式取的是 `group_schedule.lastMediaId`，那次点击也把它写成了被选的
         * 那张。用户在系统预览页按取消时，必须连这个游标一起还原 —— 否则顺序会
         * 从"用户其实没确认的那张"往下走，白白跳过一张。
         *
         * -1 = 这次没有写过分组游标（非顺序模式 / 没有分组），不需要回滚。
         */
        @Volatile private var previewPickGroupId = -1L
        @Volatile private var previewPickPreviousGroupMediaId = -1L
        /**
         * True when a REAL (non-preview) engine was created after the current
         * pick - i.e. the user confirmed the system dialog. Decided by the engine
         * creation itself, not by the delayed cancel heuristic, so it is correct
         * even on ROMs that reuse/re-create engines in an unusual order.
         */
        @Volatile private var realApplySincePick = false
        /**
         * A pending pick is only trusted for this long: a picker that died without
         * its onDestroy must not block the engine's redraws forever.
         */
        private const val PREVIEW_PICK_MAX_AGE_MS = 120_000L

        /**
         * Remember the pick's HOME cursor move. Called by the ViewModel right
         * after [SettingsKeys.LAST_IMAGE_ID] has been written for a tap-to-set.
         */
        fun notePreviewPick(previousHomeId: Long, pickedId: Long) {
            previewPickPreviousHomeId = previousHomeId
            previewPickHomeId = pickedId
            previewPickAtMs = SystemClock.elapsedRealtime()
            realApplySincePick = false
        }

        /**
         * 记下这次「设为动态壁纸」写掉的分组游标旧值，供取消时回滚
         * （见 [previewPickGroupId] 与 [restoreHomeCursorAfterCancelledPick]）。
         * 没写分组游标时传 -1。
         */
        fun notePreviewPickGroupCursor(groupId: Long, previousMediaId: Long) {
            previewPickGroupId = groupId
            previewPickPreviousGroupMediaId = previousMediaId
        }

        /**
         * True while a tap-to-set may still be cancelled: the engine must not
         * apply the cursor the picker's preview moved (see notePreviewPick).
         */
        internal fun hasPendingPreviewPick(): Boolean =
            previewPickHomeId >= 0L &&
                !realApplySincePick &&
                SystemClock.elapsedRealtime() - previewPickAtMs < PREVIEW_PICK_MAX_AGE_MS

        /** A confirmed pick keeps its cursor; forget the pending restore. */
        private fun clearPendingPreviewPick() {
            previewPickPreviousHomeId = -1L
            previewPickHomeId = -1L
            previewPickAtMs = 0L
            realApplySincePick = false
            previewPickGroupId = -1L
            previewPickPreviousGroupMediaId = -1L
        }

        /**
         * HOME cursor as the target of a confirmed pick, for the case where the
         * preview session no longer knows the picked id (see the caller).
         *
         * Returns 0 unless the cursor still points at a media whose group is
         * ENABLED and targets the home screen: a disabled group's media must never
         * be pushed to the engine (user report: 「当分组图片未启用时，里面的图片仍能
         * 设置为壁纸」), and a lock-only media has no business on the desktop.
         */
        private suspend fun homeCursorForConfirmedPick(context: Context): Long {
            return try {
                val appDb = AppDatabase.getInstance(context)
                val cursor = appDb.settingsDao().getLong(SettingsKeys.LAST_IMAGE_ID, 0L)
                if (cursor <= 0L) return 0L
                val media = appDb.wallpaperImageDao().getImageById(cursor) ?: return 0L
                val group = appDb.wallpaperGroupDao().getGroupById(media.groupId) ?: return 0L
                if (!group.isEnabled) return 0L
                if (!com.wallpaperswitcher.engine.WallpaperTarget
                        .fromName(group.target).includesHome
                ) {
                    return 0L
                }
                cursor
            } catch (_: Exception) {
                0L
            }
        }

        /**
         * Undo the HOME cursor move of a pick the user cancelled (see the fields
         * above). Only restores when the cursor still points at the previewed
         * media, so a newer pick or switch is never clobbered.
         */
        internal fun restoreHomeCursorAfterCancelledPick(context: Context) {
            val previous = previewPickPreviousHomeId
            val picked = previewPickHomeId
            val confirmed = realApplySincePick
            // 分组游标也要回滚：顺序模式读的是它，不回滚就等于用户"确认"了那张。
            val groupId = previewPickGroupId
            val previousGroupMedia = previewPickPreviousGroupMediaId
            clearPendingPreviewPick()
            // A real engine appeared since the pick: the user confirmed, the
            // cursor is exactly where it belongs.
            if (picked < 0L || confirmed) return
            val appContext = context.applicationContext
            ioScope.launch {
                try {
                    val db = AppDatabase.getInstance(appContext)
                    val dao = db.settingsDao()
                    val current = dao.getLong(SettingsKeys.LAST_IMAGE_ID, 0L)
                    if (current != picked) return@launch
                    dao.setLong(SettingsKeys.LAST_IMAGE_ID, previous.coerceAtLeast(0L))
                    // 分组游标：只在它还是被取消的那张时才还原（期间可能已经有
                    // 定时切换把它往前推过，那就不要再动它）。
                    if (groupId > 0L) {
                        try {
                            val scheduleDao = db.groupScheduleDao()
                            val slot = WallpaperTarget.SLOT_HOME
                            val row = scheduleDao.get(groupId, slot)
                            if (row?.lastMediaId == picked) {
                                scheduleDao.ensureRow(groupId, slot)
                                scheduleDao.updateLastMedia(
                                    groupId,
                                    slot,
                                    if (previousGroupMedia >= 0L) previousGroupMedia else 0L,
                                    System.currentTimeMillis(),
                                )
                                AppLog.d(
                                    TAG,
                                    "Pick cancelled: group $groupId cursor rolled back to " +
                                        "${if (previousGroupMedia >= 0L) previousGroupMedia else 0L}",
                                )
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    AppLog.d(
                        TAG,
                        "Pick cancelled: HOME cursor restored to ${previous.coerceAtLeast(0L)}"
                    )
                } catch (_: Throwable) {
                }
            }
        }
        /**
         * How long the "system dialog is open" hold may last. It is released by
         * the preview engine's onDestroy and by the real engine's onCreate; this
         * bound only covers the case where the picker died without calling
         * either, so the timers can never be frozen permanently.
         */
        private const val PREVIEW_DIALOG_MAX_HOLD_MS = 5 * 60_000L

        /**
         * See [previewEngineActive]: true while the hold is still valid. Once the
         * bound is exceeded the picker must have died without calling either
         * onDestroy or the real engine's onCreate, so the flag is cleared here -
         * leaving it set made a later `onCreate` of a *preview* engine the only
         * way to refresh the timestamp, i.e. the hold could be re-armed long
         * after the dialog was gone.
         */
        fun isPreviewDialogOpen(): Boolean {
            if (!previewEngineActive) return false
            if (SystemClock.elapsedRealtime() - previewEngineSince >= PREVIEW_DIALOG_MAX_HOLD_MS) {
                previewEngineActive = false
                return false
            }
            return true
        }
        /**
         * Hide the floating double-tap button immediately. Called when the app
         * opens so the hotspot vanishes before the engine's visibility
         * callback catches up (which would otherwise lag during the window
         * transition).
         */
        fun dismissFloatingButtonIfAny() {
            activeEngine?.hideFloatingButtonNow()
        }

        /**
         * Our own activity became visible / was hidden (MainActivity.onStart /
         * onStop).
         *
         * The engine's own onVisibilityChanged lags behind the app-open window
         * animation, and while it lags the wallpaper still counts as visible: the
         * video's audio kept playing and the floating button kept showing for a
         * moment after the app opened ("打开应用时声音无法立刻关闭，还有悬浮旋钮").
         * Reporting the state explicitly makes both react in the same frame.
         *
         * Process-wide on purpose: the engine may not exist yet when the activity
         * starts (cold start), and a freshly created engine reads the flag.
         */
        @Volatile private var appForeground = false

        /**
         * 我们自己的界面当前是否可见（有 Activity 处于 started 状态）。
         *
         * 与 [setAppForeground] 的区别：这是**由 Activity 生命周期直接驱动**的
         * 计数式状态（[android.app.Application.ActivityLifecycleCallbacks] 的
         * onActivityStarted/Stopped），不是"打开/退出时翻一次"的闩锁，也不会过期。
         *
         * 悬浮按钮用它判断"是不是在应用里"：以前用的是带 4 秒时限的闸门，
         * 用户把应用放在前台超过 4 秒后闸门就过期了 —— 此时锁屏再解锁，
         * 判定会认为"不在应用里"，悬钮直接盖在应用界面上（用户报告）。
         */
        @Volatile private var ownUiVisible = false

        fun noteOwnUiVisible(visible: Boolean) {
            ownUiVisible = visible
            if (visible) {
                // 自己的界面刚回到前台：**立刻**收起悬钮。
                // 解锁时序里 ACTION_USER_PRESENT 常常比 onActivityStarted 早，
                // 解锁逻辑可能先判"不在应用里"把按钮显示了出来 —— 这里在同一帧
                // 把它收掉，用户看不到那 2~3 秒的闪现。
                try {
                    activeEngine?.hideFloatingButtonNow()
                } catch (_: Throwable) {
                }
            }
        }

        fun ownUiVisible(): Boolean = ownUiVisible

        fun setAppForeground(foreground: Boolean) {
            appForeground = foreground
            activeEngine?.applyAppForeground(foreground)
        }

        /**
         * True while our own UI (MainActivity) is in the foreground.
         *
         * Read by [com.wallpaperswitcher.service.WallpaperSwitchService]'s home
         * timer: the desktop wallpaper cannot be seen behind our app, so the
         * timed switch is allowed to run once per foreground episode and then
         * stays idle (see SwitchPicking.shouldIdleWhileAppInForeground).
         *
         * Process-wide on purpose: the timer service and the UI share this
         * process, and the flag must survive the engine being recreated (MIUI
         * kills the wallpaper engine in the background all the time).
         */
        fun isAppForeground(): Boolean = appForeground
        /**
         * Direct switch trigger for the floating button: bypasses the broadcast
         * round-trip so a double-tap feels instant.
         */
        fun requestSwitchFromOutside(source: String, groupId: Long = 0L): Boolean {
            return activeEngine?.requestSwitchFromOutside(source, groupId) ?: false
        }

        /**
         * 「上一张」：回到最近显示过的上一张壁纸（悬浮按钮快速双击）。
         *
         * @return false 表示没有历史可退（或当前没有活着的引擎）。
         */
        fun requestPreviousFromOutside(source: String = SOURCE_FLOATING_PREVIOUS): Boolean {
            return activeEngine?.requestPreviousFromOutside(source) ?: false
        }
        /**
         * Apply one specific media in the running engine.
         *
         * Used when the user confirmed a "click a picture" pick on a ROM that
         * did not re-create the wallpaper service (see the confirm detection in
         * the preview engine's onDestroy): the engine is still alive showing the
         * PREVIOUS media, so nothing would change on screen without this push.
         * Goes through the normal switch queue (same path as a manual pick), so
         * an engine that is already showing this media logs "already playing,
         * skip" instead of restarting it.
         *
         * @return true when a live engine accepted the request.
         */
        internal fun pushConfirmedPickToEngine(targetId: Long): Boolean {
            val engine = activeEngine
            if (engine == null) {
                // No live engine is owning the HOME screen right now (static
                // mode, or MIUI has not re-bound us yet): the cursor was kept,
                // so the next engine start renders the confirmed media.
                AppLog.w(TAG, "Confirmed pick: no live engine to apply id=$targetId (cursor kept)")
                return false
            }
            AppLog.d(TAG, "Confirmed pick pushed to the live engine: id=$targetId")
            engine.requestTargetFromOutside(SOURCE_MANUAL, targetId)
            return true
        }

        /**
         * 悬浮按钮「长按预览」确认：把**用户刚刚预览到的那一张**交给引擎。
         *
         * 为什么不复用 [requestSwitchFromOutside]：那是一条普通的"再挑一次"
         * （屏幕级或按分组节奏），而预览是 [com.wallpaperswitcher.engine.NextPreview]
         * 按"下一次该轮到谁"算出来的 —— 只要有任何分组带自己的间隔，两条路径
         * 就是不同的池子，于是用户看到"预览 A、切过去 B"。这里按 id 精确应用，
         * 预览看到什么就得到什么。
         *
         * 返回 false 表示引擎没接（静态模式 / 进程刚起）：调用方不该假装成功。
         */
        internal fun applyPreviewedMedia(mediaId: Long): Boolean =
            pushConfirmedPickToEngine(mediaId)

        /**
         * Re-evaluate the floating button immediately (e.g. after the user
         * returns from granting the overlay permission) instead of waiting for
         * the next visibility change.
         */
        fun refreshFloatingButtonIfAny() {
            activeEngine?.refreshFloatingButtonNow()
        }
        /**
         * 过渡动画 setting changed: adopt it in the running engine so the next
         * switch already uses it (the engine also reads the setting per switch,
         * so a killed/recreated engine picks it up too).
         */
        fun applyTransitionFromSettings(context: Context, mode: String) {
            activeEngine?.applyTransitionMode(mode)
        }
        /**
         * 静态图微动效 setting changed: adopt it in the running engine (the
         * engine also reads the setting before every switch, so a
         * killed/recreated engine picks it up too).
         */
        fun applyKenBurnsFromSettings(context: Context, enabled: Boolean) {
            activeEngine?.applyKenBurnsEnabled(enabled)
        }

        /** 放大算法（FSR1 / Anime4K）开关变化：立刻应用并重绘当前静态图。 */
        fun applyEnhanceModeFromSettings(context: Context, mode: Int) {
            activeEngine?.applyEnhanceMode(mode)
        }

        /**
         * 图片柔化（模糊 + 压暗）即时生效：设置页拖滑块时直接推给运行中的引擎，
         * 由渲染器重绘当前静态图；视频在播时下一张图片生效。无引擎时是 no-op。
         */
        fun applyBlurFromSettings(context: Context, radiusPx: Float) {
            activeEngine?.applyBlurNow(radiusPx)
        }

        /**
         * Low-memory callback forwarded from the Application: release optional
         * memory (the prefetched next image) while keeping the displayed media
         * intact. No-op when the engine is not alive.
         */
        fun onTrimMemory(level: Int) {
            if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) return
            activeEngine?.trimMemoryNow()
        }

        /**
         * True when a switch started now can actually be presented: the active
         * engine's EGL surface is ready. The timer uses this to hold back its
         * catch-up switch for a moment after the screen comes back on, when the
         * wallpaper surface is still being recreated (rendering into it would
         * leave the wallpaper black).
         */
        fun isRenderSurfaceReady(): Boolean = activeEngine?.isRenderSurfaceReadyNow() == true

        /**
         * 壁纸此刻对用户是否可见（引擎自己的判定，比 UsageStats 准得多）。
         *
         * `null` = 引擎没在跑（静态壁纸模式），调用方应退回别的判据。
         * 判据来自 [WallpaperRenderer.powerSaveMode]：系统在壁纸被盖住/熄屏时
         * 会把它置 true，桌面露出时置 false —— 桌面是 Flutter 重写的也不影响，
         * 这是 surface 层面的可见性，不是"谁在前台"的猜测。
         */
        fun isWallpaperVisibleNow(): Boolean? = activeEngine?.wallpaperVisibleNow()

        /**
         * 本次亮屏会话是否停在锁屏界面：定时切换据此**整段**跳过，不靠每拍采样。
         *
         * `null`（没有引擎实例）= 不知道，调用方退回 KeyguardManager 判据。
         */
        internal fun isLockScreenSessionActive(): Boolean? =
            activeEngine?.lockScreenSessionActive()


        /**
         * True when the HOME screen currently shows OUR live wallpaper.
         *
         * `engineRunning` can be stale for a moment - the engine process was
         * killed in the background (very common on MIUI/HyperOS) or a preview
         * engine just tore down - while WallpaperManager still reports this
         * service as the live wallpaper. Writing a static bitmap in that state
         * silently replaces the live wallpaper, so every static HOME write
         * checks this first and hands the switch to the engine instead.
         */
        fun isHomeLiveWallpaper(context: Context): Boolean {
            return try {
                val info = android.app.WallpaperManager.getInstance(context).wallpaperInfo
                info?.component?.packageName == context.packageName
            } catch (_: Exception) {
                false
            }
        }
        @Volatile
        private var activeEngine: LiveWallpaperEngine? = null
    }

    override fun onCreateEngine(): Engine = LiveWallpaperEngine()

    inner class LiveWallpaperEngine : Engine() {

        private val scope = CoroutineScope(
            Dispatchers.IO + SupervisorJob() + com.wallpaperswitcher.util.logCoroutineFailures(TAG)
        )
        private val mainHandler = Handler(Looper.getMainLooper())
        /**
         * Bitmap decode / orientation / placeholder helpers live in their own
         * loader; the engine supplies the current scale + auto-rotate state.
         */
        private val bitmapLoader = MediaBitmapLoader(
            context = applicationContext,
            host = object : MediaBitmapLoader.Host {
                override fun metrics(): android.util.DisplayMetrics =
                    this@LiveWallpaperEngine.getMetrics()
                override fun scaleMode(): ScaleMode =
                    this@LiveWallpaperEngine.currentScaleMode
                override fun autoRotateMismatch(): Boolean =
                    this@LiveWallpaperEngine.autoRotateMismatch
                override fun autoRotateClockwise(): Boolean =
                    this@LiveWallpaperEngine.autoRotateClockwise
                override fun cachedScreenSize(): Pair<Int, Int> =
                    cachedScreenW.toInt() to cachedScreenH.toInt()
            },
        )
        /**
         * The video session (playback start/stop, stall watchdog, resume
         * position after a lock release) lives in its own controller; the
         * engine supplies the surface/renderer and handles failures.
         */
        private val video = VideoSessionController(
            context = applicationContext,
            scope = scope,
            tag = TAG,
            host = object : VideoSessionController.Host {
                override fun surfaceReady(): Boolean =
                    this@LiveWallpaperEngine.surfaceReady
                override fun renderer(): WallpaperRenderer? =
                    this@LiveWallpaperEngine.renderer
                override fun onVideoStartFailed() =
                    this@LiveWallpaperEngine.recovery.onVideoStartFailed()
                override fun recoveryFailCount(): Int =
                    this@LiveWallpaperEngine.recovery.failCount()
                override fun setRecoveryFailCount(value: Int) {
                    // 看门狗只会在"健康播放"时把它清零（见 VideoSessionController）。
                    if (value == 0) this@LiveWallpaperEngine.recovery.resetFailCount()
                }
                override fun videoGeneration(): Int =
                    this@LiveWallpaperEngine.renderer?.videoGeneration?.get() ?: -1
            },
        )
        /**
         * 媒体失败恢复（坏视频/坏 GIF/解不开的图片 + 失效清理 + 类型修复）见
         * [MediaFailureRecovery]；引擎只提供表面/渲染器与恢复切换的入口。
         */
        private lateinit var recovery: MediaFailureRecovery
        private fun createRecovery() = MediaFailureRecovery(
            context = applicationContext,
            db = db,
            scope = scope,
            tag = TAG,
            host = object : MediaFailureRecovery.Host {
                override fun lastDisplayedId(): Long =
                    this@LiveWallpaperEngine.lastDisplayedId
                override fun setLastDisplayedId(id: Long) {
                    this@LiveWallpaperEngine.lastDisplayedId = id
                }
                override fun engineDestroyed(): Boolean =
                    this@LiveWallpaperEngine.engineDestroyed
                override fun isVisible(): Boolean = this@LiveWallpaperEngine.isVisible
                override fun surfaceReady(): Boolean =
                    this@LiveWallpaperEngine.surfaceReady
                override fun switchInProgress(): Boolean =
                    this@LiveWallpaperEngine.switchInProgress
                override fun renderer(): WallpaperRenderer? =
                    this@LiveWallpaperEngine.renderer
                override fun currentScaleMode(): ScaleMode =
                    this@LiveWallpaperEngine.currentScaleMode
                override fun mainHandler(): Handler = this@LiveWallpaperEngine.mainHandler
                override fun releaseRetiredBitmap() =
                    this@LiveWallpaperEngine.releaseRetiredBitmap()
                override fun presentStillFrame(frame: Bitmap, mediaId: Long) {
                    val old = this@LiveWallpaperEngine.currentBitmap
                    this@LiveWallpaperEngine.currentBitmap = frame
                    if (old != null && old !== frame && !old.isRecycled) old.recycle()
                    this@LiveWallpaperEngine.renderer?.showImage(frame, currentScaleMode)
                    this@LiveWallpaperEngine.lastDisplayedId = mediaId
                }
                override fun loadFirstFrame(uri: String, positionUs: Long): Bitmap? =
                    this@LiveWallpaperEngine.videoFirstFrame(uri, positionUs)
                override fun requestRecoverySwitch(groupId: Long) {
                    this@LiveWallpaperEngine.switchQueue.request("recovery", null, groupId)
                }
            },
        )
        /**
         * 「预解码下一张」的决策见 [PrefetchController]；缓存 [prefetch] 仍由引擎
         * 共享持有（切换路径要 take/clear）。
         */
        private lateinit var prefetcher: PrefetchController
        /**
         * 一次切换的完整流程见 [SwitchExecutor]；引擎只暴露渲染状态与
         * 清图/退位/淡入三个动作。
         */
        private lateinit var switchExec: SwitchExecutor
        /**
         * GIF playback lives in its own controller (render thread, ping-pong
         * buffers, health watchdog); the engine only supplies state callbacks.
         */
        private val gif = GifPlaybackController(
            context = applicationContext,
            scope = scope,
            mainHandler = mainHandler,
            tag = TAG,
            decodeTimeoutMs = MediaBitmapLoader.BITMAP_LOAD_TIMEOUT_MS,
            host = object : GifPlaybackController.Host {
                override fun surfaceReady(): Boolean = this@LiveWallpaperEngine.surfaceReady
                override fun engineDestroyed(): Boolean = this@LiveWallpaperEngine.engineDestroyed
                override fun powerSaveMode(): Boolean = renderer?.powerSaveMode == true
                override fun currentScaleMode(): ScaleMode = this@LiveWallpaperEngine.currentScaleMode
                override fun autoRotateClockwise(): Boolean = this@LiveWallpaperEngine.autoRotateClockwise
                override fun screenMaxPx(): Int = bitmapLoader.screenMaxPx()
                override fun shouldRotateForScreen(width: Int, height: Int): Boolean =
                    bitmapLoader.shouldRotateMediaForScreen(width, height)
                override fun rotate90(bitmap: Bitmap, clockwise: Boolean): Bitmap =
                    bitmapLoader.rotateBitmap90(bitmap, clockwise)
                override fun loadBakedBitmap(uri: String): Bitmap? =
                    bitmapLoader.loadBakedBitmap(uri)
                override fun showImage(bitmap: Bitmap, scaleMode: ScaleMode) {
                    renderer?.showImage(bitmap, scaleMode)
                }
                override fun showGifFrame(bitmap: Bitmap, scaleMode: ScaleMode): Boolean =
                    renderer?.showGifFrame(bitmap, scaleMode) ?: false
                override fun isCurrentMedia(mediaId: Long): Boolean =
                    lastDisplayedId == mediaId
                override fun presentGifFallback(bitmap: Bitmap, mediaId: Long) {
                    if (engineDestroyed || lastDisplayedId != mediaId) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        return
                    }
                    val old = currentBitmap
                    currentBitmap = bitmap
                    if (old != null && old !== bitmap && !old.isRecycled) old.recycle()
                    renderer?.showImage(bitmap, currentScaleMode)
                    AppLog.d(TAG, "GIF fallback frame shown: ${bitmap.width}x${bitmap.height}")
                }
                override fun onGifSuccess(mediaId: Long) = recovery.markSuccess(mediaId)
                override fun onGifFailed(mediaId: Long) =
                    this@LiveWallpaperEngine.recovery.onGifFailed(mediaId)
            },
        )

        /**
         * 壁纸窗口的现场像素尺寸；未知返回 null。
         *
         * 读的是引擎缓存的 surface 尺寸（`onSurfaceChanged` 写入），不是 View 的
         * 测量结果 —— 壁纸进程里没有 View 层级，只有 SurfaceHolder 给的真实像素。
         */
        /** 屏幕当前刷新率（Hz）；读不到返回 0，控制器按 60 处理。 */
        private fun displayRefreshRate(): Float = try {
            val dm = getSystemService(android.content.Context.DISPLAY_SERVICE)
                as? android.hardware.display.DisplayManager
            dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate ?: 0f
        } catch (_: Throwable) {
            0f
        }

        private fun windowSizeOrNull(): Pair<Int, Int>? {
            val w = cachedScreenW.toInt()
            val h = cachedScreenH.toInt()
            return if (w > 0 && h > 0) w to h else null
        }

        /**
         * The launcher-independent floating double-tap button lives in its own
         * controller; the engine supplies visibility/foreground state and
         * settings readers.
         */
        private val floating = FloatingButtonController(
            context = applicationContext,
            scope = scope,
            mainHandler = mainHandler,
            host = object : FloatingButtonController.Host {
                override fun isPreview(): Boolean = this@LiveWallpaperEngine.isPreview
                override fun engineDestroyed(): Boolean = this@LiveWallpaperEngine.engineDestroyed
                override fun wallpaperVisible(): Boolean = this@LiveWallpaperEngine.isVisible
                override fun appInForeground(): Boolean = this@LiveWallpaperEngine.appInForeground
                override fun onWindowChanged() = noteFloatingWindowChange()

                override fun onDesktopSideWindowChange() = power.noteFloatingWindowShownOnDesktop()
                override suspend fun buttonEnabled(): Boolean =
                    db.settingsDao().getBool(SettingsKeys.FLOATING_BUTTON_ENABLED, false)
                override suspend fun canDrawOverlays(): Boolean =
                    Settings.canDrawOverlays(applicationContext)
                override suspend fun colorHex(): String = db.settingsDao().getString(
                    SettingsKeys.FLOATING_BUTTON_COLOR,
                    SettingsKeys.FLOATING_BUTTON_COLOR_DEFAULT
                )
                override suspend fun alphaValue(): Long = db.settingsDao().getLong(
                    SettingsKeys.FLOATING_BUTTON_ALPHA,
                    SettingsKeys.FLOATING_BUTTON_ALPHA_DEFAULT.toLong()
                )
                override suspend fun buttonText(): String = db.settingsDao().getString(
                    SettingsKeys.FLOATING_BUTTON_TEXT,
                    SettingsKeys.FLOATING_BUTTON_TEXT_DEFAULT
                )
                override suspend fun buttonImageUri(): String =
                    db.settingsDao().getString(SettingsKeys.FLOATING_BUTTON_IMAGE_URI, "")

                override suspend fun buttonSizeDp(): Int =
                    db.settingsDao().getString(
                        SettingsKeys.FLOATING_BUTTON_SIZE,
                        SettingsKeys.FLOATING_BUTTON_SIZE_DEFAULT.toString(),
                    )?.toIntOrNull() ?: SettingsKeys.FLOATING_BUTTON_SIZE_DEFAULT
            },
        )
        /** Touch / double-tap handling (see [TouchGestureController]). */
        private val touch = TouchGestureController(
            tag = TAG,
            scope = scope,
            density = applicationContext.resources.displayMetrics.density,
            host = object : TouchGestureController.Host {
                override suspend fun doubleTapEnabled(): Boolean =
                    db.settingsDao().getBool(SettingsKeys.DOUBLE_TAP_ENABLED, false)
                override fun requestSwitch() =
                    this@LiveWallpaperEngine.switchQueue.request(SOURCE_DOUBLE_TAP)
            },
        )
        /** Power-save / visibility state (see [PowerSaveController]). */
        private val power = PowerSaveController(
            context = applicationContext,
            mainHandler = mainHandler,
            tag = TAG,
            host = object : PowerSaveController.Host {
                override fun engineDestroyed(): Boolean = this@LiveWallpaperEngine.engineDestroyed
                override fun isPreview(): Boolean = this@LiveWallpaperEngine.isPreview
                override fun appInForeground(): Boolean = this@LiveWallpaperEngine.appInForeground
                override fun rendererPowerSaveMode(): Boolean? = renderer?.powerSaveMode
                override fun setRendererPowerSave(paused: Boolean) {
                    renderer?.powerSaveMode = paused
                }
                override fun muteAudioKeepingVideo() {
                    renderer?.muteAudioKeepingVideo()
                }
                override fun unmuteAudioReanchored() {
                    renderer?.unmuteAudioReanchored()
                }
                override fun resetVideoFrameClock() {
                    renderer?.resetVideoFrameClock()
                }
                override fun nudgeGif() {
                    // ticker 还在 → nudge；被停掉了 → 按最后一次播放请求重播。
                    if (gif.resumeFromHidden()) return
                    // 连重播记录都没有（例如刚切过来）：让引擎重画当前媒体，
                    // drawCurrentImage 的 GIF 分支会重新解码并起 ticker。
                    if (lastDisplayedId > 0L && !engineDestroyed) {
                        scope.launch { drawCurrentImage() }
                    }
                }
            },
        )
        /** Serialized switch queue (see [SwitchQueue]). */
        private val switchQueue = SwitchQueue(
            scope = scope,
            tag = TAG,
            host = object : SwitchQueue.Host {
                override fun isUserTapSource(source: String): Boolean =
                    this@LiveWallpaperEngine.isUserTapSource(source)
                /**
                 * 视频播完再切：定时 tick 撞上视频时整次丢弃（连"Switch start"
                 * 都不打），视频的切换只由播完计数触发。图片照常按定时切。
                 */
                override suspend fun skipTimedSwitchForVideo(source: String): Boolean {
                    if (source != SOURCE_TIMER) return false
                    if (!::db.isInitialized) return false
                    val dao = try {
                        db.settingsDao()
                    } catch (_: Exception) {
                        return false
                    }
                    val optionOn = try {
                        dao.getBool(SettingsKeys.VIDEO_PLAY_TO_END, false)
                    } catch (_: Exception) {
                        false
                    }
                    val decision = SwitchPicking.timerWithVideo(
                        optionEnabled = optionOn,
                        videoActive = switchExec.isVideoActive(),
                        consecutiveDrops = timerDropCount,
                        dropLimit = switchExec.timerDropLimit,
                    )
                    if (decision == SwitchPicking.TimerWithVideo.DROP) {
                        timerDropCount += 1
                        AppLog.d(
                            TAG,
                            "Timed switch skipped: the video switches after its own passes" +
                                " (drops=$timerDropCount)"
                        )
                        return true
                    }
                    if (timerDropCount > 0) {
                        AppLog.d(TAG, "Timed switch allowed after $timerDropCount skipped ticks")
                        timerDropCount = 0
                    }
                    return false
                }
                override fun isSwitchInProgress(): Boolean = switchInProgress
                override fun switchStartedAt(): Long = switchStartedAt
                override fun markSwitchStarted() {
                    switchInProgress = true
                    switchStartedAt = SystemClock.elapsedRealtime()
                }
                override fun markSwitchDone() {
                    switchInProgress = false
                }
                override fun lastSwitchCompletedAt(): Long = lastSwitchCompletedAt
                override fun markSwitchCompleted() {
                    lastSwitchCompletedAt = SystemClock.elapsedRealtime()
                }
                override suspend fun resolveUserTapGroup(req: SwitchRequest): Long =
                    this@LiveWallpaperEngine.resolveUserTapGroup(req)
                override suspend fun execute(req: SwitchRequest, effectiveGroupId: Long) {
                    switchExec.execute(req.source, req.targetId, effectiveGroupId)
                }
                override suspend fun afterSwitch(
                    req: SwitchRequest,
                    sincePreviousSwitchMs: Long,
                    effectiveGroupId: Long,
                ) {
                    prefetcher.maybePrefetchNext(req.source, sincePreviousSwitchMs, effectiveGroupId)
                }
            },
        )
        private lateinit var db: AppDatabase
        /** 取图与 shuffle 牌堆 (see [MediaPicker]); needs [db], so it is set in onCreate. */
        private lateinit var picker: MediaPicker
        @Volatile private var surfaceReady = false
        // Assume visible until the system tells us otherwise. Some devices do
        // not deliver onVisibilityChanged reliably right after unlock, which
        // would otherwise make double-tap / unlock switching appear dead.
        @Volatile private var isVisible = true
        // True while OUR activity is in the foreground (set by MainActivity via
        // the companion's setAppForeground). While it is, the wallpaper counts as
        // hidden even if onVisibilityChanged has not caught up with the window
        // animation: the audio is muted and the floating button stays off.
        @Volatile private var appInForeground = false
        // Was the wallpaper visible right before our UI came to the front? Only
        // then may leaving the UI resume playback optimistically (see
        // applyAppForeground): coming from another app must not.
        @Volatile private var visibleBeforeAppForeground = false
        /**
         * 引擎是在“我们自己的 UI 已在前台”时创建的（冷启动，或选壁纸确认后系统
         * 重建引擎）。这种引擎没有经历 applyAppForeground(true)，没有可见性快照；
         * 首次退到桌面时允许一次乐观恢复，修复“设为动态壁纸后没声音、要等系统
         * 补发可见回调才恢复”的问题。
         */
        @Volatile private var resumeOnNextAppExit = false
        private val powerManager: PowerManager by lazy {
            applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        }
        // All switch triggers (timer / double-tap / unlock / manual) are sent
        // through a single serialized queue. A switch in progress never blocks
        // or drops new triggers: they wait in the queue and run in order.
        // True while a non-target (auto) switch is already queued or being
        // processed. Rapid triggers (double-tap bursts, timer ticks) coalesce
        // into ONE pending switch instead of piling up N queued requests that
        // each run their own screen-size decode — the root cause of the
        // "rapid tapping stutters after a few switches" behavior.
    /**
     * User taps (双击 / 悬浮按钮 / 立即切换) that are queued or executing. Each tap
     * gets its own switch up to [MAX_PENDING_USER_SWITCHES]; see requestSwitch.
     */
        @Volatile private var switchInProgress = false
        @Volatile private var switchStartedAt = 0L
    @Volatile private var lastSwitchCompletedAt = 0L
    /**
     * 视频播完再切: 连续被丢弃的定时 tick 数（视频正在播时定时不做切换）。
     * 每完成一次视频 pass 清零；超过上限放行一次，见
     * [SwitchPicking.timerWithVideo]。
     */
    @Volatile private var timerDropCount = 0
    /**
     * 视频播完再切（与定时切换解耦）: 当前这段视频已经完整播完的次数，以及
     * 它是哪一条媒体。换到别的视频时计数清零（见 [maybeSwitchAfterVideoPass]）。
     */
    @Volatile private var videoPassCount = 0
    @Volatile private var videoPassMediaId = -1L
    /**
     * Media id + position (µs) to resume at, remembered when the video session is
     * released while the device is locked (see `scheduleMediaReleaseWhileLocked`).
     * Consumed once by the next [resumePositionFor] for the SAME media; a
     * different video - or a user switch - starts at 0.
     */
        private val prefetch = PrefetchCache(mainHandler, TAG)
        private val redrawInProgress = AtomicBoolean(false)
        // Coalesces the 100ms redraw retries (see retryDrawCurrentImageSoon):
        // several triggers can ask for one redraw, and only one retry may be
        // pending at a time. The counter is the bounded budget of the current
        // retry episode.
        private val redrawRetryQueued = AtomicBoolean(false)
        private val redrawRetryCount = java.util.concurrent.atomic.AtomicInteger(0)
        /**
         * True once the single "final attempt" after an exhausted retry budget has
         * been scheduled (see [retryDrawCurrentImageSoon]); reset whenever a
         * redraw really runs.
         */
        private val redrawFinalAttemptDone = AtomicBoolean(false)
        // True while the surface dimensions changed (rotation) but the
        // re-decode for the new size hasn't finished yet. Keeps the OLD bitmap
        // on screen (re-presented at the new quad) during the decode so the
        // transition never shows a blank/half-black frame.
        private val pendingOrientationRedraw = AtomicBoolean(false)
        // Volatile: written on the engine's IO switch consumer and the main
        // thread, read from both. A non-volatile field could leave one thread
        // seeing a stale/recycled reference and uploading a dead bitmap.
        @Volatile private var currentBitmap: Bitmap? = null
        /**
         * Bitmap kept alive while switching from an image to a video (see
         * [retireCurrentBitmap]): it is released as soon as the video's first
         * frame is on screen, when the video fails, on memory pressure and on
         * engine teardown.
         */
        @Volatile private var retiredBitmap: Bitmap? = null
        // Volatile: written by switch execution AND by the live scale-mode
        // setting collector (both IO), read by the GIF thread on every frame.
        @Volatile private var currentScaleMode: ScaleMode = ScaleMode.FIT
        // "自动旋转适配" setting: FILL/STRETCH rotates orientation-mismatched
        // media 90° (images/GIF/video). Written by the settings collector,
        // read by every decode/render path.
        @Volatile private var autoRotateMismatch = true
        // Direction of the auto-rotation (true = clockwise).
        @Volatile private var autoRotateClockwise = true
        // Reused "empty group" placeholder bitmap (screen-size ARGB). Cached so
        // repeated redraws with no media never allocate a fresh screen-size
        // bitmap each time (GC churn / jank on low-RAM devices).

        /**
         * Recycle and drop the currently displayed static bitmap. Call when
         * switching to a video/GIF so the old image is not leaked.
         */
        private fun clearCurrentBitmap() {
            val old = currentBitmap
            currentBitmap = null
            if (old != null && !old.isRecycled) old.recycle()
        }

        /**
         * Put the displayed bitmap aside instead of recycling it.
         *
         * Used when switching to a VIDEO: the image must stay on screen (its GL
         * texture keeps the pixels, and the engine redraws it if a surface event
         * arrives) until the new video's first frame is presented, so the bitmap
         * behind it cannot be released at switch time.
         */
        private fun retireCurrentBitmap() {
            val previous = retiredBitmap
            retiredBitmap = currentBitmap
            currentBitmap = null
            if (previous != null && !previous.isRecycled) previous.recycle()
        }

        /** Release the bitmap retired by [retireCurrentBitmap]. */
        private fun releaseRetiredBitmap() {
            val retired = retiredBitmap ?: return
            retiredBitmap = null
            if (!retired.isRecycled) retired.recycle()
        }

        // Unified EGL renderer — lives across surface recreations
        private var renderer: WallpaperRenderer? = null
        private var rendererInitialized = false
        /**
         * "视频壁纸播放声音" setting, as last read from the database. Kept here as
         * well as in the renderer because the renderer is created lazily on the
         * first surface event, which can happen after the settings flow emitted.
         */
        @Volatile private var videoSoundSetting = false

        /** 壁纸音量 0–100（同理由：渲染器懒创建，设置可能先于它到达）。 */
        @Volatile private var videoSoundVolumeSetting = SettingsKeys.VIDEO_SOUND_VOLUME_DEFAULT

        /** 独立音量轨开关（同上）。 */
        @Volatile private var videoSoundIndependentSetting = false

        /**
         * 应用「独立音量」：把壁纸音频换到**闹钟音量轨**。
         *
         * 响度上限由系统的「闹钟音量」决定。注意：音量键在 Android 上固定调**媒体
         * 音量**（真机实测 7 次按键只动了 music 档），改壁纸响度要去系统声音设置里
         * 调闹钟音量 —— 所以这次也去掉了"抬到满档"，那会让音量键看起来完全失效。
         *
         * 只换输出轨，不打断当前播放：AudioSession 会在下一个 PCM 块重建轨道。
         */
        private fun applyIndependentVolume(enabled: Boolean) {
            renderer?.applyVideoSoundIndependent(enabled)
            if (!enabled) return
            try {
                val am = getSystemService(android.media.AudioManager::class.java)
                val current = am?.getStreamVolume(android.media.AudioManager.STREAM_ALARM) ?: -1
                val max = am?.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM) ?: -1
                AppLog.d(
                    TAG,
                    "Independent volume: alarm stream ${current}/${max} " +
                        "(wallpaper loudness follows it; 0 = silent)"
                )
                // 上一版把这条轨抬到最大却没还原时，用户会一直在最大档上：记一条要点名，
                // 方便事后按日志定位（设置页里有"恢复到 n"的按钮）。
                if (current == max && max > 1) {
                    AppLog.w(
                        TAG,
                        "Alarm stream is at max (${current}/${max}): a previous build " +
                            "may not have restored it"
                    )
                }
            } catch (_: Throwable) {
            }
        }

    /** 视频循环播放（默认开）：关掉后视频只播一遍停在最后一帧，播完再切也失效。 */
    @Volatile private var videoLoopSetting = true
        /**
         * 屏幕上当前的媒体 id。
         *
         * **不是普通字段**：每一次写入都经过 [noteShown]，后者维护"上一张"的回退栈
         * （悬浮按钮双击用到）。改字段值请只写 [lastDisplayedId]，别绕过它。
         */
        @Volatile private var lastDisplayedIdValue = 0L
        private var lastDisplayedId: Long
            get() = lastDisplayedIdValue
            set(value) = noteShown(value)

        /** 「上一张」的回退栈（纯逻辑在 ShownBackStack 里，有单测）。 */
        private val backStack =
            com.wallpaperswitcher.engine.ShownBackStack(BACK_STACK_KEEP)

        /** 正在执行"回退切换"：这一趟 lastDisplayedId 变化不该再压栈。 */
        @Volatile private var goingBack = false

        /**
         * 记录"屏幕上换成了 [mediaId]"，并在换新的时候把旧的那张压进回退栈。
         *
         * [mediaId] <= 0 表示"没有在播/切换失败"：只清当前 id，不动栈
         * （否则一次失败会把历史也洗掉，"上一张"就再也回不去了）。
         */
        private fun noteShown(mediaId: Long) {
            synchronized(backStack) {
                lastDisplayedIdValue = mediaId
                val fromBack = goingBack
                if (fromBack) goingBack = false
                backStack.onShown(mediaId, fromBack)
            }
        }

        /**
         * 「上一张」：把回退栈里的那一张推给切换队列。
         *
         * 只入队不等待——真正的应用走和手动切换同一条 [SwitchQueue]，失败由
         * [MediaFailureRecovery] 兜底；连续双击会沿栈继续往前退。
         *
         * @return false 表示没有历史可退（调用方可以退回普通切换）。
         */
        internal fun requestPreviousFromOutside(source: String): Boolean {
            if (activeEngine !== this) return false
            if (!::db.isInitialized) {
                AppLog.d(TAG, "previous: db not ready")
                return false
            }
            val current = lastDisplayedIdValue
            scope.launch {
                // 1) 先在内存历史里退一格（这就是"上一张"，不多不少）。
                var target = synchronized(backStack) {
                    backStack.backTarget { candidate ->
                        // 这里不能 suspend，用"轻量判据"：只要不是当前这张且 > 0。
                        // 真正的可用性（存在/分组启用）在下面统一校验。
                        candidate > 0L && candidate != current
                    } ?: 0L
                }
                if (target > 0L && !isUsablePrevious(target, current)) {
                    target = 0L
                }
                // 2) 历史里没有（刚装/刚重启/历史里只有当前这张）：用 recent_shown 播种。
                if (target <= 0L) {
                    val recent = try {
                        db.recentDao().recentIds(HOME_SLOT, RECENT_FALLBACK_LIMIT)
                    } catch (_: Exception) {
                        emptyList()
                    }
                    target = recent.firstOrNull { isUsablePrevious(it, current) } ?: 0L
                    if (target > 0L) {
                        // 把"当前这张"补进队列尾部，保证下次回退还能接上。
                        synchronized(backStack) {
                            backStack.onShown(current, fromBack = false)
                            backStack.onShown(target, fromBack = false)
                        }
                    }
                }
                if (target <= 0L) {
                    AppLog.d(TAG, "previous: no usable target (current=$current, depth=${backStack.depth})")
                    return@launch
                }
                AppLog.d(TAG, "previous -> media=$target (current=$current, depth=${backStack.depth})")
                goingBack = true
                switchQueue.request(source, target)
            }
            return true
        }

        /**
         * [id] 能不能作为"上一张"：存在、不是屏幕上这张、分组仍启用且适用本屏。
         * 不然推上去只会失败 —— 用户看到的是"点了、提示了、画面没变"。
         */
        private suspend fun isUsablePrevious(id: Long, current: Long): Boolean {
            if (id <= 0L || id == current) return false
            return try {
                val image = db.wallpaperImageDao().getImageById(id) ?: return false
                val group = db.wallpaperGroupDao().getGroupById(image.groupId) ?: return false
                group.isEnabled &&
                    WallpaperTarget.fromName(group.target).suitsSlot(HOME_SLOT)
            } catch (_: Exception) {
                false
            }
        }

        private var cachedScreenW = 0f
        private var cachedScreenH = 0f

        // Detects a decoder that stopped producing frames (e.g. a cloud file
        // whose stream read blocks forever) and triggers automatic recovery.
        /**
         * Set while a rotation-triggered redraw is (re)starting a video: the
         * fade would stack on the system's own rotation animation, so the
         * first-frame callback skips it once. A normal switch always clears it.
         */
        @Volatile private var suppressFadeUntilFirstFrame = false
        /**
         * A video's fade-in has to be decided when the switch happens (the
         * "rapid switching" check is about how fast the USER is tapping), but
         * applied when the first frame is really on screen. This carries that
         * decision across the decode delay.
         */
        @Volatile private var fadePendingForFirstFrame = false
        /**
         * True when the media is being drawn again after a power-save RELEASE
         * (locked long enough that the decoder was dropped), as opposed to a
         * switch the user asked for.
         *
         * Such a redraw must not fade in: the user just came back to the desktop
         * and expects the wallpaper to be there - a black fade would read as a
         * "black flash while the video rebuilds". Set by the release task,
         * consumed by [drawCurrentImage].
         */
        @Volatile private var resumeFromPowerSave = false
        /**
         * 锁屏壁纸是否就是这张动态壁纸（最近一次探测结果）。
         *
         * 默认 true：没有单独设置静态锁屏壁纸的设备（`dumpsys wallpaper` 里
         * "Lock wallpaper state" 为空）就是这种情况，锁屏看到的就是我们。
         */
        @Volatile private var lockScreenUsesOurWallpaper = true
        /**
         * 本次"亮屏会话"是否已经被判定为停在锁屏界面。
         *
         * 只在 [lockScreenShowsWallpaper] 命中时置位、`ACTION_USER_PRESENT`（解锁）
         * 时清零。定时器用它判"锁屏盖着桌面"：KeyguardManager 和 UsageStats 在这台
         * 机器上都会短暂反悔（实测锁屏界面读到 false / 锁屏前那个 launcher 包名），
         * 每次采样都可能翻，只有"本次会话见过锁屏"这个事实不会翻。
         */
        @Volatile private var lockScreenSession = false
        /** [lockScreenUsesOurWallpaper] 上次探测的时刻（单调时钟）。 */
        private var lockScreenProbeAtMs = 0L
        private val switchReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // Only the currently active engine handles switch broadcasts.
                // When the wallpaper is re-applied, a stale engine can still be
                // registered for a moment; without this guard one broadcast
                // would trigger two concurrent switches and corrupt the GL
                // renderer (this showed up as an engine crash right after a
                // timed switch in the logs).
                if (activeEngine !== this@LiveWallpaperEngine) return
                if (intent.action == ACTION_SWITCH) {
                    val targetId = intent.getLongExtra(EXTRA_TARGET_ID, -1L)
                    // Keep the sender's source: the queue uses it to tell user
                    // triggers from timer ticks (a timer tick is dropped instead
                    // of piling up when the queue is full, and it does not
                    // pre-decode the next media - the "每次切换都会访问照片和视频"
                    // optimization). Hard-coding "broadcast" here silently
                    // disabled both rules.
                    val source = intent.getStringExtra(EXTRA_SOURCE) ?: "broadcast"
                    val groupId = intent.getLongExtra(EXTRA_GROUP_ID, 0L)
                    switchQueue.request(
                        source,
                        if (targetId > 0) targetId else null,
                        groupId.coerceAtLeast(0L)
                    )
                }
            }
        }

        // Screen on/off fallback: some devices do not deliver a visibility
        // change when the screen turns off/on, so the engine would otherwise
        // keep decoding video at full speed in the dark.
        private val screenStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        power.refresh("screen-off")
                        // The keyguard may be showing now: re-evaluate the
                        // lock-screen switch button.
                        floating.update()
                        // Locked: nobody can see the wallpaper, so a parked
                        // decoder/drawable may be released after a short grace
                        // (see scheduleMediaReleaseWhileLocked). Covers the case
                        // where the user locks the screen while another app was
                        // already covering the wallpaper (no visibility change).
                        scheduleMediaReleaseWhileLocked()
                    }
                    // Only resume full speed if the wallpaper is actually
                    // visible: while the keyguard or another app still covers
                    // it (screen on), keep the low-power throttle active.
                    Intent.ACTION_USER_PRESENT -> {
                        // 键盘锁消失：锁屏可见这条输入随之失效，重判一次，
                        // 之后由系统的 visibility 回调接管。
                        lockScreenSession = false
                        power.refresh("user-present")
                        // 解锁：开一个"几乎一定在桌面"的信任窗口并立刻重判
                        // （UsageStats 在解锁时常常没有 launcher 的新事件）。
                        floating.onScreenUnlocked()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        power.refresh("screen-on")
                        // 锁屏亮着时壁纸照常工作（用户要求）：只有黑屏才停机。
                        resumeOnLockScreen()
                        // Unlocked: never release what the user is about to see
                        // again (the media is restarted on visibility instead).
                        cancelMediaReleaseWhileLocked()
                        // Restart the video watchdog from now: the frozen
                        // screen-off window must never look like a stall.
                        renderer?.resetVideoFrameClock()
                        // 亮屏（可能直接就是解锁后的桌面）：同样开信任窗口。
                        floating.onScreenUnlocked()
                    }
                }
            }
        }

        private fun noteFloatingWindowChange() {
            power.noteFloatingWindowChanged()
        }
        /** Pending "release the parked video/GIF" task (see the constant). */
        private var mediaReleaseRunnable: Runnable? = null
        // Throttle the timer self-heal to once every 30s to avoid churn.
        private var lastTimerSelfHealAt = 0L
        // Stops a queued floating-button update from re-showing the button
        // after the engine was destroyed.
        @Volatile private var engineDestroyed = false
        // Guards reassertTouchEvents() against re-entrancy: a posted
        // setTouchEventsEnabled() can re-enter onSurfaceCreated, but the flag
        // prevents it from re-queueing a second re-assert (avoids a cascade).
        private var touchReassertQueued = false
        /**
         * `MANUAL_PICK_AT` of the pending "set this media" pick when this
         * preview engine was created (-1 = not read yet / read failed). Used to
         * tell "this picker session was cancelled" from "the user has since
         * picked something newer".
         */
        @Volatile private var previewStartManualPickAt = -1L
        /**
         * Wallpaper ids of the SYSTEM / LOCK slots read when the picker opened
         * (-1 = unknown). See [wallpaperIdsChangedSincePick].
         */
        private var pickSystemWallpaperId = -1
        private var pickLockWallpaperId = -1

        /**
         * Remember which system wallpaper the picker started from.
         *
         * Placed here (preview engine creation = the system dialog is opening)
         * and not in `notePreviewPick` because that runs before the picker
         * exists and has no Context.
         */
        private fun capturePickWallpaperIds() {
            try {
                val wm = android.app.WallpaperManager.getInstance(applicationContext)
                pickSystemWallpaperId = wm.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM)
                pickLockWallpaperId = wm.getWallpaperId(android.app.WallpaperManager.FLAG_LOCK)
                AppLog.d(
                    TAG,
                    "Pick baseline wallpaper ids: system=$pickSystemWallpaperId " +
                        "lock=$pickLockWallpaperId"
                )
            } catch (t: Throwable) {
                pickSystemWallpaperId = -1
                pickLockWallpaperId = -1
                // Visible on purpose: without the ids the "confirmed" signal is
                // blind and a confirmed pick can be mistaken for a cancel (see
                // wallpaperIdsChangedSincePick), so this must be diagnosable from
                // the log alone.
                AppLog.w(TAG, "Pick baseline wallpaper ids unavailable: ${t.message}")
            }
        }

        /**
         * True when a SYSTEM/LOCK wallpaper was written since the picker opened,
         * i.e. the user really confirmed the system dialog.
         *
         * Confirming a live wallpaper that is ALREADY ours does not always
         * re-create this service: on the Xiaomi tablet (25053RP5CC, Android 16)
         * `notifyWallpaperComponentChanged` fires and the AOSP wallpaper id moves
         * (3353 → 3354) while our engine keeps running untouched - so the "a new
         * engine appeared" test in onDestroy() reported "pick cancelled" and the
         * app reverted the cursor, i.e. the tapped media was never applied
         * (user report: 平板无法设置动态壁纸). The wallpaper id is the reliable
         * proof: it changes on every apply and stays put when the user cancels.
         *
         * Read synchronously when the picker's preview engine is torn down -
         * before the timer loops are poked (which could write a static LOCK
         * wallpaper within the cancel-grace window) and after the picker already
         * performed its apply, so this cannot be confused by unrelated writes.
         */
        private fun wallpaperIdsChangedSincePick(): Boolean {
            if (pickSystemWallpaperId < 0 && pickLockWallpaperId < 0) {
                AppLog.w(TAG, "Pick confirmation by wallpaper id unavailable (ids unknown)")
                return false
            }
            return try {
                val wm = android.app.WallpaperManager.getInstance(applicationContext)
                val sys = wm.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM)
                val lock = wm.getWallpaperId(android.app.WallpaperManager.FLAG_LOCK)
                val changed = (pickSystemWallpaperId >= 0 && sys != pickSystemWallpaperId) ||
                    (pickLockWallpaperId >= 0 && lock != pickLockWallpaperId)
                AppLog.d(
                    TAG,
                    "Pick wallpaper ids: system=$pickSystemWallpaperId->$sys " +
                        "lock=$pickLockWallpaperId->$lock changed=$changed"
                )
                changed
            } catch (t: Throwable) {
                AppLog.w(TAG, "Pick wallpaper ids unreadable: ${t.message}")
                false
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder?) {
            super.onCreate(surfaceHolder)
            // The system live-wallpaper picker runs a PREVIEW engine of this
            // service while the user is looking at the preview. A preview must
            // never own the global "the real wallpaper engine is running"
            // state: it used to claim engineRunning/activeEngine and then clear
            // them when the dialog closed, leaving the REAL engine alive while
            // the app believed nothing was running. The next timer tick then
            // wrote a STATIC home wallpaper and destroyed the live wallpaper the
            // user had just set - the "设置动态壁纸后又要重新设置" report
            // (tablet log: setAsLiveWallpaper -> Engine created -> static
            // "Wallpaper applied (home)").
            if (!isPreview) {
                // A new real engine took over: a preview engine from the picker
                // session can now tell "confirmed" from "cancelled".
                realEngineGeneration++
                // A real engine created while the picker's PREVIEW engine is still
                // alive is NOT proof that the user confirmed: MIUI/HyperOS restarts
                // the wallpaper engine in the background, and treating that as a
                // confirmation cleared the pending pick - which left the cancel
                // path with nothing to restore, so the unconfirmed media won on
                // the next visible redraw (the "点了没确认也换壁纸" report).
                // In that case keep the pending pick (and the dialog hold); the
                // preview engine's onDestroy makes the decision.
                val pickerStillOpen = previewEngineActive && hasPendingPreviewPick()
                if (!pickerStillOpen) {
                    // The pick whose preview moved the HOME cursor was CONFIRMED:
                    // the cursor must stay (see the fields above).
                    realApplySincePick = true
                }
                engineRunning = true
                activeEngine = this
                // A cold start brings the activity up first and the engine after
                // it: adopt the flag so the audio does not start playing behind
                // our own UI (see setAppForeground).
                appInForeground = appForeground
                if (appInForeground) {
                    // 补记“前台之前是否可见”的快照；并允许首次 App UI hidden 时
                    // 乐观恢复（ROM 可能永远不补发 onVisibilityChanged(true)）。
                    visibleBeforeAppForeground = isVisible
                    resumeOnNextAppExit = true
                }
                power.refresh("app-foreground")
                if (pickerStillOpen) {
                    AppLog.d(
                        TAG,
                        "Real engine created while the picker is open: pending pick kept " +
                            "(not a confirmation)"
                    )
                } else {
                    // Applying the real wallpaper ends the picker session for good
                    // (also covers a picker that died without its onDestroy).
                    previewEngineActive = false
                    // The pick was confirmed: its cursor move is what the user asked
                    // for, so nothing is restored on the (cancelled) path below.
                    clearPendingPreviewPick()
                }
                // The real wallpaper was applied: the system dialog is closing,
                // so the "now tap 设为壁纸 …" bubble has done its job.
                HintOverlay.dismiss()
            } else {
                // The system picker is open: hold every static write (see
                // previewEngineActive).
                previewEngineActive = true
                previewEngineSince = SystemClock.elapsedRealtime()
            }
            db = try {
                AppDatabase.getInstance(applicationContext)
            } catch (t: Throwable) {
                // An unopenable/corrupt database must never kill the wallpaper
                // process (an Engine callback that throws takes the whole
                // wallpaper down). Every path that touches `db` runs inside its
                // own try/catch, so the engine simply stays blank - and keeping
                // engineRunning/activeEngine claimed still stops the timer from
                // overwriting the user's live wallpaper with a static one.
                AppLog.e(TAG, "Engine created but the database could not be opened", t)
                databaseUnavailable = true
                return
            }
            databaseUnavailable = false
            // 取图 / shuffle 牌堆 (see [MediaPicker]); created here because it
            // needs the database handle that was just opened.
            picker = MediaPicker(applicationContext, db, ioScope)
            // 媒体失败恢复同样需要数据库句柄 (see [MediaFailureRecovery]).
            recovery = createRecovery()
            prefetcher = PrefetchController(
                context = applicationContext,
                db = db,
                scope = scope,
                tag = TAG,
                cache = prefetch,
                picker = picker,
                loader = bitmapLoader,
                isUserTapSource = { source -> isUserTapSource(source) },
                host = object : PrefetchController.Host {
                    override fun isVisible(): Boolean = this@LiveWallpaperEngine.isVisible
                    override fun isInteractive(): Boolean = powerManager.isInteractive()
                    override fun isVideoPlaying(): Boolean = try {
                        renderer?.isVideoPlaying == true
                    } catch (_: Throwable) {
                        false
                    }
                    override fun lastDisplayedId(): Long =
                        this@LiveWallpaperEngine.lastDisplayedId
                    override fun isFailed(mediaId: Long): Boolean = recovery.isFailed(mediaId)
                    override fun engineDestroyed(): Boolean =
                        this@LiveWallpaperEngine.engineDestroyed
                },
            )
            switchExec = SwitchExecutor(
                db = db,
                picker = picker,
                loader = bitmapLoader,
                gif = gif,
                prefetch = prefetch,
                recovery = recovery,
                video = video,
                switchQueue = switchQueue,
                mainHandler = mainHandler,
                powerManager = powerManager,
                tag = TAG,
                host = object : SwitchExecutor.Host {
                    override fun renderer(): WallpaperRenderer? =
                        this@LiveWallpaperEngine.renderer
                    override fun currentBitmap(): Bitmap? =
                        this@LiveWallpaperEngine.currentBitmap
                    override fun setCurrentBitmap(bitmap: Bitmap?) {
                        this@LiveWallpaperEngine.currentBitmap = bitmap
                    }
                    override fun scaleMode(): ScaleMode =
                        this@LiveWallpaperEngine.currentScaleMode
                    override fun setScaleMode(mode: ScaleMode) {
                        this@LiveWallpaperEngine.currentScaleMode = mode
                    }
                    override fun autoRotateMismatch(): Boolean =
                        this@LiveWallpaperEngine.autoRotateMismatch
                    override fun setAutoRotateMismatch(value: Boolean) {
                        this@LiveWallpaperEngine.autoRotateMismatch = value
                    }
                    override fun autoRotateClockwise(): Boolean =
                        this@LiveWallpaperEngine.autoRotateClockwise
                    override fun setAutoRotateClockwise(value: Boolean) {
                        this@LiveWallpaperEngine.autoRotateClockwise = value
                    }
                    override fun lastDisplayedId(): Long =
                        this@LiveWallpaperEngine.lastDisplayedId
                    override fun setLastDisplayedId(id: Long) {
                        this@LiveWallpaperEngine.lastDisplayedId = id
                    }
                    override fun setSuppressFadeUntilFirstFrame(value: Boolean) {
                        this@LiveWallpaperEngine.suppressFadeUntilFirstFrame = value
                    }
                    override fun setFadePendingForFirstFrame(value: Boolean) {
                        this@LiveWallpaperEngine.fadePendingForFirstFrame = value
                    }
                    override fun timerDropCount(): Int =
                        this@LiveWallpaperEngine.timerDropCount
                    override fun setTimerDropCount(value: Int) {
                        this@LiveWallpaperEngine.timerDropCount = value
                    }
                    override suspend fun applyClarityMode() =
                        this@LiveWallpaperEngine.applyClarityMode()
                    override suspend fun applyKenBurnsMode() =
                        this@LiveWallpaperEngine.applyKenBurnsMode()
                    override fun clearCurrentBitmap() =
                        this@LiveWallpaperEngine.clearCurrentBitmap()
                    override fun retireCurrentBitmap() =
                        this@LiveWallpaperEngine.retireCurrentBitmap()
                    override suspend fun maybeFade() = this@LiveWallpaperEngine.maybeFade()
                },
            )
            // Remember which pending "set this media" pick this picker session
            // belongs to (only meaningful for the preview engine; see
            // previewStartManualPickAt). Read here, after `db` is available, so a
            // later re-pick cannot be mistaken for this one.
            if (isPreview) {
                // The picker is opening: remember the wallpaper id this pick
                // starts from so onDestroy() can tell a confirm from a cancel
                // even when the system does not re-create our engine (see
                // wallpaperIdsChangedSincePick).
                capturePickWallpaperIds()
                scope.launch {
                    try {
                        previewStartManualPickAt = db.settingsDao()
                            .getLong(SettingsKeys.MANUAL_PICK_AT, 0L)
                    } catch (_: Throwable) {
                    }
                }
            }
            // Touch events are what the double-tap gesture needs; a driver that
            // rejects the call must not kill the engine either.
            try {
                setTouchEventsEnabled(true)
            } catch (_: Exception) {
            }
            AppLog.d(TAG, "Engine created, touch events enabled")
            // The system live wallpaper dialog always fills the system slot (and
            // the lock slot when "主屏幕和锁定屏幕" is picked). Make the group's
            // 应用位置 win over that choice: lock-only groups get the lock screen
            // back, "两者" groups get the picked media mirrored to the lock, and
            // home-only groups get their previous lock wallpaper restored.
            scope.launch {
                try {
                    kotlinx.coroutines.delay(3_000L)
                    // Only the ACTIVE engine owns the real wallpaper: the
                    // system live-wallpaper picker runs a preview engine too,
                    // and correcting the slots from a preview would rewrite the
                    // lock screen while the user is merely looking at a
                    // wallpaper (observed as repeated lock writes in the log).
                    if (isPreview) {
                        AppLog.d(TAG, "Preview engine: skipping slot enforcement")
                        return@launch
                    }
                    val enforced = WallpaperSwitchService
                        .enforceSlotsAfterLiveApply(applicationContext)
                    AppLog.d(TAG, "Slot enforcement after live wallpaper apply=$enforced")
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // Engine went away; nothing to restore.
                } catch (e: Exception) {
                    AppLog.e(TAG, "Slot enforcement after live wallpaper failed", e)
                }
            }
            // Apply the clarity setting live: toggling it in Settings updates
            // the currently displayed wallpaper immediately instead of waiting
            // for the next switch. The per-switch applyClarityMode() below
            // remains as a belt-and-suspenders for the very first render.
            scope.launch {
                try {
                    db.settingsDao().getValueFlow(SettingsKeys.CLARITY_MODE).collect { mode ->
                        // Re-present the current static wallpaper immediately so
                        // toggling the option has a visible effect.
                        //
                        // The system picker's PREVIEW engine never sharpens: its
                        // frames are composited by the picker (rotated when the
                        // tablet is landscape), and the 5-tap unsharp mask over a
                        // full-screen quad stole the GPU the compositor needed -
                        // the user saw the difference as "横屏设置动态壁纸卡顿、
                        // 竖屏不卡". The applied (real) wallpaper still sharpens
                        // exactly as configured.
                        // 画质增强（超分） is the clarity panel's third option now:
                        // one DB value drives both the sharpening scale and the
                        // super-resolution flag (legacy "strong" migrates inside
                        // ClarityMode).
                        renderer?.applyClarity(
                            if (isPreview) 0f else ClarityMode.sharpnessScale(mode),
                            qualityBoost = !isPreview && ClarityMode.boostsQuality(mode),
                            mode = if (isPreview) EnhanceMode.BUILT_IN else currentEnhanceMode(),
                        )
                    }
                } catch (_: Exception) {}
            }
            // 图片柔化：三个键任一变化都立刻重绘当前静态图（拖滑块要实时看到效果）。
            // 视频不吃这套参数，跟随下一张图片生效。
            scope.launch {
                try {
                    kotlinx.coroutines.flow.combine(
                        db.settingsDao().getValueFlow(SettingsKeys.BLUR_ENABLED),
                        db.settingsDao().getValueFlow(SettingsKeys.BLUR_STRENGTH),
                    ) { enabled, strength -> enabled to strength }
                        .collect { (enabled, strength) ->
                            val on = enabled == "true" && !isPreview
                            val value = strength?.toIntOrNull() ?: SettingsKeys.BLUR_STRENGTH_DEFAULT
                            renderer?.applyBlur(if (on) BlurTuning.radiusPx(value) else 0f)
                        }
                } catch (_: Exception) {}
            }
            // Video sound (default off): applied live, so flipping the switch
            // either silences the video that is on screen right now or starts its
            // audio without a re-switch. The system live-wallpaper PREVIEW engine
            // stays silent: it only exists while the picker is open.
            scope.launch {
                try {
                    db.settingsDao().getValueFlow(SettingsKeys.VIDEO_SOUND_ENABLED).collect { value ->
                        val enabled = value?.toBooleanStrictOrNull() == true && !isPreview
                        videoSoundSetting = enabled
                        renderer?.applyVideoSound(enabled)
                    }
                } catch (_: Exception) {}
            }
            // 壁纸音量（0–100）与「独立音量」：都实时生效，不用等下一次切换。
            scope.launch {
                try {
                    db.settingsDao().getValueFlow(SettingsKeys.VIDEO_SOUND_VOLUME).collect { value ->
                        val percent = (value?.toIntOrNull() ?: SettingsKeys.VIDEO_SOUND_VOLUME_DEFAULT)
                            .coerceIn(0, 100)
                        videoSoundVolumeSetting = percent
                        renderer?.applyVideoSoundVolume(percent)
                    }
                } catch (_: Exception) {}
            }
            scope.launch {
                try {
                    db.settingsDao()
                        .getValueFlow(SettingsKeys.VIDEO_SOUND_INDEPENDENT).collect { value ->
                            val independent = value?.toBooleanStrictOrNull() == true
                            videoSoundIndependentSetting = independent
                            applyIndependentVolume(independent && !isPreview)
                        }
                } catch (_: Exception) {}
            }
            // 视频循环播放（默认开）：关掉后视频播完一遍就停在最后一帧。
            scope.launch {
                try {
                    db.settingsDao().getValueFlow(SettingsKeys.VIDEO_LOOP_ENABLED).collect { value ->
                        val loop = value?.toBooleanStrictOrNull() ?: true
                        videoLoopSetting = loop
                        renderer?.videoLoopEnabled = loop
                    }
                } catch (_: Exception) {}
            }
            // Apply the scale mode live: toggling FIT/FILL/STRETCH in Settings
            // re-fits the CURRENTLY displayed wallpaper immediately instead of
            // waiting for the next switch (mirrors the clarity-mode behavior).
            scope.launch {
                try {
                    db.settingsDao().getValueFlow(SettingsKeys.GLOBAL_SCALE_MODE).collect { mode ->
                        val scaleMode = try {
                            ScaleMode.valueOf(mode ?: ScaleMode.FIT.name)
                        } catch (_: Exception) {
                            ScaleMode.FIT
                        }
                        applyScaleModeLive(scaleMode)
                    }
                } catch (_: Exception) {}
            }
            // Live "自动旋转适配" toggle: re-decode/refresh current media so the
            // change takes effect on the wallpaper immediately.
            scope.launch {
                try {
                    kotlinx.coroutines.flow.combine(
                        db.settingsDao().getValueFlow(SettingsKeys.ROTATE_MISMATCH_ENABLED),
                        db.settingsDao().getValueFlow(SettingsKeys.ROTATE_MISMATCH_CW)
                    ) { enabledStr, cwStr ->
                        // 行还没读到（null）时**不要**回落成 true：那等于把用户
                        // 的"逆时针"临时改成"顺时针"，视频会反 180° 一下。
                        if (enabledStr == null || cwStr == null) {
                            null
                        } else {
                            (enabledStr.toBooleanStrictOrNull() ?: true) to
                                (cwStr.toBooleanStrictOrNull() ?: true)
                        }
                    }.collect { pair ->
                        if (pair != null) applyRotateSettingsLive(pair.first, pair.second)
                    }
                } catch (_: Exception) {}
            }
            // Start the switch queue consumer up-front so triggers are always
            // processed immediately.
            switchQueue.ensureConsumer()
            val filter = IntentFilter(ACTION_SWITCH)
            try {
                try { applicationContext.unregisterReceiver(switchReceiver) } catch (_: Exception) {}
                // NOT_EXPORTED on every API level: only this app may trigger a
                // switch. An exported receiver would let any other app spam
                // ACTION_SWITCH broadcasts and force wallpaper changes.
                // ContextCompat supplies the flags overload on all API levels
                // (the plain registerReceiver() overload without a flag throws
                // on Android 14+ for non-system broadcasts).
                androidx.core.content.ContextCompat.registerReceiver(
                    applicationContext,
                    switchReceiver,
                    filter,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
                )
            } catch (_: Exception) {}
            try {
                try { applicationContext.unregisterReceiver(screenStateReceiver) } catch (_: Exception) {}
                val screenFilter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    // 解锁（含无密码的"上滑解锁"）：用来清缓存并重新判定悬浮按钮。
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                applicationContext.registerReceiver(screenStateReceiver, screenFilter)
            } catch (_: Exception) {}
            // The wallpaper engine is alive whenever the wallpaper is applied,
            // which makes it the most reliable watchdog for the timer service
            // (Android 15+ can kill long-running foreground services) and for
            // the floating double-tap button.
            selfHealTimerService()
            floating.update()
            scope.launch {
                try {
                    db.settingsDao().getValueFlow(SettingsKeys.FLOATING_BUTTON_ENABLED).collect {
                        floating.update()
                    }
                } catch (_: Exception) {}
            }

            // Live appearance + content updates: recolors the on-screen button as
            // the user drags the opacity slider / picks a color, and swaps its
            // label or custom picture as soon as the settings change.
            scope.launch {
                try {
                    combine(
                        db.settingsDao().getValueFlow(SettingsKeys.FLOATING_BUTTON_COLOR),
                        db.settingsDao().getValueFlow(SettingsKeys.FLOATING_BUTTON_ALPHA),
                        db.settingsDao().getValueFlow(SettingsKeys.FLOATING_BUTTON_TEXT),
                        db.settingsDao().getValueFlow(SettingsKeys.FLOATING_BUTTON_IMAGE_URI),
                        // **大小也必须在这条 flow 里**：applyAppearance 少了它就会用默认 48dp，
                        // 而这条 flow 在每次设置表失效时都会重新发（切换壁纸就会写表），
                        // 于是按钮在每个切换/点击后都会从用户设的尺寸跳回 48 ——
                        // 用户看到的就是"多次点击，悬钮尺寸会变化"。
                        db.settingsDao().getValueFlow(SettingsKeys.FLOATING_BUTTON_SIZE),
                    ) { colorHex, alphaStr, text, imageUri, sizeStr ->
                        // [0] color, [1] alpha, [2] label, [3] picture URI, [4] size dp
                        arrayOf(colorHex, alphaStr, text, imageUri, sizeStr)
                    }
                        .collect { values ->
                            val colorArgb = try {
                                FloatingSwitchButton.parseColor(values[0])
                            } catch (_: Exception) {
                                FloatingSwitchButton.DEFAULT_COLOR
                            }
                            val opacity = values[1]?.toIntOrNull()
                                ?.coerceIn(SettingsKeys.FLOATING_BUTTON_ALPHA_MIN, 100)
                                ?: SettingsKeys.FLOATING_BUTTON_ALPHA_DEFAULT
                            mainHandler.post {
                                floating.applyAppearance(
                                    colorArgb,
                                    opacity,
                                    values[2] ?: SettingsKeys.FLOATING_BUTTON_TEXT_DEFAULT,
                                    values[3].orEmpty(),
                                    values[4]?.toIntOrNull()?.coerceIn(
                                        SettingsKeys.FLOATING_BUTTON_SIZE_MIN,
                                        SettingsKeys.FLOATING_BUTTON_SIZE_MAX,
                                    ) ?: SettingsKeys.FLOATING_BUTTON_SIZE_DEFAULT,
                                )
                            }
                        }
                } catch (_: Exception) {}
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder?) {
            // A device/driver quirk (e.g. some Xiaomi/HyperOS tablets) can make
            // metrics lookup or EGL setup throw right when the wallpaper is
            // applied; an engine callback that throws kills the whole wallpaper
            // process. Every surface/visibility callback is therefore
            // crash-proofed — the wallpaper retries on the next surface /
            // visibility event instead of dying.
            try {
                surfaceReady = true
                if (holder == null) return
                // NOTE: do NOT call setTouchEventsEnabled(true) synchronously
                // here. On some devices (Android 16 tablets) it re-enters
                // onSurfaceCreated via updateSurface(), causing an infinite
                // recursion -> StackOverflowError (the exact defect reported on
                // the Xiaomi Pad). Touch is enabled once in onCreate(); re-assert
                // it asynchronously + re-entrancy-guarded via reassertTouchEvents()
                // so surface recreation on launchers that clear the touch flag
                // still keeps double-tap working, without the recursion.
                if (!rendererInitialized) {
                    val metrics = getMetrics()
                    val sw = cachedScreenW.takeIf { it > 0 } ?: metrics.widthPixels.toFloat()
                    val sh = cachedScreenH.takeIf { it > 0 } ?: metrics.heightPixels.toFloat()
                    renderer = WallpaperRenderer(applicationContext, holder).also {
                        it.initialize(sw, sh)
                        // 旋转方向是**用户设置**，不是渲染器的默认值。新渲染器
                        // （surface 重建、MIUI 重建壁纸引擎、进程被重启后）必须
                        // 先继承引擎当前值，否则会以默认的"顺时针"起播：横屏视频
                        // 就 180° 反着转，直到下一次设置推送/切换才恢复 —— 也就是
                        // "锁屏解锁回到桌面后视频倒过来，一会儿才正常"。
                        it.autoRotateMismatch = autoRotateMismatch
                        it.autoRotateClockwise = autoRotateClockwise
                        // Sound only for the real wallpaper (never for the
                        // picker's preview engine), and only when enabled.
                        it.videoSoundEnabled = videoSoundSetting && !isPreview
                        it.videoLoopEnabled = videoLoopSetting
                        it.applyVideoSoundVolume(videoSoundVolumeSetting)
                        applyIndependentVolume(videoSoundIndependentSetting && !isPreview)
                        // The engine may be (re)created while our own UI is
                        // already in the foreground - MIUI tears the wallpaper
                        // down and instantiates it again all the time, and the
                        // process can be restarted by an install/update while
                        // the app is open. `applyAppForeground(true)` is a
                        // TRANSITION callback and will not fire again, so the
                        // fresh renderer used to start its audio behind our UI
                        // (user report: entering the app no longer silenced the
                        // video). Apply the mute immediately in that case.
                        // (Keep this as its own statement at the same level as
                        // the assignment above: it is NOT an expression appended
                        // to it.)
                        if (appInForeground && !isPreview) {
                            it.muteAudioKeepingVideo()
                        }
                        // The picker's frames are composited (and on a landscape
                        // tablet rotated) by MIUI: no unsharp mask there, see
                        // applyClarityMode(). The applied wallpaper keeps it.
                        if (isPreview) {
                            it.sharpnessScale = 0f
                            AppLog.d(TAG, "Preview engine: sharpening off (picker composition)")
                        }
                        it.onVideoStartFailed = {
                            // 视频起不来就永远播不完：把「定时被丢弃」的计数清零，
                            // 下一次定时 tick 就能正常切走，不会被这个坏片段永久挡住。
                            timerDropCount = 0
                            recovery.onVideoStartFailed()
                        }
                        // 视频播完再切：每段播完都交给计数判断，定时切换不再参与
                        // 视频的切换（见 maybeSwitchAfterVideoPass）。
                        it.onVideoPassCompleted = {
                            // 能播完一整个 pass = 视频是健康的：把因"定时撞上视频"
                            // 而丢弃的 tick 计数清零。
                            timerDropCount = 0
                            scope.launch { maybeSwitchAfterVideoPass() }
                        }
                        // Fade in when the video's first frame is really on
                        // screen, not when the decode thread merely started.
                        it.onFirstVideoFrame = {
                            // The new video is on screen: the bitmap that was
                            // kept for the image->video transition can go now.
                            releaseRetiredBitmap()
                            if (suppressFadeUntilFirstFrame) {
                                // Rotation redraw: the system animation is
                                // already on screen, no extra fade.
                                suppressFadeUntilFirstFrame = false
                            } else if (fadePendingForFirstFrame) {
                                fadePendingForFirstFrame = false
                                scope.launch { maybeFade() }
                            }
                        }
                    }
                    // Room's settings flow emits asynchronously, so on a cold
                    // start the renderer above can be born before the video-sound
                    // setting was ever read - the wallpaper then stayed silent
                    // until the setting was touched again (tablet log:
                    // "Video audio: thread finished" while the video kept
                    // playing). Read it once, now that the renderer exists.
                    if (::db.isInitialized && !videoSoundSetting) {
                        scope.launch {
                            try {
                                val enabled = db.settingsDao()
                                    .getBool(SettingsKeys.VIDEO_SOUND_ENABLED, false) && !isPreview
                                if (enabled) {
                                    videoSoundSetting = true
                                    renderer?.applyVideoSound(true)
                                }
                            } catch (_: Exception) {}
                        }
                    }
                    // 音量 / 独立音量轨同样可能在渲染器出生之前就被改过：补读一次。
                    if (::db.isInitialized) {
                        scope.launch {
                            try {
                                val dao = db.settingsDao()
                                val vol = dao.getString(SettingsKeys.VIDEO_SOUND_VOLUME, "")
                                    .toIntOrNull()?.coerceIn(0, 100)
                                    ?: SettingsKeys.VIDEO_SOUND_VOLUME_DEFAULT
                                val independent = dao.getBool(
                                    SettingsKeys.VIDEO_SOUND_INDEPENDENT, false
                                )
                                videoSoundVolumeSetting = vol
                                videoSoundIndependentSetting = independent
                                renderer?.applyVideoSoundVolume(vol)
                                applyIndependentVolume(independent && !isPreview)
                            } catch (_: Exception) {}
                        }
                    }
                    rendererInitialized = true
                }
                // Ensure the EGL window surface exists for this SurfaceHolder. This
                // is posted to the render thread, so drawing must wait until the
                // renderer reports its EGL surface is ready.
                renderer?.surfaceCreated()
            } catch (t: Throwable) {
                AppLog.e(TAG, "onSurfaceCreated failed (wallpaper will retry on next surface event)", t)
            }
        }

        /**
         * Re-assert touch events for this engine without the synchronous
         * re-entrancy that caused a StackOverflowError: the call is posted to
         * the main handler and gated by [touchReassertQueued], so even if
         * setTouchEventsEnabled() re-enters onSurfaceCreated (via updateSurface)
         * it can only happen once per surface creation — never as unbounded
         * recursion.
         */
        private fun reassertTouchEvents() {
            if (touchReassertQueued) return
            touchReassertQueued = true
            mainHandler.post {
                try {
                    setTouchEventsEnabled(true)
                } catch (_: Exception) {
                } finally {
                    touchReassertQueued = false
                }
            }
        }

        /**
         * Draw the current media once the renderer's EGL surface is actually
         * ready. surfaceCreated() runs on the render thread asynchronously, so
         * an immediate draw could hit a not-yet-created EGL surface and leave
         * the wallpaper blank (which looks like switching stopped working).
         */
        private fun redrawWhenSurfaceReady(attempts: Int = 0) {
            if (!isVisible) return
            val r = renderer ?: return
            if (r.isSurfaceReady()) {
                drawCurrentImage()
                return
            }
            if (attempts >= 60) {
                // The EGL surface never became ready (e.g. initialization keeps
                // failing). Stop polling: endless 50ms wakeups would waste
                // battery. A later surfaceCreated()/visibility event retries.
                AppLog.w(TAG, "Surface never became ready after ${attempts * 50L}ms; stopping redraw polling")
                return
            }
            mainHandler.postDelayed({ redrawWhenSurfaceReady(attempts + 1) }, 50L)
        }

        /**
         * Called (on the decode thread) when a video failed to start - e.g. it
         * was superseded by an even newer switch, or the GL resources were torn
         * down concurrently. lastDisplayedId must be reset, otherwise the
         * engine thinks the new media is already on screen and the previous
         * video's last frame stays frozen forever. A delayed redraw retries the
         * current media if nothing else started playing.
         */
        // 视频起不来时的恢复见 [MediaFailureRecovery.onVideoStartFailed]。

        /**
         * Extract the first frame of a video as a fallback static image (used
         * when a device cannot play the video through MediaCodec/SurfaceTexture).
         * Shared with the static applier (see [FirstFrame]): one implementation,
         * with the container rotation applied, so portrait recordings are
         * upright in both modes.
         */
        private fun videoFirstFrame(uriStr: String, positionUs: Long = 0L): Bitmap? =
            bitmapLoader.videoFirstFrame(uriStr, positionUs)

        override fun onSurfaceChanged(holder: SurfaceHolder?, format: Int, width: Int, height: Int) {
            try {
                val oldW = cachedScreenW
                val oldH = cachedScreenH
                val sizeChanged = oldW > 0f && oldH > 0f &&
                    (oldW != width.toFloat() || oldH != height.toFloat())
                cachedScreenW = width.toFloat()
                cachedScreenH = height.toFloat()
                renderer?.surfaceChanged(width, height)
                if (sizeChanged) {
                    // The screen size changed (rotation / resize): the
                    // currently displayed media was decoded (or its buffer
                    // sized) for the OLD dimensions. Re-presenting the old
                    // texture is not enough on some tablets (HyperOS is
                    // known to keep showing the previous-dimension frame
                    // distorted after rotation). Invalidate the displayed
                    // state so drawCurrentImage() re-decodes and re-renders
                    // against the NEW surface size.
                    //
                    // This is done even while the wallpaper is NOT visible:
                    // rotating inside another app still recreates this surface,
                    // and the FILL/STRETCH 90° decision was made from the OLD
                    // orientation at decode time. Skipping it left a
                    // wrongly-rotated, blurry image on screen when the user came
                    // back to the desktop, until the next switch.
                    AppLog.d(TAG, "Surface size changed ${oldW.toInt()}x${oldH.toInt()} -> ${width}x$height; forcing re-render")
                    pendingOrientationRedraw.set(true)
                    // The prefetched next image was decoded for the OLD
                    // dimensions; keep it would make the next switch render
                    // a stale-size bitmap (blurry after a rotation).
                    prefetch.clear()
                }
                if (isVisible && surfaceReady) {
                    drawCurrentImage()
                }
            } catch (t: Throwable) {
                AppLog.e(TAG, "onSurfaceChanged failed", t)
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder?) {
            surfaceReady = false
            lastDisplayedId = 0L
            // The surface is gone: the renderer stops presenting, so a video that
            // was playing can no longer produce frames. Cancel the health monitor
            // instead of letting it trigger a spurious recovery switch while the
            // surface is destroyed.
            //
            // `video.active` is deliberately NOT cleared here: it is also the identity
            // the visibility path uses ("a video session is alive, keep it" - see
            // onVisibilityChanged), and clearing it made a rotation that destroyed
            // the surface tear down the decoder + audio session even though the
            // renderer was still holding the clip. The monitor is cancelled
            // explicitly above, and every other consumer of `video.active`
            // (drawCurrentImage's videoWasPlaying, the watchdogs) additionally
            // checks `renderer?.isVideoPlaying`, so a stale `true` cannot resurrect
            // a dead session.
            video.cancelHealthMonitor()
            renderer?.surfaceDestroyed()
            gif.pause()
        }
        override fun onTouchEvent(event: MotionEvent) {
            // 触摸只会送到当前真正可见的壁纸窗口：这是“确实在桌面”的可靠证据。
            // 某些 ROM 在选壁纸对话框关闭后不补发 onVisibilityChanged(true)，
            // 导致 video/audio 永远停在 “wallpaper not visible”；用户一碰桌面
            // 就应当立刻恢复，而不是等下一次系统回调。
            if (!appInForeground && renderer?.powerSaveMode == true) {
                power.setVisibleInput(true)
                power.refresh("user-touch")
            }
            touch.handle(event)
            super.onTouchEvent(event)
        }

        internal fun hideFloatingButtonNow() {
            floating.dismissNow()
        }

        /**
         * Our activity came to the front / went away (see the companion's
         * [setAppForeground]).
         *
         * Foreground: mute and hide NOW instead of waiting for
         * onVisibilityChanged, which lags behind the window animation. The
         * low-power switch also stops the decode/render work while our UI is in
         * front of the wallpaper.
         *
         * Hidden: re-evaluate - the wallpaper may be visible again (sound comes
         * back on the home screen), or another app/keyguard may still cover it.
         */
        internal fun applyAppForeground(foreground: Boolean) {
            if (appInForeground == foreground) return
            appInForeground = foreground
            if (foreground) {
                visibleBeforeAppForeground = isVisible
                power.onAppEntered()
                AppLog.d(TAG, "App UI foreground: mute audio now, pause decode after the open animation")
                // The sound stops with the tap (user requirement), but the picture
                // keeps playing until our UI has really covered the wallpaper:
                // pausing the decode at once froze the video DURING the app-open
                // animation, which is visible only for our own app - other apps
                // reach us through the system's covered report ~1.1s later
                // (measured; see APP_ENTRY_PAUSE_GRACE_MS).
                renderer?.muteAudioKeepingVideo()
                // The deferred pause evaluation lives in PowerSaveController:
                // the decode survives the open animation while a covered report
                // that arrives earlier still pauses us right away.
                hideFloatingButtonNow()
                // 显式把闸门关上：即使 MainActivity 的 dismiss 路径没走到（预览引擎/时序），
                // 应用在前台期间也不会再冒出来。
                floating.onAppForeground(true)
            } else {
                AppLog.d(TAG, "App UI hidden: re-evaluating wallpaper state")
                // 应用已离开前台：解除"进应用后一直隐藏"的闸门，回到桌面才重新显示。
                floating.onAppForeground(false)
                // Resuming only on the system's visibility callback costs 1.5-2.5s
                // of silence on this ROM (measured): the callback that says "the
                // wallpaper is visible again" arrives long after the launcher is
                // up. The wallpaper was visible right before our UI opened and the
                // screen is on with no keyguard, so the user is back on the home
                // screen - resume now and let the callback correct us if they
                // actually switched into another app (worst case a ~0.3s blip
                // instead of seconds of silence).
                val keyguardShowing = try {
                    (getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)
                        ?.isKeyguardLocked == true
                } catch (_: Exception) {
                    false
                }
                val backOnDesktop = (visibleBeforeAppForeground || resumeOnNextAppExit) &&
                    !keyguardShowing && powerManager.isInteractive
                resumeOnNextAppExit = false
                if (isVisible || backOnDesktop) {
                    // Optimistic visibility for the power-save inputs only: the
                    // system's own callback may still be 1.5-2.5s away, and it
                    // corrects this input as soon as it arrives.
                    power.setVisibleInput(true)
                }
                // Arms the exit grace: the resume itself is delayed inside
                // PowerSaveController (whichever signal asks for it first).
                power.onAppLeft()
                floating.update()
            }
        }

        internal fun requestSwitchFromOutside(source: String, groupId: Long = 0L): Boolean {
            if (activeEngine !== this) return false
            // 悬浮按钮只出现在桌面上；点它同样证明壁纸可见（手动按钮走
            // SOURCE_MANUAL，此时 App 在前台，不能算）。
            if (!appInForeground && source == SOURCE_FLOATING &&
                renderer?.powerSaveMode == true
            ) {
                power.setVisibleInput(true)
                power.refresh("floating-tap")
            }
            switchQueue.request(source, null, groupId)
            return true
        }

        /** Apply one specific media from outside (see the companion's push). */
        internal fun requestTargetFromOutside(source: String, targetId: Long): Boolean {
            if (activeEngine !== this) return false
            switchQueue.request(source, targetId)
            return true
        }

        internal fun refreshFloatingButtonNow() {
            floating.update()
        }

        /**
         * 视频播完再切（独立于定时切换）: 这一段播完后决定要不要换一张。
         *
         * 与 [SwitchExecutor] 里的定时 hold 分开：那条只解决"定时 tick 别把
         * 视频切断"，这条解决"视频自己播完就该换"，所以**不看定时开关**——
         * 定时关着也照切。计数按「当前媒体」分组：换到别的视频就从头数。
         */
        private suspend fun maybeSwitchAfterVideoPass() {
            if (!::db.isInitialized || isPreview) return
            // 循环播放关掉时视频不会再有下一遍：播完就停帧，这条切换不生效。
            if (!videoLoopSetting) {
                AppLog.d(TAG, "Video pass finished: loop playback is off, not switching")
                return
            }
            val dao = try {
                db.settingsDao()
            } catch (_: Exception) {
                return
            }
            val enabled = try {
                dao.getBool(SettingsKeys.VIDEO_PLAY_TO_END, false)
            } catch (_: Exception) {
                false
            }
            if (!enabled) {
                videoPassCount = 0
                return
            }
            val repeats = try {
                // 用户可填任意正整数；Long 转 Int 时先夹到 Int 范围，避免溢出成负数。
                dao.getLong(
                    SettingsKeys.VIDEO_PLAY_TO_END_REPEATS,
                    SettingsKeys.VIDEO_PLAY_TO_END_REPEATS_DEFAULT.toLong(),
                ).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            } catch (_: Exception) {
                SettingsKeys.VIDEO_PLAY_TO_END_REPEATS_DEFAULT
            }
            val shownId = lastDisplayedId
            if (shownId != videoPassMediaId) {
                videoPassMediaId = shownId
                videoPassCount = 0
            }
            val due = SwitchPicking.videoEndSwitchDue(
                optionEnabled = true,
                repeats = repeats,
                passesThisClip = videoPassCount,
            )
            if (!due) {
                videoPassCount += 1
                AppLog.d(
                    TAG,
                    "Video pass finished: ${videoPassCount}/${repeats.coerceAtLeast(1)}, keep playing"
                )
                return
            }
            videoPassCount = 0
            // 选片池 = **所有启用分组**（与定时/手动切换同一口径）：播完再切不是
            // "在这个分组内部轮换"。以前这里把当前视频所属的 groupId 传下去，
            // 引擎就只在该分组里选片（用户反馈：播完再切只在一个分组内换）。
            // 传 0 走屏幕级选片，选中后同样会把 LAST_IMAGE_ID 落库
            // （见 SwitchExecutor 的 setLong(LAST_IMAGE_ID, ...)），不会原地打转。
            val shownGroup = try {
                db.wallpaperImageDao().getImageById(shownId)?.groupId ?: 0L
            } catch (_: Exception) {
                0L
            }
            AppLog.d(
                TAG,
                "Video pass finished: switching (repeats=$repeats fromGroup=$shownGroup, pool=all groups)"
            )
            // 「只切视频」：这一跳只落在动图上，别把图片切上来（那样视频轮换就断了）。
            val onlyVideo = try {
                dao.getBool(SettingsKeys.VIDEO_PLAY_TO_END_ONLY_VIDEO, false)
            } catch (_: Exception) {
                false
            }
            if (onlyVideo) {
                val next = try {
                    com.wallpaperswitcher.engine.MediaPick.nextMotion(
                        db, WallpaperTarget.SLOT_HOME, shownId
                    )
                } catch (_: Exception) {
                    null
                }
                if (next == null) {
                    AppLog.d(
                        TAG,
                        "Video pass finished: 只切视频 but there is no other motion media, keep playing"
                    )
                    return
                }
                AppLog.d(
                    TAG,
                    "Video pass finished: switching to motion media id=${next.id} (only-video)"
                )
                switchQueue.request(SOURCE_VIDEO_END, next.id)
                return
            }
            // 与定时 tick / 解锁切换 / 下一张预览同源：顺序模式按分组走
            // （walker 会自己跨组），随机/洗牌保持屏幕级池。
            val autoGroup = try {
                com.wallpaperswitcher.engine.GroupSchedulePlan
                    .autoTriggerGroupId(db, WallpaperTarget.SLOT_HOME)
            } catch (_: Exception) {
                0L
            }
            switchQueue.request(SOURCE_VIDEO_END, null, autoGroup)
        }

        /**
         * 快速前台探测。
         *
         * 系统那条"壁纸被遮挡"回调在这台 ROM 上要 250~430ms 才到（实测：点开
         * 系统设置后，悬浮按钮 16.379 已经收了，回调 16.637 才来）。视频声音以前
         * 只等这条回调，所以总比按钮慢半拍。
         *
         * 这里用 UsageStats 自己轮询"最前面是哪个包"（悬浮按钮早就在走这条路，
         * 所以它总是先反应）：
         *  - 别的 App 到前台 → 立刻按"被遮挡"处理（停声音、收按钮）；
         *  - 回到桌面 → 立刻松开（恢复声音/按钮）。
         * 遮挡回调仍然保留，谁先到听谁的。
         *
         * 开销：只在壁纸可见时跑；有视频在放或悬浮按钮开着时 250ms 一次，
         * 否则 1s 一次（每次是一次 UsageStats 查询，1~3ms）；切后台就停。
         */
        private val FAST_WATCH_MS = 250L
        private val FAST_WATCH_IDLE_MS = 1_000L
        private var fastWatchJob: kotlinx.coroutines.Job? = null

        private fun startFastForegroundWatch() {
            if (isPreview) return
            if (fastWatchJob?.isActive == true) return
            fastWatchJob = scope.launch {
                AppLog.d(TAG, "Fast foreground watch started")
                while (isActive && !engineDestroyed) {
                    if (!isVisible) {
                        delay(FAST_WATCH_IDLE_MS)
                        continue
                    }
                    val interesting = renderer?.isVideoPlaying == true || floating.isEnabled()
                    try {
                        val top = com.wallpaperswitcher.engine.LauncherForeground
                            .topForegroundPackage(applicationContext)
                        val launcher = com.wallpaperswitcher.engine.LauncherForeground
                            .launcherPackage(applicationContext)
                        if (top != null && launcher != null) {
                            if (top != launcher && top != applicationContext.packageName) {
                                // 别的 App 到前台：立刻停声音 + 收按钮。
                                power.setVisibleInput(false)
                                power.refresh("usagestats")
                                floating.dismissNow()
                            } else if (top == launcher) {
                                // 回到桌面：立刻松开。
                                power.setVisibleInput(true)
                                power.refresh("usagestats")
                            }
                        }
                    } catch (_: Throwable) {
                        // 查询失败：退回原有的遮挡回调路径。
                    }
                    delay(if (interesting) FAST_WATCH_MS else FAST_WATCH_IDLE_MS)
                }
                AppLog.d(TAG, "Fast foreground watch stopped")
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            try {
                AppLog.d(TAG, "Visibility changed: visible=$visible (preview=$isPreview)")
                isVisible = visible
                if (visible) startFastForegroundWatch()
                if (visible) resumeOnNextAppExit = false
                // The callback is authoritative for the power-save input too (it
                // also clears the optimistic value set when our own UI closed).
                power.setVisibleInput(visible)
                if (visible) {
                    cancelMediaReleaseWhileLocked()
                    selfHealTimerService()
                    // 回到桌面：**立刻**显示悬钮（不等 900ms 的看门狗）。
                    floating.onWallpaperVisible()
                    power.refresh("visibility")
                    // Retry the EGL setup if it failed earlier on this device
                    // (some drivers fail the first attempt, leaving the
                    // wallpaper black). No-op when the surface is healthy.
                    try { renderer?.retrySurfaceIfNeeded() } catch (_: Exception) {}
                    scope.launch {
                        if (!surfaceReady || renderer == null) return@launch
                        // A tap-to-set whose system screen may still be cancelled:
                        // the cursor was moved so the PICKER's preview could render
                        // the tapped media, and the real wallpaper must not follow
                        // it unless the user confirmed.
                        //
                        // 2026-12-21 用户报「预览没点设置壁纸、把预览划掉，桌面立刻
                        // 变成那张图」：原来的写法是 `if (hasPendingPreviewPick())
                        // return@launch` —— 只是**不重绘**，但游标（LAST_IMAGE_ID）
                        // 已经被 setAsLiveWallpaper 改成被点的那张。取消后桌面立刻
                        // 可见，本函数被 onVisibilityChanged(true) 触发；而回滚游标
                        // 要等预览引擎 onDestroy 里那段 1.5s 的延迟。返回的红绘前
                        // 游标还没回滚（或别的路径已经用它画了图），壁纸就变了。
                        //
                        // 现在：只要还有待确认的 pick，就**立刻**按取消处理（把
                        // HOME / 分组游标回滚）并放弃本次重绘。真正的「确认」会由
                        // 真实引擎 onCreate（realApplySincePick=true）或壁纸 id
                        // 变化把 pending 清掉，不会走到这里。
                        // 只有**真实引擎**（非预览）才按「取消」回滚游标。
                        //
                        // 2026-12-21 二次报告「预览里显示的是桌面当前那张，不是刚点的」：
                        // 上一版的判断没有区分引擎实例 —— 预览引擎自己在 onCreate 之后
                        // 立刻收到 onVisibilityChanged(true)（pick 还没决定），于是也被
                        // 判成取消、游标被提前回滚成桌面那张（日志 12:10:09.025
                        // Pending pick while becoming visible…），预览于是画了旧图。
                        //
                        // 2026-12-21 三次报告「点设置壁纸后桌面不变」：点确认时系统会
                        // 新建一个真实引擎（日志 12:24:11.130
                        // "Real engine created while the picker is open: pending pick kept"），
                        // 它 onCreate 后立刻 onVisibilityChanged(true) → 也进了这个分支
                        // → 游标被回滚成旧图，确认就等于白点。
                        //
                        // 判据改成「**预览引擎还在**（previewEngineActive）就不回滚」：
                        //   · 预览还开着 → 这是同一场 pick 里的真实引擎（确认或系统重启），
                        //     回滚交给预览引擎 onDestroy 的 1.5s 窗口 / 壁纸 id 变化；
                        //   · 预览已经关了（isPreviewDialogOpen()=false）→ 用户取消后
                        //     桌面回来了，立刻回滚游标并放弃本次重绘（第 39 节修的问题）。
                        // 2026-12-21 四次报告「一点图片桌面立刻变成那张，还没点设置壁纸」：
                        // 点图后预览对话打开，但**真实引擎**（preview=false）也会收到一次
                        // onVisibilityChanged(true)（日志 12:30:08.695）。此时
                        //   isPreview=false ✓  hasPendingPreviewPick()=true ✓
                        //   isPreviewDialogOpen()=true  → 上一次加的 !isPreviewDialogOpen()
                        //   把回滚条件挡掉了 → 走到下面 savedId != lastDisplayedId →
                        //   drawCurrentImage() 按刚写入的 LAST_IMAGE_ID 重绘 → 桌面变了。
                        //
                        // 待确认的 pick 期间：真实引擎既不能回滚（不然确认就白点），
                        // 也**不能重绘**（不然没确认就生效）。所以这里无条件 return@launch。
                        // 回滚/确认两种归宿仍由：
                        //   · 预览引擎 onDestroy 的 1.5s 窗口（取消 → 回滚；确认 → 清 pending）
                        //   · 真实引擎 onCreate 里 realApplySincePick / pickerStillOpen
                        //   · 壁纸 id 变化（wallpaperIdsChangedSincePick）
                        // 负责。
                        if (!isPreview && hasPendingPreviewPick()) {
                            AppLog.d(
                                TAG,
                                "Pending pick: real engine becoming visible, redraw skipped " +
                                    "(pickerOpen=${isPreviewDialogOpen()})"
                            )
                            if (!isPreviewDialogOpen()) {
                                restoreHomeCursorAfterCancelledPick(applicationContext)
                            }
                            return@launch
                        }
                        val dao = db.settingsDao()
                        val savedId = dao.getLong(SettingsKeys.LAST_IMAGE_ID)
                        // A rotation that happened while the wallpaper was
                        // covered left the displayed media decoded for the old
                        // surface size / screen orientation (see
                        // onSurfaceChanged): redraw it even though the id did
                        // not change.
                        if (savedId != lastDisplayedId || lastDisplayedId == 0L ||
                            pendingOrientationRedraw.get()
                        ) {
                            // A video that is still alive (parked while the
                            // wallpaper was covered) must keep its session: the
                            // rotation only changed the surface size, and
                            // resetting video.active here would make
                            // drawCurrentImage() rebuild the decoder and the audio
                            // thread even though the clip can keep playing - see
                            // the rotation branch there.
                            if (video.active && renderer?.isVideoPlaying == true) {
                                AppLog.d(TAG, "Back on desktop after rotation: video kept alive")
                            } else {
                                video.markInactive()
                                clearCurrentBitmap()
                            }
                            drawCurrentImage()
                        }
                    }
                } else {
                    // The wallpaper is not visible: either the screen is off or
                    // another app covers it. Throttle decode/render so the engine
                    // stops burning power behind other apps. Playback never stops
                    // or restarts - it resumes full speed when visible again.
                    AppLog.d(TAG, "Wallpaper covered: pausing decode/audio")
                    floating.update()
                    power.refresh("visibility")
                    // Parked decoders/drawables still hold their resources: drop
                    // them once the wallpaper has been LOCKED that long (the task
                    // re-checks `isInteractive()`, so merely opening another app
                    // only parks them - see scheduleMediaReleaseWhileLocked).
                    scheduleMediaReleaseWhileLocked()
                }
            } catch (t: Throwable) {
                AppLog.e(TAG, "onVisibilityChanged failed", t)
            }
        }

        override fun onDestroy() {
            engineDestroyed = true
            // Only the active engine owns the static engineRunning flag. When
            // the wallpaper is re-applied, the OLD engine may receive its
            // onDestroy AFTER the new engine already started; clearing the flag
            // unconditionally would make the timer fall back to the static path
            // and drop unlock/double-tap while the new engine is alive (exactly
            // what the captured logs showed).
            if (activeEngine === this) {
                activeEngine = null
                engineRunning = false
            }
            // The preview engine only releases the "system dialog is open"
            // hold when the picker really went away (it is the instance that
            // claimed it in onCreate).
            if (isPreview) {
                // Read the wallpaper ids BEFORE releasing the timer hold and
                // poking the loops below: a lock tick that fires right after the
                // poke could write a static lock wallpaper, and that write must
                // never be mistaken for the user's confirm (see
                // wallpaperIdsChangedSincePick).
                val confirmedByWallpaperId = wallpaperIdsChangedSincePick()
                val pickedHomeId = previewPickHomeId
                previewEngineActive = false
                // The system dialog is closing: wake the timer loops now instead
                // of letting them wait out PREVIEW_DIALOG_HOLD_WAIT_MS.
                WallpaperSwitchService.poke(applicationContext)
                // If the user confirmed, the system creates the REAL engine (which
                // records the confirmation in its onCreate). If it did not, the
                // picker was cancelled and the media recorded by
                // setAsLiveWallpaper must not be applied to the lock screen by a
                // later, unrelated engine recreation. `engineRunning` cannot tell
                // the two apart when our live wallpaper was ALREADY the active one:
                // it stays true in both cases, which is why the decision looks at
                // the pending pick and the system wallpaper ids instead.
                val appContext = applicationContext
                // Identity of THIS pick session. The decision must not touch state
                // that a newer pick (or an already-made decision) owns, so it is
                // gated on the pick's own timestamp instead of on the engine
                // generation: a mid-picker engine rebuild bumped the generation,
                // the old gate then skipped BOTH branches, and the unconfirmed
                // cursor move stayed in place (see onCreate above).
                val pickAtStart = previewPickAtMs
                val confirmedNow = confirmedByWallpaperId || realApplySincePick
                ioScope.launch {
                    try {
                        kotlinx.coroutines.delay(
                            if (confirmedNow) PICK_CONFIRM_GRACE_MS
                            else PICK_CANCEL_GRACE_MS
                        )
                        if (previewPickAtMs == pickAtStart && hasPendingPreviewPick()) {
                            if (confirmedByWallpaperId || realApplySincePick ||
                                wallpaperIdsChangedSincePick()
                            ) {
                                // MIUI/HyperOS: re-applying the live wallpaper that
                                // is already ours does not re-create this service,
                                // so "no new engine" is a false negative. Keep the
                                // cursor and make the (still running) engine apply
                                // the media the user confirmed.
                                AppLog.d(
                                    TAG,
                                    "Pick confirmed (idChange=$confirmedByWallpaperId " +
                                        "newEngine=$realApplySincePick): " +
                                        "pickedHomeId=$pickedHomeId prev=${previewPickPreviousHomeId}"
                                )
                                realApplySincePick = true
                                // Clears the pending pick, keeps the HOME cursor.
                                restoreHomeCursorAfterCancelledPick(appContext)
                                // The picked media: normally the pending pick's
                                // id; fall back to the HOME cursor, which the
                                // pick moved and the confirm keeps (the home
                                // timer is held while the picker is open, so it
                                // cannot have advanced in the meantime).
                                var targetHomeId = pickedHomeId
                                if (targetHomeId <= 0L) {
                                    // The pending pick is normally still there; it is
                                    // gone when a REAL engine was created between the
                                    // tap and this check (its onCreate clears it).
                                    // The HOME cursor the pick moved is then the
                                    // remaining record of what the user chose - and
                                    // it is still validated below (enabled,
                                    // home-capable group) so a stale cursor can never
                                    // re-apply a disabled group's media.
                                    targetHomeId = homeCursorForConfirmedPick(appContext)
                                }
                                if (targetHomeId > 0L) {
                                    pushConfirmedPickToEngine(targetHomeId)
                                }
                                try {
                                    // Let the desktop switch + the system dialog's
                                    // closing animation finish first: the slot
                                    // correction below decodes a full-screen image
                                    // and encodes a JPEG, and running that in the
                                    // same instant is exactly the stutter the user
                                    // reported right after tapping 设置壁纸.
                                    kotlinx.coroutines.delay(PICK_CONFIRM_ENFORCE_DELAY_MS)
                                    val enforced = WallpaperSwitchService
                                        .enforceSlotsAfterLiveApply(appContext)
                                    AppLog.d(
                                        TAG,
                                        "Slot enforcement after confirmed pick=$enforced"
                                    )
                                } catch (ce: kotlinx.coroutines.CancellationException) {
                                    throw ce
                                } catch (e: Exception) {
                                    AppLog.e(TAG, "Slot enforcement after confirmed pick failed", e)
                                }
                            } else {
                                AppLog.d(TAG, "Live wallpaper picker closed without a new engine: pick cancelled")
                                // Only clear the pick THIS session recorded: if the
                                // user already picked another media in the meantime,
                                // that newer pick must stay.
                                WallpaperSwitchService.clearManualPick(
                                    appContext,
                                    previewStartManualPickAt
                                )
                                // 取消时桌面壁纸必须保持原样：把点击时挪动的 HOME
                                // 游标放回去，否则真实引擎恢复可见时会按该游标把
                                // 预览过的那张图设成桌面壁纸（用户反馈"还是会出现"）。
                                restoreHomeCursorAfterCancelledPick(appContext)
                            }
                        } else {
                            AppLog.d(
                                TAG,
                                "Pick decision skipped: a newer pick or another decision " +
                                    "already owns the pending state"
                            )
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            lastDisplayedId = 0L
            switchInProgress = false
            switchStartedAt = 0L
            switchQueue.reset()
            mediaReleaseRunnable = null
            floating.shutdown()
            prefetch.clear()
            // Remove any pending delayed recovery / redraw callbacks so they
            // can never fire after the engine is destroyed.
            mainHandler.removeCallbacksAndMessages(null)
            try { applicationContext.unregisterReceiver(switchReceiver) } catch (_: Exception) {}
            try { applicationContext.unregisterReceiver(screenStateReceiver) } catch (_: Exception) {}
            if (::picker.isInitialized) picker.flush()
            try { renderer?.release() } catch (_: Exception) {}
            renderer = null
            rendererInitialized = false
            // GIF shutdown is serialized on its own render thread (see the
            // controller): stop the ticker, close the drawable and recycle
            // the ping-pong buffers there, then quit the thread.
            gif.shutdown()
            currentBitmap?.recycle(); currentBitmap = null
            retiredBitmap?.recycle(); retiredBitmap = null
            bitmapLoader.releaseDefaultBitmap()
            video.cancelHealthMonitor()
            scope.cancel()
            super.onDestroy()
        }

        /**
         * Android 15+ can stop a long-running foreground service while the app
         * is in the background. Whenever the wallpaper becomes (or is kept)
         * visible, restart the timer if it is enabled but dead.
         */
        private fun selfHealTimerService() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTimerSelfHealAt < 30_000L) return
            lastTimerSelfHealAt = now
            scope.launch {
                try {
                    // A *running* service does not mean its timer loops are alive:
                    // both loops `return` out of their while-loop while the screen
                    // is off (deliberately - zero wakeups) and only ACTION_SCREEN_ON
                    // brings them back. On devices that skip that broadcast the timer
                    // stayed dead forever while `running` kept this watchdog from
                    // noticing. poke() restarts the loops in place (and still stops
                    // itself again if the timers are switched off).
                    if (WallpaperSwitchService.running) {
                        WallpaperSwitchService.poke(applicationContext)
                        return@launch
                    }
                    // Either timer needs the service: the lock timer is
                    // independent of the home one and may be the only reason it
                    // has to run (same rule as BootReceiver / ensureRunning).
                    val dao = db.settingsDao()
                    val needed = dao.getBool(SettingsKeys.SERVICE_ENABLED, false) ||
                        dao.getBool(SettingsKeys.LOCK_TIMER_ENABLED, false)
                    if (needed) {
                        AppLog.d(TAG, "Timer enabled but service not running, restarting (engine watchdog)")
                        WallpaperSwitchService.start(applicationContext)
                    }
                } catch (e: Exception) {
                    AppLog.w(TAG, "Timer self-heal blocked (background FGS start?)", e)
                }
            }
        }

        // 视频会话的起播/停止/看门狗见 [VideoSessionController]。





        /**
         * Release the video decoder / GIF drawable once the wallpaper has been
         * LOCKED for [MEDIA_RELEASE_AFTER_SCREEN_OFF_MS].
         *
         * Both already stop consuming CPU when hidden (the loops wait on
         * [WallpaperRenderer.powerSaveMode] / the drawable is stopped), but they
         * keep their resources allocated: a hardware decoder + external texture
         * for video, the decoded frame buffers for a GIF (tens of MB). While the
         * screen is off nobody is watching, so dropping them is pure savings.
         *
         * A wallpaper that is merely covered by ANOTHER APP keeps its parked
         * session (the runnable re-checks `isInteractive()`): coming back to the
         * desktop then resumes from the same frame instead of restarting.
         *
         * When it really releases, the media is started again once the desktop
         * becomes visible ([lastDisplayedId] is reset so the redraw path
         * re-applies it).
         */
        /**
         * 锁屏亮着，而且锁屏壁纸就是这张动态壁纸（= 锁屏上看到的正是我们）。
         *
         * 锁屏后壁纸软件要**停止工作**（用户要求），所以这个判定只用来做两件事：
         * 给 [lockScreenSession] 置位（定时切换据此整段停机），以及写一行探测
         * 日志。它**不再**用来恢复解码/播放 —— 熄屏时解码停摆、媒体可能被释放，
         * 这些都要等解锁走正常恢复路径。
         *
         * 只在"锁屏没有独立静态壁纸"时成立：单独设了静态锁屏图的设备上，锁屏
         * 看到的不是我们。
         */
        private fun lockScreenShowsWallpaper(): Boolean {
            if (!powerManager.isInteractive) return false
            val km = try {
                getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            } catch (_: Throwable) {
                null
            }
            if (km?.isKeyguardLocked != true) return false
            lockScreenSession = true
            val now = SystemClock.elapsedRealtime()
            if (now - lockScreenProbeAtMs > LOCK_SCREEN_PROBE_MS) {
                lockScreenProbeAtMs = now
                lockScreenUsesOurWallpaper = queriesLockWallpaperFollowsSystem()
                AppLog.d(
                    TAG,
                    "Lock screen shares the system wallpaper=$lockScreenUsesOurWallpaper"
                )
            }
            return lockScreenUsesOurWallpaper
        }

        /**
         * WallpaperManager 里锁屏壁纸和系统壁纸是不是同一张。
         *
         * 相同（或锁屏没有单独的 id）= 锁屏沿用系统壁纸 = 锁屏上看到的就是我们的
         * 动态壁纸。查询失败按 true（没有独立锁屏壁纸是常态）。
         */
        /** 本次亮屏会话是否停在锁屏界面（见 [lockScreenSession]）。 */
        internal fun lockScreenSessionActive(): Boolean = lockScreenSession

        private fun queriesLockWallpaperFollowsSystem(): Boolean = try {
            val wm = android.app.WallpaperManager.getInstance(applicationContext)
            val lock = wm.getWallpaperId(android.app.WallpaperManager.FLAG_LOCK)
            val system = wm.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM)
            lock <= 0 || lock == system
        } catch (_: Throwable) {
            true
        }
        /**
         * 亮屏时停在锁屏界面：壁纸软件照常工作（用户要求）。
         *
         * 锁屏跟随动态壁纸（见 enforceSlotsLocked），锁屏上看到的就是这张
         * 动态壁纸，必须继续解码/渲染/播放。只有**黑屏**才整机停机 —— 那条
         * 路径由 power-save 的 screen-off 输入负责（PowerManager.isInteractive）。
         *
         * 熄屏期间系统可能给过 visibility=false，光等系统再回调会让锁屏壁纸停在
         * 最后一帧，所以这里把可见性输入拉回 true 并立刻重判一次。
         *
         * 锁屏设了独立静态壁纸时（[lockScreenShowsWallpaper] 为 false）锁屏上
         * 看到的不是我们：不解码，等解锁走正常恢复路径。
         */
        private fun resumeOnLockScreen() {
            if (engineDestroyed) return
            // 已经解锁（这台机器无密码，亮屏后键盘锁可能瞬间消失）：走正常路径。
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            if (km?.isKeyguardLocked != true) return
            if (!lockScreenShowsWallpaper()) {
                AppLog.d(TAG, "Lock screen has its own wallpaper: engine stays parked")
                return
            }
            AppLog.d(TAG, "Lock screen up: wallpaper keeps running (stop only when the screen is off)")
            power.setVisibleInput(true)
            power.refresh("lock-screen")
        }

        private fun scheduleMediaReleaseWhileLocked() {
            if (mediaReleaseRunnable != null) return
            val runnable = Runnable {
                mediaReleaseRunnable = null
                if (engineDestroyed || isVisible) return@Runnable
                // Only the lock screen releases: if the screen is still
                // interactive, the wallpaper is only covered by another app and
                // must keep its parked session (position preserved).
                if (powerManager.isInteractive()) return@Runnable
                if (video.active) {
                    AppLog.d(
                        TAG,
                        "Video session released after ${MEDIA_RELEASE_AFTER_SCREEN_OFF_MS / 1000}s " +
                            "locked (power save)"
                    )
                    video.stop()
                    // Coming back must NOT fade in (that reads as a black flash
                    // while the video rebuilds).
                    resumeFromPowerSave = true
                    lastDisplayedId = 0L
                    // 接着上次位置继续播放: remember where the clip was when the
                    // session was released, so the rebuild resumes there instead
                    // of jumping back to the beginning (user request). The value
                    // is picked up by the next video.start() for the same media -
                    // see video.resumePositionFor().
                    val releasedPositionUs = renderer?.lastVideoPositionUs ?: 0L
                    // Keep a still frame on screen for the rebuild: the restarted
                    // video needs ~100-200ms for its first frame, and on a surface
                    // that was recreated while locked (rotation) that gap would be
                    // black. The frame comes from the RESUME position, not the
                    // file's start, so the rebuild is seamless.
                    scope.launch {
                        try {
                            val dao = db.settingsDao()
                            val id = dao.getLong(SettingsKeys.LAST_IMAGE_ID)
                            val media = if (id > 0L) {
                                db.wallpaperImageDao().getImageById(id)
                            } else {
                                null
                            }
                            val uri = media?.takeIf { it.mediaType == MediaTypes.VIDEO }?.uri
                                ?: return@launch
                            // The resume only applies to THIS media; any other
                            // video that gets applied next starts at 0 (see
                            // video.resumePositionFor).
                            video.rememberResume(id, releasedPositionUs)
                            val frame = videoFirstFrame(uri, releasedPositionUs)
                                ?: return@launch
                            mainHandler.post {
                                // Already back (or the engine is gone): the normal
                                // redraw path owns the screen now.
                                if (engineDestroyed || isVisible) {
                                    if (!frame.isRecycled) frame.recycle()
                                    return@post
                                }
                                clearCurrentBitmap()
                                currentBitmap = frame
                                renderer?.showImage(frame, currentScaleMode)
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    return@Runnable
                }
                if (gif.isActive()) {
                    AppLog.d(
                        TAG,
                        "GIF released after ${MEDIA_RELEASE_AFTER_SCREEN_OFF_MS / 1000}s locked (power save)"
                    )
                    gif.releaseWhileLocked()
                    resumeFromPowerSave = true
                    lastDisplayedId = 0L
                }
            }
            mediaReleaseRunnable = runnable
            mainHandler.postDelayed(runnable, MEDIA_RELEASE_AFTER_SCREEN_OFF_MS)
        }

        private fun cancelMediaReleaseWhileLocked() {
            mediaReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
            mediaReleaseRunnable = null
        }

        /**
         * Live scale-mode change from Settings: update the field used by every
         * future render/redraw and ask the renderer to re-fit the currently
         * displayed media without restarting it (images re-present from the
         * existing texture, video quads recompute for the next frame, GIF
         * frames read [currentScaleMode] every tick).
         */
        private fun applyScaleModeLive(mode: ScaleMode) {
            val previous = currentScaleMode
            if (previous == mode) return
            currentScaleMode = mode
            // FILL decodes landscape media rotated to the screen orientation;
            // a stale prefetch would carry the previous mode's orientation.
            prefetch.clear()
            renderer?.applyScaleMode(mode)
            // Static images need a fresh decode (not just a re-quad) when the
            // mode toggles across FILL so the FILL 90° orientation applies;
            // video/GIF pick the new quad up on their next frames.
            val shownBitmap = currentBitmap
            val staticImageActive = !video.active && !gif.isActive() &&
                shownBitmap != null && !shownBitmap.isRecycled
            if (staticImageActive) {
                lastDisplayedId = 0L
                drawCurrentImage()
            }
            AppLog.d(TAG, "Scale mode changed live to $mode (previous $previous)")
        }

        /** 过渡动画 change pushed from the settings screen (see the companion). */
        internal fun applyTransitionMode(mode: String) {
            renderer?.setTransitionMode(mode)
        }

        /** 静态图微动效 change pushed from the settings screen (see the companion). */
        internal fun applyKenBurnsEnabled(enabled: Boolean) {
            renderer?.setKenBurnsEnabled(enabled)
        }

        /** 放大算法变化（见 [com.wallpaperswitcher.engine.EnhanceMode]）。 */
        internal fun applyEnhanceMode(mode: Int) {
            renderer?.setEnhanceMode(mode)
        }

        /** 设置页改了柔化参数：直接推给渲染器（见 [applyBlurFromSettings]）。 */
        internal fun applyBlurNow(radiusPx: Float) {
            renderer?.applyBlur(radiusPx)
        }

        private fun applyRotateSettingsLive(enabled: Boolean, clockwise: Boolean) {
            val changed = autoRotateMismatch != enabled || autoRotateClockwise != clockwise
            autoRotateMismatch = enabled
            autoRotateClockwise = clockwise
            if (!changed) {
                // 引擎状态没变，但**渲染器可能是刚重建的**（surface/引擎重建后
                // 它带着默认值）。只比较引擎字段就会把它留在默认方向上，
                // 所以这里仍然把值推一遍；下面那些"重新解码/重画"只在真变化时做。
                renderer?.autoRotateMismatch = enabled
                renderer?.autoRotateClockwise = clockwise
                return
            }
            // A prefetch decoded under the previous setting would carry the
            // wrong orientation; drop it so the next switch decodes fresh.
            prefetch.clear()
            renderer?.autoRotateMismatch = enabled
            renderer?.autoRotateClockwise = clockwise
            renderer?.refreshAfterAutoRotateChange()
            AppLog.d(TAG, "Auto rotate mismatch = $enabled, clockwise = $clockwise")
            // Static images are decoded with the rotation applied at load time,
            // so they need a fresh decode; GIFs must restart to rebuild rotated
            // frames; videos only recompute their quad (done above).
            val shownBitmap = currentBitmap
            val staticImageActive = !video.active && !gif.isActive() &&
                shownBitmap != null && !shownBitmap.isRecycled
            val gifActive = !video.active && gif.isActive()
            if (staticImageActive || gifActive) {
                lastDisplayedId = 0L
                drawCurrentImage()
            }
        }

        // ======== Switch logic ========

        /**
         * Submit a switch request. Requests are processed one at a time by a
         * single consumer, so a busy engine queues new triggers instead of
         * dropping them, and a single stuck/failed switch can never disable
         * timer / double-tap / unlock switching permanently.
         */


        /**
         * The group a user tap (悬浮按钮 / 双击 / 立即切换) belongs to.
         *
         * The timer always carries the group its schedule picked, but those
         * triggers reach the engine directly with `groupId = 0`. Resolving the
         * group here - on the switch consumer, not on the tap's main thread -
         * keeps the tap's pick, cursor and prefetch inside the same group as
         * the timer (see [com.wallpaperswitcher.engine.GroupSchedulePlan]).
         *
         * @return 0 when no group drives its own rhythm; the screen-wide pick is
         *   the correct default then.
         */
        private suspend fun resolveUserTapGroup(req: SwitchRequest): Long {
            if (req.targetId != null || req.groupId > 0L) return req.groupId
            if (!isUserTapSource(req.source)) return 0L
            // 手动触发**跟随分组调度**（用户决定），但**只有顺序模式**这样做：
            // 点「换一张」/ 悬浮按钮 / 双击时用的就是下一次定时切换会用的那个分组，
            // 于是分组自己的 仅图片 / 仅视频 过滤和它自己的媒体游标也对手动切换生效，
            // 「下一张预览」和这一下点击指向同一张。
            //
            // 随机 / 洗牌必须留在屏幕级池（返回 0）：按分组解析会把它们变成严格
            // 的分组轮转（用户看到的 28→29→32 循环），这正是当初删掉分组级 tick
            // 的原因，也和 WallpaperSwitchService.nextScreenTick 的分流保持一致。
            val sequential = try {
                val settingsDao = com.wallpaperswitcher.data.AppDatabase
                    .getInstance(this@LiveWallpaperService).settingsDao()
                com.wallpaperswitcher.data.SwitchMode.valueOf(
                    settingsDao.getString(
                        com.wallpaperswitcher.data.SettingsKeys.GLOBAL_SWITCH_MODE,
                        com.wallpaperswitcher.data.SwitchMode.RANDOM.name,
                    )
                ) == com.wallpaperswitcher.data.SwitchMode.SEQUENTIAL
            } catch (_: Throwable) {
                false
            }
            if (!sequential) return 0L
            return try {
                com.wallpaperswitcher.engine.GroupSchedulePlan
                    .nextHomeGroupId(this@LiveWallpaperService)
            } catch (_: Throwable) {
                0L
            }
        }

        // 一次切换的完整流程见 [SwitchExecutor]；引擎只提供渲染状态与三个渲染动作。




        /**
         * True for the triggers the user performs by hand: the floating button,
         * a double tap on the desktop, or the "立即切换壁纸" button. These get
         * their own tap queue (each tap switches) and always leave a prefetched
         * next image behind, so tapping again is a ~20ms texture upload instead
         * of a ~250ms decode ("不跟手").
         */
        private fun isUserTapSource(source: String): Boolean =
            source == SOURCE_FLOATING ||
                source == SOURCE_DOUBLE_TAP ||
                source == SOURCE_MANUAL ||
                // 「上一张」（悬钮双击）也是用户主动要的结果：不列入这里的话，
                // 它会被当成"自动切换"，在刚点过一下（USER_SWITCH_GRACE_MS 内）
                // 时直接被丢弃 —— 用户看到的就是"刚切过再双击，有提示但不回退，
                // 等一会再双击才行"。
                source == SOURCE_FLOATING_PREVIOUS

        /**
         * Release optional memory on system low-memory pressure: the
         * prefetched next-image bitmap, the displayed static image's CPU
         * bitmap (its GL texture keeps the pixels on screen) and the GIF
         * ping-pong buffers when no GIF is driving the screen.
         *
         * Runs on the MAIN thread (Application.onTrimMemory -> here).
         *
         * What is never released, and why:
         * - **视频播放中** (`video.active`): the decoder + external texture are
         *   the live picture; dropping them is the parked-release path
         *   ([scheduleMediaReleaseWhileLocked], which re-arms a redraw), not this
         *   one.
         * - **切换进行中** (`switchInProgress` / `redrawInProgress`): a switch in
         *   flight still owns/hands over `currentBitmap`
         *   (SwitchExecutor's retain/clear and drawCurrentImage's decode). Taking
         *   it away there could recycle a bitmap the render thread is about to
         *   upload (`GLUtils.texImage2D` on a recycled bitmap fails, and the
         *   guard in renderImage would then silently skip the frame).
         * - **powerSaveMode**: the wallpaper is not visible (screen off / covered
         *   / our own UI). The parked-release path owns that state and must stay
         *   the only one releasing media there, otherwise a resume would have
         *   nothing to re-apply.
         *
         * "释放后必须有人重绘" - every release below leaves a redraw trigger
         * behind:
         * - static image: the GL texture + the renderer's cached source size make
         *   the image re-presentable, and `surfaceChanged()` /
         *   `retrySurfaceIfNeeded()` / `refreshImageQuad()` /
         *   `repaintForTransition()` / Ken Burns all redraw from the texture now
         *   (see WallpaperRenderer.canRepaintFromTexture). `drawCurrentImage()`
         *   re-decodes the file on a rotation or when the desktop comes back.
         * - GIF: its buffers are only dropped while `!gif.isActive()`, i.e. when
         *   no ticker is painting into them; a later `gif.play()` allocates fresh
         *   ones, and a running ticker rebuilds them on its next tick.
         */
        internal fun trimMemoryNow() {
            prefetch.clear()
            // The transition bitmap is optional memory: the normal path decodes
            // the image again if it is ever needed.
            releaseRetiredBitmap()
            if (!isVisible || renderer?.powerSaveMode == true) return
            if (video.active || switchInProgress || redrawInProgress.get()) return
            // GIF first: while a GIF animates, its ping-pong buffers are the
            // frame targets the ticker is drawing into, so they are off limits
            // (dropping them mid-animation would leave the next ticks with
            // nothing to paint into). The static-image release below is
            // independent of this one: after a normal GIF switch
            // `currentBitmap` is null, but an empty-group placeholder or the
            // GIF health fallback can legitimately have both a bitmap and a
            // GIF on screen at once.
            if (!gif.isActive()) {
                gif.releaseBuffersForMemory()
            }
            val shown = currentBitmap ?: return
            if (shown.isRecycled) {
                currentBitmap = null
                return
            }
            // Read the dimensions BEFORE recycling: a recycled Bitmap answers
            // width/height as a matter of current implementation, not contract.
            val shownW = shown.width
            val shownH = shown.height
            // Static image on screen: hand its CPU pixels back. Ownership:
            // - the engine recycles it HERE, on the main thread, and drops its
            //   reference. Nothing else reads the pixels: the image is already
            //   in the GL texture, and the render thread holds its own reference
            //   to any bitmap whose upload that switch queued (the switch case
            //   is excluded above).
            // - the renderer forgets its `lastDenoiseBitmap` reference so the
            //   pixels are really collectable, and keeps a texture-side marker
            //   so a rotation/surface recreation still redraws (see
            //   WallpaperRenderer.dropImageBitmapForMemory).
            // `lastDisplayedId` is deliberately left alone: it keeps meaning "this
            // media is the one on screen", which is what the redraw path needs to
            // know to re-present or re-decode it (the texture makes re-decoding
            // unnecessary until something asks for a new decode).
            currentBitmap = null
            if (!shown.isRecycled) shown.recycle()
            renderer?.dropImageBitmapForMemory()
            AppLog.d(
                TAG,
                "Low memory: released the displayed image bitmap " +
                    "(${shownW}x${shownH}); GL texture kept for redraw"
            )
        }

        /**
         * True when this engine is visible and its EGL surface is ready to
         * present. See [isRenderSurfaceReady] for why the timer cares.
         */
        /** 壁纸此刻是否对用户可见；引擎还没建好渲染器时返回 null。 */
        internal fun wallpaperVisibleNow(): Boolean? = renderer?.powerSaveMode?.let { !it }

        internal fun isRenderSurfaceReadyNow(): Boolean =
            surfaceReady && renderer?.isSurfaceReady() == true


        // 预取决策/解码见 [PrefetchController].`r`n
        /**
         * Re-run [drawCurrentImage] shortly, at most once per pending retry and
         * at most [REDRAW_RETRY_LIMIT] times in a row.
         *
         * The retries exist because a switch/redraw in flight must win (see the
         * callers), but they used to be queued unconditionally by every trigger -
         * a surface event, a visibility change and a rotation could each start
         * their own 10Hz chain on the main thread, and the chain never ended while
         * a media load kept `switchInProgress` set (a stuck cloud provider holds
         * it for the full 15s load timeout). At most one retry may be pending,
         * and the budget bounds the whole episode.
         *
         * The budget counts QUEUED retries only: one rotation fires three
         * triggers (surface created/changed + visibility) and two of them are
         * coalesced into the pending one - counting those burned the budget up to
         * three times too fast, so a genuinely blocked redraw gave up early and
         * could leave a stale frame on screen. When the budget IS exhausted one
         * final deferred attempt is made (a single one, never a loop) before the
         * episode is abandoned with a log line.
         *
         * @return false when the redraw was abandoned without another attempt.
         */
        private fun retryDrawCurrentImageSoon(): Boolean {
            // Coalesce first: a trigger that finds a retry already pending costs
            // nothing and must not consume budget.
            if (!redrawRetryQueued.compareAndSet(false, true)) return true
            if (redrawRetryCount.incrementAndGet() > REDRAW_RETRY_LIMIT) {
                if (redrawFinalAttemptDone.compareAndSet(false, true)) {
                    AppLog.w(
                        TAG,
                        "Redraw still blocked after ${redrawRetryCount.get()} retries; " +
                            "final attempt (switchInProgress=$switchInProgress " +
                            "surfaceReady=$surfaceReady)"
                    )
                    mainHandler.postDelayed({
                        redrawRetryQueued.set(false)
                        drawCurrentImage()
                    }, REDRAW_RETRY_DELAY_MS)
                    return true
                }
                redrawRetryQueued.set(false)
                AppLog.w(
                    TAG,
                    "Redraw abandoned after ${redrawRetryCount.get()} retries " +
                        "(switchInProgress=$switchInProgress surfaceReady=$surfaceReady)"
                )
                redrawRetryCount.set(0)
                return false
            }
            mainHandler.postDelayed({
                redrawRetryQueued.set(false)
                drawCurrentImage()
            }, REDRAW_RETRY_DELAY_MS)
            return true
        }

        private fun drawCurrentImage() {
            if (!surfaceReady || !isVisible) return
            // 待确认的「设为动态壁纸」pick 期间，**真实引擎**不能按
            // LAST_IMAGE_ID 重绘 —— 那个游标被 setAsLiveWallpaper 挪到了预览那张
            // （预览引擎 isPreview 读它，不受此守卫影响）。
            //
            // 2026-12-21 用户报「没点设置壁纸桌面就变了」：上一版只在
            // onVisibilityChanged 的 scope.launch 里拦，但 drawCurrentImage 还有
            // 别的入口（onSurfaceCreated / onSurfaceChanged / 亮屏 / switch 回调…），
            // 任何一条都能把预览那张画到桌面上。守卫放在这里一网打尽。
            if (!isPreview && hasPendingPreviewPick()) {
                AppLog.d(TAG, "Pending pick: real engine redraw skipped (pending pick)")
                return
            }
            if (renderer?.powerSaveMode == true) {
                // Visible but the power-save flag is still set: a resume waits
                // [VISIBILITY_DEBOUNCE_MS] before it is applied, and the redraw
                // that follows immediately on onVisibilityChanged(true) used to
                // hit this line and be DROPPED. The media released while locked
                // then never came back: the wallpaper stayed frozen on the still
                // frame of a video (emulator log 05:21:45 released → 05:21:59
                // visible → no "Video started" ever again), so the video's
                // playback position and the file simply stopped matching.
                // Retry while the wallpaper is really visible; when it is covered
                // there is nothing to draw and the retry is skipped.
                if (isVisible) retryDrawCurrentImageSoon()
                return
            }
            val r = renderer ?: return
            if (switchInProgress) {
                // A switch is running right now; retry shortly instead of
                // racing with it (concurrent startVideo + stopVideoAndRender on
                // the GL renderer caused native crashes during timed switches).
                retryDrawCurrentImageSoon()
                return
            }
            // Guard against concurrent redraws (e.g. a surface event and a
            // visibility change firing at the same time) - two concurrent
            // drawCurrentImage calls would start the same video twice.
            if (!redrawInProgress.compareAndSet(false, true)) {
                // A redraw is already running (e.g. rapid rotation triggered a
                // new surface change while the old one is still decoding).
                // Retry shortly instead of dropping: the LAST state (final
                // orientation/size) must always win, otherwise the wallpaper
                // can be left showing a stale-orientation frame.
                retryDrawCurrentImageSoon()
                return
            }
            // This attempt really runs: the retry budget applies to the current
            // episode only.
            redrawRetryCount.set(0)
            redrawFinalAttemptDone.set(false)

            scope.launch {
                try {
                    if (switchInProgress) {
                        retryDrawCurrentImageSoon()
                        return@launch
                    }
                    val dao = db.settingsDao()
                    val imageDao = db.wallpaperImageDao()
                    applyClarityMode()
                    applyBlurMode()
                    applyKenBurnsMode()
                    autoRotateMismatch = try {
                        dao.getBool(SettingsKeys.ROTATE_MISMATCH_ENABLED, false)
                    } catch (_: Exception) {
                        true
                    }
                    renderer?.autoRotateMismatch = autoRotateMismatch
                    autoRotateClockwise = try {
                        dao.getBool(SettingsKeys.ROTATE_MISMATCH_CW, true)
                    } catch (_: Exception) {
                        true
                    }
                    renderer?.autoRotateClockwise = autoRotateClockwise
                    var imageId = dao.getLong(SettingsKeys.LAST_IMAGE_ID)

                    val orientationRedraw = pendingOrientationRedraw.compareAndSet(true, false)
                    if (!orientationRedraw && imageId == lastDisplayedId && lastDisplayedId != 0L) {
                        if (video.active && r.isVideoPlaying) return@launch
                        val shownBmp = currentBitmap
                        if (!video.active && shownBmp != null && !shownBmp.isRecycled) return@launch
                        // A GIF that is already rendering must not be re-decoded
                        // and restarted by a coincidental redraw (e.g. a
                        // visibility retry while a switch is settling).
                        if (!video.active && gif.isActive()) return@launch
                    }

                    currentScaleMode = try {
                        ScaleMode.valueOf(dao.getString(SettingsKeys.GLOBAL_SCALE_MODE, ScaleMode.FIT.name))
                    } catch (_: Exception) { ScaleMode.FIT }
                    var image = if (imageId > 0) imageDao.getImageById(imageId) else null

                    if (image == null) {
                        image = imageDao.getFirstFromEnabledGroups(HOME_SLOT)
                        if (image != null) dao.setLong(SettingsKeys.LAST_IMAGE_ID, image.id)
                    } else {
                        val group = db.wallpaperGroupDao().getGroupById(image.groupId)
                        // The engine renders the HOME screen: media whose group
                        // does not target 桌面 (lock-only groups, disabled
                        // groups, deleted groups) must never be shown here, even
                        // if LAST_IMAGE_ID still points at it (e.g. left over
                        // from a manual lock pick). Fall back to a home pick.
                        val homeSuitable = group != null && group.isEnabled &&
                            com.wallpaperswitcher.engine.WallpaperTarget
                                .fromName(group.target).suitsSlot(HOME_SLOT)
                        if (!homeSuitable) {
                            AppLog.d(
                                TAG,
                                "Last shown media is not for the home screen, picking a home one"
                            )
                            image = imageDao.getFirstFromEnabledGroups(HOME_SLOT)
                            if (image != null) dao.setLong(SettingsKeys.LAST_IMAGE_ID, image.id)
                        }
                    }

                    gif.pause()
                    // Remembered BEFORE the reset below: the video branch needs
                    // to know whether the media on screen was a playing clip
                    // (the old code tested `video.active` after clearing it, so the
                    // rotation-resume branch could never run).
                    val videoWasPlaying = video.active
                    video.markInactive()
                    // True when this redraw is the desktop coming back after the
                    // decoder was released for power save: no fade then (it would
                    // read as a black flash while the video rebuilds).
                    val resumedFromPowerSave = resumeFromPowerSave
                    resumeFromPowerSave = false

                    if (image != null) {
                        when (image.mediaType) {
                            MediaTypes.VIDEO -> {
                                // A ROTATION while this exact clip is on screen must
                                // NOT restart it. The renderer recreates its EGL
                                // surface and recomputes the video quad in
                                // surfaceChanged(), and the decode thread keeps
                                // feeding frames, so nothing has to be re-decoded
                                // here. Restarting (the old behaviour) discarded the
                                // playback position AND the audio session: the
                                // tablet log shows every turn as
                                // "Surface size changed" → "startVideo" →
                                // "Video started", with the picture visibly
                                // snapping back to the first frame.
                                val rotationKeepsClip = orientationRedraw &&
                                    r.isCurrentVideo(image.uri)
                                if (rotationKeepsClip && videoWasPlaying &&
                                    r.isVideoPlaying
                                ) {
                                    AppLog.d(TAG, "Rotation: video keeps playing (no restart)")
                                    // Re-apply the quad against the new surface size
                                    // (the turn may have flipped the auto-rotate
                                    // mismatch decision) without touching the
                                    // session.
                                    r.refreshAfterAutoRotateChange()
                                    return@launch
                                }
                                clearCurrentBitmap()
                                // The session did have to be rebuilt (the rotation
                                // destroyed the surface, or the decoder was released
                                // while the device was locked): continue at the
                                // position that was playing instead of jumping back
                                // to 0. The still frame shown while the decoder
                                // rebuilds is taken from this position too (see the
                                // release path), so the rebuild is seamless.
                                val resumeUs = video.resumePositionFor(image.id).let { pending ->
                                    if (pending > 0L) {
                                        pending
                                    } else if (rotationKeepsClip) {
                                        r.lastVideoPositionUs.also { position ->
                                            AppLog.d(
                                                TAG,
                                                "Rotation: video continues at " +
                                                    "${position / 1000}ms (not from the start)"
                                            )
                                        }
                                    } else {
                                        0L
                                    }
                                }
                                if (video.start(
                                        image.uri, currentScaleMode, resumeUs
                                    )
                                ) {
                                    lastDisplayedId = image.id
                                    // The fade is started by the renderer once the
                                    // video's first frame is on screen. On a
                                    // rotation redraw it is suppressed entirely
                                    // (the 200ms black overlay would stack on the
                                    // system rotation animation), and after a
                                    // power-save release it is suppressed too.
                                    suppressFadeUntilFirstFrame =
                                        orientationRedraw || resumedFromPowerSave
                                    fadePendingForFirstFrame =
                                        !orientationRedraw && !resumedFromPowerSave
                                } else {
                                    lastDisplayedId = 0L
                                }
                                return@launch
                            }
                            MediaTypes.GIF -> {
                                clearCurrentBitmap()
                                // 从视频切到 GIF：**视频会话必须一起停**。
                                // 以前这里只置 markInactive() 标志，解码线程和
                                // AudioTrack 都还在跑 —— 用户听到的就是"切走了声音
                                // 还在响、过一会儿才停"（而且视频还在白耗电）。
                                // stopVideo() 是非阻塞的，内部会 audio.stop()
                                //（24ms 淡出 + pause + flush，不会听到上一段的尾巴）。
                                video.cancelHealthMonitor()
                                r.stopVideo()
                                video.markInactive()
                                mainHandler.post { gif.play(image.uri, currentScaleMode, image.id) }
                                gif.startHealthMonitor(image.id, image.uri)
                                lastDisplayedId = image.id
                                if (!orientationRedraw && !resumedFromPowerSave) maybeFade()
                                return@launch
                            }
                            else -> {
                                video.markInactive()
                                // A rotation redraw usually arrives right after
                                // the system rotated the DISPLAY - MIUI runs its
                                // portrait-only wallpaper picker rotated when the
                                // tablet is landscape, and the wallpaper surface
                                // follows it. That is exactly the moment the user
                                // is watching, and re-decoding a display-sized
                                // photo there costs 150-500ms plus a fresh
                                // 39MB upload (report: 横屏设置动态壁纸卡顿、
                                // 竖屏不卡). When the bitmap that was decoded for
                                // the old orientation already covers the new
                                // screen there is nothing to decode - just
                                // re-apply the quad/90° decision.
                                val shownBmp = currentBitmap
                                val sw = cachedScreenW.toInt()
                                val sh = cachedScreenH.toInt()
                                if (orientationRedraw && image.id == lastDisplayedId &&
                                    shownBmp != null && !shownBmp.isRecycled &&
                                    sw > 0 && sh > 0 &&
                                    bitmapLoader.bitmapFillsScreen(shownBmp, sw, sh)
                                ) {
                                    val newRotate =
                                        com.wallpaperswitcher.engine.BitmapUtils
                                            .fillRotationFor(
                                                shownBmp, sw, sh,
                                                autoRotateMismatch, autoRotateClockwise
                                            )
                                    AppLog.d(
                                        TAG,
                                        "Rotation: re-presenting ${shownBmp.width}x${shownBmp.height} " +
                                            "(big enough for ${sw}x$sh, no re-decode)"
                                    )
                                    r.refreshImageQuad(newRotate)
                                    lastDisplayedId = image.id
                                    return@launch
                                }
                                if (orientationRedraw) {
                                    // Why the fast path above did not apply - the
                                    // guards are silent otherwise, and "it still
                                    // re-decoded" is otherwise undiagnosable from a
                                    // user log.
                                    val bmpOk = shownBmp != null && !shownBmp.isRecycled
                                    AppLog.d(
                                        TAG,
                                        "Rotation: re-decoding " +
                                            "${shownBmp?.width}x${shownBmp?.height} for ${sw}x$sh " +
                                            "(idMatch=${image.id == lastDisplayedId} " +
                                            "bmpOk=$bmpOk " +
                                            "fills=${if (shownBmp != null && bmpOk) bitmapLoader.bitmapFillsScreen(shownBmp, sw, sh) else false})"
                                    )
                                }
                                // 先静音再解码（同上：不能等新图解码完才停旧视频的声音）。
                                r.silenceVideoAudioForSwitch()
                                AppLog.d(TAG, "drawCurrentImage loading bitmap: ${LogText.short(image.uri)}")
                                // Decode against the actual wallpaper Surface
                                // size: on tablets the display metrics can lag
                                // behind the recreated surface right after a
                                // rotation, which would otherwise re-decode for
                                // the previous orientation.
                                val bitmap = bitmapLoader.loadBitmapWithTimeout(
                                    image.uri,
                                    screenW = cachedScreenW.toInt().takeIf { it > 0 },
                                    screenH = cachedScreenH.toInt().takeIf { it > 0 },
                                    media = image
                                )
                                if (bitmap?.bitmap != null) {
                                    val bmp = bitmap.bitmap
                                    AppLog.d(TAG, "drawCurrentImage bitmap loaded: ${bmp.width}x${bmp.height}")
                                    val old = currentBitmap
                                    currentBitmap = bmp
                                    if (old != null && old !== bmp && !old.isRecycled) {
                                        old.recycle()
                                    }
                                    r.stopVideoAndRender(bmp, currentScaleMode, bitmap.rotateCw)
                                    lastDisplayedId = image.id
                                    if (!orientationRedraw && !resumedFromPowerSave) maybeFade()
                                    return@launch
                                } else {
                                    AppLog.e(TAG, "drawCurrentImage failed to load bitmap: ${LogText.short(image.uri)}")
                                    lastDisplayedId = 0L
                                    // Self-heal for media that an older build
                                    // stored as IMAGE while the file is really
                                    // a video/GIF (SAF hands back
                                    // extension-less display names on
                                    // non-Xiaomi devices - the "video shows
                                    // black" bug). Repair the row once and
                                    // redraw, so existing libraries fix
                                    // themselves without re-adding the file.
                                    if (recovery.repairMisTypedMedia(image)) {
                                        mainHandler.postDelayed({ drawCurrentImage() }, 250L)
                                    }
                                }
                            }
                        }
                    }
                    video.markInactive()
                    r.showImage(bitmapLoader.getDefaultBitmap(), currentScaleMode)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    AppLog.e(TAG, "drawCurrentImage error", t)
                } finally {
                    redrawInProgress.set(false)
                }
            }
        }

        /**
         * Sync the clarity-enhancement setting into the renderer. Called before
         * every switch/redraw so the user's choice applies to the next media.
         */
        private suspend fun applyClarityMode() {
            // 键缺失/读失败都按"关"处理，与 ClarityMode.normalize(null) 和设置页
            // collect 路径一致："auto" 是历史开启值，不能当回退默认（否则读失败时
            // 这条兜底路径会把清晰度增强悄悄打开）。
            val mode = try {
                db.settingsDao().getString(SettingsKeys.CLARITY_MODE, ClarityMode.OFF)
            } catch (_: Exception) {
                ClarityMode.OFF
            }
            renderer?.sharpnessScale = if (isPreview) 0f else ClarityMode.sharpnessScale(mode)
            renderer?.setQualityBoost(!isPreview && ClarityMode.boostsQuality(mode))
            renderer?.setEnhanceMode(if (isPreview) EnhanceMode.BUILT_IN else currentEnhanceMode())
        }

        /**
         * Sync the image-blur setting into the renderer. Called before every
         * switch/redraw, next to [applyClarityMode].
         *
         * 只影响图片壁纸（视频这一档用户还没要）；预览引擎一律不模糊 ——
         * 和清晰度增强同一个理由：预览帧由系统选择器合成，多花的采样只会拖慢它。
         */
        private suspend fun applyBlurMode() {
            val dao = db.settingsDao()
            val enabled = try {
                dao.getBool(SettingsKeys.BLUR_ENABLED, false)
            } catch (_: Exception) {
                false
            }
            val strength = try {
                dao.getLong(
                    SettingsKeys.BLUR_STRENGTH,
                    SettingsKeys.BLUR_STRENGTH_DEFAULT.toLong(),
                ).toInt()
            } catch (_: Exception) {
                SettingsKeys.BLUR_STRENGTH_DEFAULT
            }
            val active = enabled && !isPreview
            renderer?.applyBlur(if (active) BlurTuning.radiusPx(strength) else 0f)
        }

        /**
         * 当前超分算法：`enhance_algo`；键还没写入时回退到 4.9.154 的两个旧开关
         * （迁移在 App 启动时执行，这里只是保证迁移前重建的引擎也走对算法）。
         */
        private suspend fun currentEnhanceMode(): Int = try {
            val dao = db.settingsDao()
            val stored = dao.getString(SettingsKeys.ENHANCE_ALGO, "")
            if (stored.isNotBlank()) {
                EnhanceMode.fromKey(stored)
            } else {
                EnhanceMode.fromKey(
                    EnhanceMode.legacyKey(
                        fsr1 = dao.getBool(SettingsKeys.LEGACY_FSR1_ENHANCE_ENABLED, false),
                        anime4k = dao.getBool(SettingsKeys.LEGACY_ANIME4K_ENHANCE_ENABLED, false),
                    )
                )
            }
        } catch (_: Exception) {
            EnhanceMode.FSR1
        }

        /**
         * Sync the 静态图微动效 setting into the renderer. Called before every
         * switch/redraw (next to [applyClarityMode]) so the engine never depends
         * on a settings push having reached it.
         */
        private suspend fun applyKenBurnsMode() {
            val enabled = try {
                db.settingsDao().getBool(SettingsKeys.KEN_BURNS_ENABLED, false)
            } catch (_: Exception) {
                false
            }
            renderer?.setKenBurnsEnabled(enabled)
        }

        /**
         * Play the 过渡动画 after a switch, when the setting is enabled and the
         * wallpaper is actually visible (skip it while covered or the screen is
         * off - nobody can see it then).
         *
         * Manual triggers (悬浮按钮 / 双击 / 「立即切换壁纸」) play it too: the user
         * asked for the transition to apply to EVERY switch, including a rapid
         * double-tap run: the transitions used to be skipped within 700ms of the
         * previous switch, which is exactly when the user double-taps again, so
         * the animation "disappeared". A transition that is already running is
         * simply restarted by the next switch (see WallpaperRenderer).
         */
        private suspend fun maybeFade() {
            if (renderer?.powerSaveMode == true) return
            if (renderer?.isSurfaceReady() != true) return
            val enabled = try {
                db.settingsDao().getBool(SettingsKeys.SWITCH_FADE_ENABLED, true)
            } catch (_: Exception) {
                true
            }
            if (enabled) {
                // 过渡动画 setting (fade / slide / zoom / none). Read here so a
                // change applies from the very next switch, no restart needed.
                val transition = try {
                    db.settingsDao().getString(
                        SettingsKeys.SWITCH_TRANSITION,
                        SettingsKeys.SWITCH_TRANSITION_DEFAULT
                    )
                } catch (_: Exception) {
                    SettingsKeys.SWITCH_TRANSITION_DEFAULT
                }
                AppLog.d(TAG, "Transition requested: $transition")
                renderer?.requestTransition(transition)
            }
        }

        // GIF 失败/成功的记账见 [MediaFailureRecovery].



        private fun getMetrics(): android.util.DisplayMetrics {
            return com.wallpaperswitcher.engine.BitmapUtils.getScreenMetrics(applicationContext)
        }
    }
}
