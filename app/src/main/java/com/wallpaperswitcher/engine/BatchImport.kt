package com.wallpaperswitcher.engine

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 批量导入的容错循环：**单条失败只算这一条失败**，接着跑下一条。
 *
 * 为什么要有这个东西：网盘/订阅源里的每一条都要过网络，偶发断流是常态。以前
 * 「添加到分组」把 `importOne` 直接写在 `forEachIndexed` 里，异常一路冒到最外层
 * `catch`，整批剩下的条目一条都不再下载 —— 用户看到的现象就是「加了几张就停住
 * 了」，而日志里只有一条 `importOnlineToGroup failed | FetchException: network`。
 *
 * 同步路径（[OnlineSync] 里多图源那一圈）早就是「记日志 + 继续」的口径，这里把它
 * 抽出来给手动导入复用，顺带让这个行为可以被单测钉住（见 BatchImportTest）。
 *
 * 协程取消**不算失败**：`CancellationException` 原样抛出，调用方的取消语义不被吞。
 */
internal object BatchImport {

    /** 一次批量的结果：成功几条、失败几条、第一条失败的原因（日志用，不参与 UI）。 */
    data class Outcome(
        val ok: Int,
        val failed: Int,
        val firstError: String = "",
    )

    /**
     * 逐条串行执行：严格按 [items] 顺序跑，一条跑完才开下一条。
     *
     * 这个入口的**顺序**是契约的一部分（进度条、日志、和取消点的可预测性），所以它
     * 不委托给 [runConcurrent] —— 并发实现的完成顺序不保证，任何依赖顺序的调用方
     * 都应该继续用它。
     *
     * @param labelOf 第 [index] 条的展示名（调用方决定要不要带 "1/8" 前缀）。
     * @param onStart 每条开始前回调（刷新进度条用）。
     * @param action 单条的实际动作，返回 true = 成功。
     * @param onError 单条失败时的回调（写日志用）；抛异常不会再中断整批。
     */
    suspend fun <T> run(
        items: List<T>,
        labelOf: (Int, T) -> String,
        onStart: (Int, Int, String) -> Unit = { _, _, _ -> },
        action: suspend (T) -> Boolean,
        onError: (Int, T, Throwable) -> Unit = { _, _, _ -> },
    ): Outcome {
        var ok = 0
        var failed = 0
        var firstError = ""
        items.forEachIndexed { index, item ->
            onStart(index, items.size, labelOf(index, item))
            try {
                if (action(item)) ok++ else failed++
            } catch (cancel: CancellationException) {
                // 用户离开页面 / 任务被替换：立刻结束，且不把剩下的条目算成失败。
                throw cancel
            } catch (t: Throwable) {
                failed++
                if (firstError.isEmpty()) {
                    firstError = t.javaClass.simpleName + ": " + (t.message ?: "-")
                }
                onError(index, item, t)
            }
        }
        return Outcome(ok, failed, firstError)
    }

    /**
     * 最多 [concurrency] 条同时执行，容错/计数/取消语义与 [run] 一致，但**完成顺序
     * 不保证**（进度回调会交错，调用方按「最后一次回调」显示即可）。
     *
     * 为什么要并发：网盘下载一条一条跑时下行带宽绝大多数时间喂不饱（每次都要重新
     * 握手 + 等服务端首字节）。两条并发就能把这段空转填上；再往上加收益递减，而且
     * 容易被网盘网关当成爬虫限流，所以调用方只给 2。
     *
     * [concurrency] <= 0 时按 1 处理（不会死锁）。
     */
    suspend fun <T> runConcurrent(
        items: List<T>,
        concurrency: Int,
        labelOf: (Int, T) -> String,
        onStart: (Int, Int, String) -> Unit = { _, _, _ -> },
        action: suspend (T) -> Boolean,
        onError: (Int, T, Throwable) -> Unit = { _, _, _ -> },
    ): Outcome = coroutineScope {
        val ok = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val firstError = AtomicReference("")
        val permits = Semaphore(concurrency.coerceAtLeast(1))
        items.mapIndexed { index, item ->
            async {
                permits.withPermit {
                    onStart(index, items.size, labelOf(index, item))
                    try {
                        if (action(item)) ok.incrementAndGet() else failed.incrementAndGet()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (t: Throwable) {
                        failed.incrementAndGet()
                        firstError.compareAndSet(
                            "",
                            t.javaClass.simpleName + ": " + (t.message ?: "-"),
                        )
                        onError(index, item, t)
                    }
                }
            }
        }.awaitAll()
        Outcome(ok.get(), failed.get(), firstError.get())
    }
}
