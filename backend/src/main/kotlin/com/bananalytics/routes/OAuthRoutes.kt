package com.bananalytics.routes

import com.bananalytics.config.BadRequestException
import com.bananalytics.config.NotFoundException
import com.bananalytics.config.OAuthException
import com.bananalytics.config.dbIO
import com.bananalytics.config.getUser
import com.bananalytics.config.sanitizeForLog
import com.bananalytics.config.toUUIDOrNull
import com.bananalytics.models.AuthorizationDecision
import com.bananalytics.models.AuthorizationRequest
import com.bananalytics.models.ClientRegistrationRequest
import com.bananalytics.repositories.OAuthGrantRepository
import com.bananalytics.services.AuthRateLimiter
import com.bananalytics.services.OAuthService
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.slf4j.LoggerFactory
import java.util.*

private val logger = LoggerFactory.getLogger("OAuthRoutes")

private inline fun runOAuthRateLimited(endpoint: String, clientIp: String, detail: String = "", check: () -> Unit) {
    try {
        check()
    } catch (e: OAuthException) {
        if (e.statusCode == HttpStatusCode.TooManyRequests) {
            if (detail.isEmpty()) {
                logger.warn("Rate limited {} ip={} retryAfter={}s", endpoint, clientIp, e.retryAfterSeconds)
            } else {
                logger.warn("Rate limited {} {} ip={} retryAfter={}s", endpoint, detail, clientIp, e.retryAfterSeconds)
            }
        }
        throw e
    }
}

/** Discovery documents. They live at the origin, outside the API prefix. */
fun Route.oauthDiscoveryRoutes(oauth: OAuthService) {
    route("/.well-known") {
        // RFC 9728 inserts the resource path; some clients ask at the root instead.
        get("/oauth-protected-resource/mcp") { call.respond(oauth.protectedResourceMetadata) }
        get("/oauth-protected-resource") { call.respond(oauth.protectedResourceMetadata) }
        get("/oauth-authorization-server") { call.respond(oauth.authorizationServerMetadata) }
    }
}

/** The endpoints an OAuth client calls itself, without a person's session. */
fun Route.oauthClientRoutes(oauth: OAuthService, rateLimiter: AuthRateLimiter) {
    route("/oauth") {
        post("/register") {
            call.noStore()
            val client = rateLimiter.ipResolver.resolve(call)
            runOAuthRateLimited("oauth/register", client.ip) {
                rateLimiter.checkOAuthRegisterIp(client.rateLimitKey)
            }

            val request = try {
                call.receive<ClientRegistrationRequest>()
            } catch (e: io.ktor.server.plugins.BadRequestException) {
                throw OAuthException("invalid_client_metadata", "The registration request is not valid JSON")
            }
            call.respond(HttpStatusCode.Created, oauth.register(request))
        }
        post("/token") {
            call.noStore()
            val client = rateLimiter.ipResolver.resolve(call)
            runOAuthRateLimited("oauth/token", client.ip) {
                rateLimiter.checkOAuthTokenIp(client.rateLimitKey)
            }

            val parameters = call.receiveParameters()
            val clientId = parameters["client_id"]?.trim()?.takeIf { it.isNotEmpty() }
            if (clientId != null) {
                runOAuthRateLimited("oauth/token", client.ip, "client=${sanitizeForLog(clientId)}") {
                    rateLimiter.checkOAuthTokenClient(clientId)
                }
            }

            val response = try {
                oauth.token(parameters)
            } catch (e: OAuthException) {
                logger.warn(
                    "Failed OAuth token request error={} client={} ip={}",
                    e.error,
                    sanitizeForLog(clientId ?: "-"),
                    client.ip
                )
                throw e
            }
            call.respond(response)
        }
        post("/revoke") {
            val client = rateLimiter.ipResolver.resolve(call)
            runOAuthRateLimited("oauth/revoke", client.ip) {
                rateLimiter.checkOAuthRevokeIp(client.rateLimitKey)
            }

            oauth.revoke(call.receiveParameters())
            call.respond(HttpStatusCode.OK)
        }
    }
}

/** The consent page and the person's list of connected clients. */
fun Route.oauthConsentRoutes(oauth: OAuthService, rateLimiter: AuthRateLimiter) {
    route("/oauth") {
        post("/authorize/check") {
            val userId = call.getUser().id
            val client = rateLimiter.ipResolver.resolve(call)
            runOAuthRateLimited("oauth/authorize/check", client.ip, "user=$userId") {
                rateLimiter.checkOAuthAuthorize(client.rateLimitKey, userId)
            }

            call.respond(oauth.check(call.receive<AuthorizationRequest>()))
        }
        post("/authorize") {
            val userId = call.getUser().id
            val client = rateLimiter.ipResolver.resolve(call)
            runOAuthRateLimited("oauth/authorize", client.ip, "user=$userId") {
                rateLimiter.checkOAuthAuthorize(client.rateLimitKey, userId)
            }

            call.respond(oauth.decide(UUID.fromString(userId), call.receive<AuthorizationDecision>()))
        }
        get("/grants") {
            val userId = UUID.fromString(call.getUser().id)
            call.respond(dbIO { OAuthGrantRepository.findByUserId(userId) })
        }
        delete("/grants/{grantId}") {
            val userId = UUID.fromString(call.getUser().id)
            val grantId = call.parameters["grantId"]?.toUUIDOrNull()
                ?: throw BadRequestException("Invalid grant ID")
            if (!dbIO { OAuthGrantRepository.delete(userId, grantId) }) {
                throw NotFoundException("Connection not found")
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

/** Token responses must not be cached anywhere (RFC 6749 §5.1). */
private fun ApplicationCall.noStore() {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header(HttpHeaders.Pragma, "no-cache")
}
