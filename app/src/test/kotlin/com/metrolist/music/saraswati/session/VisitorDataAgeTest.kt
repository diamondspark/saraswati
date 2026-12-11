package com.metrolist.music.saraswati.session

import com.metrolist.music.saraswati.session.VisitorDataFixtures.DAY_SECONDS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class VisitorDataAgeTest {
    private val now = Instant.parse("2026-12-11T00:00:00Z")

    private fun issuedDaysAgo(
        days: Long,
        extraSeconds: Long = 0,
    ) = VisitorDataFixtures.encode(issuedAtSeconds = now.epochSecond - days * DAY_SECONDS - extraSeconds)

    @Test
    fun `reads the issue time from a real-shaped percent-encoded id`() {
        val issued = Instant.parse("2026-04-20T10:15:30Z")
        val id = VisitorDataFixtures.encode(issuedAtSeconds = issued.epochSecond)
        assertTrue(id.endsWith("%3D") || !id.contains("="))
        assertEquals(issued, VisitorDataAge.issuedAt(id))
    }

    @Test
    fun `reads the same time from the raw padded and unpadded forms`() {
        val issued = Instant.parse("2025-01-02T03:04:05Z")
        val encoded = VisitorDataFixtures.encode("Zz9_-abcdeF", issued.epochSecond)
        val raw = VisitorDataFixtures.encode("Zz9_-abcdeF", issued.epochSecond, percentEncodePadding = false)
        assertEquals(issued, VisitorDataAge.issuedAt(raw))
        assertEquals(issued, VisitorDataAge.issuedAt(raw.trimEnd('=')))
        assertEquals(issued, VisitorDataAge.issuedAt(encoded))
    }

    @Test
    fun `undecodable input has no issue time and never needs a refresh`() {
        val bad =
            listOf(
                null,
                "",
                "   ",
                "not base64 at all!!",
                "%ZZ%3D",
                "AAAA", // decodes, field 0 is not valid protobuf
                "CgtBYmNkZUZnaEppSw", // id field only, no field 5
                "CgtBYmNkZUZnaEppSyiY", // cut in the middle of the varint
                "Cgv_", // length byte claims more bytes than there are
            )
        for (input in bad) {
            assertNull("issuedAt of $input", VisitorDataAge.issuedAt(input))
            assertFalse("needsRefresh of $input", VisitorDataAge.needsRefresh(input, now))
        }
    }

    @Test
    fun `an absent or absurd issue time is ignored`() {
        assertNull(VisitorDataAge.issuedAt(VisitorDataFixtures.encode(issuedAtSeconds = null)))
        assertNull(VisitorDataAge.issuedAt(VisitorDataFixtures.encode(issuedAtSeconds = 0)))
        assertNull(VisitorDataAge.issuedAt(VisitorDataFixtures.encode(issuedAtSeconds = Long.MAX_VALUE / 2)))
    }

    @Test
    fun `boundary is exactly 150 days`() {
        assertFalse(VisitorDataAge.needsRefresh(issuedDaysAgo(0), now))
        assertFalse(VisitorDataAge.needsRefresh(issuedDaysAgo(149), now))
        // one second short of 150 days
        assertFalse(VisitorDataAge.needsRefresh(issuedDaysAgo(150, extraSeconds = -1), now))
        assertTrue(VisitorDataAge.needsRefresh(issuedDaysAgo(150), now))
        assertTrue(VisitorDataAge.needsRefresh(issuedDaysAgo(151), now))
        assertTrue(VisitorDataAge.needsRefresh(issuedDaysAgo(180), now))
        assertTrue(VisitorDataAge.needsRefresh(issuedDaysAgo(400), now))
    }

    @Test
    fun `an id issued in the future is not stale`() {
        val future = VisitorDataFixtures.encode(issuedAtSeconds = now.epochSecond + 30 * DAY_SECONDS)
        assertFalse(VisitorDataAge.needsRefresh(future, now))
    }

    @Test
    fun `hard expiry is 178 days`() {
        assertFalse(VisitorDataAge.needsHardRefresh(issuedDaysAgo(150), now))
        assertFalse(VisitorDataAge.needsHardRefresh(issuedDaysAgo(177), now))
        assertFalse(VisitorDataAge.needsHardRefresh(issuedDaysAgo(178, extraSeconds = -1), now))
        assertTrue(VisitorDataAge.needsHardRefresh(issuedDaysAgo(178), now))
        assertTrue(VisitorDataAge.needsHardRefresh(issuedDaysAgo(300), now))
        assertFalse(VisitorDataAge.needsHardRefresh("garbage", now))
        assertFalse(VisitorDataAge.needsHardRefresh(null, now))
    }
}
