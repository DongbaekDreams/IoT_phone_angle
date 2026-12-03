package edu.iot.phoneangle.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import edu.iot.phoneangle.R
import edu.iot.phoneangle.data.TouchLabel
import edu.iot.phoneangle.ml.typed.KeyboardLayout

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   A hand-drawn on-screen keyboard (custom View). We use our own instead of Android's
//   system keyboard because we must know the EXACT touch position and time of every tap
//   to train the "typing from motion sensors" model.
//
// CUSTOM VIEW LIFECYCLE:
//   constructor  -> build key list and paints once
//   onMeasure    -> choose view size (full width, height = rows x 54dp)
//   onDraw       -> paint each key (called after invalidate())
//   onTouchEvent -> Android delivers finger down/up events; we report taps via `onKey`
//
// SAFE EDIT POINTS
//   - Key colors: R.color.surface_high (normal), sky (pressed), accent_soft (action keys).
//   - Keyboard height: ROW_HEIGHT_DP at the bottom (dp = density-independent pixels).
//   - Key label text: the `when (k.label)` block ("space", "search", "⌫").
//   - Gap between keys: `3f` in onDraw. Label size: the `0.36f` factor.
//   - DO NOT change the key positions/normalisation: they must match KeyboardLayout.kt
//     exactly or the recorded training data becomes wrong.
// ---------------------------------------------------------------------------------------

/**
 * Minimal QWERTY keyboard for **training collection only**. It draws [KeyboardLayout] exactly,
 * so every touch gives a ground-truth tap position (normalized to the keyboard) and a
 * touch-down time on the sensor clock. Multi-touch aware for two-thumb typing.
 *
 * Live flagging never uses this view or any touch data.
 */
class TapKeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Called on the UI thread for every key press. */
    // A property whose TYPE is a function: `(TouchLabel) -> Unit` = "takes a TouchLabel,
    // returns nothing". The trailing `?` means it can be null (nobody listening).
    // The owning screen assigns it: `keyboard.onKey = { label -> ... }`.
    var onKey: ((TouchLabel) -> Unit)? = null

    // Private helper record for drawing: `label` = identity sent to the model, `text` = what
    // is printed on the key, left/right = horizontal extent (0..1 of keyboard width), row = row number.
    private data class DrawKey(val label: String, val text: String, val left: Float, val right: Float, val row: Int)

    // Built once at construction. `buildList { add(...) }` makes a list by adding items inside.
    private val drawKeys: List<DrawKey> = buildList {
        for (k in KeyboardLayout.keys) {
            // Row number from the key's vertical center.
            val row = (k.cy / KeyboardLayout.KEY_H).toInt()
            // Friendly captions for special keys; letters use their own label.
            val text = when (k.label) {
                TouchLabel.KEY_SPACE -> "space"
                TouchLabel.KEY_ENTER -> "search"
                TouchLabel.KEY_BACKSPACE -> "⌫"
                else -> k.label
            }
            add(DrawKey(k.label, text, k.cx - k.width / 2, k.cx + k.width / 2, row))
        }
        // Inert keys that real keyboards have in these spots (touches still recorded).
        add(DrawKey(SHIFT, "⇧", 0f, 0.15f, 2))
        add(DrawKey(SYMBOLS, "?123", 0f, 0.15f, 3))
    }

    // Paints (drawing styles). Created once; `.apply { }` configures the new object.
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {            // ordinary key
        color = ContextCompat.getColor(context, R.color.surface_high)
    }
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {        // key under a finger
        color = ContextCompat.getColor(context, R.color.sky)
    }
    private val actionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {         // multi-character keys
        color = ContextCompat.getColor(context, R.color.accent_soft)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {           // key captions
        color = ContextCompat.getColor(context, R.color.ink)
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF() // reused scratch rectangle (avoids allocating every frame)
    // Which key each finger is currently holding. Key = pointer (finger) id, value = key.
    private val pressed = HashMap<Int, DrawKey>()

    // Decide our size. Width = whatever the parent offers; height = rows * 54dp converted
    // to real pixels via screen density, plus padding. resolveSize respects parent limits.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (ROW_HEIGHT_DP * KeyboardLayout.ROWS * resources.displayMetrics.density).toInt()
        setMeasuredDimension(w, resolveSize(h + paddingTop + paddingBottom, heightMeasureSpec))
    }

    // Usable keyboard area (view size minus padding). `get() =` makes these computed each
    // time they are read, so they stay correct after a resize.
    private val kbWidth: Float get() = (width - paddingLeft - paddingRight).toFloat()
    private val kbHeight: Float get() = (height - paddingTop - paddingBottom).toFloat()

    // Draw every key as a rounded rectangle with its caption.
    override fun onDraw(canvas: Canvas) {
        val rowH = kbHeight / KeyboardLayout.ROWS
        val gap = 3f * resources.displayMetrics.density   // space between keys, in pixels
        textPaint.textSize = rowH * 0.36f
        for (k in drawKeys) {
            // Convert 0..1 key coordinates into pixel coordinates (left, top, right, bottom).
            rect.set(
                paddingLeft + k.left * kbWidth + gap,
                paddingTop + k.row * rowH + gap,
                paddingLeft + k.right * kbWidth - gap,
                paddingTop + (k.row + 1) * rowH - gap,
            )
            // Pick color: pressed > multi-letter action key > ordinary key.
            val paint = when {
                pressed.containsValue(k) -> pressedPaint
                k.label.length > 1 -> actionPaint
                else -> keyPaint
            }
            canvas.drawRoundRect(rect, gap * 2, gap * 2, paint)
            // Text is positioned by its baseline; this formula vertically centers it.
            val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2
            canvas.drawText(k.text, rect.centerX(), baseline, textPaint)
        }
    }

    // Android calls this for finger events. Returning true says "I handled it", so we keep
    // receiving the rest of the gesture.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            // A finger touched down (first finger = ACTION_DOWN, extra fingers = POINTER_DOWN).
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex   // which finger caused this event
                // Normalise tap position to 0..1 across the keyboard; coerceIn clamps to that range.
                val nx = ((event.getX(idx) - paddingLeft) / kbWidth).coerceIn(0f, 1f)
                val ny = ((event.getY(idx) - paddingTop) / kbHeight).coerceIn(0f, 1f)
                val key = hit(nx, ny)         // which key was hit
                pressed[event.getPointerId(idx)] = key
                // `onKey?.invoke(x)` = call the listener only if one is set (safe call on nullable).
                onKey?.invoke(TouchLabel(sensorClockNs(event), nx, ny, key.label))
                invalidate() // redraw so the key highlights
            }
            // One of several fingers lifted: unhighlight only that finger's key.
            MotionEvent.ACTION_POINTER_UP -> {
                pressed.remove(event.getPointerId(event.actionIndex))
                invalidate()
            }
            // Last finger lifted, or the system cancelled the gesture: clear everything.
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pressed.clear()
                invalidate()
            }
        }
        return true
    }

    // Find the key under a normalised point: first the row, then the key whose horizontal
    // range contains x; if the finger landed in a gap, take the closest key edge.
    private fun hit(nx: Float, ny: Float): DrawKey {
        val row = (ny * KeyboardLayout.ROWS).toInt().coerceIn(0, KeyboardLayout.ROWS - 1)
        val inRow = drawKeys.filter { it.row == row }   // keep only keys in that row
        // `?:` = "otherwise": use the fallback on the next line if firstOrNull found nothing.
        return inRow.firstOrNull { nx >= it.left && nx < it.right }
            ?: inRow.minBy { minOf(kotlin.math.abs(nx - it.left), kotlin.math.abs(nx - it.right)) }
    }

    /**
     * MotionEvent times are on the uptime clock; SensorEvent timestamps are elapsedRealtimeNanos.
     * The difference is constant while the device is awake, so shift by the current offset.
     */
    // Returns a Long (64-bit integer) number of nanoseconds. `1_000_000L`: underscores are just
    // readability separators; `L` means Long. Newer Android (API 34+) gives nanosecond event time.
    private fun sensorClockNs(event: MotionEvent): Long {
        val eventUptimeNs = if (Build.VERSION.SDK_INT >= 34) event.eventTimeNanos else event.eventTime * 1_000_000L
        val offsetNs = SystemClock.elapsedRealtimeNanos() - SystemClock.uptimeMillis() * 1_000_000L
        return eventUptimeNs + offsetNs
    }

    // Shared constants. SHIFT/SYMBOLS are ids for decorative keys that do nothing but are logged.
    companion object {
        const val SHIFT = "shift"
        const val SYMBOLS = "symbols"
        private const val ROW_HEIGHT_DP = 54f
    }
}
