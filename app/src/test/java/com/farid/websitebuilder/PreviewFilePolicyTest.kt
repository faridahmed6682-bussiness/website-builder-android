package com.farid.websitebuilder

import com.farid.websitebuilder.ui.PreviewFilePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass-3 H1/M1/M2: generated preview JS must never read project
 * secrets same-origin, preview origins must not share a parent
 * domain (cookie bleed), and URL paths must resolve inside the
 * project root. Pure policy only; WebView wiring needs a device.
 */
class PreviewFilePolicyTest {

    @Test
    fun `secret and dotfile paths are protected`() {
        for (path in listOf(
            ".env",
            ".env.local",
            ".envrc",
            "foo.env",
            ".git/config",
            ".npmrc",
            "config/.env.production",
            "keys/server.key",
            "cert.pem",
            "keystore.jks",
            "id_rsa",
            "credentials.json",
            "private-key.txt",
            "attachments/photo.jpg",
            "Attachments/doc.pdf",
        )) {
            assertTrue(path, PreviewFilePolicy.isProtectedRelativePath(path))
        }
    }

    @Test
    fun `ordinary site assets are not protected`() {
        for (path in listOf(
            "index.html",
            "css/style.css",
            "js/app.js",
            "images/logo.png",
            "data/products.json",
            "assets/attachments/banner.png",
            "environment.html",
            "keyboard.js",
        )) {
            assertFalse(path, PreviewFilePolicy.isProtectedRelativePath(path))
        }
    }

    @Test
    fun `host is stable per project and shares no parent domain`() {
        val a = PreviewFilePolicy.hostForProject("/data/projects/chat-a")
        val b = PreviewFilePolicy.hostForProject("/data/projects/chat-b")
        assertEquals(a, PreviewFilePolicy.hostForProject("/data/projects/chat-a"))
        assertNotEquals(a, b)
        // Unique fake TLD per project: no common parent a page could
        // set a domain cookie on for other projects (pass-3 M2).
        assertNotEquals(a.substringAfter('.'), b.substringAfter('.'))
        assertTrue(PreviewFilePolicy.isPreviewHost(a))
        assertTrue(PreviewFilePolicy.isPreviewHost("p0123.preview.local"))
        assertFalse(PreviewFilePolicy.isPreviewHost("example.com"))
        assertFalse(PreviewFilePolicy.isPreviewHost(null))
    }

    @Test
    fun `relative path resolution decodes once and rejects traversal`() {
        assertEquals("index.html", PreviewFilePolicy.resolveRelativePath("/"))
        assertEquals("index.html", PreviewFilePolicy.resolveRelativePath(""))
        assertEquals(
            "css/style.css",
            PreviewFilePolicy.resolveRelativePath("/css/style.css"),
        )
        assertEquals(
            "my file.css",
            PreviewFilePolicy.resolveRelativePath("/my%20file.css"),
        )
        // Double-encoded stays a literal name, decoded exactly once.
        assertEquals(
            "a%20b.css",
            PreviewFilePolicy.resolveRelativePath("/a%2520b.css"),
        )
        assertEquals(
            "a+b.css",
            PreviewFilePolicy.resolveRelativePath("/a+b.css"),
        )
        assertNull(PreviewFilePolicy.resolveRelativePath("/../secret"))
        assertNull(PreviewFilePolicy.resolveRelativePath("/%2e%2e/secret"))
        assertNull(PreviewFilePolicy.resolveRelativePath("/css/../../secret"))
        assertNull(PreviewFilePolicy.resolveRelativePath("/bad%zz.css"))
        assertNull(PreviewFilePolicy.resolveRelativePath("/a%5cb.css"))
        assertNull(PreviewFilePolicy.resolveRelativePath(null))
    }

    @Test
    fun `offline CSP blocks websocket egress`() {
        // connect-src governs WebSocket/EventSource, which never
        // reach shouldInterceptRequest (pass-3 M1).
        assertTrue(PreviewFilePolicy.OFFLINE_CSP.contains("connect-src 'self'"))
    }

    @Test
    fun `online CSP allows https and wss but never cleartext ws`() {
        // Internet ON must not let generated JS open
        // ws://127.0.0.1:<port>: WebSocket bypasses
        // shouldInterceptRequest, so connect-src is the lever.
        assertEquals(
            "connect-src 'self' https: wss:; worker-src 'none'",
            PreviewFilePolicy.ONLINE_CSP,
        )
        assertFalse(PreviewFilePolicy.ONLINE_CSP.contains(" ws:"))
        assertEquals(
            PreviewFilePolicy.ONLINE_CSP,
            PreviewFilePolicy.cspFor(internetAllowed = true),
        )
        assertEquals(
            PreviewFilePolicy.OFFLINE_CSP,
            PreviewFilePolicy.cspFor(internetAllowed = false),
        )
    }

    @Test
    fun `external https gate refuses private and nonstandard port`() {
        // Even a (hypothetical) all-global DNS verdict cannot
        // rescue a private/local/single-label host or a probing
        // port: the browser gate runs before DNS.
        for ((host, port) in listOf(
            "127.0.0.1" to -1,
            "127.0.0.1" to 8443,
            "localhost" to -1,
            "foo.localhost" to -1,
            "192.168.1.1" to -1,
            "10.0.0.5" to 443,
            "172.16.0.1" to -1,
            "169.254.1.1" to -1,
            "::1" to -1,
            "router" to -1,
            "nas.local" to -1,
            "example.com" to 8443,
            "example.com" to 80,
            "%31%32%37.0.0.1" to -1,
            "" to -1,
        )) {
            assertFalse(
                "$host:$port",
                PreviewFilePolicy.externalHttpsAllowed(host, port) { true },
            )
            assertFalse(
                "nav $host:$port",
                PreviewFilePolicy.externalHttpsNavigationAllowed(
                    host, port,
                ) { true },
            )
        }
        assertFalse(
            PreviewFilePolicy.externalHttpsAllowed(null, -1) { true },
        )
    }

    @Test
    fun `external https gate requires all-global DNS for names`() {
        assertTrue(
            PreviewFilePolicy.externalHttpsAllowed("example.com", -1) { true },
        )
        assertTrue(
            PreviewFilePolicy.externalHttpsAllowed("cdn.example.com", 443) {
                true
            },
        )
        // Rebinding / mixed answers and resolver failure fail closed.
        assertFalse(
            PreviewFilePolicy.externalHttpsAllowed("example.com", -1) {
                false
            },
        )
        assertFalse(
            PreviewFilePolicy.externalHttpsAllowed("example.com", -1) {
                null
            },
        )
        // Public literal IPs need no DNS verdict.
        assertTrue(
            PreviewFilePolicy.externalHttpsAllowed("8.8.8.8", -1) { false },
        )
        assertTrue(
            PreviewFilePolicy.externalHttpsAllowed(
                "2606:4700:4700::1111", -1,
            ) { false },
        )
    }

    @Test
    fun `subframe navigation gate blocks known-bad DNS only`() {
        // UI-thread gate: unknown hosts proceed to the
        // authoritative intercept resolve; a cached non-global
        // verdict blocks the navigation immediately.
        assertTrue(
            PreviewFilePolicy.externalHttpsNavigationAllowed(
                "example.com", -1,
            ) { null },
        )
        assertTrue(
            PreviewFilePolicy.externalHttpsNavigationAllowed(
                "example.com", -1,
            ) { true },
        )
        assertFalse(
            PreviewFilePolicy.externalHttpsNavigationAllowed(
                "example.com", -1,
            ) { false },
        )
    }
}
