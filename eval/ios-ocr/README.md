# Replaying the scan's geometry on saved photos

`eval.ScanGeometryReplayTest` runs the scan's geometry phase (digit centre → probe ring →
refinement, else the black disc) on saved photos, with digits an OCR engine read for them. It is
how the iOS digit reader was judged in December 2026: a phone's Vision dropped most of the lone
ring digits, so iPhones found no centre on about half the scans.

**Test with macOS Vision, not the simulator.** Matched against the phones' own Sentry results on
36 photos, macOS Vision agreed 29 times with near-identical digit counts; the iOS simulator's
Vision read 2–4× more digits than a phone and agreed 19 times, so it hides OCR failures.

## Data folder (outside the repo: user photos)

```
<dir>/img/<id>.jpg     the stored frames (square, as saved)
<dir>/digits.tsv       id <TAB> width <TAB> height <TAB> v,conf,l,t,r,b;...   (from DigitOcr.swift)
<dir>/truth.tsv        optional: id <TAB> cx <TAB> cy <TAB> r67   trusted centre, 6/7 radius (px)
```

`truth.tsv` should hold only centres the app found by itself, or that someone checked: a
hand-placed geometry is no truth (the scan placed by hand stores the default draft, centre at the
frame's middle, when nobody moved it), and on 973/975 (Dec 2026) the stored centre was itself
about 5 mm off.

## Steps

1. Photos and geometry, read-only from production (Mac mini; the DB is copied inside a throwaway
   container, the volume is mounted read-only):

   ```sh
   ssh macmini "zsh -lc 'docker run --rm -i -v server_markera-data:/data:ro alpine sh -s'" < pull.sh > pull.tar
   ```

   where `pull.sh` installs `sqlite`, copies `/data/markera.db` to `/tmp`, runs
   `sqlite3 -json` on `series` for the wanted rows and tars `/data/images/<id>.jpg` with it.
   `centre_x`, `centre_y`, `ring_semi_major` give `truth.tsv`.

2. Digits, on the Mac:

   ```sh
   swiftc -O eval/ios-ocr/DigitOcr.swift -o digit-ocr
   ./digit-ocr <dir> > <dir>/digits.tsv            # the app's reader
   ./digit-ocr <dir> --full-only > <dir>/digits.tsv  # the full-frame pass alone
   ```

3. Replay, on Windows or the Mac:

   ```sh
   ./gradlew :eval:test --tests eval.ScanGeometryReplayTest -Dreplay.dir=<dir>
   ```

   One line per photo (digits, 6..9 row counts, method, mm from truth, time) and a summary; it
   fails if any centre lands over 3 mm from its truth.

## December 2026 results (67 photos saved 7–8 Dec, 51 trusted centres)

| digits | centre found | wrong (> 3 mm) |
|---|---|---|
| full frame only, digits alone | 24 | 0 |
| full frame only, + black disc | 60 | 0 |
| + tiles and inverted tiles, + black disc | 64 | 0 |
