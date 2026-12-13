package com.farid.websitebuilder.connectors

import android.content.Context
import com.farid.websitebuilder.chat.GitHubToolHandler
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.JsonValue

/**
 * Agent-facing GitHub tools: the [ToolDefs.GITHUB_TOOLS] schemas executed
 * against [GitHubWork] / [GitHubClient] with whichever credential the
 * one-click device flow or the PAT fallback stored (encrypted, via
 * [ConnectorStore]).
 *
 * Fencing (see GitHubFence.kt): secret files are never read/written,
 * token-shaped material is refused on writes and redacted on reads,
 * repo/issue text is returned inside an untrusted-content fence, new
 * repos are always private, PRs are always drafts, and there is no
 * delete/merge/release/workflow-dispatch tool at all. The token itself
 * is read by the clients at call time and never appears in results,
 * errors or logs.
 *
 * [isAvailable] gates advertising: the engine only offers github_* tools
 * while GitHub is connected and unexpired, and [execute] re-checks at
 * call time so a disconnect mid-turn cannot be raced.
 */
class GitHubToolExecutor(
    private val store: ConnectorStore,
    private val work: GitHubWork = GitHubWork(store),
    private val client: GitHubClient = GitHubClient(store),
) : GitHubToolHandler {

    constructor(context: Context) : this(ConnectorStore(context))

    override val isAvailable: Boolean
        get() = runCatching {
            val status = store.status(Connectors.GITHUB.id)
            status.connected && !status.expired
        }.getOrDefault(false)

    override suspend fun execute(toolName: String, args: JsonValue.Obj): String {
        if (!isAvailable) {
            throw IllegalStateException(
                "GitHub is not connected. Tell the user to connect it from " +
                    "the menu → Connectors → GitHub (one-click sign-in). " +
                    "Never ask the user for a token in chat.",
            )
        }
        val result = try {
            dispatch(toolName, args)
        } catch (e: GitHubException) {
            // Message is GitHub's own detail; it never carries the token.
            throw IllegalStateException(
                "GitHub error (HTTP ${e.statusCode}): ${e.message}" +
                    (e.retryAfterSec?.let { " Retry after ${it}s." } ?: ""),
            )
        }
        return redactSecrets(result)
    }

    private suspend fun dispatch(toolName: String, args: JsonValue.Obj): String =
        when (toolName) {
            ToolDefs.GITHUB_LIST_REPOS -> {
                val repos = work.listRepos(
                    page = args.optInt("page", 1),
                    perPage = args.optInt("per_page", 50),
                )
                if (repos.isEmpty()) {
                    "No repositories accessible to the connected GitHub account."
                } else {
                    repos.joinToString("\n") { repo ->
                        buildString {
                            append(repo.fullName)
                            append(if (repo.private) " (private)" else " (public)")
                            append(" default=").append(repo.defaultBranch)
                            repo.description?.takeIf { it.isNotBlank() }
                                ?.let { append(" — ").append(it.take(120)) }
                            repo.htmlUrl?.let { append(" ").append(it) }
                        }
                    }
                }
            }

            ToolDefs.GITHUB_CREATE_REPO -> {
                val repo = work.createRepo(
                    name = args.requireString("name"),
                    description = args.optStringOrNull("description"),
                    // Fence: agent-created repos are always private.
                    private = true,
                    autoInit = true,
                )
                "Created private repo ${repo.fullName} " +
                    "(default branch ${repo.defaultBranch})" +
                    (repo.htmlUrl?.let { " $it" } ?: "") +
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
                if (text == null) {
                    "File ${file.path} (${file.sizeBytes} bytes) is " +
                        "binary or too large to return as text." +
                        (file.htmlUrl?.let { " View: $it" } ?: "")
                } else {
                    "# $owner/$repo/${file.path} (${file.sizeBytes} bytes)\n" +
                        fenceUntrusted("$owner/$repo/${file.path}", text)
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
                requireNotSecretPath(path)
                requireNoSecretMaterial(content, "the file content")
                requireNoSecretMaterial(
                    args.requireString("message"), "the commit message",
                )
                val written = work.writeFile(
                    owner = owner,
                    repo = repo,
                    path = path,
                    contentText = content,
                    message = args.requireString("message"),
                    branch = args.optStringOrNull("branch"),
                )
                "Wrote ${written.path} in $owner/$repo" +
                    (args.optStringOrNull("branch")?.let { " on branch $it" } ?: "") +
                    (written.commitSha?.let { " (commit ${it.take(12)})" } ?: "") +
                    (written.htmlUrl?.let { " $it" } ?: "")
            }

            ToolDefs.GITHUB_CREATE_BRANCH -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val newBranch = args.requireString("new_branch")
                val fromBranch = args.optStringOrNull("from_branch")
                    ?: work.getRepo(owner, repo).defaultBranch
                val sha = client.createBranch(owner, repo, newBranch, fromBranch)
                "Branch $newBranch in $owner/$repo is at ${sha.take(12)} " +
                    "(from $fromBranch)."
            }

            ToolDefs.GITHUB_PUSH_FILES -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val branch = args.requireString("branch")
                val message = args.requireString("message")
                requireNoSecretMaterial(message, "the commit message")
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
                    requireNoSecretMaterial(content, "the content of $path")
                    GitHubFilePush(path = path, content = content)
                }
                val totalChars = files.sumOf { it.content.length }
                require(totalChars <= MAX_PUSH_CHARS) {
                    "Pushed content is too large for one tool call " +
                        "($totalChars chars, max $MAX_PUSH_CHARS). Split the push."
                }
                val sha = client.pushFiles(owner, repo, branch, files, message)
                "Pushed ${files.size} file(s) to $owner/$repo@$branch " +
                    "as commit ${sha.take(12)}: " +
                    files.joinToString(", ") { it.path }
            }

            ToolDefs.GITHUB_LIST_ISSUES -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val issues = work.listIssues(
                    owner = owner,
                    repo = repo,
                    state = args.optString("state", "open").ifBlank { "open" },
                    perPage = args.optInt("per_page", 30),
                )
                if (issues.isEmpty()) {
                    "No issues in $owner/$repo for that state."
                } else {
                    fenceUntrusted(
                        "issues in $owner/$repo",
                        issues.joinToString("\n") { issue ->
                            buildString {
                                append("#").append(issue.number).append(' ')
                                append(issue.title.take(200))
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
                    )
                }
            }

            ToolDefs.GITHUB_CREATE_ISSUE -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val title = args.requireString("title")
                val body = args.optStringOrNull("body")
                requireNoSecretMaterial(title, "the issue title")
                body?.let { requireNoSecretMaterial(it, "the issue body") }
                val labels = (args["labels"]?.asArray()?.items ?: emptyList())
                    .mapNotNull { it.asStringOrNull()?.takeIf { s -> s.isNotBlank() } }
                val issue = work.createIssue(owner, repo, title, body, labels)
                "Created issue #${issue.number} in $owner/$repo: ${issue.title}" +
                    (issue.htmlUrl?.let { " $it" } ?: "")
            }

            ToolDefs.GITHUB_COMMENT_ISSUE -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val number = args.optInt("issue_number", 0)
                require(number > 0) { "issue_number must be positive." }
                val body = args.requireString("body")
                requireNoSecretMaterial(body, "the comment body")
                val comment = work.commentOnIssue(owner, repo, number, body)
                "Commented on $owner/$repo#$number" +
                    (comment.htmlUrl?.let { " $it" } ?: "")
            }

            ToolDefs.GITHUB_LIST_PULL_REQUESTS -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val prs = work.listPullRequests(
                    owner = owner,
                    repo = repo,
                    state = args.optString("state", "open").ifBlank { "open" },
                    perPage = args.optInt("per_page", 30),
                )
                if (prs.isEmpty()) {
                    "No pull requests in $owner/$repo for that state."
                } else {
                    fenceUntrusted(
                        "pull requests in $owner/$repo",
                        prs.joinToString("\n") { pr ->
                            buildString {
                                append("#").append(pr.number).append(' ')
                                append(pr.title.take(200))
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
                    )
                }
            }

            ToolDefs.GITHUB_CREATE_DRAFT_PR -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val title = args.requireString("title")
                val body = args.optString("body", "")
                requireNoSecretMaterial(title, "the PR title")
                requireNoSecretMaterial(body, "the PR body")
                val base = args.optStringOrNull("base")
                    ?: work.getRepo(owner, repo).defaultBranch
                val pr = work.createDraftPullRequest(
                    owner = owner,
                    repo = repo,
                    title = title,
                    head = args.requireString("head"),
                    base = base,
                    body = body,
                )
                "Opened DRAFT pull request #${pr.number} in $owner/$repo " +
                    "(${args.requireString("head")} → $base): ${pr.title}" +
                    (pr.htmlUrl?.let { " $it" } ?: "") +
                    ". The user reviews and merges it; the agent never merges."
            }

            ToolDefs.GITHUB_ACTIONS_RUNS -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val runs = work.listActionsRuns(
                    owner = owner,
                    repo = repo,
                    branch = args.optStringOrNull("branch"),
                    status = args.optStringOrNull("status"),
                    perPage = args.optInt("per_page", 20),
                )
                if (runs.isEmpty()) {
                    "No GitHub Actions runs found in $owner/$repo."
                } else {
                    runs.joinToString("\n") { run ->
                        buildString {
                            append("#").append(run.runNumber).append(' ')
                            append(run.displayTitle ?: run.name ?: "workflow")
                            append(" [").append(run.status ?: "?")
                            run.conclusion?.let { append('/').append(it) }
                            append(']')
                            run.branch?.let { append(" branch=").append(it) }
                            run.event?.let { append(" event=").append(it) }
                            run.createdAt?.let { append(" at ").append(it) }
                            run.htmlUrl?.let { append(' ').append(it) }
                        }
                    }
                }
            }

            ToolDefs.GITHUB_LIST_RELEASES -> {
                val owner = args.requireString("owner")
                val repo = args.requireString("repo")
                val releases = work.listReleases(
                    owner, repo, perPage = args.optInt("per_page", 10),
                )
                if (releases.isEmpty()) {
                    "No releases in $owner/$repo."
                } else {
                    releases.joinToString("\n") { release ->
                        buildString {
                            append(release.tagName)
                            release.name?.takeIf { it.isNotBlank() }
                                ?.let { append(" — ").append(it.take(120)) }
                            if (release.draft) append(" [draft]")
                            if (release.prerelease) append(" [prerelease]")
                            release.publishedAt?.let { append(" published ").append(it) }
                            for (asset in release.assets) {
                                append("\n  asset ").append(asset.name)
                                    .append(" (").append(asset.sizeBytes).append(" bytes)")
                                asset.downloadUrl?.let { append(' ').append(it) }
                            }
                            release.htmlUrl?.let { append("\n  ").append(it) }
                        }
                    }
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
    }
}
