package com.bananalytics.services

import java.net.URI
import java.net.URLDecoder

/**
 * An HTTP or HTTPS CONNECT proxy for requests the backend makes to the outside
 * world, for hosts whose network cannot reach every client's metadata (some
 * block claude.ai). TLS to the target still runs end to end through the tunnel.
 */
data class OutboundProxy(
    val host: String,
    val port: Int,
    val username: String?,
    val password: String?,
    val tls: Boolean = false
) {
    init {
        require(host.isNotBlank() && !hasLineBreak(host)) { "OUTBOUND_PROXY_URL host is invalid" }
        require(port in 1..65535) { "OUTBOUND_PROXY_URL port must be between 1 and 65535" }
        require(username == null || !hasLineBreak(username)) { "OUTBOUND_PROXY_URL username contains invalid characters" }
        require(password == null || !hasLineBreak(password)) { "OUTBOUND_PROXY_URL password contains invalid characters" }
    }

    companion object {
        /** Reads `http[s]://[user:password@]host:port`; anything else is a configuration error. */
        fun parse(value: String): OutboundProxy {
            val uri = try {
                URI(value.trim())
            } catch (e: java.net.URISyntaxException) {
                throw IllegalArgumentException("OUTBOUND_PROXY_URL is not a URL")
            }
            val scheme = uri.scheme?.lowercase()
            val cleanTarget = (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") &&
                uri.rawQuery == null && uri.rawFragment == null
            require((scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty() && uri.port in 1..65535 && cleanTarget) {
                "OUTBOUND_PROXY_URL must look like http(s)://user:password@host:port"
            }
            val credentials = uri.rawUserInfo
                ?.takeIf { it.isNotEmpty() }
                ?.split(':', limit = 2)
                ?.map(::percentDecode)
            return OutboundProxy(
                host = uri.host,
                port = uri.port,
                username = credentials?.getOrNull(0),
                password = credentials?.getOrNull(1),
                tls = scheme == "https"
            )
        }

        // URLDecoder follows form-encoding where '+' means space; preserve literal '+' per RFC 3986.
        private fun percentDecode(encoded: String): String = try {
            URLDecoder.decode(encoded.replace("+", "%2B"), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("OUTBOUND_PROXY_URL contains invalid percent-encoding")
        }

        private fun hasLineBreak(value: String): Boolean = value.any { it == '\r' || it == '\n' }
    }

    /** The address alone: credentials never belong in a log line. */
    override fun toString() = "${if (tls) "https" else "http"}://$host:$port"
}
