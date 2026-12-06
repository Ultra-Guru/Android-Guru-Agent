package com.arox.agent.ui.screen.market

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.arox.agent.ui.component.LocalFeedbackController
import com.arox.agent.R
import com.arox.agent.mcphost.McpHostManager
import com.arox.agent.ui.theme.LocalExtendedColors
import com.arox.agent.platform.mcphost.McpHostConfig
import com.arox.agent.platform.mcphost.HostAuditEntry
import dagger.hilt.android.lifecycle.HiltViewModel
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * # 逆向 MCP Host 设置区（#173）
 *
 * 插入位置：市场 → MCP 页签顶部（[BrowseMcpTab] 列表首项之前）。
 * 选择理由：MCP 页签本就是"连接 MCP 世界"的入口 —— 该页其余卡片是
 * 手机作为客户端**接出**（添加/导入工具源），本卡片是手机作为服务端**接入**
 * （外部 AI 连进来），同一页签内方向互补、认知聚合；且 MarketBrowseTabs
 * 的 LazyColumn 结构允许整卡插入无需改脚手架。
 */
@HiltViewModel
class McpHostViewModel @Inject constructor(
    private val manager: McpHostManager
) : ViewModel() {

    val config = manager.config
    val isRunning = manager.isRunning
    /** 真实监听地址（服务端 ServerSocket 绑定参数；未监听为 null）。 */
    val bindHost = manager.bindHost
    val sessions = manager.sessions
    val auditLog = manager.auditLog
    val lastError = manager.lastError

    fun setEnabled(enabled: Boolean) =
        manager.updateConfig(manager.config.value.copy(enabled = enabled))

    fun setPort(port: Int) =
        manager.updateConfig(manager.config.value.copy(port = port))

    fun setRateLimit(rate: Int) =
        manager.updateConfig(manager.config.value.copy(rateLimitPerMinute = rate))

    /** S-04：局域网暴露开关（变更经 updateConfig 自动重启生效绑定面）。 */
    fun setAllowLan(allow: Boolean) =
        manager.updateConfig(manager.config.value.copy(allowLan = allow))

    /** S-04：写/执行类工具暴露开关（即时生效，configProvider 每请求读取）。 */
    fun setExposeWriteTools(expose: Boolean) =
        manager.updateConfig(manager.config.value.copy(exposeWriteTools = expose))

    fun toggleCategory(name: String) = manager.toggleCategory(name)

    fun regenerateToken() = manager.regenerateToken()
}

/** 高风险分类（开启需显著提示）。 */
private val RISKY_CATEGORIES =
    setOf("SHELL", "TERMINAL", "APP", "UI", "GITHUB", "SECURITY")

@Composable
internal fun McpHostSection(viewModel: McpHostViewModel = hiltViewModel()) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val isRunning by viewModel.isRunning.collectAsStateWithLifecycle()
    val bindHost by viewModel.bindHost.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val auditLog by viewModel.auditLog.collectAsStateWithLifecycle()
    val lastError by viewModel.lastError.collectAsStateWithLifecycle()

    val context = LocalContext.current
    // #780：反馈收敛 —— Token 复制提示走统一 Snackbar 通道
    val feedback = LocalFeedbackController.current
    val clipboard = LocalClipboardManager.current
    val ip = remember { localSiteLocalAddress() }

    var tokenVisible by rememberSaveable { mutableStateOf(false) }
    var showRegenDialog by remember { mutableStateOf(false) }
    var connectExpanded by rememberSaveable { mutableStateOf(false) }
    // S-04：首次/每次启用前的确认弹窗（列明监听面、鉴权与工具暴露口径）
    var showEnableConfirmDialog by remember { mutableStateOf(false) }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            // ── 标题行：名称 + 状态灯 ──
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.mcphost_title),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        stringResource(R.string.mcphost_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusLight(running = isRunning)
                Spacer(Modifier.width(6.dp))
                Text(
                    if (isRunning) {
                        stringResource(R.string.mcphost_status_running, sessions.size)
                    } else {
                        stringResource(R.string.mcphost_status_stopped)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isRunning) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = config.enabled,
                    // S-04：开启须经确认弹窗（列明暴露面）；关闭直通
                    onCheckedChange = { turningOn ->
                        if (turningOn) showEnableConfirmDialog = true
                        else viewModel.setEnabled(false)
                    }
                )
            }

            // ── 监听地址行（单一事实源：服务端实际绑定参数，UI 不反推）──
            // 三态：运行中显示真实绑定面；enabled 未就绪（重启窗口/启动失败）
            // 显示预期地址（灰态，此处才允许由 allowLan 推断）；否则未监听。
            // 自带「运行中」字样 —— 截图/无障碍朗读不依赖上方纯色状态灯。
            val currentBindHost = bindHost
            val expectedHost = if (config.allowLan) "0.0.0.0" else "127.0.0.1"
            val bindLine = when {
                isRunning && currentBindHost != null -> stringResource(
                    R.string.mcphost_bind_running,
                    "$currentBindHost:${config.effectivePort}"
                )
                config.enabled -> stringResource(
                    R.string.mcphost_bind_pending,
                    "$expectedHost:${config.effectivePort}"
                )
                else -> stringResource(R.string.mcphost_bind_stopped)
            }
            Text(
                bindLine,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = if (isRunning) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            // ── 启动失败错误 ──
            val error = lastError
            if (config.enabled && !isRunning && error != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.mcphost_error_prefix, error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // ── 端口 + 限速 ──
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PortField(
                    modifier = Modifier.weight(1f),
                    initialValue = config.effectivePort,
                    label = stringResource(R.string.mcphost_port_label),
                    minIn = McpHostConfig.MIN_PORT,
                    maxIn = McpHostConfig.MAX_PORT,
                    onCommit = viewModel::setPort
                )
                PortField(
                    modifier = Modifier.weight(1f),
                    initialValue = config.effectiveRateLimitPerMinute,
                    label = stringResource(R.string.mcphost_rate_label),
                    minIn = 1,
                    maxIn = 10_000,
                    onCommit = viewModel::setRateLimit
                )
            }

            // ── S-04：绑定面开关（默认 loopback；局域网暴露需显式开启 + 风险警示）──
            SettingSwitchRow(
                label = stringResource(R.string.mcphost_lan_label),
                checked = config.allowLan,
                onCheckedChange = viewModel::setAllowLan
            )
            if (config.allowLan) {
                Text(
                    stringResource(R.string.mcphost_lan_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // ── S-04：写/执行类工具暴露开关（默认关；高危工具永不暴露）──
            SettingSwitchRow(
                label = stringResource(R.string.mcphost_write_label),
                checked = config.exposeWriteTools,
                onCheckedChange = viewModel::setExposeWriteTools
            )
            Text(
                stringResource(R.string.mcphost_write_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // ── Token 行 ──
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.mcphost_token_label),
                style = MaterialTheme.typography.labelMedium
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (tokenVisible) config.token
                    else "•".repeat(config.token.length.coerceAtMost(32)),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(onClick = { tokenVisible = !tokenVisible }) {
                    Icon(
                        if (tokenVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = stringResource(
                            if (tokenVisible) R.string.mcphost_token_hide else R.string.mcphost_token_show
                        )
                    )
                }
                IconButton(onClick = {
                    clipboard.setText(AnnotatedString(config.token))
                    feedback.show(context.getString(R.string.mcphost_token_copied))
                }) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = stringResource(R.string.mcphost_token_copy)
                    )
                }
                IconButton(onClick = { showRegenDialog = true }) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.mcphost_token_regenerate)
                    )
                }
            }

            // ── 分类白名单 ──
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.mcphost_categories_title),
                style = MaterialTheme.typography.labelMedium
            )
            Text(
                stringResource(R.string.mcphost_categories_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            CategoryChips(
                allowed = config.allowedCategories,
                onToggle = viewModel::toggleCategory
            )
            if (config.allowedCategories.any { it.uppercase() in RISKY_CATEGORIES }) {
                Text(
                    stringResource(R.string.mcphost_categories_risky),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // ── 黑名单只读说明 ──
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.mcphost_blacklist_title),
                style = MaterialTheme.typography.labelMedium
            )
            Text(
                stringResource(
                    R.string.mcphost_blacklist_hint,
                    config.blockedToolIds.joinToString(", ")
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // ── 审计日志（最近 20 条）──
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.mcphost_audit_title),
                style = MaterialTheme.typography.labelMedium
            )
            if (auditLog.isEmpty()) {
                Text(
                    stringResource(R.string.mcphost_audit_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                AuditLogList(entries = auditLog.take(20))
            }

            // ── 如何连接（折叠）──
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.mcphost_connect_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium
                )
                IconButton(onClick = { connectExpanded = !connectExpanded }) {
                    Icon(
                        if (connectExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = stringResource(R.string.mcphost_connect_title)
                    )
                }
            }
            if (connectExpanded) {
                Text(
                    stringResource(R.string.mcphost_connect_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                // host 与当前绑定面一致：回环态填 PC 侧转发地址 127.0.0.1
                //（手机自身局域网 IP 永远连不上回环监听）；LAN 态填手机站点 IP。
                val connectHost = if (config.allowLan)
                    ip ?: stringResource(R.string.mcphost_connect_ip_placeholder)
                else "127.0.0.1"
                if (!config.allowLan) {
                    Text(
                        stringResource(
                            R.string.mcphost_connect_loopback_hint,
                            config.effectivePort
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        stringResource(
                            R.string.mcphost_connect_json,
                            connectHost,
                            config.effectivePort,
                            config.token
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }

    // S-04：启用确认 —— 列明端口/鉴权/绑定面/工具暴露口径，确认才真正开启
    if (showEnableConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showEnableConfirmDialog = false },
            title = { Text(stringResource(R.string.mcphost_enable_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.mcphost_enable_confirm_text,
                        config.effectivePort
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setEnabled(true)
                    showEnableConfirmDialog = false
                }) { Text(stringResource(R.string.mcphost_enable_confirm_ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showEnableConfirmDialog = false }) {
                    Text(stringResource(R.string.mcphost_enable_confirm_cancel))
                }
            }
        )
    }

    if (showRegenDialog) {
        AlertDialog(
            onDismissRequest = { showRegenDialog = false },
            title = { Text(stringResource(R.string.mcphost_token_regen_title)) },
            text = { Text(stringResource(R.string.mcphost_token_regen_text)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.regenerateToken()
                    showRegenDialog = false
                }) { Text(stringResource(R.string.mcphost_token_regenerate)) }
            },
            dismissButton = {
                TextButton(onClick = { showRegenDialog = false }) {
                    Text(stringResource(R.string.mcphost_regen_cancel))
                }
            }
        )
    }
}

/** S-04：设置行形态的开关（label 左、Switch 右；与卡片内其他行密度一致）。 */
@Composable
private fun SettingSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 状态灯（绿=运行 / 灰=停止）。 */
@Composable
private fun StatusLight(running: Boolean) {
    Box(
        modifier = Modifier
            .size(10.dp)
            .background(
                // UI-016：状态色收编 token（原硬编码 4CAF50/9E9E9E 浅色 2.2:1）
                color = if (running) LocalExtendedColors.current.success
                else MaterialTheme.colorScheme.onSurfaceVariant,
                shape = CircleShape
            )
    )
}

/**
 * 数字输入字段：本地编辑态 + 仅当落在 [minIn, maxIn] 才提交
 * （避免 sanitize 回退与输入中问态打架）。
 */
@Composable
private fun PortField(
    modifier: Modifier,
    initialValue: Int,
    label: String,
    minIn: Int,
    maxIn: Int,
    onCommit: (Int) -> Unit
) {
    var text by rememberSaveable(initialValue) { mutableStateOf(initialValue.toString()) }
    val parsed = text.trim().toIntOrNull()
    OutlinedTextField(
        value = text,
        onValueChange = { new ->
            text = new.filter { it.isDigit() }.take(6)
            val candidate = text.toIntOrNull()
            if (candidate != null && candidate in minIn..maxIn) onCommit(candidate)
        },
        modifier = modifier,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = parsed == null || parsed !in minIn..maxIn,
        supportingText = if (parsed != null && parsed !in minIn..maxIn) {
            { Text(stringResource(R.string.mcphost_field_range, minIn, maxIn)) }
        } else {
            null
        }
    )
}

/**
 * 分类 FilterChip 组（18 分类，#206：按 7 域分节渲染 + 本地化标签 ——
 * 旧实现平铺裸枚举名 SHELL/FILE…，英文用户与非开发者完全无法理解）。
 * 存储值仍是 ToolCategory.name（兼容已存配置）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryChips(
    allowed: List<String>,
    onToggle: (String) -> Unit
) {
    Column {
        com.arox.agent.core.tools.ToolDomain.inDisplayOrder().forEach { domain ->
            val domainSelected = domain.categories.count { c ->
                allowed.any { it.equals(c.name, ignoreCase = true) }
            }
            Text(
                text = "${domain.label}（$domainSelected/${domain.categories.size}）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 1.dp)
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                domain.categories.forEach { category ->
                    val selected = allowed.any { it.equals(category.name, ignoreCase = true) }
                    FilterChip(
                        selected = selected,
                        onClick = { onToggle(category.name) },
                        label = { Text(category.label, style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }
        }
    }
}

/** 审计日志列表（固定高度内滚动）。 */
@Composable
private fun AuditLogList(entries: List<HostAuditEntry>) {
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 180.dp)
    ) {
        // #245 同款修复：审计环形缓冲（AUDIT_LOG_SIZE=100，头部淘汰）无 key 时
        // 隐式 index key 会让头部淘汰后的条目错位到相邻行。HostAuditEntry 无唯一
        // id 字段，用业务字段组合键（AggregationCenterScreen 启动事件 key 同款模式；时间戳
        // 在 stateLock 内逐条落库，同毫秒同源同方法同工具的重复实践上不可达）。
        items(
            count = entries.size,
            key = { index ->
                val e = entries[index]
                "${e.timestamp}:${e.remoteAddress}:${e.method}:${e.toolName}:${e.status}"
            }
        ) { index ->
            val entry = entries[index]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    timeFormat.format(Date(entry.timestamp)),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    entry.method ?: "-",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    entry.toolName ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "${entry.status}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (entry.status in 200..299) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.mcphost_audit_duration, entry.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 站点本地 IPv4（192.168.x / 10.x / 172.16-31.x），取不到返回 null。 */
private fun localSiteLocalAddress(): String? = runCatching {
    NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }
        ?.hostAddress
}.getOrNull()
