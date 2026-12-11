package com.metrolist.music.saraswati.session

import java.io.ByteArrayOutputStream
import java.util.Base64

/** Builds visitorData strings shaped like YouTube's: base64url protobuf, padding percent-encoded. */
internal object VisitorDataFixtures {
    const val DAY_SECONDS = 86_400L

    fun encode(
        visitorId: String = "AbcdeFghIjK",
        issuedAtSeconds: Long?,
        percentEncodePadding: Boolean = true,
    ): String {
        val out = ByteArrayOutputStream()
        out.write(0x0a)
        varint(out, visitorId.length.toLong())
        out.write(visitorId.toByteArray())
        if (issuedAtSeconds != null) {
            out.write(0x28)
            varint(out, issuedAtSeconds)
        }
        // field 6: nested message holding the country, as real ids do
        val nested = byteArrayOf(0x0a, 0x02, 'I'.code.toByte(), 'N'.code.toByte(), 0x12, 0x04, 0x1a, 0x00, 0x20, 0x3d)
        out.write(0x32)
        varint(out, nested.size.toLong())
        out.write(nested)
        val b64 = Base64.getUrlEncoder().encodeToString(out.toByteArray())
        return if (percentEncodePadding) b64.replace("=", "%3D") else b64
    }

    private fun varint(
        out: ByteArrayOutputStream,
        value: Long,
    ) {
        var v = value
        while (v and 0x7f.inv().toLong() != 0L) {
            out.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }
}
