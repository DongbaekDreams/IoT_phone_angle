package edu.iot.phoneangle

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   A custom Android View that draws a tiny live line chart ("sparkline") of the most
//   recent 48 values (for example recent angle readings). Drop it into any XML layout as
//   <edu.iot.phoneangle.SparklineView ... /> and call push(value) to feed it numbers.
//
// CUSTOM VIEW LIFECYCLE (simplified):
//   constructor -> create paints/buffers once (never allocate inside onDraw if avoidable)
//   onMeasure   -> (default) decide size from XML layout_width/height
//   onDraw      -> Android calls this whenever the view must repaint; we draw with `canvas`
//   invalidate()-> "my data changed, please call onDraw again soon"
//
// SYNTAX: `@JvmOverloads constructor(context, attrs = null)` generates the several
//   constructor variants Android needs when inflating from XML. `: View(context, attrs)`
//   means "this class extends View and passes those arguments to the parent".
//
// SAFE EDIT POINTS
//   - Colors: change R.color.accent / accent_soft / line in res/values/colors.xml
//     (or swap the R.color.xxx names below).
//   - Line thickness: the `strokeWidth` numbers. Padding: `pad` in onDraw.
//   - History length: SAMPLE_COUNT at the bottom.
//   - Minimum vertical zoom: the `8f` in `coerceAtLeast(8f)` (prevents flat noise looking huge).
// ---------------------------------------------------------------------------------------
class SparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    // Ring buffer: a fixed-size array reused in a circle so old values get overwritten.
    // `count` = how many slots are filled; `index` = where the next value will be written.
    private val samples = FloatArray(SAMPLE_COUNT)
    private var count = 0
    private var index = 0

    // Paint objects describe HOW to draw (color, thickness, fill vs outline).
    // `.apply { ... }` runs the block on the new object so we can set several properties.
    // ANTI_ALIAS_FLAG = smooth edges.
    // The main chart line.
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent)
        strokeWidth = 2.5f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    // Soft shaded area between the line and the middle baseline.
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_soft)
        style = Paint.Style.FILL
    }
    // The thin horizontal "zero" guide line through the middle.
    private val zeroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.line)
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    // Path = a reusable list of drawing instructions (move here, line to there...).
    // Created once and reset() per frame to avoid garbage.
    private val path = Path()
    private val fillPath = Path()

    /** Add the newest value; the oldest one is overwritten once the buffer is full. */
    fun push(value: Float) {
        samples[index] = value
        // `%` = remainder, so index wraps back to 0 after the last slot.
        index = (index + 1) % SAMPLE_COUNT
        if (count < SAMPLE_COUNT) count++
        invalidate() // ask Android to redraw
    }

    /** Erase all history. */
    fun clear() {
        count = 0
        index = 0
        samples.fill(0f)
        invalidate()
    }

    // Called by Android whenever the chart needs painting. Runs on the UI thread, so keep it fast.
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Need at least two points to make a line.
        if (count < 2) return

        val w = width.toFloat()   // view size in pixels (provided by View)
        val h = height.toFloat()
        val pad = 4f              // empty margin around the chart, in pixels
        val midY = h / 2f
        // Draw the zero/baseline across the middle.
        canvas.drawLine(pad, midY, w - pad, midY, zeroPaint)

        // Find the smallest and largest values so the chart can auto-scale vertically.
        var min = Float.MAX_VALUE
        var max = -Float.MAX_VALUE
        // `0 until count` = 0,1,...,count-1 (end excluded).
        for (i in 0 until count) {
            val v = sampleAt(i)
            if (v < min) min = v
            if (v > max) max = v
        }
        // coerceAtLeast(8f): never zoom in tighter than 8 units of range.
        val span = (max - min).coerceAtLeast(8f)
        val center = (max + min) / 2f
        // Horizontal distance between consecutive points.
        val stepX = (w - pad * 2f) / (count - 1).coerceAtLeast(1)

        // Rebuild both shapes from scratch: the outline (path) and the filled area (fillPath).
        path.reset()
        fillPath.reset()
        for (i in 0 until count) {
            val v = sampleAt(i)
            val x = pad + i * stepX
            // Screen Y grows downward, so we subtract to make bigger values appear higher.
            val y = midY - ((v - center) / span) * (h / 2f - pad)
            if (i == 0) {
                // First point: start the shapes here (fill starts on the baseline).
                path.moveTo(x, y)
                fillPath.moveTo(x, midY)
                fillPath.lineTo(x, y)
            } else {
                path.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        // Close the fill shape: drop down to the baseline at the last x, then join back.
        fillPath.lineTo(pad + (count - 1) * stepX, midY)
        fillPath.close()
        // Draw fill first (behind), then the line on top.
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(path, linePaint)
    }

    // Read the i-th OLDEST sample (0 = oldest). Once the ring is full, the oldest value
    // sits at `index`, so we start there and wrap around with %.
    private fun sampleAt(i: Int): Float {
        val start = if (count < SAMPLE_COUNT) 0 else index
        return samples[(start + i) % SAMPLE_COUNT]
    }

    // `companion object` holds constants shared by the whole class (like Java `static`).
    // `const val` = fixed at compile time. Change 48 to show a longer/shorter history.
    companion object {
        private const val SAMPLE_COUNT = 48
    }
}
