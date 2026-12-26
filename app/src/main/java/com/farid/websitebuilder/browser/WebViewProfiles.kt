package com.farid.websitebuilder.browser

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File
import java.util.Locale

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

    /**
     * Returns non-default profile names present on disk that are not in
     * [knownProfileNames]. Must be called on the UI thread (ProfileStore).
     */
    fun findOrphanProfiles(knownProfileNames: Set<String>): List<String> =
        listProfileNames().filterNot { it in knownProfileNames }

    /**
     * Best-effort disk usage estimate (bytes) for an isolated WebView
     * profile directory under the app sandbox. Safe to call on Dispatchers.IO.
     */
    fun estimateProfileBytes(context: Context, profileName: String?): Long {
        val safeName = sanitizeProfileName(profileName) ?: return 0L
        val appDataDir = runCatching { File(context.applicationInfo.dataDir) }.getOrNull()
            ?: return 0L
        val webViewRoot = File(appDataDir, "app_webview")
        if (!webViewRoot.isDirectory) return 0L
        val candidates = listOf(
            File(webViewRoot, "WebViewProfile_$safeName"),
            File(webViewRoot, "Profile_$safeName"),
            File(webViewRoot, safeName),
        ).filter { it.isDirectory }
        val matchDirs = if (candidates.isNotEmpty()) {
            candidates
        } else {
            webViewRoot.listFiles().orEmpty().filter { dir ->
                dir.isDirectory && dir.name.contains(safeName, ignoreCase = false)
            }
        }
        var total = 0L
        for (dir in matchDirs) {
            total += directoryBytesBounded(dir)
        }
        return total
    }

    private fun directoryBytesBounded(root: File, maxFiles: Int = 2_000): Long {
        var total = 0L
        var visited = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty() && visited < maxFiles) {
            val current = stack.removeLast()
            val children = runCatching { current.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                if (visited >= maxFiles) break
                visited++
                if (child.isDirectory) {
                    stack.addLast(child)
                } else {
                    total += runCatching { child.length() }.getOrDefault(0L)
                }
            }
        }
        return total
    }

    /** Human-readable storage string (e.g. "0 B", "14.2 KB", "1.8 MB"). */
    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1_024L -> "$safe B"
            safe < 1_024L * 1_024L ->
                String.format(Locale.US, "%.1f KB", safe / 1_024.0)
            safe < 1_024L * 1_024L * 1_024L ->
                String.format(Locale.US, "%.1f MB", safe / (1_024.0 * 1_024.0))
            else ->
                String.format(Locale.US, "%.2f GB", safe / (1_024.0 * 1_024.0 * 1_024.0))
        }
    }
}
