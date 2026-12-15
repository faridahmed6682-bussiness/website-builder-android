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
        // Owner rule: browser only when explicitly told. Named
        // sites/URLs navigate only with an explicit browser ask.
        val cases = mapOf(
            "ব্রাউজারে youtube খোলো" to "https://www.youtube.com",
            "ব্রাউজারে ইউটিউবে যাও" to "https://www.youtube.com",
            "open youtube in the browser" to
                "https://www.youtube.com",
            "ব্রাউজারে গুগল খোলো" to "https://www.google.com",
            "ব্রাউজারে https://example.com/page খোলো" to
                "https://example.com/page",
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
    fun githubWorkIsApiWorkNeverBrowserWork() {
        // Owner order (screenshot 2026-12-15): "Draft PR খোলো"
        // matched known-site + open-verb, restricted the turn to
        // browse_* and force-opened github.com. PR/push/repo work
        // must keep github_* tools and never surface the browser.
        for (prompt in listOf(
            "GitHub-এ Draft PR খোলো",
            "Draft PR খোলো",
            "পিআর বানাও",
            "open a pull request",
            "github-এ পুশ করো",
            "পুশ করো",
            "merge করে দাও",
            "GitHub-এ আমার repo গুলো দেখাও",
            "github branch খোলো",
            "issue খোলো github-এ",
        )) {
            assertNull(prompt, Providers.detectBrowserIntent(prompt))
            assertFalse(prompt, Providers.isBrowserWork(prompt))
        }
        // Explicit browser ask still browses, incl. GitHub work
        // explicitly put in the browser (audit blocker 1).
        for (prompt in listOf(
            "ব্রাউজারে GitHub খোলো",
            "open github PR in the browser",
            "use the browser to check github PR",
            "ব্রাউজারে গিয়ে github PR দেখো",
            "youtube ব্রাউজ করো",
            "ব্রাউজিং করো",
            "browse youtube",
            "ব্রাউজারে কাজ করো",
            "use browser",
            "browser use করো",
            "ব্রাউজার ব্যবহার করো",
            "ব্রাউজারে login করো",
            "browse করো",
            "ব্রাউজারে সার্চ করো",
        )) {
            assertNotNull(prompt, Providers.detectBrowserIntent(prompt))
        }
        // Negated explicit asks never browse (audit blocker 3).
        for (prompt in listOf(
            "don't browse to youtube",
            "ব্রাউজারে ঢুকো না",
            "ব্রাউজার চালু করো না",
            "browser-এ যাও না, PR বানাও",
            "ব্রাউজারে দেখো না",
            "ব্রাউজারে চেক করো না, PR বানাও",
            "don't check github in the browser",
            "don't click in the browser",
            "ব্রাউজার ছাড়া PR খোলো",
            "without browser, open a PR",
            "browser না খুলে PR বানাও",
            "browse করো না",
            "browser use করো না",
            "ব্রাউজার ওপেন করো না",
            "ব্রাউজারে login করো না",
            "ব্রাউজার ব্যবহার না করে PR বানাও",
            "no browser, open a PR",
            "ব্রাউজারে চেক করবেন না",
            "ব্রাউজার ব্যবহার করবেন না",
            "ব্রাউজারে ক্লিক করবেন না",
            "ব্রাউজারে সার্চ করবে না",
            "ব্রাউজারের code দেখো",
            "browser-এর code check করো",
            "check the browser code",
            "browser app বানাও, code দেখো",
        )) {
            assertNull(prompt, Providers.detectBrowserIntent(prompt))
        }
        // Explicit browse keeps its named destination.
        val browseYt = Providers.detectBrowserIntent("browse youtube")
        assertNotNull(browseYt)
        assertEquals(BrowserIntentKind.NAVIGATE, browseYt!!.kind)
        assertEquals("https://www.youtube.com", browseYt.url)
        val checkPr = Providers.detectBrowserIntent(
            "use the browser to check github PR",
        )
        assertNotNull(checkPr)
        assertEquals("https://github.com", checkPr!!.url)
        // Bare site/URL asks are not explicit browser work.
        assertNull(Providers.detectBrowserIntent("github খোলো"))
        assertNull(Providers.detectBrowserIntent("youtube খোলো"))
        assertNull(Providers.detectBrowserIntent("https://example.com"))
    }

    @Test
    fun negatedBrowserAskWithAdverbsNeverBrowses() {
        // Adverbs between negator and verb (EN), between verb and
        // না / না and খুলে (Bengali), and romanised khulo na must
        // not slip past the negation gate and open the browser.
        for (prompt in listOf(
            "don't ever open the browser",
            "do not please open the browser",
            "never automatically open the browser",
            "don't just browse youtube",
            "do not ever check github in the browser",
            "ব্রাউজার খুলো এখন না",
            "ব্রাউজার চালু করো এখন না",
            "ব্রাউজার ওপেন করো এখন না",
            "ব্রাউজার ওপেন করো না",
            "ব্রাউজারে চেক এখন করো না",
            "ব্রাউজার এখনই না খুলে PR বানাও",
            "ব্রাউজার না এখন খুলে PR বানাও",
            "browser khulo na",
            "browser ekhon khulo na",
        )) {
            assertNull(prompt, Providers.detectBrowserIntent(prompt))
        }
        // "না হলে" (otherwise) is not a negation of the open ask,
        // with or without comma/আর and with or without এখন, for
        // both the plain-verb and the ওপেন করো alternatives.
        for (prompt in listOf(
            "ব্রাউজার খোলো, না হলে আমি নিজে খুলবো",
            "ব্রাউজার খোলো আর না হলে আমি নিজে খুলবো",
            "ব্রাউজার খোলো এখন না হলে আমি নিজে খুলবো",
            "ব্রাউজার খোলো না হলে আমি নিজে খুলবো",
            "ব্রাউজার ওপেন করো এখন না হলে আমি নিজে খুলবো",
            "ব্রাউজার ওপেন করো না হলে আমি নিজে খুলবো",
            "browser kholo ekhon na hole ami nije khulbo",
            "please open the browser now",
        )) {
            assertNotNull(prompt, Providers.detectBrowserIntent(prompt))
        }
    }

    @Test
    fun longSoleBrowserAskStaysRestrictedBrowserTurn() {
        // >20 words of pure browsing detail is not mixed coding
        // work: tools stay narrowed to browse_* and tier CHEAP.
        val prompt = "ব্রাউজার খোলো তারপর youtube এ গিয়ে আমার " +
            "পছন্দের গানটা খুঁজে বের করে চালিয়ে দাও আর পেজটা " +
            "ভালো করে দেখে আমাকে বলো সেখানে কী কী আছে"
        assertTrue(prompt.split(" ").size > 20)
        val intent = Providers.detectBrowserIntent(prompt)
        assertNotNull(intent)
        assertTrue(intent!!.restrictTools)
        assertEquals(TaskClass.CHEAP, Providers.classifyPrompt(prompt))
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
        val navigate = Providers.detectBrowserIntent("ব্রাউজারে youtube খোলো")!!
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

    private fun coderAllowedWithBrowser(): Set<String> =
        ToolDefs.allowedNames(
            mode = AgentMode.CODER,
            includeBrowser = true,
            includeDelegate = true,
            includeWebSearch = true,
            includeGitHub = true,
            includeAskQuestion = true,
            includeSkills = true,
        )

    @Test
    fun liveModelParaphraseCannotUnlockBrowser() {
        // Gemini Live blocker: run_agent_task's request arg is
        // model-authored. The user asked for GitHub work; the
        // model paraphrased it as a browser ask. Detection must
        // read the final user transcript only, so no browse_*
        // tool is offered (GitHub/file tools stay).
        val modelRequest = "open GitHub in the browser and check the PR"
        // Sanity: the paraphrase alone WOULD have unlocked it.
        assertNotNull(Providers.detectBrowserIntent(modelRequest))
        for (transcript in listOf(
            "GitHub-এ PR-টা চেক করো",
            "check the pull request on GitHub",
            "",
        )) {
            val intent = BrowserTurnPolicy.intentFor(
                userText = modelRequest,
                browserIntentText = transcript,
            )
            assertNull(transcript, intent)
            val allowed = BrowserTurnPolicy.allowedNames(
                coderAllowedWithBrowser(), intent,
            )
            assertTrue(
                transcript,
                allowed.none { it in ToolDefs.BROWSER_TOOLS },
            )
            assertTrue(
                transcript,
                allowed.any { it in ToolDefs.GITHUB_TOOLS },
            )
        }
    }

    @Test
    fun liveExplicitSpokenBrowserAskStillUnlocks() {
        // The user explicitly said browser; the model's
        // paraphrase dropped the word. The transcript verdict
        // wins and browse_* is offered (restricted sole ask).
        val intent = BrowserTurnPolicy.intentFor(
            userText = "check the pull request on GitHub",
            browserIntentText = "ব্রাউজারে GitHub খোলো",
        )
        assertNotNull(intent)
        assertEquals("https://github.com", intent!!.url)
        val allowed = BrowserTurnPolicy.allowedNames(
            coderAllowedWithBrowser(), intent,
        )
        assertTrue(ToolDefs.BROWSER_TOOLS.all { it in allowed })
        assertEquals(
            ToolDefs.BROWSE_NAVIGATE,
            BrowserTurnPolicy.forcedFirstTool(intent, allowed),
        )
    }

    @Test
    fun typedAndTapToTalkDetectionUnchanged() {
        // browserIntentText == null: userText is the user's own
        // words, detection behaves exactly as before.
        assertNotNull(
            BrowserTurnPolicy.intentFor("ব্রাউজার খোলো", null),
        )
        assertNull(
            BrowserTurnPolicy.intentFor(
                "check the pull request on GitHub", null,
            ),
        )
        val noIntentAllowed = BrowserTurnPolicy.allowedNames(
            coderAllowedWithBrowser(), null,
        )
        assertTrue(
            noIntentAllowed.none { it in ToolDefs.BROWSER_TOOLS },
        )
    }

    @Test
    fun bengaliJabeNaProhibitionNeverOpensBrowser() {
        // যাবে না = "must not": the করা form slipped past the
        // verb+না patterns and opened the browser anyway.
        for (prompt in listOf(
            "ব্রাউজার ব্যবহার করা যাবে না",
            "ব্রাউজারে ক্লিক করা যাবে না",
            "ব্রাউজারে স্ক্রল করা যাবে না",
            "ব্রাউজারে যাওয়া যাবে না",
            "ব্রাউজার ওপেন করা যাবে না",
            "ব্রাউজার খোলা যাবে না",
            "ব্রাউজার ব্যবহার করা যাবেনা",
            // Comma correction retracting the open just asked for.
            "ব্রাউজার খোলো, না ব্যবহার করা যাবে না",
            "ব্রাউজার ওপেন করো, না ওপেন করা যাবে না",
            "ব্রাউজার খোলো, না",
            "ব্রাউজার খোলো, না খুলো না",
            // English emphatic negation.
            "do not under any circumstances open the browser",
            "don't under any circumstances use the browser",
            "under no circumstances open the browser",
            "never under any circumstances browse in the browser",
        )) {
            assertNull(prompt, Providers.detectBrowserIntent(prompt))
            assertFalse(prompt, Providers.isBrowserWork(prompt))
            val allowed = BrowserTurnPolicy.allowedNames(
                coderAllowedWithBrowser(),
                BrowserTurnPolicy.intentFor(prompt, null),
            )
            assertTrue(
                prompt,
                allowed.none { it in ToolDefs.BROWSER_TOOLS },
            )
        }
    }

    @Test
    fun naHoleOtherwiseStaysPositive() {
        // না হলে = "otherwise": an instruction TO open, in every
        // form the negation patterns now cover.
        for (prompt in listOf(
            "ব্রাউজার খোলো না হলে কাজ আটকে যাবে",
            "ব্রাউজার খোলো, না হলে কাজ হবে না",
            "ব্রাউজার ব্যবহার করো না হলে পেজ দেখা যাবে না",
            "ব্রাউজার ওপেন করো, না হলে লগইন করা যাবে না",
            "ব্রাউজার খোলো না, হলে সমস্যা হবে",
        )) {
            assertNotNull(prompt, Providers.detectBrowserIntent(prompt))
            assertTrue(prompt, Providers.isBrowserWork(prompt))
        }
    }
}
