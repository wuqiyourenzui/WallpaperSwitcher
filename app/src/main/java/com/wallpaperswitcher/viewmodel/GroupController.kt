package com.wallpaperswitcher.viewmodel

import android.app.Application
import com.wallpaperswitcher.data.AppDatabase
import com.wallpaperswitcher.data.SettingsKeys
import com.wallpaperswitcher.data.WallpaperGroup
import com.wallpaperswitcher.engine.WallpaperTarget
import com.wallpaperswitcher.data.getLong
import com.wallpaperswitcher.data.setLong
import com.wallpaperswitcher.service.WallpaperSwitchService
import com.wallpaperswitcher.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 分组的增删改与调度参数（应用位置/独立间隔/时段/星期/素材类型），
 * 从 `WallpaperViewModel` 拆分出来：逻辑逐字搬移，只把 app、数据库、
 * 选中状态回调、写失败守卫与 toast 输出改为构造参数。
 *
 * Every write here ends with a [WallpaperSwitchService.poke] so the timer
 * loops re-evaluate which groups may feed each screen immediately instead of
 * after the next idle poll.
 */
internal class GroupController(
    private val app: Application,
    private val db: AppDatabase,
    private val storage: StorageController,
    private val scope: CoroutineScope,
    /** 当前选中的分组（删除后要清空详情页）。 */
    private val selectedGroupId: () -> Long?,
    private val onSelectGroup: (Long?) -> Unit,
    /** ViewModel 的统一写失败守卫（见 guardedWrite）。 */
    private val guard: (String, suspend () -> Unit) -> Unit,
    /** 新建分组失败的 toast（文案由 ViewModel 本地化）。 */
    private val onCreateFailed: suspend (String) -> Unit,
    /**
     * 候选集合变了（启停分组 / 改应用位置 / 改时段 / 删组）：首页「下一张」
     * 预览要**立刻**重算。
     *
     * 以前预览只靠首页那个 5 秒轮询，用户开关一个分组后要盯着看几秒才更新，
     * 而这段时间里"预览说 A、实际切到 B"的窗口是敞开的。
     */
    private val onScheduleChanged: () -> Unit = {},
) {

    private val tag = "GroupController"

    /**
     * 分组/调度参数变了：先唤醒定时循环（它自己会重估该切哪个分组），
     * 再让首页预览立刻重算一次 —— 两件事必须一起做，否则预览会短暂停留在
     * 旧候选池上（用户看到的"预览图和实际下一张不符"）。
     */
    private fun pokeAndRefreshPreview() {
        WallpaperSwitchService.poke(app)
        onScheduleChanged()
    }

    fun createGroupAndOpen(name: String, onCreated: (Long) -> Unit) {
        scope.launch {
            try {
                // 名字裁剪 + 长度上限：调用方虽然会 trim，但长度没限制
                // （粘贴一长串会撑爆分组列表）。
                val clean = name.trim().take(60)
                if (clean.isEmpty()) {
                    onCreateFailed("empty")
                    return@launch
                }
                // **同名复用**：以前直接 insert，重复点「新建分组」或与已有分组
                // 同名时会生成两个一模一样的名字 —— 分组列表分不清、按名字查找
                // 的在线源也会写错组。现在直接返回已有分组的 id。
                val existing = db.wallpaperGroupDao().getGroupByName(clean)
                if (existing != null) {
                    onCreated(existing.id)
                    return@launch
                }
                val id = db.wallpaperGroupDao().insert(WallpaperGroup(name = clean))
                onCreated(id)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLog.e(tag, "创建分组失败", e)
                onCreateFailed(e.message.orEmpty())
            }
        }
    }

    fun updateGroup(group: WallpaperGroup) {
        guard("更新分组失败") { db.wallpaperGroupDao().update(group) }
    }

    fun deleteGroup(group: WallpaperGroup) {
        guard("删除分组失败") {
            val uris = try {
                db.wallpaperImageDao().getUrisByGroup(group.id)
            } catch (_: Throwable) {
                emptyList()
            }
            db.wallpaperGroupDao().delete(group)
            storage.deleteOwnedFiles(uris)
                // The group's media left the enabled set: drop the SHUFFLE deck's
                // cached id list (see MediaPick.enabledIdsFor).
                com.wallpaperswitcher.engine.MediaPick.invalidateEnabledIds()
            // Reuse selectGroup(null) so the loaded list + count are cleared
            // too; otherwise the UI could briefly show the deleted group's
            // residual list.
            if (selectedGroupId() == group.id) onSelectGroup(null)
            clearCursorsOfDeletedMedia()
        }
    }

    /**
     * Delete several groups at once (home screen multi-select).
     *
     * Each group's media ROWS go with it (the Room relation cascades) - the files
     * on the phone are untouched, exactly like the single-group delete.
     */
    fun deleteGroups(ids: Set<Long>) {
        if (ids.isEmpty()) return
        guard("删除分组失败") {
                com.wallpaperswitcher.engine.MediaPick.invalidateEnabledIds()
            val uris = ArrayList<String>()
            ids.forEach { id ->
                db.wallpaperGroupDao().getGroupById(id)?.let { group ->
                    try {
                        uris.addAll(db.wallpaperImageDao().getUrisByGroup(id))
                    } catch (_: Throwable) {
                    }
                    db.wallpaperGroupDao().delete(group)
                }
            }
            storage.deleteOwnedFiles(uris)
            // The detail screen must not keep showing a group that is now gone.
            if (selectedGroupId()?.let { it in ids } == true) onSelectGroup(null)
            clearCursorsOfDeletedMedia()
        }
    }

    /**
     * Enable/disable several groups at once (home screen multi-select).
     *
     * One [WallpaperSwitchService.poke] at the end instead of one per group: the
     * timer loops only need to re-evaluate which groups may feed each screen, and
     * poking N times would restart those loops N times.
     */
    fun setGroupsEnabled(ids: Set<Long>, enabled: Boolean) {
        if (ids.isEmpty()) return
        guard("批量切换分组失败") {
                com.wallpaperswitcher.engine.MediaPick.invalidateEnabledIds()
            var changed = false
            ids.forEach { id ->
                val group = db.wallpaperGroupDao().getGroupById(id) ?: return@forEach
                if (group.isEnabled != enabled) {
                    db.wallpaperGroupDao().update(group.copy(isEnabled = enabled))
                    changed = true
                }
            }
            if (changed) pokeAndRefreshPreview()
        }
    }

    /**
     * Drop cursors / write memos that pointed at media of a group that was just
     * deleted: their rows are gone (CASCADE), so a stale id would make the engine
     * or the lock enforcement chase a media that no longer exists.
     */
    private suspend fun clearCursorsOfDeletedMedia() {
        val settingsDao = db.settingsDao()
        val imageDao = db.wallpaperImageDao()
        val lastId = settingsDao.getLong(SettingsKeys.LAST_IMAGE_ID)
        if (lastId > 0L && imageDao.getImageById(lastId) == null) {
            settingsDao.setLong(SettingsKeys.LAST_IMAGE_ID, 0L)
        }
        // Same for the lock screen's own cursor / write memo.
        val lastLockId = settingsDao.getLong(SettingsKeys.LAST_IMAGE_ID_LOCK)
        if (lastLockId > 0L && imageDao.getImageById(lastLockId) == null) {
            settingsDao.setLong(SettingsKeys.LAST_IMAGE_ID_LOCK, 0L)
        }
        val lastLockWrite = settingsDao.getLong(SettingsKeys.LAST_LOCK_WRITE_ID)
        if (lastLockWrite > 0L && imageDao.getImageById(lastLockWrite) == null) {
            settingsDao.setLong(SettingsKeys.LAST_LOCK_WRITE_ID, 0L)
        }
        val lastHomeWrite = settingsDao.getLong(SettingsKeys.LAST_HOME_WRITE_ID)
        if (lastHomeWrite > 0L && imageDao.getImageById(lastHomeWrite) == null) {
            settingsDao.setLong(SettingsKeys.LAST_HOME_WRITE_ID, 0L)
        }
        val manualPick = settingsDao.getLong(SettingsKeys.MANUAL_PICK_MEDIA_ID)
        if (manualPick > 0L && imageDao.getImageById(manualPick) == null) {
            settingsDao.setLong(SettingsKeys.MANUAL_PICK_MEDIA_ID, 0L)
        }
    }

    fun toggleGroupEnabled(groupId: Long, enabled: Boolean) {
        guard("切换分组失败") {
            val group = db.wallpaperGroupDao().getGroupById(groupId)
                ?: return@guard
            db.wallpaperGroupDao().update(group.copy(isEnabled = enabled))
            // A group that just became (in)active changes what each screen may
            // show: wake the timer loops so the change applies immediately
            // instead of after the lock loop's idle poll.
            pokeAndRefreshPreview()
        }
    }

    /**
     * Choose where this group's media may be shown: 桌面 / 锁屏 / 桌面和锁屏.
     * The home screen and the lock screen are switched independently, each from
     * the enabled groups that target it (Paperize-style dual screen).
     */
    fun setGroupTarget(groupId: Long, target: WallpaperTarget) {
        guard("设置应用位置失败") {
            db.wallpaperGroupDao().updateTarget(groupId, target.nameValue)
            AppLog.d(tag, "setGroupTarget: group=$groupId target=${target.nameValue}")
            pokeAndRefreshPreview()
        }
    }

    /**
     * 分组独立间隔: [intervalMs] = 0 means "follow the screen's global
     * interval" (the default). Anything else makes this group due on its own
     * rhythm (see GroupPacing) - the timer wakes for whichever group is due
     * first, and the switch then only shows THIS group's media.
     */
    fun setGroupInterval(groupId: Long, intervalMs: Long) {
        guard("设置分组间隔失败") {
            db.wallpaperGroupDao().updateInterval(groupId, intervalMs.coerceAtLeast(0L))
            AppLog.d(tag, "setGroupInterval: group=$groupId interval=${intervalMs}ms")
            pokeAndRefreshPreview()
        }
    }

    /**
     * 时间规则: the minutes-of-day window this group may be shown in
     * (-1 = 全天). Out-of-window groups are skipped by the scheduler instead of
     * being switched to.
     *
     * 时段和星期必须是**一次**读改写：以前对话框先调 setGroupActiveWindow 再调
     * setGroupActiveDays，两条协程各自「读整行 → 改自己的字段 → 写回」，后写的
     * 一次会用旧值把前一次覆盖掉。默认分组 activeDays = 0（每天）时每次保存都会
     * 同时触发这两条路，于是时段**有时候**设置不上（取决于两次读写谁先落库）。
     */
    fun setGroupActiveWindowAndDays(
        groupId: Long,
        fromMinute: Int,
        toMinute: Int,
        daysMask: Int,
    ) {
        guard("设置分组时段失败") {
            val group = db.wallpaperGroupDao().getGroupById(groupId)
                ?: return@guard
            val mask = daysMask and com.wallpaperswitcher.engine.GroupRules.ALL_DAYS
            db.wallpaperGroupDao().update(
                group.copy(
                    activeFromMinute = fromMinute.coerceIn(-1, 1439),
                    activeToMinute = toMinute.coerceIn(-1, 1439),
                    // 0 = 每天 (see GroupRules.dayAllowed).
                    activeDays = if (mask == com.wallpaperswitcher.engine.GroupRules.ALL_DAYS) {
                        0
                    } else {
                        mask
                    },
                )
            )
            AppLog.d(
                tag,
                "setGroupActiveWindowAndDays: group=$groupId $fromMinute..$toMinute days=$mask",
            )
            pokeAndRefreshPreview()
        }
    }

    /**
     * 分组素材类型: "" = 两者都切换, "IMAGE" = 仅图片, "MOTION" = 仅视频（含 GIF）.
     * 只影响这个分组的取图，桌面/锁屏各自的节奏与全局模式都不变。
     */
    /**
     * 分组排序：时间正/倒序（[GroupRules.SORT_OLDEST] / [GroupRules.SORT_NEWEST]）、
     * 视频在前 / 图片在前（[GroupRules.SORT_VIDEO_FIRST] / [GroupRules.SORT_IMAGE_FIRST]）。
     *
     * 影响**分组网格的排列顺序**（SQL ORDER BY，见 GroupRules.groupImagesOrder）；
     * 「顺序」模式的取图方向只跟随时间那一维（旧 → 新 / 新 → 旧）。
     */
    fun setGroupSortOrder(groupId: Long, sortOrder: String, onApplied: () -> Unit = {}) {
        guard("保存分组排序失败") {
            val group = db.wallpaperGroupDao().getGroupById(groupId)
                ?: return@guard
            val safe = com.wallpaperswitcher.engine.GroupRules.normalizeSort(sortOrder)
            db.wallpaperGroupDao().update(group.copy(sortOrder = safe))
            com.wallpaperswitcher.engine.MediaPick.invalidateEnabledIds()
            AppLog.d(tag, "setGroupSortOrder: group=$groupId sort=$safe")
            pokeAndRefreshPreview()
            // 落库之后再回调：调用方用它在同一个协程里重载网格，
            // 否则重载会先读到旧值（"要点两次"就是这么来的）。
            onApplied()
        }
    }

    fun setGroupMediaFilter(groupId: Long, filter: String) {
        guard("保存分组素材设置失败") {
            val group = db.wallpaperGroupDao().getGroupById(groupId)
                ?: return@guard
            val safe = when (filter) {
                com.wallpaperswitcher.engine.GroupRules.MEDIA_IMAGE,
                com.wallpaperswitcher.engine.GroupRules.MEDIA_VIDEO -> filter
                else -> ""
            }
            db.wallpaperGroupDao().update(group.copy(filterMode = safe))
            com.wallpaperswitcher.engine.MediaPick.invalidateEnabledIds()
            AppLog.d(tag, "setGroupMediaFilter: group=$groupId filter=$safe")
            pokeAndRefreshPreview()
        }
    }
}
