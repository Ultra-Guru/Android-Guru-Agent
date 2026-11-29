package com.apex.agent.ui.screen.glass

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.apex.agent.R
import com.apex.agent.ui.glass.AgentBubbleGlass
import com.apex.agent.ui.glass.GlassBadge
import com.apex.agent.ui.glass.GlassButton
import com.apex.agent.ui.glass.GlassCard
import com.apex.agent.ui.glass.GlassDialog
import com.apex.agent.ui.glass.GlassNavigationItem
import com.apex.agent.ui.glass.GlassRenderTier
import com.apex.agent.ui.glass.GlassStyle
import com.apex.agent.ui.glass.GlassTier
import com.apex.agent.ui.glass.GlassToolCard
import com.apex.agent.ui.glass.GlassToolStatus

/**
 * ═══════════════════════════════════════════════════════════════
 *  玻璃实验室 · 共享小节（夜间 / 白天双实验室共用）
 * ═══════════════════════════════════════════════════════════════
 *
 * 从 [GlassLabScreen] 拆出的展示小节（SRP 行数预算 1200/文件）：
 *  - 交互状态 / 档位阶梯 / 工具卡状态 / 输入聚焦 / 玻璃对话框；
 *  - 白天实验室独有「日间精修」小节；
 *  - 诚实验收清单（运行时逐项核对，禁止静态谎言）。
 *
 * 全部小节从 [com.apex.agent.ui.theme.ApexTheme] 注入的当前 colorScheme
 * 取色 —— 在夜间/白天两个强制主题下自动呈现对应材质形态。
 */


/**
 * 验证清单条目 —— 全部字段在组合期求值，禁止静态谎言。
 *
 * Gate-0（D-8 修复）：status / note 由**运行时探针**（[GlassProbeHub]）
 * 或真实 API 级判定驱动 —— 未运行的探针如实显示 NOT RUN，绝不折算
 * 成 PASS；写死的自我介绍已随本 PR 退役。
 */
private data class CheckItem(
    val name: String,
    val status: String,
    val note: String,
    val color: Color
)

/** 通用小节标题 —— 标题用等宽字体，提示用次级色。 */
@Composable
internal fun SectionHeader(title: String, hint: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ═══════════════════════════════════════════════════════════════
//  日间精修 —— 白天实验室独有小节
// ═══════════════════════════════════════════════════════════════

/**
 * 白天模式的加分项：强调色浸染速览 + 发丝细节展示。
 *
 * 白天玻璃的关键差异（GlassStyle.glassPalette 浅色分支）：
 *  - 材质为"乳白霜面"而非"提亮发光"；
 *  - 边缘高光转向冷灰（onSurface 低透明度）—— 白底上白描边不可见；
 *  - 强调色只提供"倾向"（低浓度浸染 tint 与边缘），不刷屏。
 * 本节用三枚强调色玻璃药丸 + 乳白霜面卡直观对照。
 */
@Composable
internal fun DaylightRefinementSection() {
    val scheme = MaterialTheme.colorScheme

    SectionHeader(
        title = stringResource(R.string.glasslab_daylight_title),
        hint = stringResource(R.string.glasslab_daylight_hint)
    )
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        style = GlassStyle.Card
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 强调色浸染药丸行：薄荷 / 琥珀 / 品红
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                GlassBadge(
                    accent = scheme.primary,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.glasslab_daylight_mint),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                GlassBadge(
                    accent = scheme.secondary,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.glasslab_daylight_amber),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                GlassBadge(
                    accent = scheme.tertiary,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.glasslab_daylight_magenta),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            // 发丝分隔线 × 2 —— 精致感来自克制的细节
            HorizontalHairline()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.glasslab_daylight_hairline),
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.glasslab_daylight_hairline_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            HorizontalHairline()
            Text(
                text = stringResource(R.string.glasslab_daylight_summary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 0.5dp 发丝分隔线 —— 白天精修的细节语汇。 */
@Composable
private fun HorizontalHairline() {
    androidx.compose.material3.HorizontalDivider(
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    )
}

// ═══════════════════════════════════════════════════════════════
//  Ambient 材质 —— kyant0 时代 agent 回复气泡样本
// ═══════════════════════════════════════════════════════════════

/**
 * Ambient 材质 A/B 对照样本卡：左 = kyant0 Ambient 程序化玻璃（AgentBubbleGlass，
 * agent 回复气泡同款 —— 程序化光带源流经 GPU RenderEffect blur +
 * AGSL lens 折射的完整玻璃管线），右 = 不透明 M3 ElevatedCard 参照。
 * 两枚同 shape / 同文本，惟材质不同 —— 验收点：白天左卡应为
 * 「乳白底 + 柔和受光带 + 轻折射」（非右卡的实心色块），夜间左卡光带呈柔和光雾；
 * 文字两卡同样清晰（玻璃只包裹材质层，永不触及内容）。
 * API < 31 左卡诚实降级 Frosted 霜面渐变。跟随实验室主题自动切换。
 *
 * 文案内联说明：页内文案已全部收编 strings_glasslab.xml（#775 i18n），
 * 不再以中文直书。
 */
@Composable
internal fun AmbientMaterialSection() {
    val scheme = MaterialTheme.colorScheme
    val bubbleShape = RoundedCornerShape(4.dp, 18.dp, 18.dp, 18.dp)

    SectionHeader(
        title = stringResource(R.string.glasslab_ambient_title),
        hint = stringResource(R.string.glasslab_ambient_hint)
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        AgentBubbleGlass(
            modifier = Modifier.weight(1f),
            shape = bubbleShape,
            accent = scheme.primary
        ) {
            AmbientSpecimenBody(tag = "AMBIENT·KYANT0")
        }
        ElevatedCard(
            modifier = Modifier.weight(1f),
            shape = bubbleShape
        ) {
            AmbientSpecimenBody(tag = "M3·ELEVATED")
        }
    }
    Text(
        text = stringResource(R.string.glasslab_ambient_caption),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/** 样本气泡内容：等宽标签 + 两行示例文本（与真实 agent 气泡同排版骨架）。 */
@Composable
private fun AmbientSpecimenBody(tag: String) {
    Column(modifier = Modifier.padding(12.dp)) {
        Text(
            text = tag,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.glasslab_ambient_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

// ═══════════════════════════════════════════════════════════════
//  交互状态区
// ═══════════════════════════════════════════════════════════════

@Composable
internal fun InteractionSection() {
    // 同 BackdropZone：交互状态演示按钮接触觉反馈（原空 onClick 无回响）。
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val pressFeedback = {
        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
    }
    SectionHeader(
        title = stringResource(R.string.glasslab_interaction_title),
        hint = stringResource(R.string.glasslab_interaction_hint)
    )
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            GlassNavigationItem(
                icon = Icons.Default.SmartToy,
                label = stringResource(R.string.glasslab_interaction_selected),
                selected = true,
                onClick = pressFeedback
            )
            GlassNavigationItem(
                icon = Icons.Default.Terminal,
                label = stringResource(R.string.glasslab_interaction_normal),
                selected = false,
                onClick = pressFeedback
            )
            GlassNavigationItem(
                icon = Icons.Default.Build,
                label = stringResource(R.string.glasslab_interaction_disabled),
                selected = false,
                enabled = false,
                onClick = pressFeedback
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                GlassButton(
                    text = stringResource(R.string.glasslab_interaction_button),
                    onClick = pressFeedback
                )
                Text(
                    text = stringResource(R.string.glasslab_interaction_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  玻璃档位阶梯
// ═══════════════════════════════════════════════════════════════

/** 档位 → 业务落点对照（验收人可直接核对真实界面用法）—— #775 i18n
 * 模式 a：值改 @StringRes，展示点 stringResource 解析。 */
private val TierUsageNotes: Map<GlassTier, @StringRes Int> = mapOf(
    GlassTier.Subtle to R.string.glasslab_tier_subtle_usage,
    GlassTier.Control to R.string.glasslab_tier_control_usage,
    GlassTier.Card to R.string.glasslab_tier_card_usage,
    GlassTier.Navigation to R.string.glasslab_tier_navigation_usage,
    GlassTier.Floating to R.string.glasslab_tier_floating_usage,
    GlassTier.Dialog to R.string.glasslab_tier_dialog_usage,
    GlassTier.Strong to R.string.glasslab_tier_strong_usage
)

@Composable
internal fun TierLadderSection() {
    SectionHeader(
        title = stringResource(R.string.glasslab_tier_title),
        hint = stringResource(R.string.glasslab_tier_hint)
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        GlassTierRow(name = "Subtle", style = GlassStyle.Subtle)
        GlassTierRow(name = "Control", style = GlassStyle.Control)
        GlassTierRow(name = "Card", style = GlassStyle.Card)
        GlassTierRow(name = "Navigation", style = GlassStyle.Navigation)
        GlassTierRow(name = "Floating", style = GlassStyle.Floating)
        GlassTierRow(name = "Dialog", style = GlassStyle.Dialog)
        GlassTierRow(name = "Strong", style = GlassStyle.Strong)
    }
}

/** 单个档位行 —— 左侧档名 + 业务落点，右侧参数，等宽字体呈现材质配方。 */
@Composable
private fun GlassTierRow(name: String, style: GlassStyle) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp),
        style = style
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = TierUsageNotes[style.tier]?.let { stringResource(it) } ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "blur ${style.blurRadius.value.toInt()}dp · tint ${style.tintAlpha} · scrim ${style.scrimAlpha}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  工具卡状态
// ═══════════════════════════════════════════════════════════════

@Composable
internal fun ToolStatesSection() {
    SectionHeader(
        title = stringResource(R.string.glasslab_tools_title),
        hint = stringResource(R.string.glasslab_tools_hint)
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        GlassToolRow(
            status = GlassToolStatus.RUNNING,
            icon = Icons.Default.PlayArrow,
            text = stringResource(R.string.glasslab_tools_running)
        )
        GlassToolRow(
            status = GlassToolStatus.COMPLETED,
            icon = Icons.Default.CheckCircle,
            text = stringResource(R.string.glasslab_tools_completed)
        )
        GlassToolRow(
            status = GlassToolStatus.FAILED,
            icon = Icons.Default.Error,
            text = stringResource(R.string.glasslab_tools_failed)
        )
        GlassToolRow(
            status = GlassToolStatus.WAITING,
            icon = Icons.Default.HourglassEmpty,
            text = stringResource(R.string.glasslab_tools_waiting)
        )
    }
}

/** 单个工具卡样例 —— 单行紧凑内容 + 状态名。 */
@Composable
private fun GlassToolRow(status: GlassToolStatus, icon: ImageVector, text: String) {
    GlassToolCard(
        status = status,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = status.name,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  输入控件 —— 聚焦驱动的玻璃响应
// ═══════════════════════════════════════════════════════════════

@Composable
internal fun InputSection() {
    var value by remember { mutableStateOf("") }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()

    SectionHeader(
        title = stringResource(R.string.glasslab_input_title),
        hint = stringResource(R.string.glasslab_input_hint)
    )
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        style = GlassStyle.Control,
        focused = focused
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(text = "Glass Input") },
                singleLine = true,
                interactionSource = interaction,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = stringResource(R.string.glasslab_input_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  玻璃对话框 —— Ambient 材质面板
// ═══════════════════════════════════════════════════════════════

@Composable
internal fun DialogSection(onOpen: () -> Unit) {
    SectionHeader(
        title = stringResource(R.string.glasslab_dialog_title),
        hint = stringResource(R.string.glasslab_dialog_hint)
    )
    GlassButton(
        text = stringResource(R.string.glasslab_dialog_open),
        onClick = onOpen,
        leadingIcon = Icons.AutoMirrored.Filled.OpenInNew,
        accent = MaterialTheme.colorScheme.primary
    )
}

@Composable
internal fun LabGlassDialog(onDismiss: () -> Unit) {
    GlassDialog(
        onDismissRequest = onDismiss,
        // Dialog 是独立窗口，采不到主窗口的 LayerBackdrop —— 旧引擎的
        // 跨窗口采样能力已随迁移移除；backdrop = null 走 Ambient 程序化材质，
        // 诚实降级不冒充（面板 = 程序化光带经 GPU blur + lens）。
        backdrop = null
    ) {
        Text(
            text = stringResource(R.string.glasslab_dialog_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.glasslab_dialog_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(18.dp))
        GlassButton(
            text = stringResource(R.string.glasslab_dialog_close),
            onClick = onDismiss
        )
    }
}

// ═══════════════════════════════════════════════════════════════
//  诚实验收清单 —— 运行时探针驱动（Gate-0 D-8 修复：禁止静态谎言）
// ═══════════════════════════════════════════════════════════════

/** 探针读数 → 清单状态字（NOT RUN 也是诚实状态，绝不折算成 PASS）。 */
private fun probeStatus(reading: ProbeReading?): String = when (reading?.pass) {
    true -> "PASS"
    false -> "FAIL"
    null -> "NOT RUN"
}

@Composable
internal fun ChecklistSection(mode: GlassLabMode, probeHub: GlassProbeHub) {
    val scheme = MaterialTheme.colorScheme
    val pass = Color(0xFF22C55E)
    val fallback = Color(0xFFF59E0B)
    val fail = scheme.error
    val notRun = scheme.onSurfaceVariant
    // Blur 档运行时判定：API 31+ 才有 RenderEffect GPU 模糊（Android 12 即
    // RenderEffect，与 kyant0 effects.blur 的内部阈值同源；旧代码写 32 把 12 代机型
    // 误判成降级），之下诚实降级 Frosted 霜面
    val blurOn = Build.VERSION.SDK_INT >= 31
    // Refraction 档运行时判定：AGSL RuntimeShader（lens 折射/色散）API 33+ 才可用，
    // 之下 lens 静默不生效（仅 blur + tint）—— 如实按档示警，拒绝静态谎言
    val lensOn = Build.VERSION.SDK_INT >= 33

    val items = listOf(
        // ═══ P-4 运行时探针行（探针未跑 = NOT RUN，诚实显示）═══
        CheckItem(
            name = "Backdrop ΔE",
            status = probeStatus(probeHub.deltaE),
            note = probeHub.deltaE?.let {
                stringResource(
                    R.string.glasslab_check_deltae_note,
                    it.value,
                    DELTA_E_LIVE_THRESHOLD
                )
            } ?: stringResource(R.string.glasslab_check_deltae_pending),
            color = when (probeHub.deltaE?.pass) {
                true -> pass; false -> fail; null -> notRun
            }
        ),
        CheckItem(
            name = "Contrast",
            status = probeStatus(
                probeHub.contrastNight?.takeIf { it.pass == true }
                    ?: probeHub.contrastDay
            ),
            note = stringResource(
                R.string.glasslab_check_contrast_note,
                probeHub.contrastNight?.value ?: "--",
                probeHub.contrastDay?.value ?: "--"
            ),
            color = when (
                (probeHub.contrastNight?.pass == true) &&
                    (probeHub.contrastDay?.pass == true)
            ) {
                true -> pass
                false -> if (probeHub.contrastNight == null && probeHub.contrastDay == null) notRun else fail
            }
        ),
        CheckItem(
            name = "Blur",
            status = if (blurOn) "PASS" else "FALLBACK",
            note = if (blurOn) {
                stringResource(R.string.glasslab_badge_gpu)
            } else {
                stringResource(R.string.glasslab_check_blur_fallback)
            },
            color = if (blurOn) pass else fallback
        ),
        CheckItem(
            name = "Refraction",
            status = if (lensOn) "PASS" else "FALLBACK",
            note = if (lensOn) {
                stringResource(R.string.glasslab_check_lens_ok)
            } else {
                stringResource(R.string.glasslab_check_lens_fallback)
            },
            color = if (lensOn) pass else fallback
        ),
        CheckItem(
            name = "Degradation",
            status = probeHub.ladder?.let { "HIT ${it.renderTier}" } ?: "NOT RUN",
            note = probeHub.ladder?.let { ladder ->
                stringResource(
                    R.string.glasslab_check_ladder_hit,
                    ladder.renderTier,
                    ladder.blurOn,
                    ladder.lensOn
                ) +
                    (if (ladder.powerSave) " · " + stringResource(R.string.glasslab_check_power_save) else "") +
                    (if (ladder.reducedMotion) " · " + stringResource(R.string.glasslab_check_reduced_motion) else "") +
                    stringResource(R.string.glasslab_check_ladder_close)
            } ?: stringResource(R.string.glasslab_check_ladder_pending),
            color = when (probeHub.ladder?.renderTier) {
                GlassRenderTier.BACKDROP, GlassRenderTier.AMBIENT -> pass
                GlassRenderTier.FROSTED, GlassRenderTier.PALE_FLAT -> fallback
                null -> notRun
            }
        ),
        CheckItem(
            name = "Frame P95",
            status = probeStatus(probeHub.frameP95),
            note = probeHub.frameP95?.let {
                stringResource(
                    R.string.glasslab_check_frame_note,
                    it.value,
                    FRAME_BUDGET_MS.toInt()
                )
            } ?: stringResource(R.string.glasslab_check_frame_pending),
            color = when (probeHub.frameP95?.pass) {
                true -> pass; false -> fail; null -> notRun
            }
        ),
        CheckItem(
            name = "Container",
            status = probeStatus(probeHub.integrity),
            note = probeHub.integrity?.let {
                stringResource(R.string.glasslab_check_container_note, it.value)
            } ?: stringResource(R.string.glasslab_check_container_pending),
            color = when (probeHub.integrity?.pass) {
                true -> pass; false -> fail; null -> notRun
            }
        ),
        CheckItem(
            name = "Interaction",
            status = probeStatus(probeHub.interaction),
            note = probeHub.interaction?.let {
                stringResource(R.string.glasslab_check_interaction_note, it.value)
            } ?: stringResource(R.string.glasslab_check_interaction_pending),
            color = when (probeHub.interaction?.pass) {
                true -> pass; false -> fail; null -> notRun
            }
        ),
        // ═══ 结构性诚实声明行（引擎边界，非探针可测）═══
        CheckItem(
            name = "Noise",
            status = "REMOVED",
            note = stringResource(R.string.glasslab_check_noise_note),
            color = fallback
        ),
        CheckItem(
            name = "Dynamic theme",
            status = "PASS",
            note = stringResource(
                R.string.glasslab_check_theme_note,
                stringResource(mode.labelRes)
            ),
            color = pass
        ),
        CheckItem(
            name = "Cross-window",
            status = "NOT IMPLEMENTED",
            note = stringResource(R.string.glasslab_check_crosswindow_note),
            color = fail
        )
    )

    SectionHeader(
        title = stringResource(R.string.glasslab_checklist_title),
        hint = stringResource(
            R.string.glasslab_checklist_hint,
            Build.VERSION.SDK_INT,
            stringResource(mode.labelRes)
        )
    )
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items.forEach { item -> HonestCheckRow(item = item) }
        }
    }
}

/** 单条验收行 —— 状态徽标等宽小字；NOT IMPLEMENTED 整行错误色 + 底色浸染。 */
@Composable
private fun HonestCheckRow(item: CheckItem) {
    val scheme = MaterialTheme.colorScheme
    val strong = item.status == "NOT IMPLEMENTED"

    val rowModifier = if (strong) {
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(item.color.copy(alpha = 0.10f))
            .padding(horizontal = 8.dp, vertical = 6.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
    }

    Column(
        modifier = rowModifier,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = if (strong) FontWeight.Bold else FontWeight.Medium,
                color = if (strong) item.color else scheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            GlassBadge(accent = item.color) {
                if (strong) {
                    Icon(
                        imageVector = Icons.Default.Error,
                        contentDescription = null,
                        modifier = Modifier.size(11.dp),
                        tint = item.color
                    )
                }
                if (item.status == "FALLBACK") {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        modifier = Modifier.size(11.dp),
                        tint = item.color
                    )
                }
                Text(
                    text = item.status,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = item.color
                )
            }
        }
        Text(
            text = item.note,
            style = MaterialTheme.typography.bodySmall,
            color = if (strong) item.color else scheme.onSurfaceVariant
        )
    }
}
