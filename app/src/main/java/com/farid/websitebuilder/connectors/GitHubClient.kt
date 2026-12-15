package com.farid.websitebuilder.connectors

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import com.farid.websitebuilder.net.Http

/**
 * S10 — GitHub REST client (PAT-based).
 *
 * The token comes from [ConnectorStore] at call time and is only ever sent
 * in the Authorization header to api.github.com. It is never logged and
 * never appears in exception messages.
 *
 * JSON is parsed with the small pure-Kotlin parser at the bottom of this
 * file instead of org.json, whose methods are stubs on the JVM unit-test
 * classpath (so org.json code cannot be unit-tested).
 */

data class GitHubUser(
    val login: String,
    val id: Long,
    val name: String?,
    val avatarUrl: String?,
    val htmlUrl: String?,
    /**
     * Granted classic-OAuth scopes from `X-OAuth-Scopes`, or null when
     * the header was absent (fine-grained PATs send none, so absence
     * means "unknown", not "no access"). See M1 scope verification.
     */
    val oauthScopes: List<String>? = null,
)

/** One GitHub App installation accessible to a user access token. */
data class GitHubAppInstallation(
    val id: Long,
    val appId: Long?,
    val appSlug: String?,
    val accountLogin: String?,
    /** Suspended installations grant no access until unsuspended. */
    val suspended: Boolean,
)

/**
 * Whether the GitHub App behind a user access token (`ghu_`) is
 * actually installed somewhere the user can reach. A user token is
 * issued on authorization alone — without an installation it can
 * read `/user` but no repository, so "connected + verified" must
 * require [INSTALLED]. [UNKNOWN] (malformed/truncated answer) is
 * never read as "not installed".
 */
enum class GitHubInstallationState { INSTALLED, NOT_INSTALLED, UNKNOWN }

/** One page of a list endpoint plus whether more pages exist (M6). */
data class GitHubPage<T>(
    val items: List<T>,
    val hasNext: Boolean,
    val totalCount: Int? = null,
    /**
     * Raw page number to request next, when it is not simply
     * `page + 1` (issue listing consumes several raw pages to fill one
     * result after PR filtering; pass-3 M1). Null = page + 1.
     */
    val nextPage: Int? = null,
)

/** Result of createBranch: [created] is false for a pre-existing branch (M10). */
data class GitHubBranchResult(
    val sha: String,
    val created: Boolean,
)

data class GitHubRepo(
    val fullName: String,
    val owner: String,
    val name: String,
    val private: Boolean,
    val defaultBranch: String,
    val htmlUrl: String?,
    val description: String?,
    val updatedAt: String?,
)

data class GitHubPullRequest(
    val number: Int,
    val title: String,
    val htmlUrl: String?,
    val draft: Boolean,
    val state: String,
)

/** One file to write in a [GitHubClient.pushFiles] commit. */
data class GitHubFilePush(
    /** Repo-relative path, e.g. "src/index.html". */
    val path: String,
    val content: String,
)

class GitHubException(
    val statusCode: Int,
    message: String,
    /** Epoch seconds when the rate limit resets, if GitHub reported one. */
    val rateLimitResetEpochSec: Long? = null,
    /** Seconds to wait before retrying (secondary rate limit), if reported. */
    val retryAfterSec: Long? = null,
    /** `X-RateLimit-Remaining`, if GitHub reported one (pass-3 M2). */
    val rateLimitRemaining: Int? = null,
) : IOException(message) {
    /**
     * Only 401 means the credential itself is bad. A 403 is usually a
     * permission/scope, SSO or rate-limit problem — treating it as an auth
     * failure would make callers discard a still-valid token.
     */
    val isAuthError: Boolean get() = statusCode == 401

    /**
     * 429, or a 403 that is actually a rate limit (pass-3 M2):
     * GitHub sends `X-RateLimit-Reset` on ordinary 403s too, so the
     * reset header alone proves nothing. A 403 counts only with
     * `Retry-After` (secondary limit) or remaining quota exhausted.
     */
    val isRateLimited: Boolean
        get() = statusCode == 429 ||
            (statusCode == 403 &&
                (retryAfterSec != null || rateLimitRemaining == 0))
}

/**
 * Validate + normalize a GitHub API base URL. The stored token is sent to
 * this host, so "any https URL" is NOT enough: only api.github.com (or a
 * loopback test double) may receive it. Returns the URL without a trailing
 * slash so `baseUrl + path` can never produce a double slash.
 */
internal fun requireGitHubBaseUrl(baseUrl: String): String {
    val parsed = baseUrl.trim().toHttpUrlOrNull()
    require(
        parsed != null && Http.isAllowedUrl(baseUrl.trim()) &&
            parsed.host == "api.github.com" &&
            parsed.username.isEmpty() && parsed.password.isEmpty() &&
            parsed.query == null && parsed.fragment == null &&
            // No path prefix and no non-standard port: the token must
            // go to exactly https://api.github.com (L2). Pass-4 L7:
            // the loopback test-double allowance no longer ships —
            // tests use OkHttp interceptors, never a local server.
            parsed.encodedPath in listOf("", "/") &&
            parsed.port == 443,
    ) { "GitHub base URL must be https://api.github.com" }
    return baseUrl.trim().trimEnd('/')
}

/**
 * Parse `X-OAuth-Scopes` (pass-3 M4, pass-4 L2). Absent header =
 * unknown (fine-grained PAT). An EMPTY header means no scopes
 * granted for every credential type except a fine-grained token
 * (`github_pat_`), whose per-repo permissions send no usable header.
 */
internal fun parseOAuthScopesHeader(
    header: String?,
    token: String?,
): List<String>? {
    if (header == null) return null
    // Pass-5 L2: drop scope elements without a scope shape
    // (newline/control-bearing elements forge card lines).
    val scopes = sanitizeGitHubGrantedScopes(
        header.split(',').map { it.trim() }.filter { it.isNotEmpty() },
    )
    if (scopes.isNotEmpty()) return scopes
    // Pass-4 L2: only a fine-grained PAT (`github_pat_`) has an
    // unknowable scope set. Every other credential type — classic
    // `ghp_`/`gho_`, OAuth `ghu_`/`ghs_`/`ghr_`, legacy 40-hex —
    // reporting an empty header was granted NO scopes.
    // GitHub App user tokens (`ghu_`) also carry no OAuth scopes:
    // permissions come from the app installation, so an empty
    // header is unknown, not "no repo write".
    val unknownScopes = token?.startsWith("github_pat_") == true ||
        token?.startsWith("ghu_") == true
    return if (unknownScopes) null else emptyList()
}

/** Parsed `/user/installations` page; [malformed] = some entry unreadable. */
internal data class GitHubInstallationsPage(
    val totalCount: Int?,
    val installations: List<GitHubAppInstallation>,
    val malformed: Boolean,
)

/**
 * Exact integer value of a JSON number, or null for anything else
 * (string/bool/null, a fraction like 7.5, or out of Long range).
 * Truncating 7.5 to 7 would bless a malformed id/total as real.
 */
internal fun Any?.exactLongOrNull(): Long? = when (this) {
    is Int, is Long, is Short, is Byte -> (this as Number).toLong()
    is Double -> takeIf {
        it.isFinite() && it % 1.0 == 0.0 &&
            it >= -9223372036854775808.0 && it < 9223372036854775808.0
    }?.toLong()
    is Float -> takeIf {
        it.isFinite() && it % 1.0f == 0.0f &&
            it >= -9223372036854775808.0f && it < 9223372036854775808.0f
    }?.toLong()
    else -> null
}

/**
 * Parse one `/user/installations` body. Null when the shape is not
 * the documented `{total_count, installations:[…]}` object at all
 * (unknown, never "no installation"). An entry counts only when it
 * is well-formed: a positive integer `id` and a `suspended_at`
 * that is null/absent (usable) or a non-blank string (suspended).
 * Anything else — `{}`, a missing/zero/string/fractional id, a
 * non-string or blank `suspended_at` — is excluded and sets
 * [GitHubInstallationsPage.malformed], so it can never be read as
 * a usable installation. `total_count` is kept only as an exact
 * non-negative integer; missing/invalid stays null (unknown).
 * Pure; unit-tested.
 */
internal fun parseGitHubInstallationsPage(
    body: Any?,
): GitHubInstallationsPage? {
    val obj = body.asObjectOrNull() ?: return null
    val raw = obj["installations"] as? List<*> ?: return null
    var malformed = false
    val installations = mutableListOf<GitHubAppInstallation>()
    for (item in raw) {
        val entry = item.asObjectOrNull()
        val id = entry?.get("id").exactLongOrNull()
        val suspendedAt = entry?.get("suspended_at")
        if (entry == null || id == null || id <= 0 ||
            (suspendedAt != null &&
                (suspendedAt !is String || suspendedAt.isBlank()))
        ) {
            malformed = true
            continue
        }
        installations += GitHubAppInstallation(
            id = id,
            appId = entry.long("app_id"),
            appSlug = entry.str("app_slug")
                ?.takeIf { it.isNotBlank() && it.length <= 100 },
            accountLogin = entry.obj("account")?.str("login")
                ?.takeIf { isValidGitHubLogin(it) },
            suspended = suspendedAt is String,
        )
    }
    return GitHubInstallationsPage(
        totalCount = obj["total_count"].exactLongOrNull()
            ?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt(),
        installations = installations,
        malformed = malformed,
    )
}

/**
 * Installation decision from the pages actually read. Pure;
 * unit-tested. A well-formed usable installation (positive id, not
 * suspended) proves [GitHubInstallationState.INSTALLED] outright.
 * Only a complete, readable, empty-or-all-suspended answer whose
 * `total_count` exactly matches the installations read is
 * [GitHubInstallationState.NOT_INSTALLED]: malformed entries,
 * unread pages, a missing/invalid `total_count`, or any
 * `total_count` mismatch are [GitHubInstallationState.UNKNOWN].
 */
internal fun gitHubInstallationState(
    installations: List<GitHubAppInstallation>,
    totalCount: Int?,
    malformed: Boolean,
    hasMorePages: Boolean,
): GitHubInstallationState = when {
    installations.any { it.id > 0 && !it.suspended } ->
        GitHubInstallationState.INSTALLED
    malformed || hasMorePages -> GitHubInstallationState.UNKNOWN
    installations.any { it.id <= 0 } -> GitHubInstallationState.UNKNOWN
    totalCount == null || totalCount != installations.size ->
        GitHubInstallationState.UNKNOWN
    else -> GitHubInstallationState.NOT_INSTALLED
}

/** GitHub error body -> human detail, incl. the errors[] validation list. */
internal fun gitHubErrorDetail(text: String): String? {
    val json = runCatching { MiniJson.parse(text).asObjectOrNull() }.getOrNull()
        ?: return null
    val message = json.str("message")
    val details = json["errors"].asArray().mapNotNull { item ->
        val obj = item.asObjectOrNull()
        if (obj == null) {
            item as? String
        } else {
            listOfNotNull(obj.str("field"), obj.str("code"), obj.str("message"))
                .joinToString(" ")
                .takeIf { it.isNotBlank() }
        }
    }.distinct()
    val joined = details.joinToString("; ").takeIf { it.isNotBlank() }
    val combined = when {
        message != null && joined != null && joined !in message ->
            "$message ($joined)"
        else -> message ?: joined
    }
    // Server text is untrusted and may echo submitted content: redact
    // token shapes and cap length before it reaches the model (M8).
    return combined?.let { redactSecrets(it).take(500) }
}

class GitHubClient(
    private val tokenProvider: () -> String?,
    private val http: OkHttpClient = defaultHttp(),
    baseUrl: String = "https://api.github.com",
) {
    // The token must only ever go to api.github.com over https. Audit A5.
    private val baseUrl: String = requireGitHubBaseUrl(baseUrl)

    /** Validated `/repos/{owner}/{repo}` — owner/repo can never be a path. */
    private fun repoPath(owner: String, repo: String): String {
        require(OWNER_OR_REPO.matches(owner) && REPO.matches(repo)) {
            "Invalid GitHub owner/repo"
        }
        return "/repos/$owner/$repo"
    }

    /** Convenience: read the GitHub PAT straight from the encrypted store. */
    constructor(store: ConnectorStore) : this(tokenProvider = { store.tokenFor(Connectors.GITHUB.id) })

    /** GET /user — also the PAT validation call used by the connect dialog. */
    suspend fun me(): GitHubUser {
        // Capture the credential ONCE (pass-4 L2): re-reading the
        // provider after the request could parse scopes against a
        // different token than the one that was sent.
        // Under a credential pin the snapshot token is the one
        // sent (requestWithHeaders enforces it); capture that one
        // so scopes are parsed against the wire credential.
        val token = currentCoroutineContext()[GitHubCredentialPin]?.token
            ?: tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw GitHubException(401, "GitHub is not connected (no token stored)")
        val result = requestWithHeaders("GET", "/user", tokenOverride = token)
        val json = result.body.asObject()
        return GitHubUser(
            // Pass-5 L2: never trust/render a login without
            // GitHub's login shape (newline/token-shaped labels
            // reached toasts and the store verbatim).
            login = json.str("login")?.takeIf { isValidGitHubLogin(it) }
                ?: throw GitHubException(
                    0,
                    "GitHub user response missing a valid login",
                ),
            id = json.long("id") ?: 0L,
            // Display name is server text: one-line/redact it like
            // every other echoed field, never raw newlines/tokens.
            name = json.str("name")?.let { oneLineGitHubText(it, 100) }
                ?.takeIf { it.isNotBlank() },
            avatarUrl = safeGitHubUrl(json.str("avatar_url")),
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            oauthScopes = parseOAuthScopesHeader(
                result.headers["x-oauth-scopes"],
                token,
            ),
        )
    }

    /**
     * GET /user/installations — installations of the GitHub App
     * that issued this user access token which the user can reach
     * (the endpoint is scoped to that app; it needs a user-to-server
     * token, so callers must only ask for `ghu_` credentials).
     * Follows pages until a usable (non-suspended) installation is
     * found; a definitive empty/all-suspended answer is
     * [GitHubInstallationState.NOT_INSTALLED], anything unreadable
     * or cut short is [GitHubInstallationState.UNKNOWN]. HTTP and
     * network failures throw [GitHubException] for the caller to
     * classify (transient vs definitive).
     */
    suspend fun appInstallationState(): GitHubInstallationState {
        val token = currentCoroutineContext()[GitHubCredentialPin]?.token
            ?: tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw GitHubException(401, "GitHub is not connected (no token stored)")
        val seen = mutableListOf<GitHubAppInstallation>()
        var malformed = false
        var page = 1
        while (page <= MAX_INSTALLATION_PAGES) {
            val result = requestWithHeaders(
                "GET",
                "/user/installations?per_page=100&page=$page",
                tokenOverride = token,
            )
            val parsed = parseGitHubInstallationsPage(result.body)
                ?: return GitHubInstallationState.UNKNOWN
            seen += parsed.installations
            malformed = malformed || parsed.malformed
            if (seen.any { it.id > 0 && !it.suspended }) {
                return GitHubInstallationState.INSTALLED
            }
            if (!result.hasNextPage) {
                return gitHubInstallationState(
                    installations = seen,
                    totalCount = parsed.totalCount,
                    malformed = malformed,
                    hasMorePages = false,
                )
            }
            page++
        }
        // More pages exist beyond the cap and none seen so far was
        // usable: absence is not proven.
        return GitHubInstallationState.UNKNOWN
    }

    /** GET /user/repos — repos the token owner can access, newest first. */
    suspend fun listRepos(page: Int = 1, perPage: Int = 50): List<GitHubRepo> =
        listReposPage(page, perPage).items

    /** [listRepos] with the Link-header has-next signal kept (M6). */
    suspend fun listReposPage(page: Int = 1, perPage: Int = 50): GitHubPage<GitHubRepo> {
        val result = requestWithHeaders(
            "GET",
            "/user/repos?sort=updated&per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        )
        val arr = result.body.asArray()
        val repos = arr.mapNotNull { item ->
            val repo = item.asObjectOrNull() ?: return@mapNotNull null
            val fullName = repo.str("full_name") ?: return@mapNotNull null
            // full_name must really be owner/name with both halves
            // valid; a malformed echo must not become a repo whose
            // owner/name later address a different path.
            val ownerPart = fullName.substringBefore('/', "")
            val namePart = fullName.substringAfter('/', "")
            if (!isValidGitHubLogin(ownerPart) ||
                !REPO.matches(namePart) || '/' in namePart
            ) {
                return@mapNotNull null
            }
            GitHubRepo(
                fullName = fullName,
                owner = repo.obj("owner")?.str("login")
                    ?.takeIf { isValidGitHubLogin(it) } ?: ownerPart,
                name = repo.str("name")?.takeIf { REPO.matches(it) }
                    ?: namePart,
                // Never guess "public": a missing private flag
                // drops the repo instead of mislabelling it.
                private = repo.bool("private") ?: return@mapNotNull null,
                // Pass-4 L2: never guess "main" — a wrong default
                // defeats the default-branch fence. No field, no repo.
                defaultBranch = repo.str("default_branch")
                    ?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null,
                htmlUrl = safeGitHubUrl(repo.str("html_url")),
                description = repo.str("description"),
                updatedAt = repo.str("updated_at"),
            )
        }
        return GitHubPage(repos, hasNext = result.hasNextPage)
    }

    /** Default branch of a repo, for the default-branch write fence. */
    suspend fun defaultBranch(owner: String, repo: String): String =
        request("GET", repoPath(owner, repo)).asObject()
            .str("default_branch")?.takeIf { it.isNotBlank() }
            // Pass-4 L2: guessing "main" would fence the wrong branch.
            ?: throw GitHubException(
                0,
                "GitHub repo response missing default_branch",
            )

    /** List branch names on [owner]/[repo] (capped to one page of [perPage]). */
    suspend fun listBranches(
        owner: String,
        repo: String,
        perPage: Int = 50,
    ): List<String> {
        val arr = request(
            "GET",
            "${repoPath(owner, repo)}/branches?per_page=${perPage.coerceIn(1, 100)}",
        ).asArray()
        return arr.mapNotNull { item ->
            item.asObjectOrNull()?.str("name")?.takeIf { it.isNotBlank() }
        }
    }

    /** Create a repository under the signed-in GitHub user (`POST /user/repos`). */
    suspend fun createRepository(
        name: String,
        privateRepo: Boolean,
        description: String = "Website built with Website Builder",
    ): GitHubRepo {
        require(REPO.matches(name)) { "Invalid GitHub repository name" }
        val json = request(
            "POST",
            "/user/repos",
            body = mapOf(
                "name" to name,
                "private" to privateRepo,
                "auto_init" to true,
                "description" to description.take(250),
            ),
        ).asObject()
        val fullName = json.str("full_name")
            ?: throw GitHubException(0, "GitHub create-repo response missing full_name")
        val ownerPart = fullName.substringBefore('/', "")
        val namePart = fullName.substringAfter('/', "")
        return GitHubRepo(
            fullName = fullName,
            owner = json.obj("owner")?.str("login")
                ?.takeIf { isValidGitHubLogin(it) } ?: ownerPart,
            name = json.str("name")?.takeIf { REPO.matches(it) } ?: namePart,
            private = json.bool("private") ?: privateRepo,
            defaultBranch = json.str("default_branch")?.takeIf { it.isNotBlank() } ?: "main",
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            description = json.str("description"),
            updatedAt = json.str("updated_at"),
        )
    }

    /**
     * Read recursive blob SHA-1s (`path -> sha`) at [branchOrSha] for accurate
     * client-side change detection. Returns `emptyMap() to false` if the branch
     * does not exist yet (404), or `(map, true)` if GitHub truncated the tree.
     */
    suspend fun repoTreeBlobShas(
        owner: String,
        repo: String,
        branchOrSha: String,
    ): Pair<Map<String, String>, Boolean> {
        requireValidGitRefName(branchOrSha)
        val headSha = branchSha(owner, repo, branchOrSha) ?: return emptyMap<String, String>() to false
        val headCommit = request("GET", "${repoPath(owner, repo)}/git/commits/${headSha.requireSha()}").asObject()
        val baseTreeSha = headCommit.obj("tree")?.str("sha") ?: return emptyMap<String, String>() to false
        val treeJson = request(
            "GET",
            "${repoPath(owner, repo)}/git/trees/${baseTreeSha.requireSha()}?recursive=1",
        ).asObject()
        val truncated = treeJson.bool("truncated") == true
        val map = LinkedHashMap<String, String>()
        for (item in treeJson["tree"].asArray()) {
            val obj = item.asObjectOrNull() ?: continue
            if (obj.str("type") != "blob") continue
            val path = obj.str("path") ?: continue
            val sha = obj.str("sha") ?: continue
            map[path] = sha
        }
        return map to truncated
    }

    /** HEAD sha of [branch], or null if the branch does not exist. */
    suspend fun branchSha(owner: String, repo: String, branch: String): String? {
        requireValidGitRefName(branch)
        return try {
            val sha = request(
                "GET",
                "${repoPath(owner, repo)}/git/ref/heads/${branch.urlPath()}",
            ).asObject().obj("object")?.str("sha")
            // A present-but-malformed sha is a broken response, not
            // "branch does not exist" (which would invite creating
            // over / pushing onto an unchecked ref).
            if (sha != null && !SHA.matches(sha)) {
                throw GitHubException(0, "GitHub branch response had a malformed sha")
            }
            sha
        } catch (e: GitHubException) {
            if (e.statusCode == 404) null else throw e
        }
    }

    /**
     * Create [newBranch] from [fromBranch] (default: the repo default branch
     * is NOT assumed — pass it explicitly, e.g. from [GitHubRepo.defaultBranch]).
     * If the branch already exists, returns its current sha with
     * [GitHubBranchResult.created] false instead of failing, so callers
     * never claim a stale branch was freshly created (M10).
     */
    suspend fun createBranch(
        owner: String,
        repo: String,
        newBranch: String,
        fromBranch: String,
    ): GitHubBranchResult {
        requireValidGitRefName(newBranch, "new branch")
        requireValidGitRefName(fromBranch, "source branch")
        branchSha(owner, repo, newBranch)?.let {
            return GitHubBranchResult(it, created = false)
        }
        val fromSha = branchSha(owner, repo, fromBranch)
            ?: throw GitHubException(404, "Branch '$fromBranch' not found in $owner/$repo")
        val json = try {
            request(
                "POST", "${repoPath(owner, repo)}/git/refs",
                body = mapOf("ref" to "refs/heads/$newBranch", "sha" to fromSha),
            ).asObject()
        } catch (e: GitHubException) {
            // Created concurrently between the existence check and the POST:
            // the documented contract is to return its sha, not fail.
            if (e.statusCode == 422) {
                val existing = branchSha(owner, repo, newBranch) ?: throw e
                return GitHubBranchResult(existing, created = false)
            }
            throw e
        }
        return GitHubBranchResult(
            json.obj("object")?.str("sha") ?: fromSha,
            created = true,
        )
    }

    /**
     * Push [files] to [branch] as ONE commit via the Git Trees API
     * (blobs → tree → commit → fast-forward ref). The branch must already
     * exist (see [createBranch]). Returns the new commit sha.
     *
     * Fenced here, not only in the tool layer (M4): secret paths/content
     * are refused, executable CI config needs [confirmExecutableConfig]
     * (H2), and pushing straight to the repo's default branch needs
     * [confirmDefaultBranch] (H1). Both flags default to false and are
     * meant to be set only after the user confirmed in the UI — never
     * from model-supplied arguments alone.
     */
    suspend fun pushFiles(
        owner: String,
        repo: String,
        branch: String,
        files: List<GitHubFilePush>,
        message: String,
        confirmDefaultBranch: Boolean = false,
        confirmExecutableConfig: Boolean = false,
    ): String {
        // Caps live here, not only in the tool layer, so a direct
        // caller cannot push unbounded (pass-3 M5). Each file becomes
        // one blob request, so the count cap also bounds request fan-out.
        require(files.size in 1..MAX_PUSH_FILES) {
            "Push takes 1-$MAX_PUSH_FILES files per commit " +
                "(${files.size} given). Split the push."
        }
        val totalChars = files.sumOf { it.content.length.toLong() }
        require(totalChars <= MAX_PUSH_CHARS) {
            "Pushed content is too large for one commit " +
                "($totalChars chars, max $MAX_PUSH_CHARS). Split the push."
        }
        require(message.isNotBlank() && message.length <= 10_000) {
            "Commit message must be 1-10000 chars"
        }
        requireValidGitRefName(branch)
        requireNoSecretMaterial(message, "the commit message")
        // Validate + normalize every path BEFORE creating any blob, so a
        // bad path late in the list cannot leave a half-prepared push.
        val normalizedPaths = files.map { normalizeTreePath(it.path) }
        require(normalizedPaths.distinct().size == normalizedPaths.size) {
            "Duplicate file paths in one push"
        }
        for ((index, file) in files.withIndex()) {
            requireNotSecretPath(normalizedPaths[index])
            requireExecutableConfigAllowed(
                normalizedPaths[index],
                confirmExecutableConfig,
            )
            requireNoSecretMaterial(
                file.content,
                "the content of ${normalizedPaths[index]}",
            )
            requireEnvTemplatePlaceholdersOnly(
                normalizedPaths[index],
                file.content,
            )
        }
        if (!confirmDefaultBranch) {
            val default = defaultBranch(owner, repo)
            require(branch != default) {
                "Refused: '$branch' is the default branch of " +
                    "$owner/$repo. Push to a work branch and open a " +
                    "draft PR, or get explicit user confirmation " +
                    "(confirm_default_branch). Do not set that flag " +
                    "yourself."
            }
        }
        val headSha = branchSha(owner, repo, branch)
            ?: throw GitHubException(404, "Branch '$branch' not found in $owner/$repo")
        val headCommit = request("GET", "${repoPath(owner, repo)}/git/commits/${headSha.requireSha()}").asObject()
        val baseTreeSha = headCommit.obj("tree")?.str("sha")
            ?: throw GitHubException(0, "Could not read base tree of $owner/$repo@$branch")

        // Existing modes of overwritten paths (pass-4 M1): a symlink
        // is never overwritten, an executable needs the
        // executable-config confirmation (its exec bit survives).
        // Pass-5 M5: a truncated/failed tree read makes modes
        // UNKNOWN, not "regular file" — mirroring the Work path,
        // unknown mode needs the executable-config confirmation
        // instead of silently flattening a symlink/submodule/exec
        // bit the user never confirmed replacing. Gitlink
        // (`commit`, mode 160000) and tree entries are included,
        // and cancellation is never swallowed by the tree read.
        var modesUnknown = false
        val existingModes: Map<String, String> = try {
            val treeJson = request(
                "GET",
                "${repoPath(owner, repo)}/git/trees/${baseTreeSha.requireSha()}?recursive=1",
            ).asObject()
            if (treeJson.bool("truncated") == true) modesUnknown = true
            treeJson["tree"].asArray().mapNotNull { item ->
                val obj = item.asObjectOrNull() ?: return@mapNotNull null
                val path = obj.str("path") ?: return@mapNotNull null
                val mode = obj.str("mode") ?: return@mapNotNull null
                path to mode
            }.toMap()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GitHubException) {
            modesUnknown = true
            emptyMap()
        }
        for ((index, _) in files.withIndex()) {
            val path = normalizedPaths[index]
            val mode = existingModes[path]
            if (mode == null && modesUnknown) {
                require(confirmExecutableConfig) {
                    "Refused: '$path' may already exist and its git " +
                        "mode could not be verified (truncated or " +
                        "failed tree read; it may be a symlink, " +
                        "submodule or executable). Pushing it needs " +
                        "explicit user confirmation " +
                        "(confirm_executable_config). Do not set " +
                        "that flag yourself."
                }
            } else {
                requireExistingGitModeAllowed(
                    path,
                    mode,
                    confirmExecutableConfig,
                )
            }
        }

        val treeEntries = files.mapIndexed { index, file ->
            val blob = request(
                "POST", "${repoPath(owner, repo)}/git/blobs",
                body = mapOf(
                    "content" to Base64.getEncoder().encodeToString(file.content.toByteArray(Charsets.UTF_8)),
                    "encoding" to "base64",
                ),
            ).asObject()
            mapOf(
                "path" to normalizedPaths[index],
                "mode" to (existingModes[normalizedPaths[index]] ?: "100644"),
                "type" to "blob",
                "sha" to (blob.str("sha") ?: throw GitHubException(0, "Blob creation failed for ${file.path}")),
            )
        }

        val tree = request(
            "POST", "${repoPath(owner, repo)}/git/trees",
            body = mapOf("base_tree" to baseTreeSha, "tree" to treeEntries),
        ).asObject()
        val treeSha = tree.str("sha") ?: throw GitHubException(0, "Tree creation failed")

        val commit = request(
            "POST", "${repoPath(owner, repo)}/git/commits",
            body = mapOf("message" to message, "tree" to treeSha, "parents" to listOf(headSha)),
        ).asObject()
        val commitSha = commit.str("sha") ?: throw GitHubException(0, "Commit creation failed")

        request(
            "PATCH", "${repoPath(owner, repo)}/git/refs/heads/${branch.urlPath()}",
            body = mapOf("sha" to commitSha, "force" to false),
        )
        return commitSha
    }

    /**
     * Open a DRAFT pull request [head] → [base]. Same fences as
     * [GitHubWork.createDraftPullRequest] (pass-3 M5): title/body
     * caps, and the compare-API diff check — secret-path files are
     * refused, code-execution config and ≥300-file diffs need
     * [confirmExecutableConfig]. Prefer the Work version; this
     * duplicate must never be the weaker door.
     */
    suspend fun createDraftPullRequest(
        owner: String,
        repo: String,
        title: String,
        head: String,
        base: String,
        body: String = "",
        confirmExecutableConfig: Boolean = false,
    ): GitHubPullRequest {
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
        // Pass-5 M4: fence the diff that will actually open.
        // Capture head/base SHAs, compare SHA...SHA, and re-check
        // both immediately before the POST; a branch that moved
        // meanwhile refuses instead of opening an unchecked diff.
        // (A move between the re-check and the POST remains
        // possible in principle; the window is one request wide
        // and GitHub offers no compare-and-create primitive.)
        val headSha = branchSha(owner, repo, head)
            ?: throw GitHubException(404, "Branch '$head' not found in $owner/$repo")
        val baseSha = branchSha(owner, repo, base)
            ?: throw GitHubException(404, "Branch '$base' not found in $owner/$repo")
        val compare = parseCompareChangedFiles(
            request(
                "GET",
                "${repoPath(owner, repo)}/compare/" +
                    "${baseSha.requireSha()}...${headSha.requireSha()}",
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
        val json = request(
            "POST", "${repoPath(owner, repo)}/pulls",
            body = mapOf(
                "title" to title,
                "head" to head,
                "base" to base,
                "body" to body,
                "draft" to true,
            ),
        ).asObject()
        val number = json.long("number")?.toInt()
        if (number == null || number <= 0) {
            throw GitHubException(0, "Unexpected GitHub pull request response")
        }
        return GitHubPullRequest(
            number = number,
            title = json.str("title") ?: title,
            htmlUrl = safeGitHubUrl(json.str("html_url")),
            draft = json.bool("draft") ?: true,
            state = json.str("state") ?: "open",
        )
    }

    // --- transport -------------------------------------------------------

    private suspend fun request(method: String, path: String, body: Any? = null): Any? =
        requestWithHeaders(method, path, body).body

    private suspend fun requestWithHeaders(
        method: String,
        path: String,
        body: Any? = null,
        tokenOverride: String? = null,
    ): GitHubHttpResult {
        // Pass-5 M2: under a credential pin (tool execute), every
        // request — including the final mutating one of a
        // multi-request push — re-checks the pinned credential is
        // still the stored, verified one and uses the snapshot
        // token, never whatever a mid-flight reconnect stored.
        val pin = currentCoroutineContext()[GitHubCredentialPin]
        // A pin outranks tokenOverride: me() captures the provider
        // token and passes it as an override, which must not
        // bypass the pin check or swap the wire credential.
        val token = pin?.let {
            if (!it.isCurrent()) {
                throw GitHubException(
                    401,
                    "GitHub credential changed during the operation; " +
                        "nothing further was sent. Retry the tool call.",
                )
            }
            it.token
        } ?: tokenOverride ?: tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw GitHubException(401, "GitHub is not connected (no token stored)")
        return gitHubApiRequest(http, baseUrl, token, method, path, body)
    }

    private fun String.urlPath(): String =
        split('/').joinToString("/") { segment ->
            // "." / ".." segments must never reach the URL as-is: OkHttp
            // would resolve them and walk the API path (audit A5).
            if (segment == "." || segment == "..") {
                segment.replace(".", "%2E")
            } else {
                java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
            }
        }

    private fun String.requireSha(): String {
        require(SHA.matches(this)) { "Invalid commit sha" }
        return this
    }

    /**
     * Normalize a repo-relative path or throw. The normalized form is what
     * goes into the tree — validating one form and pushing another (raw
     * backslashes / surrounding spaces) would create wrongly named files.
     */
    private fun normalizeTreePath(path: String): String {
        // Pass-5 L5: identical rules to GitHubWork.normalizeRepoPath
        // (leading '/' tolerated, backslash rejected) so the same
        // model-supplied path cannot succeed via one tool and fail
        // via the other.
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

    companion object {
        /** 10 pages × 100 installations is far beyond any real user. */
        private const val MAX_INSTALLATION_PAGES = 10
        private const val MAX_PUSH_FILES = 50
        private const val MAX_PUSH_CHARS = 512_000
        private val OWNER_OR_REPO = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]*[A-Za-z0-9])?")
        private val REPO = Regex("\\.?[A-Za-z0-9](?:[A-Za-z0-9_.-]*[A-Za-z0-9_-])?")
        private val SHA = Regex("[0-9a-fA-F]{7,64}")

        /** Shared guarded client (cleartext/downgrade/redirect rules). */
        fun defaultHttp(): OkHttpClient = Http.standard
    }
}

/**
 * Pass-5 M2 credential pin for one tool execute: the snapshot
 * token the availability/owned checks were evaluated under, plus
 * a liveness check (same store generation, still connected +
 * verified, same stored token). Carried in the coroutine context
 * so both clients enforce it before EVERY request without
 * threading a parameter through every call. The token is never
 * rendered ([toString] is redacted).
 */
internal class GitHubCredentialPin(
    val token: String,
    val isCurrent: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GitHubCredentialPin>

    override fun toString(): String = "GitHubCredentialPin(redacted)"
}

/** Compare-diff parse result: files plus "some entries unreadable". */
internal data class GitHubCompareDiff(
    val files: List<GitHubChangedFile>,
    val unknownDiff: Boolean,
)

/**
 * Parse a compare response WITHOUT silently dropping entries
 * (pass-4 M9): a non-array/missing `files`, a non-object entry, or
 * an entry without a filename makes the diff UNKNOWN (confirmation
 * required), because dropped entries defeat both the 300-file cap
 * and the secret/executable check.
 */
internal fun parseCompareChangedFiles(body: Any?): GitHubCompareDiff {
    val obj = body.asObjectOrNull()
        ?: return GitHubCompareDiff(emptyList(), unknownDiff = true)
    val rawFiles = obj["files"] as? List<*>
        ?: return GitHubCompareDiff(emptyList(), unknownDiff = true)
    var unknown = false
    val files = mutableListOf<GitHubChangedFile>()
    for (item in rawFiles) {
        val entry = item.asObjectOrNull()
        val filename = entry?.str("filename")?.takeIf { it.isNotBlank() }
        if (entry == null || filename == null) {
            unknown = true
            continue
        }
        val previous = entry["previous_filename"]
        if (previous != null && previous !is String) unknown = true
        files += GitHubChangedFile(
            filename,
            (previous as? String)?.takeIf { it.isNotBlank() },
        )
    }
    return GitHubCompareDiff(files, unknownDiff = unknown)
}

/** Parsed response body plus lower-cased response headers. */
internal data class GitHubHttpResult(
    val body: Any?,
    val headers: Map<String, String>,
) {
    /** True when the Link header advertises a next page (M6). */
    val hasNextPage: Boolean
        get() = headers["link"]?.let { link ->
            // Parse link-values, not a substring: a URL merely
            // containing rel="next" in its query is not a next page.
            Regex("""<[^>]*>\s*;\s*rel=["]next["]""").containsMatchIn(link)
        } == true
}

private val GITHUB_JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
private const val MAX_GITHUB_RESPONSE_BYTES = 4 * 1024 * 1024
private const val MAX_RATE_LIMIT_WAIT_SEC = 20L

/**
 * `Retry-After` as seconds: delta-seconds OR an HTTP-date
 * (RFC 9110 allows both; GitHub/CDN edges send the date form on
 * some 403/429s, and ignoring it lost the backoff entirely).
 * Null when absent/unparseable; past dates clamp to 0. Pure.
 */
internal fun parseRetryAfterSec(header: String?, nowMs: Long): Long? {
    val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    value.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
    val instant = runCatching {
        java.time.ZonedDateTime.parse(
            value,
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME,
        ).toInstant().toEpochMilli()
    }.getOrNull() ?: return null
    return ((instant - nowMs) / 1_000L).coerceAtLeast(0L)
}

/**
 * The one GitHub API transport shared by [GitHubClient] and [GitHubWork]
 * (L5: the duplicated copies were already drifting). Handles, for both:
 * coroutine cancellation cancelling the HTTP call (M9), a response-size
 * cap (L4), redacted/capped server error text (M8), malformed-JSON
 * wrapping (M8), and bounded retry of idempotent GETs on rate limits
 * (M7). Mutating calls are never auto-retried: a retry could duplicate
 * an issue/comment/commit whose first attempt actually landed.
 */
internal suspend fun gitHubApiRequest(
    http: OkHttpClient,
    baseUrl: String,
    token: String,
    method: String,
    path: String,
    body: Any? = null,
    accept: String = "application/vnd.github+json",
): GitHubHttpResult {
    var attempt = 0
    while (true) {
        try {
            return gitHubApiRequestOnce(http, baseUrl, token, method, path, body, accept)
        } catch (e: GitHubException) {
            val waitSec = e.retryAfterSec ?: e.rateLimitResetEpochSec?.let {
                it - System.currentTimeMillis() / 1_000L
            }
            // A reset instant already in the past means "retry
            // now", not "never retry": clamp instead of refusing.
            if (method != "GET" || !e.isRateLimited || attempt >= 2 ||
                waitSec == null || waitSec > MAX_RATE_LIMIT_WAIT_SEC
            ) {
                throw e
            }
            attempt++
            if (waitSec > 0) delay(waitSec * 1_000L)
        }
    }
}

private suspend fun gitHubApiRequestOnce(
    http: OkHttpClient,
    baseUrl: String,
    token: String,
    method: String,
    path: String,
    body: Any?,
    accept: String,
): GitHubHttpResult = withContext(Dispatchers.IO) {
    // Pass-4 M4: a malformed stored token must never reach the
    // Authorization header — OkHttp's validation exception embeds
    // the header value, i.e. the full credential.
    if (!isValidGitHubHeaderToken(token)) {
        throw GitHubException(
            401,
            "Stored GitHub credential is malformed. Tell the user " +
                "to reconnect GitHub from the menu → Connectors.",
        )
    }
    val builder = Request.Builder()
        .url(baseUrl + path)
        .header("Authorization", "Bearer $token")
        .header("Accept", accept)
        .header("X-GitHub-Api-Version", "2022-11-28")
        .header("User-Agent", Http.USER_AGENT)
    if (body != null) {
        builder.method(
            method,
            MiniJson.stringify(body).toRequestBody(GITHUB_JSON_MEDIA),
        )
    } else {
        builder.method(method, null)
    }
    val call = http.newCall(builder.build())
    // Stop/disconnect must stop the wire call too, not just the
    // wait (M9). Pass-5 (google-audit pattern): the old
    // invokeOnCompletion handler (onCancelling=false by default)
    // fired only when the job COMPLETED, after the finally-dispose
    // removed it — cancellation never cancelled the wire call.
    // withCallCancellation's watcher child cancels it for real.
    withCallCancellation({ call.cancel() }) {
    try {
        call.execute().use { response ->
            val text = readBodyCapped(response)
            val headers = response.headers.names()
                .associate { name -> name.lowercase() to (response.header(name) ?: "") }
            if (!response.isSuccessful) {
                val detail = gitHubErrorDetail(text)
                val retryAfter = parseRetryAfterSec(
                    response.header("Retry-After"),
                    System.currentTimeMillis(),
                )
                    ?: if (
                        (response.code == 403 || response.code == 429) &&
                        detail?.contains(
                            "secondary rate limit",
                            ignoreCase = true,
                        ) == true
                    ) {
                        // Secondary rate limit without timing headers:
                        // tell the caller to back off instead of hammering.
                        // Only GitHub's actual secondary-limit wording
                        // counts — an ordinary 403 whose detail merely
                        // mentions "rate limit" (incl. echoed validation
                        // text) is a permission error (pass-3 M2).
                        60L
                    } else {
                        null
                    }
                throw GitHubException(
                    statusCode = response.code,
                    message = detail
                        ?: "GitHub request failed (HTTP ${response.code})",
                    rateLimitResetEpochSec =
                        response.header("X-RateLimit-Reset")?.toLongOrNull(),
                    retryAfterSec = retryAfter,
                    rateLimitRemaining =
                        response.header("X-RateLimit-Remaining")?.toIntOrNull(),
                )
            }
            val parsed = if (text.isBlank()) {
                null
            } else {
                try {
                    MiniJson.parse(text)
                } catch (e: IllegalArgumentException) {
                    throw GitHubException(
                        0,
                        "Malformed GitHub response (HTTP ${response.code})",
                    )
                }
            }
            GitHubHttpResult(parsed, headers)
        }
    } catch (e: IOException) {
        if (e is GitHubException) throw e
        // A cancelled call surfaces as IOException("Canceled"); report
        // real cancellation as cancellation, not as a network error.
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
}


/**
 * Binary GET (repo zipball) with a hard byte cap. GitHub answers
 * the zipball endpoint with a redirect to codeload.github.com;
 * OkHttp follows it and strips the Authorization header when the
 * host changes, so the credential only ever reaches api.github.com.
 * Errors map like [gitHubApiRequest] (detail redacted/capped).
 */
internal suspend fun gitHubApiDownloadBytes(
    http: OkHttpClient,
    baseUrl: String,
    credential: String,
    path: String,
    maxBytes: Int,
): ByteArray = withContext(Dispatchers.IO) {
    if (!isValidGitHubHeaderToken(credential)) {
        throw GitHubException(
            401,
            "Stored GitHub credential is malformed. Tell the user " +
                "to reconnect GitHub from the menu \u2192 Connectors.",
        )
    }
    val request = Request.Builder()
        .url(baseUrl + path)
        .header("Authorization", "Bearer $credential")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")
        .header("User-Agent", Http.USER_AGENT)
        .get()
        .build()
    val call = http.newCall(request)
    withCallCancellation({ call.cancel() }) {
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val detail = gitHubErrorDetail(readBodyCapped(response))
                    throw GitHubException(
                        statusCode = response.code,
                        message = detail
                            ?: "GitHub request failed (HTTP ${response.code})",
                        rateLimitResetEpochSec =
                            response.header("X-RateLimit-Reset")
                                ?.toLongOrNull(),
                        retryAfterSec = parseRetryAfterSec(
                            response.header("Retry-After"),
                            System.currentTimeMillis(),
                        ),
                        rateLimitRemaining =
                            response.header("X-RateLimit-Remaining")
                                ?.toIntOrNull(),
                    )
                }
                val stream = response.body?.byteStream()
                    ?: throw GitHubException(0, "Empty GitHub download")
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                stream.use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            throw GitHubException(
                                0,
                                "Download too large (over " +
                                    "${maxBytes / (1024 * 1024)} MB); " +
                                    "import a smaller repo or a " +
                                    "subfolder via github_read_file.",
                            )
                        }
                        out.write(buffer, 0, read)
                    }
                }
                out.toByteArray()
            }
        } catch (e: IOException) {
            if (e is GitHubException) throw e
            if (!currentCoroutineContext().job.isActive) {
                throw CancellationException("GitHub request cancelled")
            }
            throw GitHubException(
                0,
                "Network error talking to GitHub: " +
                    redactSecrets(e.message ?: e.javaClass.simpleName)
                        .take(200),
            )
        }
    }
}

/** Read a response body with a hard byte cap (L4). */
internal fun readBodyCapped(response: okhttp3.Response): String {
    val stream = response.body?.byteStream() ?: return ""
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    stream.use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_GITHUB_RESPONSE_BYTES) {
                throw GitHubException(
                    0,
                    "GitHub response too large (over " +
                        "${MAX_GITHUB_RESPONSE_BYTES / (1024 * 1024)} MB)",
                )
            }
            out.write(buffer, 0, read)
        }
    }
    return out.toString(Charsets.UTF_8.name())
}

// --- typed accessors over MiniJson values -----------------------------------

internal fun Any?.asObject(): Map<String, Any?> =
    asObjectOrNull() ?: throw GitHubException(0, "Unexpected GitHub response (expected object)")

@Suppress("UNCHECKED_CAST")
internal fun Any?.asObjectOrNull(): Map<String, Any?>? = this as? Map<String, Any?>

@Suppress("UNCHECKED_CAST")
internal fun Any?.asArray(): List<Any?> = this as? List<Any?> ?: emptyList()

internal fun Map<String, Any?>.str(key: String): String? = this[key] as? String
internal fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Number)?.toLong()
internal fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean
internal fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key].asObjectOrNull()

/**
 * Minimal JSON parser/writer (objects, arrays, strings, numbers, booleans,
 * null). Pure Kotlin so it runs in JVM unit tests, unlike org.json.
 * Nesting is capped at MAX_DEPTH in both directions (a cyclic map/list
 * on write would otherwise recurse to StackOverflowError).
 */
internal object MiniJson {

    fun parse(text: String): Any? {
        // Breadth cap to match the depth cap: a multi-MB body must fail
        // as a parse error, not OOM a 4 GB phone (L4).
        require(text.length <= MAX_INPUT_CHARS) { "JSON input too large" }
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        require(parser.atEnd()) { "Trailing characters in JSON" }
        return value
    }

    fun stringify(value: Any?): String = buildString { write(value) }

    private fun StringBuilder.write(value: Any?, depth: Int = 0) {
        require(depth <= MAX_DEPTH) { "JSON nested too deeply" }
        when (value) {
            null -> append("null")
            is String -> writeString(value)
            is Boolean -> append(value.toString())
            is Number -> {
                // NaN/Infinity have no JSON representation; emitting them
                // would produce a body GitHub rejects with an opaque 400.
                require(value !is Double || value.isFinite()) { "Non-finite number in JSON" }
                require(value !is Float || value.isFinite()) { "Non-finite number in JSON" }
                append(value.toString())
            }
            is Map<*, *> -> {
                append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) append(',')
                    first = false
                    writeString(k.toString())
                    append(':')
                    write(v, depth + 1)
                }
                append('}')
            }
            is Iterable<*> -> {
                append('[')
                var first = true
                for (item in value) {
                    if (!first) append(',')
                    first = false
                    write(item, depth + 1)
                }
                append(']')
            }
            else -> writeString(value.toString())
        }
    }

    private fun StringBuilder.writeString(s: String) {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    private const val MAX_DEPTH = 256
    private const val MAX_INPUT_CHARS = 4_000_000

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\r\n") pos++
        }

        private var depth = 0

        fun parseValue(): Any? {
            skipWhitespace()
            if (atEnd()) throw IllegalArgumentException("Unexpected end of JSON")
            // Bound recursion: a deeply nested body must fail as a parse
            // error, not crash the process with StackOverflowError.
            if (++depth > MAX_DEPTH) throw IllegalArgumentException("JSON nested too deeply")
            try {
                return when (text[pos]) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    't' -> literal("true", true)
                    'f' -> literal("false", false)
                    'n' -> literal("null", null)
                    else -> parseNumber()
                }
            } finally {
                depth--
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            require(text.startsWith(word, pos)) { "Invalid JSON literal at $pos" }
            pos += word.length
            return value
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == '}') { pos++; return map }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                require(!atEnd() && text[pos] == ':') { "Expected ':' in JSON object" }
                pos++
                map[key] = parseValue()
                skipWhitespace()
                if (atEnd()) throw IllegalArgumentException("Unterminated JSON object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> throw IllegalArgumentException("Expected ',' or '}' in JSON object")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // [
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') { pos++; return list }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (atEnd()) throw IllegalArgumentException("Unterminated JSON array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> throw IllegalArgumentException("Expected ',' or ']' in JSON array")
                }
            }
        }

        private fun parseString(): String {
            require(!atEnd() && text[pos] == '"') { "Expected JSON string" }
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) break
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= text.length) { "Bad \\u escape" }
                                sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Bad JSON escape: \\$esc")
                        }
                    }
                    else -> {
                        // Raw control characters are invalid JSON;
                        // accepting them let a malformed body parse
                        // into strings no other parser would produce.
                        if (c < ' ') {
                            throw IllegalArgumentException(
                                "Control character in JSON string",
                            )
                        }
                        sb.append(c)
                    }
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (!atEnd() && text[pos] == '-') pos++
            // Strict JSON number grammar: int part is 0 or
            // [1-9][0-9]* (no leading zeros, no bare '+'), frac
            // needs digits after '.', exp needs digits after e/E.
            // The old scan accepted +1, 01, 1., 1e, --1 shapes that
            // toDoubleOrNull then blessed as numbers.
            if (atEnd() || !text[pos].isDigit()) {
                throw IllegalArgumentException("Invalid JSON number at $start")
            }
            if (text[pos] == '0') {
                pos++
            } else {
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            var isDouble = false
            if (!atEnd() && text[pos] == '.') {
                isDouble = true
                pos++
                if (atEnd() || !text[pos].isDigit()) {
                    throw IllegalArgumentException("Invalid JSON number at $start")
                }
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                isDouble = true
                pos++
                if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                if (atEnd() || !text[pos].isDigit()) {
                    throw IllegalArgumentException("Invalid JSON number at $start")
                }
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            return if (isDouble) {
                raw.toDoubleOrNull()
                    ?: throw IllegalArgumentException("Invalid JSON number: $raw")
            } else {
                raw.toLongOrNull() ?: raw.toDoubleOrNull()
                    ?: throw IllegalArgumentException("Invalid JSON number: $raw")
            }
        }
    }
}
