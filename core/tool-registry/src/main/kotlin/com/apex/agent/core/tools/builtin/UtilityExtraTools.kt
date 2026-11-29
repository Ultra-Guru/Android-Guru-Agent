package com.apex.agent.core.tools.builtin

import com.apex.agent.core.tools.ToolArguments
import com.apex.agent.core.tools.ToolCategory
import com.apex.agent.core.tools.ToolErrorCode
import com.apex.agent.core.tools.ToolMetadata
import com.apex.agent.core.tools.ToolResult
import com.apex.agent.core.tools.ToolRisk
import com.apex.agent.core.tools.ToolSchema
import com.apex.agent.core.tools.toolSchema
import java.io.File
import java.security.MessageDigest

/**
 * `FileHash` — streaming hash of a file inside the workspace sandbox.
 *
 * Why: integrity verification ("did this file actually change?", "is the
 * download complete?") without shelling out to `md5sum` — which needs the
 * command gate and isn't available in every execution context. Hashing is
 * a pure read; it should be as cheap as reading a file.
 *
 * Design notes:
 * - **Streaming** — 64 KB chunks via [MessageDigest.update]; the file is
 *   never fully loaded, so multi-hundred-MB media files hash fine.
 * - **Sandbox** — same normalization/traversal rules as the other file
 *   tools ([resolveInRoot]): absolute paths are treated as relative to the
 *   workspace root; `..` escapes are rejected with SANDBOX_VIOLATION.
 * - **Output** — all requested algorithms (up to all four) in one pass,
 *   plus size and mtime, so the model can cite "sha256 + size" pairs.
 */
class FileHashTool(
    /** Workspace root the sandbox enforces (app injects filesDir/workspace). */
    private val rootDir: File
) : BaseTool(
    id = "FileHash",
    name = "File Hash",
    description = """
        Compute MD5/SHA-1/SHA-256/SHA-512 hashes of a workspace file (streaming, one pass for all).
        Input: {"path": "notes/data.json", "algorithm": "sha256"}
        algorithm: md5 | sha1 | sha256 | sha512 | all (default sha256).
        Path is sandboxed to the workspace; traversal (../) is rejected.
        Output: <hex digest>  <path>  (<size> bytes, <algo>)
    """.trimIndent(),
    declaredSchema = toolSchema {
        string("path", required = true, description = "File path inside the workspace sandbox")
        string("algorithm", description = "md5 | sha1 | sha256 | sha512 | all (default sha256)", enumValues = listOf("md5", "sha1", "sha256", "sha512", "all"))
    }
) {
    override fun buildMetadata(): ToolMetadata = ToolMetadata.meta(id) {
        category(ToolCategory.UTILITY)
        risk(ToolRisk.LOW)
        tag("hash", "file", "md5", "sha256", "integrity")
    }

    override suspend fun executeStructured(arguments: String): ToolResult {
        val args = when (val parsed = ToolArguments.of(arguments)) {
            is ToolArguments.ParseOutcome.Ok -> parsed.args
            is ToolArguments.ParseOutcome.Bad -> return parsed.result
        }
        val requested = args.stringWithDefault("algorithm", "sha256").lowercase()
        if (requested !in ALGORITHMS) {
            return ToolResult.invalid("algorithm", "unknown algorithm '$requested'", "use ${ALGORITHMS.joinToString("|")}")
        }

        val path = args.requireString("path")
        val target = resolveInRoot(rootDir, path)
            ?: return ToolResult.sandbox("path escapes the workspace sandbox: '$path'")

        if (!target.exists()) {
            return ToolResult.fail(ToolErrorCode.NOT_FOUND, "no such file: '${target.relativeToOrSelf(rootDir).path}'")
        }
        if (target.isDirectory) {
            return ToolResult.invalid("path", "'$path' is a directory (hash files, not directories)", "list its files first, then hash each")
        }

        val algorithmsToRun = if (requested == "all") listOf("md5", "sha1", "sha256", "sha512") else listOf(requested)
        val digests = algorithmsToRun.associateWith { MessageDigest.getInstance(it) }

        try {
            target.inputStream().use { stream ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    digests.values.forEach { it.update(buffer, 0, read) }
                }
            }
        } catch (e: java.io.IOException) {
            return ToolResult.fail(ToolErrorCode.EXECUTION_FAILED, "cannot read '$path': ${e.message}")
        }

        val size = target.length()
        return ToolResult.ok(
            buildString {
                digests.forEach { (name, digest) ->
                    appendLine("${toHex(digest.digest())}  $path  ($size bytes, $name)")
                }
            }.trimEnd()
        )
    }

    private fun toHex(bytes: ByteArray): String =
        buildString(bytes.size * 2) {
            bytes.forEach { b ->
                append(HEX[(b.toInt() shr 4) and 0x0F])
                append(HEX[b.toInt() and 0x0F])
            }
        }

    /**
     * Sandbox resolution: normalize the path, reject `..` escapes, resolve
     * against [root]. Mirrors the other file tools' contract: absolute
     * paths lose their leading separator and land inside the root.
     */
    private fun resolveInRoot(root: File, path: String): File? {
        val normalized = path.trim().removePrefix("/").replace('\\', '/')
        if (normalized.isBlank()) return null
        val resolved = File(root, normalized).canonicalFile
        val rootCanonical = root.canonicalFile
        if (!resolved.startsWith(rootCanonical)) return null
        return resolved
    }

    private companion object {
        val ALGORITHMS = setOf("md5", "sha1", "sha256", "sha512", "all")
        const val BUFFER_SIZE = 64 * 1024
        const val HEX = "0123456789abcdef"
    }
}
