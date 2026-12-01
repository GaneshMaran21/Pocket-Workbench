package dev.pocketworkbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketworkbench.data.MarkdownBlock
import dev.pocketworkbench.data.markdownBlocks

private val inlinePattern = Regex(
    """`([^`\n]+)`|\*\*([^*\n]+)\*\*|__([^_\n]+)__|\*([^*\n]+)\*|(?<!\w)_([^_\n]+)_(?!\w)|~~([^~\n]+)~~|\[([^\]\n]+)]\((https?://[^\s)]+)\)"""
)

private fun inlineMarkdown(text: String, panel: Color, foreground: Color): AnnotatedString = buildAnnotatedString {
    var offset = 0
    for (match in inlinePattern.findAll(text)) {
        append(text.substring(offset, match.range.first))
        val groups = match.groupValues
        when {
            groups[1].isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = panel, fontSize = 13.sp)) { append(groups[1]) }
            groups[2].isNotEmpty() || groups[3].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(groups[2].ifEmpty { groups[3] }) }
            groups[4].isNotEmpty() || groups[5].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(groups[4].ifEmpty { groups[5] }) }
            groups[6].isNotEmpty() -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(groups[6]) }
            groups[7].isNotEmpty() -> {
                val start = length
                append(groups[7])
                addLink(LinkAnnotation.Url(groups[8], TextLinkStyles(style = SpanStyle(color = foreground, textDecoration = TextDecoration.Underline))), start, length)
            }
        }
        offset = match.range.last + 1
    }
    append(text.substring(offset))
}

@Composable
internal fun MarkdownContent(text: String, foreground: Color, muted: Color, panel: Color, line: Color) {
    val blocks = remember(text) { markdownBlocks(text) }
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is MarkdownBlock.Paragraph -> Text(inlineMarkdown(block.text, panel, foreground), fontSize = 15.sp, lineHeight = 24.sp, color = foreground)
                    is MarkdownBlock.Heading -> Text(
                        inlineMarkdown(block.text, panel, foreground),
                        fontSize = when (block.level) { 1 -> 23.sp; 2 -> 20.sp; else -> 17.sp },
                        fontWeight = FontWeight.SemiBold, color = foreground,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    is MarkdownBlock.ListItem -> Row(Modifier.fillMaxWidth().padding(start = (block.depth * 14).dp)) {
                        Text(block.marker, color = muted, fontSize = 15.sp, lineHeight = 24.sp, modifier = Modifier.widthIn(min = 24.dp).padding(end = 8.dp))
                        Text(inlineMarkdown(block.text, panel, foreground), fontSize = 15.sp, lineHeight = 24.sp, color = foreground, modifier = Modifier.weight(1f))
                    }
                    is MarkdownBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                        Box(Modifier.fillMaxHeight().width(3.dp).background(line))
                        Text(inlineMarkdown(block.text, panel, foreground), color = muted, fontSize = 15.sp, lineHeight = 23.sp, modifier = Modifier.padding(start = 12.dp))
                    }
                    is MarkdownBlock.Table -> MarkdownTable(block, foreground, panel, line)
                    MarkdownBlock.Divider -> HorizontalDivider(color = line)
                }
            }
        }
    }
}

@Composable
private fun MarkdownTable(table: MarkdownBlock.Table, foreground: Color, panel: Color, line: Color) {
    Surface(border = BorderStroke(1.dp, line), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.horizontalScroll(rememberScrollState())) {
            (listOf(table.header) + table.rows).forEachIndexed { rowIndex, row ->
                Row(Modifier.then(if (rowIndex == 0) Modifier.background(panel) else Modifier)) {
                    row.forEach { cell ->
                        Text(inlineMarkdown(cell, panel, foreground), color = foreground, fontSize = 13.sp, lineHeight = 19.sp,
                            fontWeight = if (rowIndex == 0) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.width(148.dp).padding(10.dp))
                    }
                }
                if (rowIndex < table.rows.size) HorizontalDivider(color = line)
            }
        }
    }
}
