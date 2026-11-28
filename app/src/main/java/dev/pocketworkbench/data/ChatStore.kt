package dev.pocketworkbench.data

import android.util.AtomicFile
import java.io.File

internal fun atomicFileHasData(file: AtomicFile): Boolean =
    file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

class ChatStore(root: File) {
    private val file = AtomicFile(File(root, "conversations.json"))
    fun hasSavedData(): Boolean = atomicFileHasData(file)
    fun read(): SavedState = if (atomicFileHasData(file)) {
        StateCodec.decode(file.openRead().bufferedReader().use { it.readText() })
    } else SavedState()
    fun write(state: SavedState) {
        val stream = file.startWrite()
        try { stream.write(StateCodec.encode(state).toByteArray()); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
    }
}
