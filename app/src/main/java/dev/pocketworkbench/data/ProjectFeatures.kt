package dev.pocketworkbench.data

import org.json.JSONArray
import org.json.JSONObject

data class ProjectSkill(val name: String, val description: String, val path: String, val enabled: Boolean)
data class ProjectMcpServer(val name: String, val tools: List<String>, val authStatus: String)
data class ProjectFeatureState(val skills: List<ProjectSkill> = emptyList(), val servers: List<ProjectMcpServer> = emptyList(), val configuredServers: List<String> = emptyList(), val errors: List<String> = emptyList())

fun decodeSkills(result: JSONObject): List<ProjectSkill> {
    val data = result.optJSONArray("data") ?: return emptyList()
    return (0 until data.length()).flatMap { index ->
        val items = data.optJSONObject(index)?.optJSONArray("skills") ?: JSONArray()
        (0 until items.length()).mapNotNull { offset ->
            val item = items.optJSONObject(offset) ?: return@mapNotNull null
            val name = item.optionalString("name") ?: return@mapNotNull null
            val path = item.optionalString("path") ?: return@mapNotNull null
            ProjectSkill(name, item.optString("description"), path, item.optBoolean("enabled", true))
        }
    }.distinctBy { it.path }
}

fun decodeMcpServers(result: JSONObject): List<ProjectMcpServer> {
    val data = result.optJSONArray("data") ?: return emptyList()
    return (0 until data.length()).mapNotNull { index ->
        val item = data.optJSONObject(index) ?: return@mapNotNull null
        val name = item.optionalString("name") ?: return@mapNotNull null
        val tools = item.optJSONObject("tools")?.keys()?.asSequence()?.sorted()?.toList().orEmpty()
        ProjectMcpServer(name, tools, item.optString("authStatus"))
    }
}

fun skillMarkdown(name: String, description: String, instructions: String): String {
    require(name.matches(Regex("[a-z0-9][a-z0-9-]{0,63}"))) { "Use a lowercase skill name with letters, digits and hyphens." }
    require(description.isNotBlank() && description.length <= 300 && description.none(Char::isISOControl)) { "Enter a short description on one line." }
    require(instructions.isNotBlank() && instructions.length <= 64_000) { "Enter skill instructions." }
    // JSON strings are also valid YAML double-quoted scalars.
    return "---\nname: $name\ndescription: ${JSONObject.quote(description)}\n---\n\n${instructions.trim()}\n"
}

data class AgentQuestion(val id: String, val header: String, val text: String, val options: List<Pair<String, String>>, val secret: Boolean = false)
data class AgentQuestionRequest(val id: Any, val questions: List<AgentQuestion>)

fun decodeAgentQuestions(id: Any, params: JSONObject): AgentQuestionRequest? {
    val questions = params.optJSONArray("questions") ?: return null
    if (questions.length() !in 1..3) return null
    val result = (0 until questions.length()).map { index ->
        val question = questions.optJSONObject(index) ?: return null
        val key = question.optionalString("id") ?: return null
        val options = question.optJSONArray("options") ?: JSONArray()
        AgentQuestion(key, question.optString("header"), question.optString("question"),
            (0 until options.length()).mapNotNull { offset ->
                val item = options.optJSONObject(offset) ?: return@mapNotNull null
                val label = item.optionalString("label") ?: return@mapNotNull null
                label to item.optString("description")
            }, question.optBoolean("isSecret"))
    }
    return AgentQuestionRequest(id, result)
}
