/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

// SARASWATI: Task 7 — the family pairing link: `https://<hub host>/pair#<token>`.
//
// The token rides in the fragment, which a browser never sends to the server,
// so a tap that lands in a browser instead of the app does not put the token
// in the hub's logs. The parser is deliberately narrower than "some HTTPS
// URL": the hub's own host, its own port, the exact path `/pair`, no
// userinfo, no query, and a fragment that is exactly a hex token (optionally
// followed by a role suffix, below). It is the pairing counterpart of
// DeepLinkGuard and is applied before it, so a pairing link never reaches the
// YouTube route-building code.
//
// Simplify-setup task: the fragment may also carry the role the owner picked
// when making the link (`.a` adult, `.g` grandparent), so the one link the
// owner shares does double duty as the role picker too — the family member
// is never asked "who is this phone for?" in the common case, and the owner
// never has to switch a grandparent's phone afterward in Manage Family. This
// is client-side convenience only: the hub still only trusts whatever role
// the claim itself carries (claimPairing's own `role` argument), never the
// fragment, so a tampered or stale fragment cannot grant anything by itself.
package com.metrolist.music.saraswati.family

import com.metrolist.music.saraswati.security.DeepLinkGuard
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object PairingLink {
    private const val PATH = "pair"
    private val TOKEN = Regex("^[0-9a-f]{32,128}$")
    private val FRAGMENT = Regex("^([0-9a-f]{32,128})(?:\\.(a|g))?$")

    /** A pairing link's fragment, decoded: the token, and the role hint the owner embedded, if any. */
    data class Parsed(
        val token: String,
        val role: DeviceRole? = null,
    )

    fun isValidToken(token: String): Boolean = TOKEN.matches(token)

    /** The link to hand to a family member, or null when the hub is not configured or [token] is unusable. */
    fun build(
        hubBaseUrl: String,
        token: String,
        role: DeviceRole? = null,
    ): String? {
        val base = hubBaseUrl.trim().toHttpUrlOrNull() ?: return null
        if (!isValidToken(token)) return null
        return base
            .newBuilder()
            .encodedPath("/$PATH")
            .query(null)
            .encodedFragment(token + roleSuffix(role))
            .build()
            .toString()
    }

    private fun roleSuffix(role: DeviceRole?): String =
        when (role) {
            null -> ""
            DeviceRole.ADULT -> ".a"
            DeviceRole.GRANDPARENT -> ".g"
        }

    /** The token in a pairing link for [hubBaseUrl]'s hub, or null for anything that is not exactly one. */
    fun tokenFrom(
        link: String,
        hubBaseUrl: String,
    ): String? = parse(link, hubBaseUrl)?.token

    /** As [tokenFrom], but also decodes the role hint the owner embedded in the fragment, if any. */
    fun parse(
        link: String,
        hubBaseUrl: String,
    ): Parsed? {
        val hub = hubBaseUrl.trim().toHttpUrlOrNull() ?: return null
        val url: HttpUrl = link.trim().toHttpUrlOrNull() ?: return null
        if (!url.isHttps || !hub.isHttps) return null
        if (url.host != hub.host || url.port != hub.port) return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (url.encodedPath != "/$PATH" || url.encodedQuery != null) return null
        val fragment = url.encodedFragment ?: return null
        val match = FRAGMENT.matchEntire(fragment) ?: return null
        val role =
            when (match.groupValues[2]) {
                "a" -> DeviceRole.ADULT
                "g" -> DeviceRole.GRANDPARENT
                else -> null
            }
        return Parsed(match.groupValues[1], role)
    }

    /**
     * What the join screen accepts: a bare token, a pairing link, or text
     * (a shared message) whose first link is a pairing link.
     */
    fun tokenFromInput(
        input: String,
        hubBaseUrl: String,
    ): String? = parseInput(input, hubBaseUrl)?.token

    /** As [tokenFromInput], but also decodes the role hint, when the input is a link that carried one. */
    fun parseInput(
        input: String,
        hubBaseUrl: String,
    ): Parsed? {
        val trimmed = input.trim()
        if (isValidToken(trimmed)) return Parsed(trimmed)
        val link = DeepLinkGuard.firstUrlIn(trimmed) ?: return null
        return parse(link, hubBaseUrl)
    }
}
