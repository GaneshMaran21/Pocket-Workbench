package dev.pocketworkbench.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class Message(val id: String = UUID.randomUUID().toString(), val role: String, val text: String)
data class Chat(val id: String = UUID.randomUUID().toString(), val title: String = "New conversation", val messages: List<Message> = emptyList(), val threadId: String? = null)
data class SavedState(val chats: List<Chat> = emptyList(), val selected: String? = null)

fun Chat.matchesSearch(query: String): Boolean {
    val term = query.trim()
    return term.isEmpty() || title.contains(term, ignoreCase = true) ||
        messages.any { it.text.contains(term, ignoreCase = true) }
}

fun SavedState.renamedChat(chatId: String, title: String): SavedState {
    val cleanTitle = title.trim()
    require(cleanTitle.isNotEmpty()) { "Conversation title cannot be empty." }
    require(cleanTitle.length <= 80) { "Conversation titles can be at most 80 characters." }
    require(chats.any { it.id == chatId }) { "Conversation no longer exists." }
    return copy(chats = chats.map { if (it.id == chatId) it.copy(title = cleanTitle) else it })
}

object StateCodec {
    fun encode(state: SavedState): String = JSONObject().apply {
        put("version", 1); put("selected", state.selected)
        put("chats", JSONArray().apply { state.chats.forEach { chat -> put(JSONObject().apply {
            put("id", chat.id); put("title", chat.title); put("threadId", chat.threadId)
            put("messages", JSONArray().apply { chat.messages.forEach { message -> put(JSONObject().apply {
                put("id", message.id); put("role", message.role); put("text", message.text)
            }) } })
        }) } })
    }.toString()
    fun decode(text: String): SavedState {
        val root = JSONObject(text)
        require(root.getInt("version") == 1) { "Unsupported conversation format" }
        val chats = root.getJSONArray("chats")
        return SavedState(List(chats.length()) { i ->
            val chat = chats.getJSONObject(i); val messages = chat.getJSONArray("messages")
            Chat(chat.getString("id"), chat.getString("title"), List(messages.length()) { j ->
                val message = messages.getJSONObject(j)
                Message(message.getString("id"), message.getString("role"), message.getString("text"))
            }, chat.optString("threadId").takeIf { it.isNotBlank() && it != "null" })
        }, root.optString("selected").takeIf { it.isNotBlank() && it != "null" })
    }
}
