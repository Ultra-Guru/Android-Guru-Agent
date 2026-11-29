package com.apex.agent.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * #270：语义透明度 token —— alpha 魔数的按义归档。
 *
 * 动机：`.copy(alpha = 0.12f)` 这类字面量曾散落 25+ 文件，同一语义各自
 * 抄数；浅色主题对比度要调整时无从下手（改哪一处是「对的」？）。本对象按
 * **语义** 归档 —— 每枚 token = 语义 + 数值的成对锚点。
 *
 * 归档纪律（issue #270 的边界，勿越界归并）：
 *  1. **同一语义的同一数值才归并** —— 相邻档位刻意保留字面量：0.12 与
 *     0.10 / 0.14 与 0.15 / 0.5 与 0.55 是不同的视觉档位，token 只锚
 *     主档，次档保持字面量（档位差异是设计，不是噪声）；
 *  2. **一次性的特殊值不收编** —— 动画包络参数（rememberLiveBreathAlpha
 *     各调用方的 minValue/idleValue 特化值）、玻璃材质配方参数（GlassStyle
 *     frost/glow 族、AmbientBackdrop 受光带、GlassRecipe 各档）与玻璃实验
 *     屏（GlassLab）保持字面量：它们是「材质/动画的自有数值域」，不是
 *     复用的语义档；
 *  3. 已有 `.copy(alpha = ...)` 的 API 形状不变 —— 替换只把字面量换成
 *     token 引用（`color.copy(alpha = AppAlpha.ACCENT_TINT)`）。
 */
object AppAlpha {
    // ═══ 选中/激活薄底（accent 家族弱填充）═══

    /** 选中/激活/徽标的 accent 薄底：菜单高亮、Tab 底、选中卡底、级别徽标底。 */
    const val ACCENT_TINT = 0.12f

    /** 更弱一档的 accent 薄底：展开态导航项、常驻小徽标（静默存在感）。 */
    const val ACCENT_TINT_FAINT = 0.10f

    /** 图标/胶囊族色衬底：族色 chip 底、语言色图标底、警告薄底（accent 次档）。 */
    const val ICON_TINT = 0.14f

    /** 选中态半透明容器：primaryContainer 35% 的选中卡/表面卡。 */
    const val CONTAINER_TINT = 0.35f

    // ═══ 状态色行底 ═══

    /** 状态色行底：diff 新增/删除行、错误行的 10% 状态色薄底。 */
    const val STATUS_ROW_BG = 0.10f

    // ═══ 前景弱化（内容分级）═══

    /** 较强前景：主色图标/文字的轻度弱化（比主档弱、比次级强）。 */
    const val CONTENT_STRONG = 0.75f

    /** 次级前景：装饰图标/辅助文字/行号（onSurfaceVariant 与 outline 之间）。 */
    const val CONTENT_SECONDARY = 0.6f

    // ═══ 线条/表面档 ═══

    /** 弱描边/分隔线：选中描边、分割线、块引用引导条（半透明线条元素）。 */
    const val BORDER_WEAK = 0.5f

    /** 容器弱底：surfaceVariant/primaryContainer 的 40% 柔和容器底。 */
    const val SURFACE_SOFT = 0.4f

    /** 半透明表面卡：surfaceContainerHigh 的 60% 轻量信息卡（链接行/告知条）。 */
    const val SURFACE_TINT = 0.6f

    /** 准实底表面：surface 的 85%（玻璃降级观感、实底 chip）。 */
    const val SURFACE_SOLID = 0.85f

    // ═══ 呼吸点（活体指示）═══

    /** 呼吸包络低点：live 呼吸循环的下限（0.35 与 1 之间往复）。 */
    const val PULSE_DIM = 0.35f

    /** 呼吸点静止档：收束后的常亮值（非 live 态不闪烁、仍可见）。 */
    const val PULSE_IDLE = 0.85f
}

/**
 * #270：同款模式/角色选择器胶囊的弱描边。
 *
 * 这是一个视觉职责而不是通用「0.6」数值等级：基色随 MaterialTheme 变化，
 * alpha 只弱化选择器边框。切勿把 0.6f 的 disabled 状态或动画包络套入此入口。
 */
@Composable
fun selectorOutlineColor(): Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
