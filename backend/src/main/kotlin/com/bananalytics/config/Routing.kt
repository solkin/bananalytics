package com.bananalytics.config

import com.bananalytics.mcp.mcpRoutes
import com.bananalytics.routes.*
import com.bananalytics.services.AuthRateLimiter
import com.bananalytics.services.OAuthService
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cors.CORSConfig
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * Run a blocking Exposed transaction off the request coroutine so slow
 * queries don't stall Ktor worker threads.
 */
suspend fun <T> dbIO(block: () -> T): T = withContext(Dispatchers.IO) { block() }

/**
 * Analytics responses tolerate short staleness; let the browser reuse them.
 */
fun ApplicationCall.cacheStatsFor(seconds: Int = 60) {
    response.header(HttpHeaders.CacheControl, "private, max-age=$seconds")
    response.header(HttpHeaders.Vary, HttpHeaders.Cookie)
}

fun String.toUUIDOrNull(): UUID? = try {
    UUID.fromString(this)
} catch (e: IllegalArgumentException) {
    null
}

fun String.toOffsetDateTimeOrNull(): OffsetDateTime? = try {
    OffsetDateTime.parse(this)
} catch (e: DateTimeParseException) {
    null
}

/**
 * The from/to window every analytics endpoint accepts. Both ends are optional
 * and fall back to the last [defaultDays] days, so a page that filters by
 * period can pass the same range to all of its queries.
 */
fun ApplicationCall.dateRange(defaultDays: Long = 14): Pair<OffsetDateTime, OffsetDateTime> {
    val now = OffsetDateTime.now()
    return (request.queryParameters["from"]?.toOffsetDateTimeOrNull() ?: now.minusDays(defaultDays)) to
        (request.queryParameters["to"]?.toOffsetDateTimeOrNull() ?: now)
}

/**
 * Restores the external scheme/port from X-Forwarded-Proto only when the TCP peer is a
 * trusted reverse proxy, so Ktor's same-origin CORS checks and Secure cookies see HTTPS
 * behind NPM -> bananalytics-nginx without allowing clients to spoof the header.
 */
private fun trustedProxyOriginPlugin(ipResolver: ClientIpResolver) =
    createApplicationPlugin("TrustedProxyOrigin") {
        onCall { call ->
            if (!ipResolver.isTrustedPeer(call)) return@onCall
            val proto = call.request.headers.getAll(HttpHeaders.XForwardedProto)
                ?.lastOrNull()
                ?.substringAfterLast(',')
                ?.trim()
                ?.lowercase()
                ?.takeIf { it == "https" || it == "http" }
                ?: return@onCall

            val origin = call.mutableOriginConnectionPoint
            origin.scheme = proto
            val rawHost = call.request.header(HttpHeaders.Host)?.trim()
            val hasExplicitPort = rawHost != null && (
                (rawHost.startsWith('[') && rawHost.contains("]:")) ||
                    (!rawHost.startsWith('[') && ':' in rawHost)
                )
            if (!hasExplicitPort) {
                origin.serverPort = if (proto == "https") 443 else 80
            }
        }
    }

private val DEV_LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")

private fun isLoopbackOrigin(rawUrl: String): Boolean {
    val host = runCatching { URI(rawUrl.trim()).host?.lowercase() }.getOrNull() ?: return false
    return host in DEV_LOOPBACK_HOSTS
}

private fun CORSConfig.allowOriginUrl(rawUrl: String) {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return
    val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return
    val hostWithPort = if (uri.port != -1) "$host:${uri.port}" else host
    allowHost(hostWithPort, schemes = listOf(scheme))
}

/**
 * [oauth] is null when BASE_URL cannot name the MCP endpoint; the endpoint and
 * its authorization server are then not served at all.
 */
fun Application.configureRouting(
    oauth: OAuthService? = OAuthService.fromConfig(),
    rateLimiter: AuthRateLimiter = AuthRateLimiter(),
    baseUrl: String = AppConfig.baseUrl,
    allowDevOrigins: Boolean = isLoopbackOrigin(baseUrl) ||
        System.getenv("CORS_ALLOW_DEV_ORIGINS")?.equals("true", ignoreCase = true) == true
) {
    install(trustedProxyOriginPlugin(rateLimiter.ipResolver))

    install(CORS) {
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowHeader("X-API-Key")
        allowCredentials = true

        // Local Vite / dev frontend origins (only in local dev or when explicitly enabled)
        if (allowDevOrigins) {
            allowHost("localhost:3177")
            allowHost("localhost:3000")
            allowHost("127.0.0.1:3177")
            allowHost("127.0.0.1:3000")
        }

        // Configured public origin (plus optional comma-separated extras)
        allowOriginUrl(baseUrl)
        System.getenv("CORS_ALLOWED_ORIGINS")
            ?.split(',')
            ?.forEach(::allowOriginUrl)
    }

    routing {
        get("/health") {
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        // Agents (authenticated by an access token) and how they obtain one
        if (oauth != null) {
            mcpRoutes(oauth)
            oauthDiscoveryRoutes(oauth)
        } else {
            log.warn("MCP endpoint disabled: BASE_URL must be an https:// origin (or http://localhost)")
        }

        route("/api/v1") {
            // Public routes
            authRoutes(rateLimiter)
            downloadRoutes()
            
            // SDK routes (authenticated by API key)
            sdkRoutes()

            // Release publishing from CI (authenticated by an upload-scoped API key)
            releaseRoutes()

            // Files agents upload or download (authenticated by a one-time transfer token)
            transferRoutes()

            // OAuth clients registering and redeeming grants (authenticated per RFC 6749)
            oauth?.let { oauthClientRoutes(it, rateLimiter) }
            
            // Admin routes (authenticated by session)
            authenticated {
                userRoutes()
                tokenRoutes()
                appRoutes()
                crashRoutes()
                eventRoutes()
                oauth?.let { oauthConsentRoutes(it, rateLimiter) }
            }
        }
    }
}
