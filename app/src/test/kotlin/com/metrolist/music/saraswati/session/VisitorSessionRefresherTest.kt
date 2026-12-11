package com.metrolist.music.saraswati.session

import com.metrolist.music.saraswati.session.VisitorDataFixtures.DAY_SECONDS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class FakeBackend(
    var visitor: String? = "currentIdAbcdefgh",
    var signedIn: Boolean = false,
) : VisitorSessionBackend {
    var identity = "account-1"
    val anonFetches = AtomicInteger()
    val accountFetches = AtomicInteger()

    /** What reached the live session and DataStore (they are one step). */
    val published = CopyOnWriteArrayList<String>()

    /** (videoId, id the probe was given, id the live session held at that moment) */
    val probes = CopyOnWriteArrayList<Triple<String, String, String?>>()
    val running = AtomicInteger()
    val maxRunning = AtomicInteger()

    var anonResult: (Int) -> String? = { n -> "anonId${n}Abcdefgh" }
    var accountResult: (Int) -> String? = { n -> "acctId${n}Abcdefgh" }
    var probeResult: (videoId: String, id: String) -> ProbeOutcome = { _, _ -> ProbeOutcome.ACCEPTED }
    var publishResult: PublishResult? = null // null = decide from the stamp
    var fetchGate: CompletableDeferred<Unit>? = null
    var hangFetches = false
    var duringFetch: () -> Unit = {}
    var fetchError: Throwable? = null
    var probeError: Throwable? = null

    override suspend fun stamp() = SessionStamp(visitor, signedIn, identity)

    private suspend fun <T> fetching(block: () -> T): T {
        val n = running.incrementAndGet()
        maxRunning.updateAndGet { maxOf(it, n) }
        try {
            if (hangFetches) delay(Long.MAX_VALUE)
            fetchGate?.await()
            duringFetch()
            fetchError?.let { throw it }
            return block()
        } finally {
            running.decrementAndGet()
        }
    }

    override suspend fun fetchAccountVisitorData(): String? = fetching { accountResult(accountFetches.incrementAndGet()) }

    override suspend fun fetchAnonymousVisitorData(): String? = fetching { anonResult(anonFetches.incrementAndGet()) }

    override suspend fun probe(
        videoId: String,
        visitorData: String,
    ): ProbeOutcome {
        probeError?.let { throw it }
        probes += Triple(videoId, visitorData, visitor)
        return probeResult(videoId, visitorData)
    }

    override suspend fun publishIfUnchanged(
        expected: SessionStamp,
        visitorData: String,
    ): PublishResult {
        publishResult?.let { return it }
        if (stamp() != expected) return PublishResult.DISCARDED
        visitor = visitorData
        published += visitorData
        return PublishResult.COMMITTED
    }
}

class VisitorSessionRefresherTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var now = 1_800_000_000_000L // ms

    @After
    fun tearDown() = scope.cancel()

    private fun refresher(
        backend: VisitorSessionBackend,
        requestTimeoutMs: Long = 4_000,
        deadlineMs: Long = 12_000,
    ) = VisitorSessionRefresher(backend, scope, { now }, requestTimeoutMs, deadlineMs)

    private fun idAged(days: Long) = VisitorDataFixtures.encode(issuedAtSeconds = now / 1000 - days * DAY_SECONDS)

    private val staleId get() = idAged(200) // past hard expiry
    private val ageStaleId get() = idAged(160) // 150..178 days
    private val canaryIds = VisitorCanary.VIDEO_IDS

    // ---- publishing and validation ----

    @Test
    fun `a new id is checked on a throwaway session and then published`() =
        runBlocking {
            val backend = FakeBackend(visitor = staleId)
            assertTrue(refresher(backend).refresh("test"))
            assertEquals(listOf("anonId1Abcdefgh"), backend.published)
            assertEquals(1, backend.probes.size)
            val (video, given, liveAtProbe) = backend.probes.single()
            assertEquals(canaryIds.first(), video)
            assertEquals("anonId1Abcdefgh", given)
            assertEquals(staleId, liveAtProbe) // the live session still held the old id
        }

    @Test
    fun `every refresh is validated by canary probes with the candidate, never with a user's song`() =
        runBlocking {
            val backend = FakeBackend(visitor = ageStaleId)
            refresher(backend).refresh("app-start")
            assertTrue(backend.probes.isNotEmpty())
            assertTrue(backend.probes.all { it.first in canaryIds && it.second != ageStaleId })
        }

    @Test
    fun `a candidate refused on every canary is dropped and another is fetched, at most three`() =
        runBlocking {
            val backend =
                FakeBackend().apply {
                    probeResult = { _, id -> if (id == "anonId3Abcdefgh") ProbeOutcome.ACCEPTED else ProbeOutcome.REJECTED }
                }
            assertTrue(refresher(backend).refresh("test"))
            assertEquals(3, backend.anonFetches.get())
            assertEquals(listOf("anonId3Abcdefgh"), backend.published)
            assertTrue(backend.probes.all { it.third == "currentIdAbcdefgh" })
        }

    @Test
    fun `three refused candidates publish nothing and leave the old id in place`() =
        runBlocking {
            val backend = FakeBackend().apply { probeResult = { _, _ -> ProbeOutcome.REJECTED } }
            assertFalse(refresher(backend).refresh("test"))
            assertEquals(3, backend.anonFetches.get())
            assertTrue(backend.published.isEmpty())
            assertEquals("currentIdAbcdefgh", backend.visitor)
        }

    @Test
    fun `one refused canary is not enough when the other plays`() =
        runBlocking {
            val backend =
                FakeBackend().apply {
                    probeResult = { video, _ -> if (video == canaryIds[0]) ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED }
                }
            assertTrue(refresher(backend).refresh("test"))
            assertEquals(1, backend.anonFetches.get())
            assertEquals(2, backend.probes.size)
        }

    @Test
    fun `a canary that cannot tell publishes nothing and counts as a failed attempt`() =
        runBlocking {
            val backend = FakeBackend().apply { probeResult = { _, _ -> ProbeOutcome.INCONCLUSIVE } }
            val refresher = refresher(backend)
            assertFalse(refresher.refresh("test"))
            assertEquals(1, backend.probes.size)
            assertTrue(backend.published.isEmpty())
            // backing off: the next try does not even fetch
            now += 30_000
            assertFalse(refresher.refresh("again"))
            assertEquals(1, backend.anonFetches.get())
        }

    @Test
    fun `a candidate that is itself old enough to need replacing is not used`() =
        runBlocking {
            val backend = FakeBackend().apply { anonResult = { idAged(151) } }
            assertFalse(refresher(backend).refresh("test"))
            assertTrue(backend.probes.isEmpty() && backend.published.isEmpty())
        }

    @Test
    fun `a malformed or unchanged id from the fetch is not used`() =
        runBlocking {
            for (result in listOf("has a space\";alert(1)//", "currentIdAbcdefgh")) {
                val backend = FakeBackend().apply { anonResult = { result } }
                assertFalse(refresher(backend).refresh("test"))
                assertTrue(backend.published.isEmpty() && backend.probes.isEmpty())
            }
        }

    // ---- rate limit and back-off ----

    @Test
    fun `after any successful publish no refresh runs for ten minutes, stale id or not`() =
        runBlocking {
            val backend = FakeBackend()
            val refresher = refresher(backend)
            assertTrue(refresher.refresh("one"))
            now += 9 * 60_000
            backend.visitor = staleId // even a stale id waits
            assertFalse(refresher.refresh("two"))
            assertEquals(1, backend.anonFetches.get())
            now += 2 * 60_000
            assertTrue(refresher.refresh("three"))
            assertEquals(2, backend.anonFetches.get())
        }

    @Test
    fun `failure back-off doubles from one minute to a thirty minute cap and resets on success`() =
        runBlocking {
            val backend = FakeBackend(visitor = staleId).apply { anonResult = { null } }
            val refresher = refresher(backend)
            var fetches = 0

            suspend fun attempt(afterMs: Long, expectFetch: Boolean) {
                now += afterMs
                refresher.refresh("t")
                if (expectFetch) fetches++
                assertEquals(fetches, backend.anonFetches.get())
            }
            attempt(0, true) // failure 1: wait 60 s
            for (k in 1..9) { // failure k+1 comes after waiting 60 s, 2 min, 4 min ... capped at 30 min
                val wait = minOf(60_000L shl (k - 1), 30 * 60_000L)
                attempt(wait - 1_000, false)
                attempt(2_000, true)
            }
            // success resets it
            backend.anonResult = { n -> "anonId${n}Abcdefgh" }
            attempt(30 * 60_000L + 1_000, true)
            assertEquals(1, backend.published.size)
        }

    @Test
    fun `back-off ends early when the account changes`() =
        runBlocking {
            val backend = FakeBackend(visitor = staleId).apply { anonResult = { null } }
            val refresher = refresher(backend)
            refresher.refresh("one")
            now += 10_000
            backend.identity = "account-2" // logged in as someone else
            refresher.refresh("two")
            assertEquals(2, backend.anonFetches.get())
        }

    @Test
    fun `a discarded refresh counts as an attempt and is not rerun at once`() =
        runBlocking {
            // another path set an id meanwhile; the account is the same
            val backend = FakeBackend(visitor = staleId).apply { duringFetch = { visitor = "loginPageIdAbcdefgh" } }
            val refresher = refresher(backend)
            assertFalse(refresher.refresh("one"))
            assertTrue(backend.published.isEmpty())
            backend.duringFetch = {}
            now += 10_000
            assertFalse(refresher.refresh("two"))
            assertEquals(1, backend.anonFetches.get())
            now += 60_000
            assertTrue(refresher.refresh("three"))
        }

    @Test
    fun `a change of account clears the hold a discard left`() =
        runBlocking {
            val backend = FakeBackend(visitor = staleId).apply { duringFetch = { identity = "account-2" } }
            val refresher = refresher(backend)
            assertFalse(refresher.refresh("one"))
            backend.duringFetch = {}
            now += 5_000
            assertTrue(refresher.refresh("two")) // a different question: the new account's own id
            assertEquals(2, backend.anonFetches.get())
        }

    @Test
    fun `a failed write is a failed attempt with back-off`() =
        runBlocking {
            val backend = FakeBackend().apply { publishResult = PublishResult.FAILED }
            val refresher = refresher(backend)
            assertFalse(refresher.refresh("one"))
            now += 10_000
            assertFalse(refresher.refresh("two"))
            assertEquals(1, backend.anonFetches.get())
        }

    // ---- confirmed rejection ----

    @Test
    fun `a canary that plays means the song was the problem and nothing changes`() =
        runBlocking {
            val backend = FakeBackend()
            val outcome = refresher(backend).confirmRejectionAndRefresh(5_000, "t", "currentIdAbcdefgh")
            assertEquals(RejectionOutcome.NOT_CONFIRMED, outcome)
            assertEquals(1, backend.probes.size)
            // the live id is tried on a throwaway session by passing it explicitly
            assertEquals(Pair(canaryIds[0], "currentIdAbcdefgh"), backend.probes.single().let { it.first to it.second })
            assertEquals(0, backend.anonFetches.get() + backend.accountFetches.get())
            assertTrue(backend.published.isEmpty())
        }

    @Test
    fun `a canary that fails on the network is inconclusive and nothing changes`() =
        runBlocking {
            val backend = FakeBackend().apply { probeResult = { _, _ -> ProbeOutcome.INCONCLUSIVE } }
            assertEquals(RejectionOutcome.NOT_CONFIRMED, refresher(backend).confirmRejectionAndRefresh(5_000, "t", "currentIdAbcdefgh"))
            assertEquals(1, backend.probes.size)
            assertEquals(0, backend.anonFetches.get())
        }

    @Test
    fun `when every canary is refused the id is replaced even inside the ten minute window`() =
        runBlocking {
            val backend =
                FakeBackend().apply {
                    // the id the phone holds first is refused; the new ones are fine
                    probeResult = { _, id -> if (id == "currentIdAbcdefgh" || id == "anonId1Abcdefgh") ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED }
                }
            val refresher = refresher(backend)
            assertEquals(RejectionOutcome.REFRESHED, refresher.confirmRejectionAndRefresh(5_000, "t", "currentIdAbcdefgh"))
            assertEquals(listOf("anonId2Abcdefgh"), backend.published)
            now += 60_000
            backend.probeResult = { _, id -> if (id == "anonId2Abcdefgh") ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED }
            assertEquals(RejectionOutcome.REFRESHED, refresher.confirmRejectionAndRefresh(5_000, "t", "anonId2Abcdefgh"))
            assertEquals(listOf("anonId2Abcdefgh", "anonId3Abcdefgh"), backend.published)
        }

    @Test
    fun `the back-off still holds for a confirmed rejection`() =
        runBlocking {
            val backend =
                FakeBackend().apply {
                    anonResult = { null }
                    probeResult = { _, _ -> ProbeOutcome.REJECTED }
                }
            val refresher = refresher(backend)
            assertEquals(RejectionOutcome.NOT_REFRESHED, refresher.confirmRejectionAndRefresh(5_000, "t", "currentIdAbcdefgh"))
            val probesBefore = backend.probes.size
            now += 10_000
            assertEquals(RejectionOutcome.NOT_REFRESHED, refresher.confirmRejectionAndRefresh(5_000, "t", "currentIdAbcdefgh"))
            assertEquals(probesBefore, backend.probes.size)
            assertEquals(1, backend.anonFetches.get())
        }

    @Test
    fun `an id another caller already replaced is not replaced again`() =
        runBlocking {
            val backend = FakeBackend(visitor = "newerIdAbcdefgh")
            val outcome = refresher(backend).confirmRejectionAndRefresh(5_000, "t", "olderIdAbcdefgh")
            assertEquals(RejectionOutcome.REFRESHED, outcome)
            assertTrue(backend.probes.isEmpty())
            assertEquals(0, backend.anonFetches.get())
        }

    @Test
    fun `a canary that was not refused is remembered for a minute so unavailable songs in a row cost no network`() =
        runBlocking {
            val backend = FakeBackend()
            val refresher = refresher(backend)
            repeat(10) {
                assertEquals(RejectionOutcome.NOT_CONFIRMED, refresher.confirmRejectionAndRefresh(5_000, "t", "currentIdAbcdefgh"))
                now += 3_000
            }
            assertEquals(1, backend.probes.size)
            now += 40_000 // past the minute
            refresher.confirmRejectionAndRefresh(5_000, "t", "currentIdAbcdefgh")
            assertEquals(2, backend.probes.size)
        }

    // ---- signed-in sessions ----

    @Test
    fun `a signed-in age-based refresh takes only an id paired with the account`() =
        runBlocking {
            val backend = FakeBackend(visitor = ageStaleId, signedIn = true)
            assertTrue(refresher(backend).refresh("test"))
            assertEquals(1, backend.accountFetches.get())
            assertEquals(0, backend.anonFetches.get())
            assertEquals(listOf("acctId1Abcdefgh"), backend.published)
        }

    @Test
    fun `a signed-in age-based refresh never falls back to an anonymous id`() =
        runBlocking {
            for (account in listOf<(Int) -> String?>({ null }, { "currentIdAbcdefgh" }, { "bad id" })) {
                val backend = FakeBackend(signedIn = true).apply { accountResult = account }
                assertFalse(refresher(backend).refresh("test"))
                assertEquals(0, backend.anonFetches.get())
                assertTrue(backend.published.isEmpty())
            }
        }

    @Test
    fun `a signed-in age-based refresh whose paired id is refused fails without an anonymous fallback`() =
        runBlocking {
            val backend = FakeBackend(visitor = ageStaleId, signedIn = true).apply { probeResult = { _, _ -> ProbeOutcome.REJECTED } }
            assertFalse(refresher(backend).refresh("test"))
            assertEquals(0, backend.anonFetches.get())
            assertTrue(backend.published.isEmpty())
        }

    @Test
    fun `a signed-in id past hard expiry takes the paired id first and falls back to anonymous`() =
        runBlocking {
            val unavailable = FakeBackend(visitor = staleId, signedIn = true).apply { accountResult = { null } }
            assertTrue(refresher(unavailable).refresh("t"))
            assertEquals(listOf("anonId1Abcdefgh"), unavailable.published)

            val paired = FakeBackend(visitor = staleId, signedIn = true)
            assertTrue(refresher(paired).refresh("t"))
            assertEquals(listOf("acctId1Abcdefgh"), paired.published)
            assertEquals(0, paired.anonFetches.get())

            val refused =
                FakeBackend(visitor = staleId, signedIn = true).apply {
                    probeResult = { _, id -> if (id.startsWith("acct")) ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED }
                }
            assertTrue(refresher(refused).refresh("t"))
            assertEquals(1, refused.accountFetches.get())
            assertEquals(listOf("anonId1Abcdefgh"), refused.published)
        }

    @Test
    fun `a confirmed rejection on a signed-in phone asks with the account first, then anonymous`() =
        runBlocking {
            val backend =
                FakeBackend(signedIn = true).apply {
                    accountResult = { null }
                    probeResult = { _, id -> if (id == "currentIdAbcdefgh") ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED }
                }
            assertEquals(RejectionOutcome.REFRESHED, refresher(backend).confirmRejectionAndRefresh(5_000, "t", "currentIdAbcdefgh"))
            assertEquals(1, backend.accountFetches.get())
            assertEquals(listOf("anonId1Abcdefgh"), backend.published)
        }

    @Test
    fun `a signed-out refresh never makes the account request`() =
        runBlocking {
            val backend = FakeBackend(visitor = staleId, signedIn = false)
            assertTrue(refresher(backend).refresh("test"))
            assertEquals(0, backend.accountFetches.get())
            assertEquals(1, backend.anonFetches.get())
        }

    // ---- compare-and-set (the fake compares the whole stamp, as DataStore does) ----

    @Test
    fun `a new id is discarded when the id changed while the refresh ran`() =
        runBlocking {
            val backend = FakeBackend(visitor = staleId).apply { duringFetch = { visitor = "loginPageIdAbcdefgh" } }
            assertFalse(refresher(backend).refresh("test"))
            assertTrue(backend.published.isEmpty())
            assertEquals("loginPageIdAbcdefgh", backend.visitor)
        }

    @Test
    fun `a new id is discarded when the user signed in, out or switched account while the refresh ran`() =
        runBlocking {
            val signedOut = FakeBackend(visitor = staleId, signedIn = true).apply { duringFetch = { signedIn = false; identity = "none" } }
            assertFalse(refresher(signedOut).refresh("a"))
            assertTrue(signedOut.published.isEmpty())

            val signedIn = FakeBackend(visitor = staleId, signedIn = false).apply { duringFetch = { signedIn = true; identity = "acct" } }
            assertFalse(refresher(signedIn).refresh("b"))
            assertTrue(signedIn.published.isEmpty())

            val switched = FakeBackend(visitor = staleId, signedIn = true).apply { duringFetch = { identity = "account-2" } }
            assertFalse(refresher(switched).refresh("c"))
            assertTrue(switched.published.isEmpty())
        }

    // ---- robustness ----

    @Test
    fun `never throws when the backend does`() =
        runBlocking {
            val fetchFails = FakeBackend().apply { fetchError = IllegalStateException("boom") }
            assertFalse(refresher(fetchFails).refresh("a"))

            val probeFails = FakeBackend().apply { probeError = RuntimeException("probe") }
            assertFalse(refresher(probeFails).refresh("c"))
            assertEquals(RejectionOutcome.NOT_REFRESHED, refresher(probeFails).confirmRejectionAndRefresh(1_000, "d", "currentIdAbcdefgh"))
            assertFalse(refresher(fetchFails).refreshWithin(1_000, "e"))
        }

    @Test
    fun `many callers share one refresh`() =
        runBlocking {
            val backend = FakeBackend().apply { fetchGate = CompletableDeferred() }
            val refresher = refresher(backend)
            val callers = List(10) { async(Dispatchers.Default) { refresher.refreshWithin(10_000, "tap") } }
            withTimeout(5_000) { while (backend.running.get() == 0) delay(5) }
            delay(100)
            backend.fetchGate!!.complete(Unit)
            val results = callers.awaitAll()
            assertEquals(10, results.count { it }) // every caller sees the one result
            assertEquals(1, backend.anonFetches.get())
            assertEquals(1, backend.maxRunning.get())
            assertEquals(1, backend.published.size)
        }

    @Test
    fun `many rejected taps share one canary check`() =
        runBlocking {
            val backend = FakeBackend().apply { fetchGate = CompletableDeferred(); probeResult = { _, id -> if (id == "currentIdAbcdefgh") ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED } }
            val refresher = refresher(backend)
            val callers = List(10) { async(Dispatchers.Default) { refresher.confirmRejectionAndRefresh(10_000, "tap", "currentIdAbcdefgh") } }
            withTimeout(5_000) { while (backend.running.get() == 0) delay(5) }
            delay(100)
            backend.fetchGate!!.complete(Unit)
            val results = callers.awaitAll()
            assertTrue(results.all { it == RejectionOutcome.REFRESHED })
            // one canary on the live id (both canary videos refused) plus one on the candidate
            assertEquals(3, backend.probes.size)
            assertEquals(1, backend.anonFetches.get())
        }

    @Test
    fun `a caller that times out carries on with the old id and the refresh still lands`() =
        runBlocking {
            val backend = FakeBackend(visitor = staleId).apply { fetchGate = CompletableDeferred() }
            val refresher = refresher(backend)
            assertFalse(refresher.refreshWithin(50, "slow"))
            assertTrue(backend.published.isEmpty())
            backend.fetchGate!!.complete(Unit)
            withTimeout(5_000) { while (backend.published.isEmpty()) delay(5) }
            assertEquals(listOf("anonId1Abcdefgh"), backend.published)
        }

    @Test
    fun `a request that hangs is cut off after the per-request timeout and counts as a failed attempt`() =
        runBlocking {
            val backend = FakeBackend().apply { hangFetches = true }
            val refresher = refresher(backend, requestTimeoutMs = 50)
            assertFalse(withTimeout(5_000) { refresher.refresh("slow") })
            assertTrue(backend.published.isEmpty())
            backend.hangFetches = false
            now += 10_000
            assertFalse(refresher.refresh("again")) // backing off: no request is made
            assertEquals(0, backend.anonFetches.get())
        }

    @Test
    fun `the whole refresh stops at the hard deadline and counts as a failure`() =
        runBlocking {
            val backend = FakeBackend().apply { fetchGate = CompletableDeferred() }
            val refresher = refresher(backend, requestTimeoutMs = 60_000, deadlineMs = 100)
            assertFalse(withTimeout(5_000) { refresher.refresh("slow") })
            backend.fetchGate = null
            now += 10_000
            assertFalse(refresher.refresh("again"))
            assertEquals(0, backend.anonFetches.get()) // the first fetch never ended; the second was skipped
        }

    @Test
    fun `refreshAsync runs in the background`() =
        runBlocking {
            val backend = FakeBackend()
            refresher(backend).refreshAsync("bg")
            withTimeout(5_000) { while (backend.published.isEmpty()) delay(5) }
            assertEquals(1, backend.published.size)
        }

    @Test
    fun `a request cancelled from outside is a failed refresh and the caller carries on`() =
        runBlocking {
            val backend = FakeBackend().apply { fetchError = kotlinx.coroutines.CancellationException("HttpClient closed") }
            val refresher = refresher(backend)
            assertFalse(refresher.refresh("a"))
            assertEquals(RejectionOutcome.NOT_REFRESHED, refresher(backend.apply { probeResult = { _, _ -> ProbeOutcome.REJECTED } }).confirmRejectionAndRefresh(5_000, "b", "currentIdAbcdefgh"))
        }

    @Test
    fun `a shared job cancelled with its scope does not cancel a caller that is still active`() =
        runBlocking {
            val ownScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val backend = FakeBackend().apply { fetchGate = CompletableDeferred() }
            val refresher = VisitorSessionRefresher(backend, ownScope, { now }, 4_000, 12_000)
            val caller = async(Dispatchers.Default) { refresher.refreshWithin(10_000, "tap") }
            withTimeout(5_000) { while (backend.running.get() == 0) delay(5) }
            ownScope.cancel()
            assertFalse(caller.await()) // a failed refresh, not an exception
            assertTrue(backend.published.isEmpty())
        }

    @Test
    fun `a caller that is cancelled itself is still cancelled`() =
        runBlocking {
            val backend = FakeBackend().apply { fetchGate = CompletableDeferred() }
            val refresher = refresher(backend)
            val caller = async(Dispatchers.Default) { refresher.refreshWithin(10_000, "tap") }
            withTimeout(5_000) { while (backend.running.get() == 0) delay(5) }
            caller.cancel()
            assertTrue(runCatching { caller.await() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            backend.fetchGate!!.complete(Unit)
            Unit
        }

    @Test
    fun `a confirmed rejection that joined a failing refresh runs its own check afterwards`() =
        runBlocking {
            // signed in, id under 178 days: the proactive refresh asks only for an account-paired id and fails
            val backend =
                FakeBackend(signedIn = true).apply {
                    accountResult = { null }
                    fetchGate = CompletableDeferred()
                    probeResult = { _, id -> if (id == "currentIdAbcdefgh") ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED }
                }
            val refresher = refresher(backend)
            refresher.refreshAsync("stale-id")
            withTimeout(5_000) { while (backend.running.get() == 0) delay(5) }
            val confirm = async(Dispatchers.Default) { refresher.confirmRejectionAndRefresh(10_000, "tap", "currentIdAbcdefgh") }
            delay(100) // it joins the running refresh
            backend.fetchGate!!.complete(Unit)
            assertEquals(RejectionOutcome.REFRESHED, confirm.await())
            // the refresh found no paired id; the confirmation then took the anonymous fallback
            assertEquals(listOf("anonId1Abcdefgh"), backend.published)
        }

    @Test
    fun `a failed proactive refresh does not put a confirmed rejection into back-off`() =
        runBlocking {
            val backend =
                FakeBackend(signedIn = true).apply {
                    accountResult = { null }
                    probeResult = { _, id -> if (id == "currentIdAbcdefgh") ProbeOutcome.REJECTED else ProbeOutcome.ACCEPTED }
                }
            val refresher = refresher(backend)
            assertFalse(refresher.refresh("stale-id")) // paired-only, fails, backs off
            now += 5_000
            assertEquals(RejectionOutcome.REFRESHED, refresher.confirmRejectionAndRefresh(5_000, "tap", "currentIdAbcdefgh"))
            assertEquals(listOf("anonId1Abcdefgh"), backend.published)
        }
}
