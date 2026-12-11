/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

// SARASWATI: stale-session fix — the real VisitorSessionBackend. Every fetch and probe runs on a throwaway InnerTubeX
// session (createIsolatedSession) that shares the app's HTTP client, so nothing reaches the live session until
// VisitorStore.publishIfUnchanged. Why a throwaway for the anonymous fetch: InnerTube.fetchFreshVisitorData() publishes what it
// fetched into the session it runs on.
package com.metrolist.music.saraswati.session

import android.content.Context
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.YouTubeClient
import com.metrolist.music.utils.InnerTubeXPlayer
import com.metrolist.music.utils.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Reads responseContext.visitorData out of an InnerTube JSON reply. Null if absent or the text is not an object. */
internal object ResponseVisitorData {
    fun parse(json: String): String? =
        try {
            val root = Json.parseToJsonElement(json) as? JsonObject
            val context = root?.get("responseContext") as? JsonObject
            (context?.get("visitorData") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
}

@Singleton
class InnerTubeXVisitorBackend
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : VisitorSessionBackend {
        private val store =
            VisitorStore(
                dataStore = context.dataStore,
                getLive = { YouTube.visitorData },
                setLive = { YouTube.visitorData = it },
            )

        override suspend fun stamp(): SessionStamp = store.stamp()

        // A signed-in session sends its cookies on a lightweight account request and takes responseContext.visitorData
        // from the reply. The session's own id is left out of that request: YouTube echoes an id it is given, and the
        // stale one is the problem. The anonymous fetch (sw.js_data) sends no cookie, so it cannot do this.
        override suspend fun fetchAccountVisitorData(): String? {
            // No cookie in memory (the cookie observer has not applied it yet, or it is gone): not signed in as far
            // as a request can tell. The caller treats null as a failed attempt.
            if (YouTube.cookie.isNullOrBlank()) return null
            val throwaway = YouTube.extractionTransport().innerTube.createIsolatedSession(true)
            return try {
                throwaway.visitorData = null
                val response = throwaway.accountMenu(YouTubeClient.WEB_REMIX)
                if (response.status.value !in 200..299) {
                    Timber.w("Account visitor data request failed status=${response.status.value}")
                    null
                } else {
                    readLimited(response.bodyAsChannel(), MAX_ACCOUNT_BODY_BYTES)?.let(ResponseVisitorData::parse)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("Account visitor data request failed type=${e::class.simpleName}")
                null
            } finally {
                throwaway.close()
            }
        }

        override suspend fun fetchAnonymousVisitorData(): String? {
            val throwaway = YouTube.extractionTransport().innerTube.createIsolatedSession(false)
            return try {
                throwaway.visitorData = null
                throwaway.fetchFreshVisitorData()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("Anonymous visitor data request failed type=${e::class.simpleName}")
                null
            } finally {
                throwaway.close()
            }
        }

        override suspend fun probe(
            videoId: String,
            visitorData: String,
        ): ProbeOutcome = InnerTubeXPlayer.probeFastPath(videoId, visitorData)

        override suspend fun publishIfUnchanged(
            expected: SessionStamp,
            visitorData: String,
        ): PublishResult = store.publishIfUnchanged(expected, visitorData)

        private companion object {
            const val MAX_ACCOUNT_BODY_BYTES = 512 * 1024
        }
    }

/** The reply as text, or null if it is longer than [limit] bytes. Reads no more than [limit] + 1 bytes. */
internal suspend fun readLimited(
    channel: ByteReadChannel,
    limit: Int,
): String? {
    val buffer = ByteArray(limit + 1)
    var size = 0
    while (size <= limit) {
        val read = channel.readAvailable(buffer, size, buffer.size - size)
        if (read < 0) break
        size += read
    }
    return if (size > limit) null else String(buffer, 0, size, Charsets.UTF_8)
}
