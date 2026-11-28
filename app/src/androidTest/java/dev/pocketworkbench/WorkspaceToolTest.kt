package dev.pocketworkbench

import androidx.test.platform.app.InstrumentationRegistry
import dev.pocketworkbench.runtime.RpcClient
import dev.pocketworkbench.runtime.RuntimeEnvironment
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

/** Deterministic model-output fixture; all tools and file operations are the real native runtime. */
class WorkspaceToolTest {
    @Test fun modelToolCallsCreateThenEditTodoFile() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.filesDir, "tool-test-${UUID.randomUUID()}").apply { mkdirs() }
        val workspace = File(root, "workspace").apply { mkdirs() }
        val home = File(root, "home").apply { mkdirs() }
        val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        home.resolve("config.toml").writeText("""
            model = "gpt-5.1-codex"
            model_provider = "fixture"
            [model_providers.fixture]
            name = "Local test fixture"
            base_url = "http://127.0.0.1:${server.localPort}/v1"
            wire_api = "responses"
            requires_openai_auth = false
            supports_websockets = false
        """.trimIndent())
        var round = 0
        val worker = thread(isDaemon = true) {
            try {
                while (!server.isClosed) server.accept().use { socket ->
                    socket.soTimeout = 20000
                    val input = socket.getInputStream().buffered()
                    fun line(): String { val bytes = ArrayList<Byte>(); while (true) { val b = input.read(); if (b < 0 || b == 10) break; if (b != 13) bytes.add(b.toByte()) }; return bytes.toByteArray().toString(Charsets.UTF_8) }
                    val request = line()
                    var length = 0
                    var header = line()
                    while (header.isNotEmpty()) { if (header.startsWith("Content-Length:", true)) length = header.substringAfter(':').trim().toInt(); header = line() }
                    var remaining = length
                    val buffer = ByteArray(8192)
                    while (remaining > 0) { val n = input.read(buffer, 0, minOf(remaining, buffer.size)); if (n < 0) break; remaining -= n }
                    if (!request.startsWith("POST")) {
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"data\":[]}".toByteArray())
                    } else {
                        val step = round++
                        val item = if (step < 2) {
                            val command = if (step == 0) "printf '<h1>Todo</h1>' > todo.html" else "printf '<p>Add task</p>' >> todo.html"
                            JSONObject().put("type", "custom_tool_call").put("call_id", "edit-$step").put("name", "exec")
                                .put("input", "text(await tools.exec_command({cmd: ${JSONObject.quote(command)}, shell: '/system/bin/sh', login: false}));")
                        } else JSONObject().put("type", "message").put("id", "done").put("role", "assistant")
                            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", "Created and edited.")))
                        val events = listOf(
                            JSONObject().put("type", "response.created").put("response", JSONObject().put("id", "r$step")),
                            JSONObject().put("type", "response.output_item.done").put("item", item),
                            JSONObject().put("type", "response.completed").put("response", JSONObject().put("id", "r$step").put("usage", JSONObject().put("input_tokens", 0).put("output_tokens", 0).put("total_tokens", 0)))
                        )
                        val body = events.joinToString("") { "event: ${it.getString("type")}\ndata: $it\n\n" }.toByteArray()
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        socket.getOutputStream().write(body); socket.getOutputStream().flush()
                    }
                }
            } catch (_: java.io.IOException) { }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = RpcClient(scope)
        try {
            client.connect(File(context.applicationInfo.nativeLibraryDir, "libcodex.so"), home, workspace,
                context.applicationInfo.nativeLibraryDir, RuntimeEnvironment.prepare(context, File(context.filesDir, "pocket-workbench/runtime")))
            val events = StringBuilder()
            val finished = scope.async {
                withTimeout(90_000) {
                    for (event in client.events) {
                        events.append(event).append('\n')
                        if (event.has("id")) client.reply(event.get("id"), JSONObject().put("decision", "accept"))
                        if (event.optString("method") == "turn/completed") break
                    }
                }
            }
            val response = client.request("thread/start", JSONObject().put("cwd", workspace.absolutePath).put("approvalPolicy", "on-request").put("sandbox", "workspace-write"))
            client.request("turn/start", JSONObject().put("threadId", response.getJSONObject("thread").getString("id"))
                .put("input", JSONArray().put(JSONObject().put("type", "text").put("text", "Create and edit a todo page."))))
            finished.await()
            val file = workspace.resolve("todo.html")
            assertEquals(events.toString().takeLast(12000), "<h1>Todo</h1><p>Add task</p>", if (file.exists()) file.readText() else "FILE NOT CREATED")
        } finally { client.close(); scope.cancel(); server.close(); worker.join(1000) }
    }
}
