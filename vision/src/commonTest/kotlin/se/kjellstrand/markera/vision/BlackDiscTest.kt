package se.kjellstrand.markera.vision

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlackDiscTest {

    /** A tilted target: target mm -> image px, about 4.5 px/mm (as in RingRefineTest). */
    private val camera = doubleArrayOf(4.6, 0.2, 600.0, 0.15, 4.1, 600.0, 0.00012, 0.0005, 1.0)
    private val size = 1200

    private fun project(xMm: Double, yMm: Double): Pair<Double, Double> {
        val w = camera[6] * xMm + camera[7] * yMm + camera[8]
        return (camera[0] * xMm + camera[1] * yMm + camera[2]) / w to (camera[3] * xMm + camera[4] * yMm + camera[5]) / w
    }

    private val plane = run {
        val pts = listOf(-100.0 to 0.0, 100.0 to 0.0, 0.0 to -100.0, 0.0 to 100.0).map { project(it.first, it.second) }
        assertNotNull(TargetPlane.fromCross(pts.map { it.first }.toDoubleArray(), pts.map { it.second }.toDoubleArray(), 100.0))
    }
    private val truthCentre = project(0.0, 0.0)
    private val pxPerMm = assertNotNull(plane.circleOutline(100.0)).semiMajor / 100.0

    /**
     * The black (radius 100 mm) on white paper; [lines] draws the 1 mm white lines inside it, and
     * [pasters] covers them with black squares (as a pasted-over target is).
     */
    private fun photo(lines: Boolean, pasters: Boolean = false) = ByteArray(size * size).also { out ->
        for (y in 0 until size) for (x in 0 until size) {
            val (u, v) = plane.toMm(x.toDouble(), y.toDouble())
            val r = hypot(u, v)
            val onLine = lines && doubleArrayOf(12.5, 25.0, 50.0, 75.0).any { abs(r - it) < 0.5 }
            val pasted = pasters && r < 95.0 && ((u + 200).toInt() / 9 + (v + 200).toInt() / 9) % 3 != 0
            val white = r >= 100.0 || (onLine && !pasted)
            out[y * size + x] = (if (white) 225 else 25).toByte()
        }
    }

    @Test
    fun findsTheCentreOfATiltedTargetFromItsBlackAlone() {
        val g = assertNotNull(blackDiscGeometry(photo(lines = true), size, size))
        assertEquals(CentreMethod.BLACK_DISC, g.centre.method)
        val err = hypot(g.centre.x - truthCentre.first, g.centre.y - truthCentre.second) / pxPerMm
        assertTrue(err < 0.2, "centre off by $err mm")
    }

    @Test
    fun aBlackWithoutVisibleWhiteLinesGivesNoCentre() {
        // The edge alone cannot place the centre of a tilted target: no guess.
        assertNull(blackDiscGeometry(photo(lines = false), size, size))
    }

    @Test
    fun linesShowingBetweenPastersStillPlaceTheCentre() {
        val g = assertNotNull(blackDiscGeometry(photo(lines = true, pasters = true), size, size))
        val err = hypot(g.centre.x - truthCentre.first, g.centre.y - truthCentre.second) / pxPerMm
        assertTrue(err < 0.2, "centre off by $err mm")
    }

    @Test
    fun aDarkBlobThatIsNotATargetGivesNoCentre() {
        val square = ByteArray(size * size) { i ->
            val x = i % size
            val y = i / size
            (if (x in 300..900 && y in 300..900) 25 else 225).toByte()
        }
        assertNull(blackDiscGeometry(square, size, size))
        assertNull(blackDiscGeometry(ByteArray(size * size) { 120 }, size, size))
    }

    /**
     * A finger's placement: the four edge points [scale] times the radius out (and the left one
     * 2 mm further), the centre [offMm] mm right and up.
     */
    private fun handPlaced(offMm: Double, scale: Double = 1.03): Pair<CentreEstimate, FittedEllipse> {
        val pts = listOf(-102.0 * scale to 0.0, 100.0 * scale to 0.0, 0.0 to -100.0 * scale, 0.0 to 100.0 * scale)
            .map { project(it.first, it.second) }
        val cross = assertNotNull(TargetPlane.fromCross(pts.map { it.first }.toDoubleArray(), pts.map { it.second }.toDoubleArray(), 100.0))
        val (cx, cy) = project(offMm * 0.8, -offMm * 0.6)
        return CentreEstimate(cx.toFloat(), cy.toFloat(), CentreMethod.MANUAL) to assertNotNull(cross.circleOutline(100.0))
    }

    @Test
    fun aHandPlacedCentreSnapsOntoTheWhiteLines() {
        val (centre, ring) = handPlaced(offMm = 5.0)
        val g = assertNotNull(snapHandGeometry(photo(lines = true), size, size, centre, ring))
        assertEquals(CentreMethod.MANUAL, g.centre.method)
        val err = hypot(g.centre.x - truthCentre.first, g.centre.y - truthCentre.second) / pxPerMm
        assertTrue(err < 0.2, "centre off by $err mm")
        val truth = assertNotNull(plane.circleOutline(100.0))
        assertTrue(abs(g.ring.semiMajor - truth.semiMajor) / pxPerMm < 1.0, "semi-major ${g.ring.semiMajor} vs ${truth.semiMajor}")
    }

    @Test
    fun aHandPlacementTheLinesDoNotBackStands() {
        // No white lines: nothing pins the centre, so the hand placement is kept (null).
        val (centre, ring) = handPlaced(offMm = 3.0)
        assertNull(snapHandGeometry(photo(lines = false), size, size, centre, ring))
        // Too far off for the fit to come back (it refuses a move over 8 mm).
        val (far, farRing) = handPlaced(offMm = 15.0)
        assertNull(snapHandGeometry(photo(lines = true), size, size, far, farRing))
    }

    @Test
    fun onlyAHandPlacementIsSnapped() {
        val (centre, ring) = handPlaced(offMm = 3.0)
        assertNull(snapHandGeometry(photo(lines = true), size, size, centre.copy(method = CentreMethod.LINE_INTERSECTION), ring))
        // And the plain fit still never refines a hand placement.
        assertNull(refineGeometry(photo(lines = true), size, size, centre, ring))
    }

    @Test
    fun theOutlineIsTheBlacksEdge() {
        val e = assertNotNull(blackDiscOutline(photo(lines = true), size, size))
        val truth = assertNotNull(plane.circleOutline(100.0))
        assertTrue(abs(e.semiMajor - truth.semiMajor) / pxPerMm < 1.5, "semi-major ${e.semiMajor} vs ${truth.semiMajor}")
        assertTrue(abs(e.semiMinor - truth.semiMinor) / pxPerMm < 1.5, "semi-minor ${e.semiMinor} vs ${truth.semiMinor}")
    }
}
