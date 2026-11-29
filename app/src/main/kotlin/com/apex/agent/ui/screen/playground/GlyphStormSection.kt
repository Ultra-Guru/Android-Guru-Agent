package com.apex.agent.ui.screen.playground

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VideogameAsset
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.apex.agent.R
import com.apex.agent.ui.glass.GlassCard
import com.apex.agent.ui.theme.AppAlpha

/**
 * ═══════════════════════════════════════════════════════════════
 *  GlyphStormSection —— 原生《字符风暴》详情区（从旧 PlaygroundScreen 迁出）
 * ═══════════════════════════════════════════════════════════════
 *
 * 游乐场插件化后，原生街机《字符风暴 GLYPH STORM》降位为目录中的一张
 * 「原生」卡：点开进入本详情区（街机柜 + 战绩 + pretext 实测展窗 + 玩法
 * 说明），与 HTML 插件游戏并列 —— 一体两面：App 原生 Compose TextMeasurer
 * 与 WebView 内 chenglou/pretext 完成同一测量契约。
 *
 * 本文件内容为原 PlaygroundScreen 的既有区块原样迁出（验收记录见
 * docs/playground-glyph-storm.md），未改动游戏本体。
 */
@Composable
fun GlyphStormSection(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    var monoMode by remember { mutableStateOf(false) }
    var highScore by remember { mutableIntStateOf(prefs.getInt(KEY_HIGH_SCORE, 0)) }
    var totalGames by remember { mutableIntStateOf(prefs.getInt(KEY_TOTAL_GAMES, 0)) }
    var totalWords by remember { mutableIntStateOf(prefs.getInt(KEY_TOTAL_WORDS, 0)) }
    var bestCombo by remember { mutableIntStateOf(prefs.getInt(KEY_BEST_COMBO, 0)) }

    fun reportGameOver(score: Int, combo: Int, words: Int) {
        highScore = maxOf(highScore, score)
        bestCombo = maxOf(bestCombo, combo)
        totalGames += 1
        totalWords += words
        prefs.edit()
            .putInt(KEY_HIGH_SCORE, highScore)
            .putInt(KEY_BEST_COMBO, bestCombo)
            .putInt(KEY_TOTAL_GAMES, totalGames)
            .putInt(KEY_TOTAL_WORDS, totalWords)
            .apply()
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StormDetailHeader(onBack = onBack)
        StormGameCard(
            monoMode = monoMode,
            onModeChange = { monoMode = it },
            onGameOver = ::reportGameOver
        )
        StormStatsCard(
            highScore = highScore,
            totalGames = totalGames,
            totalWords = totalWords,
            bestCombo = bestCombo
        )
        PretextShowcaseSection()
        StormHowToCard()
    }
}

// ═══════════════════════════════════════════════════════════════
//  详情页头（含返回目录）
// ═══════════════════════════════════════════════════════════════

@Composable
private fun StormDetailHeader(onBack: () -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.VideogameAsset,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Column {
                    Text(
                        stringResource(R.string.glyph_storm_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        stringResource(R.string.glyph_storm_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Text(
                stringResource(R.string.glyph_storm_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = false,
                    onClick = onBack,
                    label = { Text(stringResource(R.string.glyph_storm_back)) }
                )
            }
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  街机区（游戏 + 模式切换）—— 原样迁出
// ═══════════════════════════════════════════════════════════════

@Composable
private fun StormGameCard(
    monoMode: Boolean,
    onModeChange: (Boolean) -> Unit,
    onGameOver: (score: Int, bestCombo: Int, wordsCleared: Int) -> Unit
) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !monoMode,
                    onClick = { onModeChange(false) },
                    label = { Text(stringResource(R.string.glyph_storm_mode_pretext)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.VideogameAsset,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
                FilterChip(
                    selected = monoMode,
                    onClick = { onModeChange(true) },
                    label = { Text(stringResource(R.string.glyph_storm_mode_mono)) }
                )
            }
            Text(
                text = if (monoMode) {
                    stringResource(R.string.glyph_storm_mode_mono_desc)
                } else {
                    stringResource(R.string.glyph_storm_mode_pretext_desc)
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            GlyphStormGame(
                monoMode = monoMode,
                onGameOver = onGameOver
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  战绩卡 —— 原样迁出
// ═══════════════════════════════════════════════════════════════

@Composable
private fun StormStatsCard(
    highScore: Int,
    totalGames: Int,
    totalWords: Int,
    bestCombo: Int
) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(R.string.glyph_storm_stats_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile(stringResource(R.string.glyph_storm_stat_high_score), highScore.toString(), Modifier.weight(1f))
                StatTile(stringResource(R.string.glyph_storm_stat_games), totalGames.toString(), Modifier.weight(1f))
                StatTile(stringResource(R.string.glyph_storm_stat_words), totalWords.toString(), Modifier.weight(1f))
                StatTile(stringResource(R.string.glyph_storm_stat_combo), "×$bestCombo", Modifier.weight(1f))
            }
            Text(
                stringResource(R.string.glyph_storm_stats_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = AppAlpha.SURFACE_SOLID),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  pretext 实测展窗 —— 原样迁出
// ═══════════════════════════════════════════════════════════════

/** 展窗样本：窄字母 / 宽字母 / CJK（\u4F60=你 · \u597D=好，满格样本） / 标点 —— 天然宽度差一眼可读。 */
private val ShowcaseSamples = listOf("W", "i", "m", "\u4F60", "\u597D", "l", "!", "A")

@Composable
private fun PretextShowcaseSection() {
    val textMeasurer = rememberTextMeasurer()
    val style = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold
    )
    val widths = remember(style, textMeasurer) {
        ShowcaseSamples.map { it to textMeasurer.measure(text = it, style = style).size.width }
    }
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(R.string.glyph_storm_showcase_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                stringResource(R.string.glyph_storm_showcase_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                widths.forEach { (sample, widthPx) ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = AppAlpha.SURFACE_SOLID),
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                sample,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                "${widthPx}px",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
            Text(
                stringResource(R.string.glyph_storm_showcase_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════
//  玩法说明 —— 原样迁出
// ═══════════════════════════════════════════════════════════════

@Composable
private fun StormHowToCard() {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.glyph_storm_howto_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            HowToRow("①", stringResource(R.string.glyph_storm_howto_1))
            HowToRow("②", stringResource(R.string.glyph_storm_howto_2))
            HowToRow("③", stringResource(R.string.glyph_storm_howto_3))
            HowToRow("④", stringResource(R.string.glyph_storm_howto_4))
            HowToRow("⑤", stringResource(R.string.glyph_storm_howto_5))
        }
    }
}

@Composable
private fun HowToRow(bullet: String, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            bullet,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

// ═══════════════════════════════════════════════════════════════
//  持久化键（原样迁出）
// ═══════════════════════════════════════════════════════════════

private const val PREFS_NAME = "playground"
private const val KEY_HIGH_SCORE = "glyph_storm_high_score"
private const val KEY_TOTAL_GAMES = "glyph_storm_total_games"
private const val KEY_TOTAL_WORDS = "glyph_storm_total_words"
private const val KEY_BEST_COMBO = "glyph_storm_best_combo"
