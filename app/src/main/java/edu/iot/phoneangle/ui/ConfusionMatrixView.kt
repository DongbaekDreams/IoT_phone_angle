package edu.iot.phoneangle.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import edu.iot.phoneangle.R

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   Custom View that draws a "confusion matrix": a square grid showing how often the
//   classifier predicted each class (column) when the truth was each class (row).
//   Diagonal cells (correct) are tinted with the accent color; off-diagonal cells (mistakes)
//   use the warning color. Darker = larger share of that row.
//
// CUSTOM VIEW LIFECYCLE:
//   setMatrix()  -> store data, ask for re-measure + redraw
//   onMeasure    -> we force the view to be square (height = width)
//   onDraw       -> paint headers and cells
//
// SAFE EDIT POINTS
//   - Colors: R.color.accent / status_warn / bg / ink / muted in res/values/colors.xml.
//   - Gaps between cells: `gap` factor 0.06f. Corner roundness: the 0.12f values.
//   - Number size: 0.34f (cell counts) and 0.30f (header labels), as fractions of cell size.
//   - Alpha range of shading: `0.15f + 0.85f * frac` (min 15% opacity up to 100%).
//   - Text turns white when frac > 0.55f (so it stays readable on dark cells).
// ---------------------------------------------------------------------------------------

/**
 * Square heat-map grid. Rows = true class, columns = predicted class.
 * Labels are 1..n; the host screen shows a legend mapping numbers to pose names.
 */
class ConfusionMatrixView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) { // extends Android's View; @JvmOverloads lets XML inflate it.

    // The data: an array of rows, each row an array of Ints (counts).
    // `Array<IntArray>` = 2D grid. `emptyArray()` = nothing to draw yet.
    private var matrix: Array<IntArray> = emptyArray()

    // Paint objects are created once and reused in every draw (cheaper than creating per frame).
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Paint for the counts written inside cells.
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    // Paint for the 1..n numbers along the top and left edges.
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = ContextCompat.getColor(context, R.color.muted)
    }
    // Colors resolved once from res/values/colors.xml. Ints are how Android stores colors.
    private val accent = ContextCompat.getColor(context, R.color.accent)       // correct predictions
    private val warn = ContextCompat.getColor(context, R.color.status_warn)    // mistakes
    private val empty = ContextCompat.getColor(context, R.color.bg)            // zero-count cells
    private val ink = ContextCompat.getColor(context, R.color.ink)             // dark text

    /** Give the view new data and repaint. Safe to call whenever results change. */
    fun setMatrix(m: Array<IntArray>) {
        // Only accept square matrices — ragged input would crash onDraw.
        // `.all { ... }` is true when EVERY row has length == number of rows.
        matrix = if (m.isNotEmpty() && m.all { it.size == m.size }) m else emptyArray()
        requestLayout() // size may change (0 when empty, square otherwise)
        invalidate()    // repaint
    }

    // Android asks "how big do you want to be?" We take the offered width and use the same
    // value for height so cells are square. With no data, height is 0 (view collapses).
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, if (matrix.isEmpty()) 0 else w)
    }

    // Paint the whole grid. `canvas` is the drawing surface; coordinates are pixels,
    // origin top-left, Y increasing downward.
    override fun onDraw(canvas: Canvas) {
        val n = matrix.size
        if (n == 0) return
        val cells = n + 1 // +1 for header row/column
        val size = width.toFloat() / cells  // side length of one cell
        val gap = size * 0.06f              // spacing between cells
        textPaint.textSize = size * 0.34f
        labelPaint.textSize = size * 0.30f

        // Pass 1: header numbers. Column headers go across the top, row headers down the left.
        // The "+ textSize / 3f" nudges text down so it looks vertically centered.
        for (i in 0 until n) {
            val cx = (i + 1) * size + size / 2f
            canvas.drawText((i + 1).toString(), cx, size / 2f + labelPaint.textSize / 3f, labelPaint)
            val cy = (i + 1) * size + size / 2f
            canvas.drawText((i + 1).toString(), size / 2f, cy + labelPaint.textSize / 3f, labelPaint)
        }

        // Pass 2: the actual cells. r = row (true class), c = column (predicted class).
        for (r in 0 until n) {
            // Total samples in this row, used to turn counts into fractions. At least 1 to
            // avoid dividing by zero.
            val rowTotal = matrix[r].sum().coerceAtLeast(1)
            for (c in 0 until n) {
                val count = matrix[r][c]
                val frac = count.toFloat() / rowTotal  // 0..1 share of this row
                // Diagonal (r == c) = correct = accent color; else warning color.
                val base = if (r == c) accent else warn
                // Empty cells get the background color; others get a color whose opacity grows with frac.
                cellPaint.color = if (count == 0) empty else withAlpha(base, 0.15f + 0.85f * frac)
                // RectF = rectangle with float coordinates: left, top, right, bottom.
                val rect = RectF(
                    (c + 1) * size + gap,
                    (r + 1) * size + gap,
                    (c + 2) * size - gap,
                    (r + 2) * size - gap,
                )
                canvas.drawRoundRect(rect, size * 0.12f, size * 0.12f, cellPaint)
                // Write the number only for non-empty cells.
                if (count > 0) {
                    // 0xFFFFFFFF = opaque white. White text on dark cells, ink on light ones.
                    textPaint.color = if (frac > 0.55f) 0xFFFFFFFF.toInt() else ink
                    canvas.drawText(
                        count.toString(),
                        rect.centerX(),
                        rect.centerY() + textPaint.textSize / 3f,
                        textPaint,
                    )
                }
            }
        }
    }

    // Replace a color's transparency. Android colors are 32-bit: 0xAARRGGBB.
    //  - alpha 0..1 -> 0..255
    //  - `shl 24` moves it into the top 8 bits (the "AA" part)
    //  - `and 0x00FFFFFF` keeps only the RGB part of the original color
    //  - `or` combines them
    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        return (a shl 24) or (color and 0x00FFFFFF)
    }
}
