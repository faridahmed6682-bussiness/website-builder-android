package com.farid.websitebuilder.browser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Where the agent's visible cursor is driven from. Coordinates are
 * pixels in the WebView's own space (the overlay exactly covers it).
 * Implementations must never block the agent for long: [pointAt] /
 * [scrollGesture] complete when the animation lands, and the
 * controller additionally time-boxes every call.
 */
interface CursorSink {
    /** Glide to ([xPx], [yPx]); when [tap], ripple on arrival. */
    suspend fun pointAt(xPx: Float, yPx: Float, tap: Boolean)

    /** Show a swipe-style gesture at screen centre for a page scroll. */
    suspend fun scrollGesture(down: Boolean)

    /** Hide at once (takeover, account switch, tab closing). */
    fun hide()
}

/**
 * Native mouse-like cursor drawn over the WebView so the user can see
 * exactly where the agent is about to click / type / scroll, with a
 * tap ripple on arrival — the in-app equivalent of watching a desktop
 * cursor. Native, not page-injected: a hostile page cannot move,
 * hide or fake it, and it is a sibling of the WebView so it never
 * appears in agent screenshots.
 *
 * The view is purely decorative: it consumes no touches (the user can
 * tap the page through it, including mid-animation, to take over)
 * and is invisible to accessibility services.
 */
class CursorOverlayView(context: Context) : View(context), CursorSink {

    private val density = resources.displayMetrics.density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x1B, 0x1B, 0x1F)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x1A, 0x73, 0xE8)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x1A, 0x73, 0xE8)
        style = Paint.Style.FILL
    }

    // Cursor tip position (the arrow's point), in overlay pixels.
    private var tipX = -1f
    private var tipY = -1f
    private var visible = false

    // Glide animation state.
    private var fromX = 0f
    private var fromY = 0f
    private var toX = 0f
    private var toY = 0f
    private var glideStartMs = 0L
    private var glideDurationMs = 0L
    private var arrival: (() -> Unit)? = null

    // Tap ripple state (centre + start), drawn expanding/fading.
    private var rippleX = 0f
    private var rippleY = 0f
    private var rippleStartMs = -1L

    // Idle fade: full opacity while acting, gone a few seconds later
    // so a parked cursor never sits over page content.
    private var lastActivityMs = 0L

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // Transparent: only the arrow/ripple paint.
        setBackgroundColor(Color.TRANSPARENT)
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override suspend fun pointAt(xPx: Float, yPx: Float, tap: Boolean) {
        if (width <= 0 || height <= 0) return
        // Detached/hidden overlay cannot be seen: return at once
        // instead of queueing a post{} that only runs on re-attach
        // (the action then waited out the controller's full cursor
        // timeout) or gliding invisibly and delaying the click.
        if (!isAttachedToWindow || !isShown ||
            windowVisibility != VISIBLE
        ) return
        val targetX = xPx.coerceIn(0f, width.toFloat())
        val targetY = yPx.coerceIn(0f, height.toFloat())
        glideTo(targetX, targetY, durationMs = null) {
            if (tap) startRipple(targetX, targetY)
        }
    }

    override suspend fun scrollGesture(down: Boolean) {
        if (width <= 0 || height <= 0) return
        if (!isAttachedToWindow || !isShown ||
            windowVisibility != VISIBLE
        ) return
        val cx = width * 0.5f
        val startY = height * if (down) 0.68f else 0.32f
        val endY = height * if (down) 0.32f else 0.68f
        // Land at the swipe start first (ripple = finger down), then
        // drag: the page scroll that follows reads as caused by it.
        pointAt(cx, startY, tap = true)
        glideTo(cx, endY, durationMs = SCROLL_GLIDE_MS) {}
    }

    /**
     * One glide, resumed on arrival/supersede/hide/detach.
     * Cancellation clears [arrival] only if it is still THIS
     * glide's callback (identity check): the controller time-boxes
     * every cursor call, and a late cancellation of a superseded
     * glide must not wipe the newer glide's arrival — that froze
     * the cursor mid-glide and hung the newer waiter to timeout.
     */
    private suspend fun glideTo(
        targetX: Float,
        targetY: Float,
        durationMs: Long?,
        onArrive: () -> Unit,
    ) {
        suspendCancellableCoroutine { cont ->
            val arrivalCallback: () -> Unit = {
                onArrive()
                if (cont.isActive) cont.resume(Unit)
            }
            cont.invokeOnCancellation {
                post {
                    if (arrival === arrivalCallback) arrival = null
                }
            }
            post {
                if (!isAttachedToWindow || !cont.isActive) {
                    if (cont.isActive) cont.resume(Unit)
                    return@post
                }
                startGlide(targetX, targetY, durationMs, arrivalCallback)
            }
        }
    }

    override fun hide() {
        post {
            visible = false
            rippleStartMs = -1L
            val pending = arrival
            arrival = null
            pending?.invoke()
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        visible = false
        val pending = arrival
        arrival = null
        pending?.invoke()
    }

    /** Main thread only (all callers post first). */
    private fun startGlide(
        targetX: Float,
        targetY: Float,
        durationMs: Long? = null,
        onArrive: () -> Unit,
    ) {
        // First appearance: start from screen centre, like a cursor
        // entering the page, instead of teleporting onto the target.
        if (!visible || tipX < 0f) {
            tipX = width * 0.5f
            tipY = height * 0.5f
        }
        visible = true
        lastActivityMs = SystemClock.uptimeMillis()
        fromX = tipX
        fromY = tipY
        toX = targetX
        toY = targetY
        val distance = hypot(toX - fromX, toY - fromY)
        glideDurationMs = durationMs ?: glideDurationFor(distance, density)
        glideStartMs = SystemClock.uptimeMillis()
        // Supersede any glide still in flight: its waiter is answered
        // now so no agent action hangs on a replaced animation.
        val superseded = arrival
        arrival = onArrive
        superseded?.invoke()
        if (glideDurationMs <= 0L) {
            tipX = toX
            tipY = toY
            val done = arrival
            arrival = null
            invalidate()
            done?.invoke()
        } else {
            postInvalidateOnAnimation()
        }
    }

    private fun startRipple(x: Float, y: Float) {
        rippleX = x
        rippleY = y
        rippleStartMs = SystemClock.uptimeMillis()
        lastActivityMs = rippleStartMs
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!visible) return
        val now = SystemClock.uptimeMillis()

        // Advance the glide.
        var animating = false
        if (arrival != null) {
            val elapsed = now - glideStartMs
            val fraction = if (glideDurationMs <= 0L) {
                1f
            } else {
                (elapsed.toFloat() / glideDurationMs).coerceIn(0f, 1f)
            }
            val eased = easeInOut(fraction)
            tipX = fromX + (toX - fromX) * eased
            tipY = fromY + (toY - fromY) * eased
            if (fraction >= 1f) {
                tipX = toX
                tipY = toY
                val done = arrival
                arrival = null
                lastActivityMs = now
                // Post: arrival may start a ripple / next glide, which
                // must not mutate state mid-draw.
                post { done?.invoke() }
            } else {
                animating = true
            }
        }

        // Idle fade after the last action.
        val idleMs = now - lastActivityMs
        val alpha = when {
            arrival != null || idleMs < IDLE_FULL_MS -> 255
            idleMs >= IDLE_FULL_MS + FADE_MS -> {
                visible = false
                return
            }
            else -> (255f * (1f - (idleMs - IDLE_FULL_MS).toFloat() / FADE_MS))
                .toInt().coerceIn(0, 255)
        }
        if (idleMs >= IDLE_FULL_MS) animating = true

        // Tap ripple under the arrow.
        if (rippleStartMs >= 0L) {
            val rippleElapsed = now - rippleStartMs
            if (rippleElapsed in 0..RIPPLE_MS) {
                animating = true
                val f = rippleElapsed.toFloat() / RIPPLE_MS
                val radius = (6f + 26f * easeOut(f)) * density
                ripplePaint.alpha = ((1f - f) * alpha).toInt().coerceIn(0, 255)
                canvas.drawCircle(rippleX, rippleY, radius, ripplePaint)
                dotPaint.alpha = ((1f - f) * alpha).toInt().coerceIn(0, 255)
                canvas.drawCircle(rippleX, rippleY, 3.5f * density, dotPaint)
            } else {
                rippleStartMs = -1L
            }
        }

        drawArrow(canvas, tipX, tipY, alpha)
        if (animating) {
            postInvalidateOnAnimation()
        } else if (visible) {
            // Nothing is animating (ripple done, still inside the
            // full-opacity window): without a scheduled redraw the
            // idle fade below never runs and a parked cursor sits
            // over the page forever. Wake once when the fade starts;
            // from there `animating` drives every frame.
            val untilFadeMs = (IDLE_FULL_MS - idleMs).coerceAtLeast(16L)
            postInvalidateDelayed(untilFadeMs)
        }
    }

    /** Classic pointer arrow, tip at ([x], [y]), ~22dp tall. */
    private fun drawArrow(canvas: Canvas, x: Float, y: Float, alpha: Int) {
        val s = density
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y + 21f * s)
            lineTo(x + 5.5f * s, y + 16f * s)
            lineTo(x + 8.5f * s, y + 23f * s)
            lineTo(x + 11.5f * s, y + 21.5f * s)
            lineTo(x + 8.5f * s, y + 14.5f * s)
            lineTo(x + 15f * s, y + 14.5f * s)
            close()
        }
        // Soft shadow so the white arrow reads on white pages too.
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        canvas.save()
        canvas.translate(1.2f * s, 1.6f * s)
        val shadowAlpha = strokePaint.alpha
        strokePaint.alpha = (alpha * 0.35f).toInt()
        canvas.drawPath(path, strokePaint)
        strokePaint.alpha = shadowAlpha
        canvas.restore()
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, strokePaint)
    }

    companion object {
        private const val RIPPLE_MS = 480L
        private const val SCROLL_GLIDE_MS = 380L
        private const val IDLE_FULL_MS = 2_200L
        private const val FADE_MS = 600L

        /**
         * Glide time for a move: short hops are snappy, long ones are
         * capped so the cursor never delays the action it announces.
         * Pure, for unit tests.
         */
        internal fun glideDurationFor(distancePx: Float, density: Float): Long {
            val distanceDp = if (density > 0f) distancePx / density else distancePx
            return when {
                distanceDp < 4f -> 0L
                distanceDp < 80f -> 180L
                distanceDp < 220f -> 300L
                else -> 430L
            }
        }

        internal fun easeInOut(f: Float): Float {
            val t = f.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        internal fun easeOut(f: Float): Float {
            val t = 1f - f.coerceIn(0f, 1f)
            return 1f - t * t
        }
    }
}
