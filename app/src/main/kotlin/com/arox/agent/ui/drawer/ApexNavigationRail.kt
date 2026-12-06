package com.arox.agent.ui.drawer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.arox.agent.R
import com.arox.agent.ui.DrawerDestination

/**
 * 宽屏常驻导航栏（UI-1）—— 窗口宽度 ≥ 840dp 时由 ApexRoot 放在内容区左侧。
 *
 *  - 顶部汉堡钮仍打开完整模态抽屉：导航栏只放 [RAIL_DRAWER_DESTINATIONS] 的
 *    高频入口，全量目的地（含关于 / 诊断等）继续走抽屉；
 *  - 条目为 M3 [NavigationRailItem]，选中态与抽屉同源（[currentDestination]）；
 *    当前目的地不在导航栏内时全部不选中，属 M3 允许的状态；
 *  - 点击与抽屉共用同一个 [onDestinationSelected] 回调（顶层替换语义 + 收输入法
 *    + 收抽屉），导航语义零变化；
 *  - 条目区整体可纵向滚动：横屏矮窗（宽度达标但高度不足）下不至于裁掉末项。
 *
 * @param onOpenDrawer 汉堡钮点击：打开模态抽屉（由宿主提供 scope 与收键盘纪律）
 */
@Composable
fun ApexNavigationRail(
    currentDestination: DrawerDestination,
    onDestinationSelected: (DrawerDestination) -> Unit,
    onOpenDrawer: () -> Unit,
    modifier: Modifier = Modifier
) {
    NavigationRail(
        modifier = modifier,
        header = {
            IconButton(onClick = onOpenDrawer) {
                Icon(
                    imageVector = Icons.Default.Menu,
                    contentDescription = stringResource(R.string.drawer_open_nav)
                )
            }
        }
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            RAIL_DRAWER_DESTINATIONS.forEach { dest ->
                NavigationRailItem(
                    icon = { Icon(imageVector = dest.icon, contentDescription = null) },
                    label = { Text(text = stringResource(dest.labelRes)) },
                    selected = currentDestination == dest,
                    onClick = { onDestinationSelected(dest) }
                )
            }
        }
    }
}
