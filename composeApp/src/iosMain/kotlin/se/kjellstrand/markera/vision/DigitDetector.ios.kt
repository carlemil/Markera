@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package se.kjellstrand.markera.vision

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import platform.CoreGraphics.CGImageCreateWithImageInRect
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRect
import platform.CoreGraphics.CGRectMake
import platform.CoreImage.CIContext
import platform.CoreImage.CIFilter
import platform.CoreImage.CIImage
import platform.CoreImage.createCGImage
import platform.CoreImage.filterWithName
import platform.CoreImage.kCIInputImageKey
import platform.Foundation.NSError
import platform.Foundation.setValue
import platform.Foundation.NSMakeRange
import platform.Vision.VNImageRequestHandler
import platform.Vision.VNRecognizeTextRequest
import platform.Vision.VNRecognizedText
import platform.Vision.VNRecognizedTextObservation
import platform.Vision.VNRequestTextRecognitionLevelAccurate
import se.kjellstrand.markera.diag.ErrorLog
import kotlin.time.TimeSource

/**
 * iOS [DigitDetector] backed by Apple Vision's text recogniser. Only single
 * characters '1'..'9' are kept (same rule as the Android/ML Kit actual) and the
 * normalised bottom-left boxes are converted to the image's top-left pixel
 * space, which is what [DigitDetection] and [Detection] share.
 *
 * On a phone, Vision drops many of the target's lone ring digits in the full
 * frame (ML Kit reads them), often leaving a row too short for [estimateCentre].
 * When the full-frame digits give no centre, 2x2 overlapping tiles of the frame
 * are read too (in parallel), and if that still gives none, the same tiles of
 * its inverted copy; the merged list keeps the first box of any overlapping
 * pair. On 67 saved photos (macOS Vision) the frame alone gave a centre on 24,
 * the plain tiles on 32 more and the inverted ones on 5 more. The
 * simulator's Vision reads far more digits than a phone's, so it hides this:
 * check changes here against macOS Vision, which behaves like the phone.
 */
actual class DigitDetector actual constructor() {

    // Made on the first fallback only: a CIContext is costly to create.
    private val ciContext by lazy { CIContext.contextWithOptions(null) }

    actual suspend fun detect(image: PlatformImage): List<DigitDetection> =
        withContext(Dispatchers.Default) {
            // A CIImage-backed UIImage has no CGImage; Vision needs one.
            val cg = image.CGImage ?: error("image has no CGImage")
            val w = image.width
            val h = image.height
            val started = TimeSource.Monotonic.markNow()

            val full = recognise(cg, 0.0, 0.0)
            if (estimateCentre(full, w, h).method != CentreMethod.NONE) {
                println("DigitDetector: ${full.size} digits in ${started.elapsedNow()}")
                return@withContext full
            }

            var merged = withoutOverlaps(full + recogniseTiles(cg))
            var stage = "tiles"
            if (estimateCentre(merged, w, h).method == CentreMethod.NONE) {
                invert(cg)?.let { inverted ->
                    try {
                        merged = withoutOverlaps(merged + recogniseTiles(inverted))
                        stage = "tiles + inverted tiles"
                    } finally {
                        CGImageRelease(inverted)
                    }
                }
            }
            ErrorLog.breadcrumb(
                "scan",
                "digit OCR fallback ($stage): ${full.size} -> ${merged.size} digits ${started.elapsedNow()}",
            )
            merged
        }

    /** Reads [TILES]x[TILES] overlapping tiles, each [TILE_FRACTION] of a side, all at once. */
    private suspend fun recogniseTiles(cg: CGImageRef): List<DigitDetection> = coroutineScope {
        val w = CGImageGetWidth(cg).toDouble()
        val h = CGImageGetHeight(cg).toDouble()
        val tw = (w * TILE_FRACTION).toInt().toDouble()
        val th = (h * TILE_FRACTION).toInt().toDouble()
        val reads = (0 until TILES * TILES).map { i ->
            val x = (i % TILES * (w - tw) / (TILES - 1)).toInt().toDouble()
            val y = (i / TILES * (h - th) / (TILES - 1)).toInt().toDouble()
            async(Dispatchers.Default) {
                val tile = CGImageCreateWithImageInRect(cg, CGRectMake(x, y, tw, th)) ?: return@async emptyList()
                try {
                    recognise(tile, x, y)
                } finally {
                    CGImageRelease(tile)
                }
            }
        }
        reads.awaitAll().flatten()
    }

    /** [cg] with its colours inverted (a +1 reference the caller releases), or null. */
    private fun invert(cg: CGImageRef): CGImageRef? {
        val filter = CIFilter.filterWithName("CIColorInvert") ?: return null
        filter.setValue(CIImage(cGImage = cg), forKey = kCIInputImageKey)
        val out = filter.outputImage ?: return null
        return ciContext.createCGImage(out, fromRect = out.extent)
    }

    actual fun close() {}
}

/** Tiles per side in the fallback round, and each tile's share of a side. */
private const val TILES = 2
private const val TILE_FRACTION = 0.6

/** Boxes overlapping an earlier kept one by more than this IoU are the same digit. */
private const val SAME_DIGIT_IOU = 0.3f

/**
 * Vision's digits in [cg], in the frame's pixel space: [cg] is a region of the
 * frame whose top-left corner sits at [offsetX],[offsetY].
 */
private fun recognise(cg: CGImageRef, offsetX: Double, offsetY: Double): List<DigitDetection> {
    val w = CGImageGetWidth(cg).toDouble()
    val h = CGImageGetHeight(cg).toDouble()
    val request = VNRecognizeTextRequest()
    request.recognitionLevel = VNRequestTextRecognitionLevelAccurate
    request.usesLanguageCorrection = false
    // The synchronous form: performRequests blocks until done, and we
    // are already off the main thread.
    memScoped {
        val err = alloc<ObjCObjectVar<NSError?>>()
        val ok = VNImageRequestHandler(cGImage = cg, options = mapOf<Any?, Any>())
            .performRequests(listOf(request), err.ptr)
        if (!ok) error(err.value?.localizedDescription ?: "text recognition failed")
    }

    val observations = request.results?.filterIsInstance<VNRecognizedTextObservation>()
        ?: emptyList()
    val out = mutableListOf<DigitDetection>()
    for (obs in observations) {
        val candidate = obs.topCandidates(1.convert())
            .filterIsInstance<VNRecognizedText>()
            .firstOrNull() ?: continue
        val text = candidate.string
        val conf = candidate.confidence.toFloat()
        for ((start, token) in text.tokens()) {
            val digit = token.singleDigitOrNull() ?: continue
            val box = candidate
                .boundingBoxForRange(NSMakeRange(start.convert(), 1.convert()), null)
                ?.boundingBox
            // Vision refuses per-character boxes for some candidates;
            // the observation's own box only means this digit when the
            // digit is all the observation says.
                ?: if (text.trim() == token) obs.boundingBox else continue
            out += box.toDigitDetection(w, h, offsetX, offsetY, digit, conf)
        }
    }
    return out
}

/** [digits] in order, without any box that overlaps one kept before it. */
private fun withoutOverlaps(digits: List<DigitDetection>): List<DigitDetection> {
    val kept = mutableListOf<DigitDetection>()
    for (d in digits) {
        if (kept.none { iou(it, d) > SAME_DIGIT_IOU }) kept += d
    }
    return kept
}

private fun iou(a: DigitDetection, b: DigitDetection): Float {
    val iw = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f)
    val ih = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
    val inter = iw * ih
    val union = (a.right - a.left) * (a.bottom - a.top) + (b.right - b.left) * (b.bottom - b.top) - inter
    return if (union > 0f) inter / union else 0f
}

/** Whitespace-separated tokens with their start index in the string. */
private fun String.tokens(): List<Pair<Int, String>> {
    val out = mutableListOf<Pair<Int, String>>()
    var i = 0
    while (i < length) {
        if (this[i].isWhitespace()) {
            i++
            continue
        }
        var j = i
        while (j < length && !this[j].isWhitespace()) j++
        out += i to substring(i, j)
        i = j
    }
    return out
}

/**
 * Vision's normalised, bottom-left rect in a [w]x[h] region to top-left pixel
 * space, shifted by the region's offset in the frame.
 */
private fun CValue<CGRect>.toDigitDetection(
    w: Double,
    h: Double,
    offsetX: Double,
    offsetY: Double,
    digit: Int,
    conf: Float,
) =
    useContents {
        DigitDetection(
            left = (offsetX + origin.x * w).toFloat(),
            top = (offsetY + (1.0 - (origin.y + size.height)) * h).toFloat(),
            right = (offsetX + (origin.x + size.width) * w).toFloat(),
            bottom = (offsetY + (1.0 - origin.y) * h).toFloat(),
            value = digit,
            conf = conf,
        )
    }
