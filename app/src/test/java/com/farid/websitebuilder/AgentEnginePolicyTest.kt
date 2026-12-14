package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pass-2 chat-engine fixes: mode toolsets, confirmation policy,
 * secret redaction, canonical loop signatures, argument validation.
 * Token fixtures are fake and built by concatenation.
 */
class AgentEnginePolicyTest {

    private fun args(json: String) = Json.parse(json).asObject()!!

    @Test
    fun searchModeHasNoFileOrGitHubTools() {
        val names = ToolDefs.allowedNames(
            AgentMode.SEARCH,
            includeBrowser = true,
            includeDelegate = true,
            includeWebSearch = true,
            includeGitHub = true,
            includeAskQuestion = true,
        )
        assertTrue(ToolDefs.WEB_SEARCH in names)
        assertTrue(ToolDefs.BROWSE_READ_TEXT in names)
        assertFalse(ToolDefs.DELETE_FILE in names)
        assertFalse(ToolDefs.WRITE_FILE in names)
        assertFalse(ToolDefs.BROWSE_CLICK in names)
        assertFalse(ToolDefs.DELEGATE_SLICES in names)
        assertTrue(names.none { it.startsWith("github_") })
    }

    @Test
    fun generalAndImageModesAreReadOnly() {
        for (mode in listOf(AgentMode.GENERAL, AgentMode.IMAGE)) {
            val names = ToolDefs.allowedNames(
                mode,
                includeBrowser = true,
                includeDelegate = true,
                includeWebSearch = true,
                includeGitHub = true,
                includeAskQuestion = true,
            )
            assertTrue(ToolDefs.READ_FILE in names)
            assertTrue(ToolDefs.GITHUB_READ_FILE in names)
            assertFalse(ToolDefs.WRITE_FILE in names)
            assertFalse(ToolDefs.EDIT_FILE in names)
            assertFalse(ToolDefs.DELETE_FILE in names)
            assertFalse(ToolDefs.GITHUB_WRITE_FILE in names)
            assertFalse(ToolDefs.GITHUB_CREATE_ISSUE in names)
            assertFalse(ToolDefs.BROWSE_TYPE in names)
            assertFalse(ToolDefs.DELEGATE_SLICES in names)
        }
    }

    @Test
    fun coderModeGetsEverythingWiredAndNothingUnwired() {
        val full = ToolDefs.allowedNames(
            AgentMode.CODER,
            includeBrowser = true,
            includeDelegate = true,
            includeWebSearch = true,
            includeGitHub = true,
            includeAskQuestion = true,
        )
        assertEquals(ToolDefs.ALL_TOOL_NAMES, full)
        val bare = ToolDefs.allowedNames(
            AgentMode.CODER,
            includeBrowser = false,
            includeDelegate = false,
            includeWebSearch = false,
            includeGitHub = false,
            includeAskQuestion = false,
        )
        assertFalse(ToolDefs.WEB_SEARCH in bare)
        assertFalse(ToolDefs.ASK_QUESTION in bare)
        assertTrue(bare.none { it.startsWith("github_") })
        assertTrue(ToolDefs.DELETE_FILE in bare)
    }

    @Test
    fun confirmationPolicyCoversDestructiveOnly() {
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELETE_FILE, args("""{"path":"a.txt"}"""),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.WRITE_FILE, args("""{"path":"a.txt","content":"x"}"""),
                writeTargetExists = true,
            ),
        )
        // Creating a new file is normal coder flow: no confirmation.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WRITE_FILE, args("""{"path":"a.txt","content":"x"}"""),
                writeTargetExists = false,
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_CLICK, args("""{"ref":"e1"}"""),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_TYPE,
                args("""{"text":"hi","submit":true}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_TYPE,
                args("""{"text":"hi","submit":false}"""),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_PUSH_FILES, args("""{"branch":"main"}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_READ_FILE, args("""{"path":"a"}"""),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELEGATE_SLICES,
                args(
                    """{"goal":"g","slices":[{"id":"s1","role":"coder",""" +
                        """"title":"t","prompt":"p"}]}""",
                ),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELEGATE_SLICES,
                args(
                    """{"goal":"g","slices":[{"id":"s1","role":"research",""" +
                        """"title":"t","prompt":"p"}]}""",
                ),
            ),
        )
        for (readTool in listOf(
            ToolDefs.READ_FILE, ToolDefs.LIST_FILES, ToolDefs.SEARCH_FILES,
            ToolDefs.BROWSE_READ_TEXT, ToolDefs.WEB_SEARCH, ToolDefs.WEB_FETCH,
        )) {
            assertFalse(ToolDefs.requiresConfirmation(readTool, args("{}")))
        }
    }

    @Test
    fun redactSecretsCatchesTokenShapes() {
        val fakeGh = "ghp_" + "A".repeat(30)
        val fakeAi = "AIza" + "B".repeat(30)
        val fakeSk = "sk-" + "C".repeat(30)
        val text = "keys: $fakeGh $fakeAi $fakeSk " +
            "api_key = \"supersecretvalue123\" Bearer " + "D".repeat(30)
        val out = AgentToolPolicy.redactSecrets(text)
        assertFalse(out.contains(fakeGh))
        assertFalse(out.contains(fakeAi))
        assertFalse(out.contains(fakeSk))
        assertFalse(out.contains("supersecretvalue123"))
        assertFalse(out.contains("D".repeat(30)))
        // Ordinary code is untouched.
        val code = "const password = form.password; // token count = 3"
        assertEquals(code, AgentToolPolicy.redactSecrets(code))
    }

    @Test
    fun stripUrlSecretsDropsQueryAndUserinfo() {
        assertEquals(
            "https://example.com/path",
            AgentToolPolicy.stripUrlSecrets(
                "https://user:pass@example.com/path?token=abc#frag",
            ),
        )
    }

    @Test
    fun canonicalSignatureIgnoresKeyOrderAndWhitespace() {
        val a = AgentToolPolicy.canonicalSignature(
            "delete_file", """{"path":"a.txt","recursive":true}""",
        )
        val b = AgentToolPolicy.canonicalSignature(
            "delete_file", """{ "recursive" : true , "path" : "a.txt" }""",
        )
        val c = AgentToolPolicy.canonicalSignature(
            "delete_file", """{"path":"b.txt","recursive":true}""",
        )
        assertEquals(a, b)
        assertFalse(a == c)
    }

    @Test
    fun validateArgumentsRejectsCoercionAndBounds() {
        // Wrong type must error, not silently become false.
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELETE_FILE,
                args("""{"path":"a","recursive":"true"}"""),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELETE_FILE,
                args("""{"path":"a","recursive":true}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_LIST_REPOS, args("""{"per_page":500}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.READ_FILE, args("""{"path":"a","bogus":1}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.ASK_QUESTION,
                args("""{"question":"q","options":["1","2","3","4","5"]}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.SEARCH_FILES,
                args("""{"query":"(a+)+${'$'}","is_regex":true}"""),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.SEARCH_FILES,
                args("""{"query":"fun main","is_regex":false}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES,
                args("""{"goal":"g","slices":[]}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.WEB_FETCH, args("""{"url":"file:///etc/passwd"}"""),
            ),
        )
    }

    @Test
    fun configRejectsInvalidValues() {
        for (build in listOf<() -> AgentEngineConfig>(
            { AgentEngineConfig(maxRounds = 0) },
            { AgentEngineConfig(maxToolResultChars = -1) },
            { AgentEngineConfig(maxHistoryMessages = -5) },
            { AgentEngineConfig(maxTokens = 0) },
            { AgentEngineConfig(maxToolCallsPerRound = 0) },
        )) {
            try {
                build()
                fail("expected IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
        assertEquals(8_192, AgentEngineConfig().maxTokens)
    }
}
