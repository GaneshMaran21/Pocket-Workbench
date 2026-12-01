package dev.pocketworkbench.data

import org.junit.Assert.*
import org.junit.Test

class RecoveryTest {
    @Test fun interruptedConversationPreservesMessagesAndThread() {
        val saved = SavedState(
            listOf(Chat("a", "Work", listOf(Message("m", "assistant", "Partial reply"),
                Message("tool", "activity", "Running tests", "Command", "Working")), "thread")),
            "a", "a", "turn"
        )
        val restored = StateCodec.decode(StateCodec.encode(saved)).recoverInterrupted()
        assertNull(restored.activeChat)
        assertNull(restored.activeTurn)
        assertEquals("thread", restored.chats.single().threadId)
        assertEquals("Partial reply", restored.chats.single().messages.first().text)
        assertEquals("Interrupted", restored.chats.single().messages[1].activityStatus)
        assertEquals(restored, restored.recoverInterrupted())
    }

    @Test fun recoveredTaskHistoryNeverRestartsCommands() {
        val active = ProjectTask("t", ProjectTaskPlan("Run", listOf("node", "server.js"), serverPort = 5173),
            ProjectTaskStatus.RUNNING, "Server started", previewReady = true)
        val restored = decodeTaskHistory(encodeTaskHistory(listOf(active))).single()
        assertEquals(ProjectTaskStatus.STOPPED, restored.status)
        assertFalse(restored.active)
        assertFalse(restored.previewReady)
        assertTrue(restored.plan.arguments.isEmpty())
        assertTrue(restored.output.contains("Server started"))
    }
}
