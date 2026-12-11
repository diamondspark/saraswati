/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

// SARASWATI: stale-session fix — DataStore is the arbiter for replacing the stored visitorData. Login and logout both
// write DataStore, and DataStore runs its edits one after another, so one edit {} that checks the stored identity and
// writes the new id in the same step cannot overwrite a login or a logout that landed first.
package com.metrolist.music.saraswati.session

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.metrolist.music.constants.AccountChannelHandleKey
import com.metrolist.music.constants.AccountEmailKey
import com.metrolist.music.constants.AccountNameKey
import com.metrolist.music.constants.DataSyncIdKey
import com.metrolist.music.constants.InnerTubeAuthUserKey
import com.metrolist.music.constants.InnerTubeCookieKey
import com.metrolist.music.constants.VisitorDataKey
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.security.MessageDigest

/**
 * What the stored session looked like when a refresh began. [identity] is a digest of the stored (sealed) cookie
 * blob and the keys that name the account and channel, so a login, a logout or an account switch changes it. The
 * digest is never logged.
 */
data class SessionStamp(
    val visitorData: String?,
    val signedIn: Boolean,
    val identity: String,
) {
    override fun toString() = "SessionStamp(signedIn=$signedIn)"
}

enum class PublishResult {
    /** The new id is in DataStore and in the live session. */
    COMMITTED,

    /** The stored session changed since the stamp; nothing was written. */
    DISCARDED,

    /** DataStore could not write; nothing changed. */
    FAILED,
}

class VisitorStore(
    private val dataStore: DataStore<Preferences>,
    private val getLive: () -> String?,
    private val setLive: (String?) -> Unit,
) {
    suspend fun stamp(): SessionStamp = stampOf(dataStore.data.first())

    /**
     * One edit {}: if the stored values still equal [expected], writes VisitorDataKey and sets the live session's id
     * inside the same transform.
     */
    suspend fun publishIfUnchanged(
        expected: SessionStamp,
        visitorData: String,
    ): PublishResult =
        // A cancellation between setLive and the commit would leave memory and disk apart, so the edit is not
        // cancellable; it is one small local write.
        withContext(NonCancellable) {
            var result = PublishResult.DISCARDED
            try {
                dataStore.edit { prefs ->
                    if (stampOf(prefs) != expected) return@edit
                    prefs[VisitorDataKey] = visitorData
                    setLive(visitorData)
                    result = PublishResult.COMMITTED
                }
                result
            } catch (e: Throwable) {
                // The transform may have set the live id before the write failed; whatever the failure, put the
                // stored one back.
                if (result == PublishResult.COMMITTED && getLive() == visitorData) setLive(expected.visitorData)
                if (e is IOException) {
                    Timber.w("Visitor id write failed type=${e::class.simpleName}")
                    PublishResult.FAILED
                } else {
                    throw e
                }
            }
        }

    companion object {
        fun stampOf(prefs: Preferences): SessionStamp {
            val cookie = prefs[InnerTubeCookieKey]
            val parts =
                listOf(
                    cookie,
                    prefs[DataSyncIdKey],
                    prefs[InnerTubeAuthUserKey],
                    prefs[AccountNameKey],
                    prefs[AccountEmailKey],
                    prefs[AccountChannelHandleKey],
                )
            val digest = MessageDigest.getInstance("SHA-256")
            parts.forEach { part ->
                digest.update((part ?: "\u0001null").toByteArray())
                digest.update(0)
            }
            return SessionStamp(
                visitorData = prefs[VisitorDataKey]?.takeIf { it != "null" },
                signedIn = !cookie.isNullOrBlank(),
                identity = digest.digest().joinToString("") { "%02x".format(it) },
            )
        }
    }
}
