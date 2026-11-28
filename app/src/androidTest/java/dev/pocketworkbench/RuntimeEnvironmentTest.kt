package dev.pocketworkbench

import androidx.test.platform.app.InstrumentationRegistry
import android.system.Os
import dev.pocketworkbench.runtime.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.util.UUID

class RuntimeEnvironmentTest {
    @Test fun prepareRefreshesStaleSymlinksAndIsRepeatable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.filesDir, "runtime-test-${UUID.randomUUID()}").apply { mkdirs() }
        val link = File(root, "libssl.so.3")
        try {
            Os.symlink("/stale/native/library", link.absolutePath)
            RuntimeEnvironment.prepare(context, root)
            RuntimeEnvironment.prepare(context, root)
            assertEquals(
                File(context.applicationInfo.nativeLibraryDir, "libssl.so").absolutePath,
                Os.readlink(link.absolutePath)
            )
        } finally {
            root.listFiles()?.forEach { Os.remove(it.absolutePath) }
            root.delete()
        }
    }
}
