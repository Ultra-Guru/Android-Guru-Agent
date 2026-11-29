package com.apex.agent.ui.screen.code.longtask

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.apex.agent.R
import com.apex.agent.core.code.longtask.LongTaskRecord
import com.apex.agent.core.code.longtask.LongTaskStatus
import com.apex.agent.core.logging.AppLogger
import com.apex.agent.core.logging.LogCategory
import com.apex.agent.ui.language.LanguageManager
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ═════════════════════════════════════════════════════════════════════════════
 *  #184：长任务记录导出/分享 —— JSON 原样导出 + Markdown 运行报告
 * ═════════════════════════════════════════════════════════════════════════════
 *
 * LongTaskRecord 结构完整（目标/统计/文件集/检查点/todo 快照/模板来源），
 * 双格式导出：
 *  - **JSON**：记录原样序列化（备份/跨设备导入/程序化分析）；
 *  - **Markdown**：给人看的运行报告（目标 → 进度时间线 → 改动文件 →
 *    工具用量 → 结论）—— 复盘文档直接可贴。
 *
 * 落点：`filesDir/exports/`（FileProvider files-path 已覆盖）→ 系统分享
 * 面板（ACTION_SEND）。文件名带任务 id 前缀（多次导出不互相覆盖，幂等）。
 * 防御式 IO：全部折叠 null，失败只留痕不抛（导出是增益路径）。
 */
object LongTaskExporter {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    /** 时间戳格式（文件名安全：无冒号）。 */
    private val fileTimeFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    /** 可读时间格式（报告正文）。 */
    private val reportTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    /** 导出产物（两格式同批产出，一次分享动作）。 */
    data class ExportResult(val jsonFile: File, val markdownFile: File) {
        val sizeBytes: Long get() = jsonFile.length() + markdownFile.length()
    }

    /**
     * 导出单条记录（JSON + Markdown 双格式）。
     * 返回 null = 落盘失败（磁盘满/IO 异常 —— 已留痕，调用方给 Toast 兜底）。
     * #776：Markdown 运行报告文案随应用语言（[lang] 取词，资源住
     * strings_shared_extras.xml，导出报告即当前语言）。
     */
    fun export(
        context: Context,
        lang: LanguageManager,
        record: LongTaskRecord
    ): ExportResult? = runCatching {
        val dir = File(context.filesDir, "exports").apply { mkdirs() }
        val stamp = fileTimeFmt.format(Date(record.createdAt))
        val safeId = record.id.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)

        val jsonFile = File(dir, "longtask_${safeId}_$stamp.json")
        jsonFile.writeText(json.encodeToString(LongTaskRecord.serializer(), record))

        val mdFile = File(dir, "longtask_${safeId}_$stamp.md")
        mdFile.writeText(buildMarkdown(lang, record))

        ExportResult(jsonFile, mdFile)
    }.onFailure { e ->
        AppLogger.instance.warn(
            LogCategory.SYSTEM, "LongTaskExporter", "export failed (task=${record.id}): ${e.message}"
        )
    }.getOrNull()

    /**
     * 拉起系统分享面板（两格式一次分享 —— ACTION_SEND_MULTIPLE）。
     * 单格式兜底：多文件分享被拒（极旧 ROM）时退回首个 JSON。
     */
    fun share(context: Context, result: ExportResult): Boolean = runCatching {
        val uris = listOf(result.jsonFile, result.markdownFile)
            .map { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) }
        val intent = if (uris.size > 1) {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "application/octet-stream"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
        }.apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // NEW_TASK：调用方 context 类型不可约束（ViewModel 扩展可从任意
        // Context 传入），非 Activity context 不加 flag 会抛
        // AndroidRuntimeException——与 StorageViewModel/UsageDashboard 同款。
        context.startActivity(
            Intent.createChooser(intent, result.markdownFile.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.onFailure { e ->
        AppLogger.instance.warn(
            LogCategory.SYSTEM, "LongTaskExporter", "share launch failed: ${e.message}"
        )
    }.getOrDefault(false)

    // ── Markdown 运行报告 ─────────────────────────────────────────────────

    /**
     * 报告结构：元信息 → 目标 → 结论/错误 → 时间线 → todo 终态 → 改动文件 → 工具用量。
     * #776：模板与标签全部资源化（lang 按当前语言取词），报告双语。
     */
    internal fun buildMarkdown(lang: LanguageManager, record: LongTaskRecord): String = buildString {
        fun s(resId: Int): String = lang.getString(resId)
        fun f(resId: Int, vararg args: Any): String = lang.getString(resId, *args)

        appendLine(f(R.string.longtask_report_title_fmt, record.title))
        appendLine()
        appendLine(f(R.string.longtask_report_exported_by_fmt, reportTimeFmt.format(Date(record.updatedAt))))
        appendLine()
        appendLine(s(R.string.longtask_report_meta_heading))
        appendLine()
        appendLine(s(R.string.longtask_report_meta_table_header))
        appendLine("| --- | --- |")
        appendLine(f(R.string.longtask_report_meta_task_id_fmt, record.id))
        appendLine(f(R.string.longtask_report_meta_workspace_fmt, record.workspaceName, record.workspaceId))
        appendLine(f(R.string.longtask_report_meta_status_fmt, statusLabel(lang, record.status)))
        appendLine(f(R.string.longtask_report_meta_thinking_fmt, record.thinkingLevel))
        appendLine(f(R.string.longtask_report_meta_mode_fmt, record.agentMode))
        record.parentTaskId?.let {
            appendLine(f(R.string.longtask_report_meta_copied_from_fmt, it, record.copyCount))
        }
        appendLine(f(R.string.longtask_report_meta_iterations_fmt, record.iterations))
        appendLine(f(R.string.longtask_report_meta_tool_calls_fmt, record.toolCalls))
        appendLine(f(R.string.longtask_report_meta_duration_fmt, formatDuration(record.durationMs)))
        appendLine()
        appendLine(s(R.string.longtask_report_goal_heading))
        appendLine()
        appendLine("```")
        appendLine(record.goal)
        appendLine("```")
        appendLine()
        record.summary?.let { txt ->
            appendLine(s(R.string.longtask_report_summary_heading))
            appendLine()
            appendLine(txt)
            appendLine()
        }
        record.errorMessage?.let { err ->
            appendLine(s(R.string.longtask_report_error_heading))
            appendLine()
            appendLine("```")
            appendLine(err)
            appendLine("```")
            appendLine()
        }
        if (record.todoSnapshot.isNotEmpty()) {
            appendLine(s(R.string.longtask_report_todo_heading))
            appendLine()
            record.todoSnapshot.forEach { appendLine("- $it") }
            appendLine()
        }
        if (record.filesTouched.isNotEmpty()) {
            appendLine(f(R.string.longtask_report_files_heading_fmt, record.filesTouched.size))
            appendLine()
            record.filesTouched.forEach { appendLine("- `$it`") }
            appendLine()
        }
        if (record.toolsUsed.isNotEmpty()) {
            appendLine(s(R.string.longtask_report_tools_heading))
            appendLine()
            appendLine(s(R.string.longtask_report_tools_table_header))
            appendLine("| --- | --- |")
            record.toolsUsed.entries
                .sortedByDescending { it.value }
                .forEach { (tool, n) -> appendLine("| `$tool` | $n |") }
            appendLine()
        }
        if (record.checkpoints.isNotEmpty()) {
            appendLine(f(R.string.longtask_report_checkpoints_heading_fmt, record.checkpoints.size))
            appendLine()
            record.checkpoints.forEach { cp ->
                appendLine(
                    f(
                        R.string.longtask_report_checkpoint_fmt,
                        cp.id,
                        cp.atIteration,
                        reportTimeFmt.format(Date(cp.timestamp)),
                        cp.toolCallCount,
                        cp.filesTouchedCount
                    )
                )
            }
            appendLine()
        }
    }

    private fun statusLabel(lang: LanguageManager, status: LongTaskStatus): String = when (status) {
        LongTaskStatus.RUNNING -> lang.getString(R.string.longtask_report_status_running)
        LongTaskStatus.COMPLETED -> lang.getString(R.string.longtask_report_status_completed)
        LongTaskStatus.ABORTED -> lang.getString(R.string.longtask_report_status_aborted)
        LongTaskStatus.FAILED -> lang.getString(R.string.longtask_report_status_failed)
    }

    private fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m${s % 60}s"
            else -> "${s / 3600}h${(s % 3600) / 60}m"
        }
    }
}
