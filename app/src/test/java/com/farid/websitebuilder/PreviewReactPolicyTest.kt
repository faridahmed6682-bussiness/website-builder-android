package com.farid.websitebuilder

import com.farid.websitebuilder.ui.PreviewConsoleLog
import com.farid.websitebuilder.ui.PreviewReactPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phone React preview policy: entry detection, named unsupported
 * imports, files.json building, reserved-prefix rules, and the
 * console/error log the agent reads. Pure policy only; WebView
 * rendering needs a device (owner batch test).
 */
class PreviewReactPolicyTest {

    @Test
    fun `entry detection finds vite react entry`() {
        assertEquals(
            "src/main.tsx",
            PreviewReactPolicy.detectEntry(
                setOf("index.html", "src/main.tsx", "src/App.tsx"),
                "<script type=\"module\" src=\"/src/main.tsx\"></script>",
            ),
        )
        // No index script: candidate order still finds main.tsx.
        assertEquals(
            "src/main.tsx",
            PreviewReactPolicy.detectEntry(
                setOf("src/App.tsx", "src/main.tsx"), null,
            ),
        )
        assertEquals(
            "src/main.jsx",
            PreviewReactPolicy.detectEntry(setOf("src/main.jsx"), null),
        )
        // Non-candidate module-script entry is honoured.
        assertEquals(
            "src/boot.tsx",
            PreviewReactPolicy.detectEntry(
                setOf("src/boot.tsx"),
                "<script src=\"./src/boot.tsx\" type=\"module\"></script>",
            ),
        )
    }

    @Test
    fun `plain html and built dist are not react preview`() {
        assertNull(
            PreviewReactPolicy.detectEntry(
                setOf("index.html", "style.css", "app.js"),
                "<script src=\"app.js\"></script>",
            ),
        )
        // A Vite build output script must keep the static path.
        assertNull(
            PreviewReactPolicy.detectEntry(
                setOf("index.html", "assets/index-abc123.js"),
                "<script type=\"module\" " +
                    "src=\"/assets/index-abc123.js\"></script>",
            ),
        )
        // Module script pointing at a missing file: no entry.
        assertNull(
            PreviewReactPolicy.detectEntry(
                setOf("index.html"),
                "<script type=\"module\" src=\"/src/main.tsx\"></script>",
            ),
        )
    }

    @Test
    fun `unsupported imports are named, react and relative are not`() {
        val files = mapOf(
            "src/main.tsx" to """
                import React from "react";
                import { createRoot } from "react-dom/client";
                import App from "./App";
                import { ShoppingCart } from "lucide-react";
            """.trimIndent(),
            "src/App.tsx" to """
                import { motion } from "motion/react";
                import clsx from "clsx";
                const lazy = () => import("react-router-dom");
                import "./index.css";
            """.trimIndent(),
            "src/index.css" to "@import \"tailwindcss\";",
            "node_modules/x/index.js" to "import y from \"left-pad\";",
        )
        assertEquals(
            listOf("clsx", "lucide-react", "motion/react",
                "react-router-dom"),
            PreviewReactPolicy.unsupportedImports(files),
        )
    }

    @Test
    fun `tailwind version detection`() {
        assertTrue(
            PreviewReactPolicy.usesTailwindV4(
                mapOf("src/index.css" to "@import \"tailwindcss\";"),
            ),
        )
        assertFalse(
            PreviewReactPolicy.usesTailwindV4(
                mapOf("src/index.css" to "@tailwind utilities;"),
            ),
        )
        assertTrue(
            PreviewReactPolicy.usesTailwindV3(
                mapOf("src/index.css" to "@tailwind base;"),
            ),
        )
    }

    @Test
    fun `preview text paths exclude secrets and reserved prefix`() {
        assertTrue(PreviewReactPolicy.isPreviewTextPath("src/App.tsx"))
        assertTrue(PreviewReactPolicy.isPreviewTextPath("index.html"))
        assertFalse(PreviewReactPolicy.isPreviewTextPath(".env"))
        assertFalse(
            PreviewReactPolicy.isPreviewTextPath("attachments/a.txt"),
        )
        assertFalse(
            PreviewReactPolicy.isPreviewTextPath(
                "__wb_preview/loader.js",
            ),
        )
        assertFalse(
            PreviewReactPolicy.isPreviewTextPath(
                "node_modules/react/index.js",
            ),
        )
        assertFalse(PreviewReactPolicy.isPreviewTextPath("logo.png"))
    }

    @Test
    fun `reserved assets are whitelisted`() {
        assertEquals(
            "text/html",
            PreviewReactPolicy.reservedAssetMime("host.html"),
        )
        assertEquals(
            "application/json",
            PreviewReactPolicy.reservedAssetMime("files.json"),
        )
        assertEquals(
            "text/javascript",
            PreviewReactPolicy.reservedAssetMime("tailwind-browser.js"),
        )
        assertNull(PreviewReactPolicy.reservedAssetMime("../secret"))
        assertNull(PreviewReactPolicy.reservedAssetMime("evil.js"))
    }

    @Test
    fun `host html pins react imports to bundled assets offline`() {
        val host = PreviewReactPolicy.hostHtml()
        assertTrue(host.contains("\"react\":\"/__wb_preview/react.js\""))
        assertTrue(host.contains("react-dom/client"))
        assertTrue(host.contains("/__wb_preview/loader.js"))
        // No external resources: works with internet off.
        assertFalse(host.contains("https://cdn"))
        assertFalse(host.contains("http://"))
    }

    @Test
    fun `files json escapes content and carries honesty fields`() {
        val json = PreviewReactPolicy.buildFilesJson(
            entry = "src/main.tsx",
            internetAllowed = false,
            files = mapOf(
                "src/main.tsx" to "const s = \"a\\\"b\\\\c\\n\";",
                "src/App.tsx" to "import x from \"lucide-react\";",
            ),
            truncated = true,
        )
        assertTrue(json.contains("\"entry\":\"src/main.tsx\""))
        assertTrue(json.contains("\"internetAllowed\":false"))
        assertTrue(json.contains("\"truncated\":true"))
        assertTrue(json.contains("\"unsupported\":[\"lucide-react\"]"))
        assertTrue(json.contains("""a\\\"b\\\\c\\n"""))
        assertEquals(
            "\"\\u0001\\t\"",
            PreviewReactPolicy.jsonString("\u0001\t"),
        )
    }

    @Test
    fun `console log captures structured and raw lines bounded`() {
        PreviewConsoleLog.clear()
        PreviewConsoleLog.add(
            "log",
            "__WB_PREVIEW__ {\"level\":\"error\"," +
                "\"message\":\"boom \\\"x\\\"\"}",
        )
        PreviewConsoleLog.add("warn", "plain warning", "app.js", 7)
        val recent = PreviewConsoleLog.recent()
        assertEquals(2, recent.size)
        assertEquals("error", recent[0].level)
        assertEquals("boom \"x\"", recent[0].message)
        assertEquals("[preview:warn] plain warning (app.js:7)",
            recent[1].format())
        assertTrue(PreviewConsoleLog.recentText().contains("boom"))

        // Ring bound + truncation.
        repeat(PreviewConsoleLog.MAX_ENTRIES + 50) {
            PreviewConsoleLog.add("log", "x".repeat(5_000))
        }
        assertEquals(PreviewConsoleLog.MAX_ENTRIES,
            PreviewConsoleLog.size())
        assertTrue(
            PreviewConsoleLog.recent(1)[0].message.length <=
                PreviewConsoleLog.MAX_MESSAGE_CHARS,
        )
        PreviewConsoleLog.clear()
    }

    @Test
    fun `entry detection covers root main and app only projects`() {
        assertEquals(
            "main.tsx",
            PreviewReactPolicy.detectEntry(
                setOf("index.html", "main.tsx"),
                "<div id=\"root\"></div>" +
                    "<script type=\"module\" src=\"/main.tsx\"></script>",
            ),
        )
        assertEquals(
            "src/index.ts",
            PreviewReactPolicy.detectEntry(
                setOf("src/index.ts"), null,
            ),
        )
        // main.tsx never written: App itself is the entry so the
        // preview is not a blank static page.
        assertEquals(
            "src/App.tsx",
            PreviewReactPolicy.detectEntry(
                setOf("index.html", "src/App.tsx"),
                "<div id=\"root\"></div>",
            ),
        )
        // A self-contained static page is not hijacked by a
        // stray App.tsx with no React root mount point.
        assertNull(
            PreviewReactPolicy.detectEntry(
                setOf("index.html", "src/App.tsx"),
                "<html><body><h1>Shop</h1></body></html>",
            ),
        )
        // Module script naming a missing entry is still reported
        // as the entry path (fragment names it instead of blank).
        assertEquals(
            "src/main.tsx",
            PreviewReactPolicy.moduleScriptEntry(
                "<script type=\"module\" " +
                    "src=\"/src/main.tsx\"></script>",
            ),
        )
    }

    @Test
    fun `alias and bare file imports are not unsupported`() {
        val files = mapOf(
            "src/main.tsx" to """
                import App from "@/App";
                import Button from "~/components/Button";
                import Card from "components/Card";
                import { ShoppingCart } from "lucide-react";
                const x = require("clsx");
                const y = require("./util");
            """.trimIndent(),
            "src/App.tsx" to "export default function App() {}",
            "src/components/Button.tsx" to "export default 1;",
            "src/components/Card.tsx" to "export default 2;",
            "src/util.ts" to "export default 3;",
        )
        assertEquals(
            listOf("clsx", "lucide-react"),
            PreviewReactPolicy.unsupportedImports(files),
        )
    }

    @Test
    fun `plan and tasks bookkeeping excluded from files json`() {
        assertFalse(PreviewReactPolicy.isPreviewTextPath("PLAN.md"))
        assertFalse(PreviewReactPolicy.isPreviewTextPath("tasks.md"))
        assertTrue(PreviewReactPolicy.isPreviewTextPath("src/index.scss"))
        assertTrue(PreviewReactPolicy.isPreviewTextPath("src/main.mts"))
        assertEquals(
            "text/plain",
            PreviewReactPolicy.reservedAssetMime("LICENSES.txt"),
        )
    }

    @Test
    fun `host html is never blank while loader starts`() {
        val host = PreviewReactPolicy.hostHtml()
        assertTrue(host.contains("__wb_loading"))
        assertTrue(host.contains("Loading phone preview"))
        assertTrue(host.contains("__wbLoaderStarted"))
        assertTrue(host.contains("could not start"))
    }

    @Test
    fun `structured parse rejects non structured lines`() {
        assertNull(PreviewConsoleLog.parseStructured("hello"))
        assertNull(
            PreviewConsoleLog.parseStructured(
                "__WB_PREVIEW__ not json",
            ),
        )
        assertEquals(
            "info" to "hi",
            PreviewConsoleLog.parseStructured(
                "__WB_PREVIEW__ {\"level\":\"info\",\"message\":\"hi\"}",
            ),
        )
    }
}
