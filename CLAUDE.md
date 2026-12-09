# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

Markera is a Kotlin Multiplatform + Compose Multiplatform app (Android + iOS) that
scores precision-shooting series from a photo of the target. See `README.md` for the
goal and a history of detection approaches tried (and which are in use vs. abandoned).

## Signposts (reading big files)

Every code file (`.kt`, `.kts`, `.swift`, `.c`, `.h`, `.py`, `.sh`, `.js`/`.mjs`) has a hidden, gitignored
**signpost** beside it: `.<file name>.h`, e.g. `server/.../.Admin.kt.h` for `Admin.kt`. It lists the file's
functions, classes, Ktor routes and the JS functions inside `const val …JS = """` strings, each with an
inclusive line range. Before reading a code file of more than ~300 lines, read its signpost and then only the
ranges you need (`Read` with `offset`/`limit`). The header's sha1 is the source's; if the file changed since,
treat the ranges as approximate. `.claude/hooks/signposts.mjs` keeps them current (after every
Edit/Write, and `--sync` at session start and from the git hooks in `.githooks/` after a pull, checkout or
rebase — each clone enables those once with `git config core.hooksPath .githooks`);
`node .claude/hooks/signposts.mjs <file>` regenerates one by hand.

## Build & test commands

```sh
./gradlew :composeApp:assembleDebug     # the app (needs a back camera)
./gradlew :composeApp:installDebug

./gradlew :composeApp:testDebugUnitTest # JVM unit tests
./gradlew :vision:jvmTest              # fast pure geometry/scoring tests
# single test class:
./gradlew :vision:jvmTest --tests "se.kjellstrand.markera.vision.HitScoringTest"
```

CI (`.github/workflows/ci.yml`, GitHub Actions) runs the four Gradle tasks below plus `server/`'s `test` on every push to master and every PR; no iOS job.

### Tickets verification and test map

Follow [the project verification guide](docs/ticket-verification.md) for the
changed-area test map, final gate and artifact reuse rules. Development uses
targeted tests; independent final review retains the full relevant suite. When
Android tests and packaging are both required, use one PowerShell invocation:

```powershell
.\gradlew.bat :vision:jvmTest :vision:testDebugUnitTest :composeApp:testDebugUnitTest :composeApp:assembleDebug
```

Keep incremental outputs and daemons in normal iteration; no routine `clean`,
`--rerun-tasks` or daemon shutdown. Reuse a verified APK only with evidence for
the exact source, build inputs and artifact hash. Later fixes, changed integration
sources or configuration invalidate earlier verification; the guide details the
checks. Documentation-only changes follow the Tickets docs-only reference check.

### Release rule: UI tests before every upload

No build goes to a store (Play `publishRelease*`, `mac-beta.sh`, `fastlane metadata`/`submit`/`release`)
until the UI tests pass on the phone, against the exact source being shipped:

```powershell
$env:ANDROID_SERIAL="<phone serial>"; .\gradlew.bat :composeApp:connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=se.kjellstrand.markera.AppUiTest"
```

**The gate enforces it** (`gradle/ui-test-gate.gradle.kts`, `scripts/ui-gate.sh`). That run, on a
clean, committed tree, writes `.ui-test-pass` at the repo root (gitignored; line 1 = the HEAD sha)
only if it was the whole class (the runner arg exactly as above, not `#method`), every fresh result
XML has 0 failures/errors/skips, and HEAD and the clean tree held from start to end; a failing
AppUiTest run deletes it. Uploads refuse unless the record names HEAD and the tree is clean:
`checkUiTestGate` is a dependency of every Play `publish*` task (`promote*` is not gated: it moves
an already uploaded build); `scripts/mac.sh` checks before it sends an upload command;
`mac-sync.sh` copies the record to the Mac (or removes it there), where `mac-beta.sh`,
`mac-metadata.sh` and the Fastfile's `beta`/`metadata`/`release`/`submit`/`reupload` lanes check it
against the Mac clone's HEAD (the same commit). So commit first (version bump, notes, screenshots),
then test, then upload; any later commit, even docs, needs a new run. Emergency override, with a
loud warning: `-Pmarkera.skipUiGate=true` (Gradle) or `SKIP_UI_GATE=1` (scripts, fastlane; `mac.sh`
passes it on). `sh scripts/ui-gate-test.sh` tests the shell check.

`AppUiTest` (androidInstrumentedTest) runs the real `MarkeraApp` against a MockEngine backend with an
in-memory database and login store, so it never touches the phone's own data. It covers the 1.14.0
regressions (Home empty after sign-in; a backup-restored series cache shown with blank photos while
signed out), a sanity walk Home → History → Statistics → Settings, and the coaching settings
(shooting hand and Insights switch are saved, restored and fall back to Right/On) plus the Statistics
help's Insights section, the Insights tab (its offset finding and target, hidden when off) and the
Serie page's day link into it, the Home insight card, and the sight helper (mm and clicks, the
adjusted date and its Undo), and that series without a complete photo stay hidden on Home, History and Statistics, and the scan screen (a scan fills the total and boxes, a typed score is saved and shows in History, tap adds and long-press removes a hole, Save without a caliber asks for one, a rescan drops only the pending scan, a signed-out save stays on the phone, a failed local save keeps the frozen frame for another Save, Back on an unsaved scan asks first, a hand placement snaps onto the lines and Undo puts it back), and the Serie page (score, caliber and tag edits PUT at once and survive reopening, a removed detection is sent as deleted, Delete takes the series out of History, the arrows walk the list and Back returns to it, a failed photo says No photo, a refused upload offers Try again and a queued one says Not uploaded), and the account flows (signed out, Home counts the local series; signing in with some opens the claim dialog: Add uploads them, Delete asks first, Stay signed out and dismiss save no token; Sign out and Delete account keep local work and clear synced series; a 401 signs out with the session-expired toast), and the Suggestion box (Send waits for title and description, posts and goes back, works signed out with an optional e-mail, a server error keeps the text), and Settings (a language switch re-keys the app and is saved, the theme is saved, About shows the version and opens the privacy page), and navigation (every AppMenu ends with Export, Suggestion and Settings, leaving out the screen itself, and each item goes where it says; every Help opens and closes; the top-bar back and system Back return one step everywhere and Back on Home leaves the app; `MENU_OVERLAY_TAG`/`TOP_BAR_TAG` find them), and History (caliber, tag and date filters narrow the list and are saved, it keeps its scroll on Back from the Serie page, the back stack survives an activity recreation, a saved filter and saved open days are restored, the newest day opens unfolded, a filter change scrolls to the top, Export zips just the shown series, pull to refresh, offline keeps the list with a toast or offers Try again), and Statistics (the filter chips change what Target plots, the legend, the timeline knob and its photo, Trend's per-caliber lines, Drift or its empty text, no ring says so, and a day opened from the Serie page leaves History's filter alone), and Import images (with `ScanStandIns.pickImages` in place of the system picker: no caliber asks for one before the first scan; manual Save and Skip move on (a failed local save stays on the image, uncounted) and the EXIF date becomes the series time; auto saves what scored and reviews the rest after the pass, one summary toast and back Home; a failed local save goes to review), and the scan screen's side states (a refused camera permission explains and asks again on Allow access, through `ScanStandIns.cameraPermission`; the guide colour's pick is saved on Done, kept on Cancel, back to white on Default and read back on start; the debug overlay's raw boxes show and hide, in debug builds; with Detect holes off in Settings the scan screen says so before and after a scan, and turning it back on there scans normally). The scan tests use `AppServices.scanStandIns`: `FakeTarget.kt` draws a target and stands in for OCR and the hole model through the `ScanEngine` seam (`ui/markera/ScanEngine.kt`), so the real centre, ring and scoring code run. iOS shares that commonMain code,
so the same run gates the iOS upload. A failing UI test blocks the upload; fix it, rerun, then upload.
Add a test there for every UI regression found.

### Release build

`release` is minified + resource-shrunk (R8). Keep-rules live in
`composeApp/proguard-rules.pro` (three blocks: readable stack traces,
`ai.onnxruntime.**` for JNI, and the `<init>` of Firebase `ComponentRegistrar`s;
kotlinx-serialization ships its own consumer rules).
Mapping lands at `composeApp/build/outputs/mapping/release/mapping.txt` and rides
to Play inside the AAB, so the Play plugin needs no mapping config. Native symbol
tables (`ndk.debugSymbolLevel = "SYMBOL_TABLE"`) ride along too as
`BUNDLE-METADATA/com.android.tools.build.debugsymbols/` — that only works when
`android.ndkVersion` names an NDK that is actually installed (AGP's default may not
be, and then the extraction silently produces nothing).
**Release guard:** `:composeApp:checkReleaseInputs` (a dependency of `preReleaseBuild`, so of
every `assembleRelease`/`bundleRelease`/`publishRelease*`) fails unless `best.onnx` is in the
assets (≥ 1 MB) and `markera.google.client.id` and `markera.sentry.dsn` are non-empty
(`local.properties`, or `-P` overrides). Debug builds and `testDebugUnitTest` don't need them.
On iOS, `mac-beta.sh` and `CONFIGURATION=Release mac-build.sh` refuse a missing model, and `mac-beta.sh`
also refuses an empty `MARKERA_SENTRY_DSN` in `iosApp/Config/Local.xcconfig`.

Instrumented (`androidTest`) tests don't accept `--tests`; select with the runner arg,
and pin to one device with `ANDROID_SERIAL` (the task runs on every connected device,
including emulators):

```sh
ANDROID_SERIAL=<serial> ./gradlew :composeApp:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=se.kjellstrand.markera.BlackRing67Test
```

Some instrumented tests read images from the device (with an `index.txt`) and write
annotated overlays to the app's `filesDir`, pulled back via `run-as`:
`BlackRing67Test.probeRings` reads `/data/local/tmp/ring-probe/` plus the app's cached
series images, `CentreMosaicTest` reads `/data/local/tmp/centre-eval/`.

The `:eval` module is a JVM tool that evaluates the hole-detection ONNX model against
dataset images (the `/eval` project skill drives it):

```sh
./gradlew :eval:mosaic \
  -Dmosaic.seed=42   # optional; also -Dmosaic.images=<dir>, -Dmosaic.model=<path>
```

The explicit `:eval:mosaic` task always runs fresh inference (including with a fixed seed),
while unchanged compilation remains reusable. It fails if the external model or images
are missing. The ordinary `:eval:test` suite keeps optional-asset skips.

It consumes the same `:vision` KMP library as the app, with a desktop ONNX Runtime
detector standing in for the app's platform adapter. There is one production
geometry/scoring pipeline. The training dataset lives outside the repo
at `D:/ml/holes/dataset/images/train` (the default `mosaic.images`).

Project skills exist for the routine workflows: `/deploy` (build + adb install/launch on
the Pixel 11 Pro XL over wifi adb; never an emulator, and pin `ANDROID_SERIAL` to the phone
for `connectedDebugAndroidTest`, with it upright or auto-rotate off), `/eval` (detection-quality mosaic), `/markera-release` (version bump + Play
internal track).

### iOS (simulator on the Mac mini)

No iPhone: the iOS app is built and verified on the simulator over ssh
(`ssh macmini`). `iosApp/README.md` holds the recipes; the short form:

```sh
sh scripts/mac-sync.sh                         # mirror HEAD + uncommitted files to the Mac
sh scripts/mac.sh 'sh gradlew -q :composeApp:linkDebugFrameworkIosSimulatorArm64'
sh scripts/mac.sh 'sh gradlew :vision:iosSimulatorArm64Test :composeApp:iosSimulatorArm64Test'   # both commonTest suites on K/N
sh scripts/mac.sh 'bash scripts/mac-build.sh'  # xcodegen + xcodebuild + simctl install/launch
```

`CONFIGURATION=Release` builds release; the optimised framework link needs the
4 GB `org.gradle.jvmargs` in `gradle.properties` (`sh gradlew --stop` after changing
it). The Mac clone needs `best.onnx` copied into `composeApp/src/androidMain/assets/`
too (xcodegen bundles it from there). Kotlin/Native rejects test names containing
`,` or `()`. Store uploads: `bash scripts/mac-beta.sh` (binary → TestFlight),
`bash scripts/mac-metadata.sh` (listing), the fastlane `release` lane (submit).

### Model asset (required to build/run)

`best.onnx` (an Ultralytics YOLO11m export, ~40 MB, fp16 body with fp32 inputs/outputs — the
iOS ORT API has no fp16 tensors; `scripts/cast_model_io.py` makes one from an fp16
export) is **not** committed. Place it at
`composeApp/src/androidMain/assets/best.onnx` before building; the model runs at
1536×1536 input. Builds/detection won't work without it.

## Architecture

`:composeApp` KMP app plus the pure `:vision` KMP library. Both have Android and
iOS targets; `:vision` also has a JVM target for fast iteration and `:eval`.
All screens, navigation (`AppNavHost`), view models, strings (`composeResources`, `Res`)
live in the app's commonMain; geometry/scoring live in `vision/src/commonMain`.
`AppServices` (services + model path +
share) is built by `MainActivity` / `MainViewController`. Platform edges are
`expect`/`actual`: `HoleDetector`, `DigitDetector`, `PlatformImage` (`Bitmap` /
`UIImage`), `rememberFrameSource`, `rememberCameraPermission`, `rememberSignIn`,
`encodeSeriesJpeg`/`decodeSeriesJpeg`. The frame fed into detection comes from
`FrameSource` via `rememberFrameSource()`. Android: `CameraFrameSource`, a live CameraX
preview; `capture()` is a full-resolution `ImageCapture` still (~3000² on the OnePlus 9
Pro), cropped by a 1:1 `ViewPort` to exactly what the square preview shows;
`previewView.bitmap` (a ~1440² screen render) is only the fallback when `takePicture`
fails. iOS: AVFoundation `CameraFrameSource` on a device (compile-only, no iPhone to
test on) and `PhotoPickerFrameSource` (PHPicker, "Välj foto") on the simulator or
wherever no camera exists. That same frame is what gets stored.

### The scoring pipeline (the core, in `vision/`)

Per frozen frame, run in two phases (`ScanPhase` GEOMETRY → HOLES, driven from
`MarkeraScreen`):

1. **Holes** — `HoleDetector` (ONNX YOLO; Android runs ORT directly, iOS hands the
   letterboxed tensor to the Swift `OrtHoleModel` through the `HoleModel` protocol) →
   `Detection` boxes.
2. **Centre** — `DigitDetector` (ML Kit OCR on Android, Vision `VNRecognizeTextRequest`
   on iOS) reads ring digits; `estimateCentre`
   intersects the lines fit through the 6–9 digit rows. A phone's Vision drops many lone
   digits, so when the full frame gives no centre the iOS reader also reads 2x2 tiles, then
   2x2 tiles of the inverted frame (in parallel per stage). The simulator's Vision reads far
   more digits than a phone's: judge OCR changes with macOS Vision (`eval/ios-ocr/README.md`,
   `eval.ScanGeometryReplayTest` replays saved photos with recorded digits).
   **Black-disc fallback** (`BlackDisc.kt`): when the digits give no centre or no probe ring,
   the largest round, mostly dark blob's outline seeds centre and ring, and `refineGeometry`
   must accept it, then come back within 1 mm from four starts 3 mm around its result
   (`CentreMethod.BLACK_DISC`); otherwise no centre, as before. On 67 saved photos it took
   bare-Vision centres from 24 to 60 with none wrong.
3. **6/7 ring** — `fit67Ring` (`RingProbe.kt`): four 50 px probe disks start on the
   digit-predicted boundary along the two digit rows and step until their dark share
   matches a disk centred on the rim; an ellipse goes exactly through them. No
   fallback: an implausible ellipse (checks include a size check against the
   `fit67RingFromDigits` median-radius seed) means no ring, so no scores — the user
   rescans or places holes by hand. This `FittedEllipse` supplies scale + perspective.
   Then `refineGeometry` (`RingRefine.kt`) refits centre and ring together: 720 rays from
   the current map find the black's outer edge and the thin white lines inside it (12.5,
   25, 50, 75 mm), and a robust (soft-L1) Levenberg-Marquardt fit of the full homography,
   centre free, puts each point on its circle (four rounds, rays every 2° then 0.5° for the
   last; a sigma-1.5 px blur computed lazily for just the pixels the rays read, cached at
   16 bits). The centre is that map's; the 6/7 ring is then refitted to the black's edge alone
   (`refitRing`: three passes, each sampling the edge every 0.5° through the refined centre and
   the current ring and fitting a plain least-squares ellipse, `fitEllipse`; a pass with too few
   points or an implausible ellipse keeps the ring it had), since the homography spreads its
   error over the white lines too. It runs beside the hole model, after the probe ring is published (so the spinner
   starts at once); the holes are scored against the refined geometry, which is published again
   just before them. It falls back to the digit centre and probe ring when the photo does
   not back it (under 40 % of the possible points, under 70 % within 1 mm after the fit, a
   centre moved over 8 mm, or `plausibleGeometry` fails). `refineGeometry` itself refuses
   hand-placed geometry (`CentreMethod.MANUAL`); the one way in is `snapHandGeometry`: on Done
   in "Mark manually", the placement is fitted the same way off the main thread ("Analyzing…",
   under the scan guard, one publish) and kept only if stable (`stableRefinement`, the
   black disc's check below); otherwise the placement stands as placed. Finger-like placements
   on the 27 labels, 1-7 mm off, all snapped (4.2 → 0.20 mm), none worse. A snap says so in the
   results ("Fitted to the target's rings" + Undo, inline, not a snackbar, which would cover Save);
   Undo puts the placement back as placed and rescores, but only until the next edit, Save or
   rescan (edits after it were scored against the snapped ring), and the controller refuses it
   unless the results are still exactly the snapped ones.
   On the 27 hand labels (`/admin/ring-labels`) it took the mean centre error from 0.99 to
   0.20 mm and the mean worst 6/7-ring gap to 0.66 mm (0.82 without the edge refit);
   `:eval:test`'s `RingRefineLabelsTest` re-checks both against
   `D:/ml/ringexp/data` (skipped when absent).
4. **Score** — `scoreHits` un-projects each hole through `TargetPlane` (a full
   homography from the four probes, or from the ellipse + the centre's polar line
   for old series; the drawn rings use the same map), converts px→mm against
   the fixed target spec (black 6/7 edge = 100 mm, rings every 25 mm, inner-X ≤ 12.5 mm),
   and assigns a ring with edge gauging: the hole's radius is read from its box in
   target mm at the photo's local scale there (the map's Jacobian, so a tilted
   photo's foreshortened side doesn't shrink it), and a hand-placed hole's box is
   the inverse (`holeBoxSizePx`). Results pre-fill the editable pickers.

**Invariant:** the centre starts as the digit-row intersection and only the edge-and-lines
refinement may move it; it is never the ellipse centre (which a tilted photo shifts). The one
exception is the black-disc fallback above, whose ellipse centre is only a start: it is never
kept unless the refinement moves it onto the white lines and that result is stable. A hand
placement is a start in the same way: snapped onto the lines when that is stable, else kept. The README's "Approaches" section
records the earlier ring methods (their code was removed).

`:vision` owns twelve pure Kotlin production files and eight common test suites.
Run `:vision:jvmTest` for fast iteration, `:vision:testDebugUnitTest` for Android
coverage and `:vision:iosSimulatorArm64Test` on the Mac. The app exports its
vision dependency in the static framework so Swift-facing types remain available.
Platform edges stay in `composeApp` as `expect`/`actual`:
`HoleDetector`, `DigitDetector`, `PlatformImage` (= `android.graphics.Bitmap` on Android).

### Detection runtime notes (hard-won)

- `HoleDetector` uses the **default CPU execution provider, not XNNPACK** — XNNPACK's
  fp16 path crashed natively in `OrtSession.run` and was slower on-device.
- iOS runs the model through the ORT **C API** (`iosApp/iosApp/OrtRunner.c`, bridged to
  `OrtHoleModel`) with the **CPU arena and memory pattern off**: the Objective-C wrapper cannot
  switch them off, and with them an inference at 1536 px left the app at 1.3 GB and the next
  peaked at 2.5 GB (iOS kills the app). Lean, it peaks at about 1.3 GB and settles near 0.6 GB.
  `MemTest.swift` (DEBUG, `SIMCTL_CHILD_MARKERA_MEMTEST=1 xcrun simctl launch --console-pty …`,
  `=arena` for ORT's defaults) prints the footprint per inference, then after a close and a reopen.
  Kotlin passes the tensor as a pinned pointer (`HoleModel.run(input: CPointer<FloatVar>, …)`, no
  NSData copy). `OrtHoleModel` serialises open, run and close on one queue: `HoleDetector.close()`
  → `markera_ort_close` runs only after an in-flight inference returns, and a later run reopens.
- The native `OrtSession.run` **can't be aborted**. `uiState.phase` is bridged from a
  StateFlow via `collectAsState` and lags a frame, so detection is guarded by a
  synchronous `AtomicBoolean` (set on the main thread before launch) to prevent
  concurrent runs; the scan button is disabled while a pass is in flight.

### Navigation

`AppNavHost` (commonMain sealed-class back stack) hoists the single
`TargetScanController` + `FrameSource` above navigation. The controller, the recorder and
the back stack live in `AppViewModel`, so an activity recreation (dark mode, language, font
scale, resize) keeps them; the stack is also `rememberSaveable` (`ui/BackStack.kt`, JSON, an
Import entry and what is above it are cut) for process death. Each entry's own saved UI state
sits in a `SaveableStateHolder` keyed per entry (`backStackKey`), so History keeps its scroll
and filter while the Serie page is on top. No `android:configChanges`. The hidden webshooter.se
competition-marking flow was removed in 2026-11; its code is in git history before then.

### Series backend + auto-save (`server/`, `series/`)

`server/` is a **standalone Gradle project** (not in the root build, so it can
`docker build` without the Android SDK): Ktor + SQLite, exchanges a Google/Apple ID
token (`POST /auth/google|apple`) for an opaque session token, `POST/GET /series`.
`POST /auth/dev` exists only with `DEV_AUTH=true`.
It runs in Docker on the Mac mini (`ssh macmini`, Colima, `~/source/Markera/server`,
bound to 127.0.0.1:**8090** — 8080 there belongs to another site — and published as `https://markera.duckdns.org` by the Mac's host Caddy). `PLAN.md` holds the design
decisions and the still-open user actions.
**Quotas and limits** (in memory unless noted, constants in `server/.../Limits.kt`): `PUT /series/{id}` 300 a
user per hour (429 + Retry-After; the app PUTs on every tap and drag); a series keeps at most 250 removed holes
(a PUT adding more is 400, one adding none always saves; per request still 50 live + 200 removed, POST too);
audit rows per series keep every baseline plus the newest 50 edits. `POST /series` also stops at
`MAX_SERIES_PER_DAY_ALL` (default 2000) new series in 24 h for all users together, photo uploads at
`MAX_PHOTO_MB_PER_DAY_ALL` (default 5120) per UTC day (both 429; a series retry with a stored `clientId` still passes) and answer
507 while the images disk has under `MIN_FREE_DISK_MB` (default 2048) free; each cap logs one warning a day.
The Apple web callback only exchanges a `state` that `/auth/apple/start` issued in the last 10 min (single use,
400 otherwise), and start and callback each take 20 per client IP per 10 min. Suggestions: 5 per client IP per
24 h under the global 50. Client IP = the socket peer, or the right-most `X-Forwarded-For` entry when that peer
is loopback or private (Caddy through Docker's port mapping).

App side: `series/` (commonMain, JVM-unit-tested) has `Caliber`, `SeriesApi`,
`BackendSessionRepository` and `SeriesRecorder`. `TargetScanController.onSeriesDetected`
feeds every scored scan to the recorder (hoisted in `AppNavHost`, exposed via
`LocalSeriesRecorder`). A scan is only *pending* while its frozen frame is on screen;
`recorder.commit(topScores)` (the "Spara" button in free marking, or an import moving on)
merges the picker values into the pending request via `withPicks` — so a `HoleDto`'s
`ring`/`innerTen` are what the user confirmed and `detectedRing`/`detectedInnerTen` what the
detector said (null for a hand-placed or typed-in hole) — then
saves it: caliber `-` still opens the chooser; otherwise the recorder encodes the frame and
writes the request and JPEG to durable local storage before any HTTP. Signed-out saves return
`SavedOnPhone`; signed-in saves send the same persisted `clientId`. An encoding error fails the
save like a storage failure (a series without its photo would be hidden everywhere by `visibleSeries`):
`Failed` toast, `commit` false, the scan stays pending for Save again, and auto
import sends the image to review. A rescan `clear()`s only the pending scan; a
committed save survives the next scan. A save that fails locally leaves the scan retained
(`SeriesRecorder.retainedAfterFailure`), and the scan screen keeps the frozen frame and results so
Save can be pressed again; while Save waits for its local result, other edits and a second Save are
ignored. Feedback is one toast (`AppNavHost`).
**App build.** A new series also sends `appPlatform`/`appVersion` (the Suggestion box's `appPlatform`/`appVersion`); the server stores them on the POST only (a PUT never changes them, a non-token label is dropped, not refused), local edits keep the original's, and the admin user and series pages show them. The server's JSON rejects unknown keys, so a server that knows a new request field must be live before an app that sends it.
**False positives.** A `HoleDto` also stores the detector's box (`detectedW/H/Conf`, from `HitScore.boxW/boxH/conf`). A detection the user long-presses away on the scan screen goes into `MarkeraUiState.removedDetections` (emptied by a rescan/`clearResults`), is passed with `onSeriesDetected`, and `commit` appends it after `withPicks` as `HoleDto(deleted = true)` (the cache never holds it; the server keeps it, like the detail screen's deleted holes; the admin editor's removals do the same, and `replaceSeries` drops a stored deleted copy again when that detection is live in a later PUT, i.e. an Undo). `/admin/training-exports` (`server/.../TrainingExport.kt`) exports each series once: `POST /admin/training-exports` (X-Admin) makes a numbered batch of the series never exported before (all users' non-deleted series with a photo, except those rejected or skipped in `/admin/curate`; `?approved=1` takes only approved ones, and approving a skipped one clears its skip), freezing each as JSON in `exported_series`, and `GET /admin/training-exports/<batch>.zip` downloads that batch again exactly as it went out, whatever the user edited since; `POST /admin/training-exports/legacy` (body: ids) records series exported before tracking (nothing to download). A batch is the next training round's data, only the real holes, each at its last position: `images/<id>.jpg`, `labels/<id>.txt` (YOLO, confirmed holes, one class `hole`; a removed detection or one scored 0 by hand gets no box, so its spot is background) and `data.yaml`; a hole without a stored box gets a caliber-sized one. `?format=cvat` on the POST gives the same photos with a CVAT for images 1.1 `annotations.xml` instead (`hole` ellipses), for `D:\ml\holes\push_to_cvat.py` to push into the local CVAT; that repo's `build_dataset.py` merges it with the original set. The privacy page says saved photos and holes may be used to improve hole detection.
**Ring/centre ground truth.** `/admin/ring-labels` (curate's twin, `server/.../RingLabelsPage.kt`) offers a random live series with a photo and frame size in the editor's ring mode (`/admin/series/{id}?embed=1&ring=1`: ring and centre handles only, no holes, no autosave); Save POSTs the corrected `Geometry` to `ring_labels` (beside the series' first ring from its oldest audit baseline, kept on re-save), Skip goes to `ring_labels_skipped`, and neither ever writes `series`, `holes` or the audit. `GET /admin/ring-labels/export.zip` is always the whole set: `images/<id>.jpg`, `labels.json`, and a `README.md` describing the format.
The history screen (`ui/history/`) lists series with thumbnails.
`Screen.SeriesDetail` carries the walk order (`ids`, the filtered list it was opened from) and its
previous/next arrows step with `replace`, so Back still returns to the list.

**Local cache and durable local saves.** `SeriesRepository` is the single read source:
`series: StateFlow<List<SeriesDto>>` merges the SQLDelight server read cache (`series` + `sync`)
with `local_series`, newest first, also while signed out. Every screen, statistic and export reads `visibleSeries` instead: the same list without series lacking a complete photo (`hasCompletePhoto`: `hasImage` plus a frame size), filtered once per reload; `series` stays whole for the repository's own bookkeeping. Local DTOs use `id = -local_id` and
a transient `LocalMark` (`UNCLAIMED`, `QUEUED`, `REFUSED`). Their JPEGs and thumbnails use
`LocalImageStore` at durable `filesDir/local-series/`; synced images remain evictable at
`cacheDir/series/`. Negative IDs route image, edits, deletion, statistics and export locally,
except that edits and deletion of a local id the server has acknowledged go to its server id
(the row's `server_id`, or `acknowledgedIds`, kept in memory after the row is gone); the Serie
page follows that id too.
Deleted-hole provenance and the persisted clientId survive local edits.

Every save first commits a local request and an atomic JPEG file. `send` serializes with refresh
and edits (`netLock`; the store lock `dbLock` is released around each network call, so `keepLocal` never waits for an upload); acknowledgement atomically caches the server row and sets `server_id` before photo
upload. The photo-pending local row is hidden from the merge, but still supplies that positive
ID's image until upload succeeds. Success removes the local row/file. Offline, 5xx and 429 keep
queued rows for every refresh; other 4xx keep refused rows, retry once per repository/process
start and through Detail's Try again. Each row reports a refusal once. A 401 signs out without
deleting the owned local request/photo. `refresh()` sends only the current account's queue in
local-id order, then applies the server's `updatedAt` delta/tombstones to the server cache only.
One failing row never blocks the rest or the delta: a 5xx/4xx row stays and the next goes;
a 429 stops the queue; the first IOException stops it too, the delta is tried anyway (offline,
its failure is the refresh's result), and once that answers the rows after it are sent (an
IOException there skips its row, a second ends the pass). Only a 401 aborts before the delta; a row failure alone
leaves `refresh()` successful.
Schema v4 retains the old outbox until restart-safe adoption moves each request and BLOB photo
to the local store; a failed file write never deletes the outbox row.

Sign-out, account deletion and account switch clear only `series`, `sync` and the synced image
cache. Local work survives, except that Delete account (`clearDeletedAccount`) also drops that owner's
photo-pending rows and their JPEGs (the server copy went with the account); a delta tombstone or a 404 on
the photo upload drops such a row too. `BackendSessionRepository.generation` changes with every login
change and `wipe()` bumps the repository's own count: a 401 from a call that began before a sign-out does
not `expire()` (a refresh returns null), and a photo or thumbnail downloaded across a sign-out is not
cached. All sign-in providers go through the held-auth gate: the token is
not persisted or published while rows saved signed out or for another account need a decision.
The shared `LocalClaimController`/dialog offers Add, confirmed Delete, or Stay signed out;
dismiss means Stay. Add transfers every counted row in one transaction before publishing auth,
then refresh sends them. The gate counts and publishes under the store lock, and a save reads its owner
under that lock, so a sign-in either counts a concurrent save or owns it; Add and Delete act on exactly
the rows the dialog counted, and a row saved after the count keeps the login held for its own question. Partial failures stay in that account's queue. Own-account rows resume
silently. A row another account's server already acknowledged (only its photo pending) is never
offered: it waits for that account, so Add cannot copy it across accounts. Process death while the decision is open leaves no saved token and changes no rows.
Residual limit: a lost 201 under A followed by claiming the same request for B can create one
copy per account (the server deduplicates only within one user).

**Local data and system backups.** Uninstall/clear-data loses unsent work in the active app
storage. Android currently uses `android:allowBackup="true"` with default platform backup rules;
iOS uses Application Support for durable JPEGs and SQLDelight's application database directory,
without backup exclusion. OS backups/device migration may therefore include app data. Help and
privacy explicitly disclose that possibility and say not to rely on backups to recover unsent
series. This feature does not introduce or promise a cloud backup service. Privacy source prose
requires a separately authorized backend publish to become public; no API/deployment change is
needed by the clientId protocol.

The menu's Export (every screen; `SeriesExporter`/`LocalSeriesExporter` in `ui/AppMenu.kt`, the visible series, or on History just the filtered list through `LocalExportSelection`) exports one zip (`series.csv` + `holes.csv`,
semicolon/CRLF/BOM so Excel opens them, plus `images/<id>.jpg`): the CSV text is pure
`series/SeriesExport.kt`, the zip and `ACTION_SEND` are `series/SeriesExportAndroid.kt`,
written to `cacheDir/export` and shared via the `${applicationId}.fileprovider`
`FileProvider` (`res/xml/file_paths.xml`).
The caliber chip sits beside the total in the shared `TotalBadge`. Sign-in is
`signInWithProvider` (Credential Manager + `googleid`, needs
`markera.google.client.id` in `local.properties`), with a two-button chooser that also offers
**Sign in with Apple**: Apple has no Android SDK, so `AppleSignIn.kt` opens the browser at the
backend's `/auth/apple/start?state=`, which mediates the whole OAuth flow and parks the session for
`POST /auth/apple/claim` (`state` = hex sha256 of a secret that stays on the device, so catching the
`markera://auth/apple` deep link buys nothing; the claim also needs the one-time `nonce` that only that deep
link carries, so an attacker who mails someone a start link for their own `state` cannot redeem it). Needs the five `APPLE_*`/`PUBLIC_URL` vars on the
server; without them that route answers 503 and only Google works. Current apps ask (`return=https`) to come
back through the verified App Link `$PUBLIC_URL/auth/apple/done`, which Android checks against
`/.well-known/assetlinks.json`, built from the server's `ANDROID_CERT_SHA256` (Play app-signing, upload and
debug key fingerprints, all three set in production); blank answers 404 and the done page's buttons are the fallback. No account linking — Apple and
Google are separate users. Backend URL is
the Gradle property `markera.backend.url` (BuildConfig). iOS: Sign in with Apple in
`iosMain/series/SignIn.kt` with a dev-auth fallback when Info.plist `MarkeraDevAuth`
is set (Debug), backend URL from `MarkeraBackendUrl` (Debug `http://127.0.0.1:8091`,
Release production), the session token in the Keychain (`KeychainTokenVault`, generic password,
`AfterFirstUnlockThisDeviceOnly`, so not in backups; user id, provider and preferences stay in
NSUserDefaults; an older build's defaults token moves over on first read and is removed only after the
Keychain write succeeds; a `keychainInstalled` flag in defaults, wiped on uninstall, makes a fresh
install delete a leftover Keychain token), share via `UIActivityViewController`.

### Error reporting (`diag/`)

`ErrorLog` (commonMain) is the remote log: `breadcrumb(category, message)` leaves a trail,
`report(where, error, details)` sends a handled failure with that trail. Android wires it to
**Sentry** (`SentryErrorSink.kt`, started by hand in `MarkeraApplication`, which also catches
crashes/ANRs). iOS: `iosApp/iosApp/SentryReporter.swift` starts Sentry Cocoa (SPM) and implements
`NativeErrorReporter` (`iosMain/diag/IosErrorReporting.kt`, strings only), DSN from
`MARKERA_SENTRY_DSN` in `Local.xcconfig` (write `https:/$()/…`, since `//` starts a comment). `Throwable.userMessage()` reports every
toasted failure except IOExceptions (offline is not a bug), so new error paths that toast are
covered for free; sign-in leaves breadcrumbs per step. Every breadcrumb is also a Sentry log (Android `options.logs`, iOS `options.experimental.enableLogs`), sent whether or not an error follows. iOS sign-in errors carry the whole NSError chain in the exception message: Sentry scrubs the `kotlin_stack` extra. Never log tokens, names or e-mail.
DSN: `markera.sentry.dsn` in `local.properties` (empty = Sentry off). The Sentry Gradle plugin
is there only to upload the R8 mapping, and only when `sentry.properties` (gitignored:
`auth.token`, `defaults.org`, `defaults.project`) exists at the repo root. iOS dSYMs go up with
`sh scripts/sentry-dsyms.sh` after `mac-beta.sh` (it fetches the archive's dSYM zip from the Mac).

### UI

`MarkeraScreen` (commonMain) is the scan screen: top bar (with a debug-overlay
toggle) → square `Viewport` (live preview or frozen frame + `DetectionOverlay`) →
results area (total badge, editable `ScorePickerRow`, actions). `DetectionOverlay`'s
`showDebug` gates the raw detection boxes/digit boxes/row-lines; the clean view shows
only ring + centre + hole markers + score labels. Tapping a missed hole on the frozen
frame adds it: `TargetScanController.addManualHit` scores that point with the same
geometry (`ManualHit.kt` holds the pure viewport→image and box-sizing maths) and it is
drawn orange, `manual = true`, so it saves with no `detected*` values.
**Import images** (Home's menu → `ImportDialog` in `HomeScreen.kt`: Gallery / Files, an Auto
import switch, the caliber/tag chips) picks many images through `rememberImagePicker`
(`ImagePicker.kt`, expect/actual: Android `PickMultipleVisualMedia` / `OpenMultipleDocuments`,
`BitmapFactory` subsampled to a ~3000 px short side + `ExifInterface` rotation; iOS `PHPicker` /
`UIDocumentPickerViewController`, an ImageIO thumbnail ≤ 4096 px with the orientation baked in).
Each `PickedImage` is decoded only on its turn. `Screen.Import(ImportQueue)` is `MarkeraScreen`
with an `ImportFrameSource` (the picked image is the frame, so the normal crop/store/upload apply)
and its own view-model key; `ImportRunner` sets `SeriesRecorder.takenAt` (EXIF date taken via
`exifInstant`, else now) and scans. Manual: Save moves on only once `recorder.commit` reports the
series kept on the phone (`afterSave` in `ImportQueue.kt`); a failed local save stays on the image
with its frame and results, uncounted, so Save can be pressed again; Skip moves on (counted skipped). Auto: `importDecision` saves what
scored (counted saved only once `recorder.commit` reports its row/photo durably kept; a local storage failure sends the image to review, never waiting for the upload), holds the rest, and those are reviewed by hand after the pass; one summary toast, back to Home.
A caliber `-` is asked for before the first scan (a commit waiting on the dialog would be dropped by
the next scan's `clear()`).
Every screen but Home uses the one `AppTopBar` (`ui/AppTopBar.kt`): back button (left of the menu
button, whenever the screen has a back), menu button, then title; back is that button plus system back.
Top-bar actions go in the one `AppMenu` (FieldShootingTimer's speed dial; `ui/AppMenu.kt`,
drawn by `MenuOverlay` at the nav root), which always ends with Export, Suggestion and Settings (`ui/settings/`:
language + light/dark theme as `ui/Segmented` rows, and Detect holes, `AppSettings.detectHoles`, default on, set only here since a stray tap on the old scan-screen switch silently turned it off: while it is off the scan screen shows `DetectionOffNote` live and on that scan's results, applied in `MarkeraApp`; a language change re-keys
the tree; the Account section, `AccountActions` in `ui/AccountSection.kt`, holds sign-in, Sign out and
Delete account; About shows the version and opens `/privacy`). Home shows only a `SignInCard` when
signed out (counting local-only series) and a seven-day strip (`series/stats/WeekSummary.kt`), under it
at most one insight card (`ui/stats/HomeInsight.kt`): the strongest finding of the last 7 days, opening
Insights on its caliber and period (`Screen.StatisticsDay`); a dismissed card's key (type, caliber,
newest series' time) is stored locally (`BackendTokenStore.readDismissedInsights`), so a new series in
that caliber brings it back; Insights off hides it.
Suggestion (`ui/suggestion/`, `LocalOpenSuggestion`) is the suggestion box: title + description required,
e-mail optional → `SeriesApi.postSuggestion` → the server's `POST /suggestions` (open to signed-out users),
which stores it (`/admin/suggestions`) and mails it via `SMTP_*` to `SUGGESTIONS_TO` with Reply-To = the sender.
Every UI string lives in `composeResources`: English is the default `values/strings.xml`,
Swedish is `values-sv/` — add each new key to both (iOS: `CFBundleLocalizations` in
`project.yml` + `sv.lproj/InfoPlist.strings`). Caliber labels stay untranslated (stored values).
`topScores` are picker indices 0–10
plus 11 = inner-X, one per hole and at least five; a series has no hole cap (the detector keeps
every box over its confidence threshold), the score rows show five a row and wrap the rest. **Insights** (Statistics' fourth tab, `ui/stats/InsightsTab.kt`, hidden when Settings turns Insights off): `series/stats/Insights.kt` splits the filtered series per caliber ("-" left out), and each caliber with 15+ shots gets its findings worded by `adviceFor`, plus a close-up target (`InsightsTarget.kt`, Tavla's face and dots) with the 2-SD covariance ellipse, the centre-to-MPI arrow and, while picked, ringed fliers; tapping a finding highlights its mark. **Sight helper** (`series/stats/SightHelper.kt`, pure): a stable offset (`Finding.OffsetGroup.stable`, same offset on 3+ days) gets a correction in its advice card, up/down and left/right in mm (move the rear sight the way the impact should go), plus clicks when the caliber has a mm-per-click value (a local dialog; distance only labels it). "I adjusted the sights" stores a time per caliber: from then on that caliber's offset finding, its target arrow and the Home card use only later series (a viewed period ending before that day is not cut; Undo returns to the previous adjustment). The setups are one JSON value in `BackendTokenStore.readSightSetups` (DataStore / NSUserDefaults), never sent to the server. The Serie page's day link opens it as `Screen.StatisticsDay` on that local day and caliber (from the caliber's first series for a low or wide day, which is judged against the days before) without touching the filter Historik shares. Theme is a green-accented dark or light scheme (Settings; no dynamic color); photo overlays keep fixed colours in both.
Overlay text is drawn with `TextMeasurer` (Skia on iOS, so the two platforms render alike);
back navigation is navigationevent's common `NavigationBackHandler`; toasts are one `SnackbarHost` behind
`LocalToast`.
