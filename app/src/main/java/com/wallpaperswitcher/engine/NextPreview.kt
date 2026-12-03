package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.AppDatabase
import com.wallpaperswitcher.data.SwitchMode
import com.wallpaperswitcher.data.SettingsKeys
import com.wallpaperswitcher.data.WallpaperImage
import com.wallpaperswitcher.data.getBool
import com.wallpaperswitcher.data.getLong
import com.wallpaperswitcher.data.getString

/**
 * "下一张预览": compute the media the next automatic switch would show, WITHOUT
 * changing any state - no cursor move, no shuffle row, no wallpaper write.
 *
 * Mirrors the two scheduling shapes of [com.wallpaperswitcher.service.WallpaperSwitchService]:
 *  - every group follows the global interval -> the screen-wide pick (the same
 *    queries the live engine's picker uses);
 *  - some group has its own interval -> the group [GroupPacing] says is due
 *    first, and that group's next media.
 */
internal object NextPreview {

    /** The next media the HOME screen would show, or null when nothing can. */
    suspend fun nextHome(
        db: AppDatabase,
        nowMs: Long = System.currentTimeMillis(),
    ): WallpaperImage? = nextForSlot(db, WallpaperTarget.SLOT_HOME, nowMs)

    /**
     * The next media the LOCK screen would show. 悬浮按钮「长按预览」在两块屏上都要
     * 能用，锁屏那条独立的定时/选择路径因此也要能预览（和 HOME 同一套逻辑，
     * 只是 slot 不同：锁屏候选在 SQL 层已经排除视频/GIF）。
     */
    suspend fun nextLock(
        db: AppDatabase,
        nowMs: Long = System.currentTimeMillis(),
    ): WallpaperImage? = nextForSlot(db, WallpaperTarget.SLOT_LOCK, nowMs)

    /** The next media [slot] would show, or null when nothing can. */
    suspend fun nextForSlot(
        db: AppDatabase,
        slot: String,
        nowMs: Long = System.currentTimeMillis(),
    ): WallpaperImage? {
        val media = computeForSlot(db, slot, nowMs)
        // 诊断：预览算出的 id 必须和真正切过去的那张一致。切换路径会打
        // `Shuffle pick: deck=… -> id=…`（MediaPicker），两条日志对不上就是
        // 这类不一致（历史 bug：WebDAV 加图后预取仍是旧结论、锁屏远程图判据不同）。
        com.wallpaperswitcher.util.AppLog.d(
            "NextPreview",
            "Next preview: slot=$slot id=${media?.id} " +
                "mode=${globalMode(db)} displayed=${displayedIdForSlot(db, slot, 0L)}"
        )
        return media
    }

    /** [nextForSlot] 的实际计算（不发日志，便于将来复用）。 */
    private suspend fun computeForSlot(
        db: AppDatabase,
        slot: String,
        nowMs: Long,
    ): WallpaperImage? {
        val globalMode = globalMode(db)
        // **切换真正发生的时刻**：分组时段（时间规则）会在这中间变，
        // 预览必须按那一刻的启用分组来算。以前按"打开首页的此刻"算，
        // 于是到点后切的是另一个分组、预览还停在这一组（用户报告）。
        val (intervalKey, anchorKey) = scheduleKeys(slot)
        val intervalMs = try {
            db.settingsDao().getLong(intervalKey, 60_000L)
        } catch (_: Exception) {
            60_000L
        }
        val anchor = SwitchSchedule.resolveAnchor(
            try {
                db.settingsDao().getLong(anchorKey, 0L)
            } catch (_: Exception) {
                0L
            },
            nowMs,
            GroupPacing.staleAfterMs(intervalMs),
        )
        val sequentialPlanWaitMs = if (globalMode == SwitchMode.SEQUENTIAL) {
            try {
                GroupSchedulePlan.sequential(db, slot, intervalMs, anchor, nowMs)?.waitMs
            } catch (_: Exception) {
                null
            }
        } else null
        val pickAt = NextPreviewTiming.pickAt(nowMs, intervalMs, anchor, sequentialPlanWaitMs)
        // ① **优先用引擎算出的结论**（见 SettingsKeys.NEXT_HOME_ID）。
        // 预览和切换各自算一遍是这类 bug 的总源头：SHUFFLE 的牌堆在引擎内存里，
        // 库里那份永远滞后一条；分组时段一换，两边的候选池也会不同。
        engineNextPick(db, slot, pickAt, intervalMs)?.let { picked ->
            com.wallpaperswitcher.util.AppLog.d(
                "NextPreview",
                "Next preview (source=engine): slot=$slot id=${picked.id} " +
                    "mode=${globalMode} pickAt=+${(pickAt - nowMs).coerceAtLeast(0L)}ms"
            )
            return picked
        }
        com.wallpaperswitcher.util.AppLog.d(
            "NextPreview",
            "Next pick time: +${(pickAt - nowMs).coerceAtLeast(0L)}ms slot=$slot mode=$globalMode"
        )
        // The applied-switch counter: the preview and the switch that follows it
        // derive the pick from the same value (see SwitchPicking.pickSeed).
        val pickSeq = try {
            db.settingsDao().getLong(SettingsKeys.PICK_SEQ)
        } catch (_: Exception) {
            0L
        }
        // 锁屏是否允许远程图片（订阅／WebDAV 按需加载）：真实切换读这个设置来决定
        // 候选池，预览必须读同一个值 —— 否则锁屏预览会把一张永远切不到的图当成
        // "下一张"（用户报告：预览和真正切过去的不是同一张）。
        val remoteLock = try {
            db.settingsDao().getBool(SettingsKeys.REMOTE_LOCK_SCREEN, false)
        } catch (_: Exception) {
            false
        }
        // 收藏优先 / 最近 N 张不重复: the preview must name the same media the
        // switch will pick, so it reads the same options.
        val favoriteWeight = PickOptions.favoriteWeight(db.settingsDao())
        val recentIds = PickOptions.recentIds(
            db, slot, PickOptions.recentWindow(db.settingsDao())
        )
        // 设置里记录的"上一张"（真实切换在随机 / 洗牌分支里用的就是它）。
        val settingsLastId = try {
            db.settingsDao().getLong(
                if (slot == WallpaperTarget.SLOT_LOCK) SettingsKeys.LAST_IMAGE_ID_LOCK
                else SettingsKeys.LAST_IMAGE_ID
            )
        } catch (_: Exception) {
            0L
        }
        // 顺序模式：这一跳属于「屏幕上那张所在分组」，预览因此调用与定时 / 手动 /
        // 静态 / 预取**完全相同**的 walker（含 本组走完 → 下一个分组），
        // walker 在 SEQUENTIAL 下只做只读查询，不写状态。
        if (globalMode == SwitchMode.SEQUENTIAL) {
            // **参考点必须和切换用同一条链**：切换侧是
            //   recent_shown(本 slot 最新) → 引擎内存 id → LAST_IMAGE_ID
            // （见 SwitchExecutor.sequentialDisplayedId）。预览以前只看
            // LAST_IMAGE_ID，于是"另一块屏切过 / 手动设过壁纸 / 引擎被重建"之后，
            // 两边算出的"下一张"不是同一张（用户报告：分组分别设成桌面和锁屏时
            // 首页预览和实际切换对不上）。
            val displayedId = displayedIdForSlot(db, slot, settingsLastId)
            val shownGroupId = if (displayedId > 0L) {
                try {
                    db.wallpaperImageDao().getImageById(displayedId)?.groupId ?: 0L
                } catch (_: Exception) {
                    0L
                }
            } else {
                0L
            }
            // 这一跳**到点时**归哪个分组（与 WallpaperSwitchService.nextScreenTick
            // 用同一个 plan）：屏幕上那组如果在到点前已经出了它的时段，真实切换
            // 会改走屏幕级挑选，预览不能还按老分组算。
            val plannedGroupId = try {
                GroupSchedulePlan.sequential(db, slot, intervalMs, anchor, pickAt)?.groupId ?: 0L
            } catch (_: Exception) {
                0L
            }
            val groupId = if (plannedGroupId > 0L) {
                plannedGroupId
            } else if (shownGroupId > 0L) {
                // 计划解不出（LAST_IMAGE_ID 与 recent_shown 指向不同媒体等）时
                // 退回"屏幕上那组"，但同样要**到点那一刻**仍在时段内才用；
                // 否则真实切换会改走屏幕级挑选，预览还留在这一组。
                val shownGroup = try {
                    db.wallpaperGroupDao().getGroupById(shownGroupId)
                } catch (_: Exception) {
                    null
                }
                if (shownGroup != null && GroupRules.isActiveAt(shownGroup, pickAt)) shownGroupId else 0L
            } else {
                0L
            }
            if (groupId > 0L) {
                val walk = GroupPick.pickSequential(
                    db, slot, groupId,
                    // 切换侧同样是 0：锚点来自 displayedId，而不是分组游标。
                    lastId = 0L,
                    pickSeq = pickSeq,
                    favoriteWeight = favoriteWeight,
                    recentIds = recentIds,
                    displayedId = displayedId,
                )
                if (walk != null) return walk.image
                // 兜底：本组一张都取不到时落到下面的屏幕级挑选
                // （它至少和"无分组可切"时的切换行为一致）。
            }
        }
        val lastId = settingsLastId
        return peekScreenWide(
            db, slot, globalMode, lastId, pickSeq, favoriteWeight, recentIds,
            remoteLockOnLockScreen = remoteLock, nowMs = pickAt,
        )
    }

    /**
     * "屏幕上那张"的 id，取法与切换侧一致：`recent_shown` 本 slot 最新一条优先，
     * 查不到才退回设置里的 LAST_IMAGE_ID。
     *
     * 切换侧还多一层引擎内存 id（[com.wallpaperswitcher.wallpaper.SwitchExecutor]），
     * 预览在别的进程 / 页面里读不到它 —— 但内存 id 一定也写进了 recent_shown，
     * 所以按这张表取到的就是用户眼睛看到的那张。
     */
    private suspend fun displayedIdForSlot(
        db: AppDatabase,
        slot: String,
        fallback: Long,
    ): Long {
        val recorded = try {
            db.recentDao().recentIds(slot, 1).firstOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        }
        return if (recorded > 0L) recorded else fallback
    }

    /**
     * 引擎最近一次算出的「下一张」（只对 HOME 有效：锁屏走独立的定时与挑选路径）。
     *
     * 校验不过就返回 null，让调用方回退到自己算 —— 但那条路只在
     * 「引擎还没算过 / 结论过期 / 分组时段变了」时才会走到。
     */
    private suspend fun engineNextPick(
        db: AppDatabase,
        slot: String,
        pickAt: Long,
        intervalMs: Long,
    ): WallpaperImage? {
        if (slot != WallpaperTarget.SLOT_HOME) return null
        val dao = db.settingsDao()
        val id = try {
            dao.getLong(SettingsKeys.NEXT_HOME_ID)
        } catch (_: Exception) {
            0L
        }
        if (id <= 0L) return null
        // 这条结论可能已经被"消费"了：切换成功时就把它显示出来了。
        // 不判这一条的话，切换之后到重新算完之间，预览会把**刚显示的那张**
        // 当成"下一张"（用户看到"预览和屏幕上那张一样"）。
        if (id == displayedIdForSlot(db, slot, 0L)) return null
        // 启用/关闭分组、改应用位置之后候选池就变了：旧结论必须作废，
        // 否则预览会继续显示"新池子里已经轮不到"的那张（用户报告）。
        val sig = try {
            dao.getString(SettingsKeys.NEXT_HOME_SIG)
        } catch (_: Exception) {
            ""
        }
        if (sig != currentGroupSignature(db, slot)) return null
        // 版本校验：写这条结论之后又发生过切换（手动多半是"立即切换"），
        // 结论就不再是"下一张"了 —— 交给下面用最新的 pick_seq 自己算。
        val seqAtWrite = try {
            dao.getLong(SettingsKeys.NEXT_HOME_SEQ)
        } catch (_: Exception) {
            0L
        }
        val seqNow = try {
            dao.getLong(SettingsKeys.PICK_SEQ)
        } catch (_: Exception) {
            0L
        }
        if (seqAtWrite != seqNow) {
            com.wallpaperswitcher.util.AppLog.d(
                "NextPreview",
                "engine conclusion stale: wrote@seq=$seqAtWrite now=$seqNow id=$id",
            )
            return null
        }
        val at = try {
            dao.getLong(SettingsKeys.NEXT_HOME_AT)
        } catch (_: Exception) {
            0L
        }
        // 过期：超过两个间隔说明期间没再算过（手动切换、改设置、引擎被杀），
        // 这条结论已经不能代表"下一张"了。
        val age = System.currentTimeMillis() - at
        if (at <= 0L || age < 0L || age > intervalMs.coerceAtLeast(1_000L) * 2) return null
        val image = try {
            db.wallpaperImageDao().getImageById(id)
        } catch (_: Exception) {
            null
        } ?: return null
        val group = try {
            db.wallpaperGroupDao().getGroupById(image.groupId)
        } catch (_: Exception) {
            null
        } ?: return null
        if (!group.isEnabled) return null
        if (!WallpaperTarget.fromName(group.target).suitsSlot(slot)) return null
        // **用切换那一刻**判时段：这就是"到点/离点"时分叉的主因。
        if (!GroupRules.isActiveAt(group, pickAt)) return null
        return image
    }

    /** 与 [SettingsKeys.NEXT_HOME_SIG] 同一口径的分组集合签名。 */
    private suspend fun currentGroupSignature(db: AppDatabase, slot: String): String = try {
        db.wallpaperGroupDao().getEnabledGroupsSync()
            .filter { WallpaperTarget.fromName(it.target).suitsSlot(slot) }
            .map { it.id }
            .sorted()
            .joinToString(",")
    } catch (_: Exception) {
        ""
    }

    /** 这块屏的定时参数：间隔键 + 锚点键（与 WallpaperSwitchService 一致）。 */
    private fun scheduleKeys(slot: String): Pair<String, String> =
        if (slot == WallpaperTarget.SLOT_LOCK) {
            SettingsKeys.LOCK_INTERVAL_MS to SettingsKeys.LOCK_TIMER_LAST_SWITCH_WALL_MS
        } else {
            SettingsKeys.GLOBAL_INTERVAL_MS to SettingsKeys.TIMER_LAST_SWITCH_WALL_MS
        }

    private suspend fun globalMode(db: AppDatabase): SwitchMode = try {
        SwitchMode.valueOf(
            db.settingsDao().getString(
                SettingsKeys.GLOBAL_SWITCH_MODE, SwitchMode.RANDOM.name
            )
        )
    } catch (_: Exception) {
        SwitchMode.RANDOM
    }

    /** Read-only screen-wide pick (peek, never consume). */
    private suspend fun peekScreenWide(
        db: AppDatabase,
        slot: String,
        mode: SwitchMode,
        lastId: Long,
        pickSeq: Long,
        favoriteWeight: Int,
        recentIds: Collection<Long>,
        remoteLockOnLockScreen: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): WallpaperImage? {
        val imageDao = db.wallpaperImageDao()
        return when (mode) {
            SwitchMode.RANDOM -> {
                val groups = MediaPick.eligibleGroups(db, slot, nowMs)
                val rows = MediaPick.poolFor(
                    imageDao, db.groupPickDao(), slot, groups, favoriteWeight,
                    remoteLockOnLockScreen = remoteLockOnLockScreen,
                )
                MediaPick.randomFromPool(imageDao, rows, lastId, pickSeq, recentIds)
            }
            SwitchMode.SEQUENTIAL ->
                // 顺序切换：和实时引擎 / 静态模式一致 —— 从当前媒体开始
                // 按分组逐个推进（见 [MediaPick.sequentialAcrossGroups]），
                // 预览才能和下一次真正的切换指向同一张。
                MediaPick.sequentialAcrossGroups(
                    imageDao,
                    db.groupPickDao(),
                    slot,
                    MediaPick.eligibleGroups(db, slot, nowMs),
                    lastId,
                )
            SwitchMode.SHUFFLE -> {
                val groups = MediaPick.eligibleGroups(db, slot, nowMs)
                val poolRows = MediaPick.poolFor(
                    imageDao, db.groupPickDao(), slot, groups, favoriteWeight,
                    remoteLockOnLockScreen = remoteLockOnLockScreen,
                )
                val total = poolRows.size
                if (total == 0) null else {
                    // 牌堆优先用**引擎内存**那份（进程内镜像）。库里那份是异步
                    // 落盘的，永远滞后一条：预览读库就会算出"和实际切换不同的那张"。
                    val shown = (
                        ShuffleDeckState.snapshot(slot)?.toMutableSet()
                            ?: db.shuffleDao().getShownIds(slot).toMutableSet()
                        )
                    // A finished pass starts a new one in the real switch
                    // (it clears the deck first). Mirror that WITHOUT writing:
                    // an empty deck here produces exactly the id the engine
                    // will compute once it has cleared its own.
                    if (SwitchPicking.shouldResetShuffleDeck(shown.size, total)) {
                        shown.clear()
                    }
                    MediaPick.shuffleUnseenFromPool(
                        imageDao = imageDao,
                        poolRows = poolRows,
                        favoriteIds = MediaPick.poolFavorites(slot, favoriteWeight),
                        shownIds = shown,
                        excludeId = lastId,
                        pickSeq = pickSeq,
                        favoriteWeight = favoriteWeight,
                    ) ?: MediaPick.randomFromPool(
                        // 与 MediaPicker 的兜底逐字一致：真实切换在牌堆耗尽时
                        // 不传 recentIds，预览传了就会挑出另一张。
                        imageDao, poolRows, lastId, pickSeq
                    )
                }
            }
        }
    }

}

/**
 * "下一张预览"该按哪一刻去算候选分组。
 *
 * 真实的定时切换发生在 `anchor + interval`（顺序模式下可能按分组自己的时钟，
 * 由 [GroupSchedulePlan] 给出 waitMs）。分组时段（时间规则）会在"现在"和
 * "那一刻"之间改变启用集合，所以预览必须按那一刻算 —— 否则到点后切到另一个
 * 分组，首页预览却还是原来那一组的那张（用户报告）。
 */
internal object NextPreviewTiming {

    fun pickAt(
        nowMs: Long,
        intervalMs: Long,
        anchorMs: Long,
        planWaitMs: Long? = null,
    ): Long {
        val wait = planWaitMs ?: SwitchSchedule.waitMs(anchorMs, intervalMs, nowMs)
        return nowMs + wait.coerceAtLeast(0L)
    }
}
