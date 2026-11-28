package dev.pocketworkbench.runtime

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File

/** Executables stay in the APK's installed native-code directory, never in writable app storage. */
object RuntimeEnvironment {
    fun prepare(context: Context, root: File = File(context.filesDir, "runtime")): File {
        if (!root.exists() && !root.mkdirs()) throw IllegalStateException("Could not prepare private runtime support files.")
        val native = File(context.applicationInfo.nativeLibraryDir)
        mapOf("libssl.so.3" to "libssl.so", "libcrypto.so.3" to "libcrypto.so", "libz.so.1" to "libz.so").forEach { (alias, library) ->
            val link = File(root, alias)
            ensureSymlink(link, File(native, library))
        }
        val certificates = File(root, "cert.pem")
        if (!certificates.exists()) context.assets.open("runtime/cert.pem").use { input -> certificates.outputStream().use { input.copyTo(it) } }
        return root
    }

    private fun ensureSymlink(link: File, target: File) {
        val existing = try {
            Os.readlink(link.absolutePath)
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT) null
            else if (error.errno == OsConstants.EINVAL) {
                throw IllegalStateException("Runtime support path is not a symlink: ${link.absolutePath}", error)
            } else throw error
        }
        if (existing == target.absolutePath) return
        if (existing != null) Os.remove(link.absolutePath)
        Os.symlink(target.absolutePath, link.absolutePath)
    }
}
