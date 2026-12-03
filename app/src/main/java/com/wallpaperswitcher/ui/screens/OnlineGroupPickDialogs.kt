package com.wallpaperswitcher.ui.screens

import com.wallpaperswitcher.ui.theme.HiAlertDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.WallpaperGroup

/**
 * 网盘浏览页用的三个弹层：选分组、新建分组、添加进度。
 *
 * 单独放在这里，是因为 [OnlineBrowserDialog] 里原本把浏览、搜索、下载、分组、进度
 * 五种互不相干的 UI 塞在同一个 Composable 里（一个逻辑改动要动同一个千行文件）。
 */

/** 选分组：列出全部分组（可选任意分组），末尾给「新建分组…」。 */
@Composable
internal fun GroupPickerDialog(
    groups: List<WallpaperGroup>,
    onDismiss: () -> Unit,
    onPick: (groupId: Long) -> Unit,
    onCreateGroup: () -> Unit,
) {
    HiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.online_viewer_group_pick)) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 480.dp)) {
                items(groups, key = { it.id }) { group ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(group.id) }
                            .padding(horizontal = 8.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = group.name,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Divider()
                }
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onCreateGroup)
                            .padding(horizontal = 8.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Outlined.Add,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.online_group_create),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** 新建分组：填入名字后建组并立刻把这一批下进去。 */
@Composable
internal fun CreateGroupDialog(
    name: String,
    onNameChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    HiAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.online_group_create)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                label = { Text(stringResource(R.string.online_group_name)) },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = onConfirm) {
                Text(stringResource(R.string.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/**
 * 压缩包密码输入（ZipCrypto）。
 *
 * 网盘上的图包很多是加密 zip：列表能看（只读中央目录），但取图必须解密。
 * 输一次就够，导入勾选的条目时复用。
 */
@Composable
internal fun ArchivePasswordDialog(
    archiveName: String,
    initial: String,
    /** 上一次校验失败：保留输入内容，只加一行红字。 */
    error: Boolean = false,
    /** 正在校验（读 12 字节加密头，通常一瞬间）。 */
    verifying: Boolean = false,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // key 只跟包名走：校验失败时不要重置输入框，用户才能改几个字符重试。
    var value by remember(archiveName) { mutableStateOf(initial) }
    HiAlertDialog(
        onDismissRequest = { if (!verifying) onDismiss() },
        title = { Text(stringResource(R.string.online_archive_password_label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    archiveName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error) {
                    Text(
                        stringResource(R.string.online_archive_wrong_password),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = value.isNotBlank() && !verifying,
                onClick = { onConfirm(value) },
            ) {
                Text(
                    if (verifying) stringResource(R.string.online_archive_verifying)
                    else stringResource(R.string.action_ok)
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !verifying, onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

/** 添加进度：文件名 + 已下载/总大小 + 百分比条（视频动辄几百 MB，必须有反馈）。 */
@Composable
internal fun AddToGroupProgressDialog(
    name: String,
    doneBytes: Long,
    totalBytes: Long,
) {
    val fraction = if (totalBytes > 0L) {
        (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
    } else {
        0f
    }
    HiAlertDialog(
        onDismissRequest = {},
        title = { Text(name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(
                        R.string.online_group_progress,
                        formatSize(doneBytes),
                        if (totalBytes > 0L) formatSize(totalBytes) else "?",
                        (fraction * 100).toInt(),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fraction)
                            .height(6.dp)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
            }
        },
        confirmButton = {},
    )
}

/** 字节数 → 人类可读（KB/MB/GB）。进度弹层与列表行共用。 */
internal fun formatSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes.toDouble() / (1L shl 30))
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes.toDouble() / (1L shl 20))
    bytes >= 1L shl 10 -> "%.0f KB".format(bytes.toDouble() / (1L shl 10))
    else -> "$bytes B"
}
