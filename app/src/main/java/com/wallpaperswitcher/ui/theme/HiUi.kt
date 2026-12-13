package com.wallpaperswitcher.ui.theme

import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos

/**
 * HyperOS / MIUI 设计令牌。
 *
 * 参考 HyperIsland（github.com/1812z/HyperIsland，界面基于 Miuix）提炼：
 * - 页面左右留白 16dp，卡片间距 12dp，卡片圆角 16dp；
 * - 设置行内边距 18dp / 14dp，行首图标与文字间距 16dp；
 * - 分区标题是小号强调色文字（不是大字标题）；
 * - 底栏是悬浮胶囊：外高 64dp、内高 56dp，距底 12dp，选中项是圆角药丸。
 */
object HiDims {
    val PageHorizontal = 16.dp
    val CardCorner = 16.dp
    val CardSpacing = 12.dp

    /**
     * 卡片内容的内边距。
     *
     * 以前各卡片自己写 14 / 16 / 20dp，同一页里卡片边缘就对不齐；MIUI/HyperOS 的
     * 卡片是统一的 16dp，这里收敛成一个常量。
     */
    val CardInner = 16.dp
    val RowHorizontal = 18.dp
    val RowVertical = 14.dp
    val IconGap = 16.dp
    val PageTop = 8.dp
    val PageBottom = 28.dp

    /**
     * 两个"分区"之间的距离（标题 + 卡片算一个分区）。
     *
     * 之前各页自己写 8dp / 12dp / 16dp，扫一眼就能看出松紧不一；统一到这里，
     * 以后只改一处。分区内部的行间距仍用 [RowVertical]。
     */
    val SectionGap = 20.dp

    /** 分区标题到它下面那张卡片：比 [SectionGap] 小，标题才像"贴着"自己那张卡。 */
    val TitleGap = 8.dp
    val NavOuterHeight = 64.dp
    val NavInnerHeight = 56.dp
}

/**
 * 卡片底色：**跟随主题色与深浅模式变化**，不用纯白也不用中性灰。
 *
 * 取 Material3 的容器色（`surfaceContainerLow` / `surfaceContainerHigh`，本身就是按主题色
 * 生成的色调阶），再混入一点主题色：
 *  - 浅色：极淡的主题色倾向（6%），和页面底色拉开一档，但不刺眼；
 *  - 深色：稍暗的容器色 + 10% 主题色，比背景亮一档，卡片边界清楚。
 *
 * 换主题色时整页卡片的冷暖会跟着变 —— 这就是"能变化"的那部分，
 * 以前写死 `surfaceVariant.copy(alpha)` 时无论换什么主题色都是同一片灰紫。
 */
@Composable
fun hiCardColor(): Color {
    val scheme = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val base = if (dark) scheme.surfaceContainerHigh else scheme.surfaceContainerLow
    val tint = if (dark) 0.10f else 0.06f
    return androidx.compose.ui.graphics.lerp(base, scheme.primary, tint)
}

/**
 * 需要"比普通卡片更突出一点"的地方用它：页头卡、扫描进度卡这类整块信息区。
 *
 * 在 [hiCardColor] 的基础上再多混一点主题色（浅 5% / 深 8%），
 * 与普通卡片拉开半个身位，但仍是同一套色系 —— 不再用「双色渐变」那种独立配色。
 */
/**
 * 卡片渐变的两个端点色（左上、右下）。抽出来是为了让状态卡这种需要
 * 「在卡片色基础上再叠一层状态色」的地方也能用同一套渐变，而不是各写一份。
 */
/**
 * 当前壁纸的主色调，由 MainActivity 从 ViewModel 取来后 Provide 下来；null = 不染色。
 *
 * 卡片底色靠它「随图片切换自动变化」：换一张暖色的图，卡片就偏暖；
 * 视频或纯黑白图取不到色时保持主题色。
 */
val LocalCardTint = androidx.compose.runtime.compositionLocalOf<Color?> { null }

@Composable
fun hiCardGradientColors(elevated: Boolean = false): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val surfaceBase = if (dark) scheme.surfaceContainerHigh else scheme.surfaceContainerLow
    // 壁纸主色调只负责染色，不能盖掉主题色的层次：权重压得很低（深 16% / 浅 12%）。
    val wallTint = LocalCardTint.current
    val base = if (wallTint == null) {
        surfaceBase
    } else {
        androidx.compose.ui.graphics.lerp(surfaceBase, wallTint, if (dark) 0.16f else 0.12f)
    }
    // 整体调浅（用户反馈偏深）：起点往亮处提一档，终点只留很少的主题色、不再压暗。
    val boost = if (elevated) 0.03f else 0f

    val top = if (dark) {
        androidx.compose.ui.graphics.lerp(base, androidx.compose.ui.graphics.Color.White, 0.10f)
    } else {
        androidx.compose.ui.graphics.lerp(base, androidx.compose.ui.graphics.Color.White, 0.35f)
    }
    val tint = (if (dark) 0.12f else 0.09f) + boost
    val shade = if (dark) 0.04f else 0f
    val bottom = androidx.compose.ui.graphics.lerp(
        androidx.compose.ui.graphics.lerp(base, scheme.primary, tint.coerceIn(0f, 1f)),
        androidx.compose.ui.graphics.Color.Black,
        shade,
    )
    return top to bottom
}

/**
 * 卡片背景**渐变色**：同色系斜向渐变（左上 → 右下），带明显的明暗 + 主题色走向。
 *
 * 两端差异要够大才看得出来 —— 初版只差 8% 的主题色混比，真机上几乎是无感的。
 * 现在：起点保持容器色（深色模式略提亮），终点同时**偏向主题色 + 压暗**。
 *
 * 调参口径：
 *  - 还想更明显 → 提高 `tint`（0.20/0.26）或 `shade`（0.06/0.10）
 *  - 太花 → 各降一半
 */
/**
 * 主操作填充色（按钮底、开关轨道）：柔化过的主题色**再往白里提一档**。
 *
 * 直接拿 `primary` 当底色时，暖色主题下会是很深的一块棕/橙（用户反馈偏深）；
 * `softenAccent` 只压饱和与明度，仍偏重。这里在它基础上提亮 32%（浅色）/ 14%（深色），
 * 保留主色的识别度，但不再糊成一块深色。
 */
@Composable
fun hiAccentFill(): Color {
    val dark = isSystemInDarkTheme()
    val base = softenAccent(MaterialTheme.colorScheme.primary, dark)
    return androidx.compose.ui.graphics.lerp(
        base,
        androidx.compose.ui.graphics.Color.White,
        if (dark) 0.14f else 0.32f,
    )
}

/** Material3 Switch 的统一配色：轨道用 [hiAccentFill]，与按钮同一套深浅。 */
@Composable
fun hiSwitchColors(): androidx.compose.material3.SwitchColors {
    val scheme = MaterialTheme.colorScheme
    return androidx.compose.material3.SwitchDefaults.colors(
        checkedThumbColor = androidx.compose.ui.graphics.Color.White,
        checkedTrackColor = hiAccentFill(),
        checkedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
        uncheckedThumbColor = scheme.outline,
        uncheckedTrackColor = scheme.surfaceContainerHighest,
        uncheckedBorderColor = scheme.outlineVariant,
    )
}

@Composable
fun hiCardBrush(elevated: Boolean = false): Brush {
    val (top, bottom) = hiCardGradientColors(elevated)
    return Brush.linearGradient(colors = listOf(top, bottom))
}

@Composable
fun hiCardColorElevated(): Color {
    val scheme = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    return androidx.compose.ui.graphics.lerp(
        hiCardColor(),
        scheme.primary,
        if (dark) 0.08f else 0.05f,
    )
}

/** Miuix 风格的圆角卡片（无阴影、无描边）。 */
@Composable
fun HiCard(
    modifier: Modifier = Modifier,
    /** 传了就压成单色（少数语义色卡片用）；不传 = 走 [hiCardBrush] 渐变。 */
    color: Color? = null,
    brush: Brush? = null,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(HiDims.CardCorner)
    // 按压反馈：HyperOS/Miuix 的卡片按下时轻微收缩（配合默认涟漪），
    // 松手带一点回弹 —— 只用 graphicsLayer，不触发重新布局。
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.975f else 1f,
        animationSpec = HiMotion.press(),
        label = "hiCardPress",
    )
    Column(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .fillMaxWidth()
            .clip(shape)
            .background(
                when {
                    color != null -> SolidColor(color)
                    brush != null -> brush
                    else -> hiCardBrush()
                }
            )
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = LocalIndication.current,
                        onClick = onClick,
                    )
                } else Modifier
            )
            .padding(contentPadding),
        content = content,
    )
}

/** 分区标题：小号强调色文字 + 18/8 内边距（对应 Miuix `SmallTitle`）。 */
@Composable
fun HiSectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = LocalAccentColor.current.takeIf { it != Color.Unspecified }
            ?: MaterialTheme.colorScheme.primary,
        fontSize = 16.sp,
        fontWeight = FontWeight.Medium,
        modifier = modifier.padding(
            start = HiDims.RowHorizontal,
            end = HiDims.RowHorizontal,
            top = 4.dp,
            bottom = 8.dp,
        ),
    )
}

/**
 * 一行设置项（对应 Miuix `BasicComponent`）：行首图标 + 标题/说明 + 行尾内容。
 * 多行放进同一个 [HiCard] 里就是 HyperOS 的设置分组。
 */
@Composable
fun HiRow(
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    summary: String? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val alpha = if (enabled) 1f else 0.45f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .padding(horizontal = HiDims.RowHorizontal, vertical = HiDims.RowVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onBackground.copy(alpha = alpha),
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(HiDims.IconGap))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                )
            }
        }
        trailing?.let {
            Spacer(modifier = Modifier.width(12.dp))
            it()
        }
    }
}

/** 一条底部导航项。 */
data class HiNavItem(
    val label: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector = icon,
)

/**
 * 统一的「加载中」提示：静态图标 + 一段文字。
 *
 * 全应用都刻意不用动画进度圈——捆绑的 animation-core 缺少 M3
 * `CircularProgressIndicator` 需要的方法（历史上的 NoSuchMethodError 崩溃，
 * 见 [com.wallpaperswitcher.ui.screens.GroupDetailScreen] 的扫描卡片注释）。
 * 这里把图标尺寸、间距与字色收敛成一处，各页只传文案。
 */
@Composable
fun HiLoadingHint(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Outlined.HourglassEmpty,
    iconSize: Dp = 16.dp,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(iconSize),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = text, style = style, color = contentColor)
    }
}

/**
 * 页面 / 对话框级的居中加载态，与 [HiLoadingHint] 同构（图标 18dp、正文样式）。
 * 调用方负责给 [modifier] 传尺寸（`fillMaxSize()` / `weight(1f)` / 固定高度）。
 */
@Composable
fun HiLoadingState(text: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        HiLoadingHint(
            text = text,
            iconSize = 18.dp,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * 容器式空态（Home / 订阅 / 分组详情共用）：浅色圆角方块里的强调色图标 +
 * 标题 +（可选）说明。三处各写一份时已经漂移过一次（分组详情仍是 64dp 裸图标
 * + 40% 透明文字），抽到这里以后只改一处。
 */
@Composable
fun HiEmptyState(
    title: String,
    modifier: Modifier = Modifier,
    hint: String? = null,
    icon: ImageVector = Icons.Outlined.Image,
    /** 有的话在说明下面给一个按钮：空状态最怕"知道空了但不知道下一步点哪"。 */
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val accent = LocalAccentColor.current.takeIf { it != Color.Unspecified }
        ?: MaterialTheme.colorScheme.primary
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(96.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(hiCardColor()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(44.dp),
            )
        }
        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (!hint.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
        if (actionLabel != null && onAction != null) {
            Spacer(modifier = Modifier.height(18.dp))
            // Miuix 按钮：空态的"下一步"按钮跟系统其它 Miuix 组件同一套配色。
            HiButton(
                text = actionLabel,
                onClick = onAction,
                submit = true,
                cornerRadius = 14.dp,
                horizontalPadding = 24.dp,
            )
        }
    }
}

/**
 * 底栏：直接转发给 Miuix 的 `NavigationBar`。
 *
 * 历史：2026-11 曾改成自绘的悬浮胶囊底栏（HiFloatingNavBar），但真机上阴影在
 * 首页 / 设置这两格始终左右不对称（系统 elevation 与手绘轮廓两版都试过），
 * 用户要求回退到这里 —— 贴底通栏，观感稳定。
 *
 * 选中项用 selectedIcon（Miuix 的 NavigationItem 只带一个图标，按当前选中下标决定）；
 * 配色 / 圆角 / 动效由 MiuixTheme 提供（见 HiMiuixTheme）。
 */
@Composable
fun HiNavigationBar(
    items: List<HiNavItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    top.yukonga.miuix.kmp.basic.NavigationBar(
        modifier = modifier.fillMaxWidth(),
        items = items.mapIndexed { index, item ->
            top.yukonga.miuix.kmp.basic.NavigationItem(
                label = item.label,
                icon = if (index == selectedIndex) item.selectedIcon else item.icon,
            )
        },
        selected = selectedIndex.coerceIn(0, items.lastIndex),
        onClick = onSelect,
    )
}

/** HyperIsland 的绿/红状态配色，用于「运行中 / 未运行」这类一句话状态。 */
object HiStatusColors {
    val Active = Color(0xFF36D167)
    val ActiveBackground = Color(0xFFDFFAE4)
    val Inactive = Color(0xFFFF5A52)
    val InactiveBackground = Color(0xFFFFE5E3)
    val WarningBackground = Color(0xFFFFF3D6)
    val WarningContent = Color(0xFF704D00)
}

/** 首页/统计用的大数字卡片（对应 HyperIsland 的 StatCard）。 */
@Composable
fun HiStatCard(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    HiCard(modifier = modifier, onClick = onClick) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(HiDims.CardInner),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                fontSize = 24.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** 状态卡片：左侧大字状态 + 一行说明，配色取自 HyperIsland。 */
@Composable
fun HiStatusCard(
    active: Boolean,
    title: String,
    summary: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val bg = if (active) HiStatusColors.ActiveBackground else HiStatusColors.InactiveBackground
    val fg = if (active) Color(0xFF101010) else HiStatusColors.Inactive
    HiCard(modifier = modifier, color = bg, onClick = onClick) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(text = title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = fg)
            Text(
                text = summary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (active) Color(0xFF101010) else fg,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/**
 * 按压反馈修饰符：按下时轻微收缩（0.97），松手用弹簧回弹。
 *
 * Material 3 Expressive 的"tactile"做法：这类反馈只走 transform（graphicsLayer），
 * 不触发重新布局，也不额外产生绘制层。给那些不是 [HiCard] 的可点区域（列表行、
 * 网格卡片、设置项）复用同一条曲线，避免各处手感不一致。
 *
 * @param interactionSource 必须和外面 `clickable` 用的是同一个，否则收不到按下事件。
 */
@Composable
fun Modifier.hiPressScale(
    interactionSource: androidx.compose.foundation.interaction.InteractionSource,
    pressedScale: Float = 0.97f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = HiMotion.spatialFast(),
        label = "hiPressScale",
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * 条目进场淡入：返回 0→1 的 alpha，配合 `Modifier.graphicsLayer { alpha = ... }` 用。
 *
 * Compose 1.6 的 `animateItemPlacement` 只管"位移让位"，没有 1.7 `animateItem(fadeInSpec)`
 * 的淡入。这里用一帧延迟 + animateFloatAsState 复刻同样的语义。
 *
 * **只在"这一条确实第一次出现"的地方用（例如详情页的一次性区块）。**
 * 不要用在 `LazyColumn` / `LazyVerticalGrid` 的 item 里：item 滑出视野时整个组合连同
 * `remember` 一起被丢弃，滑回来会重新从 alpha=0 淡入 —— 快速滑动时就是"卡片先透明
 * 一帧再出现、一闪一闪跟不上手指"，而且 `alpha < 1` 会强制一层离屏图层。
 * 列表的进场感请交给 `Modifier.animateItemPlacement`（只在插入/让位时位移，滚动不参与）。
 *
 * 历史：首页分组卡片、订阅源的卡片和网格格子都曾经用它，两者都是滑动手感的直接来源，
 * 2026-11 已全部移除（见 HomeScreen.GroupCard、SubscriptionScreen.RssSourceCard /
 * RssSourceTile 的注释）。**目前 Lazy 列表里没有调用点**；想恢复"进场淡入"之前，
 * 先确认那条动画不会跟着条目回收重放。
 */
@Composable
fun rememberEnterAlpha(durationMs: Int = 160): Float {
    var target by remember { mutableStateOf(0f) }
    LaunchedEffect(Unit) {
        // 先让本帧画出来（alpha=0），下一帧再起动画，避免首帧就"闪白"。
        withFrameNanos { }
        target = 1f
    }
    val alpha by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(durationMs, easing = HiMotion.EmphasizedDecelerate),
        label = "hiEnterAlpha",
    )
    return alpha.coerceIn(0f, 1f)
}


/**
 * Miuix 外观的确认对话框，**参数与 Material3 的 `AlertDialog` 完全一致**，
 * 所以各页面只需把 `AlertDialog(` 改成 `HiAlertDialog(`，内容一行都不用动。
 *
 * 为什么不用 Miuix 的 `SuperDialog`：它要求调用方传一个
 * `show: MutableState<Boolean>`，而全项目 35 个对话框都是"由外层条件渲染"的
 * 写法（`if (showX) AlertDialog(...)`）。为这层差异去改 35 处状态管理不值得，
 * 这里用 Miuix 的配色 + 圆角把外框画成 HyperOS 的样子，行为保持原样。
 */
@Composable
fun HiAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    shape: androidx.compose.ui.graphics.Shape =
        androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
    containerColor: androidx.compose.ui.graphics.Color =
        top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.surfaceVariant,
    icon: (@Composable () -> Unit)? = null,
    titleContentColor: androidx.compose.ui.graphics.Color =
        top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onSurface,
    textContentColor: androidx.compose.ui.graphics.Color =
        top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onSurfaceSecondary,
    tonalElevation: androidx.compose.ui.unit.Dp = 0.dp,
    properties: androidx.compose.ui.window.DialogProperties =
        androidx.compose.ui.window.DialogProperties(),
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismissRequest,
        properties = properties,
    ) {
        androidx.compose.material3.Surface(
            modifier = modifier,
            shape = shape,
            color = containerColor,
            tonalElevation = tonalElevation,
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                icon?.let {
                    it()
                    Spacer(modifier = Modifier.height(12.dp))
                }
                title?.let {
                    androidx.compose.runtime.CompositionLocalProvider(
                        androidx.compose.material3.LocalContentColor provides titleContentColor,
                    ) { it() }
                    Spacer(modifier = Modifier.height(8.dp))
                }
                text?.let {
                    androidx.compose.runtime.CompositionLocalProvider(
                        androidx.compose.material3.LocalContentColor provides textContentColor,
                    ) { it() }
                }
                Spacer(modifier = Modifier.height(20.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    dismissButton?.invoke()
                    confirmButton()
                }
            }
        }
    }
}

/**
 * 展示用的名字：库里的 `displayName` 可能是 percent-encoded（WebDAV / SMB 导入时
 * 服务端给的就是这种 href 形态）。直接显示会看到 `%E5%9B%BD%E6%BC%AB...` 这种乱码，
 * 这里解码一次；解不出来就原样返回。
 */
fun decodeNameForDisplay(raw: String): String {
    if (raw.indexOf('%') < 0) return raw
    return try {
        java.net.URLDecoder.decode(raw, "UTF-8")
    } catch (_: Throwable) {
        raw
    }
}

/**
 * Miuix 风格的筛选 chip：选中 = 主题色实心 + 反白字，未选中 = 浅灰。
 *
 * Miuix 本身没有 chip 组件，这里用它的配色手写一个，替代 Material 的
 * `FilterChip`（它的描边、选中勾选、灰色系和 Miuix 的胶囊按钮不搭）。
 */
@Composable
fun HiChip(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** 可选前置图标（分组的「时段 / 排序 / 素材」芯片带图标）。 */
    icon: ImageVector? = null,
) {
    val colors = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
    val foreground = if (selected) colors.onPrimary else colors.onSecondaryVariant
    Row(
        modifier = modifier
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(50))
            .background(if (selected) colors.primary else colors.secondaryVariant)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        icon?.let {
            Icon(
                imageVector = it,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(5.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = foreground,
            maxLines = 1,
        )
    }
}

/**
 * Miuix 风格的按钮，**支持图标**。
 *
 * 为什么不用 Miuix 自带的 `Button`：它只接收 `text: String`，放不了图标；
 * 而项目里"图标 + 文字"的按钮很多（新建分组、清理存储、去重…），
 * 直接换会丢图标。这里用 Miuix 的配色和圆角画一个等价外观：
 *  - submit = true → 主操作（主题色实心 + 反白字）；
 *  - submit = false → 次要操作（浅灰底 + 深色字）；
 *  - enabled = false → 置灰。
 */
@Composable
fun HiButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    submit: Boolean = false,
    enabled: Boolean = true,
    cornerRadius: Dp = 16.dp,
    /** 标签最多几行（窄屏上"添加壁纸"这种长词需要两行，见分组详情）。 */
    maxLines: Int = 1,
    /** 左右内边距。默认 18dp；三个按钮等宽排一行时用 8dp，否则文字会被挤到折行。 */
    horizontalPadding: Dp = 18.dp,
    /** 上下内边距，默认 11dp。 */
    verticalPadding: Dp = 11.dp,
) {
    val colors = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
    // 只有主操作（大面积实心块）柔化：开关/徽标那些小控件仍用原色。
    val isDark = colors.background.luminance() < 0.5f
    // Miuix 主题的 primary 已经在 HiMiuixTheme 里统一提亮过，这里只做柔化，
    // 不再二次提亮（二次会发白、按钮和文字对比度都掉下来）。
    val primarySoft = softenAccent(colors.primary, isDark)
    val background = when {
        !enabled -> colors.disabledSecondaryVariant
        submit -> primarySoft
        else -> colors.secondaryVariant
    }
    val foreground = when {
        !enabled -> colors.disabledOnSecondaryVariant
        submit -> colors.onPrimary
        else -> colors.onSecondaryVariant
    }
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(cornerRadius)
    Row(
        modifier = modifier
            .clip(shape)
            .background(background)
            // 次要态（浅灰底）放在浅色卡片上几乎看不出边界，补一圈淡描边，
            // 让「暂停」这类按钮明确"是个按钮"；主操作实心，不需要描边。
            .then(
                if (enabled && !submit) {
                    Modifier.border(
                        width = 1.dp,
                        color = colors.onSurfaceVariantSummary.copy(alpha = 0.22f),
                        shape = shape,
                    )
                } else {
                    Modifier
                }
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let {
            Icon(
                imageVector = it,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = foreground,
            maxLines = maxLines,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/**
 * 紧凑标题栏：左对齐标题 + 返回键 + 右侧动作。
 *
 * 为什么不用 Miuix 的 `TopAppBar`：它为大标题折叠常驻预留 [TopAppBarExpandedHeight]
 * （48dp），我们不做折叠，于是状态栏和标题之间空出一大块（首页尤其明显）。
 * 这里只按内容算高度：状态栏 inset + 6dp 上下留白 + 一行 26sp 标题。
 */
@Composable
fun HiCompactTopBar(
    title: String,
    /**
     * 当前页是否有返回按钮。
     *
     * 标题是跟在返回按钮**后面**的，所以"有没有返回按钮"会决定标题的起始 x：
     * 以前这个差异是**瞬移**的（从子页返回主界面时标题一下右移 40dp），观感上
     * 就是"标题跳了一下"。现在把这段偏移做成动画，和页面过渡同步。
     */
    hasBack: Boolean = false,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
) {
    // 返回键的槽位**永远保留**：它本身占 48dp，如果不留，"有/没有返回键"就会让
    // 标题左右移动（从子页返回主界面时标题会跳一下）。固定槽位后标题的所有页面
    // 起始位置完全一致。
    val navSlot = 44.dp
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(navSlot),
                contentAlignment = Alignment.Center,
            ) {
                if (hasBack) navigationIcon()
            }
            Text(
                text = title,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp),
            )
            actions()
        }
    }
}
