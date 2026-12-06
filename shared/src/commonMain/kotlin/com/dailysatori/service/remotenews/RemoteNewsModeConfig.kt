package com.dailysatori.service.remotenews

import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.shared.db.Remote_news_source

/**
 * The address and credential of the transport that actually pulls. An RSS source must never send the
 * separately stored API token, and an API source must never send the RSS token.
 */
fun Remote_news_source.activeNewsConfig(): RemoteNewsConfigValues =
    if (transport == REMOTE_NEWS_TRANSPORT_API) {
        RemoteNewsConfigValues(api_base_url.ifBlank { base_url }, api_token)
    } else {
        RemoteNewsConfigValues(rss_url.ifBlank { base_url }, rss_token)
    }

/**
 * True only when both addresses use the same scheme, host and effective port. A stored credential is
 * reused solely inside its own origin; a different host/path or scheme never receives it.
 */
fun sameNewsCredentialOrigin(first: String, second: String): Boolean {
    fun parts(value: String): Triple<String, String, Int>? {
        val trimmed = value.trim()
        val scheme = trimmed.substringBefore("://", missingDelimiterValue = "").lowercase()
        if (scheme != "http" && scheme != "https") return null
        val authority = trimmed.removePrefix(scheme + "://").substringBefore('/').substringBefore('?')
        if (authority.isBlank()) return null
        val host = authority.substringBefore(':').lowercase()
        val port = authority.substringAfter(':', missingDelimiterValue = "").toIntOrNull()
            ?: if (scheme == "https") 443 else 80
        if (host.isBlank()) return null
        return Triple(scheme, host, port)
    }
    return parts(first) != null && parts(first) == parts(second)
}

/**
 * The token a save may use for [targetAddress]. A credential that was never stored may be typed
 * freely (first configuration of that mode). A stored credential is reused only inside its own
 * origin; editing the address to another host silently drops it instead of forwarding the secret.
 */
fun newsTokenForAddress(
    savedAddress: String,
    savedToken: String,
    typedToken: String,
    targetAddress: String,
): String {
    if (savedToken.isBlank() || savedAddress.isBlank()) return typedToken.trim()
    return if (sameNewsCredentialOrigin(savedAddress, targetAddress)) typedToken.trim() else ""
}

/** The active address, for display only; never contains the inactive mode's address. */
fun Remote_news_source.activeNewsAddress(): String =
    if (transport == REMOTE_NEWS_TRANSPORT_API) api_base_url.ifBlank { base_url } else rss_url.ifBlank { base_url }
