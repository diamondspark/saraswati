/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

// SARASWATI: stale-session fix — wraps one stream extraction so a stale or rejected visitorData heals itself.
//  a. An id of 150 days or more is replaced in the background (no wait). Only an id past hard expiry (178 days, about
//     to be refused) makes the song wait, at most 5 s.
//  b. For ordinary songs one single-request fast-path probe goes first. If it works, that is the stream. If it fails
//     with a signal that might mean "id refused", a canary video is probed with the same id (at most once a minute);
//     only if the canary is refused too is the id replaced. A failure that is about the song (removed, private,
//     region-blocked), a timeout or a reset never replaces anything. Then the normal full extraction runs.
// Callers keep their own excludedClients / markStreamClientFailed handling; this only decides what to run.
//
// Worst-case latency this guard adds to one tap (the extraction itself is not counted):
//   | situation                                                        | added                                      |
//   | fresh id, probe plays                                            | 0 (the probe is the fast path itself)      |
//   | fresh id, probe fails, not a candidate signal                    | one failed probe request                   |
//   | candidate signal, canary checked within the last minute          | 0 more                                     |
//   | candidate signal, canary not cached, canary plays                | one canary request, at most 4 s            |
//   | candidate signal, canary refused, refresh runs                   | at most 12 s (refresh deadline), then the  |
//   |                                                                  | full extraction on the new id              |
//   | id 150..178 days old                                             | 0 (background refresh)                     |
//   | id 178 days or older                                             | at most 5 s, then the old id is used       |
//   | a refresh already running, or backing off                        | 0 (callers share it; backed-off ones skip) |
package com.metrolist.music.saraswati.session

import com.metrolist.innertubex.InnerTubeHttpException
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.ExtractedStream
import com.metrolist.innertubex.extraction.StreamResolveException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import timber.log.Timber
import java.io.IOException
import java.time.Instant

object VisitorRejection {
    private const val HTTP_BAD_REQUEST = 400

    /**
     * Whether a failed fast-path probe might mean "YouTube refuses this visitor id". It is a signal, not proof: a
     * removed, private or region-blocked song fails the same way, so the caller must confirm it with a canary.
     *  - StreamResolveException UNAVAILABLE: HTTP 200 with no streamingData.
     *  - StreamResolveException NETWORK whose cause chain holds an InnerTubeHttpException with status 400 (the reply
     *    for FAILED_PRECONDITION). Any IOException in the chain (timeout, SSL, reset, unknown host, connect) rules
     *    it out, as does any other status (429, 5xx).
     */
    fun isCandidateSignal(error: Throwable): Boolean {
        if (error !is StreamResolveException) return false
        return when (error.reason) {
            StreamResolveException.Reason.UNAVAILABLE -> true
            StreamResolveException.Reason.NETWORK -> {
                val chain = generateSequence<Throwable>(error) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
                chain.none { it is IOException } &&
                    chain.any { it is InnerTubeHttpException && it.status.value == HTTP_BAD_REQUEST }
            }
            else -> false
        }
    }

    private const val MAX_CAUSE_DEPTH = 8
}

/**
 * InnerTubeX cancels every request still running on the live session when the session's visitor id changes (it throws
 * CancellationException("InnerTube session changed...") into the caller). When that reaches a caller that is itself
 * still active, it is a session change, not a cancellation.
 */
object SessionChange {
    private const val PREFIX = "InnerTube session changed"

    suspend fun isSessionChange(error: CancellationException): Boolean =
        error.message?.startsWith(PREFIX) == true && currentCoroutineContext().isActive
}

class StreamSessionGuard(
    private val refresher: VisitorRefreshing,
    private val currentVisitorData: () -> String?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun resolve(
        videoId: String,
        hints: ContentHints,
        excludedClients: Set<String>,
        extract: suspend (ContentHints) -> ExtractedStream,
    ): ExtractedStream {
        val ordinary = isOrdinary(hints, excludedClients)

        val idAtStart = currentVisitorData()
        val now = Instant.ofEpochMilli(nowMs())
        var refreshAfter = false
        if (VisitorDataAge.needsHardRefresh(idAtStart, now)) {
            refresher.refreshWithin(HARD_EXPIRY_TIMEOUT_MS, "hard-expired")
        } else if (VisitorDataAge.needsRefresh(idAtStart, now)) {
            // After this tap's extraction, not before: publishing a new id cancels requests running on the session.
            refreshAfter = true
        }

        try {
            if (ordinary) {
                try {
                    return extract(hints.copy(playbackClientOverrideId = FAST_PATH_CLIENT_ID))
                } catch (e: CancellationException) {
                    if (!SessionChange.isSessionChange(e)) throw e
                    Timber.d("Fast-path probe was interrupted by a session change; using the full extraction")
                } catch (e: Exception) {
                    if (VisitorRejection.isCandidateSignal(e)) {
                        val outcome = refresher.confirmRejectionAndRefresh(REACTIVE_TIMEOUT_MS, "probe-rejected", idAtStart)
                        Timber.i("Fast-path probe failed with a rejection signal; canary check gave $outcome")
                    } else {
                        Timber.d("Fast-path probe failed type=${e::class.simpleName}; using the full extraction")
                    }
                }
            }

            return try {
                extract(hints)
            } catch (e: CancellationException) {
                if (!SessionChange.isSessionChange(e)) throw e
                Timber.d("Extraction was interrupted by a session change; trying once more")
                extract(hints) // a second session change goes to the caller
            }
        } finally {
            if (refreshAfter) refresher.refreshAsync("stale-id")
        }
    }

    companion object {
        const val FAST_PATH_CLIENT_ID = "VISIONOS_0_1"
        const val HARD_EXPIRY_TIMEOUT_MS = 5_000L

        // A little over the refresher's own 12 s deadline, so the refresh ends first and reports its result.
        const val REACTIVE_TIMEOUT_MS = 13_000L

        /**
         * The fast path serves plain audio of an ordinary song, once, with no client yet excluded. Uploads, kids
         * content, video, live, age-gated and local items, a caller's own client choice, and a retry after a client
         * failed all go the normal way.
         */
        fun isOrdinary(
            hints: ContentHints,
            excludedClients: Set<String>,
        ): Boolean =
            excludedClients.isEmpty() &&
                hints.playbackClientOverrideId == null &&
                !hints.wantVideo &&
                hints.isUploaded != true &&
                hints.isKidsContent != true &&
                hints.isAgeRestricted != true &&
                hints.isLive != true &&
                hints.isLocal != true
    }
}
