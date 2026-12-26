package com.bananalytics.routes

import com.bananalytics.config.configureRouting
import com.bananalytics.config.configureSerialization
import com.bananalytics.config.configureStatusPages
import com.bananalytics.models.CrashData
import com.bananalytics.models.CrashesSubmitRequest
import com.bananalytics.models.EnvironmentData
import com.bananalytics.models.EventData
import com.bananalytics.models.EventsSubmitRequest
import com.bananalytics.repositories.*
import com.bananalytics.services.AuthRateLimiter
import com.bananalytics.services.AuthService
import com.bananalytics.support.TestDatabase
import com.bananalytics.support.TestDatabase.app
import com.bananalytics.support.TestStorage
import com.bananalytics.support.apkFixture
import com.bananalytics.support.api
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.BeforeClass
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class AuthSecurityIntegrationTest {
    companion object {
        @BeforeClass @JvmStatic fun connect() = TestDatabase.connect()
    }
    @BeforeTest fun reset() = TestDatabase.reset()

    private fun invite(email: String = "invited@example.test", days: Int = 30): InvitationInfo {
        val admin = UserRepository.create("owner@example.test", "unused", "Owner")
        return InvitationRepository.create(email, app, "admin", UUID.fromString(admin.id), expiresInDays = days)
    }

    private suspend fun ApplicationTestBuilder.register(email: String, token: String? = null) =
        client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$email","password":"test-password"${token?.let { ",\"invite_token\":\"$it\"" } ?: ""}}""")
        }

    @Test fun `registration without token never redeems invitations`() = testApplication {
        api()
        invite()
        val response = register("invited@example.test")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertNull(UserRepository.findByEmail("invited@example.test"))
        assertEquals(1L, TestDatabase.count("invitations"))
    }

    @Test fun `expired and unknown invitations are rejected by lookup and registration`() = testApplication {
        api()
        val expired = invite(days = -1)
        for (token in listOf(expired.token, "invalid")) {
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/auth/invite/$token").status)
            assertEquals(HttpStatusCode.BadRequest, register("invited@example.test", token).status)
        }
        assertNull(UserRepository.findByEmail("invited@example.test"))
    }

    @Test fun `only the validated invitation is consumed and granted`() = testApplication {
        api()
        val invitation = invite()
        InvitationRepository.create("invited@example.test", TestDatabase.other, "viewer", UUID.fromString(UserRepository.findByEmail("owner@example.test")!!.id))
        assertEquals(HttpStatusCode.BadRequest, register("wrong@example.test", invitation.token).status)
        assertEquals(HttpStatusCode.Created, register("INVITED@example.test", invitation.token).status)
        val user = UUID.fromString(UserRepository.findByEmail("invited@example.test")!!.id)
        assertEquals("admin", AppAccessRepository.getUserRole(app, user))
        assertNull(AppAccessRepository.getUserRole(TestDatabase.other, user))
        assertNull(InvitationRepository.findValidByToken(invitation.token))
        assertEquals(1L, TestDatabase.count("invitations"))
    }

    @Test fun `admin routes reject missing, malformed and expired sessions`() = testApplication {
        api()
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/apps").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/apps") { cookie("session", "not-a-uuid") }.status)

        val expired = TestDatabase.session("viewer")
        SessionRepository.delete(expired)
        val response = client.get("/api/v1/apps") { cookie("session", expired.toString()) }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(response.headers.getAll(HttpHeaders.SetCookie).orEmpty().any { it.startsWith("session=;") })
        assertTrue(response.bodyAsText().contains("Session expired"))
    }

    @Test fun `testers cannot access analytics drafts or team data even by direct URL`() = testApplication {
        api()
        val session = TestDatabase.session("tester")
        for (path in listOf("events", "events/summary", "events/versions", "devices/stats", "sessions/overview", "crashes", "versions", "access")) {
            val response = client.get("/api/v1/apps/$app/$path") { cookie("session", session.toString()) }
            assertEquals(HttpStatusCode.Forbidden, response.status, path)
        }
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/apps/$app/distribution") { cookie("session", session.toString()) }.status)
    }

    @Test fun `check-email endpoint is removed and does not disclose accounts`() = testApplication {
        api()
        val response = client.post("/api/v1/auth/check-email") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"owner@example.test"}""")
        }
        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test fun `login normalizes email and locks out rotating-IP brute force across case and spaces`() = testApplication {
        val now = AtomicLong(1_000_000L)
        api(AuthRateLimiter(clock = now::get))

        val invitation = invite("victim@example.test")
        assertEquals(HttpStatusCode.Created, register("  VICTIM@Example.Test ", invitation.token).status)

        val variants = listOf(
            "victim@example.test",
            "VICTIM@example.test",
            "  Victim@Example.Test  ",
            "victim@EXAMPLE.TEST",
            " \tViCtIm@example.test "
        )
        // 5 failed attempts from 5 distinct proxy IPs trigger per-email lockout.
        variants.forEachIndexed { index, variant ->
            val resp = client.post("/api/v1/auth/login") {
                header("X-Forwarded-For", "198.51.100.${index + 1}")
                contentType(ContentType.Application.Json)
                setBody("""{"email":"$variant","password":"wrong-password"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status, "attempt ${index + 1}")
        }

        // 6th attempt from yet another IP is rejected with 429 + Retry-After.
        val locked = client.post("/api/v1/auth/login") {
            header("X-Forwarded-For", "203.0.113.99")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"VICTIM@example.test","password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, locked.status)
        val retryAfter = locked.headers[HttpHeaders.RetryAfter]?.toLongOrNull()
        assertNotNull(retryAfter)
        assertTrue(retryAfter in 1..15, "Expected Retry-After <= 15s, got $retryAfter")

        // After lockout expires, valid login with mixed case + spaces succeeds and resets failure count.
        now.addAndGet(15_000L)
        val ok = client.post("/api/v1/auth/login") {
            header("X-Forwarded-For", "203.0.113.100")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"  ViCtIm@Example.Test ","password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())

        // Non-existent emails follow the exact same lockout curve (no enumeration).
        repeat(AuthRateLimiter.LOGIN_FREE_ATTEMPTS) { index ->
            val resp = client.post("/api/v1/auth/login") {
                header("X-Forwarded-For", "198.51.100.${50 + index}")
                contentType(ContentType.Application.Json)
                setBody("""{"email":"ghost@example.test","password":"wrong-password"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
        }
        val ghostLocked = client.post("/api/v1/auth/login") {
            header("X-Forwarded-For", "198.51.100.99")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"GHOST@example.test","password":"wrong-password"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, ghostLocked.status)
        assertNotNull(ghostLocked.headers[HttpHeaders.RetryAfter])
    }

    @Test fun `per-IP login limit cannot be bypassed with spoofed leftmost X-Forwarded-For`() = testApplication {
        val now = AtomicLong(1_000_000L)
        api(AuthRateLimiter(clock = now::get))

        repeat(AuthRateLimiter.LOGIN_IP_LIMIT) { i ->
            val resp = client.post("/api/v1/auth/login") {
                // Spoofed left IP changes every request, real rightmost untrusted IP stays constant.
                header("X-Forwarded-For", "1.2.3.${i + 1}, 51.194.55.205")
                contentType(ContentType.Application.Json)
                setBody("""{"email":"spray$i@example.test","password":"wrong"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
        }

        val limited = client.post("/api/v1/auth/login") {
            header("X-Forwarded-For", "9.9.9.9, 51.194.55.205")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"spray-final@example.test","password":"wrong"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        val retryAfter = limited.headers[HttpHeaders.RetryAfter]?.toLongOrNull()
        assertNotNull(retryAfter)
        assertTrue(retryAfter > 0)
    }

    @Test fun `register and change-password enforce rate limits with 429 and Retry-After`() = testApplication {
        val now = AtomicLong(1_000_000L)
        api(AuthRateLimiter(clock = now::get))

        // Per-email register limit (even across rotating IPs and email case variants).
        repeat(AuthRateLimiter.REGISTER_EMAIL_LIMIT) { i ->
            val email = if (i % 2 == 0) "target@example.test" else "  TARGET@Example.Test "
            val resp = client.post("/api/v1/auth/register") {
                header("X-Forwarded-For", "198.51.100.${i + 1}")
                contentType(ContentType.Application.Json)
                setBody("""{"email":"$email","password":"test-password"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, resp.status)
        }
        val registerEmailLimited = client.post("/api/v1/auth/register") {
            header("X-Forwarded-For", "198.51.100.99")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"Target@Example.Test","password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, registerEmailLimited.status)
        assertNotNull(registerEmailLimited.headers[HttpHeaders.RetryAfter])

        // Per-IP register limit across distinct emails.
        repeat(AuthRateLimiter.REGISTER_IP_LIMIT) { i ->
            val resp = client.post("/api/v1/auth/register") {
                header("X-Forwarded-For", "203.0.113.10")
                contentType(ContentType.Application.Json)
                setBody("""{"email":"unique$i@example.test","password":"test-password"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, resp.status)
        }
        val registerIpLimited = client.post("/api/v1/auth/register") {
            header("X-Forwarded-For", "203.0.113.10")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"unique-last@example.test","password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, registerIpLimited.status)
        assertNotNull(registerIpLimited.headers[HttpHeaders.RetryAfter])

        // Change-password failure backoff on wrong current password.
        val inv = invite("pwuser@example.test")
        val (_, sessionId) = AuthService.register("pwuser@example.test", "correct-pass", "User", inv.token)
        repeat(AuthRateLimiter.LOGIN_FREE_ATTEMPTS) { i ->
            val resp = client.post("/api/v1/auth/change-password") {
                header("X-Forwarded-For", "198.51.100.${100 + i}")
                cookie("session", sessionId.toString())
                contentType(ContentType.Application.Json)
                setBody("""{"current_password":"wrong-pass","new_password":"new-password"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, resp.status)
        }
        val chgLimited = client.post("/api/v1/auth/change-password") {
            header("X-Forwarded-For", "198.51.100.200")
            cookie("session", sessionId.toString())
            contentType(ContentType.Application.Json)
            setBody("""{"current_password":"correct-pass","new_password":"new-password"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, chgLimited.status)
        assertNotNull(chgLimited.headers[HttpHeaders.RetryAfter])

        // After lockout window, valid password change succeeds.
        now.addAndGet(15_000L)
        val chgOk = client.post("/api/v1/auth/change-password") {
            header("X-Forwarded-For", "198.51.100.201")
            cookie("session", sessionId.toString())
            contentType(ContentType.Application.Json)
            setBody("""{"current_password":"correct-pass","new_password":"new-password"}""")
        }
        assertEquals(HttpStatusCode.NoContent, chgOk.status)
    }

    @Test fun `SDK telemetry and CI release uploads are unaffected by auth rate limits`() = testApplication {
        TestStorage.start()
        try {
            api(AuthRateLimiter())
            val blockedIp = "51.194.55.205"

            // Exhaust auth login IP limit first.
            repeat(AuthRateLimiter.LOGIN_IP_LIMIT) { i ->
                client.post("/api/v1/auth/login") {
                    header("X-Forwarded-For", blockedIp)
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"u$i@example.test","password":"wrong"}""")
                }
            }
            assertEquals(
                HttpStatusCode.TooManyRequests,
                client.post("/api/v1/auth/login") {
                    header("X-Forwarded-For", blockedIp)
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"extra@example.test","password":"wrong"}""")
                }.status
            )

            // SDK events & crashes from the same IP still pass freely.
            val sdkKey = ApiKeyRepository.create(app, "SDK", null).apiKey
            val env = EnvironmentData("test.app", 1, "1.0", "dev-1", 34, "Acme", "Phone", "US", "en")
            val eventsResp = client.post("/api/v1/events/submit") {
                header("X-Forwarded-For", blockedIp)
                header("X-API-Key", sdkKey)
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(EventsSubmitRequest(UUID.randomUUID().toString(), env, listOf(EventData("open", time = 1L)))))
            }
            assertEquals(HttpStatusCode.OK, eventsResp.status)

            val crashesResp = client.post("/api/v1/crashes/submit") {
                header("X-Forwarded-For", blockedIp)
                header("X-API-Key", sdkKey)
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(CrashesSubmitRequest(UUID.randomUUID().toString(), env, listOf(
                    CrashData(1L, "main", "java.lang.RuntimeException: boom\n\tat test.App.run(App.kt:1)", reportId = UUID.randomUUID().toString())
                ))))
            }
            assertEquals(HttpStatusCode.OK, crashesResp.status)

            // CI release upload from the same IP still passes freely.
            val uploadKey = ApiKeyRepository.create(app, "CI", null, ApiKeyRepository.SCOPE_UPLOAD).apiKey
            val apk = apkFixture(4096)
            try {
                val releaseResp = client.post("/api/v1/releases") {
                    header("X-Forwarded-For", blockedIp)
                    header("X-API-Key", uploadKey)
                    setBody(MultiPartFormDataContent(formData {
                        append("apk", InputProvider(apk.length()) { apk.inputStream().asSource().buffered() }, Headers.build {
                            append(HttpHeaders.ContentDisposition, "filename=app.apk")
                        })
                    }))
                }
                assertEquals(HttpStatusCode.Created, releaseResp.status, releaseResp.bodyAsText())
            } finally {
                apk.delete()
            }
        } finally {
            TestStorage.stop()
        }
    }

    @Test fun `session cookies set Secure over HTTPS and CORS rejects untrusted origins while keeping same-origin`() = testApplication {
        api()
        val inv = invite("cookie@example.test")
        assertEquals(HttpStatusCode.Created, register("cookie@example.test", inv.token).status)

        // Plain HTTP (local dev): cookie does not require Secure.
        val httpLogin = client.post("/api/v1/auth/login") {
            header(HttpHeaders.Host, "localhost:3177")
            header(HttpHeaders.Origin, "http://localhost:3177")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"cookie@example.test","password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.OK, httpLogin.status)
        val httpCookie = httpLogin.headers.getAll(HttpHeaders.SetCookie).orEmpty().single { it.startsWith("session=") }
        assertTrue(httpCookie.contains("HttpOnly", ignoreCase = true))
        assertFalse(httpCookie.contains("; Secure", ignoreCase = true), httpCookie)

        // Same-origin HTTPS behind trusted proxy on any alias domain (e.g. bnn.citron.dev):
        // allowed by CORS and session cookie carries Secure.
        val httpsLogin = client.post("/api/v1/auth/login") {
            header(HttpHeaders.Host, "bnn.citron.dev")
            header(HttpHeaders.XForwardedProto, "https")
            header(HttpHeaders.Origin, "https://bnn.citron.dev")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"cookie@example.test","password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.OK, httpsLogin.status, httpsLogin.bodyAsText())
        val httpsCookie = httpsLogin.headers.getAll(HttpHeaders.SetCookie).orEmpty().single { it.startsWith("session=") }
        assertTrue(httpsCookie.contains("HttpOnly", ignoreCase = true))
        assertTrue(httpsCookie.contains("Secure", ignoreCase = true), httpsCookie)
        assertTrue(httpsCookie.contains("SameSite=Lax", ignoreCase = true), httpsCookie)

        // Logout over HTTPS also emits Secure + HttpOnly on the clearing cookie.
        val httpsLogout = client.post("/api/v1/auth/logout") {
            header(HttpHeaders.Host, "bnn.citron.dev")
            header(HttpHeaders.XForwardedProto, "https")
            header(HttpHeaders.Origin, "https://bnn.citron.dev")
        }
        assertEquals(HttpStatusCode.NoContent, httpsLogout.status)
        val clearedCookie = httpsLogout.headers.getAll(HttpHeaders.SetCookie).orEmpty().single { it.startsWith("session=;") }
        assertTrue(clearedCookie.contains("Secure", ignoreCase = true), clearedCookie)
        assertTrue(clearedCookie.contains("HttpOnly", ignoreCase = true), clearedCookie)

        // Cross-origin request from an arbitrary site is rejected with 403 and never reflects ACAO.
        val evilPost = client.post("/api/v1/auth/login") {
            header(HttpHeaders.Host, "bnn.appteka.store")
            header(HttpHeaders.XForwardedProto, "https")
            header(HttpHeaders.Origin, "https://evil.example")
            contentType(ContentType.Application.Json)
            setBody("""{"email":"cookie@example.test","password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, evilPost.status)
        assertNull(evilPost.headers[HttpHeaders.AccessControlAllowOrigin])

        val evilPreflight = client.options("/api/v1/auth/login") {
            header(HttpHeaders.Host, "bnn.appteka.store")
            header(HttpHeaders.XForwardedProto, "https")
            header(HttpHeaders.Origin, "https://evil.example")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
        }
        assertEquals(HttpStatusCode.Forbidden, evilPreflight.status)
        assertNull(evilPreflight.headers[HttpHeaders.AccessControlAllowOrigin])
    }

    @Test fun `changing password revokes all prior sessions and rotates the caller session`() = testApplication {
        api()
        val inv = invite("rotate@example.test")
        val (_, sessionA) = AuthService.register("rotate@example.test", "old-password", "User", inv.token)
        val (_, sessionB) = AuthService.login("rotate@example.test", "old-password")
        val otherUserSession = TestDatabase.session("viewer")

        val response = client.post("/api/v1/auth/change-password") {
            header(HttpHeaders.Host, "bnn.citron.dev")
            header(HttpHeaders.XForwardedProto, "https")
            cookie("session", sessionA.toString())
            contentType(ContentType.Application.Json)
            setBody("""{"current_password":"old-password","new_password":"new-password"}""")
        }
        assertEquals(HttpStatusCode.NoContent, response.status)

        val setCookie = response.headers.getAll(HttpHeaders.SetCookie).orEmpty().single { it.startsWith("session=") }
        val rotatedSession = setCookie.substringAfter("session=").substringBefore(";")
        assertNotEquals(sessionA.toString(), rotatedSession)
        assertNotEquals(sessionB.toString(), rotatedSession)
        assertTrue(setCookie.contains("HttpOnly", ignoreCase = true))
        assertTrue(setCookie.contains("Secure", ignoreCase = true))
        assertTrue(setCookie.contains("SameSite=Lax", ignoreCase = true))

        // Both prior sessions are revoked; the rotated session and unrelated users stay valid.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/auth/me") { cookie("session", sessionA.toString()) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/auth/me") { cookie("session", sessionB.toString()) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/auth/me") { cookie("session", rotatedSession) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/auth/me") { cookie("session", otherUserSession.toString()) }.status)
    }

    @Test fun `production baseUrl does not allow localhost dev CORS origins`() = testApplication {
        application {
            configureSerialization()
            configureStatusPages()
            configureRouting(baseUrl = "https://bnn.appteka.store")
        }
        val response = client.options("/api/v1/auth/login") {
            header(HttpHeaders.Host, "bnn.appteka.store")
            header(HttpHeaders.XForwardedProto, "https")
            header(HttpHeaders.Origin, "http://localhost:3000")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
    }
}
