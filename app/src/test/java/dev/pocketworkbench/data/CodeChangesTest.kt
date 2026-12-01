package dev.pocketworkbench.data

import org.junit.Assert.*
import org.junit.Test

class CodeChangesTest {
    @Test fun unifiedDiffTracksBothLineNumbers() {
        val change = CodeChange("src/app.kt", "update", "@@ -4,2 +4,3 @@\n context\n-old\n+new\n+extra")
        assertEquals(listOf(
            DiffRow(DiffKind.HEADER, "@@ -4,2 +4,3 @@"),
            DiffRow(DiffKind.CONTEXT, "context", 4, 4),
            DiffRow(DiffKind.REMOVED, "old", 5, null),
            DiffRow(DiffKind.ADDED, "new", null, 5),
            DiffRow(DiffKind.ADDED, "extra", null, 6)
        ), diffRows(change))
    }

    @Test fun newFilesUseLiteralContents() {
        val change = CodeChange("example.txt", "add", "+literal\n-operator\n")
        assertEquals(listOf(
            DiffRow(DiffKind.ADDED, "+literal", newLine = 1),
            DiffRow(DiffKind.ADDED, "-operator", newLine = 2)
        ), diffRows(change))
    }

    @Test fun unsavedDiffPreservesUnchangedContext() {
        val rows = diffRows(localCodeChange("file", "a\nb\nc\nd", "a\nB\nc\nD"))
        assertEquals(listOf("b", "d"), rows.filter { it.kind == DiffKind.REMOVED }.map { it.text })
        assertEquals(listOf("B", "D"), rows.filter { it.kind == DiffKind.ADDED }.map { it.text })
        assertTrue(rows.any { it.kind == DiffKind.CONTEXT && it.text == "c" })
    }

    @Test fun savedMessagePreservesDiffMetadata() {
        val change = CodeChange("src/main.kt", "update", "@@ -1 +1 @@\n-a\n+b", "src/main.kt", true)
        val message = Message("activity", "activity", "", changes = listOf(change))
        val saved = SavedState(listOf(Chat(id = "chat", messages = listOf(message))), "chat")
        assertEquals(saved, StateCodec.decode(StateCodec.encode(saved)))
    }
}
