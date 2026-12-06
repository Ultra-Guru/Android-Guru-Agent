package com.arox.agent.ui.drawer

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.arox.agent.BuildConfig
import com.arox.agent.R
import com.arox.agent.ui.AppStatusViewModel
import com.arox.agent.ui.DrawerDestination
import com.arox.agent.ui.component.m3.DrawerBadge
import com.arox.agent.ui.component.m3.SectionHeader
import com.arox.agent.ui.component.m3.StatusChip
import com.arox.agent.ui.component.m3.StatusTone
import com.arox.agent.ui.theme.LocalExtendedColors
import com.arox.agent.update.UpdateCenter
import kotlinx.coroutines.flow.distinctUntilChanged

// LazyColumn 的 item key / contentType：分区稳定复用组合，筛选时列表项不串位
private const val KEY_HEADER = "drawer_header"
private const val KEY_SEARCH = "drawer_search"
private const val KEY_EMPTY = "drawer_empty"
private const val KEY_SECTION = "drawer_section_"
private const val KEY_TAIL = "drawer_tail"
private const val TYPE_STATIC = "static"
private const val TYPE_ITEM = "destination"

/**
 * ApexDrawerContent —— Material 3 导航抽屉（UI-1 重建）
 *
 * 原状：15 个目的地平铺为单列自定义 GlassNavigationItem，无分区 / 无徽标 / 无筛选，
 * 观感单调；液态玻璃风格下每项一层 backdrop 采样，关闭态仍常驻组合树。
 *
 * 现状（全部 M3 标准件，MINIMAL 与 LIQUID_GLASS 两种风格同一套代码）：
 *  - 目的地统一 [NavigationDrawerItem]（选中态 / 语义由组件承载，修复审查 UI-013），
 *    按 [DrawerSection] 分四区：工作台 / 能力 / 数据 / 系统；分区标题吸顶；
 *  - 头部 ElevatedCard：品牌行（图标 + 应用名 + 版本号）+ 实时状态行
 *    （在线态 StatusChip / GitHub 态 AssistChip，点击进设置页的 GitHub 分区）；
 *  - 筛选框按目的地名称做子串过滤（纯函数 [filterDrawerSections]，JVM 可测）；
 *  - 「关于」固定底部（有新版时带徽标），其下是 GitHub 连接状态 ListItem；
 *  - 列表区 weight(1f) 独立滚动：横屏矮屏下固定底座不会挤没导航项（审查 UI-024）。
 *
 * 订阅纪律（审查 UI-043）：只收集三个低频 StateFlow —— GitHub 连接态 / 网络在线态 /
 * 更新横幅可见性；不触碰任何流式 token 通道。玻璃氛围背景与逐项采样整体移除。
 *
 * @param drawerState 可空的抽屉状态：用于在抽屉收起时清空筛选并释放搜索框焦点
 *   （抽屉内容常驻组合树，不清会残留上次筛选）；传 null 则不做收尾
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ApexDrawerContent(
    currentDestination: DrawerDestination,
    onDestinationSelected: (DrawerDestination) -> Unit,
    drawerState: DrawerState? = null
) {
    val appVm: AppStatusViewModel = hiltViewModel()
    val githubState by appVm.githubTokenManager.connectionState.collectAsStateWithLifecycle()
    val isOnline by appVm.networkMonitor.isOnline.collectAsStateWithLifecycle()
    val updateAvailable by UpdateCenter.bannerVisible.collectAsStateWithLifecycle()

    var query by rememberSaveable { mutableStateOf("") }
    val focusManager = LocalFocusManager.current

    // 抽屉目标态变 Closed（任一收起路径：选中条目 / scrim / 返回键）即清筛选 + 清焦点：
    // 否则键盘随抽屉关闭后仍悬空，下次打开也停留在上次的筛选结果
    if (drawerState != null) {
        LaunchedEffect(drawerState) {
            snapshotFlow { drawerState.targetValue }
                .distinctUntilChanged()
                .collect { target ->
                    if (target == DrawerValue.Closed) {
                        query = ""
                        focusManager.clearFocus(force = true)
                    }
                }
        }
    }

    // 目的地显示名一次性解析（随 Context / 语言变化重算），筛选纯函数只吃字符串
    val context = LocalContext.current
    val labelOf = remember(context) {
        val labels = ALL_DRAWER_DESTINATIONS.associate { dest -> dest to context.getString(dest.labelRes) }
        val resolver: (DrawerDestination) -> String = { dest -> labels.getValue(dest) }
        resolver
    }
    val sections = remember(query, labelOf) { filterDrawerSections(query, labelOf) }

    val containerColor = MaterialTheme.colorScheme.surfaceContainerLow

    ModalDrawerSheet(
        modifier = Modifier.width(288.dp),
        drawerContainerColor = containerColor,
        // 搜索框聚焦弹出键盘时底部固定区随之抬升（与 ApexRoot Scaffold 同 insets 口径）
        windowInsets = WindowInsets.systemBars.union(WindowInsets.ime)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ═══ 可滚动区（weight(1f)）：头部 + 筛选 + 分区导航 ═══
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                item(key = KEY_HEADER, contentType = TYPE_STATIC) {
                    DrawerHeader(
                        isOnline = isOnline,
                        githubConnected = githubState.isConnected,
                        githubUsername = githubState.username,
                        onOpenGithubSettings = { onDestinationSelected(DrawerDestination.Settings) }
                    )
                }
                item(key = KEY_SEARCH, contentType = TYPE_STATIC) {
                    DrawerSearchField(query = query, onQueryChange = { query = it })
                }
                if (sections.isEmpty()) {
                    item(key = KEY_EMPTY, contentType = TYPE_STATIC) { DrawerSearchEmpty() }
                }
                sections.forEach { group ->
                    stickyHeader(key = KEY_SECTION + group.section.name, contentType = TYPE_STATIC) {
                        // 吸顶时需要不透明底遮挡下方滚过的条目
                        Surface(modifier = Modifier.fillMaxWidth(), color = containerColor) {
                            SectionHeader(
                                text = stringResource(group.section.labelRes),
                                modifier = Modifier.padding(start = 28.dp, end = 16.dp, top = 12.dp, bottom = 6.dp)
                            )
                        }
                    }
                    items(
                        items = group.items,
                        key = { dest -> dest.route },
                        contentType = { TYPE_ITEM }
                    ) { dest ->
                        DrawerDestinationItem(
                            destination = dest,
                            selected = currentDestination == dest,
                            onClick = { onDestinationSelected(dest) }
                        )
                    }
                }
                item(key = KEY_TAIL, contentType = TYPE_STATIC) {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }

            // ═══ 固定底座：关于（最下方一级入口，v1.4.3）+ GitHub 连接状态 ═══
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            val aboutBadge: (@Composable () -> Unit)? = if (updateAvailable) {
                { DrawerBadge(text = stringResource(R.string.drawer_badge_update)) }
            } else {
                null
            }
            NavigationDrawerItem(
                label = { Text(text = stringResource(DrawerDestination.About.labelRes)) },
                selected = currentDestination == DrawerDestination.About,
                onClick = { onDestinationSelected(DrawerDestination.About) },
                icon = { Icon(imageVector = DrawerDestination.About.icon, contentDescription = null) },
                badge = aboutBadge,
                modifier = Modifier.padding(horizontal = 12.dp)
            )
            GithubStatusFooter(connected = githubState.isConnected, username = githubState.username)
        }
    }
}

/** 单个目的地的 M3 抽屉项：选中态 / 点击涟漪 / 无障碍 selected 语义均由组件承载。 */
@Composable
private fun DrawerDestinationItem(
    destination: DrawerDestination,
    selected: Boolean,
    onClick: () -> Unit
) {
    NavigationDrawerItem(
        label = { Text(text = stringResource(destination.labelRes)) },
        selected = selected,
        onClick = onClick,
        icon = { Icon(imageVector = destination.icon, contentDescription = null) },
        modifier = Modifier.padding(horizontal = 12.dp)
    )
}

/**
 * 品牌头部：图标 + 应用名 + 版本号，其下一行实时状态标签。
 *
 * @param onOpenGithubSettings GitHub 标签的点击去向（设置页 GitHub 分区回显连接态与默认仓库；
 *   真实令牌录入在 Coding 屏，避免双份连接 UI）
 */
@Composable
private fun DrawerHeader(
    isOnline: Boolean,
    githubConnected: Boolean,
    githubUsername: String?,
    onOpenGithubSettings: () -> Unit
) {
    val githubLabel = when {
        githubConnected && !githubUsername.isNullOrBlank() ->
            stringResource(R.string.drawer_github_connected_user, githubUsername)
        githubConnected -> stringResource(R.string.drawer_github_connected)
        else -> stringResource(R.string.drawer_github_not_connected)
    }
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 12.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    modifier = Modifier.size(40.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.SmartToy,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = stringResource(R.string.drawer_tagline),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                VersionBadge(version = BuildConfig.VERSION_NAME)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatusChip(
                    label = stringResource(if (isOnline) R.string.drawer_status_online else R.string.drawer_status_offline),
                    icon = if (isOnline) Icons.Outlined.Wifi else Icons.Outlined.WifiOff,
                    tone = if (isOnline) StatusTone.SUCCESS else StatusTone.WARNING
                )
                AssistChip(
                    onClick = onOpenGithubSettings,
                    // 占满剩余宽度但不强制拉伸：用户名过长时在标签内单行截断
                    modifier = Modifier.weight(1f, fill = false),
                    label = {
                        Text(
                            text = githubLabel,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_github_mark),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
            }
        }
    }
}

/** 版本号胶囊（v 前缀为通用记号，不进字符串资源）。 */
@Composable
private fun VersionBadge(version: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.secondaryContainer
    ) {
        Text(
            text = "v$version",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

/** 目的地筛选框：单行紧凑输入，有内容时显示清除钮。 */
@Composable
private fun DrawerSearchField(
    query: String,
    onQueryChange: (String) -> Unit
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        placeholder = {
            Text(text = stringResource(R.string.drawer_search_hint), style = MaterialTheme.typography.bodyMedium)
        },
        leadingIcon = {
            Icon(imageVector = Icons.Outlined.Search, contentDescription = null)
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.drawer_search_clear),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        },
        textStyle = MaterialTheme.typography.bodyMedium,
        singleLine = true,
        shape = RoundedCornerShape(12.dp)
    )
}

/** 筛选无命中时的空态提示。 */
@Composable
private fun DrawerSearchEmpty() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Outlined.SearchOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.drawer_search_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * 底部 GitHub 连接状态行（M3 ListItem）：图标角标 = 连接态色点，
 * 标题 = 用户名或连接态文案，副文案在已登录时补充「GitHub 已连接」。
 */
@Composable
private fun GithubStatusFooter(
    connected: Boolean,
    username: String?
) {
    val extended = LocalExtendedColors.current
    // 条件内联写法：isNullOrBlank 的契约只对同一表达式内的实参做智能转换
    val headline = when {
        connected && !username.isNullOrBlank() -> "@$username"
        connected -> stringResource(R.string.drawer_github_connected)
        else -> stringResource(R.string.drawer_github_not_connected)
    }
    val supporting: (@Composable () -> Unit)? =
        if (connected && !username.isNullOrBlank()) {
            { Text(text = stringResource(R.string.drawer_github_connected), style = MaterialTheme.typography.bodySmall) }
        } else {
            null
        }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        ListItem(
            headlineContent = { Text(text = headline, style = MaterialTheme.typography.bodyMedium) },
            supportingContent = supporting,
            leadingContent = {
                BadgedBox(
                    badge = {
                        // 连接点收编扩展色板（UI-016）：已连接用 success，未连接用中性描边色
                        Badge(
                            containerColor = if (connected) extended.success
                            else MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_github_mark),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (connected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )
    }
}
