package com.farid.websitebuilder.connectors

import android.content.Context
import com.farid.websitebuilder.chat.GitHubToolHandler
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.JsonValue
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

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
 * release creation is owner-fenced, zipball import never writes
 * secret or sensitive/executable-config paths/content into the
 * project (overwrite imports card in the engine first), and
 * there is no delete/merge/workflow-dispatch tool at all.
 * The token itself is read by the clients at call time and never
 * appears in results, errors or logs.
 *
 * Confirmation flags (pass-2 audit H1/H2, pass-3 H1, pass-4 M2):
 * writes to a repo's default branch, code-execution config writes,
 * and EVERY mutation on a repo not owned by the connected login
 * (write/push/create-branch/issue/comment/PR) are refused unless
 * the tool args carry the matching flag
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
 *  - Inject ONLY the flag(s) for the risk(s) actually approved.
 *    Owner standing order (2026-12-15): default-branch and
 *    executable-config flags are auto-injected for the owner's
 *    own build work (no card), but NON_OWNED_REPO is never
 *    auto-injected and nothing cards GitHub writes, so
 *    non-owned writes are refused outright.
 *  - Build the card from the actual payload per tool, in Bengali:
 *    push → every file path (flag the [executableConfigPathsIn] ones,
 *    with content size/preview), write → path + branch resolved
 *    explicitly ("default branch" when `branch` is omitted) + content
 *    preview, issue/comment/PR → body preview + target number/base,
 *    create-branch → new/from names, create-repo → name/description.
 *    A card that does not disclose which risk applies is a blind
 *    confirmation, however the flags are injected.
 *  - No confirmer / background / timeout / dismissal = deny for
 *    anything that still cards (delete/destructive only).
 *
 * [isAvailable] gates advertising: the engine only offers github_*
 * tools while GitHub is connected, VERIFIED (pass-4 M7 — an
 * unverified credential is never tool-usable) and unexpired (or
 * expired-but-refreshable, in which case [execute] refreshes first),
 * and [execute] re-checks at call time so a disconnect mid-turn
 * cannot be raced.
 */
/**
 * Where github_import writes: the current chat's project sandbox.
 * Implemented by the wiring layer (it owns session -> project);
 * returns a human summary of written/skipped-existing files.
 *
 * [overwriteApproved] is the engine's card approval for this
 * exact call (threaded like the screenshot sink's, slice C
 * TOCTOU): overwrite=true ran card-free only when the
 * destination was absent/empty at probe time, and the zipball
 * download takes time, so the sink re-probes per file at write
 * time and replaces an existing file only when the user
 * actually approved the overwrite.
 */
fun interface GitHubImportSink {
    suspend fun importFiles(
        files: List<GhImportFile>,
        destPath: String?,
        overwrite: Boolean,
        overwriteApproved: Boolean,
    ): String
}

class GitHubToolExecutor(
    private val store: ConnectorStore,
    private val work: GitHubWork = GitHubWork(store),
    private val client: GitHubClient = GitHubClient(store),
    private val oauth: GitHubOAuth? = null,
    private val importSink: GitHubImportSink? = null,
    private val pollIntervalMs: Long = GitHubWork.DEFAULT_WAIT_POLL_INTERVAL_MS,
) : GitHubToolHandler {

    constructor(
        context: Context,
        importSink: GitHubImportSink? = null,
    ) : this(
        ConnectorStore(context),
        oauth = GitHubOAuth(context),
        importSink = importSink,
    )

    override val isAvailable: Boolean
        get() = runCatching {
            val status = store.status(Connectors.GITHUB.id)
            // Pass-4 M7: unverified = not advertised, matching the
            // ConnectorStore contract other connectors rely on.
            status.connected && status.verified &&
                (!status.expired || status.expiredButRefreshable)
        }.getOrDefault(false)

    // Dedupe/pacing/login state is process-wide (see companion +
    // GitHubCreateDedupe below): a new executor is built per turn, so
    // per-instance state died exactly when the cross-turn retry it
    // exists for arrived (pass-3 M7).

    override suspend fun execute(toolName: String, args: JsonValue.Obj): String {
        // Unknown tool: refuse before any refresh/pacing/dedupe
        // side effect (dispatch would only throw at the end).
        if (toolName !in ToolDefs.GITHUB_TOOLS) {
            throw IllegalArgumentException(
                "Unknown GitHub tool: " + oneLineGitHubText(toolName, 100),
            )
        }
        if (!isAvailable) {
            val current = store.status(Connectors.GITHUB.id)
            throw IllegalStateException(
                if (current.connected && !current.verified) {
                    "GitHub is connected but not verified, so its " +
                        "tools are disabled. Tell the user to re-verify " +
                        "or reconnect it from the menu → Connectors → " +
                        "GitHub. Never ask the user for a token in chat."
                } else {
                    "GitHub is not connected. Tell the user to connect " +
                        "it from the menu → Connectors → GitHub " +
                        "(one-click sign-in). Never ask the user for a " +
                        "token in chat."
                },
            )
        }
        // Expired-but-refreshable (or expiring within the safety
        // buffer, pass-4 L3): mint a fresh token before dispatch
        // instead of dead-ending or dying mid-push.
        val status = store.status(Connectors.GITHUB.id)
        val expiringSoon = status.hasRefreshToken &&
            status.expiresAtEpochMs in
            1..(System.currentTimeMillis() + EXPIRY_BUFFER_MS)
        if (status.expiredButRefreshable || (expiringSoon && oauth != null)) {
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

        // Dedupe key (pass-4 M8): SHA-256 of the canonical full
        // args (keys, numbers, booleans included — string values
        // alone collided) plus a credential identity that is never
        // a shared "unknown-account". Only the hash is retained,
        // never issue/PR bodies.
        val dedupeKey = if (toolName in DEDUPED_TOOLS) {
            gitHubDedupeKey(credentialIdentity(), toolName, args)
        } else {
            null
        }
        if (dedupeKey != null) {
            when (val claim = GitHubCreateDedupe.claim(
                dedupeKey,
                monotonicMs(),
            )) {
                is GitHubCreateDedupe.Claim.Cached -> return claim.text
                GitHubCreateDedupe.Claim.InFlight -> return (
                    "[identical create is already in progress; " +
                        "not repeated. Check the result of the first " +
                        "call before retrying.]"
                    )
                GitHubCreateDedupe.Claim.Started -> Unit
            }
        }

        // Pin BEFORE pacing (pass-5 M2): the pacing wait is the
        // widest credential-swap window. ANY failure/cancellation
        // before dispatch abandons the dedupe claim: the old code
        // only abandoned on two named paths, so cancelling during
        // the pacing delay leaked the in-flight entry and every
        // identical create was refused as "already in progress"
        // until process death.
        val pin = try {
            val captured = captureCredentialPin()
            // Pacing AFTER dedupe/validation (pass-4 L5): a cached
            // or invalid mutation must not consume a slot and
            // delay real ones, and the reserved wait is capped.
            if (toolName in MUTATING_TOOLS && !paceMutations()) {
                throw IllegalStateException(
                    "Too many GitHub mutations in parallel. Wait a few " +
                        "seconds and retry; do not run them all at once.",
                )
            }
            // Re-check immediately before dispatch (pass-5 M2);
            // clients keep re-checking before every request.
            // Nothing was sent, so the claim is abandoned.
            if (!captured.isCurrent()) {
                throw IllegalStateException(
                    "GitHub credential changed before the tool ran; " +
                        "nothing was sent. Retry the tool call.",
                )
            }
            captured
        } catch (e: Throwable) {
            dedupeKey?.let { GitHubCreateDedupe.abandon(it) }
            throw e
        }
        val result = try {
            dispatchWithRefreshRetry(toolName, args, pin)
        } catch (e: CancellationException) {
            // The create may have landed before cancellation: mark it
            // ambiguous so a retry verifies instead of duplicating.
            dedupeKey?.let {
                GitHubCreateDedupe.finishAmbiguous(
                    it,
                    monotonicMs(),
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
                        monotonicMs(),
                    )
                } else {
                    GitHubCreateDedupe.abandon(dedupeKey)
                }
            }
            throw IllegalStateException(mapGitHubError(e, toolName))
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
                    monotonicMs(),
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
                monotonicMs(),
            )
        }
        return redacted
    }

    /**
     * Monotonic milliseconds for dedupe/pacing TTLs (pass-5 L5):
     * wall clock set backwards must not cache a create forever or
     * wedge pacing.
     */
    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * Pass-5 M2: pin the credential this execute was checked
     * under. Captured AFTER any pre-dispatch refresh; re-checked
     * by both clients before every request (see
     * [GitHubCredentialPin]), so a disconnect/reconnect — even to
     * an unverified credential — during pacing or mid-push
     * refuses instead of executing under the new credential.
     */
    private fun captureCredentialPin(): GitHubCredentialPin {
        val generation = store.generation(Connectors.GITHUB.id)
        val token = store.tokenFor(Connectors.GITHUB.id)
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException(
                "GitHub is not connected. Tell the user to connect " +
                    "it from the menu → Connectors → GitHub.",
            )
        val status = store.status(Connectors.GITHUB.id)
        if (!status.connected || !status.verified) {
            throw IllegalStateException(
                "GitHub is connected but not verified, so its " +
                    "tools are disabled. Tell the user to re-verify " +
                    "or reconnect it from the menu → Connectors → " +
                    "GitHub. Never ask the user for a token in chat.",
            )
        }
        return GitHubCredentialPin(token) {
            val now = store.status(Connectors.GITHUB.id)
            store.generation(Connectors.GITHUB.id) == generation &&
                now.connected && now.verified &&
                store.tokenFor(Connectors.GITHUB.id) == token
        }
    }

    /**
     * Space mutating calls out against secondary rate limits (M7).
     * Returns false when the queue is already too deep (pass-4 L5:
     * the reserved wait must be bounded under parallel calls).
     */
    private suspend fun paceMutations(): Boolean {
        val wait = GitHubMutationPacing.reserve(
            monotonicMs(),
            MUTATION_SPACING_MS,
            MAX_PACING_WAIT_MS,
        )
        if (wait < 0) return false
        if (wait > 0) delay(wait)
        return true
    }

    /**
     * Credential identity for dedupe/login-cache keying (pass-4
     * M3/M8): store generation (bumped on every save/disconnect)
     * plus connected-at/label. Never a shared unknown bucket — a
     * credential with no distinguishing metadata gets a one-off
     * identity, so it simply never dedupes against anyone.
     */
    private fun credentialIdentity(): String {
        val status = store.status(Connectors.GITHUB.id)
        val generation = store.generation(Connectors.GITHUB.id)
        return when {
            generation != 0L -> "gen:$generation"
            status.connectedAtEpochMs != 0L ->
                "at:${status.connectedAtEpochMs}:${status.accountLabel}"
            !status.accountLabel.isNullOrBlank() ->
                "label:${status.accountLabel}"
            else -> "unidentified:${System.nanoTime()}"
        }
    }

    /**
     * Dispatch, refreshing once on a 401 when a refresh token is
     * stored (pass-4 L3): a token expiring mid-push otherwise
     * dead-ends as "reconnect" even though renewal was possible.
     * A 401 means the request was rejected, not landed, so one
     * retry cannot duplicate a mutation.
     */
    private suspend fun dispatchWithRefreshRetry(
        toolName: String,
        args: JsonValue.Obj,
        pin: GitHubCredentialPin,
    ): String = try {
        withContext(pin) { dispatch(toolName, args) }
    } catch (e: GitHubException) {
        val refresher = oauth
        if (e.statusCode != 401 || refresher == null ||
            !store.status(Connectors.GITHUB.id).hasRefreshToken ||
            // A pin refusal is also a 401: never "refresh" past a
            // credential swap (pass-5 M2).
            !pin.isCurrent()
        ) {
            throw e
        }
        refresher.refreshAccessToken()
        // Same grant, new access token: re-pin and retry once.
        withContext(captureCredentialPin()) { dispatch(toolName, args) }
    }

    /** Actionable, redacted error text per status class (M7/M8). */
    private fun mapGitHubError(
        e: GitHubException,
        toolName: String? = null,
    ): String {
        // Redacted AND one-lined/fence-neutralised (pass-4 L4).
        val detail = oneLineGitHubText(e.message ?: "", 500)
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
            e.statusCode == 403 &&
                toolName == ToolDefs.GITHUB_CREATE_REPO ->
                "GitHub refused creating a new repository (HTTP 403). " +
                    "The Nexus Agent 6682 GitHub App needs the " +
                    "'Repository creation' permission set to Read and " +
                    "write (or 'Administration' Read and write) in " +
                    "GitHub Settings, Developer settings, GitHub Apps, " +
                    "Nexus Agent 6682, Permissions. After saving, " +
                    "accept the updated permissions on the installation " +
                    "then Disconnect and One-click connect again in Connectors (or use a PAT with repo scope). Do not use " +
                    "the browser and do not retry until that " +
                    "permission is granted. Detail: $detail"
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

    private fun collectStrings(
        value: JsonValue,
        depth: Int = 0,
    ): List<String> {
        // Same depth cap as canonicalGitHubArgs: a deeply nested
        // arg tree must fail as an argument error, not overflow
        // the stack in the secret scan that runs before it.
        require(depth <= 64) { "Tool arguments nested too deeply" }
        return when (value) {
            is JsonValue.Str -> listOf(value.value)
            is JsonValue.Arr ->
                value.items.flatMap { collectStrings(it, depth + 1) }
            is JsonValue.Obj ->
                value.entries.values.flatMap { collectStrings(it, depth + 1) }
            else -> emptyList()
        }
    }

    /**
     * H1(c) + pass-4 M2: EVERY mutation (write/push/create-branch/
     * issue/comment/PR) on a repo the connected login does not own
     * needs explicit user confirmation.
     */
    private suspend fun requireOwnedOrConfirmed(
        owner: String,
        args: JsonValue.Obj,
        what: String,
    ) {
        if (args.optBoolean(GitHubConfirmationFlags.NON_OWNED_REPO)) return
        val status = store.status(Connectors.GITHUB.id)
        // Cache key is the credential identity (pass-4 M3): store
        // generation + connected-at + label. A null label is never
        // a shared cache key, so disconnect/reconnect as a
        // different account can never reuse the previous login.
        val identity = credentialIdentity()
        val cached = synchronized(loginCacheLock) {
            cachedLogin?.takeIf { cachedLoginIdentity == identity }
        }
        // The account label is trusted as the login ONLY when the
        // credential is verified (it was set from GET /user then);
        // otherwise ask GitHub (pass-4 M3).
        val login = cached
            ?: status.accountLabel?.takeIf { status.verified }
            ?: try {
                client.me().login
            } catch (e: CancellationException) {
                // runCatching swallowed cancellation and turned a
                // stopped turn into a bogus "not owned" refusal.
                throw e
            } catch (e: Exception) {
                null
            }
        if (login != null && !identity.startsWith("unidentified:")) {
            synchronized(loginCacheLock) {
                cachedLogin = login
                cachedLoginIdentity = identity
            }
        }
        require(gitHubLoginOwnsOwner(login, owner)) {
            "Refused: $what on ${oneLineGitHubText(owner, 100)}'s repo " +
                "needs explicit user confirmation " +
                "(confirm_non_owned_repo), because the connected " +
                "GitHub account does not own it. Do not set that " +
                "flag yourself."
        }
    }

    private fun moreNote(
        hasNext: Boolean,
        page: Int,
        nextPage: Int? = null,
    ): String =
        if (hasNext) {
            val next = nextPage
                ?: if (page < Int.MAX_VALUE) page + 1 else page
            "\n[more available: request page $next]"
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
                                append(oneLineGitHubText(repo.fullName, 200))
                                append(if (repo.private) " (private)" else " (public)")
                                append(" default=").append(oneLineGitHubText(repo.defaultBranch, 100))
                                repo.description?.takeIf { it.isNotBlank() }
                                    ?.let {
                                        append(" — ")
                                            .append(oneLineGitHubText(it, 120))
                                    }
                                safeGitHubUrl(repo.htmlUrl)?.let { append(" ").append(it) }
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
                    (safeGitHubUrl(repo.htmlUrl)?.let { " $it" } ?: "") +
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
                        (safeGitHubUrl(file.htmlUrl)?.let {
                            " View: $it"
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
                requireOwnedOrConfirmed(owner, args, "writing a file")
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
                        ?: " on the default branch") +
                    (written.commitSha?.let {
                        " (commit ${gitHubShortSha(it)})"
                    } ?: "") +
                    (safeGitHubUrl(written.htmlUrl)?.let {
                        " $it"
                    } ?: "")
            }

            ToolDefs.GITHUB_CREATE_BRANCH -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val newBranch = args.requireString("new_branch")
                requireOwnedOrConfirmed(owner, args, "creating a branch")
                val fromBranch = args.optStringOrNull("from_branch")
                    ?: work.getRepo(owner, repo).defaultBranch
                val result = client.createBranch(owner, repo, newBranch, fromBranch)
                if (result.created) {
                    "Created branch ${oneLineGitHubText(newBranch, 200)} " +
                        "in ${oneLineGitHubText("$owner/$repo", 200)} at " +
                        "${gitHubShortSha(result.sha)} " +
                        "(from ${oneLineGitHubText(fromBranch, 200)})."
                } else {
                    // Never claim a stale branch was freshly created (M10).
                    "Branch ${oneLineGitHubText(newBranch, 200)} in " +
                        "${oneLineGitHubText("$owner/$repo", 200)} " +
                        "ALREADY EXISTED at ${gitHubShortSha(result.sha)}; " +
                        "it was NOT created from " +
                        "${oneLineGitHubText(fromBranch, 200)} and may " +
                        "be stale. Pick a new branch name if you need " +
                        "a fresh branch."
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
                val totalChars = files.sumOf { it.content.length.toLong() }
                require(totalChars <= MAX_PUSH_CHARS) {
                    "Pushed content is too large for one tool call " +
                        "($totalChars chars, max $MAX_PUSH_CHARS). Split the push."
                }
                requireOwnedOrConfirmed(owner, args, "pushing files")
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
                "Pushed ${files.size} file(s) to " +
                    "${oneLineGitHubText("$owner/$repo", 200)}@" +
                    "${oneLineGitHubText(branch, 200)} " +
                    "as commit ${gitHubShortSha(sha)}: " +
                    files.joinToString(", ") {
                        oneLineGitHubText(it.path, 300)
                    }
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
                                append(" [").append(oneLineGitHubText(issue.state, 50)).append(']')
                                issue.authorLogin?.let { append(" by ").append(oneLineGitHubText(it, 100)) }
                                if (issue.labels.isNotEmpty()) {
                                    append(" labels=")
                                        .append(oneLineGitHubText(issue.labels.joinToString(","), 200))
                                }
                                append(" comments=").append(issue.commentsCount)
                                safeGitHubUrl(issue.htmlUrl)?.let { append(' ').append(it) }
                                issue.body?.takeIf { it.isNotBlank() }?.let {
                                    // Redact BEFORE truncating: cutting
                                    // first can slice a quoted secret
                                    // assignment so neither pattern
                                    // matches and the value leaks.
                                    append("\n  ").append(
                                        redactSecrets(it).take(500)
                                            .replace("\n", "\n  "),
                                    )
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
                val labelItems = args["labels"]?.let { raw ->
                    raw.asArray()?.items
                        ?: throw IllegalArgumentException(
                            "labels must be an array of strings.",
                        )
                } ?: emptyList()
                val labels = labelItems.map { item ->
                    item.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException(
                            "labels must be an array of strings.",
                        )
                }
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
                    (safeGitHubUrl(issue.htmlUrl)?.let {
                        " $it"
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
                "Commented on ${oneLineGitHubText("$owner/$repo", 200)}" +
                    "#$number" +
                    (safeGitHubUrl(comment.htmlUrl)?.let { " $it" } ?: "")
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
                                append(" [").append(oneLineGitHubText(pr.state, 50))
                                if (pr.draft) append(", draft")
                                append(']')
                                if (pr.headRef != null || pr.baseRef != null) {
                                    append(' ').append(oneLineGitHubText(pr.headRef ?: "?", 200))
                                        .append(" → ")
                                        .append(oneLineGitHubText(pr.baseRef ?: "?", 200))
                                }
                                pr.authorLogin?.let { append(" by ").append(oneLineGitHubText(it, 100)) }
                                safeGitHubUrl(pr.htmlUrl)?.let { append(' ').append(it) }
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
                (if (pr.draft) {
                    "Opened DRAFT pull request #${pr.number} in "
                } else {
                    // Server did not confirm draft: never claim it.
                    "Opened pull request #${pr.number} in "
                }) +
                    oneLineGitHubText("$owner/$repo", 200) +
                    " (${oneLineGitHubText(head, 200)} → " +
                    "${oneLineGitHubText(base, 200)})" +
                    (safeGitHubUrl(pr.htmlUrl)?.let {
                        " $it"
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
                                append("#").append(run.runNumber)
                                append(" run_id=").append(run.id).append(' ')
                                append(
                                    oneLineGitHubText(
                                        run.displayTitle ?: run.name ?: "workflow",
                                    ),
                                )
                                append(" [").append(oneLineGitHubText(run.status ?: "?", 50))
                                run.conclusion?.let {
                                    append('/').append(oneLineGitHubText(it, 50))
                                }
                                append(']')
                                run.branch?.let {
                                    append(" branch=")
                                        .append(oneLineGitHubText(it, 200))
                                }
                                run.headSha?.takeIf { it.isNotBlank() }?.let {
                                    append(" sha=").append(gitHubShortSha(it))
                                }
                                run.event?.let {
                                    append(" event=")
                                        .append(oneLineGitHubText(it, 100))
                                }
                                run.createdAt?.let {
                                    append(" at ")
                                        .append(oneLineGitHubText(it, 50))
                                }
                                safeGitHubUrl(run.htmlUrl)?.let { append(' ').append(it) }
                            }
                        },
                    ) + moreNote(result.hasNext, page, result.nextPage) +
                        (result.totalCount?.let { "\n[total runs: $it]" } ?: "")
                }
            }

            ToolDefs.GITHUB_ACTIONS_LOGS -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val runId = args["run_id"]?.asLongOrNull()?.takeIf { it > 0L }
                    ?: throw IllegalArgumentException("github_actions_logs requires a positive run_id.")
                val requestedJobId = args["job_id"]?.asLongOrNull()?.takeIf { it > 0L }
                formatRunDiagnostics(work, owner, repo, runId, requestedJobId)
            }

            ToolDefs.GITHUB_ACTIONS_WAIT_AND_LOGS -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val branch = args.optStringOrNull("branch")
                val headSha = args.optStringOrNull("head_sha")
                val runId = args["run_id"]?.asLongOrNull()?.takeIf { it > 0L }
                val requestedJobId = args["job_id"]?.asLongOrNull()?.takeIf { it > 0L }
                val timeoutSeconds = args.optInt(
                    "timeout_seconds",
                    GitHubWork.DEFAULT_WAIT_TIMEOUT_SECONDS,
                ).coerceIn(
                    GitHubWork.MIN_WAIT_TIMEOUT_SECONDS,
                    GitHubWork.MAX_WAIT_TIMEOUT_SECONDS,
                )
                val wait = work.waitForActionsRun(
                    owner = owner,
                    repo = repo,
                    branch = branch,
                    headSha = headSha,
                    runId = runId,
                    timeoutSeconds = timeoutSeconds,
                    pollIntervalMs = pollIntervalMs,
                )
                val run = wait.run
                if (run == null) {
                    "CI NO_RUN — No GitHub Actions workflow run found in $owner/$repo" +
                        (branch?.let { " on branch ${oneLineGitHubText(it, 120)}" } ?: "") +
                        (headSha?.let { " for sha=${oneLineGitHubText(it, 40)}" } ?: "") +
                        (runId?.let { " for run_id=$it" } ?: "") +
                        " after ${wait.elapsedMs / 1000}s (${wait.polls} polls). " +
                        "Verify a workflow file exists under .github/workflows/ " +
                        "(or create one with github_setup_ci_workflow) and that the push landed."
                } else {
                    val runMeta = buildString {
                        append("run_id=").append(run.id)
                        append(" #").append(run.runNumber)
                        append(" [").append(oneLineGitHubText(run.status ?: "?", 40))
                        append('/').append(oneLineGitHubText(run.conclusion ?: "pending", 40))
                        append(']')
                        run.branch?.let {
                            append(" branch=").append(oneLineGitHubText(it, 120))
                        }
                        run.headSha?.takeIf { it.isNotBlank() }?.let {
                            append(" sha=").append(gitHubShortSha(it))
                        }
                        safeGitHubUrl(run.htmlUrl)?.let { append(' ').append(it) }
                    }
                    val runTitle = oneLineGitHubText(
                        run.displayTitle ?: run.name ?: "workflow",
                        160,
                    )
                    when {
                        wait.timedOut ->
                            "CI PENDING — $runMeta ($runTitle). Still running after " +
                                "${wait.elapsedMs / 1000}s (${wait.polls} polls). " +
                                "Call github_actions_wait_and_logs with run_id=${run.id} to continue waiting."
                        run.isSuccess ->
                            "CI PASSED — $runMeta ($runTitle) completed in " +
                                "${wait.elapsedMs / 1000}s (${wait.polls} polls)."
                        else ->
                            "CI FAIL — $runMeta ($runTitle) completed in " +
                                "${wait.elapsedMs / 1000}s (${wait.polls} polls).\n" +
                                formatRunDiagnostics(work, owner, repo, run.id, requestedJobId)
                    }
                }
            }

            ToolDefs.GITHUB_SETUP_CI_WORKFLOW -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val rawPath = args.optStringOrNull("path")?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: GitHubWork.DEFAULT_CI_WORKFLOW_PATH
                val safePath = rawPath.trimStart('/')
                require(
                    '\\' !in safePath && ".." !in safePath.split('/') &&
                        GitHubWork.WORKFLOW_FILE_PATH_RE.matches(safePath),
                ) {
                    "Workflow path must be a single .yml/.yaml file under .github/workflows/."
                }
                requireOwnedOrConfirmed(owner, args, "setting up a CI workflow")
                val nodeVersion = args.optStringOrNull("node_version") ?: "20"
                val packageManager = args.optStringOrNull("package_manager") ?: "npm"
                val runTypecheck = args["run_typecheck"]?.asBooleanOrNull() ?: true
                val runLint = args["run_lint"]?.asBooleanOrNull() ?: false
                val yaml = GitHubWork.buildWebCiWorkflowYaml(
                    nodeVersion = nodeVersion,
                    packageManager = packageManager,
                    runTypecheck = runTypecheck,
                    runLint = runLint,
                )
                val branch = args.optStringOrNull("branch")
                val message = "ci: add GitHub Actions build workflow ($safePath)"
                val written = work.writeFile(
                    owner = owner,
                    repo = repo,
                    path = safePath,
                    contentText = yaml,
                    message = message,
                    branch = branch,
                    confirmDefaultBranch =
                        args.optBoolean(GitHubConfirmationFlags.DEFAULT_BRANCH),
                    confirmExecutableConfig =
                        args.optBoolean(GitHubConfirmationFlags.EXECUTABLE_CONFIG),
                )
                "Wrote CI workflow ${oneLineGitHubText(written.path, 200)} " +
                    "in ${oneLineGitHubText("$owner/$repo", 200)}" +
                    (branch?.let { " on branch ${oneLineGitHubText(it, 200)}" }
                        ?: " on the default branch") +
                    (written.commitSha?.let {
                        " (commit ${gitHubShortSha(it)})"
                    } ?: "") +
                    " [node=$nodeVersion, pm=$packageManager, typecheck=$runTypecheck, lint=$runLint]." +
                    (safeGitHubUrl(written.htmlUrl)?.let { " $it" } ?: "") +
                    " Push changes and call github_actions_wait_and_logs to verify the build."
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
                                    append(" published ")
                                        .append(oneLineGitHubText(it, 50))
                                }
                                for (asset in release.assets) {
                                    append("\n  asset ")
                                        .append(oneLineGitHubText(asset.name, 120))
                                        .append(" (").append(asset.sizeBytes)
                                        .append(" bytes)")
                                    safeGitHubUrl(asset.downloadUrl)?.let {
                                        append(' ').append(it)
                                    }
                                }
                                safeGitHubUrl(release.htmlUrl)?.let { append("\n  ").append(it) }
                            }
                        },
                    ) + moreNote(result.hasNext, page, result.nextPage)
                }
            }

            ToolDefs.GITHUB_CODE_SEARCH -> {
                val result = work.codeSearch(
                    query = args.requireString("query"),
                    repoFullName = args.optStringOrNull("repo"),
                    perPage = args.optInt("per_page", 20),
                )
                // Secret-path hits never surface, even as a path.
                val visible = result.items.filter {
                    !isSecretRepoPath(it.path)
                }
                val hidden = result.items.size - visible.size
                if (visible.isEmpty()) {
                    "No code matches found" +
                        (if (result.totalCount > 0) {
                            " on this page (${result.totalCount} " +
                                "total on GitHub)"
                        } else {
                            ""
                        }) +
                        ". Try different search words."
                } else {
                    fenceUntrusted(
                        "code search results",
                        visible.joinToString("\n") { item ->
                            buildString {
                                append(
                                    oneLineGitHubText(
                                        item.repoFullName, 200,
                                    ),
                                )
                                append(' ')
                                append(oneLineGitHubText(item.path, 300))
                                safeGitHubUrl(item.htmlUrl)?.let {
                                    append(' ').append(it)
                                }
                                for (fragment in item.fragments) {
                                    append("\n  ").append(
                                        redactSecrets(fragment)
                                            .replace("\n", "\n  "),
                                    )
                                }
                            }
                        },
                    ) + "\n[${visible.size} shown of " +
                        "${result.totalCount} total" +
                        (if (hidden > 0) {
                            "; $hidden secret-path hit(s) hidden"
                        } else {
                            ""
                        }) +
                        (if (result.incomplete) {
                            "; GitHub marked results incomplete"
                        } else {
                            ""
                        }) + "]"
                }
            }

            ToolDefs.GITHUB_RELEASE -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val tag = args.requireString("tag")
                // A release mutates the target repo: non-owned
                // is refused outright (NON_OWNED_REPO is never
                // auto-injected by the engine).
                requireOwnedOrConfirmed(
                    owner, args, "creating a release",
                )
                val release = work.createRelease(
                    owner = owner,
                    repo = repo,
                    tag = tag,
                    name = args.optStringOrNull("name"),
                    body = args.optStringOrNull("body"),
                    targetCommitish =
                        args.optStringOrNull("target_commitish"),
                    draft = args.optBoolean("draft", false),
                    prerelease = args.optBoolean("prerelease", false),
                )
                "Created " +
                    (if (release.draft) "DRAFT " else "") +
                    "release ${oneLineGitHubText(release.tagName, 100)}" +
                    (release.name?.takeIf { it.isNotBlank() }?.let {
                        " — " + oneLineGitHubText(it, 160)
                    } ?: "") +
                    " in " +
                    oneLineGitHubText("$owner/$repo", 200) +
                    (if (release.prerelease) " [prerelease]" else "") +
                    (safeGitHubUrl(release.htmlUrl)?.let { " $it" }
                        ?: "") +
                    ". No asset was uploaded (this app's " +
                    "github_release creates the release only)."
            }

            ToolDefs.GITHUB_IMPORT -> {
                val sink = importSink ?: throw IllegalStateException(
                    "github_import is not available in this " +
                        "context (no project to import into).",
                )
                val (owner, repo) = parseGitHubRepoRef(
                    repoUrl = args.optStringOrNull("repoUrl"),
                    owner = args.optStringOrNull("owner"),
                    repo = args.optStringOrNull("repo"),
                ) ?: throw IllegalArgumentException(
                    "github_import needs repoUrl (owner/repo or " +
                        "a github.com URL) or owner + repo.",
                )
                val ref = args.optStringOrNull("ref")
                val zip = work.downloadZipball(owner, repo, ref)
                val bundle = parseGitHubZipball(zip)
                if (bundle.files.isEmpty()) {
                    throw IllegalStateException(
                        "Import of $owner/$repo produced no " +
                            "importable files (${bundle.skippedSecret} " +
                            "secret, ${bundle.skippedSensitive} " +
                            "sensitive/executable-config, " +
                            "${bundle.skippedTooLarge} too " +
                            "large, ${bundle.skippedUnsafe} unsafe " +
                            "skipped). Nothing was written.",
                    )
                }
                val summary = sink.importFiles(
                    bundle.files,
                    args.optStringOrNull("path"),
                    args.optBoolean("overwrite", false),
                    // Engine-injected card approval (model copy
                    // stripped pre-validation); absent = the
                    // overwrite was never approved, so files
                    // that appeared during the download are
                    // kept by the sink.
                    args.optBoolean(
                        ToolDefs.OVERWRITE_APPROVED_ARG, false,
                    ),
                )
                buildString {
                    append(
                        "Imported ${oneLineGitHubText("$owner/$repo", 200)}" +
                            (ref?.let {
                                "@" + oneLineGitHubText(it, 200)
                            } ?: "") +
                            " into the current project. ",
                    )
                    append(summary)
                    val skipped = bundle.skippedSecret +
                        bundle.skippedSensitive +
                        bundle.skippedTooLarge + bundle.skippedUnsafe
                    if (skipped > 0) {
                        append(
                            " Skipped $skipped file(s): " +
                                "${bundle.skippedSecret} secret, " +
                                "${bundle.skippedSensitive} " +
                                "sensitive/executable-config, " +
                                "${bundle.skippedTooLarge} too " +
                                "large/over cap, " +
                                "${bundle.skippedUnsafe} unsafe/" +
                                "duplicate.",
                        )
                        if (bundle.skippedExamples.isNotEmpty()) {
                            append(
                                " Examples: " +
                                    bundle.skippedExamples
                                        .joinToString(", ") +
                                    ".",
                            )
                        }
                    }
                    append(
                        " Inspect with list_files / analyze_project " +
                            "before working on it.",
                    )
                }
            }

            else -> throw IllegalArgumentException(
                "Unknown GitHub tool: " + oneLineGitHubText(toolName, 100),
            )
        }

    private suspend fun formatRunDiagnostics(
        work: GitHubWork,
        owner: String,
        repo: String,
        runId: Long,
        requestedJobId: Long?,
    ): String {
        val jobs = work.listRunJobs(owner, repo, runId)
        if (jobs.isEmpty() && requestedJobId == null) {
            return "No jobs found for Actions run $runId in $owner/$repo."
        }
        val targetJob = if (requestedJobId != null) {
            jobs.firstOrNull { it.id == requestedJobId }
        } else {
            jobs.firstOrNull {
                it.conclusion in setOf("failure", "timed_out", "action_required")
            } ?: jobs.firstOrNull()
        }
        val targetJobId = requestedJobId ?: targetJob?.id
        val annotations = if (targetJobId != null) {
            try {
                work.listCheckRunAnnotations(owner, repo, targetJobId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val logExcerpt = if (targetJobId != null) {
            try {
                work.getJobLogsExcerpt(owner, repo, targetJobId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "(Could not fetch job log: ${oneLineGitHubText(e.message ?: "error", 200)})"
            }
        } else {
            null
        }
        val body = buildString {
            appendLine("Run $runId jobs (${jobs.size}):")
            for (job in jobs.take(15)) {
                append("- job_id=").append(job.id)
                append(' ').append(oneLineGitHubText(job.name, 120))
                append(" [").append(oneLineGitHubText(job.status ?: "?", 40))
                job.conclusion?.let {
                    append('/').append(oneLineGitHubText(it, 40))
                }
                append(']')
                if (job.failedSteps.isNotEmpty()) {
                    append(" failed_steps=").append(
                        job.failedSteps.joinToString(", ") {
                            oneLineGitHubText(it, 80)
                        },
                    )
                }
                safeGitHubUrl(job.htmlUrl)?.let { append(' ').append(it) }
                appendLine()
            }
            if (annotations.isNotEmpty()) {
                appendLine()
                appendLine("Check annotations (${annotations.size}):")
                for (ann in annotations.take(20)) {
                    append("- ")
                    ann.level?.let {
                        append('[').append(oneLineGitHubText(it, 20)).append("] ")
                    }
                    ann.path?.let {
                        append(oneLineGitHubText(it, 200))
                        ann.startLine?.let { line -> append(':').append(line) }
                        append(' ')
                    }
                    ann.title?.takeIf { it.isNotBlank() }?.let {
                        append(oneLineGitHubText(it, 120)).append(": ")
                    }
                    ann.message?.let { append(oneLineGitHubText(it, 300)) }
                    appendLine()
                }
            }
            if (targetJobId != null) {
                appendLine()
                appendLine("Log excerpt for job_id=$targetJobId:")
                append(logExcerpt?.ifBlank { "(empty job log)" } ?: "(no log)")
            }
        }
        return fenceUntrusted(
            "actions logs for $owner/$repo run=$runId",
            body,
            maxChars = 10_000,
        )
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
        const val MAX_PACING_WAIT_MS = 10_000L
        const val EXPIRY_BUFFER_MS = 60_000L

        // Process-wide login cache (pass-3 M7, pass-4 M3), keyed
        // by credential identity — never by a nullable label.
        val loginCacheLock = Any()
        var cachedLogin: String? = null
        var cachedLoginIdentity: String? = null

        val MUTATING_TOOLS: Set<String> = setOf(
            ToolDefs.GITHUB_CREATE_REPO,
            ToolDefs.GITHUB_WRITE_FILE,
            ToolDefs.GITHUB_SETUP_CI_WORKFLOW,
            ToolDefs.GITHUB_CREATE_BRANCH,
            ToolDefs.GITHUB_PUSH_FILES,
            ToolDefs.GITHUB_CREATE_ISSUE,
            ToolDefs.GITHUB_COMMENT_ISSUE,
            ToolDefs.GITHUB_CREATE_DRAFT_PR,
            ToolDefs.GITHUB_RELEASE,
            ToolDefs.GITHUB_IMPORT,
        )

        // Comments are deliberately NOT deduped (pass-3 M7): a
        // legitimate identical comment the user just confirmed must
        // actually post. Repo/issue/PR creates keep dedupe — an
        // identical repeat there is a retry, not a new intent.
        val DEDUPED_TOOLS: Set<String> = setOf(
            ToolDefs.GITHUB_CREATE_REPO,
            ToolDefs.GITHUB_CREATE_ISSUE,
            ToolDefs.GITHUB_CREATE_DRAFT_PR,
            // An identical release re-issue is a retry; GitHub
            // would 422 on the existing tag anyway.
            ToolDefs.GITHUB_RELEASE,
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

    /**
     * Reserve the next slot; returns the wait, or -1 (consuming
     * nothing) when the queue already exceeds [maxWaitMs]
     * (pass-4 L5: bounded wait under parallel calls).
     */
    @Synchronized
    fun reserve(
        nowMs: Long,
        spacingMs: Long,
        maxWaitMs: Long = Long.MAX_VALUE,
    ): Long {
        val start = maxOf(nowMs, nextSlotMs)
        if (start - nowMs > maxWaitMs) return -1L
        nextSlotMs = start + spacingMs
        return start - nowMs
    }

    /** Test-only reset. */
    @Synchronized
    fun clearForTest() {
        nextSlotMs = 0L
    }
}

/**
 * Canonical serialisation of tool args for dedupe keying (pass-4
 * M8): object keys sorted, every node type-tagged and
 * length-prefixed, numbers/booleans/null included. Two creates
 * whose string values merely coincide in order no longer collide.
 * Depth-capped so a cyclic/mutated tree cannot overflow the stack.
 */
internal fun canonicalGitHubArgs(value: JsonValue, depth: Int = 0): String {
    require(depth <= 64) { "Tool arguments nested too deeply" }
    return when (value) {
        is JsonValue.Obj -> value.entries.entries
            .sortedBy { it.key }
            .joinToString(",", prefix = "o{", postfix = "}") { (key, v) ->
                "${key.length}:$key=" + canonicalGitHubArgs(v, depth + 1)
            }
        is JsonValue.Arr -> value.items
            .joinToString(",", prefix = "a[", postfix = "]") {
                canonicalGitHubArgs(it, depth + 1)
            }
        is JsonValue.Str -> "s${value.value.length}:${value.value}"
        is JsonValue.Num -> "n${value.raw}"
        is JsonValue.Bool -> "b${value.value}"
        JsonValue.Null -> "z"
    }
}

/**
 * Dedupe key (pass-4 M8): SHA-256 over credential identity + tool
 * + canonical args. Only the hash is retained in process memory,
 * never the issue/PR body itself.
 */
internal fun gitHubDedupeKey(
    credentialIdentity: String,
    toolName: String,
    args: JsonValue.Obj,
): String {
    val material = credentialIdentity + "|" + toolName + "|" +
        canonicalGitHubArgs(args)
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(material.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/**
 * Short commit sha for display (pass-4 L4): hex only, so a
 * server-supplied "sha" can never inject fence markers or lines.
 */
internal fun gitHubShortSha(sha: String): String {
    val hex = sha.takeWhile {
        it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
    }
    return if (hex.length >= 7) hex.take(12) else "unknown"
}

/**
 * Resolve github_import's target from `owner`+`repo` or a
 * `repoUrl` in site shapes: `owner/repo`, `github.com/owner/repo`,
 * `https://github.com/owner/repo(.git)(/…)`, `git@github.com:owner/repo.git`.
 * Anything else — other hosts, embedded credentials/userinfo,
 * whitespace/control chars — returns null (refused), so a URL
 * can never smuggle a token or point the authenticated zipball
 * request at another host.
 */
internal fun parseGitHubRepoRef(
    repoUrl: String?,
    owner: String?,
    repo: String?,
): Pair<String, String>? {
    val ownerPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]*[A-Za-z0-9])?")
    val repoPattern = Regex("\\.?[A-Za-z0-9](?:[A-Za-z0-9_.-]*[A-Za-z0-9_-])?")
    fun valid(o: String, r: String): Pair<String, String>? {
        val cleanRepo = r.removeSuffix(".git")
        return if (ownerPattern.matches(o) &&
            repoPattern.matches(cleanRepo) &&
            cleanRepo.any { it != '.' }
        ) {
            o to cleanRepo
        } else {
            null
        }
    }
    if (!owner.isNullOrBlank() && !repo.isNullOrBlank()) {
        return valid(owner.trim(), repo.trim())
    }
    val raw = repoUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (raw.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) {
        return null
    }
    val path = when {
        raw.startsWith("git@github.com:") ->
            raw.removePrefix("git@github.com:")
        raw.startsWith("https://github.com/") ->
            raw.removePrefix("https://github.com/")
        raw.startsWith("http://github.com/") ->
            raw.removePrefix("http://github.com/")
        raw.startsWith("https://www.github.com/") ->
            raw.removePrefix("https://www.github.com/")
        raw.startsWith("github.com/") -> raw.removePrefix("github.com/")
        raw.startsWith("www.github.com/") ->
            raw.removePrefix("www.github.com/")
        // Bare owner/repo (no scheme, no host): exactly one slash
        // is checked below; anything URL-shaped with another host
        // fails the owner pattern (dots/colons/@ not allowed).
        else -> raw
    }
    // Query/fragment never identify a repo; drop them, then take
    // owner/repo and ignore deeper paths (/tree/main, /releases…).
    val clean = path.substringBefore('?').substringBefore('#')
        .trim('/')
    val parts = clean.split('/')
    if (parts.size < 2) return null
    return valid(parts[0], parts[1])
}
