package com.liftoff.app.garmin

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.TimeUnit

class GarminClientTest {

    private lateinit var server: MockWebServer
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private var key = "test-key-123"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client() = GarminClient(
        http = OkHttpClient(),
        apiKey = { key },
        baseUrl = server.url("/"),
        clock = clock,
    )

    private fun jwt(expEpochSeconds: Long): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString("""{"alg":"RS256"}""".toByteArray())
        val payload = enc.encodeToString("""{"sub":"me","exp":$expEpochSeconds}""".toByteArray())
        return "$header.$payload.signature"
    }

    private fun fixture(name: String): String =
        javaClass.getResource("/fixtures/garmin/$name")!!.readText()

    /** A token response is the JWT as plain text, often with a trailing newline. */
    private fun tokenResponse(token: String = jwt(now.epochSecond + 86_400)) =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "text/plain").setBody(token + "\n")

    private fun take(): RecordedRequest = server.takeRequest(1, TimeUnit.SECONDS)!!

    @Test
    fun `token exchange posts the key and uses the plain-text JWT as a bearer`() = runBlocking {
        val token = jwt(now.epochSecond + 86_400)
        server.enqueue(tokenResponse(token))
        server.enqueue(MockResponse().setBody(fixture("activities.json")))

        val runs = client().searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1))

        val tokenRequest = take()
        assertEquals("POST", tokenRequest.method)
        assertEquals("/personalapitoken-service/personal-api/personal-api-key/token", tokenRequest.path)
        assertEquals("ApiKey test-key-123", tokenRequest.getHeader("Authorization"))

        val search = take()
        assertEquals("GET", search.method)
        assertEquals("Bearer $token", search.getHeader("Authorization"))
        val url = search.requestUrl!!
        assertEquals("/activitylist-service/activities/search/activities", url.encodedPath)
        assertEquals("running", url.queryParameter("activityType"))
        assertEquals("2026-11-28", url.queryParameter("startDate"))
        assertEquals("2026-12-01", url.queryParameter("endDate"))
        assertEquals(3, runs.size)
    }

    @Test
    fun `search items parse with the spec's field names and keep their raw JSON`() = runBlocking {
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setBody(fixture("activities.json")))

        val run = client().searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1)).first()

        val s = run.summary
        assertEquals(21480011001L, s.activityId)
        assertEquals("running", s.activityType?.typeKey)
        assertEquals(1796044324000L, s.beginTimestamp)
        assertEquals("2026-11-30 13:12:04", s.startTimeGmt)
        assertEquals(5126.4, s.distance!!, 0.0)
        assertEquals(1835.2, s.duration!!, 0.0)
        assertEquals(151.6, s.averageHr!!, 0.0)
        assertEquals(171.0, s.maxHr!!, 0.0)
        assertEquals(164.2, s.averageRunningCadence!!, 0.0)
        // Fields Liftoff doesn't name survive in the raw JSON.
        assertTrue(run.rawJson.contains("\"trainingEffectLabel\":\"TEMPO\""))
    }

    @Test
    fun `the token is reused until it nears expiry`() = runBlocking {
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setBody("[]"))
        server.enqueue(MockResponse().setBody("[]"))
        val client = client()

        client.searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1))
        client.searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1))

        assertEquals(3, server.requestCount)
    }

    @Test
    fun `an expired cached token is replaced before the call`() = runBlocking {
        // exp already passed: the next call must exchange again rather than send a dead token.
        server.enqueue(tokenResponse(jwt(now.epochSecond - 60)))
        server.enqueue(MockResponse().setBody("[]"))
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setBody("[]"))
        val client = client()

        client.searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1))
        client.searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1))

        assertEquals(4, server.requestCount)
    }

    @Test
    fun `a 401 on a call re-authenticates once and retries`() = runBlocking {
        val second = jwt(now.epochSecond + 86_400) + "x"
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(tokenResponse(second))
        server.enqueue(MockResponse().setBody("[]"))

        val runs = client().searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1))

        assertTrue(runs.isEmpty())
        assertEquals(4, server.requestCount)
        take(); take(); take()
        assertEquals("Bearer $second", take().getHeader("Authorization"))
    }

    @Test
    fun `a second 401 gives up as a rejected key instead of looping`() = runBlocking {
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(tokenResponse())

        try {
            client().searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1))
            fail("expected KeyRejected")
        } catch (e: GarminException.KeyRejected) {
            // expected
        }
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `a 429 is reported at once with Retry-After and not retried`() = runBlocking {
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
        server.enqueue(MockResponse().setBody("[]"))

        try {
            client().searchRuns(LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1))
            fail("expected RateLimited")
        } catch (e: GarminException.RateLimited) {
            assertEquals(120L, e.retryAfterSeconds)
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a key the token endpoint refuses is a rejected key`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))

        try {
            client().test()
            fail("expected KeyRejected")
        } catch (e: GarminException.KeyRejected) {
            assertFalse(e.message!!.contains(key))
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `no key means no request at all`() = runBlocking {
        key = "  "
        try {
            client().test()
            fail("expected NoKey")
        } catch (e: GarminException.NoKey) {
            // expected
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a token reply that is not a JWT is a bad response`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"error":"nope"}"""))
        try {
            client().test()
            fail("expected BadResponse")
        } catch (e: GarminException.BadResponse) {
            // expected
        }
    }

    @Test
    fun `a changed key gets a fresh token`() = runBlocking {
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setBody("[]"))
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setBody("[]"))
        val client = client()

        client.test()
        key = "another-key"
        client.test()

        take(); take()
        assertEquals("ApiKey another-key", take().getHeader("Authorization"))
    }

    @Test
    fun `the single-activity reply is returned as sent`() = runBlocking {
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setBody(fixture("activity.json")))

        val json = client().activityJson(21480011001L)

        take()
        assertEquals("/activity-service/activity/21480011001", take().path)
        assertTrue(json.contains("splitSummaries"))
    }

    @Test
    fun `the FIT file is downloaded and taken out of its zip`() = runBlocking {
        val fit = fakeFit()
        val zipped = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("21480011001_ACTIVITY.fit"))
                zip.write(fit)
                zip.closeEntry()
            }
        }.toByteArray()
        server.enqueue(tokenResponse())
        server.enqueue(MockResponse().setBody(okio.Buffer().write(zipped)))

        val bytes = client().activityFit(21480011001L)

        take()
        assertEquals("/download-service/files/activity/21480011001", take().path)
        assertTrue(bytes.contentEquals(fit))
    }

    @Test
    fun `a bare FIT body is kept and anything else is a bad response`() {
        val fit = fakeFit()
        assertTrue(GarminClient.fitBytes(fit).contentEquals(fit))
        try {
            GarminClient.fitBytes("<html>nope</html>".toByteArray())
            fail("expected BadResponse")
        } catch (e: GarminException.BadResponse) {
            // expected
        }
    }

    /** A FIT header with no records: enough for the client, which only checks the ".FIT" signature. */
    private fun fakeFit() = byteArrayOf(14, 16, 0, 0, 0, 0, 0, 0, 46, 70, 73, 84, 0, 0)

    @Test
    fun `a dropped connection is reported as unreachable`() = runBlocking {
        server.shutdown()
        try {
            client().test()
            fail("expected Unreachable")
        } catch (e: GarminException.Unreachable) {
            // expected
        }
    }

    @Test
    fun `jwt expiry is read from the exp claim`() {
        assertEquals(1_800_000_000_000L, GarminClient.jwtExpiryMillis(jwt(1_800_000_000)))
        assertNull(GarminClient.jwtExpiryMillis("a.b.c"))
        assertNotNull(GarminClient.jwtExpiryMillis(jwt(1)))
    }
}
