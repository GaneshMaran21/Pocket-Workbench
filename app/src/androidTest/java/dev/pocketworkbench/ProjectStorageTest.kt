package dev.pocketworkbench

import androidx.test.platform.app.InstrumentationRegistry
import dev.pocketworkbench.data.Chat
import dev.pocketworkbench.data.ChatStore
import dev.pocketworkbench.data.Message
import dev.pocketworkbench.data.ModelPreference
import dev.pocketworkbench.data.ProjectStorage
import dev.pocketworkbench.data.SavedState
import dev.pocketworkbench.data.StateCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class ProjectStorageTest {
    @Test fun migratesLegacyDataAndKeepsProjectsIsolated() {
        val testRoot = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "project-storage-test-${UUID.randomUUID()}")
        val legacy = File(testRoot, "legacy")
        val appRoot = File(testRoot, "app")
        try {
            assertTrue(legacy.mkdirs())
            val saved = SavedState(
                listOf(Chat("legacy-chat", "Existing work", listOf(Message("legacy-message", "user", "Keep this chat")), "thread-legacy")),
                "legacy-chat"
            )
            File(legacy, "conversations.json.bak").writeText(StateCodec.encode(saved))
            File(legacy, "workspace/src").apply { mkdirs() }
            File(legacy, "workspace/src/main.kt").writeText("legacy workspace")
            File(legacy, "codex-home/auth.json").apply { parentFile!!.mkdirs(); writeText("legacy auth") }

            val storage = ProjectStorage(appRoot, legacy)
            val migrated = storage.initialize()
            assertEquals("default", migrated.project.id)
            assertEquals(saved, migrated.saved)
            assertEquals("legacy workspace", File(storage.workspace("default"), "src/main.kt").readText())
            assertEquals("legacy auth", File(storage.codexHome("default"), "auth.json").readText())
            assertTrue(storage.assets("default").isDirectory)
            assertTrue(File(legacy, "workspace/src/main.kt").isFile)
            assertTrue(File(legacy, "codex-home/auth.json").isFile)
            assertTrue(File(legacy, "conversations.json").isFile)

            val second = storage.createProject("Second project")
            assertTrue(second.saved.chats.isEmpty())
            assertTrue(storage.workspace(second.project.id).isDirectory)
            assertTrue(storage.assets(second.project.id).isDirectory)
            assertFalse(File(storage.workspace(second.project.id), "src/main.kt").exists())
            storage.chatStore(second.project.id).write(SavedState(listOf(Chat("second-chat", "New project chat")), "second-chat"))
            storage.writeModelPreference(second.project.id, ModelPreference("model-second", "high"))
            storage.writeToolPackages(second.project.id, setOf("golang", "git"))

            assertTrue(File(appRoot, "projects.json").renameTo(File(appRoot, "projects.json.bak")))
            val reopened = ProjectStorage(appRoot, legacy).initialize()
            assertEquals(second.project.id, reopened.project.id)
            assertEquals(listOf("second-chat"), reopened.saved.chats.map { it.id })
            assertEquals(ModelPreference("model-second", "high"), reopened.modelPreference)
            assertEquals(setOf("golang", "git"), reopened.toolPackages)
            assertEquals("legacy-chat", storage.selectProject("default").saved.chats.single().id)
            assertEquals(ModelPreference(), storage.selectProject("default").modelPreference)
            assertEquals(setOf("git", "python", "nodejs-lts"), storage.selectProject("default").toolPackages)
        } finally {
            testRoot.deleteRecursively()
        }
    }
}
