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
}
