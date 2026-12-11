package com.metrolist.music.saraswati.session

import com.metrolist.innertubex.InnerTubeHttpException
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.ExtractedStream
import com.metrolist.innertubex.extraction.StreamDiagnostics
import com.metrolist.innertubex.extraction.StreamResolveException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

/** The real guard and the real refresher together, on a fake backend. */
class SelfHealingFlowTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var now = 1_800_000_000_000L

    @After
    fun tearDown() = scope.cancel()

    private fun stream(profile: String) =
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
            profileId = profile,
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

    private fun refresher(backend: FakeBackend) = VisitorSessionRefresher(backend, scope, { now }, 4_000, 12_000)

    private fun guard(
        backend: FakeBackend,
        refresher: VisitorSessionRefresher,
    ) = StreamSessionGuard(refresher, { backend.visitor }) { now }

    private fun tap(
        guard: StreamSessionGuard,
        probeError: Throwable,
    ): List<String> =
        runBlocking {
            val seen = mutableListOf<String>()
            val full = stream("WEB_REMIX__po")
            val result =
                guard.resolve("song", ContentHints(), emptySet()) { h: ContentHints ->
                    seen += if (h.playbackClientOverrideId != null) "probe" else "full"
                    if (h.playbackClientOverrideId != null) throw probeError else full
                }
            assertSame(full, result)
            seen
        }

    private fun run(
        backend: FakeBackend,
        probeError: Throwable,
    ): List<String> = tap(guard(backend, refresher(backend)), probeError)

    @Test
    fun `a removed song costs one canary request and no refresh`() {
        val backend = FakeBackend() // canaries play
        val seen = run(backend, failure(StreamResolveException.Reason.UNAVAILABLE))
        assertEquals(listOf("probe", "full"), seen)
        assertEquals(1, backend.probes.size)
        assertEquals("currentIdAbcdefgh", backend.probes.single().second) // the live id, given explicitly
        assertEquals(0, backend.anonFetches.get() + backend.accountFetches.get())
        assertTrue(backend.published.isEmpty())
    }

    @Test
    fun `a busy queue of unavailable songs issues at most one canary per minute`() {
        val backend = FakeBackend()
        val refresher = refresher(backend)
        val guard = guard(backend, refresher)
        val error = failure(StreamResolveException.Reason.UNAVAILABLE)
        repeat(30) {
            tap(guard, error)
            now += 1_500 // 30 taps over 45 s
        }
        assertEquals(1, backend.probes.size)
        now += 20_000 // past the minute
        tap(guard, error)
        assertEquals(2, backend.probes.size)
        assertTrue(backend.published.isEmpty())
    }

    @Test
    fun `a timeout on the probe makes no canary request and no refresh`() {
        val backend = FakeBackend()
        run(backend, failure(StreamResolveException.Reason.NETWORK, SocketTimeoutException("timeout")))
        assertTrue(backend.probes.isEmpty())
        assertEquals(0, backend.anonFetches.get())
    }

    @Test
    fun `an HTTP 400 that the canary shares replaces the id before the full extraction`() {
        val backend =
            FakeBackend().apply {
                probeResult = { _, id -> if (id == "currentIdAbcdefgh") ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED }
            }
        val error = failure(StreamResolveException.Reason.NETWORK, InnerTubeHttpException("player", HttpStatusCode.BadRequest))
        val seen = run(backend, error)
        assertEquals(listOf("probe", "full"), seen)
        assertEquals(listOf("anonId1Abcdefgh"), backend.published)
        assertEquals("anonId1Abcdefgh", backend.visitor)
    }

    @Test
    fun `a canary that fails on the network leaves the id alone`() {
        val backend = FakeBackend().apply { probeResult = { _, _ -> ProbeOutcome.INCONCLUSIVE } }
        run(backend, failure(StreamResolveException.Reason.UNAVAILABLE))
        assertEquals(0, backend.anonFetches.get())
        assertTrue(backend.published.isEmpty())
    }
}
