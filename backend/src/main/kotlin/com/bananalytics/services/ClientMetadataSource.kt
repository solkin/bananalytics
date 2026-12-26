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
import java.net.Authenticator
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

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
    private val proxyClient: HttpClient? = proxy?.let {
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(TIMEOUT)
            .apply { useProxy(it) }
            .build()
    }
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

        val addresses = try {
            resolveHost(host)
        } catch (e: UnknownHostException) {
            throw invalid("client_id host does not resolve")
        }
        if (addresses.isEmpty()) throw invalid("client_id host does not resolve")
        if (addresses.any(::isInternal)) throw invalid("client_id must point to a public host")

        val body = if (proxyClient != null) {
            fetchViaProxy(proxyClient, clientId)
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

    private fun fetchViaProxy(client: HttpClient, clientId: URI): String {
        val request = HttpRequest.newBuilder(clientId)
            .timeout(TIMEOUT)
            .header("Accept", "application/json")
            .GET()
            .build()
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: IOException) {
            throw invalid("client metadata could not be fetched")
        }
        return response.body().use { stream ->
            if (response.statusCode() != 200) throw invalid("client metadata answered ${response.statusCode()}")
            val bytes = stream.readNBytes(MAX_BYTES + 1)
            if (bytes.size > MAX_BYTES) throw invalid("client metadata is larger than $MAX_BYTES bytes")
            bytes.toString(Charsets.UTF_8)
        }
    }

    internal fun fetchDirectPinned(clientId: URI, host: String, port: Int, addresses: List<InetAddress>): String {
        val path = clientId.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val target = clientId.rawQuery?.let { "$path?$it" } ?: path
        if (hasLineBreak(host) || hasLineBreak(target)) {
            throw invalid("client_id contains invalid characters")
        }

        val deadlineMs = System.currentTimeMillis() + TIMEOUT.toMillis()

        for (address in addresses) {
            val remainingMs = (deadlineMs - System.currentTimeMillis()).toInt()
            if (remainingMs <= 0) break
            try {
                return executePinnedHttpsGet(address, host, port, target, deadlineMs)
            } catch (_: IOException) {
                // Try the next resolved address within the shared deadline.
            }
        }

        throw invalid("client metadata could not be fetched")
    }

    private fun executePinnedHttpsGet(
        address: InetAddress,
        host: String,
        port: Int,
        target: String,
        deadlineMs: Long
    ): String {
        val rawSocket = Socket()
        val sslSocket = try {
            val connectTimeout = (deadlineMs - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            rawSocket.connect(InetSocketAddress(address, port), connectTimeout)
            rawSocket.soTimeout = (deadlineMs - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            sslSocketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
        } catch (e: Throwable) {
            runCatching { rawSocket.close() }
            throw e
        }
        sslSocket.use { socket ->
            socket.soTimeout = (deadlineMs - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            socket.sslParameters = socket.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                if (!isIpLiteral(host)) {
                    serverNames = listOf(SNIHostName(host))
                }
            }
            socket.startHandshake()

            val requestBytes = buildString {
                append("GET ").append(target).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("Accept: application/json\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
            socket.outputStream.write(requestBytes)
            socket.outputStream.flush()

            val input = BufferedInputStream(socket.inputStream, 4096)
            return readHttpResponse(input)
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

    private fun readHeaderLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1)
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= MAX_HEADER_LINE_BYTES) throw invalid("client metadata header line too long")
                out.write(b)
            }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun HttpClient.Builder.useProxy(proxy: OutboundProxy) {
        proxy(ProxySelector.of(InetSocketAddress.createUnresolved(proxy.host, proxy.port)))
        if (proxy.username == null) return
        // Basic credentials for an HTTPS tunnel also need ALLOW_PROXY_TUNNEL_BASIC_AUTH (Application.kt).
        val credentials = PasswordAuthentication(proxy.username, proxy.password.orEmpty().toCharArray())
        authenticator(object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? =
                credentials.takeIf { requestorType == RequestorType.PROXY }
        })
    }

    private fun invalid(description: String) = OAuthException("invalid_client", description)

    private fun hasLineBreak(value: String): Boolean = value.any { it == '\r' || it == '\n' }

    private fun isIpLiteral(host: String): Boolean =
        host.startsWith('[') || host.all { it in '0'..'9' || it == '.' }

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
