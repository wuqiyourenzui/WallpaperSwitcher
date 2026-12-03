package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「上一张」历史队列。用户报过两个症状，这里各钉一条：
 *  - "要双击两次才退回上一张"（回退一步没生效）
 *  - "有时候退到上上张"（一步倒退两张）
 */
class ShownBackStackTest {

    private val alwaysUsable: (Long) -> Boolean = { true }

    @Test
    fun `one back step returns exactly the previous image`() {
        val stack = ShownBackStack()
        stack.onShown(1L, fromBack = false)
        stack.onShown(2L, fromBack = false)
        stack.onShown(3L, fromBack = false)
        // 当前是 3，回退一步 = 2（不是 1）
        assertEquals(2L, stack.backTarget(alwaysUsable))
        // 回退落地：不再追加
        stack.onShown(2L, fromBack = true)
        assertEquals(listOf(1L, 2L), stack.snapshot())
    }

    @Test
    fun `two back steps walk two images, not three`() {
        val stack = ShownBackStack()
        listOf(1L, 2L, 3L, 4L).forEach { stack.onShown(it, fromBack = false) }
        assertEquals(3L, stack.backTarget(alwaysUsable))
        stack.onShown(3L, fromBack = true)
        assertEquals(2L, stack.backTarget(alwaysUsable))
        stack.onShown(2L, fromBack = true)
        assertEquals(listOf(1L, 2L), stack.snapshot())
    }

    @Test
    fun `no previous when only the current image is known`() {
        val stack = ShownBackStack()
        stack.onShown(7L, fromBack = false)
        assertNull(stack.backTarget(alwaysUsable))
        assertEquals(listOf(7L), stack.snapshot())
    }

    @Test
    fun `unusable candidates are skipped but the current image is kept on failure`() {
        val stack = ShownBackStack()
        listOf(1L, 2L, 3L).forEach { stack.onShown(it, fromBack = false) }
        // 2 已被删除：应该退到 1
        val usable: (Long) -> Boolean = { it == 1L }
        assertEquals(1L, stack.backTarget(usable))
        // 谁都不行：不动队列（当前这张不能被丢掉）
        val stack2 = ShownBackStack()
        listOf(1L, 2L).forEach { stack2.onShown(it, fromBack = false) }
        assertNull(stack2.backTarget { false })
        assertEquals(listOf(1L, 2L), stack2.snapshot())
    }

    @Test
    fun `a normal switch after going back is appended`() {
        val stack = ShownBackStack()
        listOf(1L, 2L).forEach { stack.onShown(it, fromBack = false) }
        assertEquals(1L, stack.backTarget(alwaysUsable))
        stack.onShown(1L, fromBack = true)
        stack.onShown(9L, fromBack = false)     // 用户又往前看
        assertEquals(listOf(1L, 9L), stack.snapshot())
        assertEquals(1L, stack.backTarget(alwaysUsable))
    }

    @Test
    fun `repeated same id is not appended twice`() {
        val stack = ShownBackStack()
        stack.onShown(5L, fromBack = false)
        stack.onShown(5L, fromBack = false)
        assertEquals(listOf(5L), stack.snapshot())
    }

    @Test
    fun `zero ids and back arrivals do not grow the queue`() {
        val stack = ShownBackStack()
        stack.onShown(0L, fromBack = false)
        stack.onShown(4L, fromBack = true)      // 回退落地
        assertEquals(emptyList<Long>(), stack.snapshot())
    }

    @Test
    fun `queue is capped`() {
        val stack = ShownBackStack(keep = 3)
        (1L..10L).forEach { stack.onShown(it, fromBack = false) }
        assertEquals(listOf(8L, 9L, 10L), stack.snapshot())
    }
}
