package dev.pocketworkbench.data

data class MessageBlock(val text: String, val code: Boolean, val language: String = "")

/** Also accepts an unfinished fence while the response is still streaming. */
fun messageBlocks(text: String): List<MessageBlock> {
    val result = mutableListOf<MessageBlock>()
    val lines = StringBuilder()
    var code = false
    var language = ""
    fun flush() {
        if (lines.isNotEmpty()) result += MessageBlock(lines.toString().trimEnd('\n'), code, language)
        lines.setLength(0)
    }
    text.lineSequence().forEach { line ->
        if (line.startsWith("```")) {
            flush()
            if (!code) language = line.removePrefix("```").trim()
            code = !code
        } else lines.append(line).append('\n')
    }
    flush()
    return result
}
