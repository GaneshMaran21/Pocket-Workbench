package dev.pocketworkbench.runtime

import android.content.Context
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

data class LocalToolStatus(val command: String, val packaged: Boolean = false, val version: String? = null, val error: String? = null,
    val packageName: String = command, val enabled: Boolean = false)

object DevelopmentToolCatalog {
    val defaultPackages = setOf("git", "python", "nodejs-lts")
    val catalog = linkedMapOf(
        "git" to "git", "python" to "python", "pip" to "python", "node" to "nodejs-lts", "npm" to "nodejs-lts",
        "rg" to "ripgrep", "jq" to "jq", "yq" to "yq", "curl" to "curl", "wget" to "wget",
        "find" to "findutils", "grep" to "grep", "sed" to "sed", "awk" to "gawk", "tree" to "tree",
        "tar" to "tar", "zip" to "zip", "unzip" to "unzip", "gzip" to "gzip", "file" to "file",
        "sqlite3" to "sqlite", "psql" to "postgresql", "make" to "make", "cmake" to "cmake",
        "ninja" to "ninja", "clang" to "clang", "go" to "golang", "rustc" to "rust",
        "cargo" to "rust", "java" to "openjdk-21", "bash" to "bash", "zsh" to "zsh", "ssh" to "openssh",
        "gh" to "gh", "uv" to "uv"
    )
    fun group(packageName: String): String = when (packageName) {
        "python-pip" -> "python"
        "npm" -> "nodejs-lts"
        else -> packageName
    }
    fun probe(command: String): List<String>? = when (command) {
        "go" -> listOf("go", "version")
        "java" -> listOf("java", "-version")
        "ssh" -> listOf("ssh", "-V")
        "zip", "unzip" -> listOf(command, "-v")
        else -> if (command in catalog && command !in setOf("awk", "yq")) listOf(command, "--version") else null
    }
    fun statuses(available: Map<String, String>, selected: Set<String>): List<LocalToolStatus> {
        val entries = (catalog + available).map { (command, packageName) ->
            val group = group(packageName)
            LocalToolStatus(command, command in available, packageName = group, enabled = group in selected)
        }
        val known = entries.map { it.packageName }.toSet()
        return entries + (selected - known).sorted().map { LocalToolStatus(it, packageName = it, enabled = true) }
    }
}

class PreparedToolchains internal constructor(
    private val root: File,
    private val commands: Map<String, File>,
    private val npmCli: String,
    private val npxCli: String,
    private val launcher: File,
    private val exposedCommands: Set<String>
) {
    fun environment(home: File, workspace: File, certificate: File, inheritedPath: String?): Map<String, String> {
        val project = home.parentFile ?: home
        val selection = MessageDigest.getInstance("SHA-256").digest(exposedCommands.sorted().joinToString("\n").toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)
        val commandDirectory = File(project, "tool-bin/${root.name}/$selection").apply { mkdirs() }
        exposedCommands.forEach { LocalToolchains.ensureLink(File(commandDirectory, it), launcher) }
        val dependencies = File(workspace, ".pocket-tools").apply { mkdirs() }
        val python = File(dependencies, "python").apply { mkdirs() }
        val npmCache = File(dependencies, "npm-cache").apply { mkdirs() }
        val npmGlobal = File(dependencies, "npm-global").apply { mkdirs() }
        val pipCache = File(dependencies, "pip-cache").apply { mkdirs() }
        val pyCache = File(dependencies, "pycache").apply { mkdirs() }
        return mapOf(
            "PATH" to "${commandDirectory.absolutePath}:${inheritedPath ?: "/system/bin:/system/xbin"}",
            "POCKET_TOOLCHAIN_ROOT" to root.absolutePath,
            "POCKET_GIT" to commands.getValue("git").absolutePath,
            "POCKET_PYTHON" to commands.getValue("python").absolutePath,
            "POCKET_NODE" to commands.getValue("node").absolutePath,
            "POCKET_NPM_CLI" to File(root, npmCli).absolutePath,
            "POCKET_NPX_CLI" to File(root, npxCli).absolutePath,
            "PYTHONUSERBASE" to python.absolutePath,
            "PYTHONPYCACHEPREFIX" to pyCache.absolutePath,
            "PIP_CACHE_DIR" to pipCache.absolutePath,
            "PIP_USER" to "1",
            "PIP_CERT" to certificate.absolutePath,
            "GIT_SSL_CAINFO" to certificate.absolutePath,
            "GIT_TERMINAL_PROMPT" to "0",
            "NODE_EXTRA_CA_CERTS" to certificate.absolutePath,
            "NODE_PATH" to File(npmGlobal, "lib/node_modules").absolutePath,
            "npm_config_cache" to npmCache.absolutePath,
            "npm_config_prefix" to npmGlobal.absolutePath,
            "npm_config_script_shell" to "/system/bin/sh",
            "npm_config_cafile" to certificate.absolutePath
        )
    }
}

/** The APK contains all executable code. Extraction only installs support data and native-code symlinks. */
object LocalToolchains {
    val commands = listOf("git", "python", "node", "npm", "pip")
    private val legacyCommands = mapOf("git" to "git", "python" to "python", "python3" to "python",
        "node" to "nodejs-lts", "npm" to "npm", "npx" to "npm", "pip" to "python-pip", "pip3" to "python-pip")
    private val commandName = Regex("[A-Za-z0-9][A-Za-z0-9._+\\-]*")
    private val nativeName = Regex("libpwtool_[a-z0-9_]+\\.so")

    private data class Bundle(val path: String, val bytes: ByteArray)

    private fun bundle(context: Context): Bundle? {
        for (abi in Build.SUPPORTED_ABIS) {
            val directory = "toolchains/$abi"
            try {
                val bytes = context.assets.open("$directory/manifest.json").use { it.readBytes() }
                return Bundle(directory, bytes)
            } catch (_: FileNotFoundException) {
                // Try the next ABI supplied by Android.
            }
        }
        return null
    }

    private fun packageMap(manifest: JSONObject): Map<String, String> {
        val mapping = manifest.optJSONObject("commandPackages") ?: return legacyCommands
        return mapping.keys().asSequence().associateWith { mapping.getString(it) }.also {
            require(it.keys.all(commandName::matches)) { "Invalid bundled command name." }
        }
    }

    fun available(context: Context): Map<String, String> = try {
        bundle(context)?.let { packageMap(JSONObject(it.bytes.toString(Charsets.UTF_8))) }.orEmpty()
    } catch (_: Exception) { emptyMap() }

    fun packaged(context: Context): Boolean = available(context).isNotEmpty()

    fun licenseNotices(context: Context): String {
        val bundle = bundle(context) ?: return ""
        return try {
            context.assets.open("${bundle.path}/licenses.txt").bufferedReader().use { it.readText() }
        } catch (_: FileNotFoundException) { "" }
    }

    fun prepare(context: Context, runtimeRoot: File, enabledPackages: Set<String> = DevelopmentToolCatalog.defaultPackages): PreparedToolchains? {
        val bundle = bundle(context) ?: return null
        val manifest = JSONObject(bundle.bytes.toString(Charsets.UTF_8))
        require(manifest.getInt("version") in 1..2) { "Unsupported development tool bundle." }
        require(manifest.getString("abi") == bundle.path.substringAfterLast('/')) { "Development tool ABI mismatch." }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        fun native(name: String): File {
            require(nativeName.matches(name)) { "Invalid bundled native tool name." }
            return File(nativeDir, name).also { require(it.isFile) { "A bundled native tool is missing." } }
        }

        val launcher = native(manifest.getString("launcher"))
        val commandJson = manifest.getJSONObject("commands")
        val commandFiles = commandJson.keys().asSequence().associateWith { native(commandJson.getString(it)) }
        require(listOf("git", "python", "node").all(commandFiles::containsKey))
        val commandPackages = packageMap(manifest)
        val links = manifest.getJSONArray("links")
        // Validate every referenced native file before extracting potentially large support data.
        for (index in 0 until links.length()) {
            val link = links.getJSONObject(index)
            if (link.has("native")) native(link.getString("native"))
        }
        val version = sha256(bundle.bytes).take(24)
        val parent = File(runtimeRoot, "toolchains").apply { mkdirs() }
        val root = File(parent, version)
        val marker = File(root, ".complete")
        if (!marker.isFile) {
            val staging = File(parent, ".prepare-${UUID.randomUUID()}")
            check(staging.mkdir()) { "Could not prepare development tools." }
            try {
                extract(context, bundle.path, staging, manifest.getString("dataSha256"))
                File(staging, ".complete").writeText(version)
                check(staging.renameTo(root)) { "Could not activate development tools." }
            } finally {
                if (staging.exists()) staging.deleteRecursively()
            }
        }
        for (index in 0 until links.length()) {
            val link = links.getJSONObject(index)
            val path = safePath(root, link.getString("path"))
            val target = if (link.has("native")) native(link.getString("native")) else safePath(root, link.getString("data"))
            require(target.isFile) { "A development tool support file is missing." }
            ensureLink(path, target)
        }
        commandFiles.forEach { (command, executable) ->
            require(commandName.matches(command)) { "Invalid bundled executable name." }
            ensureLink(safePath(root, "exec/$command"), executable)
        }
        commandPackages.keys.forEach { ensureLink(safePath(root, "bin/$it"), launcher) }
        val npmCli = manifest.getString("npmCli")
        val npxCli = manifest.getString("npxCli")
        require(safePath(root, npmCli).isFile && safePath(root, npxCli).isFile) { "The npm support files are missing." }
        val exposed = commandPackages.filterValues { DevelopmentToolCatalog.group(it) in enabledPackages }.keys
        return PreparedToolchains(root, commandFiles, npmCli, npxCli, launcher, exposed)
    }

    private fun extract(context: Context, directory: String, root: File, expectedHash: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        context.assets.open("$directory/files.zip").use { input ->
            java.security.DigestInputStream(input, digest).use { verified ->
                ZipInputStream(verified).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val target = safePath(root, entry.name)
                        if (entry.isDirectory) check(target.isDirectory || target.mkdirs()) { "Could not create tool support folder." }
                        else {
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) { "Could not create tool support folder." }
                            check(target.createNewFile()) { "Duplicate development tool support file." }
                            target.outputStream().use { zip.copyTo(it) }
                        }
                        zip.closeEntry()
                    }
                    // Consume any ZIP central-directory bytes not yet read by ZipInputStream.
                    val buffer = ByteArray(16 * 1024)
                    while (verified.read(buffer) >= 0) { }
                }
            }
        }
        require(hex(digest.digest()) == expectedHash) { "Development tool support data checksum mismatch." }
    }

    private fun safePath(root: File, relative: String): File {
        require(relative.isNotBlank() && !File(relative).isAbsolute &&
            relative.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid development tool support path." }
        val path = File(root, relative)
        // Do not resolve the final component: on upgrades a native-code symlink may point to the old APK.
        require(path.parentFile!!.canonicalPath == root.canonicalPath ||
            path.parentFile!!.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Development tool support path escapes its directory." }
        return path
    }

    internal fun ensureLink(path: File, target: File) {
        check(path.parentFile!!.isDirectory || path.parentFile!!.mkdirs()) { "Could not prepare tool link folder." }
        val current = try { Os.readlink(path.absolutePath) }
        catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT) null else throw error
        }
        if (current == target.absolutePath) return
        if (current != null) Os.remove(path.absolutePath)
        Os.symlink(target.absolutePath, path.absolutePath)
    }

    private fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
