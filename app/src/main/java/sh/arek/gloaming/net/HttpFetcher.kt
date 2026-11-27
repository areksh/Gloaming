package sh.arek.gloaming.net

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import sh.arek.gloaming.describe

/** The outcome of a conditional GET. */
sealed interface HttpResult {
    /** The server sent a body, along with its ETag if it published one. */
    class Ok(val body: ByteArray, val etag: String?) : HttpResult

    /** The cached copy is still current; nothing was transferred. */
    data object NotModified : HttpResult
}

/**
 * The app's outbound HTTP boundary.
 *
 * Narrow on purpose: every request is a GET of one small public document, so
 * the logic above can be tested without a server or a mock web stack.
 *
 * Conditional GET is part of the interface rather than an optimisation bolted
 * on later. The published objects carry `Cache-Control` and ETags precisely so
 * that a device polling all night mostly transfers nothing, and the read path's
 * whole cost model depends on it.
 */
interface HttpFetcher {
    /**
     * Fetches a URL, optionally only if it has changed.
     *
     * @param etag the ETag of the copy already held, or null to fetch
     *   unconditionally.
     * @throws IOException on any transport failure or unsuccessful status,
     *   and on any other fault inside the call.
     *   Not when the caller is cancelled: that ends the fetch, and surfaces
     *   as the cancellation it is.
     */
    suspend fun get(url: String, etag: String? = null): HttpResult
}

/** Fetches a URL and returns its body, treating a 304 as a protocol error. */
suspend fun HttpFetcher.getBytes(url: String): ByteArray =
    when (val result = get(url)) {
        is HttpResult.Ok -> result.body
        HttpResult.NotModified ->
            throw IOException("$url answered 304 to an unconditional request")
    }

/**
 * OkHttp-backed fetcher.
 *
 * The User-Agent names the app, which AuroraWatch UK's terms require and which
 * is good manners towards every other source.
 *
 * Only https is fetched. [cleartextAllowed] exists for the tests, whose local
 * server speaks plain http; nothing in the app sets it, and it is a constructor
 * argument rather than an exception for loopback so that no address at all is
 * fetched in the clear in a build that ships.
 */
class OkHttpFetcher(
    client: OkHttpClient = defaultClient(),
    private val userAgent: String = DEFAULT_USER_AGENT,
    private val cleartextAllowed: Boolean = false,
) : HttpFetcher {

    /**
     * The client given, with [NothingButIo] outermost - added here rather
     * than in [defaultClient], so that no client this is built with can be
     * without it. Same pool, same threads.
     */
    private val client: OkHttpClient = client.newBuilder().addInterceptor(NothingButIo).build()

    /**
     * Cancellable, which a blocking `execute()` was not: a coroutine waiting
     * on one could be cancelled but the call ran on regardless, until the
     * server answered or [CALL_TIMEOUT_SECONDS] passed, so a check's stage
     * could not end a fetch it had started. Here the call is enqueued and
     * cancelled with the coroutine, which ends it wherever it is - connecting,
     * waiting for headers, or part way through the body - and the caller sees
     * the cancellation itself rather than a failed fetch, so that nothing
     * above takes it for one and carries on with the cache.
     *
     * The body is read in OkHttp's callback, on its own threads, and closed
     * there on every path: a cancellation that lands during the read fails
     * the read, and the answer, which nobody is waiting for any more, is
     * dropped.
     */
    override suspend fun get(url: String, etag: String?): HttpResult {
        // Every endpoint but the manifest's own comes from the manifest, and
        // Android before 9 allows cleartext, so the scheme is checked here,
        // where every fetch passes, rather than trusted.
        if (!cleartextAllowed && url.toHttpUrlOrNull()?.isHttps != true) {
            throw IOException("GET $url refused: not https")
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .apply { if (etag != null) header("If-None-Match", etag) }
            .build()

        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWith(Result.failure(transport(url, e)))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val outcome = try {
                            Result.success(response.use { answer(url, it) })
                        } catch (refused: Refusal) {
                            // Already says which URL and what came back.
                            Result.failure(refused)
                        } catch (cause: IOException) {
                            Result.failure(transport(url, cause))
                        } catch (other: Throwable) {
                            Result.failure(other)
                        }
                        continuation.resumeWith(outcome)
                    }
                },
            )
        }
    }

    /** What a response that arrived says. */
    private fun answer(url: String, response: Response): HttpResult = when {
        response.code == HTTP_NOT_MODIFIED -> HttpResult.NotModified
        response.isSuccessful -> HttpResult.Ok(bounded(url, response), response.header("ETag"))
        else -> throw Refusal("GET $url returned ${response.code}")
    }

    /**
     * Everything else is the transport: a name that will not resolve, a
     * refused connection, a handshake, a call that ran out of time. Those
     * arrive naming neither this URL nor, in the worst of them, anything
     * beyond an address - and what catches this records the message as the
     * reason tonight's check failed.
     */
    private fun transport(url: String, cause: IOException): IOException =
        IOException("GET $url failed: ${cause.describe()}", cause)

    /**
     * Turns any fault inside a call that is not an IOException into one.
     *
     * An enqueued call that throws anything else is failed with an
     * IOException for whoever is waiting on it, and then OkHttp throws the
     * original again on its own dispatcher thread, where nothing catches it:
     * on Android that is the end of the process. And such faults are not
     * exotic. Android's resolver throws a SecurityException when the app is
     * refused the network, which a per-app firewall does to it on every
     * request; the process then died on every wake, in the aurora stage,
     * before the pass and calendar checks that could have run from what is
     * held. A blocking `execute()` handed the same exception to its caller,
     * who recorded a failed fetch, and this puts that back.
     *
     * An application interceptor, so everything a call does - resolving,
     * connecting, the handshake, the exchange - is inside it. An `Error` is
     * let through: out of memory, or a class that will not load, is not a
     * failed fetch, and the process ending on it is right.
     */
    private object NothingButIo : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response = try {
            chain.proceed(chain.request())
        } catch (fault: RuntimeException) {
            // Named by its kind as well as in its own words: "Permission
            // denied" from a SecurityException is a different night's work
            // from the same two words out of anything else, and the message
            // is all the journal keeps.
            val type = fault.javaClass.simpleName
            throw IOException(fault.message?.let { "$type: $it" } ?: type, fault)
        }
    }

    /** A response this refused, which already carries its URL and its reason. */
    private class Refusal(message: String) : IOException(message)

    /**
     * The body, refusing to buffer more than a published object could be.
     *
     * `bytes()` reads whatever arrives, and the manifest's signature is checked
     * only once the bytes are already in memory - so a body that never ends
     * exhausts the heap before anything can reject it, on a background poll
     * with a wake lock held. Reading one byte past the cap is enough to tell
     * the difference without buffering the rest.
     */
    private fun bounded(url: String, response: Response): ByteArray {
        val source = response.body.source()
        source.request(MAX_BODY_BYTES + 1)
        val buffered = source.buffer.size
        if (buffered > MAX_BODY_BYTES) {
            throw Refusal("GET $url returned more than $MAX_BODY_BYTES bytes")
        }
        return source.buffer.readByteArray()
    }

    companion object {
        const val DEFAULT_USER_AGENT: String = "Gloaming/0.1 (+https://github.com/areksh/Gloaming)"
        private const val HTTP_NOT_MODIFIED = 304

        /**
         * The largest body worth accepting.
         *
         * Every published object is kilobytes - the packed grid is 65 KB before
         * compression and the rest are smaller - so this is generous by three
         * orders of magnitude. It is a bound on the damage, not a size check.
         */
        const val MAX_BODY_BYTES: Long = 2L * 1024 * 1024

        /**
         * A client with a whole-call deadline, not just per-stage timeouts.
         *
         * OkHttp's connect and read timeouts each restart whenever a byte
         * moves, so a server dribbling data can hold a call open indefinitely.
         * The poll that would hang is a background one holding a wake lock with
         * a timeout of its own, and losing that wake outright is worse than
         * failing and retrying at the next.
         *
         * Redirects from https to http are not followed: OkHttp does follow
         * them by default, which would undo the scheme check in [get] one hop
         * later.
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()

        /** Comfortably inside the receiver's own poll timeout. */
        private const val CALL_TIMEOUT_SECONDS = 20L
        private const val CONNECT_TIMEOUT_SECONDS = 10L
    }
}
