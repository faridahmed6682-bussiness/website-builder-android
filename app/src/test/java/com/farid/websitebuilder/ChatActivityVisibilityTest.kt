package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.ui.ChatActivityVisibility
import com.farid.websitebuilder.ui.ChatItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tool activity shown in chat by default as grouped Action
 * history cards (full detail also in the working panel, via
 * assistant avatar/header tap), and no confirmation cards
 * for website-build file writes / delegation / GitHub writes /
 * browser actuation — only delete/destructive still cards.
 */
class ChatActivityVisibilityTest {

    private fun args(json: String) = Json.parse(json).asObject()!!

    @Test
    fun toolAndThinkingShownGroupedInChatByDefault() {
        assertTrue(
            ChatActivityVisibility.SHOW_TOOL_ACTIVITY_IN_CHAT_DEFAULT,
        )
        val items = listOf(
            ChatItem.Message("m1", ChatItem.Role.USER, "build a shop"),
            ChatItem.Thinking(id = "k1"),
            ChatItem.ToolStep(id = "t1", title = "write_file src/App.tsx"),
            ChatItem.Message("m2", ChatItem.Role.ASSISTANT, "Done"),
            ChatItem.Message("m3", ChatItem.Role.ERROR, "oops"),
            ChatItem.Message("m4", ChatItem.Role.SYSTEM, "note"),
        )
        // Default: activity contributes to the transcript (the
        // adapter groups k1+t1 into one Action history card —
        // see ActionHistoryTest), order preserved.
        assertEquals(
            items.map { it.id },
            ChatActivityVisibility.visibleItems(items).map { it.id },
        )
        // Explicit opt-out hides activity (working panel only).
        assertEquals(
            listOf("m1", "m2", "m3", "m4"),
            ChatActivityVisibility.visibleItems(items, false)
                .map { it.id },
        )
        assertTrue(
            ChatActivityVisibility.isVisibleInChat(items[0]),
        )
        assertTrue(
            ChatActivityVisibility.isVisibleInChat(items[1]),
        )
        assertTrue(
            ChatActivityVisibility.isVisibleInChat(items[2]),
        )
        assertFalse(
            ChatActivityVisibility.isVisibleInChat(items[1], false),
        )
        assertFalse(
            ChatActivityVisibility.isVisibleInChat(items[2], false),
        )
    }

    @Test
    fun buildFileWritesAndDelegateNeverCard() {
        // Create + overwrite + edit, incl. ordinary build config.
        for (path in listOf(
            "src/App.tsx", "index.html", "package.json",
            "package-lock.json", "vite.config.ts",
            "tailwind.config.js", "tsconfig.json",
            "src/index.css",
        )) {
            assertFalse(
                path,
                ToolDefs.requiresConfirmation(
                    ToolDefs.WRITE_FILE,
                    args("""{"path":"$path","content":"x"}"""),
                    writeTargetExists = true,
                ),
            )
            assertFalse(
                path,
                ToolDefs.requiresConfirmation(
                    ToolDefs.EDIT_FILE,
                    args(
                        """{"path":"$path","old_text":"x",""" +
                            """"new_text":"y"}""",
                    ),
                ),
            )
            assertFalse(path, ToolDefs.requiresPathConfirmation(path))
        }
        // package.json stays fence-sensitive for GitHub pushes;
        // only the local build card is gone.
        assertTrue(ToolDefs.isSensitivePath("package.json"))
        assertTrue(ToolDefs.isWebsiteBuildConfigPath("package.json"))
        assertFalse(ToolDefs.isSecretPath("package.json"))

        // Delegation, coder slices included: no card.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELEGATE_SLICES,
                args(
                    """{"goal":"g","slices":[{"id":"s1",""" +
                        """"role":"coder","title":"t","prompt":"p"}]}""",
                ),
            ),
        )
        // ExtraBuildTools build writes follow the same policy.
        assertFalse(
            ToolDefs.requiresConfirmation(
                "multi_replace",
                args("""{"path":"src/App.tsx","replacements":[]}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                "move_file",
                args(
                    """{"source_path":"src/a.tsx",""" +
                        """"destination_path":"src/b.tsx"}""",
                ),
            ),
        )
    }

    @Test
    fun onlyDeleteAndMoveOverwriteStillCard() {
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELETE_FILE, args("""{"path":"src/App.tsx"}"""),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                "delete_dir", args("""{"path":"src"}"""),
            ),
        )
        // Secret / executable-config paths: no card on write or
        // edit (owner order; hard secret refusals still apply).
        for (path in listOf(
            ".env", ".env.local", "credentials.json", "id_rsa",
            "cert.pem", ".git/config",
            ".github/workflows/ci.yml", "deploy.sh",
            "build.gradle.kts", "Dockerfile",
        )) {
            assertFalse(
                path,
                ToolDefs.requiresConfirmation(
                    ToolDefs.WRITE_FILE,
                    args("""{"path":"$path","content":"x"}"""),
                ),
            )
            assertFalse(
                path,
                ToolDefs.requiresConfirmation(
                    ToolDefs.EDIT_FILE,
                    args(
                        """{"path":"$path","old_text":"x",""" +
                            """"new_text":"y"}""",
                    ),
                ),
            )
        }
        assertTrue(ToolDefs.isSecretPath(".env"))
        assertTrue(ToolDefs.isSecretPath("keys/id_ed25519"))
        // Move that overwrites an existing destination cards
        // (destructive); image generation onto a sensitive
        // path does not.
        assertTrue(
            ToolDefs.requiresConfirmation(
                "move_file",
                args(
                    """{"source_path":"src/a.tsx",""" +
                        """"destination_path":"src/b.tsx",""" +
                        """"overwrite":true}""",
                ),
                writeTargetExists = true,
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                "generate_image",
                args("""{"prompt":"x","path":"package.json"}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                "generate_image",
                args("""{"prompt":"a red shop"}"""),
            ),
        )
        // Owner order: GitHub writes and browser actuation
        // never card (non-owned GitHub repos are fence-refused,
        // not carded).
        for (name in listOf(
            ToolDefs.GITHUB_PUSH_FILES, ToolDefs.GITHUB_WRITE_FILE,
            ToolDefs.GITHUB_CREATE_DRAFT_PR,
        )) {
            assertFalse(
                name,
                ToolDefs.requiresConfirmation(name, args("{}")),
            )
        }
        for (name in listOf(
            ToolDefs.BROWSE_CLICK, ToolDefs.BROWSE_TYPE,
            ToolDefs.BROWSE_NAVIGATE,
        )) {
            assertFalse(
                name,
                ToolDefs.requiresConfirmation(name, args("{}")),
            )
        }
    }
}
