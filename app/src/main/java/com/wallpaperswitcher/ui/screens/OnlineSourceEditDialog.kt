package com.wallpaperswitcher.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.wallpaperswitcher.R
import com.wallpaperswitcher.data.OnlineSource
import com.wallpaperswitcher.ui.theme.HiAlertDialog
import com.wallpaperswitcher.viewmodel.WallpaperViewModel
import kotlinx.coroutines.launch

/**
 * 网盘来源的「新建 / 编辑」表单。
 *
 * 排版：字段按「连接 / 账号 / 显示」三组排列（MIUI 文件管理风的表单分组）。
 *
 * 关于容器：**用 [HiAlertDialog]（项目里 30+ 个对话框都在用）而不是 Miuix
 * `SuperDialog`**。试过 SuperDialog，它的内容区没有高度约束（`content()` 直接放在
 * 一个 bottom-aligned 的 Column 里，既不给 maxHeight 也不自己滚动），放进这个
 * 多字段表单后内容超出窗口，出现"看得见但点不动"的错位。这里在 [HiAlertDialog]
 * 里显式给内容加 `heightIn(max = 460.dp)` + `verticalScroll`，保证任何屏幕尺寸下
 * 字段和按钮都在可点区域内。
 *
 * 一个表单同时承担 WebDAV（`http://IP:5244/dav`）和 SMB（`smb://IP/share`）：
 * 地址前缀决定类型，只有 WebDAV 才显示「同步间隔 / 保留数量」。
 *
 * 密码留空 = 不修改（编辑已有来源时不必重输）；新建时留空表示匿名访问。
 */
@Composable
internal fun OnlineSourceEditDialog(
    viewModel: WallpaperViewModel,
    /** null = 新建。 */
    source: OnlineSource?,
    onDismiss: () -> Unit,
    /** true = 直接作为整页渲染（WebDAV 页内联）；false = 传统对话框。 */
    embedded: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val editing = source != null
    var name by remember(source?.id) {
        // 库里 name 为空时保存逻辑会回填成地址（列表用它当标题）；编辑框里不该
        // 让用户以为"名称"就是一个 URL，所以这种回填值显示成空（可重新命名）。
        mutableStateOf(
            source?.name?.takeIf { it.isNotBlank() && it != source?.webdavUrl?.trim() }
                .orEmpty()
        )
    }
    var baseUrl by remember(source?.id) {
        mutableStateOf(source?.webdavUrl?.ifBlank { null } ?: source?.url.orEmpty())
    }
    var path by remember(source?.id) { mutableStateOf(source?.webdavPath.orEmpty()) }
    var user by remember(source?.id) { mutableStateOf(source?.username.orEmpty()) }
    var password by remember(source?.id) { mutableStateOf("") }
    var interval by remember(source?.id) {
        mutableStateOf((source?.intervalMinutes ?: 60).toString())
    }
    var keep by remember(source?.id) {
        mutableStateOf((source?.keepCount ?: 30).toString())
    }
    var saveFailed by remember { mutableStateOf(false) }
    var confirmingDelete by remember { mutableStateOf(false) }
    /** 已保存的密码读不出来（换机 / 清除数据后 Keystore 里没有那把钥匙）。 */
    var passwordUnreadable by remember(source?.id) { mutableStateOf(false) }
    /** 密码是否显示成明文（默认遮蔽成点）。 */
    var showPassword by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    // 编辑时把已保存的密码读出来填进输入框（默认显示成点，右侧眼睛看明文）。
    // 旧行为是"永远空着，留空 = 不修改"——保存完再进来看到空白，用户会以为
    // 密码根本没存上。解密失败（换机、清除数据）才留空，并在下面明确提示。
    LaunchedEffect(source?.id) {
        val stored = source ?: return@LaunchedEffect
        if (stored.passwordCipher.isEmpty()) return@LaunchedEffect
        val plain = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                com.wallpaperswitcher.engine.OnlineSecretStore.decrypt(stored.passwordCipher)
            }.getOrNull()
        }
        if (plain.isNullOrEmpty()) {
            passwordUnreadable = true
        } else if (password.isEmpty()) {
            // 用户可能已经在输入了：只在还空着的时候填，别覆盖。
            password = plain
        }
    }

    // 同一个输入框既支持 WebDAV 也支持 SMB：这里统一算一次"是哪种、格式对不对"。
    val trimmedUrl = baseUrl.trim()
    val isSmbUrl = trimmedUrl.startsWith(
        com.wallpaperswitcher.engine.SmbClient.SCHEME, ignoreCase = true,
    )
    val urlValid = when {
        trimmedUrl.isEmpty() -> false
        isSmbUrl -> trimmedUrl.substring(com.wallpaperswitcher.engine.SmbClient.SCHEME.length)
            .split('/').count { it.isNotBlank() } >= 2
        else -> trimmedUrl.startsWith("http://", true) || trimmedUrl.startsWith("https://", true)
    }

    val dialogTitle = if (editing) {
        stringResource(R.string.online_netdisk_edit_title)
    } else {
        stringResource(R.string.online_netdisk_add)
    }

    // 整页形态下没有对话框的 dismiss 兜底，系统返回键要自己接。
    androidx.activity.compose.BackHandler(enabled = embedded) { onDismiss() }

    /** 表单正文（连接 / 账号 / 显示 三组字段）：页面壳与对话框壳共用。 */
    val formBody: @Composable () -> Unit = {
            Column(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // ---------- 连接 ----------
                OnlineSourceGroupLabel(stringResource(R.string.online_netdisk_group_connection))
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it; saveFailed = false },
                    label = { Text(stringResource(R.string.online_netdisk_address)) },
                    placeholder = { Text(stringResource(R.string.online_netdisk_url_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                // 地址会被认成哪种来源、格式对不对，直接写在输入框下面。
                when {
                    baseUrl.isBlank() -> Unit
                    !urlValid -> Text(
                        text = stringResource(R.string.online_netdisk_invalid_url),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    else -> Text(
                        text = if (isSmbUrl) "SMB" else "WebDAV",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text(stringResource(R.string.online_netdisk_path)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                // ---------- 账号 ----------
                OnlineSourceGroupLabel(stringResource(R.string.online_netdisk_group_account))
                OutlinedTextField(
                    value = user,
                    onValueChange = { user = it },
                    label = { Text(stringResource(R.string.online_netdisk_user)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 默认遮蔽成点；右侧「眼睛」切换明文（网盘口令长，盲输容易错）。
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.online_netdisk_password)) },
                    singleLine = true,
                    visualTransformation = if (showPassword) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                imageVector = if (showPassword) {
                                    Icons.Outlined.VisibilityOff
                                } else {
                                    Icons.Outlined.Visibility
                                },
                                contentDescription = stringResource(
                                    if (showPassword) {
                                        R.string.online_netdisk_hide_password
                                    } else {
                                        R.string.online_netdisk_show_password
                                    }
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                if (passwordUnreadable) {
                    Text(
                        text = stringResource(R.string.online_netdisk_password_unreadable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                // ---------- 显示 ----------
                OnlineSourceGroupLabel(stringResource(R.string.online_netdisk_group_display))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.online_netdisk_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 同步间隔 / 保留数量只影响"自动同步"（只有 WebDAV 参与），
                // SMB 是手动浏览 + 挑选下载，摆在这里只会让人以为还要配什么。
                if (!isSmbUrl) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = interval,
                            onValueChange = { v -> interval = v.filter { it.isDigit() } },
                            label = { Text(stringResource(R.string.online_netdisk_interval)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = keep,
                            onValueChange = { v -> keep = v.filter { it.isDigit() } },
                            label = { Text(stringResource(R.string.online_netdisk_keep)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                // ---------- 测试连接 ----------
                TextButton(
                    enabled = !testing && urlValid,
                    onClick = {
                        testing = true
                        testResult = null
                        scope.launch {
                            val result = viewModel.testOnlineSource(
                                baseUrl = baseUrl,
                                path = path,
                                username = user,
                                // 编辑时留空 = 用库里存的密文，测试要拿真密码
                                password = if (password.isEmpty() && source != null) {
                                    com.wallpaperswitcher.engine.OnlineSecretStore
                                        .decrypt(source.passwordCipher)
                                } else {
                                    password
                                },
                            )
                            testResult = if (result.ok) {
                                context.resources.getQuantityString(
                                    R.plurals.online_netdisk_test_ok,
                                    result.entries,
                                    result.entries,
                                )
                            } else {
                                context.getString(R.string.online_netdisk_test_fail, result.code)
                            }
                            testing = false
                        }
                    },
                ) {
                    Text(
                        if (testing) stringResource(R.string.online_netdisk_testing)
                        else stringResource(R.string.online_netdisk_test)
                    )
                }
                testResult?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                if (saveFailed) {
                    Text(
                        text = stringResource(R.string.online_netdisk_save_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
    }

    /** 保存按钮（页面底部与对话框确认按钮共用）。 */
    val confirmButtonContent: @Composable () -> Unit = {
            TextButton(
                enabled = urlValid && !testing,
                onClick = {
                    scope.launch {
                        saveFailed = false
                        val id = viewModel.saveOnlineSource(
                            id = source?.id ?: 0L,
                            // 地址前缀决定来源类型（同一个输入框，不用加类型选择器）。
                            type = if (isSmbUrl) OnlineSource.TYPE_SMB
                            else OnlineSource.TYPE_WEBDAV,
                            // 输入框里常带首尾空格/斜杠，存之前统一 trim。
                            name = name.trim(),
                            baseUrl = baseUrl.trim(),
                            path = path.trim(),
                            username = user.trim(),
                            password = password,
                            intervalMinutes = interval.toIntOrNull() ?: 60,
                            keepCount = keep.toIntOrNull() ?: 30,
                            // 「仅 Wi-Fi」开关已移除：新来源不再限制网络，
                            // 编辑时保留库里原来的值（老用户设过就照旧）。
                            wifiOnly = source?.wifiOnly ?: false,
                            chargingOnly = source?.chargingOnly ?: false,
                            enabled = source?.enabled ?: true,
                        )
                        if (id > 0L) onDismiss() else saveFailed = true
                    }
                },
            ) { Text(stringResource(R.string.action_save)) }
    }

    /** 取消 / 删除按钮（页面底部与对话框 dismiss 共用）。 */
    val dismissButtons: @Composable () -> Unit = {
            Row {
                if (editing) {
                    // 删除不可撤销：先确认（只删配置，已下载到分组的壁纸保留）。
                    TextButton(onClick = { confirmingDelete = true }) {
                        Text(stringResource(R.string.action_delete))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
    }

    if (embedded) {
        // 整页表单：高度交给屏幕，键盘弹出时整页上移（imePadding）。
        // 之前用对话框装这个多字段表单，键盘一弹可视区只剩一半，内容被顶出屏幕，
        // 看起来就是"填完密码页面没了、一片空白"。
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 6.dp, end = 6.dp, top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                    Text(
                        text = dialogTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 2.dp),
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    formBody()
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    dismissButtons()
                    confirmButtonContent()
                }
            }
        }
    } else {
        HiAlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text(
                    if (editing) stringResource(R.string.online_netdisk_edit_title)
                    else stringResource(R.string.online_netdisk_add)
                )
            },
            text = {
                // 对话框里仍要限高 + 内部滚动：字段多、屏幕矮时必须能滚。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) { formBody() }
            },
            confirmButton = confirmButtonContent,
            dismissButton = dismissButtons,
        )
    }

    if (confirmingDelete) {
        HiAlertDialog(
            onDismissRequest = { confirmingDelete = false },
            title = { Text(stringResource(R.string.online_netdisk_delete_title)) },
            text = { Text(stringResource(R.string.online_netdisk_delete_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingDelete = false
                        val id = source?.id ?: 0L
                        if (id > 0L) {
                            scope.launch {
                                viewModel.deleteOnlineSource(id)
                                onDismiss()
                            }
                        } else {
                            onDismiss()
                        }
                    },
                ) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDelete = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

/** 表单里的分组小标题（连接 / 账号 / 显示）。 */
@Composable
private fun OnlineSourceGroupLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
    )
}
