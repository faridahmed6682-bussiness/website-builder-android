package com.farid.websitebuilder.chat

import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.net.ToolDef

/**
 * Tool schemas offered to the model (S5, R3 chat/tool loop).
 *
 * Schemas are plain JSON Schema (lowercase types) serialised with core
 * [Json] so a typo can never produce malformed JSON on the wire. The
 * executor is [AgentEngine]; file tools run against [ProjectFiles]
 * (app sandbox), `browse_*` / `delegate_slices` / `ask_question` /
 * `web_search` are delegated to handlers the wiring layer injects, so
 * this file depends on nothing but core + net.
 *
 * Names are canonical and shared with agents/AgentRoles.AgentTools —
 * note that slice calls the search tool `grep`; [AgentEngine] executes
 * both names, but only `search_files` is advertised to the model.
 */
object ToolDefs {

    const val READ_FILE = "read_file"
    const val WRITE_FILE = "write_file"
    const val EDIT_FILE = "edit_file"
    const val LIST_FILES = "list_files"
    const val SEARCH_FILES = "search_files"
    const val DELETE_FILE = "delete_file"

    const val BROWSE_NAVIGATE = "browse_navigate"
    const val BROWSE_SNAPSHOT = "browse_snapshot"
    const val BROWSE_READ_TEXT = "browse_read_text"
    const val BROWSE_CLICK = "browse_click"
    const val BROWSE_TYPE = "browse_type"
    const val BROWSE_BACK = "browse_back"
    const val BROWSE_RELOAD = "browse_reload"

    const val DELEGATE_SLICES = "delegate_slices"
    const val ASK_QUESTION = "ask_question"
    const val WEB_SEARCH = "web_search"
    const val WEB_FETCH = "web_fetch"

    /** Tools [AgentEngine] executes itself against the project sandbox. */
    val LOCAL_FILE_TOOLS: Set<String> = setOf(
        READ_FILE, WRITE_FILE, EDIT_FILE, LIST_FILES, SEARCH_FILES, DELETE_FILE,
        "grep", // alias used by agents/AgentRoles; executed, never advertised
    )

    val BROWSER_TOOLS: Set<String> = setOf(
        BROWSE_NAVIGATE, BROWSE_SNAPSHOT, BROWSE_READ_TEXT,
        BROWSE_CLICK, BROWSE_TYPE, BROWSE_BACK, BROWSE_RELOAD,
    )

    /**
     * The full advertised set. Turn off groups whose handler is not wired
     * (e.g. no browser tab yet) so the model never calls a dead tool.
     */
    fun all(
        includeBrowser: Boolean = true,
        includeDelegate: Boolean = true,
        includeWebSearch: Boolean = true,
    ): List<ToolDef> = buildList {
        addAll(fileTools())
        if (includeBrowser) addAll(browserTools())
        if (includeDelegate) add(delegateSlices())
        add(askQuestion())
        if (includeWebSearch) {
            add(webSearch())
            add(webFetch())
        }
    }

    fun fileTools(): List<ToolDef> = listOf(
        tool(
            READ_FILE,
            "Read a text file from the project. Paths are project-relative " +
                "(e.g. \"src/App.tsx\"). Large files are truncated; use " +
                "offset/limit (1-based lines) to page through them.",
            props(
                "path" to str("Project-relative file path."),
                "offset" to int("First line to return, 1-based. Default 1."),
                "limit" to int("Maximum lines to return. Default 400."),
            ),
            required = listOf("path"),
        ),
        tool(
            WRITE_FILE,
            "Create or overwrite a whole text file in the project, creating " +
                "parent folders as needed. Prefer edit_file for small changes " +
                "to an existing file.",
            props(
                "path" to str("Project-relative file path."),
                "content" to str("Complete new file content."),
            ),
            required = listOf("path", "content"),
        ),
        tool(
            EDIT_FILE,
            "Replace an exact text snippet in a project file. old_text must " +
                "match the file exactly (including whitespace) and occur once, " +
                "unless replace_all is true.",
            props(
                "path" to str("Project-relative file path."),
                "old_text" to str("Exact existing text to replace."),
                "new_text" to str("Replacement text."),
                "replace_all" to bool("Replace every occurrence. Default false."),
            ),
            required = listOf("path", "old_text", "new_text"),
        ),
        tool(
            LIST_FILES,
            "List files in the project (or one folder of it). Use this first " +
                "to see what already exists before writing.",
            props(
                "path" to str("Project-relative folder. Default: project root."),
                "recursive" to bool("List nested folders too. Default true."),
            ),
        ),
        tool(
            SEARCH_FILES,
            "Search project file contents for a text or regex pattern. " +
                "Returns matching lines as path:line: text.",
            props(
                "query" to str("Text or regular expression to search for."),
                "path" to str("Folder to search under. Default: project root."),
                "is_regex" to bool("Treat query as a regex. Default false."),
                "max_results" to int("Maximum matches to return. Default 50."),
            ),
            required = listOf("query"),
        ),
        tool(
            DELETE_FILE,
            "Delete a file from the project. Deleting a folder requires " +
                "recursive=true and is refused for the project root.",
            props(
                "path" to str("Project-relative path to delete."),
                "recursive" to bool("Delete a folder and its contents. Default false."),
            ),
            required = listOf("path"),
        ),
    )

    fun browserTools(): List<ToolDef> = listOf(
        tool(
            BROWSE_NAVIGATE,
            "Open a URL in the in-app browser tab. http/https only. " +
                "Returns the final URL and page title.",
            props("url" to str("Absolute http(s) URL to open.")),
            required = listOf("url"),
        ),
        tool(
            BROWSE_SNAPSHOT,
            "List the interactive elements on the current browser page with " +
                "[ref=eN] markers. Take a fresh snapshot before clicking or " +
                "typing; refs expire when the page navigates.",
            props(),
        ),
        tool(
            BROWSE_READ_TEXT,
            "Read the visible text of the current browser page.",
            props(),
        ),
        tool(
            BROWSE_CLICK,
            "Click the element with the given ref from the latest " +
                "browse_snapshot (e.g. \"e12\").",
            props("ref" to str("Element ref from browse_snapshot.")),
            required = listOf("ref"),
        ),
        tool(
            BROWSE_TYPE,
            "Type text into the field with the given ref (omit ref to type " +
                "into the currently focused field). Set submit=true to press " +
                "Enter / submit the form afterwards.",
            props(
                "ref" to str("Element ref from browse_snapshot; optional."),
                "text" to str("Text to type."),
                "submit" to bool("Submit after typing. Default false."),
            ),
            required = listOf("text"),
        ),
        tool(BROWSE_BACK, "Go back in the in-app browser tab.", props()),
        tool(BROWSE_RELOAD, "Reload the current page in the in-app browser tab.", props()),
    )

    fun delegateSlices(): ToolDef = tool(
        DELEGATE_SLICES,
        "Run independent subagent slices in parallel and wait for their " +
            "summaries. Use for work that splits cleanly (research, separate " +
            "files). Coder slices must own disjoint file sets; subagents " +
            "cannot ask the user, deploy, or delegate further. Do small or " +
            "sequential work yourself instead.",
        props(
            "goal" to str("Overall goal the slices serve."),
            "architecture" to str(
                "Shared contracts every slice must follow (file layout, " +
                    "interfaces, naming). Keep it short.",
            ),
            "slices" to mapOf(
                "type" to "array",
                "description" to "1-8 independent slices.",
                "items" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "id" to str("Short unique slice id, e.g. \"s1\"."),
                        "role" to mapOf(
                            "type" to "string",
                            "enum" to listOf("research", "planner", "coder", "reviewer", "tester"),
                            "description" to "Fixed subagent role.",
                        ),
                        "title" to str("One-line slice title."),
                        "files" to mapOf(
                            "type" to "array",
                            "items" to mapOf("type" to "string"),
                            "description" to "Coder: disjoint files it may write. " +
                                "Research/reviewer: files it may read.",
                        ),
                        "depends_on" to mapOf(
                            "type" to "array",
                            "items" to mapOf("type" to "string"),
                            "description" to "Slice ids that must finish first.",
                        ),
                        "prompt" to str("Complete, self-contained slice instructions."),
                        "acceptance" to str("How to tell the slice is done."),
                    ),
                    "required" to listOf("id", "role", "title", "prompt"),
                    "additionalProperties" to false,
                ),
            ),
        ),
        required = listOf("goal", "slices"),
    )

    fun askQuestion(): ToolDef = tool(
        ASK_QUESTION,
        "Ask the user one question and wait for the answer. Use only when " +
            "a real decision is needed and guessing would waste work; " +
            "offer concrete options when you can.",
        props(
            "question" to str("The question, in the user's language."),
            "options" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string"),
                "description" to "2-4 short answer options, if applicable.",
            ),
        ),
        required = listOf("question"),
    )

    /**
     * Placeholder until a free search backend is wired: the schema is
     * stable now, [AgentEngine] answers with an honest "not available"
     * tool result when no handler is injected (never fake results).
     */
    fun webSearch(): ToolDef = tool(
        WEB_SEARCH,
        "Search the web for current information. Results are labelled " +
            "with their source; verify important facts by fetching the page.",
        props(
            "query" to str("Search query."),
            "max_results" to int("Maximum results. Default 5."),
        ),
        required = listOf("query"),
    )

    fun webFetch(): ToolDef = tool(
        WEB_FETCH,
        "Fetch one web page and return its readable text.",
        props("url" to str("Absolute http(s) URL to fetch.")),
        required = listOf("url"),
    )

    // ------------------------------------------------------------ builders

    private fun tool(
        name: String,
        description: String,
        properties: Map<String, Any?>,
        required: List<String> = emptyList(),
    ): ToolDef = ToolDef(
        name = name,
        description = description,
        parametersJson = Json.stringify(
            mapOf(
                "type" to "object",
                "properties" to properties,
                "required" to required,
                "additionalProperties" to false,
            ),
        ),
    )

    private fun props(vararg pairs: Pair<String, Any?>): Map<String, Any?> =
        linkedMapOf(*pairs)

    private fun str(description: String): Map<String, Any?> =
        mapOf("type" to "string", "description" to description)

    private fun int(description: String): Map<String, Any?> =
        mapOf("type" to "integer", "description" to description)

    private fun bool(description: String): Map<String, Any?> =
        mapOf("type" to "boolean", "description" to description)
}
