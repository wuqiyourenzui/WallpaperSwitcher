package com.wallpaperswitcher.engine

/**
 * WebDAV 相关的共享常量。
 *
 * 之前 `PROPFIND` 请求体和 `User-Agent` 在 [OnlineBrowser]、[OnlineProbe]、[OnlineFetcher]
 * 里各存一份，UA 一共四处、版本号还漂成了 1.1 / 1.2 —— 改一处忘三处。
 * 现在只在这里定义，其它地方引用。
 */
internal object WebDavProps {

    /**
     * `PROPFIND Depth:1` 请求体：体积、修改时间、类型、Content-Type。
     *
     * `getcontenttype` 是后加的：目录判断和"没有扩展名的媒体"都要靠它
     * （PikPak 这类网盘不一定给 resourcetype，只靠 href 结尾斜杠判断会把目录
     * 当文件过滤掉 —— 用户看到的就是"只显示视频、不显示文件夹"）。
     */
    const val PROPFIND_BODY: String =
        """<?xml version="1.0" encoding="utf-8"?>
        <D:propfind xmlns:D="DAV:"><D:prop>
          <D:getcontentlength/><D:getlastmodified/><D:resourcetype/>
          <D:getcontenttype/>
        </D:prop></D:propfind>"""

    /**
     * 精简版 `PROPFIND` 请求体：不要 `getcontenttype`。
     *
     * 给**超大目录**兜底用。PikPak 上一个上万项的目录用完整请求体时，网关会在传输
     * 中途把连接掐掉（客户端侧是 `IOException`，界面显示"网络不可达"），换小一点的
     * 请求体成功率明显更高；少一个字段不影响目录判断（`resourcetype` 还在）。
     */
    const val PROPFIND_BODY_LEAN: String =
        """<?xml version="1.0" encoding="utf-8"?>
        <D:propfind xmlns:D="DAV:"><D:prop>
          <D:getcontentlength/><D:getlastmodified/><D:resourcetype/>
        </D:prop></D:propfind>"""

    /** 部分网盘/网关按 UA 决定返回什么，保持统一的 Mozilla 前缀更稳。 */
    const val USER_AGENT: String = "Mozilla/5.0 (Linux; Android) WallpaperSwitcher/1.2"
}
