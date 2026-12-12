package com.wallpaperswitcher.engine

/**
 * 「上一张」用的线性历史：按"屏幕上依次显示过什么"排成一条队，回退就是**队尾退一格**。
 *
 * 之前用"回退栈 + 游标"的写法有两个坑（用户反馈"要双击两次才退回"、
 * "有时候退到上上张"）：
 *  - 找候选时从栈顶（= 当前这张）开始扫，靠"不是当前这张"来跳过 —— 一旦
 *    当前 id 没及时更新，就会一跳两张；
 *  - 回退落地时又把"来处"压回栈里，下一跳就跳回原处（看起来像没退）。
 *
 * 现在的模型只有一条队列：
 *  - 普通切换 → 把新图**追加到队尾**（连续同一张不重复追加）；
 *  - 回退 → 从队尾**弹掉当前这张**，新的队尾就是"上一张"；不可用的继续往前弹；
 *  - 回退落地（引擎回调 `fromBack = true`）不追加（目标已经是队尾）。
 *
 * 纯逻辑，带单测（ShownBackStackTest）。
 */
internal class ShownBackStack(private val keep: Int = DEFAULT_KEEP) {

    companion object {
        const val DEFAULT_KEEP = 20
    }

    /** 旧的在前、当前这张在后。 */
    private val history = ArrayDeque<Long>()

    /** 队列里有几张（含当前这张）。 */
    val depth: Int get() = history.size

    /**
     * 屏幕换成了 [mediaId]。
     *
     * @param fromBack 这次是「上一张」落地：队列已经在 [backTarget] 里挪好了，不再追加。
     */
    fun onShown(mediaId: Long, fromBack: Boolean) {
        if (mediaId <= 0L) return          // 失败/停止：不动历史
        if (fromBack) return                // 回退落地：队尾已经是它
        if (history.lastOrNull() == mediaId) return  // 同一张重绘
        history.addLast(mediaId)
        while (history.size > keep) history.removeFirst()
    }

    /**
     * 回退一格：弹掉当前这张，返回新的队尾；[isUsable] 说不行就继续往前弹。
     *
     * @return 可用的上一张；没有则 null（队列保持原样，不会把当前这张丢掉）。
     */
    fun backTarget(isUsable: (Long) -> Boolean): Long? {
        if (history.size < 2) return null
        // 先找出"第一个可用"的位置，确认可用之后才真正丢弃后面的（失败不留坑）。
        for (index in history.size - 2 downTo 0) {
            val candidate = history.elementAt(index)
            if (isUsable(candidate)) {
                while (history.size > index + 1) history.removeLast()
                return candidate
            }
        }
        return null
    }

    /** 测试/诊断用：从旧到新的 id 列表。 */
    fun snapshot(): List<Long> = history.toList()
}
