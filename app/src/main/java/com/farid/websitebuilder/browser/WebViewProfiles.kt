package com.farid.websitebuilder.browser

import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Helper around AndroidX WebKit's Multi-Profile API ([ProfileStore],
 * [WebViewCompat.setProfile]).
 *
 * Each provider account session gets its own Chromium profile directory
 * with isolated cookies, localStorage, IndexedDB, sessionStorage, cache,
 * and ServiceWorkers — completely separate from the app's Default profile
 * (which hosts PreviewFragment and the fallback browser).
 *
 * Call [applyProfile] IMMEDIATELY after `WebView(context)` and BEFORE any
 * other method on that WebView (settings, clients, loadUrl, etc.).
 *
 * On older WebView implementations that do not advertise
 * [WebViewFeature.MULTI_PROFILE], every helper falls back cleanly to the
 * framework default [CookieManager] / [WebStorage] so the app keeps
 * working without crashing.
 */
object WebViewProfiles {

    const val DEFAULT_PROFILE_NAME: String = "Default"
    private const val MAX_PROFILE_NAME_LENGTH = 64
    private val PROFILE_NAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    /** True when the device WebView supports isolated multi-profiles. */
    fun isMultiProfileSupported(): Boolean =
        runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        }.getOrDefault(false)

    /**
     * Validates a custom profile name. Rejects blank, overly long,
     * non-ASCII/unsafe characters, and the reserved "Default" name.
     */
    fun sanitizeProfileName(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_PROFILE_NAME_LENGTH) {
            return null
        }
        if (trimmed.equals(DEFAULT_PROFILE_NAME, ignoreCase = true)) {
            return null
        }
        if (!PROFILE_NAME_PATTERN.matches(trimmed)) {
            return null
        }
        return trimmed
    }

    /** True when [profileName] refers to a real, non-default isolated profile. */
    fun isIsolatedProfile(profileName: String?): Boolean =
        sanitizeProfileName(profileName) != null && isMultiProfileSupported()

    /**
     * Binds [webView] to [profileName]. Must be called right after
     * constructing [webView], before any other call on it.
     * Returns the bound [Profile], or null on fallback / failure.
     */
    fun applyProfile(webView: WebView, profileName: String?): Profile? {
        val safeName = sanitizeProfileName(profileName) ?: return null
        if (!isMultiProfileSupported()) return null
        return runCatching {
            WebViewCompat.setProfile(webView, safeName)
            WebViewCompat.getProfile(webView)
        }.getOrNull()
    }

    /** Returns the [CookieManager] scoped to [profileName], or default. */
    fun cookieManagerFor(profileName: String?): CookieManager {
        val safeName = sanitizeProfileName(profileName)
        if (safeName != null && isMultiProfileSupported()) {
            val manager = runCatching {
                ProfileStore.getInstance()
                    .getOrCreateProfile(safeName)
                    .cookieManager
            }.getOrNull()
            if (manager != null) return manager
        }
        return CookieManager.getInstance()
    }

    /** Returns the [WebStorage] scoped to [profileName], or default. */
    fun webStorageFor(profileName: String?): WebStorage {
        val safeName = sanitizeProfileName(profileName)
        if (safeName != null && isMultiProfileSupported()) {
            val storage = runCatching {
                ProfileStore.getInstance()
                    .getOrCreateProfile(safeName)
                    .webStorage
            }.getOrNull()
            if (storage != null) return storage
        }
        return WebStorage.getInstance()
    }

    /** Returns all existing non-default profile names currently on disk. */
    fun listProfileNames(): List<String> {
        if (!isMultiProfileSupported()) return emptyList()
        return runCatching {
            ProfileStore.getInstance().allProfileNames
                .filter { !it.equals(DEFAULT_PROFILE_NAME, ignoreCase = true) }
                .sorted()
        }.getOrDefault(emptyList())
    }

    /**
     * Deletes the named profile from disk (cookies, localStorage, IndexedDB,
     * cache). Refuses to delete "Default". AndroidX WebKit throws if a live
     * WebView still uses the profile; callers must close/rehost that tab
     * first. Returns true if deleted or already absent.
     */
    fun deleteProfile(profileName: String?): Boolean {
        val safeName = sanitizeProfileName(profileName) ?: return false
        if (!isMultiProfileSupported()) return false
        return runCatching {
            val store = ProfileStore.getInstance()
            if (store.getProfile(safeName) == null) {
                true
            } else {
                store.deleteProfile(safeName)
            }
        }.getOrDefault(false)
    }

    /**
     * Clears cookies and WebStorage inside a single isolated profile without
     * affecting the Default profile (PreviewFragment) or any other account.
     */
    fun clearProfileDataBlocking(
        profileName: String,
        timeoutMs: Long = 5_000L,
    ): Boolean {
        val safeName = sanitizeProfileName(profileName) ?: return false
        if (!isMultiProfileSupported()) return false
        val storageCleared = runCatching {
            webStorageFor(safeName).deleteAllData()
        }.isSuccess
        val manager = cookieManagerFor(safeName)
        val latch = java.util.concurrent.CountDownLatch(1)
        runCatching {
            manager.removeAllCookies { latch.countDown() }
            manager.flush()
        }.onFailure {
            return false
        }
        val cookiesCleared = try {
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return storageCleared && cookiesCleared
    }
}
