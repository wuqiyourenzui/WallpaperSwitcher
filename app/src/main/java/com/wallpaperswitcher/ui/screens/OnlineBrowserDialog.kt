@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    // PullToRefreshBox（下拉刷新）到 1.3 仍是实验 API。
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.wallpaperswitcher.ui.screens

import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.ViewList
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import com.wallpaperswitcher.ui.theme.HiButton
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.outlined.Add
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.ImageNotSupported
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Divider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.OnlineSource
import com.wallpaperswitcher.engine.MediaTypes
import com.wallpaperswitcher.engine.OnlineBrowser
import com.wallpaperswitcher.viewmodel.WallpaperViewModel
import kotlinx.coroutines.launch

/**
 * 网盘浏览页：文件夹一行行、媒体两列缩略图网格（格子大一点，比三列好看清）。
 *
 * 三种用法：
 *  - **点媒体**：在线观看（不下载，见 OnlineMediaViewerDialog）；
 *  - **勾选媒体** + 底部「下载所选」：批量下载进壁纸库；
 *  - **文件夹右侧的 ▶**：递归下载整个文件夹（有层数/条数上限）。
 *
 * 缩略图走 Coil + Basic 认证头在线加载（磁盘缓存命中就不重复拉），**不写入壁纸库**；
 * 视频没有先帧解码器（Coil 未注册 VideoFrameDecoder），所以视频格子显示摄像机图标 +
 * 尺寸，点开才真正播放。
 */
@Composable
internal fun OnlineBrowserDialog(
    viewModel: WallpaperViewModel,
    source: OnlineSource,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    /** true = 直接作为页面内容渲染（WebDAV 页内联，系统底栏保持可见）。 */
    embedded: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val viewMode by viewModel.webdavViewMode.collectAsStateWithLifecycle()
    val entrySortToken by viewModel.webdavEntrySort.collectAsStateWithLifecycle()
    val showHidden by viewModel.webdavShowHidden.collectAsStateWithLifecycle()
    // 排序拆成「字段 + 方向」两个入口（见 BrowserHeaderBar）：以前菜单里是 7 项
    // （默认顺序 + 三个字段 × 两个方向），翻起来长、还容易点错行。
    // 面包屑从来源配置的目录开始，别让用户从服务器根目录点下来。
    val configSegments = remember(source.id) {
        // SMB 来源：共享名已经写在地址里，用户再填进"目录"会拼成共享内的 `图片/图片`，
        // 起始路径就指向一个不存在的子目录。这里统一摘掉重复前缀。
        val configuredPath = if (com.wallpaperswitcher.engine.SmbClient.isSmb(source.webdavUrl)) {
            com.wallpaperswitcher.engine.SmbClient.normalizeSubPath(source.webdavUrl, source.webdavPath)
        } else {
            source.webdavPath.trim('/')
        }
        configuredPath.split('/').filter { it.isNotBlank() }
    }
    val pathStack = remember(source.id) { mutableStateListOf(*configSegments.toTypedArray()) }
    // 「返回」最多退到配置目录这一层：退过头会让后续请求丢掉 /夸克 前缀（实测 404）。
    val floor = configSegments.size
    val path = pathStack.joinToString("/")
    var entries by remember { mutableStateOf<List<OnlineBrowser.Entry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }
    // 「多选」开关：开启后文件夹与媒体格子都出现勾选框，可一起"添加到分组"。
    var selecting by remember { mutableStateOf(false) }
    // 下载全部走后台（viewModelScope）：页面里不再保留"正在下载"状态，
    // 以前它一旦没被复位就会把文件夹点击全部挡掉（用户报的"返回后点文件夹没反应"）。
    var done by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    var currentName by remember { mutableStateOf("") }
    var busyName by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    /** 缩略图/查看器共用的认证头（WebDAV Basic）。 */
    var authHeaders by remember(source.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    /** 查看器打开的媒体列表（null = 没打开）与起始下标。 */
    var viewing by remember { mutableStateOf<List<OnlineBrowser.Entry>?>(null) }
    var viewStart by remember { mutableStateOf(0) }
    var viewHeaders by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    /** 正在为哪些项选目标分组（null = 没在选）；单选/多选共用这一条路径。 */
    var pickEntries by remember { mutableStateOf<List<OnlineBrowser.Entry>?>(null) }
    var applying by remember { mutableStateOf(false) }
    /** 正在添加到分组的那一项 + 下载进度（字节, 总字节）。 */
    /** 分组选择器里「新建分组」的输入框状态。 */
    var creatingGroup by remember { mutableStateOf(false) }
    var newGroupName by remember { mutableStateOf("") }
    /**
     * 网格一次先渲染多少项：WebDAV 一层可能有上千项，一次性建 2000 个 Coil 请求会让
     * 首屏很卡。滚到底点「加载更多」再放一批（这不是服务端分页，只控制渲染量）。
     */
    var showLimit by remember(path, query) { mutableStateOf(GRID_PAGE) }
    /**
     * 当前 [entries] 属于哪个路径。
     *
     * 用途：返回上一级时，`path` 先变、数据晚一拍才到 —— 中间那一帧画的是**子目录**的
     * 列表，滚动位置恢复会按父目录记的下标去滚这份"别人的"列表，滚完把标记清掉，
     * 等真数据来了就没人再恢复了，于是"退出一层就跳回顶部"。
     */
    var loadedPath by remember(source.id) { mutableStateOf<String?>(null) }
    /**
     * 当前正在看的压缩包（null = 普通目录）。
     *
     * 包内条目不是服务端目录，不能走 PROPFIND：它们由
     * [com.wallpaperswitcher.engine.OnlineArchive] 读中央目录得到，
     * 所以单独用这个状态区分「在包里」和「在目录里」。
     */
    var insideArchive by remember(source.id) { mutableStateOf<OnlineBrowser.Entry?>(null) }
    /** 压缩包密码（ZipCrypto）：同一包内输一次，导入勾选条目时复用。 */
    var archivePassword by remember(source.id) { mutableStateOf("") }
    var passwordDialogOpen by remember { mutableStateOf(false) }
    /** 等密码确认后要继续的那批导入（条目 + 目标分组）。 */
    var pendingArchiveAdd by remember {
        mutableStateOf<Pair<List<OnlineBrowser.Entry>, Long>?>(null)
    }
    /** 上一次密码校验失败：对话框保留输入内容，只多一行红字。 */
    var passwordError by remember { mutableStateOf(false) }
    var verifyingPassword by remember { mutableStateOf(false) }
    /** 密码已验证通过后才显示的缩略图版本号（用于触发重新加载）。 */
    var thumbGeneration by remember { mutableStateOf(0) }
    // 每个目录的列表缓存：进出目录不再重拉（网盘拉一次目录常常要几百毫秒）。
    val listingCache = remember(source.id) { mutableMapOf<String, List<OnlineBrowser.Entry>>() }
    /**
     * 从搜索结果点进某个目录时，记下"搜索是在哪一层发起的"以及当时的搜索词：
     * 退回那一层时把搜索结果一起还原（用户要的"返回还是搜索结果"）。
     */
    var searchResumePath by remember(source.id) { mutableStateOf<String?>(null) }
    var searchResumeQuery by remember(source.id) { mutableStateOf("") }

    /** 下拉刷新进行中（指示器由 PullToRefreshBox 画）。 */
    var refreshing by remember { mutableStateOf(false) }

    /**
     * 全盘搜索：索引里存的是**整个来源**（配置目录及所有子目录）的条目，
     * 输入框只在本地做子串过滤 —— 所以敲字即出结果，不发请求。
     */
    val onlineIndexMap by viewModel.onlineIndex.collectAsStateWithLifecycle()
    val onlineIndex = onlineIndexMap[source.id]
    val searching = query.isNotBlank()
    /**
     * 搜索范围：当前所在的这一层**及其所有子目录**（不是整个来源）。
     *
     * 在子目录里搜时，用户要找的就是这棵树里的东西；范围小一两个数量级，
     * 索引爬得快，结果也更符合预期（不会冒出别的文件夹里的同名图）。
     */
    val searchScope = if (path.isEmpty()) "/" else "/$path"
    val searchScopePrefix = if (searchScope == "/") "/" else "$searchScope/"
    val searchResults = remember(onlineIndex?.entries, entries, query, searchScopePrefix) {
        val needle = query.trim()
        if (needle.isEmpty()) {
            emptyList()
        } else {
            // 索引 + **当前这一层已经拉到的列表**：后者是眼前这屏，不该等索引爬过来
            // 才出现在搜索结果里（用户的"搜到就显示"）。
            (onlineIndex?.entries.orEmpty() + entries)
                .distinctBy { it.path }
                .filter { it.path.startsWith(searchScopePrefix) }
                .filter { it.displayName.contains(needle, ignoreCase = true) }
                // 目录在前，同类按名字；结果跨目录，所以再按路径兜底排序保证稳定。
                .sortedWith(compareBy({ !it.isDir }, { it.displayName.lowercase() }, { it.path }))
        }
    }
    // 结果列表有自己的滚动状态：退出搜索时浏览列表的 LazyGridState 一行没动过，
    // 天然回到"进入搜索前"的位置。
    val searchGridState = remember(source.id) {
        androidx.compose.foundation.lazy.grid.LazyGridState()
    }
    // 进目录就**后台预建**这一层（及子目录）的索引：等你点搜索框时，
    // 结果基本已经在本地了。计费网络 / 已有别的爬取在跑时这一步会自动跳过 V/M 里的
    // prefetch 分支，不会偷偷费流量。
    LaunchedEffect(source.id, searchScope, insideArchive) {
        // 压缩包里没有"子目录"可索引：跳过预热，别为一个不存在的目录白爬。
        if (insideArchive == null) {
            viewModel.ensureOnlineIndex(source.id, searchScope, prefetch = true)
        }
    }
    // 真开始搜索时再"补一次"（预建可能被跳过：计费网络、或当时已有别的爬取在跑）。
    LaunchedEffect(searching, searchScope) {
        if (searching) viewModel.ensureOnlineIndex(source.id, searchScope)
    }

    // 目录滚动位置：返回上一级时回到原来的位置，而不是跳回顶部。
    //
    // 只在 path 变化时 scrollToItem 是**不够的**：加载分支（"正在读取目录…"）期间没有
    // 网格，此时 scrollToItem 打到空列表上会被夹到 0；目录命中缓存时 loading 的
    // true→false 又可能被合并，之后不会再有重试。所以改成"数据到位后再恢复一次"。
    // 每个目录**一个** LazyGridState（网格/列表各自一份）：
    // 返回上一级时复用当时那个 state，位置天然就在原处 —— 不依赖 scrollToItem，
    // 也就没有"数据晚一拍 / 记录被覆盖 / 被夹到 0"这些时序坑。
    // 第一次进某个目录时新建 state，自然从顶部开始。
    val gridStates = remember(source.id) {
        mutableMapOf<String, androidx.compose.foundation.lazy.grid.LazyGridState>()
    }
    // 位置按「目录 + 视图模式」分开存：网格 2 列与列表 1 列的行高/条目结构不同，
    // 混用同一下标会让列表模式回不到原位；同时记录格内偏移，避免"停在原位置上方"。
    val posKey = "$path|$viewMode"
    val gridState = gridStates.getOrPut(posKey) {
        androidx.compose.foundation.lazy.grid.LazyGridState()
    }

    LaunchedEffect(source.id) {
        authHeaders = viewModel.onlineMediaHeaders(source.id)
    }
    // SMB 视频播放要拿已解密口令建 DataSource；只在 SMB 来源上解一次。
    var smbPassword by remember(source.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(source.id) {
        if (source.type == com.wallpaperswitcher.data.OnlineSource.TYPE_SMB) {
            smbPassword = viewModel.onlineSourcePassword(source.id)
        }
    }
    // 磁盘缓存命中后 ViewModel 在后台静默刷新：内容真的变了才通知，这里把
    // "当前正在看的那一页"画成新列表（同时更新本次会话的目录缓存）。
    var refreshed by remember(source.id) {
        mutableStateOf<Pair<String, List<OnlineBrowser.Entry>>?>(null)
    }
    LaunchedEffect(source.id) {
        viewModel.browseRefreshed.collect { event ->
            if (event.sourceId != source.id) return@collect
            val p = event.path.removePrefix("/")
            listingCache[p] = event.entries
            refreshed = p to event.entries
        }
    }
    LaunchedEffect(path, refreshed) {
        val update = refreshed ?: return@LaunchedEffect
        if (update.first == path) {
            entries = update.second
            loadedPath = path
            error = null
        }
    }
    LaunchedEffect(path, insideArchive) {
        // 压缩包：条目来自中央目录（OnlineArchive），不是服务端目录列表。
        val archive = insideArchive
        if (archive != null) {
            val key = "${archive.path}#"
            error = null
            val cachedArchive = listingCache[key]
            if (cachedArchive != null) {
                entries = cachedArchive
                loadedPath = path
                loading = false
                return@LaunchedEffect
            }
            loading = true
            val result = viewModel.listArchiveEntries(source.id, archive)
            if (result.isSuccess) {
                val list = result.getOrDefault(emptyList())
                listingCache[key] = list
                entries = list
                error = null
                // 加密包：进包就要求输入密码（否则缩略图/查看/添加全都会失败）。
                if (list.any { it.encrypted } && archivePassword.isBlank()) {
                    passwordError = false
                    passwordDialogOpen = true
                }
            } else {
                entries = emptyList()
                error = result.exceptionOrNull()?.message ?: "archive"
            }
            loadedPath = path
            loading = false
            return@LaunchedEffect
        }
        error = null
        val cached = listingCache[path]
        if (cached != null) {
            // 回来过的目录：先用缓存立刻画出（滚动位置恢复才跟得上、也不会闪一下"读取中"）。
            entries = cached
            loadedPath = path
            loading = false
            // 缓存可能是几分钟前的：静默刷新一次，变了才替换。
            val fresh = viewModel.browseOnlineSource(source.id, "/" + path)
            val list = fresh.getOrNull()
            if (list != null && list != cached) {
                listingCache[path] = list
                if (path == (if (pathStack.isEmpty()) "" else pathStack.joinToString("/"))) {
                    entries = list
                }
            } else if (fresh.isFailure) {
                // 刷新失败就继续用缓存，不打断用户。
                error = null
            }
            return@LaunchedEffect
        }
        loading = true
        val result = viewModel.browseOnlineSource(source.id, "/" + path)
        if (result.isSuccess) {
            val list = result.getOrDefault(emptyList())
            listingCache[path] = list
            entries = list
        } else {
            entries = emptyList()
            error = result.exceptionOrNull()?.message ?: "network"
        }
        loadedPath = path
        loading = false
    }

    /**
     * 下拉刷新：忽略缓存重拉当前这一层。
     *
     * 成功：替换列表 + 更新本页目录缓存（退出去再进来也不会退回旧内容）。
     * 失败：保留眼前的列表，只在底部提示一行 —— 网络抖一下不该让内容凭空消失。
     */
    fun refreshCurrentFolder() {
        if (refreshing) return
        val archive = insideArchive
        if (archive != null) {
            // 包内列表不是目录：重读一次中央目录（不走 PROPFIND）。
            refreshing = true
            scope.launch {
                listingCache.remove("${archive.path}#")
                val result = viewModel.listArchiveEntries(source.id, archive)
                val list = result.getOrNull()
                if (list != null) {
                    listingCache["${archive.path}#"] = list
                    entries = list
                    loadedPath = path
                    error = null
                    message = null
                } else {
                    message = "refresh_failed"
                }
                refreshing = false
            }
            return
        }
        refreshing = true
        scope.launch {
            val result = viewModel.refreshOnlineFolder(source.id, "/" + path)
            val list = result.getOrNull()
            if (list != null) {
                listingCache[path] = list
                entries = list
                loadedPath = path
                error = null
                message = null
            } else {
                message = "refresh_failed"
            }
            refreshing = false
        }
    }


    /** 在线观看：打开当前目录的媒体列表（像 OpenList 那样可左右滑）。只取认证头，不下载。 */
    val visible = entries.filter { e ->
        // 点开头的是隐藏项（.piko / .thumbnails / .recycle…）：默认不显示，
        // 免得一层壁纸目录里混进客户端自己的系统目录；「更多」里可以切回。
        val shownByVisibility = showHidden || !isHiddenEntryName(e.name, e.displayName)
        val shownByQuery = query.isBlank() ||
            e.displayName.contains(query.trim(), ignoreCase = true)
        shownByVisibility && shownByQuery
    }
    // 目录内容的排序（默认服务端顺序；目录恒在文件前）。
    val sortedVisible = remember(visible, entrySortToken) {
        com.wallpaperswitcher.data.OnlineEntrySorter.sort(
            visible,
            com.wallpaperswitcher.data.OnlineEntrySort.parse(entrySortToken),
        )
    }
    val folders = sortedVisible.filter { it.isDir }

    val media = sortedVisible.filter { !it.isDir }

    /**
     * ③「只加载看得见的格子」用的可见 key 集合。
     *
     * LazyGrid 会提前组合一两项缓冲，快速划过时那些格子也会发起缩略图请求，把
     * 3 个并发槽和那 2~3 MB/s 的带宽占住 —— 真正看得见的那几张反而排在后面转圈。
     * 用 derivedStateOf 包住 layoutInfo：滚动时只有集合**内容**变化才触发重组，
     * 不会每帧拖着整页重画。
     */
    val visibleKeys by remember(gridState) {
        derivedStateOf { gridState.layoutInfo.visibleItemsInfo.mapTo(HashSet()) { it.key } }
    }

    /** 进入压缩包（只读中央目录，不解压、不整包下载）。 */
    fun openArchive(entry: OnlineBrowser.Entry) {
        if (!com.wallpaperswitcher.engine.OnlineArchive.isSupported(entry.displayName)) {
            message = "archive_unsupported"
            return
        }
        // 包内列表是另一套数据源：搜索词、勾选、选择态都清掉，免得带回上一层。
        query = ""
        selected.clear()
        selecting = false
        message = null
        archivePassword = ""
        insideArchive = entry
    }

    fun openViewer(entry: OnlineBrowser.Entry) {
        // 下载已改后台（viewModelScope），这里不再因为"正在下载"而挡住打开操作。
        message = null
        // 搜索结果里的条目不在当前目录的 media 里：用搜索结果当翻页数据源，
        // 否则 indexOfFirst 返回 -1 → 会打开当前目录的第一张（老 bug）。
        val hits = if (searching) searchResults.filter { it.isMedia } else emptyList()
        // 压缩包也在 media 里（要显示），但查看器只能左右滑图片/视频。
        val playable = media.filter { it.isMedia }
        val list = when {
            playable.any { it.path == entry.path } -> playable
            hits.any { it.path == entry.path } -> hits
            else -> listOf(entry)
        }
        viewStart = list.indexOfFirst { it.path == entry.path }.coerceAtLeast(0)
        scope.launch {
            viewHeaders = viewModel.onlineMediaHeaders(source.id)
            viewing = list
        }
    }

    /** 点一个非目录条目：压缩包 → 进去看包内条目；媒体 → 打开查看器。 */
    fun openEntry(entry: OnlineBrowser.Entry) {
        if (entry.mediaType == MediaTypes.ARCHIVE) {
            openArchive(entry)
            return
        }
        if (entry.archivePath.isNotEmpty()) {
            // 包内条目：点开查看器，查看器会先把它解到缓存文件再显示。
            openViewer(entry)
            return
        }
        openViewer(entry)
    }

    /** 「添加到分组」（查看器单选 / 列表多选共用）：逐项下载入库到所选分组。 */
    fun addToGroup(targets: List<OnlineBrowser.Entry>, groupId: Long) {
        if (applying || targets.isEmpty()) return
        // 包内条目走"按需取条目"的导入；普通条目仍然走原来的下载入组。
        val fromArchive = targets.filter { it.archivePath.isNotEmpty() }
        val plain = targets.filter { it.archivePath.isEmpty() }
        val archive = insideArchive
        // 链路日志：用户抱怨"点了没反应"时，先确认这一行有没有出现，
        // 以及 archive / groupId 是不是空 —— 少了它只能靠猜。
        com.wallpaperswitcher.util.AppLog.d(
            "OnlineBrowserDialog",
            "addToGroup: total=${targets.size} fromArchive=${fromArchive.size} " +
                "plain=${plain.size} groupId=$groupId " +
                "insideArchive=${archive?.displayName ?: "null"}",
        )
        if (fromArchive.isNotEmpty() && archive != null) {
            // 加密包（ZipCrypto）：没有密码就先要一个，确认后自动接着导入，
            // 不用让用户再去点一次「添加到分组」。
            if (fromArchive.any { it.encrypted } && archivePassword.isBlank()) {
                pendingArchiveAdd = fromArchive to groupId
                passwordDialogOpen = true
                selecting = false
                selected.clear()
                return
            }
            viewing = null
            viewModel.importArchiveEntriesToGroup(
                source.id, archive, fromArchive, groupId,
                archivePassword.ifBlank { null },
            )
        }
        if (plain.isEmpty()) {
            selecting = false
            selected.clear()
            return
        }
        val targets = plain
        // 立刻收起查看器：进度框盖在浏览页上，加完就停在"当前目录"。
        viewing = null
        // 交给 ViewModel 跑：协程挂在 viewModelScope 上，退出浏览页/切 Tab 也不会
        // 被取消（以前用 rememberCoroutineScope，一关页面下载就断）。
        viewModel.importOnlineToGroup(source.id, targets, groupId)
        // 加完立刻退出「全选」模式、清空勾选（用户要求）：回来后是干净的浏览态。
        selecting = false
        selected.clear()
    }

    /** 批量下载一组条目（多选 / 整个文件夹）：全在后台跑，进度显示在分组详情页。 */
    fun downloadAll(targets: List<OnlineBrowser.Entry>) {
        if (targets.isEmpty()) return
        message = null
        // 不再用页面自己的 scope：改用 viewModelScope 的入口，离开浏览页也不会中断，
        // 进度条由「分组详情 → 添加壁纸下面」那条显示（见 GroupDetailScreen）。
        viewModel.importOnlineEntriesBackground(source.id, targets)
    }

    /** 包内条目的缩略图（解一次落盘缓存，命中就直接用文件）。 */
    suspend fun archiveThumb(entry: OnlineBrowser.Entry): java.io.File? {
        val archive = insideArchive ?: return null
        if (archivePassword.isBlank()) return null
        return viewModel.archiveThumbnail(source.id, archive, entry.name, archivePassword)
    }


    /**
     * 返回一层。优先级：**先退出多选 → 再退出搜索 → 最后才退目录**。
     *
     * 长按进入选择态后按返回，用户想的是"取消选择"，不是"退到上一个文件夹"；
     * 以前这里直接 pop 目录、勾选还留着，回来发现选中的东西还在（用户报的 bug）。
     */
    fun goUp() {
        if (selecting || selected.isNotEmpty()) {
            selecting = false
            selected.clear()
            return
        }
        if (searching) {
            // 浏览列表的 LazyGridState 全程没被动过，清掉搜索词就回到原位。
            query = ""
            searchResumePath = null
            return
        }
        if (insideArchive != null) {
            insideArchive = null
            return
        }
        if (pathStack.size > floor) {
            pathStack.removeAt(pathStack.lastIndex)
            val resume = searchResumePath
            if (resume != null && pathStack.joinToString("/") == resume) {
                // 这一层是"从搜索结果点进来的"：退回时把搜索结果一起还原。
                query = searchResumeQuery
                searchResumePath = null
            }
        } else {
            onDismiss()
        }
    }

    // 内容本体：embedded=true 时由 WebDAV 页直接内联渲染（底栏还在），否则套一层 Dialog。
    val content: @Composable () -> Unit = {
        // 返回键注册在 Dialog 里面（叠层内），并且只在"没有更上层 UI"时生效：
        // 查看器、分组选择器、新建分组、进度框各自处理自己的返回，
        // 否则按一下会把底下的浏览页也退掉。
        androidx.activity.compose.BackHandler(
            enabled = viewing == null && pickEntries == null &&
                !creatingGroup && !applying
        ) {
            goUp()
        }
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(modifier = Modifier.fillMaxSize()) {
                // ── 浏览页头部：MIUI 文件管理风 ────────────────────────────────
                // 旧版是「一行 TextButton（全选 / 排序 / ☰ / 编辑）+ 一个
                // OutlinedTextField」，全是 Material 默认件；Miuix 重构后其它页面
                // 早就不是这个样子了，所以点进网盘会觉得"根本没重构"。
                // 现在分三层：① 返回圆钮 + 目录名 / 数量 + 排序·更多；
                // ② 可点的路径面包屑；③ 胶囊搜索框。列表行也换成圆角卡片行。
                val crumbSegments = pathStack.drop(floor).map { decodeForDisplay(it) } +
                    listOfNotNull(insideArchive?.displayName)
                val currentTitle = if (crumbSegments.isEmpty()) {
                    source.name.ifBlank { "/" }
                } else {
                    crumbSegments.last()
                }
                val headerSubtitle = when {
                    loading && entries.isEmpty() ->
                        stringResource(R.string.online_browse_loading)

                    folders.isEmpty() && media.isEmpty() ->
                        stringResource(R.string.online_browse_empty_short)

                    else -> buildString {
                        if (folders.isNotEmpty()) {
                            append(
                                stringResource(
                                    R.string.online_browse_folder_count, folders.size
                                )
                            )
                        }
                        if (folders.isNotEmpty() && media.isNotEmpty()) append(" · ")
                        if (media.isNotEmpty()) {
                            append(
                                stringResource(R.string.online_browse_file_count, media.size)
                            )
                        }
                    }
                }
                BrowserHeaderBar(
                    title = currentTitle,
                    subtitle = headerSubtitle,
                    onBack = { goUp() },
                    sortToken = entrySortToken,
                    onPickSort = { token -> viewModel.setWebdavEntrySort(token) },
                    viewMode = viewMode,
                    onToggleView = {
                        viewModel.setWebdavViewMode(if (viewMode == "grid") "list" else "grid")
                    },
                    selecting = selecting,
                    showHidden = showHidden,
                    onToggleShowHidden = { viewModel.setWebdavShowHidden(!showHidden) },
                    selectableCount = visible.distinctBy { it.path }.size,
                    onToggleSelectAll = {
                        if (selecting) {
                            selecting = false
                            selected.clear()
                        } else {
                            selecting = true
                            selected.clear()
                            // 全选：当前目录的全部条目（含子目录与深搜命中），去重后勾上。
                            visible.distinctBy { it.path }
                                .forEach { selected.add(it.path) }
                        }
                    },
                    onEdit = onEdit,
                )
                if (crumbSegments.isNotEmpty()) {
                    BrowserCrumbBar(
                        root = source.name.ifBlank { "/" },
                        segments = crumbSegments,
                        // 点第 index 层（0 = 来源的根目录）：一路退到那一层。
                        onPick = { index ->
                            // 最后一段是"在压缩包里"：点它就退回包所在的目录。
                            if (insideArchive != null && index >= crumbSegments.size - 1) {
                                insideArchive = null
                            } else {
                                while (pathStack.size > floor + index) {
                                    pathStack.removeAt(pathStack.lastIndex)
                                }
                            }
                        },
                    )
                }
                BrowserSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.online_browse_search),
                )
                // 下拉刷新：手势挂在这层 Box 上（列表本身可滚动，嵌套滚动会传上来）。
                androidx.compose.material3.pulltorefresh.PullToRefreshBox(
                    isRefreshing = refreshing,
                    onRefresh = { refreshCurrentFolder() },
                    modifier = Modifier.weight(1f),
                ) {
                    when {
                        // 搜索模式：搜的是整个来源（后台索引），不是当前目录。
                        searching -> Column(modifier = Modifier.fillMaxSize()) {
                            val indexing = onlineIndex?.running == true
                            Text(
                                // 结果数先出来，索引进度跟在后面：边爬边出结果，
                                // 不是"等爬完再显示"。
                                text = listOfNotNull(
                                    stringResource(
                                        R.string.online_browse_search_results_count,
                                        searchResults.size,
                                    ),
                                    if (indexing) {
                                        stringResource(
                                            R.string.online_browse_search_indexing,
                                            onlineIndex?.scannedDirs ?: 0,
                                            (onlineIndex?.scannedDirs ?: 0) +
                                                (onlineIndex?.queuedDirs ?: 0),
                                        )
                                    } else {
                                        null
                                    },
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 2.dp),
                            )
                            if (searchResults.isEmpty()) {
                                Text(
                                    text = if (onlineIndex?.running == true) {
                                        stringResource(R.string.online_browse_searching)
                                    } else {
                                        stringResource(R.string.online_browse_search_empty)
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(16.dp),
                                )
                            } else {
                                LazyVerticalGrid(
                                    state = searchGridState,
                                    columns = GridCells.Fixed(1),
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    items(searchResults, key = { "S:${it.path}" }) { entry ->
                                        BrowserListRow(
                                            title = entry.displayName,
                                            meta = searchResultMeta(entry),
                                            selected = false,
                                            selecting = false,
                                            isFolder = entry.isDir,
                                            onClick = {
                                                if (entry.isDir) {
                                                    // 记住搜索起点：退回来要把结果还给他。
                                                    searchResumePath = path
                                                    searchResumeQuery = query
                                                    val segs = entry.path.trim('/')
                                                        .split('/')
                                                        .filter { it.isNotBlank() }
                                                    pathStack.clear()
                                                    pathStack.addAll(segs)
                                                    query = ""
                                                } else {
                                                    openViewer(entry)
                                                }
                                            },
                                            thumb = {
                                                BrowserMediaThumb(entry) { e ->
                                                    viewModel.loadOnlineThumb(
                                                        source.id, e, authHeaders,
                                                    )
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        // 目录刚切过来的头几帧：entries 还是上一个目录的。
                        // 这时如果就把它交给 LazyGrid，当前目录记下的下标会被这份"清单"裁掉
                        // （比如父目录停在第 1 项，子目录只有 1 项 → 夹到 0 并写回状态），
                        // 真机表现就是"返回后跳回顶部"。所以数据没对上之前先不画列表。
                        loadedPath != path -> Text(
                            stringResource(R.string.online_browse_loading),
                            modifier = Modifier.padding(16.dp),
                        )

                        loading -> Text(
                            stringResource(R.string.online_browse_loading),
                            modifier = Modifier.padding(16.dp),
                        )

                        error != null -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                    ) {
                        Text(
                            // 把内部错误码翻译成人话：超时/不可达/不是 WebDAV 目录。
                            text = when (error) {
                                "timeout" -> stringResource(R.string.online_browse_err_timeout)
                                "network" -> stringResource(R.string.online_browse_err_network)
                                "parse" -> stringResource(R.string.online_browse_err_parse)
                                // 密码因为清除数据/换机而解不出来：不要报"账号密码错误"，
                                // 否则用户会一直重输正确密码也进不去。
                                "credential_lost" ->
                                    stringResource(R.string.online_error_credential_lost)
                                "auth" -> stringResource(R.string.online_browse_err_auth)
                                "archive_encrypted" ->
                                    stringResource(R.string.online_browse_archive_encrypted)
                                "archive_no_media" ->
                                    stringResource(R.string.online_browse_archive_no_media)
                                else -> if (error!!.startsWith("http:")) {
                                    // 服务器返回的状态码别再裸奔：http:404 这种直接给一句人话。
                                    stringResource(
                                        R.string.online_browse_err_http,
                                        error!!.removePrefix("http:"),
                                    )
                                } else {
                                    stringResource(R.string.online_browse_error, error!!)
                                }
                            },
                            modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        // 错误态原来只能退出去再进来：给一个显式重试（也能顺手清掉错误）。
                        HiButton(
                            text = stringResource(R.string.online_browse_retry),
                            icon = Icons.Outlined.Refresh,
                            onClick = { refreshCurrentFolder() },
                        )
                    }

                    visible.isEmpty() -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.online_browse_empty),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }


                        else -> LazyVerticalGrid(
                            state = gridState,
                            // 列表模式用 1 列：每行占满宽度，否则列表行会被挤进 1/3 宽的格子里
                            // （真机表现就是"只剩一行/一行里挤三个"）。
                            columns = GridCells.Fixed(if (viewMode == "list") 1 else GRID_COLUMNS),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (folders.isNotEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Text(
                                        text = stringResource(R.string.online_browse_folders),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(
                                            start = 8.dp, top = 4.dp, bottom = 4.dp
                                        ),
                                    )
                                }
                                if (viewMode == "grid") {
                                    // 文件夹也用网格卡片（与媒体同一套格子），右侧小图标=下载整个文件夹。
                                    items(folders, key = { "dir:${it.path}" }) { entry ->
                                        FolderTile(
                                            name = entry.displayName,
                                            enabled = true,
                                            selecting = selecting,
                                            checked = entry.path in selected,
                                            onToggle = {
                                                if (entry.path in selected) selected.remove(entry.path)
                                                else selected.add(entry.path)
                                            },
                                            onLongPress = {
                                                selecting = true
                                                if (entry.path in selected) selected.remove(entry.path)
                                                else selected.add(entry.path)
                                            },
                                            onOpen = {
                                                pathStack.add(entry.name)
                                            },
                                        )
                                    }
                                } else {
                                    // 列表模式的文件夹**每个一行、各自是独立的 lazy item**：
                                    // 之前把它们塞进一个 item 的 Column 里，整列算作一个 item，
                                    // firstVisibleItemIndex 恒为 0/1 —— 返回时"位置恢复"，
                                    // 记录的永远是同一个值，看起来就是回到别的位置。
                                    items(folders, key = { "dir:${it.path}" }, span = { GridItemSpan(maxLineSpan) }) { entry ->
                                        BrowserListRow(
                                            title = entry.displayName,
                                            meta = null,
                                            selected = entry.path in selected,
                                            selecting = selecting,
                                            isFolder = true,
                                            onClick = {
                                                if (selecting) {
                                                    if (entry.path in selected) {
                                                        selected.remove(entry.path)
                                                    } else {
                                                        selected.add(entry.path)
                                                    }
                                                } else {
                                                    // **不要**在这里写滚动位置：此刻的 key 还是
                                                    // "父目录"的，写 0 会把父目录记下的位置清掉，
                                                    // 返回父目录就跳到顶部了（用户报过）。
                                                    pathStack.add(entry.name)
                                                }
                                            },
                                            onLongClick = {
                                                selecting = true
                                                if (entry.path in selected) selected.remove(entry.path)
                                                else selected.add(entry.path)
                                            },
                                        )
                                    }
                                }
                            }
                            // key 里带上下标：任何来源的 path 撞车（旧缓存、
                            // 服务端两条同名 href）都只是画错一格，不会整页崩掉。
                            items(
                                media.take(showLimit).withIndex().toList(),
                                key = { (i, e) -> "${e.path}#$i" },
                            ) { (index, entry) ->
                                val isSelected = entry.path in selected
                                // ③ 只有出现在屏幕上的格子才去下缩略图（key 与 items 一致）。
                                val tileVisible = "${entry.path}#$index" in visibleKeys
                                if (viewMode == "list") {
                                    // 列表视图（MIUI 文件管理风）：缩略图 + 名称 + 大小 · 修改时间。
                                    // 勾选圆点只在多选模式出现；长按直接进入多选并勾上这一条，
                                    // 单击仍是打开预览。
                                    BrowserListRow(
                                        title = entry.displayName,
                                        meta = entryMeta(entry),
                                        selected = isSelected,
                                        selecting = selecting,
                                        onClick = {
                                            if (selecting) {
                                                if (isSelected) selected.remove(entry.path)
                                                else selected.add(entry.path)
                                            } else {
                                                openEntry(entry)
                                            }
                                        },
                                        onLongClick = {
                                            selecting = true
                                            if (isSelected) selected.remove(entry.path)
                                            else selected.add(entry.path)
                                        },
                                        thumb = {
                                            BrowserMediaThumb(
                                                entry = entry,
                                                visible = tileVisible,
                                            ) { e ->
                                                viewModel.loadOnlineThumb(source.id, e, authHeaders)
                                            }
                                        },
                                    )
                                } else {
                                    MediaTile(
                                        entry = entry,
                                        smbThumb = { e -> viewModel.loadSmbThumb(source.id, e) },
                                        onlineThumb = { e ->
                                            viewModel.loadOnlineThumb(source.id, e, authHeaders)
                                        },
                                        visible = tileVisible,
                                        selected = isSelected,
                                        busy = busyName == entry.displayName,
                                        authHeaders = authHeaders,
                                        onOpen = { openEntry(entry) },
                                        archiveThumb = { e -> archiveThumb(e) },
                                        thumbGeneration = thumbGeneration,
                                        onToggle = {
                                            if (isSelected) selected.remove(entry.path)
                                            else selected.add(entry.path)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                // **滚到底自动加载**：不再需要点「加载更多」。
                //
                // 注意它必须在 LazyVerticalGrid 的 **content lambda 之外**：
                // 那个 lambda 是 LazyGridScope（不是 @Composable），里面不能调
                // LaunchedEffect。
                //
                // 这里的"加载"只是扩大渲染窗口（媒体数据早在目录缓存里），
                // 所以是同步的：滑到距末尾 [AUTO_LOAD_AHEAD] 项时再放一批，
                // 没有网络等待，也不会出现空档。
                LaunchedEffect(gridState, path, media.size) {
                    snapshotFlow {
                        gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                    }
                        .distinctUntilChanged()
                        .collect { last ->
                            if (last < 0) return@collect
                            if (media.size <= showLimit) return@collect
                            if (last >= showLimit - AUTO_LOAD_AHEAD) {
                                showLimit = (showLimit + GRID_PAGE).coerceAtMost(media.size)
                            }
                        }
                }
                // 底部批量条：多选模式下常驻（便于看到"已选 0"与取消），有选择时提供动作。
                if (selecting || selected.isNotEmpty()) {
                    val selectablePaths = visible.map { it.path }.distinct()
                    val allSelected = selectablePaths.isNotEmpty() &&
                        selected.size >= selectablePaths.size
                    Divider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.online_browse_selected, selected.size),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        // 全选就放在「添加到分组」旁边：长按进入多选后不用再去翻「⋮」菜单。
                        HiButton(
                            text = if (allSelected) {
                                stringResource(R.string.online_browse_select_none)
                            } else {
                                stringResource(R.string.online_browse_select_all)
                            },
                            enabled = selectablePaths.isNotEmpty() || selected.isNotEmpty(),
                            horizontalPadding = 12.dp,
                            verticalPadding = 8.dp,
                            onClick = {
                                if (allSelected) {
                                    selecting = false
                                    selected.clear()
                                } else {
                                    selecting = true
                                    selected.clear()
                                    // 当前这一层（含子目录）里所有能下载的条目。
                                    visible.distinctBy { it.path }
                                        .forEach { selected.add(it.path) }
                                }
                            },
                        )
                        HiButton(
                            text = stringResource(
                                R.string.online_viewer_add_to_group_count, selected.size
                            ),
                            icon = Icons.Outlined.Add,
                            submit = true,
                            enabled = !applying && selected.isNotEmpty(),
                            verticalPadding = 8.dp,
                            onClick = {
                                // 勾选里可能既有媒体也有文件夹：
                                // 媒体直接用；文件夹按"该目录下的全部媒体"展开（上限 200/个），
                                // 再一起交给分组选择器。
                                scope.launch {
                                    applying = true
                                    try {
                                        val mediaTargets = entries
                                            .distinctBy { it.path }
                                            // 压缩包本身不是媒体：选中了也先剔掉，
                                            // 提示用户点进去勾里面的图片/视频。
                                            .filter { it.path in selected && it.mediaType != MediaTypes.ARCHIVE }
                                        val folderPaths = folders
                                            .filter { it.isDir && it.path in selected }
                                            .map { it.path }
                                            .distinct()
                                        val expanded = ArrayList<OnlineBrowser.Entry>(mediaTargets)
                                        for (dir in folderPaths) {
                                            viewModel.collectOnlineFolder(source.id, dir)
                                                .getOrNull()
                                                ?.let { expanded.addAll(it) }
                                        }
                                        val targets = expanded.distinctBy { it.path }
                                        val pickedArchive = selected.any { path ->
                                            entries.any {
                                                it.path == path && it.mediaType == MediaTypes.ARCHIVE
                                            }
                                        }
                                        selected.clear()
                                        if (targets.isEmpty()) {
                                            message =
                                                if (pickedArchive) "archive_open_first" else "folder_empty"
                                        } else {
                                            pickEntries = targets
                                        }
                                    } finally {
                                        applying = false
                                    }
                                }
                            },
                        )
                    }
                }
                message?.let { raw ->
                    val text = when {
                        raw == "folder_empty" -> stringResource(R.string.online_browse_empty)
                        raw == "archive_unsupported" ->
                            stringResource(R.string.online_browse_archive_unsupported)
                        raw == "archive_open_first" ->
                            stringResource(R.string.online_browse_archive_open_first)
                        raw == "archive_encrypted" ->
                            stringResource(R.string.online_browse_archive_encrypted)
                        raw == "archive_no_media" ->
                            stringResource(R.string.online_browse_archive_no_media)
                        raw == "archive_wrong_password" ->
                            stringResource(R.string.online_archive_wrong_password)
                        raw == "download_failed" ->
                            stringResource(R.string.online_browse_download_failed)
                        raw == "added" -> stringResource(R.string.online_browse_added)
                        raw.startsWith("added:") -> {
                            // "added:ok" / "added:ok:failed" —— 必须自己解析，
                            // 否则会把内部串（added:3:1）原样显示给用户。
                            val parts = raw.split(':')
                            val ok = parts.getOrNull(1)?.toIntOrNull() ?: 0
                            val failed = parts.getOrNull(2)?.toIntOrNull() ?: 0
                            if (failed == 0) {
                                stringResource(R.string.online_browse_added_count, ok)
                            } else {
                                stringResource(R.string.online_browse_added_partial, ok, failed)
                            }
                        }
                        raw == "refresh_failed" ->
                            stringResource(R.string.online_browse_refresh_failed)
                        raw == "view_failed" ->
                            stringResource(R.string.online_viewer_failed)
                        raw.startsWith("ok:") -> {
                            val parts = raw.split(':')
                            val ok = parts.getOrNull(1)?.toIntOrNull() ?: 0
                            val failed = parts.getOrNull(2)?.toIntOrNull() ?: 0
                            if (failed == 0) {
                                stringResource(R.string.online_browse_batch_ok, ok)
                            } else {
                                stringResource(R.string.online_browse_batch_partial, ok, failed)
                            }
                        }

                        else -> raw
                    }
                    Text(
                        text = text,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }

    viewing?.let { list ->
        OnlineMediaViewerDialog(
            entries = list,
            startIndex = viewStart,
            headers = viewHeaders,
            smbImage = { e -> viewModel.loadSmbFullThumb(source.id, e) },
            smbSource = source,
            smbPassword = smbPassword,
            onlineFastImage = { e -> viewModel.peekOnlineThumb(source.id, e) },
            onlineFullImage = { e ->
                viewModel.loadOnlineFullThumb(source.id, e, viewHeaders)
            },
            entryFileLoader = { entry ->
                val archive = insideArchive
                if (entry.archivePath.isEmpty() || archive == null) {
                    null
                } else {
                    viewModel.archiveEntryFile(
                        source.id, archive, entry.name,
                        archivePassword.ifBlank { null },
                    )
                }
            },
            applying = applying,
            onDismiss = { viewing = null },
            onAddToGroup = { entry -> pickEntries = listOf(entry) },
        )
    }
    // 「添加到分组」：先选分组，再下载入库（选已有分组时不会覆盖同步分组）。
    // 「添加到分组」：先选分组，再下载入库（选已有分组时不会覆盖同步分组）。
    pickEntries?.let { targets ->
        val groups by viewModel.groups.collectAsStateWithLifecycle()
        GroupPickerDialog(
            groups = groups,
            onDismiss = { pickEntries = null },
            onPick = { groupId ->
                pickEntries = null
                addToGroup(targets, groupId)
            },
            onCreateGroup = { creatingGroup = true },
        )
    }
    // 压缩包密码：先校验 12 字节加密头，通过才进包（失败保留输入内容）。
    if (passwordDialogOpen) {
        val archiveForPassword = insideArchive
        ArchivePasswordDialog(
            archiveName = archiveForPassword?.displayName.orEmpty(),
            initial = archivePassword,
            error = passwordError,
            verifying = verifyingPassword,
            onConfirm = { pwd ->
                if (archiveForPassword == null) {
                    passwordDialogOpen = false
                } else {
                    verifyingPassword = true
                    scope.launch {
                        val ok = viewModel.verifyArchivePassword(source.id, archiveForPassword, pwd)
                        verifyingPassword = false
                        if (ok) {
                            archivePassword = pwd
                            passwordError = false
                            passwordDialogOpen = false
                            // 触发缩略图重新加载（之前因为没密码加载失败过）。
                            thumbGeneration++
                            val pending = pendingArchiveAdd
                            pendingArchiveAdd = null
                            if (pending != null) addToGroup(pending.first, pending.second)
                        } else {
                            // 不关闭对话框：用户改几个字符就能重试。
                            passwordError = true
                        }
                    }
                }
            },
            onDismiss = {
                passwordDialogOpen = false
                passwordError = false
                pendingArchiveAdd = null
            },
        )
    }
    // 新建分组 → 建完立刻把这批下进去。
    if (creatingGroup) {
        CreateGroupDialog(
            name = newGroupName,
            onNameChange = { newGroupName = it },
            onConfirm = {
                val name = newGroupName.trim()
                val batch = pickEntries
                creatingGroup = false
                newGroupName = ""
                if (batch != null && name.isNotEmpty()) {
                    // 建组成功后才清掉待下载的条目：建组失败（DB 异常）时
                    // 这一批还留着，用户可以重试，不会"点了确认却什么都没下"。
                    viewModel.createGroupAndOpen(name) { newId ->
                        if (newId > 0L) {
                            pickEntries = null
                            addToGroup(batch, newId)
                        }
                    }
                }
            },
            onDismiss = {
                creatingGroup = false
                newGroupName = ""
            },
        )
    }
    // 进度只在**页面顶部**显示（不再弹模态进度框）：下载本身在 viewModelScope 上跑，
    // 弹窗既挡操作、又在离开页面时显得"中断"。见下面 content() 里的顶部条。
    // 「已添加 N 项」的底部提示已按用户要求去掉：进度条结束就代表完成。
    // 结果码仍然要取走，否则下一次会立刻又被当成新结果。
    LaunchedEffect(Unit) {
        viewModel.onlineImportResult.collect { raw ->
            // 密码错：把记住的密码清掉，下次添加重新问，
            // 否则用户会一直用同一个错密码重试。
            if (raw == "archive_wrong_password") {
                archivePassword = ""
                message = "archive_wrong_password"
            }
            viewModel.clearOnlineImportResult()
        }
    }
    if (embedded) {
        content()
    } else {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) { content() }
    }
}
/** 网格模式下的文件夹卡片：图标 + 名称 + 右下角"下载整个文件夹"。 */
@Composable
private fun FolderTile(
    name: String,
    selecting: Boolean = false,
    checked: Boolean = false,
    onToggle: () -> Unit = {},
    /** 长按：进入多选并勾上（网格模式批量选文件夹）。 */
    onLongPress: () -> Unit = {},
    enabled: Boolean = true,
    onOpen: () -> Unit,
) {
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
            .combinedClickable(
                onClick = { if (selecting) onToggle() else onOpen() },
                onLongClick = { onLongPress() },
            ),
    ) {
        Icon(
            Icons.Outlined.Folder,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.align(Alignment.Center).size(44.dp),
        )
        Text(
            text = name,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 6.dp, end = 6.dp, bottom = 4.dp),
        )
    }
}
/** 一格媒体：缩略图 + 名称 + 勾选框；视频用远端首帧（见 OnlineVideoThumbs）。 */
@Composable
private fun MediaTile(
    entry: OnlineBrowser.Entry,
    selected: Boolean,
    busy: Boolean,
    authHeaders: Map<String, String>,
    /** SMB 条目的缩略图加载器（下载 → 缩小 → 缓存）；其它协议传 null。 */
    smbThumb: (suspend (OnlineBrowser.Entry) -> java.io.File?)? = null,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    /** 勾选框常显（用户要求）：不进入选择态也能直接点格子勾选。 */
    showCheck: Boolean = true,
    /** 压缩包内条目：解出缩略图落盘后再显示（zip 里没有可直接加载的 URL）。 */
    archiveThumb: (suspend (OnlineBrowser.Entry) -> java.io.File?)? = null,
    /** 密码验证通过后自增，用来让缩略图重新加载。 */
    thumbGeneration: Int = 0,
    /**
     * WebDAV / HTTP 图片的缩略图加载器（下载 → 512px → 落盘，见 OnlineThumbs）。
     *
     * 不再把这个 URL 交给 Coil：网盘的缩略图只能整张原图下（3~9 MB/张），
     * 而且断流后 Coil 会从头重来。
     */
    onlineThumb: (suspend (OnlineBrowser.Entry) -> java.io.File?)? = null,
    /** ③ 是否已经出现在屏幕上；没出现过的格子不发请求。 */
    visible: Boolean = true,
) {
    val isVideo = entry.mediaType == MediaTypes.VIDEO
    val context = LocalContext.current
    // 视频不走 Coil：Coil 的 VideoFrameDecoder 需要读完整个文件，网盘视频几百 MB。
    var videoFrame by remember(entry.path) { mutableStateOf<android.graphics.Bitmap?>(null) }
    // SMB 缩略图：本地文件（第一次进目录时后台生成，之后命中缓存）
    var smbFile by remember(entry.path) { mutableStateOf<java.io.File?>(null) }
    // 包内条目：缩略图要先把条目解出来（一次一条，结果落盘缓存）。
    var archiveFile by remember(entry.path, thumbGeneration) {
        mutableStateOf<java.io.File?>(null)
    }
    // WebDAV/HTTP 图片：本地 512px 小图（第一次要下原图，之后是纯本地读盘）。
    var thumbFile by remember(entry.path) { mutableStateOf<java.io.File?>(null) }
    LaunchedEffect(entry.path, thumbGeneration) {
        val load = archiveThumb
        if (entry.archivePath.isNotEmpty() && load != null && archiveFile == null) {
            archiveFile = load.invoke(entry)
        }
    }
    LaunchedEffect(entry.path, visible) {
        // ③ 还没滚到（LazyGrid 的预组合缓冲）就先不发请求。
        if (!visible) return@LaunchedEffect
        val url = entry.url
        if (com.wallpaperswitcher.engine.SmbClient.isSmb(url)) {
            // SMB：图片下载+采样、视频抓首帧，最终都是一张本地小图。
            smbFile = smbThumb?.invoke(entry)
        } else if (isVideo && url != null) {
            videoFrame = com.wallpaperswitcher.engine.OnlineVideoThumbs.load(
                context, url, authHeaders
            )
        } else if (url != null && onlineThumb != null &&
            thumbFile == null && entry.archivePath.isEmpty()
        ) {
            thumbFile = onlineThumb.invoke(entry)
        }
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(14.dp))
            .background(
                top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.surfaceVariant
                    .copy(alpha = 0.55f)
            )
            // 长按 = 进入多选并勾上（网格模式）：
            // 以前只有列表行支持长按，网格里想批量选只能一个个点勾选框。
            .combinedClickable(onClick = onOpen, onLongClick = onToggle),
    ) {
        val frame = videoFrame
        when {
            isVideo && frame != null -> Image(
                bitmap = frame.asImageBitmap(),
                contentDescription = entry.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )

            smbFile != null -> AsyncImage(
                model = smbFile,
                contentDescription = entry.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )

            archiveFile != null -> AsyncImage(
                model = archiveFile,
                contentDescription = entry.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )

            thumbFile != null -> AsyncImage(
                model = thumbFile,
                contentDescription = entry.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )

            else -> Icon(
                imageVector = when {
                    entry.mediaType == MediaTypes.ARCHIVE -> Icons.Outlined.FolderZip
                    isVideo -> Icons.Outlined.Videocam
                    else -> Icons.Outlined.ImageNotSupported
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center),
            )
        }
        // 视频角标（不再盖在画面正中）：右下角一个播放标记。
        if (isVideo) {
            Icon(
                Icons.Outlined.PlayCircleOutline,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 6.dp, bottom = 22.dp)
                    .size(22.dp),
            )
        }
        // 底部名称条
        Text(
            text = entry.displayName,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 6.dp, vertical = 3.dp),
        )
        if (busy) {
            Text(
                text = stringResource(R.string.online_browse_downloading),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (showCheck) {
            // 勾选圆点（不再是 Material Checkbox 那个方框，观感和 Miuix 更一致）。
            // 单独包一层 32dp 的点击区：圆点本身只有 22dp，太小不好点。
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(32.dp)
                    .clickable { onToggle() },
                contentAlignment = Alignment.Center,
            ) {
                HiCheck(checked = selected)
            }
        }
    }
}

/* ─────────────── 浏览页头部与行（MIUI 文件管理风，见上方注释） ─────────────── */

/** 行内圆形图标钮：40dp 圆形点击区，头部一排三个控件也不会挤。 */
@Composable
private fun BrowserIconSlot(
    onClick: () -> Unit,
    tint: Color,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides tint,
            content = content,
        )
    }
}

/**
 * 浏览页头部：返回 + 目录名 / 数量 + 排序 / 更多。
 *
 * 为什么全部改成图标钮：旧版在这里排了四个 TextButton（全选 / 排序 / ☰ / 编辑），
 * 标题被挤成一格、还全是 Material 的水波纹文字按钮。Miuix 里没有这种"文字按钮"，
 * 低频操作收进「更多」，只有排序留在外面（切换很频繁）。
 */
@Composable
private fun BrowserHeaderBar(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    sortToken: String,
    onPickSort: (String) -> Unit,
    viewMode: String,
    onToggleView: () -> Unit,
    selecting: Boolean,
    showHidden: Boolean,
    onToggleShowHidden: () -> Unit,
    selectableCount: Int,
    onToggleSelectAll: () -> Unit,
    onEdit: () -> Unit,
) {
    var sortOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BrowserIconSlot(onClick = onBack, tint = MaterialTheme.colorScheme.onSurface) {
            Icon(
                Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = stringResource(R.string.action_back),
                modifier = Modifier.size(20.dp),
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 2.dp, end = 4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val sort = com.wallpaperswitcher.data.OnlineEntrySort.parse(sortToken)
        val sortFieldId = sort.field?.name?.lowercase(java.util.Locale.ROOT)
        val sortIconLabel = when (sortFieldId) {
            "modified" -> stringResource(R.string.sort_by_time)
            "name" -> stringResource(R.string.sort_by_name)
            "size" -> stringResource(R.string.sort_by_size)
            else -> stringResource(R.string.sort_default)
        }
        Box {
            BrowserIconSlot(onClick = { sortOpen = true }, tint = muted) {
                Icon(
                    Icons.Outlined.Sort,
                    contentDescription = sortIconLabel,
                    modifier = Modifier.size(20.dp),
                )
            }
            DropdownMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }) {
                // 字段：默认顺序 / 时间 / 名称 / 大小。
                listOf(
                    com.wallpaperswitcher.data.OnlineEntrySort.SERVER_TOKEN
                        to stringResource(R.string.sort_default),
                    "modified" to stringResource(R.string.sort_by_time),
                    "name" to stringResource(R.string.sort_by_name),
                    "size" to stringResource(R.string.sort_by_size),
                ).forEach { (field, label) ->
                    val checked = if (field == com.wallpaperswitcher.data.OnlineEntrySort.SERVER_TOKEN) {
                        sort.isServerOrder
                    } else {
                        sortFieldId == field
                    }
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            onPickSort(entrySortTokenFor(field, sort))
                            sortOpen = false
                        },
                        trailingIcon = {
                            if (checked) {
                                Icon(
                                    Icons.Outlined.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                    )
                }
                Divider()
                // 方向：和字段合并在同一处（正序 / 倒序），默认顺序时没有方向可翻。
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sort_direction)) },
                    enabled = !sort.isServerOrder,
                    onClick = {
                        onPickSort(sort.toggledDirection().token)
                        sortOpen = false
                    },
                    leadingIcon = {
                        Icon(
                            Icons.Outlined.SwapVert,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    trailingIcon = {
                        Text(
                            text = when {
                                sort.isServerOrder -> "—"
                                sort.direction ==
                                    com.wallpaperswitcher.data.OnlineEntrySortDirection.ASC ->
                                    stringResource(R.string.sort_asc)
                                else -> stringResource(R.string.sort_desc)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = muted,
                        )
                    },
                )
            }
        }
        Box {
            BrowserIconSlot(onClick = { moreOpen = true }, tint = muted) {
                Icon(
                    Icons.Outlined.MoreVert,
                    contentDescription = stringResource(R.string.online_browse_more),
                    modifier = Modifier.size(20.dp),
                )
            }
            DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.online_browse_view_switch)) },
                    onClick = {
                        onToggleView()
                        moreOpen = false
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (viewMode == "grid") Icons.Outlined.ViewList
                            else Icons.Outlined.GridView,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    trailingIcon = {
                        Text(
                            text = if (viewMode == "grid") {
                                stringResource(R.string.online_browse_view_list)
                            } else {
                                stringResource(R.string.online_browse_view_grid)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = muted,
                        )
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.online_browse_show_hidden)) },
                    onClick = {
                        onToggleShowHidden()
                        moreOpen = false
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (showHidden) Icons.Outlined.Visibility
                            else Icons.Outlined.VisibilityOff,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    trailingIcon = {
                        if (showHidden) {
                            Icon(
                                Icons.Outlined.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    },
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            if (selecting) stringResource(R.string.online_browse_select_none)
                            else stringResource(R.string.online_browse_select_all)
                        )
                    },
                    enabled = selecting || selectableCount > 0,
                    onClick = {
                        onToggleSelectAll()
                        moreOpen = false
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (selecting) Icons.Outlined.Close
                            else Icons.Outlined.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.online_browse_edit)) },
                    onClick = {
                        onEdit()
                        moreOpen = false
                    },
                    leadingIcon = {
                        Icon(
                            Icons.Outlined.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                )
            }
        }
    }
}

/**
 * 路径面包屑：点任意一级直接退到那一层。
 *
 * 网盘的目录常常有好几层（视频 / 2024 / 旅行），旧版只有"返回上一步"，
 * 想跳两级只能连按两次；而且标题栏里那串 a / b / c 只能看不能点。
 */
@Composable
private fun BrowserCrumbBar(
    root: String,
    segments: List<String>,
    onPick: (Int) -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val crumbs = listOf(root) + segments
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        crumbs.forEachIndexed { index, text ->
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = if (index == crumbs.lastIndex) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    muted
                },
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = index != crumbs.lastIndex) { onPick(index) }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
            if (index != crumbs.lastIndex) {
                Text(
                    text = "›",
                    style = MaterialTheme.typography.labelMedium,
                    color = muted.copy(alpha = 0.6f),
                )
            }
        }
    }
}

/** 胶囊搜索框：旧版是 Material 的 OutlinedTextField（带浮动标签、方角描边）。 */
@Composable
private fun BrowserSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(50))
            .background(colors.surfaceVariant.copy(alpha = 0.55f))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.Search,
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp),
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) {
            Icon(
                Icons.Outlined.Close,
                contentDescription = stringResource(R.string.online_browse_clear),
                tint = colors.onSurfaceVariant,
                modifier = Modifier
                    .size(18.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .clickable { onValueChange("") },
            )
        }
    }
}

/** 勾选圆点：选中 = 主题色实心 + 白勾；未选中 = 淡描边圆环。 */
@Composable
private fun HiCheck(checked: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .size(22.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(if (checked) colors.primary else Color.Transparent)
            .then(
                if (checked) {
                    Modifier
                } else {
                    Modifier.border(
                        width = 1.5.dp,
                        color = colors.onSurfaceVariant.copy(alpha = 0.45f),
                        shape = androidx.compose.foundation.shape.CircleShape,
                    )
                }
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Icon(
                Icons.Outlined.Check,
                contentDescription = null,
                tint = colors.onPrimary,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/**
 * 列表行 / 搜索结果行共用的缩略图。
 *
 * 图片走 [thumbLoader]（OnlineThumbs 落盘的 512px 小图），不再把 URL 交给 Coil：
 * 列表只有 48dp，却要为每次滚动下 3~9 MB 的原图，是浏览页慢的另一半原因。
 * 视频与 SMB 只给占位图标（首帧由网格的 SmbVideoThumbs / OnlineVideoThumbs 负责）。
 */
@Composable
private fun BrowserMediaThumb(
    entry: OnlineBrowser.Entry,
    visible: Boolean = true,
    thumbLoader: (suspend (OnlineBrowser.Entry) -> java.io.File?)? = null,
) {
    val isSmb = com.wallpaperswitcher.engine.SmbClient.isSmb(entry.url)
    var file by remember(entry.path) { mutableStateOf<java.io.File?>(null) }
    LaunchedEffect(entry.path, visible) {
        if (!visible) return@LaunchedEffect
        if (!isSmb &&
            entry.mediaType != MediaTypes.VIDEO &&
            entry.archivePath.isEmpty()
        ) {
            file = thumbLoader?.invoke(entry)
        }
    }
    when {
        entry.mediaType == MediaTypes.VIDEO ->
            BrowserThumbFrame(icon = Icons.Outlined.PlayCircleOutline)

        isSmb ->
            BrowserThumbFrame(icon = Icons.Outlined.ImageNotSupported)

        file != null -> AsyncImage(
            model = file,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(BROWSER_ROW_THUMB)
                .clip(RoundedCornerShape(12.dp)),
        )

        else -> BrowserThumbFrame(icon = Icons.Outlined.ImageNotSupported)
    }
}

/** 搜索结果的副标题：所在目录（结果跨目录，光看名字不知道东西在哪）。 */
@Composable
private fun searchResultMeta(entry: OnlineBrowser.Entry): String? {
    val parent = decodeForDisplay(entry.path.trim('/').substringBeforeLast('/', ""))
    val parts = ArrayList<String>(2)
    if (entry.isDir) parts.add(stringResource(R.string.online_browse_folders))
    if (parent.isNotEmpty()) parts.add(parent)
    if (!entry.isDir && entry.size > 0L) parts.add(formatSize(entry.size))
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

/** 列表行里"没有缩略图"时的占位块（视频 / 取不到首帧 / SMB）。 */
@Composable
private fun BrowserThumbFrame(icon: ImageVector) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(BROWSER_ROW_THUMB)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceVariant.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * 文件管理式列表行：圆角卡片 + 缩略图/文件夹图标 + 名称 + 大小·时间。
 *
 * 文件夹与媒体共用同一条行，只有 leading 与 meta 不同 —— 旧版文件夹是一套
 * 简易 Row、媒体是另一套（48dp 图 + 两行字），两种行的高度和对齐都不一样。
 */
@Composable
private fun BrowserListRow(
    title: String,
    meta: String?,
    selected: Boolean,
    selecting: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    isFolder: Boolean = false,
    thumb: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (selected) {
                    colors.primary.copy(alpha = 0.12f)
                } else {
                    colors.surfaceVariant.copy(alpha = 0.30f)
                }
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (selecting) HiCheck(checked = selected)
        if (isFolder) {
            Box(
                modifier = Modifier
                    .size(BROWSER_ROW_THUMB)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Folder,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(24.dp),
                )
            }
        } else {
            thumb?.invoke()
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!meta.isNullOrBlank()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 选字段时算出新的排序 token。
 *
 * 规则：同一个字段 → 沿用当前方向（用户刚翻过方向就别给他翻回去）；
 * 换字段 → 用该字段的自然方向（名称 A→Z，时间/大小"新的/大的在前"）。
 */
private fun entrySortTokenFor(
    field: String,
    current: com.wallpaperswitcher.data.OnlineEntrySort,
): String {
    if (field == com.wallpaperswitcher.data.OnlineEntrySort.SERVER_TOKEN) return field
    val currentField = current.field?.name?.lowercase(java.util.Locale.ROOT)
    val ascending = if (currentField == field) {
        current.direction == com.wallpaperswitcher.data.OnlineEntrySortDirection.ASC
    } else {
        field == "name"
    }
    return field + if (ascending) "_asc" else "_desc"
}

/** 隐藏项：名字以 "." 开头（"."、".." 之外还有 .piko / .thumbnails 这类系统目录）。 */
private fun isHiddenEntryName(name: String, displayName: String): Boolean =
    name.startsWith(".") || displayName.startsWith(".")

/** 列表行的「大小 · 修改时间」。两段都可能缺（有的服务器不给 getlastmodified）。 */
private fun entryMeta(entry: OnlineBrowser.Entry): String? {
    val parts = ArrayList<String>(2)
    if (entry.size > 0L) parts.add(formatSize(entry.size))
    if (entry.modifiedMs > 0L) {
        parts.add(
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(entry.modifiedMs))
        )
    }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

/** 列表行的缩略图边长（和网格 2 列的格子区分开）。 */
private val BROWSER_ROW_THUMB = 48.dp


private const val GRID_COLUMNS = 2

/** 缩略图解码尺寸（px）：网格 2 列，格子更宽，640 才够清晰（内存仍远低于原图）。 */
private const val THUMB_PX = 640

/** 每次自动追加的媒体数量（2 列的整数倍）。 */
private const val GRID_PAGE = 60

/** 距末尾还剩多少项时就开始补下一批（提前量，滚动时看不到停顿）。 */
private const val AUTO_LOAD_AHEAD = 24

/** 1.2 MB / 345 KB 这种人类可读大小。 */

/** 顶栏展示用：把 percent-encoded 的路径段还原成可读文字。 */
private fun decodeForDisplay(segment: String): String = try {
    if (segment.contains('%')) java.net.URLDecoder.decode(segment, "UTF-8") else segment
} catch (_: Throwable) {
    segment
}

