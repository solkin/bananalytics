package com.bananalytics.config

import io.ktor.server.application.*
import io.ktor.server.request.*
import java.net.InetAddress

/** Resolved client IP: full address for logging, subnet-scoped key for rate limiting. */
data class ClientAddress(
    val ip: String,
    val rateLimitKey: String
)

private val CONTROL_CHARS = Regex("\\p{Cntrl}")

/** Strips control characters and caps length so user-controlled values stay on one log line. */
fun sanitizeForLog(value: String, maxLength: Int = 128): String =
    value.take(maxLength).replace(CONTROL_CHARS, "?")

/**
 * Matches numeric IPv4/IPv6 addresses against a CIDR range without performing DNS lookups.
 */
class IpCidr(private val network: ByteArray, private val prefixLength: Int) {
    fun contains(address: ByteArray): Boolean {
        if (address.size != network.size) return false
        val fullBytes = prefixLength / 8
        for (i in 0 until fullBytes) {
            if (address[i] != network[i]) return false
        }
        val remainingBits = prefixLength % 8
        if (remainingBits == 0) return true
        val mask = (0xFF shl (8 - remainingBits)) and 0xFF
        return (address[fullBytes].toInt() and mask) == (network[fullBytes].toInt() and mask)
    }

    companion object {
        fun parse(spec: String): IpCidr? {
            val trimmed = spec.trim()
            if (trimmed.isEmpty()) return null
            val slash = trimmed.indexOf('/')
            val ipPart = if (slash >= 0) trimmed.substring(0, slash) else trimmed
            val bytes = parseNumericIp(ipPart) ?: return null
            val maxBits = bytes.size * 8
            val prefix = if (slash >= 0) {
                trimmed.substring(slash + 1).toIntOrNull() ?: return null
            } else {
                maxBits
            }
            if (prefix !in 0..maxBits) return null
            return IpCidr(bytes, prefix)
        }
    }
}

/**
 * Resolves the real client IP behind reverse proxies (e.g. NPM -> bananalytics-nginx -> backend).
 * Forwarded headers are consulted only when the direct TCP peer belongs to [trustedProxies],
 * and X-Forwarded-For is scanned right-to-left so spoofed leftmost entries are ignored.
 */
class ClientIpResolver(private val trustedProxies: List<IpCidr>) {

    fun resolve(call: ApplicationCall): ClientAddress = resolve(
        peerAddress = call.request.local.remoteAddress,
        xForwardedFor = call.request.headers.getAll("X-Forwarded-For")?.joinToString(","),
        xRealIp = call.request.header("X-Real-IP")
    )

    fun resolve(peerAddress: String?, xForwardedFor: String?, xRealIp: String?): ClientAddress {
        val peerBytes = peerAddress?.let(::parseNumericIp) ?: return ClientAddress("unknown", "unknown")
        if (!isTrusted(peerBytes)) {
            return clientAddressOf(peerBytes)
        }

        if (!xForwardedFor.isNullOrBlank()) {
            val parts = xForwardedFor.split(',')
            for (i in parts.indices.reversed()) {
                val hop = parseNumericIp(parts[i]) ?: break
                if (!isTrusted(hop)) {
                    return clientAddressOf(hop)
                }
            }
        }

        val realIpBytes = xRealIp?.let(::parseNumericIp)
        if (realIpBytes != null) {
            return clientAddressOf(realIpBytes)
        }

        return clientAddressOf(peerBytes)
    }

    fun isTrustedPeer(call: ApplicationCall): Boolean {
        val peerBytes = call.request.local.remoteAddress.let(::parseNumericIp) ?: return false
        return isTrusted(peerBytes)
    }

    private fun isTrusted(address: ByteArray): Boolean =
        trustedProxies.any { it.contains(address) }

    companion object {
        /** Loopback and RFC1918 / IPv6 ULA ranges used by Docker bridge networks. */
        val DEFAULT_TRUSTED_CIDRS: List<IpCidr> = listOf(
            "127.0.0.0/8",
            "10.0.0.0/8",
            "172.16.0.0/12",
            "192.168.0.0/16",
            "::1/128",
            "fc00::/7"
        ).map { IpCidr.parse(it)!! }

        fun fromEnv(envValue: String? = System.getenv("TRUSTED_PROXIES")): ClientIpResolver {
            val raw = envValue?.trim()
            if (raw.isNullOrEmpty()) return ClientIpResolver(DEFAULT_TRUSTED_CIDRS)
            if (raw.equals("none", ignoreCase = true)) return ClientIpResolver(emptyList())
            val parsed = raw.split(',').mapNotNull { IpCidr.parse(it) }
            return ClientIpResolver(parsed)
        }
    }
}

private fun clientAddressOf(bytes: ByteArray): ClientAddress {
    val ip = InetAddress.getByAddress(bytes).hostAddress
    val key = if (bytes.size == 16) {
        // Mask IPv6 clients to /64 so rotating host bits within one allocation cannot bypass IP limits.
        val masked = bytes.copyOf()
        for (i in 8 until 16) masked[i] = 0
        "${InetAddress.getByAddress(masked).hostAddress}/64"
    } else {
        ip
    }
    return ClientAddress(ip = ip, rateLimitKey = key)
}

/**
 * Parses a numeric IPv4 or IPv6 literal without DNS resolution.
 * IPv4-mapped IPv6 addresses (::ffff:a.b.c.d) are normalized to 4-byte IPv4.
 */
internal fun parseNumericIp(raw: String): ByteArray? {
    var s = raw.trim()
    if (s.isEmpty() || s.length > 64) return null
    if (s.startsWith('[') && s.endsWith(']')) {
        s = s.substring(1, s.length - 1)
    }
    val zone = s.indexOf('%')
    if (zone >= 0) s = s.substring(0, zone)
    if (s.equals("localhost", ignoreCase = true)) {
        return byteArrayOf(127, 0, 0, 1)
    }
    return if (':' in s) {
        parseIpv6(s)?.let(::unwrapMappedIpv4)
    } else {
        parseIpv4(s)
    }
}

private fun parseIpv4(s: String): ByteArray? {
    val parts = s.split('.')
    if (parts.size != 4) return null
    val out = ByteArray(4)
    for (i in 0 until 4) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
        val value = part.toInt()
        if (value !in 0..255) return null
        out[i] = value.toByte()
    }
    return out
}

private fun parseIpv6(s: String): ByteArray? {
    val doubleColon = s.indexOf("::")
    if (doubleColon >= 0 && s.indexOf("::", doubleColon + 2) >= 0) return null

    // Handle trailing embedded IPv4, e.g. ::ffff:172.18.0.2
    val lastColon = s.lastIndexOf(':')
    var ipv4Tail: ByteArray? = null
    val hexPart = if (lastColon >= 0 && '.' in s.substring(lastColon + 1)) {
        ipv4Tail = parseIpv4(s.substring(lastColon + 1)) ?: return null
        s.substring(0, lastColon)
    } else {
        s
    }

    val targetGroups = if (ipv4Tail != null) 6 else 8
    val groups: List<Int> = if (doubleColon >= 0) {
        val leftStr = hexPart.substring(0, doubleColon)
        val rightStart = doubleColon + 2
        val rightStr = if (rightStart <= hexPart.length) hexPart.substring(rightStart) else ""
        val left = if (leftStr.isEmpty()) emptyList() else parseHexGroups(leftStr) ?: return null
        val right = if (rightStr.isEmpty()) emptyList() else parseHexGroups(rightStr) ?: return null
        val missing = targetGroups - left.size - right.size
        if (missing < 1) return null
        left + List(missing) { 0 } + right
    } else {
        val all = parseHexGroups(hexPart) ?: return null
        if (all.size != targetGroups) return null
        all
    }

    val out = ByteArray(16)
    for (i in groups.indices) {
        out[i * 2] = (groups[i] ushr 8).toByte()
        out[i * 2 + 1] = (groups[i] and 0xFF).toByte()
    }
    if (ipv4Tail != null) {
        ipv4Tail.copyInto(out, destinationOffset = 12)
    }
    return out
}

private fun parseHexGroups(s: String): List<Int>? {
    val parts = s.split(':')
    val out = ArrayList<Int>(parts.size)
    for (part in parts) {
        if (part.isEmpty() || part.length > 4) return null
        val value = part.toIntOrNull(16) ?: return null
        if (value !in 0..0xFFFF) return null
        out.add(value)
    }
    return out
}

private fun unwrapMappedIpv4(bytes: ByteArray): ByteArray {
    if (bytes.size != 16) return bytes
    for (i in 0 until 10) if (bytes[i] != 0.toByte()) return bytes
    if (bytes[10] != 0xFF.toByte() || bytes[11] != 0xFF.toByte()) return bytes
    return bytes.copyOfRange(12, 16)
}
