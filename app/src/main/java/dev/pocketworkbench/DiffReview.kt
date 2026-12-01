package dev.pocketworkbench

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.pocketworkbench.data.CodeChange
import dev.pocketworkbench.data.DiffKind
import dev.pocketworkbench.data.diffRows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DiffReviewDialog(
    changes: List<CodeChange>,
    title: String,
    onDismiss: () -> Unit,
    onOpenFile: ((String) -> Unit)? = null
) {
    if (changes.isEmpty()) return
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val change = changes[selected.coerceIn(changes.indices)]
    val rows by produceState<List<dev.pocketworkbench.data.DiffRow>?>(null, change) {
        value = null
        value = withContext(Dispatchers.Default) { diffRows(change) }
    }
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.red < 0.5f
    val green = if (dark) Color(0xff8ad6a4) else Color(0xff176b39)
    val red = if (dark) Color(0xfff3a6ad) else Color(0xffa32d3e)
    val addedBackground = if (dark) Color(0xff203b2b) else Color(0xffe8f6eb)
    val removedBackground = if (dark) Color(0xff40282b) else Color(0xfffcebed)
    val additions = remember(rows) { rows?.count { it.kind == DiffKind.ADDED } }
    val removals = remember(rows) { rows?.count { it.kind == DiffKind.REMOVED } }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close changes") }
                    Column(Modifier.weight(1f)) {
                        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (changes.size == 1) change.path else "${changes.size} files", color = colors.onSurfaceVariant, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (onOpenFile != null && change.workspacePath != null && change.kind != "delete") {
                        IconButton(onClick = { onOpenFile(change.workspacePath) }) { Icon(Icons.Outlined.Description, "Open changed file") }
                    }
                }
                HorizontalDivider()
                if (changes.size > 1) {
                    LazyRow(contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(changes.size) { index ->
                            val file = changes[index]
                            FilterChip(selected = selected == index, onClick = { selected = index }, label = {
                                Text(file.path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            })
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(change.path, modifier = Modifier.weight(1f), fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (additions != null) Text("+$additions", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = green)
                    if (removals != null) Text("  −$removals", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = red)
                }
                if (change.truncated) Text("Large change · showing the captured portion", color = colors.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
                HorizontalDivider()
                val currentRows = rows
                if (currentRows == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (currentRows.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("No textual diff available", color = colors.onSurfaceVariant, fontSize = 14.sp)
                } else key(selected) {
                    SelectionContainer(Modifier.weight(1f)) {
                        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
                            items(currentRows) { row ->
                                val background = when (row.kind) {
                                    DiffKind.ADDED -> addedBackground
                                    DiffKind.REMOVED -> removedBackground
                                    DiffKind.HEADER -> colors.surfaceVariant
                                    DiffKind.CONTEXT -> Color.Transparent
                                }
                                val marker = when (row.kind) { DiffKind.ADDED -> "+"; DiffKind.REMOVED -> "−"; else -> " " }
                                Row(Modifier.fillMaxWidth().background(background).padding(horizontal = 6.dp, vertical = 3.dp)) {
                                    if (row.kind != DiffKind.HEADER) {
                                        Text(row.oldLine?.toString().orEmpty(), color = colors.onSurfaceVariant, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(33.dp))
                                        Text(row.newLine?.toString().orEmpty(), color = colors.onSurfaceVariant, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(33.dp))
                                        Text(marker, color = if (row.kind == DiffKind.ADDED) green else if (row.kind == DiffKind.REMOVED) red else colors.onSurfaceVariant, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.width(16.dp))
                                    }
                                    Text(row.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp,
                                        color = if (row.kind == DiffKind.HEADER) colors.onSurfaceVariant else colors.onBackground,
                                        modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
                HorizontalDivider()
                Text("Review only · files are unchanged by this viewer", fontSize = 11.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(12.dp))
            }
        }
    }
}
