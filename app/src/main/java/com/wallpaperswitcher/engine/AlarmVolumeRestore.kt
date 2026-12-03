package com.wallpaperswitcher.engine

/**
 * 「上一版把闹钟音量抬到最大、可能没还原」的收尾逻辑（纯计算，不碰系统音量）。
 *
 * 背景：v31 前后的版本在开启「独立音量」时会把 `STREAM_ALARM` 抬到系统最大档，
 * 关闭独立音量或引擎销毁时还原；但进程被杀 / 引擎被系统回收时还原就没跑成，
 * 用户的闹钟音量会**永久停在最大档**。这一版不再改写闹钟音量，因此也不会自动改回去。
 *
 * 为什么不自动改：闹钟音量调**低**会导致漏闹钟，而老版本抬升前的原值只在内存里
 * （没有落盘），事后无法还原到"正确"的值。所以这里只提供"要不要提示 / 恢复到哪一档"
 * 的判定，真正写系统音量必须由用户在设置页点一下触发。
 */
internal object AlarmVolumeRestore {

    /**
     * 是否看起来"卡在最大档"。
     *
     * 单档设备（max <= 1）永远返回 false —— 那里没有"太大"这回事，提示只会误导。
     */
    fun looksStuckAtMax(current: Int, max: Int): Boolean = max > 1 && current >= max

    /**
     * 恢复目标档：系统最大档的 5/8（16 档 → 10），常见默认闹钟档就在这个量级。
     *
     * 夹在 `[1, max]` 之内；`max <= 1` 时返回 1（单档设备写 1 还是最大，等于不动）。
     */
    fun targetFor(max: Int): Int {
        if (max <= 1) return 1
        val target = (max * 5 + 4) / 8
        return target.coerceIn(1, max)
    }
}
