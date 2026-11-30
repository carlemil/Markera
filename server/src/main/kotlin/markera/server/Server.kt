package markera.server

import com.auth0.jwt.exceptions.JWTVerificationException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant

data class Config(
    val port: Int,
    val dbPath: String,
    val googleClientId: String?,
    val appleBundleId: String?,
    val devAuth: Boolean,
    /** JPEG snapshots live here as `<seriesId>.jpg`; defaults next to the database so Docker's volume holds both. */
    val imagesDir: String = defaultImagesDir(dbPath),
    /** Password for the `/admin` pages (HTTP Basic, user `admin`); blank/null leaves them unregistered. */
    val adminPassword: String? = null,
    /** Shown on the public `/delete-account` and `/privacy` pages as the contact address; null hides it. */
    val contactEmail: String? = null,
    /** Sign in with Apple from a browser — how Android reaches it. Null leaves the browser routes answering 503. */
    val appleWeb: AppleWebConfig? = null,
    /** Mails each suggestion from the app's suggestion box; null stores them for `/admin/suggestions` only. */
    val smtp: SmtpConfig? = null,
    /** This server's public origin; only used to link the admin page from a suggestion mail. */
    val publicUrl: String? = null,
    /**
     * `ADMIN_LOCAL_NO_AUTH=true`, for a local test copy only: the server listens on 127.0.0.1 alone and the admin
     * pages skip the password for a caller on this machine, so a browser has no credentials to send. Never set
     * it in production (Docker's port mapping needs 0.0.0.0, so the server would not even be reachable there).
     * The server refuses to start with it beside `PUBLIC_URL` ([requireLocalNoAuthIsLocal]), and a request skips
     * the password only with a local `Host` and no `X-Forwarded-For`.
     */
    val adminLocalNoAuth: Boolean = false,
    /**
     * The file served at `/.well-known/apple-developer-domain-association.txt` (Apple fetches it to verify the
     * domain). It is not in git: it is whatever Apple issues for domain verification, if it asks for one. Defaults next to the database, so it
     * can be dropped into Docker's data volume; `APPLE_DOMAIN_ASSOCIATION_FILE` overrides it. Absent means 404.
     */
    val appleDomainAssociationFile: String = defaultAppleDomainAssociationFile(dbPath),
    /** New series per 24 h from all users together (`MAX_SERIES_PER_DAY_ALL`); [MAX_SERIES_PER_DAY] is per user. */
    val maxSeriesPerDayAll: Int = 2000,
    /** Photo bytes accepted per UTC day from all users together (`MAX_PHOTO_MB_PER_DAY_ALL`, in MB). */
    val maxPhotoBytesPerDayAll: Long = 5L * 1024 * 1024 * 1024,
    /** Photo uploads answer 507 while the images directory's disk has less free space than this (`MIN_FREE_DISK_MB`). */
    val minFreeDiskBytes: Long = 2L * 1024 * 1024 * 1024,
    /** `ANDROID_PACKAGE`: the app `/.well-known/assetlinks.json` vouches for, and the `/auth/apple/done` intent link opens. */
    val androidPackage: String = DEFAULT_ANDROID_PACKAGE,
    /**
     * `ANDROID_CERT_SHA256`: the signing-certificate fingerprints `/.well-known/assetlinks.json` lists (Play's
     * app-signing key, plus the upload/debug key). Empty answers that file with 404, so Android never verifies
     * the App Link and Apple sign-in falls back to the `/auth/apple/done` page.
     */
    val androidCertSha256: List<String> = emptyList(),
) {
    companion object {
        fun defaultImagesDir(dbPath: String) = File(File(dbPath).absoluteFile.parentFile, "images").path

        fun defaultAppleDomainAssociationFile(dbPath: String) =
            File(File(dbPath).absoluteFile.parentFile, "apple-developer-domain-association.txt").path

        /** All five or nothing: a half-configured Apple web flow would fail at Apple, not here. */
        private fun appleWebFromEnv(): AppleWebConfig? {
            fun env(name: String) = System.getenv(name)?.ifBlank { null }
            return AppleWebConfig(
                servicesId = env("APPLE_SERVICES_ID") ?: return null,
                teamId = env("APPLE_TEAM_ID") ?: return null,
                keyId = env("APPLE_KEY_ID") ?: return null,
                privateKey = env("APPLE_PRIVATE_KEY") ?: return null,
                publicUrl = env("PUBLIC_URL") ?: return null,
            )
        }

        fun fromEnv(): Config {
            val dbPath = System.getenv("DB_PATH")?.ifBlank { null } ?: "./data/markera.db"
            val contactEmail = System.getenv("CONTACT_EMAIL")?.ifBlank { null }
            return Config(
                port = System.getenv("PORT")?.toIntOrNull() ?: 8080,
                dbPath = dbPath,
                googleClientId = System.getenv("GOOGLE_CLIENT_ID")?.ifBlank { null },
                appleBundleId = System.getenv("APPLE_BUNDLE_ID")?.ifBlank { null },
                devAuth = System.getenv("DEV_AUTH") == "true",
                imagesDir = System.getenv("IMAGES_DIR")?.ifBlank { null } ?: defaultImagesDir(dbPath),
                adminPassword = System.getenv("ADMIN_PASSWORD")?.ifBlank { null },
                contactEmail = contactEmail,
                appleWeb = appleWebFromEnv(),
                smtp = SmtpConfig.fromEnv(contactEmail),
                publicUrl = System.getenv("PUBLIC_URL")?.ifBlank { null },
                adminLocalNoAuth = System.getenv("ADMIN_LOCAL_NO_AUTH") == "true",
                appleDomainAssociationFile = System.getenv("APPLE_DOMAIN_ASSOCIATION_FILE")?.ifBlank { null }
                    ?: defaultAppleDomainAssociationFile(dbPath),
                maxSeriesPerDayAll = System.getenv("MAX_SERIES_PER_DAY_ALL")?.toIntOrNull() ?: 2000,
                maxPhotoBytesPerDayAll = (System.getenv("MAX_PHOTO_MB_PER_DAY_ALL")?.toLongOrNull() ?: 5120L) * 1024 * 1024,
                minFreeDiskBytes = (System.getenv("MIN_FREE_DISK_MB")?.toLongOrNull() ?: 2048L) * 1024 * 1024,
                androidPackage = System.getenv("ANDROID_PACKAGE")?.ifBlank { null } ?: DEFAULT_ANDROID_PACKAGE,
                androidCertSha256 = parseCertFingerprints(System.getenv("ANDROID_CERT_SHA256")),
            )
        }
    }
}

const val DEFAULT_ANDROID_PACKAGE = "se.kjellstrand.markera"

// A ~3000² q90 target photo is ~2 MB; this is headroom for a bigger sensor.
const val MAX_IMAGE_BYTES = 10 * 1024 * 1024

// A series JSON is a few KB; 50 holes with every field is still far below this.
const val MAX_SERIES_BYTES = 1024 * 1024

// Sign-in bodies: an ID token is ~1-2 KB, a claim ~200 bytes. They are open to anyone, so kept tight.
const val MAX_AUTH_BYTES = 16 * 1024

/** More holes than any series has; a cap so one request cannot store an unbounded list. */
const val MAX_HOLES = 50

/** Removed detections one request may carry besides its live holes (a noisy scan can have many). */
const val MAX_DELETED_HOLES = 200

/**
 * The largest detector box side (source px) a request may store. The frame size only arrives later, with the
 * photo, so this is a generous fixed cap (no hole box comes near a whole frame; an iOS import is at most
 * 4096 px); the export then checks each box against the series' actual frame.
 */
const val MAX_DETECTED_BOX_PX = 4096.0

/**
 * Series one user may create per 24 h; each can carry a [MAX_IMAGE_BYTES] image, so this also caps the disk
 * one account can fill in a day (~3 GB). A busy range day is a few dozen.
 */
const val MAX_SERIES_PER_DAY = 300

/**
 * The shape of a caliber label. The app's `Caliber` enum owns the vocabulary; the server only keeps what it stores
 * short and plain, so a new caliber in the app needs no server release.
 */
private val CALIBER_SHAPE = Regex("[A-Za-z0-9 .,/-]{1,16}")

/**
 * One shot. [ring]/[innerTen] is what the user confirmed; [detectedRing]/[detectedInnerTen] what the
 * detector said (null when there was no detection). Kinds are derived, never stored: detected =
 * `detectedRing != null`, manual = placed by hand on the photo (`x != null`, no detection), typed =
 * a score keyed into an empty picker slot (`x == null`).
 */
@Serializable
data class Hole(
    // Defaults on every nullable: the app omits nulls instead of sending them.
    val x: Double? = null,
    val y: Double? = null,
    val ring: Int,
    val innerTen: Boolean,
    val distanceMm: Double? = null,
    val detectedRing: Int? = null,
    val detectedInnerTen: Boolean? = null,
    /** Where the detector put the hole; [x]/[y] differing from it means the user dragged the marker. */
    val detectedX: Double? = null,
    val detectedY: Double? = null,
    /** The detector's box size (source px) and confidence, so a false positive can be exported as a box. */
    val detectedW: Double? = null,
    val detectedH: Double? = null,
    val detectedConf: Double? = null,
    /** Removed by the user: stored for training, hidden from every read (the app never sees it again). */
    val deleted: Boolean = false,
)

/**
 * The target geometry the scan was scored against, in the same pixel frame as the hole positions.
 * `centre` is the digit-row intersection (the true centre); the ring is the fitted 6/7 black-edge
 * ellipse, whose semi-major axis is 100 mm on the target. Null for series saved before the app sent it.
 */
@Serializable
data class Geometry(
    val centreX: Double,
    val centreY: Double,
    val ringCx: Double,
    val ringCy: Double,
    val ringSemiMajor: Double,
    val ringSemiMinor: Double,
    val ringRotationRad: Double,
)

@Serializable
data class Series(
    val id: Long,
    val timestamp: String,
    val caliber: String,
    val holes: List<Hole>,
    val hasImage: Boolean = false,
    /** Size of the frame the holes were measured in, sent with the image; null for series uploaded before that. */
    val imageWidth: Int? = null,
    val imageHeight: Int? = null,
    val geometry: Geometry? = null,
    /** When the series last changed, in the format `GET /series?since=` takes back. */
    val updatedAt: String = "",
    /** A tombstone from the delta: the series is gone, and only [id] and [updatedAt] are filled in. */
    val deleted: Boolean = false,
    /** Free text the user filed the series under ("träning", "tävling", anything); null for untagged. */
    val tag: String? = null,
    /** "android" / "ios" and the versionName of the build that first saved it; null when that build was older. */
    val appPlatform: String? = null,
    val appVersion: String? = null,
)

@Serializable
data class SeriesRequest(
    val timestamp: String,
    val caliber: String,
    val holes: List<Hole>,
    val geometry: Geometry? = null,
    // Defaulted, like every nullable above: an app build from before tags omits the field entirely.
    val tag: String? = null,
    /** The app's id for this scan: a retried POST with the same one returns the first id instead of a copy. */
    val clientId: String? = null,
    /** The build that saved it (POST only; a PUT never changes what is stored). Older apps leave them out. */
    val appPlatform: String? = null,
    val appVersion: String? = null,
)

/** Which app build saved a series: "android" / "ios" and its versionName. */
data class AppBuild(val platform: String?, val version: String?)

/**
 * [SeriesRequest.appPlatform]/[SeriesRequest.appVersion] as stored: trimmed, and anything but a short plain token
 * dropped rather than refused, since a series is never worth losing over its version label.
 */
internal fun SeriesRequest.appBuild(): AppBuild? {
    fun clean(v: String?) = v?.trim()?.takeIf { SHORT_TOKEN.matches(it) }
    return AppBuild(clean(appPlatform), clean(appVersion)).takeIf { it.platform != null || it.version != null }
}

/** Longer than any label worth filing under, and short enough that the column stays readable. */
const val MAX_TAG_LENGTH = 32

/**
 * The stored form of [SeriesRequest.tag]: trimmed, and blank means untagged. "No tag" must have exactly one
 * representation (null) or every filter on the other side has to know about `""` as well.
 */
internal fun SeriesRequest.normalisedTag(): String? = tag?.trim()?.ifEmpty { null }

@Serializable
data class IdTokenRequest(val idToken: String)

@Serializable
data class DevAuthRequest(val subject: String)

/**
 * The app redeeming the login the Apple callback parked: [secret] is the pre-image of `state`, [nonce]
 * what the callback's deep link carried. An app too old to send one gets a 401, not a 400.
 */
@Serializable
data class AppleClaimRequest(val state: String, val secret: String, val nonce: String = "")

@Serializable
data class AuthResponse(val token: String, val userId: Long)

@Serializable
data class IdResponse(val id: Long)

@Serializable
data class ErrorResponse(val error: String)

fun main() {
    val config = Config.fromEnv()
    // The admin pages read and delete every user's photos: never behind .env.example's placeholder.
    check(config.adminPassword != "change-me") { "ADMIN_PASSWORD is still the .env.example placeholder" }
    if ((config.adminPassword?.length ?: 16) < 16) System.err.println("WARNING: ADMIN_PASSWORD is shorter than 16 characters")
    if (config.smtp == null) System.err.println("NOTE: SMTP_* not set - suggestions are stored but not mailed")
    val host = bindHost(config)
    requireLocalNoAuthIsLocal(config, host)
    if (config.adminLocalNoAuth) System.err.println("WARNING: ADMIN_LOCAL_NO_AUTH - admin pages open to this machine, listening on 127.0.0.1 only")
    val db = Db(config.dbPath)
    embeddedServer(Netty, port = config.port, host = host) { markeraModule(config, db) }.start(wait = true)
}

fun Application.markeraModule(
    config: Config,
    db: Db,
    /**
     * Apple's `code` -> who it stands for. Null uses the real flow (token exchange, then id_token
     * verification against Apple's JWKS); tests substitute it, since neither is reachable from one.
     */
    appleCodeIdentity: ((String) -> Identity)? = null,
    /** Where suggestions are mailed; tests substitute a recorder. Null stores them without mailing. */
    mailer: Mailer? = config.smtp?.let(::SmtpMailer),
    /** Counts wrong admin passwords; tests substitute one with their own clock. */
    adminThrottle: AdminLoginThrottle = AdminLoginThrottle(),
    /** Writes an uploaded photo's temp file ([Db.storePhoto]'s seam); tests substitute a slow one. */
    writeUpload: (java.nio.file.Path, ByteArray) -> Unit = { path, data -> java.nio.file.Files.write(path, data) },
) {
    install(SecurityHeaders)
    install(ContentNegotiation) { json() }
    install(StatusPages) {
        exception<BadRequestException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(e.message ?: "malformed request"))
        }
        exception<LimitExceededException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(e.message ?: "over a limit"))
        }
    }

    val images = File(config.imagesDir).also { it.mkdirs() }
    db.recoverPhotos(images)
    val google = config.googleClientId?.let { googleVerifier(it) }
    // Native iOS tokens carry `aud = <bundle id>`, the browser flow's `aud = <services id>`.
    val apple = listOfNotNull(config.appleBundleId, config.appleWeb?.servicesId)
        .takeIf { it.isNotEmpty() }
        ?.let { appleVerifier(it) }
    val appleWeb = config.appleWeb
    val identifyAppleCode = appleCodeIdentity
        ?: { code -> apple!!.identity(exchangeAppleCode(appleWeb!!, code)) }
    val pendingLogins = PendingLogins()
    // In memory and per module instance, like pendingLogins: one container, and tests get a fresh set each.
    val issuedStates = IssuedStates()
    val appleStartLimiter = RateLimiter(MAX_APPLE_WEB_PER_WINDOW, APPLE_WEB_WINDOW_MILLIS)
    val appleCallbackLimiter = RateLimiter(MAX_APPLE_WEB_PER_WINDOW, APPLE_WEB_WINDOW_MILLIS)
    val editLimiter = RateLimiter(MAX_SERIES_EDITS_PER_HOUR, 3600_000L)
    val suggestionLimiter = RateLimiter(MAX_SUGGESTIONS_PER_SENDER_PER_DAY, 24 * 3600_000L)
    val photoBytesToday = DailyBytes()
    val warnings = DailyWarnings(environment.log)

    suspend fun RoutingContext.photoCapReached() {
        warnings.warn("photos", "global daily photo cap (${config.maxPhotoBytesPerDayAll / (1024 * 1024)} MB) reached; photo uploads answer 429")
        call.response.header(HttpHeaders.RetryAfter, "3600")
        call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("the server takes no more photos today, try again later"))
    }

    routing {
        get("/health") {
            if (db.ping()) {
                call.respondText("""{"status":"ok"}""", ContentType.Application.Json)
            } else {
                call.respondText("""{"status":"db"}""", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
            }
        }

        // Public, unauthenticated: the account-deletion instructions Google Play requires a URL for.
        get("/delete-account") { call.respondText(deleteAccountPage(config.contactEmail), ContentType.Text.Html) }
        get("/privacy") { call.respondText(privacyPage(config.contactEmail), ContentType.Text.Html) }

        post("/auth/google") { providerAuth(db, "google", google) }
        post("/auth/apple") { providerAuth(db, "apple", apple) }

        // Sign in with Apple from a browser (Android). The app only ever sees `state`, the sha256 of a
        // secret it keeps: any app can register `markera://`, but only the starter can claim the session.
        // `return=https` (new apps) asks for the verified App Link return instead; see AppleReturnMode.
        get("/auth/apple/start") {
            val web = appleWeb ?: return@get appleWebUnavailable()
            val state = call.request.queryParameters["state"]
            if (state == null || !APPLE_STATE_SHAPE.matches(state)) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("state must be a hex sha256"))
                return@get
            }
            if (tooManyRequests(appleStartLimiter, clientIp(call), "too many sign-in attempts, try again later")) return@get
            issuedStates.issue(state)
            // Anything but `https` (absent in old apps) keeps the custom scheme.
            val mode = if (call.request.queryParameters[APPLE_RETURN_PARAM] == "https") AppleReturnMode.HTTPS
            else AppleReturnMode.CUSTOM_SCHEME
            call.respondRedirect(appleAuthorizeUrl(web, appleStateForApple(state, mode)))
        }

        // ponytail: GET only - Apple posts the callback only when scopes are requested, and we request none.
        get("/auth/apple/callback") {
            val web = appleWeb ?: return@get appleWebUnavailable()
            if (tooManyRequests(appleCallbackLimiter, clientIp(call), "too many sign-in attempts, try again later")) return@get
            val (state, mode) = parseAppleCallbackState(call.request.queryParameters["state"]) ?: run {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("state must be a hex sha256"))
                return@get
            }
            // The user backed out at Apple's page; the app turns this into a silent cancel.
            if (call.request.queryParameters["error"] != null) {
                call.respondRedirect(appleReturnUrl(web, mode, "state=$state&error=cancelled"))
                return@get
            }
            val code = call.request.queryParameters["code"]
            if (code == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("missing code"))
                return@get
            }
            // Only a state this server handed out in the last few minutes, once: checked before Apple is called.
            if (!issuedStates.consume(state)) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("unknown or expired sign-in, start again"))
                return@get
            }
            val identity = try {
                // Blocking HTTP to Apple: off the request thread.
                withContext(Dispatchers.IO) { identifyAppleCode(code) }
            } catch (e: Exception) {
                // The details (Apple's error codes, key problems) are for the log, not the browser.
                call.application.environment.log.warn("apple sign-in failed", e)
                call.respond(HttpStatusCode.Unauthorized, ErrorResponse("apple sign-in failed"))
                return@get
            }
            val userId = db.upsertUser("apple", identity.subject, identity.name)
            // The session itself is minted at claim time, so an unclaimed login leaves nothing behind.
            val nonce = pendingLogins.park(state, userId)
            call.respondRedirect(appleReturnUrl(web, mode, "state=$state&nonce=$nonce"))
        }

        // The https return, reached only when the verified App Link did not open the app: a page that hands
        // the same parameters to the app by hand. Echoes them into HTML, so each is checked against its shape.
        get(APPLE_DONE_PATH) {
            val params = call.request.queryParameters
            val state = params["state"]
            val nonce = params["nonce"]
            val error = params["error"]
            val query = when {
                state == null || !APPLE_STATE_SHAPE.matches(state) -> null
                error == null && nonce != null && APPLE_STATE_SHAPE.matches(nonce) -> "state=$state&nonce=$nonce"
                error == "cancelled" && nonce == null -> "state=$state&error=cancelled"
                else -> null
            }
            if (query == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("malformed sign-in return"))
                return@get
            }
            // The nonce is half a login: keep it out of caches.
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(appleDonePage(query, config.androidPackage), ContentType.Text.Html)
        }

        // Digital Asset Links: lets Android verify the APPLE_DONE_PATH App Link for the app's signing keys.
        get("/.well-known/assetlinks.json") {
            if (config.androidCertSha256.isEmpty()) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("ANDROID_CERT_SHA256 not configured"))
            } else {
                call.respondText(assetLinksJson(config.androidPackage, config.androidCertSha256), ContentType.Application.Json)
            }
        }

        post("/auth/apple/claim") {
            if (appleWeb == null) return@post appleWebUnavailable()
            val req = receiveCapped<AppleClaimRequest>(MAX_AUTH_BYTES) ?: return@post
            val userId = pendingLogins.claim(req.state, req.secret, req.nonce)
            if (userId == null) {
                call.respond(HttpStatusCode.Unauthorized, ErrorResponse("unknown or expired login"))
                return@post
            }
            call.respond(AuthResponse(db.createSession(userId), userId))
        }

        // Apple verifies the domain by fetching this. The blob is public, but it is not in git: it is read from
        // Config.appleDomainAssociationFile (beside the database unless APPLE_DOMAIN_ASSOCIATION_FILE says otherwise).
        get("/.well-known/apple-developer-domain-association.txt") {
            val blob = File(config.appleDomainAssociationFile)
            if (!blob.isFile) call.respond(HttpStatusCode.NotFound, ErrorResponse("no domain association file"))
            else call.respondBytes(blob.readBytes(), ContentType.Text.Plain)
        }
        if (config.devAuth) {
            post("/auth/dev") {
                val subject = receiveCapped<DevAuthRequest>(MAX_AUTH_BYTES)?.subject ?: return@post
                issueSession(db, "dev", Identity(subject, subject))
            }
        }

        // The app's suggestion box; open to signed-out users too (see postSuggestion).
        post("/suggestions") { postSuggestion(db, mailer, config.publicUrl, suggestionLimiter, warnings) }

        post("/series") {
            val userId = authenticate(db) ?: return@post
            val req = receiveSeries() ?: return@post
            if (invalid(req)) return@post
            if (db.overDailyQuota(userId, req.clientId)) {
                call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("at most $MAX_SERIES_PER_DAY series a day"))
                return@post
            }
            if (db.overGlobalDailyQuota(userId, req.clientId, config.maxSeriesPerDayAll)) {
                warnings.warn("series", "global daily series cap (${config.maxSeriesPerDayAll}) reached; new series answer 429")
                call.response.header(HttpHeaders.RetryAfter, "3600")
                call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("the server takes no more new series today, try again later"))
                return@post
            }
            val id = db.insertSeries(userId, req.timestamp, req.caliber, req.holes, req.geometry, req.normalisedTag(), req.clientId, req.appBuild())
            call.respond(HttpStatusCode.Created, IdResponse(id))
        }

        // Editing a saved series: same body as POST, replaces timestamp, caliber and every hole.
        put("/series/{id}") {
            val seriesId = ownedSeries(db) ?: return@put
            val userId = authenticate(db) ?: return@put
            if (tooManyRequests(editLimiter, userId.toString(), "at most $MAX_SERIES_EDITS_PER_HOUR edits an hour")) return@put
            val req = receiveSeries() ?: return@put
            if (invalid(req)) return@put
            db.replaceSeries(seriesId, req, AuditActor.app(userId))
            call.respond(HttpStatusCode.NoContent)
        }

        // `since` = the sync delta: everything changed at or after that `updatedAt`, tombstones included and
        // unpaged, so `limit`/`before` are ignored with it. Without it the live series, newest id first, paged
        // by `limit` (default 50, clamped 1..200) and `before` = the last id of the previous page.
        get("/series") {
            val userId = authenticate(db) ?: return@get
            val since = call.request.queryParameters["since"]
            val series = if (since != null) db.seriesSince(userId, since) else {
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
                db.listSeries(userId, limit, call.request.queryParameters["before"]?.toLongOrNull())
            }
            call.respond(series.map { if (it.deleted) it else it.copy(hasImage = imageFile(images, it.id).isFile) })
        }

        delete("/series/{id}") {
            val seriesId = ownedSeries(db) ?: return@delete
            // Soft: the holes and the image stay on the server until the account is deleted.
            db.deleteSeries(seriesId, AuditActor.app(authenticate(db) ?: return@delete))
            call.respond(HttpStatusCode.NoContent)
        }

        // Sign-out: the token stops working at once instead of idling out after 90 days.
        delete("/auth/session") {
            if (authenticate(db) == null) return@delete
            db.revokeSession(bearerToken()!!)
            call.respond(HttpStatusCode.NoContent)
        }

        delete("/account") {
            val userId = authenticate(db) ?: return@delete
            val ids = db.deleteAccount(userId)
            // The rows are gone: a client hanging up now must not skip the files.
            withContext(Dispatchers.IO + NonCancellable) { db.erasePhotos(images, ids) }
            call.respond(HttpStatusCode.NoContent)
        }

        post("/series/{id}/image") {
            val seriesId = ownedSeries(db) ?: return@post
            if (call.request.contentType().withoutParameters() != ContentType.Image.JPEG) {
                call.respond(HttpStatusCode.UnsupportedMediaType, ErrorResponse("expected image/jpeg"))
                return@post
            }
            val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (declared != null && declared > MAX_IMAGE_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("image must be at most $MAX_IMAGE_BYTES bytes"))
                return@post
            }
            // 507 is a 5xx, so the app keeps the photo queued and sends it again later.
            if (images.usableSpace < config.minFreeDiskBytes) {
                warnings.warn("disk", "free disk below ${config.minFreeDiskBytes / (1024 * 1024)} MB on ${images.path}; photo uploads answer 507")
                call.respond(HttpStatusCode.InsufficientStorage, ErrorResponse("the server is low on storage, try again later"))
                return@post
            }
            if (photoBytesToday.used() + (declared ?: 0) > config.maxPhotoBytesPerDayAll) return@post photoCapReached()
            val bytes = call.receiveChannel().readRemaining(MAX_IMAGE_BYTES + 1L).readByteArray()
            if (bytes.size > MAX_IMAGE_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("image must be at most $MAX_IMAGE_BYTES bytes"))
                return@post
            }
            if (bytes.size < 2 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("not a JPEG"))
                return@post
            }
            if (!photoBytesToday.tryAdd(bytes.size.toLong(), config.maxPhotoBytesPerDayAll)) return@post photoCapReached()
            // ?width=&height= is the size of the frame the hole coordinates were measured in, so the admin
            // page can place markers on the (downscaled but same-aspect) JPEG. Nonsense values are ignored.
            val width = call.request.queryParameters["width"]?.toIntOrNull()?.takeIf { it > 0 }
            val height = call.request.queryParameters["height"]?.toIntOrNull()?.takeIf { it > 0 }
            val actor = AuditActor.app(authenticate(db) ?: return@post)
            // File I/O (up to 10 MB, a backup copy, hashing): off the request thread and outside the DB lock.
            withContext(Dispatchers.IO) { db.storePhoto(images, seriesId, bytes, width, height, actor, writeUpload) }
            call.respond(HttpStatusCode.NoContent)
        }

        get("/series/{id}/image") {
            val seriesId = ownedSeries(db) ?: return@get
            val file = imageFile(images, seriesId)
            if (!file.isFile) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("no image"))
                return@get
            }
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondFile(file)
        }

        config.adminPassword?.takeIf { it.isNotBlank() }?.let { adminRoutes(db, images, it, config.adminLocalNoAuth, adminThrottle) }
    }
}

internal fun imageFile(imagesDir: File, seriesId: Long) = File(imagesDir, "$seriesId.jpg")

/** Responds 400 (and returns true) for a series body that cannot be stored. */
internal suspend fun RoutingContext.invalid(req: SeriesRequest): Boolean {
    val error = when {
        !CALIBER_SHAPE.matches(req.caliber) -> "caliber must be 1-16 characters of letters, digits, space and . , / -"
        // Deleted holes are removed detections kept for training: they neither make a series nor count to its cap.
        req.holes.none { !it.deleted } -> "holes must not be empty"
        req.holes.count { !it.deleted } > MAX_HOLES -> "at most $MAX_HOLES holes"
        req.holes.count { it.deleted } > MAX_DELETED_HOLES -> "at most $MAX_DELETED_HOLES removed holes"
        req.holes.any { it.ring !in 0..10 } -> "ring must be 0..10"
        req.holes.any { it.innerTen && it.ring != 10 } -> "innerTen needs ring 10"
        req.holes.any { h -> h.detectedRing?.let { it !in 0..10 } == true || (h.detectedInnerTen == true && h.detectedRing != 10) } ->
            "detected score out of range"
        // Negative x/y are fine (a hole off the frame's edge), NaN and infinities are not.
        req.holes.any { h ->
            listOfNotNull(h.x, h.y, h.distanceMm, h.detectedX, h.detectedY, h.detectedW, h.detectedH, h.detectedConf).any { !it.isFinite() } || (h.distanceMm ?: 0.0) < 0
        } -> "hole coordinates must be finite"
        runCatching { Instant.parse(req.timestamp) }.isFailure -> "timestamp must be an ISO-8601 instant"
        req.geometry?.let { it.ringSemiMajor <= 0 || it.ringSemiMinor <= 0 } == true ->
            "ring semi-axes must be positive"
        // Free text, deliberately no vocabulary: only the length is the server's business.
        (req.normalisedTag()?.length ?: 0) > MAX_TAG_LENGTH -> "tag must be at most $MAX_TAG_LENGTH characters"
        (req.clientId?.length ?: 0) > 64 -> "clientId must be at most 64 characters"
        else -> return false
    }
    call.respond(HttpStatusCode.BadRequest, ErrorResponse(error))
    return true
}

internal suspend fun RoutingContext.receiveSeries(): SeriesRequest? =
    receiveCapped<SeriesRequest>(MAX_SERIES_BYTES)?.withPlausibleDetectorBoxes()

/**
 * Drops detector box fields that cannot describe a box: a side not in (0, [MAX_DETECTED_BOX_PX]] nulls both
 * sides (half a box would mix the detector's size with the export's caliber fallback), a confidence outside
 * 0..1 nulls just the confidence. Nulled rather than refused: the box only feeds the training export, so a bad
 * one must not cost the user an otherwise good series, and an app build that sends one keeps saving. A null box
 * is exactly what an old app build sends, so every reader already handles it. Non-finite values are left for
 * [invalid] to refuse, as before.
 */
internal fun SeriesRequest.withPlausibleDetectorBoxes(): SeriesRequest =
    copy(holes = holes.map { it.withPlausibleDetectorBox() })

private fun Double.implausibleSide() = isFinite() && (this <= 0.0 || this > MAX_DETECTED_BOX_PX)

internal fun Hole.withPlausibleDetectorBox(): Hole {
    val badBox = detectedW?.implausibleSide() == true || detectedH?.implausibleSide() == true
    val badConf = detectedConf?.let { it.isFinite() && it !in 0.0..1.0 } == true
    if (!badBox && !badConf) return this
    return copy(
        detectedW = if (badBox) null else detectedW,
        detectedH = if (badBox) null else detectedH,
        detectedConf = if (badConf) null else detectedConf,
    )
}

/**
 * A JSON body capped at [max] bytes by its declared length (411 without one, 413 over it; null then).
 * Netty never reads past `Content-Length`, so a false one cannot sneak a bigger body through.
 */
internal suspend inline fun <reified T : Any> RoutingContext.receiveCapped(max: Int): T? {
    val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    when {
        declared == null -> call.respond(HttpStatusCode.LengthRequired, ErrorResponse("Content-Length required"))
        declared > max -> call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("body must be at most $max bytes"))
        else -> return call.receive<T>()
    }
    return null
}

/** Resolves `{id}` for the authenticated caller, responding 401/404 (and returning null) when it is not theirs. */
private suspend fun RoutingContext.ownedSeries(db: Db): Long? {
    val userId = authenticate(db) ?: return null
    val seriesId = call.parameters["id"]?.toLongOrNull()
    if (seriesId == null || db.seriesOwner(seriesId) != userId) {
        call.respond(HttpStatusCode.NotFound, ErrorResponse("unknown series"))
        return null
    }
    return seriesId
}

/** Resolves the Bearer session token, responding 401 (and returning null) when it is missing or unknown. */
private suspend fun RoutingContext.authenticate(db: Db): Long? {
    val userId = bearerToken()?.let { db.userForToken(it) }
    if (userId == null) call.respond(HttpStatusCode.Unauthorized, ErrorResponse("invalid session token"))
    return userId
}

private fun RoutingContext.bearerToken(): String? =
    call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotEmpty() }

/** Counts one request against [key]; over the limit it responds 429 with `Retry-After` and returns true. */
internal suspend fun RoutingContext.tooManyRequests(limiter: RateLimiter, key: String, message: String): Boolean {
    val retryAfter = limiter.acquire(key) ?: return false
    call.response.header(HttpHeaders.RetryAfter, retryAfter.toString())
    call.respond(HttpStatusCode.TooManyRequests, ErrorResponse(message))
    return true
}

private suspend fun RoutingContext.appleWebUnavailable() =
    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("apple web sign-in is not configured"))

private suspend fun RoutingContext.providerAuth(db: Db, provider: String, verifier: TokenVerifier?) {
    if (verifier == null) {
        call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("$provider sign-in is not configured"))
        return
    }
    val idToken = receiveCapped<IdTokenRequest>(MAX_AUTH_BYTES)?.idToken ?: return
    val identity = try {
        // The first use of a key may read the provider's key set over the network.
        withContext(Dispatchers.IO) { verifier.identity(idToken) }
    } catch (e: JWTVerificationException) {
        call.respond(HttpStatusCode.Unauthorized, ErrorResponse(e.message ?: "invalid id token"))
        return
    }
    issueSession(db, provider, identity)
}

private suspend fun RoutingContext.issueSession(db: Db, provider: String, identity: Identity) {
    val userId = db.upsertUser(provider, identity.subject, identity.name)
    call.respond(AuthResponse(db.createSession(userId), userId))
}
