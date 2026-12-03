package com.wallpaperswitcher.ui.screens

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.ScaleMode
import com.wallpaperswitcher.engine.AlarmVolumeRestore
import com.wallpaperswitcher.data.SettingsKeys
import com.wallpaperswitcher.data.SwitchMode
import com.wallpaperswitcher.ui.AppLocale
import com.wallpaperswitcher.ui.theme.HiMotion
import com.wallpaperswitcher.ui.theme.HiOptionPickerRow
import com.wallpaperswitcher.ui.theme.HiOptionSpec
import com.wallpaperswitcher.ui.theme.LocalAccentColor
import com.wallpaperswitcher.ui.theme.hasHiOption
import com.wallpaperswitcher.viewmodel.WallpaperViewModel
import kotlinx.coroutines.delay

/**
 * settings_page_wallpaper：设置主界面的一个子页（外壳见 [SettingsPageScaffold]）。
 * 内容与原设置页的同一分区逐字一致，只是搬进了自己的页面。
 *
 * 每个选项都是图 1 的形态：行右侧显示**当前值**，点一下从下方弹出选项面板
 * （[HiOptionPickerRow]）。选项表和当前值归一化见本文件底部
 * （[switchModeOptions] / [enhanceAlgoOptions] 等）。
 */
@OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)
@Composable
fun WallpaperSettingsScreen(
    viewModel: WallpaperViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.settingsUiState.collectAsStateWithLifecycle()
    val globalSwitchMode = state.globalSwitchMode
    val recentNoRepeat = state.recentNoRepeat
    val globalScaleMode = state.globalScaleMode
    val switchTransition = state.switchTransition
    val videoSoundEnabled = state.videoSoundEnabled
    val videoSoundVolume = state.videoSoundVolume
    val videoSoundIndependent = state.videoSoundIndependent
    val videoPlayToEnd = state.videoPlayToEnd
    val videoPlayToEndOnlyVideo = state.videoPlayToEndOnlyVideo
    val videoLoopEnabled = state.videoLoopEnabled
    val rotateMismatchEnabled = state.rotateMismatchEnabled
    val rotateMismatchClockwise = state.rotateMismatchClockwise
    val kenBurnsEnabled = state.kenBurnsEnabled
    val clarityEnabled by viewModel.clarityEnabled.collectAsStateWithLifecycle()
    val enhanceAlgo by viewModel.enhanceAlgo.collectAsStateWithLifecycle()
    val blurEnabled by viewModel.blurEnabled.collectAsStateWithLifecycle()
    val blurStrength by viewModel.blurStrength.collectAsStateWithLifecycle()

    SettingsPageScaffold(onBack = onBack, modifier = modifier) {
        SettingsSection(title = stringResource(R.string.settings_page_wallpaper)) {
                // 排版：每组设置都是「图标 + 标题 …… 当前值 + 下拉」一行，点一下从
                // 下方弹出选项面板（图 1 的形态，见 HiOptionPickerRow）。
                // 行高恒定，所以选项多少都不影响列表；选项表见本文件底部的纯函数
                // （switchModeOptions 等），"有哪些选项、当前值是哪一项"可以单测。
                HiOptionPickerRow(
                    title = stringResource(R.string.settings_switch_mode),
                    icon = Icons.Outlined.Shuffle,
                    options = switchModeOptions(),
                    selectedKey = globalSwitchMode.name,
                    // valueOf 的 key 来自上面的选项表本身，但这里仍然用 switchModeOf
                    // （未知 key → null）而不是 valueOf：一个拼错的 key 不应该在
                    // UI 线程抛 IllegalArgumentException 把应用崩掉。
                    onSelect = { key -> switchModeOf(key)?.let(viewModel::setGlobalSwitchMode) },
                )

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                // 最近 N 张不重复（SettingsKeys.RECENT_NO_REPEAT，0 = 关闭）。
                // 只影响「随机」：洗牌一轮内本来就不重复，顺序按定义有序 ——
                // 所以切到随机模式才显示这一行，别的模式显示它只会让人以为能生效。
                if (globalSwitchMode == SwitchMode.RANDOM) {
                var sliderRecent by remember { mutableFloatStateOf(recentNoRepeat.toFloat()) }
                var recentDragging by remember { mutableStateOf(false) }
                LaunchedEffect(recentNoRepeat) {
                    if (!recentDragging) sliderRecent = recentNoRepeat.toFloat()
                }
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Repeat, contentDescription = null)
                        Spacer(modifier = Modifier.width(16.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_recent_no_repeat))
                            Text(
                                text = stringResource(R.string.settings_recent_no_repeat_hint),
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = if (recentNoRepeat == 0) {
                                stringResource(R.string.settings_recent_no_repeat_off)
                            } else {
                                stringResource(
                                    R.string.settings_recent_no_repeat_value,
                                    recentNoRepeat,
                                )
                            },
                            color = LocalAccentColor.current,
                        )
                    }
                    Slider(
                        value = sliderRecent,
                        onValueChange = {
                            recentDragging = true
                            sliderRecent = it
                            viewModel.setRecentNoRepeat(it.toInt())
                        },
                        onValueChangeFinished = { recentDragging = false },
                        valueRange = 0f..WallpaperViewModel.MAX_RECENT_NO_REPEAT.toFloat(),
                        steps = WallpaperViewModel.MAX_RECENT_NO_REPEAT - 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Divider(modifier = Modifier.padding(horizontal = 16.dp))
                }

                HiOptionPickerRow(
                    title = stringResource(R.string.settings_scale_mode),
                    icon = Icons.Outlined.AspectRatio,
                    options = scaleModeOptions(),
                    selectedKey = globalScaleMode.name,
                    onSelect = { key -> scaleModeOf(key)?.let(viewModel::setGlobalScaleMode) },
                )

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                // 过渡动画: fade / slide / zoom / none
                // (SettingsKeys.SWITCH_TRANSITION_*)。选 "无" 时 ViewModel 会顺手把
                // 旧的 switch_fade_enabled 兼容位写成 off，其它值写成 on —— 这套兼容
                // 逻辑在 viewModel.setSwitchTransition 里，这里只给出用户选的那个值。
                // 说明文字（settings_transition_hint）保留在这一行里，跟着标题一起显示。
                HiOptionPickerRow(
                    title = stringResource(R.string.settings_transition),
                    subtitle = stringResource(R.string.settings_transition_hint),
                    icon = Icons.Outlined.Animation,
                    options = transitionOptions(),
                    selectedKey = transitionKeyOf(switchTransition),
                    onSelect = { viewModel.setSwitchTransition(it) },
                )

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                // Clarity enhancement for low-res media (default "auto" keeps the
                // current behavior; the option lets users tune it on-device).
                // 清晰度增强：只有开/关；打开后下面出现算法二选一（FSR1 / Anime4K）。
                SettingsSwitchItem(
                    icon = Icons.Outlined.HighQuality,
                    title = stringResource(R.string.settings_clarity),
                    subtitle = stringResource(R.string.settings_clarity_hint),
                    checked = clarityEnabled,
                    onCheckedChange = { viewModel.setClarityEnabled(it) }
                )

                if (clarityEnabled) {
                    HiOptionPickerRow(
                        title = stringResource(R.string.settings_enhance_algo),
                        subtitle = stringResource(R.string.settings_enhance_algo_hint),
                        options = enhanceAlgoOptions(),
                        selectedKey = enhanceAlgoOf(enhanceAlgo),
                        onSelect = { viewModel.setEnhanceAlgo(it) },
                        // 子行：缩进一级，明确挂在开关下面（和旋转方向同一形态）。
                        modifier = Modifier.padding(start = 16.dp, bottom = 12.dp),
                    )
                }

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                // 图片柔化（模糊）：只作用于图片壁纸（视频这一档还没做，
                // 见 SettingsKeys.BLUR_ENABLED 的说明）。
                SettingsSwitchItem(
                    icon = Icons.Outlined.BlurOn,
                    title = stringResource(R.string.settings_blur),
                    subtitle = stringResource(R.string.settings_blur_hint),
                    checked = blurEnabled,
                    onCheckedChange = { viewModel.setBlurEnabled(it) }
                )

                if (blurEnabled) {
                    var sliderBlur by remember { mutableFloatStateOf(blurStrength.toFloat()) }
                    var blurDragging by remember { mutableStateOf(false) }
                    LaunchedEffect(blurStrength) {
                        if (!blurDragging) sliderBlur = blurStrength.toFloat()
                    }
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.settings_blur_strength),
                                modifier = Modifier.weight(1f),
                            )
                            Text(text = "${sliderBlur.toInt()}%")
                        }
                        Slider(
                            value = sliderBlur,
                            onValueChange = {
                                blurDragging = true
                                sliderBlur = it
                                viewModel.setBlurStrength(it.toInt())
                            },
                            onValueChangeFinished = { blurDragging = false },
                            valueRange = 0f..100f,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                SettingsSwitchItem(
                    icon = Icons.AutoMirrored.Outlined.RotateRight,
                    title = stringResource(R.string.settings_auto_rotate),
                    subtitle = stringResource(R.string.settings_auto_rotate_hint),
                    checked = rotateMismatchEnabled,
                    onCheckedChange = { viewModel.toggleRotateMismatch(it) }
                )

                if (rotateMismatchEnabled) {
                    HiOptionPickerRow(
                        title = stringResource(R.string.settings_rotate_direction),
                        options = rotateDirectionOptions(),
                        selectedKey = rotateDirectionKey(rotateMismatchClockwise),
                        onSelect = { key ->
                            viewModel.setRotateMismatchClockwise(rotateDirectionClockwise(key))
                        },
                        // 子行：缩进一级（行自身已有 16dp 内边距），并保留原来的
                        // 底部留白，让它明显挂在上面那个开关下面。
                        modifier = Modifier.padding(start = 16.dp, bottom = 12.dp),
                    )
                }

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                SettingsSwitchItem(
                    icon = Icons.Outlined.SlowMotionVideo,
                    title = stringResource(R.string.settings_ken_burns),
                    subtitle = stringResource(R.string.settings_ken_burns_hint),
                    checked = kenBurnsEnabled,
                    onCheckedChange = { viewModel.setKenBurnsEnabled(it) }
                )

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                // 视频壁纸播放声音：只在桌面可见时出声（见 4.9.x「视频壁纸声音」）。
                SettingsSwitchItem(
                    icon = Icons.Outlined.MusicNote,
                    title = stringResource(R.string.settings_video_sound),
                    subtitle = stringResource(R.string.settings_video_sound_hint),
                    checked = videoSoundEnabled,
                    onCheckedChange = { viewModel.setVideoSoundEnabled(it) }
                )

                if (videoSoundEnabled) {
                    // 独立音量：输出换到「闹钟音量轨」，响度上限 = 系统闹钟音量，媒体
                    // 音量键与其它 App 的媒体音量都不再影响壁纸。音量键在系统里固定调
                    // 媒体音量，所以这里直接显示当前闹钟档位，并给一个去系统设置的入口。
                    val alarm = if (videoSoundIndependent) {
                        rememberAlarmVolume()
                    } else {
                        0 to 0
                    }
                    // 跳到系统声音设置用的 context：LocalContext.current 是 @Composable
                    // 取值，只能在组合里读，不能写在 onClick 的 lambda 里。
                    val pageContext = LocalContext.current
                    SettingsSwitchItem(
                        icon = Icons.Outlined.VolumeUp,
                        title = stringResource(R.string.settings_video_sound_independent),
                        subtitle = if (videoSoundIndependent) {
                            stringResource(R.string.settings_video_sound_independent_hint) +
                                "\n" + stringResource(
                                    R.string.settings_video_sound_alarm_volume,
                                    alarm.first,
                                    alarm.second
                                )
                        } else {
                            stringResource(R.string.settings_video_sound_independent_hint)
                        },
                        checked = videoSoundIndependent,
                        onCheckedChange = { viewModel.setVideoSoundIndependent(it) },
                    )
                    // 壁纸音量（0–100）：AudioTrack.setVolume 的乘数——独立音量时乘在
                    // 闹钟音量那一档上，否则乘在媒体音量上。两种都只能压小，最大 = 该
                    // 轨当前档位。
                    var sliderVolume by remember {
                        mutableFloatStateOf(videoSoundVolume.toFloat())
                    }
                    var volumeDragging by remember { mutableStateOf(false) }
                    LaunchedEffect(videoSoundVolume) {
                        if (!volumeDragging) sliderVolume = videoSoundVolume.toFloat()
                    }
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.settings_video_sound_volume),
                                modifier = Modifier.weight(1f),
                            )
                            Text(text = "${sliderVolume.toInt()}%")
                        }
                        Slider(
                            value = sliderVolume,
                            onValueChange = {
                                volumeDragging = true
                                sliderVolume = it
                                viewModel.setVideoSoundVolume(it.toInt())
                            },
                            onValueChangeFinished = { volumeDragging = false },
                            valueRange = 0f..100f,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (videoSoundIndependent) {
                            TextButton(
                                onClick = { openSystemSoundSettings(pageContext) },
                                contentPadding = PaddingValues(0.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.settings_video_sound_alarm_open
                                    )
                                )
                            }
                            // 上一版（v31 前后）开独立音量时会把闹钟抬到最大、关掉才还原，
                            // 进程被杀就没还原成 —— 那种设备上闹钟会一直最响。这里只提供
                            // "点一下收回来"，不自动改：调低闹钟音量会导致漏闹钟，而且当年
                            // 抬升前的原值没有落盘，事后无法还原到正确值。
                            if (AlarmVolumeRestore.looksStuckAtMax(alarm.first, alarm.second)) {
                                TextButton(
                                    onClick = {
                                        restoreAlarmVolume(
                                            pageContext,
                                            AlarmVolumeRestore.targetFor(alarm.second),
                                        )
                                    },
                                    contentPadding = PaddingValues(0.dp),
                                ) {
                                    Text(
                                        text = stringResource(
                                            R.string.settings_video_sound_alarm_restore,
                                            AlarmVolumeRestore.targetFor(alarm.second),
                                        )
                                    )
                                }
                            }
                        }
                    }
                    Divider(modifier = Modifier.padding(horizontal = 16.dp))
                }

                Divider(modifier = Modifier.padding(horizontal = 16.dp))


                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                // 视频循环播放（默认开）：关掉后视频只播一遍，停在最后一帧。
                SettingsSwitchItem(
                    icon = Icons.Outlined.Loop,
                    title = stringResource(R.string.settings_video_loop),
                    subtitle = stringResource(R.string.settings_video_loop_hint),
                    checked = videoLoopEnabled,
                    onCheckedChange = { viewModel.setVideoLoopEnabled(it) }
                )

                Divider(modifier = Modifier.padding(horizontal = 16.dp))

                // 视频播完再切：视频播完就换一张，不依赖定时切换；
                // 手动/解锁/双击/悬浮按钮仍立即生效。
                // **依赖循环播放**：不循环就不会有"播完"，所以循环关掉时这一行置灰。
                SettingsSwitchItem(
                    icon = Icons.Outlined.Movie,
                    title = stringResource(R.string.settings_video_play_to_end),
                    subtitle = stringResource(
                        if (videoLoopEnabled) {
                            R.string.settings_video_play_to_end_hint
                        } else {
                            R.string.settings_video_play_to_end_needs_loop
                        }
                    ),
                    checked = videoPlayToEnd && videoLoopEnabled,
                    enabled = videoLoopEnabled,
                    onCheckedChange = { viewModel.setVideoPlayToEnd(it) }
                )

                // 播几次后切换（默认 1）；只有开关打开时才出现，关掉后计数
                // 保留（下次打开还是上次选的值）。
                if (videoPlayToEnd && videoLoopEnabled) {
                    Divider(modifier = Modifier.padding(horizontal = 16.dp))
                    VideoRepeatCountRow(
                        repeats = state.videoPlayToEndRepeats,
                        onSelect = { viewModel.setVideoPlayToEndRepeats(it) }
                    )
                    Divider(modifier = Modifier.padding(horizontal = 16.dp))
                    // 只切视频：这一跳只在动图里挑（没有任何动图时保持当前视频继续放）。
                    SettingsSwitchItem(
                        icon = Icons.Outlined.Videocam,
                        title = stringResource(R.string.settings_video_play_to_end_only_video),
                        subtitle = stringResource(R.string.settings_video_play_to_end_only_video_hint),
                        checked = videoPlayToEndOnlyVideo,
                        onCheckedChange = { viewModel.setVideoPlayToEndOnlyVideo(it) }
                    )
                }
        }

    }
}

/**
 * 视频播完再切 → 「播放次数」：行右侧显示当前值，点一下弹输入框，**任意正整数**
 * （不设上限；只有 0 和空会被挡下来，等于至少播 1 遍）。
 */
@Composable
private fun VideoRepeatCountRow(
    repeats: Int,
    onSelect: (Int) -> Unit,
) {
    var dialogOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { dialogOpen = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Repeat, contentDescription = null)
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_video_play_to_end_repeats))
            Text(
                text = stringResource(R.string.settings_video_play_to_end_repeats_hint),
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(R.string.settings_video_play_to_end_repeats_value, repeats),
            color = LocalAccentColor.current,
        )
    }
    if (dialogOpen) {
        // 输入框里只留数字：用 String 存，空串时"确定"不可点，避免把 0 存进设置。
        var text by remember { mutableStateOf(repeats.toString()) }
        val parsed = text.toIntOrNull()
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { dialogOpen = false },
            title = { Text(stringResource(R.string.settings_video_play_to_end_repeats)) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = text,
                    onValueChange = { input ->
                        // 只接受数字，且限制到 Int 上限（再大就存不进设置）。
                        val digits = input.filter { it.isDigit() }.take(9)
                        text = digits
                    },
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                    ),
                    label = { Text(stringResource(R.string.settings_video_play_to_end_repeats_input)) },
                    isError = parsed == null || parsed < 1,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = parsed != null && parsed >= 1,
                    onClick = {
                        parsed?.let { if (it >= 1) onSelect(it) }
                        dialogOpen = false
                    },
                ) {
                    Text(stringResource(R.string.action_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { dialogOpen = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

// --- 选项表（纯逻辑，单测见 ui/theme/HiOptionLogicTest.kt） -------------------
//
// 这些函数只做"枚举/存储值 ↔ 面板选项"的映射，不碰 Compose、不碰 Room，
// 所以可以直接在 JVM 单测里断言：每个可选值都在面板里、每个 key 都能映射回
// 原来的枚举、文案资源没有串行。

/** 切换模式面板：key 用 [SwitchMode] 的名字，因为它就是存进设置里的值。 */
internal fun switchModeOptions(): List<HiOptionSpec> = SwitchMode.entries.map { mode ->
    HiOptionSpec(
        key = mode.name,
        labelRes = when (mode) {
            SwitchMode.RANDOM -> R.string.switch_mode_random
            SwitchMode.SEQUENTIAL -> R.string.switch_mode_sequential
            SwitchMode.SHUFFLE -> R.string.switch_mode_shuffle
        },
    )
}

/** 面板 key → [SwitchMode]；未知 key 返回 null（绝不 `valueOf` 抛出崩在 UI 线程）。 */
internal fun switchModeOf(key: String): SwitchMode? =
    SwitchMode.entries.firstOrNull { it.name == key }

/** 缩放模式面板：key 用 [ScaleMode] 的名字（同 [switchModeOptions]）。 */
internal fun scaleModeOptions(): List<HiOptionSpec> = ScaleMode.entries.map { mode ->
    HiOptionSpec(
        key = mode.name,
        labelRes = when (mode) {
            ScaleMode.FILL -> R.string.scale_mode_fill
            ScaleMode.FIT -> R.string.scale_mode_fit
            ScaleMode.STRETCH -> R.string.scale_mode_stretch
        },
    )
}

/** 面板 key → [ScaleMode]；未知 key 返回 null。 */
internal fun scaleModeOf(key: String): ScaleMode? =
    ScaleMode.entries.firstOrNull { it.name == key }

// 过渡动画面板：key 就是存进 SettingsKeys.SWITCH_TRANSITION 的字符串。
// （跟着控件从「切换方式」页搬过来：设置项和它的选项表放在同一个文件里。）

/** 过渡动画面板。 */
internal fun transitionOptions(): List<HiOptionSpec> = listOf(
    HiOptionSpec(SettingsKeys.SWITCH_TRANSITION_FADE, R.string.transition_fade),
    HiOptionSpec(SettingsKeys.SWITCH_TRANSITION_SLIDE, R.string.transition_slide),
    HiOptionSpec(SettingsKeys.SWITCH_TRANSITION_ZOOM, R.string.transition_zoom),
    HiOptionSpec(SettingsKeys.SWITCH_TRANSITION_NONE, R.string.transition_none),
)

/**
 * 存的过渡动画 → 面板认得的 key。
 *
 * 渲染端只把 "fade"/"slide"/"zoom" 当成有动画，其余值（例如从备份文件里恢复进来的
 * 陌生字符串）都是**没有过渡**（见 WallpaperRenderer 对 transitionMode 的判断），
 * 所以未知值归一化到"无"：行右侧说的就是用户实际会看到的效果。
 */
internal fun transitionKeyOf(stored: String): String =
    if (hasHiOption(transitionOptions(), stored)) stored else SettingsKeys.SWITCH_TRANSITION_DEFAULT

// 超分算法：key 就是设置里存的值（SettingsKeys.ENHANCE_ALGO / engine.EnhanceMode）。

/** 超分算法面板：FSR1 在前（默认值）。 */
internal fun enhanceAlgoOptions(): List<HiOptionSpec> = listOf(
    HiOptionSpec(com.wallpaperswitcher.engine.EnhanceMode.FSR1_KEY, R.string.settings_fsr1),
    HiOptionSpec(com.wallpaperswitcher.engine.EnhanceMode.ANIME4K_KEY, R.string.settings_anime4k),
)

/** 存的算法 → 面板认得的 key；未知值归一到 FSR1（与 EnhanceMode.fromKey 同口径）。 */
internal fun enhanceAlgoOf(stored: String): String =
    if (stored == com.wallpaperswitcher.engine.EnhanceMode.ANIME4K_KEY) {
        com.wallpaperswitcher.engine.EnhanceMode.ANIME4K_KEY
    } else {
        com.wallpaperswitcher.engine.EnhanceMode.FSR1_KEY
    }

// 旋转方向在设置里存的是布尔（SettingsKeys.ROTATE_MISMATCH_CW），面板需要两个 key。
internal const val ROTATE_KEY_CW = "cw"
internal const val ROTATE_KEY_CCW = "ccw"

/** 旋转方向面板：顺时针在前（默认值）。 */
internal fun rotateDirectionOptions(): List<HiOptionSpec> = listOf(
    HiOptionSpec(ROTATE_KEY_CW, R.string.rotate_clockwise),
    HiOptionSpec(ROTATE_KEY_CCW, R.string.rotate_counter_clockwise),
)

/** 当前是否顺时针 → 面板 key。 */
internal fun rotateDirectionKey(clockwise: Boolean): String =
    if (clockwise) ROTATE_KEY_CW else ROTATE_KEY_CCW

/** 面板 key → 要写进设置的布尔值。 */
internal fun rotateDirectionClockwise(key: String): Boolean = key == ROTATE_KEY_CW

/**
 * 当前闹钟音量（档位, 最大档位）。
 *
 * 独立音量下壁纸响度由它决定，所以在开关副标题里直接显示：用户按音量键时能看到
 * 数字跟着变（系统没有"音量变化"的公开回调，这里 1 秒读一次，只在可见时跑）。
 */
@Composable
private fun rememberAlarmVolume(): Pair<Int, Int> {
    val context = LocalContext.current
    val state = produceState(initialValue = alarmVolumeOf(context)) {
        while (true) {
            delay(1_000)
            val next = alarmVolumeOf(context)
            if (next != value) value = next
        }
    }
    return state.value
}

/**
 * 把闹钟音量写回一个保守档（只有用户点了「恢复到 n」才会走到这里）。
 *
 * 需要 MODIFY_AUDIO_SETTINGS（清单里已声明）；写入失败/被固定音量策略拒绝时返回 false，
 * 界面上的档位不会再变（轮询读到的仍是原值），不会假装成功。
 */
private fun restoreAlarmVolume(context: Context, target: Int): Boolean = try {
    val am = context.getSystemService(AudioManager::class.java)
    if (am == null) {
        false
    } else {
        am.setStreamVolume(AudioManager.STREAM_ALARM, target.coerceAtLeast(1), 0)
        true
    }
} catch (_: Throwable) {
    false
}

/** 打开系统「声音与振动」设置：改闹钟音量是系统级控件，应用只能把用户送过去。 */
private fun openSystemSoundSettings(context: Context) {
    try {
        context.startActivity(
            Intent(android.provider.Settings.ACTION_SOUND_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Throwable) {
    }
}

/** 读一次闹钟音量；取不到时返回 (0, 1)，不会因为读取失败把设置页打崩。 */
private fun alarmVolumeOf(context: Context): Pair<Int, Int> = try {
    val am = context.getSystemService(AudioManager::class.java)
    val max = am?.getStreamMaxVolume(AudioManager.STREAM_ALARM) ?: 0
    val current = am?.getStreamVolume(AudioManager.STREAM_ALARM) ?: 0
    current to max.coerceAtLeast(1)
} catch (_: Throwable) {
    0 to 1
}
