package dev.pocketworkbench.data

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Persists results, never restarts a command from stored state. */
class TaskHistoryStore(project: File) {
    private val file = AtomicFile(File(project, "task-history.json"))

    fun read(): List<ProjectTask> {
        if (!atomicFileHasData(file)) return emptyList()
        return decodeTaskHistory(file.openRead().bufferedReader().use { it.readText() })
    }

    fun write(tasks: List<ProjectTask>) {
        val output = file.startWrite()
        try {
            output.write(encodeTaskHistory(tasks).toByteArray())
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }
}

fun encodeTaskHistory(tasks: List<ProjectTask>): String = JSONArray().apply {
    tasks.take(16).forEach { task ->
        put(JSONObject().put("id", task.id).put("title", task.plan.title)
            .put("directory", task.plan.workingDirectory).put("port", task.plan.serverPort)
            .put("status", task.status.name).put("output", task.output.takeLast(48_000))
            .put("exitCode", task.exitCode))
    }
}.toString()

fun decodeTaskHistory(text: String): List<ProjectTask> {
    val array = JSONArray(text)
    return (0 until minOf(array.length(), 16)).map { index ->
        val item = array.getJSONObject(index)
        val status = ProjectTaskStatus.valueOf(item.getString("status"))
        val active = status in setOf(ProjectTaskStatus.STARTING, ProjectTaskStatus.RUNNING, ProjectTaskStatus.STOPPING)
        ProjectTask(item.getString("id"), ProjectTaskPlan(item.getString("title"), emptyList(),
            serverPort = if (item.has("port") && !item.isNull("port")) item.getInt("port") else null,
            workingDirectory = item.optString("directory")),
            if (active) ProjectTaskStatus.STOPPED else status,
            item.optString("output") + if (active) "\n[Interrupted by app restart]" else "",
            if (item.has("exitCode") && !item.isNull("exitCode")) item.getInt("exitCode") else null)
    }
}
