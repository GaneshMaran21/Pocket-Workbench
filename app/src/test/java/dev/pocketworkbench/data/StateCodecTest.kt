package dev.pocketworkbench.data

import org.junit.Assert.*
import org.junit.Test

class StateCodecTest {
    @Test fun preservesCodeUnicodeAndThreadIdentity() {
        val state = SavedState(listOf(Chat("one", "Hello ✨", listOf(Message("m", "user", "```kotlin\nval s = \"hello\"\n```")), "thread-1")), "one")
        assertEquals(state, StateCodec.decode(StateCodec.encode(state)))
    }
    @Test fun restoresUnconnectedDraftWithoutInventingThread() {
        val state = SavedState(listOf(Chat(id = "draft")), "draft")
        assertNull(StateCodec.decode(StateCodec.encode(state)).chats.single().threadId)
    }
    @Test fun searchesConversationTitlesAndMessagesCaseInsensitively() {
        val chat = Chat("one", "Project notes", listOf(Message("m", "user", "Add a dark theme")))
        assertTrue(chat.matchesSearch("PROJECT"))
        assertTrue(chat.matchesSearch("DARK THEME"))
        assertTrue(chat.matchesSearch("  "))
        assertFalse(chat.matchesSearch("missing"))
    }
    @Test fun renamesChatWithoutChangingItsMessagesOrRuntimeThread() {
        val chat = Chat("one", "Old title", listOf(Message("m", "user", "Keep this")), "thread-1")
        val renamed = SavedState(listOf(chat), "one").renamedChat("one", "  New title  ")
        assertEquals("New title", renamed.chats.single().title)
        assertEquals(chat.messages, renamed.chats.single().messages)
        assertEquals(chat.threadId, renamed.chats.single().threadId)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsEmptyConversationTitle() {
        SavedState(listOf(Chat("one")), "one").renamedChat("one", "  ")
    }
    @Test fun projectCatalogRoundTripsSelectionAndNames() {
        val catalog = ProjectCatalog(listOf(Project("default", "My Project"), Project("second", "Side project")), "second")
        assertEquals(catalog, ProjectCatalogCodec.decode(ProjectCatalogCodec.encode(catalog)))
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsCatalogProjectPathTraversal() {
        ProjectCatalogCodec.decode("""{"version":1,"selectedProjectId":"../outside","projects":[{"id":"../outside","name":"Unsafe"}]}""")
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsMissingSelectedProject() {
        ProjectCatalogCodec.decode("""{"version":1,"selectedProjectId":"missing","projects":[{"id":"default","name":"My Project"}]}""")
    }
    @Test(expected = Exception::class) fun rejectsCorruptData() { StateCodec.decode("not json") }
    @Test(expected = IllegalArgumentException::class) fun rejectsFutureFormat() { StateCodec.decode("{\"version\":2,\"chats\":[]}") }
}
