package com.farid.websitebuilder.connectors

import android.content.Context
import com.farid.websitebuilder.net.Http
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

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
    val isApk: Boolean get() = name.endsWith(".apk", ignoreCase = true)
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

class GitHubWork(
    private val tokenProvider: () -> String?,
    private val http: OkHttpClient = Http.standard,
    baseUrl: String = "https://api.github.com",
) {
    // Token goes only to api.github.com over https (loopback test double
    // excepted); see requireGitHubBaseUrl.
    private val baseUrl: String = requireGitHubBaseUrl(baseUrl)

    /** Read the stored GitHub credential (OAuth token or PAT) at call time. */
    constructor(store: ConnectorStore) : this(
        tokenProvider = { store.tokenFor(Connectors.GITHUB.id) },
    )

    constructor(context: Context) : this(ConnectorStore(context))

    // --- repos --------------------------------------------------------------

    /** GET /user/repos — repos the credential can access, newest activity first. */
    suspend fun listRepos(page: Int = 1, perPage: Int = 50): List<GitHubRepo> =
        request(
            "GET",
            "/user/repos?sort=updated&per_page=${perPage.coerceIn(1, 100)}" +
                "&page=${page.coerceAtLeast(1)}",
        ).asArray().mapNotNull { parseRepo(it.asObjectOrNull()) }

    suspend fun getRepo(owner: String, repo: String): GitHubRepo =
        parseRepo(request("GET", repoPath(owner, repo)).asObjectOrNull())
            ?: throw GitHubException(0, "Unexpected GitHub repo response")

    /**
     * POST /user/repos. Defaults are the safe ones for agent work: private,
     * with an initial commit ([autoInit]) so file writes work immediately
     * (an empty repo has no branch to write to via the contents API).
     */
    suspend fun createRepo(
        name: String,
        description: String? = null,
        private: Boolean = true,
        autoInit: Boolean = true,
    ): GitHubRepo {
        require(
            name.isNotBlank() && REPO_NAME.matches(name) &&
                name.any { it != '.' } && !name.endsWith(".git", ignoreCase = true),
        ) {
            "Repo name may only contain letters, digits, '.', '-' and '_'"
        }
        val body = mutableMapOf<String, Any?>(
            "name" to name,
            "private" to private,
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
        return GhFileContent(
            path = json.str("path") ?: safePath,
            sha = json.str("sha") ?: "",
            sizeBytes = sizeBytes,
            contentText = bytes?.let { decodeUtf8OrNull(it) },
            htmlUrl = json.str("html_url"),
            downloadUrl = json.str("download_url"),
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
    ): GhFileWriteResult = writeFileBytes(
        owner, repo, path, contentText.toByteArray(Charsets.UTF_8), message, branch,
    )

    /**
     * Create or update a file. The current blob sha is looked up first so
     * updates succeed; a 404 there simply means "new file".
     */
    suspend fun writeFileBytes(
        owner: String,
        repo: String,
        path: String,
        content: ByteArray,
        message: String,
        branch: String? = null,
    ): GhFileWriteResult {
        require(message.isNotBlank()) { "Commit message must not be blank" }
        // Same path rules as the tree push: no traversal, no .git internals,
        // no backslash ambiguity. Normalized form is used everywhere below.
        val safePath = normalizeRepoPath(path)
        val existingSha = try {
            readFile(owner, repo, safePath, ref = branch).sha.takeIf { it.isNotBlank() }
        } catch (e: GitHubException) {
            if (e.statusCode == 404) null else throw e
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
            path = contentJson?.str("path") ?: safePath,
            contentSha = contentJson?.str("sha"),
            commitSha = json.obj("commit")?.str("sha"),
            htmlUrl = contentJson?.str("html_url"),
        )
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
    ): List<GhIssue> {
        require(state in VALID_STATES) { "Issue state must be open, closed or all" }
        return request(
            "GET",
            "${repoPath(owner, repo)}/issues?state=${state.urlQuery()}" +
                "&per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        ).asArray()
            .mapNotNull { parseIssue(it.asObjectOrNull()) }
            .filter { includePullRequests || !it.isPullRequest }
    }

    suspend fun createIssue(
        owner: String,
        repo: String,
        title: String,
        body: String? = null,
        labels: List<String> = emptyList(),
    ): GhIssue {
        require(title.isNotBlank()) { "Issue title must not be blank" }
        val payload = mutableMapOf<String, Any?>("title" to title)
        if (!body.isNullOrBlank()) payload["body"] = body
        if (labels.isNotEmpty()) payload["labels"] = labels
        return parseIssue(
            request("POST", "${repoPath(owner, repo)}/issues", payload).asObjectOrNull(),
        ) ?: throw GitHubException(0, "Unexpected GitHub issue response")
    }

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
    ): List<GhPullRequest> {
        require(state in VALID_STATES) { "PR state must be open, closed or all" }
        return request(
            "GET",
            "${repoPath(owner, repo)}/pulls?state=${state.urlQuery()}" +
                "&per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        ).asArray().mapNotNull { parsePullRequest(it.asObjectOrNull()) }
    }

    /** Open a DRAFT pull request [head] → [base] (never ready-for-review). */
    suspend fun createDraftPullRequest(
        owner: String,
        repo: String,
        title: String,
        head: String,
        base: String,
        body: String = "",
    ): GhPullRequest {
        require(title.isNotBlank() && head.isNotBlank() && base.isNotBlank()) {
            "PR title, head and base must not be blank"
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

    // --- Actions ----------------------------------------------------------------

    /** Recent workflow runs, newest first. Optional branch/status filters. */
    suspend fun listActionsRuns(
        owner: String,
        repo: String,
        branch: String? = null,
        status: String? = null,
        page: Int = 1,
        perPage: Int = 30,
    ): List<GhActionsRun> {
        val query = StringBuilder(
            "?per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        )
        if (!branch.isNullOrBlank()) query.append("&branch=").append(branch.urlQuery())
        if (!status.isNullOrBlank()) query.append("&status=").append(status.urlQuery())
        val json = request(
            "GET",
            "${repoPath(owner, repo)}/actions/runs$query",
        ).asObjectOrNull() ?: return emptyList()
        return (json["workflow_runs"].asArray()).mapNotNull { parseRun(it.asObjectOrNull()) }
    }

    // --- releases ---------------------------------------------------------------

    suspend fun listReleases(
        owner: String,
        repo: String,
        page: Int = 1,
        perPage: Int = 30,
    ): List<GhRelease> =
        request(
            "GET",
            "${repoPath(owner, repo)}/releases" +
                "?per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        ).asArray().mapNotNull { parseRelease(it.asObjectOrNull()) }

    /**
     * Download URL of the newest published (non-draft) release's first APK
     * asset, or null when no release carries an APK. This is the URL to
     * hand to a downloader/browser for installing the built app.
     */
    suspend fun latestApkDownloadUrl(owner: String, repo: String): String? =
        listReleases(owner, repo)
            .filter { !it.draft }
            .firstNotNullOfOrNull { it.firstApkDownloadUrl }

    // --- parsing ------------------------------------------------------------------

    private fun parseRepo(json: Map<String, Any?>?): GitHubRepo? {
        if (json == null) return null
        val fullName = json.str("full_name") ?: return null
        return GitHubRepo(
            fullName = fullName,
            owner = json.obj("owner")?.str("login") ?: fullName.substringBefore('/'),
            name = json.str("name") ?: fullName.substringAfter('/'),
            private = json.bool("private") ?: false,
            defaultBranch = json.str("default_branch") ?: "main",
            htmlUrl = json.str("html_url"),
            description = json.str("description"),
            updatedAt = json.str("updated_at"),
        )
    }

    private fun parseIssue(json: Map<String, Any?>?): GhIssue? {
        if (json == null) return null
        val number = json.long("number")?.toInt() ?: return null
        return GhIssue(
            number = number,
            title = json.str("title") ?: "",
            state = json.str("state") ?: "open",
            body = json.str("body"),
            htmlUrl = json.str("html_url"),
            authorLogin = json.obj("user")?.str("login"),
            labels = json["labels"].asArray().mapNotNull {
                it.asObjectOrNull()?.str("name") ?: (it as? String)
            },
            commentsCount = (json.long("comments") ?: 0L).toInt(),
            createdAt = json.str("created_at"),
            updatedAt = json.str("updated_at"),
            isPullRequest = json.containsKey("pull_request"),
        )
    }

    private fun parseComment(json: Map<String, Any?>?): GhComment? {
        if (json == null) return null
        return GhComment(
            id = json.long("id") ?: 0L,
            body = json.str("body") ?: "",
            authorLogin = json.obj("user")?.str("login"),
            htmlUrl = json.str("html_url"),
            createdAt = json.str("created_at"),
        )
    }

    private fun parsePullRequest(json: Map<String, Any?>?): GhPullRequest? {
        if (json == null) return null
        val number = json.long("number")?.toInt() ?: return null
        return GhPullRequest(
            number = number,
            title = json.str("title") ?: "",
            state = json.str("state") ?: "open",
            draft = json.bool("draft") ?: false,
            htmlUrl = json.str("html_url"),
            authorLogin = json.obj("user")?.str("login"),
            headRef = json.obj("head")?.str("ref"),
            baseRef = json.obj("base")?.str("ref"),
            createdAt = json.str("created_at"),
        )
    }

    private fun parseRun(json: Map<String, Any?>?): GhActionsRun? {
        if (json == null) return null
        return GhActionsRun(
            id = json.long("id") ?: return null,
            name = json.str("name"),
            displayTitle = json.str("display_title"),
            runNumber = (json.long("run_number") ?: 0L).toInt(),
            event = json.str("event"),
            status = json.str("status"),
            conclusion = json.str("conclusion"),
            branch = json.str("head_branch"),
            headSha = json.str("head_sha"),
            htmlUrl = json.str("html_url"),
            createdAt = json.str("created_at"),
            updatedAt = json.str("updated_at"),
        )
    }

    private fun parseRelease(json: Map<String, Any?>?): GhRelease? {
        if (json == null) return null
        return GhRelease(
            id = json.long("id") ?: 0L,
            tagName = json.str("tag_name") ?: return null,
            name = json.str("name"),
            draft = json.bool("draft") ?: false,
            prerelease = json.bool("prerelease") ?: false,
            htmlUrl = json.str("html_url"),
            publishedAt = json.str("published_at"),
            assets = json["assets"].asArray().mapNotNull { item ->
                val asset = item.asObjectOrNull() ?: return@mapNotNull null
                GhReleaseAsset(
                    id = asset.long("id") ?: 0L,
                    name = asset.str("name") ?: return@mapNotNull null,
                    sizeBytes = asset.long("size") ?: 0L,
                    contentType = asset.str("content_type"),
                    downloadCount = (asset.long("download_count") ?: 0L).toInt(),
                    downloadUrl = asset.str("browser_download_url"),
                    apiUrl = asset.str("url"),
                )
            },
        )
    }

    // --- transport ------------------------------------------------------------------

    private fun repoPath(owner: String, repo: String): String {
        require(OWNER_OR_REPO.matches(owner) && REPO.matches(repo)) {
            "Invalid GitHub owner/repo: $owner/$repo"
        }
        return "/repos/$owner/$repo"
    }

    private suspend fun request(method: String, path: String, body: Any? = null): Any? {
        val token = tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw GitHubException(401, "GitHub is not connected (no token stored)")
        return withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(baseUrl + path)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", Http.USER_AGENT)
            if (body != null) {
                builder.method(method, MiniJson.stringify(body).toRequestBody(JSON_MEDIA))
            } else {
                builder.method(method, null)
            }
            http.newCall(builder.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw GitHubException(
                        statusCode = response.code,
                        message = gitHubErrorDetail(text)
                            ?: "GitHub request failed (HTTP ${response.code})",
                        rateLimitResetEpochSec =
                            response.header("X-RateLimit-Reset")?.toLongOrNull(),
                        retryAfterSec = response.header("Retry-After")?.toLongOrNull(),
                    )
                }
                if (text.isBlank()) null else MiniJson.parse(text)
            }
        }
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
                segments.none { it.isEmpty() || it == "." || it == ".." || it == ".git" },
        ) { "Unsafe repo file path: $path" }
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
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val OWNER_OR_REPO = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]*[A-Za-z0-9])?")
        private val REPO = Regex("\\.?[A-Za-z0-9](?:[A-Za-z0-9_.-]*[A-Za-z0-9_-])?")
        private val REPO_NAME = Regex("[A-Za-z0-9_.-]{1,100}")
        private val VALID_STATES = setOf("open", "closed", "all")
    }
}
