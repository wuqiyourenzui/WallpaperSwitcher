package com.wallpaperswitcher.engine

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「添加到分组」必须逐条容错：一条断流不能让整批停下。
 *
 * 修复前的现场：PikPak 网盘里一次点 20 张图，第 3 张网络抖动抛
 * FetchException(network)，异常冒到 ViewModel 最外层 catch，剩下的 17 张
 * 一张都没下 —— 用户看到的就是「下载一半就停止了任务」。
 */
class BatchImportTest {

    @Test
    fun singleFailureDoesNotAbortTheRemainingItems() = runBlocking {
        val ran = ArrayList<Int>()
        val failedIndexes = ArrayList<Int>()

        val outcome = BatchImport.run(
            items = listOf(1, 2, 3, 4),
            labelOf = { index, item -> "$index/$item" },
            action = { item ->
                ran.add(item)
                if (item == 2) throw IOException("unexpected end of stream")
                true
            },
            onError = { index, _, _ -> failedIndexes.add(index) },
        )

        // 2 号失败后，3、4 号仍然要跑。
        assertEquals(listOf(1, 2, 3, 4), ran)
        assertEquals(3, outcome.ok)
        assertEquals(1, outcome.failed)
        assertEquals(listOf(1), failedIndexes)
        assertTrue(outcome.firstError.contains("IOException"))
    }

    @Test
    fun actionReturningFalseCountsAsFailedButKeepsGoing() = runBlocking {
        val ran = ArrayList<String>()

        val outcome = BatchImport.run(
            items = listOf("a", "b", "c"),
            labelOf = { _, item -> item },
            action = { item ->
                ran.add(item)
                item != "b"
            },
        )

        assertEquals(listOf("a", "b", "c"), ran)
        assertEquals(2, outcome.ok)
        assertEquals(1, outcome.failed)
    }

    @Test
    fun progressCallbackSeesEveryItemWithItsLabel() = runBlocking {
        val started = ArrayList<String>()

        BatchImport.run(
            items = listOf(10, 20),
            labelOf = { index, item -> "${index + 1}/${item}" },
            onStart = { _, _, label -> started.add(label) },
            action = { true },
        )

        assertEquals(listOf("1/10", "2/20"), started)
    }

    @Test
    fun cancellationIsRethrownInsteadOfBeingCountedAsFailure() = runBlocking {
        var reachedAfterCancel = false
        var thrown: Throwable? = null
        try {
            BatchImport.run(
                items = listOf(1, 2, 3),
                labelOf = { _, item -> "$item" },
                action = { item ->
                    if (item == 2) throw kotlinx.coroutines.CancellationException("page left")
                    if (item == 3) reachedAfterCancel = true
                    true
                },
            )
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is kotlinx.coroutines.CancellationException)
        assertTrue("取消后不应继续跑剩下的条目", !reachedAfterCancel)
    }
}
