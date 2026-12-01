package dev.pocketworkbench.data

import org.json.JSONObject

data class ProjectScript(val name: String, val command: String)
data class StaticSite(val folder: String, val title: String)
data class ProjectRunInfo(
    val scripts: List<ProjectScript> = emptyList(),
    val staticSites: List<StaticSite> = emptyList(),
    val files: List<String> = emptyList(),
    val folders: List<String> = emptyList()
)

data class ProjectTaskPlan(
    val title: String,
    val arguments: List<String>,
    val requiredTool: String? = null,
    val serverPort: Int? = null,
    val environment: Map<String, String> = emptyMap(),
    val networkAccess: Boolean = false,
    val workingDirectory: String = ""
)

enum class ProjectTaskStatus { STARTING, RUNNING, STOPPING, SUCCEEDED, FAILED, STOPPED }

data class ProjectTask(
    val id: String,
    val plan: ProjectTaskPlan,
    val status: ProjectTaskStatus = ProjectTaskStatus.STARTING,
    val output: String = "",
    val exitCode: Int? = null,
    val previewReady: Boolean = false
) {
    val active: Boolean get() = status in setOf(ProjectTaskStatus.STARTING, ProjectTaskStatus.RUNNING, ProjectTaskStatus.STOPPING)
}

fun parseProjectScripts(packageJson: String): List<ProjectScript> {
    val scripts = JSONObject(packageJson).optJSONObject("scripts") ?: return emptyList()
    return scripts.keys().asSequence().filter { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9:._-]{0,79}")) }
        .mapNotNull { name -> (scripts.opt(name) as? String)?.takeIf { it.isNotBlank() }?.let { ProjectScript(name, it) } }
        .sortedWith(compareBy<ProjectScript> { listOf("dev", "start", "build", "test", "preview", "lint").indexOf(it.name).let { value -> if (value < 0) 99 else value } }.thenBy { it.name })
        .toList()
}

fun isServerScript(name: String) = name in setOf("dev", "start", "serve", "preview")

/** Direct JS entrypoints avoid relying on writable node_modules/.bin executables on Android. */
fun scriptTask(script: ProjectScript, port: Int?, cliExists: (String) -> Boolean): ProjectTaskPlan {
    require(port == null || port in 1024..65535)
    val simple = script.command.trim().split(Regex("\\s+"))
    val simpleArguments = simple.all { it.matches(Regex("[A-Za-z0-9_./:=+,-]+")) }
    val cli = when (simple.firstOrNull()) {
        "vite" -> "node_modules/vite/bin/vite.js"
        "next" -> "node_modules/next/dist/bin/next"
        "react-scripts" -> "node_modules/react-scripts/bin/react-scripts.js"
        "vitest" -> "node_modules/vitest/vitest.mjs"
        "jest" -> "node_modules/jest/bin/jest.js"
        "tsc" -> "node_modules/typescript/bin/tsc"
        else -> null
    }
    val direct = cli != null && simpleArguments && cliExists(cli)
    val arguments = if (direct) listOf("node", cli!!) + simple.drop(1) else listOf("npm", "run", script.name)
    val env = if (port != null) mapOf("HOST" to "127.0.0.1", "PORT" to port.toString(), "BROWSER" to "none") else emptyMap()
    val serverArguments = if (port != null && simpleArguments) {
        val flags = when (simple.firstOrNull()) {
            "vite" -> listOf("--host", "127.0.0.1", "--port", port.toString(), "--strictPort")
            "next" -> listOf("--hostname", "127.0.0.1", "--port", port.toString())
            else -> emptyList()
        }
        if (flags.isEmpty()) arguments else arguments + (if (direct) emptyList() else listOf("--")) + flags
    } else arguments
    return ProjectTaskPlan(script.name, serverArguments, if (direct) "node" else "npm", port, env, networkAccess = port != null)
}
