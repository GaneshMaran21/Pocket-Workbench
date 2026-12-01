package dev.pocketworkbench.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class Attachment(val name: String, val path: String, val mimeType: String, val size: Long) {
    val image: Boolean get() = mimeType in setOf("image/png", "image/jpeg", "image/webp")
}

data class Message(val id: String = UUID.randomUUID().toString(), val role: String, val text: String, val activityTitle: String? = null, val activityStatus: String? = null, val attachments: List<Attachment> = emptyList(), val changes: List<CodeChange> = emptyList())
data class Chat(val id: String = UUID.randomUUID().toString(), val title: String = "New conversation", val messages: List<Message> = emptyList(), val threadId: String? = null)
data class SavedState(val chats: List<Chat> = emptyList(), val selected: String? = null, val activeChat: String? = null, val activeTurn: String? = null)

fun SavedState.recoverInterrupted(): SavedState {
    val recovered = chats.map { chat ->
        val pending = chat.messages.any { it.activityStatus in setOf("Working", "In progress") }
        if (chat.id != activeChat && !pending) chat else chat.copy(messages = chat.messages.map {
            if (it.activityStatus in setOf("Working", "In progress")) it.copy(activityStatus = "Interrupted") else it
        } + Message(role = "activity", text = "Previous task was interrupted. Review the workspace before continuing.", activityTitle = "Previous session", activityStatus = "Interrupted"))
    }
    return copy(chats = recovered, activeChat = null, activeTurn = null)
}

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
        put("version", 1); put("selected", state.selected); put("activeChat", state.activeChat); put("activeTurn", state.activeTurn)
        put("chats", JSONArray().apply { state.chats.forEach { chat -> put(JSONObject().apply {
            put("id", chat.id); put("title", chat.title); put("threadId", chat.threadId)
            put("messages", JSONArray().apply { chat.messages.forEach { message -> put(JSONObject().apply {
                put("id", message.id); put("role", message.role); put("text", message.text)
                put("activityTitle", message.activityTitle); put("activityStatus", message.activityStatus)
                if (message.attachments.isNotEmpty()) put("attachments", encodeAttachments(message.attachments))
                if (message.changes.isNotEmpty()) put("changes", encodeCodeChanges(message.changes))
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
                Message(message.getString("id"), message.getString("role"), message.getString("text"),
                    message.optString("activityTitle").takeIf { it.isNotBlank() && it != "null" },
                    message.optString("activityStatus").takeIf { it.isNotBlank() && it != "null" },
                    decodeAttachments(message.optJSONArray("attachments")), decodeCodeChanges(message.optJSONArray("changes")))
            }, chat.optString("threadId").takeIf { it.isNotBlank() && it != "null" })
        }, root.optionalString("selected"), root.optionalString("activeChat"), root.optionalString("activeTurn"))
    }
}

fun encodeAttachments(attachments: List<Attachment>): JSONArray = JSONArray().apply {
    attachments.forEach {
        put(JSONObject().put("name", it.name).put("path", it.path).put("mimeType", it.mimeType).put("size", it.size))
    }
}

fun decodeAttachments(items: JSONArray?): List<Attachment> =
    if (items == null) emptyList() else List(items.length()) { index ->
        val item = items.getJSONObject(index)
        Attachment(item.getString("name"), item.getString("path"), item.getString("mimeType"), item.getLong("size"))
    }
