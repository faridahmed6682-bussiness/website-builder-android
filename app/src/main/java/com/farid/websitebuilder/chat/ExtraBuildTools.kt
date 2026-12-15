package com.farid.websitebuilder.chat

import com.farid.websitebuilder.agents.MAX_SLICES
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.ToolDef
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response

/** One step of a [ExtraBuildTools.PLAN] call, after validation. */
data class ExtraPlanStep(
    val text: String,
    /** pending | in_progress | completed */
    val status: String = "pending",
)

/**
 * Fetches generated-image bytes for [ExtraBuildTools.GENERATE_IMAGE].
 * A port so unit tests (and a future server/worker route) never touch
 * the network; the default is Pollinations' free, keyless endpoint.
 * Implementations must throw a showable [ProjectFileException] (or an
 * [IOException] the caller wraps) and must not return unbounded bytes.
 */
fun interface ExtraImageFetcher {
    suspend fun fetch(url: String): ByteArray
}

/**
 * The build tools the site has that the app was missing
 * (website-builder-agent parity): `analyze_project`,
 * `read_multiple_files`, `multi_replace`, `move_file`, `delete_dir`,
 * `generate_image` (Pollinations, free, no key) and `plan`.
 *
 * Self-contained on purpose: schemas ([toolDefs]), policy sets
 * ([READ_ONLY_TOOLS] / [SIDE_EFFECTING_TOOLS] / [PRIVATE_READ_TOOLS] /
 * [requiresConfirmation] / [outboundChars]), mode gating
 * ([allowedNames]) and the executor ([execute]) all live here.
 * Wired (audit B3): ToolDefs folds [NAMES]/[ARG_KEYS]/policy into
 * the advertised set, AgentEngine dispatches [NAMES] here with a
 * plan sink that surfaces the plan as a status event, argument
 * redaction stubs replacement payloads, and `generate_image`
 * gets a ~150 s tool timeout (Pollinations is slow; the HTTP
 * client itself caps at 130 s). Slice wiring (Wiring) offers a
 * scoped subset: research analyze/read-multiple/plan, coder
 * multi_replace on its staged assigned file + plan,
 * reviewer/tester analyze/plan; delete/move/generate never
 * reach subagents.
 *
 * Safety model mirrors [ProjectFiles]: every path is resolved through
 * [ProjectFiles.resolve] (traversal/symlink-escape refusal), secret
 * paths ([ProjectFiles.isSecretPath], raw and canonical) are refused
 * before any existence check, symlinked path components are refused
 * for mutations, and caps bound every result. `delete_dir` delegates
 * to [ProjectFiles.delete] so its secret-tree/symlink rules apply
 * verbatim; `multi_replace` validates every chunk against the
 * in-memory copy first and only then writes once through
 * [ProjectFiles.write], so a bad chunk changes nothing on disk.
 * Mutations serialise on the canonical root path so two
 * ExtraBuildTools calls for one project cannot interleave (the
 * ProjectFiles striped lock itself is private to that class).
 *
 * Site-name aliases (`multi_replace_file_content`, `move`,
 * `generate_image_pollinations`) are accepted by [execute] via
 * [canonical] but never advertised, so a model replaying site habits
 * still lands on the one canonical implementation. The site's
 * `omo_coordinate` (Architect -> Executor -> Reviewer handoff) is
 * likewise an alias, of `delegate_slices` (ToolDefs owns that tool;
 * it is deliberately NOT in [NAMES], so dispatch never routes it to
 * [execute] here): [normalizeArgs] translates its
 * task/context/subAgents arguments into goal/architecture/slices.
 */
object ExtraBuildTools {

    const val ANALYZE_PROJECT = "analyze_project"
    const val READ_MULTIPLE_FILES = "read_multiple_files"
    const val MULTI_REPLACE = "multi_replace"
    const val MOVE_FILE = "move_file"
    const val DELETE_DIR = "delete_dir"
    const val GENERATE_IMAGE = "generate_image"
    const val PLAN = "plan"

    /** Every canonical name this file implements. */
    val NAMES: Set<String> = setOf(
        ANALYZE_PROJECT, READ_MULTIPLE_FILES, MULTI_REPLACE,
        MOVE_FILE, DELETE_DIR, GENERATE_IMAGE, PLAN,
    )

    /** Site OmO handoff tool; alias of `delegate_slices`. */
    const val OMO_COORDINATE = "omo_coordinate"

    /** Site spellings accepted at dispatch, never advertised. */
    val ALIASES: Map<String, String> = mapOf(
        "multi_replace_file_content" to MULTI_REPLACE,
        "move" to MOVE_FILE,
        "generate_image_pollinations" to GENERATE_IMAGE,
        // Literal, not ToolDefs.DELEGATE_SLICES: ToolDefs folds
        // NAMES into its own init, so referencing it here would
        // make the two objects' initialisation circular.
        OMO_COORDINATE to "delegate_slices",
    )

    fun canonical(name: String): String = ALIASES[name] ?: name

    /**
     * Site (PascalCase) argument spellings -> canonical keys, per
     * tool. An aliased call usually carries aliased arguments too;
     * [normalizeArgs] renames them BEFORE the engine's argument
     * validation / confirmation gates, which only know the
     * canonical schema — otherwise `move` + `SourcePath` died as
     * "unknown argument" even after the name was canonicalised.
     */
    private val ARG_ALIASES: Map<String, Map<String, String>> = mapOf(
        ANALYZE_PROJECT to mapOf("TargetDirectory" to "path"),
        READ_MULTIPLE_FILES to mapOf("FilePaths" to "paths"),
        MULTI_REPLACE to mapOf(
            "TargetFile" to "path",
            "ReplacementChunks" to "replacements",
        ),
        MOVE_FILE to mapOf(
            "SourcePath" to "source_path",
            "DestinationPath" to "destination_path",
        ),
        DELETE_DIR to mapOf(
            "DirectoryPath" to "path",
            "Force" to "force",
        ),
        GENERATE_IMAGE to mapOf(
            "Prompt" to "prompt",
            "ImageName" to "path",
            "AspectRatio" to "aspect_ratio",
        ),
        PLAN to mapOf("goal" to "title"),
        // No delegate_slices entry: omo_coordinate translation
        // (task/context/subAgents) is not a one-key rename, so
        // normalizeDelegateArgs handles it separately.
    )

    /** Site sub-agent names -> app slice role ids. */
    private val OMO_ROLE_ALIASES: Map<String, String> = mapOf(
        "architect" to "planner",
        "executor" to "coder",
        "reviewer" to "reviewer",
        // Canonical role ids pass through as themselves.
        "planner" to "planner",
        "coder" to "coder",
        "research" to "research",
        "tester" to "tester",
    )

    /** Default OmO handoff when no subAgents are named. */
    private val OMO_DEFAULT_ROLES: List<String> =
        listOf("planner", "coder", "reviewer")

    /** Nested site spellings inside one multi_replace chunk. */
    private val CHUNK_ARG_ALIASES: Map<String, String> = mapOf(
        "TargetContent" to "old_text",
        "ReplacementContent" to "new_text",
        "AllowMultiple" to "replace_all",
    )

    /**
     * Rename site-spelled argument keys to canonical ones for
     * [name] (alias or canonical). A canonical key already present
     * wins and the site spelling is dropped, so a call carrying
     * both can never smuggle a second target past the gates that
     * read the canonical key. Non-extra tools pass through
     * unchanged. Unknown keys are kept (validation refuses them).
     */
    fun normalizeArgs(name: String, args: JsonValue.Obj): JsonValue.Obj {
        val tool = canonical(name)
        if (tool == "delegate_slices") {
            return normalizeDelegateArgs(args)
        }
        val aliases = ARG_ALIASES[tool] ?: return args
        if (args.entries.keys.none { it in aliases }) return args
        val out = LinkedHashMap<String, JsonValue>()
        // Canonical keys first so they win over an alias that
        // appears earlier in the model's object.
        for ((key, value) in args.entries) {
            if (key !in aliases) out[key] = value
        }
        for ((key, value) in args.entries) {
            val canonicalKey = aliases[key] ?: continue
            if (canonicalKey !in out) out[canonicalKey] = value
        }
        if (tool == MULTI_REPLACE) {
            val chunks = out["replacements"]?.asArray()?.items
            if (chunks != null) {
                out["replacements"] = JsonValue.Arr(
                    chunks.map { item ->
                        val obj = item.asObject() ?: return@map item
                        if (obj.entries.keys.none {
                                it in CHUNK_ARG_ALIASES
                            }
                        ) {
                            item
                        } else {
                            val chunkOut =
                                LinkedHashMap<String, JsonValue>()
                            for ((k, v) in obj.entries) {
                                if (k !in CHUNK_ARG_ALIASES) {
                                    chunkOut[k] = v
                                }
                            }
                            for ((k, v) in obj.entries) {
                                val ck = CHUNK_ARG_ALIASES[k]
                                    ?: continue
                                if (ck !in chunkOut) chunkOut[ck] = v
                            }
                            JsonValue.Obj(chunkOut)
                        }
                    },
                )
            }
        }
        return JsonValue.Obj(out)
    }

    /**
     * Translate a site `omo_coordinate` call
     * (`task`/`context`/`subAgents`) into the canonical
     * `delegate_slices` shape (`goal`/`architecture`/`slices`).
     * Also runs for a canonical `delegate_slices` call carrying
     * site-spelled keys. Rules, mirroring [normalizeArgs]:
     *  - Canonical keys win: a present `goal`/`architecture`/
     *    `slices` is kept verbatim and the site spelling dropped,
     *    so both-spellings calls can never smuggle a second goal
     *    or slice set past the gates that read the canonical keys.
     *  - `slices` is synthesised from `subAgents` only when the
     *    canonical key is absent: each named sub-agent becomes one
     *    slice (Architect->planner, Executor->coder,
     *    Reviewer->reviewer; canonical role ids pass through),
     *    chained with `depends_on` in handoff order. Absent or
     *    empty `subAgents` synthesises the default
     *    planner -> coder -> reviewer handoff.
     *  - Unknown is refused, never silently coerced: unknown
     *    top-level keys are kept (argument validation refuses
     *    them), an unknown sub-agent name becomes a slice with
     *    that raw role (validation refuses unknown roles), and a
     *    malformed `subAgents` (not an array of non-blank strings)
     *    is kept verbatim (validation refuses it with an
     *    actionable message). More than [MAX_SLICES] sub-agents
     *    is likewise kept verbatim and refused, never truncated:
     *    the size is checked BEFORE mapping/synthesising, so a
     *    huge model-supplied array cannot allocate an unbounded
     *    slice list (each with its own prompt) on this
     *    pre-dispatch path.
     *    This function must not throw: the loop-signature path
     *    calls it before dispatch, outside the tool-error handler.
     *  - A purely canonical call (no site keys) passes through
     *    unchanged.
     *
     * Synthesised slices carry no `files` (the site call names
     * none): planner/reviewer/research slices run as-is, while a
     * synthesised coder/tester slice is refused as a FAILED tool
     * call by argument validation, telling the coordinator to
     * re-issue `delegate_slices` with disjoint assigned files —
     * inventing a write set here would be worse.
     */
    private fun normalizeDelegateArgs(
        args: JsonValue.Obj,
    ): JsonValue.Obj {
        val siteKeys = setOf("task", "context", "subAgents")
        if (args.entries.keys.none { it in siteKeys }) return args
        val out = LinkedHashMap<String, JsonValue>()
        // Canonical (and unknown) keys first so they win.
        for ((key, value) in args.entries) {
            if (key !in siteKeys) out[key] = value
        }
        if ("goal" !in out) {
            args.entries["task"]?.let { out["goal"] = it }
        }
        if ("architecture" !in out) {
            args.entries["context"]?.let { out["architecture"] = it }
        }
        if ("slices" !in out) {
            val subAgents = args.entries["subAgents"]
            val names: List<String>? = when {
                subAgents == null -> OMO_DEFAULT_ROLES
                subAgents.asArray() == null -> null
                // Cap BEFORE allocating: >MAX_SLICES sub-agents
                // is refused verbatim (below), never mapped or
                // synthesised into an unbounded slice list and
                // never silently truncated to fit.
                subAgents.asArray()!!.items.size > MAX_SLICES -> null
                else -> {
                    val items = subAgents.asArray()!!.items
                    val strings = items.map {
                        it.asStringOrNull()?.trim()
                    }
                    if (strings.any { it.isNullOrBlank() }) {
                        null
                    } else if (strings.isEmpty()) {
                        OMO_DEFAULT_ROLES
                    } else {
                        strings.filterNotNull()
                    }
                }
            }
            if (names == null) {
                // Malformed or over the cap: keep verbatim (a
                // reference, no new allocation) for argument
                // validation to refuse as a failed call.
                out["subAgents"] = subAgents!!
            } else {
                out["slices"] = JsonValue.Arr(
                    synthesiseOmoSlices(
                        names,
                        out["goal"]?.asStringOrNull().orEmpty(),
                    ),
                )
            }
        }
        return JsonValue.Obj(out)
    }

    /** One chained slice per named sub-agent, in handoff order. */
    private fun synthesiseOmoSlices(
        names: List<String>,
        goal: String,
    ): List<JsonValue> {
        // Prompt excerpt only: the full goal rides in `goal`;
        // slice prompts are capped well below the goal cap.
        val goalExcerpt = goal.trim().take(1_200)
            .ifBlank { "(see the batch goal)" }
        val usedIds = HashSet<String>()
        var previousId: String? = null
        return names.map { raw ->
            val role = OMO_ROLE_ALIASES[raw.lowercase()] ?: raw
            val baseId = if (role in OMO_ROLE_ALIASES.values) {
                role
            } else {
                "slice"
            }
            var id = baseId
            var suffix = 2
            while (!usedIds.add(id)) {
                id = "$baseId-${suffix++}"
            }
            val (title, prompt, acceptance) = when (role) {
                "planner" -> Triple(
                    "Plan the work (Architect)",
                    "You are the Architect in an OmO handoff. " +
                        "Produce the plan for this task: " +
                        "architecture, file layout, contracts " +
                        "between parts, and the order of work. " +
                        "Task: $goalExcerpt",
                    "A concrete plan naming files, contracts " +
                        "and work order.",
                )
                "coder" -> Triple(
                    "Implement the plan (Executor)",
                    "You are the Executor in an OmO handoff. " +
                        "Implement the task following the " +
                        "planner's plan in your dependency " +
                        "context, writing only your assigned " +
                        "files. Task: $goalExcerpt",
                    "Assigned files implement the plan and " +
                        "match its contracts.",
                )
                "reviewer" -> Triple(
                    "Review the result (Reviewer)",
                    "You are the Reviewer in an OmO handoff. " +
                        "Review the preceding slices' results " +
                        "against the task: correctness, " +
                        "edge cases and gaps. Report findings; " +
                        "do not rewrite files. Task: $goalExcerpt",
                    "A verdict with concrete findings, or an " +
                        "explicit pass.",
                )
                "tester" -> Triple(
                    "Verify the result (Tester)",
                    "You are the Tester in an OmO handoff. " +
                        "Verify the preceding slices' results " +
                        "against the task and report what " +
                        "passes and what fails. Task: $goalExcerpt",
                    "A pass/fail verdict per acceptance point.",
                )
                "research" -> Triple(
                    "Research the task",
                    "You are the Researcher in an OmO " +
                        "handoff. Investigate what the task " +
                        "needs and report concrete findings. " +
                        "Task: $goalExcerpt",
                    "Concrete findings the next slice can " +
                        "build on.",
                )
                else -> Triple(
                    "Coordinate sub-agent",
                    "Carry out your part of this task: " +
                        goalExcerpt,
                    "Your part of the task is done and " +
                        "summarised.",
                )
            }
            val slice = LinkedHashMap<String, JsonValue>()
            slice["id"] = JsonValue.Str(id)
            slice["role"] = JsonValue.Str(role)
            slice["title"] = JsonValue.Str(title)
            slice["prompt"] = JsonValue.Str(prompt)
            slice["acceptance"] = JsonValue.Str(acceptance)
            previousId?.let {
                slice["depends_on"] = JsonValue.Arr(
                    listOf(JsonValue.Str(it)),
                )
            }
            previousId = id
            JsonValue.Obj(slice)
        }
    }

    /** Pure reads of project files (private-data reads, no writes). */
    val READ_ONLY_TOOLS: Set<String> = setOf(ANALYZE_PROJECT, READ_MULTIPLE_FILES)

    /** Tools that change project files; a repeat must not run twice. */
    val SIDE_EFFECTING_TOOLS: Set<String> = setOf(
        MULTI_REPLACE, MOVE_FILE, DELETE_DIR, GENERATE_IMAGE,
    )

    /** Reads whose results must arm the exfiltration gate (H2). */
    val PRIVATE_READ_TOOLS: Set<String> = READ_ONLY_TOOLS

    /** Top-level argument keys each canonical tool accepts. */
    val ARG_KEYS: Map<String, Set<String>> = mapOf(
        ANALYZE_PROJECT to setOf("path"),
        READ_MULTIPLE_FILES to setOf("paths", "offset", "limit"),
        MULTI_REPLACE to setOf("path", "replacements"),
        MOVE_FILE to setOf("source_path", "destination_path", "overwrite"),
        DELETE_DIR to setOf("path", "force"),
        GENERATE_IMAGE to setOf(
            "prompt", "path", "width", "height", "aspect_ratio",
            "seed", "overwrite",
        ),
        PLAN to setOf("title", "steps"),
    )

    /**
     * Executor-accepted keys: canonical plus the site's PascalCase
     * spellings, so an aliased call with site arguments still works.
     */
    private val ACCEPTED_ARG_KEYS: Map<String, Set<String>> = mapOf(
        ANALYZE_PROJECT to setOf("path", "TargetDirectory"),
        READ_MULTIPLE_FILES to setOf("paths", "FilePaths", "offset", "limit"),
        MULTI_REPLACE to setOf(
            "path", "TargetFile", "replacements", "ReplacementChunks",
            "instruction", "Instruction", "description", "Description",
        ),
        MOVE_FILE to setOf(
            "source_path", "SourcePath", "destination_path",
            "DestinationPath", "overwrite",
        ),
        DELETE_DIR to setOf("path", "DirectoryPath", "force", "Force"),
        GENERATE_IMAGE to setOf(
            "prompt", "Prompt", "path", "ImageName", "width", "height",
            "aspect_ratio", "AspectRatio", "seed", "overwrite",
        ),
        PLAN to setOf("title", "goal", "steps"),
    )

    const val MAX_READ_MULTIPLE_FILES = 10
    const val MAX_MULTI_REPLACE_CHUNKS = 20
    const val MAX_PLAN_STEPS = 20
    const val MAX_PLAN_STEP_CHARS = 500
    const val MAX_IMAGE_PROMPT_CHARS = 1_000
    const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
    const val MIN_IMAGE_DIMENSION = 64
    const val MAX_IMAGE_DIMENSION = 1_024

    /** Result budget for one read_multiple_files call, before the engine cap. */
    private const val MAX_READ_MULTIPLE_CHARS = 24_000
    private const val MAX_ANALYZE_FILES_LISTED = 60

    /**
     * Names to advertise per mode (merge into ToolDefs.allowedNames).
     * CODER and GENERAL get everything (Slice B parity: GENERAL is
     * a full agent, not read-only — confirmation/fence policy in
     * [requiresConfirmation] is unchanged); IMAGE may generate
     * (its whole point) plus read/plan; SEARCH gets only `plan`
     * (no private project reads).
     */
    fun allowedNames(mode: AgentMode): Set<String> = when (mode) {
        AgentMode.CODER, AgentMode.GENERAL -> NAMES
        AgentMode.IMAGE -> READ_ONLY_TOOLS + setOf(GENERATE_IMAGE, PLAN)
        AgentMode.SEARCH -> setOf(PLAN)
    }

    /**
     * Confirmation policy (mirrored in ToolDefs.requiresConfirmation;
     * owner order: NO confirmation cards except delete/destructive).
     * Only delete_dir and a move_file that overwrites an existing
     * destination card ([writeTargetExists] is the engine's probe
     * of the destination; overwrite=true onto a missing
     * destination deletes nothing and never cards). multi_replace
     * (incl. secret/executable
     * paths) and generate_image (incl. overwrite, gated
     * destination, long prompt after a private read) run straight
     * through; the executor's secret-path refusals stay intact.
     * [privateDataRead]/[outboundCharsBefore] are kept for
     * call-site compatibility and no longer gate.
     */
    fun requiresConfirmation(
        name: String,
        args: JsonValue.Obj,
        writeTargetExists: Boolean = false,
        privateDataRead: Boolean = false,
        outboundCharsBefore: Int = 0,
    ): Boolean = when (canonical(name)) {
        DELETE_DIR -> true
        MOVE_FILE ->
            args.optBoolean("overwrite", false) && writeTargetExists
        else -> false
    }

    /** Characters one call could carry off-device (the image prompt). */
    fun outboundChars(name: String, args: JsonValue.Obj): Int =
        if (canonical(name) == GENERATE_IMAGE) {
            promptOf(args).length
        } else {
            0
        }

    /** Same thresholds/budget as ToolDefs.isExfilRisk for web calls. */
    fun isExfilRisk(
        name: String,
        args: JsonValue.Obj,
        outboundCharsBefore: Int = 0,
    ): Boolean {
        val chars = outboundChars(name, args)
        if (chars == 0) return false
        return chars > 80 ||
            outboundCharsBefore + chars > ToolDefs.EXFIL_OUTBOUND_BUDGET_CHARS
    }

    // ------------------------------------------------------------ schemas

    fun toolDefs(): List<ToolDef> = listOf(
        tool(
            ANALYZE_PROJECT,
            "Inspect the project in one call: file counts by type, " +
                "detected stack, package.json name/scripts/dependency " +
                "names, entry files and the file tree. Use this first " +
                "on an existing project instead of listing and reading " +
                "files one by one. Secret files are never shown.",
            props(
                "path" to str(
                    "Project-relative folder to analyze. Default: project root.",
                    512,
                ),
            ),
        ),
        tool(
            READ_MULTIPLE_FILES,
            "Read up to $MAX_READ_MULTIPLE_FILES text files in one " +
                "call (cross-file context before an edit). Each file " +
                "is returned under its own header; a missing or " +
                "secret file is reported inline and does not fail " +
                "the others.",
            props(
                "paths" to mapOf(
                    "type" to "array",
                    "description" to "Project-relative file paths, " +
                        "1-$MAX_READ_MULTIPLE_FILES.",
                    "minItems" to 1,
                    "maxItems" to MAX_READ_MULTIPLE_FILES,
                    "items" to mapOf("type" to "string", "maxLength" to 512),
                ),
                "offset" to int(
                    "First line to return per file, 1-based. Default 1.",
                    1, 1_000_000,
                ),
                "limit" to int(
                    "Maximum lines per file. Default 200.",
                    1, ProjectFiles.MAX_READ_LINES,
                ),
            ),
            required = listOf("paths"),
        ),
        tool(
            MULTI_REPLACE,
            "Apply several exact-text replacements to ONE file in a " +
                "single call. All-or-nothing: every replacement is " +
                "validated first (old_text must occur exactly once " +
                "unless replace_all is true), and if any chunk fails " +
                "the file is left unchanged. Chunks apply in order, " +
                "so a later chunk sees earlier chunks' output.",
            props(
                "path" to str("Project-relative file path.", 512),
                "replacements" to mapOf(
                    "type" to "array",
                    "description" to "1-$MAX_MULTI_REPLACE_CHUNKS " +
                        "replacements, applied in order.",
                    "minItems" to 1,
                    "maxItems" to MAX_MULTI_REPLACE_CHUNKS,
                    "items" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "old_text" to str(
                                "Exact existing text to replace.",
                                512_000,
                            ),
                            "new_text" to str(
                                "Replacement text.",
                                512_000,
                            ),
                            "replace_all" to bool(
                                "Replace every occurrence. Default false.",
                            ),
                        ),
                        "required" to listOf("old_text", "new_text"),
                        "additionalProperties" to false,
                    ),
                ),
            ),
            required = listOf("path", "replacements"),
        ),
        tool(
            MOVE_FILE,
            "Move or rename a file or folder inside the project, " +
                "creating destination folders as needed. Refuses the " +
                "project root, secret paths, moving a folder into " +
                "itself, and overwriting unless overwrite=true " +
                "(file onto file only).",
            props(
                "source_path" to str("Existing project-relative path.", 512),
                "destination_path" to str("New project-relative path.", 512),
                "overwrite" to bool(
                    "Replace an existing destination FILE. Default false.",
                ),
            ),
            required = listOf("source_path", "destination_path"),
        ),
        tool(
            DELETE_DIR,
            "Delete a folder from the project. A non-empty folder " +
                "requires force=true. Refuses the project root and " +
                "any folder containing secret files. The user is " +
                "asked to confirm before anything is deleted.",
            props(
                "path" to str("Project-relative folder to delete.", 512),
                "force" to bool(
                    "Delete the folder and all its contents. Default false.",
                ),
            ),
            required = listOf("path"),
        ),
        tool(
            GENERATE_IMAGE,
            "Generate one image with Pollinations (free, no API " +
                "key, Flux model) and save it into the project, " +
                "default public/generated/. The prompt is sent to " +
                "Pollinations — never put secrets or private file " +
                "content in it. Returns the saved project path to " +
                "reference from the site code. Generation can take " +
                "a minute; do not call it in a loop.",
            props(
                "prompt" to str(
                    "Image prompt, at most $MAX_IMAGE_PROMPT_CHARS characters.",
                    MAX_IMAGE_PROMPT_CHARS,
                ),
                "path" to str(
                    "Where to save it (.png/.jpg/.webp), e.g. " +
                        "\"public/generated/hero.png\". Default: a " +
                        "timestamped file under public/generated/.",
                    512,
                ),
                "width" to int(
                    "Width in px, $MIN_IMAGE_DIMENSION-" +
                        "$MAX_IMAGE_DIMENSION. Default from aspect_ratio.",
                    MIN_IMAGE_DIMENSION, MAX_IMAGE_DIMENSION,
                ),
                "height" to int(
                    "Height in px, $MIN_IMAGE_DIMENSION-" +
                        "$MAX_IMAGE_DIMENSION. Default from aspect_ratio.",
                    MIN_IMAGE_DIMENSION, MAX_IMAGE_DIMENSION,
                ),
                "aspect_ratio" to mapOf(
                    "type" to "string",
                    "enum" to listOf("1:1", "16:9", "4:3", "9:16", "3:4"),
                    "description" to "Aspect ratio when width/height " +
                        "are omitted. Default 1:1.",
                ),
                "seed" to int(
                    "Optional seed for a reproducible image.",
                    0, Int.MAX_VALUE,
                ),
                "overwrite" to bool(
                    "Replace the destination file if it exists. Default false.",
                ),
            ),
            required = listOf("prompt"),
        ),
        tool(
            PLAN,
            "Record or update the step-by-step implementation plan " +
                "for a complex task BEFORE writing files, and again " +
                "when the plan changes. Steps are shown to the user; " +
                "keep them short and concrete (files, order, " +
                "verification). This does not write project files.",
            props(
                "title" to str("Optional one-line plan title.", 200),
                "steps" to mapOf(
                    "type" to "array",
                    "description" to "1-$MAX_PLAN_STEPS steps, in order.",
                    "minItems" to 1,
                    "maxItems" to MAX_PLAN_STEPS,
                    "items" to mapOf(
                        "anyOf" to listOf(
                            mapOf(
                                "type" to "string",
                                "maxLength" to MAX_PLAN_STEP_CHARS,
                            ),
                            mapOf(
                                "type" to "object",
                                "properties" to mapOf(
                                    "text" to str(
                                        "Step text.",
                                        MAX_PLAN_STEP_CHARS,
                                    ),
                                    "status" to mapOf(
                                        "type" to "string",
                                        "enum" to listOf(
                                            "pending",
                                            "in_progress",
                                            "completed",
                                        ),
                                    ),
                                ),
                                "required" to listOf("text"),
                                "additionalProperties" to false,
                            ),
                        ),
                    ),
                ),
            ),
            required = listOf("steps"),
        ),
    )

    // ----------------------------------------------------------- executor

    /**
     * Execute one call; returns tool-result text for the model and
     * throws [ProjectFileException] with a showable message on
     * failure (same contract as the engine's file tools).
     * [planSink] receives each accepted plan for persistence/UI;
     * [imageFetcher] and [nowMs] are test seams.
     * [overwriteApproved] is the engine's card approval for this
     * exact call (never model-supplied): move_file may replace
     * an existing destination only when it is true, so a
     * destination that appeared after the engine's card-free
     * probe is refused at move time (slice C TOCTOU).
     */
    suspend fun execute(
        files: ProjectFiles,
        name: String,
        args: JsonValue.Obj,
        planSink: ((title: String?, steps: List<ExtraPlanStep>) -> Unit)? = null,
        imageFetcher: ExtraImageFetcher = PollinationsImageFetcher,
        nowMs: Long = System.currentTimeMillis(),
        overwriteApproved: Boolean = false,
    ): String {
        val tool = canonical(name)
        if (tool !in NAMES) {
            throw ProjectFileException("Unknown tool: $name")
        }
        val unknown = args.keys - (ACCEPTED_ARG_KEYS[tool] ?: emptySet())
        if (unknown.isNotEmpty()) {
            throw ProjectFileException(
                "$tool got unknown argument(s): " +
                    unknown.sorted().joinToString(", ") +
                    ". Accepted: " +
                    (ARG_KEYS[tool] ?: emptySet()).sorted().joinToString(", "),
            )
        }
        return when (tool) {
            ANALYZE_PROJECT -> withContext(Dispatchers.IO) {
                analyzeProject(files, args)
            }
            READ_MULTIPLE_FILES -> withContext(Dispatchers.IO) {
                readMultipleFiles(files, args)
            }
            MULTI_REPLACE -> withContext(Dispatchers.IO) {
                synchronized(lockFor(files)) { multiReplace(files, args) }
            }
            MOVE_FILE -> withContext(Dispatchers.IO) {
                synchronized(lockFor(files)) {
                    moveFile(files, args, overwriteApproved)
                }
            }
            DELETE_DIR -> withContext(Dispatchers.IO) {
                synchronized(lockFor(files)) { deleteDir(files, args) }
            }
            GENERATE_IMAGE -> generateImage(files, args, imageFetcher, nowMs)
            PLAN -> plan(args, planSink)
            else -> throw ProjectFileException("Unknown tool: $name")
        }
    }

    /** One lock per canonical project root, process-wide. */
    private fun lockFor(files: ProjectFiles): Any = files.root.path.intern()

    // ------------------------------------------------------- analyze

    private fun analyzeProject(files: ProjectFiles, args: JsonValue.Obj): String {
        val path = stringArg(args, "path", "TargetDirectory")
            ?.ifBlank { "." } ?: "."
        val info = files.info(path)
            ?: throw ProjectFileException("No such folder: $path")
        if (!info.isDirectory && path != ".") {
            throw ProjectFileException(
                "$path is a file; analyze_project takes a folder.",
            )
        }
        val listed = files.listWithTruncation(
            path = path,
            recursive = true,
            maxEntries = ProjectFiles.MAX_LIST_ENTRIES,
        )
        val entries = listed.entries
        val fileEntries = entries.filter { !it.isDirectory }
        val dirEntries = entries.filter { it.isDirectory }
        val totalBytes = fileEntries.sumOf { it.sizeBytes }
        val byExtension = fileEntries
            .groupingBy {
                it.path.substringAfterLast('.', "")
                    .lowercase().ifEmpty { "(none)" }
            }
            .eachCount()
            .entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }
                .thenBy { it.key })
        val baseSegments = path.trim().replace('\\', '/')
            .split('/').filter { it.isNotEmpty() && it != "." }
        val base = if (baseSegments.isEmpty()) {
            ""
        } else {
            baseSegments.joinToString("/") + "/"
        }
        val pkg = readPackageJson(files, base + "package.json")
        // Tailwind/React via CDN (the app scaffold's pipeline)
        // leaves no dependency or config trace; without this
        // analyze reported "no Tailwind" and the model added
        // a second pipeline on top of the working CDN.
        val indexHtml = runCatching {
            readTextGuarded(files, base + "index.html")
        }.getOrDefault("")
        val stack = detectStack(entries.map { it.path }, pkg, indexHtml)
        val entryCandidates = listOf(
            "index.html", "src/main.tsx", "src/main.ts", "src/main.jsx",
            "src/main.js", "src/App.tsx", "src/App.jsx", "src/index.tsx",
            "src/index.js", "main.py", "app.py", "index.php",
        )
        val present = entries.map { it.path }.toSet()
        val entryFiles = entryCandidates
            .map { base + it }
            .filter { it in present }
        val largest = fileEntries
            .sortedByDescending { it.sizeBytes }
            .take(5)
            .filter { it.sizeBytes > 0 }

        return buildString {
            append("# Project analysis: ")
            append(if (path == ".") "(project root)" else path)
            append('\n')
            append("Files: ").append(fileEntries.size)
            append(", folders: ").append(dirEntries.size)
            append(", total size: ").append(totalBytes).append(" bytes")
            if (listed.truncated) {
                append(" (listing truncated at ")
                append(entries.size).append(" entries; counts are partial)")
            }
            append('\n')
            if (stack.isNotEmpty()) {
                append("Stack: ").append(stack.joinToString(", ")).append('\n')
            }
            if (byExtension.isNotEmpty()) {
                append("By type: ")
                append(
                    byExtension.take(12).joinToString(", ") {
                        ".${it.key} x${it.value}"
                    },
                )
                append('\n')
            }
            if (pkg != null && pkg.invalid) {
                append(
                    "package.json: present but invalid/unreadable " +
                        "(not valid JSON or too large) — fix it, " +
                        "do not assume there is none\n",
                )
            } else if (pkg != null) {
                append("package.json")
                pkg.name?.let { append(" name=").append(it) }
                append('\n')
                if (pkg.scripts.isNotEmpty()) {
                    append("  scripts: ")
                    append(pkg.scripts.joinToString(", "))
                    append('\n')
                }
                if (pkg.dependencies.isNotEmpty()) {
                    append("  dependencies: ")
                    append(pkg.dependencies.joinToString(", "))
                    append('\n')
                }
                if (pkg.devDependencies.isNotEmpty()) {
                    append("  devDependencies: ")
                    append(pkg.devDependencies.joinToString(", "))
                    append('\n')
                }
            } else if (fileEntries.isNotEmpty()) {
                append("package.json: none\n")
            }
            if (entryFiles.isNotEmpty()) {
                append("Entry files: ")
                append(entryFiles.joinToString(", "))
                append('\n')
            }
            if (largest.isNotEmpty()) {
                append("Largest files: ")
                append(
                    largest.joinToString(", ") {
                        "${it.path} (${it.sizeBytes} B)"
                    },
                )
                append('\n')
            }
            if (entries.isEmpty()) {
                append("(empty project — nothing written yet)")
            } else {
                append("Tree (").append(entries.size).append(" entries")
                if (entries.size > MAX_ANALYZE_FILES_LISTED) {
                    append(", first ").append(MAX_ANALYZE_FILES_LISTED)
                    append(" shown; use list_files for the rest")
                }
                append("):\n")
                for (entry in entries.take(MAX_ANALYZE_FILES_LISTED)) {
                    append(entry.path)
                    if (entry.isDirectory) append('/')
                    append('\n')
                }
                if (entries.size > MAX_ANALYZE_FILES_LISTED) {
                    append("# … ")
                    append(entries.size - MAX_ANALYZE_FILES_LISTED)
                    append(" more entries")
                }
            }
        }.trimEnd()
    }

    private data class PackageSummary(
        val name: String?,
        val scripts: List<String>,
        val dependencies: List<String>,
        val devDependencies: List<String>,
        val invalid: Boolean = false,
    )

    /**
     * package.json summary: script and dependency NAMES only.
     * Dependency values can be private registry/git URLs carrying
     * tokens, so they never reach the model from here.
     */
    private fun readPackageJson(
        files: ProjectFiles,
        path: String,
    ): PackageSummary? {
        val text = runCatching { readTextGuarded(files, path) }.getOrNull()
        if (text == null) {
            // Absent vs present-but-unreadable are different
            // diagnoses; "package.json: none" for a corrupt
            // manifest sent the model to recreate it blind.
            return if (files.info(path) != null) {
                PackageSummary(null, emptyList(), emptyList(),
                    emptyList(), invalid = true)
            } else {
                null
            }
        }
        val root = Json.parseOrNull(text)?.asObject()
            ?: return PackageSummary(
                null, emptyList(), emptyList(), emptyList(),
                invalid = true,
            )
        fun keysOf(key: String): List<String> =
            root[key]?.asObject()?.keys?.sorted()?.take(60) ?: emptyList()
        return PackageSummary(
            name = root.optString("name").takeIf { it.isNotBlank() }
                ?.take(100),
            scripts = keysOf("scripts"),
            dependencies = keysOf("dependencies"),
            devDependencies = keysOf("devDependencies"),
        )
    }

    private fun detectStack(
        paths: List<String>,
        pkg: PackageSummary?,
        indexHtml: String = "",
    ): List<String> {
        val deps = ((pkg?.dependencies ?: emptyList()) +
            (pkg?.devDependencies ?: emptyList())).toSet()
        val names = paths.map { it.substringAfterLast('/') }.toSet()
        val stack = ArrayList<String>()
        fun add(label: String, condition: Boolean) {
            if (condition) stack.add(label)
        }
        add("React", "react" in deps || paths.any { it.endsWith(".tsx") || it.endsWith(".jsx") })
        add("TypeScript", "typescript" in deps || paths.any { it.endsWith(".ts") || it.endsWith(".tsx") })
        add("Vite", "vite" in deps || names.any { it.startsWith("vite.config.") })
        add("Next.js", "next" in deps)
        add("Vue", "vue" in deps || paths.any { it.endsWith(".vue") })
        add(
            "Tailwind CSS",
            "tailwindcss" in deps ||
                names.any { it.startsWith("tailwind.config.") } ||
                "cdn.tailwindcss.com" in indexHtml ||
                "@tailwindcss/browser" in indexHtml,
        )
        add("Firebase", "firebase" in deps || "firebase.json" in names)
        add("Express", "express" in deps)
        add("Node.js", pkg != null && !pkg.invalid)
        add("PHP", paths.any { it.endsWith(".php") })
        add("Python", paths.any { it.endsWith(".py") })
        add("Static HTML", pkg == null && paths.any { it.endsWith(".html") })
        return stack
    }

    // ------------------------------------------------- read_multiple

    private fun readMultipleFiles(
        files: ProjectFiles,
        args: JsonValue.Obj,
    ): String {
        val rawPaths = (args["paths"] ?: args["FilePaths"])?.asArray()?.items
            ?: throw ProjectFileException(
                "read_multiple_files needs a paths array.",
            )
        if (rawPaths.isEmpty() || rawPaths.size > MAX_READ_MULTIPLE_FILES) {
            throw ProjectFileException(
                "read_multiple_files takes 1-$MAX_READ_MULTIPLE_FILES " +
                    "paths, got ${rawPaths.size}.",
            )
        }
        val paths = rawPaths.map { item ->
            item.asStringOrNull()?.takeIf { it.isNotBlank() }
                ?: throw ProjectFileException(
                    "read_multiple_files paths must be non-empty strings.",
                )
        }
        val offset = strictInt(args, "offset", 1).coerceAtLeast(1)
        val limit = strictInt(args, "limit", 200)
            .coerceIn(1, ProjectFiles.MAX_READ_LINES)
        val seen = HashSet<String>()
        val out = StringBuilder()
        var first = true
        for (path in paths) {
            if (!first) out.append("\n\n")
            first = false
            if (!seen.add(path)) {
                out.append("=== ").append(path)
                out.append(" ===\n(duplicate path, skipped)")
                continue
            }
            out.append("=== ").append(path).append(" ===\n")
            // Per-file failure is inline (site parity): one bad path
            // must not lose the other files' context. Secret refusal
            // text comes from ProjectFiles and names only the path
            // the model itself supplied.
            val body = try {
                files.read(path, offset = offset, limit = limit)
            } catch (e: ProjectFileException) {
                "Error: ${e.message}"
            }
            val remaining = MAX_READ_MULTIPLE_CHARS - out.length
            if (body.length > remaining) {
                out.append(body.take(remaining.coerceAtLeast(0)))
                out.append(
                    "\n# … read_multiple_files result truncated at " +
                        "$MAX_READ_MULTIPLE_CHARS chars; read the rest " +
                        "with read_file offset/limit.",
                )
                break
            }
            out.append(body)
        }
        return out.toString()
    }

    // ------------------------------------------------- multi_replace

    private fun multiReplace(files: ProjectFiles, args: JsonValue.Obj): String {
        val path = stringArg(args, "path", "TargetFile")
            ?.takeIf { it.isNotBlank() }
            ?: throw ProjectFileException("multi_replace needs a path.")
        val rawChunks = (args["replacements"] ?: args["ReplacementChunks"])
            ?.asArray()?.items
            ?: throw ProjectFileException(
                "multi_replace needs a replacements array.",
            )
        if (rawChunks.isEmpty() || rawChunks.size > MAX_MULTI_REPLACE_CHUNKS) {
            throw ProjectFileException(
                "multi_replace takes 1-$MAX_MULTI_REPLACE_CHUNKS " +
                    "replacements, got ${rawChunks.size}.",
            )
        }
        data class Chunk(val oldText: String, val newText: String, val all: Boolean)
        val chunks = rawChunks.mapIndexed { index, item ->
            val obj = item.asObject()
                ?: throw ProjectFileException(
                    "multi_replace replacement ${index + 1} must be an object.",
                )
            val oldText = stringArg(obj, "old_text", "TargetContent")
                ?: throw ProjectFileException(
                    "multi_replace replacement ${index + 1} needs old_text.",
                )
            if (oldText.isEmpty()) {
                throw ProjectFileException(
                    "multi_replace replacement ${index + 1}: " +
                        "old_text must not be empty.",
                )
            }
            val newText = stringArg(obj, "new_text", "ReplacementContent")
                ?: throw ProjectFileException(
                    "multi_replace replacement ${index + 1} needs new_text.",
                )
            Chunk(
                oldText = oldText,
                newText = newText,
                all = strictBoolean(obj, "replace_all", false) ||
                    strictBoolean(obj, "AllowMultiple", false),
            )
        }
        // Validate + apply against the in-memory copy; the single
        // write at the end (through ProjectFiles, with its secret /
        // quota / atomic-rename guards) is the only disk change, so
        // any failing chunk leaves the file byte-identical.
        var content = readTextGuarded(files, path)
        var totalReplaced = 0
        for ((index, chunk) in chunks.withIndex()) {
            // CRLF file + LF old_text never matches (same fix
            // as ProjectFiles.edit): convert the chunk to the
            // file's line endings, preserving CRLF on disk.
            var oldText = chunk.oldText
            var newText = chunk.newText
            if (oldText !in content && "\r\n" in content &&
                '\n' in oldText && "\r\n" !in oldText
            ) {
                oldText = oldText.replace("\n", "\r\n")
                newText = newText.replace("\r\n", "\n")
                    .replace("\n", "\r\n")
            }
            val occurrences = countOccurrences(content, oldText)
            if (occurrences == 0) {
                throw ProjectFileException(
                    "multi_replace replacement ${index + 1}: old_text " +
                        "not found in $path; no changes were written. " +
                        "Read the file and copy the exact text.",
                )
            }
            if (occurrences > 1 && !chunk.all) {
                throw ProjectFileException(
                    "multi_replace replacement ${index + 1}: old_text " +
                        "occurs $occurrences times in $path; add " +
                        "surrounding context or set replace_all=true. " +
                        "No changes were written.",
                )
            }
            // OOM cap, checked BEFORE allocating the result:
            // replace_all amplifies by occurrence count, so a
            // 512 KB file of one repeated char plus a large
            // new_text would build a hundreds-of-MB string and
            // die before ProjectFiles.write's size check ever
            // runs. Projected length is exact (countOccurrences
            // is non-overlapping, like String.replace); Long math
            // because occurrences x length overflows Int. Capping
            // chars at MAX_WRITE_BYTES loses nothing writable —
            // UTF-8 encodes every char to at least one byte, so
            // a longer result could never pass write() anyway —
            // and it bounds every intermediate chunk, so later
            // chunks cannot amplify an already-huge string.
            val replaced = if (chunk.all) occurrences else 1
            val projectedChars = content.length.toLong() +
                replaced.toLong() * (newText.length - oldText.length)
            if (projectedChars > ProjectFiles.MAX_WRITE_BYTES) {
                throw ProjectFileException(
                    "multi_replace replacement ${index + 1}: " +
                        "replacing $replaced occurrence(s) in $path " +
                        "would grow the file to $projectedChars " +
                        "chars (limit ${ProjectFiles.MAX_WRITE_BYTES}); " +
                        "no changes were written. Shorten new_text " +
                        "or use a more specific old_text so fewer " +
                        "occurrences match.",
                )
            }
            content = if (chunk.all) {
                content.replace(oldText, newText)
            } else {
                content.replaceFirst(oldText, newText)
            }
            totalReplaced += if (chunk.all) occurrences else 1
        }
        val info = files.write(path, content)
        return "Edited ${info.path}: applied ${chunks.size} " +
            "replacement(s), $totalReplaced occurrence(s) changed " +
            "(${info.sizeBytes} bytes)."
    }

    // ------------------------------------------------------- move

    private fun moveFile(
        files: ProjectFiles,
        args: JsonValue.Obj,
        overwriteApproved: Boolean,
    ): String {
        val source = stringArg(args, "source_path", "SourcePath")
            ?.takeIf { it.isNotBlank() }
            ?: throw ProjectFileException("move_file needs source_path.")
        val destination = stringArg(
            args, "destination_path", "DestinationPath",
        )?.takeIf { it.isNotBlank() }
            ?: throw ProjectFileException("move_file needs destination_path.")
        val overwrite = strictBoolean(args, "overwrite", false)

        val sourceFile = files.resolve(source)
        refuseSecret(files, source, sourceFile)
        refuseSymlinkComponents(files, source)
        if (!sourceFile.exists()) {
            throw ProjectFileException("No such path: $source")
        }
        val destFile = files.resolve(destination)
        refuseSecret(files, destination, destFile)
        refuseSymlinkComponents(files, destination)
        val sourceRel = files.relative(sourceFile)
        val destRel = files.relative(destFile)
        if (sourceRel == destRel) {
            throw ProjectFileException(
                "source_path and destination_path are the same: $source",
            )
        }
        if (sourceFile.isDirectory &&
            destFile.path.startsWith(sourceFile.path + File.separator)
        ) {
            throw ProjectFileException(
                "Cannot move a folder into itself: $source -> $destination",
            )
        }
        if (sourceFile.isDirectory && treeContainsSecret(files, sourceFile)) {
            throw ProjectFileException(
                "Access to secret files (.env, key and credentials " +
                    "files) is not allowed: $source",
            )
        }
        val destLexical = lexicalFile(files, destination)
        val destExists = Files.exists(
            destLexical.toPath(), LinkOption.NOFOLLOW_LINKS,
        )
        if (destExists && !overwrite) {
            throw ProjectFileException(
                "Destination already exists: $destination " +
                    "(pass overwrite=true to replace a file).",
            )
        }
        if (destExists && (sourceFile.isDirectory || destFile.isDirectory)) {
            throw ProjectFileException(
                "overwrite only replaces a file with a file: $destination",
            )
        }
        if (destExists && overwrite && !overwriteApproved) {
            // Slice C TOCTOU: overwrite=true ran card-free only
            // because the destination was absent at the engine's
            // probe; it exists now, so replacing it was never
            // approved. Refuse; a re-issue cards for real.
            throw ProjectFileException(
                "Move NOT run: destination already exists: " +
                    "$destination. It appeared after it was " +
                    "checked, so replacing it was never approved; " +
                    "re-issue move_file so the user can approve " +
                    "the overwrite.",
            )
        }
        val parent = destFile.parentFile
            ?: throw ProjectFileException(
                "Cannot move to the project root itself: $destination",
            )
        if (!parent.exists() && !parent.mkdirs()) {
            throw ProjectFileException(
                "Could not create folder ${files.relative(parent)}",
            )
        }
        // Re-resolve after mkdirs (symlink race), same discipline as
        // ProjectFiles.write.
        val checkedDest = files.resolve(destination)
        refuseSecret(files, destination, checkedDest)
        refuseSymlinkComponents(files, destination)
        try {
            if (overwrite && overwriteApproved) {
                // Card-approved replacement. REPLACE_EXISTING
                // also covers a destination that (re)appeared
                // after the probe above: the user approved
                // replacing whatever sits there.
                Files.move(
                    sourceFile.toPath(), checkedDest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } else {
                // Unapproved: non-replacing move only. No
                // ATOMIC_MOVE — a POSIX rename replaces an
                // existing target silently, which would reopen
                // the race this branch exists to close. If the
                // destination appears between the probe above
                // and here, Files.move refuses with
                // FileAlreadyExistsException instead of
                // clobbering it.
                Files.move(sourceFile.toPath(), checkedDest.toPath())
            }
        } catch (e: FileAlreadyExistsException) {
            throw ProjectFileException(
                "Move NOT run: destination already exists: " +
                    "$destination. It appeared after it was " +
                    "checked, so replacing it was never approved; " +
                    "re-issue move_file so the user can approve " +
                    "the overwrite.",
            )
        } catch (e: IOException) {
            throw ProjectFileException(
                "Move failed for $source -> $destination: ${e.message}",
            )
        }
        return "Moved $sourceRel -> $destRel."
    }

    /**
     * True when the tree under [dir] contains a secret-named entry
     * (or a symlink whose canonical target is secret / outside).
     * Symlinks are never descended into; unreadable folders and
     * oversized trees fail closed. Mirrors ProjectFiles' delete
     * guard so move cannot launder a secret into a new name.
     */
    private fun treeContainsSecret(files: ProjectFiles, dir: File): Boolean {
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        var visited = 0
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = ArrayList<File>()
            val readOk = runCatching {
                Files.newDirectoryStream(current.toPath()).use { stream ->
                    for (path in stream) {
                        children.add(path.toFile())
                        if (children.size > ProjectFiles.MAX_TREE_NODES) break
                    }
                }
            }.isSuccess
            if (!readOk) return true
            for (child in children) {
                if (++visited > ProjectFiles.MAX_TREE_NODES) return true
                val rel = child.path.removePrefix(files.root.path)
                    .trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                if (ProjectFiles.isSecretPath(rel) ||
                    ProjectFiles.isSecretPath(child.name)
                ) {
                    return true
                }
                if (Files.isSymbolicLink(child.toPath())) {
                    val canonical = child.canonicalFile
                    if (!canonical.path.startsWith(
                            files.root.path + File.separator,
                        ) ||
                        ProjectFiles.isSecretPath(files.relative(canonical))
                    ) {
                        return true
                    }
                } else if (child.isDirectory) {
                    stack.addLast(child)
                }
            }
        }
        return false
    }

    // --------------------------------------------------- delete_dir

    private fun deleteDir(files: ProjectFiles, args: JsonValue.Obj): String {
        val path = stringArg(args, "path", "DirectoryPath")
            ?.takeIf { it.isNotBlank() }
            ?: throw ProjectFileException("delete_dir needs a path.")
        val force = strictBoolean(args, "force", false) ||
            strictBoolean(args, "Force", false)
        val trimmed = path.trim().replace('\\', '/')
        if (trimmed == "." || trimmed == "./" || trimmed.isEmpty()) {
            throw ProjectFileException(
                "Refusing to delete the project root.",
            )
        }
        val resolved = files.resolve(path)
        // Before the exists check: no existence oracle for secrets.
        refuseSecret(files, path, resolved)
        refuseSymlinkComponents(files, path)
        if (!resolved.exists()) {
            throw ProjectFileException("No such folder: $path")
        }
        if (!resolved.isDirectory) {
            throw ProjectFileException(
                "$path is a file; use delete_file for files.",
            )
        }
        if (!force) {
            val hasChildren = runCatching {
                Files.newDirectoryStream(resolved.toPath()).use { stream ->
                    stream.iterator().hasNext()
                }
            }.getOrDefault(true)
            if (hasChildren) {
                throw ProjectFileException(
                    "$path is not empty; pass force=true to delete " +
                        "it and its contents.",
                )
            }
        }
        // ProjectFiles.delete re-checks secrets (including anywhere
        // in the tree), never follows symlinks, and refuses root.
        val deleted = files.delete(path, recursive = true)
        return "Deleted folder $deleted."
    }

    // ------------------------------------------------- generate_image

    private fun promptOf(args: JsonValue.Obj): String =
        stringArg(args, "prompt", "Prompt")?.trim().orEmpty()

    /**
     * Pollinations free image URL (site parity: flux model, no key,
     * no logo). The prompt is percent-encoded as one path segment —
     * a raw `/`, `?` or `#` in it must not reshape the URL.
     */
    fun pollinationsUrl(
        prompt: String,
        width: Int,
        height: Int,
        seed: Int? = null,
    ): String = buildString {
        append("https://image.pollinations.ai/prompt/")
        append(percentEncode(prompt))
        append("?width=").append(width)
        append("&height=").append(height)
        append("&model=flux&nologo=true")
        if (seed != null) append("&seed=").append(seed)
    }

    private fun percentEncode(text: String): String {
        val out = StringBuilder()
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val ch = value.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~'
            ) {
                out.append(ch)
            } else {
                out.append('%')
                out.append(value.toString(16).uppercase().padStart(2, '0'))
            }
        }
        return out.toString()
    }

    private suspend fun generateImage(
        files: ProjectFiles,
        args: JsonValue.Obj,
        imageFetcher: ExtraImageFetcher,
        nowMs: Long,
    ): String {
        val prompt = promptOf(args)
        if (prompt.isBlank()) {
            throw ProjectFileException("generate_image needs a prompt.")
        }
        if (prompt.length > MAX_IMAGE_PROMPT_CHARS) {
            throw ProjectFileException(
                "generate_image prompt is ${prompt.length} chars " +
                    "(limit $MAX_IMAGE_PROMPT_CHARS); shorten it.",
            )
        }
        val aspect = stringArg(args, "aspect_ratio", "AspectRatio")
            ?.trim()?.ifBlank { null }
        val (defaultWidth, defaultHeight) = when (aspect) {
            null, "1:1" -> 1_024 to 1_024
            "16:9" -> 1_024 to 576
            "4:3" -> 1_024 to 768
            "9:16" -> 576 to 1_024
            "3:4" -> 768 to 1_024
            else -> throw ProjectFileException(
                "aspect_ratio must be one of 1:1, 16:9, 4:3, 9:16, " +
                    "3:4 (got \"$aspect\").",
            )
        }
        val width = strictInt(args, "width", defaultWidth)
            .coerceIn(MIN_IMAGE_DIMENSION, MAX_IMAGE_DIMENSION)
        val height = strictInt(args, "height", defaultHeight)
            .coerceIn(MIN_IMAGE_DIMENSION, MAX_IMAGE_DIMENSION)
        val seed = args["seed"]?.let {
            it.asIntOrNull()
                ?: throw ProjectFileException("seed must be an integer.")
        }
        val overwrite = strictBoolean(args, "overwrite", false)
        val requestedPath = stringArg(args, "path", "ImageName")
            ?.trim()?.ifBlank { null }
        // Site ImageName is a bare name ("hero_banner"); a value
        // with no folder and no image extension gets the default
        // folder + .png instead of landing at the project root.
        val explicitPath = requestedPath?.let { raw ->
            when {
                '/' in raw.replace('\\', '/') -> raw
                IMAGE_EXTENSIONS.any { raw.lowercase().endsWith(it) } ->
                    "public/generated/$raw"
                else -> "public/generated/$raw.png"
            }
        }
        if (explicitPath != null &&
            IMAGE_EXTENSIONS.none { explicitPath.lowercase().endsWith(it) }
        ) {
            throw ProjectFileException(
                "generate_image path must end in .png, .jpg, .jpeg " +
                    "or .webp: $explicitPath",
            )
        }
        // Validate the destination before spending a generation.
        if (explicitPath != null) {
            val resolved = files.resolve(explicitPath)
            refuseSecret(files, explicitPath, resolved)
            refuseSymlinkComponents(files, explicitPath)
            if (!overwrite && Files.exists(
                    lexicalFile(files, explicitPath).toPath(),
                    LinkOption.NOFOLLOW_LINKS,
                )
            ) {
                throw ProjectFileException(
                    "Destination already exists: $explicitPath " +
                        "(pass overwrite=true to replace it).",
                )
            }
        }

        val url = pollinationsUrl(prompt, width, height, seed)
        val bytes = try {
            imageFetcher.fetch(url)
        } catch (e: ProjectFileException) {
            throw e
        } catch (e: Exception) {
            // Honest failure, no fake image: free lane down / offline.
            throw ProjectFileException(
                "Pollinations image generation failed " +
                    "(${e.message ?: e.javaClass.simpleName}). " +
                    "It is a free service and may be busy; try once " +
                    "more, or use an inline SVG/CSS visual instead. " +
                    "Never claim an image was generated.",
            )
        }
        if (bytes.size < MIN_IMAGE_BYTES) {
            throw ProjectFileException(
                "Pollinations returned an empty image " +
                    "(${bytes.size} bytes). Try a different prompt.",
            )
        }
        if (bytes.size > MAX_IMAGE_BYTES) {
            throw ProjectFileException(
                "Generated image is ${bytes.size} bytes " +
                    "(limit $MAX_IMAGE_BYTES); request a smaller size.",
            )
        }
        val format = imageFormatOf(bytes)
            ?: throw ProjectFileException(
                "Pollinations did not return an image " +
                    "(unrecognised format, ${bytes.size} bytes). " +
                    "Try again or use an inline SVG/CSS visual.",
            )

        return withContext(Dispatchers.IO) {
            synchronized(lockFor(files)) {
                val targetPath = if (explicitPath != null) {
                    // Extension must match the real bytes, or preview
                    // / browsers sniff-mismatch the asset.
                    val corrected = replaceExtension(
                        explicitPath, format.extension,
                    )
                    if (corrected != explicitPath && !overwrite &&
                        Files.exists(
                            lexicalFile(files, corrected).toPath(),
                            LinkOption.NOFOLLOW_LINKS,
                        )
                    ) {
                        throw ProjectFileException(
                            "Destination already exists: $corrected " +
                                "(pass overwrite=true to replace it).",
                        )
                    }
                    corrected
                } else {
                    uniqueDefaultImagePath(files, nowMs, format.extension)
                }
                writeBinaryGuarded(files, targetPath, bytes, overwrite)
                // Vite serves public/ at the site root, so the
                // usable URL drops the public/ prefix; telling
                // the model to reference public/generated/... 
                // produced a broken <img> on every generated
                // image. Non-public paths are imported instead.
                val reference = if (targetPath.startsWith("public/")) {
                    "/" + targetPath.removePrefix("public/")
                } else {
                    targetPath
                }
                "Image generated with Pollinations (free, no key): " +
                    "$targetPath (${bytes.size} bytes, " +
                    "${format.label}, requested ${width}x$height). " +
                    "Reference it from the site code as " +
                    "\"$reference\" (e.g. <img src=\"$reference\" />)."
            }
        }
    }

    private val IMAGE_EXTENSIONS = listOf(".png", ".jpg", ".jpeg", ".webp")
    private const val MIN_IMAGE_BYTES = 1_024

    private data class ImageFormat(val label: String, val extension: String)

    /** Magic-byte sniff: never trust a content-type header alone. */
    private fun imageFormatOf(bytes: ByteArray): ImageFormat? = when {
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() ->
            ImageFormat("PNG", ".png")
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte() ->
            ImageFormat("JPEG", ".jpg")
        bytes.size >= 12 &&
            bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray()) ->
            ImageFormat("WebP", ".webp")
        bytes.size >= 6 &&
            bytes.copyOfRange(0, 4).contentEquals("GIF8".toByteArray()) ->
            ImageFormat("GIF", ".gif")
        else -> null
    }

    private fun replaceExtension(path: String, extension: String): String {
        val current = IMAGE_EXTENSIONS.firstOrNull {
            path.lowercase().endsWith(it)
        } ?: return path + extension
        // .jpeg holding JPEG bytes is already correct.
        if (current == ".jpeg" && extension == ".jpg") return path
        if (current == extension) return path
        return path.dropLast(current.length) + extension
    }

    private fun uniqueDefaultImagePath(
        files: ProjectFiles,
        nowMs: Long,
        extension: String,
    ): String {
        var candidate = "public/generated/image-$nowMs$extension"
        var suffix = 1
        while (Files.exists(
                lexicalFile(files, candidate).toPath(),
                LinkOption.NOFOLLOW_LINKS,
            )
        ) {
            suffix++
            candidate = "public/generated/image-$nowMs-$suffix$extension"
        }
        return candidate
    }

    // ----------------------------------------------------------- plan

    private fun plan(
        args: JsonValue.Obj,
        planSink: ((title: String?, steps: List<ExtraPlanStep>) -> Unit)?,
    ): String {
        val title = stringArg(args, "title", "goal")
            ?.trim()?.ifBlank { null }?.take(200)
        val rawSteps = args["steps"]?.asArray()?.items
            ?: throw ProjectFileException("plan needs a steps array.")
        if (rawSteps.isEmpty() || rawSteps.size > MAX_PLAN_STEPS) {
            throw ProjectFileException(
                "plan takes 1-$MAX_PLAN_STEPS steps, got ${rawSteps.size}.",
            )
        }
        val steps = rawSteps.mapIndexed { index, item ->
            val (text, status) = when (item) {
                is JsonValue.Str -> item.value to "pending"
                is JsonValue.Obj -> {
                    val stepText = stringArg(item, "text", "title", "step")
                        ?: throw ProjectFileException(
                            "plan step ${index + 1} needs text.",
                        )
                    val rawStatus = item.optString("status", "pending")
                        .trim().lowercase()
                    val normalised = when (rawStatus) {
                        "", "pending", "todo" -> "pending"
                        "in_progress", "in-progress", "doing", "active" ->
                            "in_progress"
                        "completed", "complete", "done" -> "completed"
                        else -> throw ProjectFileException(
                            "plan step ${index + 1} status must be " +
                                "pending, in_progress or completed " +
                                "(got \"$rawStatus\").",
                        )
                    }
                    stepText to normalised
                }
                else -> throw ProjectFileException(
                    "plan step ${index + 1} must be a string.",
                )
            }
            val cleaned = text.trim()
            if (cleaned.isBlank()) {
                throw ProjectFileException(
                    "plan step ${index + 1} must not be blank.",
                )
            }
            if (cleaned.length > MAX_PLAN_STEP_CHARS) {
                throw ProjectFileException(
                    "plan step ${index + 1} is ${cleaned.length} " +
                        "chars (limit $MAX_PLAN_STEP_CHARS); keep " +
                        "steps short.",
                )
            }
            ExtraPlanStep(cleaned, status)
        }
        // Sink failures (persistence/UI) must not fail the tool: the
        // model still gets its plan echoed and can proceed.
        if (planSink != null) {
            runCatching { planSink(title, steps) }
        }
        return buildString {
            append("Plan recorded")
            if (title != null) append(": ").append(title)
            append(" (").append(steps.size).append(" steps)\n")
            for ((index, step) in steps.withIndex()) {
                val mark = when (step.status) {
                    "completed" -> "[x]"
                    "in_progress" -> "[~]"
                    else -> "[ ]"
                }
                append(index + 1).append(". ").append(mark)
                append(' ').append(step.text).append('\n')
            }
            append(
                "Follow this plan in order; call plan again with " +
                    "updated steps/status when it changes, and verify " +
                    "the build before claiming done.",
            )
        }
    }

    // -------------------------------------------------------- helpers

    /** First present string among [keys]; null when absent/non-string. */
    private fun stringArg(
        args: JsonValue.Obj,
        vararg keys: String,
    ): String? {
        for (key in keys) {
            val value = args[key] ?: continue
            return value.asStringOrNull()
                ?: throw ProjectFileException(
                    "Argument $key must be a string.",
                )
        }
        return null
    }

    private fun strictInt(
        args: JsonValue.Obj,
        key: String,
        default: Int,
    ): Int {
        val value = args[key] ?: return default
        return value.asIntOrNull()
            ?: throw ProjectFileException("Argument $key must be an integer.")
    }

    private fun strictBoolean(
        args: JsonValue.Obj,
        key: String,
        default: Boolean,
    ): Boolean {
        val value = args[key] ?: return default
        return value.asBooleanOrNull()
            ?: throw ProjectFileException("Argument $key must be a boolean.")
    }

    /** Lexical (non-canonicalised) file for a validated relative path. */
    private fun lexicalFile(files: ProjectFiles, rawPath: String): File {
        val segments = rawPath.trim().replace('\\', '/')
            .split('/').filter { it.isNotEmpty() && it != "." }
        return if (segments.isEmpty()) {
            files.root
        } else {
            File(files.root, segments.joinToString("/"))
        }
    }

    private fun refuseSecret(
        files: ProjectFiles,
        rawPath: String,
        resolved: File,
    ) {
        if (ProjectFiles.isSecretPath(rawPath) ||
            ProjectFiles.isSecretPath(files.relative(resolved))
        ) {
            throw ProjectFileException(
                "Access to secret files (.env, key and credentials " +
                    "files) is not allowed: $rawPath",
            )
        }
    }

    /**
     * Refuse when any existing component of [rawPath] is a symlink.
     * ProjectFiles.resolve already refuses escapes outside the root,
     * but a mutation through an in-project symlink would land in a
     * different folder than the path the user confirmed.
     */
    private fun refuseSymlinkComponents(files: ProjectFiles, rawPath: String) {
        val segments = rawPath.trim().replace('\\', '/')
            .split('/').filter { it.isNotEmpty() && it != "." }
        var current = files.root
        for (segment in segments) {
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) {
                throw ProjectFileException(
                    "Path goes through a symlink, which is not " +
                        "allowed for this tool: $rawPath",
                )
            }
        }
    }

    /**
     * Guarded strict-UTF-8 text read (same refusals as
     * [ProjectFiles.read], but returns raw content for editing /
     * parsing instead of the line-numbered display form).
     */
    private fun readTextGuarded(files: ProjectFiles, path: String): String {
        val file = files.resolve(path)
        refuseSecret(files, path, file)
        refuseSymlinkComponents(files, path)
        if (!file.isFile) throw ProjectFileException("No such file: $path")
        if (file.length() > ProjectFiles.MAX_READ_BYTES) {
            throw ProjectFileException(
                "$path is ${file.length()} bytes " +
                    "(limit ${ProjectFiles.MAX_READ_BYTES}); too " +
                    "large for this tool.",
            )
        }
        val bytes = readBytesCapped(file, ProjectFiles.MAX_READ_BYTES)
            ?: throw ProjectFileException(
                "$path grew past the read limit " +
                    "(${ProjectFiles.MAX_READ_BYTES} bytes).",
            )
        if (bytes.contains(0.toByte())) {
            throw ProjectFileException(
                "$path looks binary; only text files can be edited.",
            )
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            throw ProjectFileException(
                "$path is not valid UTF-8 text; refusing to edit it.",
            )
        }
    }

    /**
     * Guarded binary write (generated images): secret/symlink
     * refusal, project quota, temp file + rename + fsync, exactly
     * the discipline of [ProjectFiles.write] for text.
     */
    private fun writeBinaryGuarded(
        files: ProjectFiles,
        path: String,
        bytes: ByteArray,
        overwrite: Boolean,
    ) {
        val file = files.resolve(path)
        refuseSecret(files, path, file)
        refuseSymlinkComponents(files, path)
        if (file.isDirectory) throw ProjectFileException("$path is a folder.")
        val lexical = lexicalFile(files, path)
        val exists = Files.exists(lexical.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (exists && !overwrite) {
            throw ProjectFileException(
                "Destination already exists: $path " +
                    "(pass overwrite=true to replace it).",
            )
        }
        val existingBytes = if (file.isFile) file.length() else 0L
        if (files.totalBytes() - existingBytes + bytes.size >
            ProjectFiles.MAX_PROJECT_BYTES
        ) {
            throw ProjectFileException(
                "Project folder is full " +
                    "(limit ${ProjectFiles.MAX_PROJECT_BYTES} bytes); " +
                    "delete files before writing more.",
            )
        }
        val parent = file.parentFile
            ?: throw ProjectFileException(
                "Cannot write at the project root itself: $path",
            )
        if (!parent.exists() && !parent.mkdirs()) {
            throw ProjectFileException(
                "Could not create folder ${files.relative(parent)}",
            )
        }
        val checked = files.resolve(path)
        refuseSecret(files, path, checked)
        refuseSymlinkComponents(files, path)
        val tmp = File(parent, ".${checked.name}.tmp-${System.nanoTime()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.channel.force(true)
            }
            if (!tmp.renameTo(checked)) {
                Files.move(
                    tmp.toPath(), checked.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            runCatching {
                java.nio.channels.FileChannel.open(
                    parent.toPath(),
                    java.nio.file.StandardOpenOption.READ,
                ).use { it.force(true) }
            }
        } catch (e: IOException) {
            tmp.delete()
            throw ProjectFileException("Write failed for $path: ${e.message}")
        }
    }

    private fun readBytesCapped(file: File, cap: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > cap) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun countOccurrences(text: String, needle: String): Int {
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) {
            count++
            index = text.indexOf(needle, index + needle.length)
        }
        return count
    }

    // --------------------------------------------------- schema builders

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

    private fun str(
        description: String,
        maxLength: Int? = null,
    ): Map<String, Any?> = buildMap {
        put("type", "string")
        put("description", description)
        if (maxLength != null) put("maxLength", maxLength)
    }

    private fun int(
        description: String,
        minimum: Int? = null,
        maximum: Int? = null,
    ): Map<String, Any?> = buildMap {
        put("type", "integer")
        put("description", description)
        if (minimum != null) put("minimum", minimum)
        if (maximum != null) put("maximum", maximum)
    }

    private fun bool(description: String): Map<String, Any?> =
        mapOf("type" to "boolean", "description" to description)
}

/**
 * Default [ExtraImageFetcher]: Pollinations over the shared guarded
 * OkHttp client ([Http.standard] — https-only, redirect credential
 * stripping, 130 s call cap). Cancellable: coroutine cancellation
 * cancels the call, so Stop actually stops a slow generation.
 * Response bytes are capped while streaming, never buffered whole
 * first and measured after.
 */
object PollinationsImageFetcher : ExtraImageFetcher {

    override suspend fun fetch(url: String): ByteArray =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder()
                .url(url)
                .header("Accept", "image/png,image/jpeg,image/webp")
                .build()
            val call = Http.standard.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        if (!response.isSuccessful) {
                            throw ProjectFileException(
                                "Pollinations HTTP ${response.code}. " +
                                    "The free service may be busy; " +
                                    "try once more later.",
                            )
                        }
                        val body = response.body
                            ?: throw ProjectFileException(
                                "Pollinations returned no image body.",
                            )
                        val out = java.io.ByteArrayOutputStream()
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (out.size() + read >
                                    ExtraBuildTools.MAX_IMAGE_BYTES
                                ) {
                                    throw ProjectFileException(
                                        "Generated image exceeds " +
                                            "${ExtraBuildTools.MAX_IMAGE_BYTES} " +
                                            "bytes; request a smaller size.",
                                    )
                                }
                                out.write(buffer, 0, read)
                            }
                        }
                        if (continuation.isActive) {
                            continuation.resume(out.toByteArray())
                        }
                    } catch (e: Exception) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    } finally {
                        response.close()
                    }
                }
            })
        }
}
