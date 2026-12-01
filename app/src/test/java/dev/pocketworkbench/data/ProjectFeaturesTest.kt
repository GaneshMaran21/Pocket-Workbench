package dev.pocketworkbench.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProjectFeaturesTest {
    @Test fun skillFileHasValidFrontmatter() {
        val content = skillMarkdown("review-docs", "Check \"docs\"", "Check documentation.")
        assertTrue(content.startsWith("---\nname: review-docs\ndescription: \"Check \\\"docs\\\"\"\n---"))
        assertTrue(content.endsWith("Check documentation.\n"))
    }

    @Test fun parsesRuntimeSkills() {
        val response = JSONObject("""{"data":[{"skills":[{"name":"docs","description":"Review docs","path":"/project/.agents/skills/docs/SKILL.md","enabled":false}]}]}""")
        assertEquals(listOf(ProjectSkill("docs", "Review docs", "/project/.agents/skills/docs/SKILL.md", false)), decodeSkills(response))
    }

    @Test fun parsesAgentQuestions() {
        val request = decodeAgentQuestions(9, JSONObject("""{"questions":[{"id":"framework","header":"Framework","question":"Which framework?","options":[{"label":"React","description":"Frontend"}]}]}"""))
        assertEquals(9, request?.id)
        assertEquals("React" to "Frontend", request?.questions?.single()?.options?.single())
    }
}
