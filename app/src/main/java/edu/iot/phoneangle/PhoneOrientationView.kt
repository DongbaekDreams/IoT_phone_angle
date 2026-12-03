package edu.iot.phoneangle

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

// ---------------------------------------------------------------------------------------
// FILE PURPOSE
//   Custom View that draws a little 3D phone (a box with a screen) that tilts to match the
//   live pitch/roll/yaw angles, floating over a soft "ground" disc. Call
//   setAngles(pitch, roll, yaw) and it redraws.
//
// HOW THE 3D WORKS (no 3D library, just math):
//   1. The phone is 8 corner points (x, y, z) in a small box.
//   2. project() rotates each point by roll, pitch, yaw, then applies a simple perspective.
//   3. onDraw() turns the 2D results into screen pixels, sorts faces back-to-front
//      ("painter's algorithm") and fills each face as a polygon (Path).
//
// CUSTOM VIEW LIFECYCLE:
//   constructor -> paints, geometry
//   onSizeChanged -> size known/changed: build size-dependent things (gradient)
//   onDraw -> paint (after invalidate())
//
// SAFE EDIT POINTS
//   - Colors: R.color.phone_body, phone_body_side, phone_screen, phone_screen_dark, line,
//     faint in res/values/colors.xml.
//   - Phone proportions: hw (half width), hh (half height), hd (half depth).
//   - Overall size: `scale` in onDraw (0.40f). Vertical position: `cy` (0.48f) and
//     ground disc `gcy` (0.72f) — fractions of the view height.
//   - Label text "GROUND" and its size/spacing (labelPaint, drawText).
//   - Perspective strength: the 1.55f / 0.35f in project().
//   - AVOID editing rotation signs (-rollDeg, -yawDeg) or the rotX/rotY/rotZ math: they are
//     tuned to match OrientationTracker so the picture moves the same way as the real phone.
// ---------------------------------------------------------------------------------------

/**
 * Projects a real phone box in 3D from pitch / roll / yaw.
 * No fake Y-scaling — tilts keep volume instead of squashing flat.
 */
class PhoneOrientationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    // Paints = reusable drawing styles (color, outline vs fill, thickness). Created once.
    // `.apply { ... }` sets properties on the new Paint right after creating it.
    private val groundPaint = Paint(Paint.ANTI_ALIAS_FLAG) // gradient is attached in onSizeChanged
    private val groundRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.line)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {        // front/back/top/bottom faces
        color = ContextCompat.getColor(context, R.color.phone_body)
        style = Paint.Style.FILL
    }
    private val sidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {        // narrow side faces (darker)
        color = ContextCompat.getColor(context, R.color.phone_body_side)
        style = Paint.Style.FILL
    }
    private val screenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {      // screen when facing viewer
        color = ContextCompat.getColor(context, R.color.phone_screen)
        style = Paint.Style.FILL
    }
    private val screenBackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {  // screen when turned away
        color = ContextCompat.getColor(context, R.color.phone_screen_dark)
        style = Paint.Style.FILL
    }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {        // faint outline on every face
        color = 0x22000000   // 0xAARRGGBB: very transparent black
        strokeWidth = 1.2f
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {       // "GROUND" caption
        color = ContextCompat.getColor(context, R.color.faint)
        textAlign = Paint.Align.CENTER
        textSize = 22f
        letterSpacing = 0.14f
    }

    // Current angles in degrees, updated by setAngles().
    private var pitchDeg = 0f
    private var rollDeg = 0f
    private var yawDeg = 0f

    // Reusable polygon outline (reset before each face, to avoid creating objects per frame).
    private val path = Path()

    // Upright phone facing the camera: +X right, +Y top, +Z toward viewer
    // Half-sizes of the phone box in abstract units: width, height, depth.
    private val hw = 0.38f
    private val hh = 0.72f
    private val hd = 0.055f

    // The 8 corners of the box. Each is a float array [x, y, z].
    // Indices 0-3 are the back face, 4-7 the front face (the numbers are used by `faces` below).
    private val corners = arrayOf(
        floatArrayOf(-hw, -hh, -hd), // 0 back-bottom-left
        floatArrayOf(hw, -hh, -hd),  // 1
        floatArrayOf(hw, hh, -hd),   // 2
        floatArrayOf(-hw, hh, -hd),  // 3
        floatArrayOf(-hw, -hh, hd),  // 4 front-bottom-left
        floatArrayOf(hw, -hh, hd),   // 5
        floatArrayOf(hw, hh, hd),    // 6
        floatArrayOf(-hw, hh, hd),   // 7
    )

    // The screen glass: a rectangle slightly inset from the front face and nudged forward
    // (+0.002f) so it doesn't visually fight with the body face.
    private val screenLocal = arrayOf(
        floatArrayOf(-hw + 0.08f, -hh + 0.10f, hd + 0.002f),
        floatArrayOf(hw - 0.08f, -hh + 0.10f, hd + 0.002f),
        floatArrayOf(hw - 0.08f, hh - 0.10f, hd + 0.002f),
        floatArrayOf(-hw + 0.08f, hh - 0.10f, hd + 0.002f),
    )

    // Each face is 4 corner indices (see `corners`). The position in this list is the face id
    // used later in onDraw (0 = front, 1 = back, 2..3 = sides, 4..5 = top/bottom).
    private val faces = arrayOf(
        intArrayOf(4, 5, 6, 7), // front
        intArrayOf(1, 0, 3, 2), // back
        intArrayOf(5, 1, 2, 6), // right
        intArrayOf(0, 4, 7, 3), // left
        intArrayOf(7, 6, 2, 3), // top
        intArrayOf(0, 1, 5, 4), // bottom
    )

    /** Update the tilt (degrees) and repaint. `yaw` is optional: `= 0f` is its default value. */
    fun setAngles(pitch: Float, roll: Float, yaw: Float = 0f) {
        pitchDeg = pitch
        rollDeg = roll
        yawDeg = yaw
        invalidate() // schedule onDraw
    }

    // Called by Android when the view gets its size (first layout, rotation...). We build the
    // ground's radial gradient here because it needs the real width/height.
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val cx = w / 2f
        val cy = h * 0.62f
        val r = min(w, h) * 0.42f
        // Gradient colors (0xAARRGGBB) fade from teal in the center to transparent at the edge;
        // the 0f/0.55f/1f numbers are where along the radius each color sits.
        groundPaint.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(0x332C6E68, 0x142C6E68, 0x00EEF1F4),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    // Main painting routine.
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f          // screen center for the phone
        val cy = h * 0.48f
        val scale = min(w, h) * 0.40f   // converts abstract units to pixels

        // Soft ground disc — stays level; phone moves above it
        val gcx = w / 2f
        val gcy = h * 0.72f
        val gr = min(w, h) * 0.38f
        canvas.drawCircle(gcx, gcy, gr, groundPaint)
        canvas.drawCircle(gcx, gcy, gr * 0.92f, groundRing)
        canvas.drawText("GROUND", gcx, h - 20f, labelPaint)

        // Project all 8 corners. Each result is [screenX, screenY, depth].
        // `Array(8) { FloatArray(3) }` creates 8 slots, each a fresh 3-float array.
        val projected = Array(8) { FloatArray(3) }
        // `corners.indices` = 0..7.
        for (i in corners.indices) {
            projected[i] = project(corners[i][0], corners[i][1], corners[i][2])
        }

        // A tiny record type defined locally just for sorting faces.
        data class Face(val z: Float, val indices: IntArray, val id: Int)
        // For every face compute its average depth (z), then sort so the farthest faces are
        // drawn first and the nearest last (so near faces cover far ones).
        // `mapIndexed` = transform each item while also getting its position (id).
        val ordered = faces.mapIndexed { id, idx ->
            Face(idx.map { projected[it][2] }.average().toFloat(), idx, id)
        }.sortedBy { it.z }

        for (face in ordered) {
            // Build the polygon from this face's 4 corners (y is subtracted because screen Y
            // points downward while our model's +Y points up).
            path.reset()
            face.indices.forEachIndexed { i, vi ->
                val sx = cx + projected[vi][0] * scale
                val sy = cy - projected[vi][1] * scale
                if (i == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
            }
            path.close()

            // Choose the fill by face id.
            when (face.id) {
                0 -> { // front face: body plus the screen on top
                    canvas.drawPath(path, bodyPaint)
                    drawQuad(
                        canvas, cx, cy, scale, screenLocal,
                        // Lighter screen when the front is toward the viewer, darker when turned away.
                        if (face.z > -0.02f) screenPaint else screenBackPaint,
                    )
                }
                1 -> canvas.drawPath(path, sidePaint) // back
                // ids 2 and 3 = left/right sides (darker), 4 and 5 = top/bottom (body color)
                else -> canvas.drawPath(path, if (face.id <= 3) sidePaint else bodyPaint)
            }
            canvas.drawPath(path, edgePaint) // thin outline
        }
    }

    // Draw a flat 4-point shape (used for the screen) by projecting each local point.
    private fun drawQuad(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        scale: Float,
        local: Array<FloatArray>,
        paint: Paint,
    ) {
        path.reset()
        local.forEachIndexed { i, c ->
            val p = project(c[0], c[1], c[2])
            val sx = cx + p[0] * scale
            val sy = cy - p[1] * scale
            if (i == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
        }
        path.close()
        canvas.drawPath(path, paint)
    }

    /**
     * Matches OrientationTracker: upright = 0/0, pitch −90° = flat face-up,
     * +roll = right edge down.
     */
    // Rotate one 3D point by the current angles, then squash it with perspective.
    // Returns [x, y, depth]. Math.toRadians converts degrees to radians (what sin/cos need).
    private fun project(x: Float, y: Float, z: Float): FloatArray {
        val pitch = Math.toRadians(pitchDeg.toDouble())
        val roll = Math.toRadians(-rollDeg.toDouble())
        val yaw = Math.toRadians(-yawDeg.toDouble())

        // Roll in the screen plane first, then pitch toward/away, then yaw twist
        var p = rotZ(x, y, z, roll)
        p = rotX(p[0], p[1], p[2], pitch)
        p = rotY(p[0], p[1], p[2], yaw)

        // Perspective: points closer to the viewer (bigger z) get a larger factor, so they look bigger.
        val persp = 1f / (1.55f - p[2] * 0.35f)
        return floatArrayOf(p[0] * persp, p[1] * persp, p[2])
    }

    // Standard 3D rotation matrices: spin a point around the X, Y or Z axis by `rad` radians.
    // Each returns the new [x, y, z]. (Leave these alone unless you know linear algebra.)
    private fun rotX(x: Float, y: Float, z: Float, rad: Double): FloatArray {
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        return floatArrayOf(x, y * c - z * s, y * s + z * c)
    }

    private fun rotY(x: Float, y: Float, z: Float, rad: Double): FloatArray {
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        return floatArrayOf(x * c + z * s, y, -x * s + z * c)
    }

    private fun rotZ(x: Float, y: Float, z: Float, rad: Double): FloatArray {
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        return floatArrayOf(x * c - y * s, x * s + y * c, z)
    }
}
