package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.SliceState
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.connectors.ConnectorStatus
import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.PendingReplayDecision
import com.farid.websitebuilder.connectors.connectorDialogMayOpen
import com.farid.websitebuilder.connectors.pendingReplayDecision
import com.farid.websitebuilder.connectors.statusLineBn
import com.farid.websitebuilder.connectors.tryAcquireConnectorUiAction
import com.farid.websitebuilder.connectors.workflowOptInVisible
import com.farid.websitebuilder.ui.ActivityStep
import com.farid.websitebuilder.ui.PreviewFilePolicy
import com.farid.websitebuilder.ui.SideMenuSpace
import com.farid.websitebuilder.ui.WorkingTask
import com.farid.websitebuilder.ui.WorkingTaskStatus
import com.farid.websitebuilder.ui.activityProgressLabelBn
import com.farid.websitebuilder.ui.avatarFailureKey
import com.farid.websitebuilder.ui.buildSliceSubtitleBn
import com.farid.websitebuilder.ui.filesProtectedName
import com.farid.websitebuilder.ui.spacesAfterCreate
import com.farid.websitebuilder.ui.spacesAfterDelete
import com.farid.websitebuilder.ui.spacesAfterRename
import com.farid.websitebuilder.ui.stashAfterSave
import com.farid.websitebuilder.ui.stoppableSliceIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass-5 ui-rest (L11): pure decisions behind M1-M6 + cheap Lows.
 * View/WebView wiring still needs a device; these pin the logic
 * the M1/M3 defects lived in.
 */
class UiRestPass5Test {

    // ---- M3 trains label -------------------------------------------

    @Test
    fun `trains label is first in feed detail and survives the cap`() {
        val step = ActivityStep.fromSlice(
            SliceState(
                id = "s1",
                role = AgentRole.CODER,
                title = "কাজ",
                status = SliceStatus.RUNNING,
                detail = "x".repeat(5_000),
                trainsOnPrompts = true,
                batchId = "batch-1",
            ),
        )
        assertTrue(step.trainsOnPrompts)
        assertEquals("batch-1/s1", step.id)
        assertTrue(step.detail.startsWith(ActivityStep.TRAINS_LABEL_BN))
    }

    @Test
    fun `trains label is first in panel subtitle despite long detail`() {
        val subtitle = buildSliceSubtitleBn(
            agentLabel = "কোডার",
            toolLabel = "ফাইল লেখা",
            detail = "y".repeat(5_000),
            trainsOnPrompts = true,
            maxChars = 300,
        )
        assertTrue(subtitle.startsWith(ActivityStep.TRAINS_LABEL_BN))
        assertTrue(subtitle.length <= 301)
        val plain = buildSliceSubtitleBn(
            agentLabel = "কোডার",
            toolLabel = null,
            detail = "বিস্তারিত",
            trainsOnPrompts = false,
            maxChars = 300,
        )
        assertFalse(plain.contains(ActivityStep.TRAINS_LABEL_BN))
    }

    // ---- M6 stop snapshot ------------------------------------------

    @Test
    fun `stop-all snapshot is exactly the counted qualified ids`() {
        val tasks = listOf(
            WorkingTask("slice-b1/s1", "a", status = WorkingTaskStatus.RUNNING),
            WorkingTask("slice-b1/s2", "b", status = WorkingTaskStatus.QUEUED),
            WorkingTask("slice-b2/s1", "c", status = WorkingTaskStatus.DONE),
            WorkingTask("live-call", "d", status = WorkingTaskStatus.RUNNING),
            WorkingTask("tool-9", "e", status = WorkingTaskStatus.RUNNING),
        )
        assertEquals(listOf("b1/s1", "b1/s2"), stoppableSliceIds(tasks))
    }

    // ---- M1 pending replay gate ------------------------------------

    @Test
    fun `replay never races the live flow or clears its marker`() {
        // Render between marker write and save: client id does not
        // match yet, but the live flow may still land it.
        assertEquals(
            PendingReplayDecision.SKIP_FLOW_ACTIVE,
            pendingReplayDecision(
                flowActive = true, nowMs = 1_000L, retryAfterMs = 0L,
                clientIdMatchesMarker = false,
            ),
        )
        assertEquals(
            PendingReplayDecision.SKIP_FLOW_ACTIVE,
            pendingReplayDecision(
                flowActive = true, nowMs = 1_000L, retryAfterMs = 0L,
                clientIdMatchesMarker = true,
            ),
        )
    }

    @Test
    fun `replay backoff and save-not-landed decisions`() {
        assertEquals(
            PendingReplayDecision.SKIP_BACKOFF,
            pendingReplayDecision(
                flowActive = false, nowMs = 1_000L, retryAfterMs = 2_000L,
                clientIdMatchesMarker = true,
            ),
        )
        assertEquals(
            PendingReplayDecision.CLEAR_SAVE_NOT_LANDED,
            pendingReplayDecision(
                flowActive = false, nowMs = 3_000L, retryAfterMs = 2_000L,
                clientIdMatchesMarker = false,
            ),
        )
        assertEquals(
            PendingReplayDecision.REPLAY,
            pendingReplayDecision(
                flowActive = false, nowMs = 3_000L, retryAfterMs = 2_000L,
                clientIdMatchesMarker = true,
            ),
        )
    }

    // ---- M2 SW clear confirmation ----------------------------------

    @Test
    fun `only confirmed SW clear results mark a host cleared`() {
        assertTrue(PreviewFilePolicy.swClearConfirmed("\"none\""))
        assertTrue(PreviewFilePolicy.swClearConfirmed("\"cleared\""))
        assertFalse(PreviewFilePolicy.swClearConfirmed("\"pending\""))
        assertFalse(PreviewFilePolicy.swClearConfirmed("\"failed\""))
        assertFalse(PreviewFilePolicy.swClearConfirmed("null"))
        assertFalse(PreviewFilePolicy.swClearConfirmed(null))
        // The host-authored document re-queries before reporting.
        assertTrue(
            PreviewFilePolicy.SW_CLEAR_HTML.contains("getRegistrations"),
        )
        assertTrue(PreviewFilePolicy.SW_CLEAR_HTML.contains("caches.keys"))
        assertTrue(
            PreviewFilePolicy.OFFLINE_CSP.contains("worker-src 'none'"),
        )
    }

    // ---- L2 internet prefs prune -----------------------------------

    @Test
    fun `internet opt-in entries age out and legacy converts`() {
        val now = 1_800_000_000_000L
        val day = 24L * 60L * 60L * 1000L
        assertEquals(
            PreviewFilePolicy.InternetPrefAction.KEEP,
            PreviewFilePolicy.internetPrefAction(now - day, now),
        )
        assertEquals(
            PreviewFilePolicy.InternetPrefAction.REMOVE,
            PreviewFilePolicy.internetPrefAction(now - 181 * day, now),
        )
        assertEquals(
            PreviewFilePolicy.InternetPrefAction.REMOVE,
            PreviewFilePolicy.internetPrefAction(now + day, now),
        )
        assertEquals(
            PreviewFilePolicy.InternetPrefAction.CONVERT_TO_TIMESTAMP,
            PreviewFilePolicy.internetPrefAction(true, now),
        )
        assertEquals(
            PreviewFilePolicy.InternetPrefAction.REMOVE,
            PreviewFilePolicy.internetPrefAction(false, now),
        )
        assertEquals(
            PreviewFilePolicy.InternetPrefAction.REMOVE,
            PreviewFilePolicy.internetPrefAction("yes", now),
        )
    }

    // ---- L3 protected-name false positives -------------------------

    @Test
    fun `secret-shaped data files protected, site assets open`() {
        for (name in listOf(
            ".env", ".env.local", "foo.env", "token.json",
            "secrets.yaml", "credentials.json", "auth.json",
            "service-account.json", "private-key.txt", "server.key",
            "secret", "credentials",
        )) {
            assertTrue(name, filesProtectedName(name))
            assertTrue(name, PreviewFilePolicy.isProtectedRelativePath(name))
        }
        for (name in listOf(
            "secret.html", "token.js", "credentials.css",
            "secrets.js", "index.html", "app.js",
        )) {
            assertFalse(name, filesProtectedName(name))
            assertFalse(name, PreviewFilePolicy.isProtectedRelativePath(name))
        }
        // Directory named secret/ no longer blocks its site assets,
        // but a data-shaped secret inside it stays protected.
        assertFalse(
            PreviewFilePolicy.isProtectedRelativePath("secret/page.html"),
        )
        assertTrue(
            PreviewFilePolicy.isProtectedRelativePath("secret/token.json"),
        )
        assertTrue(
            PreviewFilePolicy.isProtectedRelativePath(".git/config"),
        )
    }

    // ---- M5 stash after save ---------------------------------------

    @Test
    fun `save completion preserves a newer stashed draft`() {
        // Newer draft typed during the write, stashed on switch:
        // preserved, re-baselined onto the saved content.
        assertEquals(
            "saved" to "newer",
            stashAfterSave("original" to "newer", "saved"),
        )
        // Stash holds exactly what was saved: nothing left to keep.
        assertNull(stashAfterSave("original" to "saved", "saved"))
        assertNull(stashAfterSave(null, "saved"))
    }

    // ---- L8 header + grapheme cap ----------------------------------

    @Test
    fun `header mentions cancelled even when some rows finished`() {
        val label = activityProgressLabelBn(
            done = 2, total = 5, running = false, failed = 1, cancelled = 2,
        )
        assertTrue(label.contains("1 failed"))
        assertTrue(label.contains("2 cancelled"))
        assertEquals(
            "",
            activityProgressLabelBn(0, 0, running = false, failed = 0, cancelled = 0),
        )
    }

    @Test
    fun `cap does not split a Bengali grapheme cluster`() {
        // ক্ষ = ক + virama + ষ (one cluster, 3 chars).
        val cluster = "ক্ষ"
        val text = cluster.repeat(10)
        val capped = ActivityStep.capText(text, 7)
        assertTrue(capped.endsWith("…"))
        val body = capped.dropLast(1)
        assertEquals(0, body.length % cluster.length)
        assertEquals("abc", ActivityStep.capText("abc", 10))
    }

    // ---- L4/L5/L11 connectors --------------------------------------

    @Test
    fun `workflow opt-in visibility and granted badge`() {
        assertTrue(workflowOptInVisible(true, true, listOf("repo")))
        assertFalse(
            workflowOptInVisible(true, true, listOf("repo", "workflow")),
        )
        assertFalse(workflowOptInVisible(true, false, emptyList()))
        assertFalse(workflowOptInVisible(false, true, emptyList()))

        val line = statusLineBn(
            def = Connectors.GITHUB,
            status = ConnectorStatus(
                connectorId = "github",
                connected = true,
                accountLabel = "octo",
                verified = true,
                grantedScopes = listOf("repo", "read:user", "workflow"),
            ),
            needsConfig = false,
            gitHubClientIdSet = true,
        )
        assertTrue(line.contains("workflow permission granted"))
    }

    @Test
    fun `in-flight and dialog guards survive rerender twins`() {
        val inFlight = mutableSetOf<String>()
        assertTrue(tryAcquireConnectorUiAction(inFlight, "verify:github"))
        assertFalse(tryAcquireConnectorUiAction(inFlight, "verify:github"))
        inFlight.remove("verify:github")
        assertTrue(tryAcquireConnectorUiAction(inFlight, "verify:github"))

        val opened = mutableMapOf<String, Long>()
        assertTrue(connectorDialogMayOpen(opened, "connect:github", 1_000L))
        assertFalse(connectorDialogMayOpen(opened, "connect:github", 1_500L))
        assertTrue(connectorDialogMayOpen(opened, "connect:github", 3_000L))
        assertTrue(connectorDialogMayOpen(opened, "connect:gmail", 1_500L))
    }

    // ---- L7 side-menu cache mutations ------------------------------

    @Test
    fun `space cache mutations are synchronous and sorted`() {
        val a = SideMenuSpace("a", "A", updatedAtMs = 10L)
        val b = SideMenuSpace("b", "B", updatedAtMs = 20L)
        assertEquals(listOf(b, a), spacesAfterCreate(listOf(a), b))
        val renamed = a.copy(name = "A2", updatedAtMs = 30L)
        assertEquals(
            listOf(renamed, b),
            spacesAfterRename(listOf(b, a), renamed),
        )
        assertEquals(listOf(b), spacesAfterDelete(listOf(b, a), "a"))
    }

    // ---- L9 avatar failure identity --------------------------------

    @Test
    fun `avatar failure key changes on re-import`() {
        assertNull(avatarFailureKey(null, 5L))
        assertNull(avatarFailureKey("", 5L))
        assertEquals(
            avatarFailureKey("/x/agent_avatar.jpg", 5L),
            avatarFailureKey("/x/agent_avatar.jpg", 5L),
        )
        assertFalse(
            avatarFailureKey("/x/agent_avatar.jpg", 5L) ==
                avatarFailureKey("/x/agent_avatar.jpg", 6L),
        )
    }
}
