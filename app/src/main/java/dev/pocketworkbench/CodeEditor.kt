package dev.pocketworkbench

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pocketworkbench.data.CodeChange
import dev.pocketworkbench.data.WorkbenchRepository
import dev.pocketworkbench.data.localCodeChange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class EditorDocument(val path: String, initial: String) {
    var original by mutableStateOf(initial)
        private set
    var value by mutableStateOf(TextFieldValue(initial))
        private set
    private val undoHistory = mutableStateListOf<TextFieldValue>()
    private val redoHistory = mutableStateListOf<TextFieldValue>()
    val dirty get() = value.text != original
    val canUndo get() = undoHistory.isNotEmpty()
    val canRedo get() = redoHistory.isNotEmpty()

    fun edit(next: TextFieldValue) {
        if (next.text.length > 256_000) return
        if (next.text != value.text) {
            undoHistory += value.copy(composition = null)
            val limit = (2_000_000 / maxOf(1, next.text.length)).coerceIn(2, 40)
            while (undoHistory.size > limit) undoHistory.removeAt(0)
            redoHistory.clear()
        }
        value = next
    }

    fun undo() {
        if (!canUndo) return
        redoHistory += value.copy(composition = null)
        value = undoHistory.removeAt(undoHistory.lastIndex)
    }

    fun redo() {
        if (!canRedo) return
        undoHistory += value.copy(composition = null)
        value = redoHistory.removeAt(redoHistory.lastIndex)
    }

    fun saved(content: String) { original = content }

    fun replaceSelection(replacement: String) {
        val start = value.selection.min
        val end = value.selection.max
        val next = value.text.replaceRange(start, end, replacement)
        edit(TextFieldValue(next, TextRange(start + replacement.length)))
    }
}

internal class EditorSession {
    val documents = mutableStateListOf<EditorDocument>()
    var selected by mutableStateOf<String?>(null)
    var visible by mutableStateOf(false)
    val current get() = documents.firstOrNull { it.path == selected }

    fun open(path: String, content: String): Boolean {
        val existing = documents.indexOfFirst { it.path == path }
        if (existing >= 0) {
            if (!documents[existing].dirty && documents[existing].original != content) documents[existing] = EditorDocument(path, content)
        } else {
            if (documents.size >= 6) {
                val clean = documents.indexOfFirst { !it.dirty && it.path != selected }
                if (clean < 0) return false
                documents.removeAt(clean)
            }
            documents += EditorDocument(path, content)
        }
        selected = path
        visible = true
        return true
    }

    fun close(document: EditorDocument) {
        val index = documents.indexOf(document)
        if (index < 0) return
        documents.removeAt(index)
        if (selected == document.path) selected = documents.getOrNull(index.coerceAtMost(documents.lastIndex))?.path
        if (documents.isEmpty()) visible = false
    }
}

internal class EditorViewModel : ViewModel() {
    private val sessions = mutableMapOf<String, EditorSession>()
    fun session(projectId: String): EditorSession = sessions.getOrPut(projectId) { EditorSession() }
}

private fun language(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
    "kt", "kts" -> "Kotlin"
    "java" -> "Java"
    "py", "pyw" -> "Python"
    "js", "jsx", "mjs", "cjs" -> "JavaScript"
    "ts", "tsx" -> "TypeScript"
    "json" -> "JSON"
    "html", "htm", "xml", "svg" -> "Markup"
    "css", "scss" -> "CSS"
    "sh", "bash", "zsh" -> "Shell"
    "yaml", "yml", "toml" -> "Config"
    "md", "markdown" -> "Markdown"
    "rs" -> "Rust"
    "go" -> "Go"
    "c", "h", "cpp", "hpp" -> "C/C++"
    else -> "Text"
}

private val keywords = "fun|val|var|class|interface|object|data|sealed|enum|package|import|public|private|protected|internal|override|abstract|static|final|const|let|function|def|async|await|return|if|else|elif|when|switch|case|default|for|while|do|break|continue|try|catch|except|finally|throw|raise|new|this|self|super|extends|implements|in|is|as|from|with|yield|lambda|pass|fn|mut|struct|impl|use|match|pub|func|defer|go|select|true|false|null|nil|None|True|False"
private val stringToken = """(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`(?:\\.|[^`\\])*`)"""
private val numberToken = """\b(?:0[xX][0-9a-fA-F]+|\d+(?:\.\d+)?)\b"""
private data class EditorPalette(val gutter: Color, val keyword: Color, val string: Color, val number: Color, val comment: Color)

private class CodeTransformation(path: String, private val palette: EditorPalette) : VisualTransformation {
    private val language = language(path)
    private val comment = when (language) {
        "Python", "Shell", "Config" -> "#[^\\n]*"
        "Kotlin", "Java", "JavaScript", "TypeScript", "Rust", "Go", "C/C++", "CSS" -> "//[^\\n]*|/\\*.*?\\*/"
        "Markup" -> "<!--.*?-->"
        else -> "(?!)"
    }
    private val tokenPattern = Regex("($comment)|($stringToken)|($numberToken)|(\\b(?:$keywords)\\b)")
    private val highlight = language != "Text" && language != "Markdown"

    override fun filter(text: AnnotatedString): TransformedText {
        val source = text.text
        val starts = ArrayList<Int>().apply {
            add(0)
            source.forEachIndexed { index, char -> if (char == '\n') add(index + 1) }
        }
        val width = starts.size.toString().length.coerceAtLeast(2)
        val prefixSize = width + 3
        val transformedStarts = starts.mapIndexed { index, start -> start + index * prefixSize }
        fun lineIndex(values: List<Int>, offset: Int): Int {
            val index = values.binarySearch(offset)
            return if (index >= 0) index else (-index - 2).coerceAtLeast(0)
        }
        val result = buildAnnotatedString {
            starts.forEachIndexed { index, start ->
                withStyle(SpanStyle(color = palette.gutter)) { append((index + 1).toString().padStart(width)); append(" │ ") }
                val end = starts.getOrNull(index + 1) ?: source.length
                val line = source.substring(start, end)
                val offset = length
                append(line)
                if (highlight) tokenPattern.findAll(line).forEach { match ->
                    val color = when {
                        match.groupValues[1].isNotEmpty() -> palette.comment
                        match.groupValues[2].isNotEmpty() -> palette.string
                        match.groupValues[3].isNotEmpty() -> palette.number
                        else -> palette.keyword
                    }
                    addStyle(SpanStyle(color = color), offset + match.range.first, offset + match.range.last + 1)
                }
            }
        }
        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                val line = lineIndex(starts, offset)
                return offset + (line + 1) * prefixSize
            }
            override fun transformedToOriginal(offset: Int): Int {
                val line = lineIndex(transformedStarts, offset)
                return (offset - (line + 1) * prefixSize).coerceIn(starts[line], source.length)
            }
        }
        return TransformedText(result, mapping)
    }
}

@Composable
internal fun CodeEditorDialog(session: EditorSession, repository: WorkbenchRepository) {
    val document = session.current ?: return
    val scope = rememberCoroutineScope()
    val workbench by repository.state.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.red < 0.5f
    val palette = remember(dark, colors.onSurfaceVariant) {
        if (dark) EditorPalette(colors.onSurfaceVariant, Color(0xffc4a6ff), Color(0xffb5e3a3), Color(0xffe8bd86), Color(0xff94a3b8))
        else EditorPalette(colors.onSurfaceVariant, Color(0xff7351b5), Color(0xff26764a), Color(0xffa25b04), Color(0xff667789))
    }
    var saving by remember { mutableStateOf(false) }
    var error by remember(session.selected) { mutableStateOf<String?>(null) }
    var closeTarget by remember { mutableStateOf<EditorDocument?>(null) }
    var review by remember { mutableStateOf<CodeChange?>(null) }
    var reviewing by remember { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable(document.path) { mutableStateOf("") }
    var replacement by rememberSaveable(document.path) { mutableStateOf("") }
    val focus = remember(document.path) { FocusRequester() }
    val transformation = remember(document.path, palette) { CodeTransformation(document.path, palette) }

    fun findNext() {
        if (query.isEmpty()) return
        val text = document.value.text
        val start = text.indexOf(query, document.value.selection.max, ignoreCase = true).takeIf { it >= 0 }
            ?: text.indexOf(query, ignoreCase = true)
        if (start < 0) { error = "No matches found."; return }
        error = null
        document.edit(document.value.copy(selection = TextRange(start, start + query.length), composition = null))
        focus.requestFocus()
    }

    Dialog(onDismissRequest = { if (!saving) session.visible = false },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Column(Modifier.fillMaxSize().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { session.visible = false }, enabled = !saving) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to workspace") }
                    Column(Modifier.weight(1f)) {
                        Text(document.path.substringAfterLast('/'), fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(document.path, color = colors.onSurfaceVariant, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = {
                        val original = document.original
                        val content = document.value.text
                        saving = true
                        scope.launch {
                            try {
                                repository.saveFile(document.path, original, content)
                                document.saved(content)
                                repository.refreshFiles()
                                error = null
                            } catch (failure: Exception) { error = failure.message ?: "Could not save file." }
                            finally { saving = false }
                        }
                    }, enabled = document.dirty && !saving && workbench.activeChat == null && !workbench.projectLoading) { Text(if (saving) "Saving…" else "Save changes") }
                }
                HorizontalDivider()
                LazyRow(contentPadding = PaddingValues(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(session.documents, key = { it.path }) { tab ->
                        Row(Modifier.padding(vertical = 5.dp).clip(RoundedCornerShape(8.dp)).background(if (tab.path == document.path) colors.surfaceVariant else Color.Transparent)
                            .clickable(enabled = !saving) { session.selected = tab.path }.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(tab.path.substringAfterLast('/') + if (tab.dirty) " •" else "", fontSize = 12.sp, maxLines = 1, modifier = Modifier.widthIn(max = 150.dp))
                            IconButton(onClick = { if (tab.dirty) closeTarget = tab else session.close(tab) }, enabled = !saving, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Outlined.Close, "Close ${tab.path.substringAfterLast('/')}", Modifier.size(15.dp))
                            }
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = document::undo, enabled = document.canUndo && !saving) { Icon(Icons.AutoMirrored.Outlined.Undo, "Undo") }
                    IconButton(onClick = document::redo, enabled = document.canRedo && !saving) { Icon(Icons.AutoMirrored.Outlined.Redo, "Redo") }
                    IconButton(onClick = { searchOpen = !searchOpen }, enabled = !saving) { Icon(Icons.Outlined.Search, "Search and replace") }
                    TextButton(onClick = { document.replaceSelection("    ") }, enabled = !saving) { Text("Indent") }
                    TextButton(onClick = {
                        val before = document.original
                        val after = document.value.text
                        reviewing = true
                        scope.launch {
                            try { review = withContext(Dispatchers.Default) { localCodeChange(document.path, before, after) } }
                            finally { reviewing = false }
                        }
                    }, enabled = document.dirty && !saving && !reviewing) { Text("Review changes") }
                }
                if (searchOpen) Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(query, { if (it.length <= 1024) query = it; error = null }, label = { Text("Find") }, singleLine = true, modifier = Modifier.fillMaxWidth(), trailingIcon = {
                        IconButton(onClick = ::findNext, enabled = query.isNotEmpty()) { Icon(Icons.Outlined.ArrowDownward, "Find next") }
                    })
                    OutlinedTextField(replacement, { if (it.length <= 4096) replacement = it }, label = { Text("Replace with") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row {
                        TextButton(enabled = query.isNotEmpty() && !saving, onClick = {
                            val selected = document.value.selection
                            if (document.value.text.substring(selected.min, selected.max).equals(query, ignoreCase = true)) document.replaceSelection(replacement)
                            else findNext()
                        }) { Text("Replace") }
                        TextButton(enabled = query.isNotEmpty() && !saving, onClick = {
                            val text = document.value.text
                            var count = 0
                            var index = text.indexOf(query, ignoreCase = true)
                            while (index >= 0) {
                                count++
                                index = text.indexOf(query, index + query.length, ignoreCase = true)
                            }
                            val size = text.length.toLong() + count.toLong() * (replacement.length - query.length)
                            if (size <= 256_000) document.edit(TextFieldValue(text.replace(query, replacement, ignoreCase = true), TextRange(0)))
                            else error = "The replacement exceeds the editor limit."
                        }) { Text("Replace all") }
                    }
                }
                if (workbench.activeChat != null && document.dirty) Text("Save is available when the current Codex task finishes.", color = colors.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                error?.let { Text(it, color = colors.error, fontSize = 12.sp, modifier = Modifier.padding(12.dp)) }
                key(document.path) {
                    BasicTextField(
                        value = document.value,
                        onValueChange = document::edit,
                        modifier = Modifier.weight(1f).fillMaxWidth().focusRequester(focus).testTag("code-editor").padding(horizontal = 10.dp, vertical = 8.dp),
                        enabled = !saving,
                        textStyle = TextStyle(color = colors.onBackground, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp),
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None),
                        cursorBrush = SolidColor(colors.primary),
                        visualTransformation = transformation
                    )
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(language(document.path), color = colors.onSurfaceVariant, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    val cursor = document.value.selection.end.coerceIn(0, document.value.text.length)
                    val line = remember(document.value.text, cursor) { document.value.text.take(cursor).count { it == '\n' } + 1 }
                    Text("Line $line · UTF-8", color = colors.onSurfaceVariant, fontSize = 11.sp)
                    Text(if (document.dirty) "  • Unsaved" else "  • Saved", color = colors.onSurfaceVariant, fontSize = 11.sp)
                }
            }
        }
    }
    closeTarget?.let { tab ->
        AlertDialog(onDismissRequest = { closeTarget = null }, title = { Text("Discard unsaved changes?") }, text = { Text(tab.path) },
            confirmButton = { TextButton(onClick = { session.close(tab); closeTarget = null }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { closeTarget = null }) { Text("Keep editing") } })
    }
    review?.let { change -> DiffReviewDialog(listOf(change), "Unsaved changes", onDismiss = { review = null }) }
}
