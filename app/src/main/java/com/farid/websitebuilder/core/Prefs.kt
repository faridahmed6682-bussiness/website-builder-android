package com.farid.websitebuilder.core

import android.content.Context
import android.content.SharedPreferences
import com.farid.websitebuilder.net.Http

/**
 * App settings backed by [SharedPreferences].
 *
 * Holds preferences and lightweight UI state only. It must never store API
 * keys, tokens or passwords: keys belong to the server-side per-account pool
 * (or encrypted storage), and auth tokens belong to the auth layer.
 *
 * Obtain the shared instance with [Prefs.get]; writes use `apply()` so they
 * never block the UI thread.
 */
class Prefs private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    // -- Server -----------------------------------------------------------

    /** Base URL of the agent server, without a trailing slash. */
    var serverUrl: String
        get() {
            val stored = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)
                ?: DEFAULT_SERVER_URL
            // Never hand back a cleartext/non-https server URL: callers send
            // auth tokens to it (audit A5).
            return if (Http.isAllowedUrl(stored)) stored else DEFAULT_SERVER_URL
        }
        set(value) {
            val cleaned = value.trim().trimEnd('/')
            if (Http.isAllowedUrl(cleaned)) {
                prefs.edit().putString(KEY_SERVER_URL, cleaned).apply()
            }
        }

    // -- Account (display state only, no credentials) ---------------------

    var accountEmail: String
        get() = prefs.getString(KEY_ACCOUNT_EMAIL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACCOUNT_EMAIL, value).apply()

    var accountDisplayName: String
        get() = prefs.getString(KEY_ACCOUNT_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACCOUNT_NAME, value).apply()

    val isSignedIn: Boolean get() = accountEmail.isNotBlank()

    fun clearAccount() {
        prefs.edit().remove(KEY_ACCOUNT_EMAIL).remove(KEY_ACCOUNT_NAME).apply()
    }

    // -- Chat / agent behaviour -------------------------------------------

    var agentMode: AgentMode
        get() = runCatching {
            AgentMode.valueOf(prefs.getString(KEY_AGENT_MODE, AgentMode.CODER.name) ?: "")
        }.getOrDefault(AgentMode.CODER)
        set(value) = prefs.edit().putString(KEY_AGENT_MODE, value.name).apply()

    /** Parallel multi-agent team (planner/coder/reviewer/tester). */
    var multiAgentEnabled: Boolean
        get() = prefs.getBoolean(KEY_MULTI_AGENT, false)
        set(value) = prefs.edit().putBoolean(KEY_MULTI_AGENT, value).apply()

    /**
     * Allow free model lanes while signed in. Keyless visitors always use
     * them; for a signed-in account with its own keys this stays off unless
     * the user turns it on.
     */
    var freeLanesEnabled: Boolean
        get() = prefs.getBoolean(KEY_FREE_LANES, false)
        set(value) = prefs.edit().putBoolean(KEY_FREE_LANES, value).apply()

    /** Preferred model slug per task ("coding", "plan", "chat", "vision"); "" = automatic. */
    fun preferredModel(task: String): String =
        prefs.getString(KEY_MODEL_PREFIX + task, "") ?: ""

    fun setPreferredModel(task: String, model: String) {
        prefs.edit().putString(KEY_MODEL_PREFIX + task, model).apply()
    }

    /** Assistant personality: display name and system-instruction text. */
    var assistantName: String
        get() = prefs.getString(KEY_ASSISTANT_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ASSISTANT_NAME, value).apply()

    var assistantPersona: String
        get() = prefs.getString(KEY_ASSISTANT_PERSONA, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ASSISTANT_PERSONA, value).apply()

    // -- Session / UI state -------------------------------------------------

    var activeSessionId: String
        get() = prefs.getString(KEY_ACTIVE_SESSION, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_SESSION, value).apply()

    /** Unsent composer text, restored after the app is closed mid-typing. */
    var unsentDraft: String
        get() = prefs.getString(KEY_UNSENT_DRAFT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_UNSENT_DRAFT, value).apply()

    /** Last selected main tab: "chat", "preview", "artifacts" or "browser". */
    var lastTab: String
        get() = prefs.getString(KEY_LAST_TAB, TAB_CHAT) ?: TAB_CHAT
        set(value) = prefs.edit().putString(KEY_LAST_TAB, value).apply()

    /** Preview device frame: "mobile" or "desktop". */
    var previewDevice: String
        get() = prefs.getString(KEY_PREVIEW_DEVICE, DEVICE_MOBILE) ?: DEVICE_MOBILE
        set(value) = prefs.edit().putString(KEY_PREVIEW_DEVICE, value).apply()

    /** Browser viewport: "mobile" or "desktop". */
    var browserViewport: String
        get() = prefs.getString(KEY_BROWSER_VIEWPORT, DEVICE_MOBILE) ?: DEVICE_MOBILE
        set(value) = prefs.edit().putString(KEY_BROWSER_VIEWPORT, value).apply()

    // -- General settings ---------------------------------------------------

    /** UI language tag; the app is Bengali-first. */
    var language: String
        get() = prefs.getString(KEY_LANGUAGE, LANGUAGE_BENGALI) ?: LANGUAGE_BENGALI
        set(value) = prefs.edit().putString(KEY_LANGUAGE, value).apply()

    var notificationsEnabled: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATIONS, value).apply()

    var onboardingDone: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()

    /** Epoch ms of the last successful server health check; 0 = never. */
    var lastServerOkAtMs: Long
        get() = prefs.getLong(KEY_LAST_SERVER_OK, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SERVER_OK, value).apply()

    /** Clears every setting (sign-out / reset). Does not touch stored keys. */
    fun clearAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val FILE_NAME = "website_builder_prefs"

        /** The owner's deployed agent server (same backend as the website). */
        const val DEFAULT_SERVER_URL = "https://website-builder-agent-1vp3.onrender.com"

        const val TAB_CHAT = "chat"
        const val TAB_PREVIEW = "preview"
        const val TAB_ARTIFACTS = "artifacts"
        const val TAB_BROWSER = "browser"

        const val DEVICE_MOBILE = "mobile"
        const val DEVICE_DESKTOP = "desktop"

        const val LANGUAGE_BENGALI = "bn"
        const val LANGUAGE_ENGLISH = "en"

        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_ACCOUNT_EMAIL = "account_email"
        private const val KEY_ACCOUNT_NAME = "account_display_name"
        private const val KEY_AGENT_MODE = "agent_mode"
        private const val KEY_MULTI_AGENT = "multi_agent_enabled"
        private const val KEY_FREE_LANES = "free_lanes_enabled"
        private const val KEY_MODEL_PREFIX = "preferred_model_"
        private const val KEY_ASSISTANT_NAME = "assistant_name"
        private const val KEY_ASSISTANT_PERSONA = "assistant_persona"
        private const val KEY_ACTIVE_SESSION = "active_session_id"
        private const val KEY_UNSENT_DRAFT = "unsent_draft"
        private const val KEY_LAST_TAB = "last_tab"
        private const val KEY_PREVIEW_DEVICE = "preview_device"
        private const val KEY_BROWSER_VIEWPORT = "browser_viewport"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_NOTIFICATIONS = "notifications_enabled"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_LAST_SERVER_OK = "last_server_ok_at_ms"

        @Volatile
        private var instance: Prefs? = null

        fun get(context: Context): Prefs =
            instance ?: synchronized(this) {
                instance ?: Prefs(context).also { instance = it }
            }
    }
}
