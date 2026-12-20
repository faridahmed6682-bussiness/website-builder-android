package com.farid.websitebuilder.connectors

import android.content.Context
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.net.Http
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.zip.ZipInputStream
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/**
 * S14 — GitHub work API: the everyday repo operations the agent needs,
 * on top of whichever credential [GitHubOAuth] stored (device-flow OAuth
 * token or PAT — both are just a Bearer token to the REST API).
 *
 * Covers: list/create repos, read/write files, issues (list/create/
 * comment), pull requests (list/create draft), Actions runs, and releases
 * with APK asset download URLs.
 *
 * Complements [GitHubClient] (branch/tree multi-file push) rather than
 * replacing it; repo/PR/user types are shared with it. The token is read
 * from [ConnectorStore] at call time, sent only in the Authorization
 * header to api.github.com, and never logged or put in error messages.
 * JSON goes through the pure-Kotlin [MiniJson] (org.json is stubbed in
 * JVM unit tests).
 */

// --- result types (Gh* = new here; GitHubRepo/GitHubUser are shared) -------

data class GhFileContent(
    val path: String,
    val sha: String,
    val sizeBytes: Long,
    /** UTF-8 text, or null for binary/oversized files (use [downloadUrl]). */
    val contentText: String?,
    val htmlUrl: String?,
    val downloadUrl: String?,
)

data class GhFileWriteResult(
    val path: String,
    val contentSha: String?,
    val commitSha: String?,
    val htmlUrl: String?,
)

data class GhIssue(
    val number: Int,
    val title: String,
    val state: String,
    val body: String?,
    val htmlUrl: String?,
    val authorLogin: String?,
    val labels: List<String>,
    val commentsCount: Int,
    val createdAt: String?,
    val updatedAt: String?,
    /** True when this "issue" is really a pull request (GitHub mixes them). */
    val isPullRequest: Boolean,
)

data class GhComment(
    val id: Long,
    val body: String,
    val authorLogin: String?,
    val htmlUrl: String?,
    val createdAt: String?,
)

data class GhPullRequest(
    val number: Int,
    val title: String,
    val state: String,
    val draft: Boolean,
    val htmlUrl: String?,
    val authorLogin: String?,
    val headRef: String?,
    val baseRef: String?,
    val createdAt: String?,
)

data class GhActionsRun(
    val id: Long,
    val name: String?,
    val displayTitle: String?,
    val runNumber: Int,
    val event: String?,
    /** queued / in_progress / completed … */
    val status: String?,
    /** success / failure / cancelled … (null until completed) */
    val conclusion: String?,
    val branch: String?,
    val headSha: String?,
    val htmlUrl: String?,
    val createdAt: String?,
    val updatedAt: String?,
) {
    val isFinished: Boolean get() = status == "completed"
    val isSuccess: Boolean get() = conclusion == "success"
}

data class GhActionsWaitResult(
    val run: GhActionsRun?,
    val timedOut: Boolean,
    val polls: Int,
    val elapsedMs: Long,
)

data class GhActionsJob(
    val id: Long,
    val name: String,
    val status: String?,
    val conclusion: String?,
    val startedAt: String?,
    val completedAt: String?,
    val htmlUrl: String?,
    val failedSteps: List<String>,
)

data class GhCheckAnnotation(
    val path: String?,
    val startLine: Int?,
    val endLine: Int?,
    val level: String?,
    val title: String?,
    val message: String?,
)

data class GhReleaseAsset(
    val id: Long,
    val name: String,
    val sizeBytes: Long,
    val contentType: String?,
    val downloadCount: Int,
    /** Browser download URL — the one to hand to the user/downloader. */
    val downloadUrl: String?,
    /** API asset URL (needs auth + octet-stream Accept; for private repos). */
    val apiUrl: String?,
) {
    // Pass-5 L6: an ".apk" name alone is not an APK — require a
    // plausible size and, when reported, an APK-ish content type.
    val isApk: Boolean
        get() = name.endsWith(".apk", ignoreCase = true) &&
            sizeBytes in 1..MAX_APK_BYTES &&
            (contentType == null ||
                contentType in APK_CONTENT_TYPES)
}

data class GhRelease(
    val id: Long,
    val tagName: String,
    val name: String?,
    val draft: Boolean,
    val prerelease: Boolean,
    val htmlUrl: String?,
    val publishedAt: String?,
    val assets: List<GhReleaseAsset>,
) {
    val apkAssets: List<GhReleaseAsset> get() = assets.filter { it.isApk }

    /** First APK asset's download URL, or null when the release has none. */
    val firstApkDownloadUrl: String?
        get() = apkAssets.firstOrNull { !it.downloadUrl.isNullOrBlank() }?.downloadUrl
}

/** One github_code_search hit (text-match fragments capped). */
data class GhCodeSearchItem(
    val repoFullName: String,
    val path: String,
    val htmlUrl: String?,
    val fragments: List<String>,
)

data class GhCodeSearchResult(
    val totalCount: Int,
    val incomplete: Boolean,
    val items: List<GhCodeSearchItem>,
)

/**
 * One code-search text-match fragment, capped for display.
 * Slice I: redact BEFORE truncating — cutting first left a secret
 * straddling the 300-char cap as a partial token the redaction
 * patterns no longer recognised, and the tool layer's later
 * redactSecrets could not take it back. Pure; unit-tested.
 */
internal fun codeSearchFragment(raw: String): String =
    redactSecrets(raw).take(300)

/** One file extracted from a repo zipball, ready to write locally. */
class GhImportFile(
    val path: String,
    val bytes: ByteArray,
)

/** Zipball extraction outcome: kept files + why the rest were skipped. */
class GhImportBundle(
    val files: List<GhImportFile>,
    val skippedSecret: Int,
    val skippedTooLarge: Int,
    val skippedUnsafe: Int,
    val skippedExamples: List<String>,
    /** Sensitive/executable-config paths refused by the fence. */
    val skippedSensitive: Int = 0,
    /**
     * Scan aborted early at the entry-count or total-inflated
     * cap (M2): entries past the abort point were NOT scanned,
     * counted or inflated, so skip counts are a floor, not a
     * census. Surfaced in [skippedExamples] too.
     */
    val truncated: Boolean = false,
)

private const val MAX_APK_BYTES = 500L * 1024 * 1024
private val APK_CONTENT_TYPES: Set<String> = setOf(
    "application/vnd.android.package-archive",
    "application/octet-stream",
    "application/zip",
    "application/x-zip-compressed",
)

class GitHubWork(
    private val tokenProvider: () -> String?,
    private val http: OkHttpClient = Http.standard,
    baseUrl: String = "https://api.github.com",
) {
    // Token goes only to api.github.com over https; see
    // requireGitHubBaseUrl.
    private val baseUrl: String = requireGitHubBaseUrl(baseUrl)

    /** Read the stored GitHub credential (OAuth token or PAT) at call time. */
    constructor(store: ConnectorStore) : this(
        tokenProvider = { store.tokenFor(Connectors.GITHUB.id) },
    )

    constructor(context: Context) : this(ConnectorStore(context))

    // --- repos --------------------------------------------------------------

    /** GET /user/repos — repos the credential can access, newest activity first. */
    suspend fun listRepos(page: Int = 1, perPage: Int = 50): List<GitHubRepo> =
        listReposPage(page, perPage).items

    /** [listRepos] with the Link-header has-next signal kept (M6). */
    suspend fun listReposPage(
        page: Int = 1,
        perPage: Int = 50,
    ): GitHubPage<GitHubRepo> {
        val result = requestWithHeaders(
            "GET",
            "/user/repos?sort=updated&per_page=${perPage.coerceIn(1, 100)}" +
                "&page=${page.coerceAtLeast(1)}",
        )
        return GitHubPage(
            result.body.asArray().mapNotNull { parseRepo(it.asObjectOrNull()) },
            hasNext = result.hasNextPage,
        )
    }

    suspend fun getRepo(owner: String, repo: String): GitHubRepo =
        parseRepo(request("GET", repoPath(owner, repo)).asObjectOrNull())
            ?: throw GitHubException(0, "Unexpected GitHub repo response")

    /**
     * POST /user/repos. Always PRIVATE with an initial commit ([autoInit])
     * so file writes work immediately (an empty repo has no branch to
     * write to via the contents API). There is deliberately no `private`
     * parameter to flip (M4): making a repo public is the user's own
     * action on GitHub.
     */
    suspend fun createRepo(
        name: String,
        description: String? = null,
        autoInit: Boolean = true,
    ): GitHubRepo {
        require(
            name.isNotBlank() && REPO_NAME.matches(name) &&
                name.any { it != '.' } && !name.endsWith(".git", ignoreCase = true),
        ) {
            "Repo name may only contain letters, digits, '.', '-' and '_'"
        }
        // Name/description publish immediately: scan both (H4).
        requireNoSecretMaterial(name, "the repo name")
        description?.let {
            require(it.length <= 350) { "Repo description is too long (max 350 chars)" }
            requireNoSecretMaterial(it, "the repo description")
        }
        val body = mutableMapOf<String, Any?>(
            "name" to name,
            "private" to true,
            "auto_init" to autoInit,
        )
        if (!description.isNullOrBlank()) body["description"] = description
        return parseRepo(request("POST", "/user/repos", body).asObjectOrNull())
            ?: throw GitHubException(0, "Unexpected GitHub repo response")
    }

    // --- files --------------------------------------------------------------

    /**
     * GET contents of one file. Text is decoded from GitHub's base64;
     * binary or >1 MB files come back with [GhFileContent.contentText] null
     * and a [GhFileContent.downloadUrl] instead.
     */
    suspend fun readFile(
        owner: String,
        repo: String,
        path: String,
        ref: String? = null,
    ): GhFileContent {
        // Fenced here, not only in the tool layer (M4).
        requireNotSecretPath(path)
        if (!ref.isNullOrBlank()) {
            requireValidGitRefName(ref, "ref", allowQualified = true)
        }
        val safePath = normalizeRepoPath(path)
        val query = if (ref.isNullOrBlank()) "" else "?ref=${ref.urlQuery()}"
        val raw = request("GET", "${repoPath(owner, repo)}/contents/${safePath.urlPath()}$query")
        // A directory listing comes back as a JSON array, a file as an object.
        if (raw is List<*>) {
            throw GitHubException(0, "'$path' is a directory, not a file")
        }
        val json = raw.asObjectOrNull()
            ?: throw GitHubException(0, "Unexpected GitHub contents response for $path")
        val sizeBytes = json.long("size") ?: 0L
        // encoding "none" = GitHub withheld the body (>1 MB); type other
        // than "file" (symlink/submodule) has no file text to return.
        val encoded = json.str("content")?.filterNot { it.isWhitespace() }.orEmpty()
        val bytes = when {
            json.str("type") != null && json.str("type") != "file" -> null
            json.str("encoding") == "none" -> null
            // An empty file is valid UTF-8 text (""), not "binary/oversized".
            encoded.isEmpty() -> if (sizeBytes == 0L) ByteArray(0) else null
            else -> runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
        }
        val contentText = bytes?.let { decodeUtf8OrNull(it) }
        // An env template with real values is a secret file (H4).
        if (contentText != null) {
            requireEnvTemplatePlaceholdersOnly(safePath, contentText)
        } else if (isEnvTemplatePath(safePath)) {
            // Pass-5 L6: a binary/oversized env template cannot be
            // placeholder-checked, so its download URL must not be
            // handed out as if it were a safe template.
            throw IllegalArgumentException(
                "Refused: '$safePath' is an env template whose " +
                    "content could not be read as text, so its " +
                    "values cannot be verified as placeholders.",
            )
        }
        return GhFileContent(
            // The requested normalized path, never the server echo:
            // an echoed path could name a different (secret) file
            // than the one that was fenced and read.
            path = safePath,
            sha = json.str("sha") ?: "",
            sizeBytes = sizeBytes.coerceAtLeast(0L),
            contentText = contentText,
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            downloadUrl = safeGitHubUrl(json.str("download_url")),
        )
    }

    /** Create or update a text file in one commit (contents API). */
    suspend fun writeFile(
        owner: String,
        repo: String,
        path: String,
        contentText: String,
        message: String,
        branch: String? = null,
        confirmDefaultBranch: Boolean = false,
        confirmExecutableConfig: Boolean = false,
    ): GhFileWriteResult = writeFileBytes(
        owner, repo, path, contentText.toByteArray(Charsets.UTF_8), message,
        branch, confirmDefaultBranch, confirmExecutableConfig,
    )

    /**
     * Create or update a file. The current blob sha is looked up first so
     * updates succeed; a 404 there simply means "new file".
     *
     * Fenced here, not only in the tool layer (M4): secret paths/content
     * are refused, executable CI config needs [confirmExecutableConfig]
     * (H2), and writing to the repo's default branch — including the
     * implicit default when [branch] is null — needs
     * [confirmDefaultBranch] (H1). Both flags default to false and are
     * meant to be set only after the user confirmed in the UI.
     */
    suspend fun writeFileBytes(
        owner: String,
        repo: String,
        path: String,
        content: ByteArray,
        message: String,
        branch: String? = null,
        confirmDefaultBranch: Boolean = false,
        confirmExecutableConfig: Boolean = false,
    ): GhFileWriteResult {
        require(message.isNotBlank()) { "Commit message must not be blank" }
        require(message.length <= 10_000) { "Commit message is too long" }
        require(content.size <= MAX_WRITE_BYTES) {
            "File content is too large for one write " +
                "(${content.size} bytes, max $MAX_WRITE_BYTES). Split it."
        }
        requireNoSecretMaterial(message, "the commit message")
        // Same path rules as the tree push: no traversal, no .git internals,
        // no backslash ambiguity. Normalized form is used everywhere below.
        val safePath = normalizeRepoPath(path)
        requireNotSecretPath(safePath)
        requireExecutableConfigAllowed(safePath, confirmExecutableConfig)
        // Binary content is refused, not lossy-decoded for the secret
        // scan: replacement-char mangling would let non-UTF8 secret
        // material pass unscanned (pass-3 M5).
        val contentText = decodeUtf8OrNull(content)
            ?: throw IllegalArgumentException(
                "Refused: '$safePath' content is not valid UTF-8 text. " +
                    "The GitHub tools write text files only, so the " +
                    "content can be secret-scanned before publishing.",
            )
        requireNoSecretMaterial(contentText, "the file content")
        requireEnvTemplatePlaceholdersOnly(safePath, contentText)
        if (!branch.isNullOrBlank()) requireValidGitRefName(branch)
        if (!confirmDefaultBranch) {
            // A null branch IS the default branch; a named branch needs
            // one lookup to tell. Either way: no silent default writes.
            val isDefault = branch.isNullOrBlank() ||
                branch == getRepo(owner, repo).defaultBranch
            require(!isDefault) {
                "Refused: writing to the default branch of $owner/$repo " +
                    "needs explicit user confirmation " +
                    "(confirm_default_branch). Write to a work branch " +
                    "and open a draft PR instead. Do not set that flag " +
                    "yourself."
            }
        }
        val existing = lookupExistingEntry(owner, repo, safePath, branch)
        val existingSha = existing?.sha
        if (existing != null && existingSha == null) {
            // An existing entry with no blob sha cannot be updated
            // safely: a PUT without sha would either fail opaque
            // or, worse, be treated as a create over it.
            throw GitHubException(
                0,
                "GitHub contents response for $safePath had no sha",
            )
        }
        if (existing != null) {
            // Pass-4 M1: the contents API cannot change a file's
            // mode, so overwriting a symlink/executable keeps it.
            // Symlinks are refused; executables need the
            // executable-config confirmation.
            require(existing.type != "symlink" &&
                existing.type != "submodule") {
                "Refused: '$safePath' is a ${existing.type} in the " +
                    "repo. The GitHub tools never overwrite symlinks " +
                    "or submodules; replace it manually on GitHub first."
            }
            val mode = lookupExistingMode(owner, repo, safePath, branch)
            if (mode == null) {
                // Existing file, mode unreadable (truncated tree /
                // lookup failure): unknown mode needs confirmation,
                // never a silent executable-preserving write.
                require(confirmExecutableConfig) {
                    "Refused: '$safePath' already exists and its " +
                        "git mode could not be verified (it may be " +
                        "executable). Writing it needs explicit user " +
                        "confirmation (confirm_executable_config). " +
                        "Do not set that flag yourself."
                }
            } else {
                requireExistingGitModeAllowed(
                    safePath,
                    mode,
                    confirmExecutableConfig,
                )
            }
        }
        val body = mutableMapOf<String, Any?>(
            "message" to message,
            "content" to Base64.getEncoder().encodeToString(content),
        )
        if (!branch.isNullOrBlank()) body["branch"] = branch
        if (existingSha != null) body["sha"] = existingSha
        val json = request(
            "PUT",
            "${repoPath(owner, repo)}/contents/${safePath.urlPath()}",
            body,
        ).asObjectOrNull() ?: throw GitHubException(0, "Unexpected GitHub write response")
        val contentJson = json.obj("content")
        return GhFileWriteResult(
            path = safePath,
            contentSha = contentJson?.str("sha"),
            commitSha = json.obj("commit")?.str("sha"),
            htmlUrl = safeGitHubUrl(contentJson?.str("html_url")),
        )
    }

    /** Existing contents entry: blob sha + type (file/symlink/…). */
    private data class ExistingEntry(val sha: String?, val type: String?)

    /**
     * Existing file entry, or null when it does not exist.
     * Deliberately NOT [readFile]: replacing a real-valued
     * `.env.example` with placeholders must not be blocked by the
     * read-side env-template fence on the existing content — only
     * the sha/type are needed, never the content (pass-3 L5).
     */
    private suspend fun lookupExistingEntry(
        owner: String,
        repo: String,
        safePath: String,
        branch: String?,
    ): ExistingEntry? {
        val query = if (branch.isNullOrBlank()) {
            ""
        } else {
            "?ref=${branch.urlQuery()}"
        }
        val raw = try {
            request(
                "GET",
                "${repoPath(owner, repo)}/contents/${safePath.urlPath()}$query",
            )
        } catch (e: GitHubException) {
            if (e.statusCode == 404) return null else throw e
        }
        if (raw is List<*>) {
            throw GitHubException(0, "'$safePath' is a directory, not a file")
        }
        val obj = raw.asObjectOrNull()
            ?: throw GitHubException(
                0,
                "Unexpected GitHub contents response for $safePath",
            )
        return ExistingEntry(
            sha = obj.str("sha")?.takeIf { it.isNotBlank() },
            type = obj.str("type"),
        )
    }

    /**
     * Git mode (`100644`/`100755`/`120000`) of an existing path via
     * the recursive tree, or null when it cannot be determined
     * (truncated tree, lookup failure). The contents API does not
     * report mode, and it cannot change it either (pass-4 M1).
     */
    private suspend fun lookupExistingMode(
        owner: String,
        repo: String,
        safePath: String,
        branch: String?,
    ): String? = try {
        val branchName = branch?.takeIf { it.isNotBlank() }
            ?: getRepo(owner, repo).defaultBranch
        val headSha = request(
            "GET",
            "${repoPath(owner, repo)}/git/ref/heads/${branchName.urlPath()}",
        ).asObject().obj("object")?.str("sha")
        val treeSha = headSha
            ?.takeIf { Regex("[0-9a-fA-F]{7,64}").matches(it) }
            ?.let { sha ->
            request(
                "GET",
                "${repoPath(owner, repo)}/git/commits/$sha",
            ).asObject().obj("tree")?.str("sha")
        }
        val tree = treeSha
            ?.takeIf { Regex("[0-9a-fA-F]{7,64}").matches(it) }
            ?.let { sha ->
            request(
                "GET",
                "${repoPath(owner, repo)}/git/trees/$sha?recursive=1",
            ).asObject()
        }
        if (tree == null || tree.bool("truncated") == true) {
            null
        } else {
            tree["tree"].asArray().firstNotNullOfOrNull { item ->
                val obj = item.asObjectOrNull()
                    ?: return@firstNotNullOfOrNull null
                if (obj.str("path") == safePath) obj.str("mode") else null
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: GitHubException) {
        null
    }

    // --- issues ---------------------------------------------------------------

    /**
     * List issues. Pull requests are excluded unless [includePullRequests]
     * (GitHub's issues endpoint returns both).
     */
    suspend fun listIssues(
        owner: String,
        repo: String,
        state: String = "open",
        page: Int = 1,
        perPage: Int = 50,
        includePullRequests: Boolean = false,
    ): List<GhIssue> =
        listIssuesPage(owner, repo, state, page, perPage, includePullRequests).items

    /**
     * [listIssues] with has-next kept (M6). PR filtering happens after
     * paging on GitHub's side, so keep fetching (bounded) until [perPage]
     * real issues are collected or pages run out — a page full of PRs
     * must not read as "no issues".
     *
     * Paging contract (pass-3 M1): whole raw pages are consumed and
     * ALL collected issues are returned (never truncated mid-page,
     * which would skip the excess forever), and [GitHubPage.nextPage]
     * is the next RAW page to request — not `page + 1`, which would
     * re-fetch pages already shown.
     */
    suspend fun listIssuesPage(
        owner: String,
        repo: String,
        state: String = "open",
        page: Int = 1,
        perPage: Int = 50,
        includePullRequests: Boolean = false,
    ): GitHubPage<GhIssue> {
        require(state in VALID_STATES) { "Issue state must be open, closed or all" }
        val wanted = perPage.coerceIn(1, 100)
        val collected = mutableListOf<GhIssue>()
        // Cap the page so currentPage++/nextPage can never overflow
        // Int (pass-4 L5); GitHub has no repo with a million pages.
        var currentPage = page.coerceIn(1, MAX_PAGE)
        var hasNext = false
        var fetched = 0
        // Pass-5 M6: track the last RAW page actually fetched.
        // Deriving nextPage from currentPage after the scan-cap
        // exit skipped one raw page forever.
        var lastFetchedPage = currentPage - 1
        while (fetched < MAX_ISSUE_PAGES) {
            val result = requestWithHeaders(
                "GET",
                "${repoPath(owner, repo)}/issues?state=${state.urlQuery()}" +
                    "&per_page=$wanted&page=$currentPage",
            )
            fetched++
            lastFetchedPage = currentPage
            hasNext = result.hasNextPage
            val raw = result.body.asArray()
                .mapNotNull { parseIssue(it.asObjectOrNull()) }
            collected += raw.filter { includePullRequests || !it.isPullRequest }
            // An all-unparseable page (raw empty after parsing) is
            // not "no more issues" while GitHub advertises a next
            // page: keep scanning (bounded) instead of stopping.
            if (collected.size >= wanted || !hasNext) break
            if (currentPage >= MAX_PAGE) {
                hasNext = false
                break
            }
            currentPage++
        }
        return GitHubPage(
            items = collected,
            hasNext = hasNext,
            nextPage = if (hasNext) {
                (lastFetchedPage + 1).coerceAtMost(MAX_PAGE)
            } else {
                null
            },
        )
    }

    suspend fun createIssue(
        owner: String,
        repo: String,
        title: String,
        body: String? = null,
        labels: List<String> = emptyList(),
    ): GhIssue {
        require(title.isNotBlank()) { "Issue title must not be blank" }
        require(title.length <= 256) { "Issue title is too long (max 256 chars)" }
        require((body?.length ?: 0) <= 65_536) { "Issue body is too long" }
        val cleanLabels = labels.map { it.trim() }.distinct()
        require(
            cleanLabels.size <= 20 &&
                cleanLabels.all { it.isNotEmpty() && it.length <= 50 },
        ) {
            "Too many labels (max 20, each 1-50 chars)"
        }
        requireNoSecretMaterial(title, "the issue title")
        body?.let { requireNoSecretMaterial(it, "the issue body") }
        cleanLabels.forEach { requireNoSecretMaterial(it, "an issue label") }
        val payload = mutableMapOf<String, Any?>("title" to title)
        if (!body.isNullOrBlank()) payload["body"] = body
        if (cleanLabels.isNotEmpty()) payload["labels"] = cleanLabels
        return parseIssue(
            request("POST", "${repoPath(owner, repo)}/issues", payload).asObjectOrNull(),
        ) ?: throw GitHubException(0, "Unexpected GitHub issue response")
    }

    /**
     * Issue/PR comments. Bodies are UNTRUSTED repo text: token shapes
     * are redacted at parse time, but a caller feeding these to the
     * model must still wrap them in [fenceUntrusted] (pass-3 M5).
     * No agent tool exposes this today.
     */
    suspend fun listIssueComments(
        owner: String,
        repo: String,
        issueNumber: Int,
        page: Int = 1,
        perPage: Int = 50,
    ): List<GhComment> {
        require(issueNumber > 0) { "Issue number must be positive" }
        return request(
            "GET",
            "${repoPath(owner, repo)}/issues/$issueNumber/comments" +
                "?per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        ).asArray().mapNotNull { parseComment(it.asObjectOrNull()) }
    }

    /** Comment on an issue (or PR — same endpoint). */
    suspend fun commentOnIssue(
        owner: String,
        repo: String,
        issueNumber: Int,
        body: String,
    ): GhComment {
        require(issueNumber > 0) { "Issue number must be positive" }
        require(body.isNotBlank()) { "Comment body must not be blank" }
        require(body.length <= 65_536) { "Comment body is too long" }
        requireNoSecretMaterial(body, "the comment body")
        return parseComment(
            request(
                "POST",
                "${repoPath(owner, repo)}/issues/$issueNumber/comments",
                mapOf("body" to body),
            ).asObjectOrNull(),
        ) ?: throw GitHubException(0, "Unexpected GitHub comment response")
    }

    // --- pull requests --------------------------------------------------------

    suspend fun listPullRequests(
        owner: String,
        repo: String,
        state: String = "open",
        page: Int = 1,
        perPage: Int = 50,
    ): List<GhPullRequest> = listPullRequestsPage(owner, repo, state, page, perPage).items

    /** [listPullRequests] with the Link-header has-next signal kept (M6). */
    suspend fun listPullRequestsPage(
        owner: String,
        repo: String,
        state: String = "open",
        page: Int = 1,
        perPage: Int = 50,
    ): GitHubPage<GhPullRequest> {
        require(state in VALID_STATES) { "PR state must be open, closed or all" }
        val result = requestWithHeaders(
            "GET",
            "${repoPath(owner, repo)}/pulls?state=${state.urlQuery()}" +
                "&per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        )
        return GitHubPage(
            result.body.asArray().mapNotNull { parsePullRequest(it.asObjectOrNull()) },
            hasNext = result.hasNextPage,
        )
    }

    /**
     * Open a DRAFT pull request [head] → [base] (never ready-for-review).
     * Same-repo PR workflows run with secrets, so if the diff touches
     * executable CI config it needs [confirmExecutableConfig] (H2) —
     * checked via the compare API before the PR exists.
     */
    suspend fun createDraftPullRequest(
        owner: String,
        repo: String,
        title: String,
        head: String,
        base: String,
        body: String = "",
        confirmExecutableConfig: Boolean = false,
    ): GhPullRequest {
        require(title.isNotBlank() && head.isNotBlank() && base.isNotBlank()) {
            "PR title, head and base must not be blank"
        }
        require(title.length <= 256) { "PR title is too long (max 256 chars)" }
        require(body.length <= 65_536) { "PR body is too long" }
        // Ref validation rejects cross-fork "user:branch" heads (M10).
        requireValidGitRefName(head, "PR head branch")
        requireValidGitRefName(base, "PR base branch")
        requireNoSecretMaterial(title, "the PR title")
        requireNoSecretMaterial(body, "the PR body")
        // Pass-5 M4: fence the diff that will actually open —
        // capture head/base SHAs, compare SHA...SHA, re-check both
        // immediately before the POST, refuse on movement. (A move
        // between re-check and POST remains possible in principle;
        // GitHub has no compare-and-create primitive.)
        val headSha = branchSha(owner, repo, head)
            ?: throw GitHubException(404, "Branch '$head' not found in $owner/$repo")
        val baseSha = branchSha(owner, repo, base)
            ?: throw GitHubException(404, "Branch '$base' not found in $owner/$repo")
        // Always compare, even when executable config is confirmed:
        // secret-path files in the diff are refused outright, renames
        // are checked by previous name too, and a diff at the compare
        // API's 300-file cap is unknown past the cap (pass-3 H4).
        val compare = parseCompareChangedFiles(
            request(
                "GET",
                "${repoPath(owner, repo)}/compare/" +
                    "${baseSha.urlPath()}...${headSha.urlPath()}",
            ),
        )
        requirePullRequestDiffAllowed(
            compare.files,
            confirmExecutableConfig,
            unknownDiff = compare.unknownDiff,
        )
        if (branchSha(owner, repo, head) != headSha ||
            branchSha(owner, repo, base) != baseSha
        ) {
            throw GitHubException(
                409,
                "PR head/base branch moved while the diff was " +
                    "being checked; re-check the diff and retry.",
            )
        }
        return parsePullRequest(
            request(
                "POST",
                "${repoPath(owner, repo)}/pulls",
                mapOf(
                    "title" to title,
                    "head" to head,
                    "base" to base,
                    "body" to body,
                    "draft" to true,
                ),
            ).asObjectOrNull(),
        ) ?: throw GitHubException(0, "Unexpected GitHub pull request response")
    }

    /** HEAD sha of [branch], or null if it does not exist (pass-5 M4). */
    private suspend fun branchSha(
        owner: String,
        repo: String,
        branch: String,
    ): String? {
        requireValidGitRefName(branch)
        return try {
            request(
                "GET",
                "${repoPath(owner, repo)}/git/ref/heads/${branch.urlPath()}",
            ).asObject().obj("object")?.str("sha")
                ?.takeIf { Regex("[0-9a-fA-F]{7,64}").matches(it) }
        } catch (e: GitHubException) {
            if (e.statusCode == 404) null else throw e
        }
    }

    // --- Actions ----------------------------------------------------------------

    /** Recent workflow runs, newest first. Optional branch/status filters. */
    suspend fun listActionsRuns(
        owner: String,
        repo: String,
        branch: String? = null,
        status: String? = null,
        page: Int = 1,
        perPage: Int = 30,
    ): List<GhActionsRun> =
        listActionsRunsPage(owner, repo, branch, status, page, perPage).items

    /** [listActionsRuns] with total_count / has-next kept (M6). */
    suspend fun listActionsRunsPage(
        owner: String,
        repo: String,
        branch: String? = null,
        status: String? = null,
        page: Int = 1,
        perPage: Int = 30,
    ): GitHubPage<GhActionsRun> {
        if (!branch.isNullOrBlank()) requireValidGitRefName(branch)
        val query = StringBuilder(
            "?per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        )
        if (!branch.isNullOrBlank()) query.append("&branch=").append(branch.urlQuery())
        if (!status.isNullOrBlank()) query.append("&status=").append(status.urlQuery())
        val result = requestWithHeaders(
            "GET",
            "${repoPath(owner, repo)}/actions/runs$query",
        )
        val json = result.body.asObjectOrNull()
            ?: return GitHubPage(emptyList(), hasNext = false)
        val runs = (json["workflow_runs"].asArray())
            .mapNotNull { parseRun(it.asObjectOrNull()) }
        val total = json.long("total_count")
            ?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt()
        return GitHubPage(
            items = runs,
            hasNext = result.hasNextPage ||
                (total != null &&
                    page.coerceAtLeast(1).toLong() *
                    perPage.coerceIn(1, 100).toLong() < total.toLong()),
            totalCount = total,
        )
    }

    /** GET /repos/{owner}/{repo}/actions/runs/{run_id} */
    suspend fun getActionsRun(
        owner: String,
        repo: String,
        runId: Long,
    ): GhActionsRun? {
        require(runId > 0L) { "run_id must be positive" }
        val result = requestWithHeaders(
            "GET",
            "${repoPath(owner, repo)}/actions/runs/$runId",
        )
        return parseRun(result.body.asObjectOrNull())
    }

    /**
     * Poll GitHub Actions until the matching run completes or
     * [timeoutSeconds] elapses. Uses coroutine [delay] so cancellation
     * stops polling immediately.
     */
    suspend fun waitForActionsRun(
        owner: String,
        repo: String,
        branch: String? = null,
        headSha: String? = null,
        runId: Long? = null,
        timeoutSeconds: Int = DEFAULT_WAIT_TIMEOUT_SECONDS,
        pollIntervalMs: Long = DEFAULT_WAIT_POLL_INTERVAL_MS,
        clockMs: () -> Long = { System.currentTimeMillis() },
    ): GhActionsWaitResult {
        if (runId != null) require(runId > 0L) { "run_id must be positive" }
        val cleanBranch = branch?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanBranch != null) requireValidGitRefName(cleanBranch)
        val cleanSha = headSha?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (cleanSha != null) {
            require(SHA_PREFIX_RE.matches(cleanSha)) {
                "head_sha must be 7 to 40 lowercase hex characters."
            }
        }
        val clampedTimeoutMs = timeoutSeconds
            .coerceIn(MIN_WAIT_TIMEOUT_SECONDS, MAX_WAIT_TIMEOUT_SECONDS) * 1_000L
        val safePollMs = pollIntervalMs.coerceIn(0L, 30_000L)
        val startMs = clockMs()
        val deadlineMs = startMs + clampedTimeoutMs
        var polls = 0
        var lastRun: GhActionsRun? = null
        while (true) {
            polls++
            val matched = if (runId != null) {
                getActionsRun(owner, repo, runId)
            } else {
                val runs = listActionsRunsPage(
                    owner = owner,
                    repo = repo,
                    branch = cleanBranch,
                    perPage = 20,
                ).items
                if (cleanSha != null) {
                    runs.firstOrNull {
                        it.headSha?.lowercase()?.startsWith(cleanSha) == true
                    }
                } else {
                    runs.firstOrNull()
                }
            }
            if (matched != null) {
                lastRun = matched
                if (matched.isFinished) {
                    return GhActionsWaitResult(
                        run = matched,
                        timedOut = false,
                        polls = polls,
                        elapsedMs = (clockMs() - startMs).coerceAtLeast(0L),
                    )
                }
            }
            val remainingMs = deadlineMs - clockMs()
            if (remainingMs <= 0L) {
                return GhActionsWaitResult(
                    run = lastRun,
                    timedOut = true,
                    polls = polls,
                    elapsedMs = (clockMs() - startMs).coerceAtLeast(0L),
                )
            }
            delay(minOf(safePollMs, remainingMs))
        }
    }

    /** GET /repos/{owner}/{repo}/actions/runs/{run_id}/jobs */
    suspend fun listRunJobs(
        owner: String,
        repo: String,
        runId: Long,
        perPage: Int = 30,
    ): List<GhActionsJob> {
        require(runId > 0L) { "run_id must be positive" }
        val result = requestWithHeaders(
            "GET",
            "${repoPath(owner, repo)}/actions/runs/$runId/jobs" +
                "?per_page=${perPage.coerceIn(1, 100)}",
        )
        val json = result.body.asObjectOrNull() ?: return emptyList()
        return json["jobs"].asArray().mapNotNull { parseJob(it.asObjectOrNull()) }
    }

    /** GET /repos/{owner}/{repo}/check-runs/{check_run_id}/annotations */
    suspend fun listCheckRunAnnotations(
        owner: String,
        repo: String,
        checkRunId: Long,
        perPage: Int = 30,
    ): List<GhCheckAnnotation> {
        require(checkRunId > 0L) { "job_id must be positive" }
        val result = requestWithHeaders(
            "GET",
            "${repoPath(owner, repo)}/check-runs/$checkRunId/annotations" +
                "?per_page=${perPage.coerceIn(1, 50)}",
        )
        return result.body.asArray().mapNotNull { item ->
            val obj = item.asObjectOrNull() ?: return@mapNotNull null
            GhCheckAnnotation(
                path = obj.str("path"),
                startLine = obj.long("start_line")?.toInt(),
                endLine = obj.long("end_line")?.toInt(),
                level = obj.str("annotation_level"),
                title = obj.str("title"),
                message = obj.str("message"),
            )
        }
    }

    /**
     * GET /repos/{owner}/{repo}/actions/jobs/{job_id}/logs.
     *
     * GitHub responds with 302 to a signed storage URL; we manually handle the
     * redirect with followRedirects=false and strip the Authorization header on
     * the second hop so the GitHub credential never leaves api.github.com.
     */
    suspend fun getJobLogsExcerpt(
        owner: String,
        repo: String,
        jobId: Long,
        maxChars: Int = 6_000,
    ): String {
        require(jobId > 0L) { "job_id must be positive" }
        val token = currentCredential()
        if (!isValidGitHubHeaderToken(token)) {
            throw GitHubException(
                401,
                "Stored GitHub credential is malformed. Tell the user " +
                    "to reconnect GitHub from the menu → Connectors.",
            )
        }
        val path = "${repoPath(owner, repo)}/actions/jobs/$jobId/logs"
        val noRedirectHttp = http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val raw = withContext(Dispatchers.IO) {
            val apiRequest = Request.Builder()
                .url(baseUrl + path)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", Http.USER_AGENT)
                .get()
                .build()
            var redirectLocation: String? = null
            var directText: String? = null
            val firstCall = noRedirectHttp.newCall(apiRequest)
            withCallCancellation({ firstCall.cancel() }) {
                try {
                    firstCall.execute().use { response ->
                        if (response.code in REDIRECT_CODES) {
                            redirectLocation = response.header("Location")
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                                ?: throw GitHubException(
                                    response.code,
                                    "GitHub job log redirect missing Location header",
                                )
                        } else if (!response.isSuccessful) {
                            val detail = gitHubErrorDetail(readBodyCapped(response))
                            throw GitHubException(
                                statusCode = response.code,
                                message = detail
                                    ?: "GitHub job log request failed (HTTP ${response.code})",
                            )
                        } else {
                            directText = readLogBodyCapped(response)
                        }
                    }
                } catch (e: IOException) {
                    if (e is GitHubException) throw e
                    if (!currentCoroutineContext().job.isActive) {
                        throw CancellationException("GitHub request cancelled")
                    }
                    throw GitHubException(
                        0,
                        "Network error talking to GitHub: " +
                            redactSecrets(e.message ?: e.javaClass.simpleName).take(200),
                    )
                }
            }
            if (directText != null) {
                directText!!
            } else {
                val safeUrl = validateLogRedirectUrl(redirectLocation!!, baseUrl)
                // Second hop carries NO Authorization header so token never leaks to storage hosts.
                val logRequest = Request.Builder()
                    .url(safeUrl)
                    .header("Accept", "text/plain, */*")
                    .header("User-Agent", Http.USER_AGENT)
                    .get()
                    .build()
                val secondCall = noRedirectHttp.newCall(logRequest)
                withCallCancellation({ secondCall.cancel() }) {
                    try {
                        secondCall.execute().use { logResp ->
                            if (!logResp.isSuccessful) {
                                throw GitHubException(
                                    logResp.code,
                                    "GitHub job log download failed (HTTP ${logResp.code})",
                                )
                            }
                            readLogBodyCapped(logResp)
                        }
                    } catch (e: IOException) {
                        if (e is GitHubException) throw e
                        if (!currentCoroutineContext().job.isActive) {
                            throw CancellationException("GitHub request cancelled")
                        }
                        throw GitHubException(
                            0,
                            "Network error downloading GitHub job log: " +
                                redactSecrets(e.message ?: e.javaClass.simpleName).take(200),
                        )
                    }
                }
            }
        }
        return extractRelevantLogLines(raw, maxChars)
    }

    // --- releases ---------------------------------------------------------------

    suspend fun listReleases(
        owner: String,
        repo: String,
        page: Int = 1,
        perPage: Int = 30,
    ): List<GhRelease> = listReleasesPage(owner, repo, page, perPage).items

    /** [listReleases] with the Link-header has-next signal kept (M6). */
    suspend fun listReleasesPage(
        owner: String,
        repo: String,
        page: Int = 1,
        perPage: Int = 30,
    ): GitHubPage<GhRelease> {
        val result = requestWithHeaders(
            "GET",
            "${repoPath(owner, repo)}/releases" +
                "?per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        )
        return GitHubPage(
            result.body.asArray().mapNotNull { parseRelease(it.asObjectOrNull()) },
            hasNext = result.hasNextPage,
        )
    }

    /**
     * POST /repos/{owner}/{repo}/releases — create a release (and
     * its tag when missing). Ownership fencing is the tool layer's
     * job (requireOwnedOrConfirmed); secret-material scanning of
     * every publishable string happens here too, like createRepo.
     * No asset upload: that needs the uploads host + a project
     * file, deliberately out of this tool.
     */
    suspend fun createRelease(
        owner: String,
        repo: String,
        tag: String,
        name: String? = null,
        body: String? = null,
        targetCommitish: String? = null,
        draft: Boolean = false,
        prerelease: Boolean = false,
    ): GhRelease {
        requireValidGitRefName(tag, "tag")
        if (!targetCommitish.isNullOrBlank()) {
            requireValidGitRefName(
                targetCommitish, "target_commitish",
                allowQualified = true,
            )
        }
        require((name?.length ?: 0) <= 256) {
            "Release name is too long (max 256 chars)"
        }
        require((body?.length ?: 0) <= 65_536) {
            "Release body is too long (max 65536 chars)"
        }
        requireNoSecretMaterial(tag, "the release tag")
        name?.let { requireNoSecretMaterial(it, "the release name") }
        body?.let { requireNoSecretMaterial(it, "the release body") }
        val payload = mutableMapOf<String, Any?>(
            "tag_name" to tag,
            "name" to (name?.takeIf { it.isNotBlank() } ?: tag),
            "draft" to draft,
            "prerelease" to prerelease,
            "generate_release_notes" to false,
        )
        if (!body.isNullOrBlank()) payload["body"] = body
        if (!targetCommitish.isNullOrBlank()) {
            payload["target_commitish"] = targetCommitish
        }
        return parseRelease(
            request(
                "POST", "${repoPath(owner, repo)}/releases", payload,
            ).asObjectOrNull(),
        ) ?: throw GitHubException(0, "Unexpected GitHub release response")
    }

    /**
     * GET /search/code — code search across GitHub (or one repo
     * when [repoFullName] is "owner/repo"). Text-match fragments
     * ride the text-match Accept header. Secret-path hits are
     * filtered by the tool layer before anything is shown.
     */
    suspend fun codeSearch(
        query: String,
        repoFullName: String? = null,
        perPage: Int = 20,
    ): GhCodeSearchResult {
        val trimmed = query.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 256) {
            "Code search query must be 1-256 chars"
        }
        requireNoSecretMaterial(trimmed, "the code search query")
        var q = trimmed
        if (!repoFullName.isNullOrBlank()) {
            val parts = repoFullName.trim().split('/')
            require(
                parts.size == 2 &&
                    OWNER_OR_REPO.matches(parts[0]) &&
                    REPO.matches(parts[1]),
            ) { "repo must be owner/repo" }
            q += " repo:${parts[0]}/${parts[1]}"
        }
        val result = requestWithHeaders(
            "GET",
            "/search/code?q=${q.urlQuery()}" +
                "&per_page=${perPage.coerceIn(1, 50)}",
            accept = "application/vnd.github.text-match+json",
        )
        val json = result.body.asObjectOrNull()
            ?: return GhCodeSearchResult(0, false, emptyList())
        val items = json["items"].asArray().mapNotNull { item ->
            val obj = item.asObjectOrNull() ?: return@mapNotNull null
            val path = obj.str("path")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val repoName = obj.obj("repository")
                ?.str("full_name")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            GhCodeSearchItem(
                repoFullName = repoName,
                path = path,
                htmlUrl = safeGitHubUrl(obj.str("html_url")),
                fragments = obj["text_matches"].asArray()
                    .mapNotNull {
                        it.asObjectOrNull()?.str("fragment")
                            ?.let { fragment -> codeSearchFragment(fragment) }
                    }
                    .take(2),
            )
        }
        return GhCodeSearchResult(
            totalCount = (json.long("total_count") ?: items.size.toLong())
                .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            incomplete = json.bool("incomplete_results") ?: false,
            items = items,
        )
    }

    /**
     * GET /repos/{owner}/{repo}/zipball[/{ref}] as raw bytes,
     * capped at [MAX_ZIPBALL_BYTES]. Extraction + fencing is
     * [parseGitHubZipball]; writing is the caller's project sink.
     */
    suspend fun downloadZipball(
        owner: String,
        repo: String,
        ref: String? = null,
    ): ByteArray {
        if (!ref.isNullOrBlank()) {
            requireValidGitRefName(ref, "ref", allowQualified = true)
        }
        val pin = currentCoroutineContext()[GitHubCredentialPin]
        val credential = pin?.let {
            if (!it.isCurrent()) {
                throw GitHubException(
                    401,
                    "GitHub credential changed during the operation; " +
                        "nothing further was sent. Retry the tool call.",
                )
            }
            it.token
        } ?: tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw GitHubException(
                401, "GitHub is not connected (no token stored)",
            )
        val refPart = if (ref.isNullOrBlank()) {
            ""
        } else {
            "/" + ref.urlPath()
        }
        return gitHubApiDownloadBytes(
            http, baseUrl, credential,
            "${repoPath(owner, repo)}/zipball$refPart",
            MAX_ZIPBALL_BYTES,
        )
    }

    /**
     * Download URL of the newest published (non-draft) release's first APK
     * asset, or null when no release carries an APK. This is the URL to
     * hand to a downloader/browser for installing the built app.
     */
    suspend fun latestApkDownloadUrl(owner: String, repo: String): String? {
        // Scan a few pages: the newest APK is not always in the first
        // screen of releases (M6).
        for (page in 1..3) {
            val result = listReleasesPage(owner, repo, page = page, perPage = 30)
            // Published releases only: a prerelease APK is not the
            // newest stable build (pass-4 L4).
            // Pass-5 L6: the FIRST published release carrying an
            // APK decides — if its URL failed the safe-URL check,
            // return null instead of silently falling back to an
            // older release's APK.
            val newestWithApk = result.items
                .filter { !it.draft && !it.prerelease }
                .firstOrNull { it.apkAssets.isNotEmpty() }
            if (newestWithApk != null) {
                return newestWithApk.firstApkDownloadUrl
            }
            if (!result.hasNext) break
        }
        return null
    }

    // --- parsing ------------------------------------------------------------------

    private fun parseRepo(json: Map<String, Any?>?): GitHubRepo? {
        if (json == null) return null
        val fullName = json.str("full_name") ?: return null
        val ownerPart = fullName.substringBefore('/', "")
        val namePart = fullName.substringAfter('/', "")
        if (!isValidGitHubLogin(ownerPart) ||
            !REPO.matches(namePart) || '/' in namePart
        ) {
            return null
        }
        return GitHubRepo(
            fullName = fullName,
            owner = json.obj("owner")?.str("login")
                ?.takeIf { isValidGitHubLogin(it) } ?: ownerPart,
            name = json.str("name")?.takeIf { REPO.matches(it) }
                ?: namePart,
            // Never guess "public" (see GitHubClient.listReposPage).
            private = json.bool("private") ?: return null,
            // Pass-4 L2: never guess "main" for the default branch.
            defaultBranch = json.str("default_branch")
                ?.takeIf { it.isNotBlank() } ?: return null,
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            description = json.str("description"),
            updatedAt = json.str("updated_at"),
        )
    }

    private fun parseIssue(json: Map<String, Any?>?): GhIssue? {
        if (json == null) return null
        val number = json.long("number")?.toInt()
            ?.takeIf { it > 0 } ?: return null
        return GhIssue(
            number = number,
            title = json.str("title") ?: "",
            state = json.str("state") ?: "open",
            body = json.str("body"),
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            authorLogin = json.obj("user")?.str("login")
                ?.takeIf { isValidGitHubLogin(it) },
            labels = json["labels"].asArray().mapNotNull {
                it.asObjectOrNull()?.str("name") ?: (it as? String)
            },
            commentsCount = (json.long("comments") ?: 0L)
                .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            createdAt = json.str("created_at"),
            updatedAt = json.str("updated_at"),
            isPullRequest = json.containsKey("pull_request"),
        )
    }

    private fun parseComment(json: Map<String, Any?>?): GhComment? {
        if (json == null) return null
        return GhComment(
            // No id = not a real comment object; reporting id 0
            // would claim a comment exists that cannot be found.
            id = json.long("id")?.takeIf { it > 0 } ?: return null,
            body = redactSecrets(json.str("body") ?: ""),
            authorLogin = json.obj("user")?.str("login")
                ?.takeIf { isValidGitHubLogin(it) },
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            createdAt = json.str("created_at"),
        )
    }

    private fun parsePullRequest(json: Map<String, Any?>?): GhPullRequest? {
        if (json == null) return null
        val number = json.long("number")?.toInt()
            ?.takeIf { it > 0 } ?: return null
        return GhPullRequest(
            number = number,
            title = json.str("title") ?: "",
            state = json.str("state") ?: "open",
            draft = json.bool("draft") ?: false,
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            authorLogin = json.obj("user")?.str("login")
                ?.takeIf { isValidGitHubLogin(it) },
            headRef = json.obj("head")?.str("ref"),
            baseRef = json.obj("base")?.str("ref"),
            createdAt = json.str("created_at"),
        )
    }

    private fun parseRun(json: Map<String, Any?>?): GhActionsRun? {
        if (json == null) return null
        return GhActionsRun(
            id = json.long("id")?.takeIf { it > 0 } ?: return null,
            name = json.str("name"),
            displayTitle = json.str("display_title"),
            runNumber = (json.long("run_number") ?: 0L)
                .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            event = json.str("event"),
            status = json.str("status"),
            conclusion = json.str("conclusion"),
            branch = json.str("head_branch"),
            headSha = json.str("head_sha"),
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            createdAt = json.str("created_at"),
            updatedAt = json.str("updated_at"),
        )
    }

    private fun parseJob(json: Map<String, Any?>?): GhActionsJob? {
        if (json == null) return null
        val id = json.long("id")?.takeIf { it > 0 } ?: return null
        val failedSteps = json["steps"].asArray().mapNotNull { rawStep ->
            val step = rawStep.asObjectOrNull() ?: return@mapNotNull null
            val conclusion = step.str("conclusion")
            if (conclusion in FAILED_CONCLUSIONS) {
                "${step.str("name") ?: "step"} ($conclusion)"
            } else {
                null
            }
        }
        return GhActionsJob(
            id = id,
            name = json.str("name") ?: "job",
            status = json.str("status"),
            conclusion = json.str("conclusion"),
            startedAt = json.str("started_at"),
            completedAt = json.str("completed_at"),
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            failedSteps = failedSteps,
        )
    }

    private fun parseRelease(json: Map<String, Any?>?): GhRelease? {
        if (json == null) return null
        return GhRelease(
            id = json.long("id")?.takeIf { it > 0 } ?: return null,
            tagName = json.str("tag_name") ?: return null,
            name = json.str("name"),
            // Fail closed: a missing draft/prerelease flag must
            // not promote a release to "newest stable" for the
            // APK download path.
            draft = json.bool("draft") ?: true,
            prerelease = json.bool("prerelease") ?: true,
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            publishedAt = json.str("published_at"),
            assets = json["assets"].asArray().mapNotNull { item ->
                val asset = item.asObjectOrNull() ?: return@mapNotNull null
                GhReleaseAsset(
                    id = asset.long("id")?.takeIf { it > 0 }
                        ?: return@mapNotNull null,
                    name = asset.str("name") ?: return@mapNotNull null,
                    sizeBytes = asset.long("size") ?: 0L,
                    contentType = asset.str("content_type"),
                    downloadCount = (asset.long("download_count") ?: 0L)
                        .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    downloadUrl = safeGitHubUrl(
                        asset.str("browser_download_url"),
                    ),
                    apiUrl = safeGitHubUrl(asset.str("url")),
                )
            },
        )
    }

    // --- transport ------------------------------------------------------------------

    private fun repoPath(owner: String, repo: String): String {
        // No echo of the rejected values: they are model-supplied and
        // could themselves be secret-shaped (M8).
        require(OWNER_OR_REPO.matches(owner) && REPO.matches(repo)) {
            "Invalid GitHub owner/repo"
        }
        return "/repos/$owner/$repo"
    }

    private suspend fun request(method: String, path: String, body: Any? = null): Any? =
        requestWithHeaders(method, path, body).body

    private suspend fun currentCredential(): String {
        val pin = currentCoroutineContext()[GitHubCredentialPin]
        return pin?.let {
            if (!it.isCurrent()) {
                throw GitHubException(
                    401,
                    "GitHub credential changed during the operation; " +
                        "nothing further was sent. Retry the tool call.",
                )
            }
            it.token
        } ?: tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw GitHubException(401, "GitHub is not connected (no token stored)")
    }

    private suspend fun requestWithHeaders(
        method: String,
        path: String,
        body: Any? = null,
        accept: String = "application/vnd.github+json",
    ): GitHubHttpResult {
        val token = currentCredential()
        return gitHubApiRequest(
            http, baseUrl, token, method, path, body, accept,
        )
    }

    private fun decodeUtf8OrNull(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: Exception) {
        null
    }

    /**
     * Normalize a repo-relative file path or throw: a leading '/' is
     * tolerated (agent tools often produce it), but traversal segments,
     * empty segments, backslashes and .git internals never are — the
     * contents API must only ever address a plain file inside the repo.
     */
    private fun normalizeRepoPath(path: String): String {
        val normalized = path.trim().trimStart('/')
        val segments = normalized.split('/')
        require(
            normalized.isNotEmpty() && '\\' !in normalized &&
                segments.none {
                    it.isEmpty() || it == "." || it == ".." || it == ".git" ||
                        it.any { c -> c.code < 0x20 || c.code == 0x7f }
                },
        ) { "Unsafe repo file path" }
        return normalized
    }

    /** Encode each path segment, keeping '/' separators. */
    private fun String.urlPath(): String =
        trimStart('/').split('/').joinToString("/") { segment ->
            // Never let "." / ".." reach the URL: OkHttp resolves them and
            // the request walks out of /repos/{owner}/{repo}/contents/.
            if (segment == "." || segment == "..") segment.replace(".", "%2E")
            else segment.urlQuery()
        }

    private fun String.urlQuery(): String =
        URLEncoder.encode(this, "UTF-8").replace("+", "%20")

    companion object {
        private const val MAX_WRITE_BYTES = 512_000
        private const val MAX_JOB_LOG_BYTES = 512 * 1024
        const val MAX_ZIPBALL_BYTES = 25 * 1024 * 1024
        private const val MAX_ISSUE_PAGES = 5
        private const val MAX_PAGE = 1_000_000
        const val MIN_WAIT_TIMEOUT_SECONDS = 5
        const val MAX_WAIT_TIMEOUT_SECONDS = 180
        const val DEFAULT_WAIT_TIMEOUT_SECONDS = 90
        const val DEFAULT_WAIT_POLL_INTERVAL_MS = 5_000L
        const val DEFAULT_CI_WORKFLOW_PATH = ".github/workflows/ci.yml"
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val FAILED_CONCLUSIONS = setOf("failure", "timed_out", "action_required")
        private val OWNER_OR_REPO = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]*[A-Za-z0-9])?")
        private val REPO = Regex("\\.?[A-Za-z0-9](?:[A-Za-z0-9_.-]*[A-Za-z0-9_-])?")
        private val REPO_NAME = Regex("[A-Za-z0-9_.-]{1,100}")
        private val VALID_STATES = setOf("open", "closed", "all")
        private val SHA_PREFIX_RE = Regex("^[0-9a-f]{7,40}$")
        private val NODE_VERSION_RE = Regex("""^(1[89]|2[0-9])(\.[0-9]+){0,2}$""")
        val WORKFLOW_FILE_PATH_RE = Regex("""^\.github/workflows/[A-Za-z0-9._-]+\.(yml|yaml)$""")
        private val ANSI_RE = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
        private val ERROR_LINE_RE = Regex(
            """##\[error\]|error\s+TS\d+|SyntaxError|TypeError|ReferenceError|\bERR!|\bFAIL\b|\bERROR\b|\bException\b|Build failed|exit code""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Generate a minimal-permission Node/web CI workflow YAML that runs
         * install, optional TypeScript typecheck, optional lint, and build.
         */
        fun buildWebCiWorkflowYaml(
            nodeVersion: String = "20",
            packageManager: String = "npm",
            runTypecheck: Boolean = true,
            runLint: Boolean = false,
        ): String {
            val cleanNode = nodeVersion.trim().ifEmpty { "20" }
            require(NODE_VERSION_RE.matches(cleanNode)) {
                "node_version must be a supported Node version like '20' or '22'."
            }
            val pm = packageManager.trim().lowercase().ifEmpty { "npm" }
            val supportedManagers = setOf("npm", "pnpm", "yarn", "bun")
            require(pm in supportedManagers) {
                "package_manager must be one of: npm, pnpm, yarn, bun."
            }
            val setupRuntimeBlock = when (pm) {
                "pnpm" -> """
                      - uses: pnpm/action-setup@v4
                        with:
                          version: 9
                      - uses: actions/setup-node@v4
                        with:
                          node-version: "$cleanNode"
                          cache: pnpm
                """.trimIndent()
                "yarn" -> """
                      - uses: actions/setup-node@v4
                        with:
                          node-version: "$cleanNode"
                          cache: yarn
                """.trimIndent()
                "bun" -> """
                      - uses: oven-sh/setup-bun@v2
                """.trimIndent()
                else -> """
                      - uses: actions/setup-node@v4
                        with:
                          node-version: "$cleanNode"
                          cache: npm
                """.trimIndent()
            }
            val installCommand = when (pm) {
                "pnpm" -> "if [ -f pnpm-lock.yaml ]; then pnpm install --frozen-lockfile; else pnpm install; fi"
                "yarn" -> "if [ -f yarn.lock ]; then yarn install --frozen-lockfile; else yarn install; fi"
                "bun" -> "if [ -f bun.lockb ] || [ -f bun.lock ]; then bun install --frozen-lockfile; else bun install; fi"
                else -> "if [ -f package-lock.json ]; then npm ci; else npm install; fi"
            }
            val runScriptPrefix = when (pm) {
                "bun" -> "bun run"
                "pnpm" -> "pnpm run"
                "yarn" -> "yarn run"
                else -> "npm run"
            }
            return buildString {
                appendLine("name: CI")
                appendLine()
                appendLine("on:")
                appendLine("  push:")
                appendLine("  pull_request:")
                appendLine()
                appendLine("permissions:")
                appendLine("  contents: read")
                appendLine()
                appendLine("concurrency:")
                appendLine("  group: ci-${'$'}{{ github.workflow }}-${'$'}{{ github.ref }}")
                appendLine("  cancel-in-progress: true")
                appendLine()
                appendLine("jobs:")
                appendLine("  build:")
                appendLine("    runs-on: ubuntu-latest")
                appendLine("    timeout-minutes: 15")
                appendLine("    steps:")
                appendLine("      - uses: actions/checkout@v4")
                for (line in setupRuntimeBlock.lines()) {
                    append("      ").appendLine(line)
                }
                appendLine("      - name: Install dependencies")
                appendLine("        run: $installCommand")
                if (runTypecheck) {
                    appendLine("      - name: Typecheck")
                    appendLine("        run: |")
                    appendLine("          if [ -x ./node_modules/.bin/tsc ] && [ -f tsconfig.json ]; then")
                    appendLine("            ./node_modules/.bin/tsc --noEmit")
                    appendLine("          elif node -e \"const p=require('./package.json'); process.exit(p.scripts?.typecheck ? 0 : 1)\"; then")
                    appendLine("            $runScriptPrefix typecheck")
                    appendLine("          else")
                    appendLine("            echo \"No tsconfig.json or typecheck script found; skipping.\"")
                    appendLine("          fi")
                }
                if (runLint) {
                    appendLine("      - name: Lint")
                    appendLine("        run: |")
                    appendLine("          if node -e \"const p=require('./package.json'); process.exit(p.scripts?.lint ? 0 : 1)\"; then")
                    appendLine("            $runScriptPrefix lint")
                    appendLine("          else")
                    appendLine("            echo \"No lint script found; skipping.\"")
                    appendLine("          fi")
                }
                appendLine("      - name: Build")
                appendLine("        run: |")
                appendLine("          if node -e \"const p=require('./package.json'); process.exit(p.scripts?.build ? 0 : 1)\"; then")
                appendLine("            $runScriptPrefix build")
                appendLine("          else")
                appendLine("            echo \"No build script found; skipping.\"")
                appendLine("          fi")
            }
        }

        private fun readLogBodyCapped(response: okhttp3.Response): String {
            val stream = response.body?.byteStream() ?: return ""
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var remaining = MAX_JOB_LOG_BYTES
            stream.use { input ->
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }

        internal fun validateLogRedirectUrl(location: String, apiBaseUrl: String): String {
            val resolved = runCatching { URI(apiBaseUrl).resolve(location) }.getOrNull()
                ?: throw GitHubException(0, "Invalid GitHub job log redirect URL")
            val scheme = resolved.scheme?.lowercase()
            val host = resolved.host?.lowercase().orEmpty()
            val userInfo = resolved.userInfo
            if (host.isBlank() || !userInfo.isNullOrEmpty()) {
                throw GitHubException(0, "Unsafe GitHub job log redirect host")
            }
            val apiUri = runCatching { URI(apiBaseUrl) }.getOrNull()
            val sameTestOrigin = apiUri != null &&
                apiUri.scheme.equals(scheme, ignoreCase = true) &&
                apiUri.host.equals(host, ignoreCase = true) &&
                apiUri.port == resolved.port
            if (!sameTestOrigin) {
                if (scheme != "https" || isPrivateOrLoopbackHost(host)) {
                    throw GitHubException(0, "Blocked unsafe GitHub job log redirect target")
                }
            }
            return resolved.toASCIIString()
        }

        private fun isPrivateOrLoopbackHost(host: String): Boolean {
            val h = host.trim('[', ']').lowercase()
            if (h == "localhost" || h == "::1" || h.startsWith("fe80:") ||
                h.startsWith("fc") || h.startsWith("fd")
            ) {
                return true
            }
            if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") ||
                h.startsWith("169.254.") || h == "0.0.0.0"
            ) {
                return true
            }
            val octets = h.split('.')
            if (octets.size == 4 && octets[0] == "172") {
                val second = octets[1].toIntOrNull()
                if (second != null && second in 16..31) return true
            }
            return false
        }

        internal fun extractRelevantLogLines(raw: String, maxChars: Int = 6_000): String {
            val clean = ANSI_RE.replace(raw, "").replace("\r\n", "\n").replace('\r', '\n')
            val lines = clean.split('\n').map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) return ""
            val tailStart = (lines.size - 80).coerceAtLeast(0)
            val kept = ArrayList<String>(96)
            for (i in lines.indices) {
                val line = lines[i]
                if (i >= tailStart || ERROR_LINE_RE.containsMatchIn(line)) {
                    kept.add(line)
                }
            }
            val joined = kept.joinToString("\n")
            val trimmed = if (joined.length > maxChars) {
                "...(truncated)\n" + joined.takeLast((maxChars - 16).coerceAtLeast(100))
            } else {
                joined
            }
            return redactSecrets(trimmed)
        }
    }
}

/** Import caps: a phone project, not a mirror of a monorepo. */
internal const val MAX_IMPORT_FILES = 500
internal const val MAX_IMPORT_FILE_BYTES = 2 * 1024 * 1024
internal const val MAX_IMPORT_TOTAL_BYTES = 50L * 1024 * 1024
internal const val MAX_IMPORT_ENTRIES_SCANNED = 4_000
/**
 * Total inflated bytes the scan may produce, kept + discarded
 * (M2 zip-bomb cap). The kept caps alone did not bound work:
 * every skipped/too-large/past-scan-cap entry was still fully
 * inflated by ZipInputStream.nextEntry skipping it, so a 25 MB
 * zipball of zeros could inflate to gigabytes. Past this
 * budget the scan aborts truncated instead of inflating more.
 */
internal const val MAX_IMPORT_TOTAL_INFLATED_BYTES = 128L * 1024 * 1024
/** Entry-name ceiling; longer names are unsafe-path skips. */
private const val MAX_IMPORT_ENTRY_NAME_CHARS = 1_024

/**
 * Extract a GitHub zipball in memory with the import fence:
 * the single top-level `owner-repo-<sha>/` folder is stripped;
 * `.git/`, secret/credential paths ([isSecretRepoPath]),
 * sensitive/executable-config paths
 * ([ToolDefs.requiresPathConfirmation] — CI workflows, shell
 * scripts, Docker/Gradle/hooks; ordinary website config such as
 * package.json/vite.config is kept, exactly like a local build
 * write), env templates carrying real values, text files
 * containing token-shaped material, traversal/absolute/
 * backslash names, duplicates and oversized entries are
 * skipped and counted — never written.
 *
 * Streaming caps (audit): file-count, per-file and total-byte
 * caps are applied DURING the scan, not after retaining every
 * entry. An entry is read only when it can still be kept, and
 * only up to min(per-file cap, remaining total cap); anything
 * past a cap is counted and its bytes are never retained, so
 * retained memory stays bounded by the caps themselves
 * (500 files / 50 MB) however hostile the zip.
 *
 * Inflated-work cap (M2): discarded entries are inflated too —
 * ZipInputStream.nextEntry silently inflates-and-skips whatever
 * was not read, so counting entries without counting inflated
 * bytes let a small zipball expand to gigabytes of CPU/alloc
 * churn. Here every entry is either fully consumed by counted
 * reads (kept or explicitly discarded) or the scan ABORTS:
 * at [MAX_IMPORT_ENTRIES_SCANNED] entries or
 * [MAX_IMPORT_TOTAL_INFLATED_BYTES] total inflated bytes the
 * scan stops, [GhImportBundle.truncated] is set, and the rest
 * of the archive is never inflated at all. Skip counts past
 * the abort point are therefore a floor, stated in the bundle.
 * Path fences run on both the full entry name and the
 * root-stripped provisional path (union, fail closed), because
 * whether the single root folder is stripped is only known at
 * the end; kept files carry their full name until then. When
 * truncated, the strip decision uses the scanned subset only.
 */
internal fun parseGitHubZipball(
    bytes: ByteArray,
    maxEntriesScanned: Int = MAX_IMPORT_ENTRIES_SCANNED,
    maxTotalInflatedBytes: Long = MAX_IMPORT_TOTAL_INFLATED_BYTES,
): GhImportBundle {
    // Kept candidates only, already inside every cap.
    val kept = ArrayList<GhImportFile>()
    val seen = HashSet<String>()
    val roots = HashSet<String>()
    var allHaveSlash = true
    var sawFile = false
    var scanned = 0
    var skippedSecret = 0
    var skippedTooLarge = 0
    var skippedUnsafe = 0
    var skippedSensitive = 0
    var totalKept = 0L
    var totalInflated = 0L
    var truncated = false
    val examples = ArrayList<String>()
    fun noteSkip(kind: String, path: String) {
        if (examples.size < 8) {
            examples.add("$kind: ${oneLineGitHubText(path, 120)}")
        }
    }
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        // One scratch buffer for the whole scan (M2: no per-entry
        // buffer allocation, kept streams presized below).
        val buffer = ByteArray(64 * 1024)
        // Consume the current entry's remaining bytes, counted
        // against the inflated budget. False = budget exceeded:
        // caller must abort the scan (never call nextEntry,
        // which would inflate the remainder uncounted).
        fun discardEntry(): Boolean {
            if (totalInflated > maxTotalInflatedBytes) return false
            while (true) {
                val room = maxTotalInflatedBytes - totalInflated
                val read = zip.read(
                    buffer, 0,
                    minOf(buffer.size.toLong(), room + 1).toInt(),
                )
                if (read < 0) return true
                totalInflated += read
                if (totalInflated > maxTotalInflatedBytes) return false
            }
        }
        scan@ while (true) {
            val entry = zip.nextEntry ?: break
            val name = entry.name
            if (entry.isDirectory || name.endsWith("/")) {
                // Even a "directory" can carry hostile data.
                if (!discardEntry()) {
                    truncated = true
                    noteSkip("import scan truncated (inflated cap)", name)
                    break@scan
                }
                continue
            }
            if (++scanned > maxEntriesScanned) {
                // Abort at the scan cap (M2): counting the rest
                // would mean inflating every remaining entry.
                skippedTooLarge++
                truncated = true
                noteSkip("import scan truncated (entry cap)", name)
                break@scan
            }
            sawFile = true
            if (name.length > MAX_IMPORT_ENTRY_NAME_CHARS) {
                skippedUnsafe++
                noteSkip("unsafe path (name too long)", name)
                if (!discardEntry()) {
                    truncated = true
                    break@scan
                }
                continue
            }
            roots.add(name.substringBefore('/'))
            if ('/' !in name.removeSuffix("/")) allHaveSlash = false
            // Provisional root-stripped path for fence checks;
            // the final strip decision happens after the scan.
            val path = name.substringAfter('/', name)
            if (path.isBlank()) {
                if (!discardEntry()) {
                    truncated = true
                    break@scan
                }
                continue
            }
            val segments = path.split('/')
            val fullSegments = name.split('/')
            // Every skip below discards the entry's bytes through
            // the counted discardEntry() — or aborts truncated —
            // so no entry is ever inflated uncounted by nextEntry.
            val skipKind: String? = when {
                '\\' in name || name.startsWith("/") ||
                    fullSegments.any {
                        it.isEmpty() || it == "." || it == ".." ||
                            it.any { c -> c.code < 0x20 || c.code == 0x7f }
                    } || segments.first() == "__MACOSX" ||
                    fullSegments.first() == "__MACOSX" -> "unsafe"
                fullSegments.any { it == ".git" } ||
                    isSecretRepoPath(path) || isSecretRepoPath(name) ->
                    "secret"
                // Sensitive/executable-config fence: an import must
                // not plant CI workflows, scripts or build hooks
                // the user never confirmed (website-build config
                // stays, per requiresPathConfirmation). Env
                // templates are exempt here: the content fence
                // below decides (placeholder template kept, real
                // values skipped as secret).
                !isEnvTemplatePath(path) &&
                    (ToolDefs.requiresPathConfirmation(path) ||
                        ToolDefs.requiresPathConfirmation(name)) ->
                    "sensitive"
                // Duplicate key is the full name lowercased: with a
                // single root that is equivalent to the stripped
                // path, and without one the full name IS the path.
                // Checked here (no reading a duplicate's data) but
                // only recorded once a file is actually kept, so a
                // too-large/secret first copy does not block a later
                // importable copy of the same path.
                name.lowercase() in seen -> "duplicate"
                // Caps during scan: no room left = counted, unread
                // (discarded counted, below).
                kept.size >= MAX_IMPORT_FILES ||
                    MAX_IMPORT_TOTAL_BYTES - totalKept <= 0L -> "cap"
                else -> null
            }
            if (skipKind != null) {
                when (skipKind) {
                    "unsafe" -> {
                        skippedUnsafe++
                        noteSkip("unsafe path", path)
                    }
                    "secret" -> {
                        skippedSecret++
                        noteSkip("secret path", path)
                    }
                    "sensitive" -> {
                        skippedSensitive++
                        noteSkip("sensitive/executable-config path", path)
                    }
                    "duplicate" -> {
                        skippedUnsafe++
                        noteSkip("duplicate path", path)
                    }
                    else -> {
                        skippedTooLarge++
                        noteSkip("import cap reached", path)
                    }
                }
                if (!discardEntry()) {
                    truncated = true
                    noteSkip("import scan truncated (inflated cap)", path)
                    break@scan
                }
                continue
            }
            // Read at most the smallest of the per-file cap, the
            // remaining total-kept cap and the remaining inflated
            // budget (+1 to detect overflow): an entry claiming a
            // small size in its header can still inflate past it,
            // and a file that fits the per-file cap but not the
            // remaining total is a cap skip, with the remainder
            // left for smaller files.
            val remainingTotal = MAX_IMPORT_TOTAL_BYTES - totalKept
            val remainingInflated =
                maxTotalInflatedBytes - totalInflated
            val readCap = minOf(
                MAX_IMPORT_FILE_BYTES.toLong(), remainingTotal,
                remainingInflated,
            )
            // Presize from the header size when it is sane, so
            // growth copies of retained data are avoided (M2).
            val out = ByteArrayOutputStream(
                minOf(
                    entry.size.coerceAtLeast(0L), readCap,
                ).toInt().coerceAtLeast(32),
            )
            var total = 0L
            var tooLarge = false
            while (true) {
                val room = maxTotalInflatedBytes - totalInflated
                val read = zip.read(
                    buffer, 0,
                    minOf(buffer.size.toLong(), room + 1).toInt(),
                )
                if (read < 0) break
                total += read
                totalInflated += read
                if (total > readCap) {
                    tooLarge = true
                    break
                }
                out.write(buffer, 0, read)
            }
            if (tooLarge) {
                skippedTooLarge++
                noteSkip("too large", path)
                // The unread remainder is discarded counted, or
                // the scan aborts — never inflated by nextEntry.
                if (!discardEntry()) {
                    truncated = true
                    noteSkip("import scan truncated (inflated cap)", path)
                    break@scan
                }
                continue
            }
            val data = out.toByteArray()
            // Text fence: env templates with real values and any
            // token-shaped material never land in the project.
            val text = decodeUtf8OrNullImport(data)
            if (text != null &&
                ((isEnvTemplatePath(path) &&
                    envTemplateHasRealValues(text)) ||
                    containsSecretMaterial(text))
            ) {
                skippedSecret++
                noteSkip("secret content", path)
                continue
            }
            seen.add(name.lowercase())
            totalKept += data.size
            kept.add(GhImportFile(name, data))
        }
    }
    // Strip the zipball root folder only when every scanned
    // file shares it; a hand-made zip without one keeps its
    // paths as-is.
    val stripRoot = sawFile && roots.size == 1 && allHaveSlash
    val files = if (stripRoot) {
        kept.map { GhImportFile(it.path.substringAfter('/'), it.bytes) }
    } else {
        kept
    }
    return GhImportBundle(
        files = files,
        skippedSecret = skippedSecret,
        skippedTooLarge = skippedTooLarge,
        skippedUnsafe = skippedUnsafe,
        skippedExamples = examples,
        skippedSensitive = skippedSensitive,
        truncated = truncated,
    )
}

private fun decodeUtf8OrNullImport(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (e: Exception) {
    null
}
