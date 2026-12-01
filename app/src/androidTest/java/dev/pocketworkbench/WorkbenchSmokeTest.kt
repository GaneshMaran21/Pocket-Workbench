package dev.pocketworkbench

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import androidx.test.platform.app.InstrumentationRegistry
import android.graphics.Bitmap
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class WorkbenchSmokeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun previewKeepsDraftAndExplainsMissingRuntime() {
        compose.onNodeWithText("Build something new").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.onNodeWithText("Connect the on-device runtime and sign in before sending. Your draft stays here.").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertTextContains("Help me build a new project. My idea is ")
    }

    @Test fun conversationHistoryCanBeSearchedAndRenamed() {
        val repository = (compose.activity.application as WorkbenchApp).repository
        compose.waitUntil(5_000) { repository.state.value.loaded }
        val original = repository.state.value.chat
        val chat = original ?: run {
            compose.runOnIdle { repository.newChat() }
            repository.state.value.chat
        } ?: error("Could not create a conversation for the history test")
        val originalTitle = chat.title
        val searchedTitle = "History search ${System.currentTimeMillis()}"
        val renamedTitle = "Renamed history ${System.currentTimeMillis()}"
        try {
            compose.runOnIdle { repository.renameChat(chat.id, searchedTitle) }
            compose.onNodeWithContentDescription("Open conversations").performClick()
            compose.onNodeWithTag("conversation-search").performTextInput(searchedTitle)
            compose.onNodeWithText(searchedTitle).assertIsDisplayed()
            compose.onNodeWithContentDescription("Options for $searchedTitle").performClick()
            compose.onNodeWithText("Rename").performClick()
            compose.onNodeWithTag("rename-conversation-title").performTextReplacement(renamedTitle)
            compose.onNodeWithText("Save").performClick()
            compose.onNodeWithText(renamedTitle).assertIsDisplayed()
        } finally {
            compose.runOnIdle { repository.renameChat(chat.id, originalTitle) }
        }
    }

    @Test fun projectPickerShowsPrivateDefaultProject() {
        compose.waitUntil(5_000) {
            (compose.activity.application as WorkbenchApp).repository.state.value.loaded
        }
        compose.onNodeWithContentDescription("Open conversations").performClick()
        compose.onNodeWithTag("project-picker").assertIsDisplayed()
        compose.onNodeWithText("My Project").assertIsDisplayed()
    }

    @Test fun canCreateAndReadLocalFile() {
        val filename = "test-${System.currentTimeMillis()}.md"
        compose.onNodeWithText("Workspace").performClick()
        compose.onNodeWithText("New file").performClick()
        compose.onNodeWithText("Filename").performTextInput(filename)
        compose.onNodeWithText("Notes or code").performTextInput("My local project brief")
        compose.onNodeWithText("Create file").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("test-", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasText("test-", substring = true)).onLast().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("code-editor").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("code-editor").assertTextContains("My local project brief", substring = true)
        compose.onNodeWithTag("code-editor").performTextReplacement("Updated project brief")
        compose.onNodeWithText("Save changes").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("  • Saved").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Back to workspace").performClick()
        compose.onNodeWithText(filename).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("code-editor").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("code-editor").assertTextContains("Updated project brief", substring = true)
    }

    @Test fun browsesNestedFilesAndKeepsStoragePathsInDetails() {
        val repository = (compose.activity.application as WorkbenchApp).repository
        compose.waitUntil(5_000) { repository.state.value.loaded }
        val workspace = File(repository.workspacePath)
        val folder = File(workspace, "nested-${System.currentTimeMillis()}").apply { mkdirs() }
        File(folder, "example.txt").writeText("Nested project file")
        try {
            compose.onNodeWithText("Workspace").performClick()
            compose.onNodeWithContentDescription("Storage details").performClick()
            compose.onNodeWithText(workspace.absolutePath).assertIsDisplayed()
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithText(workspace.absolutePath).assertDoesNotExist()
            compose.onNodeWithContentDescription("Refresh files").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText(folder.name).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(folder.name).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("example.txt").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("example.txt").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("code-editor").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("code-editor").assertTextContains("Nested project file", substring = true)
            compose.onNodeWithContentDescription("Back to workspace").performClick()
            compose.onNodeWithContentDescription("Parent folder").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText(folder.name).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(folder.name).assertIsDisplayed()
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun appearanceSwitchesAndSurvivesRecreation() {
        compose.onAllNodesWithText("Settings").onLast().performClick()
        compose.onNodeWithText("Dark").performClick()
        compose.activityRule.scenario.recreate()
        compose.onAllNodesWithText("Settings").onLast().performClick()
        compose.onNodeWithTag("theme-Dark").assertIsSelected()
        compose.onNodeWithText("Chat").performClick()
        compose.waitForIdle()
        capture("theme-dark.png")
        compose.onAllNodesWithText("Settings").onLast().performClick()
        compose.onNodeWithText("Light").performClick()
        compose.onNodeWithTag("theme-Light").assertIsSelected()
        compose.onNodeWithText("Chat").performClick()
        compose.waitForIdle()
        capture("theme-light.png")
    }

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // Shell-owned test artifacts survive Gradle's automatic app uninstall after a test run.
        val descriptor = instrumentation.uiAutomation.executeShellCommand("screencap -p /sdcard/$name")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    @Test fun localRuntimeStartsInsideAppSandbox() {
        val repository = (compose.activity.application as WorkbenchApp).repository
        assertTrue("Native Codex runtime must be packaged", repository.runtimeBundled)
        repeat(2) {
            compose.runOnIdle { repository.startRuntime() }
            compose.waitUntil(60_000) { !repository.state.value.connecting }
            try {
                assertTrue(repository.state.value.error, repository.state.value.connected)
                assertEquals("pocket-runtime-ok", runBlocking { repository.checkRuntime() })
            } finally { compose.runOnIdle { repository.stopRuntime() } }
        }
    }
}
