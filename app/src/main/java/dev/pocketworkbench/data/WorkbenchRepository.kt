package dev.pocketworkbench.data

import android.content.Context
import dev.pocketworkbench.runtime.RpcClient
import dev.pocketworkbench.runtime.RuntimeEnvironment
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    val approvals: List<Approval> = emptyList(), val files: List<String> = emptyList(),
    val projects: List<Project> = emptyList(), val selectedProjectId: String? = null,
    val projectLoading: Boolean = false, val appRootPath: String = "",
    val projectPath: String = "", val workspacePath: String = "", val assetsPath: String = "",
    val modelOptions: List<AvailableModel> = emptyList(), val selectedModelId: String? = null,
    val selectedEffortId: String? = null, val modelLoading: Boolean = false
) { val chat get() = saved.chats.find { it.id == saved.selected } }

@OptIn(FlowPreview::class)
class WorkbenchRepository(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(WorkbenchState())
    val state: StateFlow<WorkbenchState> = mutable.asStateFlow()
    private val storage = ProjectStorage(File(context.filesDir, "pocket-workbench"), context.filesDir)
    private val rpc = RpcClient(scope)
    private val preferenceWriteLock = Mutex()
    private var saveEnabled = false
    private val binary get() = File(context.applicationInfo.nativeLibraryDir, "libcodex.so")
    val runtimeBundled by lazy { binary.isFile }
    val workspacePath get() = state.value.workspacePath

    init {
        scope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) { storage.initialize() }
                mutable.update { it.withProject(snapshot, storage) }
                saveEnabled = true
                refreshFiles()
            } catch (error: Exception) {
                mutable.update { it.copy(loaded = true, error = "Could not open private project storage. Existing files were preserved. ${error.message ?: "Restart the app after checking storage space."}") }
            }
        }
        scope.launch {
            state.map { current ->
                if (current.loaded && !current.projectLoading && current.selectedProjectId != null) {
                    current.selectedProjectId to current.saved
                } else null
            }.filterNotNull().distinctUntilChanged().debounce(600).collect { (projectId, saved) ->
                if (saveEnabled) try { withContext(Dispatchers.IO) { storage.writeChats(projectId, saved) } }
                catch (error: Exception) { showError("Could not save this project's conversation. Free some storage and try again.") }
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
    fun selectChat(id: String) = mutable.update { current ->
        if (current.saved.chats.any { it.id == id }) current.copy(saved = current.saved.copy(selected = id)) else current
    }
    fun renameChat(id: String, title: String) {
        if (!saveEnabled || state.value.projectLoading) return
        try {
            val saved = state.value.saved.renamedChat(id, title)
            mutable.update { it.copy(saved = saved) }
        } catch (error: IllegalArgumentException) {
            showError(error.message ?: "Could not rename conversation.")
        }
    }
    fun newChat() {
        if (!saveEnabled || !state.value.loaded || state.value.projectLoading || state.value.activeChat != null) return
        val chat = Chat()
        mutable.update { it.copy(saved = SavedState(listOf(chat) + it.saved.chats, chat.id)) }
    }
    fun selectProject(id: String) {
        val current = state.value
        if (!canSwitchProject(current)) return showError("Stop the runtime and active task before switching projects.")
        if (current.selectedProjectId == id) return
        if (current.projects.none { it.id == id }) return showError("Project no longer exists.")
        mutable.update { it.copy(projectLoading = true) }
        scope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    storage.writeChats(current.selectedProjectId!!, current.saved)
                    storage.selectProject(id)
                }
                mutable.update { it.withProject(snapshot, storage) }
            } catch (error: Exception) {
                mutable.update { it.copy(projectLoading = false, error = error.message ?: "Could not switch projects.") }
            }
        }
    }
    fun createProject(name: String) {
        val current = state.value
        if (!canSwitchProject(current)) return showError("Stop the runtime and active task before creating a project.")
        mutable.update { it.copy(projectLoading = true) }
        scope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    storage.writeChats(current.selectedProjectId!!, current.saved)
                    storage.createProject(name)
                }
                mutable.update { it.withProject(snapshot, storage) }
            } catch (error: Exception) {
                mutable.update { it.copy(projectLoading = false, error = error.message ?: "Could not create project.") }
            }
        }
    }
    fun startRuntime() {
        val projectId = state.value.selectedProjectId
        if (!state.value.loaded || state.value.projectLoading || projectId == null || state.value.connected || state.value.connecting) return
        mutable.update { it.copy(connecting = true, modelLoading = true, error = null) }
        scope.launch {
            try {
                val runtimeDir = withContext(Dispatchers.IO) { RuntimeEnvironment.prepare(context, storage.runtimeDirectory) }
                rpc.connect(binary, storage.codexHome(projectId), storage.workspace(projectId), context.applicationInfo.nativeLibraryDir, runtimeDir)
                mutable.update { it.copy(connected = true, status = "On-device runtime ready") }
                try {
                    refreshModelOptions(projectId)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    clearUnavailableModels(projectId)
                    showError(error.message ?: "Could not load models supported by this runtime.")
                }
                readAccount()
            } catch (error: Exception) {
                rpc.close()
                mutable.update { it.copy(connected = false, modelLoading = false) }
                showError(error.message ?: "Unable to start local runtime")
            } finally { mutable.update { it.copy(connecting = false) } }
        }
    }
    fun selectModel(modelId: String) {
        val current = state.value
        if (!current.connected || current.activeChat != null || current.modelLoading) return
        val model = current.modelOptions.firstOrNull { it.id == modelId } ?: return showError("That model is not available from the runtime.")
        persistModelPreference(current, resolveModelPreference(
            current.modelOptions,
            ModelPreference(model.id, current.selectedEffortId)
        ))
    }
    fun selectReasoningEffort(effortId: String) {
        val current = state.value
        if (!current.connected || current.activeChat != null || current.modelLoading) return
        val model = current.modelOptions.firstOrNull { it.id == current.selectedModelId }
            ?: return showError("Select an available model first.")
        if (model.reasoningOptions.none { it.id == effortId }) return showError("That reasoning level is not supported by this model.")
        persistModelPreference(current, ModelPreference(model.id, effortId))
    }
    private fun persistModelPreference(current: WorkbenchState, preference: ModelPreference) {
        val projectId = current.selectedProjectId ?: return
        mutable.update {
            if (it.selectedProjectId == projectId) it.copy(
                selectedModelId = preference.modelId,
                selectedEffortId = preference.effortId
            ) else it
        }
        scope.launch {
            try {
                preferenceWriteLock.withLock {
                    withContext(Dispatchers.IO) { storage.writeModelPreference(projectId, preference) }
                }
            } catch (error: Exception) {
                showError(error.message ?: "Could not save this project's model preference.")
            }
        }
    }
    private suspend fun loadAvailableModels(): List<AvailableModel> {
        val models = ArrayList<AvailableModel>()
        val visitedCursors = HashSet<String>()
        var cursor: String? = null
        do {
            val params = JSONObject().put("limit", 100)
            cursor?.let { params.put("cursor", it) }
            val result = rpc.request("model/list", params)
            models += ModelCatalogCodec.decode(result)
            cursor = result.optionalString("nextCursor")
            if (cursor != null) check(visitedCursors.add(cursor)) { "The runtime returned a repeated model-list cursor." }
            check(models.size <= 2_000) { "The runtime advertised too many models." }
        } while (cursor != null)
        return models
    }
    private suspend fun refreshModelOptions(projectId: String) {
        val models = loadAvailableModels()
        val saved = withContext(Dispatchers.IO) { storage.projectPreferences(projectId).read() }
        val preference = resolveModelPreference(models, saved)
        mutable.update {
            if (it.selectedProjectId == projectId) it.copy(
                modelOptions = models,
                selectedModelId = preference.modelId,
                selectedEffortId = preference.effortId,
                modelLoading = false
            ) else it
        }
    }
    private fun reloadModelOptions() {
        val current = state.value
        val projectId = current.selectedProjectId ?: return
        if (!current.connected || current.modelLoading) return
        mutable.update { if (it.selectedProjectId == projectId) it.copy(modelLoading = true) else it }
        scope.launch {
            try { refreshModelOptions(projectId) }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                clearUnavailableModels(projectId)
                showError(error.message ?: "Could not refresh available models.")
            }
        }
    }
    private fun clearUnavailableModels(projectId: String) {
        mutable.update {
            if (it.selectedProjectId == projectId) it.copy(
                modelLoading = false,
                modelOptions = emptyList(),
                selectedModelId = null,
                selectedEffortId = null
            ) else it
        }
    }
    fun stopRuntime() { rpc.close(); mutable.update { it.copy(connected = false, connecting = false, modelLoading = false, activeChat = null, turnId = null, approvals = emptyList(), status = "Runtime stopped") } }
    suspend fun checkRuntime(): String {
        val workspace = requireNotNull(state.value.selectedProjectId?.let(storage::workspace)) { "No project is selected." }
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
        try { rpc.request("account/logout");         mutable.update {
            it.copy(account = null, loginCode = null, loginUrl = null, modelOptions = emptyList(), selectedModelId = null, selectedEffortId = null)
        } }
        catch (error: Exception) { showError(error.message ?: "Sign-out failed") }
    }
    fun send(text: String): Boolean {
        if (text.isBlank() || state.value.activeChat != null || !saveEnabled) return false
        if (!state.value.connected || state.value.account == null) {
            showError("Connect the on-device runtime and sign in before sending. Your draft stays here."); return false
        }
        if (state.value.chat == null) newChat()
        val chat = state.value.chat ?: return false
        val workspacePath = state.value.workspacePath
        val message = Message(role = "user", text = text.trim())
        updateChat(chat.id) { it.copy(title = if (it.messages.isEmpty()) text.trim().take(48) else it.title, messages = it.messages + message) }
        mutable.update { it.copy(activeChat = chat.id, status = "Starting task…") }
        scope.launch {
            try {
                val threadId = if (chat.threadId == null) {
                    // Keep the strict upstream sandbox. Do not silently disable it if Android lacks support.
                    val response = rpc.request("thread/start", JSONObject().put("cwd", workspacePath).put("approvalPolicy", "on-request").put("sandbox", "workspace-write"))
                    response.getJSONObject("thread").getString("id").also { id -> updateChat(chat.id) { it.copy(threadId = id) } }
                } else {
                    rpc.request("thread/resume", JSONObject().put("threadId", chat.threadId)); chat.threadId
                }
                val latest = state.value
                val selectedModel = latest.modelOptions.firstOrNull { it.id == latest.selectedModelId }
                val params = JSONObject().put("threadId", threadId)
                    .put("input", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
                modelTurnParameters(selectedModel, latest.selectedEffortId).let { selection ->
                    selection.keys().forEach { key -> params.put(key, selection.get(key)) }
                }
                val result = rpc.request("turn/start", params)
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
            "runtime/disconnected" -> mutable.update { it.copy(connected = false, modelLoading = false, activeChat = null, turnId = null, approvals = emptyList(), status = "Runtime stopped") }
            "account/updated" -> try {
                readAccount()
                reloadModelOptions()
            } catch (error: Exception) { showError("Could not refresh account") }
            "account/login/completed" -> {
                mutable.update { it.copy(loginCode = null, loginUrl = null) }
                if (!params.optBoolean("success")) showError(params.optString("error", "Sign-in failed"))
                else reloadModelOptions()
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
    fun refreshFiles() {
        val projectId = state.value.selectedProjectId ?: return
        val projectWorkspace = storage.workspace(projectId)
        scope.launch {
            val files = withContext(Dispatchers.IO) { projectWorkspace.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty() }
            mutable.update { if (it.selectedProjectId == projectId) it.copy(files = files) else it }
        }
    }
    suspend fun readFile(name: String): String = withContext(Dispatchers.IO) {
        val workspace = selectedWorkspace()
        val file = File(workspace, name)
        require(file.canonicalFile.parentFile == workspace.canonicalFile) { "File outside workspace" }
        require(file.length() <= 256_000) { "This file is too large for the preview (250 KB limit)." }
        file.readText()
    }
    fun createNote(name: String, content: String) {
        val workspace = selectedWorkspaceOrNull() ?: return showError("Wait for the selected project to finish loading.")
        scope.launch {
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
    }
    suspend fun saveFile(name: String, original: String, content: String) {
        val workspace = selectedWorkspace()
        withContext(Dispatchers.IO) {
            val file = File(workspace, name)
            require(file.canonicalFile.parentFile == workspace.canonicalFile) { "File outside workspace" }
            check(file.isFile && file.readText() == original) { "The file changed since you opened it. Reopen it before saving." }
            val atomic = android.util.AtomicFile(file)
            val output = atomic.startWrite()
            try { output.write(content.toByteArray()); atomic.finishWrite(output) }
            catch (error: Exception) { atomic.failWrite(output); throw error }
        }
    }

    private fun selectedWorkspace(): File =
        selectedWorkspaceOrNull() ?: throw IllegalStateException("Wait for the selected project to finish loading.")

    private fun selectedWorkspaceOrNull(): File? =
        state.value.selectedProjectId?.takeIf { state.value.loaded && !state.value.projectLoading }?.let(storage::workspace)

    private fun canSwitchProject(current: WorkbenchState): Boolean {
        if (!saveEnabled || !current.loaded || current.projectLoading) return false
        if (current.connected || current.connecting || current.activeChat != null) return false
        return true
    }

    private fun WorkbenchState.withProject(snapshot: ProjectSnapshot, storage: ProjectStorage): WorkbenchState {
        val path = storage.projectDirectory(snapshot.project.id).absolutePath
        return copy(
            saved = snapshot.saved,
            loaded = true,
            projects = snapshot.catalog.projects,
            selectedProjectId = snapshot.project.id,
            projectLoading = false,
            modelOptions = emptyList(),
            selectedModelId = snapshot.modelPreference.modelId,
            selectedEffortId = snapshot.modelPreference.effortId,
            modelLoading = false,
            account = null,
            loginCode = null,
            loginUrl = null,
            appRootPath = storage.root.absolutePath,
            projectPath = path,
            workspacePath = storage.workspace(snapshot.project.id).absolutePath,
            assetsPath = storage.assets(snapshot.project.id).absolutePath,
            files = snapshot.files
        )
    }
}
