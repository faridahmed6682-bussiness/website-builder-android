package com.farid.websitebuilder.connectors

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
) : IOException(message) {
    /**
     * Only 401 means the credential itself is bad. A 403 is usually a
     * permission/scope, SSO or rate-limit problem — treating it as an auth
     * failure would make callers discard a still-valid token.
     */
    val isAuthError: Boolean get() = statusCode == 401

    /** 429, or a 403 that actually carries rate-limit timing headers. */
    val isRateLimited: Boolean
        get() = statusCode == 429 ||
            (statusCode == 403 && (rateLimitResetEpochSec != null || retryAfterSec != null))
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
            (parsed.host == "api.github.com" || Http.isLoopbackHost(parsed.host)) &&
            parsed.username.isEmpty() && parsed.password.isEmpty() &&
            parsed.query == null && parsed.fragment == null,
    ) { "GitHub base URL must be https://api.github.com" }
    return baseUrl.trim().trimEnd('/')
}

/** GitHub error body -> human detail, incl. the errors[] validation list. */
internal fun gitHubErrorDetail(text: String): String? {
    val json = runCatching { MiniJson.parse(text).asObjectOrNull() }.getOrNull()
        ?: return null
    val message = json.str("message")
    val detail = json["errors"].asArray().firstNotNullOfOrNull { item ->
        val obj = item.asObjectOrNull()
        obj?.str("message") ?: obj?.str("code") ?: (item as? String)
    }
    return when {
        message != null && detail != null && detail !in message -> "$message ($detail)"
        else -> message ?: detail
    }
}

class GitHubClient(
    private val tokenProvider: () -> String?,
    private val http: OkHttpClient = defaultHttp(),
    baseUrl: String = "https://api.github.com",
) {
    // The token must only ever go to api.github.com over https (loopback
    // http is allowed for a local test double). Audit A5.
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
        val json = request("GET", "/user").asObject()
        return GitHubUser(
            login = json.str("login") ?: throw GitHubException(0, "GitHub user response missing login"),
            id = json.long("id") ?: 0L,
            name = json.str("name"),
            avatarUrl = json.str("avatar_url"),
            htmlUrl = json.str("html_url"),
        )
    }

    /** GET /user/repos — repos the token owner can access, newest first. */
    suspend fun listRepos(page: Int = 1, perPage: Int = 50): List<GitHubRepo> {
        val arr = request(
            "GET",
            "/user/repos?sort=updated&per_page=${perPage.coerceIn(1, 100)}&page=${page.coerceAtLeast(1)}",
        ).asArray()
        return arr.mapNotNull { item ->
            val repo = item.asObjectOrNull() ?: return@mapNotNull null
            val fullName = repo.str("full_name") ?: return@mapNotNull null
            GitHubRepo(
                fullName = fullName,
                owner = repo.obj("owner")?.str("login") ?: fullName.substringBefore('/'),
                name = repo.str("name") ?: fullName.substringAfter('/'),
                private = repo.bool("private") ?: false,
                defaultBranch = repo.str("default_branch") ?: "main",
                htmlUrl = repo.str("html_url"),
                description = repo.str("description"),
                updatedAt = repo.str("updated_at"),
            )
        }
    }

    /** HEAD sha of [branch], or null if the branch does not exist. */
    suspend fun branchSha(owner: String, repo: String, branch: String): String? = try {
        request("GET", "${repoPath(owner, repo)}/git/ref/heads/${branch.urlPath()}")
            .asObject().obj("object")?.str("sha")
    } catch (e: GitHubException) {
        if (e.statusCode == 404) null else throw e
    }

    /**
     * Create [newBranch] from [fromBranch] (default: the repo default branch
     * is NOT assumed — pass it explicitly, e.g. from [GitHubRepo.defaultBranch]).
     * Returns the new branch head sha. If the branch already exists, returns
     * its current sha instead of failing.
     */
    suspend fun createBranch(
        owner: String,
        repo: String,
        newBranch: String,
        fromBranch: String,
    ): String {
        branchSha(owner, repo, newBranch)?.let { return it }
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
                return branchSha(owner, repo, newBranch) ?: throw e
            }
            throw e
        }
        return json.obj("object")?.str("sha") ?: fromSha
    }

    /**
     * Push [files] to [branch] as ONE commit via the Git Trees API
     * (blobs → tree → commit → fast-forward ref). The branch must already
     * exist (see [createBranch]). Returns the new commit sha.
     */
    suspend fun pushFiles(
        owner: String,
        repo: String,
        branch: String,
        files: List<GitHubFilePush>,
        message: String,
    ): String {
        require(files.isNotEmpty()) { "No files to push" }
        // Validate + normalize every path BEFORE creating any blob, so a
        // bad path late in the list cannot leave a half-prepared push.
        val normalizedPaths = files.map { normalizeTreePath(it.path) }
        require(normalizedPaths.distinct().size == normalizedPaths.size) {
            "Duplicate file paths in one push"
        }
        val headSha = branchSha(owner, repo, branch)
            ?: throw GitHubException(404, "Branch '$branch' not found in $owner/$repo")
        val headCommit = request("GET", "${repoPath(owner, repo)}/git/commits/${headSha.requireSha()}").asObject()
        val baseTreeSha = headCommit.obj("tree")?.str("sha")
            ?: throw GitHubException(0, "Could not read base tree of $owner/$repo@$branch")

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
                "mode" to "100644",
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

    /** Open a DRAFT pull request [head] → [base]. */
    suspend fun createDraftPullRequest(
        owner: String,
        repo: String,
        title: String,
        head: String,
        base: String,
        body: String = "",
    ): GitHubPullRequest {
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
        return GitHubPullRequest(
            number = (json.long("number") ?: 0L).toInt(),
            title = json.str("title") ?: title,
            htmlUrl = json.str("html_url"),
            draft = json.bool("draft") ?: true,
            state = json.str("state") ?: "open",
        )
    }

    // --- transport -------------------------------------------------------

    private suspend fun request(method: String, path: String, body: Any? = null): Any? {
        val token = tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw GitHubException(401, "GitHub is not connected (no token stored)")
        return withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(baseUrl + path)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "WebsiteBuilder-Android")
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
                        rateLimitResetEpochSec = response.header("X-RateLimit-Reset")?.toLongOrNull(),
                        retryAfterSec = response.header("Retry-After")?.toLongOrNull(),
                    )
                }
                if (text.isBlank()) null else MiniJson.parse(text)
            }
        }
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
        val normalized = path.trim().replace('\\', '/')
        val segments = normalized.split('/')
        require(
            normalized.isNotEmpty() && !normalized.startsWith("/") &&
                segments.none { it.isEmpty() || it == "." || it == ".." || it == ".git" },
        ) { "Unsafe repo file path: $path" }
        return normalized
    }

    companion object {
        private val OWNER_OR_REPO = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]*[A-Za-z0-9])?")
        private val REPO = Regex("\\.?[A-Za-z0-9](?:[A-Za-z0-9_.-]*[A-Za-z0-9_-])?")
        private val SHA = Regex("[0-9a-fA-F]{7,64}")
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** Shared guarded client (cleartext/downgrade/redirect rules). */
        fun defaultHttp(): OkHttpClient = Http.standard
    }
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
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (!atEnd() && text[pos] == '-') pos++
            while (!atEnd() && (text[pos].isDigit() || text[pos] in ".eE+-")) pos++
            val raw = text.substring(start, pos)
            return raw.toLongOrNull() ?: raw.toDoubleOrNull()
                ?: throw IllegalArgumentException("Invalid JSON number: $raw")
        }
    }
}
