package com.wallpaperswitcher.ui

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.input.nestedscroll.nestedScroll
import android.widget.Toast
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import com.wallpaperswitcher.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wallpaperswitcher.ui.screens.*
import com.wallpaperswitcher.ui.theme.HiMotion
import com.wallpaperswitcher.viewmodel.WallpaperViewModel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WallpaperSwitcherApp(
    viewModel: WallpaperViewModel,
    /** A pending ACTION_SEND payload (see MainActivity); null when there is none. */
    sharePayload: SharePayload? = null,
    /** Called once the payload has been taken over by the UI. */
    onShareHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()
    // Save the current screen so opening the system live-wallpaper picker
    // (or any activity recreation) returns to the same page instead of
    // falling back to the home/group list.
    var currentScreen by rememberSaveable(stateSaver = ScreenSaver) {
        mutableStateOf<Screen>(Screen.Home)
    }
    /**
     * 每个 Tab 的"上次停在哪一屏"。
     *
     * 用户的要求是：从某个 Tab 离开、再点回来，**还是离开时那一屏**（不要重置）。
     * WebDAV 的目录浏览是 Tab 内部状态（本来就保留），但"订阅 → 某个源的文章列表"
     * "设置 → 某个子页面"是 app 级 currentScreen，切 Tab 会被覆盖成根页 —— 这三个
     * slot 就是记这个的：切走时记下，点回 Tab 时还原。
     *
     * 只记"自解释"的页面（各自进入时会自己按 id 拉数据）：分组详情不在此列 ——
     * 它依赖点进来时的 selectGroup()，裸还原会是一个空页。
     */
    var homeTabScreen by remember { mutableStateOf<Screen>(Screen.Home) }
    var subsTabScreen by remember { mutableStateOf<Screen>(Screen.Subscriptions) }
    var settingsTabScreen by remember { mutableStateOf<Screen>(Screen.Settings) }
    /** 把当前所在页面记进它所属 Tab 的槽位（只在"点底栏离开"时调用）。 */
    fun rememberTabPosition() {
        when (val screen = currentScreen) {
            is Screen.Home, is Screen.GroupDetail -> homeTabScreen = screen
            is Screen.Subscriptions, is Screen.SubscriptionArticles -> subsTabScreen = screen
            is Screen.Settings, is Screen.Recent, is Screen.Storage,
            is Screen.WallpaperSettings, is Screen.SwitchMethods, is Screen.FolderScan,
            is Screen.ButtonAppearance, is Screen.Appearance, is Screen.OnlineSources,
            -> settingsTabScreen = screen
            else -> Unit
        }
    }

    // 订阅源文章的全屏页面（画在普通窗口里，视频只在非对话框窗口里能合成）。
    // 视频还是图片由 RssArticleScreen **按正文内容**判，打开时只管把文章交过去。
    var rssArticle by remember {
        mutableStateOf<com.wallpaperswitcher.data.RssArticle?>(null)
    }
    /**
     * 从**文章界面**点「编辑」打开的源编辑器（sourceId）。
     *
     * 它叠在文章之上，而不是替换当前页：用户从文章里点编辑，期望的是
     * 「原地进编辑页，返回还回到这篇文章」，而不是先退回订阅列表再进编辑
     * （那样既闪一下列表，返回也只能回到列表）。
     */
    var articleEditorSourceId by remember { mutableStateOf<Long?>(null) }
    // 分享入库: media opens the group picker; text (a subscription URL / 阅读
    // 分享链接) jumps to 订阅 and prefills the existing import dialog.
    var sharedMedia by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var sharedImportText by remember { mutableStateOf<String?>(null) }
    // 首启自检向导: auto-open once (a missing settings row reads as "not
    // done"), then re-openable from 设置 → 使用向导.
    val wizardDone by viewModel.setupWizardDone.collectAsStateWithLifecycle()
    // 订阅源列表：`StateFlow.value` 不是 Compose 快照状态，直读不会建立订阅 ——
    // 源列表是异步从库里查出来的，首帧为空且**加载完成后也不会重组**（表现为
    // 「登录」按钮不出现、文章覆盖层拿不到源）。改成收集状态。
    val rssSources by viewModel.rssSources.collectAsStateWithLifecycle()
    var showWizard by rememberSaveable { mutableStateOf(false) }
    var wizardAutoShown by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(wizardDone) {
        if (!wizardDone && !wizardAutoShown) {
            wizardAutoShown = true
            showWizard = true
        }
    }
    LaunchedEffect(sharePayload) {
        when (val payload = sharePayload) {
            is SharePayload.Media -> {
                rssArticle = null
                sharedMedia = payload.uris
                onShareHandled()
            }
            is SharePayload.Link -> {
                rssArticle = null
                sharedImportText = payload.text
                currentScreen = Screen.Subscriptions
                onShareHandled()
            }
            null -> Unit
        }
    }

    // Toast 消息
    // 启动后预热订阅源图标（见 WallpaperViewModel.prefetchRssIcons）：让切到订阅页时
    // 首帧不用再同时发十几个图标请求 + 解码。
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(1_500)
        viewModel.prefetchRssIcons()
    }

    LaunchedEffect(Unit) {
        viewModel.toastMessage.collectLatest { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // Long instructions (e.g. which button to tap in the system live-wallpaper
    // dialog). A normal toast is gone in ~2s - and the system dialog covers the
    // app immediately afterwards - so these are shown as a non-touchable
    // floating bubble for several seconds, with a repeated toast as fallback
    // when the overlay permission is not granted.
    LaunchedEffect(Unit) {
        viewModel.hintMessage.collectLatest { msg ->
            if (!com.wallpaperswitcher.wallpaper.HintOverlay.show(context, msg)) {
                com.wallpaperswitcher.wallpaper.HintOverlay.showLongToast(context, msg)
            }
        }
    }
    // 缓存 TTL + 一次性设置迁移 (both no-ops once done / while off).
    LaunchedEffect(Unit) {
        viewModel.sweepExpiredDownloads()
        viewModel.migrateLegacyQualityEnhance()
    }

    // HyperOS/MIUI 「动态壁纸服务」 is off: the system live-wallpaper screen closes
    // itself before it is drawn, so a tap on a picture looks like a no-op. Offer
    // the one page that holds the switch (see LiveWallpaperPermission).
    var liveWallpaperBlocked by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        viewModel.liveWallpaperBlocked.collect { liveWallpaperBlocked = true }
    }
    if (liveWallpaperBlocked) {
        AlertDialog(
            onDismissRequest = { liveWallpaperBlocked = false },
            title = { Text(stringResource(R.string.live_wallpaper_permission_title)) },
            text = { Text(stringResource(R.string.live_wallpaper_permission_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        liveWallpaperBlocked = false
                        com.wallpaperswitcher.engine.LiveWallpaperPermission
                            .openPermissionEditor(context)
                    }
                ) {
                    Text(stringResource(R.string.action_open_permission))
                }
            },
            dismissButton = {
                TextButton(onClick = { liveWallpaperBlocked = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
    if (sharedMedia.isNotEmpty()) {
        ShareImportDialog(
            viewModel = viewModel,
            uris = sharedMedia,
            onDismiss = { sharedMedia = emptyList() },
        )
    }
    if (showWizard) {
        SetupWizardDialog(
            viewModel = viewModel,
            onOpenContent = {
                showWizard = false
                viewModel.markSetupWizardDone()
                currentScreen = Screen.Home
            },
            onDismiss = {
                showWizard = false
                viewModel.markSetupWizardDone()
            },
        )
    }

    // Drop the hint the moment we come back to the foreground: leaving the
    // system live-wallpaper dialog (after tapping 设为壁纸, or by cancelling)
    // resumes this activity, and the instruction is no longer useful then.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                com.wallpaperswitcher.wallpaper.HintOverlay.dismiss()
                // 一次性说明：带着已生效的动态壁纸回来、而「锁屏独立定时」还开着时，
                // 点明"锁屏跟随动态壁纸更省电"这个取舍（见
                // WallpaperViewModel.maybeShowLockFollowHint：条件不满足时它是空操作）。
                viewModel.maybeShowLockFollowHint()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Show the actual group name in the detail page's top bar instead of a
    // generic "分组详情" label.
    val selectedGroup by viewModel.selectedGroup.collectAsStateWithLifecycle()

    // Owned here, not inside SubscriptionScreen: opening a source swaps that
    // screen out of the composition, and a locally remembered scroll state would
    // be thrown away - the card list jumped back to the top on every return.
    val subscriptionsListState = androidx.compose.foundation.lazy.rememberLazyListState()

    // 设置页的滚动位置同理（同一类问题）：它是一整条 verticalScroll 的 Column，
    // 状态如果在页面内部 remember，从这里跳到「存储/最近」再返回就会新建一个
    // → 回到顶部。由这里持有，返回时停在原来的位置。
    val settingsScrollState = androidx.compose.foundation.lazy.rememberLazyListState()

    // 订阅源列表的「多选」入口从列表上方那一行搬到了顶栏：那一行会在标题
    // 下方留出一整条空白（用户反馈「订阅与文章间有空白」）。顶栏点击后把
    // 计数 +1，列表页收到变化即进入多选模式。
    var sourceSelectionRequest by remember { mutableStateOf(0) }

    // 登录 / 编辑是从「某个源的文章列表」打开的：退出时要回到那个文章列表，
    // 而不是一路退到订阅的源列表（用户反馈）。
    var returnToSourceId by remember { mutableStateOf<Long?>(null) }
    /** 编辑源保存成功一次 +1：文章列表据此重新抓取（阅读保存后也是重载）。 */
    var editorReload by remember { mutableStateOf(0) }
    // 编辑源的「保存」和「⋮」放在**应用顶栏**（阅读也在菜单栏）：编辑页自己再画
    // 一行会变成两处保存、标题也重复。编辑页把动作注册进来，顶栏按钮直接调用。
    var editorActions by remember {
        mutableStateOf<com.wallpaperswitcher.ui.screens.RssEditorActions?>(null)
    }
    var editorMenuOpen by remember { mutableStateOf(false) }
    fun leaveSourceEditor() {
        val target = returnToSourceId
        returnToSourceId = null
        currentScreen = target?.let { Screen.SubscriptionArticles(it) } ?: Screen.Subscriptions
    }

    // ---- 主页面（底栏四个 Tab）切换：底栏点击与左右滑动共用同一段逻辑 ----
    val onSubscriptionsTab = currentScreen is Screen.Subscriptions ||
        currentScreen is Screen.SubscriptionArticles ||
        currentScreen is Screen.RssLogin ||
        currentScreen is Screen.RssSourceEdit
    val currentTabIndex = when {
        currentScreen.isSettingsPage() -> 3
        currentScreen is Screen.WebDav -> 2
        onSubscriptionsTab -> 1
        else -> 0
    }
    val selectTab: (Int) -> Unit = { index ->
        // 离开子页时顺手关掉它自己的浏览器叠层。
        rssArticle = null
        // 先把"当前这一屏"记到它所属 Tab 的槽位里（切回来还在这里）。
        rememberTabPosition()
        currentScreen = when (index) {
            1 -> subsTabScreen
            2 -> Screen.WebDav
            3 -> settingsTabScreen
            else -> {
                // 首页那一格也可能是分组详情：还原它要顺手把分组选上，
                // 否则页面回来了但数据是空的（详情页靠 selectGroup 填数据）。
                val target = homeTabScreen
                if (target is Screen.GroupDetail) {
                    viewModel.selectGroup(target.groupId)
                    viewModel.prefetchGroupThumbnails(target.groupId)
                }
                target
            }
        }
    }

    // 顶栏标题（Miuix 的 TopAppBar 接收 String，这里先算好）。
    val screenTitle: String = when (currentScreen) {
                            is Screen.Home -> stringResource(R.string.title_home)
                            is Screen.GroupDetail -> selectedGroup?.name
                                ?: stringResource(R.string.title_group_detail)
                            is Screen.Settings -> stringResource(R.string.title_settings)
                            is Screen.WebDav -> stringResource(R.string.nav_webdav)
                            is Screen.Subscriptions,
                            is Screen.SubscriptionArticles ->
                                stringResource(R.string.title_subscriptions)
                            is Screen.RssLogin -> stringResource(R.string.rss_login_title)
                            is Screen.RssSourceEdit -> stringResource(R.string.rss_edit_title)
                            is Screen.Recent -> stringResource(R.string.recent_title)
                            is Screen.Storage -> stringResource(R.string.storage_title)
                            is Screen.WallpaperSettings ->
                                stringResource(R.string.settings_page_wallpaper)
                            is Screen.SwitchMethods ->
                                stringResource(R.string.settings_page_switch)
                            is Screen.FolderScan ->
                                stringResource(R.string.settings_page_scan)
                            is Screen.ButtonAppearance ->
                                stringResource(R.string.settings_page_button)
                            is Screen.Appearance ->
                                stringResource(R.string.settings_page_appearance)
                            is Screen.OnlineSources ->
                                stringResource(R.string.settings_online_sources)
                        }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            // HyperOS/Miuix 风格：左对齐大标题、透明底，内容从标题下方滚过。
            // Miuix 顶栏：MIUI/HyperOS 那种左对齐大标题、透明底。
            // 紧凑标题栏（自绘，见 HiCompactTopBar）：Miuix TopAppBar 会为折叠大标题
            // 常驻预留 48dp，首页顶部因此空出一大块。
            com.wallpaperswitcher.ui.theme.HiCompactTopBar(
                title = screenTitle,
                // 顶层 Tab 没有返回键；子页有。标题的起始偏移按它做过渡。
                hasBack = !currentScreen.isTopLevelTab(),
                navigationIcon = {
                    // 只有真正的子页面才显示返回箭头；「订阅」「设置」是底栏的
                    // 顶层标签，返回箭头会让它们看起来像详情页。
                    val isSubScreen = currentScreen is Screen.GroupDetail ||
                        currentScreen is Screen.SubscriptionArticles ||
                        currentScreen is Screen.RssLogin ||
                        currentScreen is Screen.RssSourceEdit ||
                        currentScreen is Screen.Recent ||
                        currentScreen is Screen.Storage ||
                        currentScreen is Screen.WallpaperSettings ||
                        currentScreen is Screen.SwitchMethods ||
                        currentScreen is Screen.FolderScan ||
                        currentScreen is Screen.ButtonAppearance ||
                        currentScreen is Screen.Appearance ||
                        currentScreen is Screen.OnlineSources
                    // 返回箭头**不做淡入/缩放动画**（用户要求：进入订阅详情等子页
                    // 不要任何过渡）。直接显隐，不会有一帧"从 0.8 放大到 1"的跳动。
                    if (isSubScreen) {
                        IconButton(onClick = {
                            if (rssArticle != null) {
                                // The browser overlay sits on top: close it first.
                                rssArticle = null
                            } else {
                                when (currentScreen) {
                                    is Screen.SubscriptionArticles ->
                                        currentScreen = Screen.Subscriptions
                                    // 从文章列表打开的登录/编辑：回到那个源。
                                    is Screen.RssLogin, is Screen.RssSourceEdit ->
                                        leaveSourceEditor()
                                    // 设置子页：顶栏箭头和系统返回键走同一条路
                                    // （都回设置页）。之前这里一律回首页，和页面
                                    // 自己注册的 BackHandler 行为不一致。
                                    is Screen.WallpaperSettings, is Screen.SwitchMethods,
                                    is Screen.FolderScan, is Screen.ButtonAppearance,
                                    is Screen.Appearance, is Screen.OnlineSources,
                                    is Screen.Recent, is Screen.Storage ->
                                        currentScreen = Screen.Settings
                                    else -> currentScreen = Screen.Home
                                }
                            }
                        }) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                stringResource(R.string.action_back)
                            )
                        }
                    }
                },
                actions = {
                    when (val screen = currentScreen) {
                        is Screen.Subscriptions -> {
                            // 显示方式切换：卡片列表 ⇄ 缩略图网格（站点图标）。
                            // 持久化在设置里，重进/重启后保持。
                            val gridView by viewModel.rssGridView
                                .collectAsStateWithLifecycle()
                            IconButton(onClick = { viewModel.setRssGridView(!gridView) }) {
                                Icon(
                                    if (gridView) Icons.AutoMirrored.Filled.ViewList
                                    else Icons.Filled.GridView,
                                    contentDescription = stringResource(
                                        if (gridView) R.string.cd_rss_view_list
                                        else R.string.cd_rss_view_grid
                                    ),
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            IconButton(onClick = { sourceSelectionRequest++ }) {
                                Icon(
                                    Icons.Filled.Checklist,
                                    contentDescription = stringResource(R.string.cd_select_sources),
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                        is Screen.SubscriptionArticles -> {
                            // 登录 / 编辑 属于「这个源」而不是列表，放进顶栏后
                            // 列表页不再需要它们占一整行。
                            val thisSource = rssSources
                                .firstOrNull { it.id == screen.sourceId }
                            // 阅读的 `menu_login` 只在源配了 loginUrl 时可见：
                            // 没配登录的源点了只会打开源首页，是纯粹的误导。
                            if (thisSource?.let { rssHasLogin(it) } == true) {
                                TextButton(onClick = {
                                    // 全屏文章是**叠在当前页之上**的覆盖层（见下面
                                    // 的 OverlayEnter），不清掉它就会盖住新页面 ——
                                    // 从文章界面点「编辑」时编辑页被图片/视频挡住
                                    // 就是这个原因。返回箭头一直是对的，这两个按钮
                                    // 漏了（用户反馈）。
                                    rssArticle = null
                                    returnToSourceId = screen.sourceId
                                    currentScreen = Screen.RssLogin(screen.sourceId)
                                }) {
                                    Text(stringResource(R.string.rss_login))
                                }
                            }
                            // 切换布局：循环 1→2→3→4→1，并把结果存回源
                            // （`articleStyle`）。当前档位由 ViewModel 从库里现读，
                            // 所以连点也一次一档。**不弹提示**：列表自己就变了样，
                            // 再说一句「已切换为某某」是多余的。
                            IconButton(onClick = {
                                uiScope.launch {
                                    viewModel.rssCycleArticleStyle(screen.sourceId)
                                }
                            }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ViewList,
                                    contentDescription = stringResource(R.string.rss_switch_layout),
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            TextButton(onClick = {
                                // 文章开着的时候：把编辑器**叠在文章之上**，不切屏。
                                // 切屏会先露出订阅列表（闪一下），而且返回只能回到
                                // 列表 —— 用户的期望是返回还回到这篇文章。
                                if (rssArticle != null) {
                                    articleEditorSourceId = screen.sourceId
                                } else {
                                    returnToSourceId = screen.sourceId
                                    currentScreen = Screen.RssSourceEdit(screen.sourceId)
                                }
                            }) {
                                Icon(Icons.Outlined.Edit, null, Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(stringResource(R.string.rss_edit))
                            }
                        }
                        is Screen.RssSourceEdit -> {
                            // 阅读的 `menu/source_edit.xml`：保存 + 溢出菜单都在这。
                            // 菜单以这个三点为锚点弹出，所以内容必须画在这里。
                            TextButton(
                                enabled = editorActions != null,
                                onClick = { editorActions?.save?.invoke() },
                            ) {
                                Text(stringResource(R.string.rss_edit_save))
                            }
                            Box {
                                IconButton(onClick = { editorMenuOpen = true }) {
                                    Icon(Icons.Filled.MoreVert, contentDescription = null)
                                }
                                DropdownMenu(
                                    expanded = editorMenuOpen,
                                    onDismissRequest = { editorMenuOpen = false },
                                ) {
                                    // 阅读：`menu_login` 只在源配了 loginUrl 时可见。
                                    if (editorActions?.hasLogin?.invoke() == true) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.rss_login_title)) },
                                            onClick = {
                                                editorMenuOpen = false
                                                editorActions?.onLogin?.invoke()
                                            }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.rss_edit_debug)) },
                                        onClick = {
                                            editorMenuOpen = false
                                            editorActions?.debug?.invoke()
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.rss_edit_variable)) },
                                        onClick = {
                                            editorMenuOpen = false
                                            editorActions?.variables?.invoke()
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.rss_edit_clear_cookie)) },
                                        onClick = {
                                            editorMenuOpen = false
                                            editorActions?.clearCookie?.invoke()
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.rss_edit_copy)) },
                                        onClick = {
                                            editorMenuOpen = false
                                            editorActions?.copy?.invoke()
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.rss_edit_paste)) },
                                        onClick = {
                                            editorMenuOpen = false
                                            editorActions?.paste?.invoke()
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.rss_edit_share)) },
                                        onClick = {
                                            editorMenuOpen = false
                                            editorActions?.share?.invoke()
                                        }
                                    )
                                }
                            }
                        }
                        else -> Unit
                    }
                },

            )
        },
        bottomBar = {
            // 悬浮胶囊底栏（对应 Miuix 的 NavigationBar）。
            // items 必须 memo：不 remember 的话每次重组都新建 4 个 HiNavItem，
            // Miuix NavigationBar 会把列表判为"变了"而重建节点（掉帧来源之一）。
            val navHome = stringResource(R.string.nav_home)
            val navSubs = stringResource(R.string.nav_subscriptions)
            val navDav = stringResource(R.string.nav_webdav)
            val navSet = stringResource(R.string.nav_settings)
            val navItems = androidx.compose.runtime.remember(navHome, navSubs, navDav, navSet) {
                listOf(
                    com.wallpaperswitcher.ui.theme.HiNavItem(
                        label = navHome,
                        icon = Icons.Outlined.Home,
                        selectedIcon = Icons.Filled.Home,
                    ),
                    com.wallpaperswitcher.ui.theme.HiNavItem(
                        label = navSubs,
                        icon = Icons.Outlined.MenuBook,
                        selectedIcon = Icons.Filled.MenuBook,
                    ),
                    com.wallpaperswitcher.ui.theme.HiNavItem(
                        label = navDav,
                        icon = Icons.Outlined.Cloud,
                        selectedIcon = Icons.Filled.Cloud,
                    ),
                    com.wallpaperswitcher.ui.theme.HiNavItem(
                        label = navSet,
                        icon = Icons.Outlined.Settings,
                        selectedIcon = Icons.Filled.Settings,
                    ),
                )
            }
            com.wallpaperswitcher.ui.theme.HiNavigationBar(
                items = navItems,
                selectedIndex = currentTabIndex,
                onSelect = selectTab,
            )
        }
    ) { padding ->
        // 全屏文章页（播放器 / 收集页）是叠层：返回键/手势必须先关它，
        // 不能漏到下面的常规返回处理（以前图片收集页按返回不退出就是这个原因：
        // 这里只判了视频那个状态，收集页的状态没人管）。
        //
        // 从文章里打开的**源编辑器**自己在叠层处注册了 BackHandler（见下），
        // 因为 BackHandler 是后注册者优先：写在这里会被编辑页内部的处理器抢先，
        // 那样返回会退回订阅列表，而不是回到那篇文章。
        if (rssArticle != null && articleEditorSourceId == null) {
            BackHandler { rssArticle = null }
        }
        // Handle system back button for non-home screens (only while the
        // article overlay is closed, so back never hits both at once).
        //
        // 「设置」和「订阅」是底栏的顶层标签：它们的返回键**直接退出应用**，
        // 不再跳到首页 —— 从首页跳过去、按返回又回到首页，看起来就像返回没生效。
        // 所以这两个标签不注册 BackHandler，交给系统默认行为（结束 Activity）。
        // 只有真正有父页面的子页面（分组详情 / 文章列表 / 登录 / 编辑 /
        // 最近 / 存储）才拦截返回。
        val backHandled = when (currentScreen) {
            is Screen.Home, is Screen.Settings, is Screen.Subscriptions,
            is Screen.WebDav -> false
            else -> true
        }
        if (backHandled && rssArticle == null && articleEditorSourceId == null) {
            BackHandler {
                com.wallpaperswitcher.util.AppLog.d(
                    "NavBack",
                    "generic back: currentScreen=$currentScreen editorOpen=${articleEditorSourceId != null}",
                )
                // Back goes to the logical parent, not always the home screen.
                when (currentScreen) {
                    is Screen.SubscriptionArticles -> currentScreen = Screen.Subscriptions
                    // 登录/编辑返回时回到打开它的文章列表（见 leaveSourceEditor）。
                    is Screen.RssLogin, is Screen.RssSourceEdit -> leaveSourceEditor()
                    is Screen.Recent, is Screen.Storage,
                    is Screen.WallpaperSettings, is Screen.SwitchMethods,
                    is Screen.FolderScan, is Screen.ButtonAppearance,
                    is Screen.Appearance -> currentScreen = Screen.Settings
                    else -> currentScreen = Screen.Home
                }
            }
        }

        // 记住上一个顶层 Tab：进入子页面时它要继续画，作为 push 动画的背景。
        // 否则切走的那一帧 tab 已隐藏、子页面还在滑入 → 中间会闪一帧空页。
        var lastTab by remember { mutableStateOf<Screen>(Screen.Home) }
        if (currentScreen.isTopLevelTab()) lastTab = currentScreen
        val subScreenShown = !currentScreen.isTopLevelTab()
        // 内层列表的滚动通过 nestedScroll 冒泡给顶栏，触发折叠/展开。
        Box(
            modifier = Modifier
                .padding(padding)
                // 左右滑动切主页面：只在**主页面**（底栏四个 Tab）时生效；
                // 子页面里滑动不抢手势（返回靠返回键）。横向滑动超过 44dp 即切换。
                // detectHorizontalDragGestures 会尊重子控件已消费的手势，
                // 所以网格/查看器里的横向滚动不会被误判成切页。
                .pointerInput(currentScreen) {
                    if (!currentScreen.isTopLevelTab()) return@pointerInput
                    val thresholdPx = 44.dp.toPx()
                    var drag = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { drag = 0f },
                        onHorizontalDrag = { _, amount -> drag += amount },
                        onDragEnd = {
                            when {
                                drag > thresholdPx ->
                                    selectTab((currentTabIndex - 1).coerceAtLeast(0))
                                drag < -thresholdPx ->
                                    selectTab((currentTabIndex + 1).coerceAtMost(3))
                            }
                        },
                    )
                },
        ) {
            // 顶层 Tab 常驻组合：切 Tab 只切可见性，不再"销毁旧页 + 从零重建新页"。
            // 之前每次切换都要重跑页面骨架、LazyColumn 首屏与 Flow 冷启动，
            // 真机首帧 150–700ms；常驻后这些成本只在首次进入付一次。
            // 本轮先接 Home 与 Settings，其余 Tab 仍走下面的 AnimatedContent。
            // 首页当前是否真的显示在最前面（被分组页/文章页盖住时也算"不在前"）。
            // 传给 HomeScreen 关掉它的两个后台轮询，见 HomeScreen 的 active 参数。
            // Tab 是常驻组合的（切走再回来**保留原界面与滚动位置**，用户要的就是这个）。
            // active 只用来决定"要不要画"和"要不要跑后台轮询"。
            val homeShown = currentScreen is Screen.Home ||
                (subScreenShown && lastTab is Screen.Home)
            TabSlot(
                active = homeShown
            ) {
                HomeScreen(
                    viewModel = viewModel,
                    active = homeShown,
                    onGroupClick = { groupId ->
                        // 先把首屏缩略图丢给 Coil，再导航：分组详情第一帧就不用等解码。
                        viewModel.prefetchGroupThumbnails(groupId)
                        viewModel.selectGroup(groupId)
                        // 把分组名与数量一起带过去：子页面首帧就能画出页头。
                        val g = viewModel.groups.value.firstOrNull { it.id == groupId }
                        currentScreen = Screen.GroupDetail(
                            groupId = groupId,
                            initialName = g?.name.orEmpty(),
                            initialCount = viewModel.mediaCounts.value[groupId] ?: 0,
                        )
                    },
                )
            }
            TabSlot(
                active = currentScreen is Screen.Settings ||
                    (subScreenShown && lastTab is Screen.Settings)
            ) {
                SettingsScreen(
                    viewModel = viewModel,
                    onOpenScreen = { currentScreen = it },
                    onOpenWizard = { showWizard = true },
                    scrollState = settingsScrollState,
                )
            }
            // 网盘页：active 传下去，让"预热各源根目录"只在页面真的被打开时才发
            // （以前它在组合时无条件触发，冷启动第一秒就开始连不可达的 SMB/WebDAV 源）。
            val webDavShown = currentScreen is Screen.WebDav ||
                (subScreenShown && lastTab is Screen.WebDav)
            TabSlot(
                active = webDavShown
            ) {
                WebDavScreen(viewModel = viewModel, active = webDavShown)
            }
            TabSlot(
                active = currentScreen is Screen.Subscriptions ||
                    (subScreenShown && lastTab is Screen.Subscriptions)
            ) {
                SubscriptionScreen(
                    viewModel = viewModel,
                    listState = subscriptionsListState,
                    selectionRequest = sourceSelectionRequest,
                    onSelectionRequestHandled = { sourceSelectionRequest = 0 },
                    // 分享入库（文本）：预填订阅导入对话框（见 SharePayload.Link）。
                    prefillImport = sharedImportText,
                    onPrefillConsumed = { sharedImportText = null },
                    onOpenArticles = { sourceId ->
                        currentScreen = Screen.SubscriptionArticles(sourceId)
                    },
                    // 单 URL / 网页型源：不把它当订阅源，直接用全屏浏览器打开。
                    onOpenBrowser = { source ->
                        rssArticle = com.wallpaperswitcher.data.RssArticle(
                            sourceId = source.id,
                            guid = "browse:${source.id}",
                            title = source.name,
                            link = source.url,
                            isRead = true,
                        )
                    },
                )
            }
            // 只做「进场」动画、不做退场：旧页面立即释放，动画期间只有目标页
            // 在合成。历史版本用整屏 crossfade 让两个重页面同屏动画，部分机型
            // 掉帧（见 git 历史）；这里保留了那个教训，动效只落在轻元素上。
            // 子页面（分组详情/文章/WebDAV 浏览）永远在四个常驻槽之上。
            AnimatedContent(
                targetState = currentScreen,
                // 子页面（分组详情 / 文章 / WebDAV 浏览）永远在四个常驻槽之上。
                // 子页面必须是**替换**而不是"盖在首页上"：给它一层不透明底色，
                // 滑入过程中看到的是新页面的背景，而不是底下的首页。
                // 顶层 Tab 时不画底色（否则会把四个常驻槽遮住）。
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(2f)
                    // 顶层 Tab 时整层**不画**。
                    //
                    // 为什么需要：切到 Tab 的那一帧，下面四个常驻槽会立刻开始画，而
                    // 这一层（zIndex 2f，压在它们上面）里 AnimatedContent 的旧内容可能
                    // 还要走完出场/尺寸过渡 —— 真机上就是用户报的
                    // "订阅点进源里，切到 webdav，瞬间两个界面都会出现"。
                    // 用 draw 门控而不是 if(...) 包住：子页面之间的过渡动画仍然保留。
                    .drawWithContent {
                        if (!currentScreen.isTopLevelTab()) drawContent()
                    }
                    .then(
                        if (currentScreen.isTopLevelTab()) {
                            Modifier
                        } else {
                            // 子页面（最近/存储/设置子页…）盖在常驻 Tab 之上：
                            // 底色之外还要吃掉空白处的点击，理由同分组页那一层。
                            Modifier
                                .background(MaterialTheme.colorScheme.background)
                                .pointerInput(Unit) { detectTapGestures { } }
                        }
                    ),
                transitionSpec = {
                    // HyperOS 风（用户选定）：新页从右侧 1/10 屏宽滑入 + 淡入，
                    // 旧页向左 1/20 屏宽微移 + 淡出；返回时方向相反。
                    // 用时：进场 280ms（强调减速），退场 150ms（强调加速）——退场更快，
                    // 两页同时在场的时间短，不会看到"半页新 + 半页旧"。
                    val enterFade = HiMotion.enter<Float>(HiMotion.PageMs)
                    val enterSlide = HiMotion.enter<IntOffset>(HiMotion.PageMs)
                    val exitFade = HiMotion.exit<Float>(HiMotion.ShortMs)
                    val exitSlide = HiMotion.exit<IntOffset>(HiMotion.ShortMs)
                    // 返回用的退场参数：比进入时更长（200ms），配合更大的位移，
                    // 否则 150ms + 5% 屏宽的"退场"看起来就像没有动画。
                    val backExitFade = HiMotion.exit<Float>(250)
                    val backExitSlide = HiMotion.exit<IntOffset>(250)
                    val forward = screenDepth(targetState) > screenDepth(initialState)
                    val backward = screenDepth(targetState) < screenDepth(initialState)
                    // 只要有一端是顶层 Tab（首页/订阅/WebDAV/设置），就**不做任何转场**。
                    // 之前 group detail → subscriptions 会被判成 backward（depth 1 → 0），
                    // 于是走"返回"分支：新页从左侧滑入 1/3 屏 —— 这就是用户看到的
                    // 「从分组详情切到订阅有空动画」。切 Tab 本就该瞬时。
                    val anyTopLevel = initialState.isTopLevelTab() || targetState.isTopLevelTab()
                    val pair: Pair<EnterTransition, ExitTransition> = when {
                        anyTopLevel ->
                            EnterTransition.None to ExitTransition.None
                        // 分组页：**直接替换**（用户要求：点分组进入不要动画）。
                        // 它的媒体行是异步查的，动画期间会看到"旧页 + 新页页头"混在一起。
                        targetState is Screen.GroupDetail ||
                            initialState is Screen.GroupDetail ->
                            EnterTransition.None to ExitTransition.None
                        // 订阅源文章列表（含图片 API 源）：**直接替换**（用户要求）。
                        // 进入时会立刻挂上一次后台刷新，动画期间新旧两页叠着，
                        // 图片一边加载一边滑入，观感是"抖一下"。
                        targetState is Screen.SubscriptionArticles ||
                            initialState is Screen.SubscriptionArticles ->
                            EnterTransition.None to ExitTransition.None
                        // 订阅的其它子页（登录 / 源设置）：**同样直接替换**。
                        // 这两页进入时会立刻起网络请求拉源信息，动画期间新旧两页叠着
                        // 加一次加载态闪动，观感比"没有动画"更差。
                        targetState is Screen.RssLogin ||
                            initialState is Screen.RssLogin ||
                            targetState is Screen.RssSourceEdit ||
                            initialState is Screen.RssSourceEdit ->
                            EnterTransition.None to ExitTransition.None
                        forward -> (
                            fadeIn(enterFade) + slideInHorizontally(enterSlide) { it / 10 }
                            ) to (
                            fadeOut(exitFade) + slideOutHorizontally(exitSlide) { -it / 20 }
                            )
                        // 返回：新页从左滑入 1/4 屏宽 + 淡入；旧页右移 1/8 + 淡出 200ms。
                        // 位移比进入（1/10）更大，是因为返回时用户刚离开这一页，
                        // 幅度够大才有"往回退一层"的感觉。
                        backward -> (
                            fadeIn(enterFade) + slideInHorizontally(enterSlide) { -it / 3 }
                            ) to (
                            fadeOut(backExitFade) +
                                slideOutHorizontally(backExitSlide) { it / 4 }
                            )
                        // 顶层标签之间：不过渡动画。
                        else -> EnterTransition.None to ExitTransition.None
                    }
                    // 尺寸一律 snap：默认 SizeTransform 会把新页从旧尺寸"长"过去。
                    (pair.first togetherWith pair.second) using
                        SizeTransform(clip = false) { _, _ -> snap() }
                },
                label = "hiScreen",
            ) { screen ->
            when (screen) {
                // 顶层 Tab（首页 / 设置）已在上面常驻渲染，这里不再重复组合。
                is Screen.Home, is Screen.Settings, is Screen.Subscriptions,
                is Screen.WebDav -> Unit
                // 分组详情**不进 AnimatedContent**：它是"直接替换"的页面，放到下面单独画，
                // 彻底避开 AnimatedContent 的尺寸/对齐处理（真机上曾看到"右下角先出现一小块"）。
                is Screen.GroupDetail -> Unit
                is Screen.Recent -> RecentScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.Settings },
                )
                is Screen.Storage -> StorageScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.Settings },
                )
                is Screen.WallpaperSettings -> WallpaperSettingsScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.Settings },
                )
                is Screen.SwitchMethods -> SwitchMethodsScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.Settings },
                )
                is Screen.FolderScan -> FolderScanScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.Settings },
                )
                is Screen.ButtonAppearance -> ButtonAppearanceScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.Settings },
                )
                is Screen.Appearance -> AppearanceScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.Settings },
                )
                is Screen.OnlineSources -> OnlineSourcesScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.Settings },
                )
                is Screen.SubscriptionArticles -> SubscriptionArticlesScreen(
                    viewModel = viewModel,
                    sourceId = screen.sourceId,
                    // 编辑源保存后重新载入（阅读：`RESULT_OK` → 重取源 + 丢分类缓存 +
                    // 重建页签）。这里用一个计数器当 key，回到列表即重抓一次。
                    editorReloadKey = editorReload,
                    // 视频还是图片由文章正文决定（见 RssArticleScreen），
                    // 这里两条回调都指向同一个全屏页面。
                    onOpenWeb = { article -> rssArticle = article },
                    onOpenVideo = { article -> rssArticle = article },
                )
                is Screen.RssLogin -> RssLoginScreen(
                    viewModel = viewModel,
                    sourceId = screen.sourceId,
                    onDone = { leaveSourceEditor() }
                )
                is Screen.RssSourceEdit -> RssSourceEditScreen(
                    viewModel = viewModel,
                    sourceId = screen.sourceId,
                    onLogin = { id ->
                        returnToSourceId = id
                        currentScreen = Screen.RssLogin(id)
                    },
                    // 顶栏的「保存 / ⋮」由编辑页注册（见 editorActions）。
                    onActionsReady = { editorActions = it },
                    onDone = { saved ->
                        if (saved) editorReload++
                        leaveSourceEditor()
                    }
                )
            }
            }
            // 分组详情：作为独立的一层直接画（不经过 AnimatedContent）。
            // 这样进入分组没有任何过渡状态：要么还是首页，要么就是完整的分组页。
            (currentScreen as? Screen.GroupDetail)?.let { gd ->
                androidx.compose.runtime.key(gd.groupId) {
                    DisposableEffect(gd.groupId) {
                        onDispose { viewModel.selectGroup(null) }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .zIndex(3f)
                            .background(MaterialTheme.colorScheme.background)
                            // 分组页盖在四个常驻 Tab 之上，点空白处必须由它自己吃掉：
                            // 之前下层首页还在"激活"状态（它还画着，见 TabSlot），
                            // 空白的 tap 会穿过去点到首页的分组卡片（用户报的
                            // "分组界面点击空白处会点到首页内容"）。
                            .pointerInput(Unit) { detectTapGestures { } }
                    ) {
                        GroupDetailScreen(
                            viewModel = viewModel,
                            groupId = gd.groupId,
                            initialName = gd.initialName,
                            initialCount = gd.initialCount,
                            onBack = { currentScreen = Screen.Home },
                        )
                    }
                }
            }

            // 全屏文章页画在当前页面之上（不替换它）：替换会销毁文章列表，
            // 关掉之后列表滚动位置就没了，用户会回到源的顶部。
            //
            // **编辑器开着时不再画文章这一层**：两者是互斥的，文章画在后面会盖住
            // 编辑器（用户报的"点编辑后编辑页被图片/视频覆盖"）。文章状态本身留着，
            // 关掉编辑器就原样回来 —— 所以返回是回到那篇文章，不是回列表。
            val openArticle = rssArticle
            if (openArticle != null && articleEditorSourceId == null) {
                val openSource = rssSources
                    .firstOrNull { it.id == openArticle.sourceId }
                // 覆盖层必须显式抬到 AnimatedContent(2f) 与分组页(3f) 之上：
                // 之前没设 zIndex，结果文章页画在下面 → 点文章"没反应"。
                OverlayEnter(zIndex = 4f) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        if (openArticle.guid.startsWith("browse:")) {
                            // 网页型源（单 URL / JS 源）：**直接打开原文**，
                            // 不走文章分类（那种源根本没有可抓的正文）。
                            RssArticleBrowserScreen(
                                article = openArticle,
                                onBack = { rssArticle = null },
                            )
                        } else {
                            // 视频 → 播放器；图片 → 收集页；抓不到正文 → 浏览器。
                            RssArticleScreen(
                                viewModel = viewModel,
                                source = openSource,
                                article = openArticle,
                                onBack = { rssArticle = null },
                                onUseImages = { urls, headers, selected ->
                                    // 「用这些图」：交回文章列表，由它打开选择器。
                                    viewModel.setRssBrowserResult(urls)
                                    viewModel.rssBrowserHeaders = headers
                                    viewModel.rssBrowserSelected = selected
                                    viewModel.rssBrowserArticle = openArticle
                                    rssArticle = null
                                },
                            )
                        }
                    }
                }
            }
            // 从文章界面进的源编辑器：画在**最后**，也就是压在最上面。
            // 关掉这一层就回到刚才那篇文章。
            articleEditorSourceId?.let { editingId ->
                // 返回键：只关掉编辑器这一层，回到下面那篇文章。
                // 必须注册在**这里**（叠层内部），后注册者优先 —— 写在叠层外面会被
                // 通用的返回处理抢先（那个走 leaveSourceEditor()，会退回订阅列表）。
                BackHandler {
                    com.wallpaperswitcher.util.AppLog.d("NavBack", "editor overlay -> back to article")
                    articleEditorSourceId = null
                }
                OverlayEnter(zIndex = 5f) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        RssSourceEditScreen(
                            viewModel = viewModel,
                            sourceId = editingId,
                            // 编辑器里的「登录」仍走整页流程（登录页本身是全屏
                            // WebView，不适合再叠一层），登录完回到列表再进编辑。
                            onLogin = { id ->
                                articleEditorSourceId = null
                                returnToSourceId = id
                                currentScreen = Screen.RssLogin(id)
                            },
                            onActionsReady = { editorActions = it },
                            onDone = { saved ->
                                if (saved) editorReload++
                                // 返回文章：文章还在下面，没有被销毁。
                                articleEditorSourceId = null
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 浏览器叠层的进场：淡入 + 轻微上浮。叠层关闭不做动画 —— 和页面切换同一个
 * 理由：WebView 很重，退出时立即释放比动画更重要。
 *
 * 叠层之间的**前后顺序由代码里的先后决定**（后写的画在上面）：文章叠层在前、
 * 从文章里打开的源编辑器在后，所以编辑器压住文章。反过来的话编辑器会被
 * 文章盖住 —— 那正是"点编辑后编辑页被图片/视频覆盖"这个 bug 的成因。
 */
@Composable
private fun OverlayEnter(zIndex: Float = 1f, content: @Composable () -> Unit) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    // 订阅文章 / 源编辑这类覆盖页：**不做入场动画**（用户要求）。
    // 原来用 HiMotion.enter() 做淡入 + 上浮，看着像"页面滑进来"；
    // 这两页进入时会立刻起网络请求，动画与加载态叠在一起更乱，索性直接出现。
    val alpha by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = snap(),
        label = "hiOverlayAlpha",
    )
    val lift by animateFloatAsState(
        targetValue = if (shown) 0f else 1f,
        animationSpec = snap(),
        label = "hiOverlayLift",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(zIndex)
            // 叠层必须自己吃掉"没人要的点击"：空���处点一下不该穿到下面那一层
            // （否则文章页的空白处会点开底下的分组卡片）。子节点先拿到事件，
            // 这里的 detectTapGestures 只兜住没被子节点消费的 tap。
            .pointerInput(Unit) { detectTapGestures { } }
            .graphicsLayer {
                this.alpha = alpha
                translationY = size.height * 0.03f * lift
            },
    ) {
        content()
    }
}

sealed class Screen {
    data object Home : Screen()
    data class GroupDetail(
        val groupId: Long,
        /** 点进来的那一刻就知道的名字/数量：子页面首帧直接用，不必等 Flow。 */
        val initialName: String = "",
        val initialCount: Int = 0,
    ) : Screen()
    data object Settings : Screen()
    data object Subscriptions : Screen()

    /** 底栏「WebDAV」：网盘来源的浏览、查看与下载。 */
    data object WebDav : Screen()
    data class SubscriptionArticles(val sourceId: Long) : Screen()
    data class RssLogin(val sourceId: Long) : Screen()
    data class RssSourceEdit(val sourceId: Long) : Screen()

    /** 最近显示（回滚）。 */
    data object Recent : Screen()

    /** 存储与流量守门。 */
    data object Storage : Screen()

    // --- 设置的分页（每一项设置都进自己的页面，主界面只列入口） ---
    /** 壁纸设置：切换模式 / 缩放 / 清晰度 / 方向适配。 */
    data object WallpaperSettings : Screen()
    /** 切换方式：定时、解锁、双击、悬浮按钮入口、过渡动画、视频。 */
    data object SwitchMethods : Screen()
    /** 文件夹自动扫描。 */
    data object FolderScan : Screen()
    /** 悬浮按钮：开关与外观（颜色 / 透明度 / 文字 / 图片）。 */
    data object ButtonAppearance : Screen()
    /** 外观：语言 / 主题模式 / 主题颜色。 */
    data object Appearance : Screen()
    /** 在线壁纸源：Bing 每日 / NASA APOD / Wikimedia / 彼岸图网 / ioliu。 */
    data object OnlineSources : Screen()
}

/** 页面层级：顶层标签是 0，子页面是 1 —— 决定进场方向（push / pop / 切标签）。 */
private fun screenDepth(screen: Screen): Int = when (screen) {
    is Screen.Home, is Screen.Settings, is Screen.Subscriptions,
    is Screen.WebDav -> 0
    is Screen.GroupDetail,
    is Screen.SubscriptionArticles,
    is Screen.RssLogin,
    is Screen.RssSourceEdit,
    is Screen.Recent,
    is Screen.Storage,
    is Screen.WallpaperSettings,
    is Screen.SwitchMethods,
    is Screen.FolderScan,
    is Screen.ButtonAppearance,
    is Screen.Appearance,
    is Screen.OnlineSources -> 1
}

private val ScreenSaver = Saver<Screen, String>(
    save = { screen ->
        when (screen) {
            is Screen.Home -> "home"
            is Screen.GroupDetail -> "group:${screen.groupId}"
            is Screen.Settings -> "settings"
            is Screen.Subscriptions -> "subscriptions"
            is Screen.SubscriptionArticles -> "rss:${screen.sourceId}"
            is Screen.RssLogin -> "rsslogin:${screen.sourceId}"
            is Screen.RssSourceEdit -> "rssedit:${screen.sourceId}"
            is Screen.Recent -> "recent"
            is Screen.Storage -> "storage"
            is Screen.WallpaperSettings -> "set-wallpaper"
            is Screen.SwitchMethods -> "set-switch"
            is Screen.FolderScan -> "set-scan"
            is Screen.ButtonAppearance -> "set-button"
            is Screen.Appearance -> "set-appearance"
            is Screen.OnlineSources -> "set-online-sources"
            is Screen.WebDav -> "webdav"
        }
    },
    restore = { value ->
        when {
            value == "home" -> Screen.Home
            value == "webdav" -> Screen.WebDav
            value == "settings" -> Screen.Settings
            value == "subscriptions" -> Screen.Subscriptions
            value == "recent" -> Screen.Recent
            value == "storage" -> Screen.Storage
            value == "set-wallpaper" -> Screen.WallpaperSettings
            value == "set-switch" -> Screen.SwitchMethods
            value == "set-scan" -> Screen.FolderScan
            value == "set-button" -> Screen.ButtonAppearance
            value == "set-appearance" -> Screen.Appearance
            value == "set-online-sources" -> Screen.OnlineSources
            value.startsWith("rss:") ->
                value.removePrefix("rss:").toLongOrNull()
                    ?.let { Screen.SubscriptionArticles(it) }
                    ?: Screen.Subscriptions
            value.startsWith("rsslogin:") ->
                value.removePrefix("rsslogin:").toLongOrNull()
                    ?.let { Screen.RssLogin(it) }
                    ?: Screen.Subscriptions
            value.startsWith("rssedit:") ->
                value.removePrefix("rssedit:").toLongOrNull()
                    ?.let { Screen.RssSourceEdit(it) }
                    ?: Screen.Subscriptions
            value.startsWith("group:") ->
                value.removePrefix("group:").toLongOrNull()?.let { Screen.GroupDetail(it) }
                    ?: Screen.Home
            else -> Screen.Home
        }
    }
)

/**
 * 设置页 = 设置主界面 + 它下面的所有子页（壁纸设置 / 切换方式 / 文件夹扫描 /
 * 悬浮按钮 / 外观 / 最近显示 / 存储与流量）。
 *
 * 底栏 tab 只按这份集合判断：之前这里只认 `Screen.Settings` 本身，所以从设置
 * 点进任何一个子页，底栏都会从「设置」跳回「首页」（用户反馈）。
 */
internal fun Screen.isSettingsPage(): Boolean = when (this) {
    is Screen.Settings,
    is Screen.WallpaperSettings,
    is Screen.SwitchMethods,
    is Screen.FolderScan,
    is Screen.ButtonAppearance,
    is Screen.Appearance,
    is Screen.Recent,
    is Screen.Storage,
    // 在线壁纸源是从「设置」点进去的，漏了它底栏就会跳回「首页」（用户反馈）。
    is Screen.OnlineSources,
    -> true
    else -> false
}

/**
 * 阅读的 `menu_login` 只在源配了 `loginUrl` 时出现
 * （`RssSortActivity.kt:301-305`）：没配登录的源点了只会打开源首页。
 */
internal fun rssHasLogin(source: com.wallpaperswitcher.data.RssSource): Boolean =
    com.wallpaperswitcher.engine.legado.RssSourceEditor
        .fieldValue(source.rawJson, "loginUrl")
        .isNotBlank()

/**
 * 常驻的顶层 Tab 容器。
 *
 * 非激活时**不画**（`drawWithContent`）+ 摘掉语义树 + 吞掉输入，但仍然留在组合里，
 * 切回来不用重建页面。
 * 并在 `PointerEventPass.Initial` 阶段吞掉输入 —— 否则隐藏页会抢到下层的点击。
 *
 * 两处历史（都是用户反馈，已改）：
 *  - 这里原来有一发"首次出现时缩放+上浮"的落定弹簧，只在**第一次**切到这个 Tab 时播，
 *    之后切 Tab 就没有了 —— 就是用户说的"第一次切换底栏有动画、之后没有"。观感不统一，
 *    已整体去掉：任何一次切 Tab 都直接到位，动效只由底栏那颗选中药丸负责。
 *  - 四个 Tab 以前在启动首帧**同时**组合（Home / Settings / 订阅 / WebDAV，连同它们各自的
 *    LaunchedEffect：订阅拉源、WebDAV 预热网盘……）。冷启动要一口气建四棵树，frame metrics
 *    里首帧有 400ms 级长帧。现在改成"第一次被打开时才组合"：启动只建当前 Tab，之后仍然
 *    常驻（切回来不重建）。
 */
@Composable
private fun TabSlot(
    active: Boolean,
    content: @Composable () -> Unit,
) {
    // 这个 Tab 是否已经被打开过。启动时只有当前 Tab 是 true —— 其余三页不进组合树。
    var everActive by remember { mutableStateOf(active) }
    // 在提交后（SideEffect）置位而不是在组合中写：组合期间写 state 会额外触发一轮重组。
    // 代价是第一次打开某个 Tab 时晚一帧组合内容（约 16ms），肉眼看不到。
    SideEffect { if (active) everActive = true }
    Box(
        modifier = Modifier
            // 激活页必须置顶：否则它会被排在后面的隐藏槽盖住，点击先被隐藏槽吞掉
            // （真机表现：首页/设置里的按钮点了没反应）。
            .zIndex(if (active) 1f else 0f)
            .fillMaxSize()
            // 非激活时：不画、并把整棵语义树摘掉（否则 TalkBack/uiautomator 会读到隐藏页），
            // 同时在 Initial 阶段吞掉输入。用 drawWithContent 而非图层 alpha，
            // 是为了让"激活页"仍然有完整的无障碍节点。
            .then(if (active) Modifier else Modifier.clearAndSetSemantics {})
            .drawWithContent { if (active) drawContent() }
            // 隐藏页不能吃触摸：在 Initial 阶段把手势全部消费掉。
            .pointerInput(active) {
                if (!active) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            event.changes.forEach { change -> change.consume() }
                        }
                    }
                }
            }
    ) {
        if (everActive) content()
    }
}

/** 顶栏四个常驻页之一（它们不在 AnimatedContent 里渲染）。 */
internal fun Screen.isTopLevelTab(): Boolean = when (this) {
    is Screen.Home, is Screen.Settings, is Screen.WebDav, is Screen.Subscriptions -> true
    else -> false
}
