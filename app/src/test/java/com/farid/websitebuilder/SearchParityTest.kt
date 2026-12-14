package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.FREE_SEARCH_LABEL
import com.farid.websitebuilder.core.GROUNDED_SEARCH_LABEL
import com.farid.websitebuilder.core.GROUNDING_MODELS
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.groundedSearchRequestJson
import com.farid.websitebuilder.core.parseGroundedSearchResponse
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.core.shouldAttemptGrounding
import com.farid.websitebuilder.core.sliceWebToolNames
import com.farid.websitebuilder.ui.WorkingPanelData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Search parity: Google Search grounding only on the user's own
 * Gemini key with a supported model and real citations; every
 * other path is labelled free / NOT grounding in tool, prompt
 * surfaces and UI labels. No new tool names (Jina reader stays
 * inside web_fetch, grounding inside web_search).
 */
class SearchParityTest {

    @Test
    fun groundingModelsAreSupportedCheapFirstOnly() {
        assertEquals("gemini-3.5-flash-lite", GROUNDING_MODELS.first())
        // Not in Google's grounding-supported table: never tried.
        assertFalse("gemini-4-hydrogen" in GROUNDING_MODELS)
        assertFalse("gemini-3.1-flash-lite" in GROUNDING_MODELS)
        assertTrue(GROUNDING_MODELS.none { it.contains("pro") })
    }

    @Test
    fun freeFirstDoesNotBypassGrounding() {
        // Regression: free lanes default ON, so gating grounding
        // on preferFree made Google Search grounding unreachable
        // even with an own Gemini key. Free-first orders chat
        // lanes only; only a missing own-key context skips it.
        assertTrue(
            shouldAttemptGrounding(
                preferFree = true,
                hasOwnKeyContext = true,
            ),
        )
        assertTrue(
            shouldAttemptGrounding(
                preferFree = false,
                hasOwnKeyContext = true,
            ),
        )
        assertFalse(
            shouldAttemptGrounding(
                preferFree = true,
                hasOwnKeyContext = false,
            ),
        )
    }

    @Test
    fun groundingBudgetFitsInsideToolTimeoutWithFallback() {
        // Engine web_search timeout is 90 s and the free
        // fallback fetch needs up to 30 s of it: grounding gets
        // 45 s total across ALL attempts (was 60 s x 4), 20 s
        // per attempt, so the fallback can still run.
        assertEquals(45_000L, Wiring.GROUNDING_BUDGET_MS)
        assertEquals(20_000L, Wiring.GROUNDING_ATTEMPT_MS)
        assertTrue(Wiring.GROUNDING_BUDGET_MS + 30_000L < 90_000L)
        assertTrue(
            Wiring.GROUNDING_ATTEMPT_MS <= Wiring.GROUNDING_BUDGET_MS,
        )
        // Attempt timeout is the cap, or the remaining budget
        // when smaller; exhausted budget starts no attempt.
        assertEquals(
            20_000L, Wiring.groundingAttemptTimeoutMs(45_000L),
        )
        assertEquals(
            5_000L, Wiring.groundingAttemptTimeoutMs(5_000L),
        )
        assertTrue(Wiring.groundingAttemptTimeoutMs(0L) <= 0L)
        assertTrue(Wiring.groundingAttemptTimeoutMs(-1L) <= 0L)
    }

    @Test
    fun grounding403And5xxDoNotParkKey() {
        // 403 = grounding/API not enabled for that project,
        // 5xx = Google-side fault: neither parks a chat key.
        assertNull(Wiring.classifyGroundingKeyFailure(403, null))
        assertNull(Wiring.classifyGroundingKeyFailure(500, null))
        assertNull(Wiring.classifyGroundingKeyFailure(503, "oops"))
        // Chat classification is unchanged.
        assertEquals(403, Wiring.classifyKeyFailure(403, null))
        assertEquals(503, Wiring.classifyKeyFailure(503, null))
        // True key faults still park on grounding too.
        assertEquals(401, Wiring.classifyGroundingKeyFailure(401, null))
        assertEquals(429, Wiring.classifyGroundingKeyFailure(429, null))
        assertEquals(
            401,
            Wiring.classifyGroundingKeyFailure(
                400, "API_KEY_INVALID",
            ),
        )
        assertNull(
            Wiring.classifyGroundingKeyFailure(400, "bad model"),
        )
        assertNull(Wiring.classifyGroundingKeyFailure(404, null))
    }

    @Test
    fun researchSliceIsAdvertisedWebSearch() {
        // Allowlist alone is not enough: runSlice advertises
        // exactly sliceWebToolNames(allowlist), so a research
        // slice really receives web_search (grounded) + web_fetch.
        val names = sliceWebToolNames {
            it in AgentRole.RESEARCH.toolAllowlist
        }
        assertEquals(
            listOf(ToolDefs.WEB_SEARCH, ToolDefs.WEB_FETCH),
            names,
        )
        // Roles without web tools get none advertised.
        assertTrue(
            sliceWebToolNames {
                it in AgentRole.CODER.toolAllowlist
            }.isEmpty(),
        )
    }

    @Test
    fun groundedRequestUsesGoogleSearchTool() {
        val body = groundedSearchRequestJson(
            query = "latest price",
            limit = 5,
            model = GROUNDING_MODELS.first(),
        )
        val parsed = Json.parse(body).asObject()
        assertNotNull(parsed)
        assertEquals(GROUNDING_MODELS.first(), parsed!!.optString("model"))
        assertTrue(body.contains("\"type\":\"google_search\""))
        assertTrue(body.contains("latest price"))
        // Exact documented Interactions shape: model/input/tools
        // only, tools = [{"type":"google_search"}] and nothing
        // else (no generateContent contents/tools mix, which
        // Google rejects / silently ungrounds).
        assertEquals(
            setOf("model", "input", "tools"),
            parsed.entries.keys,
        )
        val tools = parsed["tools"]!!.asArray()!!.items
        assertEquals(1, tools.size)
        assertEquals(
            mapOf("type" to "google_search"),
            tools.single().asObject()!!.entries
                .mapValues { it.value.asString() },
        )
        assertTrue(
            parsed.optString("input")
                .contains("Use Google Search"),
        )
        // No key material or function-calling mix in the request.
        assertFalse(body.contains("api_key"))
        assertFalse(body.contains("function"))
    }

    @Test
    fun parsesInteractionsGroundedReply() {
        val json = """
            {"steps":[
              {"type":"google_search_call",
               "arguments":{"queries":["euro 2024 winner"]}},
              {"type":"google_search_result","call_id":"s1",
               "result":[{"search_suggestions":"<div>ignored</div>"}]},
              {"type":"model_output","content":[
                {"type":"text","text":"Spain won Euro 2024.",
                 "annotations":[
                   {"type":"url_citation",
                    "url":"https://www.uefa.com/euro2024/news/spain",
                    "title":"uefa.com",
                    "start_index":0,"end_index":20},
                   {"type":"url_citation",
                    "url":"https://www.uefa.com/euro2024/news/spain",
                    "title":"duplicate"},
                   {"type":"url_citation",
                    "url":"http://127.0.0.1/admin","title":"private"}
                 ]}
              ]}
            ]}
        """.trimIndent()
        val result = parseGroundedSearchResponse(json, limit = 5)
        assertNotNull(result)
        // Inline [n] marker at the annotation's end_index.
        assertEquals("Spain won Euro 2024. [1]", result!!.text)
        assertEquals(listOf("euro 2024 winner"), result.queries)
        // Duplicate + private/http sources are dropped.
        assertEquals(1, result.sources.size)
        assertEquals("uefa.com", result.sources[0].title)
    }

    @Test
    fun inlineCitationMarkersMapToSourceNumbers() {
        // Official example shape: two citations over two ranges;
        // a repeat of source 1 reuses [1], an out-of-range
        // annotation keeps its source but gets no marker, and a
        // source past the cap is dropped entirely.
        val text = "Spain won. England lost."
        val json = """
            {"steps":[{"type":"model_output","content":[
              {"type":"text","text":"$text","annotations":[
                {"type":"url_citation","title":"a.example",
                 "url":"https://a.example/1",
                 "start_index":0,"end_index":10},
                {"type":"url_citation","title":"b.example",
                 "url":"https://b.example/2",
                 "start_index":11,"end_index":24},
                {"type":"url_citation","title":"a again",
                 "url":"https://a.example/1",
                 "start_index":11,"end_index":24},
                {"type":"url_citation","title":"bad range",
                 "url":"https://c.example/3",
                 "start_index":0,"end_index":999},
                {"type":"url_citation","title":"over cap",
                 "url":"https://d.example/4",
                 "start_index":0,"end_index":10}
              ]}
            ]}]}
        """.trimIndent()
        val result = parseGroundedSearchResponse(json, limit = 3)
        assertNotNull(result)
        assertEquals(
            "Spain won. [1] England lost. [2] [1]",
            result!!.text,
        )
        assertEquals(
            listOf(
                "https://a.example/1",
                "https://b.example/2",
                "https://c.example/3",
            ),
            result.sources.map { it.url },
        )
    }

    @Test
    fun parsesGenerateContentGroundedReply() {
        val json = """
            {"candidates":[{
              "content":{"parts":[{"text":"Grounded answer."}]},
              "groundingMetadata":{
                "webSearchQueries":["q one"],
                "groundingChunks":[
                  {"web":{"uri":"https://example.com/a",
                          "title":"Example A"}},
                  {"web":{"uri":"https://example.com/b",
                          "title":"Example B"}}
                ]}
            }]}
        """.trimIndent()
        val result = parseGroundedSearchResponse(json, limit = 1)
        assertNotNull(result)
        assertEquals("Grounded answer.", result!!.text)
        assertEquals(listOf("q one"), result.queries)
        assertEquals(1, result.sources.size)
    }

    @Test
    fun ungroundedRepliesAreRejected() {
        // Text with no citations is not grounding.
        assertNull(
            parseGroundedSearchResponse(
                """{"steps":[{"type":"model_output","content":[
                    {"type":"text","text":"From memory."}]}]}""",
                limit = 5,
            ),
        )
        // Citations with no answer text are not usable either.
        assertNull(
            parseGroundedSearchResponse(
                """{"candidates":[{"content":{"parts":[]},
                    "groundingMetadata":{"groundingChunks":[
                      {"web":{"uri":"https://example.com/",
                              "title":"x"}}]}}]}""",
                limit = 5,
            ),
        )
        assertNull(parseGroundedSearchResponse("not json", limit = 5))
        assertNull(parseGroundedSearchResponse("{}", limit = 0))
    }

    @Test
    fun labelsAreHonestEverywhere() {
        assertTrue(GROUNDED_SEARCH_LABEL.contains("Google Search grounding"))
        assertTrue(GROUNDED_SEARCH_LABEL.contains("your own Gemini key"))
        assertTrue(FREE_SEARCH_LABEL.contains("NOT Google Search grounding"))
        assertTrue(FREE_SEARCH_LABEL.contains("free"))

        val search = ToolDefs.webSearch()
        assertEquals(ToolDefs.WEB_SEARCH, search.name)
        assertTrue(search.description.contains("Google Search grounding"))
        assertTrue(search.description.contains("NOT Google Search grounding"))
        assertTrue(search.description.contains("never call free results grounded"))

        val fetch = ToolDefs.webFetch()
        assertEquals(ToolDefs.WEB_FETCH, fetch.name)
        assertTrue(fetch.description.contains("Jina AI reader"))
        assertTrue(fetch.description.contains("not Google Search grounding"))

        // UI working-panel labels carry the same honesty, and no
        // duplicate jina_*/google_search tool surface exists.
        assertTrue(
            WorkingPanelData.toolLabelBn("web_search")
                .contains("grounded/free"),
        )
        assertTrue(
            WorkingPanelData.toolLabelBn("web_fetch")
                .contains("Jina Reader"),
        )
        val names = ToolDefs.all(
            includeDelegate = true,
            includeWebSearch = true,
            includeGitHub = true,
        ).map { it.name }
        assertEquals(names.size, names.distinct().size)
        assertFalse(names.any { it.startsWith("jina") })
        assertFalse("google_search" in names)
    }
}
