package com.farid.websitebuilder.chat

/**
 * Pure Kotlin unified line diff helper for showing concise red/green
 * changes in chat action history cards after file mutations.
 */
data class CodeDiffResult(
    val unified: String,
    val addedLines: Int,
    val removedLines: Int,
)

object CodeDiff {
    const val MAX_SOURCE_CHARS: Int = 256_000
    const val MAX_LINE_DP: Int = 1_200
    const val MAX_DP_CELLS: Int = 400_000
    const val MAX_OUTPUT_CHARS: Int = 2_000

    private enum class Op { EQUAL, DEL, ADD }

    private data class DiffLine(
        val op: Op,
        val text: String,
        val oldLine: Int,
        val newLine: Int,
    )

    fun compute(
        path: String,
        before: String,
        after: String,
        maxLines: Int = 48,
        contextLines: Int = 2,
    ): CodeDiffResult {
        val cleanPath = path.trim().replace('\\', '/')
        if (cleanPath.isBlank() || ProjectFiles.isSecretPath(cleanPath)) {
            return CodeDiffResult("", 0, 0)
        }
        val normBefore = before.replace("\r\n", "\n").replace('\r', '\n')
        val normAfter = after.replace("\r\n", "\n").replace('\r', '\n')
        if (normBefore == normAfter) {
            return CodeDiffResult("", 0, 0)
        }
        if ('\u0000' in normBefore || '\u0000' in normAfter ||
            normBefore.length > MAX_SOURCE_CHARS ||
            normAfter.length > MAX_SOURCE_CHARS
        ) {
            val summary = buildString {
                append("--- a/").append(cleanPath).append('\n')
                append("+++ b/").append(cleanPath).append('\n')
                append("@@ binary or large file (")
                append(normBefore.length).append(" -> ")
                append(normAfter.length).append(" chars) @@")
            }
            return CodeDiffResult(
                unified = AgentToolPolicy.redactSecrets(summary)
                    .take(MAX_OUTPUT_CHARS),
                addedLines = 0,
                removedLines = 0,
            )
        }

        val beforeLines = splitLines(normBefore)
        val afterLines = splitLines(normAfter)
        val ops = buildDiffOps(beforeLines, afterLines)
        val addedTotal = ops.count { it.op == Op.ADD }
        val removedTotal = ops.count { it.op == Op.DEL }
        if (addedTotal == 0 && removedTotal == 0) {
            return CodeDiffResult("", 0, 0)
        }

        val changeIndices = ops.indices.filter { ops[it].op != Op.EQUAL }
        val hunks = mutableListOf<List<String>>()
        var idxCursor = 0
        while (idxCursor < changeIndices.size) {
            val startChange = changeIndices[idxCursor]
            val hunkStart = (startChange - contextLines).coerceAtLeast(0)
            var endChange = startChange
            while (idxCursor + 1 < changeIndices.size &&
                changeIndices[idxCursor + 1] - endChange <= contextLines * 2 + 1
            ) {
                idxCursor++
                endChange = changeIndices[idxCursor]
            }
            val hunkEnd = (endChange + contextLines).coerceAtMost(ops.lastIndex)
            val slice = ops.subList(hunkStart, hunkEnd + 1)
            val oldCount = slice.count { it.op != Op.ADD }
            val newCount = slice.count { it.op != Op.DEL }
            val oldStart = if (oldCount == 0) {
                (slice.firstOrNull { it.op != Op.ADD }?.oldLine ?: slice.first().oldLine)
            } else {
                slice.first { it.op != Op.ADD }.oldLine
            }
            val newStart = if (newCount == 0) {
                (slice.firstOrNull { it.op != Op.DEL }?.newLine ?: slice.first().newLine)
            } else {
                slice.first { it.op != Op.DEL }.newLine
            }
            val hunkLines = ArrayList<String>(slice.size + 1)
            hunkLines.add("@@ -$oldStart,$oldCount +$newStart,$newCount @@")
            for (line in slice) {
                val prefix = when (line.op) {
                    Op.EQUAL -> " "
                    Op.DEL -> "-"
                    Op.ADD -> "+"
                }
                hunkLines.add(prefix + line.text)
            }
            hunks.add(hunkLines)
            idxCursor++
        }

        val bodyLines = ArrayList<String>()
        bodyLines.add("--- a/$cleanPath")
        bodyLines.add("+++ b/$cleanPath")
        for (hunk in hunks) {
            bodyLines.addAll(hunk)
        }
        val cappedMax = maxLines.coerceAtLeast(6)
        val rendered = if (bodyLines.size > cappedMax) {
            bodyLines.take(cappedMax - 1) +
                "... (truncated, +$addedTotal/-$removedTotal lines total)"
        } else {
            bodyLines
        }
        val unified = AgentToolPolicy.redactSecrets(rendered.joinToString("\n"))
            .take(MAX_OUTPUT_CHARS)
        return CodeDiffResult(
            unified = unified,
            addedLines = addedTotal,
            removedLines = removedTotal,
        )
    }

    private fun splitLines(text: String): List<String> =
        if (text.isEmpty()) emptyList() else text.split('\n')

    private fun buildDiffOps(
        before: List<String>,
        after: List<String>,
    ): List<DiffLine> {
        var prefix = 0
        val minSize = minOf(before.size, after.size)
        while (prefix < minSize && before[prefix] == after[prefix]) {
            prefix++
        }
        var suffix = 0
        while (suffix < minSize - prefix &&
            before[before.lastIndex - suffix] == after[after.lastIndex - suffix]
        ) {
            suffix++
        }

        val ops = ArrayList<DiffLine>(before.size + after.size)
        for (i in 0 until prefix) {
            ops.add(DiffLine(Op.EQUAL, before[i], i + 1, i + 1))
        }

        val midBefore = before.subList(prefix, before.size - suffix)
        val midAfter = after.subList(prefix, after.size - suffix)
        val m = midBefore.size
        val n = midAfter.size

        if (m == 0) {
            for (j in 0 until n) {
                ops.add(
                    DiffLine(
                        Op.ADD,
                        midAfter[j],
                        prefix,
                        prefix + j + 1,
                    ),
                )
            }
        } else if (n == 0) {
            for (i in 0 until m) {
                ops.add(
                    DiffLine(
                        Op.DEL,
                        midBefore[i],
                        prefix + i + 1,
                        prefix,
                    ),
                )
            }
        } else if (m <= MAX_LINE_DP && n <= MAX_LINE_DP && m * n <= MAX_DP_CELLS) {
            val dp = Array(m + 1) { IntArray(n + 1) }
            for (i in m - 1 downTo 0) {
                for (j in n - 1 downTo 0) {
                    dp[i][j] = if (midBefore[i] == midAfter[j]) {
                        dp[i + 1][j + 1] + 1
                    } else {
                        maxOf(dp[i + 1][j], dp[i][j + 1])
                    }
                }
            }
            var i = 0
            var j = 0
            while (i < m && j < n) {
                when {
                    midBefore[i] == midAfter[j] -> {
                        ops.add(
                            DiffLine(
                                Op.EQUAL,
                                midBefore[i],
                                prefix + i + 1,
                                prefix + j + 1,
                            ),
                        )
                        i++
                        j++
                    }
                    dp[i + 1][j] >= dp[i][j + 1] -> {
                        ops.add(
                            DiffLine(
                                Op.DEL,
                                midBefore[i],
                                prefix + i + 1,
                                prefix + j,
                            ),
                        )
                        i++
                    }
                    else -> {
                        ops.add(
                            DiffLine(
                                Op.ADD,
                                midAfter[j],
                                prefix + i,
                                prefix + j + 1,
                            ),
                        )
                        j++
                    }
                }
            }
            while (i < m) {
                ops.add(
                    DiffLine(
                        Op.DEL,
                        midBefore[i],
                        prefix + i + 1,
                        prefix + j,
                    ),
                )
                i++
            }
            while (j < n) {
                ops.add(
                    DiffLine(
                        Op.ADD,
                        midAfter[j],
                        prefix + i,
                        prefix + j + 1,
                    ),
                )
                j++
            }
        } else {
            for (i in 0 until m) {
                ops.add(
                    DiffLine(
                        Op.DEL,
                        midBefore[i],
                        prefix + i + 1,
                        prefix,
                    ),
                )
            }
            for (j in 0 until n) {
                ops.add(
                    DiffLine(
                        Op.ADD,
                        midAfter[j],
                        prefix + m,
                        prefix + j + 1,
                    ),
                )
            }
        }

        val tailOldStart = before.size - suffix
        val tailNewStart = after.size - suffix
        for (k in 0 until suffix) {
            ops.add(
                DiffLine(
                    Op.EQUAL,
                    before[tailOldStart + k],
                    tailOldStart + k + 1,
                    tailNewStart + k + 1,
                ),
            )
        }
        return ops
    }
}
