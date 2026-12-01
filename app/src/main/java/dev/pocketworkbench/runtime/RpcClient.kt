package dev.pocketworkbench.runtime

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A local stdio connection only. No remote hosts, shell command interpolation or token handling. */
class RpcClient(private val scope: CoroutineScope) {
    val events = Channel<JSONObject>(128)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private val sequence = AtomicLong()
    private val generation = AtomicLong()
    private val connectionLock = Any()
    fun isCurrentEvent(event: JSONObject): Boolean = event.optLong("_connectionGeneration", -1) == generation.get()
    private val writerLock = Mutex()
    @Volatile private var process: Process? = null
    private var readerJob: Job? = null

    suspend fun connect(executable: File, home: File, workspace: File, libraryDir: String, runtimeDir: File, toolchains: PreparedToolchains? = null) = withContext(Dispatchers.IO) {
        check(process == null) { "Runtime already started" }
        require(executable.isFile) { "This preview does not contain a validated Android Codex runtime yet." }
        home.mkdirs(); workspace.mkdirs()
        val connectionGeneration = generation.incrementAndGet()
        val child = ProcessBuilder(executable.absolutePath,
            "-c", "features.code_mode.enabled=true",
            "-c", "features.code_mode_host.enabled=true", "app-server").directory(workspace).apply {
            environment()["CODEX_HOME"] = home.absolutePath
            environment()["HOME"] = home.parentFile!!.absolutePath
            environment()["TMPDIR"] = File(home.parentFile, "tmp").apply { mkdirs() }.absolutePath
            environment()["SHELL"] = "/system/bin/sh"
            environment()["LD_LIBRARY_PATH"] = "${runtimeDir.absolutePath}:$libraryDir"
            environment()["SSL_CERT_FILE"] = File(runtimeDir, "cert.pem").absolutePath
            environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
            toolchains?.let {
                environment().putAll(it.environment(home, workspace, File(runtimeDir, "cert.pem"), environment()["PATH"]))
            }
        }.start()
        synchronized(connectionLock) {
            if (generation.get() != connectionGeneration) {
                child.destroy()
                throw CancellationException("Runtime start cancelled")
            }
            process = child
        }
        // Drain stderr without exposing account credentials or flooding the UI.
        scope.launch(Dispatchers.IO) {
            try { child.errorStream.bufferedReader().use { reader -> while (reader.readLine() != null) { } } }
            catch (_: java.io.IOException) { /* Closing a stopped process interrupts pipe reads. */ }
        }
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                child.inputStream.bufferedReader().use { reader ->
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        val event = JSONObject(line)
                        if (event.has("id") && !event.has("method")) {
                            val request = pending.remove(event.getLong("id"))
                            if (event.has("error")) request?.completeExceptionally(IllegalStateException(event.getJSONObject("error").optString("message", "Runtime request failed")))
                            else request?.complete(event.optJSONObject("result") ?: JSONObject())
                        } else if (generation.get() == connectionGeneration) events.send(event.put("_connectionGeneration", connectionGeneration))
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            } finally {
                if (process === child && generation.get() == connectionGeneration) {
                    process = null
                    child.destroy()
                    val error = IllegalStateException("The local runtime stopped. Saved conversations are still available.")
                    pending.values.forEach { it.completeExceptionally(error) }; pending.clear()
                    events.send(JSONObject().put("method", "runtime/disconnected").put("_connectionGeneration", connectionGeneration))
                }
            }
        }
        request("initialize", JSONObject().put("clientInfo", JSONObject().put("name", "pocket_workbench").put("version", "0.1.0").put("title", "Pocket Workbench")))
        send(JSONObject().put("method", "initialized"))
    }

    suspend fun request(method: String, params: JSONObject = JSONObject(), timeoutMs: Long = 45_000L): JSONObject {
        val id = sequence.incrementAndGet(); val response = CompletableDeferred<JSONObject>()
        pending[id] = response
        return try {
            send(JSONObject().put("id", id).put("method", method).put("params", params))
            withTimeout(timeoutMs) { response.await() }
        } finally { pending.remove(id) }
    }
    suspend fun reply(id: Any, result: JSONObject) = send(JSONObject().put("id", id).put("result", result))
    suspend fun reject(id: Any) = send(JSONObject().put("id", id).put("error", JSONObject().put("code", -32601).put("message", "This client does not support this request")))
    private suspend fun send(message: JSONObject) = withContext(Dispatchers.IO) {
        writerLock.withLock {
            val child = process ?: error("Local runtime is not running")
            child.outputStream.write((message.toString() + "\n").toByteArray())
            child.outputStream.flush()
        }
    }
    fun close() {
        val child = synchronized(connectionLock) {
            generation.incrementAndGet()
            val previous = process
            process = null
            previous
        }
        readerJob?.cancel(); readerJob = null
        child?.destroy()
        pending.values.forEach { it.completeExceptionally(IllegalStateException("Runtime stopped")) }; pending.clear()
    }
}
