package dev.pocketworkbench

import androidx.test.platform.app.InstrumentationRegistry
import dev.pocketworkbench.runtime.LocalToolchains
import dev.pocketworkbench.runtime.RpcClient
import dev.pocketworkbench.runtime.RuntimeEnvironment
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class LocalToolchainsTest {
    @Test fun runsGitPythonAndNodeInsideLocalWorkspace() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.filesDir, "development-test-${UUID.randomUUID()}").apply { mkdirs() }
        val workspace = File(root, "workspace").apply { mkdirs() }
        val home = File(root, "codex-home").apply { mkdirs() }
        val runtime = RuntimeEnvironment.prepare(context, File(context.filesDir, "pocket-workbench/runtime"))
        val tools = requireNotNull(LocalToolchains.prepare(context, runtime)) { "Package the development tools before running the full device suite." }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = RpcClient(scope)
        try {
            client.connect(File(context.applicationInfo.nativeLibraryDir, "libcodex.so"), home, workspace,
                context.applicationInfo.nativeLibraryDir, runtime, tools)
            suspend fun command(vararg arguments: String): String {
                val result = client.request("command/exec", JSONObject()
                    .put("command", JSONArray(arguments.toList()))
                    .put("cwd", workspace.absolutePath)
                    .put("sandboxPolicy", JSONObject().put("type", "workspaceWrite")
                        .put("writableRoots", JSONArray().put(workspace.absolutePath)).put("networkAccess", false))
                    .put("timeoutMs", 15000))
                assertEquals(result.toString(), 0, result.optInt("exitCode", -1))
                return result.optString("stdout").trim()
            }
            assertTrue(command("git", "--version").contains("git version"))
            command("git", "init")
            assertTrue(File(workspace, ".git").isDirectory)
            command("python", "-c", "from pathlib import Path; Path('example.txt').write_text('mobile toolchain')")
            assertEquals("mobile toolchain", command("node", "-e", "console.log(require('fs').readFileSync('example.txt', 'utf8'))"))
            command("git", "add", "example.txt")
            assertTrue(command("git", "status", "--short").contains("example.txt"))
            assertTrue(command("npm", "--version").isNotBlank())
            assertTrue(command("pip", "--version").contains("pip"))
        } finally {
            client.close()
            scope.cancel()
            root.deleteRecursively()
        }
    }
}
