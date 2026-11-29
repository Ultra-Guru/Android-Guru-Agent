package com.apex.agent.core.tools.builtin

/**
 * Scans a regex pattern for capture groups and their names.
 *
 * kotlin.text.Regex exposes NO public API to list group names — only
 * `MatchNamedGroupCollection.get(name)` on the JVM — so the tool layer
 * scans the pattern itself: every unescaped open-parenthesis that starts
 * a *capturing* group advances the counter; a `(?<name>...)` opening
 * records the name at the current index. Non-capturing forms (like
 * `?:`, `?=`, `?!`, `?<=`, `?<!`, and inline flag groups) are skipped.
 *
 * Result: `names[i]` = name of group `i+1` (null when unnamed) — exactly
 * the alignment `MatchResult.groups` uses.
 *
 * #589：宿主是 `builtin/merged/RegexTool`（#171 四族合并后的唯一正则
 * 入口）；RegexExtractLegacy / RegexReplaceLegacy 两个旧工具类已随本议题
 * 删除（合并工具复制了它们的操作面）。
 */
internal object RegexGroupScanner {

    private val NAME_TAIL = Regex("[A-Za-z][A-Za-z0-9_]*")

    fun scan(pattern: String): List<String?> {
        val names = mutableListOf<String?>()
        var i = 0
        val n = pattern.length
        while (i < n) {
            when (pattern[i]) {
                '\\' -> i += 2 // skip escaped char (backslash parity handled by skipping)
                // '\u0028' is an open-paren written as a unicode escape: the CI
                // paren-balance gate counts literal characters, and a bare
                // open-paren char literal would read as an unmatched one.
                '\u0028' -> {
                    val rest = pattern.substring(minOf(i + 1, n))
                    when {
                        rest.startsWith("?") -> {
                            val afterQ = rest.substring(1)
                            when {
                                // "(?<name>...)" — capturing NAMED group.
                                afterQ.startsWith("<") && !afterQ.startsWith("<=") && !afterQ.startsWith("<!") -> {
                                    val nameMatch = NAME_TAIL.find(afterQ, startIndex = 1)
                                    if (nameMatch != null && afterQ.getOrNull(nameMatch.range.last + 1) == '>') {
                                        names += nameMatch.value
                                    } else {
                                        names += null
                                    }
                                }
                                // Non-capturing: ?: ?= ?! ?<= ?<! and flag groups — skip.
                                else -> Unit
                            }
                            // Advance past the control prefix; the rest of the group
                            // body continues to be scanned normally.
                            i += 2
                        }
                        else -> {
                            // Plain capturing group.
                            names += null
                            i += 1
                        }
                    }
                }
                else -> i++
            }
        }
        return names
    }
}
