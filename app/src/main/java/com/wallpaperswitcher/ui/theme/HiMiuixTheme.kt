package com.wallpaperswitcher.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.luminance
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.defaultTextStyles
import top.yukonga.miuix.kmp.theme.lightColorScheme

/**
 * Miuix（MIUI / HyperOS 风格）主题包装。
 *
 * 为什么单独一层：Miuix 的组件读的是它自己的 composition local
 *（`MiuixTheme.colors` / `MiuixTheme.textStyles`），和 Material3 的
 * `MaterialTheme` 是两套体系，可以嵌套共存 —— 这正是渐进式迁移的前提：
 * 迁过去的界面用 Miuix 组件，还没迁的继续用 Material3，同一屏里也不会打架。
 *
 * 后续要跟应用的强调色联动时，只需要改这里（用 [lightColorScheme] /
 * [darkColorScheme] 的参数把 `themeColorHex` 传进去），各屏不用动。
 */
@Composable
fun HiMiuixTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    /** 应用设置里的「主题颜色」（`#RRGGBB` 或 `AARRGGBB`）；空 = 用 Miuix 默认色。 */
    accentHex: String = "",
    content: @Composable () -> Unit,
) {
    // 主题色来源有三档，依次回退：
    //  1) 用户在设置里手选的色值；
    //  2) Material 主题当前的 primary（**动态取色 / 内置配色**都走这里）——
    //     不接这一档时，没手选颜色的用户会看到"页面暖色、Miuix 按钮是默认蓝"；
    //  3) Miuix 自己的默认色（accent 为 null 时）。
    val customAccent = accentHex.takeIf { it.isNotBlank() }?.let { parseHexColor(it) }
    // 主色统一提亮一档：Miuix 的开关轨道、选中芯片、实心按钮都吃这个 primary，
    // 直接用它时暖色主题下会是很深的一块棕（用户反馈偏深）。
    // 提亮比例与 hiAccentFill() 保持一致（浅 32% / 深 14%）。
    val rawAccent = customAccent
        ?: androidx.compose.material3.MaterialTheme.colorScheme.primary
    val accent = rawAccent?.let {
        androidx.compose.ui.graphics.lerp(
            it,
            androidx.compose.ui.graphics.Color.White,
            if (darkTheme) 0.14f else 0.32f,
        )
    }
    val colors = if (accent == null) {
        if (darkTheme) darkColorScheme() else lightColorScheme()
    } else {
        // 跟随应用的主题色：主色/主色变体/主色容器一起换，Miuix 的开关、按钮、
        // 选中态就不再是它默认的蓝，而是用户挑的那个颜色。
        // onPrimary 按亮度取黑/白，浅色主题色上也能看清文字。
        val onAccent = if (accent.luminance() > 0.6f) {
            androidx.compose.ui.graphics.Color.Black
        } else {
            androidx.compose.ui.graphics.Color.White
        }
        if (darkTheme) {
            darkColorScheme(
                primary = accent,
                onPrimary = onAccent,
                primaryVariant = accent,
                primaryContainer = accent,
                onPrimaryContainer = onAccent,
            )
        } else {
            lightColorScheme(
                primary = accent,
                onPrimary = onAccent,
                primaryVariant = accent,
                primaryContainer = accent,
                onPrimaryContainer = onAccent,
            )
        }
    }
    MiuixTheme(
        colors = colors,
        textStyles = defaultTextStyles(),
        content = content,
    )
}
