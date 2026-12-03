package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.OnlineSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 把 SMB 目录映射成浏览页统一的 [OnlineBrowser.Entry]。
 *
 * 浏览页、目录缓存（含磁盘持久化与预热）、下载入组都只认 [OnlineBrowser.Entry]，
 * 所以「SMB 支持」实际上只需要这一层映射 —— UI 与缓存一行代码都不用改。
 *
 * 路径约定（与 WebDAV 一致）：
 *  - [Entry.path] 是**相对来源根**的路径，目录带尾部 `/`；
 *  - [Entry.url] 是可直接下载的绝对地址（`smb://host/share/...`）。
 */
internal object SmbBrowser {

    /** 视频扩展名（与 [MediaTypes.supportedExtensions] 里的视频部分保持一致）。 */
    private val VIDEO_EXTENSIONS =
        setOf("mp4", "mkv", "webm", "avi", "mov", "3gp", "m4v")

    /** 列一层目录。失败抛 [SmbClient.SmbBrowseException]（reason: bad_url / not_found / auth …）。 */
    suspend fun list(
        source: OnlineSource,
        password: String,
        path: String,
    ): List<OnlineBrowser.Entry> = withContext(Dispatchers.IO) {
        val base = SmbClient.normalizeBase(source.webdavUrl)
            ?: throw SmbClient.SmbBrowseException("bad_url")
        // 来源里配置的子目录（"目录"字段）+ 当前浏览路径
        val configured = source.webdavPath.trim().trim('/')
        val current = path.trim().trim('/')
        val dirRel = listOf(configured, current)
            .filter { it.isNotEmpty() }
            .joinToString("/")
        val raw = SmbClient.list(base, dirRel, source.username, password)
        raw.map { entry ->
            val relPath = if (current.isEmpty()) entry.name else "$current/${entry.name}"
            val fullPath = if (dirRel.isEmpty()) entry.name else "$dirRel/${entry.name}"
            OnlineBrowser.Entry(
                name = entry.name,
                displayName = entry.name,
                path = "/" + relPath + if (entry.isDir) "/" else "",
                isDir = entry.isDir,
                size = entry.size,
                modifiedMs = entry.modifiedMs,
                mediaType = mediaTypeOf(entry.name, entry.isDir),
                url = base + fullPath + if (entry.isDir) "/" else "",
            )
        }
    }

    /** 按扩展名判断媒体类型（SMB 没有 content-type 可用）；目录与非媒体返回空串。 */
    fun mediaTypeOf(name: String, isDir: Boolean): String {
        if (isDir) return ""
        // 压缩包：列表里显示（点进去看包内条目），但不是可下载的媒体。
        if (OnlineArchive.looksLikeArchive(name)) return MediaTypes.ARCHIVE
        val ext = OnlineSourceRules.mediaExtension(name, null, includeVideos = true) ?: return ""
        return when {
            ext == "gif" -> MediaTypes.GIF
            ext in VIDEO_EXTENSIONS -> MediaTypes.VIDEO
            else -> MediaTypes.IMAGE
        }
    }
}
