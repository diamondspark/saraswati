/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

// SARASWATI: stale-session fix — replaces the stored YouTube visitorData with a fresh id, keeping the sign-in cookie.
// Where the id is used, and how each place is updated:
//  - DataStore VisitorDataKey (read back at the next start) and YouTube.visitorData, the live InnerTubeX session, are
//    written together by VisitorStore.publishIfUnchanged, in one DataStore edit that first checks the stored identity
//    still equals the one the refresh started from. InnerTubeXPlayer's extractor holds that same InnerTubeX instance
//    and snapshots the session on every extract(), so the next extraction uses the new id with no rebuild. (A proxy
//    change rebuilds the instance from a session snapshot, which carries the id too.)
//  - The PoToken WebView is keyed by the id it is given per call, so it re-mints by itself.
// A candidate id never enters the live session before a canary probe on a throwaway anonymous session accepted it.
// Nothing here logs an id.
//
// Load limits: one refresh runs at a time and every caller shares it; the whole refresh has a hard deadline and every
// request inside it a timeout; a failure backs off 60 s, 2 min, 4 min ... up to 30 min.
package com.metrolist.music.saraswati.session

import com.metrolist.music.di.ApplicationScope
import com.metrolist.music.saraswati.security.WebInputs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

enum class ProbeOutcome {
    /** The fast path served a stream with this id. */
    ACCEPTED,

    /** The request failed with a signal that can mean "this id is refused" (see [VisitorRejection.isCandidateSignal]). */
    REJECTED,

    /** The request failed some other way (network, timeout, other content error); it says nothing about the id. */
    INCONCLUSIVE,
}

/** What the refresher needs from the outside world. The app's implementation is InnerTubeXVisitorBackend. */
interface VisitorSessionBackend {
    /** The stored session (read from DataStore). */
    suspend fun stamp(): SessionStamp

    /**
     * A new id from a request that carries the account's cookies, so it stays paired with the account. Null when the
     * phone is not signed in or the request gave no new id. Must not touch the live session.
     */
    suspend fun fetchAccountVisitorData(): String?

    /** A new anonymous id (the fetch the app uses when none is stored), or null. Must not touch the live session. */
    suspend fun fetchAnonymousVisitorData(): String?

    /** One fast-path request for [videoId] on a throwaway anonymous session that holds only [visitorData]. */
    suspend fun probe(
        videoId: String,
        visitorData: String,
    ): ProbeOutcome

    /** Writes [visitorData] to DataStore and the live session in one step, if the stored session still equals [expected]. */
    suspend fun publishIfUnchanged(
        expected: SessionStamp,
        visitorData: String,
    ): PublishResult
}

/** Probes a known, globally available video, so a failure points at the id and not at one song. */
object VisitorCanary {
    // Both are old, public, never region-blocked videos.
    val VIDEO_IDS = listOf("dQw4w9WgXcQ", "jNQXAC9IVRw")

    /**
     * ACCEPTED if any canary plays. REJECTED only when every canary fails with a rejection signal. A network-type
     * failure or a timeout ends the check as INCONCLUSIVE.
     */
    suspend fun check(
        backend: VisitorSessionBackend,
        visitorData: String,
        timeoutMs: Long,
    ): ProbeOutcome {
        for (videoId in VIDEO_IDS) {
            val outcome = withTimeoutOrNull(timeoutMs) { backend.probe(videoId, visitorData) } ?: ProbeOutcome.INCONCLUSIVE
            when (outcome) {
                ProbeOutcome.ACCEPTED -> return ProbeOutcome.ACCEPTED
                ProbeOutcome.INCONCLUSIVE -> return ProbeOutcome.INCONCLUSIVE
                ProbeOutcome.REJECTED -> Unit
            }
        }
        return ProbeOutcome.REJECTED
    }
}

enum class RejectionOutcome {
    /** The canary played, or could not tell, or was checked a moment ago: nothing was changed. */
    NOT_CONFIRMED,

    /** The id was refused and a new one is in place (or another caller had already replaced it). */
    REFRESHED,

    /** The id was refused but no new id was published (failed, in back-off, or still running past the wait). */
    NOT_REFRESHED,
}

interface VisitorRefreshing {
    /**
     * Replaces the id (subject to the back-off and the ten-minute limit). Waits at most [timeoutMs]; the refresh
     * itself carries on in the background and publishes when it ends. True when a new id was published before the
     * wait ended. Never throws (except to pass on the caller's own cancellation).
     */
    suspend fun refreshWithin(
        timeoutMs: Long,
        reason: String,
    ): Boolean

    /** Starts a refresh (or joins the one running) and does not wait. */
    fun refreshAsync(reason: String)

    /**
     * A fast-path probe of one song failed with a candidate signal while the session held [observedVisitorData].
     * Probes a canary with that same id (at most once a minute per id). Only if the canary is refused as well is the
     * id replaced, ignoring the ten-minute limit. Waits at most [timeoutMs].
     */
    suspend fun confirmRejectionAndRefresh(
        timeoutMs: Long,
        reason: String,
        observedVisitorData: String?,
    ): RejectionOutcome
}

@Singleton
class VisitorSessionRefresher internal constructor(
    private val backend: VisitorSessionBackend,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val requestTimeoutMs: Long,
    private val deadlineMs: Long,
) : VisitorRefreshing {
    @Inject
    constructor(
        backend: VisitorSessionBackend,
        @ApplicationScope scope: CoroutineScope,
    ) : this(backend, scope, System::currentTimeMillis, REQUEST_TIMEOUT_MS, HARD_DEADLINE_MS)

    private enum class JobResult { PUBLISHED, SKIPPED, FAILED, NOT_CONFIRMED, ALREADY_REPLACED }

    private enum class Kind { REFRESH, CONFIRM }

    /**
     * Back-off for one kind of refresh. The two kinds keep their own: a proactive refresh that failed for lack of an
     * account-paired id must not stop a confirmed rejection from trying its anonymous fallback.
     */
    private class Backoff {
        @Volatile var failures = 0

        @Volatile var retryNotBeforeMs = 0L

        @Volatile var discardHoldUntilMs = 0L

        // The stored identity when the last failure or discard happened.
        @Volatile var identity: String? = null

        fun blocked(now: Long) = now < maxOf(retryNotBeforeMs, discardHoldUntilMs)

        fun clear() {
            failures = 0
            retryNotBeforeMs = 0
            discardHoldUntilMs = 0
            identity = null
        }
    }

    private val lock = Any()
    private var inFlight: Deferred<JobResult>? = null
    private var inFlightKind: Kind? = null

    // Written only by the one running job; volatile so a tap's thread sees them.
    @Volatile private var jobStamp: SessionStamp? = null

    @Volatile private var lastPublishedAtMs: Long? = null

    private val refreshBackoff = Backoff()
    private val confirmBackoff = Backoff()

    @Volatile private var canaryOkId: String? = null

    @Volatile private var canaryOkAtMs = 0L

    /** [refreshWithin] with no wait limit. */
    suspend fun refresh(reason: String): Boolean = refreshWithin(Long.MAX_VALUE, reason)

    override suspend fun refreshWithin(
        timeoutMs: Long,
        reason: String,
    ): Boolean = awaitJob(joinOrStart(Kind.REFRESH) { refreshBody(reason) }.first, timeoutMs) == JobResult.PUBLISHED

    override fun refreshAsync(reason: String) {
        joinOrStart(Kind.REFRESH) { refreshBody(reason) }
    }

    override suspend fun confirmRejectionAndRefresh(
        timeoutMs: Long,
        reason: String,
        observedVisitorData: String?,
    ): RejectionOutcome {
        if (canaryRecentlyNotRefused(observedVisitorData)) return RejectionOutcome.NOT_CONFIRMED
        val result =
            try {
                withTimeoutOrNull(timeoutMs) {
                    var outcome: JobResult? = null
                    // A confirmation that finds a refresh already running waits for it, then runs its own check on
                    // whatever id is live by then: that refresh's failure says nothing about this rejection.
                    repeat(MAX_CONFIRM_ROUNDS) {
                        val (job, kind) = joinOrStart(Kind.CONFIRM) { confirmBody(reason, observedVisitorData) }
                        outcome = awaitQuietly(job)
                        if (kind == Kind.CONFIRM) return@withTimeoutOrNull outcome
                    }
                    outcome
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        return when (result) {
            JobResult.NOT_CONFIRMED -> RejectionOutcome.NOT_CONFIRMED
            JobResult.PUBLISHED, JobResult.ALREADY_REPLACED -> RejectionOutcome.REFRESHED
            else -> RejectionOutcome.NOT_REFRESHED
        }
    }

    /** Every caller shares the one running job instead of queueing its own. Returns the job and what kind it is. */
    private fun joinOrStart(
        kind: Kind,
        body: suspend () -> JobResult,
    ): Pair<Deferred<JobResult>, Kind> =
        synchronized(lock) {
            inFlight?.takeIf { it.isActive }?.let { return it to checkNotNull(inFlightKind) }
            val job = scope.async(start = CoroutineStart.LAZY) { runJob(kind, body) }
            inFlight = job
            inFlightKind = kind
            job.invokeOnCompletion { synchronized(lock) { if (inFlight === job) inFlight = null } }
            job.start()
            job to kind
        }

    private suspend fun awaitJob(
        job: Deferred<JobResult>,
        timeoutMs: Long,
    ): JobResult? = withTimeoutOrNull(timeoutMs) { awaitQuietly(job) }

    /**
     * The job's result, or null if it failed or was cancelled. A shared job can be cancelled for a reason that is
     * not this caller's (the app scope ends, the HTTP client is closed); then the caller must not be cancelled too.
     */
    private suspend fun awaitQuietly(job: Deferred<JobResult>): JobResult? =
        try {
            job.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // the caller's own cancellation still propagates
            null
        } catch (e: Exception) {
            null
        }

    private suspend fun runJob(
        kind: Kind,
        body: suspend () -> JobResult,
    ): JobResult {
        val backoff = if (kind == Kind.REFRESH) refreshBackoff else confirmBackoff
        return try {
            withTimeout(deadlineMs) { body() }
        } catch (e: TimeoutCancellationException) {
            Timber.w("Visitor refresh passed its ${deadlineMs}ms deadline")
            noteFailure(jobStamp, backoff)
            JobResult.FAILED
        } catch (e: CancellationException) {
            // Cancelled from outside the job (this job is still active): the HTTP client was closed under a request.
            // That is a failed refresh. If the job itself was cancelled, the cancellation goes on.
            currentCoroutineContext().ensureActive()
            Timber.w("Visitor refresh was interrupted type=${e::class.simpleName}")
            noteFailure(jobStamp, backoff)
            JobResult.FAILED
        } catch (e: Exception) {
            Timber.w("Visitor refresh failed type=${e::class.simpleName}")
            noteFailure(jobStamp, backoff)
            JobResult.FAILED
        }
    }

    private suspend fun refreshBody(reason: String): JobResult {
        val stamp = backend.stamp()
        jobStamp = stamp
        resetBackoffIfIdentityChanged(stamp)
        val now = nowMs()
        if (refreshBackoff.blocked(now)) {
            Timber.d("Visitor refresh ($reason) skipped: backing off")
            return JobResult.SKIPPED
        }
        val sincePublished = lastPublishedAtMs?.let { now - it }
        if (sincePublished != null && sincePublished in 0 until MIN_INTERVAL_MS) {
            Timber.d("Visitor refresh ($reason) skipped: last refresh ${sincePublished}ms ago")
            return JobResult.SKIPPED
        }
        // A signed-in phone with a still-working id only takes an id paired with the account: the old one is good
        // until about 180 days, so nothing is lost by waiting for the paired request to work. Past hard expiry any
        // working id beats the 60 s starts a refused one gives.
        val hardExpired = VisitorDataAge.needsHardRefresh(stamp.visitorData, Instant.ofEpochMilli(now))
        return publishNewId(reason, stamp, pairedOnly = stamp.signedIn && !hardExpired, backoff = refreshBackoff)
    }

    private suspend fun confirmBody(
        reason: String,
        observed: String?,
    ): JobResult {
        val stamp = backend.stamp()
        jobStamp = stamp
        resetBackoffIfIdentityChanged(stamp)
        val id = stamp.visitorData
        if (id != observed) return JobResult.ALREADY_REPLACED // another caller got there first
        if (id == null || canaryRecentlyNotRefused(id)) return JobResult.NOT_CONFIRMED
        if (confirmBackoff.blocked(nowMs())) return JobResult.SKIPPED
        // The live id, tried explicitly on a throwaway anonymous session: the cookie-carrying session never probes.
        return when (VisitorCanary.check(backend, id, requestTimeoutMs)) {
            ProbeOutcome.REJECTED -> {
                Timber.i("Visitor refresh ($reason): canary refused; the id is rejected")
                publishNewId(reason, stamp, pairedOnly = false, backoff = confirmBackoff)
            }
            ProbeOutcome.ACCEPTED, ProbeOutcome.INCONCLUSIVE -> {
                canaryOkId = id
                canaryOkAtMs = nowMs()
                Timber.d("Visitor refresh ($reason): canary not refused; the failure was about the song")
                JobResult.NOT_CONFIRMED
            }
        }
    }

    private fun canaryRecentlyNotRefused(id: String?): Boolean =
        id != null && canaryOkId == id && (nowMs() - canaryOkAtMs) in 0 until CANARY_CACHE_MS

    /** Gets candidates, canary-checks each on a throwaway session, publishes the first one that is accepted. */
    private suspend fun publishNewId(
        reason: String,
        stamp: SessionStamp,
        pairedOnly: Boolean,
        backoff: Backoff,
    ): JobResult {
        var winner: String? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            val candidate = nextCandidate(attempt, stamp, pairedOnly)
            if (candidate == null) {
                Timber.w("Visitor refresh ($reason): no usable visitor data on attempt $attempt")
                break
            }
            val outcome = VisitorCanary.check(backend, candidate, requestTimeoutMs)
            Timber.d("Visitor refresh ($reason): attempt $attempt canary=$outcome")
            if (outcome == ProbeOutcome.ACCEPTED) {
                winner = candidate
                break
            }
            if (outcome == ProbeOutcome.INCONCLUSIVE) break // cannot tell; do not publish an unchecked id
        }
        if (winner == null) {
            noteFailure(stamp, backoff)
            return JobResult.FAILED
        }
        return when (backend.publishIfUnchanged(stamp, winner)) {
            PublishResult.COMMITTED -> {
                lastPublishedAtMs = nowMs()
                refreshBackoff.clear()
                confirmBackoff.clear()
                Timber.i("Visitor refresh ($reason): published a new id")
                JobResult.PUBLISHED
            }
            PublishResult.DISCARDED -> {
                // The stored session changed meanwhile. It counts as an attempt: no rerun at once. A change of
                // identity (a login, a logout) clears the hold, since the new session is a different question.
                Timber.i("Visitor refresh ($reason): the stored session changed meanwhile; the new id is discarded")
                backoff.discardHoldUntilMs = nowMs() + BACKOFF_BASE_MS
                backoff.identity = stamp.identity
                JobResult.FAILED
            }
            PublishResult.FAILED -> {
                noteFailure(stamp, backoff)
                JobResult.FAILED
            }
        }
    }

    private suspend fun nextCandidate(
        attempt: Int,
        stamp: SessionStamp,
        pairedOnly: Boolean,
    ): String? {
        val now = Instant.ofEpochMilli(nowMs())

        // Not the id we have, not malformed, and not already old enough to need replacing itself.
        fun usable(candidate: String) =
            WebInputs.isValidVisitorData(candidate) &&
                candidate != stamp.visitorData &&
                !VisitorDataAge.needsRefresh(candidate, now)

        // A signed-in phone first asks with its cookies, so the id stays paired with the account. Only when a refusal
        // is already confirmed (or the id is past hard expiry) may it fall back to an anonymous id: a 60 s start is
        // worse than an unpaired id.
        if (stamp.signedIn && (pairedOnly || attempt == 1)) {
            val paired = withTimeoutOrNull(requestTimeoutMs) { backend.fetchAccountVisitorData() }?.takeIf(::usable)
            if (paired != null || pairedOnly) return paired
        }
        return withTimeoutOrNull(requestTimeoutMs) { backend.fetchAnonymousVisitorData() }?.takeIf(::usable)
    }

    /** A failure of a job that did not get as far as a stamp counts against the refresh kind. */
    private fun noteFailure(
        stamp: SessionStamp?,
        backoff: Backoff = refreshBackoff,
    ) {
        backoff.failures = minOf(backoff.failures + 1, MAX_FAILURE_COUNT)
        val delay = minOf(BACKOFF_BASE_MS shl (backoff.failures - 1), BACKOFF_MAX_MS)
        backoff.retryNotBeforeMs = nowMs() + delay
        backoff.identity = stamp?.identity
    }

    private fun resetBackoffIfIdentityChanged(stamp: SessionStamp) {
        for (backoff in listOf(refreshBackoff, confirmBackoff)) {
            val was = backoff.identity ?: continue
            if (stamp.identity != was) backoff.clear()
        }
    }

    companion object {
        const val MAX_ATTEMPTS = 3
        private const val MAX_CONFIRM_ROUNDS = 3
        const val MIN_INTERVAL_MS = 10 * 60 * 1000L
        const val BACKOFF_BASE_MS = 60 * 1000L
        const val BACKOFF_MAX_MS = 30 * 60 * 1000L
        const val CANARY_CACHE_MS = 60 * 1000L
        const val REQUEST_TIMEOUT_MS = 4_000L
        const val HARD_DEADLINE_MS = 12_000L
        private const val MAX_FAILURE_COUNT = 16
    }
}
