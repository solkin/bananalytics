package com.bananalytics.services

import com.bananalytics.config.OAuthException
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.*

class ClientMetadataSourceTest {
    @Test fun `proxy URLs carry an address and optional credentials`() {
        assertEquals(OutboundProxy("93.92.0.1", 8888, "user", "p@ss:word"), OutboundProxy.parse("http://user:p%40ss:word@93.92.0.1:8888"))
        assertEquals(OutboundProxy("proxy.example", 3128, null, null), OutboundProxy.parse(" http://proxy.example:3128 "))
        for (value in listOf("socks5://h:1080", "http://host", "proxy:8888", "http://:8888", "http://a b:1")) {
            assertFailsWith<IllegalArgumentException>(value) { OutboundProxy.parse(value) }
        }
        assertFalse(OutboundProxy.parse("http://user:secret@h:1").toString().contains("secret"))
    }

    /**
     * A proxy that demands Basic credentials, records the tunnel the client
     * asks for, then refuses it: enough to see the request leave through it.
     */
    @Test fun `metadata is fetched through the proxy with its credentials`() {
        val server = ServerSocket(0)
        val tunnels = CopyOnWriteArrayList<Pair<String, String?>>()
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use {
                    val reader = it.getInputStream().bufferedReader()
                    val request = reader.readLine() ?: return@use
                    val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    val auth = headers.firstOrNull { h -> h.startsWith("Proxy-Authorization:", ignoreCase = true) }
                        ?.substringAfter("Basic ")?.trim()?.let { b -> String(Base64.getDecoder().decode(b)) }
                    tunnels += request to auth
                    val answer = if (auth == null) {
                        "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\nContent-Length: 0\r\n\r\n"
                    } else {
                        "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n"
                    }
                    it.getOutputStream().write(answer.toByteArray())
                    it.getOutputStream().flush()
                }
            }
        }
        try {
            val source = HttpClientMetadataSource(OutboundProxy("127.0.0.1", server.localPort, "agent", "s3cret"))
            assertFailsWith<OAuthException> { runBlocking { source.fetch(URI("https://example.com/client.json")) } }
            assertTrue(tunnels.all { it.first.startsWith("CONNECT example.com:443 ") }, tunnels.toString())
            assertEquals("agent:s3cret", tunnels.last().second, tunnels.toString())
        } finally {
            server.close()
        }
    }

    @Test fun `direct fetch rejects non-standard ports, internal DNS results, and resolves DNS only once`() {
        val lookups = AtomicInteger(0)
        val source = HttpClientMetadataSource(
            resolveHost = {
                lookups.incrementAndGet()
                // Simulate DNS rebinding: first call returns an internal address alongside a public one.
                if (lookups.get() == 1) listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("127.0.0.1"))
                else listOf(InetAddress.getByName("127.0.0.1"))
            }
        )
        // Non-443 port rejected before any DNS lookup.
        assertFailsWith<OAuthException> { runBlocking { source.fetch(URI("https://agent.example:8443/client.json")) } }
        assertEquals(0, lookups.get())

        // Mixed public + internal DNS answer is rejected without connecting.
        assertFailsWith<OAuthException> { runBlocking { source.fetch(URI("https://agent.example/client.json")) } }
        assertEquals(1, lookups.get())

        // Non-HTTPS scheme rejected before DNS.
        assertFailsWith<OAuthException> { runBlocking { source.fetch(URI("http://agent.example/client.json")) } }
        assertEquals(1, lookups.get())
    }

    @Test fun `pinned direct fetch connects only to the validated IP without re-resolving DNS`() {
        // Use a non-routable documentation IP (RFC 5737) on a short-timeout or closed local socket via custom SSLSocketFactory:
        // verify resolveHost is invoked strictly once even when the connection attempt runs.
        val lookups = AtomicInteger(0)
        val connectedTo = CopyOnWriteArrayList<InetAddress>()
        val recordingSocketFactory = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites() = emptyArray<String>()
            override fun getSupportedCipherSuites() = emptyArray<String>()
            override fun createSocket(s: java.net.Socket, host: String, port: Int, autoClose: Boolean): java.net.Socket {
                connectedTo += s.inetAddress
                s.close()
                throw java.io.IOException("intercepted after TCP connect")
            }
            override fun createSocket(host: String, port: Int) = error("unused")
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) = error("unused")
            override fun createSocket(host: InetAddress, port: Int) = error("unused")
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int) = error("unused")
        }

        // Start a local TCP listener, then call fetchDirectPinned directly against it to verify
        // that no DNS lookup occurs during fetchDirectPinned and the exact IP is used.
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { listener ->
            thread(isDaemon = true) { runCatching { listener.accept().close() } }
            val source = HttpClientMetadataSource(
                resolveHost = { lookups.incrementAndGet(); listOf(InetAddress.getByName("127.0.0.1")) },
                sslSocketFactory = recordingSocketFactory
            )
            assertFailsWith<OAuthException> {
                source.fetchDirectPinned(
                    URI("https://nonexistent.invalid/client.json"),
                    "nonexistent.invalid",
                    listener.localPort,
                    listOf(InetAddress.getByName("127.0.0.1"))
                )
            }
            assertEquals(0, lookups.get(), "fetchDirectPinned must never re-resolve DNS")
            assertEquals(listOf(InetAddress.getByName("127.0.0.1")), connectedTo)
        }
    }

    @Test fun `pinned HTTP reader parses plain and chunked 200 responses and rejects redirects or oversized bodies`() {
        val source = HttpClientMetadataSource()

        val plain = "HTTP/1.1 200 OK\r\nContent-Length: 13\r\n\r\n{\"ok\":\"true\"}"
        assertEquals("{\"ok\":\"true\"}", source.readHttpResponse(plain.byteInputStream()))

        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
        assertEquals("hello world", source.readHttpResponse(chunked.byteInputStream()))

        val redirect = "HTTP/1.1 302 Found\r\nLocation: https://127.0.0.1/\r\nContent-Length: 0\r\n\r\n"
        assertFailsWith<OAuthException> { source.readHttpResponse(redirect.byteInputStream()) }

        val oversized = "HTTP/1.1 200 OK\r\nContent-Length: 6000\r\n\r\n" + "a".repeat(6000)
        assertFailsWith<OAuthException> { source.readHttpResponse(oversized.byteInputStream()) }

        val oversizedChunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1770\r\n" + "a".repeat(6000) + "\r\n0\r\n\r\n"
        assertFailsWith<OAuthException> { source.readHttpResponse(oversizedChunked.byteInputStream()) }

        val negativeLength = "HTTP/1.1 200 OK\r\nContent-Length: -5\r\n\r\n"
        assertFailsWith<OAuthException> { source.readHttpResponse(negativeLength.byteInputStream()) }

        val overflowChunk = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\n"
        assertFailsWith<OAuthException> { source.readHttpResponse(overflowChunk.byteInputStream()) }
    }
}
