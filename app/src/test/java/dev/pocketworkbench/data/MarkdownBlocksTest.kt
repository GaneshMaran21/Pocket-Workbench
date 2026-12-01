package dev.pocketworkbench.data

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownBlocksTest {
    @Test fun parsesMarkdownWithoutLosingPlainText() {
        val result = markdownBlocks("# Title\n\nFirst line\nSecond line\n\n- First item\n  1. Child\n> Quote")
        assertEquals(listOf(
            MarkdownBlock.Heading(1, "Title"),
            MarkdownBlock.Paragraph("First line\nSecond line"),
            MarkdownBlock.ListItem("•", "First item", 0),
            MarkdownBlock.ListItem("1.", "Child", 1),
            MarkdownBlock.Quote("Quote")
        ), result)
    }

    @Test fun parsesCompleteAndStreamingTables() {
        val text = "| File | State |\n| --- | :---: |\n| main.kt | Ready |\n| unfinished"
        assertEquals(listOf(
            MarkdownBlock.Table(listOf("File", "State"), listOf(listOf("main.kt", "Ready"))),
            MarkdownBlock.Paragraph("| unfinished")
        ), markdownBlocks(text))
    }
}
