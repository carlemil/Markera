// Records the iOS app's digit reads for saved photos, for eval.ScanGeometryReplayTest.
//
// Mirrors composeApp/src/iosMain/.../vision/DigitDetector.ios.kt: Vision's accurate text recogniser,
// no language correction, single digits 1..9 only, per-character boxes; the full frame first, then
// (when those digits give no centre) 2x2 tiles of 60 % a side, then the same tiles of the inverted
// frame, merged keeping the first of boxes overlapping by IoU > 0.3. The centre check here is a quick
// stand-in for estimateCentre (6..9 digits, two rows of 3+); the replay test applies the real one.
//
// Run it on macOS, not in the simulator: the simulator's Vision reads far more digits than a
// phone's, while macOS Vision behaves like the phone.
//
//   swiftc -O DigitOcr.swift -o digit-ocr && ./digit-ocr <dir with img/<id>.jpg> > <dir>/digits.tsv
//   ./digit-ocr <dir> --full-only   # the full-frame pass alone (the app before 1.17.1)
import CoreGraphics
import CoreImage
import Foundation
import ImageIO
import Vision

struct Digit { let v: Int; let conf: Float; let l, t, r, b: Double }

func tokens(_ s: String) -> [(Int, String)] {
    var out: [(Int, String)] = []
    let c = Array(s)
    var i = 0
    while i < c.count {
        if c[i].isWhitespace { i += 1; continue }
        var j = i
        while j < c.count && !c[j].isWhitespace { j += 1 }
        out.append((i, String(c[i..<j])))
        i = j
    }
    return out
}

/// Vision's digits in `cg`, a region of the frame with its top-left corner at (ox, oy).
func recognise(_ cg: CGImage, ox: Double, oy: Double) -> [Digit] {
    let w = Double(cg.width), h = Double(cg.height)
    let req = VNRecognizeTextRequest()
    req.recognitionLevel = .accurate
    req.usesLanguageCorrection = false
    try? VNImageRequestHandler(cgImage: cg, options: [:]).perform([req])
    var out: [Digit] = []
    for obs in req.results ?? [] {
        guard let cand = obs.topCandidates(1).first else { continue }
        let text = cand.string
        for (start, tok) in tokens(text) {
            guard tok.count == 1, let ch = tok.first, ("1"..."9").contains(ch) else { continue }
            let idx = text.index(text.startIndex, offsetBy: start)
            var box = (try? cand.boundingBox(for: idx..<text.index(after: idx)))?.boundingBox
            if box == nil && text.trimmingCharacters(in: .whitespaces) == tok { box = obs.boundingBox }
            guard let b = box else { continue }
            out.append(Digit(v: Int(String(ch))!, conf: cand.confidence,
                             l: ox + b.origin.x * w, t: oy + (1 - (b.origin.y + b.height)) * h,
                             r: ox + (b.origin.x + b.width) * w, b: oy + (1 - b.origin.y) * h))
        }
    }
    return out
}

func tiles(_ cg: CGImage) -> [Digit] {
    let w = Double(cg.width), h = Double(cg.height)
    let tw = Int(w * 0.6), th = Int(h * 0.6)
    var out: [Digit] = []
    for i in 0..<4 {
        let x = Int(Double(i % 2) * (w - Double(tw))), y = Int(Double(i / 2) * (h - Double(th)))
        if let tile = cg.cropping(to: CGRect(x: x, y: y, width: tw, height: th)) {
            out += recognise(tile, ox: Double(x), oy: Double(y))
        }
    }
    return out
}

func iou(_ a: Digit, _ b: Digit) -> Double {
    let iw = max(0, min(a.r, b.r) - max(a.l, b.l)), ih = max(0, min(a.b, b.b) - max(a.t, b.t))
    let i = iw * ih
    let u = (a.r - a.l) * (a.b - a.t) + (b.r - b.l) * (b.b - b.t) - i
    return u > 0 ? i / u : 0
}

func withoutOverlaps(_ ds: [Digit]) -> [Digit] {
    var kept: [Digit] = []
    for d in ds where !kept.contains(where: { iou($0, d) > 0.3 }) { kept.append(d) }
    return kept
}

/// Rough stand-in for estimateCentre: 6..9 digits split into rows about their median, 3+ in each.
func likelyCentre(_ ds: [Digit]) -> Bool {
    let u = ds.filter { (6...9).contains($0.v) && $0.conf >= 0.3 }
    guard u.count >= 6 else { return false }
    let xs = u.map { ($0.l + $0.r) / 2 }.sorted(), ys = u.map { ($0.t + $0.b) / 2 }.sorted()
    let mx = xs[xs.count / 2], my = ys[ys.count / 2]
    let horizontal = u.filter { abs(($0.l + $0.r) / 2 - mx) >= abs(($0.t + $0.b) / 2 - my) }.count
    return horizontal >= 3 && u.count - horizontal >= 3
}

let args = CommandLine.arguments
guard args.count >= 2 else {
    FileHandle.standardError.write("usage: digit-ocr <dir with img/> [--full-only]\n".data(using: .utf8)!)
    exit(2)
}
let fullOnly = args.contains("--full-only")
let imgDir = args[1] + "/img"
let ci = CIContext()
for f in (try FileManager.default.contentsOfDirectory(atPath: imgDir)).filter({ $0.hasSuffix(".jpg") }).sorted() {
    guard let src = CGImageSourceCreateWithURL(URL(fileURLWithPath: imgDir + "/" + f) as CFURL, nil),
          let cg = CGImageSourceCreateImageAtIndex(src, 0, nil) else { continue }
    var ds = recognise(cg, ox: 0, oy: 0)
    if !fullOnly && !likelyCentre(ds) {
        ds = withoutOverlaps(ds + tiles(cg))
        if !likelyCentre(ds),
           let inv = ci.createCGImage(CIImage(cgImage: cg).applyingFilter("CIColorInvert"),
                                      from: CGRect(x: 0, y: 0, width: cg.width, height: cg.height)) {
            ds = withoutOverlaps(ds + tiles(inv))
        }
    }
    let digits = ds.map { String(format: "%d,%.3f,%.1f,%.1f,%.1f,%.1f", $0.v, $0.conf, $0.l, $0.t, $0.r, $0.b) }
    print("\(f.dropLast(4))\t\(cg.width)\t\(cg.height)\t\(digits.joined(separator: ";"))")
}
