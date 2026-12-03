package com.wallpaperswitcher.ui.screens

import androidx.compose.material.icons.outlined.FolderShared
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.wallpaperswitcher.ui.theme.HiDims
import com.wallpaperswitcher.ui.theme.HiEmptyState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.OnlineSource
import com.wallpaperswitcher.viewmodel.WallpaperViewModel

/**
 * 底栏「WebDAV」页：网盘来源的**唯一**入口。
 *
 * 从「设置 → 在线壁纸源」搬出来是因为它已经不是一个"开关列表"：能浏览目录、能看图片
 * 和视频、能批量下载并设为壁纸，够得上一个顶层入口。内置源（Bing/NASA/图站）仍留在
 * 在线壁纸源里，两者互不影响。
 *
 * 顶层 tab 不注册返回处理：按返回键直接退出应用（与「设置」「订阅」一致 —— 否则会
 * 出现"按返回回到首页"的假返回）。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun WebDavScreen(
    viewModel: WallpaperViewModel,
    modifier: Modifier = Modifier,
    /**
     * 这一页是不是真的显示在最前面（由 TabSlot 传，见 WallpaperSwitcherApp）。
     *
     * 页面本身常驻组合，但预热网络不该跟着组合走：见下面 warmOnlineBrowseCache 的注释。
     */
    active: Boolean = true,
) {
    val sources by viewModel.customOnlineSources.collectAsStateWithLifecycle()
    // 一进这个页面就在后台把各源的根目录拉好（有缓存就跳过 / 静默刷新），
    // 这样点「浏览」时列表已经在内存/磁盘里，不用等联网。
    //
    // 只在**真的显示出来**之后才发：以前它在组合时无条件触发，而四个 Tab 启动即常驻
    // 组合 —— 冷启动第一秒就去连那些不可达的 SMB/WebDAV 源（runtime.log 里是 15s
    // 超时 ×3 的连续重试），跟首帧抢 CPU/网络。现在延迟 400ms 再发，页面进场那一帧
    // 已经画完了。
    androidx.compose.runtime.LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        kotlinx.coroutines.delay(400)
        viewModel.warmOnlineBrowseCache()
    }
    // 下载统计（条目数 / 占用）：来源集合变化时重算一次。
    val sourceStats by viewModel.onlineSourceStats.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(sources.map { it.id }) {
        viewModel.refreshOnlineSourceStats(sources.map { it.id })
    }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<OnlineSource?>(null) }
    var browsing by remember { mutableStateOf<OnlineSource?>(null) }

    val current = browsing
    if (current != null) {
        // 浏览网盘 = 本 Tab 的内容，不再套全屏 Dialog：系统底栏始终可见。
        OnlineBrowserDialog(
            viewModel = viewModel,
            source = current,
            onDismiss = { browsing = null },
            onEdit = {
                browsing = null
                editing = current
            },
            embedded = true,
        )
        return
    }


    // 新建 / 编辑也做成整页（embedded）：这是个七字段的表单，塞在对话框里时
    // 键盘一弹就把它顶出可视区，看着像"页面消失、一片空白"。
    val editTarget = editing
    if (adding || editTarget != null) {
        OnlineSourceEditDialog(
            viewModel = viewModel,
            source = editTarget,
            onDismiss = {
                adding = false
                editing = null
            },
            embedded = true,
        )
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        // 卡片与下面的说明之间用统一的分区间距（原来 8dp，和别的页不一致）。
        verticalArrangement = Arrangement.spacedBy(HiDims.SectionGap),
    ) {
        // 还没有来源时先给"空态 + 下一步"，而不是一行灰字（和首页/订阅/分组详情同一套）。
        if (sources.isEmpty()) {
            HiEmptyState(
                title = stringResource(R.string.online_netdisk_none),
                hint = stringResource(R.string.online_netdisk_empty_hint),
                icon = Icons.Outlined.Cloud,
                actionLabel = stringResource(R.string.online_netdisk_add),
                onAction = { adding = true },
                modifier = Modifier.padding(top = 32.dp, bottom = 8.dp),
            )
        }
        SettingsSection(title = stringResource(R.string.online_netdisk_section)) {
            sources.forEach { source ->
                // 副标题直接给"协议 + 地址"：一排来源都是同一个"浏览网盘"提示时，
                // 根本分不清哪个是 NAS 的 SMB、哪个是坚果云的 WebDAV。
                val isSmb = source.type == com.wallpaperswitcher.data.OnlineSource.TYPE_SMB
                SettingsClickableItem(
                    // 协议不同用不同图标：网盘（云）vs 局域网共享（文件夹）。
                    icon = if (isSmb) Icons.Outlined.FolderShared else Icons.Outlined.Cloud,
                    title = source.name.ifBlank {
                        source.webdavUrl.trim().removeSuffix("/")
                    },
                    subtitle = buildString {
                        append(if (isSmb) "SMB" else "WebDAV")
                        append(" · ")
                        append(source.webdavUrl.trim().removeSuffix("/"))
                        // 「12 项 · 1.2 GB」：已下载到本机的内容统计（见 refreshOnlineSourceStats）。
                        val stat = sourceStats[source.id]
                        if (stat != null && stat.items > 0) {
                            append(" · ")
                            append(stat.items)
                            append(" 项")
                            if (stat.bytes > 0L) {
                                append(" · ")
                                append(formatSize(stat.bytes))
                            }
                        }
                    },
                    onClick = { browsing = source },
                    trailing = {
                        // 编辑入口（以前要先点进浏览页再点编辑，多一步且不好找）。
                        androidx.compose.material3.IconButton(onClick = { editing = source }) {
                            Icon(
                                androidx.compose.material.icons.Icons.Outlined.Edit,
                                contentDescription = stringResource(R.string.online_netdisk_edit_title),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    },
                )
                androidx.compose.material3.Divider(
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
            SettingsClickableItem(
                icon = Icons.Outlined.Add,
                title = stringResource(R.string.online_netdisk_add),
                onClick = { adding = true },
            )
        }
        Text(
            text = stringResource(R.string.webdav_tip),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
    }

}
