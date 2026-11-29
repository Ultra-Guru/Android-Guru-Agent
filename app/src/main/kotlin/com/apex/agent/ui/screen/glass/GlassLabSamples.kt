package com.apex.agent.ui.screen.glass

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.apex.agent.R
import com.apex.agent.ui.glass.GlassRecipe
import com.apex.agent.ui.glass.GlassRecipeBook
import com.apex.agent.ui.glass.GlassShapes
import com.apex.agent.ui.glass.glassClickable
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens

/**
 * ═══════════════════════════════════════════════════════════════
 *  玻璃实验室 · 样品陈列馆（Sample Gallery）—— 液态玻璃材质标本
 * ═══════════════════════════════════════════════════════════════
 *
 * 定位：玻璃实验室的「样品陈列」层，与 [GlassLabSections] 的共享小节并列
 * —— **只存在于玻璃实验室（开发验收页），不进入任何用户流程**。正式 UI 的
 * 玻璃体系（ui/glass 三件套）一行不动，样品均为独立配方，验收满意后再提炼。
 *
 * （#269 例外：本文件的 Color.White/Black 直用是材质标本的固定配方参数 ——
 * 玻璃高光/深色标本本体等，实验室刻意不接主题语义槽，验收后再提炼。）
 *
 * 陈列内容（每件样品 = 标本卡：可交互玻璃样品 + 等宽参数标签）：
 *  - 标本 01 材质配方：水晶清透/磨砂乳白/主色浸染/深空墨黑/薄雾轻纱/双层夹胶；
 *  - 标本 02 边缘光变：同一 Frosted 基材 × 无边缘/亮线/渐变描边/外发光；
 *  - 标本 03 反射条纹 / 04 按压形变 / 05 采样真伪对照（详见各小节注释）。
 *
 * 技术约定（kyant0/backdrop 时代）：材质层直接 drawBackdrop(backdrop) 消费
 * LayerBackdrop（GPU RenderEffect blur + AGSL lens 轻折射，用法与 GlassSurface
 * 同源）；layerBackdrop 源只挂在「样品抽屉」容器上，玻璃样品永远是它的
 * 同层兄弟节点。kyant0 的采样基于 GraphicsLayer 单层录制 —— 一个
 * LayerBackdrop 只承载一个源区域（旧引擎多区共享同一 state、按窗口重叠
 * 挑选的语义不存在，跨区共用会让末位录制源污染全部玻璃片），故配方抽屉
 * 与真伪对照区各自持有独立 LayerBackdrop；全部样品只用静态绘制或单次
 * 触发动画，零循环动画（实验室光斑除外）；夜间/白天各自强制主题。
 */

// ═══ 陈列尺寸常量 ═══

private val ShelfHeight = 272.dp          // 配方抽屉：两行标本卡 + 内边距
private val SpecChipHeight = 54.dp        // 单片标本玻璃（载玻片比例）
private val LaminatedBoxHeight = 52.dp    // 双层夹胶错位容器
private val CompareZoneHeight = 192.dp    // 采样真伪对照区
private val CompareChipHeight = 96.dp     // 真伪对照样品高度
private val MilkWhite = Color(0xFFF4EFE6) // 乳白配方基色（磨砂乳白/真伪对照共用）

/** 标本参数标签的等宽小字（实验室标签风格） */
private val SpecimenTagMono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 9.sp, lineHeight = 11.sp)

// ═══════════════════════════════════════════════════════════════
//  样品数据类型
// ═══════════════════════════════════════════════════════════════

/** 玻璃边缘处理 —— 边缘研究 + 各配方共用。 */
private sealed interface EdgeStyle {
    /** 无边缘：轮廓只靠材质与背景的明度差 */
    data object None : EdgeStyle

    /** 均匀亮线：最经典的 1dp 玻璃边 */
    data class Hairline(val color: Color, val width: Dp = 1.dp) : EdgeStyle

    /** 渐变描边：上亮下暗 —— 顶光下的玻璃断面 */
    data class Gradient(val top: Color, val bottom: Color, val width: Dp = 1.5.dp) : EdgeStyle

    /** 外发光：外层 halo（借彩色阴影）+ 内缘亮线 */
    data class Glow(val color: Color, val width: Dp = 1.dp) : EdgeStyle
}

/** 15° 倾斜反射条纹参数。 */
private data class StreakStyle(val degrees: Float = 15f, val color: Color)

/**
 * 单件玻璃样品的完整配方（Gate-0 P-1 同源改造）：
 *
 * **数值骨架一律来自 [recipe]（[GlassRecipeBook] 派生 + 显式 copy 偏移）**
 * —— blur / 强度 / 圆角等几何参数不再标本自带常量，标本参数标签
 * （paramLines）也从 recipe 读取（单一排版出口）。tint 颜色 / 边缘样式 /
 * 条纹等**视觉装饰**仍是标本专属（旧引擎配方参数 noise / background /
 * fallback 保留为标签对照，不参与渲染）。state 传 null（或 API < 31）即
 * Frosted 档（诚实降级为主题色薄霜），传 Backdrop（LayerBackdrop 采样源）
 * 即 Backdrop 档（GPU blur + 轻折射实时采样）。
 */
private data class GlassSpec(
    val recipe: GlassRecipe,
    @StringRes val nameRes: Int = 0,  // 标本名资源（#775 i18n 模式 a）；0 = 无标签（非陈列标本不解析）
    val code: String = "",
    val tint: Color,
    val tintTop: Color = Color.Unspecified,     // Frosted 顶部提亮；缺省由 tint 派生
    val background: Color = Color.Unspecified,  // 旧引擎背景兜底参数（kyant0 不消费，仅配方对照）
    val fallback: Color = Color.Unspecified,    // 旧引擎低 API scrim 参数（kyant0 不消费，仅配方对照）
    val noise: Float = 0.05f,
    val edge: EdgeStyle = EdgeStyle.None,
    val sheen: Float = 0f,                      // 顶部内高光强度 0..1
    val streak: StreakStyle? = null,
    val laminated: Boolean = false              // 双层夹胶：由 LaminatedUnit 渲染
) {
    /** 模糊半径：从配方骨架读（P-1 —— 标本不再自带 blur 常量）。 */
    val blur: Dp get() = recipe.blurRadiusDp.dp
}

// ═══════════════════════════════════════════════════════════════
//  小节入口 —— GlassLabContent 两个模式各挂载一份
// ═══════════════════════════════════════════════════════════════

/** 样品陈列馆主体：全部样品跟随当前强制主题（夜间暗底发光 / 白天粉彩）。
 *  各采样区（配方抽屉 / 真伪对照）自建独立 LayerBackdrop —— 一源一层。 */
@Composable
internal fun SamplesSection(mode: GlassLabMode) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeader(
            title = stringResource(R.string.glasslab_samples_title),
            hint = stringResource(R.string.glasslab_samples_hint)
        )
        RecipeShelf(mode = mode)
        EdgeStudySection(mode = mode)
        StreakStudySection(mode = mode)
        PressMorphSection(mode = mode)
        LiveVsStaticSection(mode = mode)
    }
}

/** 子研究标题 —— 比小节标题低一级（等宽中字 + 次级提示）。 */
@Composable
private fun StudyHeader(title: String, hint: String) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
            text = title, style = MaterialTheme.typography.labelLarge,
            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold
        )
        Text(
            text = hint, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ═══════════════════════════════════════════════════════════════
//  标本 01 · 材质配方抽屉 —— 六种配方实时采样陈列
// ═══════════════════════════════════════════════════════════════

/**
 * 配方标本抽屉：底衬为本抽屉专属采样源（独立 LayerBackdrop —— kyant0 一源
 * 一层，跨区共用会让末位录制源污染全部玻璃片），六种配方的玻璃片作为同层
 * 兄弟节点悬浮其上，逐片实时采样，可按压感受材质。
 */
@Composable
private fun RecipeShelf(mode: GlassLabMode) {
    val scheme = MaterialTheme.colorScheme
    val specs = recipeSpecs(night = mode == GlassLabMode.NIGHT, scheme = scheme)
    // 本抽屉专属采样源：底衬内容录制进 GraphicsLayer，玻璃标本悬浮其上消费
    val shelfBackdrop = rememberLayerBackdrop()

    StudyHeader(
        title = stringResource(R.string.glasslab_specimen_01_title),
        hint = stringResource(R.string.glasslab_specimen_01_hint)
    )
    Box(
        modifier = Modifier
            .fillMaxWidth().height(ShelfHeight)
            .clip(GlassShapes.card)
            .border(width = 1.dp, color = scheme.outlineVariant.copy(alpha = 0.5f), shape = GlassShapes.card)
    ) {
        // 采样源（layerBackdrop）：标本抽屉底衬录制进 GraphicsLayer
        // （静态 Canvas，尺寸/主题变化才重绘）
        Box(modifier = Modifier.fillMaxSize().layerBackdrop(shelfBackdrop)) {
            SpecimenLinerCanvas(modifier = Modifier.fillMaxSize(), mode = mode, dense = false)
        }
        // 标本陈列层：源的同层兄弟节点（悬浮其上），逐片实时采样。
        //
        // ═══ P0 崩溃修复（2026-10-07 诊断包 crash-1791356343034）════════════
        // 旧实现是 FlowRow + `Modifier.weight(1f)` item：加权 item 走
        // FlowLayout 的 **intrinsic 测量路径**（measureAndCache →
        // mainAxisMin(Constraints.Infinity)），无界宽度经 Column→Column
        // 逐层传给子树里的 Text —— Compose 1.7.6 的 EmptyMeasurePolicy
        // 默认 intrinsic 实现最终以 layout(2147483647, 2147483647) 收场，
        // 抛 "Size(2147483647 x 2147483647) is out of range" 直接崩主线程。
        // 改为「Column + 每行 Row(RowScope.weight)」：常规测量纯算术分宽，
        // 不触发任何 intrinsic 查询；视觉等价（等宽三分 + 12/10dp 间距）。
        Column(
            modifier = Modifier.fillMaxSize().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            specs.chunked(3).forEach { rowSpecs ->
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    rowSpecs.forEach { spec ->
                        if (spec.laminated) LaminatedUnit(state = shelfBackdrop, mode = mode, modifier = Modifier.weight(1f))
                        else SpecimenUnit(spec = spec, state = shelfBackdrop, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** 六种配方 —— 骨架自 GlassRecipeBook 派生（P-1 同源：基档 + 显式偏移），
 * 颜色组合期从当前主题解析，夜间/白天各自调参。 */
private fun recipeSpecs(night: Boolean, scheme: ColorScheme): List<GlassSpec> {
    val bg = scheme.background
    val scrim = scheme.surfaceContainerHigh
    return listOf(
        // 1. 水晶清透：低 tint 高透明 + 1dp 亮边 + 微弱内高光（骨架：Subtle）
        GlassSpec(
            recipe = GlassRecipeBook.Subtle.copy(
                id = "lab-crystal",
                tintAlpha = if (night) 0.08f else 0.12f,
                edgeAlpha = if (night) 0.45f else 0.28f
            ),
            nameRes = R.string.glasslab_recipe_crystal, code = "CRYSTAL", noise = 0.03f, sheen = 0.10f,
            tint = Color.White.copy(alpha = if (night) 0.08f else 0.12f),
            background = bg, fallback = scrim.copy(alpha = 0.30f),
            edge = edgeHairline(night, scheme, 0.45f, 0.28f)
        ),
        // 2. 磨砂乳白：高模糊 + 乳白 tint + 柔边（骨架：Card，blur 偏移 26）
        GlassSpec(
            recipe = GlassRecipeBook.Card.copy(
                id = "lab-frosted-milk",
                blurRadiusDp = 26f,
                tintAlpha = if (night) 0.34f else 0.58f,
                cornerDp = 14f
            ),
            nameRes = R.string.glasslab_recipe_frosted_milk, code = "FROSTED_MILK", noise = 0.12f, sheen = 0.14f,
            tint = MilkWhite.copy(alpha = if (night) 0.34f else 0.58f),
            background = bg, fallback = scrim.copy(alpha = 0.62f),
            edge = EdgeStyle.Gradient(
                top = if (night) Color.White.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.50f),
                bottom = if (night) MilkWhite.copy(alpha = 0.06f) else scheme.onSurface.copy(alpha = 0.10f)
            )
        ),
        // 3. 主色浸染：primary 低比例浸染 —— 白天低饱和粉彩，夜间主色浸染（骨架：Card）
        GlassSpec(
            recipe = GlassRecipeBook.Card.copy(
                id = "lab-tinted",
                tintAlpha = if (night) 0.24f else 0.15f
            ),
            nameRes = R.string.glasslab_recipe_tinted, code = "TINTED", noise = 0.08f, sheen = 0.08f,
            tint = scheme.primary.copy(alpha = if (night) 0.24f else 0.15f),
            background = bg, fallback = scrim.copy(alpha = 0.45f),
            edge = EdgeStyle.Hairline(color = scheme.primary.copy(alpha = if (night) 0.35f else 0.30f))
        ),
        // 4. 深空墨黑：夜间专属 —— 近黑 tint + 顶缘高光（骨架：Strong，blur 偏移 20）
        GlassSpec(
            recipe = GlassRecipeBook.Strong.copy(
                id = "lab-obsidian",
                blurRadiusDp = 20f,
                tintAlpha = if (night) 0.78f else 0.55f
            ),
            nameRes = R.string.glasslab_recipe_obsidian, code = "OBSIDIAN", noise = 0.05f, sheen = 0.18f,
            tint = if (night) Color(0xFF05070D).copy(alpha = 0.78f) else Color(0xFF232A38).copy(alpha = 0.55f),
            background = bg, fallback = scrim.copy(alpha = 0.80f),
            edge = EdgeStyle.Gradient(top = Color.White.copy(alpha = 0.55f), bottom = Color.White.copy(alpha = 0.08f))
        ),
        // 5. 薄雾轻纱：极低模糊 + 极淡 tint —— 「克制」的极限样本（骨架：Subtle，blur 偏移 3）
        GlassSpec(
            recipe = GlassRecipeBook.Subtle.copy(
                id = "lab-veil",
                blurRadiusDp = 3f,
                tintAlpha = if (night) 0.05f else 0.09f,
                edgeAlpha = if (night) 0.12f else 0.10f
            ),
            nameRes = R.string.glasslab_recipe_veil, code = "VEIL", noise = 0.02f, sheen = 0.04f,
            tint = Color.White.copy(alpha = if (night) 0.05f else 0.09f),
            background = bg, fallback = scrim.copy(alpha = 0.20f),
            edge = edgeHairline(night, scheme, 0.12f, 0.10f)
        ),
        // 6. 双层夹胶：两片错位叠放（骨架：Card，blur 偏移 18；LaminatedUnit 专属渲染）
        GlassSpec(
            recipe = GlassRecipeBook.Card.copy(
                id = "lab-laminated",
                blurRadiusDp = 18f,
                tintAlpha = if (night) 0.16f else 0.20f
            ),
            nameRes = R.string.glasslab_recipe_laminated, code = "LAMINATED", laminated = true,
            tint = Color.White.copy(alpha = if (night) 0.16f else 0.20f),
            background = bg, fallback = scrim.copy(alpha = 0.40f)
        )
    )
}

/** 常用边缘：夜间白亮线 / 白天冷灰亮线（透明度分档，由调用方定）。 */
private fun edgeHairline(night: Boolean, scheme: ColorScheme, nightAlpha: Float, dayAlpha: Float): EdgeStyle {
    val c = if (night) Color.White.copy(alpha = nightAlpha) else scheme.onSurface.copy(alpha = dayAlpha)
    return EdgeStyle.Hairline(color = c)
}

/** 单件标本卡：玻璃片 + 悬挂式参数标签（实验室标本卡样式）。标本名经
 * stringResource 于展示点解析（#775 i18n 模式 a）。 */
@Composable
private fun SpecimenUnit(spec: GlassSpec, state: Backdrop, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        SpecimenGlass(
            spec = spec, state = state,
            modifier = Modifier.fillMaxWidth().height(SpecChipHeight)
        ) { SpecimenCodeLabel(code = spec.code) }
        SpecimenTag(name = stringResource(spec.nameRes), lines = spec.paramLines())
    }
}

/** 双层夹胶标本：后片（左上）+ 前片（右下）错位叠放，展示深度层次。 */
@Composable
private fun LaminatedUnit(state: Backdrop, mode: GlassLabMode, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val night = mode == GlassLabMode.NIGHT
    // 后片：轻模糊薄玻璃（骨架：Navigation）；前片：重模糊厚玻璃（骨架：Card）—— 错位叠出前后景深
    val backSpec = GlassSpec(
        recipe = GlassRecipeBook.Navigation.copy(
            id = "lab-lam-back", blurRadiusDp = 10f, tintAlpha = 0.10f, cornerDp = 10f
        ),
        nameRes = 0, code = "L1", noise = 0.03f, tint = Color.White.copy(alpha = 0.10f),
        background = scheme.background, fallback = scheme.surfaceContainerHigh.copy(alpha = 0.35f),
        edge = EdgeStyle.Hairline(color = Color.White.copy(alpha = 0.22f))
    )
    val frontSpec = GlassSpec(
        recipe = GlassRecipeBook.Card.copy(
            id = "lab-lam-front", blurRadiusDp = 18f,
            tintAlpha = if (night) 0.16f else 0.20f, cornerDp = 10f
        ),
        nameRes = 0, code = "L2", noise = 0.08f, sheen = 0.12f,
        tint = Color.White.copy(alpha = if (night) 0.16f else 0.20f),
        background = scheme.background, fallback = scheme.surfaceContainerHigh.copy(alpha = 0.45f),
        edge = EdgeStyle.Gradient(top = Color.White.copy(alpha = 0.30f), bottom = Color.White.copy(alpha = 0.08f))
    )
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(modifier = Modifier.fillMaxWidth().height(LaminatedBoxHeight)) {
            SpecimenGlass(
                spec = backSpec, state = state, cornerRadius = 10.dp,
                modifier = Modifier.align(Alignment.TopStart).fillMaxWidth(0.80f).height(40.dp)
            ) { SpecimenCodeLabel(code = "L1") }
            SpecimenGlass(
                spec = frontSpec, state = state, cornerRadius = 10.dp,
                modifier = Modifier.align(Alignment.BottomEnd).fillMaxWidth(0.80f).height(40.dp)
            ) { SpecimenCodeLabel(code = "L2") }
        }
        SpecimenTag(
            name = stringResource(R.string.glasslab_recipe_laminated),
            lines = listOf("L1 b=10 α0.10", "L2 b=18 α0.16", stringResource(R.string.glasslab_laminated_depth_note))
        )
    }
}

/** 玻璃片内的等宽代号小字（内容画在材质之上，保持清晰）。 */
@Composable
private fun SpecimenCodeLabel(code: String) {
    Text(
        text = code, style = SpecimenTagMono, fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
    )
}

/** 悬挂式标本标签：近似不透明底板，保证在花底衬上依旧可读。 */
@Composable
private fun SpecimenTag(name: String, lines: List<String>) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth().clip(RoundedCornerShape(6.dp))
            .background(scheme.surfaceContainer.copy(alpha = 0.92f))
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp)
    ) {
        Text(
            text = name, style = MaterialTheme.typography.labelSmall.copy(lineHeight = 13.sp),
            fontWeight = FontWeight.Medium, color = scheme.onSurface
        )
        lines.forEach { line ->
            Text(text = line, style = SpecimenTagMono, color = scheme.onSurfaceVariant)
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  标本 02 · 边缘光变研究 —— 同一基材 × 四种边缘
// ═══════════════════════════════════════════════════════════════

/**
 * 边缘研究：四片完全相同的 Frosted 基材，只换边缘处理 —— 验证玻璃
 * 「厚度感」主要来自边缘受光，而非模糊本身。
 */
@Composable
private fun EdgeStudySection(mode: GlassLabMode) {
    val scheme = MaterialTheme.colorScheme
    val night = mode == GlassLabMode.NIGHT
    StudyHeader(
        title = stringResource(R.string.glasslab_specimen_02_title),
        hint = stringResource(R.string.glasslab_specimen_02_hint)
    )
    // 控制变量：四片共用同一基材配方（骨架：Card）
    val frost = GlassSpec(
        recipe = GlassRecipeBook.Card.copy(
            id = "lab-edge-study",
            tintAlpha = if (night) 0.55f else 0.78f
        ),
        nameRes = 0, noise = 0.08f, sheen = 0.08f,
        tint = if (night) scheme.surfaceContainerHigh.copy(alpha = 0.55f)
        else scheme.surfaceVariant.copy(alpha = 0.78f),
        tintTop = if (night) scheme.surfaceContainerHighest.copy(alpha = 0.38f) else Color.White.copy(alpha = 0.50f)
    )
    val edges: List<Pair<String, EdgeStyle>> = listOf(
        stringResource(R.string.glasslab_edge_none) to EdgeStyle.None,
        stringResource(R.string.glasslab_edge_hairline) to edgeHairline(night, scheme, 0.50f, 0.32f),
        stringResource(R.string.glasslab_edge_gradient) to EdgeStyle.Gradient(
            top = if (night) Color.White.copy(alpha = 0.60f) else scheme.onSurface.copy(alpha = 0.40f),
            bottom = if (night) Color.White.copy(alpha = 0.08f) else scheme.onSurface.copy(alpha = 0.06f)
        ),
        stringResource(R.string.glasslab_edge_glow) to
            EdgeStyle.Glow(color = scheme.primary.copy(alpha = if (night) 0.45f else 0.40f))
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        edges.forEach { (label, edge) ->
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SpecimenGlass(
                    spec = frost.copy(edge = edge), state = null, cornerRadius = 12.dp,
                    modifier = Modifier.fillMaxWidth().height(64.dp)
                )
                SpecimenTag(name = label, lines = edgeTagLines(edge))
            }
        }
    }
}

// 边缘研究的标签行 —— 简短等宽，窄列不换行（#775 i18n：组合期在展示点解析）
@Composable
private fun edgeTagLines(edge: EdgeStyle): List<String> = when (edge) {
    EdgeStyle.None -> listOf("edge=none", stringResource(R.string.glasslab_edge_tag_none))
    is EdgeStyle.Hairline -> listOf(
        "edge=${edge.width.value.toInt()}dp",
        stringResource(R.string.glasslab_edge_tag_hairline, "%.2f".format(edge.color.alpha))
    )
    is EdgeStyle.Gradient -> listOf("edge=grad", stringResource(R.string.glasslab_edge_tag_gradient))
    is EdgeStyle.Glow -> listOf("edge=glow", "halo=primary")
}

// ═══════════════════════════════════════════════════════════════
//  标本 03 · 表面反射条纹 —— 静态 15° 高光带
// ═══════════════════════════════════════════════════════════════

/**
 * 反射条纹研究：左 = 现有顶缘竖向扫掠；右 = 15° 倾斜柔和高光带提案
 * （Canvas 渐变，静态绘制、非循环动画 —— 省电原则）。
 */
@Composable
private fun StreakStudySection(mode: GlassLabMode) {
    val scheme = MaterialTheme.colorScheme
    val night = mode == GlassLabMode.NIGHT
    StudyHeader(
        title = stringResource(R.string.glasslab_specimen_03_title),
        hint = stringResource(R.string.glasslab_specimen_03_hint)
    )
    val base = GlassSpec(
        recipe = GlassRecipeBook.Card.copy(
            id = "lab-streak",
            tintAlpha = if (night) 0.30f else 0.52f
        ),
        nameRes = 0, noise = 0.10f,
        tint = MilkWhite.copy(alpha = if (night) 0.30f else 0.52f),
        tintTop = Color.White.copy(alpha = if (night) 0.18f else 0.42f),
        edge = edgeHairline(night, scheme, 0.30f, 0.22f)
    )
    val slabs = listOf(
        Triple(
            stringResource(R.string.glasslab_streak_sweep),
            base.copy(sheen = 0.22f),
            listOf("sheen=0.22", stringResource(R.string.glasslab_streak_sweep_note))
        ),
        Triple(
            stringResource(R.string.glasslab_streak_band),
            base.copy(
                streak = StreakStyle(degrees = 15f, color = Color.White.copy(alpha = if (night) 0.32f else 0.62f))
            ),
            listOf("streak=15°", stringResource(R.string.glasslab_streak_band_note, if (night) "0.32" else "0.62"))
        )
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        slabs.forEach { (name, slabSpec, lines) ->
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SpecimenGlass(spec = slabSpec, state = null, modifier = Modifier.fillMaxWidth().height(76.dp))
                SpecimenTag(name = name, lines = lines)
            }
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  标本 04 · 按压形变反馈 —— 果冻感验证
// ═══════════════════════════════════════════════════════════════

/**
 * 按压形变：按住时 scale 收缩到 0.96 + 顶部高光带随按压下移（受光源被
 * 「压低」）；松开后弹簧回弹 —— 单次触发动画（进入/回弹各一次）。
 */
@Composable
private fun PressMorphSection(mode: GlassLabMode) {
    val scheme = MaterialTheme.colorScheme
    val night = mode == GlassLabMode.NIGHT
    StudyHeader(
        title = stringResource(R.string.glasslab_specimen_04_title),
        hint = stringResource(R.string.glasslab_specimen_04_hint)
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    // 单次触发弹簧动画：按压进入、松开回弹各一次，非循环
    val morph by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "press_morph"
    )
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(50)
    val scale = 1f - 0.04f * morph
    val sheenBase = if (night) 0.22f else 0.34f
    val tint = if (night) scheme.surfaceContainerHigh.copy(alpha = 0.60f) else scheme.surfaceVariant.copy(alpha = 0.80f)
    val lift = if (night) scheme.surfaceContainerHighest.copy(alpha = 0.42f) else Color.White.copy(alpha = 0.55f)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .clip(shape)
                .background(
                    Brush.verticalGradient(listOf(lift, tint), startY = 0f, endY = Float.POSITIVE_INFINITY),
                    shape = shape
                )
                .drawBehind {
                    val corner = CornerRadius(size.height / 2f)
                    drawSpecimenEdge(
                        corner = corner,
                        edge = EdgeStyle.Gradient(
                            top = if (night) Color.White.copy(alpha = 0.40f) else scheme.onSurface.copy(alpha = 0.30f),
                            bottom = if (night) Color.White.copy(alpha = 0.08f)
                            else scheme.onSurface.copy(alpha = 0.06f)
                        ),
                        boost = 1f + morph * 0.7f
                    )
                    // 高光位置随按压下移 —— 松开弹回原位
                    drawTopSheen(
                        color = Color.White.copy(alpha = (sheenBase * (1f + morph * 0.6f)).coerceAtMost(0.6f)),
                        corner = corner, shiftPx = morph * 8.dp.toPx()
                    )
                }
                .glassClickable(interaction) { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
            contentAlignment = Alignment.Center
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.glasslab_press_morph_cta), style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium, color = scheme.onSurface
                )
                Spacer(modifier = Modifier.weight(1f))
                // 实时回显当前缩放 —— 动画期间连续变化，回弹归 1.00
                Text(
                    text = "×%.2f".format(scale), style = SpecimenTagMono.copy(fontSize = 10.sp),
                    color = scheme.primary
                )
            }
        }
        SpecimenTag(
            name = stringResource(R.string.glasslab_press_morph_name),
            lines = listOf(
                "scale 1.00→0.96 · sheen +8dp",
                stringResource(R.string.glasslab_press_morph_note)
            )
        )
    }
}

// ═══════════════════════════════════════════════════════════════
//  标本 05 · 采样真伪对照 —— 真玻璃 vs 假色块
// ═══════════════════════════════════════════════════════════════

/**
 * 真伪对照：左 = kyant0 backdrop 实时采样玻璃片（可拖动、双击复位）；右 = 同 tint 参数
 * 静态半透明色块 —— 真玻璃把网格糊成柔边漫射、色斑洇开；假色块下网格依旧锐。
 */
@Composable
private fun LiveVsStaticSection(mode: GlassLabMode) {
    val scheme = MaterialTheme.colorScheme
    var zoneSize by remember { mutableStateOf(IntSize.Zero) }
    // 本对照区专属采样源（独立 LayerBackdrop —— 与配方抽屉互不串扰）
    val compareBackdrop = rememberLayerBackdrop()

    StudyHeader(
        title = stringResource(R.string.glasslab_specimen_05_title),
        hint = stringResource(R.string.glasslab_specimen_05_hint)
    )
    Box(
        modifier = Modifier
            .fillMaxWidth().height(CompareZoneHeight)
            .clip(GlassShapes.card)
            .border(width = 1.dp, color = scheme.outlineVariant.copy(alpha = 0.5f), shape = GlassShapes.card)
            .onSizeChanged { coordinates -> zoneSize = coordinates }
    ) {
        // 采样源（layerBackdrop）：对照底衬录制进 GraphicsLayer（密集网格 + 文字 + 色斑，让差异一眼可见）
        Box(modifier = Modifier.fillMaxSize().layerBackdrop(compareBackdrop)) {
            SpecimenLinerCanvas(modifier = Modifier.fillMaxSize(), mode = mode, dense = true)
        }

        // 右：静态假玻璃 —— 同 tint 纯色遮罩，无采样无模糊
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd).padding(12.dp)
                .fillMaxWidth(0.40f).height(CompareChipHeight)
                .clip(RoundedCornerShape(14.dp))
                .background(MilkWhite.copy(alpha = if (mode == GlassLabMode.NIGHT) 0.34f else 0.58f)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.glasslab_fake_chip_label), style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface
                )
                Text(
                    text = stringResource(R.string.glasslab_fake_chip_note), style = SpecimenTagMono,
                    color = scheme.onSurfaceVariant
                )
            }
        }

        // 中：VS 分隔
        Column(
            modifier = Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(modifier = Modifier.width(1.dp).height(22.dp).background(scheme.outlineVariant))
            Text(
                text = "VS", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold, color = scheme.primary
            )
            Box(modifier = Modifier.width(1.dp).height(22.dp).background(scheme.outlineVariant))
        }

        // 底部判读标签
        Text(
            text = stringResource(R.string.glasslab_verdict_note),
            style = SpecimenTagMono, color = scheme.onSurfaceVariant,
            modifier = Modifier
                .align(Alignment.BottomCenter).padding(bottom = 8.dp)
                .clip(RoundedCornerShape(6.dp)).background(scheme.surfaceContainer.copy(alpha = 0.85f))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        )

        // 左：真玻璃探针（最后绘制压在最上层；可拖动采样）
        DraggableLiveChip(state = compareBackdrop, mode = mode, zoneSize = zoneSize)
    }
}

/**
 * 可拖动真玻璃探针 —— 复刻 DraggableGlassChip 交互：拖动累积位移并钳制在
 * 对照区内，双击复位；拖过网格/色斑时玻璃内部采样内容必须实时变化。
 */
@Composable
private fun DraggableLiveChip(state: Backdrop, mode: GlassLabMode, zoneSize: IntSize) {
    val scheme = MaterialTheme.colorScheme
    val night = mode == GlassLabMode.NIGHT
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    // REVIEW-R2：zoneSize 以参数传入，pointerInput(Unit) 闭包会冻结首帧值
    //（首帧 IntSize.Zero → 探针被钳死在原点拖不动）。包 state 让拖动闭包读到最新尺寸。
    val zoneSizeState = androidx.compose.runtime.rememberUpdatedState(zoneSize)
    val spec = GlassSpec(
        recipe = GlassRecipeBook.Card.copy(
            id = "lab-live-chip",
            blurRadiusDp = 18f,
            tintAlpha = if (night) 0.34f else 0.58f,
            cornerDp = 14f
        ),
        nameRes = 0, noise = 0.10f, sheen = 0.12f,
        tint = MilkWhite.copy(alpha = if (night) 0.34f else 0.58f),
        background = scheme.background,
        fallback = scheme.surfaceContainerHigh.copy(alpha = 0.55f),
        edge = EdgeStyle.Gradient(
            top = if (night) Color.White.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.55f),
            bottom = if (night) Color.White.copy(alpha = 0.06f) else scheme.onSurface.copy(alpha = 0.10f)
        )
    )
    SpecimenGlass(
        spec = spec, state = state,
        modifier = Modifier
            // diag-20261011（GlassLab 续）：拖拽位移改纯 draw 通道 —— 与 DraggableGlassChip
            // 同配方同根因（offset{} 延迟 lambda 在 placement 通道读 dragOffset，拖动每帧
            // 布局类失效，与换页 dispose 同帧竞争时撞上已脱离 owner 的节点，
            // crash-1791688161738）。graphicsLayer translation 视觉/命中等效，
            // 测量/布局通道零失效。
            .graphicsLayer {
                translationX = dragOffset.x
                translationY = dragOffset.y
            }
            .fillMaxWidth(0.40f)
            .height(CompareChipHeight)
            .pointerInput(Unit) {
                // 双击复位 —— 拖丢后一键回原点
                detectTapGestures(onDoubleTap = { dragOffset = Offset.Zero })
            }
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    // 钳制在对照区内（片宽 = 区宽 40%）；尺寸经 state 读最新值（R2）。
                    val zone = zoneSizeState.value
                    val maxX = zone.width * 0.60f
                    val maxY = (zone.height - CompareChipHeight.roundToPx()).coerceAtLeast(0).toFloat()
                    dragOffset = Offset(
                        (dragOffset.x + dragAmount.x).coerceIn(0f, maxX),
                        (dragOffset.y + dragAmount.y).coerceIn(0f, maxY)
                    )
                }
            }
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.glasslab_live_chip_label), style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface
            )
            Text(
                text = stringResource(R.string.glasslab_live_chip_note), style = SpecimenTagMono,
                color = scheme.onSurfaceVariant
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  标本抽屉底衬 —— 采样源内容（静态 Canvas，layerBackdrop 录制进 GraphicsLayer）
// ═══════════════════════════════════════════════════════════════

/**
 * 底衬画布：渐变底 + 细网格 + 色斑圆 + 等宽文字行 —— 全部静态，仅尺寸/主题
 * 变化时重绘。密集模式（dense）用于真伪对照区：色斑更大更多，差异一眼可见。
 */
@Composable
private fun SpecimenLinerCanvas(modifier: Modifier, mode: GlassLabMode, dense: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val night = mode == GlassLabMode.NIGHT
    val textMeasurer = rememberTextMeasurer()
    val rowStyle = TextStyle(
        fontFamily = FontFamily.Monospace, fontSize = 10.sp,
        color = scheme.onSurface.copy(alpha = if (night) 0.55f else 0.42f)
    )
    val rowText = if (dense) "LIVE vs STATIC GRID 0123456789" else "SPECIMEN LINER 0123456789"
    // 预排版一次，绘制期零分配 —— 与 StaticBackdropCanvas 同一手法
    val rowLayout = remember(rowStyle, rowText) { textMeasurer.measure(text = rowText, style = rowStyle) }

    Canvas(modifier = modifier) {
        // 1. 底渐变：夜间沉暗 / 白天透亮（三段天空渐变）
        drawRect(
            Brush.verticalGradient(
                if (night) listOf(scheme.surfaceContainerLow, scheme.background)
                else listOf(Color.White, scheme.background, scheme.primaryContainer.copy(alpha = 0.30f)),
                startY = 0f, endY = size.height
            )
        )
        // 2. 细网格 —— 模糊真伪的照妖镜
        val cell = 16.dp.toPx()
        val gridColor = scheme.onSurfaceVariant.copy(alpha = if (night) 0.30f else 0.20f)
        var gx = 0f
        while (gx < size.width) { drawLine(gridColor, Offset(gx, 0f), Offset(gx, size.height), 0.8f); gx += cell }
        var gy = 0f
        while (gy < size.height) { drawLine(gridColor, Offset(0f, gy), Offset(size.width, gy), 0.8f); gy += cell }
        // 3. 色斑圆 —— 玻璃浸染/透色的采样素材（拖动真玻璃探针扫过即可见）
        val swatchAlpha = if (night) 0.55f else 0.45f
        val w = size.width
        val h = size.height
        if (dense) {
            drawCircle(scheme.primary.copy(alpha = swatchAlpha), 52.dp.toPx(), Offset(w * 0.22f, h * 0.32f))
            drawCircle(scheme.secondary.copy(alpha = swatchAlpha), 52.dp.toPx(), Offset(w * 0.50f, h * 0.74f))
            drawCircle(scheme.tertiary.copy(alpha = swatchAlpha), 52.dp.toPx(), Offset(w * 0.78f, h * 0.36f))
        } else {
            drawCircle(scheme.primary.copy(alpha = swatchAlpha), 40.dp.toPx(), Offset(w * 0.28f, h * 0.36f))
            drawCircle(scheme.tertiary.copy(alpha = swatchAlpha), 40.dp.toPx(), Offset(w * 0.74f, h * 0.62f))
        }
        // 4. 等宽文字行 —— 交错缩进（密集模式铺满，抽屉模式点缀三行）
        val step = 20.dp.toPx()
        var ty = 12.dp.toPx()
        var index = 0
        while (ty < size.height) {
            drawText(rowLayout, topLeft = Offset(if (index % 2 == 0) 10.dp.toPx() else 56.dp.toPx(), ty))
            ty += step
            index += 1
            if (!dense && index >= 3) break
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  SpecimenGlass —— 标本玻璃统一渲染核心
// ═══════════════════════════════════════════════════════════════

/**
 * 标本玻璃：材质层（kyant0 backdrop 采样 / Frosted 薄霜）+ 边缘光 + 顶缘内高光 +
 * 可选 15° 条纹，全部单次绘制叠加。渲染顺序照抄 GlassSurface：阴影（外
 * 发光档）→ 按压缩放 → 裁剪 → 材质 → 叠加层 → 点击。
 *
 * Backdrop 档材质 = drawBackdrop（GPU RenderEffect blur + 6/12dp 轻折射）
 * + onDrawSurface 的 tint 霜面（绘制在采样之上、内容之下 —— 旧 tint 参数的
 * kyant0 等价物）。按压缩放保留在 graphicsLayer 块内、不传 layerBlock
 * （采样不随形变反演 —— 实验室标本可接受的取舍，避免双重缩放）。
 */
@Composable
private fun SpecimenGlass(
    spec: GlassSpec,
    state: Backdrop?,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 14.dp,
    content: @Composable () -> Unit = {}
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    // 单次触发动画：按压进入 / 松开回弹（tween 140ms，与 GlassSurface 对齐）
    val press by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(durationMillis = 140),
        label = "specimen_press"
    )
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(cornerRadius)

    // ═══ 能力门禁（与 GlassSurface 同款）：RenderEffect 是玻璃管线硬前提 ═══
    // API < 31 无 blur/lens —— 采样内容会以原清晰度透出（冒充玻璃），
    // 整档诚实降级 Frosted 霜面渐变。
    val canRender = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    // 材质层：state 非空且 API 31+ = Backdrop 档（kyant0 drawBackdrop 实时采样，
    // 用法与 GlassSurface 同源）；否则 = Frosted 档（主题色薄霜，诚实降级）。
    // spec.noise / background / fallback 为旧引擎配方参数 —— kyant0 管线无
    // 等效通道，保留在 GlassSpec 仅供标签对照，不参与渲染。
    val material = if (state != null && canRender) {
        Modifier.drawBackdrop(
            backdrop = state,
            shape = { shape },
            effects = {
                // 标本配方以 blur 为主参（BackdropEffectScope 是 Density，
                // Dp.toPx() 直接可用）；折射取 Control 档轻量值（6/12dp，
                // API 33+ AGSL lens 生效；shape 恒为 CornerBasedShape，无 SDF 异常）
                blur(spec.blur.toPx())
                lens(refractionHeight = 6.dp.toPx(), refractionAmount = 12.dp.toPx())
            },
            // 标本自带 drawBehind 边缘光体系（Hairline/Gradient/Glow）——
            // kyant0 Highlight 关闭，避免双重描边
            highlight = null,
            // 深度由外层 Compose shadow（外发光档彩色 halo）承担；kyant0
            // Shadow 元素会被裁剪层截断（与 GlassSurface 同判），不启用
            shadow = { null },
            // 霜面染色：tint 绘制在模糊采样之上、内容之下
            onDrawSurface = { drawRect(spec.tint) }
        )
    } else {
        val topLift = if (spec.tintTop.isSpecified) spec.tintTop else spec.tint.copy(alpha = spec.tint.alpha * 0.6f)
        Modifier.background(
            Brush.verticalGradient(listOf(topLift, spec.tint), startY = 0f, endY = Float.POSITIVE_INFINITY),
            shape = shape
        )
    }

    // 外发光档：借彩色阴影做 halo（画在裁剪外，最外层）
    val glow = spec.edge as? EdgeStyle.Glow
    Box(
        modifier = modifier
            .then(
                if (glow == null) Modifier
                else Modifier.shadow(
                    elevation = 8.dp, shape = shape, clip = false,
                    ambientColor = glow.color, spotColor = glow.color
                )
            )
            // ═══ 层级裁剪 + 按压缩放合并层（矩形露角根因修复 v1.4.5）═══
            // 与 GlassSurface 同源：graphicsLayer { shape; clip = true } 把
            // 圆角下推到 RenderNode 层 —— kyant0 backdrop 采样层 / tint 霜面层
            // 的矩形绘制被硬裁剪，白天模式不再露方角（Modifier.clip 在
            // RenderEffect 路径上不可靠）。按压缩放留在本块、不传 layerBlock
            // —— 采样不反演（实验室可接受，避免双重缩放）。
            .graphicsLayer {
                val s = 1f - 0.03f * press
                scaleX = s
                scaleY = s
                this.shape = shape
                this.clip = true
            }
            .then(material)
            // 边缘光 / 顶缘内高光 / 15° 条纹 —— 画在材质之上、内容之下
            .drawBehind {
                val corner = CornerRadius(cornerRadius.toPx())
                drawSpecimenEdge(corner = corner, edge = spec.edge, boost = 1f + press * 0.6f)
                if (spec.sheen > 0.01f) {
                    drawTopSheen(
                        color = Color.White.copy(alpha = (spec.sheen * (1f + press * 0.8f)).coerceAtMost(0.5f)),
                        corner = corner
                    )
                }
                spec.streak?.let { drawSpecularStreak(color = it.color, degrees = it.degrees) }
            }
            // 无涟漪点击：按压反馈即材质语言（触觉 + 形变 + 边缘受光）
            .glassClickable(interaction) { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

// ═══════════════════════════════════════════════════════════════
//  绘制助手 —— 全部单次绘制，无额外图层分配
// ═══════════════════════════════════════════════════════════════

/** 边缘绘制：boost 为按压/激活增亮系数（受光即提边）。 */
private fun DrawScope.drawSpecimenEdge(corner: CornerRadius, edge: EdgeStyle, boost: Float) {
    when (edge) {
        EdgeStyle.None -> {}
        is EdgeStyle.Hairline -> drawRoundRect(
            color = edge.color.boostAlpha(boost),
            cornerRadius = corner,
            style = Stroke(width = edge.width.toPx())
        )
        is EdgeStyle.Gradient -> drawRoundRect(
            brush = Brush.verticalGradient(
                listOf(edge.top.boostAlpha(boost), edge.bottom), startY = 0f, endY = size.height
            ),
            cornerRadius = corner,
            style = Stroke(width = edge.width.toPx())
        )
        // 外发光档的内缘亮线（halo 由外层彩色阴影承担）
        is EdgeStyle.Glow -> drawRoundRect(
            color = edge.color.boostAlpha(boost),
            cornerRadius = corner,
            style = Stroke(width = edge.width.toPx())
        )
    }
}

/** 顶缘内高光：上半区受光渐隐；shiftPx 让高光带整体下移（按压形变用）。 */
private fun DrawScope.drawTopSheen(color: Color, corner: CornerRadius, shiftPx: Float = 0f) {
    if (color.alpha <= 0.01f) return
    drawRoundRect(
        brush = Brush.verticalGradient(
            listOf(color, Color.Transparent), startY = shiftPx, endY = size.height * 0.5f + shiftPx
        ),
        cornerRadius = corner
    )
}

/** 15° 倾斜反射条纹：柔和高光带斜穿样品 —— 静态绘制，零循环动画。 */
private fun DrawScope.drawSpecularStreak(color: Color, degrees: Float) {
    if (color.alpha <= 0.01f) return
    val band = size.width * 0.55f
    val centerX = size.width / 2f
    rotate(degrees = degrees, pivot = Offset(centerX, size.height / 2f)) {
        drawRect(
            brush = Brush.horizontalGradient(
                listOf(Color.Transparent, color, Color.Transparent),
                startX = centerX - band / 2f,
                endX = centerX + band / 2f
            ),
            topLeft = Offset(centerX - band / 2f, -size.height),
            size = Size(band, size.height * 3f)
        )
    }
}

/** 透明度增亮（按压受光）。 */
private fun Color.boostAlpha(boost: Float): Color = copy(alpha = (alpha * boost).coerceAtMost(1f))

/** 配方参数标签行（等宽小字，实验室标签风格）—— P-1 同源：从 [GlassRecipe]
 * 读取（单一排版出口，标本不再自带参数排版）。 */
private fun GlassSpec.paramLines(): List<String> = recipe.paramLines()
