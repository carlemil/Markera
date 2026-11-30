package markera.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/**
 * Admin pages behind HTTP Basic (user `admin`, [password]). Registered only when
 * `ADMIN_PASSWORD` is set. [localNoAuth] opens them to loopback callers (see [unauthorized]); [throttle] counts
 * wrong passwords.
 */
fun Route.adminRoutes(
    db: Db,
    images: File,
    password: String,
    localNoAuth: Boolean = false,
    throttle: AdminLoginThrottle = AdminLoginThrottle(),
) {
    get("/admin") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val allUsers = db.listUsers()
        val perProvider = allUsers.groupingBy { it.provider }.eachCount().toSortedMap()
            .entries.joinToString(", ") { "${esc(it.key)} ${it.value}" }
        val noun = if (allUsers.size == 1) "user" else "users"
        val (seriesTotal, holesTotal) = db.liveTotals()
        val holeNoun = if (holesTotal == 1) "hole" else "holes"
        val counts = """<p id="user-counts">${allUsers.size} $noun, $seriesTotal series, $holesTotal $holeNoun""" +
            (if (perProvider.isEmpty()) "" else ", by sign-in provider: $perProvider") + "</p>"
        val rows = allUsers.joinToString("") { u ->
            val link = """<a href="/admin/users/${u.id}">"""
            row(
                "$link${u.id}</a>",
                esc(u.provider),
                "$link${esc(u.subject)}</a>",
                esc(u.name.orEmpty()),
                u.seriesCount,
                u.lastUsedAt?.let { time(it) },
                href = "/admin/users/${u.id}",
            )
        }
        val suggestions = db.listSuggestions().size
        respondHtml(
            page(
                "Users",
                counts + """<div><a href="/admin/suggestions">suggestions ($suggestions)</a></div>""" +
                    """<div><a href="/admin/training-exports">training exports</a></div>""" +
                    """<div><a href="/admin/curate">approve series for training</a></div>""" +
                    """<div><a href="/admin/ring-labels">label rings and centres</a></div>""" +
                    """<div><a href="/admin/review">review changed series</a></div>""" +
                    """<div><label><input type="checkbox" id="hide-empty"> hide users with 0 series</label></div>""" +
                    usersTable(listOf("id", "provider", "subject", "name", "series", "last used"), rows) +
                    "<script>$USERS_JS</script>",
            )
        )
    }

    get("/admin/review") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val deleted = call.request.queryParameters["deleted"] == "1"
        val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val matches = db.reviewPage(deleted, offset)
        val rows = matches.take(50).joinToString("") { (s, user, events) ->
            val owner = user.id
            val signals = s.holes.flatMap(::holeSignals).distinct()
            val tracked = events.flatMap { it.reasons }.distinct().joinToString(", ")
            val actors = events.map { "${it.actor.type} ${it.actor.id}" }.distinct().joinToString(", ")
            row("""<a href="/admin/series/${s.id}">${s.id}</a>""",
                """<a href="/admin/users/$owner">${esc(user.name ?: "user")} (#$owner)</a>""",
                time(s.timestamp), esc(s.caliber), s.holes.filterNot { it.deleted }.sumOf { it.ring },
                (if (events.isEmpty()) "" else "Tracked: ${esc(tracked)} (${esc(actors)})<br>") +
                    (if (signals.isEmpty()) "" else "Inferred hole signals (unknown provenance): ${esc(signals.joinToString(", "))}"),
                events.firstOrNull()?.at?.let(::time) ?: "unknown", if (s.deleted) "deleted" else "live",
                href = "/admin/series/${s.id}", gone = s.deleted)
        }
        val query = "deleted=${if (deleted) 1 else 0}"
        val paging = pagingButtons(
            "?${query}&amp;offset=${(offset - 50).coerceAtLeast(0)}".takeIf { offset > 0 }, "previous",
            "?${query}&amp;offset=${offset.toLong() + 50}".takeIf { matches.size > 50 }, "next",
        )
        respondHtml(page("Review changed series", """<div><a href="/admin">&larr; users</a></div>""" +
            """<div><a href="/admin/training-exports">training exports</a></div>""" +
            """<div><a href="?deleted=${if (deleted) 0 else 1}">${if (deleted) "Live only" else "Include deleted series"}</a></div>""" +
            "<p>Tracking starts with this server version. Initial saves and first photo attachments are baselines, not edits. " +
            "Existing hole signals are inferred; historical metadata/photo edits and their authors cannot be reconstructed. " +
            "The shared admin login identifies a role, not an individual. A later reversal keeps its earlier tracked history.</p>" +
            (if (matches.isEmpty()) "<p>No matching series.</p>" else paging + table(
                listOf("series", "owner", "timestamp", "caliber", "total", "evidence / reasons", "latest tracked change", "status"), rows))))
    }

    // The suggestion box, newest first: the record of every suggestion, including any whose mail never went out.
    get("/admin/suggestions") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val rows = db.listSuggestions().joinToString("") { s ->
            row(
                s.id,
                time(s.createdAt),
                """<strong>${esc(s.title)}</strong><div class="text">${esc(s.description)}</div>""",
                s.email?.let { """<a href="mailto:${esc(it)}">${esc(it)}</a>""" },
                s.userId?.let { """<a href="/admin/users/$it">${esc(s.userName ?: "user $it")}</a>""" },
                esc(listOfNotNull(s.platform, s.appVersion).joinToString(" ")),
                s.mailedAt?.let { time(it) } ?: "<em>not mailed</em>",
            )
        }
        respondHtml(
            page(
                "Suggestions",
                """<div><a href="/admin">&larr; users</a></div>""" +
                    table(listOf("id", "received", "suggestion", "e-mail", "user", "app", "mailed"), rows),
            )
        )
    }

    get("/admin/users/{id}") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val user = db.getUser(pathId()) ?: return@get notFound("Unknown user")
        // Soft-deleted series ride along greyed, so they can be opened and restored.
        val series = db.listSeries(user.id, includeDeleted = true, deletedHoles = true)
        val rows = series.joinToString("") { s ->
            val live = s.holes.filterNot { it.deleted }
            row(
                """<a href="/admin/series/${s.id}">${s.id}</a>""",
                time(s.timestamp),
                esc(s.caliber),
                live.size,
                live.sumOf { it.ring },
                // Every hole that is training signal: deleted, placed or typed by hand, rescored, or moved.
                s.holes.count { kind(it).isNotEmpty() },
                if (imageFile(images, s.id).isFile) "&#10003;" else "",
                if (s.deleted) time(s.updatedAt) else "",
                esc(s.tag.orEmpty()),
                esc(appLabel(s)),
                href = "/admin/series/${s.id}",
                gone = s.deleted,
            )
        }
        val label = user.name ?: "${user.provider} / ${user.subject}"
        // The count is every row of the table, soft-deleted ones included: the delete takes those too.
        val confirm = "Delete user $label and their ${series.size} series, with every hole and photo? " +
            "This cannot be undone."
        respondHtml(
            page(
                label,
                """<div><a href="/admin">&larr; users</a></div>""" +
                    table(listOf("id", "timestamp", "caliber", "holes", "total", "edited", "image", "deleted", "tag", "app"), rows) +
                    """<p><button id="delete-user">Delete user</button> <span id="msg"></span></p>""" +
                    """<script>const MSG = ${jsString(confirm)};$DELETE_USER_JS</script>""",
            )
        )
    }

    // The editor: server-rendered rows and markers, then one inline script mutates them and PUTs the lot back.
    get("/admin/series/{id}") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val seriesId = pathId()
        // Inside /admin/ring-labels' frame: the ring and centre only, saved by that page into ring_labels.
        if (call.request.queryParameters["ring"] == "1") return@get respondHtml(ringEditor(db, images, seriesId) ?: return@get notFound(
            "Unknown series, or no photo with a frame size"))
        // Inside /admin/curate's frame: just the editor, no navigation or audit trail around it.
        val embed = call.request.queryParameters["embed"] == "1"
        // ?training=1 (curate): the admin's training copy, edited apart from the user's series, which stays untouched.
        val training = call.request.queryParameters["training"] == "1"
        val hasCopy = db.trainingCopy(seriesId) != null
        // Deleted holes ride along greyed out: they are training data, not part of the series' score.
        // A soft-deleted series opens too, but read-only: no editor script, just Restore.
        val series = (if (training) db.trainingSeries(seriesId) else db.getSeries(seriesId, includeDeleted = true))
            ?: return@get notFound("Unknown series")
        val userId = db.seriesOwner(seriesId, includeDeleted = true)
        val holes = series.holes.mapIndexed { i, h ->
            holeRow(i, h, readOnly = h.deleted || series.deleted, revert = training && !series.deleted)
        }.joinToString("")
        val hasImage = imageFile(images, seriesId).isFile
        val photo = if (!hasImage) "" else {
            """<div class="zoom"><div class="shot"${holeSizeAttrs(series)}><img src="/admin/series/$seriesId/image">""" +
                """${geometrySvg(series)}${markers(series)}</div></div>"""
        }
        // Without the frame size there is nowhere to put a marker, so holes can only be added position-less.
        // With a placeable photo, clicking it is the only way to add a hole — a position-less
        // "Add hole" row next to a placed one just left an empty typed row behind.
        val placeable = hasImage && series.imageWidth != null && series.imageHeight != null
        val add = if (placeable) "" else """<button id="add">Add hole</button> """
        val note = if (placeable || series.deleted) "" else {
            """<p class="note">No photo with a stored frame size, so markers cannot be placed &mdash; """ +
                """"Add hole" adds one without a position.</p>"""
        }
        val caliber = if (series.deleted) esc(series.caliber) else caliberInput(series.caliber)
        val tag = if (series.deleted) esc(series.tag ?: "no tag") else tagInput(series.tag, db.tagsOf(userId!!))
        val actions = when {
            series.deleted -> """<button id="restore">Restore</button>"""
            // No Delete here: that would remove the user's series. Reject keeps it out of training instead.
            training -> """$add<button id="undo" disabled>Undo delete</button>""" +
                (if (hasCopy) """ <button id="reset">Back to the user's version</button>""" else "")
            else -> """$add<button id="undo" disabled>Undo delete</button> <button id="delete" data-user="$userId">Delete</button>"""
        }
        val trainingNote = when {
            training -> """<p class="note">Training copy${if (hasCopy) " (edited)" else ""}: edits here are stored for """ +
                "training only, the user's series stays as the user left it.</p>"
            hasCopy -> """<p class="note">This series has an edited training copy (<a href="/admin/curate?id=$seriesId">review</a>); """ +
                "edits here change the user's series, not that copy.</p>"
            else -> ""
        }
        val putUrl = if (training) "/admin/series/$seriesId/training" else "/admin/series/$seriesId"
        val script = if (series.deleted) "<script>$RESTORE_JS</script>" else {
            """<template id="row">${holeRow(-1, Hole(ring = 0, innerTen = false))}</template>""" +
                """<script type="application/json" id="series" data-put="$putUrl">${blob(series.copy(hasImage = hasImage))}""" +
                "</script>" +
                "<script>$EDITOR_JS</script>"
        }
        // Step through the owner's series in time: previous is the next older one, next the next newer one.
        val (newer, older) = db.adjacentSeries(userId!!, seriesId)
        val paging = pagingButtons(
            older?.let { "/admin/series/$it" }, "previous" + older?.let { " (#$it)" }.orEmpty(),
            newer?.let { "/admin/series/$it" }, "next" + newer?.let { " (#$it)" }.orEmpty(),
        )
        val curation = db.curationOf(seriesId)
        val verdict = if (embed) "" else "<div>Training: " +
            (curation?.let { "${it.status.wire} ${time(it.at)}" } ?: "not reviewed") +
            """ &middot; <a href="/admin/curate?id=$seriesId">review</a></div>"""
        val heading = (if (series.deleted) """<p class="gone">Deleted ${time(series.updatedAt)}</p>""" else "") + trainingNote
        respondHtml(
            page(
                "Series ${series.id}",
                (if (embed) "" else """<div><a href="/admin/users/$userId">&larr; user $userId</a></div>""") + verdict +
                    (if (embed) "" else heading) +
                    // Embedded (curate), two panels from the top: the title, notes and details on the left, the photo
                    // on the right, fitted to the window's height (the page's own h1 gives way to one in the left panel).
                    // On its own page (.split) the photo is a fixed panel on the right from
                    // the top of the window, and everything else scrolls on the left; a narrow window stacks them.
                    (if (embed) "<style>body>h1{display:none}$CURATE_LINE_CSS</style>" else "") +
                    """<div class="${if (embed) "cols embed" else "split"}"><div class="left">""" +
                    (if (embed) "<h1>Series ${series.id}</h1>$heading" else "") +
                    "<div>${time(series.timestamp)} &middot; saved with ${esc(appLabel(series).ifEmpty { "an older app" })}</div><div>$caliber &middot; $tag &middot; " +
                    """total <span id="total">${series.holes.filterNot { it.deleted }.sumOf { it.ring }}</span></div>""" +
                    (if (embed) "" else paging) +
                    // Curate's left panel is narrow: short headers there.
                    table(
                        if (embed) listOf("hole", "x", "y", "det", "manual", "dist", "kind", "")
                        else listOf("hole", "x", "y", "detected", "manual", "distanceMm", "kind", ""),
                        holes,
                    ) +
                    """<p>$actions<span id="msg"></span></p>""" +
                    // Curate moves its approved/rejected list in here, under Undo delete.
                    (if (embed) """<style>$CURATE_LIST_CSS</style><div id="curate-slot"></div>""" else "") +
                    (if (embed) "</div><div>$photo" else "") +
                    note + (if (placeable && !series.deleted) RING_NOTE else "") +
                    (if (embed) "</div></div>" else """</div><div class="right">$photo</div>""") +
                    (if (hasImage) "<script>$ZOOM_JS</script>" else "") +
                    script + (if (embed) "" else """<div class="left">${auditSummary(db.auditEvents(seriesId))}</div></div>"""),
            )
        )
    }

    // Edit any user's series: the same replace as `PUT /series/{id}`.
    put("/admin/series/{id}") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@put
        val seriesId = pathId()
        if (db.seriesOwner(seriesId) == null) return@put notFound("Unknown series")
        val req = receiveSeries() ?: return@put
        if (invalid(req)) return@put
        db.replaceSeries(seriesId, req, AuditActor.Admin)
        call.respond(HttpStatusCode.NoContent)
    }

    // The curate editor's save: the same body as the PUT above, stored as the training copy only.
    put("/admin/series/{id}/training") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@put
        val seriesId = pathId()
        if (db.seriesOwner(seriesId, includeDeleted = true) == null) return@put notFound("Unknown series")
        val req = receiveSeries() ?: return@put
        if (invalid(req)) return@put
        db.setTrainingCopy(seriesId, req)
        call.respond(HttpStatusCode.NoContent)
    }

    // Drops the training copy, so training uses the user's version again.
    delete("/admin/series/{id}/training") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@delete
        val seriesId = pathId()
        if (db.seriesOwner(seriesId, includeDeleted = true) == null) return@delete notFound("Unknown series")
        db.clearTrainingCopy(seriesId)
        call.respond(HttpStatusCode.NoContent)
    }

    // Same removal as `DELETE /series/{id}`, for any user's series.
    delete("/admin/series/{id}") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@delete
        val seriesId = pathId()
        if (db.seriesOwner(seriesId) == null) return@delete notFound("Unknown series")
        db.deleteSeries(seriesId, AuditActor.Admin)
        call.respond(HttpStatusCode.NoContent)
    }

    // Undoes a soft delete (the app's or the admin page's); the holes and image were kept, so they come back too.
    post("/admin/series/{id}/restore") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@post
        val seriesId = pathId()
        if (db.seriesOwner(seriesId, includeDeleted = true) == null) return@post notFound("Unknown series")
        db.restoreSeries(seriesId, AuditActor.Admin)
        call.respond(HttpStatusCode.NoContent)
    }

    // The hard delete, the one the series delete above is not: the same path as `DELETE /account`, so the
    // user, their sessions, every series (soft-deleted ones included), the holes and the JPEGs all go for good.
    delete("/admin/users/{id}") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@delete
        val userId = pathId()
        if (db.getUser(userId) == null) return@delete notFound("Unknown user")
        val ids = db.deleteAccount(userId)
        withContext(Dispatchers.IO + NonCancellable) { db.erasePhotos(images, ids) }
        call.respond(HttpStatusCode.NoContent)
    }

    // Training exports (see TrainingExport.kt). A series goes out once: each export takes only series no earlier one
    // took, freezes them as they are, and is a numbered batch that can be downloaded again exactly as it went out.
    // Making a batch is a guarded POST; downloading one is a plain GET that changes nothing.
    get("/admin/training-exports") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val taken = db.exportedSeriesIds()
        fun fresh(approved: Boolean) = exportCandidates(db, images, approved, taken).size
        val rows = db.exportBatches().joinToString("") { b ->
            val link = if (b.format == ExportFormat.LEGACY) "exported before tracking, nothing to download"
                else """<a href="/admin/training-exports/${b.id}.zip">download</a>"""
            row(b.id, esc(b.at), b.format.wire, when { b.format == ExportFormat.LEGACY -> "–"; b.approved -> "approved"; else -> "all but rejected" }, b.count, link)
        }
        respondHtml(page("Training exports",
            """<div><a href="/admin">&larr; users</a> &middot; <a href="/admin/curate">approve series for training</a></div>""" +
                "<p>A series is exported once. Each export below takes only series no earlier export took, and keeps " +
                "them as they were, so downloading a batch again gives the same holes even if they changed since.</p>" +
                """<div class="bar"><button data-q="approved=1&amp;format=cvat">New export: approved, for CVAT (${fresh(true)})</button> """ +
                """<button data-q="approved=1">New export: approved, YOLO (${fresh(true)})</button> """ +
                """<button data-q="">New export: all but rejected, YOLO (${fresh(false)})</button> <span id="xmsg"></span></div>""" +
                (if (rows.isEmpty()) "<p>No exports yet.</p>"
                    else table(listOf("batch", "exported", "format", "series from", "series", ""), rows)) +
                "<script>$EXPORTS_JS</script>"))
    }

    // ?approved=1: only what /admin/curate approved, else every live series it has not rejected; ?format=cvat: a CVAT
    // for images 1.1 annotations.xml instead of YOLO labels. Answers {id, count}; id null when nothing new is left.
    post("/admin/training-exports") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@post
        val approved = call.request.queryParameters["approved"] == "1"
        val format = if (call.request.queryParameters["format"] == "cvat") ExportFormat.CVAT else ExportFormat.YOLO
        val made = db.recordExport(format, approved, exportCandidates(db, images, approved, db.exportedSeriesIds()))
        respondJson(buildJsonObject { put("id", made?.first); put("count", made?.second?.size ?: 0) }.toString())
    }

    get("/admin/training-exports/{file}") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val id = call.parameters["file"]?.removeSuffix(".zip")?.toLongOrNull() ?: return@get notFound("Unknown export")
        val batch = db.exportBatch(id) ?: return@get notFound("Unknown export")
        if (batch.format == ExportFormat.LEGACY) return@get notFound("Exported before tracking: nothing stored to download")
        val cvat = batch.format == ExportFormat.CVAT
        val name = "markera-" + (if (cvat) "cvat" else "training") + (if (batch.approved) "-approved" else "") + "-batch-$id.zip"
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$name\"")
        val series = db.frozenExport(id).asSequence()
        call.respondOutputStream(ContentType.Application.Zip) {
            if (cvat) writeCvatZip(this, series) { imageFile(images, it) }
            else writeTrainingZip(this, series) { imageFile(images, it) }
        }
    }

    // Series exported before tracking began: ids separated by anything that is not a digit. Answers {id, count}.
    // No form for it on the page: it is a one-off, for the exports made before this server version.
    post("/admin/training-exports/legacy") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@post
        val ids = Regex("\\d+").findAll(call.receiveText()).mapNotNull { it.value.toLongOrNull() }.toList()
        val made = db.recordLegacyExport(ids)
        respondJson(buildJsonObject { put("id", made?.first); put("count", made?.second ?: 0) }.toString())
    }

    // Approve series for training one at a time: a random unreviewed one in the editor, the verdicts on the side.
    get("/admin/curate") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        respondHtml(page("Approve series for training", CURATE_BODY + "<script>$CURATE_JS</script>"))
    }

    // A random live series with a photo, no verdict yet and never skipped ([exclude] is the one on screen), and how
    // many are left. ?corrected=1: only series where the user moved or deleted a detected hole. `unclassified` counts
    // every live series with a photo, no verdict and no skip, whatever the filter; `skipped` the skipped ones with a
    // photo and no verdict: the counts box beside approved/rejected.
    get("/admin/curate/next") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val exclude = call.request.queryParameters["exclude"]?.toLongOrNull()
        val corrected = if (call.request.queryParameters["corrected"] == "1") db.seriesWithCorrectedDetections() else null
        val skipped = db.skippedCurationIds()
        val (skippedOpen, unclassified) = db.uncuratedSeriesIds().filter { imageFile(images, it).isFile }.partition { it in skipped }
        val open = if (corrected == null) unclassified else unclassified.filter { it in corrected }
        val pick = open.filter { it != exclude }.randomOrNull() ?: open.firstOrNull()
        respondJson(buildJsonObject {
            put("id", pick); put("remaining", open.size); put("unclassified", unclassified.size); put("skipped", skippedOpen.size)
        }.toString())
    }

    // Skip: the series is never offered by /admin/curate/next again (it stays without a verdict).
    post("/admin/curate/{id}/skip") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@post
        val seriesId = pathId()
        if (db.seriesOwner(seriesId, includeDeleted = true) == null) return@post notFound("Unknown series")
        db.skipCuration(seriesId)
        call.respond(HttpStatusCode.NoContent)
    }

    get("/admin/curate/history") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        respondJson(buildJsonArray {
            db.curationHistory().forEach { c ->
                add(buildJsonObject {
                    put("id", c.seriesId); put("status", c.status.wire); put("at", time(c.at)); put("deleted", c.deleted)
                })
            }
        }.toString())
    }

    // ?status=approved|rejected; a series already judged just gets the new verdict.
    post("/admin/curate/{id}") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@post
        val seriesId = pathId()
        val status = CurationStatus.entries.firstOrNull { it.wire == call.request.queryParameters["status"] }
            ?: return@post call.respondText("status must be approved or rejected", status = HttpStatusCode.BadRequest)
        if (db.seriesOwner(seriesId, includeDeleted = true) == null) return@post notFound("Unknown series")
        db.setCuration(seriesId, status)
        call.respond(HttpStatusCode.NoContent)
    }

    // The ring/centre ground truth: a random series in the editor's ring mode, Save stores the hand-corrected 6/7 ring
    // and centre in ring_labels only (never the series), Skip moves on. Curate's twin.
    get("/admin/ring-labels") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val exportable = db.ringLabels().count { !it.deleted && imageFile(images, it.seriesId).isFile }
        respondHtml(page("Ring and centre labels", "<style>$CURATE_LIST_CSS</style>" +
            RING_BODY.replace("{EXPORT}", """<a class="button" id="export" href="/admin/ring-labels/export.zip">""" +
                "Export the labelled set ($exportable)</a>") + "<script>$RING_JS</script>"))
    }

    // A random live series with a photo and frame size, no label and never skipped ([exclude] is the one on screen),
    // and the counts: `remaining` (what the pick draws from), `labelled`, `skipped` (with a photo, no label).
    get("/admin/ring-labels/next") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val exclude = call.request.queryParameters["exclude"]?.toLongOrNull()
        val skipped = db.skippedRingLabelIds()
        val (skippedOpen, open) = db.unlabelledRingSeriesIds().filter { imageFile(images, it).isFile }.partition { it in skipped }
        val pick = open.filter { it != exclude }.randomOrNull() ?: open.firstOrNull()
        respondJson(buildJsonObject {
            put("id", pick); put("remaining", open.size); put("skipped", skippedOpen.size)
            put("labelled", db.ringLabels().count { !it.deleted })
        }.toString())
    }

    get("/admin/ring-labels/history") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        respondJson(buildJsonArray {
            db.ringLabels().forEach { l ->
                add(buildJsonObject { put("id", l.seriesId); put("at", time(l.at)); put("deleted", l.deleted) })
            }
        }.toString())
    }

    // The labelled set, live series with a photo only: images/<id>.jpg and one labels.json (every RingLabel).
    get("/admin/ring-labels/export.zip") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val labels = db.ringLabels().filter { !it.deleted && imageFile(images, it.seriesId).isFile }.sortedBy { it.seriesId }
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"markera-ring-labels.zip\"")
        call.respondOutputStream(ContentType.Application.Zip) {
            java.util.zip.ZipOutputStream(this).use { zip ->
                for (l in labels) {
                    zip.putNextEntry(java.util.zip.ZipEntry("images/${l.seriesId}.jpg"))
                    imageFile(images, l.seriesId).inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(java.util.zip.ZipEntry("labels.json"))
                zip.write(ringLabelJson.encodeToString(labels).toByteArray())
                zip.closeEntry()
                zip.putNextEntry(java.util.zip.ZipEntry("README.md"))
                zip.write(RING_EXPORT_README.toByteArray())
                zip.closeEntry()
            }
        }
    }

    // Skip: never offered by /admin/ring-labels/next again (no label is stored).
    post("/admin/ring-labels/{id}/skip") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@post
        val seriesId = pathId()
        if (db.seriesOwner(seriesId, includeDeleted = true) == null) return@post notFound("Unknown series")
        db.skipRingLabel(seriesId)
        call.respond(HttpStatusCode.NoContent)
    }

    // Save: the body is the corrected Geometry (the editor's own, in the stored frame's pixels). Saving again
    // replaces the correction; the detector side stays as the first save found it.
    post("/admin/ring-labels/{id}") {
        if (unauthorized(password, localNoAuth, throttle) || notFromPage()) return@post
        val seriesId = pathId()
        if (db.seriesOwner(seriesId, includeDeleted = true) == null) return@post notFound("Unknown series")
        val geometry = runCatching { ringLabelJson.decodeFromString<Geometry>(call.receiveText()) }.getOrNull()
            ?.takeIf(::plausibleGeometry)
            ?: return@post call.respondText("body must be a ring and centre with finite numbers and positive semi-axes",
                status = HttpStatusCode.BadRequest)
        if (!db.setRingLabel(seriesId, geometry)) {
            return@post call.respondText("series has no frame size", status = HttpStatusCode.BadRequest)
        }
        call.respond(HttpStatusCode.NoContent)
    }

    get("/admin/series/{id}/image") {
        if (unauthorized(password, localNoAuth, throttle)) return@get
        val file = imageFile(images, pathId())
        if (!file.isFile) return@get notFound("No image")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.respondFile(file)
    }
}

/**
 * HTTP Basic by hand — ktor-server-auth would be a whole dependency for one password. Responds 401 (and
 * returns true) unless the caller sent exactly `admin:[password]`. With [localNoAuth] (`ADMIN_LOCAL_NO_AUTH`, a
 * local test copy) a caller whose socket is this machine's loopback, whose `Host` names this machine and that
 * carries no `X-Forwarded-For` needs no password; anything else falls back to the password.
 *
 * Wrong passwords count per client address in [throttle] (a request without credentials, a browser's first
 * try, does not); a locked address gets 429 with `Retry-After`, the correct password included. The compare is
 * constant-time, and the log names the address only.
 */
private suspend fun RoutingContext.unauthorized(password: String, localNoAuth: Boolean, throttle: AdminLoginThrottle): Boolean {
    if (localNoAuth && localNoAuthCaller()) return false
    val ip = clientIp(call)
    throttle.lockedFor(ip)?.let { waitMs ->
        call.response.header(HttpHeaders.RetryAfter, ((waitMs + 999) / 1000).toString())
        call.respondText("too many admin login attempts, try again later", status = HttpStatusCode.TooManyRequests)
        return true
    }
    val header = call.request.headers[HttpHeaders.Authorization]
    val credentials = header
        ?.takeIf { it.startsWith("Basic ", ignoreCase = true) }
        ?.let { runCatching { Base64.getDecoder().decode(it.substring(6).trim()) }.getOrNull() }
    if (credentials != null && MessageDigest.isEqual(credentials, "admin:$password".toByteArray())) {
        throttle.success(ip)
        return false
    }
    if (header != null) {
        throttle.failure(ip)
        call.application.environment.log.warn("admin login failed from {}", ip)
    }
    call.response.header(HttpHeaders.WWWAuthenticate, """Basic realm="markera-admin"""")
    call.respondText("admin login required", status = HttpStatusCode.Unauthorized)
    return true
}

/** The local no-auth conditions: loopback socket peer, a local `Host`, and no forwarding proxy in between. */
private fun RoutingContext.localNoAuthCaller(): Boolean =
    isLoopback(call.request.local.remoteAddress) &&
        isLocalHostHeader(call.request.headers[HttpHeaders.Host]) &&
        call.request.headers[HttpHeaders.XForwardedFor] == null

internal fun isLoopback(address: String): Boolean =
    address == "127.0.0.1" || address == "::1" || address == "0:0:0:0:0:0:0:1" || address == "localhost"

private val ringLabelJson = Json { encodeDefaults = true; prettyPrint = true }

/**
 * The editor in ring mode, for /admin/ring-labels' frame: the photo with the ring and centre handles (the editor's
 * own `initRing`/`drawRing`), no holes and no saving of its own (the outer page reads `ringGeometry()` and POSTs
 * it). It starts from the stored label when there is one, else from the series' ring. Null for an unknown or
 * soft-deleted series, or one without a photo and frame size.
 */
private fun ringEditor(db: Db, images: File, seriesId: Long): String? {
    val series = db.getSeries(seriesId) ?: return null
    if (series.imageWidth == null || series.imageHeight == null || !imageFile(images, seriesId).isFile) return null
    val label = db.ringLabel(seriesId)
    val shown = series.copy(holes = emptyList(), geometry = label?.corrected ?: series.geometry, hasImage = true)
    val status = label?.let { "Labelled ${time(it.at)}" } ?: "Not labelled yet"
    val start = when {
        label != null -> "Showing the saved correction."
        series.geometry != null -> "Showing the series' own ring."
        else -> "The series has no ring: drag the dots onto the edge of the black before saving."
    }
    return page(
        "Series $seriesId",
        "<style>body>h1{display:none}$CURATE_LINE_CSS</style>" +
            """<div class="cols embed"><div class="left"><h1>Series $seriesId</h1>""" +
            "<div>${time(series.timestamp)} &middot; ${esc(series.caliber)}</div>" +
            """<p class="note">$status. $start</p>""" +
            // Stubs for what the editor script expects of the full page (hole table, caliber, tag, total, Undo).
            """<table hidden><tbody></tbody></table><input type="hidden" id="caliber" value="${esc(series.caliber)}">""" +
            """<input type="hidden" id="tag" value=""><span id="total" hidden></span><button id="undo" hidden disabled></button>""" +
            """<p><span id="msg"></span></p>""" +
            """<style>$CURATE_LIST_CSS</style><div id="curate-slot"></div>""" +
            """</div><div><div class="zoom"><div class="shot"${holeSizeAttrs(shown)}><img src="/admin/series/$seriesId/image">""" +
            """${geometrySvg(shown)}</div></div>""" +
            RING_NOTE.replace(" Holes whose score matches the ring are re-scored as it moves; a score set by hand stays.", "") +
            "</div></div>" +
            "<script>$ZOOM_JS</script>" +
            """<script type="application/json" id="series" data-put="" data-ring="1">${blob(shown)}</script>""" +
            "<script>$EDITOR_JS</script>",
    )
}

/** A ring label worth storing: every number finite, both semi-axes positive. */
private fun plausibleGeometry(g: Geometry): Boolean =
    listOf(g.centreX, g.centreY, g.ringCx, g.ringCy, g.ringSemiMajor, g.ringSemiMinor, g.ringRotationRad).all { it.isFinite() } &&
        g.ringSemiMajor > 0 && g.ringSemiMinor > 0

/**
 * Every write needs `X-Admin: 1`. The browser's cached Basic credentials ride along on any cross-site form post,
 * but a custom header forces a CORS preflight, which this server never answers, so only the admin page's own
 * `fetch` can send one. Responds 403 (and returns true) without it.
 */
private suspend fun RoutingContext.notFromPage(): Boolean {
    if (call.request.headers["X-Admin"] == "1") return false
    call.respondText("X-Admin header required", status = HttpStatusCode.Forbidden)
    return true
}

/**
 * The holes as absolutely positioned markers over the JPEG. `x`/`y` are pixels of the frame the app scored,
 * and the upload keeps that frame's aspect, so the image fraction places them at any rendered size. Nothing
 * is drawn for series stored before the upload carried the frame size, or for typed holes (no position).
 * `data-i` is the hole's index, which is how the editor script pairs a marker with its table row.
 */
/**
 * Sizes the markers as the bullet's hole on the photo: `--hole` is the caliber's diameter as a share of the
 * frame's width, so a marker grows with the photo and its zoom. `data-pctmm` (percent of the width per mm) and
 * `data-cal` (the caliber table) let the editor resize them when the caliber is changed. Without a ring there is
 * no mm scale, and the markers keep their fixed screen size.
 */
/** Under an editable photo: how to fix the ring and centre (the editor's ring handles). */
private const val RING_NOTE = """<p class="note">Drag the orange dots onto the edge of the black (6/7), each in line """ +
    """with the digits, and the cross to the centre; Shift-drag moves it all. A hollow ring halfway to a dot """ +
    """moves that dot twice as far with the centre held, so the edge can go past the photo's border. """ +
    """Holes whose score matches the ring """ +
    """are re-scored as it moves; a score set by hand stays.</p>"""

private fun holeSizeAttrs(series: Series): String {
    val width = series.imageWidth?.takeIf { it > 0 } ?: return ""
    val table = CALIBER_DIAMETER_MM.entries.joinToString(",", "{", "}") { (k, v) -> "&quot;$k&quot;:$v" }
    val cal = """ data-cal="$table" data-dflt="$DEFAULT_DIAMETER_MM""""
    val perMm = pxPerMm(series) ?: return cal
    val pctMm = perMm / width * 100
    return """ style="--hole:${round2(caliberDiameterMm(series.caliber) * pctMm)}%" data-pctmm="$pctMm"$cal"""
}

private fun markers(series: Series): String {
    val width = series.imageWidth ?: return ""
    val height = series.imageHeight ?: return ""
    // A deleted hole (a false positive) is drawn crossed out in purple where it sits, with no ghost; its row is struck through.
    return series.holes.mapIndexed { i, h -> (if (h.deleted) "" else ghost(i, h, width, height)) + marker(i, h, width, height) }
        .joinToString("")
}

/**
 * Where the detector put a hole that has since been dragged away: a faint dashed outline, drawn under the markers
 * and deaf to the pointer.
 */
private fun ghost(i: Int, h: Hole, width: Int, height: Int): String {
    val dx = h.detectedX ?: return ""
    val dy = h.detectedY ?: return ""
    if (h.x == dx && h.y == dy) return ""
    return """<div class="ghost" data-g="$i" style="left:${round2(dx / width * 100)}%;""" +
        """top:${round2(dy / height * 100)}%;border-color:$GHOST_COLOR;color:$GHOST_COLOR"></div>"""
}

private fun marker(i: Int, h: Hole, width: Int, height: Int): String {
    val x = h.x ?: return ""
    val y = h.y ?: return ""
    val color = when {
        h.deleted -> DELETED_COLOR
        byHand(h) -> BY_HAND_COLOR
        else -> DETECTED_COLOR
    }
    return """<div class="hit${if (h.deleted) " gone" else ""}" data-i="$i" style="left:${round2(x / width * 100)}%;""" +
        """top:${round2(y / height * 100)}%;border-color:$color;color:$color"><span class="sc">${score(h.ring, h.innerTen)}</span>""" +
        "</div>"
}

/**
 * The scored geometry over the JPEG: the fitted 6/7 ellipse plus a cross at the digit-row centre. The
 * viewBox is the frame the app measured in, so the same fractions place it as the markers; the overlay
 * takes no pointer events, so dragging and clicking holes still reaches the image.
 */
private fun geometrySvg(series: Series): String {
    val g = series.geometry ?: return ""
    val width = series.imageWidth ?: return ""
    val height = series.imageHeight ?: return ""
    val arm = g.ringSemiMajor * 0.06
    return """<svg class="geom" viewBox="0 0 $width $height" preserveAspectRatio="none">""" +
        """<ellipse cx="${round2(g.ringCx)}" cy="${round2(g.ringCy)}" rx="${round2(g.ringSemiMajor)}" """ +
        """ry="${round2(g.ringSemiMinor)}" transform="rotate(${round2(Math.toDegrees(g.ringRotationRad))} """ +
        """${round2(g.ringCx)} ${round2(g.ringCy)})"/>""" +
        """<path d="M${round2(g.centreX - arm)} ${round2(g.centreY)}H${round2(g.centreX + arm)}""" +
        """M${round2(g.centreX)} ${round2(g.centreY - arm)}V${round2(g.centreY + arm)}"/></svg>"""
}

/**
 * One editable hole row. Cell order is fixed — the script addresses x/y/detected/mm/kind by index. A
 * [readOnly] row (a deleted hole, or any hole of a deleted series) is greyed: shown for the record, never edited
 * or re-saved.
 */
private fun holeRow(i: Int, h: Hole, readOnly: Boolean = h.deleted, revert: Boolean = false) =
    """<tr data-i="$i"${if (readOnly) """ class="gone"""" else ""}><td>${holeLabel(i)}</td>""" +
        """<td>${pos(h.x, h.detectedX)}</td><td>${pos(h.y, h.detectedY)}</td>""" +
        """<td${if (overridden(h)) """ class="dim"""" else ""}>${detectedScore(h)}</td>""" +
        """<td>${if (readOnly) score(h.ring, h.innerTen) else manualSelect(h)}</td>""" +
        """<td>${num(h.distanceMm)}</td><td>${kind(h)}</td>""" +
        """<td>${if (readOnly) "" else """<button class="del">Delete</button>"""}""" +
        (if (revert && h.detectedRing != null) revertButton(enabled = kind(h).isNotEmpty()) else "") + "</td></tr>"

/**
 * Curate's per-hole Revert: back to exactly what the detector found (its spot and score, not deleted), forgetting
 * every delete, move and rescore, the user's in the app and the admin's alike. A hand-placed hole has nothing to go back to.
 */
private fun revertButton(enabled: Boolean) =
    """ <button class="rev" title="Back to the detector's spot and score"${if (enabled) "" else " disabled"}>Revert</button>"""

/**
 * The hole's name in the table and on its marker: a..z, then aa, ab, ... by its index in the series (deleted
 * holes keep theirs, so a label never moves to another hole). The editor's `lbl` is the same sequence.
 */
internal fun holeLabel(i: Int): String {
    if (i < 0) return ""
    var n = i + 1
    val s = StringBuilder()
    while (n > 0) {
        n--
        s.insert(0, 'a' + n % 26)
        n /= 26
    }
    return s.toString()
}

/** The dashed circle where the detector put a hole that has since been moved: pale red. */
private const val GHOST_COLOR = "#ef9a9a"

/** The marker and row colour of a hole the user deleted in the app. */
private const val DELETED_COLOR = "#8a6fb3"

/** The detector's untouched hole, and every other one: the app's green and orange markers. */
private const val DETECTED_COLOR = "#9ccc65"
private const val BY_HAND_COLOR = "#ffb74d"

/** The app's `HoleDto.byHand`: placed or typed by hand, rescored, or dragged off the detection. */
private fun byHand(h: Hole) =
    h.detectedRing == null || overridden(h) || (h.detectedX != null && (h.x != h.detectedX || h.y != h.detectedY))

/** The confirmed score differs from the detected one, i.e. the manual column overrides the detected cell. */
private fun overridden(h: Hole) =
    h.detectedRing != null && (h.ring != h.detectedRing || h.innerTen != (h.detectedInnerTen == true))

private fun detectedScore(h: Hole) = h.detectedRing?.let { score(it, h.detectedInnerTen == true) }.orEmpty()

/**
 * The override: 0..10 plus X (X is ring 10 with innerTen, which is why the two collapsed into one column).
 * A detected hole also gets an empty option — picking it falls back to the detected score. A hole without a
 * detection has nothing to fall back to, so it keeps its score selected and is offered no empty option.
 */
private fun manualSelect(h: Hole): String {
    val chosen = if (h.detectedRing != null && !overridden(h)) null else score(h.ring, h.innerTen)
    val empty = if (h.detectedRing == null) "" else """<option value=""${sel(chosen == null)}></option>"""
    return (0..10).joinToString(
        separator = "",
        prefix = """<select class="manual">$empty""",
        postfix = """<option value="X"${sel(chosen == "X")}>X</option></select>""",
    ) { ring -> """<option value="$ring"${sel(chosen == ring.toString())}>$ring</option>""" }
}

private fun sel(selected: Boolean) = if (selected) " selected" else ""

/** Free text: the server checks only the label's shape, and a bad one comes back as a 400 in `#msg`. */
private fun caliberInput(current: String) = """<input id="caliber" value="${esc(current)}" maxlength="16" size="8">"""

/**
 * Free text like the app's tag chip: pick one of the owner's tags (or the app's two defaults) from the list,
 * or type a new one; emptying it untags the series.
 */
private fun tagInput(current: String?, ownerTags: List<String>) =
    """<input id="tag" value="${esc(current.orEmpty())}" maxlength="$MAX_TAG_LENGTH" size="10" """ +
        """placeholder="tag" list="tags"><datalist id="tags">""" +
        (DEFAULT_TAGS + ownerTags).distinct().joinToString("") { """<option value="${esc(it)}">""" } +
        "</datalist>"

/** The tags the app offers before the user has made any of their own. */
private val DEFAULT_TAGS = listOf("träning", "tävling")

/** Defaults included, so the script sees every field (a missing `innerTen` would read as undefined). */
private val stateJson = Json { encodeDefaults = true }

/**
 * The page's starting state for the script. Every `<` is escaped, so nothing in it can close the script tag or
 * open a `<!--` that changes how the parser reads it; `<` only ever sits inside JSON strings, where `\u003c` means the same.
 */
private fun blob(series: Series) = stateJson.encodeToString(series).replace("<", "\\u003c")

/** A database string as a JS literal: JSON quotes it, and [blob]'s escape keeps it inside its script tag. */
private fun jsString(value: String) = stateJson.encodeToString(value).replace("<", "\\u003c")

/** Empty for an untouched detection; everything else is training signal (and what the "edited" count counts). */
private fun kind(h: Hole): String {
    if (holeSignals(h).isEmpty()) return ""
    if (h.deleted) return "deleted"
    val score = when {
        h.detectedRing == null -> if (h.x == null) "typed" else "manual"
        h.ring != h.detectedRing || h.innerTen != (h.detectedInnerTen == true) ->
            "${score(h.detectedRing, h.detectedInnerTen == true)} &rarr; ${score(h.ring, h.innerTen)}"
        else -> ""
    }
    // The user dragged the marker off the detector's position.
    if (h.detectedX == null || (h.x == h.detectedX && h.y == h.detectedY)) return score
    return if (score.isEmpty()) "moved" else "$score, moved"
}

private fun auditSummary(events: List<AuditEvent>): String = "<h2>Tracked changes and baselines</h2>" +
    "<p>Tracking starts with this server version; earlier provenance is unknown. Admin means the shared role.</p>" +
    events.joinToString("", "<ul>", "</ul>") { e ->
        "<li>#${e.id} ${time(e.at)} &mdash; ${esc(e.actor.type)} ${esc(e.actor.id)}: ${esc(e.operation)}" +
            (if (e.baseline) " (baseline, not an edit)" else " &mdash; ${esc(e.reasons.joinToString(", "))}") +
            // JSON is escaped as text, never injected into scripts or the editor's first table.
            "<details><summary>Persisted values</summary><pre>Before: ${esc(e.before ?: "unknown")}\nAfter: ${esc(e.after)}</pre></details></li>"
    }

/** Previous/next as a pair of buttons side by side; a null href (no page that way) leaves its button disabled. */
private fun pagingButtons(prevHref: String?, prevLabel: String, nextHref: String?, nextLabel: String): String {
    fun button(href: String?, label: String) =
        if (href == null) "<button disabled>$label</button>" else """<button onclick="location.href='$href'">$label</button>"""
    return "<p>${button(prevHref, "&larr; $prevLabel")} ${button(nextHref, "$nextLabel &rarr;")}</p>"
}

private fun score(ring: Int, innerTen: Boolean) = if (innerTen) "X" else ring.toString()

private fun RoutingContext.pathId() = call.parameters["id"]?.toLongOrNull() ?: -1L

private suspend fun RoutingContext.notFound(what: String) =
    call.respondText(page(what, ""), ContentType.Text.Html, HttpStatusCode.NotFound)

private suspend fun RoutingContext.respondHtml(html: String) = call.respondText(html, ContentType.Text.Html)

private suspend fun RoutingContext.respondJson(json: String) = call.respondText(json, ContentType.Application.Json)

/**
 * What a new training export would take: approved series (or every live one not rejected) that no export took yet,
 * as the admin's training copy where there is one, and only those the export can write (classifiable, with a photo).
 */
internal fun exportCandidates(db: Db, images: File, approved: Boolean, taken: Set<Long>): List<Series> =
    (if (approved) db.approvedSeriesIds() else db.trainingSeriesIds())
        .filter { it !in taken }
        .mapNotNull { db.trainingSeries(it) }
        .filter { classifySeries(it) != null && imageFile(images, it.id).isFile }

private fun esc(value: String) = value
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/**
 * Cells are already-escaped HTML or numbers; every string taken from the database goes through [esc] first.
 * [href] (built from ids only) makes the whole row clickable — the id cell keeps its link for the no-JS case.
 */
private fun row(vararg cells: Any?, href: String? = null, gone: Boolean = false) =
    cells.joinToString(
        "",
        "<tr${if (gone) """ class="gone"""" else ""}${href?.let { """ onclick="location.href='$it'"""" }.orEmpty()}>",
        "</tr>",
    ) {
        "<td>${if (it is Double) num(it) else it ?: ""}</td>"
    }

/** Millimetres and pixel positions are shown as whole numbers; the extra digits are noise here. */
private fun num(value: Double?) = value?.let { "%.0f".format(Locale.ROOT, it) } ?: ""

/** A position cell: where the hole is now, and after it, pale, where the detector put it when it was moved. */
private fun pos(now: Double?, detected: Double?) =
    num(now) + if (detected != null && now != null && now != detected) """ <span class="was">(${num(detected)})</span>""" else ""

/** Marker percentages, where whole numbers would visibly snap the markers to a coarse grid. */
private fun round2(value: Double) = "%.2f".format(Locale.ROOT, value).trimEnd('0').trimEnd('.')

private val localMinutes = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
private val sqliteUtc = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

/** ISO instants and SQLite's UTC `datetime('now')` shown as local wall clock; the raw value if unparsable. */
private fun time(value: String): String {
    val instant = runCatching { Instant.parse(value) }
        .recoverCatching { LocalDateTime.parse(value, sqliteUtc).toInstant(ZoneOffset.UTC) }
        .getOrNull() ?: return esc(value)
    return localMinutes.format(instant)
}

private fun table(headers: List<String>, rows: String) =
    "<table><tr>${headers.joinToString("") { "<th>$it</th>" }}</tr>$rows</table>"

/** The users table plus a filter row, one input per column; [USERS_JS] sorts and filters it in the browser. */
private fun usersTable(headers: List<String>, rows: String) =
    """<table id="users"><thead><tr class="sortable">${headers.joinToString("") { "<th>$it</th>" }}</tr>""" +
        """<tr class="filters">${headers.indices.joinToString("") { """<th><input data-col="$it" size="8"></th>""" }}</tr>""" +
        "</thead><tbody>$rows</tbody></table>"

private fun page(title: String, body: String) = """<!doctype html>
<html><head><meta charset="utf-8"><title>${esc(title)}</title><style>
body{background:#12160f;color:#e6ead9;font:14px system-ui,sans-serif;margin:24px}
a{color:#9ccc65}
h1{font-size:18px;margin:0 0 12px}
table{border-collapse:collapse;margin-top:12px}
th,td{border:1px solid #35402c;padding:4px 10px;text-align:left}
th{background:#1c2416}
tr[onclick]{cursor:pointer}
tr[onclick]:hover td{background:#1c2416}
img{display:block;max-width:960px}
.cols{display:flex;gap:24px;align-items:flex-start;flex-wrap:wrap}
.cols.embed{flex-wrap:nowrap}
.cols.embed>div:last-child{flex:1;min-width:0}
.cols.embed .zoom,.cols.embed .shot{margin-top:0}
.cols.embed>.left .note{max-width:540px}
.cols.embed img{max-width:100%;max-height:calc(100vh - 24px)}
/* The series page: the photo panel is square-ish, as tall as the window allows while leaving the left side
   660 px for the table; the left column keeps clear of it. Below 1100 px wide the two stack. */
.split{--pw:min(calc(100vh - 48px),calc(100vw - 708px))}
.split>.left{margin-right:calc(var(--pw) + 24px)}
.split>.right{position:fixed;top:24px;right:24px;width:var(--pw)}
.split .zoom,.split .shot{margin-top:0}
.split img{max-width:100%;max-height:calc(100vh - 48px)}
@media (max-width:1100px){.split>.left{margin-right:0}
.split>.right{position:static;width:auto;margin-top:12px}}
/* Margin and border live on the box, not the img: markers and the ring are placed as percentages of
   this box, so its padding box must be exactly the image pixels for a click to land where it points. */
.shot{position:relative;display:inline-block;margin-top:12px;border:1px solid #35402c}
/* Wheel zoom (ZOOM_JS) scales .shot inside this clipping box; --iz = 1/zoom keeps text and lines their screen
   size. A marker is the bullet's hole (--hole, a share of the photo's width), so it zooms with the photo; with no
   ring to measure by it falls back to a fixed 20 px on screen. */
.zoom{display:inline-block;overflow:hidden;margin-top:12px;max-width:100%;vertical-align:top}
.zoom .shot{display:block;margin-top:0;transform-origin:0 0;--iz:1}
.zoom.panning,.zoom.panning *{cursor:grabbing}
.hit,.ghost{position:absolute;transform:translate(-50%,-50%);box-sizing:border-box;
width:var(--hole,calc(20px * var(--iz,1)));aspect-ratio:1;border-radius:50%}
/* The ring is a masked ::before, not a border: a browser rounds a border under 1 px up to 1 px before the zoom's
   scale, so a zoomed-in border drew several times its width. The mask keeps 1.5 px on screen at any zoom, dashed
   (a conic gradient) for a removed hole and a ghost. Colour is the marker's own `color`. */
.hit::before,.ghost::before{content:"";position:absolute;inset:0;border-radius:50%;pointer-events:none;
background:currentColor;--rw:calc(1.5px * var(--iz,1));
-webkit-mask:radial-gradient(closest-side,transparent calc(100% - var(--rw)),#000 calc(100% - var(--rw)));
mask:radial-gradient(closest-side,transparent calc(100% - var(--rw)),#000 calc(100% - var(--rw)))}
.hit.gone::before,.ghost::before{background:repeating-conic-gradient(currentColor 0 10deg,transparent 10deg 20deg)}
/* The score digits are three quarters of the circle's width (container units), so they zoom with it. No letter on the
   photo: pointing at a marker or its row highlights the other (.hl). */
.hit{display:flex;align-items:center;justify-content:center;container-type:inline-size;line-height:1;
text-shadow:0 0 3px #000;cursor:crosshair;touch-action:none}
.geom{position:absolute;left:0;top:0;width:100%;height:100%;pointer-events:none;fill:none;stroke:#9ccc65;
stroke-width:2;vector-effect:non-scaling-stroke}
.geom ellipse:not(.inner){stroke-width:6;stroke:#e53935}
.geom .axis{stroke-width:4}
.geom .draft{stroke-dasharray:6 4}
.geom .axis{stroke:#ffb74d}
/* Everything drawn over the photo is fully opaque by default; curate's transparency slider sets --ov for all of it at once. */
.shot>:not(img){opacity:var(--ov,1)}
/* The ring handles (the app's GeometryPlacer): four dots on the 6/7 edge and the centre cross, screen-sized. */
.handle{position:absolute;transform:translate(-50%,-50%) scale(var(--iz,1));cursor:move;touch-action:none}
.handle.edge{width:24px;height:24px;border-radius:50%;background:radial-gradient(circle,#ffb74d 0 6px,rgba(0,0,0,.55) 6px 8px,transparent 8px)}
/* Halfway between the centre and an edge dot: dragging it moves that edge twice as far with the centre held,
   so the 6/7 edge can be placed past the photo's border. A hollow ring, to tell it from the edge dots. */
.handle.mid{width:20px;height:20px;border-radius:50%;background:radial-gradient(circle,transparent 0 4px,#ffb74d 4px 6.5px,rgba(0,0,0,.55) 6.5px 8px,transparent 8px)}
.handle.centre{width:30px;height:30px}
.handle.centre::before,.handle.centre::after{content:"";position:absolute;background:#ffb74d;box-shadow:0 0 0 1px rgba(0,0,0,.55)}
.handle.centre::before{left:0;right:0;top:13.5px;height:3px}
.handle.centre::after{top:0;bottom:0;left:13.5px;width:3px}
.dim{color:#6f7a63;text-decoration:line-through}
.gone{color:#8a6fb3;font-style:italic}
tr.gone{text-decoration:line-through}
.hit.gone{cursor:default}
/* The hole under the pointer, on the photo and in the table (the editor's highlight): a white halo and a lit row. */
.hit.hl{box-shadow:0 0 0 calc(2px * var(--iz,1)) #fff,0 0 calc(8px * var(--iz,1)) calc(2px * var(--iz,1)) #fff;z-index:1}
tr.hl td{background:#5b7d3a}
/* Its score would tangle with the cross and counts for nothing; the struck-through row still shows it. */
.hit.gone .sc{visibility:hidden}
/* A deleted hole (a false positive) is crossed out: two purple diagonals over its dashed ring, screen-thin at any zoom. */
.hit.gone::after{content:"";position:absolute;inset:15%;pointer-events:none;--xw:calc(1px * var(--iz,1));
background:linear-gradient(45deg,transparent calc(50% - var(--xw)),currentColor calc(50% - var(--xw)) calc(50% + var(--xw)),transparent calc(50% + var(--xw))),
linear-gradient(-45deg,transparent calc(50% - var(--xw)),currentColor calc(50% - var(--xw)) calc(50% + var(--xw)),transparent calc(50% + var(--xw)))}
/* A detection's original spot, once its hole was dragged off it or removed here. */
.ghost{pointer-events:none}
/* The detector's position after a moved hole's x and y in the table. */
.was{color:#ef9a9a;opacity:.8}
.hit .sc{font-size:75cqw}
select,button,input{font:inherit;background:#1c2416;color:#e6ead9;border:1px solid #35402c;padding:2px 6px}
button{cursor:pointer}
.sortable th{cursor:pointer;user-select:none}
th[data-sort=asc]::after{content:" \25B2"}
th[data-sort=desc]::after{content:" \25BC"}
.text{white-space:pre-wrap;max-width:640px;margin-top:4px}
.note{color:#a8b39a}
#msg{margin-left:8px}
</style></head><body><h1>${esc(title)}</h1>$body</body></html>"""

/**
 * The editor. Server-rendered rows and markers stay put; this only mutates the ones that change, keeping
 * the truth in [S] (the embedded JSON) and PUTting it back. No template literals — Kotlin would eat the `$`.
 */
private const val EDITOR_JS = """
const S = JSON.parse(document.getElementById('series').textContent);
// Where edits go: the user's series, or (curate) the admin's separate training copy.
const PUT_URL = document.getElementById('series').dataset.put;
// /admin/ring-labels' frame: the ring and centre only. No holes are added and nothing is saved from here; the outer
// page reads ringGeometry() and stores it apart from the series.
const RING_ONLY = document.getElementById('series').dataset.ring === '1';
window.ringGeometry = () => S.geometry;
const tbl = document.querySelector('table'), tb = tbl.tBodies[0];
const shot = document.querySelector('.shot'), img = shot ? shot.querySelector('img') : null;
const placeable = !!(shot && S.imageWidth && S.imageHeight);
const sc = (ring, x) => x ? 'X' : String(ring);
const num = v => v == null ? '' : isFinite(v) ? String(Math.round(v)) : 'off';
// pos() on the server: the position now, then the detector's in brackets once the hole was moved. Numbers only.
const pos = (now, det) => num(now) + (det != null && now != null && now !== det ? ' <span class="was">(' + num(det) + ')</span>' : '');
const total = () => document.getElementById('total').textContent =
    S.holes.reduce((t, h) => t + (h && !h.deleted && !h.removed ? h.ring : 0), 0);
const mark = i => shot ? shot.querySelector('.hit[data-i="' + i + '"]') : null;
// holeLabel on the server: a..z, aa, ab, ... by index.
const lbl = i => { let s = ''; for (let n = Number(i) + 1; n > 0; n = Math.floor(n / 26)) { n--; s = String.fromCharCode(97 + n % 26) + s; } return s; };

// The un-projection from scoreHits (TargetPlane.of in the app): the digit centre's polar line with respect to
// the 6/7 ellipse is the vanishing line; sending it to infinity leaves an ellipse centred on the centre, whose
// quadratic form B measures the point (100 mm = TARGET_BLACK_RING_RADIUS_MM on the rim).
function distanceMm(h) {
  const g = S.geometry;
  if (!g || h.x == null) return null;
  const dx = h.x - g.centreX, dy = h.y - g.centreY;
  const c = Math.cos(g.ringRotationRad), s = Math.sin(g.ringRotationRad);
  const ia = 1 / (g.ringSemiMajor * g.ringSemiMajor), ib = 1 / (g.ringSemiMinor * g.ringSemiMinor);
  const a11 = c * c * ia + s * s * ib, a12 = c * s * (ia - ib), a22 = s * s * ia + c * c * ib;
  const mx = g.ringCx - g.centreX, my = g.ringCy - g.centreY;
  const amx = a11 * mx + a12 * my, amy = a12 * mx + a22 * my;
  const l3 = mx * amx + my * amy - 1;
  if (l3 < -1e-9) {
    const v1 = -amx / l3, v2 = -amy / l3;
    // k = Pinv^T C Pinv with Pinv = [[1,0,0],[0,1,0],[-v1,-v2,1]], C = [[a11,a12,-amx],[a12,a22,-amy],[-amx,-amy,l3]].
    const k11 = a11 - 2 * v1 * -amx + v1 * v1 * l3, k12 = a12 - v2 * -amx - v1 * -amy + v1 * v2 * l3;
    const k22 = a22 - 2 * v2 * -amy + v2 * v2 * l3, f = -l3;
    const w = v1 * dx + v2 * dy + 1, px = dx / w, py = dy / w;
    // w is 1 at the centre; on or past the vanishing line the point is off the target (the app's toMm gives NaN).
    if (w <= 1e-9) return Infinity;
    const q = (k11 * px * px + 2 * k12 * px * py + k22 * py * py) / f;
    if (f > 0 && q >= 0) return Math.sqrt(q) * 100;
  }
  // Fallback, the old weak-perspective model: rotate, stretch the minor component, scale.
  const xR = dx * c + dy * s;
  const yC = (-dx * s + dy * c) * (g.ringSemiMajor / g.ringSemiMinor);
  return Math.sqrt(xR * xR + yC * yC) * (100 / g.ringSemiMajor);
}

function kind(h) {
  let k = '';
  if (h.detectedRing == null) k = h.x == null ? 'typed' : 'manual';
  else if (h.ring !== h.detectedRing || h.innerTen !== (h.detectedInnerTen === true))
    k = sc(h.detectedRing, h.detectedInnerTen === true) + ' → ' + sc(h.ring, h.innerTen);
  if (h.detectedX == null || (h.x === h.detectedX && h.y === h.detectedY)) return k;
  return k ? k + ', moved' : 'moved';
}

function refresh(i) {
  const h = S.holes[i], r = tb.querySelector('tr[data-i="' + i + '"]'), m = mark(i);
  r.cells[0].textContent = lbl(i);
  r.cells[1].innerHTML = pos(h.x, h.detectedX);
  r.cells[2].innerHTML = pos(h.y, h.detectedY);
  r.cells[3].classList.toggle('dim', r.querySelector('select.manual').value !== '');
  r.cells[5].textContent = num(h.distanceMm);
  r.cells[6].textContent = kind(h);
  const rv = r.querySelector('.rev');
  if (rv) rv.disabled = !kind(h) && !h.removed && !h.deleted;
  if (m) {
    m.style.left = (h.x / S.imageWidth * 100) + '%';
    m.style.top = (h.y / S.imageHeight * 100) + '%';
    m.firstChild.textContent = sc(h.ring, h.innerTen);
    // Orange as soon as the hole is no longer the detector's own, like the app; kind() is empty exactly then.
    m.style.borderColor = m.style.color = kind(h) ? '$BY_HAND_COLOR' : '$DETECTED_COLOR';
  }
  ghost(i);
  total();
}

// The detection's original spot, shown while the hole sits elsewhere (see ghost() on the server). A removed hole
// gets none: its crossed-out marker already shows where it is.
function ghost(i) {
  const h = S.holes[i];
  let g = shot && shot.querySelector('.ghost[data-g="' + i + '"]');
  const show = placeable && !h.removed && h.detectedX != null && h.detectedY != null &&
               (h.x !== h.detectedX || h.y !== h.detectedY);
  if (!show) { if (g) g.remove(); return; }
  if (!g) {
    g = document.createElement('div');
    g.className = 'ghost';
    g.dataset.g = i;
    shot.insertBefore(g, img.nextSibling);
  }
  g.style.borderColor = g.style.color = '$GHOST_COLOR';
  g.style.left = (h.detectedX / S.imageWidth * 100) + '%';
  g.style.top = (h.detectedY / S.imageHeight * 100) + '%';
}

function addHole(x, y) {
  const h = {x: x, y: y, ring: 0, innerTen: false, distanceMm: null,
      detectedRing: null, detectedInnerTen: null, detectedX: null, detectedY: null};
  h.distanceMm = distanceMm(h);
  const i = S.holes.push(h) - 1;
  const tr = document.getElementById('row').content.firstElementChild.cloneNode(true);
  tr.dataset.i = i;
  tb.appendChild(tr);
  if (placeable && x != null) {
    const m = document.createElement('div');
    m.className = 'hit';
    m.dataset.i = i;
    // Just the score text (refresh rewrites it), as on the server-rendered markers.
    const s = document.createElement('span');
    s.className = 'sc';
    m.append(s);
    shot.appendChild(m);
  }
  refresh(i);
  save();
}

tbl.addEventListener('change', e => {
  const s = e.target.closest('select.manual');
  if (!s) return;
  const i = s.closest('tr').dataset.i, h = S.holes[i];
  // Empty means "no override": fall back to the detected score, which is the only way the option exists.
  const v = s.value === '' ? sc(h.detectedRing, h.detectedInnerTen === true) : s.value;
  h.innerTen = v === 'X';
  h.ring = h.innerTen ? 10 : Number(v);
  refresh(i);
  save();
});

// Deleting flags the hole; Undo restores in reverse order. The stack lives in this page only — a reload
// starts over with nothing to undo. A removed detection (a false positive, saved as deleted) stays in view as
// the server draws a deleted hole: row struck through and marker crossed out, both purple. A removed
// hand-placed hole is not saved at all, so it just disappears.
const undone = [], undo = document.getElementById('undo');
const setRemoved = (i, removed) => {
  const h = S.holes[i], tr = tb.querySelector('tr[data-i="' + i + '"]'), m = mark(i);
  h.removed = removed;
  const detected = h.detectedRing != null;
  tr.hidden = removed && !detected;
  tr.classList.toggle('gone', removed && detected);
  tr.querySelectorAll('select,button:not(.rev)').forEach(c => c.disabled = removed);
  const rv = tr.querySelector('.rev');
  if (rv && removed) rv.disabled = false;
  if (m) {
    m.hidden = removed && !detected;
    m.classList.toggle('gone', removed && detected);
    if (removed) m.style.borderColor = m.style.color = '$DELETED_COLOR';
  }
  if (!removed) refresh(i);
  ghost(i);
  undo.disabled = undone.length === 0;
  total();
  save();
};
tbl.addEventListener('click', e => {
  if (!e.target.classList.contains('del')) return;
  const i = e.target.closest('tr').dataset.i;
  undone.push(i);
  setRemoved(i, true);
});
undo.onclick = () => { if (undone.length) setRemoved(undone.pop(), false); };

// Curate's Revert: the hole goes back to exactly what the detector found, its spot and score, not deleted, whoever
// changed it (the user in the app, or here). A deleted row was read-only, so the row is rebuilt as an editable one,
// with the empty "detected score" option chosen. Sent live, it replaces the stored deleted copy on the server.
function revert(i) {
  const h = S.holes[i];
  if (h.detectedRing == null) return;
  if (h.detectedX != null && h.detectedY != null) { h.x = h.detectedX; h.y = h.detectedY; }
  h.ring = h.detectedRing;
  h.innerTen = h.detectedInnerTen === true;
  const d = distanceMm(h);
  if (d != null) h.distanceMm = d;
  h.deleted = false;
  h.removed = false;
  for (let k = undone.length - 1; k >= 0; k--) if (String(undone[k]) === String(i)) undone.splice(k, 1);
  undo.disabled = undone.length === 0;
  const tr = document.getElementById('row').content.firstElementChild.cloneNode(true);
  tr.dataset.i = i;
  const s = tr.querySelector('select.manual');
  s.insertBefore(new Option('', ''), s.firstChild);
  s.value = '';
  tr.cells[3].textContent = sc(h.detectedRing, h.detectedInnerTen === true);
  const rv = document.createElement('button');
  rv.className = 'rev';
  rv.title = "Back to the detector's spot and score";
  rv.textContent = 'Revert';
  tr.cells[7].append(' ', rv);
  tb.querySelector('tr[data-i="' + i + '"]').replaceWith(tr);
  const m = mark(i);
  if (m) { m.hidden = false; m.classList.remove('gone'); }
  refresh(i);
  save();
}
tbl.addEventListener('click', e => {
  if (e.target.classList.contains('rev')) revert(e.target.closest('tr').dataset.i);
});

// Pointing at a hole's row lights up its marker on the photo, and pointing at a marker lights up its row.
function highlight(i) {
  document.querySelectorAll('.hl').forEach(el => el.classList.remove('hl'));
  if (i == null || i < 0) return;
  document.querySelectorAll('tr[data-i="' + i + '"], .hit[data-i="' + i + '"]').forEach(el => el.classList.add('hl'));
}
document.addEventListener('mouseover', e => {
  const t = e.target.closest && e.target.closest('tr[data-i], .hit[data-i]');
  highlight(t ? Number(t.dataset.i) : null);
});

if (placeable) {
  let drag = null, grip = null, swallow = false, down = null;
  // Embedded (curate), the photo takes whatever width the table leaves; the table's x/y/distance cells change width
  // while a hole or the ring is dragged, so the photo resized under the pointer, which moved the hole again: it shook.
  // The table column keeps its width for the length of a drag.
  const left = document.querySelector('.cols.embed>.left');
  const lockLeft = on => { if (left) left.style.width = on ? left.getBoundingClientRect().width + 'px' : ''; };
  const at = e => {
    const r = img.getBoundingClientRect();
    return [Math.round((e.clientX - r.left) / r.width * S.imageWidth),
            Math.round((e.clientY - r.top) / r.height * S.imageHeight)];
  };
  shot.addEventListener('pointerdown', e => {
    down = [e.clientX, e.clientY];
    // A ring handle, or Shift anywhere (the whole ring), comes before the holes.
    const hd = e.target.closest('.handle');
    if (hd || (e.shiftKey && e.button === 0 && !e.target.closest('.hit'))) {
      e.preventDefault();
      shot.setPointerCapture(e.pointerId);
      lockLeft(true);
      grip = {kind: hd ? hd.dataset.h : 'all', from: at(e), start: D, follow: followers(), moved: false};
      return;
    }
    const m = e.target.closest('.hit');
    if (!m || m.classList.contains('gone')) return;
    e.preventDefault();
    m.setPointerCapture(e.pointerId);
    lockLeft(true);
    drag = m;
  });
  shot.addEventListener('pointermove', e => {
    if (grip) { moveGrip(grip, at(e)); return; }
    if (!drag) return;
    const i = drag.dataset.i, h = S.holes[i], p = at(e);
    // Back within a tenth of the marker (at least 2.4 px on screen) of where the detector put it: snap onto that
    // exact spot, so the hole is the detector's own again, no longer "moved", with no ghost and its own colour.
    // (Was a quarter / 6 px; cut to 40% so a small deliberate nudge is not pulled back.)
    if (h.detectedX != null && h.detectedY != null) {
      const perPx = S.imageWidth / img.getBoundingClientRect().width;
      const snap = Math.max(2.4, drag.getBoundingClientRect().width / 10) * perPx;
      if (Math.hypot(p[0] - h.detectedX, p[1] - h.detectedY) <= snap) { p[0] = h.detectedX; p[1] = h.detectedY; }
    }
    h.x = p[0];
    h.y = p[1];
    h.distanceMm = distanceMm(h);   // null without geometry: nothing left to measure against
    refresh(i);
  });
  const endDrag = () => {
    lockLeft(false);
    if (grip) { if (grip.moved) { save(); swallow = true; } grip = null; return; }
    if (drag) save();
    drag = null;
  };
  shot.addEventListener('pointerup', endDrag);
  // A lost capture (Esc, a window switch) ends the drag too, so the column is never left locked.
  shot.addEventListener('lostpointercapture', () => { if (drag || grip) endDrag(); });
  // A click that is not on a marker drops a new hole there; a drag ends on its own marker, so it is skipped.
  shot.addEventListener('click', e => {
    // A Shift-drag of the ring ends in a click on the photo: that is no new hole.
    if (swallow) { swallow = false; return; }
    // Nor is a drag that missed every handle: only a click that stayed put adds a hole.
    if (down && Math.hypot(e.clientX - down[0], e.clientY - down[1]) > 5) return;
    if (e.target.closest('.hit,.handle') || RING_ONLY) return;
    const p = at(e);
    addHole(p[0], p[1]);
  });
}

// ---- The 6/7 ring and the centre by hand: the app's GeometryPlacer and vision TargetPlane, ported. ----
// D holds the four edge points (left, right, top, bottom: the target's (-100,0), (100,0), (0,-100), (0,100) mm)
// and the centre; the ring is the exact perspective image of the 100 mm circle through the four. A centre the scan
// read from the digits stays put; a placed-from-nothing one follows the points until it is dragged itself.
const R67 = 100;
let D = null, handles = [];
function mul3(a, b) {
  const o = [];
  for (let i = 0; i < 9; i++) { const r = Math.floor(i / 3), c = i % 3; o.push(a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]); }
  return o;
}
const tr3 = m => [m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]];
function inv3(m) {
  const c00 = m[4] * m[8] - m[5] * m[7], c01 = m[5] * m[6] - m[3] * m[8], c02 = m[3] * m[7] - m[4] * m[6];
  const det = m[0] * c00 + m[1] * c01 + m[2] * c02;
  return [c00 / det, (m[2] * m[7] - m[1] * m[8]) / det, (m[1] * m[5] - m[2] * m[4]) / det,
          c01 / det, (m[0] * m[8] - m[2] * m[6]) / det, (m[2] * m[3] - m[0] * m[5]) / det,
          c02 / det, (m[1] * m[6] - m[0] * m[7]) / det, (m[0] * m[4] - m[1] * m[3]) / det];
}
const ap3 = (m, x, y) => { const w = m[6] * x + m[7] * y + m[8]; return [(m[0] * x + m[1] * y + m[2]) / w, (m[3] * x + m[4] * y + m[5]) / w]; };
// Gaussian elimination with partial pivoting on the augmented rows a (n x n+1); null when singular.
function solve(a) {
  const n = a.length;
  let scale = 0;
  a.forEach(row => row.forEach(v => { scale = Math.max(scale, Math.abs(v)); }));
  for (let col = 0; col < n; col++) {
    let piv = col;
    for (let r = col + 1; r < n; r++) if (Math.abs(a[r][col]) > Math.abs(a[piv][col])) piv = r;
    if (Math.abs(a[piv][col]) <= scale * 1e-12) return null;
    const t = a[col]; a[col] = a[piv]; a[piv] = t;
    for (let r = 0; r < n; r++) {
      if (r === col) continue;
      const f = a[r][col] / a[col][col];
      for (let k = col; k <= n; k++) a[r][k] -= f * a[col][k];
    }
  }
  return a.map((row, i) => row[n] / row[i]);
}
// TargetPlane.fromCross: the photo-to-mm map through the four edge points; null when three are in a line.
function fromCross(xs, ys) {
  const tx = [-R67, R67, 0, 0], ty = [0, 0, -R67, R67], a = [];
  for (let i = 0; i < 4; i++) {
    a.push([xs[i], ys[i], 1, 0, 0, 0, -tx[i] * xs[i], -tx[i] * ys[i], tx[i]]);
    a.push([0, 0, 0, xs[i], ys[i], 1, -ty[i] * xs[i], -ty[i] * ys[i], ty[i]]);
  }
  const s = solve(a);
  return s ? s.slice(0, 8).concat([1]) : null;
}
// TargetPlane.of: the same map from a stored ring and centre (the centre's polar line is the vanishing line).
function planeOf(g) {
  if (!(g.ringSemiMajor > 0 && g.ringSemiMinor > 0)) return null;
  const c = Math.cos(g.ringRotationRad), s = Math.sin(g.ringRotationRad);
  const ia = 1 / (g.ringSemiMajor * g.ringSemiMajor), ib = 1 / (g.ringSemiMinor * g.ringSemiMinor);
  const a11 = c * c * ia + s * s * ib, a12 = c * s * (ia - ib), a22 = s * s * ia + c * c * ib;
  const mx = g.ringCx - g.centreX, my = g.ringCy - g.centreY;
  const amx = a11 * mx + a12 * my, amy = a12 * mx + a22 * my;
  const l1 = -amx, l2 = -amy, l3 = mx * amx + my * amy - 1;
  if (l3 > -1e-9) return null;
  const conic = [a11, a12, l1, a12, a22, l2, l1, l2, l3];
  const v1 = l1 / l3, v2 = l2 / l3;
  const p = [1, 0, 0, 0, 1, 0, v1, v2, 1], pInv = [1, 0, 0, 0, 1, 0, -v1, -v2, 1];
  const k = mul3(mul3(tr3(pInv), conic), pInv);
  const f = -k[8];
  if (f <= 0) return null;
  const ma = k[0] / f, mb = k[1] / f, mc = k[4] / f, det = ma * mc - mb * mb;
  if (ma <= 0 || det <= 0) return null;
  const sd = Math.sqrt(det), t = Math.sqrt(ma + mc + 2 * sd);
  const m0 = (ma + sd) / t, m1 = mb / t, m2 = (mc + sd) / t;
  const stretch = [R67 * m0, R67 * m1, 0, R67 * m1, R67 * m2, 0, 0, 0, 1];
  const shift = [1, 0, -g.centreX, 0, 1, -g.centreY, 0, 0, 1];
  return mul3(mul3(stretch, p), shift);
}
// ellipseOf: centre, semi-axes and tilt of a conic; null when it is no real ellipse.
function ellipseOf(k) {
  const a = k[0], b = (k[1] + k[3]) / 2, c = k[4], d = (k[2] + k[6]) / 2, e = (k[5] + k[7]) / 2;
  const det = a * c - b * b;
  if (det <= 0) return null;
  const mx = (-d * c + b * e) / det, my = (-a * e + b * d) / det;
  const g = -(k[8] + d * mx + e * my);
  if (g <= 0) return null;
  const mid = (a + c) / 2, spread = Math.sqrt((a - c) * (a - c) / 4 + b * b);
  const big = (mid + spread) / g, small = (mid - spread) / g;
  if (small <= 0) return null;
  return {cx: mx, cy: my, a: 1 / Math.sqrt(small), b: 1 / Math.sqrt(big), rot: Math.atan2(2 * b, a - c) / 2 + Math.PI / 2};
}
const circleOutline = (h, r) => ellipseOf(mul3(mul3(tr3(h), [1, 0, 0, 0, 1, 0, 0, 0, -r * r]), h));

// scoreAt in the app: edge gauging with the caliber's hole, rings every 25 mm, inner X within 12.5 mm.
function holeRadiusMm() {
  const c = document.getElementById('caliber').value.trim();
  if (c === '' || c === '-') return 0;
  const t = shot.dataset.cal ? JSON.parse(shot.dataset.cal) : {};
  return (t[c] || Number(shot.dataset.dflt || 7.92)) / 2;
}
function scoreAt(d) {
  const edge = Math.max(0, d - holeRadiusMm());
  let ring = 0;
  for (let k = 1; k <= 10; k++) if (edge <= 25 * k) { ring = 11 - k; break; }
  return [ring, edge <= 12.5];
}
// The holes that follow a ring move: those whose score is what the ring says now, and unscored zeros
// (never a detection zeroed by hand: that is a false positive kept for training).
function followers() {
  const out = [];
  S.holes.forEach((h, i) => {
    if (!h || h.deleted || h.removed || h.x == null) return;
    let same = false;
    if (S.geometry) { const d = distanceMm(h); if (d != null) { const s = scoreAt(d); same = s[0] === h.ring && s[1] === h.innerTen; } }
    if (same || (h.ring === 0 && !h.innerTen && (h.detectedRing == null || h.detectedRing === 0))) out.push(i);
  });
  return out;
}
function rescore(i) {
  const h = S.holes[i];
  if (h.distanceMm == null) return;
  const s = scoreAt(h.distanceMm);
  h.ring = s[0];
  h.innerTen = s[1];
  const sel = tb.querySelector('tr[data-i="' + i + '"] select.manual');
  if (sel) sel.value = h.detectedRing != null && h.ring === h.detectedRing && h.innerTen === (h.detectedInnerTen === true) ? '' : sc(h.ring, h.innerTen);
}

function initRing() {
  const W = S.imageWidth, H = S.imageHeight, g = S.geometry, h = g && planeOf(g);
  if (h) {
    const hi = inv3(h), p = [[-R67, 0], [R67, 0], [0, -R67], [0, R67]].map(q => ap3(hi, q[0], q[1]));
    D = {xs: p.map(q => q[0]), ys: p.map(q => q[1]), cx: g.centreX, cy: g.centreY, fixed: true};
  } else {
    // No ring stored: a circle at the live guide's size (35% of the short side) in the middle, as in the app.
    const r = g ? g.ringSemiMajor : 0.35 * Math.min(W, H), cx = g ? g.centreX : W / 2, cy = g ? g.centreY : H / 2;
    D = {xs: [cx - r, cx + r, cx, cx], ys: [cy, cy, cy - r, cy + r], cx: cx, cy: cy, fixed: !!g};
  }
  handles = ['m0', 'm1', 'm2', 'm3', '0', '1', '2', '3', 'c'].map(k => {
    const el = document.createElement('div');
    el.className = 'handle ' + (k === 'c' ? 'centre' : k[0] === 'm' ? 'mid' : 'edge');
    el.dataset.h = k;
    el.title = k === 'c' ? 'centre' : k[0] === 'm' ? 'moves its edge dot twice as far, the centre stays'
                                                    : 'edge of the black (6/7)';
    shot.appendChild(el);
    return el;
  });
  drawRing();
}
function drawRing() {
  const W = S.imageWidth, H = S.imageHeight;
  let svg = shot.querySelector('svg.geom');
  if (!svg) {
    svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', 'geom');
    svg.setAttribute('preserveAspectRatio', 'none');
    shot.insertBefore(svg, img.nextSibling);
  }
  svg.setAttribute('viewBox', '0 0 ' + W + ' ' + H);
  // The rings inside the black come from the same map the scoring uses, so line and score agree.
  const h = S.geometry ? planeOf(S.geometry) : fromCross(D.xs, D.ys);
  let out = '';
  if (h) [R67, 75, 50, 25].forEach(mm => {
    const e = circleOutline(h, mm);
    if (!e) return;
    const cls = (S.geometry ? '' : 'draft ') + (mm === R67 ? '' : 'inner');
    out += '<ellipse class="' + cls + '" cx="' + e.cx + '" cy="' + e.cy + '" rx="' + e.a + '" ry="' + e.b +
        '" transform="rotate(' + (e.rot * 180 / Math.PI) + ' ' + e.cx + ' ' + e.cy + ')"/>';
  });
  // The two diameters the points sit on: they should run through the digit rows.
  out += '<path class="axis" d="M' + D.xs[0] + ' ' + D.ys[0] + 'L' + D.xs[1] + ' ' + D.ys[1] +
      'M' + D.xs[2] + ' ' + D.ys[2] + 'L' + D.xs[3] + ' ' + D.ys[3] + '"/>';
  svg.innerHTML = out;
  handles.forEach(el => {
    const k = el.dataset.h, m = k[0] === 'm', i = Number(m ? k.slice(1) : k);
    const x = k === 'c' ? D.cx : m ? (D.cx + D.xs[i]) / 2 : D.xs[i];
    const y = k === 'c' ? D.cy : m ? (D.cy + D.ys[i]) / 2 : D.ys[i];
    el.style.left = (x / W * 100) + '%';
    el.style.top = (y / H * 100) + '%';
  });
}
// The new draft, when its four points make a ring: geometry, hole sizes, distances and followers' scores follow.
function setDraft(d, follow) {
  const h = fromCross(d.xs, d.ys), e = h && circleOutline(h, R67);
  if (!e) return false;
  if (!d.fixed) { const c = ap3(inv3(h), 0, 0); d.cx = c[0]; d.cy = c[1]; }
  D = d;
  S.geometry = {centreX: D.cx, centreY: D.cy, ringCx: e.cx, ringCy: e.cy,
                ringSemiMajor: e.a, ringSemiMinor: e.b, ringRotationRad: e.rot};
  shot.dataset.pctmm = String(e.a / R67 / S.imageWidth * 100);
  holeSize();
  S.holes.forEach((hole, i) => {
    if (!hole || hole.deleted || hole.x == null) return;
    hole.distanceMm = distanceMm(hole);
    if (follow.indexOf(i) >= 0) rescore(i);
    refresh(i);
  });
  drawRing();
  return true;
}
// A point or the centre moves with the pointer's motion from where the drag began; 'all' shifts everything.
function moveGrip(grip, p) {
  const s = grip.start, dx = p[0] - grip.from[0], dy = p[1] - grip.from[1];
  const cx = v => Math.min(S.imageWidth, Math.max(0, v)), cy = v => Math.min(S.imageHeight, Math.max(0, v));
  const d = {xs: s.xs.slice(), ys: s.ys.slice(), cx: s.cx, cy: s.cy, fixed: s.fixed};
  if (grip.kind === 'c') { d.cx = cx(s.cx + dx); d.cy = cy(s.cy + dy); d.fixed = true; }
  else if (grip.kind === 'all') { d.xs = d.xs.map(x => x + dx); d.ys = d.ys.map(y => y + dy); d.cx += dx; d.cy += dy; }
  // A midpoint: its edge point moves twice the pointer's motion, unclamped (it may leave the photo), centre held.
  else if (grip.kind[0] === 'm') { const k = Number(grip.kind.slice(1)); d.xs[k] = s.xs[k] + 2 * dx; d.ys[k] = s.ys[k] + 2 * dy; d.fixed = true; }
  else { const k = Number(grip.kind); d.xs[k] = cx(s.xs[k] + dx); d.ys[k] = cy(s.ys[k] + dy); }
  if (setDraft(d, grip.follow)) grip.moved = true;
}
// Here, not in the pointer block above: the helpers are consts, so they exist only from this line on.
if (placeable) initRing();

const add = document.getElementById('add');
if (add) add.onclick = () => addHole(null, null);

// Every edit saves at once — there is no Save button. The state stays local, so no reload afterwards.
// Each PUT waits for the one before it: two in flight could land out of order and leave the older state stored.
document.getElementById('caliber').onchange = () => { holeSize(); save(); };
// The markers are the new caliber's hole (holeSizeAttrs on the server).
function holeSize() {
  if (!shot || !shot.dataset.pctmm) return;
  const d = JSON.parse(shot.dataset.cal)[document.getElementById('caliber').value.trim()];
  shot.style.setProperty('--hole', (d || Number(shot.dataset.dflt)) * Number(shot.dataset.pctmm) + '%');
}
document.getElementById('tag').onchange = () => save();
let queue = Promise.resolve();
// For /admin/curate: a verdict waits until the edits made in this frame are stored.
window.editorIdle = () => queue;
function save() {
  const msg = document.getElementById('msg');
  // Ring mode: the outer page's Save stores the ring; here a move only says it is not stored yet.
  if (RING_ONLY) { msg.textContent = 'moved, not saved'; window.ringDirty = true; return; }
  msg.textContent = 'saving...';
  // Snapshotted now, not when the PUT finally goes: it is this edit's state.
  const body = JSON.stringify({timestamp: S.timestamp, caliber: document.getElementById('caliber').value,
                          geometry: S.geometry,
                          tag: document.getElementById('tag').value,
                          // Removed rows are flagged (Undo brings them back); a positionless hole nobody gave a score is an "Add hole" left behind;
                          // the app's soft-deleted holes stay in the database on their own and must not be re-sent.
                          holes: S.holes.filter(h => h && !h.deleted &&
                                                     !(h.x == null && h.detectedRing == null && h.ring === 0))
                                         // A removed detection goes along flagged deleted: a false positive for training.
                                         // A removed hand-placed hole just goes.
                                         .filter(h => !h.removed || h.detectedRing != null)
                                         // `removed` is this page's own flag and never goes to the server (it rejects unknown keys),
                                         // also not as `removed: false` on a hole whose delete was undone.
                                         .map(h => Object.assign({}, h, h.removed ? {deleted: true, removed: undefined} : {removed: undefined}))});
  queue = queue.then(() => fetch(PUT_URL, {
    method: 'PUT',
    credentials: 'include',
    headers: {'Content-Type': 'application/json', 'X-Admin': '1'},
    body: body
  }).then(r => r.status === 204 ? msg.textContent = 'saved'
                                : r.text().then(t => msg.textContent = r.status + ' ' + t),
          e => msg.textContent = e));
}

// In curate's training mode: forget the training copy (after any save in flight) and show the user's version.
const reset = document.getElementById('reset');
if (reset) reset.onclick = () => {
  if (!confirm('Drop the training edits of series ' + S.id + ' and use the user\'s version?')) return;
  queue.then(() => fetch(PUT_URL, {method: 'DELETE', credentials: 'include', headers: {'X-Admin': '1'}}))
    .then(r => r.status === 204 ? location.reload()
                                : r.text().then(t => document.getElementById('msg').textContent = r.status + ' ' + t),
          e => document.getElementById('msg').textContent = e);
};

const del = document.getElementById('delete');
if (del) del.onclick = () => {
  if (!confirm('Delete series ' + S.id + '?')) return;
  const msg = document.getElementById('msg');
  msg.textContent = 'deleting...';
  fetch(location.pathname, {method: 'DELETE', credentials: 'include', headers: {'X-Admin': '1'}})
    .then(r => r.status === 204 ? location.href = '/admin/users/' + del.dataset.user
                                : r.text().then(t => msg.textContent = r.status + ' ' + t),
          e => msg.textContent = e);
};
"""

/**
 * Wheel zoom on the series photo, around the cursor (1x..12x); dragging the photo itself pans while zoomed.
 * The page opens zoomed so the live holes fill the box with a 5% margin.
 * A drag that moved swallows its click, so panning never drops a hole; markers still drag as before
 * (the editor's `at()` reads the transformed rect, so positions stay exact). No dollar sign: Kotlin would eat it.
 */
private const val ZOOM_JS = """
(() => {
  const box = document.querySelector('.zoom'), shot = box && box.querySelector('.shot');
  if (!shot) return;
  let z = 1, tx = 0, ty = 0, pan = null, moved = false;
  function apply() {
    const w = shot.offsetWidth, h = shot.offsetHeight;
    z = Math.min(12, Math.max(1, z));
    // Keep the photo covering the box: no empty margin at any zoom.
    tx = Math.min(0, Math.max(w - w * z, tx));
    ty = Math.min(0, Math.max(h - h * z, ty));
    shot.style.transform = z === 1 ? '' : 'translate(' + tx + 'px,' + ty + 'px) scale(' + z + ')';
    shot.style.setProperty('--iz', String(1 / z));
    box.style.cursor = z > 1 ? 'grab' : '';
  }
  box.addEventListener('wheel', e => {
    e.preventDefault();
    const r = box.getBoundingClientRect(), px = e.clientX - r.left, py = e.clientY - r.top;
    const cx = (px - tx) / z, cy = (py - ty) / z;
    z *= Math.exp(-e.deltaY * (e.deltaMode === 1 ? 0.05 : 0.0015));
    z = Math.min(12, Math.max(1, z));
    tx = px - cx * z;
    ty = py - cy * z;
    apply();
  }, {passive: false});
  box.addEventListener('pointerdown', e => {
    moved = false;
    if (z === 1 || e.button !== 0 || e.shiftKey || e.target.closest('.hit,.handle')) return;
    pan = {x: e.clientX, y: e.clientY, tx: tx, ty: ty, id: e.pointerId};
  });
  window.addEventListener('pointermove', e => {
    if (!pan || e.pointerId !== pan.id) return;
    const dx = e.clientX - pan.x, dy = e.clientY - pan.y;
    if (!moved && Math.abs(dx) + Math.abs(dy) < 5) return;
    moved = true;
    box.classList.add('panning');
    tx = pan.tx + dx;
    ty = pan.ty + dy;
    apply();
  });
  window.addEventListener('pointerup', () => { pan = null; box.classList.remove('panning'); });
  // Capture phase: runs before the editor's click-to-add on .shot.
  box.addEventListener('click', e => { if (moved) { e.stopPropagation(); moved = false; } }, true);
  // Zoomed in, the image's own drag would start a browser image drag instead of a pan.
  box.addEventListener('dragstart', e => e.preventDefault());
  // The box can still change size after the first fit (the curate frame's panels settle late). Until the user zooms or
  // pans, fit again; after that keep the same view, its offsets scaled with the box.
  let touched = false, lastW = 0;
  box.addEventListener('wheel', () => touched = true, {passive: true});
  // Grabbing a hole or a ring handle counts too: a refit fits the holes, the dragged one included, so a refit while it
  // moved (the box resizing as the table's cells changed) shifted the photo under the pointer and the hole with it.
  box.addEventListener('pointerdown', e => {
    if (e.button === 0 && (e.target.closest('.hit,.handle') || z > 1)) touched = true;
  });
  new ResizeObserver(() => {
    const w = shot.offsetWidth;
    if (!w || w === lastW) return;
    if (!touched) fit();
    else if (lastW) { tx *= w / lastW; ty *= w / lastW; apply(); }
    lastW = w;
  }).observe(box);
  // Open zoomed onto the holes: the live (not removed) markers' outer edges, with 5% of the box free on every
  // side. Clamped to 1x..12x, and apply() keeps the photo covering the box, so a hole by the photo's edge
  // stays in view with less margin on that side.
  function fit() {
    const w = shot.offsetWidth, h = shot.offsetHeight;
    const hits = [...shot.querySelectorAll('.hit:not(.gone)')];
    if (!w || !h || !hits.length) return;
    let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
    hits.forEach(m => {
      const x = parseFloat(m.style.left) / 100 * w, y = parseFloat(m.style.top) / 100 * h, r = m.offsetWidth / 2;
      x0 = Math.min(x0, x - r); x1 = Math.max(x1, x + r);
      y0 = Math.min(y0, y - r); y1 = Math.max(y1, y + r);
    });
    z = Math.min(0.9 * w / Math.max(1, x1 - x0), 0.9 * h / Math.max(1, y1 - y0));
    z = Math.min(12, Math.max(1, z));
    tx = w / 2 - (x0 + x1) / 2 * z;
    ty = h / 2 - (y0 + y1) / 2 * z;
    apply();
  }
  const img = shot.querySelector('img');
  if (img && !img.complete) img.addEventListener('load', fit, {once: true}); else fit();
})();
"""

/**
 * The user page's one write. `MSG` is the are-you-sure text, server-rendered above this (a `const val`
 * cannot interpolate); there is nothing to reload into afterwards, so it goes back to the list.
 */
private const val DELETE_USER_JS = """
document.getElementById('delete-user').onclick = () => {
  if (!confirm(MSG)) return;
  const msg = document.getElementById('msg');
  msg.textContent = 'deleting...';
  fetch(location.pathname, {method: 'DELETE', credentials: 'include', headers: {'X-Admin': '1'}})
    .then(r => r.status === 204 ? location.href = '/admin'
                                : r.text().then(t => msg.textContent = r.status + ' ' + t),
          e => msg.textContent = e);
};
"""

/** A deleted series' page has no editor, only this: restore, then reload into the live editor. */
private const val RESTORE_JS = """
document.getElementById('restore').onclick = () => {
  const msg = document.getElementById('msg');
  msg.textContent = 'restoring...';
  fetch(location.pathname + '/restore', {method: 'POST', credentials: 'include', headers: {'X-Admin': '1'}})
    .then(r => r.status === 204 ? location.reload()
                                : r.text().then(t => msg.textContent = r.status + ' ' + t),
          e => msg.textContent = e);
};
"""

/**
 * The users page's sort and filter, all in the browser (a handful of users). A header click sorts on that column,
 * again reverses; numbers compare as numbers. Rows only move or hide, so their onclick links keep working.
 * The "hide users with 0 series" checkbox stacks on the column filters and is remembered in localStorage, and so
 * is the last sort (by column name, so a column added later does not shift it), reapplied on load.
 */
private const val USERS_JS = """
const t = document.getElementById('users'), tb = t.tBodies[0], heads = t.tHead.rows[0].cells;
const inputs = Array.from(t.tHead.querySelectorAll('input'));
const text = (r, c) => r.cells[c].textContent.trim();
let col = -1, dir = 1;
const sortBy = (c, d) => {
  col = c; dir = d;
  Array.from(heads).forEach(o => o.removeAttribute('data-sort'));
  heads[c].dataset.sort = dir > 0 ? 'asc' : 'desc';
  Array.from(tb.rows).sort((a, b) => {
    const x = text(a, c), y = text(b, c);
    const n = x !== '' && y !== '' && !isNaN(x) && !isNaN(y);
    return dir * (n ? x - y : x.localeCompare(y));
  }).forEach(r => tb.appendChild(r));
};
const headName = h => h.textContent.trim();
Array.from(heads).forEach((h, c) => h.onclick = () => {
  sortBy(c, col === c ? -dir : 1);
  try { localStorage.usersSort = JSON.stringify({ name: headName(h), dir }) } catch (e) {}
});
try {
  const s = JSON.parse(localStorage.usersSort || 'null'), c = s ? Array.from(heads).findIndex(h => headName(h) === s.name) : -1;
  if (c >= 0) sortBy(c, s.dir < 0 ? -1 : 1);
} catch (e) {}
const hide = document.getElementById('hide-empty'), sc = Array.from(heads).findIndex(h => h.textContent === 'series');
const apply = () => {
  const f = inputs.map(i => i.value.trim().toLowerCase());
  Array.from(tb.rows).forEach(r =>
    r.hidden = !f.every((v, c) => !v || text(r, c).toLowerCase().includes(v))
      || (hide.checked && text(r, sc) === '0'));
};
t.tHead.addEventListener('input', apply);
hide.onchange = () => { try { localStorage.hideEmpty = hide.checked ? '1' : '' } catch (e) {} apply(); };
try { hide.checked = localStorage.hideEmpty === '1' } catch (e) {}
apply();
"""

/**
 * The curate editor draws every line, circle and knob outline 2 px wide on screen at any zoom: the hole rings
 * (and ghosts), the deleted holes' cross, the 6/7 ring, the inner rings, the axes, the centre cross and the ring handles.
 * No hole letters: pointing at a row or a marker highlights the other (the editor's `highlight`).
 */
private const val CURATE_LINE_CSS = """
html{scrollbar-gutter:stable}
.hit::before,.ghost::before{--rw:calc(2px * var(--iz,1))}
.hit.gone::after{--xw:calc(1px * var(--iz,1))}
.cols.embed .geom *{stroke-width:2}
.handle.mid{background:radial-gradient(circle,transparent 0 5px,#ffb74d 5px 7px,rgba(0,0,0,.55) 7px 8px,transparent 8px)}
.handle.centre::before{top:14px;height:2px}
.handle.centre::after{left:14px;width:2px}
"""

/** Curate's approved/rejected list: styled in the curate page (no series open) and in the embedded editor (its usual home). */
private const val CURATE_LIST_CSS = """
#side{width:240px;max-height:calc(100vh - 130px);overflow:auto;border:1px solid #35402c}
#curate-slot #side{width:auto;max-width:420px;max-height:45vh;margin-top:12px}
#counts{padding:6px 8px;background:#1c2416;position:sticky;top:0}
#history{list-style:none;margin:0;padding:0}
#history li{padding:4px 8px;cursor:pointer;border-top:1px solid #35402c;white-space:nowrap}
#history li:hover,#history li.active{background:#2a3622}
#history li.approved b{color:#9ccc65}
#history li.rejected b{color:#e57373}
#history li.gone{text-decoration:line-through}
"""

/**
 * The curate page's frame: the verdict buttons beside the title, the overlay transparency slider under it, then the
 * embedded editor. The verdict list lives in the editor, under Undo delete; with no series open it docks on the left.
 */
private const val CURATE_BODY = """<style>$CURATE_LIST_CSS
body>h1{display:inline-block;margin:0 16px 8px 0;vertical-align:middle}
.bar{display:inline-flex;gap:8px;align-items:center;flex-wrap:wrap;vertical-align:middle;margin-bottom:8px}
.ovrow{display:flex;gap:8px;align-items:center;margin-bottom:6px}
.ovrow input[type=range]{width:200px}
.curate{display:flex;gap:16px;align-items:flex-start;margin-top:8px}
.curate main{flex:1;min-width:0}
#approve{border-color:#9ccc65;color:#9ccc65}
#reject{border-color:#e57373;color:#e57373}
#frame{display:block;width:100%;height:calc(100vh - 150px);border:1px solid #35402c;background:#12160f}
kbd{border:1px solid #35402c;border-radius:3px;padding:0 4px;font-size:12px}
</style><div class="bar"><button id="approve">Approve <kbd>A</kbd></button><button id="reject">Reject <kbd>R</kbd></button>
<button id="skip">Skip <kbd>S</kbd></button><span id="current"></span><span id="remaining"></span><span id="cmsg"></span></div>
<label class="ovrow">Overlay transparency <input type="range" id="ov" min="0" max="100" step="5" value="0"><span id="ovv">0%</span></label>
<label class="ovrow"><input type="checkbox" id="corr"> Only series with moved or deleted holes</label>
<div><a href="/admin">&larr; users</a> &middot; <a href="/admin/training-exports">training exports</a></div>
<div class="curate"><aside id="dock"><div id="side"><div id="counts"></div><ul id="history"></ul></div></aside><main>
<p id="none" hidden>Every series with a photo has a verdict or was skipped<span id="nonecorr" hidden> among those with moved or deleted holes</span>. Pick one on the left to change its verdict.</p>
<iframe id="frame" title="series editor"></iframe></main></div>"""

/**
 * The training-exports page: a "New export" button makes the batch (POST, X-Admin) and then downloads it; the page
 * reloads so the table shows it. No dollar sign anywhere: Kotlin would eat it.
 */
private const val EXPORTS_JS = """
const xmsg = document.getElementById('xmsg');
let exporting = false;
document.querySelectorAll('button[data-q]').forEach(b => b.onclick = () => {
  if (exporting) return;
  exporting = true;
  xmsg.textContent = '· exporting...';
  const q = b.dataset.q;
  fetch('/admin/training-exports' + (q ? '?' + q : ''), {method: 'POST', credentials: 'include', headers: {'X-Admin': '1'}})
    .then(r => { if (!r.ok) return r.text().then(t => { throw new Error(r.status + ' ' + t); }); return r.json(); })
    .then(j => {
      if (j.id == null) { xmsg.textContent = '· nothing new to export'; exporting = false; return; }
      xmsg.textContent = '· batch ' + j.id + ': ' + j.count + ' series, downloading';
      location.href = '/admin/training-exports/' + j.id + '.zip';
      setTimeout(() => location.reload(), 1500);
    })
    .catch(e => { xmsg.textContent = '· ' + (e.message || e); exporting = false; });
});
"""

/**
 * The curate page. Edits happen in the embedded editor and save as usual; a verdict waits for them
 * (`editorIdle`), stores the status and moves on to a fresh random series. No dollar sign anywhere: Kotlin would eat it.
 */
private const val CURATE_JS = """
const frame = document.getElementById('frame'), hist = document.getElementById('history');
const cur = document.getElementById('current'), msg = document.getElementById('cmsg');
// The list moves between documents (into the editor frame, back to the dock), so keep the nodes, not ids.
const side = document.getElementById('side'), counts = document.getElementById('counts'), dock = document.getElementById('dock');
const ov = document.getElementById('ov'), ovv = document.getElementById('ovv');
const get = url => fetch(url, {credentials: 'include'}).then(r => { if (!r.ok) throw new Error(r.status + ' ' + url); return r.json(); });
const fail = e => msg.textContent = '· ' + (e.message || e);
let current = null, busy = false;

function show(id, status) {
  current = id;
  history.replaceState(null, '', id == null ? location.pathname : '?id=' + id);
  frame.hidden = id == null;
  document.getElementById('none').hidden = id != null;
  frame.src = id == null ? 'about:blank' : '/admin/series/' + id + '?embed=1&training=1';
  cur.textContent = id == null ? '' : 'Series #' + id + ' — ' + (status || 'not reviewed');
  document.getElementById('approve').disabled = id == null;
  document.getElementById('reject').disabled = id == null;
  // Skip is for the random pick; a series opened from the list is left with Approve/Reject or another click.
  document.getElementById('skip').disabled = id == null || status != null;
  markActive();
}

// The counts box: approved and rejected from the history, unclassified from /next (every series, whatever the filter).
let approvedN = 0, rejectedN = 0, unclassifiedN = null, skippedN = 0;
function renderCounts() {
  counts.textContent = approvedN + ' approved, ' + rejectedN + ' rejected' +
    (unclassifiedN == null ? '' : ', ' + unclassifiedN + ' unclassified') + (skippedN ? ', ' + skippedN + ' skipped' : '');
}

function remaining(j) {
  document.getElementById('remaining').textContent = '· ' + j.remaining + ' left';
  unclassifiedN = j.unclassified;
  skippedN = j.skipped || 0;
  renderCounts();
}

// "Only series with moved or deleted holes": the random pick and the count come from that subset; remembered per browser.
const corr = document.getElementById('corr');
try { corr.checked = localStorage.curateCorrected === '1'; } catch (e) {}
function nextUrl(exclude) {
  const q = [];
  if (exclude != null) q.push('exclude=' + exclude);
  if (corr.checked) q.push('corrected=1');
  return '/admin/curate/next' + (q.length ? '?' + q.join('&') : '');
}
function applyCorr() { document.getElementById('nonecorr').hidden = !corr.checked; }
applyCorr();

function next(exclude) {
  return get(nextUrl(exclude)).then(j => { remaining(j); show(j.id, null); });
}

// A random pick is replaced by one from the new subset; a series opened from the list stays, only the count changes.
corr.onchange = () => {
  try { localStorage.curateCorrected = corr.checked ? '1' : '0'; } catch (e) {}
  applyCorr();
  const fromList = current != null && document.getElementById('skip').disabled;
  (fromList ? get(nextUrl()).then(remaining) : next()).catch(fail);
};

function loadHistory() {
  return get('/admin/curate/history').then(list => {
    hist.textContent = '';
    let ok = 0;
    list.forEach(c => {
      if (c.status === 'approved') ok++;
      const li = document.createElement('li');
      li.dataset.id = c.id;
      li.dataset.status = c.status;
      li.className = c.status + (c.deleted ? ' gone' : '');
      const b = document.createElement('b');
      b.textContent = c.status === 'approved' ? '✓ ' : '✗ ';
      li.append(b, '#' + c.id + '  ' + c.at);
      hist.appendChild(li);
    });
    approvedN = ok;
    rejectedN = list.length - ok;
    renderCounts();
    markActive();
  });
}

function markActive() {
  Array.from(hist.children).forEach(li => li.classList.toggle('active', li.dataset.id === String(current)));
}

// The editor's save queue: a verdict right after an edit must not race the PUT that stores it.
function idle() {
  try {
    const w = frame.contentWindow;
    return w && w.editorIdle ? w.editorIdle() : Promise.resolve();
  } catch (e) { return Promise.resolve(); }
}

function verdict(status) {
  if (current == null || busy) return;
  busy = true;
  const id = current;
  msg.textContent = '· saving...';
  idle().then(() => fetch('/admin/curate/' + id + '?status=' + status,
                          {method: 'POST', credentials: 'include', headers: {'X-Admin': '1'}}))
    .then(r => {
      if (r.status !== 204) return r.text().then(t => { throw new Error(r.status + ' ' + t); });
      msg.textContent = '· #' + id + ' ' + status;
      return Promise.all([loadHistory(), next()]);
    })
    .catch(fail)
    .finally(() => busy = false);
}

// Skip is for good: stored on the server, so the random pick never offers that series again.
function skip() {
  if (current == null || busy || document.getElementById('skip').disabled) return;
  busy = true;
  const id = current;
  idle().then(() => fetch('/admin/curate/' + id + '/skip', {method: 'POST', credentials: 'include', headers: {'X-Admin': '1'}}))
    .then(r => {
      if (r.status !== 204) return r.text().then(t => { throw new Error(r.status + ' ' + t); });
      msg.textContent = '· #' + id + ' skipped';
      return next(id);
    })
    .catch(fail)
    .finally(() => busy = false);
}

document.getElementById('approve').onclick = () => verdict('approved');
document.getElementById('reject').onclick = () => verdict('rejected');
document.getElementById('skip').onclick = skip;

// A, R and S anywhere on the page, the editor frame included, except while typing in one of its fields.
function onKey(e) {
  if (e.ctrlKey || e.metaKey || e.altKey || e.repeat) return;
  const t = e.target;
  if (t && t.closest && t.closest('input, select, textarea')) return;
  const k = e.key.toLowerCase();
  if (k === 'a') verdict('approved');
  else if (k === 'r') verdict('rejected');
  else if (k === 's') skip();
  else return;
  e.preventDefault();
}
document.addEventListener('keydown', onKey);
// A list row opens its series. Listened for on the documents, not the rows: a row's own handler is lost when
// the list moves into the frame's document.
function onListClick(e) {
  const li = e.target.closest && e.target.closest('#history li');
  if (li) show(Number(li.dataset.id), li.dataset.status);
}
document.addEventListener('click', onListClick);
// The transparency of everything drawn over the photo (the editor's --ov), 0 % = fully opaque; remembered per browser.
function applyOv() {
  ovv.textContent = ov.value + '%';
  try { frame.contentDocument.documentElement.style.setProperty('--ov', String(1 - ov.value / 100)); } catch (e) {}
}
try { if (localStorage.curateOv) ov.value = localStorage.curateOv; } catch (e) {}
ov.oninput = () => { try { localStorage.curateOv = ov.value; } catch (e) {} applyOv(); };
applyOv();

frame.addEventListener('load', () => {
  try { frame.contentDocument.addEventListener('keydown', onKey); frame.contentDocument.addEventListener('click', onListClick); } catch (e) {}
  applyOv();
  // The verdict list sits under the editor's Undo delete; with no editor (none left) it docks on the left.
  let slot = null;
  try { slot = frame.contentDocument.getElementById('curate-slot'); } catch (e) {}
  (slot || dock).appendChild(side);
  dock.hidden = !!slot;
  // The editor's Delete leaves for the user page: that series is gone, so go on to the next one.
  try {
    const path = frame.contentWindow.location.pathname;
    if (current != null && path.startsWith('/admin/') && !path.startsWith('/admin/series/')) loadHistory().then(() => next()).catch(fail);
  } catch (e) {}
});

const start = new URLSearchParams(location.search).get('id');
loadHistory().then(() => {
  if (start == null) return next();
  const li = hist.querySelector('li[data-id="' + Number(start) + '"]');
  show(Number(start), li ? li.dataset.status : null);
  return get(nextUrl()).then(remaining);
}).catch(fail);
"""

/** "android 1.18.0": the build that saved [s]; empty for series saved before builds were recorded. */
internal fun appLabel(s: Series): String = listOfNotNull(s.appPlatform, s.appVersion).joinToString(" ")
