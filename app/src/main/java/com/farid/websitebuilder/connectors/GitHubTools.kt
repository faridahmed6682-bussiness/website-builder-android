package com.farid.websitebuilder.connectors

import android.content.Context
import com.farid.websitebuilder.chat.GitHubToolHandler
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Agent-facing GitHub tools: the [ToolDefs.GITHUB_TOOLS] schemas executed
 * against [GitHubWork] / [GitHubClient] with whichever credential the
 * one-click device flow or the PAT fallback stored (encrypted, via
 * [ConnectorStore]).
 *
 * Fencing (see GitHubFence.kt): secret files are never read/written,
 * token-shaped material is refused in EVERY model-supplied string and
 * redacted on reads, repo/issue text is returned inside an untrusted-
 * content fence, new repos are always private, PRs are always drafts,
 * and there is no delete/merge/release/workflow-dispatch tool at all.
 * The token itself is read by the clients at call time and never
 * appears in results, errors or logs.
 *
 * Confirmation flags (pass-2 audit H1/H2, pass-3 H1): writes to a
 * repo's default branch, code-execution config writes, and
 * issue/comment/PR creation on repos not owned by the connected login
 * are refused unless the tool args carry the matching flag
 * ([GitHubConfirmationFlags.DEFAULT_BRANCH] /
 * [GitHubConfirmationFlags.EXECUTABLE_CONFIG] /
 * [GitHubConfirmationFlags.NON_OWNED_REPO]) = true. The three flags
 * are INDEPENDENT by design — this executor checks each risk
 * separately, so the chat layer can grant exactly one.
 *
 * CONTRACT for the chat layer that owns the confirmation gate
 * (pass-3 H1; the card/detail rendering lives there, not here):
 *  - Strip every model-supplied `confirm_*` value before dispatch; a
 *    flag the model can set itself is not a confirmation. The schemas
 *    in chat/ToolDefs.kt deliberately do not advertise them.
 *  - Inject ONLY the flag(s) for the risk(s) the card actually named
 *    to the user. One generic approval must NOT grant all three: a
 *    default-branch approval does not confirm executable config or a
 *    non-owned repo, and vice versa.
 *  - Build the card from the actual payload per tool, in Bengali:
 *    push → every file path (flag the [executableConfigPathsIn] ones,
 *    with content size/preview), write → path + branch resolved
 *    explicitly ("default branch" when `branch` is omitted) + content
 *    preview, issue/comment/PR → body preview + target number/base,
 *    create-branch → new/from names, create-repo → name/description.
 *    A card that does not disclose which risk applies is a blind
 *    confirmation, however the flags are injected.
 *  - No confirmer / background / timeout / dismissal = deny.
 *
 * [isAvailable] gates advertising: the engine only offers github_* tools
 * while GitHub is connected and unexpired (or expired-but-refreshable,
 * in which case [execute] refreshes first), and [execute] re-checks at
 * call time so a disconnect mid-turn cannot be raced.
 */
class GitHubToolExecutor(
    private val store: ConnectorStore,
    private val work: GitHubWork = GitHubWork(store),
    private val client: GitHubClient = GitHubClient(store),
    private val oauth: GitHubOAuth? = null,
) : GitHubToolHandler {

    constructor(context: Context) : this(
        ConnectorStore(context),
        oauth = GitHubOAuth(context),
    )

    override val isAvailable: Boolean
        get() = runCatching {
            val status = store.status(Connectors.GITHUB.id)
            status.connected && (!status.expired || status.expiredButRefreshable)
        }.getOrDefault(false)

    // Dedupe/pacing/login state is process-wide (see companion +
    // GitHubCreateDedupe below): a new executor is built per turn, so
    // per-instance state died exactly when the cross-turn retry it
    // exists for arrived (pass-3 M7).

    override suspend fun execute(toolName: String, args: JsonValue.Obj): String {
        if (!isAvailable) {
            throw IllegalStateException(
                "GitHub is not connected. Tell the user to connect it from " +
                    "the menu → Connectors → GitHub (one-click sign-in). " +
                    "Never ask the user for a token in chat.",
            )
        }
        // Expired-but-refreshable: mint a fresh token before dispatch
        // instead of dead-ending (M3).
        val status = store.status(Connectors.GITHUB.id)
        if (status.expiredButRefreshable) {
            val refresher = oauth ?: throw IllegalStateException(
                "GitHub connection expired. Tell the user to reconnect " +
                    "it from the menu → Connectors → GitHub.",
            )
            try {
                refresher.refreshAccessToken()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException(
                    "GitHub connection expired and could not be renewed. " +
                        "Tell the user to reconnect it from the menu → " +
                        "Connectors → GitHub.",
                )
            }
        }
        // Scan EVERY model-supplied string that could reach GitHub —
        // repo name/description, branch/head/base/ref, labels, paths —
        // not just bodies (H4). Redact the refusal like any other
        // fence message (pass-3 L5).
        try {
            for (value in collectStrings(args)) {
                requireNoSecretMaterial(value, "a tool argument")
            }
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException(
                redactSecrets(e.message ?: "Invalid GitHub tool argument"),
            )
        }

        if (toolName in MUTATING_TOOLS) paceMutations()

        // Dedupe key includes the connected account: the same create
        // under a different login is a different create (pass-3 M7).
        val dedupeKey = if (toolName in DEDUPED_TOOLS) {
            val account = store.status(Connectors.GITHUB.id).accountLabel
                ?: "unknown-account"
            account + "|" + toolName + "|" +
                collectStrings(args)
                    .joinToString("|") { "${it.length}:${it}" }
        } else {
            null
        }
        if (dedupeKey != null) {
            when (val claim = GitHubCreateDedupe.claim(
                dedupeKey,
                System.currentTimeMillis(),
            )) {
                is GitHubCreateDedupe.Claim.Cached -> return claim.text
                GitHubCreateDedupe.Claim.InFlight -> return
                    "[identical create is already in progress; " +
                        "not repeated. Check the result of the first " +
                        "call before retrying.]"
                GitHubCreateDedupe.Claim.Started -> Unit
            }
        }

        val result = try {
            dispatch(toolName, args)
        } catch (e: CancellationException) {
            // The create may have landed before cancellation: mark it
            // ambiguous so a retry verifies instead of duplicating.
            dedupeKey?.let {
                GitHubCreateDedupe.finishAmbiguous(
                    it,
                    System.currentTimeMillis(),
                )
            }
            throw e
        } catch (e: GitHubException) {
            if (dedupeKey != null) {
                // Network/5xx: the create may have succeeded
                // server-side. Cache the ambiguity, not a success
                // claim, so the retry verifies first (pass-3 M7).
                if (e.statusCode == 0 || e.statusCode >= 500) {
                    GitHubCreateDedupe.finishAmbiguous(
                        dedupeKey,
                        System.currentTimeMillis(),
                    )
                } else {
                    GitHubCreateDedupe.abandon(dedupeKey)
                }
            }
            throw IllegalStateException(mapGitHubError(e))
        } catch (e: IllegalArgumentException) {
            dedupeKey?.let { GitHubCreateDedupe.abandon(it) }
            // Fence/validation messages echo model-supplied paths/names;
            // redact before they reach history (M8).
            throw IllegalArgumentException(
                redactSecrets(e.message ?: "Invalid GitHub tool argument"),
            )
        } catch (e: Exception) {
            // Never propagate a raw exception (its message may echo
            // model/server text) into history (pass-3 L5).
            dedupeKey?.let {
                GitHubCreateDedupe.finishAmbiguous(
                    it,
                    System.currentTimeMillis(),
                )
            }
            throw IllegalStateException(
                "GitHub tool failed: " +
                    redactSecrets(e.message ?: e.javaClass.simpleName)
                        .take(300),
            )
        }
        val redacted = redactSecrets(result)
        if (dedupeKey != null) {
            GitHubCreateDedupe.finish(
                dedupeKey,
                redacted,
                System.currentTimeMillis(),
            )
        }
        return redacted
    }

    /** Space mutating calls out against secondary rate limits (M7). */
    private suspend fun paceMutations() {
        val wait = GitHubMutationPacing.reserve(
            System.currentTimeMillis(),
            MUTATION_SPACING_MS,
        )
        if (wait > 0) delay(wait)
    }

    /** Actionable, redacted error text per status class (M7/M8). */
    private fun mapGitHubError(e: GitHubException): String {
        val detail = redactSecrets(e.message ?: "").take(500)
        val waitSec = e.retryAfterSec ?: e.rateLimitResetEpochSec?.let {
            (it - System.currentTimeMillis() / 1_000L).coerceAtLeast(0L)
        }
        val base = when {
            e.isRateLimited ->
                "GitHub rate limit hit. Do not retry" +
                    (waitSec?.let { " for at least ${it}s" } ?: " immediately") +
                    "; tell the user to wait. Detail: $detail"
            e.statusCode == 401 ->
                "GitHub rejected the stored credential (HTTP 401). Tell " +
                    "the user to reconnect GitHub from the menu → " +
                    "Connectors. Do not retry. Detail: $detail"
            e.statusCode == 403 ->
                "GitHub refused this (HTTP 403: missing scope/permission, " +
                    "SSO, or branch protection). Retrying unchanged will " +
                    "not help; tell the user what was refused. " +
                    "Detail: $detail"
            e.statusCode == 404 ->
                "Not found, or the connected account has no access to it " +
                    "(HTTP 404; GitHub does not distinguish). Check " +
                    "owner/repo/branch names. Detail: $detail"
            e.statusCode == 409 ->
                "Conflict (HTTP 409): the file/branch changed since it " +
                    "was read. Re-read it and retry once with fresh " +
                    "state. Detail: $detail"
            e.statusCode == 422 ->
                "GitHub validation failed (HTTP 422: already exists, or " +
                    "invalid input). Do not retry unchanged. " +
                    "Detail: $detail"
            else -> "GitHub error (HTTP ${e.statusCode}): $detail"
        }
        return base
    }

    private fun collectStrings(value: JsonValue): List<String> = when (value) {
        is JsonValue.Str -> listOf(value.value)
        is JsonValue.Arr -> value.items.flatMap { collectStrings(it) }
        is JsonValue.Obj -> value.entries.values.flatMap { collectStrings(it) }
        else -> emptyList()
    }

    /**
     * H1(c): issue/comment/PR creation on a repo the connected login
     * does not own needs explicit user confirmation.
     */
    private suspend fun requireOwnedOrConfirmed(
        owner: String,
        args: JsonValue.Obj,
        what: String,
    ) {
        if (args.optBoolean(GitHubConfirmationFlags.NON_OWNED_REPO)) return
        val accountLabel = store.status(Connectors.GITHUB.id).accountLabel
        // Process-wide cache, keyed by account label so a reconnect
        // as a different login never reuses the old one (pass-3 M7).
        val login = synchronized(loginCacheLock) {
            cachedLogin?.takeIf { cachedLoginAccount == accountLabel }
        } ?: accountLabel
            ?: runCatching { client.me().login }.getOrNull()
        if (login != null) {
            synchronized(loginCacheLock) {
                cachedLogin = login
                cachedLoginAccount = accountLabel
            }
        }
        require(login != null && login.equals(owner, ignoreCase = true)) {
            "Refused: $what on $owner's repo needs explicit user " +
                "confirmation (confirm_non_owned_repo), because the " +
                "connected GitHub account does not own it. Do not set " +
                "that flag yourself."
        }
    }

    private fun moreNote(
        hasNext: Boolean,
        page: Int,
        nextPage: Int? = null,
    ): String =
        if (hasNext) {
            "\n[more available: request page ${nextPage ?: page + 1}]"
        } else {
            ""
        }

    private suspend fun dispatch(toolName: String, args: JsonValue.Obj): String =
        when (toolName) {
            ToolDefs.GITHUB_LIST_REPOS -> {
                val page = args.optInt("page", 1).coerceAtLeast(1)
                val result = work.listReposPage(
                    page = page,
                    perPage = args.optInt("per_page", 50),
                )
                if (result.items.isEmpty()) {
                    "No repositories accessible to the connected GitHub account." +
                        moreNote(result.hasNext, page, result.nextPage)
                } else {
                    // Descriptions are attacker-controlled text (M5).
                    fenceUntrusted(
                        "repositories",
                        result.items.joinToString("\n") { repo ->
                            buildString {
                                append(repo.fullName)
                                append(if (repo.private) " (private)" else " (public)")
                                append(" default=").append(repo.defaultBranch)
                                repo.description?.takeIf { it.isNotBlank() }
                                    ?.let {
                                        append(" — ")
                                            .append(oneLineGitHubText(it, 120))
                                    }
                                repo.htmlUrl?.let { append(" ").append(it) }
                            }
                        },
                    ) + moreNote(result.hasNext, page, result.nextPage)
                }
            }

            ToolDefs.GITHUB_CREATE_REPO -> {
                val name = args.requireString("name")
                val description = args.optStringOrNull("description")
                require(name.length <= 100) { "Repo name is too long" }
                val repo = work.createRepo(
                    name = name,
                    description = description,
                    autoInit = true,
                )
                // Server echoes are untrusted text (pass-3 M6):
                // one-line/redact them outside any fence.
                "Created private repo ${oneLineGitHubText(repo.fullName, 120)} " +
                    "(default branch ${oneLineGitHubText(repo.defaultBranch, 100)})" +
                    (repo.htmlUrl?.let { " ${oneLineGitHubText(it, 300)}" } ?: "") +
                    ". It stays private until the user makes it public on GitHub."
            }

            ToolDefs.GITHUB_READ_FILE -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val path = args.requireString("path")
                requireNotSecretPath(path)
                val file = work.readFile(
                    owner, repo, path, ref = args.optStringOrNull("ref"),
                )
                val text = file.contentText
                // The header path is server-supplied and git allows
                // newlines in filenames: one-line it so it cannot
                // inject lines above the fence (pass-3 M6).
                val safeHeader = oneLineGitHubText(
                    "$owner/$repo/${file.path}",
                    300,
                )
                if (text == null) {
                    "File $safeHeader (${file.sizeBytes} bytes) is " +
                        "binary or too large to return as text." +
                        (file.htmlUrl?.let {
                            " View: ${oneLineGitHubText(it, 300)}"
                        } ?: "")
                } else {
                    "# $safeHeader (${file.sizeBytes} bytes)\n" +
                        fenceUntrusted(safeHeader, text)
                }
            }

            ToolDefs.GITHUB_WRITE_FILE -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val path = args.requireString("path")
                val content = args["content"]?.asStringOrNull()
                    ?: throw IllegalArgumentException(
                        "github_write_file needs string content.",
                    )
                require(content.length <= MAX_WRITE_CHARS) {
                    "File content is too large for one tool call " +
                        "(${content.length} chars, max $MAX_WRITE_CHARS). " +
                        "Split the write."
                }
                requireNotSecretPath(path)
                val branch = args.optStringOrNull("branch")
                val written = work.writeFile(
                    owner = owner,
                    repo = repo,
                    path = path,
                    contentText = content,
                    message = args.requireString("message"),
                    branch = branch,
                    confirmDefaultBranch =
                        args.optBoolean(GitHubConfirmationFlags.DEFAULT_BRANCH),
                    confirmExecutableConfig =
                        args.optBoolean(GitHubConfirmationFlags.EXECUTABLE_CONFIG),
                )
                "Wrote ${oneLineGitHubText(written.path, 300)} " +
                    "in ${oneLineGitHubText("$owner/$repo", 200)}" +
                    (branch?.let { " on branch ${oneLineGitHubText(it, 200)}" }
                        ?: " on the default branch (user-confirmed)") +
                    (written.commitSha?.let { " (commit ${it.take(12)})" } ?: "") +
                    (written.htmlUrl?.let {
                        " ${oneLineGitHubText(it, 300)}"
                    } ?: "")
            }

            ToolDefs.GITHUB_CREATE_BRANCH -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val newBranch = args.requireString("new_branch")
                val fromBranch = args.optStringOrNull("from_branch")
                    ?: work.getRepo(owner, repo).defaultBranch
                val result = client.createBranch(owner, repo, newBranch, fromBranch)
                if (result.created) {
                    "Created branch $newBranch in $owner/$repo at " +
                        "${result.sha.take(12)} (from $fromBranch)."
                } else {
                    // Never claim a stale branch was freshly created (M10).
                    "Branch $newBranch in $owner/$repo ALREADY EXISTED at " +
                        "${result.sha.take(12)}; it was NOT created from " +
                        "$fromBranch and may be stale. Pick a new branch " +
                        "name if you need a fresh branch."
                }
            }

            ToolDefs.GITHUB_PUSH_FILES -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val branch = args.requireString("branch")
                val message = args.requireString("message")
                val items = args["files"]?.asArray()?.items
                    ?: throw IllegalArgumentException(
                        "github_push_files needs a files array.",
                    )
                require(items.size in 1..MAX_PUSH_FILES) {
                    "github_push_files takes 1-$MAX_PUSH_FILES files per commit."
                }
                val files = items.map { item ->
                    val obj = item.asObject()
                        ?: throw IllegalArgumentException(
                            "Each pushed file must be an object with path/content.",
                        )
                    val path = obj.requireString("path")
                    val content = obj["content"]?.asStringOrNull()
                        ?: throw IllegalArgumentException(
                            "Pushed file $path needs string content.",
                        )
                    requireNotSecretPath(path)
                    GitHubFilePush(path = path, content = content)
                }
                val totalChars = files.sumOf { it.content.length }
                require(totalChars <= MAX_PUSH_CHARS) {
                    "Pushed content is too large for one tool call " +
                        "($totalChars chars, max $MAX_PUSH_CHARS). Split the push."
                }
                val sha = client.pushFiles(
                    owner = owner,
                    repo = repo,
                    branch = branch,
                    files = files,
                    message = message,
                    confirmDefaultBranch =
                        args.optBoolean(GitHubConfirmationFlags.DEFAULT_BRANCH),
                    confirmExecutableConfig =
                        args.optBoolean(GitHubConfirmationFlags.EXECUTABLE_CONFIG),
                )
                "Pushed ${files.size} file(s) to $owner/$repo@$branch " +
                    "as commit ${sha.take(12)}: " +
                    files.joinToString(", ") { it.path }
            }

            ToolDefs.GITHUB_LIST_ISSUES -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val page = args.optInt("page", 1).coerceAtLeast(1)
                val result = work.listIssuesPage(
                    owner = owner,
                    repo = repo,
                    state = args.optString("state", "open").ifBlank { "open" },
                    page = page,
                    perPage = args.optInt("per_page", 30),
                )
                if (result.items.isEmpty()) {
                    "No issues in $owner/$repo for that state." +
                        moreNote(result.hasNext, page, result.nextPage)
                } else {
                    fenceUntrusted(
                        "issues in $owner/$repo",
                        result.items.joinToString("\n") { issue ->
                            buildString {
                                append("#").append(issue.number).append(' ')
                                append(oneLineGitHubText(issue.title))
                                append(" [").append(issue.state).append(']')
                                issue.authorLogin?.let { append(" by ").append(it) }
                                if (issue.labels.isNotEmpty()) {
                                    append(" labels=")
                                        .append(issue.labels.joinToString(","))
                                }
                                append(" comments=").append(issue.commentsCount)
                                issue.htmlUrl?.let { append(' ').append(it) }
                                issue.body?.takeIf { it.isNotBlank() }?.let {
                                    append("\n  ").append(it.take(500).replace("\n", "\n  "))
                                }
                            }
                        },
                    ) + moreNote(result.hasNext, page, result.nextPage)
                }
            }

            ToolDefs.GITHUB_CREATE_ISSUE -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val title = args.requireString("title")
                val body = args.optStringOrNull("body")
                require(title.length <= 256) { "Issue title is too long (max 256 chars)" }
                require((body?.length ?: 0) <= MAX_BODY_CHARS) {
                    "Issue body is too long (max $MAX_BODY_CHARS chars)"
                }
                val labels = (args["labels"]?.asArray()?.items ?: emptyList())
                    .mapNotNull { it.asStringOrNull()?.takeIf { s -> s.isNotBlank() } }
                require(labels.size <= 20 && labels.all { it.length <= 50 }) {
                    "Too many labels (max 20, each max 50 chars)"
                }
                requireOwnedOrConfirmed(owner, args, "creating an issue")
                val issue = work.createIssue(owner, repo, title, body, labels)
                // GitHub silently drops labels that do not exist or
                // are not permitted: say so instead of implying they
                // were applied (pass-3 L5).
                val droppedLabels = labels.filter { requested ->
                    issue.labels.none { it.equals(requested, ignoreCase = true) }
                }
                "Created issue #${issue.number} in " +
                    oneLineGitHubText("$owner/$repo", 200) +
                    (issue.htmlUrl?.let {
                        " ${oneLineGitHubText(it, 300)}"
                    } ?: "") +
                    (if (droppedLabels.isEmpty()) {
                        ""
                    } else {
                        ". Note: label(s) " +
                            droppedLabels.joinToString(", ") {
                                oneLineGitHubText(it, 50)
                            } +
                            " were not applied (they may not exist in " +
                            "this repo)"
                    }) + "\n" +
                    // Echoed title is server text: fence it (M6).
                    fenceUntrusted("created issue title", issue.title, 500)
            }

            ToolDefs.GITHUB_COMMENT_ISSUE -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val number = args.optInt("issue_number", 0)
                require(number > 0) { "issue_number must be positive." }
                val body = args.requireString("body")
                require(body.length <= MAX_BODY_CHARS) {
                    "Comment body is too long (max $MAX_BODY_CHARS chars)"
                }
                requireOwnedOrConfirmed(owner, args, "commenting")
                val comment = work.commentOnIssue(owner, repo, number, body)
                "Commented on $owner/$repo#$number" +
                    (comment.htmlUrl?.let { " $it" } ?: "")
            }

            ToolDefs.GITHUB_LIST_PULL_REQUESTS -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val page = args.optInt("page", 1).coerceAtLeast(1)
                val result = work.listPullRequestsPage(
                    owner = owner,
                    repo = repo,
                    state = args.optString("state", "open").ifBlank { "open" },
                    page = page,
                    perPage = args.optInt("per_page", 30),
                )
                if (result.items.isEmpty()) {
                    "No pull requests in $owner/$repo for that state." +
                        moreNote(result.hasNext, page, result.nextPage)
                } else {
                    fenceUntrusted(
                        "pull requests in $owner/$repo",
                        result.items.joinToString("\n") { pr ->
                            buildString {
                                append("#").append(pr.number).append(' ')
                                append(oneLineGitHubText(pr.title))
                                append(" [").append(pr.state)
                                if (pr.draft) append(", draft")
                                append(']')
                                if (pr.headRef != null || pr.baseRef != null) {
                                    append(' ').append(pr.headRef ?: "?")
                                        .append(" → ").append(pr.baseRef ?: "?")
                                }
                                pr.authorLogin?.let { append(" by ").append(it) }
                                pr.htmlUrl?.let { append(' ').append(it) }
                            }
                        },
                    ) + moreNote(result.hasNext, page, result.nextPage)
                }
            }

            ToolDefs.GITHUB_CREATE_DRAFT_PR -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val title = args.requireString("title")
                val body = args.optString("body", "")
                require(title.length <= 256) { "PR title is too long (max 256 chars)" }
                require(body.length <= MAX_BODY_CHARS) {
                    "PR body is too long (max $MAX_BODY_CHARS chars)"
                }
                val head = args.requireString("head")
                val base = args.optStringOrNull("base")
                    ?: work.getRepo(owner, repo).defaultBranch
                requireOwnedOrConfirmed(owner, args, "opening a pull request")
                val pr = work.createDraftPullRequest(
                    owner = owner,
                    repo = repo,
                    title = title,
                    head = head,
                    base = base,
                    body = body,
                    confirmExecutableConfig =
                        args.optBoolean(GitHubConfirmationFlags.EXECUTABLE_CONFIG),
                )
                "Opened DRAFT pull request #${pr.number} in " +
                    oneLineGitHubText("$owner/$repo", 200) +
                    " (${oneLineGitHubText(head, 200)} → " +
                    "${oneLineGitHubText(base, 200)})" +
                    (pr.htmlUrl?.let {
                        " ${oneLineGitHubText(it, 300)}"
                    } ?: "") +
                    ". The user reviews and merges it; the agent never " +
                    "merges.\n" +
                    fenceUntrusted("created PR title", pr.title, 500)
            }

            ToolDefs.GITHUB_ACTIONS_RUNS -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val page = args.optInt("page", 1).coerceAtLeast(1)
                val result = work.listActionsRunsPage(
                    owner = owner,
                    repo = repo,
                    branch = args.optStringOrNull("branch"),
                    status = args.optStringOrNull("status"),
                    page = page,
                    perPage = args.optInt("per_page", 20),
                )
                if (result.items.isEmpty()) {
                    "No GitHub Actions runs found in $owner/$repo." +
                        moreNote(result.hasNext, page, result.nextPage)
                } else {
                    // Run titles/branch names are untrusted text (M5).
                    fenceUntrusted(
                        "actions runs in $owner/$repo",
                        result.items.joinToString("\n") { run ->
                            buildString {
                                append("#").append(run.runNumber).append(' ')
                                append(
                                    oneLineGitHubText(
                                        run.displayTitle ?: run.name ?: "workflow",
                                    ),
                                )
                                append(" [").append(run.status ?: "?")
                                run.conclusion?.let { append('/').append(it) }
                                append(']')
                                run.branch?.let { append(" branch=").append(it) }
                                run.event?.let { append(" event=").append(it) }
                                run.createdAt?.let { append(" at ").append(it) }
                                run.htmlUrl?.let { append(' ').append(it) }
                            }
                        },
                    ) + moreNote(result.hasNext, page, result.nextPage) +
                        (result.totalCount?.let { "\n[total runs: $it]" } ?: "")
                }
            }

            ToolDefs.GITHUB_LIST_RELEASES -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val page = args.optInt("page", 1).coerceAtLeast(1)
                val result = work.listReleasesPage(
                    owner, repo, page = page,
                    perPage = args.optInt("per_page", 10),
                )
                if (result.items.isEmpty()) {
                    "No releases in $owner/$repo." +
                        moreNote(result.hasNext, page, result.nextPage)
                } else {
                    // Release/asset names are untrusted text (M5).
                    fenceUntrusted(
                        "releases in $owner/$repo",
                        result.items.joinToString("\n") { release ->
                            buildString {
                                append(oneLineGitHubText(release.tagName, 100))
                                release.name?.takeIf { it.isNotBlank() }
                                    ?.let {
                                        append(" — ")
                                            .append(oneLineGitHubText(it, 120))
                                    }
                                if (release.draft) append(" [draft]")
                                if (release.prerelease) append(" [prerelease]")
                                release.publishedAt?.let {
                                    append(" published ").append(it)
                                }
                                for (asset in release.assets) {
                                    append("\n  asset ")
                                        .append(oneLineGitHubText(asset.name, 120))
                                        .append(" (").append(asset.sizeBytes)
                                        .append(" bytes)")
                                    asset.downloadUrl?.let {
                                        append(' ').append(it)
                                    }
                                }
                                release.htmlUrl?.let { append("\n  ").append(it) }
                            }
                        },
                    ) + moreNote(result.hasNext, page, result.nextPage)
                }
            }

            else -> throw IllegalArgumentException("Unknown GitHub tool: $toolName")
        }

    private fun JsonValue.Obj.requireString(key: String): String =
        this[key]?.asStringOrNull()?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing required string argument: $key")

    private fun JsonValue.Obj.optStringOrNull(key: String): String? =
        this[key]?.asStringOrNull()?.takeIf { it.isNotBlank() }

    private companion object {
        const val MAX_PUSH_FILES = 50
        const val MAX_PUSH_CHARS = 512_000
        const val MAX_WRITE_CHARS = 512_000
        const val MAX_BODY_CHARS = 65_536
        const val MUTATION_SPACING_MS = 800L

        // Process-wide login cache (pass-3 M7), keyed by account label.
        val loginCacheLock = Any()
        var cachedLogin: String? = null
        var cachedLoginAccount: String? = null

        val MUTATING_TOOLS: Set<String> = setOf(
            ToolDefs.GITHUB_CREATE_REPO,
            ToolDefs.GITHUB_WRITE_FILE,
            ToolDefs.GITHUB_CREATE_BRANCH,
            ToolDefs.GITHUB_PUSH_FILES,
            ToolDefs.GITHUB_CREATE_ISSUE,
            ToolDefs.GITHUB_COMMENT_ISSUE,
            ToolDefs.GITHUB_CREATE_DRAFT_PR,
        )

        // Comments are deliberately NOT deduped (pass-3 M7): a
        // legitimate identical comment the user just confirmed must
        // actually post. Repo/issue/PR creates keep dedupe — an
        // identical repeat there is a retry, not a new intent.
        val DEDUPED_TOOLS: Set<String> = setOf(
            ToolDefs.GITHUB_CREATE_REPO,
            ToolDefs.GITHUB_CREATE_ISSUE,
            ToolDefs.GITHUB_CREATE_DRAFT_PR,
        )
    }
}

/**
 * Process-wide create dedupe (pass-3 M7). A new executor is built per
 * turn, so this state must outlive it: the retry it protects against
 * arrives in a later turn. Keys include the connected account.
 * Ambiguous failures (network/5xx/cancellation — the create may have
 * landed server-side) are cached as a verify-first warning, never as
 * a success claim. All operations are synchronised; an in-flight
 * identical create is refused rather than duplicated in parallel.
 */
internal object GitHubCreateDedupe {

    sealed class Claim {
        object Started : Claim()
        object InFlight : Claim()
        data class Cached(val text: String) : Claim()
    }

    private const val TTL_MS = 10 * 60 * 1_000L
    private const val MAX_ENTRIES = 32

    private val entries = mutableMapOf<String, Pair<Long, String>>()
    private val inFlight = mutableSetOf<String>()

    @Synchronized
    fun claim(key: String, nowMs: Long): Claim {
        val hit = entries[key]
        if (hit != null) {
            if (nowMs - hit.first < TTL_MS) return Claim.Cached(hit.second)
            entries.remove(key)
        }
        if (!inFlight.add(key)) return Claim.InFlight
        return Claim.Started
    }

    @Synchronized
    fun finish(key: String, result: String, nowMs: Long) {
        inFlight.remove(key)
        put(
            key,
            result + "\n[identical create already done moments ago; " +
                "not repeated]",
            nowMs,
        )
    }

    @Synchronized
    fun finishAmbiguous(key: String, nowMs: Long) {
        inFlight.remove(key)
        put(
            key,
            "[identical create was already attempted moments ago and " +
                "its outcome is unknown — it may have succeeded on " +
                "GitHub despite the error. Verify first (list " +
                "repos/issues/pull requests) instead of creating a " +
                "duplicate; do not retry this exact create blindly.]",
            nowMs,
        )
    }

    @Synchronized
    fun abandon(key: String) {
        inFlight.remove(key)
    }

    private fun put(key: String, text: String, nowMs: Long) {
        entries[key] = nowMs to text
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.minByOrNull { it.value.first }?.key ?: break
            entries.remove(oldest)
        }
    }

    /** Test-only reset. */
    @Synchronized
    fun clearForTest() {
        entries.clear()
        inFlight.clear()
    }
}

/**
 * Process-wide mutation pacing (pass-3 M7): reserve the next slot
 * atomically so parallel tool calls queue instead of racing the
 * spacing check. Returns how long the caller must wait.
 */
internal object GitHubMutationPacing {
    private var nextSlotMs = 0L

    @Synchronized
    fun reserve(nowMs: Long, spacingMs: Long): Long {
        val start = maxOf(nowMs, nextSlotMs)
        nextSlotMs = start + spacingMs
        return start - nowMs
    }

    /** Test-only reset. */
    @Synchronized
    fun clearForTest() {
        nextSlotMs = 0L
    }
}
