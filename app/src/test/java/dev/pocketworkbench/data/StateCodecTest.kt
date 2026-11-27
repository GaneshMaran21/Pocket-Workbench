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
    @Test(expected = Exception::class) fun rejectsCorruptData() { StateCodec.decode("not json") }
    @Test(expected = IllegalArgumentException::class) fun rejectsFutureFormat() { StateCodec.decode("{\"version\":2,\"chats\":[]}") }
}
