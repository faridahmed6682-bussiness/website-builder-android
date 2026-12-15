package com.farid.websitebuilder

import com.farid.websitebuilder.connectors.ConnectorStatus
import com.farid.websitebuilder.connectors.GitHubAppInstallation
import com.farid.websitebuilder.connectors.GitHubClient
import com.farid.websitebuilder.connectors.GitHubException
import com.farid.websitebuilder.connectors.GitHubInstallationState
import com.farid.websitebuilder.connectors.GitHubOAuth
import com.farid.websitebuilder.connectors.gitHubAppVerifyError
import com.farid.websitebuilder.connectors.gitHubConnectedToast
import com.farid.websitebuilder.connectors.gitHubDeviceInstallButtonVisible
import com.farid.websitebuilder.connectors.gitHubInstallationState
import com.farid.websitebuilder.connectors.isGitHubAppClientId
import com.farid.websitebuilder.connectors.isGitHubAppCredential
import com.farid.websitebuilder.connectors.isValidGitHubClientId
import com.farid.websitebuilder.connectors.parseGitHubInstallationsPage
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

    // --- installation verification (/user/installations) ---

    private fun fakeHttp(
        urls: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        handler: (Request) -> Triple<Int, String, Map<String, String>>,
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            urls.add(request.url.toString())
            val (code, body, headers) = handler(request)
            val builder = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(body.toResponseBody("application/json".toMediaType()))
            for ((name, value) in headers) builder.header(name, value)
            builder.build()
        }
        .build()

    private fun installationState(
        http: OkHttpClient,
    ): GitHubInstallationState = runBlocking {
        GitHubClient(tokenProvider = { "ghu_faketoken" }, http = http)
            .appInstallationState()
    }

    @Test
    fun noInstallationIsNotInstalled() {
        val urls = CopyOnWriteArrayList<String>()
        val http = fakeHttp(urls) {
            Triple(200, """{"total_count":0,"installations":[]}""", emptyMap())
        }
        assertEquals(
            GitHubInstallationState.NOT_INSTALLED,
            installationState(http),
        )
        assertEquals(1, urls.size)
        assertTrue(urls[0].contains("/user/installations"))
    }

    @Test
    fun usableInstallationIsInstalled() {
        val http = fakeHttp {
            Triple(
                200,
                """{"total_count":1,"installations":[{"id":7,""" +
                    """"app_id":5883196,"app_slug":"nexus-agent-6682",""" +
                    """"account":{"login":"farid"},"suspended_at":null}]}""",
                emptyMap(),
            )
        }
        assertEquals(
            GitHubInstallationState.INSTALLED,
            installationState(http),
        )
    }

    @Test
    fun suspendedOnlyInstallationIsNotInstalled() {
        val http = fakeHttp {
            Triple(
                200,
                """{"total_count":1,"installations":[{"id":7,""" +
                    """"app_slug":"nexus-agent-6682",""" +
                    """"suspended_at":"2026-12-15T00:00:00Z"}]}""",
                emptyMap(),
            )
        }
        assertEquals(
            GitHubInstallationState.NOT_INSTALLED,
            installationState(http),
        )
    }

    @Test
    fun installationOnLaterPageIsFound() {
        val urls = CopyOnWriteArrayList<String>()
        val http = fakeHttp(urls) { request ->
            if (request.url.queryParameter("page") == "2") {
                Triple(
                    200,
                    """{"total_count":2,"installations":[{"id":8,""" +
                        """"app_slug":"nexus-agent-6682"}]}""",
                    emptyMap(),
                )
            } else {
                Triple(
                    200,
                    """{"total_count":2,"installations":[{"id":7,""" +
                        """"suspended_at":"2026-12-15T00:00:00Z"}]}""",
                    mapOf(
                        "Link" to "<https://api.github.com/user/" +
                            "installations?page=2>; rel=\"next\"",
                    ),
                )
            }
        }
        assertEquals(
            GitHubInstallationState.INSTALLED,
            installationState(http),
        )
        assertEquals(2, urls.size)
    }

    @Test
    fun malformedInstallationsBodyIsUnknownNotAbsent() {
        val http = fakeHttp {
            Triple(200, """{"total_count":1}""", emptyMap())
        }
        assertEquals(
            GitHubInstallationState.UNKNOWN,
            installationState(http),
        )
        // total_count claims installations the list does not show.
        val http2 = fakeHttp {
            Triple(200, """{"total_count":3,"installations":[]}""", emptyMap())
        }
        assertEquals(
            GitHubInstallationState.UNKNOWN,
            installationState(http2),
        )
    }

    @Test
    fun malformedEntriesNeverCountAsInstalled() {
        // A usable installation needs a positive integer id and a
        // null-or-string suspended_at. Every other shape is
        // malformed: UNKNOWN, never INSTALLED (fail-open) and
        // never NOT_INSTALLED either.
        val bodies = listOf(
            """{"total_count":1,"installations":[{}]}""",
            """{"total_count":1,"installations":[{"id":0,""" +
                """"suspended_at":null}]}""",
            """{"total_count":1,"installations":[{"id":-3,""" +
                """"suspended_at":null}]}""",
            """{"total_count":1,"installations":[{"id":"7",""" +
                """"suspended_at":null}]}""",
            """{"total_count":1,"installations":[{"id":7.5,""" +
                """"suspended_at":null}]}""",
            """{"total_count":1,"installations":[{"id":7,""" +
                """"suspended_at":123}]}""",
            """{"total_count":1,"installations":[{"id":7,""" +
                """"suspended_at":true}]}""",
            """{"total_count":1,"installations":[{"id":7,""" +
                """"suspended_at":{}}]}""",
            """{"total_count":1,"installations":[{"id":7,""" +
                """"suspended_at":[]}]}""",
            """{"total_count":1,"installations":[{"id":7,""" +
                """"suspended_at":""}]}""",
            """{"total_count":1,"installations":[{"id":7,""" +
                """"suspended_at":"  "}]}""",
        )
        for (body in bodies) {
            val http = fakeHttp { Triple(200, body, emptyMap()) }
            assertEquals(body, GitHubInstallationState.UNKNOWN,
                installationState(http))
        }
        // Parse level: malformed entries are excluded + flagged.
        val page = parseGitHubInstallationsPage(
            mapOf(
                "total_count" to 2,
                "installations" to listOf(
                    emptyMap<String, Any?>(),
                    mapOf("id" to 7, "suspended_at" to 123),
                ),
            ),
        )
        assertEquals(0, page?.installations?.size)
        assertTrue(page?.malformed ?: false)
        // But one well-formed usable entry still proves INSTALLED
        // alongside a malformed sibling / missing total_count.
        val usable = fakeHttp {
            Triple(
                200,
                """{"total_count":2,"installations":[{},""" +
                    """{"id":7,"suspended_at":null}]}""",
                emptyMap(),
            )
        }
        assertEquals(
            GitHubInstallationState.INSTALLED,
            installationState(usable),
        )
        val usableNoTotal = fakeHttp {
            Triple(
                200,
                """{"installations":[{"id":7,""" +
                    """"suspended_at":null}]}""",
                emptyMap(),
            )
        }
        assertEquals(
            GitHubInstallationState.INSTALLED,
            installationState(usableNoTotal),
        )
    }

    @Test
    fun missingOrMismatchedTotalCountIsUnknownNotAbsent() {
        val suspended = """{"id":7,""" +
            """"suspended_at":"2026-12-15T00:00:00Z"}"""
        val bodies = listOf(
            // Missing total_count proves nothing, empty or not.
            """{"installations":[]}""",
            """{"installations":[$suspended]}""",
            // Suspended-only but total_count disagrees either way:
            // an unread installation could be the usable one.
            """{"total_count":2,"installations":[$suspended]}""",
            """{"total_count":0,"installations":[$suspended]}""",
            // Invalid total_count shapes are unknown, not zero.
            """{"total_count":"0","installations":[]}""",
            """{"total_count":-1,"installations":[]}""",
            """{"total_count":0.5,"installations":[]}""",
            """{"total_count":null,"installations":[]}""",
        )
        for (body in bodies) {
            val http = fakeHttp { Triple(200, body, emptyMap()) }
            assertEquals(body, GitHubInstallationState.UNKNOWN,
                installationState(http))
        }
    }

    @Test
    fun httpFailureThrowsForCallerToClassify() {
        val http = fakeHttp {
            Triple(500, """{"message":"boom"}""", emptyMap())
        }
        try {
            installationState(http)
            fail("expected GitHubException")
        } catch (e: GitHubException) {
            assertEquals(500, e.statusCode)
        }
    }

    @Test
    fun parseInstallationsPageFlagsMalformedEntries() {
        val page = parseGitHubInstallationsPage(
            mapOf(
                "total_count" to 2,
                "installations" to listOf(
                    mapOf(
                        "id" to 7,
                        "app_id" to 5883196,
                        "app_slug" to "nexus-agent-6682",
                        "account" to mapOf("login" to "farid"),
                        "suspended_at" to null,
                    ),
                    "not-an-object",
                ),
            ),
        )
        assertEquals(2, page?.totalCount)
        assertEquals(1, page?.installations?.size)
        assertEquals(5883196L, page?.installations?.first()?.appId)
        assertEquals("farid", page?.installations?.first()?.accountLogin)
        assertFalse(page?.installations?.first()?.suspended ?: true)
        assertTrue(page?.malformed ?: false)
        assertNull(parseGitHubInstallationsPage(listOf<Any>()))
        assertNull(parseGitHubInstallationsPage(null))
    }

    @Test
    fun installationDecisionNeverGuessesAbsent() {
        assertEquals(
            GitHubInstallationState.UNKNOWN,
            gitHubInstallationState(
                installations = emptyList(),
                totalCount = 0,
                malformed = true,
                hasMorePages = false,
            ),
        )
        assertEquals(
            GitHubInstallationState.UNKNOWN,
            gitHubInstallationState(
                installations = emptyList(),
                totalCount = 0,
                malformed = false,
                hasMorePages = true,
            ),
        )
        assertEquals(
            GitHubInstallationState.NOT_INSTALLED,
            gitHubInstallationState(
                installations = emptyList(),
                totalCount = 0,
                malformed = false,
                hasMorePages = false,
            ),
        )
        // Missing total_count + empty is unknown, not absent.
        assertEquals(
            GitHubInstallationState.UNKNOWN,
            gitHubInstallationState(
                installations = emptyList(),
                totalCount = null,
                malformed = false,
                hasMorePages = false,
            ),
        )
        val suspendedOnly = listOf(
            GitHubAppInstallation(
                id = 7,
                appId = null,
                appSlug = null,
                accountLogin = null,
                suspended = true,
            ),
        )
        // Suspended-only needs an exact total_count match.
        for (total in listOf(null, 0, 2)) {
            assertEquals(
                GitHubInstallationState.UNKNOWN,
                gitHubInstallationState(
                    installations = suspendedOnly,
                    totalCount = total,
                    malformed = false,
                    hasMorePages = false,
                ),
            )
        }
        assertEquals(
            GitHubInstallationState.NOT_INSTALLED,
            gitHubInstallationState(
                installations = suspendedOnly,
                totalCount = 1,
                malformed = false,
                hasMorePages = false,
            ),
        )
        // A non-positive id never proves installed or absent.
        assertEquals(
            GitHubInstallationState.UNKNOWN,
            gitHubInstallationState(
                installations = listOf(
                    suspendedOnly[0].copy(id = 0, suspended = false),
                ),
                totalCount = 1,
                malformed = false,
                hasMorePages = false,
            ),
        )
    }

    @Test
    fun appCredentialDetectionIsCredentialBased() {
        assertTrue(isGitHubAppCredential("ghu_abc", emptyList()))
        assertTrue(
            isGitHubAppCredential(
                "ghp_abc",
                listOf(GitHubOAuth.APP_PERMISSION_MARKER),
            ),
        )
        // A PAT must never trigger the installations check, even
        // though the configured client id defaults to the App.
        assertFalse(isGitHubAppCredential("ghp_abc", listOf("repo")))
        assertFalse(isGitHubAppCredential("github_pat_abc", emptyList()))
        assertFalse(isGitHubAppCredential(null, emptyList()))
    }

    @Test
    fun onlyInstalledVerifiesAnAppCredential() {
        assertNull(gitHubAppVerifyError(GitHubInstallationState.INSTALLED))
        val noInstall =
            gitHubAppVerifyError(GitHubInstallationState.NOT_INSTALLED)
        assertEquals(GitHubOAuth.APP_NOT_INSTALLED_REASON, noInstall)
        assertTrue(noInstall!!.contains("Install app"))
        assertTrue(noInstall.contains("Verify again"))
        assertEquals(
            GitHubOAuth.APP_INSTALL_CHECK_FAILED_REASON,
            gitHubAppVerifyError(GitHubInstallationState.UNKNOWN),
        )
    }

    @Test
    fun installButtonOnlyForAppClientDeviceFlow() {
        assertTrue(
            gitHubDeviceInstallButtonVisible(
                GitHubOAuth.DEFAULT_CLIENT_ID,
            ),
        )
        assertFalse(
            gitHubDeviceInstallButtonVisible("Ov23li0123456789abcd"),
        )
        assertFalse(gitHubDeviceInstallButtonVisible(null))
    }

    @Test
    fun connectedToastIsHonestWhenUnverified() {
        val verified = ConnectorStatus(
            connectorId = "github",
            connected = true,
            accountLabel = "farid",
            verified = true,
        )
        assertEquals(
            "GitHub connected ✓ (farid)",
            gitHubConnectedToast(verified),
        )
        val unverified = verified.copy(
            verified = false,
            verifyErrorBn = GitHubOAuth.APP_NOT_INSTALLED_REASON,
        )
        val toast = gitHubConnectedToast(unverified)
        assertTrue(toast.contains("not verified yet"))
        assertTrue(toast.contains("Install app"))
        assertTrue(toast.contains("tools stay disabled"))
        assertFalse(toast.contains("✓"))
    }
}
