package se.kjellstrand.markera.series

import se.kjellstrand.markera.diag.ErrorLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import se.kjellstrand.markera.series.db.MarkeraDb

/** The scanned frames on disk, one JPEG per series id, plus its list thumbnail. */
interface ImageCache {
    fun read(id: Long): ByteArray?
    fun write(id: Long, bytes: ByteArray)
    fun readThumb(id: Long): ByteArray?
    fun writeThumb(id: Long, bytes: ByteArray)
    /** Removes both the frame and its thumbnail. */
    fun delete(id: Long)
    fun clear()
}

/**
 * The local copy of the user's series: every screen reads
 * [series] from SQLite and never pages the backend, and [refresh] pulls only
 * what changed since the stored `updatedAt` stamp (tombstones included).
 *
 * Committed scans and photos are durable locally before HTTP. A failed read
 * keeps cached rows, and local work survives sign-out and account switches. Refreshes, sends and edits take turns ([netLock]).
 * A local save ([keepLocal], [dbLock] only) may land between the pages of a full load or between
 * drained sends; that is safe because a load only replaces the server cache, never `local_series`.
 */
class SeriesRepository(
    private val api: SeriesApi,
    db: MarkeraDb,
    private val images: ImageCache,
    private val session: BackendSessionRepository,
    private val localImages: ImageCache,
) : ClaimGate {
    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    private fun newClientId() = kotlin.uuid.Uuid.random().toString()
    /** SQLite commits only after the durable JPEG has been written. An interrupted write
     * can leave an orphan file, but never a committed row pointing at a partial JPEG. */
    suspend fun keepLocal(request: SeriesRequest, image: EncodedImage?, owner: Long? = null): Long =
        // Only the store lock: a send or refresh waiting on the network has released it ([offLock]),
        // so a local save never waits for an upload.
        dbLock.withLock {
            withContext(Dispatchers.Default) { keepLocalLocked(request, image, owner).also { reload() } }
        }

    /**
     * [keepLocal] for the signed-in user: the owner is read under [dbLock], which a sign-in's
     * [needsDecision] holds from its count through publishing the token, so the sign-in either
     * counts this row or owns it (#25). Returns the row's id and its stored owner.
     */
    suspend fun keepLocalForSignedIn(request: SeriesRequest, image: EncodedImage?): Pair<Long, Long?> =
        dbLock.withLock {
            withContext(Dispatchers.Default) {
                val id = keepLocalLocked(request, image, session.auth.value?.userId)
                reload()
                // A repeated save of the same clientId keeps the row's first owner.
                id to q.localById(id).executeAsOne().owner_user_id?.toLongOrNull()
            }
        }

    private fun keepLocalLocked(request: SeriesRequest, image: EncodedImage?, owner: Long?): Long {
        val req = if (request.clientId == null) request.copy(clientId = newClientId()) else request
        var id = 0L
        q.transaction {
            q.insertLocal(req.clientId!!, owner?.toString(), seriesJson.encodeToString(req),
                image?.width?.toLong(), image?.height?.toLong(), 0, req.timestamp)
            val row = q.localByClient(req.clientId).executeAsOne()
            id = row.local_id
            if (image != null && row.has_image == 0L) {
                localImages.write(id, image.bytes)
                q.localPhoto(image.width.toLong(), image.height.toLong(), id)
            }
        }
        return id
    }

    suspend fun send(localId: Long): Long = locked { sendLocked(localId) }
    /** A row gone since keepLocal was sent (and deleted) by a refresh draining meanwhile. */
    internal suspend fun acknowledged(localId: Long): Boolean = locked {
        q.localById(localId).executeAsOneOrNull()?.let { it.server_id != null } ?: true
    }
    suspend fun retry(localId: Long) { send(localId) }
    /** Detail may show the acknowledged server id while its photo is still refused. */
    suspend fun retrySeries(id: Long) = locked {
        val localId = if (id < 0) -id else q.selectLocal().executeAsList().first {
            it.server_id == id && it.owner_user_id == session.auth.value?.userId?.toString()
        }.local_id
        sendLocked(localId)
    }
    suspend fun deleteLocal(localId: Long) = locked { deleteLocalLocked(localId); reload() }

    private fun deleteLocalLocked(id: Long) {
        // A failed file removal leaves the row available for another Delete attempt.
        localImages.delete(id)
        q.removeLocal(id)
    }

    /** Transfer the entire offer before publishing auth. Process death after publication
     * therefore resumes this user's queue without asking for the same decision again. */
    /** Rows a sign-in as [userId] offers: unowned or another account's, but never one that
     * account's server already acknowledged (only its photo pending): that one waits for it. */
    private fun offeredLocked(userId: Long) = q.selectLocal().executeAsList()
        .filter { it.owner_user_id != userId.toString() && (it.server_id == null || it.owner_user_id == null) }

    /** With [ids], only those of the offer: the rows the dialog counted (#26). */
    suspend fun claimLocal(userId: Long, ids: Collection<Long>? = null) = locked {
        adoptLegacyLocked()
        val offered = offeredLocked(userId).filter { ids == null || it.local_id in ids }
        q.transaction {
            if (ids == null) q.claimOffered(userId.toString(), userId.toString())
            else offered.forEach { q.claimOfferedId(userId.toString(), it.local_id, userId.toString()) }
        }
        // Add is an explicit fresh upload to the new account. A refusal already
        // retried for the previous owner must not suppress that choice.
        refusedRetried.removeAll(offered.map { it.local_id }.toSet())
        reload()
    }
    suspend fun localCount(userId: Long): Int = locked {
        adoptLegacyLocked()
        offeredLocked(userId).size
    }
    /** The ids of [localCount]'s rows, so a decision acts on exactly what it counted (#26). */
    suspend fun offeredLocal(userId: Long): List<Long> = locked {
        adoptLegacyLocked()
        offeredLocked(userId).map { it.local_id }
    }
    /** With [ids], only those of the offer: a row saved after the dialog counted is never deleted unseen (#26). */
    suspend fun deleteOfferedLocal(userId: Long, ids: Collection<Long>? = null) = locked {
        adoptLegacyLocked()
        offeredLocked(userId).filter { ids == null || it.local_id in ids }.forEach { deleteLocalLocked(it.local_id) }
        reload()
    }
    suspend fun adoptLegacyOutbox() = locked { adoptLegacyLocked(); reload() }
    override suspend fun needsDecision(auth: BackendAuth, publish: suspend () -> Unit): Int = locked {
        adoptLegacyLocked()
        val count = offeredLocked(auth.userId).size
        // A held login is signed out. Do not expose the previous account's read cache
        // behind the dialog or after Stay/dismiss, even if sign-in began while signed in.
        // With nothing to decide, publish before letting go of the store: no local save can
        // land unowned between this count and the token becoming visible (#25).
        if (count > 0) wipe() else publish()
        reload()
        count
    }

    /** Legacy outbox rows that cannot be decoded: left in the table for inspection, reported once
     * and skipped for the rest of this process, so they never block refresh or sign-in. */
    private val corruptOutbox = mutableSetOf<Long>()

    private fun adoptLegacyLocked() {
        for (row in q.allOutbox().executeAsList()) {
            if (row.id in corruptOutbox) continue
            // Parsed before the transaction: a corrupt row is skipped, the others are adopted.
            // Only parse failures (SerializationException, NumberFormatException) count as corrupt;
            // a failed photo write still throws and leaves the row for the next attempt.
            val (old, owner) = try {
                seriesJson.decodeFromString<SeriesRequest>(row.request) to row.user_id.toLong()
            } catch (e: IllegalArgumentException) {
                corruptOutbox += row.id
                // Never the exception itself: its message can echo the row's JSON (free-text tag).
                ErrorLog.report("legacy-outbox-corrupt",
                    IllegalStateException("Legacy outbox row cannot be decoded (${e::class.simpleName})"),
                    mapOf("outboxId" to row.id.toString()))
                continue
            }
            q.transaction {
                // Older outbox rows may predate clientId. The server de-duplicates per user,
                // so a per-device row id could collide with another phone's: use a fresh one.
                // The row and outboxDone commit together, so a crash re-adopts from scratch.
                val req = if (old.clientId == null) old.copy(clientId = newClientId()) else old
                // The old drain skipped a photo without dimensions; 0x0 would only be refused.
                val photo = row.image?.let { bytes ->
                    val w = row.image_width?.toInt() ?: return@let null
                    val h = row.image_height?.toInt() ?: return@let null
                    EncodedImage(bytes, w, h)
                }
                val id = keepLocalLocked(req, photo, owner)
                if (row.series_id != null) q.localPosted(row.series_id, id)
                q.outboxDone(row.id)
            }
        }
    }

    private val refusedRetried = mutableSetOf<Long>()

    private suspend fun sendLocked(localId: Long): Long {
        val row = q.localById(localId).executeAsOneOrNull() ?: error("Local series no longer exists")
        check(row.owner_user_id != null && row.owner_user_id == session.auth.value?.userId?.toString()) {
            "Local series belongs to another account"
        }
        val req = seriesJson.decodeFromString<SeriesRequest>(row.request)
        // Saved before the recorder refused empty scans: the server would only answer 400 again, so it stays
        // a refused local row without a request or a report (Sentry KOTLIN-8). Detail's Delete removes it.
        if (row.server_id == null && req.holes.none { !it.deleted }) {
            q.localFailure("refused", 400, 1, localId)
            reload()
            throw SeriesApiException(400, "holes must not be empty")
        }
        try {
            var posted = row
            val id = row.server_id ?: offLock { api.postSeries(req) }.also { serverId ->
                // keepLocal may have run during the POST (it attaches a photo to a photo-less row
                // with the same clientId), so act on the row as it is now, not as it was read.
                posted = q.localById(localId).executeAsOneOrNull() ?: row
                q.transaction {
                    insert(dto(serverId, req, posted.has_image != 0L, posted.image_width, posted.image_height))
                    q.localPosted(serverId, localId)
                }
                // Before the list changes, so an open Serie page finds the series under its new id.
                rememberAcknowledged(localId, serverId)
                reload()
            }
            rememberAcknowledged(localId, id) // also a row acknowledged before a restart
            // After a crash/switch the acknowledged row may no longer be in the read cache.
            if (_series.value.none { it.id == id }) insert(dto(id, req, posted.has_image != 0L, posted.image_width, posted.image_height))
            if (posted.has_image != 0L) {
                val bytes = localImages.read(localId) ?: error("Local photo unavailable")
                try {
                    offLock { api.postSeriesImage(id, bytes, posted.image_width!!.toInt(), posted.image_height!!.toInt()) }
                } catch (e: SeriesApiException) {
                    // The series is gone on the server (deleted elsewhere): nothing to upload the photo to.
                    if (e.status == 404) { forgetPhotoPendingLocked(id, row.owner_user_id!!); reload() }
                    throw e
                }
                images.write(id, bytes)
            }
            deleteLocalLocked(localId)
            reload()
            return id
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (q.localById(localId).executeAsOneOrNull() == null) throw e // removed above (a 404)
            val status = (e as? SeriesApiException)?.status
            val refused = status != null && status in 400..499 && status != 401 && status != 429
            q.localFailure(if (refused) "refused" else "queued", status?.toLong(),
                if (refused) 1 else row.reported, localId)
            if (refused && row.reported == 0L) ErrorLog.report("local-series-refused", e,
                mapOf("status" to status.toString()))
            reload()
            throw e
        }
    }

    private fun dto(id: Long, req: SeriesRequest, hasImage: Boolean, width: Long?, height: Long?) = SeriesDto(
        id, req.timestamp, req.caliber, req.holes.filterNot { it.deleted }, hasImage = hasImage,
        imageWidth = width?.toInt(), imageHeight = height?.toInt(), geometry = req.geometry, tag = req.tag,
    )

    private val q = db.seriesQueries

    private val _series = MutableStateFlow<List<SeriesDto>>(emptyList())

    /** Newest timestamp first. Empty until the first [refresh] reads the cache. Every series,
     * photo or not: the repository's own bookkeeping (and its tests) work on this one. */
    val series: StateFlow<List<SeriesDto>> = _series.asStateFlow()

    private val _visibleSeries = MutableStateFlow<List<SeriesDto>>(emptyList())

    /** [series] without the ones lacking a complete photo ([hasCompletePhoto]): what every app
     * screen, statistic and export shows. Filtered once per [reload], never per frame. */
    val visibleSeries: StateFlow<List<SeriesDto>> = _visibleSeries.asStateFlow()

    private val _sessionExpired = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The server answered 401: signed out and wiped already, the UI only has to say so. */
    val sessionExpired: SharedFlow<Unit> = _sessionExpired

    /** Held by everything that talks to the network or hands rows between accounts (sends, refresh,
     * claim, clear, edits), so one clientId is never in flight twice. Always taken before [dbLock]. */
    private val netLock = Mutex()

    /** Guards the store (rows, files, the published list). Released around each network call
     * ([offLock]); [keepLocal] needs only this one. */
    private val dbLock = Mutex()

    /** Held while a [refresh] runs, so one asked for meanwhile joins it instead of starting another. */
    private val refreshing = Mutex()

    /** What the last finished [refresh] returned, for the callers that joined it. */
    private var lastRefresh: Throwable? = null

    /** Counts finished refreshes (not cancelled ones), so a joiner can tell the two apart. */
    private var refreshesDone = 0L

    /**
     * Publishes the cached rows, then merges the server's delta into them.
     * @return null when the server part succeeded, else what went wrong — the
     * cached rows stay published either way. Asked for while one runs, it waits
     * for that one and returns its outcome (a screen opened during the start-up
     * full load keeps its spinner until the rows are really there). If the one it
     * joined was cancelled instead, it runs its own: Home's sign-in card leaves the
     * composition the moment the login is published, which cancels the refresh its
     * button started, and the sign-in's own refresh had joined that one.
     */
    suspend fun refresh(): Throwable? {
        while (!refreshing.tryLock()) {
            val done = refreshesDone
            refreshing.withLock { }
            if (refreshesDone != done) return lastRefresh
        }
        return try {
            withContext(Dispatchers.Default) { netLock.withLock { dbLock.withLock { refreshLocked() } } }
                .also { lastRefresh = it; refreshesDone++ }
        } finally {
            refreshing.unlock()
        }
    }

    private suspend fun refreshLocked(): Throwable? {
        adoptLegacyLocked()
        val user = session.auth.value?.userId?.toString() ?: run {
            // Signed out, server rows can only come from a restore (OS backup or device move:
            // the database is backed up, the token and the synced photos are not). Their
            // photos cannot be fetched without the account, so the list showed them blank.
            // Sign-out clears them; do the same here. Local work stays.
            if (q.lastSync().executeAsOneOrNull() != null || q.selectAll().executeAsList().isNotEmpty()) wipe()
            reload()
            return null
        }
        val stamp = q.lastSync().executeAsOneOrNull()
        // A different account on this device: its rows and images are not ours.
        if (stamp != null && stamp.user_id != user) wipe()
        val since = stamp?.takeIf { it.user_id == user }?.last_sync?.takeIf { it.isNotEmpty() }
        reload()
        val started = generation()
        try {
            // First, so what it sends comes back in the load below like any other series.
            val stoppedAt = drainLocal(user)
            if (since == null) fullLoad(user) else applyDelta(offLock { api.listSeriesSince(since) }, user)
            // The server answered, so that IOException was the row (a photo timing out on a slow
            // link), not the network: the rows queued after it go now. Offline, the load above
            // failed instead and that failure is the refresh's outcome.
            if (stoppedAt != null) drainLocal(user, after = stoppedAt)
            reload()
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is SeriesApiException && e.isUnauthorized) {
                // Signed out (or in as someone else) while it ran: its 401 is that sign-out, not an expiry.
                if (started != generation()) return null
                expire()
            }
            return e
        }
    }

    /**
     * Sends this account's queue in local-id order. One row's failure never blocks the rest (#17):
     * a refused (4xx) or failing (5xx) row stays queued and the next one goes. A 401 throws (sign
     * out, no delta); a 429 stops the queue for this refresh. The first IOException stops it too,
     * so an offline refresh costs one request, and returns that row's local id: [refreshLocked]
     * resumes [after] it once the server has answered the delta. Resuming, an IOException only
     * skips its row, and [MAX_RESUMED_IO_FAILURES] of them end the pass (each may be a timeout
     * that holds every save and edit behind [netLock]).
     */
    private suspend fun drainLocal(user: String, after: Long? = null): Long? {
        var ioFailures = 0
        for (row in q.selectLocal().executeAsList().filter { it.owner_user_id == user }) {
            if (after != null && row.local_id <= after) continue
            if (row.state == "refused" && !refusedRetried.add(row.local_id)) continue
            try {
                sendLocked(row.local_id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SeriesApiException) {
                if (e.status == 429) return null
                if (e.isUnauthorized) throw e
                // A refused or failing row stays visible (refused or queued) but does not block
                // the following rows; a failing one goes again on the next refresh.
            } catch (_: IOException) {
                if (after == null) return row.local_id
                if (++ioFailures >= MAX_RESUMED_IO_FAILURES) return null
            } catch (e: Exception) {
                // A local defect (e.g. a missing photo file) must not stop the delta below
                // or the rows after it; the row stays queued for an explicit retry.
                reportLocalDefectOnce(row.local_id, row.reported, e)
            }
        }
        return null
    }

    /** Once per row, like a refusal: a missing photo file would otherwise be reported on every
     * refresh. The row stays queued (Detail shows it as not uploaded) and is still retried. */
    private fun reportLocalDefectOnce(localId: Long, reported: Long, e: Exception) {
        if (reported != 0L) return
        ErrorLog.report("local-series-send", e)
        q.localReported(localId)
    }

    /** One write at a time, and never inside a refresh; a 401 signs out on the way. */
    private suspend fun <T> locked(block: suspend () -> T): T = netLock.withLock {
        dbLock.withLock {
            val started = generation()
            try {
                // SQLite and multi-MB JPEG file I/O: never on the caller's (often Main) thread.
                withContext(Dispatchers.Default) { block() }
            } catch (e: SeriesApiException) {
                if (e.isUnauthorized && started == generation()) expire()
                throw e
            }
        }
    }

    /** Runs a network call with [dbLock] released (the caller holds [netLock], so no other send
     * or ownership change can run), letting [keepLocal] store meanwhile. Re-taken even when the
     * call fails or is cancelled. */
    private suspend fun <T> offLock(block: suspend () -> T): T {
        dbLock.unlock()
        try {
            return block()
        } finally {
            withContext(NonCancellable) { dbLock.lock() }
        }
    }

    /** Called with both locks held; the sign-out revokes over the network, so [dbLock] is let go for it. */
    private suspend fun expire() {
        offLock { session.signOut() }
        withContext(Dispatchers.Default) {
            wipe()
            reload()
        }
        _sessionExpired.tryEmit(Unit)
    }

    /** Compatibility convenience for metadata-only callers; the same durable-first path. */
    suspend fun save(req: SeriesRequest): Long = locked {
        val owner = session.auth.value?.userId
        val id = keepLocalLocked(req, null, owner)
        reload()
        if (owner == null) -id else sendLocked(id)
    }

    /**
     * Keeps a committed series the server did not take (offline, 5xx) for the next [refresh] to send,
     * so the next scan can never be what loses it. [seriesId] set means the POST went through and only
     * [image] is left to upload. Signed out, there is no one to keep it for.
     */
    suspend fun enqueue(req: SeriesRequest, image: EncodedImage?, seriesId: Long? = null) {
        val user = session.auth.value?.userId?.toString() ?: return
        withContext(Dispatchers.Default) {
            q.enqueue(user, seriesJson.encodeToString(req), seriesId, image?.bytes, image?.width?.toLong(), image?.height?.toLong())
        }
    }

    /** The scanned frame for [id]: uploaded, then cached so it is never downloaded back. */
    suspend fun uploadImage(id: Long, bytes: ByteArray, width: Int, height: Int) = locked {
        offLock { api.postSeriesImage(id, bytes, width, height) }
        withContext(Dispatchers.Default) {
            images.write(id, bytes)
            _series.value.firstOrNull { it.id == id }?.let {
                insert(it.copy(hasImage = true, imageWidth = width, imageHeight = height))
                reload()
            }
        }
    }

    /**
     * Local ids the server acknowledged in this process, kept after the row goes (photo uploaded):
     * a Serie page opened on the local series still holds `-localId`. Guarded by [dbLock]; never
     * reused, since `local_id` is AUTOINCREMENT.
     */
    private val serverIds = mutableMapOf<Long, Long>()
    private val _acknowledgedIds = MutableStateFlow<Map<Long, Long>>(emptyMap())

    /** `localId -> serverId` for local series the server has taken: the Serie page follows it. */
    val acknowledgedIds: StateFlow<Map<Long, Long>> = _acknowledgedIds.asStateFlow()

    private fun rememberAcknowledged(localId: Long, serverId: Long) {
        serverIds[localId] = serverId
        _acknowledgedIds.value = serverIds.toMap()
    }

    /** The id an edit or delete of [id] acts on: a negative id the server acknowledged becomes its
     * server id; one neither stored nor acknowledged fails, so nothing is silently dropped. */
    private fun resolveLocked(id: Long): Long {
        if (id >= 0) return id
        val row = q.localById(-id).executeAsOneOrNull()
            ?: return serverIds[-id] ?: error("Local series no longer exists")
        return row.server_id ?: id
    }

    suspend fun update(id: Long, req: SeriesRequest) = locked {
        // A refresh may have sent a local series since the page holding its negative id opened.
        val target = resolveLocked(id)
        if (target < 0) {
            val row = q.localById(-target).executeAsOne()
            val original = seriesJson.decodeFromString<SeriesRequest>(row.request)
            val stillRemoved = original.holes.filter { old -> old.deleted && req.holes.none { next ->
                !next.deleted && old.detectedX != null && old.detectedY != null &&
                    next.detectedX == old.detectedX && next.detectedY == old.detectedY
            } }
            q.editLocal(seriesJson.encodeToString(req.copy(clientId = original.clientId,
                appPlatform = original.appPlatform, appVersion = original.appVersion,
                holes = (req.holes + stillRemoved).distinct())), -target)
            reload()
            return@locked
        }
        offLock { api.updateSeries(target, req) }
        // Deleted holes go up for training and never come back down.
        val kept = req.holes.filterNot { it.deleted }
        withContext(Dispatchers.Default) {
            val cached = _series.value.firstOrNull { it.id == target }
            insert(
                cached?.copy(
                    timestamp = req.timestamp,
                    caliber = req.caliber,
                    holes = kept,
                    geometry = req.geometry,
                    tag = req.tag,
                ) ?: SeriesDto(target, req.timestamp, req.caliber, kept, geometry = req.geometry, tag = req.tag),
            )
            reload()
        }
    }

    suspend fun delete(seriesId: Long) = locked {
        // A refresh may have sent a local series since the page holding its negative id opened.
        val id = resolveLocked(seriesId)
        if (id < 0) {
            deleteLocalLocked(-id)
            reload()
            return@locked
        }
        offLock { api.deleteSeries(id) }
        // An acknowledged row can still own a refused/pending photo. Deleting the
        // series must cancel that upload too, rather than retrying a deleted id.
        q.selectLocal().executeAsList().filter {
            it.server_id == id && it.owner_user_id == session.auth.value?.userId?.toString()
        }.forEach { deleteLocalLocked(it.local_id) }
        withContext(Dispatchers.Default) {
            q.deleteById(id)
            images.delete(id)
            reload()
        }
    }

    /** The stored JPEG: the cached file, else downloaded once and kept. Null if it can't be had. */
    suspend fun image(id: Long): ByteArray? {
        if (id < 0) return withContext(Dispatchers.Default) { localImages.read(-id) }
        withContext(Dispatchers.Default) {
            q.selectLocal().executeAsList().firstOrNull {
                it.server_id == id && it.owner_user_id == session.auth.value?.userId?.toString()
            }?.let { localImages.read(it.local_id) }
        }?.let { return it }
        withContext(Dispatchers.Default) { images.read(id) }?.let { return it }
        val started = generation()
        return try {
            val bytes = api.getSeriesImage(id)
            // Under the store lock, as [wipe] is: a download that outlived a sign-out is not cached.
            if (dbLock.withLock { withContext(Dispatchers.Default) { current(started) { images.write(id, bytes) } } }) bytes
            else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** The list thumbnail JPEG: the cached one, else cut from [image] once and kept. */
    suspend fun thumbnail(id: Long, maxDim: Int): ByteArray? {
        val store = if (id < 0) localImages else images
        val key = if (id < 0) -id else id
        withContext(Dispatchers.Default) { store.readThumb(key) }?.let { return it }
        val started = generation()
        val full = image(id) ?: return null
        val thumb = withContext(Dispatchers.Default) { thumbnailJpeg(full, maxDim) } ?: return null
        if (id < 0) withContext(Dispatchers.Default) { store.writeThumb(key, thumb) }
        else if (!dbLock.withLock { withContext(Dispatchers.Default) { current(started) { store.writeThumb(key, thumb) } } }) return null
        return thumb
    }

    /** Sign-out, account deletion, or a different user: nothing cached survives. */
    suspend fun clear() = locked {
        withContext(Dispatchers.Default) {
            wipe()
            reload()
        }
    }

    /** [clear] after Delete account: the [userId]'s series the server had (photo still pending) went with it. */
    suspend fun clearDeletedAccount(userId: Long) = locked {
        withContext(Dispatchers.Default) {
            q.selectLocal().executeAsList()
                .filter { it.server_id != null && it.owner_user_id == userId.toString() }
                .forEach { deleteLocalLocked(it.local_id) }
            wipe()
            reload()
        }
    }

    /** [owner]'s photo-pending row for a series the server no longer has, its JPEG, and the cached copy. */
    private fun forgetPhotoPendingLocked(serverId: Long, owner: String) {
        q.selectLocal().executeAsList().filter { it.server_id == serverId && it.owner_user_id == owner }
            .forEach { deleteLocalLocked(it.local_id) }
        q.deleteById(serverId)
        images.delete(serverId)
    }

    private suspend fun fullLoad(user: String) {
        val all = mutableListOf<SeriesDto>()
        var before: Long? = null
        do {
            val page = offLock { api.listSeries(before = before) }
            all += page
            before = nextPageCursor(page)
        } while (before != null)
        q.transaction {
            q.deleteAllSeries()
            all.forEach { insert(it) }
        }
        stamp(all, user)
    }

    private fun applyDelta(changed: List<SeriesDto>, user: String) {
        q.transaction {
            changed.forEach { if (it.deleted) q.deleteById(it.id) else insert(it) }
        }
        changed.filter { it.deleted }.forEach { images.delete(it.id); forgetPhotoPendingLocked(it.id, user) }
        stamp(changed, user)
    }

    /** The newest stamp seen is what the next delta asks from; an empty answer changes nothing. */
    private fun stamp(seen: List<SeriesDto>, user: String) {
        val newest = seen.mapNotNull { it.updatedAt }.maxOrNull()
        if (newest != null) q.setLastSync(user, newest)
        else if (q.lastSync().executeAsOneOrNull() == null) q.setLastSync(user, "")
    }

    private fun insert(dto: SeriesDto) {
        val owner = session.auth.value?.userId?.toString()
        if (owner != null && q.lastSync().executeAsOneOrNull() == null) q.setLastSync(owner, "")
        q.upsert(id = dto.id, timestamp = dto.timestamp, json = seriesJson.encodeToString(dto))
    }

    /** Never throws: an undecodable row is dropped, and the stamp with it so the next refresh reloads it whole. */
    private fun reload() {
        val rows = q.selectAll().executeAsList()
        val good = rows.mapNotNull { runCatching { seriesJson.decodeFromString<SeriesDto>(it.json) }.getOrNull() }
        if (good.size < rows.size) {
            val kept = good.mapTo(HashSet()) { it.id }
            rows.filter { it.id !in kept }.forEach { q.deleteById(it.id) }
            q.clearSync()
        }
        val local = q.selectLocal().executeAsList().filter { it.server_id == null }.mapNotNull { row ->
            // Kept on disk (it may decode in a later version); only left out of the list.
            val req = runCatching { seriesJson.decodeFromString<SeriesRequest>(row.request) }.getOrNull()
                ?: return@mapNotNull null
            dto(-row.local_id, req, row.has_image != 0L, row.image_width, row.image_height).copy(local = when {
                row.owner_user_id == null -> LocalMark.UNCLAIMED
                row.state == "refused" -> LocalMark.REFUSED
                else -> LocalMark.QUEUED
            })
        }
        val pendingPhotos = q.selectLocal().executeAsList().filter {
            it.server_id != null &&
                it.owner_user_id == session.auth.value?.userId?.toString()
        }.associateBy { it.server_id }
        _series.value = (good.map {
            val pendingPhoto = pendingPhotos[it.id]
            if (pendingPhoto != null) it.copy(
                hasImage = it.hasImage || pendingPhoto.has_image != 0L,
                imageWidth = it.imageWidth ?: pendingPhoto.image_width?.toInt(),
                imageHeight = it.imageHeight ?: pendingPhoto.image_height?.toInt(),
                local = if (pendingPhoto.state == "refused") LocalMark.REFUSED else null,
            ) else it
        } + local).sortedByDescending { it.timestamp }
        _visibleSeries.value = _series.value.filter { it.hasCompletePhoto() }
    }

    private fun wipe() {
        q.deleteAllSeries()
        q.clearSync()
        images.clear()
        // A page left open from the previous account must not reach the next one's server.
        serverIds.clear()
        _acknowledgedIds.value = emptyMap()
        wipes.update { it + 1 }
    }

    /** Bumped by [wipe], under [dbLock]. With the login's generation, what a network call that began
     * earlier checks before it acts on its answer: a 401 after a sign-out, a late photo (#27, #28). */
    private val wipes = MutableStateFlow(0L)
    private fun generation() = session.generation to wipes.value

    /** Runs [write] only if nothing signed out or wiped since [started]; call it holding [dbLock]. */
    private inline fun current(started: Pair<Long, Long>, write: () -> Unit): Boolean =
        (started == generation()).also { if (it) write() }
}

/** IOExceptions that end a resumed queue pass (see `drainLocal`). */
private const val MAX_RESUMED_IO_FAILURES = 2
