package se.kjellstrand.markera.vision

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The scan's geometry when the digits give no centre: the black disc's outline seeds the centre and
 * the 6/7 ring, and [refineGeometry] (the black's edge and the white lines inside it) has the final
 * say. Null unless that fit accepts it, so a dark blob that is not the target's black never scores.
 *
 * The seed centre is the outline ellipse's centre, which a tilted photo shifts by a few mm; the
 * refinement moves it to the homography's centre (it converges from about 6 mm, and refuses a move
 * over 8 mm). Only the white lines pin the centre (the black's edge alone cannot), and black pasters
 * can hide them; the fit then stays near wherever it started. So the result is checked: the fit is
 * run again from [CHECK_OFFSETS_MM] starts around the centre it found, and kept only when every
 * one of them comes back within [AGREE_MM] of it.
 * [gray] is the photo's luma, [width] x [height], row-major.
 */
fun blackDiscGeometry(gray: ByteArray, width: Int, height: Int): RefinedGeometry? {
    val seed = blackDiscOutline(gray, width, height) ?: return null
    val first = refineGeometry(gray, width, height, CentreEstimate(seed.cx, seed.cy, CentreMethod.BLACK_DISC), seed)
        ?: return null
    val pxPerMm = first.ring.semiMajor / TARGET_BLACK_RING_RADIUS_MM.toFloat()
    for ((dx, dy) in CHECK_OFFSETS_MM) {
        val start = first.centre.copy(x = first.centre.x + dx * pxPerMm, y = first.centre.y + dy * pxPerMm)
        val again = refineGeometry(gray, width, height, start, first.ring) ?: return null
        if (hypot(again.centre.x - first.centre.x, again.centre.y - first.centre.y) > AGREE_MM * pxPerMm) return null
    }
    return first
}

/** The check's starts, in target mm from the centre found, and how close their results must land. */
private val CHECK_OFFSETS_MM = listOf(3f to 0f, -3f to 0f, 0f to 3f, 0f to -3f)
private const val AGREE_MM = 1f

/** Grid cells per image side the dark mask is sampled at. */
private const val GRID = 512

/** Rays cast from a blob's centroid to find its outline. */
private const val RAYS = 180

/** A blob must cover this share of the grid to be a candidate; the largest few are tried. */
private const val MIN_AREA_SHARE = 0.01
private const val MAX_CANDIDATES = 6

/** Outline gates: semi-major against the frame's short side, roundness, fit residual, dark fill. */
private const val MIN_SEMI_MAJOR_SHARE = 0.08
private const val MIN_ROUNDNESS = 0.3f
private const val MAX_RESIDUAL_SHARE = 0.03
private const val MIN_ON_OUTLINE_SHARE = 0.6
private const val MIN_DARK_FILL = 0.5

/**
 * The 6/7 ring as the outline of the largest round, mostly dark blob: the Otsu-dark mask on a
 * [GRID]-cell grid, its connected blobs largest first; for each, the outermost blob cell along
 * [RAYS] rays from its centroid, an ellipse through them ([fitEllipse]), refitted without the rays
 * far off it (pasters and holes on the rim). Kept when it is round enough, big enough, sits inside
 * the frame, most rays lie on it, and the ellipse is mostly dark inside (a dark border round a light
 * area is not a disc). Null when no blob passes.
 */
internal fun blackDiscOutline(gray: ByteArray, width: Int, height: Int): FittedEllipse? {
    if (width <= 0 || height <= 0 || gray.size < width * height) return null
    val step = max(1, min(width, height) / GRID)
    val gw = width / step
    val gh = height / step
    val threshold = otsuThreshold(gray, width, height)
    val dark = BooleanArray(gw * gh) { i ->
        val x = (i % gw) * step + step / 2
        val y = (i / gw) * step + step / 2
        (gray[y * width + x].toInt() and 0xFF) <= threshold
    }

    // Connected blobs (4-neighbour), with their size and centroid.
    val label = IntArray(gw * gh) { -1 }
    val sizes = ArrayList<Int>()
    val sumX = ArrayList<Long>()
    val sumY = ArrayList<Long>()
    val queue = IntArray(gw * gh)
    for (start in 0 until gw * gh) {
        if (!dark[start] || label[start] >= 0) continue
        val id = sizes.size
        var head = 0
        var tail = 0
        fun push(c: Int) {
            if (!dark[c] || label[c] >= 0) return
            label[c] = id
            queue[tail++] = c
        }
        push(start)
        var n = 0
        var sx = 0L
        var sy = 0L
        while (head < tail) {
            val c = queue[head++]
            val cx = c % gw
            val cy = c / gw
            n++
            sx += cx
            sy += cy
            if (cx > 0) push(c - 1)
            if (cx < gw - 1) push(c + 1)
            if (cy > 0) push(c - gw)
            if (cy < gh - 1) push(c + gw)
        }
        sizes += n
        sumX += sx
        sumY += sy
    }

    val minArea = MIN_AREA_SHARE * gw * gh
    val candidates = sizes.indices.filter { sizes[it] >= minArea }.sortedByDescending { sizes[it] }.take(MAX_CANDIDATES)
    for (id in candidates) {
        val mx = sumX[id].toDouble() / sizes[id]
        val my = sumY[id].toDouble() / sizes[id]
        val xs = ArrayList<Double>(RAYS)
        val ys = ArrayList<Double>(RAYS)
        for (k in 0 until RAYS) {
            val t = 2 * PI * k / RAYS
            val dx = cos(t)
            val dy = sin(t)
            var r = 0.0
            var lastX = -1.0
            var lastY = -1.0
            while (true) {
                val x = mx + r * dx
                val y = my + r * dy
                val ix = x.toInt()
                val iy = y.toInt()
                if (x < 0 || y < 0 || ix >= gw || iy >= gh) break
                if (label[iy * gw + ix] == id) {
                    lastX = x
                    lastY = y
                }
                r += 0.5
            }
            if (lastX >= 0) {
                xs += (lastX + 0.5) * step
                ys += (lastY + 0.5) * step
            }
        }
        val e = robustEllipse(xs, ys) ?: continue
        if (accepts(e, xs, ys, width, height, step, dark, gw, gh)) return e
    }
    return null
}

/** [fitEllipse] through the points, then again without those more than 3x the median residual off. */
private fun robustEllipse(xs: List<Double>, ys: List<Double>): FittedEllipse? {
    if (xs.size < MIN_ON_OUTLINE_SHARE * RAYS) return null
    val first = fitEllipse(xs.toDoubleArray(), ys.toDoubleArray()) ?: return null
    val res = xs.indices.map { abs(residual(first, xs[it], ys[it])) }
    val cut = max(3 * res.sorted()[res.size / 2], 0.01 * first.semiMajor)
    val keep = xs.indices.filter { res[it] <= cut }
    if (keep.size < MIN_ON_OUTLINE_SHARE * RAYS) return null
    return fitEllipse(DoubleArray(keep.size) { xs[keep[it]] }, DoubleArray(keep.size) { ys[keep[it]] })
}

/**
 * Approximate signed distance of (x, y) from [e], in px (positive outside): along the ray from the
 * centre, from the point to where that ray meets the ellipse.
 */
private fun residual(e: FittedEllipse, x: Double, y: Double): Double {
    val c = cos(e.rotationRad.toDouble())
    val s = sin(e.rotationRad.toDouble())
    val u = (x - e.cx) * c + (y - e.cy) * s
    val v = -(x - e.cx) * s + (y - e.cy) * c
    val rho = sqrt((u / e.semiMajor) * (u / e.semiMajor) + (v / e.semiMinor) * (v / e.semiMinor))
    if (rho == 0.0) return -e.semiMinor.toDouble()
    return sqrt(u * u + v * v) * (1 - 1 / rho)
}

private fun accepts(
    e: FittedEllipse,
    xs: List<Double>,
    ys: List<Double>,
    width: Int,
    height: Int,
    step: Int,
    dark: BooleanArray,
    gw: Int,
    gh: Int,
): Boolean {
    if (e.semiMajor < MIN_SEMI_MAJOR_SHARE * min(width, height)) return false
    if (e.semiMinor / e.semiMajor < MIN_ROUNDNESS) return false
    if (e.cx !in 0f..width.toFloat() || e.cy !in 0f..height.toFloat()) return false
    val tol = MAX_RESIDUAL_SHARE * e.semiMajor
    if (xs.indices.count { abs(residual(e, xs[it], ys[it])) <= tol } < MIN_ON_OUTLINE_SHARE * RAYS) return false
    // Dark inside: sample the ellipse shrunk to 95 % on a coarse polar grid.
    var inside = 0
    var darkInside = 0
    val c = cos(e.rotationRad.toDouble())
    val s = sin(e.rotationRad.toDouble())
    for (ri in 1..10) {
        val f = 0.95 * ri / 10
        for (k in 0 until 72) {
            val t = 2 * PI * k / 72
            val u = f * e.semiMajor * cos(t)
            val v = f * e.semiMinor * sin(t)
            val gx = ((e.cx + u * c - v * s) / step).toInt()
            val gy = ((e.cy + u * s + v * c) / step).toInt()
            if (gx < 0 || gy < 0 || gx >= gw || gy >= gh) continue
            inside++
            if (dark[gy * gw + gx]) darkInside++
        }
    }
    return inside > 0 && darkInside >= MIN_DARK_FILL * inside
}
