package dev.pocketworkbench.data

import android.util.AtomicFile
import dev.pocketworkbench.runtime.DevelopmentToolCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

data class Project(val id: String, val name: String)
data class ProjectCatalog(val projects: List<Project>, val selectedProjectId: String)
data class ProjectSnapshot(
    val catalog: ProjectCatalog,
    val project: Project,
    val saved: SavedState,
    val modelPreference: ModelPreference,
    val files: List<String>,
    val toolPackages: Set<String> = DevelopmentToolCatalog.defaultPackages
)

object ProjectCatalogCodec {
    fun encode(catalog: ProjectCatalog): String = JSONObject().apply {
        put("version", 1)
        put("selectedProjectId", catalog.selectedProjectId)
        put("projects", JSONArray().apply {
            catalog.projects.forEach { project ->
                put(JSONObject().put("id", project.id).put("name", project.name))
            }
        })
    }.toString()

    fun decode(value: String): ProjectCatalog {
        val root = JSONObject(value)
        require(root.getInt("version") == 1) { "Unsupported project catalog format." }
        val projectsJson = root.getJSONArray("projects")
        val projects = List(projectsJson.length()) { index ->
            val item = projectsJson.getJSONObject(index)
            Project(item.getString("id"), item.getString("name"))
        }
        val catalog = ProjectCatalog(projects, root.getString("selectedProjectId"))
        validate(catalog)
        return catalog
    }

    internal fun validate(catalog: ProjectCatalog) {
        require(catalog.projects.isNotEmpty()) { "Project catalog cannot be empty." }
        require(catalog.projects.map { it.id }.distinct().size == catalog.projects.size) { "Project IDs must be unique." }
        require(catalog.projects.all { isValidProjectId(it.id) && it.name.isNotBlank() && it.name.length <= 60 }) {
            "Project catalog contains an invalid project."
        }
        require(catalog.projects.any { it.id == catalog.selectedProjectId }) { "Selected project is missing." }
    }
}

class ProjectStorage(val root: File, private val legacyRoot: File) {
    private val projectsDirectory = File(root, "projects")
    private val catalogFile = AtomicFile(File(root, "projects.json"))

    @Synchronized
    fun initialize(): ProjectSnapshot {
        if (!root.exists() && !root.mkdirs()) throw IOException("Could not create the private app folder.")
        if (atomicFileHasData(catalogFile)) {
            val catalog = readCatalog()
            val project = catalog.projects.first { it.id == catalog.selectedProjectId }
            prepareProjectFolders(project.id)
            return snapshot(catalog, project)
        }

        val project = Project("default", "My Project")
        prepareProjectFolders(project.id)
        migrateLegacyData(project.id)
        val catalog = ProjectCatalog(listOf(project), project.id)
        writeCatalog(catalog)
        return snapshot(catalog, project)
    }

    @Synchronized
    fun createProject(name: String): ProjectSnapshot {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "Project name cannot be empty." }
        require(cleanName.length <= 60) { "Project names can be at most 60 characters." }
        require(cleanName.none { it.isISOControl() }) { "Project names cannot contain control characters." }
        val current = readCatalog()
        val project = Project(UUID.randomUUID().toString(), cleanName)
        prepareProjectFolders(project.id)
        val updated = ProjectCatalog(current.projects + project, project.id)
        writeCatalog(updated)
        return snapshot(updated, project)
    }

    @Synchronized
    fun selectProject(id: String): ProjectSnapshot {
        require(isValidProjectId(id)) { "Invalid project." }
        val current = readCatalog()
        val project = current.projects.firstOrNull { it.id == id } ?: error("Project no longer exists.")
        prepareProjectFolders(project.id)
        val saved = chatStore(project.id).read()
        val updated = current.copy(selectedProjectId = id)
        if (updated != current) writeCatalog(updated)
        return ProjectSnapshot(updated, project, saved, projectPreferences(project.id).read(), listProjectFiles(project.id), readToolPackages(project.id))
    }

    fun projectDirectory(id: String): File {
        require(isValidProjectId(id)) { "Invalid project." }
        return File(projectsDirectory, id)
    }

    fun workspace(id: String): File = File(projectDirectory(id), "workspace")
    fun assets(id: String): File = File(projectDirectory(id), "assets")
    fun codexHome(id: String): File = File(projectDirectory(id), "codex-home")
    fun chatStore(id: String): ChatStore = ChatStore(projectDirectory(id))
    fun projectPreferences(id: String): ProjectPreferencesStore = ProjectPreferencesStore(projectDirectory(id))
    @Synchronized
    fun writeModelPreference(id: String, preference: ModelPreference) = projectPreferences(id).write(preference)
    @Synchronized
    fun writeChats(id: String, saved: SavedState) = chatStore(id).write(saved)

    @Synchronized
    fun readToolPackages(id: String): Set<String> {
        val file = AtomicFile(File(projectDirectory(id), "tools.json"))
        if (!atomicFileHasData(file)) return DevelopmentToolCatalog.defaultPackages
        val json = JSONObject(file.openRead().bufferedReader().use { it.readText() })
        require(json.getInt("version") == 1) { "Unsupported project tools format." }
        val packages = json.getJSONArray("packages")
        return (0 until packages.length()).map { packages.getString(it) }.toSet()
    }

    @Synchronized
    fun writeToolPackages(id: String, packages: Set<String>) {
        require(packages.size <= 500 && packages.all { it.matches(Regex("[a-z0-9][a-z0-9+.-]{0,79}")) }) { "Invalid development package name." }
        val file = AtomicFile(File(projectDirectory(id), "tools.json"))
        val stream = file.startWrite()
        try {
            stream.write(JSONObject().put("version", 1).put("packages", JSONArray(packages.sorted())).toString().toByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
    val runtimeDirectory: File get() = File(root, "runtime")
    val settingsFile: File get() = File(root, "settings.json")

    private fun readCatalog(): ProjectCatalog =
        ProjectCatalogCodec.decode(catalogFile.openRead().bufferedReader().use { it.readText() })

    private fun writeCatalog(catalog: ProjectCatalog) {
        ProjectCatalogCodec.validate(catalog)
        val stream = catalogFile.startWrite()
        try {
            stream.write(ProjectCatalogCodec.encode(catalog).toByteArray(Charsets.UTF_8))
            catalogFile.finishWrite(stream)
        } catch (error: Exception) {
            catalogFile.failWrite(stream)
            throw error
        }
    }

    private fun prepareProjectFolders(id: String) {
        listOf(projectDirectory(id), workspace(id), assets(id), codexHome(id)).forEach { directory ->
            if (!directory.exists() && !directory.mkdirs()) throw IOException("Could not create project storage.")
            if (!directory.isDirectory) throw IOException("A project storage path is not a directory.")
        }
    }

    private fun snapshot(catalog: ProjectCatalog, project: Project): ProjectSnapshot =
        ProjectSnapshot(catalog, project, chatStore(project.id).read(), projectPreferences(project.id).read(), listProjectFiles(project.id), readToolPackages(project.id))

    private fun listProjectFiles(id: String): List<String> =
        workspace(id).listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()

    private fun migrateLegacyData(projectId: String) {
        val oldChatStore = ChatStore(legacyRoot)
        if (oldChatStore.hasSavedData()) {
            chatStore(projectId).write(oldChatStore.read())
        }
        copyLegacyDirectory(File(legacyRoot, "workspace"), workspace(projectId))
        copyLegacyDirectory(File(legacyRoot, "codex-home"), codexHome(projectId))
    }

    private fun copyLegacyDirectory(source: File, destination: File) {
        if (!source.exists()) return
        if (!source.isDirectory) throw IOException("Legacy project data is not a directory: ${source.name}")
        if (Files.isSymbolicLink(source.toPath())) throw IOException("A legacy project folder is a symbolic link; migration stopped to preserve it safely.")
        val sourceCanonical = source.canonicalFile
        val destinationCanonical = destination.canonicalFile
        val legacyCanonical = legacyRoot.canonicalFile
        if (sourceCanonical == legacyCanonical || !sourceCanonical.path.startsWith(legacyCanonical.path + File.separator)) {
            throw IOException("A legacy project folder points outside app storage.")
        }
        val children = source.listFiles() ?: throw IOException("Could not read legacy project folder: ${source.name}")
        children.forEach { child ->
            if (Files.isSymbolicLink(child.toPath())) {
                throw IOException("A legacy project file is a symbolic link; migration stopped to preserve it safely.")
            }
            val childCanonical = child.canonicalFile
            if (childCanonical != sourceCanonical && !childCanonical.path.startsWith(sourceCanonical.path + File.separator)) {
                throw IOException("A legacy project file points outside its private folder.")
            }
            val target = File(destinationCanonical, child.name)
            if (child.isDirectory) {
                if (!target.exists() && !target.mkdirs()) throw IOException("Could not migrate project folder.")
                copyLegacyDirectory(child, target)
            } else if (child.isFile) {
                if (!child.copyTo(target, overwrite = true).isFile) throw IOException("Could not migrate project file.")
            } else {
                throw IOException("Unsupported legacy project file: ${child.name}")
            }
        }
    }
}

class AppSettingsStore(root: File) {
    private val root = root
    private val file = AtomicFile(File(root, "settings.json"))

    fun readTheme(): String? {
        if (!atomicFileHasData(file)) return null
        val theme = JSONObject(file.openRead().bufferedReader().use { it.readText() }).getString("theme")
        require(theme in setOf("System", "Light", "Dark")) { "Saved appearance setting is invalid." }
        return theme
    }

    fun writeTheme(theme: String) {
        require(theme in setOf("System", "Light", "Dark")) { "Invalid appearance setting." }
        if (!root.exists() && !root.mkdirs()) throw IOException("Could not create the private app folder.")
        val stream = file.startWrite()
        try {
            stream.write(JSONObject().put("theme", theme).toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}

class ProjectPreferencesStore(projectRoot: File) {
    private val file = AtomicFile(File(projectRoot, "settings.json"))

    fun read(): ModelPreference {
        if (!atomicFileHasData(file)) return ModelPreference()
        val settings = JSONObject(file.openRead().bufferedReader().use { it.readText() })
        require(settings.getInt("version") == 1) { "Unsupported project settings format." }
        return ModelPreference(
            settings.optionalString("modelId"),
            settings.optionalString("effortId")
        )
    }

    fun write(preference: ModelPreference) {
        val root = file.baseFile.parentFile!!
        if (!root.exists() && !root.mkdirs()) throw IOException("Could not create project settings.")
        val settings = JSONObject().put("version", 1)
            .put("modelId", preference.modelId)
            .put("effortId", preference.effortId)
        val stream = file.startWrite()
        try {
            stream.write(settings.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}

private fun isValidProjectId(id: String): Boolean = id.matches(Regex("[A-Za-z0-9-]{1,80}"))
