package com.apex.agent.ui.screen.memory.profile

import kotlinx.serialization.Serializable

// ─────────────────────────────────────────────────────────────────────────────
// 用户画像 —— 数据模型与纯函数（零 Android / Compose 依赖，JVM 可直测）
//
// 定位：区别于聊天事实账本（ChatFact，对话内容层面的自动沉淀），画像
// 回答「这个用户是谁」——跨会话长期稳定的五维度结构化特征（技术栈 /
// 编码风格 / 偏好 / 关注领域 / 工作习惯），由两条途径写入：
//  1. 「从编码对话提炼」—— ProfileDistiller 扫描编码会话存档，LLM 结构
//     化蒸馏（更新优先 + 写入门禁）；
//  2. 手动添加 / 编辑（记忆页画像分区）。
//
// 消费：CodeViewModel 发送路径按置信度取 Top-N 注入编码会话上下文
//（additionalSystemContext 的 sessionExtras 通道，与角色经验卡同位）。
// ─────────────────────────────────────────────────────────────────────────────

/** 画像维度（五维固定序 —— 分组展示与注入都以它为准）。 */
enum class ProfileAspect(val key: String) {
    TECH_STACK("tech-stack"),
    CODING_STYLE("coding-style"),
    PREFERENCES("preferences"),
    DOMAINS("domains"),
    HABITS("habits");

    companion object {
        /** key 容错解析（大小写 / 空白 / 连字符变体归一；未知 → null）。 */
        fun fromKey(raw: String?): ProfileAspect? {
            val normalized = raw?.trim()?.lowercase()?.replace('_', '-') ?: return null
            return entries.firstOrNull { it.key == normalized }
        }
    }
}

/**
 * 单条画像条目。
 *
 * @param content 第三人称陈述，建议 ≤ 40 字（超长由蒸馏门禁截断）
 * @param confidence 置信度 0.3 ~ 1.0（蒸馏钳制；手动录入默认 1.0）
 * @param evidence 来源摘要（蒸馏时来自对话，≤ 20 字；手动可为空）
 * @param source distilled（AI 提炼）| manual（用户手录）
 */
@Serializable
data class UserProfileItem(
    val id: String,
    val aspect: String,
    val content: String,
    val confidence: Float,
    val evidence: String? = null,
    val source: String = SOURCE_DISTILLED,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
) {
    companion object {
        const val SOURCE_DISTILLED = "distilled"
        const val SOURCE_MANUAL = "manual"
    }
}

/** 画像分区的一个展示条目（一维度一卡，条目按置信度降序）。 */
data class ProfileAspectEntry(
    val aspect: ProfileAspect,
    val items: List<UserProfileItem>,
)

// ═══ 蒸馏协议（LLM 输出形状 —— 防御式解析的契约层）════════════════════════

/** 单个提炼动作：new（全新条目）| update（演进既有条目，old 逐字复制）。 */
@Serializable
data class DistillAction(
    val op: String = "",
    val aspect: String = "",
    val content: String = "",
    val confidence: Float = 0.5f,
    val evidence: String? = null,
    val old: String? = null,
)

/** 蒸馏响应载荷：skip（无信号）或 actions 列表。 */
@Serializable
data class DistillPayload(
    val skip: Boolean = false,
    val actions: List<DistillAction> = emptyList(),
)

/** 蒸馏落账报告（VM 转提示文案；测试断言口径）。 */
data class DistillReport(
    val added: Int = 0,
    val updated: Int = 0,
    val skipped: Int = 0,
    /** LLM 无有效输出（skip / 解析失败 / 空响应）。 */
    val noSignal: Boolean = false,
)

// ═══ 展示与注入纯函数 ═══════════════════════════════════════════════════════

/**
 * 全量条目 → 分维度展示条目（固定五维序，空维度不占位 —— 空态由分区
 * 整体文案表达，与 toChatMemoryEntries 同款口径）。
 */
fun List<UserProfileItem>.toProfileAspectEntries(): List<ProfileAspectEntry> =
    ProfileAspect.entries.mapNotNull { aspect ->
        filter { ProfileAspect.fromKey(it.aspect) == aspect }
            .sortedByDescending { it.confidence }
            .takeIf { it.isNotEmpty() }
            ?.let { ProfileAspectEntry(aspect, it) }
    }

/** 注入上限（编码会话每轮携带的画像条数 —— 与角色经验卡 top-3 同量级）。 */
const val PROFILE_INJECT_LIMIT = 8

/** 注入取条：全量按置信度降序取 Top [PROFILE_INJECT_LIMIT]。 */
fun List<UserProfileItem>.topForInjection(): List<UserProfileItem> =
    sortedByDescending { it.confidence }.take(PROFILE_INJECT_LIMIT)

/**
 * 注入段取词参数（#776：注入段随应用语言 —— VM 层经 LanguageManager 解析后
 * 传入，本文件保持零 Android 依赖、JVM 可直测）。
 *
 * @param heading 段标题行（Markdown 二级标题）
 * @param intro 段首说明（画像用途与冲突裁决规则）
 * @param lineFormat 条目行模板：%1$s = 维度标签、%2$s = 条目内容、
 *   %3$d = 置信度百分比整数
 * @param aspectLabel 维度 → 展示标签（注入段与记忆页徽章同词）
 */
data class ProfileInjectionStrings(
    val heading: String,
    val intro: String,
    val lineFormat: String,
    val aspectLabel: (ProfileAspect) -> String,
)

/**
 * 条目 → 编码会话注入段（additionalSystemContext 通道）。
 *
 * 空列表返回 null（调用方据此跳过 —— 没有画像时不注入空段）；
 * 文案由 [strings] 传入（调用方按当前语言解析资源）。
 */
fun List<UserProfileItem>.toSystemContextSection(
    strings: ProfileInjectionStrings
): String? {
    if (isEmpty()) return null
    val lines = map { item ->
        val aspect = ProfileAspect.fromKey(item.aspect)
        val label = aspect?.let(strings.aspectLabel) ?: item.aspect
        // 显式 Locale.US：防区域化数字漂移（与 ClaudePackImport #454 同款纪律）。
        java.util.Locale.US.format(
            strings.lineFormat,
            label,
            item.content,
            (item.confidence * 100).toInt()
        )
    }
    return buildString {
        appendLine(strings.heading)
        appendLine(strings.intro)
        lines.forEach { appendLine(it) }
    }.trimEnd()
}

// ═══ LLM 输出容错解析 ══════════════════════════════════════════════════════

/**
 * 从 LLM 原始输出提取 JSON 对象文本（剥 Markdown 围栏 / 前后废话 /
 * 找首个花括号平衡块）。找不到平衡块返回 null —— 调用方按无信号处理。
 */
fun extractJsonObject(raw: String): String? {
    var text = raw.trim()
    // 剥代码围栏（json 标记或裸围栏）。
    if (text.startsWith("```")) {
        text = text.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
        val fenceEnd = text.lastIndexOf("```")
        if (fenceEnd >= 0) text = text.substring(0, fenceEnd)
        text = text.trim()
    }
    val start = text.indexOf('{')
    if (start < 0) return null
    var depth = 0
    var inString = false
    var escaped = false
    for (i in start until text.length) {
        val c = text[i]
        when {
            escaped -> escaped = false
            inString -> when (c) {
                '\\' -> escaped = true
                '"' -> inString = false
            }
            c == '"' -> inString = true
            c == '{' -> depth++
            c == '}' -> {
                depth--
                if (depth == 0) return text.substring(start, i + 1)
            }
        }
    }
    return null
}
