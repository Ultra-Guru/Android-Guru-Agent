package com.arox.agent.ui.drawer

import com.arox.agent.ui.DrawerDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 抽屉分组 / 筛选纯函数单测（UI-1）—— [groupDrawerDestinations] 与
 * [filterDrawerSections] 不依赖 Compose，直接在 JVM 上断言。
 *
 * 锁死四条语义：
 *  1. 分组表恰好覆盖 15 个抽屉目的地、无重复、「关于」不在其中（固定底部）；
 *  2. 分区归属与展示顺序固定（新增目的地必须显式登记到某个分区）；
 *  3. 筛选 = 忽略大小写的名称子串匹配，空查询不过滤，空分区隐藏，顺序不变；
 *  4. 宽屏导航栏的目的地都是分组表成员（两处入口指向同一批一级页面）。
 */
class DrawerSectionsTest {

    /** 英文标签表（与 values/strings_core.xml 的 drawer_* 条目同文）。 */
    private val enLabels: Map<DrawerDestination, String> = mapOf(
        DrawerDestination.Code to "Code",
        DrawerDestination.Templates to "Template Studio",
        DrawerDestination.Playground to "Playground",
        DrawerDestination.GlassLab to "Glass Lab",
        DrawerDestination.UbuntuEnv to "Ubuntu Env",
        DrawerDestination.Browser to "Browser",
        DrawerDestination.HubCenter to "Aggregation Center",
        DrawerDestination.Memory to "Memory",
        DrawerDestination.Usage to "Usage",
        DrawerDestination.Storage to "Storage",
        DrawerDestination.Permissions to "Permissions",
        DrawerDestination.Vault to "Vault",
        DrawerDestination.Log to "Logs",
        DrawerDestination.Diagnostics to "Diagnostics",
        DrawerDestination.Settings to "Settings"
    )

    /** 中文标签表（与 values-zh/strings_core.xml 同文）。 */
    private val zhLabels: Map<DrawerDestination, String> = mapOf(
        DrawerDestination.Code to "代码",
        DrawerDestination.Templates to "模板工坊",
        DrawerDestination.Playground to "游乐场",
        DrawerDestination.GlassLab to "玻璃实验室",
        DrawerDestination.UbuntuEnv to "Ubuntu 环境",
        DrawerDestination.Browser to "浏览器",
        DrawerDestination.HubCenter to "工具聚合中心",
        DrawerDestination.Memory to "记忆",
        DrawerDestination.Usage to "用量",
        DrawerDestination.Storage to "存储",
        DrawerDestination.Permissions to "权限",
        DrawerDestination.Vault to "保险库",
        DrawerDestination.Log to "运行日志",
        DrawerDestination.Diagnostics to "诊断",
        DrawerDestination.Settings to "设置"
    )

    private val en: (DrawerDestination) -> String = { enLabels.getValue(it) }
    private val zh: (DrawerDestination) -> String = { zhLabels.getValue(it) }

    @Test
    fun `分组表恰好覆盖 15 个目的地且无重复`() {
        val flat = groupDrawerDestinations().flatMap { it.items }
        assertEquals(15, flat.size)
        assertEquals(flat.size, flat.toSet().size)
        assertEquals(flat, ALL_DRAWER_DESTINATIONS)
        // 关于固定在抽屉底部，不参与分组
        assertFalse(flat.contains(DrawerDestination.About))
        // 四个分区的标题资源互不相同
        val headerRes = groupDrawerDestinations().map { it.section.labelRes }
        assertEquals(headerRes.size, headerRes.toSet().size)
    }

    @Test
    fun `分区归属与展示顺序固定`() {
        val groups = groupDrawerDestinations()
        assertEquals(
            listOf(
                DrawerSection.WORKBENCH,
                DrawerSection.CAPABILITIES,
                DrawerSection.DATA,
                DrawerSection.SYSTEM
            ),
            groups.map { it.section }
        )
        val bySection = groups.associate { it.section to it.items }
        assertEquals(
            listOf(
                DrawerDestination.Code,
                DrawerDestination.Templates,
                DrawerDestination.Playground,
                DrawerDestination.GlassLab
            ),
            bySection[DrawerSection.WORKBENCH]
        )
        assertEquals(
            listOf(
                DrawerDestination.UbuntuEnv,
                DrawerDestination.Browser,
                DrawerDestination.HubCenter,
                DrawerDestination.Memory
            ),
            bySection[DrawerSection.CAPABILITIES]
        )
        assertEquals(
            listOf(DrawerDestination.Usage, DrawerDestination.Storage),
            bySection[DrawerSection.DATA]
        )
        assertEquals(
            listOf(
                DrawerDestination.Permissions,
                DrawerDestination.Vault,
                DrawerDestination.Log,
                DrawerDestination.Diagnostics,
                DrawerDestination.Settings
            ),
            bySection[DrawerSection.SYSTEM]
        )
    }

    @Test
    fun `空查询与纯空白不过滤`() {
        assertEquals(groupDrawerDestinations(), filterDrawerSections("", en))
        assertEquals(groupDrawerDestinations(), filterDrawerSections("   ", en))
        // 不过滤时原样返回入参列表（零拷贝）
        val custom = listOf(DrawerSectionContent(DrawerSection.DATA, listOf(DrawerDestination.Usage)))
        assertSame(custom, filterDrawerSections("", en, custom))
    }

    @Test
    fun `按名称子串过滤且忽略大小写`() {
        assertEquals(
            listOf(DrawerDestination.GlassLab),
            filterDrawerSections("GLASS", en).flatMap { it.items }
        )
        // 中文标签同样走子串匹配
        assertEquals(
            listOf(DrawerDestination.Log),
            filterDrawerSections("日志", zh).flatMap { it.items }
        )
        // 首尾空白不参与匹配
        assertEquals(
            listOf(DrawerDestination.GlassLab),
            filterDrawerSections("  glass  ", en).flatMap { it.items }
        )
    }

    @Test
    fun `过滤后空分区隐藏且保持分区与项内顺序`() {
        val result = filterDrawerSections("s", en)
        // Browser 含 s：能力分区保留（只留命中项）；分区顺序与分组表一致
        assertEquals(
            listOf(
                DrawerSection.WORKBENCH,
                DrawerSection.CAPABILITIES,
                DrawerSection.DATA,
                DrawerSection.SYSTEM
            ),
            result.map { it.section }
        )
        assertEquals(listOf(DrawerDestination.Templates, DrawerDestination.GlassLab), result[0].items)
        assertEquals(listOf(DrawerDestination.Browser), result[1].items)
        assertEquals(listOf(DrawerDestination.Usage, DrawerDestination.Storage), result[2].items)
        assertEquals(
            listOf(
                DrawerDestination.Permissions,
                DrawerDestination.Log,
                DrawerDestination.Diagnostics,
                DrawerDestination.Settings
            ),
            result[3].items
        )
        // 只命中数据分区的关键字：其余分区整段隐藏
        val onlyData = filterDrawerSections("usage", en)
        assertEquals(listOf(DrawerSection.DATA), onlyData.map { it.section })
    }

    @Test
    fun `无命中返回空列表`() {
        assertTrue(filterDrawerSections("nothing-matches", en).isEmpty())
    }

    @Test
    fun `导航栏目的地都是分组表成员且无重复`() {
        val flat = groupDrawerDestinations().flatMap { it.items }.toSet()
        assertEquals(7, RAIL_DRAWER_DESTINATIONS.size)
        assertEquals(RAIL_DRAWER_DESTINATIONS.size, RAIL_DRAWER_DESTINATIONS.toSet().size)
        assertTrue(flat.containsAll(RAIL_DRAWER_DESTINATIONS))
    }
}
