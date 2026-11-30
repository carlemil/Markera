package markera.server

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.client.request.basicAuth
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.sql.DriverManager
import java.sql.Statement
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApiTest {

    @Test fun `admin local no-auth opens the admin pages to a loopback caller only when set`() {
        assertTrue(isLoopback("127.0.0.1") && isLoopback("0:0:0:0:0:0:0:1") && isLoopback("::1"))
        assertFalse(isLoopback("10.0.0.5") || isLoopback("172.17.0.1") || isLoopback("192.168.1.2"))
        // A browser always sends Host; the test client sends none unless told to.
        apiTest(adminPassword = ADMIN_PW, adminLocalNoAuth = true) { client ->
            assertEquals(HttpStatusCode.OK, client.get("/admin") { header(HttpHeaders.Host, "localhost:8080") }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin").status)
        }
        apiTest(adminPassword = ADMIN_PW) { client ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin") { header(HttpHeaders.Host, "localhost:8080") }.status)
        }
    }

    @Test fun `admin local no-auth needs a local Host header and no forwarding proxy`() =
        apiTest(adminPassword = ADMIN_PW, adminLocalNoAuth = true) { client ->
            assertEquals(HttpStatusCode.OK, client.get("/admin") { header(HttpHeaders.Host, "127.0.0.1:8095") }.status)
            assertEquals(HttpStatusCode.OK, client.get("/admin") { header(HttpHeaders.Host, "[::1]:8095") }.status)
            assertEquals(HttpStatusCode.OK, client.get("/admin") { header(HttpHeaders.Host, "LOCALHOST") }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin") { header(HttpHeaders.Host, "example.org") }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin") { header(HttpHeaders.Host, "localhost.example.org") }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/admin") { header(HttpHeaders.XForwardedFor, "127.0.0.1") }.status)
            // Falling back means the password still works.
            assertEquals(HttpStatusCode.OK, client.get("/admin") {
                header(HttpHeaders.Host, "example.org"); basicAuth("admin", ADMIN_PW)
            }.status)
        }

    @Test fun `admin local no-auth refuses to start beside PUBLIC_URL or off loopback`() {
        val local = Config(0, "x.db", null, null, false, adminPassword = ADMIN_PW, adminLocalNoAuth = true)
        requireLocalNoAuthIsLocal(local, bindHost(local))
        assertEquals("127.0.0.1", bindHost(local))
        val public = assertFailsWith<IllegalArgumentException> {
            requireLocalNoAuthIsLocal(local.copy(publicUrl = "https://example.org"), "127.0.0.1")
        }
        assertTrue(public.message!!.contains("PUBLIC_URL"), public.message)
        val wide = assertFailsWith<IllegalArgumentException> { requireLocalNoAuthIsLocal(local, "0.0.0.0") }
        assertTrue(wide.message!!.contains("loopback"), wide.message)
        // Without the flag nothing is checked.
        requireLocalNoAuthIsLocal(local.copy(adminLocalNoAuth = false, publicUrl = "https://example.org"), "0.0.0.0")
    }

    @Test fun `wrong admin passwords lock that address with 429 while others still sign in`() {
        var now = 1_000_000L
        val throttle = AdminLoginThrottle(clock = { now })
        apiTest(adminPassword = ADMIN_PW, adminThrottle = throttle) { client ->
            suspend fun login(ip: String, pw: String?) = client.get("/admin") {
                header(HttpHeaders.XForwardedFor, "198.51.100.9, $ip")
                if (pw != null) basicAuth("admin", pw)
            }
            // No credentials at all (a browser's first request) is not a wrong password.
            repeat(10) { assertEquals(HttpStatusCode.Unauthorized, login("203.0.113.1", null).status) }
            repeat(5) { assertEquals(HttpStatusCode.Unauthorized, login("203.0.113.1", "nope").status) }
            val locked = login("203.0.113.1", ADMIN_PW)
            assertEquals(HttpStatusCode.TooManyRequests, locked.status)
            assertEquals((15 * 60).toString(), locked.headers[HttpHeaders.RetryAfter])
            // Another address is unaffected, and its success does not unlock the first.
            assertEquals(HttpStatusCode.OK, login("203.0.113.2", ADMIN_PW).status)
            assertEquals(HttpStatusCode.TooManyRequests, login("203.0.113.1", ADMIN_PW).status)
            // The lock lapses with its window; the next one is twice as long.
            now += 15 * 60_000L
            assertEquals(HttpStatusCode.OK, login("203.0.113.1", ADMIN_PW).status)
            repeat(5) { login("203.0.113.3", "nope") }
            now += 15 * 60_000L
            repeat(5) { assertEquals(HttpStatusCode.Unauthorized, login("203.0.113.3", "nope").status) }
            assertEquals((30 * 60).toString(), login("203.0.113.3", ADMIN_PW).headers[HttpHeaders.RetryAfter])
            now += 15 * 60_000L
            val still = login("203.0.113.3", ADMIN_PW)
            assertEquals(HttpStatusCode.TooManyRequests, still.status)
            assertEquals((15 * 60).toString(), still.headers[HttpHeaders.RetryAfter])
        }
    }

    @Test fun `admin login throttle has a total cap and forgets quiet addresses`() {
        var now = 0L
        val throttle = AdminLoginThrottle(clock = { now }, globalLimit = 20, globalLockMs = 60_000L, maxTracked = 3)
        repeat(19) { throttle.failure("192.0.2.$it") }
        assertEquals(null, throttle.lockedFor("192.0.2.200"))
        throttle.failure("192.0.2.19")
        assertEquals(60_000L, throttle.lockedFor("192.0.2.200"))
        now += 60_000L
        assertEquals(null, throttle.lockedFor("192.0.2.200"))
        now += 2 * 24 * 60 * 60_000L
        throttle.failure("192.0.2.201")
        assertTrue(throttle.trackedCount() <= 3, "tracked ${throttle.trackedCount()}")
    }

    @Test fun `client address uses the proxy's forwarded entry only behind a local or private peer`() {
        assertTrue(isPrivateAddress("172.17.0.1") && isPrivateAddress("10.0.0.5") && isPrivateAddress("192.168.5.2"))
        assertTrue(isPrivateAddress("fd00::1") && isPrivateAddress("127.0.0.1"))
        assertFalse(isPrivateAddress("203.0.113.7") || isPrivateAddress("2001:db8::1") || isPrivateAddress("example.org"))
        assertTrue(isLocalHostHeader("localhost:8080") && isLocalHostHeader("[::1]") && isLocalHostHeader("127.0.0.1"))
        assertFalse(isLocalHostHeader(null) || isLocalHostHeader("") || isLocalHostHeader("10.0.0.1:80"))
    }

    @Test fun `security headers ride on admin pages API routes and errors`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val responses = listOf(
            client.admin("/admin"),
            client.get("/admin"),
            client.get("/health"),
            client.get("/series"),
            client.get("/no-such-route"),
        )
        responses.forEach { r ->
            assertEquals("SAMEORIGIN", r.headers["X-Frame-Options"], r.call.request.url.toString())
            assertEquals("frame-ancestors 'self'", r.headers["Content-Security-Policy"])
            assertEquals("nosniff", r.headers["X-Content-Type-Options"])
        }
    }

    @Test fun `review requires admin shows inferred signals and tracked actor and escapes owner`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("review")
        val raw = Hole(1.0, 2.0, 9, false, 3.0, 9, false, 1.0, 2.0)
        val untouched = client.createSeries(auth.token, series().copy(holes = listOf(raw)))
        val signals = listOf(raw.copy(ring = 10, innerTen = true), raw.copy(x = 2.0), raw.copy(deleted = true),
            Hole(3.0, 4.0, 8, false), Hole(ring = 7, innerTen = false))
        val ids = signals.map { h -> client.createSeries(auth.token, series().copy(holes = listOf(raw, h))) }
        sql { it.executeUpdate("UPDATE users SET name = '<script>owner</script>' WHERE id = ${auth.userId}") }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/review").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/review") { bearerAuth(auth.token) }.status)
        val inferred = client.admin("/admin/review").bodyAsText()
        assertTrue(inferred.contains("&lt;script&gt;owner&lt;/script&gt;"))
        assertFalse(inferred.contains("<script>owner</script>"))
        assertFalse(inferred.contains("href=\"/admin/series/$untouched\""))
        ids.forEach { assertTrue(inferred.contains("href=\"/admin/series/$it\"")) }
        listOf("score/inner-X override", "moved hole", "deleted detection", "manual hole", "typed hole", "unknown provenance")
            .forEach { assertTrue(inferred.contains(it), it) }
        assertTrue(inferred.contains("href=\"/admin/users/${auth.userId}\""))
        assertEquals(HttpStatusCode.NoContent, client.put("/series/$untouched") {
            bearerAuth(auth.token); contentType(ContentType.Application.Json); setBody(series().copy(holes = listOf(raw), tag = "<changed>"))
        }.status)
        val appTracked = client.admin("/admin/review").bodyAsText()
        assertTrue(appTracked.contains("app-user ${auth.userId}"), appTracked)
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Put, "/admin/series/$untouched", series().copy(holes = listOf(raw), tag = "admin")).status)
        val tracked = client.admin("/admin/review").bodyAsText()
        assertTrue(tracked.contains("admin admin"))
        val editor = client.admin("/admin/series/$untouched").bodyAsText()
        assertTrue(editor.contains("&lt;changed&gt;"))
        assertTrue(editor.contains("Persisted values"))
        assertTrue(client.admin("/admin").bodyAsText().contains("href=\"/admin/review\""))
        assertFalse(client.get("/series") { bearerAuth(auth.token) }.bodyAsText().contains("before_state"))
        client.adminWrite(HttpMethod.Delete, "/admin/series/$untouched")
        assertFalse(client.admin("/admin/review").bodyAsText().contains("href=\"/admin/series/$untouched\""))
        assertTrue(client.admin("/admin/review?deleted=1").bodyAsText().contains("href=\"/admin/series/$untouched\""))
        client.adminWrite(HttpMethod.Post, "/admin/series/$untouched/restore")
        assertTrue(client.admin("/admin/review").bodyAsText().contains("href=\"/admin/series/$untouched\""))
    }

    @Test fun `rejected requests reads and repeated upload add no audit corrections`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val a = client.devAuth("audit-a")
        val b = client.devAuth("audit-b")
        val req = series().copy(holes = listOf(Hole(1.0, 2.0, 9, false, detectedRing = 9)), clientId = "same")
        val id = client.createSeries(a.token, req)
        fun count() = sql { st -> st.executeQuery("SELECT COUNT(*) FROM series_audit WHERE baseline = 0").use { it.next(); it.getInt(1) } }
        assertEquals(id, client.createSeries(a.token, req))
        assertEquals(HttpStatusCode.NotFound, client.put("/series/$id") { bearerAuth(b.token); contentType(ContentType.Application.Json); setBody(req.copy(tag = "wrong")) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.put("/series/$id") { contentType(ContentType.Application.Json); setBody(req) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/series/$id") { bearerAuth(a.token); contentType(ContentType.Application.Json); setBody(req.copy(holes = emptyList())) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.adminWrite(HttpMethod.Put, "/admin/series/$id", req, xAdmin = false).status)
        client.admin("/admin/review"); client.admin("/admin/series/$id")
        client.putImage(a.token, id, jpeg(), query = "?width=100&height=100")
        client.putImage(a.token, id, jpeg(), query = "?width=100&height=100")
        assertEquals(0, count())
        client.putImage(a.token, id, jpeg().also { it[3] = 1 }, query = "?width=100&height=100")
        assertEquals(1, count())
        client.putImage(a.token, id, byteArrayOf(1, 2))
        assertEquals(1, count())
        assertTrue(client.admin("/admin/review").bodyAsText().contains("photo"))
        File(imagesDir, "$id.previous").writeBytes(jpeg())
        File(imagesDir, "$id.journal").writeText("present")
        client.delete("/account") { bearerAuth(a.token) }
        assertEquals(0, count())
        assertFalse(imageFile(imagesDir, id).exists())
        assertFalse(File(imagesDir, "$id.previous").exists())
        assertFalse(File(imagesDir, "$id.journal").exists())
    }

    @Test fun `review pages at most fifty deterministic matches and admin account deletion erases audit`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("paging")
        val ids = (1..51).map { client.createSeries(auth.token) }
        val page = client.admin("/admin/review").bodyAsText()
        assertTrue(page.contains("offset=50"))
        assertTrue(page.contains("href=\"/admin/series/${ids.last()}\""))
        assertFalse(page.contains("href=\"/admin/series/${ids.first()}\""))
        val next = client.admin("/admin/review?offset=50").bodyAsText()
        assertTrue(next.contains("href=\"/admin/series/${ids.first()}\""))
        assertFalse(next.contains("href=\"/admin/series/${ids.last()}\""))
        client.adminWrite(HttpMethod.Delete, "/admin/users/${auth.userId}")
        assertTrue(client.admin("/admin/review").bodyAsText().contains("No matching series"))
        sql { st -> st.executeQuery("SELECT COUNT(*) FROM series_audit").use { it.next(); assertEquals(0, it.getInt(1)) } }
    }

    @Test fun `curate picks unreviewed series with a photo and keeps every verdict in its history`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("curate")
        val first = client.createSeries(auth.token)
        val second = client.createSeries(auth.token)
        val noPhoto = client.createSeries(auth.token)
        listOf(first, second).forEach { client.putImage(auth.token, it, jpeg(), query = "?width=100&height=100") }
        fun next(json: String) = kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject
        suspend fun pick(query: String = "") = next(client.admin("/admin/curate/next$query").bodyAsText())

        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/curate").status)
        assertTrue(client.admin("/admin/curate").bodyAsText().contains("Approve"))
        assertTrue(client.admin("/admin").bodyAsText().contains("href=\"/admin/curate\""))
        val open = pick()
        assertEquals(2, open["remaining"]!!.jsonPrimitive.int)
        assertEquals(2, open["unclassified"]!!.jsonPrimitive.int)
        assertTrue(client.admin("/admin/curate").bodyAsText().contains("unclassified"))
        assertTrue(open["id"]!!.jsonPrimitive.long in setOf(first, second))
        // Skipping one of two always offers the other.
        assertEquals(second, pick("?exclude=$first")["id"]!!.jsonPrimitive.long)

        assertEquals(HttpStatusCode.Forbidden, client.adminWrite(HttpMethod.Post, "/admin/curate/$first?status=approved", xAdmin = false).status)
        assertEquals(HttpStatusCode.BadRequest, client.adminWrite(HttpMethod.Post, "/admin/curate/$first?status=maybe").status)
        assertEquals(HttpStatusCode.NotFound, client.adminWrite(HttpMethod.Post, "/admin/curate/999?status=approved").status)
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Post, "/admin/curate/$first?status=approved").status)
        val after = pick()
        assertEquals(1, after["remaining"]!!.jsonPrimitive.int)
        assertEquals(second, after["id"]!!.jsonPrimitive.long)
        assertTrue(client.admin("/admin/series/$first").bodyAsText().contains("Training: approved"))

        // A second verdict replaces the first; the series stays in the history, never back in the queue.
        client.adminWrite(HttpMethod.Post, "/admin/curate/$second?status=approved")
        client.adminWrite(HttpMethod.Post, "/admin/curate/$first?status=rejected")
        val done = pick()
        assertEquals(0, done["remaining"]!!.jsonPrimitive.int)
        assertEquals(kotlinx.serialization.json.JsonNull, done["id"])
        val history = kotlinx.serialization.json.Json.parseToJsonElement(client.admin("/admin/curate/history").bodyAsText()).jsonArray
        assertEquals(listOf(first to "rejected", second to "approved"),
            history.map { it.jsonObject["id"]!!.jsonPrimitive.long to it.jsonObject["status"]!!.jsonPrimitive.content })
        assertFalse(history.any { it.jsonObject["id"]!!.jsonPrimitive.long == noPhoto })

        // The embedded editor drops the navigation and the audit trail around it.
        val embedded = client.admin("/admin/series/$second?embed=1").bodyAsText()
        assertFalse(embedded.contains("Tracked changes"))
        assertTrue(client.admin("/admin/series/$second").bodyAsText().contains("Tracked changes"))

        client.adminWrite(HttpMethod.Delete, "/admin/users/${auth.userId}")
        sql { st -> st.executeQuery("SELECT COUNT(*) FROM series_curation").use { it.next(); assertEquals(0, it.getInt(1)) } }
    }

    @Test fun `a skipped series is never offered by curate again`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("curate-skip")
        val (a, b) = List(2) { client.createSeries(auth.token, series()).also { client.putImage(auth.token, it, jpeg(), query = "?width=1000&height=500") } }
        suspend fun pick() =
            kotlinx.serialization.json.Json.parseToJsonElement(client.admin("/admin/curate/next").bodyAsText()).jsonObject

        assertEquals(HttpStatusCode.Forbidden, client.adminWrite(HttpMethod.Post, "/admin/curate/$a/skip", xAdmin = false).status)
        assertEquals(HttpStatusCode.NotFound, client.adminWrite(HttpMethod.Post, "/admin/curate/999/skip").status)
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Post, "/admin/curate/$a/skip").status)
        // Twice is fine.
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Post, "/admin/curate/$a/skip").status)
        repeat(10) { assertEquals(b, pick()["id"]!!.jsonPrimitive.long) }
        assertEquals(1, pick()["remaining"]!!.jsonPrimitive.int)
        assertEquals(1, pick()["unclassified"]!!.jsonPrimitive.int)
        assertEquals(1, pick()["skipped"]!!.jsonPrimitive.int)
        // Even when b is excluded (on screen), a is not offered.
        assertEquals(b, kotlinx.serialization.json.Json.parseToJsonElement(client.admin("/admin/curate/next?exclude=$b").bodyAsText())
            .jsonObject["id"]!!.jsonPrimitive.long)

        // A skipped series is not exported until it is approved.
        assertFalse("images/$a.jpg" in client.exportAllAgain().keys)

        client.adminWrite(HttpMethod.Post, "/admin/curate/$b/skip")
        assertEquals(kotlinx.serialization.json.JsonNull, pick()["id"])
        // A verdict given later (through ?id=) counts as usual and clears the skip.
        client.adminWrite(HttpMethod.Post, "/admin/curate/$a?status=approved")
        assertEquals(1, pick()["skipped"]!!.jsonPrimitive.int)

        client.adminWrite(HttpMethod.Delete, "/admin/users/${auth.userId}")
        sql { st -> st.executeQuery("SELECT COUNT(*) FROM series_curation_skipped").use { it.next(); assertEquals(0, it.getInt(1)) } }
    }

    @Test fun `curate can pick only series with moved or deleted detections`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("curate-corrected")
        val kept = Hole(100.0, 50.0, 9, false, 10.0, 9, false, 100.0, 50.0, 20.0, 20.0, 0.7)
        val manual = Hole(150.0, 50.0, 8, false, 10.0, null, null, null, null, null, null, null)
        val untouched = client.createSeries(auth.token, series().copy(holes = listOf(kept, manual)))
        val moved = client.createSeries(auth.token, series().copy(holes = listOf(kept.copy(x = 104.0))))
        val deleted = client.createSeries(auth.token, series().copy(holes = listOf(kept, kept.copy(x = 300.0, detectedX = 300.0, deleted = true))))
        val manualDeleted = client.createSeries(auth.token, series().copy(holes = listOf(kept, manual.copy(deleted = true))))
        val movedNoPhoto = client.createSeries(auth.token, series().copy(holes = listOf(kept.copy(y = 40.0))))
        listOf(untouched, moved, deleted, manualDeleted).forEach { client.putImage(auth.token, it, jpeg(), query = "?width=1000&height=500") }
        suspend fun pick(query: String) =
            kotlinx.serialization.json.Json.parseToJsonElement(client.admin("/admin/curate/next$query").bodyAsText()).jsonObject

        assertEquals(4, pick("")["remaining"]!!.jsonPrimitive.int)
        assertEquals(2, pick("?corrected=1")["remaining"]!!.jsonPrimitive.int)
        // The unclassified count ignores the filter: every series with a photo and no verdict.
        assertEquals(4, pick("")["unclassified"]!!.jsonPrimitive.int)
        assertEquals(4, pick("?corrected=1")["unclassified"]!!.jsonPrimitive.int)
        assertTrue(pick("?corrected=1")["id"]!!.jsonPrimitive.long in setOf(moved, deleted))
        assertEquals(deleted, pick("?corrected=1&exclude=$moved")["id"]!!.jsonPrimitive.long)
        assertTrue(client.admin("/admin/curate").bodyAsText().contains("Only series with moved or deleted holes"))

        client.adminWrite(HttpMethod.Post, "/admin/curate/$moved?status=approved")
        client.adminWrite(HttpMethod.Post, "/admin/curate/$deleted?status=rejected")
        val done = pick("?corrected=1")
        assertEquals(0, done["remaining"]!!.jsonPrimitive.int)
        assertEquals(2, done["unclassified"]!!.jsonPrimitive.int)
        // movedNoPhoto has no photo, so it is never offered either way.
        assertEquals(kotlinx.serialization.json.JsonNull, done["id"])
    }

    @Test fun `curate edits go to a training copy and never change the user's series`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("training-copy")
        val live = Hole(100.0, 50.0, 9, false, 10.0, 9, false, 100.0, 50.0, 20.0, 20.0, 0.7)
        val falsePositive = Hole(200.0, 60.0, 6, false, 10.0, 6, false, 200.0, 60.0, 20.0, 20.0, 0.5)
        val appDeleted = Hole(300.0, 80.0, 0, false, 10.0, 7, false, 300.0, 80.0, 20.0, 20.0, 0.4, deleted = true)
        val id = client.createSeries(auth.token, series().copy(holes = listOf(live, falsePositive, appDeleted)))
        client.putImage(auth.token, id, jpeg(), query = "?width=1000&height=500")
        suspend fun labels(): String = client.exportAllAgain().getValue("labels/$id.txt")
        val userLabels = labels()

        // What the curate editor sends: the 9 rescored to 5, the 6 removed (a false positive), the app's own deletion left out.
        val edit = series().copy(holes = listOf(live.copy(ring = 5), falsePositive.copy(deleted = true)), tag = "admin-only")
        assertEquals(HttpStatusCode.Forbidden, client.adminWrite(HttpMethod.Put, "/admin/series/$id/training", edit, xAdmin = false).status)
        assertEquals(HttpStatusCode.NotFound, client.adminWrite(HttpMethod.Put, "/admin/series/999/training", edit).status)
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Put, "/admin/series/$id/training", edit).status)
        // A second save of the same page keeps both deletions without storing either twice.
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Put, "/admin/series/$id/training",
            edit.copy(holes = listOf(live.copy(ring = 5)))).status)

        // The user sees exactly what they saved, and no audit entry claims an admin edit.
        val mine = client.get("/series") { bearerAuth(auth.token) }.body<List<Series>>().single { it.id == id }
        assertEquals(listOf(9, 6), mine.holes.map { it.ring })
        assertEquals(null, mine.tag)
        sql { st -> st.executeQuery("SELECT COUNT(*) FROM series_audit WHERE actor_type = 'admin'").use { it.next(); assertEquals(0, it.getInt(1)) } }

        val copyPage = client.admin("/admin/series/$id?embed=1&training=1").bodyAsText()
        assertTrue(copyPage.contains("Training copy (edited)"), copyPage)
        assertTrue(copyPage.contains("data-put=\"/admin/series/$id/training\""))
        assertFalse(copyPage.contains("id=\"delete\""))
        assertTrue(copyPage.contains("id=\"reset\""))
        assertTrue(client.admin("/admin/series/$id").bodyAsText().contains("edited training copy"))

        // Training reads the copy: the rescored hole only, neither deletion.
        val copyLabels = labels()
        // One class, so the copy shows as one hole fewer (the removed 6), not as the rescore.
        assertEquals(2, userLabels.trim().lines().size, userLabels)
        assertEquals(1, copyLabels.trim().lines().size, copyLabels)
        assertTrue(copyLabels.startsWith("0 "), copyLabels)

        // Every detected row has a Revert in curate, live while it differs from the detection; the user's own page has none.
        assertEquals(3, Regex("""<button class="rev"[^>]*>""").findAll(copyPage).count(), copyPage)
        assertFalse(Regex("""<button class="rev"[^>]*disabled""").containsMatchIn(copyPage), copyPage)
        assertFalse("class=\"rev\"" in client.admin("/admin/series/$id").bodyAsText())
        // What the editor sends after reverting all three: each live at its detection. The stored deletions go.
        val reverted = series().copy(holes = listOf(live, falsePositive, appDeleted.copy(ring = 7, deleted = false)))
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Put, "/admin/series/$id/training", reverted).status)
        val revertedPage = client.admin("/admin/series/$id?embed=1&training=1").bodyAsText()
        assertEquals(3, Regex("""<button class="rev"[^>]*disabled""").findAll(revertedPage).count(), revertedPage)
        val revertedLabels = labels()
        assertEquals(3, revertedLabels.trim().lines().size, revertedLabels)

        // Back to the user's version.
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Delete, "/admin/series/$id/training").status)
        assertEquals(userLabels, labels())
        assertFalse(client.admin("/admin/series/$id?embed=1&training=1").bodyAsText().contains("id=\"reset\""))

        client.adminWrite(HttpMethod.Put, "/admin/series/$id/training", edit)
        client.adminWrite(HttpMethod.Delete, "/admin/users/${auth.userId}")
        sql { st -> st.executeQuery("SELECT COUNT(*) FROM series_training").use { it.next(); assertEquals(0, it.getInt(1)) } }
    }

    @Test fun `ring labels pick unlabelled series with a photo, skip for good and store apart from the series`() =
        apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("ring-labels")
        val detector = Geometry(500.0, 480.0, 505.0, 478.0, 300.0, 280.0, 0.1)
        val (a, b, c) = List(3) { client.createSeries(auth.token, series().copy(geometry = detector)) }
        val noFrame = client.createSeries(auth.token)
        val noPhoto = client.createSeries(auth.token)
        listOf(a, b, c).forEach { client.putImage(auth.token, it, jpeg(), query = "?width=1000&height=1000") }
        client.putImage(auth.token, noFrame, jpeg())
        suspend fun pick(query: String = "") =
            kotlinx.serialization.json.Json.parseToJsonElement(client.admin("/admin/ring-labels/next$query").bodyAsText()).jsonObject
        suspend fun saveLabel(id: Long, body: String, xAdmin: Boolean = true) = client.request("/admin/ring-labels/$id") {
            method = HttpMethod.Post; basicAuth("admin", ADMIN_PW)
            if (xAdmin) header("X-Admin", "1")
            setBody(TextContent(body, ContentType.Application.Json))
        }
        val corrected = Geometry(510.0, 470.0, 512.0, 471.0, 310.0, 290.0, 0.2)
        val correctedJson = kotlinx.serialization.json.Json.encodeToString(Geometry.serializer(), corrected)

        // Guards: the password on every route, X-Admin on the writes.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/ring-labels").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/ring-labels/next").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/admin/ring-labels/$a") { header("X-Admin", "1") }.status)
        assertEquals(HttpStatusCode.Forbidden, saveLabel(a, correctedJson, xAdmin = false).status)
        assertEquals(HttpStatusCode.Forbidden, client.adminWrite(HttpMethod.Post, "/admin/ring-labels/$a/skip", xAdmin = false).status)
        assertTrue(client.admin("/admin").bodyAsText().contains("href=\"/admin/ring-labels\""))
        assertTrue(client.admin("/admin/ring-labels").bodyAsText().contains("Skip"))

        // Only series with a photo and a frame size are offered.
        assertEquals(3, pick()["remaining"]!!.jsonPrimitive.int)
        repeat(10) { assertTrue(pick()["id"]!!.jsonPrimitive.long in setOf(a, b, c)) }
        assertEquals(HttpStatusCode.NotFound, client.admin("/admin/series/$noPhoto?embed=1&ring=1").status)
        assertEquals(HttpStatusCode.NotFound, client.admin("/admin/series/$noFrame?embed=1&ring=1").status)
        val editor = client.admin("/admin/series/$a?embed=1&ring=1").bodyAsText()
        assertTrue(editor.contains("data-ring=\"1\"") && editor.contains("Not labelled yet"))

        // The admin had already moved a's ring on its own page: the label's detector side is still the app's first save.
        client.adminWrite(HttpMethod.Put, "/admin/series/$a",
            series().copy(geometry = Geometry(1.0, 2.0, 3.0, 4.0, 50.0, 40.0, 0.0)))
        fun seriesState(): String = sql { st ->
            val series = st.executeQuery("SELECT * FROM series ORDER BY id").use { rs ->
                buildList { while (rs.next()) add((1..rs.metaData.columnCount).joinToString("|") { rs.getString(it).orEmpty() }) }
            }
            val holes = st.executeQuery("SELECT * FROM holes ORDER BY id").use { rs ->
                buildList { while (rs.next()) add((1..rs.metaData.columnCount).joinToString("|") { rs.getString(it).orEmpty() }) }
            }
            val audit = st.executeQuery("SELECT COUNT(*) FROM series_audit").use { it.next(); it.getInt(1) }
            "$series $holes $audit"
        }
        val before = seriesState()

        // Bad bodies: not a ring, a zero axis, a non-number.
        assertEquals(HttpStatusCode.BadRequest, saveLabel(a, "null").status)
        assertEquals(HttpStatusCode.BadRequest, saveLabel(a, correctedJson.replace("\"ringSemiMinor\":290.0", "\"ringSemiMinor\":0.0")).status)
        assertEquals(HttpStatusCode.BadRequest, saveLabel(a, "{\"centreX\":1}").status)
        assertEquals(HttpStatusCode.NotFound, saveLabel(999, correctedJson).status)
        assertEquals(HttpStatusCode.NoContent, saveLabel(a, correctedJson).status)
        // Saving writes ring_labels only: the series (updated_at included), its holes and the audit trail are untouched.
        assertEquals(before, seriesState())
        assertTrue(client.admin("/admin/series/$a?embed=1&ring=1").bodyAsText().contains("Labelled"))

        val saved = sql { st ->
            st.executeQuery("SELECT detected, detected_from, corrected, image_width, first_at, at FROM ring_labels WHERE series_id = $a").use { rs ->
                assertTrue(rs.next()); List(6) { rs.getString(it + 1) }
            }
        }
        val decode = { s: String -> kotlinx.serialization.json.Json.decodeFromString(Geometry.serializer(), s) }
        assertEquals(detector, decode(saved[0]))
        assertEquals("created", saved[1])
        assertEquals(corrected, decode(saved[2]))
        assertEquals("1000", saved[3])

        // A second save replaces the correction only; the detector side and the first time stay.
        tick()
        val again = corrected.copy(centreX = 520.0)
        assertEquals(HttpStatusCode.NoContent,
            saveLabel(a, kotlinx.serialization.json.Json.encodeToString(Geometry.serializer(), again)).status)
        sql { st ->
            st.executeQuery("SELECT detected, corrected, first_at, at, (SELECT COUNT(*) FROM ring_labels) FROM ring_labels WHERE series_id = $a").use { rs ->
                rs.next()
                assertEquals(detector, decode(rs.getString(1)))
                assertEquals(again, decode(rs.getString(2)))
                assertEquals(saved[4], rs.getString(3))
                assertTrue(rs.getString(4) > saved[5])
                assertEquals(1, rs.getInt(5))
            }
        }
        // The editor reopens on the saved correction, not the series' ring.
        assertTrue(client.admin("/admin/series/$a?embed=1&ring=1").bodyAsText().contains("\"centreX\":520.0"))

        // A labelled series and a skipped one are never offered again.
        assertEquals(HttpStatusCode.NotFound, client.adminWrite(HttpMethod.Post, "/admin/ring-labels/999/skip").status)
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Post, "/admin/ring-labels/$b/skip").status)
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Post, "/admin/ring-labels/$b/skip").status)
        repeat(10) { assertEquals(c, pick()["id"]!!.jsonPrimitive.long) }
        assertEquals(c, pick("?exclude=$c")["id"]!!.jsonPrimitive.long)
        val counts = pick()
        assertEquals(1, counts["remaining"]!!.jsonPrimitive.int)
        assertEquals(1, counts["labelled"]!!.jsonPrimitive.int)
        assertEquals(1, counts["skipped"]!!.jsonPrimitive.int)
        val history = kotlinx.serialization.json.Json.parseToJsonElement(client.admin("/admin/ring-labels/history").bodyAsText()).jsonArray
        assertEquals(listOf(a), history.map { it.jsonObject["id"]!!.jsonPrimitive.long })
        // Saving a skipped one (opened through ?id=) labels it and clears the skip.
        saveLabel(b, correctedJson)
        assertEquals(0, pick()["skipped"]!!.jsonPrimitive.int)
        assertEquals(2, pick()["labelled"]!!.jsonPrimitive.int)

        // The export: each labelled photo and one labels.json with both sides.
        val zip = client.zipEntries("/admin/ring-labels/export.zip", Charsets.UTF_8)
        assertEquals(setOf("images/$a.jpg", "images/$b.jpg", "labels.json", "README.md"), zip.keys)
        assertTrue(client.admin("/admin/ring-labels").bodyAsText().contains("Export the labelled set (2)"))
        val labels = kotlinx.serialization.json.Json.parseToJsonElement(zip.getValue("labels.json")).jsonArray
        assertEquals(listOf(a, b), labels.map { it.jsonObject["seriesId"]!!.jsonPrimitive.long })
        assertEquals(520.0, labels[0].jsonObject["corrected"]!!.jsonObject["centreX"]!!.jsonPrimitive.content.toDouble())
        assertEquals(500.0, labels[0].jsonObject["detected"]!!.jsonObject["centreX"]!!.jsonPrimitive.content.toDouble())

        client.adminWrite(HttpMethod.Delete, "/admin/users/${auth.userId}")
        sql { st ->
            st.executeQuery("SELECT (SELECT COUNT(*) FROM ring_labels) + (SELECT COUNT(*) FROM ring_labels_skipped)").use {
                it.next(); assertEquals(0, it.getInt(1))
            }
        }
    }

    private lateinit var imagesDir: File
    private lateinit var dbFile: File

    /** Straight at the test's SQLite file, for what no route shows (or can do). */
    private fun <T> sql(block: (Statement) -> T): T =
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { c -> c.createStatement().use(block) }

    private companion object {
        const val ADMIN_PW = "pw"
    }

    private fun apiTest(
        devAuth: Boolean = true,
        adminPassword: String? = null,
        contactEmail: String? = null,
        mailer: Mailer? = null,
        adminLocalNoAuth: Boolean = false,
        adminThrottle: AdminLoginThrottle = AdminLoginThrottle(),
        maxSeriesPerDayAll: Int = 2000,
        maxPhotoBytesPerDayAll: Long = Long.MAX_VALUE,
        minFreeDiskBytes: Long = 0,
        block: suspend ApplicationTestBuilder.(HttpClient) -> Unit,
    ) =
        testApplication {
            dbFile = File.createTempFile("markera-test", ".db").also { it.delete(); it.deleteOnExit() }
            imagesDir = File(dbFile.path + "-images").also { it.deleteOnExit() }
            application {
                markeraModule(
                    Config(0, dbFile.path, null, null, devAuth, imagesDir.path, adminPassword, contactEmail,
                        adminLocalNoAuth = adminLocalNoAuth, maxSeriesPerDayAll = maxSeriesPerDayAll,
                        maxPhotoBytesPerDayAll = maxPhotoBytesPerDayAll, minFreeDiskBytes = minFreeDiskBytes),
                    Db(dbFile.path),
                    mailer = mailer,
                    adminThrottle = adminThrottle,
                )
            }
            val client = createClient { install(ClientContentNegotiation) { json() } }
            block(client)
        }

    private suspend fun HttpClient.admin(path: String) = get(path) { basicAuth("admin", ADMIN_PW) }

    /** Makes a new training export batch ([query] e.g. "?approved=1&format=cvat"); its id, or null when nothing was new. */
    private suspend fun HttpClient.exportNew(query: String = ""): Long? {
        val r = adminWrite(HttpMethod.Post, "/admin/training-exports$query")
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        val id = kotlinx.serialization.json.Json.parseToJsonElement(r.bodyAsText()).jsonObject.getValue("id")
        return if (id is kotlinx.serialization.json.JsonNull) null else id.jsonPrimitive.long
    }

    /** A zip's entries by name, read as [charset] text. */
    private suspend fun HttpClient.zipEntries(path: String, charset: java.nio.charset.Charset = Charsets.ISO_8859_1): Map<String, String> {
        val r = admin(path)
        assertEquals(HttpStatusCode.OK, r.status, path)
        val entries = mutableMapOf<String, String>()
        java.util.zip.ZipInputStream(r.bodyAsBytes().inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entries[it.name] = String(zip.readBytes(), charset) }
        }
        return entries
    }

    /** A fresh export of everything, as if nothing had been exported yet: for tests about the export's content. */
    private suspend fun HttpClient.exportAllAgain(query: String = ""): Map<String, String> {
        sql { it.executeUpdate("DELETE FROM exported_series") }
        val id = exportNew(query) ?: return emptyMap()
        return zipEntries("/admin/training-exports/$id.zip", if ("cvat" in query) Charsets.UTF_8 else Charsets.ISO_8859_1)
    }

    /** `updated_at` comes from the OS clock, whose granularity is ~16 ms on Windows: wait out a tick so the
     *  next write is provably later. */
    private fun tick() = Thread.sleep(20)

    private suspend fun HttpClient.devAuth(subject: String): AuthResponse =
        post("/auth/dev") { contentType(ContentType.Application.Json); setBody(DevAuthRequest(subject)) }.body()

    private suspend fun HttpClient.createSeries(token: String, request: SeriesRequest = series()): Long =
        post("/series") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(request)
        }.body<IdResponse>().id

    private suspend fun HttpClient.putImage(
        token: String,
        seriesId: Long,
        bytes: ByteArray,
        type: ContentType = ContentType.Image.JPEG,
        query: String = "",
    ) = post("/series/$seriesId/image$query") { bearerAuth(token); contentType(type); setBody(bytes) }

    /** The smallest body the upload takes: the JPEG start-of-image marker, then anything. */
    private fun jpeg(size: Int = 16) = ByteArray(size).also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }

    private suspend fun HttpClient.adminWrite(method: HttpMethod, path: String, body: SeriesRequest? = null, xAdmin: Boolean = true) =
        request(path) {
            this.method = method
            basicAuth("admin", ADMIN_PW)
            if (xAdmin) header("X-Admin", "1")
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }

    private fun series(timestamp: String = "2026-09-06T12:34:56Z", caliber: String = "9mm") = SeriesRequest(
        timestamp = timestamp,
        caliber = caliber,
        holes = listOf(
            Hole(1.0, 2.0, 9, false, 31.2),
            Hole(-3.5, 4.25, 10, true, 8.0),
        ),
    )

    @Test
    fun health() = apiTest { client ->
        val response = client.get("/health")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"status":"ok"}""", response.bodyAsText())
    }

    @Test
    fun deleteAccountPageIsPublicBilingualHtml() = apiTest { client ->
        val response = client.get("/delete-account")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Text.Html, response.contentType()?.withoutParameters())
        val body = response.bodyAsText()
        assertTrue(body.contains("Radera konto"), body)
        assertTrue(body.contains("Delete account"), body)
        // No contact address configured: point at the Play listing instead of a dead mailto.
        assertTrue(!body.contains("mailto:"), body)
        assertTrue(body.contains("Google Play"), body)
    }

    @Test
    fun deleteAccountPageShowsTheConfiguredContactEmail() = apiTest(contactEmail = "x@y.z") { client ->
        val body = client.get("/delete-account").bodyAsText()
        assertTrue(body.contains("mailto:x@y.z"), body)
    }

    @Test
    fun privacyPageIsPublicBilingualHtml() = apiTest { client ->
        val response = client.get("/privacy")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Text.Html, response.contentType()?.withoutParameters())
        val body = response.bodyAsText()
        assertTrue(body.contains("Integritetspolicy"), body)
        assertTrue(body.contains("Privacy policy"), body)
        assertTrue(body.contains("\"/delete-account\""), body)
        // No contact address configured: point at the Play listing instead of a dead mailto.
        assertTrue(!body.contains("mailto:"), body)
        assertTrue(body.contains("Google Play"), body)
        // Photos and holes may train the detector: said in both languages.
        assertTrue(body.contains("förbättra träffdetekteringen"), body)
        assertTrue(body.contains("may be used to improve hole"), body)
        assertTrue(body.contains("avinstallerar appen eller rensar dess data"), body)
        assertTrue(body.contains("Uninstalling the app or clearing its data loses them"), body)
        assertTrue(body.contains("Systemets säkerhetskopia kan innehålla"), body)
        assertTrue(body.contains("Your system backup may include app data"), body)
    }

    @Test
    fun privacyPageShowsTheConfiguredContactEmail() = apiTest(contactEmail = "x@y.z") { client ->
        val body = client.get("/privacy").bodyAsText()
        assertTrue(body.contains("mailto:x@y.z"), body)
    }

    @Test
    fun devAuthIssuesTokenAndReusesTheUser() = apiTest { client ->
        val first = client.devAuth("tester")
        val second = client.devAuth("tester")
        val other = client.devAuth("someone-else")
        assertTrue(first.token.length == 64, "expected a 32-byte hex token, got '${first.token}'")
        assertTrue(first.token != second.token, "each login gets its own session token")
        assertEquals(first.userId, second.userId)
        assertTrue(other.userId != first.userId)
    }

    @Test
    fun seriesRoundTrips() = apiTest { client ->
        val me = client.devAuth("me")
        val older = series(timestamp = "2026-09-05T10:00:00Z", caliber = "22lr")
        val newer = series(timestamp = "2026-09-06T12:34:56Z")
        for (request in listOf(older, newer)) {
            val response = client.post("/series") {
                bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(request)
            }
            assertEquals(HttpStatusCode.Created, response.status)
            assertTrue(response.body<IdResponse>().id > 0)
        }

        val stored: List<Series> = client.get("/series") { bearerAuth(me.token) }.body()
        assertEquals(listOf(newer.timestamp, older.timestamp), stored.map { it.timestamp })
        assertEquals(listOf("9mm", "22lr"), stored.map { it.caliber })
        assertEquals(newer.holes, stored[0].holes)

        val stranger = client.devAuth("stranger")
        assertEquals(emptyList(), client.get("/series") { bearerAuth(stranger.token) }.body<List<Series>>())
    }

    @Test
    fun detectedManualAndTypedHolesRoundTrip() = apiTest { client ->
        val me = client.devAuth("me")
        val holes = listOf(
            Hole(1.0, 2.0, 9, false, 31.2, detectedRing = 9),            // detected, confirmed as-is
            Hole(1.0, 2.0, 10, true, 8.0, 8, false),                     // detected, edited to X
            Hole(-3.5, 4.25, 7, false, 60.0),                            // manual: placed by hand, no detection
            Hole(null, null, 5, false, null),                            // typed into an empty picker slot
        )
        client.createSeries(me.token, series().copy(holes = holes))

        val stored: List<Series> = client.get("/series") { bearerAuth(me.token) }.body()
        assertEquals(holes, stored.single().holes)
    }

    @Test
    fun holesWithoutTheDetectedFieldsStillPost() = apiTest { client ->
        val me = client.devAuth("me")
        // The shape an old app build posts: no detectedRing/detectedInnerTen at all.
        val response = client.post("/series") {
            bearerAuth(me.token)
            setBody(
                TextContent(
                    """{"timestamp":"2026-09-06T12:34:56Z","caliber":"9mm",""" +
                        """"holes":[{"x":1.0,"y":2.0,"ring":9,"innerTen":false,"distanceMm":31.2}]}""",
                    ContentType.Application.Json,
                )
            )
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())

        val hole = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().holes.single()
        assertEquals(Hole(1.0, 2.0, 9, false, 31.2, null, null), hole)
    }

    @Test
    fun typedHolesPostWithTheirNullsOmitted() = apiTest { client ->
        val me = client.devAuth("me")
        // The app omits null fields (explicitNulls = false): a typed hole is just ring + innerTen.
        val response = client.post("/series") {
            bearerAuth(me.token)
            setBody(
                TextContent(
                    """{"timestamp":"2026-09-06T12:34:56Z","caliber":"9mm","holes":[{"ring":5,"innerTen":false}]}""",
                    ContentType.Application.Json,
                )
            )
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        val hole = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().holes.single()
        assertEquals(Hole(null, null, 5, false, null), hole)
    }

    @Test
    fun oldDatabasesGainTheDetectedColumns() {
        val dbFile = File.createTempFile("markera-old-holes", ".db").also { it.delete(); it.deleteOnExit() }
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { conn ->
            conn.createStatement().use { st ->
                st.executeUpdate(
                    """CREATE TABLE users (
                         id INTEGER PRIMARY KEY AUTOINCREMENT,
                         provider TEXT NOT NULL, subject TEXT NOT NULL, created_at TEXT NOT NULL,
                         UNIQUE(provider, subject))"""
                )
                st.executeUpdate(
                    """CREATE TABLE series (
                         id INTEGER PRIMARY KEY AUTOINCREMENT,
                         user_id INTEGER NOT NULL REFERENCES users(id),
                         timestamp TEXT NOT NULL, caliber TEXT NOT NULL, created_at TEXT NOT NULL)"""
                )
                st.executeUpdate(
                    """CREATE TABLE holes (
                         id INTEGER PRIMARY KEY AUTOINCREMENT,
                         series_id INTEGER NOT NULL REFERENCES series(id),
                         x REAL NOT NULL, y REAL NOT NULL, ring INTEGER NOT NULL,
                         inner_ten INTEGER NOT NULL, distance_mm REAL NOT NULL)"""
                )
                st.executeUpdate("INSERT INTO users(provider, subject, created_at) VALUES ('google', 'old', 'then')")
                st.executeUpdate(
                    "INSERT INTO series(user_id, timestamp, caliber, created_at) VALUES (1, 'then', '9mm', 'then')"
                )
                st.executeUpdate(
                    "INSERT INTO holes(series_id, x, y, ring, inner_ten, distance_mm) VALUES (1, 1.0, 2.0, 9, 1, 31.2)"
                )
            }
        }
        // The old row was the detector's output verbatim, so it becomes an untouched detection.
        Db(dbFile.path).use { db ->
            // ...and the backfill puts the detected position where the old row already sat.
            assertEquals(listOf(Hole(1.0, 2.0, 9, true, 31.2, 9, true, 1.0, 2.0)), db.getSeries(1)?.holes)
            db.insertSeries(1, "2026-09-06T12:34:56Z", "9mm", listOf(Hole(null, null, 5, false, null)))
        }
        // Reopening must not run the rebuild again.
        Db(dbFile.path).use { db ->
            // ...and the backfill puts the detected position where the old row already sat.
            assertEquals(listOf(Hole(1.0, 2.0, 9, true, 31.2, 9, true, 1.0, 2.0)), db.getSeries(1)?.holes)
            assertEquals(listOf(Hole(null, null, 5, false, null)), db.getSeries(2)?.holes)
        }
    }

    @Test
    fun imageSizeIsStoredAndPlacesMarkersOnTheAdminPhoto() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(
            me.token,
            series().copy(
                holes = listOf(
                    Hole(25.0, 50.0, 9, false, 31.2, detectedRing = 9),  // detected: green
                    Hole(75.0, 50.0, 7, false, 60.0),                    // manual: orange
                    Hole(null, null, 5, false, null),                    // typed: no position, no marker
                    Hole(25.0, 100.0, 8, false, 40.0, detectedRing = 6), // rescored: orange
                    Hole(75.0, 100.0, 6, false, 50.0, detectedRing = 6,  // dragged: orange
                        detectedX = 70.0, detectedY = 100.0),
                ),
            ),
        )
        assertEquals(HttpStatusCode.NoContent, client.putImage(me.token, id, jpeg(64), query = "?width=100&height=200").status)

        val stored = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single()
        assertEquals(100 to 200, stored.imageWidth to stored.imageHeight)

        val page = client.admin("/admin/series/$id").bodyAsText()
        assertTrue("""style="left:25%;top:25%;border-color:#9ccc65;color:#9ccc65"><span class="sc">9</span></div>""" in page, page)
        assertTrue("""style="left:75%;top:25%;border-color:#ffb74d;color:#ffb74d"><span class="sc">7</span></div>""" in page, page)
        assertTrue("""style="left:25%;top:50%;border-color:#ffb74d;color:#ffb74d"><span class="sc">8</span></div>""" in page, page)
        assertTrue("""style="left:75%;top:50%;border-color:#ffb74d;color:#ffb74d"><span class="sc">6</span></div>""" in page, page)
        // Only the dragged detection leaves a ghost, at the detector's spot.
        assertTrue("""<div class="ghost" data-g="4" style="left:70%;top:50%;border-color:#ef9a9a;color:#ef9a9a"></div>""" in page, page)
        assertEquals(1, Regex("""class="ghost"""").findAll(page).count(), page)
        // The table names every hole, the typed one (no marker) included.
        listOf("a", "b", "c", "d", "e").forEachIndexed { i, l -> assertTrue("""<tr data-i="$i"><td>$l</td>""" in page, l) }
        assertEquals(4, Regex("""class="hit"""").findAll(page).count(), page)
    }

    @Test
    fun holeLabelsRunPastZ() {
        assertEquals(listOf("a", "b", "z", "aa", "ab", "az", "ba", "zz", "aaa"),
            listOf(0, 1, 25, 26, 27, 51, 52, 701, 702).map(::holeLabel))
    }

    @Test
    fun adminMarksEditedManualAndTypedHoles() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(
            me.token,
            series().copy(
                holes = listOf(
                    Hole(1.0, 2.0, 9, false, 31.2, 9, false),   // untouched detection
                    Hole(1.0, 2.0, 9, false, 31.2, 8, false),   // 8 -> 9
                    Hole(1.0, 2.0, 10, true, 8.0, 10, false),   // 10 -> X
                    Hole(-3.5, 4.25, 7, false, 60.0),           // manual
                    Hole(null, null, 5, false, null),           // typed
                    Hole(1.0, 2.0, 6, false, 50.0, 6, false, detectedX = 3.0, detectedY = 2.0), // moved only
                    Hole(5.0, 5.0, 8, false, 40.0, 8, false, detectedX = 5.0, detectedY = 5.0, deleted = true),
                ),
            ),
        )

        val seriesPage = client.admin("/admin/series/$id").bodyAsText()
        assertTrue("<td>8 &rarr; 9</td>" in seriesPage, seriesPage)
        assertTrue("<td>10 &rarr; X</td>" in seriesPage, seriesPage)
        assertTrue("<td>manual</td>" in seriesPage && "<td>typed</td>" in seriesPage, seriesPage)

        // On the user's series list: holes and total leave the deleted one out; edited counts the six non-plain
        // holes, the moved-only and the deleted one included.
        val userPage = client.admin("/admin/users/${me.userId}").bodyAsText()
        assertTrue("<td>6</td><td>46</td><td>6</td>" in userPage, userPage)
    }

    @Test
    fun putReplacesTheSeriesKeepingWhatTheDetectorSaid() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val detected = Hole(1.0, 2.0, 8, false, 31.2, 8, false, 1.0, 2.0)
        val id = client.createSeries(me.token, series().copy(holes = listOf(detected)))

        // Score bumped to 9 and the marker dragged; the detected fields must survive untouched.
        val edited = detected.copy(x = 40.0, y = 60.0, ring = 9)
        val response = client.put("/series/$id") {
            bearerAuth(me.token); contentType(ContentType.Application.Json)
            setBody(series(caliber = "22lr").copy(holes = listOf(edited)))
        }
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())

        val stored = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single()
        assertEquals(id, stored.id)
        assertEquals("22lr", stored.caliber)
        assertEquals(listOf(edited), stored.holes)

        assertTrue("<td>8 &rarr; 9, moved</td>" in client.admin("/admin/series/$id").bodyAsText())
    }

    @Test
    fun aDeletedHoleIsKeptForTrainingButNeverReadBack() {
        val dbFile = File.createTempFile("markera-deleted-holes", ".db").also { it.delete(); it.deleteOnExit() }
        val live = Hole(1.0, 2.0, 9, true, 31.2, 9, true, 1.0, 2.0)
        val gone = Hole(5.0, 6.0, 7, false, 80.0, 7, false, 5.0, 6.0)
        Db(dbFile.path).use { db ->
            val user = db.upsertUser("dev", "me", null)
            val id = db.insertSeries(user, "2026-09-06T12:34:56Z", "9mm", listOf(live, gone))
            // The app removes a hole by sending it back flagged deleted.
            db.replaceSeries(id, SeriesRequest("2026-09-06T12:34:56Z", "9mm", listOf(live, gone.copy(deleted = true))))
            assertEquals(listOf(live), db.getSeries(id)?.holes)
            // A later wholesale replace (which no longer carries the hole) must not drop the stored row.
            db.replaceSeries(id, SeriesRequest("2026-09-06T12:34:56Z", "22lr", listOf(live)))
            assertEquals(listOf(live), db.getSeries(id)?.holes)
        }
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { conn ->
            conn.createStatement().executeQuery("SELECT ring FROM holes WHERE deleted = 1").use { rs ->
                assertTrue(rs.next()); assertEquals(7, rs.getInt(1)); assertTrue(!rs.next())
            }
        }
    }

    @Test
    fun adminSeriesPageShowsDeletedHolesGreyedAndOutsideTheTotal() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val live = Hole(1.0, 2.0, 9, false, 31.2, 9, false, 1.0, 2.0)
        val gone = Hole(5.0, 6.0, 7, false, 80.0, 7, false, 5.0, 6.0)
        val id = client.createSeries(me.token, series().copy(holes = listOf(live, gone)))
        client.put("/series/$id") {
            bearerAuth(me.token); contentType(ContentType.Application.Json)
            setBody(series().copy(holes = listOf(live, gone.copy(deleted = true))))
        }

        val page = client.admin("/admin/series/$id").bodyAsText()
        assertTrue("""<tr data-i="1" class="gone">""" in page, page)
        assertTrue("<td>deleted</td>" in page)
        assertTrue("""total <span id="total">9</span>""" in page)
        // The editor state carries the flag, so the script keeps it out of the next PUT.
        assertTrue(""""deleted":true""" in page)
        // The app's own read still never sees it.
        assertEquals(listOf(live), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().holes)
    }

    @Test
    fun usersListThoseWithSeriesFirstThenByName() {
        val dbFile = File.createTempFile("markera-users", ".db").also { it.delete(); it.deleteOnExit() }
        Db(dbFile.path).use { db ->
            val ada = db.upsertUser("dev", "a", "Ada")
            val zed = db.upsertUser("dev", "z", "zed")
            val nameless = db.upsertUser("dev", "n", null)
            val bo = db.upsertUser("dev", "b", "Bo")
            for (user in listOf(zed, nameless, bo)) {
                db.insertSeries(user, "2026-09-06T12:34:56Z", "9mm", listOf(Hole(null, null, 5, false, null)))
            }
            // With series: Bo, zed (case-insensitive), then the nameless one; Ada last with none.
            assertEquals(listOf(bo, zed, nameless, ada), db.listUsers().map { it.id })
        }
    }

    @Test
    fun putNeedsToBeTheOwner() = apiTest { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        val stranger = client.devAuth("stranger").token

        assertEquals(HttpStatusCode.Unauthorized, client.put("/series/$id") {
            contentType(ContentType.Application.Json); setBody(series(caliber = "22lr"))
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.put("/series/$id") {
            bearerAuth(stranger); contentType(ContentType.Application.Json); setBody(series(caliber = "22lr"))
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.put("/series/999") {
            bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(series())
        }.status)
        // Untouched.
        assertEquals("9mm", client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().caliber)
    }

    @Test
    fun adminPutEditsAnyUsersSeries() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        val fixed = series(caliber = "22lr").copy(holes = listOf(Hole(1.0, 2.0, 6, false, 90.0)))

        assertEquals(HttpStatusCode.Unauthorized, client.put("/admin/series/$id") {
            contentType(ContentType.Application.Json); setBody(fixed)
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.put("/admin/series/999") {
            basicAuth("admin", ADMIN_PW); header("X-Admin", "1"); contentType(ContentType.Application.Json); setBody(fixed)
        }.status)

        val response = client.put("/admin/series/$id") {
            basicAuth("admin", ADMIN_PW); header("X-Admin", "1"); contentType(ContentType.Application.Json); setBody(fixed)
        }
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())

        val stored = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single()
        assertEquals("22lr", stored.caliber)
        assertEquals(fixed.holes, stored.holes)
    }

    @Test
    fun adminDeletesAnyUsersSeries() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val kept = client.createSeries(me.token)
        val doomed = client.createSeries(me.token)
        client.putImage(me.token, doomed, jpeg())
        assertTrue(imagesDir.resolve("$doomed.jpg").isFile)
        assertTrue("""<button id="delete" data-user="${me.userId}">""" in client.admin("/admin/series/$doomed").bodyAsText())

        assertEquals(HttpStatusCode.Unauthorized, client.delete("/admin/series/$doomed").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.delete("/admin/series/$doomed") { basicAuth("admin", "nope") }.status,
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.delete("/admin/series/999") { basicAuth("admin", ADMIN_PW); header("X-Admin", "1") }.status,
        )

        val response = client.delete("/admin/series/$doomed") { basicAuth("admin", ADMIN_PW); header("X-Admin", "1") }
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
        // Soft-deleted: the admin page still opens it, now offering Restore.
        assertTrue("""<button id="restore">""" in client.admin("/admin/series/$doomed").bodyAsText())
        assertTrue(imagesDir.resolve("$doomed.jpg").isFile)
        assertEquals(listOf(kept), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.id })
    }

    @Test
    fun adminDeletesAUserOutright() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val other = client.devAuth("""quote"and'apostrophe""")
        val mine = client.createSeries(me.token)
        client.putImage(me.token, mine, jpeg())
        val theirs = client.createSeries(other.token)

        val page = client.admin("/admin/users/${me.userId}").bodyAsText()
        assertTrue("""<button id="delete-user">Delete user</button> <span id="msg"></span>""" in page, page)
        // The confirmation names the user and their series count, and says it is final.
        assertTrue("Delete user me and their 1 series" in page, page)
        assertTrue("cannot be undone" in page, page)
        // A name carrying a quote is JSON-encoded into the script, so it cannot end the string early.
        val nasty = client.admin("/admin/users/${other.userId}").bodyAsText()
        assertTrue("""quote\"and'apostrophe""" in nasty, nasty)

        assertEquals(HttpStatusCode.Unauthorized, client.delete("/admin/users/${me.userId}").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.delete("/admin/users/${me.userId}") { basicAuth("admin", "nope") }.status,
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.delete("/admin/users/999") { basicAuth("admin", ADMIN_PW); header("X-Admin", "1") }.status,
        )

        val response = client.delete("/admin/users/${me.userId}") { basicAuth("admin", ADMIN_PW); header("X-Admin", "1") }
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())

        // Hard: the user, their session, their series and the JPEG are all gone, with nothing to restore.
        val users = client.admin("/admin").bodyAsText()
        assertTrue("/admin/users/${me.userId}" !in users, users)
        assertEquals(HttpStatusCode.NotFound, client.admin("/admin/users/${me.userId}").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/series") { bearerAuth(me.token) }.status)
        assertTrue(!imagesDir.resolve("$mine.jpg").isFile)
        assertEquals(0, sql { st ->
            st.executeQuery("SELECT COUNT(*) FROM series WHERE id = $mine").use { it.next(); it.getInt(1) }
        })
        // The other user is untouched.
        assertTrue("/admin/users/${other.userId}" in users, users)
        assertEquals(listOf(theirs), client.get("/series") { bearerAuth(other.token) }.body<List<Series>>().map { it.id })
    }

    @Test
    fun detectedPositionsAreStoredButNeverInferred() = apiTest { client ->
        val me = client.devAuth("me")
        // An old app build: detected ring, but no detectedX/Y at all.
        val old = Hole(1.0, 2.0, 9, false, 31.2, detectedRing = 9)
        val new = Hole(3.0, 4.0, 9, false, 31.2, 9, false, 5.0, 6.0)
        client.createSeries(me.token, series().copy(holes = listOf(old, new)))

        val stored = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().holes
        assertEquals(listOf(old, new), stored)
        assertEquals(null, stored[0].detectedX)
    }

    @Test
    fun theDetectorsBoxIsStoredAndASoftDeletedFalsePositiveKeepsIt() {
        val dbFile = File.createTempFile("markera-box", ".db").also { it.delete(); it.deleteOnExit() }
        val boxed = Hole(1.0, 2.0, 9, false, 31.2, 9, false, 1.0, 2.0, 20.0, 22.0, 0.61)
        val gone = Hole(5.0, 6.0, 0, false, 80.0, 7, false, 5.0, 6.0, 18.0, 19.0, 0.3, deleted = true)
        Db(dbFile.path).use { db ->
            val user = db.upsertUser("dev", "me", null)
            val id = db.insertSeries(user, "2026-09-06T12:34:56Z", "9mm", listOf(boxed, gone))
            assertEquals(listOf(boxed), db.getSeries(id)?.holes)
            assertEquals(listOf(boxed, gone), db.getSeries(id, includeDeleted = true)?.holes)
        }
        // Reopening is idempotent for the ALTER TABLE migration.
        Db(dbFile.path).use { }
    }

    @Test
    fun aRemovedDetectionIsStoredOnceAndAnUndoDropsItAgain() {
        val dbFile = File.createTempFile("markera-undo", ".db").also { it.delete(); it.deleteOnExit() }
        val keep = Hole(1.0, 2.0, 9, false, 31.2, 9, false, 1.0, 2.0)
        val gone = Hole(5.0, 6.0, 7, false, 80.0, 7, false, 5.0, 6.0)
        Db(dbFile.path).use { db ->
            val user = db.upsertUser("dev", "me", null)
            val id = db.insertSeries(user, "2026-09-06T12:34:56Z", "9mm", listOf(keep, gone))
            val removed = SeriesRequest("2026-09-06T12:34:56Z", "9mm", listOf(keep, gone.copy(deleted = true)))
            db.replaceSeries(id, removed)
            db.replaceSeries(id, removed)
            assertEquals(1, db.getSeries(id, includeDeleted = true)!!.holes.count { it.deleted })
            // The admin page's Undo: the hole is live again, so it is no false positive.
            db.replaceSeries(id, SeriesRequest("2026-09-06T12:34:56Z", "9mm", listOf(keep, gone)))
            assertEquals(listOf(keep, gone), db.getSeries(id, includeDeleted = true)?.holes)
        }
    }

    @Test
    fun theAdminEditorSendsARemovedDetectionAsDeleted() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token, series().copy(holes = listOf(Hole(1.0, 2.0, 9, false, 31.2, 9, false, 1.0, 2.0))))
        val page = client.admin("/admin/series/$id").bodyAsText()
        assertTrue("deleted: true, removed: undefined" in page, page)
        assertTrue("h.detectedRing != null" in page, page)
        // A hole whose delete was Undone carries `removed: false`; the server rejects unknown keys (400), so it is stripped too.
        assertTrue(": {removed: undefined}" in page, page)
    }

    @Test
    fun theTrainingExportIsAdminOnlyAndCoversEveryUsersPhotos() = apiTest(adminPassword = ADMIN_PW) { client ->
        val a = client.devAuth("a")
        val b = client.devAuth("b")
        val holes = listOf(
            Hole(100.0, 50.0, 9, false, 10.0, 9, false, 100.0, 50.0, 20.0, 20.0, 0.7),
            Hole(300.0, 80.0, 0, false, 10.0, 7, false, 300.0, 80.0, 20.0, 20.0, 0.4, deleted = true),
        )
        val ids = listOf(a, b).map { user ->
            val id = client.createSeries(user.token, series().copy(holes = holes))
            client.putImage(user.token, id, jpeg(), query = "?width=1000&height=500")
            id
        }
        val gone = client.createSeries(a.token, series().copy(holes = holes))
        client.putImage(a.token, gone, jpeg(), query = "?width=1000&height=500")
        client.delete("/series/$gone") { bearerAuth(a.token) }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/training-exports").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/admin/training-exports") { header("X-Admin", "1") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.adminWrite(HttpMethod.Post, "/admin/training-exports", xAdmin = false).status)
        assertTrue("/admin/training-exports" in client.admin("/admin").bodyAsText())

        val batch = client.exportNew()!!
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin/training-exports/$batch.zip").status)
        val entries = client.zipEntries("/admin/training-exports/$batch.zip")
        // Both users' photos, no soft-deleted series.
        assertEquals(
            (ids.flatMap { listOf("images/$it.jpg", "labels/$it.txt") } + "data.yaml").toSet(),
            entries.keys,
        )

        // ?format=cvat: the same photos with one annotations.xml, behind the same login.
        sql { it.executeUpdate("DELETE FROM exported_series") }
        val cvatBatch = client.exportNew("?format=cvat")!!
        val cvat = client.admin("/admin/training-exports/$cvatBatch.zip")
        assertEquals(HttpStatusCode.OK, cvat.status)
        assertTrue("markera-cvat-batch-$cvatBatch.zip" in cvat.headers[HttpHeaders.ContentDisposition].orEmpty())
        val cvatEntries = client.zipEntries("/admin/training-exports/$cvatBatch.zip", Charsets.UTF_8)
        assertEquals((ids.map { "images/$it.jpg" } + "annotations.xml").toSet(), cvatEntries.keys)
        val xml = cvatEntries.getValue("annotations.xml")
        ids.forEach { assertTrue("name=\"$it.jpg\" width=\"1000\" height=\"500\"" in xml, xml) }
        assertTrue("label=\"false_positive\"" !in xml && "label=\"hole\"" in xml, xml)
    }

    @Test fun `the default training export leaves out rejected series and approved only stays approved only`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("export-curation")
        val (approved, rejected, open) = List(3) {
            client.createSeries(auth.token).also { client.putImage(auth.token, it, jpeg(), query = "?width=100&height=100") }
        }
        client.adminWrite(HttpMethod.Post, "/admin/curate/$approved?status=approved")
        client.adminWrite(HttpMethod.Post, "/admin/curate/$rejected?status=rejected")
        suspend fun imagesIn(query: String) = client.exportAllAgain(query).keys.filter { it.startsWith("images/") }.toSet()

        assertEquals(setOf("images/$approved.jpg", "images/$open.jpg"), imagesIn(""))
        assertEquals(setOf("images/$approved.jpg"), imagesIn("?approved=1"))
        // A rejected series approved later is back in the default export.
        client.adminWrite(HttpMethod.Post, "/admin/curate/$rejected?status=approved")
        assertEquals(setOf("images/$approved.jpg", "images/$rejected.jpg", "images/$open.jpg"), imagesIn(""))
        // A skipped series waits for approval: in neither export until then, in both once approved.
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Post, "/admin/curate/$open/skip").status)
        assertEquals(setOf("images/$approved.jpg", "images/$rejected.jpg"), imagesIn(""))
        assertEquals(setOf("images/$approved.jpg", "images/$rejected.jpg"), imagesIn("?approved=1"))
        client.adminWrite(HttpMethod.Post, "/admin/curate/$open?status=approved")
        assertEquals(setOf("images/$approved.jpg", "images/$rejected.jpg", "images/$open.jpg"), imagesIn(""))
    }

    @Test fun `a series is exported once and a batch downloads again exactly as it went out`() = apiTest(adminPassword = ADMIN_PW) { client ->
        val auth = client.devAuth("export-once")
        val hole = Hole(100.0, 50.0, 9, false, 10.0, 9, false, 100.0, 50.0, 20.0, 20.0, 0.7)
        val (first, second, legacy) = List(3) {
            client.createSeries(auth.token, series().copy(holes = listOf(hole)))
                .also { client.putImage(auth.token, it, jpeg(), query = "?width=1000&height=500") }
        }
        listOf(first, second, legacy).forEach { client.adminWrite(HttpMethod.Post, "/admin/curate/$it?status=approved") }

        // Exported before tracking: recorded once, unknown ids and repeats skipped, nothing to download.
        val legacyPost = client.post("/admin/training-exports/legacy") {
            basicAuth("admin", ADMIN_PW); header("X-Admin", "1"); setBody("$legacy, 99999\n$legacy")
        }
        val legacyBatch = kotlinx.serialization.json.Json.parseToJsonElement(legacyPost.bodyAsText()).jsonObject
        assertEquals(1, legacyBatch.getValue("count").jsonPrimitive.int)
        assertEquals(HttpStatusCode.NotFound, client.admin("/admin/training-exports/${legacyBatch.getValue("id").jsonPrimitive.long}.zip").status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/admin/training-exports/legacy") { basicAuth("admin", ADMIN_PW); setBody("$first") }.status)

        val batch = client.exportNew("?approved=1&format=cvat")!!
        val before = client.zipEntries("/admin/training-exports/$batch.zip", Charsets.UTF_8)
        assertEquals(setOf("images/$first.jpg", "images/$second.jpg", "annotations.xml"), before.keys)

        // Already exported, in any format: nothing new, whatever was asked for.
        assertEquals(null, client.exportNew("?approved=1&format=cvat"))
        assertEquals(null, client.exportNew("?approved=1"))
        assertEquals(null, client.exportNew())

        // The user moves the hole afterwards: the batch still downloads the holes as they were exported.
        client.put("/series/$first") {
            bearerAuth(auth.token); contentType(ContentType.Application.Json)
            setBody(series().copy(holes = listOf(hole.copy(x = 400.0))))
        }
        assertEquals(before, client.zipEntries("/admin/training-exports/$batch.zip", Charsets.UTF_8))

        // A new series goes into the next batch on its own.
        val third = client.createSeries(auth.token, series().copy(holes = listOf(hole)))
        client.putImage(auth.token, third, jpeg(), query = "?width=1000&height=500")
        val next = client.exportNew()!!
        assertEquals(setOf("images/$third.jpg"), client.zipEntries("/admin/training-exports/$next.zip").keys.filter { it.startsWith("images/") }.toSet())
        val page = client.admin("/admin/training-exports").bodyAsText()
        assertTrue("/admin/training-exports/$batch.zip" in page && "/admin/training-exports/$next.zip" in page, page)
        assertTrue("exported before tracking" in page, page)
        assertEquals(HttpStatusCode.NotFound, client.admin("/admin/training-exports/12345.zip").status)

        // Deleting the account takes its frozen copies too.
        client.adminWrite(HttpMethod.Delete, "/admin/users/${auth.userId}")
        sql { st -> st.executeQuery("SELECT COUNT(*) FROM exported_series").use { it.next(); assertEquals(0, it.getInt(1)) } }
        assertEquals(emptySet(), client.zipEntries("/admin/training-exports/$batch.zip", Charsets.UTF_8).keys.filter { it.startsWith("images/") }.toSet())
    }

    @Test
    fun geometryRoundTripsAndIsOptional() = apiTest { client ->
        val me = client.devAuth("me")
        val geometry = Geometry(611.2, 720.5, 610.0, 722.0, 402.5, 388.1, 0.12)
        val withGeometry = client.createSeries(me.token, series().copy(geometry = geometry))
        val without = client.createSeries(me.token)

        val stored = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().associateBy { it.id }
        assertEquals(geometry, stored[withGeometry]?.geometry)
        assertEquals(null, stored[without]?.geometry)

        // PUT sets it on the series that had none.
        val moved = geometry.copy(centreX = 600.0)
        assertEquals(HttpStatusCode.NoContent, client.put("/series/$without") {
            bearerAuth(me.token); contentType(ContentType.Application.Json)
            setBody(series().copy(geometry = moved))
        }.status)
        val reread = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().associateBy { it.id }
        assertEquals(moved, reread[without]?.geometry)
    }

    @Test
    fun tagRoundTripsAndAChangeReachesTheDelta() = apiTest { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token, series().copy(tag = "träning"))
        val stored = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single()
        assertEquals("träning", stored.tag)

        tick()
        assertEquals(HttpStatusCode.NoContent, client.put("/series/$id") {
            bearerAuth(me.token); contentType(ContentType.Application.Json)
            setBody(series().copy(tag = "tävling"))
        }.status)
        // Retagging must move updated_at, or the user's other device never learns about it.
        val delta = client.get("/series?since=${stored.updatedAt}") { bearerAuth(me.token) }.body<List<Series>>()
        assertEquals(listOf("tävling"), delta.map { it.tag })
        assertTrue(delta.single().updatedAt > stored.updatedAt)
    }

    @Test
    fun theAdminEditorOffersTheOwnersTagsAndRetags() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val other = client.devAuth("other")
        client.createSeries(me.token, series().copy(tag = "bana 3"))
        client.createSeries(other.token, series().copy(tag = "other users tag"))
        val id = client.createSeries(me.token, series())

        val editor = client.admin("/admin/series/$id").bodyAsText()
        assertTrue(editor.contains("""<input id="tag" value="""""), editor)
        listOf("träning", "tävling", "bana 3").forEach { assertTrue(editor.contains("""<option value="$it">"""), it) }
        assertFalse(editor.contains("other users tag"))

        assertEquals(HttpStatusCode.NoContent,
            client.adminWrite(HttpMethod.Put, "/admin/series/$id", series().copy(tag = "bana 3")).status)
        assertEquals(listOf("bana 3", "bana 3"),
            client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.tag })
        assertTrue(client.admin("/admin/series/$id").bodyAsText().contains("""<input id="tag" value="bana 3""""))
    }

    @Test
    fun theAdminSeriesPageStepsThroughTheOwnersSeries() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val other = client.devAuth("other")
        val first = client.createSeries(me.token, series())
        client.createSeries(other.token, series())
        val middle = client.createSeries(me.token, series())
        val last = client.createSeries(me.token, series())
        // A soft-deleted series is a row of the user page too, so the walk passes through it.
        client.delete("/series/$middle") { bearerAuth(me.token) }

        val page = client.admin("/admin/series/$middle").bodyAsText()
        assertTrue(page.contains("""<button onclick="location.href='/admin/series/$first'">&larr; previous (#$first)</button>"""), page)
        assertTrue(page.contains("""<button onclick="location.href='/admin/series/$last'">next (#$last) &rarr;</button>"""), page)
        val oldest = client.admin("/admin/series/$first").bodyAsText()
        assertTrue(oldest.contains("<button disabled>&larr; previous</button>"), oldest)
        assertTrue(oldest.contains("""next (#$middle)"""), oldest)
        assertTrue(client.admin("/admin/series/$last").bodyAsText().contains("<button disabled>next &rarr;</button>"))
    }

    @Test
    fun aSeriesPostedWithoutATagIsUntagged() = apiTest { client ->
        val me = client.devAuth("me")
        // The shape an app build from before tags posts: no `tag` field at all.
        val response = client.post("/series") {
            bearerAuth(me.token)
            setBody(
                TextContent(
                    """{"timestamp":"2026-09-06T12:34:56Z","caliber":"9mm","holes":[{"ring":5,"innerTen":false}]}""",
                    ContentType.Application.Json,
                )
            )
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        assertEquals(null, client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().tag)
    }

    @Test
    fun tagsAreTrimmedAndABlankOneIsNoTag() = apiTest { client ->
        val me = client.devAuth("me")
        val padded = client.createSeries(me.token, series().copy(tag = "  tävling  "))
        val blank = client.createSeries(me.token, series().copy(tag = "   "))

        val stored = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().associateBy { it.id }
        assertEquals("tävling", stored[padded]?.tag)
        assertEquals(null, stored[blank]?.tag)
        // And not as an empty string in the database either: untagged has exactly one representation.
        assertEquals(0, sql { st ->
            st.executeQuery("SELECT COUNT(*) FROM series WHERE tag = ''").use { it.next(); it.getInt(1) }
        })
    }

    @Test
    fun anyTagIsAcceptedExceptAnOverLongOne() = apiTest { client ->
        val me = client.devAuth("me")
        // Free text, no server-side vocabulary: a tag nobody has ever sent before is just a tag.
        client.createSeries(me.token, series().copy(tag = "banan 3, vinterserie"))
        client.createSeries(me.token, series().copy(tag = "a".repeat(MAX_TAG_LENGTH)))

        val tooLong = client.post("/series") {
            bearerAuth(me.token); contentType(ContentType.Application.Json)
            setBody(series().copy(tag = "a".repeat(MAX_TAG_LENGTH + 1)))
        }
        assertEquals(HttpStatusCode.BadRequest, tooLong.status)
        assertTrue(tooLong.body<ErrorResponse>().error.isNotEmpty())

        assertEquals(
            listOf("a".repeat(MAX_TAG_LENGTH), "banan 3, vinterserie"),
            client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.tag },
        )
    }

    @Test
    fun adminDrawsTheGeometryWhenThereIsOne() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val plain = client.createSeries(me.token)
        val drawn = client.createSeries(
            me.token,
            series().copy(geometry = Geometry(50.0, 100.0, 50.0, 100.0, 40.0, 30.0, 0.0)),
        )
        for (id in listOf(plain, drawn)) client.putImage(me.token, id, jpeg(64), query = "?width=100&height=200")

        val page = client.admin("/admin/series/$drawn").bodyAsText()
        assertTrue("""<svg class="geom" viewBox="0 0 100 200"""" in page, page)
        assertTrue("""<ellipse cx="50" cy="100" rx="40" ry="30"""" in page, page)
        assertTrue(""""ringSemiMajor":40.0""" in page, page)

        val bare = client.admin("/admin/series/$plain").bodyAsText()
        // No ring drawn server-side; the editor still offers its ring handles (and the caliber sizes for them).
        assertTrue("""<svg class="geom"""" !in bare && "<ellipse cx=" !in bare, bare)
        assertTrue("""data-cal="{""" in bare && "data-pctmm" !in bare && "Drag the orange dots" in bare, bare)
    }

    @Test
    fun invalidSeriesAreRejected() = apiTest { client ->
        val token = client.devAuth("me").token
        val hole = Hole(1.0, 2.0, 9, false, 31.2)
        val bad = listOf(
            series(caliber = "<b>"),
            series(caliber = ""),
            series(caliber = "x".repeat(17)),
            series().copy(holes = emptyList()),
            series().copy(holes = List(MAX_HOLES + 1) { hole }),
            // Only removed detections: nothing left to store.
            series().copy(holes = listOf(hole.copy(deleted = true))),
            series().copy(holes = listOf(hole) + List(MAX_DELETED_HOLES + 1) { hole.copy(deleted = true) }),
            series().copy(holes = listOf(hole.copy(ring = 11))),
            series().copy(holes = listOf(hole.copy(ring = -1))),
            series().copy(holes = listOf(hole.copy(ring = 9, innerTen = true))),
            series().copy(holes = listOf(hole.copy(detectedRing = 12))),
            series().copy(holes = listOf(hole.copy(detectedRing = 9, detectedInnerTen = true))),
            series().copy(holes = listOf(hole.copy(x = Double.NaN))),
            series().copy(holes = listOf(hole.copy(distanceMm = Double.POSITIVE_INFINITY))),
            series().copy(holes = listOf(hole.copy(distanceMm = -1.0))),
            series(timestamp = "yesterday"),
            series().copy(geometry = Geometry(1.0, 2.0, 1.0, 2.0, 40.0, 0.0, 0.0)),
        )
        for (request in bad) {
            val response = client.post("/series") {
                bearerAuth(token); contentType(ContentType.Application.Json); setBody(request)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, "expected 400 for $request")
            assertTrue(response.body<ErrorResponse>().error.isNotEmpty())
        }
        // Removed detections do not count toward the live-hole cap.
        val noisy = series().copy(holes = List(MAX_HOLES) { hole } + List(20) { hole.copy(deleted = true) })
        val ok = client.post("/series") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(noisy)
        }
        assertEquals(HttpStatusCode.Created, ok.status, ok.bodyAsText())
    }

    /**
     * Issue #41: a detector box that cannot be one (size not positive or past [MAX_DETECTED_BOX_PX], confidence
     * outside 0..1) is dropped, not stored: the series still saves, and the export then uses the caliber box.
     */
    @Test
    fun implausibleDetectorBoxesAreNulledNotStored() = apiTest { client ->
        val me = client.devAuth("me")
        val base = Hole(100.0, 200.0, 9, false, 31.2, 9, false, 100.0, 200.0)
        val good = base.copy(detectedW = 24.0, detectedH = 22.0, detectedConf = 0.75)
        val holes = listOf(
            good,
            base.copy(detectedW = -5.0, detectedH = 20.0, detectedConf = 0.5),               // negative width
            base.copy(detectedW = 20.0, detectedH = 0.0, detectedConf = 0.5),                // zero height
            base.copy(detectedW = 1e9, detectedH = 20.0, detectedConf = 0.5),                // absurdly large
            base.copy(detectedW = 20.0, detectedH = 20.0, detectedConf = 1.5),               // conf above 1
            base.copy(detectedW = 20.0, detectedH = 20.0, detectedConf = -0.1),              // conf below 0
            base.copy(detectedW = MAX_DETECTED_BOX_PX, detectedH = 1.0, detectedConf = 1.0), // the limits are fine
        )
        val expected = listOf(
            good,
            base.copy(detectedConf = 0.5),
            base.copy(detectedConf = 0.5),
            base.copy(detectedConf = 0.5),
            base.copy(detectedW = 20.0, detectedH = 20.0),
            base.copy(detectedW = 20.0, detectedH = 20.0),
            holes.last(),
        )
        val response = client.post("/series") {
            bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(series().copy(holes = holes))
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        val id = response.body<IdResponse>().id
        assertEquals(expected, client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().holes)

        // An edit goes through the same gate.
        val edited = client.put("/series/$id") {
            bearerAuth(me.token); contentType(ContentType.Application.Json)
            setBody(series().copy(holes = listOf(good.copy(detectedW = 0.0, detectedConf = 2.0))))
        }
        assertEquals(HttpStatusCode.NoContent, edited.status, edited.bodyAsText())
        assertEquals(listOf(base), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().holes)
    }

    /** No vocabulary on the server: every label the app has, and one it has not yet, are all just labels. */
    @Test
    fun calibersAreCheckedByShape() = apiTest { client ->
        val labels = listOf(
            "-",
            "22lr", "22wmr", "17hmr",
            "32", "380", "9mm", "38", "357", "40", "10mm", "44", "45",
            "223", "243", "6.5x55", "6.5cm", "270", "308", "30-06", "7.62x39", "8x57", "9.3x62", "300wm",
            "50bmg", "5,6 mm / .22",
        )
        val token = client.devAuth("me").token
        for (caliber in labels) {
            val response = client.post("/series") {
                bearerAuth(token); contentType(ContentType.Application.Json); setBody(series(caliber = caliber))
            }
            assertEquals(HttpStatusCode.Created, response.status, "expected 201 for caliber '$caliber'")
        }
        assertEquals(
            labels.toSet(),
            client.get("/series") { bearerAuth(token) }.body<List<Series>>().map { it.caliber }.toSet(),
        )
    }

    @Test
    fun signInBodiesOverTheAuthCapAre413() = apiTest { client ->
        val huge = TextContent("""{"subject":"${"a".repeat(MAX_AUTH_BYTES)}"}""", ContentType.Application.Json)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/auth/dev") { setBody(huge) }.status)
    }

    @Test
    fun seriesBodyOverOneMegabyteIs413() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        // Valid in every way but its size: a tag this long would be a 400, but the cap answers before decoding.
        val huge = """{"timestamp":"2026-09-06T12:34:56Z","caliber":"9mm","holes":[{"ring":5,"innerTen":false}],""" +
            """"tag":"${"a".repeat(MAX_SERIES_BYTES)}"}"""
        val post = client.post("/series") { bearerAuth(me.token); setBody(TextContent(huge, ContentType.Application.Json)) }
        assertEquals(HttpStatusCode.PayloadTooLarge, post.status)
        val put = client.put("/series/$id") { bearerAuth(me.token); setBody(TextContent(huge, ContentType.Application.Json)) }
        assertEquals(HttpStatusCode.PayloadTooLarge, put.status)
        val admin = client.put("/admin/series/$id") {
            basicAuth("admin", ADMIN_PW); header("X-Admin", "1"); setBody(TextContent(huge, ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, admin.status)
        assertEquals(listOf(id), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.id })
    }

    @Test
    fun imageMustBeANonEmptyJpeg() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        assertEquals(HttpStatusCode.BadRequest, client.putImage(me.token, id, ByteArray(0)).status)
        assertEquals(HttpStatusCode.BadRequest, client.putImage(me.token, id, "GIF89a...".toByteArray()).status)
        assertEquals(emptyList(), imagesDir.listFiles().orEmpty().map { it.name })

        assertEquals(HttpStatusCode.NoContent, client.putImage(me.token, id, jpeg()).status)
        // Only the image itself: the temp file it was written through is gone.
        assertEquals(listOf("$id.jpg"), imagesDir.listFiles().orEmpty().map { it.name })

        for (response in listOf(client.get("/series/$id/image") { bearerAuth(me.token) }, client.admin("/admin/series/$id/image"))) {
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("nosniff", response.headers["X-Content-Type-Options"])
        }
    }

    @Test
    fun sessionsAreStoredHashed() = apiTest { client ->
        val me = client.devAuth("me")
        val stored = sql { st -> st.executeQuery("SELECT token FROM sessions").use { it.next(); it.getString(1) } }
        assertEquals(sha256(me.token), stored)
        assertTrue(stored != me.token)
        assertEquals(HttpStatusCode.OK, client.get("/series") { bearerAuth(me.token) }.status)
        // The stored hash is not itself a token.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/series") { bearerAuth(stored) }.status)
    }

    @Test
    fun sessionExpiresAfter90IdleDays() = apiTest { client ->
        val idle = client.devAuth("idle")
        val active = client.devAuth("active")
        sql {
            it.executeUpdate("UPDATE sessions SET last_used_at = datetime('now', '-91 days') WHERE token = '${sha256(idle.token)}'")
            it.executeUpdate("UPDATE sessions SET last_used_at = datetime('now', '-89 days') WHERE token = '${sha256(active.token)}'")
        }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/series") { bearerAuth(idle.token) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/series") { bearerAuth(active.token) }.status)
        // Using it slid the expiry to now.
        val idleDays = sql { st ->
            st.executeQuery(
                "SELECT julianday('now') - julianday(last_used_at) FROM sessions WHERE token = '${sha256(active.token)}'"
            ).use { it.next(); it.getDouble(1) }
        }
        assertTrue(idleDays < 1, "last_used_at not bumped: $idleDays days")
        // A new login prunes the expired row.
        client.devAuth("someone")
        assertEquals(0, sql { st ->
            st.executeQuery("SELECT COUNT(*) FROM sessions WHERE token = '${sha256(idle.token)}'").use { it.next(); it.getInt(1) }
        })
    }

    @Test
    fun oldDatabasesGainTheSessionExpiryColumn() {
        val dbFile = File.createTempFile("markera-old-sessions", ".db").also { it.delete(); it.deleteOnExit() }
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { conn ->
            conn.createStatement().use { st ->
                st.executeUpdate(
                    """CREATE TABLE users (
                         id INTEGER PRIMARY KEY AUTOINCREMENT,
                         provider TEXT NOT NULL, subject TEXT NOT NULL, created_at TEXT NOT NULL,
                         UNIQUE(provider, subject))"""
                )
                st.executeUpdate(
                    """CREATE TABLE sessions (
                         token TEXT PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id), created_at TEXT NOT NULL)"""
                )
                st.executeUpdate("INSERT INTO users(provider, subject, created_at) VALUES ('google', 'old', 'then')")
                // A year-old plain-text session: the migration must not expire it.
                st.executeUpdate("INSERT INTO sessions VALUES ('old-token', 1, datetime('now', '-365 days'))")
            }
        }
        Db(dbFile.path).use { db ->
            assertEquals(1L, db.userForToken("old-token"))
            // Stored as the hash from now on, and the hash is not itself a token.
            assertEquals(null, db.userForToken(sha256("old-token")))
        }
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { conn ->
            conn.createStatement().executeQuery("SELECT token FROM sessions").use { rs ->
                assertTrue(rs.next()); assertEquals(sha256("old-token"), rs.getString(1))
            }
        }
        // Reopening must not hash the hash.
        Db(dbFile.path).use { db -> assertEquals(1L, db.userForToken("old-token")) }
    }

    @Test
    fun adminShowsWhenAUserLastUsedTheApp() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        sql { it.executeUpdate("UPDATE users SET last_used_at = '2020-01-01 00:00:00'") }
        // An app open is an authenticated request.
        assertEquals(HttpStatusCode.OK, client.get("/series") { bearerAuth(me.token) }.status)
        val today = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault()).format(Instant.now())
        assertTrue("<td>0</td><td>$today " in client.admin("/admin").bodyAsText())
        // Sign-out drops the session, not the stamp.
        assertEquals(HttpStatusCode.NoContent, client.delete("/auth/session") { bearerAuth(me.token) }.status)
        val users = client.admin("/admin").bodyAsText()
        assertTrue("<td>0</td><td>$today " in users, users)
    }

    @Test
    fun oldDatabasesBackfillLastUsedFromSessions() {
        val dbFile = File.createTempFile("markera-old-users", ".db").also { it.delete(); it.deleteOnExit() }
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { conn ->
            conn.createStatement().use { st ->
                st.executeUpdate(
                    """CREATE TABLE users (
                         id INTEGER PRIMARY KEY AUTOINCREMENT,
                         provider TEXT NOT NULL, subject TEXT NOT NULL, created_at TEXT NOT NULL, name TEXT,
                         UNIQUE(provider, subject))"""
                )
                st.executeUpdate(
                    """CREATE TABLE sessions (
                         token TEXT PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id),
                         created_at TEXT NOT NULL, last_used_at TEXT NOT NULL)"""
                )
                st.executeUpdate("INSERT INTO users(provider, subject, created_at) VALUES ('google', 'active', 'then')")
                st.executeUpdate("INSERT INTO users(provider, subject, created_at) VALUES ('google', 'signedOut', 'then')")
                st.executeUpdate("INSERT INTO sessions VALUES ('a', 1, 'then', '2026-01-01 10:00:00')")
                st.executeUpdate("INSERT INTO sessions VALUES ('b', 1, 'then', '2026-02-01 10:00:00')")
            }
        }
        repeat(2) { // reopening changes nothing
            Db(dbFile.path).use { db ->
                assertEquals("2026-02-01 10:00:00", db.getUser(1)?.lastUsedAt)
                assertEquals(null, db.getUser(2)?.lastUsedAt)
            }
        }
    }

    @Test
    fun signOutRevokesTheSession() = apiTest { client ->
        val me = client.devAuth("me")
        val otherDevice = client.devAuth("me")
        assertEquals(HttpStatusCode.Unauthorized, client.delete("/auth/session").status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/auth/session") { bearerAuth(me.token) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/series") { bearerAuth(me.token) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.delete("/auth/session") { bearerAuth(me.token) }.status)
        // Only that session: the same user signed in elsewhere stays signed in.
        assertEquals(HttpStatusCode.OK, client.get("/series") { bearerAuth(otherDevice.token) }.status)
    }

    @Test
    fun adminBlobEscapesEveryLessThan() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token, series().copy(tag = "<!--<script>"))
        val page = client.admin("/admin/series/$id").bodyAsText()
        assertTrue("<!--<script>" !in page, page)
        assertTrue(""""tag":"\u003c!--\u003cscript>"""" in page, page)
    }

    @Test
    fun adminWritesNeedTheXAdminHeader() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        val deleted = client.createSeries(me.token)
        client.delete("/series/$deleted") { bearerAuth(me.token) }
        val edit = series(caliber = "22lr")

        for ((method, path) in listOf(
            HttpMethod.Put to "/admin/series/$id",
            HttpMethod.Delete to "/admin/series/$id",
            HttpMethod.Post to "/admin/series/$deleted/restore",
            HttpMethod.Delete to "/admin/users/${me.userId}",
        )) {
            val body = if (method == HttpMethod.Put) edit else null
            assertEquals(HttpStatusCode.Forbidden, client.adminWrite(method, path, body, xAdmin = false).status, "$method $path")
        }
        // Nothing changed.
        assertEquals(listOf(id to "9mm"), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.id to it.caliber })

        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Put, "/admin/series/$id", edit).status)
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Post, "/admin/series/$deleted/restore").status)
        assertEquals(listOf(deleted to "9mm", id to "22lr"), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.id to it.caliber })
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Delete, "/admin/series/$id").status)
        assertEquals(HttpStatusCode.NoContent, client.adminWrite(HttpMethod.Delete, "/admin/users/${me.userId}").status)
    }

    @Test
    fun replaceSeriesIsAtomic() = apiTest { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        sql { it.executeUpdate("CREATE TRIGGER no_holes BEFORE INSERT ON holes BEGIN SELECT RAISE(ABORT, 'x'); END") }

        val put = client.put("/series/$id") {
            bearerAuth(me.token); contentType(ContentType.Application.Json)
            setBody(series(timestamp = "2026-01-01T00:00:00Z", caliber = "22lr"))
        }
        assertEquals(HttpStatusCode.InternalServerError, put.status)
        val post = client.post("/series") {
            bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(series())
        }
        assertEquals(HttpStatusCode.InternalServerError, post.status)

        sql { it.executeUpdate("DROP TRIGGER no_holes") }
        // Neither half-landed: the series kept its fields and holes, and no hole-less series appeared.
        val stored = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single()
        assertEquals(Triple(id, "9mm", "2026-09-06T12:34:56Z"), Triple(stored.id, stored.caliber, stored.timestamp))
        assertEquals(series().holes, stored.holes)
    }

    @Test
    fun seriesNeedsAValidBearerToken() = apiTest { client ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/series").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/series") { bearerAuth("nope") }.status)
        val post = client.post("/series") {
            bearerAuth("nope"); contentType(ContentType.Application.Json); setBody(series())
        }
        assertEquals(HttpStatusCode.Unauthorized, post.status)
    }

    @Test
    fun imageRoundTripsAndShowsUpInTheSeriesList() = apiTest { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        assertEquals(listOf(false), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.hasImage })

        val image = jpeg(4096).also { for (i in 2 until it.size) it[i] = (i % 251).toByte() }
        assertEquals(HttpStatusCode.NoContent, client.putImage(me.token, id, image).status)

        val download = client.get("/series/$id/image") { bearerAuth(me.token) }
        assertEquals(HttpStatusCode.OK, download.status)
        assertEquals(ContentType.Image.JPEG, download.contentType()?.withoutParameters())
        assertContentEquals(image, download.bodyAsBytes())
        assertEquals(listOf(true), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.hasImage })
    }

    @Test
    fun imagesOfOtherUsersAndUnknownSeriesAre404() = apiTest { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        client.putImage(me.token, id, jpeg())
        val stranger = client.devAuth("stranger").token

        for (target in listOf(id, 999L)) {
            assertEquals(HttpStatusCode.NotFound, client.putImage(stranger, target, jpeg()).status)
            assertEquals(HttpStatusCode.NotFound, client.get("/series/$target/image") { bearerAuth(stranger) }.status)
        }
        assertEquals(HttpStatusCode.NotFound, client.get("/series/999/image") { bearerAuth(me.token) }.status)
        // The owner's image survived the strangers' attempts.
        assertContentEquals(jpeg(), client.get("/series/$id/image") { bearerAuth(me.token) }.bodyAsBytes())
    }

    @Test
    fun missingImageIs404() = apiTest { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        val response = client.get("/series/$id/image") { bearerAuth(me.token) }
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals("no image", response.body<ErrorResponse>().error)
    }

    @Test
    fun imageUploadRejectsWrongTypeAndOversizedBodies() = apiTest { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)

        val wrongType = client.putImage(me.token, id, "not a jpeg".toByteArray(), ContentType.Text.Plain)
        assertEquals(HttpStatusCode.UnsupportedMediaType, wrongType.status)

        val tooBig = client.putImage(me.token, id, ByteArray(MAX_IMAGE_BYTES + 1))
        assertEquals(HttpStatusCode.PayloadTooLarge, tooBig.status)

        assertEquals(emptyList(), imagesDir.listFiles().orEmpty().map { it.name })
        assertEquals(HttpStatusCode.NotFound, client.get("/series/$id/image") { bearerAuth(me.token) }.status)
    }

    @Test
    fun imageRoutesNeedAValidBearerToken() = apiTest { client ->
        val id = client.createSeries(client.devAuth("me").token)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/series/$id/image").status)
        val post = client.post("/series/$id/image") {
            contentType(ContentType.Image.JPEG); setBody(jpeg())
        }
        assertEquals(HttpStatusCode.Unauthorized, post.status)
    }

    @Test
    fun adminPagesShowUsersSeriesAndImages() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val other = client.devAuth("other")
        val mySeries = client.createSeries(me.token)
        client.createSeries(other.token)
        val image = jpeg(64).also { for (i in 2 until it.size) it[i] = i.toByte() }
        client.putImage(me.token, mySeries, image)

        val users = client.admin("/admin").bodyAsText()
        assertTrue("me" in users && "other" in users, users)
        // Two dev users, one series each.
        assertEquals(2, Regex("<td>1</td><td>[^<]*</td></tr>").findAll(users).count(), users)

        val userPage = client.admin("/admin/users/${me.userId}").bodyAsText()
        assertTrue("9mm" in userPage, userPage)
        assertTrue("<td>19</td>" in userPage, "expected the 9+10 ring total: $userPage")
        assertTrue("""<a href="/admin/series/$mySeries">""" in userPage, userPage)

        val seriesPage = client.admin("/admin/series/$mySeries").bodyAsText()
        // Whole millimetres, and the X hole (manual, so no empty option) has X selected.
        assertTrue("<td>31</td>" in seriesPage, seriesPage)
        assertTrue("""<option value="X" selected>X</option>""" in seriesPage, seriesPage)
        assertTrue("""<img src="/admin/series/$mySeries/image">""" in seriesPage, seriesPage)
        // Uploaded without the frame size, so the photo shows but carries no markers.
        assertTrue("""class="hit"""" !in seriesPage, seriesPage)

        // Whole rows navigate; the id cell keeps its link for the no-JS case.
        assertTrue("""<tr onclick="location.href='/admin/users/${me.userId}'">""" in users, users)
        assertTrue("""<tr onclick="location.href='/admin/series/$mySeries'">""" in userPage, userPage)

        val download = client.admin("/admin/series/$mySeries/image")
        assertEquals(HttpStatusCode.OK, download.status)
        assertContentEquals(image, download.bodyAsBytes())
    }

    @Test
    fun adminUsersPageCanSortAndFilter() = apiTest(adminPassword = ADMIN_PW) { client ->
        client.devAuth("me")
        val users = client.admin("/admin").bodyAsText()
        for (c in 0..5) assertTrue("""<input data-col="$c" size="8">""" in users, users)
        assertTrue("<th>last used</th>" in users, users)
        assertTrue("""<tr class="sortable">""" in users, users)
        assertTrue("<script>" in users && "localeCompare" in users, users)
        assertTrue("""<input type="checkbox" id="hide-empty">""" in users, users)
        assertTrue("hideEmpty" in users, users)
    }

    @Test
    fun adminUsersPageCountsUsersPerProvider() = apiTest(adminPassword = ADMIN_PW) { client ->
        client.devAuth("a")
        val one = client.admin("/admin").bodyAsText()
        assertTrue("""<p id="user-counts">1 user, 0 series, 0 holes, by sign-in provider: dev 1</p>""" in one, one)
        val b = client.devAuth("b")
        // Two live series of two holes each; a deleted series and its holes are not counted.
        client.createSeries(b.token, series())
        client.createSeries(b.token, series())
        val gone = client.createSeries(b.token, series())
        client.delete("/series/$gone") { bearerAuth(b.token) }
        val users = client.admin("/admin").bodyAsText()
        assertTrue("""<p id="user-counts">2 users, 2 series, 4 holes, by sign-in provider: dev 2</p>""" in users, users)
    }

    @Test
    fun adminShowsTheLoginNameFormatsNumbersAndTimestamps() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("alice")
        val id = client.createSeries(
            me.token,
            series().copy(holes = listOf(Hole(1.23456, 4.25, 9, false, 31.2))),
        )

        // The dev login stores the subject as the name: linked subject cell plus a plain name cell.
        val users = client.admin("/admin").bodyAsText()
        assertTrue("""<td><a href="/admin/users/${me.userId}">alice</a></td><td>alice</td>""" in users, users)

        val seriesPage = client.admin("/admin/series/$id").bodyAsText()
        // x, y and distanceMm are rounded to whole numbers: 1.23456 -> 1, 4.25 -> 4, 31.2 -> 31.
        assertTrue("<td>1</td><td>4</td>" in seriesPage, seriesPage)
        assertTrue("<td>31</td>" in seriesPage, seriesPage)

        val local = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
            .format(Instant.parse("2026-09-06T12:34:56Z"))
        assertTrue(local in seriesPage, "expected '$local' in $seriesPage")
        // The editor's primary timestamp is local; raw persisted values also appear inside audit details.
        assertEquals(1, Regex("2026-09-06T12:34:56Z").findAll(seriesPage.substringBefore("<h2>Tracked changes")).count(), seriesPage)
    }

    @Test
    fun adminSeriesPageIsAnEditor() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(
            me.token,
            series().copy(
                holes = listOf(
                    Hole(25.0, 50.0, 9, false, 31.2, 9, false, 25.0, 50.0),    // detected, unedited
                    Hole(30.0, 60.0, 10, true, 8.0, 8, false, 30.0, 60.0),     // detected 8, confirmed X
                    Hole(75.0, 50.0, 7, false, 60.0),                          // manual: no detection
                ),
            ),
        )
        client.putImage(me.token, id, jpeg(64), query = "?width=100&height=200")

        val page = client.admin("/admin/series/$id").bodyAsText()
        // The starting state the script edits, holes and frame size included.
        assertTrue("""<script type="application/json" id="series" data-put="/admin/series/$id">""" in page, page)
        assertTrue(""""detectedX":25.0""" in page && """"imageWidth":100""" in page, page)
        assertTrue("<th>detected</th><th>manual</th>" in page, page)
        // Unedited detection: plain detected cell, and the manual select sits on its empty option.
        assertTrue(
            """<tr data-i="0"><td>a</td><td>25</td><td>50</td><td>9</td>""" +
                """<td><select class="manual"><option value="" selected></option>""" in page,
            page,
        )
        // Overridden: the detected cell is struck through and the confirmed X is selected.
        assertTrue(
            """<tr data-i="1"><td>b</td><td>30</td><td>60</td><td class="dim">8</td>""" +
                """<td><select class="manual"><option value=""></option>""" in page,
            page,
        )
        assertTrue("""<option value="X" selected>X</option>""" in page, page)
        // Manual hole: nothing detected, and no empty option to fall back to.
        assertTrue(
            """<tr data-i="2"><td>c</td><td>75</td><td>50</td><td></td>""" +
                """<td><select class="manual"><option value="0">0</option>""" in page,
            page,
        )
        assertTrue("""<option value="7" selected>7</option>""" in page, page)
        // One manual select per hole, plus the blank one in the row template.
        assertEquals(4, Regex("""<select class="manual">""").findAll(page).count(), page)
        // No Save button: the script PUTs after every edit.
        assertTrue("""id="save"""" !in page, page)
        assertTrue("function save()" in page, page)
        assertTrue("""<button id="undo" disabled>Undo delete</button>""" in page, page)
        assertTrue("""<button class="del">Delete</button>""" in page, page)
        assertTrue("""<div class="hit" data-i="0"""" in page, page)
        // The photo has a frame size, so nothing warns about placing markers and holes are added by
        // clicking the photo — no position-less "Add hole" button to leave an empty typed row behind.
        assertTrue("No photo with a stored frame size" !in page, page)
        assertTrue("Drag the orange dots" in page && "function initRing()" in page, page)
        assertTrue("""id="add"""" !in page, page)
    }

    @Test
    fun adminSeriesPageSaysWhenMarkersCannotBePlaced() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)
        // No image at all, and then an image uploaded without the frame size: neither can place a marker.
        val noImage = client.admin("/admin/series/$id").bodyAsText()
        assertTrue("""<p class="note">""" in noImage && """class="hit"""" !in noImage, noImage)

        client.putImage(me.token, id, jpeg(64))
        val noSize = client.admin("/admin/series/$id").bodyAsText()
        assertTrue("""<p class="note">""" in noSize && """class="hit"""" !in noSize, noSize)
        // The "Add hole" button is the way in when there is nowhere to click.
        assertTrue("""<button id="add">Add hole</button>""" in noSize, noSize)
    }

    @Test
    fun oldDatabasesGainTheNameColumn() {
        val dbFile = File.createTempFile("markera-old", ".db").also { it.delete(); it.deleteOnExit() }
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { conn ->
            conn.createStatement().use { st ->
                st.executeUpdate(
                    """CREATE TABLE users (
                         id INTEGER PRIMARY KEY AUTOINCREMENT,
                         provider TEXT NOT NULL,
                         subject TEXT NOT NULL,
                         created_at TEXT NOT NULL,
                         UNIQUE(provider, subject))"""
                )
                st.executeUpdate("INSERT INTO users(provider, subject, created_at) VALUES ('google', 'old', 'then')")
            }
        }
        Db(dbFile.path).use { db ->
            val users = db.listUsers()
            assertEquals(listOf("old" to null), users.map { it.subject to it.name })
            assertEquals(0, users.single().seriesCount)
            db.upsertUser("google", "old", "Ada")
            assertEquals("Ada", db.listUsers().single().name)
            // A later login without a name never clears it.
            db.upsertUser("google", "old", null)
            assertEquals("Ada", db.listUsers().single().name)
        }
    }

    @Test
    fun adminEscapesDatabaseValues() = apiTest(adminPassword = ADMIN_PW) { client ->
        client.devAuth("<b>bold</b>")
        val users = client.admin("/admin").bodyAsText()
        assertTrue("&lt;b&gt;bold&lt;/b&gt;" in users, users)
        assertTrue("<b>" !in users, users)
    }

    @Test
    fun adminUnknownIdsAre404() = apiTest(adminPassword = ADMIN_PW) { client ->
        for (path in listOf("/admin/users/99", "/admin/series/99", "/admin/series/99/image")) {
            assertEquals(HttpStatusCode.NotFound, client.admin(path).status, path)
        }
    }

    @Test
    fun adminIsAbsentWithoutAPassword() = apiTest { client ->
        assertEquals(HttpStatusCode.NotFound, client.admin("/admin").status)
    }

    @Test
    fun adminNeedsTheRightPassword() = apiTest(adminPassword = ADMIN_PW) { client ->
        val anonymous = client.get("/admin")
        assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
        assertEquals("""Basic realm="markera-admin"""", anonymous.headers[HttpHeaders.WWWAuthenticate])
        for (bad in listOf("admin" to "nope", "root" to ADMIN_PW)) {
            val response = client.get("/admin") { basicAuth(bad.first, bad.second) }
            assertEquals(HttpStatusCode.Unauthorized, response.status, "$bad")
        }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/admin") { header(HttpHeaders.Authorization, "Basic !!") }.status)
        assertEquals(HttpStatusCode.OK, client.admin("/admin").status)
    }

    @Test
    fun deleteSeriesHidesItButKeepsItsHolesAndImage() = apiTest { client ->
        val me = client.devAuth("me")
        val kept = client.createSeries(me.token)
        val doomed = client.createSeries(me.token)
        client.putImage(me.token, doomed, jpeg())
        assertTrue(imagesDir.resolve("$doomed.jpg").isFile)

        val stranger = client.devAuth("stranger").token
        assertEquals(HttpStatusCode.NotFound, client.delete("/series/$doomed") { bearerAuth(stranger) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.delete("/series/$doomed").status)
        assertEquals(HttpStatusCode.NotFound, client.delete("/series/999") { bearerAuth(me.token) }.status)

        assertEquals(HttpStatusCode.NoContent, client.delete("/series/$doomed") { bearerAuth(me.token) }.status)
        assertEquals(listOf(kept), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.id })
        assertEquals(HttpStatusCode.NotFound, client.get("/series/$doomed/image") { bearerAuth(me.token) }.status)
        // Soft: the owner cannot reach them any more, but the image and holes stay on the server.
        assertTrue(imagesDir.resolve("$doomed.jpg").isFile)
        assertEquals(2, sql { st -> st.executeQuery("SELECT COUNT(*) FROM holes WHERE series_id = $doomed").use { it.next(); it.getInt(1) } })
    }

    @Test
    fun deleteAccountRemovesEverythingAndInvalidatesTheToken() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val other = client.devAuth("other")
        val mine = client.createSeries(me.token)
        client.putImage(me.token, mine, jpeg())
        // A soft-deleted series still has its holes and image; the account deletion takes those too.
        val softDeleted = client.createSeries(me.token)
        client.putImage(me.token, softDeleted, jpeg())
        assertEquals(HttpStatusCode.NoContent, client.delete("/series/$softDeleted") { bearerAuth(me.token) }.status)
        val theirs = client.createSeries(other.token)
        client.putImage(other.token, theirs, jpeg())

        assertEquals(HttpStatusCode.Unauthorized, client.delete("/account").status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/account") { bearerAuth(me.token) }.status)

        assertEquals(HttpStatusCode.Unauthorized, client.get("/series") { bearerAuth(me.token) }.status)
        assertTrue(!imagesDir.resolve("$mine.jpg").isFile)
        assertTrue(!imagesDir.resolve("$softDeleted.jpg").isFile)
        val left = sql { st ->
            st.executeQuery(
                "SELECT (SELECT COUNT(*) FROM holes WHERE series_id IN ($mine, $softDeleted))" +
                    " + (SELECT COUNT(*) FROM series WHERE id IN ($mine, $softDeleted))"
            ).use { it.next(); it.getInt(1) }
        }
        assertEquals(0, left)
        val users = client.admin("/admin").bodyAsText()
        assertTrue("/admin/users/${me.userId}" !in users, users)
        assertTrue("/admin/users/${other.userId}" in users, users)
        // The other user is untouched.
        assertEquals(listOf(theirs), client.get("/series") { bearerAuth(other.token) }.body<List<Series>>().map { it.id })
        assertTrue(imagesDir.resolve("$theirs.jpg").isFile)
    }

    @Test
    fun seriesListPagesNewestFirst() = apiTest { client ->
        val me = client.devAuth("me")
        val ids = (1..5).map { client.createSeries(me.token, series(timestamp = "2026-09-0${it}T10:00:00Z")) }

        suspend fun page(query: String) =
            client.get("/series$query") { bearerAuth(me.token) }.body<List<Series>>().map { it.id }

        assertEquals(ids.reversed().take(2), page("?limit=2"))
        assertEquals(ids.reversed().drop(2).take(2), page("?limit=2&before=${ids[3]}"))
        assertEquals(listOf(ids[0]), page("?limit=2&before=${ids[1]}"))
        assertEquals(emptyList(), page("?limit=2&before=${ids[0]}"))
        // Out-of-range limits clamp instead of failing.
        assertEquals(listOf(ids[4]), page("?limit=0"))
        assertEquals(ids.reversed(), page("?limit=999"))
        assertEquals(ids.reversed(), page(""))
    }

    @Test
    fun seriesListPagesByIdWhateverTheTimestampsSay() = apiTest { client ->
        val me = client.devAuth("me")
        // Timestamps deliberately out of insertion order: the cursor pages by id, so the order must too.
        val ids = listOf("2026-09-03", "2026-09-01", "2026-09-05", "2026-09-02")
            .map { client.createSeries(me.token, series(timestamp = "${it}T10:00:00Z")) }

        suspend fun page(query: String) =
            client.get("/series$query") { bearerAuth(me.token) }.body<List<Series>>().map { it.id }

        assertEquals(ids.reversed().take(2), page("?limit=2"))
        assertEquals(ids.reversed().drop(2), page("?limit=2&before=${ids[2]}"))
        assertEquals(ids.reversed(), page(""))
    }

    @Test
    fun deletedSeriesAreGoneFromTheListAndEveryRoute() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val kept = client.createSeries(me.token)
        val doomed = client.createSeries(me.token)
        client.putImage(me.token, doomed, jpeg())
        assertEquals(HttpStatusCode.NoContent, client.delete("/series/$doomed") { bearerAuth(me.token) }.status)

        assertEquals(listOf(kept), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.id })
        // Every route that resolves an id treats it as unknown, and the second delete is a 404 too.
        assertEquals(HttpStatusCode.NotFound, client.get("/series/$doomed/image") { bearerAuth(me.token) }.status)
        assertEquals(HttpStatusCode.NotFound, client.putImage(me.token, doomed, jpeg()).status)
        assertEquals(HttpStatusCode.NotFound, client.put("/series/$doomed") {
            bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(series())
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.delete("/series/$doomed") { bearerAuth(me.token) }.status)
        // ...and so do the admin writes; the admin pages show it (adminShowsAndRestoresDeletedSeries).
        assertEquals(HttpStatusCode.NotFound, client.put("/admin/series/$doomed") {
            basicAuth("admin", ADMIN_PW); header("X-Admin", "1"); contentType(ContentType.Application.Json); setBody(series())
        }.status)
        // The users list counts only the live one.
        assertTrue("<td>1</td>" in client.admin("/admin").bodyAsText())
    }

    @Test
    fun adminShowsAndRestoresDeletedSeries() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("me")
        val kept = client.createSeries(me.token)
        val doomed = client.createSeries(me.token)
        client.putImage(me.token, doomed, jpeg(), query = "?width=100&height=200")
        assertEquals(HttpStatusCode.NoContent, client.delete("/series/$doomed") { bearerAuth(me.token) }.status)
        // Deleted before deletes kept anything: no holes, no image.
        val old = client.createSeries(me.token)
        assertEquals(HttpStatusCode.NoContent, client.delete("/series/$old") { bearerAuth(me.token) }.status)
        sql { it.executeUpdate("DELETE FROM holes WHERE series_id = $old") }

        // The user page lists them beside the live one, greyed and marked, holes still counted.
        val userPage = client.admin("/admin/users/${me.userId}").bodyAsText()
        assertTrue("""<tr class="gone" onclick="location.href='/admin/series/$doomed'">""" in userPage, userPage)
        assertTrue("""<tr class="gone" onclick="location.href='/admin/series/$old'">""" in userPage, userPage)
        assertTrue("""<tr onclick="location.href='/admin/series/$kept'">""" in userPage, userPage)
        assertTrue("<th>deleted</th>" in userPage, userPage)
        // Kept and deleted both show 2 holes / 19 points; the emptied old one shows none.
        assertEquals(2, userPage.split("<td>9mm</td><td>2</td><td>19</td>").size - 1, userPage)
        assertTrue("<td>9mm</td><td>0</td><td>0</td>" in userPage, userPage)

        // Its page opens read-only: a deleted notice, the kept holes and photo, Restore, no Delete and no editor.
        val page = client.admin("/admin/series/$doomed")
        assertEquals(HttpStatusCode.OK, page.status)
        val body = page.bodyAsText()
        assertTrue("""<p class="gone">Deleted """ in body, body)
        assertTrue("""<button id="restore">Restore</button>""" in body, body)
        assertTrue("""id="delete"""" !in body && "method: 'PUT'" !in body && """id="caliber"""" !in body, body)
        assertTrue("""<tr data-i="0" class="gone"><td>a</td><td>1</td><td>2</td><td></td><td>9</td>""" in body, body)
        assertTrue("""<tr data-i="1" class="gone">""" in body, body)
        assertTrue("""class="manual"""" !in body && """class="del"""" !in body, body)
        assertTrue("""<img src="/admin/series/$doomed/image">""" in body, body)
        assertEquals(HttpStatusCode.OK, client.admin("/admin/series/$doomed/image").status)
        // The old, emptied one still renders.
        val oldPage = client.admin("/admin/series/$old")
        assertEquals(HttpStatusCode.OK, oldPage.status)
        assertTrue("""<button id="restore">Restore</button>""" in oldPage.bodyAsText())

        // Restoring needs the admin login, and an unknown id is a 404.
        assertEquals(HttpStatusCode.Unauthorized, client.post("/admin/series/$doomed/restore").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.post("/admin/series/$doomed/restore") { basicAuth("admin", "nope") }.status,
        )
        assertEquals(HttpStatusCode.NotFound, client.post("/admin/series/999/restore") { basicAuth("admin", ADMIN_PW); header("X-Admin", "1") }.status)
        assertEquals(listOf(kept), client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().map { it.id })

        val tombstone = client.get("/series?since=") { bearerAuth(me.token) }.body<List<Series>>().single { it.id == doomed }
        assertTrue(tombstone.deleted)
        tick()
        val restored = client.post("/admin/series/$doomed/restore") { basicAuth("admin", ADMIN_PW); header("X-Admin", "1") }
        assertEquals(HttpStatusCode.NoContent, restored.status, restored.bodyAsText())

        assertTrue(tombstone.holes.isEmpty())
        // Back in the owner's list with its holes and image, and in the delta since the tombstone as a live row.
        val listed = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>()
        assertEquals(listOf(doomed, kept), listed.map { it.id })
        assertEquals(series().holes, listed[0].holes)
        assertEquals(true, listed[0].hasImage)
        assertEquals(HttpStatusCode.OK, client.get("/series/$doomed/image") { bearerAuth(me.token) }.status)
        val delta = client.get("/series?since=${tombstone.updatedAt}") { bearerAuth(me.token) }.body<List<Series>>()
        val live = delta.single { it.id == doomed }
        assertEquals(false, live.deleted)
        assertEquals("9mm", live.caliber)
        assertEquals(series().holes, live.holes)
        assertTrue(live.updatedAt > tombstone.updatedAt)
        // The admin pages show it live again.
        assertTrue("""<button id="delete" data-user="${me.userId}">""" in client.admin("/admin/series/$doomed").bodyAsText())
        assertTrue("""<tr onclick="location.href='/admin/series/$doomed'">""" in client.admin("/admin/users/${me.userId}").bodyAsText())
    }

    @Test
    fun deltaReturnsChangedSeriesAndTombstones() = apiTest { client ->
        val me = client.devAuth("me")
        val untouched = client.createSeries(me.token)
        val edited = client.createSeries(me.token)
        tick()
        val doomed = client.createSeries(me.token)

        suspend fun delta(since: String) =
            client.get("/series?since=$since") { bearerAuth(me.token) }.body<List<Series>>()

        val all = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>()
        val mark = all.maxOf { it.updatedAt }
        // `since` is inclusive: the newest series is still in its own delta.
        assertEquals(listOf(doomed), delta(mark).map { it.id })
        assertEquals(all.map { it.id }.sorted(), delta(all.minOf { it.updatedAt }).map { it.id })

        tick()
        client.put("/series/$edited") {
            bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(series(caliber = "22lr"))
        }
        tick()
        client.delete("/series/$doomed") { bearerAuth(me.token) }

        val changed = delta(mark).associateBy { it.id }
        assertEquals(listOf(edited, doomed), changed.keys.toList())
        assertEquals("22lr", changed[edited]?.caliber)
        assertEquals(false, changed[edited]?.deleted)
        // The tombstone carries an id and a stamp, nothing else.
        assertEquals(Series(doomed, "", "", emptyList(), updatedAt = changed[doomed]!!.updatedAt, deleted = true), changed[doomed])
        assertTrue(changed[doomed]!!.updatedAt > mark)
        // Syncing up to the last change leaves only that change itself (inclusive) to come back.
        assertEquals(listOf(doomed), delta(changed[doomed]!!.updatedAt).map { it.id })
        // The untouched series never shows up again, and paging arguments are ignored with `since`.
        assertEquals(listOf(edited, doomed), client.get("/series?since=$mark&limit=1") {
            bearerAuth(me.token)
        }.body<List<Series>>().map { it.id })
        assertTrue(untouched !in changed.keys)
    }

    @Test
    fun updatedAtMovesOnEveryWrite() = apiTest { client ->
        val me = client.devAuth("me")
        val id = client.createSeries(me.token)

        suspend fun stamp() = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single().updatedAt

        val created = stamp()
        assertTrue(created.isNotEmpty(), "a stored series always carries updatedAt")

        tick()
        client.put("/series/$id") {
            bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(series(caliber = "22lr"))
        }
        val afterPut = stamp()
        assertTrue(afterPut > created, "PUT must move updatedAt: $created -> $afterPut")

        // Uploading the JPEG changes the series (hasImage), size or no size.
        tick()
        client.putImage(me.token, id, jpeg())
        val afterImage = stamp()
        assertTrue(afterImage > afterPut, "the image upload must move updatedAt: $afterPut -> $afterImage")

        tick()
        client.putImage(me.token, id, jpeg(), query = "?width=100&height=200")
        val afterSize = client.get("/series") { bearerAuth(me.token) }.body<List<Series>>().single()
        assertTrue(afterSize.updatedAt > afterImage)
        assertEquals(100 to 200, afterSize.imageWidth to afterSize.imageHeight)
    }

    @Test
    fun oldDatabasesGainTheSyncColumns() {
        val dbFile = File.createTempFile("markera-old-sync", ".db").also { it.delete(); it.deleteOnExit() }
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { conn ->
            conn.createStatement().use { st ->
                st.executeUpdate(
                    """CREATE TABLE users (
                         id INTEGER PRIMARY KEY AUTOINCREMENT,
                         provider TEXT NOT NULL, subject TEXT NOT NULL, created_at TEXT NOT NULL,
                         UNIQUE(provider, subject))"""
                )
                st.executeUpdate(
                    """CREATE TABLE series (
                         id INTEGER PRIMARY KEY AUTOINCREMENT,
                         user_id INTEGER NOT NULL REFERENCES users(id),
                         timestamp TEXT NOT NULL, caliber TEXT NOT NULL, created_at TEXT NOT NULL)"""
                )
                st.executeUpdate("INSERT INTO users(provider, subject, created_at) VALUES ('google', 'old', 'then')")
                st.executeUpdate(
                    """INSERT INTO series(user_id, timestamp, caliber, created_at)
                       VALUES (1, '2026-09-06T12:34:56Z', '9mm', '2026-09-06 12:00:00')"""
                )
            }
        }
        Db(dbFile.path).use { db ->
            // Backfilled from created_at, so an existing series is part of the very first delta.
            assertEquals("2026-09-06 12:00:00", db.listSeries(1).single().updatedAt)
            assertEquals(listOf(1L), db.seriesSince(1, "2026-09-06 12:00:00").map { it.id })
            assertEquals(emptyList(), db.seriesSince(1, "2026-09-06 12:00:01").map { it.id })
            db.deleteSeries(1)
            assertEquals(emptyList(), db.listSeries(1))
            assertEquals(listOf(true), db.seriesSince(1, "2026-09-06 12:00:00").map { it.deleted })
        }
    }

    @Test
    fun devAuthIsAbsentUnlessEnabled() = apiTest(devAuth = false) { client ->
        val response = client.post("/auth/dev") {
            contentType(ContentType.Application.Json); setBody(DevAuthRequest("tester"))
        }
        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun unconfiguredProvidersReport503() = apiTest { client ->
        val response = client.post("/auth/google") {
            contentType(ContentType.Application.Json); setBody(IdTokenRequest("whatever"))
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    }

    private fun seriesCount() = sql { st -> st.executeQuery("SELECT COUNT(*) FROM series").use { it.next(); it.getInt(1) } }

    @Test
    fun aRepeatedClientIdReturnsTheFirstSeries() = apiTest { client ->
        val token = client.devAuth("alice").token
        val first = client.createSeries(token, series().copy(clientId = "scan-1"))
        val again = client.createSeries(token, series().copy(clientId = "scan-1"))
        assertEquals(first, again)
        assertEquals(1, seriesCount())
    }

    @Test
    fun theSameClientIdFromTwoUsersIsTwoSeries() = apiTest { client ->
        val a = client.createSeries(client.devAuth("alice").token, series().copy(clientId = "scan-1"))
        val b = client.createSeries(client.devAuth("bob").token, series().copy(clientId = "scan-1"))
        assertTrue(a != b)
        assertEquals(2, seriesCount())
    }

    @Test
    fun noClientIdPostedTwiceIsTwoSeries() = apiTest { client ->
        val token = client.devAuth("alice").token
        client.createSeries(token)
        client.createSeries(token)
        assertEquals(2, seriesCount())
    }

    @Test
    fun theAppBuildIsStoredOnPostAndKeptThroughEdits() = apiTest { client ->
        val token = client.devAuth("alice").token
        val id = client.createSeries(token, series().copy(appPlatform = "android", appVersion = "1.18.0"))
        // An edit from a newer build (or one that sends nothing) leaves the saving build as it was.
        client.put("/series/$id") {
            bearerAuth(token); contentType(ContentType.Application.Json)
            setBody(series().copy(caliber = "22lr", appPlatform = "ios", appVersion = "9.9.9"))
        }
        val stored = client.get("/series") { bearerAuth(token) }.body<List<Series>>().single { it.id == id }
        assertEquals("22lr", stored.caliber)
        assertEquals("android", stored.appPlatform)
        assertEquals("1.18.0", stored.appVersion)
        // An old app sends neither; a junk label is dropped, never a reason to lose the series.
        val old = client.createSeries(token)
        val junk = client.createSeries(token, series().copy(appPlatform = "android", appVersion = "<script>"))
        val all = client.get("/series") { bearerAuth(token) }.body<List<Series>>()
        assertEquals(null, all.single { it.id == old }.appVersion)
        assertEquals(null, all.single { it.id == junk }.appVersion)
        assertEquals("android", all.single { it.id == junk }.appPlatform)
    }

    @Test
    fun anOverlongClientIdIsRejected() = apiTest { client ->
        val response = client.post("/series") {
            bearerAuth(client.devAuth("alice").token); contentType(ContentType.Application.Json)
            setBody(series().copy(clientId = "x".repeat(65)))
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun overTheDailyQuotaANewSeriesIs429ButARetryStillGetsItsId() = apiTest { client ->
        val token = client.devAuth("alice").token
        val first = client.createSeries(token, series().copy(clientId = "scan-1"))
        // The rest of today's quota, straight into the table.
        sql { st ->
            st.executeUpdate(
                """WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ${MAX_SERIES_PER_DAY - 1})
                   INSERT INTO series(user_id, timestamp, caliber, created_at, updated_at)
                   SELECT 1, 't', '9mm', datetime('now'), datetime('now') FROM n"""
            )
        }
        val over = client.post("/series") { bearerAuth(token); contentType(ContentType.Application.Json); setBody(series()) }
        assertEquals(HttpStatusCode.TooManyRequests, over.status)
        assertEquals(first, client.createSeries(token, series().copy(clientId = "scan-1")))
        // Someone else's quota is their own.
        client.createSeries(client.devAuth("bob").token)
        assertEquals(MAX_SERIES_PER_DAY + 1, seriesCount())
    }

    @Test
    fun pingIsFalseOnceTheDatabaseIsClosed() {
        val file = File.createTempFile("markera-health", ".db").also { it.delete(); it.deleteOnExit() }
        val db = Db(file.path)
        assertTrue(db.ping())
        db.close()
        assertFalse(db.ping())
    }

    @Test
    fun reopeningADatabaseRerunsTheMigrationsHarmlessly() {
        val file = File.createTempFile("markera-reopen", ".db").also { it.delete(); it.deleteOnExit() }
        Db(file.path).close()
        Db(file.path).use { db ->
            val user = db.upsertUser("dev", "alice", null)
            val id = db.insertSeries(user, "2026-09-06T12:34:56Z", "9mm", series().holes, clientId = "c")
            assertEquals(id, db.insertSeries(user, "2026-09-06T12:34:56Z", "9mm", series().holes, clientId = "c"))
        }
    }

    private suspend fun HttpClient.suggest(body: SuggestionRequest, token: String? = null) =
        post("/suggestions") {
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    @Test
    fun aSignedOutSuggestionIsStoredAndMailedWithReplyToTheSender() {
        val sent = mutableListOf<Mail>()
        apiTest(adminPassword = ADMIN_PW, mailer = { sent += it }) { client ->
            val response = client.suggest(
                SuggestionRequest(
                    title = "  Dark\nmode ",
                    description = "Please add <b>it</b>.\nThanks",
                    email = " me@example.com ",
                    platform = "android",
                    appVersion = "1.8.0",
                )
            )
            assertEquals(HttpStatusCode.Created, response.status)
            val id = response.body<IdResponse>().id

            val mail = sent.single()
            assertEquals("Markera suggestion: Dark mode", mail.subject)
            assertEquals("me@example.com", mail.replyTo)
            assertTrue(mail.body.startsWith("Please add <b>it</b>.\nThanks\n"), mail.body)
            assertTrue("not signed in" in mail.body, mail.body)
            assertTrue("android 1.8.0" in mail.body, mail.body)
            assertTrue("#$id" in mail.body, mail.body)

            val page = client.admin("/admin/suggestions").bodyAsText()
            assertTrue("Dark mode" in page, page)
            assertTrue("&lt;b&gt;it&lt;/b&gt;" in page, page) // escaped, never markup
            assertTrue("mailto:me@example.com" in page, page)
            assertTrue("not mailed" !in page, page)
            assertTrue("suggestions (1)" in client.admin("/admin").bodyAsText())
        }
    }

    @Test
    fun aSignedInSuggestionNamesItsUserAndLeavesNoReplyToWithoutAnEmail() {
        val sent = mutableListOf<Mail>()
        apiTest(mailer = { sent += it }) { client ->
            val me = client.devAuth("alice")
            assertEquals(HttpStatusCode.Created, client.suggest(SuggestionRequest("T", "D"), me.token).status)
            assertEquals(null, sent.single().replyTo)
            assertTrue("user ${me.userId} (alice)" in sent.single().body, sent.single().body)
            // A stale token is no reason to lose the suggestion: it is stored anonymously.
            assertEquals(HttpStatusCode.Created, client.suggest(SuggestionRequest("T", "D"), "stale").status)
            assertTrue("not signed in" in sent.last().body)
        }
    }

    @Test
    fun aSuggestionWhoseMailFailsIsStillStoredAndAccepted() = apiTest(
        adminPassword = ADMIN_PW,
        mailer = { error("smtp down") },
    ) { client ->
        assertEquals(HttpStatusCode.Created, client.suggest(SuggestionRequest("T", "D")).status)
        assertTrue("not mailed" in client.admin("/admin/suggestions").bodyAsText())
    }

    @Test
    fun suggestionsWithoutATitleDescriptionOrAValidEmailAreRejected() {
        val sent = mutableListOf<Mail>()
        apiTest(mailer = { sent += it }) { client ->
            for (bad in listOf(
                SuggestionRequest(" ", "D"),
                SuggestionRequest("T", "\n "),
                SuggestionRequest("x".repeat(MAX_SUGGESTION_TITLE + 1), "D"),
                SuggestionRequest("T", "x".repeat(MAX_SUGGESTION_DESCRIPTION + 1)),
                SuggestionRequest("T", "D", email = "not an address"),
                SuggestionRequest("T", "D", email = "a@b.c\r\nBcc: x@y.z"),
                SuggestionRequest("T", "D", platform = "<script>"),
            )) {
                assertEquals(HttpStatusCode.BadRequest, client.suggest(bad).status, bad.toString())
            }
            assertTrue(sent.isEmpty())
            // A blank e-mail is no e-mail.
            assertEquals(HttpStatusCode.Created, client.suggest(SuggestionRequest("T", "D", email = " ")).status)
            assertEquals(null, sent.single().replyTo)
        }
    }

    @Test
    fun suggestionsAreCappedPerDayForEveryoneTogether() = apiTest { client ->
        client.get("/health") // starts the module, which creates the schema
        sql { st ->
            repeat(MAX_SUGGESTIONS_PER_DAY) {
                st.executeUpdate(
                    "INSERT INTO suggestions(title, description, created_at) VALUES ('t', 'd', datetime('now'))"
                )
            }
        }
        assertEquals(HttpStatusCode.TooManyRequests, client.suggest(SuggestionRequest("T", "D")).status)
    }

    @Test
    fun deletingTheAccountDeletesItsSuggestions() = apiTest { client ->
        val me = client.devAuth("me")
        client.suggest(SuggestionRequest("mine", "D", email = "me@example.com"), me.token)
        client.suggest(SuggestionRequest("anonymous", "D"))
        assertEquals(HttpStatusCode.NoContent, client.delete("/account") { bearerAuth(me.token) }.status)
        val left = sql { st ->
            st.executeQuery("SELECT group_concat(title) FROM suggestions").use { it.next(); it.getString(1) }
        }
        assertEquals("anonymous", left)
    }

    @Test
    fun seriesEditsAreLimitedPerUserPerHour() = apiTest { client ->
        val me = client.devAuth("editor")
        val other = client.devAuth("other")
        val id = client.createSeries(me.token)
        val othersId = client.createSeries(other.token)
        suspend fun put(token: String, seriesId: Long) = client.put("/series/$seriesId") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(series())
        }
        repeat(MAX_SERIES_EDITS_PER_HOUR) { assertEquals(HttpStatusCode.NoContent, put(me.token, id).status) }
        val refused = put(me.token, id)
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertTrue((refused.headers[HttpHeaders.RetryAfter]?.toLong() ?: 0) > 0)
        // Per user: someone else still saves.
        assertEquals(HttpStatusCode.NoContent, put(other.token, othersId).status)
    }

    @Test
    fun theAdminAuditViewsWorkAfterOldEditsArePruned() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("audited")
        val id = client.createSeries(me.token)
        repeat(MAX_AUDIT_EDITS + 5) { i ->
            assertEquals(HttpStatusCode.NoContent, client.put("/series/$id") {
                bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(series().copy(tag = "t$i"))
            }.status)
        }
        val page = client.admin("/admin/series/$id")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue("baseline, not an edit" in page.bodyAsText())
        val review = client.admin("/admin/review")
        assertEquals(HttpStatusCode.OK, review.status)
        assertTrue("href=\"/admin/series/$id\"" in review.bodyAsText())
        sql { st ->
            st.executeQuery("SELECT COUNT(*) FROM series_audit WHERE series_id = $id AND baseline = 0").use {
                it.next(); assertEquals(MAX_AUDIT_EDITS, it.getInt(1))
            }
        }
    }

    @Test
    fun aPutOverTheStoredRemovedHoleCapIs400() = apiTest(adminPassword = ADMIN_PW) { client ->
        val me = client.devAuth("remover")
        val id = client.createSeries(me.token)
        fun removed(n: Int, from: Int) = (from until from + n).map { Hole(it.toDouble(), 2.0, 9, false, 3.0, 9, false, it.toDouble(), 2.0, deleted = true) }
        suspend fun put(holes: List<Hole>) = client.put("/series/$id") {
            bearerAuth(me.token); contentType(ContentType.Application.Json); setBody(series().copy(holes = series().holes + holes))
        }
        assertEquals(HttpStatusCode.NoContent, put(removed(MAX_DELETED_HOLES, 100)).status)
        assertEquals(HttpStatusCode.NoContent, put(removed(MAX_STORED_DELETED_HOLES - MAX_DELETED_HOLES, 1000)).status)
        assertEquals(HttpStatusCode.BadRequest, put(removed(1, 5000)).status)
        // The admin editor shares the replace and answers the same.
        assertEquals(HttpStatusCode.BadRequest,
            client.adminWrite(HttpMethod.Put, "/admin/series/$id", series().copy(holes = series().holes + removed(1, 5000))).status)
        assertEquals(HttpStatusCode.NoContent, put(emptyList()).status)
    }

    @Test
    fun newSeriesAreCappedPerDayForEveryoneTogether() = apiTest(maxSeriesPerDayAll = 3) { client ->
        val a = client.devAuth("a")
        val b = client.devAuth("b")
        suspend fun post(token: String, clientId: String) = client.post("/series") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(series().copy(clientId = clientId))
        }
        assertEquals(HttpStatusCode.Created, post(a.token, "a1").status)
        assertEquals(HttpStatusCode.Created, post(a.token, "a2").status)
        assertEquals(HttpStatusCode.Created, post(b.token, "b1").status)
        val refused = post(b.token, "b2")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertTrue(refused.headers[HttpHeaders.RetryAfter] != null)
        // A retry of a stored series still gets its id back.
        assertEquals(HttpStatusCode.Created, post(a.token, "a1").status)
    }

    @Test
    fun photoBytesAreCappedPerDayForEveryoneTogether() = apiTest(maxPhotoBytesPerDayAll = 100) { client ->
        val me = client.devAuth("photos")
        val first = client.createSeries(me.token)
        val second = client.createSeries(me.token)
        assertEquals(HttpStatusCode.NoContent, client.putImage(me.token, first, jpeg(60)).status)
        val refused = client.putImage(me.token, second, jpeg(60))
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertTrue(refused.headers[HttpHeaders.RetryAfter] != null)
        assertEquals(HttpStatusCode.NoContent, client.putImage(me.token, second, jpeg(40)).status)
    }

    @Test
    fun photoUploadsAnswer507WhenTheDiskIsLow() = apiTest(minFreeDiskBytes = Long.MAX_VALUE) { client ->
        val me = client.devAuth("disk")
        val id = client.createSeries(me.token)
        assertEquals(HttpStatusCode.InsufficientStorage, client.putImage(me.token, id, jpeg()).status)
        assertFalse(imageFile(imagesDir, id).exists())
    }

    @Test
    fun suggestionsAreLimitedPerSender() = apiTest { client ->
        suspend fun suggestFrom(ip: String) = client.post("/suggestions") {
            header("X-Forwarded-For", "198.51.100.9, $ip")
            contentType(ContentType.Application.Json)
            setBody(SuggestionRequest("T", "D"))
        }
        repeat(MAX_SUGGESTIONS_PER_SENDER_PER_DAY) { assertEquals(HttpStatusCode.Created, suggestFrom("203.0.113.1").status) }
        val refused = suggestFrom("203.0.113.1")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertTrue(refused.headers[HttpHeaders.RetryAfter] != null)
        assertEquals(HttpStatusCode.Created, suggestFrom("203.0.113.2").status)
    }

    @Test
    fun forwardedAddressesAreTrustedOnlyFromALocalPeer() {
        assertTrue(isPrivateAddress("172.17.0.1") && isPrivateAddress("192.168.5.2") && isPrivateAddress("10.1.2.3"))
        assertTrue(isPrivateAddress("fd00::1") && isPrivateAddress("127.0.0.1"))
        assertFalse(isPrivateAddress("203.0.113.5") || isPrivateAddress("8.8.8.8") || isPrivateAddress("example.com"))
    }

    @Test
    fun theRateLimiterSlidesItsWindow() {
        var now = 0L
        val limiter = RateLimiter(max = 2, windowMillis = 1000, maxKeys = 2, clock = { now })
        assertEquals(null, limiter.acquire("a"))
        assertEquals(null, limiter.acquire("a"))
        assertEquals(1L, limiter.acquire("a"))
        now = 1000
        assertEquals(null, limiter.acquire("a"))
        // Bounded: a third key forgets the oldest one rather than growing.
        assertEquals(null, limiter.acquire("b"))
        assertEquals(null, limiter.acquire("c"))
        assertEquals(null, limiter.acquire("a"))
    }
}
