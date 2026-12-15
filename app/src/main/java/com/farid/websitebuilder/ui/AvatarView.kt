package com.farid.websitebuilder.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Circular agent avatar: the user's chosen photo when one is set in
 * [AvatarStore], otherwise the generated initial-on-gradient default.
 *
 * Usable from XML (`<com.farid.websitebuilder.ui.AvatarView …/>`, e.g. the
 * chat header) or from code via [create] (e.g. the working/activity panel
 * header, which is built programmatically). Call [refresh] after the avatar
 * or the assistant name changes, and once when the screen resumes; the
 * default avatar draws immediately and the photo swaps in when its
 * (cached / async) load finishes, so there is never a blank circle.
 *
 * An optional status dot (bottom-right) shows agent state in the working
 * panel: amber while [isWorking], emerald otherwise. It is off by default
 * so the chat header stays clean.
 *
 * UI strings are kept in this file (not res/values/strings.xml) so this
 * slice touches no shared resource file; move them to strings.xml during
 * integration if desired: avatar_title "Assistant photo",
 * avatar_pick "Choose a photo", avatar_reset "Restore default photo",
 * avatar_saved "Assistant photo saved",
 * avatar_reset_done "Default photo restored".
 * Chrome is English; only the nested reset-to-default confirmation
 * (destructive: it deletes the chosen photo) stays Bengali.
 *
 * Integration hooks (header / working panel / notifications) are documented
 * in [AvatarStore]'s KDoc — this slice deliberately does not edit
 * MainActivity, ActivityFeed, Notifications or any layout.
 */
class AvatarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** Name whose initial/gradient the default avatar shows. */
    var avatarName: String = AvatarStore.assistantDisplayName(context)
        set(value) {
            field = value.ifBlank { AvatarStore.DEFAULT_NAME_BN }
            invalidate()
        }

    /** Show the bottom-right status dot (working panel). */
    var showStatusDot: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /** Dot colour: amber while working, emerald when idle/done. */
    var isWorking: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (showStatusDot) invalidate()
            }
        }

    /** Ring stroke width in dp; 0 hides the ring. */
    var ringWidthDp: Float = 1f
        set(value) {
            field = value.coerceAtLeast(0f)
            invalidate()
        }

    private var customBitmap: Bitmap? = null
    private var loadGeneration = 0
    private var loadInFlight = false
    /** A refresh arrived while a load was in flight (or detached):
     *  re-run refresh when that load lands instead of swallowing it
     *  and showing the stale/default avatar (pass-3 M7). */
    private var pendingRefresh = false
    /** Bitmap set directly via [setCustomBitmap]; store refreshes
     *  owed by dropped loads must not overwrite that preview. */
    private var explicitBitmap = false
    // Pass-5 L9: identity (path + updated-at) of a custom avatar
    // whose decode already failed; detach/reattach must not retry
    // the same corrupt file forever. A re-import changes the
    // updated-at stamp and clears the way.
    private var failedDecodeKey: String? = null

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ContextCompat.getColor(context, R.color.outline_variant)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val bounds = RectF()
    private val srcRect = Rect()

    init {
        if (contentDescription.isNullOrBlank()) {
            contentDescription = "Assistant photo"
        }
        // First frame: cached photo if we have it, default otherwise;
        // refresh() then loads from disk off the main thread if needed.
        customBitmap = AvatarStore.peekCachedBitmap(context)
        refresh()
    }

    /**
     * Reload from [AvatarStore] (and optionally update the display [name]).
     * Safe on the main thread: disk decode happens async, the default (or
     * the previously shown photo) stays up until the new bitmap arrives.
     */
    fun refresh(name: String? = null) {
        explicitBitmap = false
        // Pass-5 L9: a bare refresh() re-reads the stored name, so
        // rename-to-default does not keep drawing the old initial.
        avatarName = name?.takeIf { it.isNotBlank() }
            ?: AvatarStore.assistantDisplayName(context)
        if (!AvatarStore.hasCustomAvatar(context)) {
            pendingRefresh = false
            failedDecodeKey = null
            loadGeneration++
            customBitmap = null
            invalidate()
            return
        }
        val decodeKey = avatarFailureKey(
            AvatarStore.avatarPath(context),
            AvatarStore.lastUpdatedAtMs(context),
        )
        if (decodeKey != null && decodeKey == failedDecodeKey &&
            AvatarStore.peekCachedBitmap(context) == null
        ) {
            // Same corrupt file as last time: keep the default
            // avatar instead of decoding (and failing) on every
            // attach. Explicit refresh after a re-import has a
            // new updated-at stamp, so it is not blocked.
            pendingRefresh = false
            customBitmap = null
            invalidate()
            return
        }
        AvatarStore.peekCachedBitmap(context)?.let {
            pendingRefresh = false
            loadGeneration++
            customBitmap = it
            invalidate()
            return
        }
        if (loadInFlight) {
            // Avatar changed/cleared externally while decoding: do
            // not swallow this refresh — the in-flight callback
            // re-runs refresh() against the newest store state.
            pendingRefresh = true
            return
        }
        loadInFlight = true
        val generation = ++loadGeneration
        AvatarStore.loadCustomBitmapAsync(context) { bitmap ->
            loadInFlight = false
            if (explicitBitmap) return@loadCustomBitmapAsync
            // Pass-4 L6: keep a landed bitmap that still matches
            // the store cache (same instance peek returns) even if
            // detached / generation-bumped by detach — discarding
            // it forced a redundant decode on reattach. A bitmap
            // that no longer matches the cache is stale (avatar
            // changed mid-load) and is not shown.
            if (bitmap == null && AvatarStore.hasCustomAvatar(context)) {
                failedDecodeKey = decodeKey
            } else if (bitmap != null) {
                failedDecodeKey = null
            }
            val matchesStore = bitmap != null &&
                bitmap === AvatarStore.peekCachedBitmap(context)
            if (matchesStore ||
                (generation == loadGeneration && isAttachedToWindow)
            ) {
                customBitmap = bitmap
                if (isAttachedToWindow) invalidate()
            } else if (!isAttachedToWindow) {
                // Refresh owed on reattach, not a decode now for a
                // view nobody sees.
                pendingRefresh = true
            }
            // Consume a queued refresh only while attached; the
            // peek-cache check in refresh() makes it decode-free
            // when the landed bitmap is already current.
            if (pendingRefresh && isAttachedToWindow) {
                pendingRefresh = false
                refresh()
            }
        }
    }

    /** Show [bitmap] directly (preview), or null for the generated default. */
    fun setCustomBitmap(bitmap: Bitmap?) {
        explicitBitmap = true
        failedDecodeKey = null
        pendingRefresh = false
        loadGeneration++
        customBitmap = bitmap
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // The init-time async load may have landed before attach and
        // been dropped; retry once we are on screen. refresh() also
        // queues itself as pending if a load is still in flight, so
        // detach/reattach can no longer strand the default avatar.
        if (!explicitBitmap && AvatarStore.hasCustomAvatar(context) &&
            (customBitmap == null || pendingRefresh)
        ) {
            refresh()
        }
    }

    override fun onDetachedFromWindow() {
        loadGeneration++
        // The in-flight result will be dropped on generation
        // mismatch; remember that a refresh is owed on reattach.
        if (loadInFlight) pendingRefresh = true
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = AvatarStore.dp(context, DEFAULT_SIZE_DP)
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        // Respect EXACTLY specs per-axis; otherwise stay square.
        if (widthMode == MeasureSpec.EXACTLY ||
            heightMode == MeasureSpec.EXACTLY
        ) {
            setMeasuredDimension(
                resolveSize(desired, widthMeasureSpec),
                resolveSize(desired, heightMeasureSpec),
            )
            return
        }
        val width = resolveSize(desired, widthMeasureSpec)
        val height = resolveSize(desired, heightMeasureSpec)
        val size = min(width, height)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val contentWidth = width - paddingLeft - paddingRight
        val contentHeight = height - paddingTop - paddingBottom
        val size = min(contentWidth, contentHeight).toFloat()
        if (size <= 0f) return
        val left = paddingLeft + (contentWidth - size) / 2f
        val top = paddingTop + (contentHeight - size) / 2f
        bounds.set(left, top, left + size, top + size)
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        val radius = size / 2f

        val bitmap = customBitmap?.takeIf { !it.isRecycled }
        if (bitmap != null) {
            // Centre-crop source square (stored avatars already are square;
            // this also covers previews set via setCustomBitmap).
            val side = min(bitmap.width, bitmap.height)
            val sx = (bitmap.width - side) / 2
            val sy = (bitmap.height - side) / 2
            srcRect.set(sx, sy, sx + side, sy + side)
            clipPath.reset()
            clipPath.addCircle(cx, cy, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawBitmap(bitmap, srcRect, bounds, bitmapPaint)
            canvas.restore()
        } else {
            AvatarStore.drawDefaultAvatar(canvas, bounds, avatarName)
        }

        if (ringWidthDp > 0f) {
            val ringWidth = AvatarStore.dp(context, ringWidthDp).toFloat().coerceAtLeast(1f)
            ringPaint.strokeWidth = ringWidth
            canvas.drawCircle(cx, cy, radius - ringWidth / 2f, ringPaint)
        }

        if (showStatusDot) {
            val dotRadius = (size * 0.11f).coerceAtLeast(3f)
            val offset = (radius - dotRadius * 0.35f) / sqrt(2f)
            val dotCx = cx + offset
            val dotCy = cy + offset
            // Cut-out ring in the background colour so the dot reads as a
            // badge sitting on the avatar edge, not part of the photo.
            dotPaint.color = ContextCompat.getColor(context, R.color.background)
            canvas.drawCircle(dotCx, dotCy, dotRadius + AvatarStore.dp(context, 1.5f), dotPaint)
            dotPaint.color = ContextCompat.getColor(
                context,
                if (isWorking) R.color.warning else R.color.success,
            )
            canvas.drawCircle(dotCx, dotCy, dotRadius, dotPaint)
        }
    }

    companion object {
        const val DEFAULT_SIZE_DP = 40f

        /** Code-created avatar (working panel header, dialog preview, …). */
        fun create(
            context: Context,
            sizeDp: Float = 36f,
            name: String? = null,
            showStatusDot: Boolean = false,
        ): AvatarView = AvatarView(context).apply {
            if (!name.isNullOrBlank()) avatarName = name
            this.showStatusDot = showStatusDot
            val px = AvatarStore.dp(context, sizeDp)
            layoutParams = ViewGroup.MarginLayoutParams(px, px)
        }
    }
}

/**
 * Avatar dialog + import glue. Hosts either use
 * [AvatarPickerController] (recommended; owns the activity-result launcher)
 * or call [showDialog] / [importPicked] from their own result handling.
 */
object AvatarUi {

    /**
     * "Assistant photo" dialog: preview, [onPickRequested] for choosing a photo,
     * reset-to-default when a custom photo exists, and close. After a reset,
     * [onChanged] fires so every visible [AvatarView] can [AvatarView.refresh].
     */
    fun showDialog(
        activity: Activity,
        onPickRequested: () -> Unit,
        onChanged: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val preview = AvatarView.create(activity, sizeDp = 96f)
        val container = FrameLayout(activity).apply {
            val pad = AvatarStore.dp(activity, 20f)
            setPadding(pad, pad, pad, 0)
            addView(
                preview,
                FrameLayout.LayoutParams(
                    AvatarStore.dp(activity, 96f),
                    AvatarStore.dp(activity, 96f),
                    Gravity.CENTER,
                ),
            )
        }
        val hasCustom = AvatarStore.hasCustomAvatar(activity)
        // Non-destructive parent dialog: English chrome. Only the
        // nested reset confirmation below stays Bengali.
        val builder = AlertDialog.Builder(activity)
            .setTitle("Assistant photo")
            .setView(container)
            .setMessage(
                if (hasCustom) {
                    "Choosing a new photo will replace the current one. " +
                        "The photo stays only on this phone."
                } else {
                    "Choose a photo from the gallery. The photo stays " +
                        "only on this phone; no permission is needed."
                },
            )
            .setPositiveButton("Choose a photo") { _, _ -> onPickRequested() }
            .setNegativeButton("Close", null)
        if (hasCustom) {
            builder.setNeutralButton("Restore default photo") { _, _ ->
                // Destructive (deletes the chosen photo), so a
                // Bengali card first (owner order).
                val confirm = AlertDialog.Builder(activity)
                    .setTitle("ডিফল্ট ছবি ফিরিয়ে আনবেন?")
                    .setMessage(
                        "এতে আপনার বেছে নেওয়া ছবিটি ডিলিট হয়ে " +
                            "ডিফল্ট ছবি ফিরে আসবে।",
                    )
                    .setPositiveButton("হ্যাঁ, ডিলিট করে ফিরিয়ে আনুন") { _, _ ->
                        AvatarStore.clearAvatarAsync(activity) {
                            Toast.makeText(
                                activity,
                                "Default photo restored",
                                Toast.LENGTH_SHORT,
                            ).show()
                            onChanged()
                        }
                    }
                    .setNegativeButton("না", null)
                try {
                    confirm.show()
                } catch (_: android.view.WindowManager.BadTokenException) {
                    // Activity finishing under us: nothing to show.
                }
            }
        }
        try {
            builder.show()
        } catch (_: android.view.WindowManager.BadTokenException) {
            // Activity finishing under us: nothing to show.
        }
    }

    /**
     * Import a picked [uri] off the main thread; Toast on success /
     * failure, [onChanged] after a successful save. A null [uri] (picker
     * returned nothing) is reported, not crashed on.
     */
    fun importPicked(activity: Activity, uri: Uri?, onChanged: () -> Unit) {
        if (uri == null) {
            Toast.makeText(activity, "No photo was chosen.", Toast.LENGTH_SHORT).show()
            return
        }
        AvatarStore.importFromUriAsync(activity, uri) { result ->
            result.onSuccess {
                Toast.makeText(activity, "Assistant photo saved", Toast.LENGTH_SHORT).show()
                onChanged()
            }.onFailure { error ->
                val message = (error as? AvatarStore.AvatarImportException)?.message
                    ?: "The photo couldn't be saved — please try again."
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            }
        }
    }
}

/**
 * Owns the permission-free photo-picker launcher for one activity.
 *
 * Construct it as an activity field (or in `onCreate`, before STARTED) so
 * `registerForActivityResult` runs in time:
 * ```kotlin
 * private val avatarPicker = AvatarPickerController(this) { refreshAvatars() }
 * // header avatar click: avatarPicker.showDialog()
 * ```
 * Cancellation is silent (user backed out); an invalid image shows the
 * reason from [AvatarStore] and keeps the previous avatar.
 */
class AvatarPickerController(
    private val activity: ComponentActivity,
    private val onChanged: () -> Unit,
) {
    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            AvatarUi.importPicked(activity, result.data?.data, onChanged)
        }
        // RESULT_CANCELED: user backed out of the picker — nothing to do.
    }

    /** Open the system photo picker (no permission needed). */
    fun launchPicker() {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            launcher.launch(AvatarStore.createPickIntent())
        } catch (_: ActivityNotFoundException) {
            try {
                launcher.launch(AvatarStore.createFallbackPickIntent())
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(
                    activity,
                    "No photo picker app was found on this phone.",
                    Toast.LENGTH_LONG,
                ).show()
            } catch (_: IllegalStateException) {
                Toast.makeText(
                    activity,
                    "No photo picker app was found on this phone.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        } catch (_: IllegalStateException) {
            Toast.makeText(
                activity,
                "No photo picker app was found on this phone.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /** Dialog: preview + pick / reset-to-default / close. */
    fun showDialog() = AvatarUi.showDialog(activity, ::launchPicker, onChanged)
}

/**
 * Identity of one stored-avatar version for decode-failure memory
 * (pass-5 L9): path + last-updated stamp. Null when no file is
 * stored. Pure; unit-tested.
 */
internal fun avatarFailureKey(path: String?, updatedAtMs: Long): String? =
    path?.takeIf { it.isNotBlank() }?.let { it + "@" + updatedAtMs }
