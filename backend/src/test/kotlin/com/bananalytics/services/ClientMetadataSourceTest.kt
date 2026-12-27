package com.bananalytics.services

import com.bananalytics.config.OAuthException
import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlin.test.*

class ClientMetadataSourceTest {
    @Test fun `proxy URLs carry scheme, address and optional credentials`() {
        assertEquals(
            OutboundProxy("93.92.0.1", 8888, "user", "p@ss:word", tls = false),
            OutboundProxy.parse("http://user:p%40ss:word@93.92.0.1:8888")
        )
        assertEquals(
            OutboundProxy("flower.citron.dev", 8444, "citron", "abc+def+123", tls = true),
            OutboundProxy.parse("https://citron:abc+def%2B123@flower.citron.dev:8444")
        )
        assertEquals(
            OutboundProxy("proxy.example", 3128, null, null, tls = false),
            OutboundProxy.parse(" http://proxy.example:3128 ")
        )
        assertEquals(
            OutboundProxy("proxy.example", 8444, null, null, tls = true),
            OutboundProxy.parse(" HTTPS://proxy.example:8444 ")
        )
        for (value in listOf(
            "socks5://h:1080",
            "http://host",
            "https://host",
            "proxy:8888",
            "http://:8888",
            "http://a b:1",
            "https://h:99999",
            "https://user:bad%0d%0apass@h:8444",
            "https://user:bad%ZZ@h:8444",
            "https://h:8444/unexpected-path",
            "https://h:8444?q=1"
        )) {
            assertFailsWith<IllegalArgumentException>(value) { OutboundProxy.parse(value) }
        }
        assertEquals(
            OutboundProxy("proxy.example", 8444, null, null, tls = true),
            OutboundProxy.parse("https://proxy.example:8444/")
        )
        val httpProxy = OutboundProxy.parse("http://user:secret@h:1")
        assertEquals("http://h:1", httpProxy.toString())
        assertFalse(httpProxy.toString().contains("secret"))
        val httpsProxy = OutboundProxy.parse("https://user:secret@h:8444")
        assertEquals("https://h:8444", httpsProxy.toString())
        assertFalse(httpsProxy.toString().contains("secret"))
    }

    /**
     * A proxy that demands Basic credentials, records the tunnel the client
     * asks for, then refuses it: enough to see preemptive auth and rejection handling.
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
            val source = HttpClientMetadataSource(
                proxy = OutboundProxy("127.0.0.1", server.localPort, "agent", "s3cret"),
                resolveHost = { listOf(InetAddress.getByName("93.184.216.34")) }
            )
            assertFailsWith<OAuthException> { runBlocking { source.fetch(URI("https://example.com/client.json")) } }
            assertEquals(1, tunnels.size, "preemptive Basic auth should require only a single CONNECT")
            assertTrue(tunnels.first().first.startsWith("CONNECT example.com:443 "), tunnels.toString())
            assertEquals("agent:s3cret", tunnels.first().second, tunnels.toString())
        } finally {
            server.close()
        }
    }

    @Test fun `metadata is fetched end-to-end through HTTP and HTTPS proxy tunnels`() {
        val sslContext = createTestSslContext("dns:localhost,dns:agent.example,ip:127.0.0.1")
        val metadataJson = """{"client_id":"https://agent.example/client.json","client_name":"Tunnel Agent","redirect_uris":["https://agent.example/cb"]}"""

        val targetServer = (sslContext.serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1")) as SSLServerSocket)
        val targetThread = thread(isDaemon = true) {
            while (!targetServer.isClosed) {
                val client = runCatching { targetServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: return@use
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val response = if (requestLine == "GET /client.json HTTP/1.1") {
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${metadataJson.toByteArray().size}\r\nConnection: close\r\n\r\n$metadataJson"
                        } else {
                            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        }
                        socket.getOutputStream().write(response.toByteArray())
                        socket.getOutputStream().flush()
                    }
                }
            }
        }

        try {
            for (useTls in listOf(false, true)) {
                val proxyServer: ServerSocket = if (useTls) {
                    sslContext.serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
                } else {
                    ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
                }
                val recordedAuth = CopyOnWriteArrayList<String?>()
                val recordedConnect = CopyOnWriteArrayList<String>()

                thread(isDaemon = true) {
                    while (!proxyServer.isClosed) {
                        val client = runCatching { proxyServer.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            client.use { proxyClient ->
                                val input = proxyClient.getInputStream()
                                val requestLine = readAsciiLine(input) ?: return@use
                                val headers = mutableListOf<String>()
                                while (true) {
                                    val line = readAsciiLine(input) ?: return@use
                                    if (line.isEmpty()) break
                                    headers += line
                                }
                                recordedConnect += requestLine
                                val auth = headers.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                                    ?.substringAfter("Basic ")?.trim()?.let { String(Base64.getDecoder().decode(it)) }
                                recordedAuth += auth

                                if (auth != "citron:s3+cret") {
                                    proxyClient.getOutputStream().write(
                                        "HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n\r\n".toByteArray()
                                    )
                                    proxyClient.getOutputStream().flush()
                                    return@use
                                }

                                Socket("127.0.0.1", targetServer.localPort).use { upstream ->
                                    proxyClient.getOutputStream().write(
                                        "HTTP/1.1 200 Connection Established\r\nProxy-Agent: test\r\n\r\n".toByteArray()
                                    )
                                    proxyClient.getOutputStream().flush()
                                    val up = thread(isDaemon = true) {
                                        runCatching { copyStream(input, upstream.getOutputStream()) }
                                        runCatching { upstream.shutdownOutput() }
                                    }
                                    runCatching { copyStream(upstream.getInputStream(), proxyClient.getOutputStream()) }
                                    runCatching { proxyClient.close() }
                                    up.join(2000)
                                }
                            }
                        }
                    }
                }

                try {
                    val proxy = OutboundProxy("localhost", proxyServer.localPort, "citron", "s3+cret", tls = useTls)
                    val source = HttpClientMetadataSource(
                        proxy = proxy,
                        resolveHost = { listOf(InetAddress.getByName("93.184.216.34")) },
                        sslSocketFactory = sslContext.socketFactory
                    )
                    val doc = runBlocking { source.fetch(URI("https://agent.example/client.json")) }
                    assertEquals("https://agent.example/client.json", doc.clientId)
                    assertEquals("Tunnel Agent", doc.clientName)
                    assertEquals(listOf("https://agent.example/cb"), doc.redirectUris)
                    assertEquals(listOf("CONNECT agent.example:443 HTTP/1.1"), recordedConnect.toList())
                    assertEquals(listOf<String?>("citron:s3+cret"), recordedAuth.toList())

                    // Wrong credentials must fail cleanly with OAuthException.
                    val badCredsSource = HttpClientMetadataSource(
                        proxy = OutboundProxy("localhost", proxyServer.localPort, "citron", "wrong", tls = useTls),
                        resolveHost = { listOf(InetAddress.getByName("93.184.216.34")) },
                        sslSocketFactory = sslContext.socketFactory
                    )
                    assertFailsWith<OAuthException> {
                        runBlocking { badCredsSource.fetch(URI("https://agent.example/client.json")) }
                    }
                } finally {
                    proxyServer.close()
                }
            }
        } finally {
            targetServer.close()
            targetThread.join(1000)
        }
    }

    @Test fun `HTTPS proxy enforces server certificate hostname verification`() {
        val sslContext = createTestSslContext("dns:other.example")
        val proxyServer = sslContext.serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!proxyServer.isClosed) {
                val client = runCatching { proxyServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { runCatching { it.getInputStream().read() } }
                }
            }
        }
        try {
            val source = HttpClientMetadataSource(
                proxy = OutboundProxy("localhost", proxyServer.localPort, "citron", "s3cret", tls = true),
                resolveHost = { listOf(InetAddress.getByName("93.184.216.34")) },
                sslSocketFactory = sslContext.socketFactory
            )
            assertFailsWith<OAuthException> {
                runBlocking { source.fetch(URI("https://agent.example/client.json")) }
            }
        } finally {
            proxyServer.close()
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

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(4096)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private fun createTestSslContext(sanExtension: String): SSLContext {
        val keystoreFile = Files.createTempFile("bananalytics-proxy-test-", ".p12")
        Files.delete(keystoreFile)
        val password = "changeit".toCharArray()
        try {
            val keytool = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
            val process = ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias", "test",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-dname", "CN=localhost",
                "-ext", "SAN=$sanExtension",
                "-storetype", "PKCS12",
                "-keystore", keystoreFile.toString(),
                "-storepass", String(password),
                "-keypass", String(password)
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "keytool failed: $output" }

            val keyStore = KeyStore.getInstance("PKCS12").apply {
                Files.newInputStream(keystoreFile).use { load(it, password) }
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }
            return SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, tmf.trustManagers, null)
            }
        } finally {
            Files.deleteIfExists(keystoreFile)
        }
    }
}
