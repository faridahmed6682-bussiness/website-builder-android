package com.farid.websitebuilder.core

import android.content.Context
import android.content.SharedPreferences

/**
 * App settings backed by [SharedPreferences].
 *
 * Holds preferences and lightweight UI state only. It must never store API
 * keys, tokens or passwords: keys belong to the encrypted key store, and
 * auth tokens belong to the auth layer.
 *
 * Storage is plain MODE_PRIVATE, deliberately: nothing here is a secret
 * (account email/name are display state), the manifest sets
 * allowBackup="false", and data_extraction_rules.xml excludes sharedpref
 * from cloud backup and device transfer. The residual exposure is
 * on-device forensic/root reading of the draft and account display name;
 * encrypting this file would add a keystore dependency (and a migration)
 * to every cold start for non-secret data, so it is accepted and
 * documented here rather than silently assumed safe.
 *
 * Every getter is type-mismatch-safe: if a stored value's type ever
 * differs (older build, partial migration), the getter returns its
 * default instead of throwing ClassCastException on every launch.
 * Writes that must survive an immediate process kill (account, draft,
 * sign-out clearing, mode/free-lane toggles) use commit(); the rest use
 * apply() so they never block the UI thread.
 *
 * Obtain the shared instance with [Prefs.get].
 */
class Prefs internal constructor(private val prefs: SharedPreferences) {

    private constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE),
    )

    // -- typed access helpers (never throw on a type mismatch) -----------

    private fun string(key: String, default: String = ""): String =
        runCatching { prefs.getString(key, default) }.getOrNull() ?: default

    private fun boolean(key: String, default: Boolean = false): Boolean =
        runCatching { prefs.getBoolean(key, default) }.getOrDefault(default)

    private fun putString(key: String, value: String, commit: Boolean = false) {
        val editor = prefs.edit().putString(key, value)
        if (commit) editor.commit() else editor.apply()
    }

    private fun putBoolean(key: String, value: Boolean, commit: Boolean = false) {
        val editor = prefs.edit().putBoolean(key, value)
        if (commit) editor.commit() else editor.apply()
    }

    /** Cap without splitting a surrogate pair (emoji) in half. */
    private fun capChars(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val cut = if (maxChars > 0 && text[maxChars - 1].isHighSurrogate()) {
            maxChars - 1
        } else {
            maxChars
        }
        return text.substring(0, cut)
    }

    // -- Account (display state only, no credentials) ---------------------

    var accountEmail: String
        get() = string(KEY_ACCOUNT_EMAIL)
        set(value) = putString(KEY_ACCOUNT_EMAIL, value.trim(), commit = true)

    var accountDisplayName: String
        get() = string(KEY_ACCOUNT_NAME)
        set(value) = putString(KEY_ACCOUNT_NAME, value.trim(), commit = true)

    val isSignedIn: Boolean get() = accountEmail.isNotBlank()

    /**
     * Sign-out: account identity AND the per-account residue (unsent
     * draft, active session, standing custom instruction) go
     * together, so the next account on this device never inherits
     * the previous one's draft, open chat, or instruction (which is
     * injected into every turn's prompt and may carry personal or
     * business detail). Device-level choices (agent mode, free-lane
     * toggle, assistant name, pinned model) stay.
     */
    fun clearAccount() {
        prefs.edit()
            .remove(KEY_ACCOUNT_EMAIL)
            .remove(KEY_ACCOUNT_NAME)
            .remove(KEY_ACTIVE_SESSION)
            .remove(KEY_UNSENT_DRAFT)
            .remove(KEY_CUSTOM_INSTRUCTION)
            .commit()
    }

    // -- Chat / agent behaviour -------------------------------------------

    /**
     * The agent mode live-call turns run in. MainActivity's mode
     * buttons write this (single source of truth); typed turns also
     * mirror their mode here (App.runAgentTurn) so a voice turn never
     * silently falls back to CODER after the user picked another mode.
     */
    var agentMode: AgentMode
        get() = runCatching {
            // Tolerate case/whitespace from an older build instead
            // of silently resetting the user's mode to CODER.
            AgentMode.valueOf(
                string(KEY_AGENT_MODE, AgentMode.CODER.name)
                    .trim().uppercase(),
            )
        }.getOrDefault(AgentMode.CODER)
        set(value) = putString(KEY_AGENT_MODE, value.name, commit = true)

    /**
     * Free lanes FIRST for casual chat / browsing / tool calling
     * (owner routing order); own cheap keys are the fallback and
     * Hydrogen is planning/coding/review only. Default ON; the
     * settings dialog is the kill switch.
     */
    var freeLanesEnabled: Boolean
        get() = boolean(KEY_FREE_LANES, default = true)
        set(value) = putBoolean(KEY_FREE_LANES, value, commit = true)

    /**
     * Header model-selector pin: provider id + model id of the
     * user's preferred model (net/ModelCatalog rows). Blank
     * provider = Auto (the default: normal task chains decide).
     * A blank model with a provider set is a discovery free lane.
     * The pin is a preference only — routing tries it first and
     * still falls back; a live-call pin never enters chat routing.
     * Device-level choice like [freeLanesEnabled]: it survives
     * sign-out ([clearAccount] leaves it).
     */
    val pinnedModelProvider: String
        get() = string(KEY_PINNED_MODEL_PROVIDER)

    val pinnedModelId: String
        get() = string(KEY_PINNED_MODEL_ID)

    /** Pin [providerId]/[model], or clear to Auto when null/blank. */
    fun setPinnedModel(providerId: String?, model: String?) {
        // One committed edit: provider and model must never be
        // observed from two different picks after a process kill.
        // Trimmed: a padded provider/model never equals a catalog
        // row, so the pin silently never matched (Auto behaviour
        // with a pin shown as set).
        val provider = providerId?.trim().orEmpty()
        prefs.edit()
            .putString(KEY_PINNED_MODEL_PROVIDER, provider)
            .putString(
                KEY_PINNED_MODEL_ID,
                if (provider.isEmpty()) "" else model?.trim().orEmpty(),
            )
            .commit()
    }

    /** Assistant display name (rename in the working panel). */
    var assistantName: String
        get() = string(KEY_ASSISTANT_NAME)
        set(value) = putString(
            KEY_ASSISTANT_NAME, capChars(value.trim(), 200),
        )

    /**
     * User-set standing custom instruction (parity I): injected
     * into every non-casual turn's system prompt by App ->
     * AgentEngineConfig, subordinate to the base rules. Blank =
     * none. Capped at write time so a paste cannot bloat every
     * prompt; the engine caps/redacts again at compose time.
     */
    var customInstruction: String
        get() = string(KEY_CUSTOM_INSTRUCTION)
        set(value) = putString(
            KEY_CUSTOM_INSTRUCTION, capChars(value.trim(), 2_000),
        )

    // -- Session / UI state -------------------------------------------------

    var activeSessionId: String
        get() = string(KEY_ACTIVE_SESSION)
        // Trimmed: a padded id never equals a real session id, so
        // restore/call-session lookups silently missed.
        set(value) = putString(KEY_ACTIVE_SESSION, value.trim())

    /**
     * Unsent composer text, restored after the app is closed mid-typing.
     * commit(): saved from onPause, exactly when the process may be
     * killed before an async apply() flush would land.
     */
    var unsentDraft: String
        get() = string(KEY_UNSENT_DRAFT)
        set(value) = putString(KEY_UNSENT_DRAFT, value, commit = true)

    /** Last selected main tab: "chat", "preview", "artifacts" or "browser". */
    var lastTab: String
        // Unknown stored values (older build, partial migration)
        // read as chat instead of leaking a tab name no caller
        // recognises; writes of unknown names are stored as chat.
        get() = string(KEY_LAST_TAB, TAB_CHAT)
            .takeIf { it in KNOWN_TABS } ?: TAB_CHAT
        set(value) = putString(
            KEY_LAST_TAB, value.takeIf { it in KNOWN_TABS } ?: TAB_CHAT,
        )

    companion object {
        private const val FILE_NAME = "website_builder_prefs"

        const val TAB_CHAT = "chat"
        const val TAB_PREVIEW = "preview"
        const val TAB_ARTIFACTS = "artifacts"
        const val TAB_BROWSER = "browser"

        private val KNOWN_TABS =
            setOf(TAB_CHAT, TAB_PREVIEW, TAB_ARTIFACTS, TAB_BROWSER)

        private const val KEY_ACCOUNT_EMAIL = "account_email"
        private const val KEY_ACCOUNT_NAME = "account_display_name"
        private const val KEY_AGENT_MODE = "agent_mode"
        private const val KEY_FREE_LANES = "free_lanes_enabled"
        private const val KEY_PINNED_MODEL_PROVIDER = "pinned_model_provider"
        private const val KEY_PINNED_MODEL_ID = "pinned_model_id"
        private const val KEY_ASSISTANT_NAME = "assistant_name"
        private const val KEY_CUSTOM_INSTRUCTION = "custom_instruction"
        private const val KEY_ACTIVE_SESSION = "active_session_id"
        private const val KEY_UNSENT_DRAFT = "unsent_draft"
        private const val KEY_LAST_TAB = "last_tab"

        @Volatile
        private var instance: Prefs? = null

        fun get(context: Context): Prefs =
            instance ?: synchronized(this) {
                instance ?: Prefs(context).also { instance = it }
            }
    }
}
