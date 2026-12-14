package com.farid.websitebuilder

import com.farid.websitebuilder.connectors.GitHubOAuth
import com.farid.websitebuilder.connectors.isGitHubAppClientId
import com.farid.websitebuilder.connectors.isValidGitHubClientId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Nexus Agent 6682 GitHub App one-click connect (Connectors menu). */
class GitHubAppConnectTest {
    @Test
    fun installUrlIsNexusAgent6682() {
        assertEquals(
            "https://github.com/apps/nexus-agent-6682/installations/new",
            GitHubOAuth.INSTALL_URL,
        )
    }

    @Test
    fun defaultClientIdIsValidGitHubAppShape() {
        assertTrue(isValidGitHubClientId(GitHubOAuth.DEFAULT_CLIENT_ID))
        assertTrue(isGitHubAppClientId(GitHubOAuth.DEFAULT_CLIENT_ID))
    }

    @Test
    fun oauthAppClientIdsAreNotGitHubApp() {
        assertFalse(isGitHubAppClientId("Ov23li0123456789abcd"))
        assertFalse(isGitHubAppClientId("0123456789abcdef0123"))
    }
}
