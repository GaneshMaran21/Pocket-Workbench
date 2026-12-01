package dev.pocketworkbench.data

sealed interface MarkdownBlock {
    data class Paragraph(val text: String) : MarkdownBlock
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class ListItem(val marker: String, val text: String, val depth: Int) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class Table(val header: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data object Divider : MarkdownBlock
}

private val headingPattern = Regex("^(#{1,6})\\s+(.+)$")
private val listPattern = Regex("^(\\s*)([-*+]|\\d+[.)])\\s+(.+)$")
private val separatorPattern = Regex("^:?-{3,}:?$")

private fun tableCells(line: String): List<String> =
    line.trim().removePrefix("|").removeSuffix("|").split(Regex("(?<!\\\\)\\|")).map {
        it.trim().replace("\\|", "|")
    }

fun markdownBlocks(text: String): List<MarkdownBlock> {
    val lines = text.lines()
    val result = mutableListOf<MarkdownBlock>()
    val paragraph = mutableListOf<String>()
    fun flush() {
        if (paragraph.isNotEmpty()) {
            result += MarkdownBlock.Paragraph(paragraph.joinToString("\n"))
            paragraph.clear()
        }
    }
    var index = 0
    while (index < lines.size) {
        val line = lines[index]
        val heading = headingPattern.matchEntire(line)
        val list = listPattern.matchEntire(line)
        val cells = if ('|' in line) tableCells(line) else emptyList()
        val separator = lines.getOrNull(index + 1)?.let(::tableCells).orEmpty()
        when {
            line.isBlank() -> flush()
            cells.size > 1 && separator.size == cells.size && separator.all { separatorPattern.matches(it) } -> {
                flush()
                index += 2
                val rows = mutableListOf<List<String>>()
                while (index < lines.size && '|' in lines[index] && lines[index].isNotBlank()) {
                    val row = tableCells(lines[index])
                    if (row.size != cells.size) break
                    rows += row
                    index++
                }
                result += MarkdownBlock.Table(cells, rows)
                continue
            }
            heading != null -> {
                flush()
                result += MarkdownBlock.Heading(heading.groupValues[1].length, heading.groupValues[2])
            }
            Regex("^\\s*([-*_])(?:\\s*\\1){2,}\\s*$").matches(line) -> {
                flush()
                result += MarkdownBlock.Divider
            }
            list != null -> {
                flush()
                val marker = list.groupValues[2]
                result += MarkdownBlock.ListItem(if (marker.length == 1) "•" else marker, list.groupValues[3], (list.groupValues[1].length / 2).coerceAtMost(4))
            }
            line.trimStart().startsWith(">") -> {
                flush()
                result += MarkdownBlock.Quote(line.trimStart().removePrefix(">").trimStart())
            }
            else -> paragraph += line
        }
        index++
    }
    flush()
    return result
}
