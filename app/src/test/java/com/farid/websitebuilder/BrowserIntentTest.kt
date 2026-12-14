package com.farid.websitebuilder

import com.farid.websitebuilder.browser.BrowserTurnPolicy
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.net.BrowserIntentKind
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.TaskClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Screenshot bug regression: Bengali "ব্রাউজার খোলো" ran
 * list_files/read_file and the browser never opened. Browser-open
 * prompts (Bengali + English) must classify as browser work on the
 * tool-capable CHEAP chain, offer/force browse_* tools, and keep
 * file tools off the turn entirely.
 */
class BrowserIntentTest {

    @Test
    fun bengaliBrowserOpenIsBrowserWork() {
        for (prompt in listOf(
            "ব্রাউজার খোলো",
            "ব্রাউজার খুলো",
            "ব্রাউজারটা খোলো",
            "ব্রাউজার চালু করো",
            "ব্রাউজারে যাও",
            "browser kholo",
        )) {
            val intent = Providers.detectBrowserIntent(prompt)
            assertNotNull(prompt, intent)
            assertEquals(prompt, BrowserIntentKind.OPEN, intent!!.kind)
            assertNull(prompt, intent.url)
            assertTrue(prompt, intent.restrictTools)
            assertTrue(prompt, Providers.isBrowserWork(prompt))
            // Tool-capable cheap chain: never casual CHAT, never
            // Hydrogen CODING.
            assertEquals(
                prompt, TaskClass.CHEAP, Providers.classifyPrompt(prompt),
            )
        }
    }

    @Test
    fun englishBrowserOpenIsBrowserWork() {
        for (prompt in listOf(
            "open the browser",
            "open browser",
            "show me the browser",
            "launch the browser please",
        )) {
            val intent = Providers.detectBrowserIntent(prompt)
            assertNotNull(prompt, intent)
            assertEquals(prompt, BrowserIntentKind.OPEN, intent!!.kind)
            assertEquals(
                prompt, TaskClass.CHEAP, Providers.classifyPrompt(prompt),
            )
        }
    }

    @Test
    fun namedSiteAndUrlNavigate() {
        val cases = mapOf(
            "youtube খোলো" to "https://www.youtube.com",
            "ইউটিউবে যাও" to "https://www.youtube.com",
            "open youtube" to "https://www.youtube.com",
            "গুগল খোলো" to "https://www.google.com",
            "open google.com" to "https://google.com",
            "ব্রাউজারে https://example.com/page খোলো" to
                "https://example.com/page",
            "https://example.com" to "https://example.com",
            "example.com" to "https://example.com",
        )
        for ((prompt, url) in cases) {
            val intent = Providers.detectBrowserIntent(prompt)
            assertNotNull(prompt, intent)
            assertEquals(prompt, BrowserIntentKind.NAVIGATE, intent!!.kind)
            assertEquals(prompt, url, intent.url)
            assertEquals(
                prompt, TaskClass.CHEAP, Providers.classifyPrompt(prompt),
            )
        }
    }

    @Test
    fun browserActuationIsBrowserWork() {
        for (prompt in listOf(
            "ব্রাউজারে ক্লিক করো",
            "ব্রাউজারে পিছনে যাও",
            "scroll down in the browser",
            "reload the browser page",
        )) {
            val intent = Providers.detectBrowserIntent(prompt)
            assertNotNull(prompt, intent)
            assertEquals(prompt, BrowserIntentKind.ACT, intent!!.kind)
        }
    }

    @Test
    fun nonBrowserPromptsStayOut() {
        for (prompt in listOf(
            "ব্রাউজার কী",
            "what is a browser",
            "explain how browsers work",
            "build a browser app",
            "একটা ওয়েবসাইট বানাও",
            "open index.html",
            "ফাইলটা খোলো",
            "open the preview",
            "প্রিভিউ খোলো",
            "facebook page বানাও",
            "clone example.com and build it",
            "hi",
            "",
        )) {
            assertNull(prompt, Providers.detectBrowserIntent(prompt))
        }
        // Coding classification untouched for build work.
        assertEquals(
            TaskClass.CODING,
            Providers.classifyPrompt("একটা ওয়েবসাইট বানাও"),
        )
    }

    @Test
    fun mixedBrowserAndCodingKeepsFullToolsetAndCodingTier() {
        val prompt = "ব্রাউজার খোলো, তারপর একটা ওয়েবসাইট বানাও"
        val intent = Providers.detectBrowserIntent(prompt)
        assertNotNull(intent)
        assertFalse(intent!!.restrictTools)
        assertEquals(TaskClass.CODING, Providers.classifyPrompt(prompt))
        val allowed = ToolDefs.allowedNames(
            mode = AgentMode.CODER,
            includeBrowser = true,
            includeDelegate = true,
            includeWebSearch = true,
            includeGitHub = true,
            includeAskQuestion = true,
            includeSkills = true,
        )
        assertEquals(
            allowed, BrowserTurnPolicy.restrictedNames(allowed, intent),
        )
        assertNull(BrowserTurnPolicy.forcedFirstTool(intent, allowed))
    }

    @Test
    fun soleBrowserAskOffersOnlyBrowseToolsNoFileTools() {
        val intent = Providers.detectBrowserIntent("ব্রাউজার খোলো")!!
        for (mode in listOf(AgentMode.CODER, AgentMode.GENERAL)) {
            val allowed = ToolDefs.allowedNames(
                mode = mode,
                includeBrowser = true,
                includeDelegate = true,
                includeWebSearch = true,
                includeGitHub = true,
                includeAskQuestion = true,
                includeSkills = true,
            )
            val restricted =
                BrowserTurnPolicy.restrictedNames(allowed, intent)
            assertTrue(
                mode.name,
                ToolDefs.BROWSER_TOOLS.all { it in restricted },
            )
            // The screenshot bug tools, and every other non-browser
            // group, are off the turn.
            assertFalse(ToolDefs.LIST_FILES in restricted)
            assertFalse(ToolDefs.READ_FILE in restricted)
            assertTrue(
                restricted.none { it in ToolDefs.LOCAL_FILE_TOOLS },
            )
            assertTrue(restricted.none { it in ToolDefs.GITHUB_TOOLS })
            assertTrue(restricted.none { it in ToolDefs.SKILL_TOOLS })
            assertFalse(ToolDefs.DELEGATE_SLICES in restricted)
            assertFalse(ToolDefs.WEB_SEARCH in restricted)
            assertFalse(ToolDefs.WEB_FETCH in restricted)
        }
    }

    @Test
    fun forcedFirstToolMatchesIntent() {
        val allowed = ToolDefs.allowedNames(
            mode = AgentMode.GENERAL,
            includeBrowser = true,
            includeDelegate = false,
            includeWebSearch = true,
            includeGitHub = false,
            includeAskQuestion = true,
        )
        val open = Providers.detectBrowserIntent("ব্রাউজার খোলো")!!
        assertEquals(
            ToolDefs.BROWSE_SNAPSHOT,
            BrowserTurnPolicy.forcedFirstTool(
                open, BrowserTurnPolicy.restrictedNames(allowed, open),
            ),
        )
        val navigate = Providers.detectBrowserIntent("youtube খোলো")!!
        assertEquals(
            ToolDefs.BROWSE_NAVIGATE,
            BrowserTurnPolicy.forcedFirstTool(
                navigate,
                BrowserTurnPolicy.restrictedNames(allowed, navigate),
            ),
        )
        assertTrue(
            BrowserTurnPolicy.directive(navigate)
                .contains("https://www.youtube.com"),
        )
    }

    @Test
    fun browserNotWiredNeverFallsBackToFileTools() {
        // Browser tab never hosted: browse_* absent from allowed.
        // The restricted set must not resurrect file tools — the
        // turn asks/explains instead of doing the screenshot bug.
        val intent = Providers.detectBrowserIntent("ব্রাউজার খোলো")!!
        val allowed = ToolDefs.allowedNames(
            mode = AgentMode.GENERAL,
            includeBrowser = false,
            includeDelegate = false,
            includeWebSearch = true,
            includeGitHub = false,
            includeAskQuestion = true,
        )
        val restricted = BrowserTurnPolicy.restrictedNames(allowed, intent)
        assertTrue(restricted.none { it in ToolDefs.LOCAL_FILE_TOOLS })
        assertNull(BrowserTurnPolicy.forcedFirstTool(intent, restricted))
    }
}
