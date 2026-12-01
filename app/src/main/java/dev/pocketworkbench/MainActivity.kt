package dev.pocketworkbench

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.pocketworkbench.data.*
import dev.pocketworkbench.runtime.AgentService
import dev.pocketworkbench.runtime.LocalToolchains
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private data class FilePreview(val name: String, val content: String)

private val Ink: Color @Composable get() = MaterialTheme.colorScheme.background
private val Panel: Color @Composable get() = MaterialTheme.colorScheme.surfaceVariant
private val Muted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val Accent: Color @Composable get() = MaterialTheme.colorScheme.primary
private val Line: Color @Composable get() = MaterialTheme.colorScheme.outline
private val Paper: Color @Composable get() = MaterialTheme.colorScheme.onBackground

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repository = (application as WorkbenchApp).repository
        val appSettings = AppSettingsStore(File(filesDir, "pocket-workbench"))
        val preferences = getSharedPreferences("appearance", MODE_PRIVATE)
        var appSettingsReadFailed = false
        val savedTheme = try { appSettings.readTheme() } catch (error: Exception) {
            appSettingsReadFailed = true
            repository.showError("Could not read app settings from private storage. ${error.message ?: ""}".trim())
            null
        }
        val initialTheme = savedTheme ?: (preferences.getString("theme", "System") ?: "System")
        if (savedTheme == null && !appSettingsReadFailed) try { appSettings.writeTheme(initialTheme) } catch (error: Exception) {
            repository.showError("Could not save app settings to private storage. ${error.message ?: ""}".trim())
        }
        val systemDark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        applySystemBars(initialTheme == "Dark" || (initialTheme == "System" && systemDark))
        setContent {
            var appearance by rememberSaveable { mutableStateOf(preferences.getString("theme", "System") ?: "System") }
            val dark = appearance == "Dark" || (appearance == "System" && isSystemInDarkTheme())
            SideEffect {
                applySystemBars(dark)
            }
            WorkbenchTheme(dark) {
                Workbench(repository, appearance) { selection ->
                    appearance = selection
                    preferences.edit().putString("theme", selection).apply()
                    try { appSettings.writeTheme(selection) }
                    catch (error: Exception) { repository.showError("Could not save app settings. ${error.message ?: ""}".trim()) }
                }
            }
        }
    }

    override fun onStop() {
        (application as WorkbenchApp).repository.flushProgress()
        super.onStop()
    }

    private fun applySystemBars(dark: Boolean) {
        val background = if (dark) 0xFF212121.toInt() else android.graphics.Color.WHITE
        window.decorView.setBackgroundColor(background)
        enableEdgeToEdge(
            statusBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT) else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = if (dark) SystemBarStyle.dark(background) else SystemBarStyle.light(background, background)
        )
    }
}

@Composable
private fun WorkbenchTheme(dark: Boolean, content: @Composable () -> Unit) {
    val colors = if (dark) darkColorScheme(
        primary = Color(0xFFF4F4F4), onPrimary = Color(0xFF171717),
        background = Color(0xFF212121), onBackground = Color(0xFFECECEC),
        surface = Color(0xFF212121), onSurface = Color(0xFFECECEC),
        surfaceVariant = Color(0xFF303030), onSurfaceVariant = Color(0xFFADADAD),
        outline = Color(0xFF424242), secondaryContainer = Color(0xFF303030), onSecondaryContainer = Color.White
    ) else lightColorScheme(
        primary = Color(0xFF0D0D0D), onPrimary = Color.White,
        background = Color.White, onBackground = Color(0xFF0D0D0D),
        surface = Color.White, onSurface = Color(0xFF0D0D0D),
        surfaceVariant = Color(0xFFF4F4F4), onSurfaceVariant = Color(0xFF676767),
        outline = Color(0xFFE5E5E5), secondaryContainer = Color(0xFFECECEC), onSecondaryContainer = Color(0xFF0D0D0D)
    )
    MaterialTheme(colorScheme = colors, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Workbench(repository: WorkbenchRepository, appearance: String, onAppearance: (String) -> Unit) {
    val state by repository.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val draftPreferences = LocalContext.current.getSharedPreferences("project-drafts", android.content.Context.MODE_PRIVATE)
    var draftsJson by remember { mutableStateOf(draftPreferences.getString("drafts", "{}") ?: "{}") }
    val draftKey = "${state.selectedProjectId.orEmpty()}:${state.saved.selected.orEmpty()}"
    val draftState = remember(draftsJson, draftKey) { org.json.JSONObject(draftsJson).optJSONObject(draftKey) }
    val draft = draftState?.optString("text").orEmpty()
    val attachments = remember(draftState) { decodeAttachments(draftState?.optJSONArray("attachments")) }
    fun updateDraft(key: String, text: String, files: List<Attachment>) {
        val drafts = org.json.JSONObject(draftsJson)
        if (text.isEmpty() && files.isEmpty()) drafts.remove(key)
        else drafts.put(key, org.json.JSONObject().put("text", text).put("attachments", encodeAttachments(files)))
        draftsJson = drafts.toString()
        draftPreferences.edit().putString("drafts", draftsJson).apply()
    }
    var importingAttachments by remember { mutableStateOf(false) }
    var historyQuery by rememberSaveable { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<Chat?>(null) }
    var showProjectDialog by rememberSaveable { mutableStateOf(false) }
    var projectMenuExpanded by remember { mutableStateOf(false) }
    var filePreview by remember(state.selectedProjectId) { mutableStateOf<FilePreview?>(null) }
    val editorModel: EditorViewModel = viewModel()
    val editorSession = remember(state.selectedProjectId) { state.selectedProjectId?.let(editorModel::session) }
    var reviewChanges by remember(state.selectedProjectId) { mutableStateOf<List<CodeChange>?>(null) }
    var localPreview by remember(state.selectedProjectId) { mutableStateOf<PreviewTarget?>(null) }
    var showProjectFeatures by remember(state.selectedProjectId) { mutableStateOf(false) }
    fun openEditor(path: String) {
        val projectId = state.selectedProjectId ?: return
        val session = editorSession ?: return
        scope.launch {
            try {
                val content = repository.readFile(path)
                if (repository.state.value.selectedProjectId == projectId && !repository.state.value.projectLoading) {
                    if (session.open(path, content)) tab = 1
                    else repository.showError("Six editors are open. Save or close an editor before opening another file.")
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) { repository.showError(error.message ?: "Could not open file.") }
        }
    }
    var newFile by remember(state.selectedProjectId) { mutableStateOf(false) }
    var newFolder by remember(state.selectedProjectId) { mutableStateOf(false) }
    var folder by rememberSaveable(state.selectedProjectId) { mutableStateOf("") }
    var storageDetails by rememberSaveable { mutableStateOf(false) }
    val visibleChats = remember(state.saved.chats, historyQuery) {
        state.saved.chats.filter { it.matchesSearch(historyQuery) }
    }
    val context = LocalContext.current
    val documentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val projectId = state.selectedProjectId
        val targetDraft = draftKey
        if (projectId != null && uris.isNotEmpty()) {
            if (uris.size + attachments.size > 5) repository.showError("Select up to five attachments per message.")
            else {
                importingAttachments = true
                scope.launch {
                    val imported = mutableListOf<Attachment>()
                    try {
                        for (uri in uris) {
                            try { imported += repository.importAttachment(uri, projectId) }
                            catch (error: kotlinx.coroutines.CancellationException) { throw error }
                            catch (error: Exception) { repository.showError(error.message ?: "Could not import the selected file.") }
                        }
                        val previous = org.json.JSONObject(draftsJson).optJSONObject(targetDraft)
                        updateDraft(targetDraft, previous?.optString("text").orEmpty(), decodeAttachments(previous?.optJSONArray("attachments")) + imported)
                        if (repository.state.value.selectedProjectId == projectId) repository.refreshFiles()
                    } finally { importingAttachments = false }
                }
            }
        }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val startRuntime: () -> Unit = {
        if (!repository.runtimeBundled) repository.startRuntime()
        else {
            repository.rememberRuntimeEnabled(true)
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            context.startForegroundService(Intent(context, AgentService::class.java))
        }
    }
    LaunchedEffect(state.loaded) {
        if (state.loaded && state.selectedProjectId != null && repository.runtimeBundled &&
            repository.resumeRuntimeOnOpen && !state.connected && !state.connecting) {
            try { context.startForegroundService(Intent(context, AgentService::class.java)) }
            catch (_: IllegalStateException) { repository.showError("Open Settings to reconnect the local engine.") }
        }
    }
    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        ModalDrawerSheet(drawerContainerColor = Ink, modifier = Modifier.width(310.dp)) {
            Column(Modifier.fillMaxSize().padding(20.dp)) {
                Brand()
                Spacer(Modifier.height(20.dp))
                Box {
                    Surface(
                        color = Panel,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, Line),
                        modifier = Modifier.fillMaxWidth().clickable { projectMenuExpanded = true }.testTag("project-picker")
                    ) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.FolderOpen, null, tint = Accent, modifier = Modifier.size(20.dp))
                            Column(Modifier.weight(1f).padding(start = 11.dp)) {
                                Text(state.projects.firstOrNull { it.id == state.selectedProjectId }?.name ?: "Loading projects", fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (state.projectLoading) "Opening project…" else "Private project", fontSize = 11.sp, color = Muted, modifier = Modifier.padding(top = 3.dp))
                            }
                            Icon(Icons.Outlined.ExpandMore, "Choose project", tint = Muted)
                        }
                    }
                    DropdownMenu(expanded = projectMenuExpanded, onDismissRequest = { projectMenuExpanded = false }) {
                        state.projects.forEach { project ->
                            DropdownMenuItem(
                                text = { Text(project.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = { if (project.id == state.selectedProjectId) Icon(Icons.Outlined.Check, null) },
                                enabled = !state.connecting && !state.modelLoading && !state.accountBusy && !state.toolsChecking && state.dependencyOperation == null && state.projectTasks.none { it.active } && state.activeChat == null && !state.projectLoading && state.loginCode == null,
                                onClick = {
                                    projectMenuExpanded = false
                                    repository.selectProject(project.id)
                                    tab = 0
                                    scope.launch { drawer.close() }
                                }
                            )
                        }
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        DropdownMenuItem(
                            text = { Text("New project") },
                            leadingIcon = { Icon(Icons.Outlined.Add, null) },
                            enabled = !state.connecting && !state.modelLoading && !state.accountBusy && !state.toolsChecking && state.dependencyOperation == null && state.projectTasks.none { it.active } && state.activeChat == null && !state.projectLoading && state.loginCode == null,
                            onClick = {
                                projectMenuExpanded = false
                                showProjectDialog = true
                                scope.launch { drawer.close() }
                            }
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Button(onClick = { repository.newChat(); tab = 0; scope.launch { drawer.close() } }, enabled = state.loaded && !state.projectLoading && state.activeChat == null, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                    Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("New conversation")
                }
                Spacer(Modifier.height(28.dp)); Eyebrow("YOUR CONVERSATIONS")
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = historyQuery,
                    onValueChange = { historyQuery = it },
                    modifier = Modifier.fillMaxWidth().testTag("conversation-search"),
                    placeholder = { Text("Search conversations", fontSize = 13.sp) },
                    leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(18.dp), tint = Muted) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Line, unfocusedBorderColor = Line,
                        focusedTextColor = Paper, unfocusedTextColor = Paper,
                        focusedContainerColor = Panel, unfocusedContainerColor = Panel
                    )
                )
                Spacer(Modifier.height(12.dp))
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state.saved.chats.isEmpty()) {
                        item { Text("Your ideas start here.\nCreate your first conversation.", color = Muted, fontSize = 14.sp, lineHeight = 22.sp, modifier = Modifier.padding(vertical = 12.dp)) }
                    } else if (visibleChats.isEmpty()) {
                        item { Text("No matching conversations.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp)) }
                    }
                    items(visibleChats, key = { it.id }) { chat ->
                        var menuExpanded by remember(chat.id) { mutableStateOf(false) }
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (chat.id == state.saved.selected) Panel else Color.Transparent), verticalAlignment = Alignment.CenterVertically) {
                            Row(
                                Modifier.weight(1f).clickable { repository.selectChat(chat.id); tab = 0; scope.launch { drawer.close() } }
                                    .padding(start = 14.dp, top = 14.dp, bottom = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.AutoMirrored.Outlined.Chat, null, Modifier.size(18.dp), tint = if (chat.id == state.saved.selected) Accent else Muted)
                                Spacer(Modifier.width(12.dp)); Text(chat.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                            }
                            Box {
                                IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(40.dp)) {
                                    Icon(Icons.Outlined.MoreVert, "Options for ${chat.title}", Modifier.size(18.dp), tint = Muted)
                                }
                                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Rename") },
                                        leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                                        onClick = { menuExpanded = false; renameTarget = chat }
                                    )
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(color = Line); Spacer(Modifier.height(16.dp))
                Text("App data stays private on this phone", color = Muted, fontSize = 12.sp)

            }
        }
    }) {
        Scaffold(containerColor = Ink, topBar = {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Outlined.Menu, "Open conversations") }
                Column(Modifier.weight(1f).padding(start = 6.dp)) {
                    Text(when (tab) { 1 -> "Workspace"; 2 -> "Settings"; 3 -> "Run"; else -> state.chat?.title ?: "Pocket Workbench" }, fontWeight = FontWeight.Medium, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (tab == 0) Text(state.projects.firstOrNull { it.id == state.selectedProjectId }?.name ?: "Private project", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (tab == 0 || tab == 1) IconButton(onClick = { showProjectFeatures = true }, enabled = state.loaded && !state.projectLoading) {
                    Icon(Icons.Outlined.FolderOpen, "Project settings", tint = Accent)
                }
                if (tab == 0) {
                    IconButton(onClick = { repository.newChat() }, enabled = state.loaded && !state.projectLoading && state.activeChat == null) {
                        Icon(Icons.Outlined.Add, "New conversation", tint = Accent)
                    }
                }
            }
        }, bottomBar = {
            Column(Modifier.navigationBarsPadding()) {
                HorizontalDivider(color = Line.copy(alpha = .7f))
                Row(Modifier.fillMaxWidth().height(68.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    NavItem("Chat", Icons.AutoMirrored.Outlined.Chat, tab == 0, Modifier.weight(1f)) { tab = 0 }
                    NavItem("Workspace", Icons.Outlined.FolderOpen, tab == 1, Modifier.weight(1f)) { tab = 1; repository.refreshFiles() }
                    NavItem("Run", Icons.Outlined.PlayCircleOutline, tab == 3, Modifier.weight(1f)) { tab = 3; repository.refreshFiles() }
                    NavItem("Settings", Icons.Outlined.Tune, tab == 2, Modifier.weight(1f)) { tab = 2 }
                }
            }
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                AnimatedVisibility(state.error != null) {
                    Surface(color = Color(0xFF382822), shape = RoundedCornerShape(14.dp), modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                        Row(Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(state.error.orEmpty(), Modifier.weight(1f), fontSize = 13.sp, color = Color(0xFFFFD7C3), lineHeight = 19.sp)
                            IconButton(onClick = repository::clearError) { Icon(Icons.Outlined.Close, "Dismiss message", Modifier.size(18.dp)) }
                        }
                    }
                }
                when (tab) {
                    0 -> ChatScreen(
                        repository,
                        state,
                        repository.runtimeBundled,
                        draft,
                        attachments,
                        importingAttachments,
                        { updateDraft(draftKey, it, attachments) },
                        { documentPicker.launch(arrayOf("*/*")) },
                        { attachment -> updateDraft(draftKey, draft, attachments.filterNot { it.path == attachment.path }) },
                        { if (repository.send(draft, attachments)) updateDraft(draftKey, "", emptyList()) },
                        repository::cancel,
                        { tab = 2 },
                        repository::selectModel,
                        repository::selectReasoningEffort,
                        { reviewChanges = it },
                        { port ->
                            val ports = state.projectTasks.filter { it.active }.mapNotNull { it.plan.serverPort }.toSet()
                            localPreview = PreviewTarget.Loopback(port, ports + port)
                        }
                    )
                    1 -> WorkspaceScreen(
                        repository, state, folder, { folder = it }, { newFile = true }, { storageDetails = true },
                        { openEditor(it) }, { newFolder = true }, editorSession?.documents?.size ?: 0,
                        { editorSession?.visible = true }
                    )
                    3 -> ProjectRunScreen(repository, state) { localPreview = it }
                    2 -> SettingsScreen(state, repository.runtimeBundled, appearance, onAppearance, startRuntime, {
                        repository.rememberRuntimeEnabled(false); context.stopService(Intent(context, AgentService::class.java)); repository.stopRuntime()
                    }, { repository.signIn() }, { repository.signOut() }, repository::checkLocalTools, repository::setProjectTool, repository::installProjectDependency, {
                        scope.launch {
                            val notices = withContext(Dispatchers.IO) {
                                val base = context.assets.list("licenses").orEmpty().sorted().joinToString("\n\n────────\n\n") { name ->
                                    name + "\n\n" + context.assets.open("licenses/$name").bufferedReader().use { it.readText() }
                                }
                                val tools = LocalToolchains.licenseNotices(context)
                                if (tools.isBlank()) base else "$base\n\n────────\n\n$tools"
                            }
                            filePreview = FilePreview("Open-source licenses", notices)
                        }
                    })
                }
            }
        }
    }
    if (showProjectFeatures) ProjectFeaturesDialog(repository, state, { showProjectFeatures = false }, { name ->
        val mention = "$" + name + " "
        updateDraft(draftKey, (mention + draft).take(32_000), attachments)
        showProjectFeatures = false
        tab = 0
    }, {
        showProjectFeatures = false
        tab = 0
        repository.reviewChanges()
    }, { showProjectFeatures = false; tab = 3 })
    localPreview?.let { target -> LocalPreviewDialog(target) { localPreview = null } }
    editorSession?.let { session ->
        if (session.visible) CodeEditorDialog(session, repository)
    }
    reviewChanges?.let { changes ->
        DiffReviewDialog(changes, "Codex changes", onDismiss = { reviewChanges = null }, onOpenFile = { path ->
            reviewChanges = null
            openEditor(path)
        })
    }
    if (state.approvals.isEmpty()) state.questions.firstOrNull()?.let { request ->
        AgentQuestionDialog(request) { answers -> repository.answerQuestions(request, answers) }
    }
    state.approvals.firstOrNull()?.let { approval ->
        val proposedChanges = state.saved.chats.firstOrNull { it.threadId == approval.threadId }?.messages
            ?.firstOrNull { it.id == approval.itemId }?.changes.orEmpty()
        var showingApprovalDiff by remember(approval.id) { mutableStateOf(false) }
        AlertDialog(onDismissRequest = {}, icon = { Icon(Icons.Outlined.Security, null, tint = Accent) }, title = { Text(approval.title) },
            text = {
                Column {
                    SelectionContainer { Text(approval.detail, fontFamily = FontFamily.Monospace, fontSize = 13.sp) }
                    if (proposedChanges.isNotEmpty()) TextButton(onClick = { showingApprovalDiff = true }) { Text("Review proposed changes") }
                }
            },
            confirmButton = { TextButton(onClick = { repository.approve(approval, true) }) { Text("Allow once") } },
            dismissButton = { TextButton(onClick = { repository.approve(approval, false) }) { Text("Decline") } })
        if (showingApprovalDiff) DiffReviewDialog(proposedChanges, "Proposed changes", onDismiss = { showingApprovalDiff = false })
    }
    renameTarget?.let { chat ->
        var title by rememberSaveable(chat.id) { mutableStateOf(chat.title) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename conversation") },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = { if (it.length <= 80) title = it },
                    label = { Text("Conversation title") },
                    modifier = Modifier.fillMaxWidth().testTag("rename-conversation-title"),
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(enabled = title.isNotBlank(), onClick = { repository.renameChat(chat.id, title); renameTarget = null }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } }
        )
    }
    filePreview?.let { (name, content) ->
        AlertDialog(onDismissRequest = { filePreview = null }, title = { Text(name) },
            text = { SelectionContainer { Text(content.ifEmpty { "Empty file" }, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) } },
            confirmButton = { TextButton(onClick = { filePreview = null }) { Text("Done") } })
    }
    if (newFile) NewFileDialog(onDismiss = { newFile = false }) { name, content -> repository.createNote(name, content, folder); newFile = false }
    if (newFolder) {
        var name by rememberSaveable { mutableStateOf("") }
        AlertDialog(onDismissRequest = { newFolder = false }, title = { Text("New folder") },
            text = { OutlinedTextField(name, { if (it.length <= 80) name = it }, label = { Text("Folder name") }, singleLine = true) },
            confirmButton = { TextButton(enabled = name.trim().matches(Regex("[A-Za-z0-9][A-Za-z0-9._ -]{0,79}")), onClick = {
                repository.createFolder(name.trim(), folder)
                newFolder = false
            }) { Text("Create folder") } },
            dismissButton = { TextButton(onClick = { newFolder = false }) { Text("Cancel") } })
    }
    if (storageDetails) StorageDetailsDialog(state) { storageDetails = false }
    if (showProjectDialog) NewProjectDialog(
        onDismiss = { showProjectDialog = false },
        onCreate = { name -> repository.createProject(name); showProjectDialog = false }
    )
}

@Composable
private fun NavItem(label: String, icon: ImageVector, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(22.dp), tint = if (selected) Accent else Muted)
        Text(label, fontSize = 11.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, color = if (selected) Accent else Muted, modifier = Modifier.padding(top = 5.dp))
    }
}

@Composable
private fun Brand() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(Accent), contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Code, null, tint = Ink, modifier = Modifier.size(22.dp)) }
        Text("Pocket Workbench", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun Eyebrow(text: String) { Text(text, fontSize = 10.sp, letterSpacing = 1.6.sp, fontWeight = FontWeight.SemiBold, color = Muted) }

@Composable
private fun ChatScreen(
    repository: WorkbenchRepository,
    state: WorkbenchState,
    runtimeBundled: Boolean,
    draft: String,
    attachments: List<Attachment>,
    importingAttachments: Boolean,
    onDraft: (String) -> Unit,
    onAttach: () -> Unit,
    onRemoveAttachment: (Attachment) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onSetup: () -> Unit,
    onModelSelected: (String) -> Unit,
    onReasoningSelected: (String) -> Unit,
    onReviewChanges: (List<CodeChange>) -> Unit,
    onPreviewPort: (Int) -> Unit
) {
    val messages = state.chat?.messages.orEmpty()
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val isThisChatActive = state.activeChat != null && state.activeChat == state.chat?.id
    var showSteer by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.chat?.id) {
        if (messages.isNotEmpty()) list.scrollToItem(messages.lastIndex)
    }
    LaunchedEffect(messages.size, isThisChatActive) {
        val lastVisible = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        if (messages.isNotEmpty() && !list.isScrollInProgress && lastVisible >= messages.lastIndex - 1) {
            list.scrollToItem(messages.lastIndex + if (isThisChatActive) 1 else 0)
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.PhoneAndroid, null, Modifier.size(15.dp), tint = Muted)
            Text("On-device workspace", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f).padding(start = 8.dp))
            Box(Modifier.size(5.dp).clip(CircleShape).background(if (state.connected) Accent else Muted))
            Text(if (state.connected && state.account != null) "Ready" else if (state.connecting) "Connecting" else if (state.connected) "Sign in" else if (runtimeBundled) "Offline" else "Preview", color = if (state.connected) Accent else Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp))
        }
        if (messages.isEmpty()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 24.dp, vertical = 20.dp)) {
                item {
                    Spacer(Modifier.height(28.dp))
                    Text("What can I help\nyou build?", fontSize = 29.sp, lineHeight = 36.sp, letterSpacing = (-0.6).sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Spacer(Modifier.height(24.dp))
                }
                item { Suggestion("Build something new", "Start with an idea", Icons.Outlined.AddBox) { onDraft("Help me build a new project. My idea is ") } }
                item { Suggestion("Understand my code", "Find the how and why", Icons.Outlined.DataObject) { onDraft("Explore the files in my workspace and explain how the project works.") } }
                item { Suggestion("Make it better", "Fix a bug or refine a feature", Icons.Outlined.AutoAwesome) { onDraft("Review my project and suggest a useful improvement.") } }
                if (!state.connected) item {
                    TextButton(onClick = onSetup, contentPadding = PaddingValues(0.dp), modifier = Modifier.padding(top = 12.dp)) {
                        Icon(Icons.Outlined.Power, null, Modifier.size(15.dp)); Spacer(Modifier.width(8.dp)); Text("Set up your on-device runtime", fontSize = 12.sp)
                    }
                }
            }
        } else {
            Box(Modifier.weight(1f)) {
                LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
                    items(messages, key = { it.id }, contentType = { it.role }) { MessageCard(it, repository, state.selectedProjectId, onReviewChanges, onPreviewPort) }
                    if (isThisChatActive) item(key = "working") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(13.dp), color = Accent, strokeWidth = 2.dp)
                            Text(state.status, fontSize = 12.sp, color = Muted, modifier = Modifier.padding(start = 10.dp))
                        }
                    }
                }
                if (list.canScrollForward) SmallFloatingActionButton(onClick = { scope.launch { list.animateScrollToItem(list.layoutInfo.totalItemsCount - 1) } }, containerColor = Panel, contentColor = Accent, modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)) {
                    Icon(Icons.Outlined.ArrowDownward, "Latest message")
                }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Surface(shape = RoundedCornerShape(24.dp), color = Panel, border = BorderStroke(1.dp, Line)) {
                Column(Modifier.padding(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModelPicker(
                            state.modelOptions,
                            state.selectedModelId,
                            connected = state.connected,
                            enabled = state.connected && !state.modelLoading && state.activeChat == null,
                            loading = state.modelLoading,
                            onSelected = onModelSelected,
                            modifier = Modifier.weight(1.25f)
                        )
                        ReasoningPicker(
                            state.modelOptions.firstOrNull { it.id == state.selectedModelId },
                            state.selectedEffortId,
                            enabled = state.connected && !state.modelLoading && state.activeChat == null,
                            onSelected = onReasoningSelected,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (attachments.isNotEmpty()) AttachmentStrip(attachments, repository, state.selectedProjectId, onRemoveAttachment.takeUnless { importingAttachments })
                    if (importingAttachments) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 8.dp))
                    TextField(value = draft, onValueChange = { if (it.length <= 32_000) onDraft(it) }, placeholder = { Text("Ask anything about your project", color = Muted, fontSize = 15.sp) },
                        modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 5,
                        colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, cursorColor = Accent))
                    Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, bottom = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onAttach, enabled = state.loaded && !state.projectLoading && state.activeChat == null && !importingAttachments && attachments.size < 5) {
                            Icon(Icons.Outlined.AddCircleOutline, "Add attachments", tint = Muted)
                        }
                        Spacer(Modifier.weight(1f))
                        if (isThisChatActive && state.turnId != null) TextButton(onClick = { showSteer = true }) { Text("Follow up") }
                        if (state.activeChat != null) FilledIconButton(onClick = onStop, enabled = state.turnId != null, colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Ink)) {
                            Icon(Icons.Outlined.Stop, "Stop task")
                        } else FilledIconButton(onClick = onSend, enabled = (draft.isNotBlank() || attachments.isNotEmpty()) && !importingAttachments && state.loaded && !state.projectLoading && !state.connecting && !state.toolsChecking && state.dependencyOperation == null && state.projectTasks.none { it.active && it.plan.serverPort == null }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Ink)) {
                            Icon(Icons.Outlined.ArrowUpward, "Send message")
                        }
                    }
                }
            }
            Text(if (state.connected && state.account != null) "Runs on this phone" else if (state.connected) "Sign in to start" else if (runtimeBundled) "Connect in Settings to start" else "Runtime unavailable", color = Muted, fontSize = 10.sp, modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp))
        }
    }
    if (showSteer) {
        var followUp by rememberSaveable { mutableStateOf("") }
        AlertDialog(onDismissRequest = { showSteer = false }, title = { Text("Follow up on current task") },
            text = { OutlinedTextField(followUp, { followUp = it.take(32_000) }, placeholder = { Text("Add instructions for the running task") }, minLines = 3, maxLines = 8) },
            confirmButton = { TextButton(enabled = isThisChatActive && state.turnId != null && followUp.isNotBlank(), onClick = {
                repository.steerTurn(followUp)
                showSteer = false
            }) { Text("Send follow-up") } },
            dismissButton = { TextButton(onClick = { showSteer = false }) { Text("Cancel") } })
    }

}

@Composable
private fun ModelPicker(
    models: List<AvailableModel>,
    selectedModelId: String?,
    connected: Boolean,
    enabled: Boolean,
    loading: Boolean,
    onSelected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val selected = models.firstOrNull { it.id == selectedModelId }
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(
            onClick = { expanded = true },
            enabled = enabled && models.isNotEmpty(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = Modifier.fillMaxWidth().testTag("model-picker")
        ) {
            Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(16.dp), tint = if (enabled && models.isNotEmpty()) Accent else Muted)
            Text(
                when {
                    selected != null -> selected.displayName
                    loading -> "Loading models"
                    !connected -> "Start runtime to load models"
                    models.isEmpty() -> "Runtime default"
                    else -> "Choose model"
                },
                Modifier.weight(1f).padding(start = 6.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontSize = 12.sp
            )
            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(17.dp), tint = Muted)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            models.forEach { model ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(model.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                            if (model.description.isNotBlank()) Text(model.description, maxLines = 2, overflow = TextOverflow.Ellipsis, color = Muted, fontSize = 11.sp, lineHeight = 15.sp)
                        }
                    },
                    leadingIcon = { if (model.id == selectedModelId) Icon(Icons.Outlined.Check, null) },
                    onClick = { expanded = false; onSelected(model.id) }
                )
            }
        }
    }
}

@Composable
private fun ReasoningPicker(
    model: AvailableModel?,
    selectedEffortId: String?,
    enabled: Boolean,
    onSelected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val selected = model?.reasoningOptions?.firstOrNull { it.id == selectedEffortId }
    var expanded by remember(model?.id) { mutableStateOf(false) }
    Box(modifier) {
        TextButton(
            onClick = { expanded = true },
            enabled = enabled && model?.reasoningOptions?.isNotEmpty() == true,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            modifier = Modifier.fillMaxWidth().testTag("reasoning-picker")
        ) {
            Text("Thinking", fontSize = 11.sp, color = Muted)
            Text(
                selected?.id?.displayEffortName() ?: "Default",
                Modifier.weight(1f).padding(start = 5.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontSize = 12.sp
            )
            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(17.dp), tint = Muted)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            model?.reasoningOptions.orEmpty().forEach { effort ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(effort.id.displayEffortName(), fontSize = 14.sp)
                            if (effort.description.isNotBlank()) Text(effort.description, maxLines = 2, color = Muted, fontSize = 11.sp, lineHeight = 15.sp)
                        }
                    },
                    leadingIcon = { if (effort.id == selectedEffortId) Icon(Icons.Outlined.Check, null) },
                    onClick = { expanded = false; onSelected(effort.id) }
                )
            }
        }
    }
}

private fun String.displayEffortName(): String = when (lowercase()) {
    "low" -> "Low"
    "medium" -> "Medium"
    "high" -> "High"
    "xhigh" -> "Extra high"
    "max" -> "Maximum"
    "ultra" -> "Ultra"
    else -> replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}

@Composable
private fun Suggestion(title: String, subtitle: String, icon: ImageVector, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(16.dp)).border(1.dp, Line, RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), tint = Accent)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 11.sp, color = Muted, modifier = Modifier.padding(top = 4.dp))
        }
        Icon(Icons.Outlined.NorthEast, null, Modifier.size(15.dp), tint = Muted)
    }
}

@Composable
private fun MessageCard(message: Message, repository: WorkbenchRepository, projectId: String?, onReviewChanges: (List<CodeChange>) -> Unit, onPreviewPort: (Int) -> Unit) {
    if (message.role == "activity") {
        ActivityCard(message, onReviewChanges, onPreviewPort)
        return
    }
    val user = message.role == "user"
    val clipboard = LocalClipboardManager.current
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    val visibleText = if (expanded) message.text else message.text.take(12_000)
    val blocks = remember(visibleText) { messageBlocks(visibleText) }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (user) Icons.Outlined.PersonOutline else Icons.Outlined.Code, null, Modifier.size(18.dp), tint = if (user) Muted else Accent)
            Text(if (user) "You" else "Codex", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(start = 8.dp))
            IconButton(onClick = { clipboard.setText(AnnotatedString(message.text)) }, modifier = Modifier.size(28.dp)) { Icon(Icons.Outlined.ContentCopy, "Copy message", Modifier.size(14.dp), tint = Muted) }
        }
        Surface(color = if (user) Panel else Color.Transparent, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(top = 8.dp).fillMaxWidth()) {
            Column(Modifier.padding(if (user) 16.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (message.attachments.isNotEmpty()) AttachmentStrip(message.attachments, repository, projectId)
                blocks.forEach { block ->
                    if (block.code) {
                        Surface(color = Panel, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Line)) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(block.language.ifBlank { "code" }, Modifier.weight(1f), color = Muted, fontSize = 11.sp)
                                    IconButton(onClick = { clipboard.setText(AnnotatedString(block.text)) }, modifier = Modifier.size(24.dp)) { Icon(Icons.Outlined.ContentCopy, "Copy code", Modifier.size(13.dp), tint = Muted) }
                                }
                                SelectionContainer { Text(block.text, fontFamily = FontFamily.Monospace, color = Accent, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp)) }
                            }
                        }
                    } else if (user) SelectionContainer { Text(block.text, fontSize = 15.sp, lineHeight = 24.sp) }
                    else MarkdownContent(block.text, Paper, Muted, Panel, Line)
                }
                if (!user) {
                    val ports = remember(message.text) {
                        Regex("http://(?:127\\.0\\.0\\.1|localhost):(\\d{4,5})").findAll(message.text)
                            .mapNotNull { it.groupValues[1].toIntOrNull()?.takeIf { port -> port in 1024..65535 } }.distinct().take(4).toList()
                    }
                    ports.forEach { port -> TextButton(onClick = { onPreviewPort(port) }) { Text("Open local preview · $port") } }
                }
                if (!expanded && message.text.length > 12_000) TextButton(onClick = { expanded = true }) { Text("Show full response") }
            }
        }
    }
}

@Composable
private fun AttachmentStrip(attachments: List<Attachment>, repository: WorkbenchRepository, projectId: String?, onRemove: ((Attachment) -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        attachments.forEach { attachment ->
            Surface(shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Line), color = Ink) {
                Row(Modifier.padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = if (onRemove == null) 10.dp else 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    val thumbnail by produceState<android.graphics.Bitmap?>(null, projectId, attachment) {
                        value = null
                        if (projectId != null && attachment.image) value = repository.attachmentThumbnail(projectId, attachment)
                    }
                    val bitmap = thumbnail
                    if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
                    else Icon(if (attachment.image) Icons.Outlined.Image else Icons.Outlined.Description, null, Modifier.size(20.dp), tint = Muted)
                    Column(Modifier.widthIn(max = 155.dp).padding(start = 8.dp)) {
                        Text(attachment.name, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (attachment.size < 1024 * 1024) "${(attachment.size + 1023) / 1024} KB" else String.format(java.util.Locale.US, "%.1f MB", attachment.size / (1024.0 * 1024)), fontSize = 10.sp, color = Muted)
                    }
                    if (onRemove != null) IconButton(onClick = { onRemove(attachment) }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Outlined.Close, "Remove ${attachment.name}", Modifier.size(16.dp), tint = Muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun ActivityCard(message: Message, onReviewChanges: (List<CodeChange>) -> Unit, onPreviewPort: (Int) -> Unit) {
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    val working = message.activityStatus == "Working" || message.activityStatus == "In progress"
    Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth().clickable(enabled = message.text.isNotBlank()) { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
                if (working) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                else Icon(Icons.Outlined.Code, null, Modifier.size(17.dp), tint = Muted)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(message.activityTitle ?: "Activity", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(message.activityStatus.orEmpty(), fontSize = 11.sp, color = Muted)
                }
                if (message.text.isNotBlank()) Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (expanded) "Hide activity details" else "Show activity details", tint = Muted)
            }
            if (expanded) SelectionContainer {
                Text(message.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 12.dp).horizontalScroll(rememberScrollState()))
            }
            val ports = remember(message.text) {
                Regex("http://(?:127\\.0\\.0\\.1|localhost):(\\d{4,5})").findAll(message.text)
                    .mapNotNull { it.groupValues[1].toIntOrNull()?.takeIf { port -> port in 1024..65535 } }.distinct().take(4).toList()
            }
            ports.forEach { port -> TextButton(onClick = { onPreviewPort(port) }) {
                Icon(Icons.Outlined.Language, null, Modifier.size(16.dp))
                Text("Open local preview · $port", modifier = Modifier.padding(start = 6.dp))
            } }
            if (message.changes.isNotEmpty()) TextButton(onClick = { onReviewChanges(message.changes) }) {
                Icon(Icons.Outlined.Difference, null, Modifier.size(16.dp))
                Text(if (message.changes.size > 1) "Review ${message.changes.size} files" else "Review changes", modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
}

@Composable
private fun WorkspaceScreen(
    repository: WorkbenchRepository,
    state: WorkbenchState,
    folder: String,
    onFolder: (String) -> Unit,
    onNew: () -> Unit,
    onDetails: () -> Unit,
    onFile: (String) -> Unit,
    onNewFolder: () -> Unit,
    editorCount: Int,
    onResumeEditor: () -> Unit
) {
    var entries by remember(state.selectedProjectId, folder) { mutableStateOf<List<WorkspaceEntry>?>(null) }
    var failure by remember(state.selectedProjectId, folder) { mutableStateOf<String?>(null) }
    var query by rememberSaveable(state.selectedProjectId, folder) { mutableStateOf("") }
    LaunchedEffect(state.selectedProjectId, state.loaded, state.projectLoading, folder, state.workspaceRevision) {
        if (state.loaded && !state.projectLoading && state.selectedProjectId != null) {
            try {
                entries = repository.listWorkspaceEntries(folder)
                failure = null
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                entries = emptyList()
                failure = error.message ?: "Could not open this folder."
            }
        }
    }
    val visible = entries.orEmpty().filter { it.name.contains(query.trim(), ignoreCase = true) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(state.projects.firstOrNull { it.id == state.selectedProjectId }?.name ?: "Project", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                IconButton(onClick = onDetails) { Icon(Icons.Outlined.Info, "Storage details") }
                IconButton(onClick = repository::refreshFiles) { Icon(Icons.Outlined.Refresh, "Refresh files") }
            }
            if (editorCount > 0) TextButton(onClick = onResumeEditor, enabled = !state.projectLoading) {
                Icon(Icons.Outlined.Code, null, Modifier.size(16.dp))
                Text("Open editors ($editorCount)", modifier = Modifier.padding(start = 6.dp))
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (folder.isNotEmpty()) IconButton(onClick = { onFolder(folder.substringBeforeLast('/', "")) }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Parent folder") }
                Text(folder.ifEmpty { "Files" }, fontSize = 14.sp, color = Muted, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = onNewFolder, enabled = state.loaded && !state.projectLoading && entries != null && failure == null) { Icon(Icons.Outlined.CreateNewFolder, "New folder") }
                TextButton(onClick = onNew, enabled = state.loaded && !state.projectLoading && entries != null && failure == null) { Icon(Icons.Outlined.Add, null, Modifier.size(16.dp)); Text("New file", modifier = Modifier.padding(start = 6.dp)) }
            }
            OutlinedTextField(query, { query = it }, modifier = Modifier.fillMaxWidth(), placeholder = { Text("Search this folder") }, leadingIcon = { Icon(Icons.Outlined.Search, null) }, singleLine = true, shape = RoundedCornerShape(14.dp))
        }
        if (entries == null) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp)) }
        else if (failure != null) item { Text(failure.orEmpty(), color = Muted, modifier = Modifier.padding(vertical = 24.dp)) }
        else if (visible.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Outlined.FolderOpen, null, Modifier.size(36.dp), tint = Muted)
                Text(if (query.isBlank()) "This folder is empty" else "No matching files", fontSize = 16.sp, modifier = Modifier.padding(top = 16.dp))
                if (query.isBlank()) Text("Create a file or ask Codex to build something.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
        items(visible, key = { it.path }) { entry ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable {
                if (entry.directory) onFolder(entry.path) else onFile(entry.path)
            }.padding(horizontal = 12.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (entry.directory) Icons.Outlined.Folder else Icons.Outlined.Description, null, Modifier.size(22.dp), tint = Accent)
                Text(entry.name, Modifier.weight(1f).padding(start = 14.dp), fontSize = 14.sp)
                Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = Muted)
            }
            HorizontalDivider(color = Line.copy(alpha = .5f))
        }
    }
}

@Composable
private fun StorageDetailsDialog(state: WorkbenchState, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Storage details") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                StoragePath("App data", state.appRootPath)
                StoragePath("Project", state.projectPath)
                StoragePath("Conversations", if (state.projectPath.isBlank()) "" else File(state.projectPath, "conversations.json").absolutePath)
                StoragePath("Workspace", state.workspacePath)
                StoragePath("Assets", state.assetsPath)
                StoragePath("Codex state", if (state.projectPath.isBlank()) "" else File(state.projectPath, "codex-home").absolutePath)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } }
    )
}

@Composable
private fun StoragePath(label: String, path: String) {
    Column {
        Text(label, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Muted)
        SelectionContainer {
            Text(path.ifBlank { "Preparing private storage…" }, fontSize = 10.sp, lineHeight = 14.sp, color = Muted, modifier = Modifier.padding(top = 3.dp))
        }
    }
}

@Composable
private fun NewProjectDialog(onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    val cleanName = name.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create project") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Keep conversations and files together in a dedicated project.", fontSize = 13.sp, lineHeight = 20.sp, color = Muted)
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 60 && it.none(Char::isISOControl)) name = it },
                    label = { Text("Project name") },
                    placeholder = { Text("My project") },
                    modifier = Modifier.fillMaxWidth().testTag("new-project-name"),
                    singleLine = true
                )
            }
        },
        confirmButton = { TextButton(enabled = cleanName.isNotEmpty(), onClick = { onCreate(cleanName) }) { Text("Create project") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun SettingsScreen(state: WorkbenchState, bundled: Boolean, appearance: String, onAppearance: (String) -> Unit, onStart: () -> Unit, onStop: () -> Unit, onLogin: () -> Unit, onLogout: () -> Unit, onCheckTools: () -> Unit, onToggleTool: (String, Boolean) -> Unit, onInstallDependency: (String, String) -> Unit, onLicenses: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item { SettingsCard("Appearance", Icons.Outlined.Palette) {
            Text("Choose how your workbench looks.", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
            listOf("Light", "Dark", "System").forEach { option ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).testTag("theme-$option").selectable(selected = appearance == option, role = Role.RadioButton, onClick = { onAppearance(option) }).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(when(option) { "Light" -> Icons.Outlined.LightMode; "Dark" -> Icons.Outlined.DarkMode; else -> Icons.Outlined.SettingsBrightness }, null, Modifier.size(20.dp), tint = Muted)
                    Text(option, Modifier.weight(1f).padding(start = 12.dp), fontSize = 14.sp)
                    RadioButton(selected = appearance == option, onClick = null)
                }
            }
        } }
        item { SettingsCard("On-device engine", Icons.Outlined.Memory) {
            Text(when { state.connected -> "Running on this phone"; state.connecting -> "Starting local runtime…"; bundled -> "Runtime packaged · Ready to start"; else -> "Android runtime not bundled yet" }, color = Accent, fontSize = 14.sp)
            Text(if (bundled) "The coding process runs inside this app. No computer or remote desktop is used." else "This is the native UI preview. Real coding and sign-in will become available after the Android runtime has been packaged and tested.", color = Muted, fontSize = 13.sp, lineHeight = 21.sp, modifier = Modifier.padding(top = 10.dp))
            if (bundled) Button(onClick = if (state.connected) onStop else onStart, enabled = !state.connecting, modifier = Modifier.padding(top = 16.dp), shape = RoundedCornerShape(12.dp)) { Text(if (state.connected) "Stop runtime" else "Start runtime") }
            else AssistChip(onClick = {}, label = { Text("Integration in progress", fontSize = 11.sp) }, enabled = false, modifier = Modifier.padding(top = 12.dp))
        } }
        item { SettingsCard("Development tools", Icons.Outlined.Code) {
            var managerOpen by rememberSaveable { mutableStateOf(false) }
            val enabled = state.enabledToolPackages.size
            val packaged = state.tools.filter { it.packaged && it.enabled }.map { it.packageName }.distinct().size
            Text("$packaged of $enabled requested tool packages included", fontSize = 14.sp)
            Text("Choose the tools and dependencies for this project.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            state.dependencyOperation?.let { Text(it, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
            Button(onClick = { managerOpen = true }, enabled = state.loaded, modifier = Modifier.padding(top = 12.dp)) { Text("Manage project tools") }
            if (managerOpen) ToolManagerDialog(state, { managerOpen = false }, onToggleTool, onCheckTools, onInstallDependency)
        } }
        item { SettingsCard("ChatGPT account", Icons.Outlined.PersonOutline) {
            Text(state.account ?: "Not connected", fontSize = 15.sp)
            Text("Sign-in uses OpenAI's device-code flow in your browser. This app never asks for your password.", color = Muted, fontSize = 13.sp, lineHeight = 21.sp, modifier = Modifier.padding(top = 10.dp))
            OutlinedButton(onClick = if (state.account == null) onLogin else onLogout, enabled = state.connected && !state.connecting && !state.projectLoading && !state.accountBusy && state.activeChat == null, shape = RoundedCornerShape(12.dp), modifier = Modifier.padding(top = 16.dp)) { Text(if (state.account == null) "Continue with ChatGPT" else "Sign out") }
            state.loginCode?.let { code ->
                SelectionContainer { Text(code, fontFamily = FontFamily.Monospace, fontSize = 24.sp, color = Accent, modifier = Modifier.padding(top = 16.dp)) }
                Row {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(code)) }) { Text("Copy code") }
                    TextButton(onClick = { state.loginUrl?.let { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) } }) { Text("Open sign-in") }
                }
            }
        } }
        item { SettingsCard("Designed to stay responsive", Icons.Outlined.Bolt) {
            Text("Native screens. Lazy conversation lists. File operations and the agent process run away from the UI thread.", fontSize = 13.sp, lineHeight = 21.sp, color = Muted)
            Text("Android may stop background work. Uninterrupted execution and device performance still need testing on your Samsung.", fontSize = 12.sp, lineHeight = 20.sp, color = Muted, modifier = Modifier.padding(top = 12.dp))
        } }
        item {
            Text("Pocket Workbench ${BuildConfig.VERSION_NAME}\nIndependent client, not an official OpenAI app.\nChats are local; desktop account-history sync is not included.", color = Muted, fontSize = 11.sp, lineHeight = 18.sp)
            TextButton(onClick = onLicenses, contentPadding = PaddingValues(0.dp)) { Text("Open-source licenses", fontSize = 12.sp) }
        }
    }
}

@Composable
private fun SettingsCard(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = Panel, shape = RoundedCornerShape(20.dp), border = BorderStroke(1.dp, Line)) {
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, Modifier.size(20.dp), tint = Muted); Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.padding(start = 10.dp)) }
            HorizontalDivider(color = Line, modifier = Modifier.padding(vertical = 18.dp))
            content()
        }
    }
}

@Composable
private fun NewFileDialog(onDismiss: () -> Unit, onCreate: (String, String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    val valid = name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"))
    AlertDialog(onDismissRequest = onDismiss, title = { Text("New file") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text("Filename") }, placeholder = { Text("project-brief.md") }, singleLine = true, isError = name.isNotEmpty() && !valid)
            OutlinedTextField(body, { if (it.length < 64_000) body = it }, label = { Text("Notes or code") }, minLines = 4, maxLines = 8)
        }
    }, confirmButton = { TextButton(onClick = { onCreate(name, body) }, enabled = valid) { Text("Create file") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
