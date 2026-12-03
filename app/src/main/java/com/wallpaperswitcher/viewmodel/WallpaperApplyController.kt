package com.wallpaperswitcher.viewmodel

import android.app.Application
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.AppDatabase
import com.wallpaperswitcher.data.SettingsKeys
import com.wallpaperswitcher.data.WallpaperImage
import com.wallpaperswitcher.data.getBool
import com.wallpaperswitcher.data.getLong
import com.wallpaperswitcher.data.setLong
import com.wallpaperswitcher.engine.LiveWallpaperPermission
import com.wallpaperswitcher.engine.MediaTypes
import com.wallpaperswitcher.engine.WallpaperApplier
import com.wallpaperswitcher.engine.WallpaperTarget
import com.wallpaperswitcher.service.StaticApplyOutcome
import com.wallpaperswitcher.service.WallpaperSwitchService
import com.wallpaperswitcher.util.AppLog
import com.wallpaperswitcher.wallpaper.LiveWallpaperService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「把某张媒体设为壁纸」的两条流程，从 `WallpaperViewModel` 拆分出来：
 *
 * - [applyToScreen]：按分组 应用位置 写入桌面/锁屏（动态壁纸引擎在跑时桌面走引擎）；
 * - [applyAsLive]：总是弹出系统动态壁纸确认页，让用户显式确认。
 *
 * 逻辑逐字搬移，只把 app、数据库、协程 scope、本地化与 toast/hint 输出改为构造参数。
 */
internal class WallpaperApplyController(
    private val app: Application,
    private val db: AppDatabase,
    private val scope: CoroutineScope,
    /** 本地化（跟随 App 内语言，见 WallpaperViewModel.str）。 */
    private val localize: (Int, List<Any>) -> String,
    private val onToast: suspend (String) -> Unit,
    private val onHint: suspend (String) -> Unit,
    /** 系统动态壁纸选择页被 ROM 拦截（MIUI/HyperOS 动态壁纸服务关闭）。 */
    private val onPickerBlocked: () -> Unit,
    private val launchPicker: () -> Boolean,
) {

    private val tag = "WallpaperApply"

    /**
     * 同一时刻只允许一次「设为壁纸」在途。
     *
     * 连点（或返回后重进再点）会让两次 apply 交错：MANUAL_PICK_HOLD_UNTIL、分组游标、
     * LAST_IMAGE_ID 被重写两遍，动态壁纸那条路还会连续拉起两次系统选择页，用户看到
     * 的是"点了两下，壁纸不是最后点的那张"。首个任务没结束前直接忽略后续点击。
     */
    private var applyJob: Job? = null

    private fun launchApply(block: suspend CoroutineScope.() -> Unit) {
        if (applyJob?.isActive == true) {
            AppLog.d(tag, "apply ignored: a wallpaper pick is already in flight")
            return
        }
        applyJob = scope.launch { block() }
    }

    /**
     * 把"用户手动设为桌面的这张"记进**它所属分组**的游标。
     *
     * 顺序模式（`GroupPick.pick`）取的是 `group_schedule.lastMediaId` 之后的第一张，
     * 而手动设置只写了全局 `LAST_IMAGE_ID`。两者不一起更新，"设为桌面"这张就
     * 不算数 —— 顺序会接着该分组上一次的旧游标走（用户反馈「应该从设置的这张图片
     * 开始顺序切换」）。写在这里而不是只写全局游标，是因为分组游标才是顺序模式的
     * 真源；`lastMediaId == image.id` 正好表示"下一张从这张之后开始"。
     */
    private suspend fun noteManualPickInGroupCursor(db: AppDatabase, image: WallpaperImage) {
        if (image.groupId <= 0L) return
        try {
            val scheduleDao = db.groupScheduleDao()
            val slot = WallpaperTarget.SLOT_HOME
            // 旧值先读出来给动态壁纸那条路做取消回滚（见
            // LiveWallpaperService.notePreviewPickGroupCursor）。
            val previous = try {
                scheduleDao.get(image.groupId, slot)?.lastMediaId ?: 0L
            } catch (_: Throwable) {
                0L
            }
            scheduleDao.ensureRow(image.groupId, slot)
            scheduleDao.updateLastMedia(
                image.groupId,
                slot,
                image.id,
                System.currentTimeMillis(),
            )
            LiveWallpaperService.notePreviewPickGroupCursor(image.groupId, previous)
            AppLog.d(
                tag,
                "manual pick recorded in group cursor: group=${image.groupId} media=${image.id}",
            )
        } catch (t: Throwable) {
            // 记游标失败不该让"设为桌面"整体失败：壁纸已经设上了。
            AppLog.w(tag, "group cursor note failed: ${t.javaClass.simpleName}")
        }
    }

    private suspend fun toast(id: Int, vararg args: Any) =
        onToast(localize(id, args.toList()))

    private suspend fun hint(id: Int, vararg args: Any) =
        onHint(localize(id, args.toList()))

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
    fun applyToScreen(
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
    ) {
        launchApply {
            try {
                val group = db.wallpaperGroupDao().getGroupById(image.groupId)
                // A DISABLED group is not part of the rotation: its media must
                // not be settable from the group screen either (user report:
                // 「当分组图片未启用时，里面的图片仍能设置为壁纸」). The engine, the
                // static applier and both timers only ever pick from ENABLED
                // groups, so applying this media produced a wallpaper the next
                // redraw/switch replaced again.
                if (group != null && !group.isEnabled) {
                    AppLog.d(
                        tag,
                        "setImageAsWallpaper ignored: group ${group.id} is disabled"
                    )
                    toast(R.string.toast_group_disabled)
                    onResult?.invoke(false)
                    return@launchApply
                }
                val target = when (forceSlot) {
                    // 调用方明确指定了屏（大图浏览的「设为桌面/锁屏」、回滚页的
                    // 「推回当前屏」）：就写那一块，**即使分组是 LOCK-only/BOTH**。
                    // 以前只对 LOCK 做了强制，传 HOME 会回落到分组自己的 target ——
                    // 于是 LOCK-only 分组里点「设为桌面」实际上写的是锁屏。
                    WallpaperTarget.SLOT_LOCK -> WallpaperTarget.LOCK
                    WallpaperTarget.SLOT_HOME -> WallpaperTarget.HOME
                    else -> WallpaperTarget.fromName(group?.target)
                }
                AppLog.d(
                    tag,
                    "setImageAsWallpaper: id=${image.id} type=${image.mediaType} target=${target.nameValue}"
                )
                // The user explicitly picked this media: restart that screen's
                // schedule so the pick stays for at least one full interval, and
                // (home only) keep the timer off it while the system dialog is
                // open. The lock timer must keep running - it is only re-anchored.
                val now = System.currentTimeMillis()
                if (target.includesHome) {
                    db.settingsDao().setLong(SettingsKeys.TIMER_LAST_SWITCH_WALL_MS, now)
                    db.settingsDao().setLong(
                        SettingsKeys.MANUAL_PICK_HOLD_UNTIL,
                        now + WallpaperViewModel.MANUAL_PICK_HOLD_MS
                    )
                }
                if (target.includesLock) {
                    db.settingsDao().setLong(SettingsKeys.LOCK_TIMER_LAST_SWITCH_WALL_MS, now)
                }
                val motion = MediaTypes.isMotion(image.mediaType)
                val engineRunning = LiveWallpaperService.engineRunning
                // The engine flag can be stale (its process was killed in the
                // background, or a preview engine just tore down) while the live
                // wallpaper is still the home wallpaper. Treat that as ithe
                // engine owns the home screeni - writing a static image there
                // would replace the live wallpaper the user just set up.
                // Binder round-trip to WallpaperManagerService: keep it off the
                // main thread (this runs while the user's tap is being handled).
                val homeIsLive = withContext(Dispatchers.IO) {
                    LiveWallpaperService.isHomeLiveWallpaper(app)
                }

                // A motion wallpaper can only animate through the live engine.
                if (motion && target.includesHome && !engineRunning && !homeIsLive) {
                    // The ROM may refuse to show the picker at all (MIUI/HyperOS
                    // 动态壁纸服务): then the dialog is the only useful answer -
                    // emitting the "choose this app" hint on top of a picker that
                    // never appears would be noise.
                    if (!liveWallpaperPickerBlocked()) {
                        if (launchPicker()) {
                            hint(R.string.hint_motion_needs_engine)
                        } else {
                            toast(R.string.toast_picker_unavailable)
                        }
                    }
                    onResult?.invoke(false)
                    return@launchApply
                }

                var applied = false
                // "Busy" (a timed apply held the static guard for the whole wait
                // window) must not be reported as "the file could not be read".
                var busy = false
                fun note(outcome: StaticApplyOutcome) {
                    when (outcome) {
                        StaticApplyOutcome.APPLIED -> applied = true
                        StaticApplyOutcome.BUSY -> busy = true
                        StaticApplyOutcome.FAILED -> Unit
                    }
                }
                if (target.includesHome) {
                    if (engineRunning || homeIsLive) {
                        // Keep LAST_IMAGE_ID in sync so the engine continues
                        // from this media after a restart (and so the engine
                        // picks it up when its process is restarted). This is
                        // deliberate even when no engine accepts the push right
                        // now: the cursor is the PICK, and the next engine start
                        // renders it (see pushConfirmedPickToEngine).
                        db.settingsDao().setLong(SettingsKeys.LAST_IMAGE_ID, image.id)
                        // 顺序模式读的是**分组游标**（`group_schedule.lastMediaId`），
                        // 不是 LAST_IMAGE_ID。不把它一起写掉，用户在大图浏览里
                        // "设为桌面"的那张就不算数：顺序会接着该分组上一次的旧游标
                        // 往下走，看起来就是"没从设置的这张开始"（用户反馈）。
                        noteManualPickInGroupCursor(db, image)
                        // A fire-and-forget broadcast used to be sent here and the
                        // result thrown away, so a stale `engineRunning`/`homeIsLive`
                        // (engine killed between the read and the send) reported
                        // "已设为壁纸" while nothing changed. Ask the engine directly
                        // and only claim success when one really accepted it.
                        applied = LiveWallpaperService.pushConfirmedPickToEngine(image.id)
                        if (!applied) {
                            AppLog.w(
                                tag,
                                "No live engine accepted the home pick; cursor kept for the next start"
                            )
                        }
                    } else {
                        note(WallpaperSwitchService.applyStaticWallpaper(
                            app,
                            image.id,
                            android.app.WallpaperManager.FLAG_SYSTEM
                        ))
                        // 静态路径同样要把这张记进分组游标，否则（引擎没在跑时）
                        // 顺序模式又会接着旧游标走。
                        noteManualPickInGroupCursor(db, image)
                    }
                }
                if (target.includesLock) {
                    // 锁屏独立定时开着时锁屏是静态图：视频/GIF 会被冻结成首帧，
                    // 跳过并提示（和之前一样）。关着时锁屏跟随动态壁纸，视频由
                    // 动态壁纸在锁屏播放 —— 不写静态锁屏图，也不再提示"锁屏不支持"。
                    val lockTimerEnabled = try {
                        db.settingsDao().getBool(SettingsKeys.LOCK_TIMER_ENABLED, false)
                    } catch (_: Exception) {
                        true
                    }
                    when {
                        motion && !lockTimerEnabled -> {
                            AppLog.d(
                                tag,
                                "setImageAsWallpaper: lock follows the live wallpaper; " +
                                    "motion media is not skipped for the lock screen"
                            )
                            // 清掉可能存在的独立锁屏图，让动态壁纸（视频）透到锁屏。
                            try {
                                WallpaperSwitchService.enforceSlotsAfterLiveApply(app)
                            } catch (_: Exception) {
                            }
                            // 锁屏跟随动态壁纸，这次点击在锁屏侧没有可写的静态图：
                            // 对"仅锁屏"分组按已处理对待，避免误报"无法读取"。
                            if (!target.includesHome) applied = true
                        }
                        motion -> {
                            AppLog.d(
                                tag,
                                "setImageAsWallpaper: skipping motion media for the lock screen"
                            )
                            toast(R.string.toast_lock_no_motion)
                        }
                        else -> note(WallpaperSwitchService.applyStaticWallpaper(
                            app,
                            image.id,
                            android.app.WallpaperManager.FLAG_LOCK
                        ))
                    }
                }

                if (!applied) {
                    // "This device forbids wallpaper writes" must not be reported
                    // as "the file cannot be read": the applier refuses on the
                    // same two capability flags, so ask it here instead of
                    // guessing. Binder round-trips stay off the main thread (same
                    // reason as the isHomeLiveWallpaper call above).
                    val blocked = if (busy) {
                        null
                    } else {
                        withContext(Dispatchers.IO) { WallpaperApplier.staticWriteBlocked(app) }
                    }
                    AppLog.w(
                        tag,
                        "setImageAsWallpaper failed: busy=$busy blocked=${blocked ?: "none"}"
                    )
                    toast(
                        when {
                            busy -> R.string.toast_wallpaper_busy
                            blocked != null -> R.string.toast_wallpaper_restricted
                            else -> R.string.toast_wallpaper_unreadable
                        }
                    )
                    onResult?.invoke(false)
                    return@launchApply
                }
                toast(R.string.toast_wallpaper_set, localize(target.labelRes, emptyList()))
                onResult?.invoke(true)
            } catch (e: Exception) {
                AppLog.e(tag, "setImageAsWallpaper failed", e)
                toast(R.string.toast_set_failed, e.message.orEmpty())
                onResult?.invoke(false)
            }
        }
    }

    /**
     * Live wallpaper flow: the media becomes the displayed item and the SYSTEM
     * live-wallpaper preview/confirmation screen is ALWAYS shown (even when our
     * engine is already running) so the user explicitly confirms the change.
     */
    fun applyAsLive(image: WallpaperImage) {
        launchApply {
            try {
                val group = db.wallpaperGroupDao().getGroupById(image.groupId)
                // Same rule as applyToScreen: a disabled group's media is
                // not settable (see the comment there). Checked BEFORE the HOME
                // cursor is moved / the picker is launched, so a disabled pick
                // cannot reach the engine or leave a pending preview pick behind.
                if (group != null && !group.isEnabled) {
                    AppLog.d(
                        tag,
                        "setAsLiveWallpaper ignored: group ${group.id} is disabled"
                    )
                    toast(R.string.toast_group_disabled)
                    return@launchApply
                }
                // ROM-level gate, checked before ANY state is moved: HyperOS/
                // MIUI refuses to draw the system picker unless this app is
                // allowed the 「动态壁纸服务」 app-op, and the refusal is
                // invisible here (startActivity succeeds; the screen finishes
                // itself ~20ms later). Aborting up front keeps the cursor and
                // the manual-pick memo untouched, and the dialog tells the user
                // where the switch is.
                if (liveWallpaperPickerBlocked()) return@launchApply
                val target = WallpaperTarget.fromName(group?.target)
                AppLog.d(
                    tag,
                    "setAsLiveWallpaper: id=${image.id} target=${target.nameValue}"
                )
                // Only a home-capable pick may move the HOME cursor: pointing it
                // at a lock-only media made the engine pick a different ("home")
                // image anyway, and it moved the cursor the lock enforcement
                // used to read (see MANUAL_PICK_MEDIA_ID).
                if (target.includesHome) {
                    // Remember the cursor BEFORE moving it: the picker's preview
                    // engine renders LAST_IMAGE_ID, and if the user cancels the
                    // system screen the engine must not apply the previewed media
                    // (see LiveWallpaperService.restoreHomeCursorAfterCancelledPick).
                    val previousHomeId = db.settingsDao().getLong(SettingsKeys.LAST_IMAGE_ID, 0L)
                    db.settingsDao().setLong(SettingsKeys.LAST_IMAGE_ID, image.id)
                    // 动态壁纸这条路也要写**分组游标**：顺序模式取的是
                    // `group_schedule.lastMediaId`，只写全局游标的话，
                    // 「设为动态壁纸」这张不算数 —— 顺序会接着该分组上一次的旧游标
                    // 走，而不是从这张的下一张开始（用户反馈）。
                    noteManualPickInGroupCursor(db, image)
                    LiveWallpaperService.notePreviewPick(previousHomeId, image.id)
                }
                if (target.includesLock) {
                    // Remember exactly what the user picked: the enforcement
                    // runs after the system dialog closes, and by then the home
                    // timer may already have advanced LAST_IMAGE_ID.
                    val pickedAt = System.currentTimeMillis()
                    db.settingsDao().setLong(SettingsKeys.MANUAL_PICK_MEDIA_ID, image.id)
                    db.settingsDao().setLong(SettingsKeys.MANUAL_PICK_AT, pickedAt)
                }
                // Keep the engine preview (and the wallpaper it applies) on
                // THIS media while the system dialog is open, and restart the
                // schedule(s) the pick belongs to so it survives at least one
                // interval. The HOME anchor/hold only apply to home-capable
                // groups: a lock-only pick must not postpone the desktop timer
                // (same rule as applyToScreen).
                val now = System.currentTimeMillis()
                if (target.includesHome) {
                    db.settingsDao().setLong(SettingsKeys.TIMER_LAST_SWITCH_WALL_MS, now)
                    db.settingsDao().setLong(
                        SettingsKeys.MANUAL_PICK_HOLD_UNTIL,
                        now + WallpaperViewModel.MANUAL_PICK_HOLD_MS
                    )
                }
                if (target.includesLock) {
                    db.settingsDao().setLong(SettingsKeys.LOCK_TIMER_LAST_SWITCH_WALL_MS, now)
                }
                // Deliberately NO engine switch here.
                //
                // This used to push the picked media to the engine so the system
                // dialog's preview showed it - but that also meant the wallpaper
                // was already changed behind the dialog, so even CANCELLING the
                // system screen left the picked image applied (user report:
                // 「点击图片弹出系统动态壁纸界面，就设置了动态壁纸」).
                //
                // Clicking a picture now only opens the system live-wallpaper
                // screen. Confirming it re-applies our engine, which renders
                // LAST_IMAGE_ID (set above) and re-asserts the group's 应用位置
                // via enforceSlotsAfterLiveApply; cancelling changes nothing on
                // screen. A lock-only pick never touched the engine anyway.
                // Total failure (no activity handles either intent) used to be
                // swallowed: the tap then looked broken. Say so instead.
                if (!launchPicker()) {
                    toast(R.string.toast_picker_unavailable)
                    return@launchApply
                }
                // Every group can be set as a live wallpaper. Which screen then
                // shows which media is decided by the group's 应用位置 (see
                // enforceSlotsAfterLiveApply): lock-targeted groups get this
                // media on the lock screen, home/both groups keep the home
                // engine running on their own media.
                // Long hint: the system picker opens on top of the app right
                // away, so this has to survive several seconds (see HintOverlay).
                when {
                    // The system dialog fills the slot(s) it is told to, and
                    // on top of that this app re-asserts the group's 应用位置
                    // (see enforceSlotsAfterLiveApply), so the hint tells the
                    // user exactly which option matches their group.
                    target.includesHome && target.includesLock ->
                        hint(R.string.hint_pick_both)
                    target.includesHome ->
                        hint(R.string.hint_pick_home)
                    else ->
                        // Lock-only group: the system dialog has no ilock
                        // screeni option for live wallpapers, and this app
                        // re-asserts the group's 应用位置 afterwards (see
                        // enforceSlotsAfterLiveApply), so any confirm in the
                        // dialog ends up with this group's image on the lock
                        // screen. The hint therefore only tells the user to
                        // confirm, not which option to pick.
                        hint(R.string.hint_pick_lock)
                }
            } catch (e: Exception) {
                AppLog.e(tag, "setAsLiveWallpaper failed", e)
                toast(R.string.toast_set_failed, e.message.orEmpty())
            }
        }
    }

    /**
     * `true` when the system live-wallpaper picker is known to refuse this app
     * (MIUI/HyperOS 「动态壁纸服务」 off): the caller must abort without
     * touching any cursor, and the UI shows the "turn the switch on" dialog.
     */
    private fun liveWallpaperPickerBlocked(): Boolean {
        if (LiveWallpaperPermission.isSystemPickerAllowed(app)) {
            return false
        }
        AppLog.w(
            tag,
            "System live-wallpaper picker blocked: the MIUI 动态壁纸服务 permission is off"
        )
        onPickerBlocked()
        return true
    }
}
