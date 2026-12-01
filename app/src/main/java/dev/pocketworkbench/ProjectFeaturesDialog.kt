package dev.pocketworkbench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.pocketworkbench.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ProjectFeaturesDialog(repository: WorkbenchRepository, state: WorkbenchState, onDismiss: () -> Unit, onUseSkill: (String) -> Unit, onReview: () -> Unit, onRun: () -> Unit) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var section by rememberSaveable { mutableIntStateOf(0) }
    var info by remember { mutableStateOf(ProjectFeatureState()) }
    var instructions by remember { mutableStateOf("") }
    var original by remember { mutableStateOf("") }
    var instructionLoaded by remember { mutableStateOf(false) }
    var git by remember { mutableStateOf("") }
    var gitFolder by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var createSkill by remember { mutableStateOf(false) }
    var createMcp by remember { mutableStateOf(false) }
    var gitAction by remember { mutableStateOf<String?>(null) }
    val idle = !state.connecting && !state.projectLoading && !state.modelLoading && state.activeChat == null &&
        state.projectTasks.none { it.active } && state.dependencyOperation == null && !state.toolsChecking && !state.accountBusy && state.loginCode == null

    fun operation(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try { block() }
            catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) { error = failure.message ?: "Operation failed." }
            finally { busy = false }
        }
    }
    LaunchedEffect(state.selectedProjectId) {
        operation { original = repository.readProjectInstructions(); instructions = original; instructionLoaded = true }
    }
    Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Column(Modifier.fillMaxSize().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss, enabled = !busy) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close project settings") }
                    Column(Modifier.weight(1f)) {
                        Text("Project settings", fontSize = 19.sp, fontWeight = FontWeight.Medium)
                        Text(state.projects.firstOrNull { it.id == state.selectedProjectId }?.name.orEmpty(), fontSize = 12.sp, color = colors.onSurfaceVariant)
                    }
                    IconButton(enabled = !busy, onClick = {
                        operation {
                            when(section) {
                                0 -> { original = repository.readProjectInstructions(); instructions = original; instructionLoaded = true }
                                1, 2 -> info = repository.loadProjectFeatures()
                                3 -> git = repository.gitStatus(gitFolder.trim())
                            }
                        }
                    }) { Icon(Icons.Outlined.Refresh, "Refresh project settings") }
                }
                TabRow(selectedTabIndex = section) {
                    listOf("Instructions", "Skills", "MCP", "Git").forEachIndexed { index, label ->
                        Tab(selected = section == index, onClick = {
                            section = index
                            if (!busy && state.connected && index != 0) operation {
                                if (index == 3) git = repository.gitStatus(gitFolder.trim()) else info = repository.loadProjectFeatures()
                            }
                        }, text = { Text(label, fontSize = 12.sp) })
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = colors.error, fontSize = 12.sp, modifier = Modifier.padding(12.dp)) }
                when (section) {
                    0 -> Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Project instructions", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text("Saved as AGENTS.md in this workspace. Codex reads this file when working in the project.", fontSize = 13.sp, color = colors.onSurfaceVariant)
                        OutlinedTextField(instructions, { if (it.length <= 256_000) instructions = it },
                            modifier = Modifier.fillMaxWidth().weight(1f), textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                            placeholder = { Text("Project conventions, commands and requirements") }, enabled = instructionLoaded && !busy)
                        Button(onClick = { operation { repository.saveProjectInstructions(original, instructions); original = instructions } },
                            enabled = instructionLoaded && !busy && idle && instructions != original) { Text("Save instructions") }
                    }
                    1 -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item {
                            Button(onClick = { createSkill = true }, enabled = idle && !busy) { Text("Create skill") }
                            if (!state.connected) Text("Start the engine to discover and enable skills.", fontSize = 13.sp)
                            info.errors.filter { it.startsWith("Skills") }.forEach { Text(it, fontSize = 12.sp, color = colors.error) }
                        }
                        items(info.skills, key = { it.path }) { skill ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(skill.name, fontWeight = FontWeight.Medium)
                                    Text(skill.description, fontSize = 12.sp, color = colors.onSurfaceVariant)
                                    TextButton(onClick = { onUseSkill(skill.name) }, enabled = skill.enabled && !busy) { Text("Use in chat") }
                                }
                                Switch(checked = skill.enabled, onCheckedChange = { enabled -> operation { repository.setSkillEnabled(skill, enabled); info = repository.loadProjectFeatures() } }, enabled = idle && !busy && state.connected)
                            }
                            HorizontalDivider()
                        }
                    }
                    2 -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item {
                            Text("Local MCP servers", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                            Text("Run a project-owned Node.js or Python MCP program on this device.", fontSize = 13.sp, color = colors.onSurfaceVariant)
                            Button(onClick = { createMcp = true }, enabled = idle && !busy && state.connected) { Text("Add local server") }
                            info.errors.filter { it.startsWith("MCP") }.forEach { Text(it, fontSize = 12.sp, color = colors.error) }
                        }
                        items((info.configuredServers + info.servers.map { it.name }).distinct(), key = { it }) { name ->
                            val server = info.servers.firstOrNull { it.name == name }
                            Text(name, fontWeight = FontWeight.Medium)
                            Text(server?.let { "${it.tools.size} advertised tools · ${it.authStatus.ifBlank { "Status available" }}" } ?: "Configured · status unavailable", fontSize = 12.sp, color = colors.onSurfaceVariant)
                            if (server != null) server.tools.take(20).forEach { Text(it, fontSize = 12.sp) }
                            TextButton(onClick = { operation { repository.disableLocalMcp(name); info = repository.loadProjectFeatures() } }, enabled = idle && state.connected && !busy) { Text("Disable server") }
                            HorizontalDivider()
                        }
                    }
                    else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item {
                            Text("Version control", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(gitFolder, { gitFolder = it.take(240); git = "" }, label = { Text("Repository folder (optional)") }, placeholder = { Text("Workspace root") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            TextButton(onClick = { operation { git = repository.gitStatus(gitFolder.trim()) } }, enabled = idle && state.connected && !busy) { Text("Refresh status") }
                            SelectionContainer { Text(git.ifBlank { "Refresh to inspect the current working tree." }, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                            listOf("init" to "Initialize repository", "clone" to "Clone HTTPS repository", "log" to "Commit history", "diff" to "Change summary",
                                "stage" to "Stage all changes", "commit" to "Commit", "branch" to "New branch",
                                "identity-name" to "Set Git author name", "identity-email" to "Set Git author email", "remote" to "Add HTTPS origin", "fetch" to "Fetch origin", "pull" to "Pull (fast-forward)", "push" to "Push current branch").forEach { (action, label) ->
                                OutlinedButton(onClick = { gitAction = action }, enabled = idle && state.connected && !busy, modifier = Modifier.fillMaxWidth()) { Text(label) }
                            }
                            Button(onClick = onReview, enabled = idle && state.connected && state.account != null && !busy && gitFolder.isBlank()) { Text("Review workspace changes with Codex") }
                        }
                    }
                }
            }
        }
    }
    if (createSkill) {
        var name by rememberSaveable { mutableStateOf("") }
        var description by rememberSaveable { mutableStateOf("") }
        var body by rememberSaveable { mutableStateOf("") }
        AlertDialog(onDismissRequest = { createSkill = false }, title = { Text("Create project skill") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(64) }, label = { Text("Skill name") }, singleLine = true)
                OutlinedTextField(description, { description = it.take(300) }, label = { Text("Description") }, singleLine = true)
                OutlinedTextField(body, { body = it.take(64_000) }, label = { Text("Instructions") }, minLines = 3, maxLines = 7)
            } },
            confirmButton = { TextButton(enabled = name.isNotBlank() && description.isNotBlank() && body.isNotBlank() && !busy, onClick = {
                createSkill = false
                operation { repository.createProjectSkill(name, description, body); if (state.connected) info = repository.loadProjectFeatures() }
            }) { Text("Create") } }, dismissButton = { TextButton(onClick = { createSkill = false }) { Text("Cancel") } })
    }
    if (createMcp) {
        var name by rememberSaveable { mutableStateOf("") }
        var program by rememberSaveable { mutableStateOf("") }
        var args by rememberSaveable { mutableStateOf("") }
        var command by rememberSaveable { mutableStateOf("node") }
        AlertDialog(onDismissRequest = { createMcp = false }, title = { Text("Add local MCP server") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(64) }, label = { Text("Server name") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("node", "python").forEach { FilterChip(selected = command == it, onClick = { command = it }, label = { Text(it) }) }
                }
                OutlinedTextField(program, { program = it.take(240) }, label = { Text("Project-relative program file") }, singleLine = true)
                OutlinedTextField(args, { args = it.take(1000) }, label = { Text("Arguments (one per line)") }, maxLines = 4)
                Text("The server program executes on this phone. Only add programs you trust.", fontSize = 12.sp, color = colors.onSurfaceVariant)
            } },
            confirmButton = { TextButton(enabled = name.isNotBlank() && program.isNotBlank() && !busy, onClick = {
                createMcp = false
                operation { repository.configureLocalMcp(name, command, listOf(program.trim()) + args.lines().filter { it.isNotBlank() }); info = repository.loadProjectFeatures() }
            }) { Text("Add") } }, dismissButton = { TextButton(onClick = { createMcp = false }) { Text("Cancel") } })
    }
    gitAction?.let { action ->
        var value by rememberSaveable(action) { mutableStateOf("") }
        val needsValue = action in setOf("commit", "branch", "remote", "clone", "identity-name", "identity-email")
        AlertDialog(onDismissRequest = { gitAction = null }, title = { Text("Git $action") },
            text = {
                if (needsValue) OutlinedTextField(value, { value = it.take(500) }, label = { Text(when(action) { "commit" -> "Commit message"; "branch" -> "Branch name"; "identity-name" -> "Author name"; "identity-email" -> "Author email"; else -> "Repository HTTPS URL" }) })
                else Text(when(action) { "stage" -> "Stage repository changes, excluding common dependency directories. Review the status before committing."; "push" -> "Publish the current branch to origin."; "pull" -> "Fast-forward from origin."; else -> "Run this Git operation in the selected project." })
            },
            confirmButton = { TextButton(enabled = !needsValue || value.isNotBlank(), onClick = { repository.runGitAction(action, value, gitFolder.trim()); gitAction = null; onRun() }) { Text("Run") } },
            dismissButton = { TextButton(onClick = { gitAction = null }) { Text("Cancel") } })
    }
}

@Composable
internal fun AgentQuestionDialog(request: AgentQuestionRequest, onAnswer: (Map<String, String>) -> Unit) {
    val answers = remember(request.id) { mutableStateMapOf<String, String>() }
    AlertDialog(onDismissRequest = {}, title = { Text("Codex needs your input") },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(request.questions, key = { it.id }) { question ->
                    Text(question.header.ifBlank { "Question" }, fontWeight = FontWeight.Medium)
                    Text(question.text, fontSize = 13.sp)
                    question.options.forEach { (label, description) ->
                        OutlinedButton(onClick = { answers[question.id] = label }, modifier = Modifier.fillMaxWidth()) {
                            Column {
                                Text(label)
                                if (description.isNotBlank()) Text(description, fontSize = 11.sp)
                            }
                        }
                    }
                    OutlinedTextField(answers[question.id].orEmpty(), { answers[question.id] = it.take(2000) }, label = { Text("Your answer") }, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = if (question.secret) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
                }
            }
        },
        confirmButton = { TextButton(enabled = request.questions.all { !answers[it.id].isNullOrBlank() }, onClick = { onAnswer(answers.toMap()) }) { Text("Send answers") } })
}
