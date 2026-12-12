package com.wallpaperswitcher.engine

/**
 * SHUFFLE 牌堆的**进程内共享视图**。
 *
 * 引擎（`MediaPicker`）有一份内存牌堆，每出一张就往里加；落库（`shuffle_shown`）
 * 是异步的，所以**库里那份永远滞后一条左右**。首页预览以前直接读库，于是
 * "预览说 A、实际切到 B"——真机日志：预取 id=21283、预览 id=21199。
 *
 * 这里把引擎的内存集合镜像出来，预览优先读这份；引擎还没加载过牌堆时
 * （`isLoaded` 为 false，例如进程刚起来、壁纸还没切过）才回退去读库。
 *
 * 只做状态镜像，不参与任何决策：写入方仍然只有 [com.wallpaperswitcher.wallpaper.MediaPicker]。
 */
internal object ShuffleDeckState {

    private val lock = Any()
    private val shown = HashMap<String, MutableSet<Long>>()

    /** 引擎是否已经为这一屏加载过牌堆（没加载过就该读库）。 */
    fun isLoaded(slot: String): Boolean = synchronized(lock) { shown.containsKey(slot) }

    /** 当前已出过的 id 快照；未加载过返回 null。 */
    fun snapshot(slot: String): Set<Long>? = synchronized(lock) {
        shown[slot]?.toSet()
    }

    /** 引擎恢复/重建牌堆后调用。 */
    fun replace(slot: String, ids: Collection<Long>) {
        synchronized(lock) {
            shown[slot] = ids.toHashSet()
        }
    }

    /** 引擎又出了一张。 */
    fun add(slot: String, id: Long) {
        if (id <= 0L) return
        synchronized(lock) {
            shown.getOrPut(slot) { HashSet() }.add(id)
        }
    }

    /** 牌堆整轮重置。 */
    fun clear(slot: String) {
        synchronized(lock) {
            shown[slot]?.clear()
        }
    }
}
