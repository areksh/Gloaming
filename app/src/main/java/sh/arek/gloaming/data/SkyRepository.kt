package sh.arek.gloaming.data

import kotlinx.serialization.json.Json
import sh.arek.gloaming.aurora.OvalGrid
import sh.arek.gloaming.net.HttpFetcher
import sh.arek.gloaming.net.HttpResult
import sh.arek.gloaming.runCatchingUnlessCancelled

/** Everything the app knows about the sky right now, and how fresh it is. */
class SkySnapshot(
    val status: SkyStatus,
    /** Null when no grid has been fetched, or the cached one is unusable. */
    val grid: OvalGrid?,
    /**
     * When this device received the reading, by its own clock, or null when
     * that cannot be told.
     *
     * Now, for a status that has just arrived. For one served from the cache,
     * because the fetch failed or the server answered 304, it is when that
     * copy arrived: the status is republished with a new body every few
     * minutes, so a copy that has not been replaced in a long while is old
     * whatever the server says about it.
     *
     * Where the grid was replaced upstream and the new one could not be had,
     * it is when the held grid was last the one a status named (see
     * [SkyCache.gridCurrentAt]): the reading is the sky as of the last check
     * that found the map current, and no newer. Not when the grid's file was
     * written. A map goes unchanged for hours on a quiet night, and dated by
     * its file one failed fetch of its successor made a reading hours old on
     * a phone that had checked it a quarter of an hour before.
     *
     * A status that names no map, and one with no grid held beneath it, are
     * dated as the status alone: there is no map whose age could matter.
     *
     * Both ends are read from the device clock, so a clock that is simply
     * wrong cancels out. The server's own `generated` stamp is deliberately
     * not used: it would measure the device clock against the server's.
     */
    val receivedAt: Long?,
    /**
     * What went wrong with the fetch the reading was served from the cache
     * for, or null where nothing did: it has just arrived, or the server
     * answered that it has nothing newer.
     */
    val failure: Throwable? = null,
)

/** The cached grid and the ETag it was served with. */
class CachedGrid(val etag: String?, val gzipped: ByteArray)

/** Persistence for whatever survives between wakes. */
interface SkyCache {
    fun readStatus(): Pair<String, String?>?
    fun writeStatus(body: String, etag: String?)
    fun readGrid(): CachedGrid?
    fun writeGrid(cached: CachedGrid)

    /**
     * When each was last written, by the device clock, or null where nothing
     * is held or it cannot be told.
     *
     * Written only when a new body arrives, never on a 304, so this is when
     * the copy held arrived. The downloads card shows it, and the poller goes
     * by it: a reading served from the cache is as old as this says, and past
     * a limit it is not decided on. Defaulted to null for fakes in tests, which
     * the repository reads as "age unknown" and the poller as too old to use.
     */
    fun statusWrittenAt(): Long? = null
    fun gridWrittenAt(): Long? = null

    /**
     * When the held grid was last known to be the server's current one, by
     * the device clock, or null where no grid is held or it cannot be told.
     *
     * Never before [gridWrittenAt], since a grid is current when it is
     * fetched, and usually long after it: the repository notes it with
     * [gridSeenCurrent] every time a status names the grid held. Defaulted to
     * the file's time for a cache that keeps no such note.
     */
    fun gridCurrentAt(): Long? = gridWrittenAt()

    /** Notes that the held grid was the server's current one at [at]. */
    fun gridSeenCurrent(at: Long) = Unit
}

/**
 * Fetches `status.json`, and the aurora grid only when it is actually needed.
 *
 * The two-tier fetch is the point. `oval.bin` is roughly four times the size of
 * `status.json`, for data that is usually all zeros, so the device fetches it
 * only when the grid has genuinely changed or it has none. Everything else is a
 * conditional GET that mostly transfers nothing at all.
 *
 * Failures degrade rather than throw wherever a cached answer exists. A device
 * that wakes at 3 a.m. on a flaky connection should still be able to say what
 * it knew an hour ago, with its age shown, rather than showing nothing.
 */
class SkyRepository(
    private val http: HttpFetcher,
    private val cache: SkyCache,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Refreshes from the endpoints the manifest advertises.
     *
     * @throws SkyUnavailableException when there is no status document to be
     *   had, from the network or the cache.
     */
    suspend fun refresh(manifest: Manifest): SkySnapshot {
        val statusUrl = manifest.endpoints[ENDPOINT_STATUS]
            ?: throw SkyUnavailableException("Manifest advertises no status endpoint")

        val cachedStatus = cache.readStatus()
        val (status, statusArrived, statusFailure) = fetchStatus(statusUrl, cachedStatus)
        val grid = resolveGrid(manifest, status)

        // As of the status that says so, which is not always now: a status
        // served from the cache vouches for the grid only as of its own
        // arrival.
        if (grid.current && grid.grid != null && statusArrived != null) cache.gridSeenCurrent(statusArrived)

        val receivedAt = when {
            // Nothing beneath the status whose age could differ from its own.
            status.ovalEtag == null || grid.grid == null -> statusArrived
            grid.current -> statusArrived
            statusArrived == null || grid.arrived == null -> null
            else -> minOf(statusArrived, grid.arrived)
        }
        return SkySnapshot(status, grid.grid, receivedAt, failure = statusFailure ?: grid.failure)
    }

    /**
     * A grid, whether it is the one the status names, and for one that is
     * not, when it last was.
     *
     * A grid the status names is as current as the status, however long ago it
     * was written: the grid often goes unchanged for hours.
     */
    private class ResolvedGrid(
        val grid: OvalGrid?,
        val current: Boolean,
        val arrived: Long?,
        val failure: Throwable? = null,
    )

    /**
     * The status, when this device received it, and why it is not a new one
     * where the fetch failed. See [SkySnapshot.receivedAt].
     */
    private suspend fun fetchStatus(
        url: String,
        cached: Pair<String, String?>?,
    ): Triple<SkyStatus, Long?, Throwable?> {
        val attempt = runCatchingUnlessCancelled {
            when (val result = http.get(url, cached?.second)) {
                HttpResult.NotModified -> null
                is HttpResult.Ok -> {
                    val body = result.body.toString(Charsets.UTF_8)
                    // Parse before caching, so an unparseable body never
                    // replaces a good cached one.
                    val parsed = json.decodeFromString(SkyStatus.serializer(), body)
                    cache.writeStatus(body, result.etag)
                    parsed
                }
            }
        }
        val fetched = attempt.getOrNull()

        if (fetched != null) return Triple(fetched, now(), null)

        val body = cached?.first ?: throw SkyUnavailableException("No status available")
        val status = runCatching { json.decodeFromString(SkyStatus.serializer(), body) }
            .getOrElse { throw SkyUnavailableException("Cached status is unreadable", it) }
        return Triple(status, cache.statusWrittenAt(), attempt.exceptionOrNull())
    }

    /**
     * Returns the grid, fetching it only when the status says it has changed.
     *
     * A grid that fails to inflate is discarded rather than cached, so a
     * corrupted download cannot poison later wakes.
     */
    private suspend fun resolveGrid(manifest: Manifest, status: SkyStatus): ResolvedGrid {
        val cached = cache.readGrid()
        // A status that names no map is the server saying it has none it
        // stands behind: the map has stopped at its source, or it could not
        // be fetched for an hour. The held copy is handed back for whoever
        // wants to show it, and never as current. Not asked for either: the
        // answer would be "not modified", which is true of the file and was
        // being taken as a word on the map.
        if (status.ovalEtag == null) {
            val held = cached?.let { runCatching { OvalGrid.fromGzip(it.gzipped) }.getOrNull() }
            return ResolvedGrid(held, current = false, arrived = cache.gridCurrentAt())
        }
        val haveCurrent = cached != null && cached.etag != null && cached.etag == status.ovalEtag

        // The server saying the held grid is still its grid makes it current,
        // whatever the status claimed.
        var confirmed = haveCurrent
        var failure: Throwable? = null
        if (!haveCurrent) {
            val url = manifest.endpoints[ENDPOINT_OVAL]
            if (url != null) {
                val attempt = runCatchingUnlessCancelled {
                    when (val result = http.get(url, cached?.etag)) {
                        HttpResult.NotModified -> {
                            confirmed = true
                            null
                        }
                        is HttpResult.Ok -> {
                            // Inflate before caching: an unusable grid must not
                            // replace a usable one.
                            val grid = OvalGrid.fromGzip(result.body)
                            cache.writeGrid(CachedGrid(result.etag, result.body))
                            grid
                        }
                    }
                }
                failure = attempt.exceptionOrNull()
                val fetched = attempt.getOrNull()
                if (fetched != null) return ResolvedGrid(fetched, current = true, arrived = now())
            }
        }

        val held = cached?.let { runCatching { OvalGrid.fromGzip(it.gzipped) }.getOrNull() }
        return ResolvedGrid(held, current = confirmed, arrived = cache.gridCurrentAt(), failure = failure)
    }

    /** How old the held status document is, or null when there is none. */
    fun statusAgeMillis(): Long? = cache.statusWrittenAt()?.let { now() - it }

    /** The same for the aurora grid, which is fetched far less often. */
    fun gridAgeMillis(): Long? = cache.gridWrittenAt()?.let { now() - it }

    companion object {
        const val ENDPOINT_STATUS = "status"
        const val ENDPOINT_OVAL = "oval"
    }
}

/** Raised when the app cannot say anything about the sky at all. */
class SkyUnavailableException(message: String, cause: Throwable? = null) :
    Exception(message, cause)
