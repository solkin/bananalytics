package com.bananalytics.services

import com.bananalytics.config.ClientIpResolver
import com.bananalytics.config.TooManyRequestsException
import com.bananalytics.config.sanitizeForLog
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class AuthSecurityUnitTest {

    @Test fun `untrusted peer cannot spoof forwarded headers`() {
        val resolver = ClientIpResolver(ClientIpResolver.DEFAULT_TRUSTED_CIDRS)
        val addr = resolver.resolve(
            peerAddress = "51.194.55.205",
            xForwardedFor = "1.2.3.4",
            xRealIp = "5.6.7.8"
        )
        assertEquals("51.194.55.205", addr.ip)
        assertEquals("51.194.55.205", addr.rateLimitKey)
    }

    @Test fun `trusted proxy uses rightmost untrusted X-Forwarded-For entry and ignores spoofed left entries`() {
        val resolver = ClientIpResolver(ClientIpResolver.DEFAULT_TRUSTED_CIDRS)
        val addr = resolver.resolve(
            peerAddress = "172.18.0.2",
            xForwardedFor = "1.2.3.4, 51.194.55.205, 10.0.0.5",
            xRealIp = "9.9.9.9"
        )
        assertEquals("51.194.55.205", addr.ip)
        assertEquals("51.194.55.205", addr.rateLimitKey)
    }

    @Test fun `ipv4-mapped ipv6 docker peer is treated as trusted proxy`() {
        val resolver = ClientIpResolver(ClientIpResolver.DEFAULT_TRUSTED_CIDRS)
        val addr = resolver.resolve(
            peerAddress = "::ffff:172.19.0.4",
            xForwardedFor = "8.8.8.8, 51.194.55.205",
            xRealIp = null
        )
        assertEquals("51.194.55.205", addr.ip)
    }

    @Test fun `malformed rightmost X-Forwarded-For does not fall back to spoofed leftmost value`() {
        val resolver = ClientIpResolver(ClientIpResolver.DEFAULT_TRUSTED_CIDRS)
        val addr = resolver.resolve(
            peerAddress = "172.18.0.2",
            xForwardedFor = "1.2.3.4, not-an-ip",
            xRealIp = null
        )
        assertEquals("172.18.0.2", addr.ip)
    }

    @Test fun `ipv6 clients keep full ip for logs and share slash-64 rate limit key`() {
        val resolver = ClientIpResolver(ClientIpResolver.DEFAULT_TRUSTED_CIDRS)
        val a = resolver.resolve("127.0.0.1", "2001:db8:abcd:1234::1", null)
        val b = resolver.resolve("127.0.0.1", "2001:db8:abcd:1234:ffff:ffff:ffff:ffff", null)
        val c = resolver.resolve("127.0.0.1", "2001:db8:abcd:5678::1", null)

        assertNotEquals(a.ip, b.ip)
        assertEquals(a.rateLimitKey, b.rateLimitKey)
        assertNotEquals(a.rateLimitKey, c.rateLimitKey)
    }

    @Test fun `TRUSTED_PROXIES=none disables forwarding trust`() {
        val resolver = ClientIpResolver.fromEnv("none")
        val addr = resolver.resolve("127.0.0.1", "51.194.55.205", "51.194.55.205")
        assertEquals("127.0.0.1", addr.ip)
    }

    @Test fun `sanitizeForLog strips control characters and caps length`() {
        assertEquals("a?b?c", sanitizeForLog("a\nb\rc"))
        assertEquals(10, sanitizeForLog("x".repeat(50), maxLength = 10).length)
    }

    @Test fun `progressive lockout backs off exponentially without extending lock on rejected retries`() {
        val now = AtomicLong(1_000_000L)
        val limiter = AuthRateLimiter(clock = now::get)
        val email = "victim@example.test"

        // First 4 failures do not lock yet
        repeat(4) {
            limiter.checkLoginEmail(email)
            assertEquals(it + 1, limiter.recordLoginFailure(email))
        }
        limiter.checkLoginEmail(email)

        // 5th failure locks for 15s
        assertEquals(5, limiter.recordLoginFailure(email))
        val locked1 = assertFailsWith<TooManyRequestsException> { limiter.checkLoginEmail(email) }
        assertEquals(15L, locked1.retryAfterSeconds)

        // Hammering during lockout does not extend lockedUntil
        now.addAndGet(10_000L)
        val stillLocked = assertFailsWith<TooManyRequestsException> { limiter.checkLoginEmail(email) }
        assertEquals(5L, stillLocked.retryAfterSeconds)

        // After full 15s, attempt is allowed again; failing it doubles lock to 30s
        now.addAndGet(5_000L)
        limiter.checkLoginEmail(email)
        assertEquals(6, limiter.recordLoginFailure(email))
        val locked2 = assertFailsWith<TooManyRequestsException> { limiter.checkLoginEmail(email) }
        assertEquals(30L, locked2.retryAfterSeconds)

        // Clear resets immediately
        limiter.clearLoginFailures(email)
        limiter.checkLoginEmail(email)
    }

    @Test fun `limiter evicts entries when cardinality exceeds maxEntries`() {
        val now = AtomicLong(1_000_000L)
        val limiter = AuthRateLimiter(clock = now::get, maxEntries = 20)
        for (i in 1..100) {
            limiter.checkLoginIp("198.51.100.$i")
            limiter.recordLoginFailure("user$i@example.test")
        }
        // Still functional after eviction sweeps
        limiter.checkLoginIp("203.0.113.1")
    }
}
