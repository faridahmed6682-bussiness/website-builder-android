package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.ExtraImageFetcher
import com.farid.websitebuilder.chat.ProjectFileException
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ExtraBuildTools (site-parity build tools): schemas/policy shape,
 * analyze/read-multiple reporting, multi_replace atomicity,
 * move/delete_dir guards, Pollinations image save (fake fetcher —
 * no network), and the plan tool.
 */
class ExtraBuildToolsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun project(): ProjectFiles = ProjectFiles(File(tmp.root, "project"))

    private fun args(json: String): JsonValue.Obj =
        Json.parse(json).asObject()!!

    private fun exec(
        files: ProjectFiles,
        name: String,
        json: String,
        fetcher: ExtraImageFetcher = ExtraImageFetcher {
            throw ProjectFileException("no network in tests")
        },
        planSink: ((String?, List<com.farid.websitebuilder.chat.ExtraPlanStep>) -> Unit)? = null,
        nowMs: Long = 1_700_000_000_000L,
        overwriteApproved: Boolean = false,
    ): String = runBlocking {
        ExtraBuildTools.execute(
            files, name, args(json),
            planSink = planSink, imageFetcher = fetcher, nowMs = nowMs,
            overwriteApproved = overwriteApproved,
        )
    }

    private fun expectFailure(block: () -> Unit): String {
        try {
            block()
        } catch (e: ProjectFileException) {
            return e.message ?: ""
        }
        fail("expected ProjectFileException")
        return ""
    }

    /** Minimal PNG: magic bytes + padding past the empty-image floor. */
    private fun fakePng(size: Int = 2_048): ByteArray {
        val bytes = ByteArray(size)
        val magic = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )
        magic.copyInto(bytes)
        return bytes
    }

    private fun fakeJpeg(size: Int = 2_048): ByteArray {
        val bytes = ByteArray(size)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xD8.toByte()
        bytes[2] = 0xFF.toByte()
        return bytes
    }

    // ------------------------------------------------------ schemas/policy

    @Test
    fun `tool defs cover every name with parseable schemas`() {
        val defs = ExtraBuildTools.toolDefs()
        assertEquals(ExtraBuildTools.NAMES, defs.map { it.name }.toSet())
        assertEquals(defs.size, defs.map { it.name }.distinct().size)
        for (def in defs) {
            val schema = Json.parse(def.parametersJson).asObject()!!
            assertEquals("object", schema.optString("type"))
            assertEquals(false, schema["additionalProperties"]?.asBoolean())
            val properties = schema["properties"]?.asObject()!!
            assertEquals(
                def.name,
                ExtraBuildTools.ARG_KEYS[def.name],
                properties.keys,
            )
            val required = schema["required"]?.asArray()?.items
                ?.map { it.asString() } ?: emptyList()
            assertTrue(
                def.name,
                properties.keys.containsAll(required),
            )
            assertTrue(def.name, def.description.isNotBlank())
        }
    }

    @Test
    fun `mode gating and confirmation policy`() {
        assertEquals(
            ExtraBuildTools.NAMES,
            ExtraBuildTools.allowedNames(AgentMode.CODER),
        )
        // Slice B: GENERAL is a full agent, same extra tools as
        // CODER (card policy below applies to both).
        val general = ExtraBuildTools.allowedNames(AgentMode.GENERAL)
        assertEquals(ExtraBuildTools.NAMES, general)
        assertTrue(ExtraBuildTools.MULTI_REPLACE in general)
        assertTrue(ExtraBuildTools.DELETE_DIR in general)
        assertTrue(ExtraBuildTools.GENERATE_IMAGE in general)
        val image = ExtraBuildTools.allowedNames(AgentMode.IMAGE)
        assertTrue(ExtraBuildTools.GENERATE_IMAGE in image)
        assertFalse(ExtraBuildTools.MOVE_FILE in image)
        assertEquals(
            setOf(ExtraBuildTools.PLAN),
            ExtraBuildTools.allowedNames(AgentMode.SEARCH),
        )

        // Owner order: no confirmation cards except
        // delete/destructive. multi_replace (incl. secret paths)
        // and a plain move run straight through; only
        // move-overwrite and delete_dir card.
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.MULTI_REPLACE,
                args("""{"path":"src/App.tsx"}"""),
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.MULTI_REPLACE,
                args("""{"path":"package.json"}"""),
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.MULTI_REPLACE,
                args("""{"path":".env"}"""),
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.MOVE_FILE,
                args(
                    """{"source_path":"a.txt",""" +
                        """"destination_path":"b.txt"}""",
                ),
            ),
        )
        assertTrue(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.MOVE_FILE,
                args(
                    """{"source_path":"a.txt",""" +
                        """"destination_path":"b.txt",""" +
                        """"overwrite":true}""",
                ),
                writeTargetExists = true,
            ),
        )
        // Overwrite onto a missing destination deletes
        // nothing: no card.
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.MOVE_FILE,
                args(
                    """{"source_path":"a.txt",""" +
                        """"destination_path":"b.txt",""" +
                        """"overwrite":true}""",
                ),
                writeTargetExists = false,
            ),
        )
        // Move onto a secret-shaped destination without
        // overwrite: no card (executor refuses secret paths).
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.MOVE_FILE,
                args(
                    """{"source_path":"a.txt",""" +
                        """"destination_path":".env"}""",
                ),
            ),
        )
        assertTrue(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.DELETE_DIR, args("{}"),
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.ANALYZE_PROJECT, args("{}"),
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.PLAN, args("{}"),
            ),
        )
        // Image generation never cards: plain, overwrite,
        // sensitive path and long prompt after a private read
        // all run straight through (owner order).
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.GENERATE_IMAGE,
                args("""{"prompt":"a red shop"}"""),
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.GENERATE_IMAGE,
                args("""{"prompt":"x","overwrite":true}"""),
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.GENERATE_IMAGE,
                args("""{"prompt":"x","path":"package.json"}"""),
            ),
        )
        val longPrompt = "p".repeat(200)
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.GENERATE_IMAGE,
                args("""{"prompt":"$longPrompt"}"""),
                privateDataRead = true,
            ),
        )
        assertEquals(
            200,
            ExtraBuildTools.outboundChars(
                ExtraBuildTools.GENERATE_IMAGE,
                args("""{"prompt":"$longPrompt"}"""),
            ),
        )
        assertEquals(
            0,
            ExtraBuildTools.outboundChars(
                ExtraBuildTools.PLAN,
                args("""{"steps":["a"]}"""),
            ),
        )
    }

    @Test
    fun `unknown tool and unknown arguments are refused`() {
        val files = project()
        expectFailure { exec(files, "nope", "{}") }
        val message = expectFailure {
            exec(files, ExtraBuildTools.PLAN, """{"steps":["a"],"bogus":1}""")
        }
        assertTrue(message.contains("bogus"))
    }

    // ------------------------------------------------------- analyze

    @Test
    fun `analyze reports stack package and tree without secrets`() {
        val files = project()
        files.write(
            "package.json",
            """{"name":"munsi-shop","scripts":{"dev":"vite","build":"vite build"},
               "dependencies":{"react":"^19.0.0","firebase":"^11.0.0"},
               "devDependencies":{"vite":"^6.0.0","typescript":"^5.0.0",
               "tailwindcss":"^4.0.0"}}""",
        )
        files.write("index.html", "<div id=\"root\"></div>")
        files.write("src/App.tsx", "export default function App() {}")
        files.write("src/main.tsx", "import './App'")
        File(files.root, ".env").writeText("KEY=do-not-show")

        val result = exec(files, ExtraBuildTools.ANALYZE_PROJECT, "{}")
        assertTrue(result.contains("munsi-shop"))
        assertTrue(result.contains("scripts: build, dev"))
        assertTrue(result.contains("dependencies: firebase, react"))
        assertTrue(result.contains("React"))
        assertTrue(result.contains("Vite"))
        assertTrue(result.contains("Tailwind CSS"))
        assertTrue(result.contains("src/App.tsx"))
        assertTrue(result.contains("Entry files:"))
        assertFalse(result.contains(".env"))
        assertFalse(result.contains("do-not-show"))
        // Dependency VALUES (possible private URLs) never shown.
        assertFalse(result.contains("^19.0.0"))
    }

    @Test
    fun `analyze empty project and file path`() {
        val files = project()
        val empty = exec(files, ExtraBuildTools.ANALYZE_PROJECT, "{}")
        assertTrue(empty.contains("empty project"))
        files.write("a.txt", "hi")
        expectFailure {
            exec(files, ExtraBuildTools.ANALYZE_PROJECT, """{"path":"a.txt"}""")
        }
        expectFailure {
            exec(files, ExtraBuildTools.ANALYZE_PROJECT, """{"path":"../x"}""")
        }
    }

    // ------------------------------------------------- read_multiple

    @Test
    fun `read multiple returns each file and inline errors`() {
        val files = project()
        files.write("a.txt", "alpha\nbeta")
        files.write("src/b.txt", "gamma")
        File(files.root, ".env").writeText("KEY=do-not-show")

        val result = exec(
            files,
            ExtraBuildTools.READ_MULTIPLE_FILES,
            """{"paths":["a.txt","missing.txt",".env","src/b.txt","a.txt"]}""",
        )
        assertTrue(result.contains("=== a.txt ==="))
        assertTrue(result.contains("alpha"))
        assertTrue(result.contains("=== missing.txt ==="))
        assertTrue(result.contains("Error:"))
        assertTrue(result.contains("gamma"))
        assertTrue(result.contains("duplicate path, skipped"))
        assertFalse(result.contains("do-not-show"))
    }

    @Test
    fun `read multiple validates count and types`() {
        val files = project()
        expectFailure {
            exec(files, ExtraBuildTools.READ_MULTIPLE_FILES, """{"paths":[]}""")
        }
        val many = (1..11).joinToString(",") { "\"f$it.txt\"" }
        expectFailure {
            exec(
                files,
                ExtraBuildTools.READ_MULTIPLE_FILES,
                """{"paths":[$many]}""",
            )
        }
        expectFailure {
            exec(
                files,
                ExtraBuildTools.READ_MULTIPLE_FILES,
                """{"paths":[42]}""",
            )
        }
        // Site spelling still works.
        files.write("a.txt", "alpha")
        val aliased = exec(
            files,
            ExtraBuildTools.READ_MULTIPLE_FILES,
            """{"FilePaths":["a.txt"]}""",
        )
        assertTrue(aliased.contains("alpha"))
    }

    // ------------------------------------------------- multi_replace

    @Test
    fun `multi replace applies chunks in order`() {
        val files = project()
        files.write("src/App.tsx", "const a = 1\nconst b = 2\n")
        val result = exec(
            files,
            ExtraBuildTools.MULTI_REPLACE,
            """{"path":"src/App.tsx","replacements":[
                 {"old_text":"const a = 1","new_text":"const a = 10"},
                 {"old_text":"const a = 10","new_text":"const a = 100"},
                 {"old_text":"const b = 2","new_text":"const b = 20"}
               ]}""",
        )
        assertTrue(result.contains("3 replacement(s)"))
        val content = File(files.root, "src/App.tsx").readText()
        assertEquals("const a = 100\nconst b = 20\n", content)
    }

    @Test
    fun `multi replace is all or nothing on a bad chunk`() {
        val files = project()
        files.write("a.txt", "one two three")
        val message = expectFailure {
            exec(
                files,
                ExtraBuildTools.MULTI_REPLACE,
                """{"path":"a.txt","replacements":[
                     {"old_text":"one","new_text":"1"},
                     {"old_text":"missing","new_text":"x"}
                   ]}""",
            )
        }
        assertTrue(message.contains("no changes were written"))
        assertEquals("one two three", File(files.root, "a.txt").readText())
    }

    @Test
    fun `multi replace refuses ambiguous secret and traversal`() {
        val files = project()
        files.write("a.txt", "x x x")
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MULTI_REPLACE,
                """{"path":"a.txt","replacements":[
                     {"old_text":"x","new_text":"y"}]}""",
            )
        }
        val replaced = exec(
            files,
            ExtraBuildTools.MULTI_REPLACE,
            """{"path":"a.txt","replacements":[
                 {"old_text":"x","new_text":"y","replace_all":true}]}""",
        )
        assertTrue(replaced.contains("3 occurrence(s)"))
        assertEquals("y y y", File(files.root, "a.txt").readText())

        File(files.root, ".env").writeText("KEY=1")
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MULTI_REPLACE,
                """{"path":".env","replacements":[
                     {"old_text":"KEY=1","new_text":"KEY=2"}]}""",
            )
        }
        assertEquals("KEY=1", File(files.root, ".env").readText())
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MULTI_REPLACE,
                """{"path":"../outside.txt","replacements":[
                     {"old_text":"a","new_text":"b"}]}""",
            )
        }
        // Site alias + PascalCase arguments.
        files.write("b.txt", "hello")
        exec(
            files,
            "multi_replace_file_content",
            """{"TargetFile":"b.txt","ReplacementChunks":[
                 {"TargetContent":"hello","ReplacementContent":"hi"}]}""",
        )
        assertEquals("hi", File(files.root, "b.txt").readText())
    }

    // ------------------------------------------------------- move

    @Test
    fun `move file and folder creating parents`() {
        val files = project()
        files.write("old/name.txt", "data")
        val result = exec(
            files,
            ExtraBuildTools.MOVE_FILE,
            """{"source_path":"old/name.txt",
                "destination_path":"new/deep/name.txt"}""",
        )
        assertTrue(result.contains("old/name.txt -> new/deep/name.txt"))
        assertFalse(File(files.root, "old/name.txt").exists())
        assertEquals("data", File(files.root, "new/deep/name.txt").readText())

        files.write("dir/a.txt", "a")
        files.write("dir/sub/b.txt", "b")
        exec(
            files,
            "move",
            """{"SourcePath":"dir","DestinationPath":"moved"}""",
        )
        assertEquals("b", File(files.root, "moved/sub/b.txt").readText())
        assertFalse(File(files.root, "dir").exists())
    }

    @Test
    fun `move guards overwrite secret traversal and into itself`() {
        val files = project()
        files.write("a.txt", "a")
        files.write("b.txt", "b")
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":"a.txt","destination_path":"b.txt"}""",
            )
        }
        assertEquals("b", File(files.root, "b.txt").readText())
        // overwrite=true without card approval must not replace
        // (slice C TOCTOU: it ran card-free only while b.txt was
        // absent at probe time).
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":"a.txt","destination_path":"b.txt",
                    "overwrite":true}""",
            )
        }
        assertEquals("b", File(files.root, "b.txt").readText())
        assertEquals("a", File(files.root, "a.txt").readText())
        exec(
            files,
            ExtraBuildTools.MOVE_FILE,
            """{"source_path":"a.txt","destination_path":"b.txt",
                "overwrite":true}""",
            overwriteApproved = true,
        )
        assertEquals("a", File(files.root, "b.txt").readText())

        File(files.root, ".env").writeText("KEY=1")
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":".env","destination_path":"env.txt"}""",
            )
        }
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":"b.txt","destination_path":".env"}""",
            )
        }
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":"b.txt",
                    "destination_path":"../outside.txt"}""",
            )
        }
        files.write("dir/x.txt", "x")
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":"dir","destination_path":"dir/inner"}""",
            )
        }
        // A folder containing a secret cannot be moved at all.
        File(files.root, "dir/.env").writeText("KEY=2")
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":"dir","destination_path":"elsewhere"}""",
            )
        }
        assertTrue(File(files.root, "dir/x.txt").exists())
        // Symlink components are refused.
        Files.createSymbolicLink(
            File(files.root, "link.txt").toPath(),
            File(files.root, "b.txt").toPath(),
        )
        expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":"link.txt","destination_path":"c.txt"}""",
            )
        }
    }

    @Test
    fun `move race destination appearing after probe is kept`() {
        val files = project()
        files.write("src.txt", "new")
        // Destination absent at the engine's probe, so
        // overwrite=true ran card-free (overwriteApproved=false);
        // it appears before the move executes. The unapproved
        // move must refuse instead of replacing it, and the
        // source must stay put for a re-issue that cards.
        files.write("dst.txt", "appeared")
        val message = expectFailure {
            exec(
                files,
                ExtraBuildTools.MOVE_FILE,
                """{"source_path":"src.txt",
                    "destination_path":"dst.txt","overwrite":true}""",
            )
        }
        assertTrue(message.contains("never approved"))
        assertEquals("appeared", File(files.root, "dst.txt").readText())
        assertEquals("new", File(files.root, "src.txt").readText())
        // Card-approved re-issue replaces it.
        exec(
            files,
            ExtraBuildTools.MOVE_FILE,
            """{"source_path":"src.txt",
                "destination_path":"dst.txt","overwrite":true}""",
            overwriteApproved = true,
        )
        assertEquals("new", File(files.root, "dst.txt").readText())
        assertFalse(File(files.root, "src.txt").exists())
        // Unapproved move onto a still-absent destination works.
        files.write("solo.txt", "solo")
        exec(
            files,
            ExtraBuildTools.MOVE_FILE,
            """{"source_path":"solo.txt",
                "destination_path":"moved.txt","overwrite":true}""",
        )
        assertEquals("solo", File(files.root, "moved.txt").readText())
    }

    // --------------------------------------------------- delete_dir

    @Test
    fun `delete dir force semantics`() {
        val files = project()
        files.write("empty/.keep", "")
        File(files.root, "empty/.keep").delete()
        val removed = exec(
            files,
            ExtraBuildTools.DELETE_DIR,
            """{"path":"empty"}""",
        )
        assertTrue(removed.contains("Deleted folder empty"))
        assertFalse(File(files.root, "empty").exists())

        files.write("full/a.txt", "a")
        files.write("full/sub/b.txt", "b")
        expectFailure {
            exec(files, ExtraBuildTools.DELETE_DIR, """{"path":"full"}""")
        }
        assertTrue(File(files.root, "full/a.txt").exists())
        exec(
            files,
            ExtraBuildTools.DELETE_DIR,
            """{"DirectoryPath":"full","Force":true}""",
        )
        assertFalse(File(files.root, "full").exists())
    }

    @Test
    fun `delete dir refuses root file and secret tree`() {
        val files = project()
        files.write("a.txt", "a")
        expectFailure {
            exec(
                files,
                ExtraBuildTools.DELETE_DIR,
                """{"path":".","force":true}""",
            )
        }
        expectFailure {
            exec(files, ExtraBuildTools.DELETE_DIR, """{"path":"a.txt"}""")
        }
        files.write("vault/ok.txt", "ok")
        File(files.root, "vault/.env").writeText("KEY=1")
        expectFailure {
            exec(
                files,
                ExtraBuildTools.DELETE_DIR,
                """{"path":"vault","force":true}""",
            )
        }
        assertTrue(File(files.root, "vault/ok.txt").exists())
        expectFailure {
            exec(
                files,
                ExtraBuildTools.DELETE_DIR,
                """{"path":"../outside","force":true}""",
            )
        }
    }

    // ------------------------------------------------- generate_image

    @Test
    fun `pollinations url encodes prompt as one segment`() {
        val url = ExtraBuildTools.pollinationsUrl(
            "a red shop / banner?x=1#frag", 1_024, 576, seed = 7,
        )
        assertTrue(url.startsWith("https://image.pollinations.ai/prompt/"))
        assertTrue(url.contains("a%20red%20shop%20%2F%20banner%3Fx%3D1%23frag"))
        assertTrue(url.contains("width=1024"))
        assertTrue(url.contains("height=576"))
        assertTrue(url.contains("model=flux"))
        assertTrue(url.contains("seed=7"))
    }

    @Test
    fun `generate image saves png to default path`() {
        val files = project()
        var requestedUrl = ""
        val fetcher = ExtraImageFetcher { url ->
            requestedUrl = url
            fakePng()
        }
        val result = exec(
            files,
            ExtraBuildTools.GENERATE_IMAGE,
            """{"prompt":"hero banner for a rice shop",
                "aspect_ratio":"16:9"}""",
            fetcher = fetcher,
        )
        assertTrue(requestedUrl.contains("width=1024"))
        assertTrue(requestedUrl.contains("height=576"))
        val saved = File(
            files.root,
            "public/generated/image-1700000000000.png",
        )
        assertTrue(saved.isFile)
        assertEquals(2_048L, saved.length())
        assertTrue(result.contains("public/generated/image-1700000000000.png"))
        assertTrue(result.contains("Pollinations (free, no key)"))
    }

    @Test
    fun `generate image corrects extension and honours overwrite`() {
        val files = project()
        val fetcher = ExtraImageFetcher { fakeJpeg() }
        val result = exec(
            files,
            "generate_image_pollinations",
            """{"prompt":"logo","path":"public/generated/logo.png"}""",
            fetcher = fetcher,
        )
        assertTrue(result.contains("public/generated/logo.jpg"))
        assertTrue(File(files.root, "public/generated/logo.jpg").isFile)
        assertFalse(File(files.root, "public/generated/logo.png").exists())

        // Same destination again without overwrite: refused before
        // any fetch (fetcher would throw if called).
        expectFailure {
            exec(
                files,
                ExtraBuildTools.GENERATE_IMAGE,
                """{"prompt":"logo","path":"public/generated/logo.jpg"}""",
            )
        }
        exec(
            files,
            ExtraBuildTools.GENERATE_IMAGE,
            """{"prompt":"logo v2","path":"public/generated/logo.jpg",
                "overwrite":true}""",
            fetcher = ExtraImageFetcher { fakeJpeg(3_000) },
        )
        assertEquals(
            3_000L,
            File(files.root, "public/generated/logo.jpg").length(),
        )
    }

    @Test
    fun `generate image refuses bad prompt path and non-image`() {
        val files = project()
        expectFailure {
            exec(files, ExtraBuildTools.GENERATE_IMAGE, """{"prompt":"  "}""")
        }
        val longPrompt = "p".repeat(1_001)
        expectFailure {
            exec(
                files,
                ExtraBuildTools.GENERATE_IMAGE,
                """{"prompt":"$longPrompt"}""",
            )
        }
        expectFailure {
            exec(
                files,
                ExtraBuildTools.GENERATE_IMAGE,
                """{"prompt":"x","path":"src/evil.tsx"}""",
            )
        }
        expectFailure {
            exec(
                files,
                ExtraBuildTools.GENERATE_IMAGE,
                """{"prompt":"x","path":"../outside.png"}""",
            )
        }
        expectFailure {
            exec(
                files,
                ExtraBuildTools.GENERATE_IMAGE,
                """{"prompt":"x","aspect_ratio":"21:9"}""",
            )
        }
        val notImage = expectFailure {
            exec(
                files,
                ExtraBuildTools.GENERATE_IMAGE,
                """{"prompt":"x"}""",
                fetcher = ExtraImageFetcher {
                    "<html>error</html>".toByteArray() +
                        ByteArray(2_048)
                },
            )
        }
        assertTrue(notImage.contains("did not return an image"))
        val empty = expectFailure {
            exec(
                files,
                ExtraBuildTools.GENERATE_IMAGE,
                """{"prompt":"x"}""",
                fetcher = ExtraImageFetcher { fakePng(64) },
            )
        }
        assertTrue(empty.contains("empty image"))
        val down = expectFailure {
            exec(
                files,
                ExtraBuildTools.GENERATE_IMAGE,
                """{"prompt":"x"}""",
                fetcher = ExtraImageFetcher {
                    throw java.io.IOException("connection reset")
                },
            )
        }
        assertTrue(down.contains("failed"))
        assertTrue(down.contains("Never claim an image was generated"))
        // Nothing was saved by the failures.
        assertFalse(File(files.root, "public").exists())
    }

    // ----------------------------------------------------------- plan

    @Test
    fun `plan records steps statuses and sink`() {
        val files = project()
        var sinkTitle: String? = null
        var sinkSteps: List<com.farid.websitebuilder.chat.ExtraPlanStep> =
            emptyList()
        val result = exec(
            files,
            ExtraBuildTools.PLAN,
            """{"title":"Build shop site","steps":[
                 {"text":"Scaffold index.html","status":"completed"},
                 {"text":"Write src/App.tsx","status":"in_progress"},
                 "Verify build"
               ]}""",
            planSink = { title, steps ->
                sinkTitle = title
                sinkSteps = steps
            },
        )
        assertTrue(result.contains("Plan recorded: Build shop site (3 steps)"))
        assertTrue(result.contains("1. [x] Scaffold index.html"))
        assertTrue(result.contains("2. [~] Write src/App.tsx"))
        assertTrue(result.contains("3. [ ] Verify build"))
        assertEquals("Build shop site", sinkTitle)
        assertEquals(3, sinkSteps.size)
        assertEquals("completed", sinkSteps[0].status)
        assertEquals("pending", sinkSteps[2].status)
    }

    @Test
    fun `plan validates steps`() {
        val files = project()
        expectFailure {
            exec(files, ExtraBuildTools.PLAN, """{"steps":[]}""")
        }
        expectFailure {
            exec(files, ExtraBuildTools.PLAN, """{"steps":["  "]}""")
        }
        expectFailure {
            exec(
                files,
                ExtraBuildTools.PLAN,
                """{"steps":[{"text":"a","status":"later"}]}""",
            )
        }
        val many = (1..21).joinToString(",") { "\"step $it\"" }
        expectFailure {
            exec(files, ExtraBuildTools.PLAN, """{"steps":[$many]}""")
        }
        // A throwing sink never fails the tool.
        val result = exec(
            files,
            ExtraBuildTools.PLAN,
            """{"steps":["only step"]}""",
            planSink = { _, _ -> throw RuntimeException("ui gone") },
        )
        assertTrue(result.contains("only step"))
    }
}

/** Website-build fixes: CRLF replace, analyze honesty, image URL. */
class ExtraBuildToolsBuildFixTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun project(): ProjectFiles =
        ProjectFiles(File(tmp.root, "project"))

    private fun exec(
        files: ProjectFiles,
        name: String,
        json: String,
        fetcher: ExtraImageFetcher = ExtraImageFetcher {
            throw ProjectFileException("no network in tests")
        },
    ): String = runBlocking {
        ExtraBuildTools.execute(
            files, name, Json.parse(json).asObject()!!,
            imageFetcher = fetcher, nowMs = 1_700_000_000_000L,
        )
    }

    @Test
    fun `multi replace matches lf snippet in crlf file`() {
        val files = project()
        File(files.root, "src").mkdirs()
        File(files.root, "src/App.tsx").writeText(
            "line one\r\nline two\r\n",
        )
        val result = exec(
            files,
            ExtraBuildTools.MULTI_REPLACE,
            """{"path":"src/App.tsx","replacements":[
                {"old_text":"line one\nline two",
                 "new_text":"line one\nline 2"}]}""",
        )
        assertTrue(result.contains("applied 1"))
        assertEquals(
            "line one\r\nline 2\r\n",
            File(files.root, "src/App.tsx").readText(),
        )
    }

    @Test
    fun `analyze sees tailwind cdn and invalid manifest`() {
        val files = project()
        files.write(
            "index.html",
            "<html><head><title>Shop</title>" +
                "<script src=\"https://cdn.tailwindcss.com\">" +
                "</script></head><body></body></html>",
        )
        files.write("package.json", "{not json")
        val result = exec(
            files, ExtraBuildTools.ANALYZE_PROJECT, "{}",
        )
        assertTrue(result, result.contains("Tailwind CSS"))
        assertTrue(result, result.contains("invalid/unreadable"))
        assertFalse(result.contains("package.json: none"))
    }

    @Test
    fun `plan schema advertises step statuses`() {
        val plan = ExtraBuildTools.toolDefs()
            .first { it.name == ExtraBuildTools.PLAN }
        assertTrue(plan.parametersJson.contains("in_progress"))
        assertTrue(plan.parametersJson.contains("completed"))
    }

    @Test
    fun `generated public image reference drops public prefix`() {
        val files = project()
        val png = ByteArray(2_048)
        byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        ).copyInto(png)
        val result = exec(
            files,
            ExtraBuildTools.GENERATE_IMAGE,
            """{"prompt":"hero","path":"public/generated/hero.png"}""",
            fetcher = ExtraImageFetcher { png },
        )
        assertTrue(result, result.contains("\"/generated/hero.png\""))
        assertFalse(
            result.contains("![generated image](public/"),
        )
    }
}
