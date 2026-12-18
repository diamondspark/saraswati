package com.metrolist.music.saraswati.session

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.metrolist.music.constants.AccountNameKey
import com.metrolist.music.constants.DataSyncIdKey
import com.metrolist.music.constants.InnerTubeCookieKey
import com.metrolist.music.constants.VisitorDataKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** The publish step against a real DataStore on a temp file; the "live session" is a plain variable. */
class VisitorStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var live: String? = "oldIdAbcdefgh"

    @After
    fun tearDown() = scope.cancel()

    private fun dataStore() = PreferenceDataStoreFactory.create(scope = scope) { folder.newFile("prefs.preferences_pb") }

    private fun store(dataStore: DataStore<Preferences>) = VisitorStore(dataStore, { live }, { live = it })

    private suspend fun DataStore<Preferences>.signedInAs(
        cookie: String,
        id: String = "oldIdAbcdefgh",
        account: String = "Test Person",
    ) = edit {
        it[InnerTubeCookieKey] = cookie
        it[VisitorDataKey] = id
        it[DataSyncIdKey] = "sync-1"
        it[AccountNameKey] = account
    }

    @Test
    fun `publishing writes the key and the live id in one step`() =
        runBlocking {
            val ds = dataStore()
            ds.edit { it[VisitorDataKey] = "oldIdAbcdefgh" }
            val store = store(ds)
            val stamp = store.stamp()
            assertEquals(PublishResult.COMMITTED, store.publishIfUnchanged(stamp, "newIdAbcdefgh"))
            assertEquals("newIdAbcdefgh", ds.data.first()[VisitorDataKey])
            assertEquals("newIdAbcdefgh", live)
        }

    @Test
    fun `a login that lands between the fetch and the publish wins and the refresher writes nothing`() =
        runBlocking {
            val ds = dataStore()
            ds.edit { it[VisitorDataKey] = "oldIdAbcdefgh" } // signed out
            val store = store(ds)
            val stamp = store.stamp()
            ds.signedInAs(cookie = "sealed-cookie-blob", id = "loginPageIdAbcdefgh") // the login's write
            assertEquals(PublishResult.DISCARDED, store.publishIfUnchanged(stamp, "newIdAbcdefgh"))
            assertEquals("loginPageIdAbcdefgh", ds.data.first()[VisitorDataKey])
            assertEquals("oldIdAbcdefgh", live) // memory untouched; the app's observer syncs it from the login's write
        }

    @Test
    fun `a logout that lands between the fetch and the publish keeps the key removed`() =
        runBlocking {
            val ds = dataStore()
            ds.signedInAs(cookie = "sealed-cookie-blob")
            val store = store(ds)
            val stamp = store.stamp()
            ds.edit { // what forgetAccount removes
                it.remove(InnerTubeCookieKey)
                it.remove(VisitorDataKey)
                it.remove(DataSyncIdKey)
                it.remove(AccountNameKey)
            }
            assertEquals(PublishResult.DISCARDED, store.publishIfUnchanged(stamp, "newIdAbcdefgh"))
            assertNull(ds.data.first()[VisitorDataKey])
            assertEquals("oldIdAbcdefgh", live)
        }

    @Test
    fun `an account switch that keeps the cookie also discards the candidate`() =
        runBlocking {
            val ds = dataStore()
            ds.signedInAs(cookie = "sealed-cookie-blob", account = "Person One")
            val store = store(ds)
            val stamp = store.stamp()
            ds.edit {
                it[DataSyncIdKey] = "sync-2"
                it[AccountNameKey] = "Person Two"
            }
            assertEquals(PublishResult.DISCARDED, store.publishIfUnchanged(stamp, "newIdAbcdefgh"))
            assertEquals("oldIdAbcdefgh", ds.data.first()[VisitorDataKey])
        }

    @Test
    fun `a second refresh with an out of date stamp cannot overwrite the first`() =
        runBlocking {
            val ds = dataStore()
            ds.edit { it[VisitorDataKey] = "oldIdAbcdefgh" }
            val store = store(ds)
            val stamp = store.stamp()
            assertEquals(PublishResult.COMMITTED, store.publishIfUnchanged(stamp, "firstIdAbcdefgh"))
            assertEquals(PublishResult.DISCARDED, store.publishIfUnchanged(stamp, "secondIdAbcdefgh"))
            assertEquals("firstIdAbcdefgh", ds.data.first()[VisitorDataKey])
        }

    /** A DataStore that runs the transform (so the live id is set) and then fails before anything is committed. */
    private fun failingBeforeCommit(
        real: DataStore<Preferences>,
        failure: () -> Throwable,
    ) = object : DataStore<Preferences> {
        override val data = real.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            transform(real.data.first())
            throw failure()
        }
    }

    @Test
    fun `a write that fails is reported, and disk and memory both keep the old id`() =
        runBlocking {
            val real = dataStore()
            real.edit { it[VisitorDataKey] = "oldIdAbcdefgh" }
            val store = store(failingBeforeCommit(real) { IOException("disk full") })
            assertEquals(PublishResult.FAILED, store.publishIfUnchanged(store.stamp(), "newIdAbcdefgh"))
            assertEquals("oldIdAbcdefgh", real.data.first()[VisitorDataKey])
            assertEquals("oldIdAbcdefgh", live)
        }

    @Test
    fun `any other failure before the commit also puts the live id back and goes on`() =
        runBlocking {
            val real = dataStore()
            real.edit { it[VisitorDataKey] = "oldIdAbcdefgh" }
            val store = store(failingBeforeCommit(real) { IllegalStateException("boom") })
            val outcome = runCatching { store.publishIfUnchanged(store.stamp(), "newIdAbcdefgh") }
            assertTrue(outcome.exceptionOrNull() is IllegalStateException)
            assertEquals("oldIdAbcdefgh", real.data.first()[VisitorDataKey])
            assertEquals("oldIdAbcdefgh", live)
        }

    @Test
    fun `a caller cancelled in the middle of a publish still gets a consistent result`() =
        runBlocking {
            val ds = dataStore()
            ds.edit { it[VisitorDataKey] = "oldIdAbcdefgh" }
            val store = store(ds)
            val stamp = store.stamp()
            val job = scope.async { store.publishIfUnchanged(stamp, "newIdAbcdefgh") }
            job.cancel() // the publish is not cancellable, so memory and disk agree whichever way this lands
            runCatching { job.await() }
            val onDisk = ds.data.first()[VisitorDataKey]
            assertEquals(onDisk, live ?: "oldIdAbcdefgh")
        }

    @Test
    fun `the stamp changes with the cookie, the account keys and the id, and never shows the cookie`() =
        runBlocking {
            val ds = dataStore()
            val store = store(ds)
            val signedOut = store.stamp()
            assertFalse(signedOut.signedIn)
            ds.signedInAs(cookie = "sealed-cookie-blob")
            val a = store.stamp()
            assertTrue(a.signedIn)
            assertNotEquals(signedOut, a)
            ds.edit { it[InnerTubeCookieKey] = "sealed-cookie-blob-2" }
            assertNotEquals(a.identity, store.stamp().identity)
            assertFalse(a.toString().contains("sealed"))
            assertFalse(a.identity.contains("sealed"))
        }

    @Test
    fun `the stored text null counts as no id`() =
        runBlocking {
            val ds = dataStore()
            ds.edit { it[VisitorDataKey] = "null" }
            assertNull(store(ds).stamp().visitorData)
        }
}
