package com.farid.websitebuilder.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import com.farid.websitebuilder.R
import com.farid.websitebuilder.core.Prefs
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.BreakIterator
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Agent avatar storage: one user-chosen photo, copied into app-private
 * storage, or a generated initial-on-gradient avatar when none is set.
 *
 * ## Picking (permission-free)
 * [createPickIntent] uses `ACTION_OPEN_DOCUMENT` for images. The system
 * picker grants a temporary read grant for the chosen item only, so the app
 * needs NO `READ_MEDIA_IMAGES` / storage permission and no manifest change.
 * Because [importFromUri] copies + re-encodes the image immediately, no
 * persistable URI permission is taken either — the original can be deleted
 * from the gallery afterwards and the avatar keeps working.
 * [createFallbackPickIntent] (`ACTION_PICK`) is only for devices whose
 * DocumentsUI is missing/disabled.
 *
 * ## Storage
 * The image is centre-cropped square, downscaled to at most [MAX_DIM_PX],
 * EXIF-rotated upright, flattened onto the app surface colour and written
 * as JPEG to `filesDir/avatar/agent_avatar.jpg` (atomic tmp-file + rename,
 * so a failed import never destroys the previous avatar). The absolute path
 * + update time are persisted in the `agent_avatar` SharedPreferences file
 * (kept separate from [Prefs] so this slice does not edit core/Prefs.kt;
 * the assistant *name* is still read from [Prefs] for the default initial).
 * [clearAvatar] deletes the file and the prefs entry (reset to default).
 *
 * ## Threading
 * [importFromUri] and a cold [loadCustomBitmap] do disk + decode work: call
 * them off the main thread, or use the `…Async` variants (callbacks are
 * delivered on the main thread). [notificationLargeIcon] is cached after
 * first use; its first call may decode the 512px JPEG (a few ms).
 * Bitmaps handed out here are owned by the cache — draw them, never
 * recycle or mutate them.
 * Locking (wave-3 M): only the file-mutating operations (import,
 * clear) take the import lock, so they can never rename over or
 * resurrect each other. The bitmap/icon caches are lock-free
 * ([AvatarCache]): [peekCachedBitmap] runs on the main thread for
 * first-frame drawing and must never block behind a 64 MB import
 * copy/decode; it returns the previous avatar (or null) while an
 * import is in flight.
 *
 * ## Hook lines (do not edit those files from this slice — for the integrator)
 *
 * Chat header — `res/layout/activity_main.xml`, inside the top bar between
 * `btnMenu` and `tvTitle`:
 * ```xml
 * <com.farid.websitebuilder.ui.AvatarView
 *     android:id="@+id/avatarHeader"
 *     android:layout_width="36dp"
 *     android:layout_height="36dp"
 *     android:layout_marginStart="2dp"
 *     android:layout_marginEnd="8dp"
 *     android:contentDescription="Assistant photo — tap to change" />
 * ```
 * `ui/MainActivity.kt` (field, so the result launcher registers before
 * STARTED; then wire in `onCreate`, refresh in `onResume`):
 * ```kotlin
 * private val avatarPicker = AvatarPickerController(this) { refreshAvatars() }
 * // in onCreate, after findViewById calls:
 * findViewById<AvatarView>(R.id.avatarHeader).setOnClickListener { avatarPicker.showDialog() }
 * // helper + call it from onResume() too (avatar may change elsewhere):
 * private fun refreshAvatars() {
 *     val name = Prefs.get(this).assistantName
 *     findViewById<AvatarView>(R.id.avatarHeader).refresh(name)
 *     activityFeed?.refreshAvatar(name, agentWorking)
 * }
 * ```
 * Working panel — `ui/WorkingPanel.kt` already consumes this store
 * (`assistantDisplayName` / `peekCachedBitmap` / `defaultBitmap` /
 * `loadCustomBitmapAsync` / `hasCustomAvatar` / `lastUpdatedAtMs`) and
 * exposes `WorkingPanelHandle.refreshAvatar()`; MainActivity only wires
 * `onEditAvatarClick = { avatarPicker.showDialog() }` in
 * `WorkingPanelHooks` and calls `workingPanel?.refreshAvatar()` from the
 * picker's `onChanged` (see WorkingPanel's own hook KDoc). For any other
 * programmatic header (e.g. ActivityFeed), embed
 * `AvatarView.create(context, sizeDp = 28f, showStatusDot = true)`, set
 * `isWorking` from the running state, and call `refresh(name)` on change.
 *
 * Notifications — `bg/Notifications.kt`: `import com.farid.websitebuilder.ui.AvatarStore`,
 * then in `agentWorkNotification(...)` and `agentDoneNotification(...)`
 * builders add `.setLargeIcon(AvatarStore.notificationLargeIcon(context))`,
 * and in `liveCallNotification(...)` add
 * `.setIcon(AvatarStore.personIcon(context))` to the `Person.Builder`.
 * Deliberately do NOT add it to the `setPublicVersion(...)` builders:
 * the lock-screen version stays generic, matching the existing
 * `VISIBILITY_PRIVATE` handling there.
 */
object AvatarStore {

    /** Stored avatar edge length cap; 512px is plenty for header + large icon. */
    const val MAX_DIM_PX = 512

    /** Default notification large-icon edge length. */
    const val NOTIFICATION_ICON_PX = 256

    const val DEFAULT_NAME_BN = "Assistant"

    private const val PREFS_NAME = "agent_avatar"
    private const val KEY_PATH = "agent_avatar_path"
    private const val KEY_UPDATED_AT = "agent_avatar_updated_at_ms"
    private const val DIR_NAME = "avatar"
    private const val FILE_NAME = "agent_avatar.jpg"
    private const val TMP_NAME = "agent_avatar.jpg.tmp"
    private const val IMPORT_TMP_NAME = "agent_avatar_import.tmp"
    /** Single-copy cap: a picked "photo" larger than this is refused. */
    private const val MAX_IMPORT_BYTES = 64L * 1024 * 1024
    private const val JPEG_QUALITY = 88
    private const val MIN_SIDE_PX = 48
    // Indic virama/halant code points that join the next consonant.
    private val VIRAMAS = setOf(
        0x094D, 0x09CD, 0x0A4D, 0x0ACD, 0x0B4D, 0x0BCD, 0x0C4D, 0x0CCD,
        0x0D4D,
    )

    /** Import failure with a user-showable message. */
    class AvatarImportException(messageBn: String) : Exception(messageBn)

    data class ImportResult(
        val file: File,
        val widthPx: Int,
        val heightPx: Int,
        val sizeBytes: Long,
    )

    /**
     * Serializes only the file-mutating operations (import, clear,
     * corrupt-file self-heal). Never taken by cache reads: peek/load/
     * notification-icon are lock-free (wave-3 M).
     */
    private val importLock = ReentrantLock()
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "avatar-io").apply { isDaemon = true }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    // Lock-free caches. Key = path|lastModified|length of the file.
    private val bitmapCache = AvatarCache<Bitmap>()
    private val largeIconCache = AvatarCache<Bitmap>()

    // ------------------------------------------------------------------ pick

    /**
     * Permission-free system photo picker intent. Launch it (directly or via
     * [AvatarPickerController]) and pass the returned `data.data` Uri to
     * [importFromUriAsync]. No permission request, no manifest entry.
     */
    fun createPickIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "image/*"
        // Still images only in practice: animated GIF/WebP import as their
        // first frame via BitmapFactory; SVG/HEIC decode only where the
        // device supports them and are rejected cleanly otherwise.
        putExtra(
            Intent.EXTRA_MIME_TYPES,
            arrayOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif"),
        )
    }

    /** Fallback for devices without a working DocumentsUI. Also permission-free. */
    fun createFallbackPickIntent(): Intent =
        Intent(Intent.ACTION_PICK).apply { type = "image/*" }

    // --------------------------------------------------------------- queries

    /** Assistant display name for the default avatar; never blank. */
    fun assistantDisplayName(context: Context): String =
        Prefs.get(context).assistantName.trim().ifBlank { DEFAULT_NAME_BN }

    fun hasCustomAvatar(context: Context): Boolean = resolveAvatarFile(context) != null

    /** Persisted absolute path of the custom avatar, or null when default. */
    fun avatarPath(context: Context): String? = resolveAvatarFile(context)?.absolutePath

    /** Epoch ms of the last successful import; 0 when never / reset. */
    fun lastUpdatedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_UPDATED_AT, 0L)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun avatarDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME)

    private fun avatarFile(context: Context): File = File(avatarDir(context), FILE_NAME)

    /**
     * The stored file, or null. The persisted path is honoured only when it
     * still points inside our private avatar dir (a tampered/restored prefs
     * value must not make us read arbitrary files); if prefs were lost but
     * the file survived, the fixed location is used as a fallback.
     */
    private fun resolveAvatarFile(context: Context): File? {
        val dir = avatarDir(context)
        val stored = prefs(context).getString(KEY_PATH, null)
        if (!stored.isNullOrBlank()) {
            val candidate = File(stored)
            val inside = runCatching {
                candidate.canonicalPath.startsWith(dir.canonicalPath + File.separator)
            }.getOrDefault(false)
            if (inside && candidate.isFile && candidate.length() > 0L) return candidate
        }
        val fixed = avatarFile(context)
        return fixed.takeIf { it.isFile && it.length() > 0L }
    }

    // ---------------------------------------------------------------- import

    /**
     * Copy [uri] into private storage as the new avatar. Blocking: call off
     * the main thread. On any failure throws [AvatarImportException] with a
     * Bengali message and leaves the previous avatar untouched.
     */
    fun importFromUri(context: Context, uri: Uri): ImportResult {
        // Whole import under the import lock (slice M): previously
        // only the rename/prefs/cache tail was locked, so two
        // imports (or an import racing clearAvatar) shared one tmp
        // file and could rename each other's bytes / resurrect a
        // cleared avatar. The lock is import-only (wave-3 M):
        // cache/peek reads stay lock-free and keep serving the
        // previous avatar instead of blocking the main thread
        // behind the copy/decode.
        importLock.lock()
        try {
            return importFromUriLocked(context, uri)
        } finally {
            importLock.unlock()
        }
    }

    private fun importFromUriLocked(context: Context, uri: Uri): ImportResult {
        val appContext = context.applicationContext
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "content" && scheme != "file" && scheme != "android.resource") {
            throw AvatarImportException("This photo couldn't be opened — please choose a photo from the gallery.")
        }
        val mime = runCatching { appContext.contentResolver.getType(uri) }.getOrNull()
        if (mime != null && !mime.startsWith("image/") && mime != "application/octet-stream") {
            throw AvatarImportException("This isn't a photo — please choose a photo.")
        }

        // Single copy (slice M): the picked stream is read exactly
        // once into a bounded private temp file; EXIF, bounds and
        // decode all read that file. Opening the provider stream
        // three times could see three different images (or fail on
        // one-shot providers) and had no byte cap at all.
        val dir = avatarDir(appContext)
        if (!dir.exists() && !dir.mkdirs()) {
            throw AvatarImportException("The photo couldn't be saved — please try again.")
        }
        val importTmp = File(dir, IMPORT_TMP_NAME)
        try {
            val copied = try {
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: throw AvatarImportException(
                        "The photo couldn't be opened — please choose another photo.",
                    )
                input.use { stream ->
                    FileOutputStream(importTmp).use { out ->
                        copyBounded(stream, out, MAX_IMPORT_BYTES)
                    }
                }
            } catch (e: AvatarImportException) {
                throw e
            } catch (e: Exception) {
                // SecurityException (grant revoked), FileNotFound, provider died…
                throw AvatarImportException("The photo couldn't be opened — please choose another photo.")
            }
            if (copied == 0L) {
                throw AvatarImportException("The photo couldn't be opened — please choose another photo.")
            }
            return importFromCopiedFile(appContext, importTmp, dir)
        } finally {
            runCatching { importTmp.delete() }
        }
    }

    /** Decode/crop/write tail of an import; caller holds [importLock]. */
    private fun importFromCopiedFile(
        appContext: Context,
        source: File,
        dir: File,
    ): ImportResult {
        val orientation = readExifOrientation(source)
        val decoded = try {
            decodeSampled(source)
        } catch (e: AvatarImportException) {
            throw e
        } catch (e: Exception) {
            throw AvatarImportException("The photo couldn't be opened — please choose another photo.")
        }
        val upright = applyOrientation(decoded, orientation)
        val square = try {
            centreCropSquare(upright)
        } catch (e: Exception) {
            // Recycle every intermediate on failure (was leaking upright).
            if (upright !== decoded) upright.recycle()
            decoded.recycle()
            throw e
        }
        val flattened = try {
            flatten(appContext, square)
        } catch (e: Exception) {
            listOf(square, upright, decoded).distinct().forEach { it.recycle() }
            throw e
        }
        // Intermediates that are not the kept bitmap are done now.
        listOf(square, upright, decoded).distinct()
            .filter { it !== flattened }
            .forEach { it.recycle() }

        val tmp = File(dir, TMP_NAME)
        val dest = File(dir, FILE_NAME)
        try {
            FileOutputStream(tmp).use { out ->
                if (!flattened.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    throw AvatarImportException("The photo couldn't be saved — please try again.")
                }
                out.flush()
                runCatching { out.fd.sync() }
            }
            // Verify what we wrote actually decodes before replacing the old one.
            val check = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.absolutePath, check)
            if (check.outWidth <= 0 || check.outHeight <= 0 || tmp.length() == 0L) {
                throw AvatarImportException("The photo couldn't be saved — please try again.")
            }
            // Import lock already held for the whole import.
            // Same-directory rename replaces atomically on Android/Linux.
            if (!tmp.renameTo(dest)) {
                throw AvatarImportException("The photo couldn't be saved — please try again.")
            }
            // commit(), not apply(): we are on a background thread and
            // the path must survive an immediate process kill.
            prefs(appContext).edit()
                .putString(KEY_PATH, dest.absolutePath)
                .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
                .commit()
            // Publish last, lock-free: until here peek either served
            // the previous avatar or missed on the new file's key.
            // publishNew bumps the generation so a load that started
            // before the import cannot republish the old bitmap.
            bitmapCache.publishNew(cacheKey(dest), flattened)
            largeIconCache.invalidate()
        } catch (e: Exception) {
            tmp.delete()
            if (bitmapCache.peekValue() !== flattened) flattened.recycle()
            if (e is AvatarImportException) throw e
            throw AvatarImportException("The photo couldn't be saved — please try again.")
        }
        return ImportResult(dest, flattened.width, flattened.height, dest.length())
    }

    /** [importFromUri] on the IO thread; [onResult] runs on the main thread. */
    fun importFromUriAsync(
        context: Context,
        uri: Uri,
        onResult: (Result<ImportResult>) -> Unit,
    ) {
        val appContext = context.applicationContext
        ioExecutor.execute {
            val result = runCatching { importFromUri(appContext, uri) }
            mainHandler.post { onResult(result) }
        }
    }

    /**
     * Reset to the generated default avatar: deletes the stored file and the
     * persisted path. Cheap (one small file), safe to call on the main thread.
     * Returns true when a custom avatar existed.
     */
    /** [clearAvatar] on the IO thread; [onDone] runs on the main thread. */
    fun clearAvatarAsync(context: Context, onDone: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        ioExecutor.execute {
            val existed = runCatching { clearAvatar(appContext) }
                .getOrDefault(false)
            mainHandler.post { onDone(existed) }
        }
    }

    /** Blocking (disk + prefs commit): prefer [clearAvatarAsync] on UI. */
    fun clearAvatar(context: Context): Boolean {
        val appContext = context.applicationContext
        // Import lock: a clear racing an import must not delete the
        // tmp files mid-copy or be undone by the import's rename.
        // Cache reads never take this lock (wave-3 M).
        importLock.lock()
        try {
            val existed = resolveAvatarFile(appContext) != null
            // Invalidate first (generation bump): a load that started
            // before the clear can no longer publish the cleared
            // avatar back into the cache.
            bitmapCache.invalidate()
            largeIconCache.invalidate()
            avatarFile(appContext).delete()
            File(avatarDir(appContext), TMP_NAME).delete()
            File(avatarDir(appContext), IMPORT_TMP_NAME).delete()
            prefs(appContext).edit().remove(KEY_PATH).remove(KEY_UPDATED_AT).commit()
            return existed
        } finally {
            importLock.unlock()
        }
    }

    // ----------------------------------------------------------------- load

    /**
     * The custom avatar bitmap, or null when none is set (draw the default).
     * First call after process start decodes the stored JPEG; later calls
     * return the cache. A corrupt stored file self-heals: it is deleted and
     * null is returned so the default shows instead of a broken image.
     * Returned bitmap is cache-owned — do not recycle/mutate.
     */
    fun loadCustomBitmap(context: Context): Bitmap? {
        val appContext = context.applicationContext
        // Lock-free (wave-3 M): decode outside the import lock. The
        // generation captured here is checked at publish time, so
        // an import/clear landing during the decode wins and this
        // (now stale) bitmap is returned to the caller but never
        // cached over the newer state.
        val generation = bitmapCache.currentGeneration()
        val file = resolveAvatarFile(appContext) ?: return null
        val key = cacheKey(file)
        bitmapCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        val decoded = runCatching {
            BitmapFactory.decodeFile(file.absolutePath)
        }.getOrNull()
        if (decoded == null) {
            healCorruptAvatar(appContext, file, key)
            return null
        }
        bitmapCache.publish(key, decoded, generation)
        return decoded
    }

    /**
     * Corrupt/truncated stored file: drop it so every surface falls
     * back to the generated default instead of failing forever.
     * Deleting is a file mutation, so it re-validates under the
     * import lock — but only via tryLock (wave-3 M): if an import
     * or clear is in flight it owns the file state and this stale
     * heal must neither block behind it nor delete the avatar it
     * is installing. The key re-check inside the lock ensures the
     * file that failed to decode is still the file on disk.
     */
    private fun healCorruptAvatar(appContext: Context, file: File, key: String) {
        if (!importLock.tryLock()) return
        try {
            val current = resolveAvatarFile(appContext) ?: return
            if (cacheKey(current) != key) return
            file.delete()
            prefs(appContext).edit().remove(KEY_PATH).remove(KEY_UPDATED_AT).commit()
            bitmapCache.invalidate()
            largeIconCache.invalidate()
        } finally {
            importLock.unlock()
        }
    }

    /**
     * Cached bitmap only, never decodes — for first-frame drawing.
     * Lock-free (wave-3 M): safe on the main thread even while an
     * import is copying/decoding on the IO thread; during an import
     * it serves the previous avatar, then misses (null) once the
     * file is renamed until the new bitmap is published.
     */
    fun peekCachedBitmap(context: Context): Bitmap? {
        val file = resolveAvatarFile(context.applicationContext) ?: return null
        return bitmapCache.get(cacheKey(file))?.takeIf { !it.isRecycled }
    }

    /** [loadCustomBitmap] on the IO thread; [onLoaded] runs on the main thread. */
    fun loadCustomBitmapAsync(context: Context, onLoaded: (Bitmap?) -> Unit) {
        val appContext = context.applicationContext
        ioExecutor.execute {
            val bitmap = runCatching { loadCustomBitmap(appContext) }.getOrNull()
            mainHandler.post { onLoaded(bitmap) }
        }
    }

    private fun cacheKey(file: File): String =
        "${file.absolutePath}|${file.lastModified()}|${file.length()}"

    // ------------------------------------------------------- default avatar

    /**
     * First grapheme cluster of [name] (so Bengali "মিলি" → "মি", not a
     * broken half-letter), upper-cased for Latin names. Blank → "A".
     */
    fun initialFor(name: String?): String {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return initialFor(DEFAULT_NAME_BN)
        // Manual grapheme: base + combining marks, virama/ZWJ conjunct
        // chains (ক্ষ = ক + ্ + ষ), flag pairs, skin-tone modifiers.
        // BreakIterator splits Bengali vowel signs on some JDKs (CI).
        var start = 0
        // A leading combining mark has no base: skip to the first base
        // so the initial is never invisible.
        while (start < trimmed.length) {
            val cp = trimmed.codePointAt(start)
            val type = Character.getType(cp)
            if (type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt()
            ) {
                start += Character.charCount(cp)
            } else {
                break
            }
        }
        if (start >= trimmed.length) return initialFor(DEFAULT_NAME_BN)
        var end = start + Character.charCount(trimmed.codePointAt(start))
        // Regional-indicator flag: keep the pair together.
        val firstCp = trimmed.codePointAt(start)
        if (firstCp in 0x1F1E6..0x1F1FF && end < trimmed.length &&
            trimmed.codePointAt(end) in 0x1F1E6..0x1F1FF
        ) {
            end += Character.charCount(trimmed.codePointAt(end))
        }
        while (end < trimmed.length) {
            val cp = trimmed.codePointAt(end)
            val type = Character.getType(cp)
            val isMark = type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt() ||
                cp in 0x1F3FB..0x1F3FF || // skin-tone modifier
                cp == 0xFE0E || cp == 0xFE0F // variation selectors
            if (isMark) {
                end += Character.charCount(cp)
                // Virama (U+09CD and Indic range) / ZWJ join the NEXT
                // consonant into this cluster: consume it too, then
                // keep consuming its marks (loop continues).
                if (cp in VIRAMAS &&
                    end < trimmed.length
                ) {
                    end += Character.charCount(trimmed.codePointAt(end))
                }
            } else if (cp == 0x200D) {
                end += Character.charCount(cp)
                if (end < trimmed.length) {
                    end += Character.charCount(trimmed.codePointAt(end))
                }
            } else {
                break
            }
        }
        val cluster = trimmed.substring(start, end)
        return cluster.uppercase(Locale.ROOT)
    }

    // Identity gradient pairs (brand indigo first). Deliberately the
    // same in light and dark mode — like the launcher-icon colours in
    // colors.xml — because the initial is always white on a saturated
    // dark gradient (AA on every pair), so the avatar reads identically
    // on either surface. These are not surface/text colours; do not
    // "theme" them per mode or the same name would change identity.
    private val GRADIENTS = arrayOf(
        intArrayOf(0xFF4338CA.toInt(), 0xFF0369A1.toInt()), // indigo → sky
        intArrayOf(0xFF5B21B6.toInt(), 0xFF9D174D.toInt()), // violet → rose
        intArrayOf(0xFF065F46.toInt(), 0xFF0F766E.toInt()), // emerald → teal
        intArrayOf(0xFF1E3A8A.toInt(), 0xFF155E75.toInt()), // blue → cyan
        intArrayOf(0xFF78350F.toInt(), 0xFF92400E.toInt()), // amber-brown
    )

    /** Deterministic gradient for [name] (same name → same colours). */
    fun gradientColorsFor(name: String?): IntArray {
        val key = name?.trim().orEmpty().ifBlank { DEFAULT_NAME_BN }
        return GRADIENTS[Math.floorMod(key.hashCode(), GRADIENTS.size)].copyOf()
    }

    /**
     * Draw the generated default avatar (gradient circle + initial) into
     * [bounds] without allocating a bitmap — used by [AvatarView.onDraw].
     */
    fun drawDefaultAvatar(canvas: Canvas, bounds: RectF, name: String?) {
        val size = min(bounds.width(), bounds.height())
        if (size <= 0f) return
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        val radius = size / 2f
        val colors = gradientColorsFor(name)
        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cx - radius, cy - radius, cx + radius, cy + radius,
                colors[0], colors[1], Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(cx, cy, radius, circlePaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            textSize = size * 0.42f
        }
        val metrics = textPaint.fontMetrics
        val baseline = cy - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(initialFor(name), cx, baseline, textPaint)
    }

    /** Generated default avatar as a circular bitmap (transparent corners). */
    fun defaultBitmap(sizePx: Int, name: String?): Bitmap {
        val size = sizePx.coerceIn(1, 1024)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawDefaultAvatar(
            Canvas(bitmap),
            RectF(0f, 0f, size.toFloat(), size.toFloat()),
            name,
        )
        return bitmap
    }

    /** Circular-cropped copy of [source] at [sizePx] (source is not recycled). */
    fun circularBitmap(source: Bitmap, sizePx: Int): Bitmap {
        val size = sizePx.coerceIn(1, 1024)
        // Centre-crop square first: never stretch a non-square source.
        val side = min(source.width, source.height)
        val cropped = if (source.width == source.height) {
            source
        } else {
            Bitmap.createBitmap(
                source,
                (source.width - side) / 2,
                (source.height - side) / 2,
                side,
                side,
            )
        }
        val scaled = if (cropped.width == size && cropped.height == size) {
            cropped
        } else {
            Bitmap.createScaledBitmap(cropped, size, size, true)
        }
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = android.graphics.BitmapShader(
                scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        if (scaled !== source && scaled !== cropped) scaled.recycle()
        if (cropped !== source && cropped !== scaled) cropped.recycle()
        return out
    }

    // ------------------------------------------------------------ notification

    /**
     * Bitmap for `NotificationCompat.Builder.setLargeIcon(...)`: the custom
     * photo circular-cropped, or the generated default. Cached; the returned
     * bitmap is cache-owned — do not recycle it.
     */
    fun notificationLargeIcon(
        context: Context,
        sizePx: Int = NOTIFICATION_ICON_PX,
        name: String? = null,
    ): Bitmap {
        val appContext = context.applicationContext
        val displayName = name ?: assistantDisplayName(appContext)
        // Resolve the file key BEFORE loading (wave-3 M): if an
        // import lands during the load, the icon built here is
        // labelled with the old file's key and the next call
        // rebuilds — never the reverse (new label, stale icon).
        // Lock-free throughout; concurrent builders may duplicate
        // the crop, last publish wins.
        val generation = largeIconCache.currentGeneration()
        val fileKey = resolveAvatarFile(appContext)?.let { cacheKey(it) }
        val custom = loadCustomBitmap(appContext)
        val key = "${if (custom != null) fileKey ?: "custom" else "default"}" +
            "|$sizePx|$displayName"
        largeIconCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        val icon = if (custom != null) {
            circularBitmap(custom, sizePx)
        } else {
            defaultBitmap(sizePx, displayName)
        }
        largeIconCache.publish(key, icon, generation)
        return icon
    }

    /** Icon for `Person.Builder.setIcon(...)` in the live-call notification. */
    fun personIcon(context: Context, sizePx: Int = NOTIFICATION_ICON_PX): IconCompat =
        IconCompat.createWithBitmap(notificationLargeIcon(context, sizePx))

    // ------------------------------------------------------------- internals

    private fun readExifOrientation(source: File): Int = runCatching {
        ExifInterface(source.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    /**
     * Copy [input] to [output], refusing more than [maxBytes]
     * (slice M). Returns bytes copied. Pure IO; unit-tested.
     */
    internal fun copyBounded(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
    ): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw AvatarImportException(
                    "The photo is too large — please choose a smaller photo.",
                )
            }
            output.write(buffer, 0, read)
        }
        output.flush()
        return total
    }

    private fun decodeSampled(source: File): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw AvatarImportException(
                "The photo couldn't be read — please choose another photo. (JPG/PNG photos work best.)",
            )
        }
        val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        if (pixels > 500_000_000L) {
            throw AvatarImportException("The photo is too large — please choose a smaller photo.")
        }
        // Power-of-two sampling: decoded longest edge lands in (512, 2048],
        // so a 200MP photo never allocates its full bitmap on a 4GB phone.
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= MAX_DIM_PX * 2) sample *= 2

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(source.absolutePath, options)
        return decoded ?: throw AvatarImportException(
            "The photo couldn't be read — please choose another photo. (JPG/PNG photos work best.)",
        )
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    private fun centreCropSquare(bitmap: Bitmap): Bitmap {
        val side = min(bitmap.width, bitmap.height)
        if (side < MIN_SIDE_PX) {
            throw AvatarImportException("The photo is too small — please choose a larger photo.")
        }
        val target = min(side, MAX_DIM_PX)
        val x = (bitmap.width - side) / 2
        val y = (bitmap.height - side) / 2
        if (target == side && x == 0 && y == 0) return bitmap
        val scale = target.toFloat() / side.toFloat()
        val matrix = Matrix().apply { postScale(scale, scale) }
        return Bitmap.createBitmap(bitmap, x, y, side, side, matrix, true)
    }

    /**
     * Composite onto the current mode's surface colour (R.color.surface,
     * light/dark twin) so JPEG storage loses no alpha edge. The old
     * hard-coded dark navy baked a dark background into transparent
     * PNGs even in light mode. Note the colour is baked at import time:
     * flipping the system theme afterwards does not re-flatten an
     * already-stored avatar (re-import to refresh it).
     */
    private fun flatten(context: Context, bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(ContextCompat.getColor(context, R.color.surface))
        canvas.drawBitmap(bitmap, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** dp → px helper shared with [AvatarView] (kept here to avoid a util file). */
    internal fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).roundToInt()
}

/**
 * Lock-free single-entry cache with generation invalidation
 * (wave-3 M). Readers ([get]/[peekValue]) never block, so the
 * main-thread avatar peek cannot stall behind an import.
 *
 * Writers: [publishNew] (import) and [invalidate] (clear/heal)
 * bump the generation; a plain [publish] (load/icon build) only
 * lands when the generation it captured at start is still current.
 * The generation is stored in the entry and re-checked on read,
 * so even a publish that races an invalidate (checked, then the
 * invalidate lands, then the entry is set) can never be served:
 * its generation is stale. Key checking on read additionally
 * means a torn/stale entry misses instead of serving the wrong
 * avatar. Pure concurrency logic; unit-tested with a stand-in
 * value type.
 */
internal class AvatarCache<T> {

    private data class Entry<T>(
        val key: String,
        val value: T,
        val generation: Long,
    )

    private val entry = AtomicReference<Entry<T>?>(null)
    private val generation = AtomicLong(0L)

    fun currentGeneration(): Long = generation.get()

    /** Value for [key], or null on miss/stale generation. Lock-free. */
    fun get(key: String): T? {
        val current = entry.get() ?: return null
        if (current.generation != generation.get() || current.key != key) {
            return null
        }
        return current.value
    }

    /** Current value regardless of key, or null. Lock-free. */
    fun peekValue(): T? {
        val current = entry.get() ?: return null
        if (current.generation != generation.get()) return null
        return current.value
    }

    /**
     * Publish a value loaded under [expectedGeneration]. Returns
     * false (and the entry is never served) when an import/clear
     * bumped the generation meanwhile.
     */
    fun publish(key: String, value: T, expectedGeneration: Long): Boolean {
        if (expectedGeneration != generation.get()) return false
        entry.set(Entry(key, value, expectedGeneration))
        return expectedGeneration == generation.get()
    }

    /** Publish as the new current value, invalidating older loads. */
    fun publishNew(key: String, value: T) {
        val newGeneration = generation.incrementAndGet()
        entry.set(Entry(key, value, newGeneration))
    }

    /** Drop the entry and invalidate every in-flight load publish. */
    fun invalidate() {
        generation.incrementAndGet()
        entry.set(null)
    }
}
