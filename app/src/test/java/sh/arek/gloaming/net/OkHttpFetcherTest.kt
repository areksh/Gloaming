package sh.arek.gloaming.net

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The real HTTP client against a real server.
 *
 * Everything above this layer is tested against fakes written to match what the
 * fetcher was assumed to do. That is circular: it proves the callers agree with
 * my assumptions, not that OkHttp behaves that way. Conditional GET in
 * particular is load-bearing - a device polling all night should mostly
 * transfer nothing - and 304 is a status most HTTP code never sees.
 *
 * MockWebServer runs in-process, so this needs no network.
 */
class OkHttpFetcherTest {

    private lateinit var server: MockWebServer

    /**
     * MockWebServer speaks plain http, which the app refuses; this one fetcher
     * is given leave to use it so the rest of the contract can be tested. The
     * default, which is what the app builds, is checked on its own below.
     */
    private val fetcher = OkHttpFetcher(cleartextAllowed = true)

    @Before
    fun startServer() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stopServer() {
        server.shutdown()
    }

    private fun url(path: String = "/status.json") = server.url(path).toString()

    @Test
    fun `returns the body and the etag on a 200`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("ETag", "\"abc123\"")
                .setBody("""{"schema":1}"""),
        )

        val result = fetcher.get(url()) as HttpResult.Ok

        assertEquals("""{"schema":1}""", String(result.body))
        assertEquals("\"abc123\"", result.etag)
    }

    @Test
    fun `sends the etag as If-None-Match when one is held`() = runTest {
        server.enqueue(MockResponse().setResponseCode(304))

        fetcher.get(url(), etag = "\"abc123\"")

        assertEquals("\"abc123\"", server.takeRequest().getHeader("If-None-Match"))
    }

    @Test
    fun `sends no If-None-Match when nothing is held`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("x"))

        fetcher.get(url())

        assertNull(server.takeRequest().getHeader("If-None-Match"))
    }

    // The whole point of the caching contract: an unchanged document costs one
    // request and no body at all.
    @Test
    fun `reports a 304 as not modified rather than an empty body`() = runTest {
        server.enqueue(MockResponse().setResponseCode(304))

        val result = fetcher.get(url(), etag = "\"abc123\"")

        assertEquals(HttpResult.NotModified, result)
    }

    /** AuroraWatch UK's terms require the User-Agent to name the app. */
    @Test
    fun `names the app in the User-Agent`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("x"))

        fetcher.get(url())

        val agent = server.takeRequest().getHeader("User-Agent")
        assertTrue("User-Agent was '$agent'", agent!!.contains("Gloaming"))
    }

    @Test
    fun `treats a server error as a failure rather than a body`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setBody("upstream down"))

        val failure = runCatching { fetcher.get(url()) }.exceptionOrNull()

        assertTrue("expected an IOException, got $failure", failure is IOException)
        assertTrue(failure!!.message!!.contains("503"))
    }

    @Test
    fun `treats a 404 as a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))

        val failure = runCatching { fetcher.get(url()) }.exceptionOrNull()

        assertTrue("expected an IOException, got $failure", failure is IOException)
    }

    /**
     * A 304 to an unconditional request is a protocol violation, and silently
     * returning nothing would look like an empty document to the caller.
     */
    @Test
    fun `getBytes rejects a 304 it never asked for`() = runTest {
        server.enqueue(MockResponse().setResponseCode(304))

        val failure = runCatching { fetcher.getBytes(url()) }.exceptionOrNull()

        assertTrue("expected an IOException, got $failure", failure is IOException)
        assertTrue(failure!!.message!!.contains("304"))
    }

    @Test
    fun `getBytes returns the body on success`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))

        assertEquals("hello", String(fetcher.getBytes(url())))
    }

    /** Binary bodies must survive byte for byte: the grid is gzip. */
    @Test
    fun `returns binary bodies unaltered`() = runTest {
        val gzipMagic = byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00, 0x00)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(okio.Buffer().write(gzipMagic)),
        )

        val result = fetcher.get(url("/oval.bin")) as HttpResult.Ok

        assertArrayEquals(gzipMagic, result.body)
    }

    @Test
    fun `reports a connection failure rather than hanging`() = runTest {
        val dead = server.url("/gone").toString()
        server.shutdown()

        val failure = runCatching { fetcher.getBytes(dead) }.exceptionOrNull()

        assertTrue("expected an IOException, got $failure", failure is IOException)
    }

    /**
     * The signature does not help here.
     *
     * The manifest is verified only after its bytes are in memory, so a body
     * that never ends exhausts the heap before anything gets to reject it - and
     * the poll that would OOM is a background one at three in the morning. The
     * published objects are kilobytes; the cap is generous by three orders of
     * magnitude and still bounds the damage.
     */
    @Test
    fun `refuses a body larger than any published object`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("x".repeat(OkHttpFetcher.MAX_BODY_BYTES.toInt() + 1)),
        )

        val error = runCatching { fetcher.get(url()) }.exceptionOrNull()

        assertTrue("expected an IOException, got $error", error is IOException)
    }

    @Test
    fun `accepts a body at the limit`() = runTest {
        val body = "x".repeat(OkHttpFetcher.MAX_BODY_BYTES.toInt())
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))

        val result = fetcher.get(url()) as HttpResult.Ok

        assertEquals(OkHttpFetcher.MAX_BODY_BYTES, result.body.size.toLong())
    }

    /**
     * A refused connection carries none of the context a non-200 does: OkHttp
     * reports it as an exception whose message is an address, and the poller
     * that catches it records that as the reason the check failed. "Last check
     * failed: example.test" reads as though the app is naming a website rather
     * than a fault - so the URL and the kind of failure are put back.
     */
    @Test
    fun `names the URL and the fault when the connection is refused`() = runTest {
        val dead = url()
        server.shutdown() // nothing is listening on that port now

        val error = runCatching { fetcher.get(dead) }.exceptionOrNull()

        assertTrue("expected an IOException, got $error", error is IOException)
        assertTrue("did not name the URL: ${error?.message}", error!!.message!!.contains(dead))
        assertTrue("did not say what happened: ${error.message}", error.cause != null)
    }

    /**
     * A poll runs inside a receiver holding a wake lock with a timeout of its
     * own, so a stalled connection has to fail rather than hang: without a call
     * timeout, OkHttp's per-stage timeouts can be reset indefinitely by a
     * trickle of bytes.
     */
    @Test
    fun `gives up on a call that never finishes`() {
        assertTrue(
            "no call timeout is set",
            OkHttpFetcher.defaultClient().callTimeoutMillis > 0,
        )
    }

    /**
     * Every endpoint after the manifest's own comes from the manifest, and
     * Android 7.0 to 8.1 still allow cleartext. An http URL would carry the
     * position to Open-Meteo, or a document the app decides on, past anyone
     * on the path.
     */
    @Test
    fun `refuses a URL that is not https, before anything is sent`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("x"))

        val error = runCatching { OkHttpFetcher().get(url()) }.exceptionOrNull()

        assertTrue("expected an IOException, got $error", error is IOException)
        assertEquals(0, server.requestCount)
    }

    // --- a fetch whose caller has gone ---

    /**
     * How a fetch ended, run on a real thread against a real clock and
     * cancelled from outside once [cancelWhen] says so.
     */
    private class Ended(val threw: Throwable?, val returned: HttpResult?, val millisAfterCancel: Long)

    /**
     * Not everything that goes wrong inside a call is an IOException.
     * Android's resolver throws a SecurityException when the app is refused
     * the network - which a firewall on the phone does to it, per app - and
     * OkHttp hands a call's own caller an IOException for that and then
     * throws the original again on its own thread, where nothing catches it.
     * On Android that ends the process: on every wake, before the pass and
     * calendar checks that could have run from what is held.
     */
    @Test
    fun `a fault inside a call that is not an IOException fails the fetch and nothing else`() {
        val refused = object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                throw SecurityException("Permission denied (missing INTERNET permission?)")
        }
        // Threads this test can wait for the end of. A thread hands what it
        // died of to the uncaught handler as the last thing it does, after
        // its pool has already counted it gone - so waiting on the pool sees
        // the handler empty about one time in four with the fault unfixed.
        val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val pool = java.util.concurrent.Executors.newCachedThreadPool { work -> Thread(work).also { threads += it } }
        val client = OkHttpFetcher.defaultClient().newBuilder()
            .dns(refused)
            .dispatcher(okhttp3.Dispatcher(pool))
            .build()
        val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, thrown -> uncaught += thrown }
        try {
            val failure = runCatching {
                runBlocking { OkHttpFetcher(client).get("https://sky.arek.sh/v1/status.json") }
            }.exceptionOrNull()

            // Its threads have then said everything they are going to say.
            pool.shutdown()
            threads.forEach { it.join(5_000L) }
            assertTrue("a thread of the client's never ended", threads.isNotEmpty() && threads.none { it.isAlive })

            assertTrue("failed as $failure", failure is IOException)
            // What kind of fault, as well as what it said of itself.
            assertTrue(
                "did not say why: ${failure?.message}",
                failure?.message.orEmpty()
                    .startsWith("GET https://sky.arek.sh/v1/status.json failed: SecurityException: Permission denied"),
            )
            assertEquals(emptyList<Throwable>(), uncaught.toList())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    private fun cancelledFetch(fetcher: HttpFetcher, cancelWhen: () -> Unit): Ended = runBlocking {
        var threw: Throwable? = null
        var returned: HttpResult? = null
        val fetch = launch(Dispatchers.Default) {
            try {
                returned = fetcher.get(url())
            } catch (failure: Throwable) {
                threw = failure
                throw failure
            }
        }
        cancelWhen()
        val cancelledAt = System.nanoTime()
        fetch.cancel()
        fetch.join()
        Ended(threw, returned, (System.nanoTime() - cancelledAt) / 1_000_000)
    }

    /**
     * A stage's budget is a timeout, and a timeout is a cancellation. The
     * fetch used to be a blocking call nothing could interrupt, so a request
     * started with seconds of a stage left ran on for up to the client's
     * twenty-second deadline, and could carry the poll past the broadcast's
     * sixty-second kill with nothing recorded. Cancelled, it ends now - as a
     * cancellation, so that nothing above takes it for a failed fetch and
     * carries on with the cache.
     */
    @Test
    fun `a request the server never answers ends when its caller is cancelled`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val ended = cancelledFetch(fetcher) { server.takeRequest() }

        assertTrue("took ${ended.millisAfterCancel}ms to end", ended.millisAfterCancel < 2_000L)
        assertTrue("ended as ${ended.threw}", ended.threw is CancellationException)
        assertNull(ended.returned)

        // And the fetcher is none the worse for it.
        server.enqueue(MockResponse().setResponseCode(200).setBody("after"))
        val next = runBlocking { fetcher.get(url()) } as HttpResult.Ok
        assertEquals("after", String(next.body))
    }

    /**
     * Cancelled half way through the body, the read is ended too, the body
     * closed and the connection let go - and what had arrived is not passed
     * off as the document.
     */
    @Test
    fun `a body cut off by cancellation is closed and not taken for the document`() {
        val client = OkHttpFetcher.defaultClient()
        val fetching = OkHttpFetcher(client, cleartextAllowed = true)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("x".repeat(64 * 1024))
                .throttleBody(1024, 100, TimeUnit.MILLISECONDS),
        )

        val ended = cancelledFetch(fetching) {
            server.takeRequest()
            Thread.sleep(300)
        }

        assertTrue("took ${ended.millisAfterCancel}ms to end", ended.millisAfterCancel < 2_000L)
        assertTrue("ended as ${ended.threw}", ended.threw is CancellationException)
        assertNull(ended.returned)
        val deadline = System.currentTimeMillis() + 2_000L
        while (client.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals("calls still running", 0, client.dispatcher.runningCallsCount())
        assertEquals("connections still held", 0, client.connectionPool.connectionCount())
    }

    /** An https endpoint answering with a redirect to http is not followed down. */
    @Test
    fun `does not follow a redirect from https to http`() {
        assertFalse(OkHttpFetcher.defaultClient().followSslRedirects)
    }
}
