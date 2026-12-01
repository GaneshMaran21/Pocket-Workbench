package dev.pocketworkbench.data

import org.json.JSONArray
import org.json.JSONObject

data class CodeChange(
    val path: String,
    val kind: String,
    val diff: String,
    val workspacePath: String? = null,
    val truncated: Boolean = false
)

enum class DiffKind { CONTEXT, ADDED, REMOVED, HEADER }

data class DiffRow(val kind: DiffKind, val text: String, val oldLine: Int? = null, val newLine: Int? = null)

private val hunkPattern = Regex("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*")

private fun contentLines(text: String): List<String> =
    if (text.isEmpty()) emptyList() else text.split('\n').let { if (text.endsWith('\n')) it.dropLast(1) else it }

fun diffRows(change: CodeChange): List<DiffRow> {
    if (change.kind == "add" || change.kind == "delete") {
        return contentLines(change.diff).mapIndexed { index, line ->
            if (change.kind == "add") DiffRow(DiffKind.ADDED, line, newLine = index + 1)
            else DiffRow(DiffKind.REMOVED, line, oldLine = index + 1)
        }
    }
    var oldLine = 0
    var newLine = 0
    var inHunk = false
    return contentLines(change.diff).map { line ->
        val hunk = hunkPattern.matchEntire(line)
        when {
            hunk != null -> {
                oldLine = hunk.groupValues[1].toIntOrNull() ?: 0
                newLine = hunk.groupValues[2].toIntOrNull() ?: 0
                inHunk = true
                DiffRow(DiffKind.HEADER, line)
            }
            line.startsWith("diff --git ") -> {
                inHunk = false
                DiffRow(DiffKind.HEADER, line)
            }
            inHunk && line.startsWith("+") -> DiffRow(DiffKind.ADDED, line.drop(1), newLine = newLine++)
            inHunk && line.startsWith("-") -> DiffRow(DiffKind.REMOVED, line.drop(1), oldLine = oldLine++)
            inHunk && line.startsWith(" ") -> DiffRow(DiffKind.CONTEXT, line.drop(1), oldLine++, newLine++)
            else -> DiffRow(DiffKind.HEADER, line)
        }
    }
}

/** Line-level comparison for unsaved edits. Bound the LCS matrix for large replacements. */
fun localCodeChange(path: String, original: String, edited: String): CodeChange {
    val before = contentLines(original)
    val after = contentLines(edited)
    var prefix = 0
    while (prefix < minOf(before.size, after.size) && before[prefix] == after[prefix]) prefix++
    var suffix = 0
    while (suffix < minOf(before.size, after.size) - prefix &&
        before[before.lastIndex - suffix] == after[after.lastIndex - suffix]) suffix++
    val removed = before.subList(prefix, before.size - suffix)
    val added = after.subList(prefix, after.size - suffix)
    val lines = mutableListOf<String>()
    val contextStart = (prefix - 3).coerceAtLeast(0)
    val trailing = minOf(3, suffix)
    before.subList(contextStart, prefix).forEach { lines += " $it" }
    val matrixSize = (removed.size.toLong() + 1) * (added.size.toLong() + 1)
    if (matrixSize <= 1_000_000) {
        val lcs = Array(removed.size + 1) { IntArray(added.size + 1) }
        for (i in removed.lastIndex downTo 0) for (j in added.lastIndex downTo 0) {
            lcs[i][j] = if (removed[i] == added[j]) 1 + lcs[i + 1][j + 1] else maxOf(lcs[i + 1][j], lcs[i][j + 1])
        }
        var i = 0
        var j = 0
        while (i < removed.size || j < added.size) {
            when {
                i < removed.size && j < added.size && removed[i] == added[j] -> { lines += " " + removed[i]; i++; j++ }
                i < removed.size && (j == added.size || lcs[i + 1][j] >= lcs[i][j + 1]) -> { lines += "-" + removed[i]; i++ }
                else -> { lines += "+" + added[j]; j++ }
            }
        }
    } else {
        removed.forEach { lines += "-$it" }
        added.forEach { lines += "+$it" }
    }
    before.subList(before.size - suffix, before.size - suffix + trailing).forEach { lines += " $it" }
    val oldCount = prefix - contextStart + removed.size + trailing
    val newCount = prefix - contextStart + added.size + trailing
    val oldStart = if (oldCount == 0) contextStart else contextStart + 1
    val newStart = if (newCount == 0) contextStart else contextStart + 1
    val diff = if (original == edited) "" else buildString {
        append("@@ -$oldStart,$oldCount +$newStart,$newCount @@\n")
        append(lines.joinToString("\n"))
        if (original.endsWith('\n') != edited.endsWith('\n')) {
            append("\n\\ End-of-file newline ")
            append(if (edited.endsWith('\n')) "added" else "removed")
        }
    }
    return CodeChange(path, "update", diff, path)
}

fun encodeCodeChanges(changes: List<CodeChange>): JSONArray = JSONArray().apply {
    changes.forEach { change ->
        put(JSONObject().put("path", change.path).put("kind", change.kind).put("diff", change.diff)
            .put("workspacePath", change.workspacePath).put("truncated", change.truncated))
    }
}

fun decodeCodeChanges(items: JSONArray?): List<CodeChange> =
    if (items == null) emptyList() else List(items.length()) { index ->
        val item = items.getJSONObject(index)
        CodeChange(item.getString("path"), item.getString("kind"), item.getString("diff"),
            item.optString("workspacePath").takeIf { it.isNotBlank() && it != "null" }, item.optBoolean("truncated"))
    }
