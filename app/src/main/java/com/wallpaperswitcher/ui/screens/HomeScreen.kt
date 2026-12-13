package com.wallpaperswitcher.ui.screens

import com.wallpaperswitcher.ui.theme.HiButton
import com.wallpaperswitcher.ui.theme.HiAlertDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import coil.compose.AsyncImage
import coil.request.videoFramePercent
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.WallpaperGroup
import com.wallpaperswitcher.engine.WallpaperTarget
import com.wallpaperswitcher.engine.MediaProbe
import com.wallpaperswitcher.util.AppLog
import com.wallpaperswitcher.viewmodel.WallpaperViewModel
import com.wallpaperswitcher.wallpaper.LiveWallpaperService
import com.wallpaperswitcher.ui.theme.HiEmptyState
import com.wallpaperswitcher.ui.theme.HiLoadingHint
import com.wallpaperswitcher.ui.theme.HiMotion
import com.wallpaperswitcher.ui.theme.LocalAccentColor
import com.wallpaperswitcher.ui.theme.hiPressScale

/** How often the home screen re-checks whether the live wallpaper engine is alive. */
private const val ENGINE_STATE_POLL_MS = 5_000L

/** Upper bound of the custom 暂停 duration, in minutes (7 days). */
private const val MAX_SNOOZE_MINUTES = 7L * 24 * 60

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun HomeScreen(
    viewModel: WallpaperViewModel,
    onGroupClick: (Long) -> Unit,
    /**
     * 首页是不是"当前真正显示的那一页"。
     *
     * 四个顶层 Tab 是常驻组合的（见 WallpaperSwitcherApp 的 TabSlot）：不在前台时
     * 它们照样活在同一棵组合树上。下面的两个轮询按它关掉 —— 用户在别的页面滑动时，
     * 首页还在每 5 秒查一次库、写一次状态，白花的是可见页那一帧的时间。
     */
    active: Boolean = true,
) {
    // Single combined state: entering the home screen subscribes to ONE flow
    // and recomposes once, instead of once per Room-backed flow (the media
    // count query + groups + service toggle used to emit separately, which
    // recomposed the whole screen several times during the tab transition).
    val homeUiState by viewModel.homeUiState.collectAsStateWithLifecycle()
    val groups = homeUiState.groups
    val mediaCounts = homeUiState.mediaCounts
    val serviceEnabled = homeUiState.serviceEnabled
    val lockTimerEnabled = homeUiState.lockTimerEnabled
    // 一键暂停 state is read on its own: the homeUiState combine already uses
    // its five-flow overload, and its "已暂停到 HH:mm" line recomposes on its
    // own with this flow.
    val pauseUntil by viewModel.pauseUntil.collectAsStateWithLifecycle()
    // 首页内嵌「下一张」预览：这里**只传 StateFlow**，不在页面层 collect。
    // 页面层 collect 的话，每 5 秒一次刷新会让整个首页（LazyColumn 的所有 item）
    // 重组一遍；下沉到卡片内部后只有那张卡重组。
    // 素材 uri -> 已解码缩略图的宽高比。放在**页面**层而不是卡片里：页头是一个
    // LazyColumn item，滚出视野就被销毁了；比例跟着卡片走的话，每次滑回顶部都会
    // 先按 16:9 画一遍、解码完再跳成真实比例（页头高度一变，下面的卡片整体位移）。
    val previewAspectCache = remember { HashMap<String, Float>() }
    // 整页滚动的状态：下面两个轮询都要看它（滚动中不做后台刷新，见各自注释）。
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val lifecycleOwner = LocalLifecycleOwner.current
    // 每 5 秒刷新一次「下一张」：定时/播完切换会让它变化，卡上必须是当前那张。
    // 但只在「首页在前台 + 页头可见 + 没在滚动」时刷：滚到下面时这张卡根本看不见，
    // 刷新只是白白排一次 Room 查询 + 一次 Coil 请求；而落在滑动帧上的那次状态写入
    // 会连带动页头重组、缩略图重新入队，观感就是"滑到一半顿一下"。
    LaunchedEffect(lifecycleOwner, active) {
        if (!active) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                // 对话框（全屏预览）开着的时候也不刷新：用户正盯着那张图，
                // 后台把 _previewImage 换掉会让他看到的和按下"设为壁纸"的不是同一张。
                if (!listState.isScrollInProgress &&
                    listState.firstVisibleItemIndex == 0 &&
                    !viewModel.previewVisible.value
                ) {
                    viewModel.refreshNextPreview()
                }
                delay(5_000)
            }
        }
    }
    val mediaStoreRowCount = homeUiState.mediaStoreRowCount
    val context = androidx.compose.ui.platform.LocalContext.current
    // Missing READ_MEDIA_* is invisible otherwise: the switch simply keeps the
    // old wallpaper (or shows nothing for a lock group) and the only trace is a
    // line in the exported log. Re-checked on resume AND by the same poll that
    // watches the engine, so the card disappears right after the user grants the
    // permission in system settings.
    var mediaPermissionMissing by remember {
        mutableStateOf(!MediaProbe.hasReadMediaPermission(context))
    }
    var showCreateDialog by remember { mutableStateOf(false) }
    // 分组多选：批量删除 / 批量启用。The selection map is read per card (a
    // snapshot read) so ticking one group only recomposes that card.
    // 用 MutableState 而不是裸的 `by remember`：下面的稳定回调需要在 lambda 里
    // 写这个值（见 onLongPressGroup），委托变量不能跨闭包写入。
    val groupSelectionModeState = remember { mutableStateOf(false) }
    var groupSelectionMode by groupSelectionModeState
    val selectedGroupIds =
        remember { androidx.compose.runtime.snapshots.SnapshotStateMap<Long, Boolean>() }
    var confirmDeleteGroups by remember { mutableStateOf(false) }
    // 引擎运行状态要早于卡片用，所以提到 Column 之前（卡片里要显示"运行信息"）。
    var engineRunning by remember { mutableStateOf(LiveWallpaperService.engineRunning) }

    // --- 列表项的稳定回调 -------------------------------------------------------
    // 之前三个回调以 lambda 字面量的形式直接写在 items{} 里，实例每次父级重组都会
    // 换新的；Compose 因此认为 GroupCard 的参数"变了"，屏幕上每一张卡片都要跟着
    // 重跑一遍 body。滑动期间这类重组正好落在滑动帧上，就是"滑起来发涩"的一部分。
    // 现在改成只捕获 State/ViewModel 方法的稳定对象，卡片只在 group / 计数 / 选中态
    // 真正变化时才重组。
    val openGroupRef = rememberUpdatedState(onGroupClick)
    val onOpenGroup: (Long) -> Unit = remember {
        { groupId: Long ->
            if (groupSelectionModeState.value) {
                if (selectedGroupIds.containsKey(groupId)) {
                    selectedGroupIds.remove(groupId)
                } else {
                    selectedGroupIds[groupId] = true
                }
            } else {
                openGroupRef.value(groupId)
            }
        }
    }
    // Long-press enters multi-select with this group ticked - the same gesture the
    // media grid would use.
    val onLongPressGroup: (Long) -> Unit = remember {
        { groupId: Long ->
            if (!groupSelectionModeState.value) {
                selectedGroupIds.clear()
                selectedGroupIds[groupId] = true
                groupSelectionModeState.value = true
            }
        }
    }
    val onToggleGroupEnabled: (Long, Boolean) -> Unit = remember {
        { groupId: Long, enabled: Boolean -> viewModel.toggleGroupEnabled(groupId, enabled) }
    }
    // 卡片"让位"动画的 spec：整页共用一份（见 items{} 里的 animateItemPlacement）。
    val placeSpec = remember { HiMotion.spatial<androidx.compose.ui.unit.IntOffset>() }

    // 整页一个 LazyColumn：页头一个 item，分组各自 lazy item（列表滚动时页头一起滚）。
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        // bottom 留够底栏高度 + 安全区：96dp 时最后一张卡会被底栏压住（截图可见）。
        contentPadding = PaddingValues(top = 16.dp, bottom = 132.dp)
    ) {
        item(key = "home-header", contentType = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 服务总开关卡片
        ServiceControlCard(
            serviceEnabled = serviceEnabled,
            lockTimerEnabled = lockTimerEnabled,
            pauseUntil = pauseUntil,
            engineRunning = engineRunning,
            onSwitchNow = { viewModel.switchNow() },
            onSnooze = { viewModel.snooze(it) },
            onSnoozeUntilMorning = { viewModel.snoozeUntilMorning() },
            onResumeNow = { viewModel.resumeNow() },
            // 首页直接内嵌「下一张」预览卡（不再有「预览下一张」按钮）。
            previewFlow = viewModel.previewImage,
            previewAspectCache = previewAspectCache
        )

        // The live wallpaper engine is what actually receives timer /
        // double-tap / unlock switches. If it is not running (wallpaper never
        // applied, or a different live wallpaper was selected), switching
        // appears dead. Surface that state here instead of silently failing.
        // NOTE the text is precise about what really needs the engine: the
        // timed switch also works WITHOUT it (static wallpapers); only the
        // double-tap gesture needs the live wallpaper window to receive touches.
        // Refresh on every ON_RESUME (e.g. after returning from the system
        // live-wallpaper picker) so the warning disappears once the engine
        // actually starts.
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    engineRunning = LiveWallpaperService.engineRunning
                    mediaPermissionMissing = !MediaProbe.hasReadMediaPermission(context)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        // The engine can also die (or come back) while the app stays in the
        // foreground - MIUI kills the wallpaper process in the background. A
        // slow poll while this screen is RESUMED keeps the warning card honest
        // instead of showing a stale state until the user leaves and returns.
        LaunchedEffect(lifecycleOwner, serviceEnabled, lockTimerEnabled, active) {
            if (!serviceEnabled && !lockTimerEnabled) return@LaunchedEffect
            if (!active) return@LaunchedEffect
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    // 滚动中不写状态：engineRunning / 权限缺失这两个值会驱动页头里
                    // 警告卡的展开收起，在滑动帧上改 item 高度，肉眼就是"跳一下"。
                    if (!listState.isScrollInProgress) {
                        val running = LiveWallpaperService.engineRunning
                        if (running != engineRunning) engineRunning = running
                        val missing = !MediaProbe.hasReadMediaPermission(context)
                        if (missing != mediaPermissionMissing) mediaPermissionMissing = missing
                    }
                    delay(ENGINE_STATE_POLL_MS)
                }
            }
        }

        // Only when there really is media that needs the permission: a library
        // imported through SAF keeps working without it.
        if (mediaPermissionMissing && mediaStoreRowCount > 0) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                ),
                shape = RoundedCornerShape(16.dp)
            ) {
                Row(
                    modifier = Modifier.padding(com.wallpaperswitcher.ui.theme.HiDims.CardInner),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Outlined.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.home_permission_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        onClick = {
                            // App details, not a runtime request: it also covers
                            // "don't ask again" and the Android 14 partial grant,
                            // where the user has to change the selection anyway.
                            val intent = android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.fromParts("package", context.packageName, null)
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            try {
                                context.startActivity(intent)
                            } catch (t: Throwable) {
                                AppLog.w("HomeScreen", "app details intent failed", t)
                            }
                        }
                    ) {
                        Text(stringResource(R.string.action_grant_permission))
                    }
                }
            }
        }
        // 警告卡：条件出现/消失时展开收起，不再整块突然闪现（HyperOS 的做法）。
        AnimatedVisibility(
            visible = serviceEnabled && !engineRunning,
            enter = fadeIn(HiMotion.enter()) + expandVertically(HiMotion.enter()),
            exit = fadeOut(HiMotion.exit()) + shrinkVertically(HiMotion.exit()),
        ) {
            Column {
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(com.wallpaperswitcher.ui.theme.HiDims.CardInner),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Outlined.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.home_engine_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // A group whose 应用位置 includes 桌面 is what feeds the home screen. If
        // none exists (every group is lock-only), the desktop shows the app's
        // placeholder bitmap - tell the user instead of leaving them puzzled.
        val noHomeGroup = groups.none {
            it.isEnabled && WallpaperTarget.fromName(it.target).includesHome
        }
        AnimatedVisibility(
            visible = noHomeGroup && groups.isNotEmpty() && engineRunning,
            enter = fadeIn(HiMotion.enter()) + expandVertically(HiMotion.enter()),
            exit = fadeOut(HiMotion.exit()) + shrinkVertically(HiMotion.exit()),
        ) {
            Column {
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(com.wallpaperswitcher.ui.theme.HiDims.CardInner),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Outlined.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.home_no_home_group_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // 这里不再额外加 16dp：LazyColumn 本身有 12dp 间隔，叠起来会显得空
        Spacer(modifier = Modifier.height(4.dp))

        // 分组列表标题：HyperOS 风格的小号强调色标题 + 计数
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    stringResource(R.string.home_groups_title),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = LocalAccentColor.current.takeIf { it != Color.Unspecified }
                        ?: MaterialTheme.colorScheme.primary
                )
                Text(
                    pluralStringResource(
                        R.plurals.home_groups_count,
                        groups.size,
                        groups.size
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 多选入口（图标按钮，窄屏也不挤压「新建分组」）
                if (groups.isNotEmpty() && !groupSelectionMode) {
                    IconButton(
                        onClick = {
                            selectedGroupIds.clear()
                            groupSelectionMode = true
                        }
                    ) {
                        Icon(
                            Icons.Filled.Checklist,
                            stringResource(R.string.cd_select_groups),
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                }
                HiButton(
                    text = stringResource(R.string.action_new_group),
                    onClick = { showCreateDialog = true },
                    icon = Icons.Filled.Add,
                    cornerRadius = 16.dp,
                )
            }
        }

        // 多选工具栏：与分组详情里的选择栏同一套交互（退出 / 全选 / 已选 / 动作）
        AnimatedVisibility(
            visible = groupSelectionMode,
            enter = fadeIn(HiMotion.enter()) + expandVertically(HiMotion.enter()),
            exit = fadeOut(HiMotion.exit()) + shrinkVertically(HiMotion.exit()),
        ) {
            Column {
                Spacer(modifier = Modifier.height(4.dp))
                MultiSelectActionsBar(
                    selectedMap = selectedGroupIds,
                    allIds = groups.map { it.id },
                    onExit = {
                        selectedGroupIds.clear()
                        groupSelectionMode = false
                    },
                    onEnable = {
                        viewModel.setGroupsEnabled(selectedGroupIds.keys.toSet(), true)
                        selectedGroupIds.clear()
                        groupSelectionMode = false
                    },
                    // 不启用 (batch disable): the counterpart of 启用. Media stays in
                    // the group, it just leaves the rotation.
                    onDisable = {
                        viewModel.setGroupsEnabled(selectedGroupIds.keys.toSet(), false)
                        selectedGroupIds.clear()
                        groupSelectionMode = false
                    },
                    onDelete = { confirmDeleteGroups = true }
                )
            }
        }

        // 这里不再补 12dp：LazyColumn 自身已经有 12dp 间隔，标题下再多一段会让
        // "标题→第一张卡"的空隙明显大于"卡→卡"（截图里一处 43dp、一处 14dp）。
            }
        }
        if (groups.isEmpty()) {
            item(key = "empty-groups", contentType = "empty") { EmptyGroupsHint(onNewGroup = { showCreateDialog = true }) }
        } else {
            items(groups, key = { it.id }, contentType = { "group" }) { group ->
                    GroupCard(
                        // 分组增删/重排时旧卡片平移让位（1.6 的 animateItemPlacement）。
                        // spec 用页面级 remember 的那一份：每条 item 各建一个 spring
                        // 只是白白分配，动画参数又完全一样。
                        modifier = Modifier.animateItemPlacement(placeSpec),
                        group = group,
                        mediaCount = mediaCounts[group.id] ?: 0,
                        selectionMode = groupSelectionMode,
                        isSelected = selectedGroupIds.containsKey(group.id),
                        // 三个回调都是**稳定**实例（见 onOpenGroup 等），所以滑动期间
                        // 父级的重组不会让这张卡片跟着重跑一遍。
                        onOpen = onOpenGroup,
                        onLongPress = onLongPressGroup,
                        onToggleEnabled = onToggleGroupEnabled,
                    )
            }
        }
    }

    if (showCreateDialog) {
        CreateGroupDialog(
            onDismiss = { showCreateDialog = false },
            onCreate = { name ->
                showCreateDialog = false
                // Insert on the ViewModel scope so a rotation/recreation
                // mid-insert cannot cancel it and silently drop the group.
                viewModel.createGroupAndOpen(name) { groupId ->
                    onGroupClick(groupId)
                }
            }
        )
    }

    if (confirmDeleteGroups) {
        val count = selectedGroupIds.size
        HiAlertDialog(
            onDismissRequest = { confirmDeleteGroups = false },
            title = { Text(stringResource(R.string.dialog_delete_groups_title)) },
            text = {
                Text(
                    // Plural, not a plain string: the English text used to read
                    // "Delete the selected 1 groups?" for a single group.
                    pluralStringResource(
                        R.plurals.dialog_delete_groups_message, count, count
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteGroups(selectedGroupIds.keys.toSet())
                        selectedGroupIds.clear()
                        groupSelectionMode = false
                        confirmDeleteGroups = false
                    }
                ) {
                    Text(
                        stringResource(R.string.action_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteGroups = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    // 下一张预览: shows the media the next automatic switch would display and
    // offers to apply it right away. Read-only until "设为壁纸" is tapped.
    // 这里不再单独 collect previewImage：它和页头卡片读的是同一条 StateFlow
    // （见上面的 nextPreview），重复订阅只会在切换时多重组一次。
    val previewVisible by viewModel.previewVisible.collectAsStateWithLifecycle()
    val previewLoading by viewModel.previewLoading.collectAsStateWithLifecycle()
    if (previewVisible) {
        // 只在对话框打开时订阅：关着的时候 5 秒一次的刷新跟这里无关。
        // 用 .value 取成普通 val：后面有 image.uri 这类智能转换，delegated property 转不了。
        val image = viewModel.previewImage.collectAsStateWithLifecycle().value
        HiAlertDialog(
            onDismissRequest = { viewModel.dismissPreview() },
            title = { Text(stringResource(R.string.preview_title)) },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    when {
                        previewLoading && image == null -> {
                            // Unified loading hint (static icon + text; see
                            // HiLoadingHint for why no spinner is used).
                            HiLoadingHint(
                                text = stringResource(R.string.preview_loading),
                                iconSize = 20.dp,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        image == null -> Text(stringResource(R.string.preview_empty))
                        else -> {
                            // Coil renders images, GIFs and (through the video
                            // decoder) a video's first frame - the same request
                            // the group grid uses, at a larger size.
                            val request = coil.request.ImageRequest.Builder(context)
                                .data(android.net.Uri.parse(image.uri))
                                // 首页预览只需要屏幕上那块大小：640 解码在切回首页那一帧
                                // 仍要花时间，降到 480 视觉无差。
                                .size(480, 480)
                                .apply {
                                    if (image.mediaType == com.wallpaperswitcher.engine.MediaTypes.VIDEO) {
                                        decoderFactory(coil.decode.VideoFrameDecoder.Factory())
                                    }
                                }
                                .build()
                            coil.compose.AsyncImage(
                                model = request,
                                contentDescription = image.displayName,
                                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 320.dp)
                                    .clip(RoundedCornerShape(16.dp))
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                com.wallpaperswitcher.ui.theme.decodeNameForDisplay(
                                    image.displayName
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = image != null,
                    onClick = { viewModel.applyPreview() }
                ) { Text(stringResource(R.string.preview_apply)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissPreview() }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun ServiceControlCard(
    serviceEnabled: Boolean,
    lockTimerEnabled: Boolean,
    pauseUntil: Long,
    onSwitchNow: () -> Unit,
    onSnooze: (Long) -> Unit,
    onSnoozeUntilMorning: () -> Unit,
    onResumeNow: () -> Unit,
    /** 首页内嵌的「下一张」预览（StateFlow 形式：只在真正用它的地方 collect）。 */
    previewFlow: kotlinx.coroutines.flow.StateFlow<com.wallpaperswitcher.data.WallpaperImage?>,
    /** 素材 uri -> 缩略图宽高比（跨页头反复进出组合保留，见 HomeScreen）。 */
    previewAspectCache: MutableMap<String, Float>,
    /** 壁纸引擎是否在跑（运行信息里显示）。 */
    engineRunning: Boolean,
) {
    // Recompose once a minute so the "已暂停到 14:30" line stays honest without
    // a permanent ticker (a paused timer changes nothing in between).
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(pauseUntil) {
        while (pauseUntil > System.currentTimeMillis()) {
            nowMs = System.currentTimeMillis()
            delay(30_000L)
        }
        nowMs = System.currentTimeMillis()
    }
    val paused = pauseUntil > nowMs
    var showSnoozeDialog by remember { mutableStateOf(false) }
    // 自定义暂停时长（分钟），空串 = 未输入；上限 7 天（与 ViewModel 的钳制一致）。
    var customMinutes by remember { mutableStateOf("") }
    // 运行 / 停止的底色不再硬切：用一个 0→1 的进度在两组颜色之间插值，
    // 开关时卡片和状态点一起平滑过渡（Miuix 的状态迁移）。
    //
    // 运行底色改为跟随主题色：从容器色（= 卡内 tonal 按钮的颜色，左上）
    // 渐变到一个更深的强调色调（右下）。之前浅色主题下用固定的薄荷绿，
    // 与蓝/紫色系的按钮和标题撞色（绿底 + 蓝字 + 蓝按钮），观感很"脏"；
    // 绿色状态语义现在只由左侧的实心状态点承担。
    //
    // 渐变终点必须偏离容器色：起点用容器色是为了和文字同色系，但如果整张卡
    // 都是容器色，同色的 tonal 按钮就会"消失"在底色里（自绘卡片没有 M3 的
    // elevation 色调差）。往 primary 方向压 25% 后，按钮在卡片中下部仍然是
    // 一枚可辨认的浅色药丸。
    val active by animateFloatAsState(
        targetValue = if (serviceEnabled) 1f else 0f,
        animationSpec = HiMotion.enter(),
        label = "serviceActive",
    )
    // 与其它卡片同一套渐变端点（hiCardGradientColors），再叠「运行中」的状态色：
    // 运行中偏 secondaryContainer，两端仍然保留明暗差，所以卡面有明确的光照方向。
    val (cardTop, cardBottom) = com.wallpaperswitcher.ui.theme.hiCardGradientColors(elevated = true)
    // 叠加权重降到 0.6：整张卡保持"浅色卡"的观感，状态只体现在一点点偏色上
    // （用户反馈这张卡原来太深）。
    val stateWeight = active * 0.6f
    val runningStart = MaterialTheme.colorScheme.secondaryContainer
    val runningEnd = lerp(
        MaterialTheme.colorScheme.secondaryContainer,
        MaterialTheme.colorScheme.primary,
        0.28f,
    )
    val background = Brush.linearGradient(
        listOf(
            lerp(cardTop, runningStart, stateWeight),
            lerp(cardBottom, runningEnd, stateWeight),
        )
    )
    // 这一层的底色由里面的 Box 画（渐变状态色），卡片本身透明。
    top.yukonga.miuix.kmp.basic.Card(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = com.wallpaperswitcher.ui.theme.HiDims.CardCorner,
        color = Color.Transparent,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(background)
                .padding(com.wallpaperswitcher.ui.theme.HiDims.CardInner)
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // 状态点：运行时实心绿点，停止时空心灰环 —— 两者之间
                            // 用颜色过渡代替硬切。
                            val dotFill by animateColorAsState(
                                targetValue = if (serviceEnabled)
                                    com.wallpaperswitcher.ui.theme.HiStatusColors.Active
                                else Color.Transparent,
                                animationSpec = HiMotion.standard(),
                                label = "serviceDotFill",
                            )
                            val dotRing by animateColorAsState(
                                targetValue = if (serviceEnabled) Color.Transparent
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                animationSpec = HiMotion.standard(),
                                label = "serviceDotRing",
                            )
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(dotFill)
                                    .border(2.dp, dotRing, CircleShape)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                when {
                                    serviceEnabled && lockTimerEnabled ->
                                        stringResource(R.string.home_status_home_lock)
                                    serviceEnabled -> stringResource(R.string.home_status_home)
                                    lockTimerEnabled -> stringResource(R.string.home_status_lock)
                                    else -> stringResource(R.string.home_status_stopped)
                                },
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = if (serviceEnabled || lockTimerEnabled)
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                else
                                    MaterialTheme.colorScheme.onSurface
                            )
                        }
                        // 状态说明不再挂在这里：和标题合并成第一行的右侧灰字
                        // （见 header 的 statusInfo）。
                    }
                    // 运行信息与状态标题合并到同一行：右侧一小段灰字，形如
                    // 「自动切换中（仅桌面） · 引擎未运行」。
                    val stateText = when {
                        paused -> stringResource(
                            R.string.home_info_state_paused,
                            java.text.SimpleDateFormat(
                                "HH:mm", java.util.Locale.getDefault()
                            ).format(java.util.Date(pauseUntil))
                        )
                        serviceEnabled && lockTimerEnabled ->
                            stringResource(R.string.home_info_state_home_lock)
                        serviceEnabled -> stringResource(R.string.home_info_state_home)
                        lockTimerEnabled -> stringResource(R.string.home_info_state_lock)
                        else -> stringResource(R.string.home_info_state_stopped)
                    }
                    val engineText = if (engineRunning) {
                        stringResource(R.string.home_info_engine_on_short)
                    } else {
                        stringResource(R.string.home_info_engine_off_short)
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        // 引擎正常运行时不再重复播报（原来会出现
                        // "已停止 · 引擎运行中"这种自相矛盾的一行）；
                        // 只有引擎没跑时才补一句，让"为什么没切"一眼可见。
                        text = if (engineRunning) stateText else "$stateText · $engineText",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (serviceEnabled || lockTimerEnabled)
                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f)
                        else
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(max = 220.dp),
                    )
                }

                // 排版（用户要求）：
                //   第一行：状态标题 + 运行信息（合并成一行，右侧灰字）
                //   缩略图：独占一行（宽图）
                //   名称 + 「视频」标记：缩略图下面
                //   立即切换壁纸 / 暂停：缩略图下面
                Spacer(modifier = Modifier.height(12.dp))
                NextPreviewCard(previewFlow, previewAspectCache)

                Spacer(modifier = Modifier.height(12.dp))
                // Miuix 按钮：MIUI/HyperOS 那种圆角实心按钮，和上面的卡片同一套配色。
                // 用 HiButton 而不是 Miuix Button：主操作的实心底色会做柔化
                //（大面积色块和开关那种小控件用不同浓度的主题色）。
                HiButton(
                    modifier = Modifier.fillMaxWidth(),
                    text = stringResource(R.string.action_switch_now),
                    onClick = onSwitchNow,
                    submit = true,
                    cornerRadius = 16.dp,
                    verticalPadding = 11.dp,
                )
                Spacer(modifier = Modifier.height(8.dp))
                HiButton(
                    modifier = Modifier.fillMaxWidth(),
                    text = if (paused) {
                        stringResource(R.string.pause_resume_now)
                    } else {
                        stringResource(R.string.home_pause_button)
                    },
                    onClick = {
                        if (paused) onResumeNow() else showSnoozeDialog = true
                    },
                    submit = false, // 次要操作：浅底，避免两个按钮都抢眼
                    cornerRadius = 16.dp,
                    verticalPadding = 11.dp,
                )
            }
        }
    }

    if (showSnoozeDialog) {
        HiAlertDialog(
            onDismissRequest = { showSnoozeDialog = false },
            title = { Text(stringResource(R.string.pause_dialog_title)) },
            text = {
                Column {
                    listOf(
                        15 * 60_000L to stringResource(R.string.pause_15m),
                        30 * 60_000L to stringResource(R.string.pause_30m),
                        60 * 60_000L to stringResource(R.string.pause_1h),
                        2 * 60 * 60_000L to stringResource(R.string.pause_2h)
                    ).forEach { (duration, label) ->
                        Text(
                            label,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showSnoozeDialog = false
                                    onSnooze(duration)
                                }
                                .padding(vertical = 12.dp)
                        )
                    }
                    Text(
                        stringResource(R.string.pause_until_morning),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showSnoozeDialog = false
                                onSnoozeUntilMorning()
                            }
                            .padding(vertical = 12.dp)
                    )
                    Divider(modifier = Modifier.padding(vertical = 8.dp))
                    // 自定义时长：和「切换间隔」对话框里的自定义秒数同一套做法
                    // （只收 ASCII 数字，越界由按钮的 enabled 拦住）。
                    Text(
                        stringResource(R.string.pause_custom_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = LocalAccentColor.current
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = customMinutes,
                            onValueChange = { input ->
                                // ASCII digits only: isDigit() also accepts
                                // non-ASCII digits, which toIntOrNull() rejects.
                                customMinutes = input.filter { c -> c in '0'..'9' }
                                    .take(5)
                            },
                            label = { Text(stringResource(R.string.pause_custom_minutes)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        HiButton(
                            text = stringResource(R.string.action_ok),
                            submit = true,
                            cornerRadius = 14.dp,
                            enabled = (customMinutes.toLongOrNull() ?: 0L) in 1..MAX_SNOOZE_MINUTES,
                            onClick = {
                                val minutes = customMinutes.toLongOrNull() ?: return@HiButton
                                showSnoozeDialog = false
                                customMinutes = ""
                                onSnooze(minutes * 60_000L)
                            },
                        )
                    }
                    Text(
                        stringResource(R.string.pause_custom_hint, MAX_SNOOZE_MINUTES),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSnoozeDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupCard(
    group: WallpaperGroup,
    mediaCount: Int,
    onOpen: (Long) -> Unit,
    onLongPress: (Long) -> Unit,
    onToggleEnabled: (Long, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    selectionMode: Boolean = false,
    isSelected: Boolean = false,
) {
    // 按压反馈用的 interactionSource（与下面 combinedClickable 共用）。
    // 进场淡入**已移除**：`rememberEnterAlpha` 用的是 `remember`，而 LazyColumn
    // 会把滑出视野的 item 整个丢弃，所以每次滑回来 alpha 都从 0 重新动画到 1 ——
    // 快速滑动时新进视野的卡片先透明一帧再淡入（alpha<1 还会额外强制一层离屏
    // 图层），肉眼看到的就是"一闪一闪、跟不上手指"。列表的进场感改由
    // `Modifier.animateItemPlacement` 负责：只在真正插入/让位时位移，滚动不参与。
    val cardInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    // 点击/长按的 lambda 按 (group.id, 回调) remember：不 remember 的话每次重组都会
    // 生成新实例，combinedClickable 的节点参数被判"变了"而重建（按压反馈会断一下）。
    val onClick = remember(group.id, onOpen) { { onOpen(group.id) } }
    val onLongClick = remember(group.id, onLongPress) { { onLongPress(group.id) } }
    // 渐变卡片：Miuix Card 只吃单色，这里改成自绘 Box + hiCardBrush()。
    androidx.compose.foundation.layout.Box(
        modifier = modifier
            .fillMaxWidth()
            // Long-press is the usual way into a multi-select list; a plain tap
            // still opens the group (or ticks it while selecting).
            // 按压反馈与 HiCard 一致：按下缩到 0.975，松手弹簧回弹（只走 transform）。
            .hiPressScale(cardInteraction)
            .combinedClickable(
                interactionSource = cardInteraction,
                indication = LocalIndication.current,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        // 底色：选中走主题色系渐变，启用/停用都走 hiCardBrush，靠 alpha 区分层次。
        val scheme = MaterialTheme.colorScheme
        val brush = when {
            isSelected -> androidx.compose.ui.graphics.Brush.linearGradient(
                listOf(
                    scheme.primaryContainer.copy(alpha = 0.75f),
                    scheme.primaryContainer.copy(alpha = 0.45f),
                )
            )
            group.isEnabled -> com.wallpaperswitcher.ui.theme.hiCardBrush()
            else -> com.wallpaperswitcher.ui.theme.hiCardBrush()
        }
        val shape = androidx.compose.foundation.shape.RoundedCornerShape(
            com.wallpaperswitcher.ui.theme.HiDims.CardCorner
        )
        // 背景 + 内容一起画在圆角裁剪里
        androidx.compose.foundation.layout.Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(brush),
        ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = com.wallpaperswitcher.ui.theme.HiDims.RowHorizontal,
                    vertical = com.wallpaperswitcher.ui.theme.HiDims.RowVertical,
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 图标：HyperOS 风格的圆角方块（不再是渐变圆底）。
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (group.isEnabled) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    // The group "type" column is a legacy artifact (groups mix
                    // images/videos/GIFs now and nothing writes it any more), so
                    // the card icon is a single generic one.
                    Icons.Outlined.Image,
                    contentDescription = null,
                    tint = if (group.isEnabled)
                        LocalAccentColor.current.takeIf { it != Color.Unspecified }
                            ?: MaterialTheme.colorScheme.primary
                    else
                        MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
            }

            Spacer(modifier = Modifier.width(com.wallpaperswitcher.ui.theme.HiDims.IconGap))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        group.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        color = if (group.isEnabled)
                            MaterialTheme.colorScheme.onSurface
                        else
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                    if (mediaCount > 0) {
                        Spacer(modifier = Modifier.width(8.dp))
                        // 媒体数小徽章
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                "$mediaCount",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    // 媒体数量已经在标题右边的徽章里，这里只说「应用到哪」（桌面 / 锁屏 /
                    // 桌面 + 锁屏）；否则一行里出现两次同一个数字（"3120 … 共 3120 个媒体"）。
                    if (mediaCount > 0) {
                        // 用完整标签（桌面 / 锁屏 / 桌面和锁屏）：这里一行放得下，
                        // 也不像"两者"那样要靠猜。短标签（两者）留给分组页那排等宽 Chip。
                        stringResource(WallpaperTarget.fromName(group.target).labelRes)
                    } else {
                        stringResource(R.string.group_no_media)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    // 名称很长时也只占一行，别把卡片撑成两行（用户报的排版问题）。
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (selectionMode) {
                // Ticking is handled by the card's own click - the box is a
                // read-only indicator here, so tapping it does not fight the
                // card's selection toggle.
                Checkbox(checked = isSelected, onCheckedChange = null)
            } else {
                Switch(
                    checked = group.isEnabled,
                    onCheckedChange = { onToggleEnabled(group.id, it) },
                    colors = com.wallpaperswitcher.ui.theme.hiSwitchColors(),
                )
            }
        }
        }
    }
}


@Composable
private fun EmptyGroupsHint(onNewGroup: () -> Unit) {
    // HyperOS/Miuix 容器式空态，与订阅、分组详情共用（见 HiUi.HiEmptyState）。
    // 空状态一定给一个"下一步"的按钮：只说"还没有分组"用户还得自己找入口。
    HiEmptyState(
        title = stringResource(R.string.empty_groups_title),
        hint = stringResource(R.string.empty_groups_hint),
        icon = Icons.Outlined.Image,
        actionLabel = stringResource(R.string.action_new_group),
        onAction = onNewGroup,
        modifier = Modifier.padding(vertical = 48.dp),
    )
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun CreateGroupDialog(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    var name by remember { mutableStateOf("") }

    HiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_new_group_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.label_group_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    stringResource(R.string.new_group_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank()) onCreate(name) },
                enabled = name.isNotBlank()
            ) {
                Text(stringResource(R.string.action_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

/**
 * 首页内嵌的「下一张」预览卡：直接显示下一张的缩略图，不再有「预览下一张」
 * 按钮（用户要求）。视频取第 10% 的一帧做封面，避免黑帧。
 */
@Composable
private fun NextPreviewCard(
    previewFlow: kotlinx.coroutines.flow.StateFlow<com.wallpaperswitcher.data.WallpaperImage?>,
    /** 素材 uri -> 缩略图宽高比（见 HomeScreen；页头滚出视野后卡片会被销毁重建）。 */
    aspectCache: MutableMap<String, Float>,
) {
    // 在这里 collect：每 5 秒的预览刷新只让这张卡片重组，不再带动整个首页。
    // 用 .value 取成普通 val（后面有智能转换，delegated property 转不了）。
    val image = previewFlow.collectAsStateWithLifecycle().value
    val context = androidx.compose.ui.platform.LocalContext.current
    val isVideo = image != null && image.mediaType.equals("VIDEO", ignoreCase = true)
    // 缩略图尺寸跟素材走，而不是写死一个 200dp 的框：
    //  1) 优先用库里记的 width/height（图片导入时就有）；
    //  2) 库里没有（视频/老旧行）时，用 Coil 真正解码出来的那张缩略图尺寸，
    //     拿到后立刻改成对应的宽高比 —— 竖视频就是竖框，横视频就是横框；
    //  3) 高度再夹到 [PREVIEW_MIN_H, PREVIEW_MAX_H]，竖图不会把整张卡片撑爆。
    // 解码出的比例存进 aspectCache：卡片重建时第一帧就是正确比例，不再"先 16:9
    // 再跳一下"（跳的那一下会带着整页内容一起位移）。
    val cacheKey = image?.uri
    // 注意：**不按 cacheKey 重置**。以前换了图片会先回到 null → 用 16:9 兜底 →
    // 解码完再变成本身比例，高度连跳两次（点"立即切换壁纸"时的抖动）。
    // 现在保留上一张的比例，直到新图解码出真实比例再一次性更新。
    var loadedAspect by remember {
        mutableStateOf(cacheKey?.let { aspectCache[it] })
    }
    val aspect = (
        loadedAspect
            ?: if (image != null && image.width > 0 && image.height > 0) {
                image.width.toFloat() / image.height.toFloat()
            } else {
                16f / 9f
            }
        ).coerceIn(PREVIEW_MIN_ASPECT, PREVIEW_MAX_ASPECT)
    Column(modifier = Modifier.fillMaxWidth()) {
        androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            // 先按"铺满宽度"算理想高度；超过上限就高度封顶、宽度一起收窄，
            // 这样缩略图的框始终等于素材宽高比，不会出现左右/上下大片空白。
            val idealH = maxWidth / aspect
            val targetH = idealH.coerceAtMost(PREVIEW_MAX_H).coerceAtLeast(PREVIEW_MIN_H)
            // 高度用动画过渡：换图（比例不同）时框平滑伸缩，而不是瞬间跳一截、
            // 把下面的标题和按钮一起顶一下。
            val boxH by androidx.compose.animation.core.animateDpAsState(
                targetValue = targetH,
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = HiMotion.MediumMs,
                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                ),
                label = "previewBoxHeight",
            )
            val boxW = (boxH * aspect).coerceAtMost(maxWidth)
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    // 预览图**按素材宽高比**定框、居中显示，并用 ContentScale.Fit：
                    // 之前为了和图下文字左对齐改成"铺满宽度 + Crop"，竖图会被上下裁掉
                    // （用户报告"竖屏图显示不全"）。宁可两侧留一点空白，也不能裁图。
                    modifier = Modifier
                        .width(boxW)
                        .height(boxH)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    if (image != null) {
                        // 请求对象按素材 remember（和上面 loadedAspect 同一把 key）：
                        // 以前每次重组都新建一个 ImageRequest，滚动进出页头、每 5 秒
                        // 的预览刷新都会把它重发一遍。
                        val request = remember(image.uri, image.thumbPath, isVideo) {
                            coil.request.ImageRequest.Builder(context)
                                // 远程图片（订阅/WebDAV）：预览卡读本地 480px 缩略图 ——
                                // 直接给 http 地址会 401（WebDAV 需要 Basic 认证）导致白屏。
                                .data(
                                    image.thumbPath.takeIf { it.isNotBlank() }
                                        ?.let { java.io.File(it) }
                                        ?: image.uri
                                )
                                .apply { if (isVideo) videoFramePercent(0.1) }
                                // 不用 crossfade：这张卡会随滚动反复进出组合，
                                // 每进一次都重放一次淡入，滑起来就是一闪一闪的。
                                .build()
                        }
                        AsyncImage(
                            model = request,
                            contentDescription = null,
                            // Fit：框的宽高比是"入库时记的比例/解码出的比例"，对极端长图
                            // 可能被 clamp 过；Fit 保证任何情况下都是完整图片。
                            contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                            // 拿到真实缩略图后按它的宽高比调整框：视频原件常常没有
                            // 宽高元数据，只有解码出来才知道是竖屏还是横屏。
                            onSuccess = { success ->
                                val d = success.result.drawable
                                if (d.intrinsicWidth > 0 && d.intrinsicHeight > 0) {
                                    val decoded =
                                        d.intrinsicWidth.toFloat() / d.intrinsicHeight.toFloat()
                                    loadedAspect = decoded
                                    // 记进页面级缓存：这张卡片滚出视野后会被销毁，
                                    // 下次重建直接从缓存拿到比例，不用再等一次解码。
                                    cacheKey?.let { key ->
                                        if (aspectCache.size > 64) aspectCache.clear()
                                        aspectCache[key] = decoded
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
        // 名称 + 「视频」标记：缩略图下面一行。
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.home_next_preview_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = image?.displayName?.takeIf { it.isNotBlank() }
                    ?.let { com.wallpaperswitcher.ui.theme.decodeNameForDisplay(it) }
                    ?: stringResource(R.string.home_next_preview_unknown),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (isVideo) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.home_next_preview_video),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.12f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/**
 * 首页「运行信息」：只看不改。原来那个自动切换开关已移除，改为把当前状态
 * 摊开写在这里（暂停到几点、引擎在不在跑）。
 */

/** 首页「下一张」缩略图的高度与宽高比范围：竖图不至于撑爆卡片，横图不至于太扁。 */
private val PREVIEW_MIN_H = 120.dp
private val PREVIEW_MAX_H = 190.dp
private const val PREVIEW_MIN_ASPECT = 0.5f   // 1:2 竖图
private const val PREVIEW_MAX_ASPECT = 2.4f   // ~21:9 横图
