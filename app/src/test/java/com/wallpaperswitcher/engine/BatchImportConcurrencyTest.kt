package com.wallpaperswitcher.engine

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「添加到分组」的并发下载：两条同时跑，且容错/计数语义与串行完全一致。
 */
class BatchImportConcurrencyTest {

    @Test
    fun twoItemsReallyOverlapWithConcurrencyTwo() = runBlocking {
        val startedAt = System.nanoTime()
        val outcome = BatchImport.runConcurrent(
            items = listOf(1, 2),
            concurrency = 2,
            labelOf = { _, item -> "$item" },
            action = {
                delay(400)
                true
            },
        )
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertEquals(2, outcome.ok)
        // 串行大约是 800ms；并发应该只剩一半。留足抖动余量。
        assertTrue("concurrency=2 应当并行，实测 ${elapsedMs}ms", elapsedMs < 700)
    }

    @Test
    fun failuresInConcurrentModeStillDoNotAbortTheRemainingItems() = runBlocking {
        val ran = AtomicInteger(0)
        val outcome = BatchImport.runConcurrent(
            items = listOf(1, 2, 3, 4),
            concurrency = 2,
            labelOf = { _, item -> "$item" },
            action = { item ->
                ran.incrementAndGet()
                if (item == 2) throw IOException("unexpected end of stream")
                true
            },
        )
        assertEquals(4, ran.get())
        assertEquals(3, outcome.ok)
        assertEquals(1, outcome.failed)
        assertTrue(outcome.firstError.contains("IOException"))
    }

    @Test
    fun zeroConcurrencyFallsBackToSerialInsteadOfDeadlocking() = runBlocking {
        val outcome = BatchImport.runConcurrent(
            items = listOf("a", "b"),
            concurrency = 0,
            labelOf = { _, item -> item },
            action = { true },
        )
        assertEquals(2, outcome.ok)
        assertEquals(0, outcome.failed)
    }

    @Test
    fun serialEntryPointKeepsStrictItemOrder() = runBlocking {
        // run() 是老的顺序入口：顺序是契约的一部分（进度条 / 日志 / 取消点都可预测），
        // 所以它不能委托给并发实现，必须严格按列表顺序跑。
        val startedOrder = ArrayList<Int>()
        val outcome = BatchImport.run(
            items = listOf(1, 2, 3),
            labelOf = { index, item -> "$index/$item" },
            onStart = { _, _, label -> startedOrder.add(label.substringBefore('/').toInt()) },
            action = { item -> item != 2 },
        )
        assertEquals(listOf(0, 1, 2), startedOrder)
        assertEquals(2, outcome.ok)
        assertEquals(1, outcome.failed)
        assertTrue("返回 false 不算异常，firstError 应为空", outcome.firstError.isEmpty())
    }
}
