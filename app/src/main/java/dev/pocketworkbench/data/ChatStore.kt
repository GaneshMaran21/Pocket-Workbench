package dev.pocketworkbench.data

import android.util.AtomicFile
import java.io.File

class ChatStore(root: File) {
    private val file = AtomicFile(File(root, "conversations.json"))
    fun read(): SavedState = if (file.baseFile.exists()) StateCodec.decode(file.openRead().bufferedReader().use { it.readText() }) else SavedState()
    fun write(state: SavedState) {
        val stream = file.startWrite()
        try { stream.write(StateCodec.encode(state).toByteArray()); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
    }
}
