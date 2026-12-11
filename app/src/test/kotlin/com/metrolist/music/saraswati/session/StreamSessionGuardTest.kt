package com.metrolist.music.saraswati.session

import com.metrolist.innertubex.InnerTubeHttpException
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.ExtractedStream
import com.metrolist.innertubex.extraction.StreamDiagnostics
import com.metrolist.innertubex.extraction.StreamResolveException
import com.metrolist.music.saraswati.session.VisitorDataFixtures.DAY_SECONDS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import io.ktor.http.HttpStatusCode
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class StreamSessionGuardTest {
    private val nowMs = 1_800_000_000_000L
    private val fresh = VisitorDataFixtures.encode(issuedAtSeconds = nowMs / 1000 - 5 * DAY_SECONDS)
    private val stale = VisitorDataFixtures.encode(issuedAtSeconds = nowMs / 1000 - 200 * DAY_SECONDS) // past hard expiry
    private val aging = VisitorDataFixtures.encode(issuedAtSeconds = nowMs / 1000 - 160 * DAY_SECONDS) // 150..178 days

    private class FakeRefresher(
        var confirmOutcome: RejectionOutcome = RejectionOutcome.REFRESHED,
    ) : VisitorRefreshing {
        val calls = mutableListOf<String>() // "<kind>:<reason>[:observedId]"
        val log = mutableListOf<String>() // shared ordering log with the extractor

        override suspend fun refreshWithin(
            timeoutMs: Long,
            reason: String,
        ): Boolean = record("within:$reason")

        override fun refreshAsync(reason: String) {
            record("async:$reason")
        }

        override suspend fun confirmRejectionAndRefresh(
            timeoutMs: Long,
            reason: String,
            observedVisitorData: String?,
        ): RejectionOutcome {
            record("confirm:$reason:${observedVisitorData == null}")
            return confirmOutcome
        }

        private fun record(entry: String): Boolean {
            calls += entry
            log += "refresh:${entry.substringAfter(':').substringBefore(':')}"
            return true
        }
    }

    private fun stream(profileId: String) =
        ExtractedStream(
            videoId = "song",
            audioUrl = "https://example.invalid/audio",
            headers = emptyMap(),
            loudnessDb = null,
            expiresAt = null,
            contentLengthBytes = null,
            itag = 251,
            mimeType = "audio/webm",
            codecs = "opus",
            bitrate = 128_000,
            sampleRate = 48_000,
            clientName = "VISIONOS",
            profileId = profileId,
            requireBoundedRange = false,
            rangeChunkSizeBytes = 0L,
            useRangeChunks = false,
            playbackTracking = null,
            streamDiagnostics = StreamDiagnostics(emptyList(), false),
        )

    private fun failure(
        reason: StreamResolveException.Reason,
        cause: Throwable? = null,
    ) = StreamResolveException(reason, "fake", cause, StreamDiagnostics(emptyList(), false))

    private fun guard(
        refresher: FakeRefresher,
        visitorData: () -> String?,
    ) = StreamSessionGuard(refresher, visitorData) { nowMs }

    private fun resolve(
        guard: StreamSessionGuard,
        refresher: FakeRefresher,
        hints: ContentHints = ContentHints(),
        excluded: Set<String> = emptySet(),
        extract: suspend (ContentHints) -> ExtractedStream,
    ): Pair<ExtractedStream, List<ContentHints>> =
        runBlocking {
            val seen = mutableListOf<ContentHints>()
            val result =
                guard.resolve("song", hints, excluded) { h ->
                    seen += h
                    refresher.log += if (h.playbackClientOverrideId != null) "extract:probe" else "extract:full"
                    extract(h)
                }
            result to seen
        }

    private val fast = "VISIONOS_0_1__nopo"

    @Test
    fun `an id past hard expiry is replaced before the extraction starts`() {
        val refresher = FakeRefresher()
        val result = stream(fast)
        val (got, seen) = resolve(guard(refresher, { stale }), refresher) { result }
        assertSame(result, got)
        assertEquals(listOf("within:hard-expired"), refresher.calls)
        assertEquals(listOf("refresh:hard-expired", "extract:probe"), refresher.log)
        assertEquals(1, seen.size)
    }

    @Test
    fun `an id of 150 to 178 days is replaced in the background and the tap does not wait`() {
        val refresher = FakeRefresher()
        val result = stream(fast)
        val (got, _) = resolve(guard(refresher, { aging }), refresher) { result }
        assertSame(result, got)
        assertEquals(listOf("async:stale-id"), refresher.calls)
        // after this tap's extraction, never before: publishing cancels requests running on the session
        assertEquals(listOf("extract:probe", "refresh:stale-id"), refresher.log)
    }

    @Test
    fun `an expired id for an upload is replaced too, and the upload skips the probe`() {
        val refresher = FakeRefresher()
        val (_, seen) =
            resolve(guard(refresher, { stale }), refresher, ContentHints(isUploaded = true)) { stream("WEB_REMIX__po") }
        assertEquals(listOf("within:hard-expired"), refresher.calls)
        assertEquals(listOf(null), seen.map { it.playbackClientOverrideId })
    }

    @Test
    fun `a fresh id is left alone and the probe's stream is used without a full extraction`() {
        val refresher = FakeRefresher()
        val result = stream(fast)
        val (got, seen) = resolve(guard(refresher, { fresh }), refresher) { result }
        assertSame(result, got)
        assertTrue(refresher.calls.isEmpty())
        assertEquals(listOf("VISIONOS_0_1"), seen.map { it.playbackClientOverrideId })
    }

    @Test
    fun `the probe keeps the caller's hints apart from the client override`() {
        val refresher = FakeRefresher()
        val hints = ContentHints(isExplicit = true).withStreamCapabilities(allowHls = false, allowSabr = false, allowBoundedRange = true)
        val (_, seen) = resolve(guard(refresher, { fresh }), refresher, hints) { stream(fast) }
        assertEquals(true, seen.single().isExplicit)
        assertTrue(seen.single().allowBoundedRange)
        assertFalse(seen.single().allowHls)
    }

    private fun candidateFailures(): List<Throwable> =
        listOf(
            failure(StreamResolveException.Reason.UNAVAILABLE),
            failure(StreamResolveException.Reason.NETWORK, InnerTubeHttpException("player", HttpStatusCode.BadRequest)),
            // the HTTP exception may sit one level down
            failure(StreamResolveException.Reason.NETWORK, IllegalStateException("wrapped", InnerTubeHttpException("player", HttpStatusCode.BadRequest))),
        )

    @Test
    fun `a probe failure that may mean a refused id asks for a canary check and then runs the full extraction`() {
        for (error in candidateFailures()) {
            val refresher = FakeRefresher(confirmOutcome = RejectionOutcome.REFRESHED)
            val result = stream(fast)
            val (got, seen) =
                resolve(guard(refresher, { fresh }), refresher) { h ->
                    if (h.playbackClientOverrideId != null) throw error else result
                }
            assertSame(result, got)
            assertEquals(listOf("confirm:probe-rejected:false"), refresher.calls)
            assertEquals(listOf("extract:probe", "refresh:probe-rejected", "extract:full"), refresher.log)
            assertEquals(listOf("VISIONOS_0_1", null), seen.map { it.playbackClientOverrideId })
        }
    }

    @Test
    fun `a removed song whose canary plays runs the full extraction and changes nothing`() {
        val refresher = FakeRefresher(confirmOutcome = RejectionOutcome.NOT_CONFIRMED)
        val error = failure(StreamResolveException.Reason.UNAVAILABLE)
        val outcome = runCatching {
            resolve(guard(refresher, { fresh }), refresher) { h ->
                if (h.playbackClientOverrideId != null) throw error else throw error
            }
        }
        assertSame(error, outcome.exceptionOrNull())
        assertEquals(listOf("confirm:probe-rejected:false"), refresher.calls) // no refresh, no background refresh
    }

    @Test
    fun `timeouts, resets, ssl errors, other statuses and offline are never a rejection signal`() {
        val failures =
            listOf<Throwable>(
                failure(StreamResolveException.Reason.NETWORK, SocketTimeoutException("timeout")),
                failure(StreamResolveException.Reason.NETWORK, IOException("Connection reset")),
                failure(StreamResolveException.Reason.NETWORK, SSLException("handshake")),
                failure(StreamResolveException.Reason.NETWORK, UnknownHostException("offline")),
                failure(StreamResolveException.Reason.NETWORK, ConnectException("refused")),
                failure(StreamResolveException.Reason.NETWORK, InnerTubeHttpException("player", HttpStatusCode.TooManyRequests)),
                failure(StreamResolveException.Reason.NETWORK, InnerTubeHttpException("player", HttpStatusCode.ServiceUnavailable)),
                failure(StreamResolveException.Reason.NETWORK, InnerTubeHttpException("player", HttpStatusCode.Forbidden)),
                failure(StreamResolveException.Reason.NETWORK, null),
                // an IOException anywhere in the chain rules it out, even next to a 400
                failure(StreamResolveException.Reason.NETWORK, IOException("io", InnerTubeHttpException("player", HttpStatusCode.BadRequest))),
                failure(StreamResolveException.Reason.AGE_RESTRICTED),
                failure(StreamResolveException.Reason.NO_PLAYABLE_STREAM),
                failure(StreamResolveException.Reason.UNKNOWN),
                IllegalArgumentException("InnerTubeX returned no playable stream"),
                IOException("reset"),
            )
        for (error in failures) {
            assertFalse("candidate signal for $error", VisitorRejection.isCandidateSignal(error))
            val refresher = FakeRefresher()
            val result = stream(fast)
            val (got, _) =
                resolve(guard(refresher, { fresh }), refresher) { h ->
                    if (h.playbackClientOverrideId != null) throw error else result
                }
            assertSame(result, got)
            assertTrue("calls for $error: ${refresher.calls}", refresher.calls.isEmpty())
        }
    }

    @Test
    fun `a full extraction that fails still fails the same way`() {
        val refresher = FakeRefresher()
        val error = failure(StreamResolveException.Reason.UNKNOWN)
        try {
            resolve(guard(refresher, { fresh }), refresher) { throw error }
            fail("expected the failure")
        } catch (e: StreamResolveException) {
            assertSame(error, e)
        }
    }

    @Test
    fun `a slow client alone no longer schedules a refresh`() {
        val refresher = FakeRefresher()
        val slow = stream("WEB_REMIX__po")
        val (got, _) =
            resolve(guard(refresher, { fresh }), refresher) { h ->
                if (h.playbackClientOverrideId != null) throw failure(StreamResolveException.Reason.AGE_RESTRICTED) else slow
            }
        assertSame(slow, got)
        assertTrue(refresher.calls.isEmpty())
    }

    @Test
    fun `a fast full extraction schedules nothing`() {
        val refresher = FakeRefresher()
        resolve(guard(refresher, { fresh }), refresher) { h ->
            if (h.playbackClientOverrideId != null) throw failure(StreamResolveException.Reason.UNKNOWN) else stream(fast)
        }
        assertTrue(refresher.calls.isEmpty())
    }

    @Test
    fun `uploaded and kids content skip the probe and the confirmation`() {
        for (hints in listOf(ContentHints(isUploaded = true), ContentHints(isKidsContent = true))) {
            val refresher = FakeRefresher()
            val slow = stream("WEB_REMIX__po")
            val (got, seen) = resolve(guard(refresher, { fresh }), refresher, hints) { slow }
            assertSame(slow, got)
            assertEquals(listOf(null), seen.map { it.playbackClientOverrideId })
            assertTrue(refresher.calls.isEmpty())
        }
    }

    @Test
    fun `video, live, age-gated, local, caller-chosen client and retry-after-failure skip the probe`() {
        val cases =
            listOf(
                ContentHints(wantVideo = true) to emptySet(),
                ContentHints(isLive = true) to emptySet(),
                ContentHints(isAgeRestricted = true) to emptySet(),
                ContentHints(isLocal = true) to emptySet(),
                ContentHints(playbackClientOverrideId = "TVHTML5") to emptySet(),
                ContentHints() to setOf("VISIONOS"),
            )
        for ((hints, excluded) in cases) {
            val refresher = FakeRefresher()
            val (_, seen) = resolve(guard(refresher, { fresh }), refresher, hints, excluded) { stream("WEB_REMIX__po") }
            assertEquals("$hints $excluded", 1, seen.size)
            assertEquals(hints.playbackClientOverrideId, seen.single().playbackClientOverrideId)
            assertTrue(refresher.calls.isEmpty())
        }
    }

    @Test
    fun `a missing or unreadable id never triggers the pre-emptive refresh`() {
        for (id in listOf(null, "", "garbage!!")) {
            val refresher = FakeRefresher()
            resolve(guard(refresher, { id }), refresher) { stream(fast) }
            assertTrue(refresher.calls.isEmpty())
        }
    }

    @Test
    fun `candidate signal is UNAVAILABLE or a NETWORK reply with HTTP 400`() {
        assertTrue(VisitorRejection.isCandidateSignal(failure(StreamResolveException.Reason.UNAVAILABLE)))
        assertTrue(VisitorRejection.isCandidateSignal(failure(StreamResolveException.Reason.NETWORK, InnerTubeHttpException("p", HttpStatusCode.BadRequest))))
        assertFalse(VisitorRejection.isCandidateSignal(failure(StreamResolveException.Reason.NETWORK)))
        assertFalse(VisitorRejection.isCandidateSignal(IllegalStateException("x")))
    }

    // ---- a visitor-id change cancels requests running on the live session ----

    private fun sessionChange() = CancellationException("InnerTube session changed")

    @Test
    fun `a session change during the probe goes on to the full extraction`() {
        val refresher = FakeRefresher()
        val full = stream("WEB_REMIX__po")
        val (got, seen) =
            resolve(guard(refresher, { fresh }), refresher) { h ->
                if (h.playbackClientOverrideId != null) throw sessionChange() else full
            }
        assertSame(full, got)
        assertEquals(listOf("VISIONOS_0_1", null), seen.map { it.playbackClientOverrideId })
        assertTrue(refresher.calls.isEmpty()) // not a rejection signal
    }

    @Test
    fun `a session change during the full extraction is retried once`() {
        val refresher = FakeRefresher()
        val result = stream("WEB_REMIX__po")
        val calls = AtomicInteger()
        val (got, _) =
            resolve(guard(refresher, { fresh }), refresher, ContentHints(isUploaded = true)) {
                if (calls.incrementAndGet() == 1) throw sessionChange() else result
            }
        assertSame(result, got)
        assertEquals(2, calls.get())
    }

    @Test
    fun `an ordinary song survives a session change in the probe and again in the full extraction`() {
        val refresher = FakeRefresher()
        val result = stream("WEB_REMIX__po")
        val calls = AtomicInteger()
        val (got, _) =
            resolve(guard(refresher, { fresh }), refresher) {
                if (calls.incrementAndGet() <= 2) throw sessionChange() else result
            }
        assertSame(result, got)
        assertEquals(3, calls.get()) // probe, full, retry
    }

    @Test
    fun `a second session change propagates`() {
        val refresher = FakeRefresher()
        val calls = AtomicInteger()
        val outcome =
            runCatching {
                resolve(guard(refresher, { fresh }), refresher, ContentHints(isUploaded = true)) {
                    calls.incrementAndGet()
                    throw sessionChange()
                }
            }
        assertEquals("InnerTube session changed", outcome.exceptionOrNull()?.message)
        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertEquals(2, calls.get())
    }

    @Test
    fun `a cancellation that is not a session change propagates untouched`() {
        val refresher = FakeRefresher()
        val calls = AtomicInteger()
        val outcome =
            runCatching {
                resolve(guard(refresher, { fresh }), refresher, ContentHints(isUploaded = true)) {
                    calls.incrementAndGet()
                    throw CancellationException("something else")
                }
            }
        assertEquals("something else", outcome.exceptionOrNull()?.message)
        assertEquals(1, calls.get())
    }

    @Test
    fun `a real cancellation of the caller is not mistaken for a session change`() =
        runBlocking {
            val refresher = FakeRefresher()
            val g = guard(refresher, { fresh })
            val calls = AtomicInteger()
            val job =
                launch(Dispatchers.Default) {
                    g.resolve("song", ContentHints(), emptySet()) {
                        calls.incrementAndGet()
                        currentCoroutineContext().job.cancel() // the caller is cancelled, then the request reports it
                        throw sessionChange()
                    }
                }
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(1, calls.get()) // no retry, no full extraction
        }
}
