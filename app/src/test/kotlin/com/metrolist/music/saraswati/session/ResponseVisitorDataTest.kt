package com.metrolist.music.saraswati.session

import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResponseVisitorDataTest {
    @Test
    fun `reads responseContext visitorData`() {
        val json = """{"responseContext":{"visitorData":"CgtBYmNkZUZnaEppSyiYqPHABjIKCgJJThIEGgAgPQ%3D%3D","serviceTrackingParams":[]},"actions":[]}"""
        assertEquals("CgtBYmNkZUZnaEppSyiYqPHABjIKCgJJThIEGgAgPQ%3D%3D", ResponseVisitorData.parse(json))
    }

    @Test
    fun `absent, blank or malformed gives null`() {
        assertNull(ResponseVisitorData.parse("{}"))
        assertNull(ResponseVisitorData.parse("""{"responseContext":{}}"""))
        assertNull(ResponseVisitorData.parse("""{"responseContext":{"visitorData":""}}"""))
        assertNull(ResponseVisitorData.parse("""{"responseContext":{"visitorData":12}}"""))
        assertNull(ResponseVisitorData.parse("""{"responseContext":"x"}"""))
        assertNull(ResponseVisitorData.parse("<html>"))
        assertNull(ResponseVisitorData.parse(""))
    }

    @Test
    fun `a reply over the byte limit is not read`() =
        runBlocking {
            assertEquals("hello", readLimited(ByteReadChannel("hello".toByteArray()), 5))
            assertEquals("", readLimited(ByteReadChannel(ByteArray(0)), 5))
            assertNull(readLimited(ByteReadChannel("hello!".toByteArray()), 5))
            assertNull(readLimited(ByteReadChannel(ByteArray(10_000)), 512))
        }
}
