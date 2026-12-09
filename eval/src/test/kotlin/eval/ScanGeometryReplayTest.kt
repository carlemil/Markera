package eval

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import se.kjellstrand.markera.vision.CentreEstimate
import se.kjellstrand.markera.vision.CentreMethod
import se.kjellstrand.markera.vision.DigitDetection
import se.kjellstrand.markera.vision.FittedEllipse
import se.kjellstrand.markera.vision.blackDiscGeometry
import se.kjellstrand.markera.vision.estimateCentre
import se.kjellstrand.markera.vision.fit67Ring
import se.kjellstrand.markera.vision.lumaFromArgb
import se.kjellstrand.markera.vision.refineGeometry
import se.kjellstrand.markera.vision.rowDigitCounts
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.hypot

/**
 * Replays the scan's geometry phase (digit centre -> probe ring -> refinement, else the black disc)
 * on saved photos with OCR digits recorded elsewhere, so the iOS digit reader can be judged on the
 * desktop: the simulator's Vision reads far more digits than a phone's, macOS Vision behaves like the
 * phone. `eval/ios-ocr/README.md` says how to record the digits and pull the photos.
 *
 * `<dir>/digits.tsv`: `id <TAB> width <TAB> height <TAB> v,conf,l,t,r,b;...` per photo
 * `<dir>/img/<id>.jpg`, and optionally `<dir>/truth.tsv`: `id <TAB> cx <TAB> cy <TAB> r67` (px), a
 * trusted centre and the 6/7 radius to turn px into mm. Skipped when the folder is absent (user photos
 * stay outside the repo).
 *
 *   ./gradlew :eval:test --tests eval.ScanGeometryReplayTest -Dreplay.dir=<dir>
 */
class ScanGeometryReplayTest {

    private val dir = File(System.getProperty("replay.dir", "D:/ml/scan-replay"))

    private class Truth(val cx: Double, val cy: Double, val r67: Double)

    @Test
    fun `replayed geometry finds a centre and never a wrong one`() {
        val tsv = File(dir, "digits.tsv")
        assumeTrue("no replay data at $dir", tsv.isFile)
        val truth = File(dir, "truth.tsv").takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }
            ?.associate { line -> line.split('\t').let { it[0] to Truth(it[1].toDouble(), it[2].toDouble(), it[3].toDouble()) } }
            .orEmpty()
        var total = 0
        val byMethod = mutableMapOf<String, Int>()
        val wrong = mutableListOf<String>()
        for (line in tsv.readLines().filter { it.isNotBlank() }) {
            val f = line.split('\t')
            val id = f[0]
            val width = f[1].toInt()
            val height = f[2].toInt()
            val digits = f.getOrNull(3).orEmpty().split(';').filter { it.isNotBlank() }.map { d ->
                val n = d.split(',').map { it.toFloat() }
                DigitDetection(n[2], n[3], n[4], n[5], n[0].toInt(), n[1])
            }
            val img = ImageIO.read(File(dir, "img/$id.jpg")) ?: continue
            if (img.width != width || img.height != height) continue
            total++
            val gray = lumaFromArgb(img.getRGB(0, 0, width, height, null, 0, width))
            val started = System.nanoTime()
            val (centre, ring) = geometry(digits, gray, width, height)
            val ms = (System.nanoTime() - started) / 1_000_000
            val method = if (ring == null) "none" else centre.method.name
            byMethod[method] = (byMethod[method] ?: 0) + 1
            val t = truth[id]
            val errMm = if (ring != null && t != null) hypot(centre.x - t.cx, centre.y - t.cy) / t.r67 * 100 else null
            if (errMm != null && errMm > MAX_ERROR_MM) wrong += "$id %.1f mm".format(errMm)
            val (rowsH, rowsV) = rowDigitCounts(digits)
            println(
                "[replay] $id: ${digits.size} digits (6-9 rows h$rowsH v$rowsV) -> $method" +
                    (if (ring != null) " (%.0f, %.0f)".format(centre.x, centre.y) else "") +
                    (errMm?.let { ", %.1f mm from truth".format(it) } ?: "") + ", $ms ms",
            )
        }
        assumeTrue("no photos replayed", total > 0)
        println("[replay] $total photos: $byMethod; over $MAX_ERROR_MM mm from truth: $wrong")
        assertTrue("centres over $MAX_ERROR_MM mm from truth: $wrong", wrong.isEmpty())
    }

    /** The scan's geometry phase, as `TargetScanController.runPipeline` settles it. */
    private fun geometry(
        digits: List<DigitDetection>,
        gray: ByteArray,
        width: Int,
        height: Int,
    ): Pair<CentreEstimate, FittedEllipse?> {
        val digitCentre = estimateCentre(digits, width, height)
        val probe = fit67Ring(gray, width, height, digits, digitCentre)
        if (probe == null) {
            val disc = blackDiscGeometry(gray, width, height) ?: return digitCentre to null
            return disc.centre to disc.ring
        }
        val refined = refineGeometry(gray, width, height, digitCentre, probe)
        return (refined?.centre ?: digitCentre) to (refined?.ring ?: probe)
    }

    private companion object {
        /** Further than this from a trusted centre is a wrong centre, not a rough one. */
        const val MAX_ERROR_MM = 3.0
    }
}
