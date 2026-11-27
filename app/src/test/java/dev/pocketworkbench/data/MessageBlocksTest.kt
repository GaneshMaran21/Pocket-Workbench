package dev.pocketworkbench.data

import org.junit.Assert.*
import org.junit.Test

class MessageBlocksTest {
    @Test fun unfinishedStreamIsStillCode() {
        assertEquals(listOf(MessageBlock("Here is code:", false), MessageBlock("val answer = 42", true, "kotlin")), messageBlocks("Here is code:\n```kotlin\nval answer = 42"))
    }
    @Test fun preservesIndentationAndReturnsToProse() {
        assertEquals(listOf(MessageBlock("  x()", true, "js"), MessageBlock("Done.", false, "js")), messageBlocks("```js\n  x()\n```\nDone."))
    }
    @Test fun inlineBackticksAreNotFences() {
        assertEquals(listOf(MessageBlock("Use `x` here.", false)), messageBlocks("Use `x` here."))
    }
}
