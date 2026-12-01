package dev.pocketworkbench.data

import org.junit.Assert.*
import org.junit.Test

class ProjectTasksTest {
    @Test fun detectsAndOrdersValidNpmScripts() {
        val scripts = parseProjectScripts("""{"scripts":{"test":"vitest run","dev":"vite","build":"vite build","-bad":"ignored","invalid":5}}""")
        assertEquals(listOf("dev", "build", "test"), scripts.map { it.name })
    }

    @Test fun viteUsesLocalEntrypointAndLoopbackPort() {
        val plan = scriptTask(ProjectScript("dev", "vite"), 5173) { true }
        assertEquals(listOf("node", "node_modules/vite/bin/vite.js", "--host", "127.0.0.1", "--port", "5173", "--strictPort"), plan.arguments)
        assertEquals("127.0.0.1", plan.environment["HOST"])
        assertEquals("node", plan.requiredTool)
        assertTrue(plan.networkAccess)
    }

    @Test fun complexScriptPreservesNpmExecution() {
        val plan = scriptTask(ProjectScript("build", "tsc && vite build"), null) { true }
        assertEquals(listOf("npm", "run", "build"), plan.arguments)
        assertFalse(plan.networkAccess)
        assertNull(plan.serverPort)
    }

    @Test fun testScriptCanUseDirectJavaScriptEntrypoint() {
        val plan = scriptTask(ProjectScript("test", "vitest run"), null) { true }
        assertEquals(listOf("node", "node_modules/vitest/vitest.mjs", "run"), plan.arguments)
    }
}
