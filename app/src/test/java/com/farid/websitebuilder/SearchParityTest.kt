package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.FREE_SEARCH_LABEL
import com.farid.websitebuilder.core.GROUNDED_SEARCH_LABEL
import com.farid.websitebuilder.core.GROUNDING_MODELS
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.groundedSearchRequestJson
import com.farid.websitebuilder.core.parseGroundedSearchResponse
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
        assertEquals("Spain won Euro 2024.", result!!.text)
        assertEquals(listOf("euro 2024 winner"), result.queries)
        // Duplicate + private/http sources are dropped.
        assertEquals(1, result.sources.size)
        assertEquals("uefa.com", result.sources[0].title)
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
