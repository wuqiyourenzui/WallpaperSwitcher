package com.wallpaperswitcher.wallpaper

import android.content.Context
import com.wallpaperswitcher.data.AppDatabase
import com.wallpaperswitcher.data.SettingsKeys
import com.wallpaperswitcher.data.SwitchMode
import com.wallpaperswitcher.data.getBool
import com.wallpaperswitcher.data.getLong
import com.wallpaperswitcher.data.getString
import com.wallpaperswitcher.data.setLong
import com.wallpaperswitcher.data.setString
import com.wallpaperswitcher.engine.GroupPick
import com.wallpaperswitcher.engine.GroupRules
import com.wallpaperswitcher.engine.MediaTypes
import com.wallpaperswitcher.engine.PickOptions
import com.wallpaperswitcher.engine.WallpaperTarget
import com.wallpaperswitcher.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 「预解码下一张」的决策与解码，从 `LiveWallpaperService` 拆分出来（第 23 轮解构）。
 *
 * 只做一件事：判断这次切换之后值不值得预取（可见 + 亮屏 + 非定时 + 连点），
 * 然后按"下一次切换会选中的那张"（同分组、同模式、同游标种子）解码并放进
 * [PrefetchCache]。缓存本身仍由引擎共享持有 —— 切换路径要 `take()`/`clear()`
 * 它，这里只负责填。
 */
internal class PrefetchController(
    private val context: Context,
    private val db: AppDatabase,
    private val scope: CoroutineScope,
    private val tag: String,
    private val cache: PrefetchCache,
    private val picker: MediaPicker,
    private val loader: MediaBitmapLoader,
    /** 手动触发（双击 / 悬浮按钮 / 立即切换）判定，见引擎的同名函数。 */
    private val isUserTapSource: (String) -> Boolean,
    private val host: Host,
) {

    internal interface Host {
        fun isVisible(): Boolean
        fun isInteractive(): Boolean
        fun lastDisplayedId(): Long
        fun isFailed(mediaId: Long): Boolean
        fun engineDestroyed(): Boolean

        /**
         * 视频壁纸是否正在播放。
         *
         * 播放期间不要做"下一张"的全尺寸预解码：那是一次屏幕级位图解码，
         * 和视频解码/渲染抢 CPU + GPU。重启后系统本来就忙（媒体扫描、启动器
         * 加载），再叠一次全屏解码，视频会掉到个位数帧率（用户报告）。
         */
        fun isVideoPlaying(): Boolean = false
    }

    /**
     * Decode the next candidate image in the background so the following
     * auto-switch is near-instant. Only caches IMAGE media (never
     * videos/GIFs), only while the wallpaper is visible and the screen is
     * interactive, and never more than one image ahead. Picking is
     * side-effect free (SEQUENTIAL is item-based on LAST_IMAGE_ID, SHUFFLE
     * records shown items only when a switch actually applies them), so a
     * prefetch that is invalidated or fails can never skip an item.
     */
    fun maybePrefetchNext(
        source: String,
        sincePreviousSwitchMs: Long,
        groupId: Long = 0L,
    ) {
        if (!host.isVisible() || !host.isInteractive()) return
        // 视频壁纸正在前台播放：预解码让路（见 Host.isVideoPlaying 的注释）。
        // 熄屏 / 视频播完 / 切到图片壁纸时自然会补取，不会漏掉下一张。
        if (host.isVideoPlaying()) {
            AppLog.d(tag, "Prefetch deferred: video is playing")
            return
        }
        // Drop a cache entry that is the media now on screen: an early tap can
        // outrun the in-flight prefetch and decode the same image itself, and
        // the late store then parks the CURRENT image here. Keeping it would
        // block this new prefetch and make the tap after that pick the image
        // already on screen ("tap does nothing").
        val cached = cache.cachedImageId()
        if (cached > 0L && cached == host.lastDisplayedId()) {
            AppLog.d(tag, "Dropped stale prefetch: the image is already on screen")
            cache.clear()
        }
        if (cache.hasCache()) return
        // 用户手动切换之后总是预解码下一张：用户此刻正看着桌面，很可能会
        // 再点一次，预解码把下一次点击从"现解码 ~250ms"变成"纹理上传 ~20ms"
        // （这就是"悬浮按钮不跟手"的直接原因）。
        // 定时切换的去留见协程体开头：它要先读一次设置（suspend），而这里不是
        // 挂起函数。
        if (source != LiveWallpaperService.SOURCE_TIMER && !isUserTapSource(source)) {
            // 其余非手动触发（解锁 / 恢复 / 视频播完）只在"连点"时预取：
            // 一次性的自动切换不值得多解码一张。
            if (sincePreviousSwitchMs <= 0L) {
                // First switch of this engine: there is no "previous" to
                // compare against, so this is never a rapid burst.
                AppLog.d(tag, "First switch of this engine; skipping prefetch")
                return
            }
            if (sincePreviousSwitchMs > PREFETCH_RAPID_GAP_MS) {
                AppLog.d(
                    tag,
                    "Not a rapid switch (${sincePreviousSwitchMs}ms); skipping prefetch"
                )
                return
            }
        }
        if (!cache.beginStore()) return
        scope.launch {
            try {
                val dao = db.settingsDao()
                val imageDao = db.wallpaperImageDao()
                if (source == LiveWallpaperService.SOURCE_TIMER) {
                    // 定时切换默认不预取（成倍解码 + 媒体库访问，用户此前明确提过）。
                    // 例外：悬浮按钮开着时 —— 用户随时可能手点，而每次定时切换都会
                    // 把上一次点击留下的预解码消费掉，于是"几乎每次点击都要现解码
                    // ~400ms"（真机日志：命中预解码 23ms，没命中 423ms）。这时多
                    // 解码一张换点击即时生效。
                    val floatingOn = try {
                        dao.getBool(SettingsKeys.FLOATING_BUTTON_ENABLED, false)
                    } catch (_: Exception) {
                        false
                    }
                    if (!floatingOn) {
                        AppLog.d(tag, "Timer switch: skipping prefetch (media access)")
                        return@launch
                    }
                }
                if (db.wallpaperGroupDao().getEnabledGroupsSync().isEmpty()) return@launch
                val globalMode = try {
                    SwitchMode.valueOf(dao.getString(SettingsKeys.GLOBAL_SWITCH_MODE, SwitchMode.RANDOM.name))
                } catch (_: Exception) { SwitchMode.RANDOM }
                // Prefetch the image the NEXT switch of THIS group will show
                // (its own mode + its own cursor), so the cached bitmap is
                // usable by that switch and not by another group's.
                val pickSeq = dao.getLong(SettingsKeys.PICK_SEQ)
                val group = if (groupId > 0L) {
                    db.wallpaperGroupDao().getGroupById(groupId)?.takeIf {
                        it.isEnabled && WallpaperTarget.fromName(it.target).includesHome
                    }
                } else null
                val scopedGroupId = group?.id ?: 0L
                // Which group the cached bitmap must be filed under. The
                // SEQUENTIAL walk can advance into the next group, and the
                // consuming switch only takes a cache filed under the group it
                // is about to draw from.
                var storeGroupId = scopedGroupId
                val favoriteWeight = PickOptions.favoriteWeight(dao)
                val recentWindow = PickOptions.recentWindow(dao)
                val recentIds = PickOptions.recentIds(db, HOME_SLOT, recentWindow)
                val picked = if (scopedGroupId > 0L) {
                    val lastId = try {
                        db.groupScheduleDao().get(scopedGroupId, HOME_SLOT)?.lastMediaId ?: 0L
                    } catch (_: Exception) {
                        0L
                    }
                    if (globalMode == SwitchMode.SEQUENTIAL) {
                        // 顺序模式：与真实切换共用同一个 walker（本组走完 →
                        // 下一个分组）。缓存错组会被下一次切换丢弃（多一次解码），
                        // 而缓存成"已绕回本组第一张"更糟：消耗缓存会跳过换组推进。
                        val walk = GroupPick.pickSequential(
                            db, HOME_SLOT, scopedGroupId, lastId, pickSeq = pickSeq,
                            favoriteWeight = favoriteWeight,
                            recentIds = recentIds,
                            // 预取的必须是"接下来真要显示的那张"：顺序模式的参考点
                            // 与真实切换共用同一套锚点（屏幕上那张）。
                            displayedId = dao.getLong(SettingsKeys.LAST_IMAGE_ID),
                        )
                        if (walk != null) storeGroupId = walk.groupId
                        walk?.image
                    } else {
                        GroupPick.pick(
                            db, HOME_SLOT, scopedGroupId, globalMode, lastId,
                            forPrefetch = true, pickSeq = pickSeq,
                            filter = GroupRules.mediaFilter(group!!),
                            newestFirst = GroupRules.newestFirst(group),
                            favoriteWeight = favoriteWeight,
                            recentIds = recentIds,
                        )
                    }
                } else {
                    picker.pickNextImage(
                        globalMode, imageDao, dao.getLong(SettingsKeys.LAST_IMAGE_ID), dao,
                        forPrefetch = true,
                        enabledCount = picker.enabledCountCached(imageDao, HOME_SLOT),
                        // Same seed the following switch will use (the counter
                        // only moves once that switch is applied).
                        pickSeq = pickSeq,
                        favoriteWeight = favoriteWeight,
                        recentIds = recentIds
                    )
                }
                // 先把结论记下来（**在**任何 return 之前）：首页预览读的就是这一条。
                // 以前预览自己再算一遍，SHUFFLE 的牌堆在引擎内存里、库里那份滞后
                // 一条，于是"预览说 A、实际切到 B"。
                recordNextPick(dao, picked)
                val next = picked ?: return@launch
                if (MediaTypes.isMotion(next.mediaType)) return@launch
                if (next.id == host.lastDisplayedId() || host.isFailed(next.id)) return@launch
                AppLog.d(
                    tag,
                    "Prefetching next image: ${next.displayName} id=${next.id} group=$storeGroupId"
                )
                val prefetchedImage = loader.loadBitmapWithTimeout(
                    next.uri, media = next
                )
                val bmp = prefetchedImage?.bitmap
                if (bmp == null || bmp.isRecycled) return@launch
                if (host.engineDestroyed() || next.id == host.lastDisplayedId() ||
                    host.isFailed(next.id)
                ) {
                    bmp.recycle()
                    return@launch
                }
                // The visibility check at the top of this function ran BEFORE the
                // decode, and a decode can take seconds on a cloud provider: by
                // now the screen may be off or the wallpaper covered, and the
                // cache would then hold a full-screen ARGB bitmap for
                // PREFETCH_KEEP_MS - exactly the window in which the process is
                // most likely to be killed. Check again and walk away instead.
                if (!host.isVisible() || !host.isInteractive()) {
                    AppLog.d(tag, "Prefetch completed while hidden; dropping the bitmap")
                    bmp.recycle()
                    return@launch
                }
                val storedPrefetch = if (host.engineDestroyed()) {
                    false
                } else {
                    cache.store(
                        next.id, bmp, storeGroupId, globalMode, prefetchedImage.rotateCw
                    )
                }
                if (storedPrefetch) {
                    AppLog.d(tag, "Prefetch ready: ${next.displayName} id=${next.id}")
                } else {
                    bmp.recycle()
                }
            } catch (_: Exception) {
            } finally {
                cache.endStore()
            }
        }
    }

    /**
     * 把「引擎认为的下一张」写进设置，供首页预览直接读取。
     *
     * 写 0 / 不清空都行：预览读到的 id 校验不过（媒体被删、分组停用、时段外）
     * 会自己回退重算，所以这里只需要保证"最近一次结论"可见。
     */
    private suspend fun recordNextPick(
        dao: com.wallpaperswitcher.data.SettingsDao,
        pick: com.wallpaperswitcher.data.WallpaperImage?,
    ) {
        try {
            dao.setLong(SettingsKeys.NEXT_HOME_ID, pick?.id ?: 0L)
            dao.setLong(SettingsKeys.NEXT_HOME_AT, System.currentTimeMillis())
            dao.setString(SettingsKeys.NEXT_HOME_SIG, groupSetSignature())
            // 结论的"版本号"：这条是给当前这次 pick 之后的下一张算的。
            val seq = try {
                dao.getLong(SettingsKeys.PICK_SEQ)
            } catch (_: Exception) {
                0L
            }
            dao.setLong(SettingsKeys.NEXT_HOME_SEQ, seq)
        } catch (_: Exception) {
        }
    }

    /** 当前启用分组（HOME 可用）的集合签名，见 [SettingsKeys.NEXT_HOME_SIG]。 */
    private suspend fun groupSetSignature(): String = try {
        db.wallpaperGroupDao().getEnabledGroupsSync()
            .filter { WallpaperTarget.fromName(it.target).suitsSlot(WallpaperTarget.SLOT_HOME) }
            .map { it.id }
            .sorted()
            .joinToString(",")
    } catch (_: Exception) {
        ""
    }

    private companion object {
        private val HOME_SLOT = WallpaperTarget.SLOT_HOME

        /**
         * Prefetch is only worth it while the user is switching RAPIDLY (double
         * tap bursts, repeated floating-button taps): the gap to the previous
         * switch must be this short. Anything else is decoded on demand, which
         * halves the media-library reads per switch.
         */
        private const val PREFETCH_RAPID_GAP_MS = 3_000L
    }
}
