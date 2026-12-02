package com.liftoff.app.garmin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.Clock
import java.time.LocalDate
import java.util.Base64

/**
 * Every way a Garmin call can fail, worded for the owner. No message ever carries the key or a token.
 */
sealed class GarminException(message: String) : Exception(message) {
    class NoKey : GarminException("Add a Garmin Personal API key in Mission Control.")
    class KeyRejected : GarminException("Garmin refused the API key. It may be wrong or expired.")
    class RateLimited(val retryAfterSeconds: Long?) :
        GarminException("Garmin is limiting requests. Try again later.")
    class Unreachable : GarminException("Couldn't reach Garmin. Check your connection.")
    class Http(val code: Int) : GarminException("Garmin answered with an error ($code).")
    class BadResponse : GarminException("Garmin sent a reply Liftoff couldn't read.")
}

/**
 * Garmin Connect Personal API, read-only. A key is exchanged for a 24-hour bearer token (plain-text JWT, no
 * refresh tokens), which is cached in memory and fetched again when missing, near expiry, or refused once.
 * Nothing here retries in a loop: a 401 re-authenticates at most once per call, and a 429 is returned at once.
 */
class GarminClient(
    private val http: OkHttpClient,
    /** Read per call, so a key changed in Mission Control is used on the next request. */
    private val apiKey: suspend () -> String,
    private val baseUrl: HttpUrl = DEFAULT_BASE_URL.toHttpUrl(),
    private val clock: Clock = Clock.systemUTC(),
) {
    private data class Token(val value: String, val forKey: String, val expiresAt: Long)

    private val lock = Mutex()
    private var token: Token? = null

    /** Running activities whose local start date is in [startDate]..[endDate], newest first. */
    suspend fun searchRuns(startDate: LocalDate, endDate: LocalDate, limit: Int = 20): List<GarminRun> {
        val url = baseUrl.newBuilder()
            .addPathSegments("activitylist-service/activities/search/activities")
            .addQueryParameter("start", "0")
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("activityType", "running")
            .addQueryParameter("startDate", startDate.toString())
            .addQueryParameter("endDate", endDate.toString())
            .build()
        return parseRuns(getJson(url))
    }

    /** One activity's full summary, splits included, as the JSON Garmin sent. */
    suspend fun activityJson(activityId: Long): String {
        val url = baseUrl.newBuilder()
            .addPathSegments("activity-service/activity")
            .addPathSegment(activityId.toString())
            .build()
        val body = getJson(url)
        try {
            JSON.parseToJsonElement(body) as? JsonObject ?: throw GarminException.BadResponse()
        } catch (e: SerializationException) {
            throw GarminException.BadResponse()
        }
        return body
    }

    /** Mission Control's "Test Garmin": a token exchange and a one-item search. */
    suspend fun test() {
        val url = baseUrl.newBuilder()
            .addPathSegments("activitylist-service/activities/search/activities")
            .addQueryParameter("start", "0")
            .addQueryParameter("limit", "1")
            .build()
        getJson(url)
    }

    private suspend fun getJson(url: HttpUrl): String = withContext(Dispatchers.IO) {
        val first = bearer(forceNew = false)
        val firstTry = execute(dataRequest(url, first))
        val response = if (firstTry.code == 401) {
            firstTry.close()
            // A token can be revoked before it expires; one fresh token, one retry, then give up.
            execute(dataRequest(url, bearer(forceNew = true)))
        } else {
            firstTry
        }
        response.use { r ->
            when {
                r.isSuccessful -> r.body?.string() ?: throw GarminException.BadResponse()
                r.code == 401 || r.code == 403 -> {
                    lock.withLock { token = null }
                    throw GarminException.KeyRejected()
                }
                r.code == 429 -> throw GarminException.RateLimited(retryAfter(r))
                else -> throw GarminException.Http(r.code)
            }
        }
    }

    private fun dataRequest(url: HttpUrl, bearer: String) = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $bearer")
        .header("Accept", "application/json")
        .get()
        .build()

    private suspend fun bearer(forceNew: Boolean): String = lock.withLock {
        val key = apiKey().trim()
        if (key.isEmpty()) throw GarminException.NoKey()
        val now = clock.millis()
        val cached = token
        if (!forceNew && cached != null && cached.forKey == key && now < cached.expiresAt - REFRESH_MARGIN_MILLIS) {
            return@withLock cached.value
        }
        val fresh = exchange(key, now)
        token = fresh
        fresh.value
    }

    private fun exchange(key: String, now: Long): Token {
        val url = baseUrl.newBuilder().addPathSegments(TOKEN_PATH).build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "ApiKey $key")
            .header("Accept", "*/*")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        execute(request).use { r ->
            when {
                r.isSuccessful -> {
                    // The body is the JWT itself, not JSON.
                    val jwt = r.body?.string()?.trim().orEmpty()
                    if (jwt.split('.').size != 3) throw GarminException.BadResponse()
                    val cap = now + TOKEN_LIFETIME_MILLIS
                    val expiresAt = jwtExpiryMillis(jwt)?.coerceAtMost(cap) ?: cap
                    return Token(jwt, key, expiresAt)
                }
                r.code == 400 || r.code == 401 || r.code == 403 -> throw GarminException.KeyRejected()
                r.code == 429 -> throw GarminException.RateLimited(retryAfter(r))
                else -> throw GarminException.Http(r.code)
            }
        }
    }

    private fun execute(request: Request): Response = try {
        http.newCall(request).execute()
    } catch (e: IOException) {
        throw GarminException.Unreachable()
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://personal.connectapi.garmin.com/"
        private const val TOKEN_PATH = "personalapitoken-service/personal-api/personal-api-key/token"
        private const val TOKEN_LIFETIME_MILLIS = 24 * 60 * 60 * 1000L
        private const val REFRESH_MARGIN_MILLIS = 5 * 60 * 1000L
        private val JSON = Json { ignoreUnknownKeys = true }

        internal fun parseRuns(body: String): List<GarminRun> {
            val array = try {
                JSON.parseToJsonElement(body) as? JsonArray
            } catch (e: SerializationException) {
                null
            } ?: throw GarminException.BadResponse()
            return array.map { element ->
                val summary = try {
                    JSON.decodeFromJsonElement(GarminActivitySummary.serializer(), element)
                } catch (e: SerializationException) {
                    throw GarminException.BadResponse()
                } catch (e: IllegalArgumentException) {
                    throw GarminException.BadResponse()
                }
                GarminRun(summary, element.toString())
            }
        }

        /** The `exp` claim in epoch millis, read without verifying the signature; null when it can't be read. */
        internal fun jwtExpiryMillis(jwt: String): Long? = try {
            val payload = String(Base64.getUrlDecoder().decode(jwt.split('.')[1].trimEnd('=')))
            (JSON.parseToJsonElement(payload) as? JsonObject)?.get("exp")?.jsonPrimitive?.longOrNull?.times(1000)
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: SerializationException) {
            null
        }

        private fun retryAfter(r: Response): Long? = r.header("Retry-After")?.trim()?.toLongOrNull()
    }
}
