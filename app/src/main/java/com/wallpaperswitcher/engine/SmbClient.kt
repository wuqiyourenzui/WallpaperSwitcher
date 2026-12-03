package com.wallpaperswitcher.engine

import java.io.File
import java.util.Properties
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile

/**
 * SMB/CIFS（网上邻居）客户端：**只做两件事** —— 列一层目录、把文件流式下载下来。
 *
 * 设计取舍：
 *  - 用 jcifs-ng（jcifs 的维护分支）。它的 `SmbFile` 和 `java.io.File` 同形，
 *    SMB2 走 `enableSMB2`；比 smbj 少一层"会话/共享/句柄"的对象管理，接进现有
 *    「来源 → 浏览 → 缓存 → 下载入组」链路只要这一层。
 *  - **不缓存连接**：SMB 的会话会因 NAS 休眠/网络切换而失效，复用反而要处理过期。
 *    目录列表本身已经有磁盘缓存（[OnlineBrowseCache]），重复打开不会再连。
 *  - 超时全部交给 jcifs 的 `soTimeout`/`responseTimeout`：断线的 NAS 最多耗一次
 *    超时，不会把浏览界面挂死。
 *
 * URI 形态：`smb://host/share/sub/dir/`（目录带尾部斜杠，和 WebDAV 的 href 习惯一致）。
 */
internal object SmbClient {

    const val SCHEME = "smb://"

    /** 连接/读超时：NAS 休眠唤醒通常 3~8s，20s 足够且不会让人等太久。 */
    private const val TIMEOUT_MS = 20_000

    private const val COPY_BUFFER = 64 * 1024

    /** 一层目录里的原始条目（还没映射成浏览页的 Entry）。 */
    data class RawEntry(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modifiedMs: Long,
    )

    class SmbBrowseException(val reason: String) : Exception(reason)

    /** 这个 URL 是不是 SMB（其它协议一律返回 false，交回原有链路）。 */
    fun isSmb(url: String?): Boolean =
        url != null && url.trim().startsWith(SCHEME, ignoreCase = true)

    /**
     * 规范化来源地址：`smb://host/share[/sub]` → 末尾补 `/`。
     *
     * host 或 share 缺失、出现别的 scheme 时返回 null（界面会显示 bad_url）。
     */
    fun normalizeBase(url: String): String? {
        val trimmed = url.trim()
        if (!isSmb(trimmed)) return null
        val parts = trimmed.substring(SCHEME.length)
            .split('/')
            .filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val sb = StringBuilder(SCHEME)
        sb.append(parts[0]).append('/').append(parts[1]).append('/')
        if (parts.size > 2) sb.append(parts.drop(2).joinToString("/")).append('/')
        return sb.toString()
    }

    /** `base` + 相对路径 → 目录 URL（保证尾部斜杠）。 */
    fun childUrl(base: String, path: String): String {
        val normalizedBase = normalizeBase(base) ?: return base
        val rel = path.trim().trim('/')
        return if (rel.isEmpty()) normalizedBase else normalizedBase + rel + "/"
    }

    /**
     * 给需要自己建句柄的调用方（[SmbDataSource]）复用同一个 jcifs 上下文。
     */
    fun cifsContext(user: String, password: String): CIFSContext = context(user, password)

    /**
     * 建一个 jcifs 上下文。
     *
     * 用户名支持 `DOMAIN\user` 或 `user@domain`；空用户名 = 匿名（guest）。
     */
    private fun context(user: String, password: String): CIFSContext {
        val props = Properties().apply {
            setProperty("jcifs.smb.client.enableSMB2", "true")
            setProperty("jcifs.smb.client.disableSMB1", "true")
            setProperty("jcifs.smb.client.useSMB2Negotiation", "true")
            setProperty("jcifs.smb.client.responseTimeout", TIMEOUT_MS.toString())
            setProperty("jcifs.smb.client.soTimeout", TIMEOUT_MS.toString())
            // 内网小规模：把 NetBIOS 名字缓存住，避免每次连接先广播查询。
            setProperty("jcifs.netbios.cachePolicy", "120")
            // 家用 NAS 不用 DFS，关掉少一次协商。
            setProperty("jcifs.smb.client.dfs.disabled", "true")
        }
        val base = BaseContext(PropertyConfiguration(props))
        val raw = user.trim()
        if (raw.isEmpty()) {
            return if (password.isEmpty()) base.withAnonymousCredentials()
            else base.withCredentials(NtlmPasswordAuthenticator("", "", password))
        }
        val domain = when {
            raw.contains('\\') -> raw.substringBefore('\\')
            raw.contains('@') -> raw.substringAfter('@')
            else -> ""
        }
        val account = when {
            raw.contains('\\') -> raw.substringAfter('\\')
            raw.contains('@') -> raw.substringBefore('@')
            else -> raw
        }
        return base.withCredentials(NtlmPasswordAuthenticator(domain, account, password))
    }

    /**
     * 列一层目录。
     *
     * @param baseUrl 已规范化的 `smb://host/share/`（[normalizeBase] 的产物）
     * @param path 相对共享根的目录路径（`""` = 共享根；`"a/b/"` 也可以）
     * @return 目录在前、按名字排序的条目；隐藏项（`.` 开头）已过滤
     */
    fun list(baseUrl: String, path: String, user: String, password: String): List<RawEntry> {
        val ctx = context(user, password)
        val url = childUrl(baseUrl, path)
        val children = try {
            val dir = SmbFile(url, ctx)
            // 认证失败可能发生在 exists()/isDirectory()（不只是 listFiles），
            // 所以整段都要映射成稳定的 reason：界面显示"连接失败：auth"。
            if (!dir.exists()) throw SmbBrowseException("not_found")
            if (!dir.isDirectory) throw SmbBrowseException("not_a_directory")
            dir.listFiles() ?: emptyArray()
        } catch (e: jcifs.smb.SmbAuthException) {
            throw SmbBrowseException("auth")
        } catch (e: jcifs.smb.SmbException) {
            throw SmbBrowseException("network")
        }
        val out = ArrayList<RawEntry>(children.size)
        for (child in children) {
            val name = child.getName().trimEnd('/')
            if (name.isEmpty() || name == "." || name == "..") continue
            // 隐藏文件（`.DS_Store`、`.snapshot` 之类）不进列表。
            if (name.startsWith(".")) continue
            val isDir = child.isDirectory
            out.add(
                RawEntry(
                    name = name,
                    isDir = isDir,
                    size = if (isDir) 0L else runCatching { child.length() }.getOrDefault(0L),
                    modifiedMs = runCatching { child.lastModified() }.getOrDefault(0L),
                )
            )
        }
        // 目录在前、同类按名字排序：浏览页的"目录/媒体"分组顺序因此稳定。
        out.sortWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
        return out
    }

    /**
     * 把 [url] 流式下载到 [sink]（调用方给的是临时文件，成功后自己改名）。
     *
     * 护栏与 WebDAV 下载一致：
     *  - `maxBytes > 0` 时超限立刻中止（图片 100MB / 视频不限）；
     *  - 服务端给了长度就必须下满，否则按"不完整"报错——半截视频存下来会变成
     *    黑屏但有声音。
     */
    fun download(
        url: String,
        user: String,
        password: String,
        sink: File,
        maxBytes: Long,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        /** 可选：边下边算内容摘要（入库去重键），省一遍读盘。 */
        digest: java.security.MessageDigest? = null,
    ) {
        val ctx = context(user, password)
        val file = SmbFile(url, ctx)
        if (!file.exists()) throw SmbBrowseException("not_found")
        val total = runCatching { file.length() }.getOrDefault(0L)
        if (maxBytes > 0 && total > maxBytes) throw SmbBrowseException("too_large")
        file.openInputStream().use { input ->
            sink.outputStream().use { output ->
                val buffer = ByteArray(COPY_BUFFER)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    digest?.update(buffer, 0, read)
                    done += read
                    if (maxBytes > 0 && done > maxBytes) throw SmbBrowseException("too_large")
                    onProgress(done, if (total > 0) total else 0L)
                }
                output.flush()
                if (total > 0 && done != total) throw SmbBrowseException("incomplete")
            }
        }
    }
}
