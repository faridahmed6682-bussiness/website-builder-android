package com.farid.websitebuilder.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import com.farid.websitebuilder.chat.ChatSync
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.Prefs
import com.farid.websitebuilder.core.Session
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rich drawer side menu (programmatic Views, no layout XML, no new
 * dependency — same style as connectors/ConnectorsUi.kt).
 *
 * Layout, top to bottom:
 *  - brand header (Website Builder) + search field. Search filters the
 *    spaces list and the side-chat list live (title / preview / space
 *    name / description, case-insensitive).
 *  - Connectors row → [SideMenuCallbacks.onOpenConnectors] (the host
 *    selects its connectors tab).
 *  - Usage row → [SideMenuCallbacks.onOpenUsage], or [UsageUi]
 *    directly when unwired (per-key + total API usage/remaining).
 *  - Spaces / Projects: persisted locally by
 *    [SpaceStore] (SharedPreferences + JSON via core/Json). Tap selects
 *    a space (persisted) and filters the chat list to chats whose
 *    `Session.projectId` equals the space id; "All chats" clears the
 *    filter. Long-press: open / rename / delete. "Create a new
 *    space" opens a create dialog (name + optional description,
 *    blank/duplicate names refused inline).
 *  - Channels: a WhatsApp row showing the honest connection
 *    state from [whatsAppStatusProvider] / [SideMenuView.setWhatsAppStatus]
 *    (last server-confirmed pairing record; default NOT_CONNECTED).
 *    Tap → [SideMenuCallbacks.onWhatsApp] (host opens the one-click
 *    pairing dialog, connectors/WhatsAppPairing.kt); without a hook
 *    it explains the not-connected state in a dialog.
 *  - Side chats: sessions from [SessionStore.listSessions]
 *    (or [sessionsProvider] when the host merges its own UI cache),
 *    newest first, running chats marked, current chat highlighted
 *    ([currentSessionIdProvider], default `Prefs.activeSessionId`).
 *    Long-press deletes only when the host supplies
 *    [SideMenuCallbacks.onDeleteChat]. "Start a new chat" row below.
 *  - Bottom bar, always visible: settings gear (left) +
 *    new-chat compose pill (right). New chat receives the selected
 *    space (or null) so the host can create the session inside it.
 *
 * 360px-safe: designed for the existing 280dp drawer panel; every row
 * is one ellipsised title + one ellipsised subtitle, touch targets
 * ≥48dp, the middle sections scroll while search and the bottom bar
 * stay pinned.
 *
 * Host wiring (coordinator — MainActivity is not edited by this file):
 * ```
 * private lateinit var sideMenu: SideMenuView
 * // in onCreate, AFTER setupDrawer() (install replaces the panel's
 * // old children: btnNewChat / rvSessions / tvDrawerEmpty / footer):
 * sideMenu = SideMenu.installInto(
 *     findViewById(R.id.drawerPanel),
 *     SideMenuCallbacks(
 *         onOpenConnectors = {
 *             drawer.closeDrawer(Gravity.START)
 *             tabLayout.getTabAt(TAB_CONNECTORS)?.select()
 *         },
 *         onOpenSpace = { space -> /* optional: toast / filter already done */ },
 *         onSpaceCreated = { space -> /* optional */ },
 *         onWhatsApp = { /* open channel setup when it exists */ },
 *         onOpenChat = { session ->
 *             selectSession(session.id, closeDrawer = true)
 *             tabLayout.getTabAt(TAB_CHAT)?.select()
 *         },
 *         onNewChat = { space -> newSession() /* space?.id -> projectId */ },
 *         onSettings = { tabLayout.getTabAt(TAB_KEYS)?.select() },
 *         onDeleteChat = { session, done -> /* delete, then done(outcome) */ },
 *     ),
 * )
 * ```
 * Required host adjustments when installing (old drawer ids are gone):
 *  - `refreshDrawerEmpty()` must become a no-op (it lookups
 *    R.id.tvDrawerEmpty, which no longer exists after install);
 *    btnNewChat / rvSessions wiring in setupDrawer() is dead but
 *    harmless as long as it runs before install.
 *  - Empty chats created only in the host UI cache are not in
 *    SessionStore yet, so pass `sessionsProvider` merging the host
 *    list with SessionStore.listSessions() (distinctBy id) if those
 *    must show immediately; otherwise they appear after the first turn.
 *  - For a new chat inside a space, create the session with
 *    `SessionStore.createSession(projectId = space?.id)` (or stamp
 *    projectId on upsert) so the space filter/count can see it.
 *
 * Then call `sideMenu.refresh()` when sessions change (drawer open,
 * sessions-changed broadcast, after new/delete) and
 * `sideMenu.setCurrentSessionId(currentSessionId)` after selection
 * changes made outside the menu. Pass an Activity context: the create /
 * rename / confirm dialogs need one.
 */

/** One locally persisted space/project shown in the side menu. */
data class SideMenuSpace(
    val id: String,
    val name: String,
    val description: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/** Honest WhatsApp channel state; the app has no integration yet. */
enum class WhatsAppStatus {
    NOT_CONNECTED,
    CONNECTING,
    CONNECTED,
    UNAVAILABLE,
}

/**
 * Host hooks. Every hook is nullable: an unwired row says so honestly
 * (toast/dialog) instead of silently doing nothing or faking success.
 */
data class SideMenuCallbacks(
    /** Open the connectors tab. */
    val onOpenConnectors: (() -> Unit)? = null,
    /**
     * Open the Usage dashboard. Null = the menu opens
     * [UsageUi] itself, so the row is reachable with no host
     * wiring; wire this only to close the drawer first or to
     * route elsewhere.
     */
    val onOpenUsage: (() -> Unit)? = null,
    /**
     * Open the current project's export/versions/deploy menu
     * (ProjectExportUi: share/save ZIP, version snapshots,
     * GitHub Pages / Render deploy). Null = row says so honestly.
     */
    val onOpenProject: (() -> Unit)? = null,
    /** Open Broadcast compare (features/FeaturesUi dialog). */
    val onOpenBroadcast: (() -> Unit)? = null,
    /** Open Notes (features/FeaturesUi dialog). */
    val onOpenNotes: (() -> Unit)? = null,
    /** Open Encrypted backup (features/FeaturesUi dialog). */
    val onOpenBackup: (() -> Unit)? = null,
    /** Open Biometric/PIN Privacy Lock dialog. */
    val onOpenPrivacyLock: (() -> Unit)? = null,
    /** Open Accounts (features/FeaturesUi dialog). */
    val onOpenAccounts: (() -> Unit)? = null,
    /** Open Theme picker (Light / Dark / System). */
    val onOpenTheme: (() -> Unit)? = null,
    /** A space row was tapped (selection + chat filter already applied). */
    val onOpenSpace: ((SideMenuSpace) -> Unit)? = null,
    /** A space was just created via the dialog (already persisted+selected). */
    val onSpaceCreated: ((SideMenuSpace) -> Unit)? = null,
    /** A space was deleted (its chats are NOT deleted). */
    val onSpaceDeleted: ((SideMenuSpace) -> Unit)? = null,
    /** WhatsApp row tapped (open channel setup / status screen). */
    val onWhatsApp: (() -> Unit)? = null,
    /** A side-chat row was tapped. */
    val onOpenChat: ((Session) -> Unit)? = null,
    /** New chat requested; argument is the selected space, if any. */
    val onNewChat: ((SideMenuSpace?) -> Unit)? = null,
    /** Settings gear tapped. */
    val onSettings: (() -> Unit)? = null,
    /**
     * Delete a chat (host owns SessionStore + its UI cache). The
     * host reports the DEFINITIVE outcome via the callback (parity
     * UI H3): ownership check + local delete must have resolved
     * before the menu may toast success. Null = no delete
     * affordance on long-press.
     */
    val onDeleteChat: ((Session, (DeleteChatOutcome) -> Unit) -> Unit)? = null,
)

/** Definitive result of a host chat delete (parity UI H3). */
enum class DeleteChatOutcome {
    /** Ownership proven and the chat deleted locally. */
    DELETED,
    /** Chat belongs to another account; nothing was touched. */
    REFUSED_OWNERSHIP,
    /** Delete did not land; tombstone kept for launch retry. */
    FAILED,
}

/**
 * Spaces persistence: one JSON array + selected id in SharedPreferences
 * (`side_menu` file), serialised with the pure core [Json] so the codec
 * is JVM-testable. Holds names/descriptions only — never secrets.
 * A corrupt value reads as an empty list; the menu must always open.
 *
 * Account-scoped (parity UI H2): keys carry the signed-in account's
 * owner hash (or "local" signed out), resolved per call so an
 * account switch on the same store instance re-scopes immediately —
 * one account's space names/descriptions/selection never show under
 * another. Pre-scoping legacy keys are claimed once by the account
 * active at first read after the update, then removed.
 *
 * Mutations refuse unreadable data (parity UI H1): a corrupt or
 * oversized stored value, or one whose decode would drop rows, is
 * never re-encoded over — create/rename/delete return failure and
 * the raw value stays intact for recovery.
 */
class SpaceStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
    // Shared across instances: create() makes a new store per call,
    // a per-instance lock let concurrent instances lose spaces.
    private val lock: Any get() = SHARED_LOCK

    /** Owner-scoped key suffix for the account active right now. */
    private fun ownerSuffix(): String =
        ChatSync.currentOwnerHashOrNull()
            ?.takeIf { it.isNotBlank() } ?: "local"

    private fun spacesKey(): String = KEY_SPACES + "_" + ownerSuffix()
    private fun selectedKey(): String =
        KEY_SELECTED_SPACE + "_" + ownerSuffix()

    /**
     * One-time claim of the pre-scoping legacy keys by the current
     * account (call under [lock]). Only when this account has no
     * scoped value yet; the legacy keys are removed either way once
     * claimed, so they cannot leak to the next account afterwards.
     */
    private fun claimLegacyLocked() {
        val legacySpaces = prefs.getString(KEY_SPACES, null)
        val legacySelected = prefs.getString(KEY_SELECTED_SPACE, null)
        if (legacySpaces == null && legacySelected == null) return
        val editor = prefs.edit()
        if (legacySpaces != null &&
            !prefs.contains(spacesKey())
        ) {
            editor.putString(spacesKey(), legacySpaces)
        }
        if (legacySelected != null &&
            !prefs.contains(selectedKey())
        ) {
            editor.putString(selectedKey(), legacySelected)
        }
        editor.remove(KEY_SPACES).remove(KEY_SELECTED_SPACE)
        editor.commit()
    }

    /** Raw stored JSON for the current account (claims legacy). */
    private fun rawSpacesLocked(): String? {
        claimLegacyLocked()
        return prefs.getString(spacesKey(), null)
    }

    /**
     * Spaces for a mutation, or null when the stored value is
     * unreadable / would lose rows on re-encode (H1): the caller
     * must refuse instead of overwriting it with a reduced list.
     */
    private fun mutableSpacesLocked(): List<SideMenuSpace>? =
        decodeSpacesStrict(rawSpacesLocked())

    /** All spaces, most recently updated first. */
    fun listSpaces(): List<SideMenuSpace> = synchronized(lock) {
        decodeSpaces(rawSpacesLocked())
            .sortedByDescending { it.updatedAtMs }
    }

    fun getSpace(spaceId: String): SideMenuSpace? =
        listSpaces().firstOrNull { it.id == spaceId }

    /**
     * Create + persist a space and select it. Returns null (nothing
     * written) for a blank name or a case-insensitive duplicate name.
     */
    fun createSpace(name: String, description: String = ""): SideMenuSpace? =
        synchronized(lock) {
            val cleanName = name.trim().take(MAX_NAME_CHARS)
            if (cleanName.isBlank()) return null
            // H1: unreadable store or the shared cap — refuse
            // honestly instead of creating a space decode drops.
            val existing = mutableSpacesLocked() ?: return null
            if (existing.size >= MAX_SPACES) return null
            if (existing.any { it.name.equals(cleanName, ignoreCase = true) }) {
                return null
            }
            val now = System.currentTimeMillis()
            val space = SideMenuSpace(
                id = "space-" + UUID.randomUUID().toString(),
                name = cleanName,
                description = description.trim().take(MAX_DESCRIPTION_CHARS),
                createdAtMs = now,
                updatedAtMs = now,
            )
            // One editor + commit: create+select land together.
            // Pass-4 L8: a failed commit is a failed create, not a
            // success toast for a space that vanishes on refresh.
            val committed = prefs.edit()
                .putString(spacesKey(), encodeSpaces(existing + space))
                .putString(selectedKey(), space.id)
                .commit()
            if (committed) space else null
        }

    /** Rename (and optionally re-describe). Null on blank/duplicate/missing. */
    fun renameSpace(
        spaceId: String,
        name: String,
        description: String? = null,
    ): SideMenuSpace? = synchronized(lock) {
        val cleanName = name.trim().take(MAX_NAME_CHARS)
        if (cleanName.isBlank()) return null
        val existing = mutableSpacesLocked() ?: return null
        if (existing.any {
                it.id != spaceId && it.name.equals(cleanName, ignoreCase = true)
            }
        ) {
            return null
        }
        val current = existing.firstOrNull { it.id == spaceId } ?: return null
        val updated = current.copy(
            name = cleanName,
            description = description?.trim()?.take(MAX_DESCRIPTION_CHARS)
                ?: current.description,
            updatedAtMs = System.currentTimeMillis(),
        )
        val committed = prefs.edit()
            .putString(
                spacesKey(),
                encodeSpaces(existing.map { if (it.id == spaceId) updated else it }),
            )
            .commit()
        if (committed) updated else null
    }

    /** Delete the space row only; chats keep their projectId. */
    fun deleteSpace(spaceId: String): Boolean = synchronized(lock) {
        val existing = mutableSpacesLocked() ?: return false
        if (existing.none { it.id == spaceId }) return false
        val editor = prefs.edit().putString(
            spacesKey(),
            encodeSpaces(existing.filterNot { it.id == spaceId }),
        )
        if (prefs.getString(selectedKey(), null) == spaceId) {
            editor.remove(selectedKey())
        }
        editor.commit()
    }

    /** Selected space id, or null for "all chats". Stale ids read as null. */
    fun selectedSpaceId(): String? = spacesAndSelected().second

    /**
     * Spaces + selected id from ONE decode (pass-4 L8: refresh
     * previously decoded the full JSON twice per load).
     */
    fun spacesAndSelected(): Pair<List<SideMenuSpace>, String?> =
        synchronized(lock) {
            val spaces = decodeSpaces(rawSpacesLocked())
                .sortedByDescending { it.updatedAtMs }
            val selected = prefs.getString(selectedKey(), null)
                ?.takeIf { it.isNotBlank() }
                ?.takeIf { candidate -> spaces.any { it.id == candidate } }
            spaces to selected
        }

    fun selectedSpace(): SideMenuSpace? =
        selectedSpaceId()?.let { getSpace(it) }

    /** Persist the selection; null clears it ("All chats"). */
    fun selectSpace(spaceId: String?) = synchronized(lock) {
        claimLegacyLocked()
        val editor = prefs.edit()
        if (spaceId.isNullOrBlank()) {
            editor.remove(selectedKey())
        } else {
            editor.putString(selectedKey(), spaceId)
        }
        // Pass-5 L7: commit, not apply — selection must not be
        // lost to process death right after the tap. The value is
        // tiny; create/rename/delete already commit.
        editor.commit()
        Unit
    }

    companion object {
        private val SHARED_LOCK = Any()
        private const val PREFS_FILE = "side_menu"
        private const val KEY_SPACES = "spaces_json"
        private const val KEY_SELECTED_SPACE = "selected_space_id"
        /** Shared create/decode cap (H1): one limit, both sides. */
        const val MAX_SPACES = 200
        const val MAX_NAME_CHARS = 60
        const val MAX_DESCRIPTION_CHARS = 140
    }
}

/** Pure codec (core/Json only) so it runs in JVM unit tests. */
internal fun encodeSpaces(spaces: List<SideMenuSpace>): String =
    Json.stringify(
        spaces.map { space ->
            linkedMapOf<String, Any?>(
                "id" to space.id,
                "name" to space.name,
                "description" to space.description,
                "createdAtMs" to space.createdAtMs,
                "updatedAtMs" to space.updatedAtMs,
            )
        }
    )

internal fun decodeSpaces(json: String?): List<SideMenuSpace> {
    // Cap everything: tampered/restored prefs must not OOM or flood
    // the drawer with unbounded rows parsed on the main thread.
    if (json != null && json.length > MAX_SPACES_JSON_CHARS) {
        return emptyList()
    }
    val array = Json.parseOrNull(json)?.asArray() ?: return emptyList()
    return array.items.take(SpaceStore.MAX_SPACES).mapNotNull { item ->
        val id = item.optString("id").trim().take(128)
            .takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val name = item.optString("name").trim()
            .take(SpaceStore.MAX_NAME_CHARS)
            .takeIf { it.isNotBlank() } ?: return@mapNotNull null
        SideMenuSpace(
            id = id,
            name = name,
            description = item.optString("description").trim()
                .take(SpaceStore.MAX_DESCRIPTION_CHARS),
            createdAtMs = item.optLong("createdAtMs"),
            updatedAtMs = item.optLong("updatedAtMs"),
        )
    }.distinctBy { it.id }
        .distinctBy { it.name.lowercase(Locale.ROOT) }
}

private const val MAX_SPACES_JSON_CHARS = 512_000

/**
 * Strict decode for mutations (parity UI H1): null when [json] is
 * present but unreadable, oversized, over the space cap, or holds
 * any row the lenient [decodeSpaces] would drop/truncate/merge —
 * re-encoding such a list would permanently delete those spaces.
 * Absent/blank reads as a genuinely empty store.
 */
internal fun decodeSpacesStrict(json: String?): List<SideMenuSpace>? {
    if (json.isNullOrBlank()) return emptyList()
    if (json.length > MAX_SPACES_JSON_CHARS) return null
    val array = Json.parseOrNull(json)?.asArray() ?: return null
    if (array.items.size > SpaceStore.MAX_SPACES) return null
    val decoded = array.items.map { item ->
        val rawId = item.optString("id")
        val rawName = item.optString("name")
        val rawDescription = item.optString("description")
        val id = rawId.trim()
        val name = rawName.trim()
        val description = rawDescription.trim()
        // Any row decodeSpaces would drop or cut makes the whole
        // store unreadable for mutation purposes.
        if (id.isBlank() || id.length > 128 ||
            name.isBlank() ||
            name.length > SpaceStore.MAX_NAME_CHARS ||
            description.length > SpaceStore.MAX_DESCRIPTION_CHARS
        ) {
            return null
        }
        SideMenuSpace(
            id = id,
            name = name,
            description = description,
            createdAtMs = item.optLong("createdAtMs"),
            updatedAtMs = item.optLong("updatedAtMs"),
        )
    }
    if (decoded.distinctBy { it.id }.size != decoded.size) return null
    if (decoded.distinctBy { it.name.lowercase(Locale.ROOT) }.size !=
        decoded.size
    ) {
        return null
    }
    return decoded
}

/** Entry points for the host activity. */
object SideMenu {

    /**
     * Threading contract: [sessionsProvider] is invoked on a
     * background refresh thread (pass-3 M5) — it must be thread-safe
     * and must not touch UI; return a snapshot list. The other two
     * providers are invoked on the main thread during render and
     * must be cheap. [SideMenuView.refresh] itself is main-thread.
     */
    fun create(
        context: Context,
        callbacks: SideMenuCallbacks = SideMenuCallbacks(),
        sessionStore: SessionStore = SessionStore(context),
        spaceStore: SpaceStore = SpaceStore(context),
        sessionsProvider: (() -> List<Session>)? = null,
        currentSessionIdProvider: (() -> String?)? = null,
        whatsAppStatusProvider: (() -> WhatsAppStatus)? = null,
    ): SideMenuView = SideMenuView(
        context = context,
        callbacks = callbacks,
        sessionStore = sessionStore,
        spaceStore = spaceStore,
        sessionsProvider = sessionsProvider,
        currentSessionIdProvider = currentSessionIdProvider,
        whatsAppStatusProvider = whatsAppStatusProvider,
    )

    /**
     * Replace [drawerPanel]'s children with the side menu (the panel
     * keeps its own width/gravity/background from the layout; its
     * padding is zeroed because the menu pads itself). Call AFTER any
     * host code that looks up the panel's old child ids.
     */
    fun installInto(
        drawerPanel: ViewGroup,
        callbacks: SideMenuCallbacks = SideMenuCallbacks(),
        sessionStore: SessionStore = SessionStore(drawerPanel.context),
        spaceStore: SpaceStore = SpaceStore(drawerPanel.context),
        sessionsProvider: (() -> List<Session>)? = null,
        currentSessionIdProvider: (() -> String?)? = null,
        whatsAppStatusProvider: (() -> WhatsAppStatus)? = null,
    ): SideMenuView {
        val menu = create(
            context = drawerPanel.context,
            callbacks = callbacks,
            sessionStore = sessionStore,
            spaceStore = spaceStore,
            sessionsProvider = sessionsProvider,
            currentSessionIdProvider = currentSessionIdProvider,
            whatsAppStatusProvider = whatsAppStatusProvider,
        )
        drawerPanel.removeAllViews()
        drawerPanel.setPadding(0, 0, 0, 0)
        drawerPanel.addView(
            menu,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        return menu
    }
}

/**
 * The side-menu view itself. Construct via [SideMenu.create] /
 * [SideMenu.installInto]. Call [refresh] whenever sessions, spaces or
 * the WhatsApp state may have changed outside the menu.
 */
class SideMenuView(
    context: Context,
    private val callbacks: SideMenuCallbacks = SideMenuCallbacks(),
    private val sessionStore: SessionStore = SessionStore(context),
    private val spaceStore: SpaceStore = SpaceStore(context),
    private val sessionsProvider: (() -> List<Session>)? = null,
    private val currentSessionIdProvider: (() -> String?)? = null,
    private val whatsAppStatusProvider: (() -> WhatsAppStatus)? = null,
) : LinearLayout(context) {

    private var query: String = ""
    private var spaces: List<SideMenuSpace> = emptyList()
    private var sessions: List<Session> = emptyList()
    private var sessionsLoadFailed: Boolean = false
    private var currentSessionIdOverride: String? = null
    private var whatsAppStatusOverride: WhatsAppStatus? = null
    private var whatsAppDetail: String = ""
    private var cachedSelectedSpaceId: String? = null
    private val refreshGeneration = AtomicInteger(0)
    // Conflated single-thread refresh (pass-3 M5): rapid refresh()
    // calls coalesce into at most one running load + one pending
    // re-run instead of spawning an unbounded raw Thread per call.
    private val refreshLock = Any()
    private var refreshExecutor: ExecutorService? = null
    private var refreshRunning = false
    private var refreshPending = false
    private var menuDetached = false
    private var chatRowLimit = MAX_CHAT_ROWS
    /** Chat ids with a delete in flight (parity UI H3 re-entry). */
    private val pendingDeleteChatIds = mutableSetOf<String>()
    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearchRender: Runnable? = null

    // Palette from res/values/colors.xml (+ values-night twin), resolved
    // once per view creation so light/dark both work. Never hard-code
    // hex here: the old dark-only constants made the drawer unreadable
    // in light mode.
    private fun themeColor(resId: Int): Int =
        ContextCompat.getColor(context, resId)

    private val COLOR_PRIMARY: Int = themeColor(R.color.primary)
    // Pressed compose pill: on_primary_container is darker than primary
    // in light mode and lighter in dark mode, readable with on_primary.
    private val COLOR_PRIMARY_PRESSED: Int =
        themeColor(R.color.on_primary_container)
    private val COLOR_ON_PRIMARY: Int = themeColor(R.color.on_primary)
    private val COLOR_PRIMARY_CONTAINER: Int =
        themeColor(R.color.primary_container)
    private val COLOR_ON_PRIMARY_CONTAINER: Int =
        themeColor(R.color.on_primary_container)
    private val COLOR_TERTIARY_CONTAINER: Int =
        themeColor(R.color.tertiary_container)
    private val COLOR_SURFACE: Int = themeColor(R.color.surface)
    private val COLOR_SURFACE_CONTAINER: Int =
        themeColor(R.color.surface_container)
    private val COLOR_SURFACE_CONTAINER_HIGH: Int =
        themeColor(R.color.surface_container_high)
    private val COLOR_DIVIDER: Int = themeColor(R.color.divider)
    private val COLOR_TEXT_PRIMARY: Int = themeColor(R.color.text_primary)
    private val COLOR_TEXT_SECONDARY: Int =
        themeColor(R.color.text_secondary)
    private val COLOR_TEXT_HINT: Int = themeColor(R.color.text_hint)
    private val COLOR_SUCCESS: Int = themeColor(R.color.success)
    private val COLOR_WARNING: Int = themeColor(R.color.warning)
    private val COLOR_ERROR: Int = themeColor(R.color.error)
    // Glyph on the container-coloured space tiles: flips with the mode
    // (dark indigo on pale tiles in light, pale on deep tiles in dark).
    private val COLOR_ON_TILE: Int =
        themeColor(R.color.on_primary_container)
    // WhatsApp tile: tertiary green + its on-colour, so the glyph stays
    // readable when tertiary lightens in dark mode.
    private val COLOR_WHATSAPP_TILE: Int = themeColor(R.color.tertiary)
    private val COLOR_ON_WHATSAPP_TILE: Int =
        themeColor(R.color.on_tertiary)
    private val COLOR_SPACE_TILE_BLUE: Int =
        themeColor(R.color.info_container)
    private val COLOR_SPACE_TILE_AMBER: Int =
        themeColor(R.color.warning_container)
    private val COLOR_SPACE_TILE_ROSE: Int =
        themeColor(R.color.error_container)

    private val searchInput: EditText
    private val clearSearchButton: TextView
    private val scrollContent: LinearLayout
    private var connectorsRow: View? = null
    private var usageRow: View? = null
    private var projectRow: View? = null
    private var broadcastRow: View? = null
    private var compareRow: View? = null
    private var notesRow: View? = null
    private var backupRow: View? = null
    private var accountsRow: View? = null
    private var themesRow: View? = null

    init {
        orientation = VERTICAL
        setBackgroundColor(COLOR_SURFACE)

        // ---- Brand header ---------------------------------------------
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(14), dp(14), dp(14), dp(4))
        }
        header.addView(
            tileView(
                glyph = "</>",
                glyphSizeSp = 13f,
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(COLOR_PRIMARY_CONTAINER, COLOR_TERTIARY_CONTAINER),
                ).apply { cornerRadius = dp(11).toFloat() },
                glyphColor = COLOR_ON_PRIMARY_CONTAINER,
                sizeDp = 40,
            )
        )
        val brandText = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        brandText.addView(
            label("Website Builder", 17f, COLOR_TEXT_PRIMARY, bold = true)
        )
        brandText.addView(
            label(
                "Just describe it — your site will be built",
                11f,
                COLOR_TEXT_SECONDARY,
            )
        )
        header.addView(
            brandText,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(10), 0, 0, 0)
            },
        )
        addView(header, matchWrap())

        // ---- Search ----------------------------------------------------
        val searchRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(COLOR_SURFACE_CONTAINER, radiusDp = 12)
            setPaddingRelative(dp(12), 0, dp(4), 0)
            minimumHeight = dp(48)
        }
        searchRow.addView(
            label("⌕", 18f, COLOR_TEXT_HINT).apply {
                contentDescription = null
            }
        )
        searchInput = EditText(context).apply {
            hint = "Search chats and spaces…"
            setHintTextColor(COLOR_TEXT_HINT)
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 14f
            background = null
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPaddingRelative(dp(8), dp(10), dp(4), dp(10))
            contentDescription = "Search chats and spaces"
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int,
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim()?.lowercase(Locale.ROOT)
                        .orEmpty()
                    clearSearchButton.visibility =
                        if (query.isEmpty()) GONE else VISIBLE
                    chatRowLimit = MAX_CHAT_ROWS
                    // Debounce: rebuilding every row per keystroke
                    // lagged typing with a few hundred chats.
                    pendingSearchRender?.let { searchHandler.removeCallbacks(it) }
                    val render = Runnable { renderSections() }
                    pendingSearchRender = render
                    searchHandler.postDelayed(render, 150L)
                }
            })
        }
        searchRow.addView(
            searchInput,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        clearSearchButton = label("✕", 15f, COLOR_TEXT_SECONDARY).apply {
            gravity = Gravity.CENTER
            visibility = GONE
            contentDescription = "Clear search"
            background = pressedBackground(radiusDp = 20)
            isClickable = true
            isFocusable = true
            setOnClickListener { clearSearch() }
        }
        searchRow.addView(
            clearSearchButton,
            LayoutParams(dp(48), dp(48)),
        )
        addView(
            searchRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(12), dp(10), dp(12), dp(6)) },
        )

        // ---- Connectors row (pinned under search) ----------------------
        val connectors = actionRow(
            glyph = "🔌",
            glyphBackground = rounded(COLOR_PRIMARY_CONTAINER, 10),
            title = "Connectors",
            subtitle = "Connect GitHub, Gmail, Drive and more",
            trailing = "›",
            selected = false,
        ) {
            val hook = callbacks.onOpenConnectors
            if (hook != null) {
                hook()
            } else {
                toast("The Connectors page is not linked to this menu yet.")
            }
        }
        connectorsRow = connectors
        addView(
            connectors,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(8), dp(2), dp(8), dp(2)) },
        )

        // ---- Usage row (pinned under Connectors) -----------------------
        // Per-key + total API usage/remaining (UsageUi). Unwired hosts
        // still reach it: the menu opens the dashboard itself.
        val usage = actionRow(
            glyph = "📊",
            glyphBackground = rounded(COLOR_TERTIARY_CONTAINER, 10),
            title = "Usage",
            subtitle = "API usage and remaining limit, per key",
            trailing = "›",
            selected = false,
        ) {
            val hook = callbacks.onOpenUsage
            if (hook != null) {
                hook()
            } else {
                UsageUi.show(context)
            }
        }
        usageRow = usage
        addView(
            usage,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(8), dp(2), dp(8), dp(2)) },
        )

        // ---- Project row (pinned under Usage) --------------------------
        // Current chat's project: share/save ZIP, version
        // snapshots (save/restore/delete), deploy
        // (ProjectExportUi, wired by MainActivity).
        val project = actionRow(
            glyph = "🗂",
            glyphBackground = rounded(COLOR_PRIMARY_CONTAINER, 10),
            title = "Project",
            subtitle = "Export ZIP, versions, deploy",
            trailing = "›",
            selected = false,
        ) {
            val hook = callbacks.onOpenProject
            if (hook != null) {
                hook()
            } else {
                toast("Open a chat first — the project menu " +
                    "is not linked yet.")
            }
        }
        projectRow = project
        addView(
            project,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(8), dp(2), dp(8), dp(2)) },
        )

        // ---- Quick Action Grid (2x3 tiles, #161B22 card + #232A34 border,
        // 12dp tinted icon boxes per palette spec) ------------------------
        fun quickActionTile(
            iconRes: Int,
            iconColorRes: Int,
            iconBoxRes: Int,
            title: String,
            hook: (() -> Unit)?,
        ): View {
            val tile = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(
                    context,
                    R.drawable.bg_quick_action_tile,
                )
                isClickable = true
                isFocusable = true
                minimumHeight = dp(52)
                setPaddingRelative(dp(10), dp(8), dp(8), dp(8))
                contentDescription = title
                setOnClickListener {
                    if (hook != null) {
                        hook()
                    } else {
                        toast("$title is not linked to this menu yet.")
                    }
                }
            }
            val iconBox = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(context, iconBoxRes)
            }
            iconBox.addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    setColorFilter(ContextCompat.getColor(context, iconColorRes))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LayoutParams(dp(19), dp(19)),
            )
            tile.addView(iconBox, LayoutParams(dp(34), dp(34)))
            tile.addView(
                label(title, 12f, COLOR_TEXT_PRIMARY, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                },
            )
            return tile
        }

        fun quickRow(left: View, right: View) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                setPaddingRelative(dp(8), dp(3), dp(8), dp(3))
            }
            row.addView(
                left,
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                },
            )
            row.addView(
                right,
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                },
            )
            addView(
                row,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }

        accountsRow = quickActionTile(
            iconRes = R.drawable.ic_accounts,
            iconColorRes = R.color.quick_accounts_icon,
            iconBoxRes = R.drawable.bg_icon_box_accounts,
            title = "Accounts",
            hook = callbacks.onOpenAccounts,
        )
        notesRow = quickActionTile(
            iconRes = R.drawable.ic_prompts,
            iconColorRes = R.color.quick_prompts_icon,
            iconBoxRes = R.drawable.bg_icon_box_prompts,
            title = "Prompts",
            hook = callbacks.onOpenNotes,
        )
        broadcastRow = quickActionTile(
            iconRes = R.drawable.ic_broadcast,
            iconColorRes = R.color.quick_broadcast_icon,
            iconBoxRes = R.drawable.bg_icon_box_broadcast,
            title = "Broadcast",
            hook = callbacks.onOpenBroadcast,
        )
        compareRow = quickActionTile(
            iconRes = R.drawable.ic_compare,
            iconColorRes = R.color.quick_compare_icon,
            iconBoxRes = R.drawable.bg_icon_box_compare,
            title = "Compare",
            hook = callbacks.onOpenBroadcast,
        )
        themesRow = quickActionTile(
            iconRes = R.drawable.ic_theme,
            iconColorRes = R.color.quick_themes_icon,
            iconBoxRes = R.drawable.bg_icon_box_themes,
            title = "Themes",
            hook = callbacks.onOpenTheme ?: callbacks.onSettings,
        )
        backupRow = quickActionTile(
            iconRes = R.drawable.ic_lock,
            iconColorRes = R.color.quick_privacy_icon,
            iconBoxRes = R.drawable.bg_icon_box_privacy,
            title = "Privacy Lock",
            hook = callbacks.onOpenPrivacyLock ?: callbacks.onOpenBackup,
        )
        quickRow(accountsRow!!, notesRow!!)
        quickRow(broadcastRow!!, compareRow!!)
        quickRow(themesRow!!, backupRow!!)

        // ---- Scrolling sections ----------------------------------------
        scrollContent = LinearLayout(context).apply {
            orientation = VERTICAL
            setPaddingRelative(dp(8), dp(4), dp(8), dp(12))
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(
                scrollContent,
                LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- Bottom bar: settings + compose ----------------------------
        addView(
            View(context).apply { setBackgroundColor(COLOR_DIVIDER) },
            LayoutParams(LayoutParams.MATCH_PARENT, dp(1)),
        )
        val bottomBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(10), dp(8), dp(10), dp(10))
        }
        val settingsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pressedBackground(radiusDp = 12)
            isClickable = true
            isFocusable = true
            contentDescription = "Settings"
            minimumHeight = dp(48)
            setPaddingRelative(dp(10), 0, dp(10), 0)
            setOnClickListener {
                val hook = callbacks.onSettings
                if (hook != null) {
                    hook()
                } else {
                    toast("The Settings page is not linked to this menu yet.")
                }
            }
        }
        settingsRow.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_settings)
                setColorFilter(COLOR_TEXT_SECONDARY)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(dp(20), dp(20)),
        )
        settingsRow.addView(
            label("Settings", 14f, COLOR_TEXT_PRIMARY).apply {
                setPaddingRelative(dp(8), 0, 0, 0)
            }
        )
        bottomBar.addView(
            settingsRow,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        val compose = label("✎  New chat", 14f, COLOR_ON_PRIMARY, bold = true)
            .apply {
                gravity = Gravity.CENTER
                background = StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        rounded(COLOR_PRIMARY_PRESSED, radiusDp = 24),
                    )
                    addState(
                        intArrayOf(),
                        rounded(COLOR_PRIMARY, radiusDp = 24),
                    )
                }
                isClickable = true
                isFocusable = true
                contentDescription = "Start a new chat"
                minimumHeight = dp(48)
                setPaddingRelative(dp(16), 0, dp(16), 0)
                setOnClickListener { requestNewChat() }
            }
        bottomBar.addView(
            compose,
            LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)).apply {
                setMargins(dp(8), 0, 0, 0)
            },
        )
        addView(bottomBar, matchWrap())

        refresh()
    }

    // ------------------------------------------------------------ public

    /**
     * Re-read spaces + sessions + WhatsApp state and re-render.
     * Disk reads run on a single conflated background executor;
     * only the render lands on the main thread. Previous lists stay
     * visible until the new ones land (no empty flash on refresh).
     * Call on the main thread; [sessionsProvider] runs off it.
     */
    fun refresh() {
        chatRowLimit = MAX_CHAT_ROWS
        synchronized(refreshLock) {
            if (menuDetached) {
                refreshPending = true
                return
            }
            if (refreshRunning) {
                refreshPending = true
                return
            }
            refreshRunning = true
        }
        startRefreshLoad()
    }

    private fun startRefreshLoad() {
        val generation = refreshGeneration.incrementAndGet()
        val executor = synchronized(refreshLock) {
            if (menuDetached) {
                // Detached between the conflation check and here:
                // do not resurrect an executor nobody will shut down.
                refreshRunning = false
                refreshPending = true
                return
            }
            refreshExecutor?.takeUnless { it.isShutdown }
                ?: Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "side-menu-refresh")
                        .apply { isDaemon = true }
                }.also { refreshExecutor = it }
        }
        try {
            executor.execute {
            val (loadedSpaces, selected) =
                runCatching { spaceStore.spacesAndSelected() }
                    .getOrDefault(emptyList<SideMenuSpace>() to null)
            val loaded = runCatching {
                // Default provider owner-filtered (pass-5 M11):
                // unfiltered listSessions listed another account's
                // chats whenever the host passed no provider.
                (sessionsProvider?.invoke()
                    ?: ChatSync(context).visibleSessions())
                    .sortedByDescending { it.updatedAtMs }
            }
            post {
                if (generation != refreshGeneration.get()) return@post
                spaces = loadedSpaces
                sessionsLoadFailed = loaded.isFailure
                sessions = loaded.getOrDefault(emptyList())
                cachedSelectedSpaceId = selected
                renderSections()
            }
            // Conflation: a refresh requested during this load runs
            // once more with the newest state; otherwise go idle.
            val rerun = synchronized(refreshLock) {
                when {
                    refreshPending && !menuDetached -> {
                        refreshPending = false
                        true
                    }
                    refreshPending -> {
                        // Detached: keep pending for onAttached.
                        refreshRunning = false
                        false
                    }
                    else -> {
                        refreshRunning = false
                        false
                    }
                }
            }
            if (rerun) startRefreshLoad()
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Executor shut down by detach between obtain and submit.
            synchronized(refreshLock) {
                refreshRunning = false
                refreshPending = true
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val owed = synchronized(refreshLock) {
            menuDetached = false
            val pending = refreshPending && !refreshRunning
            if (pending) refreshPending = false
            pending
        }
        if (owed) refresh()
    }

    override fun onDetachedFromWindow() {
        synchronized(refreshLock) {
            menuDetached = true
            // Idle executor must not outlive the view; a running
            // load finishes into the generation guard, and a
            // pending refresh is owed on reattach.
            refreshExecutor?.shutdown()
            refreshExecutor = null
        }
        super.onDetachedFromWindow()
    }

    private fun selectSpaceCached(spaceId: String?) {
        spaceStore.selectSpace(spaceId)
        cachedSelectedSpaceId = spaceId
        // Pass-4 M5: an in-flight refresh load started before this
        // tap would post its stale selected id over the user's
        // choice. Invalidate its post and queue one rerun, which
        // re-reads the persisted selection.
        refreshGeneration.incrementAndGet()
        synchronized(refreshLock) { refreshPending = true }
        renderSections()
    }

    /**
     * Pass-5 L7: apply a create/rename/delete to the cached
     * list/selection SYNCHRONOUSLY, before the async refresh
     * lands — compose tapped in that window must create the chat
     * inside the just-created space, not outside it (or inside a
     * just-deleted one). Invalidates any in-flight refresh post
     * (pass-4 M5) and queues its rerun.
     */
    private fun applySpaceMutation(
        newSpaces: List<SideMenuSpace>,
        newSelectedId: String?,
    ) {
        spaces = newSpaces
        cachedSelectedSpaceId = newSelectedId
        refreshGeneration.incrementAndGet()
        synchronized(refreshLock) { refreshPending = true }
        renderSections()
    }

    /** Highlight a chat selected outside the menu (null = provider). */
    fun setCurrentSessionId(sessionId: String?) {
        currentSessionIdOverride = sessionId
        renderSections()
    }

    /** Override the WhatsApp state (e.g. after a pairing attempt). */
    fun setWhatsAppStatus(status: WhatsAppStatus, detail: String = "") {
        whatsAppStatusOverride = status
        whatsAppDetail = detail.trim()
        renderSections()
    }

    /**
     * Currently selected space, or null for "all chats". Reflects
     * the last completed [refresh] load: before the first load
     * lands (async, off the main thread) this returns null even if
     * a space is persisted, so callers must not treat an early null
     * as a definitive "all chats" selection.
     */
    fun selectedSpace(): SideMenuSpace? =
        spaces.firstOrNull { it.id == cachedSelectedSpaceId }

    /**
     * Account changed (parity UI H2): drop every piece of menu
     * state that belonged to the previous account — search query,
     * cached spaces/selection/sessions, WhatsApp override — then
     * reload under the new account's scope. SpaceStore keys are
     * owner-scoped per call, so the refresh reads only the new
     * account's spaces.
     */
    fun resetForAccountChange() {
        pendingSearchRender?.let { searchHandler.removeCallbacks(it) }
        pendingSearchRender = null
        query = ""
        if (searchInput.text.isNotEmpty()) {
            // Watcher re-sets query="" and posts a debounced
            // render; cancel that render, refresh below covers it.
            searchInput.text.clear()
            pendingSearchRender?.let {
                searchHandler.removeCallbacks(it)
            }
            pendingSearchRender = null
        }
        clearSearchButton.visibility = GONE
        spaces = emptyList()
        sessions = emptyList()
        sessionsLoadFailed = false
        cachedSelectedSpaceId = null
        currentSessionIdOverride = null
        whatsAppStatusOverride = null
        whatsAppDetail = ""
        chatRowLimit = MAX_CHAT_ROWS
        refreshGeneration.incrementAndGet()
        renderSections()
        refresh()
    }

    fun clearSearch() {
        pendingSearchRender?.let { searchHandler.removeCallbacks(it) }
        if (searchInput.text.isNotEmpty()) searchInput.text.clear()
        query = ""
        clearSearchButton.visibility = GONE
        renderSections()
    }

    /** Open the create-space dialog (also used by the row). */
    fun showCreateSpaceDialog() {
        showSpaceDialog(existing = null)
    }

    // ------------------------------------------------------------ render

    private fun renderSections() {
        scrollContent.removeAllViews()
        val selectedSpaceId = cachedSelectedSpaceId
        val searching = query.isNotEmpty()
        // The pinned connectors row joins search like every other
        // entry: hidden for unrelated queries, shown for its own
        // keywords instead of always sitting above the results.
        connectorsRow?.visibility = if (
            !searching || keywordMatches(
                listOf("কানেক্টর", "connector", "github", "gmail", "drive"),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        usageRow?.visibility = if (
            !searching || keywordMatches(
                listOf(
                    "usage", "token", "quota", "limit", "api", "key",
                    "keys", "remaining", "gemini", "groq",
                    "openrouter", "ব্যবহার", "টোকেন", "লিমিট", "কী",
                ),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        projectRow?.visibility = if (
            !searching || keywordMatches(
                listOf(
                    "project", "export", "zip", "version",
                    "snapshot", "deploy", "প্রজেক্ট", "জিপ",
                ),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        broadcastRow?.visibility = if (
            !searching || keywordMatches(
                listOf("broadcast", "model", "models", "মডেল"),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        compareRow?.visibility = if (
            !searching || keywordMatches(
                listOf("compare", "তুলনা"),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        notesRow?.visibility = if (
            !searching || keywordMatches(
                listOf("notes", "note", "prompts", "prompt", "নোট"),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        themesRow?.visibility = if (
            !searching || keywordMatches(
                listOf("theme", "themes", "dark", "light", "থিম"),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        backupRow?.visibility = if (
            !searching || keywordMatches(
                listOf(
                    "backup", "encrypted", "restore", "export",
                    "privacy", "lock", "ব্যাকআপ",
                ),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        accountsRow?.visibility = if (
            !searching || keywordMatches(
                listOf(
                    "accounts", "account", "switch", "sign in",
                    "অ্যাকাউন্ট",
                ),
            )
        ) {
            VISIBLE
        } else {
            GONE
        }
        val visibleSpaces = spaces.filter { space ->
            !searching ||
                space.name.lowercase(Locale.ROOT).contains(query) ||
                space.description.lowercase(Locale.ROOT).contains(query)
        }
        // Search looks across ALL chats, not only the selected
        // space: filtering by space first made chats in other
        // spaces unfindable while a space was selected. A chat also
        // matches its space's name, as the header doc promises.
        val spaceNameById = spaces.associate { it.id to it.name }
        val spaceSessions = if (searching || selectedSpaceId == null) {
            sessions
        } else {
            sessions.filter { it.projectId == selectedSpaceId }
        }
        val visibleSessions = spaceSessions.filter { session ->
            !searching ||
                session.title.lowercase(Locale.ROOT).contains(query) ||
                session.lastMessagePreview.lowercase(Locale.ROOT)
                    .contains(query) ||
                session.projectId?.let { spaceNameById[it] }
                    ?.lowercase(Locale.ROOT)?.contains(query) == true
        }

        renderSpaces(visibleSpaces, selectedSpaceId)
        renderChannels()
        // While searching, the chats header must not claim the
        // results belong to the selected space.
        renderChats(
            visibleSessions,
            if (searching) null else selectedSpaceId,
        )

        if (query.isNotEmpty() && visibleSpaces.isEmpty() &&
            visibleSessions.isEmpty()
        ) {
            scrollContent.addView(
                hintLabel("Nothing found for “$query”."),
                sectionParams(topDp = 10),
            )
        }
    }

    private fun renderSpaces(
        visibleSpaces: List<SideMenuSpace>,
        selectedSpaceId: String?,
    ) {
        scrollContent.addView(
            sectionHeader(
                title = "Spaces / Projects",
                trailing = if (spaces.isEmpty()) {
                    null
                } else {
                    // While searching show the visible count.
                    (if (query.isEmpty()) spaces.size
                    else visibleSpaces.size).toString()
                },
            ),
            sectionParams(topDp = 8),
        )
        if (visibleSpaces.isEmpty() && query.isEmpty()) {
            scrollContent.addView(
                hintLabel(
                    "No spaces yet. Create a space to organize " +
                        "chats by task."
                ),
                sectionParams(topDp = 2),
            )
        }
        for (space in visibleSpaces.take(MAX_SPACE_ROWS)) {
            val chatCount = sessions.count { it.projectId == space.id }
            val subtitle = when {
                space.description.isNotBlank() -> space.description
                chatCount == 1 -> "1 chat"
                chatCount > 0 -> "$chatCount chats"
                else -> "No chats yet"
            }
            val row = actionRow(
                glyph = spaceInitial(space.name),
                glyphBackground = rounded(spaceColor(space.id), 10),
                glyphColor = COLOR_ON_TILE,
                title = space.name,
                subtitle = subtitle,
                trailing = if (space.id == selectedSpaceId) "✓" else null,
                selected = space.id == selectedSpaceId,
            ) {
                // Tapping the selected space again clears the filter
                // ("All chats"); the only way back used to be the small
                // trailing label in the chats header.
                if (space.id == selectedSpaceId) {
                    selectSpaceCached(null)
                } else {
                    selectSpaceCached(space.id)
                    callbacks.onOpenSpace?.invoke(space)
                }
            }
            row.setOnLongClickListener {
                showSpaceOptions(space)
                true
            }
            scrollContent.addView(row, rowParams())
        }
        if (visibleSpaces.size > MAX_SPACE_ROWS) {
            scrollContent.addView(
                hintLabel(
                    "${visibleSpaces.size - MAX_SPACE_ROWS} more spaces — " +
                        "search to find them.",
                ),
                sectionParams(topDp = 2),
            )
        }
        if (query.isEmpty()) {
            scrollContent.addView(
                actionRow(
                    glyph = "＋",
                    glyphBackground = rounded(
                        COLOR_SURFACE_CONTAINER_HIGH, 10,
                    ),
                    glyphColor = COLOR_PRIMARY,
                    title = "Create a new space",
                    subtitle = "Keep chats separate by project",
                    trailing = null,
                selected = false,
                    titleColor = COLOR_PRIMARY,
                ) { showCreateSpaceDialog() },
                rowParams(),
            )
        }
    }

    private fun renderChannels() {
        if (query.isNotEmpty() &&
            !keywordMatches(listOf("whatsapp", "চ্যানেল", "হোয়াটসঅ্যাপ"))
        ) {
            return
        }
        scrollContent.addView(
            sectionHeader(title = "Channels", trailing = null),
            sectionParams(topDp = 16),
        )
        val status = whatsAppStatusOverride
            ?: runCatching { whatsAppStatusProvider?.invoke() }.getOrNull()
            ?: WhatsAppStatus.NOT_CONNECTED
        val subtitle = when {
            whatsAppDetail.isNotBlank() -> whatsAppDetail
            status == WhatsAppStatus.CONNECTED ->
                "Connected — messages will arrive from WhatsApp"
            status == WhatsAppStatus.CONNECTING -> "Connecting…"
            status == WhatsAppStatus.UNAVAILABLE ->
                "Not connected — server pairing not set up yet; tap to open WhatsApp"
            else -> "Not connected — tap to connect"
        }
        val dotColor = when (status) {
            WhatsAppStatus.CONNECTED -> COLOR_SUCCESS
            WhatsAppStatus.CONNECTING -> COLOR_WARNING
            WhatsAppStatus.UNAVAILABLE -> COLOR_ERROR
            WhatsAppStatus.NOT_CONNECTED -> COLOR_TEXT_HINT
        }
        val row = actionRow(
            glyph = "✆",
            glyphBackground = rounded(COLOR_WHATSAPP_TILE, 10),
            glyphColor = COLOR_ON_WHATSAPP_TILE,
            title = "WhatsApp",
            subtitle = subtitle,
            trailing = "›",
            selected = false,
            statusDotColor = dotColor,
        ) {
            val hook = callbacks.onWhatsApp
            if (hook != null) {
                hook()
            } else {
                showWhatsAppNotConnectedDialog(status)
            }
        }
        scrollContent.addView(row, rowParams())
    }

    private fun renderChats(
        visibleSessions: List<Session>,
        selectedSpaceId: String?,
    ) {
        val selectedSpace = spaces.firstOrNull { it.id == selectedSpaceId }
        scrollContent.addView(
            sectionHeader(
                title = if (selectedSpace == null) {
                    "Side chats"
                } else {
                    "Side chats · ${selectedSpace.name}"
                },
                trailing = if (selectedSpace == null) {
                    null
                } else {
                    "All chats"
                },
                onTrailingClick = if (selectedSpace == null) {
                    null
                } else {
                    { selectSpaceCached(null) }
                },
            ),
            sectionParams(topDp = 16),
        )
        when {
            sessionsLoadFailed -> scrollContent.addView(
                hintLabel("Couldn't load the chat list. Open the menu again."),
                sectionParams(topDp = 2),
            )
            visibleSessions.isEmpty() && query.isEmpty() ->
                scrollContent.addView(
                    hintLabel(
                        if (selectedSpace == null) {
                            "No chats yet — start a new chat."
                        } else {
                            "No chats in this space yet — " +
                                "start a new chat."
                        }
                    ),
                    sectionParams(topDp = 2),
                )
        }
        val currentId = currentSessionIdOverride
            ?: runCatching { currentSessionIdProvider?.invoke() }.getOrNull()
            ?: runCatching { Prefs.get(context).activeSessionId }.getOrNull()
        for (session in visibleSessions.take(chatRowLimit)) {
            val isCurrent = session.id == currentId
            val subtitle = when {
                session.isRunning -> "● Working…"
                session.lastMessagePreview.isNotBlank() ->
                    session.lastMessagePreview
                isCurrent -> "Currently open"
                session.messageCount > 0 ->
                    if (session.messageCount == 1) "1 message"
                    else "${session.messageCount} messages"
                else -> "Empty chat"
            }
            val row = actionRow(
                glyph = "💬",
                glyphBackground = rounded(COLOR_SURFACE_CONTAINER, 10),
                title = session.title.ifBlank { "New chat" },
                subtitle = subtitle,
                trailing = relativeTime(session.updatedAtMs),
                trailingSizeSp = 10f,
                selected = isCurrent,
            ) {
                currentSessionIdOverride = session.id
                renderSections()
                val hook = callbacks.onOpenChat
                if (hook != null) {
                    hook(session)
                } else {
                    toast("Opening chats is not linked to this menu yet.")
                }
            }
            if (callbacks.onDeleteChat != null) {
                row.setOnLongClickListener {
                    confirmDeleteChat(session)
                    true
                }
            }
            scrollContent.addView(row, rowParams())
        }
        if (visibleSessions.size > chatRowLimit) {
            val remaining = visibleSessions.size - chatRowLimit
            scrollContent.addView(
                actionRow(
                    glyph = "…",
                    glyphBackground = rounded(COLOR_SURFACE_CONTAINER, 10),
                    glyphColor = COLOR_PRIMARY,
                    title = "Show more",
                    subtitle = if (remaining == 1) "1 more chat"
                        else "$remaining more chats",
                    trailing = null,
                    selected = false,
                    titleColor = COLOR_PRIMARY,
                ) {
                    chatRowLimit += MAX_CHAT_ROWS
                    renderSections()
                },
                rowParams(),
            )
        }
        if (query.isEmpty()) {
            scrollContent.addView(
                actionRow(
                    glyph = "＋",
                    glyphBackground = rounded(
                        COLOR_SURFACE_CONTAINER_HIGH, 10,
                    ),
                    glyphColor = COLOR_PRIMARY,
                    title = "Start a new chat",
                    subtitle = if (selectedSpace == null) {
                        "Start a new website or task"
                    } else {
                        "New chat in “${selectedSpace.name}”"
                    },
                    trailing = null,
                selected = false,
                    titleColor = COLOR_PRIMARY,
                ) { requestNewChat() },
                rowParams(),
            )
        }
    }

    // ------------------------------------------------------------ actions

    private fun requestNewChat() {
        val hook = callbacks.onNewChat
        if (hook != null) {
            hook(selectedSpace())
        } else {
            toast("Starting a new chat is not linked to this menu yet.")
        }
    }

    private fun showWhatsAppNotConnectedDialog(status: WhatsAppStatus) {
        val message = when (status) {
            WhatsAppStatus.CONNECTED ->
                "WhatsApp is connected."
            WhatsAppStatus.CONNECTING ->
                "Connecting to WhatsApp. Please wait a moment."
            WhatsAppStatus.UNAVAILABLE ->
                "The WhatsApp channel is not available right now."
            WhatsAppStatus.NOT_CONNECTED ->
                "WhatsApp is not connected to this app yet. " +
                    "You'll be able to connect it here once that feature arrives — " +
                    "until then, no messages will come through WhatsApp."
        }
        AlertDialog.Builder(context)
            .setTitle("WhatsApp channel")
            .setMessage(message)
            .setPositiveButton("OK", null)
            .safeShow()
    }

    private fun showSpaceOptions(space: SideMenuSpace) {
        val options = arrayOf("Open", "Rename", "Delete space")
        AlertDialog.Builder(context)
            .setTitle(space.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        selectSpaceCached(space.id)
                        callbacks.onOpenSpace?.invoke(space)
                    }
                    1 -> showSpaceDialog(existing = space)
                    2 -> confirmDeleteSpace(space)
                }
            }
            .safeShow()
    }

    private fun confirmDeleteSpace(space: SideMenuSpace) {
        AlertDialog.Builder(context)
            .setTitle("স্পেস ডিলিট করবেন?")
            .setMessage(
                "“${space.name}” ডিলিট করা হবে। " +
                    "এর চ্যাটগুলো ডিলিট হবে না — সেগুলো All chats তালিকায় থাকবে।"
            )
            .setNegativeButton("না", null)
            .setPositiveButton("হ্যাঁ, ডিলিট করুন") { _, _ ->
                if (spaceStore.deleteSpace(space.id)) {
                    toast("Space deleted.")
                    applySpaceMutation(
                        spacesAfterDelete(spaces, space.id),
                        if (cachedSelectedSpaceId == space.id) {
                            null
                        } else {
                            cachedSelectedSpaceId
                        },
                    )
                    refresh()
                    callbacks.onSpaceDeleted?.invoke(space)
                } else {
                    toast("Couldn't delete the space.")
                }
            }
            .safeShow()
    }

    private fun confirmDeleteChat(session: Session) {
        if (session.id in pendingDeleteChatIds) {
            toast("Delete already in progress…")
            return
        }
        val title = session.title.ifBlank { "New chat" }
        AlertDialog.Builder(context)
            .setTitle("চ্যাট ডিলিট করবেন?")
            .setMessage("“$title” ডিলিট করা হবে।")
            .setNegativeButton("না", null)
            .setPositiveButton("হ্যাঁ, ডিলিট করুন") { _, _ ->
                // H3: no success toast until the host reports the
                // definitive outcome (ownership + local delete);
                // the in-flight guard stops a double-tap re-run.
                if (!pendingDeleteChatIds.add(session.id)) {
                    toast("Delete already in progress…")
                    return@setPositiveButton
                }
                val hook = callbacks.onDeleteChat
                if (hook == null) {
                    pendingDeleteChatIds.remove(session.id)
                    toast("Couldn't delete the chat.")
                    return@setPositiveButton
                }
                var reported = false
                val started = runCatching {
                    hook(session) { outcome ->
                        // Host may report from any thread.
                        post {
                            if (reported) return@post
                            reported = true
                            pendingDeleteChatIds.remove(session.id)
                            when (outcome) {
                                DeleteChatOutcome.DELETED ->
                                    toast("Chat deleted.")
                                DeleteChatOutcome.REFUSED_OWNERSHIP ->
                                    toast(
                                        "This chat belongs to another " +
                                            "account — sign in to that " +
                                            "account to delete it."
                                    )
                                DeleteChatOutcome.FAILED ->
                                    toast(
                                        "The chat couldn't be deleted — " +
                                            "it will be retried when you " +
                                            "reopen the app."
                                    )
                            }
                            refresh()
                        }
                    }
                }.isSuccess
                if (!started) {
                    pendingDeleteChatIds.remove(session.id)
                    toast("Couldn't delete the chat.")
                }
            }
            .safeShow()
    }

    /** Create (existing == null) or rename a space, Bengali dialog. */
    private fun showSpaceDialog(existing: SideMenuSpace?) {
        val form = LinearLayout(context).apply {
            orientation = VERTICAL
            setPaddingRelative(dp(20), dp(8), dp(20), dp(4))
        }
        val nameInput = EditText(context).apply {
            filters = arrayOf(
                InputFilter.LengthFilter(SpaceStore.MAX_NAME_CHARS),
            )
            hint = "Space name (e.g. My shop)"
            setText(existing?.name.orEmpty())
            setSelection(text.length)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val descriptionInput = EditText(context).apply {
            filters = arrayOf(
                InputFilter.LengthFilter(SpaceStore.MAX_DESCRIPTION_CHARS),
            )
            hint = "Short description (optional)"
            setText(existing?.description.orEmpty())
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val errorLabel = label("", 12f, COLOR_ERROR).apply {
            visibility = GONE
            setPaddingRelative(0, dp(6), 0, 0)
        }
        form.addView(nameInput, matchWrap())
        form.addView(
            descriptionInput,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(10), 0, 0) },
        )
        form.addView(errorLabel, matchWrap())

        val dialog = AlertDialog.Builder(context)
            .setTitle(
                if (existing == null) {
                    "Create a new space"
                } else {
                    "Rename space"
                }
            )
            .setMessage(
                "Spaces help you organize chats by project."
            )
            .setView(form)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(
                if (existing == null) "Create" else "Save",
                null,
            )
            .create()
        dialog.setOnShowListener {
            // Validate without dismissing on a blank/duplicate name.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val name = nameInput.text.toString().trim()
                    val description =
                        descriptionInput.text.toString().trim()
                    val duplicate = spaces.any {
                        it.id != existing?.id &&
                            it.name.equals(name, ignoreCase = true)
                    }
                    when {
                        name.isBlank() -> {
                            errorLabel.text = "Please enter a name for the space."
                            errorLabel.visibility = VISIBLE
                        }
                        duplicate -> {
                            errorLabel.text =
                                "A space with this name already exists. Please choose another name."
                            errorLabel.visibility = VISIBLE
                        }
                        existing == null -> {
                            val created =
                                spaceStore.createSpace(name, description)
                            if (created == null) {
                                errorLabel.text = if (
                                    spaces.size >= SpaceStore.MAX_SPACES
                                ) {
                                    "Space limit reached (" +
                                        SpaceStore.MAX_SPACES +
                                        "). Delete a space first."
                                } else {
                                    "Couldn't create the space. " +
                                        "Please try again."
                                }
                                errorLabel.visibility = VISIBLE
                            } else {
                                dialog.dismiss()
                                toast("“${created.name}” space created.")
                                // createSpace also selects it.
                                applySpaceMutation(
                                    spacesAfterCreate(spaces, created),
                                    created.id,
                                )
                                refresh()
                                callbacks.onSpaceCreated?.invoke(created)
                            }
                        }
                        else -> {
                            val renamed = spaceStore.renameSpace(
                                existing.id, name, description,
                            )
                            if (renamed == null) {
                                errorLabel.text =
                                    "Couldn't rename it. Please try again."
                                errorLabel.visibility = VISIBLE
                            } else {
                                dialog.dismiss()
                                toast("Space renamed.")
                                applySpaceMutation(
                                    spacesAfterRename(spaces, renamed),
                                    cachedSelectedSpaceId,
                                )
                                refresh()
                            }
                        }
                    }
                }
        }
        if (canShowDialog()) {
            try {
                dialog.show()
            } catch (_: android.view.WindowManager.BadTokenException) {
                // Finishing under us.
            }
        }
    }

    private fun canShowDialog(): Boolean {
        val activity = context as? Activity ?: return true
        return !activity.isFinishing && !activity.isDestroyed
    }

    private fun AlertDialog.Builder.safeShow() {
        if (!canShowDialog()) return
        try {
            show()
        } catch (_: android.view.WindowManager.BadTokenException) {
            // Finishing under us.
        }
    }

    /** Prefix keyword match; even a 1-char query ("u", "ক") must
     *  surface its pinned row instead of hiding every row. */
    private fun keywordMatches(keywords: List<String>): Boolean =
        query.isNotEmpty() && keywords.any {
            it.startsWith(query) || query.startsWith(it)
        }

    // ------------------------------------------------------------ builders

    private fun actionRow(
        glyph: String,
        glyphBackground: GradientDrawable,
        title: String,
        subtitle: String,
        trailing: String?,
        selected: Boolean,
        glyphColor: Int? = null,
        titleColor: Int? = null,
        trailingSizeSp: Float = 16f,
        statusDotColor: Int? = null,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPaddingRelative(dp(8), dp(6), dp(8), dp(6))
            background = if (selected) {
                rounded(COLOR_SURFACE_CONTAINER_HIGH, radiusDp = 12)
            } else {
                pressedBackground(radiusDp = 12)
            }
            isClickable = true
            isFocusable = true
            contentDescription = "$title। $subtitle"
            setOnClickListener { onClick() }
        }
        row.addView(
            tileView(
                glyph, 15f, glyphBackground,
                glyphColor ?: COLOR_TEXT_PRIMARY, sizeDp = 38,
            )
        )
        val texts = LinearLayout(context).apply { orientation = VERTICAL }
        texts.addView(
            label(title, 14f, titleColor ?: COLOR_TEXT_PRIMARY, bold = selected)
        )
        texts.addView(label(subtitle, 11f, COLOR_TEXT_SECONDARY))
        row.addView(
            texts,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(10), 0, dp(6), 0)
            },
        )
        if (statusDotColor != null) {
            row.addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(statusDotColor)
                    }
                },
                LayoutParams(dp(9), dp(9)).apply {
                    setMargins(0, 0, dp(6), 0)
                },
            )
        }
        if (trailing != null) {
            row.addView(
                label(
                    trailing,
                    trailingSizeSp,
                    if (selected) COLOR_PRIMARY else COLOR_TEXT_HINT,
                    bold = selected,
                )
            )
        }
        return row
    }

    private fun sectionHeader(
        title: String,
        trailing: String?,
        onTrailingClick: (() -> Unit)? = null,
    ): LinearLayout {
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(8), dp(4), dp(8), dp(4))
        }
        header.addView(
            label(title, 12f, COLOR_TEXT_SECONDARY, bold = true),
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        if (trailing != null) {
            val trailingView = label(
                trailing,
                11f,
                if (onTrailingClick != null) {
                    COLOR_PRIMARY
                } else {
                    COLOR_TEXT_HINT
                },
                bold = onTrailingClick != null,
            ).apply {
                if (onTrailingClick != null) {
                    background = pressedBackground(radiusDp = 10)
                    isClickable = true
                    isFocusable = true
                    contentDescription = trailing
                    // Pass-5 L7: 48dp touch target (was ~30dp).
                    minHeight = dp(48)
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(dp(8), dp(6), dp(8), dp(6))
                    setOnClickListener { onTrailingClick() }
                }
            }
            header.addView(trailingView, wrapWrap())
        }
        return header
    }

    private fun hintLabel(text: String): TextView =
        label(text, 12f, COLOR_TEXT_HINT, singleLine = false).apply {
            setPaddingRelative(dp(8), dp(2), dp(8), dp(6))
            setLineSpacing(dp(3).toFloat(), 1f)
        }

    private fun tileView(
        glyph: String,
        glyphSizeSp: Float,
        background: GradientDrawable,
        glyphColor: Int,
        sizeDp: Int,
    ): TextView = label(glyph, glyphSizeSp, glyphColor, bold = true).apply {
        gravity = Gravity.CENTER
        this.background = background
        includeFontPadding = false
        layoutParams = LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    private fun label(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        singleLine: Boolean = true,
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (singleLine) {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun pressedBackground(radiusDp: Int): StateListDrawable =
        StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                rounded(COLOR_SURFACE_CONTAINER, radiusDp),
            )
            addState(intArrayOf(), rounded(Color.TRANSPARENT, radiusDp))
        }

    private fun matchWrap(): LayoutParams =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

    private fun wrapWrap(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    private fun rowParams(): LayoutParams = matchWrap().apply {
        setMargins(0, dp(1), 0, dp(1))
    }

    private fun sectionParams(topDp: Int): LayoutParams = matchWrap().apply {
        setMargins(0, dp(topDp), 0, dp(2))
    }

    private fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------ helpers

    private fun spaceInitial(name: String): String =
        if (name.isBlank()) "S" else AvatarStore.initialFor(name)

    private fun spaceColor(spaceId: String): Int {
        val palette = intArrayOf(
            COLOR_PRIMARY_CONTAINER,
            COLOR_TERTIARY_CONTAINER,
            COLOR_SPACE_TILE_BLUE,
            COLOR_SPACE_TILE_AMBER,
            COLOR_SPACE_TILE_ROSE,
        )
        val index = (spaceId.hashCode() and Int.MAX_VALUE) % palette.size
        return palette[index]
    }

    private fun relativeTime(epochMs: Long): String {
        if (epochMs <= 0L) return ""
        val now = System.currentTimeMillis()
        val diffMs = (now - epochMs).coerceAtLeast(0L)
        return when {
            diffMs < 60_000L -> "Just now"
            diffMs < 3_600_000L -> {
                val mins = diffMs / 60_000L
                if (mins == 1L) "1 min ago" else "$mins min ago"
            }
            diffMs < 86_400_000L -> {
                val hours = diffMs / 3_600_000L
                if (hours == 1L) "1 hr ago" else "$hours hr ago"
            }
            diffMs < 172_800_000L -> "Yesterday"
            else -> java.text.SimpleDateFormat(
                if (diffMs < 31_536_000_000L) "d MMM" else "d MMM yyyy",
                Locale.US,
            ).format(java.util.Date(epochMs))
        }
    }

    private companion object {
        const val MAX_CHAT_ROWS = 100
        const val MAX_SPACE_ROWS = 100
    }

}

/** Cached spaces after a create (pass-5 L7). Pure; unit-tested. */
internal fun spacesAfterCreate(
    spaces: List<SideMenuSpace>,
    created: SideMenuSpace,
): List<SideMenuSpace> =
    (spaces.filterNot { it.id == created.id } + created)
        .sortedByDescending { it.updatedAtMs }

/** Cached spaces after a rename (pass-5 L7). Pure; unit-tested. */
internal fun spacesAfterRename(
    spaces: List<SideMenuSpace>,
    renamed: SideMenuSpace,
): List<SideMenuSpace> =
    spaces.map { if (it.id == renamed.id) renamed else it }
        .sortedByDescending { it.updatedAtMs }

/** Cached spaces after a delete (pass-5 L7). Pure; unit-tested. */
internal fun spacesAfterDelete(
    spaces: List<SideMenuSpace>,
    deletedId: String,
): List<SideMenuSpace> = spaces.filterNot { it.id == deletedId }
