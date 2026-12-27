package com.bananalytics.services

import com.bananalytics.config.OAuthException
import com.bananalytics.models.ClientMetadataDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.slf4j.LoggerFactory

/** Where the metadata of a client identified by a URL comes from. */
fun interface ClientMetadataSource {
    /** The document published at [clientId]; fails with an OAuth error when there is none usable. */
    suspend fun fetch(clientId: URI): ClientMetadataDocument
}

/**
 * Fetches OAuth Client ID Metadata Documents. The URL comes from an untrusted
 * request, so the fetch must not become a way into our own network: public
 * HTTPS on port 443 only, no redirects, a short timeout and a small body.
 *
 * Direct requests pin the socket to the already-validated [InetAddress] so a
 * second DNS lookup (DNS rebinding / TOCTOU) cannot redirect the connection to
 * an internal address. With a [proxy], the request leaves through it (the proxy
 * itself should also enforce egress filtering); the target is still checked
 * here first.
 */
class HttpClientMetadataSource(
    private val proxy: OutboundProxy? = null,
    private val resolveHost: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val sslSocketFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
) : ClientMetadataSource {
    private val logger = LoggerFactory.getLogger(HttpClientMetadataSource::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    private val cache = ConcurrentHashMap<URI, Pair<Long, ClientMetadataDocument>>()

    override suspend fun fetch(clientId: URI): ClientMetadataDocument {
        val now = System.currentTimeMillis()
        cache[clientId]?.let { (fetchedAt, document) -> if (now - fetchedAt < CACHE_TTL_MS) return document }

        val document = withContext(Dispatchers.IO) { download(clientId) }
        if (cache.size >= MAX_CACHED) cache.clear()
        cache[clientId] = now to document
        return document
    }

    private fun download(clientId: URI): ClientMetadataDocument {
        if (clientId.scheme != "https") throw invalid("client_id must use https")
        val port = if (clientId.port == -1) HTTPS_PORT else clientId.port
        if (port != HTTPS_PORT) throw invalid("client_id must use the standard HTTPS port")
        val host = clientId.host?.takeIf { it.isNotBlank() } ?: throw invalid("client_id has no host")
        val target = requestTarget(clientId, host)

        val addresses = try {
            resolveHost(host)
        } catch (e: UnknownHostException) {
            throw invalid("client_id host does not resolve")
        }
        if (addresses.isEmpty()) throw invalid("client_id host does not resolve")
        if (addresses.any(::isInternal)) throw invalid("client_id must point to a public host")

        val body = if (proxy != null) {
            fetchViaProxy(proxy, host, port, target)
        } else {
            fetchDirectPinned(clientId, host, port, addresses)
        }

        return try {
            json.decodeFromString<ClientMetadataDocument>(body)
        } catch (e: SerializationException) {
            throw invalid("client metadata is not a valid document")
        } catch (e: IllegalArgumentException) {
            throw invalid("client metadata is not a valid document")
        }
    }

    private fun fetchViaProxy(proxy: OutboundProxy, host: String, port: Int, target: String): String {
        val deadlineNanos = System.nanoTime() + TIMEOUT.toNanos()
        return try {
            val tunnel = openProxyTunnel(proxy, host, port, deadlineNanos)
            executeHttpsGet(tunnel, host, port, target, deadlineNanos)
        } catch (e: OAuthException) {
            throw e
        } catch (e: IOException) {
            logger.warn(
                "OAuth metadata fetch for {} via proxy {} failed: {}",
                host,
                proxy,
                e.message ?: e::class.simpleName
            )
            throw invalid("client metadata could not be fetched")
        }
    }

    private fun openProxyTunnel(
        proxy: OutboundProxy,
        targetHost: String,
        targetPort: Int,
        deadlineNanos: Long
    ): Socket {
        val rawSocket = Socket()
        var proxySocket: Socket = rawSocket
        try {
            rawSocket.connect(InetSocketAddress(proxy.host, proxy.port), remainingTimeoutMs(deadlineNanos))
            if (proxy.tls) {
                proxySocket = wrapTls(rawSocket, proxy.host, proxy.port, deadlineNanos)
            }

            val authority = "$targetHost:$targetPort"
            val connectRequest = buildString {
                append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
                append("Host: ").append(authority).append("\r\n")
                if (proxy.username != null) {
                    val credentials = "${proxy.username}:${proxy.password.orEmpty()}"
                    val encoded = Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.UTF_8))
                    append("Proxy-Authorization: Basic ").append(encoded).append("\r\n")
                }
                append("\r\n")
            }.toByteArray(Charsets.US_ASCII)

            proxySocket.soTimeout = remainingTimeoutMs(deadlineNanos)
            proxySocket.outputStream.write(connectRequest)
            proxySocket.outputStream.flush()

            // Read directly from the unbuffered stream so we never consume bytes
            // belonging to the target server's TLS handshake after the blank line.
            val input = proxySocket.inputStream
            val statusLine = readHeaderLine(input, ::proxyHeaderTooLong)
                ?: throw IOException("Proxy closed connection before CONNECT status")
            val parts = statusLine.split(' ', limit = 3)
            val statusCode = parts.takeIf { it.firstOrNull()?.startsWith("HTTP/1.") == true }
                ?.getOrNull(1)?.toIntOrNull()
                ?: throw IOException("Proxy returned malformed CONNECT status")
            if (statusCode !in 200..299) {
                throw IOException("Proxy CONNECT rejected with HTTP $statusCode")
            }

            var headerCount = 0
            while (true) {
                val line = readHeaderLine(input, ::proxyHeaderTooLong)
                    ?: throw IOException("Proxy closed connection during CONNECT headers")
                if (line.isEmpty()) break
                if (++headerCount > MAX_HEADERS) {
                    throw IOException("Proxy sent too many CONNECT response headers")
                }
            }

            return proxySocket
        } catch (e: Throwable) {
            runCatching { proxySocket.close() }
            if (proxySocket !== rawSocket) {
                runCatching { rawSocket.close() }
            }
            throw e
        }
    }

    internal fun fetchDirectPinned(clientId: URI, host: String, port: Int, addresses: List<InetAddress>): String {
        val target = requestTarget(clientId, host)
        val deadlineNanos = System.nanoTime() + TIMEOUT.toNanos()

        for (address in addresses) {
            if (deadlineNanos - System.nanoTime() <= 0) break
            try {
                val rawSocket = Socket()
                try {
                    rawSocket.connect(InetSocketAddress(address, port), remainingTimeoutMs(deadlineNanos))
                } catch (e: Throwable) {
                    runCatching { rawSocket.close() }
                    throw e
                }
                return executeHttpsGet(rawSocket, host, port, target, deadlineNanos)
            } catch (_: IOException) {
                // Try the next resolved address within the shared deadline.
            }
        }

        throw invalid("client metadata could not be fetched")
    }

    private fun executeHttpsGet(
        transportSocket: Socket,
        host: String,
        port: Int,
        target: String,
        deadlineNanos: Long
    ): String {
        wrapTls(transportSocket, host, port, deadlineNanos).use { socket ->
            val requestBytes = buildString {
                append("GET ").append(target).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("Accept: application/json\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
            socket.soTimeout = remainingTimeoutMs(deadlineNanos)
            socket.outputStream.write(requestBytes)
            socket.outputStream.flush()

            val input = BufferedInputStream(socket.inputStream, 4096)
            return readHttpResponse(input)
        }
    }

    private fun wrapTls(socket: Socket, host: String, port: Int, deadlineNanos: Long): SSLSocket {
        val sslSocket = try {
            socket.soTimeout = remainingTimeoutMs(deadlineNanos)
            sslSocketFactory.createSocket(socket, host, port, true) as SSLSocket
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
        try {
            sslSocket.soTimeout = remainingTimeoutMs(deadlineNanos)
            sslSocket.sslParameters = sslSocket.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                applicationProtocols = arrayOf("http/1.1")
                if (!isIpLiteral(host)) {
                    serverNames = listOf(SNIHostName(host))
                }
            }
            sslSocket.startHandshake()
            return sslSocket
        } catch (e: Throwable) {
            runCatching { sslSocket.close() }
            throw e
        }
    }

    internal fun readHttpResponse(input: InputStream): String {
        val statusLine = readHeaderLine(input) ?: throw invalid("client metadata returned an empty response")
        val parts = statusLine.split(' ', limit = 3)
        val statusCode = parts.getOrNull(1)?.toIntOrNull()
            ?: throw invalid("client metadata returned an invalid HTTP status")
        if (statusCode != 200) throw invalid("client metadata answered $statusCode")

        var chunked = false
        var contentLength: Long? = null
        var headerCount = 0
        while (true) {
            val line = readHeaderLine(input) ?: throw invalid("client metadata ended during headers")
            if (line.isEmpty()) break
            if (++headerCount > MAX_HEADERS) throw invalid("client metadata sent too many headers")
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.equals("Transfer-Encoding", ignoreCase = true) && value.contains("chunked", ignoreCase = true)) {
                chunked = true
            } else if (name.equals("Content-Length", ignoreCase = true)) {
                contentLength = value.toLongOrNull() ?: throw invalid("client metadata sent invalid Content-Length")
            }
        }

        val bytes = if (chunked) {
            readChunkedBody(input)
        } else {
            if (contentLength != null) {
                if (contentLength < 0) throw invalid("client metadata sent invalid Content-Length")
                if (contentLength > MAX_BYTES) throw invalid("client metadata is larger than $MAX_BYTES bytes")
            }
            val limit = contentLength?.toInt() ?: (MAX_BYTES + 1)
            val data = input.readNBytes(limit)
            if (data.size > MAX_BYTES) throw invalid("client metadata is larger than $MAX_BYTES bytes")
            data
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readHeaderLine(input) ?: throw invalid("client metadata chunked body ended early")
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw invalid("client metadata sent malformed chunk size")
            if (chunkSize < 0) throw invalid("client metadata sent malformed chunk size")
            if (chunkSize == 0) break
            if (chunkSize > MAX_BYTES - out.size()) {
                throw invalid("client metadata is larger than $MAX_BYTES bytes")
            }
            val chunk = input.readNBytes(chunkSize)
            if (chunk.size != chunkSize) throw invalid("client metadata chunked body ended early")
            out.write(chunk)
            // Consume trailing CRLF after each chunk.
            val crlf = readHeaderLine(input)
            if (crlf == null || crlf.isNotEmpty()) throw invalid("client metadata sent malformed chunk delimiter")
        }
        return out.toByteArray()
    }

    private fun readHeaderLine(
        input: InputStream,
        onTooLong: () -> Nothing = { throw invalid("client metadata header line too long") }
    ): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1)
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= MAX_HEADER_LINE_BYTES) onTooLong()
                out.write(b)
            }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun proxyHeaderTooLong(): Nothing = throw IOException("Proxy CONNECT header line too long")

    private fun requestTarget(clientId: URI, host: String): String {
        val path = clientId.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val target = clientId.rawQuery?.let { "$path?$it" } ?: path
        if (hasLineBreak(host) || hasLineBreak(target)) {
            throw invalid("client_id contains invalid characters")
        }
        return target
    }

    private fun remainingTimeoutMs(deadlineNanos: Long): Int {
        val remainingNanos = deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0) throw SocketTimeoutException("Request timed out")
        return TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun invalid(description: String) = OAuthException("invalid_client", description)

    private fun hasLineBreak(value: String): Boolean = value.any { it == '\r' || it == '\n' }

    private fun isIpLiteral(host: String): Boolean =
        host.startsWith('[') || host.contains(':') || host.all { it in '0'..'9' || it == '.' }

    companion object {
        private val TIMEOUT: Duration = Duration.ofSeconds(5)
        private const val HTTPS_PORT = 443
        private const val MAX_BYTES = 5 * 1024
        private const val MAX_HEADERS = 100
        private const val MAX_HEADER_LINE_BYTES = 4096
        private const val CACHE_TTL_MS = 10 * 60 * 1000L
        private const val MAX_CACHED = 1000

        /** Loopback, private, link-local, CGNAT, reserved, NAT64, ULA, and embedded-private addresses. */
        fun isInternal(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) return true
            val bytes = address.address
            return when (address) {
                is Inet4Address -> isInternalIpv4(
                    bytes[0].toInt() and 0xFF,
                    bytes[1].toInt() and 0xFF,
                    bytes[2].toInt() and 0xFF,
                    bytes[3].toInt() and 0xFF
                )
                is Inet6Address -> isInternalIpv6(bytes)
                else -> true
            }
        }

        private fun isInternalIpv4(b0: Int, b1: Int, b2: Int, @Suppress("UNUSED_PARAMETER") b3: Int): Boolean =
            b0 == 0 || // 0.0.0.0/8 ("this network")
                b0 == 10 || // 10.0.0.0/8
                (b0 == 100 && (b1 and 0xC0) == 64) || // 100.64.0.0/10 (CGNAT)
                b0 == 127 || // 127.0.0.0/8
                (b0 == 169 && b1 == 254) || // 169.254.0.0/16 (link-local / cloud metadata)
                (b0 == 172 && (b1 and 0xF0) == 16) || // 172.16.0.0/12
                (b0 == 192 && b1 == 0 && b2 == 0) || // 192.0.0.0/24 (IETF protocol assignments)
                (b0 == 192 && b1 == 168) || // 192.168.0.0/16
                (b0 == 198 && (b1 and 0xFE) == 18) || // 198.18.0.0/15 (benchmarking)
                (b0 and 0xF0) == 224 || // 224.0.0.0/4 (multicast)
                (b0 and 0xF0) == 240 // 240.0.0.0/4 (reserved + broadcast)

        private fun isInternalIpv6(bytes: ByteArray): Boolean {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF

            // fc00::/7 (Unique Local Address)
            if ((b0 and 0xFE) == 0xFC) return true
            // 100::/64 (Discard-Only)
            if (b0 == 0x01 && b1 == 0x00 && (2..7).all { bytes[it] == 0.toByte() }) return true
            // 64:ff9b::/96 and 64:ff9b:1::/48 (NAT64)
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) return true
            // ::ffff:0:0/96 (IPv4-mapped IPv6, defensive in case JVM returns Inet6Address)
            if ((0..9).all { bytes[it] == 0.toByte() } &&
                (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF
            ) {
                return isInternalIpv4(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF,
                    bytes[14].toInt() and 0xFF,
                    bytes[15].toInt() and 0xFF
                )
            }
            // 2002::/16 (6to4 embeds an IPv4 address in bytes 2..5)
            if (b0 == 0x20 && b1 == 0x02) {
                return isInternalIpv4(
                    bytes[2].toInt() and 0xFF,
                    bytes[3].toInt() and 0xFF,
                    bytes[4].toInt() and 0xFF,
                    bytes[5].toInt() and 0xFF
                )
            }
            return false
        }
    }
}
