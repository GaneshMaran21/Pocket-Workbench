package dev.pocketworkbench.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import java.util.UUID
import dev.pocketworkbench.runtime.RpcClient
import dev.pocketworkbench.runtime.LocalToolchains
import dev.pocketworkbench.runtime.DevelopmentToolCatalog
import dev.pocketworkbench.runtime.LocalToolStatus
import dev.pocketworkbench.runtime.RuntimeEnvironment
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class WorkspaceEntry(val name: String, val path: String, val directory: Boolean)

data class Approval(val id: Any, val title: String, val detail: String, val itemId: String? = null, val threadId: String? = null)
data class WorkbenchState(
    val saved: SavedState = SavedState(), val loaded: Boolean = false,
    val connected: Boolean = false, val connecting: Boolean = false,
    val account: String? = null, val activeChat: String? = null, val turnId: String? = null,
    val status: String = "Ready when you are", val error: String? = null,
    val loginCode: String? = null, val loginUrl: String? = null, val accountBusy: Boolean = false,
    val approvals: List<Approval> = emptyList(), val questions: List<AgentQuestionRequest> = emptyList(), val files: List<String> = emptyList(),
    val workspaceRevision: Long = 0,
    val projects: List<Project> = emptyList(), val selectedProjectId: String? = null,
    val projectLoading: Boolean = false, val appRootPath: String = "",
    val projectPath: String = "", val workspacePath: String = "", val assetsPath: String = "",
    val modelOptions: List<AvailableModel> = emptyList(), val selectedModelId: String? = null,
    val selectedEffortId: String? = null, val modelLoading: Boolean = false,
    val tools: List<LocalToolStatus> = DevelopmentToolCatalog.statuses(emptyMap(), DevelopmentToolCatalog.defaultPackages),
    val availableTools: Map<String, String> = emptyMap(),
    val enabledToolPackages: Set<String> = DevelopmentToolCatalog.defaultPackages,
    val dependencyOperation: String? = null, val dependencyResult: String? = null,
    val projectTasks: List<ProjectTask> = emptyList(),
    val toolsPrepared: Boolean = false, val toolsChecking: Boolean = false, val toolchainError: String? = null
) { val chat get() = saved.chats.find { it.id == saved.selected } }

@OptIn(FlowPreview::class)
class WorkbenchRepository(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(WorkbenchState())
    val state: StateFlow<WorkbenchState> = mutable.asStateFlow()
    private val storage = ProjectStorage(File(context.filesDir, "pocket-workbench"), context.filesDir)
    private val rpc = RpcClient(scope)
    private val preferenceWriteLock = Mutex()
    private val checkpointLock = Mutex()
    private data class Checkpoint(val projectId: String, val saved: SavedState, val tasks: List<ProjectTask>)
    private var lastCheckpoint: Checkpoint? = null
    private var checkpointDirty = false
    private var streamFlush: Job? = null
    private val streamedMessages = linkedMapOf<Pair<String, String>, StringBuilder>()
    private var saveEnabled = false
    private var runtimeAttempt = 0L
    private val runtimeConnectLock = Mutex()
    private val runtimePreferences = context.getSharedPreferences("runtime-preferences", Context.MODE_PRIVATE)
    val resumeRuntimeOnOpen: Boolean get() = runtimePreferences.getBoolean("resume-on-open", false)
    fun rememberRuntimeEnabled(enabled: Boolean) {
        runtimePreferences.edit().putBoolean("resume-on-open", enabled).apply()
    }
    private val binary get() = File(context.applicationInfo.nativeLibraryDir, "libcodex.so")
    val runtimeBundled by lazy { binary.isFile }
    val workspacePath get() = state.value.workspacePath

    init {
        scope.launch {
            try {
                val (snapshot, available, tasks) = withContext(Dispatchers.IO) {
                    val snapshot = storage.initialize()
                    Triple(snapshot, LocalToolchains.available(context), TaskHistoryStore(storage.projectDirectory(snapshot.project.id)).read())
                }
                mutable.update { it.copy(availableTools = available).withProject(snapshot, storage).copy(projectTasks = tasks) }
                saveEnabled = true
                refreshFiles()
            } catch (error: Exception) {
                mutable.update { it.copy(loaded = true, error = "Could not open private project storage. Existing files were preserved. ${error.message ?: "Restart the app after checking storage space."}") }
            }
        }
        scope.launch {
            state.map { current ->
                Triple(current.selectedProjectId, current.saved, current.projectTasks)
            }.distinctUntilChanged().collect {
                checkpointDirty = true
            }
        }
        scope.launch {
            while (isActive) {
                delay(1000)
                if (checkpointDirty) {
                    checkpointDirty = false
                    persistCheckpoint()
                }
            }
        }
        scope.launch {
            for (event in rpc.events) {
                try { if (rpc.isCurrentEvent(event)) handleEvent(event) }
                catch (error: Exception) {
                    if (error is CancellationException) throw error
                    showError(error.message ?: "Could not process a runtime update")
                }
            }
        }
    }
    private suspend fun persistCheckpoint(required: Boolean = false) {
        checkpointLock.withLock {
            val current = state.value
            val projectId = current.selectedProjectId ?: return@withLock
            if (!saveEnabled || current.projectLoading) return@withLock
            val checkpoint = Checkpoint(projectId, current.saved, current.projectTasks)
            if (checkpoint == lastCheckpoint) return@withLock
            try {
                withContext(Dispatchers.IO) {
                    if (lastCheckpoint?.projectId != projectId || lastCheckpoint?.saved != checkpoint.saved) storage.writeChats(projectId, checkpoint.saved)
                    if (lastCheckpoint?.projectId != projectId || lastCheckpoint?.tasks != checkpoint.tasks) TaskHistoryStore(storage.projectDirectory(projectId)).write(checkpoint.tasks)
                }
                lastCheckpoint = checkpoint
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                checkpointDirty = true
                showError("Could not save project progress. Check available storage.")
                if (required) throw IllegalStateException("Could not save the task before starting.")
            }
        }
    }

    fun flushProgress() {
        flushStreamedMessages()
        scope.launch { persistCheckpoint() }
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
        if (current.selectedProjectId == id) return
        if (current.projects.none { it.id == id }) return showError("Project no longer exists.")
        switchProject { storage.selectProject(id) }
    }

    fun createProject(name: String) = switchProject { storage.createProject(name) }

    private fun switchProject(openProject: () -> ProjectSnapshot) {
        val current = state.value
        if (!canSwitchProject(current)) return showError("Wait for the current task or sign-in to finish before switching projects.")
        mutable.update { it.copy(projectLoading = true) }
        scope.launch {
            try {
                val (snapshot, tasks) = checkpointLock.withLock {
                    withContext(Dispatchers.IO) {
                        val previousId = current.selectedProjectId!!
                        storage.writeChats(previousId, current.saved)
                        TaskHistoryStore(storage.projectDirectory(previousId)).write(current.projectTasks)
                        val opened = openProject()
                        opened to TaskHistoryStore(storage.projectDirectory(opened.project.id)).read()
                    }
                }
                val reconnect = state.value.connected
                if (reconnect) rpc.close()
                mutable.update {
                    it.withProject(snapshot, storage).copy(
                        projectTasks = tasks,
                        connected = false, connecting = reconnect, modelLoading = reconnect,
                        status = if (reconnect) "Connecting" else "Ready when you are"
                    )
                }
                if (reconnect) connectRuntime(snapshot.project.id)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutable.update { it.copy(projectLoading = false, error = error.message ?: "Could not open project.") }
            }
        }
    }

    fun startRuntime() {
        val projectId = state.value.selectedProjectId
        if (!state.value.loaded || state.value.projectLoading || projectId == null || state.value.connected || state.value.connecting) return
        mutable.update { it.copy(connecting = true, modelLoading = true, error = null) }
        scope.launch { connectRuntime(projectId) }
    }

    private suspend fun connectRuntime(projectId: String) {
        val attempt = ++runtimeAttempt
        runtimeConnectLock.withLock {
        try {
            val runtimeDir = withContext(Dispatchers.IO) { RuntimeEnvironment.prepare(context, storage.runtimeDirectory) }
            if (runtimeAttempt != attempt || !state.value.connecting || state.value.selectedProjectId != projectId) return
            var toolError: String? = null
            val toolchains = try {
                withContext(Dispatchers.IO) { LocalToolchains.prepare(context, runtimeDir, state.value.enabledToolPackages) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toolError = error.message ?: "Development tools could not be prepared."
                null
            }
            if (runtimeAttempt != attempt || !state.value.connecting || state.value.selectedProjectId != projectId) return
            mutable.update { it.copy(toolsPrepared = toolchains != null, toolchainError = toolError,
                tools = it.tools.map { tool -> tool.copy(version = null, error = null) }) }
            rpc.connect(binary, storage.codexHome(projectId), storage.workspace(projectId), context.applicationInfo.nativeLibraryDir, runtimeDir, toolchains)
            if (runtimeAttempt != attempt || !state.value.connecting || state.value.selectedProjectId != projectId) {
                if (runtimeAttempt == attempt) rpc.close()
                return
            }
            mutable.update { it.copy(connected = true, status = "On-device runtime ready") }
            try {
                refreshModelOptions(projectId)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (runtimeAttempt != attempt) return
                clearUnavailableModels(projectId)
                showError(error.message ?: "Could not load models supported by this runtime.")
            }
            if (runtimeAttempt == attempt) readAccount()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (runtimeAttempt != attempt) return
            rpc.close()
            mutable.update { it.copy(connected = false, modelLoading = false, toolsPrepared = false) }
            showError(error.message ?: "Unable to start local runtime")
        } finally { if (runtimeAttempt == attempt) mutable.update { it.copy(connecting = false) } }
        }
    }
    fun selectModel(modelId: String) {
        val current = state.value
        if (!current.connected || current.activeChat != null || current.modelLoading || current.projectLoading) return
        val model = current.modelOptions.firstOrNull { it.id == modelId } ?: return showError("That model is not available from the runtime.")
        persistModelPreference(current, resolveModelPreference(
            current.modelOptions,
            ModelPreference(model.id, current.selectedEffortId)
        ))
    }
    fun selectReasoningEffort(effortId: String) {
        val current = state.value
        if (!current.connected || current.activeChat != null || current.modelLoading || current.projectLoading) return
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
        if (!current.connected || current.modelLoading || current.projectLoading) return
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
    fun stopRuntime() { runtimeAttempt++; flushStreamedMessages(); finishProjectTasks(); rpc.close(); finishPendingActivity("Interrupted"); mutable.update { it.copy(connected = false, connecting = false, modelLoading = false, toolsPrepared = false, toolsChecking = false, activeChat = null, turnId = null, saved = it.saved.copy(activeChat = null, activeTurn = null), approvals = emptyList(), questions = emptyList(), loginCode = null, loginUrl = null, status = "Runtime stopped") }; flushProgress() }
    fun setProjectTool(packageName: String, enabled: Boolean) {
        val current = state.value
        if (!canSwitchProject(current)) return showError("Wait for the current operation to finish.")
        val projectId = current.selectedProjectId ?: return
        val group = DevelopmentToolCatalog.group(packageName.trim())
        if (!group.matches(Regex("[a-z0-9][a-z0-9+.-]{0,79}"))) return showError("Enter a valid native package name.")
        val packages = if (enabled) current.enabledToolPackages + group else current.enabledToolPackages - group
        if (packages == current.enabledToolPackages) return
        mutable.update { it.copy(projectLoading = true) }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { storage.writeToolPackages(projectId, packages) }
                val reconnect = state.value.connected &&
                    current.availableTools.values.any { DevelopmentToolCatalog.group(it) == group }
                if (reconnect) rpc.close()
                mutable.update {
                    it.copy(enabledToolPackages = packages,
                        tools = DevelopmentToolCatalog.statuses(it.availableTools, packages),
                        projectLoading = false, connected = if (reconnect) false else it.connected,
                        connecting = reconnect, modelLoading = reconnect,
                        toolsPrepared = if (reconnect) false else it.toolsPrepared)
                }
                if (reconnect) connectRuntime(projectId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutable.update { it.copy(projectLoading = false) }
                showError(error.message ?: "Could not save project tools.")
            }
        }
    }

    fun installProjectDependency(manager: String, specification: String) = installFolderDependency(manager, specification, "")

    fun installFolderDependency(manager: String, specification: String, folder: String) {
        val current = state.value
        val packageSpec = specification.trim()
        val fromManifest = packageSpec.isEmpty()
        val operationLabel = if (fromManifest) "project dependencies" else packageSpec
        if (!current.connected || !current.toolsPrepared || current.connecting || current.modelLoading ||
            current.projectLoading || current.activeChat != null || current.toolsChecking || current.accountBusy ||
            current.dependencyOperation != null || current.projectTasks.any { it.active && it.plan.serverPort == null }) return showError("Start the engine and wait for the current operation to finish.")
        if (current.tools.none { it.command == manager && it.packaged && it.enabled }) return showError("Enable the required package manager for this project.")
        val arguments = when (manager) {
            "npm" -> {
                if (fromManifest) {
                    listOf("npm", "install", "--ignore-scripts")
                } else {
                    if (!packageSpec.matches(Regex("(?:@[a-zA-Z0-9._-]+/)?[a-zA-Z0-9][a-zA-Z0-9._-]*(?:@[a-zA-Z0-9][a-zA-Z0-9.*+~^_-]*)?"))) return showError("Enter an npm package name, optionally with a version.")
                    listOf("npm", "install", "--ignore-scripts", "--", packageSpec)
                }
            }
            "pip" -> {
                if (fromManifest) {
                    listOf("pip", "install", "--only-binary=:all:", "--user", "-r", "requirements.txt")
                } else {
                    if (!packageSpec.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*(?:\\[[a-zA-Z0-9,._-]+\\])?(?:==[a-zA-Z0-9][a-zA-Z0-9.*+_-]*)?"))) return showError("Enter a Python package name, optionally with ==version.")
                    listOf("pip", "install", "--only-binary=:all:", "--user", "--", packageSpec)
                }
            }
            else -> return
        }
        val id = current.selectedProjectId ?: return
        mutable.update { it.copy(dependencyOperation = "Installing $operationLabel…", dependencyResult = null) }
        scope.launch {
            try {
                val directory = withContext(Dispatchers.IO) {
                    val workspace = storage.workspace(id)
                    val target = resolveWorkspacePath(workspace, folder)
                    require(target.isDirectory) { "This project folder no longer exists." }
                    if (fromManifest) {
                        val name = if (manager == "pip") "requirements.txt" else "package.json"
                        val manifest = resolveWorkspacePath(workspace, listOf(folder, name).filter { it.isNotEmpty() }.joinToString("/"))
                        require(manifest.isFile) { "This folder has no $name." }
                    }
                    target
                }
                val result = rpc.request("command/exec", JSONObject()
                    .put("command", JSONArray(arguments))
                    .put("cwd", directory.absolutePath)
                    .put("sandboxPolicy", JSONObject().put("type", "workspaceWrite")
                        .put("writableRoots", JSONArray().put(current.workspacePath)).put("networkAccess", true))
                    .put("timeoutMs", 180000), timeoutMs = 190000)
                val output = (result.optString("stdout") + "\n" + result.optString("stderr")).trim().takeLast(4000)
                mutable.update { if (it.selectedProjectId == id) it.copy(dependencyResult =
                    (if (result.optInt("exitCode", -1) == 0) "Installed $operationLabel." else "Installation failed.") +
                        if (output.isBlank()) "" else "\n$output") else it }
                refreshFiles()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutable.update { if (it.selectedProjectId == id) it.copy(dependencyResult = "Installation failed.\n" + error.message.orEmpty()) else it }
            } finally {
                mutable.update { if (it.selectedProjectId == id) it.copy(dependencyOperation = null) else it }
            }
        }
    }

    suspend fun projectRunInfo(folder: String = ""): ProjectRunInfo {
        val workspace = selectedWorkspace()
        return withContext(Dispatchers.IO) {
            val directory = resolveWorkspacePath(workspace, folder)
            require(directory.isDirectory) { "This project folder no longer exists." }
            fun relative(path: String) = listOf(folder, path).filter { it.isNotEmpty() }.joinToString("/")
            val manifest = runCatching { resolveWorkspacePath(workspace, relative("package.json")) }.getOrNull()
            val scripts = if (manifest?.isFile == true && manifest.length() <= 256_000) {
                runCatching { parseProjectScripts(manifest.readText()) }.getOrDefault(emptyList())
            } else emptyList()
            val sites = listOf("dist", "build", "out", "public", "").mapNotNull { child ->
                val siteFolder = relative(child)
                val indexPath = listOf(siteFolder, "index.html").filter { it.isNotEmpty() }.joinToString("/")
                val site = runCatching { resolveWorkspacePath(workspace, indexPath) }.getOrNull()
                if (site?.isFile == true) StaticSite(siteFolder, indexPath) else null
            }
            val children = directory.listFiles().orEmpty().filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            ProjectRunInfo(scripts, sites, children.filter { it.isFile }.map { it.name }.sorted(),
                children.filter { it.isDirectory && !it.name.startsWith(".") && it.name != "node_modules" }.map { it.name }.sorted())
        }
    }

    suspend fun projectStaticRoot(folder: String): File {
        val workspace = selectedWorkspace()
        return withContext(Dispatchers.IO) {
            val root = resolveWorkspacePath(workspace, folder)
            val index = resolveWorkspacePath(workspace, listOf(folder, "index.html").filter { it.isNotEmpty() }.joinToString("/"))
            require(root.isDirectory && index.isFile) { "This preview folder does not contain index.html." }
            root
        }
    }

    fun runProjectScript(script: ProjectScript, port: Int?, folder: String = "", allowNetwork: Boolean = false) {
        val projectId = state.value.selectedProjectId ?: return
        scope.launch {
            try {
                val plan = withContext(Dispatchers.IO) {
                    val workspace = storage.workspace(projectId)
                    val directory = resolveWorkspacePath(workspace, folder)
                    require(directory.isDirectory) { "This project folder no longer exists." }
                    fun relative(path: String) = listOf(folder, path).filter { it.isNotEmpty() }.joinToString("/")
                    val manifest = resolveWorkspacePath(workspace, relative("package.json"))
                    require(manifest.isFile && manifest.length() <= 256_000) { "package.json is missing or too large." }
                    val scripts = parseProjectScripts(manifest.readText())
                    val latest = scripts.firstOrNull { it.name == script.name } ?: error("That script no longer exists.")
                    val hasLifecycle = scripts.any { it.name == "pre${script.name}" || it.name == "post${script.name}" }
                    scriptTask(latest, port) { path -> !hasLifecycle && runCatching { resolveWorkspacePath(workspace, relative(path)).isFile }.getOrDefault(false) }
                        .let { it.copy(workingDirectory = folder, networkAccess = it.networkAccess || allowNetwork) }
                }
                if (state.value.selectedProjectId == projectId) runProjectTask(plan)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { showError(error.message ?: "Could not prepare the project script.") }
        }
    }

    suspend fun gitStatus(folder: String = ""): String {
        val current = state.value
        check(current.connected && current.toolsPrepared && current.tools.any { it.command == "git" && it.packaged && it.enabled }) { "Start the engine with Git enabled." }
        check(!current.projectLoading && current.activeChat == null && current.projectTasks.none { it.active && it.plan.serverPort == null }) { "Wait for the current task to finish." }
        val directory = withContext(Dispatchers.IO) { resolveWorkspacePath(File(current.workspacePath), folder).also { require(it.isDirectory) { "Choose a project folder." } } }
        val result = rpc.request("command/exec", JSONObject()
            .put("command", JSONArray(listOf("git", "status", "--short", "--branch")))
            .put("cwd", directory.absolutePath)
            .put("sandboxPolicy", JSONObject().put("type", "workspaceWrite").put("writableRoots", JSONArray().put(current.workspacePath)).put("networkAccess", false))
            .put("timeoutMs", 10000))
        check(result.optInt("exitCode", -1) == 0) { result.optString("stderr").ifBlank { "Git status failed." } }
        return result.optString("stdout").take(24_000)
    }

    fun runGitAction(action: String, value: String = "", folder: String = "") {
        val argument = value.trim()
        val args = when (action) {
            "init" -> listOf("git", "init")
            "log" -> listOf("git", "log", "-20", "--oneline", "--decorate")
            "diff" -> listOf("git", "diff", "--stat", "--")
            "stage" -> listOf("git", "add", "--", ".", ":(exclude).pocket-tools", ":(exclude)node_modules", ":(exclude,glob)**/node_modules/**")
            "commit" -> {
                if (argument.isBlank() || argument.length > 500) return showError("Enter a commit message.")
                listOf("git", "commit", "-m", argument)
            }
            "branch" -> {
                if (!argument.matches(Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,100}")) || ".." in argument) return showError("Enter a branch name.")
                listOf("git", "switch", "-c", argument)
            }
            "fetch" -> listOf("git", "fetch", "origin")
            "pull" -> listOf("git", "pull", "--ff-only", "origin")
            "push" -> listOf("git", "push", "origin", "HEAD")
            "identity-name" -> {
                if (argument.isBlank() || argument.length > 100 || argument.any(Char::isISOControl)) return showError("Enter your Git author name.")
                listOf("git", "config", "--local", "user.name", argument)
            }
            "identity-email" -> {
                if (!argument.matches(Regex("[^ @]+@[^ @]+")) || argument.length > 200 || argument.any(Char::isISOControl)) return showError("Enter your Git author email.")
                listOf("git", "config", "--local", "user.email", argument)
            }
            "remote", "clone" -> {
                val uri = runCatching { java.net.URI(argument) }.getOrNull()
                if (uri == null || uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null || uri.query != null || uri.fragment != null) {
                    return showError("Enter an HTTPS repository URL without credentials.")
                }
                if (action == "clone") listOf("git", "clone", "--", argument) else listOf("git", "remote", "add", "origin", argument)
            }
            else -> return
        }
        runProjectTask(ProjectTaskPlan("Git $action", args, "git", networkAccess = action in setOf("fetch", "pull", "push", "clone"), workingDirectory = folder))
    }

    suspend fun readProjectInstructions(): String {
        val workspace = selectedWorkspace()
        return withContext(Dispatchers.IO) {
            val file = resolveWorkspacePath(workspace, "AGENTS.md")
            if (!file.exists()) "" else {
                require(file.isFile && file.length() <= 256_000) { "Project instructions are too large to edit here." }
                file.readText()
            }
        }
    }

    suspend fun saveProjectInstructions(original: String, instructions: String) {
        check(canSwitchProject(state.value)) { "Wait for the current task to finish." }
        val workspace = selectedWorkspace()
        withContext(Dispatchers.IO) {
            val file = resolveWorkspacePath(workspace, "AGENTS.md")
            require(instructions.toByteArray().size <= 256_000) { "Instructions are too large." }
            check((if (file.exists()) file.readText() else "") == original) { "Instructions changed. Reopen them before saving." }
            val atomic = android.util.AtomicFile(file)
            val output = atomic.startWrite()
            try { output.write(instructions.toByteArray()); atomic.finishWrite(output) }
            catch (error: Exception) { atomic.failWrite(output); throw error }
        }
        refreshFiles()
    }

    suspend fun createProjectSkill(name: String, description: String, instructions: String) {
        check(canSwitchProject(state.value)) { "Wait for the current task to finish." }
        val content = skillMarkdown(name, description, instructions)
        val workspace = selectedWorkspace()
        withContext(Dispatchers.IO) {
            val file = resolveWorkspacePath(workspace, ".agents/skills/$name/SKILL.md")
            check(!file.exists()) { "This skill already exists. Edit its SKILL.md in the workspace." }
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs()) { "Could not create the skill folder." }
            val atomic = android.util.AtomicFile(file)
            val output = atomic.startWrite()
            try { output.write(content.toByteArray()); atomic.finishWrite(output) }
            catch (error: Exception) { atomic.failWrite(output); throw error }
        }
        refreshFiles()
    }

    suspend fun loadProjectFeatures(): ProjectFeatureState {
        val current = state.value
        check(current.connected && !current.connecting && !current.projectLoading) { "Start the engine first." }
        val errors = mutableListOf<String>()
        val skills = try {
            decodeSkills(rpc.request("skills/list", JSONObject().put("cwds", JSONArray().put(current.workspacePath)).put("forceReload", true)))
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { errors += "Skills: " + (error.message ?: "Unavailable"); emptyList() }
        val configured = try {
            val config = rpc.request("config/read", JSONObject().put("includeLayers", false)).optJSONObject("config")
            config?.optJSONObject("mcp_servers")?.keys()?.asSequence()?.sorted()?.toList().orEmpty()
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { errors += "MCP configuration: " + (error.message ?: "Unavailable"); emptyList() }
        val servers = try {
            decodeMcpServers(rpc.request("mcpServerStatus/list", JSONObject().put("limit", 100)))
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { errors += "MCP status: " + (error.message ?: "Unavailable"); emptyList() }
        return ProjectFeatureState(skills, servers, configured, errors)
    }

    suspend fun setSkillEnabled(skill: ProjectSkill, enabled: Boolean) {
        check(state.value.connected && canSwitchProject(state.value)) { "Wait for the current task to finish." }
        rpc.request("skills/config/write", JSONObject().put("path", skill.path).put("enabled", enabled))
    }

    suspend fun configureLocalMcp(name: String, command: String, arguments: List<String>) {
        val current = state.value
        check(current.connected && canSwitchProject(current)) { "Wait for the current task to finish." }
        require(name.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Enter a valid server name." }
        require(command in setOf("node", "python", "python3") && arguments.isNotEmpty()) { "Choose a local Node.js or Python program." }
        require(current.toolsPrepared && current.tools.any { it.command == (if (command == "python3") "python" else command) && it.packaged && it.enabled }) { "Enable the local interpreter first." }
        // Restrict the server entry point to a project file; no shell or remote execution host.
        val entry = withContext(Dispatchers.IO) {
            val workspace = File(current.workspacePath)
            resolveWorkspacePath(workspace, arguments.first()).also { require(it.isFile) { "Choose an existing local program." } }
        }
        val existing = rpc.request("config/read", JSONObject().put("includeLayers", false)).optJSONObject("config")?.optJSONObject("mcp_servers")?.optJSONObject(name)
        require(existing == null || !existing.optBoolean("enabled", true)) { "A server with this name already exists. Disable it first." }
        val value = JSONObject().put("command", command).put("args", JSONArray(listOf(entry.absolutePath) + arguments.drop(1))).put("enabled", true)
        rpc.request("config/value/write", JSONObject().put("keyPath", "mcp_servers.$name").put("value", value).put("mergeStrategy", "replace"))
        rpc.request("config/mcpServer/reload")
    }

    suspend fun disableLocalMcp(name: String) {
        check(state.value.connected && canSwitchProject(state.value)) { "Wait for the current task to finish." }
        require(name.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        rpc.request("config/value/write", JSONObject().put("keyPath", "mcp_servers.$name.enabled").put("value", false).put("mergeStrategy", "replace"))
        rpc.request("config/mcpServer/reload")
    }

    fun runProjectTask(plan: ProjectTaskPlan) {
        val current = state.value
        if (!current.connected || current.connecting || current.modelLoading || current.projectLoading || current.activeChat != null ||
            current.toolsChecking || current.dependencyOperation != null || current.accountBusy) return showError("Start the engine and wait for the current operation to finish.")
        if (current.projectTasks.any { it.active && it.plan.serverPort == null }) return showError("Wait for the running build or test to finish.")
        if (current.projectTasks.count { it.active } >= 4) return showError("Stop a running task before starting another.")
        if (plan.arguments.isEmpty()) return showError("Choose a command to run.")
        if (plan.serverPort != null && (plan.serverPort !in 1024..65535 || current.projectTasks.any { it.active && it.plan.serverPort == plan.serverPort })) {
            return showError("Choose an unused port between 1024 and 65535.")
        }
        if (plan.requiredTool != null && (!current.toolsPrepared || current.tools.none { it.command == plan.requiredTool && it.packaged && it.enabled })) {
            return showError("Enable and package ${plan.requiredTool} in this project's Development tools.")
        }
        val id = UUID.randomUUID().toString()
        val projectId = current.selectedProjectId ?: return
        val task = ProjectTask(id, plan)
        mutable.update { it.copy(projectTasks = (listOf(task) + it.projectTasks).let { tasks -> tasks.filter { item -> item.active } + tasks.filterNot { item -> item.active }.take(12) }) }
        scope.launch {
            try {
                persistCheckpoint(required = true)
                if (plan.serverPort != null && withContext(Dispatchers.IO) { localHttpReady(plan.serverPort) }) {
                    error("A local HTTP service already responds on port ${plan.serverPort}. Choose another port.")
                }
                val directory = withContext(Dispatchers.IO) {
                    resolveWorkspacePath(storage.workspace(projectId), plan.workingDirectory).also { require(it.isDirectory) { "This task folder no longer exists." } }
                }
                if (state.value.selectedProjectId != projectId || !state.value.projectTasks.any { it.id == id && it.active }) return@launch
                val parameters = JSONObject().put("command", JSONArray(plan.arguments))
                    .put("processId", id).put("streamStdoutStderr", true).put("outputBytesCap", 1_000_000)
                    .put("cwd", directory.absolutePath)
                    .put("env", JSONObject(mapOf(
                        "GOCACHE" to File(current.workspacePath, ".pocket-tools/go-cache").absolutePath,
                        "GOPATH" to File(current.workspacePath, ".pocket-tools/go").absolutePath,
                        "CARGO_HOME" to File(current.workspacePath, ".pocket-tools/cargo").absolutePath,
                        "GRADLE_USER_HOME" to File(current.workspacePath, ".pocket-tools/gradle").absolutePath
                    ) + plan.environment))
                    .put("sandboxPolicy", JSONObject().put("type", "workspaceWrite")
                        .put("writableRoots", JSONArray().put(current.workspacePath)).put("networkAccess", plan.networkAccess))
                if (plan.serverPort != null) parameters.put("disableTimeout", true) else parameters.put("timeoutMs", 600_000)
                updateProjectTask(id) { it.copy(status = ProjectTaskStatus.RUNNING) }
                val monitor = if (plan.serverPort != null) launch {
                    while (isActive && state.value.projectTasks.any { it.id == id && it.active }) {
                        val ready = withContext(Dispatchers.IO) { localHttpReady(plan.serverPort) }
                        updateProjectTask(id) { it.copy(previewReady = ready && it.active) }
                        delay(if (ready) 3000 else 900)
                    }
                } else null
                try {
                    val result = rpc.request("command/exec", parameters, timeoutMs = if (plan.serverPort != null) Long.MAX_VALUE else 610_000)
                    val exit = result.optInt("exitCode", -1)
                    updateProjectTask(id) {
                        if (!it.active) it else it.copy(
                            status = if (it.status == ProjectTaskStatus.STOPPING) ProjectTaskStatus.STOPPED else if (exit == 0) ProjectTaskStatus.SUCCEEDED else ProjectTaskStatus.FAILED,
                            exitCode = exit, previewReady = false,
                            output = (it.output + result.optString("stdout") + result.optString("stderr")).takeLast(48_000))
                    }
                } finally { monitor?.cancel() }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                updateProjectTask(id) { if (!it.active) it else it.copy(status = ProjectTaskStatus.FAILED, previewReady = false,
                    output = (it.output + "\n" + (error.message ?: "Task execution failed.")).takeLast(48_000)) }
            } finally {
                if (state.value.selectedProjectId == projectId) { refreshFiles(); flushProgress() }
            }
        }
    }

    fun stopProjectTask(id: String) {
        val task = state.value.projectTasks.firstOrNull { it.id == id && it.active } ?: return
        if (task.status == ProjectTaskStatus.STARTING) {
            updateProjectTask(id) { it.copy(status = ProjectTaskStatus.STOPPED, previewReady = false) }
            return
        }
        if (task.status == ProjectTaskStatus.STOPPING) return
        updateProjectTask(id) { it.copy(status = ProjectTaskStatus.STOPPING) }
        scope.launch {
            try {
                var terminated = false
                var lastError: Exception? = null
                repeat(3) {
                    if (!terminated && state.value.projectTasks.any { it.id == id && it.active }) {
                        try {
                            rpc.request("command/exec/terminate", JSONObject().put("processId", id))
                            terminated = true
                        } catch (error: CancellationException) { throw error }
                        catch (error: Exception) { lastError = error; delay(150) }
                    }
                }
                if (!terminated && state.value.projectTasks.any { it.id == id && it.active }) throw lastError ?: IllegalStateException("Could not stop the task.")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                updateProjectTask(id) { if (it.active) it.copy(status = ProjectTaskStatus.RUNNING) else it }
                showError(error.message ?: "Could not stop the task.")
            }
        }
    }

    private fun updateProjectTask(id: String, change: (ProjectTask) -> ProjectTask) = mutable.update { current ->
        current.copy(projectTasks = current.projectTasks.map { if (it.id == id) change(it) else it })
    }

    private fun recordProjectOutput(params: JSONObject) {
        val id = params.optString("processId")
        if (state.value.projectTasks.none { it.id == id }) return
        val bytes = runCatching { android.util.Base64.decode(params.optString("deltaBase64"), android.util.Base64.DEFAULT) }.getOrNull() ?: return
        val output = bytes.toString(Charsets.UTF_8)
        updateProjectTask(id) { task -> task.copy(output = (task.output + output +
            if (params.optBoolean("capReached")) "\n[Output capture limit reached]\n" else "").takeLast(48_000)) }
    }

    private fun finishProjectTasks() = mutable.update { current ->
        current.copy(projectTasks = current.projectTasks.map { if (it.active) it.copy(status = ProjectTaskStatus.STOPPED, previewReady = false) else it })
    }

    private fun localHttpReady(port: Int): Boolean {
        val connection = java.net.URL("http://127.0.0.1:$port/").openConnection() as java.net.HttpURLConnection
        return try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 700
            connection.readTimeout = 700
            connection.requestMethod = "HEAD"
            connection.responseCode in 100..599
        } catch (_: Exception) { false }
        finally { connection.disconnect() }
    }

    fun checkLocalTools() {
        val current = state.value
        if (!current.connected || !current.toolsPrepared || !canSwitchProject(current)) return
        val projectId = current.selectedProjectId ?: return
        mutable.update { it.copy(toolsChecking = true, tools = it.tools.map { tool -> tool.copy(version = null, error = null) }) }
        scope.launch {
            try {
                for (tool in current.tools.filter { it.packaged && it.enabled }) {
                    val command = tool.command
                    val arguments = DevelopmentToolCatalog.probe(command) ?: continue
                    if (!state.value.connected || state.value.selectedProjectId != projectId) break
                    val status = try {
                        val result = rpc.request("command/exec", JSONObject()
                            .put("command", JSONArray(arguments))
                            .put("cwd", current.workspacePath)
                            .put("sandboxPolicy", JSONObject().put("type", "workspaceWrite")
                                .put("writableRoots", JSONArray().put(current.workspacePath)).put("networkAccess", false))
                            .put("timeoutMs", 10000))
                        val output = (result.optString("stdout") + "\n" + result.optString("stderr")).trim()
                        if (result.optInt("exitCode", -1) == 0 && output.isNotBlank()) tool.copy(version = output.take(200), error = null)
                        else tool.copy(error = output.take(500).ifBlank { "Version command failed." })
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        tool.copy(error = error.message ?: "Version command failed.")
                    }
                    mutable.update { state ->
                        if (state.selectedProjectId == projectId && state.connected) state.copy(
                            tools = state.tools.map { if (it.command == command) status else it }
                        ) else state
                    }
                }
            } finally {
                mutable.update { it.copy(toolsChecking = false) }
            }
        }
    }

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
        if (!state.value.connected || state.value.projectLoading || state.value.accountBusy || state.value.connecting) return@launch
        mutable.update { it.copy(accountBusy = true) }
        try {
            val result = rpc.request("account/login/start", JSONObject().put("type", "chatgptDeviceCode"))
            val url = result.getString("verificationUrl")
            val parsed = android.net.Uri.parse(url)
            require(parsed.scheme == "https" && parsed.host in setOf("auth.openai.com", "auth0.openai.com", "chatgpt.com")) { "Unexpected sign-in URL" }
            mutable.update { it.copy(loginCode = result.getString("userCode"), loginUrl = url) }
        } catch (error: Exception) { showError(error.message ?: "Sign-in could not start") }
        finally { mutable.update { it.copy(accountBusy = false) } }
    }
    private suspend fun readAccount() {
        val projectId = state.value.selectedProjectId
        val result = rpc.request("account/read")
        val account = result.optJSONObject("account")
        mutable.update { if (it.selectedProjectId == projectId && it.connected) it.copy(account = account?.optString("email")?.takeIf(String::isNotBlank) ?: account?.optString("type")) else it }
    }
    fun signOut() = scope.launch {
        if (!state.value.connected || state.value.projectLoading || state.value.accountBusy || state.value.connecting) return@launch
        if (state.value.activeChat != null) { showError("Stop the current task before signing out."); return@launch }
        mutable.update { it.copy(accountBusy = true) }
        try { rpc.request("account/logout"); mutable.update {
            it.copy(account = null, loginCode = null, loginUrl = null, modelOptions = emptyList(), selectedModelId = null, selectedEffortId = null)
        } }
        catch (error: Exception) { showError(error.message ?: "Sign-out failed") }
        finally { mutable.update { it.copy(accountBusy = false) } }
    }
    fun send(text: String, attachments: List<Attachment> = emptyList()): Boolean {
        if (attachments.size > 5) { showError("Select up to five attachments per message."); return false }
        if ((text.isBlank() && attachments.isEmpty()) || state.value.activeChat != null || state.value.projectLoading || state.value.connecting || state.value.toolsChecking || state.value.dependencyOperation != null || state.value.projectTasks.any { it.active && it.plan.serverPort == null } || !saveEnabled) return false
        if (!state.value.connected || state.value.account == null) {
            showError("Connect the on-device runtime and sign in before sending. Your draft stays here."); return false
        }
        if (state.value.chat == null) newChat()
        val chat = state.value.chat ?: return false
        val workspacePath = state.value.workspacePath
        val message = Message(role = "user", text = text.trim(), attachments = attachments.toList())
        updateChat(chat.id) { it.copy(title = if (it.messages.isEmpty()) text.trim().ifBlank { attachments.firstOrNull()?.name.orEmpty() }.take(48) else it.title, messages = it.messages + message) }
        mutable.update { it.copy(activeChat = chat.id, saved = it.saved.copy(activeChat = chat.id, activeTurn = null), status = "Starting task…") }
        scope.launch {
            try {
                persistCheckpoint(required = true)
                if (state.value.activeChat != chat.id || !state.value.connected) return@launch
                val input = withContext(Dispatchers.IO) {
                    val workspace = File(workspacePath)
                    val files = attachments.map { attachment ->
                        val file = resolveWorkspacePath(workspace, attachment.path)
                        require(file.isFile && file.length() == attachment.size) { "An attached file changed or is no longer available." }
                        attachment to file
                    }
                    val prompt = buildString {
                        append(text.trim().ifBlank { "Please review the attached files." })
                        if (files.isNotEmpty()) {
                            append("\n\nAttached files in the project workspace (project-relative paths):")
                            files.forEach { (attachment, _) -> append("\n- ").append(attachment.path) }
                        }
                    }
                    JSONArray().put(JSONObject().put("type", "text").put("text", prompt)).apply {
                        files.filter { it.first.image }.forEach { (_, file) ->
                            put(JSONObject().put("type", "localImage").put("path", file.absolutePath))
                        }
                    }
                }
                val skillNames = Regex("""(?<![A-Za-z0-9_])\$([a-z0-9][a-z0-9-]{0,63})""").findAll(text)
                    .map { it.groupValues[1] }.toSet()
                if (skillNames.isNotEmpty()) {
                    val skills = try {
                        decodeSkills(rpc.request("skills/list", JSONObject().put("cwds", JSONArray().put(workspacePath))))
                    } catch (error: CancellationException) { throw error }
                    catch (_: Exception) { emptyList() }
                    skills.filter { it.enabled && it.name in skillNames }.distinctBy { it.name }.forEach {
                        input.put(JSONObject().put("type", "skill").put("name", it.name).put("path", it.path))
                    }
                }
                val threadId = if (chat.threadId == null) {
                    // Keep the strict upstream sandbox. Do not silently disable it if Android lacks support.
                    val response = rpc.request("thread/start", JSONObject().put("cwd", workspacePath).put("approvalPolicy", "on-request").put("sandbox", "workspace-write"))
                    response.getJSONObject("thread").getString("id").also { id -> updateChat(chat.id) { it.copy(threadId = id) } }
                } else {
                    rpc.request("thread/resume", JSONObject().put("threadId", chat.threadId)); chat.threadId
                }
                persistCheckpoint(required = true)
                if (state.value.activeChat != chat.id || !state.value.connected) return@launch
                val latest = state.value
                val selectedModel = latest.modelOptions.firstOrNull { it.id == latest.selectedModelId }
                val params = JSONObject().put("threadId", threadId)
                    .put("input", input)
                modelTurnParameters(selectedModel, latest.selectedEffortId).let { selection ->
                    selection.keys().forEach { key -> params.put(key, selection.get(key)) }
                }
                val result = rpc.request("turn/start", params)
                if (state.value.activeChat == chat.id) mutable.update {
                    val turnId = result.getJSONObject("turn").getString("id")
                    it.copy(turnId = turnId, saved = it.saved.copy(activeTurn = turnId), status = "Working on your phone")
                }
            } catch (error: Exception) {
                mutable.update { it.copy(activeChat = null, turnId = null, saved = it.saved.copy(activeChat = null, activeTurn = null), status = "Task could not start") }
                flushProgress()
                showError(error.message ?: "Task failed")
            }
        }
        return true
    }
    fun steerTurn(text: String) {
        val current = state.value
        val chat = current.saved.chats.firstOrNull { it.id == current.activeChat } ?: return
        val turn = current.turnId ?: return
        val thread = chat.threadId ?: return
        val prompt = text.trim()
        if (prompt.isEmpty() || prompt.length > 32_000) return
        scope.launch {
            try {
                rpc.request("turn/steer", JSONObject().put("threadId", thread).put("expectedTurnId", turn)
                    .put("input", JSONArray().put(JSONObject().put("type", "text").put("text", prompt))))
                updateChat(chat.id) { it.copy(messages = it.messages + Message(role = "user", text = prompt)) }
                flushProgress()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { showError(error.message ?: "Could not send the follow-up.") }
        }
    }

    fun reviewChanges() {
        val current = state.value
        if (!current.connected || current.account == null || !canSwitchProject(current)) return showError("Connect and wait for the current task to finish.")
        if (current.chat == null) newChat()
        val chat = state.value.chat ?: return
        updateChat(chat.id) { it.copy(title = if (it.messages.isEmpty()) "Review changes" else it.title,
            messages = it.messages + Message(role = "user", text = "Review my uncommitted changes.")) }
        mutable.update { it.copy(activeChat = chat.id, saved = it.saved.copy(activeChat = chat.id), status = "Reviewing changes…") }
        scope.launch {
            try {
                persistCheckpoint(required = true)
                val thread = chat.threadId ?: rpc.request("thread/start", JSONObject().put("cwd", current.workspacePath)
                    .put("approvalPolicy", "on-request").put("sandbox", "workspace-write")).getJSONObject("thread").getString("id")
                if (chat.threadId == null) updateChat(chat.id) { it.copy(threadId = thread) }
                else rpc.request("thread/resume", JSONObject().put("threadId", thread))
                persistCheckpoint(required = true)
                if (state.value.activeChat != chat.id || !state.value.connected) return@launch
                val response = rpc.request("review/start", JSONObject().put("threadId", thread).put("delivery", "inline")
                    .put("target", JSONObject().put("type", "uncommittedChanges")))
                if (state.value.activeChat == chat.id) mutable.update {
                    val id = response.getJSONObject("turn").getString("id")
                    it.copy(turnId = id, saved = it.saved.copy(activeTurn = id))
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                mutable.update { it.copy(activeChat = null, turnId = null, saved = it.saved.copy(activeChat = null, activeTurn = null)) }
                showError(error.message ?: "Could not start review.")
                flushProgress()
            }
        }
    }

    fun cancel() = scope.launch {
        val current = state.value
        val chat = current.saved.chats.find { it.id == current.activeChat } ?: return@launch
        val turn = current.turnId ?: return@launch
        try { rpc.request("turn/interrupt", JSONObject().put("threadId", chat.threadId).put("turnId", turn)); mutable.update { it.copy(status = "Stopping…") } }
        catch (error: Exception) { showError(error.message ?: "Could not stop task") }
    }
    fun answerQuestions(request: AgentQuestionRequest, answers: Map<String, String>) {
        if (state.value.questions.none { it.id == request.id }) return
        val result = JSONObject()
        request.questions.forEach { question ->
            val answer = answers[question.id]?.trim().orEmpty()
            if (answer.isBlank()) return
            result.put(question.id, JSONObject().put("answers", JSONArray().put(answer)))
        }
        scope.launch {
            try {
                rpc.reply(request.id, JSONObject().put("answers", result))
                mutable.update { it.copy(questions = it.questions.filterNot { item -> item.id == request.id }) }
            } catch (error: Exception) { showError(error.message ?: "Could not send answers.") }
        }
    }

    fun approve(approval: Approval, accept: Boolean) = scope.launch {
        try {
            rpc.reply(approval.id, JSONObject().put("decision", if (accept) "accept" else "decline"))
            mutable.update { it.copy(approvals = it.approvals.filterNot { a -> a.id == approval.id }) }
        } catch (error: Exception) { showError(error.message ?: "Could not send decision") }
    }
    private suspend fun handleEvent(event: JSONObject) {
        val method = event.optString("method"); val params = event.optJSONObject("params") ?: JSONObject()
        if (method != "item/agentMessage/delta") flushStreamedMessages()
        if (event.has("id")) {
            if (method in setOf("item/tool/requestUserInput", "tool/requestUserInput")) {
                val request = decodeAgentQuestions(event.get("id"), params)
                if (request == null) rpc.reject(event.get("id"))
                else mutable.update { it.copy(questions = it.questions + request) }
                return
            }
            if (method in setOf("item/commandExecution/requestApproval", "item/fileChange/requestApproval")) {
                val approval = Approval(event.get("id"), if (method.contains("commandExecution")) "Run this command?" else "Allow file changes?", params.optString("command", params.optString("reason", "Review this action before continuing.")),
                    params.optString("itemId").takeIf { it.isNotBlank() }, params.optString("threadId").takeIf { it.isNotBlank() })
                mutable.update { it.copy(approvals = it.approvals + approval) }
            } else rpc.reject(event.get("id"))
            return
        }
        when (method) {
            "serverRequest/resolved" -> {
                val id = params.opt("requestId")?.toString()
                mutable.update { it.copy(questions = it.questions.filterNot { request -> request.id.toString() == id },
                    approvals = it.approvals.filterNot { request -> request.id.toString() == id }) }
            }
            "runtime/disconnected" -> {
                finishPendingActivity("Interrupted")
                finishProjectTasks()
                mutable.update { it.copy(connected = false, modelLoading = false, toolsPrepared = false, toolsChecking = false, activeChat = null, turnId = null, saved = it.saved.copy(activeChat = null, activeTurn = null), approvals = emptyList(), questions = emptyList(), status = "Runtime stopped") }
                flushProgress()
            }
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
                val id = params.optString("itemId").takeIf { it.isNotBlank() } ?: return
                val buffer = streamedMessages.getOrPut(chat.id to id) { StringBuilder() }
                val delta = params.optString("delta")
                buffer.append(delta.take((200_000 - buffer.length).coerceAtLeast(0)))
                if (streamFlush?.isActive != true) streamFlush = scope.launch {
                    delay(48)
                    flushStreamedMessages()
                }
            }
            "item/commandExecution/outputDelta" -> {
                val chat = state.value.saved.chats.find { it.threadId == params.optString("threadId") } ?: return
                val id = params.optString("itemId")
                val delta = params.optString("delta")
                updateChat(chat.id) { current ->
                    current.copy(messages = current.messages.map { message ->
                        if (message.id == id && message.role == "activity") message.copy(text = (message.text + delta).takeLast(24_000)) else message
                    })
                }
            }
            "command/exec/outputDelta" -> recordProjectOutput(params)
            "turn/plan/updated" -> {
                val chat = state.value.saved.chats.find { it.threadId == params.optString("threadId") } ?: return
                val turn = params.optString("turnId").takeIf { it.isNotBlank() } ?: return
                val plan = params.optJSONArray("plan") ?: return
                val detail = (0 until plan.length()).mapNotNull { index ->
                    plan.optJSONObject(index)?.let { step -> "${step.optString("status")}: ${step.optString("step")}" }
                }.joinToString("\n")
                val message = Message("plan:$turn", "activity", detail, "Task plan", "Updated")
                updateChat(chat.id) { it.copy(messages = if (it.messages.any { item -> item.id == message.id })
                    it.messages.map { item -> if (item.id == message.id) message else item } else it.messages + message) }
            }
            "turn/diff/updated" -> recordTurnDiff(params)
            "item/started" -> recordActivity(params, completed = false)
            "item/completed" -> {
                recordActivity(params, completed = true)
                val item = params.optJSONObject("item") ?: return
                if (item.optString("type") in setOf("agentMessage", "exitedReviewMode")) {
                    val chat = state.value.saved.chats.find { it.threadId == params.optString("threadId") } ?: return
                    val message = Message(item.getString("id"), "assistant", item.optString(if (item.optString("type") == "exitedReviewMode") "review" else "text").take(200_000))
                    updateChat(chat.id) { c -> c.copy(messages = if (c.messages.any { it.id == message.id }) c.messages.map { if (it.id == message.id) message else it } else c.messages + message) }
                }
            }
            "turn/completed" -> {
                val current = state.value
                val active = current.saved.chats.firstOrNull { it.id == current.activeChat } ?: return
                if (params.optString("threadId") != active.threadId) return
                val turn = params.optJSONObject("turn")
                if (current.turnId != null && turn?.optString("id") != current.turnId) return
                finishPendingActivity(if (turn?.optString("status") == "interrupted") "Interrupted" else "Ended")
                mutable.update { it.copy(activeChat = null, turnId = null, saved = it.saved.copy(activeChat = null, activeTurn = null), approvals = emptyList(), questions = emptyList(), status = if (turn?.optString("status") == "interrupted") "Task stopped" else "Task finished") }
                turn?.optJSONObject("error")?.optString("message")?.let(::showError)
                refreshFiles()
                flushProgress()
            }
            "error" -> showError(params.optJSONObject("error")?.optString("message") ?: "The agent encountered an error")
        }
    }
    private fun flushStreamedMessages() {
        if (streamedMessages.isEmpty()) return
        streamFlush?.cancel()
        streamFlush = null
        val pending = streamedMessages.toMap()
        streamedMessages.clear()
        for ((key, buffer) in pending) {
            updateChat(key.first) { chat ->
                val previous = chat.messages.firstOrNull { it.id == key.second }
                if (previous == null) chat.copy(messages = chat.messages + Message(key.second, "assistant", buffer.toString()))
                else chat.copy(messages = chat.messages.map { if (it.id == key.second) it.copy(text = (it.text + buffer).take(200_000)) else it })
            }
        }
    }

    private fun finishPendingActivity(status: String) {
        val chatId = state.value.activeChat ?: return
        updateChat(chatId) { chat ->
            val messages = chat.messages.map {
                if (it.role == "activity" && it.activityStatus in setOf("Working", "In progress")) it.copy(activityStatus = status) else it
            }
            chat.copy(messages = if (status == "Interrupted") messages + Message(
                role = "activity", text = "The previous task stopped before completion. Review the workspace before continuing.",
                activityTitle = "Task interrupted", activityStatus = "Interrupted"
            ) else messages)
        }
    }

    private fun recordActivity(params: JSONObject, completed: Boolean) {
        val item = params.optJSONObject("item") ?: return
        val title = when (item.optString("type")) {
            "commandExecution" -> "Command execution"
            "fileChange" -> "File changes"
            "mcpToolCall" -> "Tool call"
            "webSearch" -> "Web search"
            "plan" -> "Plan"
            else -> return
        }
        val chat = state.value.saved.chats.find { it.threadId == params.optString("threadId") } ?: return
        val id = item.optString("id").takeIf { it.isNotBlank() } ?: return
        val status = when (item.optString("status")) {
            "completed" -> "Completed"
            "failed" -> "Failed"
            "declined" -> "Declined"
            "inProgress" -> "In progress"
            else -> null
        } ?: if (completed) "Completed" else "Working"
        val changes = if (item.optString("type") == "fileChange") readFileChanges(item.optJSONArray("changes")) else emptyList()
        val detail = when (item.optString("type")) {
            "commandExecution" -> listOfNotNull(
                item.optString("command").takeIf { it.isNotBlank() },
                item.optString("aggregatedOutput").takeIf { it.isNotBlank() }
            ).joinToString("\n\n") + if (!completed) "\n" else ""
            "fileChange" -> changes.joinToString("\n") { it.path }
            "mcpToolCall" -> listOf(item.optString("server"), item.optString("tool")).filter { it.isNotBlank() }.joinToString(" / ")
            "webSearch" -> item.optString("query")
            "plan" -> item.optString("text")
            else -> ""
        }
        val activity = Message(id = id, role = "activity", text = detail.take(12_000), activityTitle = title, activityStatus = status, changes = changes)
        updateChat(chat.id) { current ->
            val previous = current.messages.firstOrNull { it.id == id }
            val updated = if (previous != null) activity.copy(
                text = activity.text.ifBlank { previous.text },
                changes = activity.changes.ifEmpty { previous.changes }
            ) else activity
            current.copy(messages = if (previous == null) current.messages + updated else current.messages.map { if (it.id == id) updated else it })
        }
    }

    private fun readFileChanges(items: JSONArray?): List<CodeChange> {
        if (items == null) return emptyList()
        val result = ArrayList<CodeChange>()
        var remaining = 200_000
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val path = item.optString("path").takeIf { it.isNotBlank() } ?: continue
            val relative = workspaceRelativePath(path)
            val kindObject = item.optJSONObject("kind")
            val kind = kindObject?.optString("type")?.takeIf { it.isNotBlank() }
                ?: item.optString("kind").takeIf { it in setOf("add", "delete", "update") } ?: "update"
            val movedTo = kindObject?.optString("movePath")?.takeIf { it.isNotBlank() && it != "null" }?.let(::workspaceRelativePath)
            val displayPath = relative ?: File(path).name.ifBlank { "External change" }
            val diff = item.optString("diff")
            val captured = diff.take(remaining)
            remaining -= captured.length
            result += CodeChange(if (movedTo != null) "$displayPath → $movedTo" else displayPath,
                kind, captured, movedTo ?: relative, captured.length < diff.length)
        }
        return result
    }

    private fun workspaceRelativePath(path: String): String? {
        val workspace = state.value.workspacePath.takeIf { it.isNotBlank() } ?: return null
        val relative = if (File(path).isAbsolute) {
            // Android can expose the same private folder through /data/user/0 and /data/data.
            val root = runCatching { File(workspace).canonicalPath }.getOrNull() ?: return null
            val candidate = runCatching { File(path).canonicalPath }.getOrNull() ?: return null
            if (!candidate.startsWith(root + File.separator)) return null
            candidate.removePrefix(root + File.separator)
        } else path
        return relative.takeIf { it.isNotBlank() && it.split('/').none { part -> part.isEmpty() || part == "." || part == ".." } }
    }

    private fun recordTurnDiff(params: JSONObject) {
        val chat = state.value.saved.chats.find { it.threadId == params.optString("threadId") } ?: return
        val turnId = params.optString("turnId").takeIf { it.isNotBlank() } ?: return
        val diff = params.optString("diff")
        val id = "turn-diff:$turnId"
        updateChat(chat.id) { current ->
            if (diff.isBlank()) current.copy(messages = current.messages.filterNot { it.id == id })
            else {
                val captured = diff.take(200_000)
                val message = Message(id, "activity", "", "Turn changes", "Updated",
                    changes = listOf(CodeChange("Turn changes", "unified", captured, truncated = captured.length < diff.length)))
                current.copy(messages = if (current.messages.any { it.id == id }) current.messages.map { if (it.id == id) message else it } else current.messages + message)
            }
        }
    }

    private fun updateChat(id: String, change: (Chat) -> Chat) = mutable.update { state -> state.copy(saved = state.saved.copy(chats = state.saved.chats.map { if (it.id == id) change(it) else it })) }
    fun refreshFiles() {
        val projectId = state.value.selectedProjectId ?: return
        val projectWorkspace = storage.workspace(projectId)
        scope.launch {
            val files = withContext(Dispatchers.IO) { projectWorkspace.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty() }
            mutable.update { if (it.selectedProjectId == projectId) it.copy(files = files, workspaceRevision = it.workspaceRevision + 1) else it }
        }
    }
    // The Android document picker grants access only to the user's selected files.
    suspend fun importAttachment(uri: Uri, projectId: String): Attachment = withContext(Dispatchers.IO) {
        require(uri.scheme == "content") { "Choose a file from the Android document picker." }
        val workspace = storage.workspace(projectId)
        val resolver = context.contentResolver
        val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: "attachment"
        val name = displayName.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().trimStart('.').take(120).ifBlank { "attachment" }
        val directoryPath = "attachments/${UUID.randomUUID()}"
        val directory = resolveWorkspacePath(workspace, directoryPath)
        check(directory.mkdirs()) { "Could not create an attachment folder." }
        val file = File(directory, name)
        try {
            val limit = 10L * 1024 * 1024
            val size = resolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= limit) { "Attachments must be 10 MB or smaller." }
                        output.write(buffer, 0, count)
                    }
                    total
                }
            } ?: error("Could not open the selected file.")
            val imageInfo = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, imageInfo)
            val mime = imageInfo.outMimeType?.takeIf { it in setOf("image/png", "image/jpeg", "image/webp") && imageInfo.outWidth > 0 && imageInfo.outHeight > 0 }
                ?: resolver.getType(uri)?.takeUnless { it in setOf("image/png", "image/jpeg", "image/webp") }
                ?: "application/octet-stream"
            Attachment(name, "$directoryPath/$name", mime, size)
        } catch (error: Exception) {
            file.delete()
            directory.delete()
            throw error
        }
    }

    suspend fun attachmentThumbnail(projectId: String, attachment: Attachment): Bitmap? = withContext(Dispatchers.IO) {
        if (!attachment.image) return@withContext null
        try {
            val file = resolveWorkspacePath(storage.workspace(projectId), attachment.path)
            if (!file.isFile || file.length() != attachment.size) return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 192) sample *= 2
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    suspend fun listWorkspaceEntries(folder: String): List<WorkspaceEntry> {
        val workspace = selectedWorkspace()
        return withContext(Dispatchers.IO) {
            val directory = resolveWorkspacePath(workspace, folder)
            require(directory.isDirectory) { "This folder is no longer available." }
            val children = directory.listFiles() ?: error("Could not open this folder.")
            children.filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) && (it.isDirectory || it.isFile) }
                .map { WorkspaceEntry(it.name, listOf(folder, it.name).filter { part -> part.isNotEmpty() }.joinToString("/"), it.isDirectory) }
                .sortedWith(compareBy<WorkspaceEntry> { !it.directory }.thenBy { it.name.lowercase() })
        }
    }

    suspend fun readFile(name: String): String {
        val workspace = selectedWorkspace()
        return withContext(Dispatchers.IO) {
            val file = resolveWorkspacePath(workspace, name)
            require(file.isFile) { "This file is no longer available." }
            require(file.length() <= 256_000) { "This file is too large for the preview (250 KB limit)." }
            val bytes = file.readBytes()
            require(bytes.none { it == 0.toByte() }) { "This file is binary and cannot be edited as text." }
            val decoder = Charsets.UTF_8.newDecoder()
            try { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
            catch (_: java.nio.charset.CharacterCodingException) { error("This file is not UTF-8 text.") }
        }
    }

    fun createNote(name: String, content: String, folder: String = "") {
        val workspace = selectedWorkspaceOrNull() ?: return showError("Wait for the selected project to finish loading.")
        scope.launch {
            try {
                require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"))) { "Use a simple filename, such as notes.md" }
                withContext(Dispatchers.IO) {
                    val directory = resolveWorkspacePath(workspace, folder)
                    require(directory.isDirectory) { "This folder is no longer available." }
                    val file = resolveWorkspacePath(workspace, listOf(folder, name).filter { it.isNotEmpty() }.joinToString("/"))
                    check(file.createNewFile()) { "A file with that name already exists" }
                    file.writeText(content)
                }
                refreshFiles()
            } catch (error: Exception) { showError(error.message ?: "Could not create file") }
        }
    }

    fun createFolder(name: String, folder: String = "") {
        val workspace = selectedWorkspaceOrNull() ?: return showError("Wait for the selected project to finish loading.")
        scope.launch {
            try {
                require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._ -]{0,79}"))) { "Choose a simple folder name." }
                withContext(Dispatchers.IO) {
                    val parent = resolveWorkspacePath(workspace, folder)
                    require(parent.isDirectory) { "This folder is no longer available." }
                    val directory = resolveWorkspacePath(workspace, listOf(folder, name).filter { it.isNotEmpty() }.joinToString("/"))
                    check(directory.mkdir()) { "A folder or file with that name already exists, or the folder could not be created." }
                }
                refreshFiles()
            } catch (error: Exception) { showError(error.message ?: "Could not create folder.") }
        }
    }

    suspend fun saveFile(name: String, original: String, content: String) {
        check(state.value.activeChat == null && state.value.projectTasks.none { it.active && it.plan.serverPort == null }) { "Wait for the current coding or build task to finish before saving manual edits." }
        val workspace = selectedWorkspace()
        withContext(Dispatchers.IO) {
            val file = resolveWorkspacePath(workspace, name)
            require(content.toByteArray(Charsets.UTF_8).size <= 256_000) { "This file exceeds the 250 KB editor limit." }
            check(file.isFile && file.length() <= 256_000 && file.readText() == original) { "The file changed since you opened it. Reopen it before saving." }
            val atomic = android.util.AtomicFile(file)
            val output = atomic.startWrite()
            try { output.write(content.toByteArray()); atomic.finishWrite(output) }
            catch (error: Exception) { atomic.failWrite(output); throw error }
        }
    }

    private fun resolveWorkspacePath(workspace: File, relativePath: String): File {
        val root = workspace.canonicalFile
        if (relativePath.isEmpty()) return root
        require(!File(relativePath).isAbsolute) { "Use a project-relative path." }
        val parts = relativePath.split('/')
        require(parts.none { it.isEmpty() || it == "." || it == ".." }) { "Invalid workspace path." }
        var file = root
        for (part in parts) {
            file = File(file, part)
            require(!java.nio.file.Files.isSymbolicLink(file.toPath())) { "Symbolic links cannot be opened in the file browser." }
        }
        require(file.canonicalFile.path.startsWith(root.path + File.separator)) { "File outside workspace" }
        return file
    }

    private fun selectedWorkspace(): File =
        selectedWorkspaceOrNull() ?: throw IllegalStateException("Wait for the selected project to finish loading.")

    private fun selectedWorkspaceOrNull(): File? =
        state.value.selectedProjectId?.takeIf { state.value.loaded && !state.value.projectLoading }?.let(storage::workspace)

    private fun canSwitchProject(current: WorkbenchState): Boolean {
        if (!saveEnabled || !current.loaded || current.projectLoading) return false
        if (current.connecting || current.modelLoading || current.accountBusy || current.toolsChecking || current.dependencyOperation != null || current.projectTasks.any { it.active } || current.activeChat != null || current.loginCode != null) return false
        return true
    }

    private fun WorkbenchState.withProject(snapshot: ProjectSnapshot, storage: ProjectStorage): WorkbenchState {
        val path = storage.projectDirectory(snapshot.project.id).absolutePath
        return copy(
            saved = snapshot.saved.recoverInterrupted(),
            loaded = true,
            projects = snapshot.catalog.projects,
            selectedProjectId = snapshot.project.id,
            projectLoading = false,
            modelOptions = emptyList(),
            selectedModelId = snapshot.modelPreference.modelId,
            selectedEffortId = snapshot.modelPreference.effortId,
            modelLoading = false,
            toolsPrepared = false,
            toolsChecking = false,
            enabledToolPackages = snapshot.toolPackages,
            tools = DevelopmentToolCatalog.statuses(availableTools, snapshot.toolPackages),
            dependencyOperation = null,
            dependencyResult = null,
            projectTasks = emptyList(),
            toolchainError = null,
            account = null,
            accountBusy = false,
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
