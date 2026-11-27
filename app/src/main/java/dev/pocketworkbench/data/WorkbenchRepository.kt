package dev.pocketworkbench.data

import android.content.Context
import dev.pocketworkbench.runtime.RpcClient
import dev.pocketworkbench.runtime.RuntimeEnvironment
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Approval(val id: Any, val title: String, val detail: String)
data class WorkbenchState(
    val saved: SavedState = SavedState(), val loaded: Boolean = false,
    val connected: Boolean = false, val connecting: Boolean = false,
    val account: String? = null, val activeChat: String? = null, val turnId: String? = null,
    val status: String = "Ready when you are", val error: String? = null,
    val loginCode: String? = null, val loginUrl: String? = null,
    val approvals: List<Approval> = emptyList(), val files: List<String> = emptyList()
) { val chat get() = saved.chats.find { it.id == saved.selected } }

@OptIn(FlowPreview::class)
class WorkbenchRepository(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(WorkbenchState())
    val state: StateFlow<WorkbenchState> = mutable.asStateFlow()
    private val store = ChatStore(context.filesDir)
    private val rpc = RpcClient(scope)
    private var saveEnabled = false
    private val workspace = File(context.filesDir, "workspace")
    private val binary get() = File(context.applicationInfo.nativeLibraryDir, "libcodex.so")
    val runtimeBundled by lazy { binary.isFile }
    val workspacePath get() = workspace.absolutePath

    init {
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    workspace.mkdirs()
                    store.read()
                }
                mutable.update { it.copy(saved = saved, loaded = true) }
                saveEnabled = true
                refreshFiles()
            } catch (error: Exception) {
                mutable.update { it.copy(loaded = true, error = "Could not read saved chats. Original data has been preserved; restart the app before creating new chats.") }
            }
        }
        scope.launch {
            state.map { it.saved }.distinctUntilChanged().debounce(600).collect { saved ->
                if (saveEnabled) try { withContext(Dispatchers.IO) { store.write(saved) } }
                catch (error: Exception) { showError("Could not save this conversation. Free some storage and try again.") }
            }
        }
        scope.launch {
            for (event in rpc.events) {
                try { handleEvent(event) }
                catch (error: Exception) {
                    if (error is CancellationException) throw error
                    showError(error.message ?: "Could not process a runtime update")
                }
            }
        }
    }
    fun clearError() = mutable.update { it.copy(error = null) }
    fun showError(message: String) = mutable.update { it.copy(error = message) }
    fun selectChat(id: String) = mutable.update { it.copy(saved = it.saved.copy(selected = id)) }
    fun newChat() {
        if (!saveEnabled) return
        val chat = Chat()
        mutable.update { it.copy(saved = SavedState(listOf(chat) + it.saved.chats, chat.id)) }
    }
    fun startRuntime() {
        if (state.value.connected || state.value.connecting) return
        mutable.update { it.copy(connecting = true, error = null) }
        scope.launch {
            try {
                val runtimeDir = withContext(Dispatchers.IO) { RuntimeEnvironment.prepare(context) }
                rpc.connect(binary, File(context.filesDir, "codex-home"), workspace, context.applicationInfo.nativeLibraryDir, runtimeDir)
                mutable.update { it.copy(connected = true, status = "On-device runtime ready") }
                readAccount()
            } catch (error: Exception) { rpc.close(); showError(error.message ?: "Unable to start local runtime") }
            finally { mutable.update { it.copy(connecting = false) } }
        }
    }
    fun stopRuntime() { rpc.close(); mutable.update { it.copy(connected = false, connecting = false, activeChat = null, turnId = null, approvals = emptyList(), status = "Runtime stopped") } }
    suspend fun checkRuntime(): String {
        val result = rpc.request("command/exec", JSONObject()
            .put("command", JSONArray().put("/system/bin/sh").put("-c").put("printf pocket-runtime-ok"))
            .put("cwd", workspace.absolutePath)
            .put("sandboxPolicy", JSONObject().put("type", "workspaceWrite").put("writableRoots", JSONArray().put(workspace.absolutePath)).put("networkAccess", false))
            .put("timeoutMs", 5000))
        check(result.optInt("exitCode", -1) == 0) { result.optString("stderr", "Runtime check failed") }
        return result.getString("stdout")
    }
    fun signIn() = scope.launch {
        try {
            val result = rpc.request("account/login/start", JSONObject().put("type", "chatgptDeviceCode"))
            val url = result.getString("verificationUrl")
            val parsed = android.net.Uri.parse(url)
            require(parsed.scheme == "https" && parsed.host in setOf("auth.openai.com", "auth0.openai.com", "chatgpt.com")) { "Unexpected sign-in URL" }
            mutable.update { it.copy(loginCode = result.getString("userCode"), loginUrl = url) }
        } catch (error: Exception) { showError(error.message ?: "Sign-in could not start") }
    }
    private suspend fun readAccount() {
        val result = rpc.request("account/read")
        val account = result.optJSONObject("account")
        mutable.update { it.copy(account = account?.optString("email")?.takeIf(String::isNotBlank) ?: account?.optString("type")) }
    }
    fun signOut() = scope.launch {
        if (state.value.activeChat != null) { showError("Stop the current task before signing out."); return@launch }
        try { rpc.request("account/logout"); mutable.update { it.copy(account = null, loginCode = null, loginUrl = null) } }
        catch (error: Exception) { showError(error.message ?: "Sign-out failed") }
    }
    fun send(text: String): Boolean {
        if (text.isBlank() || state.value.activeChat != null || !saveEnabled) return false
        if (!state.value.connected || state.value.account == null) {
            showError("Connect the on-device runtime and sign in before sending. Your draft stays here."); return false
        }
        if (state.value.chat == null) newChat()
        val chat = state.value.chat ?: return false
        val message = Message(role = "user", text = text.trim())
        updateChat(chat.id) { it.copy(title = if (it.messages.isEmpty()) text.trim().take(48) else it.title, messages = it.messages + message) }
        mutable.update { it.copy(activeChat = chat.id, status = "Starting task…") }
        scope.launch {
            try {
                val threadId = if (chat.threadId == null) {
                    // Keep the strict upstream sandbox. Do not silently disable it if Android lacks support.
                    val response = rpc.request("thread/start", JSONObject().put("cwd", workspace.absolutePath).put("approvalPolicy", "on-request").put("sandbox", "workspace-write"))
                    response.getJSONObject("thread").getString("id").also { id -> updateChat(chat.id) { it.copy(threadId = id) } }
                } else {
                    rpc.request("thread/resume", JSONObject().put("threadId", chat.threadId)); chat.threadId
                }
                val result = rpc.request("turn/start", JSONObject().put("threadId", threadId).put("input", JSONArray().put(JSONObject().put("type", "text").put("text", text))))
                if (state.value.activeChat == chat.id) mutable.update { it.copy(turnId = result.getJSONObject("turn").getString("id"), status = "Working on your phone") }
            } catch (error: Exception) {
                mutable.update { it.copy(activeChat = null, turnId = null, status = "Task could not start") }
                showError(error.message ?: "Task failed")
            }
        }
        return true
    }
    fun cancel() = scope.launch {
        val current = state.value
        val chat = current.saved.chats.find { it.id == current.activeChat } ?: return@launch
        val turn = current.turnId ?: return@launch
        try { rpc.request("turn/interrupt", JSONObject().put("threadId", chat.threadId).put("turnId", turn)); mutable.update { it.copy(status = "Stopping…") } }
        catch (error: Exception) { showError(error.message ?: "Could not stop task") }
    }
    fun approve(approval: Approval, accept: Boolean) = scope.launch {
        try {
            rpc.reply(approval.id, JSONObject().put("decision", if (accept) "accept" else "decline"))
            mutable.update { it.copy(approvals = it.approvals.filterNot { a -> a.id == approval.id }) }
        } catch (error: Exception) { showError(error.message ?: "Could not send decision") }
    }
    private suspend fun handleEvent(event: JSONObject) {
        val method = event.optString("method"); val params = event.optJSONObject("params") ?: JSONObject()
        if (event.has("id")) {
            if (method in setOf("item/commandExecution/requestApproval", "item/fileChange/requestApproval")) {
                val approval = Approval(event.get("id"), if (method.contains("commandExecution")) "Run this command?" else "Allow file changes?", params.optString("command", params.optString("reason", "Review this action before continuing.")))
                mutable.update { it.copy(approvals = it.approvals + approval) }
            } else rpc.reject(event.get("id"))
            return
        }
        when (method) {
            "runtime/disconnected" -> mutable.update { it.copy(connected = false, activeChat = null, turnId = null, approvals = emptyList(), status = "Runtime stopped") }
            "account/updated" -> try { readAccount() } catch (error: Exception) { showError("Could not refresh account") }
            "account/login/completed" -> {
                mutable.update { it.copy(loginCode = null, loginUrl = null) }
                if (!params.optBoolean("success")) showError(params.optString("error", "Sign-in failed"))
            }
            "item/agentMessage/delta" -> {
                val chat = state.value.saved.chats.find { it.threadId == params.optString("threadId") } ?: return
                val id = params.optString("itemId"); val delta = params.optString("delta")
                updateChat(chat.id) { c ->
                    val previous = c.messages.find { it.id == id }
                    if (previous == null) c.copy(messages = c.messages + Message(id, "assistant", delta))
                    else c.copy(messages = c.messages.map { if (it.id == id) it.copy(text = (it.text + delta).take(200_000)) else it })
                }
            }
            "item/completed" -> {
                val item = params.optJSONObject("item") ?: return
                if (item.optString("type") == "agentMessage") {
                    val chat = state.value.saved.chats.find { it.threadId == params.optString("threadId") } ?: return
                    val message = Message(item.getString("id"), "assistant", item.optString("text").take(200_000))
                    updateChat(chat.id) { c -> c.copy(messages = if (c.messages.any { it.id == message.id }) c.messages.map { if (it.id == message.id) message else it } else c.messages + message) }
                }
            }
            "turn/completed" -> {
                val turn = params.optJSONObject("turn")
                mutable.update { it.copy(activeChat = null, turnId = null, approvals = emptyList(), status = if (turn?.optString("status") == "interrupted") "Task stopped" else "Task finished") }
                turn?.optJSONObject("error")?.optString("message")?.let(::showError)
                refreshFiles()
            }
            "error" -> showError(params.optJSONObject("error")?.optString("message") ?: "The agent encountered an error")
        }
    }
    private fun updateChat(id: String, change: (Chat) -> Chat) = mutable.update { state -> state.copy(saved = state.saved.copy(chats = state.saved.chats.map { if (it.id == id) change(it) else it })) }
    fun refreshFiles() = scope.launch {
        val files = withContext(Dispatchers.IO) { workspace.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty() }
        mutable.update { it.copy(files = files) }
    }
    suspend fun readFile(name: String): String = withContext(Dispatchers.IO) {
        val file = File(workspace, name)
        require(file.canonicalFile.parentFile == workspace.canonicalFile) { "File outside workspace" }
        require(file.length() <= 256_000) { "This file is too large for the preview (250 KB limit)." }
        file.readText()
    }
    fun createNote(name: String, content: String) = scope.launch {
        try {
            require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"))) { "Use a simple filename, such as notes.md" }
            withContext(Dispatchers.IO) {
                val file = File(workspace, name)
                check(file.createNewFile()) { "A file with that name already exists" }
                file.writeText(content)
            }
            refreshFiles()
        } catch (error: Exception) { showError(error.message ?: "Could not create file") }
    }
    suspend fun saveFile(name: String, original: String, content: String) = withContext(Dispatchers.IO) {
        val file = File(workspace, name)
        require(file.canonicalFile.parentFile == workspace.canonicalFile) { "File outside workspace" }
        check(file.isFile && file.readText() == original) { "The file changed since you opened it. Reopen it before saving." }
        val atomic = android.util.AtomicFile(file)
        val output = atomic.startWrite()
        try { output.write(content.toByteArray()); atomic.finishWrite(output) }
        catch (error: Exception) { atomic.failWrite(output); throw error }
    }
}
