package com.apex.agent.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import coil.compose.AsyncImage
import com.apex.agent.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.apex.agent.ui.theme.AppAlpha

/** Markdown 重解析合窗（毫秒）：流式 token 风暴下窗口内的变更塌缩为一次解析。 */
private const val MARKDOWN_PARSE_DEBOUNCE_MS = 50L

/**
 * 聊天气泡内联 Markdown 渲染器。
 * 终端原生审美：行内代码用等宽 + 强调色弱底，代码块用独立深色容器 + 语言标签 + 复制。
 *
 * 多模态输出：模型生成的图片（![alt](url)）用 Coil 渲染，点击进
 * [ImageLightbox]；视频（<video src> / 视频扩展名 URL）渲染为视频卡
 * （外部播放器打开）；流式未闭合的媒体语法渲染为"接收中"占位卡。
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    onImageClick: (String) -> Unit = {},
    onLinkClick: ((String) -> Unit)? = null
) {
    // perf-anr-20261115：parseMarkdown 是超线性 CPU 活（逐行 trim + 多 Regex
    // 全文扫描），原先在主线程 remember 内同步执行 —— 长任务流式期间全量
    // 文本逐 token 重解析，真机实测 88s 进程寿命主线程烧 85s CPU → input
    // dispatch ANR → 进程被杀（用户感知为"闪退"；重进后首帧重解析同一全
    // 文再次 ANR，故"重进仍闪退"）。修复 = 解析迁 Default 线程 + 合窗。
    //
    // 真机 P1 修复（流式正文防抖饿死）：此前用 produceState(key = markdown) ——
    // 每个 token 到达都取消上一个「delay(50ms) + 解析」并**重置为空列表**；
    // token 间隔 < 50ms + 解析耗时时永远解析不完：最终回答阶段正文整段不出、
    // 只剩光标闪，结束才整块弹出（观感 = 卡死）；滚动回看时气泡还会先空白 50ms。
    // 现改为「常驻 worker + 合流通道」：解析不随内容变化取消，只对最新全文
    // 解析；旧结果保持显示直到新结果就绪。
    val parseRequests = remember { Channel<String>(Channel.CONFLATED) }
    var nodes by remember { mutableStateOf<List<MarkdownNode>>(emptyList()) }
    LaunchedEffect(markdown) { parseRequests.trySend(markdown) }
    LaunchedEffect(Unit) {
        for (text in parseRequests) {
            delay(MARKDOWN_PARSE_DEBOUNCE_MS)
            nodes = withContext(Dispatchers.Default) { parseMarkdown(text) }
        }
    }
    Column(modifier = modifier.fillMaxWidth()) {
        nodes.forEach { node ->
            when (node) {
                is MarkdownNode.Paragraph -> {
                    // perf-20261114：行内构建记忆化 —— 旧实现每次重组都重建
                    // AnnotatedString（流式期间同卡其它段落/父级任何重组都会
                    // 连带重建全部段落的行内样式串）。键 = 段落内容 + 主题色，
                    // 未变段落零重建。
                    val codeBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = AppAlpha.SURFACE_SOFT)
                    val codeFg = MaterialTheme.colorScheme.onPrimaryContainer
                    val linkColor = MaterialTheme.colorScheme.primary
                    val boldColor = MaterialTheme.colorScheme.onSurface
                    val annotated = remember(
                        node.segments, codeBg, codeFg, linkColor, boldColor
                    ) {
                        buildInline(node.segments, codeBg, codeFg, linkColor, boldColor)
                    }
                    var textLayout by remember(annotated) { mutableStateOf<TextLayoutResult?>(null) }
                    val context = LocalContext.current
                    // #780：链接打开反馈走统一 Snackbar（不再旁路 Toast）
                    val feedback = LocalFeedbackController.current
                    Text(
                        text = annotated,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        onTextLayout = { textLayout = it },
                        modifier = Modifier
                            .padding(vertical = 2.dp)
                            .pointerInput(annotated) {
                                detectTapGestures { pos ->
                                    textLayout?.let { layout ->
                                        val offset = layout.getOffsetForPosition(pos)
                                        annotated.getStringAnnotations("URL", offset, offset)
                                            .firstOrNull()
                                            ?.let { annotation ->
                                                val handler = onLinkClick
                                                    ?: { url: String -> FileOpener.openUrl(context, url, feedback) }
                                                handler(annotation.item)
                                            }
                                    }
                                }
                            }
                    )
                }
                is MarkdownNode.Heading -> {
                    val style = when (node.level) {
                        1 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.labelLarge
                    }
                    Text(
                        text = node.text,
                        style = style,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                    )
                }
                is MarkdownNode.BulletItem -> {
                    Row(
                        modifier = Modifier.padding(vertical = 1.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = node.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                is MarkdownNode.OrderedItem -> {
                    Row(
                        modifier = Modifier.padding(vertical = 1.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "${node.index}.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = node.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                is MarkdownNode.CodeBlock -> {
                    Spacer(modifier = Modifier.height(4.dp))
                    CodeBlock(lang = node.lang, code = node.code)
                    Spacer(modifier = Modifier.height(4.dp))
                }
                is MarkdownNode.Image -> {
                    Spacer(modifier = Modifier.height(4.dp))
                    MarkdownImage(alt = node.alt, url = node.url, onImageClick = onImageClick)
                    Spacer(modifier = Modifier.height(4.dp))
                }
                is MarkdownNode.Video -> {
                    Spacer(modifier = Modifier.height(4.dp))
                    VideoCard(url = node.url)
                    Spacer(modifier = Modifier.height(4.dp))
                }
                is MarkdownNode.PendingMedia -> {
                    Spacer(modifier = Modifier.height(4.dp))
                    PendingMediaCard()
                    Spacer(modifier = Modifier.height(4.dp))
                }
            }
        }
    }
}

/**
 * 行内片段 → AnnotatedString（纯函数，perf-20261114 起由调用方 remember）。
 * 行内代码用等宽+强调色弱底 span；链接带下划线 + "URL" annotation（点击命中）。
 */
private fun buildInline(
    segments: List<InlineSegment>,
    codeBg: Color,
    codeFg: Color,
    linkColor: Color,
    boldColor: Color
): AnnotatedString {
    return buildAnnotatedString {
        segments.forEach { seg ->
            when (seg) {
                is InlineSegment.Text -> append(seg.text)
                is InlineSegment.Code -> withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBg,
                        color = codeFg
                    )
                ) { append(" ${seg.text} ") }

                is InlineSegment.Bold -> withStyle(
                    SpanStyle(fontWeight = FontWeight.Bold, color = boldColor)
                ) { append(seg.text) }

                is InlineSegment.Link -> {
                    pushStringAnnotation("URL", seg.url)
                    withStyle(
                        SpanStyle(
                            color = linkColor,
                            textDecoration = TextDecoration.Underline
                        )
                    ) { append(seg.text) }
                    pop()
                }
            }
        }
    }
}

/**
 * Markdown 图片：Coil 异步加载（https / data: URI 均支持），
 * 加载中显示占位色块（高度下限避免布局跳动），点击进 Lightbox。
 */
@Composable
private fun MarkdownImage(alt: String, url: String, onImageClick: (String) -> Unit) {
    AsyncImage(
        model = url,
        contentDescription = alt,
        contentScale = ContentScale.Fit,
        placeholder = ColorPainter(MaterialTheme.colorScheme.surfaceContainerHigh),
        error = ColorPainter(MaterialTheme.colorScheme.surfaceContainerHighest),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 96.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable { onImageClick(url) }
    )
}

/**
 * 视频卡：应用内无视频播放器（Compose VideoElement 不可用），以卡片 +
 * 播放按钮呈现，点击唤起外部播放器（ACTION_VIEW，http URL 直开；
 * 本地路径经 FileOpener FileProvider 打开）。
 */
@Composable
private fun VideoCard(url: String) {
    val context = LocalContext.current
    // #780：打开反馈走统一 Snackbar（不再旁路 Toast）
    val feedback = LocalFeedbackController.current
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawRoundRect(
                    color = borderColor,
                    style = Stroke(width = 1.dp.toPx()),
                    cornerRadius = CornerRadius(12.dp.toPx())
                )
            }
            .clickable {
                if (url.startsWith("http")) FileOpener.openUrl(context, url, feedback)
                else FileOpener.openFile(context, url, "video/mp4", feedback)
            }
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(110.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(48.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            // #280：硬编码中文收编 R.string（原 "播放视频"）
                            contentDescription = stringResource(R.string.chat_cd_play_video),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        // #280：硬编码中文收编 R.string（原 "视频"）
                        text = stringResource(R.string.chat_media_video_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = url,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                // #271：48dp 触区红线（原 36dp，UI-012 同款修复）
                IconButton(
                    onClick = {
                        if (url.startsWith("http")) FileOpener.openUrl(context, url, feedback)
                        else FileOpener.openFile(context, url, "video/mp4", feedback)
                    },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.OpenInNew,
                        // #280：硬编码中文收编 R.string（原 "打开视频"）
                        contentDescription = stringResource(R.string.chat_cd_open_video),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

/** 流式未闭合媒体语法的占位卡：媒体还在生成的途中。 */
@Composable
private fun PendingMediaCard() {
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = AppAlpha.SURFACE_TINT),
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawRoundRect(
                    color = borderColor.copy(alpha = AppAlpha.BORDER_WEAK),
                    style = Stroke(width = 1.dp.toPx()),
                    cornerRadius = CornerRadius(12.dp.toPx())
                )
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Default.SmartToy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Column {
                // #776：媒体占位卡文案收编 R.string（原硬编码中文）
                Text(
                    text = stringResource(R.string.markdown_pending_media_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.markdown_pending_media_subtitle),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

/**
 * 独立代码块：深色容器 + 强调色左条 + 语言标签 + 复制按钮（复制后短暂对勾）。
 */
@Composable
private fun CodeBlock(lang: String, code: String) {
    val clipboardManager = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    val borderColor = MaterialTheme.colorScheme.outlineVariant
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawRoundRect(
                    color = borderColor,
                    style = Stroke(width = 1.dp.toPx()),
                    cornerRadius = CornerRadius(10.dp.toPx())
                )
            }
    ) {
        Column {
            // 顶栏：语言标签 + 复制
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(MaterialTheme.colorScheme.primary)
                )
                Text(
                    text = lang.ifBlank { "code" }.lowercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                // #271：48dp 触区红线（原 28dp，UI-012 同款修复；代码块头部行高略增）
                IconButton(
                    onClick = {
                        clipboardManager.setText(AnnotatedString(code))
                        copied = true
                    },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                        // #280：硬编码中文收编 R.string（原 "已复制"/"复制代码"）
                        contentDescription = if (copied) stringResource(R.string.chat_cd_copied)
                        else stringResource(R.string.chat_cd_copy_code),
                        modifier = Modifier.size(16.dp),
                        tint = if (copied) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 代码主体（等宽 + 横向滚动 + 左侧强调色装饰条）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = AppAlpha.BORDER_WEAK))
                )
                Text(
                    text = code,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                        .horizontalScroll(rememberScrollState())
                )
            }
        }
    }
}
