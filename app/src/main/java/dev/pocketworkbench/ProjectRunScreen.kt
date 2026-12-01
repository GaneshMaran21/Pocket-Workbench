package dev.pocketworkbench

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketworkbench.data.*
import kotlinx.coroutines.launch

@Composable
internal fun ProjectRunScreen(repository: WorkbenchRepository, state: WorkbenchState, onPreview: (PreviewTarget) -> Unit) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var allowBuildNetwork by rememberSaveable(state.selectedProjectId) { mutableStateOf(false) }
    var workingFolder by rememberSaveable(state.selectedProjectId) { mutableStateOf("") }
    var info by remember(state.selectedProjectId, workingFolder) { mutableStateOf(ProjectRunInfo()) }
    var scanError by remember(state.selectedProjectId) { mutableStateOf<String?>(null) }
    var port by rememberSaveable(state.selectedProjectId) { mutableStateOf("5173") }
    var pythonPort by rememberSaveable(state.selectedProjectId) { mutableStateOf("8000") }
    var pythonModule by rememberSaveable(state.selectedProjectId) { mutableStateOf("main:app") }
    var manualPort by rememberSaveable(state.selectedProjectId) { mutableStateOf("5173") }
    var apiPorts by rememberSaveable(state.selectedProjectId) { mutableStateOf("") }
    var showCustom by rememberSaveable { mutableStateOf(false) }
    val busy = !state.connected || state.connecting || state.modelLoading || state.projectLoading || state.activeChat != null ||
        state.toolsChecking || state.dependencyOperation != null || state.accountBusy ||
        state.projectTasks.any { it.active && it.plan.serverPort == null }
    val runningPorts = state.projectTasks.filter { it.active }.mapNotNull { it.plan.serverPort }.toSet()
    val hasPython = info.files.any { it.endsWith(".py") || it in setOf("requirements.txt", "pyproject.toml", "Pipfile") }
    LaunchedEffect(state.selectedProjectId, workingFolder, state.workspaceRevision, state.loaded, state.projectLoading) {
        if (state.loaded && !state.projectLoading && state.selectedProjectId != null) {
            try { info = repository.projectRunInfo(workingFolder); scanError = null }
            catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (error: Exception) { scanError = error.message ?: "Could not inspect project files." }
        }
    }

    fun parsedPort(value: String): Int? = value.toIntOrNull()?.takeIf { it in 1024..65535 }
    fun preview(portNumber: Int) = onPreview(PreviewTarget.Loopback(portNumber, runningPorts + portNumber))

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Run & preview", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                IconButton(onClick = repository::refreshFiles) { Icon(Icons.Outlined.Refresh, "Refresh project actions") }
            }
            Text(state.projects.firstOrNull { it.id == state.selectedProjectId }?.name ?: "Project", color = colors.onSurfaceVariant, fontSize = 13.sp)
            if (!state.connected) Text("Start the on-device engine in Settings to run builds and tests.", fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            scanError?.let { Text(it, color = colors.error, fontSize = 12.sp) }
            state.dependencyOperation?.let { Text(it, fontSize = 12.sp); LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp)) }
            state.dependencyResult?.let { result ->
                var visible by rememberSaveable { mutableStateOf(false) }
                Text(result.lineSequence().firstOrNull().orEmpty(), fontSize = 12.sp)
                TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide installation output" else "View installation output") }
                if (visible) SelectionContainer { Text(result, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            }
        }
        item {
            RunCard("Working folder", Icons.Outlined.FolderOpen) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (workingFolder.isNotEmpty()) TextButton(onClick = { workingFolder = workingFolder.substringBeforeLast('/', "") }) { Text("Parent") }
                    Text(workingFolder.ifEmpty { "Workspace root" }, fontSize = 13.sp, modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Network for build and test tasks", fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Switch(checked = allowBuildNetwork, onCheckedChange = { allowBuildNetwork = it })
                }
                if (info.folders.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    info.folders.forEach { child -> AssistChip(onClick = { workingFolder = listOf(workingFolder, child).filter { it.isNotEmpty() }.joinToString("/") }, label = { Text(child) }) }
                }
            }
        }
        if (state.projectTasks.isNotEmpty()) {
            item { Text("Tasks", fontWeight = FontWeight.SemiBold, fontSize = 17.sp) }
            items(state.projectTasks, key = { it.id }) { task ->
                TaskCard(task, onStop = { repository.stopProjectTask(task.id) }, onPreview = { task.plan.serverPort?.let(::preview) })
            }
        }
        if (info.staticSites.isNotEmpty()) item {
            RunCard("Built websites", Icons.Outlined.Web) {
                Text("Open an existing HTML site directly from this project.", fontSize = 12.sp, color = colors.onSurfaceVariant)
                info.staticSites.forEach { site ->
                    OutlinedButton(onClick = {
                        val projectId = state.selectedProjectId ?: return@OutlinedButton
                        scope.launch {
                            try {
                                val root = repository.projectStaticRoot(site.folder)
                                if (repository.state.value.selectedProjectId == projectId) onPreview(PreviewTarget.Static(root, projectId, site.title))
                            } catch (error: Exception) { repository.showError(error.message ?: "Could not open preview.") }
                        }
                    }, modifier = Modifier.fillMaxWidth()) { Text(site.title) }
                }
            }
        }
        if (info.scripts.isNotEmpty()) item {
            RunCard("JavaScript project", Icons.Outlined.Javascript) {
                OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Server port") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                if ("package.json" in info.files) TextButton(onClick = { repository.installFolderDependency("npm", "", workingFolder) }, enabled = !busy) { Text("Install project dependencies") }
                info.scripts.forEach { script ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(script.name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(script.command, color = colors.onSurfaceVariant, fontSize = 11.sp, maxLines = 2)
                        }
                        FilledTonalButton(onClick = { repository.runProjectScript(script, if (isServerScript(script.name)) parsedPort(port) else null, workingFolder, allowBuildNetwork) },
                            enabled = !busy && (!isServerScript(script.name) || parsedPort(port) != null)) {
                            Text(if (isServerScript(script.name)) "Start" else "Run")
                        }
                    }
                }
            }
        }
        if (hasPython) item {
            RunCard("Python project", Icons.Outlined.Code) {
                OutlinedTextField(pythonModule, { pythonModule = it.take(120) }, label = { Text("ASGI application (module:app)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(pythonPort, { pythonPort = it.filter(Char::isDigit).take(5) }, label = { Text("API port") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                if ("requirements.txt" in info.files) TextButton(onClick = { repository.installFolderDependency("pip", "", workingFolder) }, enabled = !busy) { Text("Install requirements") }
                Button(onClick = {
                    val number = parsedPort(pythonPort) ?: return@Button
                    repository.runProjectTask(ProjectTaskPlan("Python web server", listOf("python", "-m", "uvicorn", pythonModule, "--host", "127.0.0.1", "--port", number.toString()), "python", number, networkAccess = true, workingDirectory = workingFolder))
                }, enabled = !busy && parsedPort(pythonPort) != null && pythonModule.matches(Regex("[A-Za-z_][A-Za-z0-9_.]*:[A-Za-z_][A-Za-z0-9_]*"))) { Text("Start ASGI server") }
                OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Python tests", listOf("python", "-m", "pytest", "-q"), "python", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Run tests") }
            }
        }
        if (info.files.any { it in setOf("go.mod", "Cargo.toml", "Makefile") }) item {
            RunCard("Other project actions", Icons.Outlined.Build) {
                if ("go.mod" in info.files) {
                    OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Go build", listOf("go", "build", "./..."), "go", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Go build") }
                    OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Go tests", listOf("go", "test", "./..."), "go", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Go tests") }
                }
                if ("Cargo.toml" in info.files) {
                    OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Cargo build", listOf("cargo", "build"), "cargo", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Cargo build") }
                    OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Cargo tests", listOf("cargo", "test"), "cargo", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Cargo tests") }
                }
                if ("Makefile" in info.files) OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Make build", listOf("make"), "make", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Make build") }
            }
        }
        if (info.files.any { it in setOf("build.gradle", "build.gradle.kts", "pom.xml", "CMakeLists.txt") }) item {
            RunCard("Build tools", Icons.Outlined.Build) {
                if (info.files.any { it in setOf("build.gradle", "build.gradle.kts") }) {
                    if ("gradlew" in info.files) {
                        OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Gradle build", listOf("/system/bin/sh", "gradlew", "build"), "java", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Gradle build") }
                        OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Gradle tests", listOf("/system/bin/sh", "gradlew", "test"), "java", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Gradle tests") }
                    } else Text("Use a custom task with your installed Gradle command.", fontSize = 12.sp, color = colors.onSurfaceVariant)
                }
                if ("pom.xml" in info.files) OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("Maven build", listOf("mvn", "package"), "mvn", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Maven package") }
                if ("CMakeLists.txt" in info.files) {
                    OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("CMake configure", listOf("cmake", "-S", ".", "-B", "build"), "cmake", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("Configure CMake") }
                    OutlinedButton(onClick = { repository.runProjectTask(ProjectTaskPlan("CMake build", listOf("cmake", "--build", "build"), "cmake", networkAccess = allowBuildNetwork, workingDirectory = workingFolder)) }, enabled = !busy) { Text("CMake build") }
                }
            }
        }
        item {
            RunCard("Open a local server", Icons.Outlined.Language) {
                Text("Preview an HTTP service started by Codex or a project task.", fontSize = 12.sp, color = colors.onSurfaceVariant)
                OutlinedTextField(manualPort, { manualPort = it.filter(Char::isDigit).take(5) }, label = { Text("Local port") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                OutlinedTextField(apiPorts, { apiPorts = it.filter { char -> char.isDigit() || char == ',' || char == ' ' }.take(60) },
                    label = { Text("Additional API ports (optional)") }, placeholder = { Text("8000, 8080") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(onClick = {
                    val number = parsedPort(manualPort) ?: return@Button
                    val extras = apiPorts.split(',').mapNotNull { parsedPort(it.trim()) }.toSet()
                    onPreview(PreviewTarget.Loopback(number, runningPorts + extras + number))
                }, enabled = parsedPort(manualPort) != null) { Text("Open preview") }
            }
        }
        item {
            OutlinedButton(onClick = { showCustom = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Text("Custom task", modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
    if (showCustom) {
        var command by rememberSaveable { mutableStateOf("") }
        var title by rememberSaveable { mutableStateOf("Custom task") }
        var server by rememberSaveable { mutableStateOf(false) }
        var customPort by rememberSaveable { mutableStateOf("8080") }
        var network by rememberSaveable { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { showCustom = false }, title = { Text("Run project task") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(title, { title = it.take(60) }, label = { Text("Task name") }, singleLine = true)
                OutlinedTextField(command, { command = it.take(8000) }, label = { Text("Command") }, minLines = 3, maxLines = 6)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Web server", Modifier.weight(1f)); Switch(checked = server, onCheckedChange = { server = it })
                }
                if (server) OutlinedTextField(customPort, { customPort = it.filter(Char::isDigit).take(5) }, label = { Text("Loopback port") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Allow network", Modifier.weight(1f)); Switch(checked = network || server, onCheckedChange = { network = it }, enabled = !server)
                }
                Text("Runs in the selected project through the on-device Codex workspace sandbox.", fontSize = 12.sp, color = colors.onSurfaceVariant)
            } },
            confirmButton = { TextButton(onClick = {
                val number = if (server) parsedPort(customPort) else null
                repository.runProjectTask(ProjectTaskPlan(title.ifBlank { "Custom task" }, listOf("/system/bin/sh", "-c", command),
                    serverPort = number, environment = number?.let { mapOf("HOST" to "127.0.0.1", "PORT" to it.toString()) }.orEmpty(), networkAccess = network || server, workingDirectory = workingFolder))
                showCustom = false
            }, enabled = !busy && command.isNotBlank() && (!server || parsedPort(customPort) != null)) { Text("Run") } },
            dismissButton = { TextButton(onClick = { showCustom = false }) { Text("Cancel") } })
    }
}

@Composable
private fun RunCard(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, Modifier.size(20.dp)); Text(title, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 9.dp)) }
            content()
        }
    }
}

@Composable
private fun TaskCard(task: ProjectTask, onStop: () -> Unit, onPreview: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val clipboard = LocalClipboardManager.current
    var expanded by rememberSaveable(task.id) { mutableStateOf(false) }
    val status = when (task.status) {
        ProjectTaskStatus.STARTING -> "Starting"
        ProjectTaskStatus.RUNNING -> if (task.plan.serverPort != null && task.previewReady) "Server ready" else "Running"
        ProjectTaskStatus.STOPPING -> "Stopping"
        ProjectTaskStatus.SUCCEEDED -> "Completed"
        ProjectTaskStatus.FAILED -> "Failed"
        ProjectTaskStatus.STOPPED -> "Stopped"
    }
    RunCard(task.plan.title, Icons.Outlined.Terminal) {
        if (task.plan.workingDirectory.isNotEmpty()) Text(task.plan.workingDirectory, fontSize = 11.sp, color = colors.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (task.active) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(status + (task.exitCode?.let { " · exit $it" } ?: ""), fontSize = 12.sp, color = if (task.status == ProjectTaskStatus.FAILED) colors.error else colors.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = if (task.active) 8.dp else 0.dp))
            if (task.active) TextButton(onClick = onStop, enabled = task.status != ProjectTaskStatus.STOPPING) { Text("Stop") }
        }
        if (task.previewReady) Button(onClick = onPreview) { Text("Open website") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide logs" else "View logs") }
            if (task.output.isNotEmpty()) IconButton(onClick = { clipboard.setText(AnnotatedString(task.output)) }) { Icon(Icons.Outlined.ContentCopy, "Copy task logs", Modifier.size(17.dp)) }
        }
        if (expanded) {
            val scroll = rememberScrollState()
            SelectionContainer {
                Text((task.output.ifBlank { "Waiting for output…" }).replace(Regex("\u001B\\[[0-9;?]*[A-Za-z]"), ""),
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(scroll).padding(8.dp))
            }
        }
    }
}
