package com.wallpaperswitcher.engine

import java.util.concurrent.TimeUnit
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

/**
 * 给 Coil（缩略图）用的 HTTP 客户端。
 *
 * 浏览网盘目录时，网格里每一张缩略图都是一次 **完整的原图 GET**（WebDAV 没有缩略图
 * 接口，Coil 的 `.size(px)` 只影响解码尺寸，不影响下载量）。所以一次翻屏就是好几个
 * MB，链路一慢就表现为"内容一直转圈"。这个客户端做三件事：
 *
 *  1. **复用连接**：沿用 [OnlineFetcher.webDavHttpClient] 的 HTTP/1.1 + 保活池，
 *     一连串缩略图只需要一次 TCP + TLS 握手（PikPak 在 Cloudflare 后面，握手本身就
 *     占掉大头）；
 *  2. **限制并发**：同时最多 3 个请求打到同一台服务器。放开并发不但抢不满带宽，
 *     反而更容易触发网盘网关的限流（前面 122 张图只下一半就是这个坑）；
 *  3. **短超时**：缩略图拿不到就显示图标，不该拖住整个网格 —— 连接 15s / 读取 30s
 *     就够了，比目录列表宽松不到哪去。
 */
internal object OnlineImageHttp {

    /** 同 host 并发上限：够填满慢链路，又不至于被当爬虫。 */
    private const val MAX_REQUESTS_PER_HOST = 3
    private const val MAX_REQUESTS = 6
    private const val CONNECT_TIMEOUT_SECONDS = 15L
    private const val READ_TIMEOUT_SECONDS = 30L
    private const val CALL_TIMEOUT_SECONDS = 60L

    private val dispatcher = Dispatcher().apply {
        maxRequests = MAX_REQUESTS
        maxRequestsPerHost = MAX_REQUESTS_PER_HOST
    }

    val client: OkHttpClient by lazy {
        OnlineFetcher.webDavHttpClient().newBuilder()
            .dispatcher(dispatcher)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}
