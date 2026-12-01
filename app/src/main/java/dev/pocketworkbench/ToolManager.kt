package dev.pocketworkbench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.pocketworkbench.data.WorkbenchState

@Composable
internal fun ToolManagerDialog(
    state: WorkbenchState,
    onDismiss: () -> Unit,
    onToggle: (String, Boolean) -> Unit,
    onCheck: () -> Unit,
    onInstall: (String, String) -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var nativeRequest by rememberSaveable { mutableStateOf(false) }
    var dependencyDialog by rememberSaveable { mutableStateOf(false) }
    var showOutput by rememberSaveable { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val colors = MaterialTheme.colorScheme
    val busy = state.connecting || state.modelLoading || state.projectLoading || state.activeChat != null ||
        state.accountBusy || state.loginCode != null || state.toolsChecking || state.dependencyOperation != null || state.projectTasks.any { it.active }
    val availableManagers = state.tools.filter { it.command in setOf("npm", "pip") && it.packaged && it.enabled }.map { it.command }
    val recommended = buildSet {
        if (state.files.any { it in setOf("package.json", "package-lock.json", "pnpm-lock.yaml", "yarn.lock") }) add("nodejs-lts")
        if (state.files.any { it in setOf("pyproject.toml", "requirements.txt", "Pipfile", "setup.py") }) add("python")
        if ("go.mod" in state.files) add("golang")
        if ("Cargo.toml" in state.files) add("rust")
        if ("CMakeLists.txt" in state.files) add("cmake")
        if ("Makefile" in state.files) add("make")
        if (state.files.any { it in setOf("build.gradle", "build.gradle.kts", "pom.xml") }) add("openjdk-21")
    }
    val groups = state.tools.groupBy { it.packageName }.entries
        .filter { (name, tools) -> name.contains(query.trim(), ignoreCase = true) || tools.any { it.command.contains(query.trim(), ignoreCase = true) } }
        .sortedWith(compareByDescending<Map.Entry<String, List<dev.pocketworkbench.runtime.LocalToolStatus>>> { it.key in state.enabledToolPackages }
            .thenByDescending { it.key in recommended }.thenBy { it.key })
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Column(Modifier.fillMaxSize().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close project tools") }
                    Column(Modifier.weight(1f)) {
                        Text("Project tools", fontSize = 19.sp, fontWeight = FontWeight.Medium)
                        Text(state.projects.firstOrNull { it.id == state.selectedProjectId }?.name ?: "Project", fontSize = 12.sp, color = colors.onSurfaceVariant)
                    }
                    IconButton(onClick = { nativeRequest = true }, enabled = !busy) { Icon(Icons.Outlined.Add, "Request native package") }
                }
                HorizontalDivider()
                OutlinedTextField(query, { query = it }, placeholder = { Text("Search tools or packages") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    singleLine = true, modifier = Modifier.fillMaxWidth().padding(12.dp))
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Text("Enable tools for this project. Native packages must be included in the installed APK. Compatible Python and JavaScript packages can be installed from here.",
                            color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 19.sp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { dependencyDialog = true }, enabled = !busy && state.connected && state.toolsPrepared && availableManagers.isNotEmpty()) { Text("Install dependency") }
                            TextButton(onClick = onCheck, enabled = !busy && state.connected && state.toolsPrepared) { Text("Check tools") }
                        }
                        state.dependencyOperation?.let { Text(it, fontSize = 13.sp); LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp)) }
                        if (state.toolsChecking) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
                        state.dependencyResult?.let { result ->
                            Text(result.lineSequence().firstOrNull().orEmpty(), fontSize = 13.sp)
                            TextButton(onClick = { showOutput = !showOutput }) { Text(if (showOutput) "Hide output" else "View output") }
                            if (showOutput) SelectionContainer { Text(result, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                        }
                        state.toolchainError?.let { detail ->
                            var showDetails by rememberSaveable { mutableStateOf(false) }
                            Text("Tool preparation failed.", color = colors.error, fontSize = 12.sp)
                            TextButton(onClick = { showDetails = !showDetails }) { Text(if (showDetails) "Hide details" else "Show details") }
                            if (showDetails) SelectionContainer { Text(detail, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    }
                    items(groups, key = { it.key }) { (name, tools) ->
                        val selected = name in state.enabledToolPackages
                        val packaged = tools.any { it.packaged }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                Text(when (name) { "nodejs-lts" -> "Node.js / npm"; "python" -> "Python / pip"; else -> name }, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                                Text(tools.map { it.command }.take(8).joinToString(", ") + if (tools.size > 8) " +${tools.size - 8} more" else "", color = colors.onSurfaceVariant, fontSize = 12.sp)
                                Text(when {
                                    selected && !packaged -> "Requested · build required"
                                    !packaged -> "Available to request"
                                    selected -> "Enabled"
                                    else -> "Packaged · disabled"
                                } + if (name in recommended) " · Recommended" else "", color = colors.onSurfaceVariant, fontSize = 11.sp)
                                tools.filter { it.version != null || it.error != null }.forEach {
                                    Text(it.version ?: "${it.command}: check failed", fontSize = 11.sp, color = if (it.error != null) colors.error else colors.onSurfaceVariant)
                                }
                            }
                            Switch(checked = selected, onCheckedChange = { onToggle(name, it) }, enabled = !busy && state.loaded)
                        }
                        HorizontalDivider()
                    }
                    if (groups.isEmpty()) item { Text("No matching tools. Use + to request a native package by name.", color = colors.onSurfaceVariant, fontSize = 13.sp) }
                    item {
                        val requested = state.enabledToolPackages - state.tools.filter { it.packaged }.map { it.packageName }.toSet()
                        if (requested.isNotEmpty()) TextButton(onClick = { clipboard.setText(AnnotatedString(requested.sorted().joinToString(" "))) }) {
                            Icon(Icons.Outlined.ContentCopy, null, Modifier.size(16.dp))
                            Text("Copy requested native packages", modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
        }
    }
    if (nativeRequest) {
        var name by rememberSaveable { mutableStateOf("") }
        AlertDialog(onDismissRequest = { nativeRequest = false }, title = { Text("Request native package") },
            text = { Column { Text("Add an official Android package to this project's build requests.", fontSize = 13.sp); OutlinedTextField(name, { name = it.take(80) }, label = { Text("Package name") }, singleLine = true) } },
            confirmButton = { TextButton(enabled = !busy && name.trim().matches(Regex("[a-z0-9][a-z0-9+.-]{0,79}")), onClick = { onToggle(name.trim(), true); nativeRequest = false }) { Text("Request") } },
            dismissButton = { TextButton(onClick = { nativeRequest = false }) { Text("Cancel") } })
    }
    if (dependencyDialog) {
        var manager by rememberSaveable { mutableStateOf(availableManagers.firstOrNull().orEmpty()) }
        var specification by rememberSaveable { mutableStateOf("") }
        AlertDialog(onDismissRequest = { dependencyDialog = false }, title = { Text("Install project dependency") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    availableManagers.forEach { option -> FilterChip(selected = manager == option, onClick = { manager = option }, label = { Text(option) }) }
                }
                OutlinedTextField(specification, { specification = it.take(200) }, label = { Text("Package name") },
                    placeholder = { Text(if (manager == "pip") "requests==2.32.5" else "@scope/package@1.0.0") }, singleLine = true)
                Text(if (manager == "pip") "Installs a compatible wheel into this project's Python packages." else "Installs into the workspace with package lifecycle scripts disabled.", fontSize = 12.sp, color = colors.onSurfaceVariant)
                val manifest = if (manager == "pip") "requirements.txt" else "package.json"
                if (manifest in state.files && manager in availableManagers) TextButton(onClick = {
                    onInstall(manager, "")
                    dependencyDialog = false
                }, enabled = !busy) { Text("Install from $manifest") }
            } },
            confirmButton = { TextButton(enabled = !busy && manager in availableManagers && specification.isNotBlank(), onClick = { onInstall(manager, specification); dependencyDialog = false }) { Text("Install") } },
            dismissButton = { TextButton(onClick = { dependencyDialog = false }) { Text("Cancel") } })
    }
}
