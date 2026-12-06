package com.arox.agent.ui.drawer

import androidx.annotation.StringRes
import com.arox.agent.R
import com.arox.agent.ui.DrawerDestination

/**
 * 抽屉分区（UI-1）—— 15 个一级目的地按职责归组，抽屉以 M3 分区标题分段呈现。
 *
 *  - [WORKBENCH] 工作台：编码主工作面 + 模板 + 两个实验场；
 *  - [CAPABILITIES] 能力：运行环境 / 浏览器 / 工具聚合 / 记忆；
 *  - [DATA] 数据：用量与存储；
 *  - [SYSTEM] 系统：权限 / 金库 / 日志 / 诊断 / 设置。
 *
 * 「关于」不参与分组 —— 它固定在抽屉最底部（v1.4.3 起的一级独立入口）。
 */
enum class DrawerSection(@StringRes val labelRes: Int) {
    WORKBENCH(R.string.drawer_section_workbench),
    CAPABILITIES(R.string.drawer_section_capabilities),
    DATA(R.string.drawer_section_data),
    SYSTEM(R.string.drawer_section_system),
}

/** 单个分区及其目的地（列表顺序即抽屉内的展示顺序）。 */
data class DrawerSectionContent(
    val section: DrawerSection,
    val items: List<DrawerDestination>
)

/**
 * 完整分组表 —— 抽屉目的地的事实源（纯函数，每次调用返回新列表）。
 *
 * 新增 [DrawerDestination] 时必须在此登记，否则抽屉不显示（单测锁死 15 项全覆盖）。
 */
fun groupDrawerDestinations(): List<DrawerSectionContent> = listOf(
    DrawerSectionContent(
        section = DrawerSection.WORKBENCH,
        items = listOf(
            // Coding 模式：本软件的唯一核心工作流页
            DrawerDestination.Code,
            // #197 模板工坊：Agent/Coding 双层模板 + Agent 角色详细设置
            DrawerDestination.Templates,
            // 游乐场：插件化街机 —— HTML 游戏插件 + 原生《字符风暴》孪生
            DrawerDestination.Playground,
            // 玻璃实验室 —— 内部 Liquid Glass 验收页
            DrawerDestination.GlassLab
        )
    ),
    DrawerSectionContent(
        section = DrawerSection.CAPABILITIES,
        items = listOf(
            // T97：Ubuntu 开发环境安装页（rootfs 生命周期 + 版本自选依赖）
            DrawerDestination.UbuntuEnv,
            // 浏览器大功能（v1.5.0 内置化）：市场后的高频工作流入口
            DrawerDestination.Browser,
            // 工具聚合中心（原「市场」顶层整体退役）
            DrawerDestination.HubCenter,
            DrawerDestination.Memory
        )
    ),
    DrawerSectionContent(
        section = DrawerSection.DATA,
        items = listOf(
            // v1.4.4 #6：用量仪表盘（数据洞察）
            DrawerDestination.Usage,
            // 存储与数据管理（附件/rootfs 占用/会话历史导出清空）
            DrawerDestination.Storage
        )
    ),
    DrawerSectionContent(
        section = DrawerSection.SYSTEM,
        items = listOf(
            DrawerDestination.Permissions,
            // #167 加密剪切板金库：与权限页相邻（同为安全入口）
            DrawerDestination.Vault,
            DrawerDestination.Log,
            // v1.4.4 #7：诊断中心（日志/崩溃/设备信息，与日志页相邻）
            DrawerDestination.Diagnostics,
            DrawerDestination.Settings
        )
    )
)

/** 抽屉分组表内的全部目的地（按展示顺序平铺，不含固定底部的「关于」）。 */
val ALL_DRAWER_DESTINATIONS: List<DrawerDestination> =
    groupDrawerDestinations().flatMap { it.items }

/**
 * 宽屏导航栏（Navigation Rail）常驻的高频目的地；顺序即展示顺序。
 * 全部必须是分组表成员（单测锁死），点击走与抽屉完全相同的导航回调。
 */
val RAIL_DRAWER_DESTINATIONS: List<DrawerDestination> = listOf(
    DrawerDestination.Code,
    DrawerDestination.Templates,
    DrawerDestination.UbuntuEnv,
    DrawerDestination.Browser,
    DrawerDestination.HubCenter,
    DrawerDestination.Memory,
    DrawerDestination.Settings
)

/** 自适应阈值：窗口宽度 ≥ 840dp（M3 expanded 尺寸档）时常驻导航栏。 */
const val RAIL_MIN_WIDTH_DP: Int = 840

/**
 * 按名称筛选抽屉目的地（纯函数，无 Compose 依赖，JVM 可测）。
 *
 * 规则：
 *  - 输入 trim 后为空 = 不过滤，原样返回 [sections]；
 *  - 名称包含关键字即命中（忽略大小写的子串匹配）；
 *  - 命中项为空的分区整段隐藏，分区顺序与项内顺序保持不变。
 *
 * @param query 搜索框原始输入
 * @param labelOf 目的地当前语言显示名的解析器（UI 层用 resources 解析，单测用假表）
 * @param sections 被筛选的分组表，缺省为完整分组
 * @return 仅含命中项的分组列表；全部未命中时为空列表
 */
fun filterDrawerSections(
    query: String,
    labelOf: (DrawerDestination) -> String,
    sections: List<DrawerSectionContent> = groupDrawerDestinations()
): List<DrawerSectionContent> {
    val keyword = query.trim()
    if (keyword.isEmpty()) return sections
    return sections.mapNotNull { group ->
        val hits = group.items.filter { dest -> labelOf(dest).contains(keyword, ignoreCase = true) }
        if (hits.isEmpty()) null else DrawerSectionContent(section = group.section, items = hits)
    }
}
