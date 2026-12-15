package com.farid.websitebuilder

import com.farid.websitebuilder.ui.DeployHttpResponse
import com.farid.websitebuilder.ui.DeployHttpTransport
import com.farid.websitebuilder.ui.DeployResult
import com.farid.websitebuilder.ui.GitHubFileChangeKind
import com.farid.websitebuilder.ui.ProjectDeployer
import com.farid.websitebuilder.ui.computeGitHubSyncDiff
import com.farid.websitebuilder.ui.gitHubSyncTargetKey
import com.farid.websitebuilder.ui.sanitizeGitHubRepoSlug
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GitHubSyncDialogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `computeGitHubSyncDiff classifies added modified deleted and skips unchanged`() {
        val current = mapOf(
            "index.html" to ("sha-new-index" to 120L),
            "styles.css" to ("sha-same-css" to 64L),
            "app.js" to ("sha-added-js" to 256L),
        )
        val baseline = mapOf(
            "index.html" to "sha-old-index",
            "styles.css" to "sha-same-css",
            "legacy.txt" to "sha-deleted-txt",
        )

        val diff = computeGitHubSyncDiff(current, baseline)

        assertEquals(3, diff.changes.size)
        assertEquals("app.js", diff.changes[0].path)
        assertEquals(GitHubFileChangeKind.ADDED, diff.changes[0].kind)
        assertEquals("index.html", diff.changes[1].path)
        assertEquals(GitHubFileChangeKind.MODIFIED, diff.changes[1].kind)
        assertEquals("legacy.txt", diff.changes[2].path)
        assertEquals(GitHubFileChangeKind.DELETED, diff.changes[2].kind)
        assertEquals("sha-same-css", diff.currentBlobShas["styles.css"])
        assertFalse("styles.css" in diff.changes.map { it.path })
    }

    @Test
    fun `sanitizeGitHubRepoSlug normalizes punctuation and falls back cleanly`() {
        assertEquals("my-portfolio-site", sanitizeGitHubRepoSlug("My Portfolio Site!"))
        assertEquals("my-website", sanitizeGitHubRepoSlug("ওয়েবসাইট বাংলা"))
        assertEquals("shop-2026", sanitizeGitHubRepoSlug("  shop_2026  ".replace('_', '-')))
    }

    @Test
    fun `gitHubSyncTargetKey distinguishes owner repo branch and subdir`() {
        assertEquals(
            "alice/site@main|",
            gitHubSyncTargetKey("alice", "site", "main", null),
        )
        assertEquals(
            "alice/site@gh-pages|dist",
            gitHubSyncTargetKey("alice", "site", "gh-pages", "dist"),
        )
    }

    @Test
    fun `deployToGitHubPages with enablePages false pushes branch without touching pages endpoint`() {
        val root = File(tmp.root, "proj").apply { mkdirs() }
        File(root, "index.html").writeText("<h1>Hello GitHub Sync</h1>")

        val calledPaths = mutableListOf<String>()
        val transport = object : DeployHttpTransport {
            override fun execute(
                method: String,
                url: String,
                headers: Map<String, String>,
                bodyJson: String?,
            ): DeployHttpResponse {
                calledPaths += "$method $url"
                return when {
                    method == "GET" && url.endsWith("/repos/alice/my-site") ->
                        DeployHttpResponse(200, """{"default_branch":"main","private":false}""")
                    method == "GET" && url.endsWith("/git/ref/heads/main") ->
                        DeployHttpResponse(200, """{"object":{"sha":"1111111111111111111111111111111111111111"}}""")
                    method == "POST" && url.endsWith("/git/blobs") ->
                        DeployHttpResponse(201, """{"sha":"2222222222222222222222222222222222222222"}""")
                    method == "POST" && url.endsWith("/git/trees") ->
                        DeployHttpResponse(201, """{"sha":"3333333333333333333333333333333333333333"}""")
                    method == "POST" && url.endsWith("/git/commits") ->
                        DeployHttpResponse(201, """{"sha":"4444444444444444444444444444444444444444"}""")
                    method == "PATCH" && url.endsWith("/git/refs/heads/main") ->
                        DeployHttpResponse(200, """{"ref":"refs/heads/main"}""")
                    else -> DeployHttpResponse(404, """{"message":"unexpected $method $url"}""")
                }
            }
        }

        val deployer = ProjectDeployer(
            projectRoot = root,
            tokenProvider = { "ghu_" + "a1b2c3d4".repeat(5) },
            transport = transport,
        )
        val result = deployer.deployToGitHubPages(
            owner = "alice",
            repo = "my-site",
            branch = "main",
            confirmReplaceDefaultBranch = true,
            commitMessage = "Sync from Website Builder",
            enablePages = false,
        )

        assertTrue(result is DeployResult.GitHubSynced)
        val synced = result as DeployResult.GitHubSynced
        assertEquals("https://github.com/alice/my-site/tree/main", synced.repoUrl)
        assertEquals(1, synced.fileCount)
        assertFalse(calledPaths.any { it.contains("/pages") })
    }
}
