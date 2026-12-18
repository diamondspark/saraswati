/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

// SARASWATI: stale-session fix — YouTube's fast playback path (InnerTubeX VISIONOS_0_1) rejects a visitorData whose
// issue time is 180 days old or more; the app used to keep one forever. visitorData is a base64url protobuf: field 1
// is the visitor id, field 5 is a varint holding the issue time in unix seconds. This reads that one field and says
// when the id is old enough to replace. It has no I/O and never throws.
package com.metrolist.music.saraswati.session

import java.net.URLDecoder
import java.time.Duration
import java.time.Instant
import java.util.Base64

object VisitorDataAge {
    // YouTube's cut-off is 180 days; replacing at 150 leaves a month of slack for a phone that was off.
    val REFRESH_AFTER: Duration = Duration.ofDays(150)

    // From here the id is about to be refused (the cut-off is 180 days), so a song waits for the replacement.
    val HARD_REFRESH_AFTER: Duration = Duration.ofDays(178)

    private const val ISSUED_AT_FIELD = 5

    /** The issue time encoded in [visitorData], or null when it cannot be read. */
    fun issuedAt(visitorData: String?): Instant? {
        val bytes = decode(visitorData) ?: return null
        val seconds = runCatching { findVarintField(bytes, ISSUED_AT_FIELD) }.getOrNull() ?: return null
        if (seconds <= 0L || seconds > MAX_PLAUSIBLE_SECONDS) return null
        return Instant.ofEpochSecond(seconds)
    }

    /** True only when the issue time is readable and at least [REFRESH_AFTER] before [now]. */
    fun needsRefresh(
        visitorData: String?,
        now: Instant,
    ): Boolean {
        val issuedAt = issuedAt(visitorData) ?: return false
        return Duration.between(issuedAt, now) >= REFRESH_AFTER
    }

    /** True only when the issue time is readable and at least [HARD_REFRESH_AFTER] before [now]. */
    fun needsHardRefresh(
        visitorData: String?,
        now: Instant,
    ): Boolean {
        val issuedAt = issuedAt(visitorData) ?: return false
        return Duration.between(issuedAt, now) >= HARD_REFRESH_AFTER
    }

    // Year 9999; anything above is a mis-parse rather than a date.
    private const val MAX_PLAUSIBLE_SECONDS = 253_402_300_799L

    private fun decode(visitorData: String?): ByteArray? {
        val raw = visitorData?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            // The login page and the fetch both hand back the percent-encoded form ("...%3D%3D").
            val unescaped = if ('%' in raw) URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") else raw
            val urlSafe = unescaped.trimEnd('=').replace('+', '-').replace('/', '_')
            Base64.getUrlDecoder().decode(urlSafe)
        }.getOrNull()
    }

    /** First varint (wire type 0) value of field [wanted]; null if absent. Throws on malformed input. */
    private fun findVarintField(
        bytes: ByteArray,
        wanted: Int,
    ): Long? {
        var pos = 0

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                require(pos < bytes.size && shift < 64) { "truncated varint" }
                val b = bytes[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }

        while (pos < bytes.size) {
            val tag = readVarint()
            val field = (tag ushr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> {
                    val value = readVarint()
                    if (field == wanted) return value
                }
                1 -> pos += 8
                2 -> {
                    val length = readVarint()
                    require(length in 0..(bytes.size - pos).toLong()) { "bad length" }
                    pos += length.toInt()
                }
                5 -> pos += 4
                else -> error("unsupported wire type")
            }
            require(pos <= bytes.size) { "truncated field" }
        }
        return null
    }
}
