package com.arox.agent.ui.screen.onboarding

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.arox.agent.R

/**
 * 新手引导第 4 页 —— 配置工作区（引导序号 8，可跳过；v3 换 M3 卡片）。
 *
 * 两个互斥选项（各一张 ElevatedCard + M3 ListItem，leading 为单选钮 + 图标容器）：
 *  - 操控所有文件（默认）：Agent 的文件操作范围 = 整个公共存储，
 *    依赖上一页的「所有文件访问」权限；整卡可点选；
 *  - 指定工作区文件夹：系统 SAF 目录选择器（ACTION_OPEN_DOCUMENT_TREE）
 *    选定一个文件夹作为 Agent 的默认工作区，选定即经
 *    takePersistableUriPermission 持久化授权（chaos-crash-audit C-09 的
 *    教训：不持久化的 content URI 重启即失效）；卡内 FilledTonalButton
 *    为选择器的主要入口。
 *
 * 选择即时经 [onWorkspaceSelected] 回调持久化（即使引导中途被杀进程，
 * 选择也不丢）；跳过 = 维持默认「操控所有」。
 */
@Composable
internal fun OnboardingWorkspacePage(
    selectedScope: String,
    selectedFolderName: String,
    onWorkspaceSelected: (scope: String, folderUri: String, folderName: String) -> Unit
) {
    val context = LocalContext.current
    var mode by remember {
        mutableStateOf(
            if (selectedScope == WorkspaceScopes.FOLDER && selectedFolderName.isNotBlank()) {
                WorkspaceScopes.FOLDER
            } else WorkspaceScopes.ALL
        )
    }
    var folderName by remember { mutableStateOf(selectedFolderName) }

    val treeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            // SAF 持久化授权：读 + 写都要，缺写权限的工作区是只读摆设。
            // 极少数 provider 不带 persistable 标志 —— runCatching 吞掉，
            // URI 字符串仍记录（主存储卷的目录选择正常都带持久化授权）。
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val name = treeUriDisplayName(uri)
            folderName = name
            mode = WorkspaceScopes.FOLDER
            onWorkspaceSelected(WorkspaceScopes.FOLDER, uri.toString(), name)
        }
    }

    val folderMode = mode == WorkspaceScopes.FOLDER
    val entrance = rememberPageEntrance()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = OnboardingTopChromeHeight, bottom = OnboardingBottomChromeHeight)
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(8.dp))

        PageEntrance(entrance, step = 0) {
            OnboardingPageHeader(
                title = stringResource(R.string.onboarding_ws_title),
                description = stringResource(R.string.onboarding_ws_desc),
                badge = "8"
            )
        }
        Spacer(Modifier.height(24.dp))

        // ── 选项 A：操控所有文件（默认）──
        PageEntrance(entrance, step = 1) {
            WorkspaceOptionCard(
                icon = Icons.Default.Public,
                title = stringResource(R.string.onboarding_ws_all_title),
                description = stringResource(R.string.onboarding_ws_all_desc),
                selected = mode == WorkspaceScopes.ALL,
                onClick = {
                    mode = WorkspaceScopes.ALL
                    onWorkspaceSelected(WorkspaceScopes.ALL, "", "")
                }
            )
        }
        Spacer(Modifier.height(12.dp))

        // ── 选项 B：指定工作区文件夹 ──
        PageEntrance(entrance, step = 2) {
            WorkspaceFolderCard(
                selected = folderMode,
                folderName = folderName,
                onPick = { treeLauncher.launch(null) }
            )
        }

        Spacer(Modifier.height(20.dp))
        PageEntrance(entrance, step = 3) {
            Text(
                text = stringResource(R.string.onboarding_ws_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** 工作区范围取值（持久化在 AgentSettings.workspaceScope）。 */
object WorkspaceScopes {
    /** 操控所有公共存储（默认）。 */
    const val ALL = "all"

    /** 指定 SAF 文件夹为工作区。 */
    const val FOLDER = "folder"
}

/** 单选钮 + 图标容器的 leading 组合（两个选项卡共用）。 */
@Composable
private fun WorkspaceOptionLeading(
    icon: ImageVector,
    selected: Boolean,
    onRadioClick: (() -> Unit)?
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // 单选钮只做选中态指示：onRadioClick 为 null 时点击由整卡承接（不抢焦点）
        RadioButton(selected = selected, onClick = onRadioClick)
        OnboardingIconContainer(icon = icon, modifier = Modifier.size(40.dp), iconSize = 22.dp)
    }
}

/** 选项 A 卡：ElevatedCard(onClick) 整卡可选，行内单选钮随选中态联动。 */
@Composable
private fun WorkspaceOptionCard(
    icon: ImageVector,
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        ListItem(
            headlineContent = {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            supportingContent = {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            leadingContent = {
                WorkspaceOptionLeading(icon = icon, selected = selected, onRadioClick = null)
            },
            trailingContent = {
                if (selected) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * 选项 B 卡：未选中时单选钮可直接拉起 SAF 选择器；卡内 FilledTonalButton 是
 * 选择器的主要入口（已选定时文案变「重新选择」），选定后回显当前工作区。
 */
@Composable
private fun WorkspaceFolderCard(
    selected: Boolean,
    folderName: String,
    onPick: () -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
        ) {
            ListItem(
                headlineContent = {
                    Text(
                        text = stringResource(R.string.onboarding_ws_folder_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                },
                supportingContent = {
                    Text(
                        text = stringResource(R.string.onboarding_ws_folder_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                leadingContent = {
                    WorkspaceOptionLeading(
                        icon = Icons.Default.FolderOpen,
                        selected = selected,
                        onRadioClick = if (selected) null else onPick
                    )
                },
                trailingContent = {
                    if (selected) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            // 已选定文件夹：显示当前工作区（色调容器底的 M3 列表行）
            if (selected && folderName.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                ) {
                    ListItem(
                        headlineContent = {
                            Text(
                                text = stringResource(R.string.onboarding_ws_current_folder, folderName),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        },
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Default.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(20.dp)
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            FilledTonalButton(
                onClick = onPick,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.FolderOpen,
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize)
                )
                Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                Text(
                    text = if (selected && folderName.isNotBlank()) {
                        stringResource(R.string.onboarding_ws_folder_repick)
                    } else {
                        stringResource(R.string.onboarding_ws_folder_pick)
                    }
                )
            }
        }
    }
}

/**
 * SAF tree URI → 人类可读文件夹名。
 *
 * tree URI 的 documentId 形如 primary:Download/MyFolder（卷:路径），
 * 取路径最后一段做显示名；无路径段的退回卷名。DocumentsContract 是
 * framework API（API 21+，minSdk 26 直接可用），不必引入 documentfile 依赖。
 */
private fun treeUriDisplayName(uri: Uri): String {
    return runCatching {
        val docId = DocumentsContract.getTreeDocumentId(uri)
        val lastSegment = docId.substringAfterLast('/')
        if (lastSegment.isNotBlank() && lastSegment != docId) {
            lastSegment
        } else {
            docId.substringAfterLast(':').removeSuffix(":").ifBlank { docId }
        }
    }.getOrNull()
        ?: uri.lastPathSegment
        ?: uri.toString()
}
