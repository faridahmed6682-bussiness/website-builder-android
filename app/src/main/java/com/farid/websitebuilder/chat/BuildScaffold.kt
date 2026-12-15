package com.farid.websitebuilder.chat

import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.skills.Skill
import com.farid.websitebuilder.skills.SkillMeta
import com.farid.websitebuilder.skills.SkillStore
import com.farid.websitebuilder.skills.SkillTriggers
import java.security.MessageDigest

/**
 * Site-exact build scaffold + skill preload + plan persistence
 * (build-flow parity: site sections 3/4/7/9).
 *
 * The site flow, mirrored here deterministically on-device before
 * the agent loop starts a build turn:
 *  1. Stack: an existing project's on-disk stack wins; a new build
 *     defaults to React + TypeScript + Tailwind for ALL site types
 *     and is plain HTML only on an explicit vanilla/plain/single/
 *     static-HTML ask ([detectPreferredBuildStack], the site's
 *     `intentGate.detectPreferredBuildStack` regex verbatim).
 *  2. Scaffold: the site's `server/agent/scaffold/react-vite/`
 *     bundle (same files, same dependency versions, same scripts,
 *     same tsconfig) is seeded into the chat's project folder —
 *     missing files only, existing files are never overwritten,
 *     `package.json` is written last. A stub `package.json` is
 *     merged (existing fields/deps preserved); a corrupt one is
 *     backed aside as `package.json.corrupt-<hash>` and replaced,
 *     exactly like the site's `ensureScaffold`. Plain-HTML
 *     sessions are a no-op, as on the site.
 *     One deliberate addition: the site injects the Tailwind Play
 *     CDN into its Sandpack preview; the app has no such injector,
 *     so the CDN script rides in the scaffold `index.html` itself
 *     (same URL the site injects). There is still no Tailwind
 *     build pipeline in the bundle — same as the site scaffold.
 *  3. Skill preload: top-3 trigger matches
 *     ([SkillTriggers.match] with limit 3; the engine's own
 *     top-2 naming injection stays until its owner removes it)
 *     plus `frontend-developer` force-appended for React, with
 *     full bodies inlined into the system prompt under the site's
 *     "PRE-LOADED SKILLS FOR THIS REQUEST" heading.
 *  4. PLAN.md + tasks.md are persisted in the project root (the
 *     site's `planFile.persistPlanFiles` placement) and read back
 *     into the prompt, so a later turn/repair sees the plan
 *     instead of re-deriving it. Re-running the same turn (resume
 *     after process death) does not duplicate entries: each turn
 *     is keyed by a hash marker of its task text.
 *
 * Hook: `core/App.kt` calls [prepare] once per typed/live turn
 * (after the GENERAL->CODER upgrade) and appends
 * [Prepared.systemPromptSuffix] to the turn's system prompt.
 * AgentEngine is untouched: its plan-first and frontend-design
 * gates still apply, so the suffix tells the model the scaffold
 * is already written (do not rewrite it) and that the
 * frontend-design gate still needs its `read_skill` call.
 *
 * Fail-safe: a scaffold/plan write failure is collected into
 * [Prepared.failures] and stated in the suffix; it never fails
 * the turn (site: plan-file failure never fails the turn).
 */
object BuildScaffold {

    /** Site force-appended skill for React builds. */
    const val FRONTEND_DEVELOPER_ID = "frontend-developer"

    /** Site preload count: top 3 matched (+ frontend-developer). */
    const val MAX_PRELOADED_SKILLS = 3

    /** Per-skill body cap in the preload block. */
    const val MAX_SKILL_BODY_CHARS = 16_000

    /** Whole preload block cap (bodies only). */
    const val MAX_PRELOAD_BODY_CHARS = 40_000

    /** PLAN.md/tasks.md excerpt cap read back into the prompt. */
    const val MAX_PLAN_EXCERPT_CHARS = 4_000

    /**
     * Audit B7: cap on the task text persisted into PLAN.md /
     * tasks.md (secret-redacted first). The raw prompt was
     * written whole — a pasted key landed on disk and rode
     * back into every later build prompt via [planExcerpt],
     * and a huge prompt bloated both files in one turn.
     */
    const val MAX_PLAN_TASK_CHARS = 2_000

    /** Past this, PLAN.md/tasks.md stop growing (tick-off only). */
    const val MAX_PLAN_FILE_CHARS = 64_000

    const val PLAN_FILE = "PLAN.md"
    const val TASKS_FILE = "tasks.md"

    enum class BuildStack { REACT, HTML }

    data class ScaffoldResult(
        val written: List<String>,
        val existing: List<String>,
        val failures: List<String>,
        /** Backup path when a corrupt package.json was replaced. */
        val corruptBackup: String? = null,
    )

    data class Prepared(
        val stack: BuildStack,
        val scaffold: ScaffoldResult,
        val preloadedSkillIds: List<String>,
        val planPersisted: Boolean,
        val failures: List<String>,
        /** Append to the turn system prompt; never blank. */
        val systemPromptSuffix: String,
    )

    // ------------------------------------------------------------ stack

    /**
     * The site's explicit-HTML regex, verbatim
     * (`EXPLICIT_HTML_ONLY_RE` in intentGate.ts). Everything else
     * — shop, blog, dashboard, landing, portfolio, game — is
     * React. Empty prompt is HTML, as on the site.
     */
    private val EXPLICIT_HTML_ONLY_RE = Regex(
        """\b(vanilla\s+html|plain\s+html|single\s+html|static\s+html|no\s+react|without\s+react)\b|শুধু\s*(html|এইচটিএমএল)|এক\s*ফাইলে""",
        RegexOption.IGNORE_CASE,
    )

    fun detectPreferredBuildStack(prompt: String): BuildStack {
        val text = prompt.trim()
        if (text.isEmpty()) return BuildStack.HTML
        if (EXPLICIT_HTML_ONLY_RE.containsMatchIn(text)) {
            return BuildStack.HTML
        }
        return BuildStack.REACT
    }

    /**
     * On-disk stack of an existing project, or null for a fresh
     * folder (site: disk stack wins over the prompt default, so
     * an existing plain-HTML project is never React-scaffolded
     * under the user's feet, and vice versa).
     */
    fun diskStack(files: ProjectFiles): BuildStack? {
        // Blank signal files are interrupted-build placeholders,
        // not a stack: they must not pin the project either way.
        fun signal(path: String): Boolean =
            files.exists(path) &&
                !readRaw(files, path).isNullOrBlank()
        // A vite.config.* alone is NOT a React project: the
        // vanilla Vite JS/TS template ships one (plus
        // src/main.js) with no react anywhere, and treating
        // the config as the signal React-scaffolded over a
        // working vanilla site. React needs a real signal: a
        // tsx/jsx entry or App, an actual react dependency
        // (parsed — a script named "react" is not a dep), or
        // the React plugin wired in a vite config.
        // Live import only: a commented-out plugin import
        // (plugin deliberately disabled) must not pin React —
        // BuildVerify masks comments/strings for this check.
        val vitePluginReact = listOf(
            "vite.config.ts", "vite.config.js", "vite.config.mjs",
            "vite.config.cjs", "vite.config.mts", "vite.config.cts",
        ).any { path ->
            readRaw(files, path)?.let { text ->
                BuildVerify.hasLiveReactPluginImport(path, text)
            } == true
        }
        val reactDep = run {
            val root = Json.parseOrNull(
                readRaw(files, "package.json"),
            ) as? JsonValue.Obj
            // peerDependencies (host provides react: a
            // library/widget manifest) and optionalDependencies
            // (may never install) are not a React-app signal;
            // counting them React-scaffolded over plain sites.
            listOf(
                "dependencies", "devDependencies",
            ).any { field ->
                val deps = root?.entries?.get(field)
                    as? JsonValue.Obj
                deps?.entries?.containsKey("react") == true ||
                    deps?.entries?.containsKey("react-dom") == true
            }
        }
        val reactSignal = vitePluginReact || reactDep ||
            signal("src/main.tsx") || signal("src/main.jsx") ||
            signal("src/App.tsx") || signal("src/App.jsx")
        if (reactSignal) return BuildStack.REACT
        // A blank index.html is an interrupted-build placeholder,
        // not a plain-HTML project: treating it as HTML blocked
        // the React scaffold for every later build turn.
        if (files.exists("index.html") &&
            !readRaw(files, "index.html").isNullOrBlank()
        ) {
            return BuildStack.HTML
        }
        return null
    }

    /**
     * Audit B7 explicit-build gate. CODING classification alone
     * is not a build ask: "fix this error in my code", a pasted
     * URL/code block, "explain this react component" and
     * "how do I build a website?" all classify CODING and used
     * to seed a React scaffold + PLAN.md into the project.
     * Seeding now requires an explicit creation ask — a
     * build/create verb AND a site/app/page artifact noun —
     * and never a how/what/why question or a negated ask.
     * Continuation edits on an EXISTING project are admitted
     * separately in [prepare] via [hasExplicitChangeAsk].
     */
    private val CREATE_VERB_RE = Regex(
        "\\b(build|create|make|generate|design|develop)\\b|" +
            // Natural Bengali asks: "ওয়েবসাইট বানিয়ে দাও",
            // "বানাতে চাই", "ডিজাইন করো" seeded nothing before.
            "বানাও|বানান|বানিয়ে|বানাতে|বানাবো|বানানো|" +
            "তৈরি\\s*করো|তৈরি\\s*কর|ডিজাইন\\s*করো|ডিজাইন\\s*কর|" +
            "\\b(banao|banaw|baniye|banate|tori\\s+koro|" +
            "design\\s+koro)\\b|" +
            // "I want/need a shop website", "give me a landing
            // page" — an explicit ask with no creation verb.
            "\\b(?:i\\s+(?:want|need)|give\\s+me)\\s+" +
            "(?:a|an|the)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val ARTIFACT_NOUN_RE = Regex(
        "\\b(website|web\\s?site|web\\s?app|site|app|page|landing|" +
            "shop|store|dashboard|portfolio|blog|game|html)\\b|" +
            "ওয়েবসাইট|সাইট|অ্যাপ|দোকান|পেজ|গেম|ড্যাশবোর্ড|ব্লগ",
        RegexOption.IGNORE_CASE,
    )
    private val CHANGE_VERB_RE = Regex(
        "\\b(add|fix|change|update|edit|improve|remove|redesign|" +
            "build|create|make)\\b|" +
            "যোগ\\s*করো|যোগ\\s*কর|ঠিক\\s*করো|ঠিক\\s*কর|পরিবর্তন|" +
            "বদলাও|বদলে\\s*দাও|" +
            "বানাও|বানান|বানিয়ে|তৈরি\\s*করো|তৈরি\\s*কর",
        RegexOption.IGNORE_CASE,
    )
    private val CHANGE_NOUN_RE = Regex(
        "\\b(page|section|feature|button|form|header|footer|menu|" +
            "cart|checkout|login|website|site|app|shop|store|blog|" +
            "dashboard|landing|portfolio|game|html)\\b|" +
            "ওয়েবসাইট|সাইট|অ্যাপ|দোকান|পেজ|গেম|ড্যাশবোর্ড|ব্লগ",
        RegexOption.IGNORE_CASE,
    )
    private val QUESTION_START_RE = Regex(
        "^\\s*(how|what|why|when|where|which|who)\\b|" +
            // \b is ASCII-only in Java regex; Bengali needs a
            // whitespace/end lookahead instead.
            "^\\s*(কীভাবে|কিভাবে|কেন|কী|কি)(?=\\s|$)",
        RegexOption.IGNORE_CASE,
    )
    private val NEGATED_BUILD_RE = Regex(
        "\\b(don'?t|do\\s+not|never|not)\\b[^.!?]{0,24}" +
            "\\b(build|create|make|generate|design|develop)\\b|" +
            "(বানিও\\s*না|বানাবে\\s*না|তৈরি\\s*করো\\s*না)",
        RegexOption.IGNORE_CASE,
    )

    // "create a logo image for my shop" names an artifact noun
    // but asks for an image, not a build — unless a real web
    // artifact is also named ("build a shop website with a logo").
    private val IMAGE_NOUN_RE = Regex(
        "\\b(logo|image|picture|photo|banner|poster|icon)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val WEB_ARTIFACT_RE = Regex(
        "\\b(website|web\\s?site|web\\s?app|page|landing|html)\\b|" +
            "ওয়েবসাইট|পেজ",
        RegexOption.IGNORE_CASE,
    )

    /** Explicit creation ask (see gate note above). Pure. */
    fun hasExplicitBuildAsk(prompt: String): Boolean {
        val text = prompt.trim()
        if (text.isEmpty()) return false
        if (QUESTION_START_RE.containsMatchIn(text)) return false
        if (NEGATED_BUILD_RE.containsMatchIn(text)) return false
        if (IMAGE_NOUN_RE.containsMatchIn(text) &&
            !WEB_ARTIFACT_RE.containsMatchIn(text)
        ) {
            return false
        }
        return CREATE_VERB_RE.containsMatchIn(text) &&
            ARTIFACT_NOUN_RE.containsMatchIn(text)
    }

    /**
     * Explicit continuation edit for an existing project
     * ("add a blog page", "fix the shop header"). Only ever
     * honoured when a project already exists on disk, so it
     * can never seed a fresh scaffold from a debug ask.
     */
    fun hasExplicitChangeAsk(prompt: String): Boolean {
        val text = prompt.trim()
        if (text.isEmpty()) return false
        if (QUESTION_START_RE.containsMatchIn(text)) return false
        if (NEGATED_BUILD_RE.containsMatchIn(text)) return false
        return CHANGE_VERB_RE.containsMatchIn(text) &&
            CHANGE_NOUN_RE.containsMatchIn(text)
    }

    /**
     * A turn the scaffold/preload machinery runs for: CODER mode
     * (App.kt already upgraded a GENERAL build ask) whose prompt
     * classifies as coding work AND explicitly asks to build
     * (audit B7). Casual chat, planning/review/debug asks,
     * image and search turns seed nothing.
     */
    fun isBuildTurn(mode: AgentMode, prompt: String): Boolean =
        mode == AgentMode.CODER &&
            prompt.isNotBlank() &&
            Providers.classifyPrompt(prompt) == TaskClass.CODING &&
            hasExplicitBuildAsk(prompt)

    // --------------------------------------------------------- scaffold

    /**
     * The scaffold bundle in write order — `package.json` LAST,
     * as on the site, so a crash mid-seed never leaves a manifest
     * claiming a project whose files are not there yet.
     * [projectName] fills the site's `__SESSION_ID__` slot
     * (npm-sanitised) and the page title.
     */
    fun scaffoldFiles(projectName: String): List<Pair<String, String>> {
        val name = npmName(projectName)
        return listOf(
            "vite.config.ts" to """
                import { defineConfig } from 'vite';
                import react from '@vitejs/plugin-react';

                export default defineConfig({
                  plugins: [react()],
                });
            """.trimIndent() + "\n",
            "tsconfig.json" to """
                {
                  "compilerOptions": {
                    "allowImportingTsExtensions": true,
                    "isolatedModules": true,
                    "jsx": "react-jsx",
                    "lib": ["ES2020", "DOM", "DOM.Iterable"],
                    "module": "ESNext",
                    "moduleDetection": "force",
                    "moduleResolution": "bundler",
                    "noEmit": true,
                    "noFallthroughCasesInSwitch": true,
                    "noUnusedLocals": false,
                    "noUnusedParameters": false,
                    "skipLibCheck": true,
                    "strict": true,
                    "target": "ES2020",
                    "useDefineForClassFields": true
                  },
                  "include": ["src", "vite.config.ts"]
                }
            """.trimIndent() + "\n",
            "index.html" to """
                <!doctype html>
                <html lang="en">
                  <head>
                    <meta charset="UTF-8" />
                    <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                    <title>${htmlEscape(name)}</title>
                    <script src="https://cdn.tailwindcss.com"></script>
                  </head>
                  <body>
                    <div id="root"></div>
                    <script type="module" src="/src/main.tsx"></script>
                  </body>
                </html>
            """.trimIndent() + "\n",
            "src/main.tsx" to """
                import { StrictMode } from 'react';
                import { createRoot } from 'react-dom/client';
                import './index.css';
                import App from './App.tsx';

                createRoot(document.getElementById('root')!).render(
                  <StrictMode>
                    <App />
                  </StrictMode>,
                );
            """.trimIndent() + "\n",
            "src/App.tsx" to """
                export default function App() {
                  return (
                    <div className="flex min-h-screen items-center justify-center">
                      <h1 className="text-3xl font-bold">Hello, world!</h1>
                    </div>
                  );
                }
            """.trimIndent() + "\n",
            "src/index.css" to """
                :root {
                  font-family: system-ui, -apple-system, 'Segoe UI', Roboto, sans-serif;
                  color-scheme: light dark;
                }

                body {
                  margin: 0;
                }
            """.trimIndent() + "\n",
            "src/vite-env.d.ts" to
                "/// <reference types=\"vite/client\" />\n",
            "package.json" to packageJson(name),
        )
    }

    /** Site scaffold manifest: exact versions and scripts. */
    fun packageJson(name: String): String = """
        {
          "name": "${npmName(name)}",
          "private": true,
          "version": "0.0.0",
          "type": "module",
          "scripts": {
            "dev": "vite",
            "build": "tsc --noEmit && vite build",
            "preview": "vite preview"
          },
          "dependencies": {
            "react": "^19.0.1",
            "react-dom": "^19.0.1"
          },
          "devDependencies": {
            "@types/react": "^19.0.10",
            "@types/react-dom": "^19.0.10",
            "@vitejs/plugin-react": "^6.1.1",
            "typescript": "npm:@typescript/typescript6@^6.0.2",
            "vite": "^8.3.0"
          }
        }
    """.trimIndent() + "\n"

    /**
     * Seed missing scaffold files; never overwrite an existing
     * file. The one exception mirrors the site: a corrupt
     * `package.json` is backed aside and replaced, and a stub
     * manifest is merged in place (its own fields and deps win).
     */
    fun ensureScaffold(
        files: ProjectFiles,
        projectName: String,
    ): ScaffoldResult {
        val written = ArrayList<String>()
        val existing = ArrayList<String>()
        val failures = ArrayList<String>()
        var corruptBackup: String? = null
        for ((path, content) in scaffoldFiles(projectName)) {
            try {
                if (!files.exists(path)) {
                    files.write(path, content)
                    written += path
                    continue
                }
                // A blank scaffold file is an interrupted-build
                // placeholder, not user content: reseed it.
                // Before this, an empty src/App.tsx / index.html
                // counted as "existing", the suffix claimed the
                // scaffold was complete, and the site stayed
                // blank. Non-blank files are never overwritten;
                // a symlink reads as null here and is left alone.
                if (path != "package.json" &&
                    readRaw(files, path)?.isBlank() == true
                ) {
                    files.write(path, content)
                    written += path
                    continue
                }
                if (path == "package.json") {
                    val outcome = repairPackageJson(
                        files, projectName,
                    )
                    when (outcome) {
                        is PackageRepair.Written -> written += path
                        is PackageRepair.BackedAside -> {
                            written += path
                            corruptBackup = outcome.backupPath
                        }
                        PackageRepair.Unchanged -> existing += path
                    }
                } else {
                    existing += path
                }
            } catch (e: Exception) {
                failures += "$path: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return ScaffoldResult(
            written, existing, failures, corruptBackup,
        )
    }

    private sealed interface PackageRepair {
        data object Unchanged : PackageRepair
        data object Written : PackageRepair
        data class BackedAside(val backupPath: String) : PackageRepair
    }

    private fun repairPackageJson(
        files: ProjectFiles,
        projectName: String,
    ): PackageRepair {
        val raw = readRaw(files, "package.json")
            ?: return PackageRepair.Unchanged
        val parsed = Json.parseOrNull(raw) as? JsonValue.Obj
        if (parsed == null) {
            // Corrupt manifest: keep the bytes, replace with the
            // scaffold one (site: package.json.corrupt* aside).
            val backup = "package.json.corrupt-" +
                sha256Hex(raw).take(8)
            if (!files.exists(backup)) files.write(backup, raw)
            files.write("package.json", packageJson(projectName))
            return PackageRepair.BackedAside(backup)
        }
        val merged = mergePackageJson(parsed, projectName)
            ?: return PackageRepair.Unchanged
        files.write("package.json", merged)
        return PackageRepair.Written
    }

    /**
     * Fill only the missing scaffold fields/deps/scripts of a
     * stub manifest; returns null when nothing was missing.
     * Existing values always win — this never downgrades a dep
     * the model or user already chose.
     */
    internal fun mergePackageJson(
        manifest: JsonValue.Obj,
        projectName: String,
    ): String? {
        val scaffold = Json.parseOrNull(packageJson(projectName))
            as JsonValue.Obj
        var changed = false
        for ((key, scaffoldValue) in scaffold.entries) {
            val current = manifest.entries[key]
            when {
                current == null -> {
                    manifest.entries[key] = scaffoldValue
                    changed = true
                }
                current is JsonValue.Obj &&
                    scaffoldValue is JsonValue.Obj -> {
                    for ((subKey, subValue) in scaffoldValue.entries) {
                        if (subKey !in current.entries) {
                            current.entries[subKey] = subValue
                            changed = true
                        }
                    }
                }
                // Wrong-typed field ("scripts": "vite",
                // "dependencies": []) can never build; the
                // scaffold value replaces it. Correctly-typed
                // existing values still always win.
                scaffoldValue is JsonValue.Obj ||
                    (key == "private" &&
                        current !is JsonValue.Bool) ||
                    ((key == "name" || key == "version" ||
                        key == "type") &&
                        current !is JsonValue.Str) -> {
                    manifest.entries[key] = scaffoldValue
                    changed = true
                }
            }
        }
        if (!changed) return null
        return Json.stringify(manifest.toPlain()) + "\n"
    }

    // ------------------------------------------------------ skill preload

    /**
     * Top-3 trigger matches, plus `frontend-developer` appended
     * for React when it did not already match (site: up to 4).
     * A skill absent from the catalog is simply not appended —
     * never invent one.
     */
    fun preloadMetas(
        prompt: String,
        stack: BuildStack,
        metas: List<SkillMeta>,
    ): List<SkillMeta> {
        val matched = SkillTriggers.match(
            prompt, metas, MAX_PRELOADED_SKILLS,
        ).toMutableList()
        if (stack == BuildStack.REACT &&
            matched.none { it.id == FRONTEND_DEVELOPER_ID }
        ) {
            metas.firstOrNull { it.id == FRONTEND_DEVELOPER_ID }
                ?.let { matched += it }
        }
        return matched
    }

    /**
     * The site's inlined preload block. Bodies are capped (the
     * site inlines whole instructions; on-device the wire is a
     * phone on free lanes, so the cap is stated, never silent).
     */
    fun preloadBlock(skills: List<Skill>): String {
        if (skills.isEmpty()) return ""
        return buildString {
            append("\n\n## PRE-LOADED SKILLS FOR THIS REQUEST\n")
            append(
                "These bundled playbooks were loaded for this " +
                    "request; follow them. You do not need to " +
                    "read_skill them again",
            )
            if (skills.any {
                    it.meta.id == "frontend-design"
                }
            ) {
                append(
                    " — except frontend-design, whose read_skill " +
                        "call the app still requires before the " +
                        "first frontend file write",
                )
            }
            append(".\n")
            var budget = MAX_PRELOAD_BODY_CHARS
            for (skill in skills) {
                append("\n### Skill: ").append(skill.meta.id)
                    .append('\n').append(skill.meta.description)
                    .append("\n\n")
                val cap = minOf(MAX_SKILL_BODY_CHARS, budget)
                    .coerceAtLeast(0)
                if (skill.body.length <= cap) {
                    append(skill.body.trim()).append('\n')
                    budget -= skill.body.length
                } else if (cap > 0) {
                    append(skill.body.take(cap).trim())
                    append(
                        "\n[Skill truncated at $cap chars; " +
                            "read_skill \"${skill.meta.id}\" " +
                            "for the rest.]\n",
                    )
                    budget = 0
                } else {
                    append(
                        "[Body omitted: preload budget spent; " +
                            "read_skill \"${skill.meta.id}\" " +
                            "to load it.]\n",
                    )
                }
            }
        }.trimEnd()
    }

    // ------------------------------------------------------- PLAN/tasks

    /** Stable per-task marker so a resumed turn never duplicates. */
    internal fun turnMarker(task: String): String =
        "<!-- wba-turn:" + sha256Hex(task.trim()).take(16) + " -->"

    /**
     * Audit B7: task text safe to persist in PLAN.md/tasks.md
     * and read back into later prompts — secret-redacted, then
     * capped at [MAX_PLAN_TASK_CHARS] with the truncation
     * stated, never silent.
     */
    internal fun safePlanTask(task: String): String {
        val redacted = AgentToolPolicy.redactSecrets(task.trim())
        return if (redacted.length <= MAX_PLAN_TASK_CHARS) {
            redacted
        } else {
            redacted.take(MAX_PLAN_TASK_CHARS) +
                "\n[Task truncated at $MAX_PLAN_TASK_CHARS chars " +
                "in the persisted plan.]"
        }
    }

    /**
     * Persist PLAN.md + tasks.md in the project root and tick
     * scaffold checklist items that exist on disk. Returns true
     * when both files are present afterwards. Never throws for
     * a write failure — the caller reports it in the suffix.
     */
    fun persistPlan(
        files: ProjectFiles,
        task: String,
        stack: BuildStack,
        skillIds: List<String>,
        failures: MutableList<String>,
    ): Boolean {
        val marker = turnMarker(task)
        // Audit B7: only the redacted, capped task text is
        // persisted (marker still hashes the original, so
        // resume dedupe is unchanged).
        val safeTask = safePlanTask(task)
        var ok = true
        try {
            val plan = readRaw(files, PLAN_FILE)
            when {
                // Exists but unreadable/oversized: never clobber
                // a plan we could not read back.
                plan == null && files.exists(PLAN_FILE) -> {
                    ok = false
                    failures += "$PLAN_FILE: exists but " +
                        "unreadable; left untouched"
                }
                plan == null -> files.write(
                    PLAN_FILE,
                    initialPlan(safeTask, stack, skillIds, marker),
                )
                marker !in plan &&
                    plan.length < MAX_PLAN_FILE_CHARS ->
                    files.write(
                        PLAN_FILE,
                        plan.trimEnd() + "\n\n## Turn update\n\n" +
                            "Task: $safeTask\n\n" +
                            "Stack: ${stackName(stack)}\n\n" +
                            marker + "\n",
                    )
            }
        } catch (e: Exception) {
            ok = false
            failures += "$PLAN_FILE: ${e.message}"
        }
        try {
            val tasks = readRaw(files, TASKS_FILE)
            if (tasks == null && files.exists(TASKS_FILE)) {
                ok = false
                failures += "$TASKS_FILE: exists but " +
                    "unreadable; left untouched"
            } else {
                val updated = if (tasks == null) {
                    initialTasks(files, safeTask, stack, marker)
                } else {
                    var text = tickScaffoldTasks(files, tasks)
                    if (marker !in text &&
                        text.length < MAX_PLAN_FILE_CHARS
                    ) {
                        text = text.trimEnd() +
                            "\n\n## Turn update\n\n" +
                            "- [ ] $safeTask\n\n" +
                            marker + "\n"
                    }
                    text
                }
                if (updated != tasks) {
                    files.write(TASKS_FILE, updated)
                }
            }
        } catch (e: Exception) {
            ok = false
            failures += "$TASKS_FILE: ${e.message}"
        }
        return ok && files.exists(PLAN_FILE) &&
            files.exists(TASKS_FILE)
    }

    private fun initialPlan(
        task: String,
        stack: BuildStack,
        skillIds: List<String>,
        marker: String,
    ): String = buildString {
        append("# Plan\n\n")
        append("Task: ").append(task.trim()).append("\n\n")
        append("Stack: ").append(stackName(stack)).append("\n\n")
        append("ARCHITECTURE:\n")
        if (stack == BuildStack.REACT) {
            append(
                "React + TypeScript + Tailwind (Vite). Entry " +
                    "index.html -> /src/main.tsx -> src/App.tsx; " +
                    "styles in src/index.css plus Tailwind " +
                    "utility classes. Frontend-only unless the " +
                    "user asks for a backend.\n\n",
            )
            append("FILE OPERATIONS:\n")
            append(
                "Scaffold already seeded by the app (do not " +
                    "rewrite): package.json, vite.config.ts, " +
                    "tsconfig.json, index.html, src/main.tsx, " +
                    "src/App.tsx, src/index.css, " +
                    "src/vite-env.d.ts. Replace src/App.tsx " +
                    "with the real UI and add components/pages " +
                    "under src/ as needed. Keep src/App.tsx " +
                    "thin: split anything over about 300 " +
                    "lines into src/components/* (or pages/*) " +
                    "instead of one giant App.tsx. One " +
                    "write_file/append_file call carries " +
                    "about 12,000 chars: write the first " +
                    "chunk, then append_file the rest with " +
                    "expected_bytes = the file's current " +
                    "size from the last result; never rewrite " +
                    "a whole file with identical content.\n\n",
            )
            append("PARTS:\n")
            append(
                "1. Scaffold — files: package.json, " +
                    "vite.config.ts, tsconfig.json, index.html, " +
                    "src/main.tsx, src/index.css (done by app)\n",
            )
            append(
                "2. App UI — files: src/App.tsx (thin; plus " +
                    "src/components/*, src/pages/* as planned; " +
                    "no file over about 300 lines)\n",
            )
        } else {
            append(
                "Plain HTML/CSS/JS, explicitly requested. " +
                    "Entry index.html; keep it self-contained " +
                    "unless the user asks for more files.\n\n",
            )
            append("FILE OPERATIONS:\n")
            append("Write index.html (plus assets it names).\n\n")
            append("PARTS: none\n")
        }
        if (skillIds.isNotEmpty()) {
            append("\nPre-loaded skills: ")
                .append(skillIds.joinToString(", ")).append('\n')
        }
        append('\n').append(marker).append('\n')
    }

    private fun initialTasks(
        files: ProjectFiles,
        task: String,
        stack: BuildStack,
        marker: String,
    ): String = buildString {
        append("# Tasks\n\n")
        append("Task: ").append(task.trim()).append("\n\n")
        if (stack == BuildStack.REACT) {
            append("## Scaffold (seeded by app)\n")
            for ((path, _) in scaffoldFiles("app")) {
                append(if (files.exists(path)) "- [x] " else "- [ ] ")
                    .append(path).append('\n')
            }
            append("\n## Build\n")
            append(
                "- [ ] Implement the requested UI in " +
                    "src/App.tsx + src/components/* " +
                    "(thin App.tsx, no file over about " +
                    "300 lines; chunk large writes with " +
                    "append_file + expected_bytes)\n",
            )
            append("- [ ] Verify imports/exports resolve\n")
        } else {
            append("## Build\n")
            append(
                if (files.exists("index.html")) "- [x] "
                else "- [ ] ",
            ).append("index.html\n")
            append("- [ ] Verify the page renders standalone\n")
        }
        append('\n').append(marker).append('\n')
    }

    /** Tick `- [ ] <scaffold path>` items that now exist. */
    internal fun tickScaffoldTasks(
        files: ProjectFiles,
        tasks: String,
    ): String {
        var text = tasks
        for ((path, _) in scaffoldFiles("app")) {
            if (files.exists(path)) {
                text = text.replace("- [ ] $path", "- [x] $path")
            }
        }
        return text
    }

    /**
     * Capped, secret-redacted PLAN.md + tasks.md read-back for
     * the prompt (audit B7). Redaction runs BEFORE the excerpt
     * cap so a secret straddling the cap boundary cannot leak
     * its prefix; each file is first bounded to the plan-file
     * cap so redaction never scans an unbounded read.
     */
    fun planExcerpt(files: ProjectFiles): String {
        val plan = readRaw(files, PLAN_FILE).orEmpty().trim()
            .take(MAX_PLAN_FILE_CHARS)
        val tasks = readRaw(files, TASKS_FILE).orEmpty().trim()
            .take(MAX_PLAN_FILE_CHARS)
        if (plan.isEmpty() && tasks.isEmpty()) return ""
        val joined = AgentToolPolicy.redactSecrets(
            buildString {
                if (plan.isNotEmpty()) {
                    append("PLAN.md:\n").append(plan).append("\n\n")
                }
                if (tasks.isNotEmpty()) {
                    append("tasks.md:\n").append(tasks)
                }
            }.trim(),
        )
        return if (joined.length <= MAX_PLAN_EXCERPT_CHARS) {
            joined
        } else {
            // Head + tail: turn updates append at the END, so a
            // head-only excerpt hid every later turn's task once
            // the plan outgrew the cap and the model rebuilt
            // from the stale first plan.
            val marker = "\n[Plan excerpt truncated in the " +
                "middle; read PLAN.md / tasks.md in the " +
                "project for the rest.]\n"
            val head = MAX_PLAN_EXCERPT_CHARS / 2
            val tail = MAX_PLAN_EXCERPT_CHARS - head - marker.length
            joined.take(head) + marker +
                joined.takeLast(tail.coerceAtLeast(0))
        }
    }

    // ------------------------------------------------------------ prepare

    /**
     * One build turn's deterministic preparation, or null when
     * this is not a build turn (nothing seeded, nothing added
     * to the prompt). [projectName] is the session id, filling
     * the site scaffold's `__SESSION_ID__` slot.
     */
    fun prepare(
        files: ProjectFiles,
        prompt: String,
        mode: AgentMode,
        skillStore: SkillStore?,
        projectName: String,
    ): Prepared? {
        val existingStack = diskStack(files)
        // Audit B7: fresh projects seed only on an explicit
        // creation ask; an existing project also admits an
        // explicit continuation edit ("add a blog page") so
        // plan/preload keep working across build turns.
        val admitted = isBuildTurn(mode, prompt) ||
            (mode == AgentMode.CODER &&
                prompt.isNotBlank() &&
                Providers.classifyPrompt(prompt) ==
                TaskClass.CODING &&
                existingStack != null &&
                hasExplicitChangeAsk(prompt))
        if (!admitted) return null
        val stack = existingStack
            ?: detectPreferredBuildStack(prompt)
        val failures = ArrayList<String>()
        val scaffold = if (stack == BuildStack.REACT) {
            ensureScaffold(files, projectName)
        } else {
            ScaffoldResult(emptyList(), emptyList(), emptyList())
        }
        failures += scaffold.failures

        val metas = skillStore?.let {
            runCatching { it.list() }.getOrDefault(emptyList())
        }.orEmpty()
        val preloaded = preloadMetas(prompt, stack, metas)
        val loaded = preloaded.mapNotNull { meta ->
            skillStore?.let {
                runCatching { it.read(meta.id) }.getOrNull()
            }
        }
        // A meta whose body failed to load still gets named, so
        // the model can read_skill it; ids are the contract.
        val skillIds = preloaded.map { it.id }

        val planPersisted = persistPlan(
            files, prompt, stack, skillIds, failures,
        )

        val suffix = buildString {
            append("\n\n## Build scaffold (seeded by the app)\n")
            append("Stack for this project: ")
                .append(stackName(stack)).append(".\n")
            if (stack == BuildStack.REACT) {
                if (scaffold.written.isNotEmpty()) {
                    append(
                        "The app already wrote the deterministic " +
                            "scaffold files: ",
                    ).append(scaffold.written.joinToString(", "))
                        .append(
                            ". Do not rewrite them; replace " +
                                "src/App.tsx with the real UI " +
                                "and add files under src/. Never " +
                                "edit package.json / tsconfig.json " +
                                "/ vite.config.ts to silence " +
                                "errors.\n",
                        )
                } else {
                    append(
                        "The React scaffold files are already " +
                            "present on disk; build on them, do " +
                            "not recreate them. Present is not " +
                            "proven correct: if verify_build " +
                            "reports an entry/root mismatch in " +
                            "an existing file, fix that file.\n",
                    )
                }
                scaffold.corruptBackup?.let {
                    append(
                        "A corrupt package.json was backed " +
                            "aside as $it and replaced with the " +
                            "scaffold manifest.\n",
                    )
                }
            } else {
                append(
                    "Plain HTML was explicitly requested (or " +
                        "this project already is plain HTML): " +
                        "no React scaffold was seeded.\n",
                )
            }
            if (failures.isNotEmpty()) {
                append(
                    "Scaffold/plan seeding had failures " +
                        "(state this honestly, do not claim " +
                        "the files exist): ",
                ).append(failures.joinToString("; ")).append('\n')
            }
            if (planPersisted) {
                append(
                    "PLAN.md and tasks.md are persisted in " +
                        "the project root; keep tasks.md " +
                        "ticked off as files land.\n",
                )
            }
            val excerpt = planExcerpt(files)
            if (excerpt.isNotEmpty()) {
                append("\nPersisted plan:\n").append(excerpt)
                    .append('\n')
            }
            append(
                "\nFile size discipline: one write_file / " +
                    "append_file call carries about 12,000 " +
                    "chars. Build a bigger file in chunks — " +
                    "write_file the first chunk, then " +
                    "append_file each next chunk with " +
                    "expected_bytes = the file's current " +
                    "size (results report bytes/lines/sha256). " +
                    "Split any file over about 300 lines " +
                    "into components (thin src/App.tsx " +
                    "importing src/components/*); never " +
                    "rewrite a whole file with identical " +
                    "content — that is a no-op with no " +
                    "progress.",
            )
            append(preloadBlock(loaded))
            val namedOnly = skillIds.filter { id ->
                loaded.none { it.meta.id == id }
            }
            if (namedOnly.isNotEmpty()) {
                append(
                    "\n\nAlso matching this request (load " +
                        "with read_skill before acting): ",
                ).append(namedOnly.joinToString(", ")).append('.')
            }
            if (loaded.none { it.meta.id == "frontend-design" }) {
                append(
                    "\n\nBefore the first frontend file " +
                        "write, call read_skill with name " +
                        "\"frontend-design\" (mandatory; the " +
                        "app blocks that write until it has " +
                        "been read).",
                )
            }
        }
        return Prepared(
            stack = stack,
            scaffold = scaffold,
            preloadedSkillIds = skillIds,
            planPersisted = planPersisted,
            failures = failures,
            systemPromptSuffix = suffix,
        )
    }

    // ------------------------------------------------------------ helpers

    private fun stackName(stack: BuildStack): String =
        if (stack == BuildStack.REACT) {
            "React + TypeScript + Tailwind"
        } else {
            "plain HTML"
        }

    /**
     * Raw text of one fixed, non-secret project file, or null.
     * [ProjectFiles.read] returns a line-numbered view for the
     * model; scaffold/plan bookkeeping needs the bytes. Only
     * ever called with the constant paths above, resolved
     * through the sandbox fence, size-capped.
     */
    internal fun readRaw(
        files: ProjectFiles,
        path: String,
    ): String? = runCatching {
        // Never read through a symlink: PLAN.md -> src/App.tsx
        // would feed app code back as "the plan", and the
        // persist step would then append the plan into App.tsx.
        val lexical = java.io.File(files.root, path)
        if (java.nio.file.Files.isSymbolicLink(lexical.toPath())) {
            return@runCatching null
        }
        val file = files.resolve(path)
        // A symlink named PLAN.md must not become a read of a
        // secret file inside the project (the fence
        // ProjectFiles.read applies to its canonical target).
        if (!file.isFile || file.length() > MAX_RAW_BYTES ||
            ProjectFiles.isSecretPath(files.relative(file))
        ) {
            null
        } else {
            file.readText(Charsets.UTF_8)
        }
    }.getOrNull()

    private const val MAX_RAW_BYTES = 512L * 1024

    internal fun npmName(raw: String): String {
        val cleaned = raw.lowercase()
            .replace(Regex("[^a-z0-9-]+"), "-")
            .trim('-')
            .take(64)
            .trim('-')
        return cleaned.ifBlank { "app" }
    }

    private fun htmlEscape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
