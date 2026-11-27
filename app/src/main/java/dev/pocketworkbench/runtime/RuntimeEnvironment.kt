package dev.pocketworkbench.runtime

import android.content.Context
import android.system.Os
import java.io.File

/** Executables stay in the APK's installed native-code directory, never in writable app storage. */
object RuntimeEnvironment {
    fun prepare(context: Context): File {
        val root = File(context.filesDir, "runtime").apply { mkdirs() }
        val native = File(context.applicationInfo.nativeLibraryDir)
        mapOf("libssl.so.3" to "libssl.so", "libcrypto.so.3" to "libcrypto.so", "libz.so.1" to "libz.so").forEach { (alias, library) ->
            val link = File(root, alias)
            if (!link.exists()) Os.symlink(File(native, library).absolutePath, link.absolutePath)
        }
        val certificates = File(root, "cert.pem")
        if (!certificates.exists()) context.assets.open("runtime/cert.pem").use { input -> certificates.outputStream().use { input.copyTo(it) } }
        return root
    }
}
